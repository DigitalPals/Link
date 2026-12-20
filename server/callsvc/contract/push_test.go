package contract

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"regexp"
	"strings"
	"testing"
	"time"
)

var (
	testCall = CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70")
	testDev1 = DeviceID("9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d")
	testDev2 = DeviceID("c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f")
	testNow  = time.Date(2026, 12, 10, 21, 4, 5, 123e6, time.UTC)
)

// testCallerA is the caller of push_caller.json vector 0 (+31612345678 for
// testCall with testPushKeyA), as in the incoming push fixtures.
func testCallerA(t *testing.T) string {
	t.Helper()
	return buildPushCallerFile(t).Vectors[0].Caller
}

func TestIncomingPushEncodings(t *testing.T) {
	m := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	m.Caller = testCallerA(t)
	b, err := m.APNsPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompact(t, readFixture(t, "push_apns_incoming_ring.json"))) {
		t.Fatalf("APNs payload %s differs from fixture", b)
	}
	back, err := ParseAPNsPayload(b)
	if err != nil || back != m {
		t.Fatalf("APNs round trip: %+v %v", back, err)
	}
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	back, err = ParseFCMData(d)
	if err != nil || back != m {
		t.Fatalf("FCM round trip: %+v %v", back, err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_incoming_ring.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(d, fixture) {
		t.Fatalf("FCM data %v differs from fixture %v", d, fixture)
	}
	if _, ok := d["reason"]; ok {
		t.Fatal("incoming FCM data must not carry reason")
	}
	if n, err := DecryptCaller(testPushKeyA, back.CallID, back.Caller); err != nil || n != "+31612345678" {
		t.Fatalf("fixture caller decrypts to %q, %v", n, err)
	}
	// Without a push key the push is as before: no caller.
	m.Caller = ""
	b, _ = m.APNsPayload()
	if strings.Contains(string(b), "caller") {
		t.Fatalf("push without push key carries caller: %s", b)
	}
}

func TestLineStatusPushEncodings(t *testing.T) {
	m := NewLineStatusPush(LineTrunkUnregistered, LineDown, testNow)
	if m.ExpiresAt != testNow.Add(LinePushTTL).Unix() {
		t.Fatal("line.status must expire LinePushTTL after sending")
	}
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_line_status.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if fmt.Sprint(d) != fmt.Sprint(fixture) {
		t.Fatalf("FCM data %v differs from fixture %v", d, fixture)
	}
	back, err := ParseFCMData(d)
	if err != nil || back != m {
		t.Fatalf("FCM round trip: %+v %v", back, err)
	}
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_line_status.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Fatal("line.status encoded as a VoIP push")
	}
}

func TestGatewayChangedPushEncodings(t *testing.T) {
	m := NewGatewayChangedPush(GatewayChangePaired, time.UnixMilli(1796936645123))
	if m.ExpiresAt != time.UnixMilli(1796936645123).Add(GatewayPushTTL).Unix() {
		t.Fatal("gateway.changed must expire GatewayPushTTL after sending")
	}
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_gateway_changed.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if fmt.Sprint(d) != fmt.Sprint(fixture) {
		t.Fatalf("FCM data %v differs from fixture %v", d, fixture)
	}
	if back, err := ParseFCMData(d); err != nil || back != m {
		t.Fatalf("FCM round trip: %+v %v", back, err)
	}
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_gateway_changed.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m || alert.APS.ThreadID != APNsAlertThreadGateway || alert.APS.Sound != APNsAlertSound {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Fatal("gateway.changed encoded as a VoIP push")
	}
	// Every change is its own notice: a later one never hides "paired".
	later := NewGatewayChangedPush(GatewayChangeCallsOn, time.UnixMilli(1796936645124))
	if m.EntityID() == later.EntityID() || m.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] == later.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] ||
		m.DeliveryID(testDev1) == later.DeliveryID(testDev1) {
		t.Fatal("gateway notices collapse")
	}
	for name, mutate := range map[string]func(*PushMessage){
		"no change":  func(m *PushMessage) { m.Change = "" },
		"bad change": func(m *PushMessage) { m.Change = "stolen" },
		"call id":    func(m *PushMessage) { m.CallID = testCall },
		"message id": func(m *PushMessage) { m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f" },
		"reason":     func(m *PushMessage) { m.Reason = "timeout" },
		"line issue": func(m *PushMessage) { m.Issue = LineTrunkUnregistered },
		"change on sms": func(m *PushMessage) {
			*m = NewSMSReceivedPush("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f", testNow)
			m.Change = GatewayChangePaired
		},
	} {
		bad := m
		mutate(&bad)
		if bad.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

// TestGatewayAlertTexts pins every title and body: the Android app shows
// the same words for the FCM push.
func TestGatewayAlertTexts(t *testing.T) {
	want := map[GatewayChange][2]string{
		GatewayChangePaired:    {"Gateway paired", "A Pixel is now Link's Gateway. If you didn't pair it, remove it in Settings › Gateway."},
		GatewayChangeRemoved:   {"Gateway removed", "The Pixel is no longer Link's Gateway."},
		GatewayChangeCallsOn:   {"Gateway calls on", "Calls can now go through the Gateway."},
		GatewayChangeCallsOff:  {"Gateway calls off", "Calls no longer go through the Gateway."},
		GatewayChangeSMSOn:     {"Gateway texts on", "Texts can now go through the Gateway."},
		GatewayChangeSMSOff:    {"Gateway texts off", "Texts no longer go through the Gateway."},
		GatewayChangeWarning:   {"Check the Pixel", "Open Gateway in Link to check power and device settings."},
		GatewayChangeRecovered: {"Pixel warning cleared", "The Pixel no longer reports a problem with power or device settings."},
		GatewayChangeCallMissed: {"Missed call on the Pixel",
			"A call rang only on the Pixel and didn't reach Link. Check the Pixel's recent calls."},
	}
	if len(want) != len(AllGatewayChanges) {
		t.Fatal("a change has no pinned text")
	}
	for _, change := range AllGatewayChanges {
		title, body := GatewayAlertText(change)
		if [2]string{title, body} != want[change] {
			t.Errorf("%s: %q %q", change, title, body)
		}
		p, err := NewGatewayChangedPush(change, testNow).AlertBody()
		if err != nil || p.APS.Alert.Title != title || p.APS.Alert.Body != body {
			t.Errorf("%s alert body: %+v %v", change, p, err)
		}
	}
}

func TestServerChangedPushEncodings(t *testing.T) {
	m := NewServerChangedPush(ServerChangeQuietHoursOn, time.UnixMilli(1796936645123))
	if m.ExpiresAt != time.UnixMilli(1796936645123).Add(ServerPushTTL).Unix() || ServerPushTTL != time.Hour {
		t.Fatal("server.changed must expire an hour after sending")
	}
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_server_changed.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if fmt.Sprint(d) != fmt.Sprint(fixture) {
		t.Fatalf("FCM data %v differs from fixture %v", d, fixture)
	}
	if back, err := ParseFCMData(d); err != nil || back != m {
		t.Fatalf("FCM round trip: %+v %v", back, err)
	}
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_server_changed.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m || alert.APS.ThreadID != APNsAlertThreadServer || alert.APS.Sound != APNsAlertSound {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Fatal("server.changed encoded as a VoIP push")
	}
	// Every change is its own notice.
	later := NewServerChangedPush(ServerChangeQuietHoursOff, time.UnixMilli(1796936645124))
	if m.EntityID() != "quiet_hours_on:1796936645123" || m.EntityID() == later.EntityID() ||
		m.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] == later.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] ||
		m.DeliveryID(testDev1) == later.DeliveryID(testDev1) {
		t.Fatal("server notices collapse")
	}
	for name, mutate := range map[string]func(*PushMessage){
		"no change":      func(m *PushMessage) { m.ServerChange = "" },
		"bad change":     func(m *PushMessage) { m.ServerChange = "quiet_hours_maybe" },
		"gateway change": func(m *PushMessage) { m.Change = GatewayChangePaired },
		"call id":        func(m *PushMessage) { m.CallID = testCall },
		"message id":     func(m *PushMessage) { m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f" },
		"reason":         func(m *PushMessage) { m.Reason = "timeout" },
		"line issue":     func(m *PushMessage) { m.Issue = LineTrunkUnregistered },
		"caller":         func(m *PushMessage) { m.Caller = testCallerA(t) },
		"server change on gateway": func(m *PushMessage) {
			*m = NewGatewayChangedPush(GatewayChangePaired, testNow)
			m.ServerChange = ServerChangeQuietHoursOn
		},
		"server change on sms": func(m *PushMessage) {
			*m = NewSMSReceivedPush("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f", testNow)
			m.ServerChange = ServerChangeQuietHoursOn
		},
	} {
		bad := m
		mutate(&bad)
		if bad.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

// TestServerAlertTexts pins every title and body (the spec's table): the
// Android app shows the same words for the FCM push. They are fixed: no
// phone's name, nothing a person typed.
func TestServerAlertTexts(t *testing.T) {
	want := map[ServerChange][2]string{
		ServerChangeQuietHoursOn: {"Quiet hours on",
			"Changed on another phone. Calls are silenced unless you allow Favourites."},
		ServerChangeQuietHoursScheduled: {"Quiet hours scheduled",
			"Changed on another phone. During quiet hours, only allowed Favourites can ring."},
		ServerChangeQuietHoursOff: {"Quiet hours off", "Changed on another phone. Your phones ring again."},
		ServerChangeBatteryCareOn: {"Battery care on",
			"Changed on another phone. The Pixel gateway stops charging at the set level to keep its battery healthy."},
		ServerChangeBatteryCareOff: {"Battery care off", "Changed on another phone. The Pixel gateway charges to 100% again."},
		ServerChangeTranscriptsOn: {"Transcripts on",
			"Changed on another phone. Calls are now recorded, transcribed and summarised at home, and the audio is deleted afterwards."},
		ServerChangeTranscriptsOff: {"Transcripts off", "Changed on another phone. Calls are no longer recorded or transcribed."},
		ServerChangeReceptionistOn: {"Assistant on",
			"Changed on another phone. The assistant answers calls you don't pick up and takes a message."},
		ServerChangeReceptionistOff: {"Assistant off", "Changed on another phone. Calls you don't pick up go to voicemail again."},
		ServerChangePhoneAdded: {"Phone added",
			"A new phone can now use Link. If you didn't add it, remove it in Settings › Phones."},
		ServerChangePhoneDisabled: {"Phone disabled",
			"Changed on another phone. A phone was disabled and can't use Link until it is enabled again."},
		ServerChangePhoneEnabled: {"Phone enabled", "Changed on another phone. A disabled phone can use Link again."},
		ServerChangePhoneRemoved: {"Phone removed",
			"Changed on another phone. A removed phone must pair again to use Link."},
		ServerChangeEnrollmentCodeCreated: {"Code to add a phone",
			"Made on another phone. For the next 10 minutes it can add a phone to Link at home."},
		ServerChangeOpenAIUnavailable:    {"Assistant unavailable", "Link could not reach OpenAI. Check the assistant in Link."},
		ServerChangeTranscriptionStalled: {"Check transcription", "The AI worker may be offline or falling behind. Check Link AI."},
		ServerChangeSummariesFailing:     {"Summaries delayed", "Several attempts to summarise a call failed. Check the AI worker."},
		ServerChangeBudgetWarning:        {"OpenAI budget warning", "Estimated usage has reached 80% of your monthly budget."},
		ServerChangeAISettings:           {"Assistant settings changed", "Another phone changed call rules, retention or cost settings."},
		ServerChangeServerRestart: {"Link server restarting",
			"Restarted from another phone. Calls and texts can pause for up to a minute."},
	}
	if len(want) != len(AllServerChanges) {
		t.Fatal("a change has no pinned text")
	}
	for _, change := range AllServerChanges {
		title, body := ServerAlertText(change)
		if [2]string{title, body} != want[change] {
			t.Errorf("%s: %q %q", change, title, body)
		}
		p, err := NewServerChangedPush(change, testNow).AlertBody()
		if err != nil || p.APS.Alert.Title != title || p.APS.Alert.Body != body || p.APS.ThreadID != APNsAlertThreadServer ||
			p.APS.Sound != APNsAlertSound {
			t.Errorf("%s alert body: %+v %v", change, p, err)
		}
	}
	if title, body := ServerAlertText("quiet_hours_maybe"); title != "" || body != "" {
		t.Error("unknown change has a text")
	}
}

func TestSMSAlertPushEncoding(t *testing.T) {
	m := NewSMSReceivedPush(MessageID("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"), time.UnixMilli(1796936645000))
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_sms_received.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	p, err := ParseAPNsAlertPayload(b)
	if err != nil || p.PushMessage != m || p.APS.Alert.Title != SMSAlertTitle || p.APS.Alert.Body != SMSAlertBody || p.APS.ThreadID != "sms" {
		t.Fatalf("APNs alert round trip: %+v %v", p, err)
	}
	// The FCM form of the same message is the existing sms fixture.
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_sms_received.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if fcm, err := ParseFCMData(fixture); err != nil || fcm != m {
		t.Fatalf("FCM sms fixture %+v %v differs from %+v", fcm, err, m)
	}
	for _, k := range []PushKind{PushCallIncoming, PushCallEnded} {
		msg := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
		if k == PushCallEnded {
			msg = NewEndedPush(testCall, PushAnsweredElsewhere, testNow)
		}
		if _, err := msg.APNsAlertPayload(); err == nil {
			t.Errorf("%s encoded as an APNs alert push", k)
		}
		raw, _ := json.Marshal(APNsAlertBody{PushMessage: msg, APS: APNsAPS{Alert: APNsAlert{Title: "x", Body: "y"}}})
		if _, err := ParseAPNsAlertPayload(raw); err == nil {
			t.Errorf("ParseAPNsAlertPayload accepted %s", k)
		}
	}
}

// TestLineAlertTexts pins every title and body (the Android app shows the
// same words for the FCM push) and keeps numbers and names out of them.
func TestLineAlertTexts(t *testing.T) {
	want := map[LineIssue]map[LineStatus][2]string{
		LineTrunkUnregistered: {
			LineDown:     {"Calls can't reach you", "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones."},
			LineRestored: {"Pixel reconnected for calls", "The Pixel is connected to Link for calls again."},
		},
		LineAsteriskUnreachable: {
			LineDown:     {"Calls can't reach you", "The call service lost Asterisk. Calls won't ring your phones."},
			LineRestored: {"Asterisk reconnected", "The call service reaches Asterisk again."},
		},
		LineSMSUnavailable: {
			LineDown:     {"Texts aren't working", "Link can't send or receive texts through the Pixel."},
			LineRestored: {"Texts work again", "Link can send and receive texts again."},
		},
		LineGatewayNoService: {
			LineDown:     {"Calls can't reach you", "The Pixel has no mobile signal. Calls to your number go to voicemail."},
			LineRestored: {"Mobile signal restored", "The Pixel has mobile signal again."},
		},
	}
	for _, issue := range AllLineIssues {
		for _, status := range AllLineStatuses {
			title, body := LineAlertText(issue, status)
			if w := want[issue][status]; title != w[0] || body != w[1] {
				t.Errorf("%s %s = %q, %q", issue, status, title, body)
			}
			// Down plays the default sound; restored is quiet (no "sound").
			wantSound := "default"
			if status == LineRestored {
				wantSound = ""
			}
			msg := NewLineStatusPush(issue, status, testNow)
			p, err := msg.AlertBody()
			if err != nil || p.APS.Alert.Title != title || p.APS.Alert.Body != body || p.APS.ThreadID != "line" || p.APS.Sound != wantSound {
				t.Errorf("%s %s alert body %+v %v", issue, status, p, err)
			}
			raw, err := msg.APNsAlertPayload()
			if err != nil || strings.Contains(string(raw), `"sound"`) != (wantSound != "") {
				t.Errorf("%s %s alert payload %s %v", issue, status, raw, err)
			}
			if back, err := ParseAPNsAlertPayload(raw); err != nil || back != p {
				t.Errorf("%s %s alert payload does not parse back: %+v %v", issue, status, back, err)
			}
		}
	}
	if title, body := LineAlertText("power_cut", LineDown); title != "" || body != "" {
		t.Error("unknown issue has a text")
	}
}

func TestEndedPushEncodings(t *testing.T) {
	m := NewEndedPush(testCall, PushEndReason(EndCallerCancelled), testNow.Add(14*time.Second+666*time.Millisecond))
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended_ring.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if fmt.Sprint(d) != fmt.Sprint(fixture) {
		t.Fatalf("FCM data %v differs from fixture %v", d, fixture)
	}
	// push_fcm_ended.json is the same push from a service before rings.
	var old map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended.json"), &old); err != nil {
		t.Fatal(err)
	}
	m.Ring = 0
	if d, err := m.FCMData(); err != nil || fmt.Sprint(d) != fmt.Sprint(old) {
		t.Fatalf("FCM data without ring %v differs from fixture %v (%v)", d, old, err)
	}
	if m.ExpiresAt-m.SentAtMS/1000 != int64(EndedPushTTL/time.Second) {
		t.Fatal("ended push must expire EndedPushTTL after sending")
	}
}

// TestCallEndedIsNeverAnAPNsVoIPPush: every PushKit VoIP push must make the
// iOS app report a new CallKit call, so stopping the ringing must never
// travel as a VoIP push.
func TestCallEndedIsNeverAnAPNsVoIPPush(t *testing.T) {
	for _, r := range AllPushEndReasons {
		m := NewEndedPush(testCall, r, testNow)
		if b, err := m.APNsPayload(); err == nil {
			t.Fatalf("call.ended (%s) encoded for APNs VoIP: %s", r, b)
		}
		if _, err := m.FCMData(); err != nil {
			t.Fatalf("call.ended (%s) refused for FCM: %v", r, err)
		}
		b, _ := json.Marshal(m)
		if _, err := ParseAPNsPayload(b); err == nil {
			t.Fatalf("ParseAPNsPayload accepted call.ended")
		}
	}
	want := map[PushProvider][]PushKind{
		PushAPNsVoIP: {PushCallIncoming},
		PushFCM: {PushCallIncoming, PushCallEnded, PushSMSReceived, PushLineStatus, PushGatewayChanged, PushServerChanged,
			PushAssistantMessage, PushAssistantAnswering, PushWhatsAppReceived},
	}
	for _, p := range AllPushProviders {
		for _, k := range AllPushKinds {
			if p.Supports(k) != containsValue(want[p], k) {
				t.Errorf("%s.Supports(%s) = %v", p, k, p.Supports(k))
			}
			if (PushTarget{Provider: p}).Supports(k) != p.Supports(k) {
				t.Errorf("target %s.Supports(%s) differs from the provider", p, k)
			}
			alert := PushTarget{Provider: p, Alert: true}
			if got := alert.Supports(k); got != (p == PushAPNsVoIP && (k == PushSMSReceived || k == PushLineStatus || k == PushGatewayChanged ||
				k == PushServerChanged || k == PushAssistantMessage || k == PushAssistantAnswering || k == PushWhatsAppReceived)) {
				t.Errorf("alert target %s.Supports(%s) = %v", p, k, got)
			}
		}
	}
	if PushProvider("webpush").Supports(PushCallIncoming) {
		t.Error("unknown provider supports a kind")
	}
}

func mustCompactAlert(t *testing.T, b []byte) []byte {
	t.Helper()
	var v APNsAlertBody
	if err := json.Unmarshal(b, &v); err != nil {
		t.Fatal(err)
	}
	out, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return out
}

func mustCompact(t *testing.T, b []byte) []byte {
	t.Helper()
	var v PushMessage
	if err := json.Unmarshal(b, &v); err != nil {
		t.Fatal(err)
	}
	out, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return out
}

// TestPushPayloadsAreMinimal: nothing but the documented keys, no phone
// number, no SIP detail, well under the size cap.
func TestPushPayloadsAreMinimal(t *testing.T) {
	withCaller := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	withCaller.Caller = testCallerA(t)
	msgs := []PushMessage{
		NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow),
		withCaller,
		NewSMSReceivedPush(MessageID("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"), testNow),
	}
	for _, r := range AllPushEndReasons {
		msgs = append(msgs, NewEndedPush(testCall, r, testNow))
	}
	for _, issue := range AllLineIssues {
		for _, status := range AllLineStatuses {
			msgs = append(msgs, NewLineStatusPush(issue, status, testNow))
		}
	}
	for _, change := range AllGatewayChanges {
		msgs = append(msgs, NewGatewayChangedPush(change, testNow))
	}
	for _, change := range AllServerChanges {
		msgs = append(msgs, NewServerChangedPush(change, testNow))
	}
	phoneLike := regexp.MustCompile(`\+?\d{9,}`)
	for _, m := range msgs {
		// The JSON form is the APNs body for call.incoming; call.ended only
		// travels as FCM data, whose values are the same fields as strings.
		b, err := json.Marshal(m)
		if err != nil || m.Validate() != nil {
			t.Fatalf("%+v: %v %v", m, err, m.Validate())
		}
		if len(b) > 256 {
			t.Errorf("payload %d bytes, expected about 200: %s", len(b), b)
		}
		var keys map[string]any
		_ = json.Unmarshal(b, &keys)
		for k := range keys {
			switch k {
			case "v", "kind", "call_id", "message_id", "reason", "caller", "ring", "issue", "status", "change", "server_change", "expires_at", "sent_at_ms":
			default:
				t.Errorf("unexpected key %q", k)
			}
		}
		// Remove the numeric timestamps and the encrypted caller (random
		// base64url), then nothing number-like may remain.
		stripped := regexp.MustCompile(`"(expires_at|sent_at_ms)":\d+|"caller":"[A-Za-z0-9_-]+"`).ReplaceAllString(string(b), "")
		if phoneLike.MatchString(stripped) {
			t.Errorf("payload contains a phone-number-like run: %s", b)
		}
		for _, bad := range []string{"sip", "number", "token", "password", "aps", "body", "text", "peer", "sender"} {
			if strings.Contains(strings.ToLower(string(b)), `"`+bad) {
				t.Errorf("payload mentions %q: %s", bad, b)
			}
		}
	}
}

func TestPushValidateRejects(t *testing.T) {
	good := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	good.Caller = testCallerA(t)
	if good.Validate() != nil {
		t.Fatal("good message invalid")
	}
	cases := map[string]func(*PushMessage){
		"version":           func(m *PushMessage) { m.Version = 2 },
		"call id":           func(m *PushMessage) { m.CallID = "not-a-uuid" },
		"kind":              func(m *PushMessage) { m.Kind = "call.ringing" },
		"incoming reason":   func(m *PushMessage) { m.Reason = "timeout" },
		"ended no reason":   func(m *PushMessage) { m.Kind = PushCallEnded },
		"ended bad reason":  func(m *PushMessage) { m.Kind = PushCallEnded; m.Reason = "bored" },
		"missing expiry":    func(m *PushMessage) { m.ExpiresAt = 0 },
		"missing sent time": func(m *PushMessage) { m.SentAtMS = 0 },
		"caller too short":  func(m *PushMessage) { m.Caller = m.Caller[:58] },
		"caller padded":     func(m *PushMessage) { m.Caller += "=" },
		"caller std base64": func(m *PushMessage) { m.Caller = "+/" + m.Caller[2:] },
		"caller in clear":   func(m *PushMessage) { m.Caller = "+31612345678" },
		"ended with caller": func(m *PushMessage) { m.Kind = PushCallEnded; m.Reason = "timeout" },
		"issue on incoming": func(m *PushMessage) { m.Issue = LineTrunkUnregistered },
		"line with call id": func(m *PushMessage) {
			m.Kind = PushLineStatus
			m.Issue = LineTrunkUnregistered
			m.Status = LineDown
			m.Caller = ""
		},
	}
	for name, mutate := range cases {
		m := good
		mutate(&m)
		if m.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
		if _, err := m.APNsPayload(); err == nil {
			t.Errorf("%s: APNsPayload encoded an invalid message", name)
		}
		if _, err := m.FCMData(); err == nil {
			t.Errorf("%s: FCMData encoded an invalid message", name)
		}
	}
	if _, err := ParseFCMData(map[string]string{"v": "1", "kind": "call.incoming"}); err == nil {
		t.Error("ParseFCMData accepted missing fields")
	}
	line := NewLineStatusPush(LineSMSUnavailable, LineRestored, testNow)
	for name, mutate := range map[string]func(*PushMessage){
		"no issue":   func(m *PushMessage) { m.Issue = "" },
		"bad issue":  func(m *PushMessage) { m.Issue = "power_cut" },
		"no status":  func(m *PushMessage) { m.Status = "" },
		"bad status": func(m *PushMessage) { m.Status = "flapping" },
		"message id": func(m *PushMessage) { m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f" },
		"reason":     func(m *PushMessage) { m.Reason = "timeout" },
		"caller":     func(m *PushMessage) { m.Caller = good.Caller },
		"status on sms": func(m *PushMessage) {
			m.Kind = PushSMSReceived
			m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"
			m.Issue = ""
		},
		"issue on ended": func(m *PushMessage) { m.Kind = PushCallEnded; m.CallID = testCall; m.Reason = "timeout"; m.Status = "" },
	} {
		m := line
		mutate(&m)
		if m.Validate() == nil {
			t.Errorf("line.status %s: accepted", name)
		}
	}
	if _, err := ParseAPNsPayload([]byte(`{"v":1`)); err == nil {
		t.Error("ParseAPNsPayload accepted broken JSON")
	}
}

func TestParsersIgnoreUnknownFields(t *testing.T) {
	m, err := ParseAPNsPayload([]byte(`{"v":1,"kind":"call.incoming","call_id":"` + string(testCall) + `","expires_at":10,"sent_at_ms":5,"future":true}`))
	if err != nil || m.CallID != testCall {
		t.Fatalf("APNs: %v", err)
	}
	d := map[string]string{"v": "1", "kind": "call.incoming", "call_id": string(testCall), "expires_at": "10", "sent_at_ms": "5", "future": "x"}
	if _, err := ParseFCMData(d); err != nil {
		t.Fatalf("FCM: %v", err)
	}
}

func TestPushTTL(t *testing.T) {
	m := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	if got := m.TTL(testNow); got != RingTimeout-time.Second {
		// ExpiresAt is whole seconds; testNow carries 123 ms.
		t.Errorf("TTL = %v", got)
	}
	if got := m.TTL(testNow.Add(2 * RingTimeout)); got != 0 {
		t.Errorf("expired TTL = %v, want 0", got)
	}
}

func TestLineStatusDeliveryIDs(t *testing.T) {
	down := NewLineStatusPush(LineTrunkUnregistered, LineDown, testNow)
	restored := NewLineStatusPush(LineTrunkUnregistered, LineRestored, testNow.Add(5*time.Minute))
	downAgain := NewLineStatusPush(LineTrunkUnregistered, LineDown, testNow.Add(time.Hour))
	other := NewLineStatusPush(LineAsteriskUnreachable, LineDown, testNow)
	ids := map[string]bool{}
	for _, m := range []PushMessage{down, restored, downAgain, other} {
		id := m.DeliveryID(testDev1)
		if ids[id] {
			t.Errorf("delivery id %s repeats for another transition", id)
		}
		ids[id] = true
	}
	if down.DeliveryID(testDev1) != down.DeliveryID(testDev1) || down.DeliveryID(testDev1) == down.DeliveryID(testDev2) {
		t.Error("line.status delivery ids must be stable per transition and differ per device")
	}
	if down.EntityID() != "trunk_unregistered:down:"+fmt.Sprint(testNow.UnixMilli()) {
		t.Errorf("EntityID = %q", down.EntityID())
	}
}

func TestDeliveryIDIsDeterministicPerCallDeviceKind(t *testing.T) {
	in := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	in2 := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow.Add(time.Second)) // a retry
	end := NewEndedPush(testCall, PushAnsweredElsewhere, testNow)
	a := in.DeliveryID(testDev1)
	if a != in2.DeliveryID(testDev1) {
		t.Error("a retry of the same push must keep its delivery id")
	}
	if a == in.DeliveryID(testDev2) || a == end.DeliveryID(testDev1) {
		t.Error("delivery ids must differ per device and per kind")
	}
	if !regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`).MatchString(a) {
		t.Errorf("delivery id %q is not a v5 UUID", a)
	}
}

func TestAPNsHeaders(t *testing.T) {
	m := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	h := m.APNsHeaders(testDev1, "nl.example.link")
	want := map[string]string{
		"apns-push-type":   "voip",
		"apns-topic":       "nl.example.link.voip",
		"apns-priority":    "10",
		"apns-expiration":  fmt.Sprint(m.ExpiresAt),
		"apns-id":          m.DeliveryID(testDev1),
		"apns-collapse-id": string(testCall) + ":call.incoming",
	}
	for k, v := range want {
		if h[k] != v {
			t.Errorf("%s = %q, want %q", k, h[k], v)
		}
	}
	if len(h) != len(want) {
		t.Errorf("unexpected headers: %v", h)
	}
	if len(h["apns-collapse-id"]) > 64 {
		t.Error("apns-collapse-id over 64 bytes")
	}
}

func TestAPNsAlertHeaders(t *testing.T) {
	sms := NewSMSReceivedPush(MessageID("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"), testNow)
	line := NewLineStatusPush(LineTrunkUnregistered, LineDown, testNow)
	restored := NewLineStatusPush(LineTrunkUnregistered, LineRestored, testNow.Add(time.Minute))
	for _, c := range []struct {
		m        PushMessage
		collapse string
	}{
		{sms, "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f:sms.received"},
		{line, "line.status:trunk_unregistered"},
		{restored, "line.status:trunk_unregistered"}, // restored replaces down
		{NewServerChangedPush(ServerChangeQuietHoursOn, testNow), "quiet_hours_on:" + fmt.Sprint(testNow.UnixMilli()) + ":server.changed"},
	} {
		h := c.m.APNsAlertHeaders(testDev1, "nl.example.link")
		want := map[string]string{
			"apns-push-type":   "alert",
			"apns-topic":       "nl.example.link",
			"apns-priority":    "10",
			"apns-expiration":  fmt.Sprint(c.m.ExpiresAt),
			"apns-id":          c.m.DeliveryID(testDev1),
			"apns-collapse-id": c.collapse,
		}
		for k, v := range want {
			if h[k] != v {
				t.Errorf("%s %s = %q, want %q", c.m.Kind, k, h[k], v)
			}
		}
		if len(h) != len(want) || len(h["apns-collapse-id"]) > 64 {
			t.Errorf("unexpected headers: %v", h)
		}
	}
}

type fakeSender struct{ err error }

func (f fakeSender) Provider() PushProvider { return PushFCM }
func (f fakeSender) Send(context.Context, PushTarget, PushMessage) error {
	return f.err
}

func TestPushErrorClassification(t *testing.T) {
	var s PushSender = fakeSender{err: fmt.Errorf("wrapped: %w", &PushError{Failure: PushTokenInvalid, Status: "UNREGISTERED"})}
	err := s.Send(context.Background(), PushTarget{}, PushMessage{})
	if ClassifyPushError(err) != PushTokenInvalid {
		t.Error("wrapped PushError not classified")
	}
	if ClassifyPushError(errors.New("connection reset")) != PushTransient {
		t.Error("plain errors must be transient")
	}
	pe := &PushError{Failure: PushRejected, Status: "TopicDisallowed", Err: errors.New("403")}
	if !strings.Contains(pe.Error(), "TopicDisallowed") || errors.Unwrap(pe) == nil {
		t.Error("PushError formatting/unwrap")
	}
}

func TestPushRetryBackoffFitsTheRingWindow(t *testing.T) {
	var total time.Duration
	for i, d := range PushRetryBackoff {
		if i > 0 && d < PushRetryBackoff[i-1] {
			t.Error("backoff must not shrink")
		}
		total += d
	}
	if total >= RingTimeout {
		t.Errorf("retries (%v) outlast the ring window", total)
	}
}
