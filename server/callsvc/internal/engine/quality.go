package engine

import (
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
)

// VoiceHealth is the independent watcher's one-bit readiness check. The
// public response contains no line state, device counts or identities.
func (e *Engine) VoiceHealth() string {
	h := e.AdminHealth()
	if h.Status != "ok" || h.EnabledDevices == 0 {
		return "degraded"
	}
	if e.cfg.Mobile != nil && !e.cfg.Mobile.VoiceHealthy() {
		return "degraded"
	}
	return "ok"
}

// Only the engine knows the call ID. The timing log correlates the
// phone's report with its call by pointer, including during teardown.
type qualityRef struct {
	id  contract.CallID
	ref *gateway.QualityRef
}

func (e *Engine) ReportQuality(dev contract.DeviceID, id contract.CallID, q contract.CallQuality) *APIError {
	if fe := q.Validate(); fe != nil {
		return fieldAPIErr(fe.Code, fe.Field, "invalid measurement")
	}
	e.mu.RLock()
	c, d := e.state.Calls[id], e.state.Devices[dev]
	if c == nil || d == nil || d.Revoked || !d.Enabled || c.OwnerDeviceID != dev || c.AnsweredAt == nil ||
		(c.State != contract.StateConnected && (c.State != contract.StateEnded || c.EndedAt == nil || e.now().Sub(*c.EndedAt) > 5*time.Minute)) {
		e.mu.RUnlock()
		return apiErr(contract.ErrNotFound, "call not found")
	}
	platform := d.Platform
	var ref *gateway.QualityRef
	for _, r := range e.qualityRefs {
		if r.id == id {
			ref = r.ref
			break
		}
	}
	e.mu.RUnlock()
	if ref == nil || e.cfg.OnHandsetQuality == nil {
		return apiErr(contract.ErrNotFound, "call not found")
	}
	e.cfg.OnHandsetQuality(ref, platform, q)
	return nil
}
