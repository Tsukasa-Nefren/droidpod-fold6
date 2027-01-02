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
	asked := make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != action {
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
// lost access, and a list of tools is still one.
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
	for i, outcome := range []string{"", outcomeUnknown, outcomeNotSent, ""} {
		got := answers[i]
		if got.ID != i+1 || got.Error != nil {
			t.Errorf("answer %d: id %d, error %v", i+1, got.ID, got.Error)
		} else if outcome == "" {
			if len(got.Result.Tools) != len(publishedTools) || got.Result.Content != nil {
				t.Errorf("answer %d is no list of tools: %v", i+1, got.Result.Content)
			}
		} else if len(got.Result.Content) != 1 {
			t.Errorf("answer %d has no content", i+1)
		} else if m := decode(t, got.Result.Content[0].Text); m["error_code"] != "owner_control" || m["outcome"] != outcome {
			t.Errorf("answer %d = %v, want %s", i+1, m, outcome)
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
