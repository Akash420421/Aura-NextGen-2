package claude

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"

	"gemini-server/pkg/preview"
)

// Previews of big tool results in a history page (?preview=1, the app's chat screen): a tool's output often holds a
// whole file or a long command output that a closed card never shows. Every long string inside a line's tool results
// (the tool_result blocks of message.content and the toolUseResult value) is cut (package preview); the line gets
// "antigem_full_size". The app asks for the line in full (/tool-result) when a card is opened. Left whole:
// structuredPatch (a diff card reads it), "type" fields and picture data ("source").

// claudeSkip: left whole when a tool result is cut (a diff card reads structuredPatch; picture data is "source").
var claudeSkip = map[string]bool{"structuredPatch": true, "type": true, "source": true}

// previewToolResults is raw with its long tool result strings cut (raw itself when nothing is cut).
func previewToolResults(raw []byte) []byte {
	if len(raw) < preview.Min || !bytes.Contains(raw, []byte(`"tool_result"`)) {
		return raw
	}
	var line map[string]json.RawMessage
	if json.Unmarshal(raw, &line) != nil {
		return raw
	}
	var cut int64
	changed := false
	if msgRaw, ok := line["message"]; ok {
		var msg map[string]interface{}
		if preview.Decode(msgRaw, &msg) == nil && msg != nil {
			if blocks, ok := msg["content"].([]interface{}); ok {
				for _, b := range blocks {
					block, ok := b.(map[string]interface{})
					if !ok || block["type"] != "tool_result" {
						continue
					}
					if v, c := preview.Cut(block["content"], &cut, claudeSkip); c {
						block["content"] = v
						changed = true
					}
				}
				if changed {
					enc, err := preview.Encode(msg)
					if err != nil {
						return raw
					}
					line["message"] = enc
				}
			}
		}
	}
	for _, key := range []string{"toolUseResult", "tool_use_result"} {
		r, ok := line[key]
		if !ok {
			continue
		}
		var v interface{}
		if preview.Decode(r, &v) != nil {
			continue
		}
		if nv, c := preview.Cut(v, &cut, claudeSkip); c {
			enc, err := preview.Encode(nv)
			if err != nil {
				return raw
			}
			line[key] = enc
			changed = true
		}
	}
	if !changed {
		return raw
	}
	line[preview.FullSizeKey] = json.RawMessage(fmt.Sprint(cut))
	out, err := preview.Encode(line)
	if err != nil {
		return raw
	}
	return out
}

// toolResultLine is the transcript line of chat id holding the result of tool call toolUseID, in full (nil: none).
func (m *Manager) toolResultLine(id, toolUseID string) ([]byte, error) {
	path := m.FindTranscript(id)
	if path == "" {
		path = m.findSubagentTranscript(id)
	}
	if path == "" || toolUseID == "" {
		return nil, nil
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	want := []byte(`"tool_use_id":"` + toolUseID + `"`)
	var found []byte
	err = scanLines(f, func(_ int64, b []byte) {
		if found == nil && bytes.Contains(b, want) && bytes.Contains(b, []byte(`"tool_result"`)) {
			found = append([]byte(nil), b...)
		}
	})
	return found, err
}
