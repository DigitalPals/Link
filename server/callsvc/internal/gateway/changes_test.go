package gateway

import (
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// asterisk stands in for the reload of the Pixel's SIP account. A failed
// reload leaves Asterisk holding what it had.
type asterisk struct {
	mu       sync.Mutex
	fail     bool
	loaded   string
	attempts int
}

func (a *asterisk) publish(account, _ string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.attempts++
	if a.fail {
		return io.ErrUnexpectedEOF
	}
	a.loaded = account
	return nil
}

func (a *asterisk) set(fail bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fail = fail
}

func (a *asterisk) state() (string, int) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.loaded, a.attempts
}

func (r *rig) voiced(a *asterisk) *Voice {
	r.Helper()
	v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: a.publish}
	r.mu.Lock()
	err := v.attach()
	r.mu.Unlock()
	if err != nil {
		r.Fatal(err)
	}
	return v
}

func (r *rig) saved() record {
	r.Helper()
	saved, err := load(filepath.Join(r.dir.Name(), "pairing.json"), r.target)
	if err != nil {
		r.Fatal(err)
	}
	return saved
}

// When Asterisk doesn't reload, turning calls on is undone, while turning
// them off and removing the Gateway are kept and reported as failures until
// a retry drops the old account from Asterisk.
func TestAsteriskCleanup(t *testing.T) {
	r := newRig(t)
	a := &asterisk{}
	v := r.voiced(a)
	r.pair()
	account := r.Slot.pair.Account

	a.set(true)
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true), SMS: ptr(true)}); code != client.ErrGatewayUnavailable ||
		st.Switches != (client.GatewaySwitches{}) {
		t.Fatalf("failed enable kept: %+v %q", st, code)
	}
	if loaded, _ := a.state(); loaded != "" || r.poll(200).Enabled != (c.Routes{}) || r.saved().Enabled != (c.Routes{}) {
		t.Fatal("failed enable reached the Pixel, Asterisk or the disk")
	}

	a.set(false)
	r.admin("calls on")
	if loaded, _ := a.state(); loaded != account || v.stale {
		t.Fatal("account not loaded")
	}
	// The ordinary case: a texts change alone never reloads Asterisk.
	_, before := a.state()
	r.admin("sms on")
	r.admin("sms off")
	if _, after := a.state(); after != before {
		t.Fatal("reloaded for texts")
	}

	a.set(true)
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}); code != client.ErrGatewayUnavailable || st.Switches.Calls {
		t.Fatalf("failed disable: %+v %q", st, code)
	}
	if r.poll(200).Enabled.Calls || r.saved().Enabled.Calls || !v.stale {
		t.Fatal("calls kept after a failed disable")
	}
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}); code != client.ErrGatewayUnavailable {
		t.Fatal("cleanup failure hidden")
	}
	// A texts change while the calls cleanup still retries is saved and
	// answered as done, without a reload of its own.
	_, tries := a.state()
	for _, on := range []bool{true, false} {
		if st, code := r.SetSwitches(client.GatewaySwitchesRequest{SMS: ptr(on)}); code != "" || st.Switches.SMS != on || st.Switches.Calls {
			t.Fatalf("texts change during cleanup: %+v %q", st, code)
		}
		if r.saved().Enabled != (c.Routes{SMS: on}) || !v.stale {
			t.Fatal("texts change not saved, or cleanup forgotten")
		}
	}
	if out := r.admin("sms on"); out != "saved" {
		t.Fatalf("admin sms on during cleanup: %q", out)
	}
	r.admin("sms off")
	if _, n := a.state(); n != tries {
		t.Fatal("a texts change reloaded Asterisk")
	}
	a.set(false)
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}); code != "" {
		t.Fatal(code)
	}
	if loaded, _ := a.state(); loaded != "" || v.stale {
		t.Fatal("account lingers after calls off")
	}

	// Removal: the pairing ends at once, the answer reports the lingering
	// account, and each DELETE retries until Asterisk drops it.
	r.admin("calls on")
	a.set(true)
	if st, code := r.Remove(); code != client.ErrGatewayUnavailable || st.State != client.GatewayEmpty || st.Validate() != nil {
		t.Fatalf("remove: %+v %q", st, code)
	}
	r.poll(401)
	if loaded, _ := a.state(); loaded != account {
		t.Fatal("test Asterisk")
	}
	_, attempts := a.state()
	if _, code := r.Remove(); code != client.ErrGatewayUnavailable {
		t.Fatal("second removal hid the failure")
	}
	if _, n := a.state(); n != attempts+1 {
		t.Fatal("removal did not retry")
	}
	a.set(false)
	if st, code := r.Remove(); code != "" || st.State != client.GatewayEmpty {
		t.Fatal("cleanup retry")
	}
	_, attempts = a.state()
	if loaded, _ := a.state(); loaded != "" || v.stale {
		t.Fatal("removed account lingers")
	}
	if _, code := r.Remove(); code != "" {
		t.Fatal("remove twice")
	}
	if _, n := a.state(); n != attempts {
		t.Fatal("reloaded with nothing to clean up")
	}

	// A changed SIM ends the pairing even when Asterisk can't reload, and
	// the Pixel learns that it is over.
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	r.admin("calls on")
	a.set(true)
	report := ready(r.poll(200))
	report.Selection = c.Changed
	r.request(c.ReportPath, r.claim.Credential, wire(report), 401)
	if r.Status().State != client.GatewayEmpty || !v.stale {
		t.Fatal("changed SIM")
	}
	a.set(false)
	if _, code := r.Remove(); code != "" || v.stale {
		t.Fatal("cleanup after changed SIM")
	}
}

// The listener's ticker retries a failed cleanup without anyone asking.
func TestCleanupRetriedInBackground(t *testing.T) {
	previous := cleanupTicks
	cleanupTicks = 1
	t.Cleanup(func() { cleanupTicks = previous })
	r := newRig(t)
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
	a := &asterisk{}
	server := &http.Server{Handler: http.NotFoundHandler(), TLSConfig: &tls.Config{Certificates: []tls.Certificate{r.cert}}}
	s, stop, err := start(&listenerState{r.Slot, dir, server, listener}, &VoiceSetup{Source: &fakeSource{}, Publish: a.publish})
	if err != nil {
		t.Fatal(err)
	}
	defer stop()
	if loaded, _ := a.state(); loaded == "" {
		t.Fatal("startup")
	}
	a.set(true)
	if _, code := s.Remove(); code != client.ErrGatewayUnavailable {
		t.Fatal("remove")
	}
	a.set(false)
	deadline := time.Now().Add(5 * time.Second)
	for loaded, _ := a.state(); loaded != ""; loaded, _ = a.state() {
		if time.Now().After(deadline) {
			t.Fatal("no background retry")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if _, code := s.Remove(); code != "" {
		t.Fatal(code)
	}
}

// Every enabled phone hears of each pairing, removal and switch change, and
// of nothing else. Notices are sent after the slot is unlocked.
func TestChangeNotices(t *testing.T) {
	r := newRig(t)
	a := &asterisk{}
	r.voiced(a)
	var mu sync.Mutex
	var got []client.GatewayChange
	r.Notify(func(change client.GatewayChange, at time.Time) {
		r.Status() // Would deadlock if called with the slot locked.
		if !at.Equal(r.clock) {
			t.Error("notice time")
		}
		mu.Lock()
		got = append(got, change)
		mu.Unlock()
	})
	expect := func(want ...client.GatewayChange) {
		t.Helper()
		mu.Lock()
		defer mu.Unlock()
		if !slices.Equal(got, want) {
			t.Fatalf("notices %v, want %v", got, want)
		}
		got = nil
	}
	r.invite()
	expect()
	r.claimed()
	r.Remove()
	expect()
	r.pair()
	expect(client.GatewayChangePaired)
	r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true), SMS: ptr(true)})
	expect(client.GatewayChangeCallsOn, client.GatewayChangeSMSOn)
	r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)})
	expect()
	r.admin("sms off")
	expect(client.GatewayChangeSMSOff)
	r.admin("calls off")
	expect(client.GatewayChangeCallsOff)
	a.set(true)
	r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)}) // undone: no change
	expect()
	a.set(false)
	r.admin("calls on")
	expect(client.GatewayChangeCallsOn)
	a.set(true)
	r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}) // kept, though Asterisk failed
	expect(client.GatewayChangeCallsOff)
	a.set(false)
	r.Remove()
	expect(client.GatewayChangeRemoved)
	r.Remove()
	expect()

	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	expect(client.GatewayChangePaired)
	report := ready(r.poll(200))
	report.Selection = c.Changed
	r.request(c.ReportPath, r.claim.Credential, wire(report), 401)
	expect(client.GatewayChangeRemoved)

	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	claim := r.claimed()
	r.save = func(record) error { return io.ErrShortWrite }
	if _, code := r.Confirm(client.GatewayConfirmation{Code: claim.Code}); code != client.ErrGatewayUnavailable {
		t.Fatal("failed save")
	}
	expect()
}

// Link never tells the Pixel calls are on while calls don't go through it.
func TestCallsOffWithoutVoiceRoute(t *testing.T) {
	r := newRig(t)
	r.mu.Lock()
	r.contact = nil // As at startup without --voice-route=pixel.
	r.mu.Unlock()
	r.pair()
	r.admin("calls on")
	r.admin("sms on")
	if r.poll(200).Enabled != (c.Routes{SMS: true}) {
		t.Fatal("calls offered without a voice route")
	}
	if st := r.Status(); !st.Switches.Calls || st.Calls != client.GatewayRouteUnavailable {
		t.Fatalf("%+v", st)
	}
	// The ordinary case: with the route selected, calls are offered.
	r.voiced(&asterisk{})
	if r.poll(200).Enabled != (c.Routes{Calls: true, SMS: true}) {
		t.Fatal("calls not offered with a voice route")
	}
}

// The listener drops every other address before TLS, so other home devices
// can't load it; the Pixel's own connections go through.
func TestListenerServesOnlyThePixel(t *testing.T) {
	inner, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	l := onlyFrom{inner, netip.MustParseAddr("127.0.0.2")}
	defer l.Close()
	accepted := make(chan net.Conn, 4)
	go func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				close(accepted)
				return
			}
			accepted <- conn
		}
	}()
	dial := func(local string) net.Conn {
		t.Helper()
		d := net.Dialer{LocalAddr: &net.TCPAddr{IP: net.ParseIP(local)}, Timeout: time.Second}
		conn, err := d.Dial("tcp4", inner.Addr().String())
		if err != nil {
			t.Skipf("loopback alias %s: %v", local, err)
		}
		return conn
	}
	other := dial("127.0.0.1")
	defer other.Close()
	_ = other.SetReadDeadline(time.Now().Add(2 * time.Second))
	if n, err := other.Read(make([]byte, 1)); n != 0 || err == nil {
		t.Fatal("another address was served")
	}
	pixel := dial("127.0.0.2")
	defer pixel.Close()
	select {
	case conn := <-accepted:
		if conn.RemoteAddr().(*net.TCPAddr).IP.String() != "127.0.0.2" {
			t.Fatal("wrong connection accepted")
		}
		conn.Close()
	case <-time.After(2 * time.Second):
		t.Fatal("the Pixel was refused")
	}
}
