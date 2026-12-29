package main

import (
	"container/list"
	"context"
	"crypto/tls"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

// Limits for the listener that faces the internet (or the tailnet). Everything
// here can be reached without a token, so each request is bounded in size and
// in how long it may take to arrive.
const (
	// maxTokenBody and maxAuthorizeBody are far above any real OAuth request.
	maxTokenBody     = 64 << 10
	maxAuthorizeBody = 64 << 10
	// maxMCPBody bounds one JSON-RPC request or batch. The largest real
	// payload is the text of phone_type.
	maxMCPBody = 1 << 20
	// publicBodyTimeout is how long a request body may take to arrive.
	publicBodyTimeout = 30 * time.Second
	// publicHeaderTimeout is how long the request line and headers may take.
	publicHeaderTimeout = 10 * time.Second
	// publicIdleTimeout closes keep-alive connections nobody is using. It is
	// longer than the idle timeout of the usual HTTP clients, so it is the
	// client that closes first and no request is lost to the race.
	publicIdleTimeout = 2 * time.Minute
	// maxPublicHeader bounds the request line and headers together.
	maxPublicHeader = 32 << 10
	// maxPublicConns bounds open connections, so that connections alone
	// cannot use up the memory of the phone. When all are taken, the one idle
	// for longest makes room (see limitedListener). If none is idle, a new
	// connection is closed after connPatience, before the TLS handshake: the
	// client sees nothing but an EOF.
	maxPublicConns = 256
	// connPatience is how long a new connection waits for a place, the same
	// as tsnet waits for Accept.
	connPatience = time.Second
	// connSettle is how long a connection must have been idle before it may
	// make room. HTTP/2 reports idle before the end of the last answer is
	// written out, and on a new connection before its first request is in.
	connSettle = connPatience / 2
	// answerPatience is how long a client may take nothing of an answer before
	// the answer may be given up to make room (see answers). It is no time
	// limit: while there is room, a client may be as slow as it likes. It is
	// longer than a frame of Take Control may take (5 seconds).
	answerPatience = 10 * time.Second
	// answerPiece is how much of an answer a client has to take to count as
	// reading.
	answerPiece = 16 << 10
	// maxEventStreams bounds the event streams (GET /mcp) among them. A
	// stream has no time limit, and an HTTP/1.1 client spends a connection
	// on each, so streams that nobody closes would end up taking every place
	// from the commands.
	maxEventStreams = 64
	// maxConnEventStreams bounds them on one HTTP/2 connection, which carries
	// eight requests at a time (see newPublicServer): with a stream on each,
	// a client that keeps to one connection could send no command any more.
	maxConnEventStreams = 4
)

// newPublicServer is the HTTP server for the public listener. It has no
// overall read or write timeout on purpose: GET /mcp is an event stream that
// stays open, and a tool call can take as long as the phone needs. The time
// limits are on the parts a client controls: the headers (here) and the body
// (readBody).
func newPublicServer(h http.Handler) *http.Server {
	// Multiplexing should not multiply the phone's previous upper bound on
	// concurrent handlers. Do not queue requests behind long-lived streams.
	active := &answers{places: make(chan struct{}, maxPublicConns), open: make(map[*answer]struct{})}
	return &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var conn *limitedConn
			if c, ok := r.Context().Value(tlsConnKey{}).(*limitedTLSConn); ok {
				// The request came in while its connection was being closed to
				// make room. Its answer could not be sent, so nothing may be done.
				if c.dropped.Load() {
					panic(http.ErrAbortHandler)
				}
				c.stats.serving.Add(1)
				defer c.stats.serving.Add(-1)
				probe := r.URL.Path == "/health" && r.Header.Get(probeHeader) == "1"
				c.stats.request(c.used.Swap(true), r.ProtoMajor, r.URL.Path == "/mcp", probe)
				conn = c.limitedConn
				conn.work(1)
				defer conn.work(-1)
			}
			a := active.enter(w, r, conn)
			if a == nil {
				http.Error(w, "server busy", http.StatusServiceUnavailable)
				return
			}
			defer active.leave(a)
			h.ServeHTTP(a, r)
		}),
		HTTP2:             &http.HTTP2Config{MaxConcurrentStreams: 8},
		ErrorLog:          log.New(publicErrorLog{}, "", 0),
		ReadHeaderTimeout: publicHeaderTimeout,
		IdleTimeout:       publicIdleTimeout,
		MaxHeaderBytes:    maxPublicHeader,
		ConnContext:       markTLSConn,
		// Idle means no request and, with HTTP/2, no open stream.
		ConnState: func(c net.Conn, state http.ConnState) {
			if c, ok := c.(interface{ setIdle(bool) }); ok {
				c.setIdle(state == http.StateIdle)
			}
		},
	}
}

// answers are the requests being served, at most as many as there are places.
// When all are taken, the answer of which its client has taken nothing for
// longest makes room for a new request, if that has lasted answerPatience.
// Work that has nothing to send yet, such as a long tool call, never does.
type answers struct {
	places chan struct{}
	mu     sync.Mutex
	open   map[*answer]struct{}
}

// answer is the ResponseWriter of one request. It knows since when its client
// has taken nothing of what is there for it.
type answer struct {
	http.ResponseWriter
	all   *answers
	conn  *limitedConn // nil without TLS
	proto int
	stuck time.Time // zero while nothing waits for the client; under all.mu
}

// enter gives a request its place, or nil if there is none.
func (s *answers) enter(w http.ResponseWriter, r *http.Request, conn *limitedConn) *answer {
	select {
	case s.places <- struct{}{}:
	default:
		if !s.giveUpLongestStuck(conn.patience()) {
			return nil
		}
		wait := time.NewTimer(connPatience)
		defer wait.Stop()
		select {
		case s.places <- struct{}{}:
		case <-wait.C:
			return nil
		}
	}
	a := &answer{ResponseWriter: w, all: s, conn: conn, proto: r.ProtoMajor}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.open[a] = struct{}{}
	return a
}

func (s *answers) leave(a *answer) {
	s.mu.Lock()
	delete(s.open, a) // from here on nobody else touches the ResponseWriter
	s.mu.Unlock()
	<-s.places
}

func (s *answers) giveUpLongestStuck(patience time.Duration) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	var a *answer
	for o := range s.open {
		if !o.stuck.IsZero() && time.Since(o.stuck) >= patience && (a == nil || o.stuck.Before(a.stuck)) {
			a = o
		}
	}
	if a == nil {
		return false
	}
	// The next request gives up the next one. If this one is still here after
	// another answerPatience, its connection is stuck as well by then.
	a.stuck = time.Now()
	if a.conn != nil && (a.proto == 1 || a.conn.sendStuck(patience)) {
		a.conn.dropped.Store(true)
		go a.conn.Close()
	} else { // ends this HTTP/2 stream, and none of the others beside it
		_ = http.NewResponseController(a.ResponseWriter).SetWriteDeadline(time.Now().Add(-time.Second))
	}
	return true
}

// send runs f, which waits for the client to take something.
func (a *answer) send(f func() error) error {
	mark := func(at time.Time, working int) {
		a.all.mu.Lock()
		a.stuck = at
		a.all.mu.Unlock()
		if a.conn != nil {
			a.conn.work(working)
		}
	}
	mark(time.Now(), -1)
	defer mark(time.Time{}, 1)
	return f()
}

func (a *answer) Write(p []byte) (n int, err error) {
	for {
		piece := p[n:min(len(p), n+answerPiece)]
		err = a.send(func() error {
			m, err := a.ResponseWriter.Write(piece)
			n += m
			return err
		})
		if err != nil || n >= len(p) {
			return n, err
		}
	}
}

func (a *answer) Flush() { _ = a.FlushError() }

func (a *answer) FlushError() error {
	return a.send(http.NewResponseController(a.ResponseWriter).Flush)
}

// Unwrap lets http.ResponseController reach the deadlines.
func (a *answer) Unwrap() http.ResponseWriter { return a.ResponseWriter }

// limitBody is http.MaxBytesReader, which tells only the server's own
// ResponseWriter that a body was too large and the connection must close.
func limitBody(w http.ResponseWriter, r *http.Request, limit int64) io.ReadCloser {
	if a, ok := w.(*answer); ok {
		w = a.ResponseWriter
	}
	return http.MaxBytesReader(w, r.Body, limit)
}

type tlsConnKey struct{}

// Keep the connection identity across requests (including concurrent HTTP/2
// streams). Only a TLS listener can supply the marker used by owner cookies.
func markTLSConn(ctx context.Context, c net.Conn) context.Context {
	switch c.(type) {
	case *tls.Conn, *limitedTLSConn:
		return context.WithValue(ctx, tlsConnKey{}, c)
	}
	return ctx
}

// connIsTLS reports whether the request arrived on a TLS connection that
// markTLSConn saw.
func connIsTLS(ctx context.Context) bool {
	return ctx.Value(tlsConnKey{}) != nil
}

// errBodyTooLarge and errBodyTimeout are the two ways readBody refuses.
var (
	errBodyTooLarge = errors.New("request body too large")
	errBodyTimeout  = errors.New("request body took too long")
)

// readBody reads a request body of at most limit bytes that has to arrive
// within timeout. Once the body is in, the deadline is taken off again: the
// server keeps reading the connection to notice a client that went away, and
// a deadline left in place would end a slow tool call as if the client had.
func readBody(w http.ResponseWriter, r *http.Request, limit int64, timeout time.Duration) ([]byte, error) {
	rc := http.NewResponseController(w)
	timed := timeout > 0 && rc.SetReadDeadline(time.Now().Add(timeout)) == nil
	raw, err := io.ReadAll(limitBody(w, r, limit))
	if err == nil {
		if timed {
			_ = rc.SetReadDeadline(time.Time{})
		}
		return raw, nil
	}
	// Close HTTP/1.x after an incomplete body. HTTP/2 has per-stream deadlines
	// and a refusal must leave unrelated streams on the connection alone.
	if r.ProtoMajor == 1 {
		w.Header().Set("Connection", "close")
	}
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		return nil, errBodyTooLarge
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return nil, errBodyTimeout
	}
	return nil, err
}

// bodyErrorStatus maps a readBody error to the HTTP status that reports it.
func bodyErrorStatus(err error) int {
	switch {
	case errors.Is(err, errBodyTooLarge):
		return http.StatusRequestEntityTooLarge
	case errors.Is(err, errBodyTimeout):
		return http.StatusRequestTimeout
	}
	return http.StatusBadRequest
}

// limitListener lets at most n accepted connections be open at once. When one
// more comes in, the connection that has been idle for longest is closed for
// it. If none is idle, it is one whose client has taken nothing of its answers
// for answerPatience. Otherwise the new one waits for a moment and is closed.
func limitListener(ln net.Listener, n int) *limitedListener {
	return &limitedListener{Listener: ln, slots: make(chan struct{}, n), done: make(chan struct{}), idled: make(chan struct{}, 1), answerPatience: answerPatience}
}

type limitedListener struct {
	net.Listener
	slots     chan struct{}
	done      chan struct{}
	closeOnce sync.Once
	stats     transportStats

	answerPatience time.Duration // the constant, but for tests

	idleMu sync.Mutex
	idle   list.List     // of *limitedConn, idle or stuck, the longest first
	idled  chan struct{} // signaled when a connection becomes idle or stuck
}

func (l *limitedListener) Accept() (net.Conn, error) {
	for {
		c, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		if !l.takeSlot() {
			_ = c.Close()
			continue // a closed listener ends in the error above
		}
		lc := &limitedConn{Conn: c, l: l}
		if tc, ok := c.(*tls.Conn); ok {
			at := time.Now()
			l.stats.accept(at)
			return &limitedTLSConn{limitedConn: lc, conn: tc, stats: &l.stats, accepted: at}, nil
		}
		return lc, nil
	}
}

// takeSlot takes a place for a new connection, if need be from an idle one.
func (l *limitedListener) takeSlot() bool {
	patience := time.NewTimer(connPatience)
	defer patience.Stop()
	for {
		select {
		case l.slots <- struct{}{}:
			return true
		default:
		}
		dropped, wait := l.dropLongestIdle()
		if dropped {
			continue
		}
		var settled <-chan time.Time
		if wait > 0 {
			settled = time.After(wait)
		}
		select {
		case l.slots <- struct{}{}:
			return true
		case <-l.idled:
		case <-settled:
		case <-patience.C:
			return false
		case <-l.done:
			return false
		}
	}
}

// dropLongestIdle closes the connection idle for longest, or else the one
// stuck for longest. If none has been so for long enough yet, wait is the time
// until one has.
func (l *limitedListener) dropLongestIdle() (dropped bool, wait time.Duration) {
	l.idleMu.Lock()
	var el *list.Element
	for e := l.idle.Front(); e != nil; e = e.Next() {
		c, settle := e.Value.(*limitedConn), connSettle
		if c.stuck {
			settle = l.answerPatience
		}
		if left := settle - time.Since(c.idleSince); left > 0 {
			if wait == 0 || left < wait {
				wait = left
			}
		} else if !c.stuck {
			el = e
			break
		} else if el == nil {
			el = e
		}
	}
	if el == nil {
		l.idleMu.Unlock()
		return false, wait
	}
	c := l.idle.Remove(el).(*limitedConn)
	c.el = nil
	c.dropped.Store(true)
	l.idleMu.Unlock()
	// A TLS connection may take seconds to close when its peer is gone, and
	// the new one must not wait for that.
	c.once.Do(c.release)
	go c.Close()
	return true, 0
}

func (l *limitedListener) Close() error {
	l.closeOnce.Do(func() { close(l.done) })
	return l.Listener.Close()
}

type limitedConn struct {
	net.Conn
	l       *limitedListener
	once    sync.Once
	dropped atomic.Bool   // closed to make room
	el      *list.Element // its place in l.idle; under l.idleMu
	closed  bool          // under l.idleMu

	idleSince time.Time // under l.idleMu
	stuck     bool      // in l.idle although not idle (see work); under l.idleMu
	working   int       // under l.idleMu

	sending atomic.Pointer[time.Time] // since when a Write has been under way
}

func (c *limitedConn) Write(p []byte) (int, error) {
	now := time.Now()
	c.sending.Store(&now)
	defer c.sending.Store(nil)
	return c.Conn.Write(p)
}

// sendStuck reports whether the client has let nothing at all through for
// patience: with HTTP/2, one answer can also be stuck beside others that move.
func (c *limitedConn) sendStuck(patience time.Duration) bool {
	since := c.sending.Load()
	return since != nil && time.Since(*since) >= patience
}

func (c *limitedConn) patience() time.Duration {
	if c == nil {
		return answerPatience
	}
	return c.l.answerPatience
}

func (c *limitedConn) release() { <-c.l.slots }

func (c *limitedConn) setIdle(idle bool) {
	c.l.idleMu.Lock()
	defer c.l.idleMu.Unlock()
	c.unlistLocked()
	if idle {
		c.listLocked(false)
	}
}

// work counts the requests on this connection that the phone is busy with.
// One that waits for its client to take the answer is not among them, nor is
// one whose handler is done. With none left, and until net/http calls the
// connection idle, all that is missing is that the client reads.
func (c *limitedConn) work(n int) {
	c.l.idleMu.Lock()
	defer c.l.idleMu.Unlock()
	c.working += n
	if c.working > 0 && c.stuck {
		c.unlistLocked()
	} else if c.working == 0 && c.el == nil {
		c.listLocked(true)
	}
}

func (c *limitedConn) unlistLocked() {
	if c.el != nil {
		c.l.idle.Remove(c.el)
		c.el = nil
	}
	c.stuck = false
}

func (c *limitedConn) listLocked(stuck bool) {
	if c.closed || c.dropped.Load() {
		return
	}
	c.stuck, c.idleSince = stuck, time.Now()
	c.el = c.l.idle.PushBack(c)
	select {
	case c.l.idled <- struct{}{}:
	default:
	}
}

func (c *limitedConn) Close() error {
	c.l.idleMu.Lock()
	c.closed = true
	c.l.idleMu.Unlock()
	c.setIdle(false)
	err := c.Conn.Close()
	c.once.Do(c.release)
	return err
}
