package main

import (
	"context"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Someone who is not in the group (made up).
var (
	testStrangerPN  = types.NewJID("31655501234", types.DefaultUserServer)
	testStrangerLID = types.NewJID("400000000000004", types.HiddenUserServer)
)

// onDevice is a JID as WhatsApp names one of a person's devices.
func onDevice(j types.JID, device uint16) types.JID {
	j.Device = device
	return j
}

// weekendGroup is Alex, Peer and Other; size is the size WhatsApp states
// (0: none stated).
func weekendGroup(size int, extra ...types.GroupParticipant) *types.GroupInfo {
	return &types.GroupInfo{
		JID:       testGroupJID,
		GroupName: types.GroupName{Name: "Weekend"},
		Participants: append([]types.GroupParticipant{
			{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
			{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
			{JID: testOtherLID, LID: testOtherLID, PhoneNumber: testOtherPN},
		}, extra...),
		ParticipantCount: size,
	}
}

func groupHarness(t *testing.T, g *types.GroupInfo, opts harnessOpts) (*harness, contract.WhatsAppChat) {
	t.Helper()
	setup := opts.setup
	opts.setup = func(f *linkFake) {
		f.groups[testGroupJID] = g
		if setup != nil {
			setup(f)
		}
	}
	h := newHarness(t, opts)
	h.cli().emit(textEvent("G-1", groupFrom(testGroupJID, testPeerLID, testPeerPN), time.Now(), "Plans?"))
	var gchat contract.WhatsAppChat
	waitFor(t, "group metadata", func() bool {
		for _, c := range h.chats() {
			if c.Kind == contract.WhatsAppChatGroup && c.Name == "Weekend" {
				gchat = c
				return true
			}
		}
		return false
	})
	return h, gchat
}

func groupReceipt(sender, senderAlt types.JID, typ types.ReceiptType, id types.MessageID) *events.Receipt {
	return receiptEvent(groupFrom(testGroupJID, sender, senderAlt), typ, id)
}

func expectStatus(t *testing.T, h *harness, id contract.WhatsAppMessageID, want contract.WhatsAppMessageStatus, why string) {
	t.Helper()
	if s := h.message(id).Status; s != want {
		t.Fatalf("%s: status %s, want %s", why, s, want)
	}
}

// Every member listed at the send counts once, whichever address and
// device their receipt names; nobody else counts; the list and the
// receipts survive a restart.
func TestGroupReceiptsCountEachListedMemberOnce(t *testing.T) {
	g := weekendGroup(0)
	g.Participants[2] = types.GroupParticipant{JID: testOtherLID, LID: testOtherLID} // number hidden
	h, gchat := groupHarness(t, g, harnessOpts{})
	cli := h.cli()
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Saturday"})
	id := sent.Message.MessageID
	waID := h.svc.inbox.waIDForTest(t, id)

	cli.emit(groupReceipt(onDevice(testStrangerLID, 7), types.EmptyJID, types.ReceiptTypeDelivered, waID))
	cli.emit(groupReceipt(onDevice(testPeerLID, 12), types.EmptyJID, types.ReceiptTypeDelivered, waID))
	cli.emit(groupReceipt(onDevice(testPeerPN, 3), types.EmptyJID, types.ReceiptTypeRead, waID))
	expectStatus(t, h, id, contract.WhatsAppSent, "one member by both addresses and a stranger")

	h.restart()
	cli = h.cli()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	cli.emit(groupReceipt(onDevice(testStrangerPN, 1), types.EmptyJID, types.ReceiptTypeRead, waID))
	expectStatus(t, h, id, contract.WhatsAppSent, "a stranger's read after a restart")
	cli.emit(groupReceipt(onDevice(testOtherPN, 2), onDevice(testOtherLID, 2), types.ReceiptTypeDelivered, waID))
	expectStatus(t, h, id, contract.WhatsAppDelivered, "every member delivered")
	cli.emit(groupReceipt(onDevice(testOtherLID, 5), types.EmptyJID, types.ReceiptTypeRead, waID))
	expectStatus(t, h, id, contract.WhatsAppRead, "every member read")
}

// Receipts that overtake the send's own result, before Link has the
// group's member list, count once the list is in.
func TestGroupReceiptsBeforeTheSendReturnCount(t *testing.T) {
	h, gchat := groupHarness(t, weekendGroup(3), harnessOpts{setup: func(f *linkFake) {
		f.onSend = func(_ context.Context, c *fakeWAClient, _ types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
			c.emit(groupReceipt(onDevice(testPeerLID, 12), types.EmptyJID, types.ReceiptTypeDelivered, id))
			c.emit(groupReceipt(onDevice(testOtherPN, 4), types.EmptyJID, types.ReceiptTypeDelivered, id))
			return whatsmeow.SendResponse{ID: id, Timestamp: time.Now()}, nil
		}
	}})
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Quick"})
	if sent.Message.Status != contract.WhatsAppDelivered {
		t.Fatalf("status = %s, want delivered", sent.Message.Status)
	}
}

// A member list Link cannot trust never lets receipts make a message
// delivered or read.
func TestIncompleteGroupListNeverMakesDelivered(t *testing.T) {
	for name, g := range map[string]*types.GroupInfo{
		"size": weekendGroup(4), // more members than listed
		"unresolved": weekendGroup(0, types.GroupParticipant{
			JID: types.NewJID("", types.HiddenUserServer),
		}),
		"shared": weekendGroup(0, types.GroupParticipant{ // two members, one address
			JID: testStrangerLID, LID: testStrangerLID, PhoneNumber: testOtherPN,
		}),
	} {
		t.Run(name, func(t *testing.T) {
			h, gchat := groupHarness(t, g, harnessOpts{})
			cli := h.cli()
			sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Saturday"})
			id := sent.Message.MessageID
			waID := h.svc.inbox.waIDForTest(t, id)
			for _, who := range [][2]types.JID{{testPeerLID, testPeerPN}, {testOtherLID, testOtherPN}, {testStrangerLID, testStrangerPN}} {
				cli.emit(groupReceipt(onDevice(who[0], 1), onDevice(who[1], 1), types.ReceiptTypeRead, waID))
			}
			expectStatus(t, h, id, contract.WhatsAppSent, "every member read an incompletely listed group")
		})
	}
}

// A direct chat's message moves only on its own peer's receipts.
func TestDirectReceiptsComeOnlyFromTheChatsPeer(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hi"})
	id := sent.Message.MessageID
	waID := h.svc.inbox.waIDForTest(t, id)
	ib := h.svc.inbox
	apply := func(ev *ProtocolReceiptEvent) {
		t.Helper()
		ev.MessageIDs = []types.MessageID{waID}
		ib.mu.Lock()
		gen := ib.gen
		ib.mu.Unlock()
		if err := ib.applyReceipt(context.Background(), gen, ev); err != nil {
			t.Fatal(err)
		}
	}
	peer := ProtocolPeerIdentity{RawJID: testPeerPN, PN: testPeerPN, E164: testPeerE164, Aliases: []types.JID{testPeerPN}}
	stranger := ProtocolPeerIdentity{RawJID: testStrangerPN, PN: testStrangerPN, LID: testStrangerLID, Aliases: []types.JID{testStrangerPN, testStrangerLID}}
	self := ProtocolPeerIdentity{RawJID: testOwnPN, PN: testOwnPN, LID: testOwnLID, IsSelf: true, Aliases: []types.JID{testOwnPN, testOwnLID}}
	for why, ev := range map[string]*ProtocolReceiptEvent{
		"a stranger in the peer's name":    {Chat: buildDirectChatIdentity(peer), Origin: ProtocolReceiptOriginPeer, Kind: ProtocolReceiptRead, Actor: stranger},
		"Alex's own receipt as the peer's": {Chat: buildDirectChatIdentity(peer), Origin: ProtocolReceiptOriginPeer, Kind: ProtocolReceiptRead, Actor: self},
		"a self-chat receipt from the peer": {
			Chat: buildDirectChatIdentity(peer), Origin: ProtocolReceiptOriginSelfChat, Kind: ProtocolReceiptRead, Actor: peer,
		},
		"a self-chat receipt in a peer's chat": {
			Chat: buildDirectChatIdentity(peer), Origin: ProtocolReceiptOriginSelfChat, Kind: ProtocolReceiptRead, Actor: self,
		},
	} {
		apply(ev)
		expectStatus(t, h, id, contract.WhatsAppSent, why)
	}
	apply(&ProtocolReceiptEvent{Chat: buildDirectChatIdentity(peer), Origin: ProtocolReceiptOriginPeer, Kind: ProtocolReceiptDelivered, Actor: peer})
	expectStatus(t, h, id, contract.WhatsAppDelivered, "the peer's receipt")
}
