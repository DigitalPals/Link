package engine

import (
	"context"
	"encoding/json"
	"os"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

type signallingMobile struct{ mobileFixture }

func (*signallingMobile) MediaSignals() bool { return true }

func TestMediaReadinessAndTermination(t *testing.T) {
	ctx := context.Background()
	m := &signallingMobile{}
	var timings []gateway.LinkCallTiming
	var got *gateway.QualityRef
	h := newTestHarness(t, func(cfg *Config) {
		cfg.Mobile = m
		cfg.RingTimeout = time.Minute
		cfg.JoinTimeout = time.Minute
		cfg.OnCallTiming = func(v gateway.LinkCallTiming) { timings = append(timings, v) }
		cfg.OnHandsetQuality = func(ref *gateway.QualityRef, p contract.Platform, q contract.CallQuality) {
			if p != contract.PlatformAndroid || q.Codec != "opus" {
				t.Error("wrong quality source")
			}
			got = ref
		}
	})
	e := h.eng
	if e.VoiceHealth() != "degraded" {
		t.Fatal("no phones")
	}
	d := h.enrollDevice("one", contract.PlatformAndroid).Device.DeviceID
	other := h.enrollDevice("two", contract.PlatformIOS).Device.DeviceID
	if e.VoiceHealth() != "ok" {
		t.Fatal("unexpected degradation")
	}
	m.stale.Store(true)
	if e.VoiceHealth() != "degraded" {
		t.Fatal("expired Gateway")
	}
	m.stale.Store(false)
	raw, err := os.ReadFile("../../api/fixtures/call_quality.json")
	var quality contract.CallQuality
	if err != nil || json.Unmarshal(raw, &quality) != nil {
		t.Fatal("quality fixture")
	}
	for i, dialog := range []string{spamA, spamB, spamC, spamD} {
		event := m.offer(dialog, "restricted")
		event.Channel.ChannelVars[sipCallIDVar] = dialog
		e.HandleARIEvent(ctx, event)
		id := e.ActiveCallsFor(d)[0].CallID
		a, ae := e.AnswerCall(ctx, d, id)
		if ae != nil || a.Join == nil {
			t.Fatal("answer", ae)
		}
		if !a.Call.AudioPending || a.Call.Validate() != nil {
			t.Fatal("answer must announce the wait before the device leg connects")
		}
		if e.ReportQuality(d, id, quality) == nil || e.MediaReady(voice.MediaDialog(dialog)) {
			t.Fatal("premature media")
		}
		h.simulateJoin("dev"+dialog, d, a.Join.Extension)
		v, _ := e.GetCall(d, id)
		o, _ := e.GetCall(other, id)
		if !v.AudioPending || v.Validate() != nil || o.AudioPending || e.ReportQuality(other, id, quality) == nil {
			t.Fatal("owner-only readiness or diagnostics")
		}
		if e.MediaReady(voice.MediaDialog("old")) {
			t.Fatal("wrong dialog")
		}
		token := voice.MediaDialog(dialog)
		if i == 0 {
			if !e.MediaReady(token) || !e.MediaReady(token) {
				t.Fatal("acknowledgement or retry failed")
			}
			after, _ := e.GetCall(d, id)
			if after.AudioPending || after.Version != v.Version+1 {
				t.Fatal("must release once")
			}
		} else if i == 1 {
			if e.MediaReady(voice.MediaDialog(spamA)) || !e.releaseMedia(e.mediaGate, token) {
				t.Fatal("stale signal or timeout handling")
			}
		}
		switch i {
		case 0:
			e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: dialog}, Cause: 16})
		case 1:
			e.HandleARIEvent(ctx, ari.Event{Type: "ChannelHangupRequest", Channel: &ari.Channel{ID: dialog}, Cause: 41})
			if v, _ := e.GetCall(d, id); v.State != contract.StateConnected {
				t.Fatal("request ended call early")
			}
			e.HandleARIEvent(ctx, ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: dialog}})
		case 2:
			// Recovery starts without any in-memory traces.
			e.mu.Lock()
			delete(e.callTraces, id)
			e.mu.Unlock()
			e.OnARIConnect(ctx)
		case 3:
			m.revoked.Store(true)
			e.checkMobile(ctx)
		}
		ended, _ := e.GetCall(d, id)
		if ended.AudioPending || e.MediaReady(token) || len(timings) != i+1 || timings[i].Termination != []string{"normal", "network", "server_restart", "gateway"}[i] {
			t.Fatalf("teardown %d: %+v", i, timings)
		}
		if i < 2 && (timings[i].MediaWaitMs == nil || timings[i].MediaTimeout != (i == 1)) {
			t.Fatal("missing or wrong media wait diagnosis")
		}
		if i != 2 && ended.EndReason != contract.EndCompleted {
			t.Fatal("history changed")
		}
		if i == 0 {
			if ae := e.ReportQuality(d, id, quality); ae != nil || got == nil || got != timings[i].QualityRef {
				t.Fatal("late quality", ae)
			}
			e.mu.Lock()
			expired := e.now().Add(-6 * time.Minute)
			e.state.Calls[id].EndedAt = &expired
			e.mu.Unlock()
			if e.ReportQuality(d, id, quality) == nil {
				t.Fatal("accepted expired summary")
			}
		}
	}
}

func TestAssistantMediaGate(t *testing.T) {
	m := &signallingMobile{}
	env := newAssistantEnv(t, func(cfg *Config) { cfg.Mobile = m })
	offer := m.offer("in", "restricted")
	offer.Channel.ChannelVars[sipCallIDVar] = spamA
	env.eng.HandleARIEvent(context.Background(), offer)
	s := env.session()
	env.running(s)
	if s.audioReady == nil || env.eng.MediaReady(voice.MediaDialog(spamB)) {
		t.Fatal("missing or misdirected gate")
	}
	select {
	case <-s.audioReady:
		t.Fatal("premature greeting")
	default:
	}
	if !env.eng.MediaReady(voice.MediaDialog(spamA)) {
		t.Fatal("readiness refused")
	}
	select {
	case <-s.audioReady:
	default:
		t.Fatal("speech held after verification")
	}
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: "in"}})
	env.waitIdle()
}

func (f *fakeARI) SIPDialog(ctx context.Context, id string) (string, error) {
	values, err := f.GetChannelVariables(ctx, id, "CHANNEL(pjsip,call-id)")
	return values["CHANNEL(pjsip,call-id)"], err
}

func TestOutboundAudioNegotiation(t *testing.T) {
	for _, tc := range []struct {
		name            string
		legacy, missing bool
	}{
		{"negotiated", false, false}, {"old Gateway", true, false}, {"missing dialog", false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m := &signallingMobile{}
			h := newTestHarness(t, func(cfg *Config) {
				cfg.Mobile = m
				if tc.legacy {
					cfg.Mobile = &m.mobileFixture
				}
				cfg.OutboundJoinTimeout = time.Minute
				cfg.OutboundDialTimeout = time.Minute
			})
			d := h.enrollDevice("one", contract.PlatformIOS).Device.DeviceID
			ctx := context.Background()
			placed, err := h.eng.PlaceCall(ctx, d, string(contract.NewCallID()), contract.PlaceCallRequest{To: "1233"})
			if err != nil {
				t.Fatal(err)
			}
			if placed.Call.AudioPending != !tc.legacy || placed.Call.Validate() != nil {
				t.Fatal("initial response must announce the negotiated wait")
			}
			id := placed.Call.CallID
			h.simulateJoin("dev", d, placed.Join.Extension)
			if v, _ := h.eng.GetCall(d, id); v.AudioPending != !tc.legacy || v.Validate() != nil {
				t.Fatal("lost waiting status during dial")
			}
			trunk := h.ari.originated[0].ChannelID
			const dialog = "outgoing@asterisk"
			if !tc.missing {
				h.ari.mu.Lock()
				h.ari.channels[trunk].ChannelVars["CHANNEL(pjsip,call-id)"] = dialog
				h.ari.mu.Unlock()
			}
			h.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Args: []string{"outbound", string(id)}, Channel: &ari.Channel{ID: trunk, Name: "PJSIP/" + m.Account() + "-00000001"}})
			want := !tc.legacy && !tc.missing
			if v, _ := h.eng.GetCall(d, id); v.State != contract.StateConnected || v.AudioPending != want || v.Validate() != nil {
				t.Fatal("outbound readiness")
			}
			if h.eng.MediaReady(voice.MediaDialog(dialog)) != want {
				t.Fatal("unexpected acknowledgement")
			}
			if v, _ := h.eng.GetCall(d, id); v.AudioPending {
				t.Fatal("call stuck connecting")
			}
			if _, err := h.eng.HangupCall(ctx, d, id); err != nil {
				t.Fatal(err)
			}
		})
	}
}
