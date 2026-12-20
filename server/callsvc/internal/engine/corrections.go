package engine

import (
	"slices"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func (e *Engine) Vocabulary() contract.Vocabulary {
	e.mu.RLock()
	defer e.mu.RUnlock()
	v := e.state.Vocabulary
	v.Terms = append([]string{}, v.Terms...)
	return v
}

func (e *Engine) PutVocabulary(req contract.PutVocabularyRequest) (contract.Vocabulary, *APIError) {
	var zero contract.Vocabulary
	if req.Version == nil {
		return zero, fieldAPIErr(contract.ErrInvalidField, "version", "missing version")
	}
	next := contract.Vocabulary{Version: *req.Version, Terms: slices.Clone(req.Terms)}
	if fe := next.Validate(); fe != nil {
		return zero, fieldAPIErr(fe.Code, fe.Field, "invalid vocabulary")
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	prev := e.state.Vocabulary
	if next.Version != prev.Version {
		return zero, apiErr(contract.ErrVocabularyChanged, "reload the vocabulary and try again")
	}
	if !slices.Equal(prev.Terms, next.Terms) {
		next.Version++
		e.state.Vocabulary = next
		if e.persistLocked("PutVocabulary", store.DomainState) != nil {
			e.state.Vocabulary = prev
			return zero, apiErr(contract.ErrInternal, "could not save vocabulary")
		}
	}
	next.Terms = slices.Clone(next.Terms)
	return next, nil
}

func editable(rec *store.TranscriptRecord) bool {
	// Assistant-only calls have a message, not a local call summary.
	return len(rec.Segments) > len(rec.AssistantPart)
}

// PatchTranscript keeps corrected text readable throughout regeneration.
// A fresh job ID invalidates any in-flight summary of an earlier edit.
func (e *Engine) PatchTranscript(id contract.CallID, p contract.TranscriptPatchRequest) (contract.TranscriptResponse, *APIError) {
	var zero contract.TranscriptResponse
	if fe := p.Validate(); fe != nil {
		return zero, fieldAPIErr(fe.Code, fe.Field, "invalid correction")
	}
	e.resultMu.Lock()
	defer e.resultMu.Unlock()
	e.mu.Lock()
	defer e.mu.Unlock()
	e.pruneLocked(e.now())
	h := e.state.HistoryRecordFor(id)
	if !id.Valid() || h == nil || h.Transcript != contract.TranscriptReady || !e.transcriptIDs[id] {
		return zero, apiErr(contract.ErrNotFound, transcriptNotFoundMessage)
	}
	old, err := e.transcripts.Read(id)
	if err != nil {
		return zero, apiErr(contract.ErrInternal, "cannot read transcript")
	}
	if !editable(old) {
		return zero, fieldAPIErr(contract.ErrInvalidField, "index", "transcript cannot be edited")
	}
	rec := *old
	if !p.Regenerate {
		i := *p.Index
		if i >= len(rec.Segments) || rec.Segments[i].Text != p.Expected {
			return zero, apiErr(contract.ErrTranscriptChanged, "reload the transcript and try again")
		}
		rec.Segments = slices.Clone(old.Segments)
		rec.Segments[i].Text = p.Text
		// Once a call is ready, the merge copy of the receptionist's turns is no longer needed.
		// Keep it consistent for older readers if one of those turns was corrected.
		if len(old.AssistantPart) > 0 {
			rec.AssistantPart = slices.Clone(old.AssistantPart)
			k := 0
			for n, seg := range old.Segments {
				if k == len(old.AssistantPart) {
					break
				}
				if seg == old.AssistantPart[k] {
					if n == i {
						rec.AssistantPart[k].Text = p.Text
					}
					k++
				}
			}
		}
		rec.Summary = ""
		if fe := rec.Validate(); fe != nil {
			return zero, fieldAPIErr(fe.Code, fe.Field, "invalid correction")
		}
	}
	prevVocabulary := e.state.Vocabulary
	v := prevVocabulary
	if p.Remember != "" {
		v.Terms = slices.Clone(v.Terms)
		i := slices.IndexFunc(v.Terms, func(term string) bool { return strings.EqualFold(term, p.Remember) })
		if i >= 0 {
			// A repeated correction is recent too, even if only its case changed.
			v.Terms = slices.Delete(v.Terms, i, i+1)
		}
		v.Terms = append(v.Terms, p.Remember)
		if v.Validate() != nil {
			return zero, fieldAPIErr(contract.ErrInvalidField, "remember", "vocabulary is full")
		}
		if !slices.Equal(prevVocabulary.Terms, v.Terms) {
			v.Version++
		}
	}
	if !p.Regenerate && e.transcripts.Write(&rec) != nil {
		return zero, apiErr(contract.ErrInternal, "cannot write correction")
	}
	now := e.now().UTC()
	job := &store.TranscriptJob{ID: contract.NewJobID(), CallID: id, Direction: h.Direction, SummaryOnly: true, QueuedAt: now, RecordedAt: now,
		DurationS: summaryWorkS(&rec)}
	prevJob := e.state.TranscriptJobFor(id)
	if prevJob != nil {
		delete(e.state.TranscriptJobs, prevJob.ID)
	}
	e.state.TranscriptJobs[job.ID] = job
	e.state.Vocabulary = v
	prevShort := h.Summary
	h.Summary = contract.ShortSummary(rec.Summary)
	if e.persistLocked("PatchTranscript", store.DomainState|store.DomainHistory) != nil {
		delete(e.state.TranscriptJobs, job.ID)
		if prevJob != nil {
			e.state.TranscriptJobs[prevJob.ID] = prevJob
		}
		e.state.Vocabulary = prevVocabulary
		h.Summary = prevShort
		if !p.Regenerate {
			_ = e.transcripts.Write(old)
		}
		e.saveAsyncLocked("rollback correction", store.DomainState|store.DomainHistory)
		return zero, apiErr(contract.ErrInternal, "could not save correction")
	}
	e.signalJobsLocked()
	e.publishTranscriptLocked(contract.TranscriptEvent{CallID: id, State: contract.TranscriptReady})
	rec.Editable = true
	rec.SummaryPending = true
	return rec.TranscriptResponse, nil
}

// Only the summary and its model may change. The worker never writes back
// text from its snapshot, even after a retry or two quick successive edits.
func (e *Engine) saveSummaryLocked(j *store.TranscriptJob, req contract.WorkerResultRequest) *APIError {
	h := e.state.HistoryRecordFor(j.CallID)
	if h == nil || h.Transcript != contract.TranscriptReady {
		return apiErr(contract.ErrNotFound, jobGoneMessage)
	}
	old, err := e.transcripts.Read(j.CallID)
	if err != nil {
		return apiErr(contract.ErrInternal, "cannot read transcript")
	}
	if len(req.Segments) != 0 || req.Language != old.Language || strings.TrimSpace(req.Summary) == "" {
		return fieldAPIErr(contract.ErrInvalidField, "summary", "invalid summary result")
	}
	rec := *old
	rec.Summary = req.Summary
	rec.Models.LLM = req.Models.LLM
	if rec.Validate() != nil {
		return fieldAPIErr(contract.ErrInvalidField, "summary", "invalid summary")
	}
	if e.transcripts.Write(&rec) != nil {
		return apiErr(contract.ErrInternal, "cannot save summary")
	}
	prev := h.Summary
	h.Summary = contract.ShortSummary(req.Summary)
	delete(e.state.TranscriptJobs, j.ID)
	if e.persistLocked("SaveSummary", store.DomainState|store.DomainHistory) != nil {
		e.state.TranscriptJobs[j.ID] = j
		h.Summary = prev
		_ = e.transcripts.Write(old)
		e.saveAsyncLocked("rollback summary", store.DomainState|store.DomainHistory)
		return apiErr(contract.ErrInternal, "cannot save summary")
	}
	e.publishTranscriptLocked(contract.TranscriptEvent{CallID: j.CallID, State: contract.TranscriptReady})
	return nil
}

// summaryWorkS measures a summary job for claimOrder: the conversation's
// length in seconds, like an audio job's duration.
func summaryWorkS(rec *store.TranscriptRecord) int {
	var end int64
	for _, seg := range rec.Segments {
		end = max(end, seg.EndMS)
	}
	return int(end / 1000)
}
