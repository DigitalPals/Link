package engine

import (
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func TestWorkerHealthNoConfiguredWorkerNoFalseAlarms(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng

	// Transcripts on, but no worker token configured -> never false-alarm.
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:     ptr(e.Settings().Version),
		Transcripts: &contract.TranscriptsPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}
	clock.Add(24 * time.Hour)
	if st := e.AIStatus(); len(st.Issues) != 0 {
		t.Fatalf("unconfigured worker raised issues: %+v", st)
	}

	// Token created, but no worker has connected yet in this run and no jobs queued -> no false alarm.
	if _, err := e.NewWorkerToken(); err != nil {
		t.Fatal(err)
	}
	clock.Add(2 * time.Hour)
	if st := e.AIStatus(); len(st.Issues) != 0 {
		t.Fatalf("unseen worker with empty queue raised issues: %+v", st)
	}
}

func TestWorkerHealthPollTimeIdleCrashRecoveryAndDisabledToggle(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	ios, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.NewWorkerToken(); err != nil {
		t.Fatal(err)
	}
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:     ptr(e.Settings().Version),
		Transcripts: &contract.TranscriptsPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}
	e.PushWait()
	env.apns.reset()
	env.fcm.reset()

	// Normal long-poll (wait_s = 60s): checking mid-poll must never false-alarm.
	e.WorkerClaimStart(60*time.Second, true)
	clock.Add(55 * time.Second)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("false alarm during active 60s claim long-poll")
	}
	clock.Add(5 * time.Second)
	e.WorkerClaimEnd(nil, true)

	// Brief gap (< 2m poll grace) stays healthy.
	clock.Add(90 * time.Second)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("false alarm within poll grace")
	}

	// Worker crashes while idle: detected after 2m poll grace (well before 10m)!
	clock.Add(31 * time.Second)
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("idle worker crash not detected after poll grace")
	}
	e.checkAI()
	e.PushWait()
	for _, id := range []contract.DeviceID{ios, android} {
		if len(env.serverPushes()[id]) != 1 {
			t.Fatalf("device %s got %d alerts, want 1", id, len(env.serverPushes()[id]))
		}
	}

	// Turning transcripts off with empty queue clears the stale idle-worker issue.
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:     ptr(e.Settings().Version),
		Transcripts: &contract.TranscriptsPatch{Enabled: ptr(false)},
	}); err != nil {
		t.Fatal(err)
	}
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("stale idle-worker issue remained after disabling transcripts with empty queue")
	}

	// With transcripts off, a queued job still detects the offline worker in 2m (not 10m).
	jID := contract.NewJobID()
	e.mu.Lock()
	e.state.TranscriptJobs[jID] = &store.TranscriptJob{ID: jID, CallID: contract.NewCallID(), QueuedAt: clock.Now()}
	e.mu.Unlock()
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("offline worker with queued job not detected")
	}

	// Worker comes back online -> recovery clears issue immediately!
	clock.Add(time.Minute)
	e.WorkerClaimStart(25*time.Second, true)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("worker recovery did not clear transcription_stalled")
	}
	e.PushWait()
	logs := env.logs.String()
	if !strings.Contains(logs, `"worker_health_reason":"worker_offline"`) ||
		!strings.Contains(logs, `"worker_health_reason":"recovered"`) {
		t.Fatalf("expected worker_offline and recovered logs:\n%s", logs)
	}
}

func TestWorkerHealthBusyProcessingWithQueuedWorkVsCrashesAndStuckLease(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.NewWorkerToken(); err != nil {
		t.Fatal(err)
	}
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:     ptr(e.Settings().Version),
		Transcripts: &contract.TranscriptsPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}

	// Job 1 claimed by heartbeat-capable worker (30m lease); Job 2 queued 1m later.
	job1 := contract.NewJobID()
	job2 := contract.NewJobID()
	lease1 := clock.Now().Add(contract.WorkerLeaseDuration)
	e.mu.Lock()
	e.state.TranscriptJobs[job1] = &store.TranscriptJob{
		ID: job1, CallID: contract.NewCallID(), QueuedAt: clock.Now(), LeaseExpiresAt: &lease1,
	}
	e.mu.Unlock()
	e.WorkerClaimStart(25*time.Second, true)
	e.WorkerClaimEnd(&contract.WorkerJob{JobID: job1}, true)

	clock.Add(time.Minute)
	e.mu.Lock()
	e.state.TranscriptJobs[job2] = &store.TranscriptJob{
		ID: job2, CallID: contract.NewCallID(), QueuedAt: clock.Now(),
	}
	e.mu.Unlock()

	// Worker actively heartbeats busy on Job 1 for 15 minutes while Job 2 waits 14m in queue:
	// MUST NOT false-alarm as stalled!
	for i := 0; i < 30; i++ {
		clock.Add(30 * time.Second)
		e.WorkerHeartbeat(contract.WorkerStateBusy, job1)
		if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
			t.Fatalf("false alarm at step %d during active busy processing with queued job", i)
		}
	}

	// Now worker crashes mid-job (stops heartbeating): detected in 2m instead of waiting for 30m lease!
	clock.Add(2*time.Minute + time.Second)
	e.checkAI()
	e.PushWait()
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("mid-job worker crash not detected after heartbeat timeout")
	}
	if !strings.Contains(env.logs.String(), `"worker_health_reason":"worker_heartbeat_lost"`) {
		t.Fatalf("expected worker_heartbeat_lost log:\n%s", env.logs.String())
	}

	// Worker restarts after crash and polls Claim (idle) while Job 1 still holds its old 30m lease:
	// detected as orphaned_lease instead of silently waiting out the remaining lease!
	e.WorkerClaimStart(25*time.Second, true)
	e.checkAI()
	e.PushWait()
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("orphaned lease after worker crash+restart was not flagged")
	}
	if !strings.Contains(env.logs.String(), `"worker_health_reason":"orphaned_lease"`) {
		t.Fatalf("expected orphaned_lease log:\n%s", env.logs.String())
	}

	// Suppose instead the worker IS heartbeating busy on Job 1, yet subprocess hangs past the 30m lease:
	// MUST still detect lease_expired!
	e.WorkerHeartbeat(contract.WorkerStateBusy, job1)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("valid busy heartbeat on Job 1 should clear stall before lease expires")
	}
	clock.Add(15 * time.Minute) // now past lease1!
	e.WorkerHeartbeat(contract.WorkerStateBusy, job1)
	e.checkAI()
	e.PushWait()
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("expired lease not detected even while heartbeating")
	}
	if !strings.Contains(env.logs.String(), `"worker_health_reason":"lease_expired"`) {
		t.Fatalf("expected lease_expired log:\n%s", env.logs.String())
	}

	// Cleanup Job 1 (completed/deleted) and worker claims Job 2: recovers cleanly!
	lease2 := clock.Now().Add(contract.WorkerLeaseDuration)
	e.mu.Lock()
	delete(e.state.TranscriptJobs, job1)
	e.state.TranscriptJobs[job2].LeaseExpiresAt = &lease2
	e.mu.Unlock()
	e.WorkerHeartbeat(contract.WorkerStateBusy, job2)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("recovery after clearing stuck job did not clear stall")
	}
}

func TestWorkerHealthLegacyWorkerCompatibilityAndBackoff(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.NewWorkerToken(); err != nil {
		t.Fatal(err)
	}
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:     ptr(e.Settings().Version),
		Transcripts: &contract.TranscriptsPatch{Enabled: ptr(true)},
	}); err != nil {
		t.Fatal(err)
	}

	// A replacement worker may be older than the process it replaced.
	e.WorkerClaimStart(25*time.Second, true)
	e.WorkerClaimEnd(nil, true)
	// Legacy worker (heartbeatCapable=false) claims Job 1 and goes silent during 15m processing
	// while Job 2 waits 12m in queue: must respect the 30m lease without false alarms.
	job1 := contract.NewJobID()
	job2 := contract.NewJobID()
	lease1 := clock.Now().Add(contract.WorkerLeaseDuration)
	e.mu.Lock()
	e.state.TranscriptJobs[job1] = &store.TranscriptJob{
		ID: job1, CallID: contract.NewCallID(), QueuedAt: clock.Now(), LeaseExpiresAt: &lease1,
	}
	e.mu.Unlock()
	e.WorkerClaimStart(25*time.Second, false)
	e.WorkerClaimEnd(&contract.WorkerJob{JobID: job1}, true)

	clock.Add(3 * time.Minute)
	e.mu.Lock()
	e.state.TranscriptJobs[job2] = &store.TranscriptJob{
		ID: job2, CallID: contract.NewCallID(), QueuedAt: clock.Now(),
	}
	e.mu.Unlock()

	clock.Add(15 * time.Minute)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("false alarm for legacy worker within its 30m lease")
	}

	// At 30m lease expiry, legacy worker's stuck job is caught.
	clock.Add(15 * time.Minute)
	if !slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("legacy worker expired lease not detected")
	}

	// Job in retry backoff (NotBefore in the future) is not stalled while worker is alive.
	notBefore := clock.Now().Add(10 * time.Minute)
	e.mu.Lock()
	delete(e.state.TranscriptJobs, job1)
	e.state.TranscriptJobs[job2].NotBefore = &notBefore
	e.mu.Unlock()
	e.WorkerClaimStart(25*time.Second, false)
	e.WorkerClaimEnd(nil, true)
	if slices.Contains(e.AIStatus().Issues, "transcription_stalled") {
		t.Fatal("job waiting in retry backoff flagged as stalled")
	}
}
