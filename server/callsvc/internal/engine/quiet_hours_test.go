package engine

import (
	"context"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// TestInboundDuringQuietHours: while quiet hours apply an incoming call ends
// at once as busy (cause 17) with history missed / quiet_hours; no phone is
// offered it, rung, pushed or sent an event. Outside them, and with quiet
// hours off, calls ring as before; a call already ringing is not ended by
// turning quiet hours on; outgoing calls still work.
func TestInboundDuringQuietHours(t *testing.T) {
	// 21:59:30 CET: half a minute before the schedule starts.
	clock := &fakeClock{t: time.Date(2026, 12, 14, 20, 59, 30, 0, time.UTC)}
	var timingMu sync.Mutex
	var timings []gateway.LinkCallTiming
	env := newLineEnv(t, t.TempDir(), nil, clock, func(c *Config) {
		c.RingTimeout = time.Hour
		c.OnCallTiming = func(ct gateway.LinkCallTiming) {
			timingMu.Lock()
			timings = append(timings, ct)
			timingMu.Unlock()
		}
	})
	iosAlert, iosOld, android := env.enrollPhones(t)
	e := env.eng
	ctx := context.Background()
	if _, apiErr := e.PatchSettings(android, settingsPatch(0, "scheduled", "22:00", "07:00")); apiErr != nil {
		t.Fatal(apiErr)
	}
	e.PushWait()
	streams := subscribeAll(t, e, iosAlert, iosOld, android)
	pushesBefore := len(env.fcm.Sent()) + len(env.apns.Sent())

	endCall := func(trunkID string) {
		t.Helper()
		e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunkID}, Cause: 16})
		e.PushWait()
		for _, ch := range streams {
			drain(ch)
		}
		pushesBefore = len(env.fcm.Sent()) + len(env.apns.Sent())
	}
	expectRings := func(step, trunkID string) contract.CallID {
		t.Helper()
		if c, ok := env.ari.hangupCause(trunkID); ok || !env.ringed(trunkID) {
			t.Fatalf("%s: hung up %v (cause %d), rung %v", step, ok, c, env.ringed(trunkID))
		}
		active := e.ActiveCallsFor(android)
		if len(active) != 1 || active[0].State != contract.StateRinging {
			t.Fatalf("%s: active calls %+v", step, active)
		}
		if len(env.fcm.Sent())+len(env.apns.Sent()) <= pushesBefore {
			t.Fatalf("%s: nobody pushed", step)
		}
		return active[0].CallID
	}
	expectQuiet := func(step, trunkID string) {
		t.Helper()
		if c, ok := env.ari.hangupCause(trunkID); !ok || c != 17 {
			t.Fatalf("%s: hangup cause %d (%v), want 17", step, c, ok)
		}
		if env.ringed(trunkID) {
			t.Fatalf("%s: the trunk was rung", step)
		}
		for _, d := range []contract.DeviceID{iosAlert, iosOld, android} {
			if active := e.ActiveCallsFor(d); len(active) != 0 {
				t.Fatalf("%s: %s offered %+v", step, d, active)
			}
		}
		if n := len(env.fcm.Sent()) + len(env.apns.Sent()); n != pushesBefore {
			t.Fatalf("%s: %d pushes sent", step, n-pushesBefore)
		}
		for id, ch := range streams {
			select {
			case ev := <-ch:
				t.Fatalf("%s: %s got a %s event %s", step, id, ev.Type, ev.Data)
			default:
			}
		}
		hist := e.ListHistory(android, contract.HistoryQuery{Limit: 1})
		if len(hist.Entries) != 1 {
			t.Fatalf("%s: no history entry", step)
		}
		h := hist.Entries[0]
		if h.Outcome != contract.OutcomeMissed || h.EndReason != contract.EndQuietHours || h.Device != "" || h.HandledBy != nil ||
			h.Direction != contract.DirectionInbound || h.Remote.Number != "+31612345678" {
			t.Fatalf("%s: history %+v", step, h)
		}
		if fe := h.Validate(); fe != nil {
			t.Fatalf("%s: history invalid: %v", step, fe)
		}
		v, apiErr := e.GetCall(android, h.CallID)
		if apiErr == nil {
			t.Fatalf("%s: the phone may see the call: %+v", step, v)
		}
		timingMu.Lock()
		last := timings[len(timings)-1]
		timingMu.Unlock()
		if last.EndReason != string(contract.EndQuietHours) || last.Direction != voice.CallDirIn {
			t.Fatalf("%s: timing %+v", step, last)
		}
	}

	// 21:59:30: outside the window, the call rings.
	expectRings("before the start", func() string { env.inbound("trunk-1"); return "trunk-1" }())
	endCall("trunk-1")

	// 22:00:00 exactly: the start counts.
	clock.Add(30 * time.Second)
	if s := e.Settings(); !s.QuietHours.Active || !s.QuietHours.ChangesAt.Equal(time.Date(2026, 12, 15, 6, 0, 0, 0, time.UTC)) {
		t.Fatalf("at 22:00: %+v", s.QuietHours)
	}
	env.inbound("trunk-2")
	expectQuiet("at the start", "trunk-2")
	if logs := env.logs.String(); !strings.Contains(logs, "inbound call ended (quiet hours)") || strings.Contains(logs, "+31612345678") {
		t.Fatalf("logs:\n%s", logs)
	}

	// Outgoing calls are not affected.
	placed, apiErr := e.PlaceCall(ctx, android, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if apiErr != nil || placed.Call.State != contract.StatePending {
		t.Fatalf("outgoing during quiet hours: %+v %v", placed, apiErr)
	}
	if _, apiErr := e.HangupCall(ctx, android, placed.Call.CallID); apiErr != nil {
		t.Fatal(apiErr)
	}
	e.PushWait()
	for _, ch := range streams {
		drain(ch)
	}

	// 06:59:59 the next morning: still quiet. 07:00: the end doesn't count.
	clock.Add(time.Date(2026, 12, 15, 5, 59, 59, 0, time.UTC).Sub(clock.Now()))
	env.inbound("trunk-3")
	expectQuiet("a second before the end", "trunk-3")
	clock.Add(time.Second)
	expectRings("at the end", func() string { env.inbound("trunk-4"); return "trunk-4" }())

	// Turning quiet hours on doesn't end the call that is ringing.
	if _, apiErr := e.PatchSettings(iosAlert, settingsPatch(1, "on", "", "")); apiErr != nil {
		t.Fatal(apiErr)
	}
	if active := e.ActiveCallsFor(android); len(active) != 1 || active[0].State != contract.StateRinging {
		t.Fatalf("ringing call after turning on: %+v", active)
	}
	if _, ok := env.ari.hangupCause("trunk-4"); ok {
		t.Fatal("the ringing call was hung up")
	}
	endCall("trunk-4")
	clock.Add(time.Second) // a later second than trunk-4, so it heads the history
	env.inbound("trunk-5")
	expectQuiet("on", "trunk-5")

	// Off: calls ring again.
	if _, apiErr := e.PatchSettings(iosAlert, settingsPatch(2, "off", "", "")); apiErr != nil {
		t.Fatal(apiErr)
	}
	e.PushWait()
	for _, ch := range streams {
		drain(ch)
	}
	pushesBefore = len(env.fcm.Sent()) + len(env.apns.Sent())
	expectRings("off", func() string { env.inbound("trunk-6"); return "trunk-6" }())
}

// TestPixelInboundDuringQuietHours: through the Link Gateway the call ends
// the same way, cause 17, so the Gateway rejects the cellular call as busy.
func TestPixelInboundDuringQuietHours(t *testing.T) {
	h, m, dev := mobileHarness(t)
	if _, apiErr := h.eng.PatchSettings(dev, settingsPatch(0, "on", "", "")); apiErr != nil {
		t.Fatal(apiErr)
	}
	h.eng.PushWait()
	before := len(h.fcm.Sent())
	h.eng.HandleARIEvent(context.Background(), m.offer("pixel-in-quiet", "restricted"))
	h.eng.PushWait()
	if c, ok := h.ari.hangupCause("pixel-in-quiet"); !ok || c != contract.CauseUserBusy {
		t.Fatalf("hangup cause %d (%v), want 17", c, ok)
	}
	if len(h.fcm.Sent()) != before || len(h.eng.ActiveCallsFor(dev)) != 0 {
		t.Fatalf("the phone was offered the call: %d pushes", len(h.fcm.Sent())-before)
	}
	hist := h.eng.ListHistory(dev, contract.HistoryQuery{Limit: 1})
	if len(hist.Entries) != 1 || hist.Entries[0].EndReason != contract.EndQuietHours || hist.Entries[0].Outcome != contract.OutcomeMissed {
		t.Fatalf("history %+v", hist.Entries)
	}
}

// failFirstHangup fails the first hang-up of one channel, as if Asterisk
// didn't answer.
type failFirstHangup struct {
	*fakeARI
	id     string
	failed atomic.Bool
}

func (a *failFirstHangup) HangupChannel(ctx context.Context, id string, cause int) error {
	if id == a.id && a.failed.CompareAndSwap(false, true) {
		return context.DeadlineExceeded
	}
	return a.fakeARI.HangupChannel(ctx, id, cause)
}

// TestPixelQuietHoursHangupRetried: when the hang-up of a call ended at
// once doesn't reach Asterisk, it is tried again, so the Pixel doesn't keep
// ringing until Odido gives up.
func TestPixelQuietHoursHangupRetried(t *testing.T) {
	h, m, dev := mobileHarness(t)
	ctx := context.Background()
	if _, apiErr := h.eng.PatchSettings(dev, settingsPatch(0, "on", "", "")); apiErr != nil {
		t.Fatal(apiErr)
	}
	a := &failFirstHangup{fakeARI: h.ari, id: "pixel-in-quiet"}
	h.eng = restartPixel(t, h, a)
	h.eng.OnARIConnect(ctx)
	h.eng.HandleARIEvent(ctx, m.offer("pixel-in-quiet", "restricted"))
	if !a.failed.Load() {
		t.Fatal("the call wasn't hung up")
	}
	if _, ok := a.hangupCause("pixel-in-quiet"); ok {
		t.Fatal("the failed hang-up counted")
	}
	h.eng.checkMobile(ctx)
	if c, ok := a.hangupCause("pixel-in-quiet"); !ok || c != contract.CauseUserBusy {
		t.Fatalf("hangup cause %d (%v) after the retry, want 17", c, ok)
	}
}

// slowHangup holds the hang-ups of one channel until release is closed, as
// an Asterisk that takes its time (up to the 8 s ARI timeout), then fails
// them while fail is set.
type slowHangup struct {
	*fakeARI
	id      string
	fail    atomic.Bool
	once    sync.Once
	started chan struct{}
	release chan struct{}
}

func (a *slowHangup) HangupChannel(ctx context.Context, id string, cause int) error {
	if id == a.id {
		a.once.Do(func() { close(a.started) })
		<-a.release
		if a.fail.Load() {
			return context.DeadlineExceeded
		}
	}
	return a.fakeARI.HangupChannel(ctx, id, cause)
}

// TestPixelRefusedCallHoldsLine: on the Gateway route a call ended at once
// (here quiet hours) keeps the line reserved until the Pixel has hung it
// up: no outgoing call starts while the hang-up is under way, nor while a
// failed one waits for its retry. Once it is done the line is free.
func TestPixelRefusedCallHoldsLine(t *testing.T) {
	for _, fail := range []bool{false, true} {
		name := "hang-up completes"
		if fail {
			name = "hang-up retried"
		}
		t.Run(name, func(t *testing.T) {
			h, m, dev := mobileHarness(t)
			ctx := context.Background()
			if _, apiErr := h.eng.PatchSettings(dev, settingsPatch(0, "on", "", "")); apiErr != nil {
				t.Fatal(apiErr)
			}
			a := &slowHangup{fakeARI: h.ari, id: "pixel-in-quiet", started: make(chan struct{}), release: make(chan struct{})}
			a.fail.Store(fail)
			h.eng = restartPixel(t, h, a)
			h.eng.OnARIConnect(ctx)
			done := make(chan struct{})
			go func() {
				defer close(done)
				h.eng.HandleARIEvent(ctx, m.offer("pixel-in-quiet", "restricted"))
			}()
			<-a.started
			place := func() *APIError {
				_, err := h.eng.PlaceCall(ctx, dev, string(contract.NewCallID()), contract.PlaceCallRequest{To: "+31612345678"})
				return err
			}
			if err := place(); err == nil || err.Code != contract.ErrLineBusy {
				t.Fatalf("an outgoing call started while the refused call was being hung up: %v", err)
			}
			close(a.release)
			<-done
			if fail {
				if err := place(); err == nil || err.Code != contract.ErrLineBusy {
					t.Fatalf("the line was free while the hang-up waited for its retry: %v", err)
				}
				a.fail.Store(false)
				// The retry runs from checkMobile (also every second in
				// the background).
				deadline := time.Now().Add(5 * time.Second)
				for {
					h.eng.checkMobile(ctx)
					if _, ok := a.hangupCause("pixel-in-quiet"); ok || time.Now().After(deadline) {
						break
					}
					time.Sleep(10 * time.Millisecond)
				}
				if c, ok := a.hangupCause("pixel-in-quiet"); !ok || c != contract.CauseUserBusy {
					t.Fatalf("hangup cause %d (%v) after the retry, want 17", c, ok)
				}
			}
			deadline := time.Now().Add(5 * time.Second)
			err := place()
			for err != nil && err.Code == contract.ErrLineBusy && time.Now().Before(deadline) {
				time.Sleep(10 * time.Millisecond)
				err = place()
			}
			if err != nil {
				t.Fatalf("the line stayed reserved after the hang-up: %v", err)
			}
		})
	}
}
