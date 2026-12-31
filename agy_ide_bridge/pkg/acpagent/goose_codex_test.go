package acpagent

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func fakeJWT(t *testing.T, claims map[string]interface{}) string {
	t.Helper()
	header, _ := json.Marshal(map[string]string{"alg": "none", "typ": "JWT"})
	body, err := json.Marshal(claims)
	if err != nil {
		t.Fatal(err)
	}
	return base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(body) + ".sig"
}

func writeCodexAuth(t *testing.T, home string, accessExp int64, refresh, idToken string) {
	t.Helper()
	access := accessExp
	if access == 0 {
		access = time.Now().Add(time.Hour).Unix()
	}
	root := map[string]interface{}{
		"auth_mode": "chatgpt",
		"tokens": map[string]interface{}{
			"access_token":  fakeJWT(t, map[string]interface{}{"exp": access}),
			"refresh_token": refresh,
			"id_token":      idToken,
			"account_id":    "acct-123",
		},
	}
	raw, err := json.Marshal(root)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(home, ".codex"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(home, ".codex", "auth.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
}

func TestGooseSyncReusesCodexAuthAndPreservesConfig(t *testing.T) {
	home := t.TempDir()
	idToken := fakeJWT(t, map[string]interface{}{"email": "akash@example.com"})
	writeCodexAuth(t, home, 0, "refresh-1", idToken)
	gooseDir := filepath.Join(home, ".config", "goose")
	if err := os.MkdirAll(gooseDir, 0700); err != nil {
		t.Fatal(err)
	}
	existing := "GOOSE_PROVIDER: \"opencode_zen\"\nGOOSE_MODEL: \"deepseek\"\nGOOSE_MODE: \"approve\"\nextensions:\n  mcp:\n    local:\n      enabled: true\n"
	if err := os.WriteFile(filepath.Join(gooseDir, "config.yaml"), []byte(existing), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(gooseDir, gooseDisabledFile), []byte("off\n"), 0600); err != nil {
		t.Fatal(err)
	}

	st, err := syncGooseCodexAuth(context.Background(), home, "gpt-6-luna", false)
	if err != nil {
		t.Fatalf("sync failed: %v", err)
	}
	if !st.Success || !st.SignedIn || st.Provider != gooseProviderCodex || st.Model != "gpt-6-luna" || st.User != "akash@example.com" {
		t.Fatalf("unexpected auth state: %+v", st)
	}
	// Tokens are copied for Goose.
	tokRaw, err := os.ReadFile(filepath.Join(gooseDir, "chatgpt_codex", "tokens.json"))
	if err != nil {
		t.Fatalf("read goose tokens: %v", err)
	}
	var tok gooseCodexTokensFile
	if err := json.Unmarshal(tokRaw, &tok); err != nil {
		t.Fatal(err)
	}
	if tok.AccessToken == "" || tok.RefreshToken != "refresh-1" || tok.AccountID != "acct-123" || tok.ExpiresAt == "" {
		t.Fatalf("unexpected synced tokens: %+v", tok)
	}
	// Config keeps existing MCP/extensions and switches provider/model.
	cfgRaw, _ := os.ReadFile(filepath.Join(gooseDir, "config.yaml"))
	cfg := string(cfgRaw)
	for _, want := range []string{
		`GOOSE_PROVIDER: "chatgpt_codex"`,
		`GOOSE_MODEL: "gpt-6-luna"`,
		`GOOSE_MODE: "approve"`,
		`active_provider: "chatgpt_codex"`,
		"local:",
		"      enabled: true",
	} {
		if !strings.Contains(cfg, want) {
			t.Fatalf("config missing %q:\n%s", want, cfg)
		}
	}
	if _, err := os.Stat(filepath.Join(gooseDir, gooseDisabledFile)); !os.IsNotExist(err) {
		t.Fatalf("disabled marker should be removed after sync, err=%v", err)
	}
	if got := gooseCodexReadOnlyStatus(home); !got.SignedIn || got.Model != "gpt-6-luna" || got.Provider != gooseProviderCodex {
		t.Fatalf("read-only status after sync: %+v", got)
	}
}

func TestGooseRefreshWritesRotatedTokensToCodexAndGoose(t *testing.T) {
	home := t.TempDir()
	expired := time.Now().Add(-time.Hour).Unix()
	writeCodexAuth(t, home, expired, "refresh-old", "")
	newAccess := fakeJWT(t, map[string]interface{}{
		"exp":   time.Now().Add(2 * time.Hour).Unix(),
		"email": "new@example.com",
		"https://api.openai.com/auth": map[string]interface{}{
			"chatgpt_account_id": "acct-new",
		},
	})
	newID := fakeJWT(t, map[string]interface{}{"email": "new@example.com"})

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/oauth/token" || r.Method != http.MethodPost {
			t.Errorf("unexpected refresh request %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
			return
		}
		if err := r.ParseForm(); err != nil {
			t.Errorf("parse form: %v", err)
		}
		if r.Form.Get("grant_type") != "refresh_token" || r.Form.Get("refresh_token") != "refresh-old" || r.Form.Get("client_id") != codexOAuthClientID {
			t.Errorf("bad refresh form: %v", r.Form)
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]interface{}{
			"access_token":  newAccess,
			"refresh_token": "refresh-new",
			"id_token":      newID,
			"expires_in":    7200,
		})
	}))
	defer srv.Close()
	oldIssuer, oldHTTP := gooseCodexIssuer, gooseCodexHTTP
	gooseCodexIssuer, gooseCodexHTTP = srv.URL, srv.Client()
	defer func() { gooseCodexIssuer, gooseCodexHTTP = oldIssuer, oldHTTP }()

	st, err := syncGooseCodexAuth(context.Background(), home, "", true)
	if err != nil {
		t.Fatalf("refresh sync failed: %v", err)
	}
	if !st.SignedIn || st.Model != gooseDefaultModel || st.User != "new@example.com" {
		t.Fatalf("unexpected auth state: %+v", st)
	}

	// Codex auth got rotated tokens and preserved its shape.
	var codex map[string]interface{}
	raw, _ := os.ReadFile(filepath.Join(home, ".codex", "auth.json"))
	if err := json.Unmarshal(raw, &codex); err != nil {
		t.Fatal(err)
	}
	if codex["auth_mode"] != "chatgpt" || codex["last_refresh"] == nil {
		t.Fatalf("codex auth not updated: %+v", codex)
	}
	toks, _ := codex["tokens"].(map[string]interface{})
	if toks["access_token"] != newAccess || toks["refresh_token"] != "refresh-new" || toks["id_token"] != newID || toks["account_id"] != "acct-new" {
		t.Fatalf("codex tokens not rotated: %+v", toks)
	}

	// Goose tokens file got the same rotated token.
	var gt gooseCodexTokensFile
	raw, _ = os.ReadFile(filepath.Join(home, ".config", "goose", "chatgpt_codex", "tokens.json"))
	if err := json.Unmarshal(raw, &gt); err != nil {
		t.Fatal(err)
	}
	if gt.AccessToken != newAccess || gt.RefreshToken != "refresh-new" || gt.IDToken != newID || gt.AccountID != "acct-new" {
		t.Fatalf("goose tokens not rotated: %+v", gt)
	}
}

func TestGooseLogoutWritesMarkerAndKeepsCodexAuth(t *testing.T) {
	home := t.TempDir()
	writeCodexAuth(t, home, 0, "refresh-1", "")
	if _, err := syncGooseCodexAuth(context.Background(), home, "gpt-6-luna", false); err != nil {
		t.Fatal(err)
	}
	if err := clearGooseCodexAuth(home); err != nil {
		t.Fatal(err)
	}
	if !gooseDisabled(home) {
		t.Fatal("expected disabled marker after logout")
	}
	if _, err := os.Stat(filepath.Join(home, ".config", "goose", "chatgpt_codex", "tokens.json")); !os.IsNotExist(err) {
		t.Fatalf("goose tokens should be removed on logout, err=%v", err)
	}
	// Codex login survives Goose logout.
	if _, _, err := loadCodexAuth(home); err != nil {
		t.Fatalf("Codex auth must not be deleted by Goose logout: %v", err)
	}
	st := gooseCodexReadOnlyStatus(home)
	if st.SignedIn || !st.NeedsSetup {
		t.Fatalf("status after logout should be signed out: %+v", st)
	}
	// Logout strips provider keys but keeps unrelated config.
	cfgRaw, _ := os.ReadFile(filepath.Join(home, ".config", "goose", "config.yaml"))
	cfg := string(cfgRaw)
	if strings.Contains(cfg, "GOOSE_PROVIDER") || strings.Contains(cfg, "active_provider") {
		t.Fatalf("logout should strip provider keys:\n%s", cfg)
	}
	if !strings.Contains(cfg, `GOOSE_MODE: "approve"`) {
		t.Fatalf("logout should preserve unrelated config:\n%s", cfg)
	}
}

func TestGooseStartLoginViaManager(t *testing.T) {
	t.Setenv("PATH", "")
	t.Setenv("PREFIX", "")
	home := t.TempDir()
	writeCodexAuth(t, home, 0, "refresh-1", "")
	if _, err := syncGooseCodexAuth(context.Background(), home, "", false); err != nil {
		t.Fatal(err)
	}
	_ = clearGooseCodexAuth(home)
	m := NewManager(GooseSpec(), home, home, "/nonexistent/goose")
	req := httptest.NewRequest(http.MethodPost, "/api/goose/auth/login", strings.NewReader(`{"provider":"chatgpt_codex","model":"gpt-6-luna"}`))
	rec := httptest.NewRecorder()
	m.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("login HTTP %d: %s", rec.Code, rec.Body.String())
	}
	var st AuthState
	if err := json.Unmarshal(rec.Body.Bytes(), &st); err != nil {
		t.Fatal(err)
	}
	if !st.SignedIn || st.Status != "ready" || st.Provider != gooseProviderCodex || st.Model != "gpt-6-luna" {
		t.Fatalf("unexpected login response: %+v", st)
	}
	if gooseDisabled(home) {
		t.Fatal("login should clear disabled marker")
	}
}

func TestPatchAndStripTopLevelYAML(t *testing.T) {
	existing := "# comment\nGOOSE_PROVIDER: \"opencode_zen\"\nproviders:\n  GOOSE_MODEL: keep-me\nGOOSE_MODEL: \"old\"\n"
	patched := patchTopLevelYAML(existing, map[string]string{"GOOSE_PROVIDER": "chatgpt_codex", "GOOSE_MODEL": "gpt-6-luna"})
	if !strings.Contains(patched, `GOOSE_PROVIDER: "chatgpt_codex"`) || !strings.Contains(patched, `GOOSE_MODEL: "gpt-6-luna"`) {
		t.Fatalf("patch failed:\n%s", patched)
	}
	if !strings.Contains(patched, "  GOOSE_MODEL: keep-me") {
		t.Fatalf("nested key must be untouched:\n%s", patched)
	}
	stripped := stripTopLevelYAMLKeys(patched, "GOOSE_PROVIDER", "GOOSE_MODEL")
	if strings.Contains(stripped, "\nGOOSE_MODEL:") || strings.Contains(stripped, "\nGOOSE_PROVIDER:") {
		t.Fatalf("strip failed:\n%s", stripped)
	}
	if !strings.Contains(stripped, "  GOOSE_MODEL: keep-me") {
		t.Fatalf("strip touched nested key:\n%s", stripped)
	}
}

func TestCodexCachedModels(t *testing.T) {
	home := t.TempDir()
	if got := codexCachedModels(home); len(got) < 2 || got[0].ID != gooseDefaultModel {
		t.Fatalf("fallback models unexpected: %+v", got)
	}
	_ = os.MkdirAll(filepath.Join(home, ".codex"), 0700)
	_ = os.WriteFile(filepath.Join(home, ".codex", "models_cache.json"), []byte(`{"models":[{"slug":"gpt-6-luna","display_name":"GPT-6 Luna"},{"slug":"hidden","display_name":"Hidden","visibility":"hide"},{"slug":"gpt-5.6-luna","display_name":"GPT-5.6 Luna"}]}`), 0600)
	got := codexCachedModels(home)
	if len(got) != 2 || got[0].ID != gooseDefaultModel || got[0].DisplayName != "GPT-5.6 Luna" || got[1].ID != "gpt-6-luna" {
		t.Fatalf("cached models unexpected: %+v", got)
	}
}
