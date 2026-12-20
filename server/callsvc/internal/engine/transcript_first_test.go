package engine

import (
	"context"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func transcriptOnly() contract.WorkerResultRequest {
	r := testResult()
	r.Summary, r.Models.LLM, r.SummaryLater = "", "", true
	return r
}

func summaryOnly() contract.WorkerResultRequest {
	return contract.WorkerResultRequest{Language: "nl", Segments: []contract.WorkerSegment{},
		Summary: "Alex verzette zijn afspraak. Dinsdag om tien uur.", Models: contract.WorkerModels{STT: "saved", LLM: "gemma-4-31b"}}
}

var newWorker = WorkerFeatures{Corrections: true, TranscriptFirst: true}

// TestTranscriptFirstPostsTextThenSummary: a negotiated worker gets
// transcript_first; its transcript is ready at once, the audio is deleted,
// and the summary is a summary job of its own whose failures leave the
// text alone. Older workers never see the field or the summary job.
func TestTranscriptFirstPostsTextThenSummary(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("trunk-first", 40*time.Second)
	env.clock.Add(10 * time.Second)

	if j := env.eng.ClaimForWorker(ctx, 0, true); j == nil || j.TranscriptFirst {
		t.Fatal("a worker without the header got transcript_first", j)
	}
	env.clock.Add(contract.WorkerLeaseDuration)
	j := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if j == nil || !j.TranscriptFirst || j.Validate() != nil {
		t.Fatal("no transcript-first job", j)
	}
	if err := env.eng.TranscriptResult(j.JobID, transcriptOnly()); err != nil {
		t.Fatal(err)
	}
	tr, err := env.eng.GetTranscript(id)
	if err != nil || tr.State != contract.TranscriptReady || tr.Summary != "" || !tr.SummaryPending || len(tr.Segments) != 2 {
		t.Fatal("transcript not readable at once", tr, err)
	}
	waitFor(t, "audio deleted", func() bool { return len(env.rec.deletedNames()) == 2 })
	if err := env.eng.TranscriptResult(j.JobID, transcriptOnly()); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("a repeated transcript was taken", err)
	}

	if env.eng.ClaimForWorker(ctx, 0, false) != nil {
		t.Fatal("an audio-only worker got the summary job")
	}
	s := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if s == nil || s.Kind != contract.WorkerJobKindSummary || s.TranscriptFirst || s.DurationS != 40 || s.Validate() != nil {
		t.Fatal("no summary job", s)
	}
	// The summary is retried alone; the text stays readable meanwhile.
	if err := env.eng.TranscriptFailure(s.JobID, contract.WorkerFailSummarizeFailed); err != nil {
		t.Fatal(err)
	}
	if tr, err := env.eng.GetTranscript(id); err != nil || tr.State != contract.TranscriptReady || !tr.SummaryPending {
		t.Fatal("a summary failure touched the transcript", tr, err)
	}
	env.clock.Add(contract.WorkerRetryDelay)
	s = env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if s == nil || s.Kind != contract.WorkerJobKindSummary {
		t.Fatal("summary not retried", s)
	}
	if err := env.eng.TranscriptResult(s.JobID, summaryOnly()); err != nil {
		t.Fatal(err)
	}
	env.restart()
	tr, err = env.eng.GetTranscript(id)
	if err != nil || tr.Summary != summaryOnly().Summary || tr.SummaryPending || tr.Segments[0].Text != testResult().Segments[0].Text {
		t.Fatal("summary not stored", tr, err)
	}
	if got := env.eng.state.HistoryRecordFor(id).Summary; got != "Alex verzette zijn afspraak." {
		t.Fatal(got)
	}
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("jobs left")
	}
}

// TestTranscriptFirstEditsAndDeletesWin: an edit made while the summary
// job runs replaces it, and a delete drops it; the late summary is refused
// either way and never brings back old text or a deleted call.
func TestTranscriptFirstEditsAndDeletesWin(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("trunk-first-edit", 10*time.Second)
	env.clock.Add(10 * time.Second)
	j := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if err := env.eng.TranscriptResult(j.JobID, transcriptOnly()); err != nil {
		t.Fatal(err)
	}
	running := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if running == nil || running.Kind != contract.WorkerJobKindSummary {
		t.Fatal("no summary job", running)
	}
	i := 0
	p := contract.TranscriptPatchRequest{Index: &i, Expected: testResult().Segments[0].Text, Text: "Tandartspraktijk De Linden, goedemiddag."}
	if _, err := env.eng.PatchTranscript(id, p); err != nil {
		t.Fatal(err)
	}
	if err := env.eng.TranscriptResult(running.JobID, summaryOnly()); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("a summary of the old text was taken", err)
	}
	next := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	if next == nil || next.Source.Segments[0].Text != p.Text || next.DurationS != 6 {
		t.Fatal("the edit's summary job is missing", next)
	}
	if err := env.eng.DeleteHistory(env.devID, contract.HistoryDeleteRequest{CallIDs: []contract.CallID{id}}); err != nil {
		t.Fatal(err)
	}
	if err := env.eng.TranscriptResult(next.JobID, summaryOnly()); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("a summary brought back a deleted call", err)
	}
	if _, err := env.eng.GetTranscript(id); err == nil {
		t.Fatal("deleted transcript readable")
	}
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("jobs left")
	}
}

// TestTranscriptFirstSilentCall: no speech, no summary job.
func TestTranscriptFirstSilentCall(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("trunk-first-silent", 10*time.Second)
	env.clock.Add(10 * time.Second)
	j := env.eng.ClaimWorkerJob(ctx, 0, newWorker)
	r := contract.WorkerResultRequest{Language: "nl", Segments: []contract.WorkerSegment{}, Models: contract.WorkerModels{STT: "whisper-large-v3"}}
	if err := env.eng.TranscriptResult(j.JobID, r); err != nil {
		t.Fatal(err)
	}
	if tr, err := env.eng.GetTranscript(id); err != nil || tr.State != contract.TranscriptReady || tr.SummaryPending || env.eng.TranscriptJobCount() != 0 {
		t.Fatal("silent call", tr, err)
	}
}

// TestClaimOrderShortestFirstWithoutStarvation: shorter work goes first;
// a job waiting jobStarvationAge goes before every shorter one.
func TestClaimOrderShortestFirstWithoutStarvation(t *testing.T) {
	now := time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)
	job := func(id string, d int, age time.Duration, summary bool) *store.TranscriptJob {
		return &store.TranscriptJob{ID: contract.JobID(id), DurationS: d, QueuedAt: now.Add(-age), SummaryOnly: summary}
	}
	jobs := []*store.TranscriptJob{
		job("a-long-old", 3600, 19*time.Minute, false),
		job("b-long-starved", 1800, 21*time.Minute, false),
		job("c-short", 30, time.Minute, false),
		job("d-summary", 30, 2*time.Minute, true),
		job("e-oldest-starved", 7200, time.Hour, false),
		job("f-medium", 300, 0, false),
	}
	claimOrder(jobs, now)
	want := []string{"e-oldest-starved", "b-long-starved", "d-summary", "c-short", "f-medium", "a-long-old"}
	for i, j := range jobs {
		if string(j.ID) != want[i] {
			t.Fatalf("position %d is %s, want order %v", i, j.ID, want)
		}
	}
	// A minute later the long job waited long enough too.
	claimOrder(jobs, now.Add(time.Minute))
	if jobs[2].ID != "a-long-old" {
		t.Fatalf("a starved job still waits: %s", jobs[2].ID)
	}
}

// TestClaimPrefersShorterCalls: against the engine, a short call queued
// after a long one is handed out first.
func TestClaimPrefersShorterCalls(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	long := env.recordedCall("trunk-long", 10*time.Minute)
	short := env.recordedCall("trunk-short", 5*time.Second)
	env.clock.Add(10 * time.Second)
	if j := env.eng.ClaimWorkerJob(ctx, 0, newWorker); j == nil || j.CallID != short {
		t.Fatal("the short call did not go first", j)
	}
	if j := env.eng.ClaimWorkerJob(ctx, 0, newWorker); j == nil || j.CallID != long {
		t.Fatal("the long call is missing", j)
	}
}
