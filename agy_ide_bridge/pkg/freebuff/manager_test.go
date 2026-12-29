package freebuff

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestListAndReadFreebuffChats(t *testing.T) {
	home := t.TempDir()
	chatDir := filepath.Join(home, ".config", "manicode", "projects", "fbproj", "chats", "2026-12-22T06-18-46.598Z")
	if err := os.MkdirAll(chatDir, 0700); err != nil {
		t.Fatal(err)
	}
	msgs := `[{"id":"u1","variant":"user","content":"Say HI"},{"id":"a1","variant":"ai","content":"","blocks":[{"type":"text","content":"HI there!"}],"isComplete":true,"credits":0}]`
	_ = os.WriteFile(filepath.Join(chatDir, "chat-messages.json"), []byte(msgs), 0600)
	_ = os.WriteFile(filepath.Join(chatDir, "chat-title.txt"), []byte("Say HI"), 0600)

	m := NewManager(home, filepath.Join(home, "fbproj"), "/nonexistent/freebuff")
	req := httptest.NewRequest(http.MethodGet, "/api/freebuff/sessions", nil)
	rec := httptest.NewRecorder()
	m.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	var resp struct {
		Success  bool `json:"success"`
		Sessions []struct {
			ID    string `json:"id"`
			Title string `json:"title"`
		} `json:"sessions"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if !resp.Success || len(resp.Sessions) != 1 || resp.Sessions[0].Title != "Say HI" {
		t.Fatalf("unexpected sessions: %+v", resp)
	}

	got, err := readChatMessages(chatDir)
	if err != nil || len(got) != 2 {
		t.Fatalf("readChatMessages failed: %v %d", err, len(got))
	}
	stored := toStoredMessages(got, "deepseek/deepseek-v4.1-flash")
	if stored[1].Role != "assistant" || stored[1].Content != "HI there!" || stored[1].Streaming {
		t.Fatalf("unexpected assistant msg: %+v", stored[1])
	}
}
