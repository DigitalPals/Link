package gateway

import (
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Device warnings do not affect call admission or line health. A new pairing
// starts with a clean slate. A gap breaks the run of evidence in either direction.
type deviceAlerts struct {
	announced   bool
	candidate   bool
	tracking    bool
	since, last time.Duration
}

func (a *deviceAlerts) observe(now time.Duration, bad, known bool) client.GatewayChange {
	if !known || a.announced == bad {
		a.tracking = false
		return ""
	}
	if !a.tracking || a.candidate != bad || now < a.last || now-a.last >= client.GatewayReportTTL {
		a.since = now
		a.tracking = true
		a.candidate = bad
	}
	a.last = now
	if now-a.since < time.Minute {
		return ""
	}
	a.announced = bad
	a.tracking = false
	return pick(bad, client.GatewayChangeWarning, client.GatewayChangeRecovered)
}

// reportDevice runs under the slot lock. One known fault is enough to warn,
// but a recovery needs fresh evidence for every managed choice and power.
// A user who revoked permission locally can leave choices saved on Link.
func (s *Slot) reportDevice(want *c.Management, got *c.ManagementReport, received time.Duration) {
	if s.notify == nil || !s.usable() {
		return
	}
	if want == nil || got == nil || got.Revision != want.Revision || got.Revision != s.management.prefs.Revision {
		s.alerts.observe(received, false, false)
		return
	}
	bad := got.Power == client.GatewayPowerHot || got.Power == client.GatewayPowerUnplugged || got.Power == client.GatewayPowerDraining
	clear := got.Power == client.GatewayPowerOK
	check := func(on bool, state client.GatewayManagementState) {
		if state == client.GatewayManagementPending {
			clear = false
			return
		}
		if !got.Consent && on {
			return // The owner opted out locally.
		}
		if state == client.GatewayManagementUnavailable || on && state == client.GatewayManagementChanged {
			bad = true
		}
		if on && state != client.GatewayManagementApplied || !on && state != client.GatewayManagementOff {
			clear = false
		}
	}
	check(want.Silent, got.Silent)
	check(want.Screen, got.Screen)
	check(want.Media, got.Media)
	if change := s.alerts.observe(received, bad, bad || clear); change != "" {
		s.notices = append(s.notices, notice{change, s.now()})
	}
}
