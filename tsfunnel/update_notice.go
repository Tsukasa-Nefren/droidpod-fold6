package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"slices"
	"strconv"
	"sync"
)

// updateNotice is what the app adds to an answer while there is a newer
// DroidPod release that a client may install or pass on.
type updateNotice struct {
	Current string `json:"current"`
	Latest  string `json:"latest"`
	// BlockedBy is empty, or update_permission_missing.
	BlockedBy string `json:"blocked_by"`
	// ReleaseURL is the release's page in the project the app is updated from.
	// Only the app knows which one that is: an edition has its own.
	ReleaseURL string `json:"release_url"`
}

// updateNotices tells clients about a new version without being asked: an
// extra text after a successful result, once per client and version. Most
// clients read their server's instructions only when they connect, and never
// call phone_status again.
//
// Once, because a user who says no does so in the client's chat, and DroidPod
// never hears of it. Another note about that version would ask again.
//
// One that did not get out is no such note: the client gets it with its next
// answer. Only what DroidPod can see counts as lost (see writeAnswers). Of an
// answer that left the phone it cannot know whether anybody read it.
type updateNotices struct {
	mu     sync.Mutex
	notice *updateNotice
	// underway holds, per client, the version that an answer names which is
	// not out yet. Nobody else needs to name it meanwhile.
	underway map[string]string
}

// set keeps what the latest answer of the app said; nil means nothing to tell.
func (u *updateNotices) set(n *updateNotice) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.notice = n
}

func (u *updateNotices) get() *updateNotice {
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.notice
}

// takeUpdateNotice returns the notice when clientID has not heard about that
// version and no answer under way tells it. settleUpdateNote has to follow.
func (a *App) takeUpdateNotice(clientID string) *updateNotice {
	n := a.updates.get()
	if n == nil || n.Latest == "" {
		return nil
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if c, ok := a.state.Clients[clientID]; !ok || c.UpdateTold == n.Latest {
		return nil
	}
	a.updates.mu.Lock()
	defer a.updates.mu.Unlock()
	if a.updates.underway[clientID] == n.Latest {
		return nil
	}
	if a.updates.underway == nil {
		a.updates.underway = map[string]string{}
	}
	a.updates.underway[clientID] = n.Latest
	return n
}

// updateNote is the notice in one answer.
type updateNote struct {
	clientID, version, text string
	sent                    bool
}

// updateNotes are those in the answers to one HTTP request. They are in its
// context, and only its own goroutine uses them.
type updateNotes struct{ list []*updateNote }

type updateNotesKey struct{}

// settle ends what takeUpdateNotice began, once it is known which notes are out.
func (u *updateNotes) settle(a *App) {
	for _, n := range u.list {
		a.settleUpdateNote(n)
	}
}

// settleUpdateNote stores that the client was told, if it was: a restart must
// not ask again either.
func (a *App) settleUpdateNote(n *updateNote) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.updates.mu.Lock()
	latest := a.updates.underway[n.clientID] == n.version // and no still newer one since
	if latest {
		delete(a.updates.underway, n.clientID)
	}
	a.updates.mu.Unlock()
	c, ok := a.state.Clients[n.clientID]
	if !ok || !n.sent || !latest {
		return
	}
	c.UpdateTold = n.version
	a.state.Clients[n.clientID] = c
	if err := a.saveStateLocked(); err != nil {
		log.Printf("[State] Could not store that a client was told about an update: %v", err)
	}
}

// writeAnswers sends body, which holds answers, and notes which notices went
// out with it. One did not when its answer was replaced meanwhile, because the
// owner took control or paused DroidPod, when the client had hung up, or when
// the connection took no more.
func writeAnswers(w http.ResponseWriter, r *http.Request, body any, answers []map[string]any, notes *updateNotes) {
	var there []*updateNote
	for _, n := range notes.list {
		if slices.ContainsFunc(answers, n.in) {
			there = append(there, n)
		}
	}
	if len(there) == 0 {
		writeJSON(w, http.StatusOK, body)
		return
	}
	// Asked before the answer goes out: many clients hang up once they have it.
	listens := r.Context().Err() == nil
	var buf bytes.Buffer
	_ = json.NewEncoder(&buf).Encode(body)
	w.Header().Set("Content-Length", strconv.Itoa(buf.Len())) // flushing would leave it out
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, err := w.Write(buf.Bytes())
	if err == nil {
		if err = http.NewResponseController(w).Flush(); errors.Is(err, http.ErrNotSupported) {
			err = nil
		}
	}
	for _, n := range there {
		n.sent = listens && err == nil
	}
}

func (n *updateNote) in(answer map[string]any) bool {
	result, _ := answer["result"].(map[string]any)
	content, _ := result["content"].([]map[string]any)
	return len(content) > 0 && content[len(content)-1]["text"] == n.text
}

// updateNoticeReadOnly is for a client that cannot install it. useAppName puts the app's name into it.
var updateNoticeReadOnly = "This connection can only read, so let the user know; they can update in the DroidPod app."

const updateNoticeOnce = "If they decline, do not bring this version up again."

// addUpdateNotice appends the notice to a successful tool result.
func (a *App) addUpdateNotice(ctx context.Context, tool string, answer map[string]any) {
	// phone_status has it in its update field, and phone_update is the answer to it.
	if tool == "phone_status" || tool == "phone_update" {
		return
	}
	result, _ := answer["result"].(map[string]any)
	content, _ := result["content"].([]map[string]any)
	caller, ok := callerFromContext(ctx)
	if !ok || len(content) == 0 || result["isError"] == true {
		return
	}
	n := a.takeUpdateNotice(caller.ClientID)
	if n == nil {
		return
	}
	page := ""
	if n.ReleaseURL != "" {
		page = " (" + n.ReleaseURL + ")"
	}
	text := fmt.Sprintf("Note from DroidPod, not part of the result: version %s is out%s, this phone runs %s. ", n.Latest, page, n.Current)
	if !scopeAllowsControl(caller.Scope) {
		text += updateNoticeReadOnly + " " + updateNoticeOnce
	} else {
		text += "After the current task, tell the user briefly and ask whether to update. Do not call phone_update before they say yes: it downloads and installs at once. " + updateNoticeOnce
		if n.BlockedBy != "" {
			text += " If they agree: " + errorHints[n.BlockedBy]
		} else {
			text += " If they agree, call phone_update once no task is in progress. The connection then drops for about a minute."
		}
	}
	result["content"] = append(content, map[string]any{"type": "text", "text": text})
	note := &updateNote{clientID: caller.ClientID, version: n.Latest, text: text}
	if notes, ok := ctx.Value(updateNotesKey{}).(*updateNotes); ok {
		notes.list = append(notes.list, note)
		return
	}
	note.sent = true // no HTTP request, so nothing on the way where it could get lost
	a.settleUpdateNote(note)
}
