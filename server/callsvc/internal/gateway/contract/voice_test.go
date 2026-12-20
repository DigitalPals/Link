package contract

import (
	"bytes"
	"encoding/csv"
	"encoding/json"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

func voiceRows(t *testing.T, name string) [][]string {
	t.Helper()
	rows, err := csv.NewReader(bytes.NewReader(fixture(t, "voice-"+name+".csv"))).ReadAll()
	if err != nil || len(rows) < 2 {
		t.Fatal("invalid voice vectors")
	}
	return rows[1:]
}

func TestVoiceProfile(t *testing.T) {
	profile := message[VoiceProfile](t, "voice")
	claim := message[Claim](t, "claim")
	if !profile.Matches(claim) || profile.Matches(Claim{Credential: claim.Credential, Binding: profile.Password}) ||
		profile.Matches(Claim{Credential: profile.Password, Binding: claim.Binding}) {
		t.Fatal("wrong pairing or reused credential")
	}

	raw := string(fixture(t, "voice.json"))
	for _, bad := range []string{
		strings.Replace(raw, profile.Account, "pixel-1", 1),
		strings.Replace(raw, profile.Account, strings.ToUpper(profile.Account), 1),
		strings.Replace(raw, string(profile.Password), string(profile.Binding), 1),
		strings.Replace(raw, string(profile.Password), string(profile.Password)+"=", 1),
		strings.Replace(raw, "}", `,"host":"192.168.10.2"}`, 1),
		strings.Replace(raw, "{", `{"account":"extra",`, 1),
		strings.Replace(raw, "password", "Password", 1),
	} {
		if got, err := Decode[VoiceProfile]([]byte(bad)); err != ErrInvalid || got != (VoiceProfile{}) {
			t.Fatal("invalid voice profile accepted")
		}
	}

	properties := map[string]string{}
	for line := range strings.SplitSeq(string(fixture(t, "voice.properties")), "\n") {
		key, value, ok := strings.Cut(line, "=")
		if !ok || properties[key] != "" {
			t.Fatal("invalid voice property")
		}
		properties[key] = value
	}
	for key, want := range map[string]string{
		"path": VoicePath, "port": strconv.Itoa(SIPPort), "registerSeconds": strconv.Itoa(RegisterSeconds),
		"incoming": IncomingTarget, "caller": CallerHeader, "codecs": VoiceCodecs,
	} {
		if properties[key] != want {
			t.Errorf("voice profile mismatch: %s", key)
		}
	}
}

func TestVoiceProvisioningPrecedesRegistration(t *testing.T) {
	ch := message[Challenge](t, "challenge")
	report := message[Report](t, "report")
	if ch.CanProvisionVoice(true, true, &report, 0) {
		t.Fatal("calls disabled")
	}
	ch.Enabled.Calls = true
	if !ch.CanProvisionVoice(true, true, &report, 0) || ch.Eligible(true, &report, 0).Calls {
		t.Fatal("registration must be possible before calls are eligible")
	}
	if ch.CanProvisionVoice(false, true, &report, 0) || ch.CanProvisionVoice(true, false, &report, 0) ||
		ch.CanProvisionVoice(true, true, nil, 0) || ch.CanProvisionVoice(true, true, &report, ReportTTL) {
		t.Fatal("profile available without selection and fresh confirmed pairing")
	}
	report.Selection = Changed
	if ch.CanProvisionVoice(true, true, &report, 0) {
		t.Fatal("changed SIM authorized")
	}
}

func TestVoicePreflight(t *testing.T) {
	ch := message[Challenge](t, "challenge")
	ch.Enabled = Routes{Calls: true, SMS: true}
	report := message[Report](t, "report")
	report.IncomingSIP = Ready
	for _, row := range voiceRows(t, "preflight") {
		// Link only receives the Pixel's preflight signal, never live media evidence.
		report.Audio = Signal(row[3])
		want := Routes{Calls: row[4] == "true", SMS: true}
		if got := ch.Eligible(true, &report, 0); got != want {
			t.Errorf("%s: got %+v", row[0], got)
		}
	}
}

func TestVoiceAdmission(t *testing.T) {
	account := message[VoiceProfile](t, "voice").Account
	for _, r := range voiceRows(t, "admission") {
		lifetime, err := strconv.Atoi(r[5])
		age, ageErr := strconv.Atoi(r[6])
		if err != nil || ageErr != nil {
			t.Fatal("invalid expiry vector")
		}
		reg := Registration{
			Account: account, Authenticated: r[4] == "true", LifetimeSeconds: lifetime,
			Age: time.Duration(age) * time.Millisecond, Reachable: true,
		}
		if r[3] != "true" {
			reg.Account = "pixel-" + strings.Repeat("0", 32)
		}
		registered := Registered(account, []Registration{reg})
		for _, sms := range []bool{false, true} {
			routes := Routes{Calls: r[2] == "true", SMS: sms}
			if got := routes.AdmitCall(r[1] == "true", registered, r[7] == "true"); got != Admission(r[8]) {
				t.Errorf("%s: got %s", r[0], got)
			}
		}
	}
	reg := Registration{Account: account, Authenticated: true, LifetimeSeconds: RegisterSeconds}
	if Registered(account, []Registration{reg}) {
		t.Fatal("unreachable contact passed")
	}
	reg.Reachable = true
	if Registered(account, nil) || Registered(account, []Registration{reg, reg}) {
		t.Fatal("missing or multiple contacts passed")
	}
	for _, age := range []time.Duration{-1, 30*time.Second - 1, 30 * time.Second} {
		reg.QualifyAge = age
		if Registered(account, []Registration{reg}) != (age >= 0 && age < 30*time.Second) {
			t.Fatal("qualification age not enforced")
		}
	}
	reg.Account = ""
	if reg.Current("") {
		t.Fatal("empty account passed")
	}
}

func TestVoiceNumbers(t *testing.T) {
	for _, r := range voiceRows(t, "target") {
		if DialTarget(r[1]) != (r[2] == "true") {
			t.Error(r[0])
		}
	}
	for _, r := range voiceRows(t, "caller") {
		got := IncomingCaller(r[3])
		if got.Presentation != client.Presentation(r[4]) || got.Number != r[5] {
			t.Error(r[0])
		}
	}
	for _, bad := range []string{"", "anonymous", "0612345678", "+31612345678\r\n", "restricted,+31612345678"} {
		if IncomingCaller(bad) != (client.RemoteParty{Presentation: client.PresentationUnavailable}) {
			t.Fatal("malformed caller exposed a number")
		}
	}
}

// Use the same ringing, losing-device and cancelled views both Link apps decode.
func TestVoiceClientCompatibility(t *testing.T) {
	for _, name := range []string{"ringing", "answered_elsewhere", "caller_cancelled"} {
		raw, err := os.ReadFile("../../../api/fixtures/call_inbound_" + name + ".json")
		var view client.CallView
		if err != nil || json.Unmarshal(raw, &view) != nil || view.Validate() != nil {
			t.Fatal("invalid client fixture")
		}
		if view.Device.ShouldRing() != (name == "ringing") {
			t.Fatal("unexpected ring state")
		}
		for _, r := range voiceRows(t, "caller") {
			view.Remote = IncomingCaller(r[3])
			if view.Validate() != nil {
				t.Errorf("%s: caller incompatible with %s", r[0], name)
			}
		}
	}
	for _, r := range voiceRows(t, "flows") {
		direction := client.Direction(r[1])
		states := strings.Fields(r[2])
		state := client.InitialState(direction)
		if len(states) == 0 || state != client.CallState(states[0]) {
			t.Fatalf("%s: invalid first state", r[0])
		}
		for _, next := range states[1:] {
			if !client.ValidTransition(direction, state, client.CallState(next)) {
				t.Fatalf("%s: invalid client transition", r[0])
			}
			state = client.CallState(next)
		}
		reason := client.EndReason(r[3])
		if !client.ValidEndReason(direction, state, reason) ||
			client.HistoryOutcomeFor(direction, reason, state == client.StateConnected, false) != client.HistoryOutcome(r[4]) {
			t.Errorf("%s: incompatible call outcome", r[0])
		}
	}
}
