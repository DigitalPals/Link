package main

import (
	"context"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// Only a linked session reads the history it is bound to. Every identity
// here is fictional.

func TestRemoteLogoutDuringUnlinkHasOnlyOnePurge(t *testing.T) {
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onLogout = func(context.Context) error {
			// A removal from the primary phone can arrive while Link waits
			// for its own request. This callback must not wait on adminMu.
			f.emit(&events.LoggedOut{})
			return nil
		}
	}})
	ib := h.svc.inbox
	before := ib.generation()
	out, err := h.svc.bridgeUnlink(t.Context())
	if err != nil || out.Validate() != nil {
		t.Fatalf("unlink: %v, state %s", err, out.Status.State)
	}
	if n := ib.generation() - before; n != 1 {
		t.Fatalf("got %d purges during one unlink", n)
	}
}

func TestLateLogoutCannotRetireNextLink(t *testing.T) {
	qr := make(chan whatsmeow.QRChannelItem, 2)
	qr <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventCode, Code: "2@fictional-link-code", Timeout: time.Minute}
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onQRChan = func(context.Context, *fakeWAClient, int) (<-chan whatsmeow.QRChannelItem, error) {
			return qr, nil
		}
	}})
	old := h.cli()
	newChat(t, h, testPeerPN, testPeerE164)
	// Suspend the remote logout at QR cleanup, after it has set the
	// service state. A phone acknowledges the logout and pairs again.
	entered, resume, done := make(chan struct{}), make(chan struct{}), make(chan struct{})
	release := sync.OnceFunc(func() { close(resume) })
	defer release()
	h.svc.mu.Lock()
	h.svc.qrCancel = func() { close(entered); <-resume }
	h.svc.mu.Unlock()
	go func() { old.emit(&events.LoggedOut{}); close(done) }()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("remote logout did not reach cleanup")
	}
	out, err := h.svc.bridgeUnlink(t.Context())
	if err != nil || out.Validate() != nil {
		t.Fatalf("unlink: %v, state %s", err, out.Status.State)
	}
	h.ok(contract.BridgeOpLink, struct{}{}, nil)
	cli := h.cli()
	if err := cli.simulatePairScan(t.Context(), testOwnADPN, qr); err != nil {
		t.Fatal(err)
	}
	cli.emit(&events.Connected{})
	newChat(t, h, testOtherPN, testOtherE164)
	gen := h.svc.inbox.generation()
	release()
	<-done
	if h.svc.inbox.generation() != gen || h.svc.inbox.loggedOut(t.Context()) || h.svc.requireHistory() != nil {
		t.Fatal("the previous logout retired the new link")
	}
	if chats := h.chats(); len(chats) != 1 || chats[0].Phone != testOtherE164 {
		t.Fatal("lost the new chat")
	}
}

func TestLogoutKeepsInboxClosed(t *testing.T) {
	entered, release := make(chan struct{}), make(chan struct{})
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.onLogout = func(ctx context.Context) error {
			close(entered)
			select {
			case <-release:
				return nil
			case <-ctx.Done():
				return ctx.Err()
			}
		}
	}})
	cli := h.cli()
	newChat(t, h, testPeerPN, testPeerE164)
	done := make(chan error, 1)
	go func() {
		_, err := h.svc.bridgeUnlink(t.Context())
		done <- err
	}()
	defer func() {
		close(release)
		if err := <-done; err != nil {
			t.Errorf("unlink: %v", err)
		}
	}()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("logout did not start")
	}
	// The logout connection is live. Neither recovery nor Connected
	// should re-bind the retiring device, even briefly.
	h.svc.recoverHistory()
	cli.emit(&events.Connected{})
	cli.emit(textEvent("LATE", directFrom(testOtherPN), time.Now(), "Late"))
	if !h.svc.inbox.isSealed() || h.svc.requireHistory() == nil {
		t.Fatal("reopened the retiring device's history during logout")
	}
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)
}

func TestKeyWaitCannotCrossRelink(t *testing.T) {
	h := newHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.registered[testOtherE164] = testOtherLID
	}})
	ib := h.svc.inbox
	k := contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}
	unlock, err := ib.lockKey(t.Context(), devA, k.IdempotencyKey)
	if err != nil {
		t.Fatal(err)
	}
	release := sync.OnceFunc(unlock)
	defer release()
	results := make(chan error, 2)
	go func() {
		_, err := h.svc.bridgeSendLookup(t.Context(), k)
		results <- err
	}()
	go func() {
		_, err := h.svc.bridgeSend(t.Context(), bridgeSendOf(devA, k.IdempotencyKey, contract.SendWhatsAppRequest{To: testOtherE164, Text: "Private"}))
		results <- err
	}()
	waitFor(t, "send and lookup waiting on the same key", func() bool {
		ib.klMu.Lock()
		defer ib.klMu.Unlock()
		return ib.keyLocks[string(devA)+"\x00"+k.IdempotencyKey].refs == 3
	})
	// Re-link the same account while the requests wait.
	if err := ib.purge(t.Context(), false); err != nil {
		t.Fatal(err)
	}
	if _, err := ib.adoptAccount(t.Context(), h.cli().GetJID().String()); err != nil {
		t.Fatal(err)
	}
	release()
	for range 2 {
		if err := <-results; err == nil || err.Error() != string(contract.ErrWhatsAppNotLinked) {
			t.Errorf("old request crossed relink: %v", err)
		}
	}
	if _, found, err := getSend(t.Context(), ib.db, devA, k.IdempotencyKey); found || err != nil || h.cli().sends() != 0 {
		t.Fatalf("unexpected send or fence in new inbox: found %t, error %v", found, err)
	}
}

// restartWithDevice restarts the harness on its store with the stored
// session replaced by one of jid (another account, or the original back).
func (h *harness) restartWithDevice(jid types.JID) {
	h.t.Helper()
	h.stop()
	st, err := openSessionStore(context.Background(), h.dbPath, h.dbKey)
	if err != nil {
		h.t.Fatalf("reopen store: %v", err)
	}
	devs, err := st.GetAllDevices(context.Background())
	if err != nil {
		h.t.Fatal(err)
	}
	for _, d := range devs {
		if err := st.container.DeleteDevice(context.Background(), d); err != nil {
			h.t.Fatal(err)
		}
	}
	saveSyntheticDevice(h.t, st, jid)
	h.start(st)
}

// A session of another account (account_mismatch) holds no history: a
// send or a lookup of a known key answers whatsapp_not_linked, not the old
// message, and a lookup of an unknown key fences nothing.
func TestNotLinkedSendsNeitherReplayNorFence(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	req := contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Private words"}
	before := h.changes("")
	h.send(devA, testKey(1), req)

	stranger := types.JID{User: "31699999999", Device: 3, Server: types.DefaultUserServer}
	h.restartWithDevice(stranger)
	waitForState(t, h.svc, StateAccountMismatch, 3*time.Second)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), req), contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(2)}, contract.ErrWhatsAppNotLinked)
	if c := h.changes(before.Cursor); len(c.Messages)+len(c.Chats) != 0 || c.Status.State != contract.WhatsAppAccountMismatch {
		t.Fatalf("changes of a mismatched session: %+v", c)
	}
	if st := h.status(); st.UnreadMessages != 0 || st.HistorySince != nil {
		t.Fatalf("status of a mismatched session shows history: %+v", st)
	}

	// The operator puts the right session back: the key looked up while
	// mismatched was never fenced, and sends.
	h.restartWithDevice(testOwnADPN)
	waitForState(t, h.svc, StateReady, 3*time.Second)
	if again := h.send(devA, testKey(1), req); !again.Replayed {
		t.Fatalf("known key = %+v", again)
	}
	if sent := h.send(devA, testKey(2), req); sent.Replayed || h.cli().sends() != 1 {
		t.Fatalf("a key looked up while not linked was fenced: %+v", sent)
	}
}

// failPurges makes every deletion of a message fail, as a broken database
// would, until the returned function is called.
func failPurges(t *testing.T, h *harness) func() {
	t.Helper()
	if _, err := h.svc.store.db.Exec(`CREATE TRIGGER link_test_fail_purge BEFORE DELETE ON link_wa_message
		BEGIN SELECT RAISE(ABORT, 'test: storage failure'); END`); err != nil {
		t.Fatal(err)
	}
	return func() {
		if _, err := h.svc.store.db.Exec(`DROP TRIGGER link_test_fail_purge`); err != nil {
			t.Fatal(err)
		}
	}
}

// A purge that fails leaves the old history closed: through the unlink,
// a relink of the same device (PairSuccess) and its connection, until a
// retry purges it. Then the new link starts empty.
func TestFailedPurgeNeverExposesTheOldHistory(t *testing.T) {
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

	restore := failPurges(t, h)
	h.fails(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, contract.ErrWhatsAppUnavailable)
	if n, _ := h.svc.inbox.countMessagesForTest(); n == 0 {
		t.Fatal("the test needs the purge to fail")
	}
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)

	// Linked again, with the same device: the old history stays closed.
	h.ok(contract.BridgeOpLink, struct{}{}, nil)
	cli := h.cli()
	qrMu.Lock()
	ch := qrs[cli.fakeWAClient]
	qrMu.Unlock()
	if err := cli.simulatePairScan(context.Background(), testOwnADPN, ch); err != nil {
		t.Fatal(err)
	}
	cli.emit(&events.Connected{})
	waitFor(t, "connected again", func() bool { return h.status().State == contract.WhatsAppConnected })
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpMessages, contract.WhatsAppBridgePage{ChatID: chat.ChatID, Limit: 10}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Before"}), contract.ErrWhatsAppNotLinked)
	h.fails(contract.BridgeOpSearch, contract.WhatsAppSearchRequest{Query: "Before"}, contract.ErrWhatsAppNotLinked)
	if c := h.changes(old.Cursor); len(c.Messages)+len(c.Chats) != 0 {
		t.Fatalf("changes of the old link: %+v", c)
	}
	if st := h.status(); st.UnreadMessages != 0 || st.HistorySince != nil {
		t.Fatalf("status shows the old history: %+v", st)
	}

	// The database recovers: the worker purges and binds the new link.
	restore()
	h.svc.wakeWorker()
	waitFor(t, "a recovered, empty history", func() bool {
		status, _ := h.call(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10})
		return status == 200
	})
	if chats := h.chats(); len(chats) != 0 {
		t.Fatalf("old chats after the recovery: %d", len(chats))
	}
	h.fails(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: old.Cursor, Limit: 10}, contract.ErrWhatsAppResyncRequired)
	h.fails(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, contract.ErrWhatsAppResyncRequired)
}

// A remote logout closes the history before its purge. A stop between the
// two (a crash, Whatsmeow not done deleting the session) never brings the
// old history back: the next start purges it.
func TestInterruptedLogoutPurgesOnTheNextStart(t *testing.T) {
	h := newHarness(t, harnessOpts{})
	newChat(t, h, testPeerPN, testPeerE164)
	old := h.changes("")
	h.svc.inbox.retire(context.Background(), true)
	h.fails(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: 10}, contract.ErrWhatsAppNotLinked)

	h.restart()
	waitForState(t, h.svc, StateReady, 3*time.Second)
	if chats := h.chats(); len(chats) != 0 {
		t.Fatalf("history survived an interrupted logout: %d chats", len(chats))
	}
	h.fails(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: old.Cursor, Limit: 10}, contract.ErrWhatsAppResyncRequired)
}
