package engine

import (
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// ReportRing never changes call state, takes the line or triggers an event.
// Attribute reports to the authenticated phone and the exact offer it saw.
// Keep the first result for each stage, independently of HTTP arrival order.
func (e *Engine) ReportRing(dev contract.DeviceID, id contract.CallID, r contract.RingReport) *APIError {
	e.mu.Lock()
	defer e.mu.Unlock()
	c, d := e.state.Calls[id], e.state.Devices[dev]
	if c == nil || d == nil || !d.Enabled || d.Revoked || c.Direction != contract.DirectionInbound ||
		(c.EndedAt != nil && e.now().Sub(*c.EndedAt) > 5*time.Minute) {
		return apiErr(contract.ErrNotFound, "call not found")
	}
	if fe := r.Validate(d.Platform); fe != nil {
		return fieldAPIErr(fe.Code, fe.Field, "invalid ring measurement")
	}
	for i := range c.RingAttempts {
		a := &c.RingAttempts[i]
		if a.DeviceID != dev || a.Ring != r.Ring {
			continue
		}
		stage, _, _ := strings.Cut(r.Event, "_")
		for _, old := range a.Reports {
			prev, _, _ := strings.Cut(old.Event, "_")
			if old.Source == r.Source && prev == stage {
				return nil
			}
		}
		a.Reports = append(a.Reports, r)
		return nil
	}
	return apiErr(contract.ErrNotFound, "ring not offered")
}
