package contract

import (
	"bytes"
	"encoding/json"
	"reflect"
	"strings"
	"testing"
	"time"
)

// decodeStrictly decodes a request body as the service does: unknown
// fields and wrong types are errors (400 bad_request).
func decodeStrictly(b []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	return dec.Decode(v)
}

func readErrorFixture(t *testing.T, name string) ErrorResponse {
	t.Helper()
	var e ErrorResponse
	if err := decodeStrictly(readFixture(t, name), &e); err != nil {
		t.Fatal(err)
	}
	return e
}

// TestSendToAssistant: the request's first name rules, the answer's view
// and the error a phone gets when the assistant can't answer.
func TestSendToAssistant(t *testing.T) {
	var req AssistantRequest
	if err := decodeStrictly(readFixture(t, "assistant_request.json"), &req); err != nil {
		t.Fatal(err)
	}
	if name, fe := req.Validate(); fe != nil || name != "Jan" {
		t.Fatalf("fixture first name %q %v", name, fe)
	}
	for body, want := range map[string]string{
		`{}`:                           "",
		`{"first_name": null}`:         "",
		`{"first_name": ""}`:           "",
		`{"first_name": "  \t "}`:      "",
		`{"first_name": "  Jan  "}`:    "Jan",
		`{"first_name": "Anne-Marie"}`: "Anne-Marie",
		`{"first_name": "` + strings.Repeat("é", MaxAssistantFirstNameRunes) + `"}`:   strings.Repeat("é", MaxAssistantFirstNameRunes),
		`{"first_name": " ` + strings.Repeat("a", MaxAssistantFirstNameRunes) + ` "}`: strings.Repeat("a", MaxAssistantFirstNameRunes),
	} {
		var r AssistantRequest
		if err := decodeStrictly([]byte(body), &r); err != nil {
			t.Errorf("%s: %v", body, err)
			continue
		}
		if name, fe := r.Validate(); fe != nil || name != want {
			t.Errorf("%s: got %q %v, want %q", body, name, fe, want)
		}
	}
	for _, body := range []string{
		`{"first_name": "` + strings.Repeat("é", MaxAssistantFirstNameRunes+1) + `"}`,
		`{"first_name": "Jan\nde Vries"}`,
		`{"first_name": "Jan\u0000"}`,
		`{"first_name": "Jan\u007f"}`,
	} {
		var r AssistantRequest
		if err := decodeStrictly([]byte(body), &r); err != nil {
			t.Errorf("%s: %v", body, err)
			continue
		}
		if _, fe := r.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != "first_name" {
			t.Errorf("%s: got %v, want invalid_field/first_name", body, fe)
		}
	}
	for _, body := range []string{`{"first_name": 5}`, `{"name": "Jan"}`, `[]`} {
		var r AssistantRequest
		if err := decodeStrictly([]byte(body), &r); err == nil {
			t.Errorf("%s decoded", body)
		}
	}
	// Without a name the request encodes as {}.
	if b, _ := json.Marshal(AssistantRequest{}); string(b) != `{}` {
		t.Errorf("empty request encodes as %s", b)
	}

	// The answer: still ringing, but no phone rings any more.
	var resp AssistantResponse
	if err := decodeStrictly(readFixture(t, "assistant_response.json"), &resp); err != nil {
		t.Fatal(err)
	}
	v := resp.Call
	if fe := v.Validate(); fe != nil || v.State != StateRinging || v.Device != DeviceAssistant || v.Assistant != nil ||
		v.Device.ShouldRing() || v.Direction != DirectionInbound || !WithAssistant(v.State, v.Device) || AssistantSendable(v.State, v.Device) {
		t.Fatalf("assistant_response fixture %+v %v", v, fe)
	}
	if strings.Contains(string(readFixture(t, "assistant_response.json")), "Jan") {
		t.Fatal("the first name shows in the call view")
	}
	ringing := readCallView(t, "call_inbound_ringing.json")
	screening := readCallView(t, "call_inbound_screening.json")
	assistant := readCallView(t, "call_inbound_assistant.json")
	if !AssistantSendable(ringing.State, ringing.Device) || WithAssistant(ringing.State, ringing.Device) {
		t.Fatal("a first ring can be sent to the assistant")
	}
	if AssistantSendable(screening.State, screening.Device) || !WithAssistant(screening.State, screening.Device) ||
		AssistantSendable(assistant.State, assistant.Device) || !WithAssistant(assistant.State, assistant.Device) {
		t.Fatal("a call the assistant has can't be sent to it again")
	}
	for _, s := range []CallState{StatePending, StateDialing, StateAnswering, StateConnected, StateEnded} {
		for _, d := range []DeviceCallState{DeviceRinging, DeviceAssistant, DeviceAnswered, DeviceDeclined} {
			if AssistantSendable(s, d) || WithAssistant(s, d) {
				t.Errorf("%s/%s counts as sendable or with the assistant", s, d)
			}
		}
	}
	for _, d := range []DeviceCallState{DeviceDeclined, DeviceAnsweredElsewhere, DeviceCleared, DeviceAnswered} {
		if AssistantSendable(StateRinging, d) {
			t.Errorf("a ringing call seen as %s can be sent to the assistant", d)
		}
	}
	// Device assistant without the assistant's part fits only the ringing
	// moment while the assistant connects.
	for _, s := range []CallState{StateAnswering, StateConnected, StateScreening} {
		x := v
		x.State = s
		if s == StateScreening {
			x.RingExpiresAt = ringing.RingExpiresAt
		}
		if fe := x.Validate(); fe == nil {
			t.Errorf("device assistant without the assistant accepted in %s", s)
		}
	}

	e := readErrorFixture(t, "error_assistant_unavailable.json")
	if e.Error.Code != ErrAssistantUnavailable || ErrAssistantUnavailable.HTTPStatus() != 503 || e.Error.Field != "" ||
		e.Error.Message == "" {
		t.Fatalf("assistant_unavailable fixture %+v", e)
	}
}

// TestPickup: the answer to a pickup, and the moves around it.
func TestPickup(t *testing.T) {
	var resp AnswerResponse
	if err := decodeStrictly(readFixture(t, "pickup_response.json"), &resp); err != nil {
		t.Fatal(err)
	}
	v := resp.Call
	if fe := v.Validate(); fe != nil || v.State != StateAnswering || v.Device != DeviceAnswered || v.OwnerDeviceID == "" ||
		v.Assistant == nil || v.Assistant.Screening != nil || v.AnsweredAt != nil || v.RingExpiresAt != nil || resp.Join == nil {
		t.Fatalf("pickup fixture %+v %v", resp, fe)
	}
	if _, ok := ParseJoinExtension(resp.Join.Extension); !ok {
		t.Fatalf("bad join extension %q", resp.Join.Extension)
	}
	if !resp.Join.ExpiresAt.After(v.Assistant.AnsweredAt) || resp.Join.ExpiresAt.Sub(v.Assistant.AnsweredAt) > AssistantMaxCallDuration+JoinTimeout {
		t.Fatalf("join expires at %s, the assistant answered at %s", resp.Join.ExpiresAt, v.Assistant.AnsweredAt)
	}
	for _, s := range AllCallStates {
		if Pickable(s) != (s == StateAssistant) {
			t.Errorf("Pickable(%s) = %v", s, Pickable(s))
		}
	}
	// assistant -> answering (a pickup), and back when the join fails.
	if !ValidTransition(DirectionInbound, StateAssistant, StateAnswering) || !ValidTransition(DirectionInbound, StateAnswering, StateAssistant) ||
		!ValidTransition(DirectionInbound, StateAnswering, StateConnected) {
		t.Fatal("pickup moves refused")
	}
	// The others see it answered elsewhere; once connected the winner's
	// view keeps the assistant's part.
	elsewhere := v
	elsewhere.Device = DeviceAnsweredElsewhere
	connected := v
	at := v.Assistant.AnsweredAt.Add(20 * time.Second)
	connected.State, connected.AnsweredAt = StateConnected, &at
	back := v
	back.State, back.Device, back.OwnerDeviceID = StateAssistant, DeviceAssistant, ""
	for name, x := range map[string]CallView{"elsewhere": elsewhere, "connected": connected, "back": back} {
		if fe := x.Validate(); fe != nil {
			t.Errorf("%s: %v", name, fe)
		}
	}
	if !LiveTranscriptReadable(v) || !LiveTranscriptReadable(connected) {
		t.Fatal("the live transcript is gone after a pickup")
	}
}

// TestLiveTranscript: the fixtures, the update rules the apps follow and
// the checks.
func TestLiveTranscript(t *testing.T) {
	var lt LiveTranscript
	if err := decodeStrictly(readFixture(t, "live_transcript_response.json"), &lt); err != nil {
		t.Fatal(err)
	}
	var ev LiveTranscriptEvent
	if err := decodeStrictly(readFixture(t, "live_transcript_event.json"), &ev); err != nil {
		t.Fatal(err)
	}
	if fe := lt.Validate(); fe != nil || len(lt.Segments) == 0 {
		t.Fatalf("live transcript fixture %v", fe)
	}
	if fe := ev.Validate(); fe != nil || ev.CallID != lt.CallID {
		t.Fatalf("live transcript event fixture %v", fe)
	}
	// The event follows the response: it grows the last segment (not
	// final yet) and adds the next one. A final segment never changes.
	merged := lt
	merged.Segments = append([]LiveSegment(nil), lt.Segments...)
	for _, s := range ev.Segments {
		switch {
		case s.Index < len(merged.Segments):
			old := merged.Segments[s.Index]
			if old.Final {
				t.Errorf("the event changes final segment %d", s.Index)
			}
			if !strings.HasPrefix(s.Text, old.Text) || s.Speaker != old.Speaker || s.StartMS != old.StartMS {
				t.Errorf("segment %d changes other than by growing: %+v -> %+v", s.Index, old, s)
			}
			merged.Segments[s.Index] = s
		case s.Index == len(merged.Segments):
			merged.Segments = append(merged.Segments, s)
		default:
			t.Errorf("the event leaves a gap at %d", s.Index)
		}
	}
	if fe := merged.Validate(); fe != nil || len(merged.Segments) <= len(lt.Segments) {
		t.Fatalf("response plus event: %v", fe)
	}
	// Only the assistant and the caller speak.
	for _, s := range merged.Segments {
		if s.Speaker == SpeakerOwner {
			t.Fatal("owner in a live transcript")
		}
	}

	empty := LiveTranscript{CallID: lt.CallID, Segments: []LiveSegment{}}
	if fe := empty.Validate(); fe != nil {
		t.Fatalf("empty live transcript refused: %v", fe)
	}
	if b, _ := json.Marshal(empty); !strings.Contains(string(b), `"segments":[]`) {
		t.Fatalf("empty live transcript encodes as %s", b)
	}
	seg := lt.Segments[0]
	cases := []struct {
		name   string
		mutate func(*LiveTranscript)
		field  string
	}{
		{"no call id", func(x *LiveTranscript) { x.CallID = "" }, "call_id"},
		{"null segments", func(x *LiveTranscript) { x.Segments = nil }, "segments"},
		{"a gap", func(x *LiveTranscript) { x.Segments[1].Index = 2 }, "segments[1].index"},
		{"not from 0", func(x *LiveTranscript) { x.Segments[0].Index = 1 }, "segments[0].index"},
		{"negative index", func(x *LiveTranscript) { x.Segments[0].Index = -1 }, "segments[0].index"},
		{"back in time", func(x *LiveTranscript) { x.Segments[1].StartMS = x.Segments[0].StartMS - 1 }, "segments[1].start_ms"},
		{"negative time", func(x *LiveTranscript) { x.Segments[0].StartMS = -1 }, "segments[0].start_ms"},
		{"past two hours", func(x *LiveTranscript) {
			x.Segments[0].StartMS, x.Segments[1].StartMS = MaxTranscriptOffsetMS, MaxTranscriptOffsetMS+1
		}, "segments[1].start_ms"},
		{"owner", func(x *LiveTranscript) { x.Segments[0].Speaker = SpeakerOwner }, "segments[0].speaker"},
		{"no speaker", func(x *LiveTranscript) { x.Segments[0].Speaker = "" }, "segments[0].speaker"},
		{"blank text", func(x *LiveTranscript) { x.Segments[1].Text = "  " }, "segments[1].text"},
		{"two lines", func(x *LiveTranscript) { x.Segments[1].Text = "a\nb" }, "segments[1].text"},
		{"too long", func(x *LiveTranscript) {
			x.Segments[1].Text = strings.Repeat("a", MaxTranscriptSegmentTextRunes+1)
		}, "segments[1].text"},
	}
	for _, c := range cases {
		x := lt
		x.Segments = append([]LiveSegment(nil), lt.Segments...)
		c.mutate(&x)
		if fe := x.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}
	for name, segs := range map[string][]LiveSegment{
		"none":            {},
		"null":            nil,
		"same index":      {ev.Segments[0], ev.Segments[0]},
		"falling indexes": {ev.Segments[1], ev.Segments[0]},
		"a bad segment":   {{Index: 0, Speaker: SpeakerOwner, Text: "x"}},
	} {
		if fe := (LiveTranscriptEvent{CallID: ev.CallID, Segments: segs}).Validate(); fe == nil {
			t.Errorf("event with %s accepted", name)
		}
	}
	// An event may skip indexes that didn't change, and start anywhere.
	if fe := (LiveTranscriptEvent{CallID: ev.CallID, Segments: []LiveSegment{seg, ev.Segments[1]}}).Validate(); fe != nil {
		t.Errorf("event with unchanged indexes left out refused: %v", fe)
	}

	// Who can read it: active calls the assistant answered.
	assistant := readCallView(t, "call_inbound_assistant.json")
	screening := readCallView(t, "call_inbound_screening.json")
	ringing := readCallView(t, "call_inbound_ringing.json")
	if !LiveTranscriptReadable(assistant) || !LiveTranscriptReadable(screening) || LiveTranscriptReadable(ringing) {
		t.Fatal("live transcript readable in the wrong calls")
	}
	ended := assistant
	end := assistant.CreatedAt.Add(time.Minute)
	ended.State, ended.EndReason, ended.EndedAt = StateEnded, EndAssistant, &end
	if LiveTranscriptReadable(ended) {
		t.Fatal("live transcript readable after the call ended")
	}
	if LiveTranscriptEventInterval != 250*time.Millisecond {
		t.Fatal("live_transcript events come at most every 250 ms")
	}
	found := false
	for _, e := range AllEventTypes {
		found = found || e == EventLiveTranscript
	}
	if !found || EventLiveTranscript != "live_transcript" {
		t.Fatal("live_transcript is no event type")
	}
}

// TestAssistantAnsweredPush: the push that tells the phones the assistant
// answers a call, in both encodings.
func TestAssistantAnsweredPush(t *testing.T) {
	var data map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_assistant_answered.json"), &data); err != nil {
		t.Fatal(err)
	}
	fcm, err := ParseFCMData(data)
	if err != nil || fcm.Kind != PushAssistantAnswering || PushAssistantAnswering != "assistant.answered" {
		t.Fatalf("FCM fixture %+v %v", fcm, err)
	}
	sent := time.UnixMilli(fcm.SentAtMS)
	m := NewAssistantAnsweringPush(fcm.CallID, sent)
	if m != fcm {
		t.Fatalf("NewAssistantAnsweringPush %+v, fixture %+v", m, fcm)
	}
	if m.ExpiresAt != sent.Add(AssistantAnsweringPushTTL).Unix() || AssistantAnsweringPushTTL != 5*time.Minute {
		t.Fatal("assistant.answered must expire five minutes after sending")
	}
	if encoded, err := m.FCMData(); err != nil || !reflect.DeepEqual(encoded, data) {
		t.Fatalf("FCMData() = %v %v, fixture %v", encoded, err, data)
	}
	if !PushFCM.Supports(m.Kind) || PushAPNsVoIP.Supports(m.Kind) || !APNsAlertKind(m.Kind) {
		t.Fatal("assistant.answered goes over FCM and APNs alerts, never VoIP")
	}
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_assistant_answered.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m || alert.APS.ThreadID != APNsAlertThreadAssistant || alert.APS.Sound != APNsAlertSound ||
		alert.APS.Alert.Title != "The assistant is answering a call" || alert.APS.Alert.Body != "Open Link to follow it or pick up." {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Fatal("assistant.answered encoded as a VoIP push")
	}
	if m.EntityID() != string(m.CallID) || m.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] != string(m.CallID)+":assistant.answered" {
		t.Fatal("assistant.answered is one notice per call")
	}
	// Its own delivery, apart from the assistant.message of the same call.
	msg := NewAssistantMessagePush(m.CallID, sent)
	if m.DeliveryID(testDev1) == msg.DeliveryID(testDev1) || m.DeliveryID(testDev1) != NewAssistantAnsweringPush(m.CallID, sent.Add(time.Second)).DeliveryID(testDev1) {
		t.Fatal("assistant.answered delivery ids")
	}
	for name, mutate := range map[string]func(*PushMessage){
		"no call id":    func(m *PushMessage) { m.CallID = "" },
		"bad call id":   func(m *PushMessage) { m.CallID = "x" },
		"message id":    func(m *PushMessage) { m.MessageID = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f" },
		"reason":        func(m *PushMessage) { m.Reason = PushAssistantAnswered },
		"caller":        func(m *PushMessage) { m.Caller = "+31612345678" },
		"screened":      func(m *PushMessage) { m.Screened = true },
		"server change": func(m *PushMessage) { m.ServerChange = ServerChangeReceptionistOn },
	} {
		bad := m
		mutate(&bad)
		if bad.Validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

// TestCallTranscribe: the per-call transcribe value, its request and who
// may change it when.
func TestCallTranscribe(t *testing.T) {
	var req TranscribeRequest
	if err := decodeStrictly(readFixture(t, "transcribe_request.json"), &req); err != nil {
		t.Fatal(err)
	}
	if on, fe := req.Validate(); fe != nil || on {
		t.Fatalf("transcribe_request fixture %v %v", on, fe)
	}
	for body, want := range map[string]bool{`{"enabled": true}`: true, `{"enabled": false}`: false} {
		var r TranscribeRequest
		if err := decodeStrictly([]byte(body), &r); err != nil {
			t.Fatal(err)
		}
		if on, fe := r.Validate(); fe != nil || on != want {
			t.Errorf("%s: %v %v", body, on, fe)
		}
	}
	for _, body := range []string{`{}`, `{"enabled": null}`} {
		var r TranscribeRequest
		if err := decodeStrictly([]byte(body), &r); err != nil {
			t.Fatal(err)
		}
		if _, fe := r.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != "enabled" {
			t.Errorf("%s: got %v, want invalid_field/enabled", body, fe)
		}
	}
	for _, body := range []string{`{"enabled": "yes"}`, `{"enabled": 1}`, `{"enabled": true, "call": 1}`} {
		var r TranscribeRequest
		if err := decodeStrictly([]byte(body), &r); err == nil {
			t.Errorf("%s decoded", body)
		}
	}

	var resp TranscribeResponse
	if err := decodeStrictly(readFixture(t, "transcribe_response.json"), &resp); err != nil {
		t.Fatal(err)
	}
	if fe := resp.Call.Validate(); fe != nil || resp.Call.Transcribe || resp.Call.Direction != DirectionOutbound ||
		!TranscribeAllowed(resp.Call.Device) {
		t.Fatalf("transcribe_response fixture %+v %v", resp.Call, fe)
	}
	// transcribe is always sent, also when false.
	if b, _ := json.Marshal(resp.Call); !strings.Contains(string(b), `"transcribe":false`) {
		t.Fatalf("call view encodes as %s", b)
	}

	want := map[DeviceCallState]bool{
		DeviceRinging: true, DeviceAnswered: true, DeviceOriginator: true, DeviceAssistant: true,
		DeviceAnsweredElsewhere: false, DeviceDeclined: false, DeviceCleared: false,
	}
	for _, d := range AllDeviceCallStates {
		w, ok := want[d]
		if !ok {
			t.Errorf("no rule for device %s", d)
		}
		if TranscribeAllowed(d) != w {
			t.Errorf("TranscribeAllowed(%s) = %v", d, !w)
		}
	}

	for _, s := range AllCallStates {
		for _, current := range []bool{false, true} {
			for _, to := range []bool{false, true} {
				got := TranscribeRefusal(s, current, to)
				var w ErrorCode
				switch {
				case s == StateEnded:
					w = ErrCallEnded
				case s == StateConnected && current && !to:
					w = ErrTranscribeLocked
				}
				if got != w {
					t.Errorf("TranscribeRefusal(%s, %v, %v) = %q, want %q", s, current, to, got, w)
				}
			}
		}
	}
	e := readErrorFixture(t, "error_transcribe_locked.json")
	if e.Error.Code != ErrTranscribeLocked || ErrTranscribeLocked.HTTPStatus() != 409 || e.Error.Field != "" || e.Error.Message == "" {
		t.Fatalf("transcribe_locked fixture %+v", e)
	}
	// The call that the assistant answers on its own isn't recorded when
	// transcripts are off; every other fixture has them on.
	if readCallView(t, "call_inbound_assistant.json").Transcribe || !readCallView(t, "call_inbound_ringing.json").Transcribe {
		t.Fatal("fixture transcribe values")
	}
}

// TestReceptionistView: the read-only available, which the stored group
// and a PATCH never have.
func TestReceptionistView(t *testing.T) {
	r := Receptionist{Enabled: true, AnswerAfterS: 12, DuringQuietHours: false, Voice: DefaultReceptionistVoice}
	for _, available := range []bool{false, true} {
		v := NewReceptionistView(r, available)
		if v.Available != available || v.Stored() != r {
			t.Errorf("NewReceptionistView(%+v, %v) = %+v", r, available, v)
		}
	}
	b, _ := json.Marshal(NewReceptionistView(DefaultReceptionist(), false))
	if string(b) != `{"enabled":false,"answer_after_s":15,"during_quiet_hours":true,"voice":"cedar","available":false,"spam_to_assistant":true}` {
		t.Errorf("default view encodes as %s", b)
	}
	// The stored group has no available, and a PATCH that sends it is a
	// 400.
	if b, _ := json.Marshal(r); strings.Contains(string(b), "available") {
		t.Errorf("stored group encodes as %s", b)
	}
	for _, body := range []string{
		`{"version": 3, "receptionist": {"available": true}}`,
		`{"version": 3, "receptionist": {"enabled": true, "available": false}}`,
	} {
		var p PatchSettingsRequest
		if err := decodeStrictly([]byte(body), &p); err == nil {
			t.Errorf("%s decoded", body)
		}
	}
	// NewSettingsResponse leaves it to the service: false until it says
	// otherwise.
	if NewSettingsResponse(1, Settings{Receptionist: r}, time.Now()).Receptionist.Available {
		t.Error("NewSettingsResponse claims the assistant is available")
	}
}
