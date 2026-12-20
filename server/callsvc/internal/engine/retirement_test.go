package engine

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	gwcontract "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

func TestRetirementLoadsExistingStateWithoutImportOrResend(t *testing.T) {
	dir := t.TempDir()
	stateDir := filepath.Join(dir, "state")
	baseTime := time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)

	// Seed a realistic pre-retirement disk store with call history, deleted
	// history markers, legacy (!AttemptProvider) SMS records, Pixel SMS
	// records, legacy and Pixel tombstones, and an idempotency entry.
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	t1 := baseTime.Add(-2 * time.Hour)
	t2 := baseTime.Add(-90 * time.Minute)
	t3 := baseTime.Add(-45 * time.Minute)
	t4 := baseTime.Add(-30 * time.Minute)
	t5 := baseTime.Add(-20 * time.Minute)
	t6 := baseTime.Add(-15 * time.Minute)
	t7 := baseTime.Add(-10 * time.Minute)
	t8 := baseTime.Add(-5 * time.Minute)

	callInID := contract.NewCallID()
	callOutID := contract.NewCallID()
	deletedCallID := contract.NewCallID()
	t1Ans := t1.Add(5 * time.Second)
	t2Ans := t2.Add(5 * time.Second)
	st.History = []*store.HistoryRecord{
		{
			CallID:     callInID,
			Direction:  contract.DirectionInbound,
			EndReason:  contract.EndCompleted,
			Remote:     contract.RemoteParty{Number: "+31612345678", Presentation: contract.PresentationAllowed},
			StartedAt:  t1,
			AnsweredAt: &t1Ans,
			EndedAt:    t1.Add(time.Minute),
		},
		{
			CallID:     callOutID,
			Direction:  contract.DirectionOutbound,
			EndReason:  contract.EndCompleted,
			Remote:     contract.RemoteParty{Number: "+31687654321", Presentation: contract.PresentationAllowed},
			StartedAt:  t2,
			AnsweredAt: &t2Ans,
			EndedAt:    t2.Add(2 * time.Minute),
		},
	}
	st.Calls[deletedCallID] = &store.Call{
		ID:        deletedCallID,
		Direction: contract.DirectionInbound,
		State:     contract.StateEnded,
		EndReason: contract.EndCallerCancelled,
		Remote:    contract.RemoteParty{Number: "+31699998888", Presentation: contract.PresentationAllowed},
		CreatedAt: t2,
		EndedAt:   &t2Ans,
	}
	st.DeletedHistory = map[contract.CallID]bool{
		deletedCallID: true,
	}

	legacyInID := contract.NewMessageID()
	legacySentID := contract.NewMessageID()
	legacyUncertainID := contract.NewMessageID()
	legacyInterruptedID := contract.NewMessageID()
	legacyFailedID := contract.NewMessageID()
	pixelInID := contract.NewMessageID()
	pixelSentID := contract.NewMessageID()
	pixelUncertainID := contract.NewMessageID()
	pixelFailedID := contract.NewMessageID()

	st.SetSMS([]*store.SMSRecord{
		{
			ID:          legacyInID,
			Direction:   contract.DirectionInbound,
			Peer:        "Odido",
			Body:        "legacy inbound text",
			Status:      contract.SMSStatusReceived,
			ProviderID:  "legacy-101",
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, "Odido", t1, "legacy inbound text"),
			CreatedAt:   t1,
			UpdatedAt:   t1,
		},
		{
			ID:          legacySentID,
			Direction:   contract.DirectionOutbound,
			Peer:        "+31612345678",
			Body:        "legacy sent text",
			Status:      contract.SMSStatusSent,
			ProviderID:  "legacy-102",
			Fingerprint: store.SMSFingerprint(contract.DirectionOutbound, "+31612345678", t2, "legacy sent text"),
			CreatedAt:   t2,
			UpdatedAt:   t2,
			SentAt:      &t2,
		},
		{
			ID:             legacyUncertainID,
			Direction:      contract.DirectionOutbound,
			Peer:           "+31612345678",
			Body:           "legacy uncertain text",
			Status:         contract.SMSStatusUncertain,
			Fingerprint:    store.SMSFingerprint(contract.DirectionOutbound, "+31612345678", t3, "legacy uncertain text"),
			CreatedAt:      t3,
			UpdatedAt:      t3,
			UncertainSince: &t3,
		},
		{
			ID:          legacyInterruptedID,
			Direction:   contract.DirectionOutbound,
			Peer:        "+31611112222",
			Body:        "legacy interrupted text",
			Status:      contract.SMSStatusUncertain,
			Fingerprint: store.SMSFingerprint(contract.DirectionOutbound, "+31611112222", t4, "legacy interrupted text"),
			CreatedAt:   t4,
			UpdatedAt:   t4,
		},
		{
			ID:            legacyFailedID,
			Direction:     contract.DirectionOutbound,
			Peer:          "+31612345678",
			Body:          "legacy failed text",
			Status:        contract.SMSStatusFailed,
			FailureReason: "not_found_after_timeout",
			Fingerprint:   store.SMSFingerprint(contract.DirectionOutbound, "+31612345678", t5, "legacy failed text"),
			CreatedAt:     t5,
			UpdatedAt:     t5,
		},
		{
			ID:              pixelInID,
			Direction:       contract.DirectionInbound,
			Peer:            "+31622223333",
			Body:            "pixel inbound text",
			Status:          contract.SMSStatusReceived,
			ProviderID:      "px-in-1",
			AttemptProvider: true,
			Fingerprint:     store.SMSFingerprint(contract.DirectionInbound, "+31622223333", t6, "pixel inbound text"),
			CreatedAt:       t6,
			UpdatedAt:       t6,
		},
		{
			ID:              pixelSentID,
			Direction:       contract.DirectionOutbound,
			Peer:            "+31622223333",
			Body:            "pixel sent text",
			Status:          contract.SMSStatusSent,
			ProviderID:      "px-out-sent",
			AttemptProvider: true,
			Fingerprint:     store.SMSFingerprint(contract.DirectionOutbound, "+31622223333", t7, "pixel sent text"),
			CreatedAt:       t7,
			UpdatedAt:       t7,
			SentAt:          &t7,
		},
		{
			ID:              pixelUncertainID,
			Direction:       contract.DirectionOutbound,
			Peer:            "+31633334444",
			Body:            "pixel uncertain text",
			Status:          contract.SMSStatusUncertain,
			ProviderID:      "px-out-unc",
			AttemptProvider: true,
			Fingerprint:     store.SMSFingerprint(contract.DirectionOutbound, "+31633334444", t8, "pixel uncertain text"),
			CreatedAt:       t8,
			UpdatedAt:       t8,
			UncertainSince:  &t8,
		},
		{
			ID:              pixelFailedID,
			Direction:       contract.DirectionOutbound,
			Peer:            "+31644445555",
			Body:            "pixel failed text",
			Status:          contract.SMSStatusFailed,
			FailureReason:   "rejected",
			ProviderID:      "px-out-fail",
			AttemptProvider: true,
			Fingerprint:     store.SMSFingerprint(contract.DirectionOutbound, "+31644445555", t8.Add(time.Minute), "pixel failed text"),
			CreatedAt:       t8.Add(time.Minute),
			UpdatedAt:       t8.Add(time.Minute),
		},
	})
	st.SMSTombstones = []*store.SMSTombstone{
		{
			Direction:   contract.DirectionInbound,
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, "Odido", t1, "deleted legacy text"),
			PeerBody:    store.SMSPeerBodyHash("Odido", "deleted legacy text"),
			CreatedAt:   t1,
		},
		{
			Direction:   contract.DirectionInbound,
			ProviderID:  "px-in-deleted",
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, "Odido", t6, "deleted pixel text"),
			PeerBody:    store.SMSPeerBodyHash("Odido", "deleted pixel text"),
			CreatedAt:   t6,
		},
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}

	// Re-open with a Pixel AttemptProvider whose inbox redelivers an already-
	// imported Pixel receipt and a tombstoned Pixel receipt.
	fs2, st2, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	prov := newSignalingAttemptProvider(4)
	prov.inbox = []sms.RawMessage{
		{ProviderID: "px-in-1", Direction: sms.DirectionInbound, Peer: "+31622223333", Body: "pixel inbound text", Timestamp: t6},
		{ProviderID: "px-in-deleted", Direction: sms.DirectionInbound, Peer: "Odido", Body: "deleted pixel text", Timestamp: t6},
	}
	prov.lookup = func(id string) (sms.AttemptState, error) {
		switch id {
		case "px-out-fail":
			return sms.AttemptFailed, nil
		default:
			return sms.AttemptUncertain, nil
		}
	}
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	eng := New(Config{
		Version:         "test",
		APIBaseURL:      "https://10.42.0.66:8443",
		SPKIPin:         strings.Repeat("D", 43),
		SMSProvider:     prov,
		SMSPollInterval: time.Hour,
		Now:             func() time.Time { return baseTime },
		Logger:          slog.New(slog.NewJSONHandler(&syncBuffer{}, nil)),
	}, fs2, st2, newFakeARI(), []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	eng.OnARIConnect(context.Background())
	iosID, _ := enrollTwoPhones(t, eng)

	// Record an idempotency entry bound to the enrolled device for legacySentID.
	legacyIdemKey := string(contract.NewCallID())
	eng.mu.Lock()
	eng.state.SMSIdempotency[string(iosID)+":"+legacyIdemKey] = &store.SMSIdempotencyEntry{
		Key:       legacyIdemKey,
		DeviceID:  iosID,
		RawTo:     "+31612345678",
		Body:      "legacy sent text",
		MessageID: legacySentID,
		CreatedAt: t2,
		ExpiresAt: baseTime.Add(time.Hour),
	}
	eng.mu.Unlock()

	res, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil {
		t.Fatalf("SyncSMS failed: %v", apiErr)
	}
	if res.NewInbound != 0 || res.ReconciledSent != 0 || res.ReconciledFailed != 0 {
		t.Fatalf("unexpected sync changes on existing state: %+v", res)
	}
	eng.PushWait()
	if prov.sendN.Load() != 0 {
		t.Fatalf("SyncSMS resent outbound messages: sendN=%d", prov.sendN.Load())
	}
	if len(fcm.Sent()) != 0 || len(apns.Sent()) != 0 {
		t.Fatalf("SyncSMS sent spurious pushes: fcm=%d apns=%d", len(fcm.Sent()), len(apns.Sent()))
	}

	// Call history and deletion markers survive intact.
	hist := eng.ListHistory(iosID, contract.HistoryQuery{Limit: 20})
	if len(hist.Entries) != 2 {
		t.Fatalf("expected 2 preserved history entries, got %d", len(hist.Entries))
	}
	if !eng.state.DeletedHistory[deletedCallID] {
		t.Fatalf("deleted history marker lost: %+v", eng.state.DeletedHistory)
	}

	// All 9 SMS messages and both tombstones survive intact without duplicates.
	msgs := eng.ListSMSMessages(contract.SMSQuery{Limit: 50}).Messages
	if len(msgs) != 9 {
		t.Fatalf("expected 9 preserved SMS messages, got %d", len(msgs))
	}
	if len(eng.state.SMSTombstones) != 2 {
		t.Fatalf("expected 2 preserved SMS tombstones, got %d", len(eng.state.SMSTombstones))
	}

	// Legacy uncertain and failed rows are preserved untouched and never resent.
	for _, id := range []contract.MessageID{legacyUncertainID, legacyInterruptedID} {
		got, err := eng.GetSMSMessage(id)
		if err != nil || got.Message.Status != contract.SMSStatusUncertain {
			t.Fatalf("legacy uncertain %s changed: %+v err=%v", id, got, err)
		}
		if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, id); retryErr == nil || retryErr.Code != contract.ErrSMSReconcileRequired {
			t.Fatalf("RetrySMS(%s) = %v, want sms_reconcile_required", id, retryErr)
		}
	}
	if got, err := eng.GetSMSMessage(legacyFailedID); err != nil || got.Message.Status != contract.SMSStatusFailed || got.Message.FailureReason != "not_found_after_timeout" {
		t.Fatalf("legacy failed changed: %+v err=%v", got, err)
	}
	if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, legacyFailedID); retryErr == nil || retryErr.Code != contract.ErrSMSReconcileRequired {
		t.Fatalf("RetrySMS(legacyFailed) = %v, want sms_reconcile_required", retryErr)
	}

	// Sending matching peer+body against a legacy uncertain record is blocked.
	if _, _, sendErr := eng.SendSMS(context.Background(), iosID, string(contract.NewCallID()), contract.SendSMSRequest{
		To:   "+31612345678",
		Body: "legacy uncertain text",
	}); sendErr == nil || sendErr.Code != contract.ErrSMSReconcileRequired {
		t.Fatalf("SendSMS matching legacy uncertain = %v, want sms_reconcile_required", sendErr)
	}

	// Replaying an idempotency key for a legacy sent record returns it without resending.
	replay, status, replayErr := eng.SendSMS(context.Background(), iosID, legacyIdemKey, contract.SendSMSRequest{
		To:   "+31612345678",
		Body: "legacy sent text",
	})
	if replayErr != nil || status != http.StatusCreated || replay.Message.MessageID != legacySentID {
		t.Fatalf("idempotent replay = %+v status=%d err=%v", replay, status, replayErr)
	}
	if prov.sendN.Load() != 0 {
		t.Fatalf("legacy state checks triggered outbound send: sendN=%d", prov.sendN.Load())
	}
	eng.Close()

	// Re-open without an SMS provider: history, SMS, and tombstones remain readable.
	fs3, st3, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	engNoSMS := New(Config{
		Version:    "test",
		APIBaseURL: "https://10.42.0.66:8443",
		SPKIPin:    strings.Repeat("D", 43),
		Now:        func() time.Time { return baseTime },
		Logger:     slog.New(slog.NewJSONHandler(&syncBuffer{}, nil)),
	}, fs3, st3, newFakeARI(), []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
	)
	defer engNoSMS.Close()
	if got := engNoSMS.ListSMSMessages(contract.SMSQuery{Limit: 50}); got.Status != contract.SMSAvailabilityUnconfigured || len(got.Messages) != 9 {
		t.Fatalf("without SMS provider: status=%s count=%d", got.Status, len(got.Messages))
	}
	if got := engNoSMS.ListHistory(iosID, contract.HistoryQuery{Limit: 20}); len(got.Entries) != 2 {
		t.Fatalf("without SMS provider: history count=%d", len(got.Entries))
	}
	if len(engNoSMS.state.DeletedHistory) != 1 || len(engNoSMS.state.SMSTombstones) != 2 {
		t.Fatalf("without SMS provider: markers lost: hist=%d sms=%d", len(engNoSMS.state.DeletedHistory), len(engNoSMS.state.SMSTombstones))
	}
}

type controllableRegSource struct {
	mu       sync.Mutex
	peer, id string
}

func (s *controllableRegSource) Check(string, func() time.Duration) (string, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.peer, s.id
}

func (s *controllableRegSource) set(peer, id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.peer, s.id = peer, id
}

func writeTestGatewayCert(t *testing.T, gwDir string) []byte {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "Link Gateway"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		IPAddresses:  []net.IP{net.ParseIP("10.42.0.66")},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if err := os.WriteFile(filepath.Join(gwDir, "link.crt"), certPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(gwDir, "link.key"), keyPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	return certPEM
}

func TestRetirementIndependentSwitchesAndNoFalseAlarms(t *testing.T) {
	root := t.TempDir()
	gwDir := filepath.Join(root, "gateway")
	stateDir := filepath.Join(root, "state")
	if err := os.Mkdir(gwDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	certPEM := writeTestGatewayCert(t, gwDir)

	regSrc := &controllableRegSource{}
	lis := newPipeListener("10.42.0.66:9443", "10.42.0.26")
	slot, stopG, err := gateway.StartWithListener(
		gwDir, "10.42.0.66:9443", contract.HomeLAN, netip.MustParseAddr("10.42.0.26"),
		&gateway.VoiceSetup{
			Source:  regSrc,
			Publish: func(string, string) error { return nil },
		},
		func(_, _ string) (net.Listener, error) { return lis, nil },
	)
	if err != nil {
		t.Fatal(err)
	}
	defer stopG()

	voice := slot.Voice()
	texts := slot.SelectSMS()
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	logs := &syncBuffer{}
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	fakeARI := newFakeARI()

	eng := New(Config{
		Version:         "test",
		APIBaseURL:      "https://10.42.0.66:8443",
		SPKIPin:         strings.Repeat("E", 43),
		Mobile:          voice,
		TrunkProbe:      voice,
		SMSProvider:     texts,
		Gateway:         slot,
		SMSPollInterval: time.Hour,
		Now:             clock.Now,
		Logger:          slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelDebug})),
	}, fs, st, fakeARI, []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(root, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	defer eng.Close()
	eng.OnARIConnect(context.Background())

	iosAlert, _, _ := enrollLinePhones(t, eng)
	eng.PushWait()
	apns.reset()
	fcm.reset()

	rig := &gatewayEngineRig{
		t:       t,
		claim:   gwcontract.Claim{Credential: randomGWToken(), Binding: randomGWToken()},
		certPEM: certPEM,
		lis:     lis,
		slot:    slot,
	}

	check := func(d time.Duration) {
		clock.Add(d)
		eng.checkLine(context.Background())
		eng.PushWait()
	}
	linePushes := func() []sentPush {
		var out []sentPush
		for _, p := range fcm.Sent() {
			if p.msg.Kind == contract.PushLineStatus {
				out = append(out, p)
			}
		}
		return out
	}
	report := func(callsReady, smsReady bool) {
		stCode, raw := rig.post(gwcontract.PollPath, rig.claim.Credential, encodeGW(t, gwcontract.Poll{Binding: rig.claim.Binding}))
		if stCode != 200 {
			t.Fatalf("poll status %d", stCode)
		}
		ch, err := gwcontract.Decode[gwcontract.Challenge](raw)
		if err != nil {
			t.Fatal(err)
		}
		rep := gwcontract.Report{
			Nonce:       ch.Nonce,
			Selection:   gwcontract.Matched,
			Network:     gwcontract.Ready,
			IncomingSIP: gwcontract.Unknown,
			Audio:       gwcontract.Unknown,
			SMS:         gwcontract.Unknown,
		}
		if callsReady {
			rep.IncomingSIP = gwcontract.Ready
			rep.Audio = gwcontract.Ready
		}
		if smsReady {
			rep.SMS = gwcontract.Ready
		}
		stCode, _ = rig.post(gwcontract.ReportPath, rig.claim.Credential, encodeGW(t, rep))
		if stCode != 200 {
			t.Fatalf("report status %d", stCode)
		}
	}

	// Phase A: Unpaired -> neither calls nor SMS enabled; zero false alarms.
	check(0)
	check(2 * contract.LineDownAfter)
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr == nil || apiErr.Code != contract.ErrSMSUnavailable {
		t.Fatalf("SyncSMS unpaired = %v, want sms_unavailable", apiErr)
	}
	check(2 * contract.LineDownAfter)
	if got := linePushes(); len(got) != 0 {
		t.Fatalf("unpaired raised false alarms: %+v", got)
	}
	if h := eng.AdminHealth(); h.TrunkRegistered || len(h.LineIssues) != 0 || h.SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("unpaired health = %+v", h)
	}
	if stView := eng.Status(iosAlert); stView.Line.Route != contract.LineRouteGateway ||
		stView.Line.Registration != contract.LineRegistrationUnknown ||
		stView.Line.SMS != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("unpaired status = %+v", stView.Line)
	}
	if vh := eng.VoiceHealth(); vh != "degraded" {
		t.Fatalf("unpaired VoiceHealth = %q, want degraded", vh)
	}
	if _, callErr := eng.PlaceCall(context.Background(), iosAlert, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); callErr == nil || callErr.Code != contract.ErrServiceUnavailable {
		t.Fatalf("PlaceCall unpaired = %v, want service_unavailable", callErr)
	}
	if _, _, smsErr := eng.SendSMS(context.Background(), iosAlert, string(contract.NewCallID()), contract.SendSMSRequest{To: "0612345678", Body: "hi"}); smsErr == nil || smsErr.Code != contract.ErrSMSUnavailable {
		t.Fatalf("SendSMS unpaired = %v, want sms_unavailable", smsErr)
	}
	fakeARI.mu.Lock()
	origCount := len(fakeARI.originated)
	fakeARI.mu.Unlock()
	if origCount != 0 || len(eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) != 0 {
		t.Fatal("unpaired send/call created side effects")
	}

	// Phase B: Paired with both switches OFF -> still zero false alarms.
	invOut, code := slot.Invite()
	if code != "" {
		t.Fatalf("Invite: %s", code)
	}
	inv, err := gwcontract.Decode[gwcontract.Invitation]([]byte(invOut.Invitation))
	if err != nil {
		t.Fatal(err)
	}
	if stCode, _ := rig.post(gwcontract.ClaimPath, inv.Invite, encodeGW(t, rig.claim)); stCode != 202 {
		t.Fatalf("claim status %d", stCode)
	}
	if _, code := slot.Confirm(contract.GatewayConfirmation{Code: string(rig.claim.Confirmation(inv.Pin))}); code != "" {
		t.Fatalf("Confirm: %s", code)
	}
	report(true, true)
	check(2 * contract.LineDownAfter)
	_, _ = eng.SyncSMS(context.Background())
	check(2 * contract.LineDownAfter)
	if got := linePushes(); len(got) != 0 {
		t.Fatalf("paired both-off raised false alarms: %+v", got)
	}
	if eng.VoiceHealth() != "ok" || eng.AdminHealth().SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("paired both-off: voice=%s sms=%s", eng.VoiceHealth(), eng.AdminHealth().SMSStatus)
	}

	// Phase C: Calls ON, SMS OFF -> alerts ONLY trunk_unregistered when offline,
	// recovers when registered, never alerts sms_unavailable.
	if _, err := slot.Admin("calls on"); err != nil {
		t.Fatal(err)
	}
	if eng.VoiceHealth() != "degraded" {
		t.Fatalf("calls on without contact: VoiceHealth = %q, want degraded", eng.VoiceHealth())
	}
	check(time.Second)
	check(contract.LineDownAfter)
	pushes := linePushes()
	if len(pushes) != 1 || pushes[0].msg.Issue != contract.LineTrunkUnregistered || pushes[0].msg.Status != contract.LineDown {
		t.Fatalf("calls on offline pushes = %+v, want single trunk_unregistered down", pushes)
	}
	if h := eng.AdminHealth(); h.TrunkRegistered || len(h.LineIssues) != 1 || h.LineIssues[0] != contract.LineTrunkUnregistered || h.SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("calls on offline health = %+v", h)
	}

	// Register Pixel SIP contact and send ready report -> restores trunk_unregistered.
	regSrc.set("10.42.0.26:41000", "contact-1")
	report(true, false)
	check(30 * time.Second)
	check(contract.LineRestoredAfter)
	pushes = linePushes()
	if len(pushes) != 2 || pushes[1].msg.Issue != contract.LineTrunkUnregistered || pushes[1].msg.Status != contract.LineRestored {
		t.Fatalf("calls restored pushes = %+v", pushes)
	}
	if h := eng.AdminHealth(); !h.TrunkRegistered || len(h.LineIssues) != 0 || h.SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("calls ready health = %+v", h)
	}
	if eng.VoiceHealth() != "ok" {
		t.Fatalf("calls ready VoiceHealth = %q, want ok", eng.VoiceHealth())
	}
	if stView := eng.Status(iosAlert); stView.Line.Registration != contract.LineRegistered || stView.Line.SMS != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("calls ready status = %+v", stView.Line)
	}

	// Phase D: Drop trunk until down, then turn Calls OFF and SMS ON ->
	// trunk_unregistered clears quietly (no restored push); SMS alerts when
	// ineligible, then clears quietly on SMS OFF, then works independently when SMS ON.
	regSrc.set("", "")
	check(30 * time.Second)
	check(contract.LineDownAfter)
	if len(linePushes()) != 3 {
		t.Fatalf("expected 3rd push (trunk down), got %d", len(linePushes()))
	}
	if _, err := slot.Admin("calls off"); err != nil {
		t.Fatal(err)
	}
	check(30 * time.Second)
	if len(linePushes()) != 3 {
		t.Fatalf("turning calls off sent spurious restored push: %+v", linePushes())
	}
	if h := eng.AdminHealth(); h.TrunkRegistered || len(h.LineIssues) != 0 {
		t.Fatalf("after calls off health = %+v", h)
	}
	if eng.VoiceHealth() != "ok" || eng.Status(iosAlert).Line.Registration != contract.LineRegistrationUnknown {
		t.Fatalf("after calls off: voice=%s reg=%s", eng.VoiceHealth(), eng.Status(iosAlert).Line.Registration)
	}

	// Turn SMS ON while Pixel has not reported SMS ready -> alerts ONLY sms_unavailable.
	if _, err := slot.Admin("sms on"); err != nil {
		t.Fatal(err)
	}
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr == nil {
		t.Fatal("SyncSMS before SMS ready unexpectedly succeeded")
	}
	check(30 * time.Second)
	check(contract.LineDownAfter)
	pushes = linePushes()
	if len(pushes) != 4 || pushes[3].msg.Issue != contract.LineSMSUnavailable || pushes[3].msg.Status != contract.LineDown {
		t.Fatalf("sms on offline pushes = %+v, want sms_unavailable down", pushes)
	}
	if h := eng.AdminHealth(); len(h.LineIssues) != 1 || h.LineIssues[0] != contract.LineSMSUnavailable {
		t.Fatalf("sms on offline health = %+v", h)
	}

	// Turn SMS OFF while sms_unavailable is down -> clears quietly with no restored push.
	if _, err := slot.Admin("sms off"); err != nil {
		t.Fatal(err)
	}
	check(30 * time.Second)
	if len(linePushes()) != 4 {
		t.Fatalf("turning sms off sent spurious push: %+v", linePushes())
	}
	if h := eng.AdminHealth(); len(h.LineIssues) != 0 || h.SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("after sms off health = %+v", h)
	}

	// Turn SMS ON again and report SMS ready (Calls remains OFF) -> SMS works
	// independently while calls stay refused with no fallback.
	if _, err := slot.Admin("sms on"); err != nil {
		t.Fatal(err)
	}
	report(false, true)
	msg := rig.incomingMessage("Odido", "sms works while calls off", time.Now().UTC().Truncate(time.Second))
	if stCode, _ := rig.post(gwcontract.SMSIncomingPath, rig.claim.Credential, encodeGW(t, msg)); stCode != 202 {
		t.Fatalf("incoming SMS status %d", stCode)
	}
	res, apiErr := eng.SyncSMS(context.Background())
	if apiErr != nil || res.NewInbound != 1 {
		t.Fatalf("SyncSMS with calls off = %+v err=%v", res, apiErr)
	}
	if eng.AdminHealth().SMSStatus != contract.SMSAvailabilityReady {
		t.Fatalf("SMSStatus = %s, want ready", eng.AdminHealth().SMSStatus)
	}
	if _, callErr := eng.PlaceCall(context.Background(), iosAlert, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); callErr == nil || callErr.Code != contract.ErrServiceUnavailable {
		t.Fatalf("PlaceCall with calls off = %v, want service_unavailable", callErr)
	}
	fakeARI.mu.Lock()
	origCount = len(fakeARI.originated)
	fakeARI.mu.Unlock()
	if origCount != 0 {
		t.Fatalf("PlaceCall with calls off originated %d channels", origCount)
	}

	// Losing the pairing changes the independent watch even with Calls off.
	if _, code := slot.Remove(); code != "" {
		t.Fatalf("Remove: %s", code)
	}
	check(2 * contract.LineDownAfter)
	if eng.VoiceHealth() != "degraded" || len(linePushes()) != 4 {
		t.Fatalf("after removal: voice=%s line pushes=%d", eng.VoiceHealth(), len(linePushes()))
	}
}

func TestRetirementNoFallbackWhenUnavailable(t *testing.T) {
	t.Run("no_mobile_route", func(t *testing.T) {
		h := newTestHarness(t, func(cfg *Config) {
			cfg.Mobile = nil
			cfg.TrunkProbe = nil
		})
		dev := h.enrollDevice("iPhone", contract.PlatformIOS)

		if _, apiErr := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); apiErr == nil || apiErr.Code != contract.ErrServiceUnavailable {
			t.Fatalf("PlaceCall without voice route = %v, want service_unavailable", apiErr)
		}
		h.ari.mu.Lock()
		origCount := len(h.ari.originated)
		h.ari.mu.Unlock()
		if origCount != 0 {
			t.Fatalf("originated %d channels without voice route", origCount)
		}

		// Legacy router-shaped StasisStart and Pixel-shaped StasisStart are both rejected.
		for _, ev := range []ari.Event{
			{
				Type: "StasisStart",
				Args: []string{"inbound"},
				Channel: &ari.Channel{
					ID:    "legacy-trunk-1",
					Name:  "PJSIP/fritzbox-00000001",
					State: "Ring",
					Caller: ari.CallerID{
						Number: "+31612345678",
					},
				},
			},
			{
				Type: "StasisStart",
				Args: []string{"pixel"},
				Channel: &ari.Channel{
					ID:   "pixel-unwired-1",
					Name: "PJSIP/pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-00000001",
					ChannelVars: map[string]string{
						"LINK_CALLER":  "+31612345678",
						"LINK_LOCAL":   "10.42.0.66:5061",
						"LINK_PEER":    "10.42.0.26:41000",
						"LINK_CONTACT": "one",
					},
				},
			},
		} {
			h.eng.HandleARIEvent(context.Background(), ev)
			cause, hungUp := h.ari.hangupCause(ev.Channel.ID)
			if !hungUp || cause != contract.CauseCallRejected {
				t.Fatalf("channel %s hangup = (%d, %v), want (%d, true)", ev.Channel.ID, cause, hungUp, contract.CauseCallRejected)
			}
		}
		h.eng.PushWait()
		if len(h.eng.ActiveCallsFor(dev.Device.DeviceID)) != 0 || len(h.eng.ListHistory(dev.Device.DeviceID, contract.HistoryQuery{Limit: 10}).Entries) != 0 {
			t.Fatal("rejected channels created call or history state")
		}
		if len(h.apns.Sent()) != 0 || len(h.fcm.Sent()) != 0 {
			t.Fatal("rejected channels sent pushes")
		}
	})

	t.Run("pixel_unavailable", func(t *testing.T) {
		mob := &mobileFixture{}
		mob.stale.Store(true)
		h := newTestHarness(t, func(cfg *Config) {
			cfg.Mobile = mob
		})
		dev := h.enrollDevice("iPhone", contract.PlatformIOS)

		if _, apiErr := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); apiErr == nil || apiErr.Code != contract.ErrServiceUnavailable {
			t.Fatalf("PlaceCall while Pixel offline = %v, want service_unavailable", apiErr)
		}
		h.ari.mu.Lock()
		origCount := len(h.ari.originated)
		h.ari.mu.Unlock()
		if origCount != 0 {
			t.Fatalf("originated %d channels while Pixel offline", origCount)
		}

		// Legacy router-shaped StasisStart is rejected with no fallback.
		h.eng.HandleARIEvent(context.Background(), ari.Event{
			Type: "StasisStart",
			Args: []string{"inbound"},
			Channel: &ari.Channel{
				ID:     "legacy-trunk-2",
				Name:   "PJSIP/fritzbox-00000002",
				State:  "Ring",
				Caller: ari.CallerID{Number: "+31612345678"},
			},
		})
		if cause, hungUp := h.ari.hangupCause("legacy-trunk-2"); !hungUp || cause != contract.CauseCallRejected {
			t.Fatalf("legacy channel not rejected: cause=%d hungup=%v", cause, hungUp)
		}

		// Pixel-shaped StasisStart while Pixel is unavailable is rejected.
		h.eng.HandleARIEvent(context.Background(), ari.Event{
			Type: "StasisStart",
			Args: []string{"pixel"},
			Channel: &ari.Channel{
				ID:   "pixel-offline-1",
				Name: "PJSIP/" + mob.Account() + "-00000001",
				ChannelVars: map[string]string{
					"LINK_CALLER":  "+31612345678",
					"LINK_LOCAL":   "192.168.10.2:5061",
					"LINK_PEER":    "192.168.10.5:32000",
					"LINK_CONTACT": "one",
				},
			},
		})
		if cause, hungUp := h.ari.hangupCause("pixel-offline-1"); !hungUp || cause != contract.CauseCallRejected {
			t.Fatalf("offline pixel channel not rejected: cause=%d hungup=%v", cause, hungUp)
		}
		h.eng.PushWait()
		if len(h.eng.ActiveCallsFor(dev.Device.DeviceID)) != 0 || len(h.apns.Sent()) != 0 || len(h.fcm.Sent()) != 0 {
			t.Fatal("rejected channels created call or sent pushes")
		}
	})
}
