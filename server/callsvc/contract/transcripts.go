package contract

import (
	"fmt"
	"strings"
	"time"
)

// ---------------------------------------------------------------------------
// Transcripts (the transcripts group of GET/PATCH /v1/settings)
//
// With transcripts on, Link records each call that connects (both sides,
// every route, both directions), has it transcribed and summarised at
// home by the worker on the AI guest (worker.go), and deletes the audio
// afterwards. Each call takes the setting when it is created (an inbound
// call arrives, an outbound call is placed) as its own
// CallView.Transcribe, which the phones may change for that call (PUT
// /v1/calls/{call_id}/transcribe, below); changing the setting afterwards
// doesn't change the calls that exist. Off by default. The rules of PATCH
// are those of quiet_hours and battery_care: a merge of the fields sent,
// the version check, 409 settings_changed and a notice to the other
// phones (TranscriptsNotice). Vectors: testdata/transcripts_rules.json.

// Fields of a 422 in PATCH /v1/settings for the transcripts group.
const TranscriptsField = "transcripts"

// Transcripts is the stored transcripts group, and its view in GET
// /v1/settings: one field, not read-only.
type Transcripts struct {
	Enabled bool `json:"enabled"`
}

// DefaultTranscripts is the group of a server that never stored one: off.
func DefaultTranscripts() Transcripts { return Transcripts{Enabled: false} }

// Valid reports whether t is a group MergeTranscripts could have stored:
// every value is.
func (t Transcripts) Valid() bool { return true }

// TranscriptsPatch is the transcripts object of PATCH /v1/settings: only
// the fields the phone changes. An absent field keeps the stored one.
type TranscriptsPatch struct {
	Enabled *bool `json:"enabled,omitempty"`
}

// MergeTranscripts merges a PATCH's transcripts into the stored group and
// checks the result. No transcripts, or one without any field, is
// invalid_field "transcripts" (422). A wrong JSON type (a string, null)
// is a 400 bad_request from the strict decode, before this.
func MergeTranscripts(stored Transcripts, patch *TranscriptsPatch) (Transcripts, *FieldError) {
	if patch == nil || patch.Enabled == nil {
		return Transcripts{}, fieldErr(ErrInvalidField, TranscriptsField)
	}
	merged := stored
	merged.Enabled = *patch.Enabled
	return merged, nil
}

// TranscriptsNotice is the server_change the other phones are told about
// when the stored group changes from before to after, or "" for none:
// turned on gives transcripts_on, turned off transcripts_off. Calls being
// recorded is worth telling every phone.
func TranscriptsNotice(before, after Transcripts) ServerChange {
	switch {
	case before.Enabled == after.Enabled:
		return ""
	case after.Enabled:
		return ServerChangeTranscriptsOn
	}
	return ServerChangeTranscriptsOff
}

// ---------------------------------------------------------------------------
// A call's transcript (GET /v1/calls/{call_id}/transcript)
//
// A recorded call (connected with its transcribe on) gets a transcript:
// pending from the moment the call ends (its job is queued), then ready
// when the worker's result is stored, or failed after the worker's last
// attempt failed or its audio expired. The history entry carries the state
// (HistoryEntry.Transcript); GET /v1/calls/{call_id}/transcript carries
// the text. Every enabled phone may read every transcript, as it reads
// every history entry. A call without a history entry (unknown, deleted,
// pruned) or without a transcript is 404 not_found. EventTranscript tells
// the open event streams when a state changes. No push: the content stays
// in the app.

// TranscriptState is how far a call's transcript is.
type TranscriptState string

const (
	// TranscriptPending: the call was recorded and waits for the worker,
	// or the worker is on it.
	TranscriptPending TranscriptState = "pending"
	// TranscriptReady: the transcript and summary are stored; the audio is
	// gone.
	TranscriptReady TranscriptState = "ready"
	// TranscriptFailed: the worker could not make one after
	// WorkerMaxAttempts, or no worker took the job within
	// WorkerAudioRetention; the audio is gone.
	TranscriptFailed TranscriptState = "failed"
)

// AllTranscriptStates lists every TranscriptState.
var AllTranscriptStates = []TranscriptState{TranscriptPending, TranscriptReady, TranscriptFailed}

// TranscriptSpeaker says who spoke a segment.
type TranscriptSpeaker string

const (
	// SpeakerOwner is the owner (the recording's owner track).
	SpeakerOwner TranscriptSpeaker = "owner"
	// SpeakerRemote is the other party (the remote track).
	SpeakerRemote TranscriptSpeaker = "remote"
	// SpeakerAssistant is the AI receptionist that answered the call for
	// the owner.
	SpeakerAssistant TranscriptSpeaker = "assistant"
)

// AllTranscriptSpeakers lists every TranscriptSpeaker.
var AllTranscriptSpeakers = []TranscriptSpeaker{SpeakerOwner, SpeakerRemote, SpeakerAssistant}

// SpeakerForTrack is the speaker of a worker track's segments.
func SpeakerForTrack(t WorkerTrack) TranscriptSpeaker {
	if t == WorkerTrackOwner {
		return SpeakerOwner
	}
	return SpeakerRemote
}

// Transcript limits. They are the worker result's, so every result the
// server accepts makes a valid transcript.
const (
	// MaxTranscriptSegments caps the segments of one transcript.
	MaxTranscriptSegments = MaxWorkerSegments
	// MaxTranscriptSegmentTextRunes caps one segment's text.
	MaxTranscriptSegmentTextRunes = MaxWorkerSegmentTextRunes
	// MaxTranscriptSummaryRunes caps the summary.
	MaxTranscriptSummaryRunes = MaxWorkerSummaryRunes
	// MaxTranscriptTextBytes caps the UTF-8 bytes of every segment's text
	// and the summary together: no more than one result body holds.
	MaxTranscriptTextBytes = MaxWorkerResultBodyBytes
	// MaxTranscriptOffsetMS caps start_ms and end_ms: no recording runs
	// longer than WorkerMaxRecordingDuration.
	MaxTranscriptOffsetMS = int64(WorkerMaxRecordingDuration / time.Millisecond)
)

// TranscriptSegment is one speech turn: who spoke, from when until when
// (milliseconds from the start of the recording) and what was said (one
// line of plain text). A trailing ellipsis can mark an assistant turn
// whose last words the caller may not have heard.
type TranscriptSegment struct {
	Speaker TranscriptSpeaker `json:"speaker"`
	StartMS int64             `json:"start_ms"`
	EndMS   int64             `json:"end_ms"`
	Text    string            `json:"text"`
}

// Validate checks one segment.
func (s TranscriptSegment) Validate() *FieldError {
	if !containsValue(AllTranscriptSpeakers, s.Speaker) {
		return fieldErr(ErrInvalidField, "speaker")
	}
	if s.StartMS < 0 || s.StartMS > MaxTranscriptOffsetMS {
		return fieldErr(ErrInvalidField, "start_ms")
	}
	if s.EndMS < s.StartMS || s.EndMS > MaxTranscriptOffsetMS {
		return fieldErr(ErrInvalidField, "end_ms")
	}
	if !validText(s.Text, MaxTranscriptSegmentTextRunes) || isBlank(s.Text) {
		return fieldErr(ErrInvalidField, "text")
	}
	return nil
}

// TranscriptResponse is GET /v1/calls/{call_id}/transcript. Language,
// Summary and Segments are filled only while State is ready: Language is
// the call's language tag ("nl"), Summary the plain-text summary (absent
// when there is none, such as for a call without speech), and Segments the
// conversation in time order (empty for a call without speech). A pending
// or failed transcript has an empty segments list and neither language
// nor summary.
type TranscriptResponse struct {
	Editable       bool                `json:"editable,omitempty"`
	SummaryPending bool                `json:"summary_pending,omitempty"`
	CallID         CallID              `json:"call_id"`
	State          TranscriptState     `json:"state"`
	Language       string              `json:"language,omitempty"`
	Summary        string              `json:"summary,omitempty"`
	Segments       []TranscriptSegment `json:"segments"`
}

// Validate checks a transcript's internal consistency: a known state; for
// ready, a language, at most MaxTranscriptSegments valid segments in
// start_ms order, a summary of at most MaxTranscriptSummaryRunes (newlines
// allowed) and at most MaxTranscriptTextBytes of text in all; otherwise
// no language, no summary and no segments. Segments is never null.
func (r TranscriptResponse) Validate() *FieldError {
	if !r.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if !containsValue(AllTranscriptStates, r.State) {
		return fieldErr(ErrInvalidField, "state")
	}
	if r.Segments == nil {
		return fieldErr(ErrInvalidField, "segments")
	}
	if r.Editable && (r.State != TranscriptReady || len(r.Segments) == 0) {
		return fieldErr(ErrInvalidField, "editable")
	}
	if r.SummaryPending && !r.Editable {
		return fieldErr(ErrInvalidField, "summary_pending")
	}
	if r.State != TranscriptReady {
		switch {
		case r.Language != "":
			return fieldErr(ErrInvalidField, "language")
		case r.Summary != "":
			return fieldErr(ErrInvalidField, "summary")
		case len(r.Segments) != 0:
			return fieldErr(ErrInvalidField, "segments")
		}
		return nil
	}
	if !ValidWorkerLanguage(r.Language) {
		return fieldErr(ErrInvalidField, "language")
	}
	if len(r.Segments) > MaxTranscriptSegments {
		return fieldErr(ErrInvalidField, "segments")
	}
	total := len(r.Summary)
	for i, seg := range r.Segments {
		if fe := seg.Validate(); fe != nil {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].%s", i, fe.Field))
		}
		if i > 0 && seg.StartMS < r.Segments[i-1].StartMS {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].start_ms", i))
		}
		total += len(seg.Text)
	}
	if r.Summary != "" && (!validMultilineText(r.Summary, MaxTranscriptSummaryRunes) || isBlank(r.Summary)) {
		return fieldErr(ErrInvalidField, "summary")
	}
	if total > MaxTranscriptTextBytes {
		return fieldErr(ErrInvalidField, "segments")
	}
	return nil
}

// NewTranscriptResponse is the answer for a transcript that isn't ready:
// pending or failed, with an empty segments list.
func NewTranscriptResponse(id CallID, state TranscriptState) TranscriptResponse {
	return TranscriptResponse{CallID: id, State: state, Segments: []TranscriptSegment{}}
}

// ReadyTranscript is the ready transcript a valid worker result makes for
// its call: the result's language and summary, and its segments in their
// order with each track mapped to its speaker (SpeakerForTrack).
func ReadyTranscript(id CallID, r WorkerResultRequest) TranscriptResponse {
	segs := make([]TranscriptSegment, len(r.Segments))
	for i, s := range r.Segments {
		segs[i] = TranscriptSegment{Speaker: SpeakerForTrack(s.Track), StartMS: s.StartMS, EndMS: s.EndMS, Text: s.Text}
	}
	return TranscriptResponse{CallID: id, State: TranscriptReady, Language: r.Language, Summary: r.Summary, Segments: segs}
}

// TranscriptEvent is the data of the transcript event, sent to every open
// event stream (every enabled phone) when a call's transcript changes
// state: pending when its call ended, then ready or failed. An app that
// shows that call's history entry or transcript reloads it. Only the id
// and the state: never the text.
type TranscriptEvent struct {
	CallID CallID          `json:"call_id"`
	State  TranscriptState `json:"state"`
}

// Validate checks a transcript event.
func (e TranscriptEvent) Validate() *FieldError {
	if !e.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if !containsValue(AllTranscriptStates, e.State) {
		return fieldErr(ErrInvalidField, "state")
	}
	return nil
}

// ---------------------------------------------------------------------------
// Transcribing one call (PUT /v1/calls/{call_id}/transcribe)
//
// CallView.Transcribe says whether a call is recorded for a transcript
// while it is connected (the owner's part; the assistant's part of a call it
// answered always has its transcript). It starts as the transcripts
// setting when the call is created. A phone changes it for one call:
//
//   - who: the device that owns the call (Device answered or originator),
//     a device the call rings for (Device ringing, also while screening),
//     and, while the assistant has the call, any enabled device (Device
//     assistant). Any other device gets not_found;
//   - enabled true is allowed in every active state. A connected call that
//     isn't recorded yet is recorded from then on, and its transcript
//     covers the call from that moment;
//   - enabled false is allowed until the call connects. A connected call
//     that is recorded can't stop: 409 transcribe_locked;
//   - the same value answers 200 and changes nothing; a change raises the
//     call's version by one and sends a call event to every device that
//     sees the call;
//   - an ended call is 409 call_ended.
//
// Outbound calls are placed as before (PlaceCallRequest has no field for
// it); the app sends this PUT right after when the person chose otherwise
// in the dialer. An older server answers not_found: the apps then hide the
// switch. Link retains the saved choice when ending a call after a restart.

// TranscribeEnabledField is the field of a 422 on the request.
const TranscribeEnabledField = "enabled"

// TranscribeRequest is PUT /v1/calls/{call_id}/transcribe. Enabled is
// required: missing or null is invalid_field "enabled" (422); a wrong JSON
// type is a 400 bad_request from the strict decode.
type TranscribeRequest struct {
	Enabled *bool `json:"enabled"`
}

// Validate checks the request and returns the value asked for.
func (r TranscribeRequest) Validate() (bool, *FieldError) {
	if r.Enabled == nil {
		return false, fieldErr(ErrInvalidField, TranscribeEnabledField)
	}
	return *r.Enabled, nil
}

// TranscribeResponse is the 200 answer to PUT
// /v1/calls/{call_id}/transcribe: the call as this device sees it now.
type TranscribeResponse struct {
	Call CallView `json:"call"`
}

// TranscribeAllowed reports whether a device whose relation to a call is
// device may change the call's transcribe value: its owner, a device it
// rings for, or any device while the assistant has the call. Once a device
// answered or picked up the call (answering, connected), every other
// device's relation says it may not (answered_elsewhere, declined), and the
// service allows only the owner.
func TranscribeAllowed(device DeviceCallState) bool {
	switch device {
	case DeviceAnswered, DeviceOriginator, DeviceRinging, DeviceAssistant:
		return true
	}
	return false
}

// TranscribeRefusal is the 409 code for setting a call in state s, whose
// transcribe value is current, to want; "" when the request is allowed
// (also when nothing changes): call_ended for an ended call,
// transcribe_locked for turning off a connected call that is recorded.
func TranscribeRefusal(s CallState, current, want bool) ErrorCode {
	switch {
	case s == StateEnded:
		return ErrCallEnded
	case s == StateConnected && current && !want:
		return ErrTranscribeLocked
	}
	return ""
}

// isBlank reports whether s holds nothing but white space.
func isBlank(s string) bool { return strings.TrimSpace(s) == "" }
