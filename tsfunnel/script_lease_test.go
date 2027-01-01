package main

import (
	"fmt"
	"net/http/httptest"
	"net/url"
	"slices"
	"strings"
	"testing"
	"time"
)

const scriptReply = `replyNotification({reply_key: "k~1", message: "OK"})`

// newLeaseApp is a split phone with one notification and a reply that the app takes in the background. during looks at the
// phone while it answers a step.
func newLeaseApp(t *testing.T, during func(req bridgeRequest)) (*App, *scriptBridge, *fakeClock) {
	app, b, clock := newSplitApp(t, func(req bridgeRequest) any {
		if during != nil {
			during(req)
		}
		switch req.Action {
		case "get_notifications":
			return map[string]any{"count": 1, "notifications": []any{map[string]any{"reply_key": "k~1"}}}
		case "list_apps":
			return map[string]any{"apps": []any{}}
		case "notification_action":
			if (req.Params["action"] == "open" || req.Params["button"] == "Track") && req.LeaseTTLMs == 0 {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "needs_screen", "error": "This button opens an app."}
			}
			return map[string]any{"outcome": outcomeSent}
		case "get_pixels":
			return map[string]any{"colors": []any{map[string]any{"hex": "#000000", "r": 0, "g": 0, "b": 0}}}
		}
		return nil
	})
	app.backgroundReplies = true
	return app, b, clock
}

func script(code string) map[string]any { return map[string]any{"code": code} }

// failedScript runs a script that has to end with this error.
func failedScript(t *testing.T, app *App, args map[string]any, code string) map[string]any {
	t.Helper()
	text, isErr := callTool(t, app, ctxAlpha, "phone_script", args)
	m := decode(t, text)
	if !isErr || m["error_code"] != code {
		t.Fatalf("%v = %s, want %s", args, text, code)
	}
	return m
}

func TestScriptThatNeedsNoScreenRunsBesideAnotherClient(t *testing.T) {
	for _, code := range []string{
		`apps("Shop")`, `notifications()`, scriptReply, `status()`, `sleep(1); log("x"); output("k", 1)`,
		`globalAction("wake")`, `notificationAction({notification_key: "k~1", action: "dismiss"})`,
	} {
		for _, window := range []any{nil, "left"} {
			app, _, _ := newLeaseApp(t, func(req bridgeRequest) {
				if req.LeaseTTLMs != 0 {
					t.Errorf("%s: %s came with a hold of %d ms", code, req.Action, req.LeaseTTLMs)
				}
			})
			mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire"})
			args := script(code + `; return "done"`)
			if window != nil {
				args["window"] = window
			}
			if out := mustCall(t, app, ctxAlpha, "phone_script", args); out["result"] != "done" {
				t.Errorf("%s = %v", code, out)
			}
			if h := held(app, "client_a"); h != "" {
				t.Errorf("after %s it holds %q", code, h)
			}
		}
	}
}

// Every other function of a script waits for the client that has the screen. None of them reaches the phone.
func TestEveryScreenStepOfAScriptNeedsTheScreen(t *testing.T) {
	app, b, _ := newLeaseApp(t, nil)
	mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire"})
	for _, step := range []string{
		`read()`, `find("OK")`, `readField("OK")`, `exists("OK")`, `wait("OK")`, `waitGone("OK")`, `pixel(1, 2)`, `pixels({points: [{x: 1, y: 2}]})`,
		`matchPixel(1, 2, "#FFFFFF")`, `waitPixel(1, 2, "#FFFFFF")`, `ocr()`, `click("OK")`, `type("x")`, `scroll("down")`,
		`drag({x1: 1, y1: 2, x2: 3, y2: 4})`, `pinch(2)`, `key("enter")`, `dismissAd()`, `readList()`, `globalAction("home")`, `globalAction("back")`,
		`globalAction("lock")`, `blackScreen("on")`, `openApp("Shop")`, `openUrl("https://example.com")`,
		`notificationAction({notification_key: "k~1", action: "open"})`, `notificationAction({notification_key: "k~1", action: "button", button: "Archive"})`,
	} {
		// A script cannot go on without the screen, so it is no use to catch this.
		out := failedScript(t, app, script(`try { `+step+` } catch (e) {} return 1`), "busy")
		if out["outcome"] != outcomeNotSent || out["busy_by"] != "Beta" || out["retry_after_ms"] != float64(120_000) || out["hint"] == nil {
			t.Errorf("%s = %v", step, out)
		}
	}
	if sent := b.list(); len(sent) != 0 {
		t.Errorf("reached the phone: %v", sent)
	}
}

func TestScriptKeepsTheScreenFromItsFirstStepThatNeedsIt(t *testing.T) {
	var app *App
	var b *scriptBridge
	var seen []string
	other := map[string]any{"text": "B"}
	app, b, _ = newLeaseApp(t, func(req bridgeRequest) {
		if req.CallerID != "client_a" {
			return
		}
		seen = append(seen, fmt.Sprint(req.Action, " ", req.LeaseTTLMs))
		if b.count("find") == 0 {
			mustCall(t, app, ctxBeta, "phone_click", other)
			mustCall(t, app, ctxBeta, "phone_release", nil)
		} else {
			mustBeBusy(t, app, ctxBeta, "phone_click", other)
		}
	})
	mustCall(t, app, ctxAlpha, "phone_script", script(`notifications(); apps(); find("OK"); notifications(); `+scriptReply+`; click("OK");`))
	want := []string{"get_notifications 0", "list_apps 0", "find 30000", "get_notifications 30000", "reply_notification 30000", "click 30000"}
	if !slices.Equal(seen, want) {
		t.Errorf("steps %v, want %v", seen, want)
	}
	if h := held(app, "client_a"); h != "screen 30000" {
		t.Errorf("after the script it holds %q", h)
	}
	mustBeBusy(t, app, ctxBeta, "phone_click", other)
}

// What the client held before the run goes on as if there had been none.
func TestScriptThatNeedsNoScreenLeavesALeaseAsItIs(t *testing.T) {
	app, _, clock := newLeaseApp(t, nil)
	mustCall(t, app, ctxAlpha, "phone_click", map[string]any{"text": "A"})
	clock.t = clock.t.Add(5 * time.Second)
	for _, args := range []map[string]any{script(`notifications()`), {"code": `notifications()`, "window": "left"}} {
		mustCall(t, app, ctxAlpha, "phone_script", args)
		if h := held(app, "client_a"); h != "screen 25000" {
			t.Errorf("%v: it holds %q", args, h)
		}
	}
}

func TestScriptTellsWhatItDidBeforeTheScreenWasBusy(t *testing.T) {
	app, b, _ := newLeaseApp(t, nil)
	mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire", "window": "right"})
	for first, outcome := range map[string]string{`notifications()`: outcomeNotSent, scriptReply: outcomeSent} {
		out := failedScript(t, app, script(first+`; output("done", true); click("Next")`), "busy")
		outputs, _ := out["outputs"].(map[string]any)
		if out["outcome"] != outcome || out["ok"] != false || out["calls"] != float64(1) || outputs["done"] != true || out["failed_call"] != "click" ||
			out["busy_by"] != "Beta" || out["busy_scope"] != "window right" || out["retry_after_ms"] != float64(120_000) || out["hint"] == nil {
			t.Errorf("after %s: %v", first, out)
		}
		if repeat := strings.Contains(out["hint"].(string), "Earlier inputs"); repeat != (outcome == outcomeSent) {
			t.Errorf("after %s the hint is %q", first, out["hint"])
		}
	}
	if b.count("click") != 0 || b.count("reply_notification") != 1 {
		t.Errorf("reached the phone: %v", b.list())
	}
	// A script that did nothing yet is refused like any other call.
	if out := failedScript(t, app, script(`output("done", true); click("Next")`), "busy"); out["calls"] != nil || out["ok"] != nil {
		t.Errorf("nothing ran: %v", out)
	}
	if out := failedScript(t, app, map[string]any{"window": "com.hidden", "code": `notifications(); click("Next")`}, "window_not_found"); out["hint"] != "Close the shade." || out["windows"] == nil || out["calls"] != float64(1) {
		t.Errorf("its window is not there: %v", out)
	}
}

// Two agents in a split screen: each script keeps the other one out of its own half, from its first step there on.
func TestScriptsShareASplitScreen(t *testing.T) {
	var app *App
	var b *scriptBridge
	click := func(window string) map[string]any { return map[string]any{"text": "OK", "window": window} }
	app, b, _ = newLeaseApp(t, func(req bridgeRequest) {
		if req.CallerID != "client_a" || req.Action == "same_window" {
			return
		}
		mustCall(t, app, ctxBeta, "phone_script", map[string]any{"window": "com.b", "code": `notifications(); click("OK")`})
		if b.count("type") == 0 {
			mustCall(t, app, ctxBeta, "phone_click", click("left"))
			mustCall(t, app, ctxBeta, "phone_release", nil)
		} else {
			mustBeBusy(t, app, ctxBeta, "phone_click", click("left"))
			mustBeBusy(t, app, ctxBeta, "phone_open_app", splitArgs)
		}
	})
	mustCall(t, app, ctxAlpha, "phone_script", map[string]any{"window": "com.a", "code": `notifications(); type("x"); notifications()`})
	if got := held(app, "client_a") + " / " + held(app, "client_b"); got != "window com.a 30000 / window com.b 30000" {
		t.Errorf("they hold %s", got)
	}
	// Each can go on beside the other, and neither gets the whole screen.
	mustCall(t, app, ctxAlpha, "phone_click", click("left"))
	failedScript(t, app, script(`notifications(); openApp("Shop")`), "busy")
	// A first step outside its window takes the window too, or the other one could come in before the second.
	var during string
	app, _, _ = newLeaseApp(t, func(req bridgeRequest) {
		if req.Action == "open_app" {
			during = held(app, "client_a")
		}
	})
	mustCall(t, app, ctxAlpha, "phone_script", map[string]any{"window": "left", "code": `notifications(); openApp("Shop")`})
	if !strings.Contains(during, "window left") || !strings.Contains(during, "screen") {
		t.Errorf("while the app opened it held %q", during)
	}
}

// A session that begins while another one of its login has a script running is another agent, not the same one come back.
func TestScriptAtWorkKeepsItsSessionsLease(t *testing.T) {
	next := map[string]any{"text": "Next"}
	for name, late := range map[string]bool{"during the script": false, "after it": true} {
		r := newSessionRig(t)
		r.app.backgroundReplies = true
		first, second := r.open(), ""
		r.sent(first, "phone_click", next)
		r.sent(first, "phone_click", next)
		r.meanwhile = func(req bridgeRequest) {
			if req.Action != "get_notifications" {
				return
			}
			r.meanwhile = nil
			if second = r.open(); !late {
				r.busy(second, "phone_click", next)
			}
			r.clock.t = r.clock.t.Add(time.Second)
		}
		if m := r.call(first, "phone_script", script(`notifications()`)); m["ok"] != true {
			t.Errorf("%s: %v", name, m)
		}
		r.busy(second, "phone_click", next)
		r.sent(first, "phone_click", next)
	}
}

func TestScriptMeetsAPhoneLockAtItsFirstScreenStep(t *testing.T) {
	for _, tc := range []struct {
		lock, window any
		busy         bool
	}{{nil, nil, true}, {nil, "left", true}, {"right", nil, true}, {"right", "left", false}, {"left", "com.a", true}} {
		var app *App
		app, _, _ = newLeaseApp(t, func(req bridgeRequest) {
			if req.Action == "get_notifications" { // the lock comes while the script is at work
				args := map[string]any{"action": "acquire"}
				if tc.lock != nil {
					args["window"] = tc.lock
				}
				mustCall(t, app, ctxBeta, "phone_lock", args)
			}
		})
		args := script(`notifications(); click("OK")`)
		if tc.window != nil {
			args["window"] = tc.window
		}
		if tc.busy {
			failedScript(t, app, args, "busy")
		} else {
			mustCall(t, app, ctxAlpha, "phone_script", args)
		}
		// The lock is the caller's own: nothing is in its way, and the script leaves the lock.
		app, _, _ = newLeaseApp(t, nil)
		lock := map[string]any{"action": "acquire"}
		if tc.lock != nil {
			lock["window"] = tc.lock
		}
		mustCall(t, app, ctxAlpha, "phone_lock", lock)
		mustCall(t, app, ctxAlpha, "phone_script", args)
		if !app.lease.holdsLock("client_a", windowScope(tc.lock)) {
			t.Errorf("%+v: the script gave up the lock of its client", tc)
		}
	}
}

// A script for one window presses buttons beside the others, as the tool does. One that opens an app fails: the app may
// take any place.
func TestScriptForAWindowPressesButtonsWithoutTheScreen(t *testing.T) {
	app, _, _ := newLeaseApp(t, func(req bridgeRequest) {
		if req.LeaseTTLMs != 0 {
			t.Errorf("%s came with a hold of %d ms", req.Action, req.LeaseTTLMs)
		}
	})
	mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire"})
	press := func(button string) map[string]any {
		return map[string]any{"window": "left", "code": `notificationAction({notification_key: "k~1", action: "button", button: "` + button + `"})`}
	}
	mustCall(t, app, ctxAlpha, "phone_script", press("Archive"))
	failedScript(t, app, press("Track"), "needs_screen")
}

// Before Android 12 nobody knows whether a reply opens an app, and DroidPod says so at the start.
func TestScriptReplyTakesTheScreenWhereItMayOpenAnApp(t *testing.T) {
	app, b, _ := newLeaseApp(t, nil)
	app.backgroundReplies = false
	mustCall(t, app, ctxBeta, "phone_click", map[string]any{"text": "B"})
	failedScript(t, app, script(scriptReply), "busy")
	if b.count("reply_notification") != 0 {
		t.Error("the reply went out")
	}
	mustCall(t, app, ctxBeta, "phone_release", nil)
	mustCall(t, app, ctxAlpha, "phone_script", script(scriptReply))
	if h := held(app, "client_a"); h != "screen 30000" {
		t.Errorf("it holds %q", h)
	}
}

// A failed script shows the screen it failed on, and one that used none has no right to look.
func TestScriptThatUsedNoScreenIsShownNone(t *testing.T) {
	for _, code := range []string{`notifications(); throw new Error("stop")`, `throw new Error("stop")`, `replyNotification({})`} {
		app, b, _ := newLeaseApp(t, nil)
		mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire"})
		text, _ := callTool(t, app, ctxAlpha, "phone_script", script(code))
		if out := decode(t, text); out["ok"] != false || out["screen_summary"] != nil || b.count("get_tree") != 0 {
			t.Errorf("%s = %s", code, text)
		}
	}
}

// approvals has the owner allow one run of each script it is given, and returns the arguments for that run.
func approvals(t *testing.T, app *App) func(code string) map[string]any {
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	app.setScriptPolicy(scriptPolicySavedOnly, false)
	alpha, _ := callerFromContext(ctxAlpha)
	return func(code string) map[string]any {
		t.Helper()
		out, _ := callScriptTool(t, app, alpha, "phone_script", script(code))
		decideOnPage(t, owner, localURL(srv, out["approval_url"].(string)), url.Values{"action": {"allow_once"}})
		return map[string]any{"code": code, "approval_id": out["approval_id"]}
	}
}

// The owner allows one run. A busy screen must not use that up before the script did anything.
func TestBusyScreenLeavesTheApprovalForTheRetry(t *testing.T) {
	app, b, _ := newLeaseApp(t, nil)
	allowed := approvals(t, app)
	first, later, none := allowed(`click("OK")`), allowed(`notifications(); click("OK")`), allowed(`return 1`)

	mustCall(t, app, ctxBeta, "phone_click", map[string]any{"text": "B"})
	failedScript(t, app, first, "busy")
	failedScript(t, app, later, "busy")
	if b.count("get_notifications") != 1 {
		t.Error("the step beside the other client did not run")
	}
	mustCall(t, app, ctxBeta, "phone_release", nil)
	mustCall(t, app, ctxAlpha, "phone_script", first)
	failedScript(t, app, first, "script_policy_blocked")
	failedScript(t, app, later, "script_policy_blocked") // it did run, up to the busy step
	mustCall(t, app, ctxAlpha, "phone_script", none)
	failedScript(t, app, none, "script_policy_blocked")
	if b.count("click") != 2 || b.count("get_notifications") != 1 {
		t.Errorf("reached the phone: %v", b.list())
	}
}

// Nor does a stop before the first call to the phone, and the answer names the stop rather than a missing approval.
func TestScriptStoppedBeforeItsFirstCallDidNotRun(t *testing.T) {
	app, b, _ := newLeaseApp(t, func(req bridgeRequest) {
		if req.Action == "same_window" {
			time.Sleep(300 * time.Millisecond)
		}
	})
	allowed := approvals(t, app)
	// The time runs out while the phone is asked whether another client's window is the same one.
	tap := allowed(`click("OK")`)
	mustCall(t, app, ctxBeta, "phone_click", map[string]any{"text": "B", "window": "right"})
	tap["window"], tap["timeout_ms"] = "com.a", 200
	failedScript(t, app, tap, "script_timeout")
	delete(tap, "timeout_ms")
	mustCall(t, app, ctxAlpha, "phone_script", tap)
	if b.count("click") != 2 {
		t.Errorf("reached the phone: %v", b.list())
	}

	slow := allowed(`sleep(5000); click("OK")`)
	time.AfterFunc(100*time.Millisecond, func() { app.revokeClient("client_a") })
	if out := failedScript(t, app, slow, "revoked"); out["approval_url"] != nil {
		t.Errorf("a script of a revoked client asks for approval: %v", out)
	}
	app.mu.Lock()
	defer app.mu.Unlock()
	if len(app.approvals) != 0 {
		t.Errorf("%d approval requests after the revoke", len(app.approvals))
	}
}

func TestOnlyAScriptThatRanCountsAsARun(t *testing.T) {
	app, _, _ := newLeaseApp(t, nil)
	app.scripts.put("tap", "", `click("OK")`, "Agent", true, true)
	app.scripts.put("sum", "", `return 1 + 1`, "Agent", true, true)
	runs := func(name string) int64 { s, _ := app.scripts.get(name); return int64(s.RunCount) }
	mustCall(t, app, ctxBeta, "phone_click", map[string]any{"text": "B"})
	mustBeBusy(t, app, ctxAlpha, "phone_run_script", map[string]any{"name": "tap"})
	if n := runs("tap"); n != 0 {
		t.Errorf("a busy answer counts as %d runs", n)
	}
	mustCall(t, app, ctxBeta, "phone_release", nil)
	for _, name := range []string{"tap", "sum"} {
		mustCall(t, app, ctxAlpha, "phone_run_script", map[string]any{"name": name})
		if n := runs(name); n != 1 {
			t.Errorf("%s: %d runs", name, n)
		}
	}
}

// The owner's barrier is not the lease: it stops a script that holds nothing as well, and what stopped takes nothing afterwards.
func TestTakeControlStopsAScriptThatHoldsNoScreen(t *testing.T) {
	reading := make(chan struct{})
	var calls []string
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "get_notifications" {
			if len(calls) == 0 {
				close(reading)
			}
			calls = append(calls, req.Action)
			return map[string]any{"notifications": []any{}}
		}
		return nil
	})
	a.backgroundReplies = true
	post := func(code string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(marshalResult(scriptCall(1, code))))
		r.Header.Set("Authorization", "Bearer example")
		a.ServeHTTP(w, r)
		return w
	}
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { done <- post(`notifications(); sleep(5000); ` + scriptReply + `; click("submit")`) }()
	select {
	case <-reading:
	case <-time.After(3 * time.Second):
		t.Fatal("script never started")
	}
	view := takeClaim(t, a, "")
	if w := <-done; !strings.Contains(w.Body.String(), "owner_control") {
		t.Errorf("the running script = %s", w.Body)
	}
	if locks := a.lease.locksSnapshot(""); len(locks) != 0 {
		t.Errorf("under Take Control somebody holds %v", locks)
	}
	for _, code := range []string{`return notifications()`, `return apps()`, scriptReply, `return 1`} {
		if w := post(code); !strings.Contains(w.Body.String(), "owner_control") {
			t.Errorf("%s under Take Control = %s", code, w.Body)
		}
	}
	if len(calls) != 1 {
		t.Errorf("the phone was asked %v", calls)
	}
	takeDo(t, a, "release", view, "")
}
