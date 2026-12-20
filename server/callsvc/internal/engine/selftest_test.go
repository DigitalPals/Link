package engine

import (
	"context"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// selfTestAssistant is the fake assistant with a fake caller line.
type selfTestAssistant struct {
	*fakeAssistant
	line    *fakeCallerLine
	dialErr error
	dialed  atomic.Value // string
}

func (a *selfTestAssistant) DialCaller(_ context.Context, conn string) (CallerLine, error) {
	if a.dialErr != nil {
		return nil, a.dialErr
	}
	a.dialed.Store(conn)
	return a.line, nil
}

// fakeCallerLine plays Asterisk's side of the caller channel: a frame every
// 20 ms, loud while the assistant "speaks".
type fakeCallerLine struct {
	speaking atomic.Bool
	written  atomic.Int64 // every frame the caller's side sent
	voiced   atomic.Int64 // the frames that were not silence
	closed   chan struct{}
	once     sync.Once
}

func newFakeCallerLine() *fakeCallerLine { return &fakeCallerLine{closed: make(chan struct{})} }

func (l *fakeCallerLine) Read() (receptionist.MediaEvent, error) {
	select {
	case <-l.closed:
		return receptionist.MediaEvent{}, errors.New("closed")
	case <-time.After(receptionist.FrameDuration):
	}
	f := make([]byte, receptionist.FrameBytes)
	if l.speaking.Load() {
		for i := 0; i < len(f); i += 2 {
			f[i+1] = 0x20 // 8192
		}
	}
	return receptionist.MediaEvent{Audio: f}, nil
}

func (l *fakeCallerLine) WriteAudio(pcm []byte) error {
	if len(pcm) != receptionist.FrameBytes {
		return errors.New("not one frame")
	}
	l.written.Add(1)
	for _, b := range pcm {
		if b != 0 {
			l.voiced.Add(1)
			break
		}
	}
	return nil
}

func (l *fakeCallerLine) Close() error {
	l.once.Do(func() { close(l.closed) })
	return nil
}

func newSelfTestEnv(t *testing.T) (*assistantEnv, *selfTestAssistant) {
	t.Helper()
	sa := &selfTestAssistant{fakeAssistant: newFakeAssistant(), line: newFakeCallerLine()}
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = sa })
	env.eng.selfTestT = selfTestTiming{cap: 5 * time.Second, greet: 2 * time.Second, gap: 100 * time.Millisecond,
		tail: 200 * time.Millisecond, end: 300 * time.Millisecond}
	return env, sa
}

// callerPCM is a recording of frames 20 ms frames, none of them silent.
func callerPCM(frames int) []byte {
	b := make([]byte, frames*receptionist.FrameBytes)
	for i := 1; i < len(b); i += 2 {
		b[i] = 0x10
	}
	return b
}

// speak makes the fake assistant audible for d.
func (l *fakeCallerLine) speak(d time.Duration) {
	l.speaking.Store(true)
	time.Sleep(d)
	l.speaking.Store(false)
}

func TestSelfTestTakesAMessage(t *testing.T) {
	t.Run("clears earlier failure", func(t *testing.T) { checkSelfTestMessage(t, false) })
	t.Run("keeps newer failure", func(t *testing.T) { checkSelfTestMessage(t, true) })
}

func checkSelfTestMessage(t *testing.T, newerFailure bool) {
	env, sa := newSelfTestEnv(t)
	env.eng.recordOpenAI(3*time.Second, true)
	before := env.eng.AIStatus()
	if len(before.Issues) != 1 || before.Issues[0] != "openai_unavailable" {
		t.Fatalf("expected an OpenAI warning: %+v", before)
	}
	env.apns.reset()
	env.fcm.reset()
	type result struct {
		rep *SelfTestReport
		err *APIError
	}
	done := make(chan result, 1)
	go func() {
		rep, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(10))
		done <- result{rep, err}
	}()

	s := <-sa.newSession
	<-s.started
	if got, _ := s.connected.Load().(string); !strings.HasPrefix(got, "conn-"+store.SelfTestChannelPrefix+"assistant-") {
		t.Fatalf("assistant connected to %q", got)
	}
	sa.line.speak(100 * time.Millisecond) // the greeting
	for sa.line.voiced.Load() < 10 {      // the caller speaks
		time.Sleep(10 * time.Millisecond)
	}
	if _, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(10)); err == nil || err.Code != contract.ErrLineBusy {
		t.Fatalf("second self-test: %v", err)
	}
	if newerFailure {
		env.eng.recordOpenAI(0, true)
	}
	sa.line.speak(100 * time.Millisecond) // the reply
	s.h.OnMessage(receptionist.Message{CallerName: "Test", Reason: "Een testbericht"})
	s.finish <- receptionist.Outcome{Result: receptionist.ResultMessage, EndReason: receptionist.EndCall, Model: "m",
		FirstAudioMS: 50, DurationMS: 900, Transcript: []receptionist.Segment{{Speaker: "assistant", Text: "Goedemiddag"}}}

	r := <-done
	if r.err != nil {
		t.Fatal(r.err)
	}
	rep := r.rep
	if rep.Result != receptionist.ResultMessage || rep.Model != "m" || rep.Message == nil || rep.PutThrough != 0 {
		t.Fatalf("report %+v", rep)
	}
	if rep.PrepareMS < 0 || rep.MediaMS < 0 || rep.GreetingMS < 0 || rep.ResponseMS < 0 || rep.CallerMS != 200 {
		t.Fatalf("timings %+v", rep)
	}
	if len(rep.Audio) < 44+20*receptionist.FrameBytes || string(rep.Audio[:4]) != "RIFF" {
		t.Fatalf("audio %d bytes", len(rep.Audio))
	}
	if len(rep.Transcript) != 1 || len(rep.Cleanup) != 0 {
		t.Fatalf("transcript %v cleanup %v", rep.Transcript, rep.Cleanup)
	}
	after := env.eng.AIStatus()
	if (len(after.Issues) != 0) != newerFailure || after.Seconds != before.Seconds {
		t.Fatalf("wrong health or usage after self-test: %+v", after)
	}
	// The test said Alex can't be reached.
	calls := sa.fakeAssistant.calls
	if len(calls) != 1 || !calls[0].OwnerUnreachable || calls[0].QuietHours || calls[0].ContactName != "" {
		t.Fatalf("call context %+v", calls)
	}
	assertSelfTestCleaned(t, env, rep)
	if len(env.apns.Sent())+len(env.fcm.Sent()) != 0 {
		t.Fatal("the self-test pushed")
	}
	if strings.Contains(env.log.String(), "testbericht") || strings.Contains(env.log.String(), "Goedemiddag") {
		t.Fatal("conversation text in the log")
	}
	if !strings.Contains(env.log.String(), `"assistant_result":"message"`) {
		t.Fatalf("no result log: %s", env.log.String())
	}
}

// The assistant never ends the call: the test hangs it up after the tail.
func TestSelfTestHangsUp(t *testing.T) {
	env, sa := newSelfTestEnv(t)
	env.eng.recordOpenAI(0, true)
	go func() {
		s := <-sa.newSession
		<-s.started
		sa.line.speak(100 * time.Millisecond)
		for sa.line.voiced.Load() < 5 {
			time.Sleep(10 * time.Millisecond)
		}
		sa.line.speak(60 * time.Millisecond)
	}()
	rep, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(5))
	if err != nil {
		t.Fatal(err)
	}
	if len(env.eng.AIStatus().Issues) == 0 {
		t.Fatal("cancelled test cleared an OpenAI warning")
	}
	if rep.EndReason != receptionist.EndCancelled || rep.ResponseMS < 0 {
		t.Fatalf("report %+v", rep)
	}
	env.ari.mu.Lock()
	hung := env.ari.hangups[rep.Channels[1]]
	env.ari.mu.Unlock()
	if hung != contract.CauseNormalClearing {
		t.Fatal("assistant channel not hung up")
	}
	assertSelfTestCleaned(t, env, rep)
}

// TestSelfTestLineSendsSilence: like a phone line, the caller's side sends
// a frame every 20 ms, silence before and after the recording, so
// OpenAI's voice detection hears the caller finish.
func TestSelfTestLineSendsSilence(t *testing.T) {
	env, sa := newSelfTestEnv(t)
	checked := make(chan struct{})
	go func() {
		defer close(checked)
		s := <-sa.newSession
		<-s.started
		time.Sleep(60 * time.Millisecond)
		if sa.line.written.Load() == 0 {
			t.Error("no silence before the greeting")
		}
		sa.line.speak(100 * time.Millisecond)
		for sa.line.voiced.Load() < 5 {
			time.Sleep(5 * time.Millisecond)
		}
		w := sa.line.written.Load()
		time.Sleep(150 * time.Millisecond)
		if got := sa.line.written.Load() - w; got < 4 {
			t.Errorf("%d frames in 150 ms after the recording", got)
		}
		if v := sa.line.voiced.Load(); v != 5 {
			t.Errorf("voiced frames %d, want the recording's 5", v)
		}
	}()
	rep, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(5))
	<-checked
	if err != nil {
		t.Fatal(err)
	}
	if rep.ResponseMS < 0 && rep.EndReason != receptionist.EndCancelled {
		t.Fatalf("report %+v", rep)
	}
	assertSelfTestCleaned(t, env, rep)
}

func TestSelfTestFailures(t *testing.T) {
	env, sa := newSelfTestEnv(t)
	if _, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(0)); err == nil || err.Field != "caller" {
		t.Fatalf("empty recording: %v", err)
	}
	if _, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(3001)); err == nil || err.Field != "caller" {
		t.Fatalf("long recording: %v", err)
	}

	// OpenAI can't be reached: a report, nothing made.
	sa.prepareErr = errors.New("dial openai: no route to host key=sk-fake-Secret")
	rep, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(5))
	if err != nil || rep.Result != receptionist.ResultFailed || !strings.HasPrefix(rep.Error, "prepare: ") ||
		strings.Contains(rep.Error, "sk-fake-Secret") || len(rep.Channels) != 0 {
		t.Fatalf("prepare failure %+v %v", rep, err)
	}
	sa.prepareErr = nil

	// The caller's media socket fails: everything made is removed. No
	// bridge was made yet: a media channel enters Stasis only once its
	// socket is connected, so it can be bridged only after that.
	sa.dialErr = errors.New("media connect: refused")
	env.ari.mu.Lock()
	bridgesBefore := env.ari.nextBridge
	env.ari.mu.Unlock()
	rep, err = env.eng.ReceptionistSelfTest(context.Background(), callerPCM(5))
	if err != nil || !strings.HasPrefix(rep.Error, "caller media: ") || len(rep.Channels) != 2 {
		t.Fatalf("media failure %+v %v", rep, err)
	}
	env.ari.mu.Lock()
	bridged := env.ari.nextBridge != bridgesBefore
	env.ari.mu.Unlock()
	if bridged {
		t.Fatal("bridged the media channels before their sockets were connected")
	}
	assertSelfTestCleaned(t, env, rep)
	sa.dialErr = nil

	// During a call it refuses.
	env.simulateInbound("trunk-st-1", "+31612345678")
	if _, err := env.eng.ReceptionistSelfTest(context.Background(), callerPCM(5)); err == nil || err.Code != contract.ErrLineBusy {
		t.Fatalf("during a call: %v", err)
	}

	// Without a key it is unavailable.
	plain := newTestHarness(t, nil)
	if _, err := plain.eng.ReceptionistSelfTest(context.Background(), callerPCM(5)); err == nil || err.Code != contract.ErrServiceUnavailable {
		t.Fatalf("no assistant: %v", err)
	}
}

// assertSelfTestCleaned: both channels hung up, the bridge gone, no call.
func assertSelfTestCleaned(t *testing.T, env *assistantEnv, rep *SelfTestReport) {
	t.Helper()
	env.ari.mu.Lock()
	defer env.ari.mu.Unlock()
	for _, ch := range rep.Channels {
		if !strings.HasPrefix(ch, store.SelfTestChannelPrefix) {
			t.Fatalf("channel %q", ch)
		}
		if _, ok := env.ari.hangups[ch]; !ok {
			t.Fatalf("%s not hung up", ch)
		}
	}
	if len(env.ari.bridges) != 0 {
		t.Fatalf("bridges left: %v", env.ari.bridges)
	}
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	if len(env.eng.state.Calls) != 0 || env.eng.selfTesting {
		t.Fatal("the self-test left state")
	}
}
