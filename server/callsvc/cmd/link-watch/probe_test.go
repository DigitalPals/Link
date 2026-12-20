package main

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

func tlsServer(t *testing.T, h http.HandlerFunc) (*httptest.Server, string) {
	t.Helper()
	srv := httptest.NewTLSServer(h)
	t.Cleanup(srv.Close)
	return srv, tlsutil.SPKIPin(srv.Certificate())
}

func probeOnce(t *testing.T, srv *httptest.Server, pin string, timeout time.Duration) (Observation, error) {
	t.Helper()
	target, err := healthURL(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	return newProber(target, []string{pin}, timeout).Probe(context.Background())
}

func TestProbeVerdicts(t *testing.T) {
	cases := []struct {
		name    string
		status  int
		body    string
		verdict Verdict
		reason  string
	}{
		{"ok", 200, `{"status":"ok","api_version":"v1"}`, VerdictUp, ReasonOK},
		{"ok with new fields", 200, `{"status":"ok","api_version":"v1","extra":1}`, VerdictUp, ReasonOK},
		{"degraded", 200, `{"status":"degraded","api_version":"v1"}`, VerdictDegraded, `reports status "degraded"`},
		{"unrecognized words stay local", 200, `{"status":"custom","api_version":"v1"}`, VerdictDegraded, `reports status "unknown"`},
		{"odd status is not echoed", 200, `{"status":"Call +31612345678 now","api_version":"v1"}`, VerdictDegraded, `reports status "unknown"`},
		{"server error", 503, `{"status":"ok","api_version":"v1"}`, VerdictDown, "HTTP status 503"},
		{"forbidden network", 403, `{}`, VerdictDown, "HTTP status 403"},
		{"not json", 200, `<html>hello</html>`, VerdictDown, ReasonUnexpected},
		{"empty json", 200, `{}`, VerdictDown, ReasonUnexpected},
		{"too large", 200, `{"status":"ok","api_version":"v1","pad":"` + strings.Repeat("x", maxHealthBody) + `"}`, VerdictDown, ReasonUnexpected},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/v1/health" || r.Method != http.MethodGet {
					t.Errorf("request %s %s", r.Method, r.URL.Path)
				}
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			})
			obs, _ := probeOnce(t, srv, pin, 2*time.Second)
			if obs.Verdict != tc.verdict || obs.Reason != tc.reason {
				t.Fatalf("got %+v, want %s / %s", obs, tc.verdict, tc.reason)
			}
		})
	}
}

func TestProbeRejectsWrongPin(t *testing.T) {
	called := false
	srv, _ := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		called = true
		_, _ = w.Write([]byte(`{"status":"ok","api_version":"v1"}`))
	})
	obs, detail := probeOnce(t, srv, strings.Repeat("A", 43), 2*time.Second)
	if obs.Verdict != VerdictDown || obs.Reason != ReasonPinMismatch || detail == nil {
		t.Fatalf("got %+v (%v)", obs, detail)
	}
	if called {
		t.Fatal("request was sent to a server with the wrong pin")
	}
}

func TestProbeAcceptsAnyListedPin(t *testing.T) {
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"status":"ok","api_version":"v1"}`))
	})
	pins, err := parsePins(strings.Repeat("A", 43) + ", " + pin)
	if err != nil {
		t.Fatal(err)
	}
	target, _ := healthURL(srv.URL)
	obs, err := newProber(target, pins, 2*time.Second).Probe(context.Background())
	if obs.Verdict != VerdictUp {
		t.Fatalf("got %+v (%v)", obs, err)
	}
}

func TestProbeDoesNotFollowRedirects(t *testing.T) {
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://example.invalid/v1/health", http.StatusFound)
	})
	obs, _ := probeOnce(t, srv, pin, 2*time.Second)
	if obs.Verdict != VerdictDown || obs.Reason != "HTTP status 302" {
		t.Fatalf("got %+v", obs)
	}
}

func TestProbeUnreachable(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	ln.Close()
	target, _ := healthURL("https://" + addr)
	obs, detail := newProber(target, []string{strings.Repeat("A", 43)}, 2*time.Second).Probe(context.Background())
	if obs.Verdict != VerdictDown || obs.Reason != ReasonUnreachable || detail == nil {
		t.Fatalf("got %+v (%v)", obs, detail)
	}
}

func TestProbeTimeout(t *testing.T) {
	release := make(chan struct{})
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-release:
		case <-r.Context().Done():
		}
	})
	defer close(release)
	obs, _ := probeOnce(t, srv, pin, 200*time.Millisecond)
	if obs.Verdict != VerdictDown || obs.Reason != ReasonTimeout {
		t.Fatalf("got %+v", obs)
	}
}

func TestParsePins(t *testing.T) {
	good := strings.Repeat("A", 43)
	if p, err := parsePins(" " + good + " "); err != nil || len(p) != 1 {
		t.Fatalf("got %v %v", p, err)
	}
	for _, bad := range []string{"", ",", "short", strings.Repeat("A", 44), strings.Repeat("+", 43), good + ",nope"} {
		if _, err := parsePins(bad); err == nil {
			t.Errorf("parsePins(%q) accepted", bad)
		}
	}
}

func TestHealthURL(t *testing.T) {
	for in, want := range map[string]string{
		"https://10.42.0.20:8443":          "https://10.42.0.20:8443/v1/health",
		"https://10.42.0.20:8443/":         "https://10.42.0.20:8443/v1/health",
		" https://link.tail1234.ts.net ":   "https://link.tail1234.ts.net/v1/health",
		"https://[fd7a:115c:a1e0::1]:8443": "https://[fd7a:115c:a1e0::1]:8443/v1/health",
	} {
		got, err := healthURL(in)
		if err != nil || got != want {
			t.Errorf("healthURL(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{
		"", "http://10.42.0.20:8443", "10.42.0.20:8443", "https://", "https://u:p@10.42.0.20:8443",
		"https://10.42.0.20:8443/v1/health", "https://10.42.0.20:8443?x=1", "https://10.42.0.20:8443#f",
	} {
		if _, err := healthURL(bad); err == nil {
			t.Errorf("healthURL(%q) accepted", bad)
		}
	}
}
