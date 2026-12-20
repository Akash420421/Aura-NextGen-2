// Package zcode runs ZCode CLI (`zcode app-server --stdio`) for the app.
//
// One `node zcode.cjs app-server --stdio` process serves every ZCode chat (session). It speaks line-delimited JSON
// (ZCode Protocol) over stdin/stdout without opening any port:
//
//   - the app calls protocol methods through POST /api/zcode/rpc;
//   - every notification (`session/event`, `v4/conversation/frame`, ...) and interactive server->client request
//     (`interaction/requestPermission`, `interaction/requestUserInput`) goes into one sequence-numbered buffer streamed
//     over /api/zcode/ws (?since=N replays missed frames after reconnect);
//   - bridge-level internal reverse requests (`session/requestRuntimePreferences`, `session/readReplyLanguage`,
//     `interaction/requestOfficialMcpAuthHeaders`) are answered immediately so turns never stall.
package zcode

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"gemini-server/pkg/androiddns"
	"gemini-server/pkg/attention"
	"gemini-server/pkg/procgroup"
)

const (
	startTimeout      = 45 * time.Second
	maxBufferedEvents = 20000
	maxBufferedBytes  = 48 << 20
	idleUnsubscribe   = 30 * time.Minute
	minNodeMajor      = 24
)

var errNotInstalled = errors.New("zcode not found (tap Install in Settings > ZCode, or pass --zcode-bin)")
var errNodeMissing = errors.New("Node.js 24+ with node:sqlite was not found (tap Install / Repair in Settings > ZCode)")

// appHandledRequests are server->client requests forwarded to Android for user resolution.
var appHandledRequests = map[string]bool{
	"interaction/requestPermission": true,
	"interaction/requestUserInput":  true,
}

// needsSubscription lists session methods that require the app-server session to be loaded and subscribed first.
var needsSubscription = map[string]bool{
	"session/send":            true,
	"session/stop":            true,
	"session/setMode":         true,
	"session/setModel":        true,
	"session/setThoughtLevel": true,
}

var bridgeOwnedMethods = map[string]bool{
	"runtime/capabilities": true,
}

// RPCError is an error returned inside a ZCode JSON response.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("zcode: %s (code %d)", e.Message, e.Code) }

type rpcResult struct {
	result json.RawMessage
	err    error
}

type wireMessage struct {
	ID     json.RawMessage `json:"id,omitempty"`
	Method string          `json:"method,omitempty"`
	Params json.RawMessage `json:"params,omitempty"`
	Result json.RawMessage `json:"result,omitempty"`
	Error  *RPCError       `json:"error,omitempty"`
}

// PendingRequest is a permission prompt or user question waiting on the client.
type PendingRequest struct {
	Key       string          `json:"key"`
	Method    string          `json:"method"`
	Params    json.RawMessage `json:"params"`
	SessionID string          `json:"session_id,omitempty"`
	Seq       int64           `json:"seq"`
	Received  time.Time       `json:"received"`
	rawID     json.RawMessage
	gen       int64
}

type event struct {
	seq   int64
	frame []byte
}

type process struct {
	gen     int64
	cmd     *exec.Cmd
	stdin   io.WriteCloser
	writeMu sync.Mutex
	exited  chan struct{}

	mu      sync.Mutex
	nextID  int64
	calls   map[int64]chan rpcResult
	started time.Time
}

// Manager owns the ZCode app-server process and serves /api/zcode/.
type Manager struct {
	HomeDir      string
	WorkspaceDir string
	BinPath      string

	mu       sync.Mutex
	proc     *process
	gen      int64
	starting chan struct{}
	startErr error
	initInfo json.RawMessage
	logs     []string

	evMu       sync.Mutex
	events     []event
	evBytes    int
	nextSeq    int64
	subs       map[*subscriber]struct{}
	pending    map[string]*PendingRequest
	pendingIDs map[string]string
	reqCounter int64
	sessions   map[string]time.Time
	attnFinal  map[string]string

	verMu      sync.Mutex
	verBin     string
	verModTime time.Time
	version    string

	jobMu sync.Mutex
	job   *installJob

	authMu     sync.Mutex
	loginJob   *authLoginJob
	secretMu   sync.Mutex
	secretHex  string
	oauthMu    sync.Mutex
	oauthCache *oauthHeaderCache

	reaperOnce sync.Once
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
		subs:         make(map[*subscriber]struct{}),
		pending:      make(map[string]*PendingRequest),
		pendingIDs:   make(map[string]string),
		sessions:     make(map[string]time.Time),
	}
}

func (m *Manager) termuxPrefix() string {
	if runtime.GOOS != "android" {
		return ""
	}
	if p := os.Getenv("PREFIX"); p != "" {
		envHome := os.Getenv("HOME")
		if m.HomeDir == "" || (envHome != "" && filepath.Clean(m.HomeDir) == filepath.Clean(envHome)) {
			return p
		}
		siblingUsr := filepath.Join(filepath.Dir(filepath.Clean(m.HomeDir)), "usr")
		if filepath.Clean(siblingUsr) == filepath.Clean(p) {
			return p
		}
	}
	if m.HomeDir != "" {
		return filepath.Join(filepath.Dir(filepath.Clean(m.HomeDir)), "usr")
	}
	return ""
}

func (m *Manager) android() bool { return runtime.GOOS == "android" }

func (m *Manager) dataBaseDir() string {
	if env := strings.TrimSpace(os.Getenv("ZCODE_DATA_BASE_DIR")); env != "" {
		return env
	}
	return m.HomeDir
}

func (m *Manager) stateRoot() string {
	return filepath.Join(m.dataBaseDir(), ".zcode", "v2")
}

func (m *Manager) shareDir() string {
	return filepath.Join(m.HomeDir, ".local", "share", "zcode")
}

// nodeBin finds Node.js >= 24 (preferring ZCODE_NODE_BIN, Termux PREFIX/bin/node, PATH).
func (m *Manager) nodeBin() string {
	candidates := []string{}
	if env := strings.TrimSpace(os.Getenv("ZCODE_NODE_BIN")); env != "" {
		candidates = append(candidates, env)
	}
	if prefix := m.termuxPrefix(); prefix != "" {
		candidates = append(candidates, filepath.Join(prefix, "bin", "node"))
	}
	if p, err := exec.LookPath("node"); err == nil {
		candidates = append(candidates, p)
	}
	if m.HomeDir != "" {
		candidates = append(candidates, filepath.Join(m.HomeDir, ".local", "bin", "node"))
	}
	candidates = append(candidates, "/usr/local/bin/node", "/usr/bin/node")
	for _, c := range candidates {
		if !isExecutableFile(c) {
			continue
		}
		if parseMajorVersion(m.nodeVersion(c)) >= minNodeMajor {
			return c
		}
	}
	return ""
}

func (m *Manager) nodeVersion(node string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, node, "--version").Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(string(out)), "v"))
}

func parseMajorVersion(ver string) int {
	ver = strings.TrimSpace(strings.TrimPrefix(ver, "v"))
	head, _, _ := strings.Cut(ver, ".")
	n, err := strconv.Atoi(head)
	if err != nil {
		return 0
	}
	return n
}

func (m *Manager) ripgrepBin() string {
	if prefix := m.termuxPrefix(); prefix != "" {
		p := filepath.Join(prefix, "bin", "rg")
		if isExecutableFile(p) {
			return p
		}
	}
	if p, err := exec.LookPath("rg"); err == nil {
		return p
	}
	return ""
}

func isRegularFile(path string) bool {
	fi, err := os.Stat(path)
	return err == nil && !fi.IsDir()
}

func isExecutableFile(path string) bool {
	fi, err := os.Stat(path)
	if err != nil || fi.IsDir() {
		return false
	}
	return fi.Mode().Perm()&0111 != 0
}

// ResolveRuntime returns (nodeBin, entryPath, builtinConfigPath, err).
// entryPath may be a .cjs script run with nodeBin, or an executable binary/wrapper.
func (m *Manager) ResolveRuntime() (string, string, string, error) {
	node := m.nodeBin()
	candidates := []string{}
	if m.BinPath != "" {
		candidates = append(candidates, m.BinPath)
	}
	if env := strings.TrimSpace(os.Getenv("ZCODE_BIN")); env != "" {
		candidates = append(candidates, env)
	}
	if m.HomeDir != "" {
		candidates = append(candidates,
			filepath.Join(m.shareDir(), "current", "zcode.cjs"),
			filepath.Join(m.HomeDir, ".zcode", "current", "zcode.cjs"),
			filepath.Join(m.HomeDir, ".local", "bin", "zcode"),
		)
	}
	if p, err := exec.LookPath("zcode"); err == nil {
		candidates = append(candidates, p)
	}
	if prefix := m.termuxPrefix(); prefix != "" {
		candidates = append(candidates, filepath.Join(prefix, "bin", "zcode"))
	}
	for _, c := range candidates {
		if !isRegularFile(c) {
			continue
		}
		isScript := strings.HasSuffix(c, ".cjs") || strings.HasSuffix(c, ".js") || strings.HasSuffix(c, ".mjs")
		if isScript && node == "" {
			return "", c, findBuiltinProviderFile(filepath.Dir(c)), errNodeMissing
		}
		if !isScript && !isExecutableFile(c) {
			continue
		}
		return node, c, findBuiltinProviderFile(filepath.Dir(c)), nil
	}
	return node, "", "", errNotInstalled
}

func findBuiltinProviderFile(dir string) string {
	candidates := []string{
		filepath.Join(dir, "provider", "zcode-builtin.json"),
		filepath.Join(filepath.Dir(dir), "provider", "zcode-builtin.json"),
	}
	for _, p := range candidates {
		if isRegularFile(p) {
			return p
		}
	}
	return ""
}

// ensureCredentialSecret loads or creates a 64-char random hex secret for ZCODE_CREDENTIAL_SECRET.
func (m *Manager) ensureCredentialSecret() (string, error) {
	m.secretMu.Lock()
	defer m.secretMu.Unlock()
	if len(m.secretHex) >= 32 {
		return m.secretHex, nil
	}
	if env := strings.TrimSpace(os.Getenv("ZCODE_CREDENTIAL_SECRET")); len(env) >= 32 {
		m.secretHex = env
		return env, nil
	}
	secretDir := filepath.Join(m.dataBaseDir(), ".zcode")
	secretPath := filepath.Join(secretDir, ".credential_secret")
	if raw, err := os.ReadFile(secretPath); err == nil {
		s := strings.TrimSpace(string(raw))
		if len(s) >= 32 {
			m.secretHex = s
			return s, nil
		}
	}
	if err := os.MkdirAll(secretDir, 0700); err != nil {
		return "", err
	}
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	s := hex.EncodeToString(buf)
	if err := os.WriteFile(secretPath, []byte(s+"\n"), 0600); err != nil {
		return "", err
	}
	m.secretHex = s
	return s, nil
}

// command builds an exec.Cmd configured cleanly for ZCode on Android/Linux/macOS:
// strips LD_PRELOAD while preserving LD_LIBRARY_PATH, injects ZCODE_DATA_BASE_DIR and
// ZCODE_CREDENTIAL_SECRET (never ZCODE_CREDENTIAL_SECRET_FILE), configures TMPDIR, TLS certs, and proxy.
func (m *Manager) command(ctx context.Context, bin string, args ...string) *exec.Cmd {
	cmd := exec.CommandContext(ctx, bin, args...)
	procgroup.HideConsole(cmd)

	rawEnv := os.Environ()
	env := make([]string, 0, len(rawEnv)+16)
	hasTmp := false
	hasNoProxy := false
	hasZCodeAppVersion := false
	var envHTTPProxy, envHTTPSProxy, envAllProxy string

	for _, e := range rawEnv {
		k, v, ok := strings.Cut(e, "=")
		if !ok {
			continue
		}
		upper := strings.ToUpper(k)
		trimmedV := strings.TrimSpace(v)
		switch upper {
		case "LD_PRELOAD", "ZCODE_CREDENTIAL_SECRET_FILE", "ZCODE_CREDENTIAL_SECRET", "ZCODE_DATA_BASE_DIR", "ZCODE_BUILTIN_PROVIDER_CONFIG_FILE":
			// Strip LD_PRELOAD (Termux bionic libtermux-exec.so conflicts with glibc children)
			// and ensure we never pass both ZCODE_CREDENTIAL_SECRET and ZCODE_CREDENTIAL_SECRET_FILE.
			continue
		case "TMPDIR":
			if trimmedV != "" {
				hasTmp = true
			}
		case "ZCODE_APP_VERSION":
			if trimmedV == "" {
				continue
			}
			hasZCodeAppVersion = true
		case "HTTP_PROXY":
			if trimmedV == "" {
				continue
			}
			if envHTTPProxy == "" {
				envHTTPProxy = trimmedV
			}
		case "HTTPS_PROXY":
			if trimmedV == "" {
				continue
			}
			if envHTTPSProxy == "" {
				envHTTPSProxy = trimmedV
			}
		case "ALL_PROXY":
			if trimmedV == "" {
				continue
			}
			if envAllProxy == "" {
				envAllProxy = trimmedV
			}
		case "NO_PROXY":
			if trimmedV == "" {
				continue
			}
			hasNoProxy = true
		}
		env = append(env, e)
	}

	prefix := m.termuxPrefix()
	if !hasTmp && prefix != "" {
		env = append(env, "TMPDIR="+filepath.Join(prefix, "tmp"))
	}
	if m.HomeDir != "" {
		env = append(env, "HOME="+m.HomeDir)
	}
	env = androiddns.AppendSSLCertEnv(prefix, env)
	if m.dataBaseDir() != "" {
		env = append(env, "ZCODE_DATA_BASE_DIR="+m.dataBaseDir())
	}
	if !hasZCodeAppVersion {
		env = append(env, "ZCODE_APP_VERSION="+defaultZCodeAppVersion)
	}
	if secret, err := m.ensureCredentialSecret(); err == nil && secret != "" {
		env = append(env, "ZCODE_CREDENTIAL_SECRET="+secret)
	}
	if rg := m.ripgrepBin(); rg != "" {
		env = append(env, "ZCODE_RG_BINARY="+rg)
	}
	_, entry, builtinCfg, _ := m.ResolveRuntime()
	if builtinCfg != "" {
		env = append(env, "ZCODE_BUILTIN_PROVIDER_CONFIG_FILE="+builtinCfg)
	}

	chosenProxy := envHTTPSProxy
	if chosenProxy == "" {
		chosenProxy = envHTTPProxy
	}
	if chosenProxy == "" {
		chosenProxy = envAllProxy
	}
	if chosenProxy != "" {
		if envHTTPProxy == "" {
			env = append(env, "HTTP_PROXY="+chosenProxy)
		}
		if envHTTPSProxy == "" {
			env = append(env, "HTTPS_PROXY="+chosenProxy)
		}
	} else if runtime.GOOS == "android" || androiddns.NeedsAndroidProxyForBinary(bin) {
		if pURL := androiddns.LoopbackConnectProxyURL(); pURL != "" {
			env = append(env, "HTTP_PROXY="+pURL, "HTTPS_PROXY="+pURL, "http_proxy="+pURL, "https_proxy="+pURL)
		}
	}
	if !hasNoProxy {
		env = append(env, "NO_PROXY=127.0.0.1,localhost,::1", "no_proxy=127.0.0.1,localhost,::1")
	}

	extraPathDirs := []string{}
	if binDir := filepath.Dir(bin); binDir != "" && binDir != "." {
		extraPathDirs = append(extraPathDirs, binDir)
	}
	if entry != "" {
		extraPathDirs = append(extraPathDirs, filepath.Dir(entry))
	}
	if m.HomeDir != "" {
		extraPathDirs = append(extraPathDirs, filepath.Join(m.HomeDir, ".local", "bin"))
	}
	if prefix != "" {
		extraPathDirs = append(extraPathDirs, filepath.Join(prefix, "bin"))
	}
	env = mergePathEnv(env, extraPathDirs)
	cmd.Env = env
	return cmd
}

func mergePathEnv(env []string, extra []string) []string {
	pathIdx := -1
	curPath := ""
	for i, e := range env {
		if strings.HasPrefix(e, "PATH=") {
			pathIdx = i
			curPath = strings.TrimPrefix(e, "PATH=")
			break
		}
	}
	for _, dir := range extra {
		if dir != "" && !strings.Contains(string(os.PathListSeparator)+curPath+string(os.PathListSeparator), string(os.PathListSeparator)+dir+string(os.PathListSeparator)) {
			if curPath == "" {
				curPath = dir
			} else {
				curPath = dir + string(os.PathListSeparator) + curPath
			}
		}
	}
	if pathIdx >= 0 {
		env[pathIdx] = "PATH=" + curPath
	} else if curPath != "" {
		env = append(env, "PATH="+curPath)
	}
	return env
}

func (m *Manager) zcodeCommand(ctx context.Context, args ...string) (*exec.Cmd, error) {
	node, entry, _, err := m.ResolveRuntime()
	if err != nil {
		return nil, err
	}
	if strings.HasSuffix(entry, ".cjs") || strings.HasSuffix(entry, ".js") || strings.HasSuffix(entry, ".mjs") {
		allArgs := append([]string{entry}, args...)
		return m.command(ctx, node, allArgs...), nil
	}
	return m.command(ctx, entry, args...), nil
}

// Version returns ZCode's reported version string.
func (m *Manager) Version() string {
	_, entry, _, err := m.ResolveRuntime()
	if err != nil {
		return ""
	}
	fi, statErr := os.Stat(entry)
	if statErr != nil {
		return ""
	}
	m.verMu.Lock()
	defer m.verMu.Unlock()
	if m.verBin == entry && m.verModTime.Equal(fi.ModTime()) && m.version != "" {
		return m.version
	}
	verFile := filepath.Join(filepath.Dir(entry), "VERSION")
	if raw, rerr := os.ReadFile(verFile); rerr == nil {
		v := strings.TrimSpace(string(raw))
		if v != "" {
			m.verBin, m.verModTime, m.version = entry, fi.ModTime(), v
			return v
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd, cerr := m.zcodeCommand(ctx, "--version")
	if cerr != nil {
		return ""
	}
	out, oerr := cmd.Output()
	if oerr != nil {
		return ""
	}
	v := strings.TrimSpace(string(out))
	v = strings.TrimSpace(strings.TrimPrefix(v, "zcode"))
	m.verBin, m.verModTime, m.version = entry, fi.ModTime(), v
	return v
}

func (p *process) alive() bool {
	select {
	case <-p.exited:
		return false
	default:
		return true
	}
}

func (m *Manager) liveProc() *process {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.proc != nil && m.proc.alive() && m.starting == nil {
		return m.proc
	}
	return nil
}

func (m *Manager) Running() bool { return m.liveProc() != nil }

func (m *Manager) addLog(line string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.logs = append(m.logs, line)
	if len(m.logs) > 200 {
		m.logs = m.logs[len(m.logs)-200:]
	}
}

func (m *Manager) recentLogs(n int) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.logs) <= n {
		return append([]string(nil), m.logs...)
	}
	return append([]string(nil), m.logs[len(m.logs)-n:]...)
}

func (m *Manager) Ensure(ctx context.Context) (*process, error) {
	m.reaperOnce.Do(func() { go m.reaper() })
	for {
		m.mu.Lock()
		if m.starting != nil {
			wait := m.starting
			m.mu.Unlock()
			select {
			case <-wait:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
			m.mu.Lock()
			err, p := m.startErr, m.proc
			m.mu.Unlock()
			if p != nil && p.alive() {
				return p, nil
			}
			if err != nil {
				return nil, err
			}
			continue
		}
		if m.proc != nil && m.proc.alive() {
			p := m.proc
			m.mu.Unlock()
			return p, nil
		}
		done := make(chan struct{})
		m.starting = done
		m.mu.Unlock()

		p, err := m.start()

		m.mu.Lock()
		m.startErr = err
		m.starting = nil
		m.mu.Unlock()
		close(done)
		if err != nil {
			return nil, err
		}
		m.broadcastState("spawned", "")
		return p, nil
	}
}

func (m *Manager) start() (*process, error) {
	if _, _, _, err := m.ResolveRuntime(); err != nil {
		// Try auto-extracting a staged runtime archive silently before reporting missing
		_ = m.tryExtractStagedRuntime(nil)
	}
	dir := m.WorkspaceDir
	if fi, err := os.Stat(dir); dir == "" || err != nil || !fi.IsDir() {
		dir = m.HomeDir
	}
	cmd, err := m.zcodeCommand(context.Background(), "app-server", "--stdio", "--surface", "desktop", "--cwd", dir)
	if err != nil {
		return nil, err
	}
	cmd.Dir = dir
	procgroup.Setup(cmd)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("starting zcode: %w", err)
	}

	m.mu.Lock()
	m.gen++
	p := &process{gen: m.gen, cmd: cmd, stdin: stdin, exited: make(chan struct{}), calls: make(map[int64]chan rpcResult), started: time.Now()}
	m.proc = p
	m.mu.Unlock()

	go func() {
		sc := bufio.NewScanner(stderr)
		sc.Buffer(make([]byte, 64<<10), 1<<20)
		for sc.Scan() {
			m.addLog(sc.Text())
		}
	}()
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		m.readLoop(p, stdout)
	}()
	go func() {
		<-readerDone
		_ = cmd.Wait()
		close(p.exited)
		m.onExit(p)
	}()

	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	defer cancel()
	info, err := m.call(ctx, p, "runtime/capabilities", map[string]interface{}{
		"hostCapabilities": map[string]interface{}{
			"sessionDirectorySource":  true,
			"sessionWorkspaceRouting": true,
		},
	})
	if err != nil {
		m.stopProcess(p)
		if logs := m.recentLogs(6); len(logs) > 0 {
			return nil, fmt.Errorf("zcode app-server did not start: %v (%s)", err, strings.Join(logs, " | "))
		}
		return nil, fmt.Errorf("zcode app-server did not start: %w", err)
	}
	m.mu.Lock()
	m.initInfo = info
	m.mu.Unlock()
	m.syncAccountConfigBestEffort(p)
	return p, nil
}

func (m *Manager) onExit(p *process) {
	p.mu.Lock()
	calls := p.calls
	p.calls = map[int64]chan rpcResult{}
	p.mu.Unlock()
	for _, ch := range calls {
		ch <- rpcResult{err: errors.New("zcode app-server exited")}
	}
	m.evMu.Lock()
	for k, r := range m.pending {
		if r.gen == p.gen {
			delete(m.pending, k)
		}
	}
	for k := range m.pendingIDs {
		if strings.HasPrefix(k, fmt.Sprintf("%d:", p.gen)) {
			delete(m.pendingIDs, k)
		}
	}
	m.sessions = make(map[string]time.Time)
	m.attnFinal = nil
	m.evMu.Unlock()

	errText := ""
	if code := p.cmd.ProcessState; code != nil && !code.Success() {
		errText = code.String()
		if logs := m.recentLogs(4); len(logs) > 0 {
			errText += ": " + strings.Join(logs, " | ")
		}
	}
	attention.Default().AgentGone(attention.ZCode, errText)
	m.broadcastState("exited", errText)
}

func (m *Manager) stopProcess(p *process) {
	if p == nil || p.cmd.Process == nil {
		return
	}
	_ = p.stdin.Close()
	select {
	case <-p.exited:
		return
	case <-time.After(1500 * time.Millisecond):
	}
	pgid := p.cmd.Process.Pid
	procgroup.Terminate(pgid, false)
	select {
	case <-p.exited:
	case <-time.After(3 * time.Second):
		procgroup.Terminate(pgid, true)
		<-p.exited
	}
}

func (m *Manager) Stop() {
	m.mu.Lock()
	p := m.proc
	m.mu.Unlock()
	m.stopProcess(p)
}

func (m *Manager) StopAll() { m.Stop() }

func (m *Manager) write(p *process, v interface{}) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	if !p.alive() {
		return errors.New("zcode app-server is not running")
	}
	_, err = p.stdin.Write(append(b, '\n'))
	return err
}

func (m *Manager) call(ctx context.Context, p *process, method string, params interface{}) (json.RawMessage, error) {
	ch := make(chan rpcResult, 1)
	p.mu.Lock()
	p.nextID++
	id := p.nextID
	p.calls[id] = ch
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		delete(p.calls, id)
		p.mu.Unlock()
	}()
	msg := map[string]interface{}{"id": id, "method": method}
	if params != nil {
		msg["params"] = params
	}
	if err := m.write(p, msg); err != nil {
		return nil, err
	}
	select {
	case r := <-ch:
		if r.err == nil {
			m.trackResult(method, r.result)
		}
		return r.result, r.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (m *Manager) ensureSubscribed(ctx context.Context, p *process, sid string) error {
	if sid == "" || m.subscribed(sid) {
		return nil
	}
	dir := m.WorkspaceDir
	if dir == "" {
		dir = m.HomeDir
	}
	resumeParams := map[string]interface{}{
		"sessionId": sid,
		"workspace": map[string]string{"workspacePath": dir, "workspaceKey": dir},
	}
	_, _ = m.call(ctx, p, "session/resume", resumeParams)
	subParams := map[string]interface{}{
		"sessionId":       sid,
		"deliveryKind":    "desktop-continuous",
		"includeSnapshot": false,
	}
	if _, err := m.call(ctx, p, "session/subscribe", subParams); err != nil {
		return err
	}
	m.evMu.Lock()
	m.sessions[sid] = time.Now()
	m.evMu.Unlock()
	return nil
}

// Call executes one ZCode protocol RPC method, automatically starting app-server and resuming/subscribing
// the session when required.
func (m *Manager) Call(ctx context.Context, method string, params json.RawMessage) (json.RawMessage, error) {
	p, err := m.Ensure(ctx)
	if err != nil {
		return nil, err
	}
	var head struct {
		SessionID string `json:"sessionId"`
	}
	_ = json.Unmarshal(params, &head)
	if needsSubscription[method] && head.SessionID != "" {
		_ = m.ensureSubscribed(ctx, p, head.SessionID)
	}
	var decoded interface{}
	if len(params) > 0 {
		decoded = json.RawMessage(params)
	}
	res, err := m.call(ctx, p, method, decoded)
	if err == nil && head.SessionID != "" && method == "session/close" {
		m.evMu.Lock()
		delete(m.sessions, head.SessionID)
		m.evMu.Unlock()
	}
	return res, err
}

func (m *Manager) readLoop(p *process, r io.Reader) {
	rd := bufio.NewReaderSize(r, 1<<20)
	for {
		line, err := rd.ReadBytes('\n')
		if len(line) > 0 {
			m.handleLine(p, line)
		}
		if err != nil {
			return
		}
	}
}

func (m *Manager) handleLine(p *process, line []byte) {
	line = []byte(strings.TrimSpace(string(line)))
	if len(line) == 0 {
		return
	}
	var msg wireMessage
	if err := json.Unmarshal(line, &msg); err != nil {
		m.addLog("non-JSON output: " + truncate(string(line), 300))
		return
	}
	hasID := len(msg.ID) > 0 && string(msg.ID) != "null"
	switch {
	case msg.Method != "" && hasID:
		m.onServerRequest(p, msg, line)
	case msg.Method != "":
		m.onNotification(msg, line)
	case hasID:
		var id int64
		if json.Unmarshal(msg.ID, &id) != nil {
			return
		}
		p.mu.Lock()
		ch := p.calls[id]
		p.mu.Unlock()
		if ch == nil {
			return
		}
		if msg.Error != nil {
			ch <- rpcResult{err: msg.Error}
		} else {
			ch <- rpcResult{result: msg.Result}
		}
	}
}

func sessionIDOf(params json.RawMessage) string {
	var head struct {
		SessionID string `json:"sessionId"`
		Session   *struct {
			SessionID string `json:"sessionId"`
		} `json:"session"`
	}
	if json.Unmarshal(params, &head) != nil {
		return ""
	}
	if head.SessionID != "" {
		return head.SessionID
	}
	if head.Session != nil {
		return head.Session.SessionID
	}
	return ""
}

func defaultInternalReverseReply(method string) (interface{}, bool) {
	switch method {
	case "session/requestRuntimePreferences":
		return map[string]interface{}{
			"nativeSearchEnhancementsEnabled":      false,
			"toolSearchMode":                       "off",
			"totalTokensReminderEnabled":           false,
			"agentAlwaysBackgroundEnabled":         false,
			"memoryEnabled":                        false,
			"askUserQuestionAutoResolutionEnabled": true,
			"modelContextBudgetStrategy":           "preflight-v1",
		}, true
	case "session/readReplyLanguage":
		return map[string]interface{}{"language": nil}, true
	case "interaction/requestOfficialMcpAuthHeaders":
		return map[string]interface{}{"headers": map[string]string{}}, true
	default:
		return nil, false
	}
}

func (m *Manager) onServerRequest(p *process, msg wireMessage, line []byte) {
	if msg.Method == "interaction/requestProviderRuntimeHeaders" {
		go m.handleProviderRuntimeHeaders(p, msg)
		return
	}
	if reply, handled := defaultInternalReverseReply(msg.Method); handled {
		_ = m.write(p, map[string]interface{}{"id": msg.ID, "result": reply})
		return
	}
	if !appHandledRequests[msg.Method] {
		_ = m.write(p, map[string]interface{}{
			"id":    msg.ID,
			"error": map[string]interface{}{"code": -32601, "message": "not supported by Aura bridge: " + msg.Method},
		})
		return
	}
	sid := sessionIDOf(msg.Params)
	m.evMu.Lock()
	m.reqCounter++
	key := fmt.Sprintf("z%d", m.reqCounter)
	req := &PendingRequest{
		Key:       key,
		Method:    msg.Method,
		Params:    msg.Params,
		SessionID: sid,
		Received:  time.Now(),
		rawID:     msg.ID,
		gen:       p.gen,
	}
	m.pending[key] = req
	m.pendingIDs[fmt.Sprintf("%d:%s", p.gen, string(msg.ID))] = key
	if sid != "" {
		m.sessions[sid] = time.Now()
	}
	req.Seq = m.appendLocked(line, key)
	m.attnRequestLocked(req)
	m.evMu.Unlock()
}

func (m *Manager) onNotification(msg wireMessage, line []byte) {
	sid := sessionIDOf(msg.Params)
	m.evMu.Lock()
	defer m.evMu.Unlock()
	if sid != "" {
		if _, ok := m.sessions[sid]; ok {
			m.sessions[sid] = time.Now()
		}
	}
	m.attnNotificationLocked(msg.Method, sid, msg.Params)
	m.appendLocked(line, "")
}

func (m *Manager) trackResult(method string, result json.RawMessage) {
	switch method {
	case "session/create", "session/resume", "session/subscribe":
		if sid := sessionIDOf(result); sid != "" {
			m.evMu.Lock()
			m.sessions[sid] = time.Now()
			m.evMu.Unlock()
		}
	}
}

func (m *Manager) subscribed(sessionID string) bool {
	m.evMu.Lock()
	defer m.evMu.Unlock()
	_, ok := m.sessions[sessionID]
	return ok
}

// ReplyRequest answers a pending server->client request.
func (m *Manager) ReplyRequest(key string, result json.RawMessage, rpcErr *RPCError) error {
	m.evMu.Lock()
	req, ok := m.pending[key]
	if ok {
		delete(m.pending, key)
		delete(m.pendingIDs, fmt.Sprintf("%d:%s", req.gen, string(req.rawID)))
	}
	m.evMu.Unlock()
	if !ok {
		return errors.New("this request was already answered or has expired")
	}
	attention.Default().RemoveWaiting(attention.ZCode, "", key)
	m.mu.Lock()
	p := m.proc
	m.mu.Unlock()
	if p == nil || p.gen != req.gen || !p.alive() {
		return errors.New("zcode app-server restarted; the request is gone")
	}
	msg := map[string]interface{}{"id": req.rawID}
	if rpcErr != nil {
		msg["error"] = rpcErr
	} else {
		if len(result) == 0 {
			result = json.RawMessage("{}")
		}
		msg["result"] = result
	}
	return m.write(p, msg)
}

func (m *Manager) PendingRequests() []*PendingRequest {
	m.evMu.Lock()
	defer m.evMu.Unlock()
	return m.pendingLocked()
}

func (m *Manager) pendingLocked() []*PendingRequest {
	out := make([]*PendingRequest, 0, len(m.pending))
	for _, r := range m.pending {
		out = append(out, r)
	}
	for i := 1; i < len(out); i++ {
		for j := i; j > 0 && out[j].Seq < out[j-1].Seq; j-- {
			out[j], out[j-1] = out[j-1], out[j]
		}
	}
	return out
}

func (m *Manager) reaper() {
	t := time.NewTicker(time.Minute)
	defer t.Stop()
	for range t.C {
		p := m.liveProc()
		if p == nil {
			continue
		}
		cutoff := time.Now().Add(-idleUnsubscribe)
		var idle []string
		m.evMu.Lock()
		busy := map[string]bool{}
		for _, r := range m.pending {
			busy[r.SessionID] = true
		}
		for sid, last := range m.sessions {
			if last.Before(cutoff) && !busy[sid] {
				idle = append(idle, sid)
			}
		}
		m.evMu.Unlock()
		for _, sid := range idle {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			if _, err := m.call(ctx, p, "session/close", map[string]interface{}{"sessionId": sid}); err == nil {
				m.evMu.Lock()
				delete(m.sessions, sid)
				m.evMu.Unlock()
			}
			cancel()
		}
	}
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}
