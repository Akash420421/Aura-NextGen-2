package codex

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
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
	if !strings.Contains(joined, "TMPDIR="+filepath.Join(prefix, "tmp")) {
		t.Fatalf("expected TMPDIR in env, got:\n%s", joined)
	}
}
