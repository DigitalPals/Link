package receptionist

import (
	"encoding/binary"
	"math"
)

// Resampler converts 16-bit little-endian mono PCM from 24 kHz (OpenAI's
// output) to 16 kHz (Asterisk's slin16): up by 2, a windowed-sinc low-pass
// at 48 kHz, down by 3, done as one polyphase filter.
//
// It keeps its filter history between calls, so audio cut into chunks of any
// size (even an odd number of bytes) comes out exactly as if it had been
// converted in one piece: no clicks at chunk edges. Reset starts again from
// silence, for a new turn after a barge-in.
type Resampler struct {
	up, down int64
	taps     []float64 // prototype low-pass at 48 kHz, gain up (the up factor)
	buf      []float64 // input samples from absolute index base on
	base     int64     // absolute index of buf[0]
	total    int64     // input samples received
	out      int64     // output samples produced
	carry    []byte    // an odd trailing byte from the last chunk
}

const (
	resampleUp     = 2
	resampleDown   = 3
	resampleTaps   = 192    // ~96 taps per phase; ~1.1 kHz transition
	resampleCutoff = 7400.0 // Hz: -6 dB point, stopband from ~8 kHz
	resampleBeta   = 7.0    // Kaiser window; ~70 dB stopband
)

// NewResampler returns a 24 kHz → 16 kHz converter.
func NewResampler() *Resampler {
	return newConverter(resampleUp, resampleDown)
}

// newInputResampler converts the 16 kHz line to 24 kHz Realtime audio.
// Both directions share the same 48 kHz intermediate rate.
func newInputResampler() *Resampler { return newConverter(resampleDown, resampleUp) }

func newConverter(up, down int64) *Resampler {
	return &Resampler{up: up, down: down, taps: lowpass(resampleTaps, resampleCutoff/48000.0, resampleBeta, float64(up))}
}

// lowpass designs a Kaiser-windowed sinc with normalised cutoff fc (cycles per
// sample) and the given DC gain.
func lowpass(n int, fc, beta, gain float64) []float64 {
	h := make([]float64, n)
	mid := float64(n-1) / 2
	i0b := besselI0(beta)
	var sum float64
	for k := 0; k < n; k++ {
		x := float64(k) - mid
		var s float64
		if x == 0 {
			s = 2 * fc
		} else {
			s = math.Sin(2*math.Pi*fc*x) / (math.Pi * x)
		}
		r := 2*float64(k)/float64(n-1) - 1
		w := besselI0(beta*math.Sqrt(math.Max(0, 1-r*r))) / i0b
		h[k] = s * w
		sum += h[k]
	}
	for k := range h {
		h[k] *= gain / sum
	}
	return h
}

func besselI0(x float64) float64 {
	sum, term := 1.0, 1.0
	for k := 1; k < 50; k++ {
		term *= (x / (2 * float64(k))) * (x / (2 * float64(k)))
		sum += term
		if term < 1e-12*sum {
			break
		}
	}
	return sum
}

// Reset forgets the filter history.
func (r *Resampler) Reset() {
	r.buf = r.buf[:0]
	r.base, r.total, r.out = 0, 0, 0
	r.carry = nil
}

// Process converts one chunk and returns the output samples it completes.
func (r *Resampler) Process(in []byte) []byte {
	if len(r.carry) > 0 {
		in = append(append([]byte(nil), r.carry...), in...)
		r.carry = nil
	}
	if len(in)%2 == 1 {
		r.carry = []byte{in[len(in)-1]}
		in = in[:len(in)-1]
	}
	for i := 0; i+1 < len(in); i += 2 {
		r.buf = append(r.buf, float64(int16(binary.LittleEndian.Uint16(in[i:]))))
	}
	r.total += int64(len(in) / 2)

	n := len(r.taps)
	out := make([]byte, 0, len(in)*int(r.up)/int(r.down)+4)
	for {
		m := r.down * r.out // index at 48 kHz
		newest := m / r.up  // newest input sample this output needs
		if newest >= r.total {
			break
		}
		var acc float64
		for k := int(m % r.up); k < n; k += int(r.up) {
			i := (m - int64(k)) / r.up
			if i < r.base {
				break // before the start: silence
			}
			acc += r.taps[k] * r.buf[i-r.base]
		}
		out = binary.LittleEndian.AppendUint16(out, uint16(clip16(acc)))
		r.out++
	}

	// Keep only the history the next output still needs.
	oldest := (r.down*r.out - int64(n)) / r.up
	if drop := oldest - r.base; drop > 0 {
		if drop > int64(len(r.buf)) {
			drop = int64(len(r.buf))
		}
		r.buf = append(r.buf[:0], r.buf[drop:]...)
		r.base += drop
	}
	return out
}

func clip16(v float64) int16 {
	v = math.Round(v)
	if v > math.MaxInt16 {
		return math.MaxInt16
	}
	if v < math.MinInt16 {
		return math.MinInt16
	}
	return int16(v)
}
