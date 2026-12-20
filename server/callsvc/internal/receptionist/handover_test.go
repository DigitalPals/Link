package receptionist

import (
	"context"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// pickup is one hand-over as the engine makes it.
type pickup struct {
	result chan bool
	said   chan struct{}
	saidN  atomic.Int32
}

func (lr *liveRec) pickUp(t *testing.T) *pickup {
	t.Helper()
	p := &pickup{result: make(chan bool, 1), said: make(chan struct{})}
	h := HandOver{Result: p.result, Said: func() {
		if p.saidN.Add(1) == 1 {
			close(p.said)
		}
	}}
	select {
	case lr.handOvers <- h:
	case <-time.After(time.Second):
		t.Fatal("the bridge took no hand-over")
	}
	return p
}

func (p *pickup) waitSaid(t *testing.T, within time.Duration) time.Time {
	t.Helper()
	select {
	case <-p.said:
		return time.Now()
	case <-time.After(within):
		t.Fatal("the hand-over line was never done")
		return time.Time{}
	}
}

// expectText waits for a message turn containing want.
func (lc *liveConn) expectText(t *testing.T, want string, within time.Duration) {
	t.Helper()
	deadline := time.Now().Add(within)
	for time.Now().Before(deadline) {
		cc := lc.expect(t, "message", time.Until(deadline))
		if strings.Contains(userText(cc), want) {
			return
		}
	}
	t.Fatalf("no cue with %q", want)
}

// noMessage checks that the bridge sends OpenAI nothing but audio for d.
func (lc *liveConn) noMessage(t *testing.T, d time.Duration) {
	t.Helper()
	select {
	case m := <-lc.msgs:
		t.Fatalf("unexpected message to OpenAI: %v", m)
	case <-time.After(d):
	}
}

// TestHandOverSaysTheLineThenRings: a pickup makes the assistant say one
// line, which plays to its end; then the caller hears the ringing tone,
// OpenAI hears nothing more, and the phone's connection ends Run with
// put_through (the engine owns the call: no HANGUP).
func TestHandOverSaysTheLineThenRings(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Goedemiddag.", true)
	time.Sleep(500 * time.Millisecond)

	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	time.Sleep(100 * time.Millisecond) // a frame read just before the hold may still go
	before := len(hs.live.callerAudio())
	hs.line.Say(tone16(300, 400*time.Millisecond))
	// The line: 1.2 s, in chunks; then more chatter that must not play.
	lineSent := time.Now()
	hs.live.speak(t, tone24(500, 1200*time.Millisecond), handOverLine, true)
	saidAt := p.waitSaid(t, 4*time.Second)
	if d := saidAt.Sub(lineSent); d < 1100*time.Millisecond {
		t.Errorf("the line was done after %v; it lasts 1.2 s", d)
	}
	hs.live.speak(t, tone24(700, 500*time.Millisecond), "Nog iets?", true)
	time.Sleep(1300 * time.Millisecond) // the tone's first second
	if after := len(hs.live.callerAudio()); after != before {
		t.Errorf("caller audio went to OpenAI during the hand-over (%d → %d bytes)", before, after)
	}
	heard := hs.line.Heard()
	tail := samples(heard[len(heard)-50*640:]) // the last second
	if amplitude(tail, 425, 16000) < 300 {
		t.Error("no ringing tone after the line")
	}
	if amplitude(tail, 700, 16000) > 100 {
		t.Error("the assistant spoke after its line")
	}
	p.result <- true
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultPutThrough || o.EndReason != EndPutThrough {
		t.Fatalf("outcome %s/%s", o.Result, o.EndReason)
	}
	if contains(hs.line.Commands(), "HANGUP") {
		t.Error("HANGUP sent on a pickup; the engine owns the call")
	}
	for _, s := range o.Transcript {
		if strings.Contains(s.Text, "Nog iets") {
			t.Errorf("unheard text stored: %+v", s)
		}
	}
	if !strings.Contains(o.Transcript[len(o.Transcript)-1].Text, "verbind u door") {
		t.Errorf("the line isn't in the transcript: %+v", o.Transcript)
	}
}

// TestHandOverFailsAssistantCarriesOn: the phone doesn't connect: the
// tone stops, OpenAI hears the caller again and learns that pickup failed.
func TestHandOverFailsAssistantCarriesOn(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.speak(t, tone24(500, 400*time.Millisecond), "Momentje.", true)
	p.waitSaid(t, 3*time.Second)
	p.result <- false
	hs.live.expectText(t, cueHandOverFailed, time.Second)
	before := len(hs.live.callerAudio())
	hs.line.Say(tone16(300, 300*time.Millisecond))
	waitFor(t, 2*time.Second, "caller audio to OpenAI again", func() bool { return len(hs.live.callerAudio()) > before })
	time.Sleep(1200 * time.Millisecond)
	heard := hs.line.Heard()
	if amplitude(samples(heard[len(heard)-50*640:]), 425, 16000) > 100 {
		t.Error("the ringing tone goes on after the failed hand-over")
	}
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.turnComplete(t)
	if o := hs.outcome(t, 3*time.Second); o.EndReason != EndCall || o.Result != ResultNoMessage {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

// TestHandOverFailsWhileTheLinePlays: the phone leg fails while the line is
// still being said: the line plays to its end, no ringing tone follows,
// and only then is the assistant told to carry on.
func TestHandOverFailsWhileTheLinePlays(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	f0, _ := hs.line.Received()
	hs.live.speak(t, tone24(500, 1200*time.Millisecond), handOverLine, false)
	time.Sleep(200 * time.Millisecond)
	p.result <- false
	hs.live.noMessage(t, 400*time.Millisecond) // the line goes on
	hs.live.turnComplete(t)
	hs.live.expectText(t, cueHandOverFailed, 3*time.Second)
	if f, _ := hs.line.Received(); f-f0 < 57 {
		t.Errorf("%d frames of the 60-frame line reached the line", f-f0)
	}
	select {
	case <-p.said:
	default:
		t.Error("the engine was never told the line is done")
	}
	time.Sleep(600 * time.Millisecond)
	heard := hs.line.Heard()
	if amplitude(samples(heard[len(heard)-25*640:]), 425, 16000) > 100 {
		t.Error("the ringing tone played after the failed hand-over")
	}
	before := len(hs.live.callerAudio())
	hs.line.Say(tone16(300, 300*time.Millisecond))
	waitFor(t, 2*time.Second, "caller audio to OpenAI again", func() bool { return len(hs.live.callerAudio()) > before })
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.turnComplete(t)
	if o := hs.outcome(t, 3*time.Second); o.EndReason != EndCall {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

// TestHandOverAfterTheCurrentSentence: a pickup while the assistant talks
// lets that turn end before the line (or OpenAI interrupts it itself); the
// line is then said in full.
func TestHandOverAfterTheCurrentSentence(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 1500*time.Millisecond), "Ik noteer even uw nummer.", false)
	time.Sleep(200 * time.Millisecond)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.turnComplete(t) // the old turn ends
	select {
	case <-p.said:
		t.Fatal("done before the line")
	case <-time.After(300 * time.Millisecond):
	}
	hs.live.speak(t, tone24(500, 800*time.Millisecond), "Momentje, ik verbind u door.", true)
	p.waitSaid(t, 4*time.Second)
	if frames, _ := hs.line.Received(); frames < 110 {
		t.Errorf("%d frames reached the line; the sentence and the line are 115", frames)
	}
	p.result <- true
	if o := hs.outcome(t, 3*time.Second); o.Result != ResultPutThrough {
		t.Fatalf("outcome %s", o.Result)
	}
}

// TestHandOverWithoutALine: OpenAI says nothing: after the wait the tone
// plays and the engine may connect the phone. A line too long is cut.
func TestHandOverWithoutALine(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) {
		c.handOverLineWait = 400 * time.Millisecond
		c.handOverLineMax = 1500 * time.Millisecond
	})
	hs.live.expect(t, "message", 2*time.Second)
	start := time.Now()
	p := lr.pickUp(t)
	if d := p.waitSaid(t, 2*time.Second).Sub(start); d < 350*time.Millisecond || d > 900*time.Millisecond {
		t.Errorf("done after %v without a line, want ~0.4 s", d)
	}
	p.result <- false
	hs.live.expectText(t, cueHandOverFailed, time.Second)

	// A second pickup; this line goes on and on.
	start = time.Now()
	p2 := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.speak(t, tone24(500, 5*time.Second), "Momentje, en dan nog dit en dat en", false)
	if d := p2.waitSaid(t, 3*time.Second).Sub(start); d < 1400*time.Millisecond || d > 2*time.Second {
		t.Errorf("a long line cut after %v, want 1.5 s", d)
	}
	waitFor(t, time.Second, "FLUSH_MEDIA", func() bool { return contains(hs.line.Commands(), "FLUSH_MEDIA") })
	p2.result <- true
	if o := hs.outcome(t, 3*time.Second); o.Result != ResultPutThrough {
		t.Fatalf("outcome %s", o.Result)
	}
}

// TestHandOverRacesPutThrough: a pickup that wins against the assistant's
// own put_through (the engine refuses to ring: PutThrough false) keeps the
// tone and answers the tool only when the pickup fails. A successful
// pickup sends no answer back.
func TestHandOverRacesPutThrough(t *testing.T) {
	for _, connected := range []bool{false, true} {
		t.Run(map[bool]string{false: "fails", true: "connects"}[connected], func(t *testing.T) {
			checkLeaks(t)
			ring := make(chan struct{})
			lr := newLiveRec(&recHandler{putThrough: func(ctx context.Context) bool {
				<-ring
				return false // the engine refuses: a phone is picking up
			}})
			hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
			hs.live.expect(t, "message", 2*time.Second)
			hs.live.speak(t, tone24(440, 200*time.Millisecond), "Ik probeer u door te verbinden.", true)
			hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
			time.Sleep(300 * time.Millisecond)
			p := lr.pickUp(t)
			close(ring)
			p.waitSaid(t, time.Second) // no line: the tone plays already
			hs.live.noMessage(t, 400*time.Millisecond)
			if !connected {
				p.result <- false
				tr := hs.live.expect(t, "function_call_output", time.Second)
				fr := tr
				if fr["call_id"] != "p1" || fr["response"].(map[string]any)["answered"] != false {
					t.Fatalf("tool response %v", fr)
				}
				hs.line.Hangup()
				if o := hs.outcome(t, 3*time.Second); o.Result == ResultPutThrough {
					t.Fatalf("outcome %s", o.Result)
				}
				return
			}
			p.result <- true
			if o := hs.outcome(t, 3*time.Second); o.Result != ResultPutThrough {
				t.Fatalf("outcome %s", o.Result)
			}
		})
	}
}

// TestHandOverDefersPutThroughAndEndCall: put_through and end_call that
// OpenAI sends during pickup neither ring nor hang up; put_through
// is answered once the hand-over failed.
func TestHandOverDefersPutThroughAndEndCall(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	hs.live.toolCall(t, "e1", "end_call", nil)
	tr := hs.live.expect(t, "function_call_output", time.Second)
	if fr := tr; fr["call_id"] != "e1" || hs.live.responses.Load() != 2 {
		t.Fatalf("tool response %v", fr)
	}
	hs.live.speak(t, tone24(500, 300*time.Millisecond), "Momentje.", true)
	p.waitSaid(t, 3*time.Second)
	time.Sleep(300 * time.Millisecond)
	if contains(hs.line.Commands(), "HANGUP") {
		t.Fatal("end_call hung up during pickup")
	}
	p.result <- false
	tr = hs.live.expect(t, "function_call_output", time.Second)
	fr := tr
	if resp := fr["response"].(map[string]any); fr["call_id"] != "p1" || resp["answered"] != false || !strings.Contains(resp["instruction"].(string), "bericht") {
		t.Fatalf("tool response %v", fr)
	}
	lr.mu.Lock()
	rang := len(lr.screenings)
	lr.mu.Unlock()
	if rang != 0 {
		t.Errorf("PutThrough called %d times during a hand-over", rang)
	}
	hs.line.Hangup()
	hs.outcome(t, 3*time.Second)
}

// TestHandOverHoldsTheLimitsAndSilence: during a hand-over neither the
// silence rules nor the time limit end the call; a hand-over that fails
// past the limit gets a goodbye before the limit ends it.
func TestHandOverHoldsTheLimitsAndSilence(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) {
		c.MaxDuration = 1500 * time.Millisecond
		c.WrapUpBefore = 200 * time.Millisecond
		c.SilenceAfter = 300 * time.Millisecond
		c.EndGrace = 600 * time.Millisecond
		c.handOverLineWait = 200 * time.Millisecond
	})
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	p.waitSaid(t, time.Second)
	hs.live.noMessage(t, 1500*time.Millisecond) // no silence cue, no wrap-up
	select {
	case o := <-hs.out:
		t.Fatalf("Run ended during the hand-over: %s", o.EndReason)
	default:
	}
	p.result <- false
	hs.live.expectText(t, "neem één keer afscheid", time.Second)
	o := hs.outcome(t, 2*time.Second)
	if o.EndReason != EndTimeLimit {
		t.Errorf("reason %s", o.EndReason)
	}
	if d := time.Duration(o.DurationMS) * time.Millisecond; d < 2200*time.Millisecond {
		t.Errorf("ended %v after the answer; the goodbye gets 0.6 s after a hand-over that failed at ~1.8 s", d)
	}
}

// TestHandOverCallerLeaves: the caller hangs up while the phone joins:
// the engine says not connected, and Run ends caller_left.
func TestHandOverCallerLeaves(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.line.Hangup()
	time.Sleep(200 * time.Millisecond)
	p.result <- false
	if o := hs.outcome(t, 3*time.Second); o.EndReason != EndCallerLeft || o.Result != ResultNoMessage {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
	if p.saidN.Load() != 1 {
		t.Errorf("Said called %d times, want once", p.saidN.Load())
	}
}

// TestHandOverPhoneConnectsAsTheMediaGoes: the engine hangs up the media
// leg right after the phone connects; the result decides, not the hang-up.
func TestHandOverPhoneConnectsAsTheMediaGoes(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) { c.handOverLineWait = 100 * time.Millisecond })
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	p.waitSaid(t, time.Second)
	hs.line.Hangup()
	time.Sleep(100 * time.Millisecond)
	p.result <- true
	if o := hs.outcome(t, 3*time.Second); o.EndReason != EndPutThrough || o.Result != ResultPutThrough {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

// TestHandOverOpenAIDrops: OpenAI goes away while the phone joins. A
// successful pickup still ends with put_through, a failure with ai_failed.
func TestHandOverOpenAIDrops(t *testing.T) {
	for _, connected := range []bool{true, false} {
		t.Run(map[bool]string{false: "fails", true: "connects"}[connected], func(t *testing.T) {
			checkLeaks(t)
			lr := newLiveRec(nil)
			hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) { c.handOverLineWait = 100 * time.Millisecond })
			hs.live.expect(t, "message", 2*time.Second)
			p := lr.pickUp(t)
			p.waitSaid(t, time.Second)
			_ = hs.live.c.CloseWith(1011, "internal error")
			time.Sleep(300 * time.Millisecond)
			select {
			case o := <-hs.out:
				t.Fatalf("Run ended during the hand-over: %s", o.EndReason)
			default:
			}
			p.result <- connected
			o := hs.outcome(t, 3*time.Second)
			want := EndAIFailed
			if connected {
				want = EndPutThrough
			}
			if o.EndReason != want {
				t.Errorf("reason %s, want %s", o.EndReason, want)
			}
		})
	}
}

// TestHandOverRetryAnswersTheDeferredPutThrough: OpenAI's blocking
// put_through comes during pickup; that pickup fails while its line
// plays, a second one replaces it and fails too. OpenAI gets its tool
// response exactly once, from the second hand-over: never a plain cue that
// leaves the call waiting for it.
func TestHandOverRetryAnswersTheDeferredPutThrough(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) {
		c.handOverLineMax = 1500 * time.Millisecond
		c.handOverLineWait = 200 * time.Millisecond
	})
	hs.live.expect(t, "message", time.Second)
	p1 := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.speak(t, tone24(500, 800*time.Millisecond), "Momentje.", false)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	// end_call's quiet answer: the bridge has the line's audio and the
	// put_through it held back.
	hs.live.toolCall(t, "e1", "end_call", nil)
	if tr := hs.live.expect(t, "function_call_output", time.Second); tr["call_id"] != "e1" {
		t.Fatalf("tool response %v", tr)
	}
	p1.result <- false // while the line plays: it finishes first
	time.Sleep(100 * time.Millisecond)
	p2 := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.turnComplete(t)
	p2.waitSaid(t, 2*time.Second)
	p2.result <- false
	tr := hs.live.expect(t, "function_call_output", time.Second)
	fr := tr
	if resp := fr["response"].(map[string]any); fr["call_id"] != "p1" || resp["answered"] != false {
		t.Fatalf("tool response %v", fr)
	}
	select {
	case m := <-hs.live.msgs:
		if _, ok := m["function_call_output"]; ok {
			t.Errorf("put_through answered twice: %v", m)
		}
	case <-time.After(300 * time.Millisecond):
	}
	hs.line.Hangup()
	hs.outcome(t, 2*time.Second)
}

// TestHandOverLineCapFlushesOnce: a line still playing at the hand-over's
// cap is cut with one FLUSH_MEDIA.
func TestHandOverLineCapFlushesOnce(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) {
		c.handOverLineMax = 250 * time.Millisecond
		c.handOverLineWait = 200 * time.Millisecond
		c.RoomToneDBFS = RoomToneOff
	})
	hs.live.expect(t, "message", time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.speak(t, tone24(500, 800*time.Millisecond), "Momentje.", false)
	p.waitSaid(t, time.Second)
	time.Sleep(100 * time.Millisecond)
	n := 0
	for _, c := range hs.line.Commands() {
		if c == "FLUSH_MEDIA" {
			n++
		}
	}
	if n != 1 {
		t.Errorf("%d FLUSH_MEDIA at the cap: %v", n, hs.line.Commands())
	}
	p.result <- true
	hs.outcome(t, time.Second)
}
