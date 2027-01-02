package main

import (
	"bufio"
	"context"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// darkPhone is dark until somebody wakes it, and may want a PIN then.
func darkPhone(t *testing.T, pin bool, wakes *atomic.Int32) *App {
	return takeTestApp(t, func(q bridgeRequest) any {
		switch q.Action {
		case "take_frame":
			if pin || wakes.Load() == 0 {
				return map[string]any{"outcome": "not_sent", "error_code": "screen_off", "credential_required": pin}
			}
		case "take_wake":
			if pin {
				return map[string]any{"outcome": "not_sent", "error_code": "device_locked", "credential_required": true}
			}
			wakes.Add(1)
			return map[string]bool{"ok": true}
		}
		return nil
	})
}

func TestWakeIsForTheViewerInControlOnly(t *testing.T) {
	var wakes atomic.Int32
	a := darkPhone(t, false, &wakes)
	takeDo(t, a, "wake", takeMessage{}, "disconnected")
	takeDo(t, a, "wake", takeMessage{Session: "guessed"}, "disconnected")
	view := takeClaim(t, a, "")
	takeDo(t, a, "wake", takeMessage{}, "disconnected")
	takeDo(t, a, "wake", takeMessage{Session: "guessed"}, "disconnected")
	for owner, want := range map[string]string{"second": "disconnected", "stranger": "unauthorized"} {
		if _, code := a.takeOperation(t.Context(), "wake", owner, view); code != want {
			t.Errorf("%s: %q, want %q", owner, code, want)
		}
	}
	a.setPaused(true)
	if _, code := a.takeOperation(t.Context(), "wake", "owner", view); code == "" {
		t.Error("it woke a paused phone")
	}
	a.setPaused(false)
	lost := takeClaim(t, a, "")
	takeDo(t, a, "disconnect", lost, "")
	takeDo(t, a, "wake", lost, "disconnected")
	if n := wakes.Load(); n != 0 {
		t.Fatalf("the phone was woken %d times", n)
	}
}

func TestWakeShowsThePhoneAtOnceAndCountsAsAnInput(t *testing.T) {
	var wakes atomic.Int32
	a := darkPhone(t, false, &wakes)
	view, post := takeBrowser(t, a)
	lines := bufio.NewScanner(post("stream", view, 200).Body)
	read := func() (m map[string]any) {
		t.Helper()
		if !lines.Scan() || json.Unmarshal(lines.Bytes(), &m) != nil {
			t.Fatalf("no record: %q %v", lines.Text(), lines.Err())
		}
		return m
	}
	// The browser offers its button only where that can help.
	if m := read(); m["error"] != "screen_off" || m["credential_required"] != false {
		t.Fatal(m)
	}
	idle := func() *takeIdle {
		a.take.mu.Lock()
		defer a.take.mu.Unlock()
		return a.take.idle
	}
	before := idle()
	post("wake", view, 200)
	woken := time.Now()
	m := read()
	for m["error"] != nil {
		m = read()
	}
	// Its own next look is a second away.
	if took := time.Since(woken); m["screenshot_id"] == nil || took > 500*time.Millisecond {
		t.Fatal(took, m)
	}
	if idle() == before {
		t.Error("the time without an input went on")
	}
	if wakes.Load() != 1 {
		t.Errorf("woken %d times", wakes.Load())
	}
}

func TestWakeSaysThatOnlyAPINHelps(t *testing.T) {
	var wakes atomic.Int32
	a := darkPhone(t, true, &wakes)
	w := httptest.NewRecorder()
	a.issueOwnerSession(w, httptest.NewRequest("POST", a.publicBase, nil), "test")
	cookie := ownerCookie(w.Result())
	var view takeMessage
	for _, step := range []struct{ op, want string }{{"claim", ""}, {"frame", "screen_off"}, {"wake", "device_locked"}} {
		body, _ := json.Marshal(view)
		r := httptest.NewRequest("POST", a.publicBase+"/take/api/"+step.op, strings.NewReader(string(body)))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.AddCookie(cookie)
		rec := httptest.NewRecorder()
		a.ServeHTTP(rec, r)
		if step.want == "" {
			if json.Unmarshal(rec.Body.Bytes(), &view) != nil || view.Session == "" {
				t.Fatal(rec.Code, rec.Body)
			}
			continue
		}
		var m map[string]any
		if json.Unmarshal(rec.Body.Bytes(), &m) != nil || rec.Code != 409 || m["error"] != step.want || m["credential_required"] != true {
			t.Errorf("%s: %d %s", step.op, rec.Code, rec.Body)
		}
	}
}

// Android must not open the lock screen once nobody here waits for that any more.
func TestWakeEndsInAndroidFirst(t *testing.T) {
	var budget atomic.Int64
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action != "take_wake" {
			return nil
		}
		budget.Store(int64(q.DeadlineMs))
		return map[string]string{"outcome": "not_sent", "error_code": "wake_failed"}
	})
	view := takeClaim(t, a, "")
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	if data, code := a.takeOperation(ctx, "wake", "owner", view); code != "wake_failed" || data != nil {
		t.Fatal(data, code)
	}
	if got := time.Duration(budget.Load()) * time.Millisecond; got <= 0 || got > 3*time.Second-takeAnswerRoom {
		t.Fatalf("Android has %v", got)
	}
}

// A claim that only makes up for a failed one is made with nobody at the page.
func TestOnlyAClaimOfTheOwnerMayWakeThePhone(t *testing.T) {
	var dark []bool
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action != "take_begin" {
			return nil
		}
		keep, _ := q.Params["keep_dark"].(bool)
		dark = append(dark, keep)
		if len(dark) == 2 {
			return map[string]any{} // the answer got lost
		}
		return nil
	})
	view := takeClaim(t, a, "")
	takeDo(t, a, "disconnect", view, "")
	if _, code := a.takeOperation(t.Context(), "claim", "owner", takeMessage{}); code == "" {
		t.Fatal("the claim went through")
	}
	if len(dark) != 3 || dark[0] || dark[1] || !dark[2] {
		t.Fatalf("keep_dark: %v", dark)
	}
}
