package handlers

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"gemini-server/pkg/config"
)

func TestAgyTokenEmailFallbacksAndSaveClearSwitch(t *testing.T) {
	home := t.TempDir()
	geminiDir := filepath.Join(home, ".gemini")
	if err := os.MkdirAll(geminiDir, 0700); err != nil {
		t.Fatal(err)
	}
	h := &Handler{Cfg: &config.Config{HomeDir: home}}

	// 1. CLI 1.2.16 style token missing id_token_email but containing JWT id_token
	payload := base64.RawURLEncoding.EncodeToString([]byte(`{"email":"jwtuser@gmail.com"}`))
	jwtToken := map[string]interface{}{
		"token": map[string]interface{}{
			"refresh_token": "rt-jwt-1",
			"id_token":      "hdr." + payload + ".sig",
		},
	}
	raw, _ := json.Marshal(jwtToken)
	if err := os.WriteFile(filepath.Join(geminiDir, agyTokenFileName), raw, 0600); err != nil {
		t.Fatal(err)
	}
	if got := agyTokenEmail(jwtToken); got != "jwtuser@gmail.com" {
		t.Fatalf("expected jwt email, got %q", got)
	}

	// 2. CLI 1.2.16 token without id_token_email or id_token -> save with req.Email fallback
	noEmailToken := map[string]interface{}{
		"auth_method": "oauth",
		"token": map[string]interface{}{
			"refresh_token": "rt-first-account",
			"access_token":  "at-1",
		},
	}
	raw2, _ := json.Marshal(noEmailToken)
	if err := os.WriteFile(filepath.Join(geminiDir, agyTokenFileName), raw2, 0600); err != nil {
		t.Fatal(err)
	}

	// GET with ?email fallback reports current email accurately
	req := httptest.NewRequest(http.MethodGet, "/api/agy/accounts?email=akash@example.com", nil)
	rr := httptest.NewRecorder()
	h.AgyAccountsHandler(rr, req)
	if rr.Code != http.StatusOK {
		t.Fatalf("GET expected 200, got %d: %s", rr.Code, rr.Body.String())
	}
	var stateResp map[string]interface{}
	if err := json.Unmarshal(rr.Body.Bytes(), &stateResp); err != nil {
		t.Fatal(err)
	}
	cur := stateResp["current"].(map[string]interface{})
	if cur["email"] != "akash@example.com" {
		t.Fatalf("expected fallback current email akash@example.com, got %v", cur["email"])
	}

	// POST /clear with saveCurrent + email fallback saves account 1 instead of failing
	body, _ := json.Marshal(agyAccountsReq{SaveCurrent: true, Email: "akash@example.com"})
	req = httptest.NewRequest(http.MethodPost, "/api/agy/accounts/clear", bytes.NewReader(body))
	rr = httptest.NewRecorder()
	h.AgyAccountsHandler(rr, req)
	if rr.Code != http.StatusOK {
		t.Fatalf("POST /clear expected 200, got %d: %s", rr.Code, rr.Body.String())
	}
	if _, err := os.Stat(h.agyLiveTokenPath()); !os.IsNotExist(err) {
		t.Fatalf("expected live token file removed after clear, err=%v", err)
	}

	// Sign in second account (also missing id_token_email) and switch back with CurrentEmail fallback
	secondToken := map[string]interface{}{
		"token": map[string]interface{}{
			"refresh_token": "rt-second-account",
		},
	}
	raw3, _ := json.Marshal(secondToken)
	if err := os.WriteFile(filepath.Join(geminiDir, agyTokenFileName), raw3, 0600); err != nil {
		t.Fatal(err)
	}
	switchBody, _ := json.Marshal(agyAccountsReq{
		Email:        "akash@example.com",
		CurrentEmail: "second@example.com",
		SaveCurrent:  true,
	})
	req = httptest.NewRequest(http.MethodPost, "/api/agy/accounts/switch", bytes.NewReader(switchBody))
	rr = httptest.NewRecorder()
	h.AgyAccountsHandler(rr, req)
	if rr.Code != http.StatusOK {
		t.Fatalf("POST /switch expected 200, got %d: %s", rr.Code, rr.Body.String())
	}
	if err := json.Unmarshal(rr.Body.Bytes(), &stateResp); err != nil {
		t.Fatal(err)
	}
	accounts := stateResp["accounts"].([]interface{})
	if len(accounts) != 2 {
		t.Fatalf("expected 2 saved accounts, got %d", len(accounts))
	}
}

func TestAgyHubRestartHandlerGuards(t *testing.T) {
	h := &Handler{Cfg: &config.Config{HomeDir: t.TempDir()}}

	// GET must be rejected cleanly with 405
	reqGet := httptest.NewRequest(http.MethodGet, "/api/agy/hub/restart", nil)
	rrGet := httptest.NewRecorder()
	h.AgyHubRestartHandler(rrGet, reqGet)
	if rrGet.Code != http.StatusMethodNotAllowed {
		t.Fatalf("GET /api/agy/hub/restart expected 405, got %d", rrGet.Code)
	}

	// POST without HubManager returns 503 JSON cleanly without panic
	reqPost := httptest.NewRequest(http.MethodPost, "/api/agy/hub/restart", nil)
	rrPost := httptest.NewRecorder()
	h.AgyHubRestartHandler(rrPost, reqPost)
	if rrPost.Code != http.StatusServiceUnavailable {
		t.Fatalf("POST /api/agy/hub/restart without HubManager expected 503, got %d", rrPost.Code)
	}
}
