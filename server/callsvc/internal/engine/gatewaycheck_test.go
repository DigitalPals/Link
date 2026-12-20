package engine

import (
	"context"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

// gatewayCheckChannel waits for the test call's originate and returns it.
func gatewayCheckChannel(t *testing.T, h *testHarness, n int) ari.OriginateParams {
	t.Helper()
	for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline); time.Sleep(time.Millisecond) {
		h.ari.mu.Lock()
		var found []ari.OriginateParams
		for _, p := range h.ari.originated {
			if strings.HasPrefix(p.ChannelID, gatewayCheckPrefix) {
				found = append(found, p)
			}
		}
		h.ari.mu.Unlock()
		if len(found) >= n {
			return found[n-1]
		}
	}
	t.Fatal("no test call")
	return ari.OriginateParams{}
}

// Link's test call through the Pixel: it dials the voicemail on the Pixel's
// account, holds the line meanwhile, hangs up after the answer and leaves
// no call behind. No answer and a busy line end it as such.
func TestGatewayTestCall(t *testing.T) {
	h, m, d := mobileHarness(t)
	e := h.eng
	e.gwCheckT = gatewayCheckTiming{answer: 2 * time.Second, hold: 20 * time.Millisecond, grace: time.Second}
	ctx := context.Background()
	if e.LineBusy() {
		t.Fatal("busy at rest")
	}
	run, ok := e.TestCall()
	if !ok || !e.LineBusy() {
		t.Fatal("test call refused")
	}
	if _, again := e.TestCall(); again {
		t.Fatal("two test calls")
	}
	if _, apiErr := e.PlaceCall(ctx, d, "3f0b6c1e-8a2d-4e5f-9a7b-1c2d3e4f5a6b", contract.PlaceCallRequest{To: "+31612345678"}); apiErr == nil || apiErr.Code != contract.ErrLineBusy {
		t.Fatalf("a call during the test call: %+v", apiErr)
	}
	done := make(chan gateway.TestCallResult, 1)
	go func() { done <- run(ctx) }()
	p := gatewayCheckChannel(t, h, 1)
	if p.Endpoint != "PJSIP/1233@"+m.Account() || p.App != contract.StasisApp || p.AppArgs != "gwcheck" || p.Timeout != 2 || p.CallerID != "" {
		t.Fatalf("originate %+v", p)
	}
	e.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Args: []string{"gwcheck"}, Channel: &ari.Channel{ID: p.ChannelID}})
	res := <-done
	if res.Outcome != contract.GatewayOutcomeAnswered || res.AnswerMs < 0 || e.LineBusy() {
		t.Fatalf("%+v", res)
	}
	h.ari.mu.Lock()
	_, hungUp := h.ari.hangups[p.ChannelID]
	h.ari.mu.Unlock()
	if !hungUp {
		t.Fatal("test call left up")
	}
	if calls := e.ActiveCallsFor(d); len(calls) != 0 {
		t.Fatal("test call became a call")
	}
	// A late event for it changes nothing; a stale StasisStart is hung up.
	e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: p.ChannelID}, Cause: 16})

	// No answer.
	run, _ = e.TestCall()
	go func() { done <- run(ctx) }()
	p = gatewayCheckChannel(t, h, 2)
	e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: p.ChannelID}, Cause: contract.CauseNoAnswer})
	if res := <-done; res.Outcome != contract.GatewayOutcomeNoAnswer {
		t.Fatalf("%+v", res)
	}
	// Failed, and a context that's done before it starts dials nothing.
	run, _ = e.TestCall()
	go func() { done <- run(ctx) }()
	p = gatewayCheckChannel(t, h, 3)
	e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: p.ChannelID}, Cause: 34})
	if res := <-done; res.Outcome != contract.GatewayOutcomeFailed {
		t.Fatalf("%+v", res)
	}
	run, _ = e.TestCall()
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if res := run(cancelled); res.Outcome != contract.GatewayOutcomeFailed || e.LineBusy() {
		t.Fatalf("%+v", res)
	}
	h.ari.mu.Lock()
	n := len(h.ari.originated)
	h.ari.mu.Unlock()
	if n != 3 {
		t.Fatalf("%d originates", n)
	}
	// The Pixel can't take calls: refused.
	m.stale.Store(true)
	if _, ok := e.TestCall(); ok {
		t.Fatal("test call without the Pixel")
	}
	var heard []contract.GatewayCommand
	e.OnGatewayCommand(func(v contract.GatewayCommand) { heard = append(heard, v) })
	e.GatewayCommandFinished(contract.GatewayCommand{Kind: contract.GatewayCommandRestart, State: contract.GatewayCommandDone})
	if len(heard) != 1 {
		t.Fatal("hook")
	}
	e.OnGatewayCommand(nil)
	e.GatewayCommandFinished(contract.GatewayCommand{})
}

// TestTestTextTakesTheTextSlot: Link's test text through the Gateway takes
// the one-text-at-a-time slot. It is refused while a phone's text is being
// sent; while it holds the slot a phone's text waits, and gives up cleanly
// (503 sms_unavailable, nothing recorded) when its request ends first.
func TestTestTextTakesTheTextSlot(t *testing.T) {
	p := &attemptFixture{}
	e, _, _, _, _, _ := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	release, ok := e.TestText()
	if !ok {
		t.Fatal("a free slot refused the test text")
	}
	if _, again := e.TestText(); again {
		t.Fatal("two test texts at once")
	}
	sends := 0
	p.submit = func(id, _, _ string) (sms.SendResult, error) {
		sends++
		return sms.SendResult{ProviderID: id}, nil
	}
	p.lookup = func(string) (sms.AttemptState, error) { return sms.AttemptUncertain, nil }
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	req := contract.SendSMSRequest{To: "0612345678", Body: "Hello"}
	if _, _, apiErr := e.SendSMS(ctx, dev, string(contract.NewCallID()), req); apiErr == nil || apiErr.Code != contract.ErrSMSUnavailable {
		t.Fatalf("a text beside the test text: %v", apiErr)
	}
	e.mu.Lock()
	recorded := len(e.state.SMS)
	e.mu.Unlock()
	if sends != 0 || recorded != 0 {
		t.Fatalf("a text that waited was sent %d times, %d recorded", sends, recorded)
	}
	// Once the test text's send has an answer, a phone's text goes.
	done := make(chan *APIError, 1)
	go func() {
		_, _, apiErr := e.SendSMS(context.Background(), dev, string(contract.NewCallID()), req)
		done <- apiErr
	}()
	time.Sleep(20 * time.Millisecond)
	release()
	release() // Twice is harmless.
	if apiErr := <-done; apiErr != nil || sends != 1 {
		t.Fatalf("after the test text: %v, %d sends", apiErr, sends)
	}
	// A phone's text in flight refuses the test text.
	e.mu.Lock()
	e.state.Sending = &store.SMSAttempt{Record: &store.SMSRecord{}}
	e.mu.Unlock()
	if _, ok := e.TestText(); ok {
		t.Fatal("a test text beside a phone's text")
	}
	e.mu.Lock()
	e.state.Sending = nil
	e.mu.Unlock()
	if release, ok := e.TestText(); !ok {
		t.Fatal("the slot stayed taken")
	} else {
		release()
	}
}
