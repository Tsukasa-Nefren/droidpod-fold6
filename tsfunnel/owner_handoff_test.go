package main

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// postWhileTaken posts body as the paired agent and has the owner take control as soon as the phone is asked for action.
func postWhileTaken(t *testing.T, action string, body any) (*App, string) {
	t.Helper()
	return postWhileTakenOn(t, action, body, nil)
}

// postWhileTakenOn is for a body that asks for other things before. phone answers those.
func postWhileTakenOn(t *testing.T, action string, body any, phone func(bridgeRequest) any) (*App, string) {
	t.Helper()
	asked := make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != action {
			if phone != nil {
				return phone(req)
			}
			return nil
		}
		close(asked)
		time.Sleep(50 * time.Millisecond)
		return map[string]any{"notifications": []any{}, "apps": []any{}}
	})
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(string(compactJSON(body))))
	r.Header.Set("Authorization", "Bearer example")
	answered := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(answered) }()
	select {
	case <-asked:
	case <-time.After(3 * time.Second):
		t.Fatalf("the phone was never asked for %s", action)
	}
	view := takeClaim(t, a, "")
	<-answered
	takeDo(t, a, "release", view, "")
	return a, w.Body.String()
}

// The owner takes control in the middle of a batch. What ran may have done something, what did not run has not, nobody
// lost access, and a list of tools is still one. Reading the apps sends nothing, so nothing of it is unknown.
func TestABatchThatTheOwnerInterruptsTellsWhatRan(t *testing.T) {
	call := func(id int, tool string, args map[string]any) map[string]any {
		return map[string]any{"jsonrpc": "2.0", "id": id, "method": "tools/call", "params": map[string]any{"name": tool, "arguments": args}}
	}
	_, body := postWhileTaken(t, "list_apps", []any{
		map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
		call(2, "phone_list_apps", map[string]any{}),
		call(3, "phone_click", map[string]any{"text": "Pay"}), // takeTestApp fails the test if it gets to the phone
		map[string]any{"jsonrpc": "2.0", "id": 4, "method": "tools/list"},
	})
	var answers []struct {
		ID     int
		Error  any
		Result struct {
			Tools   []any
			Content []struct{ Text string }
		}
	}
	if err := json.Unmarshal([]byte(body), &answers); err != nil || len(answers) != 4 {
		t.Fatalf("%v: %s", err, body)
	}
	for i, want := range []any{nil, "read", outcomeNotSent, nil} {
		got := answers[i]
		if got.ID != i+1 || got.Error != nil {
			t.Errorf("answer %d: id %d, error %v", i+1, got.ID, got.Error)
		} else if want == nil {
			if len(got.Result.Tools) != len(publishedTools) || got.Result.Content != nil {
				t.Errorf("answer %d is no list of tools: %v", i+1, got.Result.Content)
			}
		} else if len(got.Result.Content) != 1 {
			t.Errorf("answer %d has no content", i+1)
		} else if m := decode(t, got.Result.Content[0].Text); m["error_code"] != "owner_control" || want == "read" && m["outcome"] != nil || want != "read" && m["outcome"] != want {
			t.Errorf("answer %d = %v, want %s", i+1, m, want)
		}
	}
}

// The owner takes control after the request was let in and before its tool is. Nothing was sent then, and the agent hears so.
func TestACallThatTheOwnerStopsAtTheDoorWasNotSent(t *testing.T) {
	click := map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": map[string]any{"name": "phone_click", "arguments": map[string]any{"text": "Pay"}}}
	status := map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": map[string]any{"name": "phone_status", "arguments": map[string]any{}}}
	for name, body := range map[string]any{"single": click, "batch": []any{click}, "status": status} {
		t.Run(name, func(t *testing.T) {
			a := takeTestApp(t, nil) // fails the test if the call gets to the phone
			now := a.now
			var armed atomic.Bool
			claimed := make(chan string, 1)
			a.now = func() time.Time {
				// The activity log asks for the time right before the tool is let in.
				if pc, _, _, _ := runtime.Caller(1); strings.HasSuffix(runtime.FuncForPC(pc).Name(), ".startCall") && armed.CompareAndSwap(true, false) {
					go func() {
						_, code := a.takeOperation(context.Background(), "claim", "owner", takeMessage{})
						claimed <- code
					}()
					eventually(t, "the owner never took control", a.take.blocked)
				}
				return now()
			}
			armed.Store(true)
			w := httptest.NewRecorder()
			r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(string(compactJSON(body))))
			r.Header.Set("Authorization", "Bearer example")
			a.ServeHTTP(w, r)
			if code := <-claimed; code != "" {
				t.Fatal("the owner could not take control", code)
			}
			got := w.Body.String()
			if strings.Contains(got, "Interrupted by the owner") || !strings.Contains(got, "owner_control") ||
				name != "status" && !strings.Contains(got, outcomeNotSent) {
				t.Error(got)
			}
		})
	}
}

// What the agent is told of a call that the owner interrupts is what "Recent activity" says of it. Only a call that may have
// sent something is unknown: a lock sends nothing, and a script has to have come to a step that does.
func TestAnswerAndActivityAgreeOnWhatTheOwnerInterrupted(t *testing.T) {
	call := func(id int, tool string, args map[string]any) map[string]any {
		return map[string]any{"jsonrpc": "2.0", "id": id, "method": "tools/call", "params": map[string]any{"name": tool, "arguments": args}}
	}
	click := call(1, "phone_click", map[string]any{"text": "Pay"})
	for name, c := range map[string]struct {
		action string // with which the owner takes control
		body   []any
		want   []string
	}{
		"lock":           {"same_window", []any{call(1, "phone_lock", map[string]any{"action": "acquire", "window": "left"})}, []string{outcomeNotSent}},
		"reading script": {"list_apps", []any{scriptCall(1, `apps(); click("Pay")`)}, []string{outcomeNotSent}},
		"script":         {"click", []any{scriptCall(1, `click("Pay")`)}, []string{outcomeUnknown}},
		"click":          {"click", []any{click}, []string{outcomeUnknown}},
		"batch": {"click", []any{click, scriptCall(2, `click("Pay")`), call(3, "phone_lock", map[string]any{"action": "acquire"})},
			[]string{outcomeUnknown, outcomeNotSent, outcomeNotSent}},
	} {
		t.Run(name, func(t *testing.T) {
			var body any = c.body
			if len(c.body) == 1 {
				body = c.body[0]
			}
			a, got := postWhileTaken(t, c.action, body)
			if len(c.body) == 1 {
				got = "[" + got + "]"
			}
			var answers []struct {
				Result struct{ Content []struct{ Text string } }
			}
			if err := json.Unmarshal([]byte(got), &answers); err != nil || len(answers) != len(c.want) {
				t.Fatalf("%v: %s", err, got)
			}
			entries := a.activity.list() // the latest first
			if len(entries) != len(c.want) {
				t.Fatalf("the activity log says %+v", entries)
			}
			for i, want := range c.want {
				m, e := decode(t, answers[i].Result.Content[0].Text), entries[len(entries)-1-i]
				if m["outcome"] != want || m["error_code"] != "owner_control" {
					t.Errorf("answer %d = %v, want %s", i+1, m, want)
				}
				if e.Result != want || e.ErrorCode != "owner_control" {
					t.Errorf("the activity log says %s, %s of call %d, want %s", e.Result, e.ErrorCode, i+1, want)
				}
			}
		})
	}
}

// What was over before the owner took control stays what it was, for the agent as for the owner: a tap that was sent was
// sent, one that was not was not, and only the one under way is unknown. What the calls read does not leave the phone.
func TestABatchKeepsWhatBecameOfTheCallsBeforeTheOwner(t *testing.T) {
	call := func(id int, tool string, args map[string]any) map[string]any {
		return map[string]any{"jsonrpc": "2.0", "id": id, "method": "tools/call", "params": map[string]any{"name": tool, "arguments": args}}
	}
	phone := func(req bridgeRequest) any {
		switch req.Action {
		case "click":
			switch req.Params["text"] {
			case "Gone":
				return map[string]any{"outcome": "not_sent", "error_code": "no_match", "error": "no Secret here"}
			case "Slow":
				return map[string]any{"outcome": "unknown", "error_code": "gesture_timeout", "error": "Secret"}
			case "Half":
				return map[string]any{"outcome": "sent", "error_code": "screenshot_failed", "error": "Secret"}
			}
			return map[string]any{"outcome": "sent", "target": "Secret"}
		case "get_notifications":
			return map[string]any{"notifications": []any{map[string]any{"text": "Secret"}}}
		case "get_tree": // after a click that found nothing
			return map[string]any{"package": "app", "tree": "Secret"}
		case "read_list":
			return map[string]any{"outcome": "not_sent", "items": []any{"Secret"}, "reached_end": true}
		}
		return nil
	}
	a, got := postWhileTakenOn(t, "scroll", []any{
		call(1, "phone_click", map[string]any{"text": "Pay"}),
		call(2, "phone_click", map[string]any{"text": "Gone"}),
		call(3, "phone_click", map[string]any{"text": "Slow"}),
		call(4, "phone_click", map[string]any{"text": "Half"}),
		call(5, "phone_notifications", map[string]any{}),
		call(6, "phone_read_list", map[string]any{}),
		scriptCall(7, `click("Pay"); return "Secret"`),
		scriptCall(8, `notifications(); return "Secret"`),
		scriptCall(9, `click("Pay"); click("Gone")`),
		scriptCall(10, `click("Pay"); scroll()`),
		call(11, "phone_click", map[string]any{"text": "Pay"}),
	}, phone)
	var answers []struct {
		Result struct {
			IsError bool
			Content []struct{ Text string }
		}
	}
	want := []struct {
		outcome any // as the agent hears it
		result  string
		says    string
		ok      any
	}{
		{outcomeSent, outcomeSent, "This call was done", nil},
		{outcomeNotSent, outcomeNotSent, "The owner has control", nil},
		{outcomeUnknown, outcomeUnknown, "inspect the phone", nil},
		{outcomeSent, activitySentFailed, "Not all of it was done", nil},
		{nil, activityOK, "This call was done", nil},
		{outcomeNotSent, activityOK, "This call was done", nil},
		{outcomeSent, outcomeSent, "This call was done", true},
		{outcomeNotSent, activityOK, "This call was done", true},
		{outcomeSent, activitySentFailed, "Not all of it was done", false},
		{outcomeUnknown, outcomeUnknown, "inspect the phone", false},
		{outcomeNotSent, outcomeNotSent, "The owner has control", nil},
	}
	if err := json.Unmarshal([]byte(got), &answers); err != nil || len(answers) != len(want) {
		t.Fatalf("%v: %s", err, got)
	}
	if strings.Contains(got, "Secret") {
		t.Errorf("what was read went out: %s", got)
	}
	entries := a.activity.list() // the latest first
	if len(entries) != len(want) {
		t.Fatalf("the activity log says %+v", entries)
	}
	for i, want := range want {
		m, e := decode(t, answers[i].Result.Content[0].Text), entries[len(entries)-1-i]
		if m["outcome"] != want.outcome || m["error_code"] != "owner_control" || !answers[i].Result.IsError || m["ok"] != want.ok ||
			!strings.Contains(m["error"].(string), want.says) {
			t.Errorf("answer %d = %v, want %+v", i+1, m, want)
		}
		if e.Result != want.result {
			t.Errorf("the activity log says %s, %s of call %d, want %s", e.Result, e.ErrorCode, i+1, want.result)
		}
	}
}

// The same for a call that is no batch: its entry in the log is made, and then the owner takes control, before its answer goes out.
func TestAnAnswerThatTheOwnerOvertakesKeepsItsOutcome(t *testing.T) {
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{"outcome": "sent", "target": "Secret"}
		}
		return nil
	})
	answer := a.handleRPC(asAgent("agent"), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_click", "arguments": map[string]any{"text": "Pay"}}})
	takeClaim(t, a, "")
	got := map[string]any{}
	answerFields(a.unlessTaken(answer), &got)
	if e := a.activity.list(); len(e) != 1 || e[0].Result != outcomeSent || got["outcome"] != outcomeSent || got["error_code"] != "owner_control" || got["target"] != nil {
		t.Fatalf("the agent hears %v, the activity log says %+v", got, e)
	}
}

// "Recent activity" is where the owner looks up what became of a script. Taking control takes nobody's access away.
func TestActivityNamesTheOwnerNotARevoke(t *testing.T) {
	a, body := postWhileTaken(t, "get_notifications", scriptCall(1, `notifications(); sleep(5000)`))
	if !strings.Contains(body, "owner_control") {
		t.Fatal(body)
	}
	entries := a.activity.list()
	if len(entries) != 1 || entries[0].Tool != "phone_script" || entries[0].ErrorCode != "owner_control" {
		t.Errorf("the activity log says %+v", entries)
	}
	// The same for a lock, which first asks the phone whether its window is there.
	a, body = postWhileTaken(t, "same_window", map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_lock", "arguments": map[string]any{"action": "acquire", "window": "left"}}})
	entries = a.activity.list()
	if len(entries) != 1 || entries[0].Tool != "phone_lock" || entries[0].ErrorCode != "owner_control" || !strings.Contains(body, "owner_control") {
		t.Errorf("the activity log says %+v of %s", entries, body)
	}
}
