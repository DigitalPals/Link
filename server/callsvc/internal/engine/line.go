package engine

import (
	"context"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// TrunkProbe checks the Pixel Gateway SIP registration in Asterisk
// (internal/gateway.Voice checks Asterisk's registrar and OPTIONS state; tests
// use a fake). An error means the check itself failed: the answer is unknown.
type TrunkProbe interface {
	TrunkRegistered(ctx context.Context) (bool, error)
}

// GatewayService is the paired Gateway's mobile service for the line watch
// (internal/gateway.Slot.LineService): its state, and whether the run of
// equal samples broke since the last call.
type GatewayService interface {
	LineService() (gateway.Service, bool)
}

// trunkProbeTimeout bounds one trunk check.
const trunkProbeTimeout = 10 * time.Second

// lineWatch follows one contract.LineIssue.
type lineWatch struct {
	bad   bool      // the latest known observation
	since time.Time // when the run of equal observations began
	down  bool      // announced down to the phones, not yet restored
	// quiet: announced down, then cleared without a push because it stopped
	// applying (lineNotApplicable). The phones still show "down", so if the
	// issue turns good later in this run they still get "restored". In memory
	// only: a restart forgets it.
	quiet bool
}

type lineObservation int

const (
	lineUnknown lineObservation = iota // no answer: keep the current state
	lineGood
	lineBad
	// lineNotApplicable: the issue does not apply right now (a route is
	// intentionally switched off, unpaired, or unsupported). An earlier "down"
	// ends without a push: "works again" would be untrue while it is off. If
	// the issue becomes applicable and good later in this run, the phones get
	// "restored" after all (lineWatch.quiet).
	lineNotApplicable
)

// initLineLocked sets up the line watch from the persisted announcements.
// An issue that was down before a restart stays down (no second "down"
// push) and is restored after LineRestoredAfter of good checks. An issue
// that is no longer watched (no trunk probe, SMS not configured) is cleared
// at the first check (lineUnwatched) without a push: a "restored" would claim
// that something works again, and the "down" the phones show still holds.
// An issue this version does not know is dropped.
func (e *Engine) initLineLocked() {
	e.line = make(map[contract.LineIssue]*lineWatch, len(contract.AllLineIssues))
	for _, issue := range contract.AllLineIssues {
		e.line[issue] = &lineWatch{since: e.startedAt}
	}
	for issue := range e.state.LineDown {
		if e.line[issue] == nil {
			delete(e.state.LineDown, issue)
		}
	}
	for _, issue := range contract.AllLineIssues {
		if _, down := e.state.LineDown[issue]; !down {
			continue
		}
		if !e.lineWatched(issue) {
			e.lineUnwatched = append(e.lineUnwatched, issue)
			continue
		}
		w := e.line[issue]
		w.bad, w.down = true, true
	}
}

func (e *Engine) lineWatched(issue contract.LineIssue) bool {
	switch issue {
	case contract.LineTrunkUnregistered:
		return e.cfg.TrunkProbe != nil
	case contract.LineSMSUnavailable:
		return e.sms != nil
	case contract.LineGatewayNoService:
		return e.cfg.Gateway != nil
	}
	return true
}

// StartLineWatch checks the line now and then every LineCheckInterval until
// Engine.Close. Each issue that stays bad for LineDownAfter is announced down
// with a line.status push to every enabled phone, and restored after
// LineRestoredAfter of good checks.
func (e *Engine) StartLineWatch() {
	e.StartOpenAIWatch()
	e.wg.Add(1)
	go func() {
		defer e.wg.Done()
		e.checkLine(e.baseCtx)
		ticker := time.NewTicker(e.cfg.LineCheckInterval)
		defer ticker.Stop()
		for {
			select {
			case <-e.baseCtx.Done():
				return
			case <-ticker.C:
				e.checkLine(e.baseCtx)
			}
		}
	}()
}

// checkLine runs one check of every issue and sends the pushes for the
// transitions it finds.
func (e *Engine) checkLine(ctx context.Context) {
	e.checkAI()
	trunk := lineUnknown
	var probeErr error
	if e.cfg.TrunkProbe != nil {
		if toggle, ok := e.cfg.TrunkProbe.(interface{ CallsEnabled() bool }); ok && !toggle.CallsEnabled() {
			trunk = lineNotApplicable
		} else {
			pctx, cancel := context.WithTimeout(ctx, trunkProbeTimeout)
			registered, err := e.cfg.TrunkProbe.TrunkRegistered(pctx)
			cancel()
			switch {
			case err != nil:
				probeErr = err
			case registered:
				trunk = lineGood
			default:
				trunk = lineBad
			}
		}
	}

	smsDisabled := false
	if e.sms != nil {
		if toggle, ok := e.sms.(interface{ SMSEnabled() bool }); ok && !toggle.SMSEnabled() {
			smsDisabled = true
		}
	}

	// The Gateway's mobile service: not applicable without a pairing,
	// unknown while its reports have stopped or carry no radio.
	gatewayService := lineUnknown
	gatewayBroke := false
	if e.cfg.Gateway != nil {
		service, broke := e.cfg.Gateway.LineService()
		gatewayBroke = broke
		switch service {
		case gateway.ServiceNotPaired:
			gatewayService = lineNotApplicable
		case gateway.ServiceIn:
			gatewayService = lineGood
		case gateway.ServiceOut:
			gatewayService = lineBad
		}
	}

	type transition struct {
		issue  contract.LineIssue
		status contract.LineStatus
		badFor time.Duration
	}
	var transitions []transition
	cleared := false

	e.mu.Lock()
	now := e.now()
	// Issues announced down before a restart that are no longer watched:
	// cleared without a push (see initLineLocked).
	for _, issue := range e.lineUnwatched {
		delete(e.state.LineDown, issue)
		cleared = true
		e.log.Info("line issue no longer watched; cleared without alerting phones", "issue", issue)
	}
	e.lineUnwatched = nil
	// The probe's error text is "exit status 1" or a timeout: no number.
	if probeErr != nil && !e.trunkProbeFailing {
		e.log.Warn("trunk registration check failed; trunk state unknown", "error", probeErr)
	} else if probeErr == nil && e.trunkProbeFailing {
		e.log.Info("trunk registration check works again")
	}
	e.trunkProbeFailing = probeErr != nil
	e.trunkRegistered = trunk == lineGood
	if trunk == lineNotApplicable {
		e.trunkChecked = false
	} else {
		e.trunkChecked = e.trunkChecked || trunk != lineUnknown
	}

	obs := map[contract.LineIssue]lineObservation{
		contract.LineTrunkUnregistered:   trunk,
		contract.LineAsteriskUnreachable: lineGood,
		contract.LineSMSUnavailable:      lineUnknown,
		contract.LineGatewayNoService:    gatewayService,
	}
	// A run of equal Gateway samples that broke between two checks starts again now.
	broke := map[contract.LineIssue]bool{contract.LineGatewayNoService: gatewayBroke}
	if !e.ariConnected {
		obs[contract.LineAsteriskUnreachable] = lineBad
	}
	// Until the first SMS sync or send has an answer from the provider, the
	// SMS state is unknown (no false "restored" after a restart while SMS is
	// still down). When SMS is intentionally off or unpaired, it does not apply.
	if e.sms != nil {
		if smsDisabled {
			e.smsStatus = contract.SMSAvailabilityUnconfigured
			e.smsStatusKnown = false
			obs[contract.LineSMSUnavailable] = lineNotApplicable
		} else if e.smsStatusKnown {
			switch e.smsStatus {
			case contract.SMSAvailabilityReady:
				obs[contract.LineSMSUnavailable] = lineGood
			case contract.SMSAvailabilityUnsupported, contract.SMSAvailabilityUnconfigured:
				// Never alerted; it ends an earlier "down" without a push.
				obs[contract.LineSMSUnavailable] = lineNotApplicable
			case contract.SMSAvailabilityUnavailable:
				obs[contract.LineSMSUnavailable] = lineBad
			}
		}
	}
	for _, issue := range contract.AllLineIssues {
		w := e.line[issue]
		o := obs[issue]
		if o == lineUnknown {
			continue
		}
		if o == lineNotApplicable {
			if w.down {
				w.down, w.quiet = false, true
				delete(e.state.LineDown, issue)
				cleared = true
				e.log.Info("line issue no longer applies; cleared without alerting phones", "issue", issue)
			}
			w.bad, w.since = false, now
			continue
		}
		if bad := o == lineBad; bad != w.bad || broke[issue] {
			w.bad, w.since = bad, now
		}
		switch {
		case w.bad && !w.down && now.Sub(w.since) >= e.cfg.LineDownAfter:
			w.down, w.quiet = true, false
			e.state.LineDown[issue] = now.UTC().Truncate(time.Second)
			transitions = append(transitions, transition{issue: issue, status: contract.LineDown, badFor: now.Sub(w.since)})
		case !w.bad && w.down && now.Sub(w.since) >= e.cfg.LineRestoredAfter:
			w.down = false
			delete(e.state.LineDown, issue)
			transitions = append(transitions, transition{issue: issue, status: contract.LineRestored})
		case !w.bad && w.quiet && now.Sub(w.since) >= e.cfg.LineRestoredAfter:
			// Cleared quietly earlier in this run and good again: the "down"
			// the phones still show ends with the usual "restored".
			w.quiet = false
			transitions = append(transitions, transition{issue: issue, status: contract.LineRestored})
		}
	}
	for _, t := range transitions {
		kind := contract.ActivityLineRestored
		if t.status == contract.LineDown {
			kind = contract.ActivityLineDown
		}
		e.recordActivityLocked(contract.ActivityEvent{Kind: kind, Issue: t.issue})
	}
	var targets []contract.PushTarget
	if len(transitions) > 0 || cleared {
		e.saveAsyncLocked("checkLine", store.DomainState)
	}
	if len(transitions) > 0 {
		targets = notifyTargets(e.enabledDevicesLocked(), contract.PushLineStatus)
	}
	e.mu.Unlock()

	for _, t := range transitions {
		switch {
		case t.status == contract.LineDown:
			e.log.Warn("line issue down; alerting phones", "issue", t.issue, "bad_for", t.badFor.Truncate(time.Second), "push_targets", len(targets))
		default:
			e.log.Info("line issue restored; alerting phones", "issue", t.issue, "push_targets", len(targets))
		}
		msg := contract.NewLineStatusPush(t.issue, t.status, now)
		for _, target := range targets {
			e.push.Enqueue(e.baseCtx, target, msg, nil)
		}
	}
}

// lineIssuesDownLocked lists the issues announced down, in AllLineIssues
// order; never nil.
func (e *Engine) lineIssuesDownLocked() []contract.LineIssue {
	out := []contract.LineIssue{}
	for _, issue := range contract.AllLineIssues {
		if w := e.line[issue]; w != nil && w.down {
			out = append(out, issue)
		}
	}
	return out
}
