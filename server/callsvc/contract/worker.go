package contract

import (
	"encoding/base64"
	"fmt"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// Worker API (the AI guest link-ai -> the Link guest link-callsvc)
//
// The worker API is a Go-only internal contract between link-callsvc and the
// transcription worker (cmd/link-ai-worker) running on the AI guest. The mobile apps
// never call these endpoints and do not decode these types, so they are kept
// out of api/openapi.json and api/fixtures/; their golden examples live in
// testdata/worker/.
//
// Authentication and network rules:
//   - Every request carries Authorization: Bearer <worker token> (created on
//     the admin socket with `link-callsvc worker token`; the server stores only
//     HashSecret(token) and checks it with SecretMatches).
//   - Every request must come from the home LAN (failing closed while the
//     not-home rules are unconfigured).
//   - The worker connects out only over HTTPS pinned to link-callsvc's SPKI.
//
// Lifecycle of a transcription job:
//   1. POST /v1/worker/jobs/claim with {"wait_s": 25} long-polls until a job
//      is ready (200 WorkerClaimResponse) or the wait expires (204 No Content).
//      Claiming leases the job for WorkerLeaseDuration (30 minutes); if the
//      worker disappears, the job becomes claimable again after the lease.
//      A job handed out WorkerMaxClaims (6) times ends as failed.
//      While working, a worker advertising heartbeat support sends
//      POST /v1/worker/heartbeat. This never renews the lease.
//   2. GET /v1/worker/jobs/{job_id}/audio/{track} streams audio/wav for each
//      track listed in job.tracks ("remote", "owner").
//   3. POST /v1/worker/jobs/{job_id}/result posts the merged transcript and
//      summary (204 No Content). The server stores the transcript and deletes
//      the call audio. A worker that claimed with WorkerTranscriptFirstHeader
//      gets transcript_first and posts the transcript alone (summary_later);
//      the summary then comes back as its own summary job.
//   4. POST /v1/worker/jobs/{job_id}/fail with {"reason": "<fixed word>"}
//      reports a job failure (204 No Content). The server retries up to
//      WorkerMaxAttempts (3) times with backoff, then marks the call's
//      transcript as failed and deletes the audio.
//
// Privacy: transcripts, summaries, phone numbers and the worker token never
// appear in logs or failure reasons.

// Worker API paths (served over HTTPS on DefaultAPIPort, home LAN only).
// "{job_id}" is a JobID; "{track}" is a WorkerTrack.
const (
	PathWorkerHeartbeat = "/v1/worker/heartbeat"                   // POST
	PathWorkerJobsClaim = "/v1/worker/jobs/claim"                  // POST
	PathWorkerJobAudio  = "/v1/worker/jobs/{job_id}/audio/{track}" // GET
	PathWorkerJobResult = "/v1/worker/jobs/{job_id}/result"        // POST
	PathWorkerJobFail   = "/v1/worker/jobs/{job_id}/fail"          // POST
)

// WorkerPaths lists every worker API path. Kept separate from DevicePaths and
// AdminPaths because the apps and OpenAPI spec do not expose the worker API.
var WorkerPaths = []string{
	PathWorkerHeartbeat,
	PathWorkerJobsClaim,
	PathWorkerJobAudio,
	PathWorkerJobResult,
	PathWorkerJobFail,
}

// PathAdminWorkerToken (POST, on the admin socket only) makes a new worker
// token and answers it once in an AdminWorkerTokenResponse (201); the old
// token stops working at once. It is used by `link-callsvc worker token`.
// Like the worker routes it is Go-only: not in AdminPaths or OpenAPI.
const PathAdminWorkerToken = "/admin/v1/worker/token"

// AdminWorkerTokenResponse is the 201 answer to POST PathAdminWorkerToken.
type AdminWorkerTokenResponse struct {
	Token string `json:"token"`
}

// WorkerJobPath fills a worker path template's {job_id}.
func WorkerJobPath(template string, id JobID) string {
	return strings.Replace(template, "{job_id}", string(id), 1)
}

// WorkerAudioPath returns the audio download path for one track of a job.
func WorkerAudioPath(id JobID, track WorkerTrack) string {
	p := strings.Replace(PathWorkerJobAudio, "{job_id}", string(id), 1)
	return strings.Replace(p, "{track}", string(track), 1)
}

// JobID identifies one transcription job. Same lowercase canonical UUID v4
// format as CallID.
type JobID string

// NewJobID returns a fresh random job id.
func NewJobID() JobID { return JobID(newUUIDv4()) }

// Valid reports whether id is a lowercase canonical version 4 UUID.
func (id JobID) Valid() bool { return validUUIDv4(string(id)) }

// WorkerTokenPrefix starts every worker API token so a leaked token is easy to
// recognise in a scan and never confused with a device API token ("lnkd_").
const WorkerTokenPrefix = "lnkw_"

// workerTokenRandomBytes matches apiTokenRandomBytes: 256 bits of entropy.
const workerTokenRandomBytes = 32

// WorkerTokenLength is the full length of a worker API token.
var WorkerTokenLength = len(WorkerTokenPrefix) + base64.RawURLEncoding.EncodedLen(workerTokenRandomBytes)

// NewWorkerToken returns a fresh worker API token. The server prints it once on
// the admin CLI and stores only HashSecret(token).
func NewWorkerToken() string {
	b := make([]byte, workerTokenRandomBytes)
	mustRandom(b)
	return WorkerTokenPrefix + base64.RawURLEncoding.EncodeToString(b)
}

// ValidWorkerTokenFormat reports whether s looks like a worker API token. It
// says nothing about whether the token is active.
func ValidWorkerTokenFormat(s string) bool {
	if len(s) != WorkerTokenLength || !strings.HasPrefix(s, WorkerTokenPrefix) {
		return false
	}
	return isBase64URL(s[len(WorkerTokenPrefix):])
}

// Worker timing and size limits.
const (
	// WorkerLeaseDuration is how long a claimed job stays leased to the worker
	// before becoming claimable again.
	WorkerLeaseDuration = 30 * time.Minute
	// WorkerMaxAttempts is how many attempts the server allows before marking
	// a call's transcript as failed.
	WorkerMaxAttempts = 3
	// WorkerRetryDelay is how long a failed job waits before it can be
	// claimed again, times the failed attempts so far (10, then 20 minutes).
	// An expired lease is no failed attempt: the job is claimable at once.
	WorkerRetryDelay = 10 * time.Minute
	// WorkerMaxClaims bounds how often one job is handed out, failed
	// attempts and expired leases together. An expired lease is free on its
	// own (a worker restart costs nothing), but a job that crashes the
	// worker every time ends as failed at its next claim after this many.
	WorkerMaxClaims = 6
	// WorkerAudioRetention is the upper bound on how long raw call audio may
	// remain on the Link guest even if no worker claims it.
	WorkerAudioRetention = 7 * 24 * time.Hour
	// WorkerMaxRecordingDuration caps per-call recording length.
	WorkerMaxRecordingDuration = 2 * time.Hour

	// DefaultWorkerClaimWaitSeconds is the default long-poll wait on claim.
	DefaultWorkerClaimWaitSeconds = 25
	// MaxWorkerClaimWaitSeconds caps wait_s on POST /v1/worker/jobs/claim.
	MaxWorkerClaimWaitSeconds = 60

	// MaxWorkerResultBodyBytes caps POST /v1/worker/jobs/{job_id}/result. A
	// 2-hour call transcript easily exceeds MaxRequestBodyBytes (8 KiB).
	MaxWorkerResultBodyBytes = 4 << 20
	// MaxWorkerSegments caps the number of transcript segments in one result.
	MaxWorkerSegments = 20000
	// MaxWorkerSegmentTextRunes caps a single segment's text.
	MaxWorkerSegmentTextRunes = 4096
	// MaxWorkerSummaryRunes caps the plain-text summary length.
	MaxWorkerSummaryRunes = 8192
	// MaxWorkerModelNameRunes caps each model identifier in WorkerModels.
	MaxWorkerModelNameRunes = 128
	// MaxWorkerLanguageLength caps a BCP-47 / ISO 639 language tag.
	MaxWorkerLanguageLength = 16
)

// WorkerJobKind identifies what kind of audio job the worker is asked to run.
type WorkerJobKind string

const (
	// WorkerJobKindCall is a two-track phone call recording (remote + owner).
	WorkerJobKindCall    WorkerJobKind = "call"
	WorkerJobKindSummary WorkerJobKind = "summary"
	// Old workers decode claims strictly. Only send new fields when negotiated.
	WorkerCorrectionsHeader = "X-Link-Corrections"
	// WorkerTranscriptFirstHeader ("1") on a claim says the worker can post
	// a call's transcript before its summary. Such a worker gets
	// transcript_first on audio jobs; older servers ignore the header and
	// older workers never see the field.
	WorkerTranscriptFirstHeader = "X-Link-Transcript-First"
)

// AllWorkerJobKinds lists every WorkerJobKind.
var AllWorkerJobKinds = []WorkerJobKind{WorkerJobKindCall, WorkerJobKindSummary}

// WorkerTrack identifies one recorded side of a call.
type WorkerTrack string

const (
	// WorkerTrackRemote is the other party on the line (ARI spy=in).
	WorkerTrackRemote WorkerTrack = "remote"
	// WorkerTrackOwner is the owner's side of the call (ARI spy=out).
	WorkerTrackOwner WorkerTrack = "owner"
)

// AllWorkerTracks lists every WorkerTrack.
var AllWorkerTracks = []WorkerTrack{WorkerTrackRemote, WorkerTrackOwner}

// WorkerFailReason is the fixed, machine-readable reason word posted to
// POST /v1/worker/jobs/{job_id}/fail. Only values from this list are allowed
// so free-form text (which could contain transcript words or numbers) never
// crosses the API or enters server logs.
type WorkerFailReason string

const (
	// WorkerFailDownloadFailed: downloading one or more audio tracks failed.
	WorkerFailDownloadFailed WorkerFailReason = "download_failed"
	// WorkerFailAudioInvalid: a downloaded audio track is empty, truncated or not valid WAV.
	WorkerFailAudioInvalid WorkerFailReason = "audio_invalid"
	// WorkerFailTranscribeFailed: whisper.cpp failed, timed out or wrote invalid output.
	WorkerFailTranscribeFailed WorkerFailReason = "transcribe_failed"
	// WorkerFailSummarizeFailed: llama.cpp failed (including fallback) or produced no summary.
	WorkerFailSummarizeFailed WorkerFailReason = "summarize_failed"
	// WorkerFailGPUUnavailable: the Vulkan GPU device was missing, unreachable or out of memory.
	WorkerFailGPUUnavailable WorkerFailReason = "gpu_unavailable"
	// WorkerFailInternal: local work directory error or unexpected worker failure.
	WorkerFailInternal WorkerFailReason = "internal"
)

// AllWorkerFailReasons lists every WorkerFailReason.
var AllWorkerFailReasons = []WorkerFailReason{
	WorkerFailDownloadFailed,
	WorkerFailAudioInvalid,
	WorkerFailTranscribeFailed,
	WorkerFailSummarizeFailed,
	WorkerFailGPUUnavailable,
	WorkerFailInternal,
}

// A claim with WorkerHeartbeatHeader set to "1" promises periodic
// heartbeats during long jobs. They do not renew or transfer a lease.
const (
	WorkerHeartbeatHeader = "X-Link-Worker-Heartbeat"
	WorkerStateIdle       = "idle"
	WorkerStateBusy       = "busy"
)

type WorkerHeartbeatRequest struct {
	State string `json:"state"`
	JobID JobID  `json:"job_id,omitempty"`
}

func (r WorkerHeartbeatRequest) Validate() *FieldError {
	switch r.State {
	case WorkerStateIdle:
		if r.JobID != "" {
			return fieldErr(ErrInvalidField, "job_id")
		}
	case WorkerStateBusy:
		if !r.JobID.Valid() {
			return fieldErr(ErrInvalidField, "job_id")
		}
	default:
		return fieldErr(ErrInvalidField, "state")
	}
	return nil
}

// WorkerClaimRequest is POST /v1/worker/jobs/claim. WaitSeconds is how long
// the server may hold the request waiting for a job (0 = return immediately;
// default DefaultWorkerClaimWaitSeconds = 25; max MaxWorkerClaimWaitSeconds).
type WorkerClaimRequest struct {
	WaitSeconds int `json:"wait_s"`
}

// Validate checks a claim request.
func (r WorkerClaimRequest) Validate() *FieldError {
	if r.WaitSeconds < 0 || r.WaitSeconds > MaxWorkerClaimWaitSeconds {
		return fieldErr(ErrInvalidField, "wait_s")
	}
	return nil
}

// WorkerJob describes one transcription job claimed by the worker.
type WorkerJob struct {
	Vocabulary     []string            `json:"vocabulary,omitempty"`
	Source         *TranscriptResponse `json:"source,omitempty"`
	JobID          JobID               `json:"job_id"`
	Kind           WorkerJobKind       `json:"kind"`
	CallID         CallID              `json:"call_id"`
	Direction      Direction           `json:"direction"`
	DurationS      int                 `json:"duration_s"`
	Tracks         []WorkerTrack       `json:"tracks"`
	LeaseExpiresAt time.Time           `json:"lease_expires_at"`
	// TranscriptFirst (audio jobs, negotiated): post the transcript with
	// summary_later as soon as it is made. Link then stores it, deletes
	// the audio and queues the summary as its own summary job.
	TranscriptFirst bool `json:"transcript_first,omitempty"`
}

// Validate checks a WorkerJob's internal consistency.
func (j WorkerJob) Validate() *FieldError {
	if !j.JobID.Valid() {
		return fieldErr(ErrInvalidField, "job_id")
	}
	if !containsValue(AllWorkerJobKinds, j.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	if !j.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if !containsValue(AllDirections, j.Direction) {
		return fieldErr(ErrInvalidField, "direction")
	}
	if j.DurationS < 0 {
		return fieldErr(ErrInvalidField, "duration_s")
	}
	if len(j.Vocabulary) > 0 && (Vocabulary{Terms: j.Vocabulary}).Validate() != nil {
		return fieldErr(ErrInvalidField, "vocabulary")
	}
	if j.Kind == WorkerJobKindSummary {
		if len(j.Tracks) != 0 || j.Tracks == nil || len(j.Vocabulary) > 0 || j.Source == nil || j.Source.CallID != j.CallID || len(j.Source.Segments) == 0 || j.Source.Summary != "" || j.Source.Validate() != nil {
			return fieldErr(ErrInvalidField, "source")
		}
	} else if j.Source != nil {
		return fieldErr(ErrInvalidField, "source")
	}
	if j.TranscriptFirst && j.Kind != WorkerJobKindCall {
		return fieldErr(ErrInvalidField, "transcript_first")
	}
	if j.Kind == WorkerJobKindCall && len(j.Tracks) == 0 {
		return fieldErr(ErrInvalidField, "tracks")
	}
	seen := make(map[WorkerTrack]bool, len(j.Tracks))
	for _, tr := range j.Tracks {
		if !containsValue(AllWorkerTracks, tr) || seen[tr] {
			return fieldErr(ErrInvalidField, "tracks")
		}
		seen[tr] = true
	}
	// A call is always recorded on both tracks.
	if j.Kind == WorkerJobKindCall && len(seen) != len(AllWorkerTracks) {
		return fieldErr(ErrInvalidField, "tracks")
	}
	// Timestamps are RFC 3339 UTC with second precision, like the device API's.
	if j.LeaseExpiresAt.IsZero() || j.LeaseExpiresAt.Location() != time.UTC ||
		!j.LeaseExpiresAt.Equal(j.LeaseExpiresAt.Truncate(time.Second)) {
		return fieldErr(ErrInvalidField, "lease_expires_at")
	}
	return nil
}

// WorkerClaimResponse is the 200 answer to POST /v1/worker/jobs/claim when a
// job is available (when no job is ready after wait_s, the server answers 204
// with no body).
type WorkerClaimResponse struct {
	Job WorkerJob `json:"job"`
}

// Validate checks a claim response.
func (r WorkerClaimResponse) Validate() *FieldError {
	if fe := r.Job.Validate(); fe != nil {
		fe.Field = "job." + fe.Field
		return fe
	}
	return nil
}

// WorkerSegment is one time-stamped speech turn from a single track.
type WorkerSegment struct {
	Track   WorkerTrack `json:"track"`
	StartMS int64       `json:"start_ms"`
	EndMS   int64       `json:"end_ms"`
	Text    string      `json:"text"`
}

// Validate checks a single transcript segment. Times lie within the
// longest recording (WorkerMaxRecordingDuration), as a TranscriptSegment's.
func (s WorkerSegment) Validate() *FieldError {
	if !containsValue(AllWorkerTracks, s.Track) {
		return fieldErr(ErrInvalidField, "track")
	}
	if s.StartMS < 0 || s.StartMS > MaxTranscriptOffsetMS {
		return fieldErr(ErrInvalidField, "start_ms")
	}
	if s.EndMS < s.StartMS || s.EndMS > MaxTranscriptOffsetMS {
		return fieldErr(ErrInvalidField, "end_ms")
	}
	if !validText(s.Text, MaxWorkerSegmentTextRunes) || strings.TrimSpace(s.Text) == "" {
		return fieldErr(ErrInvalidField, "text")
	}
	return nil
}

// WorkerModels records which local models produced a job's transcript and
// summary. LLM may be omitted when a call had no speech and no summary was
// generated.
type WorkerModels struct {
	STT string `json:"stt"`
	LLM string `json:"llm,omitempty"`
}

// Validate checks the model identifiers. When requireLLM is true (any non-empty
// summary), LLM must also be present and valid.
func (m WorkerModels) Validate(requireLLM bool) *FieldError {
	if !validText(m.STT, MaxWorkerModelNameRunes) {
		return fieldErr(ErrInvalidField, "stt")
	}
	if requireLLM || m.LLM != "" {
		if !validText(m.LLM, MaxWorkerModelNameRunes) {
			return fieldErr(ErrInvalidField, "llm")
		}
	}
	return nil
}

// WorkerResultRequest is POST /v1/worker/jobs/{job_id}/result.
//
// Segments must be non-nil (use an empty slice [] for a silent call) and sorted
// in non-decreasing StartMS order. When Segments is non-empty, Summary must be
// non-empty plain text (no markdown; newlines allowed) and Models.LLM must be
// set. With SummaryLater (only for a job claimed with TranscriptFirst),
// the summary and Models.LLM are empty: Link queues the summary as its own
// summary job.
type WorkerResultRequest struct {
	Language     string          `json:"language"`
	Segments     []WorkerSegment `json:"segments"`
	Summary      string          `json:"summary"`
	Models       WorkerModels    `json:"models"`
	SummaryLater bool            `json:"summary_later,omitempty"`
}

// Validate checks a job result before the worker posts it and when the server
// receives it.
func (r WorkerResultRequest) Validate() *FieldError {
	if !ValidWorkerLanguage(r.Language) {
		return fieldErr(ErrInvalidField, "language")
	}
	if r.Segments == nil || len(r.Segments) > MaxWorkerSegments {
		return fieldErr(ErrInvalidField, "segments")
	}
	for i, seg := range r.Segments {
		if fe := seg.Validate(); fe != nil {
			fe.Field = fmt.Sprintf("segments[%d].%s", i, fe.Field)
			return fe
		}
		if i > 0 && seg.StartMS < r.Segments[i-1].StartMS {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].start_ms", i))
		}
	}
	if r.SummaryLater {
		if r.Summary != "" {
			return fieldErr(ErrInvalidField, "summary")
		}
		if r.Models.LLM != "" {
			return fieldErr(ErrInvalidField, "models.llm")
		}
	} else if len(r.Segments) > 0 && strings.TrimSpace(r.Summary) == "" {
		return fieldErr(ErrInvalidField, "summary")
	}
	if r.Summary != "" && !validMultilineText(r.Summary, MaxWorkerSummaryRunes) {
		return fieldErr(ErrInvalidField, "summary")
	}
	if fe := r.Models.Validate(r.Summary != ""); fe != nil {
		fe.Field = "models." + fe.Field
		return fe
	}
	return nil
}

// WorkerFailRequest is POST /v1/worker/jobs/{job_id}/fail.
type WorkerFailRequest struct {
	Reason WorkerFailReason `json:"reason"`
}

// Validate checks a job failure report.
func (r WorkerFailRequest) Validate() *FieldError {
	if !containsValue(AllWorkerFailReasons, r.Reason) {
		return fieldErr(ErrInvalidField, "reason")
	}
	return nil
}

// ValidWorkerLanguage reports whether lang is a canonical lowercase ISO 639 /
// BCP-47 language tag (such as "nl", "en", "nl-nl"). It rejects "auto".
func ValidWorkerLanguage(lang string) bool {
	if len(lang) < 2 || len(lang) > MaxWorkerLanguageLength || lang == "auto" {
		return false
	}
	parts := strings.Split(lang, "-")
	primary := parts[0]
	if len(primary) < 2 || len(primary) > 3 {
		return false
	}
	for i := 0; i < len(primary); i++ {
		if primary[i] < 'a' || primary[i] > 'z' {
			return false
		}
	}
	for _, sub := range parts[1:] {
		if len(sub) < 2 || len(sub) > 8 {
			return false
		}
		for i := 0; i < len(sub); i++ {
			c := sub[i]
			if !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
				return false
			}
		}
	}
	return true
}

// validMultilineText accepts 1..max runes of printable UTF-8 text where LF
// ('\n') is the only allowed control character.
func validMultilineText(s string, max int) bool {
	if s == "" || !utf8.ValidString(s) || utf8.RuneCountInString(s) > max {
		return false
	}
	for _, r := range s {
		if r == '\n' {
			continue
		}
		if unicode.IsControl(r) || r == unicode.ReplacementChar {
			return false
		}
	}
	return true
}
