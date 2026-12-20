package engine

import (
	"context"
	"errors"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// LiveAssistant prepares real OpenAI Realtime sessions through the bridge in
// internal/receptionist, with media channels on Asterisk's own HTTP server.
type LiveAssistant struct {
	cfg          receptionist.Config
	asteriskHTTP string
}

// NewLiveAssistant returns the assistant for cfg (cfg.APIKey is required)
// whose media sockets go to asteriskHTTP (http://127.0.0.1:8088). The
// engine, not the bridge, decides when a put-through stops ringing, so the
// bridge waits for its answer a little longer than the phones ring.
func NewLiveAssistant(cfg receptionist.Config, asteriskHTTP string) (*LiveAssistant, error) {
	if cfg.APIKey == "" {
		return nil, errors.New("receptionist: no OpenAI key")
	}
	if err := receptionist.ValidateLiveModels(cfg.Models); err != nil {
		return nil, err
	}
	if cfg.MaxDuration <= 0 {
		cfg.MaxDuration = contract.AssistantMaxCallDuration
	}
	if cfg.PutThroughTimeout <= 0 {
		cfg.PutThroughTimeout = contract.PutThroughRingTimeout + contract.JoinTimeout + 5*time.Second
	}
	if _, err := receptionist.MediaURL(asteriskHTTP, "check"); err != nil {
		return nil, err
	}
	cfg.Models = receptionist.EffectiveModels(cfg.Models)
	return &LiveAssistant{cfg: cfg, asteriskHTTP: asteriskHTTP}, nil
}

// Prepare implements Assistant.
func (a *LiveAssistant) Prepare(ctx context.Context, call receptionist.CallContext, h receptionist.Handler) (AssistantSession, error) {
	s, err := receptionist.Prepare(ctx, a.cfg, call, h)
	if err != nil {
		return nil, err
	}
	return &liveSession{s: s, asteriskHTTP: a.asteriskHTTP}, nil
}

type liveSession struct {
	s            *receptionist.Session
	asteriskHTTP string
	media        *receptionist.MediaConn
}

func (l *liveSession) Connect(ctx context.Context, connectionID string) error {
	m, err := receptionist.DialMedia(ctx, l.asteriskHTTP, connectionID)
	if err != nil {
		return err
	}
	l.media = m
	return nil
}

func (l *liveSession) WaitForAudio(ready <-chan struct{}) { l.s.AudioReady = ready }

func (l *liveSession) Run(ctx context.Context) receptionist.Outcome {
	if l.media == nil {
		return receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, FirstAudioMS: -1,
			Error: "no media connection"}
	}
	return l.s.Run(ctx, l.media)
}

func (l *liveSession) Close() {
	l.s.Close()
	if l.media != nil {
		_ = l.media.Close()
	}
}

// DialCaller implements SelfTestDialer: the self-test caller's media
// socket on the same Asterisk.
func (a *LiveAssistant) DialCaller(ctx context.Context, connectionID string) (CallerLine, error) {
	m, err := receptionist.DialMedia(ctx, a.asteriskHTTP, connectionID)
	if err != nil {
		return nil, err
	}
	return m, nil
}

// Probe implements AssistantProbe: setup-only OpenAI Realtime check with no audio
// or Asterisk channels.
func (a *LiveAssistant) Probe(ctx context.Context, voice string) (receptionist.ProbeResult, error) {
	cfg := a.cfg
	cfg.Voice = voice
	return receptionist.Probe(ctx, cfg)
}
