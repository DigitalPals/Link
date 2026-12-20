package engine

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// A restore can start with a perfectly valid transcript and a pending
// summary. Neither may be served or claimed after the retention deadline.
func TestRestoreExpiresAIContentBeforeFirstRequest(t *testing.T) {
	env := newTranscriptEnv(t, true)
	v := env.eng.Settings().Version
	if _, err := env.eng.PatchSettings(env.devID, contract.PatchSettingsRequest{
		Version: &v, AI: &contract.AISettingsPatch{RetentionDays: ptr(7)},
	}); err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	id := env.recordedCall("restore", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.CallID != id {
		t.Fatal("expected audio job")
	}
	if err := env.eng.TranscriptResult(job.JobID, testResult()); err != nil {
		t.Fatal(err)
	}
	if _, err := env.eng.PatchTranscript(id, contract.TranscriptPatchRequest{Regenerate: true}); err != nil {
		t.Fatal(err)
	}
	// Take a consistent offline copy with the job still queued.
	env.eng.Flush()
	dir := t.TempDir()
	state := filepath.Join(dir, "state")
	if err := os.CopyFS(state, os.DirFS(filepath.Join(env.dir, "state"))); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(state, "transcripts", string(id)+".json")
	if _, err := os.Stat(file); err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: env.clock.Now().Add(8 * 24 * time.Hour)}
	restored := startTranscriptEngine(t, dir, clock, env.rec, newFakeARI(), env.logs)
	defer restored.Close()
	if _, err := os.Stat(file); !os.IsNotExist(err) || restored.TranscriptJobCount() != 0 {
		t.Fatal("startup left expired transcript or summary work")
	}
	rows := restored.ListHistory(env.devID, contract.HistoryQuery{}).Entries
	if len(rows) != 1 || rows[0].CallID != id || rows[0].Summary != "" || rows[0].Transcript != "" {
		t.Fatal("restore must keep the call without its text")
	}
	if _, err := restored.GetTranscript(id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatal("expired transcript accessible after restore")
	}
	result, err := restored.SearchHistory(ctx, env.devID, contract.HistorySearchRequest{Query: "afspraak"})
	if err != nil || len(result.Entries) != 0 {
		t.Fatal("expired conversation searchable after restore")
	}
}
