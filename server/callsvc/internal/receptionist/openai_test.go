package receptionist

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

// cancelAtSetupDeadline ends the context when the setup wait sets its read
// deadline, and lets a past read deadline (the cancel's) land before that
// one does: the order a cancel in the window between the two could give.
type cancelAtSetupDeadline struct {
	net.Conn
	cancel context.CancelFunc
	poked  chan struct{}
	once   sync.Once
}

func (c *cancelAtSetupDeadline) SetReadDeadline(t time.Time) error {
	if !t.IsZero() && t.Before(time.Now()) {
		err := c.Conn.SetReadDeadline(t)
		select {
		case c.poked <- struct{}{}:
		default:
		}
		return err
	}
	if !t.IsZero() {
		c.once.Do(func() {
			c.cancel()
			select {
			case <-c.poked:
			case <-time.After(200 * time.Millisecond):
			}
		})
	}
	return c.Conn.SetReadDeadline(t)
}

// TestSetupWaitCancelledAtItsDeadline: a context that ends as the setup
// wait sets its deadline still ends the wait at once, with an OpenAI that
// never answers the setup.
func TestSetupWaitCancelledAtItsDeadline(t *testing.T) {
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := wsock.Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		<-release // reads the setup never, answers nothing
	}))
	defer srv.Close()
	defer close(release)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, err := dialLive(ctx, liveSetup{
			URL: "ws" + strings.TrimPrefix(srv.URL, "http"), APIKey: testKey, Models: []string{"gpt-realtime-2.1"},
			netDial: func(ctx context.Context, network, addr string) (net.Conn, error) {
				var d net.Dialer
				nc, err := d.DialContext(ctx, network, addr)
				if err != nil {
					return nil, err
				}
				return &cancelAtSetupDeadline{Conn: nc, cancel: cancel, poked: make(chan struct{}, 1)}, nil
			},
		})
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("dial: %v, want context.Canceled", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("a cancelled setup waited for the 15 s setup deadline")
	}
}

var fullTuning = LiveTuning{Threshold: 0.6, PrefixPaddingMS: 40, SilenceMS: 450, ThinkingLevel: "low"}

func vadConfig(s map[string]any) map[string]any {
	return s["audio"].(map[string]any)["input"].(map[string]any)["turn_detection"].(map[string]any)
}

func TestSetupMessageTuning(t *testing.T) {
	s := setupMessage("gpt-realtime-2.1", liveSetup{System: "x", Tuning: fullTuning})
	vad := vadConfig(s)
	for k, want := range map[string]any{"type": "server_vad", "threshold": 0.6, "prefix_padding_ms": 40, "silence_duration_ms": 450, "interrupt_response": true, "create_response": true} {
		if vad[k] != want {
			t.Errorf("%s=%v want %v", k, vad[k], want)
		}
	}
	if s["reasoning"].(map[string]string)["effort"] != "low" {
		t.Error("missing reasoning")
	}
	s = setupMessage("gpt-realtime-2.1-mini", liveSetup{Tuning: fullTuning})
	if s["reasoning"] != nil || vadConfig(s)["silence_duration_ms"] != 450 {
		t.Error("fallback tuning")
	}
	s = setupMessage("gpt-realtime-2.1", liveSetup{})
	if s["reasoning"] != nil || vadConfig(s)["threshold"] != nil {
		t.Error("defaults overridden")
	}
}

// A model that refuses the tuned setup as invalid (1007) is tried once
// more with the plain setup before the next model.
func TestPrepareRetriesWithoutTheTuning(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	fake.refuseSetup = func(model string, setup map[string]any) (int, string) {
		if _, ok := vadConfig(setup)["silence_duration_ms"]; ok {
			return 1007, "Invalid JSON payload received."
		}
		return 0, ""
	}
	cfg := Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog(), Tuning: &fullTuning}
	sess, err := Prepare(context.Background(), cfg, CallContext{}, &recHandler{})
	if err != nil {
		t.Fatal(err)
	}
	defer sess.Close()
	fake.next(t)
	if sess.Model() != "gpt-realtime-2.1" {
		t.Errorf("model %s, want gpt-realtime-2.1 with the plain setup", sess.Model())
	}
	fake.mu.Lock()
	tried, setups := strings.Join(fake.tried, ","), fake.setups
	fake.mu.Unlock()
	if tried != "gpt-realtime-2.1,gpt-realtime-2.1" {
		t.Errorf("tried %s", tried)
	}
	if _, ok := vadConfig(setups[1])["silence_duration_ms"]; ok || len(setups) != 2 {
		t.Error("the retry still had the tuning")
	}
}

// The first model is missing: the fallback gets the tuning it takes and no
// thinking setting, so a field only one model takes doesn't cost the call.
func TestFallbackModelGetsNoThinking(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	fake.refuse["gpt-realtime-2.1"] = true
	fake.refuseSetup = func(model string, setup map[string]any) (int, string) {
		if _, ok := setup["reasoning"]; ok && model != "gpt-realtime-2.1" {
			return 1007, "Thinking level is not supported for this model."
		}
		return 0, ""
	}
	cfg := Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog(), Tuning: &fullTuning}
	sess, err := Prepare(context.Background(), cfg, CallContext{}, &recHandler{})
	if err != nil {
		t.Fatal(err)
	}
	defer sess.Close()
	fake.next(t)
	fake.mu.Lock()
	tried, setups := strings.Join(fake.tried, ","), fake.setups
	fake.mu.Unlock()
	if sess.Model() != "gpt-realtime-2.1-mini" || tried != "gpt-realtime-2.1,gpt-realtime-2.1-mini" {
		t.Errorf("model %s, tried %s", sess.Model(), tried)
	}
	if _, ok := vadConfig(setups[1])["silence_duration_ms"]; !ok {
		t.Error("the fallback lost the activity detection tuning")
	}
}

// TestErrorsNeverCarryOpenAIsText: a close reason can echo the setup, and
// the setup holds the prompt with the caller's first name. Neither a
// refused setup nor a drop mid-call puts that text in the error or the
// outcome (both reach the engine's logs): only the close code.
func TestErrorsNeverCarryOpenAIsText(t *testing.T) {
	const echoed = "Marieke"
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	fake.refuseSetup = func(string, map[string]any) (int, string) {
		return 1007, "Invalid value at 'setup.system_instruction' (" + echoed + ")"
	}
	_, err := Prepare(context.Background(), Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()},
		CallContext{ContactName: echoed}, &recHandler{})
	if err == nil || strings.Contains(err.Error(), echoed) || !strings.Contains(err.Error(), "1007") {
		t.Errorf("refused setup: %v", err)
	}
	var ce *wsock.CloseError
	if !errors.As(err, &ce) || ce.Code != 1007 {
		t.Errorf("the close is no longer reachable with errors.As: %v", err)
	}

	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", 2*time.Second)
	_ = hs.live.c.CloseWith(1011, "internal error after "+echoed)
	o := hs.outcome(t, 3*time.Second)
	if o.EndReason != EndAIFailed || strings.Contains(o.Error, echoed) || !strings.Contains(o.Error, "1011") {
		t.Errorf("outcome %s %q", o.EndReason, o.Error)
	}
}

func TestDialLiveCustomModelsAndValidation(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	fake.refuse["gpt-realtime-test"] = true

	// Custom models are tried in configured order.
	cfg := Config{
		APIKey:  testKey,
		LiveURL: fake.url(),
		Models:  []string{"gpt-realtime-test", "gpt-realtime-2.1"},
		Logger:  quietLog(),
	}
	sess, err := Prepare(context.Background(), cfg, CallContext{}, &recHandler{})
	if err != nil {
		t.Fatalf("Prepare custom models: %v", err)
	}
	defer sess.Close()
	fake.next(t)
	if sess.Model() != "gpt-realtime-2.1" {
		t.Fatalf("model = %q, want gpt-realtime-2.1", sess.Model())
	}
	fake.mu.Lock()
	tried := strings.Join(fake.tried, ",")
	fake.mu.Unlock()
	if tried != "gpt-realtime-test,gpt-realtime-2.1" {
		t.Fatalf("tried = %q", tried)
	}

	// Unsafe model IDs are rejected before any connection is made.
	if _, err := dialLive(context.Background(), liveSetup{
		URL:    fake.url(),
		APIKey: testKey,
		Models: []string{"models/gpt-realtime-2.1"},
	}); !errors.Is(err, ErrInvalidLiveConfig) {
		t.Fatalf("invalid model err = %v, want ErrInvalidLiveConfig", err)
	}
}

func TestRealtimeOnlyExecutesCompletedTools(t *testing.T) {
	c := &liveClient{}
	var ev realtimeEvent
	if err := json.Unmarshal([]byte(`{"type":"response.done","response":{"status":"completed","output":[{"type":"message"},{"type":"function_call","status":"incomplete","call_id":"skip","name":"end_call"},{"type":"function_call","status":"completed","call_id":"save","name":"take_message","arguments":"{\"reason\":\"Test\"}"}]}}`), &ev); err != nil {
		t.Fatal(err)
	}
	m, err := c.translate(ev)
	if err != nil || len(m.Calls) != 1 || m.Calls[0].ID != "save" || string(m.Calls[0].Args) != `{"reason":"Test"}` {
		t.Fatalf("completed calls: %+v, %v", m, err)
	}
	ev.Response.Status = "cancelled"
	m, err = c.translate(ev)
	if err != nil || len(m.Calls) != 0 {
		t.Fatal("cancelled response executed tools")
	}
	ev.Response.Status = "failed"
	if m, err := c.translate(ev); err == nil || m != nil {
		t.Fatal("failed response did not stop the session")
	}
}

func TestRealtimeInputTranscriptionIsNotRepeated(t *testing.T) {
	c := &liveClient{transcripts: map[string]string{}}
	const prefix = "conversation.item.input_audio_transcription."
	for _, step := range []struct{ id, kind, text, want string }{
		{"a", "delta", "Goed", "Goed"},
		{"b", "delta", "Dag", "Dag"},
		{"b", "completed", "Dag", ""},
		{"a", "completed", "Goedemiddag", "emiddag"},
		{"c", "completed", "Hoi", "Hoi"},
	} {
		ev := realtimeEvent{Type: prefix + step.kind, ItemID: step.id, Delta: step.text, Transcript: step.text}
		m, err := c.translate(ev)
		if err != nil || m == nil || m.ServerContent.InputDone != (step.kind == "completed") {
			t.Fatalf("unexpected event: %v %v", m, err)
		}
		got := ""
		if tr := m.ServerContent.InputTranscription; tr != nil {
			got = tr.Text
		}
		if got != step.want {
			t.Errorf("%s %s: %q, want %q", step.id, step.kind, got, step.want)
		}
	}
	if len(c.transcripts) != 0 {
		t.Fatal("completed input text retained")
	}
}

func TestRealtimeEventErrorsArePrivate(t *testing.T) {
	c := &liveClient{model: DefaultModels[0]}
	for code, want := range map[string]string{"invalid_api_key": "unauthorized", "insufficient_quota": "rate_limited", "model_not_found": "model_refused", "unknown_parameter": "model_invalid_setup"} {
		var ev realtimeEvent
		if err := json.Unmarshal([]byte(`{"type":"error","error":{"type":"invalid_request_error","code":"`+code+`","message":"Canary caller data"}}`), &ev); err != nil {
			t.Fatal(err)
		}
		_, err := c.translate(ev)
		if ClassifyError(err) != want || strings.Contains(err.Error(), "Canary") {
			t.Errorf("%s: %v, want %s", code, err, want)
		}
	}
}

func TestRealtimeMessageAndEndCallOnlyOneGoodbye(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", time.Second)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Ik geef het door. Dag!", false)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed", "output": []any{
		map[string]any{"type": "function_call", "status": "completed", "call_id": "save", "name": "take_message", "arguments": `{"reason":"Test"}`},
		map[string]any{"type": "function_call", "status": "completed", "call_id": "end", "name": "end_call", "arguments": "{}"},
	}}})
	for _, id := range []string{"save", "end"} {
		if hs.live.expect(t, "function_call_output", time.Second)["call_id"] != id {
			t.Fatal("missing tool output")
		}
	}
	out := hs.outcome(t, 3*time.Second)
	if out.EndReason != EndCall || out.Message == nil || out.Message.Reason != "Test" || hs.live.responses.Load() != 1 {
		t.Fatal("unexpected reply or missing message")
	}
}
