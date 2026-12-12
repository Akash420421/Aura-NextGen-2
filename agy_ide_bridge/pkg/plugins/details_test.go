package plugins

import (
	"reflect"
	"testing"
)

func TestDetailsFromManifest(t *testing.T) {
	d, err := detailsFromManifest([]byte(`{
		"id": "demo", "name": "Demo", "version": "1.2.0", "description": "Does things",
		"author": {"name": "Ada", "url": "https://example.com"}, "license": "MIT",
		"permissions": ["storage", "antigemFiles"], "host_permissions": ["https://example.com/*"],
		"content_scripts": [{"matches": ["https://a.com/*", "https://b.com/*"]}, {"matches": ["https://a.com/*"]}],
		"mcp_tools": [{"name": "one"}, {"name": ""}, {"name": "two"}]
	}`))
	if err != nil {
		t.Fatal(err)
	}
	if d.Author != "Ada" || d.ID != "demo" || d.Version != "1.2.0" || d.License != "MIT" {
		t.Fatalf("fields: %+v", d)
	}
	if !reflect.DeepEqual(d.Permissions, []string{"storage", "antigemFiles"}) || !reflect.DeepEqual(d.HostPermissions, []string{"https://example.com/*"}) {
		t.Fatalf("permissions: %v %v", d.Permissions, d.HostPermissions)
	}
	if !reflect.DeepEqual(d.Sites, []string{"https://a.com/*", "https://b.com/*"}) {
		t.Fatalf("sites: %v", d.Sites)
	}
	if !reflect.DeepEqual(d.Tools, []string{"one", "two"}) {
		t.Fatalf("tools: %v", d.Tools)
	}
	if d.AuthorURL != "https://example.com" {
		t.Fatalf("author url: %q", d.AuthorURL)
	}
	if s, _ := detailsFromManifest([]byte(`{"homepage": "javascript:alert(1)", "author": {"name": "X", "url": "file:///etc"}}`)); s.Homepage != "" || s.AuthorURL != "" {
		t.Fatalf("non-web links kept: %+v", s)
	}
	if s, _ := detailsFromManifest([]byte(`{"author": "Bob"}`)); s.Author != "Bob" || s.Permissions == nil || s.Tools == nil {
		t.Fatalf("string author / empty lists: %+v", s)
	}
}

func TestSkillNames(t *testing.T) {
	got := skillNames([]string{"manifest.json", "skills/b.md", "skills/a.MD", "skills/a/ref.md", "docs/x.md", "skills/note.txt"})
	if !reflect.DeepEqual(got, []string{"a", "b"}) {
		t.Fatalf("got %v", got)
	}
}
