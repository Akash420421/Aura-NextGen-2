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

	// Kilo status reports provider_presets as JSON array (not null) and mcp_count=0 when empty.
	km := NewManager(KiloSpec(), home, home, "/nonexistent/kilo")
	req := httptest.NewRequest(http.MethodGet, "/api/kilo/status", nil)
	rec := httptest.NewRecorder()
	km.ServeHTTP(rec, req)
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
	if st["mcp_count"] != float64(0) {
		t.Fatalf("expected mcp_count=0, got %v", st["mcp_count"])
	}

	// Local Aura MCP sync skips external/non-loopback servers & writes Freebuff strict schema (no serverUrl).
	mcpHome := t.TempDir()
	_ = os.MkdirAll(filepath.Join(mcpHome, ".gemini", "config"), 0700)
	_ = os.WriteFile(filepath.Join(mcpHome, ".gemini", "config", "mcp_config.json"), []byte(`{
		"mcpServers": {
			"local_tools": {"serverUrl": "http://127.0.0.1:8769/mcp", "headers": {"X-Device-Id": "dev1", "X-Empty": ""}},
			"cloud_ext": {"serverUrl": "https://example.com/mcp", "headers": {"Authorization": ""}},
			"localhost_ext": {"url": "http://localhost:8869/mcp?extension=demo"}
		}
	}`), 0600)
	srvs := LoadLocalAuraMCPServers(mcpHome)
	if len(srvs) != 2 || srvs[0].Name != "local_tools" || srvs[1].Name != "localhost_ext" {
		t.Fatalf("unexpected local MCP servers: %+v", srvs)
	}
	if _, hasEmpty := srvs[0].Headers["X-Empty"]; hasEmpty {
		t.Fatalf("expected blank header to be stripped: %+v", srvs[0].Headers)
	}
	acpSrvs := ToACPMCPServers(srvs)
	if len(acpSrvs) != 2 || acpSrvs[0]["type"] != "http" || acpSrvs[0]["name"] != "local_tools" {
		t.Fatalf("unexpected ACP MCP entries: %+v", acpSrvs)
	}
	count, err := SyncFreebuffMCPConfig(mcpHome)
	if err != nil || count != 2 {
		t.Fatalf("SyncFreebuffMCPConfig failed: count=%d err=%v", count, err)
	}
	fbRaw, err := os.ReadFile(filepath.Join(mcpHome, ".agents", "mcp.json"))
	if err != nil {
		t.Fatalf("read ~/.agents/mcp.json: %v", err)
	}
	if strings.Contains(string(fbRaw), "serverUrl") {
		t.Fatalf("Freebuff mcp.json must not contain serverUrl: %s", string(fbRaw))
	}
	var fbCfg struct {
		MCPServers map[string]map[string]interface{} `json:"mcpServers"`
	}
	if err := json.Unmarshal(fbRaw, &fbCfg); err != nil {
		t.Fatalf("invalid Freebuff mcp.json: %v", err)
	}
	for name, entry := range fbCfg.MCPServers {
		for k := range entry {
			if k != "type" && k != "url" && k != "headers" {
				t.Fatalf("unexpected key %q in Freebuff MCP entry %s: %+v", k, name, entry)
			}
		}
	}

	// Kilo provider config save & check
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
