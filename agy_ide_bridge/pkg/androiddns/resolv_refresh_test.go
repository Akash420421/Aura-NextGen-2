package androiddns

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestEnsureGlibcDNSRefreshesLoopbackOnlyResolvConf(t *testing.T) {
	prefix := t.TempDir()
	home := t.TempDir()

	glibcEtc := filepath.Join(prefix, "glibc", "etc")
	if err := os.MkdirAll(glibcEtc, 0755); err != nil {
		t.Fatal(err)
	}
	resolv := filepath.Join(glibcEtc, "resolv.conf")
	if err := os.WriteFile(resolv, []byte("nameserver 127.0.0.1\n"), 0644); err != nil {
		t.Fatal(err)
	}

	EnsureGlibcDNSAndPaths(prefix, home)

	gotBytes, err := os.ReadFile(resolv)
	if err != nil {
		t.Fatal(err)
	}
	got := string(gotBytes)
	if !strings.Contains(got, "nameserver 8.8.8.8") || !strings.Contains(got, "nameserver 1.1.1.1") {
		t.Fatalf("expected fallback resolvers 8.8.8.8 & 1.1.1.1 after stale loopback resolv.conf, got:\n%s", got)
	}
}

func TestEnsureGlibcDNSRefreshesCustomWithoutFallback(t *testing.T) {
	prefix := t.TempDir()
	home := t.TempDir()

	etcDir := filepath.Join(prefix, "etc")
	if err := os.MkdirAll(etcDir, 0755); err != nil {
		t.Fatal(err)
	}
	etcResolv := filepath.Join(etcDir, "resolv.conf")
	if err := os.WriteFile(etcResolv, []byte("nameserver 10.0.0.2\n"), 0644); err != nil {
		t.Fatal(err)
	}

	EnsureGlibcDNSAndPaths(prefix, home)

	gotBytes, err := os.ReadFile(etcResolv)
	if err != nil {
		t.Fatal(err)
	}
	got := string(gotBytes)
	if !strings.Contains(got, "nameserver 8.8.8.8") {
		t.Fatalf("expected 8.8.8.8 added to resolv.conf missing public fallback, got:\n%s", got)
	}
}
