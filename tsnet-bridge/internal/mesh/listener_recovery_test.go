package mesh

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func TestPortalProxyRecoversAfterListenerReclaimed(t *testing.T) {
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

	rules := []PortalProxyRule{
		{Host: "mac-mini.tail5462c0.ts.net", Port: 8451},
	}
	first := mgr.ConfigurePortalProxy(PortalProxyConfig{Rules: rules})
	if !first.Running || first.Port <= 0 {
		t.Fatalf("expected initial portal proxy running, got %+v", first)
	}

	// Simulate iOS background suspension reclaiming the listening TCP socket.
	mgr.portalMu.Lock()
	ps := mgr.portalProxy
	mgr.portalMu.Unlock()
	if ps == nil {
		t.Fatal("expected active portalProxyState")
	}
	_ = ps.ln.Close()

	// Wait briefly for servePortalProxy defer or liveness probe to observe closure.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		st := mgr.PortalProxyStatus()
		if !st.Running {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if st := mgr.PortalProxyStatus(); st.Running {
		t.Fatalf("expected PortalProxyStatus Running=false after listener death, got %+v", st)
	}

	// Next ConfigurePortalProxy must bind a fresh live listener instead of returning the dead port.
	recovered := mgr.ConfigurePortalProxy(PortalProxyConfig{Rules: rules})
	if !recovered.Running || recovered.Port <= 0 {
		t.Fatalf("expected recovered portal proxy running, got %+v", recovered)
	}
	if recovered.Port == first.Port {
		t.Fatalf("expected new port after recovery, still got %d", recovered.Port)
	}
	if recovered.Password == first.Password {
		t.Fatal("expected fresh credentials after portal proxy restart")
	}

	// Verify the recovered listener actually accepts CONNECT and relays data.
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", recovered.Port), 2*time.Second)
	if err != nil {
		t.Fatalf("dial recovered proxy: %v", err)
	}
	defer conn.Close()
	br := bufio.NewReader(conn)
	_, _ = fmt.Fprintf(
		conn,
		"CONNECT mac-mini.tail5462c0.ts.net:8451 HTTP/1.1\r\nHost: mac-mini.tail5462c0.ts.net:8451\r\nProxy-Authorization: %s\r\n\r\n",
		basicProxyAuth(recovered.Username, recovered.Password),
	)
	status, _ := readStatusLineAndHeaders(t, br)
	if !strings.Contains(status, "200") {
		t.Fatalf("expected 200 Connection Established on recovered proxy, got %q", status)
	}
	_, _ = io.WriteString(conn, "ping-health")
	buf := make([]byte, len("ping-health"))
	if _, err := io.ReadFull(br, buf); err != nil {
		t.Fatalf("read echoed payload: %v", err)
	}
	if string(buf) != "ping-health" {
		t.Fatalf("unexpected echo %q", string(buf))
	}
}

func TestPortalProxyForceRestartRotatesListenerAndKeepsLiveDuringNotify(t *testing.T) {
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

	rules := []PortalProxyRule{
		{Host: "mac-mini.tail5462c0.ts.net", Port: 8451},
	}
	first := mgr.ConfigurePortalProxy(PortalProxyConfig{Rules: rules})
	if !first.Running {
		t.Fatalf("expected initial proxy running: %+v", first)
	}

	// NotifyNetworkChange must keep a healthy live portal proxy intact (e.g. short OAuth app switch).
	_ = mgr.NotifyNetworkChange(context.Background(), "", "")
	afterNotify := mgr.PortalProxyStatus()
	if !afterNotify.Running || afterNotify.Port != first.Port {
		t.Fatalf("expected live portal proxy preserved across NotifyNetworkChange, got %+v (want port %d)", afterNotify, first.Port)
	}

	// Explicit ForceRestart must rotate listener port and close the previous listener.
	restarted := mgr.ConfigurePortalProxy(PortalProxyConfig{
		Rules:        rules,
		ForceRestart: true,
	})
	if !restarted.Running || restarted.Port <= 0 || restarted.Port == first.Port {
		t.Fatalf("expected ForceRestart to bind new port (old %d), got %+v", first.Port, restarted)
	}
	if isPortalProxyAlive(first.Port) {
		t.Fatalf("expected old portal proxy port %d to be closed", first.Port)
	}
	if !isPortalProxyAlive(restarted.Port) {
		t.Fatalf("expected restarted portal proxy port %d to be alive", restarted.Port)
	}
}

func TestForwarderRecoversAfterListenerReclaimed(t *testing.T) {
	_, echoAddr := startEchoServer(t)
	rb := &recordingBackend{
		fakeBackend: fakeBackend{
			dialAddr: echoAddr,
			status: &RawTailnetStatus{
				BackendState: "Running",
				SelfUserID:   42,
				SelfHostName: "lework-ios",
				SelfIPs:      []string{"100.64.0.9"},
				Peers: []RawPeerInfo{
					{
						UserID:       42,
						HostName:     "lework-hub-mac-mini",
						OS:           "macOS",
						Online:       true,
						TailscaleIPs: []string{"100.84.60.99"},
					},
				},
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

	firstURL, err := mgr.EnsureForwarderForIP("100.84.60.99")
	if err != nil {
		t.Fatalf("EnsureForwarderForIP failed: %v", err)
	}

	// Simulate iOS reclaiming the forwarder listener socket.
	mgr.forwardMu.Lock()
	f := mgr.forwarders["100.84.60.99"]
	mgr.forwardMu.Unlock()
	if f == nil {
		t.Fatal("expected active localForwarder")
	}
	_ = f.ln.Close()

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if f.dead.Load() {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if !f.dead.Load() {
		t.Fatal("expected serveForwarder defer to mark reclaimed forwarder dead")
	}

	// NotifyNetworkChange must prune the dead forwarder and recreate a live one in Status.
	snap := mgr.NotifyNetworkChange(context.Background(), "", "")
	if len(snap.Peers) != 1 || snap.Peers[0].LocalProxyURL == "" {
		t.Fatalf("expected recreated forwarder in NotifyNetworkChange snapshot, got %+v", snap.Peers)
	}
	if snap.Peers[0].LocalProxyURL == firstURL {
		t.Fatalf("expected new forwarder URL after listener reclaim, still got %s", firstURL)
	}

	// Verify the recreated forwarder relays bytes cleanly.
	addr := strings.TrimPrefix(snap.Peers[0].LocalProxyURL, "https://")
	conn, err := net.DialTimeout("tcp", addr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial recovered forwarder %s: %v", addr, err)
	}
	defer conn.Close()
	_, _ = io.WriteString(conn, "hub-ok")
	reply := make([]byte, len("hub-ok"))
	if _, err := io.ReadFull(conn, reply); err != nil {
		t.Fatalf("read echoed forwarder payload: %v", err)
	}
	if string(reply) != "hub-ok" {
		t.Fatalf("unexpected forwarder echo %q", string(reply))
	}
}
