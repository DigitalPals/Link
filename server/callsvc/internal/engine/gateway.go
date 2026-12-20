package engine

import (
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// NotifyGateway tells every enabled phone that the Link Gateway was paired,
// removed or switched, reports a power or settings change, or missed a call
// (gateway.changed, section 5), so a change the owner didn't make, or a
// call that never reached Link, is noticed. at is when it happened. It
// never waits for delivery, and the log holds the change alone. A missed
// call during quiet hours is recorded in the activity log but sends no
// push: like a call that arrives then, it should not disturb anyone.
func (e *Engine) NotifyGateway(change contract.GatewayChange, at time.Time) {
	e.mu.Lock()
	targets := notifyTargets(e.enabledDevicesLocked(), contract.PushGatewayChanged)
	if kind, ok := contract.GatewayActivity(change); ok {
		e.recordActivityLocked(contract.ActivityEvent{Kind: kind})
		e.saveAsyncLocked("NotifyGateway", store.DomainActivity)
	}
	quiet := change == contract.GatewayChangeCallMissed && contract.QuietHoursActive(e.state.Settings.QuietHours, e.now())
	e.mu.Unlock()
	if quiet {
		e.log.Info("gateway changed; quiet hours, no push", "change", string(change))
		return
	}
	e.log.Info("gateway changed; alerting phones", "change", string(change), "push_targets", len(targets))
	msg := contract.NewGatewayChangedPush(change, at)
	for _, target := range targets {
		e.push.Enqueue(e.baseCtx, target, msg, nil)
	}
}
