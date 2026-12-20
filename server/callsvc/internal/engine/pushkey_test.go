package engine

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

// incomingPushes returns the pushes of one kind.
func incomingPushes(sent []sentPush, kind contract.PushKind) []sentPush {
	var out []sentPush
	for _, p := range sent {
		if p.msg.Kind == kind {
			out = append(out, p)
		}
	}
	return out
}

func lastCallID(t *testing.T, h *testHarness) contract.CallID {
	t.Helper()
	sent := incomingPushes(append(h.apns.Sent(), h.fcm.Sent()...), contract.PushCallIncoming)
	if len(sent) == 0 {
		t.Fatal("no call.incoming push")
	}
	return sent[len(sent)-1].msg.CallID
}

func TestPushKeyEncryptsTheCallerPerDevice(t *testing.T) {
	h := newTestHarness(t, func(c *Config) { c.RingTimeout = 5 * time.Second })
	ios := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	android := h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)
	for _, r := range []contract.EnrollResponse{ios, android} {
		if !contract.ValidPushKeyFormat(r.Credentials.PushKey) || !r.Device.PushKeySet {
			t.Fatalf("enrollment push key %q, push_key_set %v", r.Credentials.PushKey, r.Device.PushKeySet)
		}
	}
	if ios.Credentials.PushKey == android.Credentials.PushKey {
		t.Fatal("devices share a push key")
	}

	h.simulateInbound("trunk-1", "+31612345678")
	h.eng.PushWait()
	callID := lastCallID(t, h)
	check := func(sent []sentPush, key, other, want string) {
		t.Helper()
		in := incomingPushes(sent, contract.PushCallIncoming)
		if len(in) != 1 || in[0].msg.CallID != callID {
			t.Fatalf("incoming pushes %+v", in)
		}
		got, err := contract.DecryptCaller(key, callID, in[0].msg.Caller)
		if err != nil || got != want {
			t.Fatalf("caller decrypts to %q, %v; want %q", got, err, want)
		}
		if _, err := contract.DecryptCaller(other, callID, in[0].msg.Caller); err == nil {
			t.Fatal("caller decrypts with another device's key")
		}
	}
	check(h.apns.Sent(), ios.Credentials.PushKey, android.Credentials.PushKey, "+31612345678")
	check(h.fcm.Sent(), android.Credentials.PushKey, ios.Credentials.PushKey, "+31612345678")

	// The push key never appears in a view, the admin API or the logs, and
	// neither does the number.
	view, _ := h.eng.GetDevice(ios.Device.DeviceID)
	viewJSON, _ := json.Marshal(view)
	adminJSON, _ := json.Marshal(h.eng.ListDevices())
	for _, s := range []string{string(viewJSON), string(adminJSON), h.logs.String()} {
		for _, secret := range []string{ios.Credentials.PushKey, android.Credentials.PushKey, "+31612345678", "0612345678"} {
			if strings.Contains(s, secret) {
				t.Fatalf("%q leaked into %s", secret, s)
			}
		}
	}
}

func TestPushKeyRotationWithheldCallersAndOldDevices(t *testing.T) {
	h := newTestHarness(t, func(c *Config) { c.RingTimeout = 5 * time.Second })
	ios := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	id := ios.Device.DeviceID

	resp, apiErr := h.eng.RotateCredentials(context.Background(), id, contract.RotateRequest{PushKey: true})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	newKey := resp.Credentials.PushKey
	if !contract.ValidPushKeyFormat(newKey) || newKey == ios.Credentials.PushKey || resp.Credentials.APIToken != "" || resp.Credentials.SIPPassword != "" {
		t.Fatalf("rotate push key: %+v", resp.Credentials)
	}
	if strings.Contains(h.logs.String(), newKey) {
		t.Fatal("rotated push key logged")
	}

	// Withheld caller: an all-zero plaintext under the new key.
	h.simulateInbound("trunk-1", "restricted")
	h.eng.PushWait()
	in := incomingPushes(h.apns.Sent(), contract.PushCallIncoming)
	if len(in) != 1 {
		t.Fatalf("pushes %+v", in)
	}
	if got, err := contract.DecryptCaller(newKey, in[0].msg.CallID, in[0].msg.Caller); err != nil || got != "" {
		t.Fatalf("withheld caller decrypts to %q, %v", got, err)
	}
	if _, err := contract.DecryptCaller(ios.Credentials.PushKey, in[0].msg.CallID, in[0].msg.Caller); err == nil {
		t.Fatal("old push key still decrypts")
	}

	// Revoking drops the key.
	if apiErr := h.eng.RevokeDevice(context.Background(), id, true); apiErr != nil {
		t.Fatal(apiErr)
	}
	h.eng.mu.Lock()
	left := h.eng.state.Devices[id]
	h.eng.mu.Unlock()
	if left != nil && left.PushKey != "" {
		t.Fatal("revoked device keeps its push key")
	}

	// A device enrolled before push keys gets the push without caller.
	h2 := newTestHarness(t, func(c *Config) { c.RingTimeout = 5 * time.Second })
	old := h2.enrollDevice("Old iPhone", contract.PlatformIOS)
	h2.eng.mu.Lock()
	h2.eng.state.Devices[old.Device.DeviceID].PushKey = ""
	h2.eng.mu.Unlock()
	// Its view says the server has no push key, so an app that still holds
	// one (state restored from an older backup) knows to rotate.
	if v, _ := h2.eng.GetDevice(old.Device.DeviceID); v.PushKeySet {
		t.Fatal("push_key_set true for a device without a push key")
	}
	if list := h2.eng.ListDevices(); len(list.Devices) != 1 || list.Devices[0].PushKeySet {
		t.Fatalf("admin device list: %+v", list.Devices)
	}
	h2.simulateInbound("trunk-2", "+31201234567")
	h2.eng.PushWait()
	in = incomingPushes(h2.apns.Sent(), contract.PushCallIncoming)
	if len(in) != 1 || in[0].msg.Caller != "" {
		t.Fatalf("push to a device without push key: %+v", in)
	}
	if b, err := in[0].msg.APNsPayload(); err != nil || strings.Contains(string(b), "caller") {
		t.Fatalf("payload %s %v", b, err)
	}
	// Rotating a push key sets it again.
	if _, apiErr := h2.eng.RotateCredentials(context.Background(), old.Device.DeviceID, contract.RotateRequest{PushKey: true}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if v, _ := h2.eng.GetDevice(old.Device.DeviceID); !v.PushKeySet {
		t.Fatal("push_key_set false after rotating a push key")
	}
}

func TestAlertTokenAppVersionAndSMSAlertPush(t *testing.T) {
	prov := &fakeSMSProvider{inbox: []sms.RawMessage{{
		ProviderID: "201",
		Direction:  sms.DirectionInbound,
		Peer:       "0612345678",
		Body:       "CANARY-ALERT-BODY-9911",
		Timestamp:  time.Date(2026, 12, 10, 21, 0, 5, 0, time.UTC),
	}}}
	eng, _, apns, fcm, logBuf, _ := newSMSTestEnv(t, prov)
	iosID, androidID := enrollTwoPhones(t, eng)

	voip := strings.Repeat("a", 64)
	alertToken := strings.Repeat("d4", 32)
	reg := contract.PushRegistration{Provider: contract.PushAPNsVoIP, Token: voip, Environment: contract.APNsProduction, AlertToken: alertToken, AppVersion: "1.1 (7)"}
	view, apiErr := eng.RegisterPush(iosID, reg)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if !view.Push.Registered || !view.Push.AlertRegistered || view.AppVersion != "1.1 (7)" {
		t.Fatalf("view after registering an alert token: %+v", view)
	}
	updatedAt := view.Push.UpdatedAt

	// Only the app version changes: the registration (and its time) stays.
	reg.AppVersion = "1.2 (8)"
	view, apiErr = eng.RegisterPush(iosID, reg)
	if apiErr != nil || view.AppVersion != "1.2 (8)" || !view.Push.AlertRegistered || !view.Push.UpdatedAt.Equal(*updatedAt) {
		t.Fatalf("app version update: %+v %v", view, apiErr)
	}
	// An Android registration may carry app_version but never alert_token.
	if _, apiErr := eng.RegisterPush(androidID, contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-token-fold8-xyz", AlertToken: alertToken}); apiErr == nil || apiErr.Field != "alert_token" {
		t.Fatalf("fcm with alert_token: %v", apiErr)
	}
	if v, apiErr := eng.RegisterPush(androidID, contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-token-fold8-xyz", AppVersion: "2.0"}); apiErr != nil || v.AppVersion != "2.0" {
		t.Fatalf("fcm app version: %+v %v", v, apiErr)
	}

	if _, apiErr := eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	eng.PushWait()
	smsAPNs := incomingPushes(apns.Sent(), contract.PushSMSReceived)
	if len(smsAPNs) != 1 || !smsAPNs[0].target.Alert || smsAPNs[0].target.Token != alertToken || smsAPNs[0].target.DeviceID != iosID {
		t.Fatalf("iPhone SMS alert pushes: %+v", smsAPNs)
	}
	payload, err := smsAPNs[0].msg.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	for _, leak := range []string{"CANARY-ALERT-BODY-9911", "612345678"} {
		if strings.Contains(string(payload), leak) || strings.Contains(logBuf.String(), leak) {
			t.Fatalf("%q leaked: %s", leak, payload)
		}
	}
	if len(incomingPushes(fcm.Sent(), contract.PushSMSReceived)) != 1 {
		t.Fatal("Android did not get the SMS push")
	}
	for _, p := range apns.Sent() {
		if !p.target.Alert && p.msg.Kind != contract.PushCallIncoming {
			t.Fatalf("%s sent as a VoIP push", p.msg.Kind)
		}
	}

	// APNs says the alert token is gone: only the alert token is cleared.
	eng.handlePushTokenInvalid(iosID, alertToken)
	view, _ = eng.GetDevice(iosID)
	if !view.Push.Registered || view.Push.AlertRegistered {
		t.Fatalf("after alert token invalid: %+v", view.Push)
	}
	// The VoIP token gone clears the whole registration.
	if _, apiErr := eng.RegisterPush(iosID, reg); apiErr != nil {
		t.Fatal(apiErr)
	}
	eng.handlePushTokenInvalid(iosID, voip)
	view, _ = eng.GetDevice(iosID)
	if view.Push.Registered || view.Push.AlertRegistered {
		t.Fatalf("after VoIP token invalid: %+v", view.Push)
	}
	if !strings.Contains(logBuf.String(), "cleared unregistered alert token") || strings.Contains(logBuf.String(), alertToken) {
		t.Fatal("alert token clearing not logged, or the token logged")
	}

	// An older app re-registering without alert_token unregisters it.
	reg.AppVersion = ""
	if _, apiErr := eng.RegisterPush(iosID, reg); apiErr != nil {
		t.Fatal(apiErr)
	}
	reg.AlertToken = ""
	view, _ = eng.RegisterPush(iosID, reg)
	if !view.Push.Registered || view.Push.AlertRegistered || view.AppVersion != "1.2 (8)" {
		t.Fatalf("registration without alert_token: %+v", view)
	}
}

func TestSyncSMSWritesStateOnlyWhenSomethingChanged(t *testing.T) {
	prov := &fakeSMSProvider{
		ackImported: true,
		inbox: []sms.RawMessage{{
			ProviderID: "301",
			Direction:  sms.DirectionInbound,
			Peer:       "0612345678",
			Body:       "Hoi",
			Timestamp:  time.Date(2026, 12, 10, 21, 0, 5, 0, time.UTC),
		}},
	}
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 1, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, prov, clock)
	// Texts live in sms.json, written by the background writer (Flush
	// drains it); a poll never rewrites the devices and calls in state.json.
	smsPath := filepath.Join(dir, "state", "sms.json")
	statePath := filepath.Join(dir, "state", "state.json")

	if r, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil || r.NewInbound != 1 {
		t.Fatalf("first sync: %+v %v", r, apiErr)
	}
	env.eng.Flush()
	before, err := os.Stat(smsPath)
	if err != nil {
		t.Fatal(err)
	}
	stateBefore, err := os.Stat(statePath)
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 3; i++ {
		clock.Add(contract.SMSPollInterval)
		if r, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil || r.NewInbound != 0 {
			t.Fatalf("repeat sync: %+v %v", r, apiErr)
		}
	}
	env.eng.Flush()
	after, err := os.Stat(smsPath)
	if err != nil {
		t.Fatal(err)
	}
	if !os.SameFile(before, after) {
		t.Fatal("an unchanged inbox rewrote the sms file")
	}

	// A new message is written.
	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{ProviderID: "302", Direction: sms.DirectionInbound, Peer: "0612345678", Body: "Nog een",
		Timestamp: time.Date(2026, 12, 10, 21, 2, 0, 0, time.UTC)})
	prov.mu.Unlock()
	if r, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil || r.NewInbound != 1 {
		t.Fatalf("sync with a new message: %+v %v", r, apiErr)
	}
	env.eng.Flush()
	again, err := os.Stat(smsPath)
	if err != nil {
		t.Fatal(err)
	}
	if os.SameFile(after, again) {
		t.Fatal("a new message was not written")
	}
	stateAfter, err := os.Stat(statePath)
	if err != nil {
		t.Fatal(err)
	}
	if !os.SameFile(stateBefore, stateAfter) {
		t.Fatal("polling texts rewrote state.json")
	}
	_, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if len(st.SMS) != 2 || st.SMSLastSyncedAt == nil {
		t.Fatalf("persisted state: %d messages, last sync %v", len(st.SMS), st.SMSLastSyncedAt)
	}
}

func TestStoredSMSPeersFollowTheNumberRules(t *testing.T) {
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	// Both historical (!AttemptProvider) and Pixel (AttemptProvider) stored
	// peers are renormalized on load; a redelivered Pixel receipt is deduped.
	ts := time.Date(2026, 12, 9, 10, 0, 0, 0, time.UTC)
	st.SMS = append(st.SMS,
		&store.SMSRecord{
			ID:          contract.NewMessageID(),
			Direction:   contract.DirectionInbound,
			Status:      contract.SMSStatusReceived,
			Peer:        "08001234",
			Body:        "Uw pakket komt vandaag",
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, "08001234", ts, "Uw pakket komt vandaag"),
			CreatedAt:   ts,
			UpdatedAt:   ts,
		},
		&store.SMSRecord{
			AttemptProvider: true,
			ID:              contract.NewMessageID(),
			Direction:       contract.DirectionInbound,
			Status:          contract.SMSStatusReceived,
			Peer:            "08001234",
			Body:            "Uw tweede pakket",
			ProviderID:      "p-0800",
			Fingerprint:     store.SMSFingerprint(contract.DirectionInbound, "08001234", ts.Add(time.Minute), "Uw tweede pakket"),
			CreatedAt:       ts.Add(time.Minute),
			UpdatedAt:       ts.Add(time.Minute),
		},
	)
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}

	prov := &fakeSMSProvider{inbox: []sms.RawMessage{{
		ProviderID: "p-0800", Direction: sms.DirectionInbound, Peer: "08001234", Body: "Uw tweede pakket", Timestamp: ts.Add(time.Minute),
	}}}
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, prov, clock)
	env.enrollPhones(t)

	list := env.eng.ListSMSMessages(contract.SMSQuery{Limit: 10})
	if len(list.Messages) != 2 || list.Messages[0].Peer != "+318001234" || list.Messages[1].Peer != "+318001234" {
		t.Fatalf("stored peers not renormalized: %+v", list.Messages)
	}
	// The Gateway still lists the message: it is the same message, not a new
	// one in a second thread.
	r, apiErr := env.eng.SyncSMS(context.Background())
	if apiErr != nil || r.NewInbound != 0 {
		t.Fatalf("sync after renormalization: %+v %v", r, apiErr)
	}
	env.eng.PushWait()
	if n := len(incomingPushes(env.fcm.Sent(), contract.PushSMSReceived)); n != 0 {
		t.Fatalf("old message pushed again: %d", n)
	}
	if strings.Contains(env.logs.String(), "08001234") {
		t.Fatal("peer logged")
	}
}

func TestPlaceCallToVoicemailDialsTheShortCode(t *testing.T) {
	h := newTestHarness(t, func(c *Config) {
		c.OutboundJoinTimeout = 5 * time.Second
		c.OutboundDialTimeout = 5 * time.Second
	})
	dev := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	resp, apiErr := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "1233"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if resp.Call.Remote.Number != "1233" || resp.Call.Remote.Presentation != contract.PresentationAllowed {
		t.Fatalf("remote %+v", resp.Call.Remote)
	}
	if fe := resp.Call.Validate(); fe != nil {
		t.Fatalf("call view invalid: %v", fe)
	}
	h.simulateJoin("dev-vm-1", dev.Device.DeviceID, resp.Join.Extension)
	wantEndpoint := "PJSIP/1233@" + h.mobile.Account()
	if len(h.ari.originated) != 1 || h.ari.originated[0].Endpoint != wantEndpoint {
		t.Fatalf("originate %+v", h.ari.originated)
	}
	if strings.Contains(h.logs.String(), `"1233"`) {
		t.Fatalf("voicemail number logged in clear: %s", h.logs.String())
	}
}
