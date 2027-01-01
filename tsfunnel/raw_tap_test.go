package main

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

func rawTap(more map[string]any) map[string]any {
	args := map[string]any{"x": 90, "y": 130, "raw": true}
	for k, v := range more {
		args[k] = v
	}
	return args
}

func clicks(b *scriptBridge) (sent []map[string]any) {
	for i, action := range b.list() {
		if action == "click" {
			sent = append(sent, b.params[i])
		}
	}
	return sent
}

func TestARawTapIsOneTapAtXAndY(t *testing.T) {
	app, b, _ := newSplitApp(t, nil)
	mustCall(t, app, ctxAlpha, "phone_click", rawTap(map[string]any{"long_click": false, "double_click": false}))
	mustCall(t, app, ctxAlpha, "phone_click", map[string]any{"text": "OK", "raw": false})
	mustCall(t, app, ctxAlpha, "phone_script", map[string]any{"code": `click({x: 90, y: 130, raw: true})`})
	var raw []any
	for _, p := range clicks(b) {
		raw = append(raw, p["raw"])
	}
	if fmt.Sprint(raw) != "[true false true]" {
		t.Fatalf("raw reached the phone as %v", raw)
	}

	for _, args := range []map[string]any{
		{"text": "OK", "raw": true}, {"node_id": 1, "raw": true}, {"target": "OK", "raw": true}, {"x": 90, "raw": true},
		rawTap(map[string]any{"long_click": true}), rawTap(map[string]any{"double_click": true}),
		rawTap(map[string]any{"raw": nil}), rawTap(map[string]any{"raw": "true"}), rawTap(map[string]any{"raw": 1}),
	} {
		text, isErr := callTool(t, app, ctxAlpha, "phone_click", args)
		if m := decode(t, text); !isErr || m["error_code"] != "invalid_args" {
			t.Errorf("%v = %s", args, text)
		}
		out := decode(t, first(callTool(t, app, ctxAlpha, "phone_script", map[string]any{"code": `click(args.a)`, "args": map[string]any{"a": args}})))
		if out["error_code"] != "invalid_args" || out["outcome"] != outcomeNotSent {
			t.Errorf("in a script, %v = %v", args, out)
		}
	}
	if got := len(clicks(b)); got != 3 {
		t.Errorf("%d clicks reached the phone, want 3", got)
	}
}

func first(text string, _ bool) string { return text }

// Android gives the touch to whatever lies there, so a lease on one window does not cover it.
func TestARawTapNeedsTheWholeScreen(t *testing.T) {
	app, b, _ := newSplitApp(t, nil)
	mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "acquire", "window": "right"})
	mustCall(t, app, ctxAlpha, "phone_get_tree", map[string]any{"window": "left"})

	mustBeBusy(t, app, ctxAlpha, "phone_click", rawTap(nil))
	for _, window := range []any{"left", "right", map[string]any{"id": 51}, "com.a"} {
		text, isErr := callTool(t, app, ctxAlpha, "phone_click", rawTap(map[string]any{"window": window}))
		if m := decode(t, text); !isErr || m["error_code"] != "invalid_args" {
			t.Errorf("raw in window %v = %s", window, text)
		}
	}
	// A script for one window passes its window on to every step.
	text, isErr := callTool(t, app, ctxAlpha, "phone_script", map[string]any{"window": "left", "code": `click({x: 90, y: 130, raw: true})`})
	if m := decode(t, text); !isErr || m["error_code"] != "invalid_args" || !strings.Contains(fmt.Sprint(m["error"]), "without window") {
		t.Errorf("raw in a script for one window = %s", text)
	}
	if got := clicks(b); len(got) > 0 {
		t.Fatalf("reached the phone while another client works: %v", got)
	}

	mustCall(t, app, ctxBeta, "phone_lock", map[string]any{"action": "release", "window": "right"})
	mustCall(t, app, ctxBeta, "phone_release", nil)
	mustCall(t, app, ctxAlpha, "phone_click", rawTap(nil))
	mustBeBusy(t, app, ctxBeta, "phone_click", rawTap(nil))
	if got := clicks(b); len(got) != 1 {
		t.Errorf("clicks = %v", got)
	}
}

func TestNoRawTapGoesOutInTakeControl(t *testing.T) {
	app, b, _ := newSplitApp(t, func(req bridgeRequest) any {
		if strings.HasPrefix(req.Action, "take_") {
			return map[string]any{"ok": true, "base64": "x", "screenshot_id": "s", "image_width": 1, "image_height": 1}
		}
		return nil
	})
	t.Cleanup(app.take.interrupt)
	app.publicBase = "https://phone.example.com"
	app.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	view := takeClaim(t, app, "")
	if text, isErr := callTool(t, app, ctxAlpha, "phone_click", rawTap(nil)); !isErr || !strings.Contains(text, "owner_control") {
		t.Errorf("in Take Control = %s", text)
	}
	if got := clicks(b); len(got) > 0 {
		t.Fatalf("reached the phone: %v", got)
	}
	takeDo(t, app, "release", view, "")
	mustCall(t, app, ctxAlpha, "phone_click", rawTap(nil))
}
