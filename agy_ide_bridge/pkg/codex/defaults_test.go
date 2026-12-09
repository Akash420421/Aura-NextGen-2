package codex

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestEnsureCodexDefaultsEnablesWebSearchAndNetworkAccess(t *testing.T) {
	home := t.TempDir()
	codexDir := filepath.Join(home, ".codex")
	if err := os.MkdirAll(codexDir, 0755); err != nil {
		t.Fatal(err)
	}
	cfgPath := filepath.Join(codexDir, "config.toml")

	initial := "model = \"gpt-5\"\nweb_search = \"disabled\"\n\n[sandbox_workspace_write]\nnetwork_access = false\nwritable_roots = [\"/tmp\"]\n"
	if err := os.WriteFile(cfgPath, []byte(initial), 0644); err != nil {
		t.Fatal(err)
	}

	ensureCodexDefaults("", home)

	gotBytes, err := os.ReadFile(cfgPath)
	if err != nil {
		t.Fatal(err)
	}
	got := string(gotBytes)
	if !strings.Contains(got, "web_search = \"live\"") {
		t.Fatalf("expected web_search = \"live\", got:\n%s", got)
	}
	if !strings.Contains(got, "network_access = true") {
		t.Fatalf("expected network_access = true, got:\n%s", got)
	}
	if !strings.Contains(got, "writable_roots = [\"/tmp\"]") {
		t.Fatalf("expected unrelated config lines preserved, got:\n%s", got)
	}
}

func TestEnsureCodexDefaultsCreatesFreshConfigWhenMissing(t *testing.T) {
	home := t.TempDir()
	ensureCodexDefaults("", home)

	cfgPath := filepath.Join(home, ".codex", "config.toml")
	gotBytes, err := os.ReadFile(cfgPath)
	if err != nil {
		t.Fatal(err)
	}
	got := string(gotBytes)
	if !strings.Contains(got, "web_search = \"live\"") {
		t.Fatalf("expected web_search = \"live\", got:\n%s", got)
	}
	if !strings.Contains(got, "[sandbox_workspace_write]") || !strings.Contains(got, "network_access = true") {
		t.Fatalf("expected [sandbox_workspace_write] network_access = true, got:\n%s", got)
	}
}
