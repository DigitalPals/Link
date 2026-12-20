package engine

import (
	"context"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Sending a ringing call to the assistant (call-service-api.md 4.16
// "Sending a call to the assistant", docs/receptionist.md "A call a phone
// sends to the assistant").
//
// A phone the call rings for sends it to the assistant instead of
// answering or declining, whatever receptionist.enabled says. Every phone
// stops ringing at once (Device assistant; the state stays ringing while
// the assistant connects), then the run (assistant.go) prepares, makes the
// media channel and claims the call as when the assistant answers on its
// own. When the receptionist's own run is waiting for its answer time, the
// send cuts its waits short and reuses a session it prepared, unless the
// phone gave a first name: then that session is closed and prepared again
// with the name. When the assistant can't start, the call ends
// assistant_failed: busy (cause 17, contract.InboundTrunkHangupCause), so
// Odido's voicemail, missed in the history with no assistant part, its
// phones cleared. No phone declined it, so it is never a decline; a
// phone that declined before the send keeps declined. Link sends a
// ringing call the Pixel labels as suspected spam the same way, on its
// own behalf: no sending phone and no first name (spam.go).
//
// The first name goes only into the prompt (receptionist.CallContext): never
// into a log, a push, a call view, the history or the state file.

// assistantUnavailableMessage is the message of the 503
// assistant_unavailable answer (fixture error_assistant_unavailable.json).
const assistantUnavailableMessage = "the assistant can't answer calls now: decline the call instead"

// AssistantReady reports whether the service can run the assistant: it has
// an OpenAI key loaded and can make media channels. It is
// receptionist.available in GET /v1/settings, and it can change only when
// the service restarts.
func (e *Engine) AssistantReady() bool {
	return e.cfg.Assistant != nil && e.cfg.Media != nil
}

// SendToAssistant sends call callID, ringing for deviceID, to the
// assistant: SendRingToAssistant for a request that names no ring.
func (e *Engine) SendToAssistant(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID, firstName string) (contract.AssistantResponse, *APIError) {
	return e.SendRingToAssistant(ctx, deviceID, callID, firstName, 0)
}

// SendRingToAssistant sends call callID, ringing for deviceID, to the
// assistant. firstName is the caller's given name from the phone's address
// book, already checked (contract.AssistantRequest.Validate), "" for none.
// ring is the ring the phone sends (contract/ring.go), 0 for none.
//
//   - 404 not_found: no such call, or deviceID can't see it.
//   - 409 invalid_call_state, changing nothing: ring isn't the call's ring
//     now (contract.RingStale), also for a call with the assistant.
//   - 200 with the current view, changing nothing: the call is with the
//     assistant already (contract.WithAssistant), a repeat included.
//   - 409 call_ended, call_declined (deviceID declined it),
//     call_answered_elsewhere, and invalid_call_state for any other state
//     or relation (contract.AssistantSendable: the first ring only).
//   - 503 assistant_unavailable: no OpenAI key; nothing changes.
func (e *Engine) SendRingToAssistant(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID, firstName string,
	ring int) (contract.AssistantResponse, *APIError) {
	if !callID.Valid() {
		return contract.AssistantResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.AssistantResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	devState, visible := c.Devices[deviceID]
	if !visible {
		e.mu.Unlock()
		return contract.AssistantResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if current := c.Ring(); contract.RingStale(current, ring) {
		e.mu.Unlock()
		return contract.AssistantResponse{}, e.staleRing(callID, deviceID, "assistant", ring, current)
	}
	var refusal *APIError
	switch {
	case c.Direction != contract.DirectionInbound:
		refusal = apiErr(contract.ErrInvalidCallState, "only a ringing inbound call can go to the assistant")
	case c.State == contract.StateEnded:
		refusal = apiErr(contract.ErrCallEnded, "call has already ended")
	case contract.WithAssistant(c.State, devState):
		view, _ := c.ViewFor(deviceID)
		e.mu.Unlock()
		return contract.AssistantResponse{Call: view}, nil
	case devState == contract.DeviceDeclined:
		refusal = apiErr(contract.ErrCallDeclined, "this device already declined the call")
	case devState == contract.DeviceAnsweredElsewhere:
		refusal = apiErr(contract.ErrAnsweredElsewhere, "another device answered this call")
	case !contract.AssistantSendable(c.State, devState):
		refusal = apiErr(contract.ErrInvalidCallState, "only a ringing call can go to the assistant")
	case !e.AssistantReady() || e.baseCtx.Err() != nil:
		refusal = apiErr(contract.ErrAssistantUnavailable, assistantUnavailableMessage)
	}
	if refusal != nil {
		e.mu.Unlock()
		e.log.Info("call not sent to the assistant", "call_id", callID, "device_id", deviceID, "code", refusal.Code)
		return contract.AssistantResponse{}, refusal
	}

	var fx postEffects
	reused := e.sendToAssistantLocked(c, e.now(), true, firstName, &fx)
	view, _ := c.ViewFor(deviceID)
	e.mu.Unlock()

	e.runEffects(ctx, fx)
	e.log.Info("call sent to the assistant", "call_id", callID, "device_id", deviceID, "assistant_step", "sent",
		"receptionist_run", reused, "first_name_given", firstName != "")
	return contract.AssistantResponse{Call: view}, nil
}

// sendToAssistantLocked sends ringing call c to the assistant: every
// phone that rings stops at once (device assistant; Android a call.ended
// with reason assistant), in one new version, and the receptionist's own
// run answers at once, or a run starts now. Either way the run ends the
// call assistant_failed when the assistant can't start. byOwner: a phone
// sent it, with firstName ("" for none) for the prompt only. Link's own
// send for a suspected spam label (spam.go) has neither, and its session
// gets no contact name either (callContext). It reports whether the
// receptionist's own run took the call.
func (e *Engine) sendToAssistantLocked(c *store.Call, now time.Time, byOwner bool, firstName string, fx *postEffects) bool {
	// Every phone stops ringing at once, as when the assistant answers.
	for id, st := range c.Devices {
		if st == contract.DeviceRinging {
			c.Devices[id] = contract.DeviceAssistant
			e.queueEndedPushLocked(id, c, contract.PushAssistantAnswered, now, fx)
		}
	}
	c.Version++
	fx.sseCalls = append(fx.sseCalls, e.allViewsLocked(c)...)

	r := e.assistants[c.ID]
	reused := r != nil && r.ctx.Err() == nil
	if !reused {
		r = e.startAssistantLocked(c, assistantPlan{
			trunkID:  c.TrunkChannelID,
			arrived:  e.wallArrivalLocked(c),
			fallback: contract.EndAssistantFailed,
			call:     e.assistantCallContext(now, c.Remote, false, false),
		})
	}
	if r != nil && !r.sent {
		r.sent, r.byOwner = true, byOwner
		if byOwner {
			r.firstName = firstName
		}
		close(r.sendNow)
	}
	e.saveAsyncLocked("SendToAssistant", store.DomainState)
	return reused
}

// wallArrivalLocked is when call c arrived on the wall clock, for the
// assistant's latest answer: CreatedAt (whole seconds, so up to a second
// early) counted back from now.
func (e *Engine) wallArrivalLocked(c *store.Call) time.Time {
	return time.Now().Add(-max(e.now().Sub(c.CreatedAt), 0))
}

// waitUntil sleeps until at (wall clock), until a phone sends the call to
// the assistant (true), or until the run ends (false).
func (r *assistantRun) waitUntil(at time.Time) bool {
	d := time.Until(at)
	if d <= 0 {
		return r.ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-r.ctx.Done():
		return false
	case <-r.sendNow:
		return r.ctx.Err() == nil
	case <-t.C:
		return true
	}
}

// callContext is the prompt's context for the session to prepare now: the
// plan's, and for a call a phone sent, SentByOwner and the first name it
// gave (which replaces any other). A call Link sent for a suspected spam
// label has no name at all, not even the contacts' one: the assistant
// greets as for a call it answers on its own, and nothing about the label
// reaches the prompt. sent reports whether the call was sent (by a phone
// or by Link).
func (r *assistantRun) callContext(p assistantPlan) (cc receptionist.CallContext, sent bool) {
	r.e.mu.RLock()
	defer r.e.mu.RUnlock()
	cc = p.call
	switch {
	case r.byOwner:
		cc.SentByOwner = true
		if r.firstName != "" {
			cc.ContactName = r.firstName
		}
	case r.sent:
		cc.ContactName = ""
	}
	return cc, r.sent
}

// answerWith reports whether the run may answer with the session
// prepared with prepared, and if so commits it to answering under e.mu
// (answering). It may not when the session is stale: a phone sent the call
// with a first name the session lacks, or Link sent it while the session
// has a name (the receptionist's own run prepared it with the contacts'
// name). Then the session is prepared again; a phone's send without a name
// reuses it. Once prepared again as it must be it is no longer stale, so a
// run prepares at most twice. From the commit on Link sends the call no
// more (goingToAssistantLocked): a session with a name never answers for
// Link's own send.
func (r *assistantRun) answerWith(prepared receptionist.CallContext) bool {
	r.e.mu.Lock()
	defer r.e.mu.Unlock()
	var stale bool
	if r.sent && !r.byOwner {
		stale = prepared.ContactName != ""
	} else {
		stale = r.byOwner && r.firstName != "" && (prepared.ContactName != r.firstName || !prepared.SentByOwner)
	}
	if !stale {
		r.answering = true
	}
	return !stale
}

// queueAssistantAnsweredLocked queues the assistant.answered push to every
// enabled phone with a push token (an iPhone's alert token) when the
// assistant answered call c: never for a call that arrived during quiet
// hours. A call with the suspected spam label gets the push that says so,
// whoever sent it to the assistant. The dispatcher sends it once per call
// and phone, so a call that comes back to the assistant sends no second
// one.
func (e *Engine) queueAssistantAnsweredLocked(r *assistantRun, c *store.Call, now time.Time, fx *postEffects) {
	if r.quiet {
		return
	}
	msg := contract.NewAssistantAnsweringPush(r.callID, now)
	if c.SuspectedSpam {
		msg = contract.NewSuspectedSpamAnsweringPush(r.callID, now)
	}
	for _, t := range notifyTargets(e.enabledDevicesLocked(), contract.PushAssistantAnswering) {
		fx.pushes = append(fx.pushes, pushJob{target: t, msg: msg})
	}
}

// settleSentDevicesLocked: a call sent to the assistant that ends before
// the assistant answered it (the assistant couldn't start, the caller
// hung up, a timeout or a restart) leaves the phones it was sent from
// cleared, whatever the end: never assistant, which only a call the
// assistant answered shows, and never declined, as none of them declined
// it. A phone that declined before the send keeps declined. They stopped
// ringing when it was sent, so no call.ended follows.
func settleSentDevicesLocked(c *store.Call) {
	if c.Assistant != nil {
		return
	}
	for id, st := range c.Devices {
		if st == contract.DeviceAssistant {
			c.Devices[id] = contract.DeviceCleared
		}
	}
}
