package ari

import (
	"net/http"
	"testing"
	"time"
)

func TestARIClientKeepsItsOwnShortIdleConnections(t *testing.T) {
	c, err := NewHTTPClient(Config{BaseURL: "http://127.0.0.1:8088", Username: "link", Password: "pw", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	tr, ok := c.http.Transport.(*http.Transport)
	if !ok || tr == http.DefaultTransport {
		t.Fatalf("no dedicated transport: %T", c.http.Transport)
	}
	if tr.IdleConnTimeout != 10*time.Second || tr.MaxIdleConnsPerHost != 16 || c.http.Timeout != 8*time.Second {
		t.Fatalf("idle %v, per host %d, timeout %v", tr.IdleConnTimeout, tr.MaxIdleConnsPerHost, c.http.Timeout)
	}
}
