package main

import (
	"context"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

func TestDeletedChatSurvivesReplayAfterRestartAndCursorPruning(t *testing.T) {
	for _, clearFirst := range []bool{false, true} {
		h := newHarness(t, harnessOpts{setup: func(f *linkFake) { f.addLIDMapping(testPeerLID, testPeerPN) }})
		now := time.Now()
		h.cli().emit(textEvent("OLD", directFrom(testPeerPN), now, "One"))
		if clearFirst {
			h.cli().emit(&events.ClearChat{JID: testPeerPN, Timestamp: now})
		}
		h.cli().emit(&events.DeleteChat{JID: testPeerPN, Timestamp: now})
		if len(h.chats()) != 0 {
			t.Fatal("chat still exists")
		}
		h.restart()
		ib := h.svc.inbox
		ctx := context.Background()
		if _, err := ib.db.ExecContext(ctx, "UPDATE link_wa_removed SET at_ms = ?", now.Add(-8*24*time.Hour).UnixMilli()); err != nil {
			t.Fatal(err)
		}
		if err := ib.sweep(ctx); err != nil {
			t.Fatal(err)
		}
		if err := ib.applyMappings(ctx, ib.generation(), []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}); err != nil {
			t.Fatal(err)
		}
		cursor := h.changes("").Cursor
		h.cli().emit(textEvent("OLD", directFrom(testPeerLID), now, "One"))
		if len(h.chats()) != 0 || len(h.changes(cursor).Notify) > 0 {
			t.Fatal("replay restored deleted chat")
		}
		h.cli().emit(textEvent("NEW", directFrom(testPeerPN), time.Now(), "Two"))
		if len(h.chats()) != 1 || len(h.changes(cursor).Notify) != 1 {
			t.Fatal("new message suppressed")
		}
	}
}

func TestGroupDeletionIsScopedToSenderAndAccount(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	now := time.Now()
	first := textEvent("ID", groupFrom(testGroupJID, testPeerLID, testPeerPN), now, "One")
	second := textEvent("ID", groupFrom(testGroupJID, testOtherLID, testOtherPN), now, "Two")
	for _, m := range []*events.Message{first, second} {
		h.cli().emit(m)
		if len(h.chats()) != 1 {
			t.Fatal("different group author was suppressed")
		}
		h.cli().emit(&events.DeleteChat{JID: testGroupJID, Timestamp: now})
	}
	h.cli().emit(first)
	h.cli().emit(second)
	if len(h.chats()) != 0 {
		t.Fatal("group replay")
	}
	ib := h.svc.inbox
	ctx := context.Background()
	if err := ib.applyMute(ctx, ib.generation(), buildDirectChatIdentity(ProtocolPeerIdentity{PN: testPeerPN}), -1, now); err != nil {
		t.Fatal(err)
	}
	if err := ib.purge(ctx, true); err != nil {
		t.Fatal(err)
	}
	var left int
	if err := ib.db.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM link_wa_deleted)+(SELECT count(*) FROM link_wa_mute)`).Scan(&left); err != nil || left != 0 {
		t.Fatal("account state survived purge")
	}
}

func TestDeletedGroupMessageRecognisesSenderMapping(t *testing.T) {
	for _, order := range []string{"before-deletion", "after-deletion"} {
		t.Run(order, func(t *testing.T) {
			for _, peers := range [][2]types.JID{{testPeerLID, testPeerPN}, {testPeerPN, testPeerLID}} {
				h := newHarness(t, harnessOpts{})
				at := time.Now()
				h.cli().emit(textEvent("ID", groupFrom(testGroupJID, peers[0], types.EmptyJID), at, "One"))
				if len(h.chats()) != 1 {
					t.Fatal("original not stored")
				}
				if order == "after-deletion" {
					h.cli().emit(&events.DeleteChat{JID: testGroupJID, Timestamp: at})
				}
				ib := h.svc.inbox
				if err := ib.applyMappings(context.Background(), ib.generation(), []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}); err != nil {
					t.Fatal(err)
				}
				if order == "before-deletion" {
					h.cli().emit(&events.DeleteChat{JID: testGroupJID, Timestamp: at})
				}
				h.cli().emit(textEvent("ID", groupFrom(testGroupJID, peers[1], types.EmptyJID), at, "One"))
				if len(h.chats()) != 0 {
					t.Fatal("mapped sender restored a deleted group message")
				}
				h.cli().emit(textEvent("ID", groupFrom(testGroupJID, testOtherLID, types.EmptyJID), at, "Two"))
				if len(h.chats()) != 1 {
					t.Fatal("another sender was suppressed")
				}
			}
		})
	}
}

func TestMappingLearnedBeforeGroupMessageSurvivesDeletion(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	at := time.Now()
	src := directFrom(testPeerPN)
	src.SenderAlt = testPeerLID
	h.cli().emit(textEvent("DIRECT", src, at, "One"))
	h.cli().emit(textEvent("GROUP", groupFrom(testGroupJID, testPeerLID, types.EmptyJID), at, "Two"))
	if len(h.chats()) != 2 {
		t.Fatal("missing chat")
	}
	h.cli().emit(&events.DeleteChat{JID: testGroupJID, Timestamp: at})
	h.restart() // Fresh fake client without a mapping. The marker must hold both names.
	h.cli().emit(textEvent("GROUP", groupFrom(testGroupJID, testPeerPN, types.EmptyJID), at, "Two"))
	if len(h.chats()) != 1 || h.chats()[0].Phone != testPeerE164 {
		t.Fatal("earlier mapping missing from deletion marker")
	}
}

func TestMappingCacheRejectsStaleSessionsAndKeepsExistingPairs(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	ctx := context.Background()
	a, err := newProtocolAdapterFromClient(h.cli(), h.cfg.identity, true, time.Now)
	if err != nil {
		t.Fatal(err)
	}
	gen := h.svc.inbox.generation()
	pair := []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}
	h.svc.learnMappings(ctx, gen+1, a, pair)
	if lid, err := h.cli().GetLIDForPN(ctx, testPeerPN); err != nil || !lid.IsEmpty() {
		t.Fatal("foreign session populated the identity store")
	}
	h.cli().addLIDMapping(testOtherLID, testPeerPN)
	h.svc.learnMappings(ctx, gen, a, pair)
	if lid, err := h.cli().GetLIDForPN(ctx, testPeerPN); err != nil || lid != testOtherLID {
		t.Fatal("existing identity replaced")
	}
}
