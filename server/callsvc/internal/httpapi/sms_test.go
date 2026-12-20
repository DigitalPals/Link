package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

type httpPixelSMS struct {
	mu       sync.Mutex
	inbox    []sms.RawMessage
	attempts map[string]sms.AttemptState
	sendErr  error
}

func (f *httpPixelSMS) Name() string                 { return "pixel" }
func (f *httpPixelSMS) Limits() sms.Limits           { return sms.DefaultLimits }
func (f *httpPixelSMS) Health(context.Context) error { return nil }
func (f *httpPixelSMS) ListMessages(context.Context) ([]sms.RawMessage, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	cp := make([]sms.RawMessage, len(f.inbox))
	copy(cp, f.inbox)
	return cp, nil
}
func (f *httpPixelSMS) SendAttempt(_ context.Context, id, recipient, body string) (sms.SendResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.attempts == nil {
		f.attempts = make(map[string]sms.AttemptState)
	}
	if f.sendErr != nil {
		f.attempts[id] = sms.AttemptUncertain
		return sms.SendResult{}, f.sendErr
	}
	f.attempts[id] = sms.AttemptSent
	return sms.SendResult{ProviderID: id, SentAt: time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)}, nil
}
func (f *httpPixelSMS) LookupAttempt(_ context.Context, id string) (sms.AttemptState, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if st, ok := f.attempts[id]; ok {
		return st, nil
	}
	return sms.AttemptUncertain, nil
}
func (f *httpPixelSMS) setAllAttempts(state sms.AttemptState) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for id := range f.attempts {
		f.attempts[id] = state
	}
}

func TestHTTPAPISMSEndpointsAndPagination(t *testing.T) {
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)
	prov := &httpPixelSMS{
		inbox: []sms.RawMessage{
			{ProviderID: "1", Direction: sms.DirectionInbound, Peer: "0612345678", Body: "First", Timestamp: now.Add(-2 * time.Minute)},
			{ProviderID: "2", Direction: sms.DirectionInbound, Peer: "Odido", Body: "Second", Timestamp: now.Add(-1 * time.Minute)},
		},
	}
	eng := engine.New(engine.Config{
		Version:     "test",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("C", 43),
		SMSProvider: prov,
		Now:         func() time.Time { return now },
	}, fs, st, noopARI{}, []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })

	devH, err := NewDeviceHandler(eng)
	if err != nil {
		t.Fatal(err)
	}
	admH := NewAdminHandler(eng)

	// Enroll a device.
	codeRec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
	if codeRec.Code != http.StatusCreated {
		t.Fatalf("create code: %d %s", codeRec.Code, codeRec.Body.String())
	}
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(codeRec.Body.Bytes(), &codeResp)

	enrRec := doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.10:1234", "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "1.0",
	})
	if enrRec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", enrRec.Code, enrRec.Body.String())
	}
	var enrResp contract.EnrollResponse
	_ = json.Unmarshal(enrRec.Body.Bytes(), &enrResp)
	tok := enrResp.Credentials.APIToken

	// 1. Sync inbox via POST /v1/sms/sync.
	syncRec := doReq(devH, http.MethodPost, contract.PathSMSSync, "10.42.0.10:1234", tok, nil)
	if syncRec.Code != http.StatusOK {
		t.Fatalf("sync: %d %s", syncRec.Code, syncRec.Body.String())
	}
	var syncResp contract.SMSSyncResponse
	_ = json.Unmarshal(syncRec.Body.Bytes(), &syncResp)
	if syncResp.NewInbound != 2 || syncResp.Status != contract.SMSAvailabilityReady {
		t.Fatalf("unexpected syncResp: %+v", syncResp)
	}

	// 2. Paginate GET /v1/sms/messages?limit=1.
	page1Rec := doReq(devH, http.MethodGet, contract.PathSMSMessages+"?limit=1", "10.42.0.10:1234", tok, nil)
	if page1Rec.Code != http.StatusOK {
		t.Fatalf("page1: %d %s", page1Rec.Code, page1Rec.Body.String())
	}
	var page1 contract.SMSMessagesResponse
	_ = json.Unmarshal(page1Rec.Body.Bytes(), &page1)
	if len(page1.Messages) != 1 || page1.Messages[0].Body != "Second" || page1.NextBefore == "" {
		t.Fatalf("unexpected page1: %+v", page1)
	}

	page2Rec := doReq(devH, http.MethodGet, contract.PathSMSMessages+"?limit=1&before="+page1.NextBefore, "10.42.0.10:1234", tok, nil)
	if page2Rec.Code != http.StatusOK {
		t.Fatalf("page2: %d %s", page2Rec.Code, page2Rec.Body.String())
	}
	var page2 contract.SMSMessagesResponse
	_ = json.Unmarshal(page2Rec.Body.Bytes(), &page2)
	if len(page2.Messages) != 1 || page2.Messages[0].Body != "First" || page2.NextBefore != "" {
		t.Fatalf("unexpected page2: %+v", page2)
	}

	// 3. Send SMS requires Idempotency-Key.
	noKeyRec := doReq(devH, http.MethodPost, contract.PathSMSMessages, "10.42.0.10:1234", tok, contract.SendSMSRequest{To: "0612345678", Body: "Hi"})
	if noKeyRec.Code != http.StatusBadRequest {
		t.Fatalf("missing idempotency key want 400, got %d", noKeyRec.Code)
	}

	// 4. Send SMS with commit timeout -> 202 Accepted, status=uncertain.
	prov.mu.Lock()
	prov.sendErr = &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, Message: "timeout"}
	prov.mu.Unlock()

	req := httptest.NewRequest(http.MethodPost, contract.PathSMSMessages, strings.NewReader(`{"to":"06 1234 5678","body":"On my way"}`))
	req.RemoteAddr = "10.42.0.10:1234"
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set(contract.HeaderIdempotencyKey, "44444444-4444-4444-8444-444444444444")
	rec := httptest.NewRecorder()
	devH.ServeHTTP(rec, req)
	if rec.Code != http.StatusAccepted {
		t.Fatalf("timeout send want 202, got %d %s", rec.Code, rec.Body.String())
	}
	var sendResp contract.SMSMessageResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &sendResp)
	if sendResp.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("want uncertain, got %s", sendResp.Message.Status)
	}

	check := doReq(devH, http.MethodPost, contract.PathSMSCheck, "10.42.0.10:1234", tok, contract.SMSCheckRequest{IdempotencyKey: "44444444-4444-4444-8444-444444444444"})
	var checked contract.SMSMessageResponse
	if check.Code != http.StatusOK || json.Unmarshal(check.Body.Bytes(), &checked) != nil || checked.Message.MessageID != sendResp.Message.MessageID || checked.Message.Status != contract.SMSStatusUncertain {
		t.Fatal("check did not return the uncertain row")
	}

	// 5. GET /v1/sms/messages/{id} fetches the message.
	getRec := doReq(devH, http.MethodGet, contract.MessagePath(contract.PathSMSMessage, sendResp.Message.MessageID), "10.42.0.10:1234", tok, nil)
	if getRec.Code != http.StatusOK {
		t.Fatalf("get sms: %d %s", getRec.Code, getRec.Body.String())
	}

	// 6. Reconcile once the Pixel reports definite failure marks failed, then retry succeeds with 200.
	now = now.Add(20 * time.Second)
	prov.setAllAttempts(sms.AttemptFailed)
	recRec := doReq(devH, http.MethodPost, contract.MessagePath(contract.PathSMSMessageReconcile, sendResp.Message.MessageID), "10.42.0.10:1234", tok, nil)
	if recRec.Code != http.StatusOK {
		t.Fatalf("reconcile: %d %s", recRec.Code, recRec.Body.String())
	}
	var recResp contract.SMSMessageResponse
	_ = json.Unmarshal(recRec.Body.Bytes(), &recResp)
	if recResp.Message.Status != contract.SMSStatusFailed {
		t.Fatalf("want failed after reconcile, got %s", recResp.Message.Status)
	}

	prov.mu.Lock()
	prov.sendErr = nil
	prov.mu.Unlock()
	retryRec := doReq(devH, http.MethodPost, contract.MessagePath(contract.PathSMSMessageRetry, sendResp.Message.MessageID), "10.42.0.10:1234", tok, nil)
	if retryRec.Code != http.StatusOK {
		t.Fatalf("retry: %d %s", retryRec.Code, retryRec.Body.String())
	}
	var retryResp contract.SMSMessageResponse
	_ = json.Unmarshal(retryRec.Body.Bytes(), &retryResp)
	if retryResp.Message.Status != contract.SMSStatusSent {
		t.Fatalf("want sent after retry, got %s", retryResp.Message.Status)
	}

	// 7. Admin API exposes metadata ONLY — never bodies or raw phone numbers!
	admRec := doReq(admH, http.MethodGet, contract.PathAdminSMS, "", "", nil)
	if admRec.Code != http.StatusOK {
		t.Fatalf("admin sms: %d %s", admRec.Code, admRec.Body.String())
	}
	admBody := admRec.Body.String()
	for _, secret := range []string{"On my way", "First", "Second", "+31612345678", "0612345678"} {
		if strings.Contains(admBody, secret) {
			t.Fatalf("admin sms leaked %q: %s", secret, admBody)
		}
	}
}
