package main

import (
	"bufio"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// Anyone can post to /oauth/register, and a request that waits for its body
// holds one of the server's places. Its body has the time every other body
// has, and no more.
func TestSlowRegistrationBodyIsCutOff(t *testing.T) {
	const bodyTimeout = 150 * time.Millisecond
	app, _, _ := newTestApp(t)
	app.bodyTimeout = bodyTimeout
	srv := httptest.NewUnstartedServer(app)
	srv.Config = newPublicServer(app)
	srv.Start()
	t.Cleanup(srv.Close)

	t.Run("a body that stalls", func(t *testing.T) {
		// The headers promise 100 bytes, one arrives.
		conn, err := net.Dial("tcp", strings.TrimPrefix(srv.URL, "http://"))
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		fmt.Fprint(conn, "POST /oauth/register HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{")
		_ = conn.SetReadDeadline(time.Now().Add(20 * bodyTimeout))
		resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
		if err != nil {
			t.Fatalf("no answer to a registration whose body stalled: %v", err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusRequestTimeout {
			t.Errorf("stalled registration body: status %d, want 408", resp.StatusCode)
		}
		app.mu.Lock()
		registered := len(app.state.Clients)
		app.mu.Unlock()
		if registered != 0 {
			t.Errorf("a registration without a body left %d client(s)", registered)
		}
	})

	t.Run("an ordinary registration", func(t *testing.T) {
		// As before, also when text follows the object.
		if id := registerClient(t, srv, testRedirect); id == "" {
			t.Error("an ordinary registration after the refusal got no client id")
		}
		trailing, err := http.Post(srv.URL+"/oauth/register", "application/json",
			strings.NewReader(`{"redirect_uris":["`+testRedirect+`"]} trailing`))
		if err != nil {
			t.Fatal(err)
		}
		trailing.Body.Close()
		if trailing.StatusCode != http.StatusCreated {
			t.Errorf("registration with text after the object: status %d, want 201 as before", trailing.StatusCode)
		}
	})
}
