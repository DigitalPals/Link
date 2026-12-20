package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

type fakeSMSProvider struct {
	mu          sync.Mutex
	inbox       []sms.RawMessage
	listErr     error
	sendErr     error
	sendHook    func(id, recipient, body string) (sms.SendResult, error)
	lookupHook  func(id string) (sms.AttemptState, error)
	attempts    map[string]sms.AttemptState
	ackImported bool
	sent        []struct {
		ID        string
		Recipient string
		Body      string
	}
}

func (f *fakeSMSProvider) Name() string       { return "fake-pixel" }
func (f *fakeSMSProvider) Limits() sms.Limits { return sms.DefaultLimits }
func (f *fakeSMSProvider) Health(context.Context) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.listErr
}
func (f *fakeSMSProvider) ListMessages(context.Context) ([]sms.RawMessage, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.listErr != nil {
		return nil, f.listErr
	}
	cp := make([]sms.RawMessage, len(f.inbox))
	copy(cp, f.inbox)
	return cp, nil
}
func (f *fakeSMSProvider) SendAttempt(_ context.Context, id, recipient, body string) (sms.SendResult, error) {
	f.mu.Lock()
	if f.attempts == nil {
		f.attempts = make(map[string]sms.AttemptState)
	}
	f.sent = append(f.sent, struct {
		ID        string
		Recipient string
		Body      string
	}{id, recipient, body})
	hook := f.sendHook
	err := f.sendErr
	if hook == nil {
		switch {
		case err == nil:
			f.attempts[id] = sms.AttemptSent
		case !sms.IsAmbiguous(err) && sms.KindOf(err) == sms.ErrKindRejected:
			f.attempts[id] = sms.AttemptFailed
		default:
			f.attempts[id] = sms.AttemptUncertain
		}
	}
	f.mu.Unlock()
	if hook != nil {
		return hook(id, recipient, body)
	}
	if err != nil {
		if !sms.IsAmbiguous(err) && sms.KindOf(err) == sms.ErrKindRejected && sms.ProviderIDFrom(err) == "" {
			return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id, Message: err.Error()}
		}
		return sms.SendResult{}, err
	}
	return sms.SendResult{ProviderID: id, SentAt: time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)}, nil
}
func (f *fakeSMSProvider) LookupAttempt(_ context.Context, id string) (sms.AttemptState, error) {
	f.mu.Lock()
	hook := f.lookupHook
	listErr := f.listErr
	st, ok := f.attempts[id]
	f.mu.Unlock()
	if hook != nil {
		return hook(id)
	}
	if listErr != nil {
		return sms.AttemptUncertain, listErr
	}
	if ok {
		return st, nil
	}
	return sms.AttemptUncertain, nil
}
func (f *fakeSMSProvider) Imported(ids []string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if !f.ackImported || len(ids) == 0 {
		return nil
	}
	acked := make(map[string]bool, len(ids))
	for _, id := range ids {
		acked[id] = true
	}
	kept := f.inbox[:0]
	for _, m := range f.inbox {
		if !acked[m.ProviderID] {
			kept = append(kept, m)
		}
	}
	f.inbox = kept
	return nil
}
func (f *fakeSMSProvider) setAttempt(id string, state sms.AttemptState) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.attempts == nil {
		f.attempts = make(map[string]sms.AttemptState)
	}
	f.attempts[id] = state
}
func (f *fakeSMSProvider) lastAttemptID() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.sent) == 0 {
		return ""
	}
	return f.sent[len(f.sent)-1].ID
}
func (f *fakeSMSProvider) sendCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.sent)
}

func newSMSTestEnv(t *testing.T, prov sms.AttemptProvider) (*Engine, *fakeSMSProvider, *fakePushSender, *fakePushSender, *bytes.Buffer, *time.Time) {
	t.Helper()
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	var logBuf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logBuf, &slog.HandlerOptions{Level: slog.LevelDebug}))

	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}

	var fake *fakeSMSProvider
	if p, ok := prov.(*fakeSMSProvider); ok {
		fake = p
	}

	eng := New(Config{
		Version:     "test",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("B", 43),
		SMSProvider: prov,
		Now:         func() time.Time { return now },
		Logger:      logger,
	}, fs, st, newFakeARI(), []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })
	return eng, fake, apns, fcm, &logBuf, &now
}

func enrollTwoPhones(t *testing.T, eng *Engine) (contract.DeviceID, contract.DeviceID) {
	t.Helper()
	c1, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	r1, apiErr := eng.Enroll(context.Background(), "10.42.0.11", contract.EnrollRequest{
		Code:       c1.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "1.0",
		Push: &contract.PushRegistration{
			Provider:    contract.PushAPNsVoIP,
			Token:       strings.Repeat("a", 64),
			Environment: contract.APNsProduction,
		},
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}

	c2, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Galaxy Z Fold8"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	r2, apiErr := eng.Enroll(context.Background(), "10.42.0.12", contract.EnrollRequest{
		Code:       c2.Code,
		Platform:   contract.PlatformAndroid,
		DeviceName: "Galaxy Z Fold8",
		AppVersion: "1.0",
		Push: &contract.PushRegistration{
			Provider: contract.PushFCM,
			Token:    "fcm-token-fold8-xyz",
		},
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	return r1.Device.DeviceID, r2.Device.DeviceID
}

func TestSMSInboundDeduplicationAndSharedSSEAndMinimalPush(t *testing.T) {
	prov := &fakeSMSProvider{
		inbox: []sms.RawMessage{
			{
				ProviderID: "101",
				Direction:  sms.DirectionInbound,
				Peer:       "0612345678",
				Body:       "CANARY-INBOUND-BODY-554433",
				Timestamp:  time.Date(2026, 12, 10, 21, 0, 5, 0, time.UTC),
			},
			{
				ProviderID: "102",
				Direction:  sms.DirectionInbound,
				Peer:       "Odido",
				Body:       "Welkom bij Odido",
				Timestamp:  time.Date(2026, 12, 10, 21, 1, 0, 0, time.UTC),
			},
		},
	}
	eng, _, apns, fcm, logBuf, _ := newSMSTestEnv(t, prov)
	iosID, androidID := enrollTwoPhones(t, eng)

	iosCh, unsubIOS := eng.SSE().Subscribe(iosID)
	defer unsubIOS()
	andCh, unsubAnd := eng.SSE().Subscribe(androidID)
	defer unsubAnd()

	// Poll 1: ingests 2 messages.
	sync1, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil {
		t.Fatalf("SyncSMS 1: %v", apiErr)
	}
	if sync1.NewInbound != 2 {
		t.Fatalf("want 2 new inbound, got %d", sync1.NewInbound)
	}
	eng.PushWait()

	// Poll 2 with identical provider journal: 0 new inbound (deduplicated!).
	sync2, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil {
		t.Fatalf("SyncSMS 2: %v", apiErr)
	}
	if sync2.NewInbound != 0 {
		t.Fatalf("expected 0 new inbound on repeat poll, got %d", sync2.NewInbound)
	}

	// Poll 3 adds a second identical text in same minute with a DISTINCT provider_id -> kept!
	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{
		ProviderID: "103",
		Direction:  sms.DirectionInbound,
		Peer:       "0612345678",
		Body:       "CANARY-INBOUND-BODY-554433",
		Timestamp:  time.Date(2026, 12, 10, 21, 0, 15, 0, time.UTC),
	})
	prov.mu.Unlock()

	sync3, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil || sync3.NewInbound != 1 {
		t.Fatalf("SyncSMS 3: sync=%+v err=%v", sync3, apiErr)
	}
	eng.PushWait()

	list := eng.ListSMSMessages(contract.SMSQuery{Limit: 50})
	if len(list.Messages) != 3 {
		t.Fatalf("want 3 messages in shared inbox, got %d", len(list.Messages))
	}
	if list.Messages[0].Peer != "Odido" || list.Messages[1].Peer != "+31612345678" {
		t.Fatalf("unexpected order/peers: %+v", list.Messages)
	}

	// Both phones received SSE EventSMS notifications.
	for name, ch := range map[string]<-chan SSEEvent{"iOS": iosCh, "Android": andCh} {
		select {
		case ev := <-ch:
			if ev.Type != contract.EventSMS {
				t.Fatalf("%s expected EventSMS, got %s", name, ev.Type)
			}
		case <-time.After(time.Second):
			t.Fatalf("%s did not receive EventSMS", name)
		}
	}

	// APNs VoIP must receive ZERO sms.received pushes!
	apns.mu.Lock()
	apnsCount := len(apns.sent)
	apns.mu.Unlock()
	if apnsCount != 0 {
		t.Fatalf("APNs VoIP must receive 0 SMS pushes, got %d", apnsCount)
	}

	// FCM received exactly 3 sms.received pushes (1 per distinct inbound SMS),
	// with ZERO message bodies and ZERO phone numbers.
	fcm.mu.Lock()
	fcmSent := append([]sentPush(nil), fcm.sent...)
	fcm.mu.Unlock()
	if len(fcmSent) != 3 {
		t.Fatalf("expected 3 FCM sms.received pushes, got %d", len(fcmSent))
	}
	for _, p := range fcmSent {
		if p.msg.Kind != contract.PushSMSReceived || !p.msg.MessageID.Valid() || p.msg.CallID != "" {
			t.Fatalf("unexpected FCM SMS push: %+v", p.msg)
		}
		data, err := p.msg.FCMData()
		if err != nil {
			t.Fatal(err)
		}
		raw, _ := json.Marshal(data)
		if strings.Contains(string(raw), "CANARY-INBOUND-BODY-554433") || strings.Contains(string(raw), "612345678") || strings.Contains(string(raw), "Odido") {
			t.Fatalf("FCM push leaked sensitive data: %s", raw)
		}
	}

	// Logs and Admin API must NEVER contain message body or raw phone number.
	logs := logBuf.String()
	for _, secret := range []string{"CANARY-INBOUND-BODY-554433", "Welkom bij Odido", "+31612345678", "0612345678"} {
		if strings.Contains(logs, secret) {
			t.Fatalf("logs leaked %q: %s", secret, logs)
		}
	}
	adminJSON, _ := json.Marshal(eng.AdminListSMS())
	for _, secret := range []string{"CANARY-INBOUND-BODY-554433", "Welkom bij Odido", "+31612345678", "0612345678"} {
		if strings.Contains(string(adminJSON), secret) {
			t.Fatalf("AdminListSMS leaked %q: %s", secret, adminJSON)
		}
	}
}

func TestSMSSyncOnlyPushesConfirmedInbound(t *testing.T) {
	prov := &fakeSMSProvider{
		inbox: []sms.RawMessage{
			{ProviderID: "1", Direction: sms.DirectionOutbound, Peer: "0600000000", Body: "Outbound ignored"},
			{ProviderID: "2", Peer: "0600000000", Body: "Unrecognized direction"},
			{ProviderID: "", Direction: sms.DirectionInbound, Peer: "0600000000", Body: "Missing provider ID"},
		},
	}
	eng, _, _, fcm, _, _ := newSMSTestEnv(t, prov)
	enrollTwoPhones(t, eng)

	result, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil || result.NewInbound != 0 {
		t.Fatalf("SyncSMS = %+v, %v; want no new inbound texts", result, apiErr)
	}
	msgs := eng.ListSMSMessages(contract.SMSQuery{Limit: 50}).Messages
	if len(msgs) != 0 {
		t.Fatalf("messages = %+v, want none imported from non-inbound/unkeyed entries", msgs)
	}
	eng.PushWait()
	if len(fcm.sent) != 0 {
		t.Fatalf("sent %d unexpected FCM pushes", len(fcm.sent))
	}
}

func TestSMSSendTimeoutUncertainReconcileSentPreventsDoubleSend(t *testing.T) {
	prov := &fakeSMSProvider{
		sendErr: &sms.ProviderError{
			Kind:      sms.ErrKindTimeout,
			Ambiguous: true,
			Message:   "commit timed out",
		},
	}
	eng, _, _, _, logBuf, now := newSMSTestEnv(t, prov)
	iosID, _ := enrollTwoPhones(t, eng)

	const canaryBody = "CANARY-OUTBOUND-TIMEOUT-8822"
	key1 := "11111111-1111-4111-8111-111111111111"

	// 1. Send times out during Pixel commit -> 202 Accepted, status="uncertain".
	resp, status, apiErr := eng.SendSMS(context.Background(), iosID, key1, contract.SendSMSRequest{
		To:   "06 1234 5678",
		Body: canaryBody,
	})
	if apiErr != nil {
		t.Fatalf("SendSMS timeout unexpected apiErr: %v", apiErr)
	}
	if status != http.StatusAccepted || resp.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("got status=%d msgStatus=%s, want 202 uncertain", status, resp.Message.Status)
	}
	if prov.sendCount() != 1 {
		t.Fatalf("want 1 send call, got %d", prov.sendCount())
	}
	attemptID := prov.lastAttemptID()

	// 2. Client retries with SAME Idempotency-Key -> returns existing uncertain message without re-sending!
	replay, status2, apiErr := eng.SendSMS(context.Background(), iosID, key1, contract.SendSMSRequest{
		To:   "06 1234 5678",
		Body: canaryBody,
	})
	if apiErr != nil || status2 != http.StatusAccepted || replay.Message.MessageID != resp.Message.MessageID {
		t.Fatalf("idempotent replay failed: status=%d err=%v", status2, apiErr)
	}
	if prov.sendCount() != 1 {
		t.Fatalf("idempotent replay must not call provider again, count=%d", prov.sendCount())
	}

	// 3. Pixel is still unreachable -> RetrySMS MUST refuse with 409 sms_reconcile_required!
	prov.mu.Lock()
	prov.listErr = &sms.ProviderError{Kind: sms.ErrKindTransient, Message: "gateway unreachable"}
	prov.mu.Unlock()
	if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, resp.Message.MessageID); retryErr == nil || retryErr.Code != contract.ErrSMSReconcileRequired {
		t.Fatalf("expected sms_reconcile_required while gateway down, got %v", retryErr)
	}
	if prov.sendCount() != 1 {
		t.Fatalf("retry while unreachable must not send, count=%d", prov.sendCount())
	}

	// 4. Pixel comes back AND its journal confirms attemptID WAS actually sent!
	*now = now.Add(20 * time.Second)
	prov.mu.Lock()
	prov.listErr = nil
	prov.sendErr = nil
	prov.mu.Unlock()
	prov.setAttempt(attemptID, sms.AttemptSent)

	// 5. RetrySMS reconciles first, discovers it WAS sent, marks it sent, and does NOT double-send!
	reconciled, retryStatus, retryErr := eng.RetrySMS(context.Background(), iosID, resp.Message.MessageID)
	if retryErr != nil {
		t.Fatalf("RetrySMS reconcile-found failed: %v", retryErr)
	}
	if retryStatus != http.StatusOK || reconciled.Message.Status != contract.SMSStatusSent {
		t.Fatalf("got status=%d msgStatus=%s, want 200 sent", retryStatus, reconciled.Message.Status)
	}
	if prov.sendCount() != 1 {
		t.Fatalf("reconcile discovered sent: MUST NOT double-send, count=%d", prov.sendCount())
	}

	// Privacy check: canary body never logged.
	if strings.Contains(logBuf.String(), canaryBody) {
		t.Fatalf("logs leaked outbound canary body: %s", logBuf.String())
	}
}

func TestSMSSendTimeoutReconciledFailedThenRetriedSafely(t *testing.T) {
	prov := &fakeSMSProvider{
		sendErr: &sms.ProviderError{
			Kind:      sms.ErrKindTimeout,
			Ambiguous: true,
			Message:   "commit timed out",
		},
	}
	eng, _, _, _, _, now := newSMSTestEnv(t, prov)
	iosID, _ := enrollTwoPhones(t, eng)

	key1 := "22222222-2222-4222-8222-222222222222"
	resp, status, apiErr := eng.SendSMS(context.Background(), iosID, key1, contract.SendSMSRequest{
		To:   "+31612345678",
		Body: "Hello after timeout",
	})
	if apiErr != nil || status != http.StatusAccepted || resp.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("initial timeout send: status=%d err=%v", status, apiErr)
	}
	attemptID := prov.lastAttemptID()

	// Without positive failure evidence, elapsed time alone keeps status=uncertain and blocks retry.
	*now = now.Add(time.Hour)
	rec1, apiErr := eng.ReconcileSMS(context.Background(), resp.Message.MessageID)
	if apiErr != nil || rec1.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("without failure evidence want uncertain, got %+v err=%v", rec1, apiErr)
	}
	if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, resp.Message.MessageID); retryErr == nil || retryErr.Code != contract.ErrSMSReconcileRequired {
		t.Fatalf("while uncertain retry must be refused with sms_reconcile_required, got %v", retryErr)
	}

	// Once Pixel confirms AttemptFailed, reconcile transitions to failed.
	prov.setAttempt(attemptID, sms.AttemptFailed)
	rec2, apiErr := eng.ReconcileSMS(context.Background(), resp.Message.MessageID)
	if apiErr != nil || rec2.Message.Status != contract.SMSStatusFailed {
		t.Fatalf("after confirmed failure want failed, got %+v err=%v", rec2, apiErr)
	}

	// Now retry succeeds cleanly!
	prov.mu.Lock()
	prov.sendErr = nil
	prov.mu.Unlock()

	retried, retryStatus, retryErr := eng.RetrySMS(context.Background(), iosID, resp.Message.MessageID)
	if retryErr != nil || retryStatus != http.StatusOK || retried.Message.Status != contract.SMSStatusSent {
		t.Fatalf("retry after confirmed failure failed: status=%d msg=%+v err=%v", retryStatus, retried, retryErr)
	}
	if prov.sendCount() != 2 {
		t.Fatalf("want 2 total provider send attempts, got %d", prov.sendCount())
	}
}

func TestSMSValidationAndUnsupportedLeavesVoiceUnaffected(t *testing.T) {
	prov := &fakeSMSProvider{
		listErr: &sms.ProviderError{Kind: sms.ErrKindUnsupported, Message: "unsupported"},
	}
	eng, _, _, _, _, now := newSMSTestEnv(t, prov)
	iosID, _ := enrollTwoPhones(t, eng)

	// Validation rejections never touch the provider.
	badCases := []struct {
		to   string
		body string
		want contract.ErrorCode
	}{
		{"112", "Help", contract.ErrNumberEmergency},
		{"09001234", "Premium", contract.ErrNumberPremium},
		{"+442079460958", "Intl", contract.ErrNumberInternational},
		{"1233", "Voicemail short code", contract.ErrNumberNotAllowed},
		{"0612345678", "   ", contract.ErrSMSBodyEmpty},
		{"0612345678", strings.Repeat("a", 71), contract.ErrSMSBodyTooLong},
		{"0612345678", "Hi 😀", contract.ErrSMSBodyUnsupportedChars},
	}
	for i, tc := range badCases {
		*now = now.Add(2 * time.Minute)
		key := "33333333-3333-4333-8333-33333333333" + string(rune('0'+i))
		_, _, apiErr := eng.SendSMS(context.Background(), iosID, key, contract.SendSMSRequest{To: tc.to, Body: tc.body})
		if apiErr == nil || apiErr.Code != tc.want {
			t.Errorf("[%d] want %s, got %v", i, tc.want, apiErr)
		}
	}
	if prov.sendCount() != 0 {
		t.Fatalf("rejected requests must never touch provider, count=%d", prov.sendCount())
	}

	// Unsupported gateway returns sms_unsupported on sync, marks sms_status=unsupported,
	// while voice AdminHealth.Status remains "ok"!
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr == nil || apiErr.Code != contract.ErrSMSUnsupported {
		t.Fatalf("expected sms_unsupported, got %v", apiErr)
	}
	h := eng.AdminHealth()
	if h.Status != "ok" || !h.ARIConnected {
		t.Fatalf("voice health must remain ok when SMS is unsupported: %+v", h)
	}
	if h.SMSStatus != contract.SMSAvailabilityUnsupported {
		t.Fatalf("want sms_status=unsupported, got %s", h.SMSStatus)
	}
}

func TestSMSConcurrentSameKeyNeverDoubleSends(t *testing.T) {
	prov := &fakeSMSProvider{}
	prov.sendHook = func(id, _, _ string) (sms.SendResult, error) {
		time.Sleep(50 * time.Millisecond)
		prov.setAttempt(id, sms.AttemptSent)
		return sms.SendResult{ProviderID: id, SentAt: time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)}, nil
	}
	eng, _, _, _, _, _ := newSMSTestEnv(t, prov)
	iosID, _ := enrollTwoPhones(t, eng)

	const key = "66666666-6666-4666-8666-666666666666"
	var wg sync.WaitGroup
	ids := make([]contract.MessageID, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			r, st, err := eng.SendSMS(context.Background(), iosID, key, contract.SendSMSRequest{
				To:   "0612345678",
				Body: "Concurrent idempotency test",
			})
			if err != nil || st != http.StatusCreated {
				t.Errorf("goroutine %d: status=%d err=%v", idx, st, err)
				return
			}
			ids[idx] = r.Message.MessageID
		}(i)
	}
	wg.Wait()

	if prov.sendCount() != 1 {
		t.Fatalf("concurrent same-key SendSMS must call provider once, got %d", prov.sendCount())
	}
	if ids[0] == "" || ids[0] != ids[1] {
		t.Fatalf("expected identical message_id from both callers, got %q and %q", ids[0], ids[1])
	}
}

func TestSMSRetentionAndHistoricalPushGuards(t *testing.T) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	prov := &fakeSMSProvider{
		inbox: []sms.RawMessage{
			{
				ProviderID: "old-95d",
				Direction:  sms.DirectionInbound,
				Peer:       "0612345678",
				Body:       "Older than 90 days",
				Timestamp:  now.Add(-95 * 24 * time.Hour),
			},
			{
				ProviderID: "hist-2h",
				Direction:  sms.DirectionInbound,
				Peer:       "0612345678",
				Body:       "Two hours ago",
				Timestamp:  now.Add(-2 * time.Hour),
			},
		},
	}
	eng, _, _, fcm, _, _ := newSMSTestEnv(t, prov)
	enrollTwoPhones(t, eng)

	for i := 0; i < 3; i++ {
		res, apiErr := eng.SyncSMS(context.Background())
		if apiErr != nil {
			t.Fatalf("SyncSMS %d: %v", i, apiErr)
		}
		if i == 0 && res.NewInbound != 1 {
			t.Fatalf("poll 0: want 1 kept inbound (hist-2h), got %d", res.NewInbound)
		}
		if i > 0 && res.NewInbound != 0 {
			t.Fatalf("poll %d: expected 0 new inbound (no 90d re-import loop), got %d", i, res.NewInbound)
		}
	}
	eng.PushWait()

	// Neither the >90d pruned message nor the 2h-old historical message should spam FCM pushes.
	fcm.mu.Lock()
	gotPushes := len(fcm.sent)
	fcm.mu.Unlock()
	if gotPushes != 0 {
		t.Fatalf("expected 0 FCM pushes for old/historical SMS, got %d", gotPushes)
	}
}

func TestSMSFailedLaterConfirmedSentPreventsDoubleSend(t *testing.T) {
	prov := &fakeSMSProvider{
		sendErr: &sms.ProviderError{Kind: sms.ErrKindRejected, Message: "rejected"},
	}
	eng, _, _, _, _, _ := newSMSTestEnv(t, prov)
	iosID, _ := enrollTwoPhones(t, eng)

	_, _, apiErr := eng.SendSMS(context.Background(), iosID, "77777777-7777-4777-8777-777777777777", contract.SendSMSRequest{
		To:   "0612345678",
		Body: "Late confirmation",
	})
	if apiErr == nil {
		t.Fatal("expected initial rejection error")
	}
	list := eng.ListSMSMessages(contract.SMSQuery{Limit: 10})
	if len(list.Messages) != 1 || list.Messages[0].Status != contract.SMSStatusFailed {
		t.Fatalf("expected one failed message, got %+v", list.Messages)
	}
	msgID := list.Messages[0].MessageID
	attemptID := prov.lastAttemptID()

	// Later evidence confirms the attempt was sent -> SyncSMS promotes Failed -> Sent.
	prov.setAttempt(attemptID, sms.AttemptSent)
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatalf("SyncSMS late confirmation: %v", apiErr)
	}
	got, _ := eng.GetSMSMessage(msgID)
	if got.Message.Status != contract.SMSStatusSent {
		t.Fatalf("expected late-confirmed failed SMS to promote to sent, got %s", got.Message.Status)
	}

	// Retrying must now be refused as already sent.
	if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, msgID); retryErr == nil || retryErr.Code != contract.ErrSMSAlreadySent {
		t.Fatalf("expected sms_already_sent on retry, got %v", retryErr)
	}
}

func TestSMSCheckNeverSubmitsAndBlocksDelayedOriginal(t *testing.T) {
	ctx := context.Background()
	e, p, _, _, _, now := newSMSTestEnv(t, &fakeSMSProvider{})
	id, other := enrollTwoPhones(t, e)
	key := string(contract.NewCallID())
	check := contract.SMSCheckRequest{IdempotencyKey: key}
	req := contract.SendSMSRequest{To: "0612345678", Body: "Synthetic"}
	if _, err := e.CheckSMS(ctx, other, check); err == nil || err.Code != contract.ErrSMSSendUnknown {
		t.Fatal("missing key")
	}
	_, disk, openErr := store.Open(e.store.Dir())
	if openErr != nil {
		t.Fatal(openErr)
	}
	if ent := disk.SMSIdempotency[string(other)+":"+key]; ent == nil || !ent.Blocked || ent.Body != "" || ent.RawTo != "" {
		t.Fatal("missing or non-minimal durable block")
	}
	if _, _, err := e.SendSMS(ctx, other, key, req); err == nil || err.Code != contract.ErrSMSSendUnknown || p.sendCount() != 0 {
		t.Fatal("late submission")
	}
	sent, _, err := e.SendSMS(ctx, id, key, req)
	if err != nil {
		t.Fatal(err)
	}
	if got, err := e.CheckSMS(ctx, id, check); err != nil || got.Message.MessageID != sent.Message.MessageID {
		t.Fatal("wrong record")
	}
	if err := e.DeleteSMS(id, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{sent.Message.MessageID}}); err != nil {
		t.Fatal(err)
	}
	if _, err := e.CheckSMS(ctx, id, check); err == nil || err.Code != contract.ErrSMSSendUnknown {
		t.Fatal("deleted SMS returned")
	}
	*now = now.Add(25 * time.Hour)
	if _, err := e.CheckSMS(ctx, id, check); err == nil || err.Code != contract.ErrSMSSendUnknown {
		t.Fatal("expired key")
	}
	if _, _, err := e.SendSMS(ctx, id, key, req); err == nil || err.Code != contract.ErrSMSSendUnknown || p.sendCount() != 1 {
		t.Fatal("check allowed duplicate send")
	}
}

func TestSMSCheckWaitsForSubmission(t *testing.T) {
	ctx := context.Background()
	p := &fakeSMSProvider{}
	started, release := make(chan struct{}), make(chan struct{})
	p.sendHook = func(id, _, _ string) (sms.SendResult, error) {
		close(started)
		<-release
		return sms.SendResult{ProviderID: id, SentAt: time.Now()}, nil
	}
	e, _, _, _, _, _ := newSMSTestEnv(t, p)
	id, _ := enrollTwoPhones(t, e)
	key := string(contract.NewCallID())
	done := make(chan contract.SMSMessageResponse, 1)
	go func() {
		sent, _, _ := e.SendSMS(ctx, id, key, contract.SendSMSRequest{To: "0612345678", Body: "Synthetic"})
		done <- sent
	}()
	<-started
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if _, err := e.CheckSMS(cancelled, id, contract.SMSCheckRequest{IdempotencyKey: key}); err == nil || err.Code != contract.ErrSMSUnavailable {
		t.Error("did not wait for send")
	}
	close(release)
	got, err := e.CheckSMS(ctx, id, contract.SMSCheckRequest{IdempotencyKey: key})
	if sent := <-done; err != nil || got.Message.MessageID != sent.Message.MessageID || p.sendCount() != 1 {
		t.Fatal("lost in-flight send")
	}
}
