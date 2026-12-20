package engine

import (
	"slices"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Suspected spam (call-service-api.md 4.19, docs/receptionist.md
// "Suspected spam", contract/spam.go).
//
// Google Phone on the Pixel labels some incoming calls as spam. Link
// Gateway reads that label and names the call in its report by the SIP
// Call-ID of the INVITE it sent to Link. The dialplan puts that Call-ID in
// the channel variable LINK_SIP_CALLID before the call enters Stasis, and
// ari.conf's channelvars send it with the StasisStart, so the engine knows
// it as the call arrives without asking ARI, and matches the label with it.
// contract.SpamLabelAction decides what the label does: the call gets the
// label and, while it still rings, Link sends it to the assistant on its
// own behalf (assistant_send.go).
//
// The Call-ID lives only in memory: never in the state file, a log, a
// response, an event or a push. It is forgotten 60 s after its call ended
// (contract.SpamLabelLateWindow). A label whose Call-ID names no call yet
// waits for a call that arrives within 15 s of it
// (contract.SpamLabelEarlyWindow), then is forgotten. A restart forgets
// both. Logs say only that a call got a label and what it did
// (spam_action), and whether a call's Call-ID has the one shape a label
// can name (spam_matchable).

// sipCallIDVar is the channel variable that holds a Pixel inbound call's
// SIP Call-ID: set in extensions.conf [from-link-gateway] before
// Stasis(link,pixel), and listed in ari.conf's channelvars. An Asterisk
// without that line sends none: no label can name the call, and nothing
// else changes.
const sipCallIDVar = "LINK_SIP_CALLID"

// spamPruneSlack is how long after its window ends a Call-ID or a
// waiting label is forgotten.
const spamPruneSlack = 100 * time.Millisecond

// spamWaitKept is how long a waiting label is kept: the early window, and
// a second more for a call that arrived at its end and waits for e.mu.
const spamWaitKept = contract.SpamLabelEarlyWindow + time.Second

// pixelCall is what the engine keeps in memory of a Pixel inbound call for
// its label, under e.mu. Only a call whose Call-ID a label can name has
// one.
type pixelCall struct {
	// sipCallID is the Call-ID of the INVITE the Gateway sent for the call.
	sipCallID string
	// toAssistant is the call's receptionist.spam_to_assistant, read with
	// the rest of the receptionist group when the call arrived, and false
	// for a call a label may only mark (spamProtected).
	toAssistant bool
	// seq orders the calls by arrival, for a Call-ID that names two.
	seq uint64
	// endedAt is when the call ended (Config.Now), zero while it is live.
	endedAt time.Time
	// settled is false until the call was rung or refused: a label that
	// comes before waits in labelled, so the call is created and rung as
	// always first (settlePixelCall).
	settled  bool
	labelled bool
}

// spamProtected reports whether a suspected spam label may only mark a
// call from remote, whose call rule (contract.AISettings.IncomingRule) is
// rule: a call from a Favourite (a presented number on the list, whatever
// its rule), or one whose rule is ring, also a Favourite ringing through
// quiet hours. Google Phone's label can be wrong, and it must not take an
// important caller away from the phones the owner chose to ring. The label
// still shows, and a phone can still send the call to the assistant. A
// withheld number never matches a Favourite.
func spamProtected(remote contract.RemoteParty, favourites []string, rule string) bool {
	if rule == contract.RuleRing {
		return true
	}
	return remote.Presentation == contract.PresentationAllowed && remote.Number != "" && slices.Contains(favourites, remote.Number)
}

// pixelSIPCallID is the SIP Call-ID that Pixel inbound call ch brought
// with its StasisStart, "" when it has none a label can name.
func (e *Engine) pixelSIPCallID(ch *ari.Channel) string {
	if e.cfg.Mobile == nil {
		return ""
	}
	if id := ch.ChannelVars[sipCallIDVar]; voice.SIPCallID(id) {
		return id
	}
	return ""
}

// trackPixelCallLocked starts to keep call id's label state as it
// arrives, for a Pixel call whose Call-ID sipCallID a label can name.
// arrived is when it entered Stasis: a label that waited for it at most
// contract.SpamLabelEarlyWindow before then is its own, and takes effect
// once the call was rung or refused (settlePixelCall).
func (e *Engine) trackPixelCallLocked(id contract.CallID, sipCallID string, toAssistant bool, arrived time.Time) {
	if sipCallID == "" {
		return
	}
	e.pixelSeq++
	pc := &pixelCall{sipCallID: sipCallID, toAssistant: toAssistant, seq: e.pixelSeq}
	e.pixelCalls[id] = pc
	if at, waiting := e.spamWaiting[sipCallID]; waiting && arrived.Sub(at) <= contract.SpamLabelEarlyWindow {
		delete(e.spamWaiting, sipCallID)
		pc.labelled = true
	}
}

// settlePixelCall follows the arrival of Pixel call callID once it was
// rung or refused, without e.mu: one log line says whether it brought a
// Call-ID a label can name (never the Call-ID), and a label that came
// before takes effect now, as if it had just arrived.
func (e *Engine) settlePixelCall(callID contract.CallID, sipCallID string) {
	if e.cfg.Mobile == nil {
		return
	}
	e.log.Info("pixel call's sip call-id", "call_id", callID, "spam_matchable", sipCallID != "")
	if sipCallID == "" {
		return // No label can name it.
	}

	var fx postEffects
	action := contract.SpamAction("")
	e.mu.Lock()
	now := e.now()
	if pc := e.pixelCalls[callID]; pc != nil && !pc.settled {
		pc.settled = true
		if pc.labelled {
			pc.labelled = false
			action = e.applySpamLabelLocked(callID, pc, now, &fx)
		}
	}
	e.scheduleSpamPruneLocked(now)
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)
	if action != "" {
		e.logSpamLabel(callID, action)
	}
}

// SuspectedSpam takes a suspected spam label from Link Gateway's report
// (gateway.Slot.OnSpam): sipCallID is the Call-ID of the INVITE the Gateway
// sent for the labelled call. The report was answered already; this never
// fails. A Call-ID that names no call yet waits for a call that arrives
// within contract.SpamLabelEarlyWindow.
func (e *Engine) SuspectedSpam(sipCallID string) {
	if !voice.SIPCallID(sipCallID) {
		return
	}
	var fx postEffects
	e.mu.Lock()
	now := e.now()
	e.pruneSpamLocked(now)
	callID, pc := e.pixelCallLocked(sipCallID)
	if pc == nil {
		if e.cfg.Mobile == nil {
			// No Pixel route: no call can match.
			e.mu.Unlock()
			e.logSpamLabel("", contract.SpamActionIgnore)
			return
		}
		// The report can beat the call's StasisStart. A second label for
		// the same Call-ID keeps the first one's time.
		if _, waiting := e.spamWaiting[sipCallID]; !waiting {
			e.spamWaiting[sipCallID] = now
		}
		e.scheduleSpamPruneLocked(now)
		e.mu.Unlock()
		return
	}
	if !pc.settled {
		// The call exists but isn't rung or refused yet: the label takes
		// effect right after (settlePixelCall).
		pc.labelled = true
		e.mu.Unlock()
		return
	}
	action := e.applySpamLabelLocked(callID, pc, now, &fx)
	e.scheduleSpamPruneLocked(now)
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)
	e.logSpamLabel(callID, action)
}

// pixelCallLocked finds the Pixel call whose Call-ID is sipCallID. A
// Call-ID names one call, but should the Gateway ever send one twice, the
// call that is still live wins, else the one that arrived last.
func (e *Engine) pixelCallLocked(sipCallID string) (contract.CallID, *pixelCall) {
	var bestID contract.CallID
	var best *pixelCall
	bestLive := false
	for id, pc := range e.pixelCalls {
		if pc.sipCallID != sipCallID {
			continue
		}
		c := e.state.Calls[id]
		live := c != nil && c.State != contract.StateEnded
		if best == nil || live && !bestLive || live == bestLive && pc.seq > best.seq {
			bestID, best, bestLive = id, pc, live
		}
	}
	return bestID, best
}

// applySpamLabelLocked applies a label to call callID, whose label state
// is pc, as contract.SpamLabelAction says, and returns what it did. A call
// that has the label already changes nothing (ignore).
func (e *Engine) applySpamLabelLocked(callID contract.CallID, pc *pixelCall, now time.Time, fx *postEffects) contract.SpamAction {
	c := e.state.Calls[callID]
	if c == nil || c.SuspectedSpam {
		return contract.SpamActionIgnore
	}
	var endedAgo time.Duration
	if c.State == contract.StateEnded {
		endedAt := pc.endedAt
		if endedAt.IsZero() && c.EndedAt != nil {
			endedAt = *c.EndedAt
		}
		endedAgo = max(now.Sub(endedAt), 0)
	}
	action := contract.SpamLabelAction(contract.SpamLabelCall{
		Direction:       c.Direction,
		State:           c.State,
		Sending:         e.goingToAssistantLocked(c),
		EndedAgo:        endedAgo,
		SpamToAssistant: pc.toAssistant,
		Available:       e.AssistantReady() && e.baseCtx.Err() == nil,
	})
	switch action {
	case contract.SpamActionAssistant:
		// The label and the send are one version: no phone sees the label
		// on a call that still rings for it.
		c.SuspectedSpam = true
		e.sendToAssistantLocked(c, now, false, "", fx)
	case contract.SpamActionLabel:
		c.SuspectedSpam = true
		c.Version++
		if c.State == contract.StateEnded {
			// The history entry and the ended view only: no event, no push.
			if h := e.state.HistoryRecordFor(c.ID); h != nil {
				h.SuspectedSpam = true
				e.markDirtyLocked(store.DomainHistory)
			}
		} else {
			// Nothing else changes: the phones keep ringing, and a call
			// the assistant has already gets no second assistant.answered.
			fx.sseCalls = append(fx.sseCalls, e.allViewsLocked(c)...)
		}
		e.saveAsyncLocked("suspectedSpam", store.DomainState)
	}
	return action
}

// goingToAssistantLocked reports whether ringing call c is on its way to
// the assistant already (contract.SpamLabelCall.Sending): a phone sent it
// (device assistant), the assistant takes it at once because it arrived
// during quiet hours or with no phone to ring, or the receptionist's own
// run is answering it now (its answer time came).
func (e *Engine) goingToAssistantLocked(c *store.Call) bool {
	if c.State != contract.StateRinging {
		return false
	}
	if r := e.assistants[c.ID]; r != nil && r.ctx.Err() == nil && (r.sent || r.atOnce || r.answering) {
		return true
	}
	for _, st := range c.Devices {
		if st == contract.DeviceAssistant {
			return true
		}
	}
	return false
}

// pixelCallEndedLocked notes when a Pixel call ended: its Call-ID is
// forgotten contract.SpamLabelLateWindow later.
func (e *Engine) pixelCallEndedLocked(id contract.CallID, now time.Time) {
	if pc := e.pixelCalls[id]; pc != nil && pc.endedAt.IsZero() {
		pc.endedAt = now
		e.scheduleSpamPruneLocked(now)
	}
}

// pruneSpamLocked forgets the Call-IDs of calls that ended more than
// contract.SpamLabelLateWindow ago (or whose record is gone), and the
// labels that waited longer than spamWaitKept for their call: a call that
// arrived later than contract.SpamLabelEarlyWindow after its label never
// takes it (trackPixelCallLocked). A label forgotten so is logged as
// ignored.
func (e *Engine) pruneSpamLocked(now time.Time) {
	for id, at := range e.spamWaiting {
		if now.Sub(at) > spamWaitKept {
			delete(e.spamWaiting, id)
			e.logSpamLabel("", contract.SpamActionIgnore)
		}
	}
	for id, pc := range e.pixelCalls {
		c := e.state.Calls[id]
		if c != nil && c.State == contract.StateEnded && pc.endedAt.IsZero() && c.EndedAt != nil {
			pc.endedAt = *c.EndedAt
		}
		if c == nil || !pc.endedAt.IsZero() && now.Sub(pc.endedAt) > contract.SpamLabelLateWindow {
			delete(e.pixelCalls, id)
		}
	}
}

// scheduleSpamPruneLocked sets the prune timer for the next Call-ID or
// waiting label to forget, or stops it when there is none.
func (e *Engine) scheduleSpamPruneLocked(now time.Time) {
	var next time.Time
	earliest := func(t time.Time) {
		if next.IsZero() || t.Before(next) {
			next = t
		}
	}
	for _, at := range e.spamWaiting {
		earliest(at.Add(spamWaitKept))
	}
	for _, pc := range e.pixelCalls {
		if !pc.endedAt.IsZero() {
			earliest(pc.endedAt.Add(contract.SpamLabelLateWindow))
		}
	}
	if e.spamPrune != nil {
		e.spamPrune.Stop()
		e.spamPrune = nil
	}
	if next.IsZero() || e.baseCtx.Err() != nil {
		return
	}
	e.spamPrune = time.AfterFunc(max(next.Sub(now), 0)+spamPruneSlack, func() {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.baseCtx.Err() != nil {
			return
		}
		now := e.now()
		e.pruneSpamLocked(now)
		e.scheduleSpamPruneLocked(now)
	})
}

// stopSpamLocked stops the prune timer when the engine closes.
func (e *Engine) stopSpamLocked() {
	if e.spamPrune != nil {
		e.spamPrune.Stop()
		e.spamPrune = nil
	}
}

// logSpamLabel is the one line a label gives: the call it named ("" for
// none) and what it did. Never the Call-ID or anything about the caller.
func (e *Engine) logSpamLabel(callID contract.CallID, action contract.SpamAction) {
	if callID == "" {
		e.log.Info("suspected spam", "spam_action", string(action))
		return
	}
	e.log.Info("suspected spam", "call_id", callID, "spam_action", string(action))
}
