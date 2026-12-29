// Package freebuff runs the Freebuff CLI TUI inside a hidden pure-Go PTY and
// reads its structured transcript files (~/.config/manicode/projects/<cwd-basename>/chats/<id>/).
//
// It exposes the exact same normalized REST + WebSocket contract as pkg/acpagent
// at /api/freebuff/ so one Kotlin client/backend drives Freebuff and Kilo.
package freebuff

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"gemini-server/pkg/acpagent"
	"gemini-server/pkg/androiddns"
	"gemini-server/pkg/attention"

	"github.com/google/uuid"
	"github.com/gorilla/websocket"
)

const (
	maxBufferedEvents = 8000
	maxBufferedBytes  = 24 << 20
	maxLogLines       = 120
)

var (
	ansiRegex = regexp.MustCompile(`\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*(\x07|\x1b\\)`)
	urlRegex  = regexp.MustCompile(`https?://[^\s"'<>)\]]+`)
)

var wsUpgrader = websocket.Upgrader{
	CheckOrigin:     func(r *http.Request) bool { return true },
	ReadBufferSize:  32 << 10,
	WriteBufferSize: 32 << 10,
}

type wsEvent struct {
	seq   int64
	frame []byte
}

type subscriber struct {
	conn *websocket.Conn
	ch   chan []byte
	done chan struct{}
	once sync.Once
}

func (s *subscriber) send(b []byte) {
	select {
	case <-s.done:
	case s.ch <- b:
	default:
		s.close()
	}
}

func (s *subscriber) close() {
	s.once.Do(func() {
		close(s.done)
		_ = s.conn.Close()
	})
}

func (s *subscriber) writeLoop() {
	ping := time.NewTicker(30 * time.Second)
	defer ping.Stop()
	for {
		select {
		case <-s.done:
			return
		case b := <-s.ch:
			if err := s.conn.WriteMessage(websocket.TextMessage, b); err != nil {
				s.close()
				return
			}
		case <-ping.C:
			if err := s.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(10*time.Second)); err != nil {
				s.close()
				return
			}
		}
	}
}

type freebuffChatBlock struct {
	Type       string          `json:"type"`
	TextType   string          `json:"textType"`
	Content    string          `json:"content"`
	ToolCallID string          `json:"toolCallId"`
	ToolName   string          `json:"toolName"`
	Input      json.RawMessage `json:"input"`
	Output     string          `json:"output"`
}

type freebuffChatMsg struct {
	ID             string              `json:"id"`
	Variant        string              `json:"variant"` // user | ai
	Content        string              `json:"content"`
	IsComplete     bool                `json:"isComplete"`
	CompletionTime string              `json:"completionTime"`
	Credits        int                 `json:"credits"`
	Timestamp      string              `json:"timestamp"`
	Blocks         []freebuffChatBlock `json:"blocks"`
}

type freebuffChatMeta struct {
	MessageCount  int     `json:"messageCount"`
	FirstPrompt   string  `json:"firstPrompt"`
	MessagesSize  int64   `json:"messagesSize"`
	MessagesMtime float64 `json:"messagesMtimeMs"`
}

type ptyProc struct {
	cmd        *exec.Cmd
	master     *os.File
	wsDir      string
	chatID     string // Freebuff's ISO chat dir if known
	startedAt  time.Time
	credsMtime time.Time
	readyCh    chan struct{}
	readyOnce  sync.Once
	done       chan struct{}
	writeMu    sync.Mutex
}

// Manager manages the hidden Freebuff PTY session, transcript watcher, and login flow.
type Manager struct {
	HomeDir      string
	WorkspaceDir string
	BinPath      string

	mu          sync.Mutex
	proc        *ptyProc
	gen         int64
	lastErr     string
	logs        []string
	curModel    string
	curMode     string
	authInvalid bool
	authErrMsg  string
	credsMtime  time.Time

	evMu        sync.Mutex
	events      []wsEvent
	evBytes     int
	nextSeq     int64
	subs        map[*subscriber]struct{}
	activeTurns map[string]context.CancelFunc
	// Map Aura session ID <-> Freebuff chat dir path.
	chatDirs map[string]string

	authMu    sync.Mutex
	loginFlow acpagent.AuthState
	loginStop context.CancelFunc
}

var defaultModels = []acpagent.ModelInfo{
	{ID: "deepseek/deepseek-v4.1-flash", DisplayName: "DeepSeek V4.1 Flash", Description: "Freebuff (0 credits)", Free: true},
	{ID: "deepseek/deepseek-v4-flash-fast", DisplayName: "DeepSeek V4 Flash Fast", Description: "Freebuff (0 credits)", Free: true},
	{ID: "upstage/solar-pro4", DisplayName: "Solar Pro 4", Description: "Freebuff (0 credits)", Free: true},
	{ID: "z-ai/glm-5.3-flash", DisplayName: "GLM 5.3 Flash", Description: "Freebuff (0 credits)", Free: true},
}

var defaultModes = []acpagent.ModeInfo{
	{ID: "default", Name: "Default", Description: "Freebuff interactive TUI mode"},
}

func NewManager(homeDir, workspaceDir, binPath string) *Manager {
	binPath = strings.TrimSpace(binPath)
	if binPath == "~" || strings.HasPrefix(binPath, "~/") {
		binPath = filepath.Join(homeDir, strings.TrimPrefix(binPath, "~"))
	}
	return &Manager{
		HomeDir:      homeDir,
		WorkspaceDir: workspaceDir,
		BinPath:      binPath,
		curModel:     defaultModels[0].ID,
		curMode:      "default",
		subs:         map[*subscriber]struct{}{},
		activeTurns:  map[string]context.CancelFunc{},
		chatDirs:     map[string]string{},
	}
}

func (m *Manager) termuxPrefix() string {
	if runtime.GOOS != "android" {
		return ""
	}
	if p := os.Getenv("PREFIX"); p != "" {
		return p
	}
	if m.HomeDir != "" {
		return filepath.Join(filepath.Dir(filepath.Clean(m.HomeDir)), "usr")
	}
	return ""
}

func (m *Manager) logf(format string, args ...interface{}) {
	line := time.Now().Format("15:04:05 ") + fmt.Sprintf(format, args...)
	m.mu.Lock()
	m.logs = append(m.logs, line)
	if len(m.logs) > maxLogLines {
		m.logs = m.logs[len(m.logs)-maxLogLines:]
	}
	m.mu.Unlock()
}

func (m *Manager) recentLogs(n int) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	if n <= 0 || n > len(m.logs) {
		n = len(m.logs)
	}
	out := make([]string, n)
	copy(out, m.logs[len(m.logs)-n:])
	return out
}

func isExec(p string) bool {
	if p == "" {
		return false
	}
	fi, err := os.Stat(p)
	return err == nil && !fi.IsDir() && fi.Mode().Perm()&0111 != 0
}

// ResolveBinary returns the Freebuff wrapper/executable path.
func (m *Manager) ResolveBinary() (string, error) {
	cands := []string{}
	if m.BinPath != "" {
		cands = append(cands, m.BinPath)
	}
	cands = append(cands, filepath.Join(m.HomeDir, ".local", "bin", "freebuff"))
	if p := m.termuxPrefix(); p != "" {
		cands = append(cands, filepath.Join(p, "bin", "freebuff"))
	}
	if p, err := exec.LookPath("freebuff"); err == nil {
		cands = append(cands, p)
	}
	for _, c := range cands {
		if isExec(c) {
			return c, nil
		}
	}
	return "", errors.New("Freebuff CLI not found (~/.local/bin/freebuff)")
}

func (m *Manager) cleanEnv(bin string) []string {
	prefix := m.termuxPrefix()
	drop := map[string]bool{"LD_PRELOAD": true}
	merged := map[string]string{}
	order := []string{}
	add := func(k, v string) {
		if drop[strings.ToUpper(k)] {
			return
		}
		if _, ok := merged[k]; !ok {
			order = append(order, k)
		}
		merged[k] = v
	}
	for _, kv := range os.Environ() {
		k, v, ok := strings.Cut(kv, "=")
		if ok {
			add(k, v)
		}
	}
	add("HOME", m.HomeDir)
	add("TERM", "xterm-256color")
	add("COLORTERM", "truecolor")
	add("FREEBUFF_BINARY_TARGET", "linux-arm64")
	add("FBB", bin)
	add("NO_PROXY", "127.0.0.1,localhost,::1")
	add("no_proxy", "127.0.0.1,localhost,::1")
	if prefix != "" && merged["TMPDIR"] == "" {
		add("TMPDIR", filepath.Join(prefix, "tmp"))
	}
	// SSL certs & proxy on Android.
	extra := androiddns.AppendSSLCertEnv(prefix, nil)
	for _, kv := range extra {
		if k, v, ok := strings.Cut(kv, "="); ok {
			add(k, v)
		}
	}
	if runtime.GOOS == "android" && merged["HTTP_PROXY"] == "" && merged["HTTPS_PROXY"] == "" {
		if pURL := androiddns.LoopbackConnectProxyURL(); pURL != "" {
			add("HTTP_PROXY", pURL)
			add("HTTPS_PROXY", pURL)
			add("http_proxy", pURL)
			add("https_proxy", pURL)
		}
	}
	curPath := merged["PATH"]
	for _, d := range []string{filepath.Dir(bin), filepath.Join(m.HomeDir, ".local", "bin"), filepath.Join(prefix, "bin")} {
		if d != "" && !strings.Contains(":"+curPath+":", ":"+d+":") {
			curPath = d + ":" + curPath
		}
	}
	add("PATH", curPath)

	out := make([]string, 0, len(order))
	for _, k := range order {
		out = append(out, k+"="+merged[k])
	}
	return out
}

func (m *Manager) effectiveWorkspace(override string) string {
	if p := strings.TrimSpace(override); p != "" {
		return p
	}
	if p := strings.TrimSpace(m.WorkspaceDir); p != "" {
		return p
	}
	p := filepath.Join(m.HomeDir, "projects")
	_ = os.MkdirAll(p, 0755)
	return p
}

func (m *Manager) projectsRoot() string {
	return filepath.Join(m.HomeDir, ".config", "manicode", "projects")
}

func (m *Manager) chatsRootForWorkspace(ws string) string {
	base := filepath.Base(filepath.Clean(ws))
	return filepath.Join(m.projectsRoot(), base, "chats")
}

func (m *Manager) credsPath() string {
	return filepath.Join(m.HomeDir, ".config", "manicode", "credentials.json")
}

func (m *Manager) authStatus() acpagent.AuthState {
	fi, statErr := os.Stat(m.credsPath())
	if statErr != nil {
		return acpagent.AuthState{
			Success:    true,
			SignedIn:   false,
			Status:     "idle",
			Method:     "freebuff-login",
			Detail:     "Sign in to Freebuff to use free models.",
			NeedsSetup: true,
		}
	}
	raw, err := os.ReadFile(m.credsPath())
	if err != nil {
		return acpagent.AuthState{
			Success:    true,
			SignedIn:   false,
			Status:     "idle",
			Method:     "freebuff-login",
			Detail:     "Sign in to Freebuff to use free models.",
			NeedsSetup: true,
		}
	}
	m.mu.Lock()
	invalid := m.authInvalid && !fi.ModTime().After(m.credsMtime)
	invMsg := m.authErrMsg
	if fi.ModTime().After(m.credsMtime) {
		m.authInvalid = false
		m.authErrMsg = ""
		m.credsMtime = fi.ModTime()
	}
	m.mu.Unlock()
	if invalid {
		if invMsg == "" {
			invMsg = "Freebuff login expired — tap Sign in to log in again."
		}
		return acpagent.AuthState{
			Success:    true,
			SignedIn:   false,
			Status:     "idle",
			Method:     "freebuff-login",
			Detail:     invMsg,
			NeedsSetup: true,
		}
	}
	var c map[string]interface{}
	if json.Unmarshal(raw, &c) == nil && len(c) > 0 {
		user := ""
		if u, ok := c["default"].(map[string]interface{}); ok {
			if e, ok := u["email"].(string); ok && e != "" {
				user = e
			} else if n, ok := u["name"].(string); ok {
				user = n
			}
		}
		if user == "" {
			if e, ok := c["email"].(string); ok {
				user = e
			}
		}
		return acpagent.AuthState{
			Success:  true,
			SignedIn: true,
			Status:   "ready",
			Method:   "freebuff-login",
			Provider: "freebuff",
			User:     user,
			Detail:   "Signed in to Freebuff",
		}
	}
	return acpagent.AuthState{
		Success:    true,
		SignedIn:   false,
		Status:     "idle",
		Method:     "freebuff-login",
		Detail:     "Freebuff credentials missing or invalid.",
		NeedsSetup: true,
	}
}

func (m *Manager) stopProcLocked() {
	p := m.proc
	m.proc = nil
	if p == nil {
		return
	}
	if p.master != nil {
		_, _ = p.master.Write([]byte("\x03\x03"))
		_ = p.master.Close()
	}
	if p.cmd != nil && p.cmd.Process != nil {
		_ = p.cmd.Process.Signal(syscall.SIGTERM)
		go func(proc *os.Process, done <-chan struct{}) {
			select {
			case <-done:
			case <-time.After(1500 * time.Millisecond):
				_ = proc.Kill()
			}
		}(p.cmd.Process, p.done)
	}
}

func (m *Manager) ensurePTY(ws, continueID string) (*ptyProc, error) {
	var curCredsMod time.Time
	if fi, serr := os.Stat(m.credsPath()); serr == nil {
		curCredsMod = fi.ModTime()
	}
	m.mu.Lock()
	if m.proc != nil {
		select {
		case <-m.proc.done:
			m.proc = nil
		default:
			credsChanged := !curCredsMod.IsZero() && !curCredsMod.Equal(m.proc.credsMtime)
			// Reuse if same workspace, compatible continue ID, and credentials haven't changed since launch.
			if !credsChanged && m.proc.wsDir == ws && (continueID == "" || m.proc.chatID == continueID) {
				p := m.proc
				m.mu.Unlock()
				return p, nil
			}
			m.stopProcLocked()
		}
	}

	bin, err := m.ResolveBinary()
	if err != nil {
		m.lastErr = err.Error()
		m.mu.Unlock()
		return nil, err
	}
	// Ensure Freebuff's terminal command broker resolves our wrapper script instead of ld-linux-aarch64.so.1.
	m.ensureBrokerPatch()
	// Sync Aura's local HTTP MCP servers into ~/.agents/mcp.json (Freebuff strict schema) before launch.
	_, _ = acpagent.SyncFreebuffMCPConfig(m.HomeDir)

	_ = os.MkdirAll(ws, 0755)
	args := []string{"--cwd", ws}
	if continueID != "" && !strings.HasPrefix(continueID, "fb_new_") {
		args = append(args, "--continue", continueID)
	}
	if m.hasTrustedMCPConfig(ws) {
		args = append(args, "--trust-agents")
	}
	cmd := exec.Command(bin, args...)
	cmd.Dir = ws
	cmd.Env = m.cleanEnv(bin)

	master, err := startInPTY(cmd, 120, 40)
	if err != nil {
		m.lastErr = err.Error()
		m.mu.Unlock()
		return nil, err
	}
	p := &ptyProc{
		cmd:        cmd,
		master:     master,
		wsDir:      ws,
		chatID:     continueID,
		startedAt:  time.Now(),
		credsMtime: curCredsMod,
		readyCh:    make(chan struct{}),
		done:       make(chan struct{}),
	}
	m.proc = p
	m.gen++
	gen := m.gen
	m.lastErr = ""
	m.mu.Unlock()
	m.logf("started freebuff PTY pid=%d cwd=%s", cmd.Process.Pid, ws)

	// Drain PTY continuously so child never blocks on stdout buffer.
	go func() {
		buf := make([]byte, 8192)
		tail := ""
		tookOver := false
		for {
			n, rerr := master.Read(buf)
			if n > 0 {
				cleaned := strings.Join(strings.Fields(ansiRegex.ReplaceAllString(string(buf[:n]), " ")), " ")
				tail = tail + " " + cleaned
				if len(tail) > 2048 {
					tail = tail[len(tail)-2048:]
				}
				low := strings.ToLower(tail)
				if !tookOver && (strings.Contains(low, "take over") || strings.Contains(low, "allows one session")) {
					tookOver = true
					go func() {
						time.Sleep(250 * time.Millisecond)
						p.writeMu.Lock()
						_, _ = p.master.Write([]byte("\r"))
						p.writeMu.Unlock()
					}()
				}
				if strings.Contains(low, "enter a coding task") || strings.Contains(low, "add to the current task") || strings.Contains(low, "/model to change") || strings.Contains(low, "session active") {
					p.readyOnce.Do(func() { close(p.readyCh) })
				}
				if strings.Contains(low, "appears to be invalid") || strings.Contains(low, "please log in again") || strings.Contains(low, "press enter to login") {
					var credsMod time.Time
					if fi, serr := os.Stat(m.credsPath()); serr == nil {
						credsMod = fi.ModTime()
					}
					m.mu.Lock()
					m.authInvalid = true
					m.authErrMsg = "Freebuff session expired — tap Sign in to log in again."
					m.credsMtime = credsMod
					m.mu.Unlock()
				}
				if u := extractLoginURL(cleaned); u != "" {
					m.authMu.Lock()
					if m.loginFlow.Status == "pending" {
						m.loginFlow.URL = u
					}
					m.authMu.Unlock()
				}
			}
			if rerr != nil {
				return
			}
		}
	}()
	go func() {
		werr := cmd.Wait()
		close(p.done)
		_ = master.Close()
		m.mu.Lock()
		if m.gen == gen {
			m.proc = nil
			if werr != nil {
				m.lastErr = werr.Error()
			}
		}
		m.mu.Unlock()
		errTxt := ""
		if werr != nil {
			errTxt = werr.Error()
		}
		m.logf("freebuff PTY exited: %s", errTxt)
		attention.Default().AgentGone(attention.Freebuff, errTxt)
		m.broadcastState("exited", errTxt)
	}()

	m.broadcastState("started", "")
	return p, nil
}

func extractLoginURL(s string) string {
	for _, match := range urlRegex.FindAllString(s, -1) {
		low := strings.ToLower(match)
		if strings.Contains(low, "freebuff") || strings.Contains(low, "codebuff") || strings.Contains(low, "login") || strings.Contains(low, "auth") {
			return strings.TrimRight(match, ".,;:)")
		}
	}
	return ""
}

// Stop stops the PTY and pending login processes.
func (m *Manager) Stop() {
	m.authMu.Lock()
	if m.loginStop != nil {
		m.loginStop()
		m.loginStop = nil
	}
	m.authMu.Unlock()

	m.evMu.Lock()
	for sid, cancel := range m.activeTurns {
		cancel()
		delete(m.activeTurns, sid)
	}
	m.evMu.Unlock()

	m.mu.Lock()
	m.stopProcLocked()
	m.mu.Unlock()
	attention.Default().AgentGone(attention.Freebuff, "")
	m.broadcastState("stopped", "")
}

// StopAll mirrors the shutdown method of other bridge managers.
func (m *Manager) StopAll() { m.Stop() }

// AnswerAttention handles notification replies (Freebuff PTY runs autonomously).
func (m *Manager) AnswerAttention(a attention.Answer) error {
	return errors.New("freebuff does not have pending approvals")
}

// --- Reading Freebuff chat files ---

func readChatMessages(chatDir string) ([]freebuffChatMsg, error) {
	raw, err := os.ReadFile(filepath.Join(chatDir, "chat-messages.json"))
	if err != nil {
		return nil, err
	}
	var msgs []freebuffChatMsg
	if err := json.Unmarshal(raw, &msgs); err != nil {
		return nil, err
	}
	return msgs, nil
}

func toStoredMessages(msgs []freebuffChatMsg, modelID string) []acpagent.StoredMessage {
	out := make([]acpagent.StoredMessage, 0, len(msgs))
	baseTs := time.Now().UnixMilli() - int64(len(msgs))*1000
	for i, msg := range msgs {
		role := "assistant"
		if msg.Variant == "user" {
			role = "user"
		}
		content, thought := extractMsgParts(msg)
		var tools []acpagent.StoredTool
		for bi, blk := range msg.Blocks {
			if blk.Type != "tool" {
				continue
			}
			callID := blk.ToolCallID
			if callID == "" {
				callID = fmt.Sprintf("fb_tool_%d_%d", i, bi)
			}
			title, kind, status := describeFreebuffTool(blk, msg.IsComplete)
			tools = append(tools, acpagent.StoredTool{
				ID:     callID,
				Name:   blk.ToolName,
				Title:  title,
				Kind:   kind,
				Status: status,
				Output: truncateToolOutput(blk.Output),
			})
		}
		id := msg.ID
		if id == "" {
			id = fmt.Sprintf("fb_%d", i)
		}
		out = append(out, acpagent.StoredMessage{
			ID:        id,
			Role:      role,
			Content:   content,
			Thought:   thought,
			Tools:     tools,
			ModelID:   modelID,
			CreatedAt: baseTs + int64(i)*1000,
			Streaming: role == "assistant" && !msg.IsComplete,
		})
	}
	return out
}

func (m *Manager) listChats() []acpagent.StoredSession {
	root := m.projectsRoot()
	projEntries, err := os.ReadDir(root)
	if err != nil {
		return nil
	}
	out := []acpagent.StoredSession{}
	for _, pe := range projEntries {
		if !pe.IsDir() {
			continue
		}
		chatsDir := filepath.Join(root, pe.Name(), "chats")
		chatEntries, err := os.ReadDir(chatsDir)
		if err != nil {
			continue
		}
		for _, ce := range chatEntries {
			if !ce.IsDir() {
				continue
			}
			cdir := filepath.Join(chatsDir, ce.Name())
			fi, err := os.Stat(filepath.Join(cdir, "chat-messages.json"))
			if err != nil {
				continue
			}
			title := ce.Name()
			if raw, err := os.ReadFile(filepath.Join(cdir, "chat-title.txt")); err == nil {
				if t := strings.TrimSpace(string(raw)); t != "" {
					title = t
				}
			} else if raw, err := os.ReadFile(filepath.Join(cdir, "chat-meta.json")); err == nil {
				var meta freebuffChatMeta
				if json.Unmarshal(raw, &meta) == nil && strings.TrimSpace(meta.FirstPrompt) != "" {
					title = strings.TrimSpace(meta.FirstPrompt)
				}
			}
			created := fi.ModTime().UnixMilli()
			if t, err := time.Parse("2006-01-02T15-04-05.000Z", ce.Name()); err == nil {
				created = t.UnixMilli()
			}
			id := pe.Name() + "/" + ce.Name()
			m.evMu.Lock()
			_, running := m.activeTurns[id]
			m.chatDirs[id] = cdir
			m.evMu.Unlock()
			out = append(out, acpagent.StoredSession{
				ID:           id,
				Title:        title,
				WorkspaceDir: m.effectiveWorkspace(""),
				ModelID:      m.curModel,
				CreatedAt:    created,
				UpdatedAt:    fi.ModTime().UnixMilli(),
				Running:      running,
			})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].UpdatedAt > out[j].UpdatedAt })
	return out
}

func (m *Manager) findChatDir(sessionID string) string {
	m.evMu.Lock()
	if d, ok := m.chatDirs[sessionID]; ok {
		m.evMu.Unlock()
		return d
	}
	m.evMu.Unlock()
	if strings.Contains(sessionID, "/") {
		parts := strings.SplitN(sessionID, "/", 2)
		d := filepath.Join(m.projectsRoot(), parts[0], "chats", parts[1])
		if _, err := os.Stat(d); err == nil {
			return d
		}
	}
	return ""
}

func newestChatDir(chatsRoot string) (string, time.Time) {
	entries, err := os.ReadDir(chatsRoot)
	if err != nil {
		return "", time.Time{}
	}
	bestDir := ""
	var bestTime time.Time
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		cdir := filepath.Join(chatsRoot, e.Name())
		fi, err := os.Stat(cdir)
		if err != nil {
			continue
		}
		if fi.ModTime().After(bestTime) {
			bestTime = fi.ModTime()
			bestDir = cdir
		}
	}
	return bestDir, bestTime
}

// --- WebSocket & Events ---

func (m *Manager) emitSessionEventLocked(sid, turnID, evType string, ts int64, payload map[string]interface{}) {
	raw, _ := json.Marshal(map[string]interface{}{
		"method": "session/event",
		"params": map[string]interface{}{
			"sessionId": sid,
			"turnId":    turnID,
			"type":      evType,
			"timestamp": ts,
			"payload":   payload,
		},
	})
	m.appendLocked(raw, "")
}

func (m *Manager) appendLocked(raw []byte, key string) int64 {
	seq := m.nextSeq
	m.nextSeq++
	frame, _ := json.Marshal(struct {
		Type string          `json:"type"`
		Seq  int64           `json:"seq"`
		Key  string          `json:"key,omitempty"`
		Data json.RawMessage `json:"data"`
	}{"bridge_line", seq, key, raw})
	m.events = append(m.events, wsEvent{seq: seq, frame: frame})
	m.evBytes += len(frame)
	drop := 0
	for len(m.events)-drop > maxBufferedEvents || (m.evBytes > maxBufferedBytes && len(m.events)-drop > 1) {
		m.evBytes -= len(m.events[drop].frame)
		drop++
	}
	if drop > 0 {
		m.events = append([]wsEvent(nil), m.events[drop:]...)
	}
	for sub := range m.subs {
		sub.send(frame)
	}
	return seq
}

func (m *Manager) stateFrame(event, errText string) []byte {
	m.mu.Lock()
	running := m.proc != nil
	if running {
		select {
		case <-m.proc.done:
			running = false
		default:
		}
	}
	gen := m.gen
	m.mu.Unlock()
	m.evMu.Lock()
	bufStart := m.nextSeq
	if len(m.events) > 0 {
		bufStart = m.events[0].seq
	}
	nextSeq := m.nextSeq
	m.evMu.Unlock()
	b, _ := json.Marshal(map[string]interface{}{
		"type":  "bridge_state",
		"event": event,
		"error": errText,
		"state": map[string]interface{}{
			"running":      running,
			"generation":   gen,
			"buffer_start": bufStart,
			"next_seq":     nextSeq,
			"pending":      []interface{}{},
		},
	})
	return b
}

func (m *Manager) broadcastState(event, errText string) {
	frame := m.stateFrame(event, errText)
	m.evMu.Lock()
	for sub := range m.subs {
		sub.send(frame)
	}
	m.evMu.Unlock()
}

// --- HTTP Routes (same contract as pkg/acpagent) ---

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// ServeHTTP routes /api/freebuff/*.
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := strings.TrimPrefix(r.URL.Path, "/api/freebuff")
	switch {
	case path == "/ws":
		m.serveWS(w, r)
	case path == "/status" && r.Method == http.MethodGet:
		m.handleStatus(w, r)
	case path == "/start" && r.Method == http.MethodPost:
		ws := m.effectiveWorkspace("")
		if _, err := m.ensurePTY(ws, ""); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/restart" && r.Method == http.MethodPost:
		m.Stop()
		ws := m.effectiveWorkspace("")
		if _, err := m.ensurePTY(ws, ""); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/stop" && r.Method == http.MethodPost:
		m.Stop()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/auth/status" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, m.authStatus())
	case path == "/auth/login" && r.Method == http.MethodPost:
		m.handleAuthLogin(w, r)
	case path == "/auth/login/status" && r.Method == http.MethodGet:
		auth := m.authStatus()
		m.authMu.Lock()
		cur := m.loginFlow
		if auth.SignedIn && cur.Status == "pending" && cur.URL == "" {
			cur = auth
			cur.Status = "ready"
			cur.Success = true
			m.loginFlow = cur
		} else if cur.Status == "" {
			cur = auth
		}
		m.authMu.Unlock()
		writeJSON(w, http.StatusOK, cur)
	case path == "/auth/logout" && r.Method == http.MethodPost:
		_ = os.Remove(m.credsPath())
		m.Stop()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/models" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success": true,
			"models":  defaultModels,
			"modes":   defaultModes,
			"model":   m.curModel,
			"mode":    m.curMode,
		})
	case path == "/model" && r.Method == http.MethodPost:
		var body struct {
			ModelID string `json:"model_id"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
		if mid := strings.TrimSpace(body.ModelID); mid != "" {
			m.mu.Lock()
			m.curModel = mid
			m.mu.Unlock()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "model": m.curModel})
	case path == "/mode" && r.Method == http.MethodPost:
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "mode": m.curMode})
	case path == "/sessions" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":  true,
			"sessions": m.listChats(),
		})
	case path == "/session/new" && r.Method == http.MethodPost:
		var body struct {
			WorkspaceDir string `json:"workspace_dir"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
		ws := m.effectiveWorkspace(body.WorkspaceDir)
		id := "fb_new_" + uuid.NewString()
		now := time.Now().UnixMilli()
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success": true,
			"session": acpagent.StoredSession{
				ID:           id,
				Title:        "New Freebuff Chat",
				WorkspaceDir: ws,
				ModelID:      m.curModel,
				CreatedAt:    now,
				UpdatedAt:    now,
			},
			"models": defaultModels,
			"modes":  defaultModes,
			"model":  m.curModel,
			"mode":   m.curMode,
		})
	case path == "/session/read" && r.Method == http.MethodPost:
		var body struct {
			SessionID string `json:"session_id"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
		m.evMu.Lock()
		_, isRunning := m.activeTurns[body.SessionID]
		m.evMu.Unlock()
		cdir := m.findChatDir(body.SessionID)
		if cdir == "" {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "running": isRunning, "messages": []interface{}{}})
			return
		}
		rawMsgs, err := readChatMessages(cdir)
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "running": isRunning, "messages": []interface{}{}})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":  true,
			"running":  isRunning,
			"messages": toStoredMessages(rawMsgs, m.curModel),
		})
	case path == "/session/prompt" && r.Method == http.MethodPost:
		m.handlePrompt(w, r)
	case path == "/session/cancel" && r.Method == http.MethodPost:
		var body struct {
			SessionID string `json:"session_id"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
		m.evMu.Lock()
		if cancel := m.activeTurns[body.SessionID]; cancel != nil {
			cancel()
		}
		m.evMu.Unlock()
		m.mu.Lock()
		if m.proc != nil && m.proc.master != nil {
			_, _ = m.proc.master.Write([]byte("\x03"))
		}
		m.mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/session/delete" && r.Method == http.MethodPost:
		var body struct {
			SessionID string `json:"session_id"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
		if cdir := m.findChatDir(body.SessionID); cdir != "" {
			_ = os.RemoveAll(cdir)
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/requests" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "requests": []interface{}{}})
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown freebuff endpoint"})
	}
}

func (m *Manager) handleStatus(w http.ResponseWriter, r *http.Request) {
	bin, err := m.ResolveBinary()
	auth := m.authStatus()
	resp := map[string]interface{}{
		"success":         true,
		"agent":           "freebuff",
		"display_name":    "Freebuff",
		"workspace_dir":   m.effectiveWorkspace(""),
		"supports_oauth":  true,
		"login_hint":      "Sign in to Freebuff (browser link) to unlock free models.",
		"models":          defaultModels,
		"modes":           defaultModes,
		"model":           m.curModel,
		"mode":            m.curMode,
		"signed_in":       auth.SignedIn,
		"auth_required":   !auth.SignedIn,
		"auth_detail":     auth.Detail,
		"active_provider": "freebuff",
		"user":            auth.User,
		"logs":            m.recentLogs(20),
	}
	if err != nil {
		resp["installed"] = false
		resp["running"] = false
		resp["error"] = err.Error()
		writeJSON(w, http.StatusOK, resp)
		return
	}
	resp["installed"] = true
	resp["binary"] = bin
	m.mu.Lock()
	running := m.proc != nil
	if running {
		select {
		case <-m.proc.done:
			running = false
		default:
			resp["uptime_seconds"] = int(time.Since(m.proc.startedAt).Seconds())
		}
	}
	if m.lastErr != "" && !running {
		resp["error"] = m.lastErr
	}
	m.mu.Unlock()
	resp["running"] = running
	resp["mcp_count"] = len(acpagent.LoadLocalAuraMCPServers(m.HomeDir))
	writeJSON(w, http.StatusOK, resp)
}

func (m *Manager) handleAuthLogin(w http.ResponseWriter, r *http.Request) {
	bin, err := m.ResolveBinary()
	if err != nil {
		writeJSON(w, http.StatusOK, acpagent.AuthState{Success: false, Status: "error", Error: err.Error()})
		return
	}
	lctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	m.authMu.Lock()
	if m.loginStop != nil {
		m.loginStop()
	}
	m.loginStop = cancel
	m.loginFlow = acpagent.AuthState{
		Success: true,
		Status:  "pending",
		Method:  "freebuff-login",
		Detail:  "Starting Freebuff login…",
	}
	m.authMu.Unlock()

	go func() {
		defer cancel()
		cmd := exec.CommandContext(lctx, bin, "login")
		cmd.Env = m.cleanEnv(bin)
		stdout, err1 := cmd.StdoutPipe()
		stderr, err2 := cmd.StderrPipe()
		if err1 != nil || err2 != nil || cmd.Start() != nil {
			m.authMu.Lock()
			m.loginFlow = acpagent.AuthState{Success: false, Status: "error", Error: "Failed to launch freebuff login"}
			m.authMu.Unlock()
			return
		}
		scan := func(rd interface{ Read([]byte) (int, error) }) {
			sc := bufio.NewScanner(rd)
			for sc.Scan() {
				line := ansiRegex.ReplaceAllString(sc.Text(), "")
				if u := extractLoginURL(line); u != "" {
					m.authMu.Lock()
					if m.loginFlow.Status == "pending" {
						m.loginFlow.URL = u
					}
					m.authMu.Unlock()
				}
			}
		}
		go scan(stdout)
		go scan(stderr)
		_ = cmd.Wait()
		m.mu.Lock()
		m.authInvalid = false
		m.authErrMsg = ""
		m.stopProcLocked()
		m.mu.Unlock()
		st := m.authStatus()
		m.authMu.Lock()
		if st.SignedIn {
			m.loginFlow = st
			m.loginFlow.Status = "ready"
			m.loginFlow.Success = true
		} else {
			m.loginFlow = acpagent.AuthState{Success: false, Status: "error", Error: "Freebuff login did not complete."}
		}
		m.authMu.Unlock()
	}()

	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		m.authMu.Lock()
		cur := m.loginFlow
		m.authMu.Unlock()
		if cur.URL != "" || cur.Status == "error" || cur.Status == "ready" {
			writeJSON(w, http.StatusOK, cur)
			return
		}
		time.Sleep(250 * time.Millisecond)
	}
	m.authMu.Lock()
	cur := m.loginFlow
	m.authMu.Unlock()
	writeJSON(w, http.StatusOK, cur)
}

func (m *Manager) handlePrompt(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID    string `json:"session_id"`
		Text         string `json:"text"`
		WorkspaceDir string `json:"workspace_dir"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<20)).Decode(&body); err != nil || strings.TrimSpace(body.Text) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"text\"}"})
		return
	}
	sid := strings.TrimSpace(body.SessionID)
	if sid == "" {
		sid = "fb_new_" + uuid.NewString()
	}
	ws := m.effectiveWorkspace(body.WorkspaceDir)
	turnID := "t_" + uuid.NewString()
	now := time.Now().UnixMilli()

	turnCtx, cancel := context.WithCancel(context.Background())
	m.evMu.Lock()
	if prev := m.activeTurns[sid]; prev != nil {
		prev()
	}
	m.activeTurns[sid] = cancel
	m.emitSessionEventLocked(sid, turnID, "turn.started", now, map[string]interface{}{"input": body.Text})
	m.evMu.Unlock()
	attention.Default().TurnStarted(attention.Freebuff, sid)

	go m.runTurn(turnCtx, sid, turnID, body.Text, ws)

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":    true,
		"session_id": sid,
		"turn_id":    turnID,
	})
}

func (m *Manager) runTurn(ctx context.Context, sid, turnID, text, ws string) {
	type emittedTool struct {
		status string
		title  string
		kind   string
		out    string
	}
	emittedTools := map[string]emittedTool{}
	finish := func(status, finalTxt, finalThought, errText string) {
		endTs := time.Now().UnixMilli()
		m.evMu.Lock()
		delete(m.activeTurns, sid)
		// Close any tools still marked RUNNING so cards never stay stuck spinning.
		finalToolStatus := "SUCCESS"
		if status == "failed" || status == "cancelled" {
			finalToolStatus = "FAILED"
		}
		for callID, et := range emittedTools {
			if et.status == "RUNNING" {
				m.emitSessionEventLocked(sid, turnID, "tool.update", endTs, map[string]interface{}{
					"toolCallId": callID,
					"title":      et.title,
					"kind":       et.kind,
					"status":     finalToolStatus,
					"output":     et.out,
				})
			}
		}
		evType := "turn.completed"
		payload := map[string]interface{}{"resultType": status, "response": finalTxt, "thought": finalThought}
		if status == "failed" {
			evType = "turn.failed"
			payload = map[string]interface{}{"error": errText}
		}
		m.emitSessionEventLocked(sid, turnID, evType, endTs, payload)
		m.evMu.Unlock()

		st := attention.Done
		if status == "cancelled" {
			st = attention.Stopped
		} else if status == "failed" {
			st = attention.Failed
		}
		attention.Default().TurnEnded(attention.Freebuff, sid, st, finalTxt, errText)
	}

	continueID := ""
	chatDir := m.findChatDir(sid)
	if chatDir != "" {
		continueID = filepath.Base(chatDir)
	}
	// Snapshot baseline message count before sending.
	baselineCount := 0
	if chatDir != "" {
		if msgs, err := readChatMessages(chatDir); err == nil {
			baselineCount = len(msgs)
		}
	}
	chatsRoot := m.chatsRootForWorkspace(ws)
	beforeSend := time.Now()

	p, err := m.ensurePTY(ws, continueID)
	if err != nil {
		finish("failed", "", "", err.Error())
		return
	}
	// Wait for the Freebuff TUI input prompt to become ready (up to 8s) so early keystrokes aren't dropped.
	select {
	case <-p.readyCh:
		select {
		case <-time.After(450 * time.Millisecond):
		case <-ctx.Done():
			finish("cancelled", "", "", "")
			return
		}
	case <-time.After(8 * time.Second):
	case <-p.done:
		finish("failed", "", "", "Freebuff exited before becoming ready.")
		return
	case <-ctx.Done():
		finish("cancelled", "", "", "")
		return
	}

	// Send single-line sanitized prompt in 512-byte chunks (avoid PTY line-buffer truncation on long Aura expansions).
	cleanPrompt := strings.ReplaceAll(strings.TrimSpace(text), "\r\n", " ")
	cleanPrompt = strings.ReplaceAll(cleanPrompt, "\n", " ")
	p.writeMu.Lock()
	var werr error
	data := []byte(cleanPrompt)
	for off := 0; off < len(data); off += 512 {
		end := off + 512
		if end > len(data) {
			end = len(data)
		}
		if _, werr = p.master.Write(data[off:end]); werr != nil {
			break
		}
		if end < len(data) {
			time.Sleep(15 * time.Millisecond)
		}
	}
	if werr == nil {
		time.Sleep(220 * time.Millisecond)
		_, werr = p.master.Write([]byte("\r"))
	}
	p.writeMu.Unlock()
	if werr != nil {
		finish("failed", "", "", "PTY write failed: "+werr.Error())
		return
	}

	// Poll chat-messages.json for streaming deltas/replacements, live tool blocks, reasoning & completion.
	lastText := ""
	lastThought := ""
	emitText := func(txt, thought string) {
		nowTs := time.Now().UnixMilli()
		m.evMu.Lock()
		if thought != lastThought {
			if strings.HasPrefix(thought, lastThought) {
				m.emitSessionEventLocked(sid, turnID, "thought.delta", nowTs, map[string]interface{}{"delta": thought[len(lastThought):]})
			} else {
				m.emitSessionEventLocked(sid, turnID, "thought.replace", nowTs, map[string]interface{}{"text": thought})
			}
			lastThought = thought
		}
		if txt != lastText {
			if strings.HasPrefix(txt, lastText) {
				m.emitSessionEventLocked(sid, turnID, "text.delta", nowTs, map[string]interface{}{"delta": txt[len(lastText):]})
			} else {
				m.emitSessionEventLocked(sid, turnID, "text.replace", nowTs, map[string]interface{}{"text": txt})
			}
			lastText = txt
		}
		m.evMu.Unlock()
	}
	ticker := time.NewTicker(350 * time.Millisecond)
	defer ticker.Stop()
	timeout := time.NewTimer(6 * time.Minute)
	defer timeout.Stop()

	for {
		select {
		case <-ctx.Done():
			finish("cancelled", lastText, lastThought, "")
			return
		case <-p.done:
			if chatDir != "" {
				if msgs, err := readChatMessages(chatDir); err == nil && len(msgs) > baselineCount {
					last := msgs[len(msgs)-1]
					if last.Variant == "ai" && last.IsComplete {
						txt, thought := extractMsgParts(last)
						emitText(txt, thought)
						finish("completed", txt, thought, "")
						return
					}
				}
			}
			finish("failed", lastText, lastThought, "Freebuff session exited before replying.")
			return
		case <-timeout.C:
			finish("failed", lastText, lastThought, "Freebuff reply timed out.")
			return
		case <-ticker.C:
			m.mu.Lock()
			expired := m.authInvalid
			expMsg := m.authErrMsg
			m.mu.Unlock()
			if expired {
				if expMsg == "" {
					expMsg = "Freebuff session expired — tap Sign in to log in again."
				}
				finish("failed", lastText, lastThought, expMsg)
				return
			}
			if chatDir == "" {
				d, mt := newestChatDir(chatsRoot)
				if d != "" && !mt.Before(beforeSend.Add(-2*time.Second)) {
					chatDir = d
					p.chatID = filepath.Base(d)
					m.evMu.Lock()
					m.chatDirs[sid] = d
					m.evMu.Unlock()
				}
				continue
			}
			msgs, err := readChatMessages(chatDir)
			if err != nil || len(msgs) <= baselineCount {
				continue
			}
			// Find newest AI message after baseline.
			for i := len(msgs) - 1; i >= baselineCount; i-- {
				if msgs[i].Variant != "ai" {
					continue
				}
				for bi, blk := range msgs[i].Blocks {
					if blk.Type != "tool" {
						continue
					}
					callID := blk.ToolCallID
					if callID == "" {
						callID = fmt.Sprintf("fb_tool_%d_%d", i, bi)
					}
					title, kind, status := describeFreebuffTool(blk, msgs[i].IsComplete)
					outText := truncateToolOutput(blk.Output)
					prev, seen := emittedTools[callID]
					if seen && prev.status == status && prev.title == title && len(prev.out) == len(outText) {
						continue
					}
					emittedTools[callID] = emittedTool{status: status, title: title, kind: kind, out: outText}
					m.evMu.Lock()
					m.emitSessionEventLocked(sid, turnID, "tool.update", time.Now().UnixMilli(), map[string]interface{}{
						"toolCallId": callID,
						"title":      title,
						"kind":       kind,
						"status":     status,
						"output":     outText,
					})
					m.evMu.Unlock()
					if status == "RUNNING" {
						stepKind := "tool"
						switch kind {
						case "execute":
							stepKind = "run"
						case "read":
							stepKind = "read"
						case "edit":
							stepKind = "edit"
						case "fetch":
							stepKind = "web"
						}
						attention.Default().SetStep(attention.Freebuff, sid, stepKind, title)
					}
				}
				txt, thought := extractMsgParts(msgs[i])
				emitText(txt, thought)
				if msgs[i].IsComplete {
					finish("completed", txt, thought, "")
					return
				}
				break
			}
		}
	}
}

func isReasoningBlock(blk freebuffChatBlock) bool {
	tt := strings.ToLower(strings.TrimSpace(blk.TextType))
	return tt == "reasoning" || tt == "thinking" || tt == "thought"
}

func extractMsgParts(msg freebuffChatMsg) (content, thought string) {
	var csb, tsb strings.Builder
	if msg.Content != "" {
		csb.WriteString(msg.Content)
	}
	for _, blk := range msg.Blocks {
		if blk.Type != "text" || blk.Content == "" {
			continue
		}
		if isReasoningBlock(blk) {
			if tsb.Len() > 0 {
				tsb.WriteString("\n\n")
			}
			tsb.WriteString(blk.Content)
			continue
		}
		if blk.Content != msg.Content {
			if csb.Len() > 0 {
				csb.WriteString("\n\n")
			}
			csb.WriteString(blk.Content)
		}
	}
	return csb.String(), tsb.String()
}

func (m *Manager) hasTrustedMCPConfig(ws string) bool {
	candidates := []string{
		filepath.Join(ws, ".agents", "mcp.json"),
		filepath.Join(filepath.Dir(ws), ".agents", "mcp.json"),
		filepath.Join(m.HomeDir, ".agents", "mcp.json"),
	}
	for _, p := range candidates {
		if fi, err := os.Stat(p); err == nil && !fi.IsDir() {
			return true
		}
	}
	return false
}

// ensureBrokerPatch fixes Freebuff's bundled Bun terminal-command broker on Android/Termux.
// When launched via ld-linux-aarch64.so.1, process.execPath points to ld-linux instead of freebuff,
// breaking run_terminal_command with "unrecognized option '--terminal-command-broker'".
// Replacing process.execPath with process.env.FBB (exact 16-byte swap) lets ~/.local/bin/freebuff
// pass its own wrapper path without shifting any ELF or Bun offsets.
func (m *Manager) ensureBrokerPatch() {
	if runtime.GOOS != "android" {
		return
	}
	binPath := filepath.Join(m.HomeDir, ".config", "manicode", "freebuff")
	raw, err := os.ReadFile(binPath)
	if err != nil {
		return
	}
	target := []byte("function l7A(){return{executable:process.execPath,")
	repl := []byte("function l7A(){return{executable:process.env.FBB ,")
	if len(target) != len(repl) || bytes.Count(raw, target) != 1 {
		return
	}
	idx := bytes.Index(raw, target)
	f, err := os.OpenFile(binPath, os.O_WRONLY, 0)
	if err != nil {
		return
	}
	_, _ = f.WriteAt(repl, int64(idx))
	_ = f.Close()
}

func describeFreebuffTool(blk freebuffChatBlock, msgComplete bool) (title, kind, status string) {
	name := strings.TrimSpace(blk.ToolName)
	if name == "" {
		name = "tool"
	}
	var inp map[string]interface{}
	_ = json.Unmarshal(blk.Input, &inp)
	title = name
	switch name {
	case "run_terminal_command":
		kind = "execute"
		if cmd, ok := inp["command"].(string); ok && strings.TrimSpace(cmd) != "" {
			title = strings.TrimSpace(cmd)
		}
	case "write_file", "str_replace", "edit_file":
		kind = "edit"
		if p, ok := inp["path"].(string); ok && strings.TrimSpace(p) != "" {
			title = name + ": " + strings.TrimSpace(p)
		}
	case "read_files", "list_directory", "find_files", "code_search":
		kind = "read"
		if p, ok := inp["path"].(string); ok && strings.TrimSpace(p) != "" {
			title = name + ": " + strings.TrimSpace(p)
		} else if q, ok := inp["query"].(string); ok && strings.TrimSpace(q) != "" {
			title = name + ": " + strings.TrimSpace(q)
		}
	case "web_search", "read_docs":
		kind = "fetch"
		if q, ok := inp["query"].(string); ok && strings.TrimSpace(q) != "" {
			title = name + ": " + strings.TrimSpace(q)
		}
	default:
		kind = "tool"
	}
	if len(title) > 120 {
		title = title[:117] + "..."
	}
	if blk.Output != "" {
		low := strings.ToLower(blk.Output)
		if strings.Contains(low, "broker failed") || strings.Contains(low, "unrecognized option") || strings.Contains(low, "error:") {
			status = "FAILED"
		} else {
			status = "SUCCESS"
		}
	} else if msgComplete {
		status = "SUCCESS"
	} else {
		status = "RUNNING"
	}
	return title, kind, status
}

func truncateToolOutput(out string) string {
	const limit = 2000
	if len(out) <= limit {
		return out
	}
	return out[:limit] + "\n... (truncated)"
}

func (m *Manager) serveWS(w http.ResponseWriter, r *http.Request) {
	since, err := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	if err != nil {
		since = -1
	}
	conn, err := wsUpgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	_ = conn.UnderlyingConn().SetDeadline(time.Time{})
	conn.SetReadLimit(1 << 20)

	sub := &subscriber{conn: conn, ch: make(chan []byte, maxBufferedEvents+256), done: make(chan struct{})}
	attached := m.stateFrame("attached", "")
	m.evMu.Lock()
	sub.send(attached)
	if since >= 0 {
		for _, ev := range m.events {
			if ev.seq >= since {
				sub.send(ev.frame)
			}
		}
	}
	m.subs[sub] = struct{}{}
	m.evMu.Unlock()

	go sub.writeLoop()
	defer func() {
		m.evMu.Lock()
		delete(m.subs, sub)
		m.evMu.Unlock()
		sub.close()
	}()
	for {
		if _, _, err := conn.ReadMessage(); err != nil {
			return
		}
	}
}
