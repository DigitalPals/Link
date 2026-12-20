package main

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// ephemeralText is a disappearing text as WhatsApp's apps send it: the
// chat's timer in the text's context.
func ephemeralText(id string, src types.MessageSource, at time.Time, text string, secs uint32) *events.Message {
	return &events.Message{
		Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at},
		Message: &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{
			Text: proto.String(text), ContextInfo: &waE2E.ContextInfo{Expiration: proto.Uint32(secs)},
		}},
	}
}

// bareEphemeral is a text in an ephemeral wrapper that names no timer, as
// Whatsmeow hands it over after unwrapping.
func bareEphemeral(id string, src types.MessageSource, at time.Time, text string) *events.Message {
	inner := &waE2E.Message{Conversation: proto.String(text)}
	return &events.Message{
		Info:        types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at},
		Message:     inner,
		IsEphemeral: true,
		RawMessage:  &waE2E.Message{EphemeralMessage: &waE2E.FutureProofMessage{Message: inner}},
	}
}

// timerSetting is a chat's disappearing timer being set (0: off).
func timerSetting(id string, src types.MessageSource, at time.Time, secs uint32) *events.Message {
	return &events.Message{
		Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at},
		Message: &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
			Type:                      waE2E.ProtocolMessage_EPHEMERAL_SETTING.Enum(),
			EphemeralExpiration:       proto.Uint32(secs),
			EphemeralSettingTimestamp: proto.Int64(at.Unix()),
		}},
	}
}

func (c *fakeWAClient) lastSent(t *testing.T) sentRecord {
	t.Helper()
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.sent) == 0 {
		t.Fatal("nothing was sent")
	}
	return c.sent[len(c.sent)-1]
}

func ephemeralClock() *fakeClock {
	return newFakeClock(time.Now().UTC().Truncate(time.Second))
}

// Each way of reading history, run first after a message's time has
// come, never shows it, whenever the sweep runs.
func TestExpiredMessagesAreNeverServed(t *testing.T) {
	clk := ephemeralClock()
	h := newHarness(t, harnessOpts{now: clk.Now})
	cli := h.cli()
	at := clk.Now()
	words := []string{"alpha", "bravo", "charlie", "delta", "echo", "foxtrot"}
	for i, w := range words {
		cli.emit(ephemeralText(fmt.Sprintf("EPH-%d", i), directFrom(testPeerPN), at, "secret "+w, uint32(i+1)*3600))
	}
	chat := chatByPhone(t, h.chats(), testPeerE164)
	ids := map[string]contract.WhatsAppMessageID{}
	for _, m := range h.messages(chat.ChatID) {
		ids[strings.TrimPrefix(m.Text, "secret ")] = m.MessageID
	}
	if len(ids) != len(words) {
		t.Fatalf("messages = %v", ids)
	}
	cur := h.changes("").Cursor
	hits := func(q string) int {
		var sr contract.WhatsAppSearchResponse
		h.ok(contract.BridgeOpSearch, contract.WhatsAppSearchRequest{Query: q}, &sr)
		return len(sr.Hits)
	}
	if hits("alpha") != 1 {
		t.Fatal("search does not find the message before it expires")
	}

	clk.Advance(time.Hour)
	if n := hits("alpha"); n != 0 {
		t.Fatalf("search found an expired message (%d hits)", n)
	}
	clk.Advance(time.Hour)
	for _, m := range h.messages(chat.ChatID) {
		if m.MessageID == ids["bravo"] {
			t.Fatal("the message list shows an expired message")
		}
	}
	clk.Advance(time.Hour)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: ids["charlie"]}); code != http.StatusNotFound {
		t.Fatalf("an expired message answered %d", code)
	}
	clk.Advance(time.Hour)
	c := h.changes(cur)
	for _, m := range c.Messages {
		if strings.HasPrefix(m.Text, "secret ") && m.MessageID != ids["echo"] && m.MessageID != ids["foxtrot"] {
			t.Fatalf("changes carried an expired message: %+v", m)
		}
	}
	if len(c.RemovedMessageIDs) != 4 {
		t.Fatalf("changes removed %v, want the four expired", c.RemovedMessageIDs)
	}
	clk.Advance(time.Hour)
	if st := h.status(); st.UnreadMessages != 1 {
		t.Fatalf("status counts %d unread, want 1", st.UnreadMessages)
	}
	clk.Advance(time.Hour)
	for _, ch := range h.chats() {
		if ch.ChatID == chat.ChatID && ch.Unread != 0 {
			t.Fatalf("the chat list counts %d unread expired messages", ch.Unread)
		}
	}
	// A replay of an expired message never brings it back.
	cli.emit(ephemeralText("EPH-5", directFrom(testPeerPN), at, "secret foxtrot", 6*3600))
	if msgs := h.messages(chat.ChatID); len(msgs) != 0 {
		t.Fatalf("after every message expired: %+v", msgs)
	}
}

// Texts from Link go out with the chat's known timer and leave Link's
// store when they disappear; a replay or lookup of one then answers 410.
func TestSendsCarryTheChatsTimerAndDisappear(t *testing.T) {
	clk := ephemeralClock()
	h := newHarness(t, harnessOpts{now: clk.Now, setup: func(f *linkFake) {
		f.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
			return whatsmeow.SendResponse{ID: id, Chat: to, Timestamp: clk.Now()}, nil
		}
	}})
	cli := h.cli()
	chat := newChat(t, h, testPeerPN, testPeerE164)
	set := clk.Now()
	cli.emit(timerSetting("SET-1", directFrom(testPeerPN), set, 7*24*3600))
	week := contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "See you Friday"}
	h.send(devA, testKey(1), week)
	if got := cli.lastSent(t).timer; got != (disappearing{Seconds: 7 * 24 * 3600, SettingTS: set.Unix()}) {
		t.Fatalf("sent with timer %+v", got)
	}
	clk.Advance(time.Second)
	cli.emit(timerSetting("SET-2", directFrom(testPeerPN), clk.Now(), 24*3600))
	day := contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Tomorrow"}
	sent := h.send(devA, testKey(2), day)
	if got := cli.lastSent(t).timer; got.Seconds != 24*3600 {
		t.Fatalf("sent with timer %+v after it changed", got)
	}

	// Each lookup, run first after its text's time, finds it gone.
	clk.Advance(24 * time.Hour)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(2)}, contract.ErrWhatsAppResyncRequired)
	clk.Advance(6 * 24 * time.Hour)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), week), contract.ErrWhatsAppResyncRequired)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: sent.Message.MessageID}); code != http.StatusNotFound {
		t.Fatalf("a disappeared sent message answered %d", code)
	}
	if n := cli.sends(); n != 2 {
		t.Fatalf("sends = %d", n)
	}

	// The timer turned off: texts go out plain and stay, whatever older
	// news arrives late.
	cli.emit(timerSetting("SET-3", directFrom(testPeerPN), clk.Now(), 0))
	cli.emit(ephemeralText("LATE-1", directFrom(testPeerPN), clk.Now().Add(-time.Hour), "Delayed", 7*24*3600))
	kept := h.send(devA, testKey(3), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Kept"})
	if got := cli.lastSent(t).timer; got != (disappearing{}) {
		t.Fatalf("sent with timer %+v after it was turned off", got)
	}
	clk.Advance(30 * 24 * time.Hour)
	if m := h.message(kept.Message.MessageID); m.Text != "Kept" {
		t.Fatalf("kept message = %+v", m)
	}
}

// A text whose send never answers still leaves Link with its timer, and
// the late answer brings nothing back.
func TestUnansweredDisappearingSendStillExpires(t *testing.T) {
	clk := ephemeralClock()
	entered, release := make(chan struct{}), make(chan struct{})
	var once sync.Once
	free := func() { once.Do(func() { close(release) }) }
	h := newHarness(t, harnessOpts{
		now: clk.Now,
		setup: func(f *linkFake) {
			f.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
				close(entered)
				<-release
				return whatsmeow.SendResponse{ID: id, Chat: to, Timestamp: clk.Now()}, nil
			}
		},
		tune: func(o *serviceOptions) { o.sendAckWait = 50 * time.Millisecond },
	})
	t.Cleanup(free) // runs before the harness stops: a failed check never strands the send
	cli := h.cli()
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli.emit(timerSetting("SET-1", directFrom(testPeerPN), clk.Now(), 3600))
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Quick"})
	<-entered
	if sent.Message.Status != contract.WhatsAppSending {
		t.Fatalf("status = %s", sent.Message.Status)
	}
	clk.Advance(time.Hour)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: sent.Message.MessageID}); code != http.StatusNotFound {
		t.Fatalf("an expired unanswered send answered %d", code)
	}
	free()
	h.restart() // waits for the send's answer
	waitForState(t, h.svc, StateReady, 3*time.Second)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: sent.Message.MessageID}); code != http.StatusNotFound {
		t.Fatalf("the late answer brought it back: %d", code)
	}
}

// A group's texts go out with the timer WhatsApp states at the send; a
// group that disappears without a stated timer gets none.
func TestGroupSendsCarryTheGroupsTimer(t *testing.T) {
	clk := ephemeralClock()
	g := weekendGroup(0)
	g.IsEphemeral, g.DisappearingTimer = true, 24*3600
	h, gchat := groupHarness(t, g, harnessOpts{now: clk.Now, setup: func(f *linkFake) {
		f.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
			return whatsmeow.SendResponse{ID: id, Chat: to, Timestamp: clk.Now()}, nil
		}
	}})
	cli := h.cli()
	sent := h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Saturday"})
	if got := cli.lastSent(t).timer; got.Seconds != 24*3600 {
		t.Fatalf("sent with timer %+v", got)
	}
	clk.Advance(24 * time.Hour)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: sent.Message.MessageID}); code != http.StatusNotFound {
		t.Fatalf("a disappeared group message answered %d", code)
	}

	// A timer WhatsApp states at the send, unknown to Link before, sets
	// when the text leaves Link.
	cli.m.Lock()
	g.DisappearingTimer = 3600
	cli.m.Unlock()
	short := h.send(devA, testKey(3), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Soon"})
	clk.Advance(time.Hour)
	if code, _ := h.call(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: short.Message.MessageID}); code != http.StatusNotFound {
		t.Fatalf("a group message past the stated timer answered %d", code)
	}

	cli.m.Lock()
	g.DisappearingTimer = 0
	cli.m.Unlock()
	n := cli.sends()
	refused := h.send(devA, testKey(2), contract.SendWhatsAppRequest{ChatID: gchat.ChatID, Text: "Sunday"})
	if refused.Message.Status != contract.WhatsAppFailed || cli.sends() != n {
		t.Fatalf("a group without a stated timer: %+v, sends %d -> %d", refused.Message, n, cli.sends())
	}
}

// A disappearing message whose wrapper names no timer lives as long as
// its chat's known timer, else a day.
func TestEphemeralWrapperWithoutATimerStillDisappears(t *testing.T) {
	clk := ephemeralClock()
	h := newHarness(t, harnessOpts{now: clk.Now})
	cli := h.cli()
	timed := newChat(t, h, testPeerPN, testPeerE164)
	other := newChat(t, h, testOtherPN, testOtherE164)
	cli.emit(timerSetting("SET-1", directFrom(testPeerPN), clk.Now(), 3600))
	cli.emit(bareEphemeral("BARE-1", directFrom(testPeerPN), clk.Now(), "Psst"))
	cli.emit(bareEphemeral("BARE-2", directFrom(testOtherPN), clk.Now(), "Hush"))
	texts := func(chat contract.WhatsAppChatID) string {
		var out []string
		for _, m := range h.messages(chat) {
			out = append(out, m.Text)
		}
		return strings.Join(out, ",")
	}
	if texts(timed.ChatID) != "Psst,Seed" || texts(other.ChatID) != "Hush,Seed" {
		t.Fatalf("before: %q %q", texts(timed.ChatID), texts(other.ChatID))
	}
	clk.Advance(time.Hour)
	if texts(timed.ChatID) != "Seed" || texts(other.ChatID) != "Hush,Seed" {
		t.Fatalf("after an hour: %q %q", texts(timed.ChatID), texts(other.ChatID))
	}
	clk.Advance(23 * time.Hour)
	if texts(other.ChatID) != "Seed" {
		t.Fatalf("after a day: %q", texts(other.ChatID))
	}
}

func TestFirstTimerOnReply(t *testing.T) {
	for _, tt := range []struct {
		name  string
		event func(time.Time) *events.Message
		secs  uint32
	}{
		{"setting", func(at time.Time) *events.Message {
			return timerSetting("FIRST", directFrom(testPeerPN), at, 7*86400)
		}, 7 * 86400},
		{"bare", func(at time.Time) *events.Message {
			return bareEphemeral("FIRST", directFrom(testPeerPN), at, "Private")
		}, 86400},
	} {
		t.Run(tt.name, func(t *testing.T) {
			clk := ephemeralClock()
			h := newHarness(t, harnessOpts{now: clk.Now})
			h.cli().emit(tt.event(clk.Now()))
			h.cli().emit(textEvent("NEXT", directFrom(testPeerPN), clk.Now(), "Hello"))
			h.restart()
			waitForState(t, h.svc, StateReady, 3*time.Second)
			chat := chatByPhone(t, h.chats(), testPeerE164)
			h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Reply"})
			if got := h.cli().lastSent(t).timer.Seconds; got != tt.secs {
				t.Fatalf("reply timer = %d, want %d", got, tt.secs)
			}
		})
	}
}

func TestAliasMergeKeepsLatestTimerIncludingOff(t *testing.T) {
	for _, secs := range []uint32{0, 86400} {
		t.Run(fmt.Sprint(secs), func(t *testing.T) {
			clk := ephemeralClock()
			h := newHarness(t, harnessOpts{now: clk.Now})
			cli := h.cli()
			cli.emit(textEvent("PN", directFrom(testPeerPN), clk.Now(), "First"))
			cli.emit(textEvent("LID", directFrom(testPeerLID), clk.Now(), "Second"))
			if len(h.chats()) != 2 {
				t.Fatal("expected separate identities before the mapping")
			}
			cli.emit(timerSetting("WEEK", directFrom(testPeerPN), clk.Now().Add(-time.Second), 7*86400))
			cli.emit(timerSetting("RECENT", directFrom(testPeerLID), clk.Now(), secs))
			cli.addLIDMapping(testPeerLID, testPeerPN)
			ib := h.svc.inbox
			if err := ib.applyMappings(t.Context(), ib.generation(), []ProtocolIdentityMapping{{PN: testPeerPN, LID: testPeerLID}}); err != nil {
				t.Fatal(err)
			}
			chats := h.chats()
			if len(chats) != 1 {
				t.Fatalf("after merge: %d chats", len(chats))
			}
			h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chats[0].ChatID, Text: "Reply"})
			if got := cli.lastSent(t).timer.Seconds; got != secs {
				t.Fatalf("merged timer = %d, want %d", got, secs)
			}
		})
	}
}

// On the wire a disappearing text carries its timer in its context, the
// way the extraction reads WhatsApp's own; a plain one is a conversation.
func TestDisappearingTextOnTheWire(t *testing.T) {
	plain := textMessage("Hi", disappearing{})
	if plain.GetConversation() != "Hi" || plain.GetExtendedTextMessage() != nil {
		t.Fatalf("plain = %v", plain)
	}
	m := textMessage("Hi", disappearing{Seconds: 86400, SettingTS: 1700000000})
	ext := m.GetExtendedTextMessage()
	if ext.GetText() != "Hi" || ext.GetContextInfo().GetExpiration() != 86400 || ext.GetContextInfo().GetEphemeralSettingTimestamp() != 1700000000 {
		t.Fatalf("disappearing = %v", m)
	}
	content, _, ok := extractContentFromMessage(context.Background(), nil, testOwnPN, testOwnLID, m, false, false)
	if !ok || !content.IsEphemeral || content.EphemeralExpirationSeconds != 86400 || content.Text != "Hi" {
		t.Fatalf("read back as %+v", content)
	}
}
