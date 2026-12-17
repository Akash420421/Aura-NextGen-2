package dsh

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestRewriteTermuxTarget(t *testing.T) {
	prefix := "/data/user/0/com.aura.ai/files/usr"
	home := "/data/user/0/com.aura.ai/files/home"
	cases := []struct {
		in, want string
	}{
		{"/data/data/com.termux/files/usr/share/termux-keyring/grimler.gpg", prefix + "/share/termux-keyring/grimler.gpg"},
		{"/data/user/0/com.termux/files/usr/etc/alternatives/vim", prefix + "/etc/alternatives/vim"},
		{"/data/data/com.termux/files/home/.dsh", home + "/.dsh"},
		{"/data/data/ai.antigem/files/usr/bin/less", prefix + "/bin/less"},
		{"../bin/less", "../bin/less"},
		{prefix + "/bin/nvim", prefix + "/bin/nvim"},
		{"/system/bin/sh", "/system/bin/sh"},
	}
	for _, tc := range cases {
		if got := rewriteTermuxTarget(tc.in, prefix, home, "com.aura.ai"); got != tc.want {
			t.Fatalf("rewriteTermuxTarget(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestRepairPrefixPreflightAndNpmDetection(t *testing.T) {
	tmp := t.TempDir()
	filesDir := filepath.Join(tmp, "data", "user", "0", "com.aura.ai", "files")
	prefix := filepath.Join(filesDir, "usr")
	home := filepath.Join(filesDir, "home")
	_ = os.MkdirAll(filepath.Join(prefix, "bin"), 0o755)
	_ = os.MkdirAll(home, 0o755)

	nvimPath := filepath.Join(prefix, "bin", "nvim")
	_ = os.WriteFile(nvimPath, []byte("nvim"), 0o755)
	shareKeyring := filepath.Join(prefix, "share", "termux-keyring")
	_ = os.MkdirAll(shareKeyring, 0o755)
	for _, k := range termuxAptKeyringFiles {
		_ = os.WriteFile(filepath.Join(shareKeyring, k), []byte("KEY-"+k), 0o644)
	}
	trustedDir := filepath.Join(prefix, "etc", "apt", "trusted.gpg.d")
	_ = os.MkdirAll(trustedDir, 0o755)
	_ = os.Symlink("/data/data/com.termux/files/usr/share/termux-keyring/termux-autobuilds.gpg",
		filepath.Join(trustedDir, "termux-autobuilds.gpg"))

	altDbDir := filepath.Join(prefix, "var", "lib", "dpkg", "alternatives")
	_ = os.MkdirAll(altDbDir, 0o755)
	_ = os.WriteFile(filepath.Join(altDbDir, "vim"),
		[]byte("auto\n/data/data/com.termux/files/usr/bin/vim\n\n/data/data/com.termux/files/usr/bin/nvim\n30\n\n"), 0o644)

	// Missing npm cache detection
	mfhLib := filepath.Join(prefix, "lib", "node_modules", "npm", "node_modules", "make-fetch-happen", "lib")
	_ = os.MkdirAll(mfhLib, 0o755)
	_ = os.WriteFile(filepath.Join(prefix, "lib", "node_modules", "npm", "package.json"), []byte("{}"), 0o644)
	if !isNpmBrokenInPrefix(prefix) {
		t.Fatal("expected broken npm when policy.js missing")
	}

	m := NewManager(home, home, "")
	j := &installJob{Kind: "install"}
	s1 := m.repairPrefixPreflight(j, prefix)
	if s1.symlinksFixed == 0 || s1.keyringsRestored == 0 || s1.alternativesFixed == 0 {
		t.Fatalf("expected preflight fixes, got %+v", s1)
	}

	altBytes, _ := os.ReadFile(filepath.Join(altDbDir, "vim"))
	if strings.Contains(string(altBytes), "/data/data/com.termux") {
		t.Fatalf("expected alternatives DB rewritten, got:\n%s", string(altBytes))
	}
	if target, err := os.Readlink(filepath.Join(prefix, "etc", "alternatives", "vim")); err != nil || target != nvimPath {
		t.Fatalf("expected etc/alternatives/vim -> %s, got %q (%v)", nvimPath, target, err)
	}

	// Idempotent 2nd run
	s2 := m.repairPrefixPreflight(j, prefix)
	if s2.symlinksFixed != 0 || s2.keyringsRestored != 0 || s2.alternativesFixed != 0 || s2.alternativesLinks != 0 {
		t.Fatalf("expected idempotent 2nd run, got %+v", s2)
	}
}

func TestAptUpdateRecoveryOnGpgErrorAndNonFatalCertReinstall(t *testing.T) {
	realSh, err := exec.LookPath("sh")
	if err != nil {
		t.Skip("no POSIX sh on PATH")
	}
	tmp := t.TempDir()
	home := filepath.Join(tmp, "home")
	prefix := filepath.Join(tmp, "data", "user", "0", "com.aura.ai", "files", "usr")
	binDir := filepath.Join(prefix, "bin")
	_ = os.MkdirAll(home, 0o755)
	_ = os.MkdirAll(binDir, 0o755)
	_ = os.MkdirAll(filepath.Join(prefix, "etc", "tls"), 0o755)
	_ = os.WriteFile(filepath.Join(prefix, "etc", "tls", "cert.pem"), []byte("cert\n"), 0o644)

	shareKeyring := filepath.Join(prefix, "share", "termux-keyring")
	_ = os.MkdirAll(shareKeyring, 0o755)
	for _, k := range termuxAptKeyringFiles {
		_ = os.WriteFile(filepath.Join(shareKeyring, k), []byte("KEY"), 0o644)
	}
	// Seed broken symlink in trusted.gpg.d
	trustedDir := filepath.Join(prefix, "etc", "apt", "trusted.gpg.d")
	_ = os.MkdirAll(trustedDir, 0o755)
	_ = os.Symlink("/data/data/com.termux/files/usr/share/termux-keyring/termux-autobuilds.gpg",
		filepath.Join(trustedDir, "termux-autobuilds.gpg"))

	// Mock apt-get: fails with NO_PUBKEY unless termux-autobuilds.gpg resolves cleanly
	aptPath := filepath.Join(binDir, "apt-get")
	script := fmt.Sprintf(`#!%s
if [ "$1" != "update" ] && [ "$3" != "update" ]; then
  exit 0
fi
if [ -r %q ]; then
  echo "Hit:1 https://mirrors.test/termux-main stable InRelease"
  exit 0
fi
echo "W: GPG error: stable InRelease: The following signatures couldn't be verified because the public key is not available: NO_PUBKEY 5A897D96E57CF20C"
exit 100
`, realSh, filepath.Join(trustedDir, "termux-autobuilds.gpg"))
	_ = os.WriteFile(aptPath, []byte(script), 0o755)

	m := NewManager(home, home, "")
	j := &installJob{Kind: "install"}
	// installTermuxPackageList repairs keyring before apt-get update and installs cleanly
	_ = os.WriteFile(filepath.Join(binDir, "bash"), []byte(fmt.Sprintf("#!%s\nexit 1\n", realSh)), 0o755)
	_ = os.WriteFile(filepath.Join(binDir, "pkg"), []byte(fmt.Sprintf("#!%s\nexit 1\n", realSh)), 0o755)
	if err := m.installTermuxPackageList(context.Background(), j, prefix, []string{"nodejs"}); err != nil {
		t.Fatalf("expected recovery after keyring repair, got %v (log:\n%s)", err, j.Log.String())
	}
}
