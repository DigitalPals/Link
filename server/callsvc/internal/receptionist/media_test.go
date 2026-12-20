package receptionist

import (
	"context"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist/fakeline"
)

func newLineServer(t *testing.T, opts ...fakeline.Options) (string, *fakeline.Line) {
	t.Helper()
	var o fakeline.Options
	if len(opts) > 0 {
		o = opts[0]
	}
	line := fakeline.New(o)
	srv := httptest.NewServer(line)
	t.Cleanup(srv.Close)
	t.Cleanup(line.Hangup)
	return srv.URL, line
}

func TestMediaURLIsLoopbackOnly(t *testing.T) {
	u, err := MediaURL("http://127.0.0.1:8088", "32966726-4388-456b-a333-fdf5dbecc60d")
	if err != nil || u != "ws://127.0.0.1:8088/media/32966726-4388-456b-a333-fdf5dbecc60d" {
		t.Errorf("got %q, %v", u, err)
	}
	for _, bad := range [][2]string{
		{"http://10.42.0.66:8088", "abc"},
		{"https://127.0.0.1:8089", "abc"},
		{"http://127.0.0.1:8088", "../ari/events"},
		{"http://127.0.0.1:8088", ""},
	} {
		if _, err := MediaURL(bad[0], bad[1]); err == nil {
			t.Errorf("%v accepted", bad)
		}
	}
}

func TestDialMediaJSONAndPlainText(t *testing.T) {
	for _, plain := range []bool{false, true} {
		checkLeaks(t)
		url, line := newLineServer(t, fakeline.Options{PlainText: plain, ConnectionID: "conn-1"})
		m, err := DialMedia(context.Background(), url, "conn-1")
		if err != nil {
			t.Fatal(err)
		}
		if m.Start.Format != "slin16" || m.Start.OptimalFrameSize != 640 || m.Start.PtimeMS != 20 || m.Start.ConnectionID != "conn-1" {
			t.Errorf("plain=%v start %+v", plain, m.Start)
		}
		// Caller audio arrives as 640-byte frames.
		ev, err := m.Read()
		if err != nil || len(ev.Audio) != 640 {
			t.Errorf("read %d bytes, %v", len(ev.Audio), err)
		}
		if err := m.WriteAudio(make([]byte, 100)); err == nil {
			t.Error("partial frame accepted")
		}
		if err := m.WriteAudio(make([]byte, 1280)); err != nil {
			t.Error(err)
		}
		_ = m.Flush()
		_ = m.Hangup()
		<-line.Done()
		if got := strings.Join(line.Commands(), ","); got != "FLUSH_MEDIA,HANGUP" {
			t.Errorf("plain=%v commands %s", plain, got)
		}
	}
}

func TestDialMediaRefusesOtherFormats(t *testing.T) {
	checkLeaks(t)
	url, _ := newLineServer(t, fakeline.Options{Format: "ulaw", FrameSize: 160})
	if _, err := DialMedia(context.Background(), url, "test-connection"); err == nil || !strings.Contains(err.Error(), "slin16") {
		t.Errorf("ulaw accepted: %v", err)
	}
	url, _ = newLineServer(t, fakeline.Options{FrameSize: 320})
	if _, err := DialMedia(context.Background(), url, "test-connection"); err == nil {
		t.Error("320-byte frames accepted")
	}
	url, _ = newLineServer(t)
	if _, err := DialMedia(context.Background(), url, "wrong-id"); err == nil {
		t.Error("unknown connection id accepted")
	}
}

func TestParseMediaEvent(t *testing.T) {
	ev, isJSON := parseMediaEvent([]byte(`{"event":"STATUS","queue_length":12,"queue_full":false}`))
	if !isJSON || ev.Name != "STATUS" || ev.Data["queue_length"] != "12" || ev.Data["queue_full"] != "false" {
		t.Errorf("%+v", ev)
	}
	ev, isJSON = parseMediaEvent([]byte("MEDIA_BUFFERING_COMPLETED abc-123"))
	if isJSON || ev.Name != "MEDIA_BUFFERING_COMPLETED" || ev.Data["correlation_id"] != "abc-123" {
		t.Errorf("%+v", ev)
	}
}

// fakeClock drives the player without real time.
type fakeClock struct{ t time.Time }

func (c *fakeClock) now() time.Time { return c.t }

type frameSink struct {
	mu     sync.Mutex
	frames [][]byte
	at     []time.Time
	clock  *fakeClock
}

func (s *frameSink) write(b []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.frames = append(s.frames, append([]byte(nil), b...))
	s.at = append(s.at, s.clock.t)
	return nil
}

func TestPlayerPacesWithSmallLead(t *testing.T) {
	clk := &fakeClock{t: time.Unix(1000, 0)}
	sink := &frameSink{clock: clk}
	p := newPlayer(sink.write)
	p.now = clk.now
	p.push(make([]byte, 50*FrameBytes)) // 1 s
	start := clk.t
	for i := 0; i < 200; i++ { // 2 s of 10 ms ticks
		_ = p.tick(context.Background())
		// Never more than the lead (plus one frame) ahead of real time.
		ahead := time.Duration(len(sink.frames))*FrameDuration - clk.t.Sub(start)
		if ahead > playerLead+FrameDuration {
			t.Fatalf("at %v: %v ahead", clk.t.Sub(start), ahead)
		}
		clk.t = clk.t.Add(10 * time.Millisecond)
	}
	if len(sink.frames) != 50 {
		t.Errorf("%d frames, want 50", len(sink.frames))
	}
	if !p.lastHeard().Equal(start.Add(time.Second)) {
		t.Errorf("last heard at %v, want 1 s", p.lastHeard().Sub(start))
	}
	if p.busy() {
		t.Error("busy after playing out")
	}
}

func TestPlayerFlushXoffPartialAndRingback(t *testing.T) {
	clk := &fakeClock{t: time.Unix(1000, 0)}
	sink := &frameSink{clock: clk}
	p := newPlayer(sink.write)
	p.now = clk.now
	step := func(n int) {
		for i := 0; i < n; i++ {
			_ = p.tick(context.Background())
			clk.t = clk.t.Add(10 * time.Millisecond)
		}
	}

	p.push(make([]byte, 100*FrameBytes))
	step(10)
	p.flush()
	n := len(sink.frames)
	step(10)
	if len(sink.frames) != n || p.busy() {
		t.Errorf("frames after flush: %d → %d", n, len(sink.frames))
	}

	p.push(make([]byte, 10*FrameBytes))
	p.setXoff(true)
	step(10)
	if len(sink.frames) != n {
		t.Error("sent during XOFF")
	}
	p.setXoff(false)
	step(30)
	if len(sink.frames) != n+10 {
		t.Errorf("after XON: %d frames, want %d", len(sink.frames)-n, 10)
	}

	// A partial tail is padded to a whole frame once no more audio comes.
	p.push(make([]byte, FrameBytes+100))
	step(3)
	if len(sink.frames) != n+11 {
		t.Errorf("partial tail sent too early")
	}
	step(10)
	if len(sink.frames) != n+12 || len(sink.frames[n+11]) != FrameBytes {
		t.Errorf("partial tail not padded and sent")
	}

	// Ringback: 1 s of 425 Hz, then 4 s of silence, while nothing else plays.
	lh := p.lastHeard()
	p.setRingback(true)
	n = len(sink.frames)
	step(500) // 5 s
	ring := sink.frames[n:]
	if len(ring) < 248 || len(ring) > 253 {
		t.Fatalf("%d ringback frames in 5 s", len(ring))
	}
	var on []byte
	for _, f := range ring[:50] {
		on = append(on, f...)
	}
	if amplitude(samples(on), 425, 16000) < 2500 {
		t.Error("no 425 Hz in the first second")
	}
	for _, f := range ring[52:245] {
		if rms2(f) != 0 {
			t.Fatal("ringback not silent between rings")
		}
	}
	if p.busy() || !p.lastHeard().Equal(lh) {
		t.Error("ringback counted as speech")
	}
}

func TestPromptRules(t *testing.T) {
	morning := time.Date(2026, 12, 15, 9, 30, 0, 0, time.UTC)
	evening := time.Date(2026, 12, 15, 21, 0, 0, 0, time.UTC)
	p := SystemPrompt(CallContext{Time: morning})
	for _, want := range []string{wantAssistantTitle, wantNoImpersonation, "Ontken dat nooit", "groepjes", "geen toezeggingen", "ik spreek u snel weer", "één keer", "'bye'", "zero six",
		"Goedemorgen", "dinsdag 09:30", "niet in " + wantContacts, "put_through", "take_message", "end_call"} {
		if !strings.Contains(p, want) {
			t.Errorf("prompt lacks %q", want)
		}
	}
	q := SystemPrompt(CallContext{Time: evening, QuietHours: true, ContactName: "Marie"})
	if strings.Contains(q, "put_through") || !strings.Contains(q, "Doorverbinden kan nu niet") || !strings.Contains(q, "Goedenavond") || !strings.Contains(q, "aan als Marie") {
		t.Errorf("quiet-hours prompt:\n%s", q)
	}
	if u := SystemPrompt(CallContext{OwnerUnreachable: true}); strings.Contains(u, "put_through") {
		t.Error("unreachable prompt offers put_through")
	}
	if len(tools(CallContext{QuietHours: true})) != 2 || len(tools(CallContext{})) != 3 {
		t.Error("tool count")
	}
	if Greeting(time.Date(2026, 1, 1, 3, 0, 0, 0, time.UTC)) != "Goedenavond" || Greeting(time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)) != "Goedemiddag" {
		t.Error("greeting by hour")
	}
	if !strings.Contains(greetingCue(CallContext{Time: morning}), "Goedemorgen") {
		t.Error("greeting cue")
	}
}

func TestCleanAndPhoneDigits(t *testing.T) {
	if got := phoneDigits(" +31 6 12-34 56 78 "); got != "+31612345678" {
		t.Errorf("got %q", got)
	}
	if got := phoneDigits("06 12 34 + 56"); got != "06123456" {
		t.Errorf("got %q", got)
	}
	if got := clean("  a\n\tb\x00c  ", 100); got != "a b c" {
		t.Errorf("got %q", got)
	}
	if got := clean("ééééé", 3); got != "ééé" {
		t.Errorf("got %q", got)
	}
}

func TestAppendChunkAndUtteranceStart(t *testing.T) {
	var sb strings.Builder
	for _, c := range []string{"Goedemiddag meneer De Vries.", "Jan is", " er niet,", "3,5 euro", "?"} {
		appendChunk(&sb, c)
	}
	if got := sb.String(); got != "Goedemiddag meneer De Vries. Jan is er niet, 3,5 euro?" {
		t.Errorf("got %q", got)
	}

	base := time.Unix(1000, 0)
	b := &bridge{lastRemoteAt: base, turnStartAt: base.Add(5 * time.Second)}
	at := func(s float64) time.Time { return base.Add(time.Duration(s * float64(time.Second))) }
	b.onsets = []time.Time{at(-1), at(2), at(6), at(8)}
	if got := b.utteranceStart(at(9)); !got.Equal(at(6)) {
		t.Errorf("start %v, want the first after the assistant's turn (6 s)", got.Sub(base))
	}
	b.lastInputAt = at(6.3) // first speech_started, transcript still pending
	if got := b.utteranceStart(at(9)); !got.Equal(at(8)) {
		t.Errorf("second input reused a pending onset: %v, want 8 s", got.Sub(base))
	}
	b.lastInputAt = time.Time{}
	b.turnStartAt = at(8.5)
	if got := b.utteranceStart(at(9)); !got.Equal(at(8)) {
		t.Errorf("start %v, want the latest (8 s)", got.Sub(base))
	}
	b.onsets = nil
	if got := b.utteranceStart(at(9)); !got.Equal(at(9)) {
		t.Errorf("start %v, want now", got.Sub(base))
	}
}
