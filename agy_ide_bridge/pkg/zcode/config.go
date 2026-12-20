package zcode

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

var (
	mcpNameRe          = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)
	validPermModes     = map[string]bool{"plan": true, "build": true, "edit": true, "guarded": true, "yolo": true, "auto": true}
	validIsolations    = map[string]bool{"": true, "session": true, "workspace": true}
	validProtoVersions = map[string]bool{"": true, "auto": true, "legacy": true, "2026-07-28": true}
)

// cliConfigPath returns ZCode CLI's native config file (~/.zcode/cli/config.json).
func (m *Manager) cliConfigPath() string {
	return filepath.Join(m.dataBaseDir(), ".zcode", "cli", "config.json")
}

func (m *Manager) workspaceMetaPath() string {
	return filepath.Join(m.dataBaseDir(), ".zcode", "aura-workspace.json")
}

type workspaceMeta struct {
	WorkspaceDir     string   `json:"workspace_dir"`
	RecentWorkspaces []string `json:"recent_workspaces"`
}

func (m *Manager) loadWorkspaceMeta() workspaceMeta {
	var meta workspaceMeta
	if raw, err := os.ReadFile(m.workspaceMetaPath()); err == nil {
		_ = json.Unmarshal(raw, &meta)
	}
	return meta
}

func (m *Manager) saveWorkspaceMeta(meta workspaceMeta) error {
	p := m.workspaceMetaPath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(meta, "", "  ")
	if err != nil {
		return err
	}
	return writeAtomic(p, append(b, '\n'), 0600)
}

func (m *Manager) effectiveWorkspaceDir() string {
	meta := m.loadWorkspaceMeta()
	if meta.WorkspaceDir != "" {
		if fi, err := os.Stat(meta.WorkspaceDir); err == nil && fi.IsDir() {
			return meta.WorkspaceDir
		}
	}
	if m.WorkspaceDir != "" {
		if fi, err := os.Stat(m.WorkspaceDir); err == nil && fi.IsDir() {
			return m.WorkspaceDir
		}
	}
	return m.HomeDir
}

func writeAtomic(path string, data []byte, perm os.FileMode) error {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, perm); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// readRawCLIConfig reads ~/.zcode/cli/config.json as a generic map so unknown CLI fields are preserved.
func (m *Manager) readRawCLIConfig() map[string]interface{} {
	raw, err := os.ReadFile(m.cliConfigPath())
	if err != nil {
		return map[string]interface{}{}
	}
	var doc map[string]interface{}
	if json.Unmarshal(raw, &doc) != nil || doc == nil {
		return map[string]interface{}{}
	}
	return doc
}

func (m *Manager) writeRawCLIConfig(doc map[string]interface{}) error {
	b, err := json.MarshalIndent(doc, "", "  ")
	if err != nil {
		return err
	}
	return writeAtomic(m.cliConfigPath(), append(b, '\n'), 0600)
}

func ensureMap(parent map[string]interface{}, key string) map[string]interface{} {
	if existing, ok := parent[key].(map[string]interface{}); ok && existing != nil {
		return existing
	}
	next := map[string]interface{}{}
	parent[key] = next
	return next
}

func readStringSlice(m map[string]interface{}, key string) []string {
	out := []string{}
	raw, ok := m[key].([]interface{})
	if !ok {
		return out
	}
	for _, item := range raw {
		if s, ok := item.(string); ok {
			t := strings.TrimSpace(s)
			if t != "" {
				out = append(out, t)
			}
		}
	}
	return out
}

func readStringMap(m map[string]interface{}, key string) map[string]string {
	out := map[string]string{}
	raw, ok := m[key].(map[string]interface{})
	if !ok {
		return out
	}
	for k, v := range raw {
		if s, ok := v.(string); ok {
			out[k] = s
		}
	}
	return out
}

func readBool(m map[string]interface{}, key string, def bool) bool {
	if v, ok := m[key].(bool); ok {
		return v
	}
	return def
}

func readString(m map[string]interface{}, key string, def string) string {
	if v, ok := m[key].(string); ok && strings.TrimSpace(v) != "" {
		return v
	}
	return def
}

func readInt(m map[string]interface{}, key string) int {
	if v, ok := m[key].(float64); ok {
		return int(v)
	}
	return 0
}

// --- Web portal / standalone local Web IDE info ------------------------------------------------

func (m *Manager) localWebLauncherPath() string {
	if prefix := m.termuxPrefix(); prefix != "" {
		p := filepath.Join(prefix, "tmp", "opencode", "run-zcode-web-3030.sh")
		if fi, err := os.Stat(p); err == nil && !fi.IsDir() {
			return p
		}
	}
	alt := "/data/user/0/com.aura.ai/files/usr/tmp/opencode/run-zcode-web-3030.sh"
	if fi, err := os.Stat(alt); err == nil && !fi.IsDir() {
		return alt
	}
	return ""
}

func isLocalPortOpen(addr string) bool {
	conn, err := net.DialTimeout("tcp", addr, 150*time.Millisecond)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func (m *Manager) webURLs() (webURL string, consoleURL string, provider string) {
	provider = m.inferActiveOAuthProviderFromCredentials()
	if isLocalPortOpen("127.0.0.1:3030") {
		return "http://127.0.0.1:3030/", "http://127.0.0.1:3030/", provider
	}
	if provider == "bigmodel" {
		return "https://open.bigmodel.cn", "https://open.bigmodel.cn/usercenter/apikeys", provider
	}
	return "https://chat.z.ai", "https://z.ai/manage-apikey/subscription", "zai"
}

func (m *Manager) handleWeb(w http.ResponseWriter, r *http.Request) {
	provider := m.inferActiveOAuthProviderFromCredentials()
	launcher := m.localWebLauncherPath()
	running := isLocalPortOpen("127.0.0.1:3030")
	localURL := "http://127.0.0.1:3030/"
	if r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/start") {
		if !running && launcher != "" {
			cmd := exec.Command("sh", launcher)
			if logPath := filepath.Join(filepath.Dir(launcher), "zcode-web-3030.log"); logPath != "" {
				if lf, err := os.OpenFile(logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600); err == nil {
					cmd.Stdout = lf
					cmd.Stderr = lf
				}
			}
			_ = cmd.Start()
			deadline := time.Now().Add(8 * time.Second)
			for time.Now().Before(deadline) {
				if isLocalPortOpen("127.0.0.1:3030") {
					running = true
					break
				}
				time.Sleep(250 * time.Millisecond)
			}
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":      running || launcher == "",
			"available":    launcher != "",
			"running":      running,
			"local_server": launcher != "",
			"local_url":    localURL,
			"port":         3030,
			"error": func() string {
				if launcher == "" {
					return "Local web IDE launcher not installed on this device"
				}
				if !running {
					return "Web IDE server did not open port 3030 in time"
				}
				return ""
			}(),
		})
		return
	}
	if r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/stop") {
		_ = exec.Command("pkill", "-f", "zcode.mjs --web").Run()
		time.Sleep(200 * time.Millisecond)
		running = isLocalPortOpen("127.0.0.1:3030")
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":      true,
			"available":    launcher != "",
			"running":      running,
			"local_server": launcher != "",
			"local_url":    localURL,
			"port":         3030,
		})
		return
	}
	webURL, consoleURL, _ := m.webURLs()
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":      true,
		"web_url":      webURL,
		"console_url":  consoleURL,
		"local_url":    localURL,
		"port":         3030,
		"provider":     provider,
		"available":    launcher != "",
		"running":      running,
		"local_server": running || launcher != "",
	})
}

// --- General config (features / memory / permission / plugins.enabled) --------------------------

func (m *Manager) handleConfig(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		m.configMu.Unlock()
		webURL, consoleURL, _ := m.webURLs()
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"config_path":     m.cliConfigPath(),
			"workspace_dir":   m.effectiveWorkspaceDir(),
			"web_url":         webURL,
			"console_url":     consoleURL,
			"permission":      extractPermissionsView(doc),
			"features":        extractFeaturesView(doc),
			"memory_enabled":  readBool(ensureMap(doc, "memory"), "use", true),
			"plugins_enabled": readBool(ensureMap(doc, "plugins"), "enabled", true),
		})
	case http.MethodPost, http.MethodPut:
		var body struct {
			Features       map[string]bool `json:"features"`
			MemoryEnabled  *bool           `json:"memory_enabled"`
			PluginsEnabled *bool           `json:"plugins_enabled"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		if len(body.Features) > 0 {
			feat := ensureMap(doc, "features")
			for k, v := range body.Features {
				switch k {
				case "compact", "rewind", "subagent", "memory", "skill", "mcp":
					feat[k] = v
				}
			}
		}
		if body.MemoryEnabled != nil {
			ensureMap(doc, "memory")["use"] = *body.MemoryEnabled
		}
		if body.PluginsEnabled != nil {
			ensureMap(doc, "plugins")["enabled"] = *body.PluginsEnabled
		}
		err := m.writeRawCLIConfig(doc)
		m.configMu.Unlock()
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"features":        extractFeaturesView(doc),
			"memory_enabled":  readBool(ensureMap(doc, "memory"), "use", true),
			"plugins_enabled": readBool(ensureMap(doc, "plugins"), "enabled", true),
			"restart_pending": m.Running(),
		})
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use GET or POST"})
	}
}

func extractFeaturesView(doc map[string]interface{}) map[string]bool {
	raw := map[string]interface{}{}
	if f, ok := doc["features"].(map[string]interface{}); ok {
		raw = f
	}
	return map[string]bool{
		"compact":  readBool(raw, "compact", true),
		"rewind":   readBool(raw, "rewind", true),
		"subagent": readBool(raw, "subagent", true),
		"memory":   readBool(raw, "memory", true),
		"skill":    readBool(raw, "skill", true),
		"mcp":      readBool(raw, "mcp", true),
	}
}

// --- Permissions (~/.zcode/cli/config.json -> permission) ---------------------------------------

type PermissionsView struct {
	Mode                  string   `json:"mode"`
	AllowedTools          []string `json:"allowed_tools"`
	DisallowedTools       []string `json:"disallowed_tools"`
	AutoApproveHighRisk   bool     `json:"auto_approve_high_risk"`
	AllowMediumRiskInAuto bool     `json:"allow_medium_risk_in_auto"`
}

func extractPermissionsView(doc map[string]interface{}) PermissionsView {
	perm := map[string]interface{}{}
	if p, ok := doc["permission"].(map[string]interface{}); ok {
		perm = p
	}
	mode := readString(perm, "mode", "build")
	if !validPermModes[mode] {
		mode = "build"
	}
	return PermissionsView{
		Mode:                  mode,
		AllowedTools:          readStringSlice(perm, "allowedTools"),
		DisallowedTools:       readStringSlice(perm, "disallowedTools"),
		AutoApproveHighRisk:   readBool(perm, "autoApproveHighRisk", false),
		AllowMediumRiskInAuto: readBool(perm, "allowMediumRiskInAuto", false),
	}
}

func (m *Manager) handlePermissions(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		m.configMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":     true,
			"permissions": extractPermissionsView(doc),
			"config_path": m.cliConfigPath(),
		})
	case http.MethodPost, http.MethodPut:
		var body struct {
			Mode                  *string   `json:"mode"`
			AllowedTools          *[]string `json:"allowed_tools"`
			DisallowedTools       *[]string `json:"disallowed_tools"`
			AutoApproveHighRisk   *bool     `json:"auto_approve_high_risk"`
			AllowMediumRiskInAuto *bool     `json:"allow_medium_risk_in_auto"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		if body.Mode != nil && !validPermModes[strings.TrimSpace(*body.Mode)] {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid permission mode"})
			return
		}
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		perm := ensureMap(doc, "permission")
		if body.Mode != nil {
			perm["mode"] = strings.TrimSpace(*body.Mode)
		}
		if body.AllowedTools != nil {
			perm["allowedTools"] = cleanModelList(*body.AllowedTools)
		}
		if body.DisallowedTools != nil {
			perm["disallowedTools"] = cleanModelList(*body.DisallowedTools)
		}
		if body.AutoApproveHighRisk != nil {
			perm["autoApproveHighRisk"] = *body.AutoApproveHighRisk
		}
		if body.AllowMediumRiskInAuto != nil {
			perm["allowMediumRiskInAuto"] = *body.AllowMediumRiskInAuto
		}
		err := m.writeRawCLIConfig(doc)
		view := extractPermissionsView(doc)
		m.configMu.Unlock()
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"permissions":     view,
			"restart_pending": m.Running(),
		})
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use GET or POST"})
	}
}

// --- MCP servers (~/.zcode/cli/config.json -> mcp.servers) --------------------------------------

type McpServerView struct {
	Name            string            `json:"name"`
	Type            string            `json:"type"` // "stdio" | "http" | "sse"
	Enabled         bool              `json:"enabled"`
	Command         string            `json:"command,omitempty"`
	Args            []string          `json:"args,omitempty"`
	Cwd             string            `json:"cwd,omitempty"`
	Env             map[string]string `json:"env,omitempty"`
	URL             string            `json:"url,omitempty"`
	Headers         map[string]string `json:"headers,omitempty"`
	AlwaysLoad      bool              `json:"always_load,omitempty"`
	TimeoutMs       int               `json:"timeout_ms,omitempty"`
	Isolation       string            `json:"isolation,omitempty"`
	ProtocolVersion string            `json:"protocol_version,omitempty"`
}

func extractMcpViews(doc map[string]interface{}) []McpServerView {
	mcpObj, _ := doc["mcp"].(map[string]interface{})
	servers, _ := mcpObj["servers"].(map[string]interface{})
	out := make([]McpServerView, 0, len(servers))
	names := make([]string, 0, len(servers))
	for name := range servers {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		raw, ok := servers[name].(map[string]interface{})
		if !ok {
			continue
		}
		srvType := strings.ToLower(strings.TrimSpace(readString(raw, "type", "stdio")))
		if srvType != "stdio" && srvType != "http" && srvType != "sse" {
			if readString(raw, "url", "") != "" {
				srvType = "http"
			} else {
				srvType = "stdio"
			}
		}
		out = append(out, McpServerView{
			Name:            name,
			Type:            srvType,
			Enabled:         readBool(raw, "enabled", true),
			Command:         readString(raw, "command", ""),
			Args:            readStringSlice(raw, "args"),
			Cwd:             readString(raw, "cwd", ""),
			Env:             readStringMap(raw, "env"),
			URL:             readString(raw, "url", ""),
			Headers:         readStringMap(raw, "headers"),
			AlwaysLoad:      readBool(raw, "alwaysLoad", false),
			TimeoutMs:       readInt(raw, "timeoutMs"),
			Isolation:       readString(raw, "isolation", ""),
			ProtocolVersion: readString(raw, "protocolVersion", ""),
		})
	}
	return out
}

func buildStrictMcpEntry(v McpServerView) (map[string]interface{}, error) {
	name := strings.TrimSpace(v.Name)
	if !mcpNameRe.MatchString(name) {
		return nil, errors.New("MCP server name must be 1-64 chars (letters, digits, ., _, -)")
	}
	srvType := strings.ToLower(strings.TrimSpace(v.Type))
	if srvType == "" {
		srvType = "stdio"
	}
	iso := strings.TrimSpace(v.Isolation)
	if !validIsolations[iso] {
		return nil, errors.New("isolation must be session or workspace")
	}
	proto := strings.TrimSpace(v.ProtocolVersion)
	if !validProtoVersions[proto] {
		return nil, errors.New("protocol_version must be auto, legacy, or 2026-07-28")
	}
	entry := map[string]interface{}{
		"type":    srvType,
		"enabled": v.Enabled,
	}
	if v.AlwaysLoad {
		entry["alwaysLoad"] = true
	}
	if v.TimeoutMs > 0 {
		entry["timeoutMs"] = v.TimeoutMs
	}
	if iso != "" {
		entry["isolation"] = iso
	}
	if proto != "" {
		entry["protocolVersion"] = proto
	}
	switch srvType {
	case "stdio":
		cmd := strings.TrimSpace(v.Command)
		if cmd == "" {
			return nil, errors.New("stdio MCP server requires command")
		}
		entry["command"] = cmd
		if len(v.Args) > 0 {
			entry["args"] = v.Args
		}
		if cwd := strings.TrimSpace(v.Cwd); cwd != "" {
			entry["cwd"] = cwd
		}
		if len(v.Env) > 0 {
			entry["env"] = v.Env
		}
	case "http", "sse":
		u := strings.TrimSpace(v.URL)
		if !strings.HasPrefix(u, "http://") && !strings.HasPrefix(u, "https://") {
			return nil, fmt.Errorf("%s MCP server requires an http(s) URL", srvType)
		}
		entry["url"] = u
		if len(v.Headers) > 0 {
			entry["headers"] = v.Headers
		}
	default:
		return nil, errors.New("MCP server type must be stdio, http, or sse")
	}
	return entry, nil
}

func (m *Manager) handleMcp(w http.ResponseWriter, r *http.Request, tail string) {
	switch {
	case tail == "" && r.Method == http.MethodGet:
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		m.configMu.Unlock()
		resp := map[string]interface{}{
			"success":     true,
			"servers":     extractMcpViews(doc),
			"config_path": m.cliConfigPath(),
		}
		if r.URL.Query().Get("probe") == "1" && m.Running() {
			ws := m.effectiveWorkspaceDir()
			params, _ := json.Marshal(map[string]interface{}{
				"workspace": map[string]string{"workspacePath": ws, "workspaceKey": ws},
				"mode":      "status",
			})
			ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
			if res, err := m.Call(ctx, "mcp/list", params); err == nil {
				resp["live_statuses"] = json.RawMessage(res)
			}
			cancel()
		}
		writeJSON(w, http.StatusOK, resp)

	case tail == "" && r.Method == http.MethodPost:
		var body McpServerView
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		entry, err := buildStrictMcpEntry(body)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		name := strings.TrimSpace(body.Name)
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		servers := ensureMap(ensureMap(doc, "mcp"), "servers")
		servers[name] = entry
		saveErr := m.writeRawCLIConfig(doc)
		list := extractMcpViews(doc)
		m.configMu.Unlock()
		if saveErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": saveErr.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"servers":         list,
			"restart_pending": m.Running(),
		})

	case strings.HasSuffix(tail, "/toggle") && r.Method == http.MethodPost:
		name := strings.TrimSpace(strings.TrimSuffix(tail, "/toggle"))
		var body struct {
			Enabled bool `json:"enabled"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"enabled\"}"})
			return
		}
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		servers := ensureMap(ensureMap(doc, "mcp"), "servers")
		raw, ok := servers[name].(map[string]interface{})
		if !ok {
			m.configMu.Unlock()
			writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "MCP server not found"})
			return
		}
		raw["enabled"] = body.Enabled
		servers[name] = raw
		saveErr := m.writeRawCLIConfig(doc)
		list := extractMcpViews(doc)
		m.configMu.Unlock()
		if saveErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": saveErr.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"servers":         list,
			"restart_pending": m.Running(),
		})

	case tail != "" && r.Method == http.MethodDelete:
		name := strings.TrimSpace(tail)
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		servers := ensureMap(ensureMap(doc, "mcp"), "servers")
		delete(servers, name)
		saveErr := m.writeRawCLIConfig(doc)
		list := extractMcpViews(doc)
		m.configMu.Unlock()
		if saveErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": saveErr.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":         true,
			"servers":         list,
			"restart_pending": m.Running(),
		})

	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown zcode mcp endpoint"})
	}
}

// --- Plugins (backed by `zcode plugins ...` CLI + config.json) ---------------------------------

func (m *Manager) runZCodeCLI(ctx context.Context, args ...string) (string, error) {
	cmd, err := m.zcodeCommand(ctx, args...)
	if err != nil {
		return "", err
	}
	cmd.Dir = m.effectiveWorkspaceDir()
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	runErr := cmd.Run()
	return strings.TrimSpace(buf.String()), runErr
}

func safeCLIArg(s string) (string, error) {
	t := strings.TrimSpace(s)
	if t == "" {
		return "", errors.New("value is required")
	}
	if strings.HasPrefix(t, "-") {
		return "", errors.New("value must not start with '-'")
	}
	return t, nil
}

func parseJSONOutput(raw string) json.RawMessage {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil
	}
	if json.Valid([]byte(trimmed)) {
		return json.RawMessage(trimmed)
	}
	for i := 0; i < len(trimmed); i++ {
		if trimmed[i] != '[' && trimmed[i] != '{' {
			continue
		}
		sub := trimmed[i:]
		if json.Valid([]byte(sub)) {
			return json.RawMessage(sub)
		}
	}
	return nil
}

func (m *Manager) handlePlugins(w http.ResponseWriter, r *http.Request, tail string) {
	switch {
	case tail == "" && r.Method == http.MethodGet:
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		m.configMu.Unlock()
		pCfg := ensureMap(doc, "plugins")
		resp := map[string]interface{}{
			"success":         true,
			"plugins_enabled": readBool(pCfg, "enabled", true),
			"enabled_plugins": pCfg["enabledPlugins"],
			"dirs":            readStringSlice(pCfg, "dirs"),
			"installed":       json.RawMessage("[]"),
			"marketplaces":    json.RawMessage("[]"),
		}
		ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
		defer cancel()
		listArgs := []string{"plugins", "list", "--json"}
		if r.URL.Query().Get("available") == "1" {
			listArgs = append(listArgs, "--available")
		}
		if out, err := m.runZCodeCLI(ctx, listArgs...); err != nil {
			resp["cli_error"] = firstNonEmpty(out, err.Error())
		} else if parsed := parseJSONOutput(out); len(parsed) > 0 {
			resp["installed"] = parsed
		}
		if mpOut, err := m.runZCodeCLI(ctx, "plugins", "marketplace", "list", "--json"); err == nil {
			if parsed := parseJSONOutput(mpOut); len(parsed) > 0 {
				resp["marketplaces"] = parsed
			}
		} else {
			// Fallback to known_marketplaces.json directly on disk
			kmPath := filepath.Join(m.dataBaseDir(), ".zcode", "cli", "plugins", "known_marketplaces.json")
			if raw, rerr := os.ReadFile(kmPath); rerr == nil {
				var km struct {
					Marketplaces json.RawMessage `json:"marketplaces"`
				}
				if json.Unmarshal(raw, &km) == nil && len(km.Marketplaces) > 0 {
					resp["marketplaces"] = km.Marketplaces
				}
			}
		}
		writeJSON(w, http.StatusOK, resp)

	case tail == "global" && r.Method == http.MethodPost:
		var body struct {
			Enabled bool `json:"enabled"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"enabled\"}"})
			return
		}
		m.configMu.Lock()
		doc := m.readRawCLIConfig()
		ensureMap(doc, "plugins")["enabled"] = body.Enabled
		err := m.writeRawCLIConfig(doc)
		m.configMu.Unlock()
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "plugins_enabled": body.Enabled, "restart_pending": m.Running()})

	case tail == "toggle" && r.Method == http.MethodPost:
		var body struct {
			ID      string `json:"id"`
			Enabled bool   `json:"enabled"`
			Scope   string `json:"scope"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		id, err := safeCLIArg(body.ID)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		sub := "disable"
		if body.Enabled {
			sub = "enable"
		}
		args := []string{"plugins", sub, id}
		if s := normalizeScope(body.Scope); s != "" {
			args = append(args, "-s", s)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out, "restart_pending": m.Running()})

	case tail == "install" && r.Method == http.MethodPost:
		var body struct {
			Spec  string `json:"spec"`
			Scope string `json:"scope"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		spec, err := safeCLIArg(body.Spec)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		args := []string{"plugins", "install", spec}
		if s := normalizeScope(body.Scope); s != "" {
			args = append(args, "-s", s)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 3*time.Minute)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out, "restart_pending": m.Running()})

	case tail == "uninstall" && r.Method == http.MethodPost:
		var body struct {
			ID       string `json:"id"`
			Scope    string `json:"scope"`
			KeepData bool   `json:"keep_data"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		id, err := safeCLIArg(body.ID)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		args := []string{"plugins", "uninstall", id, "--force"}
		if body.KeepData {
			args = append(args, "--keep-data")
		}
		if s := normalizeScope(body.Scope); s != "" {
			args = append(args, "-s", s)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out, "restart_pending": m.Running()})

	case tail == "update" && r.Method == http.MethodPost:
		var body struct {
			ID    string `json:"id"`
			Scope string `json:"scope"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		id, err := safeCLIArg(body.ID)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		args := []string{"plugins", "update", id}
		if s := normalizeScope(body.Scope); s != "" {
			args = append(args, "-s", s)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 3*time.Minute)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out, "restart_pending": m.Running()})

	case tail == "marketplace/add" && r.Method == http.MethodPost:
		var body struct {
			Source string `json:"source"`
			Scope  string `json:"scope"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		src, err := safeCLIArg(body.Source)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		args := []string{"plugins", "marketplace", "add", src}
		if s := normalizeScope(body.Scope); s != "" {
			args = append(args, "--scope", s)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out})

	case tail == "marketplace/remove" && r.Method == http.MethodPost:
		var body struct {
			Name string `json:"name"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		name, err := safeCLIArg(body.Name)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, "plugins", "marketplace", "remove", name)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out})

	case tail == "marketplace/update" && r.Method == http.MethodPost:
		var body struct {
			Name string `json:"name"`
		}
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body)
		args := []string{"plugins", "marketplace", "update"}
		if t := strings.TrimSpace(body.Name); t != "" && !strings.HasPrefix(t, "-") {
			args = append(args, t)
		}
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
		defer cancel()
		out, cliErr := m.runZCodeCLI(ctx, args...)
		if cliErr != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": firstNonEmpty(out, cliErr.Error()), "output": out})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "output": out})

	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown zcode plugins endpoint"})
	}
}

func normalizeScope(scope string) string {
	switch strings.ToLower(strings.TrimSpace(scope)) {
	case "user", "project":
		return strings.ToLower(strings.TrimSpace(scope))
	default:
		return ""
	}
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if t := strings.TrimSpace(v); t != "" {
			return t
		}
	}
	return ""
}

// --- Workspace (~/.zcode/aura-workspace.json) ---------------------------------------------------

type TrustFileStatus struct {
	Name   string `json:"name"`
	Path   string `json:"path"`
	Exists bool   `json:"exists"`
	Bytes  int64  `json:"bytes"`
}

func (m *Manager) trustFileStatuses() []TrustFileStatus {
	files := []string{
		"workspace-mcp-trust-v1.json",
		"workspace-plugin-trust-v1.json",
		"workspace-hook-trust-v1.json",
	}
	out := make([]TrustFileStatus, 0, len(files))
	for _, name := range files {
		p := filepath.Join(m.dataBaseDir(), ".zcode", "v2", name)
		st := TrustFileStatus{Name: name, Path: p}
		if fi, err := os.Stat(p); err == nil && !fi.IsDir() {
			st.Exists = true
			st.Bytes = fi.Size()
		}
		out = append(out, st)
	}
	return out
}

func (m *Manager) handleWorkspaceDirs(w http.ResponseWriter, r *http.Request) {
	dir := strings.TrimSpace(r.URL.Query().Get("path"))
	if dir == "" {
		dir = m.effectiveWorkspaceDir()
	}
	if dir == "" {
		dir = m.HomeDir
	}
	dir = filepath.Clean(dir)
	entries, err := os.ReadDir(dir)
	if err != nil {
		// Fall back to home dir if configured dir vanished
		dir = m.HomeDir
		entries, err = os.ReadDir(dir)
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
	}
	showHidden := r.URL.Query().Get("hidden") == "1"
	dirs := make([]map[string]string, 0, len(entries))
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		name := e.Name()
		if !showHidden && strings.HasPrefix(name, ".") {
			continue
		}
		dirs = append(dirs, map[string]string{
			"name": name,
			"path": filepath.Join(dir, name),
		})
	}
	sort.Slice(dirs, func(i, j int) bool { return strings.ToLower(dirs[i]["name"]) < strings.ToLower(dirs[j]["name"]) })
	parent := filepath.Dir(dir)
	if parent == dir {
		parent = ""
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":  true,
		"path":     dir,
		"parent":   parent,
		"home_dir": m.HomeDir,
		"dirs":     dirs,
	})
}

func (m *Manager) handleWorkspace(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		meta := m.loadWorkspaceMeta()
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":              true,
			"workspace_dir":        m.effectiveWorkspaceDir(),
			"configured_dir":       meta.WorkspaceDir,
			"default_workspace":    m.WorkspaceDir,
			"home_dir":             m.HomeDir,
			"recent_workspaces":    meta.RecentWorkspaces,
			"state_root":           m.stateRoot(),
			"cli_config_path":      m.cliConfigPath(),
			"provider_config_path": m.providerConfigPath(),
			"trust_files":          m.trustFileStatuses(),
		})
	case http.MethodPost, http.MethodPut:
		var body struct {
			WorkspaceDir string `json:"workspace_dir"`
			Create       bool   `json:"create"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil && err != io.EOF {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
			return
		}
		dir := strings.TrimSpace(body.WorkspaceDir)
		if dir == "~" || strings.HasPrefix(dir, "~/") {
			dir = filepath.Join(m.HomeDir, strings.TrimPrefix(dir, "~"))
		}
		if dir != "" {
			if !filepath.IsAbs(dir) {
				writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "workspace_dir must be an absolute path"})
				return
			}
			dir = filepath.Clean(dir)
			fi, err := os.Stat(dir)
			if err != nil {
				if body.Create {
					if mkErr := os.MkdirAll(dir, 0755); mkErr != nil {
						writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": mkErr.Error()})
						return
					}
				} else {
					writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "directory does not exist"})
					return
				}
			} else if !fi.IsDir() {
				writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "path is not a directory"})
				return
			}
		}
		meta := m.loadWorkspaceMeta()
		meta.WorkspaceDir = dir
		if dir != "" {
			recent := []string{dir}
			for _, old := range meta.RecentWorkspaces {
				if old != dir && len(recent) < 8 {
					recent = append(recent, old)
				}
			}
			meta.RecentWorkspaces = recent
		}
		if err := m.saveWorkspaceMeta(meta); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if m.Running() {
			m.Stop()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":           true,
			"workspace_dir":     m.effectiveWorkspaceDir(),
			"configured_dir":    meta.WorkspaceDir,
			"recent_workspaces": meta.RecentWorkspaces,
		})
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "use GET or POST"})
	}
}
