package receptionist

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

func TestProbeSetupOnlyNoAudioOrTurns(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	res, err := Probe(context.Background(), Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()})
	if err != nil {
		t.Fatalf("Probe: %v", err)
	}
	if res.Model != "gpt-realtime-2.1" || res.PrimaryModel != "gpt-realtime-2.1" || res.Fallback {
		t.Fatalf("unexpected probe result: %+v", res)
	}
	lc := fake.next(t)
	select {
	case <-lc.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("probe did not close websocket immediately after session.updated")
	}
	if len(lc.callerAudio()) != 0 {
		t.Fatalf("probe sent %d bytes of audio", len(lc.callerAudio()))
	}
	select {
	case m := <-lc.msgs:
		t.Fatalf("probe sent post-setup message: %v", m)
	default:
	}
	fake.mu.Lock()
	setups := fake.setups
	fake.mu.Unlock()
	if len(setups) != 1 {
		t.Fatalf("expected 1 setup, got %d", len(setups))
	}
	if _, hasTools := setups[0]["tools"]; hasTools {
		t.Fatal("probe should not send call tools")
	}
}

func TestProbeFallbackUnauthorizedAndPrivacy(t *testing.T) {
	checkLeaks(t)

	// Primary model refused -> falls back to secondary and reports Fallback=true.
	fake := newFakeOpenAI(t)
	fake.refuse["gpt-realtime-2.1"] = true
	res, err := Probe(context.Background(), Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()})
	if err != nil {
		t.Fatalf("fallback Probe: %v", err)
	}
	if res.Model != "gpt-realtime-2.1-mini" || res.PrimaryModel != "gpt-realtime-2.1" || !res.Fallback {
		t.Fatalf("unexpected fallback result: %+v", res)
	}
	lc := fake.next(t)
	<-lc.closed

	// Refused key stops immediately without trying fallback or leaking the key.
	const secretKey = "example-canary-e4f9a2f709cd"
	gem2 := newFakeOpenAI(t)
	res, err = Probe(context.Background(), Config{APIKey: secretKey, LiveURL: gem2.url(), Logger: quietLog()})
	if !errors.Is(err, ErrLiveUnauthorized) || ClassifyError(err) != "unauthorized" {
		t.Fatalf("unauthorized Probe: err=%v cat=%s", err, ClassifyError(err))
	}
	if strings.Contains(err.Error(), secretKey) {
		t.Fatalf("error leaked API key: %v", err)
	}
	gem2.mu.Lock()
	tried := len(gem2.tried)
	gem2.mu.Unlock()
	if tried != 0 {
		t.Fatalf("expected 0 setups after HTTP 403, got %d", tried)
	}

	// Remote close reason text never leaks through Probe errors or ClassifyError.
	const leakedPhrase = "sensitive-remote-echo-12345"
	gem3 := newFakeOpenAI(t)
	gem3.refuseSetup = func(string, map[string]any) (int, string) {
		return 1007, "bad setup: " + leakedPhrase
	}
	_, err = Probe(context.Background(), Config{APIKey: testKey, LiveURL: gem3.url(), Logger: quietLog()})
	if err == nil || strings.Contains(err.Error(), leakedPhrase) || ClassifyError(err) != "model_invalid_setup" {
		t.Fatalf("refused setup probe: err=%v cat=%s", err, ClassifyError(err))
	}
}

func TestProbeBoundedTimeoutAndCancel(t *testing.T) {
	checkLeaks(t)
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := wsock.Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		<-release
	}))
	defer srv.Close()
	defer close(release)

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")

	tctx, tcancel := context.WithTimeout(context.Background(), 120*time.Millisecond)
	defer tcancel()
	start := time.Now()
	_, err := Probe(tctx, Config{APIKey: testKey, LiveURL: wsURL, Models: []string{"gpt-realtime-2.1"}, Logger: quietLog()})
	if !errors.Is(err, context.DeadlineExceeded) || ClassifyError(err) != "timeout" {
		t.Fatalf("timeout probe: err=%v cat=%s", err, ClassifyError(err))
	}
	if took := time.Since(start); took > time.Second {
		t.Fatalf("timeout probe took too long: %v", took)
	}

	cctx, ccancel := context.WithCancel(context.Background())
	go func() {
		time.Sleep(50 * time.Millisecond)
		ccancel()
	}()
	_, err = Probe(cctx, Config{APIKey: testKey, LiveURL: wsURL, Models: []string{"gpt-realtime-2.1"}, Logger: quietLog()})
	if !errors.Is(err, context.Canceled) || ClassifyError(err) != "cancelled" {
		t.Fatalf("cancelled probe: err=%v cat=%s", err, ClassifyError(err))
	}
}

func TestClassifyErrorCategories(t *testing.T) {
	cases := []struct {
		err  error
		want string
	}{
		{nil, "none"},
		{ErrInvalidLiveConfig, "config_invalid"},
		{ErrLiveUnauthorized, "unauthorized"},
		{&modelRefusedError{model: "m", invalid: true}, "model_invalid_setup"},
		{&modelRefusedError{model: "m"}, "model_refused"},
		{context.Canceled, "cancelled"},
		{context.DeadlineExceeded, "timeout"},
		{&liveError{op: "connect", cause: &wsock.HandshakeError{Status: http.StatusTooManyRequests}}, "rate_limited"},
		{&liveError{op: "connect", cause: &wsock.HandshakeError{Status: http.StatusServiceUnavailable}}, "server_error"},
		{&liveError{op: "connect", cause: &wsock.HandshakeError{Status: http.StatusBadRequest}}, "http_error"},
		{&liveError{op: "read", cause: &wsock.CloseError{Code: 1011, Reason: "secret"}}, "websocket_close"},
		{&liveError{op: "read", cause: io.EOF}, "eof"},
		{&liveError{op: "decode message", cause: errors.New("bad json")}, "decode_error"},
		{errors.New("other"), "unknown"},
	}
	for _, tc := range cases {
		if got := ClassifyError(tc.err); got != tc.want {
			t.Errorf("ClassifyError(%v) = %q, want %q", tc.err, got, tc.want)
		}
	}
}
