package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"errors"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// The service's half of the device API (docs/call-service-api.md 4.20,
// "The bridge"): status and settings, linking and unlinking, the inbox,
// sends, lookups, reads, typing and the changes feed.

const (
	inboxKeyDomain     = "link-whatsapp:inbox-key:v1"
	syncingFor         = time.Minute
	lookupTimeout      = 5 * time.Second
	linkWait           = 8 * time.Second
	unlinkConnectWait  = 3500 * time.Millisecond
	unlinkLogoutWait   = 3500 * time.Millisecond
	workerTick         = 5 * time.Second
	sweepEvery         = 10 * time.Minute
	receiptBatch       = 200
	groupMetaPerTick   = 5
	auxTimeout         = 5 * time.Second
	maxTypingTargets   = 64
	typingQueue        = 16
	groupRetryMinDelay = time.Minute
	groupRetryMaxDelay = time.Hour
)

// ---------------------------------------------------------------------------
// The per-client gate

// clientGate keeps a client's sends and (re)connects apart. Whatsmeow
// resends a frame by itself (retryFrame) when its socket closes while a
// send waits for its acknowledgement and a new connection is up within five
// seconds: Link must never be the one that reconnects that client during a
// send, or a message could go out twice. A connect waits until every send
// on the client has returned; a send does not start while a connect runs.
// Nothing here holds a service lock.
type clientGate struct {
	mu         sync.Mutex
	sends      int
	connecting bool
	changed    chan struct{}
}

func newClientGate() *clientGate { return &clientGate{changed: make(chan struct{})} }

func (g *clientGate) signalLocked() {
	close(g.changed)
	g.changed = make(chan struct{})
}

// tryBeginSend registers a send, or reports false while a connect runs.
func (g *clientGate) tryBeginSend() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.connecting {
		return false
	}
	g.sends++
	return true
}

func (g *clientGate) endSend() {
	g.mu.Lock()
	g.sends--
	g.signalLocked()
	g.mu.Unlock()
}

// beginConnect waits until no send and no other connect runs.
func (g *clientGate) beginConnect(ctx context.Context) error {
	for {
		g.mu.Lock()
		if g.sends == 0 && !g.connecting {
			g.connecting = true
			g.mu.Unlock()
			return nil
		}
		ch := g.changed
		g.mu.Unlock()
		select {
		case <-ch:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

func (g *clientGate) endConnect() {
	g.mu.Lock()
	g.connecting = false
	g.signalLocked()
	g.mu.Unlock()
}

func (g *clientGate) state() (sends int, connecting bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.sends, g.connecting
}

// identityTracker is implemented by realWAClient: its own identity is a
// snapshot taken where Whatsmeow is known not to change it.
type identityTracker interface {
	refreshIdentity()
	markDeleted()
}

func refreshClientIdentity(cli waClient) {
	if t, ok := cli.(identityTracker); ok {
		t.refreshIdentity()
	}
}

func markClientDeleted(cli waClient) {
	if t, ok := cli.(identityTracker); ok {
		t.markDeleted()
	}
}

func inboxKey(id accountIdentity) []byte {
	if len(id.key) == 0 {
		return nil
	}
	m := hmac.New(sha256.New, id.key)
	_, _ = m.Write([]byte(inboxKeyDomain))
	return m.Sum(nil)
}

// ---------------------------------------------------------------------------
// Status

func mapWhatsAppState(state ServiceState, paired, paused, loggedOut bool) contract.WhatsAppState {
	var ws contract.WhatsAppState
	switch state {
	case StateUnpaired:
		ws = contract.WhatsAppUnlinked
		if loggedOut {
			ws = contract.WhatsAppLoggedOut
		}
	case StatePairing:
		ws = contract.WhatsAppLinking
	case StateConnecting:
		ws = contract.WhatsAppConnecting
	case StateReady:
		ws = contract.WhatsAppConnected
	case StateDisconnected:
		ws = contract.WhatsAppDisconnected
	case StateBlocked:
		ws = contract.WhatsAppBlocked
	case StateLoggedOut:
		ws = contract.WhatsAppLoggedOut
	case StateAccountMismatch:
		ws = contract.WhatsAppAccountMismatch
	default:
		ws = contract.WhatsAppUnavailable
	}
	if ws.Linked() && !paired {
		ws = contract.WhatsAppUnlinked
	}
	if paused && ws.Linked() {
		ws = contract.WhatsAppPaused
	}
	return ws
}

// linkState is the device API state from the service alone (logged_out
// after a restart needs the store: see bridgeStatus).
func (s *service) linkState() contract.WhatsAppState {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return contract.WhatsAppUnavailable
	}
	return mapWhatsAppState(s.state, s.paired, s.paused, s.state == StateLoggedOut)
}

func (s *service) requireLinked() error {
	ws := s.linkState()
	if ws == contract.WhatsAppUnavailable {
		return bErr(contract.ErrWhatsAppUnavailable)
	}
	if !ws.Linked() {
		return bErr(contract.ErrWhatsAppNotLinked)
	}
	return nil
}

// requireHistory admits a request that reads or changes the inbox, or
// sends: only a linked session (paused included) whose device the store
// is bound to, with no purge due. Anything else is whatsapp_not_linked,
// before any key, message or chat is looked at: an unlinked, mismatched
// or relinking session never sees the history of an earlier link.
func (s *service) requireHistory() error {
	s.mu.Lock()
	closed, state, paired, paused, cli, unlinking := s.closed, s.state, s.paired, s.paused, s.client, s.unlinking
	s.mu.Unlock()
	if closed {
		return bErr(contract.ErrWhatsAppUnavailable)
	}
	if unlinking || !mapWhatsAppState(state, paired, paused, state == StateLoggedOut).Linked() || cli == nil {
		return bErr(contract.ErrWhatsAppNotLinked)
	}
	jid := cli.GetJID()
	if !s.identity.MatchesJID(jid) || !s.inbox.historyOpen(jid.String()) {
		return bErr(contract.ErrWhatsAppNotLinked)
	}
	return nil
}

func (s *service) bridgeStatus(ctx context.Context) (contract.WhatsAppStatus, error) {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return contract.WhatsAppStatus{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	state, paired, paused, cli := s.state, s.paired, s.paused, s.client
	syncing := state == StateReady && s.now().Before(s.syncUntil)
	s.mu.Unlock()
	facts, err := s.inbox.statusFacts(ctx)
	if err != nil {
		return contract.WhatsAppStatus{}, err
	}
	ws := mapWhatsAppState(state, paired, paused, facts.loggedOut)
	st := contract.WhatsAppStatus{State: ws, ReadReceipts: facts.readReceipts, Limits: contract.DefaultWhatsAppLimits}
	if !ws.Linked() {
		return st, nil
	}
	number := ""
	if cli != nil {
		if jid := cli.GetJID(); !jid.IsEmpty() && jid.Server == types.DefaultUserServer {
			number = "+" + jid.User
		}
	}
	linkedAt := facts.linkedAt
	if linkedAt.IsZero() {
		linkedAt = s.now().UTC()
	}
	st.Account = &contract.WhatsAppAccount{NumberRedacted: contract.RedactNumber(number), LinkedAt: linkedAt}
	st.Syncing = syncing && ws == contract.WhatsAppConnected
	st.LastConnectedAt = facts.lastConnectedAt
	if s.requireHistory() == nil {
		// Counts of a store not (yet) bound to this link are not its own.
		st.HistorySince = facts.historySince
		st.UnreadChats, st.UnreadMessages = facts.unreadChats, facts.unreadMessages
	}
	return st, nil
}

// ---------------------------------------------------------------------------
// Event ingestion

// ingestEvent stores what a Whatsmeow event means for the inbox. It runs in
// Whatsmeow's callback: local identity and inbox storage only, never the
// network. Events of a replaced client, while unpaired or of a
// purged link are dropped before any side effect.
func (s *service) ingestEvent(source waClient, raw any) {
	ib := s.inbox
	gen := ib.generation()
	s.mu.Lock()
	ok := !s.closed && source == s.client && s.paired && !s.paused && !s.unlinking &&
		s.state != StateAccountMismatch && s.state != StateLoggedOut
	s.mu.Unlock()
	if !ok {
		return
	}
	a, err := newProtocolAdapterFromClient(source, s.identity, true, s.now)
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(s.lifeCtx, 10*time.Second)
	defer cancel()
	if !s.identity.MatchesJID(source.GetJID()) {
		return
	}
	switch evt := raw.(type) {
	case *events.Message:
		if n := evt.Message.GetProtocolMessage().GetHistorySyncNotification(); n != nil {
			if evt.Info.IsFromMe && evt.Info.Sender.Device == 0 && !evt.Info.IsGroup &&
				isOwnUserJID(evt.Info.Sender, source.GetJID().ToNonAD(), a.client.GetLID().ToNonAD()) {
				s.queueHistory(source, gen, n, nil)
			}
			return
		}
	case *events.HistorySync:
		s.queueHistory(source, gen, nil, evt.Data)
		return
	case *events.Mute:
		s.ingestMute(ctx, a, gen, evt)
		return
	case *events.ClearChat:
		if ci, ok := s.chatIdentity(ctx, a, evt.JID); ok {
			_ = ib.applyClear(ctx, gen, ci, evt.Timestamp, false)
		}
		return
	case *events.DeleteChat:
		if ci, ok := s.chatIdentity(ctx, a, evt.JID); ok {
			_ = ib.applyClear(ctx, gen, ci, evt.Timestamp, true)
		}
		return
	}
	pev, ok := a.ExtractEvent(ctx, raw)
	if !ok {
		return
	}
	switch ev := pev.(type) {
	case *ProtocolMessageEvent:
		meta := messageNames(ctx, a, ev)
		meta.live = true
		s.learnMappings(ctx, gen, a, ev.IdentityMappings)
		if _, needMeta, err := ib.applyMessage(ctx, gen, ev, meta); err == nil && needMeta {
			s.wakeWorker()
		}
	case *ProtocolEditEvent:
		_ = ib.applyEdit(ctx, gen, ev)
	case *ProtocolRevokeEvent:
		_ = ib.applyRevoke(ctx, gen, ev)
	case *ProtocolDeleteForMeEvent:
		_ = ib.applyDeleteForMe(ctx, gen, ev)
	case *ProtocolReceiptEvent:
		s.learnMappings(ctx, gen, a, ev.IdentityMappings)
		_ = ib.applyReceipt(ctx, gen, ev)
	case *ProtocolChatReadStateEvent:
		_ = ib.applyChatRead(ctx, gen, ev)
	case *ProtocolTypingEvent:
		chat, err := ib.chatIDFor(ctx, gen, ev.Chat)
		if err != nil || chat == "" {
			return
		}
		state := contract.WhatsAppStopped
		if ev.State == ProtocolTypingComposing {
			state = contract.WhatsAppTyping
			if ev.Media == ProtocolTypingMediaAudio {
				state = contract.WhatsAppRecording
			}
		}
		sender := ""
		if ev.Chat.Kind == ProtocolChatGroup && state != contract.WhatsAppStopped {
			sender, _ = contactName(ctx, a, ev.Sender)
			sender = cleanName(sender)
		}
		ib.setTyping(gen, chat, state, sender)
	case *ProtocolGroupJoinedEvent:
		s.learnMappings(ctx, gen, a, ev.IdentityMappings)
		g := ev.Group
		_ = ib.applyGroup(ctx, gen, g.JID, groupMeta{name: g.Name, members: g.ParticipantCount, canSend: g.CanSend, known: true, timer: groupTimer(g)}, true)
	case *ProtocolChatEphemeralEvent:
		s.learnMappings(ctx, gen, a, ev.IdentityMappings)
		_ = ib.applyTimer(ctx, gen, ev)
	case *ProtocolGroupUpdateEvent:
		if refresh, err := ib.applyGroupUpdate(ctx, gen, ev); err == nil && refresh {
			s.wakeWorker()
		}
	case *ProtocolContactUpdateEvent:
		if !ev.Removed {
			_ = ib.applyName(ctx, gen, ev.Peer, firstNonEmpty(ev.FullName, ev.FirstName), true)
		}
	case *ProtocolPushNameEvent:
		_ = ib.applyName(ctx, gen, ev.Peer, ev.PushName, false)
	case *ProtocolBusinessNameEvent:
		_ = ib.applyName(ctx, gen, ev.Peer, ev.BusinessName, false)
	}
}

// learnMappings joins existing inbox records and lets later events use a
// verified pair even when neither alias has a chat or a mute yet. Access
// Whatsmeow's encrypted store only after the inbox transaction has ended.
func (s *service) learnMappings(ctx context.Context, gen uint64, a *protocolAdapter, mappings []ProtocolIdentityMapping) {
	if len(mappings) == 0 || s.inbox.applyMappings(ctx, gen, mappings) != nil {
		return
	}
	for _, m := range mappings {
		if !isValidDirectLIDJID(m.LID) || !isValidDirectPNJID(m.PN) {
			continue
		}
		// Only fill gaps. An old event must not replace a current mapping.
		if lid, err := a.client.GetLIDForPN(ctx, m.PN); err != nil || !lid.IsEmpty() {
			continue
		}
		if pn, err := a.client.GetPNForLID(ctx, m.LID); err != nil || !pn.IsEmpty() {
			continue
		}
		if ctx.Err() != nil || gen != s.inbox.generation() {
			return
		}
		_ = a.StoreLIDMapping(ctx, m.LID, m.PN)
	}
}

func messageNames(ctx context.Context, a *protocolAdapter, ev *ProtocolMessageEvent) ingestMeta {
	var meta ingestMeta
	if ev.Chat.Kind == ProtocolChatDirect {
		meta.chatName, meta.fromBook = contactName(ctx, a, ev.Chat.Peer)
		if meta.chatName == "" && !ev.IsFromMe {
			meta.chatName = firstNonEmpty(ev.VerifiedBusinessName, sanitizePushName(ev.PushName))
		}
	} else if !ev.IsFromMe {
		meta.senderName, _ = contactName(ctx, a, ev.Sender)
		if meta.senderName == "" {
			meta.senderName = firstNonEmpty(ev.VerifiedBusinessName, sanitizePushName(ev.PushName))
		}
	}
	return meta
}

// contactName is a peer's name from the contact store: the owner's address book
// name first (fromBook), else the name they gave WhatsApp.
func contactName(ctx context.Context, a *protocolAdapter, peer ProtocolPeerIdentity) (string, bool) {
	if a == nil || len(peer.Aliases) == 0 || peer.IsSelf {
		return "", false
	}
	c, err := lookupLocalContactName(ctx, a.client, peer)
	if err != nil {
		return "", false
	}
	if n := firstNonEmpty(c.FullName, c.FirstName); n != "" {
		return n, true
	}
	return firstNonEmpty(c.BusinessName, c.PushName), false
}

// chatIdentity resolves a raw chat JID of an app-state event locally.
func (s *service) chatIdentity(ctx context.Context, a *protocolAdapter, jid types.JID) (ProtocolChatIdentity, bool) {
	if isValidGroupJID(jid) {
		return buildGroupChatIdentity(jid)
	}
	peer, err := a.ResolveLocalIdentity(ctx, jid.ToNonAD())
	if err != nil {
		return ProtocolChatIdentity{}, false
	}
	return buildDirectChatIdentity(peer), true
}

func (s *service) ingestMute(ctx context.Context, a *protocolAdapter, gen uint64, evt *events.Mute) {
	ci, ok := s.chatIdentity(ctx, a, evt.JID)
	if !ok || evt.Action == nil {
		return
	}
	var until int64
	if evt.Action.GetMuted() {
		until = evt.Action.GetMuteEndTimestamp()
		switch {
		case until <= 0:
			until = -1
		case until < 1e12: // seconds
			until *= 1000
		}
	}
	_ = s.inbox.applyMute(ctx, gen, ci, until, evt.Timestamp)
}

// ---------------------------------------------------------------------------
// History

func (s *service) bridgeChats(ctx context.Context, p contract.WhatsAppBridgePage) (contract.WhatsAppChatsResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppChatsResponse{}, err
	}
	var before *contract.WhatsAppPageCursor
	if p.Before != "" {
		c, _ := contract.ParseWhatsAppPageCursor(p.Before, "wc_")
		before = &c
	}
	return s.inbox.Chats(ctx, p.Limit, before)
}

func (s *service) bridgeChat(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChatResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	c, ok, err := s.inbox.Chat(ctx, id)
	if err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	if !ok {
		return contract.WhatsAppChatResponse{}, bErr(contract.ErrNotFound)
	}
	return contract.WhatsAppChatResponse{Chat: c}, nil
}

func (s *service) bridgeMessages(ctx context.Context, p contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppMessagesResponse{}, err
	}
	var before *contract.WhatsAppPageCursor
	if p.Before != "" {
		c, _ := contract.ParseWhatsAppPageCursor(p.Before, "wm_")
		before = &c
	}
	out, ok, err := s.inbox.Messages(ctx, p.ChatID, p.Limit, before, p.ArrivalOrder)
	if err != nil {
		return out, err
	}
	if !ok {
		return out, bErr(contract.ErrNotFound)
	}
	return s.historyPage(ctx, p, before, out)
}

func (s *service) bridgeMessage(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	m, ok, err := s.inbox.Message(ctx, id)
	if err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	if !ok {
		return contract.WhatsAppMessageResponse{}, bErr(contract.ErrNotFound)
	}
	return contract.WhatsAppMessageResponse{Message: m}, nil
}

func (s *service) bridgeSearch(ctx context.Context, q contract.WhatsAppSearch) (contract.WhatsAppSearchResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppSearchResponse{}, err
	}
	return s.inbox.Search(ctx, q)
}

func (s *service) bridgeRead(ctx context.Context, r contract.WhatsAppBridgeRead) (contract.WhatsAppChatResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	c, err := s.inbox.MarkRead(ctx, r.ChatID, r.Through, r.ThroughSeq)
	if err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	s.wakeWorker()
	return contract.WhatsAppChatResponse{Chat: c}, nil
}

// bridgeChanges answers the changes feed, as a long poll when WaitMS is set.
func (s *service) bridgeChanges(ctx context.Context, r contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
	wait := time.Duration(r.WaitMS) * time.Millisecond
	timer := time.NewTimer(wait)
	defer timer.Stop()
	for {
		ch, live := s.inbox.waitChange()
		st, err := s.bridgeStatus(ctx)
		if err != nil {
			return contract.WhatsAppBridgeChanges{}, err
		}
		page, resync, err := s.inbox.Changes(ctx, r.Since, r.Limit, s.requireHistory() == nil, r.Fanout)
		if err != nil {
			return contract.WhatsAppBridgeChanges{}, err
		}
		if resync {
			return contract.WhatsAppBridgeChanges{}, bErr(contract.ErrWhatsAppResyncRequired)
		}
		records := len(page.Chats)+len(page.Messages)+len(page.RemovedChatIDs)+len(page.RemovedMessageIDs) > 0
		out := contract.WhatsAppBridgeChanges{
			WhatsAppChanges: page.WhatsAppChanges,
			Notify:          page.Notify,
			Status:          st,
			Typing:          page.Typing,
			Live:            live,
		}
		if records || live != r.Live || wait <= 0 {
			return out, nil
		}
		select {
		case <-ch:
		case <-timer.C:
			return out, nil
		case <-ctx.Done():
			return out, nil
		case <-s.lifeCtx.Done():
			return out, nil
		}
	}
}

// ---------------------------------------------------------------------------
// Sending

// liveClient is a connected, verified client that may dispatch now.
type liveClient struct {
	cli     waClient
	gate    *clientGate
	adapter *protocolAdapter
	gen     uint64
}

// dispatchable reports whether a new send may go out now: only a
// connected, verified session that is not paused or unlinking.
func (s *service) dispatchable() (liveClient, error) {
	gen := s.inbox.generation()
	s.mu.Lock()
	closed, state, paired, paused, unlinking, cli, gate := s.closed, s.state, s.paired, s.paused, s.unlinking, s.client, s.gate
	s.mu.Unlock()
	if closed {
		return liveClient{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	ws := mapWhatsAppState(state, paired, paused, false)
	switch {
	case ws == contract.WhatsAppPaused:
		return liveClient{}, bErr(contract.ErrWhatsAppPaused)
	case !ws.Linked():
		return liveClient{}, bErr(contract.ErrWhatsAppNotLinked)
	case unlinking || ws != contract.WhatsAppConnected || cli == nil:
		return liveClient{}, bErr(contract.ErrWhatsAppCannotSend)
	}
	if !cli.IsConnected() || !cli.IsLoggedIn() || cli.IsStoreDeleted() || !s.identity.MatchesJID(cli.GetJID()) {
		return liveClient{}, bErr(contract.ErrWhatsAppCannotSend)
	}
	a, err := newProtocolAdapterFromClient(cli, s.identity, true, s.now)
	if err != nil {
		return liveClient{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	return liveClient{cli: cli, gate: gate, adapter: a, gen: gen}, nil
}

// stillDispatchable rechecks lc after a slow step (a number lookup):
// Link may have been paused, begun unlinking, been relinked or lost its
// connection meanwhile. The caller holds a send slot of lc's gate, so no
// dial of lc's client starts after this check.
func (s *service) stillDispatchable(lc liveClient) error {
	if s.inbox.generation() != lc.gen {
		return bErr(contract.ErrWhatsAppNotLinked)
	}
	s.mu.Lock()
	closed, state, paired, paused, unlinking, cli := s.closed, s.state, s.paired, s.paused, s.unlinking, s.client
	s.mu.Unlock()
	ws := mapWhatsAppState(state, paired, paused, false)
	switch {
	case closed:
		return bErr(contract.ErrWhatsAppUnavailable)
	case ws == contract.WhatsAppPaused:
		return bErr(contract.ErrWhatsAppPaused)
	case !ws.Linked() || cli != lc.cli:
		return bErr(contract.ErrWhatsAppNotLinked)
	case unlinking || ws != contract.WhatsAppConnected:
		return bErr(contract.ErrWhatsAppCannotSend)
	}
	if !cli.IsConnected() || !cli.IsLoggedIn() || cli.IsStoreDeleted() || !s.identity.MatchesJID(cli.GetJID()) {
		return bErr(contract.ErrWhatsAppCannotSend)
	}
	return nil
}

// startWork registers a goroutine with the service, or reports false once
// it is closing.
func (s *service) startWork() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return false
	}
	s.wg.Add(1)
	return true
}

// bridgeSend makes one text send of one device, at most once per key.
func (s *service) bridgeSend(ctx context.Context, req contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error) {
	return s.sendMessage(ctx, req, false)
}

// bridgeSendPhoto makes one photo send of one device, at most once per
// key: a JPEG with an optional caption, to a chat Link holds.
func (s *service) bridgeSendPhoto(ctx context.Context, req contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error) {
	return s.sendMessage(ctx, req, true)
}

// sendMessage makes one send. Each operation takes only its own kind: a
// photo never goes through send (and so never loses its photo), a text
// never through send_photo.
func (s *service) sendMessage(ctx context.Context, req contract.WhatsAppBridgeSend, photo bool) (contract.WhatsAppBridgeSent, error) {
	if photo != (req.JPEG != nil) || (photo && len(req.JPEG) == 0) {
		return contract.WhatsAppBridgeSent{}, bField("jpeg")
	}
	target, text, fe := req.SendWhatsAppRequest.Validate()
	if fe != nil {
		return contract.WhatsAppBridgeSent{}, bField(fe.Field)
	}
	if photo && target.ChatID == "" {
		return contract.WhatsAppBridgeSent{}, bField("chat_id")
	}
	ib := s.inbox
	gen := ib.generation()
	// Not linked comes first: no replay, no key check against a history
	// that is not this link's.
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	digest := ib.sendDigest(target, text)
	if photo {
		digest = ib.photoDigest(target, text, req.JPEG)
	}
	unlock, err := ib.lockKey(ctx, req.DeviceID, req.IdempotencyKey)
	if err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	locked := true
	defer func() {
		if locked {
			unlock()
		}
	}()
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	if m, known, err := ib.knownSend(ctx, req.DeviceID, req.IdempotencyKey, digest, gen); err != nil {
		return contract.WhatsAppBridgeSent{}, err
	} else if known {
		return contract.WhatsAppBridgeSent{Message: m, Replayed: true}, nil
	}
	lc, err := s.dispatchable()
	if err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	if lc.gen != gen {
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppNotLinked)
	}
	tgt, err := ib.resolveTarget(ctx, target)
	if err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	if tgt.exists && !tgt.canSend {
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppCannotSend)
	}
	r := reservation{dev: req.DeviceID, devName: req.DeviceName, key: req.IdempotencyKey, digest: digest, target: tgt, text: text}
	if !tgt.exists {
		// A new chat by number: one lookup from the shared budget first.
		if err := ib.spendLookup(ctx, lc.gen, req.DeviceID, true); err != nil {
			return contract.WhatsAppBridgeSent{}, err
		}
		lctx, cancel := context.WithTimeout(ctx, lookupTimeout)
		res, err := lc.adapter.LookupPhoneNumber(lctx, target.Number)
		cancel()
		if err != nil {
			return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppUnavailable)
		}
		if !res.Registered {
			return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppNotOnWhatsApp)
		}
		s.learnMappings(ctx, lc.gen, lc.adapter, res.IdentityMappings)
		peer := res.Peer
		r.peer = &peer
		switch {
		case isValidDirectPNJID(peer.PN):
			r.target.jid = peer.PN.ToNonAD()
		case isValidDirectLIDJID(peer.LID):
			r.target.jid = peer.LID.ToNonAD()
		default:
			return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppNotOnWhatsApp)
		}
	}
	if photo {
		// Checked, readied and uploaded before anything is reserved: an
		// upload shows nobody anything, and a failed one leaves the key
		// unused, so the phone may try again with it.
		rp, err := s.preparePhotoSend(ctx, lc, req.JPEG, text)
		if err != nil {
			return contract.WhatsAppBridgeSent{}, err
		}
		r.photo = rp
	}
	waID, err := lc.adapter.GenerateMessageID()
	if err != nil {
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	r.waID = waID
	if !lc.gate.tryBeginSend() {
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppCannotSend)
	}
	// The lookup may have taken seconds: decide again with the slot held.
	if err := s.stillDispatchable(lc); err != nil {
		lc.gate.endSend()
		return contract.WhatsAppBridgeSent{}, err
	}
	if !s.startWork() {
		lc.gate.endSend()
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	// The reservation must not be cut short by the caller: once it may have
	// committed, the send is decided either way.
	messageID, timer, err := ib.reserve(s.lifeCtx, lc.gen, r)
	if err != nil {
		lc.gate.endSend()
		s.wg.Done()
		return contract.WhatsAppBridgeSent{}, err
	}
	unlock()
	locked = false
	done := make(chan struct{})
	go func() {
		defer s.wg.Done()
		defer close(done)
		defer lc.gate.endSend()
		sctx, cancel := context.WithTimeout(s.lifeCtx, s.bridgeSendTimeout)
		var res ProtocolSendResult
		var serr error
		group := r.target.kind == contract.WhatsAppChatGroup
		switch {
		case r.photo != nil && group:
			res, serr = lc.adapter.SendGroupPhoto(sctx, r.target.jid, waID, r.photo.out)
		case r.photo != nil:
			res, serr = lc.adapter.SendDirectPhoto(sctx, r.target.jid, waID, r.photo.out, timer)
		case group:
			res, serr = lc.adapter.SendGroupText(sctx, r.target.jid, waID, text)
		default:
			res, serr = lc.adapter.SendDirectText(sctx, r.target.jid, waID, text, timer)
		}
		cancel()
		ib.completeSend(context.Background(), lc.gen, messageID, res, serr)
	}()
	ack := time.NewTimer(s.sendAckWait)
	defer ack.Stop()
	select {
	case <-done:
	case <-ack.C:
	case <-ctx.Done():
	case <-s.lifeCtx.Done():
	}
	m, ok, err := ib.Message(context.Background(), contract.WhatsAppMessageID(messageID))
	if err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	// Once dispatched, loss of access leaves the outcome uncertain.
	if !ok || s.requireHistory() != nil || ib.generation() != gen {
		return contract.WhatsAppBridgeSent{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	return contract.WhatsAppBridgeSent{Message: m}, nil
}

// bridgeSendLookup reconciles a send by its key. Only a linked session may
// answer, or fence a key it does not know: while unlinked (or mismatched,
// or relinking) it is whatsapp_not_linked and nothing is fenced.
func (s *service) bridgeSendLookup(ctx context.Context, k contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error) {
	gen := s.inbox.generation()
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	unlock, err := s.inbox.lockKey(ctx, k.DeviceID, k.IdempotencyKey)
	if err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	defer unlock()
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	m, err := s.inbox.sendLookup(ctx, k.DeviceID, k.IdempotencyKey, gen)
	if err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	return contract.WhatsAppMessageResponse{Message: m}, nil
}

func (s *service) bridgeLookup(ctx context.Context, l contract.WhatsAppBridgeLookup) (contract.WhatsAppLookupResponse, error) {
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppLookupResponse{}, err
	}
	lc, err := s.dispatchable()
	if err != nil {
		var be *bridgeErr
		if errors.As(err, &be) && be.code == contract.ErrWhatsAppCannotSend {
			return contract.WhatsAppLookupResponse{}, bErr(contract.ErrWhatsAppUnavailable)
		}
		return contract.WhatsAppLookupResponse{}, err
	}
	if err := s.inbox.spendLookup(ctx, lc.gen, l.DeviceID, false); err != nil {
		return contract.WhatsAppLookupResponse{}, err
	}
	lctx, cancel := context.WithTimeout(ctx, lookupTimeout)
	res, err := lc.adapter.LookupPhoneNumber(lctx, l.To)
	cancel()
	if err != nil {
		return contract.WhatsAppLookupResponse{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	if !res.Registered {
		return contract.WhatsAppLookupResponse{OnWhatsApp: false}, nil
	}
	s.learnMappings(ctx, lc.gen, lc.adapter, res.IdentityMappings)
	chat, err := s.inbox.directChatFor(ctx, lc.gen, res.Peer)
	if err != nil {
		return contract.WhatsAppLookupResponse{}, err
	}
	return contract.WhatsAppLookupResponse{OnWhatsApp: true, Chat: chat}, nil
}

// ---------------------------------------------------------------------------
// Typing (best effort, never stored)

// typingReq is one typing state for a chat of one store generation: a
// chat address of an earlier link never reaches the current one.
type typingReq struct {
	gen   uint64
	chat  types.JID
	state contract.WhatsAppTypingState
}

func (s *service) bridgeTyping(ctx context.Context, t contract.WhatsAppBridgeTyping) (struct{}, error) {
	if err := s.requireHistory(); err != nil {
		return struct{}{}, err
	}
	s.inbox.mu.Lock()
	gen := s.inbox.gen
	tgt, err := s.inbox.chatTargetLocked(ctx, string(t.ChatID))
	s.inbox.mu.Unlock()
	if err != nil {
		return struct{}{}, err
	}
	if !tgt.canSend || tgt.jid.IsEmpty() {
		return struct{}{}, nil
	}
	select {
	case s.typingCh <- typingReq{gen: gen, chat: tgt.jid, state: t.State}:
	default: // busy: typing is best effort
	}
	return struct{}{}, nil
}

func (s *service) typingLoop() {
	defer s.wg.Done()
	type target struct {
		gen  uint64
		chat types.JID
	}
	last := map[target]time.Time{}
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	send := func(t target, state ProtocolTypingState) {
		lc, err := s.dispatchable()
		if err != nil || lc.gen != t.gen {
			return // paused, offline, or a chat of an earlier link
		}
		ctx, cancel := context.WithTimeout(s.lifeCtx, 3*time.Second)
		_ = lc.adapter.SendTyping(ctx, t.chat, state)
		cancel()
	}
	for {
		select {
		case <-s.lifeCtx.Done():
			return
		case r := <-s.typingCh:
			now := time.Now()
			gen := s.inbox.generation()
			for k := range last {
				if k.gen != gen {
					delete(last, k) // relinked: nothing of the old link is stopped there
				}
			}
			if r.gen != gen {
				continue
			}
			k := target{r.gen, r.chat}
			if r.state == contract.WhatsAppStopped {
				if _, ok := last[k]; ok {
					delete(last, k)
					send(k, ProtocolTypingPaused)
				}
				continue
			}
			if t, ok := last[k]; ok && now.Sub(t) < contract.WhatsAppTypingRefresh {
				last[k] = now
				continue
			}
			if _, ok := last[k]; !ok && len(last) >= maxTypingTargets {
				continue
			}
			last[k] = now
			send(k, ProtocolTypingComposing)
		case now := <-tick.C:
			for k, t := range last {
				if now.Sub(t) >= contract.WhatsAppTypingTTL {
					delete(last, k)
					send(k, ProtocolTypingPaused)
				}
			}
		}
	}
}

// ---------------------------------------------------------------------------
// Settings, linking and unlinking

func (s *service) bridgeSettings(ctx context.Context, p contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error) {
	s.adminMu.Lock()
	defer s.adminMu.Unlock()
	if err := s.requireLinked(); err != nil {
		return contract.WhatsAppStatus{}, err
	}
	if err := s.inbox.saveSettings(ctx, p.Paused, p.ReadReceipts); err != nil {
		return contract.WhatsAppStatus{}, err
	}
	if p.Paused != nil {
		s.setPaused(*p.Paused)
	}
	s.wakeWorker()
	return s.bridgeStatus(ctx)
}

// setPaused stops or restarts Link's WhatsApp connection. Pausing
// disconnects at once: a send in progress may end uncertain, nothing new
// is sent, received or marked read until a phone resumes.
func (s *service) setPaused(paused bool) {
	s.mu.Lock()
	if s.paused == paused {
		s.mu.Unlock()
		return
	}
	s.paused = paused
	cli := s.client
	if paused {
		if s.paired && (s.state == StateReady || s.state == StateConnecting) {
			s.state = StateDisconnected
		}
		s.notifyLocked()
		s.mu.Unlock()
		if cli != nil {
			cli.Disconnect()
		}
		_ = s.inbox.failQueued(s.lifeCtx, contract.WhatsAppFailurePaused)
		s.inbox.clearTyping()
		return
	}
	if s.paired && (s.state == StateDisconnected || s.state == StateConnecting || s.state == StateBlocked) {
		s.state = StateConnecting
		s.ensureReconnectLoopLocked()
		s.wakeReconnect()
	}
	s.notifyLocked()
	s.mu.Unlock()
}

func (s *service) bridgeLink(ctx context.Context) (contract.WhatsAppLinkCode, error) {
	s.adminMu.Lock()
	defer s.adminMu.Unlock()
	if ws := s.linkState(); ws.Linked() {
		return contract.WhatsAppLinkCode{}, bErr(contract.ErrWhatsAppAlreadyLinked)
	}
	lctx, cancel := context.WithTimeout(ctx, linkWait)
	defer cancel()
	code, expires, err := s.currentQRCode(lctx, contract.WhatsAppLinkCodeMargin)
	if err != nil {
		var ae *apiError
		if errors.As(err, &ae) {
			s.mu.Lock()
			paired := s.paired
			s.mu.Unlock()
			if ae.Code == ErrCodeAlreadyPaired || (ae.Code == ErrCodeAccountMismatch && paired) {
				return contract.WhatsAppLinkCode{}, bErr(contract.ErrWhatsAppAlreadyLinked)
			}
		}
		return contract.WhatsAppLinkCode{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	return contract.WhatsAppLinkCode{Code: code, ExpiresAt: expires.UTC()}, nil
}

// bridgeUnlink logs this linked device out of WhatsApp where Link can
// reach it, then deletes its session keys and the inbox in any case.
func (s *service) bridgeUnlink(ctx context.Context) (contract.WhatsAppUnlinkResponse, error) {
	s.adminMu.Lock()
	defer s.adminMu.Unlock()
	st, err := s.bridgeStatus(ctx)
	if err != nil {
		return contract.WhatsAppUnlinkResponse{}, err
	}
	if !st.State.CanUnlink() {
		return contract.WhatsAppUnlinkResponse{}, bErr(contract.ErrWhatsAppNotLinked)
	}
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return contract.WhatsAppUnlinkResponse{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	s.unlinking = true
	cli, gate, state, paired := s.client, s.gate, s.state, s.paired
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		s.unlinking = false
		s.mu.Unlock()
	}()
	// From here the history is the link's no more, whatever follows.
	s.inbox.retire(s.lifeCtx, false)
	remoteRemoved := st.State == contract.WhatsAppLoggedOut
	if !remoteRemoved && paired && cli != nil && state != StateBlocked && state != StateAccountMismatch {
		remoteRemoved = s.remoteLogout(ctx, cli, gate)
	}
	// Whatever WhatsApp said: this device's keys and its inbox go now. The
	// new client takes over first, so no callback of the old one applies.
	s.mu.Lock()
	old := s.client
	s.paired = false
	s.paused = false
	s.state = StateUnpaired
	s.readySince = time.Time{}
	s.resetSocket = false
	s.syncUntil = time.Time{}
	s.attachClientLocked(s.store.NewDevice())
	s.notifyLocked()
	s.mu.Unlock()
	if old != nil {
		old.Disconnect()
		markClientDeleted(old)
	}
	delErr := s.deleteStoredDevices(s.lifeCtx)
	if err := s.inbox.purge(s.lifeCtx, false); err != nil {
		return contract.WhatsAppUnlinkResponse{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	if delErr != nil {
		return contract.WhatsAppUnlinkResponse{}, bErr(contract.ErrWhatsAppUnavailable)
	}
	out, err := s.bridgeStatus(ctx)
	if err != nil {
		return contract.WhatsAppUnlinkResponse{}, err
	}
	return contract.WhatsAppUnlinkResponse{Status: out, RemoteRemoved: remoteRemoved}, nil
}

// remoteLogout asks WhatsApp to remove this linked device, connecting
// briefly first when paused or disconnected. It reports WhatsApp's
// confirmation.
func (s *service) remoteLogout(ctx context.Context, cli waClient, gate *clientGate) bool {
	a, err := newProtocolAdapterFromClient(cli, s.identity, true, s.now)
	if err != nil {
		return false
	}
	// Whatsmeow ties the socket (and its readers) to the context its dial
	// was given: that context lives until the logout has its answer. Only
	// the dial and the login are bounded by unlinkConnectWait.
	connCtx, connCancel := context.WithCancel(s.lifeCtx)
	defer connCancel()
	if !cli.IsConnected() || !cli.IsLoggedIn() {
		wait, cancel := context.WithTimeout(s.lifeCtx, unlinkConnectWait)
		if gate.beginConnect(wait) == nil {
			// A send it waited for may have ended in a relink or a close.
			s.mu.Lock()
			still := !s.closed && s.unlinking && s.client == cli
			s.mu.Unlock()
			if still {
				stopDial := context.AfterFunc(wait, connCancel)
				err := cli.ConnectContext(connCtx)
				if stopDial() && (err == nil || errors.Is(err, whatsmeow.ErrAlreadyConnected)) {
					for wait.Err() == nil && !cli.IsLoggedIn() {
						select {
						case <-wait.Done():
						case <-time.After(50 * time.Millisecond):
						}
					}
				}
			}
			gate.endConnect()
		}
		cancel()
	}
	lctx, cancel := context.WithTimeout(s.lifeCtx, unlinkLogoutWait)
	defer cancel()
	return a.LogoutLinkedDevice(lctx) == nil
}

func (s *service) deleteStoredDevices(ctx context.Context) error {
	devs, err := s.store.GetAllDevices(ctx)
	if err != nil {
		return err
	}
	for _, d := range devs {
		if d.Deleted {
			continue
		}
		if err := s.store.container.DeleteDevice(ctx, d); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
	}
	return nil
}

// ---------------------------------------------------------------------------
// Background work: read receipts, group metadata, retention, syncing

func (s *service) wakeWorker() {
	select {
	case s.workWake <- struct{}{}:
	default:
	}
}

func (s *service) workerLoop() {
	defer s.wg.Done()
	tick := time.NewTicker(workerTick)
	defer tick.Stop()
	lastSweep := time.Time{}
	retry := map[types.JID]groupRetry{}
	for {
		now := time.Now()
		if now.Sub(lastSweep) >= sweepEvery {
			lastSweep = now
			_ = s.inbox.sweep(s.lifeCtx)
		}
		s.recoverHistory()
		_ = s.inbox.expireDue(s.lifeCtx)
		s.inbox.expireTyping()
		s.expireSyncing()
		s.sendReadReceipts()
		s.refreshGroups(retry)
		select {
		case <-s.lifeCtx.Done():
			return
		case <-tick.C:
		case <-s.workWake:
		}
	}
}

type groupRetry struct {
	next  time.Time
	delay time.Duration
}

// recoverHistory finishes a purge that failed (a database error), then
// binds the store to the current link. Until then no history is served.
func (s *service) recoverHistory() {
	// A logout may still be using the old socket. Its caller owns the
	// purge until the remote logout has returned and the keys are gone.
	if !s.inbox.isSealed() || !s.adminMu.TryLock() {
		return
	}
	defer s.adminMu.Unlock()
	if done, err := s.inbox.retryPurge(s.lifeCtx); err != nil || !done {
		return
	}
	s.inbox.mu.Lock()
	defer s.inbox.mu.Unlock()
	s.mu.Lock()
	cli, paired, state := s.client, s.paired, s.state
	s.mu.Unlock()
	if cli == nil || !paired || state == StateAccountMismatch || state == StateLoggedOut {
		return
	}
	if jid := cli.GetJID(); s.identity.MatchesJID(jid) {
		_, _ = s.inbox.adoptAccountLocked(s.lifeCtx, jid.String())
	}
}

func (s *service) expireSyncing() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.syncUntil.IsZero() && !s.now().Before(s.syncUntil) {
		s.syncUntil = time.Time{}
		s.notifyLocked()
	}
}

// sendReadReceipts passes reads on to WhatsApp: blue ticks while
// ReadReceipts is on, else to the owner's own devices only.
func (s *service) sendReadReceipts() {
	lc, err := s.dispatchable()
	if err != nil {
		return
	}
	items, gen, err := s.inbox.pendingReads(s.lifeCtx, receiptBatch)
	if err != nil || len(items) == 0 || gen != lc.gen {
		return
	}
	mayNotify := func(public bool) bool {
		_, enabled := s.inbox.settings()
		return public && enabled
	}
	now := s.now()
	var done []string
	type key struct {
		kind   contract.WhatsAppChatKind
		chat   types.JID
		public bool
	}
	groups := map[key][]readItem{}
	var order []key
	for _, it := range items {
		if it.chat.IsEmpty() || (it.kind == contract.WhatsAppChatGroup && it.sender.IsEmpty()) {
			done = append(done, it.messageID)
			continue
		}
		k := key{it.kind, it.chat, it.public}
		if _, ok := groups[k]; !ok {
			order = append(order, k)
		}
		groups[k] = append(groups[k], it)
	}
	settle := func(err error, its []readItem) {
		if err == nil {
			for _, it := range its {
				done = append(done, it.messageID)
			}
			return
		}
		// A request WhatsApp can never take is dropped; others wait.
		if pe, ok := asProtocolError(err); ok && (pe.Code == protoErrInvalidTarget || pe.Code == protoErrInvalidMessage) {
			for _, it := range its {
				done = append(done, it.messageID)
			}
		}
	}
	for _, k := range order {
		its := groups[k]
		if k.kind == contract.WhatsAppChatGroup {
			var ritems []ProtocolMarkReadItem
			bySender := map[types.JID][]readItem{}
			for _, it := range its {
				ritems = append(ritems, ProtocolMarkReadItem{MessageID: it.waID, Sender: it.sender})
				bySender[it.sender.ToNonAD()] = append(bySender[it.sender.ToNonAD()], it)
			}
			reqs, err := BuildGroupMarkReadRequests(k.chat, ritems, now, k.public)
			if err != nil {
				settle(err, its)
				continue
			}
			for _, req := range reqs {
				ctx, cancel := context.WithTimeout(s.lifeCtx, auxTimeout)
				req.SendReadReceipt = mayNotify(k.public)
				err := lc.adapter.MarkRead(ctx, req)
				cancel()
				settle(err, bySender[req.Sender])
			}
			continue
		}
		ids := make([]types.MessageID, 0, len(its))
		for _, it := range its {
			ids = append(ids, it.waID)
		}
		ctx, cancel := context.WithTimeout(s.lifeCtx, auxTimeout)
		err := lc.adapter.MarkRead(ctx, ProtocolMarkReadRequest{Chat: k.chat, MessageIDs: ids, Timestamp: now, SendReadReceipt: mayNotify(k.public)})
		cancel()
		settle(err, its)
	}
	s.inbox.clearPendingReads(s.lifeCtx, gen, done)
}

// refreshGroups learns the names, sizes and send rights of groups whose
// metadata Link does not have, a few at a time and with backoff.
func (s *service) refreshGroups(retry map[types.JID]groupRetry) {
	lc, err := s.dispatchable()
	if err != nil {
		return
	}
	jids, err := s.inbox.groupsWithoutMeta(s.lifeCtx, 50)
	if err != nil {
		return
	}
	now := time.Now()
	n := 0
	for _, j := range jids {
		if r, ok := retry[j]; ok && now.Before(r.next) {
			continue
		}
		if n == groupMetaPerTick {
			break
		}
		n++
		ctx, cancel := context.WithTimeout(s.lifeCtx, auxTimeout)
		meta, err := lc.adapter.GetGroupMetadata(ctx, j)
		cancel()
		gm := groupMeta{name: meta.Name, members: meta.ParticipantCount, canSend: meta.CanSend, known: true, timer: groupTimer(meta)}
		if err != nil {
			pe, _ := asProtocolError(err)
			if pe == nil || (pe.Code != protoErrNotGroupMember && pe.Code != protoErrGroupNotFound) {
				r := retry[j]
				r.delay = nextBackoff(r.delay, groupRetryMinDelay, groupRetryMaxDelay)
				r.next = now.Add(r.delay)
				retry[j] = r
				continue
			}
			gm = groupMeta{known: true}
		}
		delete(retry, j)
		s.learnMappings(s.lifeCtx, lc.gen, lc.adapter, meta.IdentityMappings)
		_ = s.inbox.applyGroup(s.lifeCtx, lc.gen, j, gm, false)
	}
	if len(retry) > 256 {
		for j := range retry {
			delete(retry, j)
		}
	}
}
