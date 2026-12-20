package store

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	testCallA = contract.CallID("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d")
	testCallB = contract.CallID("7f3a1c90-4b2e-4f18-8c3d-91a0e5b62d11")
	testJobA  = contract.JobID("2c5f0f2e-8a6b-4d44-9e70-6a9b5749c401")
)

func TestRecordingAndSnoopNames(t *testing.T) {
	name := RecordingName(testCallA, contract.WorkerTrackRemote)
	if name != "link-"+string(testCallA)+"-remote" {
		t.Fatalf("RecordingName = %q", name)
	}
	id, tr, ok := ParseRecordingName(name)
	if !ok || id != testCallA || tr != contract.WorkerTrackRemote {
		t.Fatalf("ParseRecordingName(%q) = %q %q %v", name, id, tr, ok)
	}
	for _, bad := range []string{"", "link-", "voicemail-1", "link-" + string(testCallA) + "-assistant",
		"link-NOT-A-UUID-owner", "link-" + string(testCallA), "other-" + string(testCallA) + "-owner"} {
		if _, _, ok := ParseRecordingName(bad); ok {
			t.Errorf("ParseRecordingName(%q) accepted", bad)
		}
	}
	snoop := SnoopChannelID(testCallA, contract.WorkerTrackOwner)
	if !IsSnoopChannelID(snoop) || IsSnoopChannelID("out-"+string(testCallA)) || IsSnoopChannelID("1734200000.12") {
		t.Fatalf("IsSnoopChannelID wrong for %q", snoop)
	}
}

func TestTranscriptJobTimes(t *testing.T) {
	now := time.Date(2026, 12, 14, 21, 0, 0, 0, time.UTC)
	j := &TranscriptJob{ID: testJobA, CallID: testCallA, RecordedAt: now.Add(-time.Minute), QueuedAt: now}
	if !j.Claimable(now) {
		t.Fatal("a fresh job is not claimable")
	}
	lease := now.Add(contract.WorkerLeaseDuration)
	j.LeaseExpiresAt = &lease
	if j.Claimable(now.Add(29*time.Minute)) || !j.Claimable(lease) {
		t.Fatal("lease not honoured")
	}
	later := lease.Add(time.Minute)
	j.NotBefore = &later
	if j.Claimable(lease) || !j.Claimable(later) || !j.ClaimableAt().Equal(later) {
		t.Fatalf("not_before not honoured: %v", j.ClaimableAt())
	}
	if !j.ExpiresAt().Equal(now.Add(-time.Minute).Add(7 * 24 * time.Hour)) {
		t.Fatalf("ExpiresAt = %v", j.ExpiresAt())
	}
	wj := j.WorkerJob()
	wj.LeaseExpiresAt = lease
	wj.Direction = contract.DirectionInbound
	if fe := wj.Validate(); fe != nil {
		t.Fatalf("worker job invalid: %v", fe)
	}
	if got := j.Recordings(); !slices.Equal(got, []string{RecordingName(testCallA, "remote"), RecordingName(testCallA, "owner")}) {
		t.Fatalf("Recordings = %v", got)
	}
	cp := j.Clone()
	*cp.LeaseExpiresAt = now
	if !j.LeaseExpiresAt.Equal(lease) {
		t.Fatal("Clone shares the lease")
	}
}

// TestTranscriptStatePersists: the jobs, the worker token's hash and each
// history entry's transcript state survive a reopen in the split form; a
// state file from before transcripts loads with none.
func TestTranscriptStatePersists(t *testing.T) {
	now := time.Date(2026, 12, 14, 21, 0, 0, 0, time.UTC)
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st.TranscriptJobs) != 0 || st.WorkerTokenHash != "" {
		t.Fatalf("new state: %+v %q", st.TranscriptJobs, st.WorkerTokenHash)
	}
	notBefore := now.Add(5 * time.Second)
	st.TranscriptJobs[testJobA] = &TranscriptJob{ID: testJobA, CallID: testCallA, Direction: contract.DirectionOutbound,
		DurationS: 42, RecordedAt: now.Add(-42 * time.Second), QueuedAt: now, NotBefore: &notBefore}
	st.WorkerTokenHash = contract.HashSecret("lnkw_test")
	st.AddHistory(&HistoryRecord{CallID: testCallA, Direction: contract.DirectionOutbound, EndReason: contract.EndCompleted,
		StartedAt: now.Add(-time.Minute), EndedAt: now, Transcript: contract.TranscriptPending})
	st.AddHistory(&HistoryRecord{CallID: testCallB, Direction: contract.DirectionInbound, EndReason: contract.EndCompleted,
		StartedAt: now.Add(-2 * time.Minute), EndedAt: now})
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	j := st2.TranscriptJobs[testJobA]
	if j == nil || j.CallID != testCallA || j.DurationS != 42 || j.NotBefore == nil || !j.NotBefore.Equal(notBefore) {
		t.Fatalf("job after reopen: %+v", j)
	}
	if st2.WorkerTokenHash != st.WorkerTokenHash {
		t.Fatal("worker token hash lost")
	}
	if r := st2.HistoryRecordFor(testCallA); r == nil || r.Transcript != contract.TranscriptPending ||
		r.EntryFor("").Transcript != contract.TranscriptPending {
		t.Fatalf("history transcript after reopen: %+v", r)
	}
	if r := st2.HistoryRecordFor(testCallB); r == nil || r.EntryFor("").Transcript != "" {
		t.Fatalf("history without transcript: %+v", r)
	}
	b, _ := json.Marshal(st2.HistoryRecordFor(testCallB).EntryFor(""))
	if strings.Contains(string(b), `"transcript"`) {
		t.Fatalf("an entry without transcript carries the key: %s", b)
	}
	// state.json holds the jobs and the hash, history.json the states.
	doc := readJSONKeys(t, filepath.Join(dir, "state.json"))
	if _, ok := doc["transcript_jobs"]; !ok {
		t.Fatal("state.json without transcript_jobs")
	}
	if _, ok := doc["worker_token_hash"]; !ok {
		t.Fatal("state.json without worker_token_hash")
	}
	// A later snapshot of the same call keeps its transcript state.
	st2.AddHistory(&HistoryRecord{CallID: testCallA, StartedAt: now.Add(-time.Minute), EndedAt: now})
	if r := st2.HistoryRecordFor(testCallA); r.Transcript != contract.TranscriptPending {
		t.Fatalf("snapshot dropped the transcript: %+v", r)
	}
	if prev, ok := st2.SetHistoryTranscript(testCallA, contract.TranscriptReady); !ok || prev != contract.TranscriptPending {
		t.Fatalf("SetHistoryTranscript = %q %v", prev, ok)
	}
	if _, ok := st2.SetHistoryTranscript("00000000-0000-4000-8000-000000000000", contract.TranscriptReady); ok {
		t.Fatal("SetHistoryTranscript of an unknown call succeeded")
	}

	// A state file from before transcripts.
	path := filepath.Join(dir, "state.json")
	delete(doc, "transcript_jobs")
	delete(doc, "worker_token_hash")
	raw, _ := json.Marshal(doc)
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	_, st3, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if st3.TranscriptJobs == nil || len(st3.TranscriptJobs) != 0 || st3.WorkerTokenHash != "" {
		t.Fatalf("old state file: %+v %q", st3.TranscriptJobs, st3.WorkerTokenHash)
	}
}

func TestTranscriptFiles(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, _, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	files, err := fs.Transcripts()
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(filepath.Join(dir, "transcripts"))
	if err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("transcripts dir: %v %v", info, err)
	}
	for _, tf := range []*TranscriptFiles{files, MemoryTranscripts()} {
		if _, err := tf.Read(testCallA); !errors.Is(err, ErrNoTranscript) {
			t.Fatalf("Read of a missing transcript: %v", err)
		}
		rec := &TranscriptRecord{
			TranscriptResponse: contract.TranscriptResponse{CallID: testCallA, State: contract.TranscriptReady, Language: "nl",
				Summary: "Een korte samenvatting.", Segments: []contract.TranscriptSegment{
					{Speaker: contract.SpeakerRemote, StartMS: 0, EndMS: 900, Text: "Goedemiddag."}}},
			Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
		}
		if err := tf.Write(rec); err != nil {
			t.Fatal(err)
		}
		got, err := tf.Read(testCallA)
		if err != nil || got.Summary != rec.Summary || len(got.Segments) != 1 || got.Models != rec.Models {
			t.Fatalf("Read = %+v, %v", got, err)
		}
		if fe := got.TranscriptResponse.Validate(); fe != nil {
			t.Fatalf("stored transcript invalid: %v", fe)
		}
		ids, err := tf.List()
		if err != nil || !slices.Equal(ids, []contract.CallID{testCallA}) {
			t.Fatalf("List = %v, %v", ids, err)
		}
		if err := tf.Delete(testCallA); err != nil {
			t.Fatal(err)
		}
		if err := tf.Delete(testCallA); err != nil {
			t.Fatalf("second Delete: %v", err)
		}
		if _, err := tf.Read(testCallA); !errors.Is(err, ErrNoTranscript) {
			t.Fatalf("Read after Delete: %v", err)
		}
	}

	// On disk: 0600, the call id in the name, temp files swept by List,
	// and a file under the wrong name is refused.
	rec := &TranscriptRecord{TranscriptResponse: contract.NewTranscriptResponse(testCallB, contract.TranscriptReady)}
	rec.Language = "en"
	if err := files.Write(rec); err != nil {
		t.Fatal(err)
	}
	p := filepath.Join(dir, "transcripts", string(testCallB)+".json")
	info, err = os.Stat(p)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("transcript file: %v %v", info, err)
	}
	stale := filepath.Join(dir, "transcripts", ".transcript-123.tmp")
	if err := os.WriteFile(stale, []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if ids, err := files.List(); err != nil || !slices.Equal(ids, []contract.CallID{testCallB}) {
		t.Fatalf("List = %v, %v", ids, err)
	}
	if _, err := os.Stat(stale); !os.IsNotExist(err) {
		t.Fatal("List kept a temp file")
	}
	data, _ := os.ReadFile(p)
	if err := os.WriteFile(filepath.Join(dir, "transcripts", string(testCallA)+".json"), data, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := files.Read(testCallA); err == nil || errors.Is(err, ErrNoTranscript) {
		t.Fatalf("a file under another call's name was read: %v", err)
	}
	if err := files.Write(&TranscriptRecord{TranscriptResponse: contract.TranscriptResponse{CallID: "../x"}}); err == nil {
		t.Fatal("Write with an invalid call id succeeded")
	}
}

// TestCallRecordingMapsAfterReopen: a connected call saved before any
// track recorded leaves "recording" out; reopened, its maps are there so
// a snoop entering Stasis after a restart can mark its track.
func TestCallRecordingMapsAfterReopen(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	st.Calls[testCallA] = &Call{ID: testCallA, State: contract.StateConnected, Recording: &CallRecording{
		StartedAt: time.Date(2026, 12, 14, 21, 0, 0, 0, time.UTC),
		Snoops:    map[contract.WorkerTrack]string{contract.WorkerTrackRemote: SnoopChannelID(testCallA, contract.WorkerTrackRemote)},
		Recording: map[contract.WorkerTrack]bool{},
	}}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	c := st2.Calls[testCallA]
	if c == nil || c.Recording == nil || c.Recording.Recording == nil || c.Recording.Snoops == nil {
		t.Fatalf("recording after reopen: %+v", c)
	}
	c.Recording.Recording[contract.WorkerTrackRemote] = true
}
