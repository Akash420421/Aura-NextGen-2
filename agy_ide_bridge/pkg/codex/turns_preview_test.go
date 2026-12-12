package codex

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestPreviewTurns(t *testing.T) {
	big := strings.Repeat("output line\n", 3000)
	res, _ := json.Marshal(map[string]interface{}{"nextCursor": "c1", "data": []interface{}{map[string]interface{}{
		"id": "turn1", "items": []interface{}{
			map[string]interface{}{"id": "i1", "type": "agentMessage", "text": big},
			map[string]interface{}{"id": "i2", "type": "commandExecution", "command": "cat x", "aggregatedOutput": big, "exitCode": 0},
			map[string]interface{}{"id": "i3", "type": "fileChange", "changes": []interface{}{map[string]interface{}{"path": "/a", "diff": big}}},
		}}}})
	out := previewTurns(res)
	var got struct {
		NextCursor string `json:"nextCursor"`
		Data       []struct {
			Items []map[string]interface{} `json:"items"`
		} `json:"data"`
	}
	if err := json.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	items := got.Data[0].Items
	if items[0]["text"] != big {
		t.Fatal("a reply must never be cut")
	}
	if s, _ := items[1]["aggregatedOutput"].(string); !strings.Contains(s, " more ⋯") || items[1]["antigem_full_size"] == nil || items[1]["command"] != "cat x" || items[1]["exitCode"] != float64(0) {
		t.Fatalf("command item: %v", items[1]["antigem_full_size"])
	}
	diff := items[2]["changes"].([]interface{})[0].(map[string]interface{})
	if s, _ := diff["diff"].(string); !strings.Contains(s, " more ⋯") || diff["path"] != "/a" {
		t.Fatal("file change not cut")
	}
	if got.NextCursor != "c1" {
		t.Fatal("cursor lost")
	}
	small := json.RawMessage(`{"data":[]}`)
	if string(previewTurns(small)) != string(small) {
		t.Fatal("small answer changed")
	}
}
