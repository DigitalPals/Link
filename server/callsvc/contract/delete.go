package contract

import "strings"

// ---------------------------------------------------------------------------
// Deleting recent calls and messages
// (POST /v1/history/delete, POST /v1/sms/delete)
//
// The call history and the SMS inbox are shared by every enabled device, so
// a delete is made on the server and holds for every phone: the entries are
// gone from GET /v1/history and GET /v1/sms/messages, every open event
// stream gets EventDeleted with the removed ids, and the server keeps what
// it needs so they do not come back (a history entry is not re-created from
// its call record at start; a deleted message is not re-imported by the next
// Gateway sync).
//
// Both calls answer 204 No Content. Ids that do not exist (already deleted,
// expired, never there) are ignored, so a retry is harmless; a request that
// removes nothing sends no event. Any enabled device may delete: one person,
// two phones.

// Delete limits.
const (
	// MaxHistoryDeleteIDs is the most call ids one history delete may name.
	MaxHistoryDeleteIDs = 200
	// MaxSMSDeleteIDs is the most message ids one SMS delete may name.
	MaxSMSDeleteIDs = 500
	// MaxDeleteRequestBodyBytes caps the body of the two delete calls. It
	// is larger than MaxRequestBodyBytes because 500 message ids take about
	// 20 KiB.
	MaxDeleteRequestBodyBytes = 32 << 10
)

// Fields named by a 422 invalid_field of the delete calls.
const (
	HistoryDeleteField   = "call_ids"
	SMSDeleteIDsField    = "message_ids"
	SMSDeletePeerField   = "peer"
	maxSMSDeletePeerSize = 64 // as SMSMessage.Peer
)

// HistoryDeleteRequest is POST /v1/history/delete: the call ids of the
// entries to delete (a folded Recents row sends every call it folds).
type HistoryDeleteRequest struct {
	CallIDs []CallID `json:"call_ids"`
}

// Validate checks the request and returns its ids without duplicates, in
// their first order. A missing, null or empty list, more than
// MaxHistoryDeleteIDs ids (duplicates counted) or an id that is not a
// lowercase UUID is invalid_field with field "call_ids".
func (r HistoryDeleteRequest) Validate() ([]CallID, *FieldError) {
	if len(r.CallIDs) == 0 || len(r.CallIDs) > MaxHistoryDeleteIDs {
		return nil, fieldErr(ErrInvalidField, HistoryDeleteField)
	}
	out := make([]CallID, 0, len(r.CallIDs))
	seen := make(map[CallID]bool, len(r.CallIDs))
	for _, id := range r.CallIDs {
		if !id.Valid() {
			return nil, fieldErr(ErrInvalidField, HistoryDeleteField)
		}
		if !seen[id] {
			seen[id] = true
			out = append(out, id)
		}
	}
	return out, nil
}

// SMSDeleteRequest is POST /v1/sms/delete. Exactly one of the two is set:
// MessageIDs deletes those messages; Peer deletes the whole conversation,
// every message whose peer equals it (as the SMS views show it), also those
// on pages the phone has not loaded. The peer travels in the body, never in
// a URL, so a number cannot end up in a path or an access log.
type SMSDeleteRequest struct {
	MessageIDs []MessageID `json:"message_ids,omitempty"`
	Peer       *string     `json:"peer,omitempty"`
}

// Validate checks the request. It returns the message ids without
// duplicates (in their first order) or the peer:
//
//   - both or neither of message_ids and peer: invalid_field, field
//     "message_ids";
//   - message_ids empty, longer than MaxSMSDeleteIDs (duplicates counted)
//     or holding an id that is not a lowercase UUID: invalid_field, field
//     "message_ids";
//   - peer blank or longer than 64 bytes: invalid_field, field "peer".
func (r SMSDeleteRequest) Validate() (ids []MessageID, peer string, fe *FieldError) {
	if (r.MessageIDs == nil) == (r.Peer == nil) {
		return nil, "", fieldErr(ErrInvalidField, SMSDeleteIDsField)
	}
	if r.Peer != nil {
		p := strings.TrimSpace(*r.Peer)
		if p == "" || len(p) > maxSMSDeletePeerSize {
			return nil, "", fieldErr(ErrInvalidField, SMSDeletePeerField)
		}
		return nil, p, nil
	}
	if len(r.MessageIDs) == 0 || len(r.MessageIDs) > MaxSMSDeleteIDs {
		return nil, "", fieldErr(ErrInvalidField, SMSDeleteIDsField)
	}
	out := make([]MessageID, 0, len(r.MessageIDs))
	seen := make(map[MessageID]bool, len(r.MessageIDs))
	for _, id := range r.MessageIDs {
		if !id.Valid() {
			return nil, "", fieldErr(ErrInvalidField, SMSDeleteIDsField)
		}
		if !seen[id] {
			seen[id] = true
			out = append(out, id)
		}
	}
	return out, "", nil
}

// DeletedKind says what a deleted event removed.
type DeletedKind string

const (
	// DeletedHistory: entries of the call history; the ids are call ids.
	DeletedHistory DeletedKind = "history"
	// DeletedSMS: SMS messages; the ids are message ids.
	DeletedSMS DeletedKind = "sms"
)

// AllDeletedKinds lists every DeletedKind.
var AllDeletedKinds = []DeletedKind{DeletedHistory, DeletedSMS}

// DeletedEvent is the data of EventDeleted, sent to every open event stream
// (every enabled device, the one that deleted too) after a delete removed
// something. IDs are the removed call ids (kind history) or message ids
// (kind sms); the phone drops them from what it shows and holds.
type DeletedEvent struct {
	Kind DeletedKind `json:"kind"`
	IDs  []string    `json:"ids"`
}
