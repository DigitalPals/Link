package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// ---------------------------------------------------------------------------
// Call transcripts (docs/transcripts.md)
//
// The hot state (state.json) holds the transcription jobs and the worker
// token's hash; the history (history.json) holds each entry's transcript
// state; the transcripts themselves are files of their own, one per call,
// in the transcripts directory beside the state files.

// RecordingFormat is the file format of the call recordings: Asterisk's
// wav16 (16 kHz, mono, 16-bit PCM WAV, file extension ".wav16").
const RecordingFormat = "wav16"

// recordingPrefix starts the name of every call recording Link makes.
const recordingPrefix = "link-"

// RecordingName is the stored recording of one track of a call:
// "link-<call_id>-<track>".
func RecordingName(id contract.CallID, track contract.WorkerTrack) string {
	return recordingPrefix + string(id) + "-" + string(track)
}

// ParseRecordingName is RecordingName in reverse; ok is false for a name
// Link didn't make.
func ParseRecordingName(name string) (contract.CallID, contract.WorkerTrack, bool) {
	rest, found := strings.CutPrefix(name, recordingPrefix)
	if !found {
		return "", "", false
	}
	i := strings.LastIndexByte(rest, '-')
	if i < 0 {
		return "", "", false
	}
	id, track := contract.CallID(rest[:i]), contract.WorkerTrack(rest[i+1:])
	if !id.Valid() || (track != contract.WorkerTrackRemote && track != contract.WorkerTrackOwner) {
		return "", "", false
	}
	return id, track, true
}

// SnoopChannelID is the id of the snoop channel that hears one track of a
// call: "link-snoop-<call_id>-<track>".
func SnoopChannelID(id contract.CallID, track contract.WorkerTrack) string {
	return "link-snoop-" + string(id) + "-" + string(track)
}

// IsSnoopChannelID reports whether a channel id is one of Link's snoop
// channels.
func IsSnoopChannelID(channelID string) bool {
	return strings.HasPrefix(channelID, "link-snoop-")
}

// CallRecording is a connected call's recording, kept on its call record
// while the call lasts. Snoops holds the snoop channel of each track
// asked for, Recording the tracks whose record requests were accepted.
// For voicemail, StartedAt stays zero until both tracks are writing.
type CallRecording struct {
	StartedAt time.Time                       `json:"started_at"`
	Snoops    map[contract.WorkerTrack]string `json:"snoops"`
	Recording map[contract.WorkerTrack]bool   `json:"recording,omitempty"`
}

// Complete reports whether Asterisk accepted every track's request.
func (r *CallRecording) Complete() bool {
	for _, tr := range contract.AllWorkerTracks {
		if !r.Recording[tr] {
			return false
		}
	}
	return true
}

// TranscriptJob is one call waiting for the worker: no text, no number.
// RecordedAt is when its recording started (the audio may stay until
// RecordedAt + contract.WorkerAudioRetention); QueuedAt orders the jobs.
// Attempts counts the failures the worker reported and Claims the times
// the job was handed out (contract.WorkerMaxClaims); a job can be claimed
// once LeaseExpiresAt (nil when not leased) and NotBefore (the retry
// backoff, or the moment the recording is surely finished) have passed.
type TranscriptJob struct {
	SummaryOnly    bool               `json:"summary_only,omitempty"`
	ID             contract.JobID     `json:"id"`
	CallID         contract.CallID    `json:"call_id"`
	Direction      contract.Direction `json:"direction"`
	DurationS      int                `json:"duration_s"`
	RecordedAt     time.Time          `json:"recorded_at"`
	QueuedAt       time.Time          `json:"queued_at"`
	Attempts       int                `json:"attempts,omitempty"`
	Claims         int                `json:"claims,omitempty"`
	NotBefore      *time.Time         `json:"not_before,omitempty"`
	LeaseExpiresAt *time.Time         `json:"lease_expires_at,omitempty"`
	// AssistantPart: the assistant put the call through or took voicemail. Its
	// transcript file already holds the assistant's part. The worker's
	// segments follow it, shifted by AssistantOffsetMS (from the
	// assistant's answer to the start of the recording). When the job
	// fails, the transcript is the assistant's part alone.
	Voicemail         bool  `json:"voicemail,omitempty"`
	AssistantPart     bool  `json:"assistant_part,omitempty"`
	AssistantOffsetMS int64 `json:"assistant_offset_ms,omitempty"`
}

// Recordings lists the stored recordings of the job's tracks.
func (j *TranscriptJob) Recordings() []string {
	if j.SummaryOnly {
		return nil
	}
	out := make([]string, 0, len(contract.AllWorkerTracks))
	for _, tr := range contract.AllWorkerTracks {
		out = append(out, RecordingName(j.CallID, tr))
	}
	return out
}

// Claimable reports whether the worker may claim the job at now.
func (j *TranscriptJob) Claimable(now time.Time) bool {
	return (j.LeaseExpiresAt == nil || !now.Before(*j.LeaseExpiresAt)) && (j.NotBefore == nil || !now.Before(*j.NotBefore))
}

// ClaimableAt is the first instant the job can be claimed.
func (j *TranscriptJob) ClaimableAt() time.Time {
	var at time.Time
	if j.LeaseExpiresAt != nil {
		at = *j.LeaseExpiresAt
	}
	if j.NotBefore != nil && j.NotBefore.After(at) {
		at = *j.NotBefore
	}
	return at
}

// ExpiresAt is when the job's audio reaches contract.WorkerAudioRetention.
func (j *TranscriptJob) ExpiresAt() time.Time { return j.RecordedAt.Add(contract.WorkerAudioRetention) }

// WorkerJob is the job as the worker gets it.
func (j *TranscriptJob) WorkerJob() contract.WorkerJob {
	wj := contract.WorkerJob{
		JobID:     j.ID,
		Kind:      contract.WorkerJobKindCall,
		CallID:    j.CallID,
		Direction: j.Direction,
		DurationS: j.DurationS,
		Tracks:    append([]contract.WorkerTrack(nil), contract.AllWorkerTracks...),
	}
	if j.SummaryOnly {
		wj.Kind = contract.WorkerJobKindSummary
		wj.Tracks = []contract.WorkerTrack{}
	}
	if j.LeaseExpiresAt != nil {
		wj.LeaseExpiresAt = j.LeaseExpiresAt.UTC().Truncate(time.Second)
	}
	return wj
}

// Clone returns a deep copy (for rollback).
func (j *TranscriptJob) Clone() *TranscriptJob {
	cp := *j
	if j.NotBefore != nil {
		t := *j.NotBefore
		cp.NotBefore = &t
	}
	if j.LeaseExpiresAt != nil {
		t := *j.LeaseExpiresAt
		cp.LeaseExpiresAt = &t
	}
	return &cp
}

// SortedTranscriptJobs returns the jobs oldest first (queue time, then id).
func (st *State) SortedTranscriptJobs() []*TranscriptJob {
	out := make([]*TranscriptJob, 0, len(st.TranscriptJobs))
	for _, j := range st.TranscriptJobs {
		out = append(out, j)
	}
	sort.Slice(out, func(a, b int) bool {
		if !out[a].QueuedAt.Equal(out[b].QueuedAt) {
			return out[a].QueuedAt.Before(out[b].QueuedAt)
		}
		return out[a].ID < out[b].ID
	})
	return out
}

// TranscriptJobFor returns the job of a call, nil when it has none.
func (st *State) TranscriptJobFor(id contract.CallID) *TranscriptJob {
	for _, j := range st.TranscriptJobs {
		if j.CallID == id {
			return j
		}
	}
	return nil
}

// CloneTranscriptJobs returns a deep copy of the jobs (for rollback).
func (st *State) CloneTranscriptJobs() map[contract.JobID]*TranscriptJob {
	out := make(map[contract.JobID]*TranscriptJob, len(st.TranscriptJobs))
	for id, j := range st.TranscriptJobs {
		out[id] = j.Clone()
	}
	return out
}

// HistoryRecordFor returns the history record of a call, nil when it has
// none.
func (st *State) HistoryRecordFor(id contract.CallID) *HistoryRecord {
	for _, r := range st.History {
		if r.CallID == id {
			return r
		}
	}
	return nil
}

// SetHistoryTranscript sets the transcript state of a call's history
// entry and returns the state it had; ok is false when the call has no
// entry. A state other than ready drops the entry's summary.
func (st *State) SetHistoryTranscript(id contract.CallID, state contract.TranscriptState) (prev contract.TranscriptState, ok bool) {
	r := st.HistoryRecordFor(id)
	if r == nil {
		return "", false
	}
	prev, r.Transcript = r.Transcript, state
	if state != contract.TranscriptReady {
		r.Summary = ""
	}
	return prev, true
}

// ---------------------------------------------------------------------------
// Transcript files

// TranscriptRecord is the file of one call's ready transcript: what GET
// /v1/calls/{call_id}/transcript answers, plus the models that made it.
type TranscriptRecord struct {
	contract.TranscriptResponse
	Models contract.WorkerModels `json:"models"`
	// AssistantPart is the assistant's own segments of a call it answered
	// (speakers remote and assistant), kept apart so the worker's result
	// for a put-through call can be added to it exactly once.
	AssistantPart []contract.TranscriptSegment `json:"assistant_part,omitempty"`
}

// TranscriptFiles keeps one file per call, <dir>/<call_id>.json, mode
// 0600 in a 0700 directory, each written atomically (temp file, fsync,
// rename, directory fsync). With no directory (a test engine without a
// state directory) it keeps them in memory.
type TranscriptFiles struct {
	dir       string
	dirPrefix string

	mu  sync.Mutex
	mem map[contract.CallID][]byte
}

// transcriptsDirName is the directory of the transcripts in the state
// directory.
const transcriptsDirName = "transcripts"

// Transcripts returns the transcript files of the state directory,
// creating their directory (0700) when it is missing.
func (fs *FileStore) Transcripts() (*TranscriptFiles, error) {
	dir := filepath.Join(fs.dir, transcriptsDirName)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("transcripts dir: %w", err)
	}
	_ = os.Chmod(dir, 0o700)
	prefix := filepath.Clean(dir)
	if !strings.HasSuffix(prefix, string(os.PathSeparator)) {
		prefix += string(os.PathSeparator)
	}
	return &TranscriptFiles{dir: dir, dirPrefix: prefix}, nil
}

// MemoryTranscripts keeps transcripts in memory only.
func MemoryTranscripts() *TranscriptFiles {
	return &TranscriptFiles{mem: make(map[contract.CallID][]byte)}
}

// ErrNoTranscript is returned by Read for a call without a file.
var ErrNoTranscript = errors.New("no transcript file")

func (t *TranscriptFiles) path(id contract.CallID) (string, error) {
	if !id.Valid() {
		return "", fmt.Errorf("transcript: invalid call id")
	}
	if t.dirPrefix != "" {
		return t.dirPrefix + string(id) + ".json", nil
	}
	return filepath.Join(t.dir, string(id)+".json"), nil
}

// Write stores rec as its call's file, replacing an earlier one.
func (t *TranscriptFiles) Write(rec *TranscriptRecord) error {
	data, err := json.Marshal(rec)
	if err != nil {
		return fmt.Errorf("encode transcript: %w", err)
	}
	data = append(data, '\n')
	if t.mem != nil {
		t.mu.Lock()
		t.mem[rec.CallID] = data
		t.mu.Unlock()
		return nil
	}
	path, err := t.path(rec.CallID)
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(t.dir, ".transcript-*.tmp")
	if err != nil {
		return fmt.Errorf("create temp transcript: %w", err)
	}
	tmp := f.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(tmp)
		}
	}()
	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		return fmt.Errorf("chmod temp transcript: %w", err)
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return fmt.Errorf("write temp transcript: %w", err)
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return fmt.Errorf("sync temp transcript: %w", err)
	}
	if err := f.Close(); err != nil {
		return fmt.Errorf("close temp transcript: %w", err)
	}
	if err := os.Rename(tmp, path); err != nil {
		return fmt.Errorf("rename transcript: %w", err)
	}
	ok = true
	if dh, err := os.Open(t.dir); err == nil {
		_ = dh.Sync()
		_ = dh.Close()
	}
	return nil
}

// Read returns a call's transcript, ErrNoTranscript when it has none.
func (t *TranscriptFiles) Read(id contract.CallID) (*TranscriptRecord, error) {
	var data []byte
	if t.mem != nil {
		t.mu.Lock()
		b, ok := t.mem[id]
		t.mu.Unlock()
		if !ok {
			return nil, ErrNoTranscript
		}
		data = b
	} else {
		path, err := t.path(id)
		if err != nil {
			return nil, ErrNoTranscript
		}
		b, err := os.ReadFile(path)
		if errors.Is(err, fs.ErrNotExist) {
			return nil, ErrNoTranscript
		}
		if err != nil {
			return nil, fmt.Errorf("read transcript: %w", err)
		}
		data = b
	}
	var rec TranscriptRecord
	if err := json.Unmarshal(data, &rec); err != nil {
		return nil, fmt.Errorf("decode transcript: %w", err)
	}
	if rec.CallID != id {
		return nil, fmt.Errorf("decode transcript: call id does not match its file")
	}
	return &rec, nil
}

// Delete removes a call's transcript; none is no error.
func (t *TranscriptFiles) Delete(id contract.CallID) error {
	if t.mem != nil {
		t.mu.Lock()
		delete(t.mem, id)
		t.mu.Unlock()
		return nil
	}
	path, err := t.path(id)
	if err != nil {
		return nil
	}
	if err := os.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("delete transcript: %w", err)
	}
	return nil
}

// List returns the calls that have a transcript file, and removes temp
// files a crash left behind.
func (t *TranscriptFiles) List() ([]contract.CallID, error) {
	if t.mem != nil {
		t.mu.Lock()
		defer t.mu.Unlock()
		out := make([]contract.CallID, 0, len(t.mem))
		for id := range t.mem {
			out = append(out, id)
		}
		return out, nil
	}
	entries, err := os.ReadDir(t.dir)
	if err != nil {
		return nil, fmt.Errorf("list transcripts: %w", err)
	}
	var out []contract.CallID
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, ".transcript-") && strings.HasSuffix(name, ".tmp") {
			_ = os.Remove(filepath.Join(t.dir, name))
			continue
		}
		base, found := strings.CutSuffix(name, ".json")
		if !found || !e.Type().IsRegular() {
			continue
		}
		if id := contract.CallID(base); id.Valid() {
			out = append(out, id)
		}
	}
	return out, nil
}
