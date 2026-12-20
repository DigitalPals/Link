package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// jobError binds a fixed WorkerFailReason to a privacy-safe diagnostic detail.
type jobError struct {
	Reason contract.WorkerFailReason
	Op     string
	Err    error
}

func newJobError(reason contract.WorkerFailReason, op string, err error) *jobError {
	return &jobError{Reason: reason, Op: op, Err: err}
}

func (e *jobError) Error() string {
	if e.Err != nil {
		return fmt.Sprintf("%s (%s): %v", e.Op, e.Reason, e.Err)
	}
	return fmt.Sprintf("%s (%s)", e.Op, e.Reason)
}

func (e *jobError) Unwrap() error { return e.Err }

func failReasonOf(err error) contract.WorkerFailReason {
	var je *jobError
	if errors.As(err, &je) {
		return je.Reason
	}
	return contract.WorkerFailInternal
}

var defaultBackoffSchedule = []time.Duration{
	2 * time.Second,
	4 * time.Second,
	8 * time.Second,
	16 * time.Second,
	30 * time.Second,
	60 * time.Second,
}

var resultRetryDelays = []time.Duration{
	1 * time.Second,
	3 * time.Second,
	6 * time.Second,
}

const defaultHeartbeatInterval = 30 * time.Second

// worker runs the sequential claim -> process -> submit loop.
type worker struct {
	client            LinkClient
	transcriber       Transcriber
	summarizer        Summarizer
	workDir           string
	language          string
	claimWaitS        int
	heartbeatInterval time.Duration // 0: defaultHeartbeatInterval; < 0: disabled
	backoff           []time.Duration
	resultRetry       []time.Duration
	sleep             func(ctx context.Context, d time.Duration) error
	log               *slog.Logger
}

func (w *worker) heartbeatEvery() time.Duration {
	if w.heartbeatInterval < 0 {
		return 0
	}
	if w.heartbeatInterval > 0 {
		return w.heartbeatInterval
	}
	return defaultHeartbeatInterval
}

func (w *worker) backoffSteps() []time.Duration {
	if len(w.backoff) > 0 {
		return w.backoff
	}
	return defaultBackoffSchedule
}

func (w *worker) resultRetrySteps() []time.Duration {
	if len(w.resultRetry) > 0 {
		return w.resultRetry
	}
	return resultRetryDelays
}

func (w *worker) wait(ctx context.Context, d time.Duration) error {
	if w.sleep != nil {
		return w.sleep(ctx, d)
	}
	if d <= 0 {
		return ctx.Err()
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// cleanStaleJobDirs removes leftover job-* subdirectories in workDir from an
// earlier crash. Non-job files in workDir are left untouched.
func (w *worker) cleanStaleJobDirs() {
	entries, err := os.ReadDir(w.workDir)
	if err != nil {
		return
	}
	removed := 0
	for _, e := range entries {
		if e.IsDir() && strings.HasPrefix(e.Name(), "job-") {
			if err := os.RemoveAll(filepath.Join(w.workDir, e.Name())); err == nil {
				removed++
			}
		}
	}
	if removed > 0 {
		w.log.Info("removed leftover work directories from an earlier run", "count", removed)
	}
}

// Run loops claiming and processing one job at a time until ctx is cancelled.
func (w *worker) Run(ctx context.Context) error {
	w.cleanStaleJobDirs()

	backoffIdx := 0
	steps := w.backoffSteps()

	for {
		if ctx.Err() != nil {
			w.log.Info("worker shutting down")
			return nil
		}

		job, err := w.client.Claim(ctx, w.claimWaitS)
		if err != nil {
			if ctx.Err() != nil {
				w.log.Info("worker shutting down")
				return nil
			}
			delay := steps[backoffIdx]
			if backoffIdx < len(steps)-1 {
				backoffIdx++
			}
			if ra := retryAfterFrom(err); ra > delay {
				delay = ra
			}
			w.log.Warn("claim failed; waiting to retry", "error", safeErrorText(err), "wait", delay.String())
			if w.wait(ctx, delay) != nil {
				w.log.Info("worker shutting down")
				return nil
			}
			continue
		}

		backoffIdx = 0
		if job == nil {
			// 204 No Content: no job ready during wait_s; poll again.
			continue
		}

		w.handleJob(ctx, *job)
	}
}

// handleJob processes one claimed job inside a private 0700 work directory and
// always removes the directory before returning.
func (w *worker) handleJob(ctx context.Context, job contract.WorkerJob) {
	started := time.Now()
	w.log.Info("job claimed",
		"job_id", job.JobID,
		"call_id", job.CallID,
		"kind", job.Kind,
		"direction", job.Direction,
		"duration_s", job.DurationS,
		"tracks", len(job.Tracks),
	)

	stopHeartbeat := w.startJobHeartbeat(ctx, job.JobID)
	defer stopHeartbeat()

	jobDir, err := createPrivateJobDir(w.workDir, job.JobID)
	if err != nil {
		w.log.Error("cannot create job work directory", "job_id", job.JobID, "call_id", job.CallID, "error", safeErrorText(err))
		w.reportFailure(ctx, job, contract.WorkerFailInternal)
		return
	}
	defer func() {
		if rerr := os.RemoveAll(jobDir); rerr != nil {
			w.log.Warn("failed to delete job work directory", "job_id", job.JobID, "error", safeErrorText(rerr))
		}
	}()

	// Step 1: download every track.
	dlStart := time.Now()
	trackFiles := make(map[contract.WorkerTrack]string, len(job.Tracks))
	for _, tr := range job.Tracks {
		dest := filepath.Join(jobDir, string(tr)+".wav")
		if err := w.client.DownloadTrack(ctx, job.JobID, tr, dest); err != nil {
			if ctx.Err() != nil {
				w.log.Info("job interrupted by shutdown during download", "job_id", job.JobID, "call_id", job.CallID)
				return
			}
			reason := failReasonOf(err)
			w.log.Error("track download failed", "job_id", job.JobID, "call_id", job.CallID, "track", tr, "reason", reason)
			w.reportFailure(ctx, job, reason)
			return
		}
		trackFiles[tr] = dest
	}
	dlElapsed := time.Since(dlStart)

	// Step 2: transcribe, merge, and summarize.
	var res contract.WorkerResultRequest
	var timings pipelineTimings
	if job.Kind == contract.WorkerJobKindSummary {
		start := time.Now()
		res, err = w.resummarize(ctx, job.Direction, job.Source, jobDir)
		timings.llama = time.Since(start)
	} else {
		// Hints belong only to this claim. Never leave a previous snapshot
		// on the long-lived worker after the user removes a term.
		local := *w
		local.transcriber = withVocabulary(w.transcriber, job.Vocabulary)
		if job.TranscriptFirst {
			// Post the text now; Link queues the summary as its own job.
			local.summarizer = nil
		}
		res, timings, err = local.processLocalTracks(ctx, job.Direction, job.Tracks, trackFiles, jobDir)
	}
	if err != nil {
		if ctx.Err() != nil {
			w.log.Info("job interrupted by shutdown", "job_id", job.JobID, "call_id", job.CallID)
			return
		}
		reason := failReasonOf(err)
		w.log.Error("job processing failed", "job_id", job.JobID, "call_id", job.CallID, "reason", reason, "detail", safeErrorText(err))
		w.reportFailure(ctx, job, reason)
		return
	}

	// Step 3: post result (retrying brief transient HTTP failures so GPU work
	// isn't lost to a quick hiccup).
	if err := w.postResultWithRetry(ctx, job.JobID, res); err != nil {
		if ctx.Err() != nil {
			w.log.Info("job interrupted by shutdown while posting result", "job_id", job.JobID, "call_id", job.CallID)
			return
		}
		w.log.Error("failed to post job result", "job_id", job.JobID, "call_id", job.CallID, "error", safeErrorText(err))
		// A result Link will never take counts as a failed attempt, so the
		// job doesn't come back at every lease. On a network failure (or a
		// refused token, or a job that is gone) the server's lease lets the
		// job be retried once Link is back.
		if resultRefusedForGood(err) {
			w.reportFailure(ctx, job, contract.WorkerFailInternal)
		}
		return
	}

	w.log.Info("job completed",
		"job_id", job.JobID,
		"call_id", job.CallID,
		"language", res.Language,
		"segments", len(res.Segments),
		"summary_chars", len([]rune(res.Summary)),
		"stt_model", res.Models.STT,
		"llm_model", res.Models.LLM,
		"download_ms", dlElapsed.Milliseconds(),
		"whisper_ms", timings.whisper.Milliseconds(),
		"llama_ms", timings.llama.Milliseconds(),
		"total_ms", time.Since(started).Milliseconds(),
	)
}

type pipelineTimings struct {
	whisper time.Duration
	llama   time.Duration
}

// processLocalTracks runs whisper on each track, merges segments by time, and
// runs llama summarization when any speech was detected. Without a
// summarizer (a transcript-first job), it leaves the summary to Link's
// later summary job (summary_later).
func (w *worker) processLocalTracks(
	ctx context.Context,
	direction contract.Direction,
	tracks []contract.WorkerTrack,
	trackFiles map[contract.WorkerTrack]string,
	jobDir string,
) (contract.WorkerResultRequest, pipelineTimings, error) {
	var timings pipelineTimings

	whisperStart := time.Now()
	perTrack := make([]TrackTranscript, 0, len(tracks))
	var prior []contract.WorkerSegment
	for _, tr := range tracks {
		wavPath := trackFiles[tr]
		trunner := withCallContext(w.transcriber, prior)
		tt, err := trunner.Transcribe(ctx, tr, wavPath, jobDir)
		if err != nil {
			return contract.WorkerResultRequest{}, timings, err
		}
		perTrack = append(perTrack, tt)
		prior = append(prior, tt.Segments...)
	}
	timings.whisper = time.Since(whisperStart)

	language, merged := mergeTrackTranscripts(perTrack, w.language)

	summary := ""
	llmModel := ""
	if len(merged) > 0 && w.summarizer != nil {
		llamaStart := time.Now()
		var err error
		summary, llmModel, err = w.summarizer.Summarize(ctx, language, direction, merged, jobDir)
		timings.llama = time.Since(llamaStart)
		if err != nil {
			return contract.WorkerResultRequest{}, timings, err
		}
	}

	res := contract.WorkerResultRequest{
		Language: language,
		Segments: merged,
		Summary:  summary,
		Models: contract.WorkerModels{
			STT: w.transcriber.ModelName(),
			LLM: llmModel,
		},
		SummaryLater: len(merged) > 0 && w.summarizer == nil,
	}
	if fe := res.Validate(); fe != nil {
		return contract.WorkerResultRequest{}, timings, newJobError(contract.WorkerFailInternal, "validate result", fe)
	}
	return res, timings, nil
}

func (w *worker) postResultWithRetry(ctx context.Context, jobID contract.JobID, res contract.WorkerResultRequest) error {
	err := w.client.PostResult(ctx, jobID, res)
	if err == nil {
		return nil
	}
	for _, delay := range w.resultRetrySteps() {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		var he *httpStatusError
		if errors.As(err, &he) && !he.retryable() {
			return err
		}
		if errors.Is(err, errPinMismatch) || errors.Is(err, errUnauthorized) || errors.Is(err, errForbidden) ||
			errors.Is(err, errResultInvalid) || errors.Is(err, errResultTooLarge) {
			return err
		}
		if ra := retryAfterFrom(err); ra > delay {
			delay = ra
		}
		if w.wait(ctx, delay) != nil {
			return ctx.Err()
		}
		if err = w.client.PostResult(ctx, jobID, res); err == nil {
			return nil
		}
	}
	return err
}

// resultRefusedForGood reports whether posting a result failed in a way
// that sending it again can't fix: it is invalid or too large here, or
// Link refused it with a 4xx other than 401, 403 (the worker's own access)
// and 404 (the job is gone).
func resultRefusedForGood(err error) bool {
	if errors.Is(err, errResultInvalid) || errors.Is(err, errResultTooLarge) {
		return true
	}
	var he *httpStatusError
	if !errors.As(err, &he) || he.retryable() {
		return false
	}
	switch he.StatusCode {
	case http.StatusUnauthorized, http.StatusForbidden, http.StatusNotFound:
		return false
	}
	return he.StatusCode >= 400 && he.StatusCode < 500
}

func (w *worker) reportFailure(ctx context.Context, job contract.WorkerJob, reason contract.WorkerFailReason) {
	if ctx.Err() != nil {
		return
	}
	if err := w.client.PostFail(ctx, job.JobID, reason); err != nil {
		w.log.Warn("failed to report job failure", "job_id", job.JobID, "reason", reason, "error", safeErrorText(err))
	}
}

// startJobHeartbeat periodically reports busy liveness for jobID while the job
// runs so Link distinguishes active processing from a crashed worker. The
// returned stop function waits for the goroutine to exit. A 404 disables
// heartbeats for this job only: the server can upgrade between two successful
// polls, without a network error to tell us to retry.
func (w *worker) startJobHeartbeat(ctx context.Context, jobID contract.JobID) func() {
	hb, ok := w.client.(heartbeatClient)
	interval := w.heartbeatEvery()
	if !ok || interval <= 0 || !jobID.Valid() {
		return func() {}
	}
	log := w.log
	hbCtx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		t := time.NewTicker(interval)
		defer t.Stop()
		failing := false
		for {
			select {
			case <-hbCtx.Done():
				return
			case <-t.C:
				err := hb.Heartbeat(hbCtx, contract.WorkerStateBusy, jobID)
				if hbCtx.Err() != nil {
					return
				}
				if err == nil {
					if failing {
						failing = false
						log.Info("worker heartbeat recovered")
					}
					continue
				}
				var he *httpStatusError
				if errors.As(err, &he) && he.StatusCode == http.StatusNotFound {
					log.Info("server does not support worker heartbeat; continuing without heartbeats")
					return
				}
				if !failing {
					failing = true
					category := "transport"
					switch {
					case he != nil:
						category = "http"
					case errors.Is(err, errUnauthorized), errors.Is(err, errForbidden):
						category = "authorization"
					case errors.Is(err, errPinMismatch):
						category = "certificate"
					case errors.Is(err, context.DeadlineExceeded):
						category = "timeout"
					}
					log.Warn("worker heartbeat failed", "heartbeat_error_category", category)
				}
			}
		}
	}()
	return func() {
		cancel()
		<-done
	}
}

func createPrivateJobDir(workDir string, jobID contract.JobID) (string, error) {
	if err := os.MkdirAll(workDir, 0o750); err != nil {
		return "", err
	}
	prefix := "job-"
	if jobID != "" {
		prefix = fmt.Sprintf("job-%s-", jobID)
	}
	dir, err := os.MkdirTemp(workDir, prefix)
	if err != nil {
		return "", err
	}
	if err := os.Chmod(dir, 0o700); err != nil {
		_ = os.RemoveAll(dir)
		return "", err
	}
	return dir, nil
}

// safeErrorText reduces an error to a single-line fixed-or-safe message so
// network or TLS errors can be logged without leaking secrets or multiline junk.
func safeErrorText(err error) string {
	if err == nil {
		return ""
	}
	if errors.Is(err, errPinMismatch) {
		return errPinMismatch.Error()
	}
	if errors.Is(err, errUnauthorized) {
		return errUnauthorized.Error()
	}
	if errors.Is(err, errForbidden) {
		return errForbidden.Error()
	}
	var he *httpStatusError
	if errors.As(err, &he) {
		// Code comes from the response body. Log only known wire values.
		if !slices.Contains(contract.AllErrorCodes, he.Code) {
			return fmt.Sprintf("%s: HTTP %d", he.Op, he.StatusCode)
		}
		return he.Error()
	}
	var ce *contextExceededError
	if errors.As(err, &ce) {
		return ce.Error()
	}
	if errors.Is(err, errEmptySummary) {
		return errEmptySummary.Error()
	}
	var fb *llamaServerFallbackError
	if errors.As(err, &fb) {
		return fb.safeReason
	}
	var je *jobError
	if errors.As(err, &je) {
		return fmt.Sprintf("%s: %s", je.Op, je.Reason)
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "timed out"
	}
	if errors.Is(err, context.Canceled) {
		return "cancelled"
	}
	// Unknown errors may repeat input or output. Truncation cannot redact it.
	return "internal error"
}

// A refresh uses text only. Send back no speech segments so an older job
// can never replace an edit or change a speaker or timestamp.
func (w *worker) resummarize(ctx context.Context, direction contract.Direction, src *contract.TranscriptResponse, dir string) (contract.WorkerResultRequest, error) {
	segments := make([]contract.WorkerSegment, len(src.Segments))
	for i, s := range src.Segments {
		segments[i] = contract.WorkerSegment{Track: contract.WorkerTrack(s.Speaker), StartMS: s.StartMS, EndMS: s.EndMS, Text: s.Text}
	}
	summary, model, err := w.summarizer.Summarize(ctx, src.Language, direction, segments, dir)
	if err != nil {
		return contract.WorkerResultRequest{}, err
	}
	return contract.WorkerResultRequest{Language: src.Language, Segments: []contract.WorkerSegment{}, Summary: summary, Models: contract.WorkerModels{STT: "saved", LLM: model}}, nil
}
