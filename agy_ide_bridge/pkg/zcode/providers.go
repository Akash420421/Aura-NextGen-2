package zcode

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"gemini-server/pkg/androiddns"
)

// ProviderConfigFile matches ZCode's strict ~/.zcode/v2/provider_config.json schema (schemaVersion: 1).
type ProviderConfigFile struct {
	SchemaVersion int                `json:"schemaVersion"`
	Config        ProviderConfigBody `json:"config"`
}

type ProviderConfigBody struct {
	ProviderOrder       []string               `json:"providerOrder"`
	ProviderConfigRules ProviderConfigRules    `json:"providerConfigRules"`
	ModelConfigRules    ModelConfigRules       `json:"modelConfigRules"`
	DefaultSelection    *DefaultModelSelection `json:"defaultModelSelection,omitempty"`
}

type ProviderConfigRules struct {
	ProviderRules []ProviderRule `json:"providerRules"`
}

type ModelConfigRules struct {
	ProviderModelRules       []json.RawMessage `json:"providerModelRules"`
	ManualProviderModelRules []json.RawMessage `json:"manualProviderModelRules"`
}

type DefaultModelSelection struct {
	ProviderID string `json:"providerId"`
	ModelID    string `json:"modelId"`
}

type ProviderRule struct {
	ProviderID   string             `json:"providerId"`
	TemplateID   *string            `json:"templateId"`
	ProviderName string             `json:"providerName"`
	Enabled      bool               `json:"enabled"`
	Config       ProviderRuleConfig `json:"config"`
}

type ProviderRuleConfig struct {
	Group            string         `json:"group"`
	Logo             *ProviderLogo  `json:"logo,omitempty"`
	Access           ProviderAccess `json:"access"`
	API              ProviderAPI    `json:"api"`
	PersonalModelIDs []string       `json:"personalModelIds"`
	ModelOrder       []string       `json:"modelOrder"`
	Visibility       string         `json:"visibility"`
}

type ProviderLogo struct {
	Type string `json:"type"`
	Key  string `json:"key"`
}

type ProviderAccess struct {
	Type                string `json:"type"` // "api-key" | "zhipu-coding-plan-api-key"
	APIKey              string `json:"apiKey"`
	APIKeyManagementURL string `json:"apiKeyManagementUrl,omitempty"`
}

type ProviderAPI struct {
	Type    string            `json:"type"` // "anthropic-messages" | "openai-chat-completions" | "openai-responses" | "google-generative-ai"
	BaseURL string            `json:"baseUrl"`
	Headers map[string]string `json:"headers,omitempty"`
}

// PublicProviderView never exposes raw API keys over HTTP.
type PublicProviderView struct {
	ProviderID string   `json:"provider_id"`
	TemplateID string   `json:"template_id,omitempty"`
	Name       string   `json:"name"`
	Enabled    bool     `json:"enabled"`
	APIType    string   `json:"api_type"`
	AccessType string   `json:"access_type"`
	BaseURL    string   `json:"base_url"`
	APIKeyHint string   `json:"api_key_hint,omitempty"`
	HasKey     bool     `json:"has_key"`
	Models     []string `json:"models"`
}

type BuiltinTemplateSummary struct {
	TemplateID string   `json:"template_id"`
	Name       string   `json:"name"`
	APIType    string   `json:"api_type"`
	AccessType string   `json:"access_type"`
	BaseURL    string   `json:"base_url"`
	Models     []string `json:"models"`
	DocsURL    string   `json:"docs_url,omitempty"`
}

func maskAPIKey(k string) string {
	k = strings.TrimSpace(k)
	if len(k) == 0 {
		return ""
	}
	if len(k) <= 8 {
		return strings.Repeat("*", len(k))
	}
	return k[:4] + "…" + k[len(k)-4:]
}

func (m *Manager) providerConfigPath() string {
	if env := strings.TrimSpace(os.Getenv("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE")); env != "" {
		return env
	}
	return filepath.Join(m.stateRoot(), "provider_config.json")
}

func emptyProviderConfig() ProviderConfigFile {
	return ProviderConfigFile{
		SchemaVersion: 1,
		Config: ProviderConfigBody{
			ProviderOrder:       []string{},
			ProviderConfigRules: ProviderConfigRules{ProviderRules: []ProviderRule{}},
			ModelConfigRules: ModelConfigRules{
				ProviderModelRules:       []json.RawMessage{},
				ManualProviderModelRules: []json.RawMessage{},
			},
		},
	}
}

func (m *Manager) loadProviderConfig() ProviderConfigFile {
	raw, err := os.ReadFile(m.providerConfigPath())
	if err != nil {
		return emptyProviderConfig()
	}
	var cfg ProviderConfigFile
	if json.Unmarshal(raw, &cfg) != nil || cfg.SchemaVersion == 0 {
		return emptyProviderConfig()
	}
	if cfg.Config.ProviderOrder == nil {
		cfg.Config.ProviderOrder = []string{}
	}
	if cfg.Config.ProviderConfigRules.ProviderRules == nil {
		cfg.Config.ProviderConfigRules.ProviderRules = []ProviderRule{}
	}
	if cfg.Config.ModelConfigRules.ProviderModelRules == nil {
		cfg.Config.ModelConfigRules.ProviderModelRules = []json.RawMessage{}
	}
	if cfg.Config.ModelConfigRules.ManualProviderModelRules == nil {
		cfg.Config.ModelConfigRules.ManualProviderModelRules = []json.RawMessage{}
	}
	return cfg
}

func (m *Manager) saveProviderConfig(cfg ProviderConfigFile) error {
	p := m.providerConfigPath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return err
	}
	if cfg.SchemaVersion == 0 {
		cfg.SchemaVersion = 1
	}
	b, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, append(b, '\n'), 0600); err != nil {
		return err
	}
	return os.Rename(tmp, p)
}

func (m *Manager) loadBuiltinTemplates() []BuiltinTemplateSummary {
	_, _, cfgPath, _ := m.ResolveRuntime()
	if cfgPath == "" {
		return nil
	}
	raw, err := os.ReadFile(cfgPath)
	if err != nil {
		return nil
	}
	var doc struct {
		Config struct {
			ProviderConfigRules struct {
				TemplateRules []struct {
					TemplateID      string            `json:"templateId"`
					TemplateNameMap map[string]string `json:"templateNameMap"`
					Config          struct {
						Access struct {
							Type                string `json:"type"`
							APIKeyManagementURL string `json:"apiKeyManagementUrl"`
						} `json:"access"`
						API struct {
							Type    string `json:"type"`
							BaseURL string `json:"baseUrl"`
						} `json:"api"`
						BuiltinModelIDs []string `json:"builtinModelIds"`
					} `json:"config"`
				} `json:"templateRules"`
			} `json:"providerConfigRules"`
		} `json:"config"`
	}
	if json.Unmarshal(raw, &doc) != nil {
		return nil
	}
	out := make([]BuiltinTemplateSummary, 0, len(doc.Config.ProviderConfigRules.TemplateRules))
	for _, r := range doc.Config.ProviderConfigRules.TemplateRules {
		if r.TemplateID == "" || r.Config.API.BaseURL == "" {
			continue
		}
		name := r.TemplateNameMap["en-US"]
		if name == "" {
			name = r.TemplateNameMap["zh-CN"]
		}
		if name == "" {
			name = r.TemplateID
		}
		out = append(out, BuiltinTemplateSummary{
			TemplateID: r.TemplateID,
			Name:       name,
			APIType:    r.Config.API.Type,
			AccessType: r.Config.Access.Type,
			BaseURL:    r.Config.API.BaseURL,
			Models:     r.Config.BuiltinModelIDs,
			DocsURL:    r.Config.Access.APIKeyManagementURL,
		})
	}
	return out
}

func (m *Manager) handleProviders(w http.ResponseWriter, r *http.Request, tail string) {
	switch {
	case tail == "" && r.Method == http.MethodGet:
		cfg := m.loadProviderConfig()
		views := make([]PublicProviderView, 0, len(cfg.Config.ProviderConfigRules.ProviderRules))
		for _, pr := range cfg.Config.ProviderConfigRules.ProviderRules {
			tpl := ""
			if pr.TemplateID != nil {
				tpl = *pr.TemplateID
			}
			views = append(views, PublicProviderView{
				ProviderID: pr.ProviderID,
				TemplateID: tpl,
				Name:       pr.ProviderName,
				Enabled:    pr.Enabled,
				APIType:    pr.Config.API.Type,
				AccessType: pr.Config.Access.Type,
				BaseURL:    pr.Config.API.BaseURL,
				APIKeyHint: maskAPIKey(pr.Config.Access.APIKey),
				HasKey:     strings.TrimSpace(pr.Config.Access.APIKey) != "",
				Models:     pr.Config.PersonalModelIDs,
			})
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"success":           true,
			"providers":         views,
			"default_selection": cfg.Config.DefaultSelection,
			"templates":         m.loadBuiltinTemplates(),
		})

	case tail == "" && r.Method == http.MethodPost:
		var body struct {
			ProviderID  string   `json:"provider_id"`
			TemplateID  string   `json:"template_id"`
			Name        string   `json:"name"`
			BaseURL     string   `json:"base_url"`
			APIType     string   `json:"api_type"`
			AccessType  string   `json:"access_type"`
			APIKey      string   `json:"api_key"`
			Models      []string `json:"models"`
			Enabled     *bool    `json:"enabled"`
			SetDefault  bool     `json:"set_default"`
			DefaultMod  string   `json:"default_model"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid request body"})
			return
		}
		cfg := m.loadProviderConfig()
		explicitID := strings.TrimSpace(body.ProviderID)
		id := explicitID
		if id == "" {
			baseID := sanitizeProviderID(body.Name)
			if baseID == "" {
				baseID = "custom-provider"
			}
			id = uniqueProviderID(cfg, baseID)
		}
		if id == "" || strings.HasPrefix(id, "account:") {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "valid provider_id is required"})
			return
		}
		var existing *ProviderRule
		for i := range cfg.Config.ProviderConfigRules.ProviderRules {
			if cfg.Config.ProviderConfigRules.ProviderRules[i].ProviderID == id {
				existing = &cfg.Config.ProviderConfigRules.ProviderRules[i]
				break
			}
		}
		apiKey := strings.TrimSpace(body.APIKey)
		if apiKey == "" && existing != nil {
			apiKey = existing.Config.Access.APIKey
		}
		if apiKey == "" {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "api_key is required"})
			return
		}
		baseURL := strings.TrimRight(strings.TrimSpace(body.BaseURL), "/")
		if baseURL == "" {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "base_url is required"})
			return
		}
		apiType := strings.TrimSpace(body.APIType)
		if apiType == "" {
			apiType = "anthropic-messages"
		}
		accessType := strings.TrimSpace(body.AccessType)
		if accessType == "" {
			accessType = "api-key"
		}
		models := cleanModelList(body.Models)
		if len(models) == 0 && existing != nil {
			models = existing.Config.PersonalModelIDs
		}
		if len(models) == 0 {
			models = []string{"GLM-5.4"}
		}
		name := strings.TrimSpace(body.Name)
		if name == "" {
			name = id
		}
		var tplPtr *string
		if t := strings.TrimSpace(body.TemplateID); t != "" {
			tplPtr = &t
		}
		enabled := true
		if existing != nil {
			enabled = existing.Enabled
		}
		if body.Enabled != nil {
			enabled = *body.Enabled
		}
		rule := ProviderRule{
			ProviderID:   id,
			TemplateID:   tplPtr,
			ProviderName: name,
			Enabled:      enabled,
			Config: ProviderRuleConfig{
				Group: "standard-personal",
				Logo:  &ProviderLogo{Type: "builtin", Key: inferLogoKey(id, baseURL)},
				Access: ProviderAccess{
					Type:   accessType,
					APIKey: apiKey,
				},
				API: ProviderAPI{
					Type:    apiType,
					BaseURL: baseURL,
					Headers: map[string]string{},
				},
				PersonalModelIDs: models,
				ModelOrder:       models,
				Visibility:       "visible",
			},
		}
		if existing != nil {
			*existing = rule
		} else {
			cfg.Config.ProviderConfigRules.ProviderRules = append(cfg.Config.ProviderConfigRules.ProviderRules, rule)
			cfg.Config.ProviderOrder = append(cfg.Config.ProviderOrder, id)
		}
		if body.SetDefault || cfg.Config.DefaultSelection == nil {
			defModel := strings.TrimSpace(body.DefaultMod)
			if defModel == "" {
				defModel = models[0]
			}
			cfg.Config.DefaultSelection = &DefaultModelSelection{
				ProviderID: id,
				ModelID:    defModel,
			}
		}
		if err := m.saveProviderConfig(cfg); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if m.Running() {
			m.Stop()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "provider_id": id, "default_selection": cfg.Config.DefaultSelection})

	case tail == "default" && r.Method == http.MethodPost:
		var body struct {
			ProviderID string `json:"provider_id"`
			ModelID    string `json:"model_id"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil || body.ProviderID == "" || body.ModelID == "" {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "provider_id and model_id required"})
			return
		}
		cfg := m.loadProviderConfig()
		cfg.Config.DefaultSelection = &DefaultModelSelection{
			ProviderID: strings.TrimSpace(body.ProviderID),
			ModelID:    strings.TrimSpace(body.ModelID),
		}
		if err := m.saveProviderConfig(cfg); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if m.Running() {
			m.Stop()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "default_selection": cfg.Config.DefaultSelection})

	case tail == "test" && r.Method == http.MethodPost:
		m.handleProviderTest(w, r)

	case strings.HasSuffix(tail, "/toggle") && r.Method == http.MethodPost:
		id := strings.TrimSpace(strings.TrimSuffix(tail, "/toggle"))
		var body struct {
			Enabled bool `json:"enabled"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"enabled\"}"})
			return
		}
		cfg := m.loadProviderConfig()
		found := false
		for i := range cfg.Config.ProviderConfigRules.ProviderRules {
			if cfg.Config.ProviderConfigRules.ProviderRules[i].ProviderID == id {
				cfg.Config.ProviderConfigRules.ProviderRules[i].Enabled = body.Enabled
				found = true
				break
			}
		}
		if !found {
			writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "provider not found"})
			return
		}
		if err := m.saveProviderConfig(cfg); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if m.Running() {
			m.Stop()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "provider_id": id, "enabled": body.Enabled})

	case tail != "" && r.Method == http.MethodDelete:
		id := strings.TrimSpace(tail)
		cfg := m.loadProviderConfig()
		filteredRules := make([]ProviderRule, 0, len(cfg.Config.ProviderConfigRules.ProviderRules))
		for _, pr := range cfg.Config.ProviderConfigRules.ProviderRules {
			if pr.ProviderID != id {
				filteredRules = append(filteredRules, pr)
			}
		}
		cfg.Config.ProviderConfigRules.ProviderRules = filteredRules
		filteredOrder := make([]string, 0, len(cfg.Config.ProviderOrder))
		for _, p := range cfg.Config.ProviderOrder {
			if p != id {
				filteredOrder = append(filteredOrder, p)
			}
		}
		cfg.Config.ProviderOrder = filteredOrder
		if cfg.Config.DefaultSelection != nil && cfg.Config.DefaultSelection.ProviderID == id {
			cfg.Config.DefaultSelection = nil
		}
		if err := m.saveProviderConfig(cfg); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if m.Running() {
			m.Stop()
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})

	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown providers endpoint"})
	}
}

func (m *Manager) handleProviderTest(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ProviderID string `json:"provider_id"`
		BaseURL    string `json:"base_url"`
		APIType    string `json:"api_type"`
		APIKey     string `json:"api_key"`
		Model      string `json:"model"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid body"})
		return
	}
	apiKey := strings.TrimSpace(body.APIKey)
	baseURL := strings.TrimRight(strings.TrimSpace(body.BaseURL), "/")
	apiType := strings.TrimSpace(body.APIType)
	if body.ProviderID != "" {
		cfg := m.loadProviderConfig()
		for _, pr := range cfg.Config.ProviderConfigRules.ProviderRules {
			if pr.ProviderID == body.ProviderID {
				if apiKey == "" {
					apiKey = pr.Config.Access.APIKey
				}
				if baseURL == "" {
					baseURL = pr.Config.API.BaseURL
				}
				if apiType == "" {
					apiType = pr.Config.API.Type
				}
				break
			}
		}
	}
	if baseURL == "" || apiKey == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "ok": false, "error": "base_url and api_key required"})
		return
	}
	model := strings.TrimSpace(body.Model)
	if model == "" {
		model = "GLM-5.4"
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	client := androiddns.NewIPv4FirstHTTPClient(15 * time.Second)
	started := time.Now()
	var targetURL string
	var payload []byte
	var req *http.Request
	var err error
	if apiType == "anthropic-messages" {
		targetURL = baseURL + "/v1/messages"
		if strings.HasSuffix(baseURL, "/v1") || strings.HasSuffix(baseURL, "/anthropic") {
			if strings.HasSuffix(baseURL, "/anthropic") {
				targetURL = baseURL + "/v1/messages"
			} else {
				targetURL = baseURL + "/messages"
			}
		}
		payload, _ = json.Marshal(map[string]interface{}{
			"model":      model,
			"max_tokens": 8,
			"messages":   []map[string]string{{"role": "user", "content": "ping"}},
		})
		req, err = http.NewRequestWithContext(ctx, http.MethodPost, targetURL, bytes.NewReader(payload))
		if err == nil {
			req.Header.Set("x-api-key", apiKey)
			req.Header.Set("anthropic-version", "2023-06-01")
		}
	} else {
		targetURL = strings.TrimSuffix(baseURL, "/v1") + "/v1/models"
		req, err = http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
		if err == nil {
			req.Header.Set("Authorization", "Bearer "+apiKey)
		}
	}
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "ok": false, "error": err.Error()})
		return
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	latency := time.Since(started).Milliseconds()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "ok": false, "error": err.Error(), "latency_ms": latency})
		return
	}
	defer resp.Body.Close()
	ok := resp.StatusCode >= 200 && resp.StatusCode < 300
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":    true,
		"ok":         ok,
		"status":     resp.StatusCode,
		"latency_ms": latency,
		"url":        targetURL,
	})
}

func cleanModelList(in []string) []string {
	seen := map[string]bool{}
	out := make([]string, 0, len(in))
	for _, s := range in {
		t := strings.TrimSpace(s)
		if t == "" || seen[t] {
			continue
		}
		seen[t] = true
		out = append(out, t)
	}
	return out
}

func sanitizeProviderID(name string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(strings.TrimSpace(name)) {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9'):
			b.WriteRune(r)
		case r == '-' || r == '_' || r == ' ':
			b.WriteByte('-')
		}
	}
	return strings.Trim(b.String(), "-")
}

func uniqueProviderID(cfg ProviderConfigFile, base string) string {
	exists := map[string]bool{}
	for _, pr := range cfg.Config.ProviderConfigRules.ProviderRules {
		exists[pr.ProviderID] = true
	}
	if !exists[base] {
		return base
	}
	for i := 2; i < 1000; i++ {
		cand := base + "-" + strings.TrimSpace(strconv.Itoa(i))
		if !exists[cand] {
			return cand
		}
	}
	return base
}

func inferLogoKey(id, baseURL string) string {
	low := strings.ToLower(id + " " + baseURL)
	switch {
	case strings.Contains(low, "bigmodel"):
		return "bigmodel"
	case strings.Contains(low, "z.ai") || strings.Contains(low, "zai"):
		return "zai"
	case strings.Contains(low, "deepseek"):
		return "deepseek"
	case strings.Contains(low, "openrouter"):
		return "openrouter"
	case strings.Contains(low, "anthropic") || strings.Contains(low, "claude"):
		return "anthropic"
	case strings.Contains(low, "openai"):
		return "openai"
	default:
		return "zai"
	}
}
