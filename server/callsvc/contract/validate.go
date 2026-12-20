package contract

import (
	"unicode"
	"unicode/utf8"
)

// FieldError is a request validation failure: the error code to return and
// the field it concerns.
type FieldError struct {
	Code  ErrorCode
	Field string
}

func (e *FieldError) Error() string { return string(e.Code) + ": " + e.Field }

func fieldErr(code ErrorCode, field string) *FieldError { return &FieldError{Code: code, Field: field} }

// validText accepts 1..max runes of printable text without control
// characters (no newlines: these values reach logs and Asterisk config).
func validText(s string, max int) bool {
	if s == "" || !utf8.ValidString(s) || utf8.RuneCountInString(s) > max {
		return false
	}
	for _, r := range s {
		if unicode.IsControl(r) || r == unicode.ReplacementChar {
			return false
		}
	}
	return true
}

// Validate checks an enrollment request. It does not check the code against
// the store; a malformed code is reported as enrollment_code_invalid like an
// unknown one, so the answer never helps guessing.
func (r EnrollRequest) Validate() *FieldError {
	if _, ok := NormalizeEnrollmentCode(r.Code); !ok {
		return fieldErr(ErrEnrollmentCodeInvalid, "code")
	}
	return r.validateDevice()
}

func (r EnrollRequest) validateDevice() *FieldError {
	if !containsValue(AllPlatforms, r.Platform) {
		return fieldErr(ErrInvalidField, "platform")
	}
	if !validText(r.DeviceName, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "device_name")
	}
	if !validText(r.AppVersion, MaxAppVersionLength) {
		return fieldErr(ErrInvalidField, "app_version")
	}
	if r.Push != nil {
		if fe := r.Push.Validate(r.Platform); fe != nil {
			fe.Field = "push." + fe.Field
			return fe
		}
	}
	return nil
}

// Validate checks a push registration for a device of platform p.
func (r PushRegistration) Validate(p Platform) *FieldError {
	if !containsValue(AllPushProviders, r.Provider) {
		return fieldErr(ErrInvalidField, "provider")
	}
	if r.Provider != ProviderFor(p) {
		return fieldErr(ErrInvalidPushProvider, "provider")
	}
	if r.Token == "" || len(r.Token) > MaxPushTokenLength {
		return fieldErr(ErrInvalidField, "token")
	}
	for i := 0; i < len(r.Token); i++ {
		c := r.Token[i]
		if c <= ' ' || c >= 0x7f {
			return fieldErr(ErrInvalidField, "token")
		}
	}
	switch r.Provider {
	case PushAPNsVoIP:
		if !containsValue(AllAPNsEnvironments, r.Environment) {
			return fieldErr(ErrInvalidField, "environment")
		}
		if !validAPNsToken(r.Token) {
			return fieldErr(ErrInvalidField, "token")
		}
		if r.AlertToken != "" && !validAPNsToken(r.AlertToken) {
			return fieldErr(ErrInvalidField, "alert_token")
		}
	case PushFCM:
		if r.Environment != "" {
			return fieldErr(ErrInvalidField, "environment")
		}
		if r.AlertToken != "" {
			return fieldErr(ErrInvalidField, "alert_token")
		}
	}
	if r.AppVersion != "" && !validText(r.AppVersion, MaxAppVersionLength) {
		return fieldErr(ErrInvalidField, "app_version")
	}
	return nil
}

// validAPNsToken: APNs device tokens are hex (32 bytes today; allow growth).
func validAPNsToken(t string) bool {
	if len(t)%2 != 0 || len(t) < 64 || len(t) > 200 {
		return false
	}
	for i := 0; i < len(t); i++ {
		c := t[i]
		if !isLowerHex(c) && !(c >= 'A' && c <= 'F') {
			return false
		}
	}
	return true
}

// Validate checks a rotate request.
func (r RotateRequest) Validate() *FieldError {
	if !r.APIToken && !r.SIPPassword && !r.PushKey {
		return fieldErr(ErrInvalidField, "api_token")
	}
	return nil
}

// Validate checks a place-call request and returns the canonical number.
func (r PlaceCallRequest) Validate() (e164 string, fe *FieldError) {
	n, refusal := NormalizeOutbound(r.To)
	if refusal != "" {
		return "", fieldErr(refusal, "to")
	}
	return n, nil
}

// ValidIdempotencyKey reports whether k is an acceptable Idempotency-Key: a
// lowercase canonical UUID (any version; apps use random v4).
func ValidIdempotencyKey(k string) bool {
	if len(k) != 36 {
		return false
	}
	for i := 0; i < len(k); i++ {
		c := k[i]
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return false
			}
		default:
			if !isLowerHex(c) {
				return false
			}
		}
	}
	return true
}

// Validate checks an admin enrollment-code request.
func (r CreateEnrollmentCodeRequest) Validate() *FieldError {
	if !validText(r.DeviceName, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "device_name")
	}
	if r.TTLSeconds < 0 || r.TTLSeconds > int(MaxEnrollmentCodeTTL.Seconds()) {
		return fieldErr(ErrInvalidField, "ttl_s")
	}
	return nil
}

// Validate checks an admin device update.
func (r AdminUpdateDeviceRequest) Validate() *FieldError {
	if r.Enabled == nil && r.Name == nil {
		return fieldErr(ErrInvalidField, "enabled")
	}
	if r.Name != nil && !validText(*r.Name, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "name")
	}
	return nil
}

// Validate checks a CallView's internal consistency. The service checks
// every view it emits in tests; apps may use it on what they receive.
func (v CallView) Validate() *FieldError {
	if !v.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if v.Version < 1 {
		return fieldErr(ErrInvalidField, "version")
	}
	if !containsValue(AllDirections, v.Direction) {
		return fieldErr(ErrInvalidField, "direction")
	}
	if !containsValue(AllCallStates, v.State) {
		return fieldErr(ErrInvalidField, "state")
	}
	if v.Direction == DirectionInbound && (v.State == StatePending || v.State == StateDialing) ||
		v.Direction == DirectionOutbound && (v.State == StateRinging || v.State == StateAnswering ||
			v.State == StateAssistant || v.State == StateScreening) {
		return fieldErr(ErrInvalidField, "state")
	}
	if (v.State == StateEnded) != (v.EndReason != "") || (v.EndReason != "" && !containsValue(AllEndReasons, v.EndReason)) {
		return fieldErr(ErrInvalidField, "end_reason")
	}
	if (v.State == StateEnded) != (v.EndedAt != nil) {
		return fieldErr(ErrInvalidField, "ended_at")
	}
	if !containsValue(AllDeviceCallStates, v.Device) {
		return fieldErr(ErrInvalidField, "device")
	}
	if (v.Direction == DirectionOutbound) != (v.Device == DeviceOriginator) {
		return fieldErr(ErrInvalidField, "device")
	}
	if v.Device == DeviceRinging && !v.State.Ringing() {
		return fieldErr(ErrInvalidField, "device")
	}
	// The assistant has the call from the moment a phone sends it there,
	// while it connects (still ringing, CallView.Assistant not yet set);
	// in any other state the assistant has answered.
	if v.Device == DeviceAssistant && v.Assistant == nil && v.State != StateRinging {
		return fieldErr(ErrInvalidField, "device")
	}
	if v.Device == DeviceAnsweredElsewhere && v.OwnerDeviceID == "" {
		return fieldErr(ErrInvalidField, "owner_device_id")
	}
	needsOwner := v.Direction == DirectionOutbound || v.State == StateAnswering || v.State == StateConnected
	if v.AudioPending && (!needsOwner || v.State == StateEnded || (v.Device != DeviceAnswered && v.Device != DeviceOriginator)) {
		return fieldErr(ErrInvalidField, "audio_pending")
	}
	if needsOwner && v.OwnerDeviceID == "" {
		return fieldErr(ErrInvalidField, "owner_device_id")
	}
	if v.Device == DeviceAnswered && (v.Direction != DirectionInbound || v.State == StateRinging || v.OwnerDeviceID == "") {
		return fieldErr(ErrInvalidField, "device")
	}
	if (v.State == StateRinging || v.State == StateAssistant || v.State == StateScreening) && v.OwnerDeviceID != "" {
		return fieldErr(ErrInvalidField, "owner_device_id")
	}
	if v.OwnerDeviceID != "" && !v.OwnerDeviceID.Valid() {
		return fieldErr(ErrInvalidField, "owner_device_id")
	}
	if (v.Direction == DirectionInbound && v.State.Ringing()) != (v.RingExpiresAt != nil) {
		return fieldErr(ErrInvalidField, "ring_expires_at")
	}
	if fe := v.validateRing(); fe != nil {
		return fe
	}
	if fe := v.validateAssistant(); fe != nil {
		return fe
	}
	if !containsValue(AllPresentations, v.Remote.Presentation) {
		return fieldErr(ErrInvalidField, "remote.presentation")
	}
	if (v.Remote.Presentation == PresentationAllowed) != (v.Remote.Number != "") {
		return fieldErr(ErrInvalidField, "remote.number")
	}
	// Only an inbound call through the Pixel can carry Google Phone's label.
	if v.SuspectedSpam && v.Direction != DirectionInbound {
		return fieldErr(ErrInvalidField, "suspected_spam")
	}
	return nil
}

// validateRing checks CallView.Ring (ring.go): never on an outbound call
// or below 0; when present, FirstRing while ringing (a call only rings in
// state ringing on its first ring) and a later ring while screening (the
// assistant put it through). Absent is what a server before rings sends.
func (v CallView) validateRing() *FieldError {
	switch {
	case v.Ring == 0:
		return nil
	case v.Ring < 0 || v.Direction != DirectionInbound:
		return fieldErr(ErrInvalidField, RingField)
	case v.State == StateRinging && v.Ring != FirstRing:
		return fieldErr(ErrInvalidField, RingField)
	case v.State == StateScreening && v.Ring <= FirstRing:
		return fieldErr(ErrInvalidField, RingField)
	}
	return nil
}

// validateAssistant checks CallView.Assistant: set for an inbound call in
// state assistant or screening, and for one that ended there (end reason
// assistant or assistant_failed, except assistant_failed before the
// assistant answered: assistantFailedEarly); never on a call still
// ringing or on an outbound one; a screening while screening; times in
// order.
func (v CallView) validateAssistant() *FieldError {
	a := v.Assistant
	needs := v.State == StateAssistant || v.State == StateScreening || v.EndReason == EndAssistant ||
		(v.EndReason == EndAssistantFailed && !v.assistantFailedEarly())
	switch {
	case needs && a == nil:
		return fieldErr(ErrInvalidField, "assistant")
	case a == nil:
		return nil
	case v.Direction != DirectionInbound || v.State == StateRinging:
		return fieldErr(ErrInvalidField, "assistant")
	case a.AnsweredAt.Before(v.CreatedAt) || (v.AnsweredAt != nil && v.AnsweredAt.Before(a.AnsweredAt)):
		return fieldErr(ErrInvalidField, "assistant.answered_at")
	case v.State == StateScreening && a.Screening == nil:
		return fieldErr(ErrInvalidField, "assistant.screening")
	}
	if a.Screening != nil {
		if fe := a.Screening.Validate(); fe != nil {
			return fieldErr(ErrInvalidField, "assistant.screening."+fe.Field)
		}
	}
	return nil
}

// assistantFailedEarly reports whether v is the view of a call that ended
// assistant_failed before the assistant answered (EndAssistantFailed,
// from ringing): no assistant part, never connected, no owner, and this
// phone cleared (it was sent to the assistant, or rang) or declined (it
// declined before the send). Any other assistant_failed view is of a
// call the assistant answered, and needs its part.
func (v CallView) assistantFailedEarly() bool {
	return v.EndReason == EndAssistantFailed && v.Assistant == nil && v.AnsweredAt == nil && v.OwnerDeviceID == "" &&
		(v.Device == DeviceCleared || v.Device == DeviceDeclined)
}

// Validate checks a HistoryEntry's internal consistency, including that its
// outcome is the one HistoryOutcomeFor gives.
func (h HistoryEntry) Validate() *FieldError {
	if !h.CallID.Valid() {
		return fieldErr(ErrInvalidField, "call_id")
	}
	if !containsValue(AllDirections, h.Direction) {
		return fieldErr(ErrInvalidField, "direction")
	}
	if !containsValue(AllEndReasons, h.EndReason) {
		return fieldErr(ErrInvalidField, "end_reason")
	}
	if h.Outcome != HistoryOutcomeFor(h.Direction, h.EndReason, h.AnsweredAt != nil, h.Assistant != nil) {
		return fieldErr(ErrInvalidField, "outcome")
	}
	if h.Device != "" {
		// An ended call never leaves a device ringing, only outbound calls
		// have an originator, and only a call the assistant answered has a
		// device that left it to the assistant.
		if !containsValue(AllDeviceCallStates, h.Device) || h.Device == DeviceRinging ||
			(h.Direction == DirectionOutbound) != (h.Device == DeviceOriginator) ||
			(h.Device == DeviceAssistant && h.Assistant == nil) {
			return fieldErr(ErrInvalidField, "device")
		}
	}
	if h.HandledBy != nil {
		if !h.HandledBy.DeviceID.Valid() {
			return fieldErr(ErrInvalidField, "handled_by.device_id")
		}
		if !validText(h.HandledBy.Name, MaxDeviceNameLength) {
			return fieldErr(ErrInvalidField, "handled_by.name")
		}
	}
	connected := h.AnsweredAt != nil
	if h.HandledBy == nil && (h.Direction == DirectionOutbound || connected ||
		h.Device == DeviceAnswered || h.Device == DeviceAnsweredElsewhere) {
		return fieldErr(ErrInvalidField, "handled_by")
	}
	if !containsValue(AllPresentations, h.Remote.Presentation) {
		return fieldErr(ErrInvalidField, "remote.presentation")
	}
	if (h.Remote.Presentation == PresentationAllowed) != (h.Remote.Number != "") {
		return fieldErr(ErrInvalidField, "remote.number")
	}
	if h.StartedAt.IsZero() {
		return fieldErr(ErrInvalidField, "started_at")
	}
	if connected && h.AnsweredAt.Before(h.StartedAt) {
		return fieldErr(ErrInvalidField, "answered_at")
	}
	if h.EndedAt.Before(h.StartedAt) || (connected && h.EndedAt.Before(*h.AnsweredAt)) {
		return fieldErr(ErrInvalidField, "ended_at")
	}
	if h.Transcript != "" && (!containsValue(AllTranscriptStates, h.Transcript) || (!connected && h.Assistant == nil)) {
		return fieldErr(ErrInvalidField, "transcript")
	}
	if h.Summary != "" && (h.Transcript != TranscriptReady || !validText(h.Summary, MaxHistorySummaryRunes)) {
		return fieldErr(ErrInvalidField, "summary")
	}
	if h.SuspectedSpam && h.Direction != DirectionInbound {
		return fieldErr(ErrInvalidField, "suspected_spam")
	}
	return h.validateAssistant()
}

// validateAssistant checks HistoryEntry.Assistant: only on an inbound
// call, always on one that ended with the assistant (except
// assistant_failed before it answered: assistantFailedEarly); answered
// between the start and the end, and before any phone connected;
// put_through exactly when a phone connected; a valid message exactly for
// the outcome message.
func (h HistoryEntry) validateAssistant() *FieldError {
	a := h.Assistant
	if a == nil {
		if h.EndReason == EndAssistant || (h.EndReason == EndAssistantFailed && !h.assistantFailedEarly()) {
			return fieldErr(ErrInvalidField, "assistant")
		}
		return nil
	}
	if h.Direction != DirectionInbound {
		return fieldErr(ErrInvalidField, "assistant")
	}
	if a.AnsweredAt.Before(h.StartedAt) || h.EndedAt.Before(a.AnsweredAt) || (h.AnsweredAt != nil && h.AnsweredAt.Before(a.AnsweredAt)) {
		return fieldErr(ErrInvalidField, "assistant.answered_at")
	}
	if !containsValue(AllAssistantOutcomes, a.Outcome) || (a.Outcome == AssistantPutThrough) != (h.AnsweredAt != nil) {
		return fieldErr(ErrInvalidField, "assistant.outcome")
	}
	if (a.Outcome == AssistantMessageTaken) != (a.Message != nil) {
		return fieldErr(ErrInvalidField, "assistant.message")
	}
	if a.Message != nil {
		if fe := a.Message.Validate(); fe != nil {
			return fieldErr(ErrInvalidField, "assistant.message."+fe.Field)
		}
	}
	return nil
}

// assistantFailedEarly reports whether h is the entry of an inbound call
// that ended assistant_failed before the assistant answered
// (EndAssistantFailed, from ringing): no assistant part, never connected,
// handled by no phone, and this phone not involved, cleared or declined.
// Its outcome is missed (HistoryOutcomeFor) and it has no transcript
// (Validate's transcript rule). Any other assistant_failed entry is of a
// call the assistant answered, and needs its part.
func (h HistoryEntry) assistantFailedEarly() bool {
	return h.EndReason == EndAssistantFailed && h.Direction == DirectionInbound && h.Assistant == nil && h.AnsweredAt == nil &&
		h.HandledBy == nil && (h.Device == "" || h.Device == DeviceCleared || h.Device == DeviceDeclined)
}
