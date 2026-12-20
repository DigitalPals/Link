package gateway

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// TestManagementLifecycleAndWire covers the paired management view, revision
// rotation, optimistic concurrency (409 settings_changed), reapply, wire
// negotiation (Link-Gateway-Reads/Accepts), report freshness, strict rejection,
// and independence from call/SMS routes and Asterisk.
func TestManagementLifecycleAndWire(t *testing.T) {
	r := newRig(t)
	a := &asterisk{}
	v := r.voiced(a)
	var mu sync.Mutex
	var notices []client.GatewayChange
	r.Notify(func(change client.GatewayChange, _ time.Time) {
		mu.Lock()
		notices = append(notices, change)
		mu.Unlock()
	})
	drainNotices := func() []client.GatewayChange {
		mu.Lock()
		defer mu.Unlock()
		out := append([]client.GatewayChange(nil), notices...)
		notices = nil
		return out
	}

	// Unpaired states have no management object and refuse management patches.
	if st := r.Status(); st.Management != nil || st.Validate() != nil {
		t.Fatalf("empty status had management: %+v", st.Management)
	}
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: "0123456789abcdef", Silent: ptr(true)},
	}); code != client.ErrGatewayNotPaired {
		t.Fatalf("unpaired patch: %q", code)
	}
	inv := r.invite()
	if st := r.Status(); st.Management != nil || st.Validate() != nil {
		t.Fatalf("invited status had management: %+v", st.Management)
	}
	r.request(c.ClaimPath, inv.Invite, wire(r.claim), 202)
	if st := r.Status(); st.Management != nil || st.Validate() != nil {
		t.Fatalf("claimed status had management: %+v", st.Management)
	}
	if _, code := r.Confirm(client.GatewayConfirmation{Code: r.Status().Claim.Code}); code != "" {
		t.Fatal(code)
	}
	drainNotices()

	// Paired starts default off with a 16-hex revision that stays stable across
	// restarts even before the first management PATCH.
	st := r.Status()
	if st.Management == nil || !client.GatewayManagementRevision(st.Management.Revision) ||
		st.Management.Silent || st.Management.Screen || st.Management.Media || st.Management.Report != nil ||
		st.Validate() != nil {
		t.Fatalf("initial paired management: %+v", st.Management)
	}
	rev0 := st.Management.Revision
	r.restart()
	a = &asterisk{}
	v = r.voiced(a)
	if st := r.Status(); st.Management == nil || st.Management.Revision != rev0 ||
		st.Management.Silent || st.Management.Screen || st.Management.Media {
		t.Fatalf("after restart before patch: %+v", st.Management)
	}

	// Enable both routes and bring the Pixel online.
	r.sip = true
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true), SMS: ptr(true)}); code != "" {
		t.Fatal(code)
	}
	drainNotices()
	p := newPixelHTTP(r)

	// Poll without Link-Gateway-Reads: challenge has no management, Accepts header lists management.
	rawOldPoll := p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200)
	if accepts := rawOldPoll.Header().Get(c.AcceptsHeader); !strings.Contains(","+accepts+",", ","+c.AcceptsManagement+",") {
		t.Fatalf("accepts missing management: %q", accepts)
	}
	oldCh, err := c.Decode[c.Challenge](rawOldPoll.Body.Bytes())
	if err != nil || oldCh.Management != nil || bytes.Contains(rawOldPoll.Body.Bytes(), []byte("management")) {
		t.Fatalf("unnegotiated challenge carried management: %s (%v)", rawOldPoll.Body.Bytes(), err)
	}

	// Poll with Link-Gateway-Reads: management carries default-off preferences and rev0.
	negRec := p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads("charge-limit,command,management"))
	negCh, err := c.Decode[c.Challenge](negRec.Body.Bytes())
	if err != nil || negCh.Management == nil || *negCh.Management != (c.Management{Revision: rev0}) {
		t.Fatalf("negotiated challenge: %s (%v)", negRec.Body.Bytes(), err)
	}

	// Report with management populates Management.Report and opens both routes.
	temp := 264
	rep := ready(negCh)
	rep.Management = &c.ManagementReport{
		Revision: rev0, Silent: client.GatewayManagementOff, Screen: client.GatewayManagementOff, Media: client.GatewayManagementOff,
		Consent: true, Root: true, Unlocked: true, Spam: false, Standby: false,
		Display: client.GatewayDisplayOff, ScreenOnS: 90, Wakes: 3, Power: client.GatewayPowerOK, TempDeciC: &temp,
	}
	r.ticks += 4 * time.Second
	p.post(c.ReportPath, wire(rep), 200)

	st = r.Status()
	if st.Calls != client.GatewayRouteReady || st.SMS != client.GatewayRouteReady || st.Pixel == nil || st.Pixel.AgeSeconds != 4 ||
		st.Management == nil || st.Management.Report == nil || st.Management.Report.Revision != rev0 ||
		st.Management.Report.TempDeciC == nil || *st.Management.Report.TempDeciC != 264 || st.Validate() != nil {
		t.Fatalf("online with management report: %+v", st)
	}
	// Mutating returned TempDeciC does not affect stored snapshot.
	*st.Management.Report.TempDeciC = 999
	if *r.Status().Management.Report.TempDeciC != 264 {
		t.Fatal("Status() aliased management report TempDeciC")
	}

	// PATCH management must NOT clear call/SMS readiness, reload Asterisk, touch
	// pairing.json, or emit gateway.changed notices.
	pairingBefore, err := os.ReadFile(filepath.Join(r.dir.Name(), "pairing.json"))
	if err != nil {
		t.Fatal(err)
	}
	_, asteriskBefore := a.state()

	st, code := r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev0, Silent: ptr(true), Screen: ptr(true)},
	})
	if code != "" || st.Management == nil || !st.Management.Silent || !st.Management.Screen || st.Management.Media ||
		st.Management.Revision == rev0 || !client.GatewayManagementRevision(st.Management.Revision) {
		t.Fatalf("management patch: code=%q st=%+v", code, st.Management)
	}
	rev1 := st.Management.Revision
	if st.Calls != client.GatewayRouteReady || st.SMS != client.GatewayRouteReady || st.Pixel == nil ||
		r.Routes() != (c.Routes{Calls: true, SMS: true}) {
		t.Fatalf("management patch disrupted routes/readiness: calls=%s sms=%s routes=%+v", st.Calls, st.SMS, r.Routes())
	}
	// Fresh report remains visible with previous revision until the next Pixel poll.
	if st.Management.Report == nil || st.Management.Report.Revision != rev0 {
		t.Fatalf("management patch dropped fresh report: %+v", st.Management.Report)
	}
	if _, asteriskAfter := a.state(); asteriskAfter != asteriskBefore {
		t.Fatalf("management patch reloaded Asterisk: %d -> %d", asteriskBefore, asteriskAfter)
	}
	if got := drainNotices(); len(got) != 0 {
		t.Fatalf("management patch emitted notices: %v", got)
	}
	if pairingAfter, err := os.ReadFile(filepath.Join(r.dir.Name(), "pairing.json")); err != nil || !bytes.Equal(pairingBefore, pairingAfter) {
		t.Fatalf("management patch modified pairing.json")
	}
	// management.json is private (0600) and contains no pairing secrets.
	mgmtPath := filepath.Join(r.dir.Name(), managementFileName)
	info, err := os.Lstat(mgmtPath)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("management.json perms: %v %v", info, err)
	}
	mgmtRaw, err := os.ReadFile(mgmtPath)
	if err != nil {
		t.Fatal(err)
	}
	for _, forbidden := range []string{string(r.claim.Credential), string(r.claim.Binding), r.Slot.pair.Password, r.Slot.pair.Account} {
		if forbidden != "" && bytes.Contains(mgmtRaw, []byte(forbidden)) {
			t.Fatalf("management.json leaked secret")
		}
	}

	// Stale revision answers settings_changed (409) and changes nothing.
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev0, Media: ptr(true)},
	}); code != client.ErrSettingsChanged || st.Management.Revision != rev1 || st.Management.Media {
		t.Fatalf("stale revision: code=%q st=%+v", code, st.Management)
	}

	// No-op patch without reapply returns 200 with the same revision and does not touch disk.
	writes := 0
	r.management.store.saveFn = func([]byte) error {
		writes++
		return nil
	}
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev1, Silent: ptr(true)},
	}); code != "" || st.Management.Revision != rev1 || writes != 0 {
		t.Fatalf("no-op patch: code=%q rev=%s writes=%d", code, st.Management.Revision, writes)
	}
	r.management.store.saveFn = nil

	// Reapply rotates revision even when no setting value changes.
	st, code = r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev1, Reapply: ptr(true)},
	})
	if code != "" || st.Management.Revision == rev1 || !st.Management.Silent || !st.Management.Screen || st.Management.Media {
		t.Fatalf("reapply: code=%q st=%+v", code, st.Management)
	}
	rev2 := st.Management.Revision

	// Reapply with an unchanged value also rotates revision.
	st, code = r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev2, Silent: ptr(true), Reapply: ptr(true)},
	})
	if code != "" || st.Management.Revision == rev2 || !st.Management.Silent {
		t.Fatalf("reapply with unchanged value: code=%q st=%+v", code, st.Management)
	}
	rev3 := st.Management.Revision

	// Next negotiated poll carries the updated choices and rev3.
	negRec = p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement))
	negCh, err = c.Decode[c.Challenge](negRec.Body.Bytes())
	if err != nil || negCh.Management == nil || *negCh.Management != (c.Management{Revision: rev3, Silent: true, Screen: true, Media: false, Reapply: true}) {
		t.Fatalf("updated challenge: %s (%v)", negRec.Body.Bytes(), err)
	}

	// Management mismatch in report (old revision, consent=false, unavailable, hot)
	// still succeeds 200 and leaves calls & SMS ready!
	mismatchRep := ready(negCh)
	mismatchRep.Management = &c.ManagementReport{
		Revision: rev0, Silent: client.GatewayManagementUnavailable, Screen: client.GatewayManagementChanged, Media: client.GatewayManagementPending,
		Consent: false, Root: false, Unlocked: false, Spam: false, Standby: false,
		Display: client.GatewayDisplayOn, ScreenOnS: 120, Wakes: 5, Power: client.GatewayPowerHot,
	}
	r.ticks += time.Second
	p.post(c.ReportPath, wire(mismatchRep), 200)
	st = r.Status()
	if st.Calls != client.GatewayRouteReady || st.SMS != client.GatewayRouteReady ||
		st.Management.Report == nil || st.Management.Report.Revision != rev0 || st.Management.Report.TempDeciC != nil ||
		st.Validate() != nil {
		t.Fatalf("mismatch report broke readiness: %+v", st)
	}

	// Report without management clears Management.Report while keeping saved choices.
	plainCh, _ := c.Decode[c.Challenge](p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement)).Body.Bytes())
	r.ticks += time.Second
	p.post(c.ReportPath, wire(ready(plainCh)), 200)
	if st := r.Status(); st.Pixel == nil || st.Management == nil || st.Management.Report != nil ||
		st.Management.Revision != rev3 || !st.Management.Silent || st.Calls != client.GatewayRouteReady {
		t.Fatalf("report without management: %+v", st)
	}

	// Report with management, then goes stale: Pixel and Management.Report both disappear.
	freshCh, _ := c.Decode[c.Challenge](p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement)).Body.Bytes())
	freshRep := ready(freshCh)
	freshRep.Management = mismatchRep.Management
	r.ticks += time.Second
	p.post(c.ReportPath, wire(freshRep), 200)
	if r.Status().Management.Report == nil {
		t.Fatal("fresh report missing")
	}
	r.ticks += c.ReportTTL
	if st := r.Status(); st.Pixel != nil || st.Management == nil || st.Management.Report != nil ||
		st.Management.Revision != rev3 || st.Validate() != nil {
		t.Fatalf("stale management report lingered: %+v", st)
	}

	// Malformed management object on wire is refused 400 and clears readiness.
	badCh, _ := c.Decode[c.Challenge](p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement)).Body.Bytes())
	badRaw := strings.TrimSuffix(string(wire(ready(badCh))), "}") + `,"management":{"revision":"bad"}}`
	r.ticks += time.Second
	p.post(c.ReportPath, []byte(badRaw), 400)
	if r.Status().Pixel != nil {
		t.Fatal("malformed management report kept readiness")
	}

	// Management save failure rolls back in-memory state, returns unavailable,
	// and does NOT mark the slot failed or disrupt calls/SMS!
	okCh, _ := c.Decode[c.Challenge](p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement)).Body.Bytes())
	r.ticks += time.Second
	p.post(c.ReportPath, wire(ready(okCh)), 200)
	r.management.store.saveFn = func([]byte) error { return errors.New("disk full") }
	st, code = r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev3, Media: ptr(true)},
	})
	if code != client.ErrGatewayUnavailable || st.State != client.GatewayPaired ||
		st.Calls != client.GatewayRouteReady || st.SMS != client.GatewayRouteReady ||
		st.Management.Revision != rev3 || st.Management.Media {
		t.Fatalf("save failure broke slot or mutated state: code=%q st=%+v", code, st)
	}
	r.management.store.saveFn = nil

	// Even while an Asterisk cleanup is failing after calls off, management PATCH succeeds.
	a.set(true)
	if _, code := r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}); code != client.ErrGatewayUnavailable || !v.stale {
		t.Fatal("expected stale Asterisk cleanup")
	}
	_, triesBefore := a.state()
	if st, code := r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev3, Media: ptr(true)},
	}); code != "" || !st.Management.Media || st.Management.Revision == rev3 {
		t.Fatalf("management patch failed during Asterisk cleanup: code=%q st=%+v", code, st.Management)
	} else {
		rev3 = st.Management.Revision
	}
	if _, triesAfter := a.state(); triesAfter != triesBefore {
		t.Fatal("management patch touched Asterisk during cleanup")
	}
	a.set(false)

	// Persists across restart (including revision, silent, screen, media).
	r.restart()
	if st := r.Status(); st.Management == nil || st.Management.Revision != rev3 ||
		!st.Management.Silent || !st.Management.Screen || !st.Management.Media || st.Management.Report != nil {
		t.Fatalf("after restart: %+v", st.Management)
	}
	// Turning every management switch back off rotates revision and keeps that
	// new revision across restart rather than reverting to rev0.
	st, code = r.SetSwitches(client.GatewaySwitchesRequest{
		Management: &client.GatewayManagementPatch{Revision: rev3, Silent: ptr(false), Screen: ptr(false), Media: ptr(false)},
	})
	if code != "" || st.Management.Silent || st.Management.Screen || st.Management.Media ||
		st.Management.Revision == rev3 || st.Management.Revision == rev0 {
		t.Fatalf("turning all off: code=%q st=%+v", code, st.Management)
	}
	rev4 := st.Management.Revision
	r.restart()
	if st := r.Status(); st.Management == nil || st.Management.Revision != rev4 ||
		st.Management.Silent || st.Management.Screen || st.Management.Media {
		t.Fatalf("after restart all off: %+v", st.Management)
	}
}

// TestManagementPairingScopeAndCompatibility verifies that management choices
// never transfer across pairings (remove, SIM change, re-pair, or stale file
// on disk), legacy_trial never exposes or negotiates management, and old 0.8.0
// pairing.json files remain compatible and byte-for-byte untouched.
func TestManagementPairingScopeAndCompatibility(t *testing.T) {
	t.Run("remove_and_repair_isolation", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		revA := r.Status().Management.Revision
		st, code := r.SetSwitches(client.GatewaySwitchesRequest{
			Management: &client.GatewayManagementPatch{Revision: revA, Silent: ptr(true), Screen: ptr(true), Media: ptr(true)},
		})
		if code != "" {
			t.Fatal(code)
		}
		revA1 := st.Management.Revision
		mgmtPath := filepath.Join(r.dir.Name(), managementFileName)
		savedFromA, err := os.ReadFile(mgmtPath)
		if err != nil {
			t.Fatalf("expected management.json: %v", err)
		}

		// Removal purges management.json.
		if _, code := r.Remove(); code != "" {
			t.Fatal(code)
		}
		if _, err := os.Lstat(mgmtPath); !os.IsNotExist(err) {
			t.Fatalf("management.json survived Remove: %v", err)
		}

		// New pairing starts default off with its own distinct revision.
		r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
		r.pair()
		stB := r.Status()
		if stB.Management == nil || stB.Management.Silent || stB.Management.Screen || stB.Management.Media ||
			stB.Management.Revision == revA || stB.Management.Revision == revA1 {
			t.Fatalf("new pairing inherited state or revision: %+v", stB.Management)
		}
		revB := stB.Management.Revision

		// Restoring pairing A's management.json onto disk must be rejected by
		// HMAC on restart and never leak A's choices to B.
		if err := os.WriteFile(mgmtPath, savedFromA, 0o600); err != nil {
			t.Fatal(err)
		}
		r.restart()
		stB2 := r.Status()
		if stB2.State != client.GatewayPaired || stB2.Management == nil ||
			stB2.Management.Silent || stB2.Management.Screen || stB2.Management.Media ||
			stB2.Management.Revision != revB {
			t.Fatalf("old pairing's management.json leaked to new pairing: %+v", stB2.Management)
		}
	})

	t.Run("sim_change_purges_management", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		rev := r.Status().Management.Revision
		if _, code := r.SetSwitches(client.GatewaySwitchesRequest{
			Management: &client.GatewayManagementPatch{Revision: rev, Silent: ptr(true)},
		}); code != "" {
			t.Fatal(code)
		}
		mgmtPath := filepath.Join(r.dir.Name(), managementFileName)
		if _, err := os.Lstat(mgmtPath); err != nil {
			t.Fatal(err)
		}
		changed := ready(r.poll(200))
		changed.Selection = c.Changed
		r.request(c.ReportPath, r.claim.Credential, wire(changed), 401)
		if _, err := os.Lstat(mgmtPath); !os.IsNotExist(err) {
			t.Fatalf("management.json survived SIM change: %v", err)
		}
		if r.Status().Management != nil {
			t.Fatal("management lingered after SIM change")
		}
	})

	t.Run("corrupt_management_file_never_blocks_startup", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		rev := r.Status().Management.Revision
		mgmtPath := filepath.Join(r.dir.Name(), managementFileName)
		if err := os.WriteFile(mgmtPath, []byte("{corrupt"), 0o600); err != nil {
			t.Fatal(err)
		}
		r.restart()
		st := r.Status()
		if st.State != client.GatewayPaired || st.Management == nil ||
			st.Management.Silent || st.Management.Screen || st.Management.Media ||
			st.Management.Revision != rev {
			t.Fatalf("corrupt management.json broke startup: %+v", st)
		}
		// Writing a new patch replaces the corrupt file cleanly.
		if st, code := r.SetSwitches(client.GatewaySwitchesRequest{
			Management: &client.GatewayManagementPatch{Revision: rev, Screen: ptr(true)},
		}); code != "" || !st.Management.Screen {
			t.Fatalf("patch after corrupt file: %q %+v", code, st.Management)
		}
	})

	t.Run("legacy_trial_omits_management_everywhere", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		next := r.Slot.pair
		next.Supervised, next.Spent = true, 3
		if err := r.save(next); err != nil {
			t.Fatal(err)
		}
		mgmtPath := filepath.Join(r.dir.Name(), managementFileName)
		if err := os.WriteFile(mgmtPath, []byte("{}"), 0o600); err != nil {
			t.Fatal(err)
		}
		r.restart()
		if _, err := os.Lstat(mgmtPath); !os.IsNotExist(err) {
			t.Fatalf("leftover management.json survived legacy startup: %v", err)
		}
		if st := r.Status(); st.State != client.GatewayLegacyTrial || st.Management != nil || st.Validate() != nil {
			t.Fatalf("legacy status had management: %+v", st)
		}
		if _, code := r.SetSwitches(client.GatewaySwitchesRequest{
			Management: &client.GatewayManagementPatch{Revision: "0123456789abcdef", Silent: ptr(true)},
		}); code != client.ErrGatewayNotPaired {
			t.Fatalf("legacy management patch: %q", code)
		}
		// Even when a legacy trial Pixel advertises Link-Gateway-Reads: management,
		// Link never puts management in its challenge.
		p := newPixelHTTP(r)
		rec := p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200, reads(c.ReadsManagement))
		ch, err := c.Decode[c.Challenge](rec.Body.Bytes())
		if err != nil || ch.Management != nil || bytes.Contains(rec.Body.Bytes(), []byte("management")) {
			t.Fatalf("legacy challenge carried management: %s (%v)", rec.Body.Bytes(), err)
		}
		// Even if a legacy Pixel sends a valid report with management, status still omits management.
		rep := ready(ch)
		rep.Management = &c.ManagementReport{
			Revision: "0123456789abcdef", Silent: client.GatewayManagementOff, Screen: client.GatewayManagementOff, Media: client.GatewayManagementOff,
			Display: client.GatewayDisplayOff, Power: client.GatewayPowerOK,
		}
		r.ticks += time.Second
		p.post(c.ReportPath, wire(rep), 200)
		if st := r.Status(); st.State != client.GatewayLegacyTrial || st.Pixel == nil || st.Management != nil || st.Validate() != nil {
			t.Fatalf("legacy status exposed management report: %+v", st)
		}
	})

	t.Run("old_0_8_0_persisted_pair_compatible_and_unchanged", func(t *testing.T) {
		dir := directory(t)
		path := installLegacy(t, dir, "paired-voice.json", "pairing.json")
		before, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		target := legacyTarget(t)
		saved, err := load(path, target)
		if err != nil {
			t.Fatal(err)
		}
		s := &Slot{
			smsDir: dir, target: target, pair: saved,
			now: time.Now, elapsed: func() time.Duration { return time.Hour },
			save: func(next record) error { return persist(dir, path, next) },
		}
		s.initManagementStore(dir.Name())
		st := s.Status()
		if st.State != client.GatewayPaired || st.Management == nil ||
			st.Management.Silent || st.Management.Screen || st.Management.Media ||
			!client.GatewayManagementRevision(st.Management.Revision) || st.Validate() != nil {
			t.Fatalf("0.8.0 pair management status: %+v", st)
		}
		rev0 := st.Management.Revision
		st, code := s.SetSwitches(client.GatewaySwitchesRequest{
			Management: &client.GatewayManagementPatch{Revision: rev0, Silent: ptr(true)},
		})
		if code != "" || !st.Management.Silent || st.Management.Revision == rev0 {
			t.Fatalf("0.8.0 pair management patch: %q %+v", code, st.Management)
		}
		rev1 := st.Management.Revision
		// pairing.json stays byte-for-byte identical so rollback still loads it.
		if after, err := os.ReadFile(path); err != nil || !bytes.Equal(before, after) {
			t.Fatalf("0.8.0 pairing.json was modified by management patch")
		}
		// Reloading restores the saved management state.
		s2 := &Slot{
			smsDir: dir, target: target, pair: saved,
			now: time.Now, elapsed: func() time.Duration { return time.Hour },
			save: func(next record) error { return persist(dir, path, next) },
		}
		s2.initManagementStore(dir.Name())
		if st2 := s2.Status(); st2.Management == nil || st2.Management.Revision != rev1 || !st2.Management.Silent || st2.Management.Screen || st2.Management.Media {
			t.Fatalf("reloaded 0.8.0 pair management: %+v", st2.Management)
		}
	})
}
