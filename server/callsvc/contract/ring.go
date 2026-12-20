package contract

import (
	"bytes"
	"encoding/json"
)

// Rings: which ring of a call an answer, a decline or a send to the
// assistant is for (call-service-api.md 4.2, "Rings").
//
// One inbound call can ring the phones more than once: the first ring
// when it arrives, and a later ring when the assistant puts the caller
// through (state screening, assistant.go). A request meant for one ring
// can reach the service during the next one: a slow network, or a retry.
// A late decline from the first ring must not decline the put-through,
// and a late answer must not answer it. The ring number tells them apart.
//
//   - CallView.Ring and the ring of the call.incoming push: FirstRing when
//     the call arrives, one more each time the assistant puts it through.
//     The assistant puts a call through at most once, so it is 1 or 2
//     today; apps must not count on that. After a ring ends it stays at
//     that ring's number. Inbound calls only. Absent on outbound calls and
//     from servers before rings.
//   - The call.ended push (Android) carries the ring it ends. A late
//     call.ended of an earlier ring, such as the first ring's when the
//     assistant answered, can arrive after the put-through started: the
//     app ignores a call.ended for an older ring than the one it shows.
//     Without a ring (a server before rings) it goes by screened, as
//     before.
//   - An app sends the ring it acted on in the body of answer, decline and
//     assistant (RingRequest, AssistantRequest.Ring): the ring of the
//     ring the person saw when they tapped, never a newer one.
//   - Below 1 is invalid_field "ring", found with the rest of the body
//     before the call is looked up. Then, after not_found and before
//     anything else: absent or null is no check, as before rings; not the
//     call's ring now (RingStale) is invalid_call_state, and nothing
//     changes. A member name sent twice, also in another case ("Ring"),
//     is bad_request (RingRequest.UnmarshalJSON).
//   - An app sends a ring only when the service gave it one for that
//     call, in the push or the call view. A service from before rings
//     never sends one, and a restart ends every ringing call, so an app
//     never sends a ring to a service that would refuse the field.

// FirstRing is the ring of an inbound call when it arrives.
const FirstRing = 1

// RingField is the field name of invalid_field for a bad ring.
const RingField = "ring"

// RingRequest is the optional body of POST /v1/calls/{call_id}/answer and
// POST /v1/calls/{call_id}/decline: the ring the phone answers or
// declines. No body and {} stay valid and mean no ring.
type RingRequest struct {
	Ring *int `json:"ring,omitempty"`
}

// UnmarshalJSON decodes the body strictly: encoding/json matches member
// names without regard to case, so {"ring":1,"Ring":null} would otherwise
// let the second name erase the ring and skip its check. A name sent twice
// that way is an error (400), as for the receptionist's PATCH.
func (r *RingRequest) UnmarshalJSON(raw []byte) error {
	type plain RingRequest
	var out plain
	if err := decodeOnceEach(raw, &out); err != nil {
		return err
	}
	*r = RingRequest(out)
	return nil
}

// decodeOnceEach decodes the JSON object raw into dst, with unknown
// fields refused and every member name, as encoding/json matches names,
// at most once (strictMembers).
func decodeOnceEach(raw []byte, dst any) error {
	if _, err := strictMembers(raw); err != nil {
		return err
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	return dec.Decode(dst)
}

// Validate checks the ring: absent, or at least FirstRing.
func (r RingRequest) Validate() *FieldError { return validateRing(r.Ring) }

// SentRing is the ring the request names, 0 for none (absent or null).
func (r RingRequest) SentRing() int { return sentRing(r.Ring) }

// RingStale reports whether a request that names ring sent (0 for none)
// was meant for another ring than the call's ring now: then the service
// refuses it with invalid_call_state and changes nothing.
func RingStale(current, sent int) bool { return sent != 0 && sent != current }

func validateRing(p *int) *FieldError {
	if p != nil && *p < FirstRing {
		return fieldErr(ErrInvalidField, RingField)
	}
	return nil
}

func sentRing(p *int) int {
	if p == nil {
		return 0
	}
	return *p
}
