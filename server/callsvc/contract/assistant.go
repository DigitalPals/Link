package contract

import (
	"fmt"
	"strings"
	"time"
)

// ---------------------------------------------------------------------------
// Calls the assistant answers (the receptionist, receptionist.go)
//
// With the receptionist on, an inbound call goes to the assistant when no
// phone answered within Receptionist.AnswerAfterS, at once during quiet
// hours when DuringQuietHours, and at once when no phone can ring. The call
// moves from ringing to assistant (state.go): every phone that rang stops
// (CallView.Device assistant; a call.ended push with reason assistant to
// the Android phones that rang), and every phone sees the call as active
// with the assistant (CallView.Assistant). When the assistant puts the
// caller through (outside quiet hours, at most once per call) the call
// moves to screening: every phone rings again with a call.incoming push
// marked screened, and reads the caller's name and reason in
// CallView.Assistant.Screening through the API, never from the push. A
// phone that answers takes the call as usual; when none does, the call
// goes back to assistant, which takes a message.
//
// When the call ends, its history entry carries HistoryAssistant: when the
// assistant answered, what came of it (AssistantOutcome) and, for a
// message, the message. Every call the assistant answered has a transcript
// (speakers remote and assistant, from OpenAI's transcriptions). Outside
// quiet hours at call end, an assistant.message push tells the phones a
// message was taken. docs/receptionist.md describes the engine's side.
//
// The phones take part too, whatever receptionist.enabled says (it only
// controls answering on its own):
//
//   - A phone sends a call that rings for it to the assistant
//     (PathCallAssistant, AssistantRequest): every phone stops ringing at
//     once (Device assistant, still state ringing while the assistant
//     connects), then the call moves to assistant as when the assistant
//     answers on its own. If the assistant can't start, the call ends
//     assistant_failed (EndAssistantFailed): busy, so Odido's voicemail,
//     missed in the history (not declined), without the assistant's
//     part, with the phones it was sent from cleared (a phone that
//     declined before keeps declined). The same goes for a call Link
//     sends for a suspected spam label (spam.go), and for one whose call
//     rule is assistant.
//   - When the assistant answers, every enabled phone gets an
//     assistant.answered push (PushAssistantAnswering), except for calls
//     that arrived during quiet hours.
//   - While the assistant has the call, every enabled phone may read what
//     is said: GET PathCallLiveTranscript (LiveTranscript) and the
//     live_transcript event (LiveTranscriptEvent).
//   - A phone picks the call up from the assistant (PathCallPickup): the
//     first pickup wins, the call moves assistant -> answering, and the
//     phone joins as after an answer (AnswerResponse). A join that fails
//     takes the call back to the assistant.

// Receptionist timing.
const (
	// PutThroughRingTimeout is how long the phones ring for a screened call
	// before the assistant takes it back.
	PutThroughRingTimeout = 20 * time.Second
	// AssistantMaxCallDuration bounds how long the assistant keeps a caller.
	AssistantMaxCallDuration = 5 * time.Minute
	// AssistantPushTTL is how long an assistant.message push may wait for an
	// offline phone.
	AssistantPushTTL = 24 * time.Hour
	// AssistantAnsweringPushTTL is how long an assistant.answered push may
	// wait for an offline phone: no longer than the assistant keeps a
	// caller.
	AssistantAnsweringPushTTL = AssistantMaxCallDuration
	// LiveTranscriptEventInterval is the shortest time between two
	// live_transcript events for one call: the server sends at most one
	// per call in each interval, with every change since the last one.
	LiveTranscriptEventInterval = 250 * time.Millisecond
)

// Limits on what the assistant passes on. They are the bridge's own, so
// every message it hands the engine fits.
const (
	// MaxAssistantCallerNameRunes caps a caller's name.
	MaxAssistantCallerNameRunes = 100
	// MaxAssistantReasonRunes caps the reason for a call.
	MaxAssistantReasonRunes = 600
	// MaxCallbackNumberLength caps a call-back number: a leading + and
	// digits.
	MaxCallbackNumberLength = 20
	// MaxAssistantFirstNameRunes caps the first name a phone gives the
	// assistant with a call it sends there (AssistantRequest).
	MaxAssistantFirstNameRunes = 40
)

// CallAssistant is the assistant's part in an inbound call it answered
// (CallView.Assistant): when it answered the trunk leg, and, from the
// put-through on, the screening the phones show.
type CallAssistant struct {
	AnsweredAt time.Time           `json:"answered_at"`
	Screening  *AssistantScreening `json:"screening,omitempty"`
}

// AssistantScreening is what the assistant learned before it put the call
// through: the caller's name and the reason for the call, as the caller
// said them, each absent when the assistant didn't learn it. It reaches the
// phones only in authenticated API answers (CallView), never in a push or
// a log.
type AssistantScreening struct {
	CallerName string `json:"caller_name,omitempty"`
	Reason     string `json:"reason,omitempty"`
}

// Validate checks a screening's text: each field absent, or one line of
// printable text within its limit.
func (s AssistantScreening) Validate() *FieldError {
	if s.CallerName != "" && (!validText(s.CallerName, MaxAssistantCallerNameRunes) || isBlank(s.CallerName)) {
		return fieldErr(ErrInvalidField, "caller_name")
	}
	if s.Reason != "" && (!validText(s.Reason, MaxAssistantReasonRunes) || isBlank(s.Reason)) {
		return fieldErr(ErrInvalidField, "reason")
	}
	return nil
}

// AssistantOutcome is what came of a call the assistant answered.
type AssistantOutcome string

const (
	// AssistantMessageTaken: the assistant took a message
	// (HistoryAssistant.Message), even when OpenAI dropped afterwards.
	AssistantMessageTaken AssistantOutcome = "message"
	// AssistantPutThrough: a phone took the call from the assistant: it
	// answered the put-through, or picked the call up (the entry's
	// answered_at and handled_by are set).
	AssistantPutThrough AssistantOutcome = "put_through"
	// AssistantNoMessage: the call ended without a message (the caller hung
	// up, or had nothing to pass on).
	AssistantNoMessage AssistantOutcome = "no_message"
	// AssistantFailed: the assistant stopped working before it took a
	// message (end reason assistant_failed or service_restart).
	AssistantFailed AssistantOutcome = "failed"
)

// AllAssistantOutcomes lists every AssistantOutcome.
var AllAssistantOutcomes = []AssistantOutcome{AssistantMessageTaken, AssistantPutThrough, AssistantNoMessage, AssistantFailed}

// AssistantMessage is the message the assistant took: the caller's name,
// the reason for the call and a number to call back, each as the caller
// gave them and absent when not given (at least one is there), and whether
// the caller said it is urgent. CallbackNumber holds digits with a leading
// + when the caller gave one; the apps dial it like a typed number
// (NormalizeOutbound).
type AssistantMessage struct {
	CallerName     string `json:"caller_name,omitempty"`
	Reason         string `json:"reason,omitempty"`
	CallbackNumber string `json:"callback_number,omitempty"`
	Urgent         bool   `json:"urgent"`
}

// Validate checks a message: at least one field with text, each within its
// limit, and a call-back number of digits with an optional leading +.
func (m AssistantMessage) Validate() *FieldError {
	if m.CallerName == "" && m.Reason == "" && m.CallbackNumber == "" {
		return fieldErr(ErrInvalidField, "reason")
	}
	if fe := (AssistantScreening{CallerName: m.CallerName, Reason: m.Reason}).Validate(); fe != nil {
		return fe
	}
	if m.CallbackNumber != "" && !ValidCallbackNumber(m.CallbackNumber) {
		return fieldErr(ErrInvalidField, "callback_number")
	}
	return nil
}

// ValidCallbackNumber reports whether s is a call-back number the assistant
// may pass on: at most MaxCallbackNumberLength characters, an optional
// leading + and at least one digit, nothing else.
func ValidCallbackNumber(s string) bool {
	digits := s
	if len(s) > 0 && s[0] == '+' {
		digits = s[1:]
	}
	return len(s) <= MaxCallbackNumberLength && digits != "" && allDigits(digits)
}

// HistoryAssistant is the assistant's part in an ended call
// (HistoryEntry.Assistant): when it answered, what came of it, and the
// message, set exactly when Outcome is message.
type HistoryAssistant struct {
	AnsweredAt time.Time         `json:"answered_at"`
	Outcome    AssistantOutcome  `json:"outcome"`
	Message    *AssistantMessage `json:"message,omitempty"`
}

// The assistant.message push (push.go) has one fixed text, in the APNs
// alert and in the Android app's own notification: never a name, a number
// or the message.
const (
	AssistantAlertTitle = "The assistant took a message"
	AssistantAlertBody  = "Open Link to read it."
)

// The assistant.answered push (push.go) has one fixed text in the iPhone's
// APNs alert: never a name or a number. The Android app writes its own
// notification and may add the contact's name it looks up itself.
const (
	AssistantAnsweringAlertTitle = "The assistant is answering a call"
	AssistantAnsweringAlertBody  = "Open Link to follow it or pick up."
)

// The assistant.answered push of a call that carries CallView.SuspectedSpam
// (PushMessage.SuspectedSpam, spam.go) has its own fixed text, the same on
// both phones: never a name or a number.
const (
	SpamAnsweringAlertTitle = "Suspected spam call"
	SpamAnsweringAlertBody  = "The assistant is answering it. Open Link to follow it or pick up."
)

// ---------------------------------------------------------------------------
// Sending a ringing call to the assistant (POST /v1/calls/{call_id}/assistant)

// AssistantFirstNameField is the field of a 422 on the request.
const AssistantFirstNameField = "first_name"

// AssistantRequest is POST /v1/calls/{call_id}/assistant. FirstName is
// optional: the caller's given name from the phone's own address book
// (Link keeps no contacts), so the assistant can greet them. It goes only
// into the assistant's prompt for this call (so to OpenAI), never into a
// log, a push, a call view or the history. Absent, null and blank all mean
// no name. Ring is optional too: the ring the phone sends to the assistant
// (ring.go); a ring that isn't the call's ring now is invalid_call_state.
// An empty body ({}) is valid.
type AssistantRequest struct {
	FirstName string `json:"first_name,omitempty"`
	Ring      *int   `json:"ring,omitempty"`
}

// UnmarshalJSON decodes the request strictly, each member name once
// (RingRequest.UnmarshalJSON): a second "Ring" can't erase the ring.
func (r *AssistantRequest) UnmarshalJSON(raw []byte) error {
	type plain AssistantRequest
	var out plain
	if err := decodeOnceEach(raw, &out); err != nil {
		return err
	}
	*r = AssistantRequest(out)
	return nil
}

// Validate checks the request and returns the first name to use, "" for
// none: after trimming white space, 1 to MaxAssistantFirstNameRunes runes
// without control characters (one line), else invalid_field
// "first_name". A ring below FirstRing is invalid_field "ring".
func (r AssistantRequest) Validate() (string, *FieldError) {
	if fe := validateRing(r.Ring); fe != nil {
		return "", fe
	}
	name := strings.TrimSpace(r.FirstName)
	if name == "" {
		return "", nil
	}
	if !validText(name, MaxAssistantFirstNameRunes) {
		return "", fieldErr(ErrInvalidField, AssistantFirstNameField)
	}
	return name, nil
}

// SentRing is the ring the request names, 0 for none (absent or null).
func (r AssistantRequest) SentRing() int { return sentRing(r.Ring) }

// AssistantResponse is the 200 answer to POST
// /v1/calls/{call_id}/assistant: the call as this device sees it now,
// normally still ringing with Device assistant while the assistant
// connects, or already in state assistant.
//
// It is allowed for an inbound call in state ringing from a device whose
// Device is ringing (the first ring; the screened ring is declined
// instead). Repeating it, or sending a call that is already with the
// assistant (ringing with Device assistant, or state assistant or
// screening), answers 200 with the current view and changes nothing.
// Otherwise: not_found (a call this device can't see), call_ended,
// call_answered_elsewhere, call_declined (this device declined it),
// invalid_call_state (any other state), and assistant_unavailable when
// the service has no working OpenAI key (the phone declines instead).
type AssistantResponse struct {
	Call CallView `json:"call"`
}

// AssistantSendable reports whether a device whose relation to a call is
// device may send the call, in state s, to the assistant: an inbound call
// that rings for the device for the first time.
func AssistantSendable(s CallState, device DeviceCallState) bool {
	return s == StateRinging && device == DeviceRinging
}

// WithAssistant reports whether the assistant has, or is taking, a call in
// state s that the device sees as device: sending it there again changes
// nothing.
func WithAssistant(s CallState, device DeviceCallState) bool {
	return s == StateAssistant || s == StateScreening || (s == StateRinging && device == DeviceAssistant)
}

// ---------------------------------------------------------------------------
// Picking up: a phone takes the call over (POST /v1/calls/{call_id}/pickup)
//
// Allowed while the state is assistant, from any enabled device: no body
// (or {}; any other body is bad_request). The first pickup wins
// atomically: the call moves assistant -> answering with this device as
// owner (Device answered; every other device answered_elsewhere), and the
// answer is an AnswerResponse with Join, as for an answer. The assistant
// says one short hand-over line and stops listening; once the phone's leg
// is bridged the assistant leaves and the call is connected (AnsweredAt
// when the phone connected). If the join leg fails or doesn't arrive
// within JoinTimeout, or the owner hangs up (POST
// /v1/calls/{call_id}/hangup) before its leg is connected, the call goes
// back to assistant (every device Device assistant again) and the
// assistant carries on. The winner repeating it gets the same Join while
// answering (also once its leg came), and the call without Join once
// connected. Otherwise: not_found, call_ended, call_answered_elsewhere
// (another device picked up or answered), invalid_call_state (any other
// state, the screened ring included: phones answer that ring instead; and
// once the assistant is ending the call) and service_unavailable (ARI not
// connected). The history's outcome for a picked-up call is
// put_through: a phone took it.

// Pickable reports whether a call in state s can be picked up from the
// assistant.
func Pickable(s CallState) bool { return s == StateAssistant }

// ---------------------------------------------------------------------------
// The live transcript (GET /v1/calls/{call_id}/live-transcript and the
// live_transcript event)
//
// While the assistant has a call (CallView.Assistant set and the call
// active: states assistant and screening, and answering or connected
// after it), every enabled device may read what was said with the
// assistant so far. Segments come from OpenAI's running transcriptions of
// both sides. Each has a dense Index from 0 in the order they started;
// StartMS counts from when the assistant answered, as in the assistant's
// transcript, and never goes down from one index to the next. A segment's
// text only grows while Final is false; once Final it never changes again.
// The live transcript isn't stored: the call's transcript
// (TranscriptResponse) is the record once it ends. Ended calls, calls
// without the assistant and calls the device can't see are not_found. Its
// text goes only into these authenticated answers and events: never into
// a log, a push, an admin view or an error.

// LiveSegment is one turn of the live transcript. A trailing ellipsis can
// mark interrupted assistant playback, as in the stored TranscriptSegment.
type LiveSegment struct {
	Index   int               `json:"index"`
	Speaker TranscriptSpeaker `json:"speaker"` // remote or assistant
	StartMS int64             `json:"start_ms"`
	Text    string            `json:"text"`
	Final   bool              `json:"final"`
}

// Validate checks one segment: a speaker remote or assistant, a time from
// 0 to MaxTranscriptOffsetMS and one line of 1 to
// MaxTranscriptSegmentTextRunes characters.
func (s LiveSegment) Validate() *FieldError {
	if s.Index < 0 {
		return fieldErr(ErrInvalidField, "index")
	}
	if s.Speaker != SpeakerRemote && s.Speaker != SpeakerAssistant {
		return fieldErr(ErrInvalidField, "speaker")
	}
	if s.StartMS < 0 || s.StartMS > MaxTranscriptOffsetMS {
		return fieldErr(ErrInvalidField, "start_ms")
	}
	if !validText(s.Text, MaxTranscriptSegmentTextRunes) || isBlank(s.Text) {
		return fieldErr(ErrInvalidField, "text")
	}
	return nil
}

// LiveTranscript is GET /v1/calls/{call_id}/live-transcript: every segment
// so far, in index order. Segments is [] before anything was said; never
// null.
type LiveTranscript struct {
	CallID   CallID        `json:"call_id"`
	Segments []LiveSegment `json:"segments"`
}

// Validate checks a live transcript: a call id, valid segments whose
// indexes run 0, 1, 2, … and whose start_ms never goes down, at most
// MaxTranscriptSegments of them.
func (t LiveTranscript) Validate() *FieldError {
	if !t.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if t.Segments == nil || len(t.Segments) > MaxTranscriptSegments {
		return fieldErr(ErrInvalidField, "segments")
	}
	for i, seg := range t.Segments {
		if fe := seg.Validate(); fe != nil {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].%s", i, fe.Field))
		}
		if seg.Index != i {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].index", i))
		}
		if i > 0 && seg.StartMS < t.Segments[i-1].StartMS {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].start_ms", i))
		}
	}
	return nil
}

// LiveTranscriptEvent is the data of the live_transcript event: only the
// segments that are new or changed since the previous event for the call,
// in index order (at least one). Apps put each segment in place by its
// index. They read the whole live transcript with GET after hello or a
// reconnect, and when an event leaves a gap in the indexes.
type LiveTranscriptEvent struct {
	CallID   CallID        `json:"call_id"`
	Segments []LiveSegment `json:"segments"`
}

// Validate checks an event: a call id and 1 to MaxTranscriptSegments valid
// segments with rising indexes.
func (e LiveTranscriptEvent) Validate() *FieldError {
	if !e.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if len(e.Segments) == 0 || len(e.Segments) > MaxTranscriptSegments {
		return fieldErr(ErrInvalidField, "segments")
	}
	for i, seg := range e.Segments {
		if fe := seg.Validate(); fe != nil {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].%s", i, fe.Field))
		}
		if i > 0 && seg.Index <= e.Segments[i-1].Index {
			return fieldErr(ErrInvalidField, fmt.Sprintf("segments[%d].index", i))
		}
	}
	return nil
}

// LiveTranscriptReadable reports whether a call's live transcript can be
// read: the call is active and the assistant answered it.
func LiveTranscriptReadable(v CallView) bool {
	return v.State.Active() && v.Assistant != nil
}
