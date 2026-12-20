package main

import (
	"context"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waSyncAction"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

func TestMuteBeforeFirstMessage(t *testing.T) {
	for _, tc := range []string{"muted", "expired", "cancelled", "mapping"} {
		t.Run(tc, func(t *testing.T) {
			h := newHarness(t, harnessOpts{})
			now := time.Now()
			until := now.Add(time.Hour)
			if tc == "expired" {
				until = now.Add(-time.Hour)
			}
			jid := testPeerPN
			if tc == "mapping" {
				jid = testPeerLID
			}
			mute := &events.Mute{JID: jid, Timestamp: now, Action: &waSyncAction.MuteAction{Muted: proto.Bool(true), MuteEndTimestamp: proto.Int64(until.UnixMilli())}}
			h.cli().emit(mute)
			if tc == "cancelled" {
				h.cli().emit(&events.Mute{JID: jid, Timestamp: now.Add(time.Second), Action: &waSyncAction.MuteAction{Muted: proto.Bool(false)}})
				h.cli().emit(mute)
			}
			if tc == "mapping" {
				ib := h.svc.inbox
				if err := ib.applyMappings(context.Background(), ib.generation(), []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}); err != nil {
					t.Fatal(err)
				}
			}
			if len(h.chats()) > 0 {
				t.Fatal("empty chat")
			}
			h.restart()
			cursor := h.changes("").Cursor
			h.cli().emit(textEvent("IN", directFrom(testPeerPN), time.Now(), "One"))
			muted := tc == "muted" || tc == "mapping"
			if chatByPhone(t, h.chats(), testPeerE164).Muted != muted || h.status().UnreadMessages != boolInt(!muted) || len(h.changes(cursor).Notify) != boolInt(!muted) {
				t.Fatal("incorrect mute, badge or notification")
			}
		})
	}
}

func TestUnmuteWinsOnOtherAliasEvenAtSameTime(t *testing.T) {
	for _, stage := range []string{"before-chat", "existing", "deleted", "swept"} {
		t.Run(stage, func(t *testing.T) {
			h := newHarness(t, harnessOpts{})
			ctx, ib := context.Background(), h.svc.inbox
			at := time.Now()
			if stage != "before-chat" {
				h.cli().emit(textEvent("FIRST", directFrom(testPeerPN), at, "One"))
			}
			mute := func(peer ProtocolPeerIdentity, until int64) {
				t.Helper()
				if err := ib.applyMute(ctx, ib.generation(), buildDirectChatIdentity(peer), until, at); err != nil {
					t.Fatal(err)
				}
			}
			mute(ProtocolPeerIdentity{PN: testPeerPN}, -1)
			if err := ib.applyMappings(ctx, ib.generation(), []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}); err != nil {
				t.Fatal(err)
			}
			if stage != "before-chat" && !h.chats()[0].Muted {
				t.Fatal("expected a permanent mute")
			}
			mute(ProtocolPeerIdentity{LID: testPeerLID}, 0)
			if stage == "deleted" {
				h.cli().emit(&events.DeleteChat{JID: testPeerPN, Timestamp: at})
			}
			if stage == "swept" {
				if _, err := ib.db.ExecContext(ctx, "UPDATE link_wa_mute SET at_ms = 1"); err != nil {
					t.Fatal(err)
				}
				if err := ib.sweep(ctx); err != nil {
					t.Fatal(err)
				}
			}
			cursor := h.changes("").Cursor
			h.cli().emit(textEvent("LAST", directFrom(testPeerPN), at.Add(time.Second), "Two"))
			if h.chats()[0].Muted || len(h.changes(cursor).Notify) != 1 {
				t.Fatal("an old mute returned")
			}
		})
	}
}

func TestMappingLearnedBeforeFirstMuteOrDirectChat(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	at := time.Now()
	// A verified pair on a group event precedes the peer's first direct
	// message. A mute follows under only one of the two names.
	h.cli().emit(textEvent("GROUP", groupFrom(testGroupJID, testPeerLID, testPeerPN), at, "One"))
	h.cli().emit(&events.Mute{JID: testPeerLID, Timestamp: at, Action: &waSyncAction.MuteAction{Muted: proto.Bool(true)}})
	cursor := h.changes("").Cursor
	h.cli().emit(textEvent("DIRECT", directFrom(testPeerPN), at.Add(time.Second), "Two"))
	if !chatByPhone(t, h.chats(), testPeerE164).Muted || len(h.changes(cursor).Notify) != 0 {
		t.Fatal("an earlier identity mapping was lost before the first mute")
	}
}
