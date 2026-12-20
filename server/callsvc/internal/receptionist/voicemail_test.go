package receptionist

import (
	"context"
	"sync/atomic"
	"testing"
	"time"
)

// vmRec is a handler that records voicemail calls.
type vmRec struct {
	*recHandler
	ready, startOK bool
	// startDelay is how long the recording takes to start; startNever
	// waits until the bridge gives up. With deaf, VoicemailStart doesn't
	// heed its context: it answers startOK after startDelay, or only once
	// release is closed with startNever (an engine stuck in cleanup).
	startDelay     time.Duration
	startNever     bool
	deaf           bool
	release        chan struct{}
	readyN, startN atomic.Int32
	cancelN        atomic.Int32
	calledAt       atomic.Int64 // when VoicemailStart was called
	startedAt      atomic.Int64 // when VoicemailStart returned
	cancelAt       atomic.Int64 // when VoicemailCancel was called
	startCancelled atomic.Bool  // its context ended before it returned
}

var _ VoicemailHandler = (*vmRec)(nil)

func (v *vmRec) VoicemailReady() bool { v.readyN.Add(1); return v.ready }
func (v *vmRec) VoicemailStart(ctx context.Context) bool {
	v.startN.Add(1)
	v.calledAt.Store(time.Now().UnixNano())
	defer func() { v.startedAt.Store(time.Now().UnixNano()) }()
	wait := v.startDelay
	if v.startNever {
		wait = time.Hour
	}
	done := ctx.Done()
	if v.deaf {
		done = v.release // nil: never
	}
	select {
	case <-time.After(wait):
		return v.startOK
	case <-done:
		v.startCancelled.Store(ctx.Err() != nil)
		return false
	}
}
func (v *vmRec) VoicemailCancel() {
	v.cancelN.Add(1)
	v.cancelAt.Store(time.Now().UnixNano())
}

// firstTone is when the caller first heard the voicemail tone (1 kHz), on
// the line's timeline; zero when never.
func firstTone(line interface {
	Heard() []byte
	Started() time.Time
}) time.Time {
	heard := line.Heard()
	const frame = 640
	for i := 0; i+frame <= len(heard); i += frame {
		if amplitude(samples(heard[i:i+frame]), 1000, 16000) > 1000 {
			return line.Started().Add(time.Duration(i/frame) * 20 * time.Millisecond)
		}
	}
	return time.Time{}
}

// Test lines: short tones, each its own pitch.
var testClips = map[Clip][]byte{
	ClipVoicemail:          tone16(800, 300*time.Millisecond),
	ClipUnavailable:        tone16(600, 300*time.Millisecond),
	ClipHandOver:           tone16(900, 600*time.Millisecond),
	ClipVoicemailEnglish:   tone16(1200, 300*time.Millisecond),
	ClipUnavailableEnglish: tone16(1500, 300*time.Millisecond),
}

func vmConfig(c *Config) {
	c.clips = testClips
	c.VoicemailSilence = 400 * time.Millisecond
	c.VoicemailNoSpeech = time.Second
	c.VoicemailMax = 5 * time.Second
}

// failOpenAI greets, then OpenAI drops mid-call.
func failOpenAI(t *testing.T, hs *harness) {
	t.Helper()
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag", true)
	time.Sleep(300 * time.Millisecond)
	_ = hs.live.c.CloseWith(1011, "internal error")
}

// failOpenAIAfter is failOpenAI once the caller said something.
func failOpenAIAfter(t *testing.T, hs *harness, said string) {
	t.Helper()
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag", true)
	if said != "" {
		hs.live.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": said})
	}
	time.Sleep(300 * time.Millisecond)
	_ = hs.live.c.CloseWith(1011, "internal error")
}

// TestVoicemailAfterOpenAIFails: the apology with the invitation, the tone,
// the caller's message, and the end once the caller is quiet.
func TestVoicemailAfterOpenAIFails(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
	failOpenAI(t, hs)
	waitFor(t, 3*time.Second, "the recording to start", func() bool { return v.startN.Load() == 1 })
	time.Sleep(450 * time.Millisecond) // the tone
	hs.line.Say(tone16(300, 700*time.Millisecond))
	o := hs.outcome(t, 4*time.Second)
	if o.Result != ResultFailed || o.EndReason != EndAIFailed || o.Fallback != FallbackVoicemail {
		t.Fatalf("outcome %s/%s fallback %q", o.Result, o.EndReason, o.Fallback)
	}
	if o.LiveDuration <= 0 || o.LiveDuration.Milliseconds()+o.VoicemailMS > o.DurationMS {
		t.Error("OpenAI usage must exclude local voicemail")
	}
	if !o.VoicemailSpoke || o.VoicemailMS < 1100 || o.VoicemailMS > 2500 {
		t.Errorf("voicemail lasted %d ms; want the tone, 0.7 s of message and 0.4 s of quiet", o.VoicemailMS)
	}
	if v.readyN.Load() != 1 {
		t.Errorf("VoicemailReady called %d times", v.readyN.Load())
	}
	heard := samples(hs.line.Heard())
	if amplitude(heard, 800, 16000) < 100 {
		t.Error("the voicemail line wasn't heard")
	}
	if amplitude(heard, 1000, 16000) < 100 {
		t.Error("no tone before the message")
	}
	if amplitude(heard, 600, 16000) > 50 {
		t.Error("the apology without invitation played")
	}
	select {
	case <-hs.line.Done():
	case <-time.After(2 * time.Second):
		t.Error("media connection left open")
	}
}

// TestVoicemailCallerSaysNothing: no speech after the tone ends it.
func TestVoicemailCallerSaysNothing(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
	failOpenAI(t, hs)
	o := hs.outcome(t, 5*time.Second)
	if o.VoicemailSpoke || o.Fallback != FallbackVoicemail || o.VoicemailMS < 1300 || o.VoicemailMS > 2500 {
		t.Errorf("fallback %q after %d ms; want voicemail ending 1 s after the tone", o.Fallback, o.VoicemailMS)
	}
}

// TestVoicemailIsBounded: a caller who talks on is cut at VoicemailMax.
func TestVoicemailIsBounded(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
		vmConfig(c)
		c.VoicemailMax = 1200 * time.Millisecond
	})
	failOpenAI(t, hs)
	waitFor(t, 3*time.Second, "the recording to start", func() bool { return v.startN.Load() == 1 })
	hs.line.Say(tone16(300, 4*time.Second))
	o := hs.outcome(t, 3*time.Second)
	if o.Fallback != FallbackVoicemail || o.VoicemailMS < 1200 || o.VoicemailMS > 1600 {
		t.Errorf("fallback %q after %d ms; want voicemail cut at 1.2 s", o.Fallback, o.VoicemailMS)
	}
}

// TestApologyWhenNothingCanBeRecorded: the apology alone, then the end.
func TestApologyWhenNothingCanBeRecorded(t *testing.T) {
	for _, tc := range []struct {
		name           string
		ready, startOK bool
		heard          float64
	}{
		{"not ready", false, false, 600},
		{"start fails", true, false, 800},
	} {
		t.Run(tc.name, func(t *testing.T) {
			checkLeaks(t)
			v := &vmRec{recHandler: &recHandler{}, ready: tc.ready, startOK: tc.startOK}
			hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
			failOpenAI(t, hs)
			o := hs.outcome(t, 3*time.Second)
			if o.Fallback != FallbackApology || o.VoicemailMS != 0 || o.EndReason != EndAIFailed {
				t.Errorf("outcome %s fallback %q %d ms", o.EndReason, o.Fallback, o.VoicemailMS)
			}
			if amplitude(samples(hs.line.Heard()), tc.heard, 16000) < 100 {
				t.Errorf("the %v Hz line wasn't heard", tc.heard)
			}
			if amplitude(samples(hs.line.Heard()), 1000, 16000) > 50 {
				t.Error("a tone with no recording")
			}
			if n := v.startN.Load(); tc.ready != (n == 1) {
				t.Errorf("VoicemailStart called %d times", n)
			}
			if tc.ready && amplitude(samples(hs.line.Heard()), 600, 16000) < 100 {
				t.Error("no apology after the recording failed to start")
			}
		})
	}
}

// TestFallbackCallerHangsUpDuringApology: the bridge stops at once.
func TestFallbackCallerHangsUpDuringApology(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
		vmConfig(c)
		c.clips = map[Clip][]byte{ClipVoicemail: tone16(800, 5*time.Second)}
	})
	failOpenAI(t, hs)
	waitFor(t, 3*time.Second, "VoicemailReady", func() bool { return v.readyN.Load() == 1 })
	time.Sleep(200 * time.Millisecond)
	hs.line.Hangup()
	o := hs.outcome(t, 2*time.Second)
	if o.Fallback != FallbackApology || v.startN.Load() != 0 {
		t.Errorf("fallback %q, %d starts", o.Fallback, v.startN.Load())
	}
}

// TestFallbackWithoutRecordingPlaysNothing: a build without the recorded
// lines leaves the caller to the engine's tone, as before.
func TestFallbackWithoutRecordingPlaysNothing(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
		vmConfig(c)
		c.clips = map[Clip][]byte{}
	})
	failOpenAI(t, hs)
	o := hs.outcome(t, 3*time.Second)
	if o.Fallback != "" || v.startN.Load() != 0 {
		t.Errorf("fallback %q, %d starts", o.Fallback, v.startN.Load())
	}
}

// TestVoicemailToneWaitsForTheRecording: the tone plays only once the
// engine says the recording runs, however long that takes.
func TestVoicemailToneWaitsForTheRecording(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true, startDelay: 700 * time.Millisecond}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
	failOpenAI(t, hs)
	waitFor(t, 4*time.Second, "the recording to start", func() bool { return v.startedAt.Load() != 0 })
	time.Sleep(450 * time.Millisecond) // the tone
	hs.line.Say(tone16(300, 700*time.Millisecond))
	o := hs.outcome(t, 4*time.Second)
	if o.Fallback != FallbackVoicemail || !o.VoicemailSpoke {
		t.Fatalf("fallback %q spoke %v", o.Fallback, o.VoicemailSpoke)
	}
	// The line's timeline counts whole frames: allow two.
	tone := firstTone(hs.line)
	called := time.Unix(0, v.calledAt.Load())
	if tone.IsZero() || tone.Sub(called) < v.startDelay-40*time.Millisecond {
		t.Errorf("the tone played %v after the recording was asked for; it took %v to start", tone.Sub(called), v.startDelay)
	}
}

// TestVoicemailRecordingNeverStarts: when the engine doesn't confirm the
// recording within VoicemailStartWait, the wait is cancelled, no tone
// plays, and the caller hears the apology alone.
func TestVoicemailRecordingNeverStarts(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startNever: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
		vmConfig(c)
		c.VoicemailStartWait = 400 * time.Millisecond
	})
	failOpenAI(t, hs)
	o := hs.outcome(t, 4*time.Second)
	if o.Fallback != FallbackApology || o.VoicemailMS != 0 || o.EndReason != EndAIFailed {
		t.Errorf("outcome %s fallback %q %d ms", o.EndReason, o.Fallback, o.VoicemailMS)
	}
	waitFor(t, time.Second, "the engine to observe cancellation", v.startCancelled.Load)
	if n := v.cancelN.Load(); n != 1 {
		t.Errorf("VoicemailCancel called %d times", n)
	}
	heard := samples(hs.line.Heard())
	if amplitude(heard, 1000, 16000) > 50 {
		t.Error("a tone without a recording")
	}
	if amplitude(heard, 600, 16000) < 100 {
		t.Error("no apology after the recording failed to start")
	}
}

// TestVoicemailCallerHangsUpWhileRecordingStarts: the caller hangs up while
// the engine starts the recording: the wait is cancelled at once and Run
// ends without a tone.
func TestVoicemailCallerHangsUpWhileRecordingStarts(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startNever: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
		vmConfig(c)
		c.VoicemailStartWait = 5 * time.Second
	})
	failOpenAI(t, hs)
	waitFor(t, 3*time.Second, "VoicemailStart", func() bool { return v.startN.Load() == 1 })
	hs.line.Hangup()
	start := time.Now()
	o := hs.outcome(t, 2*time.Second)
	if el := time.Since(start); el > time.Second {
		t.Errorf("Run took %v after the hang-up", el)
	}
	waitFor(t, time.Second, "the engine to observe cancellation", v.startCancelled.Load)
	if o.Fallback != FallbackApology || o.VoicemailMS != 0 || !v.startCancelled.Load() || v.cancelN.Load() != 1 {
		t.Errorf("fallback %q %d ms, cancelled %v, %d VoicemailCancel", o.Fallback, o.VoicemailMS, v.startCancelled.Load(), v.cancelN.Load())
	}
}

// TestVoicemailStartWaitIsBounded: an engine that doesn't heed the end of
// the wait (a yes that comes too late, or a start stuck in its cleanup)
// never keeps the caller waiting past VoicemailStartWait. The bridge
// stops at the bound, tells the engine to undo the recording
// (VoicemailCancel), plays no tone and apologises; a yes after that
// changes nothing.
func TestVoicemailStartWaitIsBounded(t *testing.T) {
	const wait = 400 * time.Millisecond
	for _, tc := range []struct {
		name string
		v    *vmRec
	}{
		{"late yes", &vmRec{startOK: true, deaf: true, startDelay: 1200 * time.Millisecond}},
		{"stuck", &vmRec{deaf: true, startNever: true, release: make(chan struct{})}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			checkLeaks(t)
			v := tc.v
			v.recHandler, v.ready = &recHandler{}, true
			if v.release != nil {
				t.Cleanup(func() { close(v.release) })
			}
			hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
				vmConfig(c)
				c.VoicemailStartWait = wait
			})
			failOpenAI(t, hs)
			o := hs.outcome(t, 4*time.Second)
			if o.Fallback != FallbackApology || o.VoicemailMS != 0 || o.EndReason != EndAIFailed {
				t.Fatalf("outcome %s fallback %q %d ms", o.EndReason, o.Fallback, o.VoicemailMS)
			}
			if n := v.cancelN.Load(); n != 1 {
				t.Fatalf("VoicemailCancel called %d times", n)
			}
			waited := time.Duration(v.cancelAt.Load() - v.calledAt.Load())
			if waited < wait-20*time.Millisecond || waited > wait+200*time.Millisecond {
				t.Errorf("the bridge stopped waiting after %v, want %v", waited, wait)
			}
			heard := samples(hs.line.Heard())
			if amplitude(heard, 1000, 16000) > 50 {
				t.Error("a tone for a recording that wasn't confirmed in time")
			}
			if amplitude(heard, 600, 16000) < 100 {
				t.Error("no apology after the wait")
			}
			if tc.v.release == nil {
				waitFor(t, 3*time.Second, "the late yes", func() bool { return v.startedAt.Load() != 0 })
				if v.startedAt.Load() <= v.cancelAt.Load() {
					t.Error("the yes came before the bridge stopped waiting")
				}
			}
		})
	}
}
