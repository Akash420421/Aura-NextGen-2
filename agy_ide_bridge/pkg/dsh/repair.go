package dsh

import (
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

var termuxAptKeyringFiles = []string{
	"2096779623.gpg",
	"agnostic-apollo.gpg",
	"grimler.gpg",
	"kcubeterm.gpg",
	"landfillbaby.gpg",
	"mradityaalok.gpg",
	"termux-autobuilds.gpg",
	"thunder-coding.gpg",
}

func inferPackageNameFromPrefix(prefix string) string {
	clean := strings.TrimRight(prefix, "/")
	const marker = "/files/"
	idx := strings.LastIndex(clean, marker)
	if idx <= 0 {
		return ""
	}
	base := clean[:idx]
	pkg := filepath.Base(base)
	if strings.Contains(pkg, ".") {
		return pkg
	}
	return ""
}

func isUnderDir(path, root string) bool {
	return path == root || strings.HasPrefix(path, root+"/")
}

// rewriteTermuxTarget maps foreign /data/data/com.termux (or foreign ai.antigem) absolute paths
// onto the runtime prefix/home while leaving relative, already-rewritten, and external paths intact.
func rewriteTermuxTarget(rawTarget, prefix, home, thisPkg string) string {
	if rawTarget == "" || !strings.HasPrefix(rawTarget, "/") {
		return rawTarget
	}
	cleanPrefix := strings.TrimRight(prefix, "/")
	cleanHome := strings.TrimRight(home, "/")
	filesRoot := filepath.Dir(cleanPrefix)
	appRoot := filepath.Dir(filesRoot)

	if isUnderDir(rawTarget, cleanPrefix) || (cleanHome != "" && isUnderDir(rawTarget, cleanHome)) {
		return rawTarget
	}

	var foreignPkgs []string
	if thisPkg != "com.termux" {
		foreignPkgs = append(foreignPkgs, "com.termux")
	}
	if thisPkg != "" && thisPkg != "ai.antigem" {
		foreignPkgs = append(foreignPkgs, "ai.antigem")
	}

	for _, fpkg := range foreignPkgs {
		for _, base := range []string{"/data/data/" + fpkg, "/data/user/0/" + fpkg} {
			if !isUnderDir(rawTarget, base) {
				continue
			}
			rel := strings.TrimPrefix(rawTarget, base)
			switch {
			case rel == "/files/usr" || strings.HasPrefix(rel, "/files/usr/"):
				return cleanPrefix + strings.TrimPrefix(rel, "/files/usr")
			case (rel == "/files/home" || strings.HasPrefix(rel, "/files/home/")) && cleanHome != "":
				return cleanHome + strings.TrimPrefix(rel, "/files/home")
			case rel == "/files" || strings.HasPrefix(rel, "/files/"):
				return filesRoot + strings.TrimPrefix(rel, "/files")
			case rel == "/usr" || strings.HasPrefix(rel, "/usr/"):
				return cleanPrefix + strings.TrimPrefix(rel, "/usr")
			case (rel == "/home" || strings.HasPrefix(rel, "/home/")) && cleanHome != "":
				return cleanHome + strings.TrimPrefix(rel, "/home")
			case rel == "/cache" || strings.HasPrefix(rel, "/cache/"):
				return appRoot + rel
			case rel == "":
				return cleanPrefix
			default:
				return filesRoot + rel
			}
		}
	}
	return rawTarget
}

type prefixRepairStats struct {
	symlinksFixed          int
	keyringsRestored       int
	alternativesFixed      int
	alternativesLinks      int
	maintainerScriptsFixed int
	binScriptsFixed        int
	termuxExecPreloadSync  bool
}

// repairPrefixPreflight repairs foreign symlink targets, APT keyring symlinks, and dpkg alternatives DBs in prefix.
func (m *Manager) repairPrefixPreflight(j *installJob, prefix string) prefixRepairStats {
	var stats prefixRepairStats
	if prefix == "" {
		return stats
	}
	if _, err := os.Stat(prefix); err != nil {
		return stats
	}
	home := m.HomeDir
	if home == "" {
		home = filepath.Join(filepath.Dir(strings.TrimRight(prefix, "/")), "home")
	}
	thisPkg := inferPackageNameFromPrefix(prefix)

	// 1. Retarget any foreign symlinks inside prefix (skipping var/backups)
	backupsRoot := filepath.Clean(filepath.Join(prefix, "var", "backups"))
	_ = filepath.WalkDir(prefix, func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return nil
		}
		if d.IsDir() && filepath.Clean(p) == backupsRoot {
			return filepath.SkipDir
		}
		if d.Type()&os.ModeSymlink == 0 {
			return nil
		}
		cur, err := os.Readlink(p)
		if err != nil {
			return nil
		}
		next := rewriteTermuxTarget(cur, prefix, home, thisPkg)
		if next != cur {
			_ = os.Remove(p)
			if err := os.Symlink(next, p); err == nil {
				stats.symlinksFixed++
			}
		}
		return nil
	})

	// 2. Restore Termux APT keyring symlinks from share/termux-keyring/*.gpg
	shareKeyring := filepath.Join(prefix, "share", "termux-keyring")
	trustedDir := filepath.Join(prefix, "etc", "apt", "trusted.gpg.d")
	if fi, err := os.Stat(shareKeyring); err == nil && fi.IsDir() {
		_ = os.MkdirAll(trustedDir, 0o755)
		seen := make(map[string]bool)
		candidates := make([]string, 0, len(termuxAptKeyringFiles)+4)
		for _, k := range termuxAptKeyringFiles {
			seen[k] = true
			candidates = append(candidates, k)
		}
		if entries, err := os.ReadDir(trustedDir); err == nil {
			for _, e := range entries {
				name := e.Name()
				if strings.HasSuffix(name, ".gpg") && !seen[name] {
					if _, err := os.Stat(filepath.Join(shareKeyring, name)); err == nil {
						candidates = append(candidates, name)
					}
				}
			}
		}
		for _, name := range candidates {
			src := filepath.Join(shareKeyring, name)
			sfi, err := os.Stat(src)
			if err != nil || sfi.Size() == 0 {
				continue
			}
			dst := filepath.Join(trustedDir, name)
			curTarget, linkErr := os.Readlink(dst)
			dfi, statErr := os.Stat(dst)
			valid := statErr == nil && dfi.Mode().IsRegular() && dfi.Size() > 0 && (linkErr != nil || curTarget == src)
			if !valid {
				_ = os.Remove(dst)
				if err := os.Symlink(src, dst); err != nil {
					if copyErr := copySmallFile(src, dst); copyErr == nil {
						stats.keyringsRestored++
					}
				} else {
					stats.keyringsRestored++
				}
			}
		}
	}

	// 3. Rewrite var/lib/dpkg/alternatives/* DBs & re-link broken/auto groups
	fixedFiles, relinked := repairAlternativesInPrefix(prefix, home, thisPkg)
	stats.alternativesFixed = fixedFiles
	stats.alternativesLinks = relinked

	// 4. Rewrite Termux/foreign shebangs & prefix paths in var/lib/dpkg/info maintainer scripts
	stats.maintainerScriptsFixed = repairMaintainerScriptsInPrefix(prefix, home, thisPkg)

	// 5. Rewrite fallback paths in $PREFIX/bin scripts & align libtermux-exec-ld-preload.so
	stats.binScriptsFixed, stats.termuxExecPreloadSync = repairBinScriptsAndTermuxExecInPrefix(prefix, home, thisPkg)

	if j != nil && (stats.symlinksFixed > 0 || stats.keyringsRestored > 0 || stats.alternativesFixed > 0 || stats.alternativesLinks > 0 || stats.maintainerScriptsFixed > 0 || stats.binScriptsFixed > 0 || stats.termuxExecPreloadSync) {
		j.logf("Preflight repaired prefix: symlinks=%d, keyrings=%d, alternatives=%d (links=%d), maintainer_scripts=%d, bin_scripts=%d, exec_preload=%v",
			stats.symlinksFixed, stats.keyringsRestored, stats.alternativesFixed, stats.alternativesLinks,
			stats.maintainerScriptsFixed, stats.binScriptsFixed, stats.termuxExecPreloadSync)
	}
	return stats
}

func repairAlternativesInPrefix(prefix, home, thisPkg string) (int, int) {
	altDbDir := filepath.Join(prefix, "var", "lib", "dpkg", "alternatives")
	entries, err := os.ReadDir(altDbDir)
	if err != nil {
		return 0, 0
	}
	etcAltDir := filepath.Join(prefix, "etc", "alternatives")
	_ = os.MkdirAll(etcAltDir, 0o755)
	cleanPrefix := strings.TrimRight(prefix, "/")
	cleanHome := strings.TrimRight(home, "/")

	rewritten := 0
	relinked := 0

	for _, e := range entries {
		name := e.Name()
		if e.IsDir() || e.Type()&os.ModeSymlink != 0 || strings.HasPrefix(name, ".") || strings.HasSuffix(name, ".tmp") {
			continue
		}
		dbPath := filepath.Join(altDbDir, name)
		rawBytes, err := os.ReadFile(dbPath)
		if err != nil {
			continue
		}
		raw := string(rawBytes)
		norm := strings.ReplaceAll(raw, "\r\n", "\n")
		lines := strings.Split(norm, "\n")
		if len(lines) < 2 {
			continue
		}
		mode := strings.TrimSpace(lines[0])
		if mode != "auto" && mode != "manual" {
			continue
		}
		masterLink := rewriteTermuxTarget(strings.TrimSpace(lines[1]), cleanPrefix, cleanHome, thisPkg)
		if masterLink == "" {
			continue
		}

		type slaveDef struct{ name, link string }
		type optDef struct {
			path   string
			prio   int
			slaves []string
		}

		var slaves []slaveDef
		idx := 2
		for idx < len(lines) {
			if lines[idx] == "" {
				idx++
				break
			}
			sName := strings.TrimSpace(lines[idx])
			idx++
			if idx >= len(lines) {
				break
			}
			sLink := rewriteTermuxTarget(strings.TrimSpace(lines[idx]), cleanPrefix, cleanHome, thisPkg)
			idx++
			slaves = append(slaves, slaveDef{name: sName, link: sLink})
		}

		var opts []optDef
		for idx < len(lines) {
			optLine := strings.TrimSpace(lines[idx])
			if optLine == "" {
				idx++
				continue
			}
			optPath := rewriteTermuxTarget(optLine, cleanPrefix, cleanHome, thisPkg)
			idx++
			if idx >= len(lines) {
				break
			}
			prio, _ := strconv.Atoi(strings.TrimSpace(lines[idx]))
			idx++
			slaveTargets := make([]string, len(slaves))
			for s := range slaves {
				if idx < len(lines) {
					st := strings.TrimSpace(lines[idx])
					if st != "" {
						slaveTargets[s] = rewriteTermuxTarget(st, cleanPrefix, cleanHome, thisPkg)
					}
					idx++
				}
			}
			opts = append(opts, optDef{path: optPath, prio: prio, slaves: slaveTargets})
		}

		var out strings.Builder
		out.WriteString(mode + "\n" + masterLink + "\n")
		for _, s := range slaves {
			out.WriteString(s.name + "\n" + s.link + "\n")
		}
		out.WriteByte('\n')
		for _, o := range opts {
			fmt.Fprintf(&out, "%s\n%d\n", o.path, o.prio)
			for _, st := range o.slaves {
				out.WriteString(st + "\n")
			}
		}
		out.WriteByte('\n')
		rebuilt := out.String()
		if rebuilt != raw {
			tmp := dbPath + ".tmp"
			if err := os.WriteFile(tmp, []byte(rebuilt), 0o644); err == nil {
				if os.Rename(tmp, dbPath) == nil {
					rewritten++
				} else {
					_ = os.Remove(tmp)
				}
			}
		}

		if len(opts) == 0 {
			continue
		}
		etcGroup := filepath.Join(etcAltDir, name)
		var chosen *optDef
		if mode == "manual" {
			if cur, err := os.Readlink(etcGroup); err == nil {
				rw := rewriteTermuxTarget(cur, cleanPrefix, cleanHome, thisPkg)
				for i := range opts {
					if opts[i].path == rw {
						if _, err := os.Stat(opts[i].path); err == nil {
							chosen = &opts[i]
							break
						}
					}
				}
			}
		}
		if chosen == nil {
			for i := range opts {
				if _, err := os.Stat(opts[i].path); err != nil {
					continue
				}
				if chosen == nil || opts[i].prio > chosen.prio {
					chosen = &opts[i]
				}
			}
		}
		if chosen == nil {
			continue
		}
		if cur, err := os.Readlink(etcGroup); err != nil || cur != chosen.path {
			_ = os.Remove(etcGroup)
			if os.Symlink(chosen.path, etcGroup) == nil {
				relinked++
			}
		}
		if isUnderDir(masterLink, cleanPrefix) || (cleanHome != "" && isUnderDir(masterLink, cleanHome)) {
			if cur, err := os.Readlink(masterLink); err != nil || cur != etcGroup {
				if _, stErr := os.Lstat(masterLink); os.IsNotExist(stErr) || stErr == nil && err == nil {
					_ = os.MkdirAll(filepath.Dir(masterLink), 0o755)
					_ = os.Remove(masterLink)
					if os.Symlink(etcGroup, masterLink) == nil {
						relinked++
					}
				}
			}
		}
		for i, s := range slaves {
			st := chosen.slaves[i]
			if st == "" {
				continue
			}
			if _, err := os.Stat(st); err != nil {
				continue
			}
			etcSlave := filepath.Join(etcAltDir, s.name)
			if cur, err := os.Readlink(etcSlave); err != nil || cur != st {
				_ = os.Remove(etcSlave)
				if os.Symlink(st, etcSlave) == nil {
					relinked++
				}
			}
			if isUnderDir(s.link, cleanPrefix) || (cleanHome != "" && isUnderDir(s.link, cleanHome)) {
				if cur, err := os.Readlink(s.link); err != nil || cur != etcSlave {
					_ = os.MkdirAll(filepath.Dir(s.link), 0o755)
					_ = os.Remove(s.link)
					if os.Symlink(etcSlave, s.link) == nil {
						relinked++
					}
				}
			}
		}
	}
	return rewritten, relinked
}

// isNpmBrokenInPrefix checks whether npm is present in prefix yet missing cache modules removed in old bootstrap archives.
func isNpmBrokenInPrefix(prefix string) bool {
	if prefix == "" {
		return false
	}
	pkgJSON := filepath.Join(prefix, "lib", "node_modules", "npm", "package.json")
	npmBin := filepath.Join(prefix, "bin", "npm")
	if _, err := os.Stat(pkgJSON); err != nil {
		if _, bErr := os.Lstat(npmBin); bErr != nil {
			return false
		}
	}
	mfhPolicy := filepath.Join(prefix, "lib", "node_modules", "npm", "node_modules", "make-fetch-happen", "lib", "cache", "policy.js")
	if _, err := os.Stat(mfhPolicy); err != nil {
		return true
	}
	undiciCache := filepath.Join(prefix, "lib", "node_modules", "npm", "node_modules", "undici", "lib", "web", "cache", "cache.js")
	if _, err := os.Stat(undiciCache); err != nil {
		return true
	}
	return false
}

func copySmallFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, in)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	return closeErr
}

var (
	maintainerScriptSuffixes = []string{".postinst", ".preinst", ".prerm", ".postrm", ".triggers", ".config"}
	maintainerExecSuffixes   = []string{".postinst", ".preinst", ".prerm", ".postrm", ".config"}
	dpkgNonScriptSuffixes    = []string{".list", ".md5sums", ".conffiles", ".shlibs", ".symbols", ".clilibs", ".backup"}
)

func hasAnySuffix(name string, suffixes []string) bool {
	for _, s := range suffixes {
		if strings.HasSuffix(name, s) {
			return true
		}
	}
	return false
}

func isAsciiIdentOrPathChar(b byte) bool {
	return (b >= 'a' && b <= 'z') ||
		(b >= 'A' && b <= 'Z') ||
		(b >= '0' && b <= '9') ||
		b == '_'
}

func startsWithPathBoundary(s, pathPrefix string) bool {
	if pathPrefix == "" || !strings.HasPrefix(s, pathPrefix) {
		return false
	}
	if len(s) == len(pathPrefix) {
		return true
	}
	next := s[len(pathPrefix)]
	return next == '/' || (!isAsciiIdentOrPathChar(next) && next != '-' && next != '.')
}

func replaceExactPathPrefix(input, oldPrefix, newPrefix, cleanPrefix, cleanHome, filesRoot string) string {
	if oldPrefix == "" || newPrefix == "" || oldPrefix == newPrefix || !strings.Contains(input, oldPrefix) {
		return input
	}
	hostTmpUnderAncestor := cleanPrefix != "" && isUnderDir(cleanPrefix, oldPrefix)
	var b strings.Builder
	b.Grow(len(input))
	i := 0
	for i < len(input) {
		idx := strings.Index(input[i:], oldPrefix)
		if idx < 0 {
			b.WriteString(input[i:])
			break
		}
		absIdx := i + idx
		endIdx := absIdx + len(oldPrefix)

		prevOK := true
		if absIdx > 0 {
			prev := input[absIdx-1]
			if isAsciiIdentOrPathChar(prev) || prev == '/' || prev == '.' {
				prevOK = false
			}
		}
		nextOK := true
		if endIdx < len(input) {
			next := input[endIdx]
			if next != '/' && (isAsciiIdentOrPathChar(next) || next == '-' || next == '.') {
				nextOK = false
			}
		}

		restAtMatch := input[absIdx:]
		alreadyTarget := startsWithPathBoundary(restAtMatch, cleanPrefix) ||
			startsWithPathBoundary(restAtMatch, cleanHome) ||
			startsWithPathBoundary(restAtMatch, filesRoot) ||
			(hostTmpUnderAncestor && startsWithPathBoundary(restAtMatch, oldPrefix+"/tmp"))

		if prevOK && nextOK && !alreadyTarget {
			b.WriteString(input[i:absIdx])
			b.WriteString(newPrefix)
		} else {
			b.WriteString(input[i:endIdx])
		}
		i = endIdx
	}
	return b.String()
}

func rewriteScriptTextPrefixes(text, prefix, home, thisPkg string) string {
	if text == "" || prefix == "" {
		return text
	}
	cleanPrefix := strings.TrimRight(prefix, "/")
	cleanHome := strings.TrimRight(home, "/")
	filesRoot := filepath.Dir(cleanPrefix)

	var foreignPkgs []string
	if thisPkg != "com.termux" {
		foreignPkgs = append(foreignPkgs, "com.termux")
	}
	if thisPkg != "" && thisPkg != "ai.antigem" {
		foreignPkgs = append(foreignPkgs, "ai.antigem")
	}

	out := text
	for _, fpkg := range foreignPkgs {
		for _, base := range []string{"/data/data/" + fpkg, "/data/user/0/" + fpkg} {
			out = replaceExactPathPrefix(out, base+"/files/usr", cleanPrefix, cleanPrefix, cleanHome, filesRoot)
			if cleanHome != "" {
				out = replaceExactPathPrefix(out, base+"/files/home", cleanHome, cleanPrefix, cleanHome, filesRoot)
			}
			if filesRoot != "" && filesRoot != "/" && filesRoot != "." {
				out = replaceExactPathPrefix(out, base+"/files", filesRoot, cleanPrefix, cleanHome, filesRoot)
			}
		}
	}
	return out
}

func isRegularExecutableFile(path string) bool {
	if path == "" {
		return false
	}
	fi, err := os.Stat(path)
	return err == nil && !fi.IsDir() && fi.Mode().Perm()&0o111 != 0
}

func rewritePrefixScriptContent(raw, prefix, home, thisPkg string) string {
	if raw == "" || prefix == "" {
		return raw
	}
	cleanPrefix := strings.TrimRight(prefix, "/")
	cleanHome := strings.TrimRight(home, "/")

	nl := strings.IndexByte(raw, '\n')
	var firstLine, rest string
	if nl < 0 {
		firstLine = raw
	} else {
		firstLine = raw[:nl]
		rest = raw[nl:]
	}

	if !strings.HasPrefix(firstLine, "#!") {
		return rewriteScriptTextPrefixes(raw, cleanPrefix, cleanHome, thisPkg)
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
		candidate := rewriteTermuxTarget(interp, cleanPrefix, cleanHome, thisPkg)
		if isRegularExecutableFile(candidate) {
			resolved = candidate
		} else if candidate != interp || isUnderDir(candidate, cleanPrefix) {
			base := filepath.Base(candidate)
			alt := ""
			if base != "" && base != "." && base != "/" {
				alt = filepath.Join(cleanPrefix, "bin", base)
			}
			prefixSh := filepath.Join(cleanPrefix, "bin", "sh")
			switch {
			case isRegularExecutableFile(alt):
				resolved = alt
			case isRegularExecutableFile(prefixSh):
				resolved = prefixSh
			default:
				resolved = "/system/bin/sh"
			}
		}
	}

	rewrittenArgs := rewriteScriptTextPrefixes(args, cleanPrefix, cleanHome, thisPkg)
	rewrittenRest := rewriteScriptTextPrefixes(rest, cleanPrefix, cleanHome, thisPkg)
	return "#!" + leadingWS + resolved + rewrittenArgs + cr + rewrittenRest
}

func writeFileAtomicWithPerm(path, content string, perm os.FileMode) error {
	if perm == 0 {
		perm = 0o644
	}
	dir := filepath.Dir(path)
	tmp := filepath.Join(dir, "."+filepath.Base(path)+".aura-tmp")
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, perm)
	if err != nil {
		return err
	}
	_, wErr := f.WriteString(content)
	cErr := f.Close()
	if wErr != nil {
		_ = os.Remove(tmp)
		return wErr
	}
	if cErr != nil {
		_ = os.Remove(tmp)
		return cErr
	}
	_ = os.Chmod(tmp, perm)
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func isBinaryContent(data []byte) bool {
	if len(data) >= 4 && data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F' {
		return true
	}
	limit := len(data)
	if limit > 512 {
		limit = 512
	}
	for i := 0; i < limit; i++ {
		if data[i] == 0 {
			return true
		}
	}
	return false
}

// repairMaintainerScriptsInPrefix rewrites Termux/foreign shebangs and script body paths under $PREFIX/var/lib/dpkg/info/.
func repairMaintainerScriptsInPrefix(prefix, home, thisPkg string) int {
	if prefix == "" {
		return 0
	}
	infoDir := filepath.Join(prefix, "var", "lib", "dpkg", "info")
	entries, err := os.ReadDir(infoDir)
	if err != nil {
		return 0
	}
	fixed := 0
	for _, entry := range entries {
		name := entry.Name()
		if hasAnySuffix(name, dpkgNonScriptSuffixes) {
			continue
		}
		p := filepath.Join(infoDir, name)
		fi, err := os.Lstat(p)
		if err != nil || !fi.Mode().IsRegular() || fi.Size() == 0 || fi.Size() > 1024*1024 {
			continue
		}
		isKnownScript := hasAnySuffix(name, maintainerScriptSuffixes)
		data, err := os.ReadFile(p)
		if err != nil || len(data) == 0 || isBinaryContent(data) {
			continue
		}
		raw := string(data)
		hasShebang := strings.HasPrefix(raw, "#!")
		if !isKnownScript && !hasShebang {
			continue
		}
		rewritten := rewritePrefixScriptContent(raw, prefix, home, thisPkg)
		perm := fi.Mode().Perm()
		if perm == 0 {
			perm = 0o644
		}
		needsExec := hasAnySuffix(name, maintainerExecSuffixes) || hasShebang
		targetPerm := perm
		if needsExec && perm&0o100 == 0 {
			targetPerm = perm | 0o755
		}
		if rewritten != raw {
			if writeFileAtomicWithPerm(p, rewritten, targetPerm) == nil {
				fixed++
			}
		} else if targetPerm != perm {
			if os.Chmod(p, targetPerm) == nil {
				fixed++
			}
		}
	}
	return fixed
}

// repairBinScriptsAndTermuxExecInPrefix rewrites hardcoded Termux prefixes in $PREFIX/bin scripts and syncs libtermux-exec-ld-preload.so on SDK >= 29.
func repairBinScriptsAndTermuxExecInPrefix(prefix, home, thisPkg string) (int, bool) {
	if prefix == "" {
		return 0, false
	}
	fixed := 0
	binDir := filepath.Join(prefix, "bin")
	if entries, err := os.ReadDir(binDir); err == nil {
		for _, entry := range entries {
			p := filepath.Join(binDir, entry.Name())
			fi, err := os.Lstat(p)
			if err != nil || !fi.Mode().IsRegular() || fi.Size() == 0 || fi.Size() > 512*1024 {
				continue
			}
			data, err := os.ReadFile(p)
			if err != nil || len(data) == 0 || isBinaryContent(data) {
				continue
			}
			raw := string(data)
			rewritten := rewritePrefixScriptContent(raw, prefix, home, thisPkg)
			if rewritten != raw {
				perm := fi.Mode().Perm()
				if strings.HasPrefix(rewritten, "#!") && perm&0o100 == 0 {
					perm |= 0o755
				}
				if writeFileAtomicWithPerm(p, rewritten, perm) == nil {
					fixed++
				}
			}
		}
	}

	preloadSynced := false
	libDir := filepath.Join(prefix, "lib")
	linker := filepath.Join(libDir, "libtermux-exec-linker-ld-preload.so")
	direct := filepath.Join(libDir, "libtermux-exec-direct-ld-preload.so")
	target := filepath.Join(libDir, "libtermux-exec-ld-preload.so")

	sdk, _ := strconv.Atoi(strings.TrimSpace(os.Getenv("ANDROID__BUILD_VERSION_SDK")))
	if sdk >= 29 {
		if linkerBytes, lErr := os.ReadFile(linker); lErr == nil && len(linkerBytes) > 0 {
			targetBytes, tErr := os.ReadFile(target)
			directBytes, dErr := os.ReadFile(direct)
			shouldSync := tErr != nil || len(targetBytes) == 0 ||
				(dErr == nil && string(targetBytes) == string(directBytes) && string(targetBytes) != string(linkerBytes))
			if shouldSync {
				if writeFileAtomicWithPerm(target, string(linkerBytes), 0o644) == nil {
					preloadSynced = true
				}
			}
		}
	} else if _, tErr := os.Stat(target); tErr != nil {
		if directBytes, dErr := os.ReadFile(direct); dErr == nil && len(directBytes) > 0 {
			if writeFileAtomicWithPerm(target, string(directBytes), 0o644) == nil {
				preloadSynced = true
			}
		}
	}
	return fixed, preloadSynced
}
