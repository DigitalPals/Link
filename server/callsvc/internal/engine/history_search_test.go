package engine

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// searchCallID is the call id of history record n.
func searchCallID(n int) contract.CallID {
	return contract.CallID(fmt.Sprintf("00000000-0000-4000-8000-%012d", n))
}

// addSearchRecord adds an ended inbound call n, n minutes before base, with
// a ready transcript of segs when segs is not nil.
func addSearchRecord(t *testing.T, e *Engine, base time.Time, n int, mod func(*store.HistoryRecord), segs ...string) contract.CallID {
	t.Helper()
	id := searchCallID(n)
	started := base.Add(-time.Duration(n) * time.Minute).UTC().Truncate(time.Second)
	answered := started.Add(5 * time.Second)
	r := &store.HistoryRecord{
		CallID:     id,
		Direction:  contract.DirectionInbound,
		EndReason:  contract.EndCompleted,
		Remote:     contract.RemoteParty{Number: "+31612345678"},
		Devices:    map[contract.DeviceID]contract.DeviceCallState{},
		StartedAt:  started,
		AnsweredAt: &answered,
		EndedAt:    started.Add(time.Minute),
	}
	if segs != nil {
		r.Transcript = contract.TranscriptReady
	}
	if mod != nil {
		mod(r)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.state.AddHistory(r)
	if segs != nil {
		rec := &store.TranscriptRecord{TranscriptResponse: contract.TranscriptResponse{
			CallID: id, State: contract.TranscriptReady, Language: "nl", Segments: []contract.TranscriptSegment{}}}
		for i, s := range segs {
			rec.Segments = append(rec.Segments, contract.TranscriptSegment{
				Speaker: contract.SpeakerRemote, StartMS: int64(i * 1000), EndMS: int64(i*1000 + 900), Text: s})
		}
		if r.Assistant != nil {
			rec.AssistantPart = rec.Segments
		}
		if err := e.transcripts.Write(rec); err != nil {
			t.Fatal(err)
		}
		e.transcriptIDs[id] = true
	}
	return id
}

func search(t *testing.T, e *Engine, query, before string) contract.HistoryResponse {
	t.Helper()
	req := contract.HistorySearchRequest{Query: query}
	if before != "" {
		req.Before = &before
	}
	resp, apiErr := e.SearchHistory(context.Background(), "", req)
	if apiErr != nil {
		t.Fatalf("search %q: %v", query, apiErr)
	}
	if resp.Entries == nil {
		t.Fatal("entries must not be nil")
	}
	return resp
}

func searchIDs(resp contract.HistoryResponse) []contract.CallID {
	out := make([]contract.CallID, len(resp.Entries))
	for i, e := range resp.Entries {
		out[i] = e.CallID
	}
	return out
}

func TestSearchHistoryFindsTranscriptsSummariesAndMessages(t *testing.T) {
	h := newTestHarness(t, nil)
	e := h.eng
	base := time.Now()

	seg := addSearchRecord(t, e, base, 1, nil, "Goedemiddag.", "Ik bel over de AFSPRAAK van morgen.")
	sum := addSearchRecord(t, e, base, 2, func(r *store.HistoryRecord) { r.Summary = "Afspraak verzet naar vrijdag." }, "Hallo.")
	msg := addSearchRecord(t, e, base, 3, func(r *store.HistoryRecord) {
		r.Transcript = ""
		r.Assistant = &contract.HistoryAssistant{AnsweredAt: r.StartedAt, Outcome: contract.AssistantMessageTaken,
			Message: &contract.AssistantMessage{CallerName: "Zoë", Reason: "Vraag over de afspraak bij het café"}}
	})
	asst := addSearchRecord(t, e, base, 4, func(r *store.HistoryRecord) {
		r.Transcript = contract.TranscriptPending
		r.AnsweredAt = nil
		r.Assistant = &contract.HistoryAssistant{AnsweredAt: r.StartedAt, Outcome: contract.AssistantPutThrough}
	}, "Ik wil graag een áfspraak maken.")
	addSearchRecord(t, e, base, 5, nil, "Niets te zien hier.")
	addSearchRecord(t, e, base, 6, nil) // no transcript at all
	// A failed transcript's file is not searched.
	failed := addSearchRecord(t, e, base, 7, nil, "Een afspraak die niemand mag zien.")
	e.mu.Lock()
	e.state.HistoryRecordFor(failed).Transcript = contract.TranscriptFailed
	e.mu.Unlock()

	got := searchIDs(search(t, e, "  afspraak ", ""))
	want := []contract.CallID{seg, sum, msg, asst}
	if fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("afspraak: got %v, want %v", got, want)
	}
	for q, want := range map[string][]contract.CallID{
		"CAFE":        {msg},
		"zoe":         {msg},
		"van  morgen": {seg},
		"spraak verz": {sum},
		"vrijdag":     {sum},
		"nergens":     {},
	} {
		if got := searchIDs(search(t, e, q, "")); fmt.Sprint(got) != fmt.Sprint(want) {
			t.Errorf("%q: got %v, want %v", q, got, want)
		}
	}
	// The entry is the one GET /v1/history gives.
	list := e.ListHistory("", contract.HistoryQuery{Limit: 10})
	res := search(t, e, "afspraak", "")
	if !reflect.DeepEqual(res.Entries[0], list.Entries[0]) {
		t.Fatalf("entry differs:\n%+v\n%+v", res.Entries[0], list.Entries[0])
	}
	if strings.Contains(h.logs.String(), "afspraak") {
		t.Fatal("the query reached the log")
	}
}

func TestSearchHistoryPagesLikeHistory(t *testing.T) {
	h := newTestHarness(t, nil)
	e := h.eng
	base := time.Now()
	var want []contract.CallID
	for n := 1; n <= 2*contract.DefaultHistoryLimit+7; n++ {
		if n%3 == 0 {
			addSearchRecord(t, e, base, n, nil, "geen treffer")
			continue
		}
		want = append(want, addSearchRecord(t, e, base, n, nil, fmt.Sprintf("afspraak %d", n)))
	}
	var got []contract.CallID
	before := ""
	for pages := 1; ; pages++ {
		res := search(t, e, "afspraak", before)
		got = append(got, searchIDs(res)...)
		if res.NextBefore == "" {
			break
		}
		if len(res.Entries) != contract.DefaultHistoryLimit {
			t.Fatalf("page %d: %d entries with a next_before", pages, len(res.Entries))
		}
		if pages > 10 {
			t.Fatal("paging does not end")
		}
		before = res.NextBefore
	}
	if fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("got %d ids, want %d", len(got), len(want))
	}

	// Exactly a full page of matches: no next_before.
	h2 := newTestHarness(t, nil)
	for n := 1; n <= contract.DefaultHistoryLimit; n++ {
		addSearchRecord(t, h2.eng, base, n, nil, "afspraak")
	}
	addSearchRecord(t, h2.eng, base, contract.DefaultHistoryLimit+1, nil, "niets")
	if res := search(t, h2.eng, "afspraak", ""); len(res.Entries) != contract.DefaultHistoryLimit || res.NextBefore != "" {
		t.Fatalf("full last page: %d entries, next %q", len(res.Entries), res.NextBefore)
	}
}

func TestSearchHistoryLeavesOutDeletedEntries(t *testing.T) {
	h := newTestHarness(t, nil)
	e := h.eng
	base := time.Now()
	a := addSearchRecord(t, e, base, 1, nil, "afspraak")
	b := addSearchRecord(t, e, base, 2, nil, "afspraak")

	// b goes between the scan and the answer: the scan already matched it.
	cands, files := e.historySearchCandidates(nil)
	m := newHistoryFoldMatcher("afspraak")
	defer m.clear()
	var scanBuf store.TranscriptSearchBuf
	defer scanBuf.Clear()
	var matched []historySearchCandidate
	for _, c := range cands {
		if e.historySearchMatches(&m, &scanBuf, c, files) {
			matched = append(matched, c)
		}
	}
	if len(matched) != 2 {
		t.Fatalf("matched %d", len(matched))
	}
	if apiErr := e.DeleteHistory("", contract.HistoryDeleteRequest{CallIDs: []contract.CallID{b}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	entries := e.historySearchEntries("", matched)
	if len(entries) != 1 || entries[0].CallID != a {
		t.Fatalf("entries after delete: %+v", entries)
	}
	// The transcript file went too: a later scan reads nothing.
	if e.historySearchMatches(&m, &scanBuf, matched[1], files) {
		t.Fatal("a deleted call's transcript still matched")
	}
	if got := searchIDs(search(t, e, "afspraak", "")); len(got) != 1 || got[0] != a {
		t.Fatalf("search after delete: %v", got)
	}
}

func TestSearchHistoryBudgetAndCancellation(t *testing.T) {
	h := newTestHarness(t, nil)
	e := h.eng
	base := time.Now()
	for n := 1; n <= 5; n++ {
		addSearchRecord(t, e, base, n, nil, "niets")
	}

	// Out of budget: an empty page that carries on after the entry looked at.
	old := historySearchBudget
	historySearchBudget = -time.Second
	res := search(t, e, "afspraak", "")
	historySearchBudget = old
	if len(res.Entries) != 0 || res.NextBefore == "" {
		t.Fatalf("out of budget: %+v", res)
	}
	c, ok := contract.ParseHistoryCursor(res.NextBefore)
	if !ok || c.CallID != searchCallID(1) {
		t.Fatalf("cursor %q", res.NextBefore)
	}

	// A request that ended: service_unavailable, nothing else.
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, apiErr := e.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "afspraak"}); apiErr == nil ||
		apiErr.Code != contract.ErrServiceUnavailable {
		t.Fatalf("cancelled: %v", apiErr)
	}

	// Every slot taken: a search waits, and gives up with its request.
	for range maxConcurrentHistorySearches {
		if err := e.historySearch.acquire(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	ctx, cancel = context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	if _, apiErr := e.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "afspraak"}); apiErr == nil ||
		apiErr.Code != contract.ErrServiceUnavailable {
		t.Fatalf("busy: %v", apiErr)
	}
	for range maxConcurrentHistorySearches {
		e.historySearch.release()
	}
	if res := search(t, e, "niets", ""); len(res.Entries) != 5 {
		t.Fatalf("after release: %d", len(res.Entries))
	}
}

func TestSearchHistoryValidation(t *testing.T) {
	h := newTestHarness(t, nil)
	bad := "nope"
	for _, tc := range []struct {
		req   contract.HistorySearchRequest
		field string
	}{
		{contract.HistorySearchRequest{Query: ""}, "query"},
		{contract.HistorySearchRequest{Query: " \t\n "}, "query"},
		{contract.HistorySearchRequest{Query: strings.Repeat("é", 121)}, "query"},
		{contract.HistorySearchRequest{Query: "a\x00b"}, "query"},
		{contract.HistorySearchRequest{Query: "́́"}, "query"},
		{contract.HistorySearchRequest{Query: "afspraak", Before: &bad}, "before"},
	} {
		_, apiErr := h.eng.SearchHistory(context.Background(), "", tc.req)
		if apiErr == nil || apiErr.Code != contract.ErrInvalidField || apiErr.Field != tc.field {
			t.Errorf("%+v: %v", tc.req, apiErr)
		}
	}
	if _, apiErr := h.eng.SearchHistory(context.Background(), "", contract.HistorySearchRequest{Query: " " + strings.Repeat("é", 120) + " "}); apiErr != nil {
		t.Errorf("120 characters: %v", apiErr)
	}
}

func TestHistoryFoldParityAllUnicode(t *testing.T) {
	// Verify every valid Unicode scalar value folds identically to contract.HistoryTextMatcher.
	var sb, bb []byte
	for r := rune(0); r <= unicode.MaxRune; r++ {
		if r >= 0xD800 && r <= 0xDFFF {
			continue // UTF-16 surrogates are not valid UTF-8
		}
		src := "|" + string(r) + "|"
		sb = appendFoldedString(sb[:0], src)
		bb = appendFoldedBytes(bb[:0], []byte(src))
		if string(sb) != string(bb) {
			t.Fatalf("U+%04X: string fold %q != bytes fold %q", r, sb, bb)
		}
		got := string(sb)
		// Double-containment proves fold(got) == fold(src) verbatim, and idempotence proves got is already folded.
		if !contract.NewHistoryTextMatcher(got).Match(src) || !contract.NewHistoryTextMatcher(src).Match(got) {
			t.Fatalf("U+%04X: mismatch with contract matcher: src=%q got=%q", r, src, got)
		}
		if re := string(appendFoldedString(nil, got)); re != got {
			t.Fatalf("U+%04X: fold not idempotent: %q -> %q", r, got, re)
		}
	}

	// Edge cases: whitespace runs, Unicode spaces, combining marks around spaces,
	// ligatures, special case-folds (İ, ı, ſ, K, Å, µ), and invalid UTF-8 bytes.
	samples := []string{
		"",
		"   \t\r\n\u00a0\u2000\u3000  ",
		"  \u0301  hello \u0308  world  ",
		"a \u0301 b",
		"a\u0301b",
		"Café Zoë ß Æ Œ Ĳ Þ ø đ ħ ł ŀ ŧ",
		"İ ı ſ K Å µ × ÷ ĸ ŉ ŋ",
		"alpha\x00beta",
		"bad\xffutf8\xc3end",
	}
	queries := []string{
		"hello world",
		"a b",
		"ab",
		"cafe zoe ss ae oe ij th o d h l l t",
		"i i s k a μ",
		"bad\ufffdutf8\ufffdend",
	}
	for _, q := range queries {
		ref := contract.NewHistoryTextMatcher(q)
		fast := newHistoryFoldMatcher(q)
		for _, s := range samples {
			if got, want := fast.matchString(s), ref.Match(s); got != want {
				t.Errorf("matchString(%q, %q) = %v, want %v", q, s, got, want)
			}
			fast.reset()
			matched := fast.feedField([]byte(s))
			if !matched {
				matched = fast.flush()
			}
			if matched != ref.Match(s) {
				t.Errorf("feedField(%q, %q) = %v, want %v", q, s, matched, ref.Match(s))
			}
		}
		fast.clear()
	}

	// Segment boundary isolation: a multi-word query must never match across two separate segments,
	// and matches right across/after the chunk flush boundary must never be missed.
	m := newHistoryFoldMatcher("alpha beta")
	defer m.clear()
	m.reset()
	if m.feedField([]byte("ends with alpha")) || m.feedField([]byte("beta starts next")) || m.flush() {
		t.Fatal("query matched across separate segments")
	}

	longFiller := []byte(strings.Repeat("woord ", 2000)) // > historySearchChunkBytes
	target := newHistoryFoldMatcher("koffiepause")
	defer target.clear()
	target.reset()
	matched := target.feedField(longFiller)
	if !matched {
		matched = target.feedField([]byte("straks na de KOFFIEPAUSE verder"))
	}
	if !matched {
		matched = target.flush()
	}
	if !matched {
		t.Fatal("match after >8 KiB chunk flush was missed")
	}
}

func TestSearchHistoryReflectsEditsAndSummaryRefresh(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	e := env.eng

	id := env.recordedCall("edit-refresh", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := e.ClaimTranscriptJob(ctx, 0)
	if job == nil {
		t.Fatal("missing initial transcript job")
	}
	initial := contract.WorkerResultRequest{
		Language: "nl",
		Summary:  "Eerste samenvatting over levering. " + strings.Repeat("Extra context zonder sleutelwoord. ", 6) + "Volledige regel: bakkerij.",
		Segments: []contract.WorkerSegment{
			{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 1200, Text: "We spreken over het oudewoord van vandaag."},
			{Track: contract.WorkerTrackOwner, StartMS: 1300, EndMS: 2400, Text: "Prima, genoteerd."},
		},
		Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
	}
	if err := e.TranscriptResult(job.JobID, initial); err != nil {
		t.Fatal(err)
	}

	// Both segment text and the full summary beyond 160 chars match initially.
	for _, q := range []string{"oudewoord", "eerste samenvatting", "bakkerij"} {
		if got := searchIDs(search(t, e, q, "")); !slices.Equal(got, []contract.CallID{id}) {
			t.Fatalf("initial search %q: got %v, want [%s]", q, got, id)
		}
	}

	// Edit segment 0: replaces "oudewoord" with "nieuwecorrectie" and clears the summary pending refresh.
	idx := 0
	if _, err := e.PatchTranscript(id, contract.TranscriptPatchRequest{
		Index:    &idx,
		Expected: "We spreken over het oudewoord van vandaag.",
		Text:     "We spreken over de nieuwecorrectie van vandaag.",
	}); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "nieuwecorrectie", "")); !slices.Equal(got, []contract.CallID{id}) {
		t.Fatalf("after edit search nieuwecorrectie: got %v", got)
	}
	for _, stale := range []string{"oudewoord", "eerste samenvatting", "bakkerij"} {
		if got := searchIDs(search(t, e, stale, "")); len(got) != 0 {
			t.Fatalf("after edit stale term %q still matched: %v", stale, got)
		}
	}

	// Worker finishes the summary refresh with a new full summary.
	sjob := e.ClaimWorkerJob(ctx, 0, WorkerFeatures{Corrections: true})
	if sjob == nil || sjob.Kind != contract.WorkerJobKindSummary {
		t.Fatalf("expected summary job, got %+v", sjob)
	}
	refreshed := contract.WorkerResultRequest{
		Language: "nl",
		Summary:  "Vernieuwde samenvatting. " + strings.Repeat("Aanvullende beschrijving zonder trefwoord. ", 6) + "Slotzin: tandartspraktijk.",
		Segments: []contract.WorkerSegment{},
		Models:   contract.WorkerModels{LLM: "gemma-4-31b"},
	}
	if err := e.TranscriptResult(sjob.JobID, refreshed); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{"nieuwecorrectie", "vernieuwde samenvatting", "tandartspraktijk"} {
		if got := searchIDs(search(t, e, q, "")); !slices.Equal(got, []contract.CallID{id}) {
			t.Fatalf("after summary refresh %q: got %v, want [%s]", q, got, id)
		}
	}
	if got := searchIDs(search(t, e, "bakkerij", "")); len(got) != 0 {
		t.Fatalf("old summary still matched after refresh: %v", got)
	}
}

func TestSearchHistoryReflectsShorterRetentionAndExpiry(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	e := env.eng

	// Call A recorded at day 0.
	callA := env.recordedCall("ret-old", 10*time.Second)
	env.clock.Add(10 * time.Second)
	jobA := e.ClaimTranscriptJob(ctx, 0)
	if jobA == nil {
		t.Fatal("missing jobA")
	}
	if err := e.TranscriptResult(jobA.JobID, contract.WorkerResultRequest{
		Language: "nl",
		Summary:  "Oude afspraak besproken.",
		Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: "Oude afspraak over sleutel."}},
		Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
	}); err != nil {
		t.Fatal(err)
	}

	// Call B recorded 8 days later.
	env.clock.Add(8 * 24 * time.Hour)
	callB := env.recordedCall("ret-new", 10*time.Second)
	env.clock.Add(10 * time.Second)
	jobB := e.ClaimTranscriptJob(ctx, 0)
	if jobB == nil {
		t.Fatal("missing jobB")
	}
	if err := e.TranscriptResult(jobB.JobID, contract.WorkerResultRequest{
		Language: "nl",
		Summary:  "Recente afspraak besproken.",
		Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: "Recente afspraak over factuur."}},
		Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
	}); err != nil {
		t.Fatal(err)
	}

	// Advance 2 days: call A is 10 days old, call B is 2 days old. Both match under 90-day retention.
	env.clock.Add(2 * 24 * time.Hour)
	if got := searchIDs(search(t, e, "afspraak", "")); !slices.Equal(got, []contract.CallID{callB, callA}) {
		t.Fatalf("before shortening: got %v, want [%s %s]", got, callB, callA)
	}

	// Shorten retention to 7 days: call A must immediately disappear from search.
	if _, err := e.PatchSettings(env.devID, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI:      &contract.AISettingsPatch{RetentionDays: ptr(7)},
	}); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "afspraak", "")); !slices.Equal(got, []contract.CallID{callB}) {
		t.Fatalf("after shortening to 7d: got %v, want [%s]", got, callB)
	}
	if got := searchIDs(search(t, e, "sleutel", "")); len(got) != 0 {
		t.Fatalf("expired call A text still matched: %v", got)
	}

	// Advance 6 more days: call B is now 8 days old and expires on the next search.
	env.clock.Add(6 * 24 * time.Hour)
	if got := searchIDs(search(t, e, "afspraak", "")); len(got) != 0 {
		t.Fatalf("after call B expired: got %v, want empty", got)
	}
	if got := searchIDs(search(t, e, "factuur", "")); len(got) != 0 {
		t.Fatalf("expired call B text still matched: %v", got)
	}
}

func TestSearchHistoryReflectsOlderFileCopyAndCorruptFile(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	e := env.eng

	id := env.recordedCall("older-copy", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := e.ClaimTranscriptJob(ctx, 0)
	if job == nil {
		t.Fatal("missing job")
	}
	if err := e.TranscriptResult(job.JobID, contract.WorkerResultRequest{
		Language: "nl",
		Summary:  "Huidige tekst.",
		Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: "nieuweversie van de tekst"}},
		Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
	}); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "nieuweversie", "")); !slices.Equal(got, []contract.CallID{id}) {
		t.Fatalf("initial search: got %v", got)
	}

	// Replace the transcript file on disk directly with an older same-length copy
	// whose mtime is 24 hours earlier (simulating an older file restore).
	path := filepath.Join(env.dir, "state", "transcripts", string(id)+".json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	older := strings.ReplaceAll(string(raw), "nieuweversie", "ouderekopie!")
	if len(older) != len(raw) {
		t.Fatalf("expected same-length replacement: %d vs %d", len(older), len(raw))
	}
	if err := os.WriteFile(path, []byte(older), 0o600); err != nil {
		t.Fatal(err)
	}
	past := time.Now().Add(-24 * time.Hour)
	if err := os.Chtimes(path, past, past); err != nil {
		t.Fatal(err)
	}

	if got := searchIDs(search(t, e, "ouderekopie", "")); !slices.Equal(got, []contract.CallID{id}) {
		t.Fatalf("older file copy did not match: got %v", got)
	}
	if got := searchIDs(search(t, e, "nieuweversie", "")); len(got) != 0 {
		t.Fatalf("replaced text still matched after older file copy: got %v", got)
	}

	// A truncated/corrupt transcript file must never match even if the query appears before corruption.
	corrupt := `{"call_id":"` + string(id) + `","state":"ready","segments":[{"text":"corruptzoekterm"`
	if err := os.WriteFile(path, []byte(corrupt), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "corruptzoekterm", "")); len(got) != 0 {
		t.Fatalf("corrupt transcript matched: %v", got)
	}
	if strings.Contains(env.logs.String(), "corruptzoekterm") {
		t.Fatal("query leaked into warning log")
	}

	// A valid JSON file belonging to a different call_id must not match either.
	otherID := searchCallID(999)
	mismatched := `{"call_id":"` + string(otherID) + `","state":"ready","segments":[{"text":"verkeerdecall"}]}`
	if err := os.WriteFile(path, []byte(mismatched), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "verkeerdecall", "")); len(got) != 0 {
		t.Fatalf("mismatched call_id transcript matched: %v", got)
	}
}

func TestSearchHistoryBudgetPartialPageResume(t *testing.T) {
	h := newTestHarness(t, nil)
	e := h.eng
	base := time.Now()
	var want []contract.CallID
	for n := 1; n <= 12; n++ {
		if n%2 == 1 {
			want = append(want, addSearchRecord(t, e, base, n, nil, fmt.Sprintf("afspraak %d", n)))
		} else {
			addSearchRecord(t, e, base, n, nil, "niets")
		}
	}

	// Negative budget stops after examining 1 candidate per page (returning partial/empty pages
	// with next_before until the entire history has been traversed).
	old := historySearchBudget
	historySearchBudget = -time.Second
	defer func() { historySearchBudget = old }()

	var got []contract.CallID
	before := ""
	pages := 0
	for {
		pages++
		res := search(t, e, "afspraak", before)
		got = append(got, searchIDs(res)...)
		if res.NextBefore == "" {
			break
		}
		if pages > 20 {
			t.Fatal("budgeted paging did not terminate")
		}
		before = res.NextBefore
	}
	if pages < 12 {
		t.Fatalf("expected budgeted paging to span 12 pages, got %d", pages)
	}
	if !slices.Equal(got, want) {
		t.Fatalf("budgeted resume mismatch:\ngot:  %v\nwant: %v", got, want)
	}
}

func TestSearchHistoryConcurrentMutationsRace(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	e := env.eng

	// Seed 24 calls with transcripts on disk.
	ids := make([]contract.CallID, 0, 24)
	for i := 0; i < 24; i++ {
		env.clock.Add(time.Minute)
		id := env.recordedCall(fmt.Sprintf("race-%d", i), 10*time.Second)
		env.clock.Add(10 * time.Second)
		job := e.ClaimTranscriptJob(ctx, 0)
		if job == nil {
			t.Fatalf("missing job %d", i)
		}
		if err := e.TranscriptResult(job.JobID, contract.WorkerResultRequest{
			Language: "nl",
			Summary:  fmt.Sprintf("Samenvatting %d.", i),
			Segments: []contract.WorkerSegment{
				{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: fmt.Sprintf("Gesprek %d over afspraak en café.", i)},
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
		}); err != nil {
			t.Fatal(err)
		}
		ids = append(ids, id)
	}

	var wg sync.WaitGroup
	stop := make(chan struct{})

	// Concurrent searchers (including cancellations and distinct queries) exceeding semaphore slots.
	for s := 0; s < 4; s++ {
		wg.Add(1)
		go func(worker int) {
			defer wg.Done()
			queries := []string{"afspraak", "cafe", "gecorrigeerd", "vernieuwd", "niets"}
			for iter := 0; ; iter++ {
				select {
				case <-stop:
					return
				default:
				}
				q := queries[(worker+iter)%len(queries)]
				sctx := ctx
				var cancel context.CancelFunc
				if iter%7 == 0 {
					sctx, cancel = context.WithTimeout(ctx, time.Millisecond)
				}
				resp, apiErr := e.SearchHistory(sctx, env.devID, contract.HistorySearchRequest{Query: q})
				if cancel != nil {
					cancel()
				}
				if apiErr != nil && apiErr.Code != contract.ErrServiceUnavailable {
					t.Errorf("unexpected search error: %v", apiErr)
					return
				}
				if apiErr == nil && resp.Entries == nil {
					t.Error("nil Entries slice on 200 response")
					return
				}
			}
		}(s)
	}

	// Concurrent editor + summary refresher.
	wg.Add(1)
	go func() {
		defer wg.Done()
		idx := 0
		for i := 0; i < 8; i++ {
			id := ids[i]
			oldText := fmt.Sprintf("Gesprek %d over afspraak en café.", i)
			newText := fmt.Sprintf("Gesprek %d gecorrigeerd.", i)
			if _, err := e.PatchTranscript(id, contract.TranscriptPatchRequest{
				Index: &idx, Expected: oldText, Text: newText,
			}); err != nil {
				continue
			}
			if sjob := e.ClaimWorkerJob(ctx, 0, WorkerFeatures{Corrections: true}); sjob != nil && sjob.Kind == contract.WorkerJobKindSummary {
				_ = e.TranscriptResult(sjob.JobID, contract.WorkerResultRequest{
					Language: "nl",
					Summary:  fmt.Sprintf("Vernieuwd %d.", i),
					Segments: []contract.WorkerSegment{},
					Models:   contract.WorkerModels{LLM: "gemma-4-31b"},
				})
			}
		}
	}()

	// Concurrent deleter + retention policy toggle.
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 16; i < 24; i++ {
			_ = e.DeleteHistory(env.devID, contract.HistoryDeleteRequest{CallIDs: []contract.CallID{ids[i]}})
			time.Sleep(time.Millisecond)
		}
		v := e.Settings().Version
		_, _ = e.PatchSettings(env.devID, contract.PatchSettingsRequest{
			Version: &v,
			AI:      &contract.AISettingsPatch{RetentionDays: ptr(30)},
		})
		close(stop)
	}()

	wg.Wait()

	// After all concurrent work stops, every search slot must be released and
	// deleted entries must not match while edited entries do.
	if got := searchIDs(search(t, e, "gecorrigeerd", "")); len(got) != 8 {
		t.Fatalf("after concurrent edits: got %d matches, want 8", len(got))
	}
	for _, delID := range ids[16:] {
		for _, id := range searchIDs(search(t, e, "afspraak", "")) {
			if id == delID {
				t.Fatalf("deleted entry %s still returned after concurrent mutations", delID)
			}
		}
	}
}

func TestSearchHistoryFollowsTranscriptReadDecoding(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	e := env.eng

	seedCall := func(tag string) (contract.CallID, string) {
		t.Helper()
		env.clock.Add(time.Minute)
		id := env.recordedCall(tag, 10*time.Second)
		env.clock.Add(10 * time.Second)
		job := e.ClaimTranscriptJob(ctx, 0)
		if job == nil {
			t.Fatalf("missing job for %s", tag)
		}
		if err := e.TranscriptResult(job.JobID, contract.WorkerResultRequest{
			Language: "nl",
			Summary:  "Neutrale samenvatting.",
			Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 500, Text: "Neutrale tekst."}},
			Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
		}); err != nil {
			t.Fatal(err)
		}
		return id, filepath.Join(env.dir, "state", "transcripts", string(id)+".json")
	}

	// Build >8 KiB of valid canonical segments matching "needle" to ensure chunk
	// flushes during fast-path scanning cannot leak a match when a later field fails.
	var bigSegs strings.Builder
	bigSegs.WriteString(`{"speaker":"remote","start_ms":0,"end_ms":500,"text":"eerste needle hier"}`)
	filler := strings.Repeat("vulling ", 40)
	for i := 1; i <= 35; i++ {
		fmt.Fprintf(&bigSegs, `,{"speaker":"owner","start_ms":%d,"end_ms":%d,"text":"%s"}`, i*1000, i*1000+500, filler)
	}

	// Files TranscriptFiles.Read rejects must never match in SearchHistory.
	badCases := []struct {
		name  string
		build func(id contract.CallID) []byte
	}{
		{
			name: "numeric overflow in a damaged transcript",
			build: func(id contract.CallID) []byte {
				return []byte(`{"call_id":"` + string(id) + `","segments":[{"text":"needle","end_ms":998877665544332211009988}]}`)
			},
		},
		{
			name: "wrong start_ms type",
			build: func(id contract.CallID) []byte {
				return []byte(`{"call_id":"` + string(id) + `","segments":[{"text":"needle","start_ms":"oops"}]}`)
			},
		},
		{
			name: "wrong models.stt type",
			build: func(id contract.CallID) []byte {
				return []byte(`{"call_id":"` + string(id) + `","summary":"needle","models":{"stt":false}}`)
			},
		},
		{
			name: "chunk-flushed match before wrong start_ms type",
			build: func(id contract.CallID) []byte {
				return []byte(`{"call_id":"` + string(id) + `","state":"ready","segments":[` + bigSegs.String() + `,{"speaker":"remote","start_ms":"oops","end_ms":99999,"text":"slot"}],"models":{"stt":"w"}}`)
			},
		},
		{
			name: "chunk-flushed match before wrong models.stt type",
			build: func(id contract.CallID) []byte {
				return []byte(`{"call_id":"` + string(id) + `","state":"ready","segments":[` + bigSegs.String() + `],"models":{"stt":false}}`)
			},
		},
	}

	for i, tc := range badCases {
		id, path := seedCall(fmt.Sprintf("bad-%d", i))
		raw := tc.build(id)
		if err := os.WriteFile(path, raw, 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := e.transcripts.Read(id); err == nil {
			t.Fatalf("%s: expected TranscriptFiles.Read to reject file", tc.name)
		}
	}
	if got := searchIDs(search(t, e, "needle", "")); len(got) != 0 {
		t.Fatalf("unreadable transcript matched in SearchHistory: %v", got)
	}
	if strings.Contains(env.logs.String(), "998877665544332211009988") || strings.Contains(env.logs.String(), "needle") || strings.Contains(env.logs.String(), "vulling") {
		t.Fatal("query or transcript text leaked into logs")
	}

	// Valid non-canonical files TranscriptFiles.Read accepts must match identically.
	unicodeID, unicodePath := seedCall("unicode-key")
	if err := os.WriteFile(unicodePath, []byte(`{"call_id":"`+string(unicodeID)+`","ſummary":"unicodeveld"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "unicodeveld", "")); !slices.Equal(got, []contract.CallID{unicodeID}) {
		t.Fatalf("Unicode case-folded summary key: got %v, want [%s]", got, unicodeID)
	}

	dupKeepID, dupKeepPath := seedCall("dup-null-keep")
	if err := os.WriteFile(dupKeepPath, []byte(`{"call_id":"`+string(dupKeepID)+`","summary":"blijftstaan","summary":null}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "blijftstaan", "")); !slices.Equal(got, []contract.CallID{dupKeepID}) {
		t.Fatalf("duplicate summary with trailing null: got %v, want [%s]", got, dupKeepID)
	}

	dupClearID, dupClearPath := seedCall("dup-null-clear")
	if err := os.WriteFile(dupClearPath, []byte(`{"call_id":"`+string(dupClearID)+`","segments":[{"text":"gewist"}],"segments":null}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := searchIDs(search(t, e, "gewist", "")); len(got) != 0 {
		t.Fatalf("duplicate segments cleared by null still matched: %v", got)
	}

	badUTF8ID, badUTF8Path := seedCall("invalid-utf8")
	if err := os.WriteFile(badUTF8Path, []byte("{\"call_id\":\""+string(badUTF8ID)+"\",\"state\":\"ready\",\"segments\":[{\"speaker\":\"remote\",\"start_ms\":0,\"end_ms\":100,\"text\":\"koffie\xffpauze\"}],\"models\":{\"stt\":\"w\"}}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if rec, err := e.transcripts.Read(badUTF8ID); err != nil || len(rec.Segments) != 1 || rec.Segments[0].Text != "koffie\ufffdpauze" {
		t.Fatalf("expected Read to decode invalid UTF-8 with U+FFFD: rec=%+v err=%v", rec, err)
	}
	if got := searchIDs(search(t, e, "pauze", "")); !slices.Equal(got, []contract.CallID{badUTF8ID}) {
		t.Fatalf("invalid UTF-8 file should still match valid words like Read: got %v, want [%s]", got, badUTF8ID)
	}
	if got := searchIDs(search(t, e, "koffiepauze", "")); len(got) != 0 {
		t.Fatalf("invalid UTF-8 byte should not be dropped: got %v", got)
	}
}

func TestHistoryFoldMatcherClearsScratchOnGrowthAndError(t *testing.T) {
	assertAllZero := func(name string, b []byte) {
		t.Helper()
		for i, c := range b {
			if c != 0 {
				t.Fatalf("%s not zeroed at byte %d (got 0x%02x)", name, i, c)
			}
		}
	}

	m := newHistoryFoldMatcher("geheime zoekterm")
	m.reset()
	m.feedField([]byte("korte vertrouwelijke tekst"))
	oldScratch := m.scratch[:cap(m.scratch)]

	// Feed a single >16 KiB field containing invalid UTF-8 expansion (0xff -> 3-byte U+FFFD)
	// so m.scratch must grow past its initial capacity.
	big := append([]byte(strings.Repeat("a", 4000)), make([]byte, 4000)...)
	for i := 4000; i < len(big); i++ {
		big[i] = 0xff
	}
	m.feedField(big)
	if cap(m.scratch) <= len(oldScratch) {
		t.Fatalf("expected scratch growth: cap=%d, old=%d", cap(m.scratch), len(oldScratch))
	}
	assertAllZero("replaced m.scratch", oldScratch)

	// clearScratch zeroes active scratch capacity immediately (used on scan errors).
	m.feedField([]byte("fouttekst"))
	m.clearScratch()
	assertAllZero("m.scratch after clearScratch", m.scratch[:cap(m.scratch)])

	// clear zeroes both query and scratch backing arrays and releases references.
	finalQ := m.q[:cap(m.q)]
	finalScratch := m.scratch[:cap(m.scratch)]
	m.clear()
	if m.q != nil || m.scratch != nil {
		t.Fatal("clear did not release buffers")
	}
	assertAllZero("cleared m.q", finalQ)
	assertAllZero("cleared m.scratch", finalScratch)
}
