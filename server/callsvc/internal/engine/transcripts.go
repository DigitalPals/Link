package engine

import (
	"context"
	"crypto/subtle"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Call transcripts (docs/transcripts.md, call-service-api.md 4.14, 4.15).
//
// Each call takes its transcribe value from the transcripts setting when
// it is created; the phones may change it for that call (transcribe.go).
// When a call connects with transcribe on, or transcribe is turned on
// while it is connected, two snoop channels on its trunk leg are
// recorded, one per track. When the call ends, a job is
// queued for the worker on the AI guest, which claims it, downloads the two
// tracks and posts a transcript or a fixed failure word. The audio goes
// once the job ends, and in any case after contract.WorkerAudioRetention.
//
// Logs carry call ids, job ids, tracks, states, attempts, fixed words and
// counts: never a transcript, a summary, a number or the worker token.

// DefaultRecordingDir is where Asterisk keeps its stored recordings
// (astspooldir/recording).
const DefaultRecordingDir = "/var/spool/asterisk/recording"

const (
	// defaultTranscriptMinDuration: a recorded call shorter than this gets
	// no transcript, and its audio is deleted at once.
	defaultTranscriptMinDuration = 3 * time.Second
	// defaultRecordingSettle: a new job waits this long, so Asterisk has
	// closed both files when the worker downloads them.
	defaultRecordingSettle = 5 * time.Second
	// defaultTranscriptSweep is how often expired jobs and recordings that
	// belong to no job are cleared.
	defaultTranscriptSweep = time.Hour
	// wavHeaderBytes: a track no longer than its WAV header is empty.
	wavHeaderBytes = 44
	// recordingDeleteQueue bounds the deletions waiting for ARI; past it
	// they are left to the next sweep.
	recordingDeleteQueue = 256
	// jobStarvationAge: a job queued this long ago goes before every
	// shorter job (oldest first), so long calls are never put off for ever.
	jobStarvationAge = 20 * time.Minute
)

// recordingFileExt is the extension Asterisk gives a wav16 recording.
const recordingFileExt = "." + store.RecordingFormat

// workerTokenMessage is the message of a refused worker token.
const workerTokenMessage = "invalid worker token"

// jobGoneMessage is the message of the 404 for a job that is gone.
const jobGoneMessage = "job not found"

// ---------------------------------------------------------------------------
// Start

// initTranscriptsLocked opens the transcript files and makes the jobs, the
// history's transcript states and the files agree after a crash:
//
//   - a job whose call has no history entry is dropped (its audio goes
//     with the next sweep);
//   - an entry with an audio job is pending; a summary refresh stays ready;
//   - a pending entry without a job, and a ready entry without its file,
//     are failed;
//   - a file without a ready entry is deleted.
func (e *Engine) initTranscriptsLocked() {
	e.jobSignal = make(chan struct{})
	e.recordingDeletes = make(chan string, recordingDeleteQueue)
	e.sweepNow = make(chan struct{}, 1)
	e.transcriptIDs = make(map[contract.CallID]bool)
	e.transcripts = store.MemoryTranscripts()
	if e.store != nil {
		files, err := e.store.Transcripts()
		if err != nil {
			e.log.Warn("transcripts: the transcripts directory can't be used; results are refused until it can", "error", err)
			e.transcripts = nil
		} else {
			e.transcripts = files
		}
	}
	if e.transcripts != nil {
		ids, err := e.transcripts.List()
		if err != nil {
			e.log.Warn("transcripts: listing the transcript files failed", "error", err)
		}
		for _, id := range ids {
			e.transcriptIDs[id] = true
		}
	}

	st := e.state
	withJob := make(map[contract.CallID]*store.TranscriptJob, len(st.TranscriptJobs))
	dropped, repaired := 0, 0
	for id, j := range st.TranscriptJobs {
		h := st.HistoryRecordFor(j.CallID)
		if h == nil || withJob[j.CallID] != nil || (j.SummaryOnly && (h.Transcript != contract.TranscriptReady || !e.transcriptIDs[j.CallID])) {
			delete(st.TranscriptJobs, id)
			dropped++
			continue
		}
		withJob[j.CallID] = j
	}
	for _, r := range st.History {
		want := r.Transcript
		switch {
		case withJob[r.CallID] != nil && !withJob[r.CallID].SummaryOnly:
			want = contract.TranscriptPending
		case r.Transcript == contract.TranscriptPending && r.Assistant != nil && e.transcriptIDs[r.CallID]:
			want = contract.TranscriptReady // the assistant's part stays
		case r.Transcript == contract.TranscriptPending:
			want = contract.TranscriptFailed
		case r.Transcript == contract.TranscriptReady && !e.transcriptIDs[r.CallID]:
			want = contract.TranscriptFailed
		}
		if want != r.Transcript {
			r.Transcript = want
			if want != contract.TranscriptReady {
				r.Summary = ""
			}
			repaired++
		}
	}
	var stray []contract.CallID
	for id := range e.transcriptIDs {
		if c := st.Calls[id]; c != nil && c.State.Active() && c.Assistant != nil {
			continue // the assistant's part of a call that is still on
		}
		if r := st.HistoryRecordFor(id); r == nil || r.Transcript != contract.TranscriptReady &&
			!(r.Transcript == contract.TranscriptPending && r.Assistant != nil) {
			stray = append(stray, id)
		}
	}
	e.deleteTranscriptFilesLocked(stray)
	if dropped > 0 {
		e.markDirtyLocked(store.DomainState)
	}
	if repaired > 0 {
		e.markDirtyLocked(store.DomainHistory)
	}
	e.fillSummariesLocked()
	if dropped+repaired+len(stray) > 0 {
		e.log.Warn("transcripts: repaired after a restart", "jobs_dropped", dropped, "entries_repaired", repaired,
			"files_deleted", len(stray))
	}
	e.expireTranscriptJobsLocked(e.now())
}

// fillSummariesLocked gives each entry whose transcript was ready before
// history entries had a summary its summary, once: at the first start
// after the update it reads each such transcript (at most
// contract.MaxHistoryEntries) and marks the history as filled. It logs
// counts only.
func (e *Engine) fillSummariesLocked() {
	if e.state.SummariesFilled || e.transcripts == nil {
		return
	}
	filled, unreadable := 0, 0
	for _, r := range e.state.History {
		if r.Transcript != contract.TranscriptReady || r.Summary != "" || !e.transcriptIDs[r.CallID] {
			continue
		}
		rec, err := e.transcripts.Read(r.CallID)
		if err != nil {
			unreadable++
			continue
		}
		if r.Summary = contract.ShortSummary(rec.Summary); r.Summary != "" {
			filled++
		}
	}
	e.state.SummariesFilled = true
	e.markDirtyLocked(store.DomainHistory)
	if filled+unreadable > 0 {
		e.log.Info("history: summaries filled in", "filled", filled, "unreadable", unreadable)
	}
}

// startTranscriptWork starts the recording deleter and the periodic sweep.
func (e *Engine) startTranscriptWork() {
	e.wg.Add(2)
	go e.runRecordingDeleter()
	go e.runTranscriptSweep()
}

// ---------------------------------------------------------------------------
// Recording

// beginRecordingLocked marks a connected call as recorded from now when
// its own transcribe value is on (not the setting: the call took that when
// it was created). It runs when the call connects, and when transcribe is
// turned on while it is connected (SetCallTranscribe). It returns whether
// the caller must then run spawnSnoops.
func (e *Engine) beginRecordingLocked(c *store.Call) bool {
	if !c.Transcribe || c.Recording != nil || e.cfg.Recorder == nil || c.TrunkChannelID == "" {
		return false
	}
	r := &store.CallRecording{
		StartedAt: e.now(),
		Snoops:    make(map[contract.WorkerTrack]string, len(contract.AllWorkerTracks)),
		Recording: make(map[contract.WorkerTrack]bool, len(contract.AllWorkerTracks)),
	}
	for _, tr := range contract.AllWorkerTracks {
		r.Snoops[tr] = store.SnoopChannelID(c.ID, tr)
	}
	c.Recording = r
	return true
}

// spyFor is the snoop direction that hears a track on the trunk leg: what
// the far end sends in is the other party, what goes out is the owner.
func spyFor(track contract.WorkerTrack) string {
	if track == contract.WorkerTrackOwner {
		return "out"
	}
	return "in"
}

// spawnSnoops creates the two snoop channels of a call in the background.
// Each enters the Stasis application marked "snoop,<call_id>,<track>";
// handleSnoopStart starts its recording.
func (e *Engine) spawnSnoops(callID contract.CallID, trunkChanID string) {
	// Under e.mu, as startAssistantLocked: Close cancels baseCtx and then
	// takes the lock before e.wg.Wait, so no Add can race that Wait.
	e.mu.Lock()
	if e.baseCtx.Err() != nil {
		e.mu.Unlock()
		return
	}
	e.wg.Add(1)
	e.mu.Unlock()
	go func() {
		defer e.wg.Done()
		ctx, cancel := context.WithTimeout(e.baseCtx, 8*time.Second)
		defer cancel()
		for _, tr := range contract.AllWorkerTracks {
			if _, err := e.cfg.Recorder.SnoopChannel(ctx, trunkChanID, snoopParams(callID, tr)); err != nil {
				e.log.Warn("call recording: snoop failed; the call gets no transcript", "call_id", callID, "track", tr, "error", err)
			}
		}
	}()
}

// handleSnoopStart handles a snoop channel entering the Stasis application:
// it records the track when the snoop belongs to a connected, recorded
// call, and hangs it up otherwise. A snoop channel is never a call.
func (e *Engine) handleSnoopStart(ctx context.Context, ch *ari.Channel, args []string) {
	var callID contract.CallID
	var track contract.WorkerTrack
	if len(args) == 3 {
		callID, track = contract.CallID(args[1]), contract.WorkerTrack(args[2])
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	ok := c != nil && recordsNow(c) && c.Recording != nil && c.Recording.Snoops[track] == ch.ID
	if ok && c.Recording.Recording[track] {
		// A repeated StasisStart of a snoop that records already.
		e.mu.Unlock()
		return
	}
	e.mu.Unlock()
	if !ok || e.cfg.Recorder == nil {
		e.log.Warn("hanging up a snoop channel that belongs to no recorded call", "channel_id", ch.ID)
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	err := e.cfg.Recorder.RecordChannel(ctx, ch.ID, ari.RecordParams{
		Name:               store.RecordingName(callID, track),
		Format:             store.RecordingFormat,
		MaxDurationSeconds: int(contract.WorkerMaxRecordingDuration / time.Second),
		IfExists:           "fail",
	})
	if err != nil {
		e.log.Warn("call recording: record failed; the call gets no transcript", "call_id", callID, "track", track, "error", err)
		e.mu.Lock()
		e.voicemailStepLocked(callID, "record")
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	started := false
	e.mu.Lock()
	if c := e.state.Calls[callID]; c != nil && recordsNow(c) && c.Recording != nil {
		if c.Recording.Recording == nil {
			c.Recording.Recording = make(map[contract.WorkerTrack]bool, len(contract.AllWorkerTracks))
		}
		c.Recording.Recording[track] = true
		e.saveAsyncLocked("handleSnoopStart", store.DomainState)
		started = true
		e.voicemailStepLocked(callID, "") // a voicemail's tone waits for both tracks
	}
	e.mu.Unlock()
	if !started {
		// The call ended meanwhile; the sweep deletes the recording.
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	e.log.Info("call recording started", "call_id", callID, "track", track)
}

// finishRecordingLocked ends a recorded call's recording when the call
// ends (after recordHistoryLocked): its snoop channels are hung up, and a
// job is queued when both tracks recorded for at least the minimum and
// the call has a history entry. Otherwise its audio is deleted.
func (e *Engine) finishRecordingLocked(c *store.Call, now time.Time, fx *postEffects) {
	r := c.Recording
	if r == nil {
		return
	}
	// Both requests can be accepted while Asterisk is still waiting to
	// write. A trunk hangup can beat the bridge's cancellation, so never
	// turn time spent waiting for the voicemail tone into a transcript.
	if c.Assistant != nil && c.Assistant.Voicemail && r.StartedAt.IsZero() {
		if vm, _ := e.voicemailLocked(c.ID); vm != nil {
			vm.fail("ended")
		}
		e.abandonVoicemailLocked(c, fx)
		return
	}
	c.Recording = nil
	for _, tr := range contract.AllWorkerTracks {
		if id := r.Snoops[tr]; id != "" {
			fx.hangups = append(fx.hangups, hangupJob{channelID: id, cause: contract.CauseNormalClearing})
		}
	}
	dur := now.UTC().Sub(r.StartedAt)
	minimum := e.cfg.TranscriptMinDuration
	if c.Assistant != nil && c.Assistant.Voicemail {
		// A short request to call back can be the whole message.
		minimum = min(minimum, time.Second)
	}
	why := ""
	switch {
	case !r.Complete():
		why = "incomplete"
	case dur < minimum:
		why = "too_short"
	case e.state.HistoryRecordFor(c.ID) == nil:
		why = "no_history"
	}
	names := make([]string, 0, len(contract.AllWorkerTracks))
	for _, tr := range contract.AllWorkerTracks {
		names = append(names, store.RecordingName(c.ID, tr))
	}
	if why != "" {
		fx.recordingDeletes = append(fx.recordingDeletes, names...)
		e.log.Info("call recording dropped; no transcript", "call_id", c.ID, "reason", why)
		return
	}
	if dur > contract.WorkerMaxRecordingDuration {
		dur = contract.WorkerMaxRecordingDuration
	}
	notBefore := now.UTC().Add(e.cfg.RecordingSettle)
	job := &store.TranscriptJob{
		ID:         contract.NewJobID(),
		CallID:     c.ID,
		Direction:  c.Direction,
		DurationS:  int(dur / time.Second),
		RecordedAt: r.StartedAt,
		QueuedAt:   now.UTC(),
		NotBefore:  &notBefore,
	}
	if c.Assistant != nil {
		// After pickup or a voicemail, the recorded part follows the
		// assistant's, counted from the assistant's answer.
		job.AssistantPart = true
		job.Voicemail = c.Assistant.Voicemail
		job.AssistantOffsetMS = max(r.StartedAt.Sub(c.Assistant.AnsweredAt).Milliseconds(), 0)
	}
	e.state.TranscriptJobs[job.ID] = job
	e.state.SetHistoryTranscript(c.ID, contract.TranscriptPending)
	e.markDirtyLocked(store.DomainState | store.DomainHistory)
	fx.transcriptEvents = append(fx.transcriptEvents, contract.TranscriptEvent{CallID: c.ID, State: contract.TranscriptPending})
	e.signalJobsLocked()
	e.log.Info("transcript job queued", "call_id", c.ID, "job_id", job.ID, "duration_s", job.DurationS)
}

// signalJobsLocked wakes the waiting claims.
func (e *Engine) signalJobsLocked() {
	close(e.jobSignal)
	e.jobSignal = make(chan struct{})
}

// ---------------------------------------------------------------------------
// Retention

// expireTranscriptJobsLocked ends the jobs whose audio reached
// contract.WorkerAudioRetention as failed; it returns whether any did.
func (e *Engine) expireTranscriptJobsLocked(now time.Time) bool {
	var expired []*store.TranscriptJob
	for _, j := range e.state.TranscriptJobs {
		if !now.Before(j.ExpiresAt()) {
			expired = append(expired, j)
		}
	}
	for _, j := range expired {
		if ev := e.failJobLocked(j, "expired"); ev != nil {
			e.publishTranscriptLocked(*ev)
		}
	}
	return len(expired) > 0
}

// failJobLocked ends a job as failed: its entry becomes failed and its
// audio is deleted. It returns the event to send once that is saved.
func (e *Engine) failJobLocked(j *store.TranscriptJob, why string) *contract.TranscriptEvent {
	delete(e.state.TranscriptJobs, j.ID)
	e.markDirtyLocked(store.DomainState)
	e.queueRecordingDeletes(j.Recordings())
	e.log.Info("transcript failed", "call_id", j.CallID, "job_id", j.ID, "reason", why, "attempts", j.Attempts)
	if j.SummaryOnly {
		return &contract.TranscriptEvent{CallID: j.CallID, State: contract.TranscriptReady}
	}
	if j.AssistantPart && e.transcriptIDs[j.CallID] {
		// The assistant's part of a put-through call stays: the transcript
		// is ready without the owner's part.
		return e.settleAssistantTranscriptLocked(j.CallID)
	}
	prev, ok := e.state.SetHistoryTranscript(j.CallID, contract.TranscriptFailed)
	if !ok || prev == contract.TranscriptFailed {
		return nil
	}
	e.markDirtyLocked(store.DomainHistory)
	return &contract.TranscriptEvent{CallID: j.CallID, State: contract.TranscriptFailed}
}

// orphanTranscriptsLocked drops the jobs and transcript files whose call
// has no history entry any more (deleted or pruned): the jobs at once,
// with their audio deleted in the background, and the files on disk.
func (e *Engine) orphanTranscriptsLocked() {
	if e.transcriptIDs == nil || len(e.state.TranscriptJobs) == 0 && len(e.transcriptIDs) == 0 {
		return
	}
	inHistory := make(map[contract.CallID]bool, len(e.state.History))
	for _, r := range e.state.History {
		inHistory[r.CallID] = true
	}
	jobs := 0
	for id, j := range e.state.TranscriptJobs {
		if !inHistory[j.CallID] {
			delete(e.state.TranscriptJobs, id)
			e.queueRecordingDeletes(j.Recordings())
			jobs++
		}
	}
	var files []contract.CallID
	for id := range e.transcriptIDs {
		if c := e.state.Calls[id]; c != nil && c.State.Active() {
			continue // the assistant's part of a call that is still on
		}
		if !inHistory[id] {
			files = append(files, id)
		}
	}
	e.deleteTranscriptFilesLocked(files)
	if jobs > 0 {
		e.markDirtyLocked(store.DomainState)
	}
	if jobs+len(files) > 0 {
		e.log.Info("transcripts removed with their history entries", "jobs", jobs, "transcripts", len(files))
	}
}

// deleteTranscriptFilesLocked deletes transcript files.
func (e *Engine) deleteTranscriptFilesLocked(ids []contract.CallID) {
	for _, id := range ids {
		if e.transcripts != nil {
			if err := e.transcripts.Delete(id); err != nil {
				e.log.Warn("transcripts: deleting a transcript failed", "call_id", id, "error", err)
				continue
			}
		}
		delete(e.transcriptIDs, id)
	}
}

// queueRecordingDeletes hands stored recordings to the deleter; when its
// queue is full they are left to the next sweep.
func (e *Engine) queueRecordingDeletes(names []string) {
	if e.cfg.Recorder == nil || e.recordingDeletes == nil {
		return
	}
	for _, n := range names {
		select {
		case e.recordingDeletes <- n:
		default:
			return
		}
	}
}

func (e *Engine) runRecordingDeleter() {
	defer e.wg.Done()
	for {
		select {
		case <-e.baseCtx.Done():
			return
		case name := <-e.recordingDeletes:
			ctx, cancel := context.WithTimeout(e.baseCtx, 8*time.Second)
			err := e.cfg.Recorder.DeleteStoredRecording(ctx, name)
			cancel()
			if err != nil && e.baseCtx.Err() == nil {
				e.log.Warn("call recording: delete failed; the sweep tries again", "recording", name, "error", err)
			}
		}
	}
}

func (e *Engine) runTranscriptSweep() {
	defer e.wg.Done()
	t := time.NewTicker(e.cfg.TranscriptSweepInterval)
	defer t.Stop()
	for {
		select {
		case <-e.baseCtx.Done():
			return
		case <-t.C:
			e.SweepTranscripts(e.baseCtx)
		case <-e.sweepNow:
			e.SweepTranscripts(e.baseCtx)
		}
	}
}

// requestTranscriptSweep asks the sweep goroutine for a sweep without
// waiting for it; a request already queued covers this one.
func (e *Engine) requestTranscriptSweep() {
	select {
	case e.sweepNow <- struct{}{}:
	default:
	}
}

// SweepTranscripts ends the expired jobs, then deletes Link's stored
// recordings that belong to no job and no call being recorded. It runs
// every TranscriptSweepInterval and after ARI connects (in the sweep
// goroutine, never in the ARI event loop).
func (e *Engine) SweepTranscripts(ctx context.Context) {
	e.mu.Lock()
	if e.expireTranscriptJobsLocked(e.now()) {
		e.saveAsyncLocked("SweepTranscripts", 0)
	}
	connected := e.ariConnected
	e.mu.Unlock()
	if e.cfg.Recorder == nil || !connected {
		return
	}
	lctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	list, err := e.cfg.Recorder.ListStoredRecordings(lctx)
	cancel()
	if err != nil {
		e.log.Warn("call recording: listing stored recordings failed", "error", err)
		return
	}
	e.mu.RLock()
	keep := make(map[string]bool)
	for _, j := range e.state.TranscriptJobs {
		for _, n := range j.Recordings() {
			keep[n] = true
		}
	}
	for _, c := range e.state.Calls {
		if c.Recording != nil {
			for _, tr := range contract.AllWorkerTracks {
				keep[store.RecordingName(c.ID, tr)] = true
			}
		}
	}
	e.mu.RUnlock()
	var orphans []string
	for _, rec := range list {
		if _, _, ok := store.ParseRecordingName(rec.Name); ok && !keep[rec.Name] {
			orphans = append(orphans, rec.Name)
		}
	}
	for _, n := range orphans {
		dctx, cancel := context.WithTimeout(ctx, 8*time.Second)
		err := e.cfg.Recorder.DeleteStoredRecording(dctx, n)
		cancel()
		if err != nil {
			e.log.Warn("call recording: deleting an orphan failed", "recording", n, "error", err)
		}
	}
	if len(orphans) > 0 {
		e.log.Info("call recordings without a job deleted", "count", len(orphans))
	}
}

// ---------------------------------------------------------------------------
// Events

// publishTranscriptLocked sends the transcript event to every enabled
// device (Publish never blocks).
func (e *Engine) publishTranscriptLocked(ev contract.TranscriptEvent) {
	for _, d := range e.enabledDevicesLocked() {
		e.sse.Publish(d.ID, contract.EventTranscript, ev)
	}
}

// ---------------------------------------------------------------------------
// The apps: GET /v1/calls/{call_id}/transcript

// transcriptNotFoundMessage is the message of the 404 (fixture
// error_transcript_not_found.json).
const transcriptNotFoundMessage = "no transcript for this call"

// GetTranscript returns a call's transcript for any enabled device. A call
// id that isn't one, a call without a history entry and a call without a
// transcript are all 404 not_found.
func (e *Engine) GetTranscript(callID contract.CallID) (contract.TranscriptResponse, *APIError) {
	if !callID.Valid() {
		return contract.TranscriptResponse{}, apiErr(contract.ErrNotFound, transcriptNotFoundMessage)
	}
	e.resultMu.RLock()
	defer e.resultMu.RUnlock()
	unlock := e.lockForRead()
	state := contract.TranscriptState("")
	if r := e.state.HistoryRecordFor(callID); r != nil {
		state = r.Transcript
	}
	files := e.transcripts
	j := e.state.TranscriptJobFor(callID)
	pending := j != nil && j.SummaryOnly
	unlock()
	switch state {
	case "":
		return contract.TranscriptResponse{}, apiErr(contract.ErrNotFound, transcriptNotFoundMessage)
	case contract.TranscriptPending, contract.TranscriptFailed:
		return contract.NewTranscriptResponse(callID, state), nil
	}
	if files == nil {
		return contract.TranscriptResponse{}, apiErr(contract.ErrInternal, "the transcript can't be read")
	}
	rec, err := files.Read(callID)
	if err != nil {
		if errors.Is(err, store.ErrNoTranscript) {
			// Deleted meanwhile.
			return contract.TranscriptResponse{}, apiErr(contract.ErrNotFound, transcriptNotFoundMessage)
		}
		e.log.Warn("transcripts: reading a transcript failed", "call_id", callID, "error", err)
		return contract.TranscriptResponse{}, apiErr(contract.ErrInternal, "the transcript can't be read")
	}
	resp := rec.TranscriptResponse
	resp.Editable = editable(rec)
	resp.SummaryPending = pending
	if resp.Segments == nil {
		resp.Segments = []contract.TranscriptSegment{}
	}
	return resp, nil
}

// ---------------------------------------------------------------------------
// The worker's token

// NewWorkerToken makes a new worker token, replacing the old one at once,
// and returns it: the only time it is seen. Only its hash is saved.
func (e *Engine) NewWorkerToken() (string, *APIError) {
	token := contract.NewWorkerToken()
	e.mu.Lock()
	defer e.mu.Unlock()
	prev := e.state.WorkerTokenHash
	e.state.WorkerTokenHash = contract.HashSecret(token)
	if err := e.persistLocked("NewWorkerToken", store.DomainState); err != nil {
		e.state.WorkerTokenHash = prev
		return "", apiErr(contract.ErrInternal, "failed to persist the worker token")
	}
	e.log.Info("worker token made; the old one no longer works", "replaced", prev != "")
	return token, nil
}

// AuthenticateWorker checks a worker request's bearer token in constant
// time. A wrong token counts against the source like a wrong device token
// (contract.AuthFailuresPerSource, the same buckets).
func (e *Engine) AuthenticateWorker(sourceIP, rawToken string) *APIError {
	if rawToken == "" {
		return apiErr(contract.ErrUnauthorized, "missing bearer worker token")
	}
	now := e.now()
	bucket := authBucketPrefix + sourceIP
	if !contract.ValidWorkerTokenFormat(rawToken) {
		return workerAuthFailure(e.recordAuthFailure(bucket, now))
	}
	presented := contract.HashSecret(rawToken)
	e.mu.RLock()
	stored := e.state.WorkerTokenHash
	e.mu.RUnlock()
	if stored == "" || len(stored) != len(presented) ||
		subtle.ConstantTimeCompare([]byte(stored), []byte(presented)) != 1 {
		return workerAuthFailure(e.recordAuthFailure(bucket, now))
	}
	return nil
}

func workerAuthFailure(err *APIError) *APIError {
	if err.Code == contract.ErrUnauthorized {
		err.Message = workerTokenMessage
	}
	return err
}

// ---------------------------------------------------------------------------
// The worker's routes

// ClaimTranscriptJob hands out the first job that can be claimed (claimOrder) and
// leases it for contract.WorkerLeaseDuration. Without one it waits up to
// wait for one (nil when none came, or when ctx ended). A job whose track
// is missing or empty, or that was handed out contract.WorkerMaxClaims
// times already, ends as failed instead.
func (e *Engine) ClaimTranscriptJob(ctx context.Context, wait time.Duration) *contract.WorkerJob {
	return e.ClaimForWorker(ctx, wait, true)
}

// ClaimForWorker keeps strict older workers on the original audio-only wire format.
func (e *Engine) ClaimForWorker(ctx context.Context, wait time.Duration, corrections bool) *contract.WorkerJob {
	return e.ClaimWorkerJob(ctx, wait, WorkerFeatures{Corrections: corrections})
}

// WorkerFeatures is what a worker said it understands when it claimed
// (contract.WorkerCorrectionsHeader, contract.WorkerTranscriptFirstHeader).
type WorkerFeatures struct {
	// Corrections: vocabulary hints and summary jobs.
	Corrections bool
	// TranscriptFirst: the transcript may be posted before its summary,
	// which then comes back as a summary job (needs Corrections).
	TranscriptFirst bool
}

// claimOrder sorts the jobs in the order they are handed out: the jobs
// queued at least jobStarvationAge ago first, oldest first; then the
// others shortest call first (DurationS, the work's measure for audio and
// summary jobs alike), oldest first among equals.
func claimOrder(jobs []*store.TranscriptJob, now time.Time) {
	starved := func(j *store.TranscriptJob) bool { return !now.Before(j.QueuedAt.Add(jobStarvationAge)) }
	sort.SliceStable(jobs, func(a, b int) bool {
		sa, sb := starved(jobs[a]), starved(jobs[b])
		if sa != sb {
			return sa
		}
		if !sa && jobs[a].DurationS != jobs[b].DurationS {
			return jobs[a].DurationS < jobs[b].DurationS
		}
		if !jobs[a].QueuedAt.Equal(jobs[b].QueuedAt) {
			return jobs[a].QueuedAt.Before(jobs[b].QueuedAt)
		}
		return jobs[a].ID < jobs[b].ID
	})
}

// ClaimWorkerJob is ClaimTranscriptJob for a worker with the given
// features: it hands out the first claimable job in claimOrder.
func (e *Engine) ClaimWorkerJob(ctx context.Context, wait time.Duration, f WorkerFeatures) *contract.WorkerJob {
	corrections := f.Corrections
	deadline := time.Now().Add(wait)
	for {
		e.mu.Lock()
		now := e.now()
		e.pruneLocked(now)
		e.expireTranscriptJobsLocked(now)
		var next time.Time
		jobs := e.state.SortedTranscriptJobs()
		claimOrder(jobs, now)
		for _, j := range jobs {
			if j.SummaryOnly && !corrections {
				continue
			}
			if !j.Claimable(now) {
				if at := j.ClaimableAt(); next.IsZero() || at.Before(next) {
					next = at
				}
				continue
			}
			if j.Claims >= contract.WorkerMaxClaims {
				// Handed out this often without a result or a last failure:
				// the job most likely brings the worker down.
				if ev := e.failJobLocked(j, "too_many_claims"); ev != nil {
					e.publishTranscriptLocked(*ev)
				}
				continue
			}
			if !j.SummaryOnly && e.missingTrack(j) != "" {
				if ev := e.failJobLocked(j, "track_missing"); ev != nil {
					e.publishTranscriptLocked(*ev)
				}
				continue
			}
			var source *contract.TranscriptResponse
			if j.SummaryOnly {
				rec, err := e.transcripts.Read(j.CallID)
				if err != nil {
					if ev := e.failJobLocked(j, "transcript_missing"); ev != nil {
						e.publishTranscriptLocked(*ev)
					}
					continue
				}
				rec.Summary = ""
				source = &rec.TranscriptResponse
			}
			lease := ceilSec(now.Add(contract.WorkerLeaseDuration))
			j.LeaseExpiresAt = &lease
			j.NotBefore = nil
			j.Claims++
			e.saveAsyncLocked("ClaimTranscriptJob", store.DomainState)
			wj := j.WorkerJob()
			if j.SummaryOnly {
				wj.Source = source
			} else if corrections {
				wj.Vocabulary = append([]string(nil), e.state.Vocabulary.Terms...)
				wj.TranscriptFirst = f.TranscriptFirst
			}
			attempts, claims := j.Attempts, j.Claims
			e.mu.Unlock()
			e.log.Info("transcript job claimed", "job_id", wj.JobID, "call_id", wj.CallID, "attempts", attempts, "claims", claims)
			return &wj
		}
		if e.dirty != 0 {
			e.saveAsyncLocked("ClaimTranscriptJob", 0)
		}
		signal := e.jobSignal
		e.mu.Unlock()

		remaining := time.Until(deadline)
		if remaining <= 0 {
			return nil
		}
		if !next.IsZero() {
			if d := next.Sub(now); d < remaining {
				remaining = max(d, 10*time.Millisecond)
			}
		}
		t := time.NewTimer(remaining)
		select {
		case <-ctx.Done():
			t.Stop()
			return nil
		case <-e.baseCtx.Done():
			t.Stop()
			return nil
		case <-signal:
		case <-t.C:
		}
		t.Stop()
	}
}

// recordingPath is a stored recording's file.
func (e *Engine) recordingPath(name string) string {
	return filepath.Join(e.cfg.RecordingDir, name+recordingFileExt)
}

// missingTrack returns the first track of j whose file is missing or
// empty, "" when both are there.
func (e *Engine) missingTrack(j *store.TranscriptJob) contract.WorkerTrack {
	for _, tr := range contract.AllWorkerTracks {
		info, err := os.Stat(e.recordingPath(store.RecordingName(j.CallID, tr)))
		if err != nil || !info.Mode().IsRegular() || info.Size() <= wavHeaderBytes {
			return tr
		}
	}
	return ""
}

// OpenTranscriptAudio opens one track of a job's recording for the
// worker. The caller closes it. A job that is gone, a track it doesn't
// have and audio that is gone are 404 not_found.
func (e *Engine) OpenTranscriptAudio(jobID contract.JobID, track contract.WorkerTrack) (io.ReadCloser, int64, *APIError) {
	if !jobID.Valid() || (track != contract.WorkerTrackRemote && track != contract.WorkerTrackOwner) {
		return nil, 0, apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	e.mu.RLock()
	j := e.state.TranscriptJobs[jobID]
	var callID contract.CallID
	if j != nil {
		callID = j.CallID
	}
	e.mu.RUnlock()
	if j == nil || j.SummaryOnly {
		return nil, 0, apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	f, err := os.Open(e.recordingPath(store.RecordingName(callID, track)))
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			e.log.Warn("call recording: opening a track failed", "job_id", jobID, "track", track, "error", err)
		}
		return nil, 0, apiErr(contract.ErrNotFound, "audio not found")
	}
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		_ = f.Close()
		return nil, 0, apiErr(contract.ErrNotFound, "audio not found")
	}
	return f, info.Size(), nil
}

// TranscriptResult stores the worker's result for a job (already checked
// with Validate): the call's transcript becomes ready, the job ends, the
// audio is deleted and the open streams get the transcript event. A job
// that is gone is 404 not_found; a failed save is 500 and changes nothing.
func (e *Engine) TranscriptResult(jobID contract.JobID, req contract.WorkerResultRequest) *APIError {
	if !jobID.Valid() {
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	// Serialize duplicate submissions before the first one writes outside
	// e.mu. A late retry must never overwrite a subsequent phone correction.
	e.resultMu.Lock()
	defer e.resultMu.Unlock()
	e.mu.Lock()
	e.pruneLocked(e.now())
	j := e.state.TranscriptJobs[jobID]
	if j != nil && j.SummaryOnly {
		defer e.mu.Unlock()
		err := e.saveSummaryLocked(j, req)
		if err == nil {
			e.summaryResultLocked(true)
		}
		return err
	}
	var callID contract.CallID
	if j != nil {
		callID = j.CallID
	}
	files := e.transcripts
	e.mu.Unlock()
	if j == nil {
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	if j.Voicemail {
		// The outgoing track only played a tone. Never attribute anything
		// recognised on it to the owner, including in an older worker's summary.
		var caller []contract.WorkerSegment
		for _, segment := range req.Segments {
			if segment.Track == contract.WorkerTrackRemote {
				caller = append(caller, segment)
			}
		}
		if len(caller) != len(req.Segments) && req.Summary != "" {
			req.Summary, req.SummaryLater = "", true
		}
		req.Segments = caller
	}
	tr := contract.ReadyTranscript(callID, req)
	if fe := tr.Validate(); fe != nil {
		return fieldAPIErr(contract.ErrInvalidField, fe.Field, "the result does not make a valid transcript")
	}
	if files == nil {
		return apiErr(contract.ErrInternal, "the transcript can't be stored")
	}
	rec := &store.TranscriptRecord{TranscriptResponse: tr, Models: req.Models}
	if j.AssistantPart {
		// A put-through call: the worker's part follows the assistant's.
		if old, err := files.Read(callID); err == nil && len(old.AssistantPart) > 0 {
			rec.TranscriptResponse = mergeAssistantTranscript(old.AssistantPart, tr, j.AssistantOffsetMS)
			rec.AssistantPart = old.AssistantPart
		}
	}
	// The file is written outside the lock (it syncs to disk); the job is
	// checked again afterwards.
	if err := files.Write(rec); err != nil {
		e.log.Warn("transcripts: writing a transcript failed", "job_id", jobID, "call_id", callID, "error", err)
		return apiErr(contract.ErrInternal, "the transcript can't be stored")
	}

	e.mu.Lock()
	j = e.state.TranscriptJobs[jobID]
	if j == nil {
		// Its call was deleted, or another answer ended it, meanwhile.
		if r := e.state.HistoryRecordFor(callID); r == nil || r.Transcript != contract.TranscriptReady {
			_ = files.Delete(callID)
		}
		e.mu.Unlock()
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	prevJob := j.Clone()
	// Transcript first: the summary is made from the stored text by a
	// summary job of its own, retried alone, and replaced by an edit like
	// any refresh. An empty or assistant-only transcript needs none.
	var summaryJob *store.TranscriptJob
	if req.SummaryLater && editable(rec) {
		summaryJob = &store.TranscriptJob{ID: contract.NewJobID(), CallID: callID, Direction: j.Direction,
			DurationS: j.DurationS, SummaryOnly: true, QueuedAt: e.now().UTC(), RecordedAt: e.now().UTC()}
	}
	h := e.state.HistoryRecordFor(callID)
	var prevSummary string
	if h != nil {
		prevSummary = h.Summary
	}
	prevState, _ := e.state.SetHistoryTranscript(callID, contract.TranscriptReady)
	if h != nil {
		// The history's one-line summary, from the ready transcript.
		h.Summary = contract.ShortSummary(rec.TranscriptResponse.Summary)
	}
	delete(e.state.TranscriptJobs, jobID)
	if summaryJob != nil {
		e.state.TranscriptJobs[summaryJob.ID] = summaryJob
	}
	if err := e.persistLocked("TranscriptResult", store.DomainState|store.DomainHistory); err != nil {
		if summaryJob != nil {
			delete(e.state.TranscriptJobs, summaryJob.ID)
		}
		e.state.TranscriptJobs[jobID] = prevJob
		e.state.SetHistoryTranscript(callID, prevState)
		if h != nil {
			h.Summary = prevSummary
		}
		if !e.transcriptIDs[callID] {
			_ = files.Delete(callID)
		}
		e.mu.Unlock()
		return apiErr(contract.ErrInternal, "failed to persist the transcript")
	}
	if req.Summary != "" {
		e.summaryResultLocked(true)
	}
	e.transcriptIDs[callID] = true
	e.queueRecordingDeletes(prevJob.Recordings())
	if summaryJob != nil {
		e.signalJobsLocked()
	}
	e.publishTranscriptLocked(contract.TranscriptEvent{CallID: callID, State: contract.TranscriptReady})
	e.mu.Unlock()
	e.log.Info("transcript ready", "job_id", jobID, "call_id", callID, "language", req.Language,
		"segments", len(req.Segments), "summary_chars", len([]rune(req.Summary)), "stt", req.Models.STT, "llm", req.Models.LLM,
		"summary_later", req.SummaryLater)
	if summaryJob != nil {
		e.log.Info("summary job queued", "call_id", callID, "job_id", summaryJob.ID, "duration_s", summaryJob.DurationS)
	}
	return nil
}

// TranscriptFailure counts a failed attempt the worker reported with a
// fixed word. Before contract.WorkerMaxAttempts the job can be claimed
// again after contract.WorkerRetryDelay times the failed attempts; at it,
// the transcript is failed and the audio deleted. A job that is gone is
// 404 not_found; a failed save is 500 and changes nothing.
func (e *Engine) TranscriptFailure(jobID contract.JobID, reason contract.WorkerFailReason) *APIError {
	if !jobID.Valid() {
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	j := e.state.TranscriptJobs[jobID]
	if j == nil {
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	now := e.now()
	prevJob := j.Clone()
	summaryFailure := j.SummaryOnly || reason == contract.WorkerFailSummarizeFailed
	j.Attempts++
	if j.Attempts < contract.WorkerMaxAttempts {
		j.LeaseExpiresAt = nil
		retry := now.UTC().Add(contract.WorkerRetryDelay * time.Duration(j.Attempts))
		j.NotBefore = &retry
		if err := e.persistLocked("TranscriptFailure", store.DomainState); err != nil {
			e.state.TranscriptJobs[jobID] = prevJob
			return apiErr(contract.ErrInternal, "failed to persist the failure")
		}
		if summaryFailure {
			e.summaryResultLocked(false)
		}
		e.log.Info("transcript attempt failed; retrying later", "job_id", jobID, "call_id", j.CallID,
			"reason", string(reason), "attempts", j.Attempts, "retry_in_s", int(contract.WorkerRetryDelay/time.Second)*j.Attempts)
		return nil
	}

	// The last attempt: fail the transcript. The audio is deleted only
	// once that is saved. A put-through call keeps the assistant's part,
	// ready without the owner's (as failJobLocked does).
	final := contract.TranscriptFailed
	if (j.SummaryOnly || j.AssistantPart) && e.transcriptIDs[j.CallID] {
		final = contract.TranscriptReady
	}
	prevState, _ := e.state.SetHistoryTranscript(j.CallID, final)
	delete(e.state.TranscriptJobs, jobID)
	if err := e.persistLocked("TranscriptFailure", store.DomainState|store.DomainHistory); err != nil {
		e.state.TranscriptJobs[jobID] = prevJob
		e.state.SetHistoryTranscript(j.CallID, prevState)
		return apiErr(contract.ErrInternal, "failed to persist the failure")
	}
	if summaryFailure {
		e.summaryResultLocked(false)
	}
	e.queueRecordingDeletes(j.Recordings())
	if prevState != final || j.SummaryOnly {
		e.publishTranscriptLocked(contract.TranscriptEvent{CallID: j.CallID, State: final})
	}
	e.log.Info("transcript failed", "job_id", jobID, "call_id", j.CallID, "reason", string(reason), "attempts", j.Attempts)
	return nil
}

// TranscriptJobCount returns how many jobs wait (for health and tests).
func (e *Engine) TranscriptJobCount() int {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return len(e.state.TranscriptJobs)
}
