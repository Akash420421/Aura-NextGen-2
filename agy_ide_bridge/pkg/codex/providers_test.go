package codex

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func testManager(t *testing.T) *Manager {
	t.Setenv("CODEX_HOME", t.TempDir())
	m := NewManager(t.TempDir(), "", "")
	m.provCache = &providersFile{Providers: []Provider{{
		ID: "sail", Name: "Sail", BaseURL: "https://api.example.com/v1", APIKey: "sk-test", ConfigID: "sailcfg",
		Models: []ProviderModel{
			{ID: "deepseek/v4", ContextLength: 1048576, Efforts: []string{"low", "high", "max"}, DefaultEffort: "max"},
			{ID: "gemma-small"},
		},
	}}}
	return m
}

func decode(t *testing.T, raw json.RawMessage) map[string]interface{} {
	t.Helper()
	var v map[string]interface{}
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatalf("bad json %s: %v", raw, err)
	}
	return v
}

func TestRewriteThreadStartOnCustomProvider(t *testing.T) {
	m := testManager(t)
	in := json.RawMessage(`{"model":"@sail/deepseek/v4","cwd":"/x","config":{"model_providers":{"mine":{"name":"x"}}}}`)
	out, err := m.rewriteRequest(context.Background(), nil, "thread/start", in, false)
	if err != nil {
		t.Fatal(err)
	}
	v := decode(t, out)
	if v["model"] != "deepseek/v4" || v["modelProvider"] != "agy_sail" {
		t.Fatalf("model/provider not rewritten: %v", v)
	}
	cfg := v["config"].(map[string]interface{})
	provs := cfg["model_providers"].(map[string]interface{})
	for _, id := range []string{"agy_sail", "sailcfg", "mine"} {
		if provs[id] == nil {
			t.Fatalf("provider %s missing: %v", id, provs)
		}
	}
	def := provs["agy_sail"].(map[string]interface{})
	if def["experimental_bearer_token"] != "sk-test" || def["wire_api"] != "responses" || def["base_url"] != "https://api.example.com/v1" {
		t.Fatalf("bad provider def: %v", def)
	}
	if path, _ := cfg["model_catalog_json"].(string); !strings.HasSuffix(path, "sail.catalog.json") {
		t.Fatalf("no catalog: %v", cfg)
	}
}

func TestRewriteThreadStartOfficialUntouched(t *testing.T) {
	m := testManager(t)
	in := json.RawMessage(`{"model":"gpt-6","cwd":"/x"}`)
	out, _ := m.rewriteRequest(context.Background(), nil, "thread/start", in, false)
	v := decode(t, out)
	if v["config"] != nil || v["modelProvider"] != nil || v["model"] != "gpt-6" {
		t.Fatalf("official thread changed: %v", v)
	}
}

func TestRewriteTurnStart(t *testing.T) {
	m := testManager(t)
	m.learnThread("t1", "sail")
	in := json.RawMessage(`{"threadId":"t1","model":"@sail/gemma-small","effort":"high","collaborationMode":{"mode":"default","settings":{"model":"@sail/gemma-small","reasoning_effort":"high"}}}`)
	out, err := m.rewriteRequest(context.Background(), nil, "turn/start", in, false)
	if err != nil {
		t.Fatal(err)
	}
	v := decode(t, out)
	if v["model"] != "gemma-small" || v["effort"] != nil {
		t.Fatalf("turn not rewritten (a model without efforts gets none): %v", v)
	}
	st := v["collaborationMode"].(map[string]interface{})["settings"].(map[string]interface{})
	if st["model"] != "gemma-small" || st["reasoning_effort"] != nil {
		t.Fatalf("collaboration mode not rewritten: %v", st)
	}
	// another provider's thread is refused instead of sending the model to the wrong endpoint
	m.learnThread("t2", "")
	if _, err := m.rewriteRequest(context.Background(), nil, "turn/start", json.RawMessage(`{"threadId":"t2","model":"@sail/deepseek/v4"}`), false); err == nil {
		t.Fatal("expected an error for a thread of another provider")
	}
}

func TestThreadListAsksForEveryProvider(t *testing.T) {
	m := testManager(t)
	out, _ := m.rewriteRequest(context.Background(), nil, "thread/list", json.RawMessage(`{"limit":5}`), false)
	if v := decode(t, out); v["modelProviders"] == nil {
		t.Fatalf("modelProviders not set: %s", out)
	}
	out, _ = m.rewriteRequest(context.Background(), nil, "thread/list", json.RawMessage(`{"modelProviders":["openai"]}`), false)
	if string(out) != `{"modelProviders":["openai"]}` {
		t.Fatalf("explicit filter changed: %s", out)
	}
}

func TestRewriteResultShowsProviderModels(t *testing.T) {
	m := testManager(t)
	res := json.RawMessage(`{"data":[{"id":"a","modelProvider":"agy_sail","model":"deepseek/v4"},{"id":"b","modelProvider":"openai","model":"gpt-6"},{"id":"c","modelProvider":"sailcfg","model":"gemma-small"}]}`)
	v := decode(t, m.rewriteResult("thread/list", res))
	data := v["data"].([]interface{})
	got := []string{}
	for _, d := range data {
		got = append(got, d.(map[string]interface{})["model"].(string))
	}
	if strings.Join(got, ",") != "@sail/deepseek/v4,gpt-6,@sail/gemma-small" {
		t.Fatalf("models: %v", got)
	}
	if m.threadProv["a"] != "sail" || m.threadProv["b"] != "" || m.threadProv["c"] != "sail" {
		t.Fatalf("threads not learned: %v", m.threadProv)
	}
}

func TestEffortsAndCatalogEntry(t *testing.T) {
	var e map[string]interface{}
	_ = json.Unmarshal([]byte(`{"id":"x","reasoning":{"supported_efforts":["max","xhigh","high","low","none"],"default_effort":"max"}}`), &e)
	list, def := effortsOf(e)
	if strings.Join(list, ",") != "none,low,high,xhigh,max" || def != "max" {
		t.Fatalf("efforts %v %q", list, def)
	}
	p := Provider{Name: "Sail", DefaultContext: 64000}
	c := catalogEntry(p, ProviderModel{ID: "m", Efforts: []string{"low", "high"}, Images: true}, 1, map[string]json.RawMessage{"new_field": json.RawMessage(`1`)})
	if c["context_window"] != int64(64000) || c["default_reasoning_level"] != "low" || c["base_instructions"] == "" || c["new_field"] == nil {
		t.Fatalf("entry: context %v, default %v, extra %v", c["context_window"], c["default_reasoning_level"], c["new_field"])
	}
	if mods := c["input_modalities"].([]string); len(mods) != 2 {
		t.Fatalf("modalities %v", mods)
	}
	c = catalogEntry(p, ProviderModel{ID: "plain"}, 2, nil)
	if _, has := c["default_reasoning_level"]; has {
		t.Fatalf("a model without efforts has no default level: %v", c)
	}
}

func TestOfficialClientHeaders(t *testing.T) {
	m := testManager(t)
	m.initInfo = json.RawMessage(`{"userAgent":"antigem/0.173.0 (Android 14; aarch64) xterm-256color (antigem; 1.0.0)"}`)
	ua := m.officialUserAgent()
	if ua != "codex_cli_rs/0.173.0 (Android 14; aarch64) xterm-256color" {
		t.Fatalf("user agent %q", ua)
	}
	p := Provider{Name: "Relay", Headers: map[string]string{"X-Title": "AntiGem"}}
	if h := providerHeaders(p, ua); len(h) != 1 {
		t.Fatalf("switch off adds headers: %v", h)
	}
	p.OfficialClient = true
	h := providerDef(p, ua)["http_headers"].(map[string]string)
	if h["originator"] != "codex_cli_rs" || h["User-Agent"] != ua || h["X-Title"] != "AntiGem" {
		t.Fatalf("headers %v", h)
	}
	p.Headers = map[string]string{"user-agent": "codex_vscode/0.173.0"}
	h = providerHeaders(p, ua)
	if len(h) != 2 || h["user-agent"] != "codex_vscode/0.173.0" || h["originator"] != "codex_cli_rs" {
		t.Fatalf("hand-set header lost: %v", h)
	}
}
