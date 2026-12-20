package ari

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// TestHTTPClientCutShortBody: a result body cut short by the deadline
// fails the request, though the part that arrived would decode, and the
// error never carries the body. A request whose body isn't used succeeds
// on its status alone, as before.
func TestHTTPClientCutShortBody(t *testing.T) {
	const caller = "+31612345678" // Made up.
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// The whole JSON arrives, but the body never ends.
		w.Header().Set("Content-Length", "200")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"variables":{"LINK_CALLER":"` + caller + `"}}`))
		w.(http.Flusher).Flush()
		select {
		case <-release:
		case <-r.Context().Done():
		}
	}))
	defer srv.Close()
	defer close(release)
	c, err := NewHTTPClient(Config{BaseURL: srv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	vars, err := c.GetChannelVariables(ctx, "in-1", "LINK_CALLER")
	if err == nil || vars != nil || strings.Contains(err.Error(), caller) {
		t.Fatalf("cut-short result = %v, %v", vars, err)
	}

	ctx, cancel = context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	if err := c.RingChannel(ctx, "in-1"); err != nil {
		t.Fatalf("a ring whose body was cut short: %v", err)
	}
}
