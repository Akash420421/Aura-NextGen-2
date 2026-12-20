package zcode

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCredentialSecretAndCommandEnv(t *testing.T) {
	home := t.TempDir()
	work := t.TempDir()

	// Set conflicting/bionic env vars temporarily to ensure command() strips them properly
	t.Setenv("LD_PRELOAD", "/data/data/com.termux/files/usr/lib/libtermux-exec.so")
	t.Setenv("LD_LIBRARY_PATH", "/data/data/com.termux/files/usr/lib")
	t.Setenv("ZCODE_CREDENTIAL_SECRET_FILE", "/tmp/should_be_stripped")

	m := NewManager(home, work, "")
	secret, err := m.ensureCredentialSecret()
	if err != nil {
		t.Fatalf("ensureCredentialSecret error: %v", err)
	}
	if len(secret) != 64 {
		t.Fatalf("expected 64-char hex secret, got %d (%q)", len(secret), secret)
	}

	secretFile := filepath.Join(home, ".zcode", ".credential_secret")
	fi, err := os.Stat(secretFile)
	if err != nil {
		t.Fatalf("missing secret file: %v", err)
	}
	if fi.Mode().Perm()&0077 != 0 {
		t.Fatalf("expected strict 0600 permissions, got %o", fi.Mode().Perm())
	}

	cmd := m.command(t.Context(), "/usr/bin/node", "--version")
	envMap := map[string]string{}
	for _, kv := range cmd.Env {
		k, v, ok := strings.Cut(kv, "=")
		if ok {
			envMap[k] = v
		}
	}
	if _, exists := envMap["LD_PRELOAD"]; exists {
		t.Fatalf("expected LD_PRELOAD to be stripped")
	}
	if _, exists := envMap["ZCODE_CREDENTIAL_SECRET_FILE"]; exists {
		t.Fatalf("expected ZCODE_CREDENTIAL_SECRET_FILE to be stripped")
	}
	if envMap["LD_LIBRARY_PATH"] != "/data/data/com.termux/files/usr/lib" {
		t.Fatalf("expected LD_LIBRARY_PATH preserved, got %q", envMap["LD_LIBRARY_PATH"])
	}
	if envMap["ZCODE_DATA_BASE_DIR"] != home {
		t.Fatalf("expected ZCODE_DATA_BASE_DIR=%q, got %q", home, envMap["ZCODE_DATA_BASE_DIR"])
	}
	if envMap["ZCODE_CREDENTIAL_SECRET"] != secret {
		t.Fatalf("expected ZCODE_CREDENTIAL_SECRET injected")
	}
	if envMap["ZCODE_APP_VERSION"] != defaultZCodeAppVersion {
		t.Fatalf("expected ZCODE_APP_VERSION=%q, got %q", defaultZCodeAppVersion, envMap["ZCODE_APP_VERSION"])
	}

	t.Setenv("ZCODE_APP_VERSION", "4.9.9")
	cmdOverride := m.command(t.Context(), "/usr/bin/node", "--version")
	overrideMap := map[string]string{}
	for _, kv := range cmdOverride.Env {
		k, v, ok := strings.Cut(kv, "=")
		if ok {
			overrideMap[k] = v
		}
	}
	if overrideMap["ZCODE_APP_VERSION"] != "4.9.9" {
		t.Fatalf("expected explicit ZCODE_APP_VERSION preserved, got %q", overrideMap["ZCODE_APP_VERSION"])
	}
}

func TestProviderConfigStrictSchemaAndMasking(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, t.TempDir(), "")

	body := `{
		"provider_id": "zai-personal",
		"template_id": "zai-api",
		"name": "Z.ai Coding Plan",
		"base_url": "https://api.z.ai/api/anthropic/",
		"api_type": "anthropic-messages",
		"access_type": "zhipu-coding-plan-api-key",
		"api_key": "zai-secret-key-987654",
		"models": ["GLM-5.4", "GLM-5.3"],
		"set_default": true
	}`
	req := httptest.NewRequest(http.MethodPost, "/api/zcode/providers", bytes.NewBufferString(body))
	rec := httptest.NewRecorder()
	m.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("POST /providers code=%d body=%s", rec.Code, rec.Body.String())
	}

	raw, err := os.ReadFile(m.providerConfigPath())
	if err != nil {
		t.Fatalf("expected provider_config.json written: %v", err)
	}
	var parsed ProviderConfigFile
	if err := json.Unmarshal(raw, &parsed); err != nil {
		t.Fatalf("invalid JSON written: %v", err)
	}
	if parsed.SchemaVersion != 1 {
		t.Fatalf("expected schemaVersion=1, got %d", parsed.SchemaVersion)
	}
	if parsed.Config.DefaultSelection == nil || parsed.Config.DefaultSelection.ProviderID != "zai-personal" || parsed.Config.DefaultSelection.ModelID != "GLM-5.4" {
		t.Fatalf("unexpected defaultModelSelection: %+v", parsed.Config.DefaultSelection)
	}
	if len(parsed.Config.ProviderConfigRules.ProviderRules) != 1 || parsed.Config.ProviderConfigRules.ProviderRules[0].Config.API.BaseURL != "https://api.z.ai/api/anthropic" {
		t.Fatalf("unexpected provider rules: %+v", parsed.Config.ProviderConfigRules.ProviderRules)
	}

	// Verify GET never leaks raw API key
	getReq := httptest.NewRequest(http.MethodGet, "/api/zcode/providers", nil)
	getRec := httptest.NewRecorder()
	m.ServeHTTP(getRec, getReq)
	if strings.Contains(getRec.Body.String(), "zai-secret-key-987654") {
		t.Fatalf("GET /providers leaked raw API key: %s", getRec.Body.String())
	}
	if !strings.Contains(getRec.Body.String(), "zai-…7654") {
		t.Fatalf("expected masked api_key_hint in GET /providers, got: %s", getRec.Body.String())
	}
}

func TestExtractAuthorizeURLAndReverseDefaults(t *testing.T) {
	u := extractAuthorizeURL("Open this URL to sign in: https://chat.z.ai/oauth/authorize?flow=123.")
	if u != "https://chat.z.ai/oauth/authorize?flow=123" {
		t.Fatalf("unexpected extracted URL: %q", u)
	}
	if _, ok := defaultInternalReverseReply("session/requestRuntimePreferences"); !ok {
		t.Fatalf("expected runtime preferences reverse request to have default reply")
	}
	if _, ok := defaultInternalReverseReply("interaction/requestPermission"); ok {
		t.Fatalf("interaction/requestPermission must go to client, not internal default")
	}
	if _, ok := defaultInternalReverseReply("interaction/requestProviderRuntimeHeaders"); ok {
		t.Fatalf("interaction/requestProviderRuntimeHeaders must be handled asynchronously, not generic default")
	}
}

func encryptTestV2Env(t *testing.T, plain, secret string) string {
	t.Helper()
	key := zcodeSecretKey(secret)
	block, err := aes.NewCipher(key)
	if err != nil {
		t.Fatal(err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		t.Fatal(err)
	}
	iv := make([]byte, 12)
	if _, err := rand.Read(iv); err != nil {
		t.Fatal(err)
	}
	sealed := aead.Seal(nil, iv, []byte(plain), nil)
	ct := sealed[:len(sealed)-16]
	tag := sealed[len(sealed)-16:]
	return zcodeEnvEncPrefix + zcodeKeyFingerprint(key) + ":" +
		base64.RawURLEncoding.EncodeToString(iv) + "." +
		base64.RawURLEncoding.EncodeToString(tag) + "." +
		base64.RawURLEncoding.EncodeToString(ct)
}

func TestParseLoginStdoutPrettyPrintedJSON(t *testing.T) {
	pretty := "{\n  \"status\": \"ready\",\n  \"provider\": \"zai\",\n  \"model\": \"GLM-5.4\",\n  \"user\": {\n    \"user_id\": \"u1\",\n    \"name\": \"Akash\"\n  }\n}\n"
	got := parseLoginStdout(pretty)
	if got.Status != "ready" || got.Provider != "zai" || got.Model != "GLM-5.4" || got.User == nil || got.User.Name != "Akash" {
		t.Fatalf("unexpected parsed pretty login output: %+v", got)
	}

	noisy := "warning: debug\n" + pretty + "\n"
	got2 := parseLoginStdout(noisy)
	if got2.Status != "ready" || got2.Provider != "zai" {
		t.Fatalf("expected noisy prefix + pretty JSON to parse, got %+v", got2)
	}

	errOut := "{\n  \"error\": \"OAuth cancelled\"\n}\n"
	got3 := parseLoginStdout(errOut)
	if got3.Error != "OAuth cancelled" {
		t.Fatalf("expected error field parsed, got %+v", got3)
	}
}

func TestReadAuthStateIgnoresSessionRevisionOnly(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, t.TempDir(), "")
	secret, err := m.ensureCredentialSecret()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(m.stateRoot(), 0700); err != nil {
		t.Fatal(err)
	}
	// Only session_revision present (e.g. after sign-out): must NOT report signed_in.
	revOnly, _ := json.Marshal(map[string]string{
		"oauth:session_revision": encryptTestV2Env(t, "rev-1", secret),
	})
	if err := os.WriteFile(m.credentialsPath(), revOnly, 0600); err != nil {
		t.Fatal(err)
	}
	if st := m.readAuthState(); st.SignedIn {
		t.Fatalf("expected signed_in=false when only oauth:session_revision exists, got %+v", st)
	}
	// Real OAuth token without Aura metadata: signed_in=true, verified=false.
	withTok, _ := json.Marshal(map[string]string{
		"oauth:zai:access_token": encryptTestV2Env(t, "tok-abc", secret),
		"oauth:active_provider":  encryptTestV2Env(t, "zai", secret),
	})
	if err := os.WriteFile(m.credentialsPath(), withTok, 0600); err != nil {
		t.Fatal(err)
	}
	st := m.readAuthState()
	if !st.SignedIn || st.Verified || st.Provider != "zai" {
		t.Fatalf("expected unverified zai state, got %+v", st)
	}
	// With Aura login metadata: signed_in=true, verified=true.
	m.writeAuthMeta(AuthState{SignedIn: true, Verified: true, Provider: "zai", Model: "GLM-5.4"})
	st2 := m.readAuthState()
	if !st2.SignedIn || !st2.Verified || st2.Model != "GLM-5.4" {
		t.Fatalf("expected verified zai state, got %+v", st2)
	}
}

func TestDecryptAndBuildAccountProviderPayload(t *testing.T) {
	secret := strings.Repeat("a", 64)
	enc := encryptTestV2Env(t, "hello-token", secret)
	dec, err := decryptCredentialValue(enc, secret)
	if err != nil || dec != "hello-token" {
		t.Fatalf("decrypt round-trip failed: %q err=%v", dec, err)
	}
	if _, err := decryptCredentialValue(enc, strings.Repeat("b", 64)); err == nil {
		t.Fatalf("expected wrong secret to fail decryption")
	}
	rules := []builtinAccountProviderRule{
		{ProviderID: "account:zai-individual-coding-plan", AccountType: "zai", Mode: "individual-coding-plan", ModelIDs: []string{"GLM-5.4"}},
		{ProviderID: "account:bigmodel-individual-coding-plan", AccountType: "bigmodel", Mode: "individual-coding-plan", ModelIDs: []string{"GLM-5.4"}},
	}
	creds := map[string]string{
		accountIdentityKey("account:zai-individual-coding-plan"): encryptTestV2Env(t, "user-123", secret),
		accountAuthSourceKey("account:zai-individual-coding-plan"): encryptTestV2Env(t, "oauth", secret),
		oauthAccessTokenKey("zai"): encryptTestV2Env(t, "oauth-tok", secret),
	}
	payload, entitled := buildAccountProviderConfigPayload("zcode-builtin:53:deadbeef", rules, creds, secret)
	if entitled != 1 {
		t.Fatalf("expected 1 entitled provider, got %d", entitled)
	}
	states := payload["states"].(map[string]interface{})
	zaiState := states["account:zai-individual-coding-plan"].(map[string]interface{})
	if zaiState["entitled"] != true || zaiState["current"] != true || zaiState["availability"] != "available" {
		t.Fatalf("unexpected zai state: %+v", zaiState)
	}
	bmState := states["account:bigmodel-individual-coding-plan"].(map[string]interface{})
	if bmState["entitled"] != false || bmState["availability"] != "unavailable" {
		t.Fatalf("unexpected bigmodel state: %+v", bmState)
	}
}

func TestStartPlanPriorityAndClearLocalOAuthCredentials(t *testing.T) {
	secret := strings.Repeat("c", 64)
	rules := []builtinAccountProviderRule{
		{ProviderID: "account:zai-individual-coding-plan", AccountType: "zai", Mode: "individual-coding-plan", ModelIDs: []string{"GLM-5.4"}},
		{ProviderID: "account:zai-start-plan", AccountType: "zai", Mode: "start-plan", ModelIDs: []string{"GLM-5.4", "GLM-5.3-Flash"}},
		{ProviderID: "account:bigmodel-start-plan", AccountType: "bigmodel", Mode: "start-plan", ModelIDs: []string{"GLM-5.4"}},
	}
	creds := map[string]string{
		accountIdentityKey("account:zai-individual-coding-plan"):   encryptTestV2Env(t, "user-123", secret),
		accountAuthSourceKey("account:zai-individual-coding-plan"): encryptTestV2Env(t, "oauth", secret),
		oauthAccessTokenKey("zai"):                                 encryptTestV2Env(t, "oauth-tok", secret),
		"oauth:active_provider":                                    encryptTestV2Env(t, "zai", secret),
		"zcodejwttoken":                                            encryptTestV2Env(t, "jwt-tok-123", secret),
	}
	payload, entitled := buildAccountProviderConfigPayload("zcode-builtin:54:cafebabe", rules, creds, secret)
	if entitled != 2 {
		t.Fatalf("expected 2 entitled providers (start-plan + coding-plan), got %d", entitled)
	}
	states := payload["states"].(map[string]interface{})
	startState := states["account:zai-start-plan"].(map[string]interface{})
	codingState := states["account:zai-individual-coding-plan"].(map[string]interface{})
	bmStartState := states["account:bigmodel-start-plan"].(map[string]interface{})
	if startState["entitled"] != true || startState["current"] != true || startState["availability"] != "available" {
		t.Fatalf("expected zai-start-plan to be entitled and current first priority, got: %+v", startState)
	}
	if codingState["current"] == true {
		t.Fatalf("expected paid coding plan NOT to be current when start-plan is entitled, got: %+v", codingState)
	}
	if bmStartState["entitled"] != false {
		t.Fatalf("expected bigmodel-start-plan NOT entitled when active family is zai, got: %+v", bmStartState)
	}

	// When Start Plan balance/status is inactive (e.g. code 1005 exhausted), paid Coding Plan becomes current instead.
	noStartPayload, noStartEntitled := buildAccountProviderConfigPayloadWithStartPlan("zcode-builtin:54:cafebabe", rules, creds, secret, false)
	if noStartEntitled != 1 {
		t.Fatalf("expected 1 entitled provider when start plan inactive, got %d", noStartEntitled)
	}
	noStartStates := noStartPayload["states"].(map[string]interface{})
	if noStartStates["account:zai-start-plan"].(map[string]interface{})["entitled"] != false {
		t.Fatalf("expected zai-start-plan NOT entitled when startPlanActive=false")
	}
	if noStartStates["account:zai-individual-coding-plan"].(map[string]interface{})["current"] != true {
		t.Fatalf("expected coding plan to become current when startPlanActive=false")
	}

	home := t.TempDir()
	m := NewManager(home, t.TempDir(), "")
	if err := os.MkdirAll(m.stateRoot(), 0700); err != nil {
		t.Fatal(err)
	}
	rawCreds := map[string]string{
		"oauth:zai:access_token":                 "tok",
		"oauth:active_provider":                  "zai",
		"zcodejwttoken":                          "jwt",
		"account-provider:zai-start-plan:status": "ok",
		"api_key:custom":                         "keep-me",
	}
	data, _ := json.Marshal(rawCreds)
	if err := os.WriteFile(m.credentialsPath(), data, 0600); err != nil {
		t.Fatal(err)
	}
	m.clearLocalOAuthCredentials()
	afterRaw, err := os.ReadFile(m.credentialsPath())
	if err != nil {
		t.Fatalf("expected credentials file preserved with non-oauth key, err=%v", err)
	}
	var after map[string]string
	if err := json.Unmarshal(afterRaw, &after); err != nil {
		t.Fatal(err)
	}
	if len(after) != 1 || after["api_key:custom"] != "keep-me" {
		t.Fatalf("expected only non-oauth key left after clearLocalOAuthCredentials, got: %+v", after)
	}
}

func TestCheckStartPlanStatusUsesBillingBalance(t *testing.T) {
	var gotPath, gotQuery, gotAuth, gotMid, gotVer, gotUA string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotQuery = r.URL.RawQuery
		gotAuth = r.Header.Get("Authorization")
		gotMid = r.Header.Get("X-Device-Mid")
		gotVer = r.Header.Get("X-ZCode-App-Version")
		gotUA = r.Header.Get("User-Agent")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":0,"data":{"plans":[{"name":"Expired Plan","status":"expired"},{"name":"ZCode Start Plan","status":"active"}]}}`))
	}))
	defer srv.Close()

	home := t.TempDir()
	m := NewManager(home, t.TempDir(), "")
	secret, err := m.ensureCredentialSecret()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(m.stateRoot(), 0700); err != nil {
		t.Fatal(err)
	}
	creds, _ := json.Marshal(map[string]string{
		"zcodejwttoken": encryptTestV2Env(t, "test-jwt-123", secret),
	})
	if err := os.WriteFile(m.credentialsPath(), creds, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(m.stateRoot(), "telemetry-state.json"), []byte(`{"deviceMid":"mid-test-1"}`), 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("ZCODE_ENDPOINT_ORIGIN", srv.URL)
	t.Setenv("ZCODE_APP_VERSION", "")

	active, label := m.checkStartPlanStatus()
	if !active || label != "ZCode Start Plan" {
		t.Fatalf("expected active ZCode Start Plan, got active=%v label=%q", active, label)
	}
	if gotPath != "/api/v1/zcode-plan/billing/balance" || gotQuery != "app_version="+defaultZCodeAppVersion {
		t.Fatalf("unexpected endpoint: path=%q query=%q", gotPath, gotQuery)
	}
	if gotAuth != "Bearer test-jwt-123" || gotMid != "mid-test-1" || gotVer != defaultZCodeAppVersion || gotUA != "ZCode/"+defaultZCodeAppVersion {
		t.Fatalf("unexpected headers: auth=%q mid=%q ver=%q ua=%q", gotAuth, gotMid, gotVer, gotUA)
	}
}

func TestConfigPermissionsMcpAndPreservesUnknownFields(t *testing.T) {
	home := t.TempDir()
	work := t.TempDir()
	m := NewManager(home, work, "")

	if err := os.MkdirAll(filepath.Dir(m.cliConfigPath()), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(m.cliConfigPath(), []byte(`{"customKey":{"nested":42}}`), 0600); err != nil {
		t.Fatal(err)
	}

	// Update permissions
	permBody := `{"mode":"guarded","allowed_tools":["Read","Grep"],"disallowed_tools":["Bash"],"auto_approve_high_risk":false,"allow_medium_risk_in_auto":true}`
	req := httptest.NewRequest(http.MethodPost, "/api/zcode/permissions", bytes.NewBufferString(permBody))
	rec := httptest.NewRecorder()
	m.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"mode":"guarded"`) {
		t.Fatalf("POST /permissions failed: code=%d body=%s", rec.Code, rec.Body.String())
	}

	// Invalid mode rejected
	badReq := httptest.NewRequest(http.MethodPost, "/api/zcode/permissions", bytes.NewBufferString(`{"mode":"bogus"}`))
	badRec := httptest.NewRecorder()
	m.ServeHTTP(badRec, badReq)
	if badRec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for invalid permission mode, got %d", badRec.Code)
	}

	// Add stdio + http MCP servers
	stdioBody := `{"name":"local-fs","type":"stdio","enabled":true,"command":"npx","args":["-y","@modelcontextprotocol/server-filesystem","/tmp"],"env":{"FOO":"bar"},"isolation":"session"}`
	req2 := httptest.NewRequest(http.MethodPost, "/api/zcode/mcp", bytes.NewBufferString(stdioBody))
	rec2 := httptest.NewRecorder()
	m.ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusOK || !strings.Contains(rec2.Body.String(), `"local-fs"`) {
		t.Fatalf("POST /mcp stdio failed: code=%d body=%s", rec2.Code, rec2.Body.String())
	}

	httpBody := `{"name":"remote-api","type":"http","enabled":true,"url":"https://example.com/mcp","headers":{"Authorization":"Bearer x"}}`
	req3 := httptest.NewRequest(http.MethodPost, "/api/zcode/mcp", bytes.NewBufferString(httpBody))
	rec3 := httptest.NewRecorder()
	m.ServeHTTP(rec3, req3)
	if rec3.Code != http.StatusOK || !strings.Contains(rec3.Body.String(), `"remote-api"`) {
		t.Fatalf("POST /mcp http failed: code=%d body=%s", rec3.Code, rec3.Body.String())
	}

	// Toggle MCP off
	togReq := httptest.NewRequest(http.MethodPost, "/api/zcode/mcp/local-fs/toggle", bytes.NewBufferString(`{"enabled":false}`))
	togRec := httptest.NewRecorder()
	m.ServeHTTP(togRec, togReq)
	if togRec.Code != http.StatusOK || !strings.Contains(togRec.Body.String(), `"enabled":false`) {
		t.Fatalf("POST /mcp/local-fs/toggle failed: code=%d body=%s", togRec.Code, togRec.Body.String())
	}

	// Delete remote MCP
	delReq := httptest.NewRequest(http.MethodDelete, "/api/zcode/mcp/remote-api", nil)
	delRec := httptest.NewRecorder()
	m.ServeHTTP(delRec, delReq)
	if delRec.Code != http.StatusOK || strings.Contains(delRec.Body.String(), `"remote-api"`) {
		t.Fatalf("DELETE /mcp/remote-api failed: code=%d body=%s", delRec.Code, delRec.Body.String())
	}

	// Verify unknown fields preserved on disk
	raw, err := os.ReadFile(m.cliConfigPath())
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), `"customKey"`) || !strings.Contains(string(raw), `"nested": 42`) {
		t.Fatalf("expected unknown fields preserved in config.json, got: %s", string(raw))
	}
}

func TestWorkspaceWebAndMultiProvider(t *testing.T) {
	home := t.TempDir()
	defaultWork := t.TempDir()
	customWork := filepath.Join(t.TempDir(), "my-repo")
	m := NewManager(home, defaultWork, "")

	// Reject relative workspace path
	relReq := httptest.NewRequest(http.MethodPost, "/api/zcode/workspace", bytes.NewBufferString(`{"workspace_dir":"relative/path"}`))
	relRec := httptest.NewRecorder()
	m.ServeHTTP(relRec, relReq)
	if relRec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for relative workspace path, got %d", relRec.Code)
	}

	// Create and persist custom workspace
	wsReq := httptest.NewRequest(http.MethodPost, "/api/zcode/workspace", bytes.NewBufferString(`{"workspace_dir":"`+customWork+`","create":true}`))
	wsRec := httptest.NewRecorder()
	m.ServeHTTP(wsRec, wsReq)
	if wsRec.Code != http.StatusOK || m.effectiveWorkspaceDir() != customWork {
		t.Fatalf("POST /workspace failed: code=%d body=%s eff=%q", wsRec.Code, wsRec.Body.String(), m.effectiveWorkspaceDir())
	}

	// Web endpoint reports portal URL and local Web IDE availability
	webReq := httptest.NewRequest(http.MethodGet, "/api/zcode/web", nil)
	webRec := httptest.NewRecorder()
	m.ServeHTTP(webRec, webReq)
	if webRec.Code != http.StatusOK || !strings.Contains(webRec.Body.String(), `"success":true`) || !strings.Contains(webRec.Body.String(), `"local_url":"http://127.0.0.1:3030/"`) {
		t.Fatalf("GET /web unexpected: code=%d body=%s", webRec.Code, webRec.Body.String())
	}

	// Two custom providers with same name must not collide when provider_id is blank
	p1 := `{"name":"My Proxy","base_url":"https://a.example.com/v1","api_type":"openai-chat-completions","api_key":"sk-one-123456","models":["m1"]}`
	p2 := `{"name":"My Proxy","base_url":"https://b.example.com/v1","api_type":"openai-chat-completions","api_key":"sk-two-654321","models":["m2"]}`
	for _, body := range []string{p1, p2} {
		rec := httptest.NewRecorder()
		m.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/zcode/providers", bytes.NewBufferString(body)))
		if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"success":true`) {
			t.Fatalf("POST /providers failed: code=%d body=%s", rec.Code, rec.Body.String())
		}
	}
	getRec := httptest.NewRecorder()
	m.ServeHTTP(getRec, httptest.NewRequest(http.MethodGet, "/api/zcode/providers", nil))
	if !strings.Contains(getRec.Body.String(), `"my-proxy"`) || !strings.Contains(getRec.Body.String(), `"my-proxy-2"`) {
		t.Fatalf("expected unique provider ids my-proxy & my-proxy-2, got: %s", getRec.Body.String())
	}

	// Toggle provider off
	togRec := httptest.NewRecorder()
	m.ServeHTTP(togRec, httptest.NewRequest(http.MethodPost, "/api/zcode/providers/my-proxy-2/toggle", bytes.NewBufferString(`{"enabled":false}`)))
	if togRec.Code != http.StatusOK || !strings.Contains(togRec.Body.String(), `"enabled":false`) {
		t.Fatalf("POST /providers/my-proxy-2/toggle failed: code=%d body=%s", togRec.Code, togRec.Body.String())
	}

	// Edit existing provider with blank api_key preserves original key
	editBody := `{"provider_id":"my-proxy","name":"My Proxy Edited","base_url":"https://a2.example.com/v1","api_type":"openai-chat-completions","models":["m1","m3"]}`
	editRec := httptest.NewRecorder()
	m.ServeHTTP(editRec, httptest.NewRequest(http.MethodPost, "/api/zcode/providers", bytes.NewBufferString(editBody)))
	if editRec.Code != http.StatusOK || !strings.Contains(editRec.Body.String(), `"success":true`) {
		t.Fatalf("edit provider failed: code=%d body=%s", editRec.Code, editRec.Body.String())
	}
	cfg := m.loadProviderConfig()
	if cfg.Config.ProviderConfigRules.ProviderRules[0].Config.Access.APIKey != "sk-one-123456" {
		t.Fatalf("expected blank api_key on edit to preserve existing key")
	}
}

func TestRemoveRuntimeKeepOrDeleteSettings(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, t.TempDir(), "")
	curDir := filepath.Join(m.shareDir(), "current")
	wrapper := filepath.Join(home, ".local", "bin", "zcode")
	if err := os.MkdirAll(curDir, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(wrapper), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(curDir, "zcode.cjs"), []byte("// stub"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(wrapper, []byte("#!/bin/sh"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(m.cliConfigPath()), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(m.cliConfigPath(), []byte(`{}`), 0600); err != nil {
		t.Fatal(err)
	}

	j := &installJob{Kind: "remove", Running: true}
	if err := m.removeRuntime(j, false); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(curDir); !os.IsNotExist(err) {
		t.Fatalf("expected runtime dir removed")
	}
	if _, err := os.Stat(wrapper); !os.IsNotExist(err) {
		t.Fatalf("expected wrapper removed")
	}
	if _, err := os.Stat(m.cliConfigPath()); err != nil {
		t.Fatalf("expected config.json kept when deleteSettings=false")
	}
	if err := m.removeRuntime(j, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(m.cliConfigPath()); !os.IsNotExist(err) {
		t.Fatalf("expected config.json removed when deleteSettings=true")
	}
}
