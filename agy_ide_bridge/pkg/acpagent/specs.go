package acpagent

import (
	"bufio"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"gemini-server/pkg/attention"

	_ "modernc.org/sqlite"
)

// QwenSpec configures Qwen Code (`qwen --acp`) with built-in free Qwen OAuth device login.
func QwenSpec() Spec {
	return Spec{
		ID:             "qwen",
		DisplayName:    "Qwen Code",
		AttentionAgent: attention.Qwen,
		Args:           []string{"--acp"},
		InitTimeout:    120 * time.Second,
		SupportsOAuth:  true,
		AuthMethodID:   "qwen-oauth",
		LoginHint:      "Sign in free with your Qwen account (device code link opens in browser).",
		InstallHint:    "Qwen Code CLI not found (~/.local/bin/qwen). Install @qwen-code/qwen-code first.",
		DefaultModes: []ModeInfo{
			{ID: "default", Name: "Default", Description: "Ask before editing files or running commands"},
			{ID: "auto-edit", Name: "Auto-Edit", Description: "Apply file edits automatically"},
			{ID: "plan", Name: "Plan", Description: "Read-only planning mode"},
			{ID: "yolo", Name: "YOLO", Description: "Approve tool calls automatically"},
		},
		DefaultModels: []ModelInfo{
			{ID: "qwen3-coder-plus", DisplayName: "Qwen3 Coder Plus", Description: "Qwen OAuth (Free)", Free: true},
			{ID: "qwen3-coder-flash", DisplayName: "Qwen3 Coder Flash", Description: "Qwen OAuth (Free)", Free: true},
		},
		DefaultBins: func(homeDir, prefix string) []string {
			out := []string{filepath.Join(homeDir, ".local", "bin", "qwen")}
			if prefix != "" {
				out = append(out, filepath.Join(prefix, "bin", "qwen"))
			}
			return out
		},
		CheckAuth: func(homeDir string) AuthState {
			credPath := filepath.Join(homeDir, ".qwen", "oauth_creds.json")
			if raw, err := os.ReadFile(credPath); err == nil {
				var c map[string]interface{}
				if json.Unmarshal(raw, &c) == nil {
					at, _ := c["access_token"].(string)
					rt, _ := c["refresh_token"].(string)
					if strings.TrimSpace(at) != "" || strings.TrimSpace(rt) != "" {
						return AuthState{
							SignedIn: true,
							Status:   "ready",
							Method:   "qwen-oauth",
							Provider: "qwen-oauth",
							Detail:   "Signed in with Qwen OAuth",
						}
					}
				}
			}
			if strings.TrimSpace(os.Getenv("OPENAI_API_KEY")) != "" {
				return AuthState{
					SignedIn: true,
					Status:   "ready",
					Method:   "openai",
					Provider: "openai",
					Detail:   "Using OPENAI_API_KEY",
				}
			}
			return AuthState{
				SignedIn:   false,
				Status:     "idle",
				Method:     "qwen-oauth",
				Detail:     "Sign in with Qwen OAuth to use free Qwen models.",
				NeedsSetup: true,
			}
		},
		StartLogin: func(ctx context.Context, m *Manager, req LoginRequest) AuthState {
			// API key fallback when explicitly requested.
			if strings.EqualFold(req.Method, "apikey") && strings.TrimSpace(req.APIKey) != "" {
				settingsDir := filepath.Join(m.HomeDir, ".qwen")
				_ = os.MkdirAll(settingsDir, 0700)
				cfg := map[string]interface{}{
					"apiKey": req.APIKey,
				}
				if strings.TrimSpace(req.BaseURL) != "" {
					cfg["baseUrl"] = strings.TrimSpace(req.BaseURL)
				}
				if strings.TrimSpace(req.Model) != "" {
					cfg["model"] = strings.TrimSpace(req.Model)
				}
				b, _ := json.MarshalIndent(cfg, "", "  ")
				_ = os.WriteFile(filepath.Join(settingsDir, "aura-apikey.json"), b, 0600)
				return AuthState{
					Success:  true,
					SignedIn: true,
					Status:   "ready",
					Method:   "apikey",
					Provider: "openai",
					Model:    req.Model,
					Detail:   "API key saved",
				}
			}

			// Default: free Qwen OAuth device login via ACP authenticate("qwen-oauth").
			// Stop any previous qwen --acp process so stale background OAuth polls don't trigger rate limits.
			m.Stop()
			loginCtx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
			m.authMu.Lock()
			m.loginStop = cancel
			m.loginFlow = AuthState{
				Success:  true,
				SignedIn: false,
				Status:   "pending",
				Method:   "qwen-oauth",
				Provider: "qwen-oauth",
				Detail:   "Starting Qwen device login…",
			}
			m.authMu.Unlock()

			go func() {
				defer cancel()
				c, err := m.Ensure(loginCtx)
				if err != nil {
					m.authMu.Lock()
					m.loginFlow = AuthState{Success: false, Status: "error", Method: "qwen-oauth", Error: err.Error()}
					m.authMu.Unlock()
					return
				}
				// Run Authenticate in background; watch oauth_creds.json in parallel.
				authDone := make(chan error, 1)
				go func() {
					authDone <- c.Authenticate(loginCtx, "qwen-oauth")
				}()
				ticker := time.NewTicker(1200 * time.Millisecond)
				defer ticker.Stop()
				for {
					select {
					case err := <-authDone:
						st := m.authStatus()
						m.authMu.Lock()
						if st.SignedIn || err == nil {
							m.loginFlow = AuthState{
								Success:  true,
								SignedIn: true,
								Status:   "ready",
								Method:   "qwen-oauth",
								Provider: "qwen-oauth",
								Detail:   "Signed in with Qwen OAuth",
							}
						} else {
							errMsg := err.Error()
							if strings.Contains(strings.ToLower(errMsg), "too many requests") || strings.Contains(strings.ToLower(errMsg), "rate limit") {
								errMsg = "Qwen server is temporarily rate-limiting OAuth requests — wait 1–2 minutes and tap Start Qwen Code Login once (avoid tapping repeatedly)."
							}
							m.loginFlow = AuthState{
								Success: false,
								Status:  "error",
								Method:  "qwen-oauth",
								Error:   errMsg,
							}
						}
						m.authMu.Unlock()
						return
					case <-ticker.C:
						if st := m.authStatus(); st.SignedIn {
							m.authMu.Lock()
							m.loginFlow = st
							m.loginFlow.Status = "ready"
							m.loginFlow.Success = true
							m.authMu.Unlock()
							return
						}
					case <-loginCtx.Done():
						m.authMu.Lock()
						if m.loginFlow.Status == "pending" {
							m.loginFlow = AuthState{Success: false, Status: "error", Method: "qwen-oauth", Error: "Qwen login timed out or was cancelled"}
						}
						m.authMu.Unlock()
						return
					}
				}
			}()

			// Wait briefly (up to 4s) for the authUri to arrive so the first response often carries it directly.
			deadline := time.Now().Add(4 * time.Second)
			for time.Now().Before(deadline) {
				m.authMu.Lock()
				cur := m.loginFlow
				m.authMu.Unlock()
				if cur.URL != "" || cur.Status == "error" || cur.Status == "ready" {
					return cur
				}
				time.Sleep(250 * time.Millisecond)
			}
			m.authMu.Lock()
			cur := m.loginFlow
			m.authMu.Unlock()
			return cur
		},
		Logout: func(ctx context.Context, m *Manager) error {
			_ = os.Remove(filepath.Join(m.HomeDir, ".qwen", "oauth_creds.json"))
			_ = os.Remove(filepath.Join(m.HomeDir, ".qwen", "aura-apikey.json"))
			return nil
		},
	}
}

// KiloSpec configures Kilo CLI (`kilo acp`), supporting free provider keys (OpenRouter free / Kilo token / custom)
// plus Kilo device login attempt.
func KiloSpec() Spec {
	presets := []ProviderPreset{
		{
			ID:           "kilo",
			Name:         "Kilo Gateway",
			BaseURL:      "https://api.kilo.ai/api/gateway",
			DefaultModel: "kilo-auto/free",
			Models:       []string{"kilo-auto/free"},
			NeedsKey:     false,
			FreeNote:     "Use your Kilo token or free gateway models (kilo-auto/free).",
			DocsURL:      "https://app.kilo.ai",
		},
		{
			ID:           "openrouter",
			Name:         "OpenRouter (Free models)",
			BaseURL:      "https://openrouter.ai/api/v1",
			DefaultModel: "deepseek/deepseek-chat:free",
			Models: []string{
				"deepseek/deepseek-chat:free",
				"qwen/qwen3-coder:free",
				"meta-llama/llama-3.3-70b-instruct:free",
			},
			NeedsKey: true,
			FreeNote: "Free OpenRouter API key gives access to :free coding models.",
			DocsURL:  "https://openrouter.ai/keys",
		},
		{
			ID:           "google",
			Name:         "Google Gemini (Free tier)",
			BaseURL:      "https://generativelanguage.googleapis.com/v1beta/openai",
			DefaultModel: "gemini-2.5-flash",
			Models:       []string{"gemini-2.5-flash", "gemini-2.5-pro"},
			NeedsKey:     true,
			FreeNote:     "Free key from Google AI Studio.",
			DocsURL:      "https://aistudio.google.com/apikey",
		},
		{
			ID:           "groq",
			Name:         "Groq (Free tier)",
			BaseURL:      "https://api.groq.com/openai/v1",
			DefaultModel: "llama-3.3-70b-versatile",
			Models:       []string{"llama-3.3-70b-versatile", "qwen/qwen3-32b"},
			NeedsKey:     true,
			FreeNote:     "Fast free tier API key from Groq.",
			DocsURL:      "https://console.groq.com/keys",
		},
		{
			ID:           "openai",
			Name:         "Custom OpenAI-Compatible",
			BaseURL:      "",
			DefaultModel: "",
			NeedsKey:     true,
			FreeNote:     "Point at any local or free OpenAI-compatible server.",
		},
	}

	return Spec{
		ID:               "kilo",
		DisplayName:      "Kilo",
		AttentionAgent:   attention.Kilo,
		Args:             []string{"acp"},
		InitTimeout:      90 * time.Second,
		SupportsOAuth:    true,
		AuthMethodID:     "kilo-login",
		AllowAnonymous:   true,
		PreferFreeModels: true,
		DefaultFreeModel: "kilo/kilo-auto/free",
		ProviderPresets:  presets,
		LoginHint:        "Try Kilo device login or connect a free provider key (OpenRouter :free, Gemini AI Studio, Groq, or Kilo token).",
		InstallHint:      "Kilo binary not found (~/.local/bin/kilo).",
		DefaultModes: []ModeInfo{
			{ID: "code", Name: "Code", Description: "Default coding mode with tool permissions"},
			{ID: "ask", Name: "Ask", Description: "Read-only answers without editing files"},
			{ID: "debug", Name: "Debug", Description: "Systematic debugging mode"},
			{ID: "orchestrator", Name: "Orchestrator", Description: "Coordinate complex multi-step tasks"},
			{ID: "plan", Name: "Plan", Description: "Plan-only mode"},
		},
		DefaultModels: []ModelInfo{
			{ID: "kilo/kilo-auto/free", DisplayName: "Kilo Auto Free", Description: "Kilo Free Router", Free: true},
		},
		DefaultBins: func(homeDir, prefix string) []string {
			out := []string{
				filepath.Join(homeDir, ".local", "bin", "kilo"),
				filepath.Join(homeDir, ".local", "bin", "kilocode"),
			}
			if prefix != "" {
				out = append(out, filepath.Join(prefix, "bin", "kilo"))
			}
			return out
		},
		CheckAuth: func(homeDir string) AuthState {
			// 1. Check ~/.local/share/kilo/auth.json
			authPath := filepath.Join(homeDir, ".local", "share", "kilo", "auth.json")
			if raw, err := os.ReadFile(authPath); err == nil {
				var m map[string]interface{}
				if json.Unmarshal(raw, &m) == nil && len(m) > 0 {
					for k := range m {
						return AuthState{
							SignedIn: true,
							Status:   "ready",
							Method:   "apikey",
							Provider: k,
							Detail:   "Connected provider: " + k,
						}
					}
				}
			}
			// 2. Check ~/.local/share/kilo-uts/production.keyring.sqlite for a verified account (not a pending login handle).
			dbPath := filepath.Join(homeDir, ".local", "share", "kilo-uts", "production.keyring.sqlite")
			if _, err := os.Stat(dbPath); err == nil {
				if db, err := sql.Open("sqlite", dbPath); err == nil {
					var sub sql.NullString
					qerr := db.QueryRow("SELECT verified_sub FROM account WHERE revoking = 0 AND verified_sub IS NOT NULL AND trim(verified_sub) != '' LIMIT 1").Scan(&sub)
					_ = db.Close()
					if qerr == nil && strings.TrimSpace(sub.String) != "" {
						return AuthState{
							SignedIn: true,
							Status:   "ready",
							Method:   "kilo-account",
							Provider: "kilo",
							User:     strings.TrimSpace(sub.String),
							Detail:   "Signed in to Kilo account",
						}
					}
				}
			}
			// 3. Check custom aura provider config in ~/.config/kilo/kilo.json
			cfgPath := filepath.Join(homeDir, ".config", "kilo", "kilo.json")
			if raw, err := os.ReadFile(cfgPath); err == nil {
				var c map[string]interface{}
				if json.Unmarshal(raw, &c) == nil {
					if model, _ := c["model"].(string); model != "" {
						return AuthState{
							SignedIn: true,
							Status:   "ready",
							Method:   "provider",
							Model:    model,
							Detail:   "Configured model: " + model,
						}
					}
				}
			}
			return AuthState{
				SignedIn:   false,
				Status:     "idle",
				Detail:     "No Kilo account or provider configured yet. Sign in or add a free provider key (OpenRouter / Gemini / Groq).",
				NeedsSetup: true,
			}
		},
		ReadConfigModel: func(homeDir string) (string, string) {
			raw, err := os.ReadFile(filepath.Join(homeDir, ".config", "kilo", "kilo.json"))
			if err != nil {
				return "", ""
			}
			var c map[string]interface{}
			if json.Unmarshal(raw, &c) != nil {
				return "", ""
			}
			m, _ := c["model"].(string)
			if m == "kilo-auto/free" {
				m = "kilo/kilo-auto/free"
			}
			p, _, _ := strings.Cut(m, "/")
			return p, m
		},
		StartLogin: func(ctx context.Context, m *Manager, req LoginRequest) AuthState {
			if strings.EqualFold(req.Method, "device") || (req.APIKey == "" && req.Provider == "") {
				// Launch `kilo account login --device` and capture any URL/code emitted.
				bin, err := m.ResolveBinary()
				if err != nil {
					return AuthState{Success: false, Status: "error", Error: err.Error()}
				}
				lctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
				m.authMu.Lock()
				m.loginStop = cancel
				m.loginFlow = AuthState{
					Success: true,
					Status:  "pending",
					Method:  "device",
					Detail:  "Starting Kilo device login…",
				}
				m.authMu.Unlock()

				go func() {
					defer cancel()
					cmd := exec.CommandContext(lctx, bin, "account", "login", "--device")
					cmd.Env = cleanChildEnv(m.buildEnv(bin), "LD_PRELOAD")
					stdout, err1 := cmd.StdoutPipe()
					stderr, err2 := cmd.StderrPipe()
					if err1 != nil || err2 != nil || cmd.Start() != nil {
						m.authMu.Lock()
						m.loginFlow = AuthState{
							Success: false,
							Status:  "error",
							Method:  "device",
							Error:   "Could not start Kilo device login. Use a free provider API key (OpenRouter / Gemini / Groq) instead.",
						}
						m.authMu.Unlock()
						return
					}
					var errTail string
					scan := func(r interface{ Read([]byte) (int, error) }) {
						sc := bufio.NewScanner(r)
						for sc.Scan() {
							line := strings.TrimSpace(sc.Text())
							if line == "" {
								continue
							}
							m.logf("[kilo-login] %s", line)
							errTail = line
							if u := extractAuthURL(line); u != "" {
								m.setLoginURL(u, extractUserCode(line))
							} else if c := extractUserCode(line); c != "" {
								m.setLoginURL("", c)
							}
						}
					}
					done := make(chan struct{}, 2)
					go func() { scan(stdout); done <- struct{}{} }()
					go func() { scan(stderr); done <- struct{}{} }()
					werr := cmd.Wait()
					<-done
					<-done
					st := m.authStatus()
					m.authMu.Lock()
					if st.SignedIn {
						m.loginFlow = st
						m.loginFlow.Status = "ready"
						m.loginFlow.Success = true
					} else if werr != nil {
						msg := errTail
						if msg == "" {
							msg = werr.Error()
						}
						m.loginFlow = AuthState{
							Success: false,
							Status:  "error",
							Method:  "device",
							Error:   msg + " — You can connect a free provider API key (OpenRouter :free / Gemini / Groq) below.",
						}
					} else {
						m.loginFlow = AuthState{
							Success: false,
							Status:  "error",
							Method:  "device",
							Error:   "Kilo login finished without storing credentials. Use a free provider API key below.",
						}
					}
					m.authMu.Unlock()
				}()

				deadline := time.Now().Add(4 * time.Second)
				for time.Now().Before(deadline) {
					m.authMu.Lock()
					cur := m.loginFlow
					m.authMu.Unlock()
					if cur.URL != "" || cur.Status == "error" || cur.Status == "ready" {
						return cur
					}
					time.Sleep(250 * time.Millisecond)
				}
				m.authMu.Lock()
				cur := m.loginFlow
				m.authMu.Unlock()
				return cur
			}

			// Provider / API-key config writer (~/.local/share/kilo/auth.json + ~/.config/kilo/kilo.json).
			prov := strings.ToLower(strings.TrimSpace(req.Provider))
			if prov == "" {
				prov = "openrouter"
			}
			key := strings.TrimSpace(req.APIKey)
			baseURL := strings.TrimSpace(req.BaseURL)
			model := strings.TrimSpace(req.Model)
			for _, p := range presets {
				if p.ID == prov {
					if baseURL == "" {
						baseURL = p.BaseURL
					}
					if model == "" {
						model = p.DefaultModel
					}
					break
				}
			}
			if key == "" && prov != "kilo" {
				return AuthState{Success: false, Status: "error", Error: "API key is required for " + prov}
			}
			if model == "" {
				return AuthState{Success: false, Status: "error", Error: "Model ID is required"}
			}

			// Save auth.json in opencode/kilo format.
			authDir := filepath.Join(m.HomeDir, ".local", "share", "kilo")
			_ = os.MkdirAll(authDir, 0700)
			authPath := filepath.Join(authDir, "auth.json")
			authMap := map[string]interface{}{}
			if raw, err := os.ReadFile(authPath); err == nil {
				_ = json.Unmarshal(raw, &authMap)
			}
			if key != "" {
				authMap[prov] = map[string]interface{}{"type": "api", "key": key}
				b, _ := json.MarshalIndent(authMap, "", "  ")
				if err := os.WriteFile(authPath, b, 0600); err != nil {
					return AuthState{Success: false, Status: "error", Error: err.Error()}
				}
			}

			// Save ~/.config/kilo/kilo.json with provider baseURL & default model.
			cfgDir := filepath.Join(m.HomeDir, ".config", "kilo")
			_ = os.MkdirAll(cfgDir, 0700)
			cfgPath := filepath.Join(cfgDir, "kilo.json")
			cfg := map[string]interface{}{"$schema": "https://kilo.ai/config.json"}
			if raw, err := os.ReadFile(cfgPath); err == nil {
				_ = json.Unmarshal(raw, &cfg)
			}
			fullModel := model
			if !strings.Contains(fullModel, "/") {
				fullModel = prov + "/" + model
			} else if prov == "kilo" && fullModel == "kilo-auto/free" {
				fullModel = "kilo/kilo-auto/free"
			}
			cfg["model"] = fullModel
			// Do not write a partial keyless `provider.kilo` entry that shadows Kilo's logged-in account provider.
			if key == "" && prov == "kilo" {
				if provsMap, ok := cfg["provider"].(map[string]interface{}); ok {
					delete(provsMap, "kilo")
					if len(provsMap) == 0 {
						delete(cfg, "provider")
					}
				}
			} else {
				provsMap, _ := cfg["provider"].(map[string]interface{})
				if provsMap == nil {
					provsMap = map[string]interface{}{}
				}
				pEntry := map[string]interface{}{
					"models": map[string]interface{}{
						model: map[string]interface{}{"name": model},
					},
				}
				opts := map[string]interface{}{}
				if baseURL != "" {
					opts["baseURL"] = baseURL
				}
				if key != "" {
					opts["apiKey"] = key
				}
				if len(opts) > 0 {
					pEntry["options"] = opts
				}
				provsMap[prov] = pEntry
				cfg["provider"] = provsMap
			}
			cb, _ := json.MarshalIndent(cfg, "", "  ")
			if err := os.WriteFile(cfgPath, cb, 0600); err != nil {
				return AuthState{Success: false, Status: "error", Error: err.Error()}
			}

			m.Stop()
			return AuthState{
				Success:  true,
				SignedIn: true,
				Status:   "ready",
				Method:   "provider",
				Provider: prov,
				Model:    fullModel,
				Detail:   "Saved " + prov + " (" + fullModel + ")",
			}
		},
		Logout: func(ctx context.Context, m *Manager) error {
			_ = os.Remove(filepath.Join(m.HomeDir, ".local", "share", "kilo", "auth.json"))
			_ = os.Remove(filepath.Join(m.HomeDir, ".config", "kilo", "kilo.json"))
			return nil
		},
	}
}

func cleanChildEnv(extra []string, stripKeys ...string) []string {
	drop := map[string]bool{}
	for _, k := range stripKeys {
		drop[strings.ToUpper(k)] = true
	}
	merged := map[string]string{}
	order := []string{}
	add := func(kv string) {
		k, v, ok := strings.Cut(kv, "=")
		if !ok || drop[strings.ToUpper(k)] {
			return
		}
		if _, exists := merged[k]; !exists {
			order = append(order, k)
		}
		merged[k] = v
	}
	for _, kv := range os.Environ() {
		add(kv)
	}
	for _, kv := range extra {
		add(kv)
	}
	out := make([]string, 0, len(order))
	for _, k := range order {
		out = append(out, k+"="+merged[k])
	}
	return out
}

func _unusedErr() error { return errors.New("unused") }
