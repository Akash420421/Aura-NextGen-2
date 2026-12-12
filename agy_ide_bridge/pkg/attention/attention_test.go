package attention

import (
	"strings"
	"testing"
)

// A command of several lines is shown clipped, but its whole text stays in Full (Teams' approval policy judges it).
func TestAddWaitingKeepsTheWholeCommand(t *testing.T) {
	s := &Store{chats: map[string]*Chat{}, dirty: map[string]struct{}{}, wake: make(chan struct{}, 1), answerers: map[string]Answerer{}}
	cmd := "git add a.ts && git commit -m \"$(cat <<'EOF'\nfix: a\nEOF\n)\" && git push origin main"
	s.AddWaiting(Claude, "c1", Item{ID: "r1", Kind: Approval, Tool: "Bash", Text: cmd})
	s.AddWaiting(Claude, "c1", Item{ID: "r2", Kind: Approval, Tool: "Bash", Text: "npm test"})
	var got []Item
	for _, c := range s.Snapshot() {
		if c.ID == "c1" {
			got = c.Waiting
		}
	}
	if len(got) != 2 {
		t.Fatalf("want 2 waiting, got %d", len(got))
	}
	if got[0].Text != "git add a.ts && git commit -m \"$(cat <<'EOF' …" {
		t.Errorf("clipped text: %q", got[0].Text)
	}
	if got[0].Full != cmd || !strings.Contains(got[0].Full, "git push") {
		t.Errorf("full: %q", got[0].Full)
	}
	// nothing clipped: no Full
	if got[1].Text != "npm test" || got[1].Full != "" {
		t.Errorf("short one: %+v", got[1])
	}
}
