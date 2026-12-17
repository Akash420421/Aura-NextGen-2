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
	symlinksFixed     int
	keyringsRestored  int
	alternativesFixed int
	alternativesLinks int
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

	if j != nil && (stats.symlinksFixed > 0 || stats.keyringsRestored > 0 || stats.alternativesFixed > 0 || stats.alternativesLinks > 0) {
		j.logf("Preflight repaired prefix: symlinks=%d, keyrings=%d, alternatives=%d (links=%d)",
			stats.symlinksFixed, stats.keyringsRestored, stats.alternativesFixed, stats.alternativesLinks)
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
