package engine

import (
	"context"
	"errors"
	"fmt"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

// The AI receptionist (docs/receptionist.md "How calls flow through the
// engine", call-service-api.md 4.16).
//
// With the receptionist group on and an Assistant configured (an OpenAI
// key), an inbound call that no phone answered within answer_after_s goes
// to the assistant: an OpenAI Realtime session is prepared a few seconds
// earlier, then the engine creates a WebSocket media channel, connects the
// session to it, reserves the call (no phone can win it now), answers the
// trunk leg, and once ARI confirms that answer claims the call (ringing ->
// assistant, the phones stop) and bridges it with the media channel. During
// quiet hours (with during_quiet_hours) and when no phone can ring, it
// does that at once. When the assistant can't start, the call goes on as
// with the receptionist off.
//
// Logs carry call ids, steps, results, end reasons, the model and timings:
// never a name, a reason, a number, transcript text or the key.

// Assistant prepares receptionist sessions (the bridge in
// internal/receptionist, or a fake in tests).
type Assistant interface {
	// Prepare connects to OpenAI and completes the setup for one call.
	Prepare(ctx context.Context, call receptionist.CallContext, h receptionist.Handler) (AssistantSession, error)
}

// AssistantSession is one prepared session.
type AssistantSession interface {
	// Connect opens the media channel's socket (receptionist.DialMedia).
	Connect(ctx context.Context, connectionID string) error
	// Run bridges the answered call until it ends (receptionist.Session.Run).
	Run(ctx context.Context) receptionist.Outcome
	// Close abandons the session; safe more than once and after Run.
	Close()
}

// Receptionist timing defaults.
const (
	// defaultAssistantPrepareAhead: the session is prepared this long
	// before the answer time (the setup takes 0.2-0.5 s).
	defaultAssistantPrepareAhead = 3 * time.Second
	// assistantMediaTimeout bounds creating the media channel and its socket.
	assistantMediaTimeout = 3 * time.Second
	// defaultAssistantLatestAnswer is the one budget, counted from the
	// call's arrival at Link, for everything before the assistant answers:
	// preparing the session (also a slow one, and one for a late send) and
	// making the media channel. Past it the assistant doesn't answer. It is
	// the longest ring delay (answer_after_s 20 s) and the media timeout,
	// so every configured delay still works, and leaves about 7 s before
	// Odido's voicemail takes an unanswered call (30 s on the network,
	// which counts from before the call reached Link; the Gateway then
	// still has to answer the cellular call).
	defaultAssistantLatestAnswer = time.Duration(contract.ReceptionistMaxAnswerAfterS)*time.Second + assistantMediaTimeout
	// defaultAssistantFailTone: how long the congestion tone plays before
	// a call whose assistant stopped working is hung up.
	defaultAssistantFailTone = 2 * time.Second
	// assistantPrepareTimeout bounds the connect and setup (0.2-0.5 s):
	// a call's by default, and always the self-test's.
	assistantPrepareTimeout        = 5 * time.Second
	defaultAssistantPrepareTimeout = assistantPrepareTimeout
	// defaultAssistantOutagePrepareTimeout bounds them instead while an
	// outage window is open (assistantPrepareTimeoutLocked): long enough
	// for a healthy setup, short enough that callers don't each wait out a
	// slow failure while OpenAI is down.
	defaultAssistantOutagePrepareTimeout = 2 * time.Second
	// defaultAssistantOutageWindow is how long that window stays open after
	// the failed prepare that opened it.
	defaultAssistantOutageWindow = 2 * time.Minute
	// assistantMediaFormat is the media channel's audio: 16 kHz slin.
	assistantMediaFormat = "slin16"
	// assistantFailMedia is played to the caller when the assistant stops
	// working after it answered: the Dutch congestion tone (the Link guest has no
	// Dutch prompts; indications.conf has the nl tones).
	assistantFailMedia = "tone:congestion;tonezone=nl"
)

// assistantRun is one call's receptionist work, from the plan to the end
// of Run. The fields marked e.mu are only touched under it.
type assistantRun struct {
	e      *Engine
	callID contract.CallID
	ctx    context.Context
	cancel context.CancelFunc

	claimed   bool        // e.mu: ARI answered the trunk; the call moved to the assistant
	reserved  bool        // e.mu: ARI answers the trunk; no phone can answer (reserveForAssistantLocked)
	finishing bool        // e.mu: Run returned; no phone may pick the call up
	pt        chan bool   // e.mu: the pending put-through's answer
	ptTimer   *time.Timer // e.mu: the screening ring timer
	pickup    *pickupRun  // e.mu: a phone picking the call up (pickup.go)

	handOvers chan receptionist.HandOver // mu: to the bridge (pickup.go)

	// quiet: the call arrived during quiet hours, so no assistant.answered
	// push. atOnce: the run answers as soon as it can (quiet hours, no
	// phone to ring, or a send). sendNow is closed when a phone, or Link
	// for a suspected spam label (spam.go), sends the call to the assistant
	// (assistant_send.go): the run stops waiting and answers at once.
	quiet     bool
	atOnce    bool
	sendNow   chan struct{}
	sent      bool   // e.mu: a phone or Link sent the call here
	byOwner   bool   // e.mu: a phone sent it (SentByOwner)
	firstName string // e.mu: the first name it sent, only for the prompt
	// answering (e.mu) is set once the run passed its last check of the
	// session (answerWith) and makes the media channel to answer: the
	// call is on its way to the assistant, so a suspected spam label only
	// labels it (goingToAssistantLocked), and Link's own send never meets
	// a session prepared with a name.
	answering bool
	// vm (e.mu) is the voicemail waiting for its recording to start
	// (voicemail.go): the tone plays only once both tracks record.
	vm *voicemailStart

	mu       sync.Mutex
	segments []receptionist.Segment
}

// assistantPlan says when and how the assistant takes a call.
type assistantPlan struct {
	trunkID string
	arrived time.Time // when the call arrived (wall clock, not Config.Now)
	// prepareIn and answerIn count from arrived.
	prepareIn, answerIn time.Duration
	// fallback is how the call ends when the assistant can't start: ""
	// keeps the phones ringing; quiet_hours or no_devices end it, and so
	// does assistant_failed (busy) for a call whose rule is assistant or
	// that was sent here (assistant_send.go).
	fallback contract.EndReason
	call     receptionist.CallContext
}

func (c *Config) applyAssistantDefaults() {
	if c.AssistantPrepareAhead <= 0 {
		c.AssistantPrepareAhead = defaultAssistantPrepareAhead
	}
	if c.AssistantMaxDuration <= 0 {
		c.AssistantMaxDuration = contract.AssistantMaxCallDuration
	}
	if c.PutThroughRingTimeout <= 0 {
		c.PutThroughRingTimeout = contract.PutThroughRingTimeout
	}
	if c.AssistantFailTone <= 0 {
		c.AssistantFailTone = defaultAssistantFailTone
	}
	if c.AssistantLatestAnswer <= 0 {
		c.AssistantLatestAnswer = defaultAssistantLatestAnswer
	}
	if c.AssistantPrepareTimeout <= 0 {
		c.AssistantPrepareTimeout = defaultAssistantPrepareTimeout
	}
	if c.AssistantOutagePrepareTimeout <= 0 {
		c.AssistantOutagePrepareTimeout = defaultAssistantOutagePrepareTimeout
	}
	if c.AssistantOutageWindow <= 0 {
		c.AssistantOutageWindow = defaultAssistantOutageWindow
	}
}

// assistantPrepareTimeoutLocked is how long a prepare starting at now
// (wall clock) may take: AssistantOutagePrepareTimeout while an outage
// window is open, else AssistantPrepareTimeout. The call's own budget
// (runAssistant) can cut it shorter. The stored openai_unavailable flag
// does not set this deadline. A successful prepare, setup probe or
// completed self-test closes the window early.
func (e *Engine) assistantPrepareTimeoutLocked(now time.Time) time.Duration {
	if now.Before(e.assistantOutageUntil) {
		return e.cfg.AssistantOutagePrepareTimeout
	}
	return e.cfg.AssistantPrepareTimeout
}

// assistantPrepared notes how a prepare ended for the outage window: a
// success closes it; a failure (its own timeout, or OpenAI refused) opens
// it for AssistantOutageWindow when none is open. A failure while one is
// open doesn't make it longer, so once it closes the next call gets the
// whole timeout again: at most one slow failure per window, and the
// assistant is never skipped.
func (e *Engine) assistantPrepared(ok bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	now := time.Now()
	switch {
	case ok:
		e.assistantOutageUntil = time.Time{}
	case !now.Before(e.assistantOutageUntil):
		e.assistantOutageUntil = now.Add(e.cfg.AssistantOutageWindow)
	}
}

// assistantAvailableLocked reports whether the receptionist takes the call
// arriving now: the group is on and Link has an assistant and media
// channels.
func (e *Engine) assistantAvailableLocked() bool {
	return e.state.Settings.Receptionist.Enabled && e.cfg.Assistant != nil && e.cfg.Media != nil
}

// assistantCallContext is what the prompt learns about the call, with the
// voice from the settings. The caller holds e.mu (read or write).
func (e *Engine) assistantCallContext(now time.Time, remote contract.RemoteParty, quiet, unreachable bool) receptionist.CallContext {
	cc := receptionist.CallContext{Time: now.In(contract.SettingsLocation()), QuietHours: quiet, OwnerUnreachable: unreachable,
		Voice: e.state.Settings.Receptionist.Voice}
	if e.cfg.ContactName != nil && remote.Presentation == contract.PresentationAllowed && remote.Number != "" {
		cc.ContactName = strings.TrimSpace(e.cfg.ContactName(remote.Number))
	}
	return cc
}

// startAssistantLocked starts the receptionist's work for a ringing call.
// It returns the run, nil while the engine stops.
func (e *Engine) startAssistantLocked(c *store.Call, p assistantPlan) *assistantRun {
	if e.baseCtx.Err() != nil {
		return nil
	}
	ctx, cancel := context.WithCancel(e.baseCtx)
	r := &assistantRun{e: e, callID: c.ID, ctx: ctx, cancel: cancel, quiet: p.call.QuietHours, atOnce: p.fallback != "",
		sendNow: make(chan struct{})}
	e.assistants[c.ID] = r
	e.wg.Add(1)
	go e.runAssistant(r, p)
	return r
}

// startAssistantAtOnceLocked takes an arriving call straight to the
// assistant (quiet hours, no phone to ring, or an assistant call rule): a
// ringing call that no phone sees, rung (180) while the session is
// prepared. fallback is how it ends when the assistant can't start
// (quiet_hours, no_devices, assistant_failed). It releases e.mu.
func (e *Engine) startAssistantAtOnceLocked(ctx context.Context, ch *ari.Channel, callID contract.CallID, remote contract.RemoteParty,
	fallback contract.EndReason, createdAt, now time.Time, startElapsed time.Duration, quiet bool) {
	ringExpires := ceilSec(now.Add(e.cfg.RingTimeout))
	c := &store.Call{
		ID:             callID,
		Version:        1,
		Direction:      contract.DirectionInbound,
		State:          contract.StateRinging,
		Remote:         remote,
		Devices:        map[contract.DeviceID]contract.DeviceCallState{},
		PushedDevices:  []contract.DeviceID{},
		TrunkChannelID: ch.ID,
		CreatedAt:      createdAt,
		RingExpiresAt:  &ringExpires,
		Transcribe:     e.state.Settings.Transcripts.Enabled,
	}
	e.state.Calls[callID] = c
	e.startTimerLocked(callID, e.cfg.RingTimeout, func() { e.onRingTimeout(callID) })
	e.saveAsyncLocked("handleInboundStart", store.DomainState)
	e.startCallTraceLocked(callID, voice.CallDirIn, startElapsed)
	e.markCallStateLocked(callID, e.elapsed())
	e.startAssistantLocked(c, assistantPlan{
		trunkID:  ch.ID,
		arrived:  time.Now(),
		fallback: fallback,
		call:     e.assistantCallContext(now, remote, quiet, fallback == contract.EndNoDevices),
	})
	e.mu.Unlock()

	if err := e.ari.RingChannel(ctx, ch.ID); err != nil {
		e.log.Warn("failed to send 180 ring on trunk channel", "call_id", callID, "channel_id", ch.ID, "error", err)
	}
	why := string(fallback)
	if fallback == contract.EndAssistantFailed {
		why = "rule" // an assistant call rule, not a failure
	}
	e.log.Info("inbound call to the assistant at once", "call_id", callID, "assistant_step", why)
}

// forgetAssistant drops a finished run.
func (e *Engine) forgetAssistant(r *assistantRun) {
	e.mu.Lock()
	if e.assistants[r.callID] == r {
		delete(e.assistants, r.callID)
	}
	if r.ptTimer != nil {
		r.ptTimer.Stop()
	}
	e.mu.Unlock()
	r.cancel()
}

// abandonAssistantLocked stops a run that hasn't reserved its call yet (a
// phone answered first): its prepared session is closed.
func (e *Engine) abandonAssistantLocked(id contract.CallID) {
	if r := e.assistants[id]; r != nil && !r.claimed && !r.reserved {
		r.cancel()
	}
}

// sleepUntil sleeps until at (wall clock), or ctx ends (false).
func sleepUntil(ctx context.Context, at time.Time) bool {
	d := time.Until(at)
	if d <= 0 {
		return ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

// runAssistant is one call's receptionist work: prepare, answer, Run,
// finish. A phone that sends the call here (assistant_send.go) cuts the
// waits short; a session prepared before it sent a first name is closed
// and prepared again with the name, at most once.
func (e *Engine) runAssistant(r *assistantRun, p assistantPlan) {
	defer e.wg.Done()
	defer e.forgetAssistant(r)
	ctx := r.ctx

	if !r.waitUntil(p.arrived.Add(p.prepareIn)) {
		return
	}
	// One budget from the call's arrival for every prepare and the media
	// channel, also for a session prepared again and for a call sent late:
	// neither step may run past it, and past it the assistant doesn't
	// answer (defaultAssistantLatestAnswer).
	deadline := p.arrived.Add(e.cfg.AssistantLatestAnswer)
	var sess AssistantSession
	defer func() {
		if sess != nil {
			sess.Close()
		}
	}()
	var prepareMS int64
	var mediaID string
	for {
		call, _ := r.callContext(p)
		if time.Now().After(deadline) {
			e.assistantFallback(r, p, "too_late", nil, "")
			return
		}
		prepStart := time.Now()
		e.mu.RLock()
		prepDeadline := prepStart.Add(e.assistantPrepareTimeoutLocked(prepStart))
		e.mu.RUnlock()
		budgetCut := deadline.Before(prepDeadline)
		if budgetCut {
			prepDeadline = deadline
		}
		pctx, pcancel := context.WithDeadline(ctx, prepDeadline)
		s, err := e.cfg.Assistant.Prepare(pctx, call, r)
		pcancel()
		if err != nil {
			step := "prepare"
			switch {
			case ctx.Err() != nil:
				// A phone answered or the call ended meanwhile.
			case budgetCut && !time.Now().Before(deadline):
				// The call's budget ran out, not OpenAI's time: no outage.
				step = "too_late"
			default:
				e.recordOpenAI(0, true)
				e.assistantPrepared(false)
			}
			e.assistantFallback(r, p, step, err, "")
			return
		}
		e.assistantPrepared(true)
		sess = s
		prepareMS = time.Since(prepStart).Milliseconds()

		if !r.waitUntil(p.arrived.Add(p.answerIn)) {
			return
		}
		if !r.answerWith(call) {
			sess.Close()
			sess = nil
			continue
		}
		mediaDeadline := time.Now().Add(assistantMediaTimeout)
		if deadline.Before(mediaDeadline) {
			mediaDeadline = deadline
		}
		mctx, mcancel := context.WithDeadline(ctx, mediaDeadline)
		mediaID, err = e.createAssistantMedia(mctx, r.callID, sess)
		mcancel()
		if err != nil {
			step := "media"
			if !time.Now().Before(deadline) {
				step = "too_late"
			}
			e.assistantFallback(r, p, step, err, mediaID)
			return
		}
		break
	}

	// Reserve the call before answering, as a phone's answer claims it:
	// from here no phone can win it. A phone that sends the call while the
	// media channel is made or the trunk answered rides along with this
	// session. Nothing shows the assistant yet: the call is claimed only
	// once ARI confirms the answer.
	live, _ := sess.(interface{ WaitForAudio(<-chan struct{}) })
	var ready <-chan struct{}
	e.mu.Lock()
	// Waiting for the engine lock also consumes the carrier margin.
	if !time.Now().Before(deadline) {
		e.mu.Unlock()
		e.assistantFallback(r, p, "too_late", nil, mediaID)
		return
	}
	c := e.reserveForAssistantLocked(r)
	if c != nil && live != nil {
		// Arm before answering so verification during the answer and the
		// bridge setup isn't lost. Run still primes the return path with
		// quiet frames while speech waits.
		ready = e.armMediaLocked(c, e.inboundDialogLocked(r.callID))
	}
	e.mu.Unlock()
	if c == nil {
		// A phone answered, or the call ended, while the channel was
		// made (the fallback then only hangs it up).
		e.assistantFallback(r, p, "claim", nil, mediaID)
		return
	}
	if ready != nil {
		live.WaitForAudio(ready)
	}
	ariStart := time.Now()
	if err := e.answerAssistantTrunk(ctx, p, ariStart); err != nil {
		e.assistantAnswerFailed(r, deadline, err, mediaID)
		return
	}
	var fx postEffects
	e.mu.Lock()
	claimed := e.claimForAssistantLocked(r, mediaID, &fx)
	e.mu.Unlock()
	if !claimed {
		// The caller hung up, every phone declined or a timer ended the
		// call while ARI answered: that end stands (the fallback only
		// hangs up the media channel).
		e.assistantFallback(r, p, "claim", nil, mediaID)
		return
	}
	e.runEffects(ctx, fx)
	e.log.Info("assistant answered the call", "call_id", r.callID, "ring_to_answer_ms", time.Since(p.arrived).Milliseconds(),
		"prepare_ms", prepareMS)
	if err := e.bridgeAssistant(ctx, r.callID, p.trunkID, mediaID, ariStart); err != nil {
		// The trunk leg was answered: a failure after the answer (cause 16).
		e.log.Warn("assistant: bridging the answered line failed", "call_id", r.callID, "assistant_step", "bridge", "assistant_error_category", receptionist.ClassifyError(err))
		e.finishAssistant(r, receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, FirstAudioMS: -1})
		return
	}
	// The bridge stops at its own limit; this is the backstop, with time
	// for a voicemail after a late failure (voicemail.go).
	rctx, rcancel := context.WithTimeout(ctx, e.cfg.AssistantMaxDuration+e.cfg.AssistantMaxDuration/20+
		min(assistantVoicemailBudget, e.cfg.AssistantMaxDuration))
	out := sess.Run(rctx)
	e.recordOpenAI(out.LiveDuration, out.EndReason == receptionist.EndAIFailed)
	if rctx.Err() == context.DeadlineExceeded && ctx.Err() == nil {
		out.EndReason = receptionist.EndTimeLimit
	}
	rcancel()
	e.finishAssistant(r, out)
}

// assistantFallback ends a run that couldn't answer: the call goes on as
// with the receptionist off (keeps ringing), or ends with the plan's
// fallback (quiet_hours, no_devices, or assistant_failed for an assistant
// rule). A call a phone or Link sent here ends assistant_failed whatever
// the plan: nothing rings for it any more. One log line, never the key.
func (e *Engine) assistantFallback(r *assistantRun, p assistantPlan, step string, err error, mediaID string) {
	var keptRinging bool
	if mediaID != "" {
		// If the call ends, give the trunk back to the carrier first.
		// When phones keep ringing, finish cleanup before a later send
		// can reuse this call's media channel ID.
		e.mu.RLock()
		keptRinging = !r.sent && p.fallback == ""
		e.mu.RUnlock()
		if !keptRinging {
			defer e.hangupQuietly(mediaID)
		} else {
			e.hangupQuietly(mediaID)
		}
	}
	if r.ctx.Err() != nil {
		return // a phone answered or the call ended meanwhile
	}
	log := e.log.With("call_id", r.callID, "assistant_step", step,
		"assistant_error_category", receptionist.ClassifyError(err))
	// The protocol code identifies a rejected setup. Its reason may echo
	// the prompt, so never format the error itself.
	var closeErr *wsock.CloseError
	if errors.As(err, &closeErr) {
		log = log.With("assistant_socket", fmt.Sprintf("close %d", closeErr.Code))
	}
	var fx postEffects
	e.mu.Lock()
	// A send during cleanup already silenced the phones. Give that send
	// its own session after the old media ID is free. Keep the original
	// deadline and don't repeat the device changes or notifications.
	if keptRinging && r.sent && e.assistants[r.callID] == r && r.ctx.Err() == nil {
		if c := e.state.Calls[r.callID]; c != nil && c.State == contract.StateRinging {
			p.prepareIn, p.answerIn, p.fallback = 0, 0, contract.EndAssistantFailed
			if next := e.startAssistantLocked(c, p); next != nil {
				next.sent, next.byOwner, next.firstName = true, r.byOwner, r.firstName
				close(next.sendNow)
				e.mu.Unlock()
				log.Warn("automatic session failed; starting a fresh session for the send during cleanup")
				return
			}
		}
	}
	sent := r.sent
	switch {
	case sent && r.byOwner:
		log.Warn("assistant can't take the call a phone sent it; it ends assistant_failed")
	case sent:
		log.Warn("assistant can't take the suspected spam call Link sent it; it ends assistant_failed")
	case p.fallback == contract.EndAssistantFailed:
		log.Warn("assistant can't take the call its rule gives it; it ends assistant_failed")
	default:
		log.Warn("assistant can't take the call; it goes on as without the receptionist")
	}
	// Forget the run now, under the same lock: a phone removed before
	// forgetAssistant runs would otherwise leave the call ringing nothing.
	if e.assistants[r.callID] == r {
		delete(e.assistants, r.callID)
	}
	if c := e.state.Calls[r.callID]; c != nil && c.State == contract.StateRinging {
		reason := p.fallback
		if sent {
			// Every phone stopped ringing when it was sent: busy (cause
			// 17), so Odido's voicemail, and missed, not declined.
			reason = contract.EndAssistantFailed
		}
		if reason == "" && !e.hasRingingDeviceLocked(c) {
			// The phones that rang were removed while the assistant was
			// to answer: nothing rings any more.
			reason = noRingingDeviceReason(c)
		}
		if reason != "" {
			e.endCallLocked(c, reason, e.now(), &fx)
			e.saveAsyncLocked("assistantFallback", store.DomainState)
		}
	}
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)
}

// assistantAnswerFailed ends a call whose trunk leg ARI didn't answer
// after the run reserved it: an error, or the call's budget ran out
// (step too_late). Nothing showed the assistant and the carrier margin is
// spent, so whatever the plan the call ends assistant_failed from
// ringing: busy (cause 17), so Odido's voicemail, missed, with no
// assistant part, the phones that rang or sent it cleared and a real
// decline kept (endCallLocked). A call that ended meanwhile (the caller,
// a decline by every phone, a timer) keeps its end. One log line, never
// the error text.
func (e *Engine) assistantAnswerFailed(r *assistantRun, deadline time.Time, err error, mediaID string) {
	defer e.hangupQuietly(mediaID) // send busy before cleaning up the media channel
	step := "answer"
	if !time.Now().Before(deadline) {
		step = "too_late"
	}
	var fx postEffects
	e.mu.Lock()
	c := e.state.Calls[r.callID]
	end := e.assistants[r.callID] == r && r.ctx.Err() == nil && c != nil && c.State == contract.StateRinging && c.Assistant == nil
	if end {
		e.endCallLocked(c, contract.EndAssistantFailed, e.now(), &fx)
		e.saveAsyncLocked("assistantAnswerFailed", store.DomainState)
	}
	e.mu.Unlock()
	if end {
		e.log.Warn("assistant couldn't answer the line; the call ends assistant_failed", "call_id", r.callID,
			"assistant_step", step, "assistant_error_category", receptionist.ClassifyError(err))
	}
	e.runEffects(e.baseCtx, fx)
}

// assistantErrorText is for the local admin self-test report: short, never the key and
// never a WebSocket close reason (OpenAI's can echo the setup, prompt and
// first name included: call-service-api.md 8). The bridge's errors carry
// neither, only fixed words and the close code; this is a second guard.
func assistantErrorText(err error) string {
	s := err.Error()
	if ce := (*wsock.CloseError)(nil); errors.As(err, &ce) && ce.Reason != "" {
		s = strings.ReplaceAll(s, ce.Reason, "…")
	}
	if k := strings.Index(strings.ToLower(s), "key="); k >= 0 {
		s = s[:k] + "key=…"
	}
	if len(s) > 200 {
		s = s[:200]
	}
	return s
}

// createAssistantMedia creates the call's media channel and connects the
// session to it. It returns the channel id once the channel exists, also
// with an error, so the caller hangs it up.
func (e *Engine) createAssistantMedia(ctx context.Context, callID contract.CallID, sess AssistantSession) (string, error) {
	id := store.AssistantChannelID(callID)
	ch, err := e.cfg.Media.CreateExternalMedia(ctx, ari.ExternalMediaParams{App: contract.StasisApp, ChannelID: id, Format: assistantMediaFormat})
	if err != nil {
		return "", err
	}
	if ch != nil && ch.ID != "" {
		id = ch.ID
	}
	conn := ""
	if ch != nil {
		conn = ch.ChannelVars[ari.MediaConnectionVar]
	}
	if conn == "" {
		vars, err := e.ari.GetChannelVariables(ctx, id, ari.MediaConnectionVar)
		if err != nil {
			return id, err
		}
		conn = vars[ari.MediaConnectionVar]
	}
	if conn == "" {
		return id, errors.New("no media connection id")
	}
	if err := sess.Connect(ctx, conn); err != nil {
		return id, err
	}
	return id, nil
}

// reserveForAssistantLocked reserves a call that still rings for the run
// just before ARI answers its trunk leg, as a phone's answer claims a
// call: from here no phone can answer it (AnswerRing). Nothing shows it:
// the phones ring on, the call has no assistant part and no push goes out
// until ARI confirms the answer (claimForAssistantLocked). Meanwhile the
// caller's hangup, a decline by every phone or a timer still ends the
// call, and a phone may still send it to the assistant. It returns the
// call, nil when it can't be reserved.
func (e *Engine) reserveForAssistantLocked(r *assistantRun) *store.Call {
	c := e.state.Calls[r.callID]
	if c == nil || c.State != contract.StateRinging || r.ctx.Err() != nil || !e.sameLineLocked() {
		return nil
	}
	r.reserved = true
	return c
}

// claimForAssistantLocked moves a call the run reserved, whose trunk leg
// ARI answered, to the assistant: the phones that ring stop (device
// assistant, call.ended with reason assistant to Android), and every
// enabled phone may see the call. It reports false for a call that ended
// while ARI answered.
func (e *Engine) claimForAssistantLocked(r *assistantRun, mediaID string, fx *postEffects) bool {
	c := e.state.Calls[r.callID]
	if c == nil || c.State != contract.StateRinging || r.ctx.Err() != nil || !r.reserved {
		return false
	}
	now := e.now()
	e.stopTimerLocked(c.ID)
	c.State = contract.StateAssistant
	c.RingExpiresAt = nil
	c.Assistant = &store.CallAssistant{AnsweredAt: now.Truncate(time.Second), ChannelID: mediaID}
	for id, st := range c.Devices {
		if st == contract.DeviceRinging {
			c.Devices[id] = contract.DeviceAssistant
			e.queueEndedPushLocked(id, c, contract.PushAssistantAnswered, now, fx)
		}
	}
	// Every enabled phone sees it now: also one that never rang, declined
	// the first ring or was cleared from it.
	e.settleAssistantRelationsLocked(c)
	c.Version++
	r.claimed = true
	fx.sseCalls = append(fx.sseCalls, e.allViewsLocked(c)...)
	e.queueAssistantAnsweredLocked(r, c, now, fx)
	e.saveAsyncLocked("assistantAnswered", store.DomainState)
	return true
}

// deviceActiveLocked reports whether device id is enrolled, enabled and
// not revoked: only such a phone gets call events (call-service-api.md 6,
// 8), so a disabled phone's open stream learns nothing more of a call.
func (e *Engine) deviceActiveLocked(id contract.DeviceID) bool {
	d := e.state.Devices[id]
	return d != nil && !d.Revoked && d.Enabled
}

// settleAssistantRelationsLocked gives every enabled phone its relation to
// call c, which the assistant answered, for c's state now (4.1's device
// table, 4.16): see assistantRelation. Phones enrolled meanwhile are added.
// Each transition calls it after it queued the call.ended pushes of the
// phones that stop ringing. Disabled and revoked phones keep theirs: they
// see nothing of the call, and get theirs again when enabled
// (joinAssistantCallsLocked).
func (e *Engine) settleAssistantRelationsLocked(c *store.Call) {
	if c.Assistant == nil || !c.State.Active() {
		return
	}
	for _, d := range e.state.Devices {
		if !d.Revoked && d.Enabled {
			c.Devices[d.ID] = assistantRelation(c, d.ID, c.Devices[d.ID])
		}
	}
}

// assistantRelation is the relation an enabled phone whose relation is cur
// has to call c, which the assistant answered: assistant while the assistant
// has it; during the screened ring the phones it reaches keep ringing or
// declined; once a phone took it, answered for that phone and
// answered_elsewhere for every other (one that declined the screened ring
// stays declined).
func assistantRelation(c *store.Call, id contract.DeviceID, cur contract.DeviceCallState) contract.DeviceCallState {
	switch c.State {
	case contract.StateScreening:
		if cur == contract.DeviceRinging || cur == contract.DeviceDeclined {
			return cur
		}
	case contract.StateAnswering, contract.StateConnected:
		switch {
		case id == c.OwnerDeviceID:
			return contract.DeviceAnswered
		case cur == contract.DeviceDeclined:
			return cur
		}
		return contract.DeviceAnsweredElsewhere
	}
	return contract.DeviceAssistant
}

// joinAssistantCallsLocked lets a phone that was just enrolled or enabled
// follow the calls the assistant answered, as every enabled phone does
// (4.16): each such call gets its relation, a higher version and a call
// event to it. It reports whether a call changed (the caller saves).
func (e *Engine) joinAssistantCallsLocked(id contract.DeviceID, fx *postEffects) bool {
	changed := false
	for _, c := range e.state.Calls {
		if c.Assistant == nil || !c.State.Active() {
			continue
		}
		cur, seen := c.Devices[id]
		want := assistantRelation(c, id, cur)
		if seen && cur == want {
			continue
		}
		c.Devices[id] = want
		c.Version++
		if v, ok := c.ViewFor(id); ok {
			fx.sseCalls = append(fx.sseCalls, sseCallMsg{deviceID: id, view: v})
		}
		changed = true
	}
	return changed
}

// assistantARITimeout bounds the trunk answer and the bridge setup
// together.
const assistantARITimeout = 8 * time.Second

// answerAssistantTrunk answers the call's trunk leg for the assistant.
// Only this answer races carrier voicemail: it gets the time left of the
// call's budget (AssistantLatestAnswer), within the ARI timeout from
// start.
func (e *Engine) answerAssistantTrunk(ctx context.Context, p assistantPlan, start time.Time) error {
	deadline := start.Add(assistantARITimeout)
	if budget := p.arrived.Add(e.cfg.AssistantLatestAnswer); budget.Before(deadline) {
		deadline = budget
	}
	actx, cancel := context.WithDeadline(ctx, deadline)
	defer cancel()
	return e.ari.AnswerChannel(actx, p.trunkID)
}

// bridgeAssistant bridges the answered trunk leg with the media channel.
// Once the answer succeeded the bridge can use the rest of the ARI
// timeout counted from start, even after a late answer.
func (e *Engine) bridgeAssistant(ctx context.Context, callID contract.CallID, trunkID, mediaID string, start time.Time) error {
	actx, cancel := context.WithDeadline(ctx, start.Add(assistantARITimeout))
	defer cancel()
	bridge, err := e.ari.CreateBridge(actx, e.bridgeType())
	if err != nil {
		return err
	}
	if bridge == nil {
		return errors.New("no bridge returned")
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || !c.State.Active() {
		e.mu.Unlock()
		_ = e.ari.DestroyBridge(e.baseCtx, bridge.ID)
		return errors.New("the call ended")
	}
	c.BridgeID = bridge.ID
	e.saveAsyncLocked("assistantBridge", store.DomainState)
	e.mu.Unlock()
	return e.addMediaToBridge(actx, bridge.ID, trunkID, mediaID)
}

// mediaStasisWait bounds how long a bridge add waits for a media channel
// to enter Stasis; it takes about a millisecond on the Link guest.
const (
	mediaStasisWait = 2 * time.Second
	mediaStasisPoll = 10 * time.Millisecond
)

// addMediaToBridge adds channels, among them a media channel whose socket
// just connected, to a bridge. With connection_type=server Asterisk
// answers a media channel when its socket connects and starts it in
// Stasis only after that, so an add sent right after the connect can get
// 422 (channel not in Stasis application). Asterisk checks every channel
// before it adds any, so it tries again until the channel is in Stasis.
func (e *Engine) addMediaToBridge(ctx context.Context, bridgeID string, channelIDs ...string) error {
	deadline := time.Now().Add(mediaStasisWait)
	for tries := 1; ; tries++ {
		err := e.ari.AddChannelsToBridge(ctx, bridgeID, channelIDs...)
		if err == nil && tries > 1 {
			e.log.Debug("media channel bridged once in stasis", "bridge_id", bridgeID, "tries", tries)
		}
		if err == nil || !ari.IsNotInStasis(err) || !time.Now().Before(deadline) {
			return err
		}
		t := time.NewTimer(mediaStasisPoll)
		select {
		case <-ctx.Done():
			t.Stop()
			return err
		case <-t.C:
		}
	}
}

// hangupQuietly hangs up a channel Link made, ignoring errors.
func (e *Engine) hangupQuietly(id string) {
	if id == "" || e.ari == nil {
		return
	}
	ctx, cancel := context.WithTimeout(e.baseCtx, 3*time.Second)
	defer cancel()
	_ = e.ari.HangupChannel(ctx, id, contract.CauseNormalClearing)
}

// ---------------------------------------------------------------------------
// The handler (receptionist.Handler)

// OnMessage stores the latest message on the call at once, so it survives
// an OpenAI drop and a restart.
func (r *assistantRun) OnMessage(m receptionist.Message) {
	msg := assistantMessage(m)
	if msg == nil {
		return
	}
	e := r.e
	e.mu.Lock()
	defer e.mu.Unlock()
	c := e.state.Calls[r.callID]
	if c == nil || c.Assistant == nil {
		return
	}
	c.Assistant.Message = msg
	if c.State == contract.StateEnded {
		// The caller hung up while the message was being recorded: the
		// history entry gets it too, in the same save.
		if h := e.state.HistoryRecordFor(c.ID); h != nil && h.Assistant != nil && h.Assistant.Outcome != contract.AssistantPutThrough {
			h.Assistant = c.HistoryAssistant()
			e.markDirtyLocked(store.DomainHistory)
		}
	}
	e.saveAsyncLocked("assistantMessage", store.DomainState)
	e.log.Info("assistant took a message", "call_id", r.callID)
}

// OnTranscript keeps the finished segments; Run's outcome has them too.
func (r *assistantRun) OnTranscript(s receptionist.Segment) {
	r.mu.Lock()
	r.segments = append(r.segments, s)
	r.mu.Unlock()
}

// PutThrough rings every enabled phone with the screened call until one
// takes it (true) or none does (false). When ctx ends (the bridge gives
// up) after a phone answered, that answer wins: PutThrough waits until
// the phone's leg is connected (true) or fails, or the call ends (false),
// so the assistant never resumes while the owner's leg connects.
func (r *assistantRun) PutThrough(ctx context.Context, s receptionist.Screening) bool {
	ch := r.e.startScreening(r, s)
	if ch == nil {
		return false
	}
	select {
	case ok := <-ch:
		return ok
	case <-ctx.Done():
	}
	if r.e.abandonScreening(r) {
		// Every way out of answering hands over the answer (connected,
		// back to the assistant, or the call's end); r.ctx ends with the
		// call and at shutdown.
		select {
		case ok := <-ch:
			return ok
		case <-r.ctx.Done():
			return false
		}
	}
	select {
	case ok := <-ch:
		return ok
	default:
		return false
	}
}

// assistantMessage turns the bridge's message into the contract's: fields
// that don't fit are left out, and a message without any is none.
func assistantMessage(m receptionist.Message) *contract.AssistantMessage {
	out := contract.AssistantMessage{Urgent: m.Urgent}
	sc := assistantScreening(receptionist.Screening{CallerName: m.CallerName, Reason: m.Reason})
	out.CallerName, out.Reason = sc.CallerName, sc.Reason
	if contract.ValidCallbackNumber(m.CallbackNumber) {
		out.CallbackNumber = m.CallbackNumber
	}
	if out.Validate() != nil {
		return nil
	}
	return &out
}

// assistantScreening keeps the fields of a screening that are valid.
func assistantScreening(s receptionist.Screening) contract.AssistantScreening {
	out := contract.AssistantScreening{}
	if v := oneLine(s.CallerName, contract.MaxAssistantCallerNameRunes); (contract.AssistantScreening{CallerName: v}).Validate() == nil {
		out.CallerName = v
	}
	if v := oneLine(s.Reason, contract.MaxAssistantReasonRunes); (contract.AssistantScreening{Reason: v}).Validate() == nil {
		out.Reason = v
	}
	return out
}

// oneLine folds white space and drops control characters, then caps the
// runes.
func oneLine(s string, max int) string {
	s = strings.Join(strings.FieldsFunc(s, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) }), " ")
	if !utf8.ValidString(s) {
		s = strings.ToValidUTF8(s, "")
	}
	if r := []rune(s); len(r) > max {
		s = strings.TrimSpace(string(r[:max]))
	}
	return s
}

// ---------------------------------------------------------------------------
// Put through (state screening)

// startScreening moves the call to screening and rings every enabled phone
// with a push token for PutThroughRingTimeout. It returns the channel that
// gets the answer, nil when the call can't be put through.
func (e *Engine) startScreening(r *assistantRun, s receptionist.Screening) chan bool {
	e.mu.Lock()
	c := e.state.Calls[r.callID]
	if c == nil || c.State != contract.StateAssistant || c.Assistant == nil || c.Assistant.Screened || !e.sameLineLocked() {
		e.mu.Unlock()
		return nil
	}
	now := e.now()
	var targets []contract.PushTarget
	var keys []string
	for _, d := range e.state.Devices {
		if d.Revoked || !d.Enabled || !d.Push.Registered {
			continue
		}
		targets = append(targets, contract.PushTarget{DeviceID: d.ID, Provider: d.Push.Provider, Token: d.Push.Token,
			Environment: d.Push.Environment})
		keys = append(keys, d.PushKey)
	}
	if len(targets) == 0 {
		e.mu.Unlock()
		return nil
	}
	sc := assistantScreening(s)
	exp := ceilSec(now.Add(e.cfg.PutThroughRingTimeout))
	c.State = contract.StateScreening
	c.Assistant.Screened = true
	c.OfferRing(targets, now)
	c.Assistant.Screening = &sc
	c.RingExpiresAt = &exp
	for _, t := range targets {
		c.Devices[t.DeviceID] = contract.DeviceRinging
		if !containsDevice(c.PushedDevices, t.DeviceID) {
			c.PushedDevices = append(c.PushedDevices, t.DeviceID)
		}
	}
	e.settleAssistantRelationsLocked(c) // the phones it doesn't reach: assistant
	c.Version++
	r.pt = make(chan bool, 1)
	ch := r.pt
	r.ptTimer = time.AfterFunc(e.cfg.PutThroughRingTimeout, func() {
		if e.baseCtx.Err() == nil {
			e.onScreeningTimeout(r.callID)
		}
	})
	views := e.allViewsLocked(c)
	remote := c.Remote
	ring := c.Ring() // a later ring now: Screened is set
	e.saveAsyncLocked("assistantPutThrough", store.DomainState)
	e.mu.Unlock()

	for _, m := range views {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	msg := contract.NewScreenedPush(r.callID, ring, exp, now)
	queued := 0
	for i, t := range targets {
		t := t
		if e.push.Enqueue(e.baseCtx, t, e.withCaller(msg, keys[i], remote, t.DeviceID), func() bool {
			return e.isDeviceStillRinging(r.callID, t.DeviceID, ring)
		}) {
			queued++
		}
	}
	e.log.Info("assistant puts the call through", "call_id", r.callID, "pushed_devices", queued)
	return ch
}

func containsDevice(ids []contract.DeviceID, id contract.DeviceID) bool {
	for _, v := range ids {
		if v == id {
			return true
		}
	}
	return false
}

// onScreeningTimeout: no phone took the screened call in time.
func (e *Engine) onScreeningTimeout(id contract.CallID) {
	var fx postEffects
	e.mu.Lock()
	if c := e.state.Calls[id]; c != nil && c.State == contract.StateScreening {
		e.screeningBackLocked(c, &fx)
		e.saveAsyncLocked("onScreeningTimeout", store.DomainState)
	}
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)
	e.log.Info("nobody took the screened call; back to the assistant", "call_id", id)
}

// abandonScreening ends a put-through that Run gave up on while the phones
// ring. It returns true, changing nothing, when a phone has answered
// already: that answer wins and will be handed to PutThrough.
func (e *Engine) abandonScreening(r *assistantRun) (answering bool) {
	var fx postEffects
	e.mu.Lock()
	c := e.state.Calls[r.callID]
	if c != nil && c.State == contract.StateAnswering && r.pt != nil {
		e.mu.Unlock()
		return true
	}
	if c != nil && c.State == contract.StateScreening {
		e.screeningBackLocked(c, &fx)
		e.saveAsyncLocked("abandonScreening", store.DomainState)
	}
	r.pt = nil
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)
	return false
}

// screeningBackLocked takes a screened call that no phone took (in
// screening, or in answering when the winner's join leg failed) back to
// the assistant: the phones stop ringing, and PutThrough returns false.
func (e *Engine) screeningBackLocked(c *store.Call, fx *postEffects) {
	now := e.now()
	e.stopTimerLocked(c.ID)
	c.State = contract.StateAssistant
	c.RingExpiresAt = nil
	c.OwnerDeviceID = ""
	c.JoinToken = ""
	c.JoinExpiresAt = nil
	c.JoinUsed = false
	for id, st := range c.Devices {
		switch st {
		case contract.DeviceRinging:
			c.Devices[id] = contract.DeviceAssistant
			e.queueEndedPushLocked(id, c, contract.PushAssistantAnswered, now, fx)
		case contract.DeviceAnswered, contract.DeviceAnsweredElsewhere:
			c.Devices[id] = contract.DeviceAssistant
		}
	}
	// Every enabled phone, also one that declined the screened ring.
	e.settleAssistantRelationsLocked(c)
	if c.DeviceChannelID != "" {
		fx.hangups = append(fx.hangups, hangupJob{channelID: c.DeviceChannelID, cause: contract.CauseNormalClearing})
		c.DeviceChannelID = ""
	}
	c.Version++
	fx.sseCalls = append(fx.sseCalls, e.allViewsLocked(c)...)
	if r := e.assistants[c.ID]; r != nil {
		e.putThroughAnswerLocked(r, false)
	}
}

// putThroughAnswerLocked hands PutThrough its answer, once.
func (e *Engine) putThroughAnswerLocked(r *assistantRun, answered bool) {
	if r.ptTimer != nil {
		r.ptTimer.Stop()
	}
	if r.pt != nil {
		r.pt <- answered
		r.pt = nil
	}
	e.handOverAnswerLocked(r, answered)
}

// completeScreenedBridge connects the phone that took a screened call: its
// leg joins the assistant's bridge, then the media channel is hung up.
// Every step checks that devChanID is still the call's leg: while ARI
// answers it, the leg may go, the call go back to the assistant and
// another phone pick it up, and nothing that happens to the old leg may
// touch the new one.
func (e *Engine) completeScreenedBridge(ctx context.Context, callID contract.CallID, devChanID string) {
	phaseStart := time.Now()
	if err := e.ari.AnswerChannel(ctx, devChanID); err != nil {
		e.screenedAnswerFailed(ctx, callID, devChanID, "answer device leg", err)
		return
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StateAnswering || c.DeviceChannelID != devChanID || c.BridgeID == "" || !e.sameLineLocked() {
		e.mu.Unlock()
		e.screenedAnswerFailed(ctx, callID, devChanID, "bridge gone", nil)
		return
	}
	bridgeID := c.BridgeID
	e.mu.Unlock()
	if err := e.ari.AddChannelsToBridge(ctx, bridgeID, devChanID); err != nil {
		e.screenedAnswerFailed(ctx, callID, devChanID, "add channel to bridge", err)
		return
	}

	now := e.nowSec()
	e.mu.Lock()
	c = e.state.Calls[callID]
	if c == nil || c.State != contract.StateAnswering || c.DeviceChannelID != devChanID {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, devChanID, contract.CauseNormalClearing)
		return
	}
	mediaID := ""
	if c.Assistant != nil {
		mediaID, c.Assistant.ChannelID = c.Assistant.ChannelID, ""
	}
	trunkChanID := c.TrunkChannelID
	c.State = contract.StateConnected
	c.AnsweredAt = &now
	c.Version++
	e.markBridgedLocked(callID, e.elapsed())
	record := e.beginRecordingLocked(c)
	views := e.allViewsLocked(c)
	if r := e.assistants[callID]; r != nil {
		e.putThroughAnswerLocked(r, true)
	}
	e.saveAsyncLocked("completeScreenedBridge", store.DomainState)
	e.mu.Unlock()

	// The assistant leaves: its media channel goes.
	e.hangupQuietly(mediaID)
	if record {
		e.spawnSnoops(callID, trunkChanID)
	}
	for _, m := range views {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	e.log.Info("screened call bridged", "call_id", callID, "phase", "bridge", "dur_us", time.Since(phaseStart).Microseconds())
	e.spawnLogConnectedCodecs(callID, contract.DirectionInbound, bridgeID, trunkChanID, devChanID)
}

// screenedAnswerFailed takes a screened call whose winner couldn't be
// connected back to the assistant, when devChanID is still its leg. A leg
// that is no longer the call's (it went meanwhile, and maybe another phone
// picked the call up since) changes nothing but its own hangup.
func (e *Engine) screenedAnswerFailed(ctx context.Context, callID contract.CallID, devChanID, step string, err error) {
	var fx postEffects
	e.mu.Lock()
	c := e.state.Calls[callID]
	back := c != nil && c.State == contract.StateAnswering && c.DeviceChannelID == devChanID
	if back {
		e.screeningBackLocked(c, &fx)
		e.saveAsyncLocked("screenedAnswerFailed", store.DomainState)
	} else if devChanID != "" {
		fx.hangups = append(fx.hangups, hangupJob{channelID: devChanID, cause: contract.CauseNoAnswer})
	}
	e.mu.Unlock()
	e.log.Warn("screened call: connecting the phone failed", "call_id", callID, "assistant_step", step,
		"assistant_error_category", receptionist.ClassifyError(err),
		"back_to_assistant", back)
	e.runEffects(ctx, fx)
}

// ---------------------------------------------------------------------------
// The end

// finishAssistant ends the call when it is still with the assistant, then
// stores the transcript and tells the phones about a message.
func (e *Engine) finishAssistant(r *assistantRun, out receptionist.Outcome) {
	e.log.Info("assistant call ended", "call_id", r.callID, "assistant_result", string(out.Result),
		"assistant_end", string(out.EndReason), "assistant_model", out.Model, "first_audio_ms", out.FirstAudioMS,
		"duration_ms", out.DurationMS, "segments", len(out.Transcript), "assistant_fallback", string(out.Fallback),
		"voicemail_ms", out.VoicemailMS)
	if out.Error != "" {
		e.log.Warn("assistant stopped working", "call_id", r.callID, "assistant_error_category", classifyOutcomeError(out.Error))
	}
	stopping := e.baseCtx.Err() != nil
	failed := out.EndReason == receptionist.EndAIFailed

	// From here no phone can pick the call up: the assistant is gone, and a
	// pickup now would win a call that ends.
	e.mu.Lock()
	r.finishing = true
	trunkID := ""
	if c := e.state.Calls[r.callID]; failed && !stopping && c != nil && c.State == contract.StateAssistant && c.Assistant != nil {
		c.Assistant.Failed = true
		trunkID = c.TrunkChannelID
	}
	e.mu.Unlock()

	// A caller cut off by a failure hears a short congestion tone first,
	// unless the bridge played its apology (and maybe took a voicemail).
	if failed && !stopping && out.Fallback == "" {
		if trunkID != "" {
			ctx, cancel := context.WithTimeout(e.baseCtx, 3*time.Second)
			err := e.cfg.Media.PlayMedia(ctx, trunkID, assistantFailMedia)
			cancel()
			if err == nil {
				sleepUntil(r.ctx, time.Now().Add(e.cfg.AssistantFailTone))
			}
		}
	}

	var fx postEffects
	e.mu.Lock()
	if c := e.state.Calls[r.callID]; c != nil && c.State.Active() && c.State != contract.StateConnected && c.Assistant != nil {
		if c.State == contract.StateScreening || c.State == contract.StateAnswering {
			e.screeningBackLocked(c, &fx)
		}
		reason := contract.EndAssistant
		switch {
		case stopping:
			reason = contract.EndServiceRestart
		case failed || c.Assistant.Failed:
			reason = contract.EndAssistantFailed
		}
		e.endCallLocked(c, reason, e.now(), &fx)
		e.saveAsyncLocked("finishAssistant", store.DomainState)
	}
	e.mu.Unlock()
	e.runEffects(e.baseCtx, fx)

	segs := out.Transcript
	if len(segs) == 0 {
		r.mu.Lock()
		segs = append(segs, r.segments...)
		r.mu.Unlock()
	}
	e.storeAssistantTranscript(r.callID, segs, out.Model)

	if stopping {
		return
	}
	e.mu.RLock()
	h := e.state.HistoryRecordFor(r.callID)
	message := h != nil && h.Assistant != nil && h.Assistant.Outcome == contract.AssistantMessageTaken
	// A recorded voicemail is a message too: its words come with the
	// transcript once the worker is done.
	voicemail := out.Fallback == receptionist.FallbackVoicemail && out.VoicemailSpoke && h != nil && e.state.TranscriptJobFor(r.callID) != nil
	// Quiet hours when the message is ready: no push, so nobody is woken.
	// The message stays in Recents, and the push isn't sent later either.
	quiet := (message || voicemail) && contract.QuietHoursActive(e.state.Settings.QuietHours, e.now())
	var targets []contract.PushTarget
	if (message || voicemail) && !quiet {
		targets = notifyTargets(e.enabledDevicesLocked(), contract.PushAssistantMessage)
	}
	e.mu.RUnlock()
	if voicemail {
		e.log.Info("assistant failed; the caller left a voicemail", "call_id", r.callID, "voicemail_ms", out.VoicemailMS)
	}
	if quiet {
		e.log.Info("assistant message kept in recents without a push: quiet hours", "call_id", r.callID)
		return
	}
	if !message && !voicemail {
		return
	}
	msg := contract.NewAssistantMessagePush(r.callID, e.now())
	for _, t := range targets {
		e.push.Enqueue(e.baseCtx, t, msg, nil)
	}
	e.log.Info("assistant message sent to the phones", "call_id", r.callID, "push_targets", len(targets))
}

// storeAssistantTranscript writes the assistant's transcript (ready, the
// bridge's segments) and settles the history entry's transcript state. It
// is kept whatever the transcripts setting. The file is written under
// e.mu, so a worker's result for a put-through call can't race it.
func (e *Engine) storeAssistantTranscript(id contract.CallID, segs []receptionist.Segment, model string) {
	tsegs := assistantSegments(segs)
	rec := &store.TranscriptRecord{
		TranscriptResponse: contract.TranscriptResponse{CallID: id, State: contract.TranscriptReady,
			Language: guessLanguage(tsegs), Segments: tsegs},
		Models:        contract.WorkerModels{STT: model},
		AssistantPart: tsegs,
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.transcripts == nil {
		e.log.Warn("assistant transcript not stored: the transcripts directory can't be used", "call_id", id)
		return
	}
	c := e.state.Calls[id]
	h := e.state.HistoryRecordFor(id)
	if h == nil && (c == nil || !c.State.Active()) {
		return // the entry was deleted meanwhile
	}
	if h != nil && h.Transcript == contract.TranscriptReady {
		return
	}
	if err := e.transcripts.Write(rec); err != nil {
		e.log.Warn("assistant transcript not stored", "call_id", id, "error", err)
		return
	}
	e.transcriptIDs[id] = true
	if ev := e.settleAssistantTranscriptLocked(id); ev != nil {
		e.saveAsyncLocked("assistantTranscript", store.DomainHistory)
		e.publishTranscriptLocked(*ev)
	}
}

// settleAssistantTranscriptLocked makes the transcript of an ended call
// the assistant answered ready once its file is there, unless a worker
// job will add the owner's part (the entry stays pending until then).
func (e *Engine) settleAssistantTranscriptLocked(id contract.CallID) *contract.TranscriptEvent {
	if !e.transcriptIDs[id] {
		return nil
	}
	h := e.state.HistoryRecordFor(id)
	if h == nil || h.Assistant == nil || h.Transcript == contract.TranscriptReady || e.state.TranscriptJobFor(id) != nil {
		return nil
	}
	h.Transcript = contract.TranscriptReady
	e.markDirtyLocked(store.DomainHistory)
	return &contract.TranscriptEvent{CallID: id, State: contract.TranscriptReady}
}

// bridgeSegmentText applies the same limit to live and stored text.
// When a final assistant turn reaches the limit, keep the interruption
// marker in the last position. Partial turns and caller text are unchanged.
func bridgeSegmentText(speaker, raw string, final bool) string {
	const limit = contract.MaxTranscriptSegmentTextRunes
	text := oneLine(raw, limit)
	if final && speaker == receptionist.SpeakerAssistant && strings.HasSuffix(raw, "…") && !strings.HasSuffix(text, "…") {
		return oneLine(text, limit-1) + "…"
	}
	return text
}

// assistantSegments turns the bridge's segments into valid transcript
// segments in time order, within the transcript's limits.
func assistantSegments(in []receptionist.Segment) []contract.TranscriptSegment {
	out := make([]contract.TranscriptSegment, 0, len(in))
	total := 0
	for _, s := range in {
		seg := contract.TranscriptSegment{Speaker: contract.TranscriptSpeaker(s.Speaker), StartMS: s.StartMS, EndMS: s.EndMS,
			Text: bridgeSegmentText(s.Speaker, s.Text, true)}
		if seg.StartMS > contract.MaxTranscriptOffsetMS {
			continue
		}
		if seg.EndMS > contract.MaxTranscriptOffsetMS {
			seg.EndMS = contract.MaxTranscriptOffsetMS
		}
		if seg.EndMS < seg.StartMS {
			seg.EndMS = seg.StartMS
		}
		if seg.Validate() != nil || (seg.Speaker != contract.SpeakerRemote && seg.Speaker != contract.SpeakerAssistant) {
			continue
		}
		if len(out) == contract.MaxTranscriptSegments || total+len(seg.Text) > contract.MaxTranscriptTextBytes {
			break
		}
		total += len(seg.Text)
		out = append(out, seg)
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].StartMS < out[j].StartMS })
	return out
}

// guessLanguage is the transcript's language: nl, or en when the caller
// clearly spoke English (the assistant follows the caller's language).
func guessLanguage(segs []contract.TranscriptSegment) string {
	en, nl := 0, 0
	for _, s := range segs {
		if s.Speaker != contract.SpeakerRemote {
			continue
		}
		for _, w := range strings.FieldsFunc(strings.ToLower(s.Text), func(r rune) bool { return !unicode.IsLetter(r) && r != '\'' }) {
			switch w {
			case "the", "and", "you", "i", "i'm", "my", "it's", "this", "please", "can", "would", "could", "call", "thanks", "thank", "hello", "bye", "yes", "about", "what":
				en++
			case "de", "het", "een", "en", "ik", "je", "u", "van", "met", "dat", "niet", "wil", "graag", "bedankt", "dank", "hallo", "doei", "ja", "over", "wat":
				nl++
			}
		}
	}
	if en > nl && en >= 3 {
		return "en"
	}
	return "nl"
}

// mergeAssistantTranscript puts the worker's transcript of a put-through
// call after the assistant's part: the worker's segments shifted by
// offsetMS, the worker's language and summary. Segments that don't fit
// the limits are left out.
func mergeAssistantTranscript(part []contract.TranscriptSegment, worker contract.TranscriptResponse, offsetMS int64) contract.TranscriptResponse {
	out := worker
	segs := make([]contract.TranscriptSegment, 0, len(part)+len(worker.Segments))
	segs = append(segs, part...)
	total := len(worker.Summary)
	for _, s := range part {
		total += len(s.Text)
	}
	for _, s := range worker.Segments {
		s.StartMS += offsetMS
		s.EndMS += offsetMS
		if s.StartMS > contract.MaxTranscriptOffsetMS {
			continue
		}
		if s.EndMS > contract.MaxTranscriptOffsetMS {
			s.EndMS = contract.MaxTranscriptOffsetMS
		}
		if len(segs) == contract.MaxTranscriptSegments || total+len(s.Text) > contract.MaxTranscriptTextBytes {
			break
		}
		total += len(s.Text)
		segs = append(segs, s)
	}
	sort.SliceStable(segs, func(i, j int) bool { return segs[i].StartMS < segs[j].StartMS })
	out.Segments = segs
	return out
}
