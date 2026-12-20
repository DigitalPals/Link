package receptionist

import (
	"bytes"
	"testing"
)

func TestWAVRoundTrip(t *testing.T) {
	pcm := make([]byte, 2*LineRate/10)
	for i := range pcm {
		pcm[i] = byte(i)
	}
	got, err := DecodeWAV16k(EncodeWAV16k(1, pcm))
	if err != nil || !bytes.Equal(got, pcm) {
		t.Fatalf("round trip: %v", err)
	}
	if _, err := DecodeWAV16k(EncodeWAV16k(2, pcm)); err == nil {
		t.Fatal("stereo accepted")
	}
	if _, err := DecodeWAV16k([]byte("RIFF....WAVEjunk")); err == nil {
		t.Fatal("no fmt chunk accepted")
	}
	// A 24 kHz file comes back at 16 kHz.
	w := EncodeWAV16k(1, make([]byte, 4800))
	w[24], w[25], w[26] = 0xc0, 0x5d, 0 // 24000
	got, err = DecodeWAV16k(w)
	if err != nil || len(got) < 3000 || len(got) > 3400 {
		t.Fatalf("24 kHz: %d bytes, %v", len(got), err)
	}
}
