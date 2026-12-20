package gateway

import (
	"context"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

type fakeSource struct{ peer, id string }

func (f *fakeSource) Check(string, func() time.Duration) (string, string) { return f.peer, f.id }

func TestVoicePrivateExchange(t *testing.T) {
	r := newRig(t)
	req := wire(c.Poll{Binding: r.claim.Binding})
	profile := func(want int) []byte { return r.request(c.VoicePath, r.claim.Credential, req, want) }
	profile(401)
	i := r.invite()
	profile(401)
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 202)
	profile(401) // claimed, not yet confirmed by the owner
	if _, code := r.Confirm(client.GatewayConfirmation{Code: string(r.claim.Confirmation(i.Pin))}); code != "" {
		t.Fatal(code)
	}
	profile(409) // paired, switched off and not selected
	r.admin("calls on")
	r.admin("sms on")
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	profile(409) // not selected
	var published string
	source := &fakeSource{}
	attach := func() *Voice {
		v := &Voice{Slot: r.Slot, source: source, publish: func(a, p string) error { published = a; return nil }}
		if err := v.attach(); err != nil {
			t.Fatal(err)
		}
		return v
	}
	v := attach()
	profile(409)
	report := ready(r.poll(200))
	profile(409)
	report.IncomingSIP = c.Unknown
	report.Audio = c.Unknown
	r.report(report, c.Routes{SMS: true})
	raw := profile(200)
	got, err := c.Decode[c.VoiceProfile](raw)
	if err != nil || !got.Matches(r.claim) || got.Account != published || got.Password == r.target.Pin {
		t.Fatal("profile")
	}
	source.peer, source.id = "192.168.10.5:32000", "one"
	if _, ok := v.Admit(); ok {
		t.Fatal("profile authorized calls")
	}
	both := c.Routes{Calls: true, SMS: true}
	r.report(ready(r.poll(200)), both)
	line, ok := v.Admit()
	if !ok || line.Account != published || line.Contact != "one" {
		t.Fatal("admission")
	}
	source.id = "two"
	if _, ok := v.Admit(); ok {
		t.Fatal("moved contact")
	}
	if r.Routes().Calls {
		t.Fatal("contact restored without exchange")
	}
	r.report(ready(r.poll(200)), both)
	r.request(c.VoicePath, randomToken(), req, 401)
	r.request(c.VoicePath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
	if r.Routes() != (c.Routes{SMS: true}) {
		t.Fatal("voice failure changed texts or retained calling")
	}
	r.report(ready(r.poll(200)), both)
	r.request(c.VoicePath, r.claim.Credential, []byte("{}"), 400)
	if r.Routes() != (c.Routes{SMS: true}) {
		t.Fatal("invalid voice request affected texts")
	}
	r.ticks += c.ReportTTL
	profile(409)
	r.restart()
	v = attach()
	profile(409)
	r.report(ready(r.poll(200)), both)
	if string(profile(200)) != string(raw) {
		t.Fatal("account changed on restart")
	}
	for _, val := range []string{string(got.Password), got.Account, source.peer} {
		if strings.Contains(r.admin("status"), val) {
			t.Fatal("status disclosed a private value")
		}
	}
	r.admin("calls off")
	if published != "" || v.Alive(line) {
		t.Fatal("disable retained identity")
	}
	profile(409)
	r.admin("calls on")
	r.admin("revoke")
	profile(401)
	if registered, _ := v.TrunkRegistered(context.Background()); registered || published != "" {
		t.Fatal("account survived revocation")
	}
	r.pair()
	r.restart()
	v = attach()
	if v.Account() == got.Account || v.pair.Password == string(got.Password) {
		t.Fatal("reused identity")
	}
}

func TestVoiceFailedPublicationStaysOff(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	active := false
	v := &Voice{Slot: r.Slot, source: &fakeSource{}, publish: func(a, p string) error {
		active = a != ""
		if active {
			return errUnavailable
		}
		return nil
	}}
	if err := v.attach(); err != nil {
		t.Fatal(err)
	}
	if _, err := r.Admin("calls on"); err == nil || active || v.provisioned {
		t.Fatal("failed activation remained published")
	}
	r.restart()
	if r.Slot.pair.Enabled != (c.Routes{SMS: true}) {
		t.Fatal("failed activation changed the saved switches")
	}
}

func TestVoiceAdmissionDuringPoll(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("calls on")
	r.admin("sms on")
	source := &fakeSource{"192.168.10.5:32000", "one"}
	v := &Voice{Slot: r.Slot, source: source, publish: func(string, string) error { return nil }}
	if err := v.attach(); err != nil {
		t.Fatal(err)
	}
	both := c.Routes{Calls: true, SMS: true}
	r.report(ready(r.poll(200)), both)
	line, ok := v.Admit()
	if !ok {
		t.Fatal("initial admission")
	}
	for range 3 {
		r.ticks += 10 * time.Second
		next := r.poll(200)
		// The engine checks this same line again after a client join and
		// just before answer, even while the Pixel is sampling readiness.
		if current, ok := v.Admit(); !ok || current != line || r.Routes() != both {
			t.Fatal("routine poll interrupted readiness")
		}
		r.request(c.VoicePath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 200)
		r.report(ready(next), both)
	}

	// A real loss during polling still closes admission immediately.
	next := r.poll(200)
	source.peer = ""
	if _, ok := v.Admit(); ok || !r.Routes().SMS {
		t.Fatal("failed contact check did not close only voice")
	}
	source.peer = line.Peer
	r.report(ready(next), c.Routes{SMS: true})
	r.report(ready(r.poll(200)), both)

	// A contact change between poll and report remains significant even
	// when the preceding report expires partway through the exchange.
	r.ticks += 10 * time.Second
	next = r.poll(200)
	if _, ok := v.Admit(); !ok {
		t.Fatal("fresh poll interrupted admission")
	}
	r.ticks += 20 * time.Second
	if r.Routes() != (c.Routes{}) {
		t.Fatal("stale report authorized a call")
	}
	source.id = "two"
	if registered, _ := v.TrunkRegistered(context.Background()); !registered {
		t.Fatal("replacement contact missing")
	}
	r.report(ready(next), c.Routes{SMS: true})
	r.report(ready(r.poll(200)), both)
}

// Link selects the voice route at startup, before any pairing. The claim
// makes the SIP account; Asterisk gets it only while calls are on, and a
// new pairing brings a new account without a restart.
func TestVoiceSelectedBeforePairing(t *testing.T) {
	r := newRig(t)
	var published []string
	v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: func(a, p string) error {
		published = append(published, a)
		return nil
	}}
	if err := v.attach(); err != nil || r.Slot.pair != (record{}) || len(published) != 1 || published[0] != "" {
		t.Fatal("attach without a pairing")
	}
	if v.CallsEnabled() {
		t.Fatal("calls enabled without a pairing")
	}
	if st := r.Status(); st.State != client.GatewayEmpty || st.Selected != (client.GatewaySwitches{Calls: true, SMS: true}) ||
		st.Calls != client.GatewayRouteOff || st.SMS != client.GatewayRouteOff {
		t.Fatalf("status %+v", st)
	}
	r.pair()
	first := r.Slot.pair.Account
	if !accountName.MatchString(first) || r.Slot.pair.Password == "" || published[len(published)-1] != "" {
		t.Fatal("account not made at claim, or published while calls are off")
	}
	if v.CallsEnabled() {
		t.Fatal("calls enabled while switch is off")
	}
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)}); code != "" || !st.Switches.Calls ||
		st.Calls != client.GatewayRouteOffline || published[len(published)-1] != first {
		t.Fatalf("calls on: %+v %q", st, code)
	}
	if !v.CallsEnabled() {
		t.Fatal("calls not enabled after switching on")
	}
	r.sip = true
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	if st := r.Status(); st.Calls != client.GatewayRouteReady || st.Pixel == nil || st.Pixel.Selection != client.GatewaySelectionMatched {
		t.Fatalf("ready: %+v", st)
	}
	if _, ok := v.Admit(); !ok {
		t.Fatal("admission")
	}
	if st, code := r.Remove(); code != "" || st.State != client.GatewayEmpty || published[len(published)-1] != "" {
		t.Fatal("removal kept the account")
	}
	if _, ok := v.Admit(); ok || v.CallsEnabled() {
		t.Fatal("admitted or enabled after removal")
	}
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	if r.Slot.pair.Account == first {
		t.Fatal("reused account")
	}
	r.admin("calls on")
	if published[len(published)-1] != r.Slot.pair.Account || r.Slot.voice != v {
		t.Fatal("new pairing needs a restart")
	}
}

func ptr[T any](v T) *T { return &v }
