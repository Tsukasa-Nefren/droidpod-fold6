package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// A normal phone lease expires after a short period of inactivity. This
// barrier survives disconnect, expiry, pause, revocation and process death.
// Only a manual return or a verified idle return opens it.
type takeControl struct {
	epoch                 atomic.Uint64 // Odd while blocked. A delayed request cannot cross a handoff.
	mu                    sync.Mutex
	running               int
	drained               chan struct{}
	pending               map[string]takeRequest
	request               string
	client                rpcCaller
	viewer, owner         string
	until                 time.Time
	idle                  *takeIdle
	orphan                bool // A claim that failed closed the barrier, and it is not open again yet.
	sequence              uint64
	order                 int64  // Of the last change of hands that Android was asked for. Guarded by op.
	lastFrame, lastDigest string // no pixels are retained
	// Commands can wait for the current local capture, never for another input or a network write.
	stream     *takeStream
	watch      *takeWatch             // The browser that sees the phone without control.
	sends      map[*takeSend]struct{} // What browsers of the owner are getting right now.
	command    sync.Mutex
	op         sync.Mutex
	cancel     context.CancelFunc
	acting     string // The owner whose request cancel ends.
	opens      bool   // That request opens the barrier: a return, or a claim that is undone if it fails.
	generation uint64
}

type takeDeniedKey struct{}

type takeRequest struct {
	client  rpcCaller
	session string // of the agent that asked: one login can serve several
	expiry  time.Time
}

const (
	takeRequestTTL = 10 * time.Minute
	takeHeartbeat  = 15 * time.Second
	takeIdleLimit  = 5 * time.Minute
	// The agents of one login must not use up the room of all the others.
	maxTakeRequests, maxTakeRequestsPerLogin = 64, 16
	// takeAnswerRoom is what a claim keeps of its time for the phone's answer.
	takeAnswerRoom = 500 * time.Millisecond
	// How long until a failed claim that could not be undone is undone again:
	// twice as long each time.
	takeUndoAgain, takeUndoAgainMax = 2 * time.Second, 30 * time.Second
)

func (t *takeControl) blocked() bool { return t.epoch.Load()&1 != 0 }

// enter accounts for the entire agent response, including batches, HTTP
// files and non-MCP readers. No phone frame is released before leave.
func (t *takeControl) enter(epoch uint64) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if epoch&1 != 0 || epoch != t.epoch.Load() {
		return false
	}
	if t.running == 0 {
		t.drained = make(chan struct{})
	}
	t.running++
	return true
}

// Cancelling a tracked RPC does not stop an HTTP write already in progress.
// Allow a short final error response, but never wait on a stalled client for
// the lifetime of a claim. Join the callback before returning the writer.
func interruptWriteOnCancel(ctx context.Context, w http.ResponseWriter) func() {
	done := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(done)
		_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(time.Second))
	})
	return func() {
		if !stop() {
			<-done
		}
	}
}

func (t *takeControl) leave() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.running--
	if t.running == 0 {
		close(t.drained)
	}
}

// Keep the return separate from the viewer heartbeat so closing a tab
// does not cancel it. A stopped timer may already be waiting on an input.
type takeIdle struct {
	timer      *time.Timer
	owner      string
	session    string // Android takes the return from this viewer only
	validUntil int64
	// A failed reconnect can leave Android with another viewer. Until it knows
	// this one again the return waits, and is due once the time was up.
	unknown, due bool
	undo         *time.Timer // the next try to tell Android, while unknown
}

func (t *takeControl) cancelIdleLocked() {
	if t.idle != nil {
		t.idle.timer.Stop()
		t.idle = nil
	}
}

func (a *App) armIdleLocked() {
	t := &a.take
	t.cancelIdleLocked()
	owner := t.owner
	idle := &takeIdle{owner: owner, session: t.viewer, validUntil: time.Now().Add(takeIdleLimit + 30*time.Second).UnixMilli()}
	msg := takeMessage{Session: idle.session, idle: idle}
	t.idle = idle
	idle.timer = time.AfterFunc(takeIdleLimit, func() {
		if _, code := a.takeOperation(context.Background(), "release", owner, msg); code == "" {
			emit("TAKE_IDLE_RETURNED")
		}
	})
}

func (t *takeControl) freezeLocked() {
	t.viewer, t.owner = "", ""
	t.lastFrame, t.lastDigest = "", ""
	if t.stream != nil {
		if t.stream.peer != nil {
			t.stream.peer.cancel()
		}
		close(t.stream.done)
		t.stream = nil
	}
	t.generation++
	if t.cancel != nil {
		t.cancel()
		t.cancel, t.acting = nil, ""
	}
}

// Interrupts discard the return address too. The owner can still recover
// from the authenticated direct page, without resurrecting any client.
func (t *takeControl) interrupt() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.cancelIdleLocked()
	t.orphan = false
	t.freezeLocked()
	t.endWatchLocked("server_paused")
	clear(t.pending)
	t.request, t.client = "", rpcCaller{}
}

func ownerBusy(id any, mutating bool) map[string]any {
	return errorResult(id, mutating, &phoneError{outcomeNotSent, "owner_control", "The owner has control. Wait for explicit return, then observe the phone again."})
}

// What phone_status says while the owner has control.
const ownerStatus = `{"owner_control":true,"message":"Wait for the owner to return control, then read the screen again."}`

// stoppedAtTheDoor reports whether answer is that of a call that was refused
// for the owner before anything of it went to the phone.
func stoppedAtTheDoor(answer map[string]any) bool {
	text := func(answer map[string]any) any {
		res, _ := answer["result"].(map[string]any)
		content, _ := res["content"].([]map[string]any)
		if len(content) == 0 {
			return nil
		}
		return content[0]["text"]
	}
	got := text(answer)
	return got == ownerStatus || got == text(ownerBusy(nil, true)) || got == text(ownerBusy(nil, false))
}

// takeInterrupted stands in for the answer to a call that was let in before the
// owner took control. What the call read stays here. What became of it is told
// as "Recent activity" on the phone has it, which reads the same answer
// (callOutcome): an input that was sent is never called unknown or not sent,
// and nothing is called sent that may not have been.
func takeInterrupted(answer map[string]any) map[string]any {
	was := map[string]any{}
	answerFields(answer, &was)
	outcome, mutating := was["outcome"].(string)
	const since = "The owner has taken control since. Wait for explicit return, then observe the phone again. "
	msg := "Interrupted by the owner. Wait for explicit return, then observe the phone again."
	switch result, _, _ := callOutcome(answer); result {
	case outcomeUnknown: // never suggest to send it again
		msg = "Interrupted by the owner. Wait for explicit return and inspect the phone before continuing."
	case outcomeNotSent:
		return ownerBusy(answer["id"], true)
	case outcomeSent:
		msg = since + "This call was done by then and its inputs were sent: do not repeat them. Only the rest of its answer is held back."
	case activitySentFailed:
		msg = since + "This call sent inputs before that: do not repeat them. Not all of it was done."
	case activityOK:
		msg = since + "This call was done by then. Only its answer is held back."
	}
	m := errorFields(mutating, &phoneError{outcome, "owner_control", msg})
	keepCounts(m, was)
	if ok, has := was["ok"].(bool); has {
		m["ok"] = ok
	}
	return textResult(answer["id"], marshalResult(m), true)
}

// A request is only an invitation. Without an authenticated confirmation it
// cannot lock out other clients, stop webhooks or expose a frame.
func (a *App) requestTake(id any, caller rpcCaller) map[string]any {
	t := &a.take
	t.mu.Lock()
	defer t.mu.Unlock()
	if caller.ClientID == "" || a.publicBase == "" || t.blocked() || a.isPaused() || a.callerRevoked(caller) {
		return ownerBusy(id, true)
	}
	now := a.now()
	if t.pending == nil {
		t.pending = make(map[string]takeRequest)
	}
	login := 0
	for key, p := range t.pending {
		// A new link replaces the one before it only for the session that
		// asked for both. Any other may belong to an agent that waits.
		if !now.Before(p.expiry) || p.client.ClientID == caller.ClientID && p.session == caller.Session {
			delete(t.pending, key)
		} else if p.client.ClientID == caller.ClientID {
			login++
		}
	}
	if len(t.pending) >= maxTakeRequests || login >= maxTakeRequestsPerLogin {
		return errorResult(id, true, &phoneError{outcomeNotSent, "busy", "Too many pending owner requests."})
	}
	key := randomB64(24)
	t.pending[key] = takeRequest{rpcCaller{ClientID: caller.ClientID, ClientName: caller.displayName()}, caller.Session, now.Add(takeRequestTTL)}
	return textResult(id, marshalResult(map[string]any{"outcome": outcomeSent, "state": "pending", "url": a.publicBase + "/take#" + key, "expires_in": int(takeRequestTTL.Seconds()), "message": "Share the link with the owner. Wait for explicit return and read the screen again. Do not call phone_release meanwhile: it withdraws the link."}), false)
}

// withdrawTake takes back what caller asked the owner for in this session, as
// long as nobody has used it: from then on it is the way back into the owner's
// turn. A link of another session can be another agent's, and runs out.
func (a *App) withdrawTake(caller rpcCaller) bool {
	t := &a.take
	t.mu.Lock()
	defer t.mu.Unlock()
	if caller.ClientID == "" || t.blocked() {
		return false
	}
	withdrawn, now := false, a.now()
	for key, p := range t.pending {
		if p.client.ClientID == caller.ClientID && p.session == caller.Session && now.Before(p.expiry) {
			delete(t.pending, key)
			withdrawn = true
		}
	}
	return withdrawn
}

func (t *takeControl) waitingForOwner(id string, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, p := range t.pending {
		if p.client.ClientID == id && now.Before(p.expiry) {
			return true
		}
	}
	return false
}

// No URL, target, client name, caller metadata or RPC name is accepted
// from the browser. The only target in this release is the physical phone.
type takeMessage struct {
	idle         *takeIdle   // only set by the timer, never decoded from a request
	undo         bool        // a claim that only makes up for one that failed: nobody looks
	Binary       bool        `json:"binary,omitempty"`
	Video        bool        `json:"video,omitempty"`
	videoAfter   uint64      // The last delivery of the private stream, 0 for none.
	Endpoint     string      `json:"endpoint,omitempty"`
	SDP          string      `json:"sdp,omitempty"`
	stream       *takeStream // private to the streaming handler
	Request      string      `json:"request"`
	Session      string      `json:"session"`
	After        uint64      `json:"after,omitempty"`
	Seq          uint64      `json:"seq"`
	ScreenshotID string      `json:"screenshot_id"`
	Action       string      `json:"action"`
	X            int         `json:"x"`
	Y            int         `json:"y"`
	X2           int         `json:"x2"`
	Y2           int         `json:"y2"`
	Duration     int         `json:"duration_ms"`
	Text         string      `json:"text"`
}

func (t *takeControl) inspectLocked(request string, now time.Time) (string, rpcCaller) {
	if t.viewer != "" && !now.Before(t.until) {
		t.freezeLocked()
	}
	if t.blocked() {
		if request != "" && request != t.request {
			return "request_expired", rpcCaller{}
		}
		if t.viewer != "" {
			return "active", t.client
		}
		return "disconnected", t.client
	}
	if request == "" {
		return "idle", rpcCaller{}
	}
	p, ok := t.pending[request]
	if !ok || !now.Before(p.expiry) {
		return "request_expired", rpcCaller{}
	}
	return "pending", p.client
}

// The barrier is closed before asking Android to switch modes. During
// recovery, either persisted side alone suffices to keep agents blocked.
func (a *App) setTakeBlockedLocked(block bool) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.state.TakeBlocked = block
	if err := a.saveStateLocked(); err != nil {
		a.state.TakeBlocked = a.take.blocked()
		return err
	}
	if a.take.blocked() != block {
		a.take.epoch.Add(1)
	}
	if block {
		a.take.endWatchLocked("owner_control")
	}
	return nil
}

func (a *App) finishTakeLocked() string {
	a.lease.clear()
	return a.openTakeLocked()
}

func (a *App) openTakeLocked() string {
	t := &a.take
	// Give the original client its normal short lease, never new grants.
	if finish, _, held := a.lease.acquire(t.client, "", screenControl); held == nil {
		finish()
	}
	if a.setTakeBlockedLocked(false) != nil {
		return "save_failed"
	}
	t.cancelIdleLocked()
	t.orphan = false
	a.uses.usedByOwner()
	t.freezeLocked()
	t.request, t.client = "", rpcCaller{}
	return ""
}

// A claim that failed has no viewer to return the phone, and no idle timer.
// Undo only what it did, and leave other agents their leases and locks: after
// an interruption, or when Android may still be blocked, the barrier stays
// closed. A reconnect did not close it (blocked is false). The timer of the
// last viewer still runs then, so Android has to know that viewer again.
//
// Android can be out of reach for longer than this waits, as behind an agent's
// call that still runs there. Nobody else would open the barrier then, so this
// is tried until Android has answered or somebody decides about the phone.
func (a *App) undoClaim(ctx context.Context, generation uint64, told string, blocked bool) {
	t := &a.take
	t.mu.Lock()
	idle := t.idle
	// Whatever ended the turn that a reconnect was for took its timer too. With it still there, only the one who
	// reconnected is gone, as after signing out, and the return of the other browser has to work yet.
	if t.orphan || blocked && t.generation != generation || !blocked && idle == nil {
		t.mu.Unlock()
		return // an earlier claim is still being undone, or nothing is left to undo
	}
	t.orphan = blocked
	if blocked {
		idle = nil
	}
	t.mu.Unlock()
	if !a.undoneClaim(ctx, told, idle) {
		a.undoClaimLater(idle, takeUndoAgain)
	}
}

func (a *App) undoClaimLater(idle *takeIdle, wait time.Duration) {
	again := time.AfterFunc(wait, func() {
		a.take.op.Lock()
		defer a.take.op.Unlock()
		if !a.undoneClaim(context.Background(), "", idle) {
			wait = min(2*wait, takeUndoAgainMax)
			if a.take.isDue(idle) {
				wait = takeUndoAgain
			}
			a.undoClaimLater(idle, wait)
		}
	})
	if idle != nil {
		a.take.mu.Lock()
		idle.unknown, idle.undo = true, again
		a.take.mu.Unlock()
	}
}

// isDue reports whether the five minutes of idle are over and Android would
// still take its return: then it has little time left, and is tried often.
func (t *takeControl) isDue(idle *takeIdle) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return idle != nil && idle.due && time.Now().UnixMilli() < idle.validUntil
}

// undoneClaim is one try, and reports whether nothing is left to undo. idle is
// the timer whose viewer Android has to know again, or nil to open the
// barrier. The caller holds op.
func (a *App) undoneClaim(ctx context.Context, told string, idle *takeIdle) bool {
	t := &a.take
	t.mu.Lock()
	over := t.viewer != "" || idle == nil && !t.orphan || idle != nil && t.idle != idle
	t.mu.Unlock()
	if over {
		return true
	}
	switch told {
	case "busy", "bridge_unreachable", "bridge_unverified":
		// Android has not switched modes.
	default:
		ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		op, m := "release", takeMessage{}
		if idle != nil {
			op, m.Session, m.undo = "claim", idle.session, true
		}
		if _, failed := a.takeRPC(ctx, op, m); failed != "" {
			return false
		}
		if idle != nil {
			t.mu.Lock()
			idle.unknown = false
			if idle.due && t.idle == idle {
				idle.timer.Reset(0)
			}
			t.mu.Unlock()
		}
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return !t.orphan || a.openTakeLocked() == ""
}

func (a *App) controlTakeEnd(w http.ResponseWriter, r *http.Request) {
	if !readControlBody(w, r, &struct{}{}) {
		return
	}
	t := &a.take
	// A local return stops the viewer but keeps the original client's lease
	// destination. Pause and revocation still clear it through interrupt.
	t.mu.Lock()
	t.cancelIdleLocked()
	t.freezeLocked()
	clear(t.pending)
	t.mu.Unlock()
	t.op.Lock()
	defer t.op.Unlock()
	if t.blocked() {
		ctx, cancel := context.WithTimeout(r.Context(), 12*time.Second)
		defer cancel()
		_, code := a.takeRPC(ctx, "release", takeMessage{})
		if code == "" {
			t.mu.Lock()
			code = a.finishTakeLocked()
			t.mu.Unlock()
		}
		if code != "" {
			writeControlJSON(w, 502, map[string]any{"ok": false, "error": "release_failed"})
			return
		}
	}
	writeControlJSON(w, 200, map[string]any{"ok": true})
}

func (a *App) handleTakeAPI(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost || a.publicBase == "" || len(r.Header.Values("Origin")) != 1 || r.Header.Get("Origin") != a.publicBase || "https://"+r.Host != a.publicBase || r.Header.Get("Content-Type") != "application/json" {
		writeControlJSON(w, 403, map[string]string{"error": "forbidden"})
		return
	}
	raw, err := readBody(w, r, 64<<10, a.bodyTimeout)
	var msg takeMessage
	if err != nil || json.Unmarshal(raw, &msg) != nil {
		writeControlJSON(w, 400, map[string]string{"error": "invalid_args"})
		return
	}
	owner := a.ownerSession(r)
	if owner == "" {
		writeControlJSON(w, 401, map[string]string{"error": "unauthorized"})
		return
	}
	op := r.URL.Path[len("/take/api/"):]
	if op == "signout" {
		held, code := a.signOutOwner(owner)
		switch code {
		case "":
			a.take.sendsTo(owner).finish(publicConn(r))
			a.clearOwnerCookie(w, r)
			writeControlJSON(w, 200, map[string]bool{"ok": true, "held": held})
		case "unauthorized":
			writeControlJSON(w, 401, map[string]string{"error": code})
		default:
			writeControlJSON(w, 500, map[string]string{"error": code})
		}
		return
	}
	if op == "stream" {
		a.serveTakeStream(w, r, owner, msg)
		return
	}
	if op == "watch" {
		a.serveTakeWatch(w, r, owner, msg)
		return
	}
	var data any
	var code string
	if op == "rtc" || op == "relay" {
		data, code = a.takeSignal(r.Context(), op, owner, msg)
	} else if op == "still" {
		data, code = a.takeStill(owner, msg)
	} else if op == "input" {
		data, code = a.streamInput(r.Context(), owner, msg)
	} else {
		data, code = a.takeOperation(r.Context(), op, owner, msg)
	}
	if code != "" {
		status := http.StatusConflict
		if code == "unauthorized" {
			status = http.StatusUnauthorized
		}
		writeControlJSON(w, status, takeError(data, code))
		return
	}
	if op == "frame" {
		sent, _ := a.sendTake(w, r, owner, takeStillTimeout, func(t *takeControl) bool { return t.viewer == msg.Session && t.owner == owner }, func() error {
			writeControlJSON(w, 200, data)
			return http.NewResponseController(w).Flush()
		})
		if !sent && a.ownerSession(r) == "" {
			writeControlJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
		} else if !sent {
			writeControlJSON(w, http.StatusConflict, map[string]string{"error": "disconnected"})
		}
		return
	}
	writeControlJSON(w, 200, data)
}

// signOutOwner ends one browser's sign-in, and with it all that the browser has
// of the phone: its control, its watch and the return that its timer would
// make. Agents get nothing by it. If they were kept out they still are, and
// held says that nobody but the owner ends that now.
func (a *App) signOutOwner(owner string) (held bool, code string) {
	// As with Revoke All, no change that the session asked for comes after this.
	a.ownerGate.Lock()
	defer a.ownerGate.Unlock()
	if err := a.endOwnerSessions(owner); errors.Is(err, errOwnerSignedOut) {
		return false, "unauthorized"
	} else if err != nil {
		return false, "save_failed"
	}
	t := &a.take
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.watch != nil && t.watch.owner == owner {
		t.endWatchLocked("unauthorized")
	}
	if t.idle != nil && t.idle.owner == owner {
		t.cancelIdleLocked()
	}
	if t.owner == owner || t.acting == owner {
		t.freezeLocked()
	}
	// A turn that another browser is ending, or a claim that is being undone, opens the phone yet. One that another
	// browser takes up again does not: if that fails, nobody is left who returns it.
	return t.blocked() && t.idle == nil && !t.orphan && (t.cancel == nil || !t.opens), ""
}

// leaveViewer ends the viewer whose owner gives the phone back, its stream and
// any capture under way. The five-minute timer stays until Android has the
// phone back.
func (a *App) leaveViewer(owner, session string) (left uint64, code string) {
	t := &a.take
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		t.inspectLocked("", a.now())
		switch {
		case a.isPaused():
			code = "server_paused"
		case t.viewer == "" || session != t.viewer || owner != t.owner:
			code = "disconnected"
		default:
			t.freezeLocked()
			left = t.generation
		}
		return nil
	})
	if err != nil {
		code = "unauthorized"
	}
	return left, code
}

// takeOperation checks the session twice. Never hold ownerGate across a
// phone call: Revoke All must be able to interrupt an outstanding capture.
func (a *App) takeOperation(ctx context.Context, op, owner string, m takeMessage) (any, string) {
	t := &a.take
	arrived := time.Now()
	var (
		left uint64 // the generation that a return began with
		code string
	)
	switch op {
	case "status", "disconnect", "heartbeat":
	case "input", "wake", "release":
		if m.idle != nil {
			t.command.Lock()
		} else if !t.command.TryLock() {
			return nil, "busy"
		}
		defer t.command.Unlock()
		if op == "release" && m.idle == nil {
			// From here on the page is no longer needed, and many owners close
			// it at once. Android would have the phone back with them, while
			// the agents stay out here for good.
			if left, code = a.leaveViewer(owner, m.Session); code != "" {
				return nil, code
			}
			ctx = context.WithoutCancel(ctx)
		}
		t.op.Lock()
		defer t.op.Unlock()
		if ctx.Err() != nil {
			return nil, "disconnected"
		}
	default:
		if !t.op.TryLock() {
			return nil, "busy"
		}
		defer t.op.Unlock()
	}
	var (
		drain      <-chan struct{}
		generation uint64
		answer     any
		blocked    bool // by this claim
	)
	limit := 12 * time.Second
	if m.idle != nil {
		// Nobody waits for this one, and Home can take Android ten seconds.
		limit = phoneBudgetMs*time.Millisecond + 2*takeAnswerRoom
	}
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		state, client := t.inspectLocked(m.Request, a.now())
		if op == "status" {
			if state == "request_expired" {
				code = state
				return nil
			}
			answer = map[string]any{"state": state, "client": client.displayName(), "paused": a.isPaused()}
			return nil
		}
		if a.isPaused() {
			code = "server_paused"
			return nil
		}
		switch op {
		case "claim":
			if state == "request_expired" {
				code = state
				return nil
			}
			if state == "active" {
				code = "busy"
				return nil
			}
			if !t.blocked() {
				if a.setTakeBlockedLocked(true) != nil {
					code = "save_failed"
					return nil
				}
				t.request, t.client = m.Request, client
				blocked = true
			}
			if t.running > 0 {
				drain = t.drained
			}
			m.Session = randomB64(32)
		case "disconnect", "frame", "input", "wake", "release", "heartbeat":
			if m.idle != nil {
				if m.idle != t.idle {
					code = "disconnected"
					return nil
				}
				if m.idle.unknown {
					m.idle.due = true // undoneClaim starts it again
					if m.idle.undo.Stop() {
						m.idle.undo.Reset(0) // the next try can be half a minute away
					}
					code = "busy"
					return nil
				}
				t.cancelIdleLocked()
				t.freezeLocked()
			} else if op == "release" {
				if t.viewer != "" || t.generation != left {
					code = "disconnected"
					return nil
				}
			} else if t.viewer == "" || m.Session != t.viewer || owner != t.owner {
				code = "disconnected"
				return nil
			}
			if op == "heartbeat" {
				t.until = a.now().Add(takeHeartbeat)
				answer = map[string]bool{"ok": true}
				return nil
			}
			if op == "frame" && (t.stream != m.stream || m.stream != nil && m.stream.waiting > 0) {
				code = "busy"
				return nil
			}
			if op == "disconnect" {
				t.freezeLocked()
				answer = map[string]bool{"ok": true}
				return nil
			}
			if op == "input" {
				if m.Seq != t.sequence+1 {
					code = "stale_input"
					return nil
				}
				t.sequence = m.Seq // consume before dispatch, including unknown outcomes
			}
		default:
			code = "invalid_args"
			return nil
		}
		t.cancel, t.acting, t.opens = cancel, owner, op == "release" || blocked
		generation = t.generation
		return nil
	})
	if err != nil {
		return nil, "unauthorized"
	}
	if info, ok := answer.(map[string]any); ok && m.Video && info["paused"] == false && info["state"] != "active" {
		info["video"] = a.canWatch(ctx)
	}
	if code != "" || answer != nil {
		return answer, code
	}
	defer func() {
		t.mu.Lock()
		defer t.mu.Unlock()
		t.cancel, t.acting = nil, "" // op is held, so they are still this one's
	}()

	if op == "claim" {
		a.cancelRunsWithCause("", errOwnerTook)
		if drain != nil {
			select {
			case <-drain:
			case <-ctx.Done():
				if blocked {
					a.undoClaim(ctx, generation, "busy", true)
				}
				return nil, "busy"
			}
		}
	}
	var data *takeFrame
	if op == "input" && time.Since(arrived) > 500*time.Millisecond {
		// A stalled local capture must not leave a gesture waiting to fire.
		code = "stale_screenshot"
	} else {
		data, code = a.takeRPC(ctx, op, m)
	}
	told := code // what became of it on the phone
	err = a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.generation != generation || a.isPaused() || (m.idle != nil && time.Now().UnixMilli() >= m.idle.validUntil) {
			code = "disconnected"
			return nil
		}
		t.cancel = nil
		if ctx.Err() != nil {
			t.freezeLocked()
			generation = t.generation
			code = "disconnected"
			if op == "input" {
				code = "unknown"
			}
			return nil
		}
		// Only a message from the browser can renew its heartbeat.
		if m.stream == nil {
			t.until = a.now().Add(takeHeartbeat)
		} else if !a.now().Before(t.until) {
			t.freezeLocked()
			code = "disconnected"
			return nil
		}
		if op == "input" || op == "wake" || op == "frame" && code != "" {
			t.lastFrame, t.lastDigest = "", ""
			if op != "frame" && t.stream != nil {
				select {
				case t.stream.wake <- struct{}{}:
				default:
				}
			}
		}
		if code != "" {
			if data != nil && data.credential != nil {
				answer = takeLocked(*data.credential)
			}
			return nil
		}
		switch op {
		case "claim":
			a.lease.clear()
			clear(t.pending)
			t.viewer, t.owner, t.sequence, t.orphan = m.Session, owner, 0, false
			a.armIdleLocked()
			answer = map[string]string{"session": m.Session, "client": t.client.displayName(), "stun": a.takeSTUN}
		case "release":
			code = a.finishTakeLocked()
			answer = map[string]bool{"ok": code == ""}
		case "input", "wake":
			a.armIdleLocked()
			answer = map[string]bool{"ok": true}
		case "frame":
			data.Sequence = t.sequence
			if data.VideoCursor != 0 {
				t.lastFrame, t.lastDigest = "", ""
				// The display had not drawn this picture's successor when the
				// last input landed. It is a result of the input before.
				if data.BeforeInput && data.Sequence > 0 {
					data.Sequence--
				}
				answer = data
				return nil
			}
			if data.RetryMS > 0 || data.Unchanged || data.PatchHeight != 0 {
				if data.RetryMS == 0 {
					t.lastFrame, t.lastDigest = "", ""
				}
				answer = data
				return nil
			}
			// Android must check the screen for every capture. Across the
			// network only send changed pixels. Refresh the geometry handle
			// even if the owner is still looking at the identical image.
			digest := sha256B64(data.Image)
			if m.ScreenshotID != "" && m.ScreenshotID == t.lastFrame && digest == t.lastDigest {
				data.Image = ""
				data.Unchanged = true
			}
			t.lastFrame, t.lastDigest = data.ScreenshotID, digest
			answer = data
		}
		return nil
	})
	if err != nil {
		answer, code = nil, "unauthorized"
	}
	if op == "claim" && code != "" {
		a.undoClaim(ctx, generation, told, blocked)
	}
	return answer, code
}

// takeLocked comes with screen_off and device_locked: whether only the owner
// can open the phone, with a PIN, so that waking it from here is no use.
type takeLocked bool

// takeError is what the viewer gets for code. data is what came with it.
func takeError(data any, code string) map[string]any {
	m := map[string]any{"error": code}
	if locked, ok := data.(takeLocked); ok {
		m["credential_required"] = bool(locked)
	}
	return m
}

type takeFrame struct {
	credential *bool // never sent: see takeLocked

	Route        string `json:"route,omitempty"`
	Path         int    `json:"path,omitempty"`
	PatchX       int    `json:"patch_x,omitempty"`
	PatchWidth   int    `json:"patch_width,omitempty"`
	PatchY       int    `json:"patch_y,omitempty"`
	PatchHeight  int    `json:"patch_height,omitempty"`
	Sequence     uint64 `json:"seq"`
	RetryMS      int    `json:"retry_ms,omitempty"`
	Image        string `json:"base64,omitempty"`
	Width        int    `json:"image_width"`
	Height       int    `json:"image_height"`
	ScreenshotID string `json:"screenshot_id"`
	Unchanged    bool   `json:"unchanged,omitempty"`
	// H.264 instead of a JPEG: the size of each access unit in Image, and
	// whether a decoder can start with the first.
	Units       *[]int `json:"units,omitempty"`
	Repeats     int    `json:"repeats,omitempty"` // Units at the end that show the same as the one before.
	Key         bool   `json:"key,omitempty"`
	VideoCursor uint64 `json:"video_cursor,omitempty"`
	BeforeInput bool   `json:"before_input,omitempty"`
}

// validVideo checks an H.264 answer, and that any other answer has none of
// its fields. A decoder can only start with a key picture.
func (f *takeFrame) validVideo(m takeMessage) bool {
	if f.VideoCursor == 0 {
		return f.Units == nil && !f.Key && !f.BeforeInput && f.Repeats == 0
	}
	if !m.Video || f.PatchHeight != 0 || f.Unchanged != (f.Units == nil) || f.Unchanged && (f.Key || f.Repeats != 0) ||
		m.videoAfter == 0 && !f.Key {
		return false
	}
	if f.Unchanged {
		return true
	}
	total := 0
	for _, n := range *f.Units {
		if n < 1 || n > 4<<20 {
			return false
		}
		total += n
	}
	// Count the bytes, not the characters: with padding, up to three totals
	// have the same encoded length, and the browser cuts the units by size.
	size := base64.RawStdEncoding.DecodedLen(len(strings.TrimRight(f.Image, "=")))
	return len(*f.Units) <= 120 && f.Repeats >= 0 && f.Repeats <= len(*f.Units) && size == total
}

// nextOrder is higher than all before, also those of an earlier process: Android
// outlives this one, and refuses a change of hands that comes after a later one.
func (t *takeControl) nextOrder() int64 {
	t.order = max(t.order+1, sinceBoot().Microseconds())
	return t.order
}

// The caller holds op for a change of hands.
func (a *App) takeRPC(ctx context.Context, op string, m takeMessage) (*takeFrame, string) {
	args := map[string]any{"session": m.Session}
	if op == "claim" || op == "release" {
		args["order"] = a.take.nextOrder()
	}
	var action string
	switch op {
	case "claim":
		action = "take_begin"
		if m.undo {
			args["keep_dark"] = true
		}
	case "wake":
		action = "take_wake"
	case "release":
		action = "take_end"
		if m.idle != nil {
			action = "take_idle_end"
			args["valid_until_ms"] = m.idle.validUntil
		}
	case "frame":
		action = "take_frame"
		if m.stream != nil {
			args["base_id"] = m.ScreenshotID
			if m.stream.binary {
				args["crop"] = true
			}
			if m.Video {
				args["video"], args["video_after"] = true, m.videoAfter
			}
		}
	case "input":
		action = "take_input"
		if m.ScreenshotID == "" {
			return nil, "stale_screenshot"
		}
		args["screenshot_id"] = m.ScreenshotID
		args["action"] = m.Action
		args["seq"] = m.Seq
		switch m.Action {
		case "tap", "long_press", "swipe":
			args["x"], args["y"] = m.X, m.Y
			if m.Action == "swipe" {
				args["x2"], args["y2"] = m.X2, m.Y2
			}
			if m.Duration != 0 {
				args["duration_ms"] = m.Duration
			}
		case "text":
			args["text"] = m.Text
		case "home", "back", "recents":
		default:
			return nil, "invalid_args"
		}
	default:
		return nil, "invalid_args"
	}
	return a.takeAnswer(ctx, op, action, args, m)
}

func (a *App) takeAnswer(ctx context.Context, op, action string, args map[string]any, m takeMessage) (*takeFrame, string) {
	var budgetMs int64 // the usual one
	if until, ok := ctx.Deadline(); ok && (op == "claim" || op == "wake" || m.idle != nil) {
		// Android waits for an agent's call that still runs there, for the
		// lock screen or for the launcher. It must not hand over the phone
		// once nobody here waits for that any more.
		budgetMs = max(1, (time.Until(until) - takeAnswerRoom).Milliseconds())
	}
	raw, err := a.callPhoneRPCBudget(ctx, action, args, rpcCaller{}, 0, budgetMs)
	if err != nil {
		if pe, ok := err.(*phoneError); ok {
			if op == "input" && pe.Outcome == outcomeUnknown {
				return nil, "unknown"
			}
			return nil, pe.Code
		}
		return nil, "bridge_error"
	}
	var result struct {
		OK      bool   `json:"ok"`
		Outcome string `json:"outcome"`
		Code    string `json:"error_code"`
		Locked  *bool  `json:"credential_required"`
		takeFrame
	}
	if json.Unmarshal(raw, &result) != nil {
		return nil, "unknown"
	}
	if result.Outcome == outcomeUnknown {
		return nil, "unknown"
	}
	if result.Code != "" {
		if result.Locked != nil {
			return &takeFrame{credential: result.Locked}, result.Code
		}
		return nil, result.Code
	}
	switch op {
	case "frame":
		if result.OK && result.RetryMS > 0 && result.RetryMS <= 1000 {
			return &takeFrame{RetryMS: result.RetryMS}, ""
		}
		hasBase := m.stream != nil && m.ScreenshotID != ""
		if result.RetryMS != 0 || result.ScreenshotID == "" || result.Width < 1 || result.Height < 1 ||
			result.Unchanged != (result.Image == "") || result.Unchanged && !hasBase ||
			result.PatchX < 0 || result.PatchWidth < 0 || result.PatchX > result.Width-result.PatchWidth ||
			result.PatchWidth == 0 && result.PatchX != 0 ||
			result.PatchWidth > 0 && (result.PatchHeight == 0 || m.stream == nil || !m.stream.binary) ||
			result.PatchY < 0 || result.PatchHeight < 0 || result.PatchY > result.Height-result.PatchHeight ||
			result.PatchHeight == 0 && result.PatchY != 0 ||
			result.PatchHeight > 0 && (!hasBase || result.Unchanged) || !result.validVideo(m) {
			return nil, "screenshot_failed"
		}
	case "input":
		if result.Outcome != outcomeSent {
			return nil, "unknown"
		}
	default:
		if !result.OK {
			return nil, "bridge_bad_response"
		}
	}
	return &result.takeFrame, ""
}
