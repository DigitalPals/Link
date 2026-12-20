package engine

import (
	"context"
	"errors"
	"sort"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// History search (POST /v1/history/search, docs/call-service-api.md 4.6).
//
// A search looks through the retained history entries after the cursor, in
// the history order, at each entry's summary, the message the assistant
// took, and the call's transcript file (every segment, the full summary and
// the assistant's own part of the conversation). Nothing is indexed, cached
// between searches or copied to disk, and neither the query nor what matched
// is logged.
//
// The engine lock is held only to snapshot the candidates and, at the end,
// to build the entries of the matches from the history as it is then, so an
// entry deleted or expired during the search is left out. Transcript files
// are read one at a time into a per-search reusable buffer under resultMu's
// read lock (released before scanning and folding), as GET
// /v1/calls/{id}/transcript does, and a file deleted meanwhile is skipped.
// Scratch buffers are zeroed and released before SearchHistory returns.

// maxConcurrentHistorySearches is how many searches read transcripts at
// once; more wait their turn (or give up when their request ends).
const maxConcurrentHistorySearches = 2

// historySearchBudget bounds one search's scan. A search that runs out of
// it answers with what it found so far and a next_before at the last entry
// it looked at, so the app's next page carries on from there. A variable so
// tests can shorten it.
var historySearchBudget = 5 * time.Second

// historySearchGate limits concurrent searches. Its zero value is ready.
type historySearchGate struct {
	once  sync.Once
	slots chan struct{}
}

func (g *historySearchGate) acquire(ctx context.Context) error {
	g.once.Do(func() { g.slots = make(chan struct{}, maxConcurrentHistorySearches) })
	select {
	case g.slots <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (g *historySearchGate) release() { <-g.slots }

// historySearchCandidate is what the scan needs of one history record,
// copied under the lock.
type historySearchCandidate struct {
	id        contract.CallID
	startedAt time.Time
	summary   string
	message   *contract.AssistantMessage
	// file: the call has a transcript file worth reading: a ready
	// transcript, or the assistant's part of a call still waiting for the
	// rest.
	file bool
}

func (c historySearchCandidate) cursor() contract.HistoryCursor {
	return contract.HistoryCursor{StartedAt: c.startedAt, CallID: c.id}
}

// errHistorySearchGone: the request ended before the search did.
var errHistorySearchGone = apiErr(contract.ErrServiceUnavailable, "the search was cancelled")

// SearchHistory answers POST /v1/history/search: one page of the history
// entries whose transcript, summary or assistant message holds the query,
// as GET /v1/history would show them, DefaultHistoryLimit entries a page.
// ctx is the request's: when it ends the search stops.
func (e *Engine) SearchHistory(ctx context.Context, deviceID contract.DeviceID, req contract.HistorySearchRequest) (contract.HistoryResponse, *APIError) {
	q, fe := req.Validate()
	if fe != nil {
		msg := "query must be 1 to 120 characters of text"
		if fe.Field == contract.HistorySearchFieldBefore {
			msg = "before must be a next_before the server produced"
		}
		return contract.HistoryResponse{}, fieldAPIErr(fe.Code, fe.Field, msg)
	}
	if err := e.historySearch.acquire(ctx); err != nil {
		return contract.HistoryResponse{}, errHistorySearchGone
	}
	defer e.historySearch.release()

	candidates, files := e.historySearchCandidates(q.Before)
	limit := contract.DefaultHistoryLimit
	deadline := time.Now().Add(historySearchBudget)
	matcher := newHistoryFoldMatcher(req.Query)
	defer matcher.clear()
	var scanBuf store.TranscriptSearchBuf
	defer scanBuf.Clear()

	// Up to limit+1 matches: the one past the page says whether there is a
	// next page.
	var matched []historySearchCandidate
	next := ""
	for i, c := range candidates {
		if ctx.Err() != nil {
			return contract.HistoryResponse{}, errHistorySearchGone
		}
		if i > 0 && time.Now().After(deadline) {
			next = candidates[i-1].cursor().String()
			break
		}
		if !e.historySearchMatches(&matcher, &scanBuf, c, files) {
			continue
		}
		if len(matched) == limit {
			next = matched[limit-1].cursor().String()
			break
		}
		matched = append(matched, c)
	}
	return contract.HistoryResponse{Entries: e.historySearchEntries(deviceID, matched), NextBefore: next}, nil
}

// historySearchCandidates snapshots the history records after before (all
// when nil), in the history order.
func (e *Engine) historySearchCandidates(before *contract.HistoryCursor) ([]historySearchCandidate, *store.TranscriptFiles) {
	defer e.lockForRead()()
	start := 0
	if before != nil {
		start = sort.Search(len(e.state.History), func(i int) bool {
			r := e.state.History[i]
			return before.After(r.StartedAt, r.CallID)
		})
	}
	records := e.state.History[start:]
	out := make([]historySearchCandidate, 0, len(records))
	for _, r := range records {
		c := historySearchCandidate{id: r.CallID, startedAt: r.StartedAt}
		if r.Transcript == contract.TranscriptReady {
			c.summary = r.Summary
		}
		if r.Assistant != nil && r.Assistant.Message != nil {
			m := *r.Assistant.Message
			c.message = &m
		}
		c.file = e.transcriptIDs[r.CallID] && (r.Transcript == contract.TranscriptReady ||
			(r.Transcript == contract.TranscriptPending && r.Assistant != nil))
		out = append(out, c)
	}
	return out, e.transcripts
}

// historySearchMatches reports whether a candidate holds the query. Its
// own fields are checked first, so most matches need no file. Transcript
// bytes are read into buf under resultMu's read lock, then scanned and
// folded outside the lock.
func (e *Engine) historySearchMatches(m *historyFoldMatcher, buf *store.TranscriptSearchBuf, c historySearchCandidate, files *store.TranscriptFiles) bool {
	if m.matchString(c.summary) {
		return true
	}
	if msg := c.message; msg != nil && (m.matchString(msg.CallerName) || m.matchString(msg.Reason) || m.matchString(msg.CallbackNumber)) {
		return true
	}
	if !c.file || files == nil {
		return false
	}
	e.resultMu.RLock()
	raw, err := files.ReadRaw(c.id, buf)
	e.resultMu.RUnlock()
	if err != nil {
		if !errors.Is(err, store.ErrNoTranscript) {
			e.log.Warn("history search: reading a transcript failed", "call_id", c.id)
		}
		return false // deleted meanwhile, or unreadable
	}
	m.reset()
	found, err := store.ScanTranscriptJSON(c.id, raw, buf, m.reset, m.feedField)
	if err != nil {
		m.clearScratch()
		// JSON errors can quote the offending value from the transcript.
		e.log.Warn("history search: decoding a transcript failed", "call_id", c.id)
		return false
	}
	if found {
		m.reset()
		return true
	}
	return m.flush()
}

// historySearchEntries builds the entries of the matches from the history
// as it is now: an entry deleted or expired during the search is left out.
func (e *Engine) historySearchEntries(deviceID contract.DeviceID, matched []historySearchCandidate) []contract.HistoryEntry {
	out := make([]contract.HistoryEntry, 0, len(matched))
	if len(matched) == 0 {
		return out
	}
	want := make(map[contract.CallID]bool, len(matched))
	for _, c := range matched {
		want[c.id] = true
	}
	defer e.lockForRead()()
	for _, r := range e.state.History {
		// Retention can remove every searchable field while leaving the
		// call in Recents. A match itself would reveal the expired text.
		searchable := r.Transcript == contract.TranscriptReady ||
			(r.Transcript == contract.TranscriptPending && r.Assistant != nil) ||
			(r.Assistant != nil && r.Assistant.Message != nil)
		if want[r.CallID] && searchable {
			out = append(out, e.state.HistoryEntryFor(r, deviceID))
		}
	}
	return out
}
