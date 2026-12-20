package receptionist

import (
	"context"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist/fakeline"
)

// liveRec is a Handler that also follows the live transcript and hands
// pickups to the bridge (LiveHandler, HandOverSource).
type liveRec struct {
	*recHandler
	handOvers chan HandOver

	lmu  sync.Mutex
	live []LiveSegment
}

func newLiveRec(h *recHandler) *liveRec {
	if h == nil {
		h = &recHandler{}
	}
	return &liveRec{recHandler: h, handOvers: make(chan HandOver, 1)}
}

func (l *liveRec) OnLiveSegment(s LiveSegment) {
	l.lmu.Lock()
	l.live = append(l.live, s)
	l.lmu.Unlock()
}

func (l *liveRec) HandOvers() <-chan HandOver { return l.handOvers }

func (l *liveRec) updates() []LiveSegment {
	l.lmu.Lock()
	defer l.lmu.Unlock()
	return append([]LiveSegment(nil), l.live...)
}

// latest is the last update of every index, in index order.
func (l *liveRec) latest() []LiveSegment {
	var out []LiveSegment
	for _, u := range l.updates() {
		if u.Index == len(out) {
			out = append(out, u)
		} else if u.Index < len(out) {
			out[u.Index] = u
		}
	}
	return out
}

// newLiveHarness is newHarness with a liveRec as the Handler.
func newLiveHarness(t *testing.T, call CallContext, lr *liveRec, cfgMod func(*Config)) *harness {
	t.Helper()
	fake := newFakeOpenAI(t)
	line := fakeline.New(fakeline.Options{})
	lsrv := httptest.NewServer(line)
	t.Cleanup(lsrv.Close)
	t.Cleanup(line.Hangup)
	cfg := Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()}
	// The OpenAI hand-over line, unless a test asks for the recorded one.
	cfg.OpenAIHandOverLine = true
	if cfgMod != nil {
		cfgMod(&cfg)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	sess, err := Prepare(ctx, cfg, call, lr)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	live := fake.next(t)
	media, err := DialMedia(ctx, lsrv.URL, line.ConnectionID())
	if err != nil {
		t.Fatalf("DialMedia: %v", err)
	}
	hs := &harness{fake: fake, live: live, line: line, h: lr.recHandler, sess: sess, out: make(chan Outcome, 1), start: time.Now()}
	go func() { hs.out <- sess.Run(ctx, media) }()
	return hs
}

func (lc *liveConn) inputText(t *testing.T, text string) {
	t.Helper()
	lc.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": text})
}

func (lc *liveConn) outputText(t *testing.T, text string) {
	t.Helper()
	lc.send(t, map[string]any{"type": "response.output_audio_transcript.delta", "delta": text})
}

func (lc *liveConn) turnComplete(t *testing.T) {
	t.Helper()
	lc.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
}

// checkLiveRules checks the live transcript's own rules on every update:
// dense indexes in first-report order, start_ms never going down from one
// index to the next and fixed per index, text that only grows while not
// final, nothing after final.
func checkLiveRules(t *testing.T, ups []LiveSegment) {
	t.Helper()
	var segs []LiveSegment
	for _, u := range ups {
		switch {
		case u.Index == len(segs):
			if u.Index > 0 && u.StartMS < segs[u.Index-1].StartMS {
				t.Errorf("index %d starts at %d, before index %d at %d", u.Index, u.StartMS, u.Index-1, segs[u.Index-1].StartMS)
			}
			segs = append(segs, u)
		case u.Index < len(segs):
			prev := segs[u.Index]
			if prev.Final {
				t.Errorf("index %d reported after it was final: %+v", u.Index, u)
			}
			if u.StartMS != prev.StartMS || u.Speaker != prev.Speaker {
				t.Errorf("index %d changed start or speaker: %+v → %+v", u.Index, prev, u)
			}
			if !strings.HasPrefix(u.Text, prev.Text) {
				t.Errorf("index %d text shrank: %q → %q", u.Index, prev.Text, u.Text)
			}
			if u.Text == prev.Text && u.Final == prev.Final {
				t.Errorf("index %d reported without a change: %+v", u.Index, u)
			}
			segs[u.Index] = u
		default:
			t.Errorf("index %d reported with only %d before it", u.Index, len(segs))
		}
		if u.Text == "" || strings.TrimSpace(u.Text) != u.Text {
			t.Errorf("index %d text %q", u.Index, u.Text)
		}
	}
}

// TestLiveTranscriptPartialsAndFinal: both sides are reported as the
// transcription comes in, with dense indexes, growing text and final
// once a segment ends; the final texts are the stored transcript's.
// Assistant text sent without audio is reported nowhere.
func TestLiveTranscriptPartialsAndFinal(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)

	// The greeting: text first, audio after (OpenAI sends both orders).
	hs.live.outputText(t, "Goedemiddag,")
	time.Sleep(100 * time.Millisecond)
	if n := len(lr.updates()); n != 0 {
		t.Fatalf("assistant text reported before any audio: %+v", lr.updates())
	}
	hs.live.speak(t, tone24(440, 400*time.Millisecond), " u spreekt met "+wantAssistantTitle+".", false)
	waitFor(t, time.Second, "the greeting", func() bool {
		l := lr.latest()
		return len(l) == 1 && l[0].Text == "Goedemiddag, u spreekt met "+wantAssistantTitle+"." && !l[0].Final
	})
	hs.live.turnComplete(t)
	waitFor(t, time.Second, "the greeting's end", func() bool { l := lr.latest(); return len(l) == 1 && l[0].Final })

	// The caller, in pieces.
	time.Sleep(300 * time.Millisecond)
	hs.line.Say(tone16(300, 600*time.Millisecond))
	time.Sleep(400 * time.Millisecond)
	hs.live.inputText(t, "Hallo, met")
	waitFor(t, time.Second, "the caller's first words", func() bool {
		l := lr.latest()
		return len(l) == 2 && l[1].Speaker == SpeakerRemote && l[1].Text == "Hallo, met" && !l[1].Final
	})
	hs.live.inputText(t, " Jan de Vries.")
	hs.live.inputText(t, "Het gaat over de offerte")
	waitFor(t, time.Second, "the caller's words", func() bool {
		l := lr.latest()
		return len(l) == 2 && l[1].Text == "Hallo, met Jan de Vries. Het gaat over de offerte"
	})
	// The assistant's reply ends the caller's segment.
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Dat geef ik door.", false)
	waitFor(t, time.Second, "the reply", func() bool {
		l := lr.latest()
		return len(l) == 3 && l[1].Final && l[2].Speaker == SpeakerAssistant && l[2].Text == "Dat geef ik door."
	})
	hs.live.turnComplete(t)

	// Text OpenAI sent without audio: never reported, never stored.
	time.Sleep(200 * time.Millisecond)
	hs.live.outputText(t, "Tot ziens!")
	hs.live.turnComplete(t)
	time.Sleep(200 * time.Millisecond)

	hs.line.Hangup()
	o := hs.outcome(t, 3*time.Second)
	ups := lr.updates()
	checkLiveRules(t, ups)
	final := lr.latest()
	if len(final) != len(o.Transcript) {
		t.Fatalf("live %+v, stored %+v", final, o.Transcript)
	}
	for i, s := range final {
		if !s.Final || s.Text != o.Transcript[i].Text || s.Speaker != o.Transcript[i].Speaker || s.StartMS != o.Transcript[i].StartMS {
			t.Errorf("live %d %+v, stored %+v", i, s, o.Transcript[i])
		}
		if strings.Contains(s.Text, "Tot ziens") {
			t.Errorf("unheard text reported: %+v", s)
		}
	}
	if len(ups) < 6 {
		t.Errorf("only %d updates: the partials are missing", len(ups))
	}
}

// TestLiveTranscriptBargeInEndsTheSegment: an interruption ends the
// assistant's segment at once; the caller's starts the next index.
func TestLiveTranscriptBargeInEndsTheSegment(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 3*time.Second), "Een heel lang verhaal over", false)
	time.Sleep(300 * time.Millisecond)
	hs.line.Say(tone16(300, 500*time.Millisecond))
	time.Sleep(200 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	hs.live.inputText(t, "Sorry, mag ik")
	waitFor(t, time.Second, "the barge-in", func() bool {
		l := lr.latest()
		return len(l) == 2 && l[0].Final && l[1].Speaker == SpeakerRemote && !l[1].Final
	})
	hs.line.Hangup()
	o := hs.outcome(t, 3*time.Second)
	checkLiveRules(t, lr.updates())
	if l := lr.latest(); len(l) != 2 || !l[1].Final || len(o.Transcript) != 2 || l[1].Text != o.Transcript[1].Text {
		t.Errorf("live %+v, stored %+v", l, o.Transcript)
	}
}

// TestLiveTranscriptWithoutLiveHandler: a Handler without OnLiveSegment
// works as before.
func TestLiveTranscriptWithoutLiveHandler(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Goedemiddag.", true)
	time.Sleep(200 * time.Millisecond)
	hs.line.Hangup()
	if o := hs.outcome(t, 3*time.Second); len(o.Transcript) != 1 {
		t.Errorf("transcript %+v", o.Transcript)
	}
}

// TestInterruptedSentenceIsMarked: a sentence the caller cut short by
// barging in ends in "…" in the live transcript and the stored one, with
// no word taken away or added; a sentence that was heard to its end
// before a late interruption is not marked.
func TestInterruptedSentenceIsMarked(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) { c.RoomToneDBFS = RoomToneOff })
	hs.live.expect(t, "message", 2*time.Second)

	// Heard to its end: all audio sent and played before the interruption.
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Goedemiddag.", false)
	hs.live.send(t, map[string]any{"type": "response.output_audio.done"})
	time.Sleep(600 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	waitFor(t, time.Second, "the greeting's end", func() bool { l := lr.latest(); return len(l) == 1 && l[0].Final })

	// Cut short: three seconds of speech, the caller barges in after 0.5 s.
	hs.live.speak(t, tone24(440, 3*time.Second), "Ik kan een bericht voor hem aannemen, als u", false)
	time.Sleep(500 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	waitFor(t, time.Second, "the cut sentence's end", func() bool { l := lr.latest(); return len(l) == 2 && l[1].Final })

	// Still playing when the caller hangs up.
	hs.live.speak(t, tone24(440, 3*time.Second), "Dan geef ik het door.", false)
	time.Sleep(400 * time.Millisecond)
	hs.line.Hangup()
	o := hs.outcome(t, 3*time.Second)

	checkLiveRules(t, lr.updates())
	want := []string{"Goedemiddag.", "Ik kan een bericht voor hem aannemen, als u…", "Dan geef ik het door. …"}
	final := lr.latest()
	if len(final) != len(want) || len(o.Transcript) != len(want) {
		t.Fatalf("live %+v, stored %+v", final, o.Transcript)
	}
	for i, w := range want {
		if final[i].Text != w || o.Transcript[i].Text != w || !final[i].Final {
			t.Errorf("segment %d: live %q, stored %q, want %q", i, final[i].Text, o.Transcript[i].Text, w)
		}
	}
}

// Realtime can send response.done long before playback ends.
func TestBargeInAfterResponseDone(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 3*time.Second), "Waarmee kan ik u helpen?", true)
	time.Sleep(350 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started", "item_id": "caller1"})
	waitFor(t, time.Second, "interrupted greeting", func() bool {
		l := lr.latest()
		return len(l) == 1 && l[0].Final && strings.HasSuffix(l[0].Text, cutMark)
	})
	hs.line.Hangup()
	o := hs.outcome(t, 3*time.Second)
	checkLiveRules(t, lr.updates())
	if len(o.Transcript) != 1 || o.Transcript[0].Text != lr.latest()[0].Text || o.Transcript[0].EndMS > 1500 {
		t.Fatalf("interrupted greeting: %+v", o.Transcript)
	}
}
