package contract

import (
	"encoding/json"
	"net/url"
	"os"
	"testing"
	"time"
)

func TestSMSBodyRulesVectors(t *testing.T) {
	raw, err := os.ReadFile("testdata/sms_body_rules.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors []struct {
		In    string `json:"in"`
		Want  string `json:"want"`
		Error string `json:"error"`
	}
	if err := json.Unmarshal(raw, &vectors); err != nil {
		t.Fatal(err)
	}
	for i, tc := range vectors {
		got, fe := ValidateSMSBody(tc.In)
		if tc.Error == "" {
			if fe != nil {
				t.Errorf("[%d] ValidateSMSBody(%q) unexpected error %v", i, tc.In, fe)
			}
			if got != tc.Want {
				t.Errorf("[%d] ValidateSMSBody(%q) = %q, want %q", i, tc.In, got, tc.Want)
			}
		} else {
			if fe == nil {
				t.Errorf("[%d] ValidateSMSBody(%q) succeeded (%q), want error %s", i, tc.In, got, tc.Error)
			} else if string(fe.Code) != tc.Error || fe.Field != "body" {
				t.Errorf("[%d] ValidateSMSBody(%q) err = (%s, %s), want (%s, body)", i, tc.In, fe.Code, fe.Field, tc.Error)
			}
		}
	}
}

func TestNormalizeInboundPeerAndRedactPeer(t *testing.T) {
	cases := []struct {
		raw      string
		norm     string
		redacted string
	}{
		{"0612345678", "+31612345678", "+31*******78"},
		{"+31 6 1234 5678", "+31612345678", "+31*******78"},
		{"0031 20 123 4567", "+31201234567", "+31*******67"},
		{"+44 20 7946 0958", "+442079460958", "+44********58"},
		{"Odido", "Odido", "O***o"},
		{"ING", "ING", "***"},
		{"DigiD", "DigiD", "D***D"},
		{"", "(unknown)", "(*******)"},
	}
	for _, tc := range cases {
		norm := NormalizeInboundPeer(tc.raw)
		if norm != tc.norm {
			t.Errorf("NormalizeInboundPeer(%q) = %q, want %q", tc.raw, norm, tc.norm)
		}
		red := RedactPeer(norm)
		if red != tc.redacted {
			t.Errorf("RedactPeer(%q) = %q, want %q", norm, red, tc.redacted)
		}
	}
}

func TestSMSCursorAndQuery(t *testing.T) {
	id1 := MessageID("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d")
	id2 := MessageID("b1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d")
	t1 := time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)
	t2 := time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)

	if !SMSNewer(t2, id1, t1, id2) {
		t.Fatal("newer timestamp must sort first")
	}
	if !SMSNewer(t1, id2, t1, id1) {
		t.Fatal("same timestamp must tie-break by larger message_id")
	}

	cur := SMSCursor{CreatedAt: t2, MessageID: id1}
	encoded := cur.String()
	parsed, ok := ParseSMSCursor(encoded)
	if !ok || parsed.MessageID != id1 || !parsed.CreatedAt.Equal(t2) {
		t.Fatalf("ParseSMSCursor(%q) = %+v, %v", encoded, parsed, ok)
	}
	if !parsed.After(t1, id2) || parsed.After(t2, id1) {
		t.Fatal("cursor After semantics broken")
	}

	q, fe := ParseSMSQuery(url.Values{"limit": {"25"}, "before": {encoded}})
	if fe != nil || q.Limit != 25 || q.Before == nil {
		t.Fatalf("ParseSMSQuery valid: q=%+v fe=%v", q, fe)
	}
	if _, fe := ParseSMSQuery(url.Values{"limit": {"0"}}); fe == nil || fe.Field != "limit" {
		t.Fatalf("expected invalid limit, got %v", fe)
	}
	if _, fe := ParseSMSQuery(url.Values{"before": {"bad"}}); fe == nil || fe.Field != "before" {
		t.Fatalf("expected invalid before, got %v", fe)
	}
	if _, fe := ParseSMSQuery(url.Values{"foo": {"bar"}}); fe == nil || fe.Code != ErrBadRequest {
		t.Fatalf("expected bad_request for unknown param, got %v", fe)
	}
}

func TestSMSReceivedPushNeverUsesAPNsVoIPAndCarriesNoBody(t *testing.T) {
	msgID := MessageID("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d")
	now := time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)
	p := NewSMSReceivedPush(msgID, now)

	if err := p.Validate(); err != nil {
		t.Fatalf("Validate sms.received: %v", err)
	}
	if PushAPNsVoIP.Supports(PushSMSReceived) {
		t.Fatal("APNs VoIP must NEVER support sms.received")
	}
	if _, err := p.APNsPayload(); err == nil {
		t.Fatal("APNsPayload must reject sms.received")
	}
	if !PushFCM.Supports(PushSMSReceived) {
		t.Fatal("FCM must support sms.received")
	}

	data, err := p.FCMData()
	if err != nil {
		t.Fatalf("FCMData: %v", err)
	}
	if data["kind"] != string(PushSMSReceived) || data["message_id"] != string(msgID) {
		t.Fatalf("unexpected FCM data: %v", data)
	}
	for _, forbidden := range []string{"body", "text", "peer", "number", "sender", "call_id", "reason"} {
		if _, exists := data[forbidden]; exists {
			t.Fatalf("sms.received push must not contain field %q: %v", forbidden, data)
		}
	}
	round, err := ParseFCMData(data)
	if err != nil || round != p {
		t.Fatalf("ParseFCMData round-trip: %+v (%v), want %+v", round, err, p)
	}
}

// A voice destination must also be a full number to accept a text.
func TestSMSRequiresFullNumber(t *testing.T) {
	for _, v := range loadOutboundVectors(t) {
		want, code := v.Want, v.Error
		if want == OdidoVoicemail {
			want, code = "", ErrNumberNotAllowed
		}
		got, _, fe := (SendSMSRequest{To: v.In, Body: "test"}).Validate()
		if got != want || (fe == nil) != (code == "") || (fe != nil && (fe.Code != code || fe.Field != "to")) {
			t.Errorf("text to %q: got %q, %v; want %q, %q", v.In, got, fe, want, code)
		}
	}
}
