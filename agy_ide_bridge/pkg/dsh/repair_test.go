package dsh

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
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

func TestRepairMaintainerAndBinScriptsAndDpkgPending(t *testing.T) {
	realSh := ""
	for _, cand := range []string{"/system/bin/sh", "/bin/sh"} {
		if fi, err := os.Stat(cand); err == nil && !fi.IsDir() {
			realSh = cand
			break
		}
	}
	if realSh == "" {
		t.Skip("no POSIX sh available")
	}

	tmp := t.TempDir()
	filesDir := filepath.Join(tmp, "data", "user", "0", "com.aura.ai", "files")
	home := filepath.Join(filesDir, "home")
	prefix := filepath.Join(filesDir, "usr")
	binDir := filepath.Join(prefix, "bin")
	infoDir := filepath.Join(prefix, "var", "lib", "dpkg", "info")
	libDir := filepath.Join(prefix, "lib")
	_ = os.MkdirAll(home, 0o755)
	_ = os.MkdirAll(binDir, 0o755)
	_ = os.MkdirAll(infoDir, 0o755)
	_ = os.MkdirAll(libDir, 0o755)
	_ = os.MkdirAll(filepath.Join(prefix, "etc", "tls"), 0o755)
	_ = os.WriteFile(filepath.Join(prefix, "etc", "tls", "cert.pem"), []byte("cert\n"), 0o644)

	// Valid executable prefix/bin/sh for resolved Termux shebangs
	prefixSh := filepath.Join(binDir, "sh")
	_ = os.WriteFile(prefixSh, []byte("#!"+realSh+"\nexit 0\n"), 0o755)

	// 1. Half-configured termux-exec.postinst (non-executable + Termux shebang + Termux paths)
	postinstPath := filepath.Join(infoDir, "termux-exec.postinst")
	_ = os.WriteFile(postinstPath, []byte("#!/data/data/com.termux/files/usr/bin/sh\n/data/data/com.termux/files/usr/bin/termux-exec-ld-preload-lib setup -v\n"), 0o644)

	// 2. Maintainer script referencing missing interpreter -> falls back cleanly
	missingInterpPostinst := filepath.Join(infoDir, "python.postinst")
	_ = os.WriteFile(missingInterpPostinst, []byte("#!/data/data/com.termux/files/usr/bin/nonexistent-interp -e\nPATH=/data/user/0/com.termux/files/usr/bin\n"), 0o644)

	// 3. Metadata .list file MUST remain untouched (contains original Termux paths intentionally)
	listPath := filepath.Join(infoDir, "termux-exec.list")
	origList := "/data/data/com.termux/files/usr/bin/termux-exec-ld-preload-lib\n"
	_ = os.WriteFile(listPath, []byte(origList), 0o644)

	// 4. $PREFIX/bin script with hardcoded TERMUX__PREFIX fallback
	ldPreloadHelper := filepath.Join(binDir, "termux-exec-ld-preload-lib")
	_ = os.WriteFile(ldPreloadHelper, []byte("#!/data/data/com.termux/files/usr/bin/sh\n: \"${TERMUX__PREFIX:=/data/data/com.termux/files/usr}\"\necho \"$TERMUX__PREFIX\"\n"), 0o644)

	// 5. SDK >= 29 preload library mismatch should swap direct -> linker
	_ = os.WriteFile(filepath.Join(libDir, "libtermux-exec-direct-ld-preload.so"), []byte("DIRECT"), 0o644)
	_ = os.WriteFile(filepath.Join(libDir, "libtermux-exec-linker-ld-preload.so"), []byte("LINKER"), 0o644)
	_ = os.WriteFile(filepath.Join(libDir, "libtermux-exec-ld-preload.so"), []byte("DIRECT"), 0o644)
	t.Setenv("ANDROID__BUILD_VERSION_SDK", "34")

	// Mock dpkg & apt-get to assert --configure --pending + env + clean postinst
	dpkgLog := filepath.Join(tmp, "dpkg.log")
	mockDpkg := fmt.Sprintf(`#!%s
echo "$*" >> %q
if [ "$1" = "--configure" ] && [ "$2" = "--pending" ]; then
  if [ ! -x %q ]; then
    echo "postinst not executable" >&2
    exit 2
  fi
  exit 0
fi
exit 0
`, realSh, dpkgLog, postinstPath)
	_ = os.WriteFile(filepath.Join(binDir, "dpkg"), []byte(mockDpkg), 0o755)
	_ = os.WriteFile(filepath.Join(binDir, "bash"), []byte(fmt.Sprintf("#!%s\nexit 1\n", realSh)), 0o755)
	_ = os.WriteFile(filepath.Join(binDir, "pkg"), []byte(fmt.Sprintf("#!%s\nexit 1\n", realSh)), 0o755)
	_ = os.WriteFile(filepath.Join(binDir, "apt-get"), []byte(fmt.Sprintf("#!%s\nexit 0\n", realSh)), 0o755)

	m := NewManager(home, home, "")
	if runtime.GOOS == "android" {
		t.Setenv("PREFIX", prefix)
		env := strings.Join(m.env(), "\n")
		if !strings.Contains(env, "TERMUX__PREFIX="+prefix) {
			t.Fatalf("expected TERMUX__PREFIX=%s in m.env(), got:\n%s", prefix, env)
		}
		if !strings.Contains(env, "TERMUX__ROOTFS="+filesDir) {
			t.Fatalf("expected TERMUX__ROOTFS=%s in m.env(), got:\n%s", filesDir, env)
		}
	}

	j := &installJob{Kind: "install"}
	if err := m.installTermuxPackageList(context.Background(), j, prefix, []string{"ripgrep"}); err != nil {
		t.Fatalf("installTermuxPackageList failed: %v (log:\n%s)", err, j.Log.String())
	}

	gotPostinst, _ := os.ReadFile(postinstPath)
	if strings.Contains(string(gotPostinst), "/data/data/com.termux") {
		t.Fatalf("termux-exec.postinst still has com.termux:\n%s", gotPostinst)
	}
	if !strings.HasPrefix(string(gotPostinst), "#!"+prefixSh) {
		t.Fatalf("expected %s shebang, got:\n%s", prefixSh, gotPostinst)
	}
	if fi, err := os.Stat(postinstPath); err != nil || fi.Mode().Perm()&0o100 == 0 {
		t.Fatalf("expected termux-exec.postinst executable, got mode %v err %v", fi.Mode().Perm(), err)
	}

	gotMissing, _ := os.ReadFile(missingInterpPostinst)
	if strings.Contains(string(gotMissing), "/data/data/com.termux") || strings.Contains(string(gotMissing), "/data/user/0/com.termux") {
		t.Fatalf("python.postinst still contains com.termux:\n%s", gotMissing)
	}
	if !strings.HasPrefix(string(gotMissing), "#!"+prefixSh+" -e") {
		t.Fatalf("expected fallback shebang with args, got:\n%s", gotMissing)
	}

	// If even $PREFIX/bin/sh is missing in another prefix, fallback goes to /system/bin/sh
	noShPrefix := filepath.Join(t.TempDir(), "data", "user", "0", "com.aura.ai", "files", "usr")
	noShInfoDir := filepath.Join(noShPrefix, "var", "lib", "dpkg", "info")
	_ = os.MkdirAll(noShInfoDir, 0o755)
	badOnly := filepath.Join(noShInfoDir, "nano.postinst")
	_ = os.WriteFile(badOnly, []byte("#!/data/data/com.termux/files/usr/bin/nonexistent\n"), 0o644)
	if fixed := repairMaintainerScriptsInPrefix(noShPrefix, filepath.Join(filepath.Dir(noShPrefix), "home"), "com.aura.ai"); fixed != 1 {
		t.Fatalf("expected nano.postinst repaired, got %d", fixed)
	}
	gotNano, _ := os.ReadFile(badOnly)
	if strings.TrimSpace(string(gotNano)) != "#!/system/bin/sh" {
		t.Fatalf("expected #!/system/bin/sh fallback, got %q", string(gotNano))
	}

	// md5sums stays untouched, while .list paths are relocated cleanly
	gotList, _ := os.ReadFile(listPath)
	if string(gotList) != prefix+"/bin/termux-exec-ld-preload-lib\n" {
		t.Fatalf(".list file not relocated: got %q, want %q", gotList, prefix+"/bin/termux-exec-ld-preload-lib\n")
	}

	// bin script rewritten
	gotHelper, _ := os.ReadFile(ldPreloadHelper)
	if strings.Contains(string(gotHelper), "/data/data/com.termux") || !strings.Contains(string(gotHelper), prefix) {
		t.Fatalf("termux-exec-ld-preload-lib not rewritten:\n%s", gotHelper)
	}

	// preload so synced to linker
	gotPreload, _ := os.ReadFile(filepath.Join(libDir, "libtermux-exec-ld-preload.so"))
	if string(gotPreload) != "LINKER" {
		t.Fatalf("expected linker preload so synced, got %q", string(gotPreload))
	}

	// dpkg --configure --pending invoked
	dpkgCalls, _ := os.ReadFile(dpkgLog)
	if !strings.Contains(string(dpkgCalls), "--configure --pending") {
		t.Fatalf("expected dpkg --configure --pending call, got:\n%s", dpkgCalls)
	}

	// Re-running preflight must be a strict no-op (idempotent)
	s2 := m.repairPrefixPreflight(j, prefix)
	if s2.maintainerScriptsFixed != 0 || s2.binScriptsFixed != 0 || s2.dpkgDbFilesFixed != 0 || s2.termuxExecPreloadSync {
		t.Fatalf("expected idempotent second preflight, got %+v", s2)
	}
}

func TestRepairDpkgDbPathsAndWrapperRecovery(t *testing.T) {
	tmp := t.TempDir()
	filesDir := filepath.Join(tmp, "data", "user", "10", "com.aura.ai", "files")
	home := filepath.Join(filesDir, "home")
	prefix := filepath.Join(filesDir, "usr")
	binDir := filepath.Join(prefix, "bin")
	libexecDir := filepath.Join(prefix, "libexec")
	infoDir := filepath.Join(prefix, "var", "lib", "dpkg", "info")
	_ = os.MkdirAll(home, 0o755)
	_ = os.MkdirAll(binDir, 0o755)
	_ = os.MkdirAll(libexecDir, 0o755)
	_ = os.MkdirAll(infoDir, 0o755)

	listPath := filepath.Join(infoDir, "ca-certificates.list")
	_ = os.WriteFile(listPath, []byte("/.\n/data\n/data/data\n/data/data/ai.antigem\n/data/data/ai.antigem/files/usr/etc/tls/cert.pem\n"), 0o644)

	conffilesPath := filepath.Join(infoDir, "ca-certificates.conffiles")
	_ = os.WriteFile(conffilesPath, []byte("/data/data/com.termux/files/usr/etc/tls/openssl.cnf\n"), 0o644)

	diversPath := filepath.Join(prefix, "var", "lib", "dpkg", "diversions")
	_ = os.WriteFile(diversPath, []byte("/data/data/ai.antigem/files/usr/bin/dpkg\n/data/data/ai.antigem/files/usr/bin/dpkg.distrib\n:\n"), 0o644)

	statusPath := filepath.Join(prefix, "var", "lib", "dpkg", "status")
	_ = os.WriteFile(statusPath, []byte("Package: apt\nStatus: install ok installed\nConffiles:\n /data/data/ai.antigem/files/usr/etc/apt/sources.list abc123\n\n"), 0o644)

	// Simulate dpkg upgrade overwriting bin/dpkg with an ELF binary while aura-dpkg-wrapper exists
	wrapperBody := "#!/system/bin/sh\n# aura-dpkg-wrapper\nexit 0\n"
	_ = os.WriteFile(filepath.Join(libexecDir, "aura-dpkg-wrapper"), []byte(wrapperBody), 0o755)
	_ = os.WriteFile(filepath.Join(binDir, "dpkg"), []byte("\x7fELF\x02\x01\x01\x00NEW_DPKG"), 0o755)

	m := NewManager(home, home, "")
	stats := m.repairPrefixPreflight(&installJob{}, prefix)
	if stats.dpkgDbFilesFixed != 5 {
		t.Fatalf("expected 5 dpkg db/wrapper repairs, got %+v", stats)
	}

	gotList, _ := os.ReadFile(listPath)
	if strings.Contains(string(gotList), "/data/data/") || !strings.Contains(string(gotList), "\n"+prefix+"/etc/tls/cert.pem\n") {
		t.Fatalf("list not properly relocated:\n%s", gotList)
	}
	gotConf, _ := os.ReadFile(conffilesPath)
	if strings.TrimSpace(string(gotConf)) != prefix+"/etc/tls/openssl.cnf" {
		t.Fatalf("conffiles = %q", string(gotConf))
	}
	gotDiv, _ := os.ReadFile(diversPath)
	if strings.Contains(string(gotDiv), "/data/data/") || !strings.Contains(string(gotDiv), prefix+"/bin/dpkg.distrib") {
		t.Fatalf("diversions = %q", string(gotDiv))
	}
	gotStatus, _ := os.ReadFile(statusPath)
	if !strings.Contains(string(gotStatus), " "+prefix+"/etc/apt/sources.list abc123") || !strings.Contains(string(gotStatus), "Status: install ok installed") {
		t.Fatalf("status Conffiles not relocated:\n%s", gotStatus)
	}
	gotDpkg, _ := os.ReadFile(filepath.Join(binDir, "dpkg"))
	if string(gotDpkg) != wrapperBody {
		t.Fatalf("expected restored wrapper, got %q", string(gotDpkg))
	}
	gotDistrib, _ := os.ReadFile(filepath.Join(binDir, "dpkg.distrib"))
	if !strings.HasPrefix(string(gotDistrib), "\x7fELF") {
		t.Fatalf("expected moved ELF at dpkg.distrib, got %q", string(gotDistrib))
	}

	// Second pass must be idempotent
	stats2 := m.repairPrefixPreflight(&installJob{}, prefix)
	if stats2.dpkgDbFilesFixed != 0 {
		t.Fatalf("expected 0 on second pass, got %+v", stats2)
	}
}
