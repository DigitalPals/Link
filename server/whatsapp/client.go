package main

import (
	"context"
	"sync"
	"sync/atomic"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
)

type waClient interface {
	ConnectContext(ctx context.Context) error
	Disconnect()
	IsConnected() bool
	IsLoggedIn() bool
	GetJID() types.JID
	IsStoreDeleted() bool
	GetQRChannel(ctx context.Context) (<-chan whatsmeow.QRChannelItem, error)
	GenerateMessageID() types.MessageID
	SendTextMessage(ctx context.Context, to types.JID, id types.MessageID, text string, timer disappearing) (whatsmeow.SendResponse, error)
	AddEventHandler(handler whatsmeow.EventHandler) uint32
	RemoveEventHandler(id uint32) bool
	SetPrePairCallback(fn func(jid types.JID, platform, businessName string) bool)
}

// waLocalLookup provides read-only local identity and contact lookups from
// whatsmeow's encrypted device store. Implementations must never touch the
// network, so they are safe to use inside event extraction callbacks.
type waLocalLookup interface {
	GetJID() types.JID
	GetLID() types.JID
	GetPNForLID(ctx context.Context, lid types.JID) (types.JID, error)
	GetLIDForPN(ctx context.Context, pn types.JID) (types.JID, error)
	GetContact(ctx context.Context, user types.JID) (types.ContactInfo, error)
}

// waMessenger is the optional typed messaging interface implemented by
// *realWAClient. Existing waClient test fakes do not need to implement it
// unless exercising the messaging protocol adapter.
type waMessenger interface {
	waClient
	waLocalLookup
	PutLIDMapping(ctx context.Context, lid, pn types.JID) error
	IsOnWhatsApp(ctx context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error)
	GetGroupInfo(ctx context.Context, jid types.JID) (*types.GroupInfo, error)
	GetJoinedGroups(ctx context.Context) ([]*types.GroupInfo, error)
	MarkRead(ctx context.Context, ids []types.MessageID, timestamp time.Time, chat, sender types.JID, receiptType ...types.ReceiptType) error
	SendChatPresence(ctx context.Context, jid types.JID, state types.ChatPresence, media types.ChatPresenceMedia) error
	SendPresence(ctx context.Context, state types.Presence) error
	Logout(ctx context.Context) error
}

var _ waMessenger = (*realWAClient)(nil)

var configureDevicePropsOnce sync.Once

func configureDeviceProps() {
	configureDevicePropsOnce.Do(func() {
		store.SetOSInfo("Link", [3]uint32{0, 1, 0})
		store.DeviceProps.RequireFullSync = proto.Bool(false)
		cfg := store.DeviceProps.HistorySyncConfig
		cfg.OnDemandReady = proto.Bool(true)
		cfg.InitialSyncMaxMessagesPerChat = proto.Uint32(historyPageSize)
		cfg.ThumbnailSyncDaysLimit = proto.Uint32(0)
	})
}

// realWAClient wraps the Whatsmeow client. Whatsmeow changes its device's
// ID, LID, Deleted flag and session stores while it pairs, connects and
// logs out, in its own goroutines (Store.Delete runs concurrently with the
// LoggedOut event). Link never reads those fields directly: it reads a
// snapshot taken where Whatsmeow has just finished changing them (the
// PairSuccess and Connected events, in their dispatching goroutine) and
// drops it when the device is logged out.
type realWAClient struct {
	cli  *whatsmeow.Client
	snap atomic.Pointer[waSnapshot]
}

type waSnapshot struct {
	jid      types.JID
	lid      types.JID
	contacts store.ContactStore
	lids     store.LIDStore
	deleted  bool
}

func (c *realWAClient) refreshIdentity() {
	dev := c.cli.Store
	if dev == nil {
		c.markDeleted()
		return
	}
	c.snap.Store(&waSnapshot{
		jid:      dev.GetJID(),
		lid:      dev.GetLID(),
		contacts: dev.Contacts,
		lids:     dev.LIDs,
		deleted:  dev.Deleted,
	})
}

func (c *realWAClient) markDeleted() {
	c.snap.Store(&waSnapshot{deleted: true})
}

func (c *realWAClient) view() *waSnapshot {
	if v := c.snap.Load(); v != nil {
		return v
	}
	return &waSnapshot{deleted: true}
}

func newRealWAClient(dev *store.Device) waClient {
	configureDeviceProps()
	cli := whatsmeow.NewClient(dev, waLog.Noop)
	// service.go supervises every reconnect, with capped backoff,
	// deterministic shutdown and the client's send gate. That includes
	// WhatsApp's stream error 515 (after pairing and on server restarts):
	// Whatsmeow would otherwise dial again by itself, outside the gate,
	// while a send may wait for its acknowledgement (and resend its frame
	// on the new socket). It emits ManualLoginReconnect instead.
	cli.EnableAutoReconnect = false
	cli.InitialAutoReconnect = false
	cli.DisableLoginAutoReconnect = true
	// Only the verified history worker downloads message batches. Never cache bodies for retries.
	cli.ManualHistorySyncDownload = true
	cli.UseRetryMessageStore = false
	cli.AutomaticMessageRerequestFromPhone = false
	c := &realWAClient{cli: cli}
	// No goroutine of this client runs yet: the device is stable here.
	c.refreshIdentity()
	return c
}

func (c *realWAClient) ConnectContext(ctx context.Context) error {
	return c.cli.ConnectContext(ctx)
}

func (c *realWAClient) Disconnect() {
	c.cli.Disconnect()
}

func (c *realWAClient) IsConnected() bool {
	return c.cli.IsConnected()
}

func (c *realWAClient) IsLoggedIn() bool {
	return c.cli.IsLoggedIn()
}

func (c *realWAClient) GetJID() types.JID {
	if v := c.view(); !v.deleted {
		return v.jid
	}
	return types.EmptyJID
}

func (c *realWAClient) IsStoreDeleted() bool {
	return c.cli == nil || c.view().deleted
}

func (c *realWAClient) GetQRChannel(ctx context.Context) (<-chan whatsmeow.QRChannelItem, error) {
	return c.cli.GetQRChannel(ctx)
}

func (c *realWAClient) GenerateMessageID() types.MessageID {
	return c.cli.GenerateMessageID()
}

func (c *realWAClient) GetLID() types.JID {
	if v := c.view(); !v.deleted {
		return v.lid
	}
	return types.EmptyJID
}

func (c *realWAClient) GetPNForLID(ctx context.Context, lid types.JID) (types.JID, error) {
	v := c.view()
	if v.deleted || v.lids == nil {
		return types.EmptyJID, nil
	}
	lid = lid.ToNonAD()
	if lid.Server != types.HiddenUserServer || lid.User == "" {
		return types.EmptyJID, nil
	}
	pn, err := v.lids.GetPNForLID(ctx, lid)
	if err != nil {
		return types.EmptyJID, err
	}
	return pn.ToNonAD(), nil
}

func (c *realWAClient) GetLIDForPN(ctx context.Context, pn types.JID) (types.JID, error) {
	v := c.view()
	if v.deleted || v.lids == nil {
		return types.EmptyJID, nil
	}
	pn = pn.ToNonAD()
	if pn.Server != types.DefaultUserServer || pn.User == "" {
		return types.EmptyJID, nil
	}
	lid, err := v.lids.GetLIDForPN(ctx, pn)
	if err != nil {
		return types.EmptyJID, err
	}
	return lid.ToNonAD(), nil
}

func (c *realWAClient) PutLIDMapping(ctx context.Context, lid, pn types.JID) error {
	if c.cli == nil {
		return whatsmeow.ErrClientIsNil
	}
	v := c.view()
	if v.deleted {
		return store.ErrDeviceDeleted
	}
	if v.lids == nil {
		return nil
	}
	lid = lid.ToNonAD()
	pn = pn.ToNonAD()
	if lid.Server != types.HiddenUserServer || lid.User == "" || pn.Server != types.DefaultUserServer || pn.User == "" {
		return nil
	}
	return v.lids.PutLIDMapping(ctx, lid, pn)
}

func (c *realWAClient) GetContact(ctx context.Context, user types.JID) (types.ContactInfo, error) {
	v := c.view()
	if v.deleted || v.contacts == nil {
		return types.ContactInfo{}, nil
	}
	user = user.ToNonAD()
	if user.IsEmpty() || user.User == "" {
		return types.ContactInfo{}, nil
	}
	return v.contacts.GetContact(ctx, user)
}

func (c *realWAClient) SendTextMessage(ctx context.Context, to types.JID, id types.MessageID, text string, timer disappearing) (whatsmeow.SendResponse, error) {
	if c.cli == nil {
		return whatsmeow.SendResponse{}, whatsmeow.ErrClientIsNil
	}
	return c.cli.SendMessage(ctx, to, textMessage(text, timer), whatsmeow.SendRequestExtra{
		ID:               id,
		Timeout:          defaultSendTimeout,
		CheckPermissions: to.Server == types.GroupServer,
	})
}

func (c *realWAClient) IsOnWhatsApp(ctx context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error) {
	if c.cli == nil {
		return nil, whatsmeow.ErrClientIsNil
	}
	return c.cli.IsOnWhatsApp(ctx, phones)
}

func (c *realWAClient) GetGroupInfo(ctx context.Context, jid types.JID) (*types.GroupInfo, error) {
	if c.cli == nil {
		return nil, whatsmeow.ErrClientIsNil
	}
	return c.cli.GetGroupInfo(ctx, jid)
}

func (c *realWAClient) GetJoinedGroups(ctx context.Context) ([]*types.GroupInfo, error) {
	if c.cli == nil {
		return nil, whatsmeow.ErrClientIsNil
	}
	return c.cli.GetJoinedGroups(ctx)
}

func (c *realWAClient) MarkRead(ctx context.Context, ids []types.MessageID, timestamp time.Time, chat, sender types.JID, receiptType ...types.ReceiptType) error {
	if c.cli == nil {
		return whatsmeow.ErrClientIsNil
	}
	return c.cli.MarkRead(ctx, ids, timestamp, chat, sender, receiptType...)
}

func (c *realWAClient) SendChatPresence(ctx context.Context, jid types.JID, state types.ChatPresence, media types.ChatPresenceMedia) error {
	if c.cli == nil {
		return whatsmeow.ErrClientIsNil
	}
	return c.cli.SendChatPresence(ctx, jid, state, media)
}

func (c *realWAClient) SendPresence(ctx context.Context, state types.Presence) error {
	if c.cli == nil {
		return whatsmeow.ErrClientIsNil
	}
	return c.cli.SendPresence(ctx, state)
}

func (c *realWAClient) Logout(ctx context.Context) error {
	if c.cli == nil {
		return whatsmeow.ErrClientIsNil
	}
	err := c.cli.Logout(ctx)
	if err == nil {
		c.markDeleted()
	}
	return err
}

func (c *realWAClient) AddEventHandler(handler whatsmeow.EventHandler) uint32 {
	return c.cli.AddEventHandler(handler)
}

func (c *realWAClient) RemoveEventHandler(id uint32) bool {
	return c.cli.RemoveEventHandler(id)
}

func (c *realWAClient) SetPrePairCallback(fn func(jid types.JID, platform, businessName string) bool) {
	c.cli.PrePairCallback = fn
}

// textMessage is a text as WhatsApp's apps send it: in a chat with
// disappearing messages, with the chat's timer in its context, so the
// recipients' apps delete it in time.
func textMessage(text string, timer disappearing) *waE2E.Message {
	if timer.Seconds == 0 {
		return &waE2E.Message{Conversation: proto.String(text)}
	}
	ci := &waE2E.ContextInfo{Expiration: proto.Uint32(timer.Seconds)}
	if timer.SettingTS > 0 {
		ci.EphemeralSettingTimestamp = proto.Int64(timer.SettingTS)
	}
	return &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: proto.String(text), ContextInfo: ci}}
}
