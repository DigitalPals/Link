package receptionist

import (
	"bytes"
	"context"
	"testing"
	"time"
)

func TestGreetingWaitsForTwoWayAudio(t *testing.T) {
	for _, cancel := range []bool{false, true} {
		now := time.Now()
		var heard []byte
		p := newPlayer(func(b []byte) error { heard = append(heard, b...); return nil })
		p.now = func() time.Time { return now }
		gate := make(chan struct{})
		p.audioReady = gate
		greeting := bytes.Repeat([]byte{7}, FrameBytes*2)
		p.push(greeting)
		tick := func() {
			if err := p.tick(context.Background()); err != nil {
				t.Fatal(err)
			}
			now = now.Add(FrameDuration)
		}
		for range 80 {
			tick()
		}
		if len(heard) != 80*FrameBytes || !bytes.Equal(heard, make([]byte, len(heard))) || !p.first().IsZero() {
			t.Fatal("speech escaped before two-way verification or missing priming frames")
		}
		heard = nil
		if cancel {
			p.flush()
			greeting = nil
		}
		close(gate)
		tick()
		if !bytes.Equal(heard, greeting) || p.playbackGaps() != 0 {
			t.Fatal("greeting cut, replayed or counted as a gap")
		}
	}
}
