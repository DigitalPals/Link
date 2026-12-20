package engine

import (
	"context"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestCorrectTranscriptAndRefresh(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("trunk-correction", 10*time.Second)
	env.clock.Add(10 * time.Second)
	j := env.eng.ClaimTranscriptJob(ctx, 0)
	if j == nil {
		t.Fatal("no job")
	}
	if err := env.eng.TranscriptResult(j.JobID, testResult()); err != nil {
		t.Fatal(err)
	}
	i := 0
	p := contract.TranscriptPatchRequest{Index: &i, Expected: testResult().Segments[0].Text, Text: "Tandartspraktijk De Linden, goedemiddag.", Remember: "De Linden"}
	tr, err := env.eng.PatchTranscript(id, p)
	if err != nil || !tr.Editable || !tr.SummaryPending || tr.State != contract.TranscriptReady || tr.Summary != "" || tr.Segments[0].Text != p.Text {
		t.Fatal("patch", err, tr)
	}
	if _, err := env.eng.PatchTranscript(id, p); err == nil || err.Code != contract.ErrTranscriptChanged {
		t.Fatal("stale edit", err)
	}
	env.restart()
	tr, err = env.eng.GetTranscript(id)
	if err != nil || !tr.SummaryPending || tr.Segments[0].Text != p.Text || env.eng.Vocabulary().Version != 1 {
		t.Fatal("restart", tr, err)
	}
	if env.eng.ClaimForWorker(ctx, 0, false) != nil {
		t.Fatal("old worker got summary job")
	}
	first := env.eng.ClaimTranscriptJob(ctx, 0)
	if first == nil || first.Validate() != nil || first.Kind != contract.WorkerJobKindSummary || first.Source.Segments[0].Text != p.Text {
		t.Fatal("missing source", first)
	}
	if _, _, err := env.eng.OpenTranscriptAudio(first.JobID, "remote"); err == nil {
		t.Fatal("summary job granted audio")
	}
	p.Expected = p.Text
	p.Text = "Tandartspraktijk De Linden, goedemorgen."
	if _, err := env.eng.PatchTranscript(id, p); err != nil {
		t.Fatal(err)
	}
	result := testResult()
	result.Segments = []contract.WorkerSegment{}
	result.Summary = "Alex belde De Linden. Hij wil de afspraak verzetten."
	if err := env.eng.TranscriptResult(first.JobID, result); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("accepted obsolete summary", err)
	}
	second := env.eng.ClaimTranscriptJob(ctx, 0)
	if second == nil || second.Source.Segments[0].Text != p.Text {
		t.Fatal("new job missing")
	}
	if err := env.eng.TranscriptResult(second.JobID, testResult()); err == nil {
		t.Fatal("accepted replacement segments")
	}
	if err := env.eng.TranscriptResult(second.JobID, result); err != nil {
		t.Fatal(err)
	}
	env.restart()
	tr, err = env.eng.GetTranscript(id)
	if err != nil || tr.Summary != result.Summary || tr.SummaryPending || tr.Segments[0].Text != p.Text {
		t.Fatal("bad result", tr, err)
	}
	if got := env.eng.state.HistoryRecordFor(id).Summary; got != "Alex belde De Linden." {
		t.Fatal(got)
	}
	nextID := env.recordedCall("trunk-vocabulary", 10*time.Second)
	env.clock.Add(10 * time.Second)
	next := env.eng.ClaimTranscriptJob(ctx, 0)
	if next == nil || next.CallID != nextID || !slices.Equal(next.Vocabulary, []string{"De Linden"}) {
		t.Fatal("next job missing vocabulary", next)
	}
	if _, err := env.eng.PatchTranscript(id, contract.TranscriptPatchRequest{Regenerate: true}); err != nil {
		t.Fatal(err)
	}
	refresh := env.eng.ClaimTranscriptJob(ctx, 0)
	if refresh == nil {
		t.Fatal("missing refresh")
	}
	for range contract.WorkerMaxAttempts {
		if err := env.eng.TranscriptFailure(refresh.JobID, contract.WorkerFailSummarizeFailed); err != nil {
			t.Fatal(err)
		}
	}
	tr, err = env.eng.GetTranscript(id)
	if err != nil || tr.Summary != result.Summary || tr.SummaryPending || tr.State != contract.TranscriptReady {
		t.Fatal("failed refresh lost previous summary", tr, err)
	}
}

func TestRememberedSpellingMovesToEndForNextWorker(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	version := int64(0)
	if _, err := env.eng.PutVocabulary(contract.PutVocabularyRequest{
		Version: &version, Terms: []string{"de linden", "Kerklaan"},
	}); err != nil {
		t.Fatal(err)
	}
	id := env.recordedCall("trunk-respell", 10*time.Second)
	env.clock.Add(10 * time.Second)
	j := env.eng.ClaimTranscriptJob(ctx, 0)
	if j == nil {
		t.Fatal("no job")
	}
	if err := env.eng.TranscriptResult(j.JobID, testResult()); err != nil {
		t.Fatal(err)
	}
	i := 0
	p := contract.TranscriptPatchRequest{Index: &i, Expected: testResult().Segments[0].Text, Text: "Met De Linden.", Remember: "De Linden"}
	if _, err := env.eng.PatchTranscript(id, p); err != nil {
		t.Fatal(err)
	}
	env.restart()
	want := []string{"Kerklaan", "De Linden"}
	if v := env.eng.Vocabulary(); v.Version != 2 || !slices.Equal(v.Terms, want) {
		t.Fatalf("unexpected saved vocabulary: %+v", v)
	}
	refresh := env.eng.ClaimTranscriptJob(ctx, 0)
	if refresh == nil || refresh.Kind != contract.WorkerJobKindSummary {
		t.Fatal("missing refresh")
	}
	env.recordedCall("trunk-next", 10*time.Second)
	env.clock.Add(10 * time.Second)
	if next := env.eng.ClaimTranscriptJob(ctx, 0); next == nil || !slices.Equal(next.Vocabulary, want) {
		t.Fatal("new job lost hint order")
	}
}

func TestDeleteWhileRefreshingAndForgetSpelling(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	id := env.recordedCall("trunk-private", 10*time.Second)
	env.clock.Add(10 * time.Second)
	j := env.eng.ClaimTranscriptJob(ctx, 0)
	if j == nil {
		t.Fatal("no job")
	}
	if err := env.eng.TranscriptResult(j.JobID, testResult()); err != nil {
		t.Fatal(err)
	}
	i := 0
	p := contract.TranscriptPatchRequest{Index: &i, Expected: testResult().Segments[0].Text, Text: "Met Lieke van Dijk.", Remember: "Lieke van Dijk"}
	if _, err := env.eng.PatchTranscript(id, p); err != nil {
		t.Fatal(err)
	}
	refresh := env.eng.ClaimTranscriptJob(ctx, 0)
	if refresh == nil {
		t.Fatal("missing job")
	}
	if err := env.eng.DeleteHistory(env.devID, contract.HistoryDeleteRequest{CallIDs: []contract.CallID{id}}); err != nil {
		t.Fatal(err)
	}
	result := testResult()
	result.Segments = []contract.WorkerSegment{}
	if err := env.eng.TranscriptResult(refresh.JobID, result); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("stale worker restored deleted call")
	}
	v := env.eng.Vocabulary()
	if !slices.Equal(v.Terms, []string{p.Remember}) {
		t.Fatal("explicit vocabulary lost")
	}
	if _, err := env.eng.PutVocabulary(contract.PutVocabularyRequest{Version: &v.Version, Terms: []string{}}); err != nil {
		t.Fatal(err)
	}
	env.restart()
	if v := env.eng.Vocabulary(); v.Version != 2 || len(v.Terms) != 0 || v.Terms == nil {
		t.Fatal("did not forget spelling")
	}
	if strings.Contains(env.logs.String(), p.Remember) {
		t.Fatal("correction leaked into server log")
	}
}
