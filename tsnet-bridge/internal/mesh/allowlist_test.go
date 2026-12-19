package mesh

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestHostInboundProxyAcceptsAllowlistedLoginAndRejectsOthers(t *testing.T) {
	tsLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	hubLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer hubLn.Close()

	seen := make(chan VerifiedInboundPeer, 2)
	fb := &fakeBackend{
		listener: tsLn,
		status:   &RawTailnetStatus{BackendState: "Running", SelfUserID: 77},
		whoisMap: map[string]*VerifiedInboundPeer{
			"127.0.0.1": {
				Found:       true,
				SameUser:    false,
				IsTagged:    false,
				UserID:      88,
				LoginName:   "Member@Example.com",
				DisplayName: "Family Member",
				NodeName:    "lework-ios-member",
				TailscaleIP: "100.64.2.9",
			},
		},
	}

	mgr, err := NewManager(Config{
		StateDir:          t.TempDir(),
		Hostname:          "lework-hub",
		HubUpstreamAddr:   hubLn.Addr().String(),
		HubPort:           64450,
		AllowedLoginNames: []string{"member@example.com"},
	}, func(Config) (EngineBackend, error) { return fb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	go func() {
		for {
			c, aErr := hubLn.Accept()
			if aErr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				port := conn.RemoteAddr().(*net.TCPAddr).Port
				seen <- mgr.LookupInboundByLocalPort(port)
				_, _ = conn.Write([]byte("ALLOW_OK"))
			}(c)
		}
	}()

	// 1. Allowlisted non-owner login MUST be proxied and recorded with SameUser=false + real LoginName.
	c1, err := net.DialTimeout("tcp", tsLn.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c1.Close()
	buf := make([]byte, 8)
	if _, err := io.ReadFull(c1, buf); err != nil || string(buf) != "ALLOW_OK" {
		t.Fatalf("expected allowlisted peer to reach upstream, got %q (err=%v)", string(buf), err)
	}
	select {
	case v := <-seen:
		if !v.Found || v.SameUser || v.LoginName != "Member@Example.com" {
			t.Fatalf("unexpected verified peer: %+v", v)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for allowlisted peer WhoIs")
	}

	// 2. Removing the login via SetAllowedLoginNames MUST immediately drop subsequent connections at TCP layer.
	mgr.SetAllowedLoginNames(nil)
	c2, err := net.DialTimeout("tcp", tsLn.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	_ = c2.SetReadDeadline(time.Now().Add(800 * time.Millisecond))
	dropBuf := make([]byte, 16)
	if n, rErr := c2.Read(dropBuf); rErr == nil && n > 0 {
		t.Fatalf("expected removed login to be rejected, got %q", string(dropBuf[:n]))
	}
}

func TestHostInboundProxyRejectsTaggedPeerEvenIfLoginAllowlisted(t *testing.T) {
	tsLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	hubLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer hubLn.Close()

	fb := &fakeBackend{
		listener: tsLn,
		status:   &RawTailnetStatus{BackendState: "Running", SelfUserID: 77},
		whoisMap: map[string]*VerifiedInboundPeer{
			"127.0.0.1": {
				Found:       true,
				SameUser:    false,
				IsTagged:    true,
				UserID:      88,
				LoginName:   "member@example.com",
				DisplayName: "Tagged Box",
				NodeName:    "tagged-box",
				TailscaleIP: "100.64.2.10",
			},
		},
	}

	mgr, err := NewManager(Config{
		StateDir:          t.TempDir(),
		Hostname:          "lework-hub",
		HubUpstreamAddr:   hubLn.Addr().String(),
		HubPort:           64450,
		AllowedLoginNames: []string{"member@example.com"},
	}, func(Config) (EngineBackend, error) { return fb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	c, err := net.DialTimeout("tcp", tsLn.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetReadDeadline(time.Now().Add(800 * time.Millisecond))
	buf := make([]byte, 8)
	if n, rErr := c.Read(buf); rErr == nil && n > 0 {
		t.Fatalf("expected tagged node to be rejected, got %q", string(buf[:n]))
	}
}

func TestControlHTTPAllowlistAndEnsureForwarder(t *testing.T) {
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, aErr := echoLn.Accept()
			if aErr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	fb := &fakeBackend{
		dialAddr: echoLn.Addr().String(),
		status:   &RawTailnetStatus{BackendState: "Running", SelfUserID: 42},
	}
	mgr, err := NewManager(Config{
		StateDir: t.TempDir(),
		Hostname: "lework-ios",
		HubPort:  64450,
	}, func(Config) (EngineBackend, error) { return fb, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	const secret = "test-control-secret"
	port, srv, err := mgr.ServeControlHTTP(secret)
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()

	post := func(path string, payload any) (*http.Response, map[string]any) {
		raw, _ := json.Marshal(payload)
		req, _ := http.NewRequest(http.MethodPost, fmt.Sprintf("http://127.0.0.1:%d%s", port, path), bytes.NewReader(raw))
		req.Header.Set("Authorization", "Bearer "+secret)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("POST %s failed: %v", path, err)
		}
		defer resp.Body.Close()
		var parsed map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&parsed)
		return resp, parsed
	}

	// 1. Hot-update allowlist via control HTTP
	resp, data := post("/v1/allowlist", map[string]any{"logins": []string{"  Alice@Example.com ", "bob@example.com", "alice@example.com"}})
	if resp.StatusCode != http.StatusOK || data["ok"] != true {
		t.Fatalf("unexpected allowlist response: status=%d data=%+v", resp.StatusCode, data)
	}
	if !mgr.isAllowedLogin("alice@example.com") || !mgr.isAllowedLogin("BOB@EXAMPLE.COM") {
		t.Fatalf("expected normalized logins to be allowed")
	}

	// 2. Reject non-Tailnet IPs for EnsureForwarder
	for _, badIP := range []string{"127.0.0.1", "192.168.1.20", "8.8.8.8", "not-an-ip"} {
		badResp, _ := post("/v1/forwarder/ensure", map[string]any{"tailscaleIp": badIP})
		if badResp.StatusCode != http.StatusBadRequest {
			t.Fatalf("expected 400 for non-tailnet IP %q, got %d", badIP, badResp.StatusCode)
		}
	}

	// 3. Accept Tailnet IP and verify end-to-end echo through returned localProxyUrl
	okResp, okData := post("/v1/forwarder/ensure", map[string]any{"tailscaleIp": "100.84.60.99"})
	if okResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 for tailnet IP, got %d: %+v", okResp.StatusCode, okData)
	}
	proxyURL, _ := okData["localProxyUrl"].(string)
	if !strings.HasPrefix(proxyURL, "https://127.0.0.1:") {
		t.Fatalf("unexpected localProxyUrl: %q", proxyURL)
	}
	conn, err := net.DialTimeout("tcp", strings.TrimPrefix(proxyURL, "https://"), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = conn.Write([]byte("PING"))
	reply := make([]byte, 4)
	if _, err := io.ReadFull(conn, reply); err != nil || string(reply) != "PING" {
		t.Fatalf("expected PING echo, got %q (err=%v)", string(reply), err)
	}
}
