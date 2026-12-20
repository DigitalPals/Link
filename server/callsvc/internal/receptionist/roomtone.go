package receptionist

import (
	"encoding/binary"
	"math"
	"sync"
)

// Room tone: a very faint, steady noise under the assistant's audio for as
// long as it has the line, so the caller never hears dead digital silence
// between and under its words. It is pink noise band-limited to about
// 150 Hz–3 kHz (no rumble or hum, no tone), made sample by sample, so there
// is no loop and no seam.
const (
	DefaultRoomToneDBFS = -60.0 // RMS
	MaxRoomToneDBFS     = -50.0 // louder settings are capped here
	RoomToneOff         = -1000.0
	roomToneOffBelow    = -90.0 // at or below this the room tone is off
	roomToneFadeIn      = 200 * 1e-3 * LineRate
)

// roomToneLevel resolves Config.RoomToneDBFS: 0 is the default, at or below
// -90 dBFS is off (returns false), above MaxRoomToneDBFS is capped.
func roomToneLevel(dbfs float64) (float64, bool) {
	switch {
	case dbfs == 0:
		return DefaultRoomToneDBFS, true
	case dbfs <= roomToneOffBelow || math.IsNaN(dbfs):
		return 0, false
	case dbfs > MaxRoomToneDBFS:
		return MaxRoomToneDBFS, true
	}
	return dbfs, true
}

// biquad is a second-order IIR section (direct form I).
type biquad struct {
	b0, b1, b2, a1, a2 float64
	x1, x2, y1, y2     float64
}

func (f *biquad) step(x float64) float64 {
	y := f.b0*x + f.b1*f.x1 + f.b2*f.x2 - f.a1*f.y1 - f.a2*f.y2
	f.x2, f.x1 = f.x1, x
	f.y2, f.y1 = f.y1, y
	return y
}

// butterworth returns a second-order Butterworth low- or high-pass section
// (RBJ cookbook, Q = 1/√2) at fc for the line rate.
func butterworth(fc float64, high bool) biquad {
	w := 2 * math.Pi * fc / LineRate
	alpha := math.Sin(w) / math.Sqrt2
	cw := math.Cos(w)
	a0 := 1 + alpha
	var b0, b1 float64
	if high {
		b0, b1 = (1+cw)/2, -(1 + cw)
	} else {
		b0, b1 = (1-cw)/2, 1-cw
	}
	return biquad{b0: b0 / a0, b1: b1 / a0, b2: b0 / a0, a1: -2 * cw / a0, a2: (1 - alpha) / a0}
}

// noise is the unscaled generator: white noise through Paul Kellet's pink
// filter, a fourth-order 150 Hz high-pass (pink noise is mostly rumble
// otherwise, which a phone can't play) and a 3 kHz low-pass.
type noise struct {
	rng        uint64
	p0, p1, p2 float64
	hp1, hp2   biquad
	lp         biquad
}

func newNoise(seed uint64) *noise {
	if seed == 0 {
		seed = 0x9e3779b97f4a7c15
	}
	return &noise{rng: seed, hp1: butterworth(150, true), hp2: butterworth(150, true), lp: butterworth(3000, false)}
}

func (n *noise) next() float64 {
	// xorshift64*: plenty for noise nobody should notice.
	n.rng ^= n.rng >> 12
	n.rng ^= n.rng << 25
	n.rng ^= n.rng >> 27
	white := float64(int64(n.rng*0x2545f4914f6cdd1d)>>11) / (1 << 52) // [-1, 1)
	n.p0 = 0.99765*n.p0 + white*0.0990460
	n.p1 = 0.96300*n.p1 + white*0.2965164
	n.p2 = 0.57000*n.p2 + white*1.0526913
	pink := n.p0 + n.p1 + n.p2 + white*0.1848
	return n.lp.step(n.hp2.step(n.hp1.step(pink)))
}

// noiseRMS is the generator's RMS before scaling, measured once.
var noiseRMS = sync.OnceValue(func() float64 {
	n := newNoise(1)
	const settle, count = LineRate, 20 * LineRate
	var sum float64
	for i := 0; i < settle+count; i++ {
		v := n.next()
		if i >= settle {
			sum += v * v
		}
	}
	return math.Sqrt(sum / count)
})

// roomTone makes the room tone at one level. It is not safe for concurrent
// use; the player calls it with its lock held.
type roomTone struct {
	n    *noise
	gain float64
	pos  int // samples made, for the fade-in
}

func newRoomTone(dbfs float64, seed uint64) *roomTone {
	target := 32768 * math.Pow(10, dbfs/20)
	return &roomTone{n: newNoise(seed), gain: target / noiseRMS()}
}

// frame makes one frame of room tone alone.
func (r *roomTone) frame() []byte {
	return r.mix(make([]byte, FrameBytes))
}

// mix adds the next frame of room tone to a frame of speech, clipping
// instead of wrapping.
func (r *roomTone) mix(frame []byte) []byte {
	for i := 0; i+1 < len(frame); i += 2 {
		v := r.n.next() * r.gain
		if r.pos < roomToneFadeIn {
			v *= float64(r.pos) / roomToneFadeIn
		}
		r.pos++
		s := float64(int16(binary.LittleEndian.Uint16(frame[i:]))) + v
		s = math.Round(math.Max(-32768, math.Min(32767, s)))
		binary.LittleEndian.PutUint16(frame[i:], uint16(int16(s)))
	}
	return frame
}
