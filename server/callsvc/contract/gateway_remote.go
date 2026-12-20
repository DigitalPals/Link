package contract

import (
	"net/http"
	"slices"
	"strings"
	"time"
)

// ---------------------------------------------------------------------------
// Remote control of the Link Gateway (POST /v1/gateway/commands,
// GET /v1/gateway/logs and GET /v1/gateway/timing, section 4.10)
//
// The owner asks the paired Pixel to do one thing at a time. The Pixel runs
// restart, reconnect, check_update and send_logs itself (it hears of them in
// its next challenge, gateway/contract/README.md "Remote control"); Link
// runs test_call and test_text itself, through the Pixel's routes. Fixed
// words and numbers only, both ways: never a number, text or address.

// GatewayCommandKind is what the owner asks.
type GatewayCommandKind string

const (
	GatewayCommandRestart     GatewayCommandKind = "restart"      // the Pixel restarts its routes in-process, when idle
	GatewayCommandReconnect   GatewayCommandKind = "reconnect"    // the Pixel cycles airplane mode, when idle, with its root helper
	GatewayCommandCheckUpdate GatewayCommandKind = "check_update" // the Pixel checks Link for a newer Gateway now
	GatewayCommandSendLogs    GatewayCommandKind = "send_logs"    // the Pixel uploads its recent diagnostic lines
	GatewayCommandTestCall    GatewayCommandKind = "test_call"    // Link calls the line's voicemail through the Pixel
	GatewayCommandTestText    GatewayCommandKind = "test_text"    // Link texts the line's own number through the Pixel
)

// AllGatewayCommandKinds lists every GatewayCommandKind, in the order
// GatewayCommands.Supported uses.
var AllGatewayCommandKinds = []GatewayCommandKind{
	GatewayCommandRestart, GatewayCommandReconnect, GatewayCommandCheckUpdate, GatewayCommandSendLogs,
	GatewayCommandTestCall, GatewayCommandTestText,
}

// GatewayCommandState is where a command is.
type GatewayCommandState string

const (
	GatewayCommandPending GatewayCommandState = "pending" // waiting for the Pixel's next poll
	GatewayCommandSent    GatewayCommandState = "sent"    // the Pixel has it, or Link's own test is under way
	GatewayCommandDone    GatewayCommandState = "done"    // finished well: Outcome says how
	GatewayCommandFailed  GatewayCommandState = "failed"  // finished badly: Outcome says why
	GatewayCommandExpired GatewayCommandState = "expired" // the Pixel never picked it up (2 minutes)
)

// AllGatewayCommandStates lists every GatewayCommandState.
var AllGatewayCommandStates = []GatewayCommandState{
	GatewayCommandPending, GatewayCommandSent, GatewayCommandDone, GatewayCommandFailed, GatewayCommandExpired,
}

// GatewayCommandOutcome is how a finished command went.
type GatewayCommandOutcome string

const (
	GatewayOutcomeDone             GatewayCommandOutcome = "done"              // restarted, reconnected, or the logs arrived
	GatewayOutcomeBusy             GatewayCommandOutcome = "busy"              // the Pixel wasn't idle: a call, or texts waiting
	GatewayOutcomeNoRoot           GatewayCommandOutcome = "no_root"           // reconnect without the Pixel's root helper
	GatewayOutcomeFailed           GatewayCommandOutcome = "failed"            // tried and failed
	GatewayOutcomeUpToDate         GatewayCommandOutcome = "up_to_date"        // check_update: no newer Gateway
	GatewayOutcomeUpdateWaiting    GatewayCommandOutcome = "update_waiting"    // check_update: downloaded, installs once the Pixel is idle
	GatewayOutcomeUpdateInstalling GatewayCommandOutcome = "update_installing" // check_update: handed to Android's installer
	GatewayOutcomeUnsupported      GatewayCommandOutcome = "unsupported"       // this Gateway can't (a test build for check_update)
	GatewayOutcomeAnswered         GatewayCommandOutcome = "answered"          // test_call: voicemail answered (AnswerMs)
	GatewayOutcomeNoAnswer         GatewayCommandOutcome = "no_answer"         // test_call: no answer within 30 s
	GatewayOutcomeDelivered        GatewayCommandOutcome = "delivered"         // test_text: it came back (RoundTripMs)
	GatewayOutcomeNotReceived      GatewayCommandOutcome = "not_received"      // test_text: sent, but not back within 3 minutes
	GatewayOutcomeNoReply          GatewayCommandOutcome = "no_reply"          // the Pixel took it but never said how it went
)

// AllGatewayCommandOutcomes lists every GatewayCommandOutcome.
var AllGatewayCommandOutcomes = []GatewayCommandOutcome{
	GatewayOutcomeDone, GatewayOutcomeBusy, GatewayOutcomeNoRoot, GatewayOutcomeFailed, GatewayOutcomeUpToDate,
	GatewayOutcomeUpdateWaiting, GatewayOutcomeUpdateInstalling, GatewayOutcomeUnsupported, GatewayOutcomeAnswered,
	GatewayOutcomeNoAnswer, GatewayOutcomeDelivered, GatewayOutcomeNotReceived, GatewayOutcomeNoReply,
}

// Good reports whether a command that finished with o is done rather than
// failed.
func (o GatewayCommandOutcome) Good() bool {
	switch o {
	case GatewayOutcomeDone, GatewayOutcomeUpToDate, GatewayOutcomeUpdateWaiting, GatewayOutcomeUpdateInstalling,
		GatewayOutcomeAnswered, GatewayOutcomeDelivered:
		return true
	}
	return false
}

// PixelRuns reports whether the Pixel runs k (the others Link runs itself).
func (k GatewayCommandKind) PixelRuns() bool {
	return k == GatewayCommandRestart || k == GatewayCommandReconnect || k == GatewayCommandCheckUpdate ||
		k == GatewayCommandSendLogs
}

// GatewayCommandRequest is the body of POST /v1/gateway/commands.
type GatewayCommandRequest struct {
	Kind GatewayCommandKind `json:"kind"`
}

// Validate checks the request.
func (r GatewayCommandRequest) Validate() *FieldError {
	if !containsValue(AllGatewayCommandKinds, r.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	return nil
}

// GatewayCommandIDLength is the length of a GatewayCommand.ID: lowercase hex.
const GatewayCommandIDLength = 16

// GatewayCommand is one command: the answer to POST /v1/gateway/commands
// and GatewayCommands.Last. Link keeps the last one in memory only.
type GatewayCommand struct {
	// ID is 16 lowercase hex characters, random. The Pixel sees the same ID.
	ID    string              `json:"id"`
	Kind  GatewayCommandKind  `json:"kind"`
	State GatewayCommandState `json:"state"`
	// Outcome is set once State is done or failed.
	Outcome GatewayCommandOutcome `json:"outcome,omitempty"`
	// AnswerMs is test_call's time from dialling to the voicemail's answer.
	AnswerMs *int64 `json:"answer_ms,omitempty"`
	// RoundTripMs is test_text's time from the request to the text's return.
	RoundTripMs *int64    `json:"round_trip_ms,omitempty"`
	RequestedAt time.Time `json:"requested_at"`
	// FinishedAt is set once State is done, failed or expired.
	FinishedAt *time.Time `json:"finished_at,omitempty"`
}

// Finished reports whether the command is over.
func (c GatewayCommand) Finished() bool {
	return c.State == GatewayCommandDone || c.State == GatewayCommandFailed || c.State == GatewayCommandExpired
}

// Validate checks a command as the service builds it.
func (c GatewayCommand) Validate() *FieldError {
	hex := len(c.ID) == GatewayCommandIDLength
	for _, r := range c.ID {
		hex = hex && (r >= '0' && r <= '9' || r >= 'a' && r <= 'f')
	}
	done := c.State == GatewayCommandDone || c.State == GatewayCommandFailed
	switch {
	case !hex:
		return fieldErr(ErrInvalidField, "id")
	case !containsValue(AllGatewayCommandKinds, c.Kind):
		return fieldErr(ErrInvalidField, "kind")
	case !containsValue(AllGatewayCommandStates, c.State):
		return fieldErr(ErrInvalidField, "state")
	case done != (c.Outcome != "") || c.Outcome != "" && (!containsValue(AllGatewayCommandOutcomes, c.Outcome) ||
		c.Outcome.Good() != (c.State == GatewayCommandDone)):
		return fieldErr(ErrInvalidField, "outcome")
	case c.AnswerMs != nil && (c.Outcome != GatewayOutcomeAnswered || *c.AnswerMs < 0):
		return fieldErr(ErrInvalidField, "answer_ms")
	case c.RoundTripMs != nil && (c.Outcome != GatewayOutcomeDelivered || *c.RoundTripMs < 0):
		return fieldErr(ErrInvalidField, "round_trip_ms")
	case c.RequestedAt.IsZero() || c.RequestedAt.Location() != time.UTC:
		return fieldErr(ErrInvalidField, "requested_at")
	case c.Finished() != (c.FinishedAt != nil) || c.FinishedAt != nil && c.FinishedAt.Before(c.RequestedAt):
		return fieldErr(ErrInvalidField, "finished_at")
	}
	return nil
}

// GatewayCommands is GatewayStatus.Commands: what the paired Gateway can do
// now, and the last command.
type GatewayCommands struct {
	// Supported lists the kinds a POST would accept now, busy aside, in
	// AllGatewayCommandKinds order; empty while the Gateway is offline.
	Supported []GatewayCommandKind `json:"supported"`
	// Last is the open or the last command, absent when none since Link
	// started or the pairing began.
	Last *GatewayCommand `json:"last,omitempty"`
}

func (c *GatewayCommands) valid() bool {
	for i, k := range c.Supported {
		if !containsValue(AllGatewayCommandKinds, k) || containsValue(c.Supported[:i], k) {
			return false
		}
	}
	return c.Supported != nil && (c.Last == nil || c.Last.Validate() == nil)
}

// GatewayLogsMaxLines is the most lines GatewayLogs holds.
const GatewayLogsMaxLines = 300

// GatewayLogs is GET /v1/gateway/logs: the Pixel's latest upload after a
// send_logs command. Memory only: a restart, removal or new pairing drops it.
type GatewayLogs struct {
	// ReceivedAt is when Link took the upload, in whole seconds.
	ReceivedAt time.Time `json:"received_at"`
	// AppVersion is the Gateway's version in the upload, if it sent one.
	AppVersion string           `json:"app_version,omitempty"`
	Lines      []GatewayLogLine `json:"lines"`
}

// GatewayLogLine is one diagnostic line, oldest first: the Pixel's own
// clock in whole seconds, and 1-160 printable ASCII characters of fixed
// words with no run of more than 7 digits.
type GatewayLogLine struct {
	At   time.Time `json:"at"`
	Text string    `json:"text"`
}

// Validate checks an upload as the service shows it.
func (l GatewayLogs) Validate() *FieldError {
	switch {
	case l.ReceivedAt.IsZero() || l.ReceivedAt.Location() != time.UTC:
		return fieldErr(ErrInvalidField, "received_at")
	case l.AppVersion != "" && !GatewayAppVersion(l.AppVersion):
		return fieldErr(ErrInvalidField, "app_version")
	case len(l.Lines) == 0 || len(l.Lines) > GatewayLogsMaxLines:
		return fieldErr(ErrInvalidField, "lines")
	}
	for _, line := range l.Lines {
		if !GatewayLogText(line.Text) || line.At.IsZero() || line.At.Location() != time.UTC {
			return fieldErr(ErrInvalidField, "lines")
		}
	}
	return nil
}

// GatewayLogDigitSeparators are what people put between a phone number's
// digits ("+31 6 1234 5678", "06-1234 5678"): in a diagnostic line they
// neither end a run of digits nor count in it.
const GatewayLogDigitSeparators = " -.()/+"

// GatewayLogText reports whether text is a diagnostic line's text: 1-160
// printable ASCII characters other than '<', '>' and '&', without a run of
// more than 7 digits counted across GatewayLogDigitSeparators, so no phone
// number fits in one, also not one written with spaces or dashes. '<', '>'
// and '&' are out because Go's encoder escapes them and the Pixel's
// doesn't. The Gateway listener checks every upload with this rule
// (internal/gateway/contract LogText; the Pixel's logText is the same).
func GatewayLogText(text string) bool {
	if text == "" || len(text) > 160 {
		return false
	}
	run := 0
	for i := 0; i < len(text); i++ {
		b := text[i]
		switch {
		case b < 0x20 || b > 0x7e || b == '<' || b == '>' || b == '&':
			return false
		case b >= '0' && b <= '9':
			if run++; run > 7 {
				return false
			}
		case strings.IndexByte(GatewayLogDigitSeparators, b) >= 0:
		default:
			run = 0
		}
	}
	return true
}

// GatewayTimingMaxCalls is the most calls GatewayTiming holds.
const GatewayTimingMaxCalls = 20

// GatewayTiming is GET /v1/gateway/timing: the recent calls through the
// Pixel, newest first, and their medians. Memory only.
type GatewayTiming struct {
	Calls []GatewayCallTiming `json:"calls"`
	// MedianAudioMs and MedianJitterMs are over the calls that have one.
	MedianAudioMs  *int64 `json:"median_audio_ms,omitempty"`
	MedianJitterMs *int64 `json:"median_jitter_ms,omitempty"`
}

// GatewayCallTiming is one call through the Pixel. Each figure is absent
// when the Pixel or Link didn't measure it.
type GatewayCallTiming struct {
	// At is when the call ended, in whole seconds.
	At        time.Time `json:"at"`
	Direction Direction `json:"direction"`
	// RingMs: from the call reaching the Pixel to it ringing on the phones.
	RingMs *int64 `json:"ring_ms,omitempty"`
	// AudioMs: from the answer to two-way audio.
	AudioMs *int64 `json:"audio_ms,omitempty"`
	// JitterMs is the Pixel's RTP jitter.
	JitterMs *int64 `json:"jitter_ms,omitempty"`
	// Gaps counts audio gaps over 40 ms, all four taps together.
	Gaps *int64 `json:"gaps,omitempty"`
}

// Validate checks a timing view as the service builds it.
func (t GatewayTiming) Validate() *FieldError {
	if t.Calls == nil || len(t.Calls) > GatewayTimingMaxCalls {
		return fieldErr(ErrInvalidField, "calls")
	}
	for i, c := range t.Calls {
		nonNegative := func(v *int64) bool { return v == nil || *v >= 0 }
		if !containsValue(AllDirections, c.Direction) || c.At.Location() != time.UTC ||
			i > 0 && c.At.After(t.Calls[i-1].At) ||
			!nonNegative(c.RingMs) || !nonNegative(c.AudioMs) || !nonNegative(c.JitterMs) || !nonNegative(c.Gaps) {
			return fieldErr(ErrInvalidField, "calls")
		}
	}
	if t.MedianAudioMs != nil && *t.MedianAudioMs < 0 {
		return fieldErr(ErrInvalidField, "median_audio_ms")
	}
	if t.MedianJitterMs != nil && *t.MedianJitterMs < 0 {
		return fieldErr(ErrInvalidField, "median_jitter_ms")
	}
	return nil
}

// Error codes of remote control, apart from the shared list in errors.go.
const (
	ErrGatewayOffline            ErrorCode = "gateway_offline"             // no fresh report from the Gateway: it can't hear a command now
	ErrGatewayBusy               ErrorCode = "gateway_busy"                // a command is open, or a call or test is on the line
	ErrGatewayCallsOff           ErrorCode = "gateway_calls_off"           // test_call while calls through the Gateway don't work
	ErrGatewaySMSOff             ErrorCode = "gateway_sms_off"             // test_text while texts through the Gateway don't work
	ErrGatewayCommandUnsupported ErrorCode = "gateway_command_unsupported" // this Gateway or this Link can't run that kind
	ErrGatewayNumberUnknown      ErrorCode = "gateway_number_unknown"      // test_text: Link isn't told the line's own number
	ErrGatewayLogsNone           ErrorCode = "gateway_logs_none"           // GET /v1/gateway/logs before any upload
)

// gatewayRemoteErrorCodes join AllErrorCodes at start, after the other
// Gateway codes, so the shared list in errors.go stays as it is.
var gatewayRemoteErrorCodes = []ErrorCode{
	ErrGatewayOffline, ErrGatewayBusy, ErrGatewayCallsOff, ErrGatewaySMSOff, ErrGatewayCommandUnsupported,
	ErrGatewayNumberUnknown, ErrGatewayLogsNone,
}

func init() {
	at := slices.Index(AllErrorCodes, ErrGatewayNotClaimed) + 1
	AllErrorCodes = slices.Insert(AllErrorCodes, at, gatewayRemoteErrorCodes...)
}

// gatewayRemoteStatus is the HTTP status of a remote control error code.
func gatewayRemoteStatus(c ErrorCode) (int, bool) {
	switch c {
	case ErrGatewayLogsNone:
		return http.StatusNotFound, true
	case ErrGatewayOffline, ErrGatewayBusy, ErrGatewayCallsOff, ErrGatewaySMSOff:
		return http.StatusConflict, true
	case ErrGatewayCommandUnsupported, ErrGatewayNumberUnknown:
		return http.StatusUnprocessableEntity, true
	}
	return 0, false
}
