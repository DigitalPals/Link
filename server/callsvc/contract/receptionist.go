package contract

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"
	"unicode"
)

// ---------------------------------------------------------------------------
// The receptionist (the receptionist group of GET/PATCH /v1/settings)
//
// With the receptionist on, an AI assistant answers on its own the inbound
// calls no phone picked up within AnswerAfterS seconds, and, when
// DuringQuietHours, the calls that arrive during quiet hours at once
// instead of sending them to voicemail. It takes a message, or puts the
// caller through to the phones (outside quiet hours). A busy line still
// goes to voicemail. Off by default. The setting is read when a call
// arrives and covers that whole call. Enabled controls only this
// answering on its own: a phone may send a ringing call to the assistant
// whatever it says, while the service can run the assistant
// (ReceptionistView.Available). SpamToAssistant, on by default and
// independent of Enabled and of quiet hours, sends a ringing call that
// Google Phone on the Pixel labelled as spam to the assistant, except
// for Favourites and callers with the ring rule (spam.go).
// The rules of PATCH are those of battery_care: a merge of the fields
// sent, the version check, 409 settings_changed and a notice to the other
// phones (ReceptionistNotice; SpamToAssistant has none). Vectors:
// testdata/receptionist_rules.json. How a call flows through the
// assistant: assistant.go and docs/receptionist.md.

// Receptionist limits: it answers 10 to 20 seconds after the phones start
// ringing, 15 by default. Odido sends an unanswered call to its voicemail
// after about 30 seconds of ringing, so 20 is the latest that leaves time.
const (
	ReceptionistMinAnswerAfterS     = 10
	ReceptionistMaxAnswerAfterS     = 20
	DefaultReceptionistAnswerAfterS = 15
)

// Fields of a 422 in PATCH /v1/settings for the receptionist group.
const (
	ReceptionistField             = "receptionist"
	ReceptionistAnswerAfterSField = "receptionist.answer_after_s"
	ReceptionistVoiceField        = "receptionist.voice"
)

// ReceptionistVoice is a voice the assistant can speak with: its OpenAI
// Realtime voice id, and the words the apps show for it. GET
// /v1/assistant/voices lists them, and GET
// /v1/assistant/voices/{voice_id}/preview plays a fixed Dutch greeting in
// one.
type ReceptionistVoice struct {
	ID          string `json:"id"`
	Label       string `json:"label"`
	Description string `json:"description"`
}

// Cedar is the chosen OpenAI Realtime voice. The store normalizes a
// previously saved, retired voice to this default on load.
const DefaultReceptionistVoice = "cedar"

var ReceptionistVoices = []ReceptionistVoice{
	{ID: DefaultReceptionistVoice, Label: "Cedar", Description: "Dutch"},
}

// ReceptionistVoiceValid reports whether id is one of ReceptionistVoices.
func ReceptionistVoiceValid(id string) bool {
	for _, v := range ReceptionistVoices {
		if v.ID == id {
			return true
		}
	}
	return false
}

// AssistantVoicesResponse is GET /v1/assistant/voices.
type AssistantVoicesResponse struct {
	Voices []ReceptionistVoice `json:"voices"`
}

// Validate checks the list: at least one voice, each with an id, label
// and description, no id twice.
func (r AssistantVoicesResponse) Validate() *FieldError {
	if len(r.Voices) == 0 {
		return fieldErr(ErrInvalidField, "voices")
	}
	seen := map[string]bool{}
	for _, v := range r.Voices {
		if seen[v.ID] || !validVoiceID(v.ID) || !validText(v.Label, 40) || !validText(v.Description, 120) {
			return fieldErr(ErrInvalidField, "voices")
		}
		seen[v.ID] = true
	}
	return nil
}

// validVoiceID: lower-case letters, digits and hyphens, at most 64.
func validVoiceID(id string) bool {
	if id == "" || len(id) > 64 {
		return false
	}
	for _, c := range id {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
			return false
		}
	}
	return true
}

// AssistantVoicePreviewText is what a voice preview says: a fixed Dutch
// greeting with no names. "Goedendag" fits any time of day. The preview
// sends this text, and nothing else, to OpenAI once per voice.
const AssistantVoicePreviewText = "Goedendag, u spreekt met de assistent. Waarmee kan ik u helpen?"

// Receptionist is the stored receptionist group: five fields, none
// read-only. Its view in GET /v1/settings is ReceptionistView.
// SpamToAssistant: a ringing call that Google Phone on the Pixel labelled
// as spam goes to the assistant unless protected (spam.go). This is
// on by default, whatever Enabled says.
type Receptionist struct {
	Enabled          bool   `json:"enabled"`
	AnswerAfterS     int    `json:"answer_after_s"`
	DuringQuietHours bool   `json:"during_quiet_hours"`
	Voice            string `json:"voice"`
	SpamToAssistant  bool   `json:"spam_to_assistant"`
}

// UnmarshalJSON decodes a stored group. A group stored before
// spam_to_assistant existed has no such field: it loads with the default,
// on (DefaultSpamToAssistant), not as off.
func (r *Receptionist) UnmarshalJSON(raw []byte) error {
	type plain Receptionist
	out := plain{SpamToAssistant: DefaultSpamToAssistant}
	if err := json.Unmarshal(raw, &out); err != nil {
		return err
	}
	*r = Receptionist(out)
	return nil
}

// ReceptionistView is the receptionist group of GET /v1/settings: the
// stored group plus the read-only Available, true while the service has a
// OpenAI key loaded, so the assistant can answer. The apps show the
// controls that send a call to the assistant only while it is true.
// Available is not stored and is no setting: a PATCH that sends it is 400
// bad_request (ReceptionistPatch has no such field), and the settings
// version doesn't change with it (it changes only when the service
// restarts). SpamToAssistant is always sent and comes last, after
// Available: an app shows its switch, and sends it in a PATCH, only to a
// server that sends it (an older one refuses the field with 400).
type ReceptionistView struct {
	Enabled          bool   `json:"enabled"`
	AnswerAfterS     int    `json:"answer_after_s"`
	DuringQuietHours bool   `json:"during_quiet_hours"`
	Voice            string `json:"voice"`
	Available        bool   `json:"available"`
	SpamToAssistant  bool   `json:"spam_to_assistant"`
}

// NewReceptionistView is the view of the stored group r.
func NewReceptionistView(r Receptionist, available bool) ReceptionistView {
	return ReceptionistView{Enabled: r.Enabled, AnswerAfterS: r.AnswerAfterS, DuringQuietHours: r.DuringQuietHours,
		Voice: r.Voice, Available: available, SpamToAssistant: r.SpamToAssistant}
}

// Stored returns the stored group the view shows.
func (v ReceptionistView) Stored() Receptionist {
	return Receptionist{Enabled: v.Enabled, AnswerAfterS: v.AnswerAfterS, DuringQuietHours: v.DuringQuietHours, Voice: v.Voice,
		SpamToAssistant: v.SpamToAssistant}
}

// DefaultReceptionist is the group of a server that never stored one: off,
// answering after 15 seconds, answering during quiet hours, in the
// default voice, and suspected spam to the assistant.
func DefaultReceptionist() Receptionist {
	return Receptionist{Enabled: false, AnswerAfterS: DefaultReceptionistAnswerAfterS, DuringQuietHours: true,
		Voice: DefaultReceptionistVoice, SpamToAssistant: DefaultSpamToAssistant}
}

// ReceptionistAnswerAfterValid reports whether s is a delay a phone may
// set: 10 to 20 whole seconds.
func ReceptionistAnswerAfterValid(s int) bool {
	return s >= ReceptionistMinAnswerAfterS && s <= ReceptionistMaxAnswerAfterS
}

// Valid reports whether r is a group MergeReceptionist could have stored.
// The delay and the voice are kept (and checked) while the receptionist is
// off, so turning it on again keeps them.
func (r Receptionist) Valid() bool {
	return ReceptionistAnswerAfterValid(r.AnswerAfterS) && ReceptionistVoiceValid(r.Voice)
}

// ReceptionistPatch is the receptionist object of PATCH /v1/settings:
// only the fields the phone changes. An absent field keeps the stored one.
type ReceptionistPatch struct {
	Enabled          *bool   `json:"enabled,omitempty"`
	AnswerAfterS     *int    `json:"answer_after_s,omitempty"`
	DuringQuietHours *bool   `json:"during_quiet_hours,omitempty"`
	Voice            *string `json:"voice,omitempty"`
	SpamToAssistant  *bool   `json:"spam_to_assistant,omitempty"`
}

// UnmarshalJSON decodes a receptionist patch strictly, as battery_care's:
// an unknown field or a null field is an error (400 bad_request), like a
// string or a fraction. None of the five fields has an "unset", so a null
// could only be a mistake; read as absent it would let a patch of nulls
// pass, or a null beside a real change commit that change alone. A field
// sent twice is refused too: encoding/json would keep the last one.
func (p *ReceptionistPatch) UnmarshalJSON(raw []byte) error {
	fields, err := strictMembers(raw)
	if err != nil {
		return err
	}
	for _, v := range fields {
		if isJSONNull(v) {
			return errNullReceptionistField
		}
	}
	type plain ReceptionistPatch
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var out plain
	if err := dec.Decode(&out); err != nil {
		return err
	}
	*p = ReceptionistPatch(out)
	return nil
}

var errNullReceptionistField = errors.New("receptionist: a field is null")

// strictMembers reads the members of the JSON object raw, keyed by their
// folded name (foldName). A name that comes twice, as encoding/json
// matches names, is an error.
func strictMembers(raw []byte) (map[string]json.RawMessage, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	if tok, err := dec.Token(); err != nil {
		return nil, err
	} else if d, ok := tok.(json.Delim); !ok || d != '{' {
		return nil, errNotAnObject
	}
	out := map[string]json.RawMessage{}
	for dec.More() {
		tok, err := dec.Token()
		if err != nil {
			return nil, err
		}
		name, _ := tok.(string)
		var v json.RawMessage
		if err := dec.Decode(&v); err != nil {
			return nil, err
		}
		key := foldName(name)
		if _, twice := out[key]; twice {
			return nil, errDuplicateMember
		}
		out[key] = v
	}
	if _, err := dec.Token(); err != nil {
		return nil, err
	}
	return out, nil
}

// foldName folds a JSON member name as encoding/json does when it matches
// a field: two names with the same fold name the same field, also "ſ"
// beside "s" or the Kelvin sign beside "k", not only upper and lower case.
func foldName(name string) string {
	return strings.Map(func(r rune) rune { return unicode.ToUpper(unicode.ToLower(r)) }, name)
}

func isJSONNull(v json.RawMessage) bool { return bytes.Equal(bytes.TrimSpace(v), []byte("null")) }

var (
	errNotAnObject     = errors.New("not a JSON object")
	errDuplicateMember = errors.New("a field is sent twice")
)

// MergeReceptionist merges a PATCH's receptionist into the stored group
// and checks the result. The checks, in this order, each invalid_field
// (422):
//
//  1. no receptionist, or one without any field: "receptionist";
//  2. an answer_after_s that isn't 10 to 20: "receptionist.answer_after_s";
//  3. a voice that isn't one of ReceptionistVoices: "receptionist.voice".
//
// A present field replaces the stored one; an absent one is kept. A wrong
// JSON type (a string, a fraction, null) is a 400 bad_request from the
// strict decode, before this.
func MergeReceptionist(stored Receptionist, patch *ReceptionistPatch) (Receptionist, *FieldError) {
	if patch == nil || (patch.Enabled == nil && patch.AnswerAfterS == nil && patch.DuringQuietHours == nil && patch.Voice == nil &&
		patch.SpamToAssistant == nil) {
		return Receptionist{}, fieldErr(ErrInvalidField, ReceptionistField)
	}
	merged := stored
	if patch.Enabled != nil {
		merged.Enabled = *patch.Enabled
	}
	if patch.AnswerAfterS != nil {
		if !ReceptionistAnswerAfterValid(*patch.AnswerAfterS) {
			return Receptionist{}, fieldErr(ErrInvalidField, ReceptionistAnswerAfterSField)
		}
		merged.AnswerAfterS = *patch.AnswerAfterS
	}
	if patch.Voice != nil {
		if !ReceptionistVoiceValid(*patch.Voice) {
			return Receptionist{}, fieldErr(ErrInvalidField, ReceptionistVoiceField)
		}
		merged.Voice = *patch.Voice
	}
	if patch.DuringQuietHours != nil {
		merged.DuringQuietHours = *patch.DuringQuietHours
	}
	if patch.SpamToAssistant != nil {
		merged.SpamToAssistant = *patch.SpamToAssistant
	}
	return merged, nil
}

// ReceptionistNotice is the server_change the other phones are told about
// when the stored group changes from before to after, or "" for none:
// turned on gives receptionist_on, turned off receptionist_off, a new
// delay, quiet-hours choice or voice while it stays on receptionist_on;
// anything else (no change, a new value while off, or only
// spam_to_assistant) gives none. spam_to_assistant has no notice: either
// way the owner still learns of every call the Pixel labels (it rings, or the
// assistant answers and every phone gets assistant.answered).
func ReceptionistNotice(before, after Receptionist) ServerChange {
	switch {
	case before.Enabled != after.Enabled && after.Enabled:
		return ServerChangeReceptionistOn
	case before.Enabled != after.Enabled:
		return ServerChangeReceptionistOff
	case after.Enabled && (before.AnswerAfterS != after.AnswerAfterS || before.DuringQuietHours != after.DuringQuietHours ||
		before.Voice != after.Voice):
		return ServerChangeReceptionistOn
	}
	return ""
}

// PathAdminReceptionistSelfTest (POST, on the admin socket only) runs the
// receptionist's live self-test: the body is the caller recording as raw
// 16 kHz 16-bit mono samples (application/octet-stream, at most
// MaxSelfTestCallerBytes); the answer is the engine's report. It is used by
// `link-callsvc receptionist selftest`. Go-only: not in AdminPaths or
// OpenAPI.
const PathAdminReceptionistSelfTest = "/admin/v1/receptionist/selftest"

// MaxSelfTestCallerBytes is 60 s of 16 kHz 16-bit mono audio.
const MaxSelfTestCallerBytes = 60 * 16000 * 2
