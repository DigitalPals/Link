package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"errors"
	"strconv"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow/types"
)

// Sends, their durable records, the send and lookup budgets, receipts and
// reads. A send is decided once: its record and its message are committed,
// with the message already "sending", before anything goes to WhatsApp, so
// a crash, a timeout or a lost answer can only leave it sending (uncertain
// after a restart), never ready to go again.

// pendingReceipt is a receipt that arrived for one of Link's own sends
// before the send's result told the store which chat addresses it reached.
type pendingReceipt struct {
	ev *ProtocolReceiptEvent
	at time.Time
}

const pendingReceiptTTL = 2 * time.Minute

// bridgeErr is an answer of the bridge other than 200: a contract error
// code with an optional field and retry time. It never carries personal
// data.
type bridgeErr struct {
	code       contract.ErrorCode
	field      string
	retryAfter int
}

func (e *bridgeErr) Error() string { return string(e.code) }

func bErr(code contract.ErrorCode) *bridgeErr { return &bridgeErr{code: code} }

func bField(field string) *bridgeErr {
	return &bridgeErr{code: contract.ErrInvalidField, field: field}
}

// ---------------------------------------------------------------------------
// Key locks

// lockKey serialises send and send_lookup of one (device, key). It waits
// at most until ctx ends.
func (ib *inbox) lockKey(ctx context.Context, dev contract.DeviceID, key string) (func(), error) {
	name := string(dev) + "\x00" + key
	ib.klMu.Lock()
	kl := ib.keyLocks[name]
	if kl == nil {
		kl = &keyLock{ch: make(chan struct{}, 1)}
		ib.keyLocks[name] = kl
	}
	kl.refs++
	ib.klMu.Unlock()
	drop := func() {
		ib.klMu.Lock()
		kl.refs--
		if kl.refs == 0 {
			delete(ib.keyLocks, name)
		}
		ib.klMu.Unlock()
	}
	select {
	case kl.ch <- struct{}{}:
	case <-ctx.Done():
		drop()
		return nil, bErr(contract.ErrWhatsAppUnavailable)
	}
	return func() {
		<-kl.ch
		drop()
	}, nil
}

// sendDigest binds a send's target and text under the private key, so a
// reused key with another request is recognised without storing either.
// A photo send binds the photo's bytes as well (photoDigest), so neither a
// text with a photo's key nor another photo with it is ever taken for it.
func (ib *inbox) sendDigest(t contract.WhatsAppTarget, text string) []byte {
	return ib.sendDigestOf(t, text, nil)
}

func (ib *inbox) photoDigest(t contract.WhatsAppTarget, text string, jpeg []byte) []byte {
	sum := sha256.Sum256(jpeg)
	return ib.sendDigestOf(t, text, sum[:])
}

func (ib *inbox) sendDigestOf(t contract.WhatsAppTarget, text string, photoSum []byte) []byte {
	m := hmac.New(sha256.New, ib.macKey)
	put := func(s string) {
		var n [8]byte
		binary.BigEndian.PutUint64(n[:], uint64(len(s)))
		_, _ = m.Write(n[:])
		_, _ = m.Write([]byte(s))
	}
	put(sendDigestDomain)
	if t.ChatID != "" {
		put("chat")
		put(string(t.ChatID))
	} else {
		put("to")
		put(t.Number)
	}
	put(text)
	if photoSum != nil {
		put("photo")
		put(string(photoSum))
	}
	return m.Sum(nil)
}

// ---------------------------------------------------------------------------
// Send records

type sendRec struct {
	digest    []byte
	messageID string
	state     string
}

func getSend(ctx context.Context, q queryer, dev contract.DeviceID, key string) (sendRec, bool, error) {
	var r sendRec
	err := q.QueryRowContext(ctx, `SELECT digest, message_id, state FROM link_wa_send WHERE device_id = ? AND idem_key = ?`,
		string(dev), key).Scan(&r.digest, &r.messageID, &r.state)
	if errors.Is(err, sql.ErrNoRows) {
		return r, false, nil
	}
	if err != nil {
		return r, false, newAPIError(500, ErrCodeDatabase)
	}
	return r, true, nil
}

// answerKnownLocked answers a key the store knows: the saved message, or
// why there is none. digest nil skips the request check (send_lookup).
func (ib *inbox) answerKnownLocked(ctx context.Context, r sendRec, digest []byte) (contract.WhatsAppMessage, error) {
	if r.state == sendFenced {
		return contract.WhatsAppMessage{}, bErr(contract.ErrWhatsAppSendAbandoned)
	}
	if digest != nil && !hmac.Equal(r.digest, digest) {
		return contract.WhatsAppMessage{}, bErr(contract.ErrIdempotencyKeyReused)
	}
	if r.state == sendOrphaned || r.messageID == "" {
		// Its link was replaced: the outcome is not in this store.
		return contract.WhatsAppMessage{}, bErr(contract.ErrWhatsAppResyncRequired)
	}
	m, ok, err := ib.messageLocked(ctx, contract.WhatsAppMessageID(r.messageID))
	if err != nil {
		return m, err
	}
	if !ok {
		// Removed since (deleted for the owner, expired): the app reads again.
		return m, bErr(contract.ErrWhatsAppResyncRequired)
	}
	return m, nil
}

// knownSend answers a send whose key the store already holds (known true).
func (ib *inbox) knownSend(ctx context.Context, dev contract.DeviceID, key string, digest []byte, gen uint64) (contract.WhatsAppMessage, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.sealed || gen != ib.gen {
		return contract.WhatsAppMessage{}, false, bErr(contract.ErrWhatsAppNotLinked)
	}
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppMessage{}, false, err
	}
	r, ok, err := getSend(ctx, ib.db, dev, key)
	if err != nil || !ok {
		return contract.WhatsAppMessage{}, false, err
	}
	m, err := ib.answerKnownLocked(ctx, r, digest)
	return m, true, err
}

// sendLookup requires the caller to hold lockKey. A key the store
// does not know is fenced first (durably), so a send with it that arrives
// later is refused: only then is the answer whatsapp_send_abandoned.
func (ib *inbox) sendLookup(ctx context.Context, dev contract.DeviceID, key string, gen uint64) (contract.WhatsAppMessage, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.sealed || gen != ib.gen {
		return contract.WhatsAppMessage{}, bErr(contract.ErrWhatsAppNotLinked)
	}
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppMessage{}, err
	}
	r, ok, err := getSend(ctx, ib.db, dev, key)
	if err != nil {
		return contract.WhatsAppMessage{}, err
	}
	if ok {
		return ib.answerKnownLocked(ctx, r, nil)
	}
	t, err := ib.beginLocked(ctx)
	if err != nil {
		return contract.WhatsAppMessage{}, err
	}
	defer t.rollback()
	if _, err := t.exec(`INSERT INTO link_wa_send (device_id, idem_key, digest, message_id, state, created_ms) VALUES (?, ?, ?, '', ?, ?)`,
		string(dev), key, []byte{}, sendFenced, ib.now().UnixMilli()); err != nil {
		return contract.WhatsAppMessage{}, err
	}
	if err := t.commit(); err != nil {
		return contract.WhatsAppMessage{}, err
	}
	return contract.WhatsAppMessage{}, bErr(contract.ErrWhatsAppSendAbandoned)
}

// ---------------------------------------------------------------------------
// Budgets

type rateBucket struct {
	name   string
	limits []contract.RateLimit
}

func sendBuckets(dev contract.DeviceID) []rateBucket {
	return []rateBucket{
		{"send:dev:" + string(dev), contract.WhatsAppSendPerDevice},
		{"send:all", contract.WhatsAppSendGlobal},
	}
}

func lookupBuckets(dev contract.DeviceID) []rateBucket {
	return []rateBucket{
		{"lookup:dev:" + string(dev), contract.WhatsAppLookupPerDevice},
		{"lookup:all", contract.WhatsAppLookupGlobal},
	}
}

// checkRates reports 429 rate_limited (with the seconds until a slot frees)
// when any window of any bucket is full.
func (t *itx) checkRates(buckets []rateBucket, nowMS int64) error {
	worst := 0
	for _, b := range buckets {
		for _, l := range b.limits {
			since := nowMS - l.Window.Milliseconds()
			var n int
			if err := t.tx.QueryRowContext(t.ctx, `SELECT count(*) FROM link_wa_rate WHERE bucket = ? AND at_ms > ?`, b.name, since).Scan(&n); err != nil {
				return newAPIError(500, ErrCodeDatabase)
			}
			if n < l.Count {
				continue
			}
			var at int64
			if err := t.tx.QueryRowContext(t.ctx, `SELECT at_ms FROM link_wa_rate WHERE bucket = ? AND at_ms > ? ORDER BY at_ms LIMIT 1 OFFSET ?`,
				b.name, since, n-l.Count).Scan(&at); err != nil {
				return newAPIError(500, ErrCodeDatabase)
			}
			wait := int((at + l.Window.Milliseconds() - nowMS + 999) / 1000)
			if wait < 1 {
				wait = 1
			}
			if wait > worst {
				worst = wait
			}
		}
	}
	if worst > 0 {
		return &bridgeErr{code: contract.ErrRateLimited, retryAfter: worst}
	}
	return nil
}

func (t *itx) recordRates(buckets []rateBucket, nowMS int64) error {
	for _, b := range buckets {
		if _, err := t.exec(`INSERT INTO link_wa_rate (bucket, at_ms) VALUES (?, ?)`, b.name, nowMS); err != nil {
			return err
		}
	}
	return nil
}

// spendLookup checks the lookup budget (and, for a send, the send budget)
// and spends one lookup, before a number goes to WhatsApp.
func (ib *inbox) spendLookup(ctx context.Context, gen uint64, dev contract.DeviceID, alsoSend bool) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return staleAsUnavailable(err)
	}
	defer t.rollback()
	nowMS := ib.now().UnixMilli()
	check := lookupBuckets(dev)
	if alsoSend {
		check = append(check, sendBuckets(dev)...)
	}
	if err := t.checkRates(check, nowMS); err != nil {
		return err
	}
	if err := t.recordRates(lookupBuckets(dev), nowMS); err != nil {
		return err
	}
	return t.commit()
}

func staleAsUnavailable(err error) error {
	if errors.Is(err, errInboxStale) {
		return bErr(contract.ErrWhatsAppUnavailable)
	}
	return err
}

// ---------------------------------------------------------------------------
// Targets and reservations

// sendTarget is where a send goes, as the store knows it.
type sendTarget struct {
	chatID  string
	kind    contract.WhatsAppChatKind
	jid     types.JID // the group, or the direct peer's address
	canSend bool
	exists  bool
	pn      types.JID // a new chat's number
}

func parseStoredJID(s string) types.JID {
	if s == "" {
		return types.EmptyJID
	}
	j, err := types.ParseJID(s)
	if err != nil {
		return types.EmptyJID
	}
	return j
}

// resolveTarget finds the chat of a checked target without changing
// anything: an unknown chat id is 404 not_found; a number without a chat
// is a new chat (exists false).
func (ib *inbox) resolveTarget(ctx context.Context, t contract.WhatsAppTarget) (sendTarget, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	var chatID string
	if t.ChatID != "" {
		chatID = string(t.ChatID)
	} else {
		user := strings.TrimPrefix(t.Number, "+")
		pn := types.NewJID(user, types.DefaultUserServer)
		err := ib.db.QueryRowContext(ctx, `SELECT chat_id FROM link_wa_alias WHERE jid = ?`, pn.String()).Scan(&chatID)
		if errors.Is(err, sql.ErrNoRows) {
			return sendTarget{kind: contract.WhatsAppChatDirect, pn: pn, jid: pn, canSend: true}, nil
		}
		if err != nil {
			return sendTarget{}, newAPIError(500, ErrCodeDatabase)
		}
	}
	return ib.chatTargetLocked(ctx, chatID)
}

func (ib *inbox) chatTargetLocked(ctx context.Context, chatID string) (sendTarget, error) {
	var kind, jid, pn, lid string
	var canSend int
	err := ib.db.QueryRowContext(ctx, `SELECT kind, jid, pn, lid, can_send FROM link_wa_chat WHERE chat_id = ?`, chatID).
		Scan(&kind, &jid, &pn, &lid, &canSend)
	if errors.Is(err, sql.ErrNoRows) {
		return sendTarget{}, bErr(contract.ErrNotFound)
	}
	if err != nil {
		return sendTarget{}, newAPIError(500, ErrCodeDatabase)
	}
	st := sendTarget{chatID: chatID, kind: contract.WhatsAppChatKind(kind), canSend: canSend == 1, exists: true}
	switch {
	case st.kind == contract.WhatsAppChatGroup:
		st.jid = parseStoredJID(jid)
	case pn != "":
		st.jid = parseStoredJID(pn)
	default:
		st.jid = parseStoredJID(lid)
	}
	if st.jid.IsEmpty() {
		st.canSend = false
	}
	return st, nil
}

// reservation is everything a send commits before it crosses the network.
type reservation struct {
	dev     contract.DeviceID
	devName string
	key     string
	digest  []byte
	target  sendTarget
	peer    *ProtocolPeerIdentity // a new chat's verified identity
	text    string
	// photo is a photo send's uploaded photo (text is then its caption).
	photo *reservedPhoto
	waID  types.MessageID
}

// reserve commits the send record, the budget and the message (sending)
// in one transaction. After it returns nil the send is decided: it is
// handed to WhatsApp at most once, and the key never sends again.
func (ib *inbox) reserve(ctx context.Context, gen uint64, r reservation) (string, disappearing, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.paused {
		return "", disappearing{}, bErr(contract.ErrWhatsAppPaused)
	}
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return "", disappearing{}, staleAsUnavailable(err)
	}
	defer t.rollback()
	if _, known, err := getSend(ctx, t.tx, r.dev, r.key); err != nil {
		return "", disappearing{}, err
	} else if known {
		return "", disappearing{}, bErr(contract.ErrWhatsAppUnavailable) // never reached: the key lock is held
	}
	now := ib.now()
	nowMS := now.UnixMilli()
	if err := t.checkRates(sendBuckets(r.dev), nowMS); err != nil {
		return "", disappearing{}, err
	}
	chatID := r.target.chatID
	rawChat := r.target.jid
	if !r.target.exists {
		if r.peer == nil {
			return "", disappearing{}, bErr(contract.ErrWhatsAppUnavailable)
		}
		k, ok := peerChatKey(*r.peer)
		if !ok {
			return "", disappearing{}, bErr(contract.ErrWhatsAppNotOnWhatsApp)
		}
		chatID, _, err = t.findChat(k, true, "", nowMS)
		if err != nil {
			return "", disappearing{}, err
		}
		rawChat = k.jid
	} else {
		cur, err := ib.chatTargetTx(t, chatID)
		if err != nil {
			return "", disappearing{}, err
		}
		if !cur.canSend {
			return "", disappearing{}, bErr(contract.ErrWhatsAppCannotSend)
		}
	}
	if err := t.recordRates(sendBuckets(r.dev), nowMS); err != nil {
		return "", disappearing{}, err
	}
	// The chat's known timer goes with the text, and the message leaves
	// Link's store when it leaves the recipients' phones.
	timer, err := t.chatTimer(chatID)
	if err != nil {
		return "", disappearing{}, err
	}
	var expiresMS int64
	if timer.Seconds > 0 {
		expiresMS = nowMS + int64(timer.Seconds)*1000
	}
	messageID := string(contract.NewWhatsAppMessageID())
	kind := contract.WhatsAppKindText
	if r.photo != nil {
		kind = contract.WhatsAppKindPhoto
	}
	seq := t.next()
	if _, err := t.exec(`INSERT INTO link_wa_message (message_id, chat_id, wa_id, from_me, direction, kind, body, status, origin,
		sent_by_device, sent_by_name, created_ms, expires_ms, is_read, created_seq, version, dispatch_ms, raw_chat)
		VALUES (?, ?, ?, 1, 'outbound', ?, ?, 'sending', 'link', ?, ?, ?, ?, 1, ?, ?, ?, ?)`,
		messageID, chatID, string(r.waID), string(kind), r.text, string(r.dev), r.devName, nowMS, expiresMS, seq, seq, nowMS, jidString(rawChat)); err != nil {
		return "", disappearing{}, err
	}
	if r.photo != nil {
		// The photo Link sent is cached as sent; its upload lets it be
		// downloaded again once the cache let it go.
		if err := t.storePhoto(messageID, &r.photo.ref, r.photo.jpeg); err != nil {
			return "", disappearing{}, err
		}
		if err := t.trimPhotoCache(messageID); err != nil {
			return "", disappearing{}, err
		}
	}
	if _, err := t.exec(`INSERT INTO link_wa_send (device_id, idem_key, digest, message_id, state, created_ms) VALUES (?, ?, ?, ?, ?, ?)`,
		string(r.dev), r.key, r.digest, messageID, sendDispatched, nowMS); err != nil {
		return "", disappearing{}, err
	}
	if err := t.recountChat(chatID); err != nil {
		return "", disappearing{}, err
	}
	if err := t.commit(); err != nil {
		return "", disappearing{}, err
	}
	return messageID, timer, nil
}

func (ib *inbox) chatTargetTx(t *itx, chatID string) (sendTarget, error) {
	var kind string
	var canSend int
	err := t.tx.QueryRowContext(t.ctx, `SELECT kind, can_send FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&kind, &canSend)
	if errors.Is(err, sql.ErrNoRows) {
		return sendTarget{}, bErr(contract.ErrNotFound)
	}
	if err != nil {
		return sendTarget{}, newAPIError(500, ErrCodeDatabase)
	}
	return sendTarget{chatID: chatID, kind: contract.WhatsAppChatKind(kind), canSend: canSend == 1, exists: true}, nil
}

// failureOf maps a definite pre-send error to the message's failure.
func failureOf(pe *protocolError) contract.WhatsAppFailure {
	switch pe.Code {
	case protoErrNotReady, protoErrDisconnected, protoErrTimeout:
		return contract.WhatsAppFailureOfflineTooLong
	case protoErrAccountMismatch, protoErrNotLinkedDevice:
		return contract.WhatsAppFailureUnlinked
	default:
		return contract.WhatsAppFailureRejected
	}
}

func isGroupDenial(pe *protocolError) bool {
	switch pe.Code {
	case protoErrNotGroupMember, protoErrGroupNotFound, protoErrGroupSendNotAllowed, protoErrGroupSuspended:
		return true
	}
	return false
}

// completeSend records a send's outcome. WhatsApp's acknowledgement makes
// it sent; an error Link is sure happened before anything left makes it
// failed; anything else makes it uncertain. A receipt that came first is
// kept: no status moves backwards. Receipts held back for it apply after.
func (ib *inbox) completeSend(ctx context.Context, gen uint64, messageID string, res ProtocolSendResult, sendErr error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return
	}
	defer t.rollback()
	var chatID, waID, status string
	err = t.tx.QueryRowContext(ctx, `SELECT chat_id, wa_id, status FROM link_wa_message WHERE message_id = ?`, messageID).Scan(&chatID, &waID, &status)
	if err != nil {
		return
	}
	cur := contract.WhatsAppMessageStatus(status)
	pe, _ := asProtocolError(sendErr)
	switch {
	case sendErr == nil:
		sentMS := res.ServerTimestamp.UnixMilli()
		if res.ServerTimestamp.IsZero() {
			sentMS = ib.now().UnixMilli()
		}
		next := status
		if cur.CanBecome(contract.WhatsAppSent) {
			next = string(contract.WhatsAppSent)
		}
		if _, err := t.exec(`UPDATE link_wa_message SET status = ?, sent_ms = CASE WHEN sent_ms = 0 THEN ? ELSE sent_ms END, version = ?
			WHERE message_id = ?`, next, sentMS, t.next(), messageID); err != nil {
			return
		}
	case pe != nil && (pe.DefinitePreSend || pe.Code == protoErrServerRejected):
		if !cur.CanBecome(contract.WhatsAppFailed) {
			break
		}
		failure := contract.WhatsAppFailureRejected
		if pe.DefinitePreSend {
			failure = failureOf(pe)
		}
		if _, err := t.exec(`UPDATE link_wa_message SET status = 'failed', failure = ?, version = ? WHERE message_id = ?`,
			string(failure), t.next(), messageID); err != nil {
			return
		}
		if isGroupDenial(pe) {
			if _, err := t.exec(`UPDATE link_wa_chat SET can_send = 0, meta_known = 1, version = ? WHERE chat_id = ? AND kind = 'group'`,
				t.next(), chatID); err != nil {
				return
			}
		}
	default:
		if cur.CanBecome(contract.WhatsAppUncertain) {
			if _, err := t.exec(`UPDATE link_wa_message SET status = 'uncertain', version = ? WHERE message_id = ?`, t.next(), messageID); err != nil {
				return
			}
		}
	}
	// A text that went out with a timer leaves Link when it leaves the
	// recipients' phones.
	if secs := int64(res.Disappearing.Seconds); secs > 0 {
		if _, err := t.exec(`UPDATE link_wa_message SET expires_ms = CASE WHEN expires_ms > 0 THEN min(expires_ms, created_ms + ?1)
			ELSE created_ms + ?1 END WHERE message_id = ?2`, secs*1000, messageID); err != nil {
			return
		}
	}
	// What the send learned of the chat's addresses lets late receipts
	// find it.
	if res.Chat.Kind == ProtocolChatDirect {
		if k, ok := peerChatKey(res.Chat.Peer); ok {
			if _, _, err := t.findChat(k, false, "", 0); err != nil {
				return
			}
		}
	}
	if res.Group != nil && res.Group.JID == parseStoredJID(t.chatJID(chatID)) {
		if err := t.storeRoster(messageID, res.Group); err != nil {
			return
		}
		if tm := groupTimer(*res.Group); tm != nil {
			if err := t.noteTimer(chatID, tm.Seconds, 0, ib.now().UnixMilli()); err != nil {
				return
			}
		}
		if _, err := t.exec(`UPDATE link_wa_chat SET members = ?, can_send = ?, meta_known = 1, version = ? WHERE chat_id = ?`,
			res.Group.ParticipantCount, boolInt(res.Group.CanSend), t.next(), chatID); err != nil {
			return
		}
		// Receipts that came before the send's result count now.
		if err := t.settleGroupStatus(messageID); err != nil {
			return
		}
	}
	if err := t.touchChat(chatID); err != nil {
		return
	}
	if err := t.commit(); err != nil {
		return
	}
	held := ib.pending[waID]
	delete(ib.pending, waID)
	ib.nPending -= len(held)
	for _, p := range held {
		_ = ib.applyReceiptLocked(ctx, p.ev, false)
	}
}

// maxGroupRoster bounds the members kept per group message; a larger
// group's messages never count as delivered (WhatsApp allows far fewer).
const maxGroupRoster = 4096

// maxGroupReceiptRows bounds the receipts kept per group message, two
// addresses per member.
const maxGroupReceiptRows = 2 * maxGroupRoster

// storeRoster keeps who a group message went to, as WhatsApp listed the
// group at the send: every member but the owner, under each address they
// have. Only receipts from those members ever count, each member once
// whichever address a receipt names. group_recipients is the number of
// members whose receipts make the message delivered, or 0 when the list
// was incomplete (unresolved members, a size WhatsApp gave that the list
// does not match, a shared address) so no receipts can prove that.
func (t *itx) storeRoster(messageID string, g *ProtocolGroupMetadata) error {
	var have int
	if err := t.tx.QueryRowContext(t.ctx, `SELECT count(*) FROM link_wa_roster WHERE message_id = ?`, messageID).Scan(&have); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if have > 0 {
		return nil // the first result's list stands
	}
	complete := g.RosterComplete && len(g.Participants) <= maxGroupRoster
	members := 0
	for _, p := range g.Participants {
		if p.Identity.IsSelf {
			continue
		}
		aliases := peerAliases(p.Identity)
		if len(aliases) == 0 {
			complete = false
			continue
		}
		if members >= maxGroupRoster {
			complete = false
			break
		}
		members++
		for _, a := range aliases {
			res, err := t.exec(`INSERT OR IGNORE INTO link_wa_roster (message_id, alias, member) VALUES (?, ?, ?)`, messageID, a, members)
			if err != nil {
				return err
			}
			if n, _ := res.RowsAffected(); n == 0 {
				complete = false // two members share an address
			}
		}
	}
	recipients := 0
	if complete {
		recipients = members
	}
	_, err := t.exec(`UPDATE link_wa_message SET group_recipients = ? WHERE message_id = ?`, recipients, messageID)
	return err
}

// peerAliases lists a peer's addresses without devices, once each.
func peerAliases(p ProtocolPeerIdentity) []string {
	var out []string
	for _, j := range []types.JID{p.PN, p.LID} {
		if s := jidString(j); s != "" && (len(out) == 0 || out[0] != s) {
			out = append(out, s)
		}
	}
	return out
}

// recordGroupReceipt keeps a member's receipt under each of their
// addresses, kept before the send's result too, so a receipt that beats
// the member list still counts once the list is in.
func (t *itx) recordGroupReceipt(messageID string, actor ProtocolPeerIdentity, level int) error {
	if actor.IsSelf {
		return nil
	}
	for _, a := range peerAliases(actor) {
		res, err := t.exec(`UPDATE link_wa_receipt SET level = max(level, ?) WHERE message_id = ? AND actor = ?`, level, messageID, a)
		if err != nil {
			return err
		}
		if n, _ := res.RowsAffected(); n > 0 {
			continue
		}
		if _, err := t.exec(`INSERT INTO link_wa_receipt (message_id, actor, level) SELECT ?1, ?2, ?3
			WHERE (SELECT count(*) FROM link_wa_receipt WHERE message_id = ?1) < ?4`, messageID, a, level, maxGroupReceiptRows); err != nil {
			return err
		}
	}
	return nil
}

// groupStatus is what a group message's receipts prove: delivered or read
// only when every member listed at the send acknowledged it, each counted
// once; sent otherwise.
func (t *itx) groupStatus(messageID string) (contract.WhatsAppMessageStatus, error) {
	var recipients, delivered, read int
	err := t.tx.QueryRowContext(t.ctx, `SELECT m.group_recipients,
			(SELECT count(DISTINCT r.member) FROM link_wa_roster r JOIN link_wa_receipt c
				ON c.message_id = r.message_id AND c.actor = r.alias WHERE r.message_id = m.message_id),
			(SELECT count(DISTINCT r.member) FROM link_wa_roster r JOIN link_wa_receipt c
				ON c.message_id = r.message_id AND c.actor = r.alias WHERE r.message_id = m.message_id AND c.level >= 2)
		FROM link_wa_message m WHERE m.message_id = ?`, messageID).Scan(&recipients, &delivered, &read)
	if err != nil {
		return "", newAPIError(500, ErrCodeDatabase)
	}
	switch {
	case recipients <= 0:
		return contract.WhatsAppSent, nil
	case read >= recipients:
		return contract.WhatsAppRead, nil
	case delivered >= recipients:
		return contract.WhatsAppDelivered, nil
	}
	return contract.WhatsAppSent, nil
}

// settleGroupStatus moves a group message to what its stored receipts
// prove, never backwards.
func (t *itx) settleGroupStatus(messageID string) error {
	var status string
	var receipts int
	if err := t.tx.QueryRowContext(t.ctx, `SELECT status, (SELECT count(*) FROM link_wa_receipt WHERE message_id = ?1)
		FROM link_wa_message WHERE message_id = ?1`, messageID).Scan(&status, &receipts); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if receipts == 0 {
		return nil
	}
	next, err := t.groupStatus(messageID)
	if err != nil {
		return err
	}
	if !contract.WhatsAppMessageStatus(status).CanBecome(next) {
		return nil
	}
	_, err = t.exec(`UPDATE link_wa_message SET status = ?, sent_ms = CASE WHEN sent_ms = 0 THEN ? ELSE sent_ms END, version = ?
		WHERE message_id = ?`, string(next), t.ib.now().UnixMilli(), t.next(), messageID)
	return err
}

func (t *itx) chatJID(chatID string) string {
	var j string
	_ = t.tx.QueryRowContext(t.ctx, `SELECT jid FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&j)
	return j
}

// failSending makes every message still queued failed (a pause), and
// reports how many.
func (ib *inbox) failQueued(ctx context.Context, failure contract.WhatsAppFailure) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginLocked(ctx)
	if err != nil {
		return err
	}
	defer t.rollback()
	rows, err := t.tx.QueryContext(ctx, `SELECT message_id, chat_id FROM link_wa_message WHERE status = 'queued'`)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type q struct{ id, chat string }
	var qs []q
	for rows.Next() {
		var x q
		if err := rows.Scan(&x.id, &x.chat); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		qs = append(qs, x)
	}
	rows.Close()
	for _, x := range qs {
		if _, err := t.exec(`UPDATE link_wa_message SET status = 'failed', failure = ?, version = ? WHERE message_id = ?`,
			string(failure), t.next(), x.id); err != nil {
			return err
		}
		if err := t.touchChat(x.chat); err != nil {
			return err
		}
	}
	return t.commit()
}

// ---------------------------------------------------------------------------
// Receipts

func receiptLevel(k ProtocolReceiptKind) int {
	switch k {
	case ProtocolReceiptDelivered:
		return 1
	case ProtocolReceiptRead, ProtocolReceiptPlayed:
		return 2
	}
	return 0
}

// applyReceipt applies a receipt: the owner's own devices reading inbound
// messages, or a peer (or the owner's own devices in "Message yourself")
// acknowledging outbound ones. A receipt from another chat than the
// message's never changes it; one that comes before its send's result is
// held back until the result is in.
func (ib *inbox) applyReceipt(ctx context.Context, gen uint64, ev *ProtocolReceiptEvent) error {
	if ev == nil || len(ev.MessageIDs) == 0 {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if gen != ib.gen {
		return errInboxStale
	}
	return ib.applyReceiptLocked(ctx, ev, true)
}

func (ib *inbox) applyReceiptLocked(ctx context.Context, ev *ProtocolReceiptEvent, mayHold bool) error {
	t, err := ib.beginLocked(ctx)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, err := t.chatOf(ev.Chat)
	if err != nil {
		return err
	}
	if ev.Origin == ProtocolReceiptOriginOwnDevice {
		if chatID == "" || (ev.Kind != ProtocolReceiptReadBySelf && ev.Kind != ProtocolReceiptPlayedBySelf) {
			return nil
		}
		if err := t.applySelfRead(chatID, ev.MessageIDs); err != nil {
			return err
		}
		return t.commit()
	}
	level := receiptLevel(ev.Kind)
	if level == 0 {
		return nil
	}
	if ev.Origin != ProtocolReceiptOriginPeer && ev.Origin != ProtocolReceiptOriginSelfChat {
		return nil
	}
	// Peers are never the owner, and "Message yourself" receipts only the owner.
	if ev.Actor.IsSelf != (ev.Origin == ProtocolReceiptOriginSelfChat) {
		return nil
	}
	isGroup := ev.Chat.Kind == ProtocolChatGroup
	if !isGroup && chatID != "" {
		// A direct chat's receipts come from its own peer only (or the owner
		// in "Message yourself").
		if ok, err := t.holdsAlias(chatID, ev.Actor); err != nil || !ok {
			return err
		}
	}
	for _, wa := range ev.MessageIDs {
		var id, status string
		err := sql.ErrNoRows
		if chatID != "" {
			err = t.tx.QueryRowContext(ctx, `SELECT message_id, status FROM link_wa_message
				WHERE chat_id = ? AND wa_id = ? AND from_me = 1 AND direction = 'outbound'`, chatID, string(wa)).Scan(&id, &status)
		}
		if errors.Is(err, sql.ErrNoRows) {
			// Not this chat's (yet): hold it while a send is undecided.
			if mayHold {
				var sending int
				if err := t.tx.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_message
					WHERE wa_id = ? AND from_me = 1 AND direction = 'outbound' AND status = 'sending'`, string(wa)).Scan(&sending); err != nil {
					return newAPIError(500, ErrCodeDatabase)
				}
				if sending > 0 {
					ib.holdReceiptLocked(string(wa), ev)
				}
			}
			continue
		}
		if err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
		cur := contract.WhatsAppMessageStatus(status)
		next := contract.WhatsAppDelivered
		switch {
		case isGroup:
			if err := t.recordGroupReceipt(id, ev.Actor, level); err != nil {
				return err
			}
			if next, err = t.groupStatus(id); err != nil {
				return err
			}
		case level == 2:
			next = contract.WhatsAppRead
		}
		if !cur.CanBecome(next) {
			continue
		}
		if _, err := t.exec(`UPDATE link_wa_message SET status = ?, sent_ms = CASE WHEN sent_ms = 0 THEN ? ELSE sent_ms END, version = ?
			WHERE message_id = ?`, string(next), ib.now().UnixMilli(), t.next(), id); err != nil {
			return err
		}
		if err := t.touchChat(chatID); err != nil {
			return err
		}
	}
	return t.commit()
}

// holdsAlias reports whether one of p's addresses is the chat's.
func (t *itx) holdsAlias(chatID string, p ProtocolPeerIdentity) (bool, error) {
	for _, a := range peerAliases(p) {
		var id string
		err := t.tx.QueryRowContext(t.ctx, `SELECT chat_id FROM link_wa_alias WHERE jid = ?`, a).Scan(&id)
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return false, newAPIError(500, ErrCodeDatabase)
		}
		if id == chatID {
			return true, nil
		}
	}
	return false, nil
}

func (ib *inbox) holdReceiptLocked(waID string, ev *ProtocolReceiptEvent) {
	now := ib.now()
	if ib.nPending >= maxPendingReceipts {
		for k, list := range ib.pending {
			kept := list[:0]
			for _, p := range list {
				if now.Sub(p.at) < pendingReceiptTTL {
					kept = append(kept, p)
				}
			}
			ib.nPending -= len(list) - len(kept)
			if len(kept) == 0 {
				delete(ib.pending, k)
			} else {
				ib.pending[k] = kept
			}
		}
		if ib.nPending >= maxPendingReceipts {
			return
		}
	}
	ib.pending[waID] = append(ib.pending[waID], pendingReceipt{ev: ev, at: now})
	ib.nPending++
}

// ---------------------------------------------------------------------------
// Reading

// MarkRead marks every inbound message of a chat up to and including
// through read, and queues WhatsApp read receipts for them.
func (ib *inbox) MarkRead(ctx context.Context, chat contract.WhatsAppChatID, through contract.WhatsAppMessageID, throughSeq int64) (contract.WhatsAppChat, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.paused {
		return contract.WhatsAppChat{}, bErr(contract.ErrWhatsAppPaused)
	}
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppChat{}, err
	}
	if _, ok, err := ib.chatLocked(ctx, chat); err != nil {
		return contract.WhatsAppChat{}, err
	} else if !ok {
		return contract.WhatsAppChat{}, bErr(contract.ErrNotFound)
	}
	var msgChat string
	var createdMS, createdSeq int64
	err := ib.db.QueryRowContext(ctx, `SELECT chat_id, created_ms, created_seq FROM link_wa_message WHERE message_id = ?`, string(through)).Scan(&msgChat, &createdMS, &createdSeq)
	if errors.Is(err, sql.ErrNoRows) {
		return contract.WhatsAppChat{}, bErr(contract.ErrNotFound)
	}
	if err != nil {
		return contract.WhatsAppChat{}, newAPIError(500, ErrCodeDatabase)
	}
	if msgChat != string(chat) {
		return contract.WhatsAppChat{}, bField("through")
	}
	if throughSeq != 0 && throughSeq != createdSeq {
		return contract.WhatsAppChat{}, bField("through_seq")
	}
	t, err := ib.beginLocked(ctx)
	if err != nil {
		return contract.WhatsAppChat{}, err
	}
	defer t.rollback()
	if err := t.markReadUpTo(string(chat), createdMS+1, true, throughSeq); err != nil {
		return contract.WhatsAppChat{}, err
	}
	if err := t.recountChat(string(chat)); err != nil {
		return contract.WhatsAppChat{}, err
	}
	if err := t.commit(); err != nil {
		return contract.WhatsAppChat{}, err
	}
	c, _, err := ib.chatLocked(ctx, chat)
	return c, err
}

// readItem is one queued WhatsApp read receipt.
type readItem struct {
	public    bool
	messageID string
	kind      contract.WhatsAppChatKind
	chat      types.JID
	sender    types.JID
	waID      types.MessageID
	createdAt time.Time
}

// pendingReads lists queued read receipts, oldest first.
func (ib *inbox) pendingReads(ctx context.Context, max int) ([]readItem, uint64, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	rows, err := ib.db.QueryContext(ctx, `SELECT m.message_id, c.kind, c.jid, m.raw_chat, m.raw_sender, m.sender_lid, m.sender_pn, m.wa_id, m.created_ms, m.receipt_pending
		FROM link_wa_message m JOIN link_wa_chat c ON c.chat_id = m.chat_id
		WHERE m.receipt_pending > 0 ORDER BY m.created_ms LIMIT ?`, max)
	if err != nil {
		return nil, 0, newAPIError(500, ErrCodeDatabase)
	}
	defer rows.Close()
	var out []readItem
	for rows.Next() {
		var it readItem
		var kind, chatJID, rawChat, rawSender, senderLID, senderPN, wa string
		var ms int64
		var choice int
		if err := rows.Scan(&it.messageID, &kind, &chatJID, &rawChat, &rawSender, &senderLID, &senderPN, &wa, &ms, &choice); err != nil {
			return nil, 0, newAPIError(500, ErrCodeDatabase)
		}
		it.public = choice == receiptPublic
		it.kind = contract.WhatsAppChatKind(kind)
		it.waID = types.MessageID(wa)
		it.createdAt = time.UnixMilli(ms)
		if it.kind == contract.WhatsAppChatGroup {
			it.chat = parseStoredJID(chatJID)
			it.sender = parseStoredJID(firstNonEmpty(rawSender, senderLID, senderPN))
		} else {
			it.chat = parseStoredJID(firstNonEmpty(rawChat, rawSender, chatJID))
		}
		out = append(out, it)
	}
	return out, ib.gen, nil
}

func firstNonEmpty(ss ...string) string {
	for _, s := range ss {
		if s != "" {
			return s
		}
	}
	return ""
}

// clearPendingReads marks receipts as sent (or given up).
func (ib *inbox) clearPendingReads(ctx context.Context, gen uint64, ids []string) {
	if len(ids) == 0 {
		return
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if gen != ib.gen {
		return
	}
	tx, err := ib.db.BeginTx(ctx, nil)
	if err != nil {
		return
	}
	defer tx.Rollback()
	for _, id := range ids {
		if _, err := tx.ExecContext(ctx, `UPDATE link_wa_message SET receipt_pending = 0 WHERE message_id = ?`, id); err != nil {
			return
		}
	}
	_ = tx.Commit()
}

// directChatTarget finds an existing direct chat holding a verified
// identity, for a lookup's answer.
func (ib *inbox) directChatFor(ctx context.Context, gen uint64, peer ProtocolPeerIdentity) (*contract.WhatsAppChat, error) {
	k, ok := peerChatKey(peer)
	if !ok {
		return nil, nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return nil, staleAsUnavailable(err)
	}
	defer t.rollback()
	id, _, err := t.findChat(k, false, "", 0)
	if err != nil {
		return nil, err
	}
	if err := t.commit(); err != nil {
		return nil, err
	}
	if id == "" {
		return nil, nil
	}
	c, ok, err := ib.chatLocked(ctx, contract.WhatsAppChatID(id))
	if err != nil || !ok || c.Kind != contract.WhatsAppChatDirect {
		return nil, err
	}
	return &c, nil
}

// retryAfterHeader formats seconds for Retry-After.
func retryAfterHeader(s int) string { return strconv.Itoa(s) }
