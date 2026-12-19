package zcode

import (
	"encoding/json"
	"fmt"
	"strings"

	"gemini-server/pkg/attention"
)

func strField(m map[string]interface{}, keys ...string) string {
	for _, k := range keys {
		if v, ok := m[k].(string); ok && v != "" {
			return v
		}
	}
	return ""
}

func (m *Manager) attnRequestLocked(req *PendingRequest) {
	var p map[string]interface{}
	_ = json.Unmarshal(req.Params, &p)
	it := attention.Item{
		ID:     req.Key,
		Kind:   attention.Approval,
		Tool:   strField(p, "toolName"),
		Detail: strField(p, "reason"),
	}
	if req.Method == "interaction/requestUserInput" {
		it.Kind = attention.Question
		it.Text = strField(p, "question", "title", "message")
	} else {
		if inp, ok := p["input"].(map[string]interface{}); ok {
			it.Text = strField(inp, "command", "file_path", "path", "description")
		}
		if it.Text == "" {
			it.Text = it.Tool
		}
	}
	if it.Text == "" {
		it.Text, it.Detail = it.Detail, ""
	}
	attention.Default().AddWaiting(attention.ZCode, req.SessionID, it)
}

func (m *Manager) attnNotificationLocked(method, sid string, params json.RawMessage) {
	if method != "session/event" || sid == "" {
		return
	}
	var ev struct {
		Type    string          `json:"type"`
		Payload json.RawMessage `json:"payload"`
	}
	if json.Unmarshal(params, &ev) != nil {
		return
	}
	switch ev.Type {
	case "turn.started":
		if m.attnFinal != nil {
			delete(m.attnFinal, sid)
		}
		attention.Default().TurnStarted(attention.ZCode, sid)
	case "model.streaming":
		var p struct {
			Kind  string `json:"kind"`
			Delta string `json:"delta"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil && p.Kind == "text_delta" && p.Delta != "" {
			if m.attnFinal == nil {
				m.attnFinal = map[string]string{}
			}
			cur := m.attnFinal[sid] + p.Delta
			if len(cur) > 600 {
				cur = cur[len(cur)-600:]
			}
			m.attnFinal[sid] = cur
		}
	case "tool.updated":
		var p struct {
			Kind     string `json:"kind"`
			ToolName string `json:"toolName"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil && p.Kind == "started" && p.ToolName != "" {
			stepKind := "tool"
			switch strings.ToLower(p.ToolName) {
			case "bash":
				stepKind = "run"
			case "read":
				stepKind = "read"
			case "edit", "write":
				stepKind = "edit"
			case "webfetch", "websearch":
				stepKind = "web"
			}
			attention.Default().SetStep(attention.ZCode, sid, attention.Step{Kind: stepKind, Text: p.ToolName})
		}
	case "permission.resolved":
		var p struct {
			RequestID string `json:"requestId"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil && p.RequestID != "" {
			for k, req := range m.pending {
				var rp map[string]interface{}
				if json.Unmarshal(req.Params, &rp) == nil && strField(rp, "requestId") == p.RequestID {
					attention.Default().RemoveWaiting(attention.ZCode, sid, k)
					delete(m.pendingIDs, keyForReq(req))
					delete(m.pending, k)
					break
				}
			}
		}
	case "turn.completed":
		var p struct {
			ResultType string `json:"resultType"`
			Response   string `json:"response"`
		}
		_ = json.Unmarshal(ev.Payload, &p)
		state := attention.Done
		if p.ResultType == "cancelled" {
			state = attention.Stopped
		}
		final := strings.TrimSpace(p.Response)
		if final == "" {
			final = strings.TrimSpace(m.attnFinal[sid])
		}
		delete(m.attnFinal, sid)
		attention.Default().TurnEnded(attention.ZCode, sid, state, final, "")
	case "turn.failed":
		var p struct {
			Error string `json:"error"`
		}
		_ = json.Unmarshal(ev.Payload, &p)
		delete(m.attnFinal, sid)
		attention.Default().TurnEnded(attention.ZCode, sid, attention.Failed, "", p.Error)
	}
}

func keyForReq(req *PendingRequest) string {
	return fmt.Sprintf("%d:%s", req.gen, string(req.rawID))
}

// AnswerAttention handles notification-shade/floating-pet approval replies for ZCode.
func (m *Manager) AnswerAttention(a attention.Answer) error {
	var raw json.RawMessage
	if a.Action == "deny" {
		raw, _ = json.Marshal(map[string]interface{}{
			"decision": "deny",
			"reason":   "Denied from notification",
		})
	} else {
		raw, _ = json.Marshal(map[string]interface{}{
			"decision": "allow",
			"reason":   "Approved from notification",
		})
	}
	return m.ReplyRequest(a.ItemID, raw, nil)
}
