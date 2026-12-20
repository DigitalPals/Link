package store

import (
	"fmt"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func testRecord(i int, started time.Time) *HistoryRecord {
	return &HistoryRecord{
		CallID:    contract.CallID(fmt.Sprintf("%08x-0000-4000-8000-000000000000", i)),
		Direction: contract.DirectionInbound,
		EndReason: contract.EndCallerCancelled,
		Remote:    contract.RemoteParty{Presentation: contract.PresentationRestricted},
		Devices:   map[contract.DeviceID]contract.DeviceCallState{},
		StartedAt: started,
		EndedAt:   started.Add(20 * time.Second),
	}
}

func TestHistoryOrderPagingAndPersistence(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	t0 := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	// Added out of order, with three calls sharing one second.
	for _, i := range []int{3, 1, 5, 2, 4, 6, 7} {
		started := t0.Add(time.Duration(i) * time.Minute)
		if i >= 3 && i <= 5 {
			started = t0.Add(3 * time.Minute)
		}
		st.AddHistory(testRecord(i, started))
	}
	// Re-adding a call replaces its record instead of duplicating it.
	st.AddHistory(testRecord(6, t0.Add(6*time.Minute)))
	if len(st.History) != 7 {
		t.Fatalf("history has %d records, want 7", len(st.History))
	}
	for i := 1; i < len(st.History); i++ {
		if !historyNewer(st.History[i-1], st.History[i]) {
			t.Fatalf("records %d and %d out of order", i-1, i)
		}
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	// Scramble on disk order must not matter: Open restores the order.
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	st2.History[0], st2.History[6] = st2.History[6], st2.History[0]
	st2.History = sortHistory(st2.History)

	var all []contract.CallID
	var before *contract.HistoryCursor
	for pages := 0; ; pages++ {
		if pages > 10 {
			t.Fatal("paging does not end")
		}
		entries, next := st2.ListHistory("", 2, before)
		for _, e := range entries {
			all = append(all, e.CallID)
		}
		if next == "" {
			if pages != 3 {
				t.Fatalf("got %d pages, want 4", pages+1)
			}
			break
		}
		c, ok := contract.ParseHistoryCursor(next)
		if !ok {
			t.Fatalf("server cursor %q does not parse", next)
		}
		before = &c
	}
	want := []contract.CallID{}
	for _, r := range st.History {
		want = append(want, r.CallID)
	}
	if fmt.Sprint(all) != fmt.Sprint(want) {
		t.Fatalf("paged ids %v, want %v", all, want)
	}
	// A page that ends exactly at the end has no next cursor.
	if entries, next := st2.ListHistory("", 7, nil); len(entries) != 7 || next != "" {
		t.Fatalf("full page: %d entries, next %q", len(entries), next)
	}
}

func TestPruneHistoryByAgeAndCount(t *testing.T) {
	st := newEmptyState()
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	old := testRecord(1, now.Add(-contract.HistoryRetention-time.Hour))
	edge := testRecord(2, now.Add(-contract.HistoryRetention-20*time.Second)) // ended exactly at the cutoff
	st.AddHistory(old)
	st.AddHistory(edge)
	st.PruneHistory(now)
	if len(st.History) != 1 || st.History[0] != edge {
		t.Fatalf("age pruning kept %d records", len(st.History))
	}

	st = newEmptyState()
	for i := 0; i < contract.MaxHistoryEntries+5; i++ {
		st.AddHistory(testRecord(i, now.Add(-time.Duration(i)*time.Minute)))
	}
	st.PruneHistory(now)
	if len(st.History) != contract.MaxHistoryEntries {
		t.Fatalf("count pruning kept %d records", len(st.History))
	}
	if st.History[0].CallID != testRecord(0, now).CallID ||
		st.History[len(st.History)-1].CallID != testRecord(contract.MaxHistoryEntries-1, now).CallID {
		t.Fatal("count pruning did not drop the oldest records")
	}
}

func TestHistoryRecordSnapshot(t *testing.T) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	answered := now.Add(8 * time.Second)
	ended := now.Add(5 * time.Minute)
	owner, other, outsider := contract.NewDeviceID(), contract.NewDeviceID(), contract.NewDeviceID()
	c := &Call{
		ID:            contract.NewCallID(),
		Version:       4,
		Direction:     contract.DirectionInbound,
		State:         contract.StateEnded,
		EndReason:     contract.EndCompleted,
		Remote:        contract.RemoteParty{Number: "+31201234567", Presentation: contract.PresentationAllowed},
		OwnerDeviceID: owner,
		Devices: map[contract.DeviceID]contract.DeviceCallState{
			owner: contract.DeviceAnswered, other: contract.DeviceAnsweredElsewhere,
		},
		CreatedAt:  now,
		AnsweredAt: &answered,
		EndedAt:    &ended,
	}
	r := NewHistoryRecord(c, "iPhone Duo")
	c.Devices[other] = contract.DeviceCleared // later changes to the call do not reach the record

	e := r.EntryFor(other)
	if e.Device != contract.DeviceAnsweredElsewhere || e.Outcome != contract.OutcomeAnswered ||
		e.HandledBy == nil || e.HandledBy.DeviceID != owner || e.HandledBy.Name != "iPhone Duo" {
		t.Fatalf("entry for the other phone: %+v", e)
	}
	if fe := e.Validate(); fe != nil {
		t.Fatalf("entry invalid: %v", fe)
	}
	if e := r.EntryFor(outsider); e.Device != "" || e.Validate() != nil {
		t.Fatalf("entry for an uninvolved device: %+v", e)
	}
	// No owner (or an unknown owner device): no handled_by.
	c.OwnerDeviceID = ""
	c.AnsweredAt = nil
	c.EndReason = contract.EndTimeout
	if e := NewHistoryRecord(c, "").EntryFor(owner); e.HandledBy != nil || e.Outcome != contract.OutcomeMissed {
		t.Fatalf("unanswered entry: %+v", e)
	}
}

// TestHistorySummaryFollowsTheTranscript: the summary shows only with a
// ready transcript, survives the call's later snapshot and goes when the
// transcript stops being ready.
func TestHistorySummaryFollowsTheTranscript(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	t0 := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	answered := func() *HistoryRecord {
		r := testRecord(1, t0)
		at := t0.Add(5 * time.Second)
		r.AnsweredAt, r.EndReason = &at, contract.EndCompleted
		r.HandledBy = &contract.HandledBy{DeviceID: contract.NewDeviceID(), Name: "iPhone"}
		return r
	}
	r := answered()
	r.Transcript, r.Summary = contract.TranscriptReady, "De garage belt morgen terug."
	st.AddHistory(r)
	if e := r.EntryFor(""); e.Summary != r.Summary || e.Validate() != nil {
		t.Fatalf("ready entry: %+v", e)
	}
	// A later snapshot of the same call keeps both.
	st.AddHistory(answered())
	if got := st.HistoryRecordFor(r.CallID); got.Transcript != contract.TranscriptReady || got.Summary != r.Summary {
		t.Fatalf("after a snapshot: %q %q", got.Transcript, got.Summary)
	}
	st.SummariesFilled = true
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, back, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if got := back.HistoryRecordFor(r.CallID); got == nil || got.Summary != r.Summary || !back.SummariesFilled {
		t.Fatalf("after a reload: %+v filled %v", got, back.SummariesFilled)
	}

	// Pending again (a new job): no summary.
	if prev, ok := st.SetHistoryTranscript(r.CallID, contract.TranscriptPending); !ok || prev != contract.TranscriptReady {
		t.Fatal("SetHistoryTranscript")
	}
	got := st.HistoryRecordFor(r.CallID)
	if got.Summary != "" || got.EntryFor("").Summary != "" {
		t.Fatalf("summary while pending: %q", got.Summary)
	}
	// A stray summary never shows without a ready transcript.
	got.Summary = "Over."
	if e := got.EntryFor(""); e.Summary != "" || e.Validate() != nil {
		t.Fatalf("stray summary shown: %+v", e)
	}
}
