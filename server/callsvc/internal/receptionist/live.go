package receptionist

import (
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// The live transcript: the running transcription of both sides while the
// assistant has the call, for the phones to follow (docs/receptionist.md
// "Live transcript", call-service-api.md 4.16).

// LiveSegment is one segment of the running transcription.
//
//   - Index is dense from 0, in the order the segments were first reported.
//   - StartMS counts from the answer, like Segment.StartMS, and never goes
//     down from one index to the next (a segment that started a moment
//     before the previous one is reported at the previous one's start).
//   - Text only grows while Final is false. Once Final the segment is never
//     reported again; its text is then exactly the text the stored
//     transcript (OnTranscript, Outcome.Transcript) has for it.
//
// Assistant text OpenAI sent without audio is never reported, as it never
// reaches the stored transcript: the caller didn't hear it.
type LiveSegment struct {
	Index   int
	Speaker string // SpeakerRemote or SpeakerAssistant
	StartMS int64
	Text    string
	Final   bool
}

// LiveHandler is an optional Handler extension. When the Handler implements
// it, OnLiveSegment is called from Run's goroutine each time a segment
// starts, grows or ends. It must not block.
type LiveHandler interface {
	OnLiveSegment(LiveSegment)
}

// liveState numbers the reported segments.
type liveState struct {
	h         LiveHandler
	next      int   // the next index
	lastStart int64 // the StartMS of the latest index
}

// liveUpdate reports an open segment's text so far, when it has changed.
func (b *bridge) liveUpdate(speaker string, o *openSegment) { b.liveReport(speaker, o, false) }

// liveReport reports an open segment; final is set when it closes. Its
// text is folded as addSegment folds it, so the final text is the stored
// one.
func (b *bridge) liveReport(speaker string, o *openSegment, final bool) {
	if b.live.h == nil || !o.active {
		return
	}
	if speaker == SpeakerAssistant && !o.heard {
		return // never heard, never stored
	}
	text := strings.Join(strings.Fields(o.text.String()), " ")
	if text == "" {
		return
	}
	if o.liveIdx == 0 {
		start := b.ms(o.start)
		if start < b.live.lastStart {
			start = b.live.lastStart
		}
		b.live.lastStart = start
		b.live.next++
		o.liveIdx, o.liveStart = b.live.next, start
	} else if text == o.liveText && !final {
		return
	}
	o.liveText = text
	b.live.h.OnLiveSegment(LiveSegment{Index: o.liveIdx - 1, Speaker: speaker, StartMS: o.liveStart, Text: text, Final: final})
}

// Interrupted sentences (docs/receptionist.md "Live transcript").
//
// OpenAI's transcription of its own speech runs ahead of the audio, so the
// text of a sentence the caller cut short (a barge-in), that a pickup or a
// failure cut, or that was still playing when the call ended holds words
// the caller never heard. Such a segment ends in "…" in the live
// transcript and the stored one alike. Nothing is taken away (the live text
// only grows) and no word is added.

// cutMark ends an assistant segment whose audio was cut.
const cutMark = "…"

// cutBacklog: less unplayed audio than this is the tail of a sentence
// that was said, not a cut.
const cutBacklog = 120 * time.Millisecond

// markCut marks the assistant's open segment as cut when its audio is
// about to be dropped: some of it was heard, and audio was still queued or
// OpenAI was still sending the turn. Call it before the player's flush.
func (b *bridge) markCut() {
	o := &b.assistant
	if !o.active || !o.heard {
		return
	}
	if b.pl.backlog() < cutBacklog && !(b.inTurn && !b.genDone) {
		return
	}
	text := strings.TrimRightFunc(o.text.String(), unicode.IsSpace)
	if text == "" || strings.HasSuffix(text, cutMark) {
		return
	}
	if r, _ := utf8.DecodeLastRuneInString(text); unicode.IsLetter(r) || unicode.IsDigit(r) {
		text += cutMark // "Een heel lang verhaal over…"
	} else {
		text += " " + cutMark // "Goedemiddag, …"
	}
	o.text.Reset()
	o.text.WriteString(text)
}
