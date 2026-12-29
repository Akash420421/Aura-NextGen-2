// Package acpagent hosts stdio ACP v1 coding agents (Kilo)
// behind one normalized REST + WebSocket contract at /api/<agent>/.
//
// Endpoints:
//
//	GET    /status
//	POST   /start | /restart | /stop
//	GET    /auth/status
//	POST   /auth/login              (starts device OAuth or saves provider config)
//	GET    /auth/login/status
//	POST   /auth/logout
//	GET    /models
//	POST   /model                   {"session_id"?, "model_id"}
//	POST   /mode                    {"session_id"?, "mode_id"}
//	GET    /sessions?workspace=...
//	POST   /session/new             {"workspace_dir"?, "model_id"?, "mode_id"?}
//	POST   /session/read            {"session_id"}
//	POST   /session/prompt          {"session_id", "text", "workspace_dir"?, "model_id"?, "mode_id"?}
//	POST   /session/cancel          {"session_id"}
//	POST   /session/delete          {"session_id"}
//	GET    /requests
//	POST   /requests/<key>/reply    {"result": ...} | {"outcome": "selected"|"cancelled", "optionId"?: "..."}
//	GET    /ws?since=N
package acpagent

import (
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
	"time"

	"gemini-server/pkg/acp"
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

var urlRegex = regexp.MustCompile(`https?://[^\s"'<>)\]]+`)

var wsUpgrader = websocket.Upgrader{
	CheckOrigin:     func(r *http.Request) bool { return true },
	ReadBufferSize:  32 << 10,
	WriteBufferSize: 32 << 10,
}

// ModelInfo describes one selectable model exposed to the app.
type ModelInfo struct {
	ID          string `json:"id"`
	DisplayName string `json:"display_name"`
	Description string `json:"description,omitempty"`
	Free        bool   `json:"free,omitempty"`
}

// ModeInfo describes one selectable session mode.
type ModeInfo struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

// ProviderPreset describes a configurable provider for agents that accept API keys / URLs (e.g. Kilo).
type ProviderPreset struct {
	ID           string   `json:"id"`
	Name         string   `json:"name"`
	BaseURL      string   `json:"base_url,omitempty"`
	DefaultModel string   `json:"default_model,omitempty"`
	Models       []string `json:"models,omitempty"`
	NeedsKey     bool     `json:"needs_key"`
	FreeNote     string   `json:"free_note,omitempty"`
	DocsURL      string   `json:"docs_url,omitempty"`
}

// AuthState is the normalized auth & login-flow status returned by /auth/*.
type AuthState struct {
	Success    bool   `json:"success"`
	SignedIn   bool   `json:"signed_in"`
	Status     string `json:"status"` // idle | pending | ready | error
	Method     string `json:"method,omitempty"`
	Provider   string `json:"provider,omitempty"`
	Model      string `json:"model,omitempty"`
	URL        string `json:"url,omitempty"`
	Code       string `json:"code,omitempty"`
	Detail     string `json:"detail,omitempty"`
	User       string `json:"user,omitempty"`
	Error      string `json:"error,omitempty"`
	NeedsSetup bool   `json:"needs_setup,omitempty"`
}

// LoginRequest is the body of POST /auth/login.
type LoginRequest struct {
	Method   string `json:"method,omitempty"`   // "oauth" | "device" | "provider" | "apikey"
	Provider string `json:"provider,omitempty"` // e.g. "openrouter", "google", "groq", "ollama", "openai", "kilo"
	Model    string `json:"model,omitempty"`
	APIKey   string `json:"api_key,omitempty"`
	BaseURL  string `json:"base_url,omitempty"`
}

// StoredTool captures one tool call in a persisted turn.
type StoredTool struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	Title  string `json:"title,omitempty"`
	Kind   string `json:"kind,omitempty"`
	Status string `json:"status"` // RUNNING | SUCCESS | FAILED
	Output string `json:"output,omitempty"`
}

// StoredMessage captures one normalized user or assistant message in a session transcript.
type StoredMessage struct {
	ID        string       `json:"id"`
	Role      string       `json:"role"` // user | assistant
	Content   string       `json:"content"`
	Thought   string       `json:"thought,omitempty"`
	Tools     []StoredTool `json:"tools,omitempty"`
	Error     string       `json:"error,omitempty"`
	ModelID   string       `json:"model_id,omitempty"`
	CreatedAt int64        `json:"created_at"`
	Streaming bool         `json:"streaming,omitempty"`
}

// StoredSession holds session metadata persisted to disk.
type StoredSession struct {
	ID           string `json:"id"`
	Title        string `json:"title"`
	WorkspaceDir string `json:"workspace_dir,omitempty"`
	ModelID      string `json:"model_id,omitempty"`
	ModeID       string `json:"mode_id,omitempty"`
	CreatedAt    int64  `json:"created_at"`
	UpdatedAt    int64  `json:"updated_at"`
	Running      bool   `json:"running,omitempty"`
}

type sessionFile struct {
	Session  StoredSession   `json:"session"`
	Messages []StoredMessage `json:"messages"`
}

// PendingRequest is an ACP permission request waiting for the user.
type PendingRequest struct {
	Key       string                `json:"key"`
	SessionID string                `json:"session_id"`
	Method    string                `json:"method"`
	Params    acp.PermissionRequest `json:"params"`
	Received  time.Time             `json:"received"`
	replyCh   chan acp.PermissionResponse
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

// Spec configures one ACP-backed coding agent.
type Spec struct {
	ID               string
	DisplayName      string
	AttentionAgent   string
	Args             []string
	InitTimeout      time.Duration
	SupportsOAuth    bool
	AuthMethodID     string
	AllowAnonymous   bool
	PreferFreeModels bool
	DefaultFreeModel string
	DefaultModes     []ModeInfo
	DefaultModels    []ModelInfo
	ProviderPresets  []ProviderPreset
	DefaultBins      func(homeDir, prefix string) []string
	ExtraEnv         func(homeDir, prefix string) []string
	CheckAuth        func(homeDir string) AuthState
	StartLogin       func(ctx context.Context, m *Manager, req LoginRequest) AuthState
	Logout           func(ctx context.Context, m *Manager) error
	ReadConfigModel  func(homeDir string) (provider, model string)
	WriteModel       func(homeDir, modelID string) error
	LoginHint        string
	InstallHint      string
}

// Manager manages one ACP agent process, its sessions, transcripts, auth state, and WS stream.
type Manager struct {
	Spec         Spec
	HomeDir      string
	WorkspaceDir string
	BinPath      string

	mu       sync.Mutex
	client   *acp.Client
	gen      int64
	starting chan struct{}
	startErr error
	started  time.Time
	initRes  *acp.InitializeResult
	logs     []string
	version  string
	verBin   string

	evMu        sync.Mutex
	events      []wsEvent
	evBytes     int
	nextSeq     int64
	subs        map[*subscriber]struct{}
	pending     map[string]*PendingRequest
	reqCounter  int64
	liveModels  []ModelInfo
	liveModes   []ModeInfo
	hasModelOpt bool
	hasModeOpt  bool
	curModel    string
	curMode     string
	activeTurn  map[string]*activeTurnState
	attnBuf     map[string]string
	loadedSess  map[string]bool
	sessionCanc map[string]context.CancelFunc
	turnDone    map[string]chan struct{}
	aliasSess   map[string]string // real ACP sessionId -> stored Aura sessionId (after recovery)

	authMu    sync.Mutex
	loginFlow AuthState
	loginStop context.CancelFunc

	storeMu sync.Mutex
}

type activeTurnState struct {
	turnID    string
	assistant *StoredMessage
	startedAt int64
}

func NewManager(spec Spec, homeDir, workspaceDir, binPath string) *Manager {
	binPath = strings.TrimSpace(binPath)
	if binPath == "~" || strings.HasPrefix(binPath, "~/") {
		binPath = filepath.Join(homeDir, strings.TrimPrefix(binPath, "~"))
	}
	if spec.InitTimeout <= 0 {
		spec.InitTimeout = 120 * time.Second
	}
	defMode := ""
	if len(spec.DefaultModes) > 0 {
		defMode = spec.DefaultModes[0].ID
	}
	return &Manager{
		Spec:         spec,
		HomeDir:      homeDir,
		WorkspaceDir: workspaceDir,
		BinPath:      binPath,
		subs:         map[*subscriber]struct{}{},
		pending:      map[string]*PendingRequest{},
		liveModes:    append([]ModeInfo(nil), spec.DefaultModes...),
		curMode:      defMode,
		activeTurn:   map[string]*activeTurnState{},
		attnBuf:      map[string]string{},
		loadedSess:   map[string]bool{},
		sessionCanc:  map[string]context.CancelFunc{},
		turnDone:     map[string]chan struct{}{},
		aliasSess:    map[string]string{},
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

func (m *Manager) storeDir() string {
	return filepath.Join(m.HomeDir, ".local", "share", "aura-cli-agents", m.Spec.ID)
}

func (m *Manager) sessionsDir() string {
	return filepath.Join(m.storeDir(), "sessions")
}

func (m *Manager) prefsPath() string {
	return filepath.Join(m.storeDir(), "prefs.json")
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

// ResolveBinary returns the executable path for this agent.
func (m *Manager) ResolveBinary() (string, error) {
	cands := []string{}
	if m.BinPath != "" {
		cands = append(cands, m.BinPath)
	}
	if m.Spec.DefaultBins != nil {
		cands = append(cands, m.Spec.DefaultBins(m.HomeDir, m.termuxPrefix())...)
	}
	if p, err := exec.LookPath(m.Spec.ID); err == nil {
		cands = append(cands, p)
	}
	for _, c := range cands {
		if isExec(c) {
			return c, nil
		}
	}
	hint := m.Spec.InstallHint
	if hint == "" {
		hint = fmt.Sprintf("%s binary not found on PATH or ~/.local/bin/%s", m.Spec.DisplayName, m.Spec.ID)
	}
	return "", errors.New(hint)
}

func (m *Manager) buildEnv(bin string) []string {
	prefix := m.termuxPrefix()
	env := []string{
		"NO_PROXY=127.0.0.1,localhost,::1",
		"no_proxy=127.0.0.1,localhost,::1",
	}
	if m.HomeDir != "" {
		env = append(env, "HOME="+m.HomeDir)
	}
	if prefix != "" && os.Getenv("TMPDIR") == "" {
		env = append(env, "TMPDIR="+filepath.Join(prefix, "tmp"))
	}
	env = androiddns.AppendSSLCertEnv(prefix, env)
	if runtime.GOOS == "android" {
		if os.Getenv("HTTP_PROXY") == "" && os.Getenv("HTTPS_PROXY") == "" {
			if pURL := androiddns.LoopbackConnectProxyURL(); pURL != "" {
				env = append(env, "HTTP_PROXY="+pURL, "HTTPS_PROXY="+pURL, "http_proxy="+pURL, "https_proxy="+pURL)
			}
		}
	}
	if m.Spec.ExtraEnv != nil {
		env = append(env, m.Spec.ExtraEnv(m.HomeDir, prefix)...)
	}
	// Ensure ~/.local/bin and PREFIX/bin are on PATH.
	pathDirs := []string{}
	if bin != "" {
		pathDirs = append(pathDirs, filepath.Dir(bin))
	}
	if m.HomeDir != "" {
		pathDirs = append(pathDirs, filepath.Join(m.HomeDir, ".local", "bin"))
	}
	if prefix != "" {
		pathDirs = append(pathDirs, filepath.Join(prefix, "bin"))
	}
	curPath := os.Getenv("PATH")
	for _, d := range pathDirs {
		if d != "" && !strings.Contains(string(os.PathListSeparator)+curPath+string(os.PathListSeparator), string(os.PathListSeparator)+d+string(os.PathListSeparator)) {
			if curPath == "" {
				curPath = d
			} else {
				curPath = d + string(os.PathListSeparator) + curPath
			}
		}
	}
	if curPath != "" {
		env = append(env, "PATH="+curPath)
	}
	return env
}

// EffectiveWorkspace returns the workspace dir for new sessions.
func (m *Manager) effectiveWorkspace(override string) string {
	if p := strings.TrimSpace(override); p != "" {
		return p
	}
	if p := strings.TrimSpace(m.WorkspaceDir); p != "" {
		return p
	}
	if p := filepath.Join(m.HomeDir, "projects"); p != "" {
		_ = os.MkdirAll(p, 0755)
		return p
	}
	return m.HomeDir
}

func (m *Manager) readPrefs() (modelID, modeID string) {
	raw, err := os.ReadFile(m.prefsPath())
	if err != nil {
		return "", ""
	}
	var p struct {
		ModelID string `json:"model_id"`
		ModeID  string `json:"mode_id"`
	}
	if json.Unmarshal(raw, &p) == nil {
		return p.ModelID, p.ModeID
	}
	return "", ""
}

func (m *Manager) writePrefs(modelID, modeID string) {
	_ = os.MkdirAll(m.storeDir(), 0700)
	b, _ := json.Marshal(map[string]string{"model_id": modelID, "mode_id": modeID})
	_ = os.WriteFile(m.prefsPath(), b, 0600)
}

func (m *Manager) currentModel() string {
	m.evMu.Lock()
	cur := m.curModel
	m.evMu.Unlock()
	if cur != "" {
		return cur
	}
	if m.Spec.ReadConfigModel != nil {
		_, cm := m.Spec.ReadConfigModel(m.HomeDir)
		if cm != "" {
			return cm
		}
	}
	pm, _ := m.readPrefs()
	if pm != "" {
		return pm
	}
	if m.Spec.DefaultFreeModel != "" {
		return m.Spec.DefaultFreeModel
	}
	if len(m.Spec.DefaultModels) > 0 {
		return m.Spec.DefaultModels[0].ID
	}
	return ""
}

func (m *Manager) currentMode() string {
	m.evMu.Lock()
	cur := m.curMode
	m.evMu.Unlock()
	if cur != "" {
		return cur
	}
	_, pm := m.readPrefs()
	if pm != "" {
		return pm
	}
	if len(m.Spec.DefaultModes) > 0 {
		return m.Spec.DefaultModes[0].ID
	}
	return ""
}

// Ensure starts and initializes the ACP child process if not already running.
func (m *Manager) Ensure(ctx context.Context) (*acp.Client, error) {
	for {
		m.mu.Lock()
		if m.client != nil && m.client.Running() && m.starting == nil {
			c := m.client
			m.mu.Unlock()
			return c, nil
		}
		if m.starting != nil {
			ch := m.starting
			m.mu.Unlock()
			select {
			case <-ch:
				continue
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		ch := make(chan struct{})
		m.starting = ch
		m.startErr = nil
		m.mu.Unlock()

		bin, err := m.ResolveBinary()
		if err != nil {
			m.mu.Lock()
			m.startErr = err
			m.starting = nil
			close(ch)
			m.mu.Unlock()
			return nil, err
		}

		ws := m.effectiveWorkspace("")
		_ = os.MkdirAll(ws, 0755)
		gen := m.gen + 1
		c := acp.New(acp.Config{
			Path:              bin,
			Args:              m.Spec.Args,
			Dir:               ws,
			Env:               m.buildEnv(bin),
			StripEnv:          []string{"LD_PRELOAD"},
			InitializeTimeout: m.Spec.InitTimeout,
			ClientInfo:        acp.ClientInfo{Name: "aura-bridge", Title: "Aura", Version: "1.0.0"},
			OnUpdate:          func(u acp.Update) { m.handleUpdate(gen, u) },
			OnPermission: func(pctx context.Context, req acp.PermissionRequest) acp.PermissionResponse {
				return m.handlePermission(pctx, gen, req)
			},
			OnNotification: func(method string, params json.RawMessage) { m.handleNotification(gen, method, params) },
			OnStderr:       func(line string) { m.handleStderr(gen, line) },
			OnExit:         func(exitErr error) { m.handleExit(gen, exitErr) },
			Logf:           func(format string, args ...interface{}) { m.logf(format, args...) },
		})

		m.logf("starting %s %s", bin, strings.Join(m.Spec.Args, " "))
		initCtx, cancel := context.WithTimeout(ctx, m.Spec.InitTimeout)
		res, err := c.StartAndInitialize(initCtx)
		cancel()
		if err != nil {
			_ = c.Close()
			m.mu.Lock()
			m.startErr = err
			m.starting = nil
			close(ch)
			m.mu.Unlock()
			m.logf("start failed: %v", err)
			return nil, err
		}

		m.mu.Lock()
		m.gen = gen
		m.client = c
		m.initRes = res
		m.started = time.Now()
		if res.AgentInfo.Version != "" {
			m.version = res.AgentInfo.Version
			m.verBin = bin
		}
		m.starting = nil
		close(ch)
		m.mu.Unlock()

		m.logf("ready (%s %s)", res.AgentInfo.Name, res.AgentInfo.Version)
		m.broadcastState("started", "")
		return c, nil
	}
}

func (m *Manager) handleStderr(gen int64, line string) {
	m.logf("[stderr] %s", line)
	// Capture any device-login URL emitted on stderr (e.g., Kilo device login).
	if u := extractAuthURL(line); u != "" {
		m.setLoginURL(u, extractUserCode(line))
	}
}

func extractAuthURL(s string) string {
	for _, match := range urlRegex.FindAllString(s, -1) {
		low := strings.ToLower(match)
		if strings.Contains(low, "authorize") || strings.Contains(low, "login") || strings.Contains(low, "oauth") || strings.Contains(low, "device") || strings.Contains(low, "auth") {
			return strings.TrimRight(match, ".,;:)")
		}
	}
	return ""
}

var codeRegex = regexp.MustCompile(`(?i)(?:code[:\s=]+)([A-Z0-9]{4,12}(?:-[A-Z0-9]{4,12})?)`)

func extractUserCode(s string) string {
	m := codeRegex.FindStringSubmatch(s)
	if len(m) >= 2 {
		return m[1]
	}
	return ""
}

func (m *Manager) setLoginURL(authURL, code string) {
	m.authMu.Lock()
	defer m.authMu.Unlock()
	if m.loginFlow.Status != "pending" {
		return
	}
	if authURL != "" {
		m.loginFlow.URL = authURL
	}
	if code != "" {
		m.loginFlow.Code = code
	}
}

func (m *Manager) handleNotification(gen int64, method string, params json.RawMessage) {
	m.mu.Lock()
	if gen != m.gen {
		m.mu.Unlock()
		return
	}
	m.mu.Unlock()

	if method == "authenticate/update" {
		var p struct {
			Meta map[string]interface{} `json:"_meta"`
		}
		if json.Unmarshal(params, &p) == nil && p.Meta != nil {
			if u, ok := p.Meta["authUri"].(string); ok && u != "" {
				m.logf("oauth url received")
				m.setLoginURL(u, "")
				return
			}
			if u, ok := p.Meta["url"].(string); ok && u != "" {
				m.setLoginURL(u, "")
				return
			}
		}
		if u := extractAuthURL(string(params)); u != "" {
			m.setLoginURL(u, extractUserCode(string(params)))
		}
	}
}

func (m *Manager) handleExit(gen int64, exitErr error) {
	m.mu.Lock()
	if gen != m.gen {
		m.mu.Unlock()
		return
	}
	m.client = nil
	m.mu.Unlock()

	errMsg := ""
	if exitErr != nil {
		errMsg = exitErr.Error()
	}
	m.logf("process exited: %s", errMsg)

	m.evMu.Lock()
	for k, req := range m.pending {
		select {
		case req.replyCh <- acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}:
		default:
		}
		delete(m.pending, k)
	}
	for sid := range m.activeTurn {
		delete(m.activeTurn, sid)
	}
	for sid := range m.loadedSess {
		delete(m.loadedSess, sid)
	}
	m.evMu.Unlock()

	attention.Default().AgentGone(m.Spec.AttentionAgent, errMsg)
	m.broadcastState("exited", errMsg)
}

// Stop shuts down the child process and cancels pending logins.
func (m *Manager) Stop() {
	m.authMu.Lock()
	if m.loginStop != nil {
		m.loginStop()
		m.loginStop = nil
	}
	m.authMu.Unlock()

	m.evMu.Lock()
	for sid, cancel := range m.sessionCanc {
		cancel()
		delete(m.sessionCanc, sid)
	}
	m.evMu.Unlock()

	m.mu.Lock()
	c := m.client
	m.client = nil
	m.gen++
	m.mu.Unlock()
	if c != nil {
		_ = c.Close()
	}
	attention.Default().AgentGone(m.Spec.AttentionAgent, "")
	m.broadcastState("stopped", "")
}

// StopAll implements the same shutdown method name used by all other bridge managers.
func (m *Manager) StopAll() { m.Stop() }

func (m *Manager) handlePermission(ctx context.Context, gen int64, req acp.PermissionRequest) acp.PermissionResponse {
	m.evMu.Lock()
	m.reqCounter++
	key := fmt.Sprintf("%s_%d_%d", m.Spec.ID, gen, m.reqCounter)
	pr := &PendingRequest{
		Key:       key,
		SessionID: req.SessionID,
		Method:    "session/request_permission",
		Params:    req,
		Received:  time.Now(),
		replyCh:   make(chan acp.PermissionResponse, 1),
	}
	m.pending[key] = pr
	m.evMu.Unlock()

	opts := make([]map[string]interface{}, 0, len(req.Options))
	attnOpts := make([]string, 0, len(req.Options))
	for _, o := range req.Options {
		opts = append(opts, map[string]interface{}{
			"optionId": o.OptionID,
			"name":     o.Name,
			"kind":     o.Kind,
		})
		if o.Name != "" {
			attnOpts = append(attnOpts, o.Name)
		}
	}
	toolName := req.ToolCall.Title
	if toolName == "" {
		toolName = req.ToolCall.Kind
	}
	if toolName == "" {
		toolName = "tool"
	}

	raw, _ := json.Marshal(map[string]interface{}{
		"method": "interaction/requestPermission",
		"params": map[string]interface{}{
			"sessionId":  req.SessionID,
			"toolCallId": req.ToolCall.ToolCallID,
			"toolName":   toolName,
			"reason":     req.ToolCall.Kind,
			"options":    opts,
		},
	})
	m.evMu.Lock()
	m.appendLocked(raw, key)
	m.evMu.Unlock()

	attention.Default().AddWaiting(m.Spec.AttentionAgent, req.SessionID, attention.Item{
		ID:      key,
		Kind:    attention.Approval,
		Tool:    toolName,
		Text:    toolName,
		Detail:  req.ToolCall.Kind,
		Options: attnOpts,
	})

	select {
	case resp := <-pr.replyCh:
		m.resolvePendingEvent(req.SessionID, key)
		return resp
	case <-ctx.Done():
		m.evMu.Lock()
		delete(m.pending, key)
		m.evMu.Unlock()
		attention.Default().RemoveWaiting(m.Spec.AttentionAgent, req.SessionID, key)
		return acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}
	}
}

func (m *Manager) resolvePendingEvent(sid, key string) {
	attention.Default().RemoveWaiting(m.Spec.AttentionAgent, sid, key)
	raw, _ := json.Marshal(map[string]interface{}{
		"method": "session/event",
		"params": map[string]interface{}{
			"sessionId": sid,
			"type":      "permission.resolved",
			"timestamp": time.Now().UnixMilli(),
			"payload":   map[string]interface{}{"key": key},
		},
	})
	m.evMu.Lock()
	m.appendLocked(raw, "")
	m.evMu.Unlock()
}

// AnswerAttention handles notification/floating-pet approval replies.
func (m *Manager) AnswerAttention(a attention.Answer) error {
	m.evMu.Lock()
	pr := m.pending[a.ItemID]
	if pr == nil {
		m.evMu.Unlock()
		return errors.New("request no longer pending")
	}
	delete(m.pending, a.ItemID)
	m.evMu.Unlock()

	var resp acp.PermissionResponse
	if a.Action == "deny" {
		if id, ok := pr.Params.AllowOption("reject_once"); ok {
			resp = acp.SelectedOutcome(id)
		} else {
			resp = acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}
		}
	} else {
		if id, ok := pr.Params.AllowOption("allow_once"); ok {
			resp = acp.SelectedOutcome(id)
		} else if len(pr.Params.Options) > 0 {
			resp = acp.SelectedOutcome(pr.Params.Options[0].OptionID)
		} else {
			resp = acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}
		}
	}
	pr.replyCh <- resp
	return nil
}

func (m *Manager) handleUpdate(gen int64, u acp.Update) {
	m.mu.Lock()
	if gen != m.gen {
		m.mu.Unlock()
		return
	}
	m.mu.Unlock()

	sid := u.SessionID
	if sid == "" {
		return
	}
	m.evMu.Lock()
	if mapped, ok := m.aliasSess[sid]; ok && mapped != "" {
		sid = mapped
	}
	m.evMu.Unlock()
	ts := time.Now().UnixMilli()

	var evType string
	var payload map[string]interface{}
	var turnID string

	m.evMu.Lock()
	turn := m.activeTurn[sid]
	if turn != nil {
		turnID = turn.turnID
	}
	switch u.SessionUpdate {
	case "agent_message_chunk":
		txt := u.Text()
		if txt == "" {
			m.evMu.Unlock()
			return
		}
		if turn != nil && turn.assistant != nil {
			turn.assistant.Content += txt
		}
		cur := m.attnBuf[sid] + txt
		if len(cur) > 600 {
			cur = cur[len(cur)-600:]
		}
		m.attnBuf[sid] = cur
		evType = "text.delta"
		payload = map[string]interface{}{"delta": txt}
	case "agent_thought_chunk":
		txt := u.Text()
		if txt == "" {
			m.evMu.Unlock()
			return
		}
		if turn != nil && turn.assistant != nil {
			turn.assistant.Thought += txt
		}
		evType = "thought.delta"
		payload = map[string]interface{}{"delta": txt}
	case "tool_call", "tool_call_update":
		callID := u.ToolCallID
		if callID == "" {
			m.evMu.Unlock()
			return
		}
		status := strings.ToUpper(u.Status)
		mappedStatus := "RUNNING"
		switch status {
		case "COMPLETED", "SUCCESS", "DONE":
			mappedStatus = "SUCCESS"
		case "FAILED", "ERROR", "CANCELLED":
			mappedStatus = "FAILED"
		}
		title := u.Title
		if title == "" {
			title = u.Kind
		}
		if title == "" {
			title = "tool"
		}
		outText := u.Text()
		if turn != nil && turn.assistant != nil {
			found := false
			for i := range turn.assistant.Tools {
				if turn.assistant.Tools[i].ID == callID {
					if title != "" && title != "tool" {
						turn.assistant.Tools[i].Title = title
					}
					if u.Kind != "" {
						turn.assistant.Tools[i].Kind = u.Kind
					}
					turn.assistant.Tools[i].Status = mappedStatus
					if outText != "" {
						turn.assistant.Tools[i].Output = outText
					}
					found = true
					break
				}
			}
			if !found {
				turn.assistant.Tools = append(turn.assistant.Tools, StoredTool{
					ID:     callID,
					Name:   title,
					Title:  title,
					Kind:   u.Kind,
					Status: mappedStatus,
					Output: outText,
				})
			}
		}
		if mappedStatus == "RUNNING" {
			stepKind := "tool"
			switch strings.ToLower(u.Kind) {
			case "execute", "command", "bash":
				stepKind = "run"
			case "read":
				stepKind = "read"
			case "edit", "write", "delete":
				stepKind = "edit"
			case "search":
				stepKind = "search"
			case "fetch", "web":
				stepKind = "web"
			}
			attention.Default().SetStep(m.Spec.AttentionAgent, sid, stepKind, title)
		}
		evType = "tool.update"
		payload = map[string]interface{}{
			"toolCallId": callID,
			"title":      title,
			"kind":       u.Kind,
			"status":     mappedStatus,
			"output":     outText,
		}
	default:
		m.evMu.Unlock()
		return
	}

	m.emitSessionEventLocked(sid, turnID, evType, ts, payload)
	m.evMu.Unlock()
}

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
	running := m.client != nil && m.client.Running() && m.starting == nil
	gen := m.gen
	m.mu.Unlock()
	if event == "exited" || event == "stopped" {
		running = false
	}
	m.evMu.Lock()
	pending := make([]*PendingRequest, 0, len(m.pending))
	for _, p := range m.pending {
		pending = append(pending, p)
	}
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
			"pending":      pending,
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

// --- Session persistence ---

func (m *Manager) sessionPath(id string) string {
	safe := strings.Map(func(r rune) rune {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '_' || r == '-' {
			return r
		}
		return '_'
	}, id)
	return filepath.Join(m.sessionsDir(), safe+".json")
}

func (m *Manager) loadSessionFile(id string) (*sessionFile, error) {
	m.storeMu.Lock()
	defer m.storeMu.Unlock()
	raw, err := os.ReadFile(m.sessionPath(id))
	if err != nil {
		return nil, err
	}
	var sf sessionFile
	if err := json.Unmarshal(raw, &sf); err != nil {
		return nil, err
	}
	return &sf, nil
}

func (m *Manager) saveSessionFile(sf *sessionFile) {
	if sf == nil || sf.Session.ID == "" {
		return
	}
	m.storeMu.Lock()
	defer m.storeMu.Unlock()
	_ = os.MkdirAll(m.sessionsDir(), 0700)
	b, err := json.MarshalIndent(sf, "", "  ")
	if err != nil {
		return
	}
	_ = os.WriteFile(m.sessionPath(sf.Session.ID), b, 0600)
}

func (m *Manager) listStoredSessions() []StoredSession {
	m.storeMu.Lock()
	defer m.storeMu.Unlock()
	entries, err := os.ReadDir(m.sessionsDir())
	if err != nil {
		return nil
	}
	out := make([]StoredSession, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		raw, rerr := os.ReadFile(filepath.Join(m.sessionsDir(), e.Name()))
		if rerr != nil {
			continue
		}
		var sf sessionFile
		if json.Unmarshal(raw, &sf) == nil && sf.Session.ID != "" {
			m.evMu.Lock()
			_, running := m.activeTurn[sf.Session.ID]
			m.evMu.Unlock()
			sf.Session.Running = running
			out = append(out, sf.Session)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].UpdatedAt > out[j].UpdatedAt })
	return out
}

func (m *Manager) parseNewSessionConfig(raw json.RawMessage) {
	if len(raw) == 0 {
		return
	}
	var obj struct {
		ConfigOptions []struct {
			ID           string `json:"id"`
			Category     string `json:"category"`
			CurrentValue string `json:"currentValue"`
			Options      []struct {
				Value       string `json:"value"`
				Name        string `json:"name"`
				Description string `json:"description"`
			} `json:"options"`
		} `json:"configOptions"`
		Models struct {
			CurrentModelID  string `json:"currentModelId"`
			AvailableModels []struct {
				ModelID     string `json:"modelId"`
				Name        string `json:"name"`
				Description string `json:"description"`
			} `json:"availableModels"`
		} `json:"models"`
		Modes struct {
			CurrentModeID  string `json:"currentModeId"`
			AvailableModes []struct {
				ID          string `json:"id"`
				Name        string `json:"name"`
				Description string `json:"description"`
			} `json:"availableModes"`
		} `json:"modes"`
	}
	if json.Unmarshal(raw, &obj) != nil {
		return
	}
	m.evMu.Lock()
	defer m.evMu.Unlock()
	for _, opt := range obj.ConfigOptions {
		cat := strings.ToLower(opt.Category)
		if cat == "" {
			cat = strings.ToLower(opt.ID)
		}
		switch cat {
		case "model":
			m.hasModelOpt = true
			if len(opt.Options) > 0 {
				models := make([]ModelInfo, 0, len(opt.Options))
				for _, o := range opt.Options {
					if o.Value == "" {
						continue
					}
					name := o.Name
					if name == "" {
						name = o.Value
					}
					models = append(models, ModelInfo{
						ID:          o.Value,
						DisplayName: name,
						Description: o.Description,
						Free:        strings.Contains(strings.ToLower(o.Value+name), "free"),
					})
				}
				if len(models) > 0 {
					m.liveModels = models
				}
			}
			chosen := opt.CurrentValue
			if m.Spec.PreferFreeModels && len(m.liveModels) > 0 {
				pm, _ := m.readPrefs()
				// Auto-pick a free model if current is missing, unknown, or paid and user hasn't picked a model.
				curIsFree := false
				for _, lm := range m.liveModels {
					if lm.ID == chosen && lm.Free {
						curIsFree = true
						break
					}
				}
				if !curIsFree && (pm == "" || pm == "unknown/unknown" || pm == m.Spec.DefaultFreeModel || strings.Contains(strings.ToLower(pm), "free")) {
					if m.Spec.DefaultFreeModel != "" {
						for _, lm := range m.liveModels {
							if lm.ID == m.Spec.DefaultFreeModel {
								chosen = lm.ID
								break
							}
						}
					}
					if chosen == opt.CurrentValue || chosen == "" || chosen == "unknown/unknown" {
						for _, lm := range m.liveModels {
							if lm.Free {
								chosen = lm.ID
								break
							}
						}
					}
				}
			}
			if chosen != "" && chosen != "unknown/unknown" {
				m.curModel = chosen
			}
		case "mode":
			m.hasModeOpt = true
			if len(opt.Options) > 0 {
				modes := make([]ModeInfo, 0, len(opt.Options))
				for _, o := range opt.Options {
					if o.Value == "" {
						continue
					}
					name := o.Name
					if name == "" {
						name = o.Value
					}
					modes = append(modes, ModeInfo{ID: o.Value, Name: name, Description: o.Description})
				}
				if len(modes) > 0 {
					m.liveModes = modes
				}
			}
			if opt.CurrentValue != "" {
				m.curMode = opt.CurrentValue
			}
		}
	}
	if len(obj.Models.AvailableModels) > 0 {
		models := make([]ModelInfo, 0, len(obj.Models.AvailableModels))
		for _, o := range obj.Models.AvailableModels {
			if o.ModelID == "" {
				continue
			}
			name := o.Name
			if name == "" {
				name = o.ModelID
			}
			models = append(models, ModelInfo{ID: o.ModelID, DisplayName: name, Description: o.Description, Free: strings.Contains(strings.ToLower(o.ModelID+name), "free")})
		}
		if len(models) > 0 {
			m.liveModels = models
		}
	}
	if obj.Models.CurrentModelID != "" {
		m.curModel = obj.Models.CurrentModelID
	}
	if len(obj.Modes.AvailableModes) > 0 {
		modes := make([]ModeInfo, 0, len(obj.Modes.AvailableModes))
		for _, o := range obj.Modes.AvailableModes {
			if o.ID == "" {
				continue
			}
			modes = append(modes, ModeInfo{ID: o.ID, Name: o.Name, Description: o.Description})
		}
		if len(modes) > 0 {
			m.liveModes = modes
		}
	}
	if obj.Modes.CurrentModeID != "" {
		m.curMode = obj.Modes.CurrentModeID
	}
}

func (m *Manager) createSession(ctx context.Context, workspaceDir, modelID, modeID string) (*StoredSession, error) {
	c, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}
	ws := m.effectiveWorkspace(workspaceDir)
	_ = os.MkdirAll(ws, 0755)
	mcpServers := ToACPMCPServers(LoadLocalAuraMCPServers(m.HomeDir))
	raw, err := c.Call(ctx, "session/new", map[string]interface{}{
		"cwd":        ws,
		"mcpServers": mcpServers,
	})
	if err != nil && len(mcpServers) > 0 && strings.Contains(strings.ToLower(err.Error()), "mcp") {
		m.logf("session/new rejected mcpServers (%v); retrying without MCP servers", err)
		raw, err = c.Call(ctx, "session/new", map[string]interface{}{
			"cwd":        ws,
			"mcpServers": []acp.MCPServer{},
		})
	}
	if err != nil {
		return nil, err
	}
	var res struct {
		SessionID string `json:"sessionId"`
	}
	if err := json.Unmarshal(raw, &res); err != nil || res.SessionID == "" {
		return nil, errors.New("session/new returned empty sessionId")
	}
	m.parseNewSessionConfig(raw)

	effModel := strings.TrimSpace(modelID)
	if effModel == "" {
		effModel = m.currentModel()
	}
	if effModel != "" && effModel != "unknown/unknown" {
		if _, err := m.setSessionModel(ctx, c, res.SessionID, effModel); err != nil {
			m.logf("new session set_model warning (%s): %v", effModel, err)
		}
	}
	effMode := strings.TrimSpace(modeID)
	if effMode == "" {
		effMode = m.currentMode()
	}
	if effMode != "" {
		if _, err := m.setSessionMode(ctx, c, res.SessionID, effMode); err != nil {
			m.logf("new session set_mode warning (%s): %v", effMode, err)
		}
	}

	now := time.Now().UnixMilli()
	s := StoredSession{
		ID:           res.SessionID,
		Title:        "New " + m.Spec.DisplayName + " Chat",
		WorkspaceDir: ws,
		ModelID:      effModel,
		ModeID:       effMode,
		CreatedAt:    now,
		UpdatedAt:    now,
	}
	m.saveSessionFile(&sessionFile{Session: s, Messages: []StoredMessage{}})
	m.evMu.Lock()
	m.loadedSess[res.SessionID] = true
	m.evMu.Unlock()
	return &s, nil
}

func (m *Manager) ensureSessionLoaded(ctx context.Context, c *acp.Client, sid, ws string) error {
	m.evMu.Lock()
	ok := m.loadedSess[sid]
	m.evMu.Unlock()
	if ok {
		return nil
	}
	ws = m.effectiveWorkspace(ws)
	if _, err := c.ResumeSession(ctx, sid, ws, nil); err == nil {
		m.evMu.Lock()
		m.loadedSess[sid] = true
		m.evMu.Unlock()
		return nil
	}
	if _, err := c.LoadSession(ctx, sid, ws, nil); err == nil {
		m.evMu.Lock()
		m.loadedSess[sid] = true
		m.evMu.Unlock()
		return nil
	}
	return nil
}

// --- HTTP Handlers ---

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// ServeHTTP routes /api/<agent>/*.
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	prefix := "/api/" + m.Spec.ID
	path := strings.TrimPrefix(r.URL.Path, prefix)
	switch {
	case path == "/ws":
		m.serveWS(w, r)
	case path == "/status" && r.Method == http.MethodGet:
		m.handleStatus(w, r)
	case path == "/start" && r.Method == http.MethodPost:
		if _, err := m.Ensure(r.Context()); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "/restart" && r.Method == http.MethodPost:
		m.Stop()
		if _, err := m.Ensure(r.Context()); err != nil {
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
		m.handleAuthLoginStatus(w, r)
	case path == "/auth/logout" && r.Method == http.MethodPost:
		m.handleAuthLogout(w, r)
	case path == "/models" && r.Method == http.MethodGet:
		presets := m.Spec.ProviderPresets
		if presets == nil {
			presets = []ProviderPreset{}
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success": true,
			"models":  m.availableModels(),
			"modes":   m.availableModes(),
			"model":   m.currentModel(),
			"mode":    m.currentMode(),
			"presets": presets,
		})
	case path == "/model" && r.Method == http.MethodPost:
		m.handleSetModel(w, r)
	case path == "/mode" && r.Method == http.MethodPost:
		m.handleSetMode(w, r)
	case path == "/sessions" && r.Method == http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":  true,
			"sessions": m.listStoredSessions(),
		})
	case path == "/session/new" && r.Method == http.MethodPost:
		m.handleSessionNew(w, r)
	case path == "/session/read" && r.Method == http.MethodPost:
		m.handleSessionRead(w, r)
	case path == "/session/prompt" && r.Method == http.MethodPost:
		m.handleSessionPrompt(w, r)
	case path == "/session/cancel" && r.Method == http.MethodPost:
		m.handleSessionCancel(w, r)
	case path == "/session/delete" && r.Method == http.MethodPost:
		m.handleSessionDelete(w, r)
	case path == "/requests" && r.Method == http.MethodGet:
		m.evMu.Lock()
		pending := make([]*PendingRequest, 0, len(m.pending))
		for _, p := range m.pending {
			pending = append(pending, p)
		}
		m.evMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "requests": pending})
	case strings.HasPrefix(path, "/requests/") && strings.HasSuffix(path, "/reply") && r.Method == http.MethodPost:
		key := strings.TrimSuffix(strings.TrimPrefix(path, "/requests/"), "/reply")
		m.handleReply(w, r, key)
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown " + m.Spec.ID + " endpoint"})
	}
}

func (m *Manager) setSessionModel(ctx context.Context, c *acp.Client, sid, modelID string) (json.RawMessage, error) {
	m.evMu.Lock()
	preferCfg := m.hasModelOpt
	m.evMu.Unlock()
	if preferCfg {
		if res, err := c.SetSessionConfigOption(ctx, sid, "model", modelID); err == nil {
			return res, nil
		}
		return c.SetSessionModel(ctx, sid, modelID)
	}
	res, err := c.SetSessionModel(ctx, sid, modelID)
	if err != nil && strings.Contains(err.Error(), "-32601") {
		return c.SetSessionConfigOption(ctx, sid, "model", modelID)
	}
	return res, err
}

func (m *Manager) setSessionMode(ctx context.Context, c *acp.Client, sid, modeID string) (json.RawMessage, error) {
	m.evMu.Lock()
	preferCfg := m.hasModeOpt
	m.evMu.Unlock()
	if preferCfg {
		if res, err := c.SetSessionConfigOption(ctx, sid, "mode", modeID); err == nil {
			return res, nil
		}
		return c.SetSessionMode(ctx, sid, modeID)
	}
	res, err := c.SetSessionMode(ctx, sid, modeID)
	if err != nil && strings.Contains(err.Error(), "-32601") {
		return c.SetSessionConfigOption(ctx, sid, "mode", modeID)
	}
	return res, err
}

func (m *Manager) availableModels() []ModelInfo {
	m.evMu.Lock()
	live := append([]ModelInfo(nil), m.liveModels...)
	m.evMu.Unlock()
	source := live
	if len(source) == 0 {
		source = m.Spec.DefaultModels
	}
	seen := map[string]bool{}
	out := make([]ModelInfo, 0, len(source))
	for _, x := range source {
		if x.ID == "" || seen[x.ID] {
			continue
		}
		seen[x.ID] = true
		out = append(out, x)
	}
	// Put preferred free model first, then remaining free models, then paid models.
	defFree := m.Spec.DefaultFreeModel
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].ID == defFree && out[j].ID != defFree {
			return true
		}
		if out[j].ID == defFree && out[i].ID != defFree {
			return false
		}
		if out[i].Free != out[j].Free {
			return out[i].Free
		}
		return false
	})
	if cur := m.currentModel(); cur != "" && !seen[cur] && cur != "unknown/unknown" && len(live) == 0 {
		out = append([]ModelInfo{{ID: cur, DisplayName: cur, Description: "Configured model"}}, out...)
	}
	return out
}

func (m *Manager) availableModes() []ModeInfo {
	m.evMu.Lock()
	live := append([]ModeInfo(nil), m.liveModes...)
	m.evMu.Unlock()
	if len(live) > 0 {
		return live
	}
	return m.Spec.DefaultModes
}

func (m *Manager) authStatus() AuthState {
	if m.Spec.CheckAuth != nil {
		st := m.Spec.CheckAuth(m.HomeDir)
		st.Success = true
		if st.Status == "" {
			if st.SignedIn {
				st.Status = "ready"
			} else {
				st.Status = "idle"
			}
		}
		return st
	}
	return AuthState{Success: true, SignedIn: m.Spec.AllowAnonymous, Status: "ready"}
}

func (m *Manager) handleStatus(w http.ResponseWriter, r *http.Request) {
	bin, err := m.ResolveBinary()
	presets := m.Spec.ProviderPresets
	if presets == nil {
		presets = []ProviderPreset{}
	}
	resp := map[string]interface{}{
		"success":          true,
		"agent":            m.Spec.ID,
		"display_name":     m.Spec.DisplayName,
		"workspace_dir":    m.effectiveWorkspace(""),
		"supports_oauth":   m.Spec.SupportsOAuth,
		"allow_anonymous":  m.Spec.AllowAnonymous,
		"provider_presets": presets,
		"login_hint":       m.Spec.LoginHint,
		"mcp_count":        len(LoadLocalAuraMCPServers(m.HomeDir)),
		"models":           m.availableModels(),
		"modes":            m.availableModes(),
		"model":            m.currentModel(),
		"mode":             m.currentMode(),
		"logs":             m.recentLogs(20),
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
	running := m.client != nil && m.client.Running() && m.starting == nil
	resp["starting"] = m.starting != nil
	resp["running"] = running
	if m.version != "" {
		resp["version"] = m.version
	}
	if m.startErr != nil && !running {
		resp["error"] = m.startErr.Error()
	}
	if running && !m.started.IsZero() {
		resp["uptime_seconds"] = int(time.Since(m.started).Seconds())
	}
	m.mu.Unlock()

	auth := m.authStatus()
	resp["signed_in"] = auth.SignedIn
	resp["auth_required"] = !m.Spec.AllowAnonymous && !auth.SignedIn
	resp["auth_detail"] = auth.Detail
	resp["active_provider"] = auth.Provider
	resp["user"] = auth.User
	resp["needs_setup"] = auth.NeedsSetup

	m.evMu.Lock()
	resp["pending_requests"] = len(m.pending)
	m.evMu.Unlock()
	writeJSON(w, http.StatusOK, resp)
}

func (m *Manager) handleAuthLogin(w http.ResponseWriter, r *http.Request) {
	var req LoginRequest
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req)
	if m.Spec.StartLogin == nil {
		writeJSON(w, http.StatusOK, AuthState{Success: false, Status: "error", Error: "Login not supported for " + m.Spec.DisplayName})
		return
	}
	m.authMu.Lock()
	if m.loginStop != nil {
		m.loginStop()
		m.loginStop = nil
	}
	m.loginFlow = AuthState{Success: true, Status: "pending", Method: req.Method, Provider: req.Provider, Model: req.Model}
	m.authMu.Unlock()

	st := m.Spec.StartLogin(r.Context(), m, req)
	st.Success = st.Status != "error"
	if st.Success && st.SignedIn && strings.TrimSpace(req.Provider) != "" {
		m.evMu.Lock()
		m.liveModels = nil
		m.hasModelOpt = false
		m.hasModeOpt = false
		m.curModel = strings.TrimSpace(st.Model)
		m.evMu.Unlock()
		_, curMode := m.readPrefs()
		m.writePrefs(strings.TrimSpace(st.Model), curMode)
	}
	m.authMu.Lock()
	if st.Status != "" {
		m.loginFlow = st
	}
	cur := m.loginFlow
	m.authMu.Unlock()
	writeJSON(w, http.StatusOK, cur)
}

func (m *Manager) handleAuthLoginStatus(w http.ResponseWriter, r *http.Request) {
	// If currently pending, re-check auth file so UI transitions to ready immediately.
	auth := m.authStatus()
	m.authMu.Lock()
	cur := m.loginFlow
	if auth.SignedIn && cur.Status == "pending" {
		cur = auth
		cur.Status = "ready"
		cur.Success = true
		m.loginFlow = cur
	} else if cur.Status == "" {
		cur = auth
	}
	m.authMu.Unlock()
	writeJSON(w, http.StatusOK, cur)
}

func (m *Manager) handleAuthLogout(w http.ResponseWriter, r *http.Request) {
	m.authMu.Lock()
	if m.loginStop != nil {
		m.loginStop()
		m.loginStop = nil
	}
	m.loginFlow = AuthState{Success: true, Status: "idle"}
	m.authMu.Unlock()
	if m.Spec.Logout != nil {
		if err := m.Spec.Logout(r.Context(), m); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
	}
	m.Stop()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleSetModel(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID string `json:"session_id"`
		ModelID   string `json:"model_id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil || strings.TrimSpace(body.ModelID) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"model_id\"}"})
		return
	}
	mid := strings.TrimSpace(body.ModelID)
	m.evMu.Lock()
	m.curModel = mid
	m.evMu.Unlock()
	_, mode := m.readPrefs()
	m.writePrefs(mid, mode)
	if m.Spec.WriteModel != nil {
		_ = m.Spec.WriteModel(m.HomeDir, mid)
	}
	if body.SessionID != "" {
		m.mu.Lock()
		c := m.client
		m.mu.Unlock()
		if c != nil && c.Running() {
			ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
			_, err := m.setSessionModel(ctx, c, body.SessionID, mid)
			cancel()
			if err != nil {
				m.logf("set_model warning: %v", err)
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "model": mid})
}

func (m *Manager) handleSetMode(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID string `json:"session_id"`
		ModeID    string `json:"mode_id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil || strings.TrimSpace(body.ModeID) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"mode_id\"}"})
		return
	}
	mode := strings.TrimSpace(body.ModeID)
	m.evMu.Lock()
	m.curMode = mode
	m.evMu.Unlock()
	mod, _ := m.readPrefs()
	m.writePrefs(mod, mode)
	if body.SessionID != "" {
		m.mu.Lock()
		c := m.client
		m.mu.Unlock()
		if c != nil && c.Running() {
			ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
			_, err := m.setSessionMode(ctx, c, body.SessionID, mode)
			cancel()
			if err != nil {
				m.logf("set_mode warning: %v", err)
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "mode": mode})
}

func (m *Manager) handleSessionNew(w http.ResponseWriter, r *http.Request) {
	var body struct {
		WorkspaceDir string `json:"workspace_dir"`
		ModelID      string `json:"model_id"`
		ModeID       string `json:"mode_id"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
	ctx, cancel := context.WithTimeout(r.Context(), m.Spec.InitTimeout+30*time.Second)
	defer cancel()
	s, err := m.createSession(ctx, body.WorkspaceDir, body.ModelID, body.ModeID)
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true,
		"session": s,
		"models":  m.availableModels(),
		"modes":   m.availableModes(),
		"model":   m.currentModel(),
		"mode":    m.currentMode(),
	})
}

func (m *Manager) handleSessionRead(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID string `json:"session_id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil || body.SessionID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"session_id\"}"})
		return
	}
	sf, err := m.loadSessionFile(body.SessionID)
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "session not found"})
		return
	}
	m.evMu.Lock()
	active := m.activeTurn[body.SessionID]
	running := active != nil
	var liveCopy *StoredMessage
	if active != nil && active.assistant != nil {
		cp := *active.assistant
		if len(active.assistant.Tools) > 0 {
			cp.Tools = append([]StoredTool(nil), active.assistant.Tools...)
		}
		liveCopy = &cp
	}
	m.evMu.Unlock()
	sf.Session.Running = running
	if liveCopy != nil {
		found := false
		for i := range sf.Messages {
			if sf.Messages[i].ID == liveCopy.ID {
				sf.Messages[i] = *liveCopy
				found = true
				break
			}
		}
		if !found {
			sf.Messages = append(sf.Messages, *liveCopy)
		}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":  true,
		"running":  running,
		"session":  sf.Session,
		"messages": sf.Messages,
	})
}

func (m *Manager) handleSessionPrompt(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID    string `json:"session_id"`
		Text         string `json:"text"`
		WorkspaceDir string `json:"workspace_dir"`
		ModelID      string `json:"model_id"`
		ModeID       string `json:"mode_id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<20)).Decode(&body); err != nil || strings.TrimSpace(body.Text) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"text\"}"})
		return
	}
	sid := strings.TrimSpace(body.SessionID)
	text := body.Text
	if sid == "" {
		ctx, cancel := context.WithTimeout(r.Context(), m.Spec.InitTimeout+30*time.Second)
		s, err := m.createSession(ctx, body.WorkspaceDir, body.ModelID, body.ModeID)
		cancel()
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		sid = s.ID
	}

	sf, err := m.loadSessionFile(sid)
	if err != nil {
		now := time.Now().UnixMilli()
		sf = &sessionFile{
			Session: StoredSession{
				ID:           sid,
				Title:        trimTitle(text),
				WorkspaceDir: m.effectiveWorkspace(body.WorkspaceDir),
				ModelID:      m.currentModel(),
				ModeID:       m.currentMode(),
				CreatedAt:    now,
				UpdatedAt:    now,
			},
			Messages: []StoredMessage{},
		}
	}
	// Cancel any in-flight turn on this session and wait briefly so it finishes saving before Turn N+1 starts.
	m.evMu.Lock()
	prevCancel := m.sessionCanc[sid]
	prevDone := m.turnDone[sid]
	m.evMu.Unlock()
	if prevCancel != nil {
		prevCancel()
		m.mu.Lock()
		mc := m.client
		m.mu.Unlock()
		if mc != nil && mc.Running() {
			_ = mc.Cancel(sid)
		}
		if prevDone != nil {
			select {
			case <-prevDone:
			case <-time.After(4 * time.Second):
			}
		}
		if reloaded, rerr := m.loadSessionFile(sid); rerr == nil {
			sf = reloaded
		}
	}

	now := time.Now().UnixMilli()
	if len(sf.Messages) == 0 || strings.HasPrefix(sf.Session.Title, "New ") {
		sf.Session.Title = trimTitle(text)
	}
	sf.Session.UpdatedAt = now
	if body.ModelID != "" {
		sf.Session.ModelID = body.ModelID
	}
	userMsg := StoredMessage{
		ID:        "u_" + uuid.NewString(),
		Role:      "user",
		Content:   text,
		ModelID:   sf.Session.ModelID,
		CreatedAt: now,
	}
	turnID := "t_" + uuid.NewString()
	asstMsg := &StoredMessage{
		ID:        "a_" + turnID,
		Role:      "assistant",
		Content:   "",
		ModelID:   sf.Session.ModelID,
		CreatedAt: now + 1,
		Streaming: true,
	}
	sf.Messages = append(sf.Messages, userMsg)
	m.saveSessionFile(sf)

	turnCtx, turnCancel := context.WithCancel(context.Background())
	doneCh := make(chan struct{})
	m.evMu.Lock()
	m.sessionCanc[sid] = turnCancel
	m.turnDone[sid] = doneCh
	m.activeTurn[sid] = &activeTurnState{turnID: turnID, assistant: asstMsg, startedAt: now}
	delete(m.attnBuf, sid)
	m.emitSessionEventLocked(sid, turnID, "turn.started", now, map[string]interface{}{
		"input": text,
		"title": sf.Session.Title,
	})
	m.evMu.Unlock()
	attention.Default().TurnStarted(m.Spec.AttentionAgent, sid)

	// Run prompt asynchronously so HTTP returns promptly while updates stream over /ws.
	go m.runPromptTurn(turnCtx, doneCh, sid, turnID, text, sf, asstMsg, body.WorkspaceDir, body.ModelID, body.ModeID)

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":    true,
		"session_id": sid,
		"turn_id":    turnID,
	})
}

func (m *Manager) runPromptTurn(
	ctx context.Context,
	doneCh chan struct{},
	sid, turnID, text string,
	sf *sessionFile,
	asstMsg *StoredMessage,
	wsOverride, modelOverride, modeOverride string,
) {
	defer close(doneCh)
	finish := func(status, errText string) {
		endTs := time.Now().UnixMilli()
		finalToolStatus := "SUCCESS"
		if status == "failed" || status == "cancelled" {
			finalToolStatus = "FAILED"
		}
		if status == "cancelled" && strings.TrimSpace(asstMsg.Content) == "" && errText == "" {
			errText = "Interrupted by newer message"
		}
		m.evMu.Lock()
		isCurrentTurn := false
		if cur := m.activeTurn[sid]; cur != nil && cur.turnID == turnID {
			isCurrentTurn = true
			delete(m.activeTurn, sid)
		}
		if isCurrentTurn {
			delete(m.sessionCanc, sid)
		}
		if m.turnDone[sid] == doneCh {
			delete(m.turnDone, sid)
		}
		asstMsg.Streaming = false
		if errText != "" {
			asstMsg.Error = errText
		}
		// Sweep any tools still marked RUNNING so UI cards never spin forever.
		for i := range asstMsg.Tools {
			if asstMsg.Tools[i].Status == "RUNNING" {
				asstMsg.Tools[i].Status = finalToolStatus
				m.emitSessionEventLocked(sid, turnID, "tool.update", endTs, map[string]interface{}{
					"toolCallId": asstMsg.Tools[i].ID,
					"title":      asstMsg.Tools[i].Title,
					"kind":       asstMsg.Tools[i].Kind,
					"status":     finalToolStatus,
					"output":     asstMsg.Tools[i].Output,
				})
			}
		}
		finalTxt := strings.TrimSpace(asstMsg.Content)
		if finalTxt == "" && isCurrentTurn {
			finalTxt = strings.TrimSpace(m.attnBuf[sid])
		}
		if isCurrentTurn {
			delete(m.attnBuf, sid)
		}
		evType := "turn.completed"
		payload := map[string]interface{}{
			"resultType": status,
			"response":   asstMsg.Content,
			"thought":    asstMsg.Thought,
		}
		if status == "failed" {
			evType = "turn.failed"
			payload = map[string]interface{}{"error": errText}
		} else if status == "cancelled" && errText != "" {
			payload["error"] = errText
		}
		m.emitSessionEventLocked(sid, turnID, evType, endTs, payload)
		savedCopy := *asstMsg
		if len(asstMsg.Tools) > 0 {
			savedCopy.Tools = append([]StoredTool(nil), asstMsg.Tools...)
		}
		m.evMu.Unlock()

		// Reload latest session file so a late-finishing cancelled turn never overwrites a newer user message.
		target := sf
		if reloaded, rerr := m.loadSessionFile(sid); rerr == nil {
			target = reloaded
		}
		target.Session.UpdatedAt = endTs
		target.Messages = append(target.Messages, savedCopy)
		m.saveSessionFile(target)

		attnState := attention.Done
		if status == "cancelled" {
			attnState = attention.Stopped
		} else if status == "failed" {
			attnState = attention.Failed
		}
		attention.Default().TurnEnded(m.Spec.AttentionAgent, sid, attnState, finalTxt, errText)
	}

	c, err := m.Ensure(ctx)
	if err != nil {
		finish("failed", err.Error())
		return
	}
	if err := m.ensureSessionLoaded(ctx, c, sid, firstNonEmpty(wsOverride, sf.Session.WorkspaceDir)); err != nil {
		finish("failed", err.Error())
		return
	}
	effModel := strings.TrimSpace(modelOverride)
	if effModel == "" {
		effModel = strings.TrimSpace(sf.Session.ModelID)
	}
	if effModel == "" {
		effModel = m.currentModel()
	}
	if effModel != "" && effModel != "unknown/unknown" {
		if _, err := m.setSessionModel(ctx, c, sid, effModel); err != nil {
			m.logf("prompt set_model warning (%s): %v", effModel, err)
		}
	}
	effMode := strings.TrimSpace(modeOverride)
	if effMode == "" {
		effMode = strings.TrimSpace(sf.Session.ModeID)
	}
	if effMode == "" {
		effMode = m.currentMode()
	}
	if effMode != "" {
		if _, err := m.setSessionMode(ctx, c, sid, effMode); err != nil {
			m.logf("prompt set_mode warning (%s): %v", effMode, err)
		}
	}
	promptCtx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	res, err := c.Prompt(promptCtx, sid, []acp.ContentBlock{acp.TextBlock(text)})
	// Recover once if the ACP server dropped or never persisted this session ID.
	if err != nil && strings.Contains(strings.ToLower(err.Error()), "session not found") {
		m.evMu.Lock()
		delete(m.loadedSess, sid)
		m.evMu.Unlock()
		ws := m.effectiveWorkspace(firstNonEmpty(wsOverride, sf.Session.WorkspaceDir))
		mcpServers := ToACPMCPServers(LoadLocalAuraMCPServers(m.HomeDir))
		raw, nerr := c.Call(promptCtx, "session/new", map[string]interface{}{
			"cwd":        ws,
			"mcpServers": mcpServers,
		})
		if nerr != nil && len(mcpServers) > 0 && strings.Contains(strings.ToLower(nerr.Error()), "mcp") {
			m.logf("session/new recovery rejected mcpServers (%v); retrying without MCP servers", nerr)
			raw, nerr = c.Call(promptCtx, "session/new", map[string]interface{}{
				"cwd":        ws,
				"mcpServers": []acp.MCPServer{},
			})
		}
		if nerr == nil {
			var nr struct {
				SessionID string `json:"sessionId"`
			}
			if json.Unmarshal(raw, &nr) == nil && nr.SessionID != "" {
				m.evMu.Lock()
				m.aliasSess[nr.SessionID] = sid
				m.loadedSess[nr.SessionID] = true
				m.evMu.Unlock()
				m.parseNewSessionConfig(raw)
				if effModel != "" && effModel != "unknown/unknown" {
					_, _ = m.setSessionModel(promptCtx, c, nr.SessionID, effModel)
				}
				if effMode != "" {
					_, _ = m.setSessionMode(promptCtx, c, nr.SessionID, effMode)
				}
				res, err = c.Prompt(promptCtx, nr.SessionID, []acp.ContentBlock{acp.TextBlock(text)})
			}
		}
	}
	if err != nil {
		if errors.Is(err, context.Canceled) {
			finish("cancelled", "")
			return
		}
		errMsg := err.Error()
		lowErr := strings.ToLower(errMsg)
		if strings.Contains(lowErr, "credits_exhausted") || (strings.Contains(errMsg, "402") && (strings.Contains(lowErr, "credit") || strings.Contains(lowErr, "huggingface") || strings.Contains(lowErr, "billing"))) {
			errMsg += " — Check provider credits or switch to a free model / provider key in Settings."
		}
		finish("failed", errMsg)
		return
	}
	stop := "completed"
	if res != nil && strings.EqualFold(res.StopReason, "cancelled") {
		stop = "cancelled"
	}
	finish(stop, "")
}

func (m *Manager) handleSessionCancel(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
	m.evMu.Lock()
	cancel := m.sessionCanc[body.SessionID]
	m.evMu.Unlock()
	if cancel != nil {
		cancel()
	}
	m.mu.Lock()
	c := m.client
	m.mu.Unlock()
	if c != nil && c.Running() && body.SessionID != "" {
		_ = c.Cancel(body.SessionID)
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleSessionDelete(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SessionID string `json:"session_id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil || body.SessionID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"session_id\"}"})
		return
	}
	m.evMu.Lock()
	if cancel := m.sessionCanc[body.SessionID]; cancel != nil {
		cancel()
		delete(m.sessionCanc, body.SessionID)
	}
	delete(m.activeTurn, body.SessionID)
	delete(m.turnDone, body.SessionID)
	delete(m.loadedSess, body.SessionID)
	m.evMu.Unlock()
	m.storeMu.Lock()
	_ = os.Remove(m.sessionPath(body.SessionID))
	m.storeMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleReply(w http.ResponseWriter, r *http.Request, key string) {
	var body struct {
		Outcome  string          `json:"outcome"`
		OptionID string          `json:"optionId"`
		Result   json.RawMessage `json:"result"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid reply body"})
		return
	}
	m.evMu.Lock()
	pr := m.pending[key]
	if pr == nil {
		m.evMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "request no longer pending"})
		return
	}
	delete(m.pending, key)
	m.evMu.Unlock()

	var resp acp.PermissionResponse
	if len(body.Result) > 0 && json.Unmarshal(body.Result, &resp) == nil && resp.Outcome.Outcome != "" {
		// Parsed directly from {"result": {"outcome": ...}}
	} else if body.OptionID != "" {
		resp = acp.SelectedOutcome(body.OptionID)
	} else if strings.EqualFold(body.Outcome, "cancelled") || strings.EqualFold(body.Outcome, "deny") {
		if id, ok := pr.Params.AllowOption("reject_once"); ok {
			resp = acp.SelectedOutcome(id)
		} else {
			resp = acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}
		}
	} else {
		if id, ok := pr.Params.AllowOption("allow_once"); ok {
			resp = acp.SelectedOutcome(id)
		} else if len(pr.Params.Options) > 0 {
			resp = acp.SelectedOutcome(pr.Params.Options[0].OptionID)
		} else {
			resp = acp.PermissionResponse{Outcome: acp.PermissionOutcome{Outcome: "cancelled"}}
		}
	}
	pr.replyCh <- resp
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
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

func trimTitle(s string) string {
	s = strings.TrimSpace(strings.ReplaceAll(s, "\n", " "))
	if s == "" {
		return "New Chat"
	}
	r := []rune(s)
	if len(r) > 48 {
		return string(r[:48]) + "…"
	}
	return s
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}
