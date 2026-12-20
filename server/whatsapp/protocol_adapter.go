package main

import (
	"context"
	"errors"
	"strings"
	"time"
	"unicode/utf8"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
)

// asProtocolMessenger checks whether cli implements the optional waMessenger
// interface without breaking minimal waClient test fakes.
func asProtocolMessenger(cli waClient) (waMessenger, bool) {
	if cli == nil {
		return nil, false
	}
	m, ok := cli.(waMessenger)
	return m, ok
}

type protocolAdapterOptions struct {
	client      waMessenger
	identity    accountIdentity
	hasIdentity bool
	now         func() time.Time
}

// protocolAdapter wraps a waMessenger with strict target filtering, read-only
// event extraction, group send permission checks, receipt semantics, and
// sanitized errors. It holds only immutable fields and is safe for concurrent
// use across goroutines.
type protocolAdapter struct {
	client      waMessenger
	identity    accountIdentity
	hasIdentity bool
	now         func() time.Time
}

func newProtocolAdapter(opts protocolAdapterOptions) *protocolAdapter {
	nowFn := opts.now
	if nowFn == nil {
		nowFn = time.Now
	}
	return &protocolAdapter{
		client:      opts.client,
		identity:    opts.identity,
		hasIdentity: opts.hasIdentity,
		now:         nowFn,
	}
}

func newProtocolAdapterFromClient(
	cli waClient,
	identity accountIdentity,
	hasIdentity bool,
	now func() time.Time,
) (*protocolAdapter, error) {
	m, ok := asProtocolMessenger(cli)
	if !ok {
		return nil, newProtocolError(protoErrUnsupportedClient, true)
	}
	return newProtocolAdapter(protocolAdapterOptions{
		client:      m,
		identity:    identity,
		hasIdentity: hasIdentity,
		now:         now,
	}), nil
}

// ExtractEvent converts a raw whatsmeow event into a typed internal protocol
// event using strictly local (non-network) store lookups.
func (a *protocolAdapter) ExtractEvent(ctx context.Context, rawEvt any) (ProtocolEvent, bool) {
	if a == nil {
		return extractProtocolEvent(ctx, nil, time.Now, rawEvt)
	}
	return extractProtocolEvent(ctx, a.client, a.now, rawEvt)
}

// GenerateMessageID generates a fresh Whatsmeow message ID for the caller to
// persist before calling SendDirectText, SendDirectTextByE164, or SendGroupText.
func (a *protocolAdapter) GenerateMessageID() (types.MessageID, error) {
	if a == nil || a.client == nil {
		return "", newProtocolError(protoErrUnsupportedClient, true)
	}
	id := a.client.GenerateMessageID()
	if !isValidProtocolMessageID(id) {
		return "", newProtocolError(protoErrInvalidMessage, true)
	}
	return id, nil
}

// OwnIdentity returns the locally stored PN/LID identity of the linked account
// without touching the network.
func (a *protocolAdapter) OwnIdentity(ctx context.Context) (ProtocolPeerIdentity, bool) {
	if a == nil || a.client == nil || a.client.IsStoreDeleted() {
		return ProtocolPeerIdentity{}, false
	}
	if ctx == nil {
		ctx = context.Background()
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, a.client)
	primary := ownPN
	if primary.IsEmpty() {
		primary = ownLID
	}
	if primary.IsEmpty() {
		return ProtocolPeerIdentity{}, false
	}
	peer, _, ok := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, primary, ownPN, ownLID)
	return peer, ok
}

// ResolveLocalIdentity resolves a direct peer JID (PN or LID) against the local
// whatsmeow LID store without performing any network call.
func (a *protocolAdapter) ResolveLocalIdentity(ctx context.Context, jid types.JID) (ProtocolPeerIdentity, error) {
	if a == nil || a.client == nil {
		return ProtocolPeerIdentity{}, newProtocolError(protoErrUnsupportedClient, true)
	}
	if !isValidDirectUserJID(jid) {
		return ProtocolPeerIdentity{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return ProtocolPeerIdentity{}, classifyAuxError(err, protoErrStoreFailed)
	}
	nonAD := jid.ToNonAD()
	var alt types.JID
	var err error
	if nonAD.Server == types.HiddenUserServer {
		alt, err = a.client.GetPNForLID(ctx, nonAD)
	} else {
		alt, err = a.client.GetLIDForPN(ctx, nonAD)
	}
	if err != nil {
		return ProtocolPeerIdentity{}, classifyAuxError(err, protoErrStoreFailed)
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, a.client)
	peer, _, ok := resolvePeerIdentity(ctx, nil, ownPN, ownLID, nonAD, alt)
	if !ok {
		return ProtocolPeerIdentity{}, newProtocolError(protoErrInvalidTarget, true)
	}
	return peer, nil
}

// LookupLocalContact reads locally cached contact/profile names for jid and its
// locally known PN/LID alias without touching the network.
func (a *protocolAdapter) LookupLocalContact(ctx context.Context, jid types.JID) (ProtocolContactName, error) {
	if a == nil || a.client == nil {
		return ProtocolContactName{}, newProtocolError(protoErrUnsupportedClient, true)
	}
	if !isValidDirectUserJID(jid) {
		return ProtocolContactName{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if ctx == nil {
		ctx = context.Background()
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, a.client)
	peer, _, ok := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, jid)
	if !ok {
		return ProtocolContactName{}, newProtocolError(protoErrInvalidTarget, true)
	}
	return lookupLocalContactName(ctx, a.client, peer)
}

// StoreLIDMapping records a validated LID <-> PN mapping in whatsmeow's local
// encrypted store without touching the network.
func (a *protocolAdapter) StoreLIDMapping(ctx context.Context, lid, pn types.JID) error {
	if a == nil || a.client == nil {
		return newProtocolError(protoErrUnsupportedClient, true)
	}
	if a.client.IsStoreDeleted() {
		return newProtocolError(protoErrNotReady, true)
	}
	if !isValidDirectLIDJID(lid) || !isValidDirectPNJID(pn) {
		return newProtocolError(protoErrInvalidTarget, true)
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if err := a.client.PutLIDMapping(ctx, lid.ToNonAD(), pn.ToNonAD()); err != nil {
		if errors.Is(err, store.ErrDeviceDeleted) || errors.Is(err, whatsmeow.ErrClientIsNil) {
			return newProtocolError(protoErrNotReady, true)
		}
		return newProtocolError(protoErrStoreFailed, true)
	}
	return nil
}

func (a *protocolAdapter) ensureReadyForNetwork(ctx context.Context) (ownPN, ownLID types.JID, ownDevice uint16, err error) {
	if a == nil || a.client == nil {
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrUnsupportedClient, true)
	}
	if ctx == nil {
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrInvalidMessage, true)
	}
	if err := ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrTimeout, true)
		}
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrDisconnected, true)
	}
	if a.client.IsStoreDeleted() || !a.client.IsConnected() || !a.client.IsLoggedIn() {
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrNotReady, true)
	}
	rawOwn := a.client.GetJID()
	if !isValidDirectPNJID(rawOwn) {
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrNotReady, true)
	}
	if a.hasIdentity && !a.identity.MatchesJID(rawOwn) {
		return types.EmptyJID, types.EmptyJID, 0, newProtocolError(protoErrAccountMismatch, true)
	}
	ownPN, ownLID, ownDevice = ownAccountJIDs(ctx, a.client)
	return ownPN, ownLID, ownDevice, nil
}

func isValidProtocolMessageID(id types.MessageID) bool {
	if len(id) == 0 || len(id) > maxProtocolMessageIDBytes {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		if c <= 0x20 || c >= 0x7f {
			return false
		}
	}
	return true
}

func isValidOutboundText(text string) bool {
	if len(text) == 0 || len(text) > maxProtocolTextBytes {
		return false
	}
	if !utf8.ValidString(text) {
		return false
	}
	if strings.IndexByte(text, 0) >= 0 {
		return false
	}
	return strings.TrimSpace(text) != ""
}

// SendDirectText sends a single text message with caller-chosen msgID to a
// trusted existing direct WhatsApp target (canonical PN or LID JID). It never
// retries. On uncertain send errors, ProtocolSendResult still preserves any
// resolved chat LID returned by whatsmeow so callers can match late receipts.
func (a *protocolAdapter) SendDirectText(
	ctx context.Context,
	target types.JID,
	msgID types.MessageID,
	text string,
	timer disappearing,
) (ProtocolSendResult, error) {
	if !isValidOutboundDirectJID(target) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if !isValidOutboundText(text) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	return a.sendDirect(ctx, target, msgID, timer, func(ctx context.Context) (whatsmeow.SendResponse, error) {
		return a.client.SendTextMessage(ctx, target, msgID, text, timer)
	})
}

// sendDirect checks a direct send's target and id and the session, then
// makes the one send (a text or a photo).
func (a *protocolAdapter) sendDirect(
	ctx context.Context,
	target types.JID,
	msgID types.MessageID,
	timer disappearing,
	send func(context.Context) (whatsmeow.SendResponse, error),
) (ProtocolSendResult, error) {
	if !isValidOutboundDirectJID(target) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if !isValidProtocolMessageID(msgID) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return ProtocolSendResult{}, err
	}

	resp, sendErr := send(ctx)
	result := a.buildDirectSendResult(ctx, ownPN, ownLID, target, msgID, resp)
	result.Disappearing = timer
	if sendErr != nil {
		pe := classifySendError(sendErr)
		if pe.DefinitePreSend {
			return ProtocolSendResult{}, pe
		}
		return result, pe
	}
	return result, nil
}

// SendDirectTextByE164 validates a strict international E.164 phone number and
// sends a single text message with caller-chosen msgID using SendDirectText.
func (a *protocolAdapter) SendDirectTextByE164(
	ctx context.Context,
	e164 string,
	msgID types.MessageID,
	text string,
	timer disappearing,
) (ProtocolSendResult, error) {
	target, _, ok := parseDirectTargetE164(e164)
	if !ok {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	return a.SendDirectText(ctx, target, msgID, text, timer)
}

func (a *protocolAdapter) buildDirectSendResult(
	ctx context.Context,
	ownPN, ownLID, target types.JID,
	msgID types.MessageID,
	resp whatsmeow.SendResponse,
) ProtocolSendResult {
	resolvedChat := target
	var alts []types.JID
	if !resp.Chat.IsEmpty() {
		rc := resp.Chat.ToNonAD()
		if isValidDirectUserJID(rc) {
			resolvedChat = rc
			if rc.Server != target.Server {
				alts = append(alts, rc)
			}
		}
	}
	chatPeer, chatMaps, _ := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, target, alts...)
	senderPrimary := ownPN
	if !resp.Sender.IsEmpty() && isValidDirectUserJID(resp.Sender) {
		senderPrimary = resp.Sender.ToNonAD()
	}
	senderPeer, senderMaps, _ := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, senderPrimary, ownPN, ownLID)
	mappings := appendUniqueMappings(nil, chatMaps...)
	mappings = appendUniqueMappings(mappings, senderMaps...)

	outID := msgID
	if resp.ID != "" {
		outID = resp.ID
	}
	return ProtocolSendResult{
		MessageID:        outID,
		ServerTimestamp:  utcOrZero(resp.Timestamp),
		RequestedTarget:  target,
		ResolvedChat:     resolvedChat,
		Chat:             buildDirectChatIdentity(chatPeer),
		Sender:           senderPeer,
		IdentityMappings: mappings,
	}
}

// SendGroupText verifies fresh group membership and send permissions via
// GetGroupInfo BEFORE sending a single text message with caller-chosen msgID.
// Any failure during GetGroupInfo or permission validation is guaranteed
// DefinitePreSend=true. It never retries.
func (a *protocolAdapter) SendGroupText(
	ctx context.Context,
	groupJID types.JID,
	msgID types.MessageID,
	text string,
) (ProtocolSendResult, error) {
	if !isValidGroupJID(groupJID) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if !isValidOutboundText(text) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	return a.sendGroup(ctx, groupJID, msgID, func(ctx context.Context, timer disappearing) (whatsmeow.SendResponse, error) {
		return a.client.SendTextMessage(ctx, groupJID, msgID, text, timer)
	})
}

// sendGroup checks a group send's target, id, session and fresh group
// permissions, then makes the one send (a text or a photo) with the
// group's timer.
func (a *protocolAdapter) sendGroup(
	ctx context.Context,
	groupJID types.JID,
	msgID types.MessageID,
	send func(context.Context, disappearing) (whatsmeow.SendResponse, error),
) (ProtocolSendResult, error) {
	if !isValidGroupJID(groupJID) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if !isValidProtocolMessageID(msgID) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return ProtocolSendResult{}, err
	}

	rawGroup, err := a.client.GetGroupInfo(ctx, groupJID)
	if err != nil {
		return ProtocolSendResult{}, classifyGroupLookupError(err)
	}
	meta, ok := extractGroupMetadata(ctx, a.client, ownPN, ownLID, rawGroup)
	if !ok || meta.JID != groupJID {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	if !meta.CanSend {
		return ProtocolSendResult{}, groupDenyProtocolError(meta.CannotSendReason)
	}
	// The group's timer as WhatsApp states it now goes with the text; a
	// group that disappears without a stated timer gets nothing.
	var timer disappearing
	if meta.IsEphemeral {
		if meta.DisappearingTimerSecs == 0 {
			return ProtocolSendResult{}, newProtocolError(protoErrDisappearingUnknown, true)
		}
		timer.Seconds = meta.DisappearingTimerSecs
	}

	resp, sendErr := send(ctx, timer)
	senderPrimary := ownPN
	if !resp.Sender.IsEmpty() && isValidDirectUserJID(resp.Sender) {
		senderPrimary = resp.Sender.ToNonAD()
	}
	senderPeer, senderMaps, _ := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, senderPrimary, ownPN, ownLID)
	mappings := appendUniqueMappings(nil, meta.IdentityMappings...)
	mappings = appendUniqueMappings(mappings, senderMaps...)
	chat, _ := buildGroupChatIdentity(groupJID)
	outID := msgID
	if resp.ID != "" {
		outID = resp.ID
	}
	metaCopy := meta
	result := ProtocolSendResult{
		MessageID:        outID,
		Disappearing:     timer,
		ServerTimestamp:  utcOrZero(resp.Timestamp),
		RequestedTarget:  groupJID,
		ResolvedChat:     groupJID,
		Chat:             chat,
		Sender:           senderPeer,
		Group:            &metaCopy,
		IdentityMappings: mappings,
	}
	if sendErr != nil {
		pe := classifySendError(sendErr)
		if pe.DefinitePreSend {
			return ProtocolSendResult{}, pe
		}
		return result, pe
	}
	return result, nil
}

// MarkRead sends a single atomic WhatsApp read receipt batch.
// When req.SendReadReceipt is false (or for self-chat), ReceiptTypeReadSelf is
// sent so own devices clear unread state without sending blue ticks to peers.
// For group chats, req.Sender is required and must be a non-self direct user.
func (a *protocolAdapter) MarkRead(ctx context.Context, req ProtocolMarkReadRequest) error {
	if !isValidOutboundDirectJID(req.Chat) && !isValidGroupJID(req.Chat) {
		return newProtocolError(protoErrInvalidTarget, true)
	}
	ids := deduplicateMessageIDs(req.MessageIDs)
	if len(ids) == 0 {
		return newProtocolError(protoErrInvalidMessage, true)
	}
	for _, id := range ids {
		if !isValidProtocolMessageID(id) {
			return newProtocolError(protoErrInvalidMessage, true)
		}
	}

	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return err
	}

	var sender types.JID
	receiptType := types.ReceiptTypeRead
	if !req.SendReadReceipt {
		receiptType = types.ReceiptTypeReadSelf
	}

	if isValidGroupJID(req.Chat) {
		if !isValidDirectUserJID(req.Sender) {
			return newProtocolError(protoErrInvalidTarget, true)
		}
		if isOwnUserJID(req.Sender, ownPN, ownLID) {
			return newProtocolError(protoErrInvalidTarget, true)
		}
		sender = req.Sender.ToNonAD()
	} else {
		if isOwnUserJID(req.Chat, ownPN, ownLID) {
			receiptType = types.ReceiptTypeReadSelf
		}
		// In direct chats, if caller supplied a Sender it must not point at a
		// different direct peer.
		if !req.Sender.IsEmpty() {
			if !isValidDirectUserJID(req.Sender) {
				return newProtocolError(protoErrInvalidTarget, true)
			}
			chatPeer, _, ok1 := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, req.Chat)
			senderPeer, _, ok2 := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, req.Sender)
			if !ok1 || !ok2 || !peersMatch(chatPeer, senderPeer) {
				return newProtocolError(protoErrInvalidTarget, true)
			}
		}
		sender = types.EmptyJID
	}

	ts := req.Timestamp
	if ts.IsZero() {
		ts = a.now()
	}

	if err := a.client.MarkRead(ctx, ids, ts.UTC(), req.Chat.ToNonAD(), sender, receiptType); err != nil {
		return classifyAuxError(err, protoErrMarkReadFailed)
	}
	return nil
}

// BuildGroupMarkReadRequests partitions multi-author group message IDs into
// deterministic per-sender ProtocolMarkReadRequests, matching WhatsApp's
// requirement that a single group read receipt stanza targets one author.
func BuildGroupMarkReadRequests(
	groupJID types.JID,
	items []ProtocolMarkReadItem,
	ts time.Time,
	sendReadReceipt bool,
) ([]ProtocolMarkReadRequest, error) {
	if !isValidGroupJID(groupJID) {
		return nil, newProtocolError(protoErrInvalidTarget, true)
	}
	if len(items) == 0 {
		return nil, newProtocolError(protoErrInvalidMessage, true)
	}

	var order []types.JID
	bySender := make(map[types.JID][]types.MessageID)
	seenPerSender := make(map[types.JID]map[types.MessageID]struct{})

	for _, item := range items {
		if !isValidProtocolMessageID(item.MessageID) {
			return nil, newProtocolError(protoErrInvalidMessage, true)
		}
		if !isValidDirectUserJID(item.Sender) {
			return nil, newProtocolError(protoErrInvalidTarget, true)
		}
		sender := item.Sender.ToNonAD()
		if _, exists := bySender[sender]; !exists {
			order = append(order, sender)
			seenPerSender[sender] = make(map[types.MessageID]struct{})
		}
		if _, dup := seenPerSender[sender][item.MessageID]; dup {
			continue
		}
		seenPerSender[sender][item.MessageID] = struct{}{}
		bySender[sender] = append(bySender[sender], item.MessageID)
	}

	reqs := make([]ProtocolMarkReadRequest, 0, len(order))
	for _, sender := range order {
		reqs = append(reqs, ProtocolMarkReadRequest{
			Chat:            groupJID,
			Sender:          sender,
			MessageIDs:      bySender[sender],
			Timestamp:       ts,
			SendReadReceipt: sendReadReceipt,
		})
	}
	return reqs, nil
}

// SendTyping sends a text typing state (composing or paused) to an eligible
// direct or group chat.
func (a *protocolAdapter) SendTyping(ctx context.Context, chat types.JID, state ProtocolTypingState) error {
	if !isValidOutboundDirectJID(chat) && !isValidGroupJID(chat) {
		return newProtocolError(protoErrInvalidTarget, true)
	}
	var waState types.ChatPresence
	switch state {
	case ProtocolTypingComposing:
		waState = types.ChatPresenceComposing
	case ProtocolTypingPaused:
		waState = types.ChatPresencePaused
	default:
		return newProtocolError(protoErrInvalidMessage, true)
	}
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return err
	}
	if isOwnUserJID(chat, ownPN, ownLID) {
		return newProtocolError(protoErrInvalidTarget, true)
	}
	if err := a.client.SendChatPresence(ctx, chat.ToNonAD(), waState, types.ChatPresenceMediaText); err != nil {
		return classifyAuxError(err, protoErrPresenceFailed)
	}
	return nil
}

// SetOnlinePresence marks the linked device available or unavailable on
// WhatsApp (available is required by WhatsApp to receive live typing updates).
func (a *protocolAdapter) SetOnlinePresence(ctx context.Context, online bool) error {
	if _, _, _, err := a.ensureReadyForNetwork(ctx); err != nil {
		return err
	}
	state := types.PresenceUnavailable
	if online {
		state = types.PresenceAvailable
	}
	if err := a.client.SendPresence(ctx, state); err != nil {
		return classifyAuxError(err, protoErrPresenceFailed)
	}
	return nil
}

// LookupPhoneNumber checks whether a strict international E.164 phone number is
// registered on WhatsApp and returns its resolved PN/LID identity and verified
// business name without leaking numbers in errors.
func (a *protocolAdapter) LookupPhoneNumber(ctx context.Context, e164 string) (ProtocolPhoneLookupResult, error) {
	targetPN, canonicalE164, ok := parseDirectTargetE164(e164)
	if !ok {
		return ProtocolPhoneLookupResult{}, newProtocolError(protoErrInvalidTarget, true)
	}
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return ProtocolPhoneLookupResult{}, err
	}

	responses, err := a.client.IsOnWhatsApp(ctx, []string{canonicalE164})
	if err != nil {
		return ProtocolPhoneLookupResult{}, classifyAuxError(err, protoErrLookupFailed)
	}
	for _, r := range responses {
		query := strings.TrimSpace(r.Query)
		if query != "" && query != canonicalE164 && query != targetPN.User {
			continue
		}
		if !r.IsIn {
			return ProtocolPhoneLookupResult{
				E164:       canonicalE164,
				Registered: false,
			}, nil
		}
		if r.JID.ToNonAD().IsBot() || r.PhoneNumber.ToNonAD().IsBot() {
			return ProtocolPhoneLookupResult{}, newProtocolError(protoErrInvalidTarget, true)
		}
		alts := make([]types.JID, 0, 2)
		if isValidDirectUserJID(r.JID) {
			alts = append(alts, r.JID)
		}
		if isValidDirectUserJID(r.PhoneNumber) {
			alts = append(alts, r.PhoneNumber)
		}
		peer, mappings, ok := resolvePeerIdentity(ctx, a.client, ownPN, ownLID, targetPN, alts...)
		if !ok {
			return ProtocolPhoneLookupResult{}, newProtocolError(protoErrInvalidTarget, true)
		}
		var businessName string
		if r.VerifiedName != nil && r.VerifiedName.Details != nil {
			businessName = strings.TrimSpace(r.VerifiedName.Details.GetVerifiedName())
		}
		return ProtocolPhoneLookupResult{
			E164:             canonicalE164,
			Registered:       true,
			Peer:             peer,
			BusinessName:     businessName,
			IdentityMappings: mappings,
		}, nil
	}
	return ProtocolPhoneLookupResult{
		E164:       canonicalE164,
		Registered: false,
	}, nil
}

// GetGroupMetadata fetches current WhatsApp group metadata and evaluates
// whether the linked account is an eligible member with send permission.
func (a *protocolAdapter) GetGroupMetadata(ctx context.Context, groupJID types.JID) (ProtocolGroupMetadata, error) {
	if !isValidGroupJID(groupJID) {
		return ProtocolGroupMetadata{}, newProtocolError(protoErrInvalidTarget, true)
	}
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return ProtocolGroupMetadata{}, err
	}
	info, err := a.client.GetGroupInfo(ctx, groupJID)
	if err != nil {
		return ProtocolGroupMetadata{}, classifyGroupLookupError(err)
	}
	meta, ok := extractGroupMetadata(ctx, a.client, ownPN, ownLID, info)
	if !ok {
		return ProtocolGroupMetadata{}, newProtocolError(protoErrLookupFailed, true)
	}
	return meta, nil
}

// ListJoinedGroups fetches the groups the linked account currently participates
// in and evaluates send permissions for each.
func (a *protocolAdapter) ListJoinedGroups(ctx context.Context) ([]ProtocolGroupMetadata, error) {
	ownPN, ownLID, _, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return nil, err
	}
	groups, err := a.client.GetJoinedGroups(ctx)
	if err != nil {
		return nil, classifyAuxError(err, protoErrLookupFailed)
	}
	out := make([]ProtocolGroupMetadata, 0, len(groups))
	for _, g := range groups {
		meta, ok := extractGroupMetadata(ctx, a.client, ownPN, ownLID, g)
		if !ok {
			continue
		}
		out = append(out, meta)
	}
	return out, nil
}

// LogoutLinkedDevice unlinks ONLY this companion linked device (requiring
// Device > 0 and matching configured accountIdentity) via whatsmeow's
// remove-companion-device IQ, disconnecting and deleting only this local
// device record on success. It never retries and never unlinks a mismatched
// account or primary device (Device == 0).
func (a *protocolAdapter) LogoutLinkedDevice(ctx context.Context) error {
	_, _, ownDevice, err := a.ensureReadyForNetwork(ctx)
	if err != nil {
		return err
	}
	if ownDevice == 0 {
		return newProtocolError(protoErrNotLinkedDevice, true)
	}
	if err := a.client.Logout(ctx); err != nil {
		return classifyAuxError(err, protoErrLogoutFailed)
	}
	return nil
}

func groupDenyProtocolError(reason ProtocolGroupSendDenyReason) *protocolError {
	switch reason {
	case ProtocolGroupDenyNotMember:
		return newProtocolError(protoErrNotGroupMember, true)
	case ProtocolGroupDenySuspended:
		return newProtocolError(protoErrGroupSuspended, true)
	case ProtocolGroupDenyAnnounceOnly, ProtocolGroupDenyCommunityParent:
		return newProtocolError(protoErrGroupSendNotAllowed, true)
	default:
		return newProtocolError(protoErrInvalidTarget, true)
	}
}

func classifyGroupLookupError(err error) *protocolError {
	switch {
	case errors.Is(err, whatsmeow.ErrNotInGroup), errors.Is(err, whatsmeow.ErrIQForbidden):
		return newProtocolError(protoErrNotGroupMember, true)
	case errors.Is(err, whatsmeow.ErrGroupNotFound), errors.Is(err, whatsmeow.ErrIQNotFound):
		return newProtocolError(protoErrGroupNotFound, true)
	default:
		return classifyAuxError(err, protoErrLookupFailed)
	}
}

func classifySendError(err error) *protocolError {
	switch {
	case errors.Is(err, whatsmeow.ErrRecipientNotOnWhatsApp):
		return newProtocolError(protoErrRecipientNotOnWhatsApp, true)
	case errors.Is(err, whatsmeow.ErrNoPermissionInGroup):
		return newProtocolError(protoErrGroupSendNotAllowed, true)
	case errors.Is(err, whatsmeow.ErrNotInGroup):
		return newProtocolError(protoErrNotGroupMember, true)
	case errors.Is(err, whatsmeow.ErrGroupNotFound):
		return newProtocolError(protoErrGroupNotFound, true)
	case errors.Is(err, whatsmeow.ErrClientIsNil),
		errors.Is(err, whatsmeow.ErrNotLoggedIn),
		errors.Is(err, store.ErrDeviceDeleted):
		return newProtocolError(protoErrNotReady, true)
	case errors.Is(err, whatsmeow.ErrRecipientADJID),
		errors.Is(err, whatsmeow.ErrUnknownServer),
		errors.Is(err, whatsmeow.ErrBroadcastListUnsupported),
		errors.Is(err, whatsmeow.ErrInvalidInlineBotID):
		return newProtocolError(protoErrInvalidTarget, true)
	case errors.Is(err, whatsmeow.ErrServerReturnedError):
		return newProtocolError(protoErrServerRejected, false)
	default:
		// Any timeout, disconnect, ErrNotConnected (which whatsmeow retryFrame
		// can return after an initial wire write), or unknown transport error
		// leaves delivery uncertain and must never be classified as pre-send.
		return newProtocolError(protoErrSendUncertain, false)
	}
}

func classifyAuxError(err error, fallback protocolErrorCode) *protocolError {
	switch {
	case errors.Is(err, whatsmeow.ErrClientIsNil),
		errors.Is(err, whatsmeow.ErrNotLoggedIn),
		errors.Is(err, store.ErrDeviceDeleted):
		return newProtocolError(protoErrNotReady, true)
	case errors.Is(err, whatsmeow.ErrNotConnected),
		errors.Is(err, whatsmeow.ErrIQDisconnected):
		return newProtocolError(protoErrDisconnected, true)
	case errors.Is(err, whatsmeow.ErrIQTimedOut),
		errors.Is(err, context.DeadlineExceeded):
		return newProtocolError(protoErrTimeout, true)
	case errors.Is(err, context.Canceled):
		return newProtocolError(protoErrDisconnected, true)
	default:
		return newProtocolError(fallback, true)
	}
}
