package main

import (
	"bytes"
	"context"
	"errors"
	"image/png"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waAdv"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func newFakeClock(t time.Time) *fakeClock {
	return &fakeClock{now: t}
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

type sentRecord struct {
	to    types.JID
	id    types.MessageID
	text  string
	timer disappearing
}

type fakeWAClient struct {
	mu              sync.Mutex
	dev             *store.Device
	connected       bool
	loggedIn        bool
	prePairCallback func(jid types.JID, platform, businessName string) bool
	handlers        map[uint32]whatsmeow.EventHandler
	nextHandlerID   uint32
	msgSeq          atomic.Uint64

	connectCount int
	qrChanCount  int
	sendCount    int
	sent         []sentRecord

	onConnect func(ctx context.Context, c *fakeWAClient, attempt int) error
	onQRChan  func(ctx context.Context, c *fakeWAClient, attempt int) (<-chan whatsmeow.QRChannelItem, error)
	onSend    func(ctx context.Context, c *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error)
}

func newFakeWAClient(dev *store.Device) *fakeWAClient {
	return &fakeWAClient{
		dev:      dev,
		handlers: make(map[uint32]whatsmeow.EventHandler),
	}
}

func (c *fakeWAClient) ConnectContext(ctx context.Context) error {
	c.mu.Lock()
	c.connectCount++
	attempt := c.connectCount
	fn := c.onConnect
	c.mu.Unlock()

	if fn != nil {
		if err := fn(ctx, c, attempt); err != nil {
			return err
		}
	}
	c.mu.Lock()
	c.connected = true
	c.mu.Unlock()
	return nil
}

func (c *fakeWAClient) Disconnect() {
	c.mu.Lock()
	c.connected = false
	c.loggedIn = false
	c.mu.Unlock()
}

func (c *fakeWAClient) IsConnected() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.connected
}

func (c *fakeWAClient) IsLoggedIn() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.loggedIn
}

func (c *fakeWAClient) GetJID() types.JID {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.dev == nil {
		return types.EmptyJID
	}
	return c.dev.GetJID()
}

func (c *fakeWAClient) IsStoreDeleted() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.dev == nil || c.dev.Deleted
}

func (c *fakeWAClient) GetQRChannel(ctx context.Context) (<-chan whatsmeow.QRChannelItem, error) {
	c.mu.Lock()
	if c.connected {
		c.mu.Unlock()
		return nil, whatsmeow.ErrQRAlreadyConnected
	}
	if c.dev != nil && c.dev.ID != nil {
		c.mu.Unlock()
		return nil, whatsmeow.ErrQRStoreContainsID
	}
	c.qrChanCount++
	attempt := c.qrChanCount
	fn := c.onQRChan
	c.mu.Unlock()

	if fn != nil {
		return fn(ctx, c, attempt)
	}
	ch := make(chan whatsmeow.QRChannelItem, 8)
	return ch, nil
}

func (c *fakeWAClient) GenerateMessageID() types.MessageID {
	n := c.msgSeq.Add(1)
	return "3EB0TESTMSG" + strconv.FormatUint(n, 10)
}

func (c *fakeWAClient) SendTextMessage(ctx context.Context, to types.JID, id types.MessageID, text string, timer disappearing) (whatsmeow.SendResponse, error) {
	c.mu.Lock()
	c.sendCount++
	c.sent = append(c.sent, sentRecord{to: to, id: id, text: text, timer: timer})
	fn := c.onSend
	c.mu.Unlock()

	if fn != nil {
		return fn(ctx, c, to, id, text)
	}
	return whatsmeow.SendResponse{
		ID:        id,
		Chat:      to,
		Timestamp: time.Now(),
	}, nil
}

func (c *fakeWAClient) AddEventHandler(handler whatsmeow.EventHandler) uint32 {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.nextHandlerID++
	id := c.nextHandlerID
	c.handlers[id] = handler
	return id
}

func (c *fakeWAClient) RemoveEventHandler(id uint32) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	_, ok := c.handlers[id]
	delete(c.handlers, id)
	return ok
}

func (c *fakeWAClient) SetPrePairCallback(fn func(jid types.JID, platform, businessName string) bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.prePairCallback = fn
}

func (c *fakeWAClient) emit(evt any) {
	c.mu.Lock()
	if _, ok := evt.(*events.Connected); ok {
		c.connected = true
		c.loggedIn = true
	}
	if _, ok := evt.(*events.Disconnected); ok {
		c.connected = false
		c.loggedIn = false
	}
	if _, ok := evt.(*events.LoggedOut); ok {
		c.connected = false
		c.loggedIn = false
	}
	list := make([]whatsmeow.EventHandler, 0, len(c.handlers))
	for _, h := range c.handlers {
		list = append(list, h)
	}
	c.mu.Unlock()

	for _, h := range list {
		h(evt)
	}
}

func (c *fakeWAClient) simulatePairScan(ctx context.Context, jid types.JID, qrCh chan whatsmeow.QRChannelItem) error {
	c.mu.Lock()
	cb := c.prePairCallback
	dev := c.dev
	c.mu.Unlock()

	if cb != nil && !cb(jid, "android", "Test") {
		c.Disconnect()
		if qrCh != nil {
			qrCh <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventError, Error: whatsmeow.ErrPairRejectedLocally}
			close(qrCh)
		}
		c.emit(&events.PairError{ID: jid, Error: whatsmeow.ErrPairRejectedLocally})
		return whatsmeow.ErrPairRejectedLocally
	}
	dev.ID = &jid
	dev.Account = &waAdv.ADVSignedDeviceIdentity{
		Details:             []byte("details"),
		AccountSignatureKey: make([]byte, 32),
		AccountSignature:    make([]byte, 64),
		DeviceSignature:     make([]byte, 64),
	}
	if err := dev.Save(ctx); err != nil {
		return err
	}
	if qrCh != nil {
		qrCh <- whatsmeow.QRChannelSuccess
		close(qrCh)
	}
	c.emit(&events.PairSuccess{ID: jid})
	return nil
}

func openTestStoreAndDBPath(t *testing.T, dbKeyHex string) (*sessionStore, string) {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "state")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	dbPath := filepath.Join(dir, "session.db")
	st, err := openSessionStore(context.Background(), dbPath, dbKeyHex)
	if err != nil {
		t.Fatalf("openSessionStore: %v", err)
	}
	return st, dbPath
}

func saveSyntheticDevice(t *testing.T, st *sessionStore, jid types.JID) {
	t.Helper()
	dev := st.NewDevice()
	dev.ID = &jid
	dev.Account = &waAdv.ADVSignedDeviceIdentity{
		Details:             []byte("details"),
		AccountSignatureKey: make([]byte, 32),
		AccountSignature:    make([]byte, 64),
		DeviceSignature:     make([]byte, 64),
	}
	if err := dev.Save(context.Background()); err != nil {
		t.Fatalf("dev.Save: %v", err)
	}
}

func waitForState(t *testing.T, svc *service, want ServiceState, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if svc.Status().State == want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for state %q; got %+v", want, svc.Status())
}

func TestServiceQRLifecycleCacheExpiryAndReRequest(t *testing.T) {
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)
	clk := newFakeClock(time.Unix(1700000000, 0))

	var cli *fakeWAClient
	var qrChannels []chan whatsmeow.QRChannelItem
	var chMu sync.Mutex

	svc, err := newService(context.Background(), serviceOptions{
		store:          st,
		identity:       cfg.identity,
		now:            clk.Now,
		qrMinRemaining: 5 * time.Second,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onQRChan = func(_ context.Context, _ *fakeWAClient, attempt int) (<-chan whatsmeow.QRChannelItem, error) {
				ch := make(chan whatsmeow.QRChannelItem, 8)
				chMu.Lock()
				qrChannels = append(qrChannels, ch)
				chMu.Unlock()
				if attempt == 1 {
					// Emit initial code valid for 60s.
					ch <- whatsmeow.QRChannelItem{
						Event:   whatsmeow.QRChannelEventCode,
						Code:    "https://wa.me/settings/linked_devices#qr-code-one",
						Timeout: 60 * time.Second,
					}
				} else {
					ch <- whatsmeow.QRChannelItem{
						Event:   whatsmeow.QRChannelEventCode,
						Code:    "https://wa.me/settings/linked_devices#qr-code-fresh-session",
						Timeout: 60 * time.Second,
					}
				}
				return ch, nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	if stResp := svc.Status(); stResp.State != StateUnpaired || stResp.Paired {
		t.Fatalf("initial status = %+v, want unpaired", stResp)
	}

	// First QR request starts pairing and returns valid PNG bytes.
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	png1, err := svc.GetQRPNG(ctx)
	if err != nil {
		t.Fatalf("GetQRPNG 1: %v", err)
	}
	img1, err := png.Decode(bytes.NewReader(png1))
	if err != nil || img1.Bounds().Dx() != qrPNGSize || img1.Bounds().Dy() != qrPNGSize {
		t.Fatalf("invalid PNG 1: err=%v bounds=%v", err, img1)
	}
	if svc.Status().State != StatePairing {
		t.Fatalf("state during pairing = %q, want pairing", svc.Status().State)
	}

	// Second QR request while still valid reuses active QR without reconnecting.
	clk.Advance(30 * time.Second)
	png2, err := svc.GetQRPNG(ctx)
	if err != nil {
		t.Fatalf("GetQRPNG 2: %v", err)
	}
	if !bytes.Equal(png1, png2) {
		t.Fatal("expected still-valid cached QR PNG to be returned")
	}
	cli.mu.Lock()
	if cli.connectCount != 1 {
		t.Fatalf("connectCount = %d, want 1", cli.connectCount)
	}
	cli.mu.Unlock()

	// Advance into safety margin (<5s left): GetQRPNG must NOT return expiring QR;
	// it waits for rotated code.
	clk.Advance(27 * time.Second) // 3s left (< 5s margin)
	type qrRes struct {
		b   []byte
		err error
	}
	resCh := make(chan qrRes, 1)
	go func() {
		b, e := svc.GetQRPNG(ctx)
		resCh <- qrRes{b, e}
	}()
	time.Sleep(40 * time.Millisecond)
	select {
	case r := <-resCh:
		t.Fatalf("returned expiring QR early: err=%v len=%d", r.err, len(r.b))
	default:
	}

	// Deliver rotated code on same channel.
	chMu.Lock()
	ch1 := qrChannels[0]
	chMu.Unlock()
	ch1 <- whatsmeow.QRChannelItem{
		Event:   whatsmeow.QRChannelEventCode,
		Code:    "https://wa.me/settings/linked_devices#qr-code-rotated-two",
		Timeout: 20 * time.Second,
	}
	r := <-resCh
	if r.err != nil {
		t.Fatalf("rotated GetQRPNG failed: %v", r.err)
	}
	if bytes.Equal(r.b, png1) {
		t.Fatal("expected rotated PNG to differ from expired QR PNG")
	}

	original := cli
	// Simulate full QR session timeout (all codes expired).
	ch1 <- whatsmeow.QRChannelTimeout
	close(ch1)
	waitForState(t, svc, StateUnpaired, 2*time.Second)

	// Re-requesting QR after expiry cleanly opens a fresh QR session.
	png3, err := svc.GetQRPNG(ctx)
	if err != nil {
		t.Fatalf("re-request GetQRPNG after expiry failed: %v", err)
	}
	if _, err := png.Decode(bytes.NewReader(png3)); err != nil {
		t.Fatalf("re-requested PNG invalid: %v", err)
	}
	if original == cli || original.dev == cli.dev {
		t.Fatal("expired client reused")
	}
	original.Disconnect()
	svc.handleEvent(original, &events.LoggedOut{})
	if original.prePairCallback(types.NewJID("31612345678", types.DefaultUserServer), "", "") {
		t.Fatal("late scan on an expired QR accepted")
	}
	if !cli.IsConnected() || svc.Status().State != StatePairing {
		t.Fatal("previous client's disconnect affected the replacement")
	}
	if cli.connectCount != 1 || cli.qrChanCount != 1 || original.connectCount != 1 || original.qrChanCount != 1 {
		t.Fatal("expected a single connection and QR channel per client")
	}
}

func TestServicePrePairRejectsMismatchAndNeverUnlinksExisting(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, dbPath := openTestStoreAndDBPath(t, dbKey)

	var cli *fakeWAClient
	var latestQR chan whatsmeow.QRChannelItem
	var qrMu sync.Mutex

	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onQRChan = func(_ context.Context, _ *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
				ch := make(chan whatsmeow.QRChannelItem, 8)
				qrMu.Lock()
				latestQR = ch
				qrMu.Unlock()
				ch <- whatsmeow.QRChannelItem{
					Event:   whatsmeow.QRChannelEventCode,
					Code:    "https://wa.me/settings/linked_devices#qr-test",
					Timeout: 60 * time.Second,
				}
				return ch, nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}

	if _, err := svc.GetQRPNG(ctx); err != nil {
		t.Fatalf("GetQRPNG: %v", err)
	}

	// Wrong phone number scanned -> PrePairCallback MUST reject before saving to SQLite.
	qrMu.Lock()
	ch := latestQR
	qrMu.Unlock()
	wrongJID := types.JID{User: "31699999999", Device: 3, Server: types.DefaultUserServer}
	if err := cli.simulatePairScan(ctx, wrongJID, ch); !errors.Is(err, whatsmeow.ErrPairRejectedLocally) {
		t.Fatalf("expected ErrPairRejectedLocally, got %v", err)
	}
	waitForState(t, svc, StateAccountMismatch, 2*time.Second)
	if svc.Status().Paired {
		t.Fatal("rejected scan must not mark service paired")
	}
	if devs, err := st.GetAllDevices(ctx); err != nil || len(devs) != 0 {
		t.Fatalf("rejected scan must not persist device in DB: len=%d err=%v", len(devs), err)
	}

	// Because DB is still unpaired, operator can re-request QR and pair the expected account.
	if _, err := svc.GetQRPNG(ctx); err != nil {
		t.Fatalf("second GetQRPNG after rejected scan failed: %v", err)
	}
	qrMu.Lock()
	ch = latestQR
	qrMu.Unlock()
	goodJID := types.JID{User: "31612345678", Device: 12, Server: types.DefaultUserServer}
	if err := cli.simulatePairScan(ctx, goodJID, ch); err != nil {
		t.Fatalf("expected matching account scan to succeed: %v", err)
	}
	waitForState(t, svc, StateConnecting, 2*time.Second)
	cli.emit(&events.Connected{})
	waitForState(t, svc, StateReady, 2*time.Second)

	// Once paired, qr MUST refuse and NEVER unlink the existing account.
	if _, err := svc.GetQRPNG(ctx); err == nil || err.Error() != string(ErrCodeAlreadyPaired) {
		t.Fatalf("expected already_paired when paired, got %v", err)
	}
	if devs, err := st.GetAllDevices(ctx); err != nil || len(devs) != 1 || devs[0].GetJID() != goodJID {
		t.Fatalf("paired session altered after refused qr: len=%d err=%v", len(devs), err)
	}
	if err := svc.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// Now verify existing mismatched DB device at startup is never connected and never unlinked.
	_, _, _, otherCfg := testSecretFixture(t, "31600000001") // expects a different account!
	st2, err := openSessionStore(ctx, dbPath, dbKey)
	if err != nil {
		t.Fatalf("reopen DB: %v", err)
	}
	connectAttempted := false
	svc2, err := newService(ctx, serviceOptions{
		store:    st2,
		identity: otherCfg.identity,
		newClient: func(dev *store.Device) waClient {
			c := newFakeWAClient(dev)
			c.onConnect = func(_ context.Context, _ *fakeWAClient, _ int) error {
				connectAttempted = true
				return nil
			}
			return c
		},
	})
	if err != nil {
		t.Fatalf("newService mismatched DB: %v", err)
	}
	defer svc2.Close()

	stResp := svc2.Status()
	if stResp.State != StateAccountMismatch || !stResp.Paired {
		t.Fatalf("mismatched DB status = %+v, want account_mismatch paired=true", stResp)
	}
	if connectAttempted {
		t.Fatal("mismatched DB session must never connect")
	}
	if _, err := svc2.GetQRPNG(ctx); err == nil || err.Error() != string(ErrCodeAccountMismatch) {
		t.Fatalf("expected account_mismatch for qr on mismatched DB, got %v", err)
	}
	if _, err := svc2.SendTest(ctx, "+31600000001", time.Second); err == nil || err.Error() != string(ErrCodeAccountMismatch) {
		t.Fatalf("expected account_mismatch for send-test on mismatched DB, got %v", err)
	}
	if devs, err := st2.GetAllDevices(ctx); err != nil || len(devs) != 1 {
		t.Fatalf("mismatched DB device was unexpectedly deleted: len=%d err=%v", len(devs), err)
	}
}

func TestServiceOfflineStartupReconnectAndRestart(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, dbPath := openTestStoreAndDBPath(t, dbKey)
	saveSyntheticDevice(t, st, types.JID{User: "31612345678", Device: 2, Server: types.DefaultUserServer})
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}

	stReopened, err := openSessionStore(ctx, dbPath, dbKey)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}

	var cli *fakeWAClient
	svc, err := newService(ctx, serviceOptions{
		store:             stReopened,
		identity:          cfg.identity,
		reconnectMinDelay: 15 * time.Millisecond,
		reconnectMaxDelay: 50 * time.Millisecond,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onConnect = func(_ context.Context, c *fakeWAClient, attempt int) error {
				if attempt <= 2 {
					return errors.New("network unreachable")
				}
				go func() {
					time.Sleep(10 * time.Millisecond)
					c.emit(&events.Connected{})
				}()
				return nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService offline: %v", err)
	}

	// Startup must not block and must eventually recover from offline failures to ready.
	waitForState(t, svc, StateReady, 2*time.Second)

	// Simulate drop and automatic reconnect.
	cli.emit(&events.Disconnected{})
	waitForState(t, svc, StateReady, 2*time.Second)

	// Incoming user messages increment received_count; own/protocol messages do not.
	cli.emit(&events.Message{
		Info:    types.MessageInfo{MessageSource: types.MessageSource{IsFromMe: false}},
		Message: &waE2E.Message{Conversation: proto.String("hello")},
	})
	cli.emit(&events.Message{
		Info:    types.MessageInfo{MessageSource: types.MessageSource{IsFromMe: true}},
		Message: &waE2E.Message{Conversation: proto.String("echo")},
	})
	cli.emit(&events.Message{
		Info:    types.MessageInfo{MessageSource: types.MessageSource{IsFromMe: false}},
		Message: &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{}},
	})
	if got := svc.Status().ReceivedCount; got != 1 {
		t.Fatalf("ReceivedCount = %d, want 1", got)
	}

	// Graceful shutdown must finish cleanly.
	if err := svc.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

func TestServiceLoggedOutAllowsCleanRePair(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)
	saveSyntheticDevice(t, st, types.JID{User: "31612345678", Device: 4, Server: types.DefaultUserServer})

	var created []*fakeWAClient
	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			c := newFakeWAClient(dev)
			if dev.ID != nil {
				c.onConnect = func(_ context.Context, fc *fakeWAClient, _ int) error {
					go fc.emit(&events.Connected{})
					return nil
				}
			} else {
				c.onQRChan = func(_ context.Context, _ *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
					ch := make(chan whatsmeow.QRChannelItem, 4)
					ch <- whatsmeow.QRChannelItem{
						Event:   whatsmeow.QRChannelEventCode,
						Code:    "https://wa.me/settings/linked_devices#re-pair-after-logout",
						Timeout: 60 * time.Second,
					}
					return ch, nil
				}
			}
			created = append(created, c)
			return c
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	waitForState(t, svc, StateReady, 2*time.Second)

	// The LoggedOut event can arrive before store deletion commits.
	created[0].emit(&events.LoggedOut{Reason: events.ConnectFailureLoggedOut})
	if _, err := svc.GetQRPNG(ctx); err == nil || svc.Status().Paired {
		t.Fatal("pending device deletion must refuse without restoring paired state")
	}
	if err := created[0].dev.Delete(ctx); err != nil {
		t.Fatalf("dev.Delete: %v", err)
	}
	created[0].emit(&events.LoggedOut{Reason: events.ConnectFailureLoggedOut})
	waitForState(t, svc, StateLoggedOut, 2*time.Second)
	if svc.Status().Paired {
		t.Fatal("expected paired=false after LoggedOut")
	}

	// SendTest refused while logged_out.
	if _, err := svc.SendTest(ctx, "+31600000001", time.Second); err == nil || err.Error() != string(ErrCodeNotReady) {
		t.Fatalf("expected not_ready while logged_out, got %v", err)
	}

	// QR cleanly creates a new unpaired client since DB has 0 devices.
	pngBytes, err := svc.GetQRPNG(ctx)
	if err != nil {
		t.Fatalf("GetQRPNG after LoggedOut: %v", err)
	}
	if _, err := png.Decode(bytes.NewReader(pngBytes)); err != nil {
		t.Fatalf("invalid PNG: %v", err)
	}
	if len(created) != 2 {
		t.Fatalf("expected fresh client created after logout, got %d", len(created))
	}
}

func TestServiceSendTestReceiptMatchingAndAntiDuplicate(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, dbPath := openTestStoreAndDBPath(t, dbKey)
	saveSyntheticDevice(t, st, types.JID{User: "31612345678", Device: 5, Server: types.DefaultUserServer})

	var cli *fakeWAClient
	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onConnect = func(_ context.Context, fc *fakeWAClient, _ int) error {
				go fc.emit(&events.Connected{})
				return nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	waitForState(t, svc, StateReady, 2*time.Second)

	// 1. Definite pre-send error (not on WhatsApp) must NOT poison future sends.
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, _ types.JID, _ types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{}, whatsmeow.ErrRecipientNotOnWhatsApp
	}
	cli.mu.Unlock()
	if _, err := svc.SendTest(ctx, "+31600000001", time.Second); err == nil || err.Error() != string(ErrCodeRecipientNotFound) {
		t.Fatalf("expected recipient_not_on_whatsapp, got %v", err)
	}
	if svc.Status().LastTestSend != TestSendNone {
		t.Fatalf("pre-send error poisoned last_test_send = %q", svc.Status().LastTestSend)
	}

	// 2. Fast LID delivery receipt arriving BEFORE SendTextMessage returns must match!
	lidJID := types.NewJID("777666555444", types.HiddenUserServer)
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, fc *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
		if to != types.NewJID("31600000001", types.DefaultUserServer) {
			t.Errorf("unexpected target JID: %v", to)
		}
		if text != testMessageText {
			t.Errorf("unexpected text: %q", text)
		}
		// Emit fast receipt BEFORE returning resp.Chat = lidJID!
		fc.emit(&events.Receipt{
			MessageSource: types.MessageSource{Chat: lidJID, Sender: lidJID},
			MessageIDs:    []types.MessageID{id},
			Type:          types.ReceiptTypeDelivered,
		})
		return whatsmeow.SendResponse{ID: id, Chat: lidJID}, nil
	}
	cli.mu.Unlock()

	res, err := svc.SendTest(ctx, "+31600000001", time.Second)
	if err != nil {
		t.Fatalf("SendTest 1 failed: %v", err)
	}
	if res.Status != "delivered" || res.Receipt != "delivered" {
		t.Fatalf("SendTest 1 res = %+v, want delivered", res)
	}

	// Duplicate send to same recipient MUST be blocked by default!
	dupRes, err := svc.SendTest(ctx, "+31600000001", time.Second)
	if err == nil || err.Error() != string(ErrCodeDuplicateBlocked) || dupRes.PriorStatus != TestSendDelivered {
		t.Fatalf("expected duplicate_blocked(delivered), got res=%+v err=%v", dupRes, err)
	}

	// 3. Spoofed receipts must be ignored; wait times out -> "sent", then late read receipt upgrades DB!
	var sentID types.MessageID
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, fc *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		sentID = id
		go func() {
			time.Sleep(15 * time.Millisecond)
			// Group receipt -> ignore
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: to, IsGroup: true},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeDelivered,
			})
			// Own-device sender receipt -> ignore
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: types.NewJID("31612345678", types.DefaultUserServer), IsFromMe: true},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeSender,
			})
			// Retry receipt -> ignore
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: to},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeRetry,
			})
			// Wrong peer -> ignore
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: types.NewJID("31688888888", types.DefaultUserServer), Sender: types.NewJID("31688888888", types.DefaultUserServer)},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeDelivered,
			})
			// A mismatched sender or an unrelated alternate address must not count.
			foreign := types.NewJID("31688888888", types.DefaultUserServer)
			for _, source := range []types.MessageSource{
				{Chat: to, Sender: foreign},
				{Chat: foreign, Sender: foreign, SenderAlt: to, RecipientAlt: to},
			} {
				fc.emit(&events.Receipt{MessageSource: source, MessageIDs: []types.MessageID{id}, Type: types.ReceiptTypeDelivered})
			}
			// Wrong message ID -> ignore
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: to},
				MessageIDs:    []types.MessageID{"3EB0WRONGID"},
				Type:          types.ReceiptTypeRead,
			})
		}()
		return whatsmeow.SendResponse{ID: id, Chat: to}, nil
	}
	cli.mu.Unlock()

	res2, err := svc.SendTest(ctx, "+31600000002", 120*time.Millisecond)
	if err != nil {
		t.Fatalf("SendTest 2 failed: %v", err)
	}
	if res2.Status != "sent" || res2.Receipt != "none" {
		t.Fatalf("expected sent/none after spoofed receipts, got %+v", res2)
	}

	// A late receipt from the earlier test must not replace the last result.
	cli.emit(&events.Receipt{
		MessageSource: types.MessageSource{Chat: lidJID, Sender: lidJID},
		MessageIDs:    []types.MessageID{cli.sent[1].id},
		Type:          types.ReceiptTypeRead,
	})
	if svc.Status().LastTestSend != TestSendSent {
		t.Fatal("receipt from older test replaced latest status")
	}
	// Late valid read receipt upgrades DB and Status().LastTestSend!
	cli.emit(&events.Receipt{
		MessageSource: types.MessageSource{
			Chat:   types.NewJID("31600000002", types.DefaultUserServer),
			Sender: types.NewJID("31600000002", types.DefaultUserServer),
		},
		MessageIDs: []types.MessageID{sentID},
		Type:       types.ReceiptTypeRead,
	})
	if got := svc.Status().LastTestSend; got != TestSendRead {
		t.Fatalf("late read receipt did not upgrade last_test_send: got %q, want read", got)
	}

	// 4. Uncertain wire failure: exactly ONE application send, NO blind retries,
	//    persists uncertain and blocks duplicates EVEN across DB close/reopen!
	cli.mu.Lock()
	beforeCount := cli.sendCount
	cli.onSend = func(_ context.Context, _ *fakeWAClient, _ types.JID, _ types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{}, errors.New("iq timed out while waiting for server ack")
	}
	cli.mu.Unlock()

	uncRes, err := svc.SendTest(ctx, "+31600000003", time.Second)
	if err == nil || err.Error() != string(ErrCodeSendUncertain) || uncRes.Status != "uncertain" {
		t.Fatalf("expected uncertain error, got res=%+v err=%v", uncRes, err)
	}
	cli.mu.Lock()
	if cli.sendCount != beforeCount+1 {
		t.Fatalf("blind retry detected: sendCount=%d, want %d", cli.sendCount, beforeCount+1)
	}
	cli.mu.Unlock()

	// Concurrent in-flight blocking + client disconnect mid-send test.
	blockSend := make(chan struct{})
	inSend := make(chan struct{})
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		close(inSend)
		<-blockSend
		return whatsmeow.SendResponse{ID: id, Chat: to}, nil
	}
	cli.mu.Unlock()

	reqCtx, reqCancel := context.WithCancel(ctx)
	firstDone := make(chan error, 1)
	go func() {
		_, e := svc.SendTest(reqCtx, "+31600000004", time.Second)
		firstDone <- e
	}()
	<-inSend

	// Second concurrent send-test (even to a different number!) is blocked while in_flight.
	concRes, concErr := svc.SendTest(ctx, "+31600000005", time.Second)
	if concErr == nil || concErr.Error() != string(ErrCodeDuplicateBlocked) || concRes.PriorStatus != TestSendInFlight {
		t.Fatalf("expected duplicate_blocked(in_flight), got res=%+v err=%v", concRes, concErr)
	}

	// Cancel caller context mid-send (simulating CLI timeout/disconnect), then let server send finish.
	reqCancel()
	if err := <-firstDone; err == nil || err.Error() != string(ErrCodeSendUncertain) {
		t.Fatalf("expected uncertain on caller cancel, got %v", err)
	}
	close(blockSend)
	// Wait until detached send finishes and clears in_flight -> persists "sent".
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if svc.Status().LastTestSend == TestSendSent {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if svc.Status().LastTestSend != TestSendSent {
		t.Fatalf("detached send did not finish to sent; last_test_send=%q", svc.Status().LastTestSend)
	}
	// Retrying +31600000004 after CLI disconnect is BLOCKED (no duplicate sent!).
	afterDiscRes, afterDiscErr := svc.SendTest(ctx, "+31600000004", time.Second)
	if afterDiscErr == nil || afterDiscErr.Error() != string(ErrCodeDuplicateBlocked) || afterDiscRes.PriorStatus != TestSendSent {
		t.Fatalf("expected duplicate_blocked(sent) after disconnect, got res=%+v err=%v", afterDiscRes, afterDiscErr)
	}

	if err := svc.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// Reopen DB & restart service: +31600000003 is STILL blocked as uncertain!
	st2, err := openSessionStore(ctx, dbPath, dbKey)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	var cli2 *fakeWAClient
	svc2, err := newService(ctx, serviceOptions{
		store:    st2,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			cli2 = newFakeWAClient(dev)
			cli2.onConnect = func(_ context.Context, fc *fakeWAClient, _ int) error {
				go fc.emit(&events.Connected{})
				return nil
			}
			return cli2
		},
	})
	if err != nil {
		t.Fatalf("newService 2: %v", err)
	}
	defer svc2.Close()
	waitForState(t, svc2, StateReady, 2*time.Second)

	reopenRes, reopenErr := svc2.SendTest(ctx, "+31600000003", time.Second)
	if reopenErr == nil || reopenErr.Error() != string(ErrCodeDuplicateBlocked) || reopenRes.PriorStatus != TestSendUncertain {
		t.Fatalf("expected persistent duplicate_blocked(uncertain) after restart, got res=%+v err=%v", reopenRes, reopenErr)
	}
	cli2.mu.Lock()
	if cli2.sendCount != 0 {
		t.Fatalf("expected 0 sends on restarted client, got %d", cli2.sendCount)
	}
	cli2.mu.Unlock()
}

func TestServiceQROfflineConcurrentAndSelfChatAndLateUncertainReceipt(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)

	var cli *fakeWAClient
	var qrAttempt, dialAttempt atomic.Int32
	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onConnect = func(_ context.Context, _ *fakeWAClient, attempt int) error {
				if dialAttempt.Add(1) == 1 {
					return errors.New("offline dial failed")
				}
				return nil
			}
			cli.onQRChan = func(_ context.Context, _ *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
				n := qrAttempt.Add(1)
				ch := make(chan whatsmeow.QRChannelItem, 4)
				if n >= 2 {
					go func() {
						time.Sleep(25 * time.Millisecond)
						ch <- whatsmeow.QRChannelItem{
							Event:   whatsmeow.QRChannelEventCode,
							Code:    "https://wa.me/settings/linked_devices#concurrent-qr-code",
							Timeout: 60 * time.Second,
						}
					}()
				}
				return ch, nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	// Offline QR fails cleanly and returns state to unpaired.
	if _, err := svc.GetQRPNG(ctx); err == nil || err.Error() != string(ErrCodeQRUnavailable) {
		t.Fatalf("expected qr_unavailable while offline, got %v", err)
	}
	if svc.Status().State != StateUnpaired {
		t.Fatalf("state after offline qr = %q, want unpaired", svc.Status().State)
	}

	// Concurrent QR calls share one pairing session and both receive valid PNGs.
	var wg sync.WaitGroup
	errs := make([]error, 2)
	pngs := make([][]byte, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			pngs[idx], errs[idx] = svc.GetQRPNG(ctx)
		}(i)
	}
	wg.Wait()
	for i := 0; i < 2; i++ {
		if errs[i] != nil {
			t.Fatalf("concurrent qr[%d] failed: %v", i, errs[i])
		}
		if _, err := png.Decode(bytes.NewReader(pngs[i])); err != nil {
			t.Fatalf("concurrent qr[%d] invalid PNG: %v", i, err)
		}
	}
	if !bytes.Equal(pngs[0], pngs[1]) {
		t.Fatal("concurrent qr callers got different PNGs")
	}
	cli.mu.Lock()
	if dialAttempt.Load() != 2 || cli.connectCount != 1 || qrAttempt.Load() != 2 {
		t.Fatalf("connectCount = %d, want 2 total (1 failed offline + 1 shared online)", dialAttempt.Load())
	}
	cli.mu.Unlock()

	// Pair matching account and test self-chat read-self receipt + late receipt after uncertain send.
	goodJID := types.JID{User: "31612345678", Device: 1, Server: types.DefaultUserServer}
	if err := cli.simulatePairScan(ctx, goodJID, nil); err != nil {
		t.Fatalf("simulatePairScan: %v", err)
	}
	cli.emit(&events.Connected{})
	waitForState(t, svc, StateReady, 2*time.Second)

	// Self-chat accepts ReceiptTypeReadSelf.
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, fc *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		go func() {
			time.Sleep(10 * time.Millisecond)
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: to, IsFromMe: true},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeReadSelf,
			})
		}()
		return whatsmeow.SendResponse{ID: id, Chat: to}, nil
	}
	cli.mu.Unlock()

	selfRes, err := svc.SendTest(ctx, "+31612345678", time.Second)
	if err != nil || selfRes.Status != "read" || selfRes.Receipt != "read" {
		t.Fatalf("self-chat SendTest = (%+v, %v), want read", selfRes, err)
	}

	// Uncertain send where a late LID receipt arrives afterwards upgrades uncertain -> delivered!
	var uncID types.MessageID
	lateLID := types.NewJID("555444333222", types.HiddenUserServer)
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, _ types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		uncID = id
		return whatsmeow.SendResponse{ID: id, Chat: lateLID}, errors.New("ack timeout")
	}
	cli.mu.Unlock()

	if _, err := svc.SendTest(ctx, "+31600000011", time.Second); err == nil || err.Error() != string(ErrCodeSendUncertain) {
		t.Fatalf("expected uncertain, got %v", err)
	}
	if svc.Status().LastTestSend != TestSendUncertain {
		t.Fatalf("last_test_send = %q, want uncertain", svc.Status().LastTestSend)
	}
	cli.emit(&events.Receipt{
		MessageSource: types.MessageSource{Chat: lateLID, Sender: lateLID},
		MessageIDs:    []types.MessageID{uncID},
		Type:          types.ReceiptTypeDelivered,
	})
	if svc.Status().LastTestSend != TestSendDelivered {
		t.Fatalf("late LID receipt did not upgrade uncertain -> delivered; got %q", svc.Status().LastTestSend)
	}

	// Status() defense-in-depth: if underlying device JID ever mismatches while ready,
	// Status() must immediately flip to account_mismatch and never report ready.
	wrong := types.JID{User: "31699999998", Device: 1, Server: types.DefaultUserServer}
	cli.mu.Lock()
	cli.dev.ID = &wrong
	cli.mu.Unlock()
	if stResp := svc.Status(); stResp.State != StateAccountMismatch {
		t.Fatalf("Status() failed to catch runtime JID mismatch: got %+v", stResp)
	}
}

// Whatsmeow passes ConnectContext's context to the live websocket and the
// post-pair reconnect. Completing a dial or a QR request must not cancel it.
func TestConnectionOutlivesDialAndPairing(t *testing.T) {
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)
	svc, err := newService(context.Background(), serviceOptions{
		store: st, identity: cfg.identity, connectTimeout: 40 * time.Millisecond,
		newClient: func(dev *store.Device) waClient { return newFakeWAClient(dev) },
	})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	cli := svc.client.(*fakeWAClient)
	ch := make(chan whatsmeow.QRChannelItem, 2)
	cli.onQRChan = func(context.Context, *fakeWAClient, int) (<-chan whatsmeow.QRChannelItem, error) {
		return ch, nil
	}
	var conn context.Context
	cli.onConnect = func(ctx context.Context, _ *fakeWAClient, _ int) error {
		conn = ctx
		ch <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventCode, Code: "offline"}
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	_, err = svc.GetQRPNG(ctx)
	cancel()
	if err != nil {
		t.Fatal(err)
	}
	if conn.Err() != nil {
		t.Fatal("connection cancelled as soon as QR was requested")
	}
	jid := types.JID{User: "31612345678", Device: 2, Server: types.DefaultUserServer}
	if err = cli.simulatePairScan(context.Background(), jid, ch); err != nil {
		t.Fatal(err)
	}
	select {
	case <-conn.Done():
		t.Fatal("connection cancelled while paired")
	case <-time.After(100 * time.Millisecond):
	}
	if err = svc.Close(); err != nil {
		t.Fatal(err)
	}
	if conn.Err() == nil {
		t.Fatal("connection still active on shutdown")
	}
}

func TestStalledDialIsCancelled(t *testing.T) {
	s := &service{lifeCtx: context.Background(), connectTimeout: 25 * time.Millisecond}
	cli := newFakeWAClient(nil)
	cli.onConnect = func(ctx context.Context, _ *fakeWAClient, _ int) error {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(2 * time.Second):
			t.Fatal("dial was never cancelled")
			return nil
		}
	}
	if err := s.connect(cli, nil); !errors.Is(err, context.Canceled) {
		t.Fatalf("unexpected dial result %v", err)
	}
}

type blockedSocket struct {
	*fakeWAClient
	checking, resume chan struct{}
	once             sync.Once
}

func (c *blockedSocket) IsConnected() bool {
	c.once.Do(func() { close(c.checking) })
	<-c.resume
	return c.fakeWAClient.IsConnected()
}

func TestReconnectNeverHoldsServiceLockDuringSocketCheck(t *testing.T) {
	key, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, key)
	saveSyntheticDevice(t, st, types.JID{User: "31612345678", Device: 1, Server: types.DefaultUserServer})
	blocked := &blockedSocket{checking: make(chan struct{}), resume: make(chan struct{})}
	svc, err := newService(context.Background(), serviceOptions{
		store: st, identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			blocked.fakeWAClient = newFakeWAClient(dev)
			return blocked
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	defer close(blocked.resume)
	select {
	case <-blocked.checking:
	case <-time.After(2 * time.Second):
		t.Fatal("no reconnect attempted")
	}
	state := make(chan ServiceState, 1)
	go func() { state <- svc.Status().State }()
	select {
	case got := <-state:
		if got != StateConnecting {
			t.Fatalf("expected connecting, got %s", got)
		}
	case <-time.After(time.Second):
		t.Fatal("status blocked by network check")
	}
}

func TestStalledQRExpiresAndCanStartFresh(t *testing.T) {
	key, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, key)
	var clients []*fakeWAClient
	svc, err := newService(context.Background(), serviceOptions{
		store: st, identity: cfg.identity, qrInitialTimeout: 80 * time.Millisecond, qrSessionTimeout: 500 * time.Millisecond,
		newClient: func(dev *store.Device) waClient {
			c := newFakeWAClient(dev)
			if len(clients) > 0 {
				c.onQRChan = func(context.Context, *fakeWAClient, int) (<-chan whatsmeow.QRChannelItem, error) {
					ch := make(chan whatsmeow.QRChannelItem, 1)
					ch <- whatsmeow.QRChannelItem{Event: whatsmeow.QRChannelEventCode, Code: "retry"}
					return ch, nil
				}
			}
			clients = append(clients, c)
			return c
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if _, err := svc.GetQRPNG(ctx); err == nil || ctx.Err() != nil || svc.Status().State != StateUnpaired {
		t.Fatal("missing initial code did not end the session")
	}
	if _, err := svc.GetQRPNG(ctx); err != nil {
		t.Fatal(err)
	}
	waitForState(t, svc, StateUnpaired, 2*time.Second)
	if _, err := svc.GetQRPNG(ctx); err != nil || len(clients) != 3 {
		t.Fatal("failed to obtain a new QR after expiry")
	}
}

func newRecoveryClient(t *testing.T, minDelay time.Duration) (*service, *fakeWAClient, <-chan time.Time) {
	t.Helper()
	key, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, key)
	saveSyntheticDevice(t, st, types.JID{User: "31612345678", Device: 1, Server: types.DefaultUserServer})
	dials := make(chan time.Time, 16)
	var cli *fakeWAClient
	svc, err := newService(context.Background(), serviceOptions{
		store: st, identity: cfg.identity, reconnectMinDelay: minDelay, reconnectMaxDelay: 4 * minDelay,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onConnect = func(_ context.Context, c *fakeWAClient, _ int) error {
				dials <- time.Now()
				c.emit(&events.Connected{})
				return nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = svc.Close() })
	waitForState(t, svc, StateReady, 2*time.Second)
	<-dials
	return svc, cli, dials
}

func TestShortLivedConnectionsRetainBackoff(t *testing.T) {
	svc, cli, dials := newRecoveryClient(t, 40*time.Millisecond)
	for _, minimum := range []time.Duration{40 * time.Millisecond, 80 * time.Millisecond, 160 * time.Millisecond} {
		start := time.Now()
		cli.emit(&events.Disconnected{})
		// Redundant wakeups must not bypass the delay.
		svc.wakeReconnect()
		select {
		case dial := <-dials:
			if dial.Sub(start) < minimum {
				t.Fatalf("redialed in %s, expected at least %s", dial.Sub(start), minimum)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("no reconnection")
		}
		waitForState(t, svc, StateReady, time.Second)
	}
}

func TestStaleKeepaliveClosesSocketAndRecovers(t *testing.T) {
	svc, cli, dials := newRecoveryClient(t, 40*time.Millisecond)
	cli.emit(&events.KeepAliveTimeout{LastSuccess: time.Now()})
	if svc.Status().State != StateReady {
		t.Fatal("temporary missed ping discarded connection")
	}
	cli.emit(&events.KeepAliveTimeout{LastSuccess: time.Now().Add(-whatsmeow.KeepAliveMaxFailTime - time.Second)})
	if svc.Status().State == StateReady {
		t.Fatal("stale connection reported ready")
	}
	select {
	case <-dials:
	case <-time.After(2 * time.Second):
		t.Fatal("stale socket never replaced")
	}
	waitForState(t, svc, StateReady, time.Second)
}
