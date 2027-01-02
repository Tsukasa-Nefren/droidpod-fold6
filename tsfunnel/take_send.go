package main

import (
	"net/http"
	"sync"
	"time"
)

// takeSend is a browser of the owner that is getting the phone's screen right
// now: one record over HTTPS while it is written, or a direct connection for
// as long as it is open. Whoever ends the owner's access waits for these, so
// that nothing of the screen goes out once the owner is told that it is over.
type takeSend struct {
	owner string
	conn  *limitedTLSConn // nil when it is no connection of the public server
	done  chan struct{}

	mu  sync.Mutex
	cut func() // ends a write that waits for the browser. nil once it is done: the ResponseWriter is gone then.
}

const (
	// takeSendTimeout is how long a browser may take for one record of a
	// stream, and takeStillTimeout for a picture that it asked for alone.
	takeSendTimeout, takeStillTimeout = 5 * time.Second, 30 * time.Second
	// A sign-out gives a picture that moves takeSendGrace to go out whole.
	// Then it ends its stream, and if the connection is stuck as well, closes
	// that. It waits no longer than the three together.
	takeSendGrace, takeSendCut, takeSendClose = 150 * time.Millisecond, 350 * time.Millisecond, 500 * time.Millisecond
)

// sendingLocked notes that owner gets something. The caller holds mu inside
// asOwner, so it comes either before a sign-out, which then waits for it, or
// after it, and then the session is gone.
func (t *takeControl) sendingLocked(owner string, conn *limitedTLSConn, cut func()) *takeSend {
	s := &takeSend{owner: owner, conn: conn, cut: cut, done: make(chan struct{})}
	if t.sends == nil {
		t.sends = make(map[*takeSend]struct{})
	}
	t.sends[s] = struct{}{}
	return s
}

func (t *takeControl) sent(s *takeSend) {
	t.mu.Lock()
	delete(t.sends, s)
	t.mu.Unlock()
	s.mu.Lock()
	defer s.mu.Unlock()
	s.cut = nil
	close(s.done)
}

// sendTake writes one record to a browser of the owner. It is the only way for
// the screen to get there over HTTPS. allowed is asked at the last moment: if
// it says no, or the owner has signed out, nothing is written. write has to
// flush, since what is left in a buffer goes out after it.
func (a *App) sendTake(w http.ResponseWriter, r *http.Request, owner string, timeout time.Duration, allowed func(*takeControl) bool, write func() error) (sent bool, err error) {
	t := &a.take
	rc := http.NewResponseController(w)
	_ = rc.SetWriteDeadline(time.Now().Add(timeout))
	defer rc.SetWriteDeadline(time.Time{})
	var s *takeSend
	if a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if !a.isPaused() && allowed(t) {
			s = t.sendingLocked(owner, publicConn(r), func() { _ = rc.SetWriteDeadline(time.Now().Add(-time.Second)) })
		}
		return nil
	}) != nil || s == nil {
		return false, nil
	}
	defer t.sent(s)
	return true, write()
}

func publicConn(r *http.Request) *limitedTLSConn {
	c, _ := r.Context().Value(tlsConnKey{}).(*limitedTLSConn)
	return c
}

type takeSends []*takeSend

// sendsTo is what owner gets right now, or with "" what every browser gets.
// Take it once the access has ended: nothing is added for that owner then.
func (t *takeControl) sendsTo(owner string) (all takeSends) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for s := range t.sends {
		if owner == "" || s.owner == owner {
			all = append(all, s)
		}
	}
	return all
}

// finish returns when nothing of these goes out any more. asked is the
// connection that the owner's request came on. It is not closed, since the
// answer would be lost: on it that answer follows whatever is stuck there.
func (all takeSends) finish(asked *limitedTLSConn) {
	if all.over(takeSendGrace) {
		return
	}
	for _, s := range all {
		s.mu.Lock()
		if s.cut != nil {
			s.cut()
		}
		s.mu.Unlock()
	}
	if all.over(takeSendCut) {
		return
	}
	// With HTTP/2 the end of a stream waits behind what the connection is stuck with.
	for _, s := range all {
		select {
		case <-s.done:
		default:
			if s.conn != nil && s.conn != asked {
				s.conn.dropped.Store(true)
				go s.conn.Close()
			}
		}
	}
	all.over(takeSendClose)
}

func (all takeSends) over(wait time.Duration) bool {
	timeout := time.NewTimer(wait)
	defer timeout.Stop()
	for _, s := range all {
		select {
		case <-s.done:
		case <-timeout.C:
			return false
		}
	}
	return true
}
