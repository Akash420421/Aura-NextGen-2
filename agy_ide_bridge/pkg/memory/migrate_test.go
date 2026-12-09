package memory

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestMigrateLegacyAntigemMemoryToAura(t *testing.T) {
	home := t.TempDir()
	legacyMemRoot := filepath.Join(home, ".antigem", "memory", "global")
	if err := os.MkdirAll(legacyMemRoot, 0o700); err != nil {
		t.Fatal(err)
	}
	memContent := "---\nmode: always\n---\n\nAlways use pnpm.\n"
	if err := os.WriteFile(filepath.Join(legacyMemRoot, "prefs.md"), []byte(memContent), 0o600); err != nil {
		t.Fatal(err)
	}
	legacyStateDir := filepath.Join(home, ".antigem_bridge", "memory")
	if err := os.MkdirAll(legacyStateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(legacyStateDir, "state.json"), []byte(`{"applied":{}}`), 0o600); err != nil {
		t.Fatal(err)
	}

	m := NewManager(home)

	newMemFile := filepath.Join(home, ".auraai", "memory", "global", "prefs.md")
	got, err := os.ReadFile(newMemFile)
	if err != nil {
		t.Fatalf("expected migrated memory at %s: %v", newMemFile, err)
	}
	if string(got) != memContent {
		t.Fatalf("migrated memory mismatch: %q", string(got))
	}

	newStateFile := filepath.Join(home, ".auraai_bridge", "memory", "state.json")
	if !exists(newStateFile) {
		t.Fatalf("expected migrated state file at %s", newStateFile)
	}

	// Legacy path should still resolve via symlink
	legacyResolved, err := os.ReadFile(filepath.Join(legacyMemRoot, "prefs.md"))
	if err != nil || string(legacyResolved) != memContent {
		t.Fatalf("legacy symlink fallback failed: %v", err)
	}

	// Writing an index must use Aura AI header cleanly
	m.mu.Lock()
	m.writeIndexLocked()
	m.mu.Unlock()
	indexData := read(t, filepath.Join(m.root, "INDEX.md"))
	if !strings.HasPrefix(indexData, "# Aura AI agent memory") {
		t.Fatalf("expected Aura AI index header, got: %q", indexData)
	}
}
