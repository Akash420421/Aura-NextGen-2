package codex

import (
	"context"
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

func TestCommandEnsuresBothNoProxyCasesAndLowercaseProxy(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, home, "")

	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:8899")
	t.Setenv("HTTP_PROXY", "")
	t.Setenv("ALL_PROXY", "")
	t.Setenv("https_proxy", "")
	t.Setenv("http_proxy", "")
	t.Setenv("NO_PROXY", "internal.example")
	t.Setenv("no_proxy", "")

	cmd := m.command(context.Background(), "/system/bin/true")
	joined := strings.Join(cmd.Env, "\n")
	for _, want := range []string{
		"HTTPS_PROXY=http://127.0.0.1:8899",
		"HTTP_PROXY=http://127.0.0.1:8899",
		"https_proxy=http://127.0.0.1:8899",
		"http_proxy=http://127.0.0.1:8899",
		"NO_PROXY=internal.example,127.0.0.1,localhost,::1",
		"no_proxy=127.0.0.1,localhost,::1",
	} {
		if !strings.Contains(joined, want) {
			t.Fatalf("expected %q in env, got:\n%s", want, joined)
		}
	}
}
