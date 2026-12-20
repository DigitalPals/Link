package main

import (
	"errors"
	"time"

	"go.mau.fi/whatsmeow/types"
)

const (
	// maxProtocolTextBytes bounds a single outbound text payload at the
	// protocol layer (WhatsApp's wire limit is ~65 KiB).
	maxProtocolTextBytes = 65536

	// maxProtocolMessageIDBytes bounds caller-supplied Whatsmeow message IDs.
	maxProtocolMessageIDBytes = 128

	// maxMessageUnwrapDepth guards read-only wrapper traversal against cycles
	// or pathologically nested FutureProofMessage envelopes.
	maxMessageUnwrapDepth = 8
)

// protocolErrorCode is the closed set of sanitized, non-leaky error codes
// returned by the internal WhatsApp protocol adapter.
type protocolErrorCode string

const (
	protoErrNotReady               protocolErrorCode = "not_ready"
	protoErrAccountMismatch        protocolErrorCode = "account_mismatch"
	protoErrUnsupportedClient      protocolErrorCode = "unsupported_client"
	protoErrInvalidTarget          protocolErrorCode = "invalid_target"
	protoErrInvalidMessage         protocolErrorCode = "invalid_message"
	protoErrRecipientNotOnWhatsApp protocolErrorCode = "recipient_not_on_whatsapp"
	protoErrNotGroupMember         protocolErrorCode = "not_group_member"
	protoErrGroupNotFound          protocolErrorCode = "group_not_found"
	protoErrGroupSendNotAllowed    protocolErrorCode = "group_send_not_allowed"
	protoErrGroupSuspended         protocolErrorCode = "group_suspended"
	protoErrNotLinkedDevice        protocolErrorCode = "not_linked_device"
	protoErrSendUncertain          protocolErrorCode = "send_uncertain"
	protoErrServerRejected         protocolErrorCode = "server_rejected"
	protoErrTimeout                protocolErrorCode = "timeout"
	protoErrDisconnected           protocolErrorCode = "disconnected"
	protoErrLookupFailed           protocolErrorCode = "lookup_failed"
	protoErrMarkReadFailed         protocolErrorCode = "mark_read_failed"
	protoErrPresenceFailed         protocolErrorCode = "presence_failed"
	protoErrLogoutFailed           protocolErrorCode = "logout_failed"
	protoErrStoreFailed            protocolErrorCode = "store_failed"
	protoErrDisappearingUnknown    protocolErrorCode = "disappearing_unknown"
)

// protocolError carries only a closed error code and pre-send certainty flag.
// It never wraps raw upstream error strings, JIDs, phone numbers, or text.
type protocolError struct {
	Code            protocolErrorCode
	DefinitePreSend bool
}

func (e *protocolError) Error() string {
	return string(e.Code)
}

func (e *protocolError) Is(target error) bool {
	other, ok := target.(*protocolError)
	if !ok || other == nil {
		return false
	}
	return e.Code == other.Code
}

var (
	errProtoNotReady               = &protocolError{Code: protoErrNotReady}
	errProtoAccountMismatch        = &protocolError{Code: protoErrAccountMismatch}
	errProtoUnsupportedClient      = &protocolError{Code: protoErrUnsupportedClient}
	errProtoInvalidTarget          = &protocolError{Code: protoErrInvalidTarget}
	errProtoInvalidMessage         = &protocolError{Code: protoErrInvalidMessage}
	errProtoRecipientNotOnWhatsApp = &protocolError{Code: protoErrRecipientNotOnWhatsApp}
	errProtoNotGroupMember         = &protocolError{Code: protoErrNotGroupMember}
	errProtoGroupNotFound          = &protocolError{Code: protoErrGroupNotFound}
	errProtoGroupSendNotAllowed    = &protocolError{Code: protoErrGroupSendNotAllowed}
	errProtoGroupSuspended         = &protocolError{Code: protoErrGroupSuspended}
	errProtoNotLinkedDevice        = &protocolError{Code: protoErrNotLinkedDevice}
	errProtoSendUncertain          = &protocolError{Code: protoErrSendUncertain}
	errProtoServerRejected         = &protocolError{Code: protoErrServerRejected}
	errProtoTimeout                = &protocolError{Code: protoErrTimeout}
	errProtoDisconnected           = &protocolError{Code: protoErrDisconnected}
	errProtoLookupFailed           = &protocolError{Code: protoErrLookupFailed}
	errProtoMarkReadFailed         = &protocolError{Code: protoErrMarkReadFailed}
	errProtoPresenceFailed         = &protocolError{Code: protoErrPresenceFailed}
	errProtoLogoutFailed           = &protocolError{Code: protoErrLogoutFailed}
	errProtoStoreFailed            = &protocolError{Code: protoErrStoreFailed}
)

func newProtocolError(code protocolErrorCode, definitePreSend bool) *protocolError {
	return &protocolError{
		Code:            code,
		DefinitePreSend: definitePreSend,
	}
}

func asProtocolError(err error) (*protocolError, bool) {
	var pe *protocolError
	if errors.As(err, &pe) {
		return pe, true
	}
	return nil, false
}

func isDefiniteProtocolPreSendError(err error) bool {
	pe, ok := asProtocolError(err)
	return ok && pe.DefinitePreSend
}

// ProtocolChatKind classifies an eligible WhatsApp chat target.
type ProtocolChatKind string

const (
	ProtocolChatDirect ProtocolChatKind = "direct"
	ProtocolChatGroup  ProtocolChatKind = "group"
)

// ProtocolPeerIdentity preserves private internal WhatsApp identities for a
// direct peer or group participant so private storage can unify aliases.
// E164 is derived exclusively from a verified DefaultUserServer phone-number
// JID and is never populated from a HiddenUserServer LID.
type ProtocolPeerIdentity struct {
	RawJID  types.JID
	PN      types.JID
	LID     types.JID
	E164    string
	Aliases []types.JID
	IsSelf  bool
}

// ProtocolChatIdentity identifies a direct or group conversation and its known
// non-AD JID aliases for private storage.
type ProtocolChatIdentity struct {
	Kind       ProtocolChatKind
	RawJID     types.JID
	Peer       ProtocolPeerIdentity
	GroupJID   types.JID
	Aliases    []types.JID
	IsSelfChat bool
}

// ProtocolIdentityMapping represents a verified LID <-> PN pair observed in an
// event or protocol response.
type ProtocolIdentityMapping struct {
	LID types.JID
	PN  types.JID
}

// ProtocolContactName contains locally cached WhatsApp names from whatsmeow's
// device store.
type ProtocolContactName struct {
	Found         bool
	FullName      string
	FirstName     string
	PushName      string
	BusinessName  string
	RedactedPhone string
	DisplayName   string
}

// ProtocolGroupSendDenyReason explains why sending to a group is ineligible.
type ProtocolGroupSendDenyReason string

const (
	ProtocolGroupSendAllowed         ProtocolGroupSendDenyReason = ""
	ProtocolGroupDenyInvalidTarget   ProtocolGroupSendDenyReason = "invalid_target"
	ProtocolGroupDenyNotMember       ProtocolGroupSendDenyReason = "not_member"
	ProtocolGroupDenyAnnounceOnly    ProtocolGroupSendDenyReason = "announce_only"
	ProtocolGroupDenySuspended       ProtocolGroupSendDenyReason = "suspended"
	ProtocolGroupDenyCommunityParent ProtocolGroupSendDenyReason = "community_parent"
)

// ProtocolGroupParticipant holds a group member's resolved internal identity
// and admin flags.
type ProtocolGroupParticipant struct {
	Identity      ProtocolPeerIdentity
	IsAdmin       bool
	IsSuperAdmin  bool
	RedactedPhone string
}

// ProtocolGroupMetadata holds group metadata and send-eligibility checks for a
// WhatsApp group chat.
type ProtocolGroupMetadata struct {
	JID                   types.JID
	Name                  string
	Topic                 string
	AddressingMode        types.AddressingMode
	IsAnnounceOnly        bool
	IsLocked              bool
	IsEphemeral           bool
	DisappearingTimerSecs uint32
	IsSuspended           bool
	IsCommunityParent     bool
	IsDefaultSubGroup     bool
	ParticipantCount      int
	Participants          []ProtocolGroupParticipant
	// RosterComplete: Participants holds every member WhatsApp listed and
	// the group's size, each resolved, none sharing an address. Only then
	// can receipts ever prove that every member got a message.
	RosterComplete   bool
	SelfIsMember     bool
	SelfIsAdmin      bool
	CanSend          bool
	CannotSendReason ProtocolGroupSendDenyReason
	IdentityMappings []ProtocolIdentityMapping
}

// ProtocolContentKind is the closed set of extracted content/placeholder types.
type ProtocolContentKind string

const (
	ProtocolContentText        ProtocolContentKind = "text"
	ProtocolContentImage       ProtocolContentKind = "image"
	ProtocolContentVideo       ProtocolContentKind = "video"
	ProtocolContentGIF         ProtocolContentKind = "gif"
	ProtocolContentVideoNote   ProtocolContentKind = "video_note"
	ProtocolContentVoiceNote   ProtocolContentKind = "voice_note"
	ProtocolContentAudio       ProtocolContentKind = "audio"
	ProtocolContentDocument    ProtocolContentKind = "document"
	ProtocolContentSticker     ProtocolContentKind = "sticker"
	ProtocolContentLocation    ProtocolContentKind = "location"
	ProtocolContentContact     ProtocolContentKind = "contact"
	ProtocolContentPoll        ProtocolContentKind = "poll"
	ProtocolContentEvent       ProtocolContentKind = "event"
	ProtocolContentAlbum       ProtocolContentKind = "album"
	ProtocolContentCall        ProtocolContentKind = "call"
	ProtocolContentViewOnce    ProtocolContentKind = "view_once"
	ProtocolContentUnavailable ProtocolContentKind = "unavailable"
	ProtocolContentUnsupported ProtocolContentKind = "unsupported"
)

// ProtocolMessageContent holds extracted text/caption or safe placeholder data.
// Media URLs, thumbnails, and view-once bodies are never extracted. The one
// exception is Photo: the download reference of an ordinary photo (never a
// view-once or spoiler one), kept only in the encrypted store.
type ProtocolMessageContent struct {
	Kind                       ProtocolContentKind
	Text                       string
	Caption                    string
	FileName                   string
	MimeType                   string
	DurationSeconds            uint32
	IsViewOnce                 bool
	IsEphemeral                bool
	EphemeralExpirationSeconds uint32
	IsForwarded                bool
	IsSpoiler                  bool
	ReplyToMessageID           types.MessageID
	ReplyToSender              ProtocolPeerIdentity
	UnavailableReason          string
	Photo                      *ProtocolPhotoRef
}

// ProtocolPhotoRef is what Link needs to download one ordinary photo on
// demand: WhatsApp's media path, the media key and both hashes, which
// WhatsApp's download checks. It is never logged and never leaves the
// encrypted store.
type ProtocolPhotoRef struct {
	DirectPath    string
	MediaKey      []byte
	FileSHA256    []byte
	FileEncSHA256 []byte
	FileLength    uint64
	Mimetype      string
}

// IsPlaceholder reports whether this message should be represented as a
// non-text placeholder pointing the user to the primary phone.
func (c ProtocolMessageContent) IsPlaceholder() bool {
	return c.Kind != ProtocolContentText
}

// ProtocolEventKind identifies the concrete ProtocolEvent variant.
type ProtocolEventKind string

const (
	ProtocolEventKindMessage        ProtocolEventKind = "message"
	ProtocolEventKindEdit           ProtocolEventKind = "edit"
	ProtocolEventKindRevoke         ProtocolEventKind = "revoke"
	ProtocolEventKindDeleteForMe    ProtocolEventKind = "delete_for_me"
	ProtocolEventKindReaction       ProtocolEventKind = "reaction"
	ProtocolEventKindReceipt        ProtocolEventKind = "receipt"
	ProtocolEventKindTyping         ProtocolEventKind = "typing"
	ProtocolEventKindChatReadState  ProtocolEventKind = "chat_read_state"
	ProtocolEventKindChatEphemeral  ProtocolEventKind = "chat_ephemeral"
	ProtocolEventKindGroupJoined    ProtocolEventKind = "group_joined"
	ProtocolEventKindGroupUpdate    ProtocolEventKind = "group_update"
	ProtocolEventKindContactUpdate  ProtocolEventKind = "contact_update"
	ProtocolEventKindPushName       ProtocolEventKind = "push_name"
	ProtocolEventKindBusinessName   ProtocolEventKind = "business_name"
	ProtocolEventKindIdentityChange ProtocolEventKind = "identity_change"
)

// ProtocolEvent is the closed sum type returned by ExtractEvent.
type ProtocolEvent interface {
	protocolEvent()
	EventKind() ProtocolEventKind
}

// ProtocolMessageEvent represents an incoming, companion-synced, or
// undecryptable chat message in an eligible direct or group conversation.
type ProtocolMessageEvent struct {
	Chat                 ProtocolChatIdentity
	Sender               ProtocolPeerIdentity
	SenderDevice         uint16
	IsFromMe             bool
	FromThisDevice       bool
	IsCompanionSync      bool
	MessageID            types.MessageID
	Timestamp            time.Time
	PushName             string
	VerifiedBusinessName string
	Content              ProtocolMessageContent
	RetryCount           int
	IdentityMappings     []ProtocolIdentityMapping
}

func (*ProtocolMessageEvent) protocolEvent()               {}
func (*ProtocolMessageEvent) EventKind() ProtocolEventKind { return ProtocolEventKindMessage }

// ProtocolEditEvent represents a text or caption edit targeting a prior message.
type ProtocolEditEvent struct {
	Chat              ProtocolChatIdentity
	Editor            ProtocolPeerIdentity
	EditorDevice      uint16
	IsFromMe          bool
	FromThisDevice    bool
	IsCompanionSync   bool
	EnvelopeMessageID types.MessageID
	TargetMessageID   types.MessageID
	EditTimestamp     time.Time
	Content           ProtocolMessageContent
	IdentityMappings  []ProtocolIdentityMapping
}

func (*ProtocolEditEvent) protocolEvent()               {}
func (*ProtocolEditEvent) EventKind() ProtocolEventKind { return ProtocolEventKindEdit }

// ProtocolRevokeKind distinguishes author self-revocation from group admin
// revocation.
type ProtocolRevokeKind string

const (
	ProtocolRevokeSender ProtocolRevokeKind = "sender"
	ProtocolRevokeAdmin  ProtocolRevokeKind = "admin"
)

// ProtocolRevokeEvent represents a delete-for-everyone revocation targeting a
// prior message.
type ProtocolRevokeEvent struct {
	Chat              ProtocolChatIdentity
	Actor             ProtocolPeerIdentity
	ActorDevice       uint16
	IsFromMe          bool
	FromThisDevice    bool
	IsCompanionSync   bool
	RevokeKind        ProtocolRevokeKind
	EnvelopeMessageID types.MessageID
	TargetMessageID   types.MessageID
	TargetSender      ProtocolPeerIdentity
	Timestamp         time.Time
	IdentityMappings  []ProtocolIdentityMapping
}

func (*ProtocolRevokeEvent) protocolEvent()               {}
func (*ProtocolRevokeEvent) EventKind() ProtocolEventKind { return ProtocolEventKindRevoke }

// ProtocolDeleteForMeEvent represents an app-state delete-for-me sync from
// another own device.
type ProtocolDeleteForMeEvent struct {
	Chat         ProtocolChatIdentity
	Sender       ProtocolPeerIdentity
	IsFromMe     bool
	MessageID    types.MessageID
	Timestamp    time.Time
	FromFullSync bool
}

func (*ProtocolDeleteForMeEvent) protocolEvent()               {}
func (*ProtocolDeleteForMeEvent) EventKind() ProtocolEventKind { return ProtocolEventKindDeleteForMe }

// ProtocolReactionEvent represents a reaction add or removal targeting a prior
// message.
type ProtocolReactionEvent struct {
	Chat             ProtocolChatIdentity
	Sender           ProtocolPeerIdentity
	SenderDevice     uint16
	IsFromMe         bool
	FromThisDevice   bool
	IsCompanionSync  bool
	MessageID        types.MessageID
	TargetMessageID  types.MessageID
	TargetSender     ProtocolPeerIdentity
	Emoji            string
	IsRemoval        bool
	Timestamp        time.Time
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolReactionEvent) protocolEvent()               {}
func (*ProtocolReactionEvent) EventKind() ProtocolEventKind { return ProtocolEventKindReaction }

// ProtocolReceiptOrigin identifies who generated a receipt event so callers
// never confuse own-device read syncs with peer delivery/read acknowledgements.
type ProtocolReceiptOrigin string

const (
	ProtocolReceiptOriginPeer      ProtocolReceiptOrigin = "peer"
	ProtocolReceiptOriginOwnDevice ProtocolReceiptOrigin = "own_device"
	ProtocolReceiptOriginSelfChat  ProtocolReceiptOrigin = "self_chat"
)

// ProtocolReceiptKind classifies a receipt's semantic effect.
type ProtocolReceiptKind string

const (
	ProtocolReceiptDelivered    ProtocolReceiptKind = "delivered"
	ProtocolReceiptRead         ProtocolReceiptKind = "read"
	ProtocolReceiptPlayed       ProtocolReceiptKind = "played"
	ProtocolReceiptReadBySelf   ProtocolReceiptKind = "read_by_self"
	ProtocolReceiptPlayedBySelf ProtocolReceiptKind = "played_by_self"
)

// ProtocolReceiptEvent represents a verified message delivery/read/played
// receipt or an own-device read sync receipt.
type ProtocolReceiptEvent struct {
	Chat             ProtocolChatIdentity
	Origin           ProtocolReceiptOrigin
	Kind             ProtocolReceiptKind
	Actor            ProtocolPeerIdentity
	ActorDevice      uint16
	MessageSender    ProtocolPeerIdentity
	MessageIDs       []types.MessageID
	Timestamp        time.Time
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolReceiptEvent) protocolEvent()               {}
func (*ProtocolReceiptEvent) EventKind() ProtocolEventKind { return ProtocolEventKindReceipt }

// ProtocolTypingState is the typing indicator state.
type ProtocolTypingState string

const (
	ProtocolTypingComposing ProtocolTypingState = "composing"
	ProtocolTypingPaused    ProtocolTypingState = "paused"
)

// ProtocolTypingMedia distinguishes text typing from audio recording.
type ProtocolTypingMedia string

const (
	ProtocolTypingMediaText  ProtocolTypingMedia = "text"
	ProtocolTypingMediaAudio ProtocolTypingMedia = "audio"
)

// ProtocolTypingEvent represents another user's live typing/recording state.
type ProtocolTypingEvent struct {
	Chat             ProtocolChatIdentity
	Sender           ProtocolPeerIdentity
	State            ProtocolTypingState
	Media            ProtocolTypingMedia
	ObservedAt       time.Time
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolTypingEvent) protocolEvent()               {}
func (*ProtocolTypingEvent) EventKind() ProtocolEventKind { return ProtocolEventKindTyping }

// ProtocolChatReadStateEvent represents a whole-chat read/unread toggle synced
// from another own device via app state.
type ProtocolChatReadStateEvent struct {
	Chat                 ProtocolChatIdentity
	Read                 bool
	Timestamp            time.Time
	LastMessageTimestamp time.Time
	FromFullSync         bool
}

func (*ProtocolChatReadStateEvent) protocolEvent() {}
func (*ProtocolChatReadStateEvent) EventKind() ProtocolEventKind {
	return ProtocolEventKindChatReadState
}

// ProtocolChatEphemeralEvent represents a disappearing-messages timer change
// in a direct or group chat.
type ProtocolChatEphemeralEvent struct {
	Chat              ProtocolChatIdentity
	Actor             ProtocolPeerIdentity
	IsFromMe          bool
	ExpirationSeconds uint32
	Timestamp         time.Time
	IdentityMappings  []ProtocolIdentityMapping
}

func (*ProtocolChatEphemeralEvent) protocolEvent() {}
func (*ProtocolChatEphemeralEvent) EventKind() ProtocolEventKind {
	return ProtocolEventKindChatEphemeral
}

// ProtocolGroupJoinedEvent represents joining or being added to a group.
type ProtocolGroupJoinedEvent struct {
	Group            ProtocolGroupMetadata
	Actor            ProtocolPeerIdentity
	Reason           string
	Type             string
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolGroupJoinedEvent) protocolEvent()               {}
func (*ProtocolGroupJoinedEvent) EventKind() ProtocolEventKind { return ProtocolEventKindGroupJoined }

// ProtocolGroupUpdateEvent represents incremental group metadata or membership
// changes.
type ProtocolGroupUpdateEvent struct {
	GroupJID              types.JID
	Actor                 ProtocolPeerIdentity
	Timestamp             time.Time
	NameChanged           bool
	NewName               string
	TopicChanged          bool
	NewTopic              string
	TopicDeleted          bool
	AnnounceChanged       bool
	IsAnnounceOnly        bool
	LockedChanged         bool
	IsLocked              bool
	EphemeralChanged      bool
	IsEphemeral           bool
	DisappearingTimerSecs uint32
	Deleted               bool
	Suspended             bool
	Unsuspended           bool
	Joined                []ProtocolPeerIdentity
	Left                  []ProtocolPeerIdentity
	Promoted              []ProtocolPeerIdentity
	Demoted               []ProtocolPeerIdentity
	SelfJoined            bool
	SelfLeft              bool
	SelfPromoted          bool
	SelfDemoted           bool
	IdentityMappings      []ProtocolIdentityMapping
}

func (*ProtocolGroupUpdateEvent) protocolEvent()               {}
func (*ProtocolGroupUpdateEvent) EventKind() ProtocolEventKind { return ProtocolEventKindGroupUpdate }

// ProtocolContactUpdateEvent represents an app-state contact name update or
// removal synced from the primary phone.
type ProtocolContactUpdateEvent struct {
	Peer             ProtocolPeerIdentity
	FullName         string
	FirstName        string
	Removed          bool
	FromFullSync     bool
	Timestamp        time.Time
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolContactUpdateEvent) protocolEvent() {}
func (*ProtocolContactUpdateEvent) EventKind() ProtocolEventKind {
	return ProtocolEventKindContactUpdate
}

// ProtocolPushNameEvent represents a user's updated WhatsApp push name.
type ProtocolPushNameEvent struct {
	Peer             ProtocolPeerIdentity
	PushName         string
	IdentityMappings []ProtocolIdentityMapping
}

func (*ProtocolPushNameEvent) protocolEvent()               {}
func (*ProtocolPushNameEvent) EventKind() ProtocolEventKind { return ProtocolEventKindPushName }

// ProtocolBusinessNameEvent represents a user's updated verified business name.
type ProtocolBusinessNameEvent struct {
	Peer         ProtocolPeerIdentity
	BusinessName string
}

func (*ProtocolBusinessNameEvent) protocolEvent() {}
func (*ProtocolBusinessNameEvent) EventKind() ProtocolEventKind {
	return ProtocolEventKindBusinessName
}

// ProtocolIdentityChangeEvent represents a peer device identity key change.
type ProtocolIdentityChangeEvent struct {
	Peer      ProtocolPeerIdentity
	Device    uint16
	Timestamp time.Time
	Implicit  bool
}

func (*ProtocolIdentityChangeEvent) protocolEvent() {}
func (*ProtocolIdentityChangeEvent) EventKind() ProtocolEventKind {
	return ProtocolEventKindIdentityChange
}

// ProtocolSendResult captures the server acknowledgement and resolved chat
// identity from a single outbound text send. On uncertain send errors,
// ResolvedChat and IdentityMappings are still populated if whatsmeow resolved
// the target LID before failing so callers can correlate late receipts.
type ProtocolSendResult struct {
	MessageID types.MessageID
	// Disappearing is the timer the text went out with (0: none).
	Disappearing     disappearing
	ServerTimestamp  time.Time
	RequestedTarget  types.JID
	ResolvedChat     types.JID
	Chat             ProtocolChatIdentity
	Sender           ProtocolPeerIdentity
	Group            *ProtocolGroupMetadata
	IdentityMappings []ProtocolIdentityMapping
}

// ProtocolMarkReadRequest describes a single atomic read-receipt batch.
// For group chats, Sender is required and all MessageIDs must belong to Sender.
type ProtocolMarkReadRequest struct {
	Chat            types.JID
	Sender          types.JID
	MessageIDs      []types.MessageID
	Timestamp       time.Time
	SendReadReceipt bool
}

// ProtocolMarkReadItem pairs a message ID with its author JID for grouping
// multi-sender group read acknowledgements.
type ProtocolMarkReadItem struct {
	MessageID types.MessageID
	Sender    types.JID
}

// ProtocolPhoneLookupResult describes the result of checking whether a strict
// E.164 phone number is registered on WhatsApp.
type ProtocolPhoneLookupResult struct {
	E164             string
	Registered       bool
	Peer             ProtocolPeerIdentity
	BusinessName     string
	IdentityMappings []ProtocolIdentityMapping
}

// disappearing is the disappearing-messages timer a text goes out with:
// WhatsApp's apps delete it Seconds after it was sent. Zero: kept.
type disappearing struct {
	Seconds   uint32
	SettingTS int64 // when the chat's timer was set, Unix seconds (0: not known)
}
