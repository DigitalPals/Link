package gateway

import (
	"bytes"
	"crypto/tls"
	"encoding/csv"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// The owner's controls (device API section 4.10) from an empty slot to a
// removed pairing, with the route states each step shows.
func TestOwnerControls(t *testing.T) {
	r := newRig(t)
	empty := client.GatewayStatus{State: client.GatewayEmpty, Selected: client.GatewaySwitches{SMS: true},
		Calls: client.GatewayRouteOff, SMS: client.GatewayRouteOff}
	if st := r.Status(); st != empty || st.Validate() != nil {
		t.Fatalf("empty: %+v", st)
	}
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{SMS: ptr(true)}); code != client.ErrGatewayNotPaired || st != empty {
		t.Fatal("switches without a pairing")
	}
	if st, code := r.Remove(); code != "" || st != empty {
		t.Fatal("removing nothing")
	}

	// A new code replaces an open one; removal cancels it.
	first := r.invite()
	st := r.Status()
	if st.InvitationExpiresAt == nil || !st.InvitationExpiresAt.Equal(time.Unix(first.Expires, 0)) || st.Validate() != nil {
		t.Fatalf("invited: %+v", st)
	}
	second := r.invite()
	r.request(c.ClaimPath, first.Invite, wire(r.claim), 401)
	if st, code := r.Remove(); code != "" || st != empty {
		t.Fatal("cancel")
	}
	r.request(c.ClaimPath, second.Invite, wire(r.claim), 401)

	r.pair()
	if st := r.Status(); st.State != client.GatewayPaired || st.Pixel != nil || st.Calls != client.GatewayRouteOff || st.SMS != client.GatewayRouteOff {
		t.Fatalf("paired: %+v", st)
	}
	// Only the fields sent change. Calls stay unavailable: Link did not
	// select the Gateway's voice route.
	st, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true), SMS: ptr(true)})
	if code != "" || st.Switches != (client.GatewaySwitches{Calls: true, SMS: true}) ||
		st.Calls != client.GatewayRouteUnavailable || st.SMS != client.GatewayRouteOffline {
		t.Fatalf("switches: %+v %q", st, code)
	}
	report := ready(r.poll(200))
	report.SMS = c.NeedsPermission
	r.report(report, c.Routes{})
	if st := r.Status(); st.SMS != client.GatewayRouteNotReady || st.Pixel == nil || st.Pixel.SMS != client.GatewaySignalNeedsPermission || st.Validate() != nil {
		t.Fatalf("not ready: %+v", st)
	}
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	if st := r.Status(); st.SMS != client.GatewayRouteReady || st.Calls != client.GatewayRouteUnavailable {
		t.Fatalf("ready: %+v", st)
	}
	r.ticks += c.ReportTTL
	if st := r.Status(); st.SMS != client.GatewayRouteOffline || st.Pixel != nil {
		t.Fatalf("stale: %+v", st)
	}
	st, code = r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)})
	if code != "" || st.Switches != (client.GatewaySwitches{SMS: true}) {
		t.Fatal("partial update")
	}
	r.restart()
	if st := r.Status(); st.Switches != (client.GatewaySwitches{SMS: true}) {
		t.Fatal("switches lost on restart")
	}

	if st, code := r.Remove(); code != "" || st != empty {
		t.Fatal("remove")
	}
	r.poll(401)
	if st, code := r.Remove(); code != "" || st != empty {
		t.Fatal("remove twice")
	}
	r.restart()
	if r.Status() != empty {
		t.Fatal("removed pairing came back")
	}

	// A storage failure is reported, never hidden.
	r.pair()
	r.save = func(record) error { return io.ErrShortWrite }
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{SMS: ptr(true)}); code != client.ErrGatewayUnavailable || st.State != client.GatewayUnavailable || st.Validate() != nil {
		t.Fatal("failed save")
	}
	if _, code := r.Remove(); code != client.ErrGatewayUnavailable {
		t.Fatal("remove after failure")
	}
}

// Settings › Gateway shows when Link last accepted a report and the Gateway
// version in it, also after the report goes stale. Memory only: a restart
// starts without them, and removal, an ended pairing and a new pairing clear
// them. Only paired and legacy_trial show them.
func TestLastSeenAndVersion(t *testing.T) {
	r := newRig(t)
	// Link's clock is part way through a second: the status gives whole seconds.
	r.clock = r.clock.Truncate(time.Second).Add(700 * time.Millisecond)
	seen := func(state client.GatewayState, at time.Time, version string) {
		t.Helper()
		st := r.Status()
		got := time.Time{}
		if st.LastSeenAt != nil {
			got = *st.LastSeenAt
			if got.IsZero() || got.Location() != time.UTC || got.Nanosecond() != 0 {
				t.Fatalf("last seen %v", got)
			}
		}
		if st.State != state || !got.Equal(at) || st.AppVersion != version || st.Validate() != nil {
			t.Fatalf("%s: last seen %v version %q, want %s: %v %q", st.State, got, st.AppVersion, state, at, version)
		}
	}
	whole := func() time.Time { return time.Unix(r.clock.Unix(), 0).UTC() }
	versioned := func(version string) c.Report {
		report := ready(r.poll(200))
		report.Version = version
		return report
	}

	r.pair()
	seen(client.GatewayPaired, time.Time{}, "") // Not since the pairing.
	first := whole()
	r.report(versioned("0.9.4"), c.Routes{})
	seen(client.GatewayPaired, first, "0.9.4")
	if r.Status().Pixel == nil {
		t.Fatal("fresh report missing")
	}
	// Kept after the report goes stale and pixel is gone.
	r.clock = r.clock.Add(8 * time.Minute)
	r.ticks += c.ReportTTL
	if r.Status().Pixel != nil {
		t.Fatal("stale report shown")
	}
	seen(client.GatewayPaired, first, "0.9.4")
	// Only an accepted report counts: a malformed or superseded one doesn't.
	r.request(c.ReportPath, r.claim.Credential, []byte("{}"), 400)
	old := versioned("0.9.5")
	r.poll(200)
	r.request(c.ReportPath, r.claim.Credential, wire(old), 409)
	seen(client.GatewayPaired, first, "0.9.4")
	// A switch change keeps them: it is the same pairing.
	r.admin("sms on")
	seen(client.GatewayPaired, first, "0.9.4")
	// After a rollback to 0.9.3 its report carries no version.
	r.clock = r.clock.Add(time.Second)
	second := whole()
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	seen(client.GatewayPaired, second, "")
	// A restart starts without them, until the next report.
	r.restart()
	seen(client.GatewayPaired, time.Time{}, "")
	r.report(versioned("0.9.4-dev"), c.Routes{SMS: true})
	seen(client.GatewayPaired, whole(), "0.9.4-dev")
	// Removal clears them.
	if st, code := r.Remove(); code != "" || st.LastSeenAt != nil || st.AppVersion != "" || r.Slot.seen != (lastReport{}) {
		t.Fatalf("removed: %+v", st)
	}
	r.poll(401)

	// Never for an empty slot, an invitation or a claim, even if one were
	// held; and a new pairing starts without them.
	r.Slot.seen = lastReport{at: first, version: "0.9.4"}
	seen(client.GatewayEmpty, time.Time{}, "")
	i := r.invite()
	seen(client.GatewayInvited, time.Time{}, "")
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 202)
	seen(client.GatewayClaimed, time.Time{}, "")
	if _, code := r.Confirm(client.GatewayConfirmation{Code: r.Status().Claim.Code}); code != "" {
		t.Fatal(code)
	}
	seen(client.GatewayPaired, time.Time{}, "")

	// A changed SIM ends the pairing, and with it what was seen.
	r.report(versioned("0.9.4"), c.Routes{}) // A new pairing starts with both switches off.
	seen(client.GatewayPaired, whole(), "0.9.4")
	changed := versioned("0.9.4")
	changed.Selection = c.Changed
	r.request(c.ReportPath, r.claim.Credential, wire(changed), 401)
	seen(client.GatewayEmpty, time.Time{}, "")
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	seen(client.GatewayPaired, time.Time{}, "")

	// Unavailable shows nothing either.
	r.report(versioned("0.9.4"), c.Routes{})
	r.save = func(record) error { return io.ErrShortWrite }
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)}); code != client.ErrGatewayUnavailable {
		t.Fatal("failed save")
	}
	seen(client.GatewayUnavailable, time.Time{}, "")
}

// Without the Gateway selected for SMS, the switch is kept but the Pixel is
// told SMS is off and the route shows unavailable.
func TestVoiceOnlyStartup(t *testing.T) {
	r := &rig{T: t, dir: directory(t), cert: certificate(t), claim: c.Claim{Credential: randomToken(), Binding: randomToken()}, clock: time.Now(), voiceOnly: true}
	r.restart()
	r.pair()
	r.admin("sms on")
	if r.poll(200).Enabled != (c.Routes{}) {
		t.Fatal("SMS offered while not selected")
	}
	if st := r.Status(); st.Selected.SMS || !st.Switches.SMS || st.SMS != client.GatewayRouteUnavailable {
		t.Fatalf("%+v", st)
	}
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 409)
}

// A pairing from the retired supervised trial keeps its identity but never
// a route or a switch, until the owner removes it and pairs again.
func TestLegacySupervisedPairing(t *testing.T) {
	r := newRig(t)
	r.pair()
	next := r.Slot.pair
	next.Supervised, next.Spent = true, 3
	if err := r.save(next); err != nil {
		t.Fatal(err)
	}
	r.restart()
	var published []string
	v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: func(a, _ string) error {
		published = append(published, a)
		return nil
	}}
	if err := v.attach(); err != nil || published[len(published)-1] != "" {
		t.Fatal("legacy pairing published its account")
	}
	before, _ := os.ReadFile(filepath.Join(r.dir.Name(), "pairing.json"))
	st := r.Status()
	if st.State != client.GatewayLegacyTrial || st.Switches != (client.GatewaySwitches{}) || st.Validate() != nil {
		t.Fatalf("%+v", st)
	}
	if _, code := r.Invite(); code != client.ErrGatewayPaired {
		t.Fatal("code replaced a legacy pairing")
	}
	for _, req := range []client.GatewaySwitchesRequest{{Calls: ptr(true)}, {SMS: ptr(true)}, {Calls: ptr(false)}} {
		if _, code := r.SetSwitches(req); code != client.ErrGatewayNotPaired {
			t.Fatal("switch on a legacy pairing")
		}
	}
	for _, command := range []string{"calls on", "sms on", "sample"} {
		if _, err := r.Admin(command); err == nil {
			t.Fatal(command)
		}
	}
	// Its challenge is an ordinary one with both routes off: no trial window.
	// The poll decodes strictly, so the reply carries nothing more.
	r.sip = true
	challenge := r.poll(200)
	if challenge.Enabled != (c.Routes{}) {
		t.Fatal("legacy challenge")
	}
	if st := r.Status(); st.LastSeenAt != nil {
		t.Fatalf("legacy seen before a report: %+v", st)
	}
	r.report(ready(challenge), c.Routes{})
	r.request(c.VoicePath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 409)
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 409)
	// Gateway 0.9.0 reports no version; when it was last seen still shows.
	if st := r.Status(); st.Pixel == nil || st.Calls != client.GatewayRouteOff || st.SMS != client.GatewayRouteOff ||
		st.LastSeenAt == nil || !st.LastSeenAt.Equal(time.Unix(r.clock.Unix(), 0)) || st.AppVersion != "" || st.Validate() != nil {
		t.Fatalf("legacy routes: %+v", st)
	}
	if _, ok := v.Admit(); ok || r.SelectSMS().Health(t.Context()) == nil {
		t.Fatal("legacy route opened")
	}
	if after, _ := os.ReadFile(filepath.Join(r.dir.Name(), "pairing.json")); !bytes.Equal(before, after) {
		t.Fatal("legacy record rewritten")
	}
	// Fresh authorization: remove, then pair again with a new code.
	if st, code := r.Remove(); code != "" || st.State != client.GatewayEmpty {
		t.Fatal("remove legacy")
	}
	r.poll(401)
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	if r.Slot.pair.Supervised || r.Slot.pair.Spent != 0 {
		t.Fatal("new pairing inherited the trial")
	}
	r.admin("calls on")
	if published[len(published)-1] != r.Slot.pair.Account {
		t.Fatal("new pairing has no voice")
	}
	r.admin("sms on")
	r.report(ready(r.poll(200)), c.Routes{Calls: true, SMS: true})
}

// Poll is a plain poll for tests that only read the challenge.
func (r *rig) Poll() c.Challenge { return r.poll(200) }

// Each 0.8.0 pairing, started as the call service starts it, shows the
// state of its migration.csv row, keeps its switches and identity, and
// gets an account only when it had none.
func TestLegacyPairingsAtStartup(t *testing.T) {
	f, err := os.Open(legacyDir + "migration.csv")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	rows, err := csv.NewReader(f).ReadAll()
	if err != nil || len(rows) < 2 {
		t.Fatal("no migration vectors")
	}
	target := legacyTarget(t)
	for _, row := range rows[1:] {
		t.Run(row[0], func(t *testing.T) {
			dir := directory(t)
			path := installLegacy(t, dir, row[0], "pairing.json")
			before, _ := os.ReadFile(path)
			saved, err := load(path, target)
			if err != nil {
				// open fails, so Start fails: no listener, and GET /v1/gateway
				// shows unavailable.
				if row[2] != string(client.GatewayUnavailable) {
					t.Fatal(err)
				}
				return
			}
			s := &Slot{smsDir: dir, target: target, pair: saved, now: time.Now, elapsed: func() time.Duration { return time.Hour },
				save: func(next record) error { return persist(dir, path, next) }}
			var published []string
			v := &Voice{Slot: s, source: &fakeSource{}, publish: func(a, _ string) error {
				published = append(published, a)
				return nil
			}}
			s.mu.Lock()
			err = v.attach()
			s.mu.Unlock()
			s.SelectSMS()
			st := s.Status()
			onOff := map[bool]string{true: "on", false: "off"}
			if err != nil || string(st.State) != row[2] || onOff[st.Switches.Calls] != row[3] || onOff[st.Switches.SMS] != row[4] || st.Validate() != nil {
				t.Fatalf("%v %+v", err, st)
			}
			after, _ := os.ReadFile(path)
			reloaded, err := load(path, target)
			if err != nil || reloaded.Credential != saved.Credential || reloaded.Binding != saved.Binding ||
				reloaded.Enabled != saved.Enabled || reloaded.Supervised != saved.Supervised || reloaded.Spent != saved.Spent {
				t.Fatal("pairing changed")
			}
			switch {
			case row[5] == "kept" || st.State == client.GatewayEmpty:
				if !bytes.Equal(before, after) {
					t.Fatal("file rewritten")
				}
			case st.State == client.GatewayPaired:
				if !accountName.MatchString(reloaded.Account) {
					t.Fatal("no account for an ordinary pairing")
				}
			}
			want := ""
			if st.State == client.GatewayPaired && st.Switches.Calls {
				want = reloaded.Account
			}
			if published[len(published)-1] != want {
				t.Fatal("published account")
			}
		})
	}
}

// The call service's startup: the listener runs with no pairing, and its
// failure closes both routes.
func TestStartWithoutPairing(t *testing.T) {
	r := newRig(t)
	// A 0.8.0 pairing that predates SIP accounts gets one at startup.
	if err := r.save(record{Server: identity(r.target), Credential: digest(r.claim.Credential), Binding: digest(r.claim.Binding),
		Enabled: c.Routes{Calls: true}}); err != nil {
		t.Fatal(err)
	}
	r.restart()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	dir, err := os.Open(r.dir.Name())
	if err != nil {
		t.Fatal(err)
	}
	server := &http.Server{Handler: http.NotFoundHandler(), TLSConfig: &tls.Config{Certificates: []tls.Certificate{r.cert}}}
	var mu sync.Mutex
	var published []string
	voice := &VoiceSetup{Source: &fakeSource{}, Publish: func(a, _ string) error {
		mu.Lock()
		defer mu.Unlock()
		published = append(published, a)
		return nil
	}}
	s, stop, err := start(&listenerState{r.Slot, dir, server, listener}, voice)
	if err != nil {
		t.Fatal(err)
	}
	defer stop()
	st := s.Status()
	mu.Lock()
	last := published[len(published)-1]
	mu.Unlock()
	if s.Voice() == nil || st.State != client.GatewayPaired || st.Selected != (client.GatewaySwitches{Calls: true, SMS: true}) ||
		!accountName.MatchString(last) {
		t.Fatalf("%+v", st)
	}
	listener.Close() // The listener fails.
	deadline := time.Now().Add(5 * time.Second)
	for s.Status().State != client.GatewayUnavailable {
		if time.Now().After(deadline) {
			t.Fatal("listener failure ignored")
		}
		time.Sleep(time.Millisecond)
	}
	mu.Lock()
	last = published[len(published)-1]
	mu.Unlock()
	if last != "" || s.Routes() != (c.Routes{}) {
		t.Fatal("voice survived the listener")
	}
	if _, code := s.Invite(); code != client.ErrGatewayUnavailable {
		t.Fatal("invite without a listener")
	}
}

// Owner requests overlap with each other and with the Gateway's own
// requests. Every answer is one the slot could give, and the end state
// matches the last durable step.
func TestOverlappingOwnerRequests(t *testing.T) {
	r := newRig(t)
	var wg sync.WaitGroup
	var notices sync.Mutex
	r.Notify(func(client.GatewayChange, time.Time) {
		notices.Lock() // Never called with the slot locked.
		r.Status()
		notices.Unlock()
	})
	for n := range 10 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			claim := c.Claim{Credential: randomToken(), Binding: randomToken()}
			for range 20 {
				switch n % 5 {
				case 0:
					if out, code := r.Invite(); code == "" {
						i, err := c.Decode[c.Invitation]([]byte(out.Invitation))
						if err != nil {
							t.Error("invitation")
							return
						}
						r.exchange(c.ClaimPath, i.Invite, wire(claim), true)
					} else if code != client.ErrGatewayPaired {
						t.Error(code)
					}
				case 1:
					if _, code := r.Remove(); code != "" {
						t.Error(code)
					}
				case 2:
					if _, code := r.SetSwitches(client.GatewaySwitchesRequest{SMS: ptr(true)}); code != "" && code != client.ErrGatewayNotPaired {
						t.Error(code)
					}
				case 3:
					if st := r.Status(); st.Validate() != nil {
						t.Error(st)
					}
					r.SelectSMS().Health(t.Context())
				case 4:
					// The owner's tap races new codes, removals and claims.
					if st := r.Status(); st.Claim != nil {
						if _, code := r.Confirm(client.GatewayConfirmation{Code: st.Claim.Code}); code != "" && code != client.ErrGatewayNotClaimed {
							t.Error(code)
						}
					}
				}
			}
		}()
	}
	wg.Wait()
	st := r.Status()
	if st.Validate() != nil {
		t.Fatal(st)
	}
	r.mu.Lock()
	saved := r.Slot.pair
	r.mu.Unlock()
	r.restart()
	if r.Slot.pair != saved {
		t.Fatal("memory and disk differ")
	}
}
