package plugins

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"path"
	"sort"
	"strings"
)

// RepoDetails is what the app shows before a repository plugin is installed or updated (Settings → Custom AntiGem
// Plugins → Repositories → View / Install): who made it, where it comes from, and what its manifest asks for.
// A community plugin's manifest is read from its author's repository at the reviewed commit and must match the
// listed SHA-256, so the screen shows exactly what an install would place.
type RepoDetails struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Version     string `json:"version"`
	Description string `json:"description"`
	// Author is the manifest's author (a string, or the name of an {name, url} object)
	Author   string `json:"author"`
	Homepage string `json:"homepage"`
	License  string `json:"license"`
	// Owner and Upstream (repo@commit) are set for community plugins: the GitHub user who listed it and its source
	Owner    string `json:"owner"`
	Upstream string `json:"upstream"`
	// Permissions and HostPermissions are the manifest's lists; Sites are the pages its content scripts run on
	Permissions     []string `json:"permissions"`
	HostPermissions []string `json:"hostPermissions"`
	Sites           []string `json:"sites"`
	Tools           []string `json:"tools"`
	// Skills are the skills/<name>.md files, when the plugin's file list is known (nil: unknown)
	Skills []string `json:"skills"`
	// Files and Bytes are known for community plugins (0 otherwise)
	Files int   `json:"files"`
	Bytes int64 `json:"bytes"`
	// Links for the user: the plugin's code on GitHub (a community plugin's at the reviewed commit), the issues of
	// the repository its code lives in, and the author's page (a community owner's GitHub profile, else the
	// manifest's author url). Homepage and AuthorURL are only kept when they are http(s) links.
	SourceURL string `json:"sourceUrl"`
	IssuesURL string `json:"issuesUrl"`
	AuthorURL string `json:"authorUrl"`
}

const maxManifestBytes = 8 << 20

// repoDetails reads plugin p of repository r.
func (m *Manager) repoDetails(r Repo, p string) (RepoDetails, error) {
	if strings.HasPrefix(p, "community/") {
		return m.communityDetails(r, p)
	}
	data, err := m.fetchLimited(m.rawURL(r, p+"/manifest.json"), maxManifestBytes)
	if err != nil {
		return RepoDetails{}, err
	}
	d, err := detailsFromManifest(data)
	if err != nil {
		return d, err
	}
	d.SourceURL = "https://github.com/" + r.slug() + "/tree/" + encodePath(r.ref()) + "/" + encodePath(p)
	d.IssuesURL = "https://github.com/" + r.slug() + "/issues"
	// the skills folder needs the file list (one GitHub API call); without it the skills are just not shown
	if files, terr := m.tree(r); terr == nil {
		var names []string
		for _, f := range files {
			if strings.HasPrefix(f.Path, p+"/") {
				names = append(names, strings.TrimPrefix(f.Path, p+"/"))
			}
		}
		d.Skills = skillNames(names)
	}
	return d, nil
}

func (m *Manager) communityDetails(r Repo, p string) (RepoDetails, error) {
	entry, err := m.communityEntryAt(r, p)
	if err != nil {
		return RepoDetails{}, err
	}
	var manifest *communityFile
	names := make([]string, 0, len(entry.Files))
	var total int64
	for i, f := range entry.Files {
		names = append(names, f.Path)
		total += f.Size
		if f.Path == "manifest.json" {
			manifest = &entry.Files[i]
		}
	}
	if manifest == nil {
		return RepoDetails{}, fmt.Errorf("%s lists no manifest.json", p)
	}
	prefix := ""
	if entry.Source.Path != "" {
		prefix = entry.Source.Path + "/"
	}
	u := "https://raw.githubusercontent.com/" + entry.Source.Repo + "/" + entry.Source.Commit + "/" + encodePath(prefix+"manifest.json")
	data, err := m.fetchLimited(u, maxManifestBytes)
	if err != nil {
		return RepoDetails{}, err
	}
	sum := sha256.Sum256(data)
	if int64(len(data)) != manifest.Size || hex.EncodeToString(sum[:]) != manifest.SHA256 {
		return RepoDetails{}, hashMismatch{"manifest.json"}
	}
	d, err := detailsFromManifest(data)
	if err != nil {
		return d, err
	}
	d.Owner = entry.Owner
	d.Upstream = entry.Source.Repo + "@" + entry.Source.Commit
	d.SourceURL = "https://github.com/" + entry.Source.Repo + "/tree/" + entry.Source.Commit
	if entry.Source.Path != "" {
		d.SourceURL += "/" + encodePath(entry.Source.Path)
	}
	d.IssuesURL = "https://github.com/" + entry.Source.Repo + "/issues"
	d.AuthorURL = "https://github.com/" + entry.Owner
	d.Skills = skillNames(names)
	d.Files, d.Bytes = len(entry.Files), total
	return d, nil
}

func detailsFromManifest(data []byte) (RepoDetails, error) {
	var manifest map[string]interface{}
	if err := json.Unmarshal(data, &manifest); err != nil {
		return RepoDetails{}, fmt.Errorf("manifest.json is not valid JSON: %w", err)
	}
	author := authorName(manifest["author"])
	authorURL := ""
	if obj, ok := manifest["author"].(map[string]interface{}); ok {
		authorURL = webLink(str(obj["url"]))
	}
	d := RepoDetails{
		ID: str(manifest["id"]), Name: str(manifest["name"]), Version: str(manifest["version"]),
		Description: str(manifest["description"]), Author: author, Homepage: webLink(str(manifest["homepage"])), License: str(manifest["license"]),
		AuthorURL:   authorURL,
		Permissions: strings2(manifest["permissions"]), HostPermissions: strings2(manifest["host_permissions"]),
		Sites: []string{}, Tools: []string{},
	}
	seen := map[string]bool{}
	for _, s := range arr(manifest["content_scripts"]) {
		script, _ := s.(map[string]interface{})
		for _, match := range strings2(script["matches"]) {
			if !seen[match] {
				seen[match] = true
				d.Sites = append(d.Sites, match)
			}
		}
	}
	for _, t := range arr(manifest["mcp_tools"]) {
		tool, _ := t.(map[string]interface{})
		if name := str(tool["name"]); name != "" {
			d.Tools = append(d.Tools, name)
		}
	}
	return d, nil
}

// authorName reads a manifest or index "author": a string, or the name of an {name, url} object.
func authorName(v interface{}) string {
	if obj, ok := v.(map[string]interface{}); ok {
		return str(obj["name"])
	}
	return str(v)
}

// webLink keeps u only when it is an http(s) link (manifests are written by plugin authors).
func webLink(u string) string {
	if parsed, err := url.Parse(u); err == nil && (parsed.Scheme == "https" || parsed.Scheme == "http") && parsed.Host != "" {
		return u
	}
	return ""
}

// skillNames are the skills among a plugin's files: each skills/<name>.md directly in the skills folder.
func skillNames(files []string) []string {
	out := []string{}
	for _, f := range files {
		if strings.HasPrefix(f, "skills/") && strings.Count(f, "/") == 1 && strings.EqualFold(path.Ext(f), ".md") {
			out = append(out, strings.TrimSuffix(strings.TrimPrefix(f, "skills/"), path.Ext(f)))
		}
	}
	sort.Strings(out)
	return out
}

// fetchLimited downloads u, failing when it is missing or larger than limit bytes.
func (m *Manager) fetchLimited(u string, limit int64) ([]byte, error) {
	resp, err := m.get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, errors.New(path.Base(u) + " not found")
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("HTTP %d reading %s", resp.StatusCode, path.Base(u))
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, fmt.Errorf("%s is too large", path.Base(u))
	}
	return data, nil
}
