package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

// The owner's black screen looks like a phone that is off. What agents read says that it is not, and only while it is there.
func TestBlackScreenIsToldInStatusAndTrees(t *testing.T) {
	text, _ := renderToolResult(json.RawMessage(`{"screen_on":true,"black_screen":true,"foreground_package":"com.a"}`))
	if !strings.Contains(text, curtainNote) || !strings.Contains(text, `"screen_on":true`) {
		t.Errorf("status: %s", text)
	}
	tree := `"package":"com.a","screen_on":true,"tree":"[1] Button \"Go\" click","node_count":1`
	text, _ = renderToolResult(json.RawMessage(`{"outcome":"sent","screen":{"black_screen":true,` + tree + `}}`))
	if strings.Count(text, curtainNote) != 1 || strings.Contains(text, "The screen is off") {
		t.Errorf("tree: %s", text)
	}
	text, _ = renderToolResult(json.RawMessage(`{"screen":{"format":"json","black_screen":true,"screen_on":true,"nodes":[]}}`))
	if strings.Count(text, curtainNote) != 1 {
		t.Errorf("nodes: %s", text)
	}
	text, _ = renderToolResult(json.RawMessage(`{"outcome":"sent","screen":{` + tree + `}}`))
	if strings.Contains(text, "black") {
		t.Errorf("uncovered: %s", text)
	}
}

func TestPictureFromBehindTheBlackScreenSaysWhatIsMissing(t *testing.T) {
	shot := func(extra string) map[string]any {
		_, meta := screenshotContent(json.RawMessage(`{"base64":"AAAA","screenshot_id":"s"` + extra + `}`))
		return meta
	}
	if m := shot(""); strings.Contains(m["note"].(string), "black") {
		t.Errorf("uncovered: %v", m)
	}
	if m := shot(`,"black_screen":true`); !strings.Contains(m["note"].(string), "without the wallpaper") || strings.Contains(m["note"].(string), "left_black") {
		t.Errorf("whole: %v", m)
	}
	if m := shot(`,"black_screen":true,"left_black":[0,60,900,400]`); !strings.Contains(m["note"].(string), leftBlackNote) || m["left_black"] == nil {
		t.Errorf("behind a dialog: %v", m)
	}
	text, _ := renderToolResult(json.RawMessage(`{"black_screen":true,"left_black":[0,60,900,400],"mode":"points","colors":[]}`))
	if !strings.Contains(text, leftBlackNote) || strings.Contains(text, curtainNote) || !strings.Contains(text, behindNote) {
		t.Errorf("pixels: %s", text)
	}
	// Over the wallpaper a pixel is black and text stands on black: the answer says why.
	text, _ = renderToolResult(json.RawMessage(`{"black_screen":true,"engine":"lightweight_latin_v2","lines":[]}`))
	if !strings.Contains(text, behindNote) {
		t.Errorf("text: %s", text)
	}
}

// The phone decides who may cover it. What is not on or off stays here, and what the phone refuses comes with the way out.
func TestAgentsBlackScreen(t *testing.T) {
	var sent []string
	refusal := ""
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action != "black_screen" {
			t.Errorf("sent %s", req.Action)
		}
		for key := range req.Params {
			if key != "action" && !strings.HasPrefix(key, "_") {
				t.Errorf("sent the option %s", key)
			}
		}
		sent = append(sent, req.Params["action"].(string))
		if refusal != "" {
			return map[string]any{"outcome": "not_sent", "error_code": refusal, "error": "No."}
		}
		return map[string]any{"outcome": "sent", "state": req.Params["action"], "changed": true, "started_by": "agent"}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "A", Scope: scopeFull})
	for _, action := range []string{"on", "off"} {
		text, isError := callTool(t, app, ctx, "phone_black_screen", map[string]any{"action": action})
		if isError || !strings.Contains(text, `"state":"`+action+`"`) {
			t.Errorf("%s: %s", action, text)
		}
	}
	code := `const a = blackScreen("on"); return [a.state, blackScreen("off").state]`
	text, isError := callTool(t, app, ctx, "phone_script", map[string]any{"code": code})
	if isError || !strings.Contains(text, `["on","off"]`) || strings.Join(sent, " ") != "on off on off" {
		t.Errorf("script: %s, sent %v", text, sent)
	}

	sent = nil
	for _, args := range []map[string]any{{}, {"action": nil}, {"action": "toggle"}, {"action": true}, {"action": "on", "allow": true}} {
		if text, isError := callTool(t, app, ctx, "phone_black_screen", args); !isError || !strings.Contains(text, "invalid_args") {
			t.Errorf("%v: %s", args, text)
		}
	}
	for _, step := range []string{`blackScreen()`, `blackScreen("toggle")`, `blackScreen(true)`, `blackScreen({action: "on", allow: true})`} {
		text, _ := callTool(t, app, ctx, "phone_script", map[string]any{"code": `try { ` + step + ` } catch (e) { return e.code }`})
		if !strings.Contains(text, "invalid_args") {
			t.Errorf("%s: %s", step, text)
		}
	}
	if len(sent) != 0 {
		t.Errorf("reached the phone: %v", sent)
	}

	for code, way := range map[string]string{
		"black_screen_agents_off": "Let agents use the black screen",
		"black_screen_by_user":    "double tap",
		"black_screen_failed":     "phone_status",
	} {
		refusal = code
		text, isError := callTool(t, app, ctx, "phone_black_screen", map[string]any{"action": "off"})
		if !isError || !strings.Contains(text, code) || !strings.Contains(text, way) {
			t.Errorf("%s: %s", code, text)
		}
		if !activityCodes[code] {
			t.Errorf("the activity log does not know %s", code)
		}
		text, _ = callTool(t, app, ctx, "phone_script", map[string]any{"code": `try { blackScreen("off") } catch (e) { return "caught " + e.code }`})
		if !strings.Contains(text, "caught "+code) {
			t.Errorf("a script cannot go on after %s: %s", code, text)
		}
	}
}

// What is behind the black stays as it was: no other client's elements and coordinates go stale. But it is an input like others.
func TestTheBlackScreenChangesNoScreenAndTakesTheLease(t *testing.T) {
	if changesScreen("black_screen", map[string]any{"action": "on"}, true) {
		t.Error("counts as another screen")
	}
	app := newBridgeApp(t, func(req bridgeRequest) any { return map[string]any{"outcome": "sent", "state": "on"} })
	caller := func(id string) context.Context {
		return withCaller(context.Background(), rpcCaller{ClientID: id, ClientName: id, Scope: scopeFull})
	}
	if text, isError := callTool(t, app, caller("client_a"), "phone_black_screen", map[string]any{"action": "on"}); isError {
		t.Fatal(text)
	}
	if text, isError := callTool(t, app, caller("client_b"), "phone_black_screen", map[string]any{"action": "off"}); !isError || !strings.Contains(text, "busy") {
		t.Errorf("beside another client: %s", text)
	}
}
