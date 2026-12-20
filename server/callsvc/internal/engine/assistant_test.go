package engine

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// ---------------------------------------------------------------------------
// Fakes: the bridge and the media channels

type fakeAssistant struct {
	mu         sync.Mutex
	prepareErr error
	connectErr error
	calls      []receptionist.CallContext
	sessions   []*fakeSession
	newSession chan *fakeSession
}

func newFakeAssistant() *fakeAssistant {
	return &fakeAssistant{newSession: make(chan *fakeSession, 8)}
}

func (f *fakeAssistant) Prepare(ctx context.Context, call receptionist.CallContext, h receptionist.Handler) (AssistantSession, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, call)
	if f.prepareErr != nil {
		return nil, f.prepareErr
	}
	s := &fakeSession{h: h, connectErr: f.connectErr, started: make(chan struct{}), finish: make(chan receptionist.Outcome, 1)}
	f.sessions = append(f.sessions, s)
	f.newSession <- s
	return s, nil
}

func (f *fakeAssistant) prepared() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.calls)
}

type fakeSession struct {
	audioReady <-chan struct{}
	h          receptionist.Handler
	connectErr error
	connected  atomic.Value // string
	closed     atomic.Bool
	started    chan struct{}
	finish     chan receptionist.Outcome
}

func (s *fakeSession) WaitForAudio(ready <-chan struct{}) { s.audioReady = ready }

func (s *fakeSession) Connect(_ context.Context, id string) error {
	if s.connectErr != nil {
		return s.connectErr
	}
	s.connected.Store(id)
	return nil
}

func (s *fakeSession) Run(ctx context.Context) receptionist.Outcome {
	close(s.started)
	select {
	case out := <-s.finish:
		return out
	case <-ctx.Done():
		return receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCancelled, FirstAudioMS: -1,
			Transcript: []receptionist.Segment{}}
	}
}

func (s *fakeSession) Close() { s.closed.Store(true) }

type fakeMedia struct {
	mu      sync.Mutex
	err     error
	created []ari.ExternalMediaParams
	played  map[string]string
	// hold, when set, makes CreateExternalMedia wait for it to close; each
	// call that waits is first told on entered.
	hold    chan struct{}
	entered chan struct{}
}

func (m *fakeMedia) CreateExternalMedia(_ context.Context, p ari.ExternalMediaParams) (*ari.Channel, error) {
	m.mu.Lock()
	hold, entered := m.hold, m.entered
	m.mu.Unlock()
	if hold != nil {
		if entered != nil {
			entered <- struct{}{}
		}
		<-hold
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.err != nil {
		return nil, m.err
	}
	m.created = append(m.created, p)
	return &ari.Channel{ID: p.ChannelID, ChannelVars: map[string]string{ari.MediaConnectionVar: "conn-" + p.ChannelID}}, nil
}

func (m *fakeMedia) PlayMedia(_ context.Context, id, media string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.played == nil {
		m.played = map[string]string{}
	}
	m.played[id] = media
	return nil
}

func (m *fakeMedia) count() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.created)
}

// ---------------------------------------------------------------------------
// Harness

type assistantEnv struct {
	*testHarness
	ast   *fakeAssistant
	media *fakeMedia
	ios   contract.EnrollResponse
	and   contract.EnrollResponse
	ids   sync.Map // trunk channel -> call id
	log   *lockedBuffer
}

// lockedBuffer is a log sink the test reads while the engine writes.
type lockedBuffer struct {
	mu sync.Mutex
	b  strings.Builder
}

func (l *lockedBuffer) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.Write(p)
}

func (l *lockedBuffer) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.String()
}

// newAssistantEnv: two phones, the receptionist on, answering after
// 300 ms (prepared 200 ms ahead).
func newAssistantEnv(t *testing.T, mod func(*Config)) *assistantEnv {
	t.Helper()
	ast := newFakeAssistant()
	media := &fakeMedia{}
	logs := &lockedBuffer{}
	h := newTestHarness(t, func(c *Config) {
		c.Logger = slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelInfo}))
		c.RingTimeout = 5 * time.Second
		c.JoinTimeout = 2 * time.Second
		c.Assistant = ast
		c.Media = media
		c.AssistantAnswerAfter = 300 * time.Millisecond
		c.AssistantPrepareAhead = 200 * time.Millisecond
		c.PutThroughRingTimeout = 300 * time.Millisecond
		c.AssistantFailTone = 10 * time.Millisecond
		c.ContactName = func(n string) string {
			if n == "+31612345678" {
				return "Jan de Vries"
			}
			return ""
		}
		if mod != nil {
			mod(c)
		}
	})
	env := &assistantEnv{testHarness: h, ast: ast, media: media, log: logs}
	env.ios = h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	env.and = h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)
	env.setReceptionist(true, true)
	return env
}

func (env *assistantEnv) setReceptionist(on, quiet bool) {
	env.t.Helper()
	v := env.eng.Settings().Version
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, receptionistPatch(v, &on, nil, &quiet)); err != nil {
		env.t.Fatal(err)
	}
}

func (env *assistantEnv) callFor(trunk string) *store.Call {
	env.t.Helper()
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	known, _ := env.ids.Load(trunk)
	for _, c := range env.eng.state.Calls {
		if c.TrunkChannelID == trunk || c.ID == contract.CallID(trunk) || c.ID == known {
			cp := *c
			if c.Assistant != nil {
				a := *c.Assistant
				cp.Assistant = &a
			}
			if cp.TrunkChannelID != "" {
				env.ids.Store(cp.TrunkChannelID, cp.ID)
			}
			return &cp
		}
	}
	return nil
}

// callID finds the call of a trunk channel while it is active.
func (env *assistantEnv) callID(trunk string) contract.CallID {
	env.t.Helper()
	c := env.callFor(trunk)
	if c == nil {
		env.t.Fatalf("no call for %s", trunk)
	}
	env.ids.Store(trunk, c.ID)
	return c.ID
}

// callIDs is the ids of every call the engine has now, for newCallID.
func (env *assistantEnv) callIDs() map[contract.CallID]bool {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	out := make(map[contract.CallID]bool, len(env.eng.state.Calls))
	for id := range env.eng.state.Calls {
		out[id] = true
	}
	return out
}

// newCallID is the id of the one call on channel trunk that arrived since
// before was taken (callIDs). Unlike callID it finds a call that already
// ended and so let go of its trunk channel, as a call the assistant can't
// take at once may have before the test looks.
func (env *assistantEnv) newCallID(trunk string, before map[contract.CallID]bool) contract.CallID {
	env.t.Helper()
	env.eng.mu.RLock()
	var found []contract.CallID
	for id := range env.eng.state.Calls {
		if !before[id] {
			found = append(found, id)
		}
	}
	env.eng.mu.RUnlock()
	if len(found) != 1 {
		env.t.Fatalf("%d new calls for %s", len(found), trunk)
	}
	env.ids.Store(trunk, found[0])
	return found[0]
}

func (env *assistantEnv) state(id contract.CallID) contract.CallState {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	if c := env.eng.state.Calls[id]; c != nil {
		return c.State
	}
	return ""
}

func (env *assistantEnv) waitState(id contract.CallID, want contract.CallState) {
	env.t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if env.state(id) == want {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	env.t.Fatalf("call %s is %s, want %s", id, env.state(id), want)
}

func (env *assistantEnv) session() *fakeSession {
	env.t.Helper()
	select {
	case s := <-env.ast.newSession:
		return s
	case <-time.After(3 * time.Second):
		env.t.Fatal("no session prepared")
	}
	return nil
}

func (env *assistantEnv) running(s *fakeSession) {
	env.t.Helper()
	select {
	case <-s.started:
	case <-time.After(3 * time.Second):
		env.t.Fatal("the session never ran")
	}
}

// waitIdle waits until no assistant run is left.
func (env *assistantEnv) waitIdle() {
	env.t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		env.eng.mu.RLock()
		n := len(env.eng.assistants)
		env.eng.mu.RUnlock()
		if n == 0 {
			env.eng.PushWait()
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	env.t.Fatal("assistant runs left")
}

func (env *assistantEnv) history(id contract.CallID) contract.HistoryEntry {
	env.t.Helper()
	for _, h := range env.eng.ListHistory(env.and.Device.DeviceID, contract.HistoryQuery{Limit: 50}).Entries {
		if h.CallID == id {
			if fe := h.Validate(); fe != nil {
				env.t.Fatalf("history entry invalid: %v %+v", fe, h)
			}
			return h
		}
	}
	env.t.Fatalf("no history entry for %s", id)
	return contract.HistoryEntry{}
}

func (env *assistantEnv) pushesOf(kind contract.PushKind) []sentPush {
	var out []sentPush
	for _, p := range append(env.fcm.Sent(), env.apns.Sent()...) {
		if p.msg.Kind == kind {
			out = append(out, p)
		}
	}
	return out
}

// waitPushes waits until n pushes of kind were sent: effects run just
// after the engine lets go of the call, so after what a test waits on.
// It polls the senders: PushWait while the engine may still enqueue races
// the dispatcher's WaitGroup.
func (env *assistantEnv) waitPushes(kind contract.PushKind, n int) []sentPush {
	env.t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if p := env.pushesOf(kind); len(p) >= n {
			return p
		}
		time.Sleep(5 * time.Millisecond)
	}
	return env.pushesOf(kind)
}

func (env *assistantEnv) view(dev contract.DeviceID, id contract.CallID) contract.CallView {
	env.t.Helper()
	v, err := env.eng.GetCall(dev, id)
	if err != nil {
		env.t.Fatalf("GetCall: %v", err)
	}
	if fe := v.Validate(); fe != nil {
		env.t.Fatalf("call view invalid: %v %+v", fe, v)
	}
	return v
}

func (env *assistantEnv) bridgeOf(ch string) []string {
	env.ari.mu.Lock()
	defer env.ari.mu.Unlock()
	for _, chs := range env.ari.bridges {
		for _, c := range chs {
			if c == ch {
				return append([]string(nil), chs...)
			}
		}
	}
	return nil
}

func (env *assistantEnv) noPrivateLogs(private ...string) {
	env.t.Helper()
	logs := env.logText()
	for _, p := range private {
		if strings.Contains(logs, p) {
			env.t.Fatalf("the logs hold %q:\n%s", p, logs)
		}
	}
}

// logText reads the logs once the pushes and runs are done.
func (env *assistantEnv) logText() string {
	env.waitIdle()
	env.eng.PushWait()
	return env.log.String()
}

func message() receptionist.Message {
	return receptionist.Message{CallerName: "Jan de Vries", Reason: "De offerte voor de verbouwing", CallbackNumber: "+31612345678", Urgent: true}
}

func transcript() []receptionist.Segment {
	return []receptionist.Segment{
		{Speaker: "assistant", StartMS: 700, EndMS: 4900, Text: "Goedenavond, u spreekt met de assistent van Alex."},
		{Speaker: "remote", StartMS: 5600, EndMS: 9800, Text: "Hallo, met Jan de Vries over de offerte."},
	}
}

// ---------------------------------------------------------------------------
// Tests

// TestAssistantPhoneAnswersFirst: the session is prepared, a phone answers
// before the answer time and wins as usual; the session is closed and no
// media channel is made.
func TestAssistantPhoneAnswersFirst(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-1", "+31612345678")
	id := env.callID("trunk-1")
	s := env.session()
	if cc := env.ast.calls[0]; cc.ContactName != "Jan de Vries" || cc.QuietHours || cc.OwnerUnreachable || cc.Time.Location().String() != contract.SettingsTimeZone {
		t.Fatalf("call context %+v", cc)
	}
	resp, apiErr := env.eng.AnswerCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.simulateJoin("dev-1", env.ios.Device.DeviceID, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	env.waitIdle()
	time.Sleep(400 * time.Millisecond) // past the answer time
	if !s.closed.Load() || env.media.count() != 0 || s.connected.Load() != nil {
		t.Fatalf("closed %v, media %d", s.closed.Load(), env.media.count())
	}
	if env.state(id) != contract.StateConnected || env.callFor("trunk-1").Assistant != nil {
		t.Fatal("the assistant took a call a phone answered")
	}
}

// TestAssistantAnswersAndTakesMessage: nobody answers, so the assistant
// does: the phones stop (device assistant, call.ended reason assistant on
// Android), the trunk is answered and bridged with the media channel, the
// message is stored at once; the end makes the history entry, the
// transcript and the assistant.message push.
func TestAssistantAnswersAndTakesMessage(t *testing.T) {
	env := newAssistantEnv(t, nil)
	events, unsub := env.eng.SSE().Subscribe(env.and.Device.DeviceID)
	defer unsub()
	env.simulateInbound("trunk-2", "+31612345678")
	id := env.callID("trunk-2")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)

	media := store.AssistantChannelID(id)
	if s.connected.Load() != "conn-"+media || env.media.created[0].Format != "slin16" {
		t.Fatalf("media: %v %+v", s.connected.Load(), env.media.created)
	}
	if br := env.bridgeOf("trunk-2"); len(br) != 2 || br[1] != media {
		t.Fatalf("bridge %v", br)
	}
	if !slicesContains(env.ari.answered, "trunk-2") {
		t.Fatal("trunk not answered")
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		v := env.view(dev, id)
		if v.State != contract.StateAssistant || v.Device != contract.DeviceAssistant || v.Assistant == nil || v.RingExpiresAt != nil {
			t.Fatalf("view %+v", v)
		}
	}
	env.eng.PushWait()
	ended := env.pushesOf(contract.PushCallEnded)
	if len(ended) != 1 || ended[0].msg.Reason != contract.PushAssistantAnswered || ended[0].target.DeviceID != env.and.Device.DeviceID {
		t.Fatalf("call.ended pushes %+v", ended)
	}
	sawAssistant := false
	for done := false; !done; {
		select {
		case ev := <-events:
			sawAssistant = sawAssistant || strings.Contains(string(ev.Data), `"state":"assistant"`)
		default:
			done = true
		}
	}
	if !sawAssistant {
		t.Fatal("no call event with the assistant")
	}

	// Another call meanwhile: line busy.
	env.simulateInbound("trunk-busy", "+31687654321")
	if c := env.callFor("trunk-busy"); c == nil || c.EndReason != contract.EndLineBusy {
		t.Fatalf("second call %+v", c)
	}

	s.h.OnMessage(message())
	if m := env.callFor("trunk-2").Assistant.Message; m == nil || m.CallerName != "Jan de Vries" || !m.Urgent {
		t.Fatalf("message not stored: %+v", m)
	}
	s.h.OnTranscript(transcript()[0])
	s.finish <- receptionist.Outcome{Result: receptionist.ResultMessage, EndReason: receptionist.EndCall, Transcript: transcript(),
		Model: "gpt-realtime-2.1", FirstAudioMS: 600, DurationMS: 30000}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()

	if cause, _ := env.ari.hangupCause("trunk-2"); cause != contract.CauseNormalClearing {
		t.Fatalf("trunk cause %d", cause)
	}
	if _, ok := env.ari.hangupCause(media); !ok {
		t.Fatal("media channel not hung up")
	}
	h := env.history(id)
	if h.Outcome != contract.OutcomeAssistant || h.EndReason != contract.EndAssistant || h.Assistant == nil ||
		h.Assistant.Outcome != contract.AssistantMessageTaken || h.Assistant.Message.CallbackNumber != "+31612345678" ||
		h.Device != contract.DeviceAssistant || h.Transcript != contract.TranscriptReady {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	tr, apiErr := env.eng.GetTranscript(id)
	if apiErr != nil || tr.Validate() != nil || len(tr.Segments) != 2 || tr.Language != "nl" || tr.Segments[0].Speaker != contract.SpeakerAssistant {
		t.Fatalf("transcript %+v %v", tr, apiErr)
	}
	msgs := env.pushesOf(contract.PushAssistantMessage)
	if len(msgs) != 1 || msgs[0].msg.CallID != id || msgs[0].target.DeviceID != env.and.Device.DeviceID {
		t.Fatalf("assistant.message pushes %+v", msgs)
	}
	env.noPrivateLogs("Jan de Vries", "offerte", "612345678", "Goedenavond")
	if !strings.Contains(env.logText(), `"ring_to_answer_ms"`) {
		t.Fatal("no ring-to-answer time in the logs")
	}
}

func slicesContains(s []string, v string) bool {
	for _, x := range s {
		if x == v {
			return true
		}
	}
	return false
}

// TestAssistantCallerHangsUp: the caller leaves while the assistant talks:
// the call ends assistant, the media channel and the run stop, and the
// transcript is still stored. Without a message there is no push.
// TestAssistantBridgesMediaOnceInStasis: Asterisk starts a media channel
// in Stasis a moment after its socket connects and refuses a bridge add
// before that with 422; the receptionist tries again and answers.
func TestAssistantBridgesMediaOnceInStasis(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.ari.mu.Lock()
	env.ari.mediaLate = 3
	env.ari.mu.Unlock()
	env.simulateInbound("trunk-s", "+31612345678")
	id := env.callID("trunk-s")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if br := env.bridgeOf("trunk-s"); len(br) != 2 || br[1] != store.AssistantChannelID(id) {
		t.Fatalf("bridge %v", br)
	}
	env.ari.mu.Lock()
	adds := env.ari.mediaAdds
	env.ari.mu.Unlock()
	if adds != 4 {
		t.Fatalf("bridge adds %d, want 3 refused and 1 done", adds)
	}
}

func TestAssistantCallerHangsUp(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-3", "+31687654321")
	id := env.callID("trunk-3")
	s := env.session()
	env.running(s)
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-3"}})
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	h := env.history(id)
	if h.EndReason != contract.EndAssistant || h.Assistant.Outcome != contract.AssistantNoMessage || h.Transcript != contract.TranscriptReady {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); !ok {
		t.Fatal("media channel left up")
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Fatalf("%d message pushes", n)
	}
}

// TestAssistantQuietHours: with during_quiet_hours the assistant answers
// at once and no phone rings; without it, or when OpenAI can't be
// reached, the call ends quiet_hours (busy) as before.
func TestAssistantQuietHours(t *testing.T) {
	env := newAssistantEnv(t, nil)
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, settingsPatch(env.eng.Settings().Version, "on", "", "")); err != nil {
		t.Fatal(err)
	}
	env.apns.reset()
	env.fcm.reset()
	start := time.Now()
	env.simulateInbound("trunk-q1", "+31687654321")
	id := env.callID("trunk-q1")
	s := env.session()
	env.running(s)
	if time.Since(start) > 250*time.Millisecond {
		t.Fatalf("answered after %v, not at once", time.Since(start))
	}
	if cc := env.ast.calls[0]; !cc.QuietHours || cc.CanPutThrough() || cc.ContactName != "" {
		t.Fatalf("call context %+v", cc)
	}
	if n := len(env.pushesOf(contract.PushCallIncoming)); n != 0 {
		t.Fatalf("%d phones rung during quiet hours", n)
	}
	v := env.view(env.ios.Device.DeviceID, id)
	if v.Device != contract.DeviceAssistant || v.State != contract.StateAssistant {
		t.Fatalf("view %+v", v)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall, Transcript: []receptionist.Segment{}}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()

	// OpenAI down: busy to voicemail.
	env.ast.mu.Lock()
	env.ast.prepareErr = errors.New("dial: connection refused")
	env.ast.mu.Unlock()
	// The call can end before the test looks: find it by its id.
	known := env.callIDs()
	env.simulateInbound("trunk-q2", "+31687654321")
	id2 := env.newCallID("trunk-q2", known)
	env.waitState(id2, contract.StateEnded)
	env.waitIdle()
	if c := env.callFor("trunk-q2"); c.EndReason != contract.EndQuietHours || c.Assistant != nil {
		t.Fatalf("fallback %+v", c)
	}
	if cause, _ := env.ari.hangupCause("trunk-q2"); cause != contract.CauseUserBusy {
		t.Fatalf("fallback cause %d", cause)
	}
	if h := env.history(id2); h.Outcome != contract.OutcomeMissed || h.Assistant != nil {
		t.Fatalf("fallback history %+v", h)
	}

	// Not during quiet hours: busy at once, no session.
	env.setReceptionist(true, false)
	before := env.ast.prepared()
	env.simulateInbound("trunk-q3", "+31687654321")
	if c := env.callFor("trunk-q3"); c == nil || c.EndReason != contract.EndQuietHours || env.ast.prepared() != before {
		t.Fatalf("receptionist off for quiet hours: %+v", c)
	}
}

// TestAssistantNoPhones: no phone with a push token: the assistant answers
// at once without put_through; when it can't, the call ends no_devices.
func TestAssistantNoPhones(t *testing.T) {
	ast := newFakeAssistant()
	media := &fakeMedia{}
	h := newTestHarness(t, func(c *Config) {
		c.Assistant, c.Media = ast, media
	})
	env := &assistantEnv{testHarness: h, ast: ast, media: media}
	v := int64(0)
	on := true
	if _, err := h.eng.PatchSettings("", receptionistPatch(v, &on, nil, nil)); err != nil {
		t.Fatal(err)
	}
	env.simulateInbound("trunk-n", "+31687654321")
	id := env.callID("trunk-n")
	s := env.session()
	env.running(s)
	if cc := ast.calls[0]; !cc.OwnerUnreachable || cc.CanPutThrough() {
		t.Fatalf("call context %+v", cc)
	}
	if ch := s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "x"}); ch {
		t.Fatal("put through with no phone")
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
}

// TestAssistantDeclined: every phone declines before the answer time: the
// call ends declined (busy, to voicemail) and the prepared session closes.
func TestAssistantDeclined(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.AssistantAnswerAfter = 600 * time.Millisecond })
	env.simulateInbound("trunk-d", "+31687654321")
	id := env.callID("trunk-d")
	s := env.session()
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, err := env.eng.DeclineCall(context.Background(), dev, id); err != nil {
			t.Fatal(err)
		}
	}
	env.waitIdle()
	time.Sleep(700 * time.Millisecond)
	if c := env.callFor("trunk-d"); c.EndReason != contract.EndDeclined || c.Assistant != nil || !s.closed.Load() || env.media.count() != 0 {
		t.Fatalf("declined call %+v, session closed %v, media %d", c, s.closed.Load(), env.media.count())
	}
}

// TestAssistantFailsBeforeAnswer: OpenAI unreachable, or the media socket
// failing: the phones keep ringing as with the receptionist off; one log
// line names the step, never the key.
func TestAssistantFailsBeforeAnswer(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.RingTimeout = 800 * time.Millisecond })
	env.ast.prepareErr = errors.New("openai realtime: key refused")
	env.simulateInbound("trunk-f1", "+31687654321")
	id := env.callID("trunk-f1")
	env.waitIdle()
	if env.state(id) != contract.StateRinging {
		t.Fatalf("state %s", env.state(id))
	}
	env.waitState(id, contract.StateEnded)
	if c := env.callFor("trunk-f1"); c.EndReason != contract.EndTimeout {
		t.Fatalf("end %s", c.EndReason)
	}
	if !strings.Contains(env.logText(), `"assistant_step":"prepare"`) {
		t.Fatalf("logs:\n%s", env.logText())
	}

	env.ast.mu.Lock()
	env.ast.prepareErr, env.ast.connectErr = nil, errors.New("media: waiting for MEDIA_START: EOF")
	env.ast.mu.Unlock()
	env.simulateInbound("trunk-f2", "+31687654321")
	id2 := env.callID("trunk-f2")
	s := env.session()
	env.waitIdle()
	if env.state(id2) != contract.StateRinging || !s.closed.Load() {
		t.Fatalf("state %s closed %v", env.state(id2), s.closed.Load())
	}
	if _, ok := env.ari.hangupCause(store.AssistantChannelID(id2)); !ok {
		t.Fatal("media channel left up")
	}
	// A phone still answers it normally.
	resp, apiErr := env.eng.AnswerCall(context.Background(), env.and.Device.DeviceID, id2)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.simulateJoin("dev-f2", env.and.Device.DeviceID, resp.Join.Extension)
	env.waitState(id2, contract.StateConnected)
}

// TestAssistantFailsWithNoPhoneLeft: the phones that rang were removed
// while the assistant was to answer, and then it can't: the call ends
// no_devices at once instead of ringing nothing until RingTimeout.
func TestAssistantFailsWithNoPhoneLeft(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) {
		c.RingTimeout = 10 * time.Second
		c.AssistantAnswerAfter = time.Second
	})
	env.ast.prepareErr = errors.New("openai realtime: key refused")
	env.simulateInbound("trunk-nd", "+31687654321")
	id := env.callID("trunk-nd")
	for _, d := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if apiErr := env.eng.RevokeDevice(context.Background(), d, true); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	if st := env.state(id); st != contract.StateRinging {
		t.Fatalf("state %s before the assistant's time", st)
	}
	start := time.Now()
	env.waitState(id, contract.StateEnded)
	if c := env.callFor("trunk-nd"); c.EndReason != contract.EndNoDevices {
		t.Fatalf("end %s", c.EndReason)
	}
	if waited := time.Since(start); waited > 3*time.Second {
		t.Fatalf("ended after %v", waited)
	}
}

// TestAssistantFallbackForgetsTheRunAtOnce: the run is gone as soon as
// the fallback lets the call ring on, so a phone removed right after
// (before the run's goroutine ends) ends the call instead of leaving it
// ringing nothing until RingTimeout.
func TestAssistantFallbackForgetsTheRunAtOnce(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) {
		c.RingTimeout = 10 * time.Second
		c.AssistantAnswerAfter = time.Minute // the real run waits
	})
	env.simulateInbound("trunk-gap", "+31687654321")
	id := env.callID("trunk-gap")
	env.eng.mu.RLock()
	r := env.eng.assistants[id]
	env.eng.mu.RUnlock()
	if r == nil {
		t.Fatal("no assistant run")
	}
	env.eng.assistantFallback(r, assistantPlan{}, "prepare", errors.New("openai realtime: key refused"), "")
	env.eng.mu.RLock()
	left := env.eng.assistants[id]
	env.eng.mu.RUnlock()
	if left != nil {
		t.Fatal("the run was kept after its fallback")
	}
	for _, d := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if apiErr := env.eng.RevokeDevice(context.Background(), d, true); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	if st := env.state(id); st != contract.StateEnded {
		t.Fatalf("state %s after the last phone went, want ended", st)
	}
	if c := env.callFor("trunk-gap"); c.EndReason != contract.EndNoDevices {
		t.Fatalf("end %s", c.EndReason)
	}
}

// TestAssistantFailsAfterAnswer: OpenAI drops mid-call: the caller hears
// the congestion tone, then the call ends assistant_failed; a message
// taken before still counts.
func TestAssistantFailsAfterAnswer(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-x", "+31687654321")
	id := env.callID("trunk-x")
	s := env.session()
	env.running(s)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, Error: "openai: EOF"}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if env.media.played["trunk-x"] != assistantFailMedia {
		t.Fatalf("played %+v", env.media.played)
	}
	h := env.history(id)
	if h.EndReason != contract.EndAssistantFailed || h.Assistant.Outcome != contract.AssistantFailed {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}

	env.simulateInbound("trunk-x2", "+31687654321")
	id2 := env.callID("trunk-x2")
	s2 := env.session()
	env.running(s2)
	s2.h.OnMessage(message())
	s2.finish <- receptionist.Outcome{Result: receptionist.ResultMessage, EndReason: receptionist.EndAIFailed}
	env.waitState(id2, contract.StateEnded)
	env.waitIdle()
	if h := env.history(id2); h.EndReason != contract.EndAssistantFailed || h.Assistant.Outcome != contract.AssistantMessageTaken {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 1 {
		t.Fatalf("%d message pushes", n)
	}
}

// TestAssistantTimeCap: a session that doesn't stop by itself is stopped
// at the cap and the call ends assistant.
func TestAssistantTimeCap(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.AssistantMaxDuration = 200 * time.Millisecond })
	env.simulateInbound("trunk-cap", "+31687654321")
	id := env.callID("trunk-cap")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if h := env.history(id); h.EndReason != contract.EndAssistant || h.Assistant.Outcome != contract.AssistantNoMessage {
		t.Fatalf("history %+v", h)
	}
	if !strings.Contains(env.logText(), `"assistant_end":"time_limit"`) {
		t.Fatal("no time limit in the logs")
	}
}

// TestAssistantPutThroughAnswered: the assistant puts the caller through:
// screening, the screened ring with the name and reason only in the call
// view; a phone answers, joins the assistant's bridge, the media channel
// goes, and the call carries on as a connected call. Its end makes an
// answered entry with the outcome put_through and the assistant's
// transcript.
func TestAssistantPutThroughAnswered(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	env.simulateInbound("trunk-p", "+31612345678")
	id := env.callID("trunk-p")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	// The first ring's call.ended goes out just after the answer: wait for
	// it, so only the screened ring's pushes count below.
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || ended[0].msg.Screened {
		t.Fatalf("first call.ended %+v", ended)
	}
	env.apns.reset()
	env.fcm.reset()

	answered := make(chan bool, 1)
	go func() {
		answered <- s.h.PutThrough(context.Background(), receptionist.Screening{CallerName: "Jan de Vries", Reason: "Het lekt bij de buren"})
	}()
	env.waitState(id, contract.StateScreening)
	env.eng.PushWait()
	inc := env.pushesOf(contract.PushCallIncoming)
	if len(inc) != 2 {
		t.Fatalf("screened pushes %+v", inc)
	}
	for _, p := range inc {
		if !p.msg.Screened || strings.Contains(p.msg.Caller, "Jan") {
			t.Fatalf("push %+v", p.msg)
		}
	}
	v := env.view(env.ios.Device.DeviceID, id)
	if v.Device != contract.DeviceRinging || v.Assistant.Screening == nil || v.Assistant.Screening.CallerName != "Jan de Vries" ||
		v.RingExpiresAt == nil {
		t.Fatalf("screening view %+v", v)
	}
	resp, apiErr := env.eng.AnswerCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	// The Android phone stops its screened ring: answered elsewhere.
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || !ended[0].msg.Screened ||
		ended[0].msg.Reason != contract.PushAnsweredElsewhere || ended[0].target.DeviceID != env.and.Device.DeviceID {
		t.Fatalf("call.ended %+v", ended)
	}
	env.simulateJoin("dev-p", env.ios.Device.DeviceID, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	select {
	case ok := <-answered:
		if !ok {
			t.Fatal("PutThrough returned false")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("PutThrough never returned")
	}
	media := store.AssistantChannelID(id)
	if br := env.bridgeOf("dev-p"); len(br) < 2 || br[0] != "trunk-p" {
		t.Fatalf("phone not in the assistant's bridge: %v", br)
	}
	if _, ok := env.ari.hangupCause(media); !ok {
		t.Fatal("the assistant didn't leave")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough, Transcript: transcript()}
	env.waitIdle()
	if env.state(id) != contract.StateConnected {
		t.Fatal("put-through call ended with the assistant")
	}
	if _, err := env.eng.HangupCall(context.Background(), env.ios.Device.DeviceID, id); err != nil {
		t.Fatal(err)
	}
	h := env.history(id)
	if h.Outcome != contract.OutcomeAnswered || h.EndReason != contract.EndCompleted || h.Assistant.Outcome != contract.AssistantPutThrough ||
		h.Transcript != contract.TranscriptReady || h.HandledBy == nil {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Fatalf("%d message pushes for a put-through", n)
	}
	env.noPrivateLogs("Jan de Vries", "lekt")
}

// TestAssistantPutThroughGivenUpWhileAnswering: the bridge gives up on a
// put-through (its own timeout, or OpenAI cancels the tool) just after a
// phone answered: that answer wins. PutThrough waits for the phone's leg
// and returns true, so the assistant never resumes while Alex connects; a
// caller who hangs up meanwhile makes it return false.
func TestAssistantPutThroughGivenUpWhileAnswering(t *testing.T) {
	for _, joins := range []bool{true, false} {
		t.Run(fmt.Sprintf("joins=%v", joins), func(t *testing.T) {
			env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
			env.simulateInbound("trunk-g", "+31612345678")
			id := env.callID("trunk-g")
			s := env.session()
			env.running(s)
			env.waitState(id, contract.StateAssistant)

			ptx, giveUp := context.WithCancel(context.Background())
			defer giveUp()
			answered := make(chan bool, 1)
			go func() { answered <- s.h.PutThrough(ptx, receptionist.Screening{Reason: "Dringend"}) }()
			env.waitState(id, contract.StateScreening)
			resp, apiErr := env.eng.AnswerCall(context.Background(), env.ios.Device.DeviceID, id)
			if apiErr != nil {
				t.Fatal(apiErr)
			}
			giveUp()
			select {
			case ok := <-answered:
				t.Fatalf("PutThrough returned %v while the phone was joining", ok)
			case <-time.After(100 * time.Millisecond):
			}
			if st := env.state(id); st != contract.StateAnswering {
				t.Fatalf("state %s, want answering", st)
			}
			if joins {
				env.simulateJoin("dev-g", env.ios.Device.DeviceID, resp.Join.Extension)
				env.waitState(id, contract.StateConnected)
			} else {
				env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-g"}, Cause: 16})
			}
			select {
			case ok := <-answered:
				if ok != joins {
					t.Fatalf("PutThrough returned %v", ok)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("PutThrough never returned")
			}
		})
	}
}

// TestAssistantPutThroughNotAnswered: nobody takes the screened call in
// time, or every phone declines it: back to the assistant, the phones stop
// (call.ended reason assistant), PutThrough returns false, and it can't
// put the call through twice.
func TestAssistantPutThroughNotAnswered(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-pn", "+31687654321")
	id := env.callID("trunk-pn")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	env.eng.PushWait()
	env.fcm.reset()
	if s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Dringend"}) {
		t.Fatal("answered")
	}
	if env.state(id) != contract.StateAssistant {
		t.Fatalf("state %s", env.state(id))
	}
	// The Android phone already had a call.ended for this call when the
	// assistant answered. The one that stops the screened ring is screened:
	// its own delivery, so the dispatcher sends it too and the phone ends
	// the screened ring (a phone in the background has no event stream).
	ended := env.waitPushes(contract.PushCallEnded, 1)
	if len(ended) != 1 || !ended[0].msg.Screened || ended[0].msg.Reason != contract.PushAssistantAnswered ||
		ended[0].msg.CallID != id || ended[0].target.DeviceID != env.and.Device.DeviceID {
		t.Fatalf("call.ended %+v", ended)
	}
	first := contract.NewEndedPush(id, contract.PushAssistantAnswered, env.eng.now())
	if ended[0].msg.DeliveryID(env.and.Device.DeviceID) == first.DeliveryID(env.and.Device.DeviceID) {
		t.Fatal("the screened ring's call.ended shares the first ring's delivery id")
	}
	v := env.view(env.and.Device.DeviceID, id)
	if v.Device != contract.DeviceAssistant || v.RingExpiresAt != nil || v.OwnerDeviceID != "" {
		t.Fatalf("view %+v", v)
	}
	if s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Nog eens"}) {
		t.Fatal("a second put-through")
	}

	// Every phone declines: back at once.
	env.simulateInbound("trunk-pd", "+31687654321")
	// line busy while the first call is with the assistant
	if c := env.callFor("trunk-pd"); c.EndReason != contract.EndLineBusy {
		t.Fatalf("busy %+v", c)
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()

	env.simulateInbound("trunk-pd2", "+31687654321")
	id2 := env.callID("trunk-pd2")
	s2 := env.session()
	env.running(s2)
	done := make(chan bool, 1)
	go func() { done <- s2.h.PutThrough(context.Background(), receptionist.Screening{Reason: "x"}) }()
	env.waitState(id2, contract.StateScreening)
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, err := env.eng.DeclineCall(context.Background(), dev, id2); err != nil {
			t.Fatal(err)
		}
	}
	if <-done {
		t.Fatal("answered after declines")
	}
	if env.state(id2) != contract.StateAssistant {
		t.Fatalf("state %s", env.state(id2))
	}
	// The caller hangs up while it rings again? Not here: the assistant
	// ends the call.
	s2.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id2, contract.StateEnded)
}

// TestAssistantPutThroughCallerLeaves: the caller hangs up while the
// phones ring for the put-through: caller_cancelled.
func TestAssistantPutThroughCallerLeaves(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	env.simulateInbound("trunk-pc", "+31687654321")
	id := env.callID("trunk-pc")
	s := env.session()
	env.running(s)
	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "x"}) }()
	env.waitState(id, contract.StateScreening)
	// Every push so far has gone out (the first ring's end, both screened
	// rings): only the screened ring's end counts below.
	if inc := env.waitPushes(contract.PushCallIncoming, 4); len(inc) != 4 {
		t.Fatalf("incoming pushes %+v", inc)
	}
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || ended[0].msg.Screened {
		t.Fatalf("first call.ended %+v", ended)
	}
	env.fcm.reset()
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-pc"}})
	if <-done {
		t.Fatal("answered")
	}
	env.waitIdle()
	// The Android phone stops its screened ring: the caller left.
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || !ended[0].msg.Screened ||
		ended[0].msg.Reason != contract.PushEndReason(contract.EndCallerCancelled) || ended[0].target.DeviceID != env.and.Device.DeviceID {
		t.Fatalf("call.ended %+v", ended)
	}
	h := env.history(id)
	if h.EndReason != contract.EndCallerCancelled || h.Assistant == nil || h.Outcome != contract.OutcomeAssistant {
		t.Fatalf("history %+v", h)
	}
}

// TestAssistantMessageAfterHangupIsSaved: a message recorded just after
// the caller hung up goes into the history entry, and that change is
// written with the save it triggers, not left for a later one.
func TestAssistantMessageAfterHangupIsSaved(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-mh", "+31687654321")
	id := env.callID("trunk-mh")
	s := env.session()
	env.running(s)
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-mh"}, Cause: 16})
	env.waitState(id, contract.StateEnded)
	s.h.OnMessage(message())
	env.eng.mu.RLock()
	unsaved := env.eng.dirty & store.DomainHistory
	env.eng.mu.RUnlock()
	if unsaved != 0 {
		t.Fatal("the history change was left unsaved")
	}
	if h := env.history(id); h.Assistant == nil || h.Assistant.Outcome != contract.AssistantMessageTaken {
		t.Fatalf("history %+v", h)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
}

// TestAssistantRestart: the service stops during an assistant call: the
// call ends service_restart with the message kept; after a crash the
// restarted engine ends it the same way.
func TestAssistantRestart(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-r", "+31687654321")
	id := env.callID("trunk-r")
	s := env.session()
	env.running(s)
	s.h.OnMessage(message())
	env.eng.Close()
	c := env.callFor(string(id))
	if c == nil || c.EndReason != contract.EndServiceRestart {
		t.Fatalf("after close %+v", c)
	}
	fs, st, err := store.Open(env.dir + "/state")
	if err != nil {
		t.Fatal(err)
	}
	var rec *store.HistoryRecord
	for _, r := range st.History {
		if r.CallID == id {
			rec = r
		}
	}
	if rec == nil || rec.Assistant == nil || rec.Assistant.Outcome != contract.AssistantMessageTaken {
		t.Fatalf("history after restart %+v", rec)
	}

	// A crash: the saved call is still with the assistant.
	st.Calls[id].State = contract.StateAssistant
	st.Calls[id].EndReason = ""
	st.Calls[id].EndedAt = nil
	st.History = nil
	eng2 := New(Config{Logger: env.eng.log}, fs, st, newFakeARI(), nil, nil)
	defer eng2.Close()
	eng2.OnARIConnect(context.Background())
	eng2.mu.RLock()
	c2 := eng2.state.Calls[id]
	h2 := eng2.state.HistoryRecordFor(id)
	eng2.mu.RUnlock()
	if c2.EndReason != contract.EndServiceRestart || h2 == nil || h2.EntryFor("").Validate() != nil ||
		h2.Assistant.Outcome != contract.AssistantMessageTaken {
		t.Fatalf("after a crash %+v %+v", c2, h2)
	}
}

// TestAssistantPutThroughRecorded: with transcripts on, a put-through call
// that a phone took is recorded from the moment it connected. Its
// transcript stays pending until the worker's result, which follows the
// assistant's part (shifted to count from the assistant's answer); when
// the worker fails, the assistant's part alone is the transcript.
func TestAssistantPutThroughRecorded(t *testing.T) {
	dir := t.TempDir()
	recDir := filepath.Join(dir, "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: time.Date(2026, 12, 14, 20, 0, 0, 0, time.UTC)}
	rec := newFakeRecorder(recDir)
	fa := newFakeARI()
	ast := newFakeAssistant()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	mob := &mobileFixture{}
	eng := New(Config{
		Mobile:     mob,
		APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43),
		RingTimeout: 5 * time.Second, JoinTimeout: 5 * time.Second, Now: clock.Now,
		Logger: slog.New(slog.NewJSONHandler(&lockedBuffer{}, nil)), Recorder: rec, RecordingDir: recDir,
		Assistant: ast, Media: &fakeMedia{}, AssistantAnswerAfter: 50 * time.Millisecond, PutThroughRingTimeout: 3 * time.Second,
	}, fs, st, fa, []contract.PushSender{&fakePushSender{provider: contract.PushFCM}}, nil)
	eng.OnARIConnect(context.Background())
	defer eng.Close()
	env := &transcriptEnv{testHarness: &testHarness{t: t, dir: dir, ari: fa, mobile: mob, eng: eng}, clock: clock, rec: rec}
	env.devID = env.enrollDevice("Pixel", contract.PlatformAndroid).Device.DeviceID
	env.setTranscripts(true)
	on := true
	if _, apiErr := eng.PatchSettings(env.devID, receptionistPatch(eng.Settings().Version, &on, nil, nil)); apiErr != nil {
		t.Fatal(apiErr)
	}
	aenv := &assistantEnv{testHarness: env.testHarness, ast: ast}

	call := func(trunk string) contract.CallID {
		env.simulateInbound(trunk, "+31612345678")
		id := aenv.callID(trunk)
		s := aenv.session()
		aenv.running(s)
		env.clock.Add(10 * time.Second)
		done := make(chan bool, 1)
		go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Dringend"}) }()
		aenv.waitState(id, contract.StateScreening)
		ans, apiErr := eng.AnswerCall(context.Background(), env.devID, id)
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		env.simulateJoin("dev-"+trunk, env.devID, ans.Join.Extension)
		if !<-done {
			t.Fatal("not put through")
		}
		env.startSnoops(id)
		s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough, Transcript: transcript()}
		aenv.waitIdle()
		env.clock.Add(30 * time.Second)
		env.hangupTrunk(trunk)
		if got := env.historyTranscript(id); got != contract.TranscriptPending {
			t.Fatalf("transcript %q, want pending", got)
		}
		return id
	}

	id := call("trunk-rec1")
	env.clock.Add(10 * time.Second)
	job := eng.ClaimTranscriptJob(context.Background(), 0)
	if job == nil || job.CallID != id {
		t.Fatalf("job %+v", job)
	}
	if apiErr := eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatal(apiErr)
	}
	tr, apiErr := eng.GetTranscript(id)
	if apiErr != nil || tr.Validate() != nil || len(tr.Segments) != 4 || tr.Summary == "" {
		t.Fatalf("merged transcript %+v %v", tr, apiErr)
	}
	if tr.Segments[0].Speaker != contract.SpeakerAssistant || tr.Segments[2].StartMS != 10000+600 || tr.Segments[3].Speaker != contract.SpeakerOwner {
		t.Fatalf("merged segments %+v", tr.Segments)
	}

	// The worker fails: the assistant's part stays, ready.
	id2 := call("trunk-rec2")
	env.clock.Add(contract.WorkerAudioRetention + time.Minute)
	eng.SweepTranscripts(context.Background())
	if got := env.historyTranscript(id2); got != contract.TranscriptReady {
		t.Fatalf("after the job expired: %q", got)
	}
	if tr, apiErr := eng.GetTranscript(id2); apiErr != nil || len(tr.Segments) != 2 || tr.Summary != "" {
		t.Fatalf("assistant part %+v %v", tr, apiErr)
	}

	// The worker reports its last failure: the assistant's part stays
	// ready too (a failed entry would hide it, and a restart would then
	// delete its file).
	id3 := call("trunk-rec3")
	for attempt := 1; attempt <= contract.WorkerMaxAttempts; attempt++ {
		env.clock.Add(time.Duration(attempt) * contract.WorkerRetryDelay)
		job := eng.ClaimTranscriptJob(context.Background(), 0)
		if job == nil || job.CallID != id3 {
			t.Fatalf("attempt %d: job %+v", attempt, job)
		}
		if apiErr := eng.TranscriptFailure(job.JobID, contract.WorkerFailTranscribeFailed); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	if eng.TranscriptJobCount() != 0 {
		t.Fatal("the job is still there")
	}
	if got := env.historyTranscript(id3); got != contract.TranscriptReady {
		t.Fatalf("after the last failure: %q", got)
	}
	if tr, apiErr := eng.GetTranscript(id3); apiErr != nil || tr.State != contract.TranscriptReady || len(tr.Segments) != 2 {
		t.Fatalf("assistant part after the last failure %+v %v", tr, apiErr)
	}
}

// TestAssistantMessageDuringQuietHours: while quiet hours apply when the
// message is ready, the assistant's message goes to Recents (the history
// entry, its transcript and the transcript event) without an
// assistant.message push: for a call that arrived during quiet hours, and
// for one that arrived before they started. Once they are over the push
// goes out again. The log line names only the call.
func TestAssistantMessageDuringQuietHours(t *testing.T) {
	env := newAssistantEnv(t, nil)
	dev := env.and.Device.DeviceID
	setQuiet := func(mode string) {
		t.Helper()
		if _, err := env.eng.PatchSettings(dev, settingsPatch(env.eng.Settings().Version, mode, "", "")); err != nil {
			t.Fatal(err)
		}
	}
	takeMessage := func(trunk string, beforeEnd func()) contract.CallID {
		t.Helper()
		env.simulateInbound(trunk, "+31612345678")
		id := env.callID(trunk)
		s := env.session()
		env.running(s)
		s.h.OnMessage(message())
		if beforeEnd != nil {
			beforeEnd()
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultMessage, EndReason: receptionist.EndCall, Transcript: transcript()}
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		if h := env.history(id); h.Assistant == nil || h.Assistant.Outcome != contract.AssistantMessageTaken ||
			h.Assistant.Message == nil || h.Transcript != contract.TranscriptReady {
			t.Fatalf("history %+v", h)
		}
		return id
	}

	events, unsub := env.eng.SSE().Subscribe(dev)
	defer unsub()
	setQuiet("on")
	night := takeMessage("trunk-mq1", nil)
	sawTranscript := false
	for done := false; !done; {
		select {
		case ev := <-events:
			sawTranscript = sawTranscript || ev.Type == contract.EventTranscript && strings.Contains(string(ev.Data), string(night))
		case <-time.After(100 * time.Millisecond):
			done = true
		}
	}
	if !sawTranscript {
		t.Fatal("no transcript event during quiet hours")
	}

	// Arrived before quiet hours started, the message is ready during them.
	setQuiet("off")
	evening := takeMessage("trunk-mq2", func() { setQuiet("on") })
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Fatalf("%d message pushes during quiet hours", n)
	}

	// Daytime: the push as before.
	setQuiet("off")
	day := takeMessage("trunk-mq3", nil)
	// The Android phone; the iPhone has no alert token here.
	msgs := env.waitPushes(contract.PushAssistantMessage, 1)
	if len(msgs) != 1 {
		t.Fatalf("daytime message pushes %+v", msgs)
	}
	for _, p := range msgs {
		if p.msg.CallID != day {
			t.Fatalf("a push for %s, want only %s", p.msg.CallID, day)
		}
	}
	logs := env.logText()
	for _, id := range []contract.CallID{night, evening} {
		if !strings.Contains(logs, `"msg":"assistant message kept in recents without a push: quiet hours","call_id":"`+string(id)+`"`) {
			t.Fatalf("no quiet-hours line for %s:\n%s", id, logs)
		}
	}
	env.noPrivateLogs("Jan de Vries", "offerte", "612345678", "Goedenavond")
}
