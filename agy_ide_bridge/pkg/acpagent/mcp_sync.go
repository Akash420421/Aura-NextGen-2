package acpagent

import (
	"encoding/json"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"gemini-server/pkg/acp"
)

// LocalMCPServer represents one local HTTP Aura MCP server read from ~/.gemini/config/mcp_config.json.
type LocalMCPServer struct {
	Name    string
	URL     string
	Headers map[string]string
}

// LoadLocalAuraMCPServers reads Aura's MCP config and returns local (127.0.0.1 / localhost) HTTP servers.
// Remote cloud MCPs with empty/external credentials are skipped so CLI agents never stall on startup.
func LoadLocalAuraMCPServers(homeDir string) []LocalMCPServer {
	paths := []string{
		filepath.Join(homeDir, ".gemini", "config", "mcp_config.json"),
		filepath.Join(homeDir, ".gemini", "antigravity", "mcp_config.json"),
	}
	var raw []byte
	for _, p := range paths {
		b, err := os.ReadFile(p)
		if err == nil && len(b) > 0 {
			raw = b
			break
		}
	}
	if len(raw) == 0 {
		return nil
	}
	var root struct {
		MCPServers map[string]struct {
			ServerURL string            `json:"serverUrl"`
			URL       string            `json:"url"`
			Headers   map[string]string `json:"headers"`
		} `json:"mcpServers"`
	}
	if json.Unmarshal(raw, &root) != nil {
		return nil
	}
	out := make([]LocalMCPServer, 0, len(root.MCPServers))
	for name, cfg := range root.MCPServers {
		name = strings.TrimSpace(name)
		rawURL := strings.TrimSpace(cfg.ServerURL)
		if rawURL == "" {
			rawURL = strings.TrimSpace(cfg.URL)
		}
		if name == "" || rawURL == "" {
			continue
		}
		u, err := url.Parse(rawURL)
		if err != nil {
			continue
		}
		host := strings.ToLower(u.Hostname())
		if host != "127.0.0.1" && host != "localhost" && host != "::1" {
			continue
		}
		if u.Scheme != "http" && u.Scheme != "https" {
			continue
		}
		hdrs := map[string]string{}
		for hk, hv := range cfg.Headers {
			hk = strings.TrimSpace(hk)
			if hk != "" && hv != "" {
				hdrs[hk] = hv
			}
		}
		out = append(out, LocalMCPServer{
			Name:    name,
			URL:     rawURL,
			Headers: hdrs,
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
}

// ToACPMCPServers converts local Aura MCP servers into ACP v1 session/new `mcpServers` entries.
func ToACPMCPServers(servers []LocalMCPServer) []acp.MCPServer {
	out := make([]acp.MCPServer, 0, len(servers))
	for _, s := range servers {
		hdrs := make([]map[string]string, 0, len(s.Headers))
		keys := make([]string, 0, len(s.Headers))
		for k := range s.Headers {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			hdrs = append(hdrs, map[string]string{"name": k, "value": s.Headers[k]})
		}
		out = append(out, acp.MCPServer{
			"type":    "http",
			"name":    s.Name,
			"url":     s.URL,
			"headers": hdrs,
		})
	}
	return out
}

// SyncFreebuffMCPConfig writes ~/.agents/mcp.json in Freebuff's strict Zod schema (type, url, headers only).
// Only rewrites the file when content changes.
func SyncFreebuffMCPConfig(homeDir string) (int, error) {
	servers := LoadLocalAuraMCPServers(homeDir)
	if len(servers) == 0 {
		return 0, nil
	}
	mcpMap := make(map[string]interface{}, len(servers))
	for _, s := range servers {
		entry := map[string]interface{}{
			"type": "http",
			"url":  s.URL,
		}
		if len(s.Headers) > 0 {
			entry["headers"] = s.Headers
		}
		mcpMap[s.Name] = entry
	}
	data, err := json.MarshalIndent(map[string]interface{}{"mcpServers": mcpMap}, "", "  ")
	if err != nil {
		return 0, err
	}
	data = append(data, '\n')
	dir := filepath.Join(homeDir, ".agents")
	if err := os.MkdirAll(dir, 0700); err != nil {
		return 0, err
	}
	target := filepath.Join(dir, "mcp.json")
	if existing, err := os.ReadFile(target); err == nil && string(existing) == string(data) {
		return len(servers), nil
	}
	if err := os.WriteFile(target, data, 0600); err != nil {
		return 0, err
	}
	return len(servers), nil
}
