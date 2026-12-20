package contract

// Direction of a call as seen from the Odido number.
type Direction string

const (
	DirectionInbound  Direction = "inbound"  // Pixel -> Asterisk -> phones
	DirectionOutbound Direction = "outbound" // phone -> Asterisk -> Pixel
)

// AllDirections lists every Direction.
var AllDirections = []Direction{DirectionInbound, DirectionOutbound}

// CallState is the server-side state of a call. A call only moves forward,
// with one exception: a call that goes from the assistant to a phone (a
// put-through no phone takes, or a pickup whose join leg fails) goes back
// to the assistant. See ValidTransition.
//
// Inbound:  ringing -> answering -> connected -> ended
//
//	ringing -> ended, answering -> ended
//
// Inbound with the receptionist (receptionist.go, assistant.go):
//
//	ringing -> assistant -> ended
//	ringing -> ended (assistant_failed: it couldn't start for a call
//	that goes to it at once, see EndAssistantFailed)
//	assistant -> screening -> answering -> connected -> ended
//	assistant -> answering (a phone picks up from the assistant)
//	screening -> ended
//	screening -> assistant, answering -> assistant (back, see below)
//
// Outbound: pending -> dialing -> connected -> ended
//
//	pending -> ended, dialing -> ended
type CallState string

const (
	// StateRinging: inbound trunk leg is held ringing (180 to the Pixel,
	// never answered) while every enabled device is pushed. No device has won.
	StateRinging CallState = "ringing"
	// StateAnswering: one device won the answer claim, or picked the call
	// up from the assistant. The service waits up to JoinTimeout for that
	// device's SIP join leg. Every other device has already been told
	// answered_elsewhere.
	StateAnswering CallState = "answering"
	// StatePending: an outbound call was accepted by the API. The service waits
	// up to OutboundJoinTimeout for the originating device's SIP join leg.
	StatePending CallState = "pending"
	// StateDialing: the outbound trunk leg to the Pixel exists and is
	// ringing the remote party.
	StateDialing CallState = "dialing"
	// StateConnected: exactly one device leg and the trunk leg are bridged.
	StateConnected CallState = "connected"
	// StateEnded: terminal. EndReason says why.
	StateEnded CallState = "ended"
	// StateAssistant: inbound only. The assistant answered the trunk leg
	// and talks with the caller; no phone rings. The apps show "The
	// assistant is answering", with its live transcript and a pickup
	// button. CallView.Assistant is set from here on. A phone that picks
	// up (POST /v1/calls/{call_id}/pickup) moves the call to answering.
	StateAssistant CallState = "assistant"
	// StateScreening: inbound only. The assistant put the caller through:
	// every phone rings again, for up to PutThroughRingTimeout, showing
	// the screening (CallView.Assistant.Screening), while the caller hears
	// a ringing tone. A phone that answers moves the call to answering as
	// usual. When no phone takes it (none answers in time, every phone
	// declines, or the winner's join leg fails in answering) the call goes
	// back to assistant, which takes a message. The assistant puts a call
	// through at most once, so the call never comes back here.
	StateScreening CallState = "screening"
)

// AllCallStates lists every CallState.
var AllCallStates = []CallState{StateRinging, StateAnswering, StatePending, StateDialing, StateConnected, StateEnded,
	StateAssistant, StateScreening}

// Active reports whether a call in state s still occupies the line.
func (s CallState) Active() bool {
	switch s {
	case StateRinging, StateAnswering, StatePending, StateDialing, StateConnected, StateAssistant, StateScreening:
		return true
	}
	return false
}

// Ringing reports whether the phones ring for a call in state s: ringing,
// or screening (the assistant put it through).
func (s CallState) Ringing() bool { return s == StateRinging || s == StateScreening }

// InitialState is the state a new call of direction d starts in.
func InitialState(d Direction) CallState {
	if d == DirectionOutbound {
		return StatePending
	}
	return StateRinging
}

// ValidTransition reports whether a call of direction d may move from one
// state to another. Staying in the same state is not a transition; callers
// treat a repeated event that would not change the state as a no-op. The
// two steps back to assistant (from screening, and from answering) are for
// a call the assistant had and no phone took: a put-through no phone
// answered, or a winner (of the put-through or of a pickup) whose join leg
// failed. The engine never takes answering -> assistant for a call the
// assistant never answered.
func ValidTransition(d Direction, from, to CallState) bool {
	switch d {
	case DirectionInbound:
		switch from {
		case StateRinging:
			return to == StateAnswering || to == StateAssistant || to == StateEnded
		case StateAssistant:
			return to == StateScreening || to == StateAnswering || to == StateEnded
		case StateScreening:
			return to == StateAnswering || to == StateAssistant || to == StateEnded
		case StateAnswering:
			return to == StateConnected || to == StateAssistant || to == StateEnded
		case StateConnected:
			return to == StateEnded
		}
	case DirectionOutbound:
		switch from {
		case StatePending:
			return to == StateDialing || to == StateEnded
		case StateDialing:
			return to == StateConnected || to == StateEnded
		case StateConnected:
			return to == StateEnded
		}
	}
	return false
}

// EndReason says why a call ended. It is set exactly when State is ended.
type EndReason string

const (
	// EndCompleted: a connected call was hung up by either side.
	EndCompleted EndReason = "completed"
	// EndCallerCancelled: inbound caller hung up before a device connected.
	EndCallerCancelled EndReason = "caller_cancelled"
	// EndTimeout: inbound rang for RingTimeout, or outbound remote did not
	// answer within OutboundDialTimeout.
	EndTimeout EndReason = "timeout"
	// EndDeclined: every device that was pushed for an inbound call declined.
	EndDeclined EndReason = "declined"
	// EndNoDevices: inbound call arrived with no enabled device that has a
	// push token.
	EndNoDevices EndReason = "no_devices"
	// EndLineBusy: inbound call arrived while another call was active.
	EndLineBusy EndReason = "line_busy"
	// EndAnswerFailed: the winning device's SIP join leg did not arrive within
	// JoinTimeout, or failed before it could be bridged.
	EndAnswerFailed EndReason = "answer_failed"
	// EndCancelled: the owning device gave up before the call connected: it
	// hung up an outbound call before the remote party answered, or it won an
	// inbound call and then hung up before its join leg was bridged.
	EndCancelled EndReason = "cancelled"
	// EndRemoteBusy: the outbound remote party was busy.
	EndRemoteBusy EndReason = "remote_busy"
	// EndRemoteUnavailable: the Pixel or carrier could not reach the outbound
	// number (congestion, unavailable, rejected).
	EndRemoteUnavailable EndReason = "remote_unavailable"
	// EndSetupFailed: the outbound join leg did not arrive within
	// OutboundJoinTimeout, or the trunk leg could not be created.
	EndSetupFailed EndReason = "setup_failed"
	// EndServiceRestart: the service or Asterisk restarted while the call was
	// not yet connected, or its channels were gone after a restart.
	EndServiceRestart EndReason = "service_restart"
	// EndQuietHours: inbound call arrived while quiet hours applied
	// (QuietHoursActive). It ends at once, no device is offered it, and the
	// trunk gets CauseUserBusy, so Odido's busy forwarding takes the caller
	// to voicemail.
	EndQuietHours EndReason = "quiet_hours"
	// EndAssistant: the call ended while the assistant had it (state
	// assistant): the caller hung up, or the assistant ended the call after
	// its goodbye, at its time limit or after a long silence. As a
	// call.ended push reason it means the assistant answered (or took the
	// call back after a put-through): stop ringing.
	EndAssistant EndReason = "assistant"
	// EndAssistantFailed: the assistant stopped working (OpenAI dropped or
	// refused) after it answered, and the call was hung up (from state
	// assistant, CauseNormalClearing). Also, from state ringing, the
	// assistant couldn't start (OpenAI refused or didn't answer, the media
	// channel failed, or the call's time to answer ran out) for a call
	// that goes to it at once whatever the phones do: one a phone or Link
	// (a suspected spam label) sent there, or one whose call rule is
	// assistant. No phone rings for it any more, so it ends: busy
	// (CauseUserBusy, InboundTrunkHangupCause) so Odido's voicemail takes
	// the caller, without CallView.Assistant or HistoryEntry.Assistant, in
	// the history as missed (no phone declined it). The phones it was
	// sent from are cleared; a phone that declined it before keeps
	// declined.
	EndAssistantFailed EndReason = "assistant_failed"
)

// AllEndReasons lists every EndReason.
var AllEndReasons = []EndReason{
	EndCompleted, EndCallerCancelled, EndTimeout, EndDeclined, EndNoDevices, EndLineBusy,
	EndAnswerFailed, EndCancelled, EndRemoteBusy, EndRemoteUnavailable, EndSetupFailed, EndServiceRestart,
	EndQuietHours, EndAssistant, EndAssistantFailed,
}

// ValidEndReason reports whether a call of direction d in state from may end
// with reason r.
func ValidEndReason(d Direction, from CallState, r EndReason) bool {
	if !ValidTransition(d, from, StateEnded) {
		return false
	}
	if r == EndServiceRestart {
		return true
	}
	switch d {
	case DirectionInbound:
		switch from {
		case StateRinging:
			switch r {
			case EndCallerCancelled, EndTimeout, EndDeclined, EndNoDevices, EndLineBusy, EndQuietHours, EndAssistantFailed:
				return true
			}
		case StateAnswering:
			// The ring timer stops when a device wins; only JoinTimeout runs.
			return r == EndCallerCancelled || r == EndAnswerFailed || r == EndCancelled
		case StateConnected:
			return r == EndCompleted
		case StateAssistant:
			return r == EndAssistant || r == EndAssistantFailed
		case StateScreening:
			// No phone took it in time: back to the assistant, not an end.
			return r == EndCallerCancelled
		}
	case DirectionOutbound:
		switch from {
		case StatePending:
			return r == EndCancelled || r == EndSetupFailed
		case StateDialing:
			switch r {
			case EndCancelled, EndTimeout, EndRemoteBusy, EndRemoteUnavailable, EndSetupFailed:
				return true
			}
		case StateConnected:
			return r == EndCompleted
		}
	}
	return false
}

// Q.850 hangup causes the service uses when it ends the trunk leg of an
// inbound call that was never answered. They are chosen so Odido's own
// no-answer / busy / unreachable handling still applies.
const (
	CauseNormalClearing    = 16 // completed calls, calls the assistant answered (also when it failed)
	CauseUserBusy          = 17 // declined by every device, line busy, quiet hours, the assistant failed before it answered
	CauseNoAnswer          = 19 // ring timeout, answer failed
	CauseSubscriberAbsent  = 20 // no enabled device
	CauseCallRejected      = 21 // join leg refused (bad or used token, wrong device)
	CauseNormalUnspecified = 31 // anything else
	CauseTemporaryFailure  = 41 // service restart
)

// TrunkHangupCause is the Q.850 cause the service gives the inbound Pixel
// leg when an inbound call ends for reason r (outbound trunk legs are simply
// hung up with CauseNormalClearing). Caller-initiated ends return 0:
// the trunk leg is already gone. For assistant_failed it is the cause once
// the assistant answered; InboundTrunkHangupCause has the one before.
func TrunkHangupCause(r EndReason) int {
	switch r {
	case EndCompleted, EndAssistant, EndAssistantFailed:
		return CauseNormalClearing
	case EndDeclined, EndLineBusy, EndQuietHours:
		return CauseUserBusy
	case EndTimeout, EndAnswerFailed, EndCancelled:
		return CauseNoAnswer
	case EndNoDevices:
		return CauseSubscriberAbsent
	case EndServiceRestart:
		return CauseTemporaryFailure
	case EndCallerCancelled:
		return 0
	}
	return CauseNormalUnspecified
}

// InboundTrunkHangupCause is the Q.850 cause the service gives the inbound
// Pixel leg of a call that ends for reason r; assistantAnswered says
// whether the assistant answered it (CallView.Assistant is set). It is
// TrunkHangupCause, except that assistant_failed before the assistant
// answered is CauseUserBusy: the trunk leg was never answered, so Odido's
// busy forwarding takes the caller to voicemail at once, as for a decline.
func InboundTrunkHangupCause(r EndReason, assistantAnswered bool) int {
	if r == EndAssistantFailed && !assistantAnswered {
		return CauseUserBusy
	}
	return TrunkHangupCause(r)
}

// HistoryOutcomeFor is the outcome GET /v1/history reports for an ended call
// of direction d that ended with reason r; connected says whether it ever
// connected (answered_at is set), assistant whether the assistant answered
// it (HistoryEntry.Assistant is set). A connected call is answered
// (inbound) or completed (outbound) whatever its end reason, so a connected
// call ended by a restart still counts as answered, and so does a call the
// assistant put through. An inbound call that never connected is assistant
// when the assistant answered it, declined when every rung device
// declined, and missed otherwise, also when it ended assistant_failed
// because the assistant couldn't start (no phone declined it); an
// outbound one is not_connected, and the end reason says why.
func HistoryOutcomeFor(d Direction, r EndReason, connected, assistant bool) HistoryOutcome {
	if d == DirectionOutbound {
		if connected {
			return OutcomeCompleted
		}
		return OutcomeNotConnected
	}
	switch {
	case connected:
		return OutcomeAnswered
	case assistant:
		return OutcomeAssistant
	case r == EndDeclined:
		return OutcomeDeclined
	}
	return OutcomeMissed
}

// DeviceCallState is how one device relates to a call. It is reported to that
// device in CallView.Device and drives what its call UI shows.
type DeviceCallState string

const (
	// DeviceRinging: the device was pushed for an inbound call and may answer.
	DeviceRinging DeviceCallState = "ringing"
	// DeviceDeclined: this device declined; others may still answer.
	DeviceDeclined DeviceCallState = "declined"
	// DeviceAnswered: this device won the inbound call.
	DeviceAnswered DeviceCallState = "answered"
	// DeviceAnsweredElsewhere: another device won; stop ringing.
	DeviceAnsweredElsewhere DeviceCallState = "answered_elsewhere"
	// DeviceCleared: the call ended while this device was ringing (caller
	// cancelled, timeout, ...); stop ringing.
	DeviceCleared DeviceCallState = "cleared"
	// DeviceOriginator: this device placed the outbound call.
	DeviceOriginator DeviceCallState = "originator"
	// DeviceAssistant: the assistant has the call and this device doesn't
	// ring: it answered while the device rang (stop ringing), a phone sent
	// the ringing call to it (POST /v1/calls/{call_id}/assistant; the state
	// stays ringing for the second or so it takes to connect), it took the
	// call back after a put-through or a pickup no phone completed, or it
	// answered at once (quiet hours, no phone to ring) and this device was
	// never rung.
	DeviceAssistant DeviceCallState = "assistant"
)

// AllDeviceCallStates lists every DeviceCallState.
var AllDeviceCallStates = []DeviceCallState{
	DeviceRinging, DeviceDeclined, DeviceAnswered, DeviceAnsweredElsewhere, DeviceCleared, DeviceOriginator,
	DeviceAssistant,
}

// ShouldRing reports whether a device in state s should be showing the
// incoming-call UI.
func (s DeviceCallState) ShouldRing() bool { return s == DeviceRinging }
