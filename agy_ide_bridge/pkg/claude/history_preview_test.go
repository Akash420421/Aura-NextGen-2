package claude

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf8"

	"gemini-server/pkg/preview"
)

func TestPreviewToolResults(t *testing.T) {
	big := strings.Repeat("line of output é\n", 2000) // ~36 KB, with 2-byte characters
	line, _ := json.Marshal(map[string]interface{}{
		"type": "user", "uuid": "u1",
		"message": map[string]interface{}{"role": "user", "content": []interface{}{
			map[string]interface{}{"type": "tool_result", "tool_use_id": "t1", "content": big},
		}},
		"toolUseResult": map[string]interface{}{
			"stdout": big, "stderr": "", "interrupted": false,
			"structuredPatch": []interface{}{map[string]interface{}{"oldStart": 1, "lines": []interface{}{strings.Repeat("x", 9000)}}},
		},
	})
	out := previewToolResults(line)
	if len(out) >= len(line)/4 {
		t.Fatalf("not cut: %d → %d bytes", len(line), len(out))
	}
	var got struct {
		Message struct {
			Content []struct {
				Content string `json:"content"`
			} `json:"content"`
		} `json:"message"`
		ToolUseResult struct {
			Stdout          string `json:"stdout"`
			Interrupted     bool   `json:"interrupted"`
			StructuredPatch []struct {
				Lines []string `json:"lines"`
			} `json:"structuredPatch"`
		} `json:"toolUseResult"`
		FullSize int64 `json:"antigem_full_size"`
	}
	if err := json.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	c := got.Message.Content[0].Content
	if !strings.HasPrefix(c, "line of output") || !strings.Contains(c, " more ⋯") || !strings.HasSuffix(c, "é\n") || !utf8.ValidString(c) {
		t.Fatalf("bad preview: %q…", c[:80])
	}
	if !strings.Contains(got.ToolUseResult.Stdout, " more ⋯") || got.FullSize != int64(2*len(big)) {
		t.Fatalf("stdout not cut or size %d", got.FullSize)
	}
	if len(got.ToolUseResult.StructuredPatch[0].Lines[0]) != 9000 {
		t.Fatal("structuredPatch must stay whole")
	}
	// short results are left as they are, byte for byte
	short, _ := json.Marshal(map[string]interface{}{"type": "user", "message": map[string]interface{}{"content": []interface{}{
		map[string]interface{}{"type": "tool_result", "content": strings.Repeat("y", 5000)}}}})
	if string(previewToolResults(short)) != string(short) {
		t.Fatal("a short result changed")
	}
	// a picture's data is never cut
	img, _ := json.Marshal(map[string]interface{}{"type": "user", "message": map[string]interface{}{"content": []interface{}{
		map[string]interface{}{"type": "tool_result", "content": []interface{}{map[string]interface{}{"type": "image", "source": map[string]interface{}{"type": "base64", "data": strings.Repeat("A", 50000)}}}}}}})
	if string(previewToolResults(img)) != string(img) {
		t.Fatal("picture data changed")
	}
}

func TestPreviewTextNeverSplitsCharacters(t *testing.T) {
	s := strings.Repeat("ü", 20000) // 2 bytes each, no line breaks
	p := preview.Text(s)
	if !utf8.ValidString(p) || !strings.Contains(p, " more ⋯") {
		t.Fatal("invalid preview")
	}
}

func TestToolResultLine(t *testing.T) {
	home := t.TempDir()
	m := &Manager{HomeDir: home}
	dir := filepath.Join(home, ".claude", "projects", "-p")
	_ = os.MkdirAll(dir, 0o755)
	id := "11111111-2222-3333-4444-555555555555"
	lines := `{"type":"assistant","uuid":"a","message":{"content":[{"type":"tool_use","id":"toolu_1"}]}}` + "\n" +
		`{"type":"user","uuid":"b","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"full text"}]}}` + "\n"
	if err := os.WriteFile(filepath.Join(dir, id+".jsonl"), []byte(lines), 0o644); err != nil {
		t.Fatal(err)
	}
	raw, err := m.toolResultLine(id, "toolu_1")
	if err != nil || !strings.Contains(string(raw), "full text") {
		t.Fatalf("line not found: %v %s", err, raw)
	}
	if raw, _ := m.toolResultLine(id, "toolu_2"); raw != nil {
		t.Fatal("found a line for an unknown call")
	}
}
