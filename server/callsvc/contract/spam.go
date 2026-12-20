package contract

import "time"

// ---------------------------------------------------------------------------
// Suspected spam (docs/call-service-api.md 4.19)
//
// Google Phone on the Pixel labels some incoming calls as spam. Link
// Gateway reads that label from Google Phone's incoming-call notification
// and tells Link which call it was: the "spam" field of its report, which
// names the SIP Call-ID of the INVITE the Gateway sent for the cellular
// call (gateway/contract/README.md, "Suspected spam"). Link matches the
// Call-ID with the Pixel route's inbound call (the channel variable
// LINK_SIP_CALLID, which the dialplan sets from CHANNEL(pjsip,call-id)
// and the StasisStart carries) and decides with SpamLabelAction:
//
//   - the call, and its history entry, get SuspectedSpam;
//   - a ringing call outside Favourites and the ring rule goes to the assistant when its
//     receptionist.spam_to_assistant is on and the assistant is available,
//     exactly as when a phone sends it (POST /v1/calls/{call_id}/assistant)
//     but on Link's own behalf: no first name and no sending phone;
//   - the assistant.answered push of such a call says it is suspected spam
//     (NewSuspectedSpamAnsweringPush).
//
// The label never reaches the assistant (its prompt and greeting are those
// of a call it answers on its own), a log, a push other than that flag, or
// anything about the caller. The Call-ID is never logged or stored.

// SpamLabelLateWindow is how long after a call ended a label still marks
// its history entry (and its ended call view). A later label is ignored.
const SpamLabelLateWindow = 60 * time.Second

// SpamLabelEarlyWindow is how long Link keeps, in memory only, a label whose
// Call-ID names no call yet: the report can beat the INVITE's StasisStart.
// A Pixel inbound call that enters Stasis with that Call-ID within this
// time takes the label as it arrives. Then the label is forgotten.
const SpamLabelEarlyWindow = 15 * time.Second

// DefaultSpamToAssistant is receptionist.spam_to_assistant on a server that
// never stored it: on.
const DefaultSpamToAssistant = true

// SpamAction is what a suspected spam label does to the call it names.
type SpamAction string

const (
	// SpamActionIgnore: no effect at all (an outbound call, or one that ended
	// more than SpamLabelLateWindow ago).
	SpamActionIgnore SpamAction = "ignore"
	// SpamActionLabel: the call gets SuspectedSpam and nothing else changes. For
	// an ended call only its history entry and ended call view change.
	SpamActionLabel SpamAction = "label"
	// SpamActionAssistant: the call gets SuspectedSpam and, in the same
	// change, Link sends it to the assistant.
	SpamActionAssistant SpamAction = "assistant"
)

// AllSpamActions lists every SpamAction.
var AllSpamActions = []SpamAction{SpamActionIgnore, SpamActionLabel, SpamActionAssistant}

// SpamLabelCall is what SpamLabelAction needs to know about the call a
// label names, at the moment Link accepts the report that carries it.
type SpamLabelCall struct {
	Direction Direction
	State     CallState
	// Sending: a send to the assistant is connecting (state ringing, every
	// phone's device assistant, CallView.Assistant not yet set).
	Sending bool
	// EndedAgo is, for an ended call, how long ago it ended.
	EndedAgo time.Duration
	// SpamToAssistant is the effective setting at call arrival. It is
	// false for Favourites and callers with the ring rule, even when
	// receptionist.spam_to_assistant is on.
	SpamToAssistant bool
	// Available is receptionist.available now: the service can run the
	// assistant (it has an OpenAI key).
	Available bool
}

// SpamLabelAction decides what a label does (vectors:
// testdata/spam_label_rules.json):
//
//  1. an outbound call: SpamActionIgnore;
//  2. an ended call: SpamActionLabel when it ended at most SpamLabelLateWindow
//     ago, otherwise SpamActionIgnore;
//  3. an inbound call in state ringing that is not being sent to the
//     assistant already, with SpamToAssistant and Available:
//     SpamActionAssistant;
//  4. any other live call (ringing without the setting or the assistant,
//     a send already connecting, answering, connected, assistant,
//     screening): SpamActionLabel.
//
// A label for a call that already has one changes nothing more: the engine
// keeps SuspectedSpam set and never sends a call to the assistant twice.
func SpamLabelAction(c SpamLabelCall) SpamAction {
	switch {
	case c.Direction != DirectionInbound:
		return SpamActionIgnore
	case c.State == StateEnded:
		if c.EndedAgo <= SpamLabelLateWindow {
			return SpamActionLabel
		}
		return SpamActionIgnore
	case c.State == StateRinging && !c.Sending && c.SpamToAssistant && c.Available:
		return SpamActionAssistant
	}
	return SpamActionLabel
}
