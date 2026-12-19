package androiddns

import (
	"bufio"
	"bytes"
	"context"
	"debug/elf"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

const (
	termuxUsrPrefix  = "/data/data/com.termux/files/usr"  // 31 bytes
	termuxHomePrefix = "/data/data/com.termux/files/home" // 32 bytes
)

// GlibcAliasNames computes fixed-length replacement directory names under filesDir so hardcoded
// /data/data/com.termux/files/{usr,home} ELF strings in bundled glibc libraries can be patched
// in-place with identical byte lengths.
func GlibcAliasNames(filesDir string) (aliasBase, usrName, homeName string, ok bool) {
	norm := strings.TrimRight(filesDir, "/")
	if strings.HasPrefix(norm, "/data/user/0/") {
		norm = "/data/data/" + strings.TrimPrefix(norm, "/data/user/0/")
	}
	if !strings.HasPrefix(norm, "/data/data/") || norm == "/data/data/com.termux/files" {
		return "", "", "", false
	}
	uZeros := len(termuxUsrPrefix) - len(norm) - 2  // "/u" + zeros
	hZeros := len(termuxHomePrefix) - len(norm) - 2 // "/h" + zeros
	if uZeros < 0 || hZeros < 0 {
		return "", "", "", false
	}
	return norm, "u" + strings.Repeat("0", uZeros), "h" + strings.Repeat("0", hZeros), true
}

// EnsureGlibcDNSAndPaths guarantees valid DNS resolver files under $PREFIX/glibc/etc and repairs
// hardcoded com.termux paths inside bundled glibc shared objects on non-Termux Android package IDs.
func EnsureGlibcDNSAndPaths(prefix, homeDir string) {
	if prefix == "" {
		return
	}
	etcDir := filepath.Join(prefix, "etc")
	glibcDir := filepath.Join(prefix, "glibc")
	glibcEtc := filepath.Join(glibcDir, "etc")
	_ = os.MkdirAll(etcDir, 0755)
	_ = os.MkdirAll(glibcEtc, 0755)

	servers := ResolveNameserverIPs(prefix)
	var b strings.Builder
	for _, ip := range servers {
		fmt.Fprintf(&b, "nameserver %s\n", ip)
	}
	resolvContent := []byte(b.String())

	ensureResolvConfValid(filepath.Join(etcDir, "resolv.conf"), resolvContent)
	ensureResolvConfValid(filepath.Join(glibcEtc, "resolv.conf"), resolvContent)
	ensureFileIfMissingOrBroken(filepath.Join(glibcEtc, "nsswitch.conf"), []byte("hosts: files dns\nnetworks: files\nprotocols: files\nservices: files\n"))
	ensureFileIfMissingOrBroken(filepath.Join(glibcEtc, "hosts"), []byte("127.0.0.1 localhost\n::1 localhost\n"))

	if homeDir == "" {
		return
	}
	filesDir := filepath.Dir(strings.TrimRight(homeDir, "/"))
	aliasBase, usrName, homeName, ok := GlibcAliasNames(filesDir)
	if !ok {
		return
	}
	ensureSymlinkTarget(filepath.Join(filesDir, usrName), prefix)
	ensureSymlinkTarget(filepath.Join(filesDir, homeName), homeDir)

	oldUsr := []byte(termuxUsrPrefix)
	newUsr := []byte(aliasBase + "/" + usrName)
	oldHome := []byte(termuxHomePrefix)
	newHome := []byte(aliasBase + "/" + homeName)
	if len(oldUsr) != len(newUsr) || len(oldHome) != len(newHome) {
		return
	}

	glibcLib := filepath.Join(glibcDir, "lib")
	entries, err := os.ReadDir(glibcLib)
	if err != nil {
		return
	}
	for _, entry := range entries {
		if entry.IsDir() || !strings.Contains(entry.Name(), ".so") {
			continue
		}
		path := filepath.Join(glibcLib, entry.Name())
		info, err := os.Lstat(path)
		if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
			continue
		}
		data, err := os.ReadFile(path)
		if err != nil || (!bytes.Contains(data, oldUsr) && !bytes.Contains(data, oldHome)) {
			continue
		}
		patched := bytes.ReplaceAll(data, oldUsr, newUsr)
		patched = bytes.ReplaceAll(patched, oldHome, newHome)
		tmp := fmt.Sprintf("%s.tmp.%d", path, os.Getpid())
		if err := os.WriteFile(tmp, patched, info.Mode()&os.ModePerm); err != nil {
			_ = os.Remove(tmp)
			continue
		}
		if err := os.Rename(tmp, path); err != nil {
			_ = os.Remove(tmp)
		}
	}
}

// ResolveNameserverIPs returns deduplicated DNS IPs from existing resolv.conf files, plus public fallbacks.
func ResolveNameserverIPs(prefix string) []string {
	seen := make(map[string]struct{})
	var out []string
	addIP := func(ip string) {
		if net.ParseIP(ip) == nil {
			return
		}
		if _, exists := seen[ip]; !exists {
			seen[ip] = struct{}{}
			out = append(out, ip)
		}
	}
	candidates := []string{
		filepath.Join(prefix, "glibc", "etc", "resolv.conf"),
		filepath.Join(prefix, "etc", "resolv.conf"),
		"/etc/resolv.conf",
	}
	for _, p := range candidates {
		for _, hostPort := range readNameservers(p) {
			if host, _, err := net.SplitHostPort(hostPort); err == nil {
				addIP(host)
			}
		}
	}
	addIP("8.8.8.8")
	addIP("8.8.4.4")
	addIP("1.1.1.1")
	return out
}

func ensureResolvConfValid(path string, content []byte) {
	if fi, err := os.Stat(path); err == nil && fi.Size() > 0 {
		existing, readErr := os.ReadFile(path)
		if readErr == nil {
			txt := string(existing)
			// Refresh stale resolv.conf whenever it lacks reliable fallback resolvers or holds unroutable loopback-only entries
			hasFallback := strings.Contains(txt, "8.8.8.8") || strings.Contains(txt, "1.1.1.1")
			hasNonLoopback := false
			for _, hostPort := range readNameservers(path) {
				if host, _, splitErr := net.SplitHostPort(hostPort); splitErr == nil {
					if ip := net.ParseIP(host); ip != nil && !ip.IsLoopback() {
						hasNonLoopback = true
						break
					}
				}
			}
			if hasFallback && hasNonLoopback {
				return
			}
		}
	}
	if _, err := os.Lstat(path); err == nil {
		_ = os.Remove(path)
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, content, 0644); err == nil {
		if err := os.Rename(tmp, path); err != nil {
			_ = os.Remove(tmp)
		}
	}
}

func ensureFileIfMissingOrBroken(path string, content []byte) {
	if fi, err := os.Stat(path); err == nil && fi.Size() > 0 {
		return
	}
	if _, err := os.Lstat(path); err == nil {
		// Remove broken symlink if Stat failed above.
		_ = os.Remove(path)
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, content, 0644); err == nil {
		if err := os.Rename(tmp, path); err != nil {
			_ = os.Remove(tmp)
		}
	}
}

func ensureSymlinkTarget(linkPath, target string) {
	if cur, err := os.Readlink(linkPath); err == nil && cur == target {
		return
	}
	if _, err := os.Lstat(linkPath); err == nil {
		_ = os.Remove(linkPath)
	}
	_ = os.Symlink(target, linkPath)
}

// AppendSSLCertEnv ensures SSL_CERT_FILE, CURL_CA_BUNDLE, REQUESTS_CA_BUNDLE, GIT_SSL_CAINFO, and
// NODE_EXTRA_CA_CERTS point to an existing CA bundle on Android.
func AppendSSLCertEnv(prefix string, env []string) []string {
	has := func(key string) bool {
		p := key + "="
		for _, e := range env {
			if strings.HasPrefix(e, p) && len(e) > len(p) {
				return true
			}
		}
		return false
	}
	keys := []string{"SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "GIT_SSL_CAINFO"}
	allSet := true
	for _, k := range keys {
		if !has(k) {
			allSet = false
			break
		}
	}
	if allSet {
		return env
	}
	candidates := []string{
		filepath.Join(prefix, "etc", "tls", "cert.pem"),
		filepath.Join(prefix, "glibc", "etc", "ssl", "cert.pem"),
		"/etc/ssl/certs/ca-certificates.crt",
	}
	for _, c := range candidates {
		if prefix == "" && strings.HasPrefix(c, string(filepath.Separator)+"etc"+string(filepath.Separator)+"tls") {
			continue
		}
		if fi, err := os.Stat(c); err == nil && fi.Size() > 0 {
			for _, k := range keys {
				if !has(k) {
					env = append(env, k+"="+c)
				}
			}
			return env
		}
	}
	return env
}

// NeedsAndroidProxyForBinary reports whether bin is a non-bionic executable (e.g. static musl)
// running on Android without /etc/resolv.conf, which needs a loopback proxy to resolve DNS.
func NeedsAndroidProxyForBinary(bin string) bool {
	if runtime.GOOS != "android" {
		return false
	}
	if _, err := os.Stat("/etc/resolv.conf"); err == nil {
		return false
	}
	f, err := elf.Open(bin)
	if err != nil {
		return false
	}
	defer f.Close()
	for _, p := range f.Progs {
		if p.Type == elf.PT_INTERP {
			buf := make([]byte, p.Filesz)
			if _, err := p.ReadAt(buf, 0); err == nil {
				interp := string(bytes.TrimRight(buf, "\x00"))
				// Android bionic binaries use Android netd natively; glibc uses patched resolv.conf.
				if strings.Contains(interp, "linker") || strings.Contains(interp, "ld-linux") {
					return false
				}
			}
			return true
		}
	}
	// Static binary (no PT_INTERP): musl libc has no Android DNS resolver without /etc/resolv.conf.
	return true
}

var (
	proxyOnce sync.Once
	proxyURL  string
)

// DialIPv4First attempts IPv4 ("tcp4") first and falls back to IPv6 ("tcp6") only if IPv4 fails.
// This avoids stalls on Android devices where DNS returns AAAA records without a working IPv6 route.
func DialIPv4First(ctx context.Context, dialer *net.Dialer, addr string) (net.Conn, error) {
	if dialer == nil {
		dialer = &net.Dialer{Timeout: 20 * time.Second, KeepAlive: 30 * time.Second}
	}
	if host, _, err := net.SplitHostPort(addr); err == nil {
		if ip := net.ParseIP(host); ip != nil {
			if ip.To4() != nil {
				return dialer.DialContext(ctx, "tcp4", addr)
			}
			return dialer.DialContext(ctx, "tcp6", addr)
		}
	}

	v4Ctx := ctx
	var cancel context.CancelFunc
	v4Budget := dialer.Timeout
	if v4Budget <= 0 || v4Budget > 12*time.Second {
		v4Budget = 12 * time.Second
	}
	if dl, ok := ctx.Deadline(); !ok || time.Until(dl) > v4Budget {
		v4Ctx, cancel = context.WithTimeout(ctx, v4Budget)
		defer cancel()
	}

	conn, err4 := dialer.DialContext(v4Ctx, "tcp4", addr)
	if err4 == nil {
		return conn, nil
	}
	if ctx.Err() != nil {
		return nil, err4
	}
	conn6, err6 := dialer.DialContext(ctx, "tcp6", addr)
	if err6 == nil {
		return conn6, nil
	}
	return nil, fmt.Errorf("ipv4 dial failed (%v); ipv6 fallback failed: %w", err4, err6)
}

// NewIPv4FirstHTTPClient returns an HTTP client whose transport dials IPv4-first with IPv6 fallback.
func NewIPv4FirstHTTPClient(timeout time.Duration) *http.Client {
	dialer := &net.Dialer{Timeout: 20 * time.Second, KeepAlive: 30 * time.Second}
	tr := &http.Transport{
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			return DialIPv4First(ctx, dialer, addr)
		},
		ForceAttemptHTTP2:     true,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: time.Second,
	}
	return &http.Client{
		Timeout:   timeout,
		Transport: tr,
	}
}

// LoopbackConnectProxyURL starts a singleton HTTP CONNECT/forward proxy on 127.0.0.1 whose
// outbound dials run in Go using androiddns's resolver and IPv4-first connect logic.
func LoopbackConnectProxyURL() string {
	proxyOnce.Do(func() {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			return
		}
		proxyURL = "http://" + ln.Addr().String()
		dialer := &net.Dialer{Timeout: 20 * time.Second, KeepAlive: 30 * time.Second}
		forwardTransport := &http.Transport{
			DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
				return DialIPv4First(ctx, dialer, addr)
			},
			ForceAttemptHTTP2:     true,
			IdleConnTimeout:       90 * time.Second,
			TLSHandshakeTimeout:   10 * time.Second,
			ExpectContinueTimeout: time.Second,
		}
		srv := &http.Server{
			Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != http.MethodConnect {
					outReq := r.Clone(r.Context())
					outReq.RequestURI = ""
					resp, err := forwardTransport.RoundTrip(outReq)
					if err != nil {
						http.Error(w, err.Error(), http.StatusBadGateway)
						return
					}
					defer resp.Body.Close()
					for k, vv := range resp.Header {
						for _, v := range vv {
							w.Header().Add(k, v)
						}
					}
					w.WriteHeader(resp.StatusCode)
					_, _ = io.Copy(w, resp.Body)
					return
				}
				upstream, err := DialIPv4First(r.Context(), dialer, r.Host)
				if err != nil {
					http.Error(w, err.Error(), http.StatusBadGateway)
					return
				}
				hj, ok := w.(http.Hijacker)
				if !ok {
					upstream.Close()
					http.Error(w, "hijack unsupported", http.StatusInternalServerError)
					return
				}
				clientConn, bufRW, err := hj.Hijack()
				if err != nil {
					upstream.Close()
					return
				}
				_, _ = io.WriteString(clientConn, "HTTP/1.1 200 Connection Established\r\n\r\n")
				go func() {
					defer upstream.Close()
					defer clientConn.Close()
					if bufRW.Reader.Buffered() > 0 {
						_, _ = io.CopyN(upstream, bufRW, int64(bufRW.Reader.Buffered()))
					}
					_, _ = io.Copy(upstream, clientConn)
				}()
				go func() {
					defer upstream.Close()
					defer clientConn.Close()
					_, _ = io.Copy(clientConn, upstream)
				}()
			}),
		}
		go func() { _ = srv.Serve(ln) }()
	})
	return proxyURL
}

func readNameservers(path string) []string {
	f, err := os.Open(path)
	if err != nil {
		return nil
	}
	defer f.Close()
	var out []string
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		fields := strings.Fields(sc.Text())
		if len(fields) >= 2 && fields[0] == "nameserver" && net.ParseIP(fields[1]) != nil {
			out = append(out, net.JoinHostPort(fields[1], "53"))
		}
	}
	return out
}
