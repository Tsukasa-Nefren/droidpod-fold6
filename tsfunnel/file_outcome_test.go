package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"testing"
)

// What became of an upload whose answer was lost is not known: the file may be on the phone. "Recent activity" has to
// say so, and may say not_sent only where that is certain.
func TestTheLogSaysWhatIsKnownOfAnUpload(t *testing.T) {
	for name, c := range map[string]struct {
		app             http.HandlerFunc // nil: nobody listens
		status          int
		result, errCode string
	}{
		"the connection breaks after the file went out": {
			app:    func(http.ResponseWriter, *http.Request) { panic(http.ErrAbortHandler) },
			status: http.StatusBadGateway, result: outcomeUnknown, errCode: "bridge_interrupted",
		},
		"the answer cannot be read": {
			app:    func(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, "no json") },
			status: http.StatusBadGateway, result: outcomeUnknown, errCode: "bridge_bad_response",
		},
		"the app refuses it": {
			app: func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusServiceUnavailable)
				_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "error_code": "paused"})
			},
			status: http.StatusServiceUnavailable, result: outcomeNotSent, errCode: "paused",
		},
		"nobody listens": {status: http.StatusBadGateway, result: outcomeNotSent, errCode: "bridge_unreachable"},
		"the app has it": {
			app: func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusCreated)
				_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "file_id": "file_1"})
			},
			status: http.StatusCreated, result: outcomeSent,
		},
	} {
		t.Run(name, func(t *testing.T) {
			app, _, srv := newTestApp(t)
			if c.app != nil {
				bridge := linkedBridge("secret", c.app)
				t.Cleanup(bridge.Close)
				app.localRPCURL = bridge.URL + "/rpc"
			}
			req, _ := http.NewRequest(http.MethodPost, srv.URL+"/files", bytes.NewReader(testPNG1x1))
			req.Header.Set("Authorization", "Bearer "+seedToken(app, "client_a", "A", scopeFull))
			req.Header.Set("Content-Type", "image/png")
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			resp.Body.Close()
			if resp.StatusCode != c.status {
				t.Errorf("status %d, want %d", resp.StatusCode, c.status)
			}
			entries := app.activity.list()
			if len(entries) != 1 || entries[0].Detail != "upload" || entries[0].Result != c.result || entries[0].ErrorCode != c.errCode {
				t.Errorf("the activity log says %+v, want %s %s", entries, c.result, c.errCode)
			}
		})
	}
}
