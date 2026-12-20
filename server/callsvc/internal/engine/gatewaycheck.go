package engine

import (
	"context"
	"errors"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Link's own test call through the Gateway (POST /v1/gateway/commands
// test_call): the engine dials the line's voicemail through the Pixel,
// waits for its answer and hangs up shortly after. It is no call: no
// record, no history, no push and no event. It holds the line like a call
// being set up, so an incoming call meanwhile meets a busy line.

// gatewayCheckPrefix starts the test call's channel ID.
const gatewayCheckPrefix = "link-gwcheck-"

// gatewayCheckTiming paces the test call; tests shorten it.
type gatewayCheckTiming struct {
	answer time.Duration // the longest wait for the answer
	hold   time.Duration // how long the call stays up after it
	grace  time.Duration // after answer: Asterisk's own timeout ends it first
}

var defaultGatewayCheckTiming = gatewayCheckTiming{answer: 30 * time.Second, hold: 2 * time.Second, grace: 5 * time.Second}

type gatewayCheck struct {
	id       string
	answered chan struct{} // closed at StasisStart: the voicemail answered
	answer   sync.Once
	gone     chan int // the cause at ChannelDestroyed (buffered 1)
}

// LineBusy is gateway.Tester's: a call, a call being set up, a self-test or
// a test call holds the line.
func (e *Engine) LineBusy() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.lineBusyLocked()
}

func (e *Engine) lineBusyLocked() bool {
	return e.mobileWork > 0 || e.activeCallLocked() != nil || e.selfTesting || e.gwCheck != nil
}

// TestCall is gateway.Tester's: it reserves the line for one test call
// through the Pixel and returns it to run, or false while the line is busy,
// a restart is under way, ARI is down or the Pixel can't take calls.
func (e *Engine) TestCall() (func(context.Context) gateway.TestCallResult, bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !contract.ActiveDialingProfile().HasVoicemailShortcut() || e.cfg.Mobile == nil || !e.ariConnected || e.lineBusyLocked() || e.restarting != "" {
		return nil, false
	}
	line, ready := e.cfg.Mobile.Admit()
	if !ready {
		return nil, false
	}
	chk := &gatewayCheck{id: gatewayCheckPrefix + string(contract.NewCallID()), answered: make(chan struct{}), gone: make(chan int, 1)}
	e.gwCheck = chk
	e.mobileWork++
	tm := e.gwCheckT
	if tm.answer == 0 {
		tm = defaultGatewayCheckTiming
	}
	return func(ctx context.Context) gateway.TestCallResult { return e.runGatewayCheck(ctx, chk, line, tm) }, true
}

// TestText is gateway.Tester's: it takes the one-text-at-a-time slot
// (smsSendSem) for Link's test text through the Pixel, or false while a
// text is being sent or a restart is under way. A text from a phone meanwhile waits for release, as
// for another phone's text, so the two never share the Gateway's journal.
func (e *Engine) TestText() (release func(), ok bool) {
	select {
	case e.smsSendSem <- struct{}{}:
	default:
		return nil, false
	}
	e.mu.Lock()
	sending := e.state.Sending != nil || e.restarting != ""
	e.mu.Unlock()
	if sending {
		releaseSem(e.smsSendSem)
		return nil, false
	}
	var once sync.Once
	return func() { once.Do(func() { releaseSem(e.smsSendSem) }) }, true
}

func (e *Engine) runGatewayCheck(ctx context.Context, chk *gatewayCheck, line gateway.Line, tm gatewayCheckTiming) (res gateway.TestCallResult) {
	res.Outcome = contract.GatewayOutcomeFailed
	originated := false
	defer func() {
		if originated {
			// Asterisk treats a channel that is already gone as success.
			cctx, cancel := context.WithTimeout(e.baseCtx, 5*time.Second)
			err := e.ari.HangupChannel(cctx, chk.id, contract.CauseNormalClearing)
			cancel()
			if err != nil && !errors.Is(err, ari.ErrNotFound) {
				e.retryMobileHangup(hangupJob{chk.id, contract.CauseNormalClearing}) // Keeps the line until it's gone.
			}
		}
		e.mu.Lock()
		e.gwCheck = nil
		e.mobileWork--
		e.mu.Unlock()
		e.log.Info("gateway test call done", "outcome", string(res.Outcome), "answer_ms", res.AnswerMs)
	}()
	if ctx.Err() != nil {
		return res
	}
	params := ari.OriginateParams{ChannelID: chk.id, App: contract.StasisApp, AppArgs: "gwcheck", Timeout: int(tm.answer / time.Second)}
	if params.Timeout < 1 {
		params.Timeout = 1
	}
	mobileDial(line, contract.OdidoVoicemail, &params)
	start := time.Now()
	originated = true
	if _, err := e.ari.OriginateChannel(ctx, params); err != nil {
		e.log.Warn("gateway test call: originate failed", "error", err)
		return res
	}
	wait := time.NewTimer(tm.answer + tm.grace)
	defer wait.Stop()
	select {
	case <-chk.answered:
		res.Outcome, res.AnswerMs = contract.GatewayOutcomeAnswered, time.Since(start).Milliseconds()
	case cause := <-chk.gone:
		if cause == contract.CauseNoAnswer || cause == 18 || cause == contract.CauseUserBusy {
			res.Outcome = contract.GatewayOutcomeNoAnswer // 18: no user responding
		}
		return res
	case <-wait.C:
		res.Outcome = contract.GatewayOutcomeNoAnswer
		return res
	case <-ctx.Done():
		return res
	}
	hold := time.NewTimer(tm.hold)
	defer hold.Stop()
	select {
	case <-hold.C:
	case <-chk.gone:
	case <-ctx.Done():
	}
	return res
}

// gatewayCheckEvent takes the ARI events of the test call's channel. It
// reports whether ev was one.
func (e *Engine) gatewayCheckEvent(ctx context.Context, ev ari.Event) bool {
	if ev.Channel == nil || !strings.HasPrefix(ev.Channel.ID, gatewayCheckPrefix) {
		return false
	}
	e.mu.Lock()
	chk := e.gwCheck
	e.mu.Unlock()
	if chk == nil || chk.id != ev.Channel.ID {
		if ev.Type == "StasisStart" {
			_ = e.ari.HangupChannel(ctx, ev.Channel.ID, contract.CauseNormalClearing) // A test call that ended already.
		}
		return true
	}
	switch ev.Type {
	case "StasisStart":
		chk.answer.Do(func() { close(chk.answered) })
	case "ChannelDestroyed":
		select {
		case chk.gone <- ev.Cause:
		default:
		}
	}
	return true
}

// maxGatewayRequesters bounds the open Gateway commands the engine knows
// the phone of. The Gateway runs one command at a time; the rest covers
// commands that end without a finish, such as when the pairing ends.
const maxGatewayRequesters = 4

// gatewayRequester is the phone that asked for an open Gateway command:
// its name then. Memory only; never sent to the Pixel.
type gatewayRequester struct {
	id string // the command's ID
	by string
}

// GatewayCommandRequested remembers that the phone actor asked for the
// Gateway command id (POST /v1/gateway/commands, once the Gateway took
// it), for the by of its gateway_command event. The oldest is forgotten
// past maxGatewayRequesters; a command that finishes before this is
// called (it can't on the request itself: a test or the Pixel's answer
// comes later) is recorded without by.
func (e *Engine) GatewayCommandRequested(id string, actor contract.DeviceID) {
	e.mu.Lock()
	defer e.mu.Unlock()
	by := e.deviceNameLocked(actor)
	if id == "" || by == "" {
		return
	}
	e.gwRequesters = append(e.gwRequesters, gatewayRequester{id: id, by: by})
	if extra := len(e.gwRequesters) - maxGatewayRequesters; extra > 0 {
		e.gwRequesters = slices.Delete(e.gwRequesters, 0, extra)
	}
}

// GatewayCommandFinished hears each Gateway command once it is done,
// failed or expired (gateway.Slot.OnCommand): it logs the command's fixed
// words, records its gateway_command event (by the phone that asked, when
// GatewayCommandRequested named it) and passes it to the hook set with
// OnGatewayCommand, if any.
func (e *Engine) GatewayCommandFinished(v contract.GatewayCommand) {
	e.log.Info("gateway command finished", "kind", string(v.Kind), "state", string(v.State), "outcome", string(v.Outcome))
	e.mu.Lock()
	var by string
	if i := slices.IndexFunc(e.gwRequesters, func(r gatewayRequester) bool { return r.id == v.ID }); i >= 0 {
		by = e.gwRequesters[i].by
		e.gwRequesters = slices.Delete(e.gwRequesters, i, i+1)
	}
	if v.Finished() {
		e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityGatewayCommand, Command: v.Kind,
			Outcome: contract.ActivityOutcome(v.Outcome), By: by})
		e.saveAsyncLocked("GatewayCommandFinished", store.DomainActivity)
	}
	hook := e.gwCommandHook
	e.mu.Unlock()
	if hook != nil {
		hook(v)
	}
}

// OnGatewayCommand sets fn to hear each finished Gateway command, after
// it is logged; nil hears nothing. fn runs without the engine's lock.
func (e *Engine) OnGatewayCommand(fn func(contract.GatewayCommand)) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.gwCommandHook = fn
}
