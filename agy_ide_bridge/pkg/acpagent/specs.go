package acpagent

import (
	"bufio"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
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
							m.loginFlow = AuthState{
								Success: false,
								Status:  "error",
								Method:  "qwen-oauth",
								Error:   err.Error(),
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

// GooseSpec configures Goose ACP (`goose-acp`), storing provider config in ~/.config/goose/config.yaml
// and secrets in ~/.config/goose/aura-secrets.json (injected as env vars with GOOSE_DISABLE_KEYRING=1).
func GooseSpec() Spec {
	presets := []ProviderPreset{
		{
			ID:           "google",
			Name:         "Google Gemini (Free, no card)",
			DefaultModel: "gemini-2.5-flash",
			Models:       []string{"gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"},
			NeedsKey:     true,
			FreeNote:     "100% free API key from Google AI Studio (no card required).",
			DocsURL:      "https://aistudio.google.com/apikey",
		},
		{
			ID:           "groq",
			Name:         "Groq (Free, no card)",
			DefaultModel: "llama-3.3-70b-versatile",
			Models:       []string{"llama-3.3-70b-versatile", "qwen/qwen3-32b"},
			NeedsKey:     true,
			FreeNote:     "Fast free tier key from Groq (no card required).",
			DocsURL:      "https://console.groq.com/keys",
		},
		{
			ID:           "openrouter",
			Name:         "OpenRouter (:free, no card)",
			DefaultModel: "qwen/qwen3-coder:free",
			Models: []string{
				"qwen/qwen3-coder:free",
				"meta-llama/llama-3.3-70b-instruct:free",
				"deepseek/deepseek-chat:free",
			},
			NeedsKey: true,
			FreeNote: "Use an OpenRouter key with :free models (no card required).",
			DocsURL:  "https://openrouter.ai/keys",
		},
		{
			ID:           "ollama",
			Name:         "Ollama (Local)",
			BaseURL:      "http://127.0.0.1:11434",
			DefaultModel: "qwen2.5-coder:7b",
			Models:       []string{"qwen2.5-coder:7b", "llama3.2:3b"},
			NeedsKey:     false,
			FreeNote:     "No key needed — connects to a running local Ollama server.",
		},
		{
			ID:           "opencode_zen",
			Name:         "OpenCode Zen",
			DefaultModel: "deepseek-v4.1-flash-free",
			Models:       []string{"deepseek-v4.1-flash-free", "deepseek-v4-flash", "glm-5.3-flash"},
			NeedsKey:     true,
			FreeNote:     "Requires an OPENCODE_API_KEY.",
		},
		{
			ID:           "huggingface",
			Name:         "Hugging Face (Card required)",
			DefaultModel: "Qwen/Qwen3-Coder-Next",
			NeedsKey:     true,
			FreeNote:     "HF Inference Providers return HTTP 402 without a verified billing card. Prefer Google AI Studio, Groq, or OpenRouter :free.",
			DocsURL:      "https://huggingface.co/settings/tokens",
		},
		{
			ID:           "openai",
			Name:         "OpenAI-Compatible",
			BaseURL:      "",
			DefaultModel: "",
			NeedsKey:     true,
			FreeNote:     "Any OpenAI-compatible API endpoint and key.",
		},
	}

	readGooseCfg := func(homeDir string) map[string]string {
		out := map[string]string{}
		raw, err := os.ReadFile(filepath.Join(homeDir, ".config", "goose", "aura-provider.json"))
		if err != nil {
			return out
		}
		_ = json.Unmarshal(raw, &out)
		return out
	}

	providerEnvKey := func(provider string) string {
		switch strings.ToLower(provider) {
		case "google":
			return "GOOGLE_API_KEY"
		case "openrouter":
			return "OPENROUTER_API_KEY"
		case "groq":
			return "GROQ_API_KEY"
		case "opencode_zen":
			return "OPENCODE_API_KEY"
		case "huggingface":
			return "HF_TOKEN"
		case "openai":
			return "OPENAI_API_KEY"
		case "anthropic":
			return "ANTHROPIC_API_KEY"
		default:
			return ""
		}
	}

	return Spec{
		ID:              "goose",
		DisplayName:     "Goose",
		AttentionAgent:  attention.Goose,
		Args:            nil,
		InitTimeout:     60 * time.Second,
		SupportsOAuth:   false,
		AllowAnonymous:  false,
		ProviderPresets: presets,
		LoginHint:       "Pick a free provider (Gemini AI Studio, OpenRouter :free, Groq, or local Ollama) to configure Goose.",
		InstallHint:     "Goose ACP binary not found (~/.local/bin/goose).",
		DefaultModes: []ModeInfo{
			{ID: "auto", Name: "Auto", Description: "Run tools automatically"},
			{ID: "approve", Name: "Approve", Description: "Ask before running tools"},
			{ID: "smart_approve", Name: "Smart Approve", Description: "Ask for risky actions only"},
			{ID: "chat", Name: "Chat", Description: "Chat without running tools"},
		},
		DefaultModels: []ModelInfo{
			{ID: "gemini-2.5-flash", DisplayName: "Gemini 2.5 Flash", Description: "Google Gemini (Free tier)", Free: true},
			{ID: "deepseek/deepseek-chat:free", DisplayName: "DeepSeek Chat (Free)", Description: "OpenRouter :free", Free: true},
		},
		DefaultBins: func(homeDir, prefix string) []string {
			out := []string{filepath.Join(homeDir, ".local", "bin", "goose")}
			if prefix != "" {
				out = append(out, filepath.Join(prefix, "bin", "goose"))
			}
			return out
		},
		ExtraEnv: func(homeDir, prefix string) []string {
			env := []string{"GOOSE_DISABLE_KEYRING=1"}
			cfg := readGooseCfg(homeDir)
			prov := cfg["provider"]
			model := cfg["model"]
			key := cfg["api_key"]
			base := cfg["base_url"]
			if prov != "" {
				env = append(env, "GOOSE_PROVIDER="+prov)
			}
			if model != "" {
				env = append(env, "GOOSE_MODEL="+model)
			}
			if key != "" {
				if envK := providerEnvKey(prov); envK != "" {
					env = append(env, envK+"="+key)
					if prov == "google" {
						env = append(env, "GEMINI_API_KEY="+key)
					}
				}
			}
			if base != "" {
				switch prov {
				case "ollama":
					env = append(env, "OLLAMA_HOST="+base)
				case "openai":
					env = append(env, "OPENAI_HOST="+base)
				}
			}
			return env
		},
		ReadConfigModel: func(homeDir string) (string, string) {
			cfg := readGooseCfg(homeDir)
			return cfg["provider"], cfg["model"]
		},
		WriteModel: func(homeDir, modelID string) error {
			cfg := readGooseCfg(homeDir)
			if len(cfg) == 0 {
				return nil
			}
			cfg["model"] = modelID
			return writeGooseFiles(homeDir, cfg)
		},
		CheckAuth: func(homeDir string) AuthState {
			cfg := readGooseCfg(homeDir)
			if cfg["provider"] != "" && cfg["model"] != "" {
				return AuthState{
					SignedIn: true,
					Status:   "ready",
					Method:   "provider",
					Provider: cfg["provider"],
					Model:    cfg["model"],
					Detail:   fmt.Sprintf("Configured: %s / %s", cfg["provider"], cfg["model"]),
				}
			}
			if _, err := os.Stat(filepath.Join(homeDir, ".config", "goose", "config.yaml")); err == nil {
				return AuthState{
					SignedIn: true,
					Status:   "ready",
					Method:   "config",
					Detail:   "Using ~/.config/goose/config.yaml",
				}
			}
			return AuthState{
				SignedIn:   false,
				Status:     "idle",
				Detail:     "Choose a free provider (Gemini / OpenRouter :free / Groq / Ollama) to start Goose.",
				NeedsSetup: true,
			}
		},
		StartLogin: func(ctx context.Context, m *Manager, req LoginRequest) AuthState {
			prov := strings.ToLower(strings.TrimSpace(req.Provider))
			if prov == "" {
				prov = "google"
			}
			model := strings.TrimSpace(req.Model)
			base := strings.TrimSpace(req.BaseURL)
			key := strings.TrimSpace(req.APIKey)
			needsKey := true
			for _, p := range presets {
				if p.ID == prov {
					if model == "" {
						model = p.DefaultModel
					}
					if base == "" {
						base = p.BaseURL
					}
					needsKey = p.NeedsKey
					break
				}
			}
			if needsKey && key == "" {
				return AuthState{Success: false, Status: "error", Error: "API key is required for " + prov}
			}
			if model == "" {
				return AuthState{Success: false, Status: "error", Error: "Model ID is required"}
			}
			cfg := map[string]string{
				"provider": prov,
				"model":    model,
				"api_key":  key,
				"base_url": base,
			}
			if err := writeGooseFiles(m.HomeDir, cfg); err != nil {
				return AuthState{Success: false, Status: "error", Error: err.Error()}
			}
			m.Stop()
			return AuthState{
				Success:  true,
				SignedIn: true,
				Status:   "ready",
				Method:   "provider",
				Provider: prov,
				Model:    model,
				Detail:   fmt.Sprintf("Configured %s (%s)", prov, model),
			}
		},
		Logout: func(ctx context.Context, m *Manager) error {
			_ = os.Remove(filepath.Join(m.HomeDir, ".config", "goose", "aura-provider.json"))
			_ = os.Remove(filepath.Join(m.HomeDir, ".config", "goose", "config.yaml"))
			return nil
		},
	}
}

func writeGooseFiles(homeDir string, cfg map[string]string) error {
	dir := filepath.Join(homeDir, ".config", "goose")
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(dir, "aura-provider.json"), b, 0600); err != nil {
		return err
	}
	// Write clean config.yaml (no secret inside yaml; secret is injected via env var).
	yaml := fmt.Sprintf("GOOSE_PROVIDER: %q\nGOOSE_MODEL: %q\nGOOSE_MODE: \"approve\"\nactive_provider: %q\n", cfg["provider"], cfg["model"], cfg["provider"])
	if cfg["base_url"] != "" && cfg["provider"] == "ollama" {
		yaml += fmt.Sprintf("OLLAMA_HOST: %q\n", cfg["base_url"])
	}
	return os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(yaml), 0600)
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
