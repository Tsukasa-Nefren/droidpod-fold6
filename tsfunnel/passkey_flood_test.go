package main

import (
	"bytes"
	"encoding/base64"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// enrolledPasskey is an app whose owner has saved a passkey and is signed out.
func enrolledPasskey(t *testing.T) (*App, *testPasskey) {
	t.Helper()
	a, _, _ := newTestApp(t)
	a.now = time.Now // the oldest one has to go first
	a.publicBase = passkeyOrigin
	cookie := passkeyCall(t, a, "pair", map[string]string{"pairing_code": testCode}, nil, 200).Cookie
	phone := new(testPasskey)
	passkeyCall(t, a, "register-finish", phone.response(t, passkeyCall(t, a, "register-begin", nil, cookie, 200), true), cookie, 200)
	a.endOwnerSessions("")
	return a, phone
}

// Anyone who reaches the page can ask for a sign-in challenge. However many
// do so while the owner's fingerprint is read, the owner's own one holds.
func TestStrangersDoNotEndTheOwnersPasskeySignIn(t *testing.T) {
	a, phone := enrolledPasskey(t)
	opts := passkeyCall(t, a, "login-begin", nil, nil, 200)
	for range maxPasskeyFlows {
		passkeyCall(t, a, "login-begin", nil, nil, 200)
	}
	if passkeyCall(t, a, "login-finish", phone.response(t, opts, true), nil, 200).Cookie == nil {
		t.Fatal("no owner session")
	}
}

// The same with requests that never pause, and what is kept stays bounded.
func TestPasskeySignInDuringAFlood(t *testing.T) {
	a, phone := enrolledPasskey(t)
	stop := make(chan struct{})
	var asked atomic.Int64
	var strangers sync.WaitGroup
	for range 8 {
		strangers.Go(func() {
			for {
				select {
				case <-stop:
					return
				default:
					passkeyCall(t, a, "login-begin", nil, nil, 200)
					asked.Add(1)
				}
			}
		})
	}
	wait := func(n int64) {
		for from := asked.Load(); asked.Load() < from+n && !t.Failed(); {
		}
	}
	for range 3 {
		wait(maxPasskeyFlows)
		opts := passkeyCall(t, a, "login-begin", nil, nil, 200)
		wait(4 * maxPasskeyFlows) // the owner looks for the right finger
		if passkeyCall(t, a, "login-finish", phone.response(t, opts, true), nil, 200).Cookie == nil {
			t.Error("no owner session")
		}
	}
	close(stop)
	strangers.Wait()
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.passkeyFlows)+len(a.passkeyUsed) > maxPasskeyFlows {
		t.Fatalf("%d sign-ins kept after %d requests, want at most %d", len(a.passkeyFlows)+len(a.passkeyUsed), asked.Load(), maxPasskeyFlows)
	}
}

// The server keeps nothing of a sign-in under way, so what comes back has to
// prove that it is the server's own, still valid, and not used before.
func TestPasskeySignInAcceptsOnlyItsOwnChallengeOnce(t *testing.T) {
	a, phone := enrolledPasskey(t)
	begin := func() passkeyAnswer { return passkeyCall(t, a, "login-begin", nil, nil, 200) }
	finish := func(flow string, opts passkeyAnswer, want int) {
		t.Helper()
		answer := phone.response(t, opts, true)
		answer["flow"] = flow
		passkeyCall(t, a, "login-finish", answer, nil, want)
	}
	mine, other := begin(), begin()
	body, mac, _ := strings.Cut(mine.Flow, ".")
	raw, err := base64.RawURLEncoding.DecodeString(body)
	if err != nil {
		t.Fatal(err)
	}
	later := bytes.Replace(raw, []byte(`"Generation":1`), []byte(`"Generation":2`), 1)
	if bytes.Equal(later, raw) {
		t.Fatalf("no generation in %s", raw)
	}
	for _, flow := range []string{"", ".", body, body + ".", body + "." + mac[1:], "." + mac,
		base64.RawURLEncoding.EncodeToString(later) + "." + mac, other.Flow} {
		finish(flow, mine, 401)
	}
	// A counter that stays at zero, as synced passkeys have it, does not give
	// a repeated answer away: the challenge does.
	phone.counter = 0
	a.state.Passkeys.Keys[0].Authenticator.SignCount = 0
	answer := phone.response(t, mine, true)
	passkeyCall(t, a, "login-finish", answer, nil, 200)
	passkeyCall(t, a, "login-finish", answer, nil, 401)

	// A pause ends what was under way before it.
	a.setPaused(true)
	a.setPaused(false)
	finish(other.Flow, other, 401)
	fresh := begin()
	finish(fresh.Flow, fresh, 200)
}

func TestUsedPasskeySignInsAreBounded(t *testing.T) {
	a, phone := enrolledPasskey(t)
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	a.now = clock.now
	signIn := func(want int) {
		t.Helper()
		passkeyCall(t, a, "login-finish", phone.response(t, passkeyCall(t, a, "login-begin", nil, nil, 200), true), nil, want)
	}
	for range maxPasskeyFlows {
		signIn(200)
	}
	signIn(401)
	if len(a.passkeyUsed) != maxPasskeyFlows {
		t.Fatalf("%d kept, want %d", len(a.passkeyUsed), maxPasskeyFlows)
	}
	clock.t = clock.t.Add(passkeyTTL)
	signIn(200)
	if len(a.passkeyUsed) != 1 {
		t.Fatalf("%d kept after they expired, want 1", len(a.passkeyUsed))
	}
}
