// Package preview cuts big text fields (tool output, file contents, diffs) to a preview for the app's chat screen: a
// closed card never shows them, and an opened card reads its result whole from the agent's own endpoint. The same cut
// for every agent: the first Head and last Tail bytes of a string longer than Min, with a note of what is left out.
package preview

import (
	"bytes"
	"encoding/json"
	"fmt"
	"unicode/utf8"
)

const (
	Head = 4 << 10
	Tail = 1 << 10
	Min  = Head + Tail + 1<<10
)

// FullSizeKey is added to an object whose strings were cut: the bytes of those strings before the cut.
const FullSizeKey = "antigem_full_size"

// Text is s's first Head and last Tail bytes (ended / started at a line break when one is near, never inside a UTF-8
// sequence) with a note of how much is left out between them; s itself when it is not longer than Min.
func Text(s string) string {
	if len(s) <= Min {
		return s
	}
	head := Head
	if nl := bytes.LastIndexByte([]byte(s[head-512:head]), '\n'); nl >= 0 {
		head = head - 512 + nl + 1
	}
	for head > 0 && !utf8.RuneStart(s[head]) {
		head--
	}
	tail := len(s) - Tail
	if nl := bytes.IndexByte([]byte(s[tail:tail+256]), '\n'); nl >= 0 {
		tail += nl + 1
	}
	for tail < len(s) && !utf8.RuneStart(s[tail]) {
		tail++
	}
	return s[:head] + "\n⋯ " + Size(int64(tail-head)) + " more ⋯\n" + s[tail:]
}

// Size is n bytes in words ("1.2 MB").
func Size(n int64) string {
	switch {
	case n >= 1<<20:
		return fmt.Sprintf("%.1f MB", float64(n)/(1<<20))
	case n >= 1<<10:
		return fmt.Sprintf("%.1f KB", float64(n)/(1<<10))
	}
	return fmt.Sprintf("%d bytes", n)
}

// Cut cuts every string longer than Min in v (maps and slices in place), except under the keys skip names; it adds
// the bytes cut to *cut and is true when one was cut.
func Cut(v interface{}, cut *int64, skip map[string]bool) (interface{}, bool) {
	switch t := v.(type) {
	case string:
		if len(t) <= Min {
			return v, false
		}
		*cut += int64(len(t))
		return Text(t), true
	case []interface{}:
		changed := false
		for i, e := range t {
			if nv, c := Cut(e, cut, skip); c {
				t[i] = nv
				changed = true
			}
		}
		return t, changed
	case map[string]interface{}:
		changed := false
		for k, e := range t {
			if skip[k] {
				continue
			}
			if nv, c := Cut(e, cut, skip); c {
				t[k] = nv
				changed = true
			}
		}
		return t, changed
	}
	return v, false
}

// ArrayHead and ArrayTail: what CutArray keeps of a long array (a read's lines, a search's matches, a list of paths).
const (
	ArrayHead = 150
	ArrayTail = 20
)

// CutArray keeps the first ArrayHead and last ArrayTail entries of a longer array, with marker(n) (n entries left
// out) between them; true when it cut.
func CutArray(a []interface{}, marker func(n int) interface{}) ([]interface{}, bool) {
	if len(a) <= ArrayHead+ArrayTail+10 {
		return a, false
	}
	out := make([]interface{}, 0, ArrayHead+ArrayTail+1)
	out = append(out, a[:ArrayHead]...)
	out = append(out, marker(len(a)-ArrayHead-ArrayTail))
	out = append(out, a[len(a)-ArrayTail:]...)
	return out, true
}

// Decode reads JSON keeping numbers exact (json.Number), so a re-encoded value says the same.
func Decode(raw []byte, v interface{}) error {
	d := json.NewDecoder(bytes.NewReader(raw))
	d.UseNumber()
	return d.Decode(v)
}

// Encode is json.Marshal without HTML escaping (the text stays as it was written) and without a final newline.
func Encode(v interface{}) ([]byte, error) {
	var b bytes.Buffer
	e := json.NewEncoder(&b)
	e.SetEscapeHTML(false)
	if err := e.Encode(v); err != nil {
		return nil, err
	}
	return bytes.TrimRight(b.Bytes(), "\n"), nil
}
