package androiddns

import (
	"bufio"
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestGlibcAliasNamesLengthsMatchTermux(t *testing.T) {
	for _, filesDir := range []string{
		"/data/user/0/com.aura.ai/files",
		"/data/data/com.aura.ai/files",
		"/data/user/0/ai.antigem/files",
	} {
		base, usrName, homeName, ok := GlibcAliasNames(filesDir)
		if !ok {
			t.Fatalf("expected alias names for %s", filesDir)
		}
		if got := len(base + "/" + usrName); got != len(termuxUsrPrefix) {
			t.Fatalf("usr alias length = %d (%s/%s), want %d", got, base, usrName, len(termuxUsrPrefix))
		}
		if got := len(base + "/" + homeName); got != len(termuxHomePrefix) {
			t.Fatalf("home alias length = %d (%s/%s), want %d", got, base, homeName, len(termuxHomePrefix))
		}
	}
	if _, _, _, ok := GlibcAliasNames("/data/data/com.termux/files"); ok {
		t.Fatal("com.termux should not need aliasing")
	}
}

func TestEnsureGlibcDNSAndPathsPatchesLibcInPlace(t *testing.T) {
	tmpRoot := t.TempDir()
	// Verify resolv.conf creation & broken symlink replacement even outside /data/data.
	prefix := filepath.Join(tmpRoot, "usr")
	home := filepath.Join(tmpRoot, "home")
	glibcEtc := filepath.Join(prefix, "glibc", "etc")
	_ = os.MkdirAll(glibcEtc, 0755)
	_ = os.MkdirAll(home, 0755)
	_ = os.Symlink("/nonexistent/resolv.conf", filepath.Join(glibcEtc, "resolv.conf"))

	EnsureGlibcDNSAndPaths(prefix, home)

	got, err := os.ReadFile(filepath.Join(glibcEtc, "resolv.conf"))
	if err != nil {
		t.Fatalf("read resolv.conf: %v", err)
	}
	if !strings.Contains(string(got), "nameserver 8.8.8.8") {
		t.Fatalf("expected fallback nameserver in resolv.conf, got %q", string(got))
	}
}

func TestPatchLogicPreservesByteLength(t *testing.T) {
	oldUsr := []byte(termuxUsrPrefix)
	base, u, _, ok := GlibcAliasNames("/data/user/0/com.aura.ai/files")
	if !ok {
		t.Fatal("expected ok")
	}
	newUsr := []byte(base + "/" + u)
	sample := []byte("\x00/data/data/com.termux/files/usr/glibc/etc/resolv.conf\x00OTHER\x00")
	patched := bytes.ReplaceAll(sample, oldUsr, newUsr)
	if len(patched) != len(sample) {
		t.Fatalf("length changed: %d vs %d", len(patched), len(sample))
	}
	if !bytes.Contains(patched, []byte("/data/data/com.aura.ai/files/u0/glibc/etc/resolv.conf\x00OTHER\x00")) {
		t.Fatalf("unexpected patched string: %q", string(patched))
	}
}

func TestLoopbackConnectProxyForwardsHTTP(t *testing.T) {
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("proxied-ok"))
	}))
	defer target.Close()

	pURL := LoopbackConnectProxyURL()
	if pURL == "" {
		t.Fatal("LoopbackConnectProxyURL returned empty")
	}
	parsed, err := url.Parse(pURL)
	if err != nil {
		t.Fatalf("parse proxy url: %v", err)
	}
	client := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(parsed)}}
	resp, err := client.Get(target.URL)
	if err != nil {
		t.Fatalf("proxy GET failed: %v", err)
	}
	defer resp.Body.Close()
	buf := make([]byte, 32)
	n, _ := resp.Body.Read(buf)
	if string(buf[:n]) != "proxied-ok" {
		t.Fatalf("unexpected response %q", string(buf[:n]))
	}
}

func TestLoopbackConnectProxyCONNECTTunnelAndIPv4First(t *testing.T) {
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp4: %v", err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, aerr := echoLn.Accept()
			if aerr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	// Verify DialIPv4First reaches an IPv4 listener cleanly.
	conn, err := DialIPv4First(context.Background(), &net.Dialer{Timeout: 3 * time.Second}, echoLn.Addr().String())
	if err != nil {
		t.Fatalf("DialIPv4First failed: %v", err)
	}
	_, _ = io.WriteString(conn, "ping")
	got := make([]byte, 4)
	if _, rerr := io.ReadFull(conn, got); rerr != nil || string(got) != "ping" {
		conn.Close()
		t.Fatalf("DialIPv4First echo = %q (%v)", string(got), rerr)
	}
	conn.Close()

	// Verify HTTP CONNECT tunnel over LoopbackConnectProxyURL works end-to-end.
	pURL := LoopbackConnectProxyURL()
	parsed, err := url.Parse(pURL)
	if err != nil {
		t.Fatalf("parse proxy url: %v", err)
	}
	pConn, err := net.DialTimeout("tcp", parsed.Host, 3*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer pConn.Close()
	_, _ = io.WriteString(pConn, "CONNECT "+echoLn.Addr().String()+" HTTP/1.1\r\nHost: "+echoLn.Addr().String()+"\r\n\r\n")
	br := bufio.NewReader(pConn)
	statusLine, err := br.ReadString('\n')
	if err != nil || !strings.Contains(statusLine, "200") {
		t.Fatalf("CONNECT status = %q (%v)", statusLine, err)
	}
	for {
		hdrLine, herr := br.ReadString('\n')
		if herr != nil {
			t.Fatalf("reading CONNECT headers: %v", herr)
		}
		if hdrLine == "\r\n" || hdrLine == "\n" {
			break
		}
	}
	_, _ = io.WriteString(pConn, "tunnel-ok")
	tunnelBuf := make([]byte, 9)
	if _, terr := io.ReadFull(br, tunnelBuf); terr != nil || string(tunnelBuf) != "tunnel-ok" {
		t.Fatalf("CONNECT tunnel echo = %q (%v)", string(tunnelBuf), terr)
	}
}
