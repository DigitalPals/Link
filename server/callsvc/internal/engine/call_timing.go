package engine

import (
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
)

// callTrace tracks monotonic stage timestamps for one active call on Link.
// Held strictly in memory under Engine.mu and discarded when the call ends.
type callTrace struct {
	quality      *gateway.QualityRef
	termination  string
	mediaWaitMs  *int64
	mediaTimeout bool
	direction    voice.CallDir
	startAt      time.Duration

	hasState     bool
	stateAt      time.Duration
	hasPushQueue bool
	pushQueueAt  time.Duration
	hasARIRing   bool
	ariRingAt    time.Duration

	pushTargets  int
	pushSent     int
	pushFailed   int
	pushAttempts int
	hasPushFirst bool
	pushFirstAt  time.Duration
	hasPushLast  bool
	pushLastAt   time.Duration

	hasAnswerClaim bool
	answerClaimAt  time.Duration
	hasJoin        bool
	joinAt         time.Duration
	hasOriginate   bool
	originateAt    time.Duration
	hasTrunkAnswer bool
	trunkAnswerAt  time.Duration
	hasBridged     bool
	bridgedAt      time.Duration
}

func (e *Engine) elapsed() time.Duration {
	return e.cfg.Elapsed()
}

func (e *Engine) startCallTraceLocked(callID contract.CallID, dir voice.CallDir, startAt time.Duration) {
	if e.cfg.OnCallTiming == nil {
		return
	}
	ref := e.mobileLine.NewQualityRef()
	e.qualityRefs = append(e.qualityRefs, qualityRef{callID, ref})
	if len(e.qualityRefs) > contract.GatewayTimingMaxCalls {
		e.qualityRefs = e.qualityRefs[1:]
	}
	e.callTraces[callID] = &callTrace{
		quality:   ref,
		direction: dir,
		startAt:   startAt,
	}
}

func (e *Engine) markCallStateLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasState {
		tr.hasState = true
		tr.stateAt = at
	}
}

func (e *Engine) markInboundRingDone(callID contract.CallID, pushQueueAt, ariRingAt time.Duration, targets int) {
	if e.cfg.OnCallTiming == nil {
		return
	}
	e.mu.Lock()
	if tr := e.callTraces[callID]; tr != nil {
		tr.hasPushQueue = true
		tr.pushQueueAt = pushQueueAt
		tr.hasARIRing = true
		tr.ariRingAt = ariRingAt
		tr.pushTargets = targets
	}
	e.mu.Unlock()
}

func (e *Engine) onPushDelivery(ev push.DeliveryEvent) {
	if ev.Kind != contract.PushCallIncoming {
		return
	}
	at, now := e.elapsed(), e.now()
	e.mu.Lock()
	// EntityID has a suffix for a put-through. Use the original call ID and
	// ring for per-phone diagnostics, leaving the first-ring aggregate alone.
	if c := e.state.Calls[ev.CallID]; c != nil {
		for i := range c.RingAttempts {
			a := &c.RingAttempts[i]
			if a.DeviceID == ev.DeviceID && a.Ring == ev.Ring {
				a.ProviderAtMS = now.UnixMilli()
				a.ProviderResult = "failed"
				if ev.Delivered {
					a.ProviderResult = "accepted"
				}
				break
			}
		}
	}
	if tr := e.callTraces[contract.CallID(ev.EntityID)]; tr != nil {
		tr.pushAttempts += ev.Attempts
		if ev.Delivered {
			tr.pushSent++
			if !tr.hasPushFirst {
				tr.hasPushFirst = true
				tr.pushFirstAt = at
			}
		} else {
			tr.pushFailed++
		}
		tr.hasPushLast = true
		tr.pushLastAt = at
	}
	e.mu.Unlock()
}

func (e *Engine) markAnswerClaimLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasAnswerClaim {
		tr.hasAnswerClaim = true
		tr.answerClaimAt = at
	}
}

func (e *Engine) markJoinLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasJoin {
		tr.hasJoin = true
		tr.joinAt = at
	}
}

func (e *Engine) markOriginateLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasOriginate {
		tr.hasOriginate = true
		tr.originateAt = at
	}
}

func (e *Engine) markTrunkAnsweredLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasTrunkAnswer {
		tr.hasTrunkAnswer = true
		tr.trunkAnswerAt = at
	}
}

func (e *Engine) markBridgedLocked(callID contract.CallID, at time.Duration) {
	if tr := e.callTraces[callID]; tr != nil && !tr.hasBridged {
		tr.hasBridged = true
		tr.bridgedAt = at
	}
}

// Keep a specific Q.850 failure when the other leg clears normally.
func (e *Engine) noteHangupLocked(id contract.CallID, cause int) {
	tr := e.callTraces[id]
	if tr == nil || tr.termination == "network" {
		return
	}
	switch cause {
	case contract.CauseNormalClearing:
		tr.termination = "normal"
	case 27, 38, 41, 42, 44, 47, 102:
		tr.termination = "network"
	default:
		if tr.termination == "" {
			tr.termination = "unknown"
		}
	}
}

func (e *Engine) finishCallTraceLocked(callID contract.CallID, reason contract.EndReason, endedAt time.Time) *gateway.LinkCallTiming {
	tr := e.callTraces[callID]
	if tr == nil {
		// Recovery after a process restart has no monotonic start. Record
		// the interruption alone, without matching it to a new Pixel call.
		if c := e.state.Calls[callID]; c != nil && reason == contract.EndServiceRestart && e.cfg.OnCallTiming != nil {
			dir := voice.CallDirIn
			if c.Direction == contract.DirectionOutbound {
				dir = voice.CallDirOut
			}
			return &gateway.LinkCallTiming{Direction: dir, Termination: "server_restart", EndReason: string(reason), EndedAt: endedAt.UTC().Truncate(time.Second)}
		}
		return nil
	}
	delete(e.callTraces, callID)
	endElapsed := e.elapsed()
	durMs := max((endElapsed - tr.startAt).Milliseconds(), 0)

	msFrom := func(from, to time.Duration) *int64 {
		v := max((to - from).Milliseconds(), 0)
		return &v
	}

	if reason == contract.EndServiceRestart && tr.termination == "" {
		tr.termination = "server_restart"
	}
	if reason == contract.EndCompleted && tr.termination == "" {
		tr.termination = "normal"
	}
	out := &gateway.LinkCallTiming{
		QualityRef:   tr.quality,
		Termination:  tr.termination,
		MediaWaitMs:  tr.mediaWaitMs,
		MediaTimeout: tr.mediaTimeout,
		Direction:    tr.direction,
		EndReason:    string(reason),
		EndedAt:      endedAt.UTC().Truncate(time.Second),
		EndedElapsed: endElapsed,
		DurationMs:   durMs,
		PushTargets:  tr.pushTargets,
		PushSent:     tr.pushSent,
		PushFailed:   tr.pushFailed,
		PushAttempts: tr.pushAttempts,
	}
	if tr.hasState {
		out.StateMs = msFrom(tr.startAt, tr.stateAt)
	}
	if tr.hasPushQueue {
		out.PushQueueMs = msFrom(tr.startAt, tr.pushQueueAt)
	}
	if tr.hasARIRing {
		out.ARIRingMs = msFrom(tr.startAt, tr.ariRingAt)
	}
	if tr.hasPushFirst {
		out.PushFirstMs = msFrom(tr.startAt, tr.pushFirstAt)
	}
	if tr.hasPushLast {
		out.PushAllMs = msFrom(tr.startAt, tr.pushLastAt)
	}
	if tr.hasAnswerClaim {
		out.AnswerClaimMs = msFrom(tr.startAt, tr.answerClaimAt)
	}
	if tr.hasJoin {
		out.JoinMs = msFrom(tr.startAt, tr.joinAt)
	}
	if tr.hasOriginate {
		out.OriginateMs = msFrom(tr.startAt, tr.originateAt)
	}
	if tr.hasTrunkAnswer {
		out.TrunkAnswerMs = msFrom(tr.startAt, tr.trunkAnswerAt)
	}
	if tr.hasBridged {
		out.BridgedMs = msFrom(tr.startAt, tr.bridgedAt)
	}
	if tr.direction == voice.CallDirIn {
		if tr.hasAnswerClaim && tr.hasJoin {
			out.AnswerToJoinMs = msFrom(tr.answerClaimAt, tr.joinAt)
		}
		if tr.hasJoin && tr.hasBridged {
			out.JoinToBridgeMs = msFrom(tr.joinAt, tr.bridgedAt)
		}
		if tr.hasAnswerClaim && tr.hasBridged {
			out.AnswerToBridgeMs = msFrom(tr.answerClaimAt, tr.bridgedAt)
		}
	} else if tr.hasTrunkAnswer && tr.hasBridged {
		out.AnswerToBridgeMs = msFrom(tr.trunkAnswerAt, tr.bridgedAt)
	}
	return out
}

func (e *Engine) emitImmediateTiming(dir voice.CallDir, reason contract.EndReason, endedAt time.Time, startAt time.Duration) {
	if e.cfg.OnCallTiming == nil {
		return
	}
	endElapsed := e.elapsed()
	e.cfg.OnCallTiming(gateway.LinkCallTiming{
		Direction:    dir,
		EndReason:    string(reason),
		EndedAt:      endedAt.UTC().Truncate(time.Second),
		EndedElapsed: endElapsed,
		DurationMs:   max((endElapsed - startAt).Milliseconds(), 0),
	})
}
