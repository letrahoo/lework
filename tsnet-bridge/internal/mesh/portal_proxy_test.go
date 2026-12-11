package mesh

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"
)

type recordingBackend struct {
	fakeBackend
	mu          sync.Mutex
	dialedAddrs []string
}

func (r *recordingBackend) Dial(_ context.Context, network, addr string) (net.Conn, error) {
	r.mu.Lock()
	r.dialedAddrs = append(r.dialedAddrs, addr)
	r.mu.Unlock()
	return net.Dial(network, r.dialAddr)
}

func (r *recordingBackend) lastDialed() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.dialedAddrs) == 0 {
		return ""
	}
	return r.dialedAddrs[len(r.dialedAddrs)-1]
}

func startEchoServer(t *testing.T) (net.Listener, string) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()
	return ln, ln.Addr().String()
}

func basicProxyAuth(user, pass string) string {
	return "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+pass))
}

func readStatusLineAndHeaders(t *testing.T, br *bufio.Reader) (string, string) {
	t.Helper()
	var buf strings.Builder
	first, err := br.ReadString('\n')
	if err != nil {
		t.Fatalf("read status line: %v", err)
	}
	buf.WriteString(first)
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			t.Fatalf("read header line: %v", err)
		}
		buf.WriteString(line)
		if line == "\r\n" {
			break
		}
	}
	return strings.TrimSpace(first), buf.String()
}

func TestPortalProxyAuthRetryAndTailnetDial(t *testing.T) {
	_, echoAddr := startEchoServer(t)
	rb := &recordingBackend{
		fakeBackend: fakeBackend{
			dialAddr: echoAddr,
			status: &RawTailnetStatus{
				BackendState: "Running",
				SelfUserID:   42,
				SelfHostName: "lework-ios",
				SelfIPs:      []string{"100.64.0.9"},
			},
		},
	}

	mgr, err := NewManager(Config{
		StateDir: t.TempDir(),
		Hostname: "lework-ios",
		HubPort:  64450,
	}, func(Config) (EngineBackend, error) { return rb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	info := mgr.ConfigurePortalProxy(PortalProxyConfig{
		Rules: []PortalProxyRule{
			{Host: "mac-mini.tail5462c0.ts.net", Port: 8449},
			{Host: "lesume.test.letra.xin", Port: 443, DialHost: "100.80.10.35"},
			// Malicious rule attempting loopback dial MUST be stripped:
			{Host: "127.0.0.1", Port: 8317},
			{Host: "evil.example", Port: 443, DialHost: "127.0.0.1"},
		},
	})
	if !info.Available || !info.Running || info.Port <= 0 || info.Username == "" || info.Password == "" {
		t.Fatalf("unexpected portal proxy info: %+v", info)
	}
	if info.RuleCount != 2 {
		t.Fatalf("expected 2 sanitized rules, got %d", info.RuleCount)
	}

	// 1. Unauthenticated CONNECT returns 407 and keeps the TCP connection alive for retry.
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	br := bufio.NewReader(conn)

	_, _ = io.WriteString(conn, "CONNECT mac-mini.tail5462c0.ts.net:8449 HTTP/1.1\r\nHost: mac-mini.tail5462c0.ts.net:8449\r\n\r\n")
	status, rawHdrs := readStatusLineAndHeaders(t, br)
	if !strings.Contains(status, "407") {
		t.Fatalf("expected 407 on missing auth, got %q", status)
	}
	if !strings.Contains(strings.ToLower(rawHdrs), "connection: keep-alive") {
		t.Fatalf("expected keep-alive on first 407, got:\n%s", rawHdrs)
	}

	// Retry on the SAME connection with valid Basic credentials.
	authHdr := basicProxyAuth(info.Username, info.Password)
	_, _ = fmt.Fprintf(conn, "CONNECT mac-mini.tail5462c0.ts.net:8449 HTTP/1.1\r\nHost: mac-mini.tail5462c0.ts.net:8449\r\nProxy-Authorization: %s\r\n\r\n", authHdr)
	status, _ = readStatusLineAndHeaders(t, br)
	if !strings.Contains(status, "200") {
		t.Fatalf("expected 200 after retry with valid auth, got %q", status)
	}
	if got := rb.lastDialed(); got != "mac-mini.tail5462c0.ts.net:8449" {
		t.Fatalf("expected tsnet dial mac-mini.tail5462c0.ts.net:8449, got %q", got)
	}
	_, _ = io.WriteString(conn, "hello-tailnet")
	reply := make([]byte, len("hello-tailnet"))
	if _, err := io.ReadFull(br, reply); err != nil {
		t.Fatalf("echo read failed: %v", err)
	}
	if string(reply) != "hello-tailnet" {
		t.Fatalf("unexpected tunnel echo %q", string(reply))
	}

	// 2. Split-horizon rule dials DialHost over tsnet while client sends original hostname.
	conn2, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn2.Close()
	br2 := bufio.NewReader(conn2)
	_, _ = fmt.Fprintf(conn2, "CONNECT lesume.test.letra.xin:443 HTTP/1.1\r\nHost: lesume.test.letra.xin:443\r\nProxy-Authorization: %s\r\n\r\n", authHdr)
	status, _ = readStatusLineAndHeaders(t, br2)
	if !strings.Contains(status, "200") {
		t.Fatalf("expected 200 for split-horizon portal, got %q", status)
	}
	if got := rb.lastDialed(); got != "100.80.10.35:443" {
		t.Fatalf("expected tsnet dial 100.80.10.35:443, got %q", got)
	}

	// 3. Unauthorized host is blocked with 403 Forbidden.
	conn3, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn3.Close()
	br3 := bufio.NewReader(conn3)
	_, _ = fmt.Fprintf(conn3, "CONNECT mac-mini.tail5462c0.ts.net:8445 HTTP/1.1\r\nHost: mac-mini.tail5462c0.ts.net:8445\r\nProxy-Authorization: %s\r\n\r\n", authHdr)
	status, _ = readStatusLineAndHeaders(t, br3)
	if !strings.Contains(status, "403") {
		t.Fatalf("expected 403 for unlisted port, got %q", status)
	}

	// 4. Plain HTTP GET is rejected with 405.
	conn4, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn4.Close()
	br4 := bufio.NewReader(conn4)
	_, _ = fmt.Fprintf(conn4, "GET http://mac-mini.tail5462c0.ts.net:8449/ HTTP/1.1\r\nHost: mac-mini.tail5462c0.ts.net:8449\r\nProxy-Authorization: %s\r\n\r\n", authHdr)
	status, _ = readStatusLineAndHeaders(t, br4)
	if !strings.Contains(status, "405") {
		t.Fatalf("expected 405 for non-CONNECT method, got %q", status)
	}
}

func TestPortalProxyPublicPassthroughBlocksPrivateIPsAndTailnet(t *testing.T) {
	_, tailnetEcho := startEchoServer(t)
	_, publicEcho := startEchoServer(t)

	rb := &recordingBackend{
		fakeBackend: fakeBackend{
			dialAddr: tailnetEcho,
			status: &RawTailnetStatus{
				BackendState: "Running",
				SelfUserID:   42,
			},
		},
	}
	mgr, err := NewManager(Config{
		StateDir: t.TempDir(),
		Hostname: "lework-ios",
	}, func(Config) (EngineBackend, error) { return rb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	info := mgr.ConfigurePortalProxy(PortalProxyConfig{
		Rules: []PortalProxyRule{
			{Host: "mac-mini.tail5462c0.ts.net", Port: 8449},
		},
		AllowPublicPassthrough: true,
	})

	var directDialed string
	mgr.portalMu.Lock()
	mgr.portalProxy.mu.Lock()
	mgr.portalProxy.resolveIPs = func(_ context.Context, host string) ([]netip.Addr, error) {
		switch host {
		case "github.com":
			return []netip.Addr{netip.MustParseAddr("140.82.112.4")}, nil
		case "rebind.example":
			return []netip.Addr{netip.MustParseAddr("140.82.112.4"), netip.MustParseAddr("127.0.0.1")}, nil
		case "lan-leak.example":
			return []netip.Addr{netip.MustParseAddr("192.168.31.1")}, nil
		case "tailnet-leak.example":
			return []netip.Addr{netip.MustParseAddr("100.84.60.99")}, nil
		case "metadata.example":
			return []netip.Addr{netip.MustParseAddr("169.254.169.254")}, nil
		default:
			return nil, fmt.Errorf("unknown test host %s", host)
		}
	}
	mgr.portalProxy.directDial = func(_ context.Context, network, addr string) (net.Conn, error) {
		directDialed = addr
		return net.Dial(network, publicEcho)
	}
	mgr.portalProxy.mu.Unlock()
	mgr.portalMu.Unlock()

	authHdr := basicProxyAuth(info.Username, info.Password)

	// Allowed public OAuth host -> dials verified public IP directly.
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	br := bufio.NewReader(conn)
	_, _ = fmt.Fprintf(conn, "CONNECT github.com:443 HTTP/1.1\r\nHost: github.com:443\r\nProxy-Authorization: %s\r\n\r\n", authHdr)
	status, _ := readStatusLineAndHeaders(t, br)
	_ = conn.Close()
	if !strings.Contains(status, "200") {
		t.Fatalf("expected 200 for public github.com, got %q", status)
	}
	if directDialed != "140.82.112.4:443" {
		t.Fatalf("expected direct dial to verified IP 140.82.112.4:443, got %q", directDialed)
	}

	// All internal/private/Tailnet/metadata targets MUST be rejected with 403.
	blockedTargets := []string{
		"rebind.example:443",
		"lan-leak.example:443",
		"tailnet-leak.example:443",
		"metadata.example:443",
		"other-host.tail5462c0.ts.net:443",
		"100.84.60.99:443",
		"127.0.0.1:443",
		"github.com:22",
	}
	for _, target := range blockedTargets {
		c, dErr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", info.Port), 2*time.Second)
		if dErr != nil {
			t.Fatal(dErr)
		}
		r := bufio.NewReader(c)
		_, _ = fmt.Fprintf(c, "CONNECT %s HTTP/1.1\r\nHost: %s\r\nProxy-Authorization: %s\r\n\r\n", target, target, authHdr)
		st, _ := readStatusLineAndHeaders(t, r)
		_ = c.Close()
		if !strings.Contains(st, "403") {
			t.Fatalf("expected 403 for blocked target %s, got %q", target, st)
		}
	}
}

func TestPortalProxyControlHTTPAndHostModeGuard(t *testing.T) {
	hostLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer hostLn.Close()

	rb := &recordingBackend{
		fakeBackend: fakeBackend{
			listener: hostLn,
			status:   &RawTailnetStatus{BackendState: "Running", SelfUserID: 42},
		},
	}

	// Host mode must refuse portal proxy.
	hostMgr, err := NewManager(Config{
		StateDir:        t.TempDir(),
		Hostname:        "lework-hub-mac",
		HubUpstreamAddr: "127.0.0.1:64450",
	}, func(Config) (EngineBackend, error) { return rb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer hostMgr.Close()
	if hostInfo := hostMgr.ConfigurePortalProxy(PortalProxyConfig{}); hostInfo.Available || hostInfo.Running {
		t.Fatalf("expected host mode portal proxy disabled, got %+v", hostInfo)
	}

	// Client mode control HTTP endpoint round-trip.
	clientMgr, err := NewManager(Config{
		StateDir: t.TempDir(),
		Hostname: "lework-android",
	}, func(Config) (EngineBackend, error) { return rb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer clientMgr.Close()

	ctlPort, srv, err := clientMgr.ServeControlHTTP("test-secret")
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()

	payload, _ := json.Marshal(PortalProxyConfig{
		Rules: []PortalProxyRule{
			{Host: "mac-mini.tail5462c0.ts.net", Port: 8452},
		},
	})
	req, _ := http.NewRequest(http.MethodPost, fmt.Sprintf("http://127.0.0.1:%d/v1/portal-proxy/configure", ctlPort), bytes.NewReader(payload))
	req.Header.Set("Authorization", "Bearer test-secret")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 from control HTTP, got %d", resp.StatusCode)
	}
	var got PortalProxyInfo
	if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
		t.Fatal(err)
	}
	if !got.Running || got.Port <= 0 || got.RuleCount != 1 {
		t.Fatalf("unexpected control HTTP portal proxy response: %+v", got)
	}
}
