package engine

import (
	"context"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// The assistant reserves a ringing call before it answers the trunk leg,
// so no phone can win it meanwhile, and shows it answered only once ARI
// confirms that answer (docs/receptionist.md "Answering"). A trunk answer
// that fails or runs out of the call's budget after the reservation ends
// the call assistant_failed from ringing: busy (cause 17), missed, no
// assistant part, no assistant.answered push and no call event with the
// assistant. A newer end (the caller, a decline, a timer) is never undone.

// heldAnswerARI holds ARI's answer of one trunk leg until the test
// releases it with its result (nil answers it), or its context ends
// (unless late: then only the release ends it, as an answer Asterisk
// already carried out).
type heldAnswerARI struct {
	*fakeARI
	trunk   string
	late    bool
	entered chan struct{}
	release chan error

	mu       sync.Mutex
	deadline time.Time
}

// holdAnswer makes the engine's ARI hold the answer of trunk. Call it
// before the call arrives.
func (env *assistantEnv) holdAnswer(trunk string) *heldAnswerARI {
	a := &heldAnswerARI{fakeARI: env.ari, trunk: trunk, entered: make(chan struct{}), release: make(chan error, 1)}
	env.eng.ari = a
	return a
}

func (a *heldAnswerARI) AnswerChannel(ctx context.Context, id string) error {
	if id != a.trunk {
		return a.fakeARI.AnswerChannel(ctx, id)
	}
	d, _ := ctx.Deadline()
	a.mu.Lock()
	a.deadline = d
	a.mu.Unlock()
	close(a.entered)
	done := ctx.Done()
	if a.late {
		done = nil
	}
	select {
	case err := <-a.release:
		if err != nil {
			return err
		}
		return a.fakeARI.AnswerChannel(ctx, id)
	case <-done:
		return ctx.Err()
	}
}

// answeredTrunk reports whether ARI answered channel ch.
func (env *assistantEnv) answeredTrunk(ch string) bool {
	env.ari.mu.Lock()
	defer env.ari.mu.Unlock()
	return slicesContains(env.ari.answered, ch)
}

func (a *heldAnswerARI) answerDeadline() time.Time {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.deadline
}

// waitAnswer waits until the engine asks ARI to answer the trunk leg.
func (env *assistantEnv) waitAnswer(a *heldAnswerARI) {
	env.t.Helper()
	select {
	case <-a.entered:
	case <-time.After(3 * time.Second):
		env.t.Fatal("the trunk leg was never answered")
	}
}

// notAnswered checks that call id shows nothing of the assistant while
// ARI answers its trunk leg: still ringing, the phones in want (their
// relation), no assistant part, no assistant.answered push and no
// call.ended with reason assistant.
func (env *assistantEnv) notAnswered(id contract.CallID, want map[contract.DeviceID]contract.DeviceCallState) {
	env.t.Helper()
	if c := env.callFor(string(id)); c == nil || c.State != contract.StateRinging || c.Assistant != nil {
		env.t.Fatalf("call while ARI answers %+v", c)
	}
	for dev, st := range want {
		if v := env.view(dev, id); v.State != contract.StateRinging || v.Device != st || v.Assistant != nil {
			env.t.Fatalf("%s's view while ARI answers %+v", dev, v)
		}
	}
	env.noAssistantPush()
	env.noAssistantEnded()
}

// noAssistantPush checks that no assistant.answered push went out.
func (env *assistantEnv) noAssistantPush() {
	env.t.Helper()
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 0 {
		env.t.Fatalf("%d assistant.answered pushes", n)
	}
}

// noAssistantEnded checks that no call.ended told a phone the assistant
// has the call (a send does, at once: assistant_send.go).
func (env *assistantEnv) noAssistantEnded() {
	env.t.Helper()
	env.eng.PushWait()
	for _, p := range env.pushesOf(contract.PushCallEnded) {
		if p.msg.Reason == contract.PushAssistantAnswered {
			env.t.Fatalf("call.ended with reason assistant %+v", p)
		}
	}
}

// answerRefused checks that a phone's answer while the assistant answers
// the trunk leg loses, changing nothing.
func (env *assistantEnv) answerRefused(dev contract.DeviceID, id contract.CallID) {
	env.t.Helper()
	if _, apiErr := env.eng.AnswerCall(context.Background(), dev, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
		env.t.Fatalf("a phone's answer while the assistant answers: %v", apiErr)
	}
}

// sawAssistantEvent drains events and reports whether one showed the call
// with the assistant.
func sawAssistantEvent(events <-chan SSEEvent) bool {
	saw := false
	for {
		select {
		case ev := <-events:
			saw = saw || strings.Contains(string(ev.Data), `"state":"assistant"`)
		default:
			return saw
		}
	}
}

// TestAssistantTrunkAnswerFails: the assistant reserved the call and asked
// ARI to answer the trunk leg, which fails. Until then nothing showed the
// assistant, and a phone's answer lost to it. The call ends assistant_failed
// from ringing: busy, missed, the iPhone keeps its real decline, the
// Android phone that rang is cleared with call.ended reason
// assistant_failed, and the media channel and session go.
func TestAssistantTrunkAnswerFails(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.withAlertToken()
	a := env.holdAnswer("trunk-af")
	ctx := context.Background()
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
	events, unsub := env.eng.SSE().Subscribe(and)
	defer unsub()

	env.simulateInbound("trunk-af", "+31687654321")
	id := env.callID("trunk-af")
	if _, apiErr := env.eng.DeclineCall(ctx, ios, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	s := env.session()
	env.waitAnswer(a)
	env.notAnswered(id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceDeclined, and: contract.DeviceRinging})
	env.answerRefused(and, id)
	env.notAnswered(id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceDeclined, and: contract.DeviceRinging})

	a.release <- &ari.StatusError{Method: "POST", Path: "/ari/channels/trunk-af/answer", Code: 500}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.failedEarly("trunk-af", id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceDeclined, and: contract.DeviceCleared})
	env.noAssistantPush()
	env.noAssistantEnded()
	ended := env.pushesOf(contract.PushCallEnded)
	if len(ended) != 1 || ended[0].target.DeviceID != and || ended[0].msg.Reason != contract.PushEndReason(contract.EndAssistantFailed) {
		t.Fatalf("call.ended pushes %+v", ended)
	}
	if sawAssistantEvent(events) {
		t.Fatal("a call event showed the assistant")
	}
	if !s.closed.Load() {
		t.Fatal("the session wasn't closed")
	}
	if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); !ok {
		t.Fatal("media channel left up")
	}
	if br := env.bridgeOf("trunk-af"); br != nil {
		t.Fatalf("bridged %v", br)
	}
	logs := env.logText()
	if strings.Contains(logs, "ring_to_answer_ms") || !strings.Contains(logs, `"assistant_step":"answer"`) {
		t.Fatalf("logs:\n%s", logs)
	}
}

// TestAssistantTrunkAnswerDeadline: ARI stalls on the trunk answer. It
// gets only the call's budget, so the call ends assistant_failed (busy)
// at the budget, not after the 8 s ARI timeout, and the phones never saw
// the assistant.
func TestAssistantTrunkAnswerDeadline(t *testing.T) {
	const budget = 700 * time.Millisecond
	env := newAssistantEnv(t, func(c *Config) { c.AssistantLatestAnswer = budget })
	env.withAlertToken()
	a := env.holdAnswer("trunk-dl")
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID

	before := time.Now()
	env.simulateInbound("trunk-dl", "+31687654321")
	after := time.Now()
	id := env.callID("trunk-dl")
	env.waitAnswer(a)
	if d := a.answerDeadline(); d.Before(before.Add(budget)) || d.After(after.Add(budget)) {
		t.Fatalf("trunk answer deadline %v, want %v", d.Sub(before), budget)
	}
	env.notAnswered(id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceRinging, and: contract.DeviceRinging})
	env.answerRefused(ios, id)

	env.waitState(id, contract.StateEnded)
	if took := time.Since(before); took > budget+time.Second {
		t.Fatalf("ended after %v", took)
	}
	env.waitIdle()
	env.failedEarly("trunk-dl", id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceCleared, and: contract.DeviceCleared})
	env.noAssistantPush()
	env.noAssistantEnded()
	if !strings.Contains(env.logText(), `"assistant_step":"too_late"`) {
		t.Fatalf("logs:\n%s", env.logText())
	}
}

// TestAssistantTrunkAnswerConfirmed: while ARI answers, the phones still
// ring and a phone's answer loses; once ARI confirms, the call moves to
// the assistant as before: the phones stop, assistant.answered goes out,
// the trunk is bridged with the media channel and the session runs.
func TestAssistantTrunkAnswerConfirmed(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.withAlertToken()
	a := env.holdAnswer("trunk-ok")
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID

	env.simulateInbound("trunk-ok", "+31687654321")
	id := env.callID("trunk-ok")
	s := env.session()
	env.waitAnswer(a)
	env.notAnswered(id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceRinging, and: contract.DeviceRinging})
	env.answerRefused(and, id)

	a.release <- nil
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	for _, dev := range []contract.DeviceID{ios, and} {
		if v := env.view(dev, id); v.Device != contract.DeviceAssistant || v.Assistant == nil {
			t.Fatalf("%s's view %+v", dev, v)
		}
	}
	if br := env.bridgeOf("trunk-ok"); len(br) != 2 || br[1] != store.AssistantChannelID(id) {
		t.Fatalf("bridge %v", br)
	}
	if p := env.waitPushes(contract.PushAssistantAnswering, 2); len(p) != 2 {
		t.Fatalf("assistant.answered pushes %+v", p)
	}
	if p := env.waitPushes(contract.PushCallEnded, 1); len(p) != 1 || p[0].msg.Reason != contract.PushAssistantAnswered {
		t.Fatalf("call.ended pushes %+v", p)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall, FirstAudioMS: 500}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if h := env.history(id); h.Outcome != contract.OutcomeAssistant || h.EndReason != contract.EndAssistant {
		t.Fatalf("history %+v", h)
	}
	if cause := env.trunkCause("trunk-ok"); cause != contract.CauseNormalClearing {
		t.Fatalf("trunk cause %d", cause)
	}
	if !strings.Contains(env.logText(), "ring_to_answer_ms") {
		t.Fatal("no answer logged")
	}
}

// TestAssistantTrunkAnswerRaces: what happens to the call while ARI
// answers its trunk leg wins over the assistant's answer, which then
// changes nothing; a send rides along with it.
func TestAssistantTrunkAnswerRaces(t *testing.T) {
	ctx := context.Background()

	t.Run("caller hangs up", func(t *testing.T) {
		env := newAssistantEnv(t, nil)
		env.withAlertToken()
		a := env.holdAnswer("trunk-hu")
		env.simulateInbound("trunk-hu", "+31687654321")
		id := env.callID("trunk-hu")
		s := env.session()
		env.waitAnswer(a)
		env.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: "trunk-hu"}})
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		if c := env.callFor(string(id)); c.EndReason != contract.EndCallerCancelled || c.Assistant != nil {
			t.Fatalf("call %+v", c)
		}
		if h := env.history(id); h.Outcome != contract.OutcomeMissed || h.Assistant != nil {
			t.Fatalf("history %+v", h)
		}
		if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); !ok || !s.closed.Load() {
			t.Fatal("media channel or session left")
		}
		env.noAssistantPush()
		env.noAssistantEnded()
	})

	t.Run("every phone declines", func(t *testing.T) {
		env := newAssistantEnv(t, nil)
		env.withAlertToken()
		a := env.holdAnswer("trunk-dc")
		a.late = true
		env.simulateInbound("trunk-dc", "+31687654321")
		id := env.callID("trunk-dc")
		s := env.session()
		env.waitAnswer(a)
		for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
			if _, apiErr := env.eng.DeclineCall(ctx, dev, id); apiErr != nil {
				t.Fatal(apiErr)
			}
		}
		env.waitState(id, contract.StateEnded)
		a.release <- nil // ARI's late success
		env.waitIdle()
		if !env.answeredTrunk("trunk-dc") {
			t.Fatal("ARI's answer never returned")
		}
		if c := env.callFor(string(id)); c.EndReason != contract.EndDeclined || c.Assistant != nil {
			t.Fatalf("call %+v", c)
		}
		if cause := env.trunkCause("trunk-dc"); cause != contract.CauseUserBusy {
			t.Fatalf("trunk cause %d", cause)
		}
		if h := env.history(id); h.Outcome != contract.OutcomeDeclined || h.Assistant != nil {
			t.Fatalf("history %+v", h)
		}
		if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); !ok || !s.closed.Load() {
			t.Fatal("media channel or session left")
		}
		if br := env.bridgeOf("trunk-dc"); br != nil {
			t.Fatalf("bridged %v", br)
		}
		env.noAssistantPush()
		env.noAssistantEnded()
	})

	t.Run("ring timeout", func(t *testing.T) {
		env := newAssistantEnv(t, func(c *Config) { c.RingTimeout = 600 * time.Millisecond })
		env.withAlertToken()
		a := env.holdAnswer("trunk-rt")
		env.simulateInbound("trunk-rt", "+31687654321")
		id := env.callID("trunk-rt")
		env.session()
		env.waitAnswer(a)
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		if c := env.callFor(string(id)); c.EndReason != contract.EndTimeout || c.Assistant != nil {
			t.Fatalf("call %+v", c)
		}
		if cause := env.trunkCause("trunk-rt"); cause != contract.CauseNoAnswer {
			t.Fatalf("trunk cause %d", cause)
		}
		env.noAssistantPush()
		env.noAssistantEnded()
	})

	t.Run("a send rides along, then the answer fails", func(t *testing.T) {
		env := newAssistantEnv(t, nil)
		env.withAlertToken()
		a := env.holdAnswer("trunk-sd")
		ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
		env.simulateInbound("trunk-sd", "+31687654321")
		id := env.callID("trunk-sd")
		env.session()
		env.waitAnswer(a)
		env.send(and, id, "")
		if devs := env.devices(id); devs[ios] != contract.DeviceAssistant || devs[and] != contract.DeviceAssistant {
			t.Fatalf("devices after the send %v", devs)
		}
		a.release <- ari.ErrNotFound
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		env.failedEarly("trunk-sd", id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceCleared, and: contract.DeviceCleared})
		env.noAssistantPush()
		if env.media.count() != 1 {
			t.Fatalf("%d media channels", env.media.count())
		}
	})

	t.Run("a send rides along, then the answer succeeds", func(t *testing.T) {
		env := newAssistantEnv(t, nil)
		a := env.holdAnswer("trunk-so")
		and := env.and.Device.DeviceID
		env.simulateInbound("trunk-so", "+31687654321")
		id := env.callID("trunk-so")
		s := env.session()
		env.waitAnswer(a)
		env.send(and, id, "")
		a.release <- nil
		env.running(s)
		env.waitState(id, contract.StateAssistant)
		if v := env.view(and, id); v.Device != contract.DeviceAssistant || v.Assistant == nil {
			t.Fatalf("view %+v", v)
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
		if env.ast.prepared() != 1 || env.media.count() != 1 {
			t.Fatalf("prepared %d, media %d", env.ast.prepared(), env.media.count())
		}
	})
}

// TestAssistantTrunkAnswerKeepsMediaReadiness: the media gate is armed
// before ARI answers the trunk leg, so a readiness signal that arrives
// while ARI answers is kept for the greeting.
func TestAssistantTrunkAnswerKeepsMediaReadiness(t *testing.T) {
	m := &signallingMobile{}
	env := newAssistantEnv(t, func(cfg *Config) { cfg.Mobile = m })
	a := env.holdAnswer("in")
	offer := m.offer("in", "restricted")
	offer.Channel.ChannelVars[sipCallIDVar] = spamA
	env.eng.HandleARIEvent(context.Background(), offer)
	s := env.session()
	env.waitAnswer(a)
	if !env.eng.MediaReady(voice.MediaDialog(spamA)) {
		t.Fatal("readiness while ARI answers was refused")
	}
	a.release <- nil
	env.running(s)
	select {
	case <-s.audioReady:
	default:
		t.Fatal("speech held after verification")
	}
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: "in"}})
	env.waitIdle()
}

// failingBridgeARI refuses to make a bridge.
type failingBridgeARI struct{ *fakeARI }

func (f *failingBridgeARI) CreateBridge(context.Context, string) (*ari.Bridge, error) {
	return nil, &ari.StatusError{Method: "POST", Path: "/ari/bridges", Code: 500}
}

// TestAssistantBridgeFailsAfterAnswer: ARI answered the trunk leg, so the
// assistant had the call; a bridge that can't be made afterwards ends it
// assistant_failed as a failure after the answer: cause 16, the
// assistant's entry.
func TestAssistantBridgeFailsAfterAnswer(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.withAlertToken()
	env.eng.ari = &failingBridgeARI{fakeARI: env.ari}
	env.simulateInbound("trunk-bf", "+31687654321")
	id := env.callID("trunk-bf")
	env.session()
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if !env.answeredTrunk("trunk-bf") {
		t.Fatal("trunk not answered")
	}
	if cause := env.trunkCause("trunk-bf"); cause != contract.CauseNormalClearing {
		t.Fatalf("trunk cause %d", cause)
	}
	if h := env.history(id); h.EndReason != contract.EndAssistantFailed || h.Outcome != contract.OutcomeAssistant || h.Assistant == nil ||
		h.Assistant.Outcome != contract.AssistantFailed {
		t.Fatalf("history %+v", h)
	}
	if n := len(env.waitPushes(contract.PushAssistantAnswering, 2)); n != 2 {
		t.Fatalf("%d assistant.answered pushes", n)
	}
	if !strings.Contains(env.logText(), `"assistant_step":"bridge"`) {
		t.Fatalf("logs:\n%s", env.logText())
	}
}

// A media hangup has its own three-second timeout. The caller shouldn't
// have to wait for it before the trunk gets busy.
type firstHangupARI struct {
	*heldAnswerARI
	first chan string
	once  sync.Once
}

func (a *firstHangupARI) HangupChannel(ctx context.Context, id string, cause int) error {
	a.once.Do(func() { a.first <- id })
	return a.fakeARI.HangupChannel(ctx, id, cause)
}

func TestAssistantFailedReleasesTrunkFirst(t *testing.T) {
	for _, step := range []string{"media", "answer"} {
		t.Run(step, func(t *testing.T) {
			env := newAssistantEnv(t, nil)
			const trunk = "trunk-first"
			a := &firstHangupARI{heldAnswerARI: env.holdAnswer(trunk), first: make(chan string, 1)}
			env.eng.ari = a
			if step == "media" {
				env.setReceptionist(false, true)
				env.ast.connectErr = ari.ErrNotFound
			}
			env.simulateInbound(trunk, "+31612345678")
			id := env.callID(trunk)
			if step == "media" {
				env.send(env.and.Device.DeviceID, id, "")
			} else {
				env.waitAnswer(a.heldAnswerARI)
				a.release <- ari.ErrNotFound
			}
			if cause := env.trunkCause(trunk); cause != contract.CauseUserBusy {
				t.Fatalf("trunk cause %d, want busy", cause)
			}
			if first := <-a.first; first != trunk {
				t.Error("media cleanup preceded the busy signal")
			}
			waitFor(t, "media cleanup", func() bool {
				_, ok := env.ari.hangupCause(store.AssistantChannelID(id))
				return ok
			})
		})
	}
}
