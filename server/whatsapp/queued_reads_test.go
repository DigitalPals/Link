package main

import (
	"context"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

func TestQueuedReadsRetainPrivacyAcrossRestart(t *testing.T) {
	for _, group := range []bool{false, true} {
		for _, enabled := range []bool{false, true} {
			h := newHarness(t, harnessOpts{tune: func(o *serviceOptions) { o.reconnectMinDelay = time.Minute; o.reconnectMaxDelay = time.Minute }})
			from := directFrom(testPeerPN)
			if group {
				from = groupFrom(testGroupJID, testPeerLID, testPeerPN)
			}
			h.cli().emit(textEvent("PRIVATE", from, time.Now().Add(-time.Second), "One"))
			chat := h.chats()[0]
			h.cli().emit(textEvent("PUBLIC", from, time.Now(), "Two"))
			last := h.chats()[0].LastMessage
			h.cli().emit(&events.Disconnected{})
			set := func(on bool) { h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{ReadReceipts: &on}, nil) }
			for i, m := range []*contract.WhatsAppMessage{chat.LastMessage, last} {
				set(i == 1)
				if _, err := h.svc.inbox.MarkRead(context.Background(), chat.ChatID, m.MessageID, m.CreatedSeq); err != nil {
					t.Fatal(err)
				}
			}
			set(enabled)
			if len(h.cli().reads()) > 0 {
				t.Fatal("receipt while offline")
			}
			h.restart()
			waitFor(t, "queued reads", func() bool { return len(h.cli().reads()) >= 2 })
			got := map[types.MessageID]types.ReceiptType{}
			for _, r := range h.cli().reads() {
				for _, id := range r.ids {
					got[id] = r.receiptType
				}
			}
			want := types.ReceiptTypeReadSelf
			if enabled {
				want = types.ReceiptTypeRead
			}
			if got["PRIVATE"] != types.ReceiptTypeReadSelf || got["PUBLIC"] != want {
				t.Fatalf("group=%t enabled=%t: %v", group, enabled, got)
			}
		}
	}
}

func TestReadThroughDoesNotIncludeAnUnseenTiedArrival(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	at := time.Now().Truncate(time.Second)
	h.cli().emit(textEvent("FIRST", directFrom(testPeerPN), at, "One"))
	first := h.chats()[0]
	h.cli().emit(textEvent("SECOND", directFrom(testPeerPN), at, "Two"))
	second := h.chats()[0]
	if second.LastMessage.CreatedSeq <= first.LastMessage.CreatedSeq {
		t.Fatal("wrong last message")
	}
	for i, chat := range []contract.WhatsAppChat{first, second} {
		var answer contract.WhatsAppChatResponse
		h.ok(contract.BridgeOpRead, contract.WhatsAppBridgeRead{ChatID: chat.ChatID, Through: chat.LastMessage.MessageID, ThroughSeq: chat.LastMessage.CreatedSeq}, &answer)
		if answer.Chat.Unread != 1-i {
			t.Fatalf("unread=%d", answer.Chat.Unread)
		}
		waitFor(t, "read receipt", func() bool { return len(h.cli().reads()) > i })
		if ids := h.cli().reads()[i].ids; len(ids) != 1 || ids[0] != []types.MessageID{"FIRST", "SECOND"}[i] {
			t.Fatalf("wrong receipt: %v", ids)
		}
	}
}

func TestLegacyAppReadsBothTiedMessagesDuringRollout(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	at := time.Now().Truncate(time.Second)
	h.cli().emit(textEvent("FIRST", directFrom(testPeerPN), at, "One"))
	first := h.chats()[0]
	h.cli().emit(textEvent("SECOND", directFrom(testPeerPN), at, "Two"))
	req := contract.WhatsAppBridgeRead{ChatID: first.ChatID, Through: first.LastMessage.MessageID, ThroughSeq: first.LastMessage.CreatedSeq + 1}
	h.fails(contract.BridgeOpRead, req, contract.ErrInvalidField)
	req.ThroughSeq = 0
	var answer contract.WhatsAppChatResponse
	h.ok(contract.BridgeOpRead, req, &answer)
	if answer.Chat.Unread != 0 {
		t.Fatal("old app would leave a stuck badge")
	}
	waitFor(t, "legacy receipt", func() bool { return len(h.cli().reads()) > 0 })
	if len(h.cli().reads()[0].ids) != 2 {
		t.Fatal("missing legacy receipt")
	}
}

func TestTiedMessagePagesAndMarkUnreadUseArrivalOrder(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	at := time.Now().Truncate(time.Second)
	h.cli().emit(textEvent("FIRST", directFrom(testPeerPN), at, "One"))
	h.cli().emit(textEvent("SECOND", directFrom(testPeerPN), at, "Two"))
	ctx, ib := context.Background(), h.svc.inbox
	// Make ID order disagree with arrival order deterministically.
	if _, err := ib.db.ExecContext(ctx, `UPDATE link_wa_message SET message_id = CASE wa_id
		WHEN 'FIRST' THEN 'wm_ffffffffffffffffffffffffffffffff' ELSE 'wm_00000000000000000000000000000000' END`); err != nil {
		t.Fatal(err)
	}
	chat := h.chats()[0]
	page := func(arrival bool, before string) contract.WhatsAppMessagesResponse {
		t.Helper()
		var out contract.WhatsAppMessagesResponse
		h.ok(contract.BridgeOpMessages, contract.WhatsAppBridgePage{ChatID: chat.ChatID, Limit: 1, Before: before, ArrivalOrder: arrival}, &out)
		if fe := out.Validate(); fe != nil || len(out.Messages) != 1 {
			t.Fatalf("invalid message page: %v", fe)
		}
		return out
	}
	old := page(false, "")
	if old.Messages[0].Text != "One" || page(true, old.NextBefore).Messages[0].Text != "Two" {
		t.Fatal("upgrade broke an old cursor")
	}
	newest := page(true, "")
	if newest.Messages[0].Text != "Two" || newest.NextBefore == "" || newest.Messages[0].MessageID != chat.LastMessage.MessageID {
		t.Fatal("latest arrival missing from first page")
	}
	ev := &ProtocolChatReadStateEvent{Chat: buildDirectChatIdentity(ProtocolPeerIdentity{PN: testPeerPN}), Read: true}
	if err := ib.applyChatRead(ctx, ib.generation(), ev); err != nil {
		t.Fatal(err)
	}
	ev.Read = false
	if err := ib.applyChatRead(ctx, ib.generation(), ev); err != nil {
		t.Fatal(err)
	}
	var unread string
	if err := ib.db.QueryRowContext(ctx, "SELECT wa_id FROM link_wa_message WHERE is_read = 0").Scan(&unread); err != nil || unread != "SECOND" {
		t.Fatal("mark unread did not select the latest arrival")
	}
	if _, err := ib.db.ExecContext(ctx, "DELETE FROM link_wa_message WHERE wa_id = 'SECOND'"); err != nil {
		t.Fatal(err)
	}
	if page(true, newest.NextBefore).Messages[0].Text != "One" {
		t.Fatal("deleting the cursor message skipped an older arrival")
	}
}

func TestRollbackCannotPublishPrivateQueuedReads(t *testing.T) {
	h := newHarness(t, harnessOpts{tune: func(o *serviceOptions) { o.reconnectMinDelay = time.Minute; o.reconnectMaxDelay = time.Minute }})
	h.cli().emit(textEvent("PRIVATE", directFrom(testPeerPN), time.Now(), "One"))
	chat := h.chats()[0]
	h.cli().emit(&events.Disconnected{})
	enabled := false
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{ReadReceipts: &enabled}, nil)
	ctx, ib := context.Background(), h.svc.inbox
	if _, err := ib.MarkRead(ctx, chat.ChatID, chat.LastMessage.MessageID, chat.LastMessage.CreatedSeq); err != nil {
		t.Fatal(err)
	}
	enabled = true
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{ReadReceipts: &enabled}, nil)
	check := func(inbox *inbox) {
		t.Helper()
		// The old worker reads exactly these rows and uses the current preference.
		var count int
		if err := inbox.db.QueryRowContext(ctx, "SELECT count(*) FROM link_wa_message WHERE receipt_pending = 1").Scan(&count); err != nil || count != 0 {
			t.Error("old worker could publish a private receipt")
		}
		items, _, err := inbox.pendingReads(ctx, 10)
		if err != nil || len(items) != 1 || items[0].public {
			t.Fatal("expected one private receipt")
		}
	}
	check(ib)
	// A receipt inherited from the earlier service has no saved preference.
	if _, err := ib.db.ExecContext(ctx, "UPDATE link_wa_message SET receipt_pending = 1"); err != nil {
		t.Fatal(err)
	}
	reopened, err := openInbox(ctx, h.svc.store.db, inboxKey(h.cfg.identity), time.Now)
	if err != nil {
		t.Fatal(err)
	}
	check(reopened)
}
