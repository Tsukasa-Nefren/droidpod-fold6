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
	"testing/synctest"
	"time"
)

// room is a server that serves the way the Funnel does, with every limit in
// place, and the network its clients come from.
type room struct {
	net *virtualNet
	cfg *tls.Config
}

const roomURL = "https://example.com"

// newRoom has to be called in a synctest bubble. An answer that is stuck for
// patience may be given up.
func newRoom(t *testing.T, h http.Handler, patience time.Duration) *room {
	t.Helper()
	cert, cfg := testCertificate()
	n := newVirtualNet(t)
	ln := limitListener(tls.NewListener(n,
		publicTLSConfig(func(*tls.ClientHelloInfo) (*tls.Certificate, error) { return &cert, nil })), maxPublicConns)
	ln.answerPatience = patience
	srv := newPublicServer(h)
	go srv.Serve(ln)
	t.Cleanup(func() { srv.Close() })
	return &room{n, cfg}
}

// testCertificate comes from a server on the real network, which must not
// start in a bubble.
var testCertificate = sync.OnceValues(func() (tls.Certificate, *tls.Config) {
	seed := httptest.NewTLSServer(http.NotFoundHandler())
	defer seed.Close()
	cfg := seed.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	cfg.ServerName = "example.com"
	return seed.TLS.Certificates[0], cfg
})

// client has no time limit of its own.
func (r *room) client(t *testing.T, h2 bool) *http.Client {
	tr := &http.Transport{TLSClientConfig: r.cfg.Clone(), DialContext: r.net.dial}
	if h2 {
		tr.Protocols = new(http.Protocols)
		tr.Protocols.SetHTTP2(true)
	}
	t.Cleanup(tr.CloseIdleConnections)
	return &http.Client{Transport: tr}
}

// unread is an HTTP/2 client that takes the headers of an answer and one byte
// of it. Up to eight of its requests share a connection.
func (r *room) unread(t *testing.T) *http.Client {
	c := r.client(t, true)
	c.Transport.(*http.Transport).HTTP2 = &http.HTTP2Config{MaxReceiveBufferPerStream: 1}
	return c
}

func leaveUnread(t *testing.T, c *http.Client, path string) {
	t.Helper()
	resp, err := c.Get(roomURL + path)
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
func (r *room) leaveUnread1(t *testing.T) {
	t.Helper()
	raw, err := r.net.dial(t.Context(), "", "")
	if err != nil {
		t.Fatal(err)
	}
	c := tls.Client(raw, r.cfg)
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
func (r *room) getOnce(path string) (string, error) {
	c := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: r.cfg.Clone(), DialContext: r.net.dial, DisableKeepAlives: true}}
	resp, err := c.Get(roomURL + path)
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
	testCertificate()
	for name, fill := range map[string]func(t *testing.T, r *room){
		"HTTP2": func(t *testing.T, r *room) {
			c := r.unread(t)
			for range maxPublicConns {
				leaveUnread(t, c, "/icon.png")
			}
		},
		// So small that the handler is done: only the connection is held.
		"HTTP2 small answers": func(t *testing.T, r *room) {
			for range maxPublicConns {
				leaveUnread(t, r.unread(t), "/health")
			}
		},
		// The answers have room in their streams, but the connection has none.
		"HTTP2 connections not read": func(t *testing.T, r *room) {
			for n := 0; ; n++ {
				if n >= maxPublicConns/8 {
					synctest.Wait() // all that were asked for have their places
					if _, err := r.getOnce("/health"); err != nil {
						return
					}
				}
				if n == maxPublicConns/2 {
					t.Fatal("the server never filled up")
				}
				c := r.client(t, true)
				tr := c.Transport.(*http.Transport)
				tr.MaxConnsPerHost = 1
				tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
					raw, err := r.net.dial(ctx, network, addr)
					if err != nil {
						return nil, err
					}
					return &deafConn{raw, 8 << 10, t.Context().Done()}, nil
				}
				for range 8 {
					go func() {
						req, _ := http.NewRequestWithContext(t.Context(), "GET", roomURL+"/icon.png", nil)
						if resp, err := c.Do(req); err == nil {
							_, _ = io.Copy(io.Discard, resp.Body)
							resp.Body.Close()
						}
					}()
				}
			}
		},
		"HTTP1": func(t *testing.T, r *room) {
			for range maxPublicConns {
				r.leaveUnread1(t)
			}
		},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				r := newRoom(t, newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret"), answerPatience)
				fill(t, r)
				synctest.Wait()
				if body, err := r.getOnce("/health"); err == nil {
					t.Fatalf("the server is not full: %s", body)
				}
				start := time.Now()
				for {
					body, err := r.getOnce("/health")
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

// press has four clients ask until stop.
func (c *crowd) press(t *testing.T, r *room, h2 bool, stop <-chan struct{}) {
	client := r.client(t, h2)
	var each sync.WaitGroup
	for range 4 {
		each.Go(func() {
			for {
				select {
				case <-stop:
					return
				default:
				}
				if !c.ask(t, client) {
					time.Sleep(10 * time.Millisecond)
				} else if c.served.Load() > 2*maxPublicConns {
					t.Error("others get places without end")
					return
				}
			}
		})
	}
	each.Wait()
}

// take asks n times, one after the other.
func (c *crowd) take(t *testing.T, r *room, n int) {
	client := r.client(t, true)
	for range n {
		c.ask(t, client)
	}
}

func (c *crowd) ask(t *testing.T, client *http.Client) (served bool) {
	resp, err := client.Get(roomURL + "/hold")
	if err == nil {
		t.Cleanup(func() { resp.Body.Close() })
	}
	if err == nil && resp.StatusCode == http.StatusOK {
		c.served.Add(1)
		return true
	}
	c.refused.Add(1)
	return false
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
	testCertificate()
	file := make([]byte, maxHTTPFileBytes)
	for i := range file {
		file[i] = byte(i >> 10)
	}
	fileSum := sha256HexBytes(file)
	for _, h2 := range []bool{true, false} {
		t.Run(map[bool]string{true: "requests on shared connections", false: "a connection each"}[h2], func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				app := newApp(t.TempDir(), "http://phone/rpc", "secret")
				virtualPhone(t, app, func(w http.ResponseWriter, r *http.Request) {
					if r.URL.Path == "/rpc/file-download" {
						frame, _ := encodeFileFrame([]byte(`{"filename":"a.bin","mime_type":"application/pdf"}`), file)
						_, _ = w.Write(frame)
						return
					}
					time.Sleep(8 * patience)
					_, _ = io.WriteString(w, `{"ok":true,"result":{"marker":"long-call-done"}}`)
				})
				token := seedToken(app, "client_agent", "Agent", scopeFull)
				room := newRoom(t, holdable(t, app), patience)
				client := func(h2 bool) *http.Client {
					c := room.client(t, h2)
					if h2 {
						c.Transport.(*http.Transport).HTTP2 = &http.HTTP2Config{MaxReceiveBufferPerStream: 256 << 10}
					}
					c.Timeout = time.Minute
					return c
				}
				get := func(c *http.Client, path string) *http.Response {
					t.Helper()
					req, _ := http.NewRequest("GET", roomURL+path, nil)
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
						leaveUnread(t, room.unread(t), "/icon.png")
					} else {
						room.leaveUnread1(t)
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
					resp, err := client(h2).Do(transportMCP(roomURL, token, `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}`))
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
				pressing.Go(func() { c.press(t, room, h2, stop) })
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
		})
	}
}

// The owner looks at the phone while outsiders take every place and leave
// their answers unread. The picture goes on, and so do the owner's inputs.
func TestTakeControlGoesOnWhileAnswersAreGivenUp(t *testing.T) {
	testCertificate()
	synctest.Test(t, func(t *testing.T) {
		const patience = 500 * time.Millisecond
		var frames atomic.Int32
		app := takeTestAppWith(t, newApp(t.TempDir(), "http://phone/rpc", "secret"))
		virtualPhone(t, app, phoneAnswers(takePhone(t, func(req bridgeRequest) any {
			if req.Action != "take_frame" {
				return nil
			}
			// A new picture each time, as large as one of the Fold6's inner screen.
			image := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{byte(frames.Add(1))}, 300<<10))
			return map[string]any{"base64": image, "screenshot_id": "current", "image_width": 360, "image_height": 720}
		})))
		app.publicBase = roomURL
		room := newRoom(t, holdable(t, app), patience)
		w := httptest.NewRecorder()
		app.issueOwnerSession(w, httptest.NewRequest("POST", app.publicBase, nil), "test")
		cookie := ownerCookie(w.Result())
		browser := room.client(t, true)
		browser.Timeout = time.Minute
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
		c := room.unread(t)
		for range outsiders {
			leaveUnread(t, c, "/icon.png")
		}
		for start := time.Now(); time.Since(start) < patience; {
			next()
		}
		// From here on each of the others takes the place of an answer that is
		// given up, and so does each input. There are enough for all of these.
		const inputs = 10
		var others crowd
		for seq := uint64(1); seq <= inputs; seq++ {
			var pressing sync.WaitGroup
			pressing.Go(func() { others.take(t, room, outsiders/inputs-1) })
			view.Action, view.ScreenshotID, view.Seq = "tap", "current", seq
			post("input", view)
			next()
			pressing.Wait()
		}
		if n := others.refused.Load(); n != 0 {
			t.Errorf("%d others were turned away though answers could be given up", n)
		}
		stop, done := make(chan struct{}), make(chan struct{})
		go func() { defer close(done); others.press(t, room, true, stop) }()
		for n := 0; others.refused.Load() < 8 && n < 100; n++ {
			next()
		}
		close(stop)
		<-done
		next()
		if served := others.served.Load(); served < outsiders {
			t.Fatalf("%d answers were given up, want %d", served, outsiders)
		}
	})
}
