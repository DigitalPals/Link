package contract

import (
	"bytes"
	"encoding/csv"
	"encoding/json"
	"fmt"
	"log/slog"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

func fixture(t *testing.T, name string) []byte {
	t.Helper()
	raw, err := os.ReadFile("../../../../../gateway/contract/fixtures/" + name)
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimSuffix(raw, []byte("\n"))
}

func message[T Message](t *testing.T, name string) T {
	t.Helper()
	msg, err := Decode[T](fixture(t, name+".json"))
	if err != nil {
		t.Fatalf("%s: %v", name, err)
	}
	return msg
}

func TestSharedMessages(t *testing.T) {
	i := message[Invitation](t, "invitation")
	c := message[Claim](t, "claim")
	p := message[Poll](t, "poll")
	ch := message[Challenge](t, "challenge")
	r := message[Report](t, "report")
	off := message[Routes](t, "routes")
	if c.Binding != p.Binding || ch.Nonce != r.Nonce || ch.Enabled != off || off != (Routes{}) {
		t.Fatal("inconsistent binding, challenge or initial switches")
	}
	if c.Confirmation(i.Pin) != Comparison(fixture(t, "confirmation.txt")) {
		t.Fatal("incorrect confirmation")
	}
	// The retired supervised invitation no longer decodes.
	supervised := strings.Replace(string(fixture(t, "invitation.json")), "}", `,"supervised":true}`, 1)
	if _, err := Decode[Invitation]([]byte(supervised)); err != ErrInvalid {
		t.Fatal("supervised invitation accepted")
	}
}

// A claim may carry the Pixel's own name for the owner's confirmation
// screen. Gateway 0.9 sends none; its claim is unchanged.
func TestClaimName(t *testing.T) {
	c := message[Claim](t, "claim")
	i := message[Invitation](t, "invitation")
	for _, name := range []string{"Pixel 8", "Pixel 8a", "Alex's Pixel", "Pixel-8 (Gateway) #2", "a.b_c+d", strings.Repeat("x", MaxNameRunes)} {
		named := c
		named.Name = name
		raw, err := Encode(named)
		if err != nil {
			t.Fatalf("%q rejected", name)
		}
		again, err := Decode[Claim](raw)
		if err != nil || again != named || again.Confirmation(i.Pin) != c.Confirmation(i.Pin) {
			t.Fatalf("%q does not round trip, or changes the code", name)
		}
	}
	for _, name := range []string{" Pixel", "Pixel ", "Pixel  8", "Pixel\n8", "Pixel\u202e8", "<b>Pixel</b>", "Pixel\u00008",
		"Pixel\t8", "Pixel\u200b8", strings.Repeat("x", MaxNameRunes+1), "\"Pixel\"",
		// Only plain ASCII: no stacked marks over the code, no lookalikes.
		"Alex’s Pixel", "Ünïcode 雪", "e\u0301", "\u0301\u0301\u0301", "Pixel\u0301\u0301", "Pixel\u00a08"} {
		raw := strings.TrimSuffix(string(fixture(t, "claim.json")), "}") + `,"name":"` + name + `"}`
		if _, err := Decode[Claim]([]byte(raw)); err != ErrInvalid {
			t.Fatalf("%q accepted", name)
		}
	}
	empty := strings.TrimSuffix(string(fixture(t, "claim.json")), "}") + `,"name":""}`
	if _, err := Decode[Claim]([]byte(empty)); err != ErrInvalid {
		t.Fatal("empty name accepted")
	}
}

// The supervised trial's window is retired. A challenge is the nonce and
// the routes only: one that still carries a window, open or off, is refused.
func TestChallengeHasNoTrialWindow(t *testing.T) {
	ch := message[Challenge](t, "challenge")
	raw, err := Encode(ch)
	if err != nil || string(raw) != string(fixture(t, "challenge.json")) {
		t.Fatalf("challenge %s", raw)
	}
	for _, window := range []string{`{"remainingMs":0,"peer":""}`, `{"remainingMs":600000,"peer":"+31612345678"}`, `null`} {
		old := strings.TrimSuffix(string(raw), "}") + `,"trial":` + window + `}`
		if _, err := Decode[Challenge]([]byte(old)); err != ErrInvalid {
			t.Fatalf("challenge with trial window %s accepted", window)
		}
	}
}

func TestDiagnosticRedaction(t *testing.T) {
	i := message[Invitation](t, "invitation")
	c := message[Claim](t, "claim")
	p := message[Poll](t, "poll")
	ch := message[Challenge](t, "challenge")
	r := message[Report](t, "report")
	profile := message[VoiceProfile](t, "voice")
	reg := Registration{Account: profile.Account}
	outgoing := message[SMSCommand](t, "sms-command")
	incoming := message[SMSIncoming](t, "sms-incoming")
	result := message[SMSResult](t, "sms-result")
	code := c.Confirmation(i.Pin)
	secrets := []string{i.Host, string(i.Pin), string(i.Invite), string(c.Credential), string(c.Binding), string(r.Nonce), string(code), profile.Account, string(profile.Password)}
	secrets = append(secrets, string(outgoing.ID), string(incoming.ID), string(outgoing.To), string(incoming.Sender),
		string(incoming.Body), "+31612345678", "Groet", "Link")
	var buf bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&buf, nil))
	for _, v := range []any{i, &i, c, &c, p, &p, ch, &ch, r, &r, i.Invite, c.Credential, c.Binding, ch.Nonce, code, profile, &profile, reg, &reg,
		outgoing, &outgoing, incoming, &incoming, result, &result, outgoing.To, incoming.Body} {
		check := func(kind, out string) {
			t.Helper()
			for _, secret := range secrets {
				if strings.Contains(out, secret) {
					t.Errorf("sensitive value in %s for %T", kind, v)
					break
				}
			}
		}
		for _, format := range []string{"%v", "%+v", "%#v", "%s"} {
			check(format, fmt.Sprintf(format, v))
		}
		buf.Reset()
		log.Info("gateway", "message", v)
		check("JSON log", buf.String())
		if !json.Valid(buf.Bytes()) || strings.Contains(buf.String(), "!ERROR") {
			t.Errorf("missing redacted JSON attribute for %T", v)
		}
		if _, err := json.Marshal(v); err == nil {
			t.Errorf("implicit serialization allowed for %T", v)
		}
		buf.Reset()
		log.Info("gateway", "context", map[string]any{"messages": []any{v}})
		check("nested JSON log", buf.String())
	}
}

func TestStrictMessages(t *testing.T) {
	raw := string(fixture(t, "report.json"))
	for _, bad := range []string{
		"null", "{}", raw + raw, strings.Repeat("x", MaxBytes+1),
		strings.Replace(raw, `"sms":"ready"`, `"sms":"ready","sms":"ready"`, 1),
		strings.Replace(raw, `"sms":"ready"`, `"sms":null`, 1),
		strings.Replace(raw, `,"sms":"ready"`, "", 1),
		strings.Replace(raw, "incomingSip", "IncomingSip", 1),
		strings.Replace(raw, "ready", "unexpected", 1),
		strings.Replace(raw, "matched", "unexpected", 1),
		strings.Replace(raw, "}", `,"body":"private"}`, 1),
	} {
		if r, err := Decode[Report]([]byte(bad)); err != ErrInvalid || r != (Report{}) {
			t.Fatal("invalid report did not fail closed")
		}
	}
	if _, err := Decode[Routes]([]byte(`{"calls":true}`)); err != ErrInvalid {
		t.Fatal("missing switch accepted")
	}
	i := string(fixture(t, "invitation.json"))
	for _, host := range []string{"localhost", "10.0.0.01", "::1", "127.0.0.1", "192.169.1.1", "172.32.0.1", "10.0.0.1/path"} {
		if _, err := Decode[Invitation]([]byte(strings.Replace(i, "192.168.10.2", host, 1))); err != ErrInvalid {
			t.Fatal("invalid host accepted")
		}
	}
	claim := message[Claim](t, "claim")
	for _, bad := range []Token{"", claim.Binding, claim.Credential + "=", claim.Credential[:42] + "9", claim.Credential[:42] + "+"} {
		if (Claim{Credential: bad, Binding: claim.Binding}).Valid() {
			t.Fatal("invalid credential accepted")
		}
	}
}

func TestSingleSlot(t *testing.T) {
	const now = 2000000000
	expires := message[Invitation](t, "invitation").Expires
	var slot Setup
	for from := Empty; from <= Paired; from++ {
		if slot.Phase() != from {
			t.Fatal("wrong phase")
		}
		for to := Empty; to <= Paired; to++ {
			// Only invite, claim once, confirm once, or clear the slot.
			attempt := slot
			want := to == Empty || to == from+1
			if attempt.Advance(to, now) != want || (want && attempt.Phase() != to) || (!want && attempt != slot) {
				t.Errorf("unexpected transition %d -> %d", from, to)
			}
		}
		if from == Invited || from == Pending {
			if slot.Expires() != expires {
				t.Fatal("unexpected invitation deadline")
			}
			for _, invalid := range []int64{now - 1, expires} {
				attempt := slot
				if attempt.Advance(from+1, invalid) || attempt != (Setup{}) {
					t.Fatal("expired or rolled back invitation remained active")
				}
			}
		}
		if from != Paired && !slot.Advance(from+1, now) {
			t.Fatal("valid transition rejected")
		}
	}
}

func TestClaimClockRollback(t *testing.T) {
	const issued = 2000000000
	const claimed = issued + 120
	var pending Setup
	if !pending.Advance(Invited, issued) || !pending.Advance(Pending, claimed) {
		t.Fatal("valid claim rejected")
	}
	if pending.Expires() != issued+300 {
		t.Fatal("claim moved the deadline")
	}
	for _, last := range []int64{claimed, claimed + 30} {
		slot := pending
		if last > claimed && !slot.Current(last) {
			t.Fatal("valid pending poll rejected")
		}
		if slot.Advance(Paired, last-1) || slot.Phase() != Empty || slot.Advance(Paired, last+1) {
			t.Fatal("clock rollback did not invalidate pending confirmation")
		}
	}
	if !pending.Advance(Paired, pending.Expires()-1) {
		t.Fatal("valid confirmation rejected")
	}
	// A claim at the deadline, or after the clock went back, never pends.
	for _, c := range []struct{ seen, claimed int64 }{{issued + 30, issued + 29}, {issued, issued + 300}} {
		var slot Setup
		if !slot.Advance(Invited, issued) || (c.seen > issued && !slot.Current(c.seen)) {
			t.Fatal("valid invitation rejected")
		}
		if slot.Advance(Pending, c.claimed) || slot != (Setup{}) {
			t.Errorf("claim at %d after %d", c.claimed, c.seen)
		}
	}
}

func TestReadiness(t *testing.T) {
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	r := message[Report](t, "report")
	r.IncomingSIP, r.Audio = Ready, Ready
	r.Nonce = message[Poll](t, "poll").Binding
	if ch.Eligible(true, nil, 0) != (Routes{}) || ch.Eligible(true, &r, 0) != (Routes{}) {
		t.Fatal("missing or unrelated report enabled routes")
	}
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "readiness.csv"))).ReadAll()
	if err != nil || len(rows) < 2 {
		t.Fatal("invalid vectors")
	}
	routes := func(value string) Routes {
		switch value {
		case "off", "calls", "sms", "both":
			return Routes{Calls: value == "calls" || value == "both", SMS: value == "sms" || value == "both"}
		}
		t.Fatal("unknown route choice")
		return Routes{}
	}
	for _, row := range rows[1:] {
		age, err := strconv.Atoi(row[3])
		if err != nil {
			t.Fatal(err)
		}
		ch.Enabled = routes(row[2])
		r := Report{Nonce: ch.Nonce, Selection: Selection(row[4]), Network: Signal(row[5]),
			IncomingSIP: Signal(row[6]), Audio: Signal(row[7]), SMS: Signal(row[8])}
		got := ch.Eligible(row[1] == "true", &r, time.Duration(age)*time.Millisecond)
		if !r.Valid() || got != routes(row[9]) {
			t.Errorf("%s: got %+v", row[0], got)
		}
	}
}

// Gateway 0.9.4 adds its own version as the report's last field, for the
// Link app's Settings › Gateway. A 0.9.3 report without it still decodes,
// and a malformed one is refused like any other malformed report.
func TestReportVersion(t *testing.T) {
	if r := message[Report](t, "report"); r.Version != "" {
		t.Fatal("0.9.3 report carries a version")
	}
	raw := string(fixture(t, "report-version.json"))
	r := message[Report](t, "report-version")
	if r.Version != "0.9.4" || raw != strings.TrimSuffix(string(fixture(t, "report.json")), "}")+`,"version":"0.9.4"}` {
		t.Fatal("versioned report differs from the 0.9.3 report plus its last field")
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("versioned report re-encodes as %s", again)
	}
	// With background evidence, version still comes last.
	observed := strings.TrimSuffix(string(fixture(t, "observation.json")), "}") + `,"version":"0.9.4"}`
	if r, err := Decode[Report]([]byte(observed)); err != nil || r.Version != "0.9.4" || r.Observation == nil {
		t.Fatal("observation and version refused")
	} else if again, _ := Encode(r); string(again) != observed {
		t.Fatal("observation and version do not round trip")
	}
	first := strings.Replace(string(fixture(t, "observation.json")), `"observation":`, `"version":"0.9.4","observation":`, 1)
	for _, bad := range []string{
		first,
		strings.Replace(raw, `"0.9.4"`, `""`, 1),
		strings.Replace(raw, `"0.9.4"`, `null`, 1),
		strings.Replace(raw, `"0.9.4"`, `094`, 1),
		strings.Replace(raw, `"version"`, `"Version"`, 1),
		strings.Replace(raw, `,"version":"0.9.4"`, `,"version":"0.9.4","version":"0.9.4"`, 1),
		strings.Replace(raw, `"0.9.4"`, `"0.9.\u0034"`, 1),
	} {
		if r, err := Decode[Report]([]byte(bad)); err != ErrInvalid || r != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// The same vectors as the Pixel's own check, and the same rule as the
	// device API's app_version (client.GatewayAppVersion).
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "versions.csv"))).ReadAll()
	if err != nil || len(rows) < 10 || rows[0][0] != "version" {
		t.Fatal("invalid version vectors")
	}
	for _, row := range rows[1:] {
		valid := row[1] == "true"
		versioned := r
		versioned.Version = row[0]
		encoded := strings.Replace(raw, `"0.9.4"`, strconv.Quote(row[0]), 1)
		decoded, err := Decode[Report]([]byte(encoded))
		if client.GatewayAppVersion(row[0]) != valid || versioned.Valid() != (valid || row[0] == "") ||
			(err == nil) != valid || valid && decoded.Version != row[0] {
			t.Errorf("version %q: want valid=%t", row[0], valid)
		}
	}
	// The longest report Link can get still fits, including full call timing and audio diagnostics.
	maxCall := int64(MaxCallMs)
	longest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock},
		Call: &CallReport{
			Seq: MaxCallSeq, Dir: CallDirOut, End: CallEndUnavailable, EndedAgoMs: MaxCallAgoMs,
			DurationMs: MaxCallMs, AsleepMs: MaxCallMs,
			DialMs: &maxCall, RingMs: &maxCall, RingSleepMs: &maxCall, AnswerMs: &maxCall,
			ActiveMs: &maxCall, MediaMs: &maxCall, TwoWayMs: &maxCall,
			Audio: &CallAudioReport{
				DownMaxMs: MaxAudioMs, DownOver40: MaxAudioCount, DownJitterMs: MaxAudioMs,
				UpMaxMs: MaxAudioMs, UpOver40: MaxAudioCount, UpJitterMs: MaxAudioMs,
				WriteMaxMs: MaxAudioMs, WriteOver40: MaxAudioCount,
				BridgeMaxMs: MaxAudioMs, BridgeOver40: MaxAudioCount, BridgeJitter: MaxAudioMs, BridgeStarved: MaxAudioCount,
				RTPJitterMs: MaxAudioMs, RTPJitterMax: MaxAudioMs, RTPLoss: MaxAudioCount,
				JBufMaxMs: MaxAudioMs, JBufEmpty: MaxAudioCount, RTTMs: MaxAudioMs,
				FIFODrops: MaxAudioCount, FIFOUnderruns: MaxAudioCount,
			},
		}}
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("longest report too long: len=%d err=%v", len(encoded), err)
	} else if _, err := Decode[Report](encoded); err != nil {
		t.Fatal("longest report refused")
	}
}

// The Pixel's clock is the report's last field, sent only to a Link whose
// poll answer accepted it. It is checked as strictly as the rest.
func TestReportClock(t *testing.T) {
	raw := string(fixture(t, "report-clock.json"))
	r := message[Report](t, "report-clock")
	if r.Clock == nil || *r.Clock != (Clock{ElapsedMs: 86_400_000, AwakeMs: 61_200_000, OffWifiMs: 420_000}) ||
		raw != strings.TrimSuffix(string(fixture(t, "report-version.json")), "}")+
			`,"clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000}}` {
		t.Fatal("clock report differs from the versioned report plus its last field")
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("clock report re-encodes as %s", again)
	}
	clock := `,"clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000}`
	// After background evidence and the version, and without a version.
	for _, ok := range []string{
		strings.TrimSuffix(string(fixture(t, "observation.json")), "}") + `,"version":"0.9.4"` + clock + "}",
		strings.TrimSuffix(string(fixture(t, "report.json")), "}") + clock + "}",
		strings.Replace(raw, `"awakeMs":61200000`, `"awakeMs":86400000`, 1),
		strings.Replace(raw, `"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000`, `"elapsedMs":0,"awakeMs":0,"offWifiMs":0`, 1),
	} {
		if r, err := Decode[Report]([]byte(ok)); err != nil || r.Clock == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(r); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	for _, bad := range []string{
		strings.Replace(raw, `"version":"0.9.4",`+clock[1:], clock[1:]+`,"version":"0.9.4"`, 1),
		strings.Replace(raw, `"awakeMs":61200000`, `"awakeMs":86400001`, 1),
		strings.Replace(raw, `"offWifiMs":420000`, `"offWifiMs":86400001`, 1),
		strings.Replace(raw, `"elapsedMs":86400000`, `"elapsedMs":-1`, 1),
		strings.Replace(raw, `"awakeMs":61200000`, `"awakeMs":-1`, 1),
		strings.Replace(raw, `"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000`, `"elapsedMs":315360000001,"awakeMs":0,"offWifiMs":0`, 1),
		strings.Replace(raw, `,"offWifiMs":420000`, ``, 1),
		strings.Replace(raw, `"offWifiMs":420000`, `"offWifiMs":420000,"extra":1`, 1),
		strings.Replace(raw, `"offWifiMs":420000`, `"offWifiMs":420000,"offWifiMs":420000`, 1),
		strings.Replace(raw, `"offWifiMs":420000`, `"offWifiMs":420000.5`, 1),
		strings.Replace(raw, `"offWifiMs":420000`, `"offWifiMs":"420000"`, 1),
		strings.Replace(raw, `"offWifiMs"`, `"offwifiMs"`, 1),
		strings.Replace(raw, clock, `,"clock":null`, 1),
		strings.Replace(raw, clock, `,"clock":{}`, 1),
	} {
		if r, err := Decode[Report]([]byte(bad)); err != ErrInvalid || r != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
}

func TestReportCall(t *testing.T) {
	raw := string(fixture(t, "report-call.json"))
	r := message[Report](t, "report-call")
	if r.Call == nil || r.Call.Seq != 1 || r.Call.Dir != CallDirIn || r.Call.End != CallEndNormal ||
		r.Call.EndedAgoMs != 4200 || r.Call.DurationMs != 32500 || r.Call.AsleepMs != 120 ||
		r.Call.RingMs == nil || *r.Call.RingMs != 45 || r.Call.TwoWayMs == nil || *r.Call.TwoWayMs != 590 ||
		r.Call.Audio == nil || r.Call.Audio.DownOver40 != 1 || r.Call.Audio.BridgeOver40 != 2 || r.Call.Audio.RTPJitterMax != 12 {
		t.Fatalf("unexpected call report: %+v", r.Call)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("call report re-encodes as %s", again)
	}
	// Minimal unanswered call (no optional stages, no audio) and zero-valued stages.
	minimal := strings.TrimSuffix(string(fixture(t, "report.json")), "}") +
		`,"call":{"seq":2,"dir":"out","end":"cancelled","agoMs":0,"durMs":0,"sleepMs":0}}`
	if dec, err := Decode[Report]([]byte(minimal)); err != nil || dec.Call == nil || dec.Call.Audio != nil || dec.Call.RingMs != nil {
		t.Fatalf("minimal call report refused: %v", err)
	} else if again, _ := Encode(dec); string(again) != minimal {
		t.Fatalf("minimal call report round-trip: %s", again)
	}
	zeroStages := strings.TrimSuffix(string(fixture(t, "report.json")), "}") +
		`,"call":{"seq":3,"dir":"in","end":"normal","agoMs":0,"durMs":0,"sleepMs":0,"dialMs":0,"ringMs":0,"rSleepMs":0,"ansMs":0,"actMs":0,"medMs":0,"twoWayMs":0}}`
	if dec, err := Decode[Report]([]byte(zeroStages)); err != nil || dec.Call == nil || dec.Call.TwoWayMs == nil || *dec.Call.TwoWayMs != 0 {
		t.Fatalf("zero-stage call report refused: %v", err)
	} else if again, _ := Encode(dec); string(again) != zeroStages {
		t.Fatalf("zero-stage call report round-trip: %s", again)
	}
	// Strict rejection: wrong order, out of range, unknown dir/end, null, missing audio field, extra field.
	for _, bad := range []string{
		strings.Replace(raw, `"seq":1`, `"seq":0`, 1),
		strings.Replace(raw, `"seq":1`, `"seq":1000000`, 1),
		strings.Replace(raw, `"dir":"in"`, `"dir":"inbound"`, 1),
		strings.Replace(raw, `"end":"normal"`, `"end":"private"`, 1),
		strings.Replace(raw, `"agoMs":4200`, `"agoMs":-1`, 1),
		strings.Replace(raw, `"agoMs":4200`, `"agoMs":3600001`, 1),
		strings.Replace(raw, `"sleepMs":120`, `"sleepMs":32501`, 1),
		strings.Replace(raw, `"rSleepMs":120`, `"rSleepMs":121`, 1),
		strings.Replace(raw, `"twoWayMs":590`, `"twoWayMs":32501`, 1),
		strings.Replace(raw, `"dn40":1`, `"dn40":-1`, 1),
		strings.Replace(raw, `"dnMax":65`, `"dnMax":600001`, 1),
		strings.Replace(raw, `,"fUnder":0`, ``, 1),
		strings.Replace(raw, `"fUnder":0`, `"fUnder":0,"extra":1`, 1),
		strings.TrimSuffix(string(fixture(t, "report-clock.json")), "}") + `,"call":null}`,
		strings.TrimSuffix(string(fixture(t, "report-clock.json")), "}") + `,"call":{}}`,
		strings.Replace(raw, `"clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000},"call":`, `"call":`+raw[strings.Index(raw, `,"call":`)+8:len(raw)-1]+`,"clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000},"drop":`, 1),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// CallReport never changes route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	r.IncomingSIP, r.Audio = Ready, Ready
	without := r
	without.Call = nil
	if ch.Eligible(true, &r, 0) != ch.Eligible(true, &without, 0) {
		t.Fatal("call report changed route eligibility")
	}
}

// The call's flow counters come last inside call, only for a Link whose poll
// answer listed AcceptsFlow. A call without them stays exactly as before.
func TestReportCallFlow(t *testing.T) {
	raw := string(fixture(t, "report-flow.json"))
	flow := `,"flow":{"lkUnder":2,"phUnder":1,"lkDrop":0,"phDrop":3,"lkDepth":4,"phDepth":6,"lkGap":12400,"phGap":8100,"peerLoss":1,"gainCuts":5,"gainPeak":200,"pumpMax":23}`
	if raw != strings.TrimSuffix(string(fixture(t, "report-call.json")), "}}")+flow+"}}" {
		t.Fatal("flow report differs from the call report plus its flow")
	}
	r := message[Report](t, "report-flow")
	want := CallFlowReport{ToLinkUnder: 2, ToPhoneUnder: 1, ToLinkDrop: 0, ToPhoneDrop: 3, ToLinkMaxDepth: 4,
		ToPhoneMaxDepth: 6, ToLinkFirstGapMs: 12_400, ToPhoneFirstGapMs: 8_100, PeerLoss: 1, GainCuts: 5, GainPeak: 200, PumpMaxMs: 23}
	if r.Call == nil || r.Call.Flow == nil || *r.Call.Flow != want || r.Call.Audio == nil {
		t.Fatalf("unexpected flow: %+v", r.Call)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("flow report re-encodes as %s", again)
	}
	if AcceptsAll != "clock,call,flow,radio,battery,command,spam,missed,management" {
		t.Fatalf("Link accepts %q", AcceptsAll)
	}
	// Flow without audio, zero counters and the bounds themselves.
	minimal := strings.TrimSuffix(string(fixture(t, "report.json")), "}") +
		`,"call":{"seq":2,"dir":"out","end":"normal","agoMs":0,"durMs":5000,"sleepMs":0,"flow":{"lkUnder":0,"phUnder":0,"lkDrop":0,"phDrop":0,"lkDepth":0,"phDepth":0,"lkGap":0,"phGap":0,"peerLoss":0,"gainCuts":0,"gainPeak":0,"pumpMax":0}}}`
	edges := strings.TrimSuffix(string(fixture(t, "report.json")), "}") +
		`,"call":{"seq":3,"dir":"in","end":"normal","agoMs":0,"durMs":86400000,"sleepMs":0,"flow":{"lkUnder":9999999,"phUnder":9999999,"lkDrop":9999999,"phDrop":9999999,"lkDepth":9999999,"phDepth":9999999,"lkGap":86400000,"phGap":86400000,"peerLoss":9999999,"gainCuts":9999999,"gainPeak":32768,"pumpMax":600000}}}`
	for _, ok := range []string{minimal, edges} {
		if dec, err := Decode[Report]([]byte(ok)); err != nil || dec.Call == nil || dec.Call.Flow == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(dec); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	for _, bad := range []string{
		strings.Replace(raw, `"lkUnder":2`, `"lkUnder":-1`, 1),
		strings.Replace(raw, `"phUnder":1`, `"phUnder":10000000`, 1),
		strings.Replace(raw, `"phDrop":3`, `"phDrop":10000000`, 1),
		strings.Replace(raw, `"lkDepth":4`, `"lkDepth":-1`, 1),
		strings.Replace(raw, `"lkGap":12400`, `"lkGap":32501`, 1), // past the call's duration
		strings.Replace(raw, `"phGap":8100`, `"phGap":-1`, 1),
		strings.Replace(raw, `"gainPeak":200`, `"gainPeak":32769`, 1),
		strings.Replace(raw, `"pumpMax":23`, `"pumpMax":600001`, 1),
		strings.Replace(raw, `"pumpMax":23`, `"pumpMax":23.5`, 1),
		strings.Replace(raw, `"pumpMax":23`, `"pumpMax":"23"`, 1),
		strings.Replace(raw, `,"pumpMax":23`, ``, 1),
		strings.Replace(raw, `"pumpMax":23`, `"pumpMax":23,"extra":1`, 1),
		strings.Replace(raw, `"lkUnder":2`, `"lkUnder":2,"lkUnder":2`, 1),
		strings.Replace(raw, `"lkUnder":2,"phUnder":1`, `"phUnder":1,"lkUnder":2`, 1),
		strings.Replace(raw, `"lkUnder"`, `"LkUnder"`, 1),
		strings.Replace(raw, flow, `,"flow":null`, 1),
		strings.Replace(raw, flow, `,"flow":{}`, 1),
		// Flow belongs inside call, after audio.
		strings.Replace(strings.Replace(raw, flow, "", 1), `,"audio":{`, flow+`,"audio":{`, 1),
		strings.TrimSuffix(raw, "}") + flow + "}",
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// A realistic call with flow still fits beside background evidence. At its
	// bounds it doesn't: the Pixel then sends the call without flow.
	observed := message[Report](t, "observation")
	r.Observation = observed.Observation
	if encoded, err := Encode(r); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("observed flow report too long: len=%d err=%v", len(encoded), err)
	}
	// The widest call, every bound at once, can't carry flow as well.
	maxCall := int64(MaxCallMs)
	longest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock},
		Call: &CallReport{
			Seq: MaxCallSeq, Dir: CallDirOut, End: CallEndUnavailable, EndedAgoMs: MaxCallAgoMs,
			DurationMs: MaxCallMs, AsleepMs: MaxCallMs,
			DialMs: &maxCall, RingMs: &maxCall, RingSleepMs: &maxCall, AnswerMs: &maxCall,
			ActiveMs: &maxCall, MediaMs: &maxCall, TwoWayMs: &maxCall,
			Audio: &CallAudioReport{
				DownMaxMs: MaxAudioMs, DownOver40: MaxAudioCount, DownJitterMs: MaxAudioMs,
				UpMaxMs: MaxAudioMs, UpOver40: MaxAudioCount, UpJitterMs: MaxAudioMs,
				WriteMaxMs: MaxAudioMs, WriteOver40: MaxAudioCount,
				BridgeMaxMs: MaxAudioMs, BridgeOver40: MaxAudioCount, BridgeJitter: MaxAudioMs, BridgeStarved: MaxAudioCount,
				RTPJitterMs: MaxAudioMs, RTPJitterMax: MaxAudioMs, RTPLoss: MaxAudioCount,
				JBufMaxMs: MaxAudioMs, JBufEmpty: MaxAudioCount, RTTMs: MaxAudioMs,
				FIFODrops: MaxAudioCount, FIFOUnderruns: MaxAudioCount,
			},
			Flow: &CallFlowReport{
				ToLinkUnder: MaxAudioCount, ToPhoneUnder: MaxAudioCount, ToLinkDrop: MaxAudioCount, ToPhoneDrop: MaxAudioCount,
				ToLinkMaxDepth: MaxAudioCount, ToPhoneMaxDepth: MaxAudioCount, ToLinkFirstGapMs: MaxCallMs, ToPhoneFirstGapMs: MaxCallMs,
				PeerLoss: MaxAudioCount, GainCuts: MaxAudioCount, GainPeak: 32768, PumpMaxMs: MaxAudioMs,
			},
		}}
	if encoded, err := Encode(longest); err != nil || len(encoded) <= MaxBytes {
		t.Fatalf("widest flow report fits: len=%d err=%v", len(encoded), err)
	} else if _, err := Decode[Report](encoded); err != ErrInvalid {
		t.Fatal("oversized report accepted")
	}
	longest.Call.Flow = nil
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest call without flow too long: len=%d err=%v", len(encoded), err)
	}
	// Flow never changes route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	r.IncomingSIP, r.Audio = Ready, Ready
	without := r
	call := *r.Call
	call.Flow = nil
	without.Call = &call
	if ch.Eligible(true, &r, 0) != ch.Eligible(true, &without, 0) {
		t.Fatal("call flow changed route eligibility")
	}
}

// The Pixel's mobile reception comes last, after call, only for a Link
// whose poll answer listed AcceptsRadio. Both sides check the same vectors.
func TestReportRadio(t *testing.T) {
	raw := string(fixture(t, "report-radio.json"))
	radio := `,"radio":{"service":"in","level":3,"rat":"lte","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false}`
	if raw != strings.TrimSuffix(string(fixture(t, "report-clock.json")), "}")+radio+"}" {
		t.Fatal("radio report differs from the clock report plus its last field")
	}
	r := message[Report](t, "report-radio")
	if r.Radio == nil || r.Radio.Service != client.GatewayServiceIn || r.Radio.Level != 3 || r.Radio.RAT != client.GatewayRATLTE ||
		r.Radio.RSRP == nil || *r.Radio.RSRP != -98 || r.Radio.RSRQ == nil || *r.Radio.RSRQ != -11 ||
		r.Radio.SINR == nil || *r.Radio.SINR != 9 || r.Radio.Roaming {
		t.Fatalf("unexpected radio: %+v", r.Radio)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("radio report re-encodes as %s", again)
	}
	call := string(fixture(t, "report-flow.json"))
	plain := `,"radio":{"service":"out","level":0,"rat":"none","roaming":false}`
	for _, ok := range []string{
		strings.TrimSuffix(string(fixture(t, "report.json")), "}") + radio + "}",
		strings.TrimSuffix(string(fixture(t, "report-version.json")), "}") + plain + "}",
		strings.TrimSuffix(call, "}") + radio + "}",
		strings.TrimSuffix(string(fixture(t, "observation.json")), "}") + radio + "}",
		strings.Replace(raw, radio, `,"radio":{"service":"in","level":4,"rat":"nr","sinr":0,"roaming":true}`, 1),
		strings.Replace(raw, radio, `,"radio":{"service":"in","level":2,"rat":"nr_nsa","rsrp":-156,"roaming":false}`, 1),
		strings.Replace(raw, radio, `,"radio":{"service":"emergency","level":1,"rat":"umts","roaming":false}`, 1),
	} {
		if dec, err := Decode[Report]([]byte(ok)); err != nil || dec.Radio == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(dec); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	for _, bad := range []string{
		// Before call, or before clock: the order is fixed.
		strings.Replace(call, `,"call":`, radio+`,"call":`, 1),
		strings.Replace(string(fixture(t, "report-clock.json")), `,"clock":`, radio+`,"clock":`, 1),
		strings.Replace(raw, radio, `,"radio":null`, 1),
		strings.Replace(raw, radio, `,"radio":{}`, 1),
		strings.Replace(raw, `,"roaming":false`, ``, 1),
		strings.Replace(raw, `"service":"in",`, ``, 1),
		strings.Replace(raw, `"roaming":false`, `"roaming":false,"extra":1`, 1),
		strings.Replace(raw, `"roaming":false`, `"roaming":false,"roaming":false`, 1),
		strings.Replace(raw, `"rsrp":-98,"rsrq":-11`, `"rsrq":-11,"rsrp":-98`, 1),
		strings.Replace(raw, `"rsrp":-98`, `"rsrp":null`, 1),
		strings.Replace(raw, `"rsrp":-98`, `"rsrp":-98.5`, 1),
		strings.Replace(raw, `"rsrp":-98`, `"rsrp":"-98"`, 1),
		strings.Replace(raw, `"level":3`, `"level":"3"`, 1),
		strings.Replace(raw, `"rat":"lte"`, `"rat":"umts"`, 1), // signal numbers only for 4G or 5G
		strings.Replace(raw, `"rat":"lte"`, `"rat":"none"`, 1),
		strings.Replace(raw, `"service"`, `"Service"`, 1),
		// No identifier ever rides along.
		strings.Replace(raw, `"roaming":false`, `"roaming":false,"cell":12345`, 1),
		strings.Replace(raw, `"roaming":false`, `"roaming":false,"band":20`, 1),
		strings.Replace(raw, `"roaming":false`, `"roaming":false,"plmn":"20416"`, 1),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// The same vectors as the Pixel's own check. A row replaces one field of
	// the fixture's radio; a rat row also drops the signal numbers.
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "radio.csv"))).ReadAll()
	if err != nil || len(rows) < 40 || strings.Join(rows[0], ",") != "field,value,valid" {
		t.Fatal("invalid radio vectors")
	}
	fields := map[string]string{"service": `"in"`, "level": "3", "rat": `"lte"`, "rsrp": "-98", "rsrq": "-11", "sinr": "9", "roaming": "false"}
	for _, row := range rows[1:] {
		field, value, valid := row[0], row[1], row[2] == "true"
		old, ok := fields[field]
		if !ok {
			t.Fatalf("unknown radio field %q", field)
		}
		encoded := raw
		if field == "service" || field == "rat" {
			value = strconv.Quote(value)
		}
		if field == "rat" {
			encoded = strings.Replace(encoded, `,"rsrp":-98,"rsrq":-11,"sinr":9`, ``, 1)
		}
		encoded = strings.Replace(encoded, `"`+field+`":`+old, `"`+field+`":`+value, 1)
		if _, err := Decode[Report]([]byte(encoded)); (err == nil) != valid {
			t.Errorf("radio %s=%s: want valid=%t", field, row[1], valid)
		}
	}
	// The widest radio fits beside every other field at its bounds but a
	// call's: then the Pixel leaves radio out (it sends a new one 10 s later).
	rsrp, rsrq, sinr := client.GatewayRSRPMin, client.GatewayRSRQMin, client.GatewaySINRMin
	widest := &Radio{Service: client.GatewayServiceEmergency, Level: 4, RAT: client.GatewayRATNRNSA, RSRP: &rsrp, RSRQ: &rsrq, SINR: &sinr, Roaming: false}
	longest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock}, Radio: widest}
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest radio report too long: len=%d err=%v", len(encoded), err)
	} else if _, err := Decode[Report](encoded); err != nil {
		t.Fatal("widest radio report refused")
	}
	// A realistic call with flow and background evidence still carries radio.
	observed := message[Report](t, "report-flow")
	observed.Observation = message[Report](t, "observation").Observation
	observed.Radio = widest
	if encoded, err := Encode(observed); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("observed call and radio too long: len=%d err=%v", len(encoded), err)
	}
	// Radio never changes route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	r.IncomingSIP, r.Audio = Ready, Ready
	without := r
	without.Radio = nil
	if ch.Eligible(true, &r, 0) != ch.Eligible(true, &without, 0) {
		t.Fatal("radio changed route eligibility")
	}
	out := r
	out.Radio = &Radio{Service: client.GatewayServiceOut, RAT: client.GatewayRATNone}
	if ch.Eligible(true, &r, 0) != ch.Eligible(true, &out, 0) {
		t.Fatal("no service in radio changed route eligibility")
	}
}

func TestBackgroundObservation(t *testing.T) {
	r := message[Report](t, "observation")
	if r.Observation == nil || !r.Observation.Saved || r.Observation.DeciC != 304 {
		t.Fatal("missing battery or save evidence")
	}
	raw := string(fixture(t, "observation.json"))
	for _, edit := range [][2]string{
		{"charging", "private"}, {"304", "1001"}, {"78,", "101,"},
		{`"continued":true`, `"extra":true`}, {`"saved":true,`, ""},
		{`"exchanged":true`, `"exchanged":1`}, {`"percent":78`, `"percent":78,"percent":78`},
	} {
		if _, err := Decode[Report]([]byte(strings.Replace(raw, edit[0], edit[1], 1))); err == nil {
			t.Fatal("invalid observation accepted")
		}
	}
}

// Battery care's instruction rides in the challenge only for a Gateway that
// listed it on its poll: Gateway 0.13.4 and older refuse any unknown field.
func TestChallengeChargeLimit(t *testing.T) {
	raw := string(fixture(t, "challenge-charge-limit.json"))
	if raw != strings.TrimSuffix(string(fixture(t, "challenge.json")), "}")+`,"chargeLimit":80}` {
		t.Fatal("the charge limit challenge differs from the challenge plus its limit")
	}
	ch := message[Challenge](t, "challenge-charge-limit")
	if ch.ChargeLimit == nil || *ch.ChargeLimit != 80 || ch.Enabled != (Routes{}) {
		t.Fatalf("unexpected challenge %+v", ch.Enabled)
	}
	if again, err := Encode(ch); err != nil || string(again) != raw {
		t.Fatalf("re-encodes as %s", again)
	}
	// Without a limit the challenge is exactly the old one.
	plain := ch
	plain.ChargeLimit = nil
	if again, err := Encode(plain); err != nil || string(again) != string(fixture(t, "challenge.json")) {
		t.Fatalf("plain challenge %s", again)
	}
	// Link's settings give the limit: the level while on, 100 while off.
	for _, care := range []client.BatteryCare{client.DefaultBatteryCare(), {Enabled: false, LimitPercent: 70}, {Enabled: true, LimitPercent: 95}} {
		n := care.ChargeLimit()
		with := plain
		with.ChargeLimit = &n
		if _, err := Encode(with); err != nil {
			t.Fatalf("%+v gives a refused limit %d", care, n)
		}
	}
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "charge-limit.csv"))).ReadAll()
	if err != nil || len(rows) < 20 || strings.Join(rows[0], ",") != "value,valid" {
		t.Fatal("invalid charge limit vectors")
	}
	valid := 0
	for _, row := range rows[1:] {
		encoded := strings.Replace(raw, `"chargeLimit":80`, `"chargeLimit":`+row[0], 1)
		_, err := Decode[Challenge]([]byte(encoded))
		if (err == nil) != (row[1] == "true") {
			t.Errorf("chargeLimit %s: want valid=%s", row[0], row[1])
		}
		if n, convErr := strconv.Atoi(row[0]); convErr == nil && ChargeLimitValid(n) != (row[1] == "true") {
			t.Errorf("ChargeLimitValid(%d) disagrees with the vectors", n)
		}
		if row[1] == "true" {
			valid++
		}
	}
	if valid != 9 {
		t.Errorf("%d valid limits, want 60 to 95 by 5 and 100", valid)
	}
	for _, bad := range []string{
		strings.Replace(raw, `,"chargeLimit":80`, `,"chargeLimit":null`, 1),
		strings.Replace(raw, `"chargeLimit"`, `"charge_limit"`, 1),
		strings.Replace(raw, `,"enabled":{"calls":false,"sms":false},"chargeLimit":80`, `,"chargeLimit":80,"enabled":{"calls":false,"sms":false}`, 1),
	} {
		if _, err := Decode[Challenge]([]byte(bad)); err != ErrInvalid {
			t.Fatalf("%s accepted", bad)
		}
	}
	// The limit never changes route eligibility.
	r := message[Report](t, "report")
	if ch.Eligible(true, &r, 0) != plain.Eligible(true, &r, 0) {
		t.Fatal("the charge limit changed route eligibility")
	}
}

// The poll's Link-Gateway-Reads header has Link-Gateway-Accepts' syntax.
func TestReadsHeader(t *testing.T) {
	if ReadsHeader != "Link-Gateway-Reads" || ReadsChargeLimit != "charge-limit" {
		t.Fatal("header or token renamed")
	}
	for _, line := range []string{"charge-limit", " charge-limit ", "other , charge-limit", "charge-limit,later-1"} {
		if !Reads([]string{line})[ReadsChargeLimit] {
			t.Errorf("%q does not list charge-limit", line)
		}
	}
	for _, lines := range [][]string{nil, {}, {""}, {"Charge-Limit"}, {"chargelimit"}, {"chargeLimit"}, {"charge-limit;q=1"},
		{"charge-limit,,other"}, {`"charge-limit"`}, {"charge-limit", "charge-limit"}, {strings.Repeat("a", 33) + ",charge-limit"}} {
		if Reads(lines)[ReadsChargeLimit] {
			t.Errorf("%q lists charge-limit", lines)
		}
	}
}

// The Pixel's battery comes last, only for a Link whose poll answer listed
// AcceptsBattery.
func TestReportBattery(t *testing.T) {
	raw := string(fixture(t, "report-battery.json"))
	battery := `,"battery":{"health":"good","cycles":312,"care":"on","limit":80}`
	if raw != strings.TrimSuffix(string(fixture(t, "report-radio.json")), "}")+battery+"}" {
		t.Fatal("battery report differs from the radio report plus its last field")
	}
	r := message[Report](t, "report-battery")
	if r.Battery == nil || r.Battery.Health != client.GatewayBatteryGood || r.Battery.Cycles == nil || *r.Battery.Cycles != 312 ||
		r.Battery.Care != client.GatewayBatteryCareOn || r.Battery.Limit == nil || *r.Battery.Limit != 80 {
		t.Fatalf("unexpected battery: %+v", r.Battery)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("battery report re-encodes as %s", again)
	}
	if !strings.Contains(AcceptsAll, AcceptsBattery) || AcceptsBattery != "battery" {
		t.Fatal("Link does not accept battery")
	}
	for _, ok := range []string{
		strings.TrimSuffix(string(fixture(t, "report.json")), "}") + battery + "}",
		strings.TrimSuffix(string(fixture(t, "report-flow.json")), "}") + battery + "}",
		strings.TrimSuffix(string(fixture(t, "observation.json")), "}") + `,"battery":{"health":"unknown","care":"unavailable"}}`,
	} {
		if dec, err := Decode[Report]([]byte(ok)); err != nil || dec.Battery == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(dec); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	radio := `,"radio":{"service":"in","level":3,"rat":"lte","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false}`
	for _, bad := range []string{
		strings.Replace(raw, radio+battery, battery+radio, 1), // the order is fixed
		strings.Replace(raw, battery, `,"battery":null`, 1),
		strings.Replace(raw, battery, `,"battery":{}`, 1),
		strings.Replace(raw, `"limit":80}`, `"limit":80,"extra":1}`, 1),
		strings.Replace(raw, `"cycles":312,"care":"on"`, `"care":"on","cycles":312`, 1),
		strings.Replace(raw, `"health"`, `"Health"`, 1),
		// No identifier ever rides along.
		strings.Replace(raw, `"limit":80}`, `"limit":80,"serial":"A1B2"}`, 1),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// The same vectors as the Pixel's own check: a row is a whole battery,
	// "-" leaves that field out.
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "battery.csv"))).ReadAll()
	if err != nil || len(rows) < 40 || strings.Join(rows[0], ",") != "health,cycles,care,limit,valid" {
		t.Fatal("invalid battery vectors")
	}
	for _, row := range rows[1:] {
		var fields []string
		for i, name := range []string{"health", "cycles", "care", "limit"} {
			v := row[i]
			if v == "-" {
				continue
			}
			if name == "health" || name == "care" {
				v = strconv.Quote(v)
			}
			fields = append(fields, `"`+name+`":`+v)
		}
		encoded := strings.Replace(raw, battery, `,"battery":{`+strings.Join(fields, ",")+`}`, 1)
		if _, err := Decode[Report]([]byte(encoded)); (err == nil) != (row[4] == "true") {
			t.Errorf("battery %v: want valid=%s", row[:4], row[4])
		}
	}
	// The widest battery fits beside the widest radio and every other field
	// at its bounds but a call's: then the Pixel leaves battery out first.
	cycles, limit := client.MaxBatteryCycles, 95
	rsrp, rsrq, sinr := client.GatewayRSRPMin, client.GatewayRSRQMin, client.GatewaySINRMin
	longest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock},
		Radio:       &Radio{Service: client.GatewayServiceEmergency, Level: 4, RAT: client.GatewayRATNRNSA, RSRP: &rsrp, RSRQ: &rsrq, SINR: &sinr},
		Battery:     &Battery{Health: client.GatewayBatteryOverVoltage, Cycles: &cycles, Care: client.GatewayBatteryCareOn, Limit: &limit}}
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest battery report too long: len=%d err=%v", len(encoded), err)
	}
	// Battery never changes route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	r.IncomingSIP, r.Audio = Ready, Ready
	without := r
	without.Battery = nil
	if ch.Eligible(true, &r, 0) != ch.Eligible(true, &without, 0) {
		t.Fatal("battery changed route eligibility")
	}
}

// TestReportSpam: the suspected spam label comes last but for missed
// (missed_test.go), names only a Call-ID of the one strict shape, and never
// changes eligibility.
func TestReportSpam(t *testing.T) {
	raw := string(fixture(t, "report-spam.json"))
	spam := `,"spam":{"sipCallId":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"}`
	if raw != strings.TrimSuffix(string(fixture(t, "report-battery.json")), "}")+spam+"}" {
		t.Fatal("spam report differs from the battery report plus its last field")
	}
	r := message[Report](t, "report-spam")
	if r.Spam == nil || r.Spam.SIPCallID != "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c" || r.Battery == nil {
		t.Fatalf("unexpected spam: %v", r.Spam)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("spam report re-encodes as %s", again)
	}
	// Listed, right before missed and management.
	if !strings.HasSuffix(AcceptsAll, ","+AcceptsSpam+","+AcceptsMissed+","+AcceptsManagement) || AcceptsSpam != "spam" {
		t.Fatal("Link does not accept spam")
	}
	// The Call-ID never reaches a log or a formatted value.
	if fmt.Sprint(r.Spam) != "[spam]" || fmt.Sprintf("%v", *r.Spam) != "[spam]" || r.Spam.LogValue().String() != "[spam]" {
		t.Fatal("the Call-ID shows in a formatted value")
	}
	// Last, also without battery, radio or anything else optional.
	for _, ok := range []string{
		strings.TrimSuffix(string(fixture(t, "report.json")), "}") + spam + "}",
		strings.TrimSuffix(string(fixture(t, "report-version.json")), "}") + spam + "}",
		strings.TrimSuffix(string(fixture(t, "report-radio.json")), "}") + spam + "}",
		strings.TrimSuffix(string(fixture(t, "observation.json")), "}") + spam + "}",
	} {
		if dec, err := Decode[Report]([]byte(ok)); err != nil || dec.Spam == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(dec); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	battery := `,"battery":{"health":"good","cycles":312,"care":"on","limit":80}`
	for _, bad := range []string{
		strings.Replace(raw, battery+spam, spam+battery, 1), // the order is fixed
		strings.Replace(raw, spam, `,"spam":null`, 1),
		strings.Replace(raw, spam, `,"spam":{}`, 1),
		strings.Replace(raw, spam, `,"spam":true`, 1),
		strings.Replace(raw, spam, `,"spam":{"sipCallId":null}`, 1),
		strings.Replace(raw, spam, `,"spam":{"sipCallId":""}`, 1),
		strings.Replace(raw, spam, `,"spam":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"`, 1),
		strings.Replace(raw, `"sipCallId"`, `"SipCallId"`, 1),
		strings.Replace(raw, `"sipCallId"`, `"callId"`, 1),
		strings.Replace(raw, spam, spam+spam, 1),
		// The report that carries the label carries no call.
		strings.TrimSuffix(string(fixture(t, "report-call.json")), "}") + spam + "}",
		// Nothing about the caller ever rides along.
		strings.Replace(raw, `7b8c"}`, `7b8c","number":"+31612345678"}`, 1),
		strings.Replace(raw, `7b8c"}`, `7b8c","text":"Suspected spam caller"}`, 1),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// The same vectors as the Pixel's own check.
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "spam-call-ids.csv"))).ReadAll()
	if err != nil || len(rows) < 20 || strings.Join(rows[0], ",") != "value,valid" {
		t.Fatal("invalid spam Call-ID vectors")
	}
	valid := 0
	for _, row := range rows[1:] {
		want := row[1] == "true"
		if want {
			valid++
		}
		if SIPCallID(row[0]) != want {
			t.Errorf("Call-ID vector %d: want valid=%v", len(row[0]), want)
		}
		encoded := strings.Replace(raw, spam, `,"spam":{"sipCallId":"`+row[0]+`"}`, 1)
		if _, err := Decode[Report]([]byte(encoded)); (err == nil) != want {
			t.Errorf("report with Call-ID vector of length %d: want valid=%v", len(row[0]), want)
		}
	}
	if valid < 3 || valid == len(rows)-1 {
		t.Fatal("the Call-ID vectors need both kinds")
	}
	// The widest spam report fits: every field at its bounds but a call's,
	// the widest radio and battery, the outcome of a command with the
	// longest outcome word, and the label. The Pixel never sends call in
	// the report that carries spam (README, "Suspected spam"), but it may
	// send a command's outcome beside it.
	longestOutcome := OutcomeDone
	for _, o := range AllCommandOutcomes {
		if len(o) > len(longestOutcome) {
			longestOutcome = o
		}
	}
	cycles, limit := client.MaxBatteryCycles, 95
	rsrp, rsrq, sinr := client.GatewayRSRPMin, client.GatewayRSRQMin, client.GatewaySINRMin
	longest := Report{Nonce: r.Nonce, Selection: Unverified, Network: NeedsPermission, IncomingSIP: NeedsPermission,
		Audio: NeedsPermission, SMS: NeedsPermission, Version: "999.999.999-abcdefgh",
		Observation: &Observation{Charge: "unplugged", Percent: 100, DeciC: -500},
		Clock:       &Clock{ElapsedMs: MaxClock, AwakeMs: MaxClock, OffWifiMs: MaxClock},
		Radio:       &Radio{Service: client.GatewayServiceEmergency, Level: 4, RAT: client.GatewayRATNRNSA, RSRP: &rsrp, RSRQ: &rsrq, SINR: &sinr},
		Battery:     &Battery{Health: client.GatewayBatteryOverVoltage, Cycles: &cycles, Care: client.GatewayBatteryCareOn, Limit: &limit},
		Command:     &CommandResult{ID: "ffffffffffffffff", Outcome: longestOutcome},
		Spam:        &Spam{SIPCallID: "ffffffff-ffff-ffff-ffff-ffffffffffff"}}
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest spam report too long: len=%d err=%v", len(encoded), err)
	} else if dec, err := Decode[Report](encoded); err != nil || dec.Command == nil || dec.Spam == nil {
		t.Fatalf("widest spam report doesn't decode: %v", err)
	}
	// The label never changes route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	for _, ready := range []Signal{Ready, Unknown} {
		r.IncomingSIP, r.Audio = ready, ready
		without := r
		without.Spam = nil
		if ch.Eligible(true, &r, 0) != ch.Eligible(true, &without, 0) {
			t.Fatal("spam changed route eligibility")
		}
	}
}
