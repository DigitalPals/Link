package main

import (
	"context"
	"errors"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	qrcode "github.com/skip2/go-qrcode"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

const maxTrackedReceipts = 32

// StatusResponse is the fixed, private status payload returned by status.
type StatusResponse struct {
	State         ServiceState  `json:"state"`
	Paired        bool          `json:"paired"`
	ReceivedCount uint64        `json:"received_count"`
	LastTestSend  TestSendState `json:"last_test_send"`
}

// SendTestRequest is the control-socket request body for send-test.
type SendTestRequest struct {
	Recipient string `json:"recipient"`
	WaitMS    int64  `json:"wait_ms,omitempty"`
}

// SendTestResponse is the fixed, non-leaky response payload for send-test.
type SendTestResponse struct {
	Status      string        `json:"status"`
	Receipt     string        `json:"receipt,omitempty"`
	PriorStatus TestSendState `json:"prior_status,omitempty"`
}

type serviceOptions struct {
	store                 *sessionStore
	identity              accountIdentity
	newClient             func(dev *store.Device) waClient
	now                   func() time.Time
	qrMinRemaining        time.Duration
	qrInitialTimeout      time.Duration
	qrSessionTimeout      time.Duration
	sendTimeout           time.Duration
	connectTimeout        time.Duration
	reconnectMinDelay     time.Duration
	reconnectMaxDelay     time.Duration
	postPairWatchdogDelay time.Duration
	// sendAckWait and bridgeSendTimeout default to the contract's
	// WhatsAppSendAckWait and WhatsAppSendTimeout; tests shorten them.
	sendAckWait       time.Duration
	bridgeSendTimeout time.Duration
}

type receiptEventSample struct {
	chat        types.JID
	sender      types.JID
	senderAlt   types.JID
	isFromMe    bool
	isGroup     bool
	receiptType types.ReceiptType
}

type receiptTracker struct {
	msgID        types.MessageID
	targetPN     types.JID
	resolvedChat types.JID
	selfChat     bool
	recipientMAC []byte
	matchedState TestSendState
	pending      []receiptEventSample
	notifyCh     chan TestSendState
	notified     bool
}

func newReceiptTracker(msgID types.MessageID, targetPN types.JID, selfChat bool, recipientMAC []byte) *receiptTracker {
	return &receiptTracker{
		msgID:        msgID,
		targetPN:     targetPN.ToNonAD(),
		selfChat:     selfChat,
		recipientMAC: slices.Clone(recipientMAC),
		notifyCh:     make(chan TestSendState, 1),
	}
}

func (rt *receiptTracker) evaluateSample(sample receiptEventSample) (TestSendState, bool) {
	if sample.isGroup {
		return TestSendNone, false
	}
	if !rt.selfChat && sample.isFromMe {
		return TestSendNone, false
	}
	var mapped TestSendState
	switch sample.receiptType {
	case types.ReceiptTypeDelivered:
		mapped = TestSendDelivered
	case types.ReceiptTypeRead:
		mapped = TestSendRead
	case types.ReceiptTypeReadSelf:
		if !rt.selfChat {
			return TestSendNone, false
		}
		mapped = TestSendRead
	default:
		return TestSendNone, false
	}
	if !rt.matchesPeer(sample) {
		return TestSendNone, false
	}
	return mapped, true
}

func (rt *receiptTracker) matchesPeer(sample receiptEventSample) bool {
	// Direct receipts carry the sender as the chat. Never accept a different
	// chat on the strength of an alternate address or an own-device echo.
	peer := sample.chat.ToNonAD()
	if peer.IsEmpty() || peer != sample.sender.ToNonAD() {
		return false
	}
	if peer.Server == types.DefaultUserServer {
		return peer == rt.targetPN
	}
	if peer.Server != types.HiddenUserServer {
		return false
	}
	if !rt.resolvedChat.IsEmpty() && rt.resolvedChat.Server == types.HiddenUserServer {
		return peer == rt.resolvedChat
	}
	return sample.senderAlt.ToNonAD() == rt.targetPN
}

func (rt *receiptTracker) recordMatched(mapped TestSendState) bool {
	if mapped != TestSendDelivered && mapped != TestSendRead {
		return false
	}
	if rt.matchedState == TestSendRead {
		return false
	}
	if rt.matchedState == TestSendDelivered && mapped == TestSendDelivered {
		return false
	}
	rt.matchedState = mapped
	if !rt.notified {
		rt.notified = true
		rt.notifyCh <- mapped
	}
	return true
}

type service struct {
	store                 *sessionStore
	identity              accountIdentity
	newClient             func(dev *store.Device) waClient
	now                   func() time.Time
	qrMinRemaining        time.Duration
	qrInitialTimeout      time.Duration
	qrSessionTimeout      time.Duration
	sendTimeout           time.Duration
	connectTimeout        time.Duration
	reconnectMinDelay     time.Duration
	reconnectMaxDelay     time.Duration
	postPairWatchdogDelay time.Duration
	sendAckWait           time.Duration
	bridgeSendTimeout     time.Duration

	// inbox is the encrypted message store of the device API.
	inbox    *inbox
	workWake chan struct{}
	history  historySyncer
	photos   *photoFetcher
	typingCh chan typingReq
	// adminMu serialises settings, link and unlink.
	adminMu sync.Mutex

	connCancel context.CancelFunc
	lifeCtx    context.Context
	lifeCancel context.CancelFunc
	wg         sync.WaitGroup

	mu              sync.Mutex
	closed          bool
	state           ServiceState
	paired          bool
	client          waClient
	eventHandlerID  uint32
	reconnectWake   chan struct{}
	reconnectRun    bool
	readySince      time.Time
	resetSocket     bool
	qrSessionActive bool
	pairPending     bool
	qrSessionGen    uint64
	qrCancel        context.CancelFunc
	qrCode          string
	qrExpiresAt     time.Time
	qrUpdated       chan struct{}
	sendInFlight    bool
	lastTestSend    TestSendState
	lastTracker     *receiptTracker
	receiptTrackers map[types.MessageID]*receiptTracker
	receiptOrder    []types.MessageID
	// gate belongs to client: see clientGate.
	gate *clientGate
	// paused: a phone paused Link's WhatsApp; nothing connects until resumed.
	paused bool
	// unlinking: an unlink is logging this device out; nothing new is sent.
	unlinking bool
	// syncUntil: WhatsApp is still catching up after a connect.
	syncUntil time.Time

	receivedCount atomic.Uint64
}

func newService(ctx context.Context, opts serviceOptions) (*service, error) {
	if opts.store == nil {
		return nil, newAPIError(500, ErrCodeInvalidConfig)
	}
	if opts.newClient == nil {
		opts.newClient = newRealWAClient
	}
	if opts.now == nil {
		opts.now = time.Now
	}
	if opts.qrMinRemaining <= 0 {
		opts.qrMinRemaining = defaultQRMinRemaining
	}
	if opts.qrInitialTimeout <= 0 {
		opts.qrInitialTimeout = 30 * time.Second
	}
	if opts.qrSessionTimeout <= 0 {
		opts.qrSessionTimeout = 3 * time.Minute
	}
	if opts.sendTimeout <= 0 {
		opts.sendTimeout = defaultSendTimeout
	}
	if opts.connectTimeout <= 0 {
		opts.connectTimeout = defaultConnectTimeout
	}
	if opts.reconnectMinDelay <= 0 {
		opts.reconnectMinDelay = 2 * time.Second
	}
	if opts.reconnectMaxDelay <= 0 {
		opts.reconnectMaxDelay = 30 * time.Second
	}
	if opts.postPairWatchdogDelay <= 0 {
		opts.postPairWatchdogDelay = 5 * time.Second
	}
	if opts.sendAckWait <= 0 {
		opts.sendAckWait = contract.WhatsAppSendAckWait
	}
	if opts.bridgeSendTimeout <= 0 || opts.bridgeSendTimeout > contract.WhatsAppSendTimeout {
		opts.bridgeSendTimeout = contract.WhatsAppSendTimeout - 5*time.Second
	}

	devices, err := opts.store.GetAllDevices(ctx)
	if err != nil {
		return nil, err
	}
	if len(devices) > 1 {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	lastSend, err := opts.store.LastTestSend(ctx)
	if err != nil {
		return nil, err
	}
	ib, err := openInbox(ctx, opts.store.db, inboxKey(opts.identity), opts.now)
	if err != nil {
		return nil, err
	}
	paused, _ := ib.settings()

	lifeCtx, lifeCancel := context.WithCancel(context.Background())
	s := &service{
		store:                 opts.store,
		identity:              opts.identity,
		newClient:             opts.newClient,
		now:                   opts.now,
		qrMinRemaining:        opts.qrMinRemaining,
		qrInitialTimeout:      opts.qrInitialTimeout,
		qrSessionTimeout:      opts.qrSessionTimeout,
		sendTimeout:           opts.sendTimeout,
		connectTimeout:        opts.connectTimeout,
		reconnectMinDelay:     opts.reconnectMinDelay,
		reconnectMaxDelay:     opts.reconnectMaxDelay,
		postPairWatchdogDelay: opts.postPairWatchdogDelay,
		sendAckWait:           opts.sendAckWait,
		bridgeSendTimeout:     opts.bridgeSendTimeout,
		inbox:                 ib,
		workWake:              make(chan struct{}, 1),
		history:               newHistorySyncer(),
		photos:                newPhotoFetcher(),
		typingCh:              make(chan typingReq, typingQueue),
		lifeCtx:               lifeCtx,
		lifeCancel:            lifeCancel,
		reconnectWake:         make(chan struct{}, 1),
		qrUpdated:             make(chan struct{}),
		lastTestSend:          lastSend,
		receiptTrackers:       make(map[types.MessageID]*receiptTracker),
	}

	if err := s.initLink(ctx, devices, paused); err != nil {
		s.lifeCancel()
		return nil, err
	}
	// The workers read the fields set above: they start last.
	s.startWorkers()
	return s, nil
}

// initLink attaches the stored device, if any. It runs before any
// goroutine of the service but the reconnect loop it may start last.
func (s *service) initLink(ctx context.Context, devices []*store.Device, paused bool) error {
	if len(devices) == 0 {
		s.attachClientLocked(s.store.NewDevice())
		s.state = StateUnpaired
		s.paired = false
		return nil
	}

	dev := devices[0]
	s.paired = true
	if !s.identity.MatchesJID(dev.GetJID()) {
		// Never connect and never unlink an existing mismatched account.
		s.state = StateAccountMismatch
		return nil
	}

	// The store belongs to this linked device; a different one purges it.
	if _, err := s.inbox.adoptAccount(ctx, dev.GetJID().String()); err != nil {
		return err
	}
	s.attachClientLocked(dev)
	if paused {
		s.paused = true
		s.state = StateDisconnected
		return nil
	}
	s.state = StateConnecting
	s.ensureReconnectLoopLocked()
	s.wakeReconnect()
	return nil
}

func (s *service) startWorkers() {
	s.wg.Add(3)
	go s.historyLoop()
	go s.workerLoop()
	go s.typingLoop()
}

func (s *service) attachClientLocked(dev *store.Device) {
	if s.client != nil && s.eventHandlerID != 0 {
		// An in-progress callback may be waiting for s.mu while holding
		// Whatsmeow's handler lock. Never wait for that lock here.
		go s.client.RemoveEventHandler(s.eventHandlerID)
		s.eventHandlerID = 0
	}
	cli := s.newClient(dev)
	cli.SetPrePairCallback(func(jid types.JID, _, _ string) bool {
		return s.prePairCallback(cli, jid)
	})
	s.client = cli
	s.gate = newClientGate()
	s.eventHandlerID = cli.AddEventHandler(func(event any) { s.handleEvent(cli, event) })
}

func (s *service) notifyLocked() {
	close(s.qrUpdated)
	s.qrUpdated = make(chan struct{})
	if s.inbox != nil {
		s.inbox.bump()
	}
}

func (s *service) ensureReconnectLoopLocked() {
	if s.reconnectRun || s.closed {
		return
	}
	s.reconnectRun = true
	s.wg.Add(1)
	go s.reconnectLoop()
}

func (s *service) wakeReconnect() {
	select {
	case s.reconnectWake <- struct{}{}:
	default:
	}
}

// stopping ends long polls, waits and background work ahead of Close.
func (s *service) stopping() { s.lifeCancel() }

func (s *service) Close() error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	s.closed = true
	s.qrCode = ""
	s.qrExpiresAt = time.Time{}
	s.qrSessionActive = false
	qrCancel := s.qrCancel
	s.qrCancel = nil
	cli := s.client
	handlerID := s.eventHandlerID
	s.eventHandlerID = 0
	s.notifyLocked()
	s.mu.Unlock()

	if qrCancel != nil {
		qrCancel()
	}
	s.lifeCancel()
	if cli != nil {
		if handlerID != 0 {
			cli.RemoveEventHandler(handlerID)
		}
		cli.Disconnect()
	}
	s.wg.Wait()
	return s.store.Close()
}

// IsConnected can wait behind a dial or a disconnect that is waiting for
// our event handlers. Never hold the service mutex across that socket lock.
// The caller holds s.mu on entry and return. Discard stale observations.
func (s *service) connectedLocked() (connected, current bool) {
	cli, state := s.client, s.state
	if cli == nil || s.closed {
		return false, false
	}
	s.mu.Unlock()
	connected = cli.IsConnected()
	s.mu.Lock()
	return connected, !s.closed && s.client == cli && s.state == state
}

func (s *service) Status() StatusResponse {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.state == StateReady {
		if connected, current := s.connectedLocked(); current {
			jid := s.client.GetJID()
			if !jid.IsEmpty() && !s.identity.MatchesJID(jid) {
				s.state = StateAccountMismatch
				go s.client.Disconnect()
			} else if !connected || !s.client.IsLoggedIn() || s.client.IsStoreDeleted() || jid.IsEmpty() {
				s.state = StateDisconnected
				s.ensureReconnectLoopLocked()
				s.wakeReconnect()
			}
		}
	}
	return StatusResponse{
		State: s.state, Paired: s.paired, ReceivedCount: s.receivedCount.Load(),
		LastTestSend: s.lastTestSend,
	}
}

func (s *service) prePairCallback(source waClient, jid types.JID) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed || s.client != source || !s.qrSessionActive || s.paired || s.pairPending {
		return false
	}
	s.qrCode = ""
	s.qrExpiresAt = time.Time{}
	s.pairPending = s.identity.MatchesJID(jid)
	if !s.pairPending {
		s.state = StateAccountMismatch
	}
	s.notifyLocked()
	return s.pairPending
}

// Lifecycle callbacks take the inbox lock before checking the client. A
// replacement cannot start a new history between that check and the last
// write. Never wait for the inbox with s.mu held, or take adminMu from a
// callback (the caller may be waiting for Whatsmeow to disconnect).
// On success the caller holds both locks and releases s.mu before any I/O.
func (s *service) lockLinkEvent(source waClient) bool {
	s.inbox.mu.Lock()
	s.mu.Lock()
	if s.closed || source != s.client || s.unlinking || s.state == StateLoggedOut {
		s.mu.Unlock()
		s.inbox.mu.Unlock()
		return false
	}
	return true
}

// An expired QR client's last callbacks must not affect its successor.
func (s *service) lockCurrent(source waClient) bool {
	s.mu.Lock()
	if s.closed || source != s.client {
		s.mu.Unlock()
		return false
	}
	return true
}

func (s *service) handleEvent(source waClient, rawEvt any) {
	// Whatsmeow changes the device identity just before these events, in the
	// goroutine that dispatches them: take the client's snapshot here.
	switch rawEvt.(type) {
	case *events.PairSuccess, *events.Connected:
		refreshClientIdentity(source)
	case *events.LoggedOut:
		markClientDeleted(source)
	}
	switch evt := rawEvt.(type) {
	case *events.PairSuccess:
		var mismatchCli waClient
		if !s.lockLinkEvent(source) {
			return
		}
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.qrSessionActive = false
		s.pairPending = false
		qrCancel := s.qrCancel
		s.qrCancel = nil

		jid := evt.ID
		if jid.IsEmpty() && s.client != nil {
			jid = s.client.GetJID()
		}
		if !s.identity.MatchesJID(jid) {
			s.paired = true
			s.state = StateAccountMismatch
			mismatchCli = s.client
			s.notifyLocked()
			s.mu.Unlock()
			s.inbox.mu.Unlock()
			if qrCancel != nil {
				qrCancel()
			}
			if mismatchCli != nil {
				go mismatchCli.Disconnect()
			}
			return
		}
		s.paired = true
		s.paused = false
		s.state = StateConnecting
		// WhatsApp's 515 may have overtaken this event: then the new
		// stream is the supervisor's to dial at once.
		loginReconnect := s.resetSocket
		if loginReconnect {
			s.state = StateDisconnected
		}
		s.ensureReconnectLoopLocked()
		s.notifyLocked()
		s.mu.Unlock()

		// A new link starts an empty store in a new epoch: nothing of an
		// earlier link (or account) carries over. History stays closed
		// until the store is bound to this device (inbox.historyOpen).
		_ = s.inbox.purgeLocked(s.lifeCtx, s.inbox.accountTag(jid.String()), false)
		s.inbox.mu.Unlock()
		if loginReconnect {
			s.wakeReconnect()
		}

		// Whatsmeow's QR handler still has to see PairSuccess. Let the QR
		// consumer close its own context after receiving that final event.
		s.schedulePostPairWatchdog()

	case *events.ManualLoginReconnect:
		// Stream error 515: WhatsApp wants a new stream, after pairing or
		// a server restart. With DisableLoginAutoReconnect, Whatsmeow
		// leaves it to Link: the supervisor closes this socket and dials
		// again through the client's gate, so never during a send.
		if !s.lockCurrent(source) {
			return
		}
		s.resetSocket = true
		wake := false
		if s.paired && !s.paused && (s.state == StateReady || s.state == StateConnecting || s.state == StateDisconnected) {
			s.state = StateDisconnected
			s.ensureReconnectLoopLocked()
			s.notifyLocked()
			wake = true
		}
		s.mu.Unlock()
		if wake {
			s.wakeReconnect()
		}

	case *events.PairError:
		if !s.lockCurrent(source) {
			return
		}
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.qrSessionActive = false
		s.pairPending = false
		s.qrCancel = nil
		if errors.Is(evt.Error, whatsmeow.ErrPairRejectedLocally) || s.state == StateAccountMismatch {
			s.state = StateAccountMismatch
		} else if !s.paired {
			s.state = StateUnpaired
		}
		s.notifyLocked()
		s.mu.Unlock()

	case *events.Connected:
		// Bind the store to this linked device (a different device purges
		// it) before anything sees the connection.
		if !s.lockLinkEvent(source) {
			return
		}
		paused := s.paused
		s.mu.Unlock()
		if jid := source.GetJID(); !paused && s.identity.MatchesJID(jid) {
			_, _ = s.inbox.adoptAccountLocked(s.lifeCtx, jid.String())
			s.inbox.markConnectedLocked(s.lifeCtx)
		}
		s.inbox.mu.Unlock()
		var mismatchCli waClient
		if !s.lockCurrent(source) {
			return
		}
		if s.unlinking || s.state == StateLoggedOut {
			s.mu.Unlock()
			return
		}
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.qrSessionActive = false
		s.pairPending = false
		if s.client == nil {
			s.mu.Unlock()
			return
		}
		jid := s.client.GetJID()
		if !s.identity.MatchesJID(jid) {
			s.paired = !jid.IsEmpty()
			s.state = StateAccountMismatch
			mismatchCli = s.client
			s.notifyLocked()
			s.mu.Unlock()
			if mismatchCli != nil {
				go mismatchCli.Disconnect()
			}
			return
		}
		if s.paused {
			// A dial that was under way when a phone paused Link.
			s.state = StateDisconnected
			cli := s.client
			s.notifyLocked()
			s.mu.Unlock()
			go cli.Disconnect()
			return
		}
		s.paired = true
		s.state = StateReady
		s.readySince = s.now()
		s.resetSocket = false
		s.syncUntil = s.now().Add(syncingFor)
		s.ensureReconnectLoopLocked()
		s.notifyLocked()
		s.mu.Unlock()
		s.wakeWorker()

	case *events.KeepAliveTimeout:
		// With library auto-reconnect off we own the keepalive reset too.
		if s.now().Sub(evt.LastSuccess) <= whatsmeow.KeepAliveMaxFailTime || !s.lockCurrent(source) {
			return
		}
		if s.paired && (s.state == StateReady || s.state == StateConnecting) {
			s.state = StateDisconnected
			s.resetSocket = true
			s.notifyLocked()
			s.ensureReconnectLoopLocked()
			s.wakeReconnect()
		}
		s.mu.Unlock()

	case *events.Disconnected:
		if !s.lockCurrent(source) {
			return
		}
		if s.paired && s.state != StateAccountMismatch && s.state != StateLoggedOut && s.state != StateBlocked {
			s.state = StateDisconnected
			s.ensureReconnectLoopLocked()
			s.notifyLocked()
			s.mu.Unlock()
			s.wakeReconnect()
			return
		}
		s.mu.Unlock()

	case *events.LoggedOut:
		if !s.lockLinkEvent(source) {
			return
		}
		s.paired = false
		s.paused = false
		s.state = StateLoggedOut
		s.readySince = time.Time{}
		s.resetSocket = false
		s.syncUntil = time.Time{}
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.qrSessionActive = false
		s.pairPending = false
		qrCancel := s.qrCancel
		s.qrCancel = nil
		s.notifyLocked()
		s.mu.Unlock()
		// If manual unlink started first, lockLinkEvent left the purge to
		// it. Otherwise finish this logout before a new link can take over.
		s.inbox.retireLocked(s.lifeCtx, true)
		_ = s.inbox.purgeLocked(s.lifeCtx, "", true)
		s.inbox.mu.Unlock()
		if qrCancel != nil {
			qrCancel()
		}

	case *events.StreamReplaced, *events.ClientOutdated, *events.TemporaryBan, *events.ConnectFailure:
		if !s.lockCurrent(source) {
			return
		}
		if s.paired && s.state != StateAccountMismatch {
			s.state = StateBlocked
			s.notifyLocked()
		} else if !s.paired && s.state == StatePairing {
			s.qrCode = ""
			s.qrExpiresAt = time.Time{}
			s.notifyLocked()
		}
		s.mu.Unlock()

	case *events.OfflineSyncCompleted:
		if !s.lockCurrent(source) {
			return
		}
		if !s.syncUntil.IsZero() {
			s.syncUntil = time.Time{}
			s.notifyLocked()
		}
		s.mu.Unlock()

	case *events.Receipt:
		s.handleReceipt(source, evt)
		s.ingestEvent(source, evt)

	case *events.Message:
		if !evt.Info.IsFromMe && isUserFacingMessage(evt.Message) {
			s.receivedCount.Add(1)
		}
		s.ingestEvent(source, evt)

	default:
		s.ingestEvent(source, rawEvt)
	}
}

func isUserFacingMessage(msg *waE2E.Message) bool {
	if msg == nil {
		return false
	}
	if msg.GetConversation() != "" || msg.GetExtendedTextMessage() != nil {
		return true
	}
	if msg.GetImageMessage() != nil || msg.GetVideoMessage() != nil ||
		msg.GetAudioMessage() != nil || msg.GetDocumentMessage() != nil ||
		msg.GetStickerMessage() != nil || msg.GetContactMessage() != nil ||
		msg.GetContactsArrayMessage() != nil || msg.GetLocationMessage() != nil ||
		msg.GetLiveLocationMessage() != nil || msg.GetReactionMessage() != nil ||
		msg.GetPollCreationMessage() != nil || msg.GetPollCreationMessageV2() != nil ||
		msg.GetPollCreationMessageV3() != nil || msg.GetPollUpdateMessage() != nil ||
		msg.GetEventMessage() != nil || msg.GetEditedMessage() != nil {
		return true
	}
	return false
}

func (s *service) schedulePostPairWatchdog() {
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		timer := time.NewTimer(s.postPairWatchdogDelay)
		defer timer.Stop()
		select {
		case <-timer.C:
		case <-s.lifeCtx.Done():
			return
		}
		s.mu.Lock()
		needWake := s.paired && (s.state == StateConnecting || s.state == StateDisconnected)
		s.mu.Unlock()
		if needWake {
			s.wakeReconnect()
		}
	}()
}

// errDialNotWanted: what a dial waited for changed while it waited.
var errDialNotWanted = errors.New("dial no longer wanted")

// ConnectContext also owns the live WebSocket and the post-pair reconnect.
// Bound only the dial. Keep the successful context alive until a replacement
// takes over or the service shuts down, independently of the QR request.
//
// still runs under s.mu once the gate is Link's: a dial that waited for a
// send to end must not go ahead when Link was paused, began unlinking or
// replaced the client meanwhile.
func (s *service) connect(cli waClient, still func() bool) error {
	s.mu.Lock()
	var gate *clientGate
	if !s.closed && s.client == cli {
		gate = s.gate
	}
	s.mu.Unlock()
	if gate == nil {
		return context.Canceled
	}
	// Never (re)connect a client while one of its sends is in progress:
	// Whatsmeow would resend that send's frame on the new connection.
	if err := gate.beginConnect(s.lifeCtx); err != nil {
		return err
	}
	defer gate.endConnect()
	s.mu.Lock()
	wanted := !s.closed && s.client == cli && (still == nil || still())
	s.mu.Unlock()
	if !wanted {
		return errDialNotWanted
	}
	ctx, cancel := context.WithCancel(s.lifeCtx)
	timer := time.AfterFunc(s.connectTimeout, cancel)
	err := cli.ConnectContext(ctx)
	if !timer.Stop() && err == nil {
		err = context.DeadlineExceeded
	}
	if err != nil {
		cancel()
		return err
	}
	s.mu.Lock()
	if s.closed || s.client != cli {
		s.mu.Unlock()
		cancel()
		return context.Canceled
	}
	prior := s.connCancel
	s.connCancel = cancel
	s.mu.Unlock()
	if prior != nil {
		prior()
	}
	return nil
}

func (s *service) reconnectLoop() {
	defer s.wg.Done()
	// A handshake followed by an immediate drop is still an outage.
	// Retain the delay between wakeups until a connection lasts a minute.
	var backoff time.Duration
	for {
		select {
		case <-s.lifeCtx.Done():
			return
		case <-s.reconnectWake:
		}

		s.mu.Lock()
		if !s.paired || s.paused || s.unlinking || (s.state != StateConnecting && s.state != StateDisconnected) {
			s.mu.Unlock()
			continue
		}
		if !s.readySince.IsZero() {
			if s.now().Sub(s.readySince) >= time.Minute || backoff == 0 {
				backoff = s.reconnectMinDelay
			}
			s.readySince = time.Time{}
		}
		s.mu.Unlock()
		for {
			if backoff > 0 {
				timer := time.NewTimer(backoff)
				select {
				case <-s.lifeCtx.Done():
					timer.Stop()
					return
				case <-timer.C:
				}
			}

			s.mu.Lock()
			if s.closed || !s.paired || s.paused || s.unlinking || (s.state != StateConnecting && s.state != StateDisconnected) || s.client == nil || s.client.IsStoreDeleted() {
				s.mu.Unlock()
				break
			}
			cli := s.client
			jid := cli.GetJID()
			if !s.identity.MatchesJID(jid) {
				s.state = StateAccountMismatch
				s.notifyLocked()
				s.mu.Unlock()
				cli.Disconnect()
				break
			}
			if s.resetSocket {
				s.resetSocket = false
				s.mu.Unlock()
				// Disconnect may wait for an event handler that needs s.mu.
				cli.Disconnect()
				s.mu.Lock()
				if s.closed || s.client != cli || !s.paired || s.paused || s.unlinking ||
					(s.state != StateDisconnected && s.state != StateConnecting) {
					s.mu.Unlock()
					break
				}
			}
			alreadyConnected, current := s.connectedLocked()
			if !current {
				s.mu.Unlock()
				break
			}
			if alreadyConnected && cli.IsLoggedIn() {
				s.state = StateReady
				s.readySince = s.now()
				s.notifyLocked()
				s.mu.Unlock()
				break
			}
			s.state = StateConnecting
			s.mu.Unlock()

			if alreadyConnected {
				// Socket is already open and authenticating; wait one backoff tick before rechecking.
				backoff = nextBackoff(backoff, s.reconnectMinDelay, s.reconnectMaxDelay)
				continue
			}

			err := s.connect(cli, func() bool {
				return s.paired && !s.paused && !s.unlinking && s.state == StateConnecting
			})
			backoff = nextBackoff(backoff, s.reconnectMinDelay, s.reconnectMaxDelay)
			if err == nil || errors.Is(err, whatsmeow.ErrAlreadyConnected) {
				// Handshake succeeded; Connected event transitions state to ready,
				// and Disconnected event wakes reconnectLoop if the socket later drops.
				break
			}
			if s.lifeCtx.Err() != nil {
				return
			}
			s.mu.Lock()
			if s.state == StateConnecting {
				s.state = StateDisconnected
				s.notifyLocked()
			}
			s.mu.Unlock()
		}
	}
}

func nextBackoff(current, minDelay, maxDelay time.Duration) time.Duration {
	if current <= 0 {
		return minDelay
	}
	next := current * 2
	if next > maxDelay {
		return maxDelay
	}
	return next
}

// GetQRPNG returns PNG bytes for a fresh, still-valid WhatsApp linking QR code.
// It is permitted only when no session exists; it never unlinks an existing account.
func (s *service) GetQRPNG(ctx context.Context) ([]byte, error) {
	code, _, err := s.currentQRCode(ctx, s.qrMinRemaining)
	if err != nil {
		return nil, err
	}
	pngBytes, err := qrcode.Encode(code, qrcode.Medium, qrPNGSize)
	if err != nil {
		return nil, newAPIError(500, ErrCodeInternal)
	}
	return pngBytes, nil
}

// currentQRCode returns the code of the current pairing session while it
// has more than margin left, else waits for the next one, starting a new
// session when none runs. Only while no session exists.
func (s *service) currentQRCode(ctx context.Context, margin time.Duration) (string, time.Time, error) {
	startedOnce := false
	var startedGen uint64

	for {
		s.mu.Lock()
		if s.closed || s.unlinking || s.lifeCtx.Err() != nil {
			s.mu.Unlock()
			return "", time.Time{}, newAPIError(503, ErrCodeQRUnavailable)
		}
		if s.paired {
			state := s.state
			s.mu.Unlock()
			if state == StateAccountMismatch {
				return "", time.Time{}, newAPIError(409, ErrCodeAccountMismatch)
			}
			return "", time.Time{}, newAPIError(409, ErrCodeAlreadyPaired)
		}

		if s.pairPending {
			s.mu.Unlock()
			return "", time.Time{}, newAPIError(409, ErrCodeAlreadyPaired)
		}

		// Return cached still-valid QR immediately if above safety margin.
		if s.qrSessionActive && s.qrCode != "" && s.now().Add(margin).Before(s.qrExpiresAt) {
			code, expires := s.qrCode, s.qrExpiresAt
			s.mu.Unlock()
			return code, expires, nil
		}

		// If a QR session is already active (either awaiting first code or awaiting
		// rotation of an expiring code), wait for an update.
		if s.qrSessionActive {
			waitCh := s.qrUpdated
			s.mu.Unlock()
			select {
			case <-waitCh:
				continue
			case <-ctx.Done():
				return "", time.Time{}, newAPIError(504, ErrCodeQRUnavailable)
			case <-s.lifeCtx.Done():
				return "", time.Time{}, newAPIError(503, ErrCodeQRUnavailable)
			}
		}

		// If this call already started a fresh QR session and that session ended
		// without producing a usable code, return cleanly without looping forever.
		if startedOnce && s.qrSessionGen == startedGen {
			state := s.state
			s.mu.Unlock()
			if state == StateAccountMismatch {
				return "", time.Time{}, newAPIError(409, ErrCodeAccountMismatch)
			}
			return "", time.Time{}, newAPIError(503, ErrCodeQRUnavailable)
		}

		// LoggedOut can arrive before Whatsmeow deletes the device. Refuse
		// while any device remains and recheck it on the next request.
		devices, err := s.store.GetAllDevices(ctx)
		if err != nil {
			s.mu.Unlock()
			return "", time.Time{}, err
		}
		if len(devices) != 0 {
			s.mu.Unlock()
			return "", time.Time{}, newAPIError(409, ErrCodeAlreadyPaired)
		}

		// The old QR emitter may disconnect *after* announcing its timeout.
		// Give every new session a separate client and separate credentials.
		var old waClient
		if s.qrSessionGen != 0 || s.state == StateLoggedOut || s.client == nil {
			old = s.client
			s.attachClientLocked(s.store.NewDevice())
		}
		s.qrSessionGen++
		gen := s.qrSessionGen
		startedOnce = true
		startedGen = gen
		s.qrSessionActive = true
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.state = StatePairing
		qrCtx, qrCancel := context.WithTimeout(s.lifeCtx, s.qrSessionTimeout)
		s.qrCancel = qrCancel
		cli := s.client
		s.notifyLocked()
		s.mu.Unlock()

		if old != nil {
			old.Disconnect()
		}
		qrCh, err := cli.GetQRChannel(qrCtx)
		if err != nil {
			qrCancel()
			s.finishQRSession(gen)
			if errors.Is(err, whatsmeow.ErrQRStoreContainsID) {
				return "", time.Time{}, newAPIError(409, ErrCodeAlreadyPaired)
			}
			return "", time.Time{}, newAPIError(503, ErrCodeQRUnavailable)
		}

		s.wg.Add(1)
		go s.consumeQRChannel(gen, qrCtx, qrCancel, qrCh)

		err = s.connect(cli, func() bool {
			return s.qrSessionGen == gen && s.qrSessionActive && !s.paired
		})
		if err != nil {
			qrCancel()
			cli.Disconnect()
			s.finishQRSession(gen)
			return "", time.Time{}, newAPIError(503, ErrCodeQRUnavailable)
		}
	}
}

func (s *service) expireQRSession(gen uint64) {
	s.mu.Lock()
	if gen != s.qrSessionGen || !s.qrSessionActive || s.paired || s.pairPending {
		s.mu.Unlock()
		return
	}
	cli := s.client
	s.finishQRSessionLocked(gen)
	s.mu.Unlock()
	cli.Disconnect()
}

func (s *service) finishQRSession(gen uint64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.finishQRSessionLocked(gen)
}

func (s *service) finishQRSessionLocked(gen uint64) {
	if s.qrSessionGen == gen {
		s.qrSessionActive = false
		s.qrCode = ""
		s.qrExpiresAt = time.Time{}
		s.qrCancel = nil
		if !s.paired && s.state == StatePairing {
			s.state = StateUnpaired
		}
		s.notifyLocked()
	}
}

func (s *service) consumeQRChannel(gen uint64, qrCtx context.Context, qrCancel context.CancelFunc, qrCh <-chan whatsmeow.QRChannelItem) {
	defer s.wg.Done()
	defer qrCancel()
	initial := time.NewTimer(s.qrInitialTimeout)
	defer initial.Stop()
	for {
		select {
		case <-initial.C:
			s.expireQRSession(gen)
			return
		case <-qrCtx.Done():
			s.expireQRSession(gen)
			return
		case item, ok := <-qrCh:
			if !ok {
				s.finishQRSession(gen)
				return
			}
			switch item.Event {
			case whatsmeow.QRChannelEventCode:
				if item.Code == "" {
					continue
				}
				initial.Stop()
				timeout := item.Timeout
				if timeout <= 0 {
					timeout = 20 * time.Second
				}
				s.mu.Lock()
				if s.qrSessionGen == gen && s.qrSessionActive && !s.paired {
					s.qrCode = item.Code
					s.qrExpiresAt = s.now().Add(timeout)
					s.notifyLocked()
				}
				s.mu.Unlock()

			case whatsmeow.QRChannelSuccess.Event:
				s.mu.Lock()
				if s.qrSessionGen == gen {
					s.qrSessionActive = false
					s.qrCode = ""
					s.qrExpiresAt = time.Time{}
					s.qrCancel = nil
					s.notifyLocked()
				}
				s.mu.Unlock()
				return

			case whatsmeow.QRChannelEventError:
				s.mu.Lock()
				if s.qrSessionGen == gen {
					s.qrSessionActive = false
					s.qrCode = ""
					s.qrExpiresAt = time.Time{}
					s.qrCancel = nil
					if errors.Is(item.Error, whatsmeow.ErrPairRejectedLocally) || s.state == StateAccountMismatch {
						s.state = StateAccountMismatch
					} else if !s.paired && s.state == StatePairing {
						s.state = StateUnpaired
					}
					s.notifyLocked()
				}
				s.mu.Unlock()
				return

			default:
				// Timeout, client-outdated, unexpected state, etc.: clear expired QR
				// and return to unpaired so a subsequent qr request cleanly re-requests.
				s.finishQRSession(gen)
				return
			}
		}
	}
}

type sendOutcome struct {
	resp        whatsmeow.SendResponse
	err         error
	preSendFail bool
}

// SendTest sends exactly one fixed benign message to a direct numeric WhatsApp
// user, waits bounded for a matched delivery or read receipt, and prevents
// duplicate sends on response uncertainty.
func (s *service) SendTest(reqCtx context.Context, recipient string, wait time.Duration) (SendTestResponse, error) {
	digits, ok := parseE164(recipient)
	if !ok {
		return SendTestResponse{}, newAPIError(400, ErrCodeInvalidRecipient)
	}
	targetJID := types.NewJID(digits, types.DefaultUserServer)
	if targetJID.IsBot() {
		return SendTestResponse{}, newAPIError(400, ErrCodeInvalidRecipient)
	}
	if wait <= 0 {
		wait = defaultReceiptWait
	}
	if wait > maxReceiptWait {
		wait = maxReceiptWait
	}

	s.mu.Lock()
	if s.closed || s.lifeCtx.Err() != nil {
		s.mu.Unlock()
		return SendTestResponse{}, newAPIError(503, ErrCodeNotReady)
	}
	if s.state == StateAccountMismatch {
		s.mu.Unlock()
		return SendTestResponse{}, newAPIError(409, ErrCodeAccountMismatch)
	}
	if s.state != StateReady {
		s.mu.Unlock()
		return SendTestResponse{}, newAPIError(409, ErrCodeNotReady)
	}
	if connected, current := s.connectedLocked(); !current || !connected || s.client.IsStoreDeleted() || !s.client.IsLoggedIn() {
		s.mu.Unlock()
		return SendTestResponse{}, newAPIError(409, ErrCodeNotReady)
	}
	ownJID := s.client.GetJID()
	if !s.identity.MatchesJID(ownJID) {
		var disconnectCli waClient
		if !ownJID.IsEmpty() {
			s.state = StateAccountMismatch
			disconnectCli = s.client
		}
		s.mu.Unlock()
		if disconnectCli != nil {
			go disconnectCli.Disconnect()
			return SendTestResponse{}, newAPIError(409, ErrCodeAccountMismatch)
		}
		return SendTestResponse{}, newAPIError(409, ErrCodeNotReady)
	}

	if s.sendInFlight {
		s.mu.Unlock()
		return SendTestResponse{
			Status:      string(ErrCodeDuplicateBlocked),
			PriorStatus: TestSendInFlight,
		}, newAPIError(409, ErrCodeDuplicateBlocked)
	}

	recipientMAC := s.identity.RecipientMAC(digits)
	priorState, hasPrior, err := s.store.GetTestSend(reqCtx, recipientMAC)
	if err != nil {
		s.mu.Unlock()
		return SendTestResponse{}, err
	}
	if hasPrior {
		s.mu.Unlock()
		return SendTestResponse{
			Status:      string(ErrCodeDuplicateBlocked),
			PriorStatus: priorState,
		}, newAPIError(409, ErrCodeDuplicateBlocked)
	}

	// A (re)connect of this client is under way: nothing goes out now.
	gate := s.gate
	if gate == nil || !gate.tryBeginSend() {
		s.mu.Unlock()
		return SendTestResponse{}, newAPIError(409, ErrCodeNotReady)
	}

	// Commit in_flight durably BEFORE touching the network so crashes, timeouts,
	// or client disconnects cannot trigger a blind duplicate send.
	if err := s.store.SetTestSend(s.lifeCtx, recipientMAC, TestSendInFlight); err != nil {
		s.mu.Unlock()
		gate.endSend()
		return SendTestResponse{}, err
	}

	cli := s.client
	msgID := cli.GenerateMessageID()
	selfChat := ownJID.ToNonAD() == targetJID
	tracker := newReceiptTracker(msgID, targetJID, selfChat, recipientMAC)
	s.registerTrackerLocked(tracker)
	s.sendInFlight = true
	prevLastTestSend, prevTracker := s.lastTestSend, s.lastTracker
	s.lastTracker = tracker
	s.lastTestSend = TestSendInFlight
	s.mu.Unlock()

	// Run the single application send on a detached server-side context so a CLI
	// disconnect cannot abandon state tracking or cause a duplicate retry.
	doneCh := make(chan sendOutcome, 1)
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		sendCtx, cancel := context.WithTimeout(s.lifeCtx, s.sendTimeout)
		resp, sendErr := cli.SendTextMessage(sendCtx, targetJID, msgID, testMessageText, disappearing{})
		cancel()
		gate.endSend()

		preSendFail := sendErr != nil && isDefinitePreSendError(sendErr)

		s.mu.Lock()
		s.sendInFlight = false
		switch {
		case preSendFail:
			delete(s.receiptTrackers, msgID)
			_ = s.store.DeleteTestSend(context.Background(), recipientMAC)
			s.lastTestSend, s.lastTracker = prevLastTestSend, prevTracker
			if prevTracker != nil && prevTracker.matchedState != "" {
				s.lastTestSend = prevTracker.matchedState
			}
		case sendErr != nil:
			// Uncertain wire outcome: preserve resolved LID chat if whatsmeow already
			// resolved it before failing, replay any buffered fast receipts, and keep
			// tracker registered for late receipts while blocking blind retries.
			if !resp.Chat.IsEmpty() {
				tracker.resolvedChat = resp.Chat.ToNonAD()
				for _, sample := range tracker.pending {
					if mapped, ok := tracker.evaluateSample(sample); ok {
						tracker.recordMatched(mapped)
					}
				}
				tracker.pending = nil
			}
			if tracker.matchedState == TestSendDelivered || tracker.matchedState == TestSendRead {
				_ = s.store.SetTestSend(context.Background(), recipientMAC, tracker.matchedState)
				s.lastTestSend = tracker.matchedState
			} else {
				_ = s.store.SetTestSend(context.Background(), recipientMAC, TestSendUncertain)
				s.lastTestSend = TestSendUncertain
			}
		default:
			if !resp.Chat.IsEmpty() {
				tracker.resolvedChat = resp.Chat.ToNonAD()
				// Evaluate any fast receipts that arrived before SendMessage returned.
				for _, sample := range tracker.pending {
					if mapped, ok := tracker.evaluateSample(sample); ok {
						tracker.recordMatched(mapped)
					}
				}
				tracker.pending = nil
			}
			finalState := TestSendSent
			if tracker.matchedState == TestSendDelivered || tracker.matchedState == TestSendRead {
				finalState = tracker.matchedState
			}
			_ = s.store.SetTestSend(context.Background(), recipientMAC, finalState)
			s.lastTestSend = finalState
		}
		s.mu.Unlock()

		doneCh <- sendOutcome{resp: resp, err: sendErr, preSendFail: preSendFail}
	}()

	var outcome sendOutcome
	select {
	case outcome = <-doneCh:
	case <-reqCtx.Done():
		return SendTestResponse{Status: string(TestSendUncertain), Receipt: "none"}, newAPIError(504, ErrCodeSendUncertain)
	case <-s.lifeCtx.Done():
		return SendTestResponse{Status: string(TestSendUncertain), Receipt: "none"}, newAPIError(503, ErrCodeSendUncertain)
	}

	if outcome.err != nil {
		if outcome.preSendFail {
			if errors.Is(outcome.err, whatsmeow.ErrRecipientNotOnWhatsApp) {
				return SendTestResponse{}, newAPIError(422, ErrCodeRecipientNotFound)
			}
			return SendTestResponse{}, newAPIError(409, ErrCodeNotReady)
		}
		s.mu.Lock()
		matched := tracker.matchedState
		s.mu.Unlock()
		if matched == TestSendDelivered || matched == TestSendRead {
			return SendTestResponse{Status: string(matched), Receipt: string(matched)}, nil
		}
		return SendTestResponse{Status: string(TestSendUncertain), Receipt: "none"}, newAPIError(502, ErrCodeSendUncertain)
	}

	// Check if a matched receipt already arrived before or during SendTextMessage.
	s.mu.Lock()
	matched := tracker.matchedState
	s.mu.Unlock()
	if matched == TestSendDelivered || matched == TestSendRead {
		return SendTestResponse{Status: string(matched), Receipt: string(matched)}, nil
	}

	// Wait bounded for the first matched delivery or read receipt.
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case matched = <-tracker.notifyCh:
		return SendTestResponse{Status: string(matched), Receipt: string(matched)}, nil
	case <-timer.C:
		return SendTestResponse{Status: string(TestSendSent), Receipt: "none"}, nil
	case <-reqCtx.Done():
		return SendTestResponse{Status: string(TestSendSent), Receipt: "none"}, nil
	case <-s.lifeCtx.Done():
		return SendTestResponse{Status: string(TestSendSent), Receipt: "none"}, nil
	}
}

func isDefinitePreSendError(err error) bool {
	return errors.Is(err, whatsmeow.ErrRecipientNotOnWhatsApp) ||
		errors.Is(err, whatsmeow.ErrNotLoggedIn) ||
		errors.Is(err, whatsmeow.ErrClientIsNil) ||
		errors.Is(err, store.ErrDeviceDeleted)
}

func (s *service) registerTrackerLocked(tracker *receiptTracker) {
	if _, exists := s.receiptTrackers[tracker.msgID]; !exists {
		s.receiptOrder = append(s.receiptOrder, tracker.msgID)
	}
	s.receiptTrackers[tracker.msgID] = tracker
	for len(s.receiptOrder) > maxTrackedReceipts {
		oldest := s.receiptOrder[0]
		s.receiptOrder = s.receiptOrder[1:]
		delete(s.receiptTrackers, oldest)
	}
}

// handleReceipt matches receipts to the CLI test send's trackers. Only the
// current client's receipts count: a replaced (relinked) client's late
// callbacks never change a test send's state.
func (s *service) handleReceipt(source waClient, evt *events.Receipt) {
	if evt == nil || len(evt.MessageIDs) == 0 {
		return
	}
	sample := receiptEventSample{
		chat:        evt.Chat,
		sender:      evt.Sender,
		senderAlt:   evt.SenderAlt,
		isFromMe:    evt.IsFromMe,
		isGroup:     evt.IsGroup,
		receiptType: evt.Type,
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed || source != s.client {
		return
	}

	for _, id := range evt.MessageIDs {
		tracker, ok := s.receiptTrackers[id]
		if !ok {
			continue
		}
		mapped, matched := tracker.evaluateSample(sample)
		if !matched {
			// If SendTextMessage hasn't populated resolvedChat (LID) yet, buffer
			// a small bounded number of candidate samples for immediate replay once
			// SendTextMessage returns.
			if tracker.resolvedChat.IsEmpty() && len(tracker.pending) < 8 {
				tracker.pending = append(tracker.pending, sample)
			}
			continue
		}
		if tracker.recordMatched(mapped) {
			_ = s.store.UpgradeTestSendReceipt(context.Background(), tracker.recipientMAC, mapped)
			if tracker == s.lastTracker {
				s.lastTestSend = mapped
			}
		}
	}
}
