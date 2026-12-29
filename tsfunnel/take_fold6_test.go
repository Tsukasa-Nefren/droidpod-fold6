package main

import (
	"context"
	"testing"
)

// Locks and leases on one window, which the original does not have, end with a handoff like the one on the whole screen.
func TestTakeEndsWindowLeasesAndLocks(t *testing.T) {
	a := takeTestApp(t, nil)
	left := rpcCaller{ClientID: "left", ClientName: "Left"}
	if _, _, conflict := a.lease.acquireScope(left, "phone_click", screenControl, "window left", false, nil); conflict != nil {
		t.Fatal(conflict)
	}
	if _, conflict := a.lease.acquireSessionLock(rpcCaller{ClientID: "right"}, "window right", "b", 0, nil); conflict != nil {
		t.Fatal(conflict)
	}
	view := takeClaim(t, a, "")
	if a.lease.holds("left", "window left") || len(a.lease.locksSnapshot("right")) != 0 {
		t.Fatal("an agent still holds a window that the owner has")
	}
	takeDo(t, a, "release", view, "")
	if locks := a.lease.locksSnapshot("right"); len(locks) != 0 {
		t.Fatalf("a lock came back: %v", locks)
	}
}

// Coordinates and window names mean nothing to the phone after a handoff that it could check. So no agent goes on from what
// it saw before, in the window it knows either.
func TestAgentsLookAgainAfterTheOwner(t *testing.T) {
	clicks := 0
	a := takeTestApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.example.app", "text": "[1] Button"}}
		case "click":
			clicks++
			return map[string]any{"outcome": "sent"}
		}
		return nil
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "agent", Scope: scopeFull})
	click := map[string]any{"x": 10, "y": 10, "return_tree": false}
	inWindow := map[string]any{"x": 10, "y": 10, "return_tree": false, "window": "com.example.app"}
	look := func(window any) {
		t.Helper()
		args := map[string]any{}
		if window != nil {
			args["window"] = window
		}
		if text, failed := callTool(t, a, ctx, "phone_get_tree", args); failed {
			t.Fatal(text)
		}
	}
	for _, args := range []map[string]any{click, inWindow} {
		look(args["window"])
		if text, failed := callTool(t, a, ctx, "phone_click", args); failed {
			t.Fatal(text)
		}
		before := clicks
		takeDo(t, a, "release", takeClaim(t, a, ""), "")
		text, _ := callTool(t, a, ctx, "phone_click", args)
		if m := decode(t, text); m["error_code"] != codeScreenUsed || m["outcome"] != outcomeNotSent || clicks != before {
			t.Fatalf("a click by what was there before the owner: %s", text)
		}
		look(args["window"])
		if text, failed := callTool(t, a, ctx, "phone_click", args); failed || clicks != before+1 {
			t.Fatalf("after another look: %s", text)
		}
	}
}
