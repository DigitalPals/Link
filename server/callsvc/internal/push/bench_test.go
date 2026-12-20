package push

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func makeTestFCMJSON(b *testing.B, tokenURL string) []byte {
	b.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		b.Fatal(err)
	}
	der := x509.MarshalPKCS1PrivateKey(key)
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: der})
	raw, _ := json.Marshal(map[string]string{
		"project_id":   "link-bench",
		"client_email": "bench@link-bench.iam.gserviceaccount.com",
		"private_key":  string(pemBytes),
		"token_uri":    tokenURL,
	})
	return raw
}

// BenchmarkFCMConnectionReuseAndOAuth tests FCMSender through its real production
// client factory (only wiring TLS roots and a dial counter onto its transport) against
// an HTTP/2 TLS server. It exposes BOTH:
//   - unread-body connection reuse bugs (tcp_dials/op > 0 on repeated sends), and
//   - on-demand OAuth token fetch overhead (oauth_fetches/op).
func BenchmarkFCMConnectionReuseAndOAuth(b *testing.B) {
	var tokenFetches atomic.Int64
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			tokenFetches.Add(1)
			w.Header().Set("Content-Type", "application/json")
			w.Write([]byte(`{"access_token":"ya29.bench-token","expires_in":3600,"token_type":"Bearer"}`))
		default:
			w.Header().Set("Content-Type", "application/json")
			w.Write([]byte(`{"name":"projects/link-bench/messages/1234567890"}`))
		}
	}))
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()

	var dials atomic.Int64
	// Construct FCMSender with default client (no HTTPClient override), then attach
	// test TLS roots and a dial counter to the sender's real Transport so production
	// transport settings execute unchanged.
	var clockMu sync.Mutex
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	nowFn := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	saJSON := makeTestFCMJSON(b, srv.URL+"/token")
	sender, err := NewFCMSender(FCMConfig{
		ServiceAccountJSON: saJSON,
		BaseURL:            srv.URL,
		TokenURL:           srv.URL + "/token",
		Now:                nowFn,
	})
	if err != nil {
		b.Fatal(err)
	}

	var tr *http.Transport
	if sender.client.Transport != nil {
		if t, ok := sender.client.Transport.(*http.Transport); ok {
			tr = t.Clone()
		}
	}
	if tr == nil {
		tr = http.DefaultTransport.(*http.Transport).Clone()
	}
	srvTr := srv.Client().Transport.(*http.Transport)
	tr.TLSClientConfig = srvTr.TLSClientConfig.Clone()
	baseDial := tr.DialContext
	if baseDial == nil {
		baseDial = (&net.Dialer{Timeout: 5 * time.Second}).DialContext
	}
	tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		dials.Add(1)
		return baseDial(ctx, network, addr)
	}
	sender.client.Transport = tr
	defer tr.CloseIdleConnections()

	target := contract.PushTarget{
		DeviceID: "10000000-0000-4000-8000-000000000002",
		Provider: contract.PushFCM,
		Token:    "fcm-token-benchmark",
	}
	ctx := context.Background()

	// Warm initial send to establish connection & initial OAuth token.
	initMsg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), now.Add(60*time.Second), now)
	if err := sender.Send(ctx, target, initMsg); err != nil {
		b.Fatal(err)
	}
	dialsBefore := dials.Load()
	fetchesBefore := tokenFetches.Load()

	b.Run("RepeatedSend_ConnReuse", func(b *testing.B) {
		d0 := dials.Load()
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), now.Add(60*time.Second), now)
			if err := sender.Send(ctx, target, msg); err != nil {
				b.Fatal(err)
			}
		}
		b.StopTimer()
		b.ReportMetric(float64(dials.Load()-d0)/float64(b.N), "new_dials/op")
	})

	_ = dialsBefore
	_ = fetchesBefore
	b.Run("After65MinIdle_OAuthPath", func(b *testing.B) {
		f0 := tokenFetches.Load()
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			clockMu.Lock()
			now = now.Add(65 * time.Minute)
			cur := now
			clockMu.Unlock()
			msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), cur.Add(60*time.Second), cur)
			if err := sender.Send(ctx, target, msg); err != nil {
				b.Fatal(err)
			}
		}
		b.StopTimer()
		b.ReportMetric(float64(tokenFetches.Load()-f0)/float64(b.N), "oauth_fetches/op")
	})

	// Loopback send after advancing the fake clock by 65 min: isolates the
	// proactive OAuth token refresh (0 on-path token fetches vs 1 on-demand
	// fetch in After65MinIdle_OAuthPath). Real-world savings are one WAN round
	// trip to Google's token endpoint; idle TCP/TLS ageing is tested below.
	b.Run("After65MinIdle_LoopbackWarmedToken", func(b *testing.B) {
		var f0 int64
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			b.StopTimer()
			clockMu.Lock()
			now = now.Add(65 * time.Minute)
			cur := now
			clockMu.Unlock()
			if err := sender.refreshDue(ctx); err != nil {
				b.Fatal(err)
			}
			f := tokenFetches.Load()
			b.StartTimer()
			msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), cur.Add(60*time.Second), cur)
			if err := sender.Send(ctx, target, msg); err != nil {
				b.Fatal(err)
			}
			b.StopTimer()
			f0 += tokenFetches.Load() - f
			b.StartTimer()
		}
		b.StopTimer()
		b.ReportMetric(float64(f0)/float64(b.N), "oauth_fetches/op")
	})

	// A push after the idle connection was dropped (as DefaultTransport
	// does after 90 s idle): a new TCP and TLS handshake plus the token.
	b.Run("After65MinIdle_ColdConn", func(b *testing.B) {
		d0, f0 := dials.Load(), tokenFetches.Load()
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			b.StopTimer()
			clockMu.Lock()
			now = now.Add(65 * time.Minute)
			cur := now
			clockMu.Unlock()
			tr.CloseIdleConnections()
			b.StartTimer()
			msg := contract.NewIncomingPush(contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), cur.Add(60*time.Second), cur)
			if err := sender.Send(ctx, target, msg); err != nil {
				b.Fatal(err)
			}
		}
		b.StopTimer()
		b.ReportMetric(float64(dials.Load()-d0)/float64(b.N), "new_dials/op")
		b.ReportMetric(float64(tokenFetches.Load()-f0)/float64(b.N), "oauth_fetches/op")
	})
}
