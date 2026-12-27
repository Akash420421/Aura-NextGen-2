package opencode

import (
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// fakeOpenCode writes a tiny `opencode` stand-in that answers /api/info with 200 and records the XDG env it was
// started with, so the test can prove the fresh identity's folders actually reach the child process.
func fakeOpenCode(t *testing.T, home string) string {
	t.Helper()
	path := filepath.Join(home, "fake-opencode")
	script := `#!/bin/sh
echo "$XDG_DATA_HOME|$XDG_CONFIG_HOME|$XDG_STATE_HOME" > "$HOME/observed_env.txt"
PORT=""
while [ $# -gt 0 ]; do
  case "$1" in --port) shift; PORT="$1" ;; esac
  shift
done
exec python3 -c '
import sys, http.server
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.send_header("Content-Type","application/json"); self.end_headers(); self.wfile.write(b"{}")
    def log_message(self, *a): pass
http.server.HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
' "$PORT"
`
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func readObservedEnv(t *testing.T, home string) string {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(home, "observed_env.txt"))
	if err != nil {
		t.Fatalf("fake opencode did not record its env: %v", err)
	}
	return strings.TrimSpace(string(data))
}

func TestResetLimitCreatesFreshIdentityAndKeepsOld(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("XDG_DATA_HOME", "")
	t.Setenv("XDG_CONFIG_HOME", "")
	cfgDir := filepath.Join(home, ".config", "opencode")
	dataDir := filepath.Join(home, ".local", "share", "opencode")
	for _, d := range []string{cfgDir, dataDir} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	_ = os.WriteFile(filepath.Join(cfgDir, "opencode.json"), []byte(`{"model":"keep-me"}`), 0o600)
	_ = os.WriteFile(filepath.Join(cfgDir, "auth.json"), []byte(`{"secret":"old-login"}`), 0o600)
	_ = os.WriteFile(filepath.Join(dataDir, "opencode.db"), []byte("original-db"), 0o600)

	m := NewManager(home, home, fakeOpenCode(t, home))
	t.Cleanup(m.Stop)

	res := doJSON(t, m, http.MethodPost, "/api/opencode/reset-limit", `{"label":"fresh test"}`)
	if res["success"] != true {
		t.Fatalf("reset failed: %v", res)
	}
	id, _ := res["identity"].(string)
	if !strings.HasPrefix(id, "fresh-test-") {
		t.Fatalf("identity = %q, want fresh-test-…", id)
	}
	if res["previous"] != "default" {
		t.Fatalf("previous = %v, want default", res["previous"])
	}
	if res["launched"] != true {
		t.Fatalf("launched = %v, want true", res["launched"])
	}
	if res["message"] != "Limit reset - new identity: "+id {
		t.Fatalf("message = %v", res["message"])
	}

	dir := filepath.Join(home, ".opencode-identities", id)
	wantEnv := fmt.Sprintf("%s/data|%s/config|%s/state", dir, dir, dir)
	if got := readObservedEnv(t, home); got != wantEnv {
		t.Fatalf("child env = %q, want %q", got, wantEnv)
	}

	// the new identity has the user's config copied, but NOT the old login (fresh identity)
	if data, err := os.ReadFile(filepath.Join(dir, "config", "opencode.json")); err != nil || string(data) != `{"model":"keep-me"}` {
		t.Fatalf("config not copied: %v %q", err, data)
	}
	if _, err := os.Stat(filepath.Join(dir, "config", "auth.json")); !os.IsNotExist(err) {
		t.Fatalf("auth.json must not be copied to a fresh identity (err=%v)", err)
	}

	// the old identity is untouched, and a snapshot of its small config files exists
	if data, err := os.ReadFile(filepath.Join(dataDir, "opencode.db")); err != nil || string(data) != "original-db" {
		t.Fatalf("original data was changed: %v %q", err, data)
	}
	if _, err := os.Stat(filepath.Join(cfgDir, "auth.json")); err != nil {
		t.Fatalf("original auth.json was lost: %v", err)
	}
	snaps, _ := filepath.Glob(filepath.Join(home, ".opencode-identities", "default-snapshot-*", "config", "auth.json"))
	if len(snaps) != 1 {
		t.Fatalf("default snapshot config missing: %v", snaps)
	}

	// history lists both, current is the new one
	list := doJSON(t, m, http.MethodGet, "/api/opencode/identities", "")
	if list["success"] != true || list["current"] != id {
		t.Fatalf("identities = %v", list)
	}
	arr, _ := list["identities"].([]interface{})
	if len(arr) != 2 {
		t.Fatalf("history = %v, want 2 entries", list["identities"])
	}

	// switching back to default drops the XDG overrides (the original folders again)
	sw := doJSON(t, m, http.MethodPost, "/api/opencode/identities/switch", `{"id":"default"}`)
	if sw["success"] != true {
		t.Fatalf("switch to default failed: %v", sw)
	}
	if got := readObservedEnv(t, home); got != "||" {
		t.Fatalf("default child env = %q, want no XDG overrides", got)
	}

	// and back to the fresh identity: its folders again, no new identity created
	sw = doJSON(t, m, http.MethodPost, "/api/opencode/identities/switch", `{"id":"`+id+`"}`)
	if sw["success"] != true {
		t.Fatalf("switch back failed: %v", sw)
	}
	if got := readObservedEnv(t, home); got != wantEnv {
		t.Fatalf("switch-back child env = %q, want %q", got, wantEnv)
	}

	// a second reset makes a second fresh identity; the first stays in history
	res2 := doJSON(t, m, http.MethodPost, "/api/opencode/reset-limit", `{}`)
	if res2["success"] != true {
		t.Fatalf("second reset failed: %v", res2)
	}
	id2, _ := res2["identity"].(string)
	if id2 == id || !strings.HasPrefix(id2, "id-") {
		t.Fatalf("second identity = %q", id2)
	}
	if res2["previous"] != id {
		t.Fatalf("second previous = %v, want %s", res2["previous"], id)
	}
	list = doJSON(t, m, http.MethodGet, "/api/opencode/identities", "")
	arr, _ = list["identities"].([]interface{})
	if len(arr) != 3 {
		t.Fatalf("history after second reset = %v, want 3 entries", list["identities"])
	}

	// an unknown id is rejected, and the current identity is unchanged
	sw = doJSON(t, m, http.MethodPost, "/api/opencode/identities/switch", `{"id":"nope"}`)
	if sw["success"] != false {
		t.Fatalf("unknown identity accepted: %v", sw)
	}
	if cur := doJSON(t, m, http.MethodGet, "/api/opencode/identities", "")["current"]; cur != id2 {
		t.Fatalf("current changed after failed switch: %v, want %s", cur, id2)
	}
	// status reports the identity too
	st := doJSON(t, m, http.MethodGet, "/api/opencode/status", "")
	if st["identity"] != id2 {
		t.Fatalf("status identity = %v, want %s", st["identity"], id2)
	}
}

func TestResetLimitWhenOpenCodeMissingStillKeepsIdentity(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("XDG_DATA_HOME", "")
	t.Setenv("XDG_CONFIG_HOME", "")
	t.Setenv("PATH", "/nonexistent") // no opencode found anywhere

	m := NewManager(home, home, filepath.Join(home, "no-such-opencode"))
	res := doJSON(t, m, http.MethodPost, "/api/opencode/reset-limit", `{"label":"no-bin"}`)
	if res["success"] != false {
		t.Fatalf("reset without opencode reported success: %v", res)
	}
	if res["launched"] != false {
		t.Fatalf("launched = %v, want false", res["launched"])
	}
	id, _ := res["identity"].(string)
	if id == "" {
		t.Fatalf("identity was not reported: %v", res)
	}
	// the identity folder and the current pointer were still created, so it is not lost
	if fi, err := os.Stat(filepath.Join(home, ".opencode-identities", id, "data")); err != nil || !fi.IsDir() {
		t.Fatalf("identity folder missing: %v", err)
	}
	list := doJSON(t, m, http.MethodGet, "/api/opencode/identities", "")
	if list["current"] != id {
		t.Fatalf("current = %v, want %s", list["current"], id)
	}
}
