package voicepreview

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// fakeGen stands in for OpenAI: it never calls out.
type fakeGen struct {
	calls   atomic.Int32
	release chan struct{} // when set, each call waits for it
	err     error
	pcm     []byte
	rate    int
	text    atomic.Value
	timeout atomic.Int64 // the deadline's distance at the call, ns
}

func (f *fakeGen) gen(ctx context.Context, voice, text string, maxBytes int) ([]byte, int, error) {
	f.calls.Add(1)
	f.text.Store(text)
	if dl, ok := ctx.Deadline(); ok {
		f.timeout.Store(int64(time.Until(dl)))
	}
	if f.release != nil {
		select {
		case <-f.release:
		case <-ctx.Done():
			return nil, 0, ctx.Err()
		}
	}
	if f.err != nil {
		return nil, 0, f.err
	}
	return f.pcm, f.rate, nil
}

var voice = contract.DefaultReceptionistVoice

func TestPreviewIsMadeOnceAndKept(t *testing.T) {
	dir := t.TempDir()
	f := &fakeGen{pcm: bytes.Repeat([]byte{1, 2}, 2400), rate: 24000, release: make(chan struct{})}
	c := New(dir, f.gen)

	// Three phones ask at once: one generation, one file.
	var wg sync.WaitGroup
	got := make([][]byte, 3)
	errs := make([]error, 3)
	for i := range got {
		wg.Add(1)
		go func() {
			defer wg.Done()
			got[i], errs[i] = c.Preview(context.Background(), voice)
		}()
	}
	time.Sleep(50 * time.Millisecond)
	close(f.release)
	wg.Wait()
	for i := range got {
		if errs[i] != nil || !bytes.Equal(got[i], got[0]) {
			t.Fatalf("request %d: %d bytes, %v", i, len(got[i]), errs[i])
		}
	}
	if n := f.calls.Load(); n != 1 {
		t.Errorf("%d generations, want 1", n)
	}
	if f.text.Load() != contract.AssistantVoicePreviewText {
		t.Errorf("text %q", f.text.Load())
	}
	if d := time.Duration(f.timeout.Load()); d <= 0 || d > Timeout {
		t.Errorf("generation deadline %v away, want within %v", d, Timeout)
	}
	wav := got[0]
	if string(wav[:4]) != "RIFF" || binary.LittleEndian.Uint32(wav[24:]) != 24000 || binary.LittleEndian.Uint16(wav[22:]) != 1 ||
		!bytes.Equal(wav[wavHeaderBytes:], f.pcm) {
		t.Errorf("not a 24 kHz mono WAV of the samples")
	}

	// A new cache on the same state directory reads the file.
	again, err := New(dir, nil).Preview(context.Background(), voice)
	if err != nil || !bytes.Equal(again, wav) {
		t.Errorf("kept sample: %d bytes, %v", len(again), err)
	}
	files, _ := filepath.Glob(filepath.Join(dir, Dir, "*"))
	if len(files) != 1 || filepath.Ext(files[0]) != ".wav" {
		t.Errorf("files %v", files)
	}

	// A damaged file is made again.
	if err := os.WriteFile(files[0], []byte("RIFF"), 0o600); err != nil {
		t.Fatal(err)
	}
	f.release = nil
	if b, err := c.Preview(context.Background(), voice); err != nil || !bytes.Equal(b, wav) || f.calls.Load() != 2 {
		t.Errorf("after damage: %d bytes, %v, %d generations", len(b), err, f.calls.Load())
	}
}

func TestPreviewRefusals(t *testing.T) {
	dir := t.TempDir()
	boom := errors.New("openai down")
	f := &fakeGen{err: boom}
	c := New(dir, f.gen)

	for _, id := range []string{"", "nl-nl-gone-1", "../state", "CEDAR"} {
		if _, err := c.Preview(context.Background(), id); !errors.Is(err, ErrUnknownVoice) {
			t.Errorf("voice %q: %v", id, err)
		}
	}
	if f.calls.Load() != 0 {
		t.Error("an unknown voice reached the generator")
	}
	if _, err := New(dir, nil).Preview(context.Background(), voice); !errors.Is(err, ErrNoAssistant) {
		t.Errorf("no generator: %v", err)
	}

	// A failure keeps nothing, so the next request tries again.
	if _, err := c.Preview(context.Background(), voice); !errors.Is(err, boom) {
		t.Errorf("failure: %v", err)
	}
	if files, _ := filepath.Glob(filepath.Join(dir, Dir, "*")); len(files) != 0 {
		t.Errorf("kept after a failure: %v", files)
	}

	// Output the cache won't keep.
	for _, g := range []*fakeGen{
		{pcm: nil, rate: 24000},
		{pcm: make([]byte, MaxPCMBytes+2), rate: 24000},
		{pcm: make([]byte, 100), rate: 0},
		{pcm: make([]byte, 100), rate: 96000},
	} {
		if _, err := New(dir, g.gen).Preview(context.Background(), voice); err == nil {
			t.Errorf("kept %d bytes at %d Hz", len(g.pcm), g.rate)
		}
	}

	// A request that ends while another generates stops waiting.
	slow := &fakeGen{pcm: make([]byte, 100), rate: 24000, release: make(chan struct{})}
	c = New(dir, slow.gen)
	first := make(chan error, 1)
	go func() {
		_, err := c.Preview(context.Background(), voice)
		first <- err
	}()
	for slow.calls.Load() == 0 {
		time.Sleep(time.Millisecond)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	if _, err := c.Preview(ctx, voice); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("waiting request: %v", err)
	}
	close(slow.release)
	if err := <-first; err != nil {
		t.Errorf("first request: %v", err)
	}
}
