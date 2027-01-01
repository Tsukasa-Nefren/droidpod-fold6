package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestFunnelCheckDoesNotTimeDoHAsFunnelTLS(t *testing.T) {
	for _, tc := range []struct {
		want string
		code dnsmessage.RCode
	}{{"dns", dnsmessage.RCodeNameError}, {"tcp", dnsmessage.RCodeSuccess}} {
		t.Run(tc.want, func(t *testing.T) {
			var hits atomic.Int32
			doh := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				q, _ := io.ReadAll(r.Body)
				answer, err := buildTestDNSAnswer(q, tc.code, false, []byte{127, 0, 0, 1}, nil)
				if err != nil {
					t.Error(err)
					return
				}
				hits.Add(1)
				w.Write(answer)
			}))
			defer doh.Close()
			resolver := newAndroidDNSResolver()
			resolver.publicDNS = nil
			resolver.dohEndpoints = []string{doh.URL}
			resolver.dohClient = doh.Client()
			d := &net.Dialer{Resolver: &net.Resolver{PreferGo: true, Dial: resolver.Dial}, Control: publicProbeAddress}
			got := checkFunnel(t.Context(), &http.Transport{DialContext: d.DialContext}, "https://node.example.test./health")
			if hits.Load() == 0 || got.Result != tc.want || got.Connected != -1 || got.Secure != -1 {
				t.Fatalf("DoH requests %d, check %+v", hits.Load(), got)
			}
		})
	}
}

func TestTransportSampleIsLocalAndSurvivesReporting(t *testing.T) {
	app, _, _ := newTestApp(t)
	client, base, stats := testTransport(t, app, true)
	app.transport.Store(stats)
	if result := checkFunnel(t.Context(), client.Transport, base+"/health"); result.Result != "ok" {
		t.Fatalf("probe: %+v", result)
	}
	first := stats.snapshot()
	if first.AcceptedAt == 0 || first.OK != 1 || first.OKAt == 0 || first.HTTPAt != 0 || first.MCPAt != 0 {
		t.Fatalf("probe counted as external: %+v", first)
	}
	resp, err := client.Get(base + "/mcp")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	stats.handshake(handshakeTiming{}, time.Second, false, context.DeadlineExceeded)
	stats.take()
	before := stats.snapshot()
	if before.HTTPAt == 0 || before.MCPAt != before.HTTPAt || before.FailedAt == 0 || before.Failed != 1 || before.Timeouts != 1 || before.OK == 0 {
		t.Fatalf("missing cumulative observations: %+v", before)
	}
	time.Sleep(2 * time.Millisecond)
	if result := checkFunnel(t.Context(), client.Transport, base+"/health"); result.Result != "ok" || *stats.snapshot() != *before {
		t.Fatalf("self-check moved last request: %+v %+v", result, stats.snapshot())
	}
	status, out := control(t, newControlServer(t, app), "secret", "GET", "/control/status", "")
	b, _ := json.Marshal(out["transport"])
	var got transportSnapshot
	if status != 200 || json.Unmarshal(b, &got) != nil || got != *before {
		t.Fatalf("control snapshot %d %s", status, b)
	}
	resp, err = client.Get(base + "/health")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if strings.Contains(string(body), "transport") || strings.Contains(string(body), "mcp_at") {
		t.Fatalf("public diagnostics: %s", body)
	}
}

func TestFunnelCheckRequiresPublicListener(t *testing.T) {
	for _, tc := range []struct {
		mode, listener bool
		base           string
	}{
		{true, false, "https://node.test.ts.net"},
		{false, true, "https://node.test.ts.net"},
		{true, true, "https://invalid.example"},
	} {
		app, _, _ := newTestApp(t)
		app.funnelMode = tc.mode
		app.publicBase = tc.base
		if tc.listener {
			app.transport.Store(&transportStats{})
		}
		status, _ := control(t, newControlServer(t, app), "secret", "POST", "/control/funnel-check", `{"url":"https://example.org"}`)
		if status != 409 {
			t.Fatalf("unexpected check status %d", status)
		}
	}
	for _, addr := range []string{"127.0.0.1:443", "[::1]:443", "0.0.0.0:443", "[::ffff:127.0.0.1]:443", "10.1.2.3:443", "100.90.1.2:443", "1.1.1.1:18788"} {
		if publicProbeAddress("tcp", addr, nil) == nil {
			t.Errorf("accepted %q", addr)
		}
	}
	if publicProbeAddress("tcp", "1.1.1.1:443", nil) != nil {
		t.Fatal("public address refused")
	}
}

func TestCheckFunnelOneBoundedAnonymousRequest(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Method != "GET" || r.Header.Get(probeHeader) != "1" || r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" {
			t.Error("unexpected probe")
		}
		switch r.URL.Path {
		case "/redirect":
			http.Redirect(w, r, "/health", http.StatusFound)
		case "/large":
			io.WriteString(w, strings.Repeat(" ", 1025))
		case "/wrong":
			io.WriteString(w, `{"ok":true,"service":"other"}`)
		case "/health":
			io.WriteString(w, `{"ok":true,"service":"droidpod"}`)
		}
	}))
	defer server.Close()
	for path, want := range map[string]string{"/redirect": "http", "/large": "http", "/wrong": "http", "/health": "ok"} {
		if got := checkFunnel(t.Context(), server.Client().Transport, server.URL+path); got.Result != want {
			t.Errorf("%s got %+v", path, got)
		}
	}
	if calls.Load() != 4 {
		t.Fatal("unexpected retry or redirect")
	}
	if got := checkFunnel(t.Context(), &http.Transport{}, server.URL+"/health"); got.Result != "tls" || got.Connected < 0 || got.Secure != -1 {
		t.Fatalf("untrusted TLS: %+v", got)
	}
}

// addressesOf stands in for DNS: it has n addresses of each family.
func addressesOf(v4, v6 int) func(context.Context, string) ([]netip.Addr, error) {
	return func(_ context.Context, network string) (found []netip.Addr, err error) {
		if network == "ip4" {
			for i := range v4 {
				found = append(found, netip.AddrFrom4([4]byte{203, 0, 113, byte(i + 1)}))
			}
		} else {
			for i := range v6 {
				found = append(found, netip.MustParseAddr(fmt.Sprintf("2001:db8::%x", i+1)))
			}
		}
		if len(found) == 0 {
			err = errors.New("no such host")
		}
		return found, err
	}
}

func TestOwnersCheckTellsAnOutageOfSomeRelays(t *testing.T) {
	all := func(n int) funnelFamily { return funnelFamily{OK: n} }
	gone := funnelFamily{TCP: 2, Unreachable: true}
	for name, tc := range map[string]struct {
		v4, v6 []string // what comes of each address
		want   string
		f4, f6 funnelFamily
	}{
		"all good":                  {[]string{"ok", "ok"}, []string{"ok", "ok"}, "ok", all(2), all(2)},
		"a network without IPv6":    {[]string{"ok", "ok"}, []string{"tcp", "tcp"}, "ok", all(2), gone},
		"a network without IPv4":    {[]string{"tcp", "tcp"}, []string{"ok", "ok"}, "ok", gone, all(2)},
		"a name without IPv6":       {[]string{"ok", "ok"}, nil, "ok", all(2), funnelFamily{}},
		"half of each family":       {[]string{"ok", "tls"}, []string{"tls", "ok"}, "partial", funnelFamily{OK: 1, TLS: 1}, funnelFamily{OK: 1, TLS: 1}},
		"half, without IPv6":        {[]string{"tls", "ok"}, []string{"tcp", "tcp"}, "partial", funnelFamily{OK: 1, TLS: 1}, gone},
		"IPv6 fails after TCP":      {[]string{"ok", "ok"}, []string{"tls", "tls"}, "partial", all(2), funnelFamily{TLS: 2}},
		"one takes no connection":   {[]string{"ok", "tcp"}, []string{"ok", "ok"}, "partial", funnelFamily{OK: 1, TCP: 1}, all(2)},
		"one answers, but not this": {[]string{"ok", "http"}, nil, "partial", funnelFamily{OK: 1, HTTP: 1}, funnelFamily{}},
		"nothing takes one":         {[]string{"tcp", "tcp"}, []string{"tcp", "tcp"}, "tcp", funnelFamily{TCP: 2}, funnelFamily{TCP: 2}},
		"no handshake, no IPv6":     {[]string{"tls", "tls"}, []string{"tcp", "tcp"}, "tls", funnelFamily{TLS: 2}, gone},
		"the last stage counts":     {[]string{"tls", "http"}, []string{"tcp", "tls"}, "http", funnelFamily{TLS: 1, HTTP: 1}, funnelFamily{TCP: 1, TLS: 1}},
		"no time left to connect":   {[]string{"dns"}, nil, "tcp", funnelFamily{TCP: 1}, funnelFamily{}},
	} {
		var asked atomic.Int32
		got := checkEveryAddress(t.Context(), addressesOf(len(tc.v4), len(tc.v6)), func(_ context.Context, ip netip.Addr) funnelResult {
			asked.Add(1)
			of := tc.v4
			if ip.Is6() {
				of = tc.v6
			}
			raw := ip.AsSlice()
			return funnelResult{Result: of[raw[len(raw)-1]-1], Connected: -1, Secure: -1}
		})
		if got.Result != tc.want || got.IPv4 != tc.f4 || got.IPv6 != tc.f6 || int(asked.Load()) != len(tc.v4)+len(tc.v6) {
			t.Errorf("%s: %+v after %d addresses", name, got, asked.Load())
		}
	}
}

// What the check is for: a relay that takes the connection and then says
// nothing, or hangs up, beside one that works.
func TestOwnersCheckWithRealConnections(t *testing.T) {
	good := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		io.WriteString(w, `{"ok":true,"service":"droidpod"}`)
	}))
	defer good.Close()
	relay := func(then func(net.Conn)) string {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { ln.Close() })
		go func() {
			for {
				c, err := ln.Accept()
				if err != nil {
					return
				}
				go then(c)
			}
		}()
		return ln.Addr().String()
	}
	left := make(chan struct{}, 1)
	silent := relay(func(c net.Conn) { io.Copy(io.Discard, c); c.Close(); left <- struct{}{} })
	hangsUp := relay(func(c net.Conn) { c.Close() })
	to := []string{silent, good.Listener.Addr().String(), hangsUp}
	lookup := addressesOf(3, 0)
	got := checkEveryAddress(t.Context(),
		func(ctx context.Context, network string) ([]netip.Addr, error) {
			time.Sleep(50 * time.Millisecond)
			return lookup(ctx, network)
		},
		func(ctx context.Context, ip netip.Addr) funnelResult {
			tr := good.Client().Transport.(*http.Transport).Clone()
			tr.TLSHandshakeTimeout = 1500 * time.Millisecond
			return checkFunnel(ctx, tr, "https://"+to[ip.As4()[3]-1]+"/health")
		})
	if got.Result != "partial" || got.IPv4 != (funnelFamily{OK: 1, TLS: 2}) {
		t.Fatalf("%+v", got)
	}
	// Side by side, and with the times of the relay that led here, the lookup included.
	if got.Connected < 50 || got.Secure < got.Connected || got.Secure >= 1500 || got.Elapsed < 1500 || got.Elapsed > 2900 {
		t.Errorf("times: %+v", got)
	}
	select {
	case <-left:
	case <-time.After(2 * time.Second):
		t.Error("the connection to the silent relay stays open")
	}
	b, _ := json.Marshal(got)
	if strings.Contains(string(b), "203.0.113") || strings.Contains(string(b), "127.0.0.1") {
		t.Errorf("an address in the answer: %s", b)
	}
}

func TestOwnersCheckLooksUpTheFamiliesApart(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	found := lookupBothFamilies(ctx, func(ctx context.Context, network string) ([]netip.Addr, error) {
		if network == "ip6" { // this lookup stalls
			<-ctx.Done()
			return nil, ctx.Err()
		}
		return addressesOf(2, 0)(ctx, network)
	})
	if len(found) != 2 {
		t.Fatalf("found %v", found)
	}
}

func TestOwnersCheckAsksPublicAddressesOnly(t *testing.T) {
	parse := func(raw ...string) (out []netip.Addr) {
		for _, s := range raw {
			out = append(out, netip.MustParseAddr(s))
		}
		return out
	}
	private := parse("127.0.0.1", "10.0.0.1", "100.90.1.2", "0.0.0.0", "::1", "fe80::1", "fd7a:115c:a1e0::1", "fc00::1")
	got := publicAddresses(append(private, parse("203.0.113.1", "203.0.113.1", "::ffff:203.0.113.1", "2001:db8::1")...))
	if !slices.Equal(got, parse("203.0.113.1", "2001:db8::1")) {
		t.Errorf("%v", got)
	}
	never := func(context.Context, netip.Addr) funnelResult { t.Error("asked"); return funnelResult{} }
	if got := checkEveryAddress(t.Context(), func(context.Context, string) ([]netip.Addr, error) { return private, nil }, never); got.Result != "tcp" {
		t.Errorf("private addresses only: %+v", got)
	}
	if got := checkEveryAddress(t.Context(), addressesOf(0, 0), never); got.Result != "dns" || got.Connected != -1 || got.Secure != -1 {
		t.Errorf("no address: %+v", got)
	}
	// The DNS server of a foreign network could name any number.
	for _, tc := range []struct{ v4, v6, want4 int }{{20, 20, 8}, {20, 3, 13}, {0, 40, 0}, {4, 4, 4}} {
		ips := publicAddresses(lookupBothFamilies(t.Context(), addressesOf(tc.v4, tc.v6)))
		n4 := 0
		for _, ip := range ips {
			if ip.Is4() {
				n4++
			}
		}
		if len(ips) != min(tc.v4+tc.v6, maxPublicAddresses) || n4 != tc.want4 {
			t.Errorf("%d and %d addresses: %d, of which %d IPv4", tc.v4, tc.v6, len(ips), n4)
		}
	}
}
