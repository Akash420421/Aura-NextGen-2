package acpagent

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestStatusAndAuthEndpoints(t *testing.T) {
	t.Setenv("PATH", "")
	t.Setenv("PREFIX", "")
	home := t.TempDir()
	// Qwen signed out by default
	qm := NewManager(QwenSpec(), home, home, "/nonexistent/qwen")
	req := httptest.NewRequest(http.MethodGet, "/api/qwen/status", nil)
	rec := httptest.NewRecorder()
	qm.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	var st map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &st); err != nil {
		t.Fatalf("bad json: %v", err)
	}
	if st["installed"] != false {
		t.Fatalf("expected installed=false, got %v", st["installed"])
	}
	if _, ok := st["provider_presets"].([]interface{}); !ok {
		t.Fatalf("expected provider_presets JSON array (not null), got %T (%v)", st["provider_presets"], st["provider_presets"])
	}

	// Qwen OAuth creds detected
	qdir := filepath.Join(home, ".qwen")
	_ = os.MkdirAll(qdir, 0700)
	_ = os.WriteFile(filepath.Join(qdir, "oauth_creds.json"), []byte(`{"access_token":"tok123"}`), 0600)
	auth := qm.authStatus()
	if !auth.SignedIn {
		t.Fatalf("expected qwen signed in with oauth_creds.json")
	}

	// Goose provider config save & read
	gm := NewManager(GooseSpec(), home, home, "/nonexistent/goose")
	body := `{"provider":"openrouter","model":"deepseek/deepseek-chat:free","api_key":"sk-test"}`
	lreq := httptest.NewRequest(http.MethodPost, "/api/goose/auth/login", strings.NewReader(body))
	lrec := httptest.NewRecorder()
	gm.ServeHTTP(lrec, lreq)
	var lst AuthState
	if err := json.Unmarshal(lrec.Body.Bytes(), &lst); err != nil {
		t.Fatalf("bad goose login json: %v", err)
	}
	if !lst.SignedIn || lst.Provider != "openrouter" {
		t.Fatalf("expected goose signed in openrouter, got %+v", lst)
	}
	// Secret must NOT appear in config.yaml
	yamlBytes, err := os.ReadFile(filepath.Join(home, ".config", "goose", "config.yaml"))
	if err != nil {
		t.Fatalf("expected config.yaml: %v", err)
	}
	if strings.Contains(string(yamlBytes), "sk-test") {
		t.Fatalf("api key leaked into config.yaml")
	}

	// Kilo provider config save & check
	km := NewManager(KiloSpec(), home, home, "/nonexistent/kilo")
	kbody := `{"provider":"openrouter","model":"qwen/qwen3-coder:free","api_key":"sk-kilo-test"}`
	kreq := httptest.NewRequest(http.MethodPost, "/api/kilo/auth/login", strings.NewReader(kbody))
	krec := httptest.NewRecorder()
	km.ServeHTTP(krec, kreq)
	var klst AuthState
	if err := json.Unmarshal(krec.Body.Bytes(), &klst); err != nil {
		t.Fatalf("bad kilo login json: %v", err)
	}
	if !klst.SignedIn {
		t.Fatalf("expected kilo signed in, got %+v", klst)
	}
	if !km.authStatus().SignedIn {
		t.Fatalf("expected kilo authStatus signed in after save")
	}

	// Kilo PreferFreeModels selects kilo/kilo-auto/free over a paid default model from session/new configOptions.
	kmFree := NewManager(KiloSpec(), t.TempDir(), t.TempDir(), "/nonexistent/kilo")
	kmFree.parseNewSessionConfig([]byte(`{
		"configOptions": [{
			"id": "model",
			"category": "model",
			"currentValue": "kilo/google/gemini-3-pro-image",
			"options": [
				{"value": "kilo/google/gemini-3-pro-image", "name": "Gemini 3 Pro Image"},
				{"value": "kilo/nvidia/nemotron-3.5-lightning:free", "name": "Nemotron Free"},
				{"value": "kilo/kilo-auto/free", "name": "Kilo Auto Free"}
			]
		}]
	}`))
	if got := kmFree.currentModel(); got != "kilo/kilo-auto/free" {
		t.Fatalf("expected auto-selected free model kilo/kilo-auto/free, got %q", got)
	}
	mods := kmFree.availableModels()
	if len(mods) != 3 || mods[0].ID != "kilo/kilo-auto/free" {
		t.Fatalf("expected kilo/kilo-auto/free sorted first in 3 live models, got %+v", mods)
	}
}
