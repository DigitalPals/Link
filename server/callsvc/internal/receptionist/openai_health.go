package receptionist

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

// probePrompt is the minimal fixed instruction sent during setup-only OpenAI
// Realtime health probes. No caller info, tools, audio or text turns are ever sent.
const probePrompt = "Health check."

// ProbeResult describes a setup-only OpenAI Realtime health check.
type ProbeResult struct {
	Model        string        // model that accepted setup (empty on failure)
	PrimaryModel string        // first configured model tried
	Fallback     bool          // true when Model != PrimaryModel
	Duration     time.Duration // elapsed handshake + setup time
}

// Probe performs a bounded, setup-only OpenAI Realtime health check: it dials the
// configured Realtime endpoint, completes model setup (trying configured fallback
// models if the primary is refused), and immediately closes the socket without
// sending any audio or user turns.
func Probe(ctx context.Context, cfg Config) (ProbeResult, error) {
	start := time.Now()
	if cfg.APIKey == "" {
		return ProbeResult{Duration: time.Since(start)}, fmtConfigErr("no API key")
	}
	if err := ValidateLiveModels(cfg.Models); err != nil {
		return ProbeResult{Duration: time.Since(start)}, err
	}
	models := EffectiveModels(cfg.Models)
	primary := models[0]
	live, err := dialLive(ctx, liveSetup{
		URL:     cfg.LiveURL,
		APIKey:  cfg.APIKey,
		Models:  models,
		Voice:   cfg.Voice,
		System:  probePrompt,
		netDial: cfg.netDial,
	})
	dur := time.Since(start)
	if err != nil {
		return ProbeResult{PrimaryModel: primary, Duration: dur}, err
	}
	model := live.model
	live.close()
	return ProbeResult{
		Model:        model,
		PrimaryModel: primary,
		Fallback:     model != primary,
		Duration:     dur,
	}, nil
}

func fmtConfigErr(msg string) error {
	return errors.Join(ErrInvalidLiveConfig, errors.New(msg))
}

// ClassifyError maps an OpenAI Realtime error to a fixed privacy-safe diagnostic
// category. It never returns remote error text, close reasons, prompts or keys.
func ClassifyError(err error) string {
	if err == nil {
		return "none"
	}
	var refused *modelRefusedError
	var he *wsock.HandshakeError
	var ce *wsock.CloseError
	var ne net.Error
	var le *liveError

	switch {
	case errors.Is(err, errQuota):
		return "rate_limited"
	case errors.Is(err, ErrInvalidLiveConfig):
		return "config_invalid"
	case errors.Is(err, ErrLiveUnauthorized):
		return "unauthorized"
	case errors.As(err, &refused):
		if refused.invalid {
			return "model_invalid_setup"
		}
		return "model_refused"
	case errors.Is(err, context.Canceled):
		return "cancelled"
	case errors.Is(err, context.DeadlineExceeded):
		return "timeout"
	case errors.As(err, &he):
		switch {
		case he.Status == http.StatusTooManyRequests:
			return "rate_limited"
		case he.Status >= 500:
			return "server_error"
		default:
			return "http_error"
		}
	case errors.As(err, &ce):
		return "websocket_close"
	case errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		return "eof"
	case errors.As(err, &ne):
		if ne.Timeout() {
			return "timeout"
		}
		return "network"
	case errors.As(err, &le) && le.op == "decode message":
		return "decode_error"
	default:
		return "unknown"
	}
}
