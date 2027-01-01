package main

import (
	"context"
	"fmt"
	"log"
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
type updateNotices struct {
	mu     sync.Mutex
	notice *updateNotice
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
// version, and stores that it has now: a restart must not ask again either.
func (a *App) takeUpdateNotice(clientID string) *updateNotice {
	n := a.updates.get()
	if n == nil || n.Latest == "" {
		return nil
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	c, ok := a.state.Clients[clientID]
	if !ok || c.UpdateTold == n.Latest {
		return nil
	}
	c.UpdateTold = n.Latest
	a.state.Clients[clientID] = c
	if err := a.saveStateLocked(); err != nil {
		log.Printf("[State] Could not store that a client was told about an update: %v", err)
	}
	return n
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
}
