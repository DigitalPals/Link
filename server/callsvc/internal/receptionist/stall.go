package receptionist

import (
	"errors"
	"time"
)

// A Realtime session that stays connected but stops talking (docs/receptionist.md
// "Limits").
//
// Run gives up on a Realtime connection that sends nothing at all, not even a pong, for
// Config.DeadAfter. A session can also go quiet while it still answers
// pings: then the caller would hear nothing until the silence rules hang
// up. So the bridge keeps track of the moments OpenAI owes a spoken reply:
// the greeting, every cue that asks it to say something (the silence
// cues, a put-through or pickup that failed, a put-through it can't
// offer), and the caller's own turn: once
// the caller clearly said something (below). Its audio or a tool call
// settles the debt. A saved message asks for a spoken confirmation,
// starting a new wait. When it stays unpaid for Config.StallAfter, Run ends
// with ai_failed, which tries the recorded fallback when available
// (voicemail.go).
//
// The clock only runs while nothing else explains the quiet: it waits
// while the caller speaks (speech.go, so a steady background doesn't count
// and a quiet caller does), while the assistant's audio still plays, while
// the phones ring for a put-through, during a pickup, and after
// end_call (EndGrace bounds the goodbye). It fires once per call, before
// the silence rules could send a stalled session another cue.
//
// The caller's turn. The stall timeout starts after the caller stops.
// A turn counts only when it is clear: one
// utterance (pauses shorter than turnGapFrames don't end it) with at least
// turnMinFrames of speech and at least two syllables (its level rose by
// turnDipDB after a dip), heard while OpenAI hears the caller and neither
// the assistant's audio nor its echo (turnEchoGuard after it) is on the
// line. A steady background, a bang, a cough or a held vowel is no turn,
// and nor is anything said over the assistant: when the caller barges in,
// what they say once its audio stopped counts. No turn counts while a
// put-through rings, during a pickup, after end_call, or when the setup
// lets OpenAI choose to stay silent (low-eagerness semantic VAD). The quiet before
// the caller first speaks stays the silence rules' (no debt).

// errOpenAIStalled ends Run when OpenAI stayed silent past StallAfter.
var errOpenAIStalled = errors.New("openai: no reply")

// defaultStallAfter is how long an owed reply may take. The first silence cue comes
// after SilenceAfter (8 s), so the stall is noticed before a second cue,
// and after the caller's turn before any cue.
const defaultStallAfter = 6 * time.Second

// owe notes that OpenAI owes a spoken reply from now; an earlier debt
// stays.
func (b *bridge) owe(now time.Time) {
	if b.owedSince.IsZero() {
		b.owedSince = now
	}
}

// paid notes that OpenAI answered: its audio or a tool call came. A
// caller's turn before this is answered.
func (b *bridge) paid() {
	b.owedSince = time.Time{}
	b.paidAt = time.Now()
}

// stalled reports whether an owed reply is overdue.
func (b *bridge) stalled(now time.Time) bool {
	if b.owedSince.IsZero() || b.ptPending || b.ho != nil || b.endRequested || b.pl.busy() {
		return false
	}
	from := b.owedSince
	if ls := b.lastSpeech(); ls.After(from) {
		from = ls // the caller spoke: OpenAI answers once they stop
	}
	if lh := b.pl.lastHeard(); lh.After(from) {
		from = lh
	}
	return now.Sub(from) >= b.s.cfg.StallAfter
}

// The caller's turn (above).
const (
	// turnMinFrames: a turn has at least this much speech (0.5 s).
	turnMinFrames = 25
	// turnGapFrames: a pause this long (0.8 s) ends an utterance. OpenAI's
	// own turn detection waits through shorter "eh..." pauses.
	turnGapFrames = 40
	// turnDipDB: a syllable rises this far above the dip before it.
	turnDipDB = 6.0
	// turnEchoGuard: the caller's line may carry the assistant's audio
	// back this long after it stopped.
	turnEchoGuard = 600 * time.Millisecond
	// silentFrameDB is the level of a frame of digital silence.
	silentFrameDB = -96.0
)

// turnTracker follows the caller's current utterance; the media reader
// owns it.
type turnTracker struct {
	speech int     // speech frames in the utterance; 0: none going on
	gap    int     // frames since its last speech frame
	rises  int     // syllables after the first
	falls  bool    // the level fell turnDipDB below its peak since the last rise
	hi, lo float64 // the level's peak since the last rise, and its dip since
}

// clear reports whether the utterance is a clear turn.
func (t *turnTracker) clear() bool { return t.speech >= turnMinFrames && t.rises >= 1 }

// frame adds one caller frame: n speech frames as speech.go confirmed them
// (0 for none), at level dB.
func (t *turnTracker) frame(n int, level float64) {
	if n == 0 {
		if t.speech == 0 {
			return
		}
		if t.gap++; t.gap >= turnGapFrames {
			*t = turnTracker{}
			return
		}
	} else {
		if t.speech == 0 {
			t.hi, t.lo = level, level
		}
		t.speech += n
		t.gap = 0
	}
	switch {
	case !t.falls && level > t.hi:
		t.hi = level
	case !t.falls && level < t.hi-turnDipDB:
		t.falls, t.lo = true, level
	case t.falls && level < t.lo:
		t.lo = level
	case t.falls && level > t.lo+turnDipDB:
		t.falls, t.hi = false, level
		t.rises++
	}
}

// turnFrame runs on the media reader for each caller frame, with the
// speech frames speech.go confirmed (n) and the filtered level in dB. It notes in
// turnAt when the caller's utterance is a clear turn, and keeps that
// current while they speak on. Speech while OpenAI doesn't hear the caller
// (a put-through rings, a pickup) or while the assistant's audio or its
// echo may be on the line starts the utterance over.
func (b *bridge) turnFrame(now time.Time, n int, level float64) {
	if n > 0 && (b.holdCaller.Load() || b.pl.busy() || now.Sub(b.pl.lastHeard()) < turnEchoGuard) {
		b.turn = turnTracker{}
		return
	}
	b.turn.frame(n, max(silentFrameDB, level))
	if n > 0 && b.turn.clear() {
		b.turnAt.Store(now.UnixNano())
	}
}

// noteTurn runs on Run's goroutine: a clear turn of the caller after
// OpenAI last answered makes a reply owed from then. A turn is looked at
// once; one while a put-through rings, during a pickup or after end_call
// owes nothing, nor does any when OpenAI may choose to stay silent.
func (b *bridge) noteTurn() {
	at := unixTime(b.turnAt.Load())
	if !at.After(b.turnSeen) {
		return
	}
	b.turnSeen = at
	if !at.After(b.paidAt) || b.ptPending || b.ho != nil || b.endRequested || b.s.cfg.mayStaySilent() {
		return
	}
	if b.owedSince.IsZero() {
		b.trace("turn_owed")
	}
	b.owe(at)
}

// mayStaySilent reports whether the setup lets OpenAI choose not to answer
// (low-eagerness semantic VAD): then an unanswered turn proves nothing.
func (c *Config) mayStaySilent() bool {
	t := DefaultTuning
	if c.Tuning != nil {
		t = *c.Tuning
	}
	return t.Proactive
}
