package receptionist

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"strings"
	"testing"
	"time"
)

func TestSpeakReadsTheTextInTheVoice(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	cfg := Config{APIKey: testKey, LiveURL: fake.url(), Voice: "ash"}
	want := tone24(440, 300*time.Millisecond)

	type result struct {
		pcm  []byte
		rate int
		err  error
	}
	done := make(chan result, 1)
	go func() {
		pcm, rate, err := Speak(context.Background(), cfg, "marin", "Goedendag.", 1<<20)
		done <- result{pcm, rate, err}
	}()
	live := fake.next(t)
	sc := live.setup["audio"].(map[string]any)["output"].(map[string]any)
	if v := sc["voice"]; v != "marin" {
		t.Errorf("voice %v", v)
	}
	if _, ok := live.setup["tools"]; ok {
		t.Error("the sample's session offers tools")
	}
	if cc := live.expect(t, "message", 2*time.Second); userText(cc) != "Goedendag." {
		t.Errorf("text %v", cc)
	}
	live.speak(t, want, "Goedendag.", true)

	select {
	case r := <-done:
		if r.err != nil || r.rate != 24000 || !bytes.Equal(r.pcm, want) {
			t.Fatalf("Speak = %d bytes at %d Hz, %v; want %d bytes at 24000 Hz", len(r.pcm), r.rate, r.err, len(want))
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Speak did not return")
	}
}

func TestSpeakStops(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	cfg := Config{APIKey: testKey, LiveURL: fake.url()}

	// Too much audio.
	done := make(chan error, 1)
	go func() {
		_, _, err := Speak(context.Background(), cfg, "", "Goedendag.", 1000)
		done <- err
	}()
	live := fake.next(t)
	if v := live.setup["audio"].(map[string]any)["output"].(map[string]any)["voice"]; v != DefaultVoice {
		t.Errorf("voice %v, want the default", v)
	}
	live.speak(t, tone24(440, 100*time.Millisecond), "", false)
	if err := <-done; !errors.Is(err, ErrPreviewTooLong) {
		t.Errorf("too long: %v", err)
	}

	// A turn without audio.
	go func() {
		_, _, err := Speak(context.Background(), cfg, "", "Goedendag.", 1<<20)
		done <- err
	}()
	live = fake.next(t)
	live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	if err := <-done; err == nil || !strings.Contains(err.Error(), "no audio") {
		t.Errorf("no audio: %v", err)
	}

	// The context ends while OpenAI says nothing.
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	go func() {
		_, _, err := Speak(ctx, cfg, "", "Goedendag.", 1<<20)
		done <- err
	}()
	fake.next(t)
	select {
	case err := <-done:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("deadline: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Speak ignored its context")
	}

	// No key: nothing is dialled.
	if _, _, err := Speak(context.Background(), Config{LiveURL: fake.url()}, "", "Goedendag.", 1<<20); err == nil {
		t.Error("Speak without a key")
	}
}

func TestEncodeWAVAtAnyRate(t *testing.T) {
	pcm := tone24(440, 100*time.Millisecond)
	wav := EncodeWAV(24000, 1, pcm)
	if rate, bps := binary.LittleEndian.Uint32(wav[24:]), binary.LittleEndian.Uint32(wav[28:]); rate != 24000 || bps != 48000 {
		t.Errorf("header says %d Hz, %d bytes/s", rate, bps)
	}
	if back, err := DecodeWAV16k(wav); err != nil || len(back) == 0 {
		t.Fatalf("decode 24 kHz WAV: %d bytes, %v", len(back), err)
	}
	if !bytes.Equal(EncodeWAV16k(1, pcm), EncodeWAV(16000, 1, pcm)) {
		t.Error("EncodeWAV16k differs from EncodeWAV at 16 kHz")
	}
}
