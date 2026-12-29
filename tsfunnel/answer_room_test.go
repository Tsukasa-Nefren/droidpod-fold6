package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// smallBuffers gives each connection the small send buffer that one has on
// the phone. The one of the build machine would swallow whole answers.
type smallBuffers struct{ net.Listener }

func (l smallBuffers) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetWriteBuffer(64 << 10)
	}
	return c, err
}

// fullServer serves h the way the Funnel does, with every limit in place. An
// answer that is stuck for patience may be given up.
func fullServer(t *testing.T, h http.Handler, patience time.Duration) (string, *tls.Config) {
	t.Helper()
	seed := httptest.NewTLSServer(http.NotFoundHandler())
	cert := seed.TLS.Certificates[0]
	cfg := seed.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	seed.Close()
	cfg.ServerName = "example.com"
	raw, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln := limitListener(tls.NewListener(smallBuffers{raw},
		publicTLSConfig(func(*tls.ClientHelloInfo) (*tls.Certificate, error) { return &cert, nil })), maxPublicConns)
	ln.answerPatience = patience
	srv := newPublicServer(h)
	go srv.Serve(ln)
	t.Cleanup(func() { srv.Close() })
	return raw.Addr().String(), cfg
}

// unread is an HTTP/2 client that takes the headers of an answer and one byte
// of it. Up to eight of its requests share a connection.
func unread(t *testing.T, cfg *tls.Config) *http.Client {
	c := http2Client(cfg)
	c.Timeout = 0
	c.Transport.(*http.Transport).HTTP2 = &http.HTTP2Config{MaxReceiveBufferPerStream: 1}
	t.Cleanup(c.CloseIdleConnections)
	return c
}

func leaveUnread(t *testing.T, c *http.Client, url string) {
	t.Helper()
	resp, err := c.Get(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { resp.Body.Close() })
	if resp.ProtoMajor != 2 || resp.StatusCode != http.StatusOK {
		t.Fatalf("%s %d", resp.Proto, resp.StatusCode)
	}
}

// leaveUnread1 asks for the icon again and again on an HTTP/1.1 connection of
// its own, and reads nothing at all.
func leaveUnread1(t *testing.T, addr string, cfg *tls.Config) {
	t.Helper()
	raw, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	_ = raw.(*net.TCPConn).SetReadBuffer(4 << 10)
	c := tls.Client(raw, cfg)
	t.Cleanup(func() { raw.Close() })
	if _, err := io.WriteString(c, strings.Repeat("GET /icon.png HTTP/1.1\r\nHost: example.com\r\n\r\n", 8)); err != nil {
		t.Fatal(err)
	}
}

// deafConn reads the first few KB, enough to set up a connection, and then
// nothing for good.
type deafConn struct {
	net.Conn
	left int
	end  <-chan struct{}
}

func (c *deafConn) Read(p []byte) (int, error) {
	if c.left <= 0 {
		<-c.end
		return 0, io.EOF
	}
	n, err := c.Conn.Read(p[:min(len(p), c.left)])
	c.left -= n
	return n, err
}

// getOnce is a client that was not here before: one request on a connection
// of its own.
func getOnce(cfg *tls.Config, url string) (string, error) {
	c := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: cfg.Clone(), DisableKeepAlives: true}}
	resp, err := c.Get(url)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err == nil && resp.StatusCode != http.StatusOK {
		err = fmt.Errorf("status %d", resp.StatusCode)
	}
	return string(body), err
}

// Outsiders, without a token, ask for something on every place there is and
// take nothing of the answers. They must not keep everyone else out.
func TestClientsThatTakeNoAnswerLeaveRoom(t *testing.T) {
	for name, fill := range map[string]func(t *testing.T, addr string, cfg *tls.Config){
		"HTTP2": func(t *testing.T, addr string, cfg *tls.Config) {
			c := unread(t, cfg)
			for range maxPublicConns {
				leaveUnread(t, c, "https://"+addr+"/icon.png")
			}
		},
		// So small that the handler is done: only the connection is held.
		"HTTP2 small answers": func(t *testing.T, addr string, cfg *tls.Config) {
			for range maxPublicConns {
				leaveUnread(t, unread(t, cfg), "https://"+addr+"/health")
			}
		},
		// The answers have room in their streams, but the connection has none.
		"HTTP2 connections not read": func(t *testing.T, addr string, cfg *tls.Config) {
			for n := 0; ; n++ {
				if n >= maxPublicConns/8 {
					time.Sleep(20 * time.Millisecond)
					if _, err := getOnce(cfg, "https://"+addr+"/health"); err != nil {
						return
					}
				}
				if n == maxPublicConns/2 {
					t.Fatal("the server never filled up")
				}
				c := http2Client(cfg)
				c.Timeout = 0
				tr := c.Transport.(*http.Transport)
				tr.MaxConnsPerHost = 1
				tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
					raw, err := (&net.Dialer{}).DialContext(ctx, network, addr)
					if err != nil {
						return nil, err
					}
					_ = raw.(*net.TCPConn).SetReadBuffer(4 << 10)
					return &deafConn{raw, 8 << 10, t.Context().Done()}, nil
				}
				for range 8 {
					go func() {
						req, _ := http.NewRequestWithContext(t.Context(), "GET", "https://"+addr+"/icon.png", nil)
						if resp, err := c.Do(req); err == nil {
							_, _ = io.Copy(io.Discard, resp.Body)
							resp.Body.Close()
						}
					}()
				}
			}
		},
		"HTTP1": func(t *testing.T, addr string, cfg *tls.Config) {
			for range maxPublicConns {
				leaveUnread1(t, addr, cfg)
			}
		},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			app, _, _ := newTestApp(t)
			addr, cfg := fullServer(t, app, answerPatience)
			fill(t, addr, cfg)
			start := time.Now()
			for {
				body, err := getOnce(cfg, "https://"+addr+"/health")
				if err == nil && strings.Contains(body, "droidpod") {
					t.Logf("served after %s", time.Since(start).Round(time.Second/10))
					return
				}
				if time.Since(start) > 25*time.Second {
					t.Fatalf("nobody else is served %s after %d answers were left unread: %v", time.Since(start).Round(time.Second), maxPublicConns, err)
				}
				time.Sleep(200 * time.Millisecond)
			}
		})
	}
}

// crowd takes every place that is left with requests the phone is busy with
// (/hold), and goes on asking for more until stop. It counts the ones that got
// a place and the ones that were turned away.
type crowd struct{ served, refused atomic.Int32 }

// holdable adds /hold, which is answered when the test ends.
func holdable(t *testing.T, h http.Handler) http.Handler {
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/hold" {
			h.ServeHTTP(w, r)
			return
		}
		w.(http.Flusher).Flush()
		select {
		case <-release:
		case <-r.Context().Done():
		}
	})
}

func (c *crowd) press(t *testing.T, addr string, cfg *tls.Config, h2 bool, stop <-chan struct{}) {
	client := http2Client(cfg)
	if !h2 {
		client = &http.Client{Transport: &http.Transport{TLSClientConfig: cfg.Clone()}}
	}
	client.Timeout = 0
	var each sync.WaitGroup
	for range 4 {
		each.Go(func() {
			for {
				select {
				case <-stop:
					return
				default:
				}
				resp, err := client.Get("https://" + addr + "/hold")
				if err == nil {
					t.Cleanup(func() { resp.Body.Close() })
				}
				if err == nil && resp.StatusCode == http.StatusOK {
					c.served.Add(1)
				} else {
					c.refused.Add(1)
					time.Sleep(10 * time.Millisecond)
				}
			}
		})
	}
	each.Wait()
}

// readSlowly takes an answer in many small steps, each with a rest after it,
// and reports how much came in and what ended it.
func readSlowly(body io.Reader, rest time.Duration) (sum string, n int64, err error) {
	h := sha256.New()
	for {
		m, err := io.CopyN(h, body, 64<<10)
		n += m
		if err != nil {
			if err == io.EOF {
				err = nil
			}
			return hex.EncodeToString(h.Sum(nil)), n, err
		}
		time.Sleep(rest)
	}
}

// With every place taken, answers nobody takes are given up one by one. What
// an agent is still waiting for, or still reading, goes through to the end:
// a tool call without a sign of life, the largest file on a slow connection,
// the event stream. When only those are left, new requests are refused.
func TestOnlyAnswersNobodyTakesAreGivenUp(t *testing.T) {
	const patience, outsiders = 500 * time.Millisecond, 8
	file := make([]byte, maxHTTPFileBytes)
	for i := range file {
		file[i] = byte(i >> 10)
	}
	fileSum := sha256HexBytes(file)
	for _, h2 := range []bool{true, false} {
		t.Run(map[bool]string{true: "requests on shared connections", false: "a connection each"}[h2], func(t *testing.T) {
			bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/rpc/file-download" {
					frame, _ := encodeFileFrame([]byte(`{"filename":"a.bin","mime_type":"application/pdf"}`), file)
					_, _ = w.Write(frame)
					return
				}
				time.Sleep(8 * patience)
				_, _ = io.WriteString(w, `{"ok":true,"result":{"marker":"long-call-done"}}`)
			})
			t.Cleanup(bridge.Close)
			app := newApp(t.TempDir(), bridge.URL+"/rpc", "secret")
			token := seedToken(app, "client_agent", "Agent", scopeFull)
			addr, cfg := fullServer(t, holdable(t, app), patience)
			base := "https://" + addr

			client := func(h2 bool) *http.Client {
				c := http2Client(cfg)
				if !h2 {
					c = &http.Client{Transport: &http.Transport{TLSClientConfig: cfg.Clone(), DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
						conn, err := (&net.Dialer{}).DialContext(ctx, network, addr)
						if err == nil {
							_ = conn.(*net.TCPConn).SetReadBuffer(128 << 10)
						}
						return conn, err
					}}}
				} else {
					c.Transport.(*http.Transport).HTTP2 = &http.HTTP2Config{MaxReceiveBufferPerStream: 256 << 10}
				}
				c.Timeout = time.Minute
				t.Cleanup(c.CloseIdleConnections)
				return c
			}
			get := func(c *http.Client, path string) *http.Response {
				t.Helper()
				req, _ := http.NewRequest("GET", base+path, nil)
				req.Header.Set("Authorization", "Bearer "+token)
				resp, err := c.Do(req)
				if err != nil || resp.StatusCode != http.StatusOK {
					t.Fatalf("%s: %v %v", path, resp, err)
				}
				t.Cleanup(func() { resp.Body.Close() })
				return resp
			}
			events := get(client(h2), "/mcp")
			eventsEnd := make(chan error, 1)
			go func() { _, err := io.Copy(io.Discard, events.Body); eventsEnd <- err }()
			for range outsiders {
				if h2 {
					leaveUnread(t, unread(t, cfg), base+"/icon.png")
				} else {
					leaveUnread1(t, addr, cfg)
				}
			}

			var agent, pressing sync.WaitGroup
			for _, over2 := range []bool{true, false} {
				resp := get(client(over2), "/files/inbox_file01")
				agent.Go(func() {
					start := time.Now()
					sum, n, err := readSlowly(resp.Body, 30*time.Millisecond)
					if err != nil || sum != fileSum {
						t.Errorf("a slow download over %s ended after %d of %d bytes: %v", resp.Proto, n, len(file), err)
					} else if took := time.Since(start); took < 4*patience {
						t.Errorf("the slow download took only %s", took)
					}
				})
			}
			agent.Go(func() {
				resp, err := client(h2).Do(transportMCP(base, token, `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}`))
				if err != nil {
					t.Errorf("a long tool call: %v", err)
					return
				}
				defer resp.Body.Close()
				if body, err := io.ReadAll(resp.Body); err != nil || !strings.Contains(string(body), "long-call-done") {
					t.Errorf("a long tool call: %d %.200s %v", resp.StatusCode, body, err)
				}
			})
			time.Sleep(patience / 2) // the call is under way
			stop := make(chan struct{})
			var c crowd
			pressing.Go(func() { c.press(t, addr, cfg, h2, stop) })
			// Until all that nobody takes is gone, and then some.
			for end := time.Now().Add(20 * time.Second); c.refused.Load() < 8; time.Sleep(10 * time.Millisecond) {
				if time.Now().After(end) {
					t.Error("the server never filled up")
					break
				}
			}
			agent.Wait()
			close(stop)
			pressing.Wait()
			select {
			case err := <-eventsEnd:
				t.Errorf("the event stream was ended: %v", err)
			default:
			}
			// 4 places were the agent's; the outsiders' 8 went to others.
			if served := c.served.Load(); served < maxPublicConns-4 {
				t.Errorf("%d others got a place, want at least %d", served, maxPublicConns-4)
			}
			t.Logf("%d others served, %d refused", c.served.Load(), c.refused.Load())
		})
	}
}

// The owner looks at the phone while outsiders take every place and leave
// their answers unread. The picture goes on, and so do the owner's inputs.
func TestTakeControlGoesOnWhileAnswersAreGivenUp(t *testing.T) {
	const patience = 500 * time.Millisecond
	var frames atomic.Int32
	app := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != "take_frame" {
			return nil
		}
		// A new picture each time, as large as one of the Fold6's inner screen.
		image := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{byte(frames.Add(1))}, 300<<10))
		return map[string]any{"base64": image, "screenshot_id": "current", "image_width": 360, "image_height": 720}
	})
	addr, cfg := fullServer(t, holdable(t, app), patience)
	app.publicBase = "https://" + addr
	w := httptest.NewRecorder()
	app.issueOwnerSession(w, httptest.NewRequest("POST", app.publicBase, nil), "test")
	cookie := ownerCookie(w.Result())
	browser := http2Client(cfg)
	browser.Timeout = time.Minute
	defer browser.CloseIdleConnections()
	post := func(op string, msg takeMessage) *http.Response {
		t.Helper()
		body, _ := json.Marshal(msg)
		req, _ := http.NewRequest("POST", app.publicBase+"/take/api/"+op, bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Origin", app.publicBase)
		req.AddCookie(cookie)
		resp, err := browser.Do(req)
		if err != nil || resp.StatusCode != http.StatusOK {
			t.Fatalf("%s: %v %v", op, resp, err)
		}
		t.Cleanup(func() { resp.Body.Close() })
		return resp
	}
	var view takeMessage
	if err := json.NewDecoder(post("claim", view).Body).Decode(&view); err != nil {
		t.Fatal(err)
	}
	lines := bufio.NewReader(post("stream", view).Body)
	next := func() {
		t.Helper()
		var f takeFrame
		line, err := lines.ReadBytes('\n')
		if err != nil || json.Unmarshal(line, &f) != nil || len(f.Image) < 300<<10 {
			t.Fatalf("the picture stopped: %.100s %v", line, err)
		}
	}
	next()

	const outsiders = maxPublicConns - 2 // and one place for the inputs
	c := unread(t, cfg)
	for range outsiders {
		leaveUnread(t, c, app.publicBase+"/icon.png")
	}
	stop, done := make(chan struct{}), make(chan struct{})
	var others crowd
	go func() { defer close(done); others.press(t, addr, cfg, true, stop) }()
	for seq := uint64(1); others.refused.Load() < 8 || seq < 10; seq++ {
		next()
		if others.refused.Load() == 0 {
			view.Action, view.ScreenshotID, view.Seq = "tap", "current", seq
			post("input", view)
		} else if seq > 100 {
			break
		}
	}
	close(stop)
	<-done
	next()
	if served := others.served.Load(); served < outsiders {
		t.Fatalf("%d answers were given up, want %d", served, outsiders)
	}
}
