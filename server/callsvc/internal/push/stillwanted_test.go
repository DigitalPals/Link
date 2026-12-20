package push

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// A ring's call.incoming whose first try failed only on the auth token is
// not sent again when the ring is over by then (the put-through started):
// both senders ask the dispatcher's check before their quick retry.
func TestAuthRetryAsksWhetherThePushIsStillWanted(t *testing.T) {
	now := time.Date(2026, 12, 15, 21, 0, 0, 0, time.UTC)
	notWanted := withStillWanted(context.Background(), func() bool { return false })

	t.Run("fcm", func(t *testing.T) {
		var sends atomic.Int32
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/token" {
				_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "ya29.test", "expires_in": 3600})
				return
			}
			sends.Add(1)
			w.WriteHeader(http.StatusUnauthorized)
		}))
		defer srv.Close()
		sender, err := NewFCMSender(FCMConfig{
			ServiceAccountJSON: testServiceAccountJSON(t, srv.URL+"/token"),
			BaseURL:            srv.URL,
			HTTPClient:         srv.Client(),
			Now:                func() time.Time { return now },
		})
		if err != nil {
			t.Fatal(err)
		}
		target := contract.PushTarget{DeviceID: contract.NewDeviceID(), Provider: contract.PushFCM, Token: "fcm-reg-token-123"}
		msg := contract.NewIncomingPush(contract.NewCallID(), now.Add(60*time.Second), now)
		if err := sender.Send(notWanted, target, msg); !errors.Is(err, errNoLongerWanted) {
			t.Fatalf("Send = %v, want errNoLongerWanted", err)
		}
		if n := sends.Load(); n != 1 {
			t.Fatalf("sent %d times, want 1 (no retry once the ring is over)", n)
		}
	})

	t.Run("apns", func(t *testing.T) {
		var sends atomic.Int32
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			sends.Add(1)
			w.WriteHeader(http.StatusForbidden)
			_, _ = w.Write([]byte(`{"reason":"ExpiredProviderToken"}`))
		}))
		defer srv.Close()
		sender, err := NewAPNsSender(APNsConfig{
			TeamID:        "TEAM123456",
			KeyID:         "KEY1234567",
			BundleID:      "nl.digitalpals.link",
			PrivateKeyPEM: testECKeyPEM(t),
			ProductionURL: srv.URL,
			SandboxURL:    srv.URL,
			HTTPClient:    srv.Client(),
			Now:           func() time.Time { return now },
		})
		if err != nil {
			t.Fatal(err)
		}
		target := contract.PushTarget{
			DeviceID:    contract.NewDeviceID(),
			Provider:    contract.PushAPNsVoIP,
			Token:       strings.Repeat("ab", 32),
			Environment: contract.APNsProduction,
		}
		msg := contract.NewIncomingPush(contract.NewCallID(), now.Add(60*time.Second), now)
		if err := sender.Send(notWanted, target, msg); !errors.Is(err, errNoLongerWanted) {
			t.Fatalf("Send = %v, want errNoLongerWanted", err)
		}
		if n := sends.Load(); n != 1 {
			t.Fatalf("sent %d times, want 1 (no retry once the ring is over)", n)
		}
	})
}

// The dispatcher hands its check to the sender, and a sender's "no longer
// wanted" ends the delivery quietly: no retry, no delivery report.
func TestDispatcherStopsWhenTheSenderSaysNoLongerWanted(t *testing.T) {
	now := time.Now().UTC()
	var asked atomic.Bool
	sender := &checkingSender{provider: contract.PushFCM, asked: &asked}
	var reports atomic.Int32
	d := NewDispatcher(
		[]contract.PushSender{sender},
		WithBackoff([]time.Duration{time.Millisecond, time.Millisecond}),
		WithDeliveryObserver(func(DeliveryEvent) { reports.Add(1) }),
	)
	wanted := atomic.Bool{}
	wanted.Store(true)
	target := contract.PushTarget{DeviceID: contract.NewDeviceID(), Provider: contract.PushFCM, Token: "tok"}
	msg := contract.NewIncomingPush(contract.NewCallID(), now.Add(30*time.Second), now)
	if !d.Enqueue(context.Background(), target, msg, func() bool { return wanted.Swap(false) }) {
		t.Fatal("enqueue failed")
	}
	d.Wait()
	if !asked.Load() {
		t.Fatal("the sender never saw the dispatcher's check")
	}
	if n := sender.calls.Load(); n != 1 {
		t.Fatalf("sender called %d times, want 1", n)
	}
	if n := reports.Load(); n != 0 {
		t.Fatalf("%d delivery reports, want none", n)
	}
}

// checkingSender fails like a token refresh would and asks the check, as
// the real senders do before their quick retry.
type checkingSender struct {
	provider contract.PushProvider
	asked    *atomic.Bool
	calls    atomic.Int32
}

func (s *checkingSender) Provider() contract.PushProvider { return s.provider }

func (s *checkingSender) Send(ctx context.Context, _ contract.PushTarget, _ contract.PushMessage) error {
	s.calls.Add(1)
	if !stillWanted(ctx) {
		s.asked.Store(true)
		return errNoLongerWanted
	}
	return nil
}
