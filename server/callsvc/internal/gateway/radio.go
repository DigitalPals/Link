package gateway

import (
	"sync"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// The Pixel's mobile reception (gateway/contract/README.md, "The Pixel's
// mobile reception"): the latest sample while it is fresh, a 24-hour
// history in 5-minute buckets for the apps' Status screen, and the
// Gateway's mobile service for Link's line watch. Only the history is saved
// (radio_store.go), so a restart keeps it; a new or ended pairing clears it.
// Display and the line watch only: it never changes a route.

// radioSample is the latest radio a report carried, aged from its own poll.
type radioSample struct {
	radio  c.Radio
	issued time.Duration
}

// radioBucket is one bucket of the history, by Link's wall clock.
type radioBucket struct {
	start     time.Time
	low, high int
	rats      map[client.GatewayRAT]int
	noService bool
}

// radioState is everything the slot keeps about the Pixel's reception.
type radioState struct {
	latest  *radioSample
	buckets []radioBucket // Oldest first, at most one per 5 minutes.
	// broke: since the line watch last asked, the service changed between
	// in and out (out, emergency or off), or samples resumed after a gap.
	// A sample whose service is unknown changes nothing.
	broke bool
	// knownIn is whether the latest sample with a known service was in;
	// known says there has been one since the last gap.
	knownIn, known bool

	// Persistence (radio_store.go). ioMu is never taken while holding
	// Slot.mu; the rest is guarded by Slot.mu.
	ioMu               sync.Mutex
	store              *radioStore
	gen, writtenGen    uint64
	pending            *timingWrite
	lastPersistErrKind uint8
}

// reset forgets the reception and removes the saved history.
func (r *radioState) reset() {
	r.latest, r.buckets, r.broke, r.knownIn, r.known = nil, nil, false, false, false
	r.stagePurgeLocked()
}

// record keeps a report's radio, sampled after the challenge issued at
// issued (Link's elapsed clock), received at now (Link's wall clock).
func (s *Slot) recordRadio(radio *c.Radio, issued time.Duration, now time.Time) {
	if radio == nil {
		return
	}
	r := &s.radio
	if previous := r.latest; previous == nil || !s.fresh(previous.issued) {
		r.broke, r.known = true, false
	}
	if radio.Service != client.GatewayServiceUnknown {
		in := radio.Service == client.GatewayServiceIn
		if r.known && r.knownIn != in {
			r.broke = true
		}
		r.knownIn, r.known = in, true
	}
	r.latest = &radioSample{radio: *radio, issued: issued}

	start := now.UTC().Truncate(client.GatewayRadioBucketDuration)
	changed := true
	if n := len(r.buckets); n > 0 && !start.After(r.buckets[n-1].start) {
		// The same bucket, or Link's clock went back: count it in the newest.
		before := r.buckets[n-1].view()
		r.buckets[n-1].add(radio)
		changed = r.buckets[n-1].view() != before
	} else {
		b := radioBucket{start: start, low: radio.Level, high: radio.Level, rats: map[client.GatewayRAT]int{}}
		b.add(radio)
		r.buckets = append(r.buckets, b)
	}
	s.pruneRadio(now)
	if changed {
		// Save what the apps would show differently: a new bucket, or the
		// newest one's bars, network or service changed. The writer
		// coalesces, and stopping saves the rest.
		s.stageRadioSaveLocked()
	}
}

func (b *radioBucket) add(radio *c.Radio) {
	b.low, b.high = min(b.low, radio.Level), max(b.high, radio.Level)
	b.rats[radio.RAT]++
	if radio.Service != client.GatewayServiceIn {
		b.noService = true
	}
}

// rat is the bucket's most common network kind; a tie goes to the faster.
func (b *radioBucket) rat() client.GatewayRAT {
	best, count := client.GatewayRATUnknown, 0
	for _, rat := range client.AllGatewayRATs {
		if n := b.rats[rat]; n > count {
			best, count = rat, n
		}
	}
	return best
}

// pruneRadio drops buckets that ended more than 24 hours ago.
func (s *Slot) pruneRadio(now time.Time) {
	cut := now.UTC().Add(-client.GatewayRadioHistory)
	r := &s.radio
	i := 0
	for i < len(r.buckets) && !r.buckets[i].start.Add(client.GatewayRadioBucketDuration).After(cut) {
		i++
	}
	if i > 0 {
		r.buckets = append([]radioBucket(nil), r.buckets[i:]...)
	}
}

func (s *Slot) fresh(issued time.Duration) bool {
	age := s.elapsed() - issued
	return age >= 0 && age < c.ReportTTL
}

// radioView is the latest sample while it is fresh, for paired and
// legacy_trial only.
func (s *Slot) radioView() *client.GatewayRadio {
	r := s.radio.latest
	if r == nil || s.pair == (record{}) || !s.fresh(r.issued) {
		return nil
	}
	return &client.GatewayRadio{
		Service: r.radio.Service, Level: r.radio.Level, RAT: r.radio.RAT,
		RSRP: copyInt(r.radio.RSRP), RSRQ: copyInt(r.radio.RSRQ), SINR: copyInt(r.radio.SINR),
		Roaming: r.radio.Roaming, AgeSeconds: int((s.elapsed() - r.issued) / time.Second),
	}
}

func copyInt(v *int) *int {
	if v == nil {
		return nil
	}
	n := *v
	return &n
}

// radioHistory is the last 24 hours, oldest first; never nil.
func (s *Slot) radioHistory() []client.GatewayRadioBucket {
	out := []client.GatewayRadioBucket{}
	if s.pair == (record{}) {
		return out
	}
	s.pruneRadio(s.now())
	for _, b := range s.radio.buckets {
		out = append(out, b.view())
	}
	return out
}

// Service is the Gateway's mobile service as Link's line watch sees it.
type Service int

const (
	// ServiceNotPaired: no ordinary pairing, so the issue doesn't apply.
	ServiceNotPaired Service = iota
	// ServiceUnknown: paired, but no fresh report carries radio (reports
	// stopped, or the Gateway doesn't send it; other checks cover that), or
	// the latest sample's service is unknown. Not bad: the watch keeps its
	// state, as for any check that couldn't answer.
	ServiceUnknown
	// ServiceIn: the latest fresh sample says the SIM is on a mobile network.
	ServiceIn
	// ServiceOut: the latest fresh sample says it isn't: out of service,
	// emergency calls only, or radio off.
	ServiceOut
)

// LineService is the Gateway's mobile service for Link's line watch, and
// whether the run of equal samples broke since the watch last asked: the
// service changed, or samples resumed after a gap. Only the line watch
// calls it.
func (s *Slot) LineService() (Service, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.usable() {
		s.radio.broke = false
		return ServiceNotPaired, false
	}
	r := s.radio.latest
	if r == nil || !s.fresh(r.issued) || r.radio.Service == client.GatewayServiceUnknown {
		// No answer: the watch keeps its state, and a pending break waits
		// for the next known sample.
		return ServiceUnknown, false
	}
	broke := s.radio.broke
	s.radio.broke = false
	if r.radio.Service == client.GatewayServiceIn {
		return ServiceIn, broke
	}
	return ServiceOut, broke
}

// Health is the Gateway's part of GET /v1/status.
func (s *Slot) Health() client.GatewayHealth {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.status()
	h := client.GatewayHealth{
		State: st.State, Online: st.Pixel != nil, Calls: st.Calls, SMS: st.SMS,
		LastSeenAt: st.LastSeenAt, AppVersion: st.AppVersion, Radio: st.Radio,
		RadioHistory: s.radioHistory(),
	}
	if r := s.live.report; st.Pixel != nil && r != nil && r.Observation != nil {
		o := r.Observation
		h.Battery = &client.GatewayBattery{Percent: o.Percent, Charge: client.GatewayCharge(o.Charge), DeciC: o.DeciC}
		// The same fresh report's battery health and care, when the
		// Gateway sent them (display only).
		if b := r.Battery; b != nil {
			h.Battery.Health, h.Battery.Care = b.Health, b.Care
			h.Battery.Cycles, h.Battery.CareLimitPercent = cloneInt(b.Cycles), cloneInt(b.Limit)
		}
	}
	return h
}

func cloneInt(p *int) *int {
	if p == nil {
		return nil
	}
	v := *p
	return &v
}
