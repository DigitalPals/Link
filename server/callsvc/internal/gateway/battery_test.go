package gateway

import (
	"bytes"
	"crypto/tls"
	"net/http/httptest"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// pixelHTTP sends requests to the listener's handler from the Pixel's
// reserved address, with optional extra header lines.
type pixelHTTP struct {
	r *rig
	h *handler
}

func newPixelHTTP(r *rig) *pixelHTTP {
	return &pixelHTTP{r: r, h: &handler{slot: r.Slot, lan: netip.MustParsePrefix("192.168.10.0/24"), pixel: netip.MustParseAddr("192.168.10.5")}}
}

func (p *pixelHTTP) post(path string, body []byte, want int, headers ...[2]string) *httptest.ResponseRecorder {
	p.r.Helper()
	req := httptest.NewRequest("POST", path, bytes.NewReader(body))
	req.RemoteAddr = "192.168.10.5:40000"
	req.TLS = &tls.ConnectionState{Version: tls.VersionTLS13}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+string(p.r.claim.Credential))
	for _, h := range headers {
		req.Header.Add(h[0], h[1])
	}
	p.h.requests = 0 // Many polls in one test minute.
	rec := httptest.NewRecorder()
	p.h.ServeHTTP(rec, req)
	if rec.Code != want {
		p.r.Fatalf("%s: HTTP %d, want %d", path, rec.Code, want)
	}
	return rec
}

// poll polls with the given header lines and returns the raw challenge.
func (p *pixelHTTP) poll(headers ...[2]string) []byte {
	p.r.Helper()
	rec := p.post(c.PollPath, wire(c.Poll{Binding: p.r.claim.Binding}), 200, headers...)
	if accepts := rec.Header().Values(c.AcceptsHeader); len(accepts) != 1 || !strings.Contains(","+accepts[0]+",", ",battery,") {
		p.r.Fatalf("accepts %q", accepts)
	}
	return rec.Body.Bytes()
}

func reads(v string) [2]string { return [2]string{c.ReadsHeader, v} }

// TestChargeLimitInChallenge: Link puts battery care's charge limit in the
// challenge only for a poll whose Link-Gateway-Reads lists charge-limit,
// then always, and the next challenge after a change carries the new
// limit. An older Gateway, which sends no header and decodes a challenge
// strictly, never gets the field; neither does any poll with a malformed
// header, and a challenge before the settings told the listener has none.
func TestChargeLimitInChallenge(t *testing.T) {
	r := newRig(t)
	r.pair()
	p := newPixelHTTP(r)
	limit := func(raw []byte) int {
		t.Helper()
		ch, err := c.Decode[c.Challenge](raw)
		if err != nil || !ch.Valid() {
			t.Fatalf("challenge %s", raw)
		}
		if ch.ChargeLimit == nil {
			if bytes.Contains(raw, []byte("chargeLimit")) {
				t.Fatalf("challenge %s", raw)
			}
			return 0
		}
		return *ch.ChargeLimit
	}

	// Not told yet: nothing to send, whatever the header says.
	if got := limit(p.poll(reads(c.ReadsChargeLimit))); got != 0 {
		t.Fatalf("before the settings: %d", got)
	}
	r.SetBatteryCare(client.DefaultBatteryCare())
	// An older Gateway: no header, no field. The challenge is the exact
	// form Gateway 0.13.4 decodes.
	raw := p.poll()
	if got := limit(raw); got != 0 || !strings.HasPrefix(string(raw), `{"nonce":"`) || !strings.HasSuffix(string(raw), `,"enabled":{"calls":false,"sms":false}}`) {
		t.Fatalf("old Gateway challenge %s", raw)
	}
	if got := limit(p.poll(reads(c.ReadsChargeLimit))); got != 80 {
		t.Fatalf("default: %d, want 80", got)
	}
	if got := limit(p.poll(reads(" clock , charge-limit "))); got != 80 {
		t.Fatalf("with another token: %d, want 80", got)
	}
	for _, bad := range [][][2]string{
		{reads("Charge-Limit")},
		{reads("charge_limit")},
		{reads("charge-limit,")},
		{reads("")},
		{reads(c.ReadsChargeLimit), reads(c.ReadsChargeLimit)},
		{reads(strings.Repeat("x", 33) + ",charge-limit")},
		{{c.AcceptsHeader, c.ReadsChargeLimit}},
	} {
		if got := limit(p.poll(bad...)); got != 0 {
			t.Fatalf("malformed header %q: %d", bad, got)
		}
	}

	// A change reaches the next challenge.
	r.SetBatteryCare(client.BatteryCare{Enabled: true, LimitPercent: 65})
	if got := limit(p.poll(reads(c.ReadsChargeLimit))); got != 65 {
		t.Fatalf("new limit: %d, want 65", got)
	}
	r.SetBatteryCare(client.BatteryCare{Enabled: false, LimitPercent: 65})
	if got := limit(p.poll(reads(c.ReadsChargeLimit))); got != client.ChargeLimitNone {
		t.Fatalf("off: %d, want 100", got)
	}

	// The report still answers that challenge, and the header elsewhere
	// changes nothing.
	ch, _ := c.Decode[c.Challenge](p.poll(reads(c.ReadsChargeLimit)))
	r.ticks += time.Second
	p.post(c.ReportPath, wire(ready(ch)), 200, reads(c.ReadsChargeLimit))
}

// TestBatteryInStatus: the report's battery reaches GET /v1/status's
// gateway.battery while the report is fresh and carries the background
// evidence; a malformed one is refused like any malformed report.
func TestBatteryInStatus(t *testing.T) {
	r := newRig(t)
	r.pair()
	p := newPixelHTTP(r)
	// report answers a fresh challenge with battery, given as JSON ("" for
	// none), after the other fields, as the Gateway sends it.
	report := func(battery string, observed bool, want int) {
		t.Helper()
		ch, err := c.Decode[c.Challenge](p.poll(reads(c.ReadsChargeLimit)))
		if err != nil {
			t.Fatal(err)
		}
		rep := ready(ch)
		if observed {
			rep.Observation = &c.Observation{Charge: "full", Percent: 80, DeciC: 304, Exchanged: true, Saved: true}
		}
		raw := wire(rep)
		if battery != "" {
			raw = append(raw[:len(raw)-1], []byte(`,"battery":`+battery+`}`)...)
		}
		r.ticks += time.Second
		p.post(c.ReportPath, raw, want)
	}

	report(`{"health":"good","cycles":312,"care":"on","limit":80}`, true, 200)
	h := r.Health()
	if b := h.Battery; b == nil || b.Percent != 80 || b.Health != client.GatewayBatteryGood || b.Cycles == nil || *b.Cycles != 312 ||
		b.Care != client.GatewayBatteryCareOn || b.CareLimitPercent == nil || *b.CareLimitPercent != 80 || h.Validate() != nil {
		t.Fatalf("battery %+v", h.Battery)
	}

	// Care unavailable, no cycle count.
	report(`{"health":"overheat","care":"unavailable"}`, true, 200)
	if b := r.Health().Battery; b == nil || b.Health != client.GatewayBatteryOverheat || b.Cycles != nil ||
		b.Care != client.GatewayBatteryCareUnavailable || b.CareLimitPercent != nil {
		t.Fatalf("unavailable %+v", b)
	}

	// An older Gateway: no battery, the status has the evidence only.
	report("", true, 200)
	if b := r.Health().Battery; b == nil || *b != (client.GatewayBattery{Percent: 80, Charge: client.GatewayFull, DeciC: 304}) {
		t.Fatalf("no battery %+v", b)
	}

	// Without background evidence there is no gateway.battery at all.
	report(`{"health":"good","care":"off"}`, false, 200)
	if h := r.Health(); h.Battery != nil || h.Validate() != nil {
		t.Fatalf("battery without evidence %+v", h.Battery)
	}

	// Malformed: refused, and the routes close as for any bad report.
	for _, bad := range []string{
		`{"health":"good","care":"on"}`,
		`{"health":"good","care":"off","limit":80}`,
		`{"health":"hot","care":"off"}`,
		`{"care":"off"}`,
		`{"health":"good"}`,
		`{"health":"good","care":"on","limit":82}`,
		`{"health":"good","care":"off","cycles":-1}`,
		`{"health":"good","care":"off","serial":"x"}`,
		`null`,
	} {
		report(bad, true, 400)
		if h := r.Health(); h.Online || h.Battery != nil {
			t.Fatalf("a refused battery %s counted: %+v", bad, h.Battery)
		}
	}

	// The fixture, with the observation the Gateway adds before clock.
	ch, err := c.Decode[c.Challenge](p.poll(reads(c.ReadsChargeLimit)))
	if err != nil {
		t.Fatal(err)
	}
	fixture, err := os.ReadFile("../../../../gateway/contract/fixtures/report-battery.json")
	if err != nil {
		t.Fatal(err)
	}
	fix, err := c.Decode[c.Report](bytes.TrimSpace(fixture))
	if err != nil || fix.Battery == nil {
		t.Fatalf("fixture %v", err)
	}
	fix.Nonce = ch.Nonce
	fix.Observation = &c.Observation{Charge: "full", Percent: 80, DeciC: 304, Exchanged: true, Saved: true}
	r.ticks += time.Second
	p.post(c.ReportPath, wire(fix), 200)
	if b := r.Health().Battery; b == nil || b.Health != fix.Battery.Health || b.Care != fix.Battery.Care ||
		*b.Cycles != *fix.Battery.Cycles || *b.CareLimitPercent != *fix.Battery.Limit {
		t.Fatalf("fixture battery %+v", b)
	}

	// Stale: gone.
	report(`{"health":"good","care":"off"}`, true, 200)
	r.ticks += c.ReportTTL
	if h := r.Health(); h.Battery != nil || h.Validate() != nil {
		t.Fatalf("stale battery %+v", h.Battery)
	}
}
