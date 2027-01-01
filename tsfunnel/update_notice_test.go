package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// newUpdateApp is an App whose phone adds notice() to every answer.
func newUpdateApp(t *testing.T, notice func() any, handle func(req bridgeRequest) any) (*App, *fakeClock) {
	t.Helper()
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		out := map[string]any{"ok": true, "result": handle(req)}
		if n := notice(); n != nil {
			out["update_notice"] = n
		}
		_ = json.NewEncoder(w).Encode(out)
	})
	t.Cleanup(bridge.Close)
	app := newApp(t.TempDir(), bridge.URL, "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	pairClients(app, "a", "b", "driver", "reader", "waiting")
	return app, clock
}

// pairClients registers clients: every caller of a tool is one.
func pairClients(app *App, ids ...string) {
	app.mu.Lock()
	defer app.mu.Unlock()
	if app.state.Clients == nil {
		app.state.Clients = map[string]OAuthClient{}
	}
	for _, id := range ids {
		app.state.Clients[id] = OAuthClient{ClientID: id, ClientName: id}
	}
}

func clientContext(id, scope string) context.Context {
	return withCaller(context.Background(), rpcCaller{ClientID: id, ClientName: id, Scope: scope})
}

// Whoever turned a version down in a chat is not asked about it again the next day.
func TestClientsHearAboutANewVersionOnce(t *testing.T) {
	var notice any
	fail := false
	app, clock := newUpdateApp(t, func() any { return notice }, func(req bridgeRequest) any {
		if fail {
			return map[string]any{"outcome": "not_sent", "error_code": "no_match"}
		}
		return map[string]any{"apps": []any{}}
	})
	a, b := clientContext("a", scopeFull), clientContext("b", scopeFull)
	noted := func(ctx context.Context, tool string) bool {
		t.Helper()
		text, _ := callTool(t, app, ctx, tool, map[string]any{})
		first := strings.SplitN(text, "\n", 2)[0]
		decode(t, first) // the result itself stays as it was
		return strings.Contains(text, "0.8.0")
	}

	if noted(a, "phone_list_apps") {
		t.Fatal("a notice without a new version")
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": ""}
	fail = true
	if noted(a, "phone_list_apps") {
		t.Error("a failed call carried the notice")
	}
	fail = false
	if noted(a, "phone_status") {
		t.Error("phone_status carried the notice next to its update field")
	}
	if !noted(a, "phone_list_apps") {
		t.Fatal("the client was not told")
	}
	if noted(a, "phone_list_apps") {
		t.Error("the client was told twice in a row")
	}
	if !noted(b, "phone_list_apps") {
		t.Error("another client was not told")
	}
	clock.t = clock.t.Add(25 * time.Hour)
	if noted(a, "phone_list_apps") {
		t.Error("the client was told about the same version again a day later")
	}
	// The phone restarts tsfunnel now and then.
	restarted := newApp(filepath.Dir(app.statePath), app.localRPCURL, "secret")
	restarted.loadState()
	restarted.now = clock.now
	for id, want := range map[string]bool{"a": false, "driver": true} {
		if text, _ := callTool(t, restarted, clientContext(id, scopeFull), "phone_list_apps", map[string]any{}); strings.Contains(text, "0.8.0") != want {
			t.Errorf("after a restart %s was told: %v, want %v", id, !want, want)
		}
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.9.0", "blocked_by": ""}
	if text, _ := callTool(t, app, a, "phone_list_apps", map[string]any{}); !strings.Contains(text, "0.9.0") {
		t.Error("a still newer version was not announced")
	}
	// The app stops sending it once the update is in, was declined, or the owner switches agent updates off.
	notice = nil
	if text, _ := callTool(t, app, b, "phone_list_apps", map[string]any{}); strings.Contains(text, "0.9.0") {
		t.Error("the notice outlived its cause")
	}
}

func TestUpdateNoticeSaysWhatTheClientCanDo(t *testing.T) {
	const page = "https://github.com/example/edition/releases/tag/edition-v0.8.0"
	blocked := ""
	app, _ := newUpdateApp(t, func() any {
		return map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": blocked, "release_url": page}
	}, func(bridgeRequest) any { return map[string]any{} })

	driver, _ := callTool(t, app, clientContext("driver", scopeFull), "phone_list_apps", map[string]any{})
	if !strings.Contains(driver, "phone_update") {
		t.Errorf("a client with control access is not told about phone_update: %s", driver)
	}
	reader, _ := callTool(t, app, clientContext("reader", scopeRead), "phone_list_apps", map[string]any{})
	if strings.Contains(reader, "phone_update") || !strings.Contains(reader, "can only read") {
		t.Errorf("a read-only client is told to do what it cannot: %s", reader)
	}
	blocked = "update_permission_missing"
	waiting, _ := callTool(t, app, clientContext("waiting", scopeFull), "phone_list_apps", map[string]any{})
	if !strings.Contains(waiting, errorHints[blocked]) {
		t.Errorf("a missing permission is not explained: %s", waiting)
	}
	for who, text := range map[string]string{"driver": driver, "reader": reader, "waiting": waiting} {
		// The app knows which project its updates come from. tsfunnel names no other.
		if !strings.Contains(text, page) || strings.Count(text, "https://") != 1 {
			t.Errorf("%s does not get the release page of the app, and only that: %s", who, text)
		}
		if !strings.Contains(text, "do not bring this version up again") {
			t.Errorf("%s is not told to leave it at a no: %s", who, text)
		}
		if who != "reader" && !strings.Contains(text, "Do not call phone_update before they say yes") {
			t.Errorf("%s may install it unasked: %s", who, text)
		}
	}
}

// An agent that never saw the notice has to know it too.
func TestAnUpdateIsInstalledOnlyAfterAYes(t *testing.T) {
	for _, tool := range publishedTools {
		if s, _ := tool["description"].(string); tool["name"] == "phone_update" && !strings.Contains(s, "only after the user said yes") {
			t.Errorf("phone_update: %s", s)
		}
	}
	_, section, _ := strings.Cut(mcpResources[0].Text, "## Update DroidPod")
	section, _, _ = strings.Cut(section, "\n## ")
	for _, want := range []string{"only after they said yes", "`update_declined`", "do not offer that version again"} {
		if !strings.Contains(section, want) {
			t.Errorf("the guide does not say %q: %s", want, section)
		}
	}
}

func TestUpdateToolTakesNoArguments(t *testing.T) {
	calls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		calls++
		if req.Action != "update" {
			t.Errorf("action %q, want update", req.Action)
		}
		return map[string]any{"outcome": "sent", "from": "0.7.19", "to": "0.8.0", "state": "downloading"}
	})
	ctx := clientContext("a", scopeFull)
	for _, args := range []map[string]any{{"url": "https://example.com/x.apk"}, {"version": "0.1.0"}, {"force": true}} {
		text, isError := callTool(t, app, ctx, "phone_update", args)
		if !isError || decode(t, text)["error_code"] != "invalid_args" {
			t.Errorf("phone_update(%v) = %s, want invalid_args", args, text)
		}
	}
	if calls != 0 {
		t.Fatalf("a refused call reached the phone %d times", calls)
	}
	text, isError := callTool(t, app, ctx, "phone_update", map[string]any{})
	if isError || decode(t, text)["to"] != "0.8.0" || calls != 1 {
		t.Errorf("phone_update = %s (isError=%v, calls=%d)", text, isError, calls)
	}
}

func TestUpdateWaitsForTheClientThatUsesThePhone(t *testing.T) {
	app := newBridgeApp(t, func(bridgeRequest) any { return map[string]any{"outcome": "sent"} })
	if text, isError := callTool(t, app, clientContext("busy", scopeFull), "phone_click", map[string]any{"text": "OK"}); isError {
		t.Fatal(text)
	}
	text, _ := callTool(t, app, clientContext("other", scopeFull), "phone_update", map[string]any{})
	if decode(t, text)["error_code"] != "busy" {
		t.Errorf("an update may start while another client uses the phone: %s", text)
	}
}

func TestUpdateCodesReachTheActivityLog(t *testing.T) {
	for _, code := range []string{"update_running", "update_check_failed", "update_permission_missing", "update_agents_off", "update_not_official"} {
		if errorHints[code] == "" || !activityCodes[code] {
			t.Errorf("%s: hint=%q, in the activity log: %v", code, errorHints[code], activityCodes[code])
		}
	}
}
