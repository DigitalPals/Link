// Package voicepreview makes and keeps the assistant's voice samples
// (GET /v1/assistant/voices/{voice_id}/preview): the fixed greeting
// contract.AssistantVoicePreviewText spoken in each voice of
// contract.ReceptionistVoices, as a WAV file.
//
// A sample is made once per voice, through the OpenAI Realtime client, and
// kept under the state directory; later requests read the file. Only the
// fixed text goes to OpenAI, never anything about a call or a person.
package voicepreview

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// Limits.
const (
	// Timeout bounds one sample's generation.
	Timeout = 20 * time.Second
	// MaxPCMBytes caps a sample's audio: about 21 s at OpenAI's 24 kHz.
	MaxPCMBytes = 1 << 20
	// Dir is the cache's folder under the state directory.
	Dir = "voice-previews"
)

// wavHeaderBytes is the size of receptionist.EncodeWAV's header.
const wavHeaderBytes = 44

var (
	// ErrUnknownVoice: the id isn't one of contract.ReceptionistVoices.
	ErrUnknownVoice = errors.New("voicepreview: unknown voice")
	// ErrNoAssistant: the assistant has no working OpenAI key. A Generator
	// wraps it when OpenAI refuses the key.
	ErrNoAssistant = errors.New("voicepreview: the assistant has no working OpenAI key")
)

// Generator speaks text in voice: 16-bit mono PCM and its sample rate. It
// gets at most maxBytes of audio and stops when ctx ends.
type Generator func(ctx context.Context, voice, text string, maxBytes int) (pcm []byte, rate int, err error)

// Cache makes each voice's sample at most once at a time and keeps it.
type Cache struct {
	dir      string
	gen      Generator
	timeout  time.Duration
	maxBytes int
	// sem lets one generation run at a time.
	sem chan struct{}
}

// New keeps the samples under stateDir/voice-previews and makes missing
// ones with gen.
func New(stateDir string, gen Generator) *Cache {
	return &Cache{dir: filepath.Join(stateDir, Dir), gen: gen, timeout: Timeout, maxBytes: MaxPCMBytes, sem: make(chan struct{}, 1)}
}

// Preview returns voice's sample as a WAV file: the kept one, or a new one
// made within Timeout (one at a time) and kept. The first request for a
// voice waits for it; ctx ends the wait and the generation.
func (c *Cache) Preview(ctx context.Context, voice string) ([]byte, error) {
	if !contract.ReceptionistVoiceValid(voice) {
		return nil, ErrUnknownVoice
	}
	path := c.path(voice)
	if b, ok := c.read(path); ok {
		return b, nil
	}
	if c.gen == nil {
		return nil, ErrNoAssistant
	}

	select {
	case c.sem <- struct{}{}:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	defer func() { <-c.sem }()
	if b, ok := c.read(path); ok { // made while this one waited
		return b, nil
	}

	gctx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()
	pcm, rate, err := c.gen(gctx, voice, contract.AssistantVoicePreviewText, c.maxBytes)
	switch {
	case err != nil:
		return nil, err
	case len(pcm) < 2 || len(pcm) > c.maxBytes:
		return nil, fmt.Errorf("voicepreview: sample of %d bytes", len(pcm))
	case rate < 8000 || rate > 48000:
		return nil, fmt.Errorf("voicepreview: sample rate %d Hz", rate)
	}
	wav := receptionist.EncodeWAV(rate, 1, pcm[:len(pcm)&^1])
	if err := writeAtomic(c.dir, filepath.Base(path), wav); err != nil {
		return nil, err
	}
	return wav, nil
}

// path names the sample by voice and text, so a new text makes new
// samples.
func (c *Cache) path(voice string) string {
	sum := sha256.Sum256([]byte(contract.AssistantVoicePreviewText))
	return filepath.Join(c.dir, voice+"-"+hex.EncodeToString(sum[:4])+".wav")
}

// read returns a kept sample when it is there and looks whole.
func (c *Cache) read(path string) ([]byte, bool) {
	f, err := os.Open(path)
	if err != nil {
		return nil, false
	}
	defer f.Close()
	b, err := io.ReadAll(io.LimitReader(f, int64(c.maxBytes+wavHeaderBytes+1)))
	if err != nil || len(b) <= wavHeaderBytes || len(b) > c.maxBytes+wavHeaderBytes ||
		!bytes.HasPrefix(b, []byte("RIFF")) || string(b[8:12]) != "WAVE" {
		return nil, false
	}
	return b, true
}

// writeAtomic writes name in dir through a temporary file and a rename.
func writeAtomic(dir, name string, data []byte) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, "."+name+"-*.tmp")
	if err != nil {
		return err
	}
	tmp := f.Name()
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = os.Rename(tmp, filepath.Join(dir, name))
	}
	if err != nil {
		_ = os.Remove(tmp)
		return fmt.Errorf("voicepreview: keep the sample: %w", err)
	}
	return nil
}
