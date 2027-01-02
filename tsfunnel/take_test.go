package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func takeTestApp(t *testing.T, phone func(bridgeRequest) any) *App {
	t.Helper()
	return takeTestAppWith(t, newBridgeApp(t, takePhone(t, phone)))
}

// takePhone is what answers the bridge: phone, if it has an answer, or else a
// phone on which everything works.
func takePhone(t *testing.T, phone func(bridgeRequest) any) func(bridgeRequest) any {
	return func(req bridgeRequest) any {
		if strings.HasPrefix(req.Action, "take_") && req.CallerID != "" {
			t.Error("owner RPC carries agent metadata")
		}
		if phone != nil {
			if resp := phone(req); resp != nil {
				return resp
			}
		}
		switch req.Action {
		case "take_begin", "take_end":
			return map[string]bool{"ok": true}
		case "take_frame":
			return map[string]any{"base64": "ownerPixels", "screenshot_id": "current", "image_width": 360, "image_height": 720}
		case "take_input":
			return map[string]string{"outcome": "sent"}
		}
		t.Errorf("unexpected bridge action %s", req.Action)
		return nil
	}
}

func takeTestAppWith(t *testing.T, app *App) *App {
	t.Cleanup(app.take.interrupt)
	app.publicBase = "https://phone.example.com"
	for _, name := range []string{"owner", "second"} {
		app.state.OwnerSessions[name] = OwnerSessionRecord{ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	}
	app.state.Clients["agent"] = OAuthClient{ClientID: "agent", ClientName: "Pickle"}
	app.state.Tokens[tokenHash("example")] = TokenRecord{ClientID: "agent", Scope: scopeFull}
	return app
}

func takeDo(t *testing.T, a *App, op string, m takeMessage, want string) any {
	t.Helper()
	data, code := a.takeOperation(context.Background(), op, "owner", m)
	if code != want {
		t.Fatalf("%s: got %q want %q", op, code, want)
	}
	return data
}

func takeClaim(t *testing.T, a *App, request string) takeMessage {
	t.Helper()
	m := takeDo(t, a, "claim", takeMessage{Request: request}, "").(map[string]string)
	if m["session"] == "" {
		t.Fatal("missing session")
	}
	return takeMessage{Session: m["session"]}
}

func takeLink(t *testing.T, a *App) string {
	t.Helper()
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "agent", ClientName: "Pickle", Scope: scopeFull})
	text, failed := callTool(t, a, ctx, "phone_request_control", nil)
	if failed {
		t.Fatal(text)
	}
	url := decode(t, text)["url"].(string)
	key, ok := strings.CutPrefix(url, a.publicBase+"/take#")
	if !ok || key == "" || a.take.blocked() {
		t.Fatal("invalid invitation or premature block")
	}
	return key
}

func TestTakeInvitationAndControl(t *testing.T) {
	var inputs atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_input" {
			inputs.Add(1)
			return map[string]string{"outcome": "unknown", "error_code": "gesture_timeout"}
		}
		return nil
	})
	key := takeLink(t, a)
	for _, method := range []string{"GET", "POST"} {
		r := httptest.NewRequest(method, a.publicBase+"/take/api/claim", strings.NewReader(`{"request":"`+key+`"}`))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if w.Code < 400 || a.take.blocked() || w.Header().Get("Access-Control-Allow-Origin") != "" {
			t.Fatal("claim without owner")
		}
	}
	takeDo(t, a, "claim", takeMessage{Request: "expired"}, "request_expired")
	view := takeClaim(t, a, key)
	takeDo(t, a, "claim", takeMessage{}, "busy")
	if _, code := a.takeOperation(context.Background(), "frame", "second", view); code != "disconnected" {
		t.Fatal("second owner could view")
	}
	if takeDo(t, a, "frame", view, "").(*takeFrame).Image != "ownerPixels" {
		t.Fatal("no frame")
	}
	view.ScreenshotID = "current"
	if next := takeDo(t, a, "frame", view, "").(*takeFrame); !next.Unchanged || next.Image != "" {
		t.Fatal("repeated identical pixels")
	}
	view.Action = "tap"
	view.Seq = 1
	takeDo(t, a, "input", view, "unknown")
	takeDo(t, a, "input", view, "stale_input")
	if inputs.Load() != 1 {
		t.Fatal("duplicate input")
	}
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "frame", view, "disconnected")
	next := takeClaim(t, a, key)
	takeDo(t, a, "release", view, "disconnected")
	if next.Session == view.Session || !a.controlStatus().TakeBlocked {
		t.Fatal("failed to freeze")
	}
	takeDo(t, a, "release", next, "")
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine || a.take.blocked() {
		t.Fatal("lease not returned")
	}
}

func TestTakeBlocksEveryClientAndNotification(t *testing.T) {
	a := takeTestApp(t, nil)
	epoch := a.take.epoch.Load()
	view := takeClaim(t, a, "")
	for _, id := range []string{"agent", "other"} {
		ctx := withCaller(context.Background(), rpcCaller{ClientID: id})
		for name := range toolActions {
			text, bad := callTool(t, a, ctx, name, nil)
			if name == "phone_status" {
				if bad || decode(t, text)["owner_control"] != true {
					t.Errorf("unsafe status %s", text)
				}
			} else if !bad || !strings.Contains(text, "owner_control") {
				t.Fatalf("%s not blocked: %s", name, text)
			}
		}
	}
	for _, p := range []string{"/health", "/files", "/files/abc"} {
		method := "GET"
		if p == "/files" {
			method = "POST"
		}
		r := httptest.NewRequest(method, a.publicBase+p, nil)
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if !strings.Contains(w.Body.String(), "owner_control") {
			t.Errorf("unexpected %s: %s", p, w.Body)
		}
	}
	ctl := newControlServer(t, a)
	status, _ := control(t, ctl, "secret", "POST", "/control/webhook", `{"event":"notification","url":"https://example.com","notification":{"text":"hidden","package":"test"}}`)
	if status != 409 {
		t.Fatal("webhook not blocked", status)
	}
	takeDo(t, a, "release", view, "")
	if a.take.enter(epoch) {
		t.Fatal("old request admitted after return")
	}
	job := webhookJob{epoch: epoch, event: eventNotification}
	if result := a.webhooks.deliver(context.Background(), job); result.Error != "owner_control" {
		t.Fatal("stale webhook")
	}
	if !a.take.enter(a.take.epoch.Load()) {
		t.Fatal("new agent request refused")
	}
	a.take.leave()
}

func TestTakeSurvivesInterruption(t *testing.T) {
	a := takeTestApp(t, nil)
	now := time.Now()
	a.now = func() time.Time { return now }
	key := takeLink(t, a)
	now = now.Add(takeRequestTTL)
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	view := takeClaim(t, a, "")
	now = now.Add(takeHeartbeat)
	takeDo(t, a, "input", view, "disconnected")
	for _, interrupt := range []func(){
		func() { a.setPaused(true); a.setPaused(false) },
		func() { a.revokeClient("agent") },
		func() { a.revokeAll() },
	} {
		view = takeClaim(t, a, "")
		interrupt()
		if _, code := a.takeOperation(context.Background(), "release", "owner", view); code == "" || !a.take.blocked() {
			t.Fatal("interruption returned access")
		}
	}
	restarted := newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	if !restarted.take.blocked() {
		t.Fatal("restart returned access")
	}
	ctl := newControlServer(t, restarted)
	if status, _ := control(t, ctl, "secret", "POST", "/control/take-end", "{}"); status != 200 || restarted.take.blocked() {
		t.Fatal("local recovery failed", status)
	}
}

func TestTakeDrainsAndCancelsBeforeFirstFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			close(started)
			<-done
			return map[string]string{"text": "old_result"}
		}
		return nil
	})
	defer close(done)
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(`[{"id":1,"method":"tools/call","params":{"name":"phone_get_tree"}},{"id":2,"method":"tools/call","params":{"name":"phone_click","arguments":{"x":1,"y":2}}}]`))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("agent never started")
	}
	takeClaim(t, a, "")
	select {
	case <-sent:
	case <-time.After(2 * time.Second):
		t.Fatal("agent response not drained")
	}
	if strings.Contains(w.Body.String(), "old_result") || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("late response", w.Body)
	}
}

func TestTakeRevokeDuringFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_frame" {
			close(started)
			<-done
		}
		return nil
	})
	defer close(done)
	view := takeClaim(t, a, "")
	result := make(chan string, 1)
	go func() { _, code := a.takeOperation(context.Background(), "frame", "owner", view); result <- code }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("capture never started")
	}
	a.revokeAll()
	select {
	case code := <-result:
		if code != "unauthorized" {
			t.Fatal("frame released", code)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("revoke waited for the phone")
	}
}

func TestTakeStorageFailureStaysClosed(t *testing.T) {
	a := takeTestApp(t, nil)
	a.stateReadOnly = true
	takeDo(t, a, "claim", takeMessage{}, "save_failed")
	if a.take.blocked() {
		t.Fatal("failed initial save claimed control")
	}
	a.stateReadOnly = false
	view := takeClaim(t, a, "")
	a.stateReadOnly = true
	takeDo(t, a, "release", view, "save_failed")
	if !a.take.blocked() {
		t.Fatal("failed release let agent in")
	}
}

func TestTakeStopsScriptBeforeOwnerInput(t *testing.T) {
	started := make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			close(started)
			return map[string]any{"screen_on": true}
		}
		return nil
	})
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(marshalResult(scriptCall(1, `status(); sleep(5000); click("submit");`))))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("script never started")
	}
	before := time.Now()
	view := takeClaim(t, a, "")
	<-sent
	if time.Since(before) >= 4*time.Second || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("script not interrupted", w.Body)
	}
	takeDo(t, a, "release", view, "")
}

func TestTakeWaitingStatusIsCallerSpecific(t *testing.T) {
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "status" {
			return map[string]bool{"screen_on": true}
		}
		return nil
	})
	key := takeLink(t, a)
	check := func(client string, want bool) {
		t.Helper()
		text, failed := callTool(t, a, withCaller(context.Background(), rpcCaller{ClientID: client}), "phone_status", nil)
		if failed || (decode(t, text)["take_control"] == "pending") != want {
			t.Fatal("unexpected invitation status", text)
		}
	}
	check("agent", true)
	check("other", false)
	takeDo(t, a, "release", takeClaim(t, a, key), "")
	check("agent", false)
}

func TestTakeLocalReturnRestoresRequestingClient(t *testing.T) {
	a := takeTestApp(t, nil)
	takeClaim(t, a, takeLink(t, a))
	if status, _ := control(t, newControlServer(t, a), "secret", "POST", "/control/take-end", "{}"); status != 200 {
		t.Fatalf("local release: %d", status)
	}
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine || a.take.blocked() {
		t.Fatal("local return lost the original lease")
	}
}

func TestTakePauseEpochInterruptsWithoutAVisiblePause(t *testing.T) {
	a := takeTestApp(t, nil)
	key := takeLink(t, a)
	view := takeClaim(t, a, key)
	a.passkeyFlows = map[string]passkeyFlow{"pending": {}}
	epoch := a.pauseEpoch.Load() + 1
	a.syncPause(false, &epoch)
	if !a.take.blocked() || len(a.passkeyFlows) != 0 || a.take.request != "" || a.take.client.ClientID != "" {
		t.Fatal("pause between polls must freeze the viewer and clear pending authentication and return address")
	}
	takeDo(t, a, "frame", view, "disconnected")
	next := takeClaim(t, a, "")
	a.syncPause(false, &epoch)
	takeDo(t, a, "frame", next, "")
}

func TestTakeDoesNotWaitForUploadBody(t *testing.T) {
	a := takeTestApp(t, nil)
	body, sender := io.Pipe()
	defer sender.Close()
	defer body.Close()
	r := httptest.NewRequest("POST", a.publicBase+"/files", body)
	r.Header.Set("Authorization", "Bearer example")
	r.Header.Set("Content-Type", "text/plain")
	w := httptest.NewRecorder()
	done := make(chan struct{})
	go func() { defer close(done); a.ServeHTTP(w, r) }()
	// The read has begun, but the client has not finished sending its body.
	if _, err := sender.Write([]byte("pending")); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	result, code := a.takeOperation(ctx, "claim", "owner", takeMessage{})
	if code != "" {
		t.Fatalf("upload delayed claim: %s", code)
	}
	takeDo(t, a, "release", takeMessage{Session: result.(map[string]string)["session"]}, "")
	sender.Close()
	<-done
	if w.Code != 409 || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatalf("old upload crossed handoff: %d", w.Code)
	}
}

type stalledTakeResponse struct {
	*httptest.ResponseRecorder
	started  chan struct{}
	deadline chan time.Time
}

func (w *stalledTakeResponse) SetWriteDeadline(d time.Time) error {
	w.deadline <- d
	return nil
}

func (w *stalledTakeResponse) Write(p []byte) (int, error) {
	close(w.started)
	select {
	case d := <-w.deadline:
		if !d.IsZero() && time.Until(d) <= 2*time.Second {
			return 0, context.DeadlineExceeded
		}
	case <-time.After(4 * time.Second):
	}
	return w.ResponseRecorder.Write(p)
}

func TestTakeStopsStalledAgentResponses(t *testing.T) {
	for _, path := range []string{"/files/file_uploaded01", "/mcp", "/health"} {
		t.Run(path, func(t *testing.T) {
			a := takeTestApp(t, nil)
			bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/rpc/file-download" {
					payload, _ := encodeFileFrame([]byte(`{"filename":"test.txt","mime_type":"text/plain"}`), []byte("hello"))
					_, _ = w.Write(payload)
					return
				}
				_, _ = io.WriteString(w, `{"ok":true,"result":{"ok":true}}`)
			})
			defer bridge.Close()
			a.localRPCURL = bridge.URL + "/rpc"
			r := httptest.NewRequest("GET", a.publicBase+path, nil)
			if path == "/mcp" {
				r = httptest.NewRequest("POST", a.publicBase+path, strings.NewReader(`{"id":1,"method":"tools/list"}`))
			}
			r.Header.Set("Authorization", "Bearer example")
			w := &stalledTakeResponse{httptest.NewRecorder(), make(chan struct{}), make(chan time.Time, 1)}
			done := make(chan struct{})
			go func() { defer close(done); a.ServeHTTP(w, r) }()
			select {
			case <-w.started:
			case <-time.After(2 * time.Second):
				t.Fatal("write never started")
			}
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			_, code := a.takeOperation(ctx, "claim", "owner", takeMessage{})
			<-done
			if code != "" || w.Code != 200 || w.Body.Len() != 0 {
				t.Fatalf("write not interrupted: %s, status %d, bytes %d", code, w.Code, w.Body.Len())
			}
		})
	}
}

func TestTakeFailedClaimGivesThePhoneBack(t *testing.T) {
	for _, tc := range []struct {
		name, code string
		ends       int32 // how often Android is told to return
		blocked    bool
	}{
		{"agent_never_drains", "busy", 0, false},
		{"busy", "busy", 0, false},
		{"storage_error", "storage_error", 1, false},
		{"response_lost", "bridge_bad_response", 1, false},
		{"signed_out", "unauthorized", 1, false},
		{"release_fails", "storage_error", 1, true},
		{"pause", "disconnected", 0, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var a *App
			var begins, ends atomic.Int32
			a = takeTestApp(t, func(req bridgeRequest) any {
				if req.Action == "take_end" {
					ends.Add(1)
					if req.Params["session"] != "" {
						t.Error("Android refuses the return of a viewer it does not know")
					}
					if tc.name == "release_fails" {
						return map[string]string{"error_code": "storage_error"}
					}
				}
				if req.Action != "take_begin" || begins.Add(1) > 1 {
					return nil
				}
				switch tc.name {
				case "response_lost":
					return map[string]any{}
				case "signed_out":
					a.endOwnerSessions("owner")
					return nil
				case "pause":
					a.setPaused(true)
					a.setPaused(false)
					return nil
				}
				return map[string]string{"error_code": tc.code}
			})
			key := takeLink(t, a)
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			drains := tc.name == "agent_never_drains"
			if drains {
				if !a.take.enter(a.take.epoch.Load()) {
					t.Fatal("agent refused")
				}
				ctx, cancel = context.WithTimeout(t.Context(), 50*time.Millisecond)
				defer cancel()
			}
			_, code := a.takeOperation(ctx, "claim", "owner", takeMessage{Request: key})
			if code != tc.code || a.take.blocked() != tc.blocked || ends.Load() != tc.ends {
				t.Fatalf("code %q, blocked %v, returned %d times", code, a.take.blocked(), ends.Load())
			}
			if drains {
				a.take.leave()
				begins.Store(1)
			}
			if tc.blocked {
				return
			}
			if s := a.lease.snapshot("agent"); s == nil || !*s.Mine {
				t.Fatal("the agent that asked has no lease")
			}
			// The same link still works.
			data, code := a.takeOperation(t.Context(), "claim", "second", takeMessage{Request: key})
			if code != "" || data.(map[string]string)["client"] != "Pickle" {
				t.Fatal("cannot claim again", code)
			}
		})
	}
}

// Android takes the idle return from the viewer that began last, as in TakeControl.java.
func TestTakeFailedReconnectKeepsTheIdleReturn(t *testing.T) {
	for _, name := range []string{"response_lost", "browser_gone", "android_busy"} {
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			var mu sync.Mutex
			var viewer string
			begins := 0
			a := takeTestApp(t, func(req bridgeRequest) any {
				mu.Lock()
				defer mu.Unlock()
				session, _ := req.Params["session"].(string)
				switch req.Action {
				case "take_begin":
					begins++
					if begins == 3 && name == "android_busy" {
						return map[string]string{"error_code": "busy"}
					}
					viewer = session
					if begins != 2 {
						return nil
					}
					if name != "browser_gone" {
						return map[string]any{}
					}
					cancel()
					<-ctx.Done()
				case "take_idle_end":
					if session != viewer {
						return map[string]string{"outcome": "not_sent", "error_code": "owner_control"}
					}
					return map[string]bool{"ok": true}
				}
				return nil
			})
			view := takeClaim(t, a, "")
			takeDo(t, a, "disconnect", view, "")
			if _, code := a.takeOperation(ctx, "claim", "owner", takeMessage{}); code == "" || !a.take.blocked() {
				t.Fatal("the reconnect went through, or opened the phone", code)
			}
			eventually(t, "Android never knew the last viewer again", func() bool {
				mu.Lock()
				defer mu.Unlock()
				return viewer == view.Session
			})
			view.idle = a.take.idle // as its timer does
			_, code := a.takeOperation(t.Context(), "release", "owner", view)
			if code != "" || a.take.blocked() {
				t.Fatalf("no return after five minutes: %q", code)
			}
		})
	}
}

// The five minutes can end before Android knows the last viewer again: it took the reconnect, whose answer got lost, and
// was then out of reach.
func TestTakeIdleReturnComesBeforeTheReconnectIsUndone(t *testing.T) {
	for _, unreachable := range []int{1, 2} { // tries to undo it that fail
		var mu sync.Mutex
		var viewer string
		begins := 0
		a := takeTestApp(t, func(req bridgeRequest) any {
			mu.Lock()
			defer mu.Unlock()
			session, _ := req.Params["session"].(string)
			switch req.Action {
			case "take_begin":
				begins++
				if begins > 2 && begins <= 2+unreachable {
					return map[string]string{"error_code": "busy"}
				}
				viewer = session
				if begins == 2 {
					return map[string]any{}
				}
			case "take_idle_end":
				if session != viewer {
					return map[string]string{"outcome": "not_sent", "error_code": "owner_control"}
				}
				return map[string]bool{"ok": true}
			}
			return nil
		})
		view := takeClaim(t, a, "")
		takeDo(t, a, "disconnect", view, "")
		if _, code := a.takeOperation(t.Context(), "claim", "owner", takeMessage{}); code == "" || !a.take.blocked() {
			t.Fatal("the reconnect went through, or opened the phone", code)
		}
		a.take.mu.Lock()
		a.take.idle.timer.Reset(0)
		a.take.mu.Unlock()
		eventually(t, "the agents stay out after the five minutes", func() bool { return !a.take.blocked() })
	}
}

// Tries to undo it come further and further apart, up to half a minute, and for as long Android takes a return that is due.
// One that is due does not wait for the next of them.
func TestTakeIdleReturnDoesNotWaitOutItsLimit(t *testing.T) {
	var mu sync.Mutex
	var viewer string
	begins, returns, away := 0, 0, true
	a := takeTestApp(t, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		session, _ := req.Params["session"].(string)
		switch req.Action {
		case "take_begin":
			if begins++; begins > 2 && away {
				return map[string]string{"error_code": "busy"}
			}
			viewer = session
			if begins == 2 {
				return map[string]any{}
			}
		case "take_idle_end":
			if session != viewer || int64(req.Params["valid_until_ms"].(float64)) <= time.Now().UnixMilli() {
				return map[string]string{"outcome": "not_sent", "error_code": "owner_control"}
			}
			returns++
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := takeClaim(t, a, "")
	takeDo(t, a, "disconnect", view, "")
	if _, code := a.takeOperation(t.Context(), "claim", "owner", takeMessage{}); code == "" || !a.take.blocked() {
		t.Fatal("the reconnect went through, or opened the phone", code)
	}
	tries := func(n int) func() bool {
		return func() bool {
			mu.Lock()
			defer mu.Unlock()
			return begins == n
		}
	}
	// At once and after 2 seconds; the next one is 4 seconds away.
	eventually(t, "no second try", tries(4))
	mu.Lock()
	away = false
	mu.Unlock()
	a.take.op.Lock()
	a.take.mu.Lock()
	a.take.idle.validUntil = time.Now().Add(2 * time.Second).UnixMilli()
	a.take.idle.timer.Reset(0)
	a.take.mu.Unlock()
	a.take.op.Unlock()
	eventually(t, "the agents stay out after the five minutes", func() bool { return !a.take.blocked() })
	time.Sleep(100 * time.Millisecond)
	mu.Lock()
	defer mu.Unlock()
	if begins != 5 || returns != 1 {
		t.Errorf("%d claims and %d returns, want 5 and one", begins, returns)
	}
}

func TestTakeFailedClaimLeavesOthersAsTheyWere(t *testing.T) {
	for _, name := range []string{"agent_never_drains", "busy", "storage_error"} {
		t.Run(name, func(t *testing.T) {
			a := takeTestApp(t, func(req bridgeRequest) any {
				if req.Action == "take_begin" && name != "agent_never_drains" {
					return map[string]string{"error_code": name}
				}
				return nil
			})
			a.state.Clients["other"] = OAuthClient{ClientID: "other", ClientName: "Other"}
			key := takeLink(t, a)
			other := withCaller(t.Context(), rpcCaller{ClientID: "other", ClientName: "Other", Scope: scopeFull})
			if text, failed := callTool(t, a, other, "phone_lock", map[string]any{"action": "acquire", "ttl_ms": 60000}); failed {
				t.Fatal(text)
			}
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			if name == "agent_never_drains" {
				a.take.enter(a.take.epoch.Load())
				defer a.take.leave()
				ctx, cancel = context.WithTimeout(t.Context(), 50*time.Millisecond)
			}
			defer cancel()
			if _, code := a.takeOperation(ctx, "claim", "owner", takeMessage{Request: key}); code == "" || a.take.blocked() {
				t.Fatal("claimed, or still blocked", code)
			}
			if _, _, held := a.lease.acquire(rpcCaller{ClientID: "agent", ClientName: "Pickle"}, "phone_click", screenControl); held == nil || held.OwnerID != "other" {
				t.Fatal("the lock of the other agent is gone")
			}
		})
	}
}

func TestTakeClaimThatNeverReachedAndroidIsUndone(t *testing.T) {
	for _, want := range []string{"bridge_unreachable", "disconnected", "unauthorized"} {
		t.Run(want, func(t *testing.T) {
			a := takeTestApp(t, nil)
			silent, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer silent.Close()
			a.localRPCURL = "http://" + silent.Addr().String() + "/"
			ctx, cancel := context.WithTimeout(t.Context(), 300*time.Millisecond)
			defer cancel()
			switch want {
			case "bridge_unreachable":
				silent.Close()
			case "unauthorized":
				time.AfterFunc(100*time.Millisecond, func() { a.endOwnerSessions("owner") })
			}
			if _, code := a.takeOperation(ctx, "claim", "owner", takeMessage{}); code != want || a.take.blocked() {
				t.Fatalf("code %q, blocked %v", code, a.take.blocked())
			}
		})
	}
}

// eventually waits for what a timer of the server does.
func eventually(t *testing.T, what string, done func() bool) {
	t.Helper()
	for end := time.Now().Add(10 * time.Second); !done(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal(what)
		}
	}
}

// A call of an agent, such as phone_read_list, can go on in Android after its
// client was told of the owner. Android waits for it before it hands over the
// phone, and the claim must not give up first: neither would know then.
func TestTakeClaimEndsInAndroidFirst(t *testing.T) {
	reading := make(chan struct{}) // never ends here
	var ends atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "take_begin":
			select {
			case <-reading:
			case <-t.Context().Done():
			case <-time.After(time.Duration(req.DeadlineMs) * time.Millisecond):
			}
			return map[string]string{"error_code": "busy"}
		case "take_end":
			ends.Add(1)
			return map[string]string{"error_code": "busy"}
		}
		return nil
	})
	key := takeLink(t, a)
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	if _, code := a.takeOperation(ctx, "claim", "owner", takeMessage{Request: key}); code != "busy" {
		t.Errorf("the claim did not wait for Android: %q", code)
	}
	if a.take.blocked() || ends.Load() != 0 {
		t.Fatalf("blocked %v, Android was told to return %d times", a.take.blocked(), ends.Load())
	}
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine {
		t.Fatal("the agent that asked has no lease")
	}
}

// Nobody has the phone after a claim that failed, and no timer runs. So the
// server asks Android until it knows that it does not keep agents out either.
func TestTakeClaimIsUndoneOnceAndroidAnswers(t *testing.T) {
	for _, name := range []string{"alone", "second_claim_busy", "pause", "second_claim"} {
		t.Run(name, func(t *testing.T) {
			var begins, ends atomic.Int32
			var android atomic.Bool // blocked there
			a := takeTestApp(t, func(req bridgeRequest) any {
				switch req.Action {
				case "take_begin":
					if begins.Add(1) > 1 && name != "second_claim" {
						return map[string]string{"error_code": "busy"}
					}
					android.Store(true)
					if begins.Load() == 1 {
						return map[string]any{} // the answer is lost
					}
				case "take_end":
					if ends.Add(1) == 1 {
						return map[string]string{"error_code": "busy"}
					}
					android.Store(false)
				}
				return nil
			})
			takeDo(t, a, "claim", takeMessage{}, "bridge_bad_response")
			if !a.take.blocked() {
				t.Fatal("open while Android may be blocked")
			}
			switch name {
			case "second_claim_busy":
				// This one did not reach Android, but the one before it did.
				takeDo(t, a, "claim", takeMessage{}, "busy")
				if !a.take.blocked() {
					t.Fatal("open while Android may be blocked")
				}
			case "second_claim", "pause":
				if name == "pause" {
					a.setPaused(true)
					a.setPaused(false)
				} else {
					takeClaim(t, a, "")
				}
				time.Sleep(takeUndoAgain + 500*time.Millisecond)
				if !a.take.blocked() || ends.Load() != 1 {
					t.Fatal("the phone of the owner, or of a pause, was given to the agents")
				}
				return
			}
			eventually(t, "agents are kept out for good", func() bool { return !a.take.blocked() })
			if android.Load() {
				t.Fatal("open while Android is blocked")
			}
		})
	}
}

// The owner confirms the return and closes the page. Android has the phone
// back then, and the barrier here has to open with it.
func TestTakeReturnOutlivesItsPage(t *testing.T) {
	for _, name := range []string{"request_ends", "page_says_goodbye", "during_a_capture", "pause", "signed_out"} {
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			capturing := make(chan struct{})
			var a *App
			var view takeMessage
			a = takeTestApp(t, func(req bridgeRequest) any {
				switch req.Action {
				case "take_frame":
					close(capturing)
					time.Sleep(300 * time.Millisecond)
				case "take_end":
					switch name {
					case "request_ends":
						cancel()
					case "page_says_goodbye":
						_, _ = a.takeOperation(t.Context(), "disconnect", "owner", view)
					case "pause":
						a.setPaused(true)
						a.setPaused(false)
					case "signed_out":
						a.endOwnerSessions("owner")
					}
					time.Sleep(50 * time.Millisecond)
				}
				return nil
			})
			view = takeClaim(t, a, takeLink(t, a))
			if name == "during_a_capture" {
				go a.takeOperation(t.Context(), "frame", "owner", view)
				<-capturing
				time.AfterFunc(50*time.Millisecond, func() {
					cancel()
					_, _ = a.takeOperation(t.Context(), "disconnect", "owner", view)
				})
			}
			_, code := a.takeOperation(ctx, "release", "owner", view)
			if name == "pause" || name == "signed_out" {
				if code == "" || !a.take.blocked() {
					t.Fatalf("code %q: a pause or a sign-out must win", code)
				}
				return
			}
			if code != "" || a.take.blocked() || a.take.idle != nil {
				t.Fatalf("code %q, blocked %v", code, a.take.blocked())
			}
			if s := a.lease.snapshot("agent"); s == nil || !*s.Mine {
				t.Fatal("the agent that asked has no lease")
			}
		})
	}
}

func TestTakeIdleAfterDisconnect(t *testing.T) {
	calls := make(chan string, 1)
	var claims atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_begin" && claims.Add(1) == 2 {
			return map[string]string{"error_code": "busy"}
		}
		if req.Action == "take_idle_end" {
			if req.Params["valid_until_ms"].(float64) <= float64(time.Now().UnixMilli()) {
				t.Error("expired Home request")
			}
			calls <- req.Params["session"].(string)
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := takeClaim(t, a, "")
	first := a.take.idle
	takeDo(t, a, "heartbeat", view, "")
	takeDo(t, a, "frame", view, "")
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 1, Action: "home"}, "stale_screenshot")
	if first == nil || takeIdleLimit != 5*time.Minute || a.take.idle != first {
		t.Fatal("only successful input should renew the five-minute timer")
	}
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 2, Action: "tap", ScreenshotID: "current"}, "")
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "claim", takeMessage{}, "busy")
	view.idle = first
	takeDo(t, a, "release", view, "disconnected")
	if len(calls) != 0 || a.take.idle == nil {
		t.Fatal("stale timer fired or failed reconnect cancelled return")
	}
	a.take.idle.timer.Reset(time.Millisecond)
	select {
	case session := <-calls:
		if session != view.Session {
			t.Fatal("wrong viewer")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no idle return")
	}
	a.take.op.Lock()
	defer a.take.op.Unlock()
	if a.take.blocked() || a.take.idle != nil {
		t.Fatal("control not returned")
	}
}

func TestTakeIdleCannotReopenAccess(t *testing.T) {
	for _, cause := range []string{"reconnect", "pause", "revoked", "pause_during_return", "expired", "home_failed", "response_lost", "save_failed"} {
		t.Run(cause, func(t *testing.T) {
			var a *App
			a = takeTestApp(t, func(req bridgeRequest) any {
				if req.Action != "take_idle_end" {
					return nil
				}
				switch cause {
				case "home_failed":
					return map[string]string{"error_code": "device_locked"}
				case "response_lost":
					return map[string]any{}
				case "pause_during_return":
					a.setPaused(true)
					a.setPaused(false)
				case "expired":
					a.endOwnerSessions("owner")
				case "save_failed":
					a.mu.Lock()
					a.stateReadOnly = true
					a.mu.Unlock()
				default:
					t.Error("cancelled timer reached Android")
				}
				return map[string]bool{"ok": true}
			})
			view := takeClaim(t, a, "")
			old := a.take.idle
			switch cause {
			case "reconnect":
				takeDo(t, a, "disconnect", view, "")
				takeClaim(t, a, "")
			case "pause":
				a.setPaused(true)
				a.setPaused(false)
			case "revoked":
				a.revokeAll()
			}
			view.idle = old
			if _, code := a.takeOperation(t.Context(), "release", "owner", view); code == "" || !a.take.blocked() || a.take.idle == old {
				t.Fatal("unconfirmed return or stale timer")
			}
		})
	}
}

// The phone stays closed to agents when Android opens it after the server gave
// up. So Android hears by when it has to be done, which leaves it its ten
// seconds for Home and what comes before them.
func TestTakeIdleReturnEndsInAndroidFirst(t *testing.T) {
	var budget atomic.Int64
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != "take_idle_end" {
			return nil
		}
		if budget.Swap(int64(req.DeadlineMs)) == 0 {
			select {
			case <-time.After(time.Duration(req.DeadlineMs-100) * time.Millisecond): // the launcher hung that long
			case <-time.After(3 * time.Second):
			}
		}
		return map[string]bool{"ok": true}
	})
	for _, limit := range []time.Duration{2 * time.Second, 0} {
		view := takeClaim(t, a, "")
		view.idle = a.take.idle // as its timer does
		ctx, cancel := context.WithCancel(t.Context())
		if limit > 0 {
			ctx, cancel = context.WithTimeout(t.Context(), limit)
		}
		_, code := a.takeOperation(ctx, "release", "owner", view)
		cancel()
		if code != "" || a.take.blocked() {
			t.Fatalf("limit %v: Android is open, and the server says %q", limit, code)
		}
	}
	if got := budget.Load(); got != phoneBudgetMs {
		t.Fatalf("Android has %d ms, not all of its time", got)
	}
}

// Every change of hands has a place in the order they were asked for. A claim
// that was given up can get its turn in Android after what undid it.
func TestTakeLateClaimIsToldFromTheReturnThatFollows(t *testing.T) {
	for _, name := range []string{"first_claim", "reconnect"} {
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			var mu sync.Mutex
			var newest float64
			var viewer string
			blocked := false
			handle := func(req bridgeRequest) any { // as TakeControl.java does it
				mu.Lock()
				defer mu.Unlock()
				order, _ := req.Params["order"].(float64)
				if order > 0 && order <= newest {
					return map[string]string{"outcome": "not_sent", "error_code": "owner_control"}
				}
				newest = max(newest, order)
				viewer, _ = req.Params["session"].(string)
				blocked = req.Action == "take_begin"
				return map[string]bool{"ok": true}
			}
			begins := 0
			lost := 1
			if name == "reconnect" {
				lost = 2
			}
			undone, late := make(chan struct{}), make(chan struct{})
			a := takeTestApp(t, func(req bridgeRequest) any {
				if req.Action == "take_begin" {
					mu.Lock()
					begins++
					n := begins
					mu.Unlock()
					if n == lost {
						cancel() // the tab is closed
						<-undone
						defer close(late)
						return handle(req)
					}
				}
				if req.Action == "take_begin" || req.Action == "take_end" {
					defer func() {
						if ctx.Err() != nil {
							close(undone)
						}
					}()
					return handle(req)
				}
				return nil
			})
			want := ""
			if name == "reconnect" {
				view := takeClaim(t, a, "")
				want = view.Session
				takeDo(t, a, "disconnect", view, "")
			}
			if _, code := a.takeOperation(ctx, "claim", "owner", takeMessage{}); code == "" {
				t.Fatal("claimed")
			}
			select {
			case <-late:
			case <-time.After(5 * time.Second):
				t.Fatal("the claim was not undone")
			}
			mu.Lock()
			defer mu.Unlock()
			if blocked != a.take.blocked() || viewer != want {
				t.Fatalf("Android blocks agents: %v, the server: %v; the last viewer is known: %v", blocked, a.take.blocked(), viewer == want)
			}
		})
	}
}

// The phone can still list a client that is long gone here. To revoke it takes
// the phone from nobody, and Android goes by this answer.
func TestTakeRevokingAnUnknownClientChangesNothing(t *testing.T) {
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_idle_end" {
			return map[string]bool{"ok": true}
		}
		return nil
	})
	ctl := newControlServer(t, a)
	revoke := func(client string) int {
		status, _ := control(t, ctl, "secret", "POST", "/control/revoke", `{"client_id":"`+client+`"}`)
		return status
	}
	view := takeClaim(t, a, "")
	if code := revoke("gone"); code != http.StatusNotFound {
		t.Fatalf("status %d", code)
	}
	takeDo(t, a, "frame", view, "")
	view.idle = a.take.idle // as its timer does
	takeDo(t, a, "release", view, "")
	view = takeClaim(t, a, "")
	if code := revoke("agent"); code != http.StatusOK || a.take.idle != nil || !a.take.blocked() {
		t.Fatalf("status %d, a revocation has to end the viewer and its timer", code)
	}
	takeDo(t, a, "frame", view, "disconnected")
}
