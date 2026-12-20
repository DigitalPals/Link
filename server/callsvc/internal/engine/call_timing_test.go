package engine

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

type delayedARI struct {
	*fakeARI
	onRing      func()
	onAddBridge func()
}

func (d *delayedARI) RingChannel(ctx context.Context, id string) error {
	if d.onRing != nil {
		d.onRing()
	}
	return d.fakeARI.RingChannel(ctx, id)
}

func (d *delayedARI) AddChannelsToBridge(ctx context.Context, bridgeID string, channelIDs ...string) error {
	if d.onAddBridge != nil {
		d.onAddBridge()
	}
	return d.fakeARI.AddChannelsToBridge(ctx, bridgeID, channelIDs...)
}

type scriptedPushSender struct {
	provider contract.PushProvider
	mu       sync.Mutex
	attempts int
	onSend   func(attempt int) error
}

func (s *scriptedPushSender) Provider() contract.PushProvider { return s.provider }

func (s *scriptedPushSender) Send(_ context.Context, _ contract.PushTarget, _ contract.PushMessage) error {
	s.mu.Lock()
	s.attempts++
	n := s.attempts
	fn := s.onSend
	s.mu.Unlock()
	if fn != nil {
		return fn(n)
	}
	return nil
}

func TestInboundCallTimingSimulatedDelaysAndWallClockJumps(t *testing.T) {
	var clkMu sync.Mutex
	wall := time.Date(2026, 4, 15, 12, 0, 0, 0, time.UTC)
	elapsed := 100 * time.Second
	nowFn := func() time.Time {
		clkMu.Lock()
		defer clkMu.Unlock()
		return wall
	}
	elapsedFn := func() time.Duration {
		clkMu.Lock()
		defer clkMu.Unlock()
		return elapsed
	}
	advance := func(mono time.Duration, wallJump time.Duration) {
		clkMu.Lock()
		elapsed += mono
		wall = wall.Add(wallJump)
		clkMu.Unlock()
	}

	var recMu sync.Mutex
	var recorded []gateway.LinkCallTiming

	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	fa := &delayedARI{
		fakeARI: newFakeARI(),
		onRing: func() {
			// Simulate 140 ms ARI 180 Ring delay + a +5 minute NTP wall jump.
			advance(140*time.Millisecond, 5*time.Minute)
		},
		onAddBridge: func() {
			// Simulate 95 ms ARI bridge setup + a -10 minute NTP wall jump.
			advance(95*time.Millisecond, -10*time.Minute)
		},
	}
	pushDone := make(chan struct{}, 1)
	fcm := &scriptedPushSender{
		provider: contract.PushFCM,
		onSend: func(attempt int) error {
			if attempt == 1 {
				// First attempt fails transiently after 150 ms.
				advance(150*time.Millisecond, 0)
				return &contract.PushError{Failure: contract.PushTransient, Status: "UNAVAILABLE", Err: errors.New("temp")}
			}
			// Second attempt delivers 200 ms later (total 350 ms push delay).
			advance(200*time.Millisecond, 0)
			select {
			case pushDone <- struct{}{}:
			default:
			}
			return nil
		},
	}

	m := &mobileFixture{}
	eng := New(
		Config{
			Mobile:              m,
			Version:             "test",
			APIBaseURL:          "https://10.42.0.40:8443",
			SPKIPin:             strings.Repeat("A", 43),
			RingTimeout:         10 * time.Minute,
			JoinTimeout:         time.Minute,
			OutboundJoinTimeout: time.Minute,
			OutboundDialTimeout: time.Minute,
			Now:                 nowFn,
			Elapsed:             elapsedFn,
			OnCallTiming: func(ct gateway.LinkCallTiming) {
				recMu.Lock()
				recorded = append(recorded, ct)
				recMu.Unlock()
			},
			Logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
		},
		fs, st, fa, []contract.PushSender{fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	defer eng.Close()
	ctx := context.Background()
	eng.OnARIConnect(ctx)

	codeResp, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Pixel Phone"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	devResp, apiErr := eng.Enroll(ctx, "10.42.0.50", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformAndroid,
		DeviceName: "Pixel Phone",
		AppVersion: "0.1.0",
		Push: &contract.PushRegistration{
			Provider: contract.PushFCM,
			Token:    "fcm-token-1",
		},
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	devID := devResp.Device.DeviceID

	// 1. Inbound call arrives from Pixel trunk.
	eng.HandleARIEvent(ctx, m.offer("in-1", "+31687654321"))
	select {
	case <-pushDone:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for retried push delivery")
	}
	eng.PushWait()

	views := eng.ActiveCallsFor(devID)
	if len(views) != 1 {
		t.Fatalf("expected 1 active call, got %d", len(views))
	}
	callID := views[0].CallID

	// 2. User answers 700 ms later (also jump wall clock +20 minutes).
	advance(700*time.Millisecond, 20*time.Minute)
	ans, apiErr := eng.AnswerCall(ctx, devID, callID)
	if apiErr != nil || ans.Join == nil {
		t.Fatalf("AnswerCall failed: %v", apiErr)
	}

	// 3. Device SIP join arrives 260 ms after answer claim.
	advance(260*time.Millisecond, 0)
	eng.HandleARIEvent(ctx, ari.Event{
		Type: "StasisStart",
		Args: []string{"join"},
		Channel: &ari.Channel{
			ID:       "dev-1",
			Name:     "PJSIP/" + contract.SIPUsername(devID) + "-0001",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension},
		},
	})

	// 4. Call lasts 4_000 ms more, then trunk hangs up.
	advance(4*time.Second, -30*time.Minute)
	eng.HandleARIEvent(ctx, ari.Event{
		Type:    "ChannelDestroyed",
		Channel: &ari.Channel{ID: "in-1"},
		Cause:   contract.CauseNormalClearing,
	})

	recMu.Lock()
	defer recMu.Unlock()
	if len(recorded) != 1 {
		t.Fatalf("expected 1 timing record, got %d", len(recorded))
	}
	got := recorded[0]
	if got.Direction != voice.CallDirIn || got.EndReason != string(contract.EndCompleted) {
		t.Fatalf("unexpected dir/end: %+v", got)
	}
	if got.ARIRingMs == nil || *got.ARIRingMs < 140 {
		t.Fatalf("expected ARIRingMs >= 140 (simulated ARI delay), got %v", got.ARIRingMs)
	}
	if got.PushTargets != 1 || got.PushSent != 1 || got.PushFailed != 0 || got.PushAttempts != 2 {
		t.Fatalf("unexpected push counts: targets=%d sent=%d failed=%d attempts=%d",
			got.PushTargets, got.PushSent, got.PushFailed, got.PushAttempts)
	}
	if got.PushFirstMs == nil || *got.PushFirstMs < 350 {
		t.Fatalf("expected PushFirstMs >= 350 (simulated push + retry), got %v", got.PushFirstMs)
	}
	if got.AnswerToJoinMs == nil || *got.AnswerToJoinMs != 260 {
		t.Fatalf("expected AnswerToJoinMs=260, got %v", got.AnswerToJoinMs)
	}
	if got.JoinToBridgeMs == nil || *got.JoinToBridgeMs != 95 {
		t.Fatalf("expected JoinToBridgeMs=95, got %v", got.JoinToBridgeMs)
	}
	if got.AnswerToBridgeMs == nil || *got.AnswerToBridgeMs != 355 {
		t.Fatalf("expected AnswerToBridgeMs=355 (260+95), got %v", got.AnswerToBridgeMs)
	}
	// Total monotonic duration: 140 + 150 + 200 + 700 + 260 + 95 + 4000 = 5545 ms,
	// completely unaffected by +5m / -10m / +20m / -30m wall-clock jumps.
	if got.DurationMs != 5545 {
		t.Fatalf("expected monotonic DurationMs=5545 despite wall-clock jumps, got %d", got.DurationMs)
	}
}

func TestOutboundAndRejectedCallTiming(t *testing.T) {
	var clkMu sync.Mutex
	wall := time.Date(2026, 4, 15, 13, 0, 0, 0, time.UTC)
	elapsed := 200 * time.Second
	advance := func(mono time.Duration) {
		clkMu.Lock()
		elapsed += mono
		wall = wall.Add(mono)
		clkMu.Unlock()
	}

	var recMu sync.Mutex
	var recorded []gateway.LinkCallTiming

	m := &mobileFixture{}
	h := newTestHarness(t, func(cfg *Config) {
		cfg.Mobile = m
		cfg.RingTimeout = time.Minute
		cfg.JoinTimeout = time.Minute
		cfg.OutboundJoinTimeout = time.Minute
		cfg.OutboundDialTimeout = time.Minute
		cfg.Now = func() time.Time { clkMu.Lock(); defer clkMu.Unlock(); return wall }
		cfg.Elapsed = func() time.Duration { clkMu.Lock(); defer clkMu.Unlock(); return elapsed }
		cfg.OnCallTiming = func(ct gateway.LinkCallTiming) {
			recMu.Lock()
			recorded = append(recorded, ct)
			recMu.Unlock()
		}
	})
	ctx := context.Background()

	// 1. Immediate no_devices rejection before any device is enrolled.
	h.eng.HandleARIEvent(ctx, m.offer("in-nodev", "restricted"))
	recMu.Lock()
	if len(recorded) != 1 || recorded[0].EndReason != string(contract.EndNoDevices) || recorded[0].Direction != voice.CallDirIn {
		t.Fatalf("expected no_devices timing, got %+v", recorded)
	}
	recMu.Unlock()

	// 2. Outbound call with simulated join, dial, remote answer and bridge delays.
	devID := h.enrollDevice("Android", contract.PlatformAndroid).Device.DeviceID
	placed, apiErr := h.eng.PlaceCall(ctx, devID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	callID := placed.Call.CallID

	advance(180 * time.Millisecond)
	h.simulateJoin("dev-out", devID, placed.Join.Extension)

	// While outbound call is active, a second inbound offer gets immediate line_busy timing.
	h.eng.HandleARIEvent(ctx, m.offer("in-busy", "unavailable"))

	advance(2_100 * time.Millisecond)
	l, _ := m.Admit()
	h.eng.HandleARIEvent(ctx, ari.Event{
		Type: "StasisStart",
		Args: []string{"outbound", string(callID)},
		Channel: &ari.Channel{
			ID:   "out-" + string(callID),
			Name: "PJSIP/" + l.Account + "-0002",
		},
	})
	advance(3_000 * time.Millisecond)
	if _, apiErr := h.eng.HangupCall(ctx, devID, callID); apiErr != nil {
		t.Fatal(apiErr)
	}

	recMu.Lock()
	defer recMu.Unlock()
	if len(recorded) != 3 {
		t.Fatalf("expected 3 timing records (no_devices, line_busy, outbound), got %d", len(recorded))
	}
	if recorded[1].EndReason != string(contract.EndLineBusy) {
		t.Fatalf("expected line_busy at index 1, got %+v", recorded[1])
	}
	out := recorded[2]
	if out.Direction != voice.CallDirOut || out.EndReason != string(contract.EndCompleted) {
		t.Fatalf("unexpected outbound timing: %+v", out)
	}
	if out.JoinMs == nil || *out.JoinMs != 180 {
		t.Fatalf("expected JoinMs=180, got %v", out.JoinMs)
	}
	if out.OriginateMs == nil || *out.OriginateMs != 180 {
		t.Fatalf("expected OriginateMs=180, got %v", out.OriginateMs)
	}
	if out.TrunkAnswerMs == nil || *out.TrunkAnswerMs != 2280 {
		t.Fatalf("expected TrunkAnswerMs=2280, got %v", out.TrunkAnswerMs)
	}
	if out.BridgedMs == nil || *out.BridgedMs != 2280 || out.AnswerToBridgeMs == nil || *out.AnswerToBridgeMs != 0 {
		t.Fatalf("unexpected bridge timing: bridged=%v ansToBridge=%v", out.BridgedMs, out.AnswerToBridgeMs)
	}
	if out.DurationMs != 5280 {
		t.Fatalf("expected outbound DurationMs=5280, got %d", out.DurationMs)
	}
}
