package receptionist

import (
	"context"
	"errors"
	"math"
	"strings"
	"testing"
	"time"
)

// bandPower is the mean power at freq in 512-sample Hann-windowed chunks.
func bandPower(s []float64, freq float64) float64 {
	const n = 512
	var sum float64
	chunks := 0
	for off := 0; off+n <= len(s); off += n {
		var re, im float64
		for i := 0; i < n; i++ {
			w := 0.5 - 0.5*math.Cos(2*math.Pi*float64(i)/n)
			ph := 2 * math.Pi * freq * float64(i) / LineRate
			re += w * s[off+i] * math.Cos(ph)
			im += w * s[off+i] * math.Sin(ph)
		}
		sum += re*re + im*im
		chunks++
	}
	return sum / float64(chunks)
}

func dbfs(s []float64) float64 {
	var sum float64
	for _, v := range s {
		sum += v * v
	}
	return 20 * math.Log10(math.Sqrt(sum/float64(len(s)))/32768)
}

func TestRoomToneLevelSpectrumAndSeams(t *testing.T) {
	for _, level := range []float64{-60, -55} {
		rt := newRoomTone(level, 42)
		var all []float64
		for i := 0; i < 500; i++ { // 10 s, frame by frame
			all = append(all, samples(rt.frame())...)
		}
		fade, s := all[:LineRate/5], all[LineRate/5:]
		if got := dbfs(s); math.Abs(got-level) > 0.5 {
			t.Errorf("level %.1f dBFS, want %.1f", got, level)
		}
		if got := dbfs(fade[:LineRate/20]); got > level-6 {
			t.Errorf("no fade-in: first 50 ms at %.1f dBFS", got)
		}
		rms := 32768 * math.Pow(10, level/20)
		peak, jump := 0.0, 0.0
		for i, v := range s {
			peak = math.Max(peak, math.Abs(v))
			if i > 0 {
				jump = math.Max(jump, math.Abs(v-s[i-1]))
			}
		}
		// Steady noise: no burst, and no click anywhere (frame seams included).
		if peak > 6*rms {
			t.Errorf("peak %.0f, more than 6× the RMS %.0f", peak, rms)
		}
		if jump > 3*rms {
			t.Errorf("a sample-to-sample jump of %.0f (RMS %.0f): a click", jump, rms)
		}
		// Band-limited: little rumble or hum, and no hiss on top.
		mid := bandPower(s, 1000)
		for _, f := range []float64{40, 50, 6500} {
			if rel := 10 * math.Log10(bandPower(s, f)/mid); rel > -15 {
				t.Errorf("%g Hz only %.1f dB below 1 kHz", f, rel)
			}
		}
		if rel := 10 * math.Log10(bandPower(s, 300)/mid); rel < -3 {
			t.Errorf("300 Hz %.1f dB below 1 kHz: not pink", rel)
		}
	}
	// Two calls don't play the same noise.
	a, b := newRoomTone(-60, 1).frame(), newRoomTone(-60, 2).frame()
	if string(a) == string(b) {
		t.Error("different seeds, same noise")
	}
}

func TestRoomToneLevelSetting(t *testing.T) {
	for _, c := range []struct {
		in   float64
		want float64
		on   bool
	}{{0, DefaultRoomToneDBFS, true}, {-58, -58, true}, {-40, MaxRoomToneDBFS, true}, {RoomToneOff, 0, false}, {-90, 0, false}, {math.NaN(), 0, false}} {
		got, on := roomToneLevel(c.in)
		if on != c.on || (on && got != c.want) {
			t.Errorf("roomToneLevel(%v) = %v, %v; want %v, %v", c.in, got, on, c.want, c.on)
		}
	}
	// Mixing clips instead of wrapping.
	loud := make([]byte, FrameBytes)
	for i := 0; i < len(loud); i += 2 {
		loud[i], loud[i+1] = 0xff, 0x7f // 32767
	}
	for _, v := range samples(newRoomTone(MaxRoomToneDBFS, 3).mix(loud)[FrameBytes/2:]) {
		if v < 32000 {
			t.Fatalf("sample wrapped to %v", v)
		}
	}
}

// tonePlayer is a player with room tone on a fake clock, counting line flushes.
func tonePlayer() (*player, *frameSink, *fakeClock, *int) {
	clk := &fakeClock{t: time.Unix(1000, 0)}
	sink := &frameSink{clock: clk}
	p := newPlayer(sink.write)
	p.now = clk.now
	flushes := new(int)
	p.flushLine = func() error { *flushes++; return nil }
	p.setRoomTone(-60, true)
	return p, sink, clk, flushes
}

func TestPlayerRoomToneBetweenTurns(t *testing.T) {
	p, sink, clk, flushes := tonePlayer()
	start := clk.t
	step := func(n int) {
		for i := 0; i < n; i++ {
			_ = p.tick(context.Background())
			clk.t = clk.t.Add(10 * time.Millisecond)
		}
	}
	ahead := func() time.Duration {
		return time.Duration(len(sink.frames))*FrameDuration - clk.t.Sub(start)
	}

	// Room tone alone: a frame every 20 ms, at most one frame queued ahead
	// (plus the one playing), at the set level; it is not speech.
	for i := 0; i < 100; i++ {
		step(1)
		if a := ahead(); a > toneLead+FrameDuration {
			t.Fatalf("room tone %v ahead", a)
		}
	}
	if n := len(sink.frames); n < 49 || n > 52 {
		t.Errorf("%d room-tone frames in 1 s", n)
	}
	var tone []byte
	for _, f := range sink.frames[20:] {
		tone = append(tone, f...)
	}
	if got := dbfs(samples(tone)); math.Abs(got+60) > 1 {
		t.Errorf("room tone at %.1f dBFS", got)
	}
	if p.busy() || !p.lastHeard().IsZero() || !p.first().IsZero() {
		t.Error("room tone counted as speech")
	}

	// A turn starts: the queued tone is flushed and the speech goes out at
	// once, with the full lead.
	n := len(sink.frames)
	speech := tone16(500, 400*time.Millisecond)
	p.push(speech)
	step(1)
	if *flushes != 1 {
		t.Errorf("%d line flushes at the start of the turn, want 1", *flushes)
	}
	if !p.first().Equal(sink.at[n]) || rms2(sink.frames[n]) < 3000*3000 {
		t.Error("the turn's first frame did not go out at once")
	}
	// More speech while the line still has speech queued: no flush.
	step(10)
	p.push(tone16(500, 200*time.Millisecond))
	step(70)
	if *flushes != 1 {
		t.Errorf("%d flushes; speech queued on the line was flushed", *flushes)
	}
	// Speech carries the room tone under it, and tone follows seamlessly.
	if got := len(sink.frames) - n; got < 30 {
		t.Errorf("%d frames for 600 ms of speech and tone", got)
	}
	if p.busy() {
		t.Error("busy after the speech played")
	}
	if want := p.first().Add(600 * time.Millisecond); !p.lastHeard().Equal(want) {
		t.Errorf("last heard %v after the first frame, want 600 ms", p.lastHeard().Sub(p.first()))
	}
	last := sink.frames[len(sink.frames)-1]
	if e := rms2(last); e == 0 || e > 100*100 {
		t.Errorf("after the turn: frame RMS² %d, want room tone", e)
	}

	// Barge-in: the line is flushed, and room tone goes on.
	p.push(tone16(500, 2*time.Second))
	step(10)
	p.flush()
	if *flushes != 3 { // the turn's start and the barge-in
		t.Errorf("%d flushes after a barge-in, want 3", *flushes)
	}
	n = len(sink.frames)
	step(20)
	if got := len(sink.frames) - n; got < 9 || got > 12 {
		t.Errorf("%d frames in 200 ms after the barge-in", got)
	}
	for _, f := range sink.frames[n:] {
		if rms2(f) > 100*100 {
			t.Fatal("speech after the barge-in flush")
		}
	}

	// Ringback replaces the room tone; the silent part of the cadence is
	// silent, as on a real line.
	p.setRingback(true)
	n = len(sink.frames)
	step(200)
	if amplitude(samples(sink.frames[n+5]), 425, LineRate) < 2500 {
		t.Error("no ringback")
	}
	if rms2(sink.frames[n+60]) != 0 {
		t.Error("room tone under the ringback's silence")
	}
	p.setRingback(false)
	step(10)
	if e := rms2(sink.frames[len(sink.frames)-1]); e == 0 || e > 100*100 {
		t.Error("no room tone after the ringback")
	}
}

func TestPlayerCountsPlaybackGaps(t *testing.T) {
	for _, withTone := range []bool{false, true} {
		p, _, clk, _ := tonePlayer()
		if !withTone {
			p.setRoomTone(0, false)
		}
		step := func(n int) {
			for i := 0; i < n; i++ {
				_ = p.tick(context.Background())
				clk.t = clk.t.Add(10 * time.Millisecond)
			}
		}
		step(10)
		p.setGenerating(true)
		step(10) // no audio yet: no gap before the turn's first word
		for i := 0; i < 3; i++ {
			p.push(tone16(500, 100*time.Millisecond))
			step(30) // plays 100 ms, then 200 ms without speech
		}
		if g := p.playbackGaps(); g != 2 {
			t.Errorf("tone %v: %d gaps, want 2", withTone, g)
		}
		// The quiet after the turn's last word is no gap, though OpenAI
		// says the turn is done only later.
		step(50)
		p.setGenerating(false)
		p.setGenerating(true)
		p.push(tone16(500, 100*time.Millisecond))
		step(30)
		if g := p.playbackGaps(); g != 2 {
			t.Errorf("tone %v: %d gaps after the turn, want 2", withTone, g)
		}
	}
}

// countOf is how often s occurs in list.
func countOf(list []string, s string) int {
	n := 0
	for _, v := range list {
		if v == s {
			n++
		}
	}
	return n
}

// With room tone on, the caller hears it from the answer, under and between
// the turns, without delaying the speech; the silence rule, barge-in and the
// goodbye drain work as without it.
func TestRoomToneOnTheLine(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, func(c *Config) {
		c.RoomToneDBFS = -60
		c.SilenceAfter = 700 * time.Millisecond
	})
	hs.live.expect(t, "message", 2*time.Second)
	time.Sleep(400 * time.Millisecond)
	heard := hs.line.Heard()
	if len(heard) < 15*FrameBytes {
		t.Fatalf("only %d frames of room tone in 400 ms", len(heard)/FrameBytes)
	}
	if got := dbfs(samples(heard[len(heard)-10*FrameBytes:])); math.Abs(got+60) > 2 {
		t.Errorf("room tone at %.1f dBFS before the greeting", got)
	}
	// At 400 ms the player and the line's twentieth playback tick are
	// both due. Sample the queue after that tick, even if the player
	// happened to run first. Never wait for the queue itself to drain.
	waitFor(t, 100*time.Millisecond, "400 ms of line playback", func() bool {
		return len(hs.line.Heard()) >= 20*FrameBytes
	})
	if q := hs.line.Queued(); q > 2 {
		t.Errorf("%d room-tone frames queued on the line", q)
	}

	// The greeting: the queued tone is flushed and the speech plays at once.
	n := len(heard) / FrameBytes
	hs.live.speak(t, tone24(440, time.Second), "Goedemiddag.", true)
	waitFor(t, 2*time.Second, "FLUSH_MEDIA before the greeting", func() bool { return contains(hs.line.Commands(), "FLUSH_MEDIA") })
	time.Sleep(1300 * time.Millisecond)
	heard = hs.line.Heard()
	first := -1
	for i := n; (i+1)*FrameBytes <= len(heard); i++ {
		if rms2(heard[i*FrameBytes:(i+1)*FrameBytes]) > 3000*3000 {
			first = i
			break
		}
	}
	if first < 0 || first-n > 8 {
		t.Errorf("the greeting started %d frames after OpenAI sent it", first-n)
	} else if amplitude(samples(heard[first*FrameBytes:(first+45)*FrameBytes]), 440, LineRate) < 6000 {
		t.Error("the greeting was not heard")
	}
	if got := dbfs(samples(heard[len(heard)-5*FrameBytes:])); math.Abs(got+60) > 2.5 {
		t.Errorf("after the greeting: %.1f dBFS, want room tone", got)
	}

	// Room tone is not speech: the silence rule still asks.
	if cc := hs.live.expect(t, "message", 2*time.Second); !strings.Contains(userText(cc), "nog is") {
		t.Errorf("silence cue %q", userText(cc))
	}

	// Barge-in flushes the line again; room tone goes on.
	hs.live.speak(t, tone24(440, 5*time.Second), "Een lang verhaal", false)
	time.Sleep(300 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	waitFor(t, 2*time.Second, "the barge-in flush", func() bool { return countOf(hs.line.Commands(), "FLUSH_MEDIA") >= 3 })
	time.Sleep(200 * time.Millisecond)
	heard = hs.line.Heard()
	if got := dbfs(samples(heard[len(heard)-5*FrameBytes:])); math.Abs(got+60) > 2.5 {
		t.Errorf("after the barge-in: %.1f dBFS, want room tone", got)
	}

	// The goodbye plays out before the hang-up.
	hs.live.speak(t, tone24(600, 600*time.Millisecond), "Dag!", false)
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	o := hs.outcome(t, 4*time.Second)
	if o.EndReason != EndCall {
		t.Fatalf("reason %s", o.EndReason)
	}
	<-hs.line.Done()
	heard = hs.line.Heard()
	voiced := 0
	for i := 0; i+FrameBytes <= len(heard); i += FrameBytes {
		if rms2(heard[i:i+FrameBytes]) > 3000*3000 && amplitude(samples(heard[i:i+FrameBytes]), 600, LineRate) > 3000 {
			voiced++
		}
	}
	if voiced < 28 {
		t.Errorf("%d of 30 goodbye frames heard before the hang-up", voiced)
	}
}

// TestRoomToneSlowLineYields: with room tone on there is always a frame to
// send. A line whose writes take longer than a frame (21 ms here) never
// gets ahead; each tick still writes only a few frames, and none once the
// call's context has ended, so the player stops and frees its lock.
func TestRoomToneSlowLineYields(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	now := time.Now()
	writes := 0
	p := newPlayer(func([]byte) error {
		writes++
		now = now.Add(21 * time.Millisecond)
		if writes == 1000 {
			return errors.New("ran away")
		}
		return nil
	})
	p.now = func() time.Time { return now }
	p.setRoomTone(roomToneLevel(0))
	if err := p.tick(ctx); err != nil || writes > maxTickFrames {
		t.Fatalf("one tick wrote %d frames (%v)", writes, err)
	}
	cancel()
	before := writes
	if err := p.run(ctx); err != nil || writes != before {
		t.Errorf("after the end: %d more frames (%v)", writes-before, err)
	}
}
