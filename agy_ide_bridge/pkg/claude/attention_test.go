package claude

import (
	"testing"

	"gemini-server/pkg/attention"
)

func attnChat(t *testing.T, id string) attention.Chat {
	t.Helper()
	for _, c := range attention.Default().Snapshot() {
		if c.Agent == attention.Claude && c.ID == id {
			return c
		}
	}
	t.Fatalf("chat %s not in the attention feed", id)
	return attention.Chat{}
}

func TestAttentionApprovalStepAndDone(t *testing.T) {
	s := &Session{ID: "attn-1"}
	feed(s, "W:a",
		`{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"npm test","description":"Run the tests"}}]}}`,
		`{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{"command":"npm test"},"tool_use_id":"t1"}}`)
	c := attnChat(t, "attn-1")
	if c.State != attention.Working || c.Step == nil || c.Step.Kind != "run" || c.Step.Text != "Run the tests" {
		t.Fatalf("working with the step: %+v", c)
	}
	if len(c.Waiting) != 1 || c.Waiting[0].ID != "r1" || c.Waiting[0].Text != "npm test" || c.Waiting[0].Kind != attention.Approval {
		t.Fatalf("the approval waits: %+v", c.Waiting)
	}
	// the app answers it
	s.attnInputLocked("control_response", []byte(`{"type":"control_response","response":{"subtype":"success","request_id":"r1","response":{"behavior":"allow"}}}`))
	if c = attnChat(t, "attn-1"); len(c.Waiting) != 0 {
		t.Fatalf("answered: %+v", c.Waiting)
	}
	feed(s, `{"type":"result","subtype":"success","is_error":false,"result":"All 12 tests pass."}`)
	c = attnChat(t, "attn-1")
	if c.State != attention.Done || c.Final != "All 12 tests pass." || c.Ended == 0 {
		t.Fatalf("done with the answer: %+v", c)
	}
}

func TestAttentionSimpleQuestionAndStop(t *testing.T) {
	s := &Session{ID: "attn-2"}
	feed(s, "W:b",
		`{"type":"control_request","request_id":"q1","request":{"subtype":"can_use_tool","tool_name":"AskUserQuestion","tool_use_id":"t2","input":{"questions":[{"question":"Which database?","multiSelect":false,"options":[{"label":"SQLite"},{"label":"Postgres"}]}]}}}`)
	c := attnChat(t, "attn-2")
	if len(c.Waiting) != 1 || c.Waiting[0].Kind != attention.Question || len(c.Waiting[0].Options) != 2 || s.attn.pending["q1"].question != "Which database?" {
		t.Fatalf("a simple question with its options: %+v", c.Waiting)
	}
	// the user stops the turn: it ends as stopped, not failed, and nothing waits
	s.attnInputLocked("control_request", []byte(`{"type":"control_request","request_id":"x","request":{"subtype":"interrupt"}}`))
	feed(s, `{"type":"result","subtype":"error_during_execution","is_error":true,"result":""}`)
	c = attnChat(t, "attn-2")
	if c.State != attention.Stopped || len(c.Waiting) != 0 {
		t.Fatalf("stopped: %+v", c)
	}
}
