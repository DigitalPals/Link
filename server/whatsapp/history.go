package main

import (
	"bytes"
	"cmp"
	"compress/zlib"
	"context"
	"errors"
	"io"
	"slices"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

const (
	historyPageSize   = 50
	maxHistoryBlob    = 16 << 20
	maxHistoryDecoded = 64 << 20
)

type historyClient interface {
	requestHistory(context.Context, *types.MessageInfo) error
	downloadHistory(context.Context, *waE2E.HistorySyncNotification) ([]byte, error)
}

func (c *realWAClient) requestHistory(ctx context.Context, anchor *types.MessageInfo) error {
	msg := recentHistoryRequest()
	if anchor != nil {
		msg = c.cli.BuildHistorySyncRequest(anchor, historyPageSize)
	}
	_, err := c.cli.SendPeerMessage(ctx, msg)
	return err
}

// Ask for recent conversations even on an existing pairing that missed
// its original bootstrap. The primary decides what it can provide.
func recentHistoryRequest() *waE2E.Message {
	return &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
		Type: waE2E.ProtocolMessage_PEER_DATA_OPERATION_REQUEST_MESSAGE.Enum(),
		PeerDataOperationRequestMessage: &waE2E.PeerDataOperationRequestMessage{
			PeerDataOperationRequestType: waE2E.PeerDataOperationRequestType_RECENT_CONVERSATIONS_ON_DEMAND_REQUEST.Enum(),
			RecentConversationsOnDemandRequest: &waE2E.PeerDataOperationRequestMessage_RecentConversationsOnDemandRequest{
				ConversationCount: proto.Uint32(50), MessagesPerConversation: proto.Uint32(historyPageSize),
			},
		},
	}}
}

func (c *realWAClient) downloadHistory(ctx context.Context, n *waE2E.HistorySyncNotification) ([]byte, error) {
	return c.cli.Download(ctx, n)
}

type historyJob struct {
	source       waClient
	gen          uint64
	notification *waE2E.HistorySyncNotification
	data         *waHistorySync.HistorySync
}

type historySyncer struct {
	jobs  chan historyJob
	mu    sync.Mutex
	pages map[contract.WhatsAppChatID]*historyPageWait
}

type historyPageWait struct {
	anchor string
	until  time.Time
	done   chan struct{}
}

func newHistorySyncer() historySyncer {
	return historySyncer{jobs: make(chan historyJob, 32), pages: make(map[contract.WhatsAppChatID]*historyPageWait)}
}

// The dispatch callback must not wait on a network operation or an import.
func (s *service) queueHistory(source waClient, gen uint64, n *waE2E.HistorySyncNotification, data *waHistorySync.HistorySync) {
	if n != nil {
		switch n.GetSyncType() {
		case waE2E.HistorySyncType_INITIAL_BOOTSTRAP, waE2E.HistorySyncType_RECENT, waE2E.HistorySyncType_FULL,
			waE2E.HistorySyncType_ON_DEMAND, waE2E.HistorySyncType_RECENT_CONVERSATIONS_ON_DEMAND:
		default:
			return
		}
		if n.GetFileLength() > maxHistoryBlob || len(n.GetInitialHistBootstrapInlinePayload()) > maxHistoryBlob {
			return
		}
	}
	select {
	case s.history.jobs <- historyJob{source, gen, n, data}:
	default: // bounded backlog, later on-demand requests can fill gaps
	}
}

// Decode only the history payload. The library's automatic importer also
// writes unrelated account settings and message secrets to the device store.
func decodeHistory(blob []byte) *waHistorySync.HistorySync {
	if len(blob) > maxHistoryBlob {
		return nil
	}
	r, err := zlib.NewReader(bytes.NewReader(blob))
	if err != nil {
		return nil
	}
	defer r.Close()
	raw, err := io.ReadAll(io.LimitReader(r, maxHistoryDecoded+1))
	if err != nil || len(raw) > maxHistoryDecoded {
		return nil
	}
	var data waHistorySync.HistorySync
	if proto.Unmarshal(raw, &data) != nil {
		return nil
	}
	return &data
}

func (s *service) historyLoop() {
	defer s.wg.Done()
	tick := time.NewTicker(workerTick)
	defer tick.Stop()
	var nextTry time.Time
	var lastGen uint64
	for {
		select {
		case <-s.lifeCtx.Done():
			return
		case job := <-s.history.jobs:
			s.importHistory(job)
		case <-tick.C:
			gen := s.inbox.generation()
			if gen != lastGen || time.Now().After(nextTry) {
				lastGen = gen
				nextTry = time.Now().Add(s.requestRecent(gen))
			}
		}
	}
}

// One recent-conversations request per inbox epoch, including existing
// installations. Persist the epoch only after WhatsApp accepts the request.
func (s *service) requestRecent(gen uint64) time.Duration {
	lc, err := s.dispatchable()
	if err != nil || lc.gen != gen || s.requireHistory() != nil {
		return workerTick
	}
	ib := s.inbox
	ib.mu.Lock()
	epoch := ib.epoch
	requested, err := getMeta(s.lifeCtx, ib.db, "recent_history_epoch")
	ib.mu.Unlock()
	if err != nil {
		return time.Minute
	}
	if requested == epoch {
		return time.Hour
	}
	ctx, cancel := context.WithTimeout(s.lifeCtx, auxTimeout)
	defer cancel()
	if s.sendHistoryRequest(ctx, lc, nil) != nil {
		return time.Minute
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(s.lifeCtx, gen)
	if err != nil {
		return time.Minute
	}
	defer t.rollback()
	if setMeta(s.lifeCtx, t.tx, "recent_history_epoch", epoch) != nil || t.commit() != nil {
		return time.Minute
	}
	return time.Hour
}

func (s *service) sendHistoryRequest(ctx context.Context, lc liveClient, anchor *types.MessageInfo) error {
	client, ok := lc.cli.(historyClient)
	if !ok || !lc.gate.tryBeginSend() {
		return errors.New("history unavailable")
	}
	defer lc.gate.endSend()
	if err := s.stillDispatchable(lc); err != nil {
		return err
	}
	return client.requestHistory(ctx, anchor)
}

func (s *service) importHistory(job historyJob) {
	ctx := s.lifeCtx
	if !s.historyCurrent(job) {
		return
	}
	a, err := newProtocolAdapterFromClient(job.source, s.identity, true, s.now)
	if err != nil {
		return
	}
	data := job.data
	if n := job.notification; n != nil {
		blob := n.GetInitialHistBootstrapInlinePayload()
		if blob == nil {
			client, ok := job.source.(historyClient)
			if !ok || n.GetDirectPath() == "" {
				return
			}
			dctx, stop := context.WithTimeout(ctx, 30*time.Second)
			blob, err = client.downloadHistory(dctx, n)
			stop()
			if err != nil {
				return
			}
		}
		data = decodeHistory(blob)
	}
	if data == nil || !s.historyCurrent(job) {
		return
	}
	switch data.GetSyncType() {
	case waHistorySync.HistorySync_INITIAL_BOOTSTRAP, waHistorySync.HistorySync_RECENT, waHistorySync.HistorySync_FULL,
		waHistorySync.HistorySync_ON_DEMAND, waHistorySync.HistorySync_RECENT_CONVERSATIONS_ON_DEMAND:
	default:
		return
	}
	// ParseWebMessage needs just our own identity. Use the same immutable
	// snapshot as live callbacks, never the device being deleted by logout.
	own := a.client.GetJID()
	parser := &whatsmeow.Client{Store: &store.Device{ID: &own, LID: a.client.GetLID()}}
	for _, m := range data.GetPhoneNumberToLidMappings() {
		if ctx.Err() != nil || !s.historyCurrent(job) {
			return
		}
		s.historyMapping(ctx, job.gen, a, m.GetPnJID(), m.GetLidJID())
	}
	var inserted int
	for _, conv := range data.GetConversations() {
		if !s.historyCurrent(job) {
			return
		}
		jid, err := types.ParseJID(conv.GetID())
		if err != nil || !isValidChatJID(jid) || conv.GetLocked() || conv.GetAcp2HistoryWithheld() || conv.GetTerminated() {
			continue
		}
		if jid.Server == types.HiddenUserServer {
			s.historyMapping(ctx, job.gen, a, conv.GetPnJID(), jid.String())
		} else if jid.Server == types.DefaultUserServer {
			s.historyMapping(ctx, job.gen, a, jid.String(), conv.GetLidJID())
		}
		// Batches normally arrive newest first. Preserve WhatsApp's order
		// within a second when assigning the immutable arrival sequence.
		messages := slices.Clone(conv.GetMessages())
		slices.SortStableFunc(messages, func(x, y *waHistorySync.HistorySyncMsg) int {
			if c := cmp.Compare(x.GetMessage().GetMessageTimestamp(), y.GetMessage().GetMessageTimestamp()); c != 0 {
				return c
			}
			return cmp.Compare(x.GetMsgOrderID(), y.GetMsgOrderID())
		})
		var chat string
		var refreshGroup bool
		for _, item := range messages {
			if ctx.Err() != nil || !s.historyCurrent(job) {
				return
			}
			ev := s.historyMessage(ctx, parser, a, jid, conv, item.GetMessage())
			if ev == nil {
				continue
			}
			meta := messageNames(ctx, a, ev)
			if ev.Chat.Kind == ProtocolChatGroup {
				meta.chatName = conv.GetName()
			}
			id, needMeta, err := s.inbox.applyMessage(ctx, job.gen, ev, meta)
			if err != nil {
				return
			}
			if id != "" {
				chat = id
				inserted++
				// Don't let a large bootstrap exceed the normal store
				// bounds for the entire duration of the import.
				if inserted%500 == 0 && s.inbox.sweep(ctx) != nil {
					return
				}
			}
			refreshGroup = refreshGroup || needMeta
		}
		if refreshGroup {
			s.wakeWorker()
		}
		if chat != "" {
			s.history.finish(contract.WhatsAppChatID(chat))
		}
	}
	_ = s.inbox.sweep(ctx)
}

func (s *service) historyCurrent(job historyJob) bool {
	s.mu.Lock()
	ok := !s.paused && s.client == job.source
	s.mu.Unlock()
	return ok && s.inbox.generation() == job.gen && s.requireHistory() == nil
}

func (s *service) historyMapping(ctx context.Context, gen uint64, a *protocolAdapter, pnText, lidText string) {
	pn, err := types.ParseJID(pnText)
	if err != nil || !isValidDirectPNJID(pn) {
		return
	}
	lid, err := types.ParseJID(lidText)
	if err != nil || !isValidDirectLIDJID(lid) {
		return
	}
	if old, err := a.client.GetPNForLID(ctx, lid); err != nil || (!old.IsEmpty() && old != pn) {
		return
	}
	if old, err := a.client.GetLIDForPN(ctx, pn); err != nil || (!old.IsEmpty() && old != lid) {
		return
	}
	s.learnMappings(ctx, gen, a, []ProtocolIdentityMapping{{PN: pn, LID: lid}})
}

func (s *service) historyMessage(ctx context.Context, parser *whatsmeow.Client, a *protocolAdapter, jid types.JID, conv *waHistorySync.Conversation, m *waWeb.WebMessageInfo) *ProtocolMessageEvent {
	ts := m.GetMessageTimestamp()
	now := s.now()
	if ts < uint64(now.Add(-contract.WhatsAppRetention).Unix()) || ts > uint64(now.Add(time.Minute).Unix()) ||
		m.GetMessage() == nil || m.GetMessageStubType() != 0 || m.GetRevokeMessageTimestamp() != 0 || !isValidProtocolMessageID(m.GetKey().GetID()) {
		return nil
	}
	e, err := parser.ParseWebMessage(jid, m)
	if err != nil {
		return nil
	}
	raw, _ := a.ExtractEvent(ctx, e)
	ev, ok := raw.(*ProtocolMessageEvent)
	if !ok || ev.Chat.RawJID.ToNonAD() != jid.ToNonAD() {
		return nil
	}
	// Historical envelopes can carry expiration outside the message.
	// Use the earliest known deadline and never start a fresh timer now.
	duration := ev.Content.EphemeralExpirationSeconds
	for _, d := range []uint32{m.GetEphemeralDuration(), conv.GetEphemeralExpiration(), conv.GetAfterReadDuration()} {
		if d > 0 && (duration == 0 || d < duration) {
			duration = d
		}
	}
	end := m.GetEphemeralExpirationTimestamp()
	if start := m.GetEphemeralStartTimestamp(); start > 0 && start < ts && duration > 0 {
		if expiry := start + uint64(duration); end == 0 || expiry < end {
			end = expiry
		}
	}
	if end != 0 {
		if end <= ts || end <= uint64(now.Unix()) {
			return nil
		}
		if end-ts <= uint64(^uint32(0)) && (duration == 0 || end-ts < uint64(duration)) {
			duration = uint32(end - ts)
		}
	}
	if duration != 0 || m.GetEphemeralStartTimestamp() != 0 {
		ev.Content.IsEphemeral = true
		ev.Content.EphemeralExpirationSeconds = duration
	}
	return ev
}

// An opaque cursor can request history only at the actual oldest row of
// this chat. No WhatsApp address or protocol message ID comes from a phone.
func (ib *inbox) historyAnchor(ctx context.Context, gen uint64, chat contract.WhatsAppChatID, before contract.WhatsAppPageCursor) *types.MessageInfo {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.sealed || ib.gen != gen || !before.At.After(ib.now().Add(-contract.WhatsAppRetention)) {
		return nil
	}
	var info types.MessageInfo
	var raw, id string
	var ms, seq int64
	err := ib.db.QueryRowContext(ctx, `SELECT message_id, created_ms, created_seq, raw_chat, wa_id, from_me
		FROM link_wa_message WHERE chat_id = ? AND status NOT IN ('failed','sending','queued','uncertain')
		ORDER BY created_ms, created_seq LIMIT 1`, string(chat)).Scan(&id, &ms, &seq, &raw, &info.ID, &info.IsFromMe)
	if err != nil || id != before.ID || ms != before.At.UnixMilli() || seq != before.CreatedSeq || !isValidProtocolMessageID(info.ID) {
		return nil
	}
	info.Chat, err = types.ParseJID(raw)
	if err != nil || !isValidChatJID(info.Chat) {
		return nil
	}
	info.Timestamp = before.At
	return &info
}

func (h *historySyncer) begin(chat contract.WhatsAppChatID, anchor string) (*historyPageWait, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	for id, req := range h.pages {
		if now.After(req.until) {
			delete(h.pages, id)
		}
	}
	if req := h.pages[chat]; req != nil && req.anchor == anchor {
		return req, false
	}
	req := &historyPageWait{anchor, now.Add(15 * time.Second), make(chan struct{})}
	h.pages[chat] = req
	return req, true
}

func (h *historySyncer) finish(chat contract.WhatsAppChatID) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if req := h.pages[chat]; req != nil {
		select {
		case <-req.done:
		default:
			close(req.done)
		}
	}
}

// A local page never waits for the Fold. At the boundary the app can pass
// history_before back as before. Wait briefly for the asynchronous batch,
// then read the same page again. Late batches still arrive through changes.
func (s *service) historyPage(ctx context.Context, p contract.WhatsAppBridgePage, before *contract.WhatsAppPageCursor, out contract.WhatsAppMessagesResponse) (contract.WhatsAppMessagesResponse, error) {
	if !p.ArrivalOrder || out.NextBefore != "" || (before != nil && before.CreatedSeq == 0) {
		return out, nil
	}
	gen := s.inbox.generation()
	if len(out.Messages) == 0 && before != nil {
		lc, err := s.dispatchable()
		if err != nil || lc.gen != gen {
			return out, nil
		}
		anchor := s.inbox.historyAnchor(ctx, gen, p.ChatID, *before)
		if anchor != nil {
			wait, cancel := context.WithTimeout(ctx, auxTimeout)
			defer cancel()
			req, first := s.history.begin(p.ChatID, before.ID)
			if first && s.sendHistoryRequest(wait, lc, anchor) != nil {
				s.history.finish(p.ChatID)
			}
			select {
			case <-req.done:
			case <-wait.Done():
			case <-s.lifeCtx.Done():
			}
		}
		if err := s.requireHistory(); err != nil {
			return contract.WhatsAppMessagesResponse{}, err
		}
		var ok bool
		out, ok, err = s.inbox.Messages(ctx, p.ChatID, p.Limit, before, true)
		if err != nil {
			return out, err
		}
		if !ok {
			return out, bErr(contract.ErrNotFound)
		}
	}
	// Keep the cursor even while paused or offline. Apps can continue
	// when the connection resumes, without reopening the chat.
	if out.NextBefore == "" && len(out.Messages) > 0 {
		last := out.Messages[len(out.Messages)-1]
		c := contract.WhatsAppPageCursor{At: last.CreatedAt, ID: string(last.MessageID), CreatedSeq: last.CreatedSeq}
		if s.inbox.historyAnchor(ctx, gen, p.ChatID, c) != nil {
			out.HistoryBefore = c.String()
		}
	}
	return out, nil
}
