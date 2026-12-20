package receptionist

import (
	"context"
	"strings"
	"time"
	"unicode"
)

// Picking up: a phone takes the call over from the assistant
// (docs/receptionist.md "Picking up", call-service-api.md 4.16).
//
// The engine sends a HandOver. The bridge stops sending the caller to
// OpenAI at once. For a Dutch caller in the recorded voice it cuts what the
// assistant was saying and plays the recorded line at once, telling OpenAI
// to stay silent. Otherwise (English, another voice, no recording, or
// Config.OpenAIHandOverLine) it asks OpenAI for one short line in the
// caller's language. What the assistant was saying may finish first.
// The bridge cuts a line short only if it runs past handOverLineMax.
// After the line, the caller hears the same ringing tone as during a
// put-through. The bridge calls HandOver.Said and the engine connects
// the phone. While the
// hand-over lasts there is no silence rule and no time limit (the engine's
// own backstop still applies), and the assistant says nothing more.
//
// HandOver.Result decides: true ends Run with put_through (the engine owns
// the call); false makes the assistant carry on, told that the pickup
// failed, with the caller's audio going to OpenAI again.

// HandOver asks the bridge to hand the call over to a phone.
type HandOver struct {
	// Result gets true once the phone is connected, false when it
	// couldn't be (the join failed or never came).
	Result <-chan bool
	// Said is called once, from Run's goroutine, when the hand-over line
	// has been heard and the ringing tone plays, or when there was no line
	// to say. Run also calls it when it ends. It must not block.
	Said func()
}

// HandOverSource is an optional Handler extension. When the Handler
// implements it, Run reads hand-overs from the channel HandOvers returns
// (called once, when Run starts).
type HandOverSource interface {
	HandOvers() <-chan HandOver
}

// Hand-over timing.
const (
	// handOverLineWait: no audio of the line this long after asking for it
	// (or after what the assistant was saying ended): go on without it.
	handOverLineWait = 4 * time.Second
	// handOverLineMax: whatever is still playing this long after the pickup
	// is cut, so a long reply can't hold up the pickup.
	handOverLineMax = 8 * time.Second
)

// Cues for the hand-over.
const (
	cueHandOver = "(Systeem: " + handOverStart + " Zeg in de taal van de beller alleen één korte zin, " +
		"bijvoorbeeld: '" + handOverLine + "' Zeg daarna niets meer en roep geen functie aan.)"
	cueHandOverQuiet = "(Systeem: " + handOverStart + " De beller hoort al: '" + handOverLine + "' " +
		"Zeg niets meer en roep geen functie aan.)"
	cueHandOverFailed       = "(Systeem: " + handOverFailed + ". " + failedInstruction + " en neem een bericht aan.)"
	cueHandOverFailedWrapUp = "(Systeem: " + handOverFailed + " en het gesprek duurt bijna vijf minuten. " + failedInstruction + ", " +
		"vat een eventueel bericht samen, neem één keer afscheid zonder iets te beloven en roep daarna end_call aan.)"
)

type handOverPhase int

const (
	hoOldTurn   handOverPhase = iota // the assistant finishes what it was saying
	hoAwaitLine                      // waiting for the line's first audio
	hoLine                           // the line is coming in
	hoSaid                           // heard: ringing tone, nothing more is said
	hoLocal                          // the recorded line plays; OpenAI is muted
)

// handOverState is one hand-over in progress; only the main loop touches it.
type handOverState struct {
	HandOver
	at       time.Time // when the pickup reached the bridge
	waitFrom time.Time // hoAwaitLine: since when
	phase    handOverPhase
	lineDone bool // hoLine: its turn completed
	said     bool
	// failed: the pickup failed while the line was being said;
	// the assistant carries on once the line has been heard, so it is
	// never cut mid-word.
	failed bool
	// deferredPT is a put_through call that came during the pickup or
	// whose ring the pickup ended. Answer it only if the hand-over fails.
	deferredPT string
}

// handOverResult is the pending hand-over's result channel, nil without one.
func (b *bridge) handOverResult() <-chan bool {
	if b.ho == nil || b.ho.failed {
		return nil
	}
	return b.ho.Result
}

// startHandOver begins a hand-over: the caller is no longer heard by
// OpenAI, and the assistant says its line (unless the caller hears the
// put-through's ringing tone already).
func (b *bridge) startHandOver(h HandOver) {
	now := time.Now()
	ho := &handOverState{HandOver: h, at: now}
	if prev := b.ho; prev != nil {
		// A new pickup replaces one whose result never came, or that failed
		// while its line was said. A put_through call it held back is still
		// unanswered (OpenAI waits for it): the new hand-over answers it if
		// that one fails too.
		b.handOverSaid()
		ho.deferredPT = prev.deferredPT
	}
	b.ho = ho
	b.trace("hand_over")
	b.holdCaller.Store(true)
	b.paid() // a pickup cancels any reply owed before (stall.go)
	// No goodbye or hang-up during pickup.
	b.endRequested, b.endNeedsBye, b.endTurnDone = false, false, false
	if b.ptPending {
		// The assistant already said it puts the caller through, and the
		// ringing tone plays.
		b.handOverSaid()
		return
	}
	if pcm := b.recordedHandOverLine(); pcm != nil {
		b.playRecordedLine(ho, pcm, now)
		return
	}
	if err := b.s.live.sendText(cueHandOver); err != nil {
		// OpenAI is gone (its reader reports it): no line, just the tone.
		b.handOverSaid()
		return
	}
	if b.inTurn {
		ho.phase = hoOldTurn
	} else {
		ho.phase, ho.waitFrom = hoAwaitLine, now
	}
}

// handOverSaid: the line has been heard (or there is none); the caller
// hears the ringing tone and the engine may connect the phone.
func (b *bridge) handOverSaid() {
	ho := b.ho
	if ho == nil || ho.said {
		return
	}
	if ho.phase == hoLocal {
		b.closeAssistant(b.pl.lastHeard())
	}
	ho.said, ho.phase = true, hoSaid
	if !ho.failed {
		b.pl.setRingback(true)
	}
	if ho.Said != nil {
		ho.Said()
	}
}

func (c *Config) lineWait() time.Duration {
	if c.handOverLineWait > 0 {
		return c.handOverLineWait
	}
	return handOverLineWait
}

func (c *Config) lineMax() time.Duration {
	if c.handOverLineMax > 0 {
		return c.handOverLineMax
	}
	return handOverLineMax
}

// handOverAudio decides what to do with OpenAI audio during a hand-over:
// false drops it (the line has been said).
func (b *bridge) handOverAudio() bool {
	ho := b.ho
	switch ho.phase {
	case hoAwaitLine:
		ho.phase = hoLine
	case hoSaid:
		return false
	}
	return true
}

// handOverTurnEnded: OpenAI's turn ended (response.done) or was cut
// (interrupted).
func (b *bridge) handOverTurnEnded(now time.Time) {
	ho := b.ho
	switch ho.phase {
	case hoOldTurn:
		ho.phase, ho.waitFrom = hoAwaitLine, now
	case hoLine:
		ho.lineDone = true
	}
}

// handOverTick moves a hand-over on: the line heard, or no line, or too
// long.
func (b *bridge) handOverTick(now time.Time) {
	ho := b.ho
	if ho.said {
		return
	}
	switch {
	case now.Sub(ho.at) >= b.s.cfg.lineMax():
		// Cut what still plays (flush sends FLUSH_MEDIA): the phone is waiting.
		b.markCut()
		b.pl.flush()
		b.rs.Reset()
		b.closeAssistant(now)
		b.inTurn = false
		b.handOverSaid()
	case ho.phase == hoAwaitLine && now.Sub(ho.waitFrom) >= b.s.cfg.lineWait():
		b.handOverSaid()
	case (ho.phase == hoLine && ho.lineDone || ho.phase == hoLocal) && !b.pl.busy():
		b.handOverSaid()
	}
}

// endHandOver settles the hand-over. It returns the end reason when Run
// must end.
func (b *bridge) endHandOver(connected bool) EndReason {
	ho := b.ho
	if !connected && !ho.said && (ho.phase == hoLine || ho.phase == hoLocal) && b.liveFailed == nil {
		// Let the line finish (handOverTick settles it): cut mid-word
		// and followed by a failure message sounds broken.
		ho.failed = true
		return ""
	}
	b.handOverSaid()
	b.ho = nil
	if connected {
		b.putThrough = true
		return EndPutThrough
	}
	b.trace("hand_over_failed")
	if b.liveFailed != nil {
		return EndAIFailed
	}
	if b.ptPending {
		// The put-through's own answer brings the assistant back.
		return ""
	}
	now := time.Now()
	b.holdCaller.Store(false)
	b.pl.setRingback(false)
	b.silenceStage, b.silenceMark = 0, now
	cue, instruction := cueHandOverFailed, cueNotAnswered
	if now.Sub(b.start) >= b.s.cfg.MaxDuration-b.s.cfg.WrapUpBefore {
		cue, instruction = cueHandOverFailedWrapUp, cueHandOverFailedWrapUp
		b.wrapSent = true
		if until := now.Add(b.s.cfg.EndGrace); until.After(b.graceUntil) {
			b.graceUntil = until // time for the goodbye after the limit
		}
	}
	var err error
	if ho.deferredPT != "" {
		err = b.s.live.sendToolResponse(ho.deferredPT, map[string]any{"answered": false, "instruction": instruction})
	} else {
		err = b.s.live.sendText(cue)
	}
	if err != nil {
		return EndAIFailed
	}
	b.owe(now) // the caller needs to hear that pickup failed
	return ""
}

// awaitHandOver waits (briefly) for a pending hand-over's result once the
// media leg is gone: the engine hangs it up just after the phone connects.
func (b *bridge) awaitHandOver(ctx context.Context) bool {
	if b.ho.failed {
		return false
	}
	t := time.NewTimer(ptSettle)
	defer t.Stop()
	select {
	case ok := <-b.ho.Result:
		return ok
	case <-t.C:
	case <-ctx.Done():
	}
	return false
}

// recordedHandOverLine is the recorded hand-over line when it fits the
// call: the call's voice, and a caller who isn't clearly speaking another
// language than Dutch. Nil asks OpenAI for the line.
func (b *bridge) recordedHandOverLine() []byte {
	if b.s.cfg.OpenAIHandOverLine || callerSpeaksEnglish(b.remoteWords()) {
		return nil
	}
	return b.s.cfg.clip(ClipHandOver, orDefault(b.s.call.Voice, orDefault(b.s.cfg.Voice, DefaultVoice)))
}

// playRecordedLine cuts what the assistant was saying and plays the
// recorded line; OpenAI is told to stay silent, and whatever it still
// sends is dropped (muted). The line is in the transcript as the
// assistant's.
func (b *bridge) playRecordedLine(ho *handOverState, pcm []byte, now time.Time) {
	// An error means OpenAI is gone; its reader reports it, and the line
	// plays all the same.
	_ = b.s.live.addText(cueHandOverQuiet)
	b.markCut()
	b.pl.flush()
	b.rs.Reset()
	b.closeAssistant(now)
	b.inTurn = false
	ho.phase = hoLocal
	b.trace("hand_over_recorded")
	b.assistant.active, b.assistant.heard, b.assistant.start = true, true, now
	b.assistant.text.WriteString(handOverLine)
	b.liveUpdate(SpeakerAssistant, &b.assistant)
	b.pl.push(pcm)
}

// muted reports whether OpenAI's audio, text and turn events are ignored:
// the recorded hand-over line plays.
func (b *bridge) muted() bool {
	return b.ho != nil && b.ho.phase == hoLocal
}

// remoteWords is what the caller said so far, as the transcription heard it.
func (b *bridge) remoteWords() string {
	var sb strings.Builder
	for _, s := range b.segments {
		if s.Speaker == SpeakerRemote {
			sb.WriteString(s.Text)
			sb.WriteByte(' ')
		}
	}
	sb.WriteString(b.remote.text.String())
	return sb.String()
}

// callerSpeaksEnglish: the caller's words are clearly more English than
// Dutch (a few common words each way; Dutch when unsure).
func callerSpeaksEnglish(text string) bool {
	en, nl := 0, 0
	for _, w := range strings.FieldsFunc(strings.ToLower(text), func(r rune) bool { return !unicode.IsLetter(r) && r != '\'' }) {
		switch w {
		case "the", "and", "you", "i", "i'm", "my", "it's", "this", "please", "can", "would", "could", "call", "thanks",
			"thank", "hello", "hi", "yes", "about", "what", "am", "speaking", "calling":
			en++
		case "de", "het", "een", "en", "ik", "je", "u", "van", "met", "dat", "niet", "wil", "graag", "bedankt", "dank",
			"hallo", "ja", "over", "wat", "spreek", "bel":
			nl++
		}
	}
	return en > nl && en >= 2
}
