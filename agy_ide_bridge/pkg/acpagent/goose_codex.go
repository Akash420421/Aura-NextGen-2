package acpagent

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"gemini-server/pkg/androiddns"
)

const (
	gooseProviderCodex = "chatgpt_codex"
	gooseDefaultModel  = "gpt-5.6-luna"
	codexOAuthClientID = "app_EMoamEEZ73f0CkXaXp7hrann"
	codexOAuthIssuer   = "https://auth.openai.com"
	gooseDisabledFile  = ".aura-disabled"
)

var (
	gooseCodexSyncMu sync.Mutex
	// Overridable in tests.
	gooseCodexIssuer = codexOAuthIssuer
	gooseCodexHTTP   = newGooseCodexHTTPClient()
)

func newGooseCodexHTTPClient() *http.Client {
	dialer := &net.Dialer{Timeout: 20 * time.Second, KeepAlive: 30 * time.Second}
	tr := &http.Transport{
		Proxy: http.ProxyFromEnvironment,
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			return androiddns.DialIPv4First(ctx, dialer, addr)
		},
		ForceAttemptHTTP2:     true,
		IdleConnTimeout:       60 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: time.Second,
	}
	return &http.Client{Timeout: 25 * time.Second, Transport: tr}
}

type gooseCodexTokensFile struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	IDToken      string `json:"id_token,omitempty"`
	ExpiresAt    string `json:"expires_at"`
	AccountID    string `json:"account_id,omitempty"`
}

type codexRefreshResponse struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	IDToken      string `json:"id_token"`
	ExpiresIn    int64  `json:"expires_in"`
}

func gooseDir(homeDir string) string {
	return filepath.Join(homeDir, ".config", "goose")
}

func gooseDisabled(homeDir string) bool {
	_, err := os.Stat(filepath.Join(gooseDir(homeDir), gooseDisabledFile))
	return err == nil
}

func decodeJWTClaims(token string) map[string]interface{} {
	parts := strings.Split(strings.TrimSpace(token), ".")
	if len(parts) < 2 {
		return nil
	}
	seg := strings.TrimRight(parts[1], "=")
	raw, err := base64.RawURLEncoding.DecodeString(seg)
	if err != nil {
		if raw2, err2 := base64.URLEncoding.DecodeString(parts[1]); err2 == nil {
			raw = raw2
		} else {
			return nil
		}
	}
	var claims map[string]interface{}
	if json.Unmarshal(raw, &claims) != nil {
		return nil
	}
	return claims
}

func jwtExpiry(token string) time.Time {
	claims := decodeJWTClaims(token)
	if claims == nil {
		return time.Time{}
	}
	if exp, ok := claims["exp"].(float64); ok && exp > 0 {
		return time.Unix(int64(exp), 0).UTC()
	}
	return time.Time{}
}

func codexAccountID(accessToken, idToken, fallback string) string {
	if strings.TrimSpace(fallback) != "" {
		return strings.TrimSpace(fallback)
	}
	for _, tok := range []string{idToken, accessToken} {
		claims := decodeJWTClaims(tok)
		if claims == nil {
			continue
		}
		if auth, ok := claims["https://api.openai.com/auth"].(map[string]interface{}); ok {
			if v, _ := auth["chatgpt_account_id"].(string); strings.TrimSpace(v) != "" {
				return strings.TrimSpace(v)
			}
		}
		if v, _ := claims["chatgpt_account_id"].(string); strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

func codexUserEmail(idToken string) string {
	claims := decodeJWTClaims(idToken)
	if claims == nil {
		return ""
	}
	if email, _ := claims["email"].(string); strings.TrimSpace(email) != "" {
		return strings.TrimSpace(email)
	}
	return ""
}

func loadCodexAuth(homeDir string) (map[string]interface{}, map[string]interface{}, error) {
	path := filepath.Join(homeDir, ".codex", "auth.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil, errors.New("Codex ChatGPT login not found — sign in to Codex once in Settings → Agents → Codex, then connect Goose")
		}
		return nil, nil, fmt.Errorf("read Codex auth: %w", err)
	}
	var root map[string]interface{}
	if err := json.Unmarshal(raw, &root); err != nil {
		return nil, nil, fmt.Errorf("parse Codex auth: %w", err)
	}
	tokens := root
	if nested, ok := root["tokens"].(map[string]interface{}); ok && len(nested) > 0 {
		tokens = nested
	}
	return root, tokens, nil
}

func refreshCodexOAuthToken(ctx context.Context, refreshToken string) (codexRefreshResponse, error) {
	var out codexRefreshResponse
	form := url.Values{}
	form.Set("grant_type", "refresh_token")
	form.Set("refresh_token", refreshToken)
	form.Set("client_id", codexOAuthClientID)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(gooseCodexIssuer, "/")+"/oauth/token", strings.NewReader(form.Encode()))
	if err != nil {
		return out, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/json")
	resp, err := gooseCodexHTTP.Do(req)
	if err != nil {
		return out, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 32<<10))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		msg := strings.TrimSpace(string(body))
		if len(msg) > 280 {
			msg = msg[:280]
		}
		return out, fmt.Errorf("Codex token refresh failed (HTTP %d): %s", resp.StatusCode, msg)
	}
	if err := json.Unmarshal(body, &out); err != nil {
		return out, fmt.Errorf("decode Codex token refresh response: %w", err)
	}
	if strings.TrimSpace(out.AccessToken) == "" {
		return out, errors.New("Codex token refresh returned no access token")
	}
	return out, nil
}

func writeFileAtomic(path string, data []byte, perm os.FileMode) error {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	tmp := fmt.Sprintf("%s.tmp-%d", path, time.Now().UnixNano())
	if err := os.WriteFile(tmp, data, perm); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func readTopLevelYAMLKey(content, key string) string {
	for _, ln := range strings.Split(content, "\n") {
		if ln == "" || strings.HasPrefix(ln, " ") || strings.HasPrefix(ln, "\t") {
			continue
		}
		trimmed := strings.TrimSpace(ln)
		if strings.HasPrefix(trimmed, "#") {
			continue
		}
		k, v, ok := strings.Cut(trimmed, ":")
		if !ok || strings.TrimSpace(k) != key {
			continue
		}
		v = strings.TrimSpace(v)
		if len(v) >= 2 {
			if (v[0] == '"' && v[len(v)-1] == '"') || (v[0] == '\'' && v[len(v)-1] == '\'') {
				v = v[1 : len(v)-1]
			}
		}
		return strings.TrimSpace(v)
	}
	return ""
}

func patchTopLevelYAML(existing string, updates map[string]string) string {
	lines := strings.Split(existing, "\n")
	seen := map[string]bool{}
	out := make([]string, 0, len(lines)+len(updates))
	for _, ln := range lines {
		if ln == "" {
			out = append(out, ln)
			continue
		}
		if strings.HasPrefix(ln, " ") || strings.HasPrefix(ln, "\t") {
			out = append(out, ln)
			continue
		}
		trimmed := strings.TrimSpace(ln)
		if strings.HasPrefix(trimmed, "#") {
			out = append(out, ln)
			continue
		}
		if key, _, ok := strings.Cut(trimmed, ":"); ok {
			key = strings.TrimSpace(key)
			if v, want := updates[key]; want {
				if !seen[key] {
					out = append(out, key+": \""+v+"\"")
					seen[key] = true
				}
				continue
			}
		}
		out = append(out, ln)
	}
	for len(out) > 0 && strings.TrimSpace(out[len(out)-1]) == "" {
		out = out[:len(out)-1]
	}
	keys := make([]string, 0, len(updates))
	for k := range updates {
		if !seen[k] {
			keys = append(keys, k)
		}
	}
	sort.Strings(keys)
	for _, k := range keys {
		out = append(out, k+": \""+updates[k]+"\"")
	}
	return strings.Join(out, "\n") + "\n"
}

func stripTopLevelYAMLKeys(existing string, keys ...string) string {
	drop := map[string]bool{}
	for _, k := range keys {
		drop[k] = true
	}
	var out []string
	for _, ln := range strings.Split(existing, "\n") {
		if ln != "" && !strings.HasPrefix(ln, " ") && !strings.HasPrefix(ln, "\t") {
			trimmed := strings.TrimSpace(ln)
			if !strings.HasPrefix(trimmed, "#") {
				if k, _, ok := strings.Cut(trimmed, ":"); ok && drop[strings.TrimSpace(k)] {
					continue
				}
			}
		}
		out = append(out, ln)
	}
	for len(out) > 0 && strings.TrimSpace(out[len(out)-1]) == "" {
		out = out[:len(out)-1]
	}
	if len(out) == 0 {
		return ""
	}
	return strings.Join(out, "\n") + "\n"
}

func resolveGooseModel(homeDir, preferred string) string {
	if m := strings.TrimSpace(preferred); m != "" {
		return m
	}
	path := filepath.Join(gooseDir(homeDir), "config.yaml")
	if raw, err := os.ReadFile(path); err == nil {
		content := string(raw)
		prov := readTopLevelYAMLKey(content, "GOOSE_PROVIDER")
		model := readTopLevelYAMLKey(content, "GOOSE_MODEL")
		if model != "" && model != "current" && prov == gooseProviderCodex {
			return model
		}
	}
	// Reuse the model selected in Codex config when present.
	if raw, err := os.ReadFile(filepath.Join(homeDir, ".codex", "config.toml")); err == nil {
		for _, ln := range strings.Split(string(raw), "\n") {
			t := strings.TrimSpace(ln)
			if strings.HasPrefix(t, "[") {
				break
			}
			if strings.HasPrefix(t, "model") {
				if k, v, ok := strings.Cut(t, "="); ok && strings.TrimSpace(k) == "model" {
					v = strings.Trim(strings.TrimSpace(v), `"'`)
					if v != "" {
						return v
					}
				}
			}
		}
	}
	return gooseDefaultModel
}

// codexCachedModels lists the ChatGPT Codex models cached by the Codex CLI.
func codexCachedModels(homeDir string) []ModelInfo {
	fallback := []ModelInfo{
		{ID: gooseDefaultModel, DisplayName: "GPT-5.6-Luna", Description: "ChatGPT Codex (reuses Codex login)", Free: true},
		{ID: "gpt-6-luna", DisplayName: "GPT-6-Luna", Description: "ChatGPT Codex (reuses Codex login)", Free: true},
	}
	raw, err := os.ReadFile(filepath.Join(homeDir, ".codex", "models_cache.json"))
	if err != nil {
		return fallback
	}
	var cache struct {
		Models []struct {
			Slug        string `json:"slug"`
			DisplayName string `json:"display_name"`
			Visibility  string `json:"visibility"`
		} `json:"models"`
	}
	if json.Unmarshal(raw, &cache) != nil {
		return fallback
	}
	var out []ModelInfo
	seen := map[string]bool{}
	for _, m := range cache.Models {
		id := strings.TrimSpace(m.Slug)
		if id == "" || seen[id] {
			continue
		}
		if v := strings.ToLower(strings.TrimSpace(m.Visibility)); v == "hide" || v == "hidden" {
			continue
		}
		seen[id] = true
		name := strings.TrimSpace(m.DisplayName)
		if name == "" {
			name = id
		}
		out = append(out, ModelInfo{ID: id, DisplayName: name, Description: "ChatGPT Codex (reuses Codex login)", Free: true})
	}
	if len(out) == 0 {
		return fallback
	}
	// Keep the default model first.
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].ID == gooseDefaultModel {
			return true
		}
		if out[j].ID == gooseDefaultModel {
			return false
		}
		return false
	})
	return out
}

// syncGooseCodexAuth reuses the existing Codex ChatGPT OAuth tokens for Goose's
// free `chatgpt_codex` provider. It refreshes the token when it is about to expire
// and writes the rotated tokens back to ~/.codex/auth.json as well.
func syncGooseCodexAuth(ctx context.Context, homeDir, model string, forceRefresh bool) (AuthState, error) {
	if strings.TrimSpace(homeDir) == "" {
		return AuthState{Success: false, Status: "error", Error: "home directory is not configured"}, errors.New("home directory is not configured")
	}
	gooseCodexSyncMu.Lock()
	defer gooseCodexSyncMu.Unlock()

	model = resolveGooseModel(homeDir, model)
	root, tokens, err := loadCodexAuth(homeDir)
	if err != nil {
		return AuthState{Success: false, SignedIn: false, Status: "idle", NeedsSetup: true, Detail: err.Error(), Error: err.Error()}, err
	}
	authMode, _ := root["auth_mode"].(string)
	if authMode != "" && !strings.EqualFold(authMode, "chatgpt") {
		err := fmt.Errorf("Codex is signed in with %q, not ChatGPT; sign in with ChatGPT in Settings → Agents → Codex", authMode)
		return AuthState{Success: false, SignedIn: false, Status: "idle", NeedsSetup: true, Detail: err.Error(), Error: err.Error()}, err
	}
	str := func(key string) string {
		v, _ := tokens[key].(string)
		return strings.TrimSpace(v)
	}
	accessToken := str("access_token")
	refreshToken := str("refresh_token")
	idToken := str("id_token")
	accountID := str("account_id")
	if accessToken == "" && refreshToken == "" {
		err := errors.New("Codex ChatGPT login not found — sign in to Codex once in Settings → Agents → Codex, then connect Goose")
		return AuthState{Success: false, SignedIn: false, Status: "idle", NeedsSetup: true, Detail: err.Error(), Error: err.Error()}, err
	}

	expiresAt := jwtExpiry(accessToken)
	needRefresh := accessToken == "" || (expiresAt.IsZero() && refreshToken != "") || (!expiresAt.IsZero() && time.Until(expiresAt) < 5*time.Minute)
	if forceRefresh && refreshToken != "" {
		needRefresh = true
	}
	if needRefresh {
		if refreshToken == "" {
			err := errors.New("Codex access token expired and no refresh token is available — sign in to Codex again")
			return AuthState{Success: false, SignedIn: false, Status: "error", Error: err.Error(), Detail: err.Error()}, err
		}
		refreshed, rerr := refreshCodexOAuthToken(ctx, refreshToken)
		if rerr != nil {
			return AuthState{Success: false, SignedIn: false, Status: "error", Error: rerr.Error(), Detail: rerr.Error()}, rerr
		}
		accessToken = strings.TrimSpace(refreshed.AccessToken)
		if strings.TrimSpace(refreshed.RefreshToken) != "" {
			refreshToken = strings.TrimSpace(refreshed.RefreshToken)
		}
		if strings.TrimSpace(refreshed.IDToken) != "" {
			idToken = strings.TrimSpace(refreshed.IDToken)
		}
		expiresAt = jwtExpiry(accessToken)
		if expiresAt.IsZero() && refreshed.ExpiresIn > 0 {
			expiresAt = time.Now().UTC().Add(time.Duration(refreshed.ExpiresIn) * time.Second)
		}
		if refreshedAcct := codexAccountID(accessToken, idToken, ""); refreshedAcct != "" {
			accountID = refreshedAcct
		}

		// Persist rotated tokens back to Codex so both CLIs stay signed in.
		tokens["access_token"] = accessToken
		tokens["refresh_token"] = refreshToken
		if idToken != "" {
			tokens["id_token"] = idToken
		}
		if accountID != "" {
			tokens["account_id"] = accountID
		}
		root["last_refresh"] = time.Now().UTC().Format(time.RFC3339Nano)
		codexJSON, jerr := json.MarshalIndent(root, "", "  ")
		if jerr == nil {
			_ = writeFileAtomic(filepath.Join(homeDir, ".codex", "auth.json"), append(codexJSON, '\n'), 0600)
		}
	}
	if accountID == "" {
		accountID = codexAccountID(accessToken, idToken, "")
	}
	if expiresAt.IsZero() {
		expiresAt = time.Now().UTC().Add(time.Hour)
	}

	tokFile := gooseCodexTokensFile{
		AccessToken:  accessToken,
		RefreshToken: refreshToken,
		IDToken:      idToken,
		ExpiresAt:    expiresAt.UTC().Format("2006-01-02T15:04:05Z"),
		AccountID:    accountID,
	}
	tokJSON, _ := json.MarshalIndent(tokFile, "", "  ")
	if err := writeFileAtomic(filepath.Join(gooseDir(homeDir), "chatgpt_codex", "tokens.json"), append(tokJSON, '\n'), 0600); err != nil {
		return AuthState{Success: false, SignedIn: false, Status: "error", Error: err.Error()}, err
	}

	// Preserve any existing Goose config (MCP/extensions), updating only provider fields.
	cfgPath := filepath.Join(gooseDir(homeDir), "config.yaml")
	existing := ""
	if raw, err := os.ReadFile(cfgPath); err == nil {
		existing = string(raw)
	}
	updates := map[string]string{
		"GOOSE_PROVIDER":  gooseProviderCodex,
		"GOOSE_MODEL":     model,
		"active_provider": gooseProviderCodex,
	}
	if readTopLevelYAMLKey(existing, "GOOSE_MODE") == "" && !strings.Contains(existing, "GOOSE_MODE:") {
		updates["GOOSE_MODE"] = "approve"
	}
	cfg := patchTopLevelYAML(existing, updates)
	if err := writeFileAtomic(cfgPath, []byte(cfg), 0600); err != nil {
		return AuthState{Success: false, SignedIn: false, Status: "error", Error: err.Error()}, err
	}
	_ = os.Remove(filepath.Join(gooseDir(homeDir), gooseDisabledFile))

	detail := "Reusing Codex ChatGPT login (" + model + ")"
	user := codexUserEmail(idToken)
	if user == "" {
		user = accountID
	}
	return AuthState{
		Success:  true,
		SignedIn: true,
		Status:   "ready",
		Method:   "codex-oauth",
		Provider: gooseProviderCodex,
		Model:    model,
		User:     user,
		Detail:   detail,
	}, nil
}

func gooseCodexReadOnlyStatus(homeDir string) AuthState {
	if gooseDisabled(homeDir) {
		return AuthState{
			SignedIn:   false,
			Status:     "idle",
			Method:     "codex-oauth",
			Detail:     "Goose is signed out. Save ChatGPT / Codex Login below to reconnect for free.",
			NeedsSetup: true,
		}
	}
	model := resolveGooseModel(homeDir, "")
	_, tokens, err := loadCodexAuth(homeDir)
	if err == nil {
		at, _ := tokens["access_token"].(string)
		rt, _ := tokens["refresh_token"].(string)
		if strings.TrimSpace(at) != "" || strings.TrimSpace(rt) != "" {
			idToken, _ := tokens["id_token"].(string)
			user := codexUserEmail(idToken)
			if user == "" {
				user, _ = tokens["account_id"].(string)
			}
			return AuthState{
				SignedIn: true,
				Status:   "ready",
				Method:   "codex-oauth",
				Provider: gooseProviderCodex,
				Model:    model,
				User:     user,
				Detail:   "Reusing Codex ChatGPT login (" + model + ")",
			}
		}
	}
	// If Codex auth is gone but Goose already has synced tokens, treat as connected.
	rawTok, tokErr := os.ReadFile(filepath.Join(gooseDir(homeDir), "chatgpt_codex", "tokens.json"))
	if tokErr == nil {
		var tf gooseCodexTokensFile
		if json.Unmarshal(rawTok, &tf) == nil && (tf.AccessToken != "" || tf.RefreshToken != "") {
			return AuthState{
				SignedIn: true,
				Status:   "ready",
				Method:   "codex-oauth",
				Provider: gooseProviderCodex,
				Model:    model,
				User:     tf.AccountID,
				Detail:   "Reusing synced Codex ChatGPT login (" + model + ")",
			}
		}
	}
	detail := "Sign in to Codex (ChatGPT) once in Settings → Agents → Codex. Goose will reuse that free login automatically."
	if err != nil && !strings.Contains(err.Error(), "not found") {
		detail = err.Error()
	}
	return AuthState{
		SignedIn:   false,
		Status:     "idle",
		Method:     "codex-oauth",
		Detail:     detail,
		NeedsSetup: true,
	}
}

func clearGooseCodexAuth(homeDir string) error {
	if err := os.MkdirAll(gooseDir(homeDir), 0700); err != nil {
		return err
	}
	_ = os.Remove(filepath.Join(gooseDir(homeDir), "chatgpt_codex", "tokens.json"))
	marker := filepath.Join(gooseDir(homeDir), gooseDisabledFile)
	if err := os.WriteFile(marker, []byte(time.Now().UTC().Format(time.RFC3339)+"\n"), 0600); err != nil {
		return err
	}
	cfgPath := filepath.Join(gooseDir(homeDir), "config.yaml")
	if raw, err := os.ReadFile(cfgPath); err == nil {
		cfg := stripTopLevelYAMLKeys(string(raw), "GOOSE_PROVIDER", "GOOSE_MODEL", "active_provider")
		if strings.TrimSpace(cfg) != "" {
			_ = writeFileAtomic(cfgPath, []byte(cfg), 0600)
		} else {
			_ = os.Remove(cfgPath)
		}
	}
	// Keep backward-compatible aura-provider.json empty-safe.
	_ = os.Remove(filepath.Join(gooseDir(homeDir), "aura-provider.json"))
	return nil
}
