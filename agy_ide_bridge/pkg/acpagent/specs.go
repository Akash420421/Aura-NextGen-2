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

// GooseSpec configures Goose ACP (`goose`) using the free Codex ChatGPT OAuth login already stored in
// ~/.codex/auth.json. Tokens/config are synced automatically to ~/.config/goose (no API key needed).
func GooseSpec() Spec {
	return Spec{
		ID:               "goose",
		DisplayName:      "Goose",
		AttentionAgent:   attention.Goose,
		Args:             nil,
		InitTimeout:      90 * time.Second,
		SupportsOAuth:    false,
		AllowAnonymous:   false,
		PreferFreeModels: true,
		DefaultFreeModel: gooseDefaultModel,
		ProviderPresets: []ProviderPreset{
			{
				ID:           gooseProviderCodex,
				Name:         "ChatGPT / Codex Login (Free)",
				DefaultModel: gooseDefaultModel,
				Models:       []string{gooseDefaultModel, "gpt-6-luna"},
				NeedsKey:     false,
				FreeNote:     "No API key needed — reuses your Codex ChatGPT sign-in (sign in once in Settings → Agents → Codex).",
			},
		},
		LoginHint:   "Goose reuses your Codex ChatGPT login automatically (free, no API key). If not signed in yet, open Codex in Settings → Agents and sign in once.",
		InstallHint: "Goose ACP binary not found (~/.local/bin/goose).",
		DefaultModes: []ModeInfo{
			{ID: "auto", Name: "Auto", Description: "Run tools automatically"},
			{ID: "approve", Name: "Approve", Description: "Ask before running tools"},
			{ID: "smart_approve", Name: "Smart Approve", Description: "Ask for risky actions only"},
			{ID: "chat", Name: "Chat", Description: "Chat without running tools"},
		},
		DefaultModels: []ModelInfo{
			{ID: gooseDefaultModel, DisplayName: "GPT-5.6-Luna (ChatGPT Codex)", Description: "Uses Codex ChatGPT login (free)", Free: true},
			{ID: "gpt-6-luna", DisplayName: "GPT-6-Luna (ChatGPT Codex)", Description: "Uses Codex ChatGPT login (free)", Free: true},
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
			if homeDir != "" {
				env = append(env,
					"XDG_CONFIG_HOME="+filepath.Join(homeDir, ".config"),
					"XDG_DATA_HOME="+filepath.Join(homeDir, ".local", "share"),
				)
			}
			if homeDir == "" || gooseDisabled(homeDir) {
				return env
			}
			model := resolveGooseModel(homeDir, "")
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			_, _ = syncGooseCodexAuth(ctx, homeDir, model, false)
			cancel()
			env = append(env, "GOOSE_PROVIDER="+gooseProviderCodex, "GOOSE_MODEL="+model)
			return env
		},
		CheckAuth: func(homeDir string) AuthState {
			return gooseCodexReadOnlyStatus(homeDir)
		},
		StartLogin: func(ctx context.Context, m *Manager, req LoginRequest) AuthState {
			prov := strings.ToLower(strings.TrimSpace(req.Provider))
			if prov != "" && prov != gooseProviderCodex && prov != "chatgpt" && prov != "codex" {
				return AuthState{Success: false, Status: "error", Error: "Goose only uses the free Codex ChatGPT login. Sign in to Codex in Settings → Agents → Codex."}
			}
			model := strings.TrimSpace(req.Model)
			if model == "" {
				model = resolveGooseModel(m.HomeDir, "")
			}
			_ = os.Remove(filepath.Join(gooseDir(m.HomeDir), gooseDisabledFile))
			st, err := syncGooseCodexAuth(ctx, m.HomeDir, model, false)
			if err != nil {
				if st.Error == "" {
					st.Error = err.Error()
				}
				st.Success = false
				st.SignedIn = false
				if st.Status == "" {
					st.Status = "error"
				}
				return st
			}
			m.Stop()
			return st
		},
		Logout: func(ctx context.Context, m *Manager) error {
			return clearGooseCodexAuth(m.HomeDir)
		},
		ReadConfigModel: func(homeDir string) (string, string) {
			raw, err := os.ReadFile(filepath.Join(gooseDir(homeDir), "config.yaml"))
			if err == nil {
				content := string(raw)
				prov := readTopLevelYAMLKey(content, "GOOSE_PROVIDER")
				model := readTopLevelYAMLKey(content, "GOOSE_MODEL")
				if prov == gooseProviderCodex && model != "" {
					return prov, model
				}
			}
			if !gooseDisabled(homeDir) {
				if _, _, err := loadCodexAuth(homeDir); err == nil {
					return gooseProviderCodex, resolveGooseModel(homeDir, "")
				}
			}
			return "", ""
		},
		WriteModel: func(homeDir, modelID string) error {
			if gooseDisabled(homeDir) {
				return nil
			}
			modelID = strings.TrimSpace(modelID)
			if modelID == "" {
				return nil
			}
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			_, err := syncGooseCodexAuth(ctx, homeDir, modelID, false)
			return err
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
