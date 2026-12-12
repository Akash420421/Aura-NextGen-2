package plugins

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Community plugins stay in their authors' repositories. A plugin repository lists them in community-plugins.json
// (written by its tools/community.py after a maintainer reviewed each one): the author's repository, the reviewed
// commit, the plugin's folder and every file with its size and SHA-256. They are listed next to the repository's own
// plugins under the virtual path community/<id>, and installed from the author's repository at that commit, refusing
// any file that differs from the list. Older bridges never read this file, so they only see the repository's own plugins.

const communityIndex = "community-plugins.json"

var (
	communityCommit = regexp.MustCompile(`^[0-9a-f]{40}$`)
	communitySHA    = regexp.MustCompile(`^[0-9a-f]{64}$`)
	communityRepo   = regexp.MustCompile(`^[A-Za-z0-9-]{1,39}/[A-Za-z0-9._-]{1,100}$`)
)

type communityFile struct {
	Path   string `json:"path"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
	Exec   bool   `json:"exec"`
}

type communityEntry struct {
	Path        string `json:"path"`
	ID          string `json:"id"`
	Name        string `json:"name"`
	Version     string `json:"version"`
	Description string `json:"description"`
	Icon        string `json:"icon"`
	Owner       string `json:"owner"`
	Source      struct {
		Repo   string `json:"repo"`
		Commit string `json:"commit"`
		Path   string `json:"path"`
	} `json:"source"`
	Files []communityFile `json:"files"`
}

// communityList reads r's community-plugins.json; none (nil, nil) when the repository has no such file.
func (m *Manager) communityList(r Repo) ([]communityEntry, error) {
	resp, err := m.get(m.rawURL(r, communityIndex))
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, nil
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("HTTP %d reading %s", resp.StatusCode, communityIndex)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, 16<<20+1))
	if err != nil {
		return nil, err
	}
	if len(data) > 16<<20 {
		return nil, fmt.Errorf("%s is too large", communityIndex)
	}
	var parsed struct {
		Format  int              `json:"format"`
		Plugins []communityEntry `json:"plugins"`
	}
	if err := json.Unmarshal(data, &parsed); err != nil {
		return nil, fmt.Errorf("%s is not valid JSON: %w", communityIndex, err)
	}
	if parsed.Format > 1 {
		return nil, fmt.Errorf("%s needs a newer AntiGem", communityIndex)
	}
	var out []communityEntry
	for _, e := range parsed.Plugins {
		if e.validate() == nil {
			out = append(out, e)
		}
	}
	return out, nil
}

func (e communityEntry) validate() error {
	if !strings.HasPrefix(e.Path, "community/") || !validPath(e.Path) || !idPattern.MatchString(e.ID) {
		return fmt.Errorf("invalid community entry %q", e.Path)
	}
	if !communityRepo.MatchString(e.Source.Repo) || !communityCommit.MatchString(e.Source.Commit) {
		return fmt.Errorf("%s: invalid source", e.Path)
	}
	if e.Source.Path != "" && !validPath(e.Source.Path) {
		return fmt.Errorf("%s: invalid source folder", e.Path)
	}
	if len(e.Files) == 0 || len(e.Files) > maxEntries {
		return fmt.Errorf("%s: invalid file list", e.Path)
	}
	var total int64
	seen := map[string]bool{}
	hasManifest := false
	for _, f := range e.Files {
		if !validPath(f.Path) || seen[f.Path] || f.Size < 0 || f.Size > maxFileBytes || !communitySHA.MatchString(f.SHA256) {
			return fmt.Errorf("%s: invalid file %q", e.Path, f.Path)
		}
		seen[f.Path] = true
		hasManifest = hasManifest || f.Path == "manifest.json"
		total += f.Size
	}
	if total > maxTotal || !hasManifest {
		return fmt.Errorf("%s: invalid file list", e.Path)
	}
	return nil
}

func (e communityEntry) plugin() RepoPlugin {
	icon := ""
	if strings.HasPrefix(e.Icon, "https://raw.githubusercontent.com/"+e.Source.Repo+"/"+e.Source.Commit+"/") {
		icon = e.Icon
	}
	return RepoPlugin{Path: e.Path, ID: e.ID, Name: e.Name, Version: e.Version, Description: e.Description, IconURL: icon,
		Owner: e.Owner, Upstream: e.Source.Repo}
}

// communityEntryAt finds the entry for path p in r's list (r pinned to a commit by the caller).
func (m *Manager) communityEntryAt(r Repo, p string) (communityEntry, error) {
	list, err := m.communityList(r)
	if err != nil {
		return communityEntry{}, err
	}
	for _, e := range list {
		if e.Path == p {
			return e, nil
		}
	}
	return communityEntry{}, fmt.Errorf("%s is not in %s's community list", p, r.slug())
}

// downloadCommunity fetches every listed file from the author's repository at the reviewed commit into dest and
// checks its size and SHA-256; any difference fails the whole install.
func (m *Manager) downloadCommunity(e communityEntry, dest string, t *progressTracker) error {
	var total int64
	for _, f := range e.Files {
		total += f.Size
	}
	t.set(func(pr *Progress) { *pr = Progress{Phase: "downloading", BytesTotal: total, FilesTotal: len(e.Files)} })
	prefix := ""
	if e.Source.Path != "" {
		prefix = e.Source.Path + "/"
	}
	base := "https://raw.githubusercontent.com/" + e.Source.Repo + "/" + e.Source.Commit + "/"
	sem := make(chan struct{}, 6)
	errs := make(chan error, len(e.Files))
	var wg sync.WaitGroup
	for _, f := range e.Files {
		wg.Add(1)
		go func(f communityFile) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			var err error
			for attempt := 0; attempt < 3; attempt++ {
				if err = m.downloadChecked(base+encodePath(prefix+f.Path), dest, f, t); err == nil {
					break
				}
				if _, mismatch := err.(hashMismatch); mismatch {
					break
				}
				time.Sleep(time.Duration(attempt+1) * 400 * time.Millisecond)
			}
			if err == nil {
				t.set(func(pr *Progress) { pr.FilesDone++ })
			}
			errs <- err
		}(f)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			return err
		}
	}
	return nil
}

type hashMismatch struct{ file string }

func (h hashMismatch) Error() string {
	return fmt.Sprintf("%s is not the reviewed file (its SHA-256 differs): refusing to install", h.file)
}

func (m *Manager) downloadChecked(u, dest string, f communityFile, t *progressTracker) error {
	target, err := safeTarget(dest, f.Path)
	if err != nil {
		return err
	}
	resp, err := m.get(u)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d for %s", resp.StatusCode, f.Path)
	}
	mode := os.FileMode(0o644)
	if f.Exec {
		mode = 0o755
	}
	out, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(out, h), io.LimitReader(t.counting(resp.Body), f.Size+1))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	if n != f.Size || hex.EncodeToString(h.Sum(nil)) != f.SHA256 {
		_ = os.Remove(target)
		return hashMismatch{f.Path}
	}
	if f.Exec {
		return os.Chmod(target, 0o755)
	}
	return nil
}
