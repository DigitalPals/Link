package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
	"time"
)

const workerFixturesDir = "testdata/worker"

var workerFixtureTypes = map[string]any{
	"claim_request.json":           WorkerClaimRequest{},
	"claim_summary.json":           WorkerClaimResponse{},
	"claim_vocabulary.json":        WorkerClaimResponse{},
	"result_summary.json":          WorkerResultRequest{},
	"claim_response.json":          WorkerClaimResponse{},
	"claim_transcript_first.json":  WorkerClaimResponse{},
	"result_transcript_first.json": WorkerResultRequest{},
	"result_request.json":          WorkerResultRequest{},
	"result_request_silent.json":   WorkerResultRequest{},
	"fail_request.json":            WorkerFailRequest{},
}

func TestEveryWorkerFixtureHasAType(t *testing.T) {
	entries, err := os.ReadDir(workerFixturesDir)
	if err != nil {
		t.Fatal(err)
	}
	var onDisk []string
	for _, e := range entries {
		onDisk = append(onDisk, e.Name())
		if _, ok := workerFixtureTypes[e.Name()]; !ok {
			t.Errorf("worker fixture %s has no entry in workerFixtureTypes", e.Name())
		}
	}
	sort.Strings(onDisk)
	for name := range workerFixtureTypes {
		if i := sort.SearchStrings(onDisk, name); i == len(onDisk) || onDisk[i] != name {
			t.Errorf("workerFixtureTypes names missing file %s", name)
		}
	}
}

func TestWorkerFixturesRoundTrip(t *testing.T) {
	for name, proto := range workerFixtureTypes {
		t.Run(name, func(t *testing.T) {
			raw, err := os.ReadFile(filepath.Join(workerFixturesDir, name))
			if err != nil {
				t.Fatal(err)
			}
			ptr := reflect.New(reflect.TypeOf(proto))
			dec := json.NewDecoder(bytes.NewReader(raw))
			dec.DisallowUnknownFields()
			if err := dec.Decode(ptr.Interface()); err != nil {
				t.Fatalf("strict decode: %v", err)
			}
			again, err := json.Marshal(ptr.Interface())
			if err != nil {
				t.Fatal(err)
			}
			var want, got any
			if err := json.Unmarshal(raw, &want); err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(again, &got); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(want, got) {
				t.Fatalf("round trip changed the document\nfixture: %s\nre-encoded: %s", raw, again)
			}
			switch x := ptr.Elem().Interface().(type) {
			case WorkerClaimRequest:
				if fe := x.Validate(); fe != nil {
					t.Errorf("invalid claim request: %v", fe)
				}
			case WorkerClaimResponse:
				if fe := x.Validate(); fe != nil {
					t.Errorf("invalid claim response: %v", fe)
				}
			case WorkerResultRequest:
				if fe := x.Validate(); fe != nil {
					t.Errorf("invalid result request: %v", fe)
				}
			case WorkerFailRequest:
				if fe := x.Validate(); fe != nil {
					t.Errorf("invalid fail request: %v", fe)
				}
			}
		})
	}
}

func TestWorkerIDsAndTokens(t *testing.T) {
	id := NewJobID()
	if !id.Valid() {
		t.Fatalf("NewJobID() = %q is invalid", id)
	}
	if JobID("not-a-uuid").Valid() || JobID(strings.ToUpper(string(id))).Valid() {
		t.Fatal("accepted invalid job id")
	}

	tok := NewWorkerToken()
	if !ValidWorkerTokenFormat(tok) {
		t.Fatalf("NewWorkerToken() has invalid format")
	}
	if ValidAPITokenFormat(tok) {
		t.Fatal("worker token must not match device token format")
	}
	if ValidWorkerTokenFormat(NewAPIToken()) {
		t.Fatal("device token must not match worker token format")
	}
	if !SecretMatches(tok, HashSecret(tok)) {
		t.Fatal("HashSecret / SecretMatches failed for worker token")
	}
	for _, bad := range []string{"", "lnkw_", tok[:len(tok)-1], tok + "a", "lnkw_" + strings.Repeat("+", 43)} {
		if ValidWorkerTokenFormat(bad) {
			t.Errorf("ValidWorkerTokenFormat(%q) = true, want false", bad)
		}
	}
}

func TestWorkerPaths(t *testing.T) {
	id := JobID("2c5f0f2e-8a6b-4d44-9e70-6a9b5749c401")
	if got := WorkerJobPath(PathWorkerJobResult, id); got != "/v1/worker/jobs/2c5f0f2e-8a6b-4d44-9e70-6a9b5749c401/result" {
		t.Errorf("WorkerJobPath result = %q", got)
	}
	if got := WorkerJobPath(PathWorkerJobFail, id); got != "/v1/worker/jobs/2c5f0f2e-8a6b-4d44-9e70-6a9b5749c401/fail" {
		t.Errorf("WorkerJobPath fail = %q", got)
	}
	if got := WorkerAudioPath(id, WorkerTrackRemote); got != "/v1/worker/jobs/2c5f0f2e-8a6b-4d44-9e70-6a9b5749c401/audio/remote" {
		t.Errorf("WorkerAudioPath = %q", got)
	}
	if PathWorkerHeartbeat != "/v1/worker/heartbeat" || WorkerHeartbeatHeader != "X-Link-Worker-Heartbeat" {
		t.Fatal("worker heartbeat protocol changed")
	}
	if len(WorkerPaths) != 5 {
		t.Errorf("len(WorkerPaths) = %d, want 5", len(WorkerPaths))
	}
}

func TestWorkerClaimValidation(t *testing.T) {
	for _, wait := range []int{0, 1, DefaultWorkerClaimWaitSeconds, MaxWorkerClaimWaitSeconds} {
		if fe := (WorkerClaimRequest{WaitSeconds: wait}).Validate(); fe != nil {
			t.Errorf("wait_s=%d rejected: %v", wait, fe)
		}
	}
	for _, wait := range []int{-1, MaxWorkerClaimWaitSeconds + 1} {
		fe := (WorkerClaimRequest{WaitSeconds: wait}).Validate()
		if fe == nil || fe.Code != ErrInvalidField || fe.Field != "wait_s" {
			t.Errorf("wait_s=%d got %v, want invalid_field wait_s", wait, fe)
		}
	}

	validJob := func() WorkerJob {
		return WorkerJob{
			JobID:          NewJobID(),
			Kind:           WorkerJobKindCall,
			CallID:         NewCallID(),
			Direction:      DirectionOutbound,
			DurationS:      65,
			Tracks:         []WorkerTrack{WorkerTrackRemote, WorkerTrackOwner},
			LeaseExpiresAt: time.Date(2026, 12, 14, 21, 30, 0, 0, time.UTC),
		}
	}
	if fe := (WorkerClaimResponse{Job: validJob()}).Validate(); fe != nil {
		t.Fatalf("valid claim response rejected: %v", fe)
	}

	cases := []struct {
		name  string
		edit  func(*WorkerJob)
		field string
	}{
		{"bad job_id", func(j *WorkerJob) { j.JobID = "bad" }, "job.job_id"},
		{"bad kind", func(j *WorkerJob) { j.Kind = "voicemail" }, "job.kind"},
		{"bad call_id", func(j *WorkerJob) { j.CallID = "bad" }, "job.call_id"},
		{"bad direction", func(j *WorkerJob) { j.Direction = "sideways" }, "job.direction"},
		{"negative duration", func(j *WorkerJob) { j.DurationS = -1 }, "job.duration_s"},
		{"no tracks", func(j *WorkerJob) { j.Tracks = nil }, "job.tracks"},
		{"unknown track", func(j *WorkerJob) { j.Tracks = []WorkerTrack{"other"} }, "job.tracks"},
		{"duplicate track", func(j *WorkerJob) { j.Tracks = []WorkerTrack{WorkerTrackRemote, WorkerTrackRemote} }, "job.tracks"},
		{"zero lease", func(j *WorkerJob) { j.LeaseExpiresAt = time.Time{} }, "job.lease_expires_at"},
		{"one track of a call", func(j *WorkerJob) { j.Tracks = []WorkerTrack{WorkerTrackRemote} }, "job.tracks"},
		{"lease not UTC", func(j *WorkerJob) { j.LeaseExpiresAt = j.LeaseExpiresAt.In(SettingsLocation()) }, "job.lease_expires_at"},
		{"lease with a fraction", func(j *WorkerJob) { j.LeaseExpiresAt = j.LeaseExpiresAt.Add(time.Millisecond) }, "job.lease_expires_at"},
		{"transcript_first on a summary job", func(j *WorkerJob) {
			j.Kind, j.Tracks, j.TranscriptFirst = WorkerJobKindSummary, []WorkerTrack{}, true
			j.Source = &TranscriptResponse{CallID: j.CallID, State: TranscriptReady, Language: "nl",
				Segments: []TranscriptSegment{{Speaker: SpeakerOwner, StartMS: 0, EndMS: 10, Text: "Hallo"}}}
		}, "job.transcript_first"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			j := validJob()
			tc.edit(&j)
			fe := (WorkerClaimResponse{Job: j}).Validate()
			if fe == nil || fe.Code != ErrInvalidField || fe.Field != tc.field {
				t.Fatalf("got %v, want invalid_field %s", fe, tc.field)
			}
		})
	}
}

func TestWorkerResultValidation(t *testing.T) {
	valid := func() WorkerResultRequest {
		return WorkerResultRequest{
			Language: "nl",
			Segments: []WorkerSegment{
				{Track: WorkerTrackRemote, StartMS: 100, EndMS: 1500, Text: "Hallo"},
				{Track: WorkerTrackOwner, StartMS: 1500, EndMS: 2800, Text: "Dag, hoe gaat het?"},
			},
			Summary: "Kort gesprek tussen Alex en de beller.\n\nTerugbellen: morgen om 10:00.",
			Models:  WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31B_q4_0-it"},
		}
	}
	if fe := valid().Validate(); fe != nil {
		t.Fatalf("valid result rejected: %v", fe)
	}

	// Silent call with empty segments and empty summary is valid without LLM.
	silent := WorkerResultRequest{
		Language: "nl",
		Segments: []WorkerSegment{},
		Summary:  "",
		Models:   WorkerModels{STT: "whisper-large-v3"},
	}
	if fe := silent.Validate(); fe != nil {
		t.Fatalf("valid silent result rejected: %v", fe)
	}

	// Transcript first: segments without a summary or a summary model.
	later := valid()
	later.Summary, later.Models.LLM, later.SummaryLater = "", "", true
	if fe := later.Validate(); fe != nil {
		t.Fatalf("valid transcript-first result rejected: %v", fe)
	}

	cases := []struct {
		name  string
		edit  func(*WorkerResultRequest)
		field string
	}{
		{"summary with summary_later", func(r *WorkerResultRequest) { r.SummaryLater = true; r.Models.LLM = "" }, "summary"},
		{"llm model with summary_later", func(r *WorkerResultRequest) { r.SummaryLater = true; r.Summary = "" }, "models.llm"},
		{"auto language", func(r *WorkerResultRequest) { r.Language = "auto" }, "language"},
		{"uppercase language", func(r *WorkerResultRequest) { r.Language = "NL" }, "language"},
		{"empty language", func(r *WorkerResultRequest) { r.Language = "" }, "language"},
		{"nil segments", func(r *WorkerResultRequest) { r.Segments = nil }, "segments"},
		{"bad segment track", func(r *WorkerResultRequest) { r.Segments[0].Track = "both" }, "segments[0].track"},
		{"negative start_ms", func(r *WorkerResultRequest) { r.Segments[0].StartMS = -1 }, "segments[0].start_ms"},
		{"end before start", func(r *WorkerResultRequest) { r.Segments[0].EndMS = 50 }, "segments[0].end_ms"},
		{"start past two hours", func(r *WorkerResultRequest) {
			r.Segments[1].StartMS, r.Segments[1].EndMS = MaxTranscriptOffsetMS+1, MaxTranscriptOffsetMS+2
		}, "segments[1].start_ms"},
		{"end past two hours", func(r *WorkerResultRequest) { r.Segments[1].EndMS = MaxTranscriptOffsetMS + 1 }, "segments[1].end_ms"},
		{"blank segment text", func(r *WorkerResultRequest) { r.Segments[0].Text = "   " }, "segments[0].text"},
		{"newline in segment text", func(r *WorkerResultRequest) { r.Segments[0].Text = "a\nb" }, "segments[0].text"},
		{"unsorted segments", func(r *WorkerResultRequest) {
			r.Segments[0].StartMS = 2000
			r.Segments[0].EndMS = 2500
		}, "segments[1].start_ms"},
		{"missing summary with segments", func(r *WorkerResultRequest) { r.Summary = "   " }, "summary"},
		{"control char in summary", func(r *WorkerResultRequest) { r.Summary = "ok\r\nline" }, "summary"},
		{"missing stt model", func(r *WorkerResultRequest) { r.Models.STT = "" }, "models.stt"},
		{"missing llm model with summary", func(r *WorkerResultRequest) { r.Models.LLM = "" }, "models.llm"},
		{"control char in llm model", func(r *WorkerResultRequest) { r.Models.LLM = "bad\nmodel" }, "models.llm"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			r := valid()
			tc.edit(&r)
			fe := r.Validate()
			if fe == nil || fe.Code != ErrInvalidField || fe.Field != tc.field {
				t.Fatalf("got %v, want invalid_field %s", fe, tc.field)
			}
		})
	}
}

func TestWorkerFailValidation(t *testing.T) {
	for _, reason := range AllWorkerFailReasons {
		if fe := (WorkerFailRequest{Reason: reason}).Validate(); fe != nil {
			t.Errorf("reason %q rejected: %v", reason, fe)
		}
	}
	for _, bad := range []WorkerFailReason{"", "unknown", "whisper crashed on +31612345678", "TRANSCRIBE_FAILED"} {
		fe := (WorkerFailRequest{Reason: bad}).Validate()
		if fe == nil || fe.Code != ErrInvalidField || fe.Field != "reason" {
			t.Errorf("reason %q got %v, want invalid_field reason", bad, fe)
		}
	}
}

func TestValidWorkerLanguage(t *testing.T) {
	for _, ok := range []string{"nl", "en", "de", "fr", "nl-nl", "en-gb", "zh-hans", "yue"} {
		if !ValidWorkerLanguage(ok) {
			t.Errorf("ValidWorkerLanguage(%q) = false, want true", ok)
		}
	}
	for _, bad := range []string{"", "n", "auto", "NL", "nl_NL", "nl-", "-nl", "nl-1", "toolongtagname123", "n1"} {
		if ValidWorkerLanguage(bad) {
			t.Errorf("ValidWorkerLanguage(%q) = true, want false", bad)
		}
	}
}

// TestWorkerPathsStayOutOfOpenAPI: the worker routes are Go-only. They live
// under /v1/worker/, apart from every device and admin path, and
// openapi.json (which the apps read) doesn't list them.
func TestWorkerPathsStayOutOfOpenAPI(t *testing.T) {
	doc := loadOpenAPI(t)
	for _, p := range WorkerPaths {
		if !strings.HasPrefix(p, "/v1/worker/") {
			t.Errorf("%s is not under /v1/worker/", p)
		}
		if containsValue(DevicePaths, p) || containsValue(AdminPaths, p) {
			t.Errorf("%s is also a device or admin path", p)
		}
		if _, ok := doc.Paths[p]; ok {
			t.Errorf("%s is in openapi.json", p)
		}
	}
	if containsValue(AdminPaths, PathAdminWorkerToken) {
		t.Errorf("%s is in AdminPaths", PathAdminWorkerToken)
	}
	if _, ok := doc.Paths[PathAdminWorkerToken]; ok {
		t.Errorf("%s is in openapi.json", PathAdminWorkerToken)
	}
	for _, p := range DevicePaths {
		if strings.HasPrefix(p, "/v1/worker") {
			t.Errorf("device path %s is under the worker prefix", p)
		}
	}
	for name := range doc.Components.Schemas {
		if strings.HasPrefix(name, "Worker") {
			t.Errorf("schema %s is in openapi.json", name)
		}
	}
}
