package engine

import (
	"maps"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// DeleteHistory removes entries from the shared call history for every
// device (POST /v1/history/delete, contract/delete.go). Ids without an entry
// are ignored. When something was removed the state is saved (on a failed
// save nothing changes and the answer is internal, so the phone retries) and
// every enabled device's open streams get a deleted event with the removed
// call ids. Logs carry counts only.
func (e *Engine) DeleteHistory(deviceID contract.DeviceID, req contract.HistoryDeleteRequest) *APIError {
	ids, fe := req.Validate()
	if fe != nil {
		return fieldAPIErr(fe.Code, fe.Field, "call_ids must be 1 to 200 call ids")
	}

	e.mu.Lock()
	defer e.mu.Unlock()
	e.pruneLocked(e.now())

	prevHistory := append([]*store.HistoryRecord(nil), e.state.History...)
	prevDeleted := maps.Clone(e.state.DeletedHistory)
	prevStates := make(map[contract.CallID]contract.TranscriptState)
	for _, r := range e.state.History {
		if r.Transcript != "" {
			prevStates[r.CallID] = r.Transcript
		}
	}
	removed := e.state.DeleteHistory(ids)
	if len(removed) == 0 {
		e.log.Info("history delete: nothing to remove", "device_id", deviceID, "requested", len(ids))
		return nil
	}
	// The entries take their transcripts, jobs and audio along: the jobs
	// with the same save, the files and the audio once it succeeded.
	prevJobs := e.state.CloneTranscriptJobs()
	var dropped []*store.TranscriptJob
	transcripts := 0
	for _, id := range removed {
		if j := e.state.TranscriptJobFor(id); j != nil {
			delete(e.state.TranscriptJobs, j.ID)
			dropped = append(dropped, j)
		}
		if prevStates[id] != "" {
			transcripts++
		}
	}
	domains := store.DomainHistory
	if len(dropped) > 0 {
		domains |= store.DomainState
	}
	if err := e.persistLocked("DeleteHistory", domains); err != nil {
		e.state.History = prevHistory
		e.state.DeletedHistory = prevDeleted
		e.state.TranscriptJobs = prevJobs
		return apiErr(contract.ErrInternal, "failed to persist the deletion")
	}
	var files []contract.CallID
	for _, id := range removed {
		if e.transcriptIDs[id] {
			files = append(files, id)
		}
	}
	e.deleteTranscriptFilesLocked(files)
	for _, j := range dropped {
		e.queueRecordingDeletes(j.Recordings())
	}
	e.log.Info("history entries deleted", "device_id", deviceID, "requested", len(ids), "removed", len(removed),
		"transcripts", transcripts, "transcript_jobs", len(dropped))

	out := make([]string, len(removed))
	for i, id := range removed {
		out[i] = string(id)
	}
	e.publishDeletedLocked(contract.DeletedHistory, out)
	return nil
}

// DeleteSMS removes messages, or a whole conversation, from the shared SMS
// store for every device (POST /v1/sms/delete, contract/delete.go). Unknown
// ids and a peer without messages are ignored. Each removed message leaves a
// tombstone of its deduplication keys so a subsequent sync does not import it
// again. Saving, the event and the logs work as in DeleteHistory; a log never
// carries the peer or a body.
//
// It takes only e.mu, not the SMS semaphores: a poll matches the journal
// against the store under e.mu, so it sees either the messages or their
// tombstones, and a delete does not wait behind a slow send.
func (e *Engine) DeleteSMS(deviceID contract.DeviceID, req contract.SMSDeleteRequest) *APIError {
	ids, peer, fe := req.Validate()
	if fe != nil {
		msg := "give message_ids (1 to 500 message ids) or peer, not both"
		if fe.Field == contract.SMSDeletePeerField {
			msg = "peer must be a conversation's peer as the SMS views show it"
		}
		return fieldAPIErr(fe.Code, fe.Field, msg)
	}

	e.mu.Lock()
	defer e.mu.Unlock()
	now := e.now()
	e.pruneLocked(now)

	prevSMS := append([]*store.SMSRecord(nil), e.state.SMS...)
	prevTombstones := append([]*store.SMSTombstone(nil), e.state.SMSTombstones...)
	removed := e.state.DeleteSMS(ids, peer)
	byPeer := ids == nil
	if len(removed) == 0 {
		e.log.Info("sms delete: nothing to remove", "device_id", deviceID, "conversation", byPeer, "requested", len(ids))
		return nil
	}
	e.state.PruneSMSTombstones(now)
	if err := e.persistLocked("DeleteSMS", store.DomainSMS); err != nil {
		e.state.SetSMS(prevSMS)
		e.state.SMSTombstones = prevTombstones
		return apiErr(contract.ErrInternal, "failed to persist the deletion")
	}
	e.log.Info("sms messages deleted", "device_id", deviceID, "conversation", byPeer, "requested", len(ids),
		"removed", len(removed), "tombstones", len(e.state.SMSTombstones))

	out := make([]string, len(removed))
	for i, id := range removed {
		out[i] = string(id)
	}
	e.publishDeletedLocked(contract.DeletedSMS, out)
	return nil
}

// publishDeletedLocked sends the deleted event to every enabled device.
// Published under e.mu (Publish never blocks), so a stream sees it in order
// with the sms and call events around it.
func (e *Engine) publishDeletedLocked(kind contract.DeletedKind, ids []string) {
	ev := contract.DeletedEvent{Kind: kind, IDs: ids}
	for _, d := range e.enabledDevicesLocked() {
		e.sse.Publish(d.ID, contract.EventDeleted, ev)
	}
}
