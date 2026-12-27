package opencode

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Reset Limit: OpenCode's free-tier quota is keyed to the local identity (its data directory: DB, OAuth credential,
// install state), not to an account. A fresh identity = a fresh data/config/state tree under
// ~/.opencode-identities/<id>/, selected with XDG_DATA_HOME / XDG_CONFIG_HOME / XDG_STATE_HOME when `opencode serve`
// starts. The old identity is never moved or deleted; the history lives in ~/.opencode-identities/identities.txt in
// the same format the reset-limit shell script uses, so both see each other's identities.

const (
	identitiesDirName = ".opencode-identities"
	identityDefault   = "default"
)

// Identity is one row of the history.
type Identity struct {
	ID        string `json:"id"`
	Created   string `json:"created"`
	Label     string `json:"label"`
	DataDir   string `json:"-"`
	ConfigDir string `json:"-"`
	Current   bool   `json:"current,omitempty"`
}

// identitiesDir is where every identity (and the history file) lives.
func (m *Manager) identitiesDir() string {
	return filepath.Join(m.HomeDir, identitiesDirName)
}

func (m *Manager) identitiesHistoryPath() string {
	return filepath.Join(m.identitiesDir(), "identities.txt")
}
func (m *Manager) identitiesCurrentPath() string { return filepath.Join(m.identitiesDir(), "current") }

// defaultDataDir is the identity the app has always used (what OpenCode uses with no overrides).
func (m *Manager) defaultDataDir() string {
	if x := os.Getenv("XDG_DATA_HOME"); x != "" {
		return filepath.Join(x, "opencode")
	}
	return filepath.Join(m.HomeDir, ".local", "share", "opencode")
}

func (m *Manager) defaultConfigDir() string {
	if x := os.Getenv("XDG_CONFIG_HOME"); x != "" {
		return filepath.Join(x, "opencode")
	}
	return filepath.Join(m.HomeDir, ".config", "opencode")
}

func (m *Manager) identityDir(id string) string { return filepath.Join(m.identitiesDir(), id) }

// currentIdentity reads the current pointer; "default" when there is none.
func (m *Manager) currentIdentity() string {
	m.idMu.Lock()
	defer m.idMu.Unlock()
	return m.currentIdentityLocked()
}

func (m *Manager) currentIdentityLocked() string {
	data, err := os.ReadFile(m.identitiesCurrentPath())
	if err != nil {
		return identityDefault
	}
	id := strings.TrimSpace(string(data))
	if id == "" {
		return identityDefault
	}
	if id != identityDefault {
		// a pointer to an identity folder that is gone falls back to the original one (never breaks startup)
		if fi, err := os.Stat(m.identityDir(id)); err != nil || !fi.IsDir() {
			return identityDefault
		}
	}
	return id
}

// identityEnv is appended to the `opencode serve` environment: a non-default identity redirects its XDG dirs.
func (m *Manager) identityEnv() []string {
	id := m.currentIdentity()
	if id == identityDefault {
		return nil
	}
	dir := m.identityDir(id)
	if fi, err := os.Stat(dir); err != nil || !fi.IsDir() {
		// the current pointer names an identity that is gone: the default one is the safe fallback
		return nil
	}
	return []string{
		"XDG_DATA_HOME=" + filepath.Join(dir, "data"),
		"XDG_CONFIG_HOME=" + filepath.Join(dir, "config"),
		"XDG_STATE_HOME=" + filepath.Join(dir, "state"),
	}
}

// readIdentities parses the history file (id, created, label, dataDir, configDir — tab separated).
func (m *Manager) readIdentities() ([]Identity, error) {
	f, err := os.Open(m.identitiesHistoryPath())
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	defer f.Close()
	var list []Identity
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := sc.Text()
		if strings.TrimSpace(line) == "" {
			continue
		}
		cols := strings.Split(line, "\t")
		if len(cols) < 5 || cols[0] == "" {
			continue
		}
		list = append(list, Identity{ID: cols[0], Created: cols[1], Label: cols[2], DataDir: cols[3], ConfigDir: cols[4]})
	}
	return list, sc.Err()
}

// writeIdentities rewrites the history file (private).
func (m *Manager) writeIdentities(list []Identity) error {
	var b strings.Builder
	for _, it := range list {
		fmt.Fprintf(&b, "%s\t%s\t%s\t%s\t%s\n", it.ID, it.Created, it.Label, it.DataDir, it.ConfigDir)
	}
	tmp := m.identitiesHistoryPath() + ".tmp"
	if err := os.WriteFile(tmp, []byte(b.String()), 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, m.identitiesHistoryPath())
}

// ensureDefaultRegistered records the original identity once and snapshots its small config files (never its data:
// the DB may be large and in use). It is what `--switch default` / switching back needs.
func (m *Manager) ensureDefaultRegistered() error {
	if err := os.MkdirAll(m.identitiesDir(), 0o700); err != nil {
		return fmt.Errorf("cannot create %s: %w", m.identitiesDir(), err)
	}
	list, err := m.readIdentities()
	if err != nil {
		return err
	}
	for _, it := range list {
		if it.ID == identityDefault {
			return nil
		}
	}
	list = append([]Identity{{
		ID:        identityDefault,
		Created:   time.Now().Format("2006-01-02 15:04:05"),
		Label:     "original-home",
		DataDir:   m.defaultDataDir(),
		ConfigDir: m.defaultConfigDir(),
	}}, list...)
	if err := m.writeIdentities(list); err != nil {
		return fmt.Errorf("cannot write the identity history: %w", err)
	}
	m.snapshotDefaultConfig()
	return nil
}

// snapshotDefaultConfig copies the original config dir's small files into a backup folder. The original stays in
// place; nothing is ever deleted.
func (m *Manager) snapshotDefaultConfig() {
	snap := filepath.Join(m.identitiesDir(), "default-snapshot-"+time.Now().Format("20060102-150405")+"-"+randomHex(4))
	cfg := m.defaultConfigDir()
	for _, sub := range []string{"config", "data"} {
		_ = os.MkdirAll(filepath.Join(snap, sub), 0o700)
	}
	for _, name := range []string{"opencode.json", "opencode.jsonc", "cli.json", "auth.json"} {
		data, err := os.ReadFile(filepath.Join(cfg, name))
		if err != nil {
			continue
		}
		_ = os.WriteFile(filepath.Join(snap, "config", name), data, 0o600)
	}
}

var identityLabelRe = regexp.MustCompile(`[^a-zA-Z0-9._-]+`)

func sanitizeIdentityLabel(s string) string {
	s = identityLabelRe.ReplaceAllString(strings.TrimSpace(s), "-")
	return strings.Trim(s, "-")
}

// createIdentity makes a brand-new fresh identity folder, registers it and makes it current. Nothing of the old
// identity is touched. copyAuth copies the original auth.json (off by default: a fresh identity has no old login).
func (m *Manager) createIdentity(label string, copyAuth bool) (Identity, error) {
	// the history file is tab-separated: keep the label to one line without tabs
	label = strings.Join(strings.Fields(label), " ")
	m.idMu.Lock()
	defer m.idMu.Unlock()
	if err := m.ensureDefaultRegistered(); err != nil {
		return Identity{}, err
	}
	stamp := time.Now().Format("20060102-150405")
	base := "id"
	if l := sanitizeIdentityLabel(label); l != "" {
		base = l
	}
	id := fmt.Sprintf("%s-%s-%s", base, stamp, randomHex(4))
	dir := m.identityDir(id)
	for _, sub := range []string{"data", "config", "state"} {
		if err := os.MkdirAll(filepath.Join(dir, sub), 0o700); err != nil {
			return Identity{}, fmt.Errorf("cannot create the new identity folder: %w", err)
		}
	}
	meta := fmt.Sprintf("id=%s\ncreated=%s\nlabel=%s\n", id, stamp, label)
	if err := os.WriteFile(filepath.Join(dir, "meta.txt"), []byte(meta), 0o600); err != nil {
		return Identity{}, fmt.Errorf("cannot write the identity metadata: %w", err)
	}
	// carry the user's own OpenCode config over, so their settings survive the new identity
	if cfg := m.defaultConfigDir(); cfg != "" {
		for _, name := range []string{"opencode.json", "opencode.jsonc", "cli.json"} {
			if data, err := os.ReadFile(filepath.Join(cfg, name)); err == nil {
				_ = os.WriteFile(filepath.Join(dir, "config", name), data, 0o600)
			}
		}
		if copyAuth {
			if data, err := os.ReadFile(filepath.Join(cfg, "auth.json")); err == nil {
				_ = os.WriteFile(filepath.Join(dir, "config", "auth.json"), data, 0o600)
			}
		}
	}
	it := Identity{
		ID:        id,
		Created:   time.Now().Format("2006-01-02 15:04:05"),
		Label:     label,
		DataDir:   filepath.Join(dir, "data"),
		ConfigDir: filepath.Join(dir, "config"),
		Current:   true,
	}
	if it.Label == "" {
		it.Label = id
	}
	list, err := m.readIdentities()
	if err != nil {
		return Identity{}, err
	}
	list = append(list, it)
	if err := m.writeIdentities(list); err != nil {
		return Identity{}, fmt.Errorf("cannot save the identity history: %w", err)
	}
	if err := os.WriteFile(m.identitiesCurrentPath(), []byte(id+"\n"), 0o600); err != nil {
		return Identity{}, fmt.Errorf("cannot select the new identity: %w", err)
	}
	return it, nil
}

// switchIdentity points OpenCode at an old identity again (the default one included).
func (m *Manager) switchIdentity(id string) error {
	m.idMu.Lock()
	defer m.idMu.Unlock()
	if err := m.ensureDefaultRegistered(); err != nil {
		return err
	}
	if id == identityDefault {
		return os.WriteFile(m.identitiesCurrentPath(), []byte(identityDefault+"\n"), 0o600)
	}
	if fi, err := os.Stat(m.identityDir(id)); err != nil || !fi.IsDir() {
		return fmt.Errorf("identity %q not found", id)
	}
	return os.WriteFile(m.identitiesCurrentPath(), []byte(id+"\n"), 0o600)
}

// listIdentities returns the history with the current flag set.
func (m *Manager) listIdentities() ([]Identity, string, error) {
	m.idMu.Lock()
	defer m.idMu.Unlock()
	cur := m.currentIdentityLocked()
	list, err := m.readIdentities()
	if err != nil {
		return nil, cur, err
	}
	for i := range list {
		list[i].Current = list[i].ID == cur
	}
	return list, cur, nil
}

// restartWithCurrentIdentity stops the server and starts it again so it picks up the current identity.
func (m *Manager) restartWithCurrentIdentity() error {
	m.Stop()
	ctx, cancel := context.WithTimeout(context.Background(), startTimeout+15*time.Second)
	defer cancel()
	return m.Ensure(ctx)
}

// handleIdentities: GET /api/opencode/identities — the history (for switching back).
func (m *Manager) handleIdentities(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use GET"})
		return
	}
	m.idMu.Lock()
	_ = m.ensureDefaultRegistered()
	m.idMu.Unlock()
	list, cur, err := m.listIdentities()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if list == nil {
		list = []Identity{}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "current": cur, "identities": list})
}

// handleSwitchIdentity: POST /api/opencode/identities/switch {"id": "..."} — back to an old identity, then restart.
func (m *Manager) handleSwitchIdentity(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use POST"})
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
		return
	}
	id := strings.TrimSpace(req.ID)
	if id == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "missing identity id"})
		return
	}
	m.resetMu.Lock()
	defer m.resetMu.Unlock()
	if err := m.switchIdentity(id); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if err := m.restartWithCurrentIdentity(); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success": false, "identity": id, "error": "switched, but OpenCode did not start: " + err.Error(),
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true, "identity": id, "message": "Switched identity: " + id,
	})
}

// handleResetLimit: POST /api/opencode/reset-limit {"label": "...", "copy_auth": false}
// Creates a fresh identity, keeps the previous one untouched in the history, then restarts OpenCode on the new one.
func (m *Manager) handleResetLimit(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use POST"})
		return
	}
	var req struct {
		Label    string `json:"label"`
		CopyAuth bool   `json:"copy_auth"`
	}
	// an empty body is fine (one-tap reset)
	_ = json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req)

	m.resetMu.Lock()
	defer m.resetMu.Unlock()
	prev := m.currentIdentity()
	it, err := m.createIdentity(req.Label, req.CopyAuth)
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if err := m.restartWithCurrentIdentity(); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success": false, "identity": it.ID, "previous": prev, "launched": false,
			"error": "new identity created, but OpenCode did not start: " + err.Error() + ". Tap Retry / Restart, or switch back in the list.",
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true, "identity": it.ID, "label": it.Label, "previous": prev, "launched": true,
		"message": "Limit reset - new identity: " + it.ID,
	})
}
