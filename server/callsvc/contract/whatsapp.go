package contract

import (
	"encoding/base64"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// WhatsApp (section 4.20 of docs/call-service-api.md)
//
// Link is one linked device of the owner's WhatsApp account. The private
// link-whatsapp service holds the Whatsmeow session, its keys and every
// protocol detail; link-callsvc reaches it over a root-only Unix socket
// (whatsapp_bridge.go) and offers the phones the routes below. The phones
// never see a WhatsApp JID, key, session or protocol id: only the opaque
// Link ids of chats and messages, and a direct chat's phone number.
//
// Every route needs a normal enabled device (Authorization: Bearer). Settings,
// linking and unlinking also require the home LAN, as adding a phone
// does (403 home_lan_only). Apps ask for local unlock before changes.
//
// Link sends text or photos to existing chats, and text to a new number.
// It never accepts a JID, resends on its own or falls back to SMS.
// Message text, numbers, names, QR codes and tokens never appear in a path,
// a push, a log line or an error message.

// Device API paths of WhatsApp. "{chat_id}" is a WhatsAppChatID,
// "{message_id}" a WhatsAppMessageID and "{idempotency_key}" the
// Idempotency-Key this device sent with POST /v1/whatsapp/messages.
const (
	PathWhatsAppStatus       = "/v1/whatsapp/status"                      // GET
	PathWhatsAppSettings     = "/v1/whatsapp/settings"                    // PATCH (pause, resume, read receipts)
	PathWhatsAppLink         = "/v1/whatsapp/link"                        // POST (the current QR code), home LAN only, only while unlinked
	PathWhatsAppUnlink       = "/v1/whatsapp/unlink"                      // POST (confirmed), home LAN only
	PathWhatsAppChats        = "/v1/whatsapp/chats"                       // GET ?limit=&before=
	PathWhatsAppChat         = "/v1/whatsapp/chats/{chat_id}"             // GET
	PathWhatsAppChatMessages = "/v1/whatsapp/chats/{chat_id}/messages"    // GET ?limit=&before=
	PathWhatsAppChatRead     = "/v1/whatsapp/chats/{chat_id}/read"        // POST (read up to and including one message)
	PathWhatsAppChatTyping   = "/v1/whatsapp/chats/{chat_id}/typing"      // PUT (typing or stopped)
	PathWhatsAppPhotos       = "/v1/whatsapp/photos"                      // POST, one JPEG per Idempotency-Key
	PathWhatsAppPhoto        = "/v1/whatsapp/messages/{message_id}/photo" // GET
	PathWhatsAppSuggestions  = "/v1/whatsapp/chats/{chat_id}/suggestions" // POST
	PathWhatsAppMessages     = "/v1/whatsapp/messages"                    // POST (send text; Idempotency-Key)
	PathWhatsAppMessage      = "/v1/whatsapp/messages/{message_id}"       // GET
	PathWhatsAppSend         = "/v1/whatsapp/sends/{idempotency_key}"     // GET (this device's send with that key; never sends)
	PathWhatsAppSearch       = "/v1/whatsapp/search"                      // POST (the query in the body)
	PathWhatsAppLookup       = "/v1/whatsapp/lookup"                      // POST (is one number on WhatsApp)
	PathWhatsAppChanges      = "/v1/whatsapp/changes"                     // GET ?since=&limit=
)

// WhatsAppPaths lists every WhatsApp device API path (all in DevicePaths).
var WhatsAppPaths = []string{
	PathWhatsAppStatus, PathWhatsAppSettings, PathWhatsAppLink, PathWhatsAppUnlink, PathWhatsAppChats, PathWhatsAppChat,
	PathWhatsAppChatMessages, PathWhatsAppChatRead, PathWhatsAppChatTyping, PathWhatsAppMessages, PathWhatsAppMessage,
	PathWhatsAppPhotos, PathWhatsAppPhoto, PathWhatsAppSuggestions,
	PathWhatsAppSend, PathWhatsAppSearch, PathWhatsAppLookup, PathWhatsAppChanges,
}

// WhatsAppHomeLANPaths are the account-management routes that answer only
// requests from the home LAN (403 home_lan_only otherwise, Tailscale too).
var WhatsAppHomeLANPaths = []string{PathWhatsAppSettings, PathWhatsAppLink, PathWhatsAppUnlink}

// WhatsAppChatPath fills a path template's {chat_id}.
func WhatsAppChatPath(template string, id WhatsAppChatID) string {
	return strings.Replace(template, "{chat_id}", string(id), 1)
}

// WhatsAppMessagePath fills a path template's {message_id}.
func WhatsAppMessagePath(template string, id WhatsAppMessageID) string {
	return strings.Replace(template, "{message_id}", string(id), 1)
}

// WhatsAppSendPath fills PathWhatsAppSend's {idempotency_key}.
func WhatsAppSendPath(key string) string {
	return strings.Replace(PathWhatsAppSend, "{idempotency_key}", key, 1)
}

// ---------------------------------------------------------------------------
// Identifiers

// WhatsAppChatID is Link's opaque id of one WhatsApp chat: "wc_" and 32
// lowercase hex characters (128 random bits). It is stable for the life of
// the linked session's store (WhatsAppChangesCursor.Epoch) and never derived
// from a phone number or JID, so it may appear in paths and pushes.
type WhatsAppChatID string

// WhatsAppMessageID is Link's opaque id of one WhatsApp message: "wm_" and
// 32 lowercase hex characters. Never WhatsApp's own message id.
type WhatsAppMessageID string

const (
	whatsAppChatIDPrefix    = "wc_"
	whatsAppMessageIDPrefix = "wm_"
	whatsAppIDHexLength     = 32
	// WhatsAppEpochLength is the length of a store epoch: lowercase hex.
	WhatsAppEpochLength = 16
)

// NewWhatsAppChatID returns a random chat id.
func NewWhatsAppChatID() WhatsAppChatID {
	return WhatsAppChatID(whatsAppChatIDPrefix + randomHex(whatsAppIDHexLength/2))
}

// NewWhatsAppMessageID returns a random message id.
func NewWhatsAppMessageID() WhatsAppMessageID {
	return WhatsAppMessageID(whatsAppMessageIDPrefix + randomHex(whatsAppIDHexLength/2))
}

// NewWhatsAppEpoch returns a random store epoch: a new one each time Link
// is linked, so a cursor or id from an earlier link is never taken for one
// of the new store.
func NewWhatsAppEpoch() string { return randomHex(WhatsAppEpochLength / 2) }

// Valid reports whether id has the chat id format.
func (id WhatsAppChatID) Valid() bool { return validPrefixedHex(string(id), whatsAppChatIDPrefix) }

// Valid reports whether id has the message id format.
func (id WhatsAppMessageID) Valid() bool {
	return validPrefixedHex(string(id), whatsAppMessageIDPrefix)
}

func validPrefixedHex(s, prefix string) bool {
	if len(s) != len(prefix)+whatsAppIDHexLength || !strings.HasPrefix(s, prefix) {
		return false
	}
	return isLowerHexString(s[len(prefix):])
}

func isLowerHexString(s string) bool {
	for i := 0; i < len(s); i++ {
		if !isLowerHex(s[i]) {
			return false
		}
	}
	return s != ""
}

func randomHex(n int) string {
	b := make([]byte, n)
	mustRandom(b)
	const hexdigits = "0123456789abcdef"
	out := make([]byte, 2*n)
	for i, c := range b {
		out[2*i], out[2*i+1] = hexdigits[c>>4], hexdigits[c&0x0f]
	}
	return string(out)
}

// ---------------------------------------------------------------------------
// Status (GET /v1/whatsapp/status)

// WhatsAppState is the state of Link's linked device.
type WhatsAppState string

const (
	// WhatsAppUnavailable: link-callsvc cannot reach link-whatsapp (not
	// installed, stopped or failing). Only GET status answers (with this
	// state); every other route is 503 whatsapp_unavailable. Calls and SMS
	// are not affected.
	WhatsAppUnavailable WhatsAppState = "unavailable"
	// WhatsAppUnlinked: no WhatsApp account is linked. A phone at home may
	// ask for a QR code (POST /v1/whatsapp/link).
	WhatsAppUnlinked WhatsAppState = "unlinked"
	// WhatsAppLinking: a QR code is out (or a scan is completing).
	WhatsAppLinking WhatsAppState = "linking"
	// WhatsAppAccountMismatch: the last scan came from another account than
	// Link's configured primary and was refused. Not linked; a new QR code
	// may be asked for.
	WhatsAppAccountMismatch WhatsAppState = "account_mismatch"
	// WhatsAppLoggedOut: WhatsApp removed this linked device (on the
	// primary, or after a long absence). Not linked; link it again.
	WhatsAppLoggedOut WhatsAppState = "logged_out"
	// WhatsAppConnecting: linked, connecting after a start or a resume.
	WhatsAppConnecting WhatsAppState = "connecting"
	// WhatsAppConnected: linked and connected; messages flow.
	WhatsAppConnected WhatsAppState = "connected"
	// WhatsAppDisconnected: linked, the connection dropped; Link reconnects
	// by itself. A new send requires a connected account.
	WhatsAppDisconnected WhatsAppState = "disconnected"
	// WhatsAppBlocked: linked, but WhatsApp refused the connection (a
	// temporary ban, an outdated client, another session took over).
	WhatsAppBlocked WhatsAppState = "blocked"
	// WhatsAppPaused: linked, and paused on Link by a phone: nothing is
	// sent or received on Link until a phone resumes. The primary keeps
	// working.
	WhatsAppPaused WhatsAppState = "paused"
)

// AllWhatsAppStates lists every WhatsAppState.
var AllWhatsAppStates = []WhatsAppState{
	WhatsAppUnavailable, WhatsAppUnlinked, WhatsAppLinking, WhatsAppAccountMismatch, WhatsAppLoggedOut,
	WhatsAppConnecting, WhatsAppConnected, WhatsAppDisconnected, WhatsAppBlocked, WhatsAppPaused,
}

// Linked reports whether a WhatsApp account is linked in state s: Link
// holds a session (connecting, connected, disconnected, blocked, paused).
func (s WhatsAppState) Linked() bool {
	switch s {
	case WhatsAppConnecting, WhatsAppConnected, WhatsAppDisconnected, WhatsAppBlocked, WhatsAppPaused:
		return true
	}
	return false
}

// CanLink reports whether POST /v1/whatsapp/link may hand out a QR code in
// state s: only while no account is linked.
func (s WhatsAppState) CanLink() bool {
	switch s {
	case WhatsAppUnlinked, WhatsAppLinking, WhatsAppAccountMismatch, WhatsAppLoggedOut:
		return true
	}
	return false
}

// CanUnlink reports whether POST /v1/whatsapp/unlink acts in state s:
// whenever Link holds a session or what is left of one.
func (s WhatsAppState) CanUnlink() bool { return s.Linked() || s == WhatsAppLoggedOut }

// WhatsAppStatus is GET /v1/whatsapp/status, PATCH /v1/whatsapp/settings
// and the status of a whatsapp event. Counts and preferences are Link's;
// nothing here names a contact.
type WhatsAppStatus struct {
	State WhatsAppState `json:"state"`
	// ReadReceipts: opening a chat on Link sends read receipts (blue
	// ticks) to the sender. Off: Link marks messages read on the owner's own
	// devices only. A Link preference; WhatsApp's own privacy setting on
	// the primary still applies.
	ReadReceipts bool `json:"read_receipts"`
	// Syncing: connected, and WhatsApp is still delivering what arrived
	// while Link was offline. The apps say "catching up", never "up to
	// date", while it is true.
	Syncing bool `json:"syncing,omitempty"`
	// Account is the linked account; absent unless State is linked.
	Account *WhatsAppAccount `json:"account,omitempty"`
	// LastConnectedAt: when Link last had a working connection; absent
	// before the first.
	LastConnectedAt *time.Time `json:"last_connected_at,omitempty"`
	// HistorySince: the oldest moment Link holds messages from (the link,
	// or the oldest message of the linked-device history WhatsApp gave).
	// Older messages stay on the primary; the apps never present Link's
	// history as complete. Absent while Link holds no messages.
	HistorySince *time.Time `json:"history_since,omitempty"`
	// UnreadChats and UnreadMessages count the chats with unread messages
	// and those messages, muted chats left out: the WhatsApp badge.
	UnreadChats    int            `json:"unread_chats"`
	UnreadMessages int            `json:"unread_messages"`
	Limits         WhatsAppLimits `json:"limits"`
}

// WhatsAppAccount is the linked account as the status shows it.
type WhatsAppAccount struct {
	// NumberRedacted is the account's number as RedactNumber gives it
	// ("+31*******78"); the full number never leaves the server.
	NumberRedacted string    `json:"number_redacted"`
	LinkedAt       time.Time `json:"linked_at"`
	// ShownAs is how the primary lists Link under Linked devices (for
	// example "Link server"); absent when unknown.
	ShownAs string `json:"shown_as,omitempty"`
}

// WhatsAppLimits are the composition limits the server and the apps
// enforce (ValidateWhatsAppText).
type WhatsAppLimits struct {
	MaxTextChars int `json:"max_text_chars"` // Unicode scalar values
}

// DefaultWhatsAppLimits are Link's limits.
var DefaultWhatsAppLimits = WhatsAppLimits{MaxTextChars: MaxWhatsAppTextChars}

// UnavailableWhatsAppStatus is the status link-callsvc answers itself when
// it cannot reach link-whatsapp.
func UnavailableWhatsAppStatus() WhatsAppStatus {
	return WhatsAppStatus{State: WhatsAppUnavailable, Limits: DefaultWhatsAppLimits}
}

// Validate checks a status.
func (s WhatsAppStatus) Validate() *FieldError {
	if !containsValue(AllWhatsAppStates, s.State) {
		return fieldErr(ErrInvalidField, "state")
	}
	if (s.Account != nil) != s.State.Linked() {
		return fieldErr(ErrInvalidField, "account")
	}
	if s.Account != nil {
		if !validText(s.Account.NumberRedacted, 32) || s.Account.LinkedAt.IsZero() {
			return fieldErr(ErrInvalidField, "account")
		}
		if s.Account.ShownAs != "" && !validText(s.Account.ShownAs, MaxWhatsAppNameChars) {
			return fieldErr(ErrInvalidField, "account.shown_as")
		}
	}
	if s.Syncing && s.State != WhatsAppConnected {
		return fieldErr(ErrInvalidField, "syncing")
	}
	if s.UnreadChats < 0 || s.UnreadMessages < s.UnreadChats {
		return fieldErr(ErrInvalidField, "unread_messages")
	}
	if s.Limits.MaxTextChars < 1 {
		return fieldErr(ErrInvalidField, "limits.max_text_chars")
	}
	return nil
}

// WhatsAppSettingsPatch is PATCH /v1/whatsapp/settings: at least one field
// (invalid_field "paused" otherwise). The answer is the WhatsAppStatus after
// the change. Needs a linked account (409 whatsapp_not_linked). Pausing
// disconnects Link from WhatsApp without unlinking: queued messages become
// failed (never sent), a message being sent may become uncertain. Resuming
// reconnects and catches up. Every open event stream gets the new status.
type WhatsAppSettingsPatch struct {
	Paused       *bool `json:"paused,omitempty"`
	ReadReceipts *bool `json:"read_receipts,omitempty"`
}

// Validate checks the patch on its own.
func (p WhatsAppSettingsPatch) Validate() *FieldError {
	if p.Paused == nil && p.ReadReceipts == nil {
		return fieldErr(ErrInvalidField, "paused")
	}
	return nil
}

// ---------------------------------------------------------------------------
// Linking and unlinking (account management, home LAN only)

// WhatsAppLinkCode is the 200 answer to POST /v1/whatsapp/link (no body):
// the current QR code of an expiring pairing session, while State.CanLink
// (409 whatsapp_already_linked otherwise). The app draws Code as a QR code
// itself, keeps it out of logs, screenshots and the app switcher, and asks
// again shortly before ExpiresAt; the server then answers the same code
// while it has more than WhatsAppLinkCodeMargin left, else the next one. A
// scan by another account than Link's configured primary is refused
// (state account_mismatch). Linking starts a new, empty store (a new
// epoch).
type WhatsAppLinkCode struct {
	Code      string    `json:"code"`
	ExpiresAt time.Time `json:"expires_at"`
}

// Validate checks a link code.
func (c WhatsAppLinkCode) Validate() *FieldError {
	if c.Code == "" || len(c.Code) > MaxWhatsAppLinkCodeBytes || !utf8.ValidString(c.Code) {
		return fieldErr(ErrInvalidField, "code")
	}
	for _, r := range c.Code {
		if r < 0x21 || r > 0x7e {
			return fieldErr(ErrInvalidField, "code")
		}
	}
	if c.ExpiresAt.IsZero() {
		return fieldErr(ErrInvalidField, "expires_at")
	}
	return nil
}

// WhatsAppUnlinkConfirmation is the only accepted value of
// WhatsAppUnlinkRequest.Confirm: the app sends it after the person
// confirmed in a dialog.
const WhatsAppUnlinkConfirmation = "unlink"

// WhatsAppUnlinkRequest is POST /v1/whatsapp/unlink.
type WhatsAppUnlinkRequest struct {
	Confirm string `json:"confirm"`
}

// Validate checks the confirmation (invalid_field "confirm").
func (r WhatsAppUnlinkRequest) Validate() *FieldError {
	if r.Confirm != WhatsAppUnlinkConfirmation {
		return fieldErr(ErrInvalidField, "confirm")
	}
	return nil
}

// WhatsAppUnlinkResponse is the 200 answer to POST /v1/whatsapp/unlink.
// Link logs its device out of WhatsApp where it can reach it (while paused
// too), then deletes the session keys and its WhatsApp message store;
// Status is then unlinked. RemoteRemoved: WhatsApp confirmed the device is
// gone (or had already removed it: logged_out). False when Link could not
// reach WhatsApp: the app then asks the person to remove Link under Linked
// devices on the primary too. Unlinking when nothing is linked is 409
// whatsapp_not_linked.
type WhatsAppUnlinkResponse struct {
	Status        WhatsAppStatus `json:"status"`
	RemoteRemoved bool           `json:"remote_removed"`
}

// Validate checks the answer: a valid status, no longer linked.
func (r WhatsAppUnlinkResponse) Validate() *FieldError {
	if fe := r.Status.Validate(); fe != nil {
		return &FieldError{Code: fe.Code, Field: "status." + fe.Field}
	}
	if r.Status.State != WhatsAppUnlinked {
		return fieldErr(ErrInvalidField, "status.state")
	}
	return nil
}

// ---------------------------------------------------------------------------
// Chats

// WhatsAppChatKind tells a direct chat from a group.
type WhatsAppChatKind string

const (
	WhatsAppChatDirect WhatsAppChatKind = "direct"
	WhatsAppChatGroup  WhatsAppChatKind = "group"
)

// AllWhatsAppChatKinds lists every WhatsAppChatKind.
var AllWhatsAppChatKinds = []WhatsAppChatKind{WhatsAppChatDirect, WhatsAppChatGroup}

// WhatsAppChat is one chat: a direct chat with one person or a group the owner
// is or was in. Status updates, channels and broadcast lists are not
// chats. Version is the store's change sequence at the chat's last change
// (WhatsAppChanges): of two copies of a chat the app keeps the higher.
type WhatsAppChat struct {
	ChatID  WhatsAppChatID   `json:"chat_id"`
	Version int64            `json:"version"`
	Kind    WhatsAppChatKind `json:"kind"`
	// Name is WhatsApp's name for the chat: the group's subject, or the
	// person's name as the primary's contacts or their profile give it, at
	// most MaxWhatsAppNameChars. Empty when unknown: the apps then use
	// their own contact for Phone, or the number.
	Name string `json:"name,omitempty"`
	// Phone is a direct chat's number in E.164, when WhatsApp gives it
	// (it may hide it). The apps match it against their own contacts on
	// the phone. Never set on a group.
	Phone string `json:"phone,omitempty"`
	// Members is a group's number of participants when known.
	Members int `json:"members,omitempty"`
	// Unread is the number of unread inbound messages; it follows reads on
	// any of the owner's devices.
	Unread int  `json:"unread"`
	Muted  bool `json:"muted,omitempty"`
	// CanSend: Link may send text here (a direct chat, or a group the owner is
	// a participant of and may post in). The apps show no composer
	// otherwise; a send is 409 whatsapp_cannot_send.
	CanSend bool `json:"can_send"`
	// LastActivityAt orders the chat list: the time of the chat's newest
	// message (or of its creation when it has none).
	LastActivityAt time.Time `json:"last_activity_at"`
	// LastMessage is the newest message Link holds, for the list's row.
	LastMessage *WhatsAppMessage `json:"last_message,omitempty"`
}

// Validate checks a chat.
func (c WhatsAppChat) Validate() *FieldError {
	if !c.ChatID.Valid() {
		return fieldErr(ErrInvalidField, "chat_id")
	}
	if c.Version < 1 {
		return fieldErr(ErrInvalidField, "version")
	}
	if !containsValue(AllWhatsAppChatKinds, c.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	if c.Name != "" && !validText(c.Name, MaxWhatsAppNameChars) {
		return fieldErr(ErrInvalidField, "name")
	}
	if c.Phone != "" && (c.Kind != WhatsAppChatDirect || !ValidE164(c.Phone)) {
		return fieldErr(ErrInvalidField, "phone")
	}
	if c.Members < 0 || (c.Members > 0 && c.Kind != WhatsAppChatGroup) {
		return fieldErr(ErrInvalidField, "members")
	}
	if c.Unread < 0 {
		return fieldErr(ErrInvalidField, "unread")
	}
	if c.LastActivityAt.IsZero() {
		return fieldErr(ErrInvalidField, "last_activity_at")
	}
	if m := c.LastMessage; m != nil {
		if fe := m.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "last_message." + fe.Field}
		}
		if m.ChatID != c.ChatID || m.Version > c.Version {
			return fieldErr(ErrInvalidField, "last_message")
		}
	}
	return nil
}

// WhatsAppChatsResponse is GET /v1/whatsapp/chats: newest LastActivityAt
// first, the same millisecond by chat id descending (WhatsAppChatNewer).
// NextBefore is absent on the last page. Cursor is the changes cursor of
// the moment the page was read: the app follows changes from it (GET
// /v1/whatsapp/changes). A chat that moves while the app pages (a new
// message) may show twice or not at all; the changes feed puts it right.
type WhatsAppChatsResponse struct {
	Chats      []WhatsAppChat `json:"chats"`
	NextBefore string         `json:"next_before,omitempty"`
	Cursor     string         `json:"cursor"`
}

// Validate checks a page of chats: an array (never null) of valid chats in
// list order, none newer than Cursor, and NextBefore the cursor of the last.
func (r WhatsAppChatsResponse) Validate() *FieldError {
	cur, ok := ParseWhatsAppChangesCursor(r.Cursor)
	if !ok {
		return fieldErr(ErrInvalidField, "cursor")
	}
	if r.Chats == nil {
		return fieldErr(ErrInvalidField, "chats")
	}
	for i, c := range r.Chats {
		if fe := c.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "chats." + fe.Field}
		}
		if c.Version > cur.Seq {
			return fieldErr(ErrInvalidField, "chats.version")
		}
		if i > 0 && !WhatsAppChatNewer(r.Chats[i-1].LastActivityAt, r.Chats[i-1].ChatID, c.LastActivityAt, c.ChatID) {
			return fieldErr(ErrInvalidField, "chats")
		}
	}
	if r.NextBefore != "" {
		if len(r.Chats) == 0 {
			return fieldErr(ErrInvalidField, "next_before")
		}
		last := r.Chats[len(r.Chats)-1]
		if r.NextBefore != (WhatsAppPageCursor{At: last.LastActivityAt, ID: string(last.ChatID)}).String() {
			return fieldErr(ErrInvalidField, "next_before")
		}
	}
	return nil
}

// WhatsAppChatResponse is GET /v1/whatsapp/chats/{chat_id} and the answer
// to POST .../read.
type WhatsAppChatResponse struct {
	Chat WhatsAppChat `json:"chat"`
}

// ---------------------------------------------------------------------------
// Messages

// WhatsAppMessageKind identifies text, photos and other media. Only photos
// marked PhotoAvailable can be fetched separately.
type WhatsAppMessageKind string

const (
	WhatsAppKindText     WhatsAppMessageKind = "text"
	WhatsAppKindPhoto    WhatsAppMessageKind = "photo"
	WhatsAppKindVideo    WhatsAppMessageKind = "video"
	WhatsAppKindVoice    WhatsAppMessageKind = "voice" // a voice note
	WhatsAppKindAudio    WhatsAppMessageKind = "audio" // an audio file
	WhatsAppKindDocument WhatsAppMessageKind = "document"
	WhatsAppKindSticker  WhatsAppMessageKind = "sticker"
	WhatsAppKindLocation WhatsAppMessageKind = "location"
	WhatsAppKindContact  WhatsAppMessageKind = "contact"
	WhatsAppKindPoll     WhatsAppMessageKind = "poll"
	WhatsAppKindOther    WhatsAppMessageKind = "other" // anything Link has no placeholder for
)

// AllWhatsAppMessageKinds lists every WhatsAppMessageKind.
var AllWhatsAppMessageKinds = []WhatsAppMessageKind{
	WhatsAppKindText, WhatsAppKindPhoto, WhatsAppKindVideo, WhatsAppKindVoice, WhatsAppKindAudio, WhatsAppKindDocument,
	WhatsAppKindSticker, WhatsAppKindLocation, WhatsAppKindContact, WhatsAppKindPoll, WhatsAppKindOther,
}

// WhatsAppMessageStatus is where a message is. Inbound messages are
// received. An outbound message moves only forward through queued, sending,
// sent, delivered and read (CanBecome); failed and uncertain are described
// below. Link never sends a message twice on its own.
type WhatsAppMessageStatus string

const (
	// WhatsAppReceived: an inbound message.
	WhatsAppReceived WhatsAppMessageStatus = "received"
	// WhatsAppQueued: reserved for immediate dispatch on a live connection.
	// Never carry an attempt across a disconnect or a service restart.
	WhatsAppQueued WhatsAppMessageStatus = "queued"
	// WhatsAppSending: handed to WhatsApp, its acknowledgement not yet in.
	WhatsAppSending WhatsAppMessageStatus = "sending"
	// WhatsAppSent: WhatsApp's server accepted it (one tick).
	WhatsAppSent WhatsAppMessageStatus = "sent"
	// WhatsAppDelivered: it reached the recipient's phone (two ticks); in a
	// group, every participant's.
	WhatsAppDelivered WhatsAppMessageStatus = "delivered"
	// WhatsAppRead: the recipient read it (blue ticks), where their
	// settings show it; in a group, every participant.
	WhatsAppRead WhatsAppMessageStatus = "read"
	// WhatsAppFailed: Link is sure WhatsApp never got it (Failure says
	// why). The person may send it again; that is a new message.
	WhatsAppFailed WhatsAppMessageStatus = "failed"
	// WhatsAppUncertain: handed to WhatsApp, but the acknowledgement never
	// came (the connection dropped, WhatsAppSendTimeout passed). It may
	// have arrived. A later receipt moves it to sent, delivered or read;
	// nothing ever resends it. "Not sure it was delivered".
	WhatsAppUncertain WhatsAppMessageStatus = "uncertain"
)

// AllWhatsAppMessageStatuses lists every WhatsAppMessageStatus.
var AllWhatsAppMessageStatuses = []WhatsAppMessageStatus{
	WhatsAppReceived, WhatsAppQueued, WhatsAppSending, WhatsAppSent, WhatsAppDelivered, WhatsAppRead, WhatsAppFailed,
	WhatsAppUncertain,
}

// Acknowledged reports whether WhatsApp's server accepted the message:
// sent, delivered or read.
func (s WhatsAppMessageStatus) Acknowledged() bool {
	return s == WhatsAppSent || s == WhatsAppDelivered || s == WhatsAppRead
}

// CanBecome reports whether an outbound message may move from s to next:
// forward through queued < sending < sent < delivered < read; queued and
// sending may fail (Link is sure WhatsApp never got it); sending may become
// uncertain; uncertain may become sent, delivered or read when a receipt
// proves it, or failed when WhatsApp refused it. Failed is final; a status
// never moves backwards (a late "delivered" after "read" is ignored).
func (s WhatsAppMessageStatus) CanBecome(next WhatsAppMessageStatus) bool {
	rank := whatsAppStatusRank
	switch {
	case s == WhatsAppReceived || next == WhatsAppReceived || s == WhatsAppFailed:
		return false
	case next == WhatsAppFailed:
		return s == WhatsAppQueued || s == WhatsAppSending || s == WhatsAppUncertain
	case next == WhatsAppUncertain:
		return s == WhatsAppSending
	case s == WhatsAppUncertain:
		return next.Acknowledged()
	}
	a, okA := rank[s]
	b, okB := rank[next]
	return okA && okB && b > a
}

var whatsAppStatusRank = map[WhatsAppMessageStatus]int{
	WhatsAppQueued: 1, WhatsAppSending: 2, WhatsAppSent: 3, WhatsAppDelivered: 4, WhatsAppRead: 5,
}

// WhatsAppFailure says why a message failed.
type WhatsAppFailure string

const (
	WhatsAppFailurePaused         WhatsAppFailure = "paused"           // Link was paused before it was sent
	WhatsAppFailureUnlinked       WhatsAppFailure = "unlinked"         // Link was unlinked or logged out before it was sent
	WhatsAppFailureOfflineTooLong WhatsAppFailure = "offline_too_long" // connection lost before dispatch
	WhatsAppFailureRejected       WhatsAppFailure = "rejected"         // WhatsApp refused it
)

// AllWhatsAppFailures lists every WhatsAppFailure.
var AllWhatsAppFailures = []WhatsAppFailure{
	WhatsAppFailurePaused, WhatsAppFailureUnlinked, WhatsAppFailureOfflineTooLong, WhatsAppFailureRejected,
}

// WhatsAppOrigin is which of the owner's devices sent an outbound message.
type WhatsAppOrigin string

const (
	WhatsAppFromLink         WhatsAppOrigin = "link"          // a Link phone, through this server (SentBy names it)
	WhatsAppFromPrimary      WhatsAppOrigin = "primary"       // the primary phone (the Fold)
	WhatsAppFromLinkedDevice WhatsAppOrigin = "linked_device" // another linked device, such as WhatsApp on a computer
)

// AllWhatsAppOrigins lists every WhatsAppOrigin.
var AllWhatsAppOrigins = []WhatsAppOrigin{WhatsAppFromLink, WhatsAppFromPrimary, WhatsAppFromLinkedDevice}

// WhatsAppSender is the participant who wrote an inbound group message.
type WhatsAppSender struct {
	Name  string `json:"name,omitempty"`  // as WhatsApp names them; empty when unknown
	Phone string `json:"phone,omitempty"` // E.164 when WhatsApp gives it
}

// WhatsAppMessage is one message in a chat. Text appears only in
// authenticated device API responses and event streams: never in a push,
// log line, error or the admin socket.
type WhatsAppMessage struct {
	MessageID WhatsAppMessageID `json:"message_id"`
	ChatID    WhatsAppChatID    `json:"chat_id"`
	Version   int64             `json:"version"`
	// CreatedSeq is immutable, even when the message is edited or read.
	CreatedSeq int64               `json:"created_seq,omitempty"`
	Direction  Direction           `json:"direction"`
	Kind       WhatsAppMessageKind `json:"kind"`
	// Text is the text of a text message or a media caption; empty for
	// media without one and for a revoked message.
	Text           string `json:"text,omitempty"`
	PhotoAvailable bool   `json:"photo_available,omitempty"`
	// Truncated: Link keeps at most MaxWhatsAppStoredTextChars of an inbound
	// text; the rest is on the primary.
	Truncated bool `json:"truncated,omitempty"`
	// DurationSeconds is a voice note's, audio's or video's length when known.
	DurationSeconds int `json:"duration_s,omitempty"`
	// Sender is set on inbound group messages only.
	Sender *WhatsAppSender       `json:"sender,omitempty"`
	Status WhatsAppMessageStatus `json:"status"`
	// Failure is set exactly when Status is failed.
	Failure WhatsAppFailure `json:"failure,omitempty"`
	// Origin is set on outbound messages only; SentBy only when the origin
	// is link (the Link phone and its name when it sent).
	Origin    WhatsAppOrigin `json:"origin,omitempty"`
	SentBy    *HandledBy     `json:"sent_by,omitempty"`
	CreatedAt time.Time      `json:"created_at"` // WhatsApp's time for inbound, Link's for outbound
	SentAt    *time.Time     `json:"sent_at,omitempty"`
	EditedAt  *time.Time     `json:"edited_at,omitempty"`
	// Revoked: deleted for everyone by its sender. Text is then empty.
	Revoked bool `json:"revoked,omitempty"`
}

// Validate checks a message.
func (m WhatsAppMessage) Validate() *FieldError {
	if !m.MessageID.Valid() {
		return fieldErr(ErrInvalidField, "message_id")
	}
	if !m.ChatID.Valid() {
		return fieldErr(ErrInvalidField, "chat_id")
	}
	if m.CreatedSeq < 0 || m.CreatedSeq > m.Version {
		return fieldErr(ErrInvalidField, "created_seq")
	}
	if m.Version < 1 {
		return fieldErr(ErrInvalidField, "version")
	}
	if !containsValue(AllDirections, m.Direction) {
		return fieldErr(ErrInvalidField, "direction")
	}
	if !containsValue(AllWhatsAppMessageKinds, m.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	if !containsValue(AllWhatsAppMessageStatuses, m.Status) {
		return fieldErr(ErrInvalidField, "status")
	}
	inbound := m.Direction == DirectionInbound
	if inbound != (m.Status == WhatsAppReceived) {
		return fieldErr(ErrInvalidField, "status")
	}
	if utf8.RuneCountInString(m.Text) > MaxWhatsAppStoredTextChars || !utf8.ValidString(m.Text) {
		return fieldErr(ErrInvalidField, "text")
	}
	if m.Kind == WhatsAppKindText && m.Text == "" && !m.Revoked {
		return fieldErr(ErrInvalidField, "text")
	}
	if m.PhotoAvailable && (m.Kind != WhatsAppKindPhoto || m.Revoked) {
		return fieldErr(ErrInvalidField, "photo_available")
	}
	if m.Revoked && m.Text != "" {
		return fieldErr(ErrInvalidField, "revoked")
	}
	if m.Truncated && !inbound {
		return fieldErr(ErrInvalidField, "truncated")
	}
	if m.DurationSeconds < 0 || (m.DurationSeconds > 0 && m.Kind != WhatsAppKindVoice && m.Kind != WhatsAppKindAudio && m.Kind != WhatsAppKindVideo) {
		return fieldErr(ErrInvalidField, "duration_s")
	}
	if m.Sender != nil {
		if !inbound || (m.Sender.Name != "" && !validText(m.Sender.Name, MaxWhatsAppNameChars)) ||
			(m.Sender.Phone != "" && !ValidE164(m.Sender.Phone)) {
			return fieldErr(ErrInvalidField, "sender")
		}
	}
	if (m.Status == WhatsAppFailed) != (m.Failure != "") || (m.Failure != "" && !containsValue(AllWhatsAppFailures, m.Failure)) {
		return fieldErr(ErrInvalidField, "failure")
	}
	if inbound == (m.Origin != "") || (m.Origin != "" && !containsValue(AllWhatsAppOrigins, m.Origin)) {
		return fieldErr(ErrInvalidField, "origin")
	}
	if (m.SentBy != nil) && m.Origin != WhatsAppFromLink {
		return fieldErr(ErrInvalidField, "sent_by")
	}
	if m.SentBy != nil && (!m.SentBy.DeviceID.Valid() || !validText(m.SentBy.Name, MaxDeviceNameLength)) {
		return fieldErr(ErrInvalidField, "sent_by")
	}
	if m.Origin == WhatsAppFromLink && m.Kind != WhatsAppKindText && m.Kind != WhatsAppKindPhoto {
		return fieldErr(ErrInvalidField, "kind")
	}
	if m.CreatedAt.IsZero() {
		return fieldErr(ErrInvalidField, "created_at")
	}
	if m.SentAt != nil && (inbound || m.SentAt.Before(m.CreatedAt.Truncate(time.Second))) {
		return fieldErr(ErrInvalidField, "sent_at")
	}
	if m.EditedAt != nil && m.EditedAt.Before(m.CreatedAt.Truncate(time.Second)) {
		return fieldErr(ErrInvalidField, "edited_at")
	}
	return nil
}

// WhatsAppMessagesResponse is GET /v1/whatsapp/chats/{chat_id}/messages:
// the chat as it is now and one page of its messages, newest CreatedAt
// first, the same millisecond by arrival descending (by message ID for
// legacy cursors). NextBefore is absent on the last page Link holds:
// HistoryBefore, if present there, can request older history from the primary.
// Cursor as in WhatsAppChatsResponse.
type WhatsAppMessagesResponse struct {
	Chat          WhatsAppChat      `json:"chat"`
	Messages      []WhatsAppMessage `json:"messages"`
	NextBefore    string            `json:"next_before,omitempty"`
	HistoryBefore string            `json:"history_before,omitempty"`
	Cursor        string            `json:"cursor"`
}

// Validate checks a page of messages: the chat, an array (never null) of its
// valid messages newest first, none newer than Cursor, and NextBefore the
// cursor of the last.
func (r WhatsAppMessagesResponse) Validate() *FieldError {
	cur, ok := ParseWhatsAppChangesCursor(r.Cursor)
	if !ok {
		return fieldErr(ErrInvalidField, "cursor")
	}
	if fe := r.Chat.Validate(); fe != nil {
		return &FieldError{Code: fe.Code, Field: "chat." + fe.Field}
	}
	if r.Chat.Version > cur.Seq {
		return fieldErr(ErrInvalidField, "chat.version")
	}
	next := r.NextBefore
	if r.HistoryBefore != "" {
		if next != "" || len(r.Messages) == 0 || r.Messages[len(r.Messages)-1].CreatedSeq == 0 {
			return fieldErr(ErrInvalidField, "history_before")
		}
		next = r.HistoryBefore
	}
	if fe := validateWhatsAppMessageList(r.Messages, next, &cur); fe != nil {
		if fe.Field == "next_before" && r.HistoryBefore != "" {
			return fieldErr(ErrInvalidField, "history_before")
		}
		return fe
	}
	for _, m := range r.Messages {
		if m.ChatID != r.Chat.ChatID {
			return fieldErr(ErrInvalidField, "messages.chat_id")
		}
	}
	return nil
}

// validateWhatsAppMessageList checks messages newest first, none newer than
// cur (when set), and next the cursor of the last.
func validateWhatsAppMessageList(ms []WhatsAppMessage, next string, cur *WhatsAppChangesCursor) *FieldError {
	if ms == nil {
		return fieldErr(ErrInvalidField, "messages")
	}
	for i, m := range ms {
		if fe := m.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "messages." + fe.Field}
		}
		if cur != nil && m.Version > cur.Seq {
			return fieldErr(ErrInvalidField, "messages.version")
		}
		if i > 0 {
			prev := ms[i-1]
			newer := WhatsAppMessageNewer(prev.CreatedAt, prev.MessageID, m.CreatedAt, m.MessageID)
			if cur != nil && prev.CreatedAt.UnixMilli() == m.CreatedAt.UnixMilli() && (prev.CreatedSeq > 0 || m.CreatedSeq > 0) {
				newer = prev.CreatedSeq > m.CreatedSeq && m.CreatedSeq > 0
			}
			if !newer || prev.MessageID == m.MessageID {
				return fieldErr(ErrInvalidField, "messages")
			}
		}
	}
	if next != "" {
		if len(ms) == 0 {
			return fieldErr(ErrInvalidField, "next_before")
		}
		last := ms[len(ms)-1]
		cursor := WhatsAppPageCursor{At: last.CreatedAt, ID: string(last.MessageID)}
		if cur != nil {
			cursor.CreatedSeq = last.CreatedSeq
		}
		if next != cursor.String() {
			return fieldErr(ErrInvalidField, "next_before")
		}
	}
	return nil
}

// WhatsAppMessageResponse wraps one message: GET /v1/whatsapp/messages/
// {message_id}, GET /v1/whatsapp/sends/{idempotency_key} and the answer to
// POST /v1/whatsapp/messages or /photos.
type WhatsAppMessageResponse struct {
	Message WhatsAppMessage `json:"message"`
}

// ---------------------------------------------------------------------------
// Sending (POST /v1/whatsapp/messages or /photos)

// SendWhatsAppTextRequest is the text-only device request.
type SendWhatsAppTextRequest struct {
	ChatID WhatsAppChatID `json:"chat_id,omitempty"`
	To     string         `json:"to,omitempty"`
	Text   string         `json:"text"`
}

// SendWhatsAppRequest combines text and photo sends internally, with a required
// Idempotency-Key (a lowercase UUID the app makes once per message and
// keeps durably until it knows the outcome). Exactly one of ChatID (an
// existing chat with CanSend, a group included) and To (one phone number,
// NormalizeWhatsAppNumber: a direct chat, new or existing) is set.
//
// The answer is 201 with the message once WhatsApp acknowledged it (sent or
// later), else 202 with it queued, sending, uncertain or failed. The same key with
// the same request returns the saved message and never sends again; with
// another request it is 422 idempotency_key_reused. Keys are per device and
// kept for WhatsAppIdempotencyTTL. An app that got no answer, a 5xx or a 503
// never assumes failure: it reads GET /v1/whatsapp/sends/{key}, which never
// sends. A 410 means the saved message is gone. It tells the app nothing
// about delivery and never licenses a resend.
type SendWhatsAppRequest struct {
	JPEG   []byte         `json:"jpeg,omitempty"`
	ChatID WhatsAppChatID `json:"chat_id,omitempty"`
	To     string         `json:"to,omitempty"`
	Text   string         `json:"text"`
}

// WhatsAppTarget is a checked send target: exactly one field set.
type WhatsAppTarget struct {
	ChatID WhatsAppChatID
	Number string // E.164
}

// Validate checks the request: both or neither of chat_id and to is
// invalid_field "to"; a malformed chat id "chat_id"; a number
// NormalizeWhatsAppNumber refuses "to"; text ValidateWhatsAppText refuses
// "text". It returns the target and the text as it will be sent.
func (r SendWhatsAppRequest) Validate() (WhatsAppTarget, string, *FieldError) {
	if (r.ChatID == "") == (r.To == "") {
		return WhatsAppTarget{}, "", fieldErr(ErrInvalidField, "to")
	}
	var t WhatsAppTarget
	if r.ChatID != "" {
		if !r.ChatID.Valid() {
			return WhatsAppTarget{}, "", fieldErr(ErrInvalidField, "chat_id")
		}
		t.ChatID = r.ChatID
	} else {
		n, ok := NormalizeWhatsAppNumber(r.To)
		if !ok {
			return WhatsAppTarget{}, "", fieldErr(ErrInvalidField, "to")
		}
		t.Number = n
	}
	if r.JPEG != nil {
		if t.ChatID == "" {
			return WhatsAppTarget{}, "", fieldErr(ErrInvalidField, "chat_id")
		}
		if fe := ValidateWhatsAppPhoto(r.JPEG); fe != nil {
			return WhatsAppTarget{}, "", fe
		}
		if r.Text == "" {
			return t, "", nil
		}
	}
	text, problem := ValidateWhatsAppText(r.Text)
	if problem != WhatsAppTextOK {
		return WhatsAppTarget{}, "", fieldErr(ErrInvalidField, "text")
	}
	return t, text, nil
}

// WhatsAppTextProblem is why ValidateWhatsAppText refused a text; the apps
// word their own message for each.
type WhatsAppTextProblem string

const (
	WhatsAppTextOK          WhatsAppTextProblem = ""
	WhatsAppTextEmpty       WhatsAppTextProblem = "empty"
	WhatsAppTextTooLong     WhatsAppTextProblem = "too_long"
	WhatsAppTextUnsupported WhatsAppTextProblem = "unsupported"
)

// ValidateWhatsAppText checks a text Link would send, in this order (vectors
// in testdata/whatsapp_rules.json, run by the Go, Kotlin and Swift code):
//
//  1. invalid UTF-8 (a lone surrogate in Kotlin) is unsupported;
//  2. CRLF and CR become LF;
//  3. a control character other than tab and LF (U+0000-U+001F, U+007F-
//     U+009F) or U+FFFD is unsupported;
//  4. a text of only White_Space characters (whatsAppSpace) is empty;
//  5. more than MaxWhatsAppTextChars Unicode scalar values is too_long.
//
// Emoji and every other character are fine. It returns the text to send:
// the input with its line endings normalised, nothing trimmed.
func ValidateWhatsAppText(raw string) (string, WhatsAppTextProblem) {
	if !utf8.ValidString(raw) {
		return "", WhatsAppTextUnsupported
	}
	norm := strings.ReplaceAll(raw, "\r\n", "\n")
	norm = strings.ReplaceAll(norm, "\r", "\n")
	blank, count := true, 0
	for _, r := range norm {
		if (r < 0x20 && r != '\t' && r != '\n') || (r >= 0x7f && r <= 0x9f) || r == 0xfffd {
			return "", WhatsAppTextUnsupported
		}
		if !whatsAppSpace(r) {
			blank = false
		}
		count++
	}
	if blank {
		return "", WhatsAppTextEmpty
	}
	if count > MaxWhatsAppTextChars {
		return "", WhatsAppTextTooLong
	}
	return norm, WhatsAppTextOK
}

// whatsAppSpace is Unicode's White_Space property (as Go's unicode.IsSpace),
// spelled out so the Kotlin and Swift ports match it exactly.
func whatsAppSpace(r rune) bool {
	switch r {
	case '\t', '\n', '\v', '\f', '\r', ' ', 0x85, 0xa0, 0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000:
		return true
	}
	return r >= 0x2000 && r <= 0x200a
}

// NormalizeWhatsAppNumber turns a number as typed or picked into E.164, for
// a new direct chat (vectors in testdata/whatsapp_rules.json):
//
//   - at most 32 bytes;
//   - a "(0)" (the trunk zero written after a country code) is dropped;
//     then spaces, no-break spaces (U+00A0), "-", ".", "/", "(" and ")"
//     are ignored;
//   - "+" may only come first; "00" first means "+"; a single "0" first is
//     a Dutch national number (+31 and the rest);
//   - a number without "+", "00" or "0" first is refused (no country);
//   - the result must be "+", a digit 1-9 and 7 to 14 more digits.
//
// Unlike calls and SMS there is no country or premium policy: WhatsApp
// itself says whether the number has an account (422
// whatsapp_not_on_whatsapp).
func NormalizeWhatsAppNumber(raw string) (string, bool) {
	if len(raw) > maxWhatsAppNumberInput || !utf8.ValidString(raw) {
		return "", false
	}
	s := strings.ReplaceAll(raw, "(0)", "")
	var b strings.Builder
	for _, r := range s {
		switch {
		case r == ' ' || r == 0xa0 || r == '-' || r == '.' || r == '/' || r == '(' || r == ')':
		case r == '+':
			if b.Len() != 0 {
				return "", false
			}
			b.WriteByte('+')
		case r >= '0' && r <= '9':
			b.WriteRune(r)
		default:
			return "", false
		}
	}
	n := b.String()
	switch {
	case strings.HasPrefix(n, "+"):
	case strings.HasPrefix(n, "00"):
		n = "+" + n[2:]
	case strings.HasPrefix(n, "0"):
		n = "+31" + n[1:]
	default:
		return "", false
	}
	if !ValidE164(n) {
		return "", false
	}
	return n, true
}

// ValidE164 reports whether s is a canonical E.164 number: "+", a digit 1-9
// and 7 to 14 more digits.
func ValidE164(s string) bool {
	if len(s) < 9 || len(s) > 16 || s[0] != '+' || s[1] < '1' || s[1] > '9' {
		return false
	}
	return allDigits(s[1:])
}

const maxWhatsAppNumberInput = 32

// ---------------------------------------------------------------------------
// Reading and typing

// WhatsAppReadRequest is POST /v1/whatsapp/chats/{chat_id}/read: every
// inbound message of the chat up to and including Through is read. When the phone echoes
// the message's CreatedSeq as ThroughSeq, ties use inbox arrival order.
// Older apps omit ThroughSeq and read the full timestamp. The answer is the chat (WhatsAppChatResponse) with its new Unread. Link sends
// WhatsApp read receipts for them (only to the owner's own devices while
// ReadReceipts is off) at once, or when it is connected again. A message of
// another chat is invalid_field "through"; an unknown one is 404 not_found.
// While paused it is 409 whatsapp_paused: nothing goes to WhatsApp, so
// nothing is marked read.
type WhatsAppReadRequest struct {
	Through    WhatsAppMessageID `json:"through"`
	ThroughSeq int64             `json:"through_seq,omitempty"`
}

// Validate checks the request on its own.
func (r WhatsAppReadRequest) Validate() *FieldError {
	if r.ThroughSeq < 0 {
		return fieldErr(ErrInvalidField, "through_seq")
	}
	if !r.Through.Valid() {
		return fieldErr(ErrInvalidField, "through")
	}
	return nil
}

// WhatsAppTypingState is a chat presence.
type WhatsAppTypingState string

const (
	WhatsAppTyping    WhatsAppTypingState = "typing"
	WhatsAppRecording WhatsAppTypingState = "recording" // recording a voice note (inbound only)
	WhatsAppStopped   WhatsAppTypingState = "stopped"
)

// AllWhatsAppTypingStates lists every WhatsAppTypingState.
var AllWhatsAppTypingStates = []WhatsAppTypingState{WhatsAppTyping, WhatsAppRecording, WhatsAppStopped}

// WhatsAppTypingRequest is PUT /v1/whatsapp/chats/{chat_id}/typing: typing
// or stopped (recording is invalid_field "state"). The answer is 204 even
// when Link cannot pass it on (paused, disconnected): typing is best
// effort. The app sends typing at most every WhatsAppTypingRefresh while
// the person types, and stopped when they stop or send; Link stops by
// itself after WhatsAppTypingTTL without a refresh.
type WhatsAppTypingRequest struct {
	State WhatsAppTypingState `json:"state"`
}

// Validate checks the request.
func (r WhatsAppTypingRequest) Validate() *FieldError {
	if r.State != WhatsAppTyping && r.State != WhatsAppStopped {
		return fieldErr(ErrInvalidField, "state")
	}
	return nil
}

// WhatsAppTypingEvent is someone typing in a chat (the typing of a whatsapp
// event). ExpiresAt is when the apps stop showing it without a newer one.
type WhatsAppTypingEvent struct {
	ChatID WhatsAppChatID      `json:"chat_id"`
	State  WhatsAppTypingState `json:"state"`
	// SenderName is who types in a group, when known.
	SenderName string    `json:"sender_name,omitempty"`
	ExpiresAt  time.Time `json:"expires_at"`
}

// Validate checks a typing event.
func (e WhatsAppTypingEvent) Validate() *FieldError {
	if !e.ChatID.Valid() {
		return fieldErr(ErrInvalidField, "chat_id")
	}
	if !containsValue(AllWhatsAppTypingStates, e.State) {
		return fieldErr(ErrInvalidField, "state")
	}
	if e.SenderName != "" && !validText(e.SenderName, MaxWhatsAppNameChars) {
		return fieldErr(ErrInvalidField, "sender_name")
	}
	if e.ExpiresAt.IsZero() {
		return fieldErr(ErrInvalidField, "expires_at")
	}
	return nil
}

// ---------------------------------------------------------------------------
// Search and lookup

// WhatsAppSearchRequest is POST /v1/whatsapp/search: the query is in the
// body so it never lands in a URL or an access log. It is checked and
// matched as in history search (HistorySearchRequest: 1 to
// MaxHistorySearchQueryRunes characters, case and diacritics ignored,
// anywhere in a word). Before is the NextBefore of the previous page.
type WhatsAppSearchRequest struct {
	Query  string  `json:"query"`
	Before *string `json:"before,omitempty"`
}

// WhatsAppSearch is a checked WhatsAppSearchRequest.
type WhatsAppSearch struct {
	Matcher HistoryTextMatcher
	Before  *WhatsAppPageCursor
}

// Validate checks the request: invalid_field "query" or "before".
func (r WhatsAppSearchRequest) Validate() (WhatsAppSearch, *FieldError) {
	q := strings.TrimSpace(r.Query)
	if !validText(q, MaxHistorySearchQueryRunes) {
		return WhatsAppSearch{}, fieldErr(ErrInvalidField, "query")
	}
	m := NewHistoryTextMatcher(q)
	if m.Empty() {
		return WhatsAppSearch{}, fieldErr(ErrInvalidField, "query")
	}
	out := WhatsAppSearch{Matcher: m}
	if r.Before != nil {
		c, ok := ParseWhatsAppPageCursor(*r.Before, whatsAppMessageIDPrefix)
		if !ok || c.CreatedSeq != 0 {
			return WhatsAppSearch{}, fieldErr(ErrInvalidField, "before")
		}
		out.Before = &c
	}
	return out, nil
}

// WhatsAppSearchHit is one search result: a chat whose name or number
// matched (Message absent, first page only, at most WhatsAppSearchPageSize),
// or a message whose text matched, with its chat.
type WhatsAppSearchHit struct {
	Chat    WhatsAppChat     `json:"chat"`
	Message *WhatsAppMessage `json:"message,omitempty"`
}

// WhatsAppSearchResponse is the 200 answer to POST /v1/whatsapp/search:
// chat hits first, then message hits newest first, WhatsAppSearchPageSize a
// page. NextBefore pages the message hits.
type WhatsAppSearchResponse struct {
	Hits       []WhatsAppSearchHit `json:"hits"`
	NextBefore string              `json:"next_before,omitempty"`
}

// Validate checks a page of hits: an array (never null), chat hits first,
// message hits in their chats newest first, NextBefore the cursor of the
// last message hit.
func (r WhatsAppSearchResponse) Validate() *FieldError {
	if r.Hits == nil {
		return fieldErr(ErrInvalidField, "hits")
	}
	ms := []WhatsAppMessage{}
	for _, h := range r.Hits {
		if fe := h.Chat.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "hits.chat." + fe.Field}
		}
		if h.Message == nil {
			if len(ms) > 0 {
				return fieldErr(ErrInvalidField, "hits")
			}
			continue
		}
		if h.Message.ChatID != h.Chat.ChatID {
			return fieldErr(ErrInvalidField, "hits.message.chat_id")
		}
		ms = append(ms, *h.Message)
	}
	if fe := validateWhatsAppMessageList(ms, r.NextBefore, nil); fe != nil {
		return &FieldError{Code: fe.Code, Field: "hits." + fe.Field}
	}
	return nil
}

// WhatsAppLookupRequest is POST /v1/whatsapp/lookup: is one number, typed
// or picked by the person, on WhatsApp? One number a request, strictly
// rate limited (WhatsAppLookupPerDevice): never a contact book. The number
// goes in the body, never in a URL.
type WhatsAppLookupRequest struct {
	To string `json:"to"`
}

// Validate checks the request and returns the number in E.164.
func (r WhatsAppLookupRequest) Validate() (string, *FieldError) {
	n, ok := NormalizeWhatsAppNumber(r.To)
	if !ok {
		return "", fieldErr(ErrInvalidField, "to")
	}
	return n, nil
}

// WhatsAppLookupResponse is the 200 answer: OnWhatsApp, and the existing
// direct chat with the number when Link holds one.
type WhatsAppLookupResponse struct {
	OnWhatsApp bool          `json:"on_whatsapp"`
	Chat       *WhatsAppChat `json:"chat,omitempty"`
}

// Validate checks the answer: a chat only for a number on WhatsApp, and
// only a direct one.
func (r WhatsAppLookupResponse) Validate() *FieldError {
	if r.Chat == nil {
		return nil
	}
	if fe := r.Chat.Validate(); fe != nil {
		return &FieldError{Code: fe.Code, Field: "chat." + fe.Field}
	}
	if !r.OnWhatsApp || r.Chat.Kind != WhatsAppChatDirect {
		return fieldErr(ErrInvalidField, "chat")
	}
	return nil
}

// ---------------------------------------------------------------------------
// Changes and the event stream

// WhatsAppChanges is GET /v1/whatsapp/changes?since=<cursor>: every chat
// and message whose Version is after the cursor, as they are now, and the
// ids of those removed since (deleted for the owner on the primary, a deleted
// or cleared chat). At most ?limit= records a page; More says there are
// further changes: ask again at once with Cursor. Removed ids never come
// back. A cursor of another store (Link was linked again) or older than
// WhatsAppChangesRetention is 410 whatsapp_resync_required: the app drops
// what it holds of WhatsApp and reads the chats again.
type WhatsAppChanges struct {
	Chats             []WhatsAppChat      `json:"chats"`
	Messages          []WhatsAppMessage   `json:"messages"`
	RemovedChatIDs    []WhatsAppChatID    `json:"removed_chat_ids"`
	RemovedMessageIDs []WhatsAppMessageID `json:"removed_message_ids"`
	Cursor            string              `json:"cursor"`
	More              bool                `json:"more"`
}

// Validate checks a changes page: arrays (never null) of valid records, a
// valid cursor, and no record past the cursor.
func (c WhatsAppChanges) Validate() *FieldError {
	cur, ok := ParseWhatsAppChangesCursor(c.Cursor)
	if !ok {
		return fieldErr(ErrInvalidField, "cursor")
	}
	if c.Chats == nil || c.Messages == nil || c.RemovedChatIDs == nil || c.RemovedMessageIDs == nil {
		return fieldErr(ErrInvalidField, "chats")
	}
	for _, ch := range c.Chats {
		if fe := ch.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "chats." + fe.Field}
		}
		if ch.Version > cur.Seq {
			return fieldErr(ErrInvalidField, "chats.version")
		}
	}
	for _, m := range c.Messages {
		if fe := m.Validate(); fe != nil {
			return &FieldError{Code: fe.Code, Field: "messages." + fe.Field}
		}
		if m.Version > cur.Seq {
			return fieldErr(ErrInvalidField, "messages.version")
		}
	}
	for _, id := range c.RemovedChatIDs {
		if !id.Valid() {
			return fieldErr(ErrInvalidField, "removed_chat_ids")
		}
	}
	for _, id := range c.RemovedMessageIDs {
		if !id.Valid() {
			return fieldErr(ErrInvalidField, "removed_message_ids")
		}
	}
	return nil
}

// WhatsAppEventKind is the kind of a whatsapp event.
type WhatsAppEventKind string

const (
	WhatsAppEventStatus  WhatsAppEventKind = "status"  // Status
	WhatsAppEventChat    WhatsAppEventKind = "chat"    // ChatID
	WhatsAppEventMessage WhatsAppEventKind = "message" // MessageID
	WhatsAppEventRemoved WhatsAppEventKind = "removed" // RemovedChatIDs, RemovedMessageIDs
	WhatsAppEventTyping  WhatsAppEventKind = "typing"  // Typing
)

// AllWhatsAppEventKinds lists every WhatsAppEventKind.
var AllWhatsAppEventKinds = []WhatsAppEventKind{
	WhatsAppEventStatus, WhatsAppEventChat, WhatsAppEventMessage, WhatsAppEventRemoved, WhatsAppEventTyping,
}

// WhatsAppEvent is the data of the whatsapp event (EventWhatsApp) that
// every enabled device's open streams get: exactly the field Kind names.
// Chat and message events carry only opaque IDs. Coalesce hints and
// fetch the records via changes. Events are never replayed. An app
// that reconnects reads GET /v1/whatsapp/status and GET
// /v1/whatsapp/changes?since=<its cursor>. Versions make repeats harmless.
// Older apps ignore the event.
type WhatsAppEvent struct {
	Kind              WhatsAppEventKind    `json:"kind"`
	Status            *WhatsAppStatus      `json:"status,omitempty"`
	ChatID            WhatsAppChatID       `json:"chat_id,omitempty"`
	MessageID         WhatsAppMessageID    `json:"message_id,omitempty"`
	RemovedChatIDs    []WhatsAppChatID     `json:"removed_chat_ids,omitempty"`
	RemovedMessageIDs []WhatsAppMessageID  `json:"removed_message_ids,omitempty"`
	Typing            *WhatsAppTypingEvent `json:"typing,omitempty"`
}

// Validate checks an event: its kind and exactly that kind's field.
func (e WhatsAppEvent) Validate() *FieldError {
	has := map[WhatsAppEventKind]bool{
		WhatsAppEventStatus:  e.Status != nil,
		WhatsAppEventChat:    e.ChatID != "",
		WhatsAppEventMessage: e.MessageID != "",
		WhatsAppEventRemoved: len(e.RemovedChatIDs)+len(e.RemovedMessageIDs) > 0,
		WhatsAppEventTyping:  e.Typing != nil,
	}
	if !containsValue(AllWhatsAppEventKinds, e.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	for k, set := range has {
		if set != (k == e.Kind) {
			return fieldErr(ErrInvalidField, string(k))
		}
	}
	switch e.Kind {
	case WhatsAppEventStatus:
		return e.Status.Validate()
	case WhatsAppEventChat:
		if !e.ChatID.Valid() {
			return fieldErr(ErrInvalidField, "chat_id")
		}
	case WhatsAppEventMessage:
		if !e.MessageID.Valid() {
			return fieldErr(ErrInvalidField, "message_id")
		}
	case WhatsAppEventTyping:
		return e.Typing.Validate()
	}
	for _, id := range e.RemovedChatIDs {
		if !id.Valid() {
			return fieldErr(ErrInvalidField, "removed_chat_ids")
		}
	}
	for _, id := range e.RemovedMessageIDs {
		if !id.Valid() {
			return fieldErr(ErrInvalidField, "removed_message_ids")
		}
	}
	return nil
}

// ---------------------------------------------------------------------------
// Cursors and query parsing

// WhatsAppChatNewer reports whether chat (aAt, a) comes before (bAt, b) in
// the chat list: newer last_activity_at first (millisecond precision), then
// chat id descending.
func WhatsAppChatNewer(aAt time.Time, a WhatsAppChatID, bAt time.Time, b WhatsAppChatID) bool {
	return whatsAppNewer(aAt, string(a), bAt, string(b))
}

// WhatsAppMessageNewer reports whether message (aAt, a) comes before (bAt,
// b) in a legacy page or search hits: newer created_at first, then
// message id descending.
func WhatsAppMessageNewer(aAt time.Time, a WhatsAppMessageID, bAt time.Time, b WhatsAppMessageID) bool {
	return whatsAppNewer(aAt, string(a), bAt, string(b))
}

func whatsAppNewer(aAt time.Time, a string, bAt time.Time, b string) bool {
	am, bm := aAt.UnixMilli(), bAt.UnixMilli()
	if am != bm {
		return am > bm
	}
	return a > b
}

// WhatsAppPageCursor marks the last entry of a page of chats (ID a chat
// id) or of messages and search hits (ID a message id).
type WhatsAppPageCursor struct {
	At         time.Time
	ID         string
	CreatedSeq int64 // Message pages only. Survives deletion of the cursor row.
}

const maxWhatsAppCursorLength = 96

// String encodes the cursor as unpadded base64url of "<unix ms>.<id>[.<sequence>]".
func (c WhatsAppPageCursor) String() string {
	raw := strconv.FormatInt(c.At.UnixMilli(), 10) + "." + c.ID
	if c.CreatedSeq > 0 {
		raw += "." + strconv.FormatInt(c.CreatedSeq, 10)
	}
	return base64.RawURLEncoding.EncodeToString([]byte(raw))
}

// After compares chat, search and legacy cursors using the ID tie-break.
func (c WhatsAppPageCursor) After(at time.Time, id string) bool {
	return whatsAppNewer(c.At, c.ID, at, id)
}

// ParseWhatsAppPageCursor decodes a page cursor whose id has prefix (a
// chat's "wc_" or a message's "wm_").
func ParseWhatsAppPageCursor(s, prefix string) (WhatsAppPageCursor, bool) {
	if s == "" || len(s) > maxWhatsAppCursorLength {
		return WhatsAppPageCursor{}, false
	}
	raw, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return WhatsAppPageCursor{}, false
	}
	msText, rest, ok := strings.Cut(string(raw), ".")
	id, seq, hasSeq := strings.Cut(rest, ".")
	if !ok || !allDigits(msText) || len(msText) > 15 || !validPrefixedHex(id, prefix) {
		return WhatsAppPageCursor{}, false
	}
	ms, err := strconv.ParseInt(msText, 10, 64)
	if err != nil {
		return WhatsAppPageCursor{}, false
	}
	c := WhatsAppPageCursor{At: time.UnixMilli(ms).UTC(), ID: id}
	if hasSeq {
		c.CreatedSeq, err = strconv.ParseInt(seq, 10, 64)
		if prefix != whatsAppMessageIDPrefix || err != nil || c.CreatedSeq <= 0 {
			return WhatsAppPageCursor{}, false
		}
	}
	if c.String() != s {
		return WhatsAppPageCursor{}, false
	}
	return c, true
}

// WhatsAppChangesCursor is a position in a store's change sequence: the
// store's epoch and the last change seen (0 for none).
type WhatsAppChangesCursor struct {
	Epoch string
	Seq   int64
}

// String encodes the cursor: unpadded base64url of "<epoch>.<seq>". Apps
// treat it as opaque.
func (c WhatsAppChangesCursor) String() string {
	return base64.RawURLEncoding.EncodeToString([]byte(c.Epoch + "." + strconv.FormatInt(c.Seq, 10)))
}

// ParseWhatsAppChangesCursor decodes a changes cursor. A well-formed cursor
// of another epoch is the caller's 410 whatsapp_resync_required, not a
// parse failure.
func ParseWhatsAppChangesCursor(s string) (WhatsAppChangesCursor, bool) {
	if s == "" || len(s) > maxWhatsAppCursorLength {
		return WhatsAppChangesCursor{}, false
	}
	raw, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return WhatsAppChangesCursor{}, false
	}
	epoch, seqText, ok := strings.Cut(string(raw), ".")
	if !ok || len(epoch) != WhatsAppEpochLength || !isLowerHexString(epoch) || !allDigits(seqText) || len(seqText) > 18 {
		return WhatsAppChangesCursor{}, false
	}
	seq, err := strconv.ParseInt(seqText, 10, 64)
	if err != nil {
		return WhatsAppChangesCursor{}, false
	}
	c := WhatsAppChangesCursor{Epoch: epoch, Seq: seq}
	if c.String() != s {
		return WhatsAppChangesCursor{}, false
	}
	return c, true
}

// WhatsApp query parameters.
const (
	WhatsAppParamLimit  = "limit"
	WhatsAppParamBefore = "before"
	WhatsAppParamSince  = "since"
)

// WhatsAppPageQuery is the parsed query of GET /v1/whatsapp/chats and GET
// /v1/whatsapp/chats/{chat_id}/messages.
type WhatsAppPageQuery struct {
	Limit  int
	Before *WhatsAppPageCursor
}

// ParseWhatsAppChatsQuery validates GET /v1/whatsapp/chats's query.
func ParseWhatsAppChatsQuery(q url.Values) (WhatsAppPageQuery, *FieldError) {
	return parseWhatsAppPageQuery(q, whatsAppChatIDPrefix)
}

// ParseWhatsAppMessagesQuery validates GET .../messages's query.
func ParseWhatsAppMessagesQuery(q url.Values) (WhatsAppPageQuery, *FieldError) {
	return parseWhatsAppPageQuery(q, whatsAppMessageIDPrefix)
}

func parseWhatsAppPageQuery(q url.Values, prefix string) (WhatsAppPageQuery, *FieldError) {
	for name := range q {
		if name != WhatsAppParamLimit && name != WhatsAppParamBefore {
			return WhatsAppPageQuery{}, &FieldError{Code: ErrBadRequest}
		}
	}
	limit, fe := parseWhatsAppLimit(q, DefaultWhatsAppPageLimit, MaxWhatsAppPageLimit)
	if fe != nil {
		return WhatsAppPageQuery{}, fe
	}
	out := WhatsAppPageQuery{Limit: limit}
	if vs, ok := q[WhatsAppParamBefore]; ok {
		if len(vs) != 1 {
			return WhatsAppPageQuery{}, fieldErr(ErrInvalidField, WhatsAppParamBefore)
		}
		c, ok := ParseWhatsAppPageCursor(vs[0], prefix)
		if !ok {
			return WhatsAppPageQuery{}, fieldErr(ErrInvalidField, WhatsAppParamBefore)
		}
		out.Before = &c
	}
	return out, nil
}

// WhatsAppChangesQuery is the parsed query of GET /v1/whatsapp/changes.
type WhatsAppChangesQuery struct {
	Since WhatsAppChangesCursor
	Limit int
}

// ParseWhatsAppChangesQuery validates GET /v1/whatsapp/changes's query:
// since is required (invalid_field "since").
func ParseWhatsAppChangesQuery(q url.Values) (WhatsAppChangesQuery, *FieldError) {
	for name := range q {
		if name != WhatsAppParamLimit && name != WhatsAppParamSince {
			return WhatsAppChangesQuery{}, &FieldError{Code: ErrBadRequest}
		}
	}
	vs := q[WhatsAppParamSince]
	if len(vs) != 1 {
		return WhatsAppChangesQuery{}, fieldErr(ErrInvalidField, WhatsAppParamSince)
	}
	c, ok := ParseWhatsAppChangesCursor(vs[0])
	if !ok {
		return WhatsAppChangesQuery{}, fieldErr(ErrInvalidField, WhatsAppParamSince)
	}
	limit, fe := parseWhatsAppLimit(q, DefaultWhatsAppChangesLimit, MaxWhatsAppChangesLimit)
	if fe != nil {
		return WhatsAppChangesQuery{}, fe
	}
	return WhatsAppChangesQuery{Since: c, Limit: limit}, nil
}

func parseWhatsAppLimit(q url.Values, def, max int) (int, *FieldError) {
	vs, ok := q[WhatsAppParamLimit]
	if !ok {
		return def, nil
	}
	if len(vs) != 1 || len(vs[0]) > 4 || !allDigits(vs[0]) {
		return 0, fieldErr(ErrInvalidField, WhatsAppParamLimit)
	}
	n, err := strconv.Atoi(vs[0])
	if err != nil || n < 1 || n > max {
		return 0, fieldErr(ErrInvalidField, WhatsAppParamLimit)
	}
	return n, nil
}

// ---------------------------------------------------------------------------
// Limits and timing

const (
	// MaxWhatsAppTextChars caps a text Link sends, in Unicode scalar
	// values; with any characters it fits MaxRequestBodyBytes.
	MaxWhatsAppTextChars = 1000
	// MaxWhatsAppStoredTextChars caps the text Link keeps of an inbound
	// message (WhatsAppMessage.Truncated beyond it).
	MaxWhatsAppStoredTextChars = 4096
	// MaxWhatsAppNameChars caps chat, sender and device names.
	MaxWhatsAppNameChars = 100
	// MaxWhatsAppLinkCodeBytes caps a QR code's text.
	MaxWhatsAppLinkCodeBytes = 512
	// MaxWhatsAppChats and MaxWhatsAppMessages bound the encrypted store;
	// past them the chats and messages with the oldest activity go first.
	MaxWhatsAppChats    = 1000
	MaxWhatsAppMessages = 20000
	// WhatsAppRetention is how long Link keeps a message.
	WhatsAppRetention = 90 * 24 * time.Hour
	// DefaultWhatsAppPageLimit and MaxWhatsAppPageLimit are ?limit= of the
	// chat and message lists.
	DefaultWhatsAppPageLimit = 50
	MaxWhatsAppPageLimit     = 200
	// DefaultWhatsAppChangesLimit and MaxWhatsAppChangesLimit are ?limit=
	// of the changes feed, in records.
	DefaultWhatsAppChangesLimit = 200
	MaxWhatsAppChangesLimit     = 500
	// WhatsAppChangesRetention is how long a changes cursor stays good
	// (and removed ids are remembered).
	WhatsAppChangesRetention = 7 * 24 * time.Hour
	// WhatsAppSearchPageSize is the page size of search hits.
	WhatsAppSearchPageSize = 20
	// WhatsAppIdempotencyTTL is how long a send's key is remembered, per
	// device, also across restarts.
	WhatsAppIdempotencyTTL = 7 * 24 * time.Hour
	// WhatsAppSendAckWait is how long POST /v1/whatsapp/messages waits for
	// WhatsApp's acknowledgement before it answers 202.
	WhatsAppSendAckWait = 10 * time.Second
	// WhatsAppSendTimeout: a message sending this long without an
	// acknowledgement becomes uncertain.
	WhatsAppSendTimeout = 60 * time.Second
	// WhatsAppTypingTTL: Link stops a typing state (its own and others')
	// this long after the last refresh.
	WhatsAppTypingTTL = 15 * time.Second
	// WhatsAppTypingRefresh is the shortest time between two typing
	// requests of one app for one chat.
	WhatsAppTypingRefresh = 5 * time.Second
	// WhatsAppLinkCodeMargin: POST /v1/whatsapp/link hands out the current
	// QR code only while it has this much left.
	WhatsAppLinkCodeMargin = 5 * time.Second
	// WhatsAppPushTTL is how long a whatsapp.received push may wait.
	WhatsAppPushTTL = 10 * time.Minute
	// WhatsAppPushInterval: at most one whatsapp.received per chat and
	// phone in this time; a later message in the chat is in the same
	// notification.
	WhatsAppPushInterval = 30 * time.Second
	// WhatsAppPushMaxAge: a message older than this when Link gets it
	// (history WhatsApp hands over) is never pushed.
	WhatsAppPushMaxAge = 24 * time.Hour
)

// WhatsApp rate limits, persisted like the others. The server checks them
// after validation and before WhatsApp; a refusal is 429 rate_limited.
var (
	// WhatsAppSendPerDevice limits POST /v1/whatsapp/messages per device
	// (replays of a saved key are not counted).
	WhatsAppSendPerDevice = []RateLimit{{Count: 10, Window: time.Minute}, {Count: 100, Window: time.Hour}}
	// WhatsAppSendGlobal limits sends across all devices.
	WhatsAppSendGlobal = []RateLimit{{Count: 200, Window: time.Hour}, {Count: 500, Window: 24 * time.Hour}}
	// WhatsAppLookupPerDevice limits POST /v1/whatsapp/lookup per device,
	// and sends to a number without a chat count towards it too.
	WhatsAppLookupPerDevice = []RateLimit{{Count: 5, Window: time.Minute}, {Count: 20, Window: time.Hour}}
	// WhatsAppLookupGlobal limits lookups across all devices.
	WhatsAppLookupGlobal = []RateLimit{{Count: 50, Window: 24 * time.Hour}}
	// WhatsAppLinkPerDevice limits POST /v1/whatsapp/link per device.
	WhatsAppLinkPerDevice = []RateLimit{{Count: 30, Window: time.Hour}}
	// WhatsAppSuggestionsPerDevice bounds demand for optional cloud replies.
	WhatsAppSuggestionsPerDevice = []RateLimit{{Count: 20, Window: time.Minute}, {Count: 200, Window: time.Hour}}
	// WhatsAppSearchPerDevice limits POST /v1/whatsapp/search per device.
	WhatsAppSearchPerDevice = []RateLimit{{Count: 30, Window: time.Minute}}
)

// ---------------------------------------------------------------------------
// Push (whatsapp.received, section 5.8)

// WhatsAppAlertTitle and WhatsAppAlertBody are the APNs alert of a
// whatsapp.received push: fixed, never a name, number or text.
const (
	WhatsAppAlertTitle = "New WhatsApp message"
	WhatsAppAlertBody  = "Open Link to read it."
)

// APNsAlertThreadWhatsApp groups WhatsApp notifications on the iPhone.
const APNsAlertThreadWhatsApp = "whatsapp"

// NewWhatsAppReceivedPush builds the whatsapp.received push for a new
// inbound message in chat at now. It carries only the chat id.
func NewWhatsAppReceivedPush(chat WhatsAppChatID, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushWhatsAppReceived,
		ChatID:    chat,
		ExpiresAt: now.Add(WhatsAppPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}
