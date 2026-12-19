package zcode

import (
	"bytes"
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
}
