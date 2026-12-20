package gateway

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

func radio(service client.GatewayService, level int, rat client.GatewayRAT) *c.Radio {
	return &c.Radio{Service: service, Level: level, RAT: rat}
}

// reportRadio answers a fresh challenge with a ready report carrying radio.
func (r *rig) reportRadio(sample *c.Radio) {
	r.Helper()
	report := ready(r.poll(200))
	report.Radio = sample
	r.request(c.ReportPath, r.claim.Credential, wire(report), 200)
}

// The latest radio shows in GET /v1/gateway and the Status screen while the
// Pixel is online; the history keeps 5-minute buckets for 24 hours; removal
// and a new pairing clear both. Display only: routes never change.
func TestRadioViewAndHistory(t *testing.T) {
	r := newRig(t)
	r.clock = time.Date(2033, 5, 18, 3, 11, 0, 0, time.UTC)
	if h := r.Health(); h.State != client.GatewayEmpty || h.Radio != nil || h.RadioHistory == nil || len(h.RadioHistory) != 0 || h.Validate() != nil {
		t.Fatalf("empty health %+v", h)
	}
	r.pair()
	r.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true), SMS: ptr(true)})

	// A Gateway without radio: online, but no reception.
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	if st := r.Status(); st.Pixel == nil || st.Radio != nil || st.Validate() != nil {
		t.Fatalf("status without radio %+v", st)
	}

	rsrp := -98
	sample := radio(client.GatewayServiceIn, 3, client.GatewayRATLTE)
	sample.RSRP = &rsrp
	r.ticks += 10 * time.Second
	r.reportRadio(sample)
	st := r.Status()
	if st.Radio == nil || st.Radio.Level != 3 || st.Radio.RAT != client.GatewayRATLTE || st.Radio.RSRP == nil ||
		*st.Radio.RSRP != -98 || st.Radio.AgeSeconds != 0 || st.Validate() != nil {
		t.Fatalf("radio %+v", st.Radio)
	}
	if st.SMS != client.GatewayRouteReady {
		t.Fatalf("radio changed a route: %+v", st)
	}
	// Each view gets its own copy of the numbers.
	*st.Radio.RSRP = 0
	if again := r.Status(); *again.Radio.RSRP != -98 {
		t.Fatal("radio view shares memory with the slot")
	}

	// Same bucket: low and high widen; another bucket starts at :15.
	r.ticks += 10 * time.Second
	r.clock = r.clock.Add(time.Minute)
	r.reportRadio(radio(client.GatewayServiceIn, 1, client.GatewayRATLTE))
	r.clock = time.Date(2033, 5, 18, 3, 17, 30, 0, time.UTC)
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 4, client.GatewayRATNRNSA))
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 2, client.GatewayRATNRNSA))
	h := r.Health()
	want := []client.GatewayRadioBucket{
		{At: time.Date(2033, 5, 18, 3, 10, 0, 0, time.UTC), Low: 1, High: 3, RAT: client.GatewayRATLTE},
		{At: time.Date(2033, 5, 18, 3, 15, 0, 0, time.UTC), Low: 0, High: 4, RAT: client.GatewayRATNRNSA, NoService: true},
	}
	if !jsonEqual(h.RadioHistory, want) || h.Validate() != nil || !h.Online || h.Radio == nil || h.Radio.Level != 2 {
		t.Fatalf("history %+v", h)
	}
	// Battery comes from background evidence in the fresh report.
	if h.Battery != nil {
		t.Fatal("battery without evidence")
	}
	report := ready(r.poll(200))
	report.Observation = &c.Observation{Charge: "charging", Percent: 78, DeciC: 304, Exchanged: true, Saved: true}
	r.ticks += 10 * time.Second
	r.request(c.ReportPath, r.claim.Credential, wire(report), 200)
	if h := r.Health(); h.Battery == nil || *h.Battery != (client.GatewayBattery{Percent: 78, Charge: client.GatewayCharging, DeciC: 304}) ||
		h.Radio == nil || h.Validate() != nil {
		t.Fatalf("battery %+v", h)
	}

	// Stale: no current radio or battery, the history stays.
	r.ticks += c.ReportTTL
	h = r.Health()
	if h.Online || h.Radio != nil || h.Battery != nil || len(h.RadioHistory) != 2 || h.Validate() != nil {
		t.Fatalf("stale health %+v", h)
	}
	if st := r.Status(); st.Radio != nil {
		t.Fatal("stale radio shown")
	}

	// A bucket that ended more than 24 hours ago is gone.
	r.clock = r.clock.Add(24*time.Hour + 5*time.Minute)
	r.ticks += time.Minute
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	if h := r.Health(); len(h.RadioHistory) != 1 || !h.RadioHistory[0].At.Equal(time.Date(2033, 5, 19, 3, 20, 0, 0, time.UTC)) {
		t.Fatalf("history after a day %+v", h.RadioHistory)
	}
	// Link's clock going back counts in the newest bucket.
	r.clock = r.clock.Add(-time.Hour)
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 0, client.GatewayRATLTE))
	if h := r.Health(); len(h.RadioHistory) != 1 || h.RadioHistory[0].Low != 0 || h.Validate() != nil {
		t.Fatalf("history after a clock rollback %+v", h.RadioHistory)
	}

	// Removal clears everything; so does a new pairing.
	if st, _ := r.Remove(); st.Radio != nil {
		t.Fatal("radio after removal")
	}
	if h := r.Health(); len(h.RadioHistory) != 0 || h.Radio != nil {
		t.Fatalf("history after removal %+v", h)
	}
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.Remove()
	r.pair()
	if h := r.Health(); len(h.RadioHistory) != 0 {
		t.Fatalf("history kept across pairings %+v", h.RadioHistory)
	}
	// A restart keeps the history, but not the latest sample.
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	kept := r.Health().RadioHistory
	r.restart()
	if h := r.Health(); len(h.RadioHistory) != 1 || !jsonEqual(h.RadioHistory, kept) || h.Radio != nil || h.Validate() != nil {
		t.Fatalf("history after a restart %+v", h)
	}
}

// The history file survives a restart with every change to the newest
// bucket, belongs to one pairing only, and a bad file starts empty.
func TestRadioHistoryFile(t *testing.T) {
	r := newRig(t)
	r.clock = time.Date(2033, 5, 18, 3, 11, 0, 0, time.UTC)
	r.pair()
	path := filepath.Join(r.dir.Name(), radioFileName)
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	// Later samples in the same bucket that change it are saved too.
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	r.clock = r.clock.Add(5 * time.Minute)
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 4, client.GatewayRATNRNSA))
	want := []client.GatewayRadioBucket{
		{At: time.Date(2033, 5, 18, 3, 10, 0, 0, time.UTC), Low: 0, High: 3, RAT: client.GatewayRATLTE, NoService: true},
		{At: time.Date(2033, 5, 18, 3, 15, 0, 0, time.UTC), Low: 4, High: 4, RAT: client.GatewayRATNRNSA},
	}
	if info, err := os.Stat(path); err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("radio.json %v %v", info, err)
	}
	raw, _ := os.ReadFile(path)
	if strings.Contains(string(raw), "rsrp") {
		t.Fatalf("radio.json keeps a sample: %s", raw)
	}
	r.restart()
	if h := r.Health(); !jsonEqual(h.RadioHistory, want) {
		t.Fatalf("restored %+v", h.RadioHistory)
	}
	// After the restart a sample in the same bucket joins it.
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 2, client.GatewayRATNRNSA))
	if h := r.Health(); len(h.RadioHistory) != 2 || h.RadioHistory[1].Low != 2 || h.RadioHistory[1].High != 4 {
		t.Fatalf("joined %+v", h.RadioHistory)
	}
	// Buckets that ended more than a day ago drop off when read.
	r.clock = r.clock.Add(25 * time.Hour)
	if h := r.Health(); len(h.RadioHistory) != 0 {
		t.Fatalf("a day later %+v", h.RadioHistory)
	}

	// A tampered file starts empty and never fails startup.
	r.clock = time.Date(2033, 5, 18, 3, 16, 0, 0, time.UTC)
	if err := os.WriteFile(path, []byte(strings.Replace(string(raw), `"low":4`, `"low":1`, 1)), 0o600); err != nil {
		t.Fatal(err)
	}
	r.restart()
	if h := r.Health(); len(h.RadioHistory) != 0 {
		t.Fatalf("tampered %+v", h.RadioHistory)
	}

	// Another pairing never reads it, and removal deletes it.
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	r.Remove()
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("radio.json after removal: %v", err)
	}
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	r.restart()
	if h := r.Health(); len(h.RadioHistory) != 0 {
		t.Fatalf("another pairing's history %+v", h.RadioHistory)
	}
}

// LineService says what the line watch needs: not paired, unknown while
// reports stop or carry no radio, in or out, and whether the run broke.
func TestRadioLineService(t *testing.T) {
	r := newRig(t)
	if s, _ := r.LineService(); s != ServiceNotPaired {
		t.Fatalf("empty slot: %v", s)
	}
	r.pair()
	if s, _ := r.LineService(); s != ServiceUnknown {
		t.Fatalf("no report: %v", s)
	}
	r.report(ready(r.poll(200)), c.Routes{})
	if s, _ := r.LineService(); s != ServiceUnknown {
		t.Fatalf("no radio: %v", s)
	}
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	if s, broke := r.LineService(); s != ServiceOut || !broke {
		t.Fatalf("first sample: %v %t", s, broke)
	}
	for _, service := range []client.GatewayService{client.GatewayServiceEmergency, client.GatewayServiceOff} {
		r.ticks += 10 * time.Second
		r.reportRadio(radio(service, 0, client.GatewayRATNone))
		if s, broke := r.LineService(); s != ServiceOut || broke {
			t.Fatalf("%s: %v %t", service, s, broke)
		}
	}
	// Android doesn't know: no answer, not bad, and the run of out goes on.
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceUnknown, 0, client.GatewayRATUnknown))
	if s, broke := r.LineService(); s != ServiceUnknown || broke {
		t.Fatalf("unknown: %v %t", s, broke)
	}
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	if s, broke := r.LineService(); s != ServiceOut || broke {
		t.Fatalf("out after unknown: %v %t", s, broke)
	}
	// In, then unknown: the change to in is kept for the next known sample.
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceUnknown, 0, client.GatewayRATUnknown))
	if s, _ := r.LineService(); s != ServiceUnknown {
		t.Fatalf("in then unknown: %v", s)
	}
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	if s, broke := r.LineService(); s != ServiceIn || !broke {
		t.Fatalf("in after unknown: %v %t", s, broke)
	}
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	if s, broke := r.LineService(); s != ServiceOut || !broke {
		t.Fatalf("out again: %v %t", s, broke)
	}
	// In and out again between two asks: a break.
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceIn, 2, client.GatewayRATLTE))
	r.ticks += 10 * time.Second
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	if s, broke := r.LineService(); s != ServiceOut || !broke {
		t.Fatalf("break: %v %t", s, broke)
	}
	if _, broke := r.LineService(); broke {
		t.Fatal("break reported twice")
	}
	// Reports stop: unknown. They resume after the gap: a break.
	r.ticks += c.ReportTTL
	if s, _ := r.LineService(); s != ServiceUnknown {
		t.Fatalf("stopped: %v", s)
	}
	r.reportRadio(radio(client.GatewayServiceOut, 0, client.GatewayRATNone))
	if s, broke := r.LineService(); s != ServiceOut || !broke {
		t.Fatalf("resumed: %v %t", s, broke)
	}
	r.Remove()
	if s, _ := r.LineService(); s != ServiceNotPaired {
		t.Fatalf("removed: %v", s)
	}
}

// The status carries fixed words and numbers only.
func TestRadioHealthHasNoIdentifiers(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.claim.Name = ""
	r.reportRadio(radio(client.GatewayServiceIn, 3, client.GatewayRATLTE))
	raw, err := json.Marshal(r.Health())
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{string(r.claim.Credential), string(r.claim.Binding), r.Slot.pair.Account, r.Slot.pair.Password, host} {
		if strings.Contains(string(raw), secret) {
			t.Fatalf("health leaks %q: %s", secret, raw)
		}
	}
}

func jsonEqual(a, b any) bool {
	x, err1 := json.Marshal(a)
	y, err2 := json.Marshal(b)
	return err1 == nil && err2 == nil && string(x) == string(y)
}
