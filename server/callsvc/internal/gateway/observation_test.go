package gateway

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

func TestSamplesObserveButNeverGrantRoutes(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("calls on")
	r.admin("sms on")
	r.sip = true
	both := c.Routes{Calls: true, SMS: true}
	type sample struct {
		Mobile, Calls, SMS bool
		Since              int64
		Observation        *c.Observation
	}
	read := func() sample {
		raw := r.admin("sample")
		var out sample
		if json.Unmarshal([]byte(raw), &out) != nil || strings.Contains(raw, "nonce") ||
			strings.Contains(raw, string(r.claim.Binding)) || strings.Contains(raw, string(r.claim.Credential)) {
			t.Fatal("invalid diagnostic readout")
		}
		return out
	}
	good := c.Observation{Charge: "full", Percent: 80, DeciC: 320, Exchanged: true, Saved: true, Continued: true}
	post := func(o *c.Observation) int64 {
		r.ticks += 10 * time.Second
		report := ready(r.poll(200))
		report.Observation = o
		r.report(report, both)
		s := read()
		if !s.Mobile || !s.Calls || !s.SMS || (s.Observation == nil) != (o == nil) ||
			o != nil && *s.Observation != *o {
			t.Fatal("observation changed eligibility or readings")
		}
		return s.Since
	}
	if _, err := r.Admin("sample"); err == nil || post(nil) != 0 {
		t.Fatal("missing evidence")
	}
	start := post(&good)
	if start == 0 || post(&good) != start {
		t.Fatal("lost continuous evidence")
	}
	for _, change := range []func(*c.Observation){
		func(o *c.Observation) { o.Charge = "unplugged" },
		func(o *c.Observation) { o.Percent = 19 },
		func(o *c.Observation) { o.DeciC = 450 },
		func(o *c.Observation) { o.DeciC = 49 },
		func(o *c.Observation) { o.Saved = false },
		func(o *c.Observation) { o.Exchanged = false },
	} {
		bad := good
		change(&bad)
		if post(&bad) != 0 || post(&good) == start {
			t.Fatal("missed break between samples")
		}
		start = read().Since
	}
	fresh := good
	fresh.Continued = false
	if post(&fresh) == start {
		t.Fatal("continued across Pixel restart")
	}
	start = read().Since
	r.sip = false
	if s := read(); s.Calls || !s.SMS || s.Since != 0 {
		t.Fatal("lost contact did not interrupt calls alone")
	}
	r.sip = true
	if post(&good) == start {
		t.Fatal("continued across lost contact")
	}
	start = read().Since
	r.ticks += c.ReportTTL
	if _, err := r.Admin("sample"); err == nil || post(&good) == start {
		t.Fatal("stale observation")
	}
	start = read().Since
	r.ticks += c.ReportTTL
	if post(&good) == start {
		t.Fatal("unobserved expiry")
	}
	r.admin("sms off")
	if _, err := r.Admin("sample"); err == nil {
		t.Fatal("reused evidence after switch change")
	}
	r.restart()
	if _, err := r.Admin("sample"); err == nil {
		t.Fatal("restored live evidence")
	}
}

func TestSamplesObserveBreaksOnSilentContactChangeAndSameTickReset(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("calls on")
	r.admin("sms on")
	source := &fakeSource{peer: "192.168.10.5:32000", id: "contact-1"}
	v := &Voice{Slot: r.Slot, source: source, publish: func(string, string) error { return nil }}
	if err := v.attach(); err != nil {
		t.Fatal(err)
	}
	both := c.Routes{Calls: true, SMS: true}
	good := c.Observation{Charge: "charging", Percent: 85, DeciC: 310, Exchanged: true, Saved: true, Continued: true}
	post := func(advance time.Duration, o *c.Observation) int64 {
		r.ticks += advance
		report := ready(r.poll(200))
		report.Observation = o
		r.report(report, both)
		var out struct {
			Since int64
		}
		if err := json.Unmarshal([]byte(r.admin("sample")), &out); err != nil {
			t.Fatal(err)
		}
		return out.Since
	}
	// First healthy sample at elapsed == 0 still gets a positive continuity marker.
	start := post(0, &good)
	if start <= 0 {
		t.Fatalf("expected positive marker at elapsed 0, got %d", start)
	}
	if got := post(10*time.Second, &good); got != start {
		t.Fatalf("lost steady marker across identical contact: %d != %d", got, start)
	}
	// SIP contact silently changes between reports without an intermediate check.
	source.id = "contact-2"
	afterChange := post(10*time.Second, &good)
	if afterChange <= start {
		t.Fatalf("silent SIP contact change preserved steady marker: %d <= %d", afterChange, start)
	}
	// A break and recovery at the exact same tick still receives a strictly new marker.
	fresh := good
	fresh.Continued = false
	sameTick := post(0, &fresh)
	if sameTick <= afterChange {
		t.Fatalf("same-tick break reused steady marker: %d <= %d", sameTick, afterChange)
	}
}
