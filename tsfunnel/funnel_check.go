package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// A marker for accounting only. Any peer can set it on /health.
const probeHeader = "DroidPod-Self-Check"

func (a *App) controlFunnelCheck(w http.ResponseWriter, r *http.Request) {
	if !readControlBody(w, r, &struct{}{}) {
		return
	}
	if !a.funnelMode || a.transport.Load() == nil || !strings.HasSuffix(hostOnly(a.publicBase), ".ts.net") ||
		!a.checkingFunnel.CompareAndSwap(false, true) {
		writeControlJSON(w, http.StatusConflict, map[string]bool{"ok": false})
		return
	}
	defer a.checkingFunnel.Store(false)
	// The owner's check goes first: it ends one of the watchdog's.
	if stop := a.stopProbing.Load(); stop != nil {
		(*stop)()
	}
	a.probing.Lock()
	defer a.probing.Unlock()
	writeControlJSON(w, http.StatusOK, checkEveryAddress(r.Context(),
		func(ctx context.Context, network string) ([]netip.Addr, error) {
			return net.DefaultResolver.LookupNetIP(ctx, network, hostOnly(a.publicBase))
		}, a.checkAddress))
}

// checkAddress asks for this phone's own /health from outside, at one of the
// addresses its name resolves to. No proxy, cookies, credentials, connection
// reuse or redirects. The only destination comes from tsnet.Self, never from a
// request or a preference.
func (a *App) checkAddress(ctx context.Context, ip netip.Addr) funnelResult {
	dialer := &net.Dialer{Timeout: 12 * time.Second, Control: publicProbeAddress}
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return dialer.DialContext(ctx, network, netip.AddrPortFrom(ip, 443).String())
		},
		DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 8192, TLSHandshakeTimeout: 10 * time.Second}
	target := url.URL{Scheme: "https", Host: hostOnly(a.publicBase), Path: "/health"}
	return checkFunnel(ctx, tr, target.String())
}

// Check the resolved address at the socket. A private or MagicDNS answer
// cannot demonstrate the public path.
func publicProbeAddress(_, addr string, _ syscall.RawConn) error {
	ap, err := netip.ParseAddrPort(addr)
	ip := ap.Addr().Unmap()
	if err != nil || ap.Port() != 443 || !ip.IsGlobalUnicast() || ip.IsPrivate() || isTailnetIP(ip) || blockedWebhookIP(ip) {
		return errors.New("not a public address")
	}
	return nil
}

const (
	// The app gives up on the control call after 18 seconds. A lookup ends
	// early enough to leave every address at least 9 of the 15.
	funnelCheckTimeout  = 15 * time.Second
	funnelLookupTimeout = 6 * time.Second
)

// funnelReport is the owner's check of every address. Its result is "ok" when
// every relay that this network reaches led here, "partial" when only some did,
// and otherwise the last stage that any of them got to. Its milestones are
// those of the relay that got furthest, the fastest of them. It holds counts
// and times only, never an address.
type funnelReport struct {
	funnelResult
	IPv4 funnelFamily `json:"ipv4"`
	IPv6 funnelFamily `json:"ipv6"`
}

// funnelFamily counts the relays of one IP family: those that led to this
// phone, and the others by the stage that failed.
type funnelFamily struct {
	OK   int `json:"ok"`
	TCP  int `json:"tcp"`
	TLS  int `json:"tls"`
	HTTP int `json:"http"`
	// Unreachable is set when none of them took a connection while one of the
	// other family did. A network with one family alone looks like this, so it
	// is no sign of an outage.
	Unreachable bool `json:"unreachable"`
}

func (f *funnelFamily) connected() int { return f.OK + f.TLS + f.HTTP }

func (f *funnelFamily) failed() int {
	if f.Unreachable {
		return 0
	}
	return f.TCP + f.TLS + f.HTTP
}

// checkEveryAddress checks all addresses at once and waits for each. A single
// request would settle on whichever relay took the connection first, and an
// outage of some of them would come and go from check to check.
func checkEveryAddress(parent context.Context, lookup func(ctx context.Context, network string) ([]netip.Addr, error), check func(context.Context, netip.Addr) funnelResult) funnelReport {
	start := time.Now()
	ctx, cancel := context.WithTimeout(parent, funnelCheckTimeout)
	defer cancel()
	failed := func(stage string) funnelReport {
		return funnelReport{funnelResult: funnelResult{Result: stage, Elapsed: time.Since(start).Milliseconds(), Connected: -1, Secure: -1}}
	}
	found := lookupBothFamilies(ctx, lookup)
	if len(found) == 0 {
		return failed("dns")
	}
	ips := publicAddresses(found)
	if len(ips) == 0 {
		return failed("tcp")
	}
	lookedUp := time.Since(start).Milliseconds()
	results := make([]funnelResult, len(ips))
	var wg sync.WaitGroup
	for i, ip := range ips {
		wg.Go(func() { results[i] = check(ctx, ip) })
	}
	wg.Wait()
	report := summarizeFunnel(ips, results)
	if report.Connected >= 0 {
		report.Connected += lookedUp
	}
	if report.Secure >= 0 {
		report.Secure += lookedUp
	}
	report.Elapsed = time.Since(start).Milliseconds()
	return report
}

// lookupBothFamilies asks for each family on its own, so that a lookup that
// stalls for one does not lose the answer for the other.
func lookupBothFamilies(parent context.Context, lookup func(ctx context.Context, network string) ([]netip.Addr, error)) []netip.Addr {
	ctx, cancel := context.WithTimeout(parent, funnelLookupTimeout)
	defer cancel()
	var found [2][]netip.Addr
	var wg sync.WaitGroup
	for i, network := range []string{"ip4", "ip6"} {
		wg.Go(func() { found[i], _ = lookup(ctx, network) })
	}
	wg.Wait()
	return append(found[0], found[1]...)
}

// publicAddresses leaves out duplicates and addresses that say nothing about
// the public path. Beyond maxPublicAddresses the families take turns.
func publicAddresses(found []netip.Addr) []netip.Addr {
	seen := make(map[netip.Addr]bool)
	var v4, v6, out []netip.Addr
	for _, ip := range found {
		ip = ip.Unmap()
		if seen[ip] || publicProbeAddress("", netip.AddrPortFrom(ip, 443).String(), nil) != nil {
			continue
		}
		seen[ip] = true
		if ip.Is4() {
			v4 = append(v4, ip)
		} else {
			v6 = append(v6, ip)
		}
	}
	for i := range max(len(v4), len(v6)) {
		if i < len(v4) {
			out = append(out, v4[i])
		}
		if i < len(v6) {
			out = append(out, v6[i])
		}
	}
	return out[:min(len(out), maxPublicAddresses)]
}

func summarizeFunnel(ips []netip.Addr, results []funnelResult) funnelReport {
	var report funnelReport
	best := -1
	for i, r := range results {
		family := &report.IPv6
		if ips[i].Is4() {
			family = &report.IPv4
		}
		stage := 0
		switch r.Result {
		case "ok":
			family.OK++
			stage = 3
		case "http":
			family.HTTP++
			stage = 2
		case "tls":
			family.TLS++
			stage = 1
		default:
			family.TCP++
			r.Result = "tcp"
		}
		if stage > best || stage == best && r.Elapsed < report.Elapsed {
			best, report.funnelResult = stage, r
		}
	}
	v4, v6 := &report.IPv4, &report.IPv6
	v4.Unreachable = v4.TCP > 0 && v4.connected() == 0 && v6.connected() > 0
	v6.Unreachable = v6.TCP > 0 && v6.connected() == 0 && v4.connected() > 0
	if report.Result == "ok" && v4.failed()+v6.failed() > 0 {
		report.Result = "partial"
	}
	return report
}

// Milestones are offsets from the start of a fresh connection, in milliseconds.
// A missing milestone is -1, distinct from a sub-millisecond success.
type funnelResult struct {
	Result    string `json:"result"`
	Elapsed   int64  `json:"elapsed_ms"`
	Connected int64  `json:"connected_ms"`
	Secure    int64  `json:"secure_ms"`
	// foreign is set when somebody else answered in the phone's place: a
	// captive portal, or an app that inspects TLS.
	foreign bool
}

func foreignAnswer(err error) bool {
	var cert *tls.CertificateVerificationError
	var record tls.RecordHeaderError
	return errors.As(err, &cert) || errors.As(err, &record) || errors.Is(err, http.ErrSchemeMismatch)
}

func checkFunnel(parent context.Context, tr http.RoundTripper, target string) funnelResult {
	start := time.Now()
	var connected, secure atomic.Int64
	connected.Store(-1)
	secure.Store(-1)
	result := func(code string) funnelResult {
		return funnelResult{Result: code, Elapsed: time.Since(start).Milliseconds(), Connected: connected.Load(), Secure: secure.Load()}
	}
	ctx, cancel := context.WithTimeout(parent, funnelCheckTimeout)
	defer cancel()
	// The callbacks may run on transport goroutines even after cancellation.
	var stage atomic.Value
	stage.Store("dns")
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		ConnectStart:      func(_, _ string) { stage.Store("tcp") },
		TLSHandshakeStart: func() { connected.Store(time.Since(start).Milliseconds()); stage.Store("tls") },
		GotConn:           func(httptrace.GotConnInfo) { secure.Store(time.Since(start).Milliseconds()); stage.Store("http") },
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return result("unavailable")
	}
	req.Header.Set(probeHeader, "1")
	resp, err := tr.RoundTrip(req)
	if err != nil {
		failed := result(stage.Load().(string))
		failed.foreign = foreignAnswer(err)
		return failed
	}
	defer resp.Body.Close()
	var health struct {
		OK      bool   `json:"ok"`
		Service string `json:"service"`
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1025))
	if err != nil || len(body) > 1024 || resp.StatusCode != http.StatusOK || json.Unmarshal(body, &health) != nil || !health.OK || health.Service != "droidpod" {
		return result("http")
	}
	return result("ok")
}
