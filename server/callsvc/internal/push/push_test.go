package push

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func testECKeyPEM(t *testing.T) []byte {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		t.Fatal(err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}

func testServiceAccountJSON(t *testing.T, tokenURL string) []byte {
	t.Helper()
	k, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	b, err := json.Marshal(map[string]string{
		"project_id":   "link-test-proj",
		"client_email": "push@link-test-proj.iam.gserviceaccount.com",
		"private_key":  keyPEM,
		"token_uri":    tokenURL,
	})
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestAPNsSenderHeadersPayloadAndClassification(t *testing.T) {
	var lastPath string
	var lastHeaders http.Header
	var lastBody []byte
	nextStatus := http.StatusOK
	nextBody := ""

	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		lastPath = r.URL.Path
		lastHeaders = r.Header.Clone()
		lastBody, _ = io.ReadAll(r.Body)
		if nextStatus == http.StatusTooManyRequests {
			w.Header().Set("Retry-After", "3")
		}
		w.WriteHeader(nextStatus)
		_, _ = io.WriteString(w, nextBody)
	}))
	defer srv.Close()

	now := time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)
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

	devID := contract.NewDeviceID()
	callID := contract.NewCallID()
	target := contract.PushTarget{
		DeviceID:    devID,
		Provider:    contract.PushAPNsVoIP,
		Token:       strings.Repeat("ab", 32),
		Environment: contract.APNsProduction,
	}
	msg := contract.NewIncomingPush(callID, now.Add(60*time.Second), now)

	// 1. Happy path.
	if err := sender.Send(context.Background(), target, msg); err != nil {
		t.Fatalf("Send failed: %v", err)
	}
	if lastPath != "/3/device/"+target.Token {
		t.Fatalf("path = %q", lastPath)
	}
	if !strings.HasPrefix(lastHeaders.Get("authorization"), "bearer ") {
		t.Fatalf("missing bearer JWT header: %q", lastHeaders.Get("authorization"))
	}
	if lastHeaders.Get("apns-push-type") != "voip" ||
		lastHeaders.Get("apns-topic") != "nl.digitalpals.link.voip" ||
		lastHeaders.Get("apns-priority") != "10" ||
		lastHeaders.Get("apns-id") != msg.DeliveryID(devID) {
		t.Fatalf("unexpected APNs headers: %v", lastHeaders)
	}
	if strings.Contains(string(lastBody), `"aps"`) {
		t.Fatalf("APNs VoIP body must not contain aps dict: %s", lastBody)
	}
	if _, err := contract.ParseAPNsPayload(lastBody); err != nil {
		t.Fatalf("APNs payload invalid: %v", err)
	}

	// 2. APNs must reject call.ended.
	ended := contract.NewEndedPush(callID, contract.PushAnsweredElsewhere, now)
	if err := sender.Send(context.Background(), target, ended); contract.ClassifyPushError(err) != contract.PushRejected {
		t.Fatalf("expected PushRejected for APNs call.ended, got %v", err)
	}

	// 2b. Alert pushes go to the alert token with the plain bundle id as
	// topic; the VoIP token never gets them, the alert token never gets a call.
	alertTarget := target
	alertTarget.Alert = true
	alertTarget.Token = strings.Repeat("cd", 32)
	smsMsg := contract.NewSMSReceivedPush(contract.NewMessageID(), now)
	lineMsg := contract.NewLineStatusPush(contract.LineTrunkUnregistered, contract.LineDown, now)
	for _, m := range []contract.PushMessage{smsMsg, lineMsg} {
		if err := sender.Send(context.Background(), alertTarget, m); err != nil {
			t.Fatalf("alert %s: %v", m.Kind, err)
		}
		if lastPath != "/3/device/"+alertTarget.Token ||
			lastHeaders.Get("apns-push-type") != "alert" ||
			lastHeaders.Get("apns-topic") != "nl.digitalpals.link" ||
			lastHeaders.Get("apns-priority") != "10" ||
			lastHeaders.Get("apns-id") != m.DeliveryID(devID) {
			t.Fatalf("alert %s: path %q headers %v", m.Kind, lastPath, lastHeaders)
		}
		p, err := contract.ParseAPNsAlertPayload(lastBody)
		if err != nil || p.PushMessage != m || p.APS.Alert.Title == "" {
			t.Fatalf("alert %s body %s: %v", m.Kind, lastBody, err)
		}
		if err := sender.Send(context.Background(), target, m); contract.ClassifyPushError(err) != contract.PushRejected {
			t.Fatalf("%s over VoIP: %v", m.Kind, err)
		}
	}
	if err := sender.Send(context.Background(), alertTarget, msg); contract.ClassifyPushError(err) != contract.PushRejected {
		t.Fatalf("call.incoming to the alert token: %v", err)
	}

	// 3. 410 Unregistered -> PushTokenInvalid.
	nextStatus = http.StatusGone
	nextBody = `{"reason":"Unregistered"}`
	if err := sender.Send(context.Background(), target, msg); contract.ClassifyPushError(err) != contract.PushTokenInvalid {
		t.Fatalf("expected PushTokenInvalid on 410, got %v", err)
	}

	// 4. 429 -> PushTransient with RetryAfter.
	nextStatus = http.StatusTooManyRequests
	nextBody = `{"reason":"TooManyRequests"}`
	err = sender.Send(context.Background(), target, msg)
	pe, ok := err.(*contract.PushError)
	if !ok || pe.Failure != contract.PushTransient || pe.RetryAfter != 3*time.Second {
		t.Fatalf("expected PushTransient(3s), got %+v", err)
	}

	// 5. Transport error must never leak the APNs device token via *url.Error.
	closedSrv := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	closedURL := closedSrv.URL
	closedClient := closedSrv.Client()
	closedSrv.Close()
	senderClosed, err := NewAPNsSender(APNsConfig{
		TeamID:        "TEAM123456",
		KeyID:         "KEY1234567",
		BundleID:      "nl.digitalpals.link",
		PrivateKeyPEM: testECKeyPEM(t),
		ProductionURL: closedURL,
		SandboxURL:    closedURL,
		HTTPClient:    closedClient,
		Now:           func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	err = senderClosed.Send(context.Background(), target, msg)
	if contract.ClassifyPushError(err) != contract.PushTransient {
		t.Fatalf("expected PushTransient on closed server, got %v", err)
	}
	if strings.Contains(err.Error(), target.Token) {
		t.Fatalf("APNs network error leaked device token: %v", err)
	}
}

func TestFCMSenderOAuthPayloadAndClassification(t *testing.T) {
	var oauthCalls atomic.Int32
	var lastAuth string
	var lastPayload map[string]any
	nextStatus := http.StatusOK
	nextBody := `{"name":"projects/link-test-proj/messages/1"}`

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			oauthCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"access_token": "ya29.test-token",
				"expires_in":   3600,
			})
			return
		}
		lastAuth = r.Header.Get("Authorization")
		_ = json.NewDecoder(r.Body).Decode(&lastPayload)
		w.WriteHeader(nextStatus)
		_, _ = io.WriteString(w, nextBody)
	}))
	defer srv.Close()

	now := time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)
	sender, err := NewFCMSender(FCMConfig{
		ServiceAccountJSON: testServiceAccountJSON(t, srv.URL+"/token"),
		BaseURL:            srv.URL,
		HTTPClient:         srv.Client(),
		Now:                func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}

	target := contract.PushTarget{
		DeviceID: contract.NewDeviceID(),
		Provider: contract.PushFCM,
		Token:    "fcm-reg-token-123",
	}
	msg := contract.NewIncomingPush(contract.NewCallID(), now.Add(60*time.Second), now)

	if err := sender.Send(context.Background(), target, msg); err != nil {
		t.Fatalf("FCM Send: %v", err)
	}
	if lastAuth != "Bearer ya29.test-token" {
		t.Fatalf("auth = %q", lastAuth)
	}
	m := lastPayload["message"].(map[string]any)
	if _, hasNotif := m["notification"]; hasNotif {
		t.Fatalf("FCM message must NOT contain notification block: %+v", m)
	}
	android := m["android"].(map[string]any)
	if android["priority"] != "HIGH" || android["ttl"] != "60s" {
		t.Fatalf("unexpected android config: %+v", android)
	}

	// Second call reuses cached OAuth token.
	ended := contract.NewEndedPush(msg.CallID, contract.PushAnsweredElsewhere, now)
	if err := sender.Send(context.Background(), target, ended); err != nil {
		t.Fatalf("FCM Send ended: %v", err)
	}
	if oauthCalls.Load() != 1 {
		t.Fatalf("expected 1 cached OAuth call, got %d", oauthCalls.Load())
	}

	// UNREGISTERED -> PushTokenInvalid.
	nextStatus = http.StatusNotFound
	nextBody = `{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}`
	if err := sender.Send(context.Background(), target, msg); contract.ClassifyPushError(err) != contract.PushTokenInvalid {
		t.Fatalf("expected PushTokenInvalid, got %v", err)
	}

	// Bare 404 without UNREGISTERED must not wipe device push registration.
	nextStatus = http.StatusNotFound
	nextBody = `{"error":{"status":"NOT_FOUND","message":"wrong project"}}`
	if err := sender.Send(context.Background(), target, msg); contract.ClassifyPushError(err) != contract.PushRejected {
		t.Fatalf("expected PushRejected on bare 404, got %v", err)
	}

	// 401 invalidates cached OAuth token and retries once.
	var unauthOnce atomic.Bool
	srv2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			oauthCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "ya29.fresh", "expires_in": 3600})
			return
		}
		if unauthOnce.CompareAndSwap(false, true) {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer srv2.Close()
	sender2, err := NewFCMSender(FCMConfig{
		ServiceAccountJSON: testServiceAccountJSON(t, srv2.URL+"/token"),
		BaseURL:            srv2.URL,
		HTTPClient:         srv2.Client(),
		Now:                func() time.Time { return now },
	})
	if err != nil {
		t.Fatal(err)
	}
	beforeOAuth := oauthCalls.Load()
	if err := sender2.Send(context.Background(), target, msg); err != nil {
		t.Fatalf("FCM 401 token refresh retry failed: %v", err)
	}
	if oauthCalls.Load()-beforeOAuth != 2 {
		t.Fatalf("expected 2 OAuth calls (initial + retry after 401), got %d", oauthCalls.Load()-beforeOAuth)
	}
}

type stubSender struct {
	provider contract.PushProvider
	mu       sync.Mutex
	calls    int
	results  []error
}

func (s *stubSender) Provider() contract.PushProvider { return s.provider }

func (s *stubSender) Send(_ context.Context, _ contract.PushTarget, _ contract.PushMessage) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := s.calls
	s.calls++
	if idx < len(s.results) {
		return s.results[idx]
	}
	return nil
}

func TestDispatcherDeduplicatesRetriesAndClearsInvalidTokens(t *testing.T) {
	now := time.Now().UTC()
	fcm := &stubSender{
		provider: contract.PushFCM,
		results: []error{
			&contract.PushError{Failure: contract.PushTransient, Status: "UNAVAILABLE"},
			nil,
		},
	}
	apns := &stubSender{
		provider: contract.PushAPNsVoIP,
		results: []error{
			&contract.PushError{Failure: contract.PushTokenInvalid, Status: "Unregistered"},
		},
	}

	var clearedDev contract.DeviceID
	d := NewDispatcher(
		[]contract.PushSender{fcm, apns},
		WithBackoff([]time.Duration{5 * time.Millisecond, 10 * time.Millisecond}),
		WithTokenInvalidHandler(func(id contract.DeviceID, _ string) { clearedDev = id }),
	)

	callID := contract.NewCallID()
	devFCM := contract.NewDeviceID()
	devAPNs := contract.NewDeviceID()
	msg := contract.NewIncomingPush(callID, now.Add(30*time.Second), now)

	tFCM := contract.PushTarget{DeviceID: devFCM, Provider: contract.PushFCM, Token: "tok-fcm"}
	tAPNs := contract.PushTarget{DeviceID: devAPNs, Provider: contract.PushAPNsVoIP, Token: strings.Repeat("aa", 32), Environment: contract.APNsProduction}

	// Enqueue twice -> second must be deduplicated!
	if !d.Enqueue(context.Background(), tFCM, msg, nil) {
		t.Fatal("first FCM enqueue should succeed")
	}
	if d.Enqueue(context.Background(), tFCM, msg, nil) {
		t.Fatal("duplicate FCM enqueue must be rejected")
	}

	// APNs call.ended must be ignored (never sent to APNs VoIP).
	if d.Enqueue(context.Background(), tAPNs, contract.NewEndedPush(callID, contract.PushAnsweredElsewhere, now), nil) {
		t.Fatal("APNs call.ended must never be enqueued")
	}

	// APNs incoming triggers PushTokenInvalid callback.
	if !d.Enqueue(context.Background(), tAPNs, msg, nil) {
		t.Fatal("APNs incoming enqueue should succeed")
	}
	d.Wait()

	if fcm.calls != 2 {
		t.Fatalf("expected 2 FCM attempts (1 transient + 1 success), got %d", fcm.calls)
	}
	if apns.calls != 1 {
		t.Fatalf("expected 1 APNs attempt (no retry on token_invalid), got %d", apns.calls)
	}
	if clearedDev != devAPNs {
		t.Fatalf("expected invalid token callback for %s, got %s", devAPNs, clearedDev)
	}
}

func TestDispatcherRoutesAlertPushesAndDedupesLineTransitions(t *testing.T) {
	now := time.Now().UTC()
	apns := &stubSender{provider: contract.PushAPNsVoIP}
	d := NewDispatcher([]contract.PushSender{apns}, WithBackoff([]time.Duration{time.Millisecond}))
	dev := contract.NewDeviceID()
	voip := contract.PushTarget{DeviceID: dev, Provider: contract.PushAPNsVoIP, Token: strings.Repeat("aa", 32), Environment: contract.APNsProduction}
	alert := voip
	alert.Alert, alert.Token = true, strings.Repeat("bb", 32)

	down := contract.NewLineStatusPush(contract.LineTrunkUnregistered, contract.LineDown, now)
	if d.Enqueue(context.Background(), voip, down, nil) {
		t.Fatal("line.status enqueued for the VoIP token")
	}
	if !d.Enqueue(context.Background(), alert, down, nil) {
		t.Fatal("line.status not enqueued for the alert token")
	}
	if d.Enqueue(context.Background(), alert, down, nil) {
		t.Fatal("the same transition enqueued twice")
	}
	restored := contract.NewLineStatusPush(contract.LineTrunkUnregistered, contract.LineRestored, now.Add(time.Minute))
	downAgain := contract.NewLineStatusPush(contract.LineTrunkUnregistered, contract.LineDown, now.Add(time.Hour))
	if !d.Enqueue(context.Background(), alert, restored, nil) || !d.Enqueue(context.Background(), alert, downAgain, nil) {
		t.Fatal("a later transition was deduplicated")
	}
	if d.Enqueue(context.Background(), alert, contract.NewIncomingPush(contract.NewCallID(), now.Add(time.Minute), now), nil) {
		t.Fatal("call.incoming enqueued for the alert token")
	}
	d.Wait()
	if apns.calls != 3 {
		t.Fatalf("APNs sends = %d, want 3", apns.calls)
	}
}

// TestEnqueueThenTellsWhenTheDeliveryIsOver: finished runs once the
// delivery it started is over, retries included, and never for a push it
// didn't start.
func TestEnqueueThenTellsWhenTheDeliveryIsOver(t *testing.T) {
	now := time.Now().UTC()
	fcm := &stubSender{provider: contract.PushFCM, results: []error{&contract.PushError{Failure: contract.PushTransient, Status: "UNAVAILABLE"}}}
	d := NewDispatcher([]contract.PushSender{fcm}, WithBackoff([]time.Duration{5 * time.Millisecond}))
	target := contract.PushTarget{DeviceID: contract.NewDeviceID(), Provider: contract.PushFCM, Token: "tok-fcm"}
	msg := contract.NewServerChangedPush(contract.ServerChangeServerRestart, now)
	finished := make(chan int, 2)
	if !d.EnqueueThen(context.Background(), target, msg, func() {
		fcm.mu.Lock()
		finished <- fcm.calls
		fcm.mu.Unlock()
	}) {
		t.Fatal("not started")
	}
	select {
	case calls := <-finished:
		if calls != 2 {
			t.Fatalf("finished after %d attempts, want 2", calls)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("finished never ran")
	}
	if d.EnqueueThen(context.Background(), target, msg, func() { finished <- -1 }) {
		t.Fatal("a duplicate started")
	}
	d.Wait()
	select {
	case <-finished:
		t.Fatal("finished ran for a push that never started")
	default:
	}
}
