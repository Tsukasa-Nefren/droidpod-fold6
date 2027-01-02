package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"os"
	"sync"
	"testing"
	"time"
)

// virtualNet is a network for a test in a synctest bubble: a server listens on
// it, and clients dial it. What the limits count is then the bubble's time,
// which stands still while anyone has work to do. A busy computer changes
// nothing, and waiting costs nothing.
type virtualNet struct {
	conns chan net.Conn
	done  chan struct{}
	once  sync.Once
}

func newVirtualNet(t *testing.T) *virtualNet {
	n := &virtualNet{conns: make(chan net.Conn), done: make(chan struct{})}
	t.Cleanup(func() { n.Close() })
	return n
}

func (n *virtualNet) Accept() (net.Conn, error) {
	select {
	case c := <-n.conns:
		return c, nil
	case <-n.done:
		return nil, net.ErrClosed
	}
}

func (n *virtualNet) Close() error {
	n.once.Do(func() { close(n.done) })
	return nil
}

func (n *virtualNet) Addr() net.Addr { return virtualAddr{} }

// dial has the form of http.Transport.DialContext. The address does not matter.
func (n *virtualNet) dial(ctx context.Context, _, _ string) (net.Conn, error) {
	up, down := newVirtualPipe(), newVirtualPipe()
	select {
	case n.conns <- &virtualConn{in: up, out: down}:
		return &virtualConn{in: down, out: up}, nil
	case <-n.done:
		return nil, net.ErrClosed
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

type virtualAddr struct{}

func (virtualAddr) Network() string { return "tcp" }
func (virtualAddr) String() string  { return "192.0.2.1:443" }

// virtualConn is one end of a connection.
type virtualConn struct{ in, out *virtualPipe }

func (c *virtualConn) Read(p []byte) (int, error)  { return c.in.read(p) }
func (c *virtualConn) Write(p []byte) (int, error) { return c.out.write(p) }
func (c *virtualConn) LocalAddr() net.Addr         { return virtualAddr{} }
func (c *virtualConn) RemoteAddr() net.Addr        { return virtualAddr{} }

// Close lets the other end read what is under way, and ends this one at once.
func (c *virtualConn) Close() error {
	c.out.end(&c.out.noMore)
	c.in.end(&c.in.nobody)
	return nil
}

func (c *virtualConn) SetDeadline(at time.Time) error {
	c.in.reader.set(c.in, at)
	c.out.writer.set(c.out, at)
	return nil
}
func (c *virtualConn) SetReadDeadline(at time.Time) error  { c.in.reader.set(c.in, at); return nil }
func (c *virtualConn) SetWriteDeadline(at time.Time) error { c.out.writer.set(c.out, at); return nil }

// virtualPipe carries one direction. It holds as much as the small send buffer
// that a connection has on the phone.
type virtualPipe struct {
	mu             sync.Mutex
	moved          *sync.Cond
	data           []byte
	noMore         bool // the writer has closed: io.EOF after the data
	nobody         bool // the reader has closed: nobody takes anything
	reader, writer virtualDeadline
}

const virtualPipeSize = 64 << 10

func newVirtualPipe() *virtualPipe {
	p := &virtualPipe{}
	p.moved = sync.NewCond(&p.mu)
	return p
}

func (p *virtualPipe) end(what *bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	*what = true
	p.moved.Broadcast()
}

func (p *virtualPipe) read(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for {
		switch {
		case p.nobody:
			return 0, net.ErrClosed
		case p.reader.passed:
			return 0, os.ErrDeadlineExceeded
		case len(p.data) > 0:
			n := copy(b, p.data)
			p.data = p.data[n:]
			p.moved.Broadcast()
			return n, nil
		case p.noMore:
			return 0, io.EOF
		}
		p.moved.Wait()
	}
}

func (p *virtualPipe) write(b []byte) (n int, err error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for {
		switch {
		case p.noMore:
			return n, net.ErrClosed
		case p.nobody:
			return n, io.ErrClosedPipe
		case p.writer.passed:
			return n, os.ErrDeadlineExceeded
		}
		m := min(len(b)-n, virtualPipeSize-len(p.data))
		p.data = append(p.data, b[n:n+m]...)
		n += m
		p.moved.Broadcast()
		if n == len(b) {
			return n, nil
		}
		p.moved.Wait()
	}
}

// virtualDeadline is guarded by the mu of its pipe.
type virtualDeadline struct {
	timer  *time.Timer
	passed bool
}

func (d *virtualDeadline) set(p *virtualPipe, at time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if d.timer != nil {
		d.timer.Stop()
		d.timer = nil
	}
	d.passed = !at.IsZero() && !at.After(time.Now())
	p.moved.Broadcast()
	if at.IsZero() || d.passed {
		return
	}
	var timer *time.Timer
	timer = time.AfterFunc(time.Until(at), func() {
		p.mu.Lock()
		defer p.mu.Unlock()
		if d.timer == timer { // not set anew meanwhile
			d.passed = true
			p.moved.Broadcast()
		}
	})
	d.timer = timer
}

// virtualPhone makes app talk to its phone over a virtual network as well.
func virtualPhone(t *testing.T, app *App, h http.HandlerFunc) {
	t.Helper()
	n := newVirtualNet(t)
	srv := &http.Server{Handler: newLocalLink("secret").handler(h)}
	go srv.Serve(n)
	phone := app.httpClient.Transport.(*http.Transport)
	phone.DialContext = n.dial
	t.Cleanup(func() {
		phone.CloseIdleConnections()
		srv.Close()
	})
}
