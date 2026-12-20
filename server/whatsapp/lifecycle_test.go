package main

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// Connection lifecycle regressions: WhatsApp's stream error 515, dials that
// waited for a send, slow lookups, the unlink's own connection and the late
// callbacks of a replaced client. Every identity is fictional.

func TestRealClientLeavesTheLoginReconnectToTheSupervisor(t *testing.T) {
	dbKey, _, _, _ := testSecretFixture(t, testOwnPhoneDigits)
	st, _ := openTestStoreAndDBPath(t, dbKey)
	defer st.Close()
	c, ok := newRealWAClient(st.NewDevice()).(*realWAClient)
	if !ok {
		t.Fatal("not the real client")
	}
	if !c.cli.DisableLoginAutoReconnect || c.cli.EnableAutoReconnect || c.cli.InitialAutoReconnect {
		t.Fatalf("Whatsmeow may dial by itself: login %v, auto %v, initial %v",
			!c.cli.DisableLoginAutoReconnect, c.cli.EnableAutoReconnect, c.cli.InitialAutoReconnect)
	}
}

// blockingSends makes every send of the harness's clients wait for release.
type blockingSends struct {
	entered chan types.MessageID
	release chan error
}

func newBlockingSends() *blockingSends {
	return &blockingSends{entered: make(chan types.MessageID, 4), release: make(chan error)}
}

func (b *blockingSends) install(f *linkFake) {
	f.onSend = func(_ context.Context, _ *fakeWAClient, _ types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		b.entered <- id
		return whatsmeow.SendResponse{}, <-b.release
	}
}

// Stream error 515 while a send waits for its acknowledgement: Whatsmeow
// would resend the frame on a socket that is back within five seconds.
// The supervisor closes the socket, and dials only once the send is over,
// for the device API's send and for the CLI's test send alike.
func TestLoginReconnectNeverRedialsDuringASend(t *testing.T) {
	bs := newBlockingSends()
	h := newHarness(t, harnessOpts{
		setup: bs.install,
		tune:  func(o *serviceOptions) { o.sendAckWait = 50 * time.Millisecond },
	})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	lost := errors.New("websocket disconnected before info query returned response")

	paths := []struct {
		name  string
		start func() <-chan struct{}
	}{
		{"device API send", func() <-chan struct{} {
			done := make(chan struct{})
			go func() {
				defer close(done)
				h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Running late"})
			}()
			return done
		}},
		{"CLI test send", func() <-chan struct{} {
			done := make(chan struct{})
			go func() {
				defer close(done)
				_, _ = h.svc.SendTest(context.Background(), "+31600000001", 50*time.Millisecond)
			}()
			return done
		}},
	}
	for _, p := range paths {
		waitForState(t, h.svc, StateReady, 3*time.Second)
		sendsBefore := cli.sends()
		done := p.start()
		<-bs.entered
		dials := cli.connects()
		cli.emit(&events.ManualLoginReconnect{})
		waitFor(t, p.name+": the supervisor closes the socket", func() bool { return !cli.IsConnected() })
		time.Sleep(300 * time.Millisecond) // many reconnect delays
		if got := cli.connects(); got != dials {
			t.Fatalf("%s: dialled during the send: %d -> %d", p.name, dials, got)
		}
		bs.release <- lost
		<-done
		waitFor(t, p.name+": dial after the send", func() bool { return cli.connects() == dials+1 })
		waitForState(t, h.svc, StateReady, 3*time.Second)
		if got := cli.sends(); got != sendsBefore+1 {
			t.Fatalf("%s: sends %d -> %d", p.name, sendsBefore, got)
		}
	}

	var lk contract.WhatsAppMessageResponse
	h.ok(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, &lk)
	if lk.Message.Status != contract.WhatsAppUncertain {
		t.Fatalf("after the 515: %s", lk.Message.Status)
	}
	if s := h.svc.Status().LastTestSend; s != TestSendUncertain {
		t.Fatalf("test send after the 515: %s", s)
	}
	if cli.sends() != 2 {
		t.Fatalf("sends = %d: something went out again", cli.sends())
	}
}

// After pairing, WhatsApp ends the stream with 515 and the device logs in
// on a new one. That dial is the supervisor's now, whichever of the 515
// and PairSuccess Link sees first, and without waiting for the watchdog.
func TestPostPairLoginReconnectIsDialledBySupervisor(t *testing.T) {
	for _, early := range []bool{false, true} {
		var qrMu sync.Mutex
		qrs := map[*fakeWAClient]chan whatsmeow.QRChannelItem{}
		h := newHarness(t, harnessOpts{
			unpaired: true,
			setup: func(f *linkFake) {
				f.onQRChan = func(_ context.Context, c *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
					ch := make(chan whatsmeow.QRChannelItem, 4)
					ch <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventCode, Code: "2@fictional-link-code", Timeout: time.Minute}
					qrMu.Lock()
					qrs[c] = ch
					qrMu.Unlock()
					return ch, nil
				}
			},
			tune: func(o *serviceOptions) { o.postPairWatchdogDelay = time.Hour },
		})
		var code contract.WhatsAppLinkCode
		h.ok(contract.BridgeOpLink, struct{}{}, &code)
		cli := h.cli()
		qrMu.Lock()
		ch := qrs[cli.fakeWAClient]
		qrMu.Unlock()
		if early {
			cli.fakeWAClient.mu.Lock()
			orig := cli.prePairCallback
			cli.prePairCallback = func(jid types.JID, platform, business string) bool {
				ok := orig(jid, platform, business)
				if ok {
					cli.emit(&events.ManualLoginReconnect{}) // the 515 overtakes PairSuccess
				}
				return ok
			}
			cli.fakeWAClient.mu.Unlock()
		}
		dials := cli.connects()
		if err := cli.simulatePairScan(context.Background(), testOwnADPN, ch); err != nil {
			t.Fatal(err)
		}
		if !early {
			cli.emit(&events.ManualLoginReconnect{})
		}
		waitFor(t, "the post-pair dial", func() bool { return cli.connects() > dials })
		waitFor(t, "connected after pairing", func() bool { return h.status().State == contract.WhatsAppConnected })
		h.stop()
	}
}

// A dial that waited for a send must not go ahead once Link was paused.
func TestDialThatWaitedForASendStaysOffWhenPaused(t *testing.T) {
	bs := newBlockingSends()
	h := newHarness(t, harnessOpts{
		setup: bs.install,
		tune:  func(o *serviceOptions) { o.sendAckWait = 50 * time.Millisecond },
	})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	cli := h.cli()
	done := make(chan struct{})
	go func() {
		defer close(done)
		h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hello"})
	}()
	<-bs.entered
	dials := cli.connects()
	cli.emit(&events.Disconnected{})
	waitFor(t, "a dial waiting for the send", func() bool {
		h.svc.mu.Lock()
		defer h.svc.mu.Unlock()
		return h.svc.state == StateConnecting
	})
	on := true
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &on}, nil)
	bs.release <- errors.New("websocket disconnected")
	<-done
	time.Sleep(300 * time.Millisecond)
	if got := cli.connects(); got != dials {
		t.Fatalf("dialled while paused: %d -> %d", dials, got)
	}
	if s := h.status(); s.State != contract.WhatsAppPaused {
		t.Fatalf("state = %s", s.State)
	}
}

// A send to a new number looks the number up first, which can take
// seconds. Link must decide again after it: an unlink that began meanwhile
// means nothing goes out.
func TestSendAfterASlowLookupIsRefusedWhileUnlinking(t *testing.T) {
	lookupIn, lookupGo := make(chan struct{}), make(chan struct{})
	logoutIn, logoutGo := make(chan struct{}), make(chan struct{})
	var once sync.Once
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.registered[testOtherE164] = testOtherLID
		f.onLookup = func() {
			once.Do(func() {
				close(lookupIn)
				<-lookupGo
			})
		}
		f.onLogout = func(context.Context) error {
			close(logoutIn)
			<-logoutGo
			return nil
		}
	}})
	cli := h.cli()
	type answer struct {
		status int
		body   []byte
	}
	sendDone := make(chan answer, 1)
	go func() {
		status, body := h.call(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{To: testOtherE164, Text: "Hi"}))
		sendDone <- answer{status, body}
	}()
	<-lookupIn
	unlinkDone := make(chan struct{})
	go func() {
		defer close(unlinkDone)
		h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, nil)
	}()
	<-logoutIn // unlinking, the old client still connected
	close(lookupGo)
	got := <-sendDone
	close(logoutGo)
	<-unlinkDone
	if got.status != contract.ErrWhatsAppCannotSend.HTTPStatus() || !strings.Contains(string(got.body), string(contract.ErrWhatsAppCannotSend)) {
		t.Fatalf("send during an unlink: %d %s", got.status, got.body)
	}
	if n := cli.sends(); n != 0 {
		t.Fatalf("sent %d message(s) during an unlink", n)
	}
}

// Unlinking while paused connects briefly to tell WhatsApp. Whatsmeow's
// socket lives on its dial's context: it must stay open for the logout.
func TestUnlinkWhilePausedKeepsItsConnectionForTheLogout(t *testing.T) {
	var mu sync.Mutex
	var dialCtx context.Context
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		prev := f.onConnect
		f.onConnect = func(ctx context.Context, c *fakeWAClient, n int) error {
			mu.Lock()
			dialCtx = ctx
			mu.Unlock()
			return prev(ctx, c, n)
		}
		f.onLogout = func(context.Context) error {
			mu.Lock()
			defer mu.Unlock()
			if dialCtx == nil || dialCtx.Err() != nil {
				return errors.New("websocket closed")
			}
			return nil
		}
	}})
	cli := h.cli()
	on := true
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &on}, nil)
	if cli.IsConnected() {
		t.Fatal("still connected while paused")
	}
	var ur contract.WhatsAppUnlinkResponse
	h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, &ur)
	if !ur.RemoteRemoved || cli.logoutCountForTest() != 1 {
		t.Fatalf("unlink while paused: remote removed %v, logouts %d", ur.RemoteRemoved, cli.logoutCountForTest())
	}
}

// A replaced client's late callbacks change nothing: not the CLI's test
// send, not typing.
func TestReplacedClientEventsAreIgnored(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	old := h.cli()
	if _, err := h.svc.SendTest(context.Background(), "+31600000001", 50*time.Millisecond); err != nil {
		t.Fatalf("test send: %v", err)
	}
	old.fakeWAClient.mu.Lock()
	testID := old.sent[0].id
	old.fakeWAClient.mu.Unlock()
	if s := h.svc.Status().LastTestSend; s != TestSendSent {
		t.Fatalf("test send = %s", s)
	}

	// Typing of this link reaches WhatsApp; a request of another
	// generation never does.
	gen := h.svc.inbox.generation()
	h.svc.typingCh <- typingReq{gen: gen + 1, chat: testPeerPN, state: contract.WhatsAppTyping}
	h.ok(contract.BridgeOpTyping, contract.WhatsAppBridgeTyping{ChatID: chat.ChatID, State: contract.WhatsAppTyping}, nil)
	waitFor(t, "typing sent", func() bool {
		old.m.Lock()
		defer old.m.Unlock()
		return len(old.presence) > 0
	})
	old.m.Lock()
	n := len(old.presence)
	old.m.Unlock()
	if n != 1 {
		t.Fatalf("chat presences = %d, want only the current link's", n)
	}

	h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, nil)
	recipient := types.NewJID("31600000001", types.DefaultUserServer)
	h.svc.handleEvent(old, &events.Receipt{
		MessageSource: types.MessageSource{Chat: recipient, Sender: recipient},
		MessageIDs:    []types.MessageID{testID},
		Type:          types.ReceiptTypeDelivered,
		Timestamp:     time.Now(),
	})
	if s := h.svc.Status().LastTestSend; s != TestSendSent {
		t.Fatalf("a replaced client's receipt moved the test send to %s", s)
	}
}

// Link never announces itself online to get typing notices.
func TestLinkNeverAnnouncesPresence(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	h.send(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hi"})
	h.ok(contract.BridgeOpTyping, contract.WhatsAppBridgeTyping{ChatID: chat.ChatID, State: contract.WhatsAppTyping}, nil)
	h.restart()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	for _, c := range h.clients {
		c.m.Lock()
		n := len(c.presences)
		c.m.Unlock()
		if n != 0 {
			t.Fatalf("presence sent %d time(s)", n)
		}
	}
}
