package claude

import "testing"

// a plan of 2 preamble lines, then 3 turns of 3 lines each (a prompt, a reply, a tool result), 100 bytes per line
func tailPlan() *historyPlan {
	p := &historyPlan{}
	for i := 0; i < 11; i++ {
		p.lines = append(p.lines, historySpan{off: int64(i * 100), n: 100})
	}
	p.prompts = []int{2, 5, 8}
	return p
}

func TestHistoryTail(t *testing.T) {
	// a budget smaller than one turn: the newest turn alone
	p := tailPlan()
	p.tail(1, -1)
	if len(p.lines) != 3 || p.firstOff() != 800 || !p.hasMore {
		t.Fatalf("newest turn: %d lines from %d, more %v", len(p.lines), p.firstOff(), p.hasMore)
	}
	// its size, and the turn before it
	if p.pageBytes != 300 || p.prevTurnBytes != 300 {
		t.Fatalf("newest turn: page %d bytes, turn before %d", p.pageBytes, p.prevTurnBytes)
	}
	// asking for page + turn before: exactly one more turn comes (a turn bigger than a fixed step never fitted)
	p = tailPlan()
	p.tail(600, -1)
	if p.firstOff() != 500 {
		t.Fatalf("one more turn: from %d", p.firstOff())
	}
	// the next page (before offset 800): one turn again
	p = tailPlan()
	p.tail(1, 800)
	if len(p.lines) != 3 || p.firstOff() != 500 || !p.hasMore {
		t.Fatalf("second page: %d lines from %d, more %v", len(p.lines), p.firstOff(), p.hasMore)
	}
	// the turn before it is the first one: it comes with the 2 lines before it
	if p.prevTurnBytes != 500 {
		t.Fatalf("second page: turn before %d bytes", p.prevTurnBytes)
	}
	// the oldest turn comes with the lines before it (the chat's start): no page of preamble alone
	p = tailPlan()
	p.tail(1, 500)
	if len(p.lines) != 5 || p.firstOff() != 0 || p.hasMore || p.prevTurnBytes != 0 {
		t.Fatalf("oldest page: %d lines from %d, more %v, turn before %d", len(p.lines), p.firstOff(), p.hasMore, p.prevTurnBytes)
	}
	// two turns fit in 600 bytes
	p = tailPlan()
	p.tail(600, -1)
	if len(p.lines) != 6 || p.firstOff() != 500 || !p.hasMore {
		t.Fatalf("600 bytes: %d lines from %d, more %v", len(p.lines), p.firstOff(), p.hasMore)
	}
	// a budget bigger than the chat: everything
	p = tailPlan()
	p.tail(1<<20, -1)
	if len(p.lines) != 11 || p.hasMore {
		t.Fatalf("all: %d lines, more %v", len(p.lines), p.hasMore)
	}
	// no prompt at all (one long reply): everything
	p = &historyPlan{lines: []historySpan{{0, 100}, {100, 100}}}
	p.tail(1, -1)
	if len(p.lines) != 2 || p.hasMore {
		t.Fatalf("no prompt: %d lines, more %v", len(p.lines), p.hasMore)
	}
}
