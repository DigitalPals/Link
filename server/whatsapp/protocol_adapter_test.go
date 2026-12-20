package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"errors"
	"fmt"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waVnameCert"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

type markReadCall struct {
	ids         []types.MessageID
	timestamp   time.Time
	chat        types.JID
	sender      types.JID
	receiptType types.ReceiptType
}

type chatPresenceCall struct {
	jid   types.JID
	state types.ChatPresence
	media types.ChatPresenceMedia
}

type fakeWAMessenger struct {
	mu           sync.Mutex
	connected    bool
	loggedIn     bool
	storeDeleted bool
	ownJID       types.JID
	ownLID       types.JID
	msgSeq       atomic.Uint64

	lidToPN  map[types.JID]types.JID
	pnToLID  map[types.JID]types.JID
	contacts map[types.JID]types.ContactInfo

	forbidNetT *testing.T

	sendCalls     []sentRecord
	markReadCalls []markReadCall
	typingCalls   []chatPresenceCall
	presenceCalls []types.Presence
	logoutCount   int
	groupInfoHits int
	lookupHits    int

	onSend            func(ctx context.Context, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error)
	onIsOnWhatsApp    func(ctx context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error)
	onGetGroupInfo    func(ctx context.Context, jid types.JID) (*types.GroupInfo, error)
	onGetJoinedGroups func(ctx context.Context) ([]*types.GroupInfo, error)
	onMarkRead        func(ctx context.Context, ids []types.MessageID, ts time.Time, chat, sender types.JID, rt types.ReceiptType) error
	onChatPresence    func(ctx context.Context, jid types.JID, state types.ChatPresence, media types.ChatPresenceMedia) error
	onPresence        func(ctx context.Context, state types.Presence) error
	onLogout          func(ctx context.Context) error
	onPutLIDMapping   func(ctx context.Context, lid, pn types.JID) error
	lidLookupErr      error
	contactLookupErr  error
}

var _ waMessenger = (*fakeWAMessenger)(nil)

func newFakeWAMessenger(ownJID, ownLID types.JID) *fakeWAMessenger {
	return &fakeWAMessenger{
		connected: true,
		loggedIn:  true,
		ownJID:    ownJID,
		ownLID:    ownLID,
		lidToPN:   make(map[types.JID]types.JID),
		pnToLID:   make(map[types.JID]types.JID),
		contacts:  make(map[types.JID]types.ContactInfo),
	}
}

func (f *fakeWAMessenger) forbidNetworkCalls(t *testing.T) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.forbidNetT = t
}

func (f *fakeWAMessenger) checkNetworkAllowed(op string) {
	f.mu.Lock()
	t := f.forbidNetT
	f.mu.Unlock()
	if t != nil {
		t.Fatalf("unexpected network call %s during local-only operation", op)
	}
}

func (f *fakeWAMessenger) addLIDMapping(lid, pn types.JID) {
	f.mu.Lock()
	defer f.mu.Unlock()
	lid = lid.ToNonAD()
	pn = pn.ToNonAD()
	f.lidToPN[lid] = pn
	f.pnToLID[pn] = lid
}

func (f *fakeWAMessenger) setContact(jid types.JID, info types.ContactInfo) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.contacts[jid.ToNonAD()] = info
}

func (f *fakeWAMessenger) ConnectContext(context.Context) error { return nil }
func (f *fakeWAMessenger) Disconnect() {
	f.mu.Lock()
	f.connected = false
	f.loggedIn = false
	f.mu.Unlock()
}
func (f *fakeWAMessenger) IsConnected() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.connected
}
func (f *fakeWAMessenger) IsLoggedIn() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.loggedIn
}
func (f *fakeWAMessenger) GetJID() types.JID {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.ownJID
}
func (f *fakeWAMessenger) GetLID() types.JID {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.ownLID
}
func (f *fakeWAMessenger) IsStoreDeleted() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.storeDeleted
}
func (f *fakeWAMessenger) GetQRChannel(context.Context) (<-chan whatsmeow.QRChannelItem, error) {
	return nil, whatsmeow.ErrQRAlreadyConnected
}
func (f *fakeWAMessenger) GenerateMessageID() types.MessageID {
	return "3EB0FAKE" + strconv.FormatUint(f.msgSeq.Add(1), 10)
}
func (f *fakeWAMessenger) AddEventHandler(whatsmeow.EventHandler) uint32 { return 1 }
func (f *fakeWAMessenger) RemoveEventHandler(uint32) bool                { return true }
func (f *fakeWAMessenger) SetPrePairCallback(func(jid types.JID, platform, businessName string) bool) {
}

func (f *fakeWAMessenger) GetPNForLID(_ context.Context, lid types.JID) (types.JID, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.lidLookupErr != nil {
		return types.EmptyJID, f.lidLookupErr
	}
	return f.lidToPN[lid.ToNonAD()], nil
}

func (f *fakeWAMessenger) GetLIDForPN(_ context.Context, pn types.JID) (types.JID, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.lidLookupErr != nil {
		return types.EmptyJID, f.lidLookupErr
	}
	return f.pnToLID[pn.ToNonAD()], nil
}

func (f *fakeWAMessenger) PutLIDMapping(ctx context.Context, lid, pn types.JID) error {
	f.mu.Lock()
	fn := f.onPutLIDMapping
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, lid, pn)
	}
	f.addLIDMapping(lid, pn)
	return nil
}

func (f *fakeWAMessenger) GetContact(_ context.Context, user types.JID) (types.ContactInfo, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.contactLookupErr != nil {
		return types.ContactInfo{}, f.contactLookupErr
	}
	return f.contacts[user.ToNonAD()], nil
}

func (f *fakeWAMessenger) SendTextMessage(ctx context.Context, to types.JID, id types.MessageID, text string, timer disappearing) (whatsmeow.SendResponse, error) {
	f.checkNetworkAllowed("SendTextMessage")
	f.mu.Lock()
	f.sendCalls = append(f.sendCalls, sentRecord{to: to, id: id, text: text, timer: timer})
	fn := f.onSend
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, to, id, text)
	}
	return whatsmeow.SendResponse{
		ID:        id,
		Chat:      to,
		Sender:    f.GetJID().ToNonAD(),
		Timestamp: time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC),
	}, nil
}

func (f *fakeWAMessenger) IsOnWhatsApp(ctx context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error) {
	f.checkNetworkAllowed("IsOnWhatsApp")
	f.mu.Lock()
	f.lookupHits++
	fn := f.onIsOnWhatsApp
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, phones)
	}
	return nil, nil
}

func (f *fakeWAMessenger) GetGroupInfo(ctx context.Context, jid types.JID) (*types.GroupInfo, error) {
	f.checkNetworkAllowed("GetGroupInfo")
	f.mu.Lock()
	f.groupInfoHits++
	fn := f.onGetGroupInfo
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, jid)
	}
	return nil, whatsmeow.ErrGroupNotFound
}

func (f *fakeWAMessenger) GetJoinedGroups(ctx context.Context) ([]*types.GroupInfo, error) {
	f.checkNetworkAllowed("GetJoinedGroups")
	f.mu.Lock()
	fn := f.onGetJoinedGroups
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx)
	}
	return nil, nil
}

func (f *fakeWAMessenger) MarkRead(ctx context.Context, ids []types.MessageID, timestamp time.Time, chat, sender types.JID, receiptType ...types.ReceiptType) error {
	f.checkNetworkAllowed("MarkRead")
	rt := types.ReceiptTypeRead
	if len(receiptType) == 1 {
		rt = receiptType[0]
	}
	f.mu.Lock()
	f.markReadCalls = append(f.markReadCalls, markReadCall{
		ids:         slices.Clone(ids),
		timestamp:   timestamp,
		chat:        chat,
		sender:      sender,
		receiptType: rt,
	})
	fn := f.onMarkRead
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, ids, timestamp, chat, sender, rt)
	}
	return nil
}

func (f *fakeWAMessenger) SendChatPresence(ctx context.Context, jid types.JID, state types.ChatPresence, media types.ChatPresenceMedia) error {
	f.checkNetworkAllowed("SendChatPresence")
	f.mu.Lock()
	f.typingCalls = append(f.typingCalls, chatPresenceCall{jid: jid, state: state, media: media})
	fn := f.onChatPresence
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, jid, state, media)
	}
	return nil
}

func (f *fakeWAMessenger) SendPresence(ctx context.Context, state types.Presence) error {
	f.checkNetworkAllowed("SendPresence")
	f.mu.Lock()
	f.presenceCalls = append(f.presenceCalls, state)
	fn := f.onPresence
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, state)
	}
	return nil
}

func (f *fakeWAMessenger) Logout(ctx context.Context) error {
	f.checkNetworkAllowed("Logout")
	f.mu.Lock()
	f.logoutCount++
	fn := f.onLogout
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx)
	}
	f.mu.Lock()
	f.connected = false
	f.loggedIn = false
	f.storeDeleted = true
	f.ownJID = types.EmptyJID
	f.ownLID = types.EmptyJID
	f.mu.Unlock()
	return nil
}

func testAccountIdentityFor(digits string) accountIdentity {
	key := make([]byte, 32)
	for i := range key {
		key[i] = byte(0x21 + i)
	}
	m := hmac.New(sha256.New, key)
	_, _ = m.Write([]byte(digits))
	return accountIdentity{key: key, mac: m.Sum(nil)}
}

func TestSendDirectTextAndByE164(t *testing.T) {
	ctx := context.Background()
	id := testAccountIdentityFor(testOwnPhoneDigits)

	t.Run("send by strict E.164 resolves LID chat and records mapping", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		m.onSend = func(_ context.Context, to types.JID, msgID types.MessageID, text string) (whatsmeow.SendResponse, error) {
			if to != testPeerPN || msgID != "3EB0CALLER1" || text != "Hello!" {
				t.Fatalf("unexpected send args: to=%s id=%s text=%q", to, msgID, text)
			}
			return whatsmeow.SendResponse{
				ID:        msgID,
				Chat:      testPeerLID,
				Sender:    testOwnLID,
				Timestamp: time.Date(2026, 12, 19, 12, 5, 0, 0, time.UTC),
			}, nil
		}
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})

		res, err := adapter.SendDirectTextByE164(ctx, testPeerE164, "3EB0CALLER1", "Hello!", disappearing{})
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if len(m.sendCalls) != 1 {
			t.Fatalf("expected exactly 1 send call, got %d", len(m.sendCalls))
		}
		if res.MessageID != "3EB0CALLER1" || res.RequestedTarget != testPeerPN || res.ResolvedChat != testPeerLID {
			t.Fatalf("unexpected send result: %+v", res)
		}
		if res.Chat.Peer.PN != testPeerPN || res.Chat.Peer.LID != testPeerLID || res.Chat.Peer.E164 != testPeerE164 {
			t.Fatalf("unexpected resolved chat identity: %+v", res.Chat)
		}
		if len(res.IdentityMappings) < 1 || res.IdentityMappings[0].LID != testPeerLID || res.IdentityMappings[0].PN != testPeerPN {
			t.Fatalf("expected discovered mapping, got %+v", res.IdentityMappings)
		}
	})

	t.Run("send to trusted LID JID succeeds without mistaking LID for E.164", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})

		res, err := adapter.SendDirectText(ctx, testLookalikeLID, "3EB0CALLER2", "Hi LID", disappearing{})
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if res.ResolvedChat != testLookalikeLID || res.Chat.Peer.E164 != "" {
			t.Fatalf("unexpected LID send result: %+v", res)
		}
	})

	t.Run("uncertain send error preserves resolved LID and never retries", func(t *testing.T) {
		uncertainErrs := []struct {
			name     string
			err      error
			wantCode protocolErrorCode
		}{
			{"timeout", whatsmeow.ErrMessageTimedOut, protoErrSendUncertain},
			{"not connected post-send", whatsmeow.ErrNotConnected, protoErrSendUncertain},
			{"disconnected", &whatsmeow.DisconnectedError{Action: "message send"}, protoErrSendUncertain},
			{"deadline exceeded", context.DeadlineExceeded, protoErrSendUncertain},
			{"server returned error", fmt.Errorf("%w 500", whatsmeow.ErrServerReturnedError), protoErrServerRejected},
		}
		for _, tc := range uncertainErrs {
			t.Run(tc.name, func(t *testing.T) {
				m := newFakeWAMessenger(testOwnADPN, testOwnLID)
				m.onSend = func(_ context.Context, _ types.JID, msgID types.MessageID, _ string) (whatsmeow.SendResponse, error) {
					return whatsmeow.SendResponse{ID: msgID, Chat: testPeerLID}, tc.err
				}
				adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})
				res, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0UNC1", "Hi", disappearing{})
				pe, ok := asProtocolError(err)
				if !ok || pe.Code != tc.wantCode || pe.DefinitePreSend {
					t.Fatalf("expected uncertain error %q (DefinitePreSend=false), got %#v", tc.wantCode, err)
				}
				if len(m.sendCalls) != 1 {
					t.Fatalf("must never retry uncertain send; got %d calls", len(m.sendCalls))
				}
				if res.ResolvedChat != testPeerLID {
					t.Fatalf("expected ResolvedChat LID preserved on uncertain send, got %+v", res)
				}
			})
		}
	})

	t.Run("definite pre-send errors and invalid targets never touch wire", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})

		badTargets := []types.JID{
			types.EmptyJID,
			testGroupJID,
			types.StatusBroadcastJID,
			types.NewJID("120363000000000099", types.NewsletterServer),
			types.MetaAIJID,
			types.NewMetaAIJID,
			types.PSAJID,
			{User: testPeerPhoneDigits, Device: 1, Server: types.DefaultUserServer},
		}
		for _, target := range badTargets {
			if _, err := adapter.SendDirectText(ctx, target, "3EB0BAD1", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidTarget) || !isDefiniteProtocolPreSendError(err) {
				t.Errorf("target %s: expected definite pre-send invalid_target, got %#v", target, err)
			}
		}

		// Invalid messages/IDs.
		if _, err := adapter.SendDirectText(ctx, testPeerPN, "", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidMessage) {
			t.Fatalf("expected invalid_message for empty ID, got %v", err)
		}
		if _, err := adapter.SendDirectText(ctx, testPeerPN, "bad id", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidMessage) {
			t.Fatalf("expected invalid_message for whitespace ID, got %v", err)
		}
		if _, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0OK", "   \n\t ", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidMessage) {
			t.Fatalf("expected invalid_message for blank text, got %v", err)
		}
		if _, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0OK", "a\x00b", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidMessage) {
			t.Fatalf("expected invalid_message for NUL byte, got %v", err)
		}
		if _, err := adapter.SendDirectTextByE164(ctx, "+13135550002", "3EB0OK", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrInvalidTarget) {
			t.Fatalf("expected invalid_target for bot E.164, got %v", err)
		}
		if len(m.sendCalls) != 0 {
			t.Fatalf("preflight rejections must never touch wire; got %d calls", len(m.sendCalls))
		}

		// Definite pre-send errors returned from whatsmeow SendMessage.
		m.onSend = func(context.Context, types.JID, types.MessageID, string) (whatsmeow.SendResponse, error) {
			return whatsmeow.SendResponse{}, fmt.Errorf("%w: no LID for %s", whatsmeow.ErrRecipientNotOnWhatsApp, testPeerPN)
		}
		res, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0NOPE", "hi", disappearing{})
		if !asProtocolErrorCode(err, protoErrRecipientNotOnWhatsApp) || !isDefiniteProtocolPreSendError(err) {
			t.Fatalf("expected definite pre-send recipient_not_on_whatsapp, got %#v", err)
		}
		if res.MessageID != "" {
			t.Fatalf("expected empty result on definite pre-send failure, got %+v", res)
		}

		m.onSend = func(context.Context, types.JID, types.MessageID, string) (whatsmeow.SendResponse, error) {
			return whatsmeow.SendResponse{}, store.ErrDeviceDeleted
		}
		if _, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0DEL", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrNotReady) || !isDefiniteProtocolPreSendError(err) {
			t.Fatalf("expected definite pre-send not_ready on ErrDeviceDeleted, got %#v", err)
		}

		// Account mismatch preflight blocks send before wire.
		m.sendCalls = nil
		wrongID := testAccountIdentityFor(testOtherPhone)
		mismatchAdapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: wrongID, hasIdentity: true})
		if _, err := mismatchAdapter.SendDirectText(ctx, testPeerPN, "3EB0MIS", "hi", disappearing{}); !asProtocolErrorCode(err, protoErrAccountMismatch) || !isDefiniteProtocolPreSendError(err) {
			t.Fatalf("expected account_mismatch pre-send error, got %#v", err)
		}
		if len(m.sendCalls) != 0 {
			t.Fatal("account mismatch must block send before wire")
		}
	})
}

func TestSendGroupTextPermissionsAndPreSendGuarantees(t *testing.T) {
	ctx := context.Background()
	id := testAccountIdentityFor(testOwnPhoneDigits)

	t.Run("eligible group member sends once and returns group metadata", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		m.onGetGroupInfo = func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
			return &types.GroupInfo{
				JID:       jid,
				GroupName: types.GroupName{Name: "Weekend"},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
					{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
				},
			}, nil
		}
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})
		res, err := adapter.SendGroupText(ctx, testGroupJID, "3EB0GRP1", "On my way!")
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if m.groupInfoHits != 1 || len(m.sendCalls) != 1 {
			t.Fatalf("expected 1 GetGroupInfo and 1 SendTextMessage, got %d / %d", m.groupInfoHits, len(m.sendCalls))
		}
		if res.Group == nil || res.Group.Name != "Weekend" || !res.Group.CanSend {
			t.Fatalf("unexpected group metadata on result: %+v", res.Group)
		}
	})

	denyCases := []struct {
		name     string
		onInfo   func(context.Context, types.JID) (*types.GroupInfo, error)
		wantCode protocolErrorCode
	}{
		{
			name: "announce-only non-admin",
			onInfo: func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
				return &types.GroupInfo{
					JID:           jid,
					GroupAnnounce: types.GroupAnnounce{IsAnnounce: true},
					Participants:  []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID, IsAdmin: false}},
				}, nil
			},
			wantCode: protoErrGroupSendNotAllowed,
		},
		{
			name: "not in participant list",
			onInfo: func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
				return &types.GroupInfo{
					JID:          jid,
					Participants: []types.GroupParticipant{{JID: testPeerLID, LID: testPeerLID}},
				}, nil
			},
			wantCode: protoErrNotGroupMember,
		},
		{
			name: "suspended group",
			onInfo: func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
				return &types.GroupInfo{
					JID:          jid,
					Suspended:    true,
					Participants: []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID, IsAdmin: true}},
				}, nil
			},
			wantCode: protoErrGroupSuspended,
		},
		{
			name: "community parent",
			onInfo: func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
				return &types.GroupInfo{
					JID:          jid,
					GroupParent:  types.GroupParent{IsParent: true},
					Participants: []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID, IsAdmin: true}},
				}, nil
			},
			wantCode: protoErrGroupSendNotAllowed,
		},
		{
			name: "server says not in group",
			onInfo: func(context.Context, types.JID) (*types.GroupInfo, error) {
				return nil, whatsmeow.ErrNotInGroup
			},
			wantCode: protoErrNotGroupMember,
		},
		{
			name: "server says group not found",
			onInfo: func(context.Context, types.JID) (*types.GroupInfo, error) {
				return nil, whatsmeow.ErrGroupNotFound
			},
			wantCode: protoErrGroupNotFound,
		},
		{
			name: "group info IQ timeout is still definite pre-send",
			onInfo: func(context.Context, types.JID) (*types.GroupInfo, error) {
				return nil, whatsmeow.ErrIQTimedOut
			},
			wantCode: protoErrTimeout,
		},
	}

	for _, tc := range denyCases {
		t.Run(tc.name, func(t *testing.T) {
			m := newFakeWAMessenger(testOwnADPN, testOwnLID)
			m.onGetGroupInfo = tc.onInfo
			adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})
			_, err := adapter.SendGroupText(ctx, testGroupJID, "3EB0GRPDENY", "hello")
			if !asProtocolErrorCode(err, tc.wantCode) || !isDefiniteProtocolPreSendError(err) {
				t.Fatalf("expected definite pre-send %q, got %#v", tc.wantCode, err)
			}
			if len(m.sendCalls) != 0 {
				t.Fatalf("denied group send must never call SendTextMessage; got %d calls", len(m.sendCalls))
			}
		})
	}

	t.Run("non-group target rejected by SendGroupText", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})
		if _, err := adapter.SendGroupText(ctx, testPeerPN, "3EB0BADGRP", "hi"); !asProtocolErrorCode(err, protoErrInvalidTarget) {
			t.Fatalf("expected invalid_target, got %v", err)
		}
		if m.groupInfoHits != 0 || len(m.sendCalls) != 0 {
			t.Fatal("invalid group JID must not hit network")
		}
	})
}

func TestMarkReadAndBuildGroupMarkReadRequests(t *testing.T) {
	ctx := context.Background()
	clock := newFakeClock(time.Date(2026, 12, 19, 13, 0, 0, 0, time.UTC))
	m := newFakeWAMessenger(testOwnADPN, testOwnLID)
	m.addLIDMapping(testPeerLID, testPeerPN)
	adapter := newProtocolAdapter(protocolAdapterOptions{client: m, now: clock.Now})

	// Direct chat with read receipts enabled -> ReceiptTypeRead, empty sender, deduped IDs.
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testPeerLID,
		MessageIDs:      []types.MessageID{"M1", "M2", "M1"},
		SendReadReceipt: true,
	}); err != nil {
		t.Fatalf("MarkRead direct read: %v", err)
	}
	if len(m.markReadCalls) != 1 {
		t.Fatalf("expected 1 MarkRead call, got %d", len(m.markReadCalls))
	}
	c := m.markReadCalls[0]
	if c.chat != testPeerLID || !c.sender.IsEmpty() || c.receiptType != types.ReceiptTypeRead ||
		!slices.Equal(c.ids, []types.MessageID{"M1", "M2"}) || !c.timestamp.Equal(clock.Now()) {
		t.Fatalf("unexpected direct MarkRead call: %+v", c)
	}

	// Direct chat with read receipts disabled -> ReceiptTypeReadSelf.
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testPeerPN,
		MessageIDs:      []types.MessageID{"M3"},
		SendReadReceipt: false,
	}); err != nil {
		t.Fatalf("MarkRead direct read-self: %v", err)
	}
	if m.markReadCalls[1].receiptType != types.ReceiptTypeReadSelf {
		t.Fatalf("expected ReceiptTypeReadSelf, got %q", m.markReadCalls[1].receiptType)
	}

	// Self-chat always forces ReceiptTypeReadSelf.
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testOwnPN,
		MessageIDs:      []types.MessageID{"SELF1"},
		SendReadReceipt: true,
	}); err != nil {
		t.Fatalf("MarkRead self-chat: %v", err)
	}
	if m.markReadCalls[2].receiptType != types.ReceiptTypeReadSelf {
		t.Fatalf("expected ReceiptTypeReadSelf for self-chat, got %q", m.markReadCalls[2].receiptType)
	}

	// Group chat requires non-self Sender.
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testGroupJID,
		MessageIDs:      []types.MessageID{"G1"},
		SendReadReceipt: true,
	}); !asProtocolErrorCode(err, protoErrInvalidTarget) {
		t.Fatalf("group MarkRead without Sender must fail invalid_target, got %v", err)
	}
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testGroupJID,
		Sender:          testOwnLID,
		MessageIDs:      []types.MessageID{"G1"},
		SendReadReceipt: true,
	}); !asProtocolErrorCode(err, protoErrInvalidTarget) {
		t.Fatalf("group MarkRead with own Sender must fail invalid_target, got %v", err)
	}
	if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
		Chat:            testGroupJID,
		Sender:          types.JID{User: testPeerLIDUser, Device: 3, Server: types.HiddenUserServer},
		MessageIDs:      []types.MessageID{"G1"},
		SendReadReceipt: true,
	}); err != nil {
		t.Fatalf("group MarkRead valid: %v", err)
	}
	if m.markReadCalls[3].sender != testPeerLID {
		t.Fatalf("expected group MarkRead sender normalized to non-AD %s, got %s", testPeerLID, m.markReadCalls[3].sender)
	}

	// Multi-author group partitioning helper.
	reqs, err := BuildGroupMarkReadRequests(testGroupJID, []ProtocolMarkReadItem{
		{MessageID: "G1", Sender: testPeerLID},
		{MessageID: "G2", Sender: testOtherLID},
		{MessageID: "G3", Sender: testPeerLID},
		{MessageID: "G1", Sender: testPeerLID},
	}, clock.Now(), false)
	if err != nil {
		t.Fatalf("BuildGroupMarkReadRequests: %v", err)
	}
	if len(reqs) != 2 || reqs[0].Sender != testPeerLID || !slices.Equal(reqs[0].MessageIDs, []types.MessageID{"G1", "G3"}) ||
		reqs[1].Sender != testOtherLID || !slices.Equal(reqs[1].MessageIDs, []types.MessageID{"G2"}) || reqs[0].SendReadReceipt {
		t.Fatalf("unexpected partitioned group MarkRead requests: %+v", reqs)
	}
}

func TestTypingPresenceLookupsAndLogoutSafety(t *testing.T) {
	ctx := context.Background()
	id := testAccountIdentityFor(testOwnPhoneDigits)

	t.Run("typing and presence", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})

		if err := adapter.SendTyping(ctx, testPeerLID, ProtocolTypingComposing); err != nil {
			t.Fatalf("SendTyping: %v", err)
		}
		if err := adapter.SendTyping(ctx, testOwnPN, ProtocolTypingComposing); !asProtocolErrorCode(err, protoErrInvalidTarget) {
			t.Fatalf("expected invalid_target for self typing, got %v", err)
		}
		if err := adapter.SetOnlinePresence(ctx, true); err != nil {
			t.Fatalf("SetOnlinePresence(true): %v", err)
		}
		if err := adapter.SetOnlinePresence(ctx, false); err != nil {
			t.Fatalf("SetOnlinePresence(false): %v", err)
		}
		if len(m.typingCalls) != 1 || m.typingCalls[0].state != types.ChatPresenceComposing || m.typingCalls[0].media != types.ChatPresenceMediaText {
			t.Fatalf("unexpected typing calls: %+v", m.typingCalls)
		}
		if !slices.Equal(m.presenceCalls, []types.Presence{types.PresenceAvailable, types.PresenceUnavailable}) {
			t.Fatalf("unexpected presence calls: %+v", m.presenceCalls)
		}
	})

	t.Run("LookupPhoneNumber and ListJoinedGroups", func(t *testing.T) {
		m := newFakeWAMessenger(testOwnADPN, testOwnLID)
		m.onIsOnWhatsApp = func(_ context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error) {
			if !slices.Equal(phones, []string{testPeerE164}) {
				t.Fatalf("unexpected phones query: %+v", phones)
			}
			return []types.IsOnWhatsAppResponse{{
				Query:       testPeerE164,
				JID:         testPeerLID,
				PhoneNumber: testPeerPN,
				IsIn:        true,
				VerifiedName: &types.VerifiedName{
					Details: &waVnameCert.VerifiedNameCertificate_Details{VerifiedName: proto.String("Alice Co")},
				},
			}}, nil
		}
		m.onGetJoinedGroups = func(context.Context) ([]*types.GroupInfo, error) {
			return []*types.GroupInfo{
				{
					JID:          testGroupJID,
					GroupName:    types.GroupName{Name: "Active"},
					Participants: []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID}},
				},
				{
					JID:           testLegacyGroup,
					GroupName:     types.GroupName{Name: "Announce"},
					GroupAnnounce: types.GroupAnnounce{IsAnnounce: true},
					Participants:  []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID, IsAdmin: false}},
				},
			}, nil
		}
		adapter := newProtocolAdapter(protocolAdapterOptions{client: m, identity: id, hasIdentity: true})

		res, err := adapter.LookupPhoneNumber(ctx, testPeerE164)
		if err != nil {
			t.Fatalf("LookupPhoneNumber: %v", err)
		}
		if !res.Registered || res.Peer.PN != testPeerPN || res.Peer.LID != testPeerLID || res.BusinessName != "Alice Co" {
			t.Fatalf("unexpected lookup result: %+v", res)
		}

		groups, err := adapter.ListJoinedGroups(ctx)
		if err != nil {
			t.Fatalf("ListJoinedGroups: %v", err)
		}
		if len(groups) != 2 || !groups[0].CanSend || groups[1].CanSend || groups[1].CannotSendReason != ProtocolGroupDenyAnnounceOnly {
			t.Fatalf("unexpected joined groups: %+v", groups)
		}
	})

	t.Run("LogoutLinkedDevice unlinks ONLY linked companion device matching accountIdentity", func(t *testing.T) {
		// Rejects primary device (Device == 0).
		primary := newFakeWAMessenger(testOwnPN, testOwnLID)
		primaryAdapter := newProtocolAdapter(protocolAdapterOptions{client: primary, identity: id, hasIdentity: true})
		if err := primaryAdapter.LogoutLinkedDevice(ctx); !asProtocolErrorCode(err, protoErrNotLinkedDevice) {
			t.Fatalf("expected not_linked_device for Device==0, got %v", err)
		}
		if primary.logoutCount != 0 {
			t.Fatal("primary device must never call Logout")
		}

		// Rejects mismatched account.
		mismatched := newFakeWAMessenger(testOwnADPN, testOwnLID)
		wrongID := testAccountIdentityFor(testOtherPhone)
		mismatchAdapter := newProtocolAdapter(protocolAdapterOptions{client: mismatched, identity: wrongID, hasIdentity: true})
		if err := mismatchAdapter.LogoutLinkedDevice(ctx); !asProtocolErrorCode(err, protoErrAccountMismatch) {
			t.Fatalf("expected account_mismatch, got %v", err)
		}
		if mismatched.logoutCount != 0 {
			t.Fatal("mismatched account must never call Logout")
		}

		// Succeeds for matched linked companion device (Device > 0).
		linked := newFakeWAMessenger(testOwnADPN, testOwnLID)
		linkedAdapter := newProtocolAdapter(protocolAdapterOptions{client: linked, identity: id, hasIdentity: true})
		if err := linkedAdapter.LogoutLinkedDevice(ctx); err != nil {
			t.Fatalf("LogoutLinkedDevice: %v", err)
		}
		if linked.logoutCount != 1 || !linked.IsStoreDeleted() || linked.IsConnected() {
			t.Fatalf("expected single Logout call clearing only this device, count=%d", linked.logoutCount)
		}
	})
}

func TestProtocolErrorsNeverLeakPIIOrBodies(t *testing.T) {
	ctx := context.Background()
	secretBody := "TOP-SECRET-BODY-98765"
	leakyErr := fmt.Errorf("upstream failed for %s (%s / %s / %s) body=%q",
		testPeerE164, testPeerPN.String(), testPeerLID.String(), testGroupJID.String(), secretBody)

	m := newFakeWAMessenger(testOwnADPN, testOwnLID)
	m.onSend = func(context.Context, types.JID, types.MessageID, string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{}, leakyErr
	}
	m.onIsOnWhatsApp = func(context.Context, []string) ([]types.IsOnWhatsAppResponse, error) {
		return nil, leakyErr
	}
	m.onGetGroupInfo = func(context.Context, types.JID) (*types.GroupInfo, error) {
		return nil, leakyErr
	}
	m.onGetJoinedGroups = func(context.Context) ([]*types.GroupInfo, error) {
		return nil, leakyErr
	}
	m.onMarkRead = func(context.Context, []types.MessageID, time.Time, types.JID, types.JID, types.ReceiptType) error {
		return leakyErr
	}
	m.onChatPresence = func(context.Context, types.JID, types.ChatPresence, types.ChatPresenceMedia) error {
		return leakyErr
	}
	m.onPresence = func(context.Context, types.Presence) error {
		return leakyErr
	}
	m.onLogout = func(context.Context) error {
		return leakyErr
	}
	m.onPutLIDMapping = func(context.Context, types.JID, types.JID) error {
		return leakyErr
	}
	m.lidLookupErr = leakyErr
	m.contactLookupErr = leakyErr

	adapter := newProtocolAdapter(protocolAdapterOptions{client: m})

	var errs []error
	_, err := adapter.SendDirectText(ctx, testPeerPN, "3EB0PII1", secretBody, disappearing{})
	errs = append(errs, err)
	_, err = adapter.SendDirectTextByE164(ctx, testPeerE164, "3EB0PII2", secretBody, disappearing{})
	errs = append(errs, err)
	_, err = adapter.SendGroupText(ctx, testGroupJID, "3EB0PII3", secretBody)
	errs = append(errs, err)
	errs = append(errs, adapter.MarkRead(ctx, ProtocolMarkReadRequest{Chat: testPeerPN, MessageIDs: []types.MessageID{"M1"}, SendReadReceipt: true}))
	errs = append(errs, adapter.SendTyping(ctx, testPeerPN, ProtocolTypingComposing))
	errs = append(errs, adapter.SetOnlinePresence(ctx, true))
	_, err = adapter.LookupPhoneNumber(ctx, testPeerE164)
	errs = append(errs, err)
	_, err = adapter.GetGroupMetadata(ctx, testGroupJID)
	errs = append(errs, err)
	_, err = adapter.ListJoinedGroups(ctx)
	errs = append(errs, err)
	errs = append(errs, adapter.LogoutLinkedDevice(ctx))
	errs = append(errs, adapter.StoreLIDMapping(ctx, testPeerLID, testPeerPN))
	_, err = adapter.ResolveLocalIdentity(ctx, testPeerLID)
	errs = append(errs, err)
	_, err = adapter.LookupLocalContact(ctx, testPeerPN)
	errs = append(errs, err)

	sensitive := []string{testPeerPhoneDigits, testPeerE164, testPeerLIDUser, testGroupUser, secretBody, "upstream failed"}
	for i, e := range errs {
		if e == nil {
			t.Fatalf("error %d unexpectedly nil", i)
		}
		if _, ok := asProtocolError(e); !ok {
			t.Fatalf("error %d (%v) is not a *protocolError", i, e)
		}
		msg := e.Error()
		for _, bad := range sensitive {
			if strings.Contains(msg, bad) {
				t.Fatalf("error %d leaked %q in %q", i, bad, msg)
			}
		}
	}
}

func TestProtocolAdapterConcurrentRaceSafety(t *testing.T) {
	ctx := context.Background()
	clock := newFakeClock(time.Date(2026, 12, 19, 14, 0, 0, 0, time.UTC))
	m := newFakeWAMessenger(testOwnADPN, testOwnLID)
	m.addLIDMapping(testPeerLID, testPeerPN)
	m.setContact(testPeerPN, types.ContactInfo{Found: true, FullName: "Alice Concurrent"})
	m.onGetGroupInfo = func(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
		return &types.GroupInfo{
			JID:          jid,
			GroupName:    types.GroupName{Name: "Race Group"},
			Participants: []types.GroupParticipant{{JID: testOwnLID, LID: testOwnLID}},
		}, nil
	}

	adapter := newProtocolAdapter(protocolAdapterOptions{
		client:      m,
		identity:    testAccountIdentityFor(testOwnPhoneDigits),
		hasIdentity: true,
		now:         clock.Now,
	})

	// Shared read-only event structs passed concurrently to ExtractEvent.
	sharedMsg := &events.Message{
		Info: types.MessageInfo{
			MessageSource: types.MessageSource{Chat: testPeerLID, Sender: testPeerLID, SenderAlt: testPeerPN},
			ID:            "RACE-MSG-1",
			Timestamp:     clock.Now(),
		},
		RawMessage: &waE2E.Message{
			EphemeralMessage: &waE2E.FutureProofMessage{
				Message: &waE2E.Message{Conversation: proto.String("concurrent hello")},
			},
		},
	}
	sharedReceipt := &events.Receipt{
		MessageSource: types.MessageSource{Chat: testPeerLID, Sender: testPeerLID},
		MessageIDs:    []types.MessageID{"RACE-MSG-1"},
		Timestamp:     clock.Now(),
		Type:          types.ReceiptTypeRead,
	}
	sharedTyping := &events.ChatPresence{
		MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testPeerLID, IsGroup: true},
		State:         types.ChatPresenceComposing,
	}

	var wg sync.WaitGroup
	errCh := make(chan error, 64)
	for g := 0; g < 16; g++ {
		wg.Add(1)
		go func(worker int) {
			defer wg.Done()
			for i := 0; i < 20; i++ {
				if _, ok := adapter.ExtractEvent(ctx, sharedMsg); !ok {
					errCh <- errors.New("ExtractEvent(sharedMsg) failed")
					return
				}
				if _, ok := adapter.ExtractEvent(ctx, sharedReceipt); !ok {
					errCh <- errors.New("ExtractEvent(sharedReceipt) failed")
					return
				}
				if _, ok := adapter.ExtractEvent(ctx, sharedTyping); !ok {
					errCh <- errors.New("ExtractEvent(sharedTyping) failed")
					return
				}
				if _, err := adapter.ResolveLocalIdentity(ctx, testPeerLID); err != nil {
					errCh <- err
					return
				}
				if _, err := adapter.LookupLocalContact(ctx, testPeerLID); err != nil {
					errCh <- err
					return
				}
				msgID, err := adapter.GenerateMessageID()
				if err != nil {
					errCh <- err
					return
				}
				if worker%2 == 0 {
					if _, err := adapter.SendDirectText(ctx, testPeerLID, msgID, "ping", disappearing{}); err != nil {
						errCh <- err
						return
					}
				} else {
					if _, err := adapter.SendGroupText(ctx, testGroupJID, msgID, "group ping"); err != nil {
						errCh <- err
						return
					}
				}
				if err := adapter.MarkRead(ctx, ProtocolMarkReadRequest{
					Chat:            testPeerLID,
					MessageIDs:      []types.MessageID{"RACE-MSG-1"},
					SendReadReceipt: false,
				}); err != nil {
					errCh <- err
					return
				}
			}
		}(g)
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("concurrent worker error: %v", err)
	}
}
