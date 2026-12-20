package engine

import (
	"bytes"
	"context"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// handOverOf takes the hand-over the engine gave the bridge.
func handOverOf(t *testing.T, s *fakeSession) receptionist.HandOver {
	t.Helper()
	src, ok := s.h.(receptionist.HandOverSource)
	if !ok {
		t.Fatal("the engine's handler gives no hand-overs")
	}
	select {
	case h := <-src.HandOvers():
		return h
	case <-time.After(2 * time.Second):
		t.Fatal("no hand-over for the bridge")
		return receptionist.HandOver{}
	}
}

func handOverResult(t *testing.T, h receptionist.HandOver) bool {
	t.Helper()
	select {
	case ok := <-h.Result:
		return ok
	case <-time.After(3 * time.Second):
		t.Fatal("the hand-over never got its result")
		return false
	}
}

func (env *assistantEnv) answeredLeg(ch string) bool {
	env.ari.mu.Lock()
	defer env.ari.mu.Unlock()
	return slices.Contains(env.ari.answered, ch)
}

// assistantCall brings a call to the assistant and returns it with its
// session.
func (env *assistantEnv) assistantCall(trunk string) (contract.CallID, *fakeSession) {
	env.t.Helper()
	env.simulateInbound(trunk, "+31612345678")
	id := env.callID(trunk)
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	return id, s
}

// TestPickupWinsAndConnects: the first pickup wins (answering, the other
// phone answered_elsewhere), the bridge is told to hand over, the phone's
// leg waits for the hand-over line, then joins the assistant's bridge;
// the assistant leaves and the history says a phone took the call.
func TestPickupWinsAndConnects(t *testing.T) {
	env := newAssistantEnv(t, nil)
	events, unsub := env.eng.SSE().Subscribe(env.and.Device.DeviceID)
	defer unsub()
	id, s := env.assistantCall("trunk-pu")
	s.h.(receptionist.LiveHandler).OnLiveSegment(receptionist.LiveSegment{Index: 0, Speaker: "assistant", StartMS: 700,
		Text: "Goedenavond, u spreekt met de assistent van Alex.", Final: true})

	resp, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if resp.Join == nil || resp.Call.State != contract.StateAnswering || resp.Call.Device != contract.DeviceAnswered ||
		resp.Call.OwnerDeviceID != env.ios.Device.DeviceID || resp.Call.Assistant == nil {
		t.Fatalf("pickup %+v", resp)
	}
	if fe := resp.Call.Validate(); fe != nil || !validJoin(resp.Join.Extension) {
		t.Fatalf("pickup response invalid: %v %+v", fe, resp)
	}
	if v := env.view(env.and.Device.DeviceID, id); v.Device != contract.DeviceAnsweredElsewhere {
		t.Fatalf("other phone %+v", v)
	}
	sawElsewhere := false
	for !sawElsewhere {
		select {
		case ev := <-events:
			sawElsewhere = ev.Type == contract.EventCall && containsJSON(ev.Data, `"device":"answered_elsewhere"`)
		case <-time.After(2 * time.Second):
			t.Fatal("no answered_elsewhere event for the other phone")
		}
	}
	h := handOverOf(t, s)

	// The other phone, then the winner again.
	if _, err := env.eng.PickupCall(context.Background(), env.and.Device.DeviceID, id); err == nil || err.Code != contract.ErrAnsweredElsewhere {
		t.Fatalf("second pickup %v", err)
	}
	again, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil || again.Join == nil || again.Join.Extension != resp.Join.Extension || !again.Join.ExpiresAt.Equal(resp.Join.ExpiresAt) {
		t.Fatalf("repeat %+v %v", again, apiErr)
	}
	if _, err := env.eng.AnswerCall(context.Background(), env.and.Device.DeviceID, id); err == nil {
		t.Fatal("an answer won a picked-up call")
	}

	// The leg arrives before the line was said: it waits.
	env.simulateJoin("dev-pu", env.ios.Device.DeviceID, resp.Join.Extension)
	time.Sleep(200 * time.Millisecond)
	if env.answeredLeg("dev-pu") || env.state(id) != contract.StateAnswering {
		t.Fatal("the phone was connected over the hand-over line")
	}
	h.Said()
	env.waitState(id, contract.StateConnected)
	if !handOverResult(t, h) {
		t.Fatal("the bridge was told the phone didn't connect")
	}
	if br := env.bridgeOf("dev-pu"); len(br) < 2 || br[0] != "trunk-pu" {
		t.Fatalf("phone not in the assistant's bridge: %v", br)
	}
	if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); !ok {
		t.Fatal("the assistant didn't leave")
	}
	v := env.view(env.ios.Device.DeviceID, id)
	if v.AnsweredAt == nil || v.Assistant == nil || v.AnsweredAt.Before(v.Assistant.AnsweredAt) {
		t.Fatalf("connected view %+v", v)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough, Transcript: transcript()}
	env.waitIdle()
	if env.state(id) != contract.StateConnected {
		t.Fatal("the picked-up call ended with the assistant")
	}
	// What was said with the assistant stays readable while the call lasts.
	if lt, err := env.eng.LiveTranscriptFor(env.and.Device.DeviceID, id); err != nil || len(lt.Segments) != 1 {
		t.Fatalf("live transcript after the pickup %+v %v", lt, err)
	}
	if again, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); apiErr != nil || again.Join != nil ||
		again.Call.State != contract.StateConnected {
		t.Fatalf("repeat once connected %+v %v", again, apiErr)
	}
	if _, err := env.eng.HangupCall(context.Background(), env.ios.Device.DeviceID, id); err != nil {
		t.Fatal(err)
	}
	hist := env.history(id)
	if hist.Outcome != contract.OutcomeAnswered || hist.EndReason != contract.EndCompleted || hist.Assistant.Outcome != contract.AssistantPutThrough ||
		hist.AnsweredAt == nil {
		t.Fatalf("history %+v %+v", hist, hist.Assistant)
	}
	if _, err := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("live transcript of an ended call: %v", err)
	}
	env.noPrivateLogs("Goedenavond")
}

// TestPickupLegAfterTheLine: a leg that comes once the line was said is
// connected at once.
func TestPickupLegAfterTheLine(t *testing.T) {
	env := newAssistantEnv(t, nil)
	id, s := env.assistantCall("trunk-pl")
	resp, apiErr := env.eng.PickupCall(context.Background(), env.and.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h := handOverOf(t, s)
	h.Said()
	env.simulateJoin("dev-pl", env.and.Device.DeviceID, resp.Join.Extension)
	if env.state(id) != contract.StateConnected {
		t.Fatalf("state %s right after the join", env.state(id))
	}
	if !handOverResult(t, h) {
		t.Fatal("not connected")
	}
}

// TestPickupJoinFailsBackToAssistant: the phone never joins, or its leg
// goes while waiting for the line: back to the assistant (every phone
// device assistant), the bridge is told, and a phone may pick up again.
func TestPickupJoinFailsBackToAssistant(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.JoinTimeout = 300 * time.Millisecond })
	id, s := env.assistantCall("trunk-pf")
	if _, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	h := handOverOf(t, s)
	if handOverResult(t, h) {
		t.Fatal("connected without a leg")
	}
	if env.state(id) != contract.StateAssistant {
		t.Fatalf("state %s", env.state(id))
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if v := env.view(dev, id); v.Device != contract.DeviceAssistant || v.OwnerDeviceID != "" {
			t.Fatalf("view %+v", v)
		}
	}

	// Again, from the other phone; its leg comes and goes while the line
	// is said.
	resp, apiErr := env.eng.PickupCall(context.Background(), env.and.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h2 := handOverOf(t, s)
	env.simulateJoin("dev-pf", env.and.Device.DeviceID, resp.Join.Extension)
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "dev-pf"}, Cause: 16})
	if handOverResult(t, h2) {
		t.Fatal("connected after the leg went")
	}
	if env.state(id) != contract.StateAssistant {
		t.Fatalf("state %s", env.state(id))
	}
	h2.Said() // late: changes nothing
	time.Sleep(100 * time.Millisecond)
	if env.answeredLeg("dev-pf") || env.state(id) != contract.StateAssistant {
		t.Fatal("a gone leg was connected")
	}

	// A third pickup connects.
	resp, apiErr = env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h3 := handOverOf(t, s)
	h3.Said()
	env.simulateJoin("dev-pf3", env.ios.Device.DeviceID, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	if !handOverResult(t, h3) {
		t.Fatal("not connected")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	env.waitIdle()
}

// TestPickupRaces: two phones at once get one winner; a pickup never
// takes the screened ring and an answer never takes a call the assistant
// has; other states and errors.
func TestPickupRaces(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	id, s := env.assistantCall("trunk-pr")

	if _, err := env.eng.AnswerCall(context.Background(), env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrInvalidCallState {
		t.Fatalf("answer while the assistant talks: %v", err)
	}
	var wg sync.WaitGroup
	errs := make([]*APIError, 2)
	for i, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, errs[i] = env.eng.PickupCall(context.Background(), dev, id)
		}()
	}
	wg.Wait()
	won := 0
	for _, err := range errs {
		switch {
		case err == nil:
			won++
		case err.Code != contract.ErrAnsweredElsewhere:
			t.Fatalf("loser got %v", err)
		}
	}
	if won != 1 {
		t.Fatalf("%d winners", won)
	}
	h := handOverOf(t, s)
	// The assistant's own put_through, a moment after the pickup won: no
	// ring, no screening.
	if s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Dringend"}) {
		t.Fatal("put through during a pickup")
	}
	if env.state(id) != contract.StateAnswering || len(env.pushesOf(contract.PushCallIncoming)) != 2 {
		t.Fatalf("state %s, %d incoming pushes", env.state(id), len(env.pushesOf(contract.PushCallIncoming)))
	}
	// The leg never comes.
	if handOverResult(t, h) {
		t.Fatal("connected")
	}
	env.waitState(id, contract.StateAssistant)

	// The screened ring: phones answer it, a pickup is refused.
	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Dringend"}) }()
	env.waitState(id, contract.StateScreening)
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrInvalidCallState {
		t.Fatalf("pickup during the screened ring: %v", err)
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, err := env.eng.DeclineCall(context.Background(), dev, id); err != nil {
			t.Fatal(err)
		}
	}
	if <-done {
		t.Fatal("answered")
	}

	// ARI down: 503, nothing changes.
	env.eng.OnARIDisconnect()
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrServiceUnavailable {
		t.Fatalf("pickup without ARI: %v", err)
	}
	env.eng.mu.Lock()
	env.eng.ariConnected = true
	env.eng.mu.Unlock()
	if env.state(id) != contract.StateAssistant {
		t.Fatalf("state %s", env.state(id))
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrCallEnded {
		t.Fatalf("pickup of an ended call: %v", err)
	}
}

// TestPickupRefusals: calls without the assistant, before it answered,
// unknown or invisible ones.
func TestPickupRefusals(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.AssistantAnswerAfter = 2 * time.Second })
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, "not-a-call"); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("bad id: %v", err)
	}
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, contract.NewCallID()); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("unknown call: %v", err)
	}
	// Ringing: answer it instead.
	env.simulateInbound("trunk-rf", "+31612345678")
	id := env.callID("trunk-rf")
	if _, err := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrInvalidCallState {
		t.Fatalf("pickup while ringing: %v", err)
	}
	// A call a phone answered: no assistant.
	resp, apiErr := env.eng.AnswerCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.simulateJoin("dev-rf", env.ios.Device.DeviceID, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	env.waitIdle()
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, err := env.eng.PickupCall(context.Background(), dev, id); err == nil || err.Code != contract.ErrInvalidCallState {
			t.Fatalf("pickup of a phone's call: %v", err)
		}
		if _, err := env.eng.LiveTranscriptFor(dev, id); err == nil || err.Code != contract.ErrNotFound {
			t.Fatalf("live transcript of a phone's call: %v", err)
		}
	}
	// A phone that can't see the call.
	late := env.enrollDevice("Late phone", contract.PlatformAndroid)
	if _, err := env.eng.PickupCall(context.Background(), late.Device.DeviceID, id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("pickup by a phone that can't see the call: %v", err)
	}
}

// TestPickupCallerHangsUp: the caller leaves while the phone joins: the
// call ends caller_cancelled, the bridge is told, and the history keeps
// the assistant's part.
func TestPickupCallerHangsUp(t *testing.T) {
	env := newAssistantEnv(t, nil)
	id, s := env.assistantCall("trunk-pc2")
	s.h.OnMessage(message())
	resp, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h := handOverOf(t, s)
	env.simulateJoin("dev-pc2", env.ios.Device.DeviceID, resp.Join.Extension)
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-pc2"}, Cause: 16})
	env.waitState(id, contract.StateEnded)
	if handOverResult(t, h) {
		t.Fatal("connected after the caller left")
	}
	h.Said()
	env.waitIdle()
	if env.answeredLeg("dev-pc2") {
		t.Fatal("the phone was connected to nobody")
	}
	if _, ok := env.ari.hangupCause("dev-pc2"); !ok {
		t.Fatal("the phone's leg was left up")
	}
	hist := env.history(id)
	if hist.EndReason != contract.EndCallerCancelled || hist.Assistant == nil || hist.Assistant.Outcome != contract.AssistantMessageTaken ||
		hist.AnsweredAt != nil {
		t.Fatalf("history %+v %+v", hist, hist.Assistant)
	}
}

// TestPickupRestart: the service stops while a phone joins or after a
// picked-up call is connected: on Pixel no call is adopted across restart;
// both end with service_restart.
func TestPickupRestart(t *testing.T) {
	env := newAssistantEnv(t, nil)
	id, s := env.assistantCall("trunk-rs")
	if _, apiErr := env.eng.PickupCall(context.Background(), env.ios.Device.DeviceID, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s)
	env.eng.Close()
	if c := env.callFor(string(id)); c == nil || c.EndReason != contract.EndServiceRestart {
		t.Fatalf("after close %+v", c)
	}

	env2 := newAssistantEnv(t, nil)
	id2, s2 := env2.assistantCall("trunk-rs2")
	s2.h.(receptionist.LiveHandler).OnLiveSegment(receptionist.LiveSegment{Index: 0, Speaker: "remote", StartMS: 900, Text: "Hallo?", Final: true})
	resp, apiErr := env2.eng.PickupCall(context.Background(), env2.ios.Device.DeviceID, id2)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s2).Said()
	env2.simulateJoin("dev-rs2", env2.ios.Device.DeviceID, resp.Join.Extension)
	env2.waitState(id2, contract.StateConnected)
	s2.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	env2.waitIdle()
	env2.eng.Close()

	fs, st, err := store.Open(env2.dir + "/state")
	if err != nil {
		t.Fatal(err)
	}
	eng3 := New(Config{Mobile: &mobileFixture{}, Logger: env2.eng.log}, fs, st, env2.ari, nil, nil)
	defer eng3.Close()
	eng3.OnARIConnect(context.Background())
	if c := eng3.state.Calls[id2]; c == nil || c.State != contract.StateEnded || c.EndReason != contract.EndServiceRestart {
		t.Fatalf("expected service_restart after restart: %+v", c)
	}
}

func containsJSON(data []byte, s string) bool { return bytes.Contains(data, []byte(s)) }

func validJoin(ext string) bool { _, ok := contract.ParseJoinExtension(ext); return ok }

// staleAnswerARI holds ARI's answer of one leg until released, then fails
// it as Asterisk does for a channel that is gone.
type staleAnswerARI struct {
	*fakeARI
	leg     string
	entered chan struct{}
	release chan struct{}
}

func (a *staleAnswerARI) AnswerChannel(ctx context.Context, id string) error {
	if id != a.leg {
		return a.fakeARI.AnswerChannel(ctx, id)
	}
	close(a.entered)
	select {
	case <-a.release:
	case <-ctx.Done():
	}
	return ari.ErrNotFound
}

// TestPickupStaleLegFailsAlone: the first phone's leg goes while ARI
// answers it; the call goes back to the assistant and the other phone
// picks it up. The old answer's late failure changes nothing for the new
// pickup: its leg stays up, its hand-over waits, and it connects.
func TestPickupStaleLegFailsAlone(t *testing.T) {
	env := newAssistantEnv(t, nil)
	ar := &staleAnswerARI{fakeARI: env.ari, leg: "dev-old", entered: make(chan struct{}), release: make(chan struct{})}
	env.eng.ari = ar
	ctx := context.Background()
	id, s := env.assistantCall("trunk-st")
	first, second := env.and.Device.DeviceID, env.ios.Device.DeviceID
	resp, apiErr := env.eng.PickupCall(ctx, first, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h1 := handOverOf(t, s)
	env.simulateJoin("dev-old", first, resp.Join.Extension)
	h1.Said()
	select {
	case <-ar.entered:
	case <-time.After(2 * time.Second):
		t.Fatal("the old leg was never answered")
	}
	env.eng.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "dev-old"}, Cause: 16})
	if handOverResult(t, h1) {
		t.Fatal("connected after the leg went")
	}

	resp, apiErr = env.eng.PickupCall(ctx, second, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h2 := handOverOf(t, s)
	env.simulateJoin("dev-new", second, resp.Join.Extension)
	close(ar.release) // the old answer fails now
	waitFor(t, "the old leg's hangup", func() bool { _, ok := env.ari.hangupCause("dev-old"); return ok })
	if v := env.view(second, id); v.State != contract.StateAnswering || v.Device != contract.DeviceAnswered {
		t.Fatalf("the new pickup after the old failure %+v", v)
	}
	if _, hung := env.ari.hangupCause("dev-new"); hung {
		t.Fatal("the old failure hung up the new leg")
	}
	select {
	case ok := <-h2.Result:
		t.Fatalf("the new hand-over got %v from the old failure", ok)
	default:
	}
	h2.Said()
	env.waitState(id, contract.StateConnected)
	if !handOverResult(t, h2) {
		t.Fatal("not connected")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	env.waitIdle()
}

// TestOwnerHangupBeforeJoinBackToAssistant: the phone that picked the call
// up, or answered the screened ring, hangs up before its leg is connected
// (the apps do when their SIP join fails): the call goes back to the
// assistant as after a failed join, the caller stays, and a phone may
// pick it up again.
func TestOwnerHangupBeforeJoinBackToAssistant(t *testing.T) {
	ctx := context.Background()
	for _, screened := range []bool{false, true} {
		env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
		id, s := env.assistantCall("trunk-oh")
		dev := env.and.Device.DeviceID
		var h receptionist.HandOver
		done := make(chan bool, 1)
		if screened {
			go func() { done <- s.h.PutThrough(ctx, receptionist.Screening{Reason: "Lekkage"}) }()
			env.waitState(id, contract.StateScreening)
			if _, apiErr := env.eng.AnswerCall(ctx, dev, id); apiErr != nil {
				t.Fatal(apiErr)
			}
		} else {
			if _, apiErr := env.eng.PickupCall(ctx, dev, id); apiErr != nil {
				t.Fatal(apiErr)
			}
			h = handOverOf(t, s)
		}
		resp, apiErr := env.eng.HangupCall(ctx, dev, id)
		if apiErr != nil || resp.Call.State != contract.StateAssistant || resp.Call.Device != contract.DeviceAssistant ||
			resp.Call.OwnerDeviceID != "" || resp.Call.EndReason != "" {
			t.Fatalf("screened %v: hangup %+v %v", screened, resp, apiErr)
		}
		if screened {
			if <-done {
				t.Fatal("PutThrough said connected")
			}
		} else if handOverResult(t, h) {
			t.Fatal("the hand-over said connected")
		}
		if _, hung := env.ari.hangupCause("trunk-oh"); hung {
			t.Fatal("the caller was hung up")
		}
		for _, d := range []contract.DeviceID{env.ios.Device.DeviceID, dev} {
			if v := env.view(d, id); v.Device != contract.DeviceAssistant {
				t.Fatalf("view %+v", v)
			}
		}
		if _, apiErr := env.eng.PickupCall(ctx, env.ios.Device.DeviceID, id); apiErr != nil {
			t.Fatalf("pickup again: %v", apiErr)
		}
		handOverOf(t, s)
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
		env.waitIdle()
	}
}

// TestPickupRefusedOnceTheAssistantFails: while the caller hears the
// congestion tone after OpenAI stopped working, no phone can pick the
// call up (it ends anyway); the call ends assistant_failed.
func TestPickupRefusedOnceTheAssistantFails(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.AssistantFailTone = 500 * time.Millisecond })
	id, s := env.assistantCall("trunk-ft")
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndAIFailed, Result: receptionist.ResultFailed}
	waitFor(t, "the congestion tone", func() bool {
		env.media.mu.Lock()
		defer env.media.mu.Unlock()
		return env.media.played["trunk-ft"] != ""
	})
	if resp, apiErr := env.eng.PickupCall(context.Background(), env.and.Device.DeviceID, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
		t.Fatalf("pickup during the tone %+v %v", resp, apiErr)
	}
	env.waitState(id, contract.StateEnded)
	if v := env.view(env.and.Device.DeviceID, id); v.EndReason != contract.EndAssistantFailed {
		t.Fatalf("ended %+v", v)
	}
	env.waitIdle()
}

// TestPickupRepeatWhileTheLineIsSaid: the phone's leg came and waits for
// the hand-over line; the winner picking up again still gets the same join
// (the call is answering), and none once connected.
func TestPickupRepeatWhileTheLineIsSaid(t *testing.T) {
	env := newAssistantEnv(t, nil)
	ctx := context.Background()
	id, s := env.assistantCall("trunk-rp")
	dev := env.and.Device.DeviceID
	resp, apiErr := env.eng.PickupCall(ctx, dev, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	h := handOverOf(t, s)
	env.simulateJoin("dev-rp", dev, resp.Join.Extension)
	again, apiErr := env.eng.PickupCall(ctx, dev, id)
	if apiErr != nil || again.Call.State != contract.StateAnswering || again.Join == nil ||
		again.Join.Extension != resp.Join.Extension || !again.Join.ExpiresAt.Equal(resp.Join.ExpiresAt) {
		t.Fatalf("repeat while the line is said %+v %v", again, apiErr)
	}
	h.Said()
	env.waitState(id, contract.StateConnected)
	if again, apiErr = env.eng.PickupCall(ctx, dev, id); apiErr != nil || again.Join != nil {
		t.Fatalf("repeat once connected %+v %v", again, apiErr)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	env.waitIdle()
}

// TestPickupPixelRestartEndsTheCall: on the Link Gateway (Pixel) route no
// call is adopted after a restart, a picked-up connected one included:
// it ends service_restart (call-service-api.md 9).
func TestPickupPixelRestartEndsTheCall(t *testing.T) {
	m := &mobileFixture{}
	env := newAssistantEnv(t, func(c *Config) { c.Mobile = m })
	offer := m.offer("trunk-px", "restricted")
	env.ari.mu.Lock()
	env.ari.channels["trunk-px"] = *offer.Channel
	env.ari.mu.Unlock()
	ctx := context.Background()
	env.eng.HandleARIEvent(ctx, offer)
	id := env.callID("trunk-px")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	dev := env.and.Device.DeviceID
	resp, apiErr := env.eng.PickupCall(ctx, dev, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s).Said()
	env.simulateJoin("dev-px", dev, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	env.waitIdle()

	e := restartPixel(t, env.testHarness, env.ari)
	e.OnARIConnect(ctx)
	if v, apiErr := e.GetCall(dev, id); apiErr != nil || v.State != contract.StateEnded || v.EndReason != contract.EndServiceRestart {
		t.Fatalf("after the restart %+v %v", v, apiErr)
	}
}

// TestPhonesEnrolledOrEnabledLaterFollowTheAssistant: a phone enrolled
// while the assistant has a call, and one enabled again then, see it like
// every enabled phone: device assistant, a call event, the live transcript
// and pickup; once a phone picked it up, answered_elsewhere.
func TestPhonesEnrolledOrEnabledLaterFollowTheAssistant(t *testing.T) {
	env := newAssistantEnv(t, nil)
	ctx := context.Background()
	back := env.enrollDevice("Back", contract.PlatformAndroid).Device.DeviceID
	off, on := false, true
	if _, apiErr := env.eng.AdminUpdateDevice(ctx, back, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}
	id, s := env.assistantCall("trunk-le")
	late := env.enrollDevice("Late", contract.PlatformAndroid).Device.DeviceID
	stream, unsub := env.eng.SSE().Subscribe(back)
	defer unsub()
	if _, apiErr := env.eng.AdminUpdateDevice(ctx, back, contract.AdminUpdateDeviceRequest{Enabled: &on}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if v := nextCallView(t, stream, id); v.Device != contract.DeviceAssistant || v.State != contract.StateAssistant {
		t.Fatalf("call event to the phone enabled again %+v", v)
	}
	for _, d := range []contract.DeviceID{late, back} {
		if v := env.view(d, id); v.Device != contract.DeviceAssistant {
			t.Fatalf("view %+v", v)
		}
		if _, apiErr := env.eng.LiveTranscriptFor(d, id); apiErr != nil {
			t.Fatalf("live transcript: %v", apiErr)
		}
	}
	if _, apiErr := env.eng.PickupCall(ctx, late, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s)
	for _, d := range []contract.DeviceID{back, env.and.Device.DeviceID} {
		if v := env.view(d, id); v.Device != contract.DeviceAnsweredElsewhere {
			t.Fatalf("view after the pickup %+v", v)
		}
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
}
