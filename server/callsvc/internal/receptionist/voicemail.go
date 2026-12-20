package receptionist

import (
	"context"
	"time"
)

// After an OpenAI failure (docs/receptionist.md "When OpenAI fails after
// the answer").
//
// When OpenAI drops or refuses mid-call, the caller is still on the line
// and the media socket to Asterisk still works. Instead of a congestion
// tone, the bridge plays a recorded apology (clips.go): in English when
// the caller clearly spoke English, in Dutch otherwise. When the
// engine can record the caller it is the voicemail line: the apology, an
// invitation, then a tone, after which the engine records the caller
// (snoop channels, the transcript job of any recorded call) and the bridge
// listens until the caller hangs up, stops talking, or the time is up.
// Otherwise it is the apology alone and the call ends.
//
// The phones decide the call during a pickup or put-through. Without a
// VoicemailHandler or recorded lines, the engine handles the failure.

// Fallback is what the caller heard after OpenAI failed.
type Fallback string

const (
	// FallbackVoicemail: the apology, the tone, and time to leave a message.
	FallbackVoicemail Fallback = "voicemail"
	// FallbackApology: the apology alone.
	FallbackApology Fallback = "apology"
)

// DefaultVoicemailMax bounds the caller's message.
const DefaultVoicemailMax = 60 * time.Second

// VoicemailHandler is an optional Handler extension: a Handler that
// implements it gets the apology and voicemail after an OpenAI failure.
type VoicemailHandler interface {
	// VoicemailReady is called from Run's goroutine once OpenAI failed
	// after the answer, before anything plays, and must not block. It
	// returns whether a message can be recorded; from here no phone can
	// pick the call up.
	VoicemailReady() bool
	// VoicemailStart is called after the invitation, from a goroutine of
	// its own: the engine starts recording the caller and returns true
	// only once the recording actually runs, so the tone never promises a
	// recording that isn't there. It returns false when that failed or
	// ctx ended first (the caller hung up, or Config.VoicemailStartWait
	// passed), after undoing whatever it started; the caller then hears
	// the apology alone and the call ends. The bridge doesn't wait for it
	// once ctx ended.
	VoicemailStart(ctx context.Context) bool
	// VoicemailCancel is called from Run's goroutine when the bridge
	// stopped waiting for VoicemailStart without playing the tone (its
	// wait passed, start failed or the caller hung up), and must not block: the engine
	// undoes whatever VoicemailStart started, also a recording it finds
	// running too late, so the call records no message.
	VoicemailCancel()
}

// fallbackPlaySlack bounds the wait for a recorded line beyond its length.
const fallbackPlaySlack = 2 * time.Second

// defaultVoicemailStartWait bounds the wait for the recording before the
// tone.
const defaultVoicemailStartWait = 3 * time.Second

// fallback plays the apology and, when the engine records, takes the
// caller's message. It returns what the caller heard and how long the
// message could be, and whether the caller spoke. OpenAI is closed first: nothing more comes from it.
func (b *bridge) fallback(ctx context.Context, mediaCh <-chan MediaEvent, mediaErr <-chan error) (Fallback, int64, bool) {
	vh, ok := b.s.h.(VoicemailHandler)
	if !ok {
		return "", 0, false
	}
	b.s.Close()
	b.holdCaller.Store(true)
	b.pl.setRingback(false)
	b.markCut()
	b.pl.flush() // what OpenAI had queued stops at once
	b.rs.Reset()
	now := time.Now()
	b.closeRemote(now)
	b.closeAssistant(now)
	b.inTurn = false

	record := vh.VoicemailReady()
	english := callerSpeaksEnglish(b.remoteWords())
	clip := ClipUnavailable
	if record {
		clip = ClipVoicemail
	}
	clip, pcm := b.line(clip, english)
	if pcm == nil && record {
		record = false
		clip, pcm = b.line(ClipUnavailable, english)
	}
	if pcm == nil {
		return "", 0, false // no recording in this build: the engine's tone
	}
	b.trace("fallback:" + string(clip))
	b.pl.push(pcm)
	if !b.playOut(ctx, mediaCh, mediaErr, clipDuration(pcm)+fallbackPlaySlack) {
		return FallbackApology, 0, false // the caller hung up during the apology
	}
	if !record {
		return FallbackApology, 0, false
	}
	// The tone promises a recording: it plays only once the engine says
	// the recording runs.
	switch b.startRecording(ctx, vh, mediaCh, mediaErr) {
	case recordingRuns:
	case recordingCallerGone:
		return FallbackApology, 0, false
	default:
		b.trace("voicemail_not_recording")
		if _, pcm := b.line(ClipUnavailable, english); pcm != nil {
			b.pl.push(pcm)
			b.playOut(ctx, mediaCh, mediaErr, clipDuration(pcm)+fallbackPlaySlack)
		}
		return FallbackApology, 0, false
	}

	cfg := &b.s.cfg
	start := time.Now()
	tone := beep()
	listenFrom := start.Add(clipDuration(tone))
	b.vmFrom.Store(listenFrom.UnixNano())
	b.pl.push(tone)
	// The caller has spoken once the speech detector heard
	// minMessageFrames of speech after the tone (speech.go): quiet
	// speakers count, a steady background and a cough don't. Until then
	// the wait for a message runs from the tone or the latest speech.
	spoke := func() bool { return b.vmFrames.Load() >= minMessageFrames }
	tick := time.NewTicker(50 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return FallbackVoicemail, time.Since(start).Milliseconds(), spoke()
		case <-mediaErr:
			return FallbackVoicemail, time.Since(start).Milliseconds(), spoke()
		case ev := <-mediaCh:
			b.mediaEvent(ev)
		case now := <-tick.C:
			last := listenFrom
			if ls := b.lastSpeech(); ls.After(last) {
				last = ls
			}
			s := spoke()
			switch {
			case now.Sub(start) >= cfg.VoicemailMax,
				s && now.Sub(last) >= cfg.VoicemailSilence,
				!s && now.Sub(last) >= cfg.VoicemailNoSpeech:
				b.trace("voicemail_end")
				return FallbackVoicemail, now.Sub(start).Milliseconds(), s
			}
		}
	}
}

// line is a recorded fallback line in the caller's language: English for
// a caller who clearly speaks it (callerSpeaksEnglish), Dutch otherwise and
// when the English recording isn't there.
func (b *bridge) line(c Clip, english bool) (Clip, []byte) {
	if en, ok := englishClip[c]; ok && english {
		if pcm := b.s.cfg.clip(en, ""); pcm != nil {
			return en, pcm
		}
	}
	return c, b.s.cfg.clip(c, "")
}

// How the wait for the voicemail's recording ended.
type recordingStart int

const (
	recordingRuns       recordingStart = iota + 1
	recordingFailed                    // the engine couldn't record, or not in time
	recordingCallerGone                // the caller hung up, or Run ended
)

// startRecording asks the engine to record the caller and waits, at most
// Config.VoicemailStartWait, until it says the recording runs. Asterisk's
// control events are handled meanwhile. The wait ends on time whatever
// the engine does: when the time is up or the caller hangs up, the
// engine's context ends and VoicemailCancel undoes what it started, also
// a yes that comes later. A yes that is there when the time is up still
// counts.
func (b *bridge) startRecording(ctx context.Context, vh VoicemailHandler, mediaCh <-chan MediaEvent, mediaErr <-chan error) recordingStart {
	sctx, cancel := context.WithTimeout(ctx, b.s.cfg.VoicemailStartWait)
	defer cancel()
	res := make(chan bool, 1)
	go func() { res <- vh.VoicemailStart(sctx) }()
	giveUp := func(why recordingStart) recordingStart {
		cancel()
		vh.VoicemailCancel()
		return why
	}
	for {
		select {
		case ok := <-res:
			switch {
			case ctx.Err() != nil:
				return giveUp(recordingCallerGone)
			case ok:
				return recordingRuns
			}
			// A handler can return false on timeout before select sees
			// sctx.Done. Always tell it that the tone won't play.
			return giveUp(recordingFailed)
		case <-sctx.Done():
			if ctx.Err() != nil {
				return giveUp(recordingCallerGone)
			}
			select {
			case ok := <-res:
				if ok {
					return recordingRuns
				}
			default:
			}
			return giveUp(recordingFailed)
		case <-mediaErr:
			return giveUp(recordingCallerGone)
		case ev := <-mediaCh:
			b.mediaEvent(ev)
		}
	}
}

// playOut waits until what the player has queued has been heard, at most
// max. It returns false when the caller hung up or ctx ended.
func (b *bridge) playOut(ctx context.Context, mediaCh <-chan MediaEvent, mediaErr <-chan error, max time.Duration) bool {
	deadline := time.NewTimer(max)
	defer deadline.Stop()
	tick := time.NewTicker(20 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return false
		case <-mediaErr:
			return false
		case ev := <-mediaCh:
			b.mediaEvent(ev)
		case <-deadline.C:
			return true
		case <-tick.C:
			if !b.pl.busy() {
				return true
			}
		}
	}
}

// mediaEvent handles a control event from Asterisk.
func (b *bridge) mediaEvent(ev MediaEvent) {
	switch ev.Name {
	case "MEDIA_XOFF":
		b.pl.setXoff(true)
	case "MEDIA_XON":
		b.pl.setXoff(false)
	}
}
