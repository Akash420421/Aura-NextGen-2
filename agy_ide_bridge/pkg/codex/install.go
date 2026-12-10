package codex

import (
	"archive/tar"
	"bufio"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"gemini-server/pkg/androiddns"
)

// Installing Codex from the app:
//   - Everywhere on Linux / proot Ubuntu / Android Termux: resolves the latest release tag via GitHub's
//     non-API web redirect (avoiding unauthenticated api.github.com 403 rate limits, with a verified fallback tag)
//     and installs the official static Linux musl tarball into ~/.local/bin/codex. A copy managed by Codex's own
//     installer (a link into ~/.codex/packages) is updated with `codex update` instead.

var (
	latestWebReleaseURL    = "https://github.com/openai/codex/releases/latest"
	releaseDownloadBaseURL = "https://github.com/openai/codex/releases/download"
	fallbackCodexTag       = "rust-v0.175.0"
)

// installJob is the one install / update that can run at a time; the app polls it.
type installJob struct {
	mu       sync.Mutex
	Kind     string
	Running  bool
	ExitCode *int
	Log      strings.Builder
	Started  time.Time
}

func (j *installJob) logf(format string, a ...interface{}) {
	if j == nil {
		return
	}
	j.mu.Lock()
	defer j.mu.Unlock()
	fmt.Fprintf(&j.Log, format+"\n", a...)
}

func jobLogf(j *installJob, format string, a ...interface{}) {
	if j != nil {
		j.logf(format, a...)
	}
}

func (j *installJob) snapshot() map[string]interface{} {
	j.mu.Lock()
	defer j.mu.Unlock()
	return map[string]interface{}{"kind": j.Kind, "running": j.Running, "exit_code": j.ExitCode, "log": j.Log.String(), "started": j.Started}
}

func (m *Manager) install(ctx context.Context, j *installJob, update bool) error {
	if update {
		if bin, err := m.ResolveBinary(); err == nil {
			if real, err := filepath.EvalSymlinks(bin); err == nil && strings.Contains(real, filepath.Join(".codex", "packages")) {
				if err := m.runLogged(ctx, j, bin, "update"); err != nil {
					return err
				}
				m.afterInstall(j)
				m.ensureHostAfterUpdate(ctx, j, bin)
				return nil
			}
		}
	}
	return m.installRelease(ctx, j, update)
}

// runLogged runs a command and copies its output into the job log line by line.
func (m *Manager) runLogged(ctx context.Context, j *installJob, bin string, args ...string) error {
	j.logf("$ %s %s", filepath.Base(bin), strings.Join(args, " "))
	cmd := m.command(ctx, bin, args...)
	cmd.Env = append(cmd.Env, "DEBIAN_FRONTEND=noninteractive")
	out, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return err
	}
	sc := bufio.NewScanner(out)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		j.logf("%s", sc.Text())
	}
	if err := cmd.Wait(); err != nil {
		return fmt.Errorf("%s failed: %w", filepath.Base(bin), err)
	}
	return nil
}

func (m *Manager) installTermuxPackage(ctx context.Context, j *installJob) error {
	prefix := m.termuxPrefix()
	pkgScript := filepath.Join(prefix, "bin", "pkg")
	bashBin := filepath.Join(prefix, "bin", "bash")
	if _, err := os.Stat(pkgScript); err == nil {
		// Run `pkg` through bash explicitly: inside non-com.termux app sandboxes pkg's #! may point to /data/data/com.termux/...
		if _, err := os.Stat(bashBin); err == nil {
			return m.runLogged(ctx, j, bashBin, pkgScript, "install", "-y", "codex")
		}
		return m.runLogged(ctx, j, pkgScript, "install", "-y", "codex")
	}
	aptBin := filepath.Join(prefix, "bin", "apt-get")
	if err := m.runLogged(ctx, j, aptBin, "update"); err != nil {
		return err
	}
	return m.runLogged(ctx, j, aptBin, "install", "-y", "codex")
}

// afterInstall forgets the cached version and restarts a running app-server on its next use.
func (m *Manager) afterInstall(j *installJob) {
	m.verMu.Lock()
	m.version = ""
	m.verMu.Unlock()
	if bin, err := m.ResolveBinary(); err == nil {
		if v := m.Version(bin); v != "" {
			j.logf("Codex %s at %s", v, bin)
		}
	}
	if m.Running() {
		j.logf("Restarting the Codex server…")
		m.Stop()
	}
}

func releaseTarget() (string, error) {
	switch runtime.GOARCH {
	case "arm64":
		return "aarch64-unknown-linux-musl", nil
	case "amd64":
		return "x86_64-unknown-linux-musl", nil
	}
	return "", fmt.Errorf("Codex has no Linux build for %s", runtime.GOARCH)
}

// resolveLatestTag resolves the latest Codex release tag via GitHub's web redirect without calling the
// rate-limited api.github.com JSON endpoint. Falls back to the cached tag or verified fallbackCodexTag on error/403.
func (m *Manager) resolveLatestTag(ctx context.Context, j *installJob) string {
	noRedirectClient := androiddns.NewIPv4FirstHTTPClient(20 * time.Second)
	noRedirectClient.CheckRedirect = func(_ *http.Request, _ []*http.Request) error {
		return http.ErrUseLastResponse
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, latestWebReleaseURL, nil)
	if err == nil {
		req.Header.Set("User-Agent", "Aura-AI-Codex-Installer/1.0")
		if resp, derr := noRedirectClient.Do(req); derr == nil {
			loc := resp.Header.Get("Location")
			resp.Body.Close()
			if idx := strings.LastIndex(loc, "/tag/"); idx >= 0 {
				tag := loc[idx+len("/tag/"):]
				if cut := strings.IndexAny(tag, "?#/"); cut >= 0 {
					tag = tag[:cut]
				}
				tag = strings.TrimSpace(tag)
				if tag != "" {
					jobLogf(j, "Resolved release tag: %s", tag)
					m.saveCachedReleaseTag(tag)
					return tag
				}
			}
		}
	}
	if cached := m.loadCachedReleaseTag(); cached != "" {
		jobLogf(j, "Release lookup unavailable; using cached tag %s", cached)
		return cached
	}
	jobLogf(j, "Release lookup unavailable; using verified fallback release %s", fallbackCodexTag)
	return fallbackCodexTag
}

func (m *Manager) latestTagCachePath() string {
	if m.HomeDir == "" {
		return ""
	}
	return filepath.Join(m.HomeDir, ".codex", ".latest_tag")
}

func (m *Manager) saveCachedReleaseTag(tag string) {
	p := m.latestTagCachePath()
	if p == "" || tag == "" {
		return
	}
	_ = os.MkdirAll(filepath.Dir(p), 0755)
	_ = os.WriteFile(p, []byte(tag+"\n"), 0644)
}

func (m *Manager) loadCachedReleaseTag() string {
	p := m.latestTagCachePath()
	if p == "" {
		return ""
	}
	raw, err := os.ReadFile(p)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(raw))
}

func fetchOptionalSha256(ctx context.Context, client *http.Client, shaURL string) string {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, shaURL, nil)
	if err != nil {
		return ""
	}
	req.Header.Set("User-Agent", "Aura-AI-Codex-Installer/1.0")
	resp, err := client.Do(req)
	if err != nil {
		return ""
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return ""
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if err != nil {
		return ""
	}
	fields := strings.Fields(string(raw))
	if len(fields) == 0 || len(fields[0]) != 64 {
		return ""
	}
	return strings.ToLower(fields[0])
}

func (m *Manager) ensureHostAfterUpdate(ctx context.Context, j *installJob, bin string) {
	realBin := realBinaryPath(bin)
	hostDir := filepath.Dir(realBin)
	if isExecutableFile(filepath.Join(hostDir, "codex-code-mode-host")) {
		m.ensurePrefixHostSymlink(hostDir)
		return
	}
	target, err := releaseTarget()
	if err != nil {
		jobLogf(j, "Warning: Code Mode host skipped: %v", err)
		return
	}
	tag := tagForVersion(m.Version(bin))
	if tag == "" {
		tag = m.resolveLatestTag(ctx, j)
	}
	dlClient := androiddns.NewIPv4FirstHTTPClient(10 * time.Minute)
	if err := m.installCodeModeHost(ctx, dlClient, j, tag, target, hostDir); err != nil {
		jobLogf(j, "Warning: Code Mode host install failed: %v", err)
	}
}

func tagForVersion(ver string) string {
	v := strings.TrimSpace(ver)
	if fields := strings.Fields(v); len(fields) > 0 {
		v = fields[0]
	}
	v = strings.TrimPrefix(v, "rust-v")
	v = strings.TrimPrefix(v, "v")
	if v == "" || strings.ContainsAny(v, " \t/\\") {
		return ""
	}
	return "rust-v" + v
}

func (m *Manager) ensurePrefixHostSymlink(hostDir string) {
	hostPath := filepath.Join(hostDir, "codex-code-mode-host")
	if !isExecutableFile(hostPath) {
		return
	}
	prefix := m.termuxPrefix()
	if prefix == "" {
		return
	}
	prefixBin := filepath.Join(prefix, "bin")
	if filepath.Clean(hostDir) == filepath.Clean(prefixBin) {
		return
	}
	if fi, serr := os.Stat(prefixBin); serr == nil && fi.IsDir() {
		linkPath := filepath.Join(prefixBin, "codex-code-mode-host")
		if lfi, lerr := os.Lstat(linkPath); lerr == nil && lfi.Mode()&os.ModeSymlink == 0 {
			// Do not clobber a non-symlink native binary unless $PREFIX/bin/codex is absent or symlinked into hostDir.
			codexPrefixPath := filepath.Join(prefixBin, "codex")
			if cfi, cerr := os.Lstat(codexPrefixPath); cerr == nil && cfi.Mode()&os.ModeSymlink == 0 {
				return
			}
		}
		_ = os.Remove(linkPath)
		_ = os.Symlink(hostPath, linkPath)
	}
}

func (m *Manager) installCodeModeHost(ctx context.Context, dlClient *http.Client, j *installJob, tag, target, destDir string) error {
	if target == "" {
		var err error
		target, err = releaseTarget()
		if err != nil {
			return err
		}
	}
	if tag == "" {
		tag = m.resolveLatestTag(ctx, j)
	}
	if dlClient == nil {
		dlClient = androiddns.NewIPv4FirstHTTPClient(10 * time.Minute)
	}
	if err := os.MkdirAll(destDir, 0755); err != nil {
		return err
	}
	hostURL := strings.TrimRight(releaseDownloadBaseURL, "/") + "/" + tag + "/codex-code-mode-host-" + target + ".tar.gz"
	hostSha := fetchOptionalSha256(ctx, dlClient, hostURL+".sha256")
	jobLogf(j, "Downloading Code Mode host %s", hostURL)
	if err := m.downloadAndExtractRelease(ctx, dlClient, j, hostURL, hostSha, target, destDir, false); err != nil {
		return err
	}
	m.ensurePrefixHostSymlink(destDir)
	return nil
}

func (m *Manager) installRelease(ctx context.Context, j *installJob, update bool) error {
	target, err := releaseTarget()
	if err != nil {
		return err
	}
	jobLogf(j, "Platform: %s", target)

	tag := m.resolveLatestTag(ctx, j)
	version := strings.TrimPrefix(tag, "rust-v")
	jobLogf(j, "Target version: %s", version)

	dlClient := androiddns.NewIPv4FirstHTTPClient(15 * time.Minute)

	if update {
		if bin, err := m.ResolveBinary(); err == nil {
			if cur := m.Version(bin); cur == version {
				hostDir := filepath.Dir(realBinaryPath(bin))
				if !isExecutableFile(filepath.Join(hostDir, "codex-code-mode-host")) {
					if herr := m.installCodeModeHost(ctx, dlClient, j, tag, target, hostDir); herr != nil {
						jobLogf(j, "Warning: Code Mode host install failed: %v", herr)
					} else {
						m.afterInstall(j)
					}
				} else {
					m.ensurePrefixHostSymlink(hostDir)
				}
				jobLogf(j, "Codex %s is already the latest version.", cur)
				return nil
			} else if cur != "" {
				jobLogf(j, "Installed: %s", cur)
			}
		}
	}

	name := "codex-" + target + ".tar.gz"
	url := strings.TrimRight(releaseDownloadBaseURL, "/") + "/" + tag + "/" + name
	expectedSha := fetchOptionalSha256(ctx, dlClient, url+".sha256")

	destDir := filepath.Join(m.HomeDir, ".local", "bin")
	if err := os.MkdirAll(destDir, 0755); err != nil {
		return err
	}

	var dlErr error
	for attempt := 1; attempt <= 2; attempt++ {
		if attempt > 1 {
			jobLogf(j, "Retrying direct download (attempt %d/2)…", attempt)
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(2 * time.Second):
			}
		}
		jobLogf(j, "Downloading %s", url)
		dlErr = m.downloadAndExtractRelease(ctx, dlClient, j, url, expectedSha, target, destDir, true)
		if dlErr == nil {
			break
		}
	}
	if dlErr != nil {
		jobLogf(j, "Manual command: curl -L -o codex.tar.gz %s && tar -xzf codex.tar.gz", url)
		return fmt.Errorf("%w (pass --codex-bin or run: curl -L -o codex.tar.gz %s)", dlErr, url)
	}

	m.verMu.Lock()
	m.version = ""
	m.verMu.Unlock()
	dest := filepath.Join(destDir, "codex")
	if v := m.Version(dest); v == "" {
		return fmt.Errorf("installed %s, but it does not start on this device", dest)
	}
	if prefix := m.termuxPrefix(); prefix != "" {
		prefixBin := filepath.Join(prefix, "bin")
		if fi, serr := os.Stat(prefixBin); serr == nil && fi.IsDir() {
			linkPath := filepath.Join(prefixBin, "codex")
			_ = os.Remove(linkPath)
			_ = os.Symlink(dest, linkPath)
		}
	}
	if herr := m.installCodeModeHost(ctx, dlClient, j, tag, target, destDir); herr != nil {
		jobLogf(j, "Warning: Code Mode host install failed: %v", herr)
	}
	m.afterInstall(j)
	return nil
}

func (m *Manager) downloadAndExtractRelease(
	ctx context.Context,
	client *http.Client,
	j *installJob,
	url, wantSha, target, destDir string,
	requireMain bool,
) error {
	dlReq, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return err
	}
	dlReq.Header.Set("User-Agent", "Aura-AI-Codex-Installer/1.0")
	dl, err := client.Do(dlReq)
	if err != nil {
		return err
	}
	defer dl.Body.Close()
	if dl.StatusCode != http.StatusOK {
		return fmt.Errorf("download: HTTP %d", dl.StatusCode)
	}
	tgz, err := os.CreateTemp(destDir, ".codex-download-*.tgz")
	if err != nil {
		return err
	}
	defer os.Remove(tgz.Name())
	defer tgz.Close()
	h := sha256.New()
	var done int64
	total := dl.ContentLength
	buf := make([]byte, 256<<10)
	lastReport := time.Now()
	for {
		n, rerr := dl.Body.Read(buf)
		if n > 0 {
			if _, werr := tgz.Write(buf[:n]); werr != nil {
				return werr
			}
			h.Write(buf[:n])
			done += int64(n)
			if time.Since(lastReport) > 2*time.Second {
				lastReport = time.Now()
				if total > 0 {
					jobLogf(j, "  %d / %d MB", done>>20, total>>20)
				} else {
					jobLogf(j, "  %d MB", done>>20)
				}
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return fmt.Errorf("download: %w", rerr)
		}
	}
	jobLogf(j, "Downloaded %d MB", done>>20)
	if wantSha != "" {
		if got := hex.EncodeToString(h.Sum(nil)); got != wantSha {
			return errors.New("the download does not match the release's checksum")
		}
		jobLogf(j, "Checksum OK")
	}

	if _, err := tgz.Seek(0, io.SeekStart); err != nil {
		return err
	}
	return extractCodexTarball(tgz, target, destDir, requireMain)
}

// extractCodexTarball installs `codex-<target>` as `<destDir>/codex` and preserves any companion
// executables (e.g. `codex-code-mode-host`) shipped alongside it or in companion release archives.
func extractCodexTarball(r io.Reader, target, destDir string, requireMain bool) error {
	gz, err := gzip.NewReader(r)
	if err != nil {
		return err
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	foundMain := false
	targetSuffix := "-" + target
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		if hdr.Typeflag != tar.TypeReg && hdr.Typeflag != tar.TypeRegA && hdr.Typeflag != 0 {
			continue
		}
		base := filepath.Base(hdr.Name)
		var outName string
		if base == "codex"+targetSuffix || base == "codex" {
			outName = "codex"
			foundMain = true
		} else if strings.HasPrefix(base, "codex-") || strings.HasPrefix(base, "codex_") {
			if strings.HasSuffix(base, ".sig") || strings.HasSuffix(base, ".sha256") || strings.HasSuffix(base, ".txt") || strings.HasSuffix(base, ".md") {
				continue
			}
			outName = strings.TrimSuffix(base, targetSuffix)
		} else {
			continue
		}
		dest := filepath.Join(destDir, outName)
		tmp := dest + ".new"
		f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0755)
		if err != nil {
			return err
		}
		if _, err := io.Copy(f, tr); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
		f.Close()
		// a running app-server keeps its (old, now unlinked) binary until it restarts
		if err := os.Rename(tmp, dest); err != nil {
			os.Remove(tmp)
			return err
		}
	}
	if requireMain && !foundMain {
		return errors.New("the download has no codex binary")
	}
	return nil
}

// handleInstall: GET /api/codex/cli/job; POST /api/codex/cli/{install|update}.
func (m *Manager) handleInstall(w http.ResponseWriter, r *http.Request, action string) {
	m.jobMu.Lock()
	job := m.job
	m.jobMu.Unlock()
	if r.Method == http.MethodGet {
		var snap interface{}
		if job != nil {
			snap = job.snapshot()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": snap})
		return
	}
	if r.Method != http.MethodPost || (action != "install" && action != "update") {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown cli action"})
		return
	}
	if job != nil {
		job.mu.Lock()
		running := job.Running
		job.mu.Unlock()
		if running {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "an install or update is already running"})
			return
		}
	}
	nj := &installJob{Kind: action, Running: true, Started: time.Now()}
	m.jobMu.Lock()
	m.job = nj
	m.jobMu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Minute)
		defer cancel()
		code := 0
		if err := m.install(ctx, nj, action == "update"); err != nil {
			nj.logf("Error: %v", err)
			code = 1
		}
		nj.mu.Lock()
		nj.Running = false
		nj.ExitCode = &code
		nj.mu.Unlock()
	}()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": nj.snapshot()})
}
