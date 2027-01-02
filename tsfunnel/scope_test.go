package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

func TestNormalizeScope(t *testing.T) {
	cases := map[string]string{
		"":                             scopeFull,
		"phone:read phone:control":     scopeFull,
		"phone:control":                scopeFull,
		"phone:control phone:read":     scopeFull,
		"phone:read":                   scopeRead,
		"  phone:read  ":               scopeRead,
		"phone:read offline_access":    scopeRead,
		"openid profile":               scopeFull,
		"phone:read <b>phone:root</b>": scopeRead,
	}
	for raw, want := range cases {
		if got := normalizeScope(raw); got != want {
			t.Errorf("normalizeScope(%q) = %q, want %q", raw, got, want)
		}
	}
	if scopeAllowsControl(scopeRead) {
		t.Error("a read-only scope allows control")
	}
	for _, stored := range []string{"", scopeFull, scopeControl, "something-else"} {
		if !scopeAllowsControl(stored) {
			t.Errorf("stored scope %q lost control; only an explicit read-only grant may", stored)
		}
	}
}

// A token approved for phone:read alone lists and reaches only the reading
// tools. Nothing that changes the phone gets as far as the bridge.
func TestReadOnlyScopeCannotControl(t *testing.T) {
	var sent atomic.Int32
	app := newBridgeApp(t, func(req bridgeRequest) any {
		sent.Add(1)
		return map[string]any{"action": req.Action}
	})
	reader := withCaller(context.Background(), rpcCaller{ClientID: "client_r", ClientName: "Reader", Scope: scopeRead})
	driver := withCaller(context.Background(), rpcCaller{ClientID: "client_d", ClientName: "Driver", Scope: scopeFull})

	list := func(ctx context.Context) map[string]bool {
		resp := app.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
		names := map[string]bool{}
		for _, tool := range resp["result"].(map[string]any)["tools"].([]map[string]any) {
			name := tool["name"].(string)
			names[name] = true
			if name == "phone_status" || name == "phone_update" {
				checkConnectionHelp(t, name, tool["description"].(string))
			}
		}
		return names
	}
	readerTools, driverTools := list(reader), list(driver)
	if len(driverTools) != len(toolActions) {
		t.Fatalf("a full token lists %d tools, want %d", len(driverTools), len(toolActions))
	}
	for name, spec := range toolActions {
		if readerTools[name] == spec.mutating {
			t.Errorf("read-only tools/list: %s listed=%v, mutating=%v", name, readerTools[name], spec.mutating)
		}
	}

	args := map[string]map[string]any{
		"phone_black_screen":       {"action": "on"},
		"phone_click":              {"node_id": "n1"},
		"phone_clipboard":          {"action": "read"},
		"phone_files":              {"action": "copy", "source": "file_example", "destination": "gallery"},
		"phone_type":               {"text": "hello"},
		"phone_scroll":             {"direction": "down"},
		"phone_drag":               {"x1": 10, "y1": 20, "x2": 100, "y2": 200},
		"phone_pinch":              {"scale": 2.0},
		"phone_key":                {"key": "enter"},
		"phone_global_action":      {"action": "home"},
		"phone_open_app":           {"package": "com.example"},
		"phone_open_url":           {"url": "https://example.com"},
		"phone_share":              {"app": "Notes", "text": "hello"},
		"phone_reply_notification": {"key": "k", "text": "ok"},
		"phone_read_list":          {"direction": "down"},
		"phone_update":             {},
		"phone_lock":               {"action": "acquire"},

		"phone_notification_action": {"notification_key": "k~1", "action": "dismiss"},
		"phone_request_control":    {},
	}
	for name, spec := range toolActions {
		if !spec.mutating {
			continue
		}
		if _, ok := args[name]; !ok {
			t.Fatalf("no arguments for mutating tool %s; add them to this test", name)
		}
		before := sent.Load()
		text, isError := callTool(t, app, reader, name, args[name])
		out := decode(t, text)
		if !isError || out["error_code"] != "insufficient_scope" || out["outcome"] != outcomeNotSent {
			t.Errorf("%s with a read-only token: isError=%v %v, want not_sent insufficient_scope", name, isError, out)
		}
		if hint, _ := out["hint"].(string); !strings.Contains(hint, scopeControl) {
			t.Errorf("%s: hint %q does not say which scope is missing", name, hint)
		}
		if sent.Load() != before {
			t.Errorf("%s with a read-only token reached the phone", name)
		}
	}

	before := sent.Load()
	if text, isError := callTool(t, app, reader, "phone_status", map[string]any{}); isError {
		t.Errorf("phone_status with a read-only token failed: %s", text)
	}
	if text, isError := callTool(t, app, driver, "phone_open_url", args["phone_open_url"]); isError {
		t.Errorf("phone_open_url with a full token failed: %s", text)
	}
	if sent.Load() == before {
		t.Error("allowed calls did not reach the phone")
	}
}

// The scope travels from the consent form to the token and survives a refresh.
func TestScopeIsGrantedShownAndKept(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	issue := func(scope string) (access, refresh, granted string) {
		t.Helper()
		form := authorizeForm(clientID, testCode)
		if scope == "" {
			form.Del("scope")
		} else {
			form.Set("scope", scope)
		}
		resp, body := postAuthorize(t, srv, form)
		if resp.StatusCode != http.StatusFound {
			t.Fatalf("approve scope %q: status %d, body %s", scope, resp.StatusCode, body)
		}
		loc, _ := url.Parse(resp.Header.Get("Location"))
		status, out := exchange(t, srv, url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {loc.Query().Get("code")},
			"code_verifier": {testVerifier},
			"client_id":     {clientID},
			"redirect_uri":  {testRedirect},
		})
		if status != http.StatusOK {
			t.Fatalf("exchange scope %q: status %d %v", scope, status, out)
		}
		access, _ = out["access_token"].(string)
		refresh, _ = out["refresh_token"].(string)
		granted, _ = out["scope"].(string)
		return
	}
	click := func(token string) (int, map[string]any) {
		t.Helper()
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_global_action","arguments":{"action":"home"}}}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		result, _ := out["result"].(map[string]any)
		content, _ := result["content"].([]any)
		if len(content) == 0 {
			t.Fatalf("no tool result in %v", out)
		}
		var payload map[string]any
		_ = json.Unmarshal([]byte(content[0].(map[string]any)["text"].(string)), &payload)
		return resp.StatusCode, payload
	}

	access, refresh, granted := issue("phone:read unknown:thing")
	if granted != scopeRead {
		t.Fatalf("granted scope = %q, want %q", granted, scopeRead)
	}
	if status, out := click(access); status != http.StatusOK || out["error_code"] != "insufficient_scope" {
		t.Fatalf("read-only token: status %d %v, want insufficient_scope", status, out)
	}
	status, out := exchange(t, srv, url.Values{
		"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {clientID},
	})
	refreshed, _ := out["access_token"].(string)
	if status != http.StatusOK || refreshed == "" || out["scope"] != scopeRead {
		t.Fatalf("refresh: status %d %v, want the same read-only scope", status, out)
	}
	if _, out := click(refreshed); out["error_code"] != "insufficient_scope" {
		t.Fatalf("refreshed read-only token gained control: %v", out)
	}

	// No scope at all, and the scope every current client sends, both keep
	// full access. The bridge is not running in this test, so a call that is
	// let through fails later, with another code.
	for _, scope := range []string{"", "phone:read phone:control"} {
		access, _, granted := issue(scope)
		if granted != scopeFull {
			t.Errorf("scope %q granted %q, want %q", scope, granted, scopeFull)
		}
		if _, out := click(access); out["error_code"] == "insufficient_scope" || out["error_code"] == nil {
			t.Errorf("scope %q: %v, want the call let through to the (absent) bridge", scope, out)
		}
	}
}

func TestConsentPageSaysWhatTheScopeAllows(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	page := func(scope string) string {
		form := authorizeForm(clientID, "")
		form.Del("pairing_code")
		form.Set("scope", scope)
		resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var b strings.Builder
		buf := make([]byte, 4096)
		for {
			n, err := resp.Body.Read(buf)
			b.Write(buf[:n])
			if err != nil {
				break
			}
		}
		return b.String()
	}
	readOnly := page("phone:read")
	if !strings.Contains(readOnly, "cannot tap") || strings.Contains(readOnly, "phone:control") || strings.Contains(readOnly, `name="grant_scope"`) || strings.Contains(readOnly, "autofocus") {
		t.Errorf("read-only consent page does not describe a read-only grant, offers widening, or autofocuses on initial load:\n%s", readOnly)
	}
	full := page("phone:read phone:control <script>")
	if !strings.Contains(full, "read and control the screen") || !strings.Contains(full, `name="grant_scope"`) || strings.Contains(full, "<script>") || strings.Contains(full, "&lt;script") || strings.Contains(full, "autofocus") {
		t.Errorf("full consent page is wrong, shows an unknown scope, or autofocuses on initial load:\n%s", full)
	}
}

func TestResolveGrantedScope(t *testing.T) {
	cases := []struct {
		req, chosen, want string
		ok                bool
	}{
		{scopeFull, "", scopeFull, true},
		{scopeFull, scopeFull, scopeFull, true},
		{scopeFull, scopeRead, scopeRead, true},
		{scopeFull, "  " + scopeRead + "  ", scopeRead, true},
		{scopeFull, "unknown", "", false},
		{scopeFull, scopeControl, "", false},
		{scopeRead, "", scopeRead, true},
		{scopeRead, scopeRead, scopeRead, true},
		{scopeRead, scopeFull, "", false},
		{scopeRead, scopeControl, "", false},
		{scopeRead, "unknown", "", false},
		{"", scopeRead, scopeRead, true},
	}
	for _, tc := range cases {
		got, ok := resolveGrantedScope(tc.req, tc.chosen)
		if got != tc.want || ok != tc.ok {
			t.Errorf("resolveGrantedScope(%q, %q) = (%q, %v), want (%q, %v)", tc.req, tc.chosen, got, ok, tc.want, tc.ok)
		}
	}
}

// Declining tells the client, and is otherwise as if the page had been closed.
func TestConsentCanBeDeclined(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect, "myapp://callback?from=droidpod")
	q := authorizeForm(clientID, "")
	q.Del("pairing_code")
	for lang, label := range map[string]string{"en": "Decline", "ko": "거절", "es": "Rechazar", "zh-CN": "拒绝"} {
		req, _ := http.NewRequest(http.MethodGet, srv.URL+"/oauth/authorize?"+q.Encode(), nil)
		req.Header.Set("Accept-Language", lang)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		page := string(b)
		// The field for the code is required, and Enter in it must go on meaning Approve.
		approve, decline := strings.Index(page, `<button type="submit">`), strings.Index(page, `name="deny" value="1" formnovalidate>`+label+`</button>`)
		if approve < 0 || decline < approve || strings.Count(page, `name="deny"`) != 1 {
			t.Errorf("%s: no button to decline after the one to approve:\n%s", lang, page)
		}
	}

	decline := func(change func(url.Values)) *http.Response {
		t.Helper()
		form := authorizeForm(clientID, "")
		form.Set("deny", "1")
		if change != nil {
			change(form)
		}
		resp, _ := postAuthorize(t, srv, form)
		return resp
	}
	declined := func(resp *http.Response, target, state string) {
		t.Helper()
		loc, err := url.Parse(resp.Header.Get("Location"))
		if err != nil || resp.StatusCode != http.StatusFound || !strings.HasPrefix(loc.String(), target) {
			t.Fatalf("declined: status %d, location %q", resp.StatusCode, loc)
		}
		if q := loc.Query(); q.Get("error") != "access_denied" || q.Get("state") != state || q.Has("state") != (state != "") || q.Has("code") {
			t.Fatalf("the client was told %v", q)
		}
	}
	declined(decline(nil), testRedirect, "state-xyz")
	declined(decline(func(f url.Values) { f.Del("state") }), testRedirect, "")
	declined(decline(func(f url.Values) { f.Set("redirect_uri", "myapp://callback?from=droidpod") }), "myapp://callback?", "state-xyz")
	// Whatever else is in the form: a right or a wrong code, a ticked box, a choice of access.
	resp := decline(func(f url.Values) {
		f.Set("pairing_code", testCode)
		f.Set("remember_owner", "1")
		f.Set("grant_scope", scopeFull)
	})
	declined(resp, testRedirect, "state-xyz")
	if c := ownerCookie(resp); c != nil {
		t.Errorf("declining signed the browser in: %v", c)
	}
	for range pairingFreeAttempts + 1 {
		declined(decline(func(f url.Values) { f.Set("pairing_code", "111111") }), testRedirect, "state-xyz")
	}
	app.mu.Lock()
	codes, failures := len(app.authCodes), app.pairFailures
	app.mu.Unlock()
	if codes != 0 || failures != 0 {
		t.Errorf("declining left %d codes and %d wrong tries behind", codes, failures)
	}

	// It sends nobody to an address that is not the client's, and nothing unclear counts as a no.
	for name, change := range map[string]func(url.Values){
		"another address": func(f url.Values) { f.Set("redirect_uri", "https://evil.example/callback") },
		"unknown client":  func(f url.Values) { f.Set("client_id", "client_unknown") },
		"no PKCE":         func(f url.Values) { f.Del("code_challenge") },
		"twice":           func(f url.Values) { f["deny"] = []string{"1", "0"} },
	} {
		if resp := decline(change); resp.StatusCode != http.StatusBadRequest || resp.Header.Get("Location") != "" {
			t.Errorf("%s: status %d, location %q", name, resp.StatusCode, resp.Header.Get("Location"))
		}
	}
	if resp := decline(func(f url.Values) { f.Set("deny", "0") }); resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("deny=0 without a code: status %d, want the page again", resp.StatusCode)
	}
	// The same request can still be approved later.
	approve(t, srv, clientID)
}

func TestConsentDownscopingAuthCode(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	// Narrowing a full request preserves the read-only choice and autofocuses pairing_code across a bad code retry.
	bad := authorizeForm(clientID, "111111")
	bad.Set("scope", scopeFull)
	bad.Set("grant_scope", scopeRead)
	resp, body := postAuthorize(t, srv, bad)
	if resp.StatusCode != http.StatusUnauthorized || !strings.Contains(body, `value="`+scopeRead+`" checked`) || !strings.Contains(body, "autofocus") {
		t.Fatalf("bad code retry did not keep read-only choice with autofocus: status=%d\n%s", resp.StatusCode, body)
	}

	// Duplicate or unrecognized grant_scope / duplicate scope is rejected fail-closed with 400.
	dupScope := authorizeForm(clientID, testCode)
	dupScope["scope"] = []string{scopeRead, scopeFull}
	if r, _ := postAuthorize(t, srv, dupScope); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("duplicate scope: status %d, want 400", r.StatusCode)
	}
	dupGrant := authorizeForm(clientID, testCode)
	dupGrant.Set("scope", scopeFull)
	dupGrant["grant_scope"] = []string{scopeRead, scopeFull}
	if r, _ := postAuthorize(t, srv, dupGrant); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("duplicate grant_scope: status %d, want 400", r.StatusCode)
	}
	unknownGrant := authorizeForm(clientID, testCode)
	unknownGrant.Set("scope", scopeFull)
	unknownGrant.Set("grant_scope", "phone:admin")
	if r, _ := postAuthorize(t, srv, unknownGrant); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("unknown grant_scope: status %d, want 400", r.StatusCode)
	}

	// A read-only request rejects widening attempts via grant_scope with 400.
	widen := authorizeForm(clientID, testCode)
	widen.Set("scope", scopeRead)
	widen.Set("grant_scope", scopeFull)
	if r, _ := postAuthorize(t, srv, widen); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("widening read-only request: status %d, want 400", r.StatusCode)
	}

	// Approving the full request as read-only issues a read-only token that blocks control and stays read-only on refresh.
	form := authorizeForm(clientID, testCode)
	form.Set("scope", scopeFull)
	form.Set("grant_scope", scopeRead)
	resp, body = postAuthorize(t, srv, form)
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("downscoped approve: status %d, body %s", resp.StatusCode, body)
	}
	loc, _ := url.Parse(resp.Header.Get("Location"))
	status, out := exchange(t, srv, url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {loc.Query().Get("code")},
		"code_verifier": {testVerifier},
		"client_id":     {clientID},
		"redirect_uri":  {testRedirect},
	})
	if status != http.StatusOK || out["scope"] != scopeRead {
		t.Fatalf("downscoped exchange: status %d %v, want %q", status, out, scopeRead)
	}
	callHome := func(token string) map[string]any {
		t.Helper()
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_global_action","arguments":{"action":"home"}}}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		var rpc map[string]any
		_ = json.NewDecoder(r.Body).Decode(&rpc)
		content := rpc["result"].(map[string]any)["content"].([]any)
		var payload map[string]any
		_ = json.Unmarshal([]byte(content[0].(map[string]any)["text"].(string)), &payload)
		return payload
	}
	if payload := callHome(out["access_token"].(string)); payload["error_code"] != "insufficient_scope" {
		t.Fatalf("downscoped token allowed control: %v", payload)
	}
	status, refreshed := exchange(t, srv, url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {out["refresh_token"].(string)},
		"client_id":     {clientID},
		"scope":         {scopeFull},
	})
	if status != http.StatusOK || refreshed["scope"] != scopeRead {
		t.Fatalf("downscoped refresh: status %d %v, want %q", status, refreshed, scopeRead)
	}
	if payload := callHome(refreshed["access_token"].(string)); payload["error_code"] != "insufficient_scope" {
		t.Fatalf("refreshed downscoped token allowed control: %v", payload)
	}
}

// Only the consent page declines. What comes from elsewhere gets that page, where the owner can still say either.
func TestConsentIsDeclinedOnItsPageOnly(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	post := func(form url.Values, headers map[string][]string) (*http.Response, string) {
		t.Helper()
		req, _ := http.NewRequest(http.MethodPost, srv.URL+"/oauth/authorize", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		for name, values := range headers {
			req.Header[name] = values
		}
		resp, err := noRedirect.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp, string(b)
	}
	deny := authorizeForm(clientID, "")
	deny.Set("deny", "1")
	for name, headers := range map[string]map[string][]string{
		"another site":              {"Origin": {"https://elsewhere.example"}, "Sec-Fetch-Site": {"cross-site"}},
		"without an origin":         {"Origin": {"null"}, "Sec-Fetch-Site": {"cross-site"}},
		"another host of the site":  {"Origin": {"https://other.example.ts.net"}, "Sec-Fetch-Site": {"same-site"}},
		"no page at all":            {"Sec-Fetch-Site": {"none"}},
		"something unknown":         {"Sec-Fetch-Site": {""}},
		"two that do not go well":   {"Sec-Fetch-Site": {"same-origin", "cross-site"}},
		"with a right pairing code": {"Sec-Fetch-Site": {"cross-site"}},
	} {
		form := deny
		if strings.Contains(name, "pairing") {
			form = authorizeForm(clientID, testCode)
			form.Set("deny", "1")
		}
		resp, page := post(form, headers)
		if resp.StatusCode != http.StatusForbidden || resp.Header.Get("Location") != "" {
			t.Errorf("%s: status %d, sent to %q", name, resp.StatusCode, resp.Header.Get("Location"))
		}
		if !strings.Contains(page, `name="deny" value="1"`) || !strings.Contains(page, `name="pairing_code"`) || strings.Contains(page, testCode) {
			t.Errorf("%s: not the page with both choices:\n%s", name, page)
		}
	}
	// The page sends no referrer, and so a browser can call its origin "null". Older ones tell nothing else.
	for name, headers := range map[string]map[string][]string{
		"the page":                      {"Origin": {"null"}, "Sec-Fetch-Site": {"same-origin"}},
		"the page, with its origin":     {"Origin": {srv.URL}, "Sec-Fetch-Site": {"same-origin"}},
		"a browser without the header":  {"Origin": {"null"}},
		"a browser without any of them": nil,
	} {
		resp, _ := post(deny, headers)
		if got := resp.Header.Get("Location"); resp.StatusCode != http.StatusFound || got != testRedirect+"?error=access_denied&state=state-xyz" {
			t.Errorf("%s: status %d, sent to %q", name, resp.StatusCode, got)
		}
	}
	approve(t, srv, clientID)
}

// The client gets the query of its own address back as it registered it, with the answer behind it.
func TestRedirectKeepsTheQueryOfTheClient(t *testing.T) {
	_, _, srv := newTestApp(t)
	for target, want := range map[string]string{
		testRedirect + "?b=2&a=1;c=3&d&e=%2F/": "b=2&a=1;c=3&d&e=%2F/",
		"myapp://callback?from=droid+pod":      "from=droid+pod",
		testRedirect + "?error=x&state=y&a=1":  "a=1",
		testRedirect + "?":                     "",
		testRedirect:                           "",
	} {
		clientID := registerClient(t, srv, target)
		form := authorizeForm(clientID, "")
		form.Set("redirect_uri", target)
		form.Set("deny", "1")
		resp, _ := postAuthorize(t, srv, form)
		base, _, _ := strings.Cut(target, "?")
		if want != "" {
			want += "&"
		}
		if got := resp.Header.Get("Location"); got != base+"?"+want+"error=access_denied&state=state-xyz" {
			t.Errorf("%s: sent to %q", target, got)
		}
	}
}
