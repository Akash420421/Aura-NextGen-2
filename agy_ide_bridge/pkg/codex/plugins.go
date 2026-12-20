package codex

import (
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

const maxManifestBytes = 512 << 10 // 512 KB cap per manifest file

type codexPluginEntry struct {
	ID           string                 `json:"id"`
	Name         string                 `json:"name"`
	LocalVersion string                 `json:"localVersion,omitempty"`
	Installed    bool                   `json:"installed"`
	Enabled      bool                   `json:"enabled"`
	Interface    map[string]interface{} `json:"interface,omitempty"`
}

type codexMarketplaceEntry struct {
	Name      string                 `json:"name"`
	Path      string                 `json:"path,omitempty"`
	Interface map[string]interface{} `json:"interface,omitempty"`
	Plugins   []codexPluginEntry     `json:"plugins"`
}

// readJSONLimited reads a small JSON manifest without risking OOM on huge bundled files.
func readJSONLimited(path string) (map[string]interface{}, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxManifestBytes))
	if err != nil {
		return nil, err
	}
	var out map[string]interface{}
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// readPluginEnabledMap parses [plugins."<id>"] enabled = <bool> entries from ~/.codex/config.toml.
func readPluginEnabledMap(homeDir string) map[string]bool {
	enabled := map[string]bool{}
	raw, err := os.ReadFile(filepath.Join(homeDir, ".codex", "config.toml"))
	if err != nil {
		return enabled
	}
	curID := ""
	for _, line := range strings.Split(string(raw), "\n") {
		t := strings.TrimSpace(line)
		if strings.HasPrefix(t, "[") && strings.HasSuffix(t, "]") {
			inner := strings.TrimSpace(t[1 : len(t)-1])
			if strings.HasPrefix(inner, "plugins.") {
				id := strings.TrimPrefix(inner, "plugins.")
				id = strings.Trim(id, "\"'")
				curID = id
			} else {
				curID = ""
			}
			continue
		}
		if curID != "" && strings.HasPrefix(t, "enabled") {
			if eq := strings.IndexByte(t, '='); eq > 0 {
				val := strings.TrimSpace(t[eq+1:])
				if strings.EqualFold(val, "false") {
					enabled[curID] = false
				} else if strings.EqualFold(val, "true") {
					enabled[curID] = true
				}
			}
		}
	}
	return enabled
}

func readPluginInterfaceMeta(pluginDir string, fallbackName, fallbackCategory string) (map[string]interface{}, string) {
	meta := map[string]interface{}{}
	version := ""
	candidates := []string{
		filepath.Join(pluginDir, ".codex-plugin", "plugin.json"),
		filepath.Join(pluginDir, ".claude-plugin", "plugin.json"),
		filepath.Join(pluginDir, "plugin.json"),
	}
	for _, cp := range candidates {
		doc, err := readJSONLimited(cp)
		if err != nil {
			continue
		}
		if v, ok := doc["version"].(string); ok && strings.TrimSpace(v) != "" {
			version = strings.TrimSpace(v)
		}
		applyIface := func(iface map[string]interface{}) {
			for _, k := range []string{"displayName", "shortDescription", "longDescription", "category"} {
				if _, seen := meta[k]; seen {
					continue
				}
				if s, ok := iface[k].(string); ok && strings.TrimSpace(s) != "" {
					meta[k] = strings.TrimSpace(s)
				}
			}
		}
		if iface, ok := doc["interface"].(map[string]interface{}); ok {
			applyIface(iface)
		}
		// Remote-installed cached plugins keep their interface under extensions."com.openai".interface.
		if ext, ok := doc["extensions"].(map[string]interface{}); ok {
			if oai, ok := ext["com.openai"].(map[string]interface{}); ok {
				if iface, ok := oai["interface"].(map[string]interface{}); ok {
					applyIface(iface)
				}
			}
		}
		if _, ok := meta["displayName"]; !ok {
			if s, ok := doc["displayName"].(string); ok && strings.TrimSpace(s) != "" {
				meta["displayName"] = strings.TrimSpace(s)
			} else if s, ok := doc["name"].(string); ok && strings.TrimSpace(s) != "" {
				meta["displayName"] = strings.TrimSpace(s)
			}
		}
		if _, ok := meta["shortDescription"]; !ok {
			if s, ok := doc["description"].(string); ok && strings.TrimSpace(s) != "" {
				meta["shortDescription"] = strings.TrimSpace(s)
			}
		}
		if _, ok := meta["category"]; !ok {
			if s, ok := doc["category"].(string); ok && strings.TrimSpace(s) != "" {
				meta["category"] = strings.TrimSpace(s)
			}
		}
		break
	}
	if _, ok := meta["displayName"]; !ok && fallbackName != "" {
		meta["displayName"] = fallbackName
	}
	if _, ok := meta["category"]; !ok && fallbackCategory != "" {
		meta["category"] = fallbackCategory
	}
	return meta, version
}

type cachedInstallInfo struct {
	version string
	dir     string
}

// scanInstalledPluginCache reads ~/.codex/plugins/cache/<marketplace>/<plugin>/<version>/
func scanInstalledPluginCache(homeDir string) map[string]map[string]cachedInstallInfo {
	// marketplace -> pluginName -> info
	out := map[string]map[string]cachedInstallInfo{}
	cacheRoot := filepath.Join(homeDir, ".codex", "plugins", "cache")
	markets, err := os.ReadDir(cacheRoot)
	if err != nil {
		return out
	}
	for _, m := range markets {
		if !m.IsDir() || strings.HasPrefix(m.Name(), ".") {
			continue
		}
		mDir := filepath.Join(cacheRoot, m.Name())
		plugins, err := os.ReadDir(mDir)
		if err != nil {
			continue
		}
		mMap := map[string]cachedInstallInfo{}
		for _, p := range plugins {
			if !p.IsDir() || strings.HasPrefix(p.Name(), ".") {
				continue
			}
			pDir := filepath.Join(mDir, p.Name())
			entries, err := os.ReadDir(pDir)
			if err != nil {
				continue
			}
			var versions []string
			for _, e := range entries {
				if e.IsDir() && !strings.HasPrefix(e.Name(), ".") {
					versions = append(versions, e.Name())
				}
			}
			if len(versions) > 0 {
				sort.Strings(versions)
				ver := versions[len(versions)-1]
				mMap[p.Name()] = cachedInstallInfo{
					version: ver,
					dir:     filepath.Join(pDir, ver),
				}
			}
		}
		if len(mMap) > 0 {
			out[m.Name()] = mMap
		}
	}
	return out
}

func resolveLocalPluginDir(marketRoot, rel string) string {
	rel = strings.TrimSpace(rel)
	if rel == "" {
		return ""
	}
	rootClean := filepath.Clean(marketRoot)
	clean := filepath.Clean(filepath.Join(rootClean, rel))
	if clean != rootClean && !strings.HasPrefix(clean, rootClean+string(filepath.Separator)) {
		return ""
	}
	return clean
}

// handlePlugins serves GET /api/codex/plugins directly from ~/.codex on disk, keeping payloads tiny (<50 KB)
// so Codex's 155 MB `plugin/list` RPC can never OOM Android's 536 MB JVM heap.
func (m *Manager) handlePlugins(w http.ResponseWriter, r *http.Request) {
	home := m.HomeDir
	if home == "" {
		home, _ = os.UserHomeDir()
	}
	enabledMap := readPluginEnabledMap(home)
	installedCache := scanInstalledPluginCache(home)

	seenMarkets := map[string]bool{}
	markets := make([]codexMarketplaceEntry, 0, 4)
	loadErrors := []map[string]string{}

	addMarketplaceFromRoot := func(root string) {
		manifestCandidates := []string{
			filepath.Join(root, ".agents", "plugins", "marketplace.json"),
			filepath.Join(root, ".claude-plugin", "marketplace.json"),
		}
		var doc map[string]interface{}
		var used string
		for _, mp := range manifestCandidates {
			if d, err := readJSONLimited(mp); err == nil {
				doc = d
				used = mp
				break
			}
		}
		if doc == nil {
			return
		}
		name, _ := doc["name"].(string)
		name = strings.TrimSpace(name)
		if name == "" {
			name = filepath.Base(root)
		}
		if seenMarkets[name] {
			return
		}
		seenMarkets[name] = true
		iface := map[string]interface{}{}
		if rawIface, ok := doc["interface"].(map[string]interface{}); ok {
			if dn, ok := rawIface["displayName"].(string); ok && strings.TrimSpace(dn) != "" {
				iface["displayName"] = strings.TrimSpace(dn)
			}
		}
		if _, ok := iface["displayName"]; !ok {
			iface["displayName"] = name
		}

		rawPlugins, _ := doc["plugins"].([]interface{})
		plugins := make([]codexPluginEntry, 0, len(rawPlugins))
		seenPlugins := map[string]bool{}
		for _, rp := range rawPlugins {
			po, ok := rp.(map[string]interface{})
			if !ok {
				continue
			}
			pName, _ := po["name"].(string)
			pName = strings.TrimSpace(pName)
			if pName == "" || seenPlugins[pName] {
				continue
			}
			seenPlugins[pName] = true
			cat, _ := po["category"].(string)
			var pDir string
			if src, ok := po["source"].(map[string]interface{}); ok {
				if sp, ok := src["path"].(string); ok {
					pDir = resolveLocalPluginDir(root, sp)
				}
			}
			if pDir == "" {
				cand := filepath.Join(root, "plugins", pName)
				if fi, err := os.Stat(cand); err == nil && fi.IsDir() {
					pDir = cand
				}
			}
			// A plugin is installed in this marketplace only when its cache lives under this exact
			// marketplace name. Remote installs live under "<name>-remote" and are listed separately below.
			var installed bool
			var localVer string
			if mMap, ok := installedCache[name]; ok {
				if info, ok := mMap[pName]; ok {
					installed = true
					localVer = info.version
					if pDir == "" {
						pDir = info.dir
					}
				}
			}
			id := pName + "@" + name
			pIface := map[string]interface{}{}
			var ver string
			if pDir != "" {
				pIface, ver = readPluginInterfaceMeta(pDir, pName, cat)
			} else {
				pIface["displayName"] = pName
				if cat != "" {
					pIface["category"] = cat
				}
			}
			if localVer == "" {
				localVer = ver
			}
			isEnabled := true
			if v, ok := enabledMap[id]; ok {
				isEnabled = v
			} else if v, ok := enabledMap[pName+"@"+name]; ok {
				isEnabled = v
			}
			plugins = append(plugins, codexPluginEntry{
				ID:           id,
				Name:         pName,
				LocalVersion: localVer,
				Installed:    installed,
				Enabled:      isEnabled,
				Interface:    pIface,
			})
		}
		markets = append(markets, codexMarketplaceEntry{
			Name:      name,
			Path:      used,
			Interface: iface,
			Plugins:   plugins,
		})
	}

	// 1. Codex's bundled local marketplace (~/.codex/.tmp/plugins)
	addMarketplaceFromRoot(filepath.Join(home, ".codex", ".tmp", "plugins"))
	// 2. Any user-added marketplaces under ~/.codex/plugins/marketplaces/*
	if entries, err := os.ReadDir(filepath.Join(home, ".codex", "plugins", "marketplaces")); err == nil {
		for _, e := range entries {
			if e.IsDir() {
				addMarketplaceFromRoot(filepath.Join(home, ".codex", "plugins", "marketplaces", e.Name()))
			}
		}
	}
	// 3. Marketplaces installed from Codex' remote catalog (~/.codex/plugins/cache/<marketplace>/...), such as
	// "openai-curated-remote". These are separate from local marketplaces even when plugin names match.
	cacheKeys := make([]string, 0, len(installedCache))
	for ck := range installedCache {
		cacheKeys = append(cacheKeys, ck)
	}
	sort.Strings(cacheKeys)
	for _, ck := range cacheKeys {
		if seenMarkets[ck] {
			continue
		}
		mMap := installedCache[ck]
		plugins := make([]codexPluginEntry, 0, len(mMap))
		for pName, info := range mMap {
			pIface, ver := readPluginInterfaceMeta(info.dir, pName, "")
			lv := info.version
			if lv == "" {
				lv = ver
			}
			id := pName + "@" + ck
			isEnabled := true
			if v, ok := enabledMap[id]; ok {
				isEnabled = v
			}
			plugins = append(plugins, codexPluginEntry{
				ID:           id,
				Name:         pName,
				LocalVersion: lv,
				Installed:    true,
				Enabled:      isEnabled,
				Interface:    pIface,
			})
		}
		sort.Slice(plugins, func(i, j int) bool { return plugins[i].Name < plugins[j].Name })
		markets = append(markets, codexMarketplaceEntry{
			Name:      ck,
			Interface: map[string]interface{}{"displayName": ck},
			Plugins:   plugins,
		})
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true,
		"source":  "local-fast",
		"result": map[string]interface{}{
			"marketplaces":          markets,
			"marketplaceLoadErrors": loadErrors,
		},
	})
}
