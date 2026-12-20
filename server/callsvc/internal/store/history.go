package store

import (
	"sort"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// HistoryRecord is one ended call as GET /v1/history keeps it. It is a
// snapshot taken when the call ended: the device relations and the name of
// the device that handled the call do not change afterwards, so the entry
// survives the device being renamed or revoked and the call record being
// pruned after contract.EndedCallRetention.
type HistoryRecord struct {
	CallID    contract.CallID                                `json:"call_id"`
	Direction contract.Direction                             `json:"direction"`
	EndReason contract.EndReason                             `json:"end_reason"`
	Remote    contract.RemoteParty                           `json:"remote"`
	Devices   map[contract.DeviceID]contract.DeviceCallState `json:"devices"`
	HandledBy *contract.HandledBy                            `json:"handled_by,omitempty"`
	StartedAt time.Time                                      `json:"started_at"`
	// AnsweredAt is set when the call connected.
	AnsweredAt *time.Time `json:"answered_at,omitempty"`
	EndedAt    time.Time  `json:"ended_at"`
	// Transcript is the state of the call's transcript, empty when it has
	// none. It and Summary are the fields that change after the call ended.
	Transcript contract.TranscriptState `json:"transcript,omitempty"`
	// Summary is the first sentence of the ready transcript's summary
	// (contract.ShortSummary), empty without one. It is set with the ready
	// state and goes when the transcript is no longer ready.
	Summary string `json:"summary,omitempty"`
	// Assistant is the receptionist's part, when it answered the call.
	Assistant *contract.HistoryAssistant `json:"assistant,omitempty"`
	// SuspectedSpam: as Call.SuspectedSpam. A label that arrives up to
	// contract.SpamLabelLateWindow after the call ended still sets it.
	SuspectedSpam bool `json:"suspected_spam,omitempty"`
}

// NewHistoryRecord snapshots an ended call. ownerName is the current name of
// c.OwnerDeviceID's device ("" when the call has no owner or the device is
// unknown, which leaves HandledBy out).
func NewHistoryRecord(c *Call, ownerName string) *HistoryRecord {
	devices := make(map[contract.DeviceID]contract.DeviceCallState, len(c.Devices))
	for id, st := range c.Devices {
		devices[id] = st
	}
	r := &HistoryRecord{
		CallID:        c.ID,
		Direction:     c.Direction,
		EndReason:     c.EndReason,
		Remote:        c.Remote,
		Devices:       devices,
		StartedAt:     c.CreatedAt.UTC().Truncate(time.Second),
		AnsweredAt:    cloneTime(c.AnsweredAt),
		Assistant:     c.HistoryAssistant(),
		SuspectedSpam: c.SuspectedSpam && c.Direction == contract.DirectionInbound,
	}
	if c.EndedAt != nil {
		r.EndedAt = c.EndedAt.UTC().Truncate(time.Second)
	}
	if c.OwnerDeviceID != "" && ownerName != "" {
		r.HandledBy = &contract.HandledBy{DeviceID: c.OwnerDeviceID, Name: ownerName}
	}
	return r
}

// EntryFor builds the HistoryEntry deviceID sees. Every device sees every
// entry; Device is set only when deviceID was involved in the call.
func (r *HistoryRecord) EntryFor(deviceID contract.DeviceID) contract.HistoryEntry {
	e := contract.HistoryEntry{
		CallID:     r.CallID,
		Direction:  r.Direction,
		Outcome:    contract.HistoryOutcomeFor(r.Direction, r.EndReason, r.AnsweredAt != nil, r.Assistant != nil),
		EndReason:  r.EndReason,
		Device:     r.Devices[deviceID],
		Remote:     r.Remote,
		StartedAt:  r.StartedAt.UTC().Truncate(time.Second),
		AnsweredAt: cloneTime(r.AnsweredAt),
		EndedAt:    r.EndedAt.UTC().Truncate(time.Second),
		Transcript: r.Transcript,
		// Only an inbound call can carry the label.
		SuspectedSpam: r.SuspectedSpam && r.Direction == contract.DirectionInbound,
	}
	if r.Transcript == contract.TranscriptReady {
		e.Summary = r.Summary
	}
	if r.HandledBy != nil {
		hb := *r.HandledBy
		e.HandledBy = &hb
	}
	if r.Assistant != nil {
		a := *r.Assistant
		if a.Message != nil {
			m := *a.Message
			a.Message = &m
		}
		e.Assistant = &a
	}
	return e
}

func (r *HistoryRecord) cursor() contract.HistoryCursor {
	return contract.HistoryCursor{StartedAt: r.StartedAt, CallID: r.CallID}
}

func historyNewer(a, b *HistoryRecord) bool {
	return contract.HistoryNewer(a.StartedAt, a.CallID, b.StartedAt, b.CallID)
}

// AddHistory inserts r at its place in the history order, replacing an
// earlier record of the same call. A call whose entry a device deleted
// (DeletedHistory) is not added again.
func (st *State) AddHistory(r *HistoryRecord) {
	if st.DeletedHistory[r.CallID] {
		return
	}
	for i, old := range st.History {
		if old.CallID == r.CallID {
			if r.Transcript == "" {
				// The snapshot never drops a transcript, nor its summary.
				r.Transcript, r.Summary = old.Transcript, old.Summary
			}
			st.History = append(st.History[:i], st.History[i+1:]...)
			break
		}
	}
	i := sort.Search(len(st.History), func(i int) bool { return !historyNewer(st.History[i], r) })
	st.History = append(st.History, nil)
	copy(st.History[i+1:], st.History[i:])
	st.History[i] = r
}

// HasHistory reports whether the history holds a record of callID.
func (st *State) HasHistory(callID contract.CallID) bool {
	for _, r := range st.History {
		if r.CallID == callID {
			return true
		}
	}
	return false
}

// PruneHistory drops records whose call ended more than
// contract.HistoryRetention before now, then keeps only the newest
// contract.MaxHistoryEntries.
func (st *State) PruneHistory(now time.Time) {
	cutoff := now.Add(-contract.HistoryRetention)
	kept := st.History[:0]
	for _, r := range st.History {
		if r != nil && !r.EndedAt.Before(cutoff) {
			kept = append(kept, r)
		}
	}
	for i := len(kept); i < len(st.History); i++ {
		st.History[i] = nil
	}
	if len(kept) > contract.MaxHistoryEntries {
		for i := contract.MaxHistoryEntries; i < len(kept); i++ {
			kept[i] = nil
		}
		kept = kept[:contract.MaxHistoryEntries]
	}
	st.History = kept
}

// ListHistory returns one page of the history as deviceID sees it: up to
// limit entries after before (from the newest when before is nil), and the
// cursor of the next page, or "" when this is the last page.
func (st *State) ListHistory(deviceID contract.DeviceID, limit int, before *contract.HistoryCursor) ([]contract.HistoryEntry, string) {
	start := 0
	if before != nil {
		start = sort.Search(len(st.History), func(i int) bool {
			r := st.History[i]
			return before.After(r.StartedAt, r.CallID)
		})
	}
	end := start + limit
	if end > len(st.History) {
		end = len(st.History)
	}
	out := make([]contract.HistoryEntry, 0, end-start)
	for _, r := range st.History[start:end] {
		out = append(out, st.HistoryEntryFor(r, deviceID))
	}
	next := ""
	if end < len(st.History) && end > start {
		next = st.History[end-1].cursor().String()
	}
	return out, next
}

// sortHistory restores the history order (after loading a state file).
func sortHistory(h []*HistoryRecord) []*HistoryRecord {
	kept := h[:0]
	for _, r := range h {
		if r != nil {
			kept = append(kept, r)
		}
	}
	sort.SliceStable(kept, func(i, j int) bool { return historyNewer(kept[i], kept[j]) })
	return kept
}

// DeleteHistory removes the entries of ids from the history and returns the
// call ids it removed, in the history order; ids without an entry are
// ignored. A removed call whose record is still in Calls is remembered in
// DeletedHistory, so its entry is not written again from that record.
func (st *State) DeleteHistory(ids []contract.CallID) []contract.CallID {
	want := make(map[contract.CallID]bool, len(ids))
	for _, id := range ids {
		want[id] = true
	}
	if st.DeletedHistory == nil {
		st.DeletedHistory = make(map[contract.CallID]bool)
	}
	var removed []contract.CallID
	kept := st.History[:0]
	for _, r := range st.History {
		if want[r.CallID] {
			removed = append(removed, r.CallID)
			if _, ok := st.Calls[r.CallID]; ok {
				st.DeletedHistory[r.CallID] = true
			}
			continue
		}
		kept = append(kept, r)
	}
	for i := len(kept); i < len(st.History); i++ {
		st.History[i] = nil
	}
	st.History = kept
	return removed
}

// PruneDeletedHistory forgets deleted call ids whose call record is gone:
// nothing can write their entry again.
func (st *State) PruneDeletedHistory() {
	for id := range st.DeletedHistory {
		if _, ok := st.Calls[id]; !ok {
			delete(st.DeletedHistory, id)
		}
	}
}

// HistoryEntryFor applies the shared retention policy to both list and search.
func (st *State) HistoryEntryFor(r *HistoryRecord, deviceID contract.DeviceID) contract.HistoryEntry {
	entry := r.EntryFor(deviceID)
	if entry.Transcript != "" || entry.Assistant != nil && entry.Assistant.Message != nil {
		days := st.Settings.AI.RetentionDays
		if days == 0 {
			days = contract.DefaultAISettings().RetentionDays
		}
		expires := entry.EndedAt.Add(time.Duration(days) * 24 * time.Hour)
		entry.ContentExpiresAt = &expires
	}
	return entry
}
