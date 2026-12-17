package debrelocate

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/md5"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/klauspost/compress/zstd"
)

type tarFixtureEntry struct {
	name     string
	typeflag byte
	mode     int64
	body     []byte
	linkname string
}

func buildTarBytes(t *testing.T, entries []tarFixtureEntry, compression string) []byte {
	t.Helper()
	var buf bytes.Buffer
	var cw io.WriteCloser
	switch compression {
	case "gz":
		cw = gzip.NewWriter(&buf)
	case "zst":
		zw, err := zstd.NewWriter(&buf)
		if err != nil {
			t.Fatalf("zstd writer: %v", err)
		}
		cw = zw
	case "xz":
		// Use external xz if available for fixture creation
		xzPath, err := exec.LookPath("xz")
		if err != nil {
			t.Skip("xz binary not installed in test environment")
		}
		var raw bytes.Buffer
		tw := tar.NewWriter(&raw)
		for _, e := range entries {
			h := &tar.Header{
				Name:     e.name,
				Typeflag: e.typeflag,
				Mode:     e.mode,
				Size:     int64(len(e.body)),
				Linkname: e.linkname,
				ModTime:  time.Unix(1700000000, 0),
			}
			if h.Typeflag == tar.TypeDir {
				h.Size = 0
			}
			if err := tw.WriteHeader(h); err != nil {
				t.Fatal(err)
			}
			if len(e.body) > 0 && (h.Typeflag == tar.TypeReg || h.Typeflag == tar.TypeRegA) {
				if _, err := tw.Write(e.body); err != nil {
					t.Fatal(err)
				}
			}
		}
		_ = tw.Close()
		cmd := exec.Command(xzPath, "-1", "-c")
		cmd.Stdin = &raw
		var errBuf bytes.Buffer
		cmd.Stdout = &buf
		cmd.Stderr = &errBuf
		if err := cmd.Run(); err != nil {
			t.Fatalf("xz fixture: %v (%s)", err, errBuf.String())
		}
		return buf.Bytes()
	case "":
		tw := tar.NewWriter(&buf)
		for _, e := range entries {
			h := &tar.Header{
				Name:     e.name,
				Typeflag: e.typeflag,
				Mode:     e.mode,
				Size:     int64(len(e.body)),
				Linkname: e.linkname,
				ModTime:  time.Unix(1700000000, 0),
			}
			if h.Typeflag == tar.TypeDir {
				h.Size = 0
			}
			if err := tw.WriteHeader(h); err != nil {
				t.Fatal(err)
			}
			if len(e.body) > 0 && (h.Typeflag == tar.TypeReg || h.Typeflag == tar.TypeRegA) {
				if _, err := tw.Write(e.body); err != nil {
					t.Fatal(err)
				}
			}
		}
		_ = tw.Close()
		return buf.Bytes()
	default:
		t.Fatalf("unsupported fixture compression %q", compression)
	}

	tw := tar.NewWriter(cw)
	for _, e := range entries {
		h := &tar.Header{
			Name:     e.name,
			Typeflag: e.typeflag,
			Mode:     e.mode,
			Size:     int64(len(e.body)),
			Linkname: e.linkname,
			ModTime:  time.Unix(1700000000, 0),
		}
		if h.Typeflag == tar.TypeDir {
			h.Size = 0
		}
		if err := tw.WriteHeader(h); err != nil {
			t.Fatal(err)
		}
		if len(e.body) > 0 && (h.Typeflag == tar.TypeReg || h.Typeflag == tar.TypeRegA) {
			if _, err := tw.Write(e.body); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := cw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func makeDebFixture(t *testing.T, debPath, ctrlCompression, dataCompression string, ctrlEntries, dataEntries []tarFixtureEntry) {
	t.Helper()
	ctrlExt := ""
	if ctrlCompression != "" {
		ctrlExt = "." + ctrlCompression
	}
	dataExt := ""
	if dataCompression != "" {
		dataExt = "." + dataCompression
	}
	var arBuf bytes.Buffer
	err := writeArArchive(&arBuf, []arMember{
		{name: "debian-binary", data: []byte("2.0\n"), mode: 0o100644},
		{name: "control.tar" + ctrlExt, data: buildTarBytes(t, ctrlEntries, ctrlCompression), mode: 0o100644},
		{name: "data.tar" + dataExt, data: buildTarBytes(t, dataEntries, dataCompression), mode: 0o100644},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(debPath, arBuf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
}

func readDebEntries(t *testing.T, debPath string) (map[string][]byte, map[string]tar.Header, map[string][]byte) {
	t.Helper()
	f, err := os.Open(debPath)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	members, err := parseArArchive(f)
	if err != nil {
		t.Fatal(err)
	}
	readTar := func(data []byte) (map[string]tar.Header, map[string][]byte) {
		gr, err := gzip.NewReader(bytes.NewReader(data))
		if err != nil {
			t.Fatalf("gzip read: %v", err)
		}
		defer gr.Close()
		tr := tar.NewReader(gr)
		hdrs := map[string]tar.Header{}
		bodies := map[string][]byte{}
		for {
			h, err := tr.Next()
			if err == io.EOF {
				break
			}
			if err != nil {
				t.Fatal(err)
			}
			hdrs[h.Name] = *h
			if h.Format == tar.FormatPAX {
				t.Fatalf("entry %q used PAX header (dpkg rejects PAX type 'x')", h.Name)
			}
			if h.Typeflag == tar.TypeReg || h.Typeflag == tar.TypeRegA {
				b, _ := io.ReadAll(tr)
				bodies[h.Name] = b
			}
		}
		return hdrs, bodies
	}
	ctrlBodies := map[string][]byte{}
	dataHdrs := map[string]tar.Header{}
	dataBodies := map[string][]byte{}
	for _, m := range members {
		if strings.HasPrefix(m.name, "control.tar") {
			_, ctrlBodies = readTar(m.data)
		} else if strings.HasPrefix(m.name, "data.tar") {
			dataHdrs, dataBodies = readTar(m.data)
		}
	}
	return ctrlBodies, dataHdrs, dataBodies
}

func md5Hex(b []byte) string {
	s := md5.Sum(b)
	return hex.EncodeToString(s[:])
}

func TestRelocateDebZstdAndGzipPreservesElfAndRemapsPathsScriptsLinks(t *testing.T) {
	tmp := t.TempDir()
	prefix := filepath.Join(tmp, "data", "user", "10", "com.aura.ai", "files", "usr")
	home := filepath.Join(tmp, "data", "user", "10", "com.aura.ai", "files", "home")
	_ = os.MkdirAll(filepath.Join(prefix, "bin"), 0o755)
	_ = os.MkdirAll(home, 0o755)
	prefixSh := filepath.Join(prefix, "bin", "sh")
	_ = os.WriteFile(prefixSh, []byte("#!/bin/sh\n"), 0o755)

	cfg, err := NewConfig(prefix, home, "")
	if err != nil {
		t.Fatal(err)
	}

	// ELF payload containing /data/data/com.termux inside read-only rodata MUST NOT be altered byte-for-byte
	elfPayload := append([]byte("\x7fELF\x02\x01\x01\x00\x00\x00\x00\x00\x00\x00\x00\x00"),
		[]byte("/data/data/com.termux/files/usr/lib\x00MAIN_ELF")...)
	pcText := "prefix=/data/data/com.termux/files/usr\nlibdir=${prefix}/lib\n"
	shScript := "#!/data/data/com.termux/files/usr/bin/sh\necho /data/data/com.termux/files/home\n"
	postinst := "#!/data/data/com.termux/files/usr/bin/sh\nchmod 0755 /data/data/com.termux/files/usr/bin/gh\n"

	relBinKey := "data/data/com.termux/files/usr/bin/gh"
	origMd5 := fmt.Sprintf("%s  %s\n%s  %s\n",
		md5Hex(elfPayload), relBinKey,
		md5Hex([]byte(pcText)), "data/data/com.termux/files/usr/lib/pkgconfig/gh.pc",
	)

	ctrlEntries := []tarFixtureEntry{
		{name: "./", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./control", typeflag: tar.TypeReg, mode: 0o644, body: []byte("Package: gh\nVersion: 2.108.0\n")},
		{name: "./postinst", typeflag: tar.TypeReg, mode: 0o644, body: []byte(postinst)},
		{name: "./conffiles", typeflag: tar.TypeReg, mode: 0o644, body: []byte("/data/data/com.termux/files/usr/etc/gh.yml\n")},
		{name: "./triggers", typeflag: tar.TypeReg, mode: 0o644, body: []byte("interest-noawait /data/data/com.termux/files/usr/etc/ssl/certs\n")},
		{name: "./md5sums", typeflag: tar.TypeReg, mode: 0o644, body: []byte(origMd5)},
	}
	dataEntries := []tarFixtureEntry{
		{name: "./", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/com.termux/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/com.termux/files/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/com.termux/files/usr/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/com.termux/files/usr/bin/", typeflag: tar.TypeDir, mode: 0o755},
		{name: "./data/data/com.termux/files/usr/bin/gh", typeflag: tar.TypeReg, mode: 0o755, body: elfPayload},
		{name: "./data/data/com.termux/files/usr/bin/gh-wrap", typeflag: tar.TypeReg, mode: 0o755, body: []byte(shScript)},
		{name: "./data/data/com.termux/files/usr/bin/gh-hardlink", typeflag: tar.TypeLink, mode: 0o755, linkname: "./data/data/com.termux/files/usr/bin/gh"},
		{name: "./data/data/com.termux/files/usr/bin/gh-abslink", typeflag: tar.TypeSymlink, mode: 0o777, linkname: "/data/data/com.termux/files/usr/bin/gh"},
		{name: "./data/data/com.termux/files/usr/bin/gh-rellink", typeflag: tar.TypeSymlink, mode: 0o777, linkname: "gh"},
		{name: "./data/data/com.termux/files/usr/lib/pkgconfig/gh.pc", typeflag: tar.TypeReg, mode: 0o644, body: []byte(pcText)},
	}

	inDeb := filepath.Join(tmp, "gh_2.108.0_aarch64.deb")
	outDeb := filepath.Join(tmp, "out", "gh_relocated.deb")
	makeDebFixture(t, inDeb, "gz", "zst", ctrlEntries, dataEntries)

	changed, err := cfg.RelocateDeb(inDeb, outDeb)
	if err != nil {
		t.Fatalf("RelocateDeb: %v", err)
	}
	if !changed {
		t.Fatal("expected changed=true for com.termux deb")
	}

	ctrlBodies, dataHdrs, dataBodies := readDebEntries(t, outDeb)
	relPrefix := cfg.relPrefix()

	// Legacy ./data/data and ./data/data/com.termux dirs must not exist in relocated archive
	for name := range dataHdrs {
		if strings.Contains(name, "com.termux") || name == "./data/data/" {
			t.Fatalf("unexpected legacy entry in relocated data.tar: %q", name)
		}
	}

	// ELF binary exact byte match
	gotElf := dataBodies["./"+relPrefix+"/bin/gh"]
	if !bytes.Equal(gotElf, elfPayload) {
		t.Fatalf("ELF binary was corrupted! got %x want %x", gotElf, elfPayload)
	}

	// Text .pc & script rewritten with updated md5sums
	gotPc := string(dataBodies["./"+relPrefix+"/lib/pkgconfig/gh.pc"])
	if !strings.Contains(gotPc, "prefix="+prefix+"\n") {
		t.Fatalf(".pc not rewritten:\n%s", gotPc)
	}
	gotWrap := string(dataBodies["./"+relPrefix+"/bin/gh-wrap"])
	if !strings.HasPrefix(gotWrap, "#!"+prefixSh+"\n") || !strings.Contains(gotWrap, home) {
		t.Fatalf("script not rewritten:\n%s", gotWrap)
	}

	// Symlinks & hardlinks
	if got := dataHdrs["./"+relPrefix+"/bin/gh-abslink"].Linkname; got != prefix+"/bin/gh" {
		t.Fatalf("abs symlink = %q, want %q", got, prefix+"/bin/gh")
	}
	if got := dataHdrs["./"+relPrefix+"/bin/gh-rellink"].Linkname; got != "gh" {
		t.Fatalf("rel symlink modified to %q", got)
	}
	if got := dataHdrs["./"+relPrefix+"/bin/gh-hardlink"].Linkname; got != "./"+relPrefix+"/bin/gh" {
		t.Fatalf("hardlink = %q, want ./%s/bin/gh", got, relPrefix)
	}

	// Control files
	if p := string(ctrlBodies["./postinst"]); !strings.HasPrefix(p, "#!"+prefixSh+"\n") || strings.Contains(p, "com.termux") {
		t.Fatalf("postinst not rewritten:\n%s", p)
	}
	if cf := string(ctrlBodies["./conffiles"]); strings.Contains(cf, "com.termux") || !strings.Contains(cf, prefix+"/etc/gh.yml") {
		t.Fatalf("conffiles = %q", cf)
	}
	if tr := string(ctrlBodies["./triggers"]); strings.Contains(tr, "com.termux") || !strings.Contains(tr, prefix+"/etc/ssl/certs") {
		t.Fatalf("triggers = %q", tr)
	}
	if sums := string(ctrlBodies["./md5sums"]); !strings.Contains(sums, md5Hex([]byte(gotPc))+"  "+relPrefix+"/lib/pkgconfig/gh.pc") {
		t.Fatalf("md5sums not updated:\n%s", sums)
	}

	// Re-running on the relocated output must report changed=false (idempotent pass-through)
	outDeb2 := filepath.Join(tmp, "out", "gh_relocated2.deb")
	changed2, err := cfg.RelocateDeb(outDeb, outDeb2)
	if err != nil {
		t.Fatalf("second RelocateDeb: %v", err)
	}
	if changed2 {
		t.Fatal("expected changed=false on already-relocated deb")
	}
}

func TestRelocateDebXzFormatWhenXzAvailable(t *testing.T) {
	if _, err := exec.LookPath("xz"); err != nil {
		t.Skip("xz not available")
	}
	tmp := t.TempDir()
	prefix := filepath.Join(tmp, "data", "user", "0", "com.aura.ai", "files", "usr")
	_ = os.MkdirAll(prefix, 0o755)
	cfg, err := NewConfig(prefix, "", "")
	if err != nil {
		t.Fatal(err)
	}

	inDeb := filepath.Join(tmp, "ca-certificates_all.deb")
	outDeb := filepath.Join(tmp, "ca-relocated.deb")
	makeDebFixture(t, inDeb, "xz", "xz",
		[]tarFixtureEntry{
			{name: "./postinst", typeflag: tar.TypeReg, mode: 0o644, body: []byte("#!/data/data/com.termux/files/usr/bin/missing-sh\necho ok\n")},
		},
		[]tarFixtureEntry{
			{name: "./data/data/com.termux/files/usr/etc/tls/cert.pem", typeflag: tar.TypeReg, mode: 0o644, body: []byte("CERT")},
		},
	)
	changed, err := cfg.RelocateDeb(inDeb, outDeb)
	if err != nil {
		t.Fatalf("RelocateDeb xz: %v", err)
	}
	if !changed {
		t.Fatal("expected changed=true for xz deb")
	}
	ctrl, hdrs, _ := readDebEntries(t, outDeb)
	if _, ok := hdrs["./"+cfg.relPrefix()+"/etc/tls/cert.pem"]; !ok {
		t.Fatalf("missing relocated cert.pem in %v", hdrs)
	}
	expectedSh := "/bin/sh"
	if fi, err := os.Stat("/system/bin/sh"); err == nil && !fi.IsDir() {
		expectedSh = "/system/bin/sh"
	}
	if !strings.HasPrefix(string(ctrl["./postinst"]), "#!"+expectedSh+"\n") {
		t.Fatalf("expected %s fallback, got %q", expectedSh, string(ctrl["./postinst"]))
	}
}

func TestRunCLIOutDirPreservesCachedSourceAndMapsUnchanged(t *testing.T) {
	tmp := t.TempDir()
	prefix := filepath.Join(tmp, "data", "user", "0", "com.aura.ai", "files", "usr")
	outDir := filepath.Join(tmp, "work")
	_ = os.MkdirAll(prefix, 0o755)
	_ = os.MkdirAll(outDir, 0o755)

	dirtyDeb := filepath.Join(tmp, "archives", "android-tools_37.0.1_aarch64.deb")
	_ = os.MkdirAll(filepath.Dir(dirtyDeb), 0o755)
	makeDebFixture(t, dirtyDeb, "gz", "gz",
		[]tarFixtureEntry{{name: "./control", typeflag: tar.TypeReg, mode: 0o644, body: []byte("Package: android-tools\n")}},
		[]tarFixtureEntry{{name: "./data/data/com.termux/files/usr/bin/adb", typeflag: tar.TypeReg, mode: 0o755, body: []byte("\x7fELF_ADB")}},
	)
	origBytes, _ := os.ReadFile(dirtyDeb)

	cleanDeb := filepath.Join(tmp, "clean_already.deb")
	relPrefix := strings.TrimPrefix(prefix, "/")
	makeDebFixture(t, cleanDeb, "gz", "gz",
		[]tarFixtureEntry{{name: "./control", typeflag: tar.TypeReg, mode: 0o644, body: []byte("Package: custom\n")}},
		[]tarFixtureEntry{{name: "./" + relPrefix + "/bin/ok", typeflag: tar.TypeReg, mode: 0o755, body: []byte("ok\n")}},
	)

	origStdout := os.Stdout
	r, w, _ := os.Pipe()
	os.Stdout = w
	code := RunCLI([]string{"--prefix", prefix, "--out-dir", outDir, dirtyDeb, cleanDeb})
	_ = w.Close()
	os.Stdout = origStdout
	outBytes, _ := io.ReadAll(r)
	if code != 0 {
		t.Fatalf("RunCLI exit=%d, out=%s", code, outBytes)
	}
	lines := strings.Split(strings.TrimSpace(string(outBytes)), "\n")
	if len(lines) != 2 {
		t.Fatalf("expected 2 mapping lines, got %q", string(outBytes))
	}
	parts0 := strings.Split(lines[0], "\t")
	if len(parts0) != 2 || parts0[0] != dirtyDeb || parts0[1] == dirtyDeb {
		t.Fatalf("expected dirty deb relocated into outDir, got %q", lines[0])
	}
	parts1 := strings.Split(lines[1], "\t")
	if len(parts1) != 2 || parts1[0] != cleanDeb || parts1[1] != cleanDeb {
		t.Fatalf("expected clean deb passed through untouched, got %q", lines[1])
	}
	// Cached archive deb must remain untouched (SHA256 integrity for APT)
	afterBytes, _ := os.ReadFile(dirtyDeb)
	if !bytes.Equal(origBytes, afterBytes) {
		t.Fatal("cached input deb was mutated in place")
	}
}
