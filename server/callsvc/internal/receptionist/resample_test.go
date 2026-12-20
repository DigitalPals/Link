package receptionist

import (
	"bytes"
	"encoding/binary"
	"math"
	"math/rand"
	"testing"
)

func sine(freq, rate float64, n int, amp float64) []byte {
	out := make([]byte, 0, n*2)
	for i := 0; i < n; i++ {
		v := amp * math.Sin(2*math.Pi*freq*float64(i)/rate)
		out = binary.LittleEndian.AppendUint16(out, uint16(int16(math.Round(v))))
	}
	return out
}

func samples(b []byte) []float64 {
	s := make([]float64, len(b)/2)
	for i := range s {
		s[i] = float64(int16(binary.LittleEndian.Uint16(b[2*i:])))
	}
	return s
}

// amplitude of freq in s (Goertzel-style projection), skipping the edges.
func amplitude(s []float64, freq, rate float64) float64 {
	s = s[len(s)/10 : len(s)-len(s)/10]
	var re, im float64
	for i, v := range s {
		ph := 2 * math.Pi * freq * float64(i) / rate
		re += v * math.Cos(ph)
		im += v * math.Sin(ph)
	}
	return 2 * math.Hypot(re, im) / float64(len(s))
}

func TestResamplerKeepsPassband(t *testing.T) {
	for _, f := range []float64{300, 1000, 3400, 6000} {
		out := samples(NewResampler().Process(sine(f, 24000, 24000, 10000)))
		if len(out) != 16000 {
			t.Fatalf("%v Hz: %d samples out of 24000, want 16000", f, len(out))
		}
		a := amplitude(out, f, 16000)
		if math.Abs(a-10000) > 10000*0.03 { // within 0.3 dB
			t.Errorf("%v Hz: amplitude %.0f, want about 10000", f, a)
		}
	}
}

func TestResamplerRemovesAliases(t *testing.T) {
	// Tones above 8 kHz would fold back into the phone band: 9 kHz → 7 kHz,
	// 11 kHz → 5 kHz. They must be at least 50 dB down.
	for _, f := range []float64{9000, 10000, 11000} {
		out := samples(NewResampler().Process(sine(f, 24000, 24000, 20000)))
		alias := 16000 - f
		if a := amplitude(out, alias, 16000); a > 20000*math.Pow(10, -50.0/20) {
			t.Errorf("%v Hz leaks as %v Hz with amplitude %.1f", f, alias, a)
		}
	}
}

func TestResamplerChunksMatchOnePiece(t *testing.T) {
	in := sine(440, 24000, 12000, 12000)
	whole := NewResampler().Process(in)

	rng := rand.New(rand.NewSource(1))
	r := NewResampler()
	var got []byte
	for rest := in; len(rest) > 0; {
		n := 1 + rng.Intn(997) // odd sizes split samples in half
		if n > len(rest) {
			n = len(rest)
		}
		got = append(got, r.Process(rest[:n])...)
		rest = rest[n:]
	}
	if !bytes.Equal(got, whole) {
		t.Fatalf("chunked output differs from one piece (%d vs %d bytes)", len(got), len(whole))
	}
}

func TestResamplerNoClickAtStartOrSeams(t *testing.T) {
	// A steady tone in many chunks has no sample-to-sample jump larger than the
	// tone itself can make.
	r := NewResampler()
	in := sine(1000, 24000, 24000, 16000)
	var out []byte
	for i := 0; i < len(in); i += 480 { // 10 ms chunks
		out = append(out, r.Process(in[i:min(i+480, len(in))])...)
	}
	s := samples(out)
	maxStep := 2 * math.Pi * 1000 / 16000 * 16000 * 1.05
	for i := 1; i < len(s); i++ {
		if math.Abs(s[i]-s[i-1]) > maxStep {
			t.Fatalf("jump of %.0f at sample %d", math.Abs(s[i]-s[i-1]), i)
		}
	}
}

func TestResamplerResetAndSilence(t *testing.T) {
	r := NewResampler()
	_ = r.Process(sine(1000, 24000, 2400, 16000))
	r.Reset()
	out := samples(r.Process(make([]byte, 4800)))
	if len(out) != 1600 {
		t.Fatalf("%d samples, want 1600", len(out))
	}
	for i, v := range out {
		if v != 0 {
			t.Fatalf("sample %d is %v after reset, want silence", i, v)
		}
	}
}

func TestResamplerClipsInsteadOfWrapping(t *testing.T) {
	// A full-scale square wave overshoots in the filter (Gibbs); the peaks must
	// clip at full scale, never wrap around to the other sign.
	var in []byte
	for i := 0; i < 4800; i++ {
		v := int16(math.MaxInt16)
		if (i/24)%2 == 1 {
			v = math.MinInt16
		}
		in = binary.LittleEndian.AppendUint16(in, uint16(v))
	}
	s := samples(NewResampler().Process(in))
	var hitMax, hitMin bool
	for i := 200; i < len(s); i++ {
		hitMax = hitMax || s[i] == math.MaxInt16
		hitMin = hitMin || s[i] == math.MinInt16
		// Mid-plateau samples (8 of every 16 at 16 kHz) keep their sign.
		if p := i % 32; p >= 4 && p < 12 && s[i] < 0 {
			t.Fatalf("sample %d wrapped to %v", i, s[i])
		}
	}
	if !hitMax || !hitMin {
		t.Fatalf("overshoot was not clipped at full scale (max %v, min %v)", hitMax, hitMin)
	}
	if clip16(40000) != math.MaxInt16 || clip16(-40000) != math.MinInt16 || clip16(1.6) != 2 {
		t.Fatal("clip16 wrong")
	}
}

func TestRealtimeInputResampling(t *testing.T) {
	raw := sine(3400, 16000, 16000, 10000)
	want := newInputResampler().Process(raw)
	rs := newInputResampler()
	var got []byte
	for len(raw) > 0 {
		n := min(len(raw), 417)
		got = append(got, rs.Process(raw[:n])...)
		raw = raw[n:]
	}
	if !bytes.Equal(got, want) || len(got) != 48000 {
		t.Fatalf("uneven chunks yielded %d bytes", len(got))
	}
	if a := amplitude(samples(got), 3400, 24000); math.Abs(a-10000) > 300 {
		t.Errorf("caller amplitude %f", a)
	}
	if a := amplitude(samples(got), 11400, 24000); a > 32 {
		t.Errorf("high-frequency image %f", a)
	}
}
