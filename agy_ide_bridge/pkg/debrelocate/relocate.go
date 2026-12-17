package debrelocate

import (
	"archive/tar"
	"bufio"
	"bytes"
	"compress/bzip2"
	"compress/gzip"
	"crypto/md5"
	"encoding/hex"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/klauspost/compress/zstd"
)

const arMagic = "!<arch>\n"

var (
	userSchemePrefixRe = regexp.MustCompile(`^/?data/(?:data|user/\d+)/([A-Za-z0-9_.]+)(/.*)?$`)
	textForeignBaseRe  = regexp.MustCompile(`/data/(?:data|user/\d+)/(com\.termux|ai\.antigem)`)
)

// Config holds the dynamically derived runtime paths used to relocate a .deb package.
type Config struct {
	Prefix    string
	Home      string
	FilesRoot string
	AppRoot   string
	PkgName   string
	XzBin     string
}

// NewConfig derives all target paths dynamically from prefix (never hardcoding package IDs or /data/user/0).
func NewConfig(prefix, home, filesRoot string) (Config, error) {
	cleanPrefix := normalizeSlashPath(prefix)
	if cleanPrefix == "" || cleanPrefix == "/" {
		return Config{}, fmt.Errorf("invalid prefix %q", prefix)
	}
	cleanFilesRoot := normalizeSlashPath(filesRoot)
	if cleanFilesRoot == "" || cleanFilesRoot == "/" {
		cleanFilesRoot = normalizeSlashPath(filepath.Dir(cleanPrefix))
	}
	cleanHome := normalizeSlashPath(home)
	if cleanHome == "" || cleanHome == "/" {
		cleanHome = cleanFilesRoot + "/home"
	}
	cleanAppRoot := normalizeSlashPath(filepath.Dir(cleanFilesRoot))
	pkgName := ""
	base := filepath.Base(cleanAppRoot)
	if strings.Contains(base, ".") {
		pkgName = base
	}
	return Config{
		Prefix:    cleanPrefix,
		Home:      cleanHome,
		FilesRoot: cleanFilesRoot,
		AppRoot:   cleanAppRoot,
		PkgName:   pkgName,
		XzBin:     findXzBinary(cleanPrefix),
	}, nil
}

func normalizeSlashPath(p string) string {
	p = strings.TrimSpace(filepath.ToSlash(p))
	if p == "" {
		return ""
	}
	trimmed := strings.TrimRight(p, "/")
	if trimmed == "" {
		return "/"
	}
	return trimmed
}

func findXzBinary(cleanPrefix string) string {
	if cleanPrefix != "" {
		cand := filepath.Join(cleanPrefix, "bin", "xz")
		if fi, err := os.Stat(cand); err == nil && !fi.IsDir() {
			return cand
		}
	}
	if p, err := exec.LookPath("xz"); err == nil {
		return p
	}
	return ""
}

func (c Config) relPrefix() string    { return strings.TrimPrefix(c.Prefix, "/") }
func (c Config) relHome() string      { return strings.TrimPrefix(c.Home, "/") }
func (c Config) relFilesRoot() string { return strings.TrimPrefix(c.FilesRoot, "/") }
func (c Config) relAppRoot() string   { return strings.TrimPrefix(c.AppRoot, "/") }

func (c Config) isForeignPackage(pkg string) bool {
	if pkg == "" || pkg == c.PkgName {
		return false
	}
	return pkg == "com.termux" || pkg == "ai.antigem"
}

func isUnderDir(p, root string) bool {
	return root != "" && (p == root || strings.HasPrefix(p, root+"/"))
}

// RewriteAbsPath maps absolute Termux/foreign paths onto runtime Prefix/Home/FilesRoot,
// leaving relative, already-relocated, and unrelated system paths untouched.
func (c Config) RewriteAbsPath(raw string) string {
	if raw == "" || !strings.HasPrefix(raw, "/") {
		return raw
	}
	norm := strings.TrimRight(raw, "/")
	if norm == "" {
		norm = "/"
	}
	if isUnderDir(norm, c.Prefix) ||
		isUnderDir(norm, c.Home) ||
		isUnderDir(norm, c.FilesRoot) ||
		isUnderDir(c.FilesRoot, norm) {
		return raw
	}
	m := userSchemePrefixRe.FindStringSubmatch(raw)
	if len(m) != 3 || !c.isForeignPackage(m[1]) {
		return raw
	}
	rest := m[2]
	switch {
	case rest == "/files/usr" || strings.HasPrefix(rest, "/files/usr/"):
		return c.Prefix + strings.TrimPrefix(rest, "/files/usr")
	case rest == "/files/home" || strings.HasPrefix(rest, "/files/home/"):
		return c.Home + strings.TrimPrefix(rest, "/files/home")
	case rest == "/files" || strings.HasPrefix(rest, "/files/"):
		return c.FilesRoot + strings.TrimPrefix(rest, "/files")
	case rest == "/usr" || strings.HasPrefix(rest, "/usr/"):
		return c.Prefix + strings.TrimPrefix(rest, "/usr")
	case rest == "/home" || strings.HasPrefix(rest, "/home/"):
		return c.Home + strings.TrimPrefix(rest, "/home")
	case rest == "/cache" || strings.HasPrefix(rest, "/cache/"):
		return c.AppRoot + rest
	case rest == "":
		return c.Prefix
	default:
		return c.FilesRoot + rest
	}
}

// remapTarPath converts a data.tar entry path such as "./data/data/com.termux/files/usr/bin/gh"
// to "./data/user/0/com.aura.ai/files/usr/bin/gh". Returns (newPath, skipDir, changed).
// Pure foreign ancestor directories ("./data/data", "./data/data/com.termux") are skipped because
// real ancestors for FilesRoot are emitted directly via ensureParentDirs.
func (c Config) remapTarPath(rawName string) (string, bool, bool) {
	hasDotSlash := strings.HasPrefix(rawName, "./")
	trailingSlash := strings.HasSuffix(rawName, "/") && rawName != "./" && rawName != "/"
	clean := path.Clean(strings.TrimPrefix(strings.TrimPrefix(rawName, "./"), "/"))
	if clean == "." || clean == "" {
		return "./", false, false
	}

	wrap := func(rel string) string {
		if rel == "." || rel == "" {
			return "./"
		}
		if hasDotSlash || !strings.HasPrefix(rawName, "/") {
			rel = "./" + rel
		}
		if trailingSlash && !strings.HasSuffix(rel, "/") {
			rel += "/"
		}
		return rel
	}

	// Already relocated for this runtime prefix/home/files root (including ancestor dirs of FilesRoot)
	if isUnderDir(clean, c.relPrefix()) ||
		isUnderDir(clean, c.relHome()) ||
		isUnderDir(clean, c.relFilesRoot()) ||
		isUnderDir(c.relFilesRoot(), clean) {
		return rawName, false, false
	}

	// Top-level ./data dir is shared; skip legacy ./data/data container itself when target uses /data/user/...
	if clean == "data/data" && !strings.HasPrefix(c.relFilesRoot(), "data/data/") {
		return "", true, true
	}

	m := userSchemePrefixRe.FindStringSubmatch("/" + clean)
	if len(m) != 3 || !c.isForeignPackage(m[1]) {
		return rawName, false, false
	}
	rest := m[2]
	var mapped string
	switch {
	case rest == "":
		// ./data/data/com.termux dir itself: ancestors of FilesRoot cover app dir cleanly
		return "", true, true
	case rest == "/files/usr" || strings.HasPrefix(rest, "/files/usr/"):
		mapped = c.relPrefix() + strings.TrimPrefix(rest, "/files/usr")
	case rest == "/files/home" || strings.HasPrefix(rest, "/files/home/"):
		mapped = c.relHome() + strings.TrimPrefix(rest, "/files/home")
	case rest == "/files" || strings.HasPrefix(rest, "/files/"):
		mapped = c.relFilesRoot() + strings.TrimPrefix(rest, "/files")
	case rest == "/usr" || strings.HasPrefix(rest, "/usr/"):
		mapped = c.relPrefix() + strings.TrimPrefix(rest, "/usr")
	case rest == "/home" || strings.HasPrefix(rest, "/home/"):
		mapped = c.relHome() + strings.TrimPrefix(rest, "/home")
	case rest == "/cache" || strings.HasPrefix(rest, "/cache/"):
		mapped = c.relAppRoot() + rest
	default:
		mapped = c.relFilesRoot() + rest
	}
	out := wrap(mapped)
	return out, false, out != rawName
}

func isAsciiIdentChar(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || b == '_'
}

func startsWithPathBoundary(s, prefix string) bool {
	if prefix == "" || !strings.HasPrefix(s, prefix) {
		return false
	}
	if len(s) == len(prefix) {
		return true
	}
	next := s[len(prefix)]
	return next == '/' || (!isAsciiIdentChar(next) && next != '-' && next != '.')
}

// RewriteText replaces foreign /data/(data|user/<uid>)/(com.termux|ai.antigem)/... prefixes in text files.
func (c Config) RewriteText(text string) string {
	if text == "" || (!strings.Contains(text, "com.termux") && !strings.Contains(text, "ai.antigem")) {
		return text
	}
	if !strings.Contains(text, "/data/") {
		return text
	}

	var b strings.Builder
	b.Grow(len(text))
	last := 0
	matches := textForeignBaseRe.FindAllStringSubmatchIndex(text, -1)
	for _, m := range matches {
		baseStart, baseEnd := m[0], m[1]
		pkgStart, pkgEnd := m[2], m[3]
		if baseStart < last {
			continue
		}
		fpkg := text[pkgStart:pkgEnd]
		if !c.isForeignPackage(fpkg) {
			continue
		}
		if baseStart > 0 {
			prev := text[baseStart-1]
			if isAsciiIdentChar(prev) || prev == '/' || prev == '.' {
				continue
			}
		}

		oldBase := text[baseStart:baseEnd]
		hostTmpUnderAncestor := isUnderDir(c.Prefix, oldBase+"/files/usr") || isUnderDir(c.Prefix, oldBase+"/files")
		restAtMatch := text[baseStart:]
		if startsWithPathBoundary(restAtMatch, c.Prefix) ||
			startsWithPathBoundary(restAtMatch, c.Home) ||
			startsWithPathBoundary(restAtMatch, c.FilesRoot) ||
			startsWithPathBoundary(restAtMatch, c.AppRoot) ||
			(hostTmpUnderAncestor && (startsWithPathBoundary(restAtMatch, oldBase+"/files/usr/tmp") || startsWithPathBoundary(restAtMatch, oldBase+"/usr/tmp"))) {
			continue
		}

		tail := text[baseEnd:]
		oldFull := oldBase
		replacement := ""
		switch {
		case startsWithPathBoundary(tail, "/files/usr"):
			oldFull += "/files/usr"
			replacement = c.Prefix
		case startsWithPathBoundary(tail, "/files/home"):
			oldFull += "/files/home"
			replacement = c.Home
		case startsWithPathBoundary(tail, "/files"):
			oldFull += "/files"
			replacement = c.FilesRoot
		case startsWithPathBoundary(tail, "/usr"):
			oldFull += "/usr"
			replacement = c.Prefix
		case startsWithPathBoundary(tail, "/home"):
			oldFull += "/home"
			replacement = c.Home
		case startsWithPathBoundary(tail, "/cache"):
			oldFull += "/cache"
			replacement = c.AppRoot + "/cache"
		default:
			continue
		}

		b.WriteString(text[last:baseStart])
		b.WriteString(replacement)
		last = baseStart + len(oldFull)
	}
	if last == 0 {
		return text
	}
	b.WriteString(text[last:])
	return b.String()
}

// RewriteScript rewrites maintainer scripts and shell scripts, validating #! interpreters.
func (c Config) RewriteScript(raw string, validateExecOnHost bool) string {
	if raw == "" {
		return raw
	}
	nl := strings.IndexByte(raw, '\n')
	firstLine, rest := raw, ""
	if nl >= 0 {
		firstLine = raw[:nl]
		rest = raw[nl:]
	}
	if !strings.HasPrefix(firstLine, "#!") {
		return c.RewriteText(raw)
	}

	cr := ""
	if strings.HasSuffix(firstLine, "\r") {
		cr = "\r"
		firstLine = strings.TrimSuffix(firstLine, "\r")
	}

	afterBang := firstLine[2:]
	trimmed := strings.TrimLeft(afterBang, " \t")
	leadingWS := afterBang[:len(afterBang)-len(trimmed)]
	interp := trimmed
	args := ""
	if sep := strings.IndexAny(trimmed, " \t"); sep >= 0 {
		interp = trimmed[:sep]
		args = trimmed[sep:]
	}

	resolved := interp
	if interp != "" && interp != "/system/bin/sh" && interp != "/bin/sh" {
		cand := c.RewriteAbsPath(interp)
		if cand != interp {
			resolved = cand
			if validateExecOnHost && !isExecFile(resolved) {
				base := filepath.Base(cand)
				alt := filepath.Join(c.Prefix, "bin", base)
				prefixSh := filepath.Join(c.Prefix, "bin", "sh")
				switch {
				case base != "" && isExecFile(alt):
					resolved = alt
				case isExecFile(prefixSh):
					resolved = prefixSh
				case isExecFile("/system/bin/sh") || !isExecFile("/bin/sh"):
					resolved = "/system/bin/sh"
				default:
					resolved = "/bin/sh"
				}
			}
		}
	}
	return "#!" + leadingWS + resolved + c.RewriteText(args) + cr + c.RewriteText(rest)
}

func isExecFile(p string) bool {
	if p == "" {
		return false
	}
	fi, err := os.Stat(p)
	return err == nil && !fi.IsDir() && fi.Mode().Perm()&0o111 != 0
}

var nonTextExtensions = map[string]bool{
	".apk": true, ".jar": true, ".zip": true, ".aar": true, ".whl": true,
	".dex": true, ".jmod": true, ".png": true, ".jpg": true, ".jpeg": true,
	".gif": true, ".webp": true, ".ico": true, ".bmp": true,
	".so": true, ".a": true, ".o": true, ".lo": true,
	".pyc": true, ".pyo": true, ".sqlite": true, ".db": true,
	".ttf": true, ".otf": true, ".woff": true, ".woff2": true,
	".wasm": true, ".node": true, ".tar": true, ".gz": true,
	".xz": true, ".bz2": true, ".zst": true, ".br": true,
	".gpg": true, ".pb": true, ".bin": true,
}

func isBinaryPayload(entryName string, data []byte) bool {
	if len(data) == 0 || len(data) > 8*1024*1024 {
		return true
	}
	// Quick ELF check (even if filename has no extension)
	if len(data) >= 4 && data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F' {
		return true
	}
	ext := strings.ToLower(path.Ext(entryName))
	if ext != "" && nonTextExtensions[ext] {
		return true
	}
	if strings.Contains(path.Base(entryName), ".so.") {
		return true
	}
	return bytes.IndexByte(data, 0) >= 0
}

type arMember struct {
	name string
	data []byte
	mode int64
}

func parseArArchive(r io.Reader) ([]arMember, error) {
	magic := make([]byte, len(arMagic))
	if _, err := io.ReadFull(r, magic); err != nil {
		return nil, fmt.Errorf("read ar magic: %w", err)
	}
	if string(magic) != arMagic {
		return nil, fmt.Errorf("invalid deb ar magic %q", string(magic))
	}

	var longNames []byte
	var members []arMember
	hdr := make([]byte, 60)
	for {
		_, err := io.ReadFull(r, hdr)
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, fmt.Errorf("read ar member header: %w", err)
		}
		if hdr[58] != '`' || hdr[59] != '\n' {
			return nil, fmt.Errorf("corrupt ar header trailer")
		}
		rawName := strings.TrimRight(string(hdr[0:16]), " ")
		sizeStr := strings.TrimSpace(string(hdr[48:58]))
		size, err := strconv.ParseInt(sizeStr, 10, 64)
		if err != nil || size < 0 {
			return nil, fmt.Errorf("invalid ar member size %q: %w", sizeStr, err)
		}
		mode, _ := strconv.ParseInt(strings.TrimSpace(string(hdr[40:48])), 8, 64)
		if mode == 0 {
			mode = 0o100644
		}

		payload := make([]byte, size)
		if _, err := io.ReadFull(r, payload); err != nil {
			return nil, fmt.Errorf("read ar payload %q: %w", rawName, err)
		}
		if size%2 == 1 {
			var pad [1]byte
			_, _ = io.ReadFull(r, pad[:])
		}

		if rawName == "//" {
			longNames = payload
			continue
		}
		if rawName == "/" || rawName == "/SYM64/" {
			continue
		}

		name := strings.TrimSuffix(rawName, "/")
		if strings.HasPrefix(name, "/") && len(longNames) > 0 {
			if off, err := strconv.Atoi(strings.TrimPrefix(name, "/")); err == nil && off >= 0 && off < len(longNames) {
				rest := longNames[off:]
				if end := bytes.IndexAny(rest, "/\n"); end >= 0 {
					name = string(rest[:end])
				} else {
					name = string(rest)
				}
			}
		}
		members = append(members, arMember{name: name, data: payload, mode: mode})
	}
	return members, nil
}

func writeArArchive(w io.Writer, members []arMember) error {
	if _, err := io.WriteString(w, arMagic); err != nil {
		return err
	}
	now := time.Now().Unix()
	for _, m := range members {
		name := m.name
		if len(name) > 16 {
			name = name[:16]
		}
		mode := m.mode
		if mode == 0 {
			mode = 0o100644
		}
		hdr := fmt.Sprintf("%-16s%-12d0     0     %-8o%-10d`\n",
			name, now, mode, len(m.data))
		if len(hdr) != 60 {
			return fmt.Errorf("internal ar header formatting length %d", len(hdr))
		}
		if _, err := io.WriteString(w, hdr); err != nil {
			return err
		}
		if _, err := w.Write(m.data); err != nil {
			return err
		}
		if len(m.data)%2 == 1 {
			if _, err := w.Write([]byte{'\n'}); err != nil {
				return err
			}
		}
	}
	return nil
}

func (c Config) openCompressedTar(memberName string, data []byte) (io.Reader, func() error, error) {
	switch {
	case strings.HasSuffix(memberName, ".gz") || strings.HasSuffix(memberName, ".tgz"):
		gr, err := gzip.NewReader(bytes.NewReader(data))
		if err != nil {
			return nil, nil, fmt.Errorf("gzip %s: %w", memberName, err)
		}
		return gr, gr.Close, nil
	case strings.HasSuffix(memberName, ".zst") || strings.HasSuffix(memberName, ".zstd"):
		zr, err := zstd.NewReader(bytes.NewReader(data))
		if err != nil {
			return nil, nil, fmt.Errorf("zstd %s: %w", memberName, err)
		}
		return zr, func() error { zr.Close(); return nil }, nil
	case strings.HasSuffix(memberName, ".bz2"):
		return bzip2.NewReader(bytes.NewReader(data)), func() error { return nil }, nil
	case strings.HasSuffix(memberName, ".xz"):
		if c.XzBin == "" {
			return nil, nil, fmt.Errorf("cannot decompress %s: xz binary not found", memberName)
		}
		cmd := exec.Command(c.XzBin, "-dc")
		prefixLib := filepath.Join(c.Prefix, "lib")
		env := os.Environ()
		hasLd := false
		for i, e := range env {
			if strings.HasPrefix(e, "LD_LIBRARY_PATH=") {
				hasLd = true
				val := strings.TrimPrefix(e, "LD_LIBRARY_PATH=")
				if !strings.Contains(":"+val+":", ":"+prefixLib+":") {
					env[i] = "LD_LIBRARY_PATH=" + prefixLib + ":" + val
				}
				break
			}
		}
		if !hasLd && c.Prefix != "" {
			env = append(env, "LD_LIBRARY_PATH="+prefixLib)
		}
		cmd.Env = env
		cmd.Stdin = bytes.NewReader(data)
		var errBuf bytes.Buffer
		cmd.Stderr = &errBuf
		stdout, err := cmd.StdoutPipe()
		if err != nil {
			return nil, nil, err
		}
		if err := cmd.Start(); err != nil {
			return nil, nil, fmt.Errorf("start xz -dc %s: %w", memberName, err)
		}
		return stdout, func() error {
			_ = stdout.Close()
			if wErr := cmd.Wait(); wErr != nil {
				return fmt.Errorf("xz -dc %s: %v (%s)", memberName, wErr, strings.TrimSpace(errBuf.String()))
			}
			return nil
		}, nil
	case memberName == "control.tar" || memberName == "data.tar" || strings.HasSuffix(memberName, ".tar"):
		return bytes.NewReader(data), func() error { return nil }, nil
	default:
		return nil, nil, fmt.Errorf("unsupported tar compression in %s", memberName)
	}
}

// RelocateDeb checks inputDeb and, if it contains foreign Termux/AntiGem paths, writes a relocated
// .deb to outDeb (creating parent directories atomically via a temp file).
// Returns (rewritten=true, nil) if relocated, or (rewritten=false, nil) if already clean.
func (c Config) RelocateDeb(inputDeb, outDeb string) (bool, error) {
	f, err := os.Open(inputDeb)
	if err != nil {
		return false, err
	}
	defer f.Close()

	members, err := parseArArchive(bufio.NewReaderSize(f, 64*1024))
	if err != nil {
		return false, fmt.Errorf("parse %s: %w", inputDeb, err)
	}

	var debianBinary []byte
	var controlMember, dataMember *arMember
	for i := range members {
		m := &members[i]
		switch {
		case m.name == "debian-binary":
			debianBinary = m.data
		case m.name == "control.tar" || strings.HasPrefix(m.name, "control.tar."):
			controlMember = m
		case m.name == "data.tar" || strings.HasPrefix(m.name, "data.tar."):
			dataMember = m
		}
	}
	if len(debianBinary) == 0 || controlMember == nil || dataMember == nil {
		return false, fmt.Errorf("%s is missing required deb members", inputDeb)
	}

	// 1. Rewrite data.tar.* into data.tar.gz first, tracking changed & new MD5 digests per path.
	var dataOutBuf bytes.Buffer
	dataChanged, md5ByPath, err := c.rewriteDataTar(dataMember.name, dataMember.data, &dataOutBuf)
	if err != nil {
		return false, fmt.Errorf("rewrite data.tar (%s): %w", inputDeb, err)
	}

	// 2. Rewrite control.tar.* into control.tar.gz (scripts, conffiles, triggers, recomputed md5sums).
	var ctrlOutBuf bytes.Buffer
	ctrlChanged, err := c.rewriteControlTar(controlMember.name, controlMember.data, md5ByPath, &ctrlOutBuf)
	if err != nil {
		return false, fmt.Errorf("rewrite control.tar (%s): %w", inputDeb, err)
	}

	if !dataChanged && !ctrlChanged {
		return false, nil
	}

	if err := os.MkdirAll(filepath.Dir(outDeb), 0o755); err != nil {
		return false, err
	}
	tmpOut := filepath.Join(filepath.Dir(outDeb), "."+filepath.Base(outDeb)+".aura-tmp")
	outFile, err := os.OpenFile(tmpOut, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return false, err
	}
	bw := bufio.NewWriterSize(outFile, 64*1024)
	writeErr := writeArArchive(bw, []arMember{
		{name: "debian-binary", data: debianBinary, mode: 0o100644},
		{name: "control.tar.gz", data: ctrlOutBuf.Bytes(), mode: 0o100644},
		{name: "data.tar.gz", data: dataOutBuf.Bytes(), mode: 0o100644},
	})
	flushErr := bw.Flush()
	closeErr := outFile.Close()
	if writeErr != nil || flushErr != nil || closeErr != nil {
		_ = os.Remove(tmpOut)
		if writeErr != nil {
			return false, writeErr
		}
		if flushErr != nil {
			return false, flushErr
		}
		return false, closeErr
	}
	if err := os.Rename(tmpOut, outDeb); err != nil {
		_ = os.Remove(tmpOut)
		return false, err
	}
	return true, nil
}

func (c Config) rewriteDataTar(memberName string, compressed []byte, out io.Writer) (bool, map[string]string, error) {
	rc, closeSrc, err := c.openCompressedTar(memberName, compressed)
	if err != nil {
		return false, nil, err
	}
	defer closeSrc()

	gw, err := gzip.NewWriterLevel(out, gzip.BestSpeed)
	if err != nil {
		return false, nil, err
	}
	tw := tar.NewWriter(gw)

	tr := tar.NewReader(rc)
	changed := false
	md5Map := make(map[string]string)
	emittedDirs := make(map[string]bool)

	writeDirOnce := func(relWithDots string, tmpl *tar.Header, mode int64) error {
		key := path.Clean(strings.TrimPrefix(strings.TrimPrefix(relWithDots, "./"), "/"))
		if key == "" {
			key = "."
		}
		if emittedDirs[key] {
			return nil
		}
		emittedDirs[key] = true
		name := "./"
		if key != "." {
			name = "./" + key + "/"
		}
		var h tar.Header
		if tmpl != nil {
			h = *tmpl
		}
		h.Name = name
		h.Typeflag = tar.TypeDir
		h.Size = 0
		h.Linkname = ""
		h.Format = tar.FormatGNU
		h.PAXRecords = nil
		h.AccessTime = time.Time{}
		h.ChangeTime = time.Time{}
		h.ModTime = h.ModTime.Truncate(time.Second)
		if mode != 0 {
			h.Mode = mode
		} else if h.Mode == 0 {
			h.Mode = 0o755
		}
		if h.ModTime.IsZero() && tmpl == nil {
			h.ModTime = time.Now().Truncate(time.Second)
		}
		return tw.WriteHeader(&h)
	}

	ensureParents := func(relEntry string, tmpl *tar.Header) error {
		clean := path.Clean(strings.TrimPrefix(strings.TrimPrefix(relEntry, "./"), "/"))
		if clean == "." || clean == "" {
			return nil
		}
		if !emittedDirs["."] {
			if err := writeDirOnce("./", tmpl, 0o755); err != nil {
				return err
			}
		}
		parts := strings.Split(clean, "/")
		for i := 1; i < len(parts); i++ {
			sub := strings.Join(parts[:i], "/")
			if err := writeDirOnce("./"+sub+"/", tmpl, 0o755); err != nil {
				return err
			}
		}
		return nil
	}

	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, nil, err
		}

		newName, skipDir, nameChanged := c.remapTarPath(hdr.Name)
		if nameChanged {
			changed = true
		}
		if skipDir {
			if _, copyErr := io.Copy(io.Discard, tr); copyErr != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, copyErr
			}
			continue
		}

		if hdr.Typeflag == tar.TypeDir {
			if err := ensureParents(newName, hdr); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, err
			}
			if err := writeDirOnce(newName, hdr, hdr.Mode); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, err
			}
			continue
		}

		if err := ensureParents(newName, hdr); err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, nil, err
		}

		outHdr := *hdr
		outHdr.Name = newName
		outHdr.Format = tar.FormatGNU
		outHdr.PAXRecords = nil
		outHdr.AccessTime = time.Time{}
		outHdr.ChangeTime = time.Time{}
		outHdr.ModTime = outHdr.ModTime.Truncate(time.Second)

		switch hdr.Typeflag {
		case tar.TypeSymlink:
			rewrittenTarget := c.RewriteAbsPath(hdr.Linkname)
			if rewrittenTarget != hdr.Linkname {
				changed = true
				outHdr.Linkname = rewrittenTarget
			}
			if err := tw.WriteHeader(&outHdr); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, err
			}
		case tar.TypeLink:
			rewrittenHard, _, hChanged := c.remapTarPath(hdr.Linkname)
			if hChanged && rewrittenHard != "" {
				changed = true
				outHdr.Linkname = rewrittenHard
			}
			if err := tw.WriteHeader(&outHdr); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, err
			}
		case tar.TypeReg, tar.TypeRegA:
			if hdr.Size <= 8*1024*1024 {
				payload, err := io.ReadAll(tr)
				if err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
				if !isBinaryPayload(newName, payload) {
					rewritten := c.RewriteScript(string(payload), false)
					if rewritten != string(payload) {
						changed = true
						payload = []byte(rewritten)
					}
				}
				sum := md5.Sum(payload)
				cleanKey := strings.TrimPrefix(strings.TrimPrefix(newName, "./"), "/")
				md5Map[cleanKey] = hex.EncodeToString(sum[:])

				outHdr.Size = int64(len(payload))
				if err := tw.WriteHeader(&outHdr); err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
				if _, err := tw.Write(payload); err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
			} else {
				// Large binary/archive file (> 8 MB): stream unchanged without full RAM buffer while hashing MD5
				if err := tw.WriteHeader(&outHdr); err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
				h := md5.New()
				if _, err := io.Copy(io.MultiWriter(tw, h), tr); err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
				cleanKey := strings.TrimPrefix(strings.TrimPrefix(newName, "./"), "/")
				md5Map[cleanKey] = hex.EncodeToString(h.Sum(nil))
			}
		default:
			if err := tw.WriteHeader(&outHdr); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, nil, err
			}
			if hdr.Size > 0 {
				if _, err := io.Copy(tw, tr); err != nil {
					_ = tw.Close()
					_ = gw.Close()
					return false, nil, err
				}
			}
		}
	}

	if err := tw.Close(); err != nil {
		_ = gw.Close()
		return false, nil, err
	}
	if err := gw.Close(); err != nil {
		return false, nil, err
	}
	return changed, md5Map, nil
}

func (c Config) rewriteControlTar(memberName string, compressed []byte, md5ByPath map[string]string, out io.Writer) (bool, error) {
	rc, closeSrc, err := c.openCompressedTar(memberName, compressed)
	if err != nil {
		return false, err
	}
	defer closeSrc()

	gw, err := gzip.NewWriterLevel(out, gzip.BestSpeed)
	if err != nil {
		return false, err
	}
	tw := tar.NewWriter(gw)
	tr := tar.NewReader(rc)
	changed := false

	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, err
		}

		outHdr := *hdr
		outHdr.Format = tar.FormatGNU
		outHdr.PAXRecords = nil
		outHdr.AccessTime = time.Time{}
		outHdr.ChangeTime = time.Time{}
		outHdr.ModTime = outHdr.ModTime.Truncate(time.Second)

		if hdr.Typeflag != tar.TypeReg && hdr.Typeflag != tar.TypeRegA {
			if err := tw.WriteHeader(&outHdr); err != nil {
				_ = tw.Close()
				_ = gw.Close()
				return false, err
			}
			continue
		}

		payload, err := io.ReadAll(tr)
		if err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, err
		}

		base := path.Base(strings.TrimPrefix(hdr.Name, "./"))
		switch base {
		case "postinst", "preinst", "prerm", "postrm", "config":
			raw := string(payload)
			rewritten := c.RewriteScript(raw, true)
			if rewritten != raw {
				changed = true
				payload = []byte(rewritten)
			}
			if outHdr.Mode&0o111 == 0 {
				outHdr.Mode = 0o755
			}
		case "conffiles", "triggers":
			raw := string(payload)
			rewritten := c.RewriteText(raw)
			if rewritten != raw {
				changed = true
				payload = []byte(rewritten)
			}
		case "md5sums":
			raw := string(payload)
			rewritten := c.rewriteMd5Sums(raw, md5ByPath)
			if rewritten != raw {
				changed = true
				payload = []byte(rewritten)
			}
		default:
			if strings.HasPrefix(string(payload), "#!") {
				raw := string(payload)
				rewritten := c.RewriteScript(raw, true)
				if rewritten != raw {
					changed = true
					payload = []byte(rewritten)
				}
			}
		}

		outHdr.Size = int64(len(payload))
		if err := tw.WriteHeader(&outHdr); err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, err
		}
		if _, err := tw.Write(payload); err != nil {
			_ = tw.Close()
			_ = gw.Close()
			return false, err
		}
	}

	if err := tw.Close(); err != nil {
		_ = gw.Close()
		return false, err
	}
	if err := gw.Close(); err != nil {
		return false, err
	}
	return changed, nil
}

func (c Config) rewriteMd5Sums(raw string, md5ByPath map[string]string) string {
	var b strings.Builder
	b.Grow(len(raw))
	lines := strings.Split(raw, "\n")
	for idx, line := range lines {
		if idx > 0 {
			b.WriteByte('\n')
		}
		if len(line) > 34 && line[32] == ' ' && line[33] == ' ' {
			origPath := line[34:]
			remapped, skip, _ := c.remapTarPath("./" + strings.TrimPrefix(origPath, "./"))
			relNew := strings.TrimPrefix(strings.TrimPrefix(remapped, "./"), "/")
			if skip || relNew == "" {
				relNew = strings.TrimPrefix(c.RewriteText("/"+strings.TrimPrefix(origPath, "/")), "/")
			}
			digest := line[:32]
			if updated, ok := md5ByPath[relNew]; ok && len(updated) == 32 {
				digest = updated
			}
			b.WriteString(digest)
			b.WriteString("  ")
			b.WriteString(relNew)
		} else {
			b.WriteString(line)
		}
	}
	return b.String()
}

// RunCLI executes the `agy_ide_bridge relocate-debs` subcommand.
func RunCLI(args []string) int {
	fs := flag.NewFlagSet("relocate-debs", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	prefixFlag := fs.String("prefix", os.Getenv("PREFIX"), "Runtime Termux prefix ($PREFIX)")
	homeFlag := fs.String("home", os.Getenv("HOME"), "Runtime home dir ($HOME)")
	filesRootFlag := fs.String("files-root", os.Getenv("TERMUX__ROOTFS"), "Runtime files root ($PREFIX parent)")
	outDirFlag := fs.String("out-dir", "", "Output directory for relocated copies (prints orig\\tresolved per input)")
	inPlace := fs.Bool("in-place", false, "Rewrite .deb files in place (only for explicit offline batch use)")
	aptMode := fs.Bool("apt", false, "Legacy stdin apt filter mode (only rewrites cached archives in-place if --in-place)")
	verbose := fs.Bool("verbose", false, "Log relocation actions to stderr")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	cfg, err := NewConfig(*prefixFlag, *homeFlag, *filesRootFlag)
	if err != nil {
		fmt.Fprintf(os.Stderr, "aura relocate-debs: %v\n", err)
		return 2
	}

	inputs := fs.Args()
	if len(inputs) == 0 {
		sc := bufio.NewScanner(os.Stdin)
		sc.Buffer(make([]byte, 4096), 1024*1024)
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if line == "" {
				continue
			}
			if *aptMode && !strings.Contains(line, "/cache/apt/archives/") {
				continue
			}
			inputs = append(inputs, line)
		}
	}

	exitCode := 0
	for i, deb := range inputs {
		if !strings.HasSuffix(deb, ".deb") {
			if *outDirFlag != "" {
				fmt.Printf("%s\t%s\n", deb, deb)
			}
			continue
		}
		if _, err := os.Stat(deb); err != nil {
			fmt.Fprintf(os.Stderr, "aura relocate-debs: stat %s: %v\n", deb, err)
			exitCode = 1
			continue
		}

		if *outDirFlag != "" && !*inPlace {
			outDeb := filepath.Join(*outDirFlag, fmt.Sprintf("%d-%s", i+1, filepath.Base(deb)))
			rewritten, err := cfg.RelocateDeb(deb, outDeb)
			if err != nil {
				fmt.Fprintf(os.Stderr, "aura relocate-debs: %s: %v\n", deb, err)
				exitCode = 1
				continue
			}
			if rewritten {
				if *verbose {
					fmt.Fprintf(os.Stderr, "aura: relocated %s -> %s (%s)\n", filepath.Base(deb), outDeb, cfg.PkgName)
				}
				fmt.Printf("%s\t%s\n", deb, outDeb)
			} else {
				fmt.Printf("%s\t%s\n", deb, deb)
			}
			continue
		}

		if *inPlace || *aptMode {
			rewritten, err := cfg.RelocateDeb(deb, deb)
			if err != nil {
				fmt.Fprintf(os.Stderr, "aura relocate-debs: %s: %v\n", deb, err)
				exitCode = 1
				continue
			}
			if rewritten && *verbose {
				fmt.Fprintf(os.Stderr, "aura: adapted %s for %s\n", filepath.Base(deb), cfg.PkgName)
			}
		}
	}
	return exitCode
}
