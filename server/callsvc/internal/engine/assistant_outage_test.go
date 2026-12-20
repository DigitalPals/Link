package engine

import (
	"context"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// hangingAssistant tells the test how long each Prepare was given (its
// context's deadline), and while hang is set never answers: OpenAI down
// without a word, until the engine gives up.
type hangingAssistant struct {
	*fakeAssistant
	hang    atomic.Bool
	budgets chan time.Duration
}

func newHangingAssistant() *hangingAssistant {
	return &hangingAssistant{fakeAssistant: newFakeAssistant(), budgets: make(chan time.Duration, 16)}
}

func (h *hangingAssistant) Prepare(ctx context.Context, call receptionist.CallContext, hd receptionist.Handler) (AssistantSession, error) {
	d := time.Duration(-1)
	if dl, ok := ctx.Deadline(); ok {
		d = time.Until(dl)
	}
	h.budgets <- d
	if h.hang.Load() {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	return h.fakeAssistant.Prepare(ctx, call, hd)
}

func (h *hangingAssistant) budget(t *testing.T) time.Duration {
	t.Helper()
	select {
	case d := <-h.budgets:
		return d
	case <-time.After(3 * time.Second):
		t.Fatal("no prepare")
	}
	return 0
}

// stuckMedia never makes the media channel: it waits for its context and
// says how long it was given.
type stuckMedia struct {
	*fakeMedia
	budgets chan time.Duration
}

func (m *stuckMedia) CreateExternalMedia(ctx context.Context, _ ari.ExternalMediaParams) (*ari.Channel, error) {
	d := time.Duration(-1)
	if dl, ok := ctx.Deadline(); ok {
		d = time.Until(dl)
	}
	m.budgets <- d
	<-ctx.Done()
	return nil, ctx.Err()
}

func (env *assistantEnv) outageUntil() time.Time {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	return env.eng.assistantOutageUntil
}

// TestAssistantOutageWindow fixes how repeated slow failures are bounded.
// A prepare gets AssistantPrepareTimeout; one that fails opens a window of
// AssistantOutageWindow in which every prepare gets only
// AssistantOutagePrepareTimeout. A failure inside the window doesn't make
// it longer, so once it is over the next call gets the whole timeout
// again: the assistant is never skipped. A successful prepare closes the
// window at once. The stored openai_unavailable state (from before a
// restart) never shortens a prepare. A call the assistant can't take still
// ends (here: everyone else's rule is assistant, so assistant_failed:
// busy, missed).
func TestAssistantOutageWindow(t *testing.T) {
	const full, short = 400 * time.Millisecond, 100 * time.Millisecond
	ha := newHangingAssistant()
	env := newAssistantEnv(t, func(c *Config) {
		c.Assistant = ha
		c.AssistantPrepareTimeout = full
		c.AssistantOutagePrepareTimeout = short
		c.AssistantOutageWindow = time.Minute
	})
	env.ast = ha.fakeAssistant // env.session() takes its sessions
	e := env.eng
	if _, err := e.PatchSettings(env.and.Device.DeviceID, contract.PatchSettingsRequest{Version: ptr(e.Settings().Version),
		AI: &contract.AISettingsPatch{UnknownRule: ptr(contract.RuleAssistant)}}); err != nil {
		t.Fatal(err)
	}
	e.mu.Lock()
	e.state.AIUsage.OpenAIFailed = true // stale, as after a restart
	e.mu.Unlock()
	fails := func(trunk string, want time.Duration) {
		t.Helper()
		start := time.Now()
		env.simulateInbound(trunk, "+31687654321")
		id := env.callID(trunk)
		if d := ha.budget(t); d > want || d < want-80*time.Millisecond {
			t.Fatalf("%s: prepare given %v, want %v", trunk, d, want)
		}
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		if took := time.Since(start); took > want+250*time.Millisecond {
			t.Fatalf("%s: the caller waited %v", trunk, took)
		}
		if c := env.callFor(trunk); c.EndReason != contract.EndAssistantFailed || c.Assistant != nil {
			t.Fatalf("%s: %+v", trunk, c)
		}
		if h := env.history(id); h.Outcome != contract.OutcomeMissed || h.Assistant != nil {
			t.Fatalf("%s: history %+v", trunk, h)
		}
		waitFor(t, "the trunk's hangup", func() bool { _, ok := env.ari.hangupCause(trunk); return ok })
		if cause, _ := env.ari.hangupCause(trunk); cause != contract.CauseUserBusy {
			t.Fatalf("%s: cause %d", trunk, cause)
		}
	}
	succeeds := func(trunk string, want time.Duration) {
		t.Helper()
		env.simulateInbound(trunk, "+31687654321")
		id := env.callID(trunk)
		if d := ha.budget(t); d > want || d < want-80*time.Millisecond {
			t.Fatalf("%s: prepare given %v, want %v", trunk, d, want)
		}
		s := env.session()
		env.running(s)
		if !env.outageUntil().IsZero() {
			t.Fatalf("%s: a successful prepare left the window open", trunk)
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall, Transcript: []receptionist.Segment{}}
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
	}

	// OpenAI hangs: the first call waits the whole timeout and opens the
	// window, though the stored state already said OpenAI failed.
	ha.hang.Store(true)
	fails("trunk-o1", full)
	until := env.outageUntil()
	if left := time.Until(until); left < 50*time.Second || left > time.Minute {
		t.Fatalf("window open for %v more", left)
	}
	if !slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("no openai_unavailable")
	}
	// In the window: the short timeout, and the window stays as it was.
	fails("trunk-o2", short)
	fails("trunk-o3", short)
	if !env.outageUntil().Equal(until) {
		t.Fatal("a failure in the window made it longer")
	}

	// The window is over: the whole timeout again, and OpenAI is back.
	e.mu.Lock()
	e.assistantOutageUntil = time.Now().Add(-time.Millisecond)
	e.mu.Unlock()
	ha.hang.Store(false)
	succeeds("trunk-o4", full)
	if slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("a whole session didn't clear openai_unavailable")
	}

	// A success in a window closes it at once.
	ha.hang.Store(true)
	fails("trunk-o5", full)
	ha.hang.Store(false)
	succeeds("trunk-o6", short)
	succeeds("trunk-o7", full)

	if logs := env.logText(); strings.Contains(logs, `"assistant_step":"too_late"`) {
		t.Fatalf("an outage taken for the call's budget:\n%s", logs)
	}
}

// TestAssistantBudgetCutsSlowPrepare: the receptionist's own prepare never
// runs past the call's budget (AssistantLatestAnswer from the arrival),
// even with time left on its own timeout. That is the call's budget, not
// an outage: the step is too_late, nothing about OpenAI is recorded, and
// the phones keep ringing as with the receptionist off.
func TestAssistantBudgetCutsSlowPrepare(t *testing.T) {
	ha := newHangingAssistant()
	env := newAssistantEnv(t, func(c *Config) {
		c.Assistant = ha
		c.AssistantLatestAnswer = 500 * time.Millisecond // prepared at 100 ms
	})
	ha.hang.Store(true)
	env.simulateInbound("trunk-b1", "+31687654321")
	id := env.callID("trunk-b1")
	if d := ha.budget(t); d > 400*time.Millisecond || d < 250*time.Millisecond {
		t.Fatalf("prepare given %v", d)
	}
	waitFor(t, "the fallback", func() bool { return strings.Contains(env.log.String(), `"assistant_step":"too_late"`) })
	for dev, v := range env.views(id) {
		if v.State != contract.StateRinging || v.Device != contract.DeviceRinging {
			t.Fatalf("%s's view %+v", dev, v)
		}
	}
	if !env.outageUntil().IsZero() || slices.Contains(env.eng.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("the call's budget counted as an OpenAI failure")
	}
	if !strings.Contains(env.logText(), "it goes on as without the receptionist") {
		t.Fatal("no fallback warning")
	}
}

// TestAssistantBudgetCutsLateSend: a phone sends the call late, while the
// receptionist's run still waits: its prepare gets only what is left of
// the call's budget, not the whole timeout. When that isn't enough the
// call ends assistant_failed at once (busy, so Odido's voicemail; missed,
// its phones cleared), with the step too_late.
func TestAssistantBudgetCutsLateSend(t *testing.T) {
	ha := newHangingAssistant()
	env := newAssistantEnv(t, func(c *Config) {
		c.Assistant = ha
		c.AssistantAnswerAfter = 10 * time.Second
		c.AssistantLatestAnswer = 600 * time.Millisecond
	})
	ha.hang.Store(true)
	start := time.Now()
	env.simulateInbound("trunk-b2", "+31687654321")
	id := env.callID("trunk-b2")
	time.Sleep(400 * time.Millisecond)
	env.send(env.ios.Device.DeviceID, id, sentName)
	if d := ha.budget(t); d > 200*time.Millisecond || d <= 0 {
		t.Fatalf("prepare given %v", d)
	}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if took := time.Since(start); took > time.Second {
		t.Fatalf("the caller waited %v", took)
	}
	if c := env.callFor(string(id)); c.EndReason != contract.EndAssistantFailed || c.Assistant != nil {
		t.Fatalf("call %+v", c)
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if h := env.historyFor(dev, id); h.Outcome != contract.OutcomeMissed || h.Device != contract.DeviceCleared || h.Transcript != "" {
			t.Fatalf("history %+v", h)
		}
	}
	waitFor(t, "the trunk's hangup", func() bool { _, ok := env.ari.hangupCause("trunk-b2"); return ok })
	if cause, _ := env.ari.hangupCause("trunk-b2"); cause != contract.CauseUserBusy {
		t.Fatalf("cause %d", cause)
	}
	if logs := env.logText(); !strings.Contains(logs, `"assistant_step":"too_late"`) {
		t.Fatalf("logs:\n%s", logs)
	}
	if !env.outageUntil().IsZero() {
		t.Fatal("the call's budget opened an outage window")
	}
	env.noNameStored(id)
}

// TestAssistantBudgetCutsMedia: making the media channel gets what is left
// of the call's budget, not its whole 3 s: a stuck channel gives up at the
// budget, and the phones keep ringing.
func TestAssistantBudgetCutsMedia(t *testing.T) {
	media := &stuckMedia{fakeMedia: &fakeMedia{}, budgets: make(chan time.Duration, 4)}
	env := newAssistantEnv(t, func(c *Config) {
		c.Media = media
		c.AssistantLatestAnswer = 500 * time.Millisecond // answers at 300 ms
	})
	start := time.Now()
	env.simulateInbound("trunk-b3", "+31687654321")
	id := env.callID("trunk-b3")
	s := env.session()
	select {
	case d := <-media.budgets:
		if d > 250*time.Millisecond {
			t.Fatalf("media given %v", d)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no media channel asked for")
	}
	waitFor(t, "the fallback", func() bool { return strings.Contains(env.log.String(), `"assistant_step":"too_late"`) })
	if took := time.Since(start); took > time.Second {
		t.Fatalf("gave up after %v", took)
	}
	if !s.closed.Load() {
		t.Fatal("the prepared session wasn't closed")
	}
	for dev, v := range env.views(id) {
		if v.State != contract.StateRinging || v.Device != contract.DeviceRinging {
			t.Fatalf("%s's view %+v", dev, v)
		}
	}
}

// TestAssistantBudgetDefault: the budget leaves every ring delay the
// settings allow (10-20 s) its answer, with the media timeout to spare,
// and answers at least 7 s before Odido's 30 s.
func TestAssistantBudgetDefault(t *testing.T) {
	if defaultAssistantLatestAnswer != 23*time.Second {
		t.Fatalf("budget %v", defaultAssistantLatestAnswer)
	}
	h := newTestHarness(t, nil)
	if h.eng.cfg.AssistantLatestAnswer != defaultAssistantLatestAnswer || h.eng.cfg.AssistantPrepareTimeout != 5*time.Second ||
		h.eng.cfg.AssistantOutagePrepareTimeout != 2*time.Second || h.eng.cfg.AssistantOutageWindow != 2*time.Minute {
		t.Fatalf("defaults %+v", h.eng.cfg)
	}
	for s := contract.ReceptionistMinAnswerAfterS; s <= contract.ReceptionistMaxAnswerAfterS; s++ {
		answer := time.Duration(s) * time.Second
		prepared := answer - defaultAssistantPrepareAhead + defaultAssistantPrepareTimeout
		if answer+assistantMediaTimeout > defaultAssistantLatestAnswer || prepared > defaultAssistantLatestAnswer {
			t.Errorf("answer_after_s %d doesn't fit the budget", s)
		}
	}
}

// Capture the deadline passed to Asterisk, separately from the timeout
// for building the bridge. A refused answer must not produce a timing.
type refusedAssistantAnswer struct {
	*fakeARI
	deadline time.Time
}

func (a *refusedAssistantAnswer) AnswerChannel(ctx context.Context, id string) error {
	a.deadline, _ = ctx.Deadline()
	return ari.ErrNotFound
}

func TestAssistantBudgetIncludesTrunkAnswer(t *testing.T) {
	env := newAssistantEnv(t, nil)
	a := &refusedAssistantAnswer{fakeARI: newFakeARI()}
	e := &Engine{cfg: Config{AssistantLatestAnswer: 23 * time.Second}, ari: a, log: env.eng.log}
	p := assistantPlan{arrived: time.Now().Add(-21 * time.Second), trunkID: "trunk-refused"}
	if err := e.answerAssistantTrunk(context.Background(), p, time.Now()); err != ari.ErrNotFound {
		t.Fatalf("unexpected answer result %v", err)
	}
	if !a.deadline.Equal(p.arrived.Add(e.cfg.AssistantLatestAnswer)) {
		t.Fatalf("trunk deadline fell outside the call budget: %v", a.deadline)
	}
	if strings.Contains(env.logText(), "ring_to_answer_ms") {
		t.Fatal("logged an answer before Asterisk confirmed it")
	}
}
