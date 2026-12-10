package codex

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestExtractCodexTarballInstallsCompanionBinaries(t *testing.T) {
	var buf bytes.Buffer
	gw := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gw)
	files := map[string]string{
		"codex-aarch64-unknown-linux-musl":                "#!/bin/sh\necho codex\n",
		"codex-code-mode-host-aarch64-unknown-linux-musl": "#!/bin/sh\necho host\n",
	}
	for name, body := range files {
		_ = tw.WriteHeader(&tar.Header{Name: name, Mode: 0755, Size: int64(len(body)), Typeflag: tar.TypeReg})
		_, _ = tw.Write([]byte(body))
	}
	_ = tw.Close()
	_ = gw.Close()

	dest := t.TempDir()
	if err := extractCodexTarball(&buf, "aarch64-unknown-linux-musl", dest); err != nil {
		t.Fatalf("extractCodexTarball failed: %v", err)
	}
	for _, want := range []string{"codex", "codex-code-mode-host"} {
		if _, err := os.Stat(filepath.Join(dest, want)); err != nil {
			t.Fatalf("expected %s to be extracted: %v", want, err)
		}
	}
}

func TestInstallTermuxPackageUsesBashWrapperWhenPkgShebangBroken(t *testing.T) {
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	prefix := filepath.Join(tmp, "usr")
	binDir := filepath.Join(prefix, "bin")
	_ = os.MkdirAll(home, 0755)
	_ = os.MkdirAll(binDir, 0755)

	t.Setenv("PREFIX", prefix)
	// Mock `bash` and `pkg` with a broken Termux shebang to verify installTermuxPackage runs pkg via bash.
	pkgScript := filepath.Join(binDir, "pkg")
	_ = os.WriteFile(pkgScript, []byte("#!/nonexistent/termux/bash\necho invoked-pkg \"$*\"\n"), 0755)

	mockBash := filepath.Join(binDir, "bash")
	_ = os.WriteFile(mockBash, []byte("#!/bin/sh\necho \"bash-ran:$*\"\n"), 0755)

	m := NewManager(home, home, "")
	j := &installJob{Kind: "install"}
	err := m.installTermuxPackage(context.Background(), j)
	if err != nil {
		t.Fatalf("installTermuxPackage failed: %v\nlog:\n%s", err, j.Log.String())
	}
	if !strings.Contains(j.Log.String(), "bash-ran:"+pkgScript+" install -y codex") {
		t.Fatalf("expected bash wrapper log, got:\n%s", j.Log.String())
	}
}

func TestCommandInjectsTmpDirAndSSLCertWhenPresent(t *testing.T) {
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	prefix := filepath.Join(tmp, "usr")
	tlsDir := filepath.Join(prefix, "etc", "tls")
	_ = os.MkdirAll(home, 0755)
	_ = os.MkdirAll(tlsDir, 0755)
	certPath := filepath.Join(tlsDir, "cert.pem")
	_ = os.WriteFile(certPath, []byte("DUMMY-CERT"), 0644)

	t.Setenv("PREFIX", prefix)
	t.Setenv("SSL_CERT_FILE", "")
	t.Setenv("TMPDIR", "")

	m := NewManager(home, home, "")
	cmd := m.command(context.Background(), "/system/bin/true")
	joined := strings.Join(cmd.Env, "\n")
	if !strings.Contains(joined, "SSL_CERT_FILE="+certPath) {
		t.Fatalf("expected SSL_CERT_FILE in env, got:\n%s", joined)
	}
	if !strings.Contains(joined, "CURL_CA_BUNDLE="+certPath) {
		t.Fatalf("expected CURL_CA_BUNDLE in env, got:\n%s", joined)
	}
	if !strings.Contains(joined, "TMPDIR="+filepath.Join(prefix, "tmp")) {
		t.Fatalf("expected TMPDIR in env, got:\n%s", joined)
	}
}

func TestResolveLatestTagFollowsRedirectAndFallsBackOn403(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, home, "")

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/latest" {
			http.Redirect(w, r, "https://github.com/openai/codex/releases/tag/rust-v0.175.0", http.StatusFound)
			return
		}
		http.Error(w, "API rate limit exceeded", http.StatusForbidden)
	}))
	defer srv.Close()

	origLatest := latestWebReleaseURL
	defer func() { latestWebReleaseURL = origLatest }()

	latestWebReleaseURL = srv.URL + "/latest"
	j := &installJob{Kind: "install"}
	if got := m.resolveLatestTag(context.Background(), j); got != "rust-v0.175.0" {
		t.Fatalf("resolveLatestTag redirect = %q, want rust-v0.175.0", got)
	}

	// Remove cache so a 403 test exercises the verified fallback tag instead of disk cache.
	_ = os.Remove(m.latestTagCachePath())
	latestWebReleaseURL = srv.URL + "/rate-limited"
	j2 := &installJob{Kind: "install"}
	if got := m.resolveLatestTag(context.Background(), j2); got != fallbackCodexTag {
		t.Fatalf("resolveLatestTag 403 fallback = %q, want %q", got, fallbackCodexTag)
	}
}

func TestInstallSkipsDeadPkgAndDownloadsReleaseOn403TagLookup(t *testing.T) {
	tgt, err := releaseTarget()
	if err != nil {
		t.Skipf("unsupported test arch: %v", err)
	}
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	prefix := filepath.Join(tmp, "usr")
	binDir := filepath.Join(prefix, "bin")
	_ = os.MkdirAll(home, 0755)
	_ = os.MkdirAll(binDir, 0755)
	_ = os.WriteFile(filepath.Join(binDir, "apt-get"), []byte("#!/bin/sh\nexit 100\n"), 0755)
	_ = os.WriteFile(filepath.Join(binDir, "pkg"), []byte("#!/bin/sh\nexit 100\n"), 0755)
	t.Setenv("PREFIX", prefix)

	var tarball bytes.Buffer
	gw := gzip.NewWriter(&tarball)
	tw := tar.NewWriter(gw)
	script := "#!/bin/sh\necho 'codex-cli 0.174.0'\n"
	entryName := "codex-" + tgt
	_ = tw.WriteHeader(&tar.Header{Name: entryName, Mode: 0755, Size: int64(len(script)), Typeflag: tar.TypeReg})
	_, _ = tw.Write([]byte(script))
	_ = tw.Close()
	_ = gw.Close()
	archiveBytes := tarball.Bytes()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/latest":
			http.Error(w, "rate limited", http.StatusForbidden)
		case "/dl/" + fallbackCodexTag + "/" + entryName + ".tar.gz":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(archiveBytes)
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	origLatest, origBase := latestWebReleaseURL, releaseDownloadBaseURL
	defer func() {
		latestWebReleaseURL = origLatest
		releaseDownloadBaseURL = origBase
	}()
	latestWebReleaseURL = srv.URL + "/latest"
	releaseDownloadBaseURL = srv.URL + "/dl"

	m := NewManager(home, home, "")
	j := &installJob{Kind: "install"}
	if err := m.install(context.Background(), j, false); err != nil {
		t.Fatalf("install failed: %v\nlog:\n%s", err, j.Log.String())
	}
	if strings.Contains(j.Log.String(), "pkg install") {
		t.Fatalf("install should not run pkg install codex; log:\n%s", j.Log.String())
	}
	installed := filepath.Join(home, ".local", "bin", "codex")
	if v := m.Version(installed); v != "0.174.0" {
		t.Fatalf("installed codex version = %q, want 0.174.0 (log:\n%s)", v, j.Log.String())
	}
}
