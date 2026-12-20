package receptionist

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

const (
	DefaultLiveURL = "wss://" + LiveAPIHost + "/v1/realtime"
	DefaultVoice   = "cedar"
)

// DefaultModels are tried in order: the second when the first is refused.
var DefaultModels = []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"}

// ErrLiveUnauthorized means OpenAI refused the key (HTTP 401 or 403); no
// fallback model is tried.
var ErrLiveUnauthorized = errors.New("openai realtime: key refused")

// LiveTuning controls server VAD and optional reasoning during rehearsals.
type LiveTuning struct {
	Threshold                  float64
	PrefixPaddingMS, SilenceMS int
	ThinkingLevel              string
	Proactive                  bool // Use semantic VAD with low eagerness and allow longer pauses.
}

var DefaultTuning LiveTuning

func (t LiveTuning) empty() bool { return t == LiveTuning{} }

// liveSetup is what Prepare sends in the setup message.
type liveSetup struct {
	URL     string
	APIKey  string
	Models  []string
	Voice   string
	System  string
	Tools   []functionDecl
	Tuning  LiveTuning
	Logger  *slog.Logger
	netDial func(ctx context.Context, network, addr string) (net.Conn, error) // tests
}

// functionDecl is one tool in OpenAI's function-calling schema.
type functionDecl struct {
	Type        string  `json:"type"`
	Name        string  `json:"name"`
	Description string  `json:"description"`
	Parameters  *schema `json:"parameters,omitempty"`
}

type schema struct {
	Type        string             `json:"type"`
	Description string             `json:"description,omitempty"`
	Properties  map[string]*schema `json:"properties,omitempty"`
	Required    []string           `json:"required,omitempty"`
}

// liveClient is one OpenAI Realtime session.
type liveClient struct {
	ws          *wsock.Conn
	input       *Resampler        // owned by the caller audio pump
	transcripts map[string]string // reader only, keyed by committed input item
	model       string

	// The first failed write closes the socket, so the reader ends Run
	// with ai_failed at once: a socket that can't take writes is dead,
	// and the caller would hear nothing.
	failOnce sync.Once
	failMu   sync.Mutex
	writeErr error
}

// dialLive connects and completes setup, trying each model in turn. A model
// that is refused (the socket closes before session.updated) moves on to the
// next one; a refused key or a network error stops at once. A model that
// calls the tuned setup invalid (close code 1007) is tried once more without
// the tuning first, so a setting one model refuses never costs the call.
func dialLive(ctx context.Context, s liveSetup) (*liveClient, error) {
	if s.APIKey == "" {
		return nil, errors.New("openai realtime: no API key")
	}
	url := s.URL
	if url == "" {
		url = DefaultLiveURL
	}
	if err := ValidateLiveModels(s.Models); err != nil {
		return nil, err
	}
	models := EffectiveModels(s.Models)
	primary := models[0]
	var lastErr error
	var fallbackErr error
	for _, model := range models {
		tuningDropped := false
		c, err := dialLiveModel(ctx, url, model, s)
		var refused *modelRefusedError
		if err != nil && errors.As(err, &refused) && refused.invalid && !s.Tuning.empty() {
			if fallbackErr == nil {
				fallbackErr = err
			}
			plain := s
			plain.Tuning = LiveTuning{}
			c, err = dialLiveModel(ctx, url, model, plain)
			tuningDropped = err == nil
		}
		if err == nil {
			// Only prepared calls have a session logger. The health checker
			// records its own result after rejecting stale probes.
			if s.Logger != nil && (c.model != primary || tuningDropped) {
				logLiveFallback(s.Logger, primary, c.model, tuningDropped, ClassifyError(fallbackErr))
			}
			return c, nil
		}
		if fallbackErr == nil {
			fallbackErr = err
		}
		lastErr = err
		if !errors.As(err, &refused) {
			return nil, err
		}
	}
	return nil, lastErr
}

// logLiveFallback records a successful OpenAI Realtime model or untuned-setup
// fallback using only validated bare model identifiers, booleans and fixed
// error categories (never keys, prompts, caller details or remote error text).
func logLiveFallback(logger *slog.Logger, primary, model string, tuningDropped bool, category string) {
	if !ValidLiveModelID(primary) || !ValidLiveModelID(model) {
		return
	}
	logger.Warn("openai realtime used fallback",
		"assistant_model", model,
		"assistant_primary_model", primary,
		"assistant_model_fallback", model != primary,
		"assistant_tuning_dropped", tuningDropped,
		"assistant_error_category", category,
	)
}

type modelRefusedError struct {
	model   string
	invalid bool // close code 1007: the setup has a field this model refuses
	cause   error
}

// Error names the model and the close code or HTTP status: never the
// close reason, which can echo the setup (liveError).
func (e *modelRefusedError) Error() string {
	return fmt.Sprintf("openai realtime: model %s refused%s", e.model, failureDetail(e.cause))
}

func (e *modelRefusedError) Unwrap() error { return e.cause }

// liveError is a failure of the OpenAI session, for a log line: what
// failed, with the WebSocket close code or HTTP status when there is one.
// Its text never carries OpenAI's own words: a close reason can echo the
// setup, and the setup holds the prompt with the caller's first name
// (call-service-api.md 8). Unwrap keeps the cause for errors.Is and As.
type liveError struct {
	op    string
	cause error
}

func (e *liveError) Error() string {
	return "openai realtime: " + e.op + " failed" + failureDetail(e.cause)
}

func (e *liveError) Unwrap() error { return e.cause }

// failureDetail is a fixed word for err's kind: the close code, the HTTP
// status, a timeout, the end of the stream or the network; "" otherwise.
func failureDetail(err error) string {
	var ce *wsock.CloseError
	var he *wsock.HandshakeError
	var ne net.Error
	switch {
	case err == nil:
		return ""
	case errors.As(err, &ce):
		return fmt.Sprintf(" (close %d)", ce.Code)
	case errors.As(err, &he):
		return fmt.Sprintf(" (http %d)", he.Status)
	case errors.Is(err, context.Canceled):
		return " (cancelled)"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &ne) && ne.Timeout():
		return " (timeout)"
	case errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		return " (eof)"
	case errors.As(err, &ne):
		return " (network)"
	}
	return ""
}

func dialLiveModel(ctx context.Context, url, model string, s liveSetup) (*liveClient, error) {
	h := http.Header{}
	h.Set("Authorization", "Bearer "+s.APIKey) // in a header only, never in the URL
	ws, err := wsock.Dial(ctx, url+"?model="+model, wsock.DialOptions{Header: h, WriteTimeout: 5 * time.Second, NetDial: s.netDial})
	if err != nil {
		var he *wsock.HandshakeError
		if errors.As(err, &he) && (he.Status == http.StatusUnauthorized || he.Status == http.StatusForbidden) {
			return nil, ErrLiveUnauthorized
		}
		if errors.As(err, &he) && he.Status == http.StatusNotFound {
			return nil, &modelRefusedError{model: model, cause: err}
		}
		return nil, &liveError{op: "connect", cause: err}
	}
	c := &liveClient{ws: ws, model: model, input: newInputResampler(), transcripts: make(map[string]string)}

	if err := c.send(map[string]any{"type": "session.update", "session": setupMessage(model, s)}); err != nil {
		_ = ws.Close()
		return nil, &liveError{op: "send setup", cause: err}
	}

	// The deadline goes first: set after the cancel's past one, it would
	// undo a cancel that came in between.
	_ = ws.SetReadDeadline(time.Now().Add(15 * time.Second))
	stop := context.AfterFunc(ctx, func() { _ = ws.SetReadDeadline(time.Unix(1, 0)) })
	defer stop()
	for {
		msg, err := c.read()
		if err != nil {
			_ = ws.Close()
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			var refused *modelRefusedError
			if errors.As(err, &refused) || errors.Is(err, ErrLiveUnauthorized) {
				return nil, err
			}
			var ce *wsock.CloseError
			if errors.As(err, &ce) {
				if ce.Code == 1008 && strings.Contains(strings.ToLower(ce.Reason), "api key") {
					return nil, ErrLiveUnauthorized
				}
				return nil, &modelRefusedError{model: model, invalid: ce.Code == 1007, cause: err}
			}
			return nil, &liveError{op: "setup", cause: err}
		}
		if msg.Ready {
			if !stop() { // ctx ended: its past deadline may land after any clearing
				_ = ws.Close()
				return nil, ctx.Err()
			}
			_ = ws.SetReadDeadline(time.Time{})
			return c, nil
		}
	}
}

// setupMessage uses the GA Realtime schema. Call audio is 24 kHz mono PCM
// in both directions. Keep automatic language detection for English callers.
func setupMessage(model string, s liveSetup) map[string]any {
	format := map[string]any{"type": "audio/pcm", "rate": 24000}
	t := s.Tuning
	vad := map[string]any{"type": "server_vad", "interrupt_response": true, "create_response": true}
	if t.Threshold > 0 {
		vad["threshold"] = t.Threshold
	}
	if t.PrefixPaddingMS > 0 {
		vad["prefix_padding_ms"] = t.PrefixPaddingMS
	}
	if t.SilenceMS > 0 {
		vad["silence_duration_ms"] = t.SilenceMS
	}
	if t.Proactive {
		vad = map[string]any{"type": "semantic_vad", "eagerness": "low", "interrupt_response": true, "create_response": true}
	}
	setup := map[string]any{
		"type":              "realtime",
		"model":             model,
		"instructions":      s.System,
		"output_modalities": []string{"audio"},
		"audio": map[string]any{
			"input": map[string]any{
				"format":         format,
				"turn_detection": vad,
				"transcription":  map[string]string{"model": "gpt-transcribe"},
			},
			"output": map[string]any{"format": format, "voice": orDefault(s.Voice, DefaultVoice)},
		},
	}
	if len(s.Tools) > 0 {
		setup["tools"] = s.Tools
	}
	if t.ThinkingLevel != "" && model == "gpt-realtime-2.1" {
		setup["reasoning"] = map[string]string{"effort": strings.ToLower(t.ThinkingLevel)}
	}
	return setup
}

func orDefault(v, d string) string {
	if v == "" {
		return d
	}
	return v
}

func (c *liveClient) send(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	if err := c.ws.WriteMessage(wsock.Text, b); err != nil {
		c.fail(err)
		return err
	}
	return nil
}

// fail closes the session after a failed write and keeps the first error.
func (c *liveClient) fail(err error) {
	c.failOnce.Do(func() {
		c.failMu.Lock()
		c.writeErr = err
		c.failMu.Unlock()
		_ = c.ws.Close()
	})
}

// failure is the write error that closed the session, or nil.
func (c *liveClient) failure() error {
	c.failMu.Lock()
	defer c.failMu.Unlock()
	return c.writeErr
}

// ping sends a keepalive; a failure closes the session like a failed write.
func (c *liveClient) ping() error {
	if err := c.ws.Ping(); err != nil {
		c.fail(err)
		return err
	}
	return nil
}

// sendAudio is only called by the media reader. Keep the resampler's
// filter state across 20 ms frames.
func (c *liveClient) sendAudio(pcm []byte) error {
	return c.send(map[string]any{"type": "input_audio_buffer.append", "audio": c.input.Process(pcm)})
}

func (c *liveClient) createResponse() error {
	return c.send(map[string]string{"type": "response.create"})
}

func (c *liveClient) addText(text string) error {
	item := map[string]any{"type": "message", "role": "user", "content": []any{map[string]string{"type": "input_text", "text": text}}}
	return c.send(map[string]any{"type": "conversation.item.create", "item": item})
}

func (c *liveClient) sendText(text string) error {
	if err := c.addText(text); err != nil {
		return err
	}
	return c.createResponse()
}

func (c *liveClient) sendToolResponse(id string, response map[string]any) error {
	if err := c.sendSilentToolResponse(id, response); err != nil {
		return err
	}
	return c.createResponse()
}

// A function output alone never asks the model to speak.
func (c *liveClient) sendSilentToolResponse(id string, response map[string]any) error {
	output, err := json.Marshal(response)
	if err != nil {
		return err
	}
	return c.send(map[string]any{"type": "conversation.item.create", "item": map[string]string{"type": "function_call_output", "call_id": id, "output": string(output)}})
}

func (c *liveClient) truncate(item string, index int, played int64) error {
	return c.send(map[string]any{"type": "conversation.item.truncate", "item_id": item, "content_index": index, "audio_end_ms": played})
}

// Only completed responses may run tools. The API can also send arguments
// deltas and output-item events for a cancelled or incomplete response.
type realtimeEvent struct {
	Type         string                      `json:"type"`
	ItemID       string                      `json:"item_id"`
	ContentIndex int                         `json:"content_index"`
	Delta        string                      `json:"delta"`
	Transcript   string                      `json:"transcript"`
	Error        struct{ Type, Code string } `json:"error"`
	Response     struct {
		Status string
		Output []struct {
			Type, Name, Arguments, Status string
			CallID                        string `json:"call_id"`
		}
	} `json:"response"`
}

type liveMessage struct {
	Ready         bool
	ServerContent *serverContent
	Calls         []functionCall
	Cancelled     []string
}

type serverContent struct {
	PCM                                           []byte
	ItemID                                        string
	ContentIndex                                  int
	TurnComplete, Interrupted, GenerationComplete bool
	InputDone                                     bool
	InputTranscription, OutputTranscription       *transcription
}
type transcription struct{ Text string }
type functionCall struct {
	silent   bool
	ID, Name string
	Args     json.RawMessage
}

func (c *liveClient) read() (*liveMessage, error) {
	for {
		_, data, err := c.ws.ReadMessage()
		if err != nil {
			return nil, err
		}
		var ev realtimeEvent
		if err = json.Unmarshal(data, &ev); err != nil {
			return nil, &liveError{op: "decode message", cause: err}
		}
		m, err := c.translate(ev)
		if m != nil || err != nil {
			return m, err
		}
	}
}

func (c *liveClient) translate(ev realtimeEvent) (*liveMessage, error) {
	sc := &serverContent{ItemID: ev.ItemID, ContentIndex: ev.ContentIndex}
	m := &liveMessage{ServerContent: sc}
	switch ev.Type {
	case "session.updated":
		return &liveMessage{Ready: true}, nil
	case "error":
		// Never return the provider's error text, which may echo private input.
		switch ev.Error.Code {
		case "invalid_api_key", "invalid_authentication", "insufficient_permissions":
			return nil, ErrLiveUnauthorized
		case "model_not_found", "model_not_supported":
			return nil, &modelRefusedError{model: c.model}
		case "conversation_already_has_active_response":
			// A system cue raced automatic turn detection. The current response
			// already covers this turn. Do not speak over it.
			return nil, nil
		case "rate_limit_exceeded", "insufficient_quota", "credit_balance_exhausted":
			return nil, errQuota
		}
		if ev.Error.Type == "invalid_request_error" {
			return nil, &modelRefusedError{model: c.model, invalid: true}
		}
		return nil, &liveError{op: "provider"}
	case "input_audio_buffer.speech_started":
		sc.Interrupted = true
	case "response.output_audio.delta":
		pcm, err := base64.StdEncoding.DecodeString(ev.Delta)
		if err != nil {
			return nil, &liveError{op: "decode message", cause: err}
		}
		sc.PCM = pcm
	case "response.output_audio.done":
		sc.GenerationComplete = true
	case "response.output_audio_transcript.delta":
		sc.OutputTranscription = &transcription{ev.Delta}
	case "conversation.item.input_audio_transcription.delta":
		c.transcripts[ev.ItemID] += ev.Delta
		sc.InputTranscription = &transcription{ev.Delta}
	case "conversation.item.input_audio_transcription.completed":
		// Some models only send a final transcript. Never repeat deltas already
		// shown by the apps, even if a final transcript corrected punctuation.
		sent := c.transcripts[ev.ItemID]
		delete(c.transcripts, ev.ItemID)
		suffix, ok := strings.CutPrefix(ev.Transcript, sent)
		if ok && suffix != "" {
			sc.InputTranscription = &transcription{suffix}
		}
		sc.InputDone = true
	case "conversation.item.input_audio_transcription.failed":
		delete(c.transcripts, ev.ItemID)
		sc.InputDone = true
	case "response.done":
		switch ev.Response.Status {
		case "completed":
			sc.TurnComplete = true
			for _, item := range ev.Response.Output {
				if item.Type != "function_call" || item.Status != "completed" || item.CallID == "" {
					continue
				}
				m.Calls = append(m.Calls, functionCall{ID: item.CallID, Name: item.Name, Args: json.RawMessage(item.Arguments)})
			}
		case "cancelled":
			for _, item := range ev.Response.Output {
				if item.Type == "function_call" && item.CallID != "" {
					m.Cancelled = append(m.Cancelled, item.CallID)
				}
			}
			sc.TurnComplete = true
		default:
			return nil, &liveError{op: "response"}
		}
	default:
		return nil, nil
	}
	return m, nil
}

var errQuota = errors.New("openai realtime: quota or rate limit reached")

func (sc *serverContent) audio() ([]byte, int) { return sc.PCM, 24000 }
func (c *liveClient) close()                   { _ = c.ws.Close() }
