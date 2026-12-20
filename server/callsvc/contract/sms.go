package contract

import (
	"encoding/base64"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// SMSStatus is the lifecycle state of a message in the shared SMS inbox.
type SMSStatus string

const (
	// SMSStatusReceived: inbound SMS from the Pixel.
	SMSStatusReceived SMSStatus = "received"
	// SMSStatusSent: the Pixel confirmed submission to the carrier.
	SMSStatusSent SMSStatus = "sent"
	// SMSStatusUncertain: the outcome is unknown. A timeout or missing
	// journal entry does not prove failure and must never trigger a resend.
	SMSStatusUncertain SMSStatus = "uncertain"
	// SMSStatusFailed: submission failed. A retry requires explicit action
	// and a fresh check of the previous attempts.
	SMSStatusFailed SMSStatus = "failed"
)

// AllSMSStatuses lists every SMSStatus.
var AllSMSStatuses = []SMSStatus{SMSStatusReceived, SMSStatusSent, SMSStatusUncertain, SMSStatusFailed}

// SMSAvailability reports whether the server's SMS provider is operational.
// Voice calls continue unaffected in every non-ready state.
type SMSAvailability string

const (
	SMSAvailabilityReady        SMSAvailability = "ready"
	SMSAvailabilityUnconfigured SMSAvailability = "unconfigured"
	SMSAvailabilityUnsupported  SMSAvailability = "unsupported"
	SMSAvailabilityUnavailable  SMSAvailability = "unavailable"
)

// AllSMSAvailabilities lists every SMSAvailability.
var AllSMSAvailabilities = []SMSAvailability{
	SMSAvailabilityReady, SMSAvailabilityUnconfigured, SMSAvailabilityUnsupported, SMSAvailabilityUnavailable,
}

// SMSLimits describes the length and character constraints enforced
// by both the server and the apps.
type SMSLimits struct {
	MaxChars   int    `json:"max_chars"`
	Encoding   string `json:"encoding"`
	AllowEmoji bool   `json:"allow_emoji"`
}

// DefaultSMSLimits are Link's single-message limits.
var DefaultSMSLimits = SMSLimits{
	MaxChars:   MaxSMSBodyChars,
	Encoding:   "utf16_bmp",
	AllowEmoji: false,
}

// SMSMessage is one inbound or outbound SMS in the shared inbox. Every enabled
// device sees all messages on the Odido line. Message bodies appear ONLY in
// authenticated device API responses and SSE events — never in logs, pushes or
// the admin API.
type SMSMessage struct {
	MessageID          MessageID  `json:"message_id"`
	Direction          Direction  `json:"direction"`
	Status             SMSStatus  `json:"status"`
	Peer               string     `json:"peer"`
	Body               string     `json:"body"`
	SentBy             *HandledBy `json:"sent_by,omitempty"`
	CreatedAt          time.Time  `json:"created_at"`
	UpdatedAt          time.Time  `json:"updated_at"`
	SentAt             *time.Time `json:"sent_at,omitempty"`
	ReconcileCheckedAt *time.Time `json:"reconcile_checked_at,omitempty"`
	FailureReason      string     `json:"failure_reason,omitempty"`
}

// SMSMessagesResponse is GET /v1/sms/messages: newest CreatedAt first, tie-broken
// by MessageID descending.
type SMSMessagesResponse struct {
	Status       SMSAvailability `json:"status"`
	Limits       SMSLimits       `json:"limits"`
	LastSyncedAt *time.Time      `json:"last_synced_at,omitempty"`
	Messages     []SMSMessage    `json:"messages"`
	NextBefore   string          `json:"next_before,omitempty"`
}

// SMSCheckRequest checks a lost response using only the requesting phone's key.
type SMSCheckRequest struct {
	IdempotencyKey string `json:"idempotency_key"`
}

func (r SMSCheckRequest) Validate() *FieldError {
	if !ValidIdempotencyKey(r.IdempotencyKey) {
		return fieldErr(ErrInvalidField, "idempotency_key")
	}
	return nil
}

// SendSMSRequest is POST /v1/sms/messages. Idempotency-Key header is required.
type SendSMSRequest struct {
	To   string `json:"to"`
	Body string `json:"body"`
}

// SMSMessageResponse wraps a single SMSMessage (returned by POST /v1/sms/messages,
// GET /v1/sms/messages/{message_id}, reconcile and retry).
type SMSMessageResponse struct {
	Message SMSMessage `json:"message"`
}

// SMSSyncResponse is POST /v1/sms/sync and POST /admin/v1/sms/sync.
type SMSSyncResponse struct {
	Status           SMSAvailability `json:"status"`
	NewInbound       int             `json:"new_inbound"`
	ReconciledSent   int             `json:"reconciled_sent"`
	ReconciledFailed int             `json:"reconciled_failed"`
	LastSyncedAt     time.Time       `json:"last_synced_at"`
}

// AdminSMSView is a redacted SMS metadata record for GET /admin/v1/sms.
// It deliberately excludes the message body and raw peer number/sender.
type AdminSMSView struct {
	MessageID    MessageID  `json:"message_id"`
	Direction    Direction  `json:"direction"`
	Status       SMSStatus  `json:"status"`
	PeerRedacted string     `json:"peer_redacted"`
	BodyChars    int        `json:"body_chars"`
	ProviderID   string     `json:"provider_id,omitempty"`
	SentBy       *HandledBy `json:"sent_by,omitempty"`
	CreatedAt    time.Time  `json:"created_at"`
	UpdatedAt    time.Time  `json:"updated_at"`
}

// AdminSMSResponse is GET /admin/v1/sms.
type AdminSMSResponse struct {
	Status       SMSAvailability `json:"status"`
	LastSyncedAt *time.Time      `json:"last_synced_at,omitempty"`
	Messages     []AdminSMSView  `json:"messages"`
}

// SMS query parameters.
const (
	SMSParamLimit  = "limit"
	SMSParamBefore = "before"
)

// ---------------------------------------------------------------------------
// Message length and character limit validation

// ValidateSMSBody enforces Link's SMS rules:
//   - CRLF and CR line endings are normalized to LF ('\n');
//   - invalid UTF-8, NUL, control chars (other than '\n'), replacement chars,
//     non-BMP runes (surrogate-pair emojis/emoticons) and BMP emoji/symbol
//     pictographs are refused with sms_body_unsupported_chars;
//   - empty or whitespace-only bodies are refused with sms_body_empty;
//   - bodies longer than MaxSMSBodyChars (70 UTF-16 BMP characters) are refused
//     with sms_body_too_long.
func ValidateSMSBody(raw string) (string, *FieldError) {
	if !utf8.ValidString(raw) {
		return "", fieldErr(ErrSMSBodyUnsupportedChars, "body")
	}
	norm := strings.ReplaceAll(raw, "\r\n", "\n")
	norm = strings.ReplaceAll(norm, "\r", "\n")
	if strings.TrimSpace(norm) == "" {
		return "", fieldErr(ErrSMSBodyEmpty, "body")
	}
	count := 0
	for _, r := range norm {
		if !allowedSMSRune(r) {
			return "", fieldErr(ErrSMSBodyUnsupportedChars, "body")
		}
		count++
	}
	if count > MaxSMSBodyChars {
		return "", fieldErr(ErrSMSBodyTooLong, "body")
	}
	return norm, nil
}

func allowedSMSRune(r rune) bool {
	if r == '\n' {
		return true
	}
	// Reject non-BMP characters (UTF-16 surrogate pairs: emojis, flags, etc.).
	if r > 0xFFFF {
		return false
	}
	// Reject control characters and replacement char.
	if r < 0x20 || (r >= 0x7F && r <= 0x9F) || r == unicode.ReplacementChar {
		return false
	}
	// Reject zero-width joiner, variation selectors, keycap combining mark,
	// and BMP emoji/dingbat/misc-symbol ranges excluded by the shared SMS contract.
	switch {
	case r == 0x200D || r == 0x20E3:
		return false
	case r >= 0xFE00 && r <= 0xFE0F:
		return false
	case r >= 0x2600 && r <= 0x27BF:
		return false
	case r == 0x231A || r == 0x231B || (r >= 0x23E9 && r <= 0x23F3) || (r >= 0x23F8 && r <= 0x23FA):
		return false
	case r == 0x25AA || r == 0x25AB || r == 0x25B6 || r == 0x25C0 || (r >= 0x25FB && r <= 0x25FE):
		return false
	case r == 0x2934 || r == 0x2935 || (r >= 0x2B05 && r <= 0x2B07) || r == 0x2B1B || r == 0x2B1C || r == 0x2B50 || r == 0x2B55:
		return false
	case r == 0x3030 || r == 0x303D || r == 0x3297 || r == 0x3299:
		return false
	}
	return true
}

// Validate checks a SendSMSRequest against the outbound number policy and
// SMS body constraints, returning canonical E.164 recipient and
// normalized body.
func (r SendSMSRequest) Validate() (e164, body string, fe *FieldError) {
	n, refusal := NormalizeOutbound(r.To)
	if refusal != "" {
		return "", "", fieldErr(refusal, "to")
	}
	if n == OdidoVoicemail {
		return "", "", fieldErr(ErrNumberNotAllowed, "to")
	}
	norm, fe := ValidateSMSBody(r.Body)
	if fe != nil {
		return "", "", fe
	}
	return n, norm, nil
}

// Validate checks an SMSMessage's internal consistency.
func (m SMSMessage) Validate() *FieldError {
	if !m.MessageID.Valid() {
		return fieldErr(ErrInvalidField, "message_id")
	}
	if !containsValue(AllDirections, m.Direction) {
		return fieldErr(ErrInvalidField, "direction")
	}
	if !containsValue(AllSMSStatuses, m.Status) {
		return fieldErr(ErrInvalidField, "status")
	}
	if m.Direction == DirectionInbound && m.Status != SMSStatusReceived {
		return fieldErr(ErrInvalidField, "status")
	}
	if m.Direction == DirectionOutbound && m.Status == SMSStatusReceived {
		return fieldErr(ErrInvalidField, "status")
	}
	if strings.TrimSpace(m.Peer) == "" || len(m.Peer) > 64 {
		return fieldErr(ErrInvalidField, "peer")
	}
	if m.SentBy != nil {
		if !m.SentBy.DeviceID.Valid() {
			return fieldErr(ErrInvalidField, "sent_by.device_id")
		}
		if !validText(m.SentBy.Name, MaxDeviceNameLength) {
			return fieldErr(ErrInvalidField, "sent_by.name")
		}
	}
	if m.CreatedAt.IsZero() {
		return fieldErr(ErrInvalidField, "created_at")
	}
	if m.UpdatedAt.Before(m.CreatedAt) {
		return fieldErr(ErrInvalidField, "updated_at")
	}
	if m.SentAt != nil && m.Direction != DirectionOutbound {
		return fieldErr(ErrInvalidField, "sent_at")
	}
	return nil
}

// NormalizeInboundPeer normalizes allowed inbound SMS numbers to E.164
// while preserving international numbers and alphanumeric sender IDs.
// The Belgian Gateway supplies +32 at receipt. Never infer it here from
// national digits, since restore and thread deletion also use this key.
func NormalizeInboundPeer(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "(unknown)"
	}
	if e164, refusal := NormalizeOutbound(trimmed); refusal == "" {
		return e164
	}
	// Strip formatting on numeric international numbers like "+44 20 7946 0958"
	var digits strings.Builder
	numeric := true
	for i := 0; i < len(trimmed); i++ {
		c := trimmed[i]
		switch {
		case c == ' ' || c == '-' || c == '.' || c == '(' || c == ')':
			continue
		case c >= '0' && c <= '9':
			digits.WriteByte(c)
		case c == '+' && digits.Len() == 0:
			digits.WriteByte(c)
		default:
			numeric = false
		}
	}
	if numeric && digits.Len() >= 3 {
		s := digits.String()
		if strings.HasPrefix(s, "00") && len(s) > 2 {
			return "+" + s[2:]
		}
		return s
	}
	return trimmed
}

// RedactPeer masks both numeric phone numbers and alphanumeric SMS sender IDs
// so neither can leak PII into logs or the admin API.
func RedactPeer(peer string) string {
	peer = strings.TrimSpace(peer)
	if peer == "" {
		return "(none)"
	}
	if looksLikeNumber(peer) {
		return RedactNumber(peer)
	}
	runes := []rune(peer)
	if len(runes) <= 4 {
		return strings.Repeat("*", len(runes))
	}
	return string(runes[0]) + strings.Repeat("*", len(runes)-2) + string(runes[len(runes)-1])
}

// ---------------------------------------------------------------------------
// SMS ordering, cursor and query parsing (mirrors HistoryCursor)

// SMSNewer reports whether message (aCreated, a) comes before (bCreated, b)
// in the shared SMS inbox order: newest created_at first, then message_id desc.
func SMSNewer(aCreated time.Time, a MessageID, bCreated time.Time, b MessageID) bool {
	am, bm := aCreated.UnixMilli(), bCreated.UnixMilli()
	if am != bm {
		return am > bm
	}
	return a > b
}

// SMSCursor marks the last entry of a page of GET /v1/sms/messages.
type SMSCursor struct {
	CreatedAt time.Time
	MessageID MessageID
}

const maxSMSCursorLength = 128

// String encodes the cursor: unpadded base64url of "<created_at_ms>.<message_id>".
func (c SMSCursor) String() string {
	raw := strconv.FormatInt(c.CreatedAt.UnixMilli(), 10) + "." + string(c.MessageID)
	return base64.RawURLEncoding.EncodeToString([]byte(raw))
}

// After reports whether (createdAt, id) belongs after the cursor (older page).
func (c SMSCursor) After(createdAt time.Time, id MessageID) bool {
	return SMSNewer(c.CreatedAt, c.MessageID, createdAt, id)
}

// ParseSMSCursor decodes a cursor produced by SMSCursor.String.
func ParseSMSCursor(s string) (SMSCursor, bool) {
	if s == "" || len(s) > maxSMSCursorLength {
		return SMSCursor{}, false
	}
	raw, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return SMSCursor{}, false
	}
	msText, id, ok := strings.Cut(string(raw), ".")
	if !ok {
		return SMSCursor{}, false
	}
	ms, err := strconv.ParseInt(msText, 10, 64)
	if err != nil || ms < 0 {
		return SMSCursor{}, false
	}
	c := SMSCursor{CreatedAt: time.UnixMilli(ms).UTC(), MessageID: MessageID(id)}
	if !c.MessageID.Valid() || c.String() != s {
		return SMSCursor{}, false
	}
	return c, true
}

// SMSQuery is the parsed query of GET /v1/sms/messages.
type SMSQuery struct {
	Limit  int
	Before *SMSCursor
}

// ParseSMSQuery validates GET /v1/sms/messages query parameters.
func ParseSMSQuery(q url.Values) (SMSQuery, *FieldError) {
	for name := range q {
		if name != SMSParamLimit && name != SMSParamBefore {
			return SMSQuery{}, &FieldError{Code: ErrBadRequest}
		}
	}
	out := SMSQuery{Limit: DefaultSMSLimit}
	if vs, ok := q[SMSParamLimit]; ok {
		if len(vs) != 1 || len(vs[0]) > 4 || !allDigits(vs[0]) {
			return SMSQuery{}, fieldErr(ErrInvalidField, SMSParamLimit)
		}
		n, err := strconv.Atoi(vs[0])
		if err != nil || n < 1 || n > MaxSMSLimit {
			return SMSQuery{}, fieldErr(ErrInvalidField, SMSParamLimit)
		}
		out.Limit = n
	}
	if vs, ok := q[SMSParamBefore]; ok {
		if len(vs) != 1 {
			return SMSQuery{}, fieldErr(ErrInvalidField, SMSParamBefore)
		}
		c, ok := ParseSMSCursor(vs[0])
		if !ok {
			return SMSQuery{}, fieldErr(ErrInvalidField, SMSParamBefore)
		}
		out.Before = &c
	}
	return out, nil
}
