package engine

import (
	"slices"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Only aggregate time on the live bridge is counted. No caller identifiers,
// prompt text, API keys or per-call usage records are retained for billing.
func (e *Engine) recordOpenAI(elapsed time.Duration, failed bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	now := e.now().In(contract.SettingsLocation())
	a := &e.state.AIUsage
	prevFailed := a.OpenAIFailed
	month := now.Format("2006-01")
	if month != a.Month {
		a.Month = month
		a.Milliseconds = 0
	}
	start := time.Date(now.Year(), now.Month(), 1, 0, 0, 0, 0, now.Location())
	a.Milliseconds += max(0, min(elapsed, now.Sub(start)).Milliseconds())
	a.OpenAIFailed = failed
	e.openaiHealthSeq++
	if !failed {
		e.openaiLastProbeCategory = ""
	}
	if failed && !prevFailed {
		e.log.Warn("openai availability degraded", "openai_probe_source", "live", "live_ms", elapsed.Milliseconds())
	} else if !failed && prevFailed {
		e.log.Info("openai availability recovered", "openai_probe_source", "live", "live_ms", elapsed.Milliseconds())
	}
	e.wakeOpenAIWatchLocked(false)
	e.saveAsyncLocked("OpenAI usage", store.DomainState)
}

// summaryResultLocked tracks consecutive failures, including failed refreshes.
// A successful summary clears the warning even when it came from the fallback model.
func (e *Engine) summaryResultLocked(success bool) {
	a := &e.state.AIUsage
	if success {
		a.SummaryFailures = 0
	} else {
		a.SummaryFailures = min(2, a.SummaryFailures+1)
	}
	e.markDirtyLocked(store.DomainState)
}

func (e *Engine) AIStatus() contract.AIStatus {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.aiStatusLocked(e.now())
}

func (e *Engine) aiStatusLocked(now time.Time) contract.AIStatus {
	a := e.state.AIUsage
	settings := e.state.Settings.AI
	report := contract.AIStatus{Month: now.In(contract.SettingsLocation()).Format("2006-01"), Issues: []string{}}
	if report.Month == a.Month {
		report.Seconds = a.Milliseconds / 1000
		report.EstimatedCents = (a.Milliseconds*int64(settings.RateCentsPerMinute) + 30000) / 60000
	}
	if a.OpenAIFailed || e.state.Settings.Receptionist.Enabled && !e.AssistantReady() {
		report.Issues = append(report.Issues, "openai_unavailable")
	}
	if stalled, _ := e.transcriptionStalledLocked(now); stalled {
		report.Issues = append(report.Issues, "transcription_stalled")
	}
	if a.SummaryFailures >= 2 {
		report.Issues = append(report.Issues, "summaries_failing")
	}
	if settings.BudgetCents > 0 && report.EstimatedCents*5 >= int64(settings.BudgetCents)*4 {
		report.Issues = append(report.Issues, "budget_warning")
	}
	return report
}

// Run on the existing line-watch clock. Keep AI issues independent of
// telephone availability. Quiet hours defer notices that are still relevant.
func (e *Engine) checkAI() {
	e.mu.Lock()
	now := e.now()
	e.updateWorkerDiagLocked(now)
	if contract.QuietHoursActive(e.state.Settings.QuietHours, now) {
		e.mu.Unlock()
		return
	}
	status := e.aiStatusLocked(now)
	a := &e.state.AIUsage
	if slices.Equal(a.Announced, status.Issues) && (a.AlertMonth == status.Month || len(status.Issues) == 0) {
		e.mu.Unlock()
		return
	}
	var changes []contract.ServerChange
	for _, issue := range status.Issues {
		if !slices.Contains(a.Announced, issue) || issue == "budget_warning" && a.AlertMonth != status.Month {
			changes = append(changes, contract.ServerChange(issue))
		}
	}
	targets := notifyTargets(e.enabledDevicesLocked(), contract.PushServerChanged)
	if len(targets) == 0 && len(changes) > 0 {
		e.mu.Unlock()
		return
	}
	a.Announced = status.Issues
	a.AlertMonth = status.Month
	e.saveAsyncLocked("AI warnings", store.DomainState)
	e.mu.Unlock()
	for _, change := range changes {
		msg := contract.NewServerChangedPush(change, now)
		for _, target := range targets {
			e.push.Enqueue(e.baseCtx, target, msg, nil)
		}
	}
}

func contentExpiresAt(h *store.HistoryRecord, days int) time.Time {
	hasMessage := h.Assistant != nil && h.Assistant.Message != nil
	if days == 0 || days >= 90 || h.Transcript == "" && h.Summary == "" && !hasMessage {
		return noPruneDeadline
	}
	return h.EndedAt.Add(time.Duration(days) * 24 * time.Hour)
}

// Keep the ordinary Recents entry. Forget the text and all work capable
// of bringing it back, including a summary already claimed by the worker.
func (e *Engine) expireContentLocked(now time.Time) {
	days := e.state.Settings.AI.RetentionDays
	var files []contract.CallID
	for _, h := range e.state.History {
		if now.Before(contentExpiresAt(h, days)) {
			continue
		}
		h.Summary = ""
		h.Transcript = ""
		if h.Assistant != nil && h.Assistant.Message != nil {
			h.Assistant.Message = nil
			h.Assistant.Outcome = contract.AssistantNoMessage
		}
		if j := e.state.TranscriptJobFor(h.CallID); j != nil {
			delete(e.state.TranscriptJobs, j.ID)
			e.queueRecordingDeletes(j.Recordings())
			e.markDirtyLocked(store.DomainState)
		}
		if e.transcriptIDs[h.CallID] {
			files = append(files, h.CallID)
		}
		e.markDirtyLocked(store.DomainHistory)
	}
	e.deleteTranscriptFilesLocked(files)
}
