package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

// signOut has the browser with cookie sign out, and returns the answer and the cookie it sets.
func (w *watchTest) signOut(t *testing.T, cookie *http.Cookie, want int) (map[string]any, *http.Cookie) {
	t.Helper()
	req, _ := http.NewRequest("POST", w.srv.URL+"/take/api/signout", strings.NewReader("{}"))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", w.srv.URL)
	if cookie != nil {
		req.AddCookie(cookie)
	}
	resp, err := w.srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || resp.StatusCode != want {
		t.Fatalf("%s %v %v, want %d", resp.Status, out, err, want)
	}
	return out, ownerCookie(resp)
}

func (w *watchTest) storedSessions(t *testing.T) map[string]OwnerSessionRecord {
	t.Helper()
	raw, err := os.ReadFile(w.statePath)
	var st PersistedState
	if err != nil || json.Unmarshal(raw, &st) != nil {
		t.Fatal(err)
	}
	return st.OwnerSessions
}

func TestSignOutEndsOneBrowserOnly(t *testing.T) {
	w := newWatchTest(t)
	first := w.cookie
	w.signIn()
	second := w.cookie
	w.phone.moving.Store(true)

	// A watch of another browser goes on.
	body := w.watch(t, watchVideo, 200)
	readTakeBinary(t, body)
	out, cookie := w.signOut(t, first, 200)
	if out["ok"] != true || out["held"] != false || cookie == nil || cookie.MaxAge >= 0 || cookie.Value != "" {
		t.Fatalf("%v %v", out, cookie)
	}
	readTakeBinary(t, body)
	if s := w.storedSessions(t); len(s) != 3 || s[tokenHash(first.Value)].ExpiresAt != 0 {
		t.Fatalf("stored: %v", s)
	}
	w.signOut(t, first, 401)

	// Its own ends at once, and so does what waits for the phone.
	w.signOut(t, second, 200)
	if got := readWatchEnd(t, body); got != "unauthorized" {
		t.Fatalf("the watch ended with %q", got)
	}
	w.watch(t, watchVideo, 401)
}

func TestSignOutNeedsTheOwnersOwnPage(t *testing.T) {
	w := newWatchTest(t)
	w.signOut(t, nil, 401)
	for name, change := range map[string]func(*http.Request){
		"another site": func(r *http.Request) { r.Header.Set("Origin", "https://elsewhere.example.com") },
		"no origin":    func(r *http.Request) { r.Header.Del("Origin") },
		"a form":       func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") },
		"a link":       func(r *http.Request) { r.Method = "GET" },
	} {
		r := httptest.NewRequest("POST", w.srv.URL+"/take/api/signout", strings.NewReader("{}"))
		r.Header.Set("Origin", w.srv.URL)
		r.Header.Set("Content-Type", "application/json")
		r.AddCookie(w.cookie)
		change(r)
		rec := httptest.NewRecorder()
		w.ServeHTTP(rec, r)
		if rec.Code != 403 || w.ownerSession(r) == "" {
			t.Errorf("%s: %d", name, rec.Code)
		}
	}
	// It takes access away, so a pause does not stand in its way.
	w.setPaused(true)
	w.signOut(t, w.cookie, 200)
}

// Signing out in control ends the viewer. It is no return: the screen is as the owner left it, and agents must not see
// it, not even five minutes later.
func TestSignOutInControlKeepsAgentsOut(t *testing.T) {
	for _, lost := range []bool{false, true} {
		a := takeTestApp(t, func(q bridgeRequest) any {
			if q.Action == "take_end" || q.Action == "take_idle_end" {
				t.Errorf("%s: the phone was given back", q.Action)
			}
			return nil
		})
		view := takeClaim(t, a, "")
		if lost {
			takeDo(t, a, "disconnect", view, "")
		}
		timer := a.take.idle
		held, code := a.signOutOwner("owner")
		if !held || code != "" || !a.take.blocked() || a.take.viewer != "" || a.take.idle != nil {
			t.Fatalf("held %v, code %q, take %v", held, code, a.take.blocked())
		}
		for _, op := range []string{"frame", "input", "release", "heartbeat", "status", "claim"} {
			takeDo(t, a, op, view, "unauthorized")
		}
		// The timer may have gone off already when it was stopped.
		late := view
		late.idle = timer
		if _, code := a.takeOperation(t.Context(), "release", "owner", late); code == "" || !a.take.blocked() {
			t.Fatalf("the timer gave the phone back: %q", code)
		}
		if text, _ := callTool(t, a, asAgent("agent"), "phone_get_tree", nil); decode(t, text)["error_code"] != "owner_control" {
			t.Fatalf("an agent got in: %s", text)
		}
	}
}

// After signing out in control the owner comes back from any browser, and returns the phone from there.
func TestAnotherSignInReturnsThePhoneAfterSigningOut(t *testing.T) {
	a := takeTestApp(t, nil)
	takeClaim(t, a, "")
	if held, code := a.signOutOwner("owner"); !held || code != "" {
		t.Fatal(held, code)
	}
	m, code := a.takeOperation(t.Context(), "claim", "second", takeMessage{})
	if code != "" {
		t.Fatal(code)
	}
	view := takeMessage{Session: m.(map[string]string)["session"]}
	if _, code := a.takeOperation(t.Context(), "release", "second", view); code != "" || a.take.blocked() {
		t.Fatalf("return: %q", code)
	}
}

func TestSignOutLeavesTheControlOfAnotherBrowser(t *testing.T) {
	a := takeTestApp(t, nil)
	view := takeClaim(t, a, "")
	if held, code := a.signOutOwner("second"); held || code != "" {
		t.Fatalf("held %v, code %q", held, code)
	}
	takeDo(t, a, "heartbeat", view, "")
	takeDo(t, a, "frame", view, "")
	if a.take.idle == nil {
		t.Fatal("the return by itself is gone")
	}
	takeDo(t, a, "release", view, "")
}

// The owner signs out while Android is already taking the phone back. Nobody here can confirm that return any more.
func TestSignOutDuringAReturnKeepsAgentsOut(t *testing.T) {
	var a *App
	a = takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "take_idle_end" {
			a.signOutOwner("owner")
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := takeClaim(t, a, "")
	view.idle = a.take.idle
	if _, code := a.takeOperation(context.Background(), "release", "owner", view); code != "unauthorized" || !a.take.blocked() {
		t.Fatalf("code %q, blocked %v", code, a.take.blocked())
	}
}

// The owner signs out while the phone is being handed over. What the page says about the agents has to stay true.
func TestSignOutDuringAClaimKeepsAgentsOut(t *testing.T) {
	var a *App
	held := make(chan bool, 1)
	a = takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "take_begin" {
			h, _ := a.signOutOwner("owner")
			held <- h
			return map[string]bool{"ok": true}
		}
		return nil
	})
	_, code := a.takeOperation(t.Context(), "claim", "owner", takeMessage{})
	if h := <-held; code != "unauthorized" || !h || !a.take.blocked() {
		t.Fatalf("code %q, held %v, blocked %v", code, h, a.take.blocked())
	}
}

// Another browser's turn ends while this one signs out. Nobody may read that agents still wait.
func TestSignOutPromisesNothingForTheTurnOfAnother(t *testing.T) {
	var a *App
	held, turn := true, "take_idle_end"
	a = takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == turn {
			held, _ = a.signOutOwner("second")
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := takeClaim(t, a, "")
	view.idle = a.take.idle // as its timer does
	if _, code := a.takeOperation(t.Context(), "release", "owner", view); code != "" || held || a.take.blocked() {
		t.Fatalf("code %q, held %v, blocked %v", code, held, a.take.blocked())
	}
	// A request that is over stands in nobody's way.
	a.state.OwnerSessions["second"] = a.state.OwnerSessions["owner"]
	takeClaim(t, a, "")
	if held, code := a.signOutOwner("owner"); !held || code != "" || a.take.acting != "" {
		t.Fatalf("held %v, code %q", held, code)
	}
}

// turnOnPhone is Android's side of a change of hands: who the viewer is there, and whether agents are kept out.
type turnOnPhone struct {
	viewer  string
	blocked bool
	before  func(action string) any // an answer that comes instead
	after   func(action string)
}

func (p *turnOnPhone) answer(q bridgeRequest) any {
	if p.before != nil {
		if out := p.before(q.Action); out != nil {
			return out
		}
	}
	session, _ := q.Params["session"].(string)
	switch q.Action {
	case "take_begin":
		p.viewer, p.blocked = session, true
	case "take_idle_end":
		if p.blocked && p.viewer != session {
			return map[string]any{"ok": false, "error_code": "owner_control"}
		}
		p.viewer, p.blocked = "", false
	case "take_end":
		p.viewer, p.blocked = "", false
	default:
		return nil
	}
	if p.after != nil {
		p.after(q.Action)
	}
	return map[string]bool{"ok": true}
}

// One browser lost its connection in control, and its timer will return the phone. Another one takes the turn up, and
// signs out before it has it. The timer has to work as if nobody had tried.
func TestSignOutWhileTakingUpATurnLeavesItsReturn(t *testing.T) {
	phone := &turnOnPhone{}
	a := takeTestApp(t, phone.answer)
	view := takeClaim(t, a, "")
	takeDo(t, a, "disconnect", view, "")
	timer, held := a.take.idle, make(chan bool, 1)
	phone.after = func(action string) {
		phone.after = nil
		h, _ := a.signOutOwner("second")
		held <- h
	}
	_, code := a.takeOperation(t.Context(), "claim", "second", takeMessage{})
	if code != "unauthorized" {
		t.Fatalf("claim %q", code)
	}
	// Signing out ends the claim, which then does not wait for the phone's answer. So signing out can still be under way
	// in the phone's goroutine here.
	if <-held {
		t.Fatal("the page says that agents stay out, though the timer returns the phone")
	}
	if a.take.idle != timer || timer.unknown || phone.viewer != view.Session {
		t.Fatalf("Android has viewer %q, want %q back", phone.viewer, view.Session)
	}
	view.idle = timer // as it does when the time is up
	if _, code := a.takeOperation(t.Context(), "release", "owner", view); code != "" || a.take.blocked() || phone.blocked {
		t.Fatalf("the return by itself: %q, blocked %v", code, a.take.blocked())
	}
}

// The browser whose timer would return the phone signs out while another one takes the turn up. If that fails, nobody is
// left who returns it, and the page has to say so. If a new claim fails, it is undone, and there is nothing to say.
func TestSignOutSaysWhatAFailingClaimOfAnotherLeaves(t *testing.T) {
	for _, turn := range []bool{true, false} {
		phone := &turnOnPhone{}
		a := takeTestApp(t, phone.answer)
		if turn {
			takeDo(t, a, "disconnect", takeClaim(t, a, ""), "")
		}
		var held bool
		phone.before = func(action string) any {
			if action != "take_begin" {
				return nil
			}
			held, _ = a.signOutOwner("owner")
			return map[string]any{"ok": false, "error_code": "busy"}
		}
		if _, code := a.takeOperation(t.Context(), "claim", "second", takeMessage{}); code != "busy" {
			t.Fatalf("claim: %q", code)
		}
		if held != turn || a.take.blocked() != turn {
			t.Fatalf("a turn to take up %v: held %v, blocked %v", turn, held, a.take.blocked())
		}
	}
}

// What was not stored would be undone by a restart, so the owner must not read that the browser is signed out.
func TestSignOutThatCannotBeStoredChangesNothing(t *testing.T) {
	w := newWatchTest(t)
	w.phone.moving.Store(true)
	body := w.watch(t, watchVideo, 200)
	readTakeBinary(t, body)
	w.mu.Lock()
	w.stateReadOnly = true
	w.mu.Unlock()
	out, cookie := w.signOut(t, w.cookie, 500)
	if out["error"] != "save_failed" || out["ok"] != nil || cookie != nil {
		t.Fatalf("%v %v", out, cookie)
	}
	readTakeBinary(t, body) // still signed in, so it goes on
	w.mu.Lock()
	w.stateReadOnly = false
	w.mu.Unlock()
	w.signOut(t, w.cookie, 200)
	if got := readWatchEnd(t, body); got != "unauthorized" {
		t.Fatalf("the watch ended with %q", got)
	}

	a := takeTestApp(t, nil)
	view := takeClaim(t, a, "")
	a.stateReadOnly = true
	if held, code := a.signOutOwner("owner"); held || code != "save_failed" {
		t.Fatal(held, code)
	}
	takeDo(t, a, "frame", view, "")
	if a.take.idle == nil {
		t.Fatal("the return by itself is gone")
	}
}
