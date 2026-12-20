package engine

import (
	"context"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// AssistantProbe is an Assistant capable of running a setup-only OpenAI Realtime
// health probe without audio, Asterisk channels or call/usage accounting.
// LiveAssistant implements it.
type AssistantProbe interface {
	Probe(ctx context.Context, voice string) (receptionist.ProbeResult, error)
}

const (
	defaultOpenAICheckInterval = 5 * time.Minute
	defaultOpenAIRetryInterval = 1 * time.Minute
	defaultOpenAIProbeTimeout  = 5 * time.Second
)

func (c *Config) applyAIHealthDefaults() {
	if c.OpenAICheckInterval <= 0 {
		c.OpenAICheckInterval = defaultOpenAICheckInterval
	}
	if c.OpenAIRetryInterval <= 0 {
		c.OpenAIRetryInterval = defaultOpenAIRetryInterval
	}
	if c.OpenAIProbeTimeout <= 0 {
		c.OpenAIProbeTimeout = defaultOpenAIProbeTimeout
	}
}

// StartOpenAIWatch starts the periodic setup-only OpenAI health watcher when
// a probe is available. Safe to call more than once; stopped by Engine.Close.
func (e *Engine) StartOpenAIWatch() {
	e.openaiWatchOnce.Do(func() {
		if _, ok := e.cfg.Assistant.(AssistantProbe); !ok {
			return
		}
		e.mu.Lock()
		if e.baseCtx.Err() != nil {
			e.mu.Unlock()
			return
		}
		e.wg.Add(1)
		e.mu.Unlock()
		go e.runOpenAIWatch()
	})
}

// wakeOpenAIWatchLocked nudges the background OpenAI health watcher without
// blocking. immediate=true requests a prompt check (e.g. when the receptionist
// is turned on); immediate=false only reschedules the wait timer (e.g. after a
// live call updates OpenAI state).
func (e *Engine) wakeOpenAIWatchLocked(immediate bool) {
	if immediate {
		// A check requested after re-enabling the assistant supersedes
		// any setup still running for its previous configuration.
		e.openaiHealthSeq++
		e.openaiProbeNow = true
	}
	if e.openaiWake == nil {
		return
	}
	select {
	case e.openaiWake <- struct{}{}:
	default:
	}
}

func (e *Engine) runOpenAIWatch() {
	defer e.wg.Done()
	// Check promptly at startup, including a failure saved before restart.
	e.ProbeOpenAIOnce(e.baseCtx)
	for {
		wait := e.nextOpenAIProbeWait()
		timer := time.NewTimer(wait)
		select {
		case <-e.baseCtx.Done():
			timer.Stop()
			return
		case <-timer.C:
			e.ProbeOpenAIOnce(e.baseCtx)
		case <-e.openaiWake:
			if !timer.Stop() {
				select {
				case <-timer.C:
				default:
				}
			}
			e.mu.Lock()
			now := e.openaiProbeNow
			e.openaiProbeNow = false
			e.mu.Unlock()
			if now {
				e.ProbeOpenAIOnce(e.baseCtx)
			}
		}
	}
}

// Manual sends and spam diversion can fail while automatic answering is
// off. Check until recovery in that case, without polling a healthy service
// just because spam diversion is on by default.
func (e *Engine) shouldProbeOpenAILocked() bool {
	return e.AssistantReady() && (e.state.Settings.Receptionist.Enabled || e.state.AIUsage.OpenAIFailed)
}

func (e *Engine) nextOpenAIProbeWait() time.Duration {
	e.mu.RLock()
	defer e.mu.RUnlock()
	normal := e.cfg.OpenAICheckInterval
	retry := min(e.cfg.OpenAIRetryInterval, normal)
	if !e.shouldProbeOpenAILocked() {
		return normal
	}
	if e.openaiLastDeferred {
		return retry
	}
	if e.state.AIUsage.OpenAIFailed {
		if e.openaiLastProbeCategory == "unauthorized" {
			return normal
		}
		return retry
	}
	return normal
}

func (e *Engine) openaiBusyLocked() bool {
	return e.activeCallLocked() != nil || len(e.assistants) > 0 || e.selfTesting || e.restarting != ""
}

// ProbeOpenAIOnce runs at most one bounded, setup-only OpenAI health check if
// configured and idle, for automatic answering or recovery from a known
// failure. It never holds e.mu across network I/O, creates calls, adds
// billing usage, or overwrites a live result that arrived during the probe.
// It returns true when a probe actually executed.
func (e *Engine) ProbeOpenAIOnce(ctx context.Context) bool {
	probe, ok := e.cfg.Assistant.(AssistantProbe)
	if !ok {
		return false
	}
	e.mu.Lock()
	if ctx.Err() != nil || e.baseCtx.Err() != nil {
		e.mu.Unlock()
		return false
	}
	if !e.shouldProbeOpenAILocked() {
		e.openaiLastDeferred = false
		e.mu.Unlock()
		return false
	}
	if e.openaiBusyLocked() {
		e.openaiLastDeferred = true
		e.mu.Unlock()
		return false
	}
	if e.openaiProbing {
		e.mu.Unlock()
		return false
	}
	e.openaiProbing = true
	e.openaiProbeNow = false // this check also serves any queued request
	e.openaiLastDeferred = false
	startSeq := e.openaiHealthSeq
	voice := e.state.Settings.Receptionist.Voice
	e.mu.Unlock()

	pctx, cancel := context.WithTimeout(ctx, e.cfg.OpenAIProbeTimeout)
	stopBase := context.AfterFunc(e.baseCtx, cancel)
	res, err := probe.Probe(pctx, voice)
	stopBase()
	cancel()

	e.mu.Lock()
	e.openaiProbing = false
	if ctx.Err() != nil || e.baseCtx.Err() != nil {
		e.mu.Unlock()
		return true
	}
	if e.openaiHealthSeq != startSeq || voice != e.state.Settings.Receptionist.Voice {
		// A call updated health or the configuration changed during setup.
		e.mu.Unlock()
		return true
	}
	if !e.shouldProbeOpenAILocked() || e.openaiBusyLocked() {
		e.mu.Unlock()
		return true
	}

	prevFailed := e.state.AIUsage.OpenAIFailed
	prevCategory := e.openaiLastProbeCategory
	failed := err != nil
	category := receptionist.ClassifyError(err)

	// Update availability without changing billed usage.
	e.state.AIUsage.OpenAIFailed = failed
	if failed {
		e.openaiLastProbeCategory = category
		if !prevFailed || prevCategory != category {
			e.log.Warn("openai health check failed",
				"openai_probe_source", "probe",
				"openai_probe_category", category,
				"assistant_primary_model", res.PrimaryModel,
				"duration_ms", res.Duration.Milliseconds(),
			)
		}
	} else {
		e.openaiLastProbeCategory = ""
		// A fresh probe completed the same setup as a caller would. Restore
		// the normal preparation timeout for the next call.
		e.assistantOutageUntil = time.Time{}
		if prevFailed {
			e.log.Info("openai health check recovered",
				"openai_probe_source", "probe",
				"assistant_model", res.Model,
				"assistant_primary_model", res.PrimaryModel,
				"assistant_model_fallback", res.Fallback,
				"duration_ms", res.Duration.Milliseconds(),
			)
		}
		if res.Fallback {
			e.log.Warn("openai health check used fallback model",
				"openai_probe_source", "probe",
				"assistant_model", res.Model,
				"assistant_primary_model", res.PrimaryModel,
				"assistant_model_fallback", true,
				"duration_ms", res.Duration.Milliseconds(),
			)
		}
	}
	changed := failed != prevFailed
	if changed {
		e.saveAsyncLocked("OpenAI health check", store.DomainState)
	}
	e.mu.Unlock()

	if changed {
		e.checkAI()
	}
	return true
}

// classifyOutcomeError reduces a short technical error string (from
// receptionist.Outcome.Error or SelfTestReport.Error) to a fixed privacy-safe
// diagnostic category.
func classifyOutcomeError(msg string) string {
	s := strings.ToLower(strings.TrimSpace(msg))
	if s == "" {
		return "none"
	}
	switch {
	case strings.Contains(s, "key refused"), strings.Contains(s, "http 401"), strings.Contains(s, "http 403"):
		return "unauthorized"
	case strings.Contains(s, "close 1007"):
		return "model_invalid_setup"
	case strings.Contains(s, "model ") && strings.Contains(s, "refused"):
		return "model_refused"
	case strings.Contains(s, "http 429"), strings.Contains(s, "quota or rate limit reached"):
		return "rate_limited"
	case strings.Contains(s, "http 5"):
		return "server_error"
	case strings.Contains(s, "http "):
		return "http_error"
	case strings.Contains(s, "close "):
		return "websocket_close"
	case strings.Contains(s, "timeout"), strings.Contains(s, "deadline"):
		return "timeout"
	case strings.Contains(s, "cancel"):
		return "cancelled"
	case strings.Contains(s, "eof"):
		return "eof"
	case strings.Contains(s, "network"):
		return "network"
	case strings.Contains(s, "decode"):
		return "decode_error"
	case strings.Contains(s, "write failed"):
		return "write_failed"
	case s == "openai: no reply":
		return "no_reply"
	case strings.Contains(s, "no media"):
		return "no_media"
	default:
		return "unknown"
	}
}
