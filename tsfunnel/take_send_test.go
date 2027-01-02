package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
)

// slowBrowser takes what the server writes to one tab of the owner. With hold set, it takes nothing more from there on.
type slowBrowser struct {
	header http.Header
	// before runs when an answer is ready and every check of it is done: that is when its deadline or its status is set.
	before func()

	mu      sync.Mutex
	got     bytes.Buffer
	hold    bool
	holding chan struct{} // closed once a write waits
	cut     chan struct{} // closed when the server gives the write up
}

func newSlowBrowser() *slowBrowser {
	return &slowBrowser{header: http.Header{}, holding: make(chan struct{}), cut: make(chan struct{})}
}

func (b *slowBrowser) Header() http.Header { return b.header }
func (b *slowBrowser) FlushError() error   { return nil }
func (b *slowBrowser) WriteHeader(int) {
	if b.before != nil {
		b.before()
	}
}

func (b *slowBrowser) Write(p []byte) (int, error) {
	b.mu.Lock()
	hold := b.hold
	if !hold {
		defer b.mu.Unlock()
		return b.got.Write(p)
	}
	b.mu.Unlock()
	close(b.holding)
	select {
	case <-b.cut:
		return 0, errors.New("cut off")
	case <-time.After(3 * time.Second): // the connection moves again
		b.mu.Lock()
		defer b.mu.Unlock()
		b.hold = false
		return b.got.Write(p)
	}
}

func (b *slowBrowser) SetWriteDeadline(at time.Time) error {
	if at.IsZero() {
		return nil
	}
	if !at.After(time.Now()) {
		close(b.cut)
	} else if b.before != nil {
		b.before()
	}
	return nil
}

// pixels is how much of the owner's screen the browser has, as it is or in base64.
func (b *slowBrowser) pixels() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	got := b.got.String()
	return strings.Count(got, ownerPixels) + strings.Count(got, base64.StdEncoding.EncodeToString([]byte(ownerPixels)))
}

const ownerPixels = "owner screen"

// viewers are the ways on which a browser of the owner gets the screen, all over HTTPS. Each serves b until it ends.
var viewers = map[string]func(t *testing.T, a *App, b *slowBrowser, post func(op, body string) *http.Request){
	"watch": func(_ *testing.T, a *App, b *slowBrowser, post func(op, body string) *http.Request) {
		a.ServeHTTP(b, post("watch", watchVideo))
	},
	"stream": func(t *testing.T, a *App, b *slowBrowser, post func(op, body string) *http.Request) {
		a.ServeHTTP(b, post("stream", `{"binary":true,"session":"`+a.take.viewer+`"}`))
	},
	"one picture": func(t *testing.T, a *App, b *slowBrowser, post func(op, body string) *http.Request) {
		a.ServeHTTP(b, post("frame", `{"session":"`+a.take.viewer+`"}`))
	},
}

// ends are what the owner does to have no browser see the phone any more. Each returns when the owner is told that it is done.
var ends = map[string]func(t *testing.T, a *App, post func(op, body string) *http.Request){
	"sign-out": func(t *testing.T, a *App, post func(op, body string) *http.Request) {
		w := httptest.NewRecorder()
		if a.ServeHTTP(w, post("signout", "{}")); w.Code != 200 {
			t.Errorf("sign-out: %d %s", w.Code, w.Body)
		}
	},
	"revoke all": func(t *testing.T, a *App, _ func(op, body string) *http.Request) {
		if _, _, err := a.revokeAll(); err != nil {
			t.Error(err)
		}
	},
}

// sendTest signs a browser in, and has it in control unless it only watches.
func sendTest(t *testing.T, viewer string) (*App, func(op, body string) *http.Request) {
	t.Helper()
	image := base64.StdEncoding.EncodeToString([]byte(strings.Repeat(ownerPixels, 1000)))
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action != "take_watch" && q.Action != "take_frame" {
			return nil
		}
		m := map[string]any{"ok": true, "base64": image, "screenshot_id": "current", "image_width": 360, "image_height": 720}
		if q.Action == "take_watch" {
			m["units"], m["key"], m["video_cursor"] = []int{12000}, true, 1
		}
		return m
	})
	w := httptest.NewRecorder()
	a.issueOwnerSession(w, httptest.NewRequest("POST", a.publicBase, nil), "test")
	cookie := ownerCookie(w.Result())
	post := func(op, body string) *http.Request {
		r := httptest.NewRequest("POST", a.publicBase+"/take/api/"+op, strings.NewReader(body))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.AddCookie(cookie)
		return r
	}
	if viewer != "watch" {
		w := httptest.NewRecorder()
		if a.ServeHTTP(w, post("claim", "{}")); w.Code != 200 {
			t.Fatal(w.Code, w.Body)
		}
	}
	return a, post
}

// Another tab of the browser signs out, or the owner taps Revoke All, when a picture has passed every check and is not
// written yet. It must not go out after that.
func TestNoPictureGoesOutAfterTheOwnerLeft(t *testing.T) {
	for viewer, serve := range viewers {
		for name, end := range ends {
			t.Run(viewer+", "+name, func(t *testing.T) {
				a, post := sendTest(t, viewer)
				b := newSlowBrowser()
				at := -1
				b.before = func() {
					if at < 0 {
						end(t, a, post)
						at = b.pixels()
					}
				}
				serve(t, a, b, post)
				if at < 0 {
					t.Fatal("no picture came as far as that")
				}
				if got := b.pixels(); got != at {
					t.Fatalf("%d pieces of the screen went out after the end", got-at)
				}
			})
		}
	}
}

// The browser takes nothing any more, so the picture is half out. The owner does not wait for it, and it does not go out later.
func TestAStuckPictureHoldsUpNoSignOut(t *testing.T) {
	for viewer, serve := range viewers {
		for name, end := range ends {
			t.Run(viewer+", "+name, func(t *testing.T) {
				t.Parallel()
				a, post := sendTest(t, viewer)
				b := newSlowBrowser()
				b.hold = true
				over := make(chan struct{})
				go func() { defer close(over); serve(t, a, b, post) }()
				select {
				case <-b.holding:
				case <-time.After(3 * time.Second):
					t.Fatal("no picture")
				}
				start := time.Now()
				end(t, a, post)
				if took := time.Since(start); took > 1500*time.Millisecond {
					t.Errorf("the owner waited %v", took)
				}
				at := b.pixels()
				<-over
				if got := b.pixels(); got != at {
					t.Fatalf("%d pieces of the screen went out after the end", got-at)
				}
			})
		}
	}
}

// stalledConn is a connection on which nothing arrives at the browser while it is held.
type stalledConn struct {
	net.Conn
	open atomic.Pointer[chan struct{}]
}

func (c *stalledConn) Read(p []byte) (int, error) {
	if open := c.open.Load(); open != nil {
		<-*open
	}
	return c.Conn.Read(p)
}

// publicViewer is a browser that watches over the public server, with HTTP/2, and pictures too large for any buffer.
func publicViewer(t *testing.T) (a *App, client *http.Client, conn *stalledConn, post func(op, body string) *http.Request) {
	t.Helper()
	image := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte("x"), 3<<20))
	a = takeTestApp(t, func(q bridgeRequest) any {
		if q.Action != "take_watch" {
			return nil
		}
		return map[string]any{"ok": true, "base64": image, "screenshot_id": "current", "image_width": 360, "image_height": 720,
			"units": []int{3 << 20}, "key": true, "video_cursor": 1}
	})
	_, addr, cfg, _ := roomServerWith(t, 8, func(srv *http.Server) { srv.Handler = newPublicServer(a).Handler })
	conn = &stalledConn{}
	client = &http.Client{Transport: &http.Transport{TLSClientConfig: cfg, ForceAttemptHTTP2: true,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			if conn.Conn != nil {
				return nil, errors.New("only one connection")
			}
			c, err := (&net.Dialer{}).DialContext(ctx, "tcp", addr)
			conn.Conn = c
			return conn, err
		}}}
	a.publicBase = "https://" + addr
	w := httptest.NewRecorder()
	a.issueOwnerSession(w, httptest.NewRequest("POST", a.publicBase, nil), "test")
	cookie := ownerCookie(w.Result())
	return a, client, conn, func(op, body string) *http.Request {
		r, _ := http.NewRequestWithContext(t.Context(), "POST", a.publicBase+"/take/api/"+op, strings.NewReader(body))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.AddCookie(cookie)
		return r
	}
}

// watchUntilStuck has the browser watch, take one picture and no more. hold also stops its whole connection.
func watchUntilStuck(t *testing.T, a *App, client *http.Client, conn *stalledConn, post func(op, body string) *http.Request, hold bool) (io.Reader, chan struct{}) {
	t.Helper()
	resp, err := client.Do(post("watch", watchVideo))
	if err != nil || resp.StatusCode != 200 || resp.ProtoMajor != 2 {
		t.Fatal(resp, err)
	}
	t.Cleanup(func() { resp.Body.Close() })
	if first, _ := readTakeBinary(t, resp.Body); !first.Key {
		t.Fatalf("%+v", first)
	}
	open := make(chan struct{})
	if hold {
		conn.open.Store(&open)
	}
	// The same picture is on its way for longer than any that moves.
	var last *takeSend
	since := time.Now()
	eventually(t, "the picture is never stuck", func() bool {
		now := a.take.sendsTo("")
		if len(now) != 1 || now[0] != last {
			last, since = nil, time.Now()
			if len(now) == 1 {
				last = now[0]
			}
		}
		return last != nil && time.Since(since) > 300*time.Millisecond
	})
	return resp.Body, open
}

// The connection of a browser far away is stuck. Revoke All ends the picture with it, and soon.
func TestRevokeAllClosesAStuckConnection(t *testing.T) {
	a, client, conn, post := publicViewer(t)
	_, open := watchUntilStuck(t, a, client, conn, post, true)
	defer close(open)
	start := time.Now()
	if _, _, err := a.revokeAll(); err != nil {
		t.Fatal(err)
	}
	if took := time.Since(start); took > 2*time.Second {
		t.Errorf("Revoke All took %v", took)
	}
	if n := len(a.take.sendsTo("")); n != 0 {
		t.Fatalf("%d pictures are still on their way", n)
	}
}

// A browser signs out while one of its tabs takes nothing more. Both are on one connection, which has to live for the answer.
func TestSignOutIsAnsweredBesideAStuckTab(t *testing.T) {
	for name, hold := range map[string]bool{"stream": false, "connection": true} {
		t.Run(name, func(t *testing.T) {
			a, client, conn, post := publicViewer(t)
			body, open := watchUntilStuck(t, a, client, conn, post, hold)
			if hold {
				time.AfterFunc(1500*time.Millisecond, func() { close(open) })
			}
			start := time.Now()
			resp, err := client.Do(post("signout", "{}"))
			if err != nil || resp.StatusCode != 200 {
				t.Fatal("no answer: ", resp, err)
			}
			resp.Body.Close()
			if took := time.Since(start); !hold && took > 1500*time.Millisecond {
				t.Errorf("signing out took %v", took)
			}
			if n := len(a.take.sendsTo("")); n != 0 {
				t.Errorf("%d pictures are still on their way", n)
			}
			if _, err := io.Copy(io.Discard, body); err == nil {
				t.Error("the stuck picture came whole")
			}
		})
	}
}

// The direct connection is closed by then too, with all that waits in it.
func TestRevokeAllClosesTheDirectConnection(t *testing.T) {
	a := takeTestApp(t, nil)
	view, post := takeBrowser(t, a)
	post("stream", view, 200)
	connectRTC(t, view, post)
	eventually(t, "no direct connection", func() bool {
		a.take.mu.Lock()
		defer a.take.mu.Unlock()
		return a.take.stream != nil && a.take.stream.path == 1
	})
	channel := a.take.stream.peer.channel
	defer runtime.GOMAXPROCS(runtime.GOMAXPROCS(1)) // or whoever closes it is done in time by chance
	if _, _, err := a.revokeAll(); err != nil {
		t.Fatal(err)
	}
	if state := channel.Transport().State(); state != webrtc.SCTPTransportStateClosed {
		t.Fatalf("the direct connection is %v", state)
	}
}
