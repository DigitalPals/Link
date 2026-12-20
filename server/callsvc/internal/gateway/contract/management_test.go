package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

func clientFixture(t *testing.T, name string, v any) {
	t.Helper()
	raw, err := os.ReadFile("../../../api/fixtures/" + name)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		t.Fatalf("%s: %v", name, err)
	}
}

// The Link app shows the invitation as text to type on the Pixel. It is
// exactly the Gateway contract's invitation, byte for byte, and the device
// API's expiry is that invitation's deadline.
func TestInvitationText(t *testing.T) {
	var answer client.GatewayInvitation
	clientFixture(t, "gateway_invitation_response.json", &answer)
	want := fixture(t, "invitation.json")
	if answer.Invitation != string(want) {
		t.Fatal("the invitation text is not the Gateway invitation")
	}
	i, err := Decode[Invitation]([]byte(answer.Invitation))
	if err != nil {
		t.Fatal("the invitation text is not an ordinary invitation")
	}
	if !answer.ExpiresAt.Equal(time.Unix(i.Expires, 0)) {
		t.Fatal("expires_at is not the invitation's deadline")
	}
	if client.GatewayInvitationTTL != InviteTTL || client.GatewayReportTTL != ReportTTL || client.GatewayNameMaxRunes != MaxNameRunes {
		t.Fatal("the device API and the Gateway contract disagree on time limits")
	}
	// The text is the invitation unchanged, so it must fit the
	// Gateway's own message limit with room for any valid host and port.
	longest := i
	longest.Host, longest.Port, longest.Expires = "192.168.255.255", 65535, 1<<53
	raw, err := Encode(longest)
	if err != nil || len(raw) > MaxBytes {
		t.Fatal("an invitation can exceed the message limit")
	}
}

// The device API shows the Gateway's own report values unchanged.
func TestStatusUsesGatewayValues(t *testing.T) {
	selections := []Selection{Matched, Missing, Changed, Unverified}
	signals := []Signal{Ready, Unknown, Unavailable, NeedsPermission, NeedsUnlock}
	if len(selections) != len(client.AllGatewaySelections) || len(signals) != len(client.AllGatewaySignals) {
		t.Fatal("value lists differ in length")
	}
	for i, s := range selections {
		if !s.valid() || string(client.AllGatewaySelections[i]) != string(s) {
			t.Errorf("selection %s differs", s)
		}
	}
	for i, s := range signals {
		if !s.valid() || string(client.AllGatewaySignals[i]) != string(s) {
			t.Errorf("signal %s differs", s)
		}
	}
	// The paired example agrees with the Gateway's eligibility rule.
	var status client.GatewayStatus
	clientFixture(t, "gateway_status_paired.json", &status)
	p := status.Pixel
	report := Report{Nonce: message[Challenge](t, "challenge").Nonce, Selection: Selection(p.Selection), Network: Signal(p.Network),
		IncomingSIP: Signal(p.IncomingSIP), Audio: Signal(p.Audio), SMS: Signal(p.SMS)}
	ch := Challenge{Nonce: report.Nonce, Enabled: Routes{Calls: status.Switches.Calls, SMS: status.Switches.SMS}}
	got := ch.Eligible(true, &report, time.Duration(p.AgeSeconds)*time.Second)
	if (status.Calls == client.GatewayRouteReady) != got.Calls || (status.SMS == client.GatewayRouteReady) != got.SMS {
		t.Fatalf("example routes %s/%s, Gateway rule %+v", status.Calls, status.SMS, got)
	}
	if !slices.Contains(client.AllGatewayStates, status.State) {
		t.Fatal("unknown state")
	}
}

// Challenge.Management is the challenge's last optional field, sent only on
// negotiated non-legacy pairings. Present wire objects are decoded strictly
// and never affect call or SMS route eligibility.
func TestChallengeManagement(t *testing.T) {
	if ReadsManagement != "management" || AcceptsManagement != "management" || !strings.HasSuffix(AcceptsAll, ","+AcceptsManagement) {
		t.Fatalf("tokens/accepts %q %q %q", ReadsManagement, AcceptsManagement, AcceptsAll)
	}
	if r := Reads([]string{"charge-limit,command,management"}); !r[ReadsManagement] || !r[ReadsCommand] || !r[ReadsChargeLimit] {
		t.Fatalf("reads %v", r)
	}

	mgmt := `,"management":{"revision":"0123456789abcdef","silent":true,"screen":true,"media":false}`
	base := strings.TrimSuffix(string(fixture(t, "challenge.json")), "}")
	withLimit := strings.TrimSuffix(string(fixture(t, "challenge-charge-limit.json")), "}")
	withCmd := strings.TrimSuffix(string(fixture(t, "challenge-command.json")), "}")

	for _, raw := range []string{
		base + mgmt + "}",
		withLimit + mgmt + "}",
		withCmd + mgmt + "}",
		base + `,"management":{"revision":"0000000000000000","silent":false,"screen":false,"media":false}}`,
	} {
		ch, err := Decode[Challenge]([]byte(raw))
		if err != nil || ch.Management == nil {
			t.Fatalf("%s refused: %v", raw, err)
		}
		again, err := Encode(ch)
		if err != nil || string(again) != raw {
			t.Fatalf("re-encoded %s, want %s (%v)", again, raw, err)
		}
		if len(again) > MaxBytes {
			t.Fatalf("challenge too long: %d", len(again))
		}
	}

	raw := withCmd + mgmt + "}"
	for _, bad := range []string{
		// Must come last, after command and chargeLimit.
		strings.Replace(raw, `,"command":{"id":"0f1e2d3c4b5a6978","kind":"restart"}`+mgmt, mgmt+`,"command":{"id":"0f1e2d3c4b5a6978","kind":"restart"}`, 1),
		strings.Replace(withLimit+mgmt+"}", `,"chargeLimit":80`+mgmt, mgmt+`,"chargeLimit":80`, 1),
		// Null, empty, missing fields, wrong order, extra/duplicate/case keys, bad revision, wrong types.
		base + `,"management":null}`,
		base + `,"management":{}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":true,"screen":true}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcdef","screen":true,"media":false}}`,
		base + `,"management":{"silent":true,"screen":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcdef","screen":true,"silent":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":true,"screen":true,"media":false,"extra":true}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":false,"silent":true,"screen":true,"media":false}}`,
		base + `,"management":{"Revision":"0123456789abcdef","silent":true,"screen":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789ABCDEF","silent":true,"screen":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcde","silent":true,"screen":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":1,"screen":true,"media":false}}`,
		base + `,"management":{"revision":"0123456789abcdef","silent":true,"screen":true,"media":null}}`,
	} {
		if got, err := Decode[Challenge]([]byte(bad)); err != ErrInvalid || got != (Challenge{}) {
			t.Fatalf("%s accepted", bad)
		}
	}

	// Never changes route eligibility.
	ch, err := Decode[Challenge]([]byte(base + mgmt + "}"))
	if err != nil {
		t.Fatal(err)
	}
	ch.Enabled = Routes{Calls: true, SMS: true}
	plain := ch
	plain.Management = nil
	r := message[Report](t, "report")
	r.IncomingSIP, r.Audio = Ready, Ready
	if ch.Eligible(true, &r, 0) != plain.Eligible(true, &r, 0) {
		t.Fatal("challenge management changed route eligibility")
	}
}

// Report.Management is appended last after missed with the exact same schema
// and key order as the nested device API report. Present wire objects are
// checked strictly; management state or revision mismatch never changes route
// eligibility.
func TestReportManagement(t *testing.T) {
	// Verify exact schema parity with gateway_status_managed.json's nested report.
	var status client.GatewayStatus
	clientFixture(t, "gateway_status_managed.json", &status)
	if status.Management == nil || status.Management.Report == nil {
		t.Fatal("gateway_status_managed.json missing management.report")
	}
	apiReportBytes, err := json.Marshal(status.Management.Report)
	if err != nil {
		t.Fatal(err)
	}
	wantReport := `{"revision":"0123456789abcdef","silent":"applied","screen":"changed","media":"off","consent":true,"root":true,"unlocked":true,"spam":false,"standby":false,"display":"off","screen_on_s":90,"wakes":3,"power":"ok","temp_deci_c":264}`
	if string(apiReportBytes) != wantReport {
		t.Fatalf("API report bytes:\ngot:  %s\nwant: %s", apiReportBytes, wantReport)
	}

	entry := `,"management":` + wantReport
	plain := strings.TrimSuffix(string(fixture(t, "report.json")), "}")
	withMissed := strings.TrimSuffix(string(fixture(t, "report-missed.json")), "}")
	withSpam := strings.TrimSuffix(string(fixture(t, "report-spam.json")), "}")
	withCmd := strings.TrimSuffix(string(fixture(t, "report-command.json")), "}")
	noTemp := `,"management":{"revision":"0123456789abcdef","silent":"off","screen":"pending","media":"unavailable","consent":false,"root":false,"unlocked":false,"spam":true,"standby":true,"display":"doze","screen_on_s":0,"wakes":2147483647,"power":"draining"}`
	edgeTemp := `,"management":{"revision":"ffffffffffffffff","silent":"applied","screen":"changed","media":"off","consent":true,"root":true,"unlocked":true,"spam":false,"standby":false,"display":"unknown","screen_on_s":2147483647,"wakes":0,"power":"unplugged","temp_deci_c":-500}`
	maxTemp := `,"management":{"revision":"0000000000000000","silent":"off","screen":"off","media":"off","consent":false,"root":false,"unlocked":false,"spam":false,"standby":false,"display":"on","screen_on_s":0,"wakes":0,"power":"hot","temp_deci_c":1000}`
	zeroTemp := `,"management":{"revision":"0000000000000000","silent":"off","screen":"off","media":"off","consent":false,"root":false,"unlocked":false,"spam":false,"standby":false,"display":"on","screen_on_s":0,"wakes":0,"power":"unknown","temp_deci_c":0}`

	for _, ok := range []string{
		plain + entry + "}",
		withMissed + entry + "}",
		withSpam + entry + "}",
		withCmd + entry + "}",
		plain + noTemp + "}",
		plain + edgeTemp + "}",
		plain + maxTemp + "}",
		plain + zeroTemp + "}",
	} {
		dec, err := Decode[Report]([]byte(ok))
		if err != nil || dec.Management == nil {
			t.Fatalf("%s refused: %v", ok, err)
		}
		again, err := Encode(dec)
		if err != nil || string(again) != ok {
			t.Fatalf("%s re-encoded as %s", ok, again)
		}
		if len(again) > MaxBytes {
			t.Fatalf("encoded report exceeds 1024 bytes: %d", len(again))
		}
	}

	// Verify wire ManagementReport converts identically to API GatewayManagementReport.
	dec, err := Decode[Report]([]byte(withMissed + entry + "}"))
	if err != nil {
		t.Fatal(err)
	}
	convertedBytes, err := json.Marshal(dec.Management.Client())
	if err != nil || !bytes.Equal(convertedBytes, apiReportBytes) {
		t.Fatalf("wire->API conversion mismatch: %s vs %s", convertedBytes, apiReportBytes)
	}
	// Mutating the converted copy's temp_deci_c does not mutate the wire report.
	cRep := dec.Management.Client()
	*cRep.TempDeciC = 999
	if *dec.Management.TempDeciC != 264 {
		t.Fatal("Client() aliased TempDeciC pointer")
	}

	// Strict rejection tests: order, missing required fields (including false/0),
	// extra/duplicate/case keys, null, non-canonical numbers, out-of-range, bad enums.
	missed := `,"missed":{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}`
	full := withMissed + entry + "}"
	withBody := func(body string) string { return plain + `,"management":` + body + "}" }
	badCases := []string{
		// Must come last, after missed.
		strings.Replace(full, missed+entry, entry+missed, 1),
		strings.Replace(plain+entry+"}", `"sms":"ready"`+entry, `"sms":"ready","version":"0.18.0"`+entry, 1) + " ",
		strings.Replace(withCmd+entry+"}", `,"command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}`+entry, entry+`,"command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}`, 1),
		// Null, empty.
		plain + `,"management":null}`,
		plain + `,"management":{}}`,
		// Missing each required field (including false booleans and integer counters).
		withBody(strings.Replace(wantReport, `"revision":"0123456789abcdef",`, "", 1)),
		withBody(strings.Replace(wantReport, `"silent":"applied",`, "", 1)),
		withBody(strings.Replace(wantReport, `"screen":"changed",`, "", 1)),
		withBody(strings.Replace(wantReport, `"media":"off",`, "", 1)),
		withBody(strings.Replace(wantReport, `"consent":true,`, "", 1)),
		withBody(strings.Replace(wantReport, `"root":true,`, "", 1)),
		withBody(strings.Replace(wantReport, `"unlocked":true,`, "", 1)),
		withBody(strings.Replace(wantReport, `"spam":false,`, "", 1)),
		withBody(strings.Replace(wantReport, `"standby":false,`, "", 1)),
		withBody(strings.Replace(wantReport, `"display":"off",`, "", 1)),
		withBody(strings.Replace(wantReport, `"screen_on_s":90,`, "", 1)),
		withBody(strings.Replace(wantReport, `"wakes":3,`, "", 1)),
		withBody(strings.Replace(wantReport, `"power":"ok",`, "", 1)),
		// Wrong order, extra field, duplicate key, wrong case, null optional field.
		withBody(strings.Replace(wantReport, `"silent":"applied","screen":"changed"`, `"screen":"changed","silent":"applied"`, 1)),
		withBody(strings.Replace(wantReport, `"screen_on_s":90,"wakes":3`, `"wakes":3,"screen_on_s":90`, 1)),
		withBody(strings.Replace(wantReport, `"temp_deci_c":264}`, `"temp_deci_c":264,"extra":1}`, 1)),
		withBody(strings.Replace(wantReport, `"wakes":3`, `"wakes":3,"wakes":3`, 1)),
		withBody(strings.Replace(wantReport, `"power":"ok"`, `"Power":"ok"`, 1)),
		withBody(strings.Replace(wantReport, `"temp_deci_c":264`, `"temp_deci_c":null`, 1)),
		// Out of range, bad enums, bad revision, non-canonical numbers.
		withBody(strings.Replace(wantReport, `"revision":"0123456789abcdef"`, `"revision":"0123456789ABCDEF"`, 1)),
		withBody(strings.Replace(wantReport, `"revision":"0123456789abcdef"`, `"revision":"01234567"`, 1)),
		withBody(strings.Replace(wantReport, `"silent":"applied"`, `"silent":"unknown"`, 1)),
		withBody(strings.Replace(wantReport, `"display":"off"`, `"display":"dim"`, 1)),
		withBody(strings.Replace(wantReport, `"power":"ok"`, `"power":"charging"`, 1)),
		withBody(strings.Replace(wantReport, `"screen_on_s":90`, `"screen_on_s":-1`, 1)),
		withBody(strings.Replace(wantReport, `"screen_on_s":90`, `"screen_on_s":2147483648`, 1)),
		withBody(strings.Replace(wantReport, `"wakes":3`, `"wakes":-1`, 1)),
		withBody(strings.Replace(wantReport, `"wakes":3`, `"wakes":2147483648`, 1)),
		withBody(strings.Replace(wantReport, `"temp_deci_c":264`, `"temp_deci_c":-501`, 1)),
		withBody(strings.Replace(wantReport, `"temp_deci_c":264`, `"temp_deci_c":1001`, 1)),
		withBody(strings.Replace(wantReport, `"screen_on_s":90`, `"screen_on_s":90.0`, 1)),
		withBody(strings.Replace(wantReport, `"wakes":3`, `"wakes":"3"`, 1)),
	}
	for _, bad := range badCases {
		if got, err := Decode[Report]([]byte(bad)); err != ErrInvalid || got != (Report{}) {
			t.Fatalf("%s accepted", bad)
		}
	}

	// Realistic report with all non-call optional fields + management fits in 1024 bytes.
	rFull := message[Report](t, "report-missed")
	rFull.Observation = message[Report](t, "observation").Observation
	rFull.Management = dec.Management
	if encoded, err := Encode(rFull); err != nil || len(encoded) > MaxBytes {
		t.Fatalf("full report with management exceeded MaxBytes: len=%d err=%v", len(encoded), err)
	} else if _, err := Decode[Report](encoded); err != nil {
		t.Fatalf("full report with management refused: %v", err)
	}

	// Management mismatch or unavailable/unconsented states never affect route eligibility.
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	ch.Management = &Management{Revision: "0123456789abcdef", Silent: true, Screen: true, Media: true}
	rep := message[Report](t, "report")
	rep.IncomingSIP, rep.Audio = Ready, Ready
	rep.Management = &ManagementReport{
		Revision: "fedcba9876543210", // mismatched revision
		Silent:   client.GatewayManagementUnavailable,
		Screen:   client.GatewayManagementChanged,
		Media:    client.GatewayManagementPending,
		Consent:  false, Root: false, Unlocked: false, Spam: false, Standby: false,
		Display: client.GatewayDisplayOn, ScreenOnS: 500, Wakes: 42, Power: client.GatewayPowerHot,
	}
	without := rep
	without.Management = nil
	if got := ch.Eligible(true, &rep, 0); got != (Routes{Calls: true, SMS: true}) || got != ch.Eligible(true, &without, 0) {
		t.Fatalf("management mismatch affected eligibility: %+v", got)
	}
}
