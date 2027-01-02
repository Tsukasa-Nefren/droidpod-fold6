package main

import (
	"context"
	"fmt"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

// notificationPhone answers phone_notification_action the way the app does:
// "Track" is a button that opens an app, and that and "open" need a lease.
func notificationPhone(t *testing.T) (*App, func() []bridgeRequest) {
	t.Helper()
	var mu sync.Mutex
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		mu.Lock()
		seen = append(seen, req)
		mu.Unlock()
		if req.Action != "notification_action" {
			return map[string]any{"outcome": outcomeSent, "released": true}
		}
		opens := req.Params["action"] == "open" || req.Params["button"] == "Track"
		if opens && req.LeaseTTLMs == 0 {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "needs_screen", "error": "needs the screen"}
		}
		return map[string]any{"outcome": outcomeSent, "action": req.Params["action"]}
	})
	return app, func() []bridgeRequest {
		mu.Lock()
		defer mu.Unlock()
		out := seen
		seen = nil
		return out
	}
}

func TestNotificationActionTakesTheScreenOnlyToOpenAnApp(t *testing.T) {
	app, seen := notificationPhone(t)
	other := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A", Scope: scopeFull})
	mine := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B", Scope: scopeFull})
	act := func(args map[string]any) (map[string]any, []bridgeRequest) {
		t.Helper()
		args["notification_key"] = "k~1"
		seen()
		text, _ := callTool(t, app, mine, "phone_notification_action", args)
		sent := slices.DeleteFunc(seen(), func(r bridgeRequest) bool { return r.Action == "same_window" })
		return decode(t, text), sent
	}

	// Another client holds one window: nothing that stays in the shade minds.
	callTool(t, app, other, "phone_click", map[string]any{"text": "OK", "window": "left"})
	for _, args := range []map[string]any{{"action": "dismiss"}, {"action": "button", "button": "Archive"}} {
		out, sent := act(args)
		if out["outcome"] != outcomeSent || len(sent) != 1 || sent[0].LeaseTTLMs != 0 || sent[0].CallerID != "client_b" {
			t.Errorf("%v beside another client = %v, requests %+v", args, out, sent)
		}
	}
	if snap := app.lease.snapshot("client_b"); snap != nil && snap.Mine != nil && *snap.Mine {
		t.Error("a dismissal took the screen lease")
	}

	// An app that opens may cover that window, so it has to wait.
	out, sent := act(map[string]any{"action": "open"})
	if out["error_code"] != "busy" || out["outcome"] != outcomeNotSent || out["busy_by"] != "Bot A" || len(sent) != 0 {
		t.Errorf("open beside another client = %v, requests %+v", out, sent)
	}
	out, sent = act(map[string]any{"action": "button", "button": "Track"})
	if out["error_code"] != "busy" || out["outcome"] != outcomeNotSent || len(sent) != 1 || sent[0].LeaseTTLMs != 0 {
		t.Errorf("a button that opens an app beside another client = %v, requests %+v", out, sent)
	}

	// With the screen free, both get it and keep it like any other input.
	callTool(t, app, other, "phone_release", nil)
	out, sent = act(map[string]any{"action": "open"})
	if out["outcome"] != outcomeSent || len(sent) != 1 || sent[0].LeaseTTLMs != 30000 {
		t.Errorf("open = %v, requests %+v", out, sent)
	}
	out, sent = act(map[string]any{"action": "button", "button": "Track"})
	if out["outcome"] != outcomeSent || len(sent) != 2 || sent[1].LeaseTTLMs != 30000 {
		t.Errorf("a button that opens an app = %v, requests %+v", out, sent)
	}
	if text, isError := callTool(t, app, other, "phone_click", map[string]any{"text": "OK", "window": "left"}); !isError || !strings.Contains(text, `"busy"`) {
		t.Errorf("the screen was not held after an app opened: %s", text)
	}
}

// Opening a notification needs the whole screen like any other tool does: not one that somebody
// locked before another app filled the screen.
func TestNotificationOpensPastTheLockOnAWindowThatIsGone(t *testing.T) {
	for _, gone := range []bool{true, false} {
		app, b, clock := newSplitApp(t, func(req bridgeRequest) any {
			if req.Action == "same_window" && req.Params["window"] == nil {
				return map[string]any{"gone": []any{gone}}
			}
			if req.Action == "notification_action" && req.LeaseTTLMs == 0 {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "needs_screen", "error": "needs the screen"}
			} else if req.Action == "notification_action" {
				return map[string]any{"outcome": outcomeSent}
			}
			return nil
		})
		mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire", "window": "com.b", "ttl_ms": 600000})
		for _, args := range []map[string]any{{"action": "open"}, {"action": "button", "button": "Track"}} {
			args["notification_key"] = "k~1"
			if !gone {
				mustBeBusy(t, app, ctxAlpha, "phone_notification_action", args)
				continue
			}
			if m := mustCall(t, app, ctxAlpha, "phone_notification_action", args); m["outcome"] != outcomeSent {
				t.Errorf("%v = %v", args, m)
			}
			// The window may come back, so nothing is held after the call.
			clock.t = clock.t.Add(time.Second)
			if h := held(app, "client_a"); h != "" {
				t.Errorf("after %v it holds %q", args, h)
			}
		}
		if n := b.count("notification_action"); n != map[bool]int{true: 3, false: 1}[gone] {
			t.Errorf("gone=%v: %d calls", gone, n)
		}
	}
}

// A notification that is not there any more opens nothing, so nobody has to wait for the client that asked.
func TestANotificationThatOpensNothingKeepsNobodyOut(t *testing.T) {
	click := map[string]any{"text": "OK", "window": "left"}
	refusal := func(code string) map[string]any {
		return map[string]any{"outcome": outcomeNotSent, "error_code": code, "error": "refused"}
	}
	for name, c := range map[string]struct {
		args   map[string]any
		answer map[string]any
		holds  bool
	}{
		"gone":                  {map[string]any{"action": "open"}, refusal("notification_gone"), false},
		"protected":             {map[string]any{"action": "open"}, refusal("blocked_app"), false},
		"a button that is gone": {map[string]any{"action": "button", "button": "Track"}, refusal("notification_gone"), false},
		"opened":                {map[string]any{"action": "open"}, map[string]any{"outcome": outcomeSent}, true},
		// The app may be about to open.
		"not known": {map[string]any{"action": "open"}, map[string]any{"outcome": outcomeUnknown, "error_code": "action_timeout", "error": "late"}, true},
	} {
		t.Run(name, func(t *testing.T) {
			app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
				if req.Action != "notification_action" {
					return nil
				}
				if req.LeaseTTLMs == 0 {
					return refusal("needs_screen")
				}
				return c.answer
			})
			c.args["notification_key"] = "k~1"
			text, _ := callTool(t, app, ctxAlpha, "phone_notification_action", c.args)
			if m := decode(t, text); m["outcome"] != c.answer["outcome"] || m["error_code"] != c.answer["error_code"] {
				t.Fatalf("the answer changed: %s", text)
			}
			if !c.holds {
				mustCall(t, app, ctxBeta, "phone_click", click)
				return
			}
			mustBeBusy(t, app, ctxBeta, "phone_click", click)
			clock.t = clock.t.Add(screenLeaseControlTTL)
			mustCall(t, app, ctxBeta, "phone_click", click)
		})
	}
}

// What the client holds from before does not end with the refusal, and does not last longer for it.
func TestARefusedNotificationLeavesTheClientWhatItHeld(t *testing.T) {
	app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
		if req.Action == "notification_action" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "notification_gone", "error": "gone"}
		}
		return nil
	})
	mustCall(t, app, ctxAlpha, "phone_click", map[string]any{"text": "OK"})
	clock.t = clock.t.Add(20 * time.Second)
	callTool(t, app, ctxAlpha, "phone_notification_action", map[string]any{"notification_key": "k~1", "action": "open"})
	if h := held(app, "client_a"); !strings.HasSuffix(h, " 10000") {
		t.Errorf("20 s after its click the client holds %q, want the whole screen for 10 s more", h)
	}
	mustBeBusy(t, app, ctxBeta, "phone_click", map[string]any{"text": "OK"})
}

// The same in a script: one that only tried to open such a notification leaves the screen to the others when it ends.
func TestAScriptWhoseNotificationOpensNothingKeepsNobodyOut(t *testing.T) {
	const open = `try { notificationAction({notification_key: "k~1", action: "open"}); } catch (e) {}`
	const track = `try { notificationAction({notification_key: "k~1", action: "button", button: "Track"}); } catch (e) {}`
	gone := map[string]any{"outcome": outcomeNotSent, "error_code": "notification_gone", "error": "gone"}
	protected := map[string]any{"outcome": outcomeNotSent, "error_code": "blocked_app", "error": "protected"}
	late := map[string]any{"outcome": outcomeUnknown, "error_code": "action_timeout", "error": "late"}
	click := map[string]any{"text": "OK", "window": "left"}
	for name, c := range map[string]struct {
		code   string
		answer map[string]any
		holds  bool
	}{
		"gone":                     {open, gone, false},
		"not caught":               {`notificationAction({notification_key: "k~1", action: "open"})`, gone, false},
		"protected":                {open, protected, false},
		"a button that is gone":    {track, gone, false},
		"two of them":              {open + track, gone, false},
		"and a dismissal":          {open + `notificationAction({notification_key: "k~2", action: "dismiss"})`, gone, false},
		"and a tap":                {open + `click("OK")`, gone, true},
		"a look before it":         {`read();` + open, gone, true},
		"a tap that was not sent":  {open + `try { click("Nowhere") } catch (e) {}`, gone, true},
		"opened":                   {open, map[string]any{"outcome": outcomeSent}, true},
		"opened after one is gone": {open + `notificationAction({notification_key: "k~3", action: "open"})`, gone, true},
		// The app may be about to open.
		"not known": {open, late, true},
	} {
		t.Run(name, func(t *testing.T) {
			app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
				switch {
				case req.Action == "click" && req.Params["text"] == "Nowhere":
					return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing"}
				case req.Action != "notification_action":
					return nil
				case req.Params["action"] == "dismiss" || req.Params["notification_key"] == "k~3":
					return map[string]any{"outcome": outcomeSent}
				}
				return c.answer
			})
			callTool(t, app, ctxAlpha, "phone_script", map[string]any{"code": c.code})
			if !c.holds {
				if h := held(app, "client_a"); h != "" {
					t.Errorf("the client still holds %q", h)
				}
				mustCall(t, app, ctxBeta, "phone_click", click)
				return
			}
			mustBeBusy(t, app, ctxBeta, "phone_click", click)
			clock.t = clock.t.Add(screenLeaseControlTTL)
			mustCall(t, app, ctxBeta, "phone_click", click)
		})
	}
	t.Run("what it held before", func(t *testing.T) {
		app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
			if req.Action == "notification_action" {
				return gone
			}
			return nil
		})
		mustCall(t, app, ctxAlpha, "phone_click", map[string]any{"text": "OK"})
		clock.t = clock.t.Add(20 * time.Second)
		callTool(t, app, ctxAlpha, "phone_script", map[string]any{"code": open})
		if h := held(app, "client_a"); !strings.HasSuffix(h, " 10000") {
			t.Errorf("20 s after its click the client holds %q, want the whole screen for 10 s more", h)
		}
	})
}

// The same from a script, which keeps the screen for what it did there, not for what it only tried.
func TestAScriptThatOpenedNothingKeepsNobodyOut(t *testing.T) {
	const try, open, track = "try { notificationAction({notification_key: 'k~1', ", "action: 'open'}) } catch (e) {} ", "action: 'button', button: 'Track'}) } catch (e) {} "
	click := map[string]any{"text": "OK", "window": "left"}
	for name, c := range map[string]struct {
		code, outcome string
		holds         bool
	}{
		"gone":                         {try + open, outcomeNotSent, false},
		"a button that is gone":        {try + track, outcomeNotSent, false},
		"gone, and not caught":         {"notificationAction({notification_key: 'k~1', action: 'open'})", outcomeNotSent, false},
		"gone, then only background":   {try + open + "notifications()", outcomeNotSent, false},
		"opened":                       {try + open, outcomeSent, true},
		"not known":                    {try + open, outcomeUnknown, true},
		"gone, but it used the screen": {try + open + "find('OK')", outcomeNotSent, true},
		"one of a window besides":      {try + open + "click({text: 'OK', window: 'right'})", outcomeNotSent, true},
		"used before it was gone":      {"read(); " + try + open, outcomeNotSent, true},
	} {
		t.Run(name, func(t *testing.T) {
			app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
				switch {
				case req.Action == "get_notifications":
					return map[string]any{"notifications": []any{}}
				case req.Action != "notification_action":
					return nil
				case c.outcome == outcomeSent:
					return map[string]any{"outcome": outcomeSent}
				}
				return map[string]any{"outcome": c.outcome, "error_code": "notification_gone", "error": "refused"}
			})
			callTool(t, app, ctxAlpha, "phone_script", script(c.code))
			if !c.holds {
				if h := held(app, "client_a"); h != "" {
					t.Errorf("it holds %q", h)
				}
				mustCall(t, app, ctxBeta, "phone_click", click)
				return
			}
			mustBeBusy(t, app, ctxBeta, "phone_click", click)
			clock.t = clock.t.Add(screenLeaseControlTTL)
			mustCall(t, app, ctxBeta, "phone_click", click)
		})
	}
	// What its client held before goes on as long as it would have.
	app, _, clock := newSplitApp(t, func(req bridgeRequest) any {
		if req.Action == "notification_action" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "notification_gone", "error": "gone"}
		}
		return nil
	})
	mustCall(t, app, ctxAlpha, "phone_click", map[string]any{"text": "OK"})
	clock.t = clock.t.Add(20 * time.Second)
	callTool(t, app, ctxAlpha, "phone_script", script(try+open))
	if h := held(app, "client_a"); !strings.HasSuffix(h, " 10000") {
		t.Errorf("20 s after its click the client holds %q, want the whole screen for 10 s more", h)
	}
}

func TestNotificationActionErrorsHaveHints(t *testing.T) {
	for _, code := range []string{"needs_screen", "button_not_found", "not_dismissable", "not_openable", "notification_changed", "notification_gone"} {
		if errorHints[code] == "" || !activityCodes[code] {
			t.Errorf("%s has no hint or is not in activityCodes", code)
		}
	}
}

func TestScriptNotificationAction(t *testing.T) {
	app, seen := notificationPhone(t)
	run := func(args map[string]any) map[string]any {
		t.Helper()
		seen()
		out, _ := callScriptTool(t, app, fullCaller, "phone_script", args)
		return out
	}
	out := run(map[string]any{"code": `return notificationAction({notification_key: "k~1", action: "open"}).outcome`})
	if out["result"] != outcomeSent || out["mutating_calls"] != float64(1) || seen()[0].LeaseTTLMs != 30000 {
		t.Errorf("open in a script = %v", out)
	}
	// A script for one window holds only that window.
	out = run(map[string]any{"window": "left", "code": `
		notificationAction({notification_key: "k~1", action: "dismiss"});
		try { notificationAction({notification_key: "k~1", action: "button", button: "Track"}); } catch (e) { return e.code + " " + e.outcome; }`})
	if out["result"] != "needs_screen not_sent" || out["mutating_calls"] != float64(1) {
		t.Errorf("in a script for one window = %v", out)
	}
	out = run(map[string]any{"code": `notificationAction({notification_key: "k~1", action: "button"})`})
	if out["error_code"] != "invalid_args" || len(seen()) != 0 {
		t.Errorf("a button without its title = %v", out)
	}
}

// A script gets the short messages its steps came upon: read() returns only
// the screen, and a script that does not look would hide "Upload failed".
func TestScriptReportsShortMessages(t *testing.T) {
	steps := 0
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		steps++
		out := map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.example"}}
		if req.Action == "wait" {
			return map[string]any{"error_code": "blocked_app", "error": "protected"}
		}
		if req.Action != "type" {
			out["messages"] = []any{map[string]any{"package": "com.example", "text": fmt.Sprint("m", steps)}}
		}
		return out
	})
	run := func(code string) map[string]any {
		t.Helper()
		steps = 0
		out, _ := callScriptTool(t, app, fullCaller, "phone_script", map[string]any{"code": code})
		return out
	}
	texts := func(out map[string]any) string {
		var s []string
		list, _ := out["messages"].([]any)
		for _, m := range list {
			s = append(s, m.(map[string]any)["text"].(string))
		}
		return strings.Join(s, " ")
	}
	if out := run(`click("Upload"); type("x"); return read().package`); out["result"] != "com.example" || texts(out) != "m1 m3" {
		t.Errorf("messages of a script = %v", out)
	}
	if out := run(`for (var i = 0; i < 10; i++) click("Upload")`); texts(out) != "m3 m4 m5 m6 m7 m8 m9 m10" {
		t.Errorf("the last messages = %v", out)
	}
	if out := run(`click("Upload"); throw new Error("stop")`); texts(out) != "m1" {
		t.Errorf("messages of a failed script = %v", out)
	}
	if out := run(`type("x")`); out["messages"] != nil {
		t.Errorf("messages without any = %v", out)
	}
	if out := run(`click("Upload"); wait("Done")`); out["error_code"] != "blocked_app" || out["messages"] != nil {
		t.Errorf("messages after a protection stopped the script = %v", out)
	}
}
