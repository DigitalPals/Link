package main

import (
	"bytes"
	"compress/zlib"
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

func (f *linkFake) requestHistory(_ context.Context, anchor *types.MessageInfo) error {
	if f.onHistory != nil {
		return f.onHistory(anchor)
	}
	return errors.New("no history available")
}

func (*linkFake) downloadHistory(context.Context, *waE2E.HistorySyncNotification) ([]byte, error) {
	return nil, errors.New("no remote download")
}

func historyText(id string, at time.Time, fromMe bool) *waHistorySync.HistorySyncMsg {
	return &waHistorySync.HistorySyncMsg{Message: &waWeb.WebMessageInfo{
		Key:              &waCommon.MessageKey{ID: &id, FromMe: &fromMe},
		MessageTimestamp: proto.Uint64(uint64(at.Unix())),
		Message:          &waE2E.Message{Conversation: &id},
	}}
}

func historyBatch(jid types.JID, ms ...*waHistorySync.HistorySyncMsg) *waHistorySync.HistorySync {
	return &waHistorySync.HistorySync{
		SyncType:      waHistorySync.HistorySync_ON_DEMAND.Enum(),
		Conversations: []*waHistorySync.Conversation{{ID: proto.String(jid.String()), Messages: ms}},
	}
}

func compressedHistory(t *testing.T, batch *waHistorySync.HistorySync) []byte {
	t.Helper()
	raw, err := proto.Marshal(batch)
	if err != nil {
		t.Fatal(err)
	}
	var blob bytes.Buffer
	z := zlib.NewWriter(&blob)
	if _, err := z.Write(raw); err != nil {
		t.Fatal(err)
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return blob.Bytes()
}

func TestHistoryBootstrapAndReplay(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	c := h.cli()
	now := time.Now().Truncate(time.Second)
	c.emit(textEvent("live", directFrom(testPeerPN), now, "Newest"))
	start := h.changes("").Cursor
	expired := historyText("expired", now.Add(-time.Hour), false)
	expired.Message.EphemeralDuration = proto.Uint32(60)
	deleted := historyText("deleted", now, false)
	deleted.Message.MessageStubType = waWeb.WebMessageInfo_REVOKE.Enum()
	once := historyText("once", now.Add(-time.Minute), false)
	once.Message.Message = imageEvent("once", directFrom(testPeerPN), now, "private", true).Message
	batch := historyBatch(testPeerLID, historyText("live", now, false), historyText("reply", now, true),
		historyText("archive", now.Add(-time.Hour), false), expired, deleted, once,
		historyText("too-old", now.Add(-91*24*time.Hour), false), historyText("future", now.Add(time.Hour), false))
	batch.SyncType = waHistorySync.HistorySync_INITIAL_BOOTSTRAP.Enum()
	batch.Conversations[0].PnJID = proto.String(testPeerPN.String())
	group := historyText("group", now.Add(-time.Minute), false)
	group.Message.Participant = proto.String(testOtherPN.String())
	group.Message.PushName = proto.String("Milo")
	batch.Conversations = append(batch.Conversations,
		&waHistorySync.Conversation{ID: proto.String(testGroupJID.String()), Name: proto.String("Weekend"), Messages: []*waHistorySync.HistorySyncMsg{group}},
		&waHistorySync.Conversation{ID: proto.String(testOtherPN.String()), Locked: proto.Bool(true), Messages: []*waHistorySync.HistorySyncMsg{historyText("locked", now, false)}})
	notice := &waE2E.HistorySyncNotification{SyncType: waE2E.HistorySyncType_INITIAL_BOOTSTRAP.Enum(), InitialHistBootstrapInlinePayload: compressedHistory(t, batch)}
	msg := &events.Message{Message: &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
		Type: waE2E.ProtocolMessage_HISTORY_SYNC_NOTIFICATION.Enum(), HistorySyncNotification: notice,
	}}}
	// A history notification from a contact must not import anything.
	// Use a different message, then wait for the following trusted batch
	// to pass through the same serial worker.
	spoof := historyBatch(testOtherPN, historyText("spoof", now, false))
	bad := &events.Message{Message: proto.Clone(msg.Message).(*waE2E.Message)}
	bad.Info.MessageSource = directFrom(testPeerPN)
	bad.Message.ProtocolMessage.HistorySyncNotification.InitialHistBootstrapInlinePayload = compressedHistory(t, spoof)
	c.emit(bad)
	msg.Info.MessageSource = types.MessageSource{Chat: testOwnPN, Sender: testOwnPN, IsFromMe: true}
	c.emit(msg)
	waitFor(t, "group import", func() bool {
		for _, chat := range h.chats() {
			if chat.Kind == contract.WhatsAppChatGroup {
				return true
			}
		}
		return false
	})
	h.svc.importHistory(historyJob{source: c, gen: h.svc.inbox.generation(), data: batch})
	ch := h.changes(start)
	if len(ch.Notify) != 0 || len(ch.Messages) != 4 || h.status().UnreadMessages != 1 || len(c.reads()) != 0 {
		t.Fatalf("unexpected history side effects: messages=%d notify=%d unread=%d reads=%d", len(ch.Messages), len(ch.Notify), h.status().UnreadMessages, len(c.reads()))
	}
	chat := chatByPhone(t, h.chats(), testPeerE164)
	msgs := h.messages(chat.ChatID)
	if len(msgs) != 4 || msgs[0].Origin != contract.WhatsAppFromPrimary || msgs[2].Text != "" || msgs[3].Text != "archive" {
		t.Fatal("duplicate, misplaced, expired or view-once content")
	}
	for _, chat := range h.chats() {
		if chat.Kind == contract.WhatsAppChatGroup && (chat.Name != "Weekend" || chat.LastMessage.Sender == nil || chat.LastMessage.Sender.Name != "Milo") {
			t.Fatal("lost group or sender")
		}
	}
	var hits contract.WhatsAppSearchResponse
	h.ok(contract.BridgeOpSearch, contract.WhatsAppSearchRequest{Query: "archive"}, &hits)
	if len(hits.Hits) != 1 || hits.Hits[0].Message == nil {
		t.Fatal("import not searchable")
	}
}

func TestHistoryRecentOncePerLink(t *testing.T) {
	req := recentHistoryRequest().GetProtocolMessage().GetPeerDataOperationRequestMessage()
	recent := req.GetRecentConversationsOnDemandRequest()
	if req.GetPeerDataOperationRequestType() != waE2E.PeerDataOperationRequestType_RECENT_CONVERSATIONS_ON_DEMAND_REQUEST ||
		recent.GetConversationCount() != 50 || recent.GetMessagesPerConversation() != historyPageSize {
		t.Fatal("expected a bounded recent conversations request")
	}
	var requests atomic.Int32
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onHistory = func(anchor *types.MessageInfo) error {
			if anchor != nil {
				return errors.New("unexpected anchor")
			}
			requests.Add(1)
			f.emit(&events.HistorySync{Data: historyBatch(testPeerPN, historyText("older", time.Now().Add(-time.Hour), false))})
			return nil
		}
	}})
	h.svc.requestRecent(h.svc.inbox.generation())
	waitFor(t, "recent chat", func() bool { return len(h.chats()) == 1 })
	h.restart()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	h.svc.requestRecent(h.svc.inbox.generation())
	if requests.Load() != 1 || len(h.chats()) != 1 {
		t.Fatal("recent request replayed or lost across restart")
	}
}

func TestHistoryStalePausedOrForged(t *testing.T) {
	var requests atomic.Int32
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onHistory = func(anchor *types.MessageInfo) error {
			if anchor != nil {
				requests.Add(1)
			}
			return errors.New("offline")
		}
	}})
	now := time.Now()
	h.cli().emit(textEvent("boundary", directFrom(testPeerPN), now, "live"))
	chat := h.chats()[0].ChatID
	page := contract.WhatsAppBridgePage{ChatID: chat, Limit: 10, ArrivalOrder: true}
	var out contract.WhatsAppMessagesResponse
	h.ok(contract.BridgeOpMessages, page, &out)
	before, ok := contract.ParseWhatsAppPageCursor(out.HistoryBefore, "wm_")
	if !ok {
		t.Fatal("missing history cursor")
	}
	before.ID = string(contract.NewWhatsAppMessageID())
	page.Before = before.String()
	h.ok(contract.BridgeOpMessages, page, nil)
	page.Before = out.HistoryBefore
	h.ok(contract.BridgeOpMessages, page, nil)
	h.ok(contract.BridgeOpMessages, page, nil)
	if requests.Load() != 1 {
		t.Fatal("forged or duplicate request")
	}
	job := historyJob{source: h.cli(), gen: h.svc.inbox.generation(), data: historyBatch(testPeerPN, historyText("stale", now.Add(-time.Hour), false))}
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: proto.Bool(true)}, nil)
	h.svc.importHistory(job)
	if len(h.messages(chat)) != 1 {
		t.Fatal("imported while paused")
	}
	if err := h.svc.inbox.purge(t.Context(), false); err != nil {
		t.Fatal(err)
	}
	h.svc.importHistory(job)
	if n, err := h.svc.inbox.countMessagesForTest(); err != nil || n != 0 {
		t.Fatal("stale history survived purge")
	}
}

func TestHistoryCannotUndoEarlierDeletions(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	c := h.cli()
	at := time.Now().Add(-time.Hour)
	c.emit(&events.ClearChat{JID: testPeerPN, Timestamp: at})
	c.emit(&events.DeleteForMe{ChatJID: testPeerPN, MessageID: "gone", Timestamp: time.Now()})
	c.emit(revokeEvent("revoke", directFrom(testPeerPN), testPeerPN, "revoked", false))
	h.restart()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	data := historyBatch(testPeerLID, historyText("cleared", at.Add(-time.Hour), false),
		historyText("gone", at.Add(time.Minute), false), historyText("revoked", at.Add(time.Minute), false),
		historyText("kept", at.Add(2*time.Minute), false))
	data.Conversations[0].PnJID = proto.String(testPeerPN.String())
	h.svc.importHistory(historyJob{source: h.cli(), gen: h.svc.inbox.generation(), data: data})
	chat := chatByPhone(t, h.chats(), testPeerE164)
	if msgs := h.messages(chat.ChatID); len(msgs) != 1 || msgs[0].Text != "kept" {
		t.Fatal("late history restored deleted messages")
	}
}

func TestHistoryUsesOriginalExpiration(t *testing.T) {
	clock := ephemeralClock()
	h := newHarness(t, harnessOpts{now: clock.Now})
	now := clock.Now()
	m := historyText("short", now.Add(-time.Hour), false)
	m.Message.EphemeralDuration = proto.Uint32(24 * 60 * 60)
	m.Message.EphemeralExpirationTimestamp = proto.Uint64(uint64(now.Add(time.Minute).Unix()))
	job := historyJob{source: h.cli(), gen: h.svc.inbox.generation(), data: historyBatch(testPeerPN, m)}
	h.svc.importHistory(job)
	chat := chatByPhone(t, h.chats(), testPeerE164)
	if len(h.messages(chat.ChatID)) != 1 {
		t.Fatal("message expired too soon")
	}
	clock.Advance(time.Minute)
	h.svc.importHistory(job)
	if len(h.messages(chat.ChatID)) != 0 {
		t.Fatal("expired history survived or was restarted on import")
	}
}
