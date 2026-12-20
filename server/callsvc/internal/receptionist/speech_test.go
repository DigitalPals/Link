package receptionist

import (
	"encoding/binary"
	"math"
	"math/rand"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist/fakeline"
)

// Made-up stand-ins for a caller's line, at an RMS level in dBFS (a
// full-scale square wave is 0 dBFS). No real voice or call audio.

// dbfsAmp is the RMS sample value of a level.
func dbfsAmp(dbfs float64) float64 { return 32768 * math.Pow(10, dbfs/20) }

// speechLike is a voice stand-in: a 140 Hz buzz with harmonics up to
// 3.4 kHz, in syllables (three a second) with a short pause between them,
// its syllables at the given RMS level.
func speechLike(dbfs float64, d time.Duration) []byte { return buzz(dbfs, d, true) }

// vowel is one short voiced word: the same buzz without pauses, with 30 ms
// ramps.
func vowel(dbfs float64, d time.Duration) []byte { return buzz(dbfs, d, false) }

func buzz(dbfs float64, d time.Duration, syllables bool) []byte {
	n := int(d.Seconds() * LineRate)
	const f0 = 140.0
	var norm float64
	for k := 1; f0*float64(k) < 3400; k++ {
		norm += 1 / float64(k*k)
	}
	amp := dbfsAmp(dbfs) * math.Sqrt2 / math.Sqrt(norm)
	ramp := int(0.03 * LineRate)
	out := make([]byte, 0, 2*n)
	for i := 0; i < n; i++ {
		t := float64(i) / LineRate
		env := 1.0
		switch {
		case syllables:
			if env = math.Sin(2 * math.Pi * 3 * t); env < 0.15 {
				env = 0 // the pause between syllables
			}
		case i < ramp:
			env = float64(i) / float64(ramp)
		case n-i < ramp:
			env = float64(n-i) / float64(ramp)
		}
		var v float64
		for k := 1; f0*float64(k) < 3400; k++ {
			v += math.Sin(2*math.Pi*f0*float64(k)*t) / float64(k)
		}
		out = binary.LittleEndian.AppendUint16(out, uint16(int16(math.Max(-32768, math.Min(32767, amp*env*v)))))
	}
	return out
}

// steadyNoise is a steady background: white noise at the given RMS level.
func steadyNoise(dbfs float64, d time.Duration, seed int64) []byte {
	n := int(d.Seconds() * LineRate)
	r := rand.New(rand.NewSource(seed))
	amp := dbfsAmp(dbfs)
	out := make([]byte, 0, 2*n)
	for i := 0; i < n; i++ {
		out = binary.LittleEndian.AppendUint16(out, uint16(int16(math.Max(-32768, math.Min(32767, amp*r.NormFloat64())))))
	}
	return out
}

// steadySine is a steady tone at the given RMS level.
func steadySine(freq, dbfs float64, d time.Duration) []byte {
	return tone(freq, LineRate, d, dbfsAmp(dbfs)*math.Sqrt2)
}

func concat(parts ...[]byte) []byte {
	var out []byte
	for _, p := range parts {
		out = append(out, p...)
	}
	return out
}

// detect runs audio through a detector frame by frame and returns the
// speech frames it confirmed in each stretch [from, to) of the audio.
func detect(d *speechDetector, pcm []byte, stretches ...[2]time.Duration) []int {
	counts := make([]int, len(stretches))
	for i := 0; i+FrameBytes <= len(pcm); i += FrameBytes {
		n, _ := d.frame(pcm[i : i+FrameBytes])
		at := time.Duration(i/FrameBytes) * FrameDuration
		for k, s := range stretches {
			if at >= s[0] && at < s[1] {
				counts[k] += n
			}
		}
	}
	return counts
}

// oldVoiced counts the frames the fixed threshold (voiceRMS) called voiced.
func oldVoiced(pcm []byte) int {
	n := 0
	for i := 0; i+FrameBytes <= len(pcm); i += FrameBytes {
		if rms2(pcm[i:i+FrameBytes]) > voiceRMS*voiceRMS {
			n++
		}
	}
	return n
}

const sec = time.Second

// TestSpeechQuietSpeaker: a quiet speaker, well under the old fixed
// threshold, is speech on a quiet line; the line's own hiss isn't.
func TestSpeechQuietSpeaker(t *testing.T) {
	hiss := steadyNoise(-70, 4*sec, 1)
	voice := speechLike(-46, 2*sec)
	pcm := append([]byte(nil), hiss...)
	copy(pcm[2*2*LineRate:], fakeline.Mix(hiss[2*2*LineRate:], voice))
	if oldVoiced(voice) > 0 {
		t.Fatalf("the stand-in is too loud to show the change: %d frames over the old threshold", oldVoiced(voice))
	}
	got := detect(newSpeechDetector(), pcm, [2]time.Duration{0, 2 * sec}, [2]time.Duration{2 * sec, 4 * sec})
	if got[0] != 0 {
		t.Errorf("%d speech frames in the line's hiss", got[0])
	}
	// The stand-in speaks in about half of its frames.
	if got[1] < 20 {
		t.Errorf("only %d of 100 frames of quiet speech heard", got[1])
	}
}

// TestSpeechSteadyBackground: a steady background loud enough for the old
// threshold is no speech once the floor has it (within a second), while
// speech over it still is.
func TestSpeechSteadyBackground(t *testing.T) {
	noise := steadyNoise(-34, 8*sec, 2)
	pcm := append([]byte(nil), noise...)
	copy(pcm[6*2*LineRate:], fakeline.Mix(noise[6*2*LineRate:], speechLike(-22, 2*sec)))
	if oldVoiced(noise[:2*2*LineRate]) < 90 {
		t.Fatal("the stand-in is too quiet to show the change")
	}
	got := detect(newSpeechDetector(), pcm, [2]time.Duration{sec, 6 * sec}, [2]time.Duration{6 * sec, 8 * sec})
	if got[0] != 0 {
		t.Errorf("%d speech frames in a steady background", got[0])
	}
	if got[1] < 15 {
		t.Errorf("only %d of 100 frames of speech over the background heard", got[1])
	}
}

// TestSpeechLostPacketsKeepTheFloor: single frames of digital silence in a
// steady background (lost packets) don't reset the floor.
func TestSpeechLostPacketsKeepTheFloor(t *testing.T) {
	pcm := steadyNoise(-34, 8*sec, 3)
	for i := 0; i+FrameBytes <= len(pcm); i += 7 * FrameBytes {
		clear(pcm[i : i+FrameBytes])
	}
	if got := detect(newSpeechDetector(), pcm, [2]time.Duration{sec, 8 * sec}); got[0] != 0 {
		t.Errorf("%d speech frames in a background with lost packets", got[0])
	}
}

// TestSpeechHumAndRumble: hum under the high-pass is never speech; loud hum
// becomes the floor.
func TestSpeechHumAndRumble(t *testing.T) {
	if got := detect(newSpeechDetector(), steadySine(50, -35, 4*sec), [2]time.Duration{0, 4 * sec}); got[0] != 0 {
		t.Errorf("%d speech frames in quiet mains hum", got[0])
	}
	if got := detect(newSpeechDetector(), steadySine(50, -15, 6*sec), [2]time.Duration{sec, 6 * sec}); got[0] != 0 {
		t.Errorf("%d speech frames in loud mains hum", got[0])
	}
}

// TestSpeechShortWordAndClicks: one short word after digital silence is a
// message; clicks and a door's bang are not.
func TestSpeechShortWordAndClicks(t *testing.T) {
	silence := make([]byte, 2*2*LineRate)
	word := vowel(-30, 300*time.Millisecond)
	got := detect(newSpeechDetector(), concat(silence, word, silence), [2]time.Duration{0, 5 * sec})
	if got[0] < minMessageFrames {
		t.Errorf("a short word gave %d speech frames, want at least %d", got[0], minMessageFrames)
	}

	var clicks []byte
	for i := 0; i < 10; i++ {
		clicks = concat(clicks, steadySine(1000, -10, FrameDuration), make([]byte, 2*LineRate*3/10))
	}
	bang := steadyNoise(-12, 80*time.Millisecond, 4)
	got = detect(newSpeechDetector(), concat(silence, clicks, silence, bang, silence), [2]time.Duration{0, 20 * sec})
	if got[0] >= minMessageFrames {
		t.Errorf("clicks and a bang gave %d speech frames: a message", got[0])
	}
}

// TestSpeechDetectorIsBounded: hours of audio keep the detector's state
// fixed (no audio is kept) and its numbers finite.
func TestSpeechDetectorIsBounded(t *testing.T) {
	d := newSpeechDetector()
	frames := [][]byte{make([]byte, FrameBytes), steadyNoise(-30, FrameDuration, 5), steadySine(440, 0, FrameDuration)}
	for i := 0; i < 50*60*10; i++ { // ten minutes
		d.frame(frames[i%len(frames)])
	}
	if math.IsNaN(d.floor()) || math.IsNaN(d.y1) || math.IsInf(d.y1, 0) {
		t.Errorf("floor %v, filter %v", d.floor(), d.y1)
	}
}

// TestVoicemailQuietCallerLeavesAMessage: a quiet caller is heard after the
// tone: the voicemail isn't cut as silent, and counts as a message.
func TestVoicemailQuietCallerLeavesAMessage(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
	failOpenAI(t, hs)
	waitFor(t, 3*time.Second, "the recording to start", func() bool { return v.startedAt.Load() != 0 })
	time.Sleep(450 * time.Millisecond) // the tone
	hs.line.Say(speechLike(-46, 1500*time.Millisecond))
	o := hs.outcome(t, 5*time.Second)
	if o.Fallback != FallbackVoicemail || !o.VoicemailSpoke {
		t.Fatalf("fallback %q spoke %v", o.Fallback, o.VoicemailSpoke)
	}
	if o.VoicemailMS < 1900 {
		t.Errorf("voicemail lasted %d ms: the quiet message was cut", o.VoicemailMS)
	}
}

// TestVoicemailSteadyBackgroundIsNoMessage: a caller in a steady background
// who says nothing leaves no message: the voicemail ends as silent instead
// of running to its limit, and the phones get no message push.
func TestVoicemailSteadyBackgroundIsNoMessage(t *testing.T) {
	checkLeaks(t)
	v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
	hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, vmConfig)
	hs.line.Say(steadyNoise(-34, 8*sec, 6))
	failOpenAI(t, hs)
	o := hs.outcome(t, 6*time.Second)
	if o.Fallback != FallbackVoicemail || o.VoicemailSpoke {
		t.Fatalf("fallback %q spoke %v", o.Fallback, o.VoicemailSpoke)
	}
	if o.VoicemailMS > 2500 {
		t.Errorf("voicemail ran %d ms on background noise; want the 1 s wait for speech", o.VoicemailMS)
	}
}
