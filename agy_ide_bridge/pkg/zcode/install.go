package zcode

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"gemini-server/pkg/androiddns"
)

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

func (j *installJob) snapshot() map[string]interface{} {
	j.mu.Lock()
	defer j.mu.Unlock()
	return map[string]interface{}{
		"kind":      j.Kind,
		"running":   j.Running,
		"exit_code": j.ExitCode,
		"log":       j.Log.String(),
		"started":   j.Started,
	}
}

func (m *Manager) handleInstall(w http.ResponseWriter, r *http.Request, tail string) {
	if tail == "check-update" && r.Method == http.MethodGet {
		cur := strings.TrimSpace(m.Version())
		latest := ""
		client := &http.Client{Timeout: 8 * time.Second}
		checkErr := ""
		for _, pkgURL := range []string{
			"https://registry.npmjs.org/@zcode-ai/cli/latest",
			"https://registry.npmjs.org/zcode-cli/latest",
		} {
			req, reqErr := http.NewRequestWithContext(r.Context(), http.MethodGet, pkgURL, nil)
			if reqErr != nil {
				continue
			}
			resp, derr := client.Do(req)
			if derr != nil {
				checkErr = derr.Error()
				continue
			}
			if resp.StatusCode == http.StatusOK {
				var doc struct {
					Version string `json:"version"`
				}
				if json.NewDecoder(io.LimitReader(resp.Body, 256<<10)).Decode(&doc) == nil && strings.TrimSpace(doc.Version) != "" {
					latest = strings.TrimSpace(doc.Version)
					_ = resp.Body.Close()
					break
				}
			}
			_ = resp.Body.Close()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":          true,
			"current":          cur,
			"latest":           latest,
			"update_available": latest != "" && cur != "" && latest != cur,
			"error":            checkErr,
		})
		return
	}
	if tail == "job" && r.Method == http.MethodGet {
		m.jobMu.Lock()
		j := m.job
		m.jobMu.Unlock()
		if j == nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": nil})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": j.snapshot()})
		return
	}
	if (tail == "install" || tail == "update" || tail == "remove") && r.Method == http.MethodPost {
		var body struct {
			DeleteSettings bool `json:"delete_settings"`
		}
		if tail == "remove" {
			if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil && err != io.EOF {
				writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"delete_settings\"?}"})
				return
			}
		}
		m.jobMu.Lock()
		if m.job != nil && m.job.Running {
			j := m.job
			m.jobMu.Unlock()
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "a ZCode install, update, or remove job is already running", "job": j.snapshot()})
			return
		}
		j := &installJob{Kind: tail, Running: true, Started: time.Now()}
		m.job = j
		m.jobMu.Unlock()

		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
			defer cancel()
			var err error
			if tail == "remove" {
				err = m.removeRuntime(j, body.DeleteSettings)
			} else {
				err = m.installRuntime(ctx, j, tail == "update")
			}
			code := 0
			if err != nil {
				code = 1
				j.logf("ERROR: %v", err)
			}
			j.mu.Lock()
			j.Running = false
			j.ExitCode = &code
			j.mu.Unlock()
			m.broadcastState("installed", "")
		}()
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "job": j.snapshot()})
		return
	}
	writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown zcode cli endpoint"})
}

func (m *Manager) installRuntime(ctx context.Context, j *installJob, forceExtract bool) error {
	if m.android() && runtime.GOARCH != "arm64" {
		return fmt.Errorf("ZCode runtime on Android supports arm64 devices only (got %s)", runtime.GOARCH)
	}
	if prefix := m.termuxPrefix(); prefix != "" {
		androiddns.EnsureGlibcDNSAndPaths(prefix, m.HomeDir)
		if err := m.ensureTermuxNodeAndRipgrep(ctx, j, prefix); err != nil {
			return err
		}
	}
	node := m.nodeBin()
	if node == "" {
		return errors.New("Node.js 24+ is required for ZCode. Install nodejs in Termux or enable it above")
	}
	j.logf("Using Node.js %s (%s)", m.nodeVersion(node), node)

	if err := m.tryExtractStagedRuntime(j, forceExtract); err != nil {
		j.logf("Archive check: %v", err)
	}
	if _, entry, _, err := m.ResolveRuntime(); err != nil {
		return err
	} else {
		j.logf("ZCode runtime present at %s", entry)
	}
	if err := m.writeWrapperScript(); err != nil {
		j.logf("Warning writing ~/.local/bin/zcode wrapper: %v", err)
	}
	if _, err := m.ensureCredentialSecret(); err != nil {
		return fmt.Errorf("credential secret setup failed: %w", err)
	}
	m.verMu.Lock()
	m.version = ""
	m.verMu.Unlock()
	if v := m.Version(); v != "" {
		j.logf("Verified zcode %s", v)
	}
	if m.Running() {
		j.logf("Restarting ZCode app-server...")
		m.Stop()
	}
	return nil
}

func (m *Manager) removeRuntime(j *installJob, deleteSettings bool) error {
	j.logf("Stopping ZCode app-server...")
	m.Stop()
	if m.HomeDir != "" {
		for _, p := range []string{
			filepath.Join(m.shareDir(), "current"),
			filepath.Join(m.shareDir(), "current.tmp"),
			filepath.Join(m.HomeDir, ".local", "bin", "zcode"),
		} {
			if err := os.RemoveAll(p); err != nil {
				return err
			}
			j.logf("Removed %s", p)
		}
	}
	if deleteSettings {
		for _, p := range []string{
			m.providerConfigPath(),
			m.cliConfigPath(),
			m.authMetaPath(),
			m.workspaceMetaPath(),
		} {
			if err := os.Remove(p); err != nil && !os.IsNotExist(err) {
				return err
			}
			j.logf("Removed %s", p)
		}
		m.clearLocalOAuthCredentials()
		m.clearOAuthTokenCache()
		j.logf("Removed ZCode settings and provider keys.")
	} else {
		j.logf("Kept ZCode chats, settings, and provider keys (~/.zcode).")
	}
	m.verMu.Lock()
	m.version = ""
	m.verBin = ""
	m.verMu.Unlock()
	j.logf("ZCode CLI removed.")
	return nil
}

func (m *Manager) tryExtractStagedRuntime(j *installJob, force bool) error {
	if m.HomeDir == "" {
		return nil
	}
	currentEntry := filepath.Join(m.shareDir(), "current", "zcode.cjs")
	archive := filepath.Join(m.shareDir(), "zcode-runtime.tar.xz")
	if isRegularFile(currentEntry) && !force {
		return nil
	}
	if !isRegularFile(archive) {
		if isRegularFile(currentEntry) {
			if j != nil {
				j.logf("No staged update archive found; keeping existing runtime and verifying it.")
			}
			return nil
		}
		return errors.New("staged zcode-runtime.tar.xz not found")
	}
	tarBin, err := exec.LookPath("tar")
	if err != nil {
		prefix := m.termuxPrefix()
		if prefix != "" && isExecutableFile(filepath.Join(prefix, "bin", "tar")) {
			tarBin = filepath.Join(prefix, "bin", "tar")
		} else {
			return err
		}
	}
	stageDir := filepath.Join(m.shareDir(), "current.tmp")
	finalDir := filepath.Join(m.shareDir(), "current")
	_ = os.RemoveAll(stageDir)
	if err := os.MkdirAll(stageDir, 0755); err != nil {
		return err
	}
	if j != nil {
		j.logf("Unpacking bundled ZCode runtime into %s...", finalDir)
	}
	cmd := exec.Command(tarBin, "-xJf", archive, "-C", stageDir)
	if out, uerr := cmd.CombinedOutput(); uerr != nil {
		_ = os.RemoveAll(stageDir)
		return fmt.Errorf("tar unpack failed: %w (%s)", uerr, strings.TrimSpace(string(out)))
	}
	_ = os.RemoveAll(finalDir)
	return os.Rename(stageDir, finalDir)
}

func (m *Manager) writeWrapperScript() error {
	if m.HomeDir == "" {
		return nil
	}
	entry := filepath.Join(m.shareDir(), "current", "zcode.cjs")
	if !isRegularFile(entry) {
		return nil
	}
	binDir := filepath.Join(m.HomeDir, ".local", "bin")
	if err := os.MkdirAll(binDir, 0755); err != nil {
		return err
	}
	sh := "/bin/sh"
	if prefix := m.termuxPrefix(); prefix != "" && isExecutableFile(filepath.Join(prefix, "bin", "sh")) {
		sh = filepath.Join(prefix, "bin", "sh")
	}
	node := m.nodeBin()
	if node == "" {
		node = "node"
	}
	script := fmt.Sprintf("#!%s\nexport ZCODE_APP_VERSION=\"${ZCODE_APP_VERSION:-%s}\"\nexec %q %q \"$@\"\n", sh, defaultZCodeAppVersion, node, entry)
	return os.WriteFile(filepath.Join(binDir, "zcode"), []byte(script), 0755)
}

func (m *Manager) ensureTermuxNodeAndRipgrep(ctx context.Context, j *installJob, prefix string) error {
	var need []string
	if m.nodeBin() == "" {
		need = append(need, "nodejs")
	}
	if m.ripgrepBin() == "" {
		need = append(need, "ripgrep")
	}
	if len(need) == 0 {
		return nil
	}
	j.logf("Installing Termux prerequisites: %s", strings.Join(need, ", "))
	aptBin := filepath.Join(prefix, "bin", "apt-get")
	if !isExecutableFile(aptBin) {
		return errors.New("Termux apt-get not found; install Termux bootstrap first")
	}
	var caOpts []string
	certPath := filepath.Join(prefix, "etc", "tls", "cert.pem")
	if isRegularFile(certPath) {
		caOpts = []string{"-o", "Acquire::https::CaInfo=" + certPath}
	}
	updateArgs := append(append([]string{}, caOpts...), "update")
	if err := m.runLogged(ctx, j, aptBin, updateArgs...); err != nil {
		j.logf("apt-get update warning: %v", err)
	}
	installArgs := append(append([]string{}, caOpts...), "install", "-y")
	installArgs = append(installArgs, need...)
	return m.runLogged(ctx, j, aptBin, installArgs...)
}

func (m *Manager) runLogged(ctx context.Context, j *installJob, bin string, args ...string) error {
	if j != nil {
		j.logf("$ %s %s", filepath.Base(bin), strings.Join(args, " "))
	}
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.Env = append(os.Environ(), "DEBIAN_FRONTEND=noninteractive")
	out, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return err
	}
	sc := bufio.NewScanner(out)
	sc.Buffer(make([]byte, 32<<10), 256<<10)
	for sc.Scan() && j != nil {
		j.logf("%s", sc.Text())
	}
	return cmd.Wait()
}
