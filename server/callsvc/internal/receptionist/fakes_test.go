package receptionist

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"io"
	"log/slog"
	"math"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist/fakeline"
	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

const testKey = "test-key-not-real"

// fakeOpenAI is a stand-in for the OpenAI Realtime endpoint.
type fakeOpenAI struct {
	t      *testing.T
	srv    *httptest.Server
	refuse map[string]bool // models closed with 1008 after setup
	// refuseSetup, when set, closes a setup it returns a code for, the way
	// OpenAI refuses a field a model doesn't take (1007).
	refuseSetup func(model string, setup map[string]any) (code int, reason string)
	mu          sync.Mutex
	tried       []string
	setups      []map[string]any
	conns       chan *liveConn
	// release frees a stalled session's handler at the end of the test.
	release chan struct{}
}

// liveConn is one session on the fake.
type liveConn struct {
	c     *wsock.Conn
	setup map[string]any
	msgs  chan map[string]any // everything but realtime audio

	mu        sync.Mutex
	audio     []byte // caller audio received
	responses atomic.Int64
	truncated chan map[string]any
	closed    chan struct{}
	// stalled: the fake stops reading (and so stops answering pings),
	// like a peer gone without a word.
	stalled atomic.Bool
}

func newFakeOpenAI(t *testing.T) *fakeOpenAI {
	g := &fakeOpenAI{t: t, refuse: map[string]bool{}, conns: make(chan *liveConn, 4), release: make(chan struct{})}
	g.srv = httptest.NewServer(http.HandlerFunc(g.serve))
	t.Cleanup(g.srv.Close)
	t.Cleanup(func() { close(g.release) }) // runs before srv.Close
	return g
}

func (g *fakeOpenAI) url() string {
	return "ws" + strings.TrimPrefix(g.srv.URL, "http") + "/v1/realtime"
}

func (g *fakeOpenAI) serve(w http.ResponseWriter, r *http.Request) {
	if r.URL.RawQuery != "model="+r.URL.Query().Get("model") || !ValidLiveModelID(r.URL.Query().Get("model")) {
		g.t.Errorf("unexpected query on Realtime URL")
	}
	if r.Header.Get("Authorization") != "Bearer "+testKey {
		http.Error(w, "bad key", http.StatusForbidden)
		return
	}
	c, err := wsock.Upgrade(w, r, "")
	if err != nil {
		return
	}
	_ = c.WriteMessage(wsock.Text, []byte(`{"type":"session.created"}`))
	_, data, err := c.ReadMessage()
	if err != nil {
		_ = c.Close()
		return
	}
	var first map[string]any
	_ = json.Unmarshal(data, &first)
	setup, _ := first["session"].(map[string]any)
	model, _ := setup["model"].(string)
	if first["type"] != "session.update" || model != r.URL.Query().Get("model") {
		g.t.Error("bad Realtime session.update")
	}
	g.mu.Lock()
	g.tried = append(g.tried, model)
	g.setups = append(g.setups, setup)
	refused := g.refuse[model]
	refuseSetup := g.refuseSetup
	g.mu.Unlock()
	if setup == nil || refused {
		_ = c.CloseWith(1008, "model not found")
		return
	}
	if refuseSetup != nil {
		if code, reason := refuseSetup(model, setup); code != 0 {
			_ = c.CloseWith(code, reason)
			return
		}
	}
	lc := &liveConn{c: c, setup: setup, msgs: make(chan map[string]any, 256), truncated: make(chan map[string]any, 32), closed: make(chan struct{})}
	_ = c.WriteMessage(wsock.Text, []byte(`{"type":"session.updated"}`))
	g.conns <- lc
	defer close(lc.closed)
	defer c.Close()
	for {
		if lc.stalled.Load() {
			<-g.release
			return
		}
		_, data, err := c.ReadMessage()
		if err != nil {
			return
		}
		var m map[string]any
		if json.Unmarshal(data, &m) != nil {
			g.t.Errorf("client sent non-JSON")
			return
		}
		switch m["type"] {
		case "input_audio_buffer.append":
			pcm, err := base64.StdEncoding.DecodeString(m["audio"].(string))
			if err != nil {
				g.t.Error("malformed audio")
			}
			lc.mu.Lock()
			lc.audio = append(lc.audio, pcm...)
			lc.mu.Unlock()
			continue
		case "response.create":
			lc.responses.Add(1)
			continue
		case "conversation.item.truncate":
			lc.truncated <- m
			continue
		case "conversation.item.create":
			item := m["item"].(map[string]any)
			switch item["type"] {
			case "message":
				if item["role"] != "user" {
					g.t.Error("unexpected role")
				}
			case "function_call_output":
				var result map[string]any
				if json.Unmarshal([]byte(item["output"].(string)), &result) != nil {
					g.t.Error("bad function output")
				}
				item["response"] = result
			default:
				g.t.Error("unexpected item")
			}
			m = map[string]any{item["type"].(string): item}
		default:
			g.t.Errorf("unexpected client event %v", m["type"])
			continue
		}
		select {
		case lc.msgs <- m:
		default:
			g.t.Errorf("fake openai: message buffer full")
		}
	}
}

func (g *fakeOpenAI) next(t *testing.T) *liveConn {
	t.Helper()
	select {
	case c := <-g.conns:
		return c
	case <-time.After(5 * time.Second):
		t.Fatal("no OpenAI session")
		return nil
	}
}

func (lc *liveConn) send(t *testing.T, v any) {
	t.Helper()
	b, _ := json.Marshal(v)
	if err := lc.c.WriteMessage(wsock.Text, b); err != nil {
		t.Errorf("fake openai send: %v", err)
	}
}

// speak sends 24 kHz audio in uneven chunks, the transcription, and
// optionally turnComplete.
func (lc *liveConn) speak(t *testing.T, pcm24 []byte, text string, complete bool) {
	t.Helper()
	sizes := []int{4801, 9600, 3333, 12000}
	for i, k := 0, 0; i < len(pcm24); k++ {
		n := min(sizes[k%len(sizes)], len(pcm24)-i)
		lc.send(t, map[string]any{"type": "response.output_audio.delta", "item_id": "audio1", "content_index": 0, "delta": pcm24[i : i+n]})
		i += n
	}
	if text != "" {
		lc.outputText(t, text)
	}
	if complete {
		lc.turnComplete(t)
	}
}

func (lc *liveConn) toolCall(t *testing.T, id, name string, args any) {
	t.Helper()
	if args == nil {
		args = map[string]any{}
	}
	data, _ := json.Marshal(args)
	lc.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed", "output": []any{map[string]any{"type": "function_call", "status": "completed", "call_id": id, "name": name, "arguments": string(data)}}}})
}

// expect waits for a client message with the given top-level key.
func (lc *liveConn) expect(t *testing.T, key string, within time.Duration) map[string]any {
	t.Helper()
	deadline := time.After(within)
	for {
		select {
		case m := <-lc.msgs:
			if v, ok := m[key]; ok {
				return v.(map[string]any)
			}
		case <-deadline:
			t.Fatalf("no %s from the bridge within %v", key, within)
			return nil
		}
	}
}

func userText(item map[string]any) string {
	part := item["content"].([]any)[0].(map[string]any)
	if part["type"] != "input_text" {
		return ""
	}
	return part["text"].(string)
}

func (lc *liveConn) callerAudio() []byte {
	lc.mu.Lock()
	defer lc.mu.Unlock()
	return append([]byte(nil), lc.audio...)
}

// recHandler records what the bridge tells the engine.
type recHandler struct {
	mu          sync.Mutex
	messages    []Message
	segments    []Segment
	screenings  []Screening
	putThrough  func(ctx context.Context) bool
	ptCtxExpiry time.Duration
}

func (h *recHandler) OnMessage(m Message) {
	h.mu.Lock()
	h.messages = append(h.messages, m)
	h.mu.Unlock()
}

func (h *recHandler) OnTranscript(s Segment) {
	h.mu.Lock()
	h.segments = append(h.segments, s)
	h.mu.Unlock()
}

func (h *recHandler) PutThrough(ctx context.Context, s Screening) bool {
	h.mu.Lock()
	h.screenings = append(h.screenings, s)
	if dl, ok := ctx.Deadline(); ok {
		h.ptCtxExpiry = time.Until(dl)
	}
	f := h.putThrough
	h.mu.Unlock()
	if f == nil {
		<-ctx.Done()
		return false
	}
	return f(ctx)
}

// harness is one call: a fake OpenAI, a fake line, a prepared session, Run
// started.
type harness struct {
	fake  *fakeOpenAI
	live  *liveConn
	line  *fakeline.Line
	h     *recHandler
	sess  *Session
	out   chan Outcome
	start time.Time
}

func quietLog() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func afternoon() time.Time {
	return time.Date(2026, 12, 15, 14, 5, 0, 0, time.FixedZone("CET", 3600))
}

func newHarness(t *testing.T, call CallContext, h *recHandler, cfgMod func(*Config)) *harness {
	t.Helper()
	if h == nil {
		h = &recHandler{}
	}
	return newHarnessFor(t, call, h, h, cfgMod)
}

// newHarnessFor is newHarness with a handler that embeds rec.
func newHarnessFor(t *testing.T, call CallContext, handler Handler, h *recHandler, cfgMod func(*Config)) *harness {
	t.Helper()
	fake := newFakeOpenAI(t)
	line := fakeline.New(fakeline.Options{})
	lsrv := httptest.NewServer(line)
	t.Cleanup(lsrv.Close)
	t.Cleanup(line.Hangup)
	// Room tone off: these tests count the speech frames on the line
	// (roomtone_test.go covers the tone).
	cfg := Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog(), RoomToneDBFS: RoomToneOff}
	// The OpenAI hand-over line, unless a test asks for the recorded one.
	cfg.OpenAIHandOverLine = true
	if cfgMod != nil {
		cfgMod(&cfg)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	sess, err := Prepare(ctx, cfg, call, handler)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	live := fake.next(t)
	media, err := DialMedia(ctx, lsrv.URL, line.ConnectionID())
	if err != nil {
		t.Fatalf("DialMedia: %v", err)
	}
	hs := &harness{fake: fake, live: live, line: line, h: h, sess: sess, out: make(chan Outcome, 1), start: time.Now()}
	go func() { hs.out <- sess.Run(ctx, media) }()
	return hs
}

func (hs *harness) outcome(t *testing.T, within time.Duration) Outcome {
	t.Helper()
	select {
	case o := <-hs.out:
		return o
	case <-time.After(within):
		t.Fatalf("Run did not return within %v", within)
		return Outcome{}
	}
}

// checkLeaks fails the test when goroutines started during it are still
// running after its cleanups. Call it first in a test.
func checkLeaks(t *testing.T) {
	t.Helper()
	base := runtime.NumGoroutine()
	t.Cleanup(func() {
		deadline := time.Now().Add(3 * time.Second)
		for {
			n := runtime.NumGoroutine()
			if n <= base {
				return
			}
			if time.Now().After(deadline) {
				buf := make([]byte, 1<<16)
				buf = buf[:runtime.Stack(buf, true)]
				t.Errorf("goroutine leak: %d running, %d before\n%s", n, base, buf)
				return
			}
			time.Sleep(20 * time.Millisecond)
		}
	})
}

// tone24 is a 24 kHz sine.
func tone24(freq float64, d time.Duration) []byte { return tone(freq, 24000, d, 8000) }

// tone16 is a 16 kHz sine, as a caller's voice stand-in.
func tone16(freq float64, d time.Duration) []byte { return tone(freq, 16000, d, 6000) }

func tone(freq float64, rate int, d time.Duration, amp float64) []byte {
	n := int(d.Seconds() * float64(rate))
	out := make([]byte, 0, 2*n)
	for i := 0; i < n; i++ {
		v := amp * math.Sin(2*math.Pi*freq*float64(i)/float64(rate))
		out = binary.LittleEndian.AppendUint16(out, uint16(int16(v)))
	}
	return out
}

// energy is the mean square of 16-bit audio.
func energy(b []byte) float64 {
	return float64(rms2(b))
}

func waitFor(t *testing.T, within time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(within)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}
