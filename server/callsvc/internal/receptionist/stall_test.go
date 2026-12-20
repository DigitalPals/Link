package receptionist

import (
	"context"
	"encoding/binary"
	"strings"
	"sync"
	"testing"
	"time"
)

// traceCounter counts Config.Trace events.
type traceCounter struct {
	mu sync.Mutex
	n  map[string]int
}

func (c *traceCounter) trace(ev string) {
	c.mu.Lock()
	if c.n == nil {
		c.n = map[string]int{}
	}
	c.n[ev]++
	c.mu.Unlock()
}

func (c *traceCounter) count(ev string) int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.n[ev]
}

// stallConfig: a stalled reply is noticed after 400 ms, OpenAI's pings
// answered every 50 ms, and no silence cue unless a test sets one.
func stallConfig(tc *traceCounter, mod func(*Config)) func(*Config) {
	return func(c *Config) {
		vmConfig(c)
		c.StallAfter = 400 * time.Millisecond
		c.KeepAlive = 50 * time.Millisecond
		c.DeadAfter = 3 * time.Second
		c.SilenceAfter = time.Minute
		c.Trace = tc.trace
		if mod != nil {
			mod(c)
		}
	}
}

// TestOpenAISilentFromTheStartGoesToVoicemail: OpenAI accepts the setup and
// answers pings, but never greets: the caller gets the apology and the
// voicemail instead of dead air.
func TestOpenAISilentFromTheStartGoesToVoicemail(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, nil))
	hs.live.expect(t, "message", 2*time.Second)
	o := hs.outcome(t, 4*time.Second)
	if o.EndReason != EndAIFailed || o.Fallback != FallbackVoicemail || !strings.Contains(o.Error, "no reply") {
		t.Fatalf("outcome %s fallback %q %q", o.EndReason, o.Fallback, o.Error)
	}
	if o.LiveDuration < 400*time.Millisecond || o.LiveDuration > 1200*time.Millisecond {
		t.Errorf("gave up after %v, want about 400 ms", o.LiveDuration)
	}
	if tc.count("stalled") != 1 || v.readyN.Load() != 1 {
		t.Errorf("stalled traced %d times, VoicemailReady called %d times", tc.count("stalled"), v.readyN.Load())
	}
}

// TestOpenAISilentAfterTheSilenceCue: the silence cue gets no answer: the
// call goes to the voicemail before a second cue goes to the stalled
// session.
func TestOpenAISilentAfterTheSilenceCue(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, func(c *Config) {
		c.SilenceAfter = 600 * time.Millisecond
	}))
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag.", true)
	if cc := hs.live.expect(t, "message", 2*time.Second); !strings.Contains(userText(cc), "nog is") {
		t.Fatalf("first cue %q", userText(cc))
	}
	o := hs.outcome(t, 4*time.Second)
	if o.EndReason != EndAIFailed || o.Fallback != FallbackVoicemail || !strings.Contains(o.Error, "no reply") {
		t.Fatalf("outcome %s fallback %q %q", o.EndReason, o.Fallback, o.Error)
	}
	for {
		select {
		case m := <-hs.live.msgs:
			if cc, ok := m["message"].(map[string]any); ok {
				t.Errorf("another cue to the stalled session: %q", userText(cc))
			}
			continue
		default:
		}
		break
	}
}

// TestStallWaitsForTheCaller: an owed reply doesn't stall while the caller
// talks (a long sentence after the greeting) or while the assistant's own
// audio plays; a reply that comes once the caller stops settles it, and
// the quiet after that is a pause, not a stall.
func TestStallWaitsForTheCaller(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, stallConfig(tc, nil))
	hs.live.expect(t, "message", 2*time.Second)
	// The caller talks over a greeting that is late.
	hs.line.Say(speechLike(-25, 1500*time.Millisecond))
	time.Sleep(1600 * time.Millisecond)
	hs.live.speak(t, tone24(440, 1500*time.Millisecond), "Goedemiddag, waarmee kan ik u helpen?", true)
	time.Sleep(2500 * time.Millisecond) // a pause: nothing is owed
	select {
	case o := <-hs.out:
		t.Fatalf("ended %s (%q) while the caller talked, the assistant spoke or both paused", o.EndReason, o.Error)
	default:
	}
	hs.line.Hangup()
	if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 {
		t.Errorf("outcome %s, %d stalls", o.EndReason, tc.count("stalled"))
	}
}

// TestStallHoldsOffForThePutThrough: the phones ring for longer than a
// stall. A reply is owed only afterwards, and comes.
func TestStallHoldsOffForThePutThrough(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	h := &recHandler{putThrough: func(ctx context.Context) bool {
		time.Sleep(time.Second)
		return false
	}}
	hs := newHarness(t, CallContext{Time: afternoon()}, h, stallConfig(tc, nil))
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Momentje.", false)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	hs.live.expect(t, "function_call_output", 3*time.Second)
	time.Sleep(200 * time.Millisecond)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Niemand neemt op.", true)
	time.Sleep(700 * time.Millisecond)
	hs.line.Hangup()
	if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 {
		t.Errorf("outcome %s (%q), %d stalls", o.EndReason, o.Error, tc.count("stalled"))
	}
}

// TestStallAfterPutThroughNotAnswered: OpenAI says nothing after a transfer
// fails. The caller gets the voicemail.
func TestStallAfterPutThroughNotAnswered(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{putThrough: func(ctx context.Context) bool { return false }}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, nil))
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Momentje.", false)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	hs.live.expect(t, "function_call_output", 2*time.Second)
	o := hs.outcome(t, 4*time.Second)
	if o.EndReason != EndAIFailed || o.Fallback != FallbackVoicemail || tc.count("stalled") != 1 {
		t.Errorf("outcome %s fallback %q, %d stalls", o.EndReason, o.Fallback, tc.count("stalled"))
	}
}

// TestStallHoldsOffForAPickup: a pickup whose join takes longer than a
// stall doesn't end the call; when it fails, the reply owed after it is
// answered.
func TestStallHoldsOffForAPickup(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, stallConfig(tc, func(c *Config) {
		c.clips = map[Clip][]byte{ClipHandOver: tone16(900, 300*time.Millisecond)}
		c.OpenAIHandOverLine = false
		c.Voice = DefaultVoice
	}))
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag.", true)
	result := make(chan bool, 1)
	lr.handOvers <- HandOver{Result: result, Said: func() {}}
	time.Sleep(1200 * time.Millisecond) // the phone joins slowly
	result <- false
	time.Sleep(200 * time.Millisecond)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Doorverbinden lukt toch niet.", true)
	time.Sleep(700 * time.Millisecond)
	hs.line.Hangup()
	if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 {
		t.Errorf("outcome %s (%q), %d stalls", o.EndReason, o.Error, tc.count("stalled"))
	}
}

// TestStallThroughSteadyBackground: a steady background on the caller's
// line doesn't hold off the stall, as a caller's speech would.
func TestStallThroughSteadyBackground(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, func(c *Config) {
		c.StallAfter = 1500 * time.Millisecond
	}))
	hs.line.Say(steadyNoise(-34, 8*sec, 7))
	hs.live.expect(t, "message", 2*time.Second)
	o := hs.outcome(t, 6*time.Second)
	if o.EndReason != EndAIFailed || tc.count("stalled") != 1 {
		t.Fatalf("outcome %s, %d stalls", o.EndReason, tc.count("stalled"))
	}
	if o.LiveDuration > 3*time.Second {
		t.Errorf("the background held the stall off for %v", o.LiveDuration)
	}
}

// greet plays OpenAI's greeting and waits until the caller heard it and
// its echo window passed.
func greet(t *testing.T, hs *harness) {
	t.Helper()
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Goedemiddag, waarmee kan ik u helpen?", true)
	waitFor(t, 3*time.Second, "the greeting heard", func() bool {
		quiet, heard := hs.line.AssistantQuietFor()
		return heard && quiet > turnEchoGuard+100*time.Millisecond
	})
}

// say plays the caller's audio and returns once it was all sent.
func say(t *testing.T, hs *harness, pcm []byte) time.Time {
	t.Helper()
	hs.line.Say(pcm)
	waitFor(t, clipDuration(pcm)+2*time.Second, "the caller's audio", func() bool { return !hs.line.CallerBusy() })
	return time.Now()
}

// noOutcome fails when Run ends within d.
func noOutcome(t *testing.T, hs *harness, d time.Duration, why string) {
	t.Helper()
	select {
	case o := <-hs.out:
		t.Fatalf("Run ended %s (%q) %s", o.EndReason, o.Error, why)
	case <-time.After(d):
	}
}

// noCue fails when the bridge sent OpenAI a cue (any message).
func noCue(t *testing.T, hs *harness) {
	t.Helper()
	for {
		select {
		case m := <-hs.live.msgs:
			if cc, ok := m["message"].(map[string]any); ok {
				t.Errorf("a cue went to OpenAI: %q", userText(cc))
			}
			continue
		default:
		}
		return
	}
}

// TestStallAfterTheCallersTurn: OpenAI greeted, the caller says why they
// call, and OpenAI (still answering every ping) says nothing. The stall
// comes StallAfter after the caller stopped, before the silence cue would
// have been sent: the caller hears the apology instead of the silence, a
// cue and StallAfter again.
func TestStallAfterTheCallersTurn(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, func(c *Config) {
		c.StallAfter = time.Second
		c.SilenceAfter = 2500 * time.Millisecond
	}))
	greet(t, hs)
	stopped := say(t, hs, speechLike(-25, 1500*time.Millisecond))
	o := hs.outcome(t, 6*time.Second)
	if o.EndReason != EndAIFailed || o.Fallback != FallbackVoicemail || !strings.Contains(o.Error, "no reply") {
		t.Fatalf("outcome %s fallback %q %q", o.EndReason, o.Fallback, o.Error)
	}
	if after := hs.start.Add(o.LiveDuration).Sub(stopped); after < 800*time.Millisecond || after > 1500*time.Millisecond {
		t.Errorf("the stall came %v after the caller stopped, want StallAfter (1 s)", after)
	}
	noCue(t, hs)
	if tc.count("turn_owed") != 1 || tc.count("stalled") != 1 {
		t.Errorf("%d turns owed, %d stalls", tc.count("turn_owed"), tc.count("stalled"))
	}
}

// A low hum between syllables can hide their rise and fall in the raw
// signal, even though the speech detector clearly hears the caller.
func TestStallAfterCallerTurnWithHum(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	hs := newHarness(t, CallContext{Time: afternoon()}, &recHandler{}, stallConfig(tc, func(c *Config) {
		c.StallAfter = time.Second
		c.SilenceAfter = 4 * time.Second
	}))
	greet(t, hs)
	voice := speechLike(-30, 1800*time.Millisecond)
	hum := steadySine(50, -27, time.Second+1800*time.Millisecond)
	// Give the detector a second to learn the hum before the caller speaks.
	mix := hum[len(hum)-len(voice):]
	for i := 0; i < len(voice); i += 2 {
		binary.LittleEndian.PutUint16(mix[i:], binary.LittleEndian.Uint16(mix[i:])+binary.LittleEndian.Uint16(voice[i:]))
	}
	stopped := say(t, hs, hum)
	o := hs.outcome(t, 7*time.Second)
	if o.EndReason != EndAIFailed || tc.count("turn_owed") != 1 || tc.count("stalled") != 1 {
		t.Errorf("outcome %s, %d turns owed, %d stalls", o.EndReason, tc.count("turn_owed"), tc.count("stalled"))
	}
	if after := hs.start.Add(o.LiveDuration).Sub(stopped); after < 700*time.Millisecond || after > 1500*time.Millisecond {
		t.Errorf("stall came %v after speech, want about one second", after)
	}
	noCue(t, hs)
}

// TestStallAfterABargeIn: the caller talks over the assistant, OpenAI
// stops (interrupted) and then says nothing: what the caller said once the
// assistant's audio stopped is a turn.
func TestStallAfterABargeIn(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, stallConfig(tc, func(c *Config) {
		c.StallAfter = 800 * time.Millisecond
	}))
	greet(t, hs)
	hs.live.speak(t, tone24(440, 2*time.Second), "Ik kan een bericht aannemen, of", false)
	time.Sleep(500 * time.Millisecond)
	hs.line.Say(speechLike(-25, 3500*time.Millisecond))
	time.Sleep(300 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	waitFor(t, 6*time.Second, "the caller's audio", func() bool { return !hs.line.CallerBusy() })
	stopped := time.Now()
	o := hs.outcome(t, 5*time.Second)
	if o.EndReason != EndAIFailed || !strings.Contains(o.Error, "no reply") {
		t.Fatalf("outcome %s %q", o.EndReason, o.Error)
	}
	if after := hs.start.Add(o.LiveDuration).Sub(stopped); after < 600*time.Millisecond || after > 1300*time.Millisecond {
		t.Errorf("the stall came %v after the caller stopped, want StallAfter (0.8 s)", after)
	}
	if tc.count("turn_owed") != 1 || tc.count("stalled") != 1 {
		t.Errorf("%d turns owed, %d stalls", tc.count("turn_owed"), tc.count("stalled"))
	}
}

// TestCallerTurnAnswered: a long turn with a pause shorter than StallAfter
// in it isn't cut off; OpenAI's reply once the caller stops settles it,
// and the quiet after that (nothing owed) is no stall. Saving a message
// answers the caller and requests a spoken confirmation from OpenAI.
func TestCallerTurnAnswered(t *testing.T) {
	checkLeaks(t)
	tc := &traceCounter{}
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, stallConfig(tc, func(c *Config) {
		c.StallAfter = time.Second
	}))
	greet(t, hs)
	// With the quiet ends of the syllables around it, the pause lasts about
	// 0.65 s.
	say(t, hs, concat(speechLike(-25, 2*time.Second), make([]byte, 2*int(0.45*LineRate)), speechLike(-25, 1500*time.Millisecond)))
	time.Sleep(300 * time.Millisecond)
	hs.live.speak(t, tone24(440, 400*time.Millisecond), "Dat noteer ik.", true)
	noOutcome(t, hs, 1500*time.Millisecond, "while the caller talked, the assistant answered and both paused")
	waitFor(t, 3*time.Second, "the reply heard", func() bool {
		quiet, _ := hs.line.AssistantQuietFor()
		return quiet > turnEchoGuard+100*time.Millisecond
	})
	say(t, hs, speechLike(-25, 1500*time.Millisecond))
	time.Sleep(200 * time.Millisecond)
	hs.live.toolCall(t, "m1", "take_message", map[string]any{"caller_name": "Jan", "reason": "Factuur"})
	hs.live.expect(t, "function_call_output", 2*time.Second)
	waitFor(t, time.Second, "the confirmation request", func() bool { return hs.live.responses.Load() == 2 })
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Ik geef het door.", true)
	noOutcome(t, hs, 1200*time.Millisecond, "after the tool call and its spoken confirmation")
	hs.line.Hangup()
	if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 {
		t.Errorf("outcome %s (%q), %d stalls", o.EndReason, o.Error, tc.count("stalled"))
	}
	if tc.count("turn_owed") != 2 {
		t.Errorf("%d turns owed, want both of the caller's", tc.count("turn_owed"))
	}
}

// TestNoTurnWithoutClearSpeech: after the greeting, what isn't a clear
// turn owes no reply, so OpenAI's silence after it is no stall (the
// silence rules handle it): plain quiet, a steady background starting,
// a few bangs, a held vowel, the assistant's own audio coming back on the
// caller's line, and a turn while the setup lets OpenAI stay silent.
func TestNoTurnWithoutClearSpeech(t *testing.T) {
	for _, tc := range []struct {
		name  string
		mod   func(*Config)
		play  func(t *testing.T, hs *harness)
		quiet time.Duration
	}{
		{name: "quiet", play: func(t *testing.T, hs *harness) {}},
		{name: "steady background", play: func(t *testing.T, hs *harness) {
			say(t, hs, steadyNoise(-34, 3*time.Second, 7))
		}},
		{name: "bangs", play: func(t *testing.T, hs *harness) {
			var pcm []byte
			for range 4 {
				pcm = concat(pcm, steadyNoise(-20, 80*time.Millisecond, 3), make([]byte, 2*int(0.25*LineRate)))
			}
			say(t, hs, pcm)
		}},
		{name: "held vowel", play: func(t *testing.T, hs *harness) {
			say(t, hs, vowel(-25, 1500*time.Millisecond))
		}},
		{name: "echo", play: func(t *testing.T, hs *harness) {
			// The caller's line carries the assistant's speech back,
			// ending within the echo window after it.
			hs.live.speak(t, tone24(440, time.Second), "Waarmee kan ik u helpen?", true)
			say(t, hs, speechLike(-30, 1200*time.Millisecond))
		}},
		{name: "proactive audio", mod: func(c *Config) { c.Tuning = &LiveTuning{Proactive: true} }, play: func(t *testing.T, hs *harness) {
			say(t, hs, speechLike(-25, 1500*time.Millisecond))
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			checkLeaks(t)
			trace := &traceCounter{}
			hs := newHarness(t, CallContext{Time: afternoon()}, nil, stallConfig(trace, tc.mod))
			greet(t, hs)
			tc.play(t, hs)
			noOutcome(t, hs, 1200*time.Millisecond, "after no clear turn")
			hs.line.Hangup()
			if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || trace.count("stalled") != 0 || trace.count("turn_owed") != 0 {
				t.Errorf("outcome %s (%q), %d stalls, %d turns owed", o.EndReason, o.Error, trace.count("stalled"), trace.count("turn_owed"))
			}
		})
	}
}

// TestNoTurnDuringPutThroughPickupOrGoodbye: what the caller says while
// the phones ring or a phone joins (OpenAI doesn't hear it), or after
// end_call, owes no reply.
func TestNoTurnDuringPutThroughPickupOrGoodbye(t *testing.T) {
	t.Run("put-through", func(t *testing.T) {
		checkLeaks(t)
		tc := &traceCounter{}
		h := &recHandler{putThrough: func(ctx context.Context) bool {
			time.Sleep(2 * time.Second)
			return false
		}}
		hs := newHarness(t, CallContext{Time: afternoon()}, h, stallConfig(tc, nil))
		greet(t, hs)
		hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
		time.Sleep(100 * time.Millisecond)
		say(t, hs, speechLike(-25, 1500*time.Millisecond)) // over the ringing tone
		hs.live.expect(t, "function_call_output", 3*time.Second)
		time.Sleep(200 * time.Millisecond)
		hs.live.speak(t, tone24(440, 300*time.Millisecond), "Niemand neemt op.", true)
		noOutcome(t, hs, 1200*time.Millisecond, "after the put-through was answered for")
		hs.line.Hangup()
		if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 || tc.count("turn_owed") != 0 {
			t.Errorf("outcome %s (%q), %d stalls, %d turns owed", o.EndReason, o.Error, tc.count("stalled"), tc.count("turn_owed"))
		}
	})
	t.Run("pickup", func(t *testing.T) {
		checkLeaks(t)
		tc := &traceCounter{}
		lr := newLiveRec(nil)
		hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, stallConfig(tc, func(c *Config) {
			c.clips = map[Clip][]byte{ClipHandOver: tone16(900, 300*time.Millisecond)}
			c.OpenAIHandOverLine = false
			c.Voice = DefaultVoice
			c.RoomToneDBFS = RoomToneOff // greet waits for a quiet line
		}))
		greet(t, hs)
		result := make(chan bool, 1)
		lr.handOvers <- HandOver{Result: result, Said: func() {}}
		time.Sleep(time.Second) // the hand-over line and its echo window
		say(t, hs, speechLike(-25, 1500*time.Millisecond))
		result <- false
		time.Sleep(200 * time.Millisecond)
		hs.live.speak(t, tone24(440, 300*time.Millisecond), "Doorverbinden lukt toch niet.", true)
		noOutcome(t, hs, 1200*time.Millisecond, "after the failed pickup was answered for")
		hs.line.Hangup()
		if o := hs.outcome(t, 2*time.Second); o.EndReason != EndCallerLeft || tc.count("stalled") != 0 || tc.count("turn_owed") != 0 {
			t.Errorf("outcome %s (%q), %d stalls, %d turns owed", o.EndReason, o.Error, tc.count("stalled"), tc.count("turn_owed"))
		}
	})
	t.Run("goodbye", func(t *testing.T) {
		checkLeaks(t)
		tc := &traceCounter{}
		hs := newHarness(t, CallContext{Time: afternoon()}, nil, stallConfig(tc, func(c *Config) {
			c.EndGrace = 3 * time.Second
		}))
		greet(t, hs)
		// A silent end_call asks OpenAI for a goodbye. The caller
		// speaks during that wait, after the greeting's echo has faded.
		hs.live.inputText(t, "Tot ziens.")
		hs.live.toolCall(t, "e1", "end_call", map[string]any{})
		hs.live.expect(t, "function_call_output", time.Second)
		say(t, hs, speechLike(-25, 1500*time.Millisecond))
		hs.live.speak(t, tone24(440, 300*time.Millisecond), "Tot ziens.", true)
		o := hs.outcome(t, 4*time.Second)
		if o.EndReason != EndCall || tc.count("stalled") != 0 || tc.count("turn_owed") != 0 {
			t.Errorf("outcome %s (%q), %d stalls, %d turns owed", o.EndReason, o.Error, tc.count("stalled"), tc.count("turn_owed"))
		}
	})
}

// TestTurnTracker: the utterance rules on made-up frame levels.
func TestTurnTracker(t *testing.T) {
	feed := func(tr *turnTracker, frames ...[2]float64) {
		for _, f := range frames {
			tr.frame(int(f[0]), f[1])
		}
	}
	run := func(n int, speech int, level float64) [][2]float64 {
		out := make([][2]float64, n)
		for i := range out {
			out[i] = [2]float64{float64(speech), level}
		}
		return out
	}
	syllables := func(k int) [][2]float64 {
		var out [][2]float64
		for range k {
			out = append(out, run(8, 1, -25)...)
			out = append(out, run(4, 0, silentFrameDB)...)
		}
		return out
	}

	var tr turnTracker
	feed(&tr, run(60, 1, -34)...) // steady: no syllable
	if tr.clear() {
		t.Error("a steady level is a turn")
	}
	tr = turnTracker{}
	feed(&tr, syllables(4)...)
	if !tr.clear() {
		t.Errorf("four syllables (32 speech frames) aren't a turn: %+v", tr)
	}
	tr = turnTracker{}
	feed(&tr, syllables(3)...)
	if tr.clear() {
		t.Error("24 speech frames are a turn")
	}
	tr = turnTracker{}
	feed(&tr, syllables(2)...)
	feed(&tr, run(turnGapFrames, 0, silentFrameDB)...) // a pause ends it
	feed(&tr, syllables(2)...)
	if tr.clear() {
		t.Error("two utterances add up to a turn")
	}
	tr = turnTracker{}
	feed(&tr, syllables(2)...)
	feed(&tr, run(turnGapFrames-5, 0, silentFrameDB)...) // a shorter one doesn't
	feed(&tr, syllables(2)...)
	if !tr.clear() {
		t.Error("a pause inside an utterance ends it")
	}
	tr = turnTracker{}
	feed(&tr, run(20, 1, -40)...) // a level that rises and falls once
	feed(&tr, run(20, 1, -25)...)
	feed(&tr, run(20, 1, -40)...)
	if tr.clear() {
		t.Error("one swell is two syllables")
	}
	if n, level := newSpeechDetector().frame(make([]byte, FrameBytes)); n != 0 || level > silentFrameDB {
		t.Errorf("digital silence: %d speech frames, %v dB", n, level)
	}
}
