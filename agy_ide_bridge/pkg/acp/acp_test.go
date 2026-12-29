package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"
)

// TestACPHelperProcess is not a real test: when re-executed with
// GO_WANT_ACP_HELPER=1 it acts as a minimal ACP v1 agent over stdio so the
// client's handshake, streaming, permission round-trip and cancellation can be
// verified without any external CLI or network access.
func TestACPHelperProcess(t *testing.T) {
	if os.Getenv("GO_WANT_ACP_HELPER") != "1" {
		t.Skip("helper process only")
	}
	type frame struct {
		JSONRPC string          `json:"jsonrpc"`
		ID      json.RawMessage `json:"id,omitempty"`
		Method  string          `json:"method,omitempty"`
		Params  json.RawMessage `json:"params,omitempty"`
		Result  json.RawMessage `json:"result,omitempty"`
	}
	enc := json.NewEncoder(os.Stdout)
	send := func(v interface{}) {
		_ = enc.Encode(v)
	}
	update := func(sid, kind, text string) {
		upd := map[string]interface{}{"sessionUpdate": kind}
		if text != "" {
			upd["content"] = map[string]interface{}{"type": "text", "text": text}
		}
		send(map[string]interface{}{
			"jsonrpc": "2.0",
			"method":  "session/update",
			"params":  map[string]interface{}{"sessionId": sid, "update": upd},
		})
	}
	rawJSON := func(v interface{}) json.RawMessage {
		b, _ := json.Marshal(v)
		return b
	}

	var promptID json.RawMessage
	var promptSID string
	var promptBlocked bool
	var permID json.RawMessage

	rd := bufio.NewReaderSize(os.Stdin, 1<<20)
	for {
		line, err := rd.ReadBytes('\n')
		trimmed := strings.TrimSpace(string(line))
		if trimmed != "" {
			var msg frame
			if json.Unmarshal([]byte(trimmed), &msg) == nil {
				switch {
				case msg.Method == "initialize":
					// The client must advertise fs read support (handler set in test).
					var p struct {
						ProtocolVersion    int `json:"protocolVersion"`
						ClientCapabilities struct {
							FS *struct {
								ReadTextFile  bool `json:"readTextFile"`
								WriteTextFile bool `json:"writeTextFile"`
							} `json:"fs"`
						} `json:"clientCapabilities"`
					}
					_ = json.Unmarshal(msg.Params, &p)
					if p.ProtocolVersion != 1 || p.ClientCapabilities.FS == nil || !p.ClientCapabilities.FS.ReadTextFile {
						send(map[string]interface{}{
							"jsonrpc": "2.0", "id": msg.ID,
							"error": map[string]interface{}{"code": -32602, "message": "bad initialize params"},
						})
						continue
					}
					send(map[string]interface{}{
						"jsonrpc": "2.0", "id": msg.ID,
						"result": map[string]interface{}{
							"protocolVersion": 1,
							"agentInfo":       map[string]interface{}{"name": "mock-agent", "version": "0.1.0"},
							"agentCapabilities": map[string]interface{}{
								"loadSession": true,
							},
							"authMethods": []map[string]interface{}{
								{"id": "key", "name": "API key"},
							},
						},
					})
				case msg.Method == "session/new":
					send(map[string]interface{}{
						"jsonrpc": "2.0", "id": msg.ID,
						"result": map[string]interface{}{"sessionId": "sess_test_1"},
					})
				case msg.Method == "session/prompt":
					var p struct {
						SessionID string `json:"sessionId"`
						Prompt    []struct {
							Type string `json:"type"`
							Text string `json:"text"`
						} `json:"prompt"`
					}
					_ = json.Unmarshal(msg.Params, &p)
					promptID = append(json.RawMessage(nil), msg.ID...)
					promptSID = p.SessionID
					text := ""
					if len(p.Prompt) > 0 {
						text = p.Prompt[0].Text
					}
					if text == "block" {
						promptBlocked = true
						update(p.SessionID, "agent_message_chunk", "blocked-start")
						continue
					}
					update(p.SessionID, "agent_message_chunk", "Hello ")
					// Ask for permission and wait for the client's answer before finishing.
					permID = rawJSON("perm_1")
					send(map[string]interface{}{
						"jsonrpc": "2.0", "id": permID, "method": "session/request_permission",
						"params": map[string]interface{}{
							"sessionId": p.SessionID,
							"toolCall": map[string]interface{}{
								"toolCallId": "call_1", "title": "bash: echo hi", "kind": "execute", "status": "pending",
							},
							"options": []map[string]interface{}{
								{"optionId": "allow-1", "name": "Allow once", "kind": "allow_once"},
								{"optionId": "deny-1", "name": "Reject", "kind": "reject_once"},
							},
						},
					})
				case msg.Method == "session/cancel":
					var p struct {
						SessionID string `json:"sessionId"`
					}
					_ = json.Unmarshal(msg.Params, &p)
					if promptBlocked && promptID != nil {
						promptBlocked = false
						send(map[string]interface{}{
							"jsonrpc": "2.0", "id": promptID,
							"result": map[string]interface{}{"stopReason": "cancelled"},
						})
						promptID = nil
					}
				case msg.Method == "" && len(msg.ID) > 0 && permID != nil && string(msg.ID) == string(permID):
					// Permission answer from the client.
					var r struct {
						Outcome struct {
							Outcome  string `json:"outcome"`
							OptionID string `json:"optionId"`
						} `json:"outcome"`
					}
					_ = json.Unmarshal(msg.Result, &r)
					permID = nil
					if r.Outcome.Outcome != "selected" || r.Outcome.OptionID != "allow-1" {
						send(map[string]interface{}{
							"jsonrpc": "2.0", "id": promptID,
							"error": map[string]interface{}{"code": -32000, "message": "permission denied"},
						})
						promptID = nil
						continue
					}
					update(promptSID, "agent_message_chunk", "world")
					send(map[string]interface{}{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]interface{}{
							"sessionId": promptSID,
							"update": map[string]interface{}{
								"sessionUpdate": "tool_call", "toolCallId": "call_1",
								"title": "bash: echo hi", "status": "completed",
							},
						},
					})
					send(map[string]interface{}{
						"jsonrpc": "2.0", "id": promptID,
						"result": map[string]interface{}{"stopReason": "end_turn"},
					})
					promptID = nil
				}
			}
		}
		if err != nil {
			os.Exit(0)
		}
	}
}

func newTestClient(t *testing.T, updates chan Update, perms chan PermissionRequest) *Client {
	t.Helper()
	c := New(Config{
		Path: os.Args[0],
		Args: []string{"-test.run=TestACPHelperProcess"},
		Env:  []string{"GO_WANT_ACP_HELPER=1"},
		FSRead: func(ctx context.Context, req FSReadRequest) (string, error) {
			return "", nil
		},
		OnUpdate: func(u Update) {
			if updates != nil {
				updates <- u
			}
		},
		OnPermission: func(ctx context.Context, req PermissionRequest) PermissionResponse {
			if perms != nil {
				perms <- req
			}
			if id, ok := req.AllowOption("allow_once"); ok {
				return SelectedOutcome(id)
			}
			return PermissionResponse{Outcome: PermissionOutcome{Outcome: "cancelled"}}
		},
		InitializeTimeout: 10 * time.Second,
	})
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func TestInitializeSessionPromptPermission(t *testing.T) {
	updates := make(chan Update, 16)
	perms := make(chan PermissionRequest, 4)
	c := newTestClient(t, updates, perms)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	info, err := c.StartAndInitialize(ctx)
	if err != nil {
		t.Fatalf("initialize: %v", err)
	}
	if info.AgentInfo.Name != "mock-agent" || info.ProtocolVersion != 1 {
		t.Fatalf("unexpected init result: %+v", info)
	}
	if len(info.AuthMethods) != 1 || info.AuthMethods[0].ID != "key" {
		t.Fatalf("unexpected auth methods: %+v", info.AuthMethods)
	}
	// Cached initialize must not re-round-trip.
	if again, err := c.Initialize(ctx); err != nil || again != info {
		t.Fatalf("cached initialize failed: %v", err)
	}

	sid, err := c.NewSession(ctx, "/abs/project", nil)
	if err != nil || sid != "sess_test_1" {
		t.Fatalf("session/new: sid=%q err=%v", sid, err)
	}

	res, err := c.Prompt(ctx, sid, []ContentBlock{TextBlock("hi")})
	if err != nil {
		t.Fatalf("prompt: %v", err)
	}
	if res.StopReason != "end_turn" {
		t.Fatalf("stopReason = %q, want end_turn", res.StopReason)
	}

	// Expect: agent_message_chunk "Hello ", then permission, then "world" + tool_call.
	u1 := <-updates
	if u1.SessionUpdate != "agent_message_chunk" || u1.Text() != "Hello " || u1.SessionID != "sess_test_1" {
		t.Fatalf("update 1 = %+v text=%q", u1, u1.Text())
	}
	select {
	case req := <-perms:
		if req.SessionID != "sess_test_1" || req.ToolCall.ToolCallID != "call_1" || req.ToolCall.Kind != "execute" {
			t.Fatalf("unexpected permission request: %+v", req)
		}
		if len(req.Options) != 2 || req.Options[0].Kind != "allow_once" {
			t.Fatalf("unexpected options: %+v", req.Options)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("permission request was not delivered")
	}
	u2 := <-updates
	if u2.SessionUpdate != "agent_message_chunk" || u2.Text() != "world" {
		t.Fatalf("update 2 = %+v text=%q", u2, u2.Text())
	}
	u3 := <-updates
	if u3.SessionUpdate != "tool_call" || u3.ToolCallID != "call_1" || u3.Status != "completed" {
		t.Fatalf("update 3 = %+v", u3)
	}
	if !c.Running() {
		t.Fatal("client should still be running")
	}
}

func TestPromptCancel(t *testing.T) {
	updates := make(chan Update, 16)
	c := newTestClient(t, updates, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	if _, err := c.StartAndInitialize(ctx); err != nil {
		t.Fatalf("initialize: %v", err)
	}
	sid, err := c.NewSession(ctx, "/abs/project", nil)
	if err != nil {
		t.Fatalf("session/new: %v", err)
	}

	type result struct {
		res *PromptResult
		err error
	}
	done := make(chan result, 1)
	go func() {
		r, err := c.Prompt(ctx, sid, []ContentBlock{TextBlock("block")})
		done <- result{r, err}
	}()

	select {
	case u := <-updates:
		if u.Text() != "blocked-start" {
			t.Fatalf("unexpected first update: %+v", u)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no streaming update before cancel")
	}
	if err := c.Cancel(sid); err != nil {
		t.Fatalf("cancel: %v", err)
	}
	select {
	case r := <-done:
		if r.err != nil {
			t.Fatalf("prompt after cancel: %v", r.err)
		}
		if r.res.StopReason != "cancelled" {
			t.Fatalf("stopReason = %q, want cancelled", r.res.StopReason)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("prompt did not finish after cancel")
	}
}

func TestCloseStopsProcess(t *testing.T) {
	c := newTestClient(t, nil, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := c.StartAndInitialize(ctx); err != nil {
		t.Fatalf("initialize: %v", err)
	}
	if err := c.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}
	if c.Running() {
		t.Fatal("client still running after Close")
	}
	if _, err := c.NewSession(ctx, "/abs/project", nil); err == nil {
		t.Fatal("NewSession after Close should fail")
	}
}
