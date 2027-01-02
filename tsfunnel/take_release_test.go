package main

import (
	"context"
	"net/url"
	"testing"
	"time"
)

func asAgent(client string) context.Context {
	return withCaller(context.Background(), rpcCaller{ClientID: client, ClientName: client, Scope: scopeFull})
}

func releaseScreen(t *testing.T, a *App, client string) map[string]any {
	t.Helper()
	text, _ := callTool(t, a, asAgent(client), "phone_release", nil)
	return decode(t, text)
}

// An agent that solved the step itself takes its link back. The owner who opens
// it later must not stop everybody for nothing.
func TestReleaseWithdrawsAnUnusedInvitation(t *testing.T) {
	a := takeTestApp(t, func(q bridgeRequest) any {
		switch q.Action {
		case "release":
			return map[string]bool{"released": true}
		case "status", "click":
			return map[string]any{"screen_on": true, "outcome": "sent"}
		}
		return nil
	})
	key := takeLink(t, a)
	if m := releaseScreen(t, a, "other"); m["invitation_withdrawn"] != nil {
		t.Fatalf("another client withdrew it: %v", m)
	}
	takeDo(t, a, "status", takeMessage{Request: key}, "")
	if m := releaseScreen(t, a, "agent"); m["invitation_withdrawn"] != true || m["released"] != false || m["reason"] != releaseNotHeld {
		t.Fatalf("release: %v", m)
	}
	takeDo(t, a, "status", takeMessage{Request: key}, "request_expired")
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	if text, _ := callTool(t, a, asAgent("agent"), "phone_status", nil); a.take.blocked() || decode(t, text)["take_control"] != nil {
		t.Fatalf("still waiting for the owner: %s", text)
	}
	if m := releaseScreen(t, a, "agent"); m["invitation_withdrawn"] != nil {
		t.Fatalf("nothing was left to withdraw: %v", m)
	}

	key = takeLink(t, a)
	mustCall(t, a, asAgent("agent"), "phone_click", map[string]any{"text": "Next"})
	if m := releaseScreen(t, a, "agent"); m["invitation_withdrawn"] != true || m["released"] != true {
		t.Fatalf("release of the screen: %v", m)
	}
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
}

// The phone has no part in an invitation, so its silence neither keeps one nor hides what became of it.
func TestReleaseWithdrawsAlsoWhenThePhoneDoesNotAgree(t *testing.T) {
	for name, answer := range map[string]map[string]any{
		"refused": {"released": false, "error_code": "protected_ui", "error": "no"},
		"busy":    {"released": false, "error_code": "busy", "error": "no"},
	} {
		t.Run(name, func(t *testing.T) {
			a := takeTestApp(t, func(q bridgeRequest) any {
				if q.Action == "release" {
					return answer
				}
				return map[string]any{"outcome": "sent"}
			})
			key := takeLink(t, a)
			mustCall(t, a, asAgent("agent"), "phone_click", map[string]any{"text": "Next"})
			if m := releaseScreen(t, a, "agent"); m["invitation_withdrawn"] != true || m["released"] == true {
				t.Fatalf("release: %v", m)
			}
			takeDo(t, a, "status", takeMessage{Request: key}, "request_expired")
		})
	}
}

// Once the owner has used the link it is the way back into that turn, and no agent's to take.
func TestReleaseLeavesAnInvitationInUse(t *testing.T) {
	a := takeTestApp(t, nil)
	key := takeLink(t, a)
	view := takeClaim(t, a, key)
	if m := releaseScreen(t, a, "agent"); m["error_code"] != "owner_control" {
		t.Fatalf("release during control: %v", m)
	}
	if a.withdrawTake(rpcCaller{ClientID: "agent"}) {
		t.Fatal("withdrew an invitation in use")
	}
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "release", takeClaim(t, a, key), "")
}

// invite has session ask for the owner, and returns what the link names.
func (r *sessionRig) invite(session string) string {
	r.t.Helper()
	link, err := url.Parse(r.call(session, "phone_request_control", nil)["url"].(string))
	if err != nil || link.Fragment == "" {
		r.t.Fatalf("no invitation: %v %v", link, err)
	}
	return link.Fragment
}

func (r *sessionRig) invited(key string, want bool) {
	r.t.Helper()
	_, code := r.app.takeOperation(context.Background(), "status", "owner", takeMessage{Request: key})
	if (code == "") != want {
		r.t.Fatalf("invitation answers %q, want it open: %v", code, want)
	}
}

func newInviteRig(t *testing.T) *sessionRig {
	r := newSessionRig(t)
	r.app.publicBase = "https://phone.example.com"
	r.app.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: r.clock.t.Add(time.Hour).UnixMilli()}
	return r
}

func TestAgentsOnOneLoginKeepTheirOwnInvitations(t *testing.T) {
	r := newInviteRig(t)
	first, second := r.open(), r.open()
	a := r.invite(first)
	b := r.invite(second)
	r.invited(a, true)
	r.invited(b, true)

	// A new link replaces only the one of the agent that asks again.
	again := r.invite(second)
	r.invited(a, true)
	r.invited(b, false)
	if m := r.call(second, "phone_release", nil); m["invitation_withdrawn"] != true {
		t.Fatalf("release: %v", m)
	}
	r.invited(again, false)
	r.invited(a, true)

	// The first one waits for the owner. Another that starts meanwhile works and is done.
	later := r.open()
	r.sent(later, "phone_click", map[string]any{"text": "Next"})
	if m := r.call(later, "phone_release", nil); m["released"] != true || m["invitation_withdrawn"] != nil {
		t.Fatalf("release: %v", m)
	}
	r.invited(a, true)
	if m := r.call(first, "phone_release", nil); m["invitation_withdrawn"] != true {
		t.Fatalf("release: %v", m)
	}
	r.invited(a, false)
}

// Two threads that were open all along are two agents, also when each has called only once.
func TestTheFirstCallOfAnAgentWithdrawsNothingOfAnother(t *testing.T) {
	r := newInviteRig(t)
	first, second := r.open(), r.open()
	key := r.invite(first)
	if m := r.call(second, "phone_release", nil); m["invitation_withdrawn"] != nil {
		t.Fatalf("release: %v", m)
	}
	r.invited(key, true)
}

// Two chats of a client that opens a session for every call look the same from here. None may take the other's link.
func TestALinkOfAnotherSessionRunsOutByItself(t *testing.T) {
	r := newInviteRig(t)
	key := r.invite(r.open())
	r.sent(r.open(), "phone_click", map[string]any{"text": "Next"})
	if m := r.call(r.open(), "phone_release", nil); m["released"] != true || m["invitation_withdrawn"] != nil {
		t.Fatalf("release: %v", m)
	}
	r.invited(key, true)
	r.clock.t = r.clock.t.Add(takeRequestTTL)
	r.invited(key, false)
}

func TestOneLoginCannotUseUpTheRoomForInvitations(t *testing.T) {
	r := newInviteRig(t)
	for range maxTakeRequestsPerLogin {
		r.invite(r.open())
	}
	if m := r.call(r.open(), "phone_request_control", nil); m["error_code"] != "busy" {
		t.Fatalf("one more: %v", m)
	}
	if m := r.app.requestTake(1, rpcCaller{ClientID: "another"}); m["result"].(map[string]any)["isError"] == true {
		t.Fatalf("another login: %v", m)
	}
}
