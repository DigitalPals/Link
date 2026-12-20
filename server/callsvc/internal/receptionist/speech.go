package receptionist

import (
	"encoding/binary"
	"math"
)

// Telling the caller's speech from silence and background noise
// (docs/receptionist.md "Caller speech").
//
// A fixed level threshold fails both ways on a phone line: a quiet speaker
// stays under it, and a steady background (a car, a fan, a busy street)
// sits above it for the whole call. The detector therefore compares each
// 20 ms frame with the line's own noise floor:
//
//   - Hum and rumble don't count: the level is measured after a high-pass
//     filter at about 150 Hz.
//   - The noise floor is the quietest frame level of the last few seconds
//     (minimum statistics over 0.5 s blocks), so a steady background
//     becomes the floor within a second and stays there, while the pauses
//     between words keep the floor down during speech. Digital silence (a
//     lost packet, a muted line) tells nothing about the background: a
//     block that is mostly digital silence makes the line silent until the
//     next block, and single silent frames are left out.
//   - A frame is speech-like when it is above an absolute minimum (quiet
//     speakers far below the old fixed threshold count) and clearly above
//     the floor. Speech starts after a few such frames in a row, so a click
//     or a single bump never counts.
//
// It keeps a handful of numbers, never audio, and costs a few operations
// per sample.

// Speech detection constants.
const (
	// speechMinDBFS: quieter frames are never speech (about RMS 80; the
	// old fixed threshold was about -38 dBFS, RMS 400).
	speechMinDBFS = -52.0
	// speechMarginDB: how far above the noise floor speech must be. The
	// floor is a minimum, a few dB under the background's average, and a
	// steady background's frames stay within about ±2 dB of it.
	speechMarginDB = 9.0
	// speechRunFrames: speech starts after this many speech-like frames in
	// a row (60 ms).
	speechRunFrames = 3
	// The noise floor: the minimum frame level per block of
	// floorBlockFrames (0.5 s), over the last floorBlocks blocks (3 s).
	floorBlockFrames = 25
	floorBlocks      = 6
	// digitalSilenceSample: a frame whose samples all stay within this of
	// zero is digital silence (about -78 dBFS): no background to learn
	// from.
	digitalSilenceSample = 4
	// highPassHz removes hum and rumble before the level is measured.
	highPassHz = 150.0
	// minMessageFrames: a voicemail counts as spoken after this much
	// speech (200 ms), so a cough or a door doesn't make a message, while
	// a single word does.
	minMessageFrames = 10
)

// speechDetector classifies one call's caller frames. Not safe for
// concurrent use: the media reader owns it.
type speechDetector struct {
	// Second-order Butterworth high-pass.
	b0, b1, b2, a1, a2 float64
	x1, x2, y1, y2     float64

	// The block being measured: its quietest frame that isn't digital
	// silence (+Inf when none), its digital-silence frames and its length.
	blockMin    float64
	blockSilent int
	blockN      int
	// The minima of the last floorBlocks blocks (+Inf: the block was
	// silent), and whether the last block was mostly digital silence.
	mins       [floorBlocks]float64
	next       int
	lastSilent bool
	run        int // speech-like frames in a row
}

func newSpeechDetector() *speechDetector {
	d := &speechDetector{blockMin: math.Inf(1)}
	for i := range d.mins {
		d.mins[i] = math.Inf(1)
	}
	// Bilinear-transform Butterworth high-pass (RBJ cookbook, Q = 1/√2).
	w := 2 * math.Pi * highPassHz / LineRate
	alpha := math.Sin(w) / math.Sqrt2
	cw := math.Cos(w)
	a0 := 1 + alpha
	d.b0 = (1 + cw) / 2 / a0
	d.b1 = -(1 + cw) / a0
	d.b2 = (1 + cw) / 2 / a0
	d.a1 = -2 * cw / a0
	d.a2 = (1 - alpha) / a0
	return d
}

// frame takes one frame of 16-bit samples and returns how many frames it
// confirms as speech: speechRunFrames when speech starts (the run's first
// frames count too), 1 while it goes on, else 0. The turn tracker needs
// the same filtered level even between syllables.
func (d *speechDetector) frame(pcm []byte) (int, float64) {
	level := d.level(pcm)
	threshold := speechMinDBFS
	if floor := d.floor(); floor+speechMarginDB > threshold {
		threshold = floor + speechMarginDB
	}
	// Digital silence is judged on the samples themselves: the filter's
	// ringing would give a silent frame after noise a level of its own.
	d.learn(level, digitalSilence(pcm))
	if level < threshold {
		d.run = 0
		return 0, level
	}
	d.run++
	switch {
	case d.run == speechRunFrames:
		return speechRunFrames, level
	case d.run > speechRunFrames:
		return 1, level
	}
	return 0, level
}

// learn adds a frame's level to the block; a full block moves the floor.
func (d *speechDetector) learn(level float64, silent bool) {
	if silent {
		d.blockSilent++
	} else if level < d.blockMin {
		d.blockMin = level
	}
	if d.blockN++; d.blockN < floorBlockFrames {
		return
	}
	d.lastSilent = 2*d.blockSilent >= floorBlockFrames
	if d.lastSilent {
		d.mins[d.next] = math.Inf(1)
	} else {
		d.mins[d.next] = d.blockMin
	}
	d.next = (d.next + 1) % floorBlocks
	d.blockMin, d.blockSilent, d.blockN = math.Inf(1), 0, 0
}

// floor is the noise floor in dBFS: digital silence right after a silent
// block, else the quietest block of the last few seconds; -Inf when
// nothing is known yet (the absolute minimum alone decides).
func (d *speechDetector) floor() float64 {
	if d.lastSilent {
		return math.Inf(-1)
	}
	f := math.Inf(1)
	for _, m := range d.mins {
		f = math.Min(f, m)
	}
	if math.IsInf(f, 1) {
		return math.Inf(-1)
	}
	return f
}

// digitalSilence reports whether a frame is digital silence: every sample
// within digitalSilenceSample of zero.
func digitalSilence(pcm []byte) bool {
	for i := 0; i+1 < len(pcm); i += 2 {
		if v := int16(binary.LittleEndian.Uint16(pcm[i:])); v > digitalSilenceSample || v < -digitalSilenceSample {
			return false
		}
	}
	return true
}

// level is the frame's high-passed RMS level in dBFS (a full-scale square
// wave is 0 dBFS, a full-scale sine -3).
func (d *speechDetector) level(pcm []byte) float64 {
	n := len(pcm) / 2
	if n == 0 {
		return math.Inf(-1)
	}
	var sum float64
	for i := 0; i < n; i++ {
		x := float64(int16(binary.LittleEndian.Uint16(pcm[2*i:])))
		y := d.b0*x + d.b1*d.x1 + d.b2*d.x2 - d.a1*d.y1 - d.a2*d.y2
		d.x2, d.x1 = d.x1, x
		d.y2, d.y1 = d.y1, y
		sum += y * y
	}
	if d.y1 != 0 && math.Abs(d.y1) < 1e-20 {
		d.y1, d.y2 = 0, 0 // no denormals after long silence
	}
	return 10 * math.Log10(sum/float64(n)/(32768*32768)+1e-12)
}
