package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// newNoticeServer is newUpdateApp with a newer version out. post calls tools the way client a does, several as a batch.
func newNoticeServer(t *testing.T, handle func(req bridgeRequest) any) (app *App, post func(w http.ResponseWriter, ctx context.Context, tools ...string)) {
	t.Helper()
	app, _ = newUpdateApp(t, func() any {
		return map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": ""}
	}, func(req bridgeRequest) any {
		if strings.HasPrefix(req.Action, "take_") {
			return map[string]any{"ok": true}
		}
		if out := handle(req); out != nil {
			return out
		}
		return map[string]any{"apps": []any{}}
	})
	t.Cleanup(app.take.interrupt)
	app.publicBase = "https://phone.example.com"
	app.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	app.state.Tokens[tokenHash("example")] = TokenRecord{ClientID: "a", Scope: scopeFull}
	return app, func(w http.ResponseWriter, ctx context.Context, tools ...string) {
		var batch []any
		for i, tool := range tools {
			batch = append(batch, map[string]any{"jsonrpc": "2.0", "id": i + 1, "method": "tools/call",
				"params": map[string]any{"name": tool, "arguments": map[string]any{}}})
		}
		body := any(batch)
		if len(batch) == 1 {
			body = batch[0]
		}
		r := httptest.NewRequest("POST", app.publicBase+"/mcp", strings.NewReader(string(compactJSON(body)))).WithContext(ctx)
		r.Header.Set("Authorization", "Bearer example")
		app.ServeHTTP(w, r)
	}
}

const noticeText = "version 0.8.0 is out"

// brokenWriter is the connection of a client that is gone when the answer comes.
type brokenWriter struct{ *httptest.ResponseRecorder }

func (brokenWriter) Write([]byte) (int, error) { return 0, errors.New("broken pipe") }
func (brokenWriter) FlushError() error         { return errors.New("broken pipe") }

// A note that never left the phone was not given: the client hears of the version with its next answer, and only once.
func TestANoteThatWasNotDeliveredIsGivenAgain(t *testing.T) {
	for name, lose := range map[string]func(t *testing.T, app *App, post func(http.ResponseWriter, context.Context, ...string), asked, goOn chan struct{}) string{
		"the owner takes control during a batch": func(t *testing.T, app *App, post func(http.ResponseWriter, context.Context, ...string), asked, goOn chan struct{}) string {
			w, answered := httptest.NewRecorder(), make(chan struct{})
			go func() { post(w, context.Background(), "phone_list_apps", "phone_notifications"); close(answered) }()
			<-asked
			close(goOn)
			view := takeClaim(t, app, "")
			<-answered
			takeDo(t, app, "release", view, "")
			return w.Body.String()
		},
		"DroidPod is paused during a batch": func(t *testing.T, app *App, post func(http.ResponseWriter, context.Context, ...string), asked, goOn chan struct{}) string {
			w, answered := httptest.NewRecorder(), make(chan struct{})
			go func() { post(w, context.Background(), "phone_list_apps", "phone_notifications"); close(answered) }()
			<-asked
			app.setPaused(true)
			close(goOn)
			<-answered
			app.setPaused(false)
			return w.Body.String()
		},
		"the client hangs up during a batch": func(t *testing.T, app *App, post func(http.ResponseWriter, context.Context, ...string), asked, goOn chan struct{}) string {
			ctx, hangUp := context.WithCancel(context.Background())
			answered := make(chan struct{})
			go func() {
				post(httptest.NewRecorder(), ctx, "phone_list_apps", "phone_notifications")
				close(answered)
			}()
			<-asked
			hangUp()
			close(goOn)
			<-answered
			return ""
		},
		"the connection is broken": func(t *testing.T, app *App, post func(http.ResponseWriter, context.Context, ...string), asked, goOn chan struct{}) string {
			post(brokenWriter{httptest.NewRecorder()}, context.Background(), "phone_list_apps")
			return ""
		},
	} {
		t.Run(name, func(t *testing.T) {
			asked, goOn := make(chan struct{}), make(chan struct{})
			app, post := newNoticeServer(t, func(req bridgeRequest) any {
				if req.Action == "get_notifications" {
					close(asked)
					<-goOn
					return map[string]any{"notifications": []any{}}
				}
				return nil
			})
			if got := lose(t, app, post, asked, goOn); strings.Contains(got, noticeText) {
				t.Fatalf("the note was not lost: %s", got)
			}
			// A restart in between must not make it count either.
			restarted := newApp(filepath.Dir(app.statePath), app.localRPCURL, "secret")
			restarted.loadState()
			if c := restarted.state.Clients["a"]; c.UpdateTold != "" {
				t.Errorf("what was lost is stored as told: %q", c.UpdateTold)
			}
			for i, want := range []int{1, 0, 0} {
				w := httptest.NewRecorder()
				post(w, context.Background(), "phone_list_apps")
				if n := strings.Count(w.Body.String(), noticeText); n != want {
					t.Errorf("answer %d after it has the note %d times, want %d: %s", i+1, n, want, w.Body.String())
				}
			}
		})
	}
}

// Calls that run side by side, in a batch or not, carry it once: until one is known to be lost, it is on its way.
func TestANoteOnItsWayIsNotGivenTwice(t *testing.T) {
	asked, goOn := make(chan struct{}), make(chan struct{})
	_, post := newNoticeServer(t, func(req bridgeRequest) any {
		if req.Action == "get_notifications" {
			close(asked)
			<-goOn
			return map[string]any{"notifications": []any{}}
		}
		return nil
	})
	first, answered := httptest.NewRecorder(), make(chan struct{})
	go func() {
		post(first, context.Background(), "phone_list_apps", "phone_list_apps", "phone_notifications")
		close(answered)
	}()
	<-asked
	beside := httptest.NewRecorder()
	post(beside, context.Background(), "phone_list_apps")
	close(goOn)
	<-answered
	if n, m := strings.Count(first.Body.String(), noticeText), strings.Count(beside.Body.String(), noticeText); n != 1 || m != 0 {
		t.Errorf("the batch has the note %d times and the call beside it %d times, want 1 and 0", n, m)
	}
}

// Over a real connection the note counts once the answer is out, and the answer is framed like any other.
func TestANoteThatWasDeliveredIsNotGivenAgain(t *testing.T) {
	app, _ := newNoticeServer(t, func(bridgeRequest) any { return nil })
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	// Many clients hang up as soon as they have their answer.
	client := &http.Client{Transport: &http.Transport{DisableKeepAlives: true}}
	for i, want := range []int{1, 0, 0} {
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_list_apps","arguments":{}}}`))
		req.Header.Set("Authorization", "Bearer example")
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || resp.ContentLength != int64(len(body)) || resp.Header.Get("Content-Type") != "application/json; charset=utf-8" {
			t.Errorf("answer %d: %v, length %d for %d bytes, %v", i+1, err, resp.ContentLength, len(body), resp.Header)
		}
		if n := strings.Count(string(body), noticeText); n != want {
			t.Errorf("answer %d has the note %d times, want %d", i+1, n, want)
		}
	}
	restarted := newApp(filepath.Dir(app.statePath), app.localRPCURL, "secret")
	restarted.loadState()
	if got := restarted.state.Clients["a"].UpdateTold; got != "0.8.0" {
		t.Errorf("stored as told: %q", got)
	}
}
