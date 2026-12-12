package codex

import (
	"bytes"
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

// Custom providers: OpenAI Responses-compatible APIs (Sail, OpenRouter, a company gateway, a local server…) a Codex
// chat can run on instead of the ChatGPT login. In the app a chat's model is "@<provider id>/<model id>"; the bridge
// turns that into Codex's own per-thread settings: `modelProvider` "agy_<id>" plus a `config` override holding the
// provider's endpoint, key and a model catalog (context window, reasoning efforts, images) for its models. Nothing is
// written to ~/.codex/config.toml, so the ChatGPT login, a terminal `codex` and the other chats are never touched.
//
// Codex remembers a thread's provider and refuses to resume it when that provider is not configured, so every
// thread/start, thread/resume and thread/fork (also the bridge's own re-subscribe before a turn) carries the
// providers. A thread cannot change provider; moving a chat to another provider forks it (POST /providers/switch).

//go:embed base_instructions.md
var baseInstructions string // Codex's own prompt for models it has no instructions of its own for (Apache-2.0, openai/codex)

const (
	providerPrefix = "agy_"
	// unknownContext is the context window Codex itself assumes for a model it knows nothing about
	unknownContext = 272000
)

// ProviderModel is one model of a provider.
type ProviderModel struct {
	ID   string `json:"id"`
	Name string `json:"name,omitempty"`
	// ContextLength is the model's context window in tokens (0 = the provider's default, else Codex's 272k).
	ContextLength int64 `json:"context_length,omitempty"`
	MaxOutput     int64 `json:"max_output_tokens,omitempty"`
	// Efforts are the reasoning efforts the model takes (empty: no reasoning parameter is sent at all).
	Efforts       []string `json:"efforts,omitempty"`
	DefaultEffort string   `json:"default_effort,omitempty"`
	// Images: the model reads images.
	Images bool `json:"images,omitempty"`
	// Detected names where a fetched model's capabilities came from ("endpoint", "models.dev"); not saved.
	Detected string `json:"detected,omitempty"`
}

// Provider is an OpenAI Responses-compatible endpoint (Codex calls {base_url}/responses).
type Provider struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	BaseURL string `json:"base_url"`
	APIKey  string `json:"api_key,omitempty"`
	// EnvKey: the key is read by Codex from this environment variable instead (imported from config.toml).
	EnvKey  string            `json:"env_key,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
	// Query is added to every request URL (Azure's api-version, …).
	Query map[string]string `json:"query_params,omitempty"`
	// OfficialClient sends the Codex CLI's own client name (originator and User-Agent "codex_cli_rs") to this
	// provider instead of "antigem", for relays that only let official Codex clients in.
	OfficialClient bool `json:"official_client,omitempty"`
	// MaxRetries: 0 = Codex's default, -1 = never retry, otherwise 1..10.
	MaxRetries int `json:"max_retries,omitempty"`
	// IdleTimeoutSec ends a reply whose stream sent nothing for this long (0 = Codex's default).
	IdleTimeoutSec int `json:"idle_timeout_sec,omitempty"`
	// DefaultContext applies to models that have no context window of their own.
	DefaultContext int64 `json:"default_context,omitempty"`
	// ConfigID is the id this provider had in config.toml when it was imported: chats started on it there are
	// served by this provider too.
	ConfigID string          `json:"config_id,omitempty"`
	Models   []ProviderModel `json:"models"`
}

type providersFile struct {
	Providers []Provider `json:"providers"`
	// CatalogExtra: fields this Codex version requires in a model catalog entry that the bridge does not write by
	// itself, learned from Codex's parse errors (the values come from Codex's own model cache).
	CatalogExtra map[string]json.RawMessage `json:"catalog_extra,omitempty"`
}

// ModelCaps is what a model list entry (or the models.dev catalog) says about one model; nil / 0 = not known.
type ModelCaps struct {
	Images, Reasoning *bool
	Context, Output   int64
	Detected          string
}

var (
	providerIDRe = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,39}$`)
	headerNameRe = regexp.MustCompile(`^[A-Za-z0-9-]+$`)
	envNameRe    = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	nonSlugRe    = regexp.MustCompile(`[^a-z0-9]+`)
	missingField = regexp.MustCompile("missing field `([A-Za-z0-9_]+)`")
	// effortOrder sorts a model's efforts from least to most
	effortOrder = []string{"none", "minimal", "low", "medium", "high", "xhigh", "max"}
)

func (m *Manager) codexHome() string {
	if h := strings.TrimSpace(os.Getenv("CODEX_HOME")); h != "" {
		return h
	}
	return filepath.Join(m.HomeDir, ".codex")
}

func (m *Manager) providersPath() string { return filepath.Join(m.codexHome(), "agy_providers.json") }

func (m *Manager) catalogPath(id string) string {
	return filepath.Join(m.codexHome(), "agy_providers", id+".catalog.json")
}

// loadProvidersLocked returns the saved providers (read once, then kept). Callers never change what it returns.
func (m *Manager) loadProvidersLocked() *providersFile {
	if m.provCache != nil {
		return m.provCache
	}
	f := &providersFile{}
	if raw, err := os.ReadFile(m.providersPath()); err == nil {
		_ = json.Unmarshal(raw, f)
	}
	m.provCache = f
	return f
}

func (m *Manager) saveProvidersLocked(f *providersFile) error {
	if err := writePrivateJSON(m.providersPath(), f); err != nil {
		return err
	}
	m.provCache = f
	m.catalogFresh = map[string]bool{}
	return nil
}

func writePrivateJSON(path string, v interface{}) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	return writePrivate(path, data)
}

func writePrivate(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// providers is a snapshot of the saved providers.
func (m *Manager) providers() []Provider {
	m.provMu.Lock()
	defer m.provMu.Unlock()
	return append([]Provider(nil), m.loadProvidersLocked().Providers...)
}

func findProvider(list []Provider, id string) (Provider, bool) {
	for _, p := range list {
		if p.ID == id {
			return p, true
		}
	}
	return Provider{}, false
}

// managedOf is the provider behind Codex provider id cp: "agy_<id>", or the config.toml id it was imported from.
func managedOf(list []Provider, cp string) (Provider, bool) {
	if cp == "" {
		return Provider{}, false
	}
	for _, p := range list {
		if providerPrefix+p.ID == cp || (p.ConfigID != "" && p.ConfigID == cp) {
			return p, true
		}
	}
	return Provider{}, false
}

// ParseModelRef splits "@provider/model" into its parts; ok is false for a model of Codex's own provider.
func ParseModelRef(ref string) (providerID, model string, ok bool) {
	if !strings.HasPrefix(ref, "@") {
		return "", "", false
	}
	providerID, model, ok = strings.Cut(ref[1:], "/")
	return providerID, model, ok && providerID != "" && model != ""
}

func (p Provider) model(id string) (ProviderModel, bool) {
	for _, md := range p.Models {
		if md.ID == id {
			return md, true
		}
	}
	return ProviderModel{ID: id}, false
}

// officialOriginator is the Codex CLI's own client name.
const officialOriginator = "codex_cli_rs"

var clientSuffixRe = regexp.MustCompile(` \((?:antigem|aura); [^)]*\)$`)

// officialUserAgent is the User-Agent the Codex CLI sends itself: app-server's own one (version, OS, terminal) with
// its client name parts taken out, else one made from `codex --version` (before app-server has started).
func (m *Manager) officialUserAgent() string {
	m.mu.Lock()
	info := m.initInfo
	m.mu.Unlock()
	var init struct {
		UserAgent string `json:"userAgent"`
	}
	if len(info) > 0 && json.Unmarshal(info, &init) == nil {
		for _, prefix := range []string{"aura/", "antigem/"} {
			if rest, ok := strings.CutPrefix(init.UserAgent, prefix); ok {
				return officialOriginator + "/" + clientSuffixRe.ReplaceAllString(rest, "")
			}
		}
	}
	version := ""
	if bin, err := m.ResolveBinary(); err == nil {
		version = m.Version(bin)
	}
	if version == "" {
		version = "0.0.0"
	}
	return officialOriginator + "/" + version
}

// providerHeaders is p's own headers plus, with OfficialClient on, the Codex CLI's originator and User-Agent (a
// header of the same name set by hand wins).
func providerHeaders(p Provider, userAgent string) map[string]string {
	if !p.OfficialClient {
		return p.Headers
	}
	official := map[string]string{"originator": officialOriginator, "User-Agent": userAgent}
	out := map[string]string{}
	for k, v := range p.Headers {
		out[k] = v
		for name := range official {
			if strings.EqualFold(k, name) {
				delete(official, name)
			}
		}
	}
	for k, v := range official {
		out[k] = v
	}
	return out
}

// providerDef is the provider as Codex's [model_providers.<id>] table (userAgent: see providerHeaders).
func providerDef(p Provider, userAgent string) map[string]interface{} {
	d := map[string]interface{}{"name": p.Name, "base_url": p.BaseURL, "wire_api": "responses"}
	switch {
	case p.APIKey != "":
		d["experimental_bearer_token"] = p.APIKey
	case p.EnvKey != "":
		d["env_key"] = p.EnvKey
	}
	if h := providerHeaders(p, userAgent); len(h) > 0 {
		d["http_headers"] = h
	}
	if len(p.Query) > 0 {
		d["query_params"] = p.Query
	}
	switch {
	case p.MaxRetries < 0:
		d["request_max_retries"], d["stream_max_retries"] = 0, 0
	case p.MaxRetries > 0:
		d["request_max_retries"], d["stream_max_retries"] = p.MaxRetries, p.MaxRetries
	}
	if p.IdleTimeoutSec > 0 {
		d["stream_idle_timeout_ms"] = p.IdleTimeoutSec * 1000
	}
	return d
}

// ---------------------------------------------------------------- model catalog

func defaultEffortOf(md ProviderModel) string {
	if len(md.Efforts) == 0 {
		return ""
	}
	for _, e := range md.Efforts {
		if e == md.DefaultEffort {
			return e
		}
	}
	for _, e := range md.Efforts {
		if e == "medium" {
			return e
		}
	}
	return md.Efforts[(len(md.Efforts)-1)/2]
}

// catalogEntry is one model as Codex's model catalog (model_catalog_json) describes it.
func catalogEntry(p Provider, md ProviderModel, priority int, extra map[string]json.RawMessage) map[string]interface{} {
	ctx := md.ContextLength
	if ctx <= 0 {
		ctx = p.DefaultContext
	}
	if ctx <= 0 {
		ctx = unknownContext
	}
	levels := make([]map[string]string, 0, len(md.Efforts))
	for _, e := range md.Efforts {
		levels = append(levels, map[string]string{"effort": e, "description": e})
	}
	modalities := []string{"text"}
	if md.Images {
		modalities = append(modalities, "image")
	}
	name := md.Name
	if name == "" {
		name = md.ID
	}
	e := map[string]interface{}{
		"slug":                         md.ID,
		"display_name":                 name,
		"description":                  p.Name,
		"context_window":               ctx,
		"max_context_window":           ctx,
		"supported_reasoning_levels":   levels,
		"input_modalities":             modalities,
		"visibility":                   "list",
		"supported_in_api":             true,
		"priority":                     priority,
		"shell_type":                   "shell_command",
		"support_verbosity":            false,
		"truncation_policy":            map[string]interface{}{"mode": "bytes", "limit": 10000},
		"experimental_supported_tools": []string{},
		"base_instructions":            baseInstructions,
	}
	if d := defaultEffortOf(md); d != "" {
		e["default_reasoning_level"] = d
	}
	for k, v := range extra {
		if _, ok := e[k]; !ok {
			e[k] = v
		}
	}
	return e
}

// ensureCatalog writes provider p's model catalog (once per bridge run and after every change) and returns its path.
func (m *Manager) ensureCatalog(p Provider) (string, error) {
	path := m.catalogPath(p.ID)
	m.provMu.Lock()
	defer m.provMu.Unlock()
	if m.catalogFresh[p.ID] {
		if _, err := os.Stat(path); err == nil {
			return path, nil
		}
	}
	extra := m.loadProvidersLocked().CatalogExtra
	entries := make([]map[string]interface{}, 0, len(p.Models))
	for i, md := range p.Models {
		entries = append(entries, catalogEntry(p, md, i+1, extra))
	}
	data, err := json.Marshal(map[string]interface{}{"models": entries})
	if err != nil {
		return "", err
	}
	if err := writePrivate(path, data); err != nil {
		return "", err
	}
	m.catalogFresh[p.ID] = true
	return path, nil
}

// learnCatalogField handles Codex refusing a catalog for a field this bridge does not write: the field is taken
// from Codex's own model cache (written by the same Codex version) and kept for every catalog. False when msg is not
// that error or the value cannot be found.
func (m *Manager) learnCatalogField(msg string) bool {
	if !strings.Contains(msg, "model_catalog_json") {
		return false
	}
	mm := missingField.FindStringSubmatch(msg)
	if mm == nil {
		return false
	}
	field := mm[1]
	raw, err := os.ReadFile(filepath.Join(m.codexHome(), "models_cache.json"))
	if err != nil {
		return false
	}
	var cache struct {
		Models []map[string]json.RawMessage `json:"models"`
	}
	if json.Unmarshal(raw, &cache) != nil {
		return false
	}
	var val json.RawMessage
	for _, md := range cache.Models {
		if v, ok := md[field]; ok {
			val = v
			break
		}
	}
	if val == nil {
		return false
	}
	m.provMu.Lock()
	defer m.provMu.Unlock()
	cur := m.loadProvidersLocked()
	if _, had := cur.CatalogExtra[field]; had {
		return false
	}
	next := *cur
	next.CatalogExtra = map[string]json.RawMessage{field: val}
	for k, v := range cur.CatalogExtra {
		next.CatalogExtra[k] = v
	}
	if err := m.saveProvidersLocked(&next); err != nil {
		return false
	}
	m.addLog("custom providers: model catalogs now include field " + field)
	return true
}

// ---------------------------------------------------------------- requests and results

func jsonString(raw json.RawMessage) string {
	var s string
	if len(raw) == 0 || json.Unmarshal(raw, &s) != nil {
		return ""
	}
	return s
}

func mustJSON(v interface{}) json.RawMessage {
	b, _ := json.Marshal(v)
	return b
}

func (m *Manager) learnThread(tid, providerID string) {
	if tid == "" {
		return
	}
	m.provMu.Lock()
	m.threadProv[tid] = providerID
	m.provMu.Unlock()
}

// threadProvider is the managed provider id of thread tid ("" = Codex's own or another config.toml provider);
// ok is false when it could not be found out.
func (m *Manager) threadProvider(ctx context.Context, p *process, tid string) (string, bool) {
	if tid == "" {
		return "", false
	}
	m.provMu.Lock()
	id, known := m.threadProv[tid]
	m.provMu.Unlock()
	if known {
		return id, true
	}
	res, err := m.call(ctx, p, "thread/read", map[string]interface{}{"threadId": tid})
	if err != nil {
		return "", false
	}
	var read struct {
		Thread struct {
			ModelProvider string `json:"modelProvider"`
		} `json:"thread"`
	}
	if json.Unmarshal(res, &read) != nil {
		return "", false
	}
	pr, managed := managedOf(m.providers(), read.Thread.ModelProvider)
	if managed {
		id = pr.ID
	}
	m.learnThread(tid, id)
	return id, true
}

// providerError is a request the bridge refuses itself, answered like Codex's own errors (Codex is fine).
func providerError(format string, args ...interface{}) error {
	return &RPCError{Code: -32602, Message: fmt.Sprintf(format, args...)}
}

var threadMethods = map[string]bool{"thread/start": true, "thread/resume": true, "thread/fork": true}

// rewriteRequest adapts one request for the custom providers: "@provider/model" becomes the model and Codex's
// provider id, and threads on a custom provider get its settings and model catalog. noCatalog leaves the catalog
// out (Codex could not read it).
func (m *Manager) rewriteRequest(ctx context.Context, p *process, method string, params json.RawMessage, noCatalog bool) (json.RawMessage, error) {
	if method == "thread/list" {
		// Codex lists only the chats of the default provider unless asked for every provider
		obj := map[string]json.RawMessage{}
		if len(params) > 0 && json.Unmarshal(params, &obj) != nil {
			return params, nil
		}
		if _, set := obj["modelProviders"]; !set {
			obj["modelProviders"] = json.RawMessage("[]")
			return mustJSON(obj), nil
		}
		return params, nil
	}
	if !threadMethods[method] && method != "turn/start" && method != "thread/settings/update" {
		return params, nil
	}
	list := m.providers()
	if len(list) == 0 || len(params) == 0 {
		return params, nil
	}
	obj := map[string]json.RawMessage{}
	if json.Unmarshal(params, &obj) != nil {
		return params, nil
	}
	tid := jsonString(obj["threadId"])

	if !threadMethods[method] {
		// turn/start, thread/settings/update: the model of a custom provider goes without its "@provider/" part
		ref := jsonString(obj["model"])
		pid, model, custom := ParseModelRef(ref)
		if !custom {
			return params, nil
		}
		pr, ok := findProvider(list, pid)
		if !ok {
			return nil, providerError("the custom provider %q no longer exists: pick another model", pid)
		}
		m.provMu.Lock()
		cur, known := m.threadProv[tid]
		m.provMu.Unlock()
		if known && cur != pid {
			return nil, providerError("this chat runs on another provider than %s: send the message from the app to move it", pr.Name)
		}
		obj["model"] = mustJSON(model)
		md, _ := pr.model(model)
		noEffort := len(md.Efforts) == 0
		if noEffort {
			delete(obj, "effort")
		}
		if raw, ok := obj["collaborationMode"]; ok {
			var cm map[string]json.RawMessage
			if json.Unmarshal(raw, &cm) == nil {
				var st map[string]json.RawMessage
				if json.Unmarshal(cm["settings"], &st) == nil && st != nil {
					st["model"] = mustJSON(model)
					if noEffort {
						st["reasoning_effort"] = json.RawMessage("null")
					}
					cm["settings"] = mustJSON(st)
					obj["collaborationMode"] = mustJSON(cm)
				}
			}
		}
		return mustJSON(obj), nil
	}

	// thread/start, thread/resume, thread/fork: which provider the thread runs on
	var target *Provider
	if pid, model, custom := ParseModelRef(jsonString(obj["model"])); custom {
		pr, ok := findProvider(list, pid)
		if !ok {
			return nil, providerError("the custom provider %q no longer exists: pick another model", pid)
		}
		obj["model"] = mustJSON(model)
		obj["modelProvider"] = mustJSON(providerPrefix + pr.ID)
		target = &pr
	}
	unknown := false
	if target == nil {
		if cp := jsonString(obj["modelProvider"]); cp != "" {
			if pr, ok := managedOf(list, cp); ok {
				target = &pr
			}
		} else if method != "thread/start" {
			// a resume or a fork keeps the thread's own provider
			if pid, ok := m.threadProvider(ctx, p, tid); !ok {
				unknown = true
			} else if pid != "" {
				if pr, ok := findProvider(list, pid); ok {
					target = &pr
				}
			}
		}
	}
	// a new thread of Codex's own provider needs nothing; a resume or fork always gets the providers (its source may
	// run on one)
	if target == nil && !unknown && method == "thread/start" {
		return mustJSON(obj), nil
	}
	cfg := map[string]json.RawMessage{}
	if raw, ok := obj["config"]; ok && len(raw) > 0 && string(raw) != "null" {
		_ = json.Unmarshal(raw, &cfg)
	}
	provs := map[string]interface{}{}
	if raw, ok := cfg["model_providers"]; ok {
		_ = json.Unmarshal(raw, &provs)
	}
	ua := ""
	for _, pr := range list {
		if pr.OfficialClient && ua == "" {
			ua = m.officialUserAgent()
		}
		def := providerDef(pr, ua)
		provs[providerPrefix+pr.ID] = def
		if pr.ConfigID != "" {
			provs[pr.ConfigID] = def
		}
	}
	cfg["model_providers"] = mustJSON(provs)
	if target != nil && !noCatalog && len(target.Models) > 0 {
		if path, err := m.ensureCatalog(*target); err == nil {
			cfg["model_catalog_json"] = mustJSON(path)
		} else {
			m.addLog("custom providers: could not write the model catalog: " + err.Error())
		}
	}
	obj["config"] = mustJSON(cfg)
	return mustJSON(obj), nil
}

// callProv makes one app-server request with the custom providers applied to it and to its result.
func (m *Manager) callProv(ctx context.Context, p *process, method string, params json.RawMessage) (json.RawMessage, error) {
	noCatalog := false
	for attempt := 0; ; attempt++ {
		prm, err := m.rewriteRequest(ctx, p, method, params, noCatalog)
		if err != nil {
			return nil, err
		}
		var send interface{}
		if len(prm) > 0 && string(prm) != "null" {
			send = prm
		}
		res, err := m.call(ctx, p, method, send)
		var rpcErr *RPCError
		if err != nil && threadMethods[method] && errors.As(err, &rpcErr) && strings.Contains(rpcErr.Message, "model_catalog_json") && attempt < 5 {
			// a newer Codex wants a catalog field the bridge does not know: learn it, else go without the catalog
			if !m.learnCatalogField(rpcErr.Message) {
				if noCatalog {
					return nil, err
				}
				m.addLog("custom providers: Codex refused the model catalog, the chat runs without it: " + truncate(rpcErr.Message, 300))
				noCatalog = true
			}
			continue
		}
		if err != nil {
			return nil, err
		}
		return m.rewriteResult(method, res), nil
	}
}

// rewriteResult shows the model of a thread on a custom provider as "@provider/model", and remembers which provider
// each thread it sees runs on.
func (m *Manager) rewriteResult(method string, res json.RawMessage) json.RawMessage {
	if !threadMethods[method] && method != "thread/read" && method != "thread/list" {
		return res
	}
	list := m.providers()
	if len(list) == 0 || len(res) == 0 {
		return res
	}
	if method == "thread/list" && !bytes.Contains(res, []byte(`"modelProvider":"`+providerPrefix)) && !hasConfigIDs(list, res) {
		return res
	}
	var obj map[string]json.RawMessage
	if json.Unmarshal(res, &obj) != nil {
		return res
	}
	if method == "thread/list" {
		var data []json.RawMessage
		if json.Unmarshal(obj["data"], &data) != nil {
			return res
		}
		for i, t := range data {
			data[i] = m.fixThread(list, t)
		}
		obj["data"] = mustJSON(data)
		return mustJSON(obj)
	}
	if t, ok := obj["thread"]; ok {
		obj["thread"] = m.fixThread(list, t)
	}
	// thread/start, resume, fork also answer the thread's model and provider at the top
	if pr, ok := managedOf(list, jsonString(obj["modelProvider"])); ok {
		if model := jsonString(obj["model"]); model != "" && !strings.HasPrefix(model, "@") {
			obj["model"] = mustJSON("@" + pr.ID + "/" + model)
		}
	}
	return mustJSON(obj)
}

func hasConfigIDs(list []Provider, res []byte) bool {
	for _, p := range list {
		if p.ConfigID != "" && bytes.Contains(res, []byte(`"modelProvider":"`+p.ConfigID+`"`)) {
			return true
		}
	}
	return false
}

func (m *Manager) fixThread(list []Provider, raw json.RawMessage) json.RawMessage {
	var t map[string]json.RawMessage
	if json.Unmarshal(raw, &t) != nil {
		return raw
	}
	pr, managed := managedOf(list, jsonString(t["modelProvider"]))
	if !managed {
		m.learnThread(jsonString(t["id"]), "")
		return raw
	}
	m.learnThread(jsonString(t["id"]), pr.ID)
	if model := jsonString(t["model"]); model != "" && !strings.HasPrefix(model, "@") {
		t["model"] = mustJSON("@" + pr.ID + "/" + model)
		return mustJSON(t)
	}
	return raw
}

// defaultProvider is the provider Codex's own models run on (config.toml's model_provider, else "openai").
func (m *Manager) defaultProvider(ctx context.Context, p *process) string {
	res, err := m.call(ctx, p, "config/read", map[string]interface{}{"includeLayers": false})
	if err == nil {
		var read struct {
			Config struct {
				ModelProvider string `json:"model_provider"`
			} `json:"config"`
		}
		if json.Unmarshal(res, &read) == nil && read.Config.ModelProvider != "" {
			return read.Config.ModelProvider
		}
	}
	return "openai"
}

// ---------------------------------------------------------------- HTTP

// providerView is a provider as the app sees it: the key is never sent back.
type providerView struct {
	Provider
	APIKeyHint string `json:"api_key_hint,omitempty"`
}

func viewOf(p Provider) providerView {
	v := providerView{Provider: p}
	if k := p.APIKey; k != "" {
		v.APIKeyHint = "…" + k[max(0, len(k)-4):]
	}
	v.APIKey = ""
	if v.Models == nil {
		v.Models = []ProviderModel{}
	}
	return v
}

// configProvider is a provider of config.toml (set up by hand), offered for import.
type configProvider struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	BaseURL string `json:"base_url"`
	// Default: config.toml's model_provider is this one (every chat on Codex's own models goes to it).
	Default  bool `json:"default"`
	Imported bool `json:"imported"`
}

// builtinProviders are Codex's own provider ids (never offered for import).
var builtinProviders = map[string]bool{"openai": true, "oss": true, "ollama": true, "lmstudio": true, "ollama-chat": true}

// handleProviders routes /api/codex/providers[/...].
//
//	GET    /providers[?detect=1]       providers (keys masked); detect=1 adds config.toml's own providers
//	POST   /providers                  add {name, base_url, api_key, headers, query_params, models, …}
//	PUT    /providers/{id}             update (an empty api_key keeps the saved one)
//	DELETE /providers/{id}
//	POST   /providers/_test            {…provider, model} one short request to {base_url}/responses
//	POST   /providers/_fetch           {…provider} the endpoint's model list ({base_url}/models) with capabilities
//	POST   /providers/import-config    {"id", "chatgpt_default"} copy a config.toml provider (and its models) in
//	POST   /providers/switch           {"threadId", "model"} move a chat to the provider of model (forks it)
func (m *Manager) handleProviders(w http.ResponseWriter, r *http.Request, rest string) {
	id, action, _ := strings.Cut(rest, "/")
	switch {
	case id == "" && r.Method == http.MethodGet:
		list := m.providers()
		views := make([]providerView, 0, len(list))
		for _, p := range list {
			views = append(views, viewOf(p))
		}
		resp := map[string]interface{}{"success": true, "providers": views}
		if r.URL.Query().Get("detect") == "1" {
			ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
			found, def, err := m.configProviders(ctx, list)
			cancel()
			if err == nil {
				resp["config_providers"] = found
				if def != "" {
					resp["config_default"] = def
				}
			}
		}
		writeJSON(w, http.StatusOK, resp)
	case id == "" && r.Method == http.MethodPost:
		var p Provider
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&p); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "provider object required"})
			return
		}
		m.saveProvider(w, "", p)
	case id == "_test" && r.Method == http.MethodPost:
		var body struct {
			Provider
			Model string `json:"model"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "provider object required"})
			return
		}
		p := m.formProvider(body.Provider)
		if err := normalizeProvider(&p); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": ProviderTestResult{Error: err.Error()}})
			return
		}
		model := strings.TrimSpace(body.Model)
		if model == "" && len(p.Models) > 0 {
			model = p.Models[0].ID
		}
		if p.OfficialClient {
			p.Headers = providerHeaders(p, m.officialUserAgent())
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": testProvider(r.Context(), p, model)})
	case id == "_fetch" && r.Method == http.MethodPost:
		var p Provider
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&p); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "provider object required"})
			return
		}
		p = m.formProvider(p)
		if err := normalizeProvider(&p); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		if p.OfficialClient {
			p.Headers = providerHeaders(p, m.officialUserAgent())
		}
		models, err := m.fetchModels(r.Context(), p)
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "models": models})
	case id == "import-config" && r.Method == http.MethodPost:
		var body struct {
			ID             string `json:"id"`
			ChatGPTDefault bool   `json:"chatgpt_default"`
		}
		_ = json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&body)
		m.importConfigProvider(w, r, body.ID, body.ChatGPTDefault)
	case id == "switch" && r.Method == http.MethodPost:
		var body struct {
			ThreadID string `json:"threadId"`
			Model    string `json:"model"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&body); err != nil || body.ThreadID == "" {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "expected {\"threadId\", \"model\"}"})
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
		defer cancel()
		newID, forked, err := m.switchThread(ctx, body.ThreadID, body.Model)
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "threadId": newID, "forked": forked})
	case action == "" && r.Method == http.MethodPut:
		var p Provider
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&p); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "provider object required"})
			return
		}
		m.saveProvider(w, id, p)
	case action == "" && r.Method == http.MethodDelete:
		m.provMu.Lock()
		cur := m.loadProvidersLocked()
		next := *cur
		next.Providers = make([]Provider, 0, len(cur.Providers))
		for _, p := range cur.Providers {
			if p.ID != id {
				next.Providers = append(next.Providers, p)
			}
		}
		err := m.saveProvidersLocked(&next)
		m.provMu.Unlock()
		_ = os.Remove(m.catalogPath(id))
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "unknown providers endpoint"})
	}
}

// formProvider cleans a provider sent by the editor; an empty key falls back to the saved provider's key.
func (m *Manager) formProvider(p Provider) Provider {
	p.BaseURL = strings.TrimRight(strings.TrimSpace(p.BaseURL), "/")
	p.APIKey = strings.TrimSpace(p.APIKey)
	if p.APIKey == "" && p.ID != "" {
		if saved, ok := findProvider(m.providers(), p.ID); ok {
			p.APIKey = saved.APIKey
		}
	}
	return p
}

// normalizeProvider validates and cleans p (not its models).
func normalizeProvider(p *Provider) error {
	p.Name = strings.TrimSpace(p.Name)
	p.BaseURL = strings.TrimRight(strings.TrimSpace(p.BaseURL), "/")
	p.EnvKey = strings.TrimSpace(p.EnvKey)
	if u, err := url.Parse(p.BaseURL); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return errors.New("enter an http(s) base URL, e.g. https://api.example.com/v1")
	}
	if p.EnvKey != "" && !envNameRe.MatchString(p.EnvKey) {
		return fmt.Errorf("invalid environment variable name %q", p.EnvKey)
	}
	p.MaxRetries = max(min(p.MaxRetries, 10), -1)
	p.IdleTimeoutSec = max(p.IdleTimeoutSec, 0)
	p.DefaultContext = max(p.DefaultContext, 0)
	headers := map[string]string{}
	for k, v := range p.Headers {
		k, v = strings.TrimSpace(k), strings.TrimSpace(v)
		if k == "" {
			continue
		}
		if !headerNameRe.MatchString(k) || strings.ContainsAny(v, "\r\n") {
			return fmt.Errorf("invalid header %q", k)
		}
		headers[k] = v
	}
	p.Headers = headers
	query := map[string]string{}
	for k, v := range p.Query {
		if k = strings.TrimSpace(k); k != "" {
			query[k] = strings.TrimSpace(v)
		}
	}
	p.Query = query
	return nil
}

func normalizeModels(in []ProviderModel) ([]ProviderModel, error) {
	out := make([]ProviderModel, 0, len(in))
	seen := map[string]bool{}
	for _, md := range in {
		md.ID = strings.TrimSpace(md.ID)
		md.Name = strings.TrimSpace(md.Name)
		md.Detected = ""
		if md.ID == "" || seen[md.ID] {
			continue
		}
		if strings.ContainsAny(md.ID, " \t\r\n") {
			return nil, fmt.Errorf("model id %q must not contain spaces", md.ID)
		}
		md.ContextLength, md.MaxOutput = max(md.ContextLength, 0), max(md.MaxOutput, 0)
		md.Efforts = sortEfforts(md.Efforts)
		if md.DefaultEffort != "" && !contains(md.Efforts, md.DefaultEffort) {
			md.DefaultEffort = ""
		}
		seen[md.ID] = true
		out = append(out, md)
	}
	return out, nil
}

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}

// sortEfforts orders efforts from least to most (unknown names last) without duplicates.
func sortEfforts(in []string) []string {
	rank := func(e string) int {
		for i, o := range effortOrder {
			if o == e {
				return i
			}
		}
		return len(effortOrder)
	}
	out := make([]string, 0, len(in))
	for _, e := range in {
		e = strings.ToLower(strings.TrimSpace(e))
		if e != "" && !contains(out, e) {
			out = append(out, e)
		}
	}
	sort.SliceStable(out, func(i, j int) bool { return rank(out[i]) < rank(out[j]) })
	return out
}

// saveProvider adds (id == "") or updates provider p and replies with it.
func (m *Manager) saveProvider(w http.ResponseWriter, id string, p Provider) {
	p.APIKey = strings.TrimSpace(p.APIKey)
	if err := normalizeProvider(&p); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if p.Name == "" {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "a name is required"})
		return
	}
	models, err := normalizeModels(p.Models)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	p.Models = models

	m.provMu.Lock()
	defer m.provMu.Unlock()
	cur := m.loadProvidersLocked()
	next := *cur
	next.Providers = append([]Provider(nil), cur.Providers...)
	idx := -1
	for i, old := range next.Providers {
		if old.ID == id {
			idx = i
		}
	}
	if id != "" && idx < 0 {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown provider"})
		return
	}
	if idx >= 0 {
		p.ID = id
		if p.APIKey == "" {
			p.APIKey = next.Providers[idx].APIKey
		}
		p.ConfigID = next.Providers[idx].ConfigID
		next.Providers[idx] = p
	} else {
		p.ID = uniqueProviderID(next.Providers, p.Name)
		next.Providers = append(next.Providers, p)
	}
	if err := m.saveProvidersLocked(&next); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "provider": viewOf(p)})
}

func uniqueProviderID(existing []Provider, name string) string {
	base := strings.Trim(nonSlugRe.ReplaceAllString(strings.ToLower(name), "-"), "-")
	if len(base) > 30 {
		base = strings.Trim(base[:30], "-")
	}
	if base == "" {
		base = "provider"
	}
	taken := map[string]bool{}
	for _, p := range existing {
		taken[p.ID] = true
	}
	id := base
	for n := 2; taken[id] || !providerIDRe.MatchString(id); n++ {
		id = fmt.Sprintf("%s-%d", base, n)
	}
	return id
}

// ---------------------------------------------------------------- connection test

// ProviderTestResult is the answer of a connection test.
type ProviderTestResult struct {
	OK        bool   `json:"ok"`
	Status    int    `json:"status,omitempty"`
	LatencyMs int64  `json:"latency_ms,omitempty"`
	Model     string `json:"model,omitempty"`
	Reply     string `json:"reply,omitempty"`
	Error     string `json:"error,omitempty"`
	Hint      string `json:"hint,omitempty"`
	URL       string `json:"url,omitempty"`
}

func withQuery(rawURL string, q map[string]string) string {
	if len(q) == 0 {
		return rawURL
	}
	u, err := url.Parse(rawURL)
	if err != nil {
		return rawURL
	}
	v := u.Query()
	for k, val := range q {
		v.Set(k, val)
	}
	u.RawQuery = v.Encode()
	return u.String()
}

func setAuth(req *http.Request, p Provider) {
	key := p.APIKey
	if key == "" && p.EnvKey != "" {
		key = os.Getenv(p.EnvKey)
	}
	if key != "" {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	for k, v := range p.Headers {
		req.Header.Set(k, v)
	}
}

// testProvider sends one short Responses request the way Codex does (same URL, key and headers), so a wrong base
// URL, key or model id shows up here instead of in the middle of a chat.
func testProvider(ctx context.Context, p Provider, model string) ProviderTestResult {
	res := ProviderTestResult{Model: model, URL: p.BaseURL + "/responses"}
	if model == "" {
		res.Error = "add a model first (the test sends one short message to it)"
		return res
	}
	ctx, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	body := map[string]interface{}{"model": model, "input": "Reply with the single word: ok", "stream": false}
	// the least reasoning the model takes keeps the test quick
	if md, _ := p.model(model); len(md.Efforts) > 0 {
		body["reasoning"] = map[string]string{"effort": md.Efforts[0]}
	}
	payload, _ := json.Marshal(body)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, withQuery(res.URL, p.Query), bytes.NewReader(payload))
	if err != nil {
		res.Error = err.Error()
		return res
	}
	req.Header.Set("Content-Type", "application/json")
	setAuth(req, p)
	start := time.Now()
	resp, err := http.DefaultClient.Do(req)
	res.LatencyMs = time.Since(start).Milliseconds()
	if err != nil {
		res.Error = err.Error()
		res.Hint = "Cannot reach the server: check the base URL and your connection."
		return res
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	res.Status = resp.StatusCode
	var parsed struct {
		Object     string          `json:"object"`
		OutputText string          `json:"output_text"`
		Output     []responseItem  `json:"output"`
		Error      json.RawMessage `json:"error"`
	}
	_ = json.Unmarshal(data, &parsed)
	if resp.StatusCode/100 == 2 {
		if parsed.Output == nil && parsed.Object != "response" {
			res.Error = "HTTP 200 but not a Responses API answer: " + strings.TrimSpace(string(data[:min(len(data), 160)]))
			res.Hint = "Codex needs an endpoint that serves the OpenAI Responses API ({base_url}/responses), not only Chat Completions."
			return res
		}
		res.Reply = strings.TrimSpace(parsed.OutputText)
		for _, it := range parsed.Output {
			for _, c := range it.Content {
				if res.Reply == "" && c.Type == "output_text" {
					res.Reply = strings.TrimSpace(c.Text)
				}
			}
		}
		res.OK = true
		return res
	}
	msg := strings.TrimSpace(string(data[:min(len(data), 300)]))
	var obj struct {
		Message string `json:"message"`
	}
	if json.Unmarshal(parsed.Error, &obj) == nil && obj.Message != "" {
		msg = obj.Message
	}
	res.Error = fmt.Sprintf("HTTP %d: %s", resp.StatusCode, msg)
	switch resp.StatusCode {
	case 401, 403:
		res.Hint = "The key was refused: check the key (and any header the provider needs)."
	case 404:
		res.Hint = "Not found: Codex calls " + res.URL + ". The base URL usually ends in /v1, and the endpoint must serve the Responses API. Also check the model id."
	case 400, 422:
		res.Hint = "The provider rejected the request: check the model id."
	case 429:
		res.Hint = "Rate limited or out of credit."
	}
	return res
}

type responseItem struct {
	Type    string `json:"type"`
	Content []struct {
		Type string `json:"type"`
		Text string `json:"text"`
	} `json:"content"`
}

// ---------------------------------------------------------------- model list

func strOf(v interface{}) string {
	s, _ := v.(string)
	return strings.TrimSpace(s)
}

func objOf(v interface{}) map[string]interface{} {
	o, _ := v.(map[string]interface{})
	return o
}

func stringsOf(v interface{}) []string {
	arr, _ := v.([]interface{})
	var out []string
	for _, x := range arr {
		if s := strOf(x); s != "" {
			out = append(out, s)
		} else if o := objOf(x); o != nil {
			// [{"effort": "low"}] / [{"reasoningEffort": "low"}]
			for _, k := range []string{"effort", "reasoningEffort", "id", "name"} {
				if s := strOf(o[k]); s != "" {
					out = append(out, s)
					break
				}
			}
		}
	}
	return out
}

// effortsOf reads the reasoning efforts a list entry says its model takes, and its default.
func effortsOf(d map[string]interface{}) ([]string, string) {
	rs := objOf(d["reasoning"])
	for _, v := range []interface{}{rs["supported_efforts"], rs["efforts"], d["supported_reasoning_efforts"], d["reasoning_efforts"],
		d["supported_reasoning_levels"], d["supportedReasoningEfforts"], objOf(d["capabilities"])["reasoning_efforts"]} {
		if list := sortEfforts(stringsOf(v)); len(list) > 0 {
			def := strOf(rs["default_effort"])
			if def == "" {
				def = strOf(d["default_reasoning_effort"])
			}
			if def == "" {
				def = strOf(d["default_reasoning_level"])
			}
			return list, def
		}
	}
	return nil, ""
}

// fetchModels reads the endpoint's model list ({base_url}/models) and what each model can do: what the list says,
// then the models.dev catalog by model id (through OpenCode's copy, when the bridge runs OpenCode).
func (m *Manager) fetchModels(ctx context.Context, p Provider) ([]ProviderModel, error) {
	ctx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()
	listURL := p.BaseURL + "/models"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, withQuery(listURL, p.Query), nil)
	if err != nil {
		return nil, err
	}
	setAuth(req, p)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if resp.StatusCode/100 != 2 {
		return nil, fmt.Errorf("HTTP %d from %s: %s", resp.StatusCode, listURL, strings.TrimSpace(string(data[:min(len(data), 200)])))
	}
	var doc interface{}
	if err := json.Unmarshal(data, &doc); err != nil {
		return nil, fmt.Errorf("the model list at %s is not JSON", listURL)
	}
	var arr []interface{}
	switch t := doc.(type) {
	case []interface{}:
		arr = t
	case map[string]interface{}:
		for _, k := range []string{"data", "models", "items", "result"} {
			if a, ok := t[k].([]interface{}); ok {
				arr = a
				break
			}
		}
	}
	entries := make([]map[string]interface{}, 0, len(arr))
	for _, it := range arr {
		switch t := it.(type) {
		case map[string]interface{}:
			id := strOf(t["id"])
			if id == "" {
				id = strOf(t["model"])
			}
			if id == "" {
				id = strOf(t["name"])
			}
			if id != "" {
				t["id"] = id
				entries = append(entries, t)
			}
		case string:
			if s := strings.TrimSpace(t); s != "" {
				entries = append(entries, map[string]interface{}{"id": s})
			}
		}
	}
	if len(entries) == 0 {
		return nil, fmt.Errorf("%s lists no models", listURL)
	}
	var caps []ModelCaps
	if m.DescribeModels != nil {
		caps = m.DescribeModels(ctx, entries)
	}
	out := make([]ProviderModel, 0, len(entries))
	seen := map[string]bool{}
	for i, e := range entries {
		id := strOf(e["id"])
		if seen[id] {
			continue
		}
		seen[id] = true
		md := ProviderModel{ID: id}
		if n := strOf(e["display_name"]); n != "" && n != id {
			md.Name = n
		} else if n := strOf(e["name"]); n != "" && n != id {
			md.Name = n
		}
		efforts, def := effortsOf(e)
		var detected []string
		if i < len(caps) {
			c := caps[i]
			md.ContextLength, md.MaxOutput = c.Context, c.Output
			md.Images = c.Images != nil && *c.Images
			if len(efforts) == 0 && c.Reasoning != nil && *c.Reasoning {
				efforts, def = []string{"low", "medium", "high"}, "medium"
			}
			if c.Detected != "" {
				detected = append(detected, c.Detected)
			}
		}
		if len(efforts) > 0 && !strings.Contains(strings.Join(detected, ""), "endpoint") {
			detected = append([]string{"endpoint"}, detected...)
		}
		md.Efforts, md.DefaultEffort = efforts, def
		md.Detected = strings.Join(detected, " + ")
		out = append(out, md)
	}
	sort.SliceStable(out, func(i, j int) bool { return strings.ToLower(out[i].ID) < strings.ToLower(out[j].ID) })
	return out, nil
}

// ---------------------------------------------------------------- config.toml providers

// configProviders lists the providers set up by hand in config.toml, and config.toml's default provider when it is
// not Codex's own.
func (m *Manager) configProviders(ctx context.Context, list []Provider) ([]configProvider, string, error) {
	params, _ := json.Marshal(map[string]interface{}{"includeLayers": false})
	res, err := m.Call(ctx, "config/read", params)
	if err != nil {
		return nil, "", err
	}
	var read struct {
		Config struct {
			ModelProvider  string                            `json:"model_provider"`
			ModelProviders map[string]map[string]interface{} `json:"model_providers"`
		} `json:"config"`
	}
	if err := json.Unmarshal(res, &read); err != nil {
		return nil, "", err
	}
	out := []configProvider{}
	for id, def := range read.Config.ModelProviders {
		if builtinProviders[id] || strings.HasPrefix(id, providerPrefix) {
			continue
		}
		cp := configProvider{ID: id, Name: strOf(def["name"]), BaseURL: strOf(def["base_url"]), Default: id == read.Config.ModelProvider}
		if cp.Name == "" {
			cp.Name = id
		}
		for _, p := range list {
			if p.ConfigID == id {
				cp.Imported = true
			}
		}
		out = append(out, cp)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	def := read.Config.ModelProvider
	if builtinProviders[def] {
		def = ""
	}
	return out, def, nil
}

// importConfigProvider copies provider id of config.toml (endpoint, key, and the models of its model catalog) into
// the custom providers. chatgptDefault also takes config.toml's model_provider (and its catalog) out when it points
// at this provider, so new chats on Codex's own models use the ChatGPT login again; the provider's table stays, and
// chats started on it keep working (this provider serves them).
func (m *Manager) importConfigProvider(w http.ResponseWriter, r *http.Request, id string, chatgptDefault bool) {
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	params, _ := json.Marshal(map[string]interface{}{"includeLayers": false})
	res, err := m.Call(ctx, "config/read", params)
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	var read struct {
		Config struct {
			Model            string                            `json:"model"`
			ModelProvider    string                            `json:"model_provider"`
			ModelCatalogJSON string                            `json:"model_catalog_json"`
			ModelProviders   map[string]map[string]interface{} `json:"model_providers"`
		} `json:"config"`
	}
	_ = json.Unmarshal(res, &read)
	def, ok := read.Config.ModelProviders[id]
	if !ok || builtinProviders[id] {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "config.toml has no provider " + id})
		return
	}
	isDefault := read.Config.ModelProvider == id
	p := Provider{Name: strOf(def["name"]), BaseURL: strOf(def["base_url"]), APIKey: strOf(def["experimental_bearer_token"]), EnvKey: strOf(def["env_key"]), ConfigID: id}
	if p.Name == "" {
		p.Name = id
	}
	if p.APIKey == "" && p.EnvKey != "" {
		// the key lives in the environment: keep it there when Codex sees it, else copy it if the bridge has it
		if v := os.Getenv(p.EnvKey); v != "" {
			p.APIKey, p.EnvKey = v, ""
		}
	}
	if p.APIKey == "" && def["requires_openai_auth"] == true {
		// Codex sends auth.json's API key to such a provider
		var auth struct {
			Key string `json:"OPENAI_API_KEY"`
		}
		if raw, err := os.ReadFile(filepath.Join(m.codexHome(), "auth.json")); err == nil && json.Unmarshal(raw, &auth) == nil {
			p.APIKey = strings.TrimSpace(auth.Key)
		}
	}
	for k, v := range objOf(def["http_headers"]) {
		if p.Headers == nil {
			p.Headers = map[string]string{}
		}
		p.Headers[k] = strOf(v)
	}
	for k, v := range objOf(def["query_params"]) {
		if p.Query == nil {
			p.Query = map[string]string{}
		}
		p.Query[k] = strOf(v)
	}
	// its models: the hand-made model catalog of config.toml (when this provider is the default), else its model
	if isDefault && read.Config.ModelCatalogJSON != "" {
		p.Models = readCatalogModels(read.Config.ModelCatalogJSON, m.HomeDir)
	}
	if len(p.Models) == 0 && isDefault && read.Config.Model != "" {
		p.Models = []ProviderModel{{ID: read.Config.Model}}
	}
	if err := normalizeProvider(&p); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	p.Models, _ = normalizeModels(p.Models)

	m.provMu.Lock()
	cur := m.loadProvidersLocked()
	next := *cur
	next.Providers = append([]Provider(nil), cur.Providers...)
	replaced := false
	for i, old := range next.Providers {
		if old.ConfigID == id {
			p.ID = old.ID
			next.Providers[i] = p
			replaced = true
		}
	}
	if !replaced {
		p.ID = uniqueProviderID(next.Providers, p.Name)
		next.Providers = append(next.Providers, p)
	}
	err = m.saveProvidersLocked(&next)
	m.provMu.Unlock()
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	if chatgptDefault && isDefault {
		edits := []map[string]interface{}{{"keyPath": "model_provider", "value": nil, "mergeStrategy": "replace"}}
		if read.Config.ModelCatalogJSON != "" {
			edits = append(edits, map[string]interface{}{"keyPath": "model_catalog_json", "value": nil, "mergeStrategy": "replace"})
		}
		if _, known := p.model(read.Config.Model); known && read.Config.Model != "" {
			edits = append(edits, map[string]interface{}{"keyPath": "model", "value": nil, "mergeStrategy": "replace"})
		}
		wp, _ := json.Marshal(map[string]interface{}{"edits": edits, "reloadUserConfig": true})
		if _, err := m.Call(ctx, "config/batchWrite", wp); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "provider": viewOf(p), "warning": "imported, but config.toml could not be changed: " + err.Error()})
			return
		}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "provider": viewOf(p), "needs_key": p.APIKey == "" && p.EnvKey == ""})
}

// readCatalogModels reads the models of a hand-made Codex model catalog.
func readCatalogModels(path, home string) []ProviderModel {
	if path == "~" || strings.HasPrefix(path, "~/") {
		path = filepath.Join(home, strings.TrimPrefix(path, "~"))
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil
	}
	var cat struct {
		Models []struct {
			Slug         string        `json:"slug"`
			DisplayName  string        `json:"display_name"`
			Context      int64         `json:"context_window"`
			Levels       []interface{} `json:"supported_reasoning_levels"`
			DefaultLevel string        `json:"default_reasoning_level"`
			Modalities   []string      `json:"input_modalities"`
		} `json:"models"`
	}
	if json.Unmarshal(raw, &cat) != nil {
		return nil
	}
	var out []ProviderModel
	for _, c := range cat.Models {
		md := ProviderModel{ID: c.Slug, ContextLength: c.Context, Efforts: sortEfforts(stringsOf(c.Levels)), DefaultEffort: c.DefaultLevel, Images: contains(c.Modalities, "image")}
		if c.DisplayName != c.Slug {
			md.Name = c.DisplayName
		}
		out = append(out, md)
	}
	return out
}

// ---------------------------------------------------------------- moving a chat to another provider

// switchThread moves chat tid to the provider of model ("@provider/model", or a model of Codex's own provider).
// A Codex thread cannot change provider, so it is forked with its whole history onto the new one; the old thread is
// archived (it stays under Archived). Returns the chat's thread id afterwards and whether it changed.
func (m *Manager) switchThread(ctx context.Context, tid, model string) (string, bool, error) {
	p, err := m.Ensure(ctx)
	if err != nil {
		return "", false, err
	}
	res, err := m.call(ctx, p, "thread/read", map[string]interface{}{"threadId": tid})
	if err != nil {
		return "", false, err
	}
	var read struct {
		Thread struct {
			ModelProvider string `json:"modelProvider"`
			Name          string `json:"name"`
		} `json:"thread"`
	}
	_ = json.Unmarshal(res, &read)
	list := m.providers()
	cur := ""
	if pr, ok := managedOf(list, read.Thread.ModelProvider); ok {
		cur = pr.ID
	}
	m.learnThread(tid, cur)
	want, _, custom := ParseModelRef(model)
	if cur == want {
		return tid, false, nil
	}
	params := map[string]interface{}{"threadId": tid, "excludeTurns": true, "model": model}
	if !custom {
		params["modelProvider"] = m.defaultProvider(ctx, p)
	}
	raw, _ := json.Marshal(params)
	out, err := m.callProv(ctx, p, "thread/fork", raw)
	if err != nil {
		return "", false, err
	}
	newID := threadIDOf(out)
	if newID == "" {
		return "", false, errors.New("codex did not answer the new chat's id")
	}
	if read.Thread.Name != "" {
		_, _ = m.call(ctx, p, "thread/name/set", map[string]interface{}{"threadId": newID, "name": read.Thread.Name})
	}
	archive, _ := json.Marshal(map[string]interface{}{"threadId": tid})
	if _, err := m.Call(ctx, "thread/archive", archive); err != nil {
		m.addLog("custom providers: the old chat could not be archived: " + err.Error())
	}
	return newID, true, nil
}

// turnsMetaModels shows the turns' models of a thread on a custom provider as "@provider/model" (copies: the
// cached entries are shared).
func (m *Manager) turnsMetaModels(tid string, turns map[string]*TurnMeta) map[string]*TurnMeta {
	m.provMu.Lock()
	pid := m.threadProv[tid]
	m.provMu.Unlock()
	if pid == "" {
		return turns
	}
	out := make(map[string]*TurnMeta, len(turns))
	for k, t := range turns {
		cp := *t
		if cp.Model != "" && !strings.HasPrefix(cp.Model, "@") {
			cp.Model = "@" + pid + "/" + cp.Model
		}
		out[k] = &cp
	}
	return out
}
