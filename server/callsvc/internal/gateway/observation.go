package gateway

import (
	"encoding/json"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Keep a break visible even if the next good poll arrives before the
// operator samples Link. This is diagnostic only. Never persist or use it
// for admission. Clearing readiness also clears this interval.
func (s *Slot) observe(previous snapshot, routes c.Routes) {
	if !routes.Calls || !routes.SMS || s.live.report == nil {
		return
	}
	o := s.live.report.Observation
	if o == nil || !o.Exchanged || !o.Saved || o.Charge == "unplugged" ||
		o.Percent < 20 || o.DeciC < 50 || o.DeciC >= 450 {
		return
	}
	now := s.elapsed()
	if age := now - previous.issued; o.Continued && previous.steadySince > 0 &&
		!previous.voiceLost && previous.contactID == s.live.contactID && age >= 0 && age < c.ReportTTL {
		s.live.steadySince = previous.steadySince
		return
	}
	if now <= s.lastSteady {
		now = s.lastSteady + 1
	}
	s.lastSteady = now
	s.live.steadySince = now
}

// Owner-only readout. Use the same live contact and deadline as a new call.
// The collector compares the boot-relative marker locally and discards it.
func (s *Slot) sample() (string, error) {
	routes := s.routes()
	r := s.live.report
	if r == nil || s.phase() != c.Paired {
		return "", errUnavailable
	}
	age := s.elapsed() - s.live.issued
	if age < 0 || age >= c.ReportTTL {
		return "", errUnavailable
	}
	out := struct {
		Mobile      bool           `json:"mobile"`
		Calls       bool           `json:"calls"`
		SMS         bool           `json:"sms"`
		Age         int64          `json:"age_ms"`
		Since       int64          `json:"since"`
		Observation *c.Observation `json:"observation"`
	}{
		Mobile: r.Selection == c.Matched && r.Network == c.Ready,
		Calls:  routes.Calls, SMS: routes.SMS, Age: age.Milliseconds(),
		Observation: r.Observation,
	}
	if routes.Calls && routes.SMS {
		out.Since = s.live.steadySince.Nanoseconds()
	}
	raw, err := json.Marshal(out)
	return string(raw), err
}
