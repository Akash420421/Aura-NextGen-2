package config

import (
	"io"
	"os"
	"path/filepath"
)

// MigrateLegacyDir moves a legacy ~/.antigem directory to ~/.auraai when the
// new path does not yet exist and best-effort symlinks the legacy location back
// so older scripts or cached instructions continue to resolve.
func MigrateLegacyDir(newDir, oldDir string) {
	if newDir == "" || oldDir == "" || newDir == oldDir {
		return
	}
	if _, err := os.Stat(newDir); err == nil {
		return
	}
	info, err := os.Lstat(oldDir)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return
	}
	if err := os.MkdirAll(filepath.Dir(newDir), 0o700); err != nil {
		return
	}
	if err := os.Rename(oldDir, newDir); err == nil {
		_ = os.Symlink(newDir, oldDir)
		return
	}
	if err := copyLegacyDir(newDir, oldDir); err == nil {
		_ = os.RemoveAll(oldDir)
		_ = os.Symlink(newDir, oldDir)
	}
}

// MigrateLegacyFile moves a legacy file (such as state.json or projects.json)
// to its ~/.auraai destination when the destination does not exist yet.
func MigrateLegacyFile(newFile, oldFile string) {
	if newFile == "" || oldFile == "" || newFile == oldFile {
		return
	}
	if _, err := os.Stat(newFile); err == nil {
		return
	}
	info, err := os.Lstat(oldFile)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || info.IsDir() {
		return
	}
	if err := os.MkdirAll(filepath.Dir(newFile), 0o700); err != nil {
		return
	}
	if err := os.Rename(oldFile, newFile); err == nil {
		_ = os.Symlink(newFile, oldFile)
		return
	}
	if copyLegacyFile(newFile, oldFile, info.Mode()) == nil {
		_ = os.Remove(oldFile)
		_ = os.Symlink(newFile, oldFile)
	}
}

func copyLegacyDir(dst, src string) error {
	return filepath.Walk(src, func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, p)
		if err != nil {
			return err
		}
		target := filepath.Join(dst, rel)
		if info.IsDir() {
			return os.MkdirAll(target, info.Mode()|0o700)
		}
		return copyLegacyFile(target, p, info.Mode())
	})
}

func copyLegacyFile(dst, src string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
		return err
	}
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, in)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	return closeErr
}
