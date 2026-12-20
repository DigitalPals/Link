package contract

import (
	"bytes"
	"encoding/json"
	"testing"
)

func ringPtr(n int) *int { return &n }

func TestRingRequest(t *testing.T) {
	for _, tc := range []struct {
		body string
		sent int
		bad  bool
	}{
		{`{}`, 0, false},
		{`{"ring": null}`, 0, false},
		{`{"ring": 1}`, 1, false},
		{`{"ring": 2}`, 2, false},
		{`{"ring": 0}`, 0, true},
		{`{"ring": -1}`, 0, true},
	} {
		var r RingRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(tc.body)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&r); err != nil {
			t.Fatalf("%s: %v", tc.body, err)
		}
		fe := r.Validate()
		if tc.bad {
			if fe == nil || fe.Code != ErrInvalidField || fe.Field != RingField {
				t.Errorf("%s: want invalid_field ring, got %v", tc.body, fe)
			}
			continue
		}
		if fe != nil || r.SentRing() != tc.sent {
			t.Errorf("%s: ring %d, %v; want %d", tc.body, r.SentRing(), fe, tc.sent)
		}
	}
	// A ring is a whole number, and the body has nothing else.
	for _, body := range []string{`{"ring": "1"}`, `{"ring": 1.5}`, `{"ring": 1, "first_name": "Jan"}`} {
		var r RingRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(body)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&r); err == nil {
			t.Errorf("%s decoded strictly", body)
		}
	}
}

func TestAssistantRequestRing(t *testing.T) {
	name, fe := AssistantRequest{FirstName: " Jan ", Ring: ringPtr(1)}.Validate()
	if fe != nil || name != "Jan" {
		t.Fatalf("name %q, %v", name, fe)
	}
	if r := (AssistantRequest{Ring: ringPtr(2)}); r.SentRing() != 2 || (AssistantRequest{}).SentRing() != 0 {
		t.Fatal("SentRing")
	}
	if _, fe := (AssistantRequest{FirstName: "Jan", Ring: ringPtr(0)}).Validate(); fe == nil || fe.Field != RingField {
		t.Fatalf("ring 0: %v", fe)
	}
}

func TestRingStale(t *testing.T) {
	for _, tc := range []struct {
		current, sent int
		stale         bool
	}{
		{1, 0, false}, // no ring: as before rings
		{2, 0, false},
		{1, 1, false},
		{2, 2, false},
		{2, 1, true}, // a late request from the first ring during the put-through
		{1, 2, true},
		{0, 1, true}, // an outbound call has no ring
	} {
		if got := RingStale(tc.current, tc.sent); got != tc.stale {
			t.Errorf("RingStale(%d, %d) = %v", tc.current, tc.sent, got)
		}
	}
}

func TestCallViewRing(t *testing.T) {
	ringing := readCallView(t, "call_inbound_ringing_ring.json")
	screening := readCallView(t, "call_inbound_screening_ring.json")
	if ringing.Ring != FirstRing || screening.Ring != FirstRing+1 {
		t.Fatalf("fixture rings %d and %d", ringing.Ring, screening.Ring)
	}
	// The fixtures without ring are what a server before rings sends.
	for _, name := range []string{"call_inbound_ringing.json", "call_inbound_screening.json"} {
		if v := readCallView(t, name); v.Ring != 0 || v.Validate() != nil {
			t.Errorf("%s: ring %d, %v", name, v.Ring, v.Validate())
		}
	}
	bad := func(what string, v CallView) {
		t.Helper()
		if fe := v.Validate(); fe == nil || fe.Field != RingField {
			t.Errorf("%s: want invalid_field ring, got %v", what, fe)
		}
	}
	v := ringing
	v.Ring = 2
	bad("ringing on a later ring", v)
	v.Ring = -1
	bad("negative", v)
	v = screening
	v.Ring = FirstRing
	bad("screening on the first ring", v)
	// Back with the assistant after the put-through: the ring stays.
	v = readCallView(t, "call_inbound_assistant.json")
	v.Ring = 2
	if fe := v.Validate(); fe != nil {
		t.Errorf("assistant after a put-through: %v", fe)
	}
	// Outbound calls have no ring.
	var out PlaceCallResponse
	if err := decodeStrictly(readFixture(t, "place_call_response.json"), &out); err != nil {
		t.Fatal(err)
	}
	out.Call.Ring = FirstRing
	bad("outbound", out.Call)
}

func TestPushRing(t *testing.T) {
	first := NewIncomingPush(testCall, testNow.Add(RingTimeout), testNow)
	screened := NewScreenedPush(testCall, FirstRing+1, testNow.Add(PutThroughRingTimeout), testNow)
	if first.Ring != FirstRing || screened.Ring != FirstRing+1 || first.Validate() != nil || screened.Validate() != nil {
		t.Fatalf("rings %+v %+v", first, screened)
	}
	// The ring never changes the delivery id: the screened ring is told
	// apart by screened, as before rings.
	old := first
	old.Ring = 0
	if old.Validate() != nil || old.DeliveryID(testDev1) != first.DeliveryID(testDev1) {
		t.Fatal("a push without ring is valid, with the same delivery id")
	}
	for what, m := range map[string]PushMessage{
		"first ring numbered as a later one":  func() PushMessage { m := first; m.Ring = 2; return m }(),
		"screened ring numbered as the first": func() PushMessage { m := screened; m.Ring = FirstRing; return m }(),
		"negative":                            func() PushMessage { m := first; m.Ring = -1; return m }(),
		"assistant.message with a ring":       func() PushMessage { m := NewAssistantMessagePush(testCall, testNow); m.Ring = 1; return m }(),
		"first ring's end as a later one":     func() PushMessage { m := NewEndedPush(testCall, PushAnsweredElsewhere, testNow); m.Ring = 2; return m }(),
		"screened end as the first ring's": func() PushMessage {
			m := NewScreenedEndedPush(testCall, FirstRing+1, PushAnsweredElsewhere, testNow)
			m.Ring = FirstRing
			return m
		}(),
	} {
		if m.Validate() == nil {
			t.Errorf("%s: valid", what)
		}
	}
	d, err := screened.FCMData()
	if err != nil || d["ring"] != "2" {
		t.Fatalf("FCM ring %q, %v", d["ring"], err)
	}
	for _, bad := range []string{"", "0", "-1", "01", "+2", "2.0", "x"} {
		dd := map[string]string{}
		for k, v := range d {
			dd[k] = v
		}
		dd["ring"] = bad
		if _, err := ParseFCMData(dd); err == nil {
			t.Errorf("FCM ring %q accepted", bad)
		}
	}
	// call.ended carries the ring it ends, in FCM data too.
	firstEnd := NewEndedPush(testCall, PushAssistantAnswered, testNow)
	screenedEnd := NewScreenedEndedPush(testCall, FirstRing+1, PushAssistantAnswered, testNow)
	if firstEnd.Ring != FirstRing || screenedEnd.Ring != FirstRing+1 || firstEnd.Validate() != nil || screenedEnd.Validate() != nil {
		t.Fatalf("ended rings %+v %+v", firstEnd, screenedEnd)
	}
	if d, err := screenedEnd.FCMData(); err != nil || d["ring"] != "2" {
		t.Fatalf("FCM ended ring %v, %v", d, err)
	} else if back, err := ParseFCMData(d); err != nil || back != screenedEnd {
		t.Fatalf("FCM ended round trip %+v, %v", back, err)
	}
	// The alert pushes never carry it.
	if b, err := NewAssistantAnsweringPush(testCall, testNow).APNsAlertPayload(); err != nil || bytes.Contains(b, []byte(`"ring"`)) {
		t.Fatalf("alert push %s, %v", b, err)
	}
}
