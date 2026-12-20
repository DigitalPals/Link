package engine

import (
	"context"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func TestAIFavouriteBreaksQuietOnBothPhones(t *testing.T) {
	env := newAssistantEnv(t, nil)
	e := env.eng
	dev := env.and.Device.DeviceID
	const number = "+31612345678"
	if _, err := e.PutFavourites(dev, contract.PutFavouritesRequest{Favourites: []contract.FavouriteEntry{{Number: number}}}); err != nil {
		t.Fatal(err)
	}
	patch := settingsPatch(e.Settings().Version, "on", "", "")
	patch.AI = &contract.AISettingsPatch{FavouritesBreakQuiet: ptr(true), FavouritesRule: ptr(contract.RuleAssistant)}
	if _, err := e.PatchSettings(dev, patch); err != nil {
		t.Fatal(err)
	}
	env.simulateInbound("fav", number)
	id := env.callID("fav")
	for _, v := range env.views(id) {
		if v.State != contract.StateRinging || v.Device != contract.DeviceRinging {
			t.Fatal("favourite did not ring")
		}
	}
	if len(env.waitPushes(contract.PushCallIncoming, 2)) != 2 {
		t.Fatal("expected one push per phone")
	}
	if env.ast.prepared() != 0 {
		t.Fatal("automatic answer during bypass")
	}
}

func TestAIImmediateRuleAndUnavailableAssistant(t *testing.T) {
	for _, on := range []bool{false, true} {
		env := newAssistantEnv(t, nil)
		env.setReceptionist(on, true)
		e := env.eng
		patch := contract.PatchSettingsRequest{Version: ptr(e.Settings().Version), AI: &contract.AISettingsPatch{UnknownRule: ptr(contract.RuleAssistant)}}
		if _, err := e.PatchSettings(env.and.Device.DeviceID, patch); err != nil {
			t.Fatal(err)
		}
		env.simulateInbound("unknown", "+31612345678")
		if !on {
			if len(env.waitPushes(contract.PushCallIncoming, 2)) != 2 {
				t.Fatal("off should ring")
			}
			continue
		}
		s := env.session()
		env.running(s)
		if len(env.pushesOf(contract.PushCallIncoming)) != 0 || !env.ast.calls[0].CanPutThrough() {
			t.Fatal("immediate answer must still allow screening")
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
		env.waitState(env.callID("unknown"), contract.StateEnded)
	}
}

func TestAIUsageWarningsAndMonthBoundary(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 31, 22, 59, 50, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	ios, _, android := env.enrollPhones(t)
	e := env.eng
	e.mu.Lock()
	e.state.Settings.AI.BudgetCents = 100
	e.state.Settings.AI.RateCentsPerMinute = 40
	e.state.Settings.QuietHours.Mode = contract.QuietHoursOn
	e.summaryResultLocked(false)
	e.summaryResultLocked(false)
	job := contract.NewJobID()
	e.state.TranscriptJobs[job] = &store.TranscriptJob{ID: job, CallID: contract.NewCallID(), QueuedAt: clock.Now().Add(-11 * time.Minute)}
	e.mu.Unlock()
	e.recordOpenAI(2*time.Minute, true)
	report := e.AIStatus()
	if report.Month != "2026-12" || report.Seconds != 120 || report.EstimatedCents != 80 || !slices.Equal(report.Issues, []string{"openai_unavailable", "transcription_stalled", "summaries_failing", "budget_warning"}) {
		t.Fatalf("%+v", report)
	}
	e.checkAI()
	e.PushWait()
	if len(env.serverPushes()) != 0 {
		t.Fatal("quiet hours must defer alerts")
	}
	e.mu.Lock()
	e.state.Settings.QuietHours.Mode = contract.QuietHoursOff
	e.mu.Unlock()
	e.checkAI()
	e.checkAI()
	e.PushWait()
	for _, id := range []contract.DeviceID{ios, android} {
		if len(env.serverPushes()[id]) != 4 {
			t.Fatalf("expected one alert per issue, got %d", len(env.serverPushes()[id]))
		}
	}
	clock.Add(20 * time.Second)
	e.recordOpenAI(20*time.Second, false)
	e.mu.Lock()
	e.summaryResultLocked(true)
	delete(e.state.TranscriptJobs, job)
	e.mu.Unlock()
	if r := e.AIStatus(); r.Month != "2027-01" || r.Seconds != 10 || r.EstimatedCents != 7 || len(r.Issues) != 0 {
		t.Fatalf("rollover %+v", r)
	}
}

func TestAIRetentionRemovesContentButKeepsHistory(t *testing.T) {
	env := newTranscriptEnv(t, true)
	id := env.recordedCall("retention", 10*time.Second)
	env.clock.Add(10 * time.Second)
	e := env.eng
	j := e.ClaimTranscriptJob(context.Background(), 0)
	if j == nil {
		t.Fatal("missing job")
	}
	if err := e.TranscriptResult(j.JobID, testResult()); err != nil {
		t.Fatal(err)
	}
	if _, err := e.PatchTranscript(id, contract.TranscriptPatchRequest{Regenerate: true}); err != nil {
		t.Fatal(err)
	}
	e.mu.Lock()
	h := e.state.HistoryRecordFor(id)
	h.Assistant = &contract.HistoryAssistant{Outcome: contract.AssistantMessageTaken, Message: &contract.AssistantMessage{Reason: "Test"}}
	e.mu.Unlock()
	for _, days := range []int{90, 30} {
		if _, err := e.PatchSettings(env.devID, contract.PatchSettingsRequest{Version: ptr(e.Settings().Version), AI: &contract.AISettingsPatch{RetentionDays: ptr(days)}}); err != nil {
			t.Fatal(err)
		}
		entry := e.ListHistory(env.devID, contract.HistoryQuery{}).Entries[0]
		if entry.ContentExpiresAt == nil || !entry.ContentExpiresAt.Equal(entry.EndedAt.Add(time.Duration(days)*24*time.Hour)) {
			t.Fatalf("wrong cache deadline for %d days", days)
		}
	}
	env.clock.Add(8 * 24 * time.Hour)
	patch := contract.PatchSettingsRequest{Version: ptr(e.Settings().Version), AI: &contract.AISettingsPatch{RetentionDays: ptr(7)}}
	if _, err := e.PatchSettings(env.devID, patch); err != nil {
		t.Fatal(err)
	}
	if e.TranscriptJobCount() != 0 {
		t.Fatal("summary could return after expiry")
	}
	if _, err := e.GetTranscript(id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("transcript still readable")
	}
	if _, err := os.Stat(filepath.Join(env.dir, "state", "transcripts", string(id)+".json")); !os.IsNotExist(err) {
		t.Fatal("file remains")
	}
	rows := e.ListHistory(env.devID, contract.HistoryQuery{}).Entries
	if len(rows) != 1 || rows[0].ContentExpiresAt != nil || rows[0].Transcript != "" || rows[0].Summary != "" || rows[0].Assistant.Message != nil {
		t.Fatal("wrong expired history")
	}
}

func TestAISearchRejectsExpiredMatchAtResponse(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 10, 0, 0, 0, time.UTC)}
	env := newTestHarness(t, func(c *Config) { c.Now = clock.Now })
	e := env.eng
	addSearchRecord(t, e, clock.Now(), 1, nil, "afspraak")
	if _, err := e.PatchSettings("", contract.PatchSettingsRequest{Version: ptr(int64(0)), AI: &contract.AISettingsPatch{RetentionDays: ptr(7)}}); err != nil {
		t.Fatal(err)
	}
	matches, _ := e.historySearchCandidates(nil)
	if len(matches) != 1 {
		t.Fatal("missing candidate")
	}
	clock.Add(7 * 24 * time.Hour)
	if got := e.historySearchEntries("", matches); len(got) != 0 {
		t.Fatal("search returned a match after expiry")
	}
	if entries := e.ListHistory("", contract.HistoryQuery{}).Entries; len(entries) != 1 || entries[0].Transcript != "" {
		t.Fatal("call history was lost or content survived")
	}
}

func TestAIProviderOutageDoesNotStealTheLine(t *testing.T) {
	env := newAssistantEnv(t, nil)
	e := env.eng
	env.ast.prepareErr = context.DeadlineExceeded
	dev := env.and.Device.DeviceID
	if _, err := e.PatchSettings(dev, contract.PatchSettingsRequest{Version: ptr(e.Settings().Version), AI: &contract.AISettingsPatch{UnknownRule: ptr(contract.RuleAssistant)}}); err != nil {
		t.Fatal(err)
	}
	known := env.callIDs()
	env.simulateInbound("outage", "+31612345678")
	outage := env.newCallID("outage", known)
	env.waitState(outage, contract.StateEnded)
	if !slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("missed failure")
	}
	if c := env.callFor("outage"); c.Assistant != nil || c.EndReason != contract.EndAssistantFailed {
		t.Fatalf("failure before answer %s", c.EndReason)
	}
	if h := env.history(outage); h.Outcome != contract.OutcomeMissed {
		t.Fatalf("failure before answer recorded as %s", h.Outcome)
	}
	env.ast.mu.Lock()
	env.ast.prepareErr = nil
	env.ast.mu.Unlock()
	known = env.callIDs()
	env.simulateInbound("recovered", "+31612345678")
	s := env.session()
	env.running(s)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(env.newCallID("recovered", known), contract.StateEnded)
	if slices.Contains(e.AIStatus().Issues, "openai_unavailable") {
		t.Fatal("successful session did not clear the warning")
	}
}

func TestAIWarningsAndCostSurviveRestart(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 16, 11, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, err := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI:      &contract.AISettingsPatch{BudgetCents: ptr(100), RateCentsPerMinute: ptr(40)},
	}); err != nil {
		t.Fatal(err)
	}
	e.recordOpenAI(2*time.Minute, true)
	e.checkAI()
	e.Close()

	next := newLineEnv(t, dir, nil, clock)
	if got := next.eng.AIStatus(); got.EstimatedCents != 80 || !slices.Equal(got.Issues, []string{"openai_unavailable", "budget_warning"}) {
		t.Fatalf("lost usage or warnings after restart: %+v", got)
	}
	next.eng.checkAI()
	next.eng.PushWait()
	if len(next.serverPushes()) != 0 {
		t.Fatal("duplicate AI alerts after restart")
	}
}

func TestAISummaryWarningClearsAfterRetry(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("summary-retry", 10*time.Second)
	env.clock.Add(10 * time.Second)
	audio := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if audio == nil || env.eng.TranscriptResult(audio.JobID, transcriptOnly()) != nil {
		t.Fatal("expected a stored transcript")
	}
	for attempt := 1; attempt <= 2; attempt++ {
		job := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
		if job == nil || job.Kind != contract.WorkerJobKindSummary || env.eng.TranscriptFailure(job.JobID, contract.WorkerFailSummarizeFailed) != nil {
			t.Fatal("expected just a summary job")
		}
		env.restart()
		if slices.Contains(env.eng.AIStatus().Issues, "summaries_failing") != (attempt == 2) {
			t.Fatalf("wrong warning after failure %d", attempt)
		}
		env.clock.Add(time.Duration(attempt) * contract.WorkerRetryDelay)
	}
	job := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if job == nil || job.CallID != id || env.eng.TranscriptResult(job.JobID, summaryOnly()) != nil {
		t.Fatal("summary retry failed")
	}
	env.restart()
	if slices.Contains(env.eng.AIStatus().Issues, "summaries_failing") {
		t.Fatal("summary warning survived a successful retry")
	}
}
