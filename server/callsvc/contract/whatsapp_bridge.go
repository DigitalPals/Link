package contract

import (
	"strings"
	"time"
)

// ---------------------------------------------------------------------------
// The WhatsApp bridge: link-callsvc -> link-whatsapp (docs/call-service-api.md
// 4.20, "The bridge")
//
// link-whatsapp keeps the Whatsmeow session, its keys, the encrypted message
// store, the change sequence, send and lookup budgets, durable send records
// and every WhatsApp protocol detail. link-callsvc authenticates devices,
// checks the home LAN and QR and search limits, validates requests, and fans the
// changes out as whatsapp events and whatsapp.received pushes. Neither side
// shares a database with the other.
//
// Wire: HTTP/1.1 over the Unix socket WhatsAppBridgeSocket, apart from the
// CLI's control socket (whose status, qr and send-test stay root-only and
// are not on the bridge). link-whatsapp accepts only the peer UID it is
// configured for (link-callsvc runs as root) by SO_PEERCRED. Every
// operation is "POST /bridge/v1/<op>" with a JSON body ("{}" when it takes
// none) of at most WhatsAppBridgeMaxRequestBytes (WhatsAppBridgeMaxPhotoRequestBytes
// for send_photo), and answers 200 with the
// JSON named below (at most WhatsAppBridgeMaxResponseBytes), or an
// ErrorResponse whose HTTP status is its code's HTTPStatus(). Both sides
// ignore unknown JSON fields, so either may be updated first; an op the
// other side does not know is 404 not_found, which link-callsvc answers as
// 503 whatsapp_unavailable. The same DTOs as the device API; error messages
// are fixed English without personal data.
//
// link-callsvc passes these error codes on to the phone unchanged:
// invalid_field, not_found, idempotency_key_reused, rate_limited and every
// whatsapp_* code. A socket that does not answer is 503 whatsapp_unavailable
// to the phone (GET /v1/whatsapp/status answers state unavailable instead).

// WhatsAppBridgeSocket is link-whatsapp's bridge socket.
const WhatsAppBridgeSocket = "/run/link-whatsapp/bridge.sock"

// WhatsAppBridgePathPrefix precedes every bridge operation's name.
const WhatsAppBridgePathPrefix = "/bridge/v1/"

// Bridge body caps.
const (
	WhatsAppBridgeMaxPhotoRequestBytes = MaxWhatsAppPhotoBodyBytes // send_photo only
	WhatsAppBridgeMaxRequestBytes      = 16 << 10
	WhatsAppBridgeMaxResponseBytes     = 4 << 20
)

// WhatsAppBridgeOp names one bridge operation.
type WhatsAppBridgeOp string

// Bridge operations: request body -> 200 answer.
const (
	BridgeOpStatus     WhatsAppBridgeOp = "status"      // {} -> WhatsAppStatus
	BridgeOpSettings   WhatsAppBridgeOp = "settings"    // WhatsAppSettingsPatch -> WhatsAppStatus
	BridgeOpLink       WhatsAppBridgeOp = "link"        // {} -> WhatsAppLinkCode
	BridgeOpUnlink     WhatsAppBridgeOp = "unlink"      // WhatsAppUnlinkRequest -> WhatsAppUnlinkResponse
	BridgeOpChats      WhatsAppBridgeOp = "chats"       // WhatsAppBridgePage -> WhatsAppChatsResponse
	BridgeOpChat       WhatsAppBridgeOp = "chat"        // WhatsAppBridgeChat -> WhatsAppChatResponse
	BridgeOpMessages   WhatsAppBridgeOp = "messages"    // WhatsAppBridgePage (chat_id set) -> WhatsAppMessagesResponse
	BridgeOpMessage    WhatsAppBridgeOp = "message"     // WhatsAppBridgeMessage -> WhatsAppMessageResponse
	BridgeOpPhoto      WhatsAppBridgeOp = "photo"       // WhatsAppBridgeMessage -> WhatsAppPhoto
	BridgeOpSendPhoto  WhatsAppBridgeOp = "send_photo"  // WhatsAppBridgeSend with JPEG -> WhatsAppBridgeSent
	BridgeOpSend       WhatsAppBridgeOp = "send"        // WhatsAppBridgeSend -> WhatsAppBridgeSent
	BridgeOpSendLookup WhatsAppBridgeOp = "send_lookup" // WhatsAppBridgeSendKey -> WhatsAppMessageResponse (409 whatsapp_send_abandoned: fenced)
	BridgeOpRead       WhatsAppBridgeOp = "read"        // WhatsAppBridgeRead -> WhatsAppChatResponse
	BridgeOpTyping     WhatsAppBridgeOp = "typing"      // WhatsAppBridgeTyping -> {}
	BridgeOpSearch     WhatsAppBridgeOp = "search"      // WhatsAppSearchRequest -> WhatsAppSearchResponse
	BridgeOpLookup     WhatsAppBridgeOp = "lookup"      // WhatsAppBridgeLookup -> WhatsAppLookupResponse
	BridgeOpChanges    WhatsAppBridgeOp = "changes"     // WhatsAppBridgeChangesRequest -> WhatsAppBridgeChanges
)

// AllWhatsAppBridgeOps lists every bridge operation.
var AllWhatsAppBridgeOps = []WhatsAppBridgeOp{
	BridgeOpStatus, BridgeOpSettings, BridgeOpLink, BridgeOpUnlink, BridgeOpChats, BridgeOpChat, BridgeOpMessages,
	BridgeOpMessage, BridgeOpPhoto, BridgeOpSendPhoto, BridgeOpSend, BridgeOpSendLookup, BridgeOpRead, BridgeOpTyping, BridgeOpSearch, BridgeOpLookup,
	BridgeOpChanges,
}

// Path is the operation's request path.
func (op WhatsAppBridgeOp) Path() string { return WhatsAppBridgePathPrefix + string(op) }

// ParseWhatsAppBridgePath returns the operation of a request path.
func ParseWhatsAppBridgePath(p string) (WhatsAppBridgeOp, bool) {
	name, ok := strings.CutPrefix(p, WhatsAppBridgePathPrefix)
	op := WhatsAppBridgeOp(name)
	return op, ok && containsValue(AllWhatsAppBridgeOps, op)
}

// WhatsAppBridgePage asks for one page of chats, or of one chat's messages
// (ChatID set). Limit and Before as the device query gave them
// (ParseWhatsAppChatsQuery, ParseWhatsAppMessagesQuery).
type WhatsAppBridgePage struct {
	ChatID WhatsAppChatID `json:"chat_id,omitempty"`
	Limit  int            `json:"limit"`
	Before string         `json:"before,omitempty"`
	// Older call services validate equal timestamps by message ID.
	ArrivalOrder bool `json:"arrival_order,omitempty"`
}

// Validate checks a page request: a valid chat id when set, a limit of 1 to
// MaxWhatsAppPageLimit, and a before cursor of chats or of messages.
func (p WhatsAppBridgePage) Validate() *FieldError {
	if p.ArrivalOrder && p.ChatID == "" {
		return fieldErr(ErrInvalidField, "arrival_order")
	}
	prefix := whatsAppChatIDPrefix
	if p.ChatID != "" {
		if !p.ChatID.Valid() {
			return fieldErr(ErrInvalidField, "chat_id")
		}
		prefix = whatsAppMessageIDPrefix
	}
	if p.Limit < 1 || p.Limit > MaxWhatsAppPageLimit {
		return fieldErr(ErrInvalidField, WhatsAppParamLimit)
	}
	if c, ok := ParseWhatsAppPageCursor(p.Before, prefix); p.Before != "" && (!ok || (c.CreatedSeq > 0 && !p.ArrivalOrder)) {
		return fieldErr(ErrInvalidField, WhatsAppParamBefore)
	}
	return nil
}

// WhatsAppBridgeChat names one chat.
type WhatsAppBridgeChat struct {
	ChatID WhatsAppChatID `json:"chat_id"`
}

// WhatsAppBridgeMessage names one message.
type WhatsAppBridgeMessage struct {
	MessageID WhatsAppMessageID `json:"message_id"`
}

// WhatsAppBridgeSend is one send from one device. link-whatsapp keeps the
// send record under (DeviceID, IdempotencyKey) durably, together with a
// digest of the request, before dispatching the message. A photo can be
// uploaded before reservation, which by itself delivers no message.
//
//   - a known key with the same request answers the saved message
//     (Replayed) and sends nothing;
//   - a known key with another request is 422 idempotency_key_reused;
//   - a key fenced by send_lookup is 409 whatsapp_send_abandoned;
//   - a known send whose message is no longer available is 410
//     whatsapp_resync_required, even on send_lookup;
//   - nothing is ever sent twice: after a handoff the outcome is sent or
//     later, or uncertain, never a resend.
//
// link-whatsapp handles send, send_photo and send_lookup of one (DeviceID,
// IdempotencyKey) one at a time. The embedded request is the checked one:
// To in E.164 and Text as SendWhatsAppRequest.Validate returned them.
// DeviceName is the device's name now, kept as the message's SentBy. The
// answer comes once WhatsApp acknowledged the message or after
// WhatsAppSendAckWait (status queued, sending or uncertain).
type WhatsAppBridgeSend struct {
	DeviceID       DeviceID `json:"device_id"`
	DeviceName     string   `json:"device_name"`
	IdempotencyKey string   `json:"idempotency_key"`
	SendWhatsAppRequest
}

// Validate checks a send as link-callsvc passes it on: the device, the key
// and a request already in its checked form.
func (s WhatsAppBridgeSend) Validate() *FieldError {
	if fe := (WhatsAppBridgeSendKey{DeviceID: s.DeviceID, IdempotencyKey: s.IdempotencyKey}).Validate(); fe != nil {
		return fe
	}
	if !validText(s.DeviceName, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "device_name")
	}
	t, text, fe := s.SendWhatsAppRequest.Validate()
	if fe != nil {
		return fe
	}
	if t.Number != s.To {
		return fieldErr(ErrInvalidField, "to")
	}
	if text != s.Text {
		return fieldErr(ErrInvalidField, "text")
	}
	return nil
}

// WhatsAppBridgeSent is the answer to send: the message, and whether it is
// the saved answer to an earlier request with the key. link-callsvc answers
// the phone 201 when Message.Status is acknowledged, else 202.
type WhatsAppBridgeSent struct {
	Message  WhatsAppMessage `json:"message"`
	Replayed bool            `json:"replayed,omitempty"`
}

// WhatsAppBridgeSendKey names one device's send. send_lookup answers the
// saved message. Without a linked account it returns 409 whatsapp_not_linked
// without saving a fence. While linked it saves an unknown key as fenced
// (for WhatsAppIdempotencyTTL) and answers 409 whatsapp_send_abandoned.
// Only this explicit confirmation maps to 404 not_found on the phone.
// A 404 from an unknown bridge op must never imply that sending again is safe.
type WhatsAppBridgeSendKey struct {
	DeviceID       DeviceID `json:"device_id"`
	IdempotencyKey string   `json:"idempotency_key"`
}

// Validate checks the device id and the key.
func (k WhatsAppBridgeSendKey) Validate() *FieldError {
	if !k.DeviceID.Valid() {
		return fieldErr(ErrInvalidField, "device_id")
	}
	if !ValidIdempotencyKey(k.IdempotencyKey) {
		return fieldErr(ErrInvalidField, "idempotency_key")
	}
	return nil
}

// WhatsAppBridgeLookup shares the lookup budget with new-chat sends.
// Only link-callsvc supplies the authenticated device. The device API
// accepts just the typed number and normalizes it before forwarding.
type WhatsAppBridgeLookup struct {
	DeviceID DeviceID `json:"device_id"`
	To       string   `json:"to"`
}

func (l WhatsAppBridgeLookup) Validate() *FieldError {
	if !l.DeviceID.Valid() {
		return fieldErr(ErrInvalidField, "device_id")
	}
	if n, ok := NormalizeWhatsAppNumber(l.To); !ok || n != l.To {
		return fieldErr(ErrInvalidField, "to")
	}
	return nil
}

// WhatsAppBridgeRead is one read (WhatsAppReadRequest) of one chat.
type WhatsAppBridgeRead struct {
	ChatID     WhatsAppChatID    `json:"chat_id"`
	Through    WhatsAppMessageID `json:"through"`
	ThroughSeq int64             `json:"through_seq,omitempty"`
}

// WhatsAppBridgeTyping is one typing request of one chat.
type WhatsAppBridgeTyping struct {
	ChatID WhatsAppChatID      `json:"chat_id"`
	State  WhatsAppTypingState `json:"state"`
}

// WhatsAppBridgeChangesRequest is the changes operation, for both the
// device route (WaitMS 0) and link-callsvc's own fan-out loop:
//
//   - Since is a changes cursor; empty means "from now": no records, the
//     current cursor;
//   - Live is the Live of the previous answer (0 at first);
//   - Fanout is true only for the single push consumer. Only its cursor
//     may move a pending notification across a page boundary.
//   - WaitMS (at most WhatsAppBridgeMaxWaitMS) makes it a long poll: the
//     answer comes as soon as there is a change after Since or Live has
//     moved, else when the wait ends.
type WhatsAppBridgeChangesRequest struct {
	Since  string `json:"since,omitempty"`
	Limit  int    `json:"limit"`
	WaitMS int    `json:"wait_ms,omitempty"`
	Live   int64  `json:"live,omitempty"`
	Fanout bool   `json:"fanout,omitempty"`
}

// Validate checks the request.
func (r WhatsAppBridgeChangesRequest) Validate() *FieldError {
	if _, ok := ParseWhatsAppChangesCursor(r.Since); r.Since != "" && !ok {
		return fieldErr(ErrInvalidField, WhatsAppParamSince)
	}
	if r.Limit < 1 || r.Limit > MaxWhatsAppChangesLimit {
		return fieldErr(ErrInvalidField, WhatsAppParamLimit)
	}
	if r.WaitMS < 0 || r.WaitMS > WhatsAppBridgeMaxWaitMS {
		return fieldErr(ErrInvalidField, "wait_ms")
	}
	if r.Live < 0 {
		return fieldErr(ErrInvalidField, "live")
	}
	return nil
}

// WhatsAppBridgeMaxWaitMS caps a changes long poll.
const WhatsAppBridgeMaxWaitMS = 25000

// WhatsAppBridgeChanges is the answer to changes: the device's
// WhatsAppChanges plus what only link-callsvc uses.
//
//   - Notify: the ids of the new messages among Messages that call for a
//     whatsapp.received push. link-whatsapp decides it when it stores a
//     message: inbound, delivered live (not history WhatsApp hands over),
//     at most WhatsAppPushMaxAge old, in a chat that is not muted, while
//     not paused. A message is in Notify once, in the answer whose records
//     first include it.
//   - Status: the status now; Typing: every typing state now in force
//     (expired ones left out); Live: a counter that moves whenever either
//     changes. link-callsvc sends a whatsapp status event when Status
//     differs from the last it sent, and a typing event for each typing
//     state that is new or changed, or has gone (state stopped).
//
// link-callsvc's loop: changes(Since = saved cursor, Live, WaitMS
// 25000) -> a whatsapp event for each chat, message and removal, at most
// one whatsapp.received per chat with a Notify message and phone in
// WhatsAppPushInterval, to every enabled device that asked for them
// (PushRegistration.WhatsAppAlerts) -> save Cursor (the push cursor) -> again at once
// while More. It saves Cursor after the pushes, so a restart neither
// loses a push nor sends one twice (a repeated push is also one delivery
// id). A 410 whatsapp_resync_required (Link was linked again) starts from
// now with no pushes for the past. Typing and status are never stored.
type WhatsAppBridgeChanges struct {
	WhatsAppChanges
	Notify []WhatsAppMessageID   `json:"notify"`
	Status WhatsAppStatus        `json:"status"`
	Typing []WhatsAppTypingEvent `json:"typing"`
	Live   int64                 `json:"live"`
}

// Validate checks the answer's records and that every Notify id is one of
// its inbound messages.
func (c WhatsAppBridgeChanges) Validate() *FieldError {
	if fe := c.WhatsAppChanges.Validate(); fe != nil {
		return fe
	}
	inbound := map[WhatsAppMessageID]bool{}
	for _, m := range c.Messages {
		inbound[m.MessageID] = m.Direction == DirectionInbound
	}
	for _, id := range c.Notify {
		if !inbound[id] {
			return fieldErr(ErrInvalidField, "notify")
		}
	}
	if fe := c.Status.Validate(); fe != nil {
		return &FieldError{Code: fe.Code, Field: "status." + fe.Field}
	}
	for _, t := range c.Typing {
		if fe := t.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "typing." + fe.Field}
		}
	}
	if c.Live < 0 {
		return fieldErr(ErrInvalidField, "live")
	}
	return nil
}

// WhatsAppBridgeTimeout is how long link-callsvc waits for one bridge
// operation; send waits WhatsAppSendAckWait longer, changes WaitMS longer.
// No answer in time is 503 whatsapp_unavailable to the phone, which then
// reads its send back (GET /v1/whatsapp/sends/{key}).
const WhatsAppBridgeTimeout = 10 * time.Second

// WhatsAppBridgePhotoExtra adds time for the media transfer on photo and
// send_photo. With the base timeout this gives 32 s plus a send's ack wait.
const WhatsAppBridgePhotoExtra = 22 * time.Second
