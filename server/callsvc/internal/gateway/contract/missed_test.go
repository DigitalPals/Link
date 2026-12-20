package contract

import (
	"strings"
	"testing"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

// A call the Pixel couldn't forward is the report's last field, after
// command and spam, only for a Link whose poll answer listed AcceptsMissed.
func TestReportMissed(t *testing.T) {
	raw := string(fixture(t, "report-missed.json"))
	entry := `,"missed":{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`
	// The spam report's label, after the command's outcome: the fixture shows every field's place.
	spam := strings.TrimSuffix(strings.TrimPrefix(string(fixture(t, "report-spam.json")),
		strings.TrimSuffix(string(fixture(t, "report-battery.json")), "}")), "}")
	if spam != `,"spam":{"sipCallId":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"}` {
		t.Fatalf("unexpected spam label %s", spam)
	}
	if raw != strings.TrimSuffix(string(fixture(t, "report-command.json")), "}")+spam+entry+"}" {
		t.Fatal("missed report differs from the command report plus the spam label and its last field")
	}
	if len(raw) > MaxBytes {
		t.Fatalf("fixture is %d bytes", len(raw))
	}
	r := message[Report](t, "report-missed")
	want := Missed{Seq: 3, End: MissedEndMissed, Reason: "not_admitted", RingMs: 24_300, AgoMs: 5_200}
	if r.Missed == nil || *r.Missed != want || r.Command == nil || r.Spam == nil {
		t.Fatalf("unexpected missed %+v", r.Missed)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("re-encodes as %s", again)
	}
	if AcceptsMissed != "missed" || !strings.Contains(","+AcceptsAll+",", ","+AcceptsMissed+",") {
		t.Fatalf("Link accepts %q", AcceptsAll)
	}

	plain := strings.TrimSuffix(string(fixture(t, "report.json")), "}")
	withCommand := strings.TrimSuffix(string(fixture(t, "report-command.json")), "}")
	ok := []string{
		// Alone, after the base fields; after the command or the label alone; every end word; the bounds.
		plain + entry + "}",
		withCommand + entry + "}",
		strings.TrimSuffix(string(fixture(t, "report-spam.json")), "}") + entry + "}",
		plain + `,"missed":{"seq":1,"end":"answered","reason":"a","ringMs":0,"agoMs":0}}`,
		plain + `,"missed":{"seq":999999,"end":"declined","reason":"` + "a" + strings.Repeat("_", 31) + `","ringMs":600000,"agoMs":3600000}}`,
		plain + `,"missed":{"seq":12,"end":"missed","reason":"calls_off","ringMs":30000,"agoMs":1}}`,
	}
	for _, s := range ok {
		if dec, err := Decode[Report]([]byte(s)); err != nil || dec.Missed == nil {
			t.Fatalf("%s refused", s)
		} else if again, _ := Encode(dec); string(again) != s {
			t.Fatalf("%s does not round trip", s)
		}
	}

	command := `,"command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}`
	body := `{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`
	with := func(b string) string { return strings.Replace(raw, body, b, 1) }
	for _, bad := range []string{
		// Order: after spam and command, never before either; fields in the given order.
		strings.Replace(raw, spam+entry, entry+spam, 1),
		strings.Replace(withCommand+entry+"}", command+entry, entry+command, 1),
		with(`{"end":"missed","seq":3,"reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","agoMs":5200,"ringMs":24300}`),
		// Missing, extra, null, empty, duplicate and differently cased fields.
		strings.Replace(raw, entry, `,"missed":null`, 1),
		strings.Replace(raw, entry, `,"missed":{}`, 1),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300}`),
		with(`{"seq":3,"end":"missed","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200,"number":"x"}`),
		with(`{"seq":3,"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"Seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		strings.Replace(raw, entry, entry+entry, 1),
		// Out of range.
		with(`{"seq":0,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":1000000,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":-1,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":-1,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":600001,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":-1}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":3600001}`),
		// Not canonical integers.
		with(`{"seq":3.0,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":2.43e4,"agoMs":5200}`),
		with(`{"seq":"3","end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300, "agoMs":5200}`),
		// Unknown end words.
		with(`{"seq":3,"end":"rejected","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"Missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
		with(`{"seq":3,"end":"","reason":"not_admitted","ringMs":24300,"agoMs":5200}`),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// A reason is a fixed word: never a number, a name or anything else.
	for _, reason := range []string{"", "_x", "1", "Not_admitted", "not admitted", "not-admitted", "x1", "+31612345678",
		"a" + strings.Repeat("b", 32), "caf\u00e9", "a\\u0062"} {
		if got, err := Decode[Report]([]byte(with(`{"seq":3,"end":"missed","reason":"` + reason + `","ringMs":24300,"agoMs":5200}`))); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("reason %q accepted", reason)
		}
		if MissedReason(reason) {
			t.Fatalf("MissedReason(%q)", reason)
		}
	}
	for _, reason := range []string{"a", "not_admitted", "busy", "a_", "z" + strings.Repeat("_", 31)} {
		if !MissedReason(reason) {
			t.Fatalf("MissedReason(%q) refused", reason)
		}
	}
	if len(AllMissedEnds) != 3 {
		t.Fatal("end words")
	}
	// The widest missed call fits beside the widest spam report (every field at its bounds but a
	// call's, which never goes beside the label): neither waits for size.
	longestOutcome := OutcomeDone
	for _, o := range AllCommandOutcomes {
		if len(o) > len(longestOutcome) {
			longestOutcome = o
		}
	}
	cycles, limit := client.MaxBatteryCycles, 95
	rsrp, rsrq, sinr := client.GatewayRSRPMin, client.GatewayRSRQMin, client.GatewaySINRMin
	widest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock},
		Radio:       &Radio{Service: client.GatewayServiceEmergency, Level: 4, RAT: client.GatewayRATNRNSA, RSRP: &rsrp, RSRQ: &rsrq, SINR: &sinr},
		Battery:     &Battery{Health: client.GatewayBatteryOverVoltage, Cycles: &cycles, Care: client.GatewayBatteryCareOn, Limit: &limit},
		Command:     &CommandResult{ID: "ffffffffffffffff", Outcome: longestOutcome},
		Spam:        &Spam{SIPCallID: "ffffffff-ffff-ffff-ffff-ffffffffffff"},
		Missed: &Missed{Seq: MaxMissedSeq, End: MissedEndDeclined, Reason: "a" + strings.Repeat("_", MaxMissedReason-1),
			RingMs: MaxMissedRingMs, AgoMs: MaxMissedAgoMs}}
	if encoded, err := Encode(widest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest spam report with a missed call too long: len=%d err=%v", len(encoded), err)
	} else if dec, err := Decode[Report](encoded); err != nil || dec.Spam == nil || dec.Missed == nil {
		t.Fatalf("widest spam report with a missed call doesn't decode: %v", err)
	}
}
