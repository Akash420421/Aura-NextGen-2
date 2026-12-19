package zcode

import (
	"bufio"
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

type AuthUser struct {
	UserID string `json:"user_id,omitempty"`
	Email  string `json:"email,omitempty"`
	Name   string `json:"name,omitempty"`
	Avatar string `json:"avatar,omitempty"`
}

type AuthState struct {
	SignedIn bool      `json:"signed_in"`
	Verified bool      `json:"verified"`
	Provider string    `json:"provider,omitempty"`
	Model    string    `json:"model,omitempty"`
	User     *AuthUser `json:"user,omitempty"`
}

type loginJSONResult struct {
	Status   string    `json:"status"`
	Provider string    `json:"provider"`
	Model    string    `json:"model"`
	User     *AuthUser `json:"user"`
	Error    string    `json:"error"`
}

// parseLoginStdout parses `zcode login --no-browser --json` output whether pretty-printed across
// multiple lines (zcode.cjs formatJson) or preceded/followed by extra text lines.
func parseLoginStdout(rawOut string) loginJSONResult {
	trimmed := strings.TrimSpace(rawOut)
	if trimmed == "" {
		return loginJSONResult{}
	}
	var whole loginJSONResult
	if json.Unmarshal([]byte(trimmed), &whole) == nil && (whole.Status != "" || whole.Error != "") {
		return whole
	}
	var last loginJSONResult
	for i := 0; i < len(trimmed); i++ {
		if trimmed[i] != '{' {
			continue
		}
		dec := json.NewDecoder(strings.NewReader(trimmed[i:]))
		var cand loginJSONResult
		if dec.Decode(&cand) == nil && (cand.Status != "" || cand.Error != "") {
			last = cand
		}
	}
	return last
}

type authLoginJob struct {
	mu       sync.Mutex
	FlowID   string    `json:"flow_id"`
	Provider string    `json:"provider"`
	Status   string    `json:"status"` // "pending" | "ready" | "error"
	URL      string    `json:"url,omitempty"`
	Model    string    `json:"model,omitempty"`
	User     *AuthUser `json:"user,omitempty"`
	Error    string    `json:"error,omitempty"`
	cancel   context.CancelFunc
}

func (j *authLoginJob) snapshot() map[string]interface{} {
	j.mu.Lock()
	defer j.mu.Unlock()
	res := map[string]interface{}{
		"flow_id":  j.FlowID,
		"provider": j.Provider,
		"status":   j.Status,
	}
	if j.URL != "" {
		res["url"] = j.URL
	}
	if j.Model != "" {
		res["model"] = j.Model
	}
	if j.User != nil {
		res["user"] = j.User
	}
	if j.Error != "" {
		res["error"] = j.Error
	}
	return res
}

var urlRegex = regexp.MustCompile(`https?://[^\s"'<>]+`)

func extractAuthorizeURL(line string) string {
	return strings.TrimRight(urlRegex.FindString(line), ".,);")
}

func (m *Manager) authMetaPath() string {
	return filepath.Join(m.dataBaseDir(), ".zcode", "aura-auth-meta.json")
}

func (m *Manager) credentialsPath() string {
	if env := strings.TrimSpace(os.Getenv("ZCODE_CREDENTIALS_FILE")); env != "" {
		return env
	}
	return filepath.Join(m.stateRoot(), "credentials.json")
}

func (m *Manager) readAuthState() AuthState {
	hasCreds := m.hasOAuthCredentials()
	if !hasCreds {
		return AuthState{SignedIn: false, Verified: false}
	}
	raw, err := os.ReadFile(m.authMetaPath())
	if err == nil {
		var st AuthState
		if json.Unmarshal(raw, &st) == nil && st.SignedIn {
			st.Verified = true
			return st
		}
	}
	// OAuth credentials exist (e.g. logged in from CLI directly) without Aura login metadata.
	return AuthState{
		SignedIn: true,
		Verified: false,
		Provider: m.inferActiveOAuthProviderFromCredentials(),
	}
}

func (m *Manager) inferActiveOAuthProviderFromConfig() string {
	cfg := m.loadProviderConfig()
	if cfg.Config.DefaultSelection != nil {
		if strings.Contains(cfg.Config.DefaultSelection.ProviderID, "bigmodel") {
			return "bigmodel"
		}
		if strings.Contains(cfg.Config.DefaultSelection.ProviderID, "zai") {
			return "zai"
		}
	}
	return "zai"
}

func (m *Manager) writeAuthMeta(st AuthState) {
	p := m.authMetaPath()
	_ = os.MkdirAll(filepath.Dir(p), 0700)
	b, _ := json.MarshalIndent(st, "", "  ")
	_ = os.WriteFile(p, b, 0600)
}

func (m *Manager) handleAuthStatus(w http.ResponseWriter, r *http.Request) {
	st := m.readAuthState()
	m.authMu.Lock()
	job := m.loginJob
	m.authMu.Unlock()
	resp := map[string]interface{}{
		"success":          true,
		"signed_in":        st.SignedIn,
		"verified":         st.Verified,
		"provider":         st.Provider,
		"model":            st.Model,
		"user":             st.User,
		"credentials_file": m.credentialsPath(),
	}
	if st.SignedIn && r.URL.Query().Get("refresh") == "1" {
		active, planName := m.checkStartPlanStatus()
		resp["start_plan_active"] = active
		if planName != "" {
			resp["active_plan"] = planName
		}
	}
	if job != nil {
		resp["login"] = job.snapshot()
	}
	writeJSON(w, http.StatusOK, resp)
}

func (m *Manager) handleAuthLogin(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Provider string `json:"provider"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body)
	provider := strings.ToLower(strings.TrimSpace(body.Provider))
	if provider != "bigmodel" {
		provider = "zai"
	}

	m.authMu.Lock()
	if m.loginJob != nil && m.loginJob.cancel != nil {
		m.loginJob.cancel()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	flowID := time.Now().Format("20060102150405.000")
	job := &authLoginJob{
		FlowID:   flowID,
		Provider: provider,
		Status:   "pending",
		cancel:   cancel,
	}
	m.loginJob = job
	m.authMu.Unlock()

	cmd, err := m.zcodeCommand(ctx, "login", provider, "--no-browser", "--json")
	if err != nil {
		cancel()
		job.mu.Lock()
		job.Status = "error"
		job.Error = err.Error()
		job.mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		cancel()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		cancel()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if err := cmd.Start(); err != nil {
		cancel()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}

	urlReady := make(chan string, 1)
	stderrDone := make(chan struct{})
	var stderrMu sync.Mutex
	var stderrErrLine string
	var lastStderrLine string
	go func() {
		defer close(stderrDone)
		sc := bufio.NewScanner(stderr)
		sc.Buffer(make([]byte, 16<<10), 256<<10)
		sentURL := false
		for sc.Scan() {
			line := sc.Text()
			m.addLog("[login] " + line)
			trimmed := strings.TrimSpace(line)
			if !sentURL {
				if u := extractAuthorizeURL(line); u != "" {
					job.mu.Lock()
					job.URL = u
					job.mu.Unlock()
					select {
					case urlReady <- u:
					default:
					}
					sentURL = true
					continue
				}
			}
			if trimmed != "" {
				stderrMu.Lock()
				lastStderrLine = trimmed
				if strings.HasPrefix(strings.ToLower(trimmed), "error:") {
					stderrErrLine = strings.TrimSpace(trimmed[len("error:"):])
				}
				stderrMu.Unlock()
			}
		}
		if !sentURL {
			close(urlReady)
		}
	}()

	go func() {
		defer cancel()
		var outLines []string
		sc := bufio.NewScanner(stdout)
		sc.Buffer(make([]byte, 16<<10), 512<<10)
		for sc.Scan() {
			outLines = append(outLines, sc.Text())
		}
		werr := cmd.Wait()
		<-stderrDone
		rawOut := strings.TrimSpace(strings.Join(outLines, "\n"))
		parsed := parseLoginStdout(rawOut)
		if werr == nil && parsed.Status == "ready" {
			provName := parsed.Provider
			if provName == "" {
				provName = provider
			}
			m.clearOAuthTokenCache()
			m.writeAuthMeta(AuthState{
				SignedIn: true,
				Verified: true,
				Provider: provName,
				Model:    parsed.Model,
				User:     parsed.User,
			})
			job.mu.Lock()
			job.Status = "ready"
			job.Model = parsed.Model
			job.User = parsed.User
			job.mu.Unlock()
			// Restart app-server cleanly so new account credentials take effect immediately
			if m.Running() {
				m.Stop()
			}
			return
		}
		errMsg := strings.TrimSpace(parsed.Error)
		if errMsg == "" {
			stderrMu.Lock()
			if stderrErrLine != "" {
				errMsg = stderrErrLine
			} else if lastStderrLine != "" && extractAuthorizeURL(lastStderrLine) == "" {
				errMsg = lastStderrLine
			}
			stderrMu.Unlock()
		}
		if errMsg == "" && werr != nil {
			errMsg = werr.Error()
		}
		if errMsg == "" {
			errMsg = "ZCode sign-in did not complete"
		}
		job.mu.Lock()
		job.Status = "error"
		job.Error = errMsg
		job.mu.Unlock()
	}()

	var authURL string
	select {
	case u := <-urlReady:
		authURL = u
	case <-time.After(12 * time.Second):
	}
	snap := job.snapshot()
	snap["success"] = true
	if authURL != "" {
		snap["url"] = authURL
	}
	writeJSON(w, http.StatusOK, snap)
}

func (m *Manager) handleAuthLoginStatus(w http.ResponseWriter, r *http.Request) {
	m.authMu.Lock()
	job := m.loginJob
	m.authMu.Unlock()
	if job == nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "status": "idle"})
		return
	}
	snap := job.snapshot()
	snap["success"] = true
	writeJSON(w, http.StatusOK, snap)
}

func (m *Manager) handleAuthLogout(w http.ResponseWriter, r *http.Request) {
	m.authMu.Lock()
	if m.loginJob != nil && m.loginJob.cancel != nil {
		m.loginJob.cancel()
		m.loginJob = nil
	}
	m.authMu.Unlock()

	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()
	if cmd, err := m.zcodeCommand(ctx, "logout"); err == nil {
		_ = cmd.Run()
	}
	m.clearLocalOAuthCredentials()
	_ = os.Remove(m.authMetaPath())
	m.clearOAuthTokenCache()
	if m.Running() {
		m.Stop()
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "signed_in": false})
}
