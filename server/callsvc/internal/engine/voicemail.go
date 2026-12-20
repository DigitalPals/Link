package engine

import (
	"context"
	"errors"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// The voicemail after an OpenAI failure (docs/receptionist.md "When OpenAI
// fails after the answer"; receptionist/voicemail.go).
//
// When OpenAI fails after the assistant answered, the bridge plays a
// recorded apology instead of the congestion tone. When the engine can
// record the caller, the apology invites a message. The engine then
// records the trunk leg as for a connected call (two snoop channels,
// transcripts.go), whatever the transcripts setting, as it keeps the
// assistant's own transcript. The tone that tells the caller to speak
// plays only once Asterisk writes both tracks: each snoop in Stasis, its
// record request accepted, and the recording itself running. Asterisk
// accepts a record request as soon as it is queued on the snoop channel,
// so that alone proves nothing: the engine waits for each track's
// RecordingStarted event and, where the recorder can read live recordings
// (ari.LiveRecorder), for the state "recording" read back by the
// recording's exact name. A snoop or a recording that is refused, fails,
// ends, or doesn't start within voicemailStartMax is cleaned up and the
// caller hears the plain apology instead of a tone that promises a
// recording. So is one the bridge stopped waiting for (VoicemailCancel).
// When the call ends, the recording becomes an ordinary transcript job
// after the assistant's part, the history entry stays pending until the
// worker's result, and the phones get the assistant.message push. No
// phone can pick the call up once the apology starts: the assistant is
// gone.
//
// Logs carry the call id, fixed step words and durations only.

// assistantVoicemailBudget extends the backstop on Run for the apology and
// a voicemail after a late failure (at most the call's own limit).
const assistantVoicemailBudget = receptionist.DefaultVoicemailMax + 30*time.Second

// voicemailStartMax bounds the wait for both tracks to record, whatever
// the bridge's own wait. voicemailPoll is how often the live recordings
// are read while the wait lasts, besides each change the events bring.
const (
	voicemailStartMax = 5 * time.Second
	voicemailPoll     = 100 * time.Millisecond
)

// The steps a voicemail's recording can fail at (the voicemail_step log
// field), besides "snoop" and "record" (a refused request), "timeout",
// "cancelled" and "ended".
const (
	// vmRecordFailed: Asterisk reported the recording failed.
	vmRecordFailed = "record_failed"
	// vmRecordEnded: the recording ended before the tone (a
	// RecordingFinished event, or a live recording that is over or in a
	// state other than queued or recording).
	vmRecordEnded = "record_ended"
)

var _ receptionist.VoicemailHandler = (*assistantRun)(nil)

// voicemailStart is a voicemail waiting for its recording (assistantRun.vm).
// Apart from wake, its fields are e.mu's.
type voicemailStart struct {
	rec *store.CallRecording
	// started holds the tracks Asterisk reported writing: their
	// RecordingStarted event, or their live recording's state.
	started map[contract.WorkerTrack]bool
	// failed is the first step that failed, "" while none did.
	failed string
	// wake tells VoicemailStart that something changed.
	wake chan struct{}
}

// fail ends the wait with the step that failed; the first one stays.
func (vm *voicemailStart) fail(step string) {
	if vm.failed == "" {
		vm.failed = step
	}
	vm.poke()
}

// poke wakes the wait.
func (vm *voicemailStart) poke() {
	select {
	case vm.wake <- struct{}{}:
	default:
	}
}

// allStarted reports whether Asterisk reported both tracks writing.
func (vm *voicemailStart) allStarted() bool {
	for _, tr := range contract.AllWorkerTracks {
		if !vm.started[tr] {
			return false
		}
	}
	return true
}

// recordsNow reports whether a call's snoop channels may record: it is
// connected, or the caller leaves a voicemail.
func recordsNow(c *store.Call) bool {
	return c.State == contract.StateConnected ||
		c.State == contract.StateAssistant && c.Assistant != nil && c.Assistant.Voicemail
}

// voicemailPossibleLocked reports whether call c can record a voicemail.
func (e *Engine) voicemailPossibleLocked(c *store.Call) bool {
	return c != nil && c.State == contract.StateAssistant && c.Assistant != nil && c.Recording == nil &&
		c.TrunkChannelID != "" && e.cfg.Recorder != nil && e.transcripts != nil && e.baseCtx.Err() == nil
}

// VoicemailReady implements receptionist.VoicemailHandler: OpenAI failed
// after the answer. From here no phone can pick the call up.
func (r *assistantRun) VoicemailReady() bool {
	e := r.e
	e.mu.Lock()
	defer e.mu.Unlock()
	r.finishing = true
	c := e.state.Calls[r.callID]
	ok := e.voicemailPossibleLocked(c)
	e.log.Info("assistant failed; apologising to the caller", "call_id", r.callID, "voicemail", ok)
	return ok
}

// VoicemailStart implements receptionist.VoicemailHandler: after the
// invitation, the caller's message is recorded. It makes both snoop
// channels and waits, at most until ctx ends or voicemailStartMax, until
// Asterisk writes both tracks (awaitVoicemailRecording). True means the
// tone may play: it is said only while ctx lasts. On false whatever it
// started is hung up and deleted, and the call records nothing.
func (r *assistantRun) VoicemailStart(ctx context.Context) bool {
	e := r.e
	e.mu.Lock()
	c := e.state.Calls[r.callID]
	if r.vm != nil || !e.voicemailPossibleLocked(c) {
		e.mu.Unlock()
		return false
	}
	// Leave StartedAt zero in saved state until both tracks write. On
	// restart there is no assistantRun to distinguish a queued request.
	rec := &store.CallRecording{
		Snoops:    make(map[contract.WorkerTrack]string, len(contract.AllWorkerTracks)),
		Recording: make(map[contract.WorkerTrack]bool, len(contract.AllWorkerTracks)),
	}
	for _, tr := range contract.AllWorkerTracks {
		rec.Snoops[tr] = store.SnoopChannelID(c.ID, tr)
	}
	c.Recording = rec
	c.Assistant.Voicemail = true
	vm := &voicemailStart{
		rec:     rec,
		started: make(map[contract.WorkerTrack]bool, len(contract.AllWorkerTracks)),
		wake:    make(chan struct{}, 1),
	}
	r.vm = vm
	trunkID := c.TrunkChannelID
	e.saveAsyncLocked("voicemailStart", store.DomainState)
	e.mu.Unlock()

	started := time.Now()
	sctx, cancel := context.WithTimeout(ctx, voicemailStartMax)
	defer cancel()
	failed := ""
	for _, tr := range contract.AllWorkerTracks {
		// Each snoop enters Stasis on its own; handleSnoopStart records it
		// and tells vm.
		if _, err := e.cfg.Recorder.SnoopChannel(sctx, trunkID, snoopParams(r.callID, tr)); err != nil {
			e.log.Warn("voicemail: snoop failed", "call_id", r.callID, "track", tr, "error", err)
			failed = "snoop"
			break
		}
	}
	if failed == "" {
		failed = e.awaitVoicemailRecording(sctx, ctx, r.callID, vm)
	}

	var fx postEffects
	e.mu.Lock()
	r.vm = nil
	c = e.state.Calls[r.callID]
	if failed == "" {
		// What came while the last check ran: an event, or the end of
		// the bridge's wait. A yes after that would play no tone.
		switch {
		case vm.failed != "":
			failed = vm.failed
		case sctx.Err() != nil:
			failed = waitEnded(ctx)
		}
	}
	switch {
	case c == nil || c.Recording != rec:
		// The call ended meanwhile; its end took care of the recording.
		failed = "ended"
	case failed == "" && rec.Complete() && vm.allStarted() && recordsNow(c):
		rec.StartedAt = e.now() // the message counts from the tone
		e.saveAsyncLocked("voicemailRecording", store.DomainState)
	default:
		if failed == "" {
			failed = "ended"
		}
		e.abandonVoicemailLocked(c, &fx)
	}
	e.mu.Unlock()
	cancel() // no snoop is made after this
	e.runEffects(e.baseCtx, fx)

	ms := time.Since(started).Milliseconds()
	if failed != "" {
		e.log.Warn("assistant failed; the voicemail recording didn't start", "call_id", r.callID,
			"voicemail_step", failed, "wait_ms", ms)
		return false
	}
	e.log.Info("assistant failed; recording the caller's voicemail", "call_id", r.callID, "wait_ms", ms)
	return true
}

// waitEnded is the step of a wait whose context ended: the bridge's
// context cancelled (the caller hung up, the bridge stopped waiting, or
// Run ended), else a time limit.
func waitEnded(ctx context.Context) string {
	if errors.Is(ctx.Err(), context.Canceled) {
		return "cancelled"
	}
	return "timeout"
}

// awaitVoicemailRecording waits until Asterisk writes both tracks of the
// voicemail vm of call id, or sctx ends (ctx is the bridge's own). Once
// both record requests are accepted, a recorder that reads live recordings
// (ari.LiveRecorder) is asked for both tracks by their exact names after
// each change and at least every voicemailPoll, and only both in the state
// "recording" in one round will do; a track it can't read counts when
// Asterisk said before that it writes (its RecordingStarted event, or an
// earlier read). Without one the events decide. A refused
// step, a RecordingFailed or RecordingFinished of either track, and a
// live recording that is over end the wait at once. It returns "" when
// both write, else the step that failed.
func (e *Engine) awaitVoicemailRecording(sctx, ctx context.Context, id contract.CallID, vm *voicemailStart) string {
	live, _ := e.cfg.Recorder.(ari.LiveRecorder)
	poll := time.NewTicker(voicemailPoll)
	defer poll.Stop()
	for {
		select {
		case <-vm.wake:
		case <-poll.C:
		case <-sctx.Done():
			return waitEnded(ctx)
		}
		e.mu.Lock()
		failed, accepted, started := vm.failed, vm.rec.Complete(), vm.allStarted()
		e.mu.Unlock()
		switch {
		case failed != "":
			return failed
		case !accepted:
			continue
		case live == nil:
			if started {
				return ""
			}
			continue
		}
		writing, step := e.readVoicemailRecordings(sctx, live, id, vm)
		if step != "" {
			return step
		}
		if writing {
			return ""
		}
	}
}

// readVoicemailRecordings reads both tracks' live recordings once. It
// returns whether both write, or the step that failed when one is over.
func (e *Engine) readVoicemailRecordings(ctx context.Context, live ari.LiveRecorder, id contract.CallID, vm *voicemailStart) (bool, string) {
	writing := true
	for _, tr := range contract.AllWorkerTracks {
		name := store.RecordingName(id, tr)
		lr, err := live.LiveRecording(ctx, name)
		switch {
		case errors.Is(err, ari.ErrNotFound):
			return false, vmRecordEnded // accepted, and over already
		case err != nil:
			// Not known this round (the wait's end shows as one): the
			// event alone may tell.
			e.mu.Lock()
			if !vm.started[tr] {
				writing = false
			}
			e.mu.Unlock()
		case lr.Name != name || lr.TargetURI != ari.ChannelTarget(vm.rec.Snoops[tr]):
			return false, vmRecordEnded // not this snoop's recording
		case lr.State == ari.RecordingQueued:
			writing = false
		case lr.State == ari.RecordingRecording:
			e.mu.Lock()
			vm.started[tr] = true
			e.mu.Unlock()
		default:
			return false, vmRecordEnded // done, failed, canceled or paused
		}
	}
	return writing, ""
}

// handleRecordingEvent handles Asterisk's RecordingStarted, RecordingFailed
// and RecordingFinished. Only a voicemail waiting for its recording
// listens: the recording is one of its call's two by name
// (store.ParseRecordingName) and records that track's own snoop channel.
// A RecordingStarted counts in the state "recording"; a failure or an end
// of either track before the tone fails the wait. Events of other calls,
// of ordinary recordings, repeated ones and those after the wait change
// nothing.
func (e *Engine) handleRecordingEvent(ev ari.Event) {
	lr := ev.Recording
	if lr == nil {
		return
	}
	id, track, ok := store.ParseRecordingName(lr.Name)
	if !ok {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	vm, c := e.voicemailLocked(id)
	if vm == nil || lr.TargetURI != ari.ChannelTarget(c.Recording.Snoops[track]) {
		return
	}
	switch ev.Type {
	case ari.EventRecordingStarted:
		if lr.State != ari.RecordingRecording {
			return
		}
		vm.started[track] = true
		vm.poke()
	case ari.EventRecordingFailed:
		vm.fail(vmRecordFailed)
	case ari.EventRecordingFinished:
		vm.fail(vmRecordEnded)
	}
}

// VoicemailCancel implements receptionist.VoicemailHandler: the bridge
// stopped waiting for the recording and plays no tone. A wait still running
// fails (the bridge ended its context too). A recording VoicemailStart
// found running after the bridge stopped waiting is undone like one that
// never started: the call records nothing, so no job and no message push
// follow. It doesn't block: the snoops are hung up in the background.
func (r *assistantRun) VoicemailCancel() {
	e := r.e
	var fx postEffects
	e.mu.Lock()
	if vm := r.vm; vm != nil {
		vm.fail("cancelled")
		e.mu.Unlock()
		return
	}
	c := e.state.Calls[r.callID]
	if c == nil || c.Recording == nil || c.Assistant == nil || !c.Assistant.Voicemail || !recordsNow(c) {
		e.mu.Unlock()
		return
	}
	e.abandonVoicemailLocked(c, &fx)
	background := e.baseCtx.Err() == nil
	if background {
		e.wg.Add(1) // under e.mu, as spawnSnoops
	}
	e.mu.Unlock()
	e.log.Warn("assistant failed; the voicemail recording started after the bridge stopped waiting and was dropped",
		"call_id", r.callID)
	if !background {
		e.runEffects(e.baseCtx, fx) // stopping: the requests end at once
		return
	}
	go func() {
		defer e.wg.Done()
		e.runEffects(e.baseCtx, fx)
	}()
}

// abandonVoicemailLocked undoes a voicemail whose recording didn't start:
// the call records nothing, its snoop channels are hung up and whatever
// they recorded is deleted (the sweep catches a file still being closed).
// A snoop that enters Stasis later belongs to no recorded call and is hung
// up there.
func (e *Engine) abandonVoicemailLocked(c *store.Call, fx *postEffects) {
	rec := c.Recording
	c.Recording = nil
	c.Assistant.Voicemail = false
	for _, tr := range contract.AllWorkerTracks {
		if id := rec.Snoops[tr]; id != "" {
			fx.hangups = append(fx.hangups, hangupJob{channelID: id, cause: contract.CauseNormalClearing})
		}
		fx.recordingDeletes = append(fx.recordingDeletes, store.RecordingName(c.ID, tr))
	}
	e.saveAsyncLocked("voicemailAbandoned", store.DomainState)
}

// voicemailLocked is call id's voicemail waiting for its recording, and
// the call; nil when there is none.
func (e *Engine) voicemailLocked(id contract.CallID) (*voicemailStart, *store.Call) {
	r := e.assistants[id]
	c := e.state.Calls[id]
	if r == nil || r.vm == nil || c == nil || c.Recording != r.vm.rec {
		return nil, nil
	}
	return r.vm, c
}

// voicemailStepLocked tells a voicemail waiting for its recording how one
// track's record request went: "" when Asterisk accepted it, or the step
// that failed. Other calls' snoops change nothing.
func (e *Engine) voicemailStepLocked(id contract.CallID, failed string) {
	vm, _ := e.voicemailLocked(id)
	switch {
	case vm == nil:
	case failed != "":
		vm.fail(failed)
	default:
		vm.poke()
	}
}

// snoopParams are the snoop channel of one track of a call.
func snoopParams(callID contract.CallID, tr contract.WorkerTrack) ari.SnoopParams {
	return ari.SnoopParams{
		Spy:     spyFor(tr),
		App:     contract.StasisApp,
		AppArgs: "snoop," + string(callID) + "," + string(tr),
		SnoopID: store.SnoopChannelID(callID, tr),
	}
}
