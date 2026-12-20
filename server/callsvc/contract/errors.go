package contract

import "net/http"

// ErrorCode is the stable, machine-readable reason in every error response.
// Apps switch on the code, never on the message.
type ErrorCode string

const (
	ErrBadRequest              ErrorCode = "bad_request"             // malformed JSON, unknown field, wrong type
	ErrPayloadTooLarge         ErrorCode = "payload_too_large"       // body over MaxRequestBodyBytes
	ErrUnauthorized            ErrorCode = "unauthorized"            // missing, malformed, unknown or revoked token
	ErrDeviceDisabled          ErrorCode = "device_disabled"         // enrolled but disabled by the admin
	ErrForbidden               ErrorCode = "forbidden"               // source address not on LAN/Tailscale/loopback
	ErrNotFound                ErrorCode = "not_found"               // unknown path, or a call this device may not see
	ErrMethodNotAllowed        ErrorCode = "method_not_allowed"      // known path, wrong method
	ErrEnrollmentCodeInvalid   ErrorCode = "enrollment_code_invalid" // unknown, used, expired or revoked code (never says which)
	ErrInvalidField            ErrorCode = "invalid_field"           // a field fails validation; Field names it
	ErrInvalidPushProvider     ErrorCode = "invalid_push_provider"   // provider does not match the device platform
	ErrIdempotencyKeyRequired  ErrorCode = "idempotency_key_required"
	ErrIdempotencyKeyReused    ErrorCode = "idempotency_key_reused" // same key, different request body
	ErrCallEnded               ErrorCode = "call_ended"
	ErrAnsweredElsewhere       ErrorCode = "call_answered_elsewhere"
	ErrCallDeclined            ErrorCode = "call_declined"      // this device already declined
	ErrInvalidCallState        ErrorCode = "invalid_call_state" // action not possible in the call's state
	ErrLineBusy                ErrorCode = "line_busy"          // another call is active
	ErrNumberInvalid           ErrorCode = "number_invalid"
	ErrNumberEmergency         ErrorCode = "number_emergency_blocked"
	ErrNumberPremium           ErrorCode = "number_premium_blocked"
	ErrNumberInternational     ErrorCode = "number_international_blocked"
	ErrNumberNotAllowed        ErrorCode = "number_not_allowed" // short codes, keypad codes, other domestic ranges
	ErrRateLimited             ErrorCode = "rate_limited"
	ErrDeviceLimit             ErrorCode = "device_limit_reached"
	ErrSMSBodyEmpty            ErrorCode = "sms_body_empty"
	ErrSMSBodyTooLong          ErrorCode = "sms_body_too_long"
	ErrSMSBodyUnsupportedChars ErrorCode = "sms_body_unsupported_chars"
	ErrSMSReconcileRequired    ErrorCode = "sms_reconcile_required"
	ErrSMSSendUnknown          ErrorCode = "sms_send_unknown"
	ErrSMSAlreadySent          ErrorCode = "sms_already_sent"
	ErrSMSInvalidState         ErrorCode = "sms_invalid_state"
	ErrSMSUnavailable          ErrorCode = "sms_unavailable"
	ErrSMSUnsupported          ErrorCode = "sms_unsupported"
	ErrFavouritesChanged       ErrorCode = "favourites_changed" // PUT /v1/favourites with a version that is not the stored one
	ErrVocabularyChanged       ErrorCode = "vocabulary_changed"
	ErrTranscriptChanged       ErrorCode = "transcript_changed"
	ErrSettingsChanged         ErrorCode = "settings_changed"      // PATCH /v1/settings with a version that is not the stored one
	ErrServiceUnavailable      ErrorCode = "service_unavailable"   // ARI not connected, state not writable
	ErrGatewayUnavailable      ErrorCode = "gateway_unavailable"   // Link runs no Gateway listener, or could not save the change
	ErrGatewayLANOnly          ErrorCode = "gateway_lan_only"      // an invitation or confirmation from outside the home LAN, Tailscale included
	ErrGatewayPaired           ErrorCode = "gateway_paired"        // an invitation while a Gateway is paired: remove it first
	ErrGatewayNotPaired        ErrorCode = "gateway_not_paired"    // a switch change without a usable pairing
	ErrGatewayNotClaimed       ErrorCode = "gateway_not_claimed"   // a confirmation with no claim waiting, or for another claim's code
	ErrDeviceSelf              ErrorCode = "device_self"           // disabling or removing the phone that asks: use another phone or the admin socket
	ErrHomeLANOnly             ErrorCode = "home_lan_only"         // an enrollment code from outside the home LAN, or while Link's not-home list isn't set
	ErrAssistantUnavailable    ErrorCode = "assistant_unavailable" // the assistant can't answer (no working OpenAI key): decline instead
	ErrTranscribeLocked        ErrorCode = "transcribe_locked"     // a connected call that is recorded can't stop being recorded
	ErrCallsActive             ErrorCode = "calls_active"          // a restart while a call is active
	ErrRestartTooSoon          ErrorCode = "restart_too_soon"      // a restart within a minute of the last one
	ErrInternal                ErrorCode = "internal"

	// WhatsApp (whatsapp.go). None says anything about a chat or a number.
	ErrWhatsAppUnavailable    ErrorCode = "whatsapp_unavailable"     // link-whatsapp can't be reached, or can't do it now: nothing was done, except perhaps for a send (look it up)
	ErrWhatsAppNotLinked      ErrorCode = "whatsapp_not_linked"      // no WhatsApp account is linked
	ErrWhatsAppAlreadyLinked  ErrorCode = "whatsapp_already_linked"  // a QR code while an account is linked: unlink first
	ErrWhatsAppPaused         ErrorCode = "whatsapp_paused"          // Link's WhatsApp is paused: nothing was sent or marked
	ErrWhatsAppCannotSend     ErrorCode = "whatsapp_cannot_send"     // the chat takes no text from Link (a group the owner left or may not post in)
	ErrWhatsAppNotOnWhatsApp  ErrorCode = "whatsapp_not_on_whatsapp" // the number has no WhatsApp account
	ErrWhatsAppSendAbandoned  ErrorCode = "whatsapp_send_abandoned"  // the key was looked up before its send arrived: nothing was sent; send again with a new key
	ErrWhatsAppResyncRequired ErrorCode = "whatsapp_resync_required" // a changes cursor of another store or too old: read the chats again
)

// AllErrorCodes lists every ErrorCode.
var AllErrorCodes = []ErrorCode{
	ErrBadRequest, ErrPayloadTooLarge, ErrUnauthorized, ErrDeviceDisabled, ErrForbidden, ErrNotFound,
	ErrMethodNotAllowed, ErrEnrollmentCodeInvalid, ErrInvalidField, ErrInvalidPushProvider,
	ErrIdempotencyKeyRequired, ErrIdempotencyKeyReused, ErrCallEnded, ErrAnsweredElsewhere, ErrCallDeclined,
	ErrInvalidCallState, ErrLineBusy, ErrNumberInvalid, ErrNumberEmergency, ErrNumberPremium,
	ErrNumberInternational, ErrNumberNotAllowed, ErrRateLimited, ErrDeviceLimit,
	ErrSMSBodyEmpty, ErrSMSBodyTooLong, ErrSMSBodyUnsupportedChars,
	ErrSMSReconcileRequired, ErrSMSAlreadySent, ErrSMSSendUnknown, ErrSMSInvalidState, ErrSMSUnavailable, ErrSMSUnsupported,
	ErrFavouritesChanged, ErrSettingsChanged, ErrVocabularyChanged, ErrTranscriptChanged, ErrServiceUnavailable, ErrInternal,
	ErrGatewayUnavailable, ErrGatewayLANOnly, ErrGatewayPaired, ErrGatewayNotPaired, ErrGatewayNotClaimed,
	ErrDeviceSelf, ErrHomeLANOnly, ErrAssistantUnavailable, ErrTranscribeLocked,
	ErrCallsActive, ErrRestartTooSoon,
	ErrWhatsAppUnavailable, ErrWhatsAppNotLinked, ErrWhatsAppAlreadyLinked, ErrWhatsAppPaused, ErrWhatsAppCannotSend,
	ErrWhatsAppNotOnWhatsApp, ErrWhatsAppSendAbandoned, ErrWhatsAppResyncRequired,
}

// HTTPStatus is the one HTTP status that goes with each code.
func (c ErrorCode) HTTPStatus() int {
	if status, ok := gatewayRemoteStatus(c); ok {
		return status // Remote control's own codes (gateway_remote.go).
	}
	switch c {
	case ErrBadRequest, ErrIdempotencyKeyRequired:
		return http.StatusBadRequest
	case ErrPayloadTooLarge:
		return http.StatusRequestEntityTooLarge
	case ErrUnauthorized:
		return http.StatusUnauthorized
	case ErrDeviceDisabled, ErrForbidden, ErrEnrollmentCodeInvalid, ErrGatewayLANOnly, ErrHomeLANOnly:
		return http.StatusForbidden
	case ErrNotFound:
		return http.StatusNotFound
	case ErrMethodNotAllowed:
		return http.StatusMethodNotAllowed
	case ErrCallEnded, ErrAnsweredElsewhere, ErrCallDeclined, ErrInvalidCallState, ErrLineBusy, ErrDeviceLimit,
		ErrSMSReconcileRequired, ErrSMSAlreadySent, ErrSMSSendUnknown, ErrSMSInvalidState, ErrFavouritesChanged, ErrSettingsChanged, ErrVocabularyChanged, ErrTranscriptChanged,
		ErrGatewayPaired, ErrGatewayNotPaired, ErrGatewayNotClaimed, ErrDeviceSelf, ErrTranscribeLocked:
		return http.StatusConflict
	case ErrInvalidField, ErrInvalidPushProvider, ErrIdempotencyKeyReused,
		ErrNumberInvalid, ErrNumberEmergency, ErrNumberPremium, ErrNumberInternational, ErrNumberNotAllowed,
		ErrSMSBodyEmpty, ErrSMSBodyTooLong, ErrSMSBodyUnsupportedChars:
		return http.StatusUnprocessableEntity
	case ErrRateLimited:
		return http.StatusTooManyRequests
	case ErrServiceUnavailable, ErrSMSUnavailable, ErrSMSUnsupported, ErrGatewayUnavailable, ErrAssistantUnavailable:
		return http.StatusServiceUnavailable
	case ErrCallsActive:
		return http.StatusConflict
	case ErrRestartTooSoon:
		return http.StatusTooManyRequests
	case ErrWhatsAppNotLinked, ErrWhatsAppAlreadyLinked, ErrWhatsAppPaused, ErrWhatsAppCannotSend, ErrWhatsAppSendAbandoned:
		return http.StatusConflict
	case ErrWhatsAppNotOnWhatsApp:
		return http.StatusUnprocessableEntity
	case ErrWhatsAppUnavailable:
		return http.StatusServiceUnavailable
	case ErrWhatsAppResyncRequired:
		return http.StatusGone
	}
	return http.StatusInternalServerError
}

// ErrorResponse is the body of every non-2xx response.
type ErrorResponse struct {
	Error ErrorBody `json:"error"`
}

// ErrorBody describes one error. Message is English, for logs and debugging,
// and never contains a phone number, token or code.
type ErrorBody struct {
	Code    ErrorCode `json:"code"`
	Message string    `json:"message"`
	// Field names the offending request field (or query parameter, such as
	// "limit" on GET /v1/history) for invalid_field and the number_* codes
	// ("to"; "favourites[i].number" on PUT /v1/favourites; "version" or
	// "quiet_hours.mode" or "battery_care.limit_percent" on PATCH
	// /v1/settings; "name" or "enabled" on PATCH /v1/devices/{device_id};
	// "first_name" on POST /v1/calls/{call_id}/assistant; "enabled" on PUT
	// /v1/calls/{call_id}/transcribe; "to", "chat_id" or "text" on POST
	// /v1/whatsapp/messages and the other WhatsApp fields by their JSON name).
	Field string `json:"field,omitempty"`
	// RetryAfterSeconds is set for rate_limited, service_unavailable,
	// whatsapp_unavailable and restart_too_soon and equals the Retry-After
	// header.
	RetryAfterSeconds int `json:"retry_after_s,omitempty"`
}
