package contract

import (
	"encoding/json"
	"fmt"
	"reflect"
	"strings"
	"testing"
	"time"
)

func readCallView(t *testing.T, name string) CallView {
	t.Helper()
	var v CallView
	if err := json.Unmarshal(readFixture(t, name), &v); err != nil {
		t.Fatal(err)
	}
	if fe := v.Validate(); fe != nil {
		t.Fatalf("%s invalid: %v", name, fe)
	}
	return v
}

// TestAssistantCallViews: the assistant and screening fixtures are the
// views the apps get, and Validate refuses what doesn't fit them.
func TestAssistantCallViews(t *testing.T) {
	assistant := readCallView(t, "call_inbound_assistant.json")
	screening := readCallView(t, "call_inbound_screening.json")
	if assistant.State != StateAssistant || assistant.Device != DeviceAssistant || assistant.Assistant == nil ||
		assistant.Assistant.Screening != nil || assistant.RingExpiresAt != nil || !assistant.State.Active() {
		t.Fatalf("assistant fixture %+v", assistant)
	}
	if screening.State != StateScreening || !screening.Device.ShouldRing() || screening.Assistant == nil ||
		screening.Assistant.Screening == nil || screening.Assistant.Screening.CallerName == "" || screening.RingExpiresAt == nil ||
		screening.RingExpiresAt.Sub(screening.Assistant.AnsweredAt) > AssistantMaxCallDuration {
		t.Fatalf("screening fixture %+v", screening)
	}
	// The views around them are valid too: ended with the assistant, and a
	// screened call a phone answered.
	ended := assistant
	end := assistant.CreatedAt.Add(3 * time.Minute)
	ended.State, ended.EndReason, ended.EndedAt = StateEnded, EndAssistant, &end
	answered := screening
	answered.State, answered.Device, answered.OwnerDeviceID, answered.RingExpiresAt = StateAnswering, DeviceAnswered, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d", nil
	elsewhere := answered
	elsewhere.Device = DeviceAnsweredElsewhere
	back := screening
	back.State, back.Device, back.RingExpiresAt = StateAssistant, DeviceAssistant, nil
	for name, v := range map[string]CallView{"ended": ended, "answered": answered, "elsewhere": elsewhere, "back": back} {
		if fe := v.Validate(); fe != nil {
			t.Errorf("%s: %v", name, fe)
		}
	}
	early := assistant.CreatedAt.Add(-time.Second)
	before := screening.Assistant.AnsweredAt.Add(-time.Second)
	cases := []struct {
		name   string
		base   CallView
		mutate func(*CallView)
		field  string
	}{
		{"assistant without its part", assistant, func(v *CallView) { v.Assistant, v.Device = nil, DeviceDeclined }, "assistant"},
		{"screening without its part", screening, func(v *CallView) { v.Assistant = nil }, "assistant"},
		{"screening without the screening", screening, func(v *CallView) { v.Assistant = &CallAssistant{AnsweredAt: v.Assistant.AnsweredAt} },
			"assistant.screening"},
		{"ended by the assistant without its part", ended, func(v *CallView) { v.Assistant, v.Device = nil, DeviceCleared }, "assistant"},
		// Without its part, assistant_failed is only the end before the
		// assistant answered (TestAssistantFailedBeforeAnswer): a phone
		// that connected or took the call means it had answered.
		{"failed without its part, a phone connected", ended, func(v *CallView) {
			v.EndReason, v.Assistant, v.Device, v.AnsweredAt = EndAssistantFailed, nil, DeviceCleared, &end
		}, "assistant"},
		{"failed without its part, a phone took it", ended, func(v *CallView) {
			v.EndReason, v.Assistant, v.Device, v.OwnerDeviceID = EndAssistantFailed, nil, DeviceAnsweredElsewhere, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
		}, "assistant"},
		{"failed without its part, left to the assistant", ended, func(v *CallView) { v.EndReason, v.Assistant = EndAssistantFailed, nil }, "device"},
		{"ringing with the assistant", screening, func(v *CallView) { v.State = StateRinging }, "assistant"},
		{"ringing in assistant", assistant, func(v *CallView) { v.Device = DeviceRinging }, "device"},
		{"assistant device without the assistant", assistant, func(v *CallView) { v.State, v.Assistant = StateConnected, nil }, "device"},
		{"owner in assistant", assistant, func(v *CallView) { v.OwnerDeviceID = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d" }, "owner_device_id"},
		{"owner in screening", screening, func(v *CallView) { v.OwnerDeviceID = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d" }, "owner_device_id"},
		{"no ring deadline while screening", screening, func(v *CallView) { v.RingExpiresAt = nil }, "ring_expires_at"},
		{"ring deadline with the assistant", assistant, func(v *CallView) { v.RingExpiresAt = &v.CreatedAt }, "ring_expires_at"},
		{"outbound assistant", assistant, func(v *CallView) { v.Direction = DirectionOutbound; v.Device = DeviceOriginator }, "state"},
		{"answered before the call", assistant, func(v *CallView) { v.Assistant = &CallAssistant{AnsweredAt: early} }, "assistant.answered_at"},
		{"connected before the assistant", answered, func(v *CallView) { v.AnsweredAt = &before }, "assistant.answered_at"},
		{"a name on two lines", screening, func(v *CallView) {
			v.Assistant = &CallAssistant{AnsweredAt: v.Assistant.AnsweredAt, Screening: &AssistantScreening{CallerName: "Jan\nde Vries"}}
		}, "assistant.screening.caller_name"},
		{"a blank reason", screening, func(v *CallView) {
			v.Assistant = &CallAssistant{AnsweredAt: v.Assistant.AnsweredAt, Screening: &AssistantScreening{Reason: "   "}}
		}, "assistant.screening.reason"},
	}
	for _, c := range cases {
		v := c.base
		c.mutate(&v)
		if fe := v.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}
	// A screening without a name or reason is allowed: the assistant may
	// not have learned them.
	v := screening
	v.Assistant = &CallAssistant{AnsweredAt: v.Assistant.AnsweredAt, Screening: &AssistantScreening{}}
	if fe := v.Validate(); fe != nil {
		t.Errorf("empty screening refused: %v", fe)
	}
	if b, _ := json.Marshal(v.Assistant); string(b) != `{"answered_at":"2026-12-10T21:04:20Z","screening":{}}` {
		t.Errorf("empty screening encodes as %s", b)
	}
}

// TestAssistantFailedBeforeAnswer: a call sent to the assistant (by a
// phone, by Link for a suspected spam label, or by an assistant call rule)
// that the assistant couldn't take ends assistant_failed from ringing,
// without the assistant's part: in the call view each phone is cleared,
// or declined when it declined before the send; in the history it is
// missed, never declined or assistant, with no transcript. Validate takes
// exactly that shape; anything that says the assistant or a phone had
// the call still needs the assistant's part.
func TestAssistantFailedBeforeAnswer(t *testing.T) {
	if !ValidEndReason(DirectionInbound, StateRinging, EndAssistantFailed) ||
		ValidEndReason(DirectionOutbound, StatePending, EndAssistantFailed) || ValidEndReason(DirectionOutbound, StateDialing, EndAssistantFailed) ||
		ValidEndReason(DirectionInbound, StateScreening, EndAssistantFailed) || ValidEndReason(DirectionInbound, StateAnswering, EndAssistantFailed) {
		t.Fatal("assistant_failed: only from ringing (before the assistant answered) or from assistant")
	}
	if InboundTrunkHangupCause(EndAssistantFailed, false) != CauseUserBusy || InboundTrunkHangupCause(EndAssistantFailed, true) != CauseNormalClearing {
		t.Fatal("assistant_failed: busy before the assistant answered, a normal end after")
	}

	// The call view: what a phone sees once it ended.
	assistant := readCallView(t, "call_inbound_assistant.json")
	end := assistant.CreatedAt.Add(8 * time.Second)
	early := assistant
	early.State, early.EndReason, early.EndedAt, early.Assistant, early.Device = StateEnded, EndAssistantFailed, &end, nil, DeviceCleared
	declined := early
	declined.Device = DeviceDeclined
	for name, v := range map[string]CallView{"cleared": early, "declined before the send": declined} {
		if fe := v.Validate(); fe != nil {
			t.Errorf("%s: %v", name, fe)
		}
	}
	for _, c := range []struct {
		name   string
		mutate func(*CallView)
		field  string
	}{
		{"ended by the assistant", func(v *CallView) { v.EndReason = EndAssistant }, "assistant"},
		{"with the assistant's device", func(v *CallView) { v.Device = DeviceAssistant }, "device"},
		{"connected", func(v *CallView) { v.AnsweredAt = &end }, "assistant"},
		{"answered elsewhere", func(v *CallView) {
			v.Device, v.OwnerDeviceID = DeviceAnsweredElsewhere, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
		}, "assistant"},
		{"still ringing here", func(v *CallView) { v.Device = DeviceRinging }, "device"},
	} {
		v := early
		c.mutate(&v)
		if fe := v.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("view %s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}

	// The history entry.
	var resp HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response_assistant.json"), &resp); err != nil {
		t.Fatal(err)
	}
	h := resp.Entries[0]
	h.EndReason, h.Outcome, h.Assistant, h.Transcript, h.Summary, h.Device = EndAssistantFailed, OutcomeMissed, nil, "", "", DeviceCleared
	h.EndedAt = h.StartedAt.Add(8 * time.Second)
	if HistoryOutcomeFor(h.Direction, h.EndReason, false, false) != OutcomeMissed {
		t.Fatal("assistant_failed before the assistant answered is missed")
	}
	for _, d := range []DeviceCallState{DeviceCleared, DeviceDeclined, ""} {
		e := h
		e.Device = d
		if fe := e.Validate(); fe != nil {
			t.Errorf("entry with device %q: %v", d, fe)
		}
	}
	connected := h.StartedAt.Add(2 * time.Second)
	for _, c := range []struct {
		name   string
		mutate func(*HistoryEntry)
		field  string
	}{
		{"declined", func(e *HistoryEntry) { e.Outcome = OutcomeDeclined }, "outcome"},
		{"assistant outcome", func(e *HistoryEntry) { e.Outcome = OutcomeAssistant }, "outcome"},
		{"a transcript", func(e *HistoryEntry) { e.Transcript = TranscriptReady }, "transcript"},
		{"a pending transcript", func(e *HistoryEntry) { e.Transcript = TranscriptPending }, "transcript"},
		{"with the assistant's device", func(e *HistoryEntry) { e.Device = DeviceAssistant }, "device"},
		{"answered by a phone", func(e *HistoryEntry) {
			e.Outcome, e.AnsweredAt, e.Device = OutcomeAnswered, &connected, DeviceAnswered
			e.HandledBy = &HandledBy{DeviceID: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", Name: "Galaxy Z Fold8"}
		}, "assistant"},
		{"handled by a phone", func(e *HistoryEntry) {
			e.HandledBy = &HandledBy{DeviceID: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", Name: "Galaxy Z Fold8"}
		}, "assistant"},
		{"outbound", func(e *HistoryEntry) {
			e.Direction, e.Outcome, e.Device = DirectionOutbound, OutcomeNotConnected, DeviceOriginator
			e.HandledBy = &HandledBy{DeviceID: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", Name: "Galaxy Z Fold8"}
		}, "assistant"},
	} {
		e := h
		c.mutate(&e)
		if fe := e.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("entry %s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}
}

// TestAssistantHistory: the assistant fixture's entries, the outcome
// rules and the message checks.
func TestAssistantHistory(t *testing.T) {
	var resp HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response_assistant.json"), &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Entries) != 2 || resp.NextBefore != "" {
		t.Fatal("fixture needs a message and a put-through entry")
	}
	msg, put := resp.Entries[0], resp.Entries[1]
	if msg.Outcome != OutcomeAssistant || msg.Assistant == nil || msg.Assistant.Outcome != AssistantMessageTaken || msg.Assistant.Message == nil ||
		!msg.Assistant.Message.Urgent || msg.AnsweredAt != nil || msg.HandledBy != nil || msg.Transcript != TranscriptReady {
		t.Fatalf("message entry %+v", msg)
	}
	if put.Outcome != OutcomeAnswered || put.Assistant == nil || put.Assistant.Outcome != AssistantPutThrough || put.Assistant.Message != nil ||
		put.AnsweredAt == nil || put.HandledBy == nil {
		t.Fatalf("put-through entry %+v", put)
	}
	for _, e := range resp.Entries {
		if fe := e.Validate(); fe != nil {
			t.Fatalf("%s: %v", e.CallID, fe)
		}
	}
	// Every outcome without a phone is valid with the matching end.
	for _, c := range []struct {
		outcome AssistantOutcome
		end     EndReason
	}{{AssistantNoMessage, EndAssistant}, {AssistantFailed, EndAssistantFailed}, {AssistantFailed, EndServiceRestart},
		{AssistantNoMessage, EndCallerCancelled}, {AssistantMessageTaken, EndAssistantFailed}} {
		e := msg
		e.EndReason = c.end
		e.Assistant = &HistoryAssistant{AnsweredAt: msg.Assistant.AnsweredAt, Outcome: c.outcome}
		if c.outcome == AssistantMessageTaken {
			e.Assistant.Message = msg.Assistant.Message
		}
		if fe := e.Validate(); fe != nil {
			t.Errorf("%s after %s: %v", c.outcome, c.end, fe)
		}
	}
	late := msg.EndedAt.Add(time.Second)
	cases := []struct {
		name   string
		base   HistoryEntry
		mutate func(*HistoryEntry)
		field  string
	}{
		{"missed instead of assistant", msg, func(e *HistoryEntry) { e.Outcome = OutcomeMissed }, "outcome"},
		{"assistant outcome without its part", msg, func(e *HistoryEntry) { e.Assistant = nil }, "outcome"},
		{"assistant end without its part", msg, func(e *HistoryEntry) { e.Assistant, e.Outcome, e.Transcript, e.Device = nil, OutcomeMissed, "", "" },
			"assistant"},
		{"assistant device without its part", msg, func(e *HistoryEntry) {
			e.Assistant, e.Outcome, e.EndReason, e.Transcript = nil, OutcomeMissed, EndCallerCancelled, ""
		}, "device"},
		{"outbound with the assistant", put, func(e *HistoryEntry) {
			e.Direction, e.Outcome, e.Device = DirectionOutbound, OutcomeCompleted, DeviceOriginator
		}, "assistant"},
		{"answered after the end", msg, func(e *HistoryEntry) { e.Assistant.AnsweredAt = late }, "assistant.answered_at"},
		{"answered before the start", msg, func(e *HistoryEntry) { e.Assistant.AnsweredAt = e.StartedAt.Add(-time.Second) }, "assistant.answered_at"},
		{"connected before the assistant", put, func(e *HistoryEntry) { e.Assistant.AnsweredAt = e.AnsweredAt.Add(time.Second) },
			"assistant.answered_at"},
		{"unknown outcome", msg, func(e *HistoryEntry) { e.Assistant.Outcome = "voicemail"; e.Assistant.Message = nil }, "assistant.outcome"},
		{"put through without a phone", msg, func(e *HistoryEntry) { e.Assistant.Outcome = AssistantPutThrough; e.Assistant.Message = nil },
			"assistant.outcome"},
		{"a phone without put through", put, func(e *HistoryEntry) { e.Assistant.Outcome = AssistantNoMessage }, "assistant.outcome"},
		{"message without a message", msg, func(e *HistoryEntry) { e.Assistant.Message = nil }, "assistant.message"},
		{"a message for no_message", msg, func(e *HistoryEntry) { e.Assistant.Outcome = AssistantNoMessage }, "assistant.message"},
		{"an empty message", msg, func(e *HistoryEntry) { e.Assistant.Message = &AssistantMessage{Urgent: true} }, "assistant.message.reason"},
		{"a bad number", msg, func(e *HistoryEntry) { e.Assistant.Message = &AssistantMessage{CallbackNumber: "06-12345678"} },
			"assistant.message.callback_number"},
		{"a long name", msg, func(e *HistoryEntry) {
			e.Assistant.Message = &AssistantMessage{CallerName: strings.Repeat("a", MaxAssistantCallerNameRunes+1)}
		}, "assistant.message.caller_name"},
		{"a long reason", msg, func(e *HistoryEntry) {
			e.Assistant.Message = &AssistantMessage{Reason: strings.Repeat("é", MaxAssistantReasonRunes+1)}
		}, "assistant.message.reason"},
	}
	for _, c := range cases {
		e := c.base
		a := *c.base.Assistant
		e.Assistant = &a
		c.mutate(&e)
		if fe := e.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}
	// A message needs only one of its fields; the longest ones fit.
	for _, m := range []AssistantMessage{
		{CallbackNumber: "+31612345678"}, {CallerName: "Jan"}, {Reason: "Terugbellen"},
		{CallerName: strings.Repeat("a", MaxAssistantCallerNameRunes), Reason: strings.Repeat("é", MaxAssistantReasonRunes),
			CallbackNumber: "+" + strings.Repeat("1", MaxCallbackNumberLength-1)},
	} {
		if fe := m.Validate(); fe != nil {
			t.Errorf("%+v refused: %v", m, fe)
		}
	}
	for n, ok := range map[string]bool{
		"0612345678": true, "+31612345678": true, "112": true, "1": true, strings.Repeat("1", 20): true,
		"": false, "+": false, strings.Repeat("1", 21): false, "+" + strings.Repeat("1", 20): false, "06 12345678": false,
		"++31": false, "31+6": false, "٠٦": false,
	} {
		if ValidCallbackNumber(n) != ok {
			t.Errorf("ValidCallbackNumber(%q) = %v", n, !ok)
		}
	}
	// The urgent flag is always sent; empty fields are not.
	if b, _ := json.Marshal(AssistantMessage{Reason: "x"}); string(b) != `{"reason":"x","urgent":false}` {
		t.Errorf("message encodes as %s", b)
	}
}

// TestAssistantTranscript: a call the assistant answered has a
// transcript without a phone connecting; its speakers are the caller and
// the assistant.
func TestAssistantTranscript(t *testing.T) {
	var tr TranscriptResponse
	if err := json.Unmarshal(readFixture(t, "transcript_response_assistant.json"), &tr); err != nil {
		t.Fatal(err)
	}
	if fe := tr.Validate(); fe != nil || tr.State != TranscriptReady || tr.Summary != "" {
		t.Fatalf("assistant transcript %+v %v", tr, fe)
	}
	for _, s := range tr.Segments {
		if s.Speaker != SpeakerRemote && s.Speaker != SpeakerAssistant {
			t.Errorf("speaker %s in the assistant's transcript", s.Speaker)
		}
	}
	var resp HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response_assistant.json"), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Entries[0].CallID != tr.CallID || resp.Entries[0].AnsweredAt != nil {
		t.Fatal("the transcript belongs to the message entry")
	}
	for _, st := range AllTranscriptStates {
		e := resp.Entries[0]
		e.Transcript = st
		if fe := e.Validate(); fe != nil {
			t.Errorf("%s refused on an assistant call: %v", st, fe)
		}
	}
}

func TestAssistantPushes(t *testing.T) {
	// The screened ring: both fixtures carry the same message.
	apns, err := ParseAPNsPayload(readFixture(t, "push_apns_incoming_screened.json"))
	if err != nil {
		t.Fatal(err)
	}
	var data map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_incoming_screened.json"), &data); err != nil {
		t.Fatal(err)
	}
	fcm, err := ParseFCMData(data)
	if err != nil || apns != fcm || !fcm.Screened || fcm.Caller == "" {
		t.Fatalf("screened fixtures differ: %+v %+v %v", apns, fcm, err)
	}
	screening := readCallView(t, "call_inbound_screening.json")
	if encoded, err := fcm.FCMData(); err != nil || !reflect.DeepEqual(encoded, data) {
		t.Fatalf("FCMData() = %v %v, fixture %v", encoded, err, data)
	}
	if b, err := fcm.APNsPayload(); err != nil || string(b) != string(mustCompactJSON(t, readFixture(t, "push_apns_incoming_screened.json"))) {
		t.Fatalf("APNs payload %s %v", b, err)
	}
	// What this service sends: the same with the ring of the put-through
	// (ring.go), the ring of the screening call view.
	apnsRing, err := ParseAPNsPayload(readFixture(t, "push_apns_incoming_screened_ring.json"))
	if err != nil {
		t.Fatal(err)
	}
	var ringData map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_incoming_screened_ring.json"), &ringData); err != nil {
		t.Fatal(err)
	}
	fcmRing, err := ParseFCMData(ringData)
	if err != nil || apnsRing != fcmRing {
		t.Fatalf("screened ring fixtures differ: %+v %+v %v", apnsRing, fcmRing, err)
	}
	screeningRing := readCallView(t, "call_inbound_screening_ring.json")
	built := NewScreenedPush(screeningRing.CallID, screeningRing.Ring, *screeningRing.RingExpiresAt, time.UnixMilli(fcm.SentAtMS))
	built.Caller = fcm.Caller
	if built != fcmRing || built.Ring != FirstRing+1 {
		t.Fatalf("NewScreenedPush %+v, fixture %+v", built, fcmRing)
	}
	if encoded, err := built.FCMData(); err != nil || !reflect.DeepEqual(encoded, ringData) {
		t.Fatalf("FCMData() = %v %v, fixture %v", encoded, err, ringData)
	}
	if b, err := built.APNsPayload(); err != nil || string(b) != string(mustCompactJSON(t, readFixture(t, "push_apns_incoming_screened_ring.json"))) {
		t.Fatalf("APNs payload %s %v", b, err)
	}
	// The second ring of a call is its own delivery, not a repeat of the
	// first.
	first := fcm
	first.Screened = false
	if fcm.EntityID() != string(fcm.CallID)+":screened" || first.EntityID() != string(fcm.CallID) ||
		fcm.DeliveryID(testDev1) == first.DeliveryID(testDev1) ||
		fcm.APNsHeaders(testDev1, "x")["apns-collapse-id"] == first.APNsHeaders(testDev1, "x")["apns-collapse-id"] ||
		first.APNsHeaders(testDev1, "x")["apns-collapse-id"] != string(fcm.CallID)+":call.incoming" {
		t.Fatal("the screened ring collapses into the first")
	}
	// The push never holds the screening's name or reason.
	for _, s := range []string{screening.Assistant.Screening.CallerName, screening.Assistant.Screening.Reason} {
		if strings.Contains(string(readFixture(t, "push_fcm_incoming_screened.json")), s) {
			t.Fatal("screening text in a push")
		}
	}
	for _, bad := range []string{"true", "0", ""} {
		d := map[string]string{}
		for k, v := range data {
			d[k] = v
		}
		d["screened"] = bad
		if _, err := ParseFCMData(d); err == nil {
			t.Errorf("screened %q accepted", bad)
		}
	}

	// Ringing stops when the assistant answers.
	data = nil
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended_assistant.json"), &data); err != nil {
		t.Fatal(err)
	}
	ended, err := ParseFCMData(data)
	if err != nil || ended.Reason != PushAssistantAnswered || string(PushAssistantAnswered) != string(EndAssistant) {
		t.Fatalf("ended fixture %+v %v", ended, err)
	}
	// What this service sends: the same with the ring it ends, the first.
	data = nil
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended_assistant_ring.json"), &data); err != nil {
		t.Fatal(err)
	}
	endedRing, err := ParseFCMData(data)
	if err != nil || endedRing.Ring != FirstRing {
		t.Fatalf("ended fixture with a ring %+v %v", endedRing, err)
	}
	if NewEndedPush(ended.CallID, PushAssistantAnswered, time.UnixMilli(ended.SentAtMS)) != endedRing {
		t.Fatal("NewEndedPush differs from the fixture")
	}
	if endedRing.Ring = 0; endedRing != ended {
		t.Fatal("the ended fixtures differ in more than ring")
	}

	// The message push.
	at := time.UnixMilli(1796936441789)
	m := NewAssistantMessagePush("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", at)
	if m.ExpiresAt != at.Add(AssistantPushTTL).Unix() || AssistantPushTTL != 24*time.Hour {
		t.Fatal("assistant.message must expire a day after sending")
	}
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_assistant_message.json"), &fixture); err != nil {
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
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_assistant_message.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m || alert.APS.ThreadID != APNsAlertThreadAssistant || alert.APS.Sound != APNsAlertSound ||
		alert.APS.Alert.Title != "The assistant took a message" || alert.APS.Alert.Body != "Open Link to read it." {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Fatal("assistant.message encoded as a VoIP push")
	}
	if m.EntityID() != string(m.CallID) || m.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] != string(m.CallID)+":assistant.message" {
		t.Fatal("assistant.message is one notice per call")
	}
	for name, mutate := range map[string]func(*PushMessage){
		"no call id":    func(m *PushMessage) { m.CallID = "" },
		"bad call id":   func(m *PushMessage) { m.CallID = "x" },
		"message id":    func(m *PushMessage) { m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f" },
		"reason":        func(m *PushMessage) { m.Reason = PushAssistantAnswered },
		"caller":        func(m *PushMessage) { m.Caller = fcm.Caller },
		"screened":      func(m *PushMessage) { m.Screened = true },
		"server change": func(m *PushMessage) { m.ServerChange = ServerChangeReceptionistOn },
	} {
		bad := m
		mutate(&bad)
		if bad.Validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}

	// The call.ended that stops the screened ring (no phone took it): its
	// own delivery, apart from the first ring's call.ended, so the
	// dispatcher sends it and the phone ends the screened ring with it.
	data = nil
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended_screened.json"), &data); err != nil {
		t.Fatal(err)
	}
	ringOff, err := ParseFCMData(data)
	if err != nil || !ringOff.Screened || ringOff.Kind != PushCallEnded || ringOff.Reason != PushAssistantAnswered || ringOff.CallID != fcm.CallID {
		t.Fatalf("screened ended fixture %+v %v", ringOff, err)
	}
	if ringOff.SentAtMS <= fcm.SentAtMS {
		t.Fatal("the screened ring's call.ended is sent after the screened ring")
	}
	if encoded, err := ringOff.FCMData(); err != nil || !reflect.DeepEqual(encoded, data) {
		t.Fatalf("FCMData() = %v %v, fixture %v", encoded, err, data)
	}
	// What this service sends: the same with the ring it ends, the
	// put-through's.
	var ringOffData map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_ended_screened_ring.json"), &ringOffData); err != nil {
		t.Fatal(err)
	}
	builtEnd := NewScreenedEndedPush(ringOff.CallID, screeningRing.Ring, PushAssistantAnswered, time.UnixMilli(ringOff.SentAtMS))
	if encoded, err := builtEnd.FCMData(); err != nil || !reflect.DeepEqual(encoded, ringOffData) || builtEnd.Ring != FirstRing+1 {
		t.Fatalf("NewScreenedEndedPush FCMData() = %v %v, fixture %v", encoded, err, ringOffData)
	}
	if builtEnd.Ring = 0; builtEnd != ringOff {
		t.Fatal("the screened ended fixtures differ in more than ring")
	}
	firstOff := ringOff
	firstOff.Screened = false
	if ringOff.EntityID() != string(ringOff.CallID)+":screened" || ringOff.DeliveryID(testDev1) == firstOff.DeliveryID(testDev1) ||
		ringOff.DeliveryID(testDev1) == fcm.DeliveryID(testDev1) {
		t.Fatal("the screened ring's call.ended collapses into another push")
	}
	if _, err := ringOff.APNsPayload(); err == nil {
		t.Fatal("call.ended encoded as a VoIP push")
	}
}
