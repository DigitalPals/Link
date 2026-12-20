package contract

import (
	"bytes"
	"encoding/csv"
	"strconv"
	"strings"
	"testing"
)

// The command is the challenge's last field, only for a poll that listed
// ReadsCommand. Both sides check the same vectors.
func TestChallengeCommand(t *testing.T) {
	if ReadsCommand != "command" || ReadsReconnect != "reconnect" || AcceptsCommand != "command" || LogsPath != "/gateway/v1/logs" {
		t.Fatal("token or path renamed")
	}
	raw := string(fixture(t, "challenge-command.json"))
	command := `,"command":{"id":"0f1e2d3c4b5a6978","kind":"restart"}`
	if raw != strings.TrimSuffix(string(fixture(t, "challenge-charge-limit.json")), "}")+command+"}" {
		t.Fatal("the command challenge differs from the charge limit challenge plus its command")
	}
	ch := message[Challenge](t, "challenge-command")
	if ch.Command == nil || *ch.Command != (Command{ID: "0f1e2d3c4b5a6978", Kind: CommandRestart}) || ch.ChargeLimit == nil {
		t.Fatalf("unexpected command %+v", ch.Command)
	}
	if again, err := Encode(ch); err != nil || string(again) != raw {
		t.Fatalf("re-encodes as %s", again)
	}
	// Without the command it is exactly the older challenge, and a command
	// needs no charge limit before it.
	plain := ch
	plain.Command = nil
	if again, err := Encode(plain); err != nil || string(again) != string(fixture(t, "challenge-charge-limit.json")) {
		t.Fatalf("plain challenge %s", again)
	}
	alone := strings.TrimSuffix(string(fixture(t, "challenge.json")), "}") + command + "}"
	if dec, err := Decode[Challenge]([]byte(alone)); err != nil || dec.Command == nil || dec.ChargeLimit != nil {
		t.Fatalf("%s refused", alone)
	}
	for _, bad := range []string{
		strings.Replace(raw, command, `,"command":null`, 1),
		strings.Replace(raw, command, `,"command":{}`, 1),
		strings.Replace(raw, `"chargeLimit":80`+command, command[1:]+`,"chargeLimit":80`, 1), // the order is fixed
		strings.Replace(raw, `"kind":"restart"}`, `"kind":"restart","extra":1}`, 1),
		strings.Replace(raw, `{"id":"0f1e2d3c4b5a6978","kind":"restart"}`, `{"kind":"restart","id":"0f1e2d3c4b5a6978"}`, 1),
		strings.Replace(raw, `"kind":"restart"`, `"kind":"test_call"`, 1), // Link runs the tests itself
	} {
		if got, err := Decode[Challenge]([]byte(bad)); err != ErrInvalid || got != (Challenge{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	// A command never changes route eligibility.
	r := message[Report](t, "report")
	if ch.Eligible(true, &r, 0) != plain.Eligible(true, &r, 0) {
		t.Fatal("the command changed route eligibility")
	}
	for _, row := range commandVectors(t) {
		var encoded string
		switch row[0] {
		case "id":
			encoded = strings.Replace(raw, `"id":"0f1e2d3c4b5a6978"`, `"id":`+strconv.Quote(row[1]), 1)
		case "kind":
			encoded = strings.Replace(raw, `"kind":"restart"`, `"kind":`+strconv.Quote(row[1]), 1)
		default:
			continue
		}
		if _, err := Decode[Challenge]([]byte(encoded)); (err == nil) != (row[2] == "true") {
			t.Errorf("%s %q: want valid=%s", row[0], row[1], row[2])
		}
		if row[0] == "id" && CommandID(row[1]) != (row[2] == "true") {
			t.Errorf("CommandID(%q) disagrees with the vectors", row[1])
		}
	}
	// The Pixel asks for it like the charge limit.
	if reads := Reads([]string{"charge-limit,command,reconnect"}); !reads[ReadsCommand] || !reads[ReadsReconnect] || !reads[ReadsChargeLimit] {
		t.Fatalf("reads %v", reads)
	}
}

// The outcome is the report's last field, after battery, only for a Link
// whose poll answer listed AcceptsCommand.
func TestReportCommand(t *testing.T) {
	raw := string(fixture(t, "report-command.json"))
	result := `,"command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}`
	if raw != strings.TrimSuffix(string(fixture(t, "report-battery.json")), "}")+result+"}" {
		t.Fatal("command report differs from the battery report plus its last field")
	}
	r := message[Report](t, "report-command")
	if r.Command == nil || *r.Command != (CommandResult{ID: "0f1e2d3c4b5a6978", Outcome: OutcomeDone}) {
		t.Fatalf("unexpected outcome %+v", r.Command)
	}
	if again, err := Encode(r); err != nil || string(again) != raw {
		t.Fatalf("re-encodes as %s", again)
	}
	if !strings.Contains(AcceptsAll+",", ","+AcceptsCommand+",") {
		t.Fatal("Link does not accept command")
	}
	for _, ok := range []string{
		strings.TrimSuffix(string(fixture(t, "report.json")), "}") + result + "}",
		strings.TrimSuffix(string(fixture(t, "report-flow.json")), "}") + result + "}",
	} {
		if dec, err := Decode[Report]([]byte(ok)); err != nil || dec.Command == nil {
			t.Fatalf("%s refused", ok)
		} else if again, _ := Encode(dec); string(again) != ok {
			t.Fatalf("%s does not round trip", ok)
		}
	}
	battery := `,"battery":{"health":"good","cycles":312,"care":"on","limit":80}`
	for _, bad := range []string{
		strings.Replace(raw, battery+result, result+battery, 1),
		strings.Replace(raw, result, `,"command":null`, 1),
		strings.Replace(raw, result, `,"command":{}`, 1),
		strings.Replace(raw, `"outcome":"done"}`, `"outcome":"done","detail":"x"}`, 1),
		strings.Replace(raw, `{"id":"0f1e2d3c4b5a6978","outcome":"done"}`, `{"outcome":"done","id":"0f1e2d3c4b5a6978"}`, 1),
	} {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}
	for _, row := range commandVectors(t) {
		var encoded string
		switch row[0] {
		case "id":
			encoded = strings.Replace(raw, `"id":"0f1e2d3c4b5a6978"`, `"id":`+strconv.Quote(row[1]), 1)
		case "outcome":
			encoded = strings.Replace(raw, `"outcome":"done"`, `"outcome":`+strconv.Quote(row[1]), 1)
		default:
			continue
		}
		if _, err := Decode[Report]([]byte(encoded)); (err == nil) != (row[2] == "true") {
			t.Errorf("%s %q: want valid=%s", row[0], row[1], row[2])
		}
	}
	// The longest outcome doesn't fit beside the widest call, every bound at
	// once: then the Pixel keeps the call for the next report. Without the
	// call it fits beside every other field at its bounds.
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
		},
		Command: &CommandResult{ID: "0f1e2d3c4b5a6978", Outcome: OutcomeUpdateInstalling}}
	if encoded, err := Encode(longest); err != nil || len(encoded) <= MaxBytes {
		t.Fatalf("widest call and command fit: len=%d err=%v", len(encoded), err)
	}
	cycles, limit := 100000, 95
	rsrp, rsrq, sinr := -156, -43, -23
	longest.Call = nil
	longest.Radio = &Radio{Service: "emergency", Level: 4, RAT: "nr_nsa", RSRP: &rsrp, RSRQ: &rsrq, SINR: &sinr}
	longest.Battery = &Battery{Health: "over_voltage", Cycles: &cycles, Care: "on", Limit: &limit}
	if encoded, err := Encode(longest); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("widest command report without a call too long: len=%d err=%v", len(encoded), err)
	} else if _, err := Decode[Report](encoded); err != nil {
		t.Fatal("widest command report refused")
	}
}

// TestLogTextEncodesTheSameEverywhere: every character LogText accepts
// is written the same by Go's encoder and the Pixel's (kotlinx, which
// escapes only '"' and '\\'), so an upload of accepted lines always passes
// the canonical check. Go escapes '<', '>' and '&': LogText refuses them.
func TestLogTextEncodesTheSameEverywhere(t *testing.T) {
	raw := string(fixture(t, "logs.json"))
	for b := byte(0x20); b <= 0x7e; b++ {
		text := "a" + string(b)
		pixel := `"` + strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(text) + `"`
		body := strings.Replace(raw, `"started trigger=boot before_unlock=no"`, pixel, 1)
		_, err := Decode[Logs]([]byte(body))
		if LogText(text) && err != nil {
			t.Errorf("LogText accepts %q but the Pixel's upload of it is refused", text)
		}
		if strings.IndexByte("<>&", b) >= 0 && LogText(text) {
			t.Errorf("LogText accepts %q", text)
		}
	}
}

// The log upload: binding, version and up to 300 lines of fixed words.
func TestLogs(t *testing.T) {
	raw := string(fixture(t, "logs.json"))
	l := message[Logs](t, "logs")
	if l.Binding != message[Poll](t, "poll").Binding || l.Version != "0.15.0" || len(l.Lines) != 3 ||
		l.Lines[0] != (LogLine{At: 1796936645123, Text: "started trigger=boot before_unlock=no"}) {
		t.Fatalf("unexpected logs %d", len(l.Lines))
	}
	if again, err := Encode(l); err != nil || string(again) != raw {
		t.Fatalf("re-encodes as %s", again)
	}
	noVersion := strings.Replace(raw, `,"version":"0.15.0"`, "", 1)
	if _, err := Decode[Logs]([]byte(noVersion)); err != nil {
		t.Fatal("logs without a version refused")
	}
	for _, bad := range []string{
		strings.Replace(raw, `"version":"0.15.0"`, `"version":"0.15"`, 1),
		strings.Replace(raw, `"version":"0.15.0",`, ``, 1) + " ",
		strings.Replace(raw, `"lines":[`, `"lines":[{"at":1,"text":"a"},{"at":0,"text":"a"},`, 1),
		strings.Replace(raw, `"at":1796936645123`, `"at":253402300800000`, 1),
		strings.Replace(raw, `"at":1796936645123,"text"`, `"text":"x","at":1796936645123,"text"`, 1),
		`{"binding":"YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8","lines":[]}`,
		`{"binding":"YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8","lines":null}`,
		strings.Replace(raw, `"binding":"YGFi`, `"binding":"=GFi`, 1),
		strings.Replace(raw, `]}`, `],"extra":1}`, 1),
	} {
		if got, err := Decode[Logs]([]byte(bad)); err != ErrInvalid || got.Binding != "" {
			t.Fatalf("%s accepted", bad)
		}
	}
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "log-lines.csv"))).ReadAll()
	if err != nil || len(rows) < 10 || strings.Join(rows[0], ",") != "text,valid" {
		t.Fatal("invalid log line vectors")
	}
	for _, row := range rows[1:] {
		if LogText(row[0]) != (row[1] == "true") {
			t.Errorf("LogText(%q): want %s", row[0], row[1])
		}
		quoted := strconv.Quote(row[0])
		if strings.ContainsAny(row[0], "\t") || strings.ContainsRune(row[0], 'é') {
			continue // JSON escapes differ from the compact form; LogText decides alone.
		}
		encoded := strings.Replace(raw, `"text":"started trigger=boot before_unlock=no"`, `"text":`+quoted, 1)
		if _, err := Decode[Logs]([]byte(encoded)); (err == nil) != (row[1] == "true") {
			t.Errorf("logs with %q: want valid=%s", row[0], row[1])
		}
	}
	// 300 lines of the longest text are too many for the body: the Pixel
	// sends the newest that fit. 300 short ones fit.
	line := LogLine{At: MaxLogAt, Text: strings.Repeat("a", MaxLogText)}
	long := Logs{Binding: l.Binding, Version: "999.999.999-abcdefgh", Lines: make([]LogLine, MaxLogLines)}
	for i := range long.Lines {
		long.Lines[i] = line
	}
	if encoded, err := Encode(long); err != nil || len(encoded) <= MaxLogsBytes {
		t.Fatalf("300 longest lines fit: %d", len(encoded))
	} else if _, err := Decode[Logs](encoded); err != ErrInvalid {
		t.Fatal("an oversized upload was accepted")
	}
	long.Lines = append(long.Lines, LogLine{At: 1, Text: "a"})
	if long.Valid() {
		t.Fatal("301 lines accepted")
	}
	long.Lines = long.Lines[:MaxLogLines]
	for i := range long.Lines {
		long.Lines[i] = LogLine{At: 1796936645123, Text: "link=paired"}
	}
	if encoded, err := Encode(long); err != nil || len(encoded) > MaxLogsBytes {
		t.Fatalf("300 short lines too long: %d", len(encoded))
	} else if _, err := Decode[Logs](encoded); err != nil {
		t.Fatal("300 short lines refused")
	}
}

func commandVectors(t *testing.T) [][]string {
	t.Helper()
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "commands.csv"))).ReadAll()
	if err != nil || len(rows) < 20 || strings.Join(rows[0], ",") != "field,value,valid" {
		t.Fatal("invalid command vectors")
	}
	kinds, outcomes := 0, 0
	for _, row := range rows[1:] {
		if row[2] != "true" {
			continue
		}
		switch row[0] {
		case "kind":
			kinds++
			if !CommandKind(row[1]).valid() {
				t.Errorf("kind %q", row[1])
			}
		case "outcome":
			outcomes++
			if !CommandOutcome(row[1]).valid() {
				t.Errorf("outcome %q", row[1])
			}
		}
	}
	if kinds != len(AllCommandKinds) || outcomes != len(AllCommandOutcomes) {
		t.Errorf("the vectors list %d kinds and %d outcomes", kinds, outcomes)
	}
	return rows[1:]
}
