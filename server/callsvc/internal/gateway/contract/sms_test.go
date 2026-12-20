package contract

import (
	"bytes"
	"encoding/csv"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/sms"
)

func smsRows(t *testing.T, name string) [][]string {
	t.Helper()
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "sms-"+name+".csv"))).ReadAll()
	if err != nil || len(rows) < 2 {
		t.Fatal("invalid SMS cases")
	}
	return rows[1:]
}

func TestSMSWire(t *testing.T) {
	out := message[SMSCommand](t, "sms-command")
	in := message[SMSIncoming](t, "sms-incoming")
	result := message[SMSResult](t, "sms-result")
	binding := message[Poll](t, "poll").Binding
	body := EncodeSMSData(strings.Repeat("Groet 🌍\n東京 <&> e\u0301\u2028", 4))
	if out.Binding != binding || in.Binding != binding || out.ID == in.ID ||
		out.To != EncodeSMSData("+31612345678") || in.Sender != EncodeSMSData("Link") ||
		in.Body != body || out.Body != body || in.Received != 2000000000123 ||
		!result.Advances(binding, out.ID, nil) {
		t.Fatal("SMS fixture mismatch")
	}

	raw := string(fixture(t, "sms-command.json"))
	for _, bad := range []string{
		"{}", raw + raw, strings.Replace(raw, string(out.ID), string(binding), 1),
		strings.Replace(raw, "{", `{"id":"extra",`, 1),
		strings.Replace(raw, "}", `,"subscription":1}`, 1),
		strings.Replace(raw, "body", "Body", 1),
		strings.Replace(raw, string(body), "_w", 1), // invalid UTF-8
		strings.Replace(raw, string(body), "YR", 1), // noncanonical bits
		strings.Replace(raw, string(body), string(body)+"=", 1),
		strings.Replace(raw, string(body), "", 1),
	} {
		if got, err := Decode[SMSCommand]([]byte(bad)); err != ErrInvalid || got != (SMSCommand{}) {
			t.Fatal("accepted malformed command")
		}
	}
	for _, to := range []string{"1233", "112", "+31900123456", "0612345678", "+31612345678\n"} {
		out.To = EncodeSMSData(to)
		if out.Valid() {
			t.Fatal("unsafe recipient")
		}
	}
	in.Body = EncodeSMSData(strings.Repeat("a", MaxSMSTextBytes))
	encoded, err := Encode(in)
	if err != nil || len(encoded) <= MaxBytes || len(encoded) > MaxSMSBytes {
		t.Fatal("multipart limit")
	}
	if got, err := Decode[SMSIncoming](encoded); err != nil || got != in {
		t.Fatal("large message damaged")
	}
	in.Body = EncodeSMSData(strings.Repeat("a", MaxSMSTextBytes+1))
	if _, err := Encode(in); err != ErrInvalid {
		t.Fatal("oversize body")
	}
}

func TestSMSJournalDecisions(t *testing.T) {
	out := message[SMSCommand](t, "sms-command")
	in := message[SMSIncoming](t, "sms-incoming")
	for _, r := range smsRows(t, "dispatch") {
		binding := out.Binding
		if r[1] == "old" {
			binding = message[Challenge](t, "challenge").Nonce
		}
		var prevOut *SMSCommand
		var prevIn *SMSIncoming
		if r[3] != "none" {
			saved := message[SMSCommand](t, "sms-command")
			received := message[SMSIncoming](t, "sms-incoming")
			if r[3] == "changed" {
				saved.Body = EncodeSMSData("different")
				received.Received++
			}
			prevOut, prevIn = &saved, &received
		}
		for _, calls := range []bool{false, true} {
			routes := Routes{Calls: calls, SMS: r[2] == "true"}
			want := SMSDecision(r[4])
			if out.Decide(binding, routes, prevOut) != want || in.Decide(binding, routes, prevIn) != want {
				t.Error(r[0])
			}
		}
	}
	// A second receipt with its own ID is distinct, even at the same instant.
	in.ID = message[Challenge](t, "challenge").Nonce
	if in.Decide(in.Binding, Routes{SMS: true}, nil) != SMSReserve {
		t.Fatal("distinct receipt suppressed")
	}
}

func TestSMSReconciliation(t *testing.T) {
	sent := message[SMSResult](t, "sms-result")
	pending := sent
	pending.Send = sms.AttemptUncertain
	for _, r := range smsRows(t, "outcomes") {
		result := SMSResult{sent.Binding, sent.ID, len(strings.Fields(r[1])), sms.AttemptState(r[2]), Delivery(r[3])}
		pending.Parts = result.Parts
		if !result.Advances(sent.Binding, sent.ID, &pending) || !result.Advances(sent.Binding, sent.ID, &result) {
			t.Error(r[0])
		}
	}
	pending.Parts = sent.Parts
	failed, delivered, undelivered := sent, sent, sent
	failed.Send = sms.AttemptFailed
	delivered.Delivery, undelivered.Delivery = Delivered, DeliveryFailed
	if !delivered.Advances(sent.Binding, sent.ID, &sent) || !undelivered.Advances(sent.Binding, sent.ID, &sent) ||
		delivered.Advances(sent.Binding, sent.ID, &undelivered) || sent.Advances(sent.Binding, sent.ID, &delivered) ||
		failed.Advances(sent.Binding, sent.ID, &sent) || sent.Advances(sent.Binding, sent.ID, &failed) ||
		pending.Advances(sent.Binding, sent.ID, &sent) || sent.Advances(sent.ID, sent.Binding, nil) ||
		sent.Advances(sent.Binding, message[SMSIncoming](t, "sms-incoming").ID, nil) {
		t.Fatal("inconsistent attempt transition")
	}
	pending.Parts++
	if sent.Advances(sent.Binding, sent.ID, &pending) {
		t.Fatal("part count changed")
	}
	raw := string(fixture(t, "sms-result.json"))
	for _, bad := range []string{
		strings.Replace(raw, "sent", "queued", 1),
		strings.Replace(raw, "unknown", "sent", 1),
		strings.NewReplacer("sent", "uncertain", "unknown", "delivered").Replace(raw),
		strings.Replace(raw, `"parts":2`, `"parts":0`, 1),
		strings.Replace(raw, `"parts":2`, `"parts":256`, 1),
	} {
		if _, err := Decode[SMSResult]([]byte(bad)); err != ErrInvalid {
			t.Fatal("invalid result")
		}
	}
}
