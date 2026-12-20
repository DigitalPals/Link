package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"reflect"
	"testing"
	"time"
)

// TestSpamLabelRules runs testdata/spam_label_rules.json through
// SpamLabelAction.
func TestSpamLabelRules(t *testing.T) {
	b, err := os.ReadFile("testdata/spam_label_rules.json")
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string `json:"description"`
		Cases       []struct {
			About           string     `json:"about"`
			Direction       Direction  `json:"direction"`
			State           CallState  `json:"state"`
			Sending         bool       `json:"sending"`
			EndedAgoS       *int       `json:"ended_ago_s"`
			SpamToAssistant bool       `json:"spam_to_assistant"`
			Available       bool       `json:"available"`
			Action          SpamAction `json:"action"`
		} `json:"cases"`
	}
	if err := dec.Decode(&file); err != nil || file.Description == "" {
		t.Fatalf("spam_label_rules.json: %v", err)
	}
	actions := map[SpamAction]bool{}
	states := map[CallState]bool{}
	seen := map[string]bool{}
	for _, v := range file.Cases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if !containsValue(AllSpamActions, v.Action) || !containsValue(AllDirections, v.Direction) || !containsValue(AllCallStates, v.State) {
			t.Errorf("%s: unknown action, direction or state", v.About)
		}
		if (v.State == StateEnded) != (v.EndedAgoS != nil) || (v.Sending && v.State != StateRinging) {
			t.Errorf("%s: ended_ago_s exactly for an ended call, sending only while ringing", v.About)
		}
		c := SpamLabelCall{Direction: v.Direction, State: v.State, Sending: v.Sending, SpamToAssistant: v.SpamToAssistant, Available: v.Available}
		if v.EndedAgoS != nil {
			c.EndedAgo = time.Duration(*v.EndedAgoS) * time.Second
		}
		if got := SpamLabelAction(c); got != v.Action {
			t.Errorf("%s: SpamLabelAction = %s, want %s", v.About, got, v.Action)
		}
		actions[v.Action] = true
		if v.Direction == DirectionInbound {
			states[v.State] = true
		}
	}
	for _, a := range AllSpamActions {
		if !actions[a] {
			t.Errorf("no vector gives %s", a)
		}
	}
	for _, s := range AllCallStates {
		if s.Active() && s != StatePending && s != StateDialing && !states[s] {
			t.Errorf("no inbound vector in state %s", s)
		}
	}
	if SpamLabelLateWindow != time.Minute || !DefaultSpamToAssistant {
		t.Error("a label marks history up to 60 s after the end; the setting is on by default")
	}
	if SpamLabelEarlyWindow != 15*time.Second {
		t.Error("a label before its call is kept 15 s (docs 4.19)")
	}
}

// TestSuspectedSpamViews: the fixtures of a labelled call, and that only an
// inbound call or entry carries the label.
func TestSuspectedSpamViews(t *testing.T) {
	views := map[string]CallView{}
	for _, name := range []string{"call_inbound_spam_ringing.json", "call_inbound_spam_sent.json", "call_inbound_spam_assistant.json"} {
		var v CallView
		if err := json.Unmarshal(readFixture(t, name), &v); err != nil {
			t.Fatal(err)
		}
		if !v.SuspectedSpam || v.Validate() != nil {
			t.Fatalf("%s: not a valid labelled call", name)
		}
		views[name] = v
	}
	// Link sent it: still ringing while the assistant connects, no phone
	// rings, no phone sent it, and the label came in the same change.
	sent := views["call_inbound_spam_sent.json"]
	if sent.State != StateRinging || sent.Device != DeviceAssistant || sent.Assistant != nil || sent.OwnerDeviceID != "" {
		t.Fatalf("sent view %+v", sent)
	}
	ringing := views["call_inbound_spam_ringing.json"]
	if ringing.State != StateRinging || ringing.Device != DeviceRinging || ringing.CallID != sent.CallID || ringing.Version != sent.Version {
		t.Fatalf("ringing view %+v", ringing)
	}
	if a := views["call_inbound_spam_assistant.json"]; a.State != StateAssistant || a.Assistant == nil || a.Version != sent.Version+1 {
		t.Fatalf("assistant view %+v", a)
	}
	// Absent when false: the round trip test refuses a fixture with false.
	plain := sent
	plain.SuspectedSpam = false
	if b, _ := json.Marshal(plain); bytes.Contains(b, []byte("suspected_spam")) {
		t.Fatal("suspected_spam false is sent")
	}
	out := CallView{CallID: sent.CallID, Version: 1, Direction: DirectionOutbound, State: StatePending, Device: DeviceOriginator,
		Remote: sent.Remote, OwnerDeviceID: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", CreatedAt: sent.CreatedAt, SuspectedSpam: true}
	if fe := out.Validate(); fe == nil || fe.Field != "suspected_spam" {
		t.Fatalf("an outbound call with the label: %v", fe)
	}
	out.SuspectedSpam = false
	if fe := out.Validate(); fe != nil {
		t.Fatalf("the outbound view itself: %v", fe)
	}

	var history HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response_spam.json"), &history); err != nil {
		t.Fatal(err)
	}
	if len(history.Entries) != 2 || history.Entries[0].Outcome != OutcomeAssistant || history.Entries[1].Outcome != OutcomeMissed {
		t.Fatalf("history fixture %+v", history.Entries)
	}
	for _, e := range history.Entries {
		if !e.SuspectedSpam || e.Validate() != nil {
			t.Fatalf("entry %s: not a valid labelled entry", e.CallID)
		}
	}
	e := history.Entries[0]
	e.Direction, e.Outcome, e.Device, e.Assistant, e.Transcript = DirectionOutbound, OutcomeNotConnected, DeviceOriginator, nil, ""
	e.EndReason, e.HandledBy = EndCancelled, &HandledBy{DeviceID: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", Name: "Galaxy Z Fold8"}
	if fe := e.Validate(); fe == nil || fe.Field != "suspected_spam" {
		t.Fatalf("an outbound entry with the label: %v", fe)
	}
	// Folding ignores the label: it is no reason to start a new row.
	a, b := history.Entries[1], history.Entries[1]
	a.CallID, a.StartedAt = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", a.StartedAt.Add(time.Minute)
	b.SuspectedSpam = false
	if rows := FoldHistory([]HistoryEntry{a, b}, time.UTC); len(rows) != 1 {
		t.Fatalf("a label broke a fold: %v", rows)
	}
}

// TestSuspectedSpamAnsweredPush: the assistant.answered push of a labelled
// call, in both encodings, and that no other push carries the flag.
func TestSuspectedSpamAnsweredPush(t *testing.T) {
	var data map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_assistant_answered_spam.json"), &data); err != nil {
		t.Fatal(err)
	}
	fcm, err := ParseFCMData(data)
	if err != nil || fcm.Kind != PushAssistantAnswering || !fcm.SuspectedSpam {
		t.Fatalf("FCM fixture %+v %v", fcm, err)
	}
	sent := time.UnixMilli(fcm.SentAtMS)
	m := NewSuspectedSpamAnsweringPush(fcm.CallID, sent)
	if m != fcm {
		t.Fatalf("NewSuspectedSpamAnsweringPush %+v, fixture %+v", m, fcm)
	}
	if encoded, err := m.FCMData(); err != nil || !reflect.DeepEqual(encoded, data) || data["suspected_spam"] != "1" {
		t.Fatalf("FCMData() = %v %v, fixture %v", encoded, err, data)
	}
	b, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != string(mustCompactAlert(t, readFixture(t, "push_apns_assistant_answered_spam.json"))) {
		t.Fatalf("APNs alert payload %s differs from fixture", b)
	}
	alert, err := ParseAPNsAlertPayload(b)
	if err != nil || alert.PushMessage != m || alert.APS.ThreadID != APNsAlertThreadAssistant || alert.APS.Sound != APNsAlertSound ||
		alert.APS.Alert.Title != "Suspected spam call" ||
		alert.APS.Alert.Body != "The assistant is answering it. Open Link to follow it or pick up." {
		t.Fatalf("APNs alert round trip: %+v %v", alert, err)
	}
	// Still one assistant.answered per call and phone, with or without the flag.
	plain := NewAssistantAnsweringPush(m.CallID, sent)
	if m.DeliveryID(testDev1) != plain.DeliveryID(testDev1) || m.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] !=
		plain.APNsAlertHeaders(testDev1, "x")["apns-collapse-id"] || m.ExpiresAt != plain.ExpiresAt {
		t.Fatal("the flag changed the push's identity or lifetime")
	}
	if p, _ := plain.FCMData(); p["suspected_spam"] != "" {
		t.Fatal("a plain assistant.answered carries suspected_spam")
	}
	// No other kind carries it, and FCM accepts only "1".
	for _, other := range []PushMessage{
		NewIncomingPush(m.CallID, sent.Add(time.Minute), sent), NewEndedPush(m.CallID, PushAssistantAnswered, sent),
		NewAssistantMessagePush(m.CallID, sent), NewServerChangedPush(ServerChangeReceptionistOn, sent),
	} {
		other.SuspectedSpam = true
		if other.Validate() == nil {
			t.Errorf("%s with suspected_spam accepted", other.Kind)
		}
	}
	for _, v := range []string{"0", "true", ""} {
		bad := map[string]string{}
		for k, x := range data {
			bad[k] = x
		}
		bad["suspected_spam"] = v
		if _, err := ParseFCMData(bad); err == nil {
			t.Errorf("suspected_spam %q accepted", v)
		}
	}
}

// TestSpamToAssistantSetting: on by default, also for a group stored
// before the field existed, and strictly a bool in a PATCH.
func TestSpamToAssistantSetting(t *testing.T) {
	if !DefaultReceptionist().SpamToAssistant || !DefaultSettings().Receptionist.SpamToAssistant {
		t.Fatal("suspected spam goes to the assistant by default")
	}
	for raw, want := range map[string]bool{
		`{"enabled":true,"answer_after_s":12,"during_quiet_hours":false}`:                           true,
		`{"enabled":true,"answer_after_s":12,"during_quiet_hours":false,"spam_to_assistant":false}`: false,
		`{"enabled":false,"answer_after_s":15,"during_quiet_hours":true,"spam_to_assistant":true}`:  true,
	} {
		var r Receptionist
		if err := json.Unmarshal([]byte(raw), &r); err != nil || r.SpamToAssistant != want {
			t.Errorf("%s loads as %+v (%v)", raw, r, err)
		}
	}
	// A stored group, its view and back keep it, and the view sends it last.
	r := Receptionist{Enabled: true, AnswerAfterS: 12, SpamToAssistant: false}
	v := NewReceptionistView(r, true)
	if v.Stored() != r {
		t.Fatalf("view %+v of %+v", v, r)
	}
	if b, _ := json.Marshal(v); !bytes.HasSuffix(b, []byte(`"available":true,"spam_to_assistant":false}`)) {
		t.Fatalf("view encodes as %s", b)
	}
	for _, body := range []string{`{"spam_to_assistant":"false"}`, `{"spam_to_assistant":0}`} {
		var p ReceptionistPatch
		if json.Unmarshal([]byte(body), &p) == nil {
			t.Errorf("%s decoded", body)
		}
	}
}
