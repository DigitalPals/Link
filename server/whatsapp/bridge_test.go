package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

// ---------------------------------------------------------------------------
// Transport

func TestBridgeSocketIsPrivateAndStrict(t *testing.T) {
	h := newHarness(t, harnessOpts{})

	info, err := os.Lstat(h.sock)
	if err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("bridge socket must be a 0600 socket: %v %v", info.Mode(), err)
	}

	// A peer with another uid is dropped before HTTP.
	other := filepath.Join(h.dir, "other.sock")
	b2, err := startBridgeServer(other, uint32(os.Geteuid())+1, h.svc)
	if err != nil {
		t.Fatal(err)
	}
	defer b2.Shutdown(context.Background())
	resp, err := unixHTTPClient(other, 2*time.Second).Post("http://x"+contract.BridgeOpStatus.Path(), "application/json", strings.NewReader("{}"))
	if err == nil {
		resp.Body.Close()
		t.Fatal("a foreign uid must be refused")
	}

	decode := func(body []byte) contract.ErrorBody {
		var er contract.ErrorResponse
		if err := json.Unmarshal(body, &er); err != nil {
			t.Fatalf("not an error response: %s", body)
		}
		return er.Error
	}
	for _, tc := range []struct {
		name, method, path, ct string
		body                   []byte
		want                   contract.ErrorCode
	}{
		{"unknown op", http.MethodPost, "/bridge/v1/nope", "application/json", []byte("{}"), contract.ErrNotFound},
		{"query string", http.MethodPost, contract.BridgeOpStatus.Path() + "?x=1", "application/json", []byte("{}"), contract.ErrNotFound},
		{"get", http.MethodGet, contract.BridgeOpStatus.Path(), "", nil, contract.ErrMethodNotAllowed},
		{"wrong type", http.MethodPost, contract.BridgeOpStatus.Path(), "text/plain", []byte("{}"), contract.ErrBadRequest},
		{"bad json", http.MethodPost, contract.BridgeOpChats.Path(), "application/json", []byte("{"), contract.ErrBadRequest},
		{"trailing data", http.MethodPost, contract.BridgeOpChats.Path(), "application/json", []byte(`{"limit":1}{}`), contract.ErrBadRequest},
		{"too large", http.MethodPost, contract.BridgeOpChanges.Path(), "application/json",
			[]byte(`{"since":"` + strings.Repeat("a", contract.WhatsAppBridgeMaxRequestBytes) + `"}`), contract.ErrPayloadTooLarge},
		{"invalid limit", http.MethodPost, contract.BridgeOpChats.Path(), "application/json", []byte(`{"limit":0}`), contract.ErrInvalidField},
		{"unconfirmed unlink", http.MethodPost, contract.BridgeOpUnlink.Path(), "application/json", []byte(`{}`), contract.ErrInvalidField},
	} {
		status, hdr, body := h.raw(tc.method, tc.path, tc.ct, tc.body)
		eb := decode(body)
		if status != tc.want.HTTPStatus() || eb.Code != tc.want {
			t.Errorf("%s: got %d %s, want %s", tc.name, status, eb.Code, tc.want)
		}
		if hdr.Get("Cache-Control") != "no-store" {
			t.Errorf("%s: missing no-store", tc.name)
		}
		if tc.want == contract.ErrMethodNotAllowed && hdr.Get("Allow") != http.MethodPost {
			t.Errorf("%s: Allow = %q", tc.name, hdr.Get("Allow"))
		}
	}

	// Unknown fields are ignored; an empty body is {}.
	if status, _, body := h.raw(http.MethodPost, contract.BridgeOpStatus.Path(), "application/json", []byte(`{"future":1}`)); status != 200 {
		t.Fatalf("unknown field: %d %s", status, body)
	}
	if status, _, body := h.raw(http.MethodPost, contract.BridgeOpStatus.Path(), "", nil); status != 200 {
		t.Fatalf("empty body: %d %s", status, body)
	}

	st := h.status()
	if st.State != contract.WhatsAppConnected || st.Account == nil || st.Account.NumberRedacted != contract.RedactNumber(testOwnE164) {
		t.Fatalf("status = %+v", st)
	}
}

func TestBridgeSocketRefusesUnsafePath(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	// A regular file where the socket goes is never replaced.
	path := filepath.Join(h.dir, "file.sock")
	if err := os.WriteFile(path, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := startBridgeServer(path, uint32(os.Geteuid()), h.svc); err == nil {
		t.Fatal("bridge must not replace a regular file")
	}
	if b, _ := os.ReadFile(path); string(b) != "keep" {
		t.Fatal("file was changed")
	}
}

// ---------------------------------------------------------------------------
// Inbox, changes and reading

func TestBridgeInboundInboxChangesReadAndSearch(t *testing.T) {
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.addLIDMapping(testPeerLID, testPeerPN)
		f.setContact(testPeerPN, types.ContactInfo{FullName: "Anna de Vries"})
	}})
	start := h.changes("")
	if len(start.Messages) != 0 || start.Cursor == "" || len(start.Notify) != 0 {
		t.Fatalf("from now: %+v", start)
	}

	now := time.Now()
	cli := h.cli()
	// The same person by LID and by phone number is one chat.
	cli.emit(textEvent("IN-1", types.MessageSource{Chat: testPeerLID, Sender: testPeerLID, SenderAlt: testPeerPN}, now.Add(-2*time.Second), "Hello from the harbour"))
	cli.emit(textEvent("IN-2", directFrom(testPeerPN), now.Add(-time.Second), "Second note"))
	cli.emit(textEvent("IN-2", directFrom(testPeerPN), now.Add(-time.Second), "Second note")) // a duplicate delivery

	chats := h.chats()
	if len(chats) != 1 {
		t.Fatalf("chats = %d, want 1", len(chats))
	}
	chat := chatByPhone(t, chats, testPeerE164)
	if chat.Kind != contract.WhatsAppChatDirect || chat.Name != "Anna de Vries" || chat.Unread != 2 || !chat.CanSend {
		t.Fatalf("chat = %+v", chat)
	}
	if chat.LastMessage == nil || chat.LastMessage.Text != "Second note" {
		t.Fatalf("last message = %+v", chat.LastMessage)
	}
	msgs := h.messages(chat.ChatID)
	if len(msgs) != 2 {
		t.Fatalf("messages = %d, want 2", len(msgs))
	}
	for _, m := range msgs {
		if m.Direction != contract.DirectionInbound || m.Status != contract.WhatsAppReceived || m.Kind != contract.WhatsAppKindText {
			t.Fatalf("message = %+v", m)
		}
	}
	if st := h.status(); st.UnreadChats != 1 || st.UnreadMessages != 2 {
		t.Fatalf("status unread = %d/%d", st.UnreadChats, st.UnreadMessages)
	}

	ch := h.changes(start.Cursor)
	if len(ch.Messages) != 2 || len(ch.Notify) != 2 || len(ch.Chats) != 1 {
		t.Fatalf("changes: %d messages, %d notify, %d chats", len(ch.Messages), len(ch.Notify), len(ch.Chats))
	}
	// Nothing new: the same cursor answers no records and no notify.
	again := h.changes(ch.Cursor)
	if len(again.Messages) != 0 || len(again.Notify) != 0 || again.Cursor != ch.Cursor {
		t.Fatalf("repeat changes: %+v", again)
	}

	var sr contract.WhatsAppSearchResponse
	h.ok(contract.BridgeOpSearch, contract.WhatsAppSearchRequest{Query: "harbour"}, &sr)
	if len(sr.Hits) != 1 || sr.Hits[0].Message == nil || sr.Hits[0].Message.Text != "Hello from the harbour" {
		t.Fatalf("search hits = %+v", sr.Hits)
	}
	var cr contract.WhatsAppSearchResponse
	h.ok(contract.BridgeOpSearch, contract.WhatsAppSearchRequest{Query: "vries"}, &cr)
	if len(cr.Hits) != 1 || cr.Hits[0].Message != nil || cr.Hits[0].Chat.ChatID != chat.ChatID {
		t.Fatalf("chat search hits = %+v", cr.Hits)
	}

	// Reading through the newest clears unread and later tells WhatsApp.
	newest := msgs[0]
	for _, m := range msgs {
		if m.CreatedAt.After(newest.CreatedAt) {
			newest = m
		}
	}
	var rr contract.WhatsAppChatResponse
	h.ok(contract.BridgeOpRead, contract.WhatsAppBridgeRead{ChatID: chat.ChatID, Through: newest.MessageID}, &rr)
	if rr.Chat.Unread != 0 {
		t.Fatalf("unread after read = %d", rr.Chat.Unread)
	}
	waitFor(t, "read receipt to WhatsApp", func() bool {
		n := 0
		for _, c := range cli.reads() {
			n += len(c.ids)
		}
		return n == 2
	})
	for _, c := range cli.reads() {
		// Read receipts are on by default: the sender sees blue ticks.
		if c.receiptType != types.ReceiptTypeRead {
			t.Fatalf("receipt type %q, want read", c.receiptType)
		}
	}
	if st := h.status(); st.UnreadChats != 0 || st.UnreadMessages != 0 {
		t.Fatalf("status unread after read = %d/%d", st.UnreadChats, st.UnreadMessages)
	}
	// A redelivered message never comes back unread.
	cli.emit(textEvent("IN-1", directFrom(testPeerPN), now.Add(-2*time.Second), "Hello from the harbour"))
	if c := chatByPhone(t, h.chats(), testPeerE164); c.Unread != 0 {
		t.Fatalf("unread after redelivery = %d", c.Unread)
	}

	// Through a message of another chat is refused.
	cli.emit(textEvent("OTHER-1", directFrom(testOtherPN), now, "Elsewhere"))
	otherChat := chatByPhone(t, h.chats(), testOtherE164)
	otherMsgs := h.messages(otherChat.ChatID)
	h.fails(contract.BridgeOpRead, contract.WhatsAppBridgeRead{ChatID: chat.ChatID, Through: otherMsgs[0].MessageID}, contract.ErrInvalidField)
}

func TestBridgeEditedNotificationAcrossPages(t *testing.T) {
	for _, tc := range []struct {
		name         string
		count, limit int
	}{
		{"record limit", 4, 1},
		{"byte limit", 40, contract.MaxWhatsAppChangesLimit},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := newHarness(t, harnessOpts{})
			newChat(t, h, testPeerPN, testPeerE164)
			cursor := h.changes("").Cursor
			cli := h.cli()
			from := directFrom(testPeerPN)
			cli.emit(textEvent("EARLY", from, time.Now(), "First"))
			body := strings.Repeat("🟢", contract.MaxWhatsAppStoredTextChars)
			for i := range tc.count {
				cli.emit(textEvent(fmt.Sprintf("FILL-%d", i), from, time.Now(), body))
			}
			// Its creation falls on the first page, its current version on a later one.
			cli.emit(editEvent("UPDATE", from, testPeerPN, "EARLY", true, "Edited"))
			// A phone paging independently must not move any notification.
			var devicePage contract.WhatsAppBridgeChanges
			h.ok(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: cursor, Limit: tc.limit}, &devicePage)
			var moved int
			if err := h.svc.inbox.db.QueryRow("SELECT count(*) FROM link_wa_message WHERE notify > 1").Scan(&moved); err != nil || moved != 0 {
				t.Fatalf("device moved %d notifications: %v", moved, err)
			}
			seen := map[contract.WhatsAppMessageID]int{}
			for i := 0; ; i++ {
				var c contract.WhatsAppBridgeChanges
				h.ok(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: cursor, Limit: tc.limit, Fanout: true}, &c)
				if c.Validate() != nil || c.Cursor == cursor || i > tc.count+3 || (i == 0 && !c.More) {
					t.Fatalf("invalid page %d or cursor did not advance", i)
				}
				for _, id := range c.Notify {
					seen[id]++
				}
				if i == 0 {
					var replay contract.WhatsAppBridgeChanges
					h.ok(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: cursor, Limit: tc.limit, Fanout: true}, &replay)
					if replay.Cursor != c.Cursor || !slices.Equal(replay.Notify, c.Notify) {
						t.Fatal("notification batch changed on replay")
					}
				}
				cursor = c.Cursor
				if !c.More {
					break
				}
				if i == 0 {
					h.restart()
					waitForState(t, h.svc, StateReady, 3*time.Second)
				}
			}
			if len(seen) != tc.count+1 {
				t.Fatalf("got %d distinct notifications for %d new messages", len(seen), tc.count+1)
			}
			for _, count := range seen {
				if count != 1 {
					t.Fatal("duplicate notification")
				}
			}
			again := editEvent("SECOND", from, testPeerPN, "EARLY", true, "Edited after delivery")
			again.Info.Timestamp = time.Now().Add(time.Second)
			h.cli().emit(again)
			if c := h.changes(cursor); len(c.Notify) != 0 || len(c.Messages) != 1 {
				t.Fatal("an edit of an already notified message must not notify again")
			}
		})
	}
}

func TestBridgeChangesLongPollWakesOnMessage(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	first := h.changes("")
	type result struct {
		c   contract.WhatsAppBridgeChanges
		err error
		dur time.Duration
	}
	done := make(chan result, 1)
	go func() {
		begin := time.Now()
		body, _ := json.Marshal(contract.WhatsAppBridgeChangesRequest{Since: first.Cursor, Limit: 100, WaitMS: 20000, Live: first.Live})
		resp, err := h.hc.Post("http://x"+contract.BridgeOpChanges.Path(), "application/json", bytes.NewReader(body))
		var r result
		r.err = err
		if err == nil {
			defer resp.Body.Close()
			r.err = json.NewDecoder(resp.Body).Decode(&r.c)
		}
		r.dur = time.Since(begin)
		done <- r
	}()
	time.Sleep(200 * time.Millisecond)
	select {
	case r := <-done:
		t.Fatalf("long poll answered without a change: %+v", r)
	default:
	}
	h.cli().emit(textEvent("LP-1", directFrom(testPeerPN), time.Now(), "Wake up"))
	select {
	case r := <-done:
		if r.err != nil || len(r.c.Messages) != 1 || len(r.c.Notify) != 1 {
			t.Fatalf("long poll: %+v", r)
		}
		if r.dur > 5*time.Second {
			t.Fatalf("long poll took %v", r.dur)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("long poll did not wake")
	}
}

// ---------------------------------------------------------------------------
// Sending

func newChat(t *testing.T, h *harness, peer types.JID, phone string) contract.WhatsAppChat {
	t.Helper()
	h.cli().emit(textEvent("SEED-"+peer.User, directFrom(peer), time.Now().Add(-time.Minute), "Seed"))
	return chatByPhone(t, h.chats(), phone)
}

func TestBridgeSendWithClockSkew(t *testing.T) {
	clk := ephemeralClock()
	h := newHarness(t, harnessOpts{now: clk.Now, setup: func(f *linkFake) {
		f.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
			return whatsmeow.SendResponse{ID: id, Chat: to, Timestamp: clk.Now().Add(-time.Second)}, nil
		}
	}})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Clock skew"})
	if sent.Message.Status != contract.WhatsAppSent || sent.Message.SentAt != nil {
		t.Fatal("expected a confirmed send without the inconsistent time")
	}
	chat = chatByPhone(t, h.chats(), testPeerE164)
	if chat.Validate() != nil || chat.LastMessage == nil || chat.LastMessage.MessageID != sent.Message.MessageID {
		t.Fatal("a skewed timestamp must not invalidate the inbox")
	}
}

func TestBridgeSendOnceReplayFenceAndReceipts(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	req := contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "On my way"}

	sent := h.send(devA, testKey(1), req)
	m := sent.Message
	if sent.Replayed || m.Status != contract.WhatsAppSent || m.Origin != contract.WhatsAppFromLink ||
		m.Direction != contract.DirectionOutbound || m.SentBy == nil || m.SentBy.Name != "Test phone" || m.Text != "On my way" {
		t.Fatalf("sent = %+v", sent)
	}
	if cli.sends() != 1 {
		t.Fatalf("sends = %d", cli.sends())
	}

	// The same key and request: the saved answer, nothing sent.
	again := h.send(devA, testKey(1), req)
	if !again.Replayed || again.Message.MessageID != m.MessageID || cli.sends() != 1 {
		t.Fatalf("replay = %+v, sends %d", again, cli.sends())
	}
	// The same key with another text or destination.
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Different"}), contract.ErrIdempotencyKeyReused)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{To: testPeerE164, Text: "On my way"}), contract.ErrIdempotencyKeyReused)

	var lk contract.WhatsAppMessageResponse
	h.ok(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, &lk)
	if lk.Message.MessageID != m.MessageID {
		t.Fatalf("lookup = %+v", lk)
	}

	// An unknown key is fenced durably first; its late send never goes out.
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(2)}, contract.ErrWhatsAppSendAbandoned)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(2), req), contract.ErrWhatsAppSendAbandoned)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(2)}, contract.ErrWhatsAppSendAbandoned)
	h.restart()
	cli = h.cli()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(2), req), contract.ErrWhatsAppSendAbandoned)
	if cli.sends() != 0 {
		t.Fatal("a fenced key was sent after a restart")
	}
	// Keys belong to one device.
	other := h.send(devB, testKey(1), req)
	if other.Replayed || other.Message.MessageID == m.MessageID || cli.sends() != 1 {
		t.Fatalf("device B = %+v", other)
	}

	// Receipts only move a message forward, and only from its own chat.
	waID := h.svc.inbox.waIDForTest(t, m.MessageID)
	status := func() contract.WhatsAppMessageStatus {
		var r contract.WhatsAppMessageResponse
		h.ok(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: m.MessageID}, &r)
		return r.Message.Status
	}
	cli.emit(receiptEvent(directFrom(testOtherPN), types.ReceiptTypeRead, waID))
	if s := status(); s != contract.WhatsAppSent {
		t.Fatalf("a receipt from another chat changed the status to %s", s)
	}
	cli.emit(receiptEvent(directFrom(testPeerPN), types.ReceiptTypeDelivered, waID))
	if s := status(); s != contract.WhatsAppDelivered {
		t.Fatalf("after delivered: %s", s)
	}
	cli.emit(receiptEvent(directFrom(testPeerPN), types.ReceiptTypeRead, waID))
	cli.emit(receiptEvent(directFrom(testPeerPN), types.ReceiptTypeDelivered, waID))
	if s := status(); s != contract.WhatsAppRead {
		t.Fatalf("after read then delivered: %s", s)
	}
}

func TestBridgeSendByNumberSpendsTheLookupBudget(t *testing.T) {
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.m.Lock()
		f.registered[testOtherE164] = testOtherLID
		f.m.Unlock()
	}})
	cli := h.cli()

	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{To: testOtherE164, Text: "Hi, new chat"})
	if sent.Message.Status != contract.WhatsAppSent || cli.sends() != 1 {
		t.Fatalf("new chat send = %+v", sent)
	}
	chat := chatByPhone(t, h.chats(), testOtherE164)
	if sent.Message.ChatID != chat.ChatID {
		t.Fatal("the send is not in the new chat")
	}
	// A number without WhatsApp sends nothing.
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(2), contract.SendWhatsAppRequest{To: "+31611111111", Text: "Hello?"}), contract.ErrWhatsAppNotOnWhatsApp)
	if cli.sends() != 1 {
		t.Fatal("sent to a number without WhatsApp")
	}
	// Two lookups spent so far; three more fit in a minute, then 429.
	for i := 0; i < contract.WhatsAppLookupPerDevice[0].Count-2; i++ {
		var lr contract.WhatsAppLookupResponse
		h.ok(contract.BridgeOpLookup, contract.WhatsAppBridgeLookup{DeviceID: devA, To: testOtherE164}, &lr)
		if !lr.OnWhatsApp || lr.Chat == nil || lr.Chat.ChatID != chat.ChatID {
			t.Fatalf("lookup = %+v", lr)
		}
	}
	calls := cli.lookupCountForTest()
	eb := h.fails(contract.BridgeOpLookup, contract.WhatsAppBridgeLookup{DeviceID: devA, To: testOtherE164}, contract.ErrRateLimited)
	if eb.RetryAfterSeconds < 1 || cli.lookupCountForTest() != calls {
		t.Fatalf("rate limited lookup: %+v (lookups %d -> %d)", eb, calls, cli.lookupCountForTest())
	}
	// A new chat by number also counts against it.
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(3), contract.SendWhatsAppRequest{To: "+31622222222", Text: "Hello"}), contract.ErrRateLimited)
	// A number with a chat already is no lookup.
	again := h.send(devA, testKey(4), contract.SendWhatsAppRequest{To: testOtherE164, Text: "Second"})
	if again.Message.ChatID != chat.ChatID || cli.sends() != 2 {
		t.Fatalf("send to a known number = %+v", again)
	}
	// Another device has its own budget, the global one is shared.
	var lr contract.WhatsAppLookupResponse
	h.ok(contract.BridgeOpLookup, contract.WhatsAppBridgeLookup{DeviceID: devB, To: testOtherE164}, &lr)
	// The budget survives a restart.
	h.restart()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	h.fails(contract.BridgeOpLookup, contract.WhatsAppBridgeLookup{DeviceID: devA, To: testOtherE164}, contract.ErrRateLimited)
}

func TestBridgeSendRateLimitPerDevice(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	for i := 0; i < contract.WhatsAppSendPerDevice[0].Count; i++ {
		h.send(devA, testKey(100+i), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Message"})
	}
	n := h.cli().sends()
	eb := h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(999), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "One too many"}), contract.ErrRateLimited)
	if eb.RetryAfterSeconds < 1 || h.cli().sends() != n {
		t.Fatalf("over the limit: %+v", eb)
	}
	// The refused key was not saved: it may be used once there is room.
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(999)}, contract.ErrWhatsAppSendAbandoned)
}

// The protocol regression: Whatsmeow resends a message's frame by itself
// when the socket reconnects within a few seconds of a send. The service
// must not reconnect while a send is in flight, and nothing afterwards may
// send the message again.
func TestBridgeReconnectWaitsForAnInFlightSend(t *testing.T) {
	entered := make(chan struct{})
	release := make(chan error)
	h := newHarness(t, harnessOpts{
		setup: func(f *linkFake) {
			f.onSend = func(ctx context.Context, c *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
				close(entered)
				err := <-release
				return whatsmeow.SendResponse{}, err
			}
		},
		tune: func(o *serviceOptions) { o.sendAckWait = 100 * time.Millisecond },
	})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()

	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Are you there?"})
	if sent.Message.Status != contract.WhatsAppSending {
		t.Fatalf("status before the ack = %s", sent.Message.Status)
	}
	<-entered
	before := cli.connects()
	cli.emit(&events.Disconnected{})
	time.Sleep(300 * time.Millisecond) // many reconnect delays
	if got := cli.connects(); got != before {
		t.Fatalf("the supervisor reconnected during a send: %d -> %d", before, got)
	}
	// Nothing new goes out meanwhile.
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(2), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Second"}), contract.ErrWhatsAppCannotSend)

	release <- errors.New("websocket disconnected before info query returned response")
	waitFor(t, "reconnect after the send ended", func() bool { return cli.connects() > before })
	waitForState(t, h.svc, StateReady, 3*time.Second)

	var lk contract.WhatsAppMessageResponse
	h.ok(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, &lk)
	if lk.Message.Status != contract.WhatsAppUncertain {
		t.Fatalf("after a lost connection: %s", lk.Message.Status)
	}
	replay := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Are you there?"})
	if !replay.Replayed || replay.Message.Status != contract.WhatsAppUncertain {
		t.Fatalf("replay = %+v", replay)
	}
	if cli.sends() != 1 {
		t.Fatalf("sends = %d: an uncertain message was sent again", cli.sends())
	}
}

func TestClientGateOrdersSendsAndConnects(t *testing.T) {
	g := newClientGate()
	if !g.tryBeginSend() {
		t.Fatal("send refused on an idle gate")
	}
	connected := make(chan error, 1)
	go func() { connected <- g.beginConnect(context.Background()) }()
	select {
	case <-connected:
		t.Fatal("connect began during a send")
	case <-time.After(100 * time.Millisecond):
	}
	g.endSend()
	if err := <-connected; err != nil {
		t.Fatal(err)
	}
	if g.tryBeginSend() {
		t.Fatal("send began during a connect")
	}
	g.endConnect()
	if !g.tryBeginSend() {
		t.Fatal("send refused after the connect")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if err := g.beginConnect(ctx); err == nil {
		t.Fatal("connect must give up with its context")
	}
	g.endSend()
}

func TestBridgeSendInterruptedIsUncertainAcrossRestart(t *testing.T) {
	entered := make(chan struct{}, 1)
	h := newHarness(t, harnessOpts{
		setup: func(f *linkFake) {
			f.onSend = func(ctx context.Context, c *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
				select {
				case entered <- struct{}{}:
				default:
				}
				<-ctx.Done()
				return whatsmeow.SendResponse{}, ctx.Err()
			}
		},
		tune: func(o *serviceOptions) { o.sendAckWait = 100 * time.Millisecond },
	})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	req := contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Late"}
	if s := h.send(devA, testKey(1), req).Message.Status; s != contract.WhatsAppSending {
		t.Fatalf("status = %s", s)
	}
	<-entered

	// A crash now leaves the record "sending": the next start must read it
	// as uncertain, never queue it again.
	crashView, err := openInbox(context.Background(), h.svc.store.db, inboxKey(h.cfg.identity), time.Now)
	if err != nil {
		t.Fatal(err)
	}
	m, ok, err := crashView.Message(context.Background(), h.svc.inbox.firstMessageIDForTest(t, chat.ChatID, true))
	if err != nil || !ok || m.Status != contract.WhatsAppUncertain {
		t.Fatalf("after a crash: %+v %v %v", m, ok, err)
	}

	h.restart() // cancels the send in progress
	waitForState(t, h.svc, StateReady, 3*time.Second)
	replay := h.send(devA, testKey(1), req)
	if !replay.Replayed || replay.Message.Status != contract.WhatsAppUncertain {
		t.Fatalf("replay after restart = %+v", replay)
	}
	if h.cli().sends() != 0 {
		t.Fatal("an uncertain message was sent again after a restart")
	}
}

func TestBridgeReceiptBeforeSendReturns(t *testing.T) {
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onSend = func(ctx context.Context, c *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
			// The delivery receipt overtakes the send's own answer.
			c.emit(receiptEvent(directFrom(testPeerPN), types.ReceiptTypeDelivered, id))
			return whatsmeow.SendResponse{ID: id, Timestamp: time.Now()}, nil
		}
	}})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Quick"})
	if sent.Message.Status != contract.WhatsAppDelivered {
		t.Fatalf("status = %s, want delivered", sent.Message.Status)
	}
}

func TestBridgeGroupSendNeedsEveryRecipient(t *testing.T) {
	group := &types.GroupInfo{
		JID:       testGroupJID,
		GroupName: types.GroupName{Name: "Weekend"},
		Participants: []types.GroupParticipant{
			{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
			{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
			{JID: testOtherLID, LID: testOtherLID, PhoneNumber: testOtherPN},
		},
	}
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.addLIDMapping(testPeerLID, testPeerPN)
		f.addLIDMapping(testOtherLID, testOtherPN)
		f.groups[testGroupJID] = group
	}})
	cli := h.cli()
	cli.emit(textEvent("G-1", groupFrom(testGroupJID, testPeerLID, testPeerPN), time.Now(), "Plans?"))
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
	if gchat.Members != 3 || !gchat.CanSend {
		t.Fatalf("group chat = %+v", gchat)
	}
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Saturday"})
	waID := h.svc.inbox.waIDForTest(t, sent.Message.MessageID)
	status := func() contract.WhatsAppMessageStatus {
		var r contract.WhatsAppMessageResponse
		h.ok(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: sent.Message.MessageID}, &r)
		return r.Message.Status
	}
	cli.emit(receiptEvent(groupFrom(testGroupJID, testPeerLID, testPeerPN), types.ReceiptTypeDelivered, waID))
	if s := status(); s != contract.WhatsAppSent {
		t.Fatalf("one of two recipients made it %s", s)
	}
	cli.emit(receiptEvent(groupFrom(testGroupJID, testPeerLID, testPeerPN), types.ReceiptTypeDelivered, waID)) // the same person again
	if s := status(); s != contract.WhatsAppSent {
		t.Fatalf("a repeated receipt made it %s", s)
	}
	cli.emit(receiptEvent(groupFrom(testGroupJID, testOtherLID, testOtherPN), types.ReceiptTypeDelivered, waID))
	if s := status(); s != contract.WhatsAppDelivered {
		t.Fatalf("both recipients: %s", s)
	}

	// Edits are the author's only.
	gm := h.svc.inbox.firstMessageIDForTest(t, gchat.ChatID, false)
	cli.emit(editEvent("E-1", groupFrom(testGroupJID, testOtherLID, testOtherPN), testGroupJID, "G-1", false, "Hijacked"))
	if m := h.message(gm); m.Text != "Plans?" || m.EditedAt != nil {
		t.Fatalf("another member edited a message: %+v", m)
	}
	cli.emit(editEvent("E-2", groupFrom(testGroupJID, testPeerLID, testPeerPN), testGroupJID, "G-1", true, "Plans for Saturday?"))
	if m := h.message(gm); m.Text != "Plans for Saturday?" || m.EditedAt == nil {
		t.Fatalf("author's edit: %+v", m)
	}
}

// ---------------------------------------------------------------------------
// Companion devices, edits, revokes, deletes and placeholders

func TestBridgeCompanionMessagesEditsAndRevokes(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	cli := h.cli()
	now := time.Now()
	cli.emit(textEvent("IN-1", directFrom(testPeerPN), now.Add(-3*time.Second), "Dinner?"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	if chat.Unread != 1 {
		t.Fatalf("unread = %d", chat.Unread)
	}
	start := h.changes("")

	// Alex answers on the Fold: an outbound message from the primary phone,
	// which also means he read the chat there.
	fold := textEvent("FOLD-1", types.MessageSource{Chat: testPeerPN, Sender: testOwnPN, IsFromMe: true}, now.Add(-2*time.Second), "Yes, 7pm")
	cli.emit(fold)
	desk := textEvent("DESK-1", types.MessageSource{Chat: testPeerPN, Sender: types.JID{User: testOwnPhoneDigits, Device: 9, Server: types.DefaultUserServer}, IsFromMe: true}, now.Add(-time.Second), "From the desk")
	cli.emit(desk)
	ch := h.changes(start.Cursor)
	if len(ch.Notify) != 0 {
		t.Fatalf("own messages notified: %+v", ch.Notify)
	}
	origins := map[string]contract.WhatsAppOrigin{}
	for _, m := range h.messages(chat.ChatID) {
		if m.Direction == contract.DirectionOutbound {
			origins[m.Text] = m.Origin
		}
	}
	if origins["Yes, 7pm"] != contract.WhatsAppFromPrimary || origins["From the desk"] != contract.WhatsAppFromLinkedDevice {
		t.Fatalf("origins = %+v", origins)
	}
	if c := chatByPhone(t, h.chats(), testPeerE164); c.Unread != 0 {
		t.Fatalf("unread after a reply from the Fold = %d", c.Unread)
	}

	in := h.svc.inbox.firstMessageIDForTest(t, chat.ChatID, false)
	cli.emit(editEvent("E-1", directFrom(testPeerPN), testPeerPN, "IN-1", true, "Dinner at 7?"))
	if m := h.message(in); m.Text != "Dinner at 7?" || m.EditedAt == nil {
		t.Fatalf("edit: %+v", m)
	}
	// An older edit arriving late changes nothing.
	old := editEvent("E-0", directFrom(testPeerPN), testPeerPN, "IN-1", true, "Stale")
	old.Info.Timestamp = now.Add(-time.Hour)
	cli.emit(old)
	if m := h.message(in); m.Text != "Dinner at 7?" {
		t.Fatalf("a stale edit applied: %+v", m)
	}
	cli.emit(revokeEvent("R-1", directFrom(testPeerPN), testPeerPN, "IN-1", true))
	if m := h.message(in); !m.Revoked || m.Text != "" {
		t.Fatalf("revoke: %+v", m)
	}
	// An edit after the revoke does not bring the text back.
	cli.emit(editEvent("E-3", directFrom(testPeerPN), testPeerPN, "IN-1", true, "Back again"))
	if m := h.message(in); !m.Revoked || m.Text != "" {
		t.Fatalf("edit after revoke: %+v", m)
	}

	// Delete for me removes it for good: redelivery does not bring it back.
	cli.emit(&events.DeleteForMe{ChatJID: testPeerPN, SenderJID: testPeerPN, MessageID: "IN-1", Timestamp: time.Now()})
	ch = h.changes(ch.Cursor)
	if len(ch.RemovedMessageIDs) != 1 || ch.RemovedMessageIDs[0] != in {
		t.Fatalf("removed = %+v", ch.RemovedMessageIDs)
	}
	cli.emit(textEvent("IN-1", directFrom(testPeerPN), now.Add(-3*time.Second), "Dinner?"))
	for _, m := range h.messages(chat.ChatID) {
		if m.MessageID == in || m.Text == "Dinner?" {
			t.Fatal("a deleted message came back")
		}
	}
}

func TestBridgePlaceholdersAndViewOnce(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	cli := h.cli()
	now := time.Now()
	cli.emit(imageEvent("IMG-1", directFrom(testPeerPN), now.Add(-2*time.Second), "Look at this", false))
	cli.emit(imageEvent("VO-1", directFrom(testPeerPN), now.Add(-time.Second), "secret caption", true))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	var photo, viewOnce *contract.WhatsAppMessage
	msgs := h.messages(chat.ChatID)
	for i := range msgs {
		switch {
		case msgs[i].Text == "Look at this":
			photo = &msgs[i]
		case msgs[i].Kind != contract.WhatsAppKindText:
			viewOnce = &msgs[i]
		}
	}
	if photo == nil || photo.Kind != contract.WhatsAppKindPhoto {
		t.Fatalf("photo placeholder: %+v", msgs)
	}
	if viewOnce == nil || strings.Contains(viewOnce.Text, "secret") {
		t.Fatalf("view once must keep no content: %+v", msgs)
	}
}

// ---------------------------------------------------------------------------
// Pause, unlink and logout

func TestBridgePauseStopsEverythingUntilResumed(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	on, off := true, false

	var st contract.WhatsAppStatus
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &on}, &st)
	if st.State != contract.WhatsAppPaused || cli.IsConnected() {
		t.Fatalf("paused status = %+v, connected %v", st, cli.IsConnected())
	}
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hi"}), contract.ErrWhatsAppPaused)
	msgs := h.messages(chat.ChatID) // history stays readable while paused
	h.fails(contract.BridgeOpRead, contract.WhatsAppBridgeRead{ChatID: chat.ChatID, Through: msgs[0].MessageID}, contract.ErrWhatsAppPaused)
	cli.emit(textEvent("WHILE-PAUSED", directFrom(testPeerPN), time.Now(), "Ignored"))
	if len(h.messages(chat.ChatID)) != len(msgs) {
		t.Fatal("a message was taken in while paused")
	}
	if cli.sends() != 0 {
		t.Fatal("sent while paused")
	}

	// Paused survives a restart and does not connect.
	h.restart()
	time.Sleep(100 * time.Millisecond)
	if s := h.status(); s.State != contract.WhatsAppPaused || h.cli().connects() != 0 {
		t.Fatalf("after restart: %+v, connects %d", s, h.cli().connects())
	}

	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &off}, &st)
	waitForState(t, h.svc, StateReady, 3*time.Second)
	if s := h.status(); s.State != contract.WhatsAppConnected {
		t.Fatalf("resumed: %+v", s)
	}
	h.send(devA, testKey(2), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Back"})

	// With read receipts off, a read reaches Alex's own devices only.
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{ReadReceipts: &off}, &st)
	if st.ReadReceipts {
		t.Fatal("read receipts still on")
	}
	cli = h.cli()
	cli.emit(textEvent("AFTER-RESUME", directFrom(testPeerPN), time.Now(), "Unread"))
	newest := h.messages(chat.ChatID)[0]
	h.ok(contract.BridgeOpRead, contract.WhatsAppBridgeRead{ChatID: chat.ChatID, Through: newest.MessageID}, nil)
	waitFor(t, "read-self receipt", func() bool {
		for _, c := range cli.reads() {
			for _, id := range c.ids {
				if id == "AFTER-RESUME" {
					return c.receiptType == types.ReceiptTypeReadSelf
				}
			}
		}
		return false
	})
}

func TestBridgeUnlinkLogsOutAndPurges(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Bye"})
	cur := h.changes("")
	cli := h.cli()

	var ur contract.WhatsAppUnlinkResponse
	h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, &ur)
	if !ur.RemoteRemoved || ur.Status.State != contract.WhatsAppUnlinked || ur.Status.Account != nil {
		t.Fatalf("unlink = %+v", ur)
	}
	if cli.logoutCountForTest() != 1 {
		t.Fatal("WhatsApp was not told")
	}
	devs, err := h.svc.store.GetAllDevices(context.Background())
	if err != nil || len(devs) != 0 {
		t.Fatalf("session keys left: %d %v", len(devs), err)
	}
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: cur.Cursor, Limit: 10}, contract.ErrWhatsAppResyncRequired)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, contract.ErrWhatsAppNotLinked)
	if n, err := h.svc.inbox.countMessagesForTest(); err != nil || n != 0 {
		t.Fatalf("messages left after unlink: %d %v", n, err)
	}
	_ = sent
}

func TestBridgeRemoteLogoutPurgesHistory(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	cli.fakeWAClient.mu.Lock()
	dev := cli.dev
	cli.fakeWAClient.mu.Unlock()
	if err := dev.Delete(context.Background()); err != nil {
		t.Fatal(err)
	}
	cli.emit(&events.LoggedOut{})
	waitFor(t, "logged out", func() bool { return h.status().State == contract.WhatsAppLoggedOut })
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)
	if n, err := h.svc.inbox.countMessagesForTest(); err != nil || n != 0 {
		t.Fatalf("messages left after remote logout: %d %v", n, err)
	}
	// Still logged out after a restart.
	h.restart()
	if s := h.status(); s.State != contract.WhatsAppLoggedOut {
		t.Fatalf("after restart: %s", s.State)
	}
}

// ---------------------------------------------------------------------------
// Privacy at rest

func TestBridgeInboxIsEncryptedAtRest(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	const marker = "Zebra crossing marker 7341"
	h.cli().emit(textEvent("ENC-1", directFrom(testPeerPN), time.Now(), marker))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: marker + " reply"})
	h.stop()
	for _, suffix := range []string{"", "-wal", "-journal"} {
		raw, err := os.ReadFile(h.dbPath + suffix)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		for _, secret := range []string{marker, testPeerPhoneDigits, "Anna Push"} {
			if bytes.Contains(raw, []byte(secret)) {
				t.Fatalf("%q in plain text in session.db%s", secret, suffix)
			}
		}
	}
}

func TestBridgeTypingBothWays(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	h.ok(contract.BridgeOpTyping, contract.WhatsAppBridgeTyping{ChatID: chat.ChatID, State: contract.WhatsAppTyping}, nil)
	waitFor(t, "typing sent", func() bool {
		cli.m.Lock()
		defer cli.m.Unlock()
		return len(cli.presence) == 1 && cli.presence[0].state == types.ChatPresenceComposing
	})
	cli.emit(&events.ChatPresence{MessageSource: directFrom(testPeerPN), State: types.ChatPresenceComposing})
	c := h.changes("")
	if len(c.Typing) != 1 || c.Typing[0].ChatID != chat.ChatID || c.Typing[0].State != contract.WhatsAppTyping {
		t.Fatalf("typing = %+v", c.Typing)
	}
}

func TestBridgeRelinkStartsANewHistory(t *testing.T) {
	var qrMu sync.Mutex
	qrs := map[*fakeWAClient]chan whatsmeow.QRChannelItem{}
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onQRChan = func(_ context.Context, c *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
			ch := make(chan whatsmeow.QRChannelItem, 4)
			ch <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventCode, Code: "2@fictional-link-code", Timeout: time.Minute}
			qrMu.Lock()
			qrs[c] = ch
			qrMu.Unlock()
			return ch, nil
		}
	}})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Before"})
	old := h.changes("")
	h.fails(contract.BridgeOpLink, struct{}{}, contract.ErrWhatsAppAlreadyLinked)

	h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, nil)
	var code contract.WhatsAppLinkCode
	h.ok(contract.BridgeOpLink, struct{}{}, &code)
	if code.Code != "2@fictional-link-code" || !code.ExpiresAt.After(time.Now().Add(contract.WhatsAppLinkCodeMargin)) {
		t.Fatalf("link code = %+v", code)
	}
	cli := h.cli()
	qrMu.Lock()
	ch := qrs[cli.fakeWAClient]
	qrMu.Unlock()
	if err := cli.simulatePairScan(context.Background(), testOwnADPN, ch); err != nil {
		t.Fatal(err)
	}
	waitForState(t, h.svc, StateConnecting, 2*time.Second)
	cli.emit(&events.Connected{}) // Whatsmeow reconnects after pairing
	waitFor(t, "connected again", func() bool { return h.status().State == contract.WhatsAppConnected })

	if chats := h.chats(); len(chats) != 0 {
		t.Fatalf("history of the old link survived: %d chats", len(chats))
	}
	h.fails(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: old.Cursor, Limit: 10}, contract.ErrWhatsAppResyncRequired)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, contract.ErrWhatsAppResyncRequired)
	fresh := h.changes("")
	h.cli().emit(textEvent("NEW-1", directFrom(testPeerPN), time.Now(), "After relinking"))
	if c := h.changes(fresh.Cursor); len(c.Messages) != 1 || len(c.Notify) != 1 {
		t.Fatalf("changes after relink: %+v", c)
	}
}

func TestBridgeDisappearingAndOldMessagesAreSwept(t *testing.T) {
	clk := newFakeClock(time.Now().UTC().Truncate(time.Millisecond))
	h := newHarness(t, harnessOpts{now: clk.Now})
	cli := h.cli()
	at := clk.Now()
	cli.emit(&events.Message{
		Info: types.MessageInfo{MessageSource: directFrom(testPeerPN), ID: "EPH-1", Timestamp: at},
		Message: &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{
			Text:        proto.String("Vanishing"),
			ContextInfo: &waE2E.ContextInfo{Expiration: proto.Uint32(60)},
		}},
	})
	cli.emit(textEvent("KEEP-1", directFrom(testPeerPN), at, "Stays"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	if n := len(h.messages(chat.ChatID)); n != 2 {
		t.Fatalf("messages = %d", n)
	}
	cur := h.changes("")

	clk.Advance(2 * time.Minute)
	if err := h.svc.inbox.sweep(context.Background()); err != nil {
		t.Fatal(err)
	}
	msgs := h.messages(chat.ChatID)
	if len(msgs) != 1 || msgs[0].Text != "Stays" {
		t.Fatalf("after expiry: %+v", msgs)
	}
	if c := h.changes(cur.Cursor); len(c.RemovedMessageIDs) != 1 {
		t.Fatalf("removal not in changes: %+v", c.RemovedMessageIDs)
	}

	clk.Advance(contract.WhatsAppRetention)
	if err := h.svc.inbox.sweep(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n, err := h.svc.inbox.countMessagesForTest(); err != nil || n != 0 {
		t.Fatalf("messages after retention: %d %v", n, err)
	}
}
