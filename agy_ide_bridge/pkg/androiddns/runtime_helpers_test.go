package androiddns

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestGlibcAliasNamesLengthsMatchTermux(t *testing.T) {
	for _, filesDir := range []string{
		"/data/user/0/com.aura.ai/files",
		"/data/data/com.aura.ai/files",
		"/data/user/0/ai.antigem/files",
	} {
		base, usrName, homeName, ok := GlibcAliasNames(filesDir)
		if !ok {
			t.Fatalf("expected alias names for %s", filesDir)
		}
		if got := len(base + "/" + usrName); got != len(termuxUsrPrefix) {
			t.Fatalf("usr alias length = %d (%s/%s), want %d", got, base, usrName, len(termuxUsrPrefix))
		}
		if got := len(base + "/" + homeName); got != len(termuxHomePrefix) {
			t.Fatalf("home alias length = %d (%s/%s), want %d", got, base, homeName, len(termuxHomePrefix))
		}
	}
	if _, _, _, ok := GlibcAliasNames("/data/data/com.termux/files"); ok {
		t.Fatal("com.termux should not need aliasing")
	}
}

func TestEnsureGlibcDNSAndPathsPatchesLibcInPlace(t *testing.T) {
	tmpRoot := t.TempDir()
	// Verify resolv.conf creation & broken symlink replacement even outside /data/data.
	prefix := filepath.Join(tmpRoot, "usr")
	home := filepath.Join(tmpRoot, "home")
	glibcEtc := filepath.Join(prefix, "glibc", "etc")
	_ = os.MkdirAll(glibcEtc, 0755)
	_ = os.MkdirAll(home, 0755)
	_ = os.Symlink("/nonexistent/resolv.conf", filepath.Join(glibcEtc, "resolv.conf"))

	EnsureGlibcDNSAndPaths(prefix, home)

	got, err := os.ReadFile(filepath.Join(glibcEtc, "resolv.conf"))
	if err != nil {
		t.Fatalf("read resolv.conf: %v", err)
	}
	if !strings.Contains(string(got), "nameserver 8.8.8.8") {
		t.Fatalf("expected fallback nameserver in resolv.conf, got %q", string(got))
	}
}

func TestPatchLogicPreservesByteLength(t *testing.T) {
	oldUsr := []byte(termuxUsrPrefix)
	base, u, _, ok := GlibcAliasNames("/data/user/0/com.aura.ai/files")
	if !ok {
		t.Fatal("expected ok")
	}
	newUsr := []byte(base + "/" + u)
	sample := []byte("\x00/data/data/com.termux/files/usr/glibc/etc/resolv.conf\x00OTHER\x00")
	patched := bytes.ReplaceAll(sample, oldUsr, newUsr)
	if len(patched) != len(sample) {
		t.Fatalf("length changed: %d vs %d", len(patched), len(sample))
	}
	if !bytes.Contains(patched, []byte("/data/data/com.aura.ai/files/u0/glibc/etc/resolv.conf\x00OTHER\x00")) {
		t.Fatalf("unexpected patched string: %q", string(patched))
	}
}

func TestLoopbackConnectProxyForwardsHTTP(t *testing.T) {
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("proxied-ok"))
	}))
	defer target.Close()

	pURL := LoopbackConnectProxyURL()
	if pURL == "" {
		t.Fatal("LoopbackConnectProxyURL returned empty")
	}
	parsed, err := url.Parse(pURL)
	if err != nil {
		t.Fatalf("parse proxy url: %v", err)
	}
	client := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(parsed)}}
	resp, err := client.Get(target.URL)
	if err != nil {
		t.Fatalf("proxy GET failed: %v", err)
	}
	defer resp.Body.Close()
	buf := make([]byte, 32)
	n, _ := resp.Body.Read(buf)
	if string(buf[:n]) != "proxied-ok" {
		t.Fatalf("unexpected response %q", string(buf[:n]))
	}
}
