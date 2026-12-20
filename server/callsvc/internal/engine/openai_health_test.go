package engine

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

type probeFakeAssistant struct {
	*fakeAssistant
	mu     sync.Mutex
	probe  func(ctx context.Context) (receptionist.ProbeResult, error)
	probes atomic.Int32
}

func (a *probeFakeAssistant) Probe(ctx context.Context, voice string) (receptionist.ProbeResult, error) {
	a.probes.Add(1)
	a.mu.Lock()
	fn := a.probe
	a.mu.Unlock()
	if fn != nil {
		return fn(ctx)
	}
	return receptionist.ProbeResult{Model: "gpt-realtime-2.1", PrimaryModel: "gpt-realtime-2.1", Duration: 10 * time.Millisecond}, nil
}

func (a *probeFakeAssistant) setProbe(fn func(ctx context.Context) (receptionist.ProbeResult, error)) {
	a.mu.Lock()
	a.probe = fn
	a.mu.Unlock()
}

func newOpenAIHealthEnv(t *testing.T, clock *fakeClock, opts ...func(*Config)) (*lineEnv, *probeFakeAssistant) {
	t.Helper()
	ast := &probeFakeAssistant{fakeAssistant: newFakeAssistant()}
	media := &fakeMedia{}
	baseOpts := []func(*Config){
		func(c *Config) {
			c.Assistant = ast
			c.Media = media
			c.OpenAICheckInterval = 40 * time.Millisecond
			c.OpenAIRetryInterval = 20 * time.Millisecond
			c.OpenAIProbeTimeout = 200 * time.Millisecond
		},
	}
	baseOpts = append(baseOpts, opts...)
	env := newLineEnv(t, t.TempDir(), nil, clock, baseOpts...)
	return env, ast
}

func TestOpenAIHealthOutageRecoveryQuietHoursAndZeroUsage(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env, ast := newOpenAIHealthEnv(t, clock)
	ios, _, android := env.enrollPhones(t)
	e := env.eng

	// Configure a high rate so any accidental usage accounting would show up.
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		Receptionist: &contract.ReceptionistPatch{
			Enabled: ptr(true),
		},
		AI: &contract.AISettingsPatch{
			RateCentsPerMinute: ptr(100),
		},
	}); err != nil {
		t.Fatal(err)
	}
	e.PushWait()
	env.apns.reset()
	env.fcm.reset()

	// Outage during quiet hours: status shows openai_unavailable immediately,
	// push alert is deferred, and zero usage is counted.
	e.mu.Lock()
	e.state.Settings.QuietHours.Mode = contract.QuietHoursOn
	e.mu.Unlock()

	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1", Duration: 5 * time.Millisecond}, context.DeadlineExceeded
	})
	if !e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("expected probe to run")
	}
	st := e.AIStatus()
	if !slices.Contains(st.Issues, "openai_unavailable") || st.Seconds != 0 || st.EstimatedCents != 0 {
		t.Fatalf("outage status: %+v", st)
	}
	e.PushWait()
	if len(env.serverPushes()) != 0 {
		t.Fatal("quiet hours must defer openai_unavailable alert")
	}

	// Quiet hours end: checkAI sends the deferred alert once per phone.
	e.mu.Lock()
	e.state.Settings.QuietHours.Mode = contract.QuietHoursOff
	e.mu.Unlock()
	e.checkAI()
	e.checkAI()
	e.PushWait()
	for _, id := range []contract.DeviceID{ios, android} {
		if len(env.serverPushes()[id]) != 1 {
			t.Fatalf("device %s got %d alerts, want 1", id, len(env.serverPushes()[id]))
		}
	}

	// A real preparation has failed too, shortening the next setup attempt.
	e.assistantPrepared(false)
	// Recovery without another caller: clears openai_unavailable and Announced,
	// logs fallback model when secondary answered, still zero usage and zero calls.
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		return receptionist.ProbeResult{Model: "gpt-realtime-2.1-mini", PrimaryModel: "gpt-realtime-2.1", Fallback: true, Duration: 12 * time.Millisecond}, nil
	})
	if !e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("expected recovery probe to run")
	}
	st = e.AIStatus()
	if len(st.Issues) != 0 || st.Seconds != 0 || st.EstimatedCents != 0 {
		t.Fatalf("recovery status: %+v", st)
	}
	e.mu.RLock()
	calls := len(e.state.Calls)
	history := len(e.state.History)
	prepareTimeout := e.assistantPrepareTimeoutLocked(time.Now())
	e.mu.RUnlock()
	if prepareTimeout != e.cfg.AssistantPrepareTimeout {
		t.Errorf("successful setup probe left a shortened timeout of %v", prepareTimeout)
	}
	if calls != 0 || history != 0 {
		t.Fatalf("probe created call/history records: calls=%d history=%d", calls, history)
	}

	// A second outage alerts again because recovery cleared Announced.
	clock.Add(time.Minute)
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1"}, errors.Join(receptionist.ErrLiveUnauthorized, errors.New("private-probe-detail"))
	})
	if !e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("expected second outage probe to run")
	}
	e.PushWait()
	for _, id := range []contract.DeviceID{ios, android} {
		if len(env.serverPushes()[id]) != 2 {
			t.Fatalf("device %s got %d alerts after second outage, want 2", id, len(env.serverPushes()[id]))
		}
	}
	logs := env.logs.String()
	if strings.Contains(logs, "private-probe-detail") {
		t.Fatal("logged raw provider error")
	}
	for _, want := range []string{
		`"msg":"openai health check failed"`,
		`"openai_probe_category":"timeout"`,
		`"msg":"openai health check recovered"`,
		`"msg":"openai health check used fallback model"`,
		`"assistant_model":"gpt-realtime-2.1-mini"`,
		`"openai_probe_category":"unauthorized"`,
	} {
		if !strings.Contains(logs, want) {
			t.Fatalf("missing %s in logs:\n%s", want, logs)
		}
	}
}

func TestOpenAIHealthDisabledUnconfiguredAndIdleScheduling(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env, ast := newOpenAIHealthEnv(t, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng

	// Disabled receptionist: must not probe.
	if e.ProbeOpenAIOnce(context.Background()) || ast.probes.Load() != 0 {
		t.Fatal("probed while receptionist was disabled")
	}

	// Start background watch while disabled: still must not probe.
	e.StartOpenAIWatch()
	time.Sleep(80 * time.Millisecond)
	if ast.probes.Load() != 0 {
		t.Fatalf("background watch probed while disabled (%d times)", ast.probes.Load())
	}

	// Turning receptionist on wakes watcher and runs a probe promptly.
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:      ptr(e.Settings().Version),
		Receptionist: &contract.ReceptionistPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "probe after enabling receptionist", func() bool { return ast.probes.Load() >= 1 })

	// While a self-test or active call is in progress, probes defer safely.
	e.mu.Lock()
	e.selfTesting = true
	e.mu.Unlock()
	if e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("probed during active self-test")
	}
	e.mu.Lock()
	e.selfTesting = false
	e.mu.Unlock()

	env.inbound("trunk-busy")
	if e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("probed during active call")
	}
}

func TestOpenAIHealthDoesNotOverwriteLiveResults(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env, ast := newOpenAIHealthEnv(t, clock, func(c *Config) {
		c.OpenAIProbeTimeout = 2 * time.Second
	})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:      ptr(e.Settings().Version),
		Receptionist: &contract.ReceptionistPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}

	// Case 1: Slow probe succeeds AFTER a live call failed -> failure stays!
	started := make(chan struct{})
	release := make(chan struct{})
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		close(started)
		<-release
		return receptionist.ProbeResult{Model: "gpt-realtime-2.1", PrimaryModel: "gpt-realtime-2.1"}, nil
	})
	done := make(chan bool, 1)
	go func() { done <- e.ProbeOpenAIOnce(context.Background()) }()
	<-started

	// Verify Engine lock is NOT blocked while probe is in flight.
	_ = e.AIStatus()
	_ = e.Settings()

	e.recordOpenAI(0, true)
	close(release)
	<-done
	if !slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("stale successful probe overwrote newer live failure")
	}

	// Case 2: Slow probe fails AFTER a live call succeeded -> recovery stays!
	started = make(chan struct{})
	release = make(chan struct{})
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		close(started)
		<-release
		return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1"}, context.DeadlineExceeded
	})
	go func() { done <- e.ProbeOpenAIOnce(context.Background()) }()
	<-started

	e.recordOpenAI(10*time.Second, false)
	close(release)
	<-done
	if slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("stale failed probe overwrote newer live success")
	}
}

func TestOpenAIHealthPeriodicRecoveryAndCleanShutdown(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env, ast := newOpenAIHealthEnv(t, clock, func(c *Config) {
		c.OpenAICheckInterval = 500 * time.Millisecond
		c.OpenAIRetryInterval = 25 * time.Millisecond
		c.OpenAIProbeTimeout = 5 * time.Second
	})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:      ptr(e.Settings().Version),
		Receptionist: &contract.ReceptionistPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}

	// Simulate persisted failure from before restart.
	e.mu.Lock()
	e.state.AIUsage.OpenAIFailed = true
	e.mu.Unlock()

	// First probe fails, second succeeds -> automatic recovery via retry interval!
	var n atomic.Int32
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		if n.Add(1) == 1 {
			return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1"}, errors.New("network down")
		}
		return receptionist.ProbeResult{Model: "gpt-realtime-2.1", PrimaryModel: "gpt-realtime-2.1"}, nil
	})
	e.StartOpenAIWatch()
	waitFor(t, "periodic recovery", func() bool { return !slices.Contains(e.AIStatus().Issues, "openai_unavailable") })

	// Now block the next probe and verify Close() cancels it immediately without
	// marking OpenAI unavailable.
	inFlight := make(chan struct{}, 1)
	ast.setProbe(func(ctx context.Context) (receptionist.ProbeResult, error) {
		select {
		case inFlight <- struct{}{}:
		default:
		}
		<-ctx.Done()
		return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1"}, ctx.Err()
	})
	e.mu.Lock()
	e.wakeOpenAIWatchLocked(true)
	e.mu.Unlock()
	select {
	case <-inFlight:
	case <-time.After(2 * time.Second):
		t.Fatal("probe did not enter in-flight state")
	}
	closeStart := time.Now()
	e.Close()
	if took := time.Since(closeStart); took > time.Second {
		t.Fatalf("Engine.Close waited too long for hung probe: %v", took)
	}
	if slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("cancelled shutdown probe falsely marked openai_unavailable")
	}
}

func TestLiveAssistantProbeAgainstFakeServer(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+t.Name() {
			http.Error(w, "denied", http.StatusForbidden)
			return
		}
		c, err := wsock.Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		_, setup, err := c.ReadMessage()
		if err != nil {
			return
		}
		if !strings.Contains(string(setup), `"voice":"test-voice"`) {
			t.Error("health check omitted the selected voice")
			return
		}
		_ = c.WriteMessage(wsock.Text, []byte(`{"type":"session.updated"}`))
		_, _, _ = c.ReadMessage()
	}))
	defer srv.Close()

	la, err := NewLiveAssistant(receptionist.Config{
		APIKey:  t.Name(),
		LiveURL: "ws" + strings.TrimPrefix(srv.URL, "http"),
		Models:  []string{"gpt-realtime-2.1"},
	}, "http://127.0.0.1:8088")
	if err != nil {
		t.Fatalf("NewLiveAssistant: %v", err)
	}
	res, err := la.Probe(context.Background(), "test-voice")
	if err != nil || res.Model != "gpt-realtime-2.1" || res.Fallback {
		t.Fatalf("LiveAssistant.Probe = (%+v, %v)", res, err)
	}
}

func TestOpenAIHealthReenableDiscardsPendingResult(t *testing.T) {
	env, ast := newOpenAIHealthEnv(t, &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	enable := func(on bool) {
		t.Helper()
		if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
			Version:      ptr(e.Settings().Version),
			Receptionist: &contract.ReceptionistPatch{Enabled: ptr(on)},
		}); err != nil {
			t.Fatal(err)
		}
	}
	enable(true)
	ast.setProbe(func(context.Context) (receptionist.ProbeResult, error) {
		enable(false)
		enable(true)
		return receptionist.ProbeResult{}, context.DeadlineExceeded
	})
	if !e.ProbeOpenAIOnce(context.Background()) || slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("an old failure was applied after re-enabling the assistant")
	}
	ast.setProbe(nil)
	if !e.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("new probe did not run")
	}
	e.mu.RLock()
	defer e.mu.RUnlock()
	if e.openaiProbeNow {
		t.Fatal("a completed check left a duplicate wake request")
	}
}

// A phone or spam rule can send a call even when automatic answering is off.
// Retry a real failure, then stop. The default spam setting alone must not
// cause ongoing background traffic to OpenAI.
func TestOpenAIHealthRecoveryWithAutomaticAnswerOff(t *testing.T) {
	for _, disableAfterFailure := range []bool{false, true} {
		name := "manual send"
		if disableAfterFailure {
			name = "turned off during outage"
		}
		t.Run(name, func(t *testing.T) {
			env, ast := newOpenAIHealthEnv(t, &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)})
			_, _, android := env.enrollPhones(t)
			e := env.eng
			enable := func(on bool) {
				t.Helper()
				if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
					Version:      ptr(e.Settings().Version),
					Receptionist: &contract.ReceptionistPatch{Enabled: ptr(on)},
				}); err != nil {
					t.Fatal(err)
				}
			}
			if disableAfterFailure {
				enable(true)
			}
			e.recordOpenAI(0, true)
			enable(false)
			if !slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
				t.Fatal("lost the outage before a successful check")
			}
			ast.setProbe(func(context.Context) (receptionist.ProbeResult, error) {
				return receptionist.ProbeResult{}, context.DeadlineExceeded
			})
			if !e.ProbeOpenAIOnce(context.Background()) || !slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
				t.Fatal("the pending failure needs an idle recovery check even with automatic answer off")
			}
			if wait := e.nextOpenAIProbeWait(); wait != e.cfg.OpenAIRetryInterval {
				t.Fatalf("recovery retry in %v", wait)
			}
			ast.setProbe(nil)
			e.StartOpenAIWatch()
			waitFor(t, "idle recovery", func() bool { return !slices.Contains(e.AIStatus().Issues, "openai_unavailable") })
			if e.ProbeOpenAIOnce(context.Background()) || ast.probes.Load() != 2 {
				t.Fatal("checks continued after recovery")
			}
			if st := e.AIStatus(); st.Seconds != 0 || st.EstimatedCents != 0 {
				t.Fatal("charged a setup check as a live call")
			}
		})
	}
}
