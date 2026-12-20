package push

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestDefaultPushTransportsStayWarm(t *testing.T) {
	apns, err := NewAPNsSender(APNsConfig{
		TeamID:        "TEAM123456",
		KeyID:         "KEY1234567",
		BundleID:      "nl.digitalpals.link",
		PrivateKeyPEM: testECKeyPEM(t),
	})
	if err != nil {
		t.Fatal(err)
	}
	fcm, err := NewFCMSender(FCMConfig{ServiceAccountJSON: testServiceAccountJSON(t, "http://127.0.0.1:1/token")})
	if err != nil {
		t.Fatal(err)
	}
	defer fcm.Close()
	for name, cli := range map[string]*http.Client{"apns": apns.client, "fcm": fcm.client} {
		tr, ok := cli.Transport.(*http.Transport)
		if !ok || tr == http.DefaultTransport {
			t.Fatalf("%s: no dedicated transport: %T", name, cli.Transport)
		}
		if tr.IdleConnTimeout != 0 || !tr.ForceAttemptHTTP2 || tr.HTTP2 == nil ||
			tr.HTTP2.SendPingTimeout != 30*time.Second || tr.HTTP2.PingTimeout != 10*time.Second {
			t.Fatalf("%s: transport idle=%v h2=%v ping=%+v", name, tr.IdleConnTimeout, tr.ForceAttemptHTTP2, tr.HTTP2)
		}
		if cli.Timeout != 8*time.Second {
			t.Fatalf("%s: client timeout %v", name, cli.Timeout)
		}
	}
}

// TestSuccessfulSendsReuseTheConnection: pushes and the token fetch share
// one connection. Delivered pushes read their response body to its end;
// Go 1.27's transport already keeps a connection whose small body was left
// unread, so this guards the reuse rather than the drain itself.
func TestSuccessfulSendsReuseTheConnection(t *testing.T) {
	var conns atomic.Int64
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/token" {
			w.Write([]byte(`{"access_token":"ya29.test","expires_in":3600}`))
			return
		}
		w.Write([]byte(`{"name":"projects/link-test-proj/messages/0:1234567890123456%31bd1c9631bd1c96"}`))
	}))
	srv.Config.ConnState = func(_ net.Conn, s http.ConnState) {
		if s == http.StateNew {
			conns.Add(1)
		}
	}
	srv.Start()
	defer srv.Close()

	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	cli := &http.Client{Transport: http.DefaultTransport.(*http.Transport).Clone()}
	defer cli.CloseIdleConnections()
	fcm, err := NewFCMSender(FCMConfig{
		ServiceAccountJSON: testServiceAccountJSON(t, srv.URL+"/token"),
		BaseURL:            srv.URL,
		TokenURL:           srv.URL + "/token",
		HTTPClient:         cli,
		Now:                func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	apns, err := NewAPNsSender(APNsConfig{
		TeamID:        "TEAM123456",
		KeyID:         "KEY1234567",
		BundleID:      "nl.digitalpals.link",
		PrivateKeyPEM: testECKeyPEM(t),
		ProductionURL: srv.URL,
		SandboxURL:    srv.URL,
		HTTPClient:    cli,
		Now:           func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), now.Add(60*time.Second), now)
	for i := 0; i < 5; i++ {
		if err := fcm.Send(ctx, contract.PushTarget{Provider: contract.PushFCM, Token: "fcm-token"}, msg); err != nil {
			t.Fatal(err)
		}
		if err := apns.Send(ctx, contract.PushTarget{Provider: contract.PushAPNsVoIP, Token: "ab", Environment: contract.APNsProduction}, msg); err != nil {
			t.Fatal(err)
		}
	}
	if n := conns.Load(); n != 1 {
		t.Fatalf("10 pushes opened %d connections, want 1", n)
	}
}

// fcmTokenServer answers OAuth token requests, counting them; fail makes
// it answer 503.
type fcmTokenServer struct {
	srv     *httptest.Server
	fetches atomic.Int64
	fail    atomic.Bool
}

func newFCMTokenServer(t *testing.T) *fcmTokenServer {
	ts := &fcmTokenServer{}
	ts.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			ts.fetches.Add(1)
			if ts.fail.Load() {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			w.Write([]byte(`{"access_token":"ya29.test","expires_in":3600}`))
			return
		}
		w.Write([]byte(`{"name":"projects/link-test-proj/messages/1"}`))
	}))
	t.Cleanup(ts.srv.Close)
	return ts
}

// TestFCMTokenRefreshedInTheBackground: WarmToken fetches the OAuth token
// and keeps it fresh: replaced 50 minutes into its hour, failed fetches
// retried after 30 s, then 60 s, and pushes never fetch one themselves.
func TestFCMTokenRefreshedInTheBackground(t *testing.T) {
	ts := newFCMTokenServer(t)
	var clockMu sync.Mutex
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	clock := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	advance := func(d time.Duration) {
		clockMu.Lock()
		now = now.Add(d)
		clockMu.Unlock()
	}
	s, err := NewFCMSender(FCMConfig{
		ServiceAccountJSON: testServiceAccountJSON(t, ts.srv.URL+"/token"),
		BaseURL:            ts.srv.URL,
		TokenURL:           ts.srv.URL + "/token",
		HTTPClient:         ts.srv.Client(),
		Now:                clock,
	})
	if err != nil {
		t.Fatal(err)
	}
	// The refresher's waits are handed to the test, which moves the clock.
	slept := make(chan time.Duration)
	proceed := make(chan struct{})
	s.sleep = func(ctx context.Context, d time.Duration) bool {
		select {
		case slept <- d:
		case <-ctx.Done():
			return false
		}
		select {
		case <-proceed:
			advance(d)
			return true
		case <-ctx.Done():
			return false
		}
	}
	next := func(want time.Duration) {
		t.Helper()
		select {
		case d := <-slept:
			if d != want {
				t.Fatalf("refresher waits %v, want %v", d, want)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("refresher did not wait (want %v)", want)
		}
	}

	ctx := context.Background()
	if err := s.WarmToken(ctx); err != nil {
		t.Fatal(err)
	}
	if err := s.WarmToken(ctx); err != nil || ts.fetches.Load() != 1 {
		t.Fatalf("warm twice: %d fetches, %v", ts.fetches.Load(), err)
	}
	next(50 * time.Minute)
	proceed <- struct{}{}
	next(50 * time.Minute) // replaced 50 minutes in
	if ts.fetches.Load() != 2 {
		t.Fatalf("fetches after 50 minutes = %d, want 2", ts.fetches.Load())
	}
	msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), clock().Add(60*time.Second), clock())
	if err := s.Send(ctx, contract.PushTarget{Provider: contract.PushFCM, Token: "fcm-token"}, msg); err != nil {
		t.Fatal(err)
	}
	if ts.fetches.Load() != 2 {
		t.Fatal("a push fetched a token although the refresher keeps one")
	}

	// Google's token endpoint fails: retried after 30 s, then 60 s.
	ts.fail.Store(true)
	proceed <- struct{}{}
	next(30 * time.Second)
	proceed <- struct{}{}
	next(60 * time.Second)
	ts.fail.Store(false)
	proceed <- struct{}{}
	next(50 * time.Minute)
	if got := ts.fetches.Load(); got != 5 {
		t.Fatalf("fetches = %d, want 5", got)
	}

	// Close stops the refresher; a later WarmToken starts none.
	closed := make(chan struct{})
	go func() {
		_ = s.Close()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(10 * time.Second):
		t.Fatal("Close did not stop the refresher")
	}
	_ = s.Close()
	if err := s.WarmToken(ctx); err != nil {
		t.Fatal(err)
	}
	select {
	case d := <-slept:
		t.Fatalf("a refresher runs after Close (waits %v)", d)
	case <-time.After(50 * time.Millisecond):
	}
}
