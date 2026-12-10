package codex

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func buildTestTarGz(files map[string]string) []byte {
	var buf bytes.Buffer
	gw := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gw)
	for name, body := range files {
		_ = tw.WriteHeader(&tar.Header{Name: name, Mode: 0755, Size: int64(len(body)), Typeflag: tar.TypeReg})
		_, _ = tw.Write([]byte(body))
	}
	_ = tw.Close()
	_ = gw.Close()
	return buf.Bytes()
}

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
	if err := extractCodexTarball(&buf, "aarch64-unknown-linux-musl", dest, true); err != nil {
		t.Fatalf("extractCodexTarball failed: %v", err)
	}
	for _, want := range []string{"codex", "codex-code-mode-host"} {
		if _, err := os.Stat(filepath.Join(dest, want)); err != nil {
			t.Fatalf("expected %s to be extracted: %v", want, err)
		}
	}

	// Host-only archive passes with requireMain=false and fails with requireMain=true.
	hostOnly := buildTestTarGz(map[string]string{
		"codex-code-mode-host-aarch64-unknown-linux-musl": "#!/bin/sh\necho host-only\n",
	})
	destHostOnly := t.TempDir()
	if err := extractCodexTarball(bytes.NewReader(hostOnly), "aarch64-unknown-linux-musl", destHostOnly, true); err == nil {
		t.Fatal("expected error when requireMain=true and archive lacks codex")
	}
	if err := extractCodexTarball(bytes.NewReader(hostOnly), "aarch64-unknown-linux-musl", destHostOnly, false); err != nil {
		t.Fatalf("extractCodexTarball(requireMain=false) failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(destHostOnly, "codex-code-mode-host")); err != nil {
		t.Fatalf("expected codex-code-mode-host in destHostOnly: %v", err)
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

func TestInstallReleaseInstallsSeparateCodeModeHostWithOptionalSha256(t *testing.T) {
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
	t.Setenv("PREFIX", prefix)

	mainArchive := buildTestTarGz(map[string]string{
		"codex-" + tgt: "#!/bin/sh\necho 'codex-cli 0.175.0'\n",
	})
	hostArchive := buildTestTarGz(map[string]string{
		"codex-code-mode-host-" + tgt: "#!/bin/sh\necho host-0.175\n",
	})
	hostSum := sha256.Sum256(hostArchive)
	hostShaLine := hex.EncodeToString(hostSum[:]) + "  codex-code-mode-host-" + tgt + ".tar.gz\n"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/latest":
			http.Redirect(w, r, "/tag/rust-v0.175.0", http.StatusFound)
		case "/dl/rust-v0.175.0/codex-" + tgt + ".tar.gz":
			_, _ = w.Write(mainArchive)
		case "/dl/rust-v0.175.0/codex-code-mode-host-" + tgt + ".tar.gz":
			_, _ = w.Write(hostArchive)
		case "/dl/rust-v0.175.0/codex-code-mode-host-" + tgt + ".tar.gz.sha256":
			_, _ = w.Write([]byte(hostShaLine))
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

	hostBin := filepath.Join(home, ".local", "bin", "codex-code-mode-host")
	if !isExecutableFile(hostBin) {
		t.Fatalf("expected executable %s to be installed (log:\n%s)", hostBin, j.Log.String())
	}
	prefixHost := filepath.Join(prefix, "bin", "codex-code-mode-host")
	if !isExecutableFile(prefixHost) {
		t.Fatalf("expected prefix symlink %s to resolve to host", prefixHost)
	}
	if !strings.Contains(j.Log.String(), "Checksum OK") {
		t.Fatalf("expected sha256 verification when .sha256 exists; log:\n%s", j.Log.String())
	}
}

func TestInstallUpdateSymlinkPackagesEnsuresCodeModeHost(t *testing.T) {
	tgt, err := releaseTarget()
	if err != nil {
		t.Skipf("unsupported test arch: %v", err)
	}
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	t.Setenv("PREFIX", filepath.Join(tmp, "usr"))
	pkgBinDir := filepath.Join(home, ".codex", "packages", "v0.175.0", "bin")
	localBinDir := filepath.Join(home, ".local", "bin")
	_ = os.MkdirAll(pkgBinDir, 0755)
	_ = os.MkdirAll(localBinDir, 0755)

	pkgCodex := filepath.Join(pkgBinDir, "codex")
	_ = os.WriteFile(pkgCodex, []byte("#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo 'codex-cli 0.175.0'; fi\nexit 0\n"), 0755)
	linkCodex := filepath.Join(localBinDir, "codex")
	_ = os.Symlink(pkgCodex, linkCodex)

	hostArchive := buildTestTarGz(map[string]string{
		"codex-code-mode-host-" + tgt: "#!/bin/sh\necho host\n",
	})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/dl/rust-v0.175.0/codex-code-mode-host-"+tgt+".tar.gz" {
			_, _ = w.Write(hostArchive)
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()

	origBase := releaseDownloadBaseURL
	defer func() { releaseDownloadBaseURL = origBase }()
	releaseDownloadBaseURL = srv.URL + "/dl"

	m := NewManager(home, home, linkCodex)
	j := &installJob{Kind: "update"}
	if err := m.install(context.Background(), j, true); err != nil {
		t.Fatalf("update failed: %v\nlog:\n%s", err, j.Log.String())
	}
	if !isExecutableFile(filepath.Join(pkgBinDir, "codex-code-mode-host")) {
		t.Fatalf("expected codex-code-mode-host next to symlink target %s (log:\n%s)", pkgBinDir, j.Log.String())
	}
}

func TestStartHostHealthCheckAutoDownloadsAndStatusReportsMissingError(t *testing.T) {
	tgt, err := releaseTarget()
	if err != nil {
		t.Skipf("unsupported test arch: %v", err)
	}
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	t.Setenv("PREFIX", filepath.Join(tmp, "usr"))
	localBin := filepath.Join(home, ".local", "bin")
	_ = os.MkdirAll(localBin, 0755)
	codexBin := filepath.Join(localBin, "codex")
	_ = os.WriteFile(codexBin, []byte("#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo 'codex-cli 0.175.0'; fi\nexit 0\n"), 0755)

	origLatest, origBase := latestWebReleaseURL, releaseDownloadBaseURL
	defer func() {
		latestWebReleaseURL = origLatest
		releaseDownloadBaseURL = origBase
	}()

	// 1. Failing download leaves host missing and surfaces clear warning on /api/codex/status
	failSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.NotFound(w, r)
	}))
	latestWebReleaseURL = failSrv.URL + "/latest"
	releaseDownloadBaseURL = failSrv.URL + "/dl"

	m := NewManager(home, home, codexBin)
	m.ensureCodeModeHostOnStart(codexBin)

	req := httptest.NewRequest(http.MethodGet, "/api/codex/status", nil)
	rec := httptest.NewRecorder()
	m.ServeHTTP(rec, req)
	var status map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &status); err != nil {
		failSrv.Close()
		t.Fatalf("unmarshal status: %v", err)
	}
	failSrv.Close()
	if ready, _ := status["code_mode_host_ready"].(bool); ready {
		t.Fatalf("expected code_mode_host_ready=false, got %v", status)
	}
	const wantErr = "Code Mode host missing — web search nahi chalega"
	if got, _ := status["code_mode_host_error"].(string); got != wantErr {
		t.Fatalf("code_mode_host_error = %q, want %q", got, wantErr)
	}
	if !strings.Contains(rec.Body.String(), wantErr) {
		t.Fatalf("expected %q in status JSON/logs: %s", wantErr, rec.Body.String())
	}

	// 2. Working download auto-recovers host during health check and marks status ready
	hostArchive := buildTestTarGz(map[string]string{
		"codex-code-mode-host-" + tgt: "#!/bin/sh\necho host\n",
	})
	okSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/dl/rust-v0.175.0/codex-code-mode-host-"+tgt+".tar.gz" {
			_, _ = w.Write(hostArchive)
			return
		}
		http.NotFound(w, r)
	}))
	defer okSrv.Close()
	releaseDownloadBaseURL = okSrv.URL + "/dl"

	m.ensureCodeModeHostOnStart(codexBin)
	rec2 := httptest.NewRecorder()
	m.ServeHTTP(rec2, httptest.NewRequest(http.MethodGet, "/api/codex/status", nil))
	var status2 map[string]interface{}
	if err := json.Unmarshal(rec2.Body.Bytes(), &status2); err != nil {
		t.Fatalf("unmarshal status2: %v", err)
	}
	if ready, _ := status2["code_mode_host_ready"].(bool); !ready {
		t.Fatalf("expected code_mode_host_ready=true after recovery, got %s", rec2.Body.String())
	}
}

func TestCommandInjectsLoopbackProxyEvenWhenEnvProxyEmptyOrOverridesPreserved(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, home, "")

	t.Setenv("HTTPS_PROXY", "")
	t.Setenv("HTTP_PROXY", "")
	t.Setenv("ALL_PROXY", "")
	t.Setenv("https_proxy", "")
	t.Setenv("http_proxy", "")

	cmd := m.command(context.Background(), "/system/bin/true")
	joined := strings.Join(cmd.Env, "\n")
	if runtime.GOOS == "android" {
		if !strings.Contains(joined, "HTTPS_PROXY=http://127.0.0.1:") {
			t.Fatalf("expected loopback HTTPS_PROXY on Android even with empty env, got:\n%s", joined)
		}
		if !strings.Contains(joined, "HTTP_PROXY=http://127.0.0.1:") {
			t.Fatalf("expected loopback HTTP_PROXY on Android even with empty env, got:\n%s", joined)
		}
	}

	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:8899")
	cmd2 := m.command(context.Background(), "/system/bin/true")
	joined2 := strings.Join(cmd2.Env, "\n")
	if !strings.Contains(joined2, "HTTPS_PROXY=http://127.0.0.1:8899") || !strings.Contains(joined2, "HTTP_PROXY=http://127.0.0.1:8899") {
		t.Fatalf("expected explicit proxy env to be preserved across HTTP/HTTPS_PROXY, got:\n%s", joined2)
	}
}
