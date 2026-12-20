package mesh

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// PortalProxyRule permits tunneling CONNECT requests for Host:Port over tsnet.
// When DialHost is non-empty, tsnet dials DialHost:Port while the client preserves
// the original TLS SNI and HTTP Host header (useful for split-horizon DNS domains
// fronted by a Tailnet TLS ingress).
type PortalProxyRule struct {
	Host     string `json:"host"`
	Port     int    `json:"port"`
	DialHost string `json:"dialHost,omitempty"`
}

// PortalProxyConfig configures the loopback HTTP CONNECT proxy used by mobile in-app
// portal WebViews to reach Tailnet services without requiring the system Tailscale VPN.
type PortalProxyConfig struct {
	Rules                  []PortalProxyRule `json:"rules"`
	AllowPublicPassthrough bool              `json:"allowPublicPassthrough,omitempty"`
	ForceRestart           bool              `json:"forceRestart,omitempty"`
}

// PortalProxyInfo reports loopback listener coordinates and per-process credentials.
type PortalProxyInfo struct {
	Available              bool   `json:"available"`
	Running                bool   `json:"running"`
	Host                   string `json:"host,omitempty"`
	Port                   int    `json:"port,omitempty"`
	Username               string `json:"username,omitempty"`
	Password               string `json:"password,omitempty"`
	RuleCount              int    `json:"ruleCount"`
	AllowPublicPassthrough bool   `json:"allowPublicPassthrough,omitempty"`
	Error                  string `json:"error,omitempty"`
}

type portalRuleKey struct {
	host string
	port int
}

type portalProxyState struct {
	mu                     sync.RWMutex
	ln                     net.Listener
	port                   int
	username               string
	password               string
	expectedAuthHeader     string
	rules                  map[portalRuleKey]PortalProxyRule
	allowPublicPassthrough bool
	dead                   atomic.Bool
	resolveIPs             func(ctx context.Context, host string) ([]netip.Addr, error)
	directDial             func(ctx context.Context, network, addr string) (net.Conn, error)
}

type bufferedConn struct {
	net.Conn
	r *bufio.Reader
}

func (b *bufferedConn) Read(p []byte) (int, error) {
	return b.r.Read(p)
}

func randomHex(nBytes int) (string, error) {
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

func randomBase64URL(nBytes int) (string, error) {
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(buf), nil
}

var (
	cgnatPrefix        = netip.MustParsePrefix("100.64.0.0/10")
	tailscaleULAPrefix = netip.MustParsePrefix("fd7a:115c:a1e0::/48")
	benchmarkPrefix    = netip.MustParsePrefix("198.18.0.0/15")
	testNet1Prefix     = netip.MustParsePrefix("192.0.2.0/24")
	testNet2Prefix     = netip.MustParsePrefix("198.51.100.0/24")
	testNet3Prefix     = netip.MustParsePrefix("203.0.113.0/24")
	docV6Prefix        = netip.MustParsePrefix("2001:db8::/32")
)

func isTailnetAddr(addr netip.Addr) bool {
	addr = addr.Unmap()
	return cgnatPrefix.Contains(addr) || tailscaleULAPrefix.Contains(addr)
}

func isStrictlyPublicAddr(addr netip.Addr) bool {
	addr = addr.Unmap()
	if !addr.IsValid() || !addr.IsGlobalUnicast() {
		return false
	}
	if addr.IsLoopback() || addr.IsPrivate() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() || addr.IsMulticast() || addr.IsUnspecified() {
		return false
	}
	if cgnatPrefix.Contains(addr) ||
		tailscaleULAPrefix.Contains(addr) ||
		benchmarkPrefix.Contains(addr) ||
		testNet1Prefix.Contains(addr) ||
		testNet2Prefix.Contains(addr) ||
		testNet3Prefix.Contains(addr) ||
		docV6Prefix.Contains(addr) {
		return false
	}
	return true
}

func normalizePortalHost(raw string) (string, bool) {
	h := strings.ToLower(strings.TrimSpace(raw))
	h = strings.TrimPrefix(h, "[")
	h = strings.TrimSuffix(h, "]")
	h = strings.TrimSuffix(h, ".")
	if h == "" || len(h) > 253 {
		return "", false
	}
	for i := 0; i < len(h); i++ {
		c := h[i]
		ok := (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == ':'
		if !ok {
			return "", false
		}
	}
	if h == "localhost" || strings.HasSuffix(h, ".localhost") {
		return "", false
	}
	if addr, err := netip.ParseAddr(h); err == nil {
		// Allow Tailnet IPs only; never permit loopback/LAN/metadata IP literals.
		if !isTailnetAddr(addr) {
			return "", false
		}
		return addr.Unmap().String(), true
	}
	// Reject raw IPv6-like colons if not a valid IP address.
	if strings.ContainsRune(h, ':') {
		return "", false
	}
	return h, true
}

func sanitizePortalRules(raw []PortalProxyRule) map[portalRuleKey]PortalProxyRule {
	out := make(map[portalRuleKey]PortalProxyRule, len(raw))
	for _, r := range raw {
		if len(out) >= 128 {
			break
		}
		host, ok := normalizePortalHost(r.Host)
		if !ok {
			continue
		}
		port := r.Port
		if port <= 0 {
			port = 443
		}
		if port < 1 || port > 65535 {
			continue
		}
		dialHost := ""
		if strings.TrimSpace(r.DialHost) != "" {
			dh, dhOK := normalizePortalHost(r.DialHost)
			if !dhOK {
				continue
			}
			dialHost = dh
		}
		clean := PortalProxyRule{
			Host:     host,
			Port:     port,
			DialHost: dialHost,
		}
		out[portalRuleKey{host: host, port: port}] = clean
	}
	return out
}

func isPortalProxyAlive(port int) bool {
	if port <= 0 {
		return false
	}
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 250*time.Millisecond)
	if err != nil {
		return false
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(250 * time.Millisecond))
	if _, err := io.WriteString(conn, "HEAD / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"); err != nil {
		return false
	}
	line, err := bufio.NewReaderSize(conn, 256).ReadString('\n')
	if err != nil {
		return false
	}
	return strings.HasPrefix(line, "HTTP/1.1 407 ")
}

func (m *Manager) dropPortalProxyIfSame(target *portalProxyState) {
	if target == nil {
		return
	}
	m.portalMu.Lock()
	if m.portalProxy == target {
		m.portalProxy = nil
	}
	m.portalMu.Unlock()
	target.dead.Store(true)
	_ = target.ln.Close()
	target.mu.Lock()
	target.rules = nil
	target.mu.Unlock()
}

func (m *Manager) pruneDeadPortalProxy() bool {
	m.portalMu.Lock()
	ps := m.portalProxy
	m.portalMu.Unlock()
	if ps == nil {
		return false
	}
	if !ps.dead.Load() && isPortalProxyAlive(ps.port) {
		return false
	}
	m.dropPortalProxyIfSame(ps)
	return true
}

func (m *Manager) ConfigurePortalProxy(cfg PortalProxyConfig) PortalProxyInfo {
	m.mu.Lock()
	b := m.backend
	isClientMode := m.cfg.HubUpstreamAddr == ""
	m.mu.Unlock()

	if !isClientMode {
		return PortalProxyInfo{
			Available: false,
			Running:   false,
			Error:     "portal proxy is only available in client mode",
		}
	}
	if b == nil {
		return PortalProxyInfo{
			Available: true,
			Running:   false,
			Error:     "tsnet backend is not running",
		}
	}

	rules := sanitizePortalRules(cfg.Rules)

	m.portalMu.Lock()
	existing := m.portalProxy
	m.portalMu.Unlock()

	if existing != nil && (cfg.ForceRestart || existing.dead.Load() || !isPortalProxyAlive(existing.port)) {
		m.dropPortalProxyIfSame(existing)
	}

	m.portalMu.Lock()
	defer m.portalMu.Unlock()

	if m.portalProxy != nil && m.portalProxy.dead.Load() {
		old := m.portalProxy
		m.portalProxy = nil
		_ = old.ln.Close()
	}

	if m.portalProxy == nil {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			return PortalProxyInfo{
				Available: true,
				Running:   false,
				Error:     fmt.Sprintf("failed to listen loopback portal proxy: %v", err),
			}
		}
		userSuffix, err := randomHex(6)
		if err != nil {
			_ = ln.Close()
			return PortalProxyInfo{Available: true, Running: false, Error: err.Error()}
		}
		password, err := randomBase64URL(24)
		if err != nil {
			_ = ln.Close()
			return PortalProxyInfo{Available: true, Running: false, Error: err.Error()}
		}
		username := "lework-" + userSuffix
		creds := base64.StdEncoding.EncodeToString([]byte(username + ":" + password))
		ps := &portalProxyState{
			ln:                     ln,
			port:                   ln.Addr().(*net.TCPAddr).Port,
			username:               username,
			password:               password,
			expectedAuthHeader:     "Basic " + creds,
			rules:                  rules,
			allowPublicPassthrough: cfg.AllowPublicPassthrough,
		}
		m.portalProxy = ps
		go m.servePortalProxy(ps)
	} else {
		m.portalProxy.mu.Lock()
		m.portalProxy.rules = rules
		m.portalProxy.allowPublicPassthrough = cfg.AllowPublicPassthrough
		m.portalProxy.mu.Unlock()
	}

	return m.portalProxyInfoLocked()
}

func (m *Manager) PortalProxyStatus() PortalProxyInfo {
	m.mu.Lock()
	isClientMode := m.cfg.HubUpstreamAddr == ""
	m.mu.Unlock()
	if !isClientMode {
		return PortalProxyInfo{Available: false, Running: false}
	}

	m.pruneDeadPortalProxy()

	m.portalMu.Lock()
	defer m.portalMu.Unlock()
	if m.portalProxy == nil {
		return PortalProxyInfo{Available: true, Running: false}
	}
	return m.portalProxyInfoLocked()
}

func (m *Manager) portalProxyInfoLocked() PortalProxyInfo {
	ps := m.portalProxy
	if ps == nil || ps.dead.Load() {
		return PortalProxyInfo{Available: true, Running: false}
	}
	ps.mu.RLock()
	ruleCount := len(ps.rules)
	passthrough := ps.allowPublicPassthrough
	ps.mu.RUnlock()
	return PortalProxyInfo{
		Available:              true,
		Running:                true,
		Host:                   "127.0.0.1",
		Port:                   ps.port,
		Username:               ps.username,
		Password:               ps.password,
		RuleCount:              ruleCount,
		AllowPublicPassthrough: passthrough,
	}
}

func (m *Manager) closePortalProxy() {
	m.portalMu.Lock()
	ps := m.portalProxy
	m.portalProxy = nil
	m.portalMu.Unlock()
	if ps != nil {
		ps.dead.Store(true)
		_ = ps.ln.Close()
		ps.mu.Lock()
		ps.rules = nil
		ps.mu.Unlock()
	}
}

func (m *Manager) servePortalProxy(ps *portalProxyState) {
	defer m.dropPortalProxyIfSame(ps)
	for {
		conn, err := ps.ln.Accept()
		if err != nil {
			return
		}
		go m.handlePortalProxyConn(ps, conn)
	}
}

func writeProxyStatus(w io.Writer, statusLine string, extraHeaders string) error {
	payload := fmt.Sprintf("HTTP/1.1 %s\r\n%sContent-Length: 0\r\n\r\n", statusLine, extraHeaders)
	_, err := io.WriteString(w, payload)
	return err
}

func (m *Manager) handlePortalProxyConn(ps *portalProxyState, conn net.Conn) {
	defer conn.Close()
	br := bufio.NewReaderSize(conn, 8192)

	// Allow up to 3 attempts on the same TCP connection so HTTP clients that send an
	// unauthenticated CONNECT first and retry with Proxy-Authorization after 407 succeed.
	const maxAuthAttempts = 3
	var req *http.Request
	for attempt := 0; attempt < maxAuthAttempts; attempt++ {
		_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
		parsed, err := http.ReadRequest(br)
		if err != nil {
			return
		}
		// Drain any unexpected request body before retrying or rejecting.
		if parsed.Body != nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(parsed.Body, 4096))
			_ = parsed.Body.Close()
		}

		gotAuth := strings.TrimSpace(parsed.Header.Get("Proxy-Authorization"))
		if subtle.ConstantTimeCompare([]byte(gotAuth), []byte(ps.expectedAuthHeader)) == 1 {
			req = parsed
			break
		}

		keepAlive := attempt+1 < maxAuthAttempts && !parsed.Close
		connHeader := "Connection: close\r\n"
		if keepAlive {
			connHeader = "Connection: keep-alive\r\n"
		}
		headers := "Proxy-Authenticate: Basic realm=\"Lework Portal Proxy\"\r\n" + connHeader
		if err := writeProxyStatus(conn, "407 Proxy Authentication Required", headers); err != nil {
			return
		}
		if !keepAlive {
			return
		}
	}
	if req == nil {
		return
	}
	_ = conn.SetReadDeadline(time.Time{})

	if req.Method != http.MethodConnect {
		_ = writeProxyStatus(conn, "405 Method Not Allowed", "Connection: close\r\n")
		return
	}

	targetHost, targetPort, ok := parseConnectAuthority(req.Host)
	if !ok {
		_ = writeProxyStatus(conn, "400 Bad Request", "Connection: close\r\n")
		return
	}

	ps.mu.RLock()
	rule, hasRule := ps.rules[portalRuleKey{host: targetHost, port: targetPort}]
	allowPublic := ps.allowPublicPassthrough
	resolveIPs := ps.resolveIPs
	directDial := ps.directDial
	ps.mu.RUnlock()

	var upstream net.Conn
	var dialErr error

	if hasRule {
		m.mu.Lock()
		b := m.backend
		m.mu.Unlock()
		if b == nil {
			_ = writeProxyStatus(conn, "503 Service Unavailable", "Connection: close\r\n")
			return
		}
		dialHost := rule.DialHost
		if dialHost == "" {
			dialHost = rule.Host
		}
		dialCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		upstream, dialErr = b.Dial(dialCtx, "tcp", net.JoinHostPort(dialHost, strconv.Itoa(rule.Port)))
		cancel()
	} else if allowPublic && (targetPort == 443 || targetPort == 80) {
		upstream, dialErr = dialVerifiedPublicHost(targetHost, targetPort, resolveIPs, directDial)
		if errors.Is(dialErr, errBlockedPublicTarget) {
			_ = writeProxyStatus(conn, "403 Forbidden", "Connection: close\r\n")
			return
		}
	} else {
		_ = writeProxyStatus(conn, "403 Forbidden", "Connection: close\r\n")
		return
	}

	if dialErr != nil || upstream == nil {
		_ = writeProxyStatus(conn, "502 Bad Gateway", "Connection: close\r\n")
		return
	}
	defer upstream.Close()

	if _, err := io.WriteString(conn, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
		return
	}

	clientStream := net.Conn(conn)
	if br.Buffered() > 0 {
		clientStream = &bufferedConn{Conn: conn, r: br}
	}
	pipeBidirectional(clientStream, upstream)
}

func parseConnectAuthority(raw string) (string, int, bool) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "", 0, false
	}
	host, portStr, err := net.SplitHostPort(trimmed)
	if err != nil {
		return "", 0, false
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return "", 0, false
	}
	cleanHost := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	if cleanHost == "" || len(cleanHost) > 253 {
		return "", 0, false
	}
	for i := 0; i < len(cleanHost); i++ {
		c := cleanHost[i]
		ok := (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == ':'
		if !ok {
			return "", 0, false
		}
	}
	return cleanHost, port, true
}

var errBlockedPublicTarget = errors.New("blocked non-public passthrough target")

func isForbiddenPublicHostname(host string) bool {
	if host == "localhost" ||
		strings.HasSuffix(host, ".localhost") ||
		strings.HasSuffix(host, ".local") ||
		strings.HasSuffix(host, ".internal") ||
		strings.HasSuffix(host, ".ts.net") ||
		strings.HasSuffix(host, ".home.arpa") {
		return true
	}
	return false
}

func dialVerifiedPublicHost(
	host string,
	port int,
	resolveIPs func(ctx context.Context, host string) ([]netip.Addr, error),
	directDial func(ctx context.Context, network, addr string) (net.Conn, error),
) (net.Conn, error) {
	if isForbiddenPublicHostname(host) {
		return nil, errBlockedPublicTarget
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		if !isStrictlyPublicAddr(addr) {
			return nil, errBlockedPublicTarget
		}
		return dialCheckedAddrs([]netip.Addr{addr.Unmap()}, port, directDial)
	}

	if resolveIPs == nil {
		resolveIPs = defaultResolveIPs
	}
	resCtx, resCancel := context.WithTimeout(context.Background(), 5*time.Second)
	addrs, err := resolveIPs(resCtx, host)
	resCancel()
	if err != nil || len(addrs) == 0 {
		return nil, fmt.Errorf("resolve %s: %w", host, err)
	}

	// SECURITY: If ANY resolved address is private/loopback/CGNAT/link-local, block the whole
	// target so split-horizon internal hosts can never sneak through public passthrough.
	verified := make([]netip.Addr, 0, len(addrs))
	for _, a := range addrs {
		unmapped := a.Unmap()
		if !isStrictlyPublicAddr(unmapped) {
			return nil, errBlockedPublicTarget
		}
		verified = append(verified, unmapped)
	}
	return dialCheckedAddrs(verified, port, directDial)
}

func defaultResolveIPs(ctx context.Context, host string) ([]netip.Addr, error) {
	ipAddrs, err := net.DefaultResolver.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	out := make([]netip.Addr, 0, len(ipAddrs))
	for _, item := range ipAddrs {
		if addr, ok := netip.AddrFromSlice(item.IP); ok {
			out = append(out, addr.Unmap())
		}
	}
	return out, nil
}

func dialCheckedAddrs(
	addrs []netip.Addr,
	port int,
	directDial func(ctx context.Context, network, addr string) (net.Conn, error),
) (net.Conn, error) {
	if directDial == nil {
		d := &net.Dialer{Timeout: 12 * time.Second}
		directDial = d.DialContext
	}
	var lastErr error
	for _, addr := range addrs {
		dialCtx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		conn, err := directDial(dialCtx, "tcp", net.JoinHostPort(addr.String(), strconv.Itoa(port)))
		cancel()
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	if lastErr == nil {
		lastErr = errors.New("no verified public address")
	}
	return nil, lastErr
}
