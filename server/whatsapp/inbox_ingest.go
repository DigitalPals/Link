package main

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow/types"
)

// Applying protocol events to the inbox. Every function takes the purge
// generation the event was extracted in: an event from before a purge (a
// stale callback of an earlier link) changes nothing.

// chatKey identifies one conversation by its private WhatsApp aliases.
type chatKey struct {
	kind  contract.WhatsAppChatKind
	jid   types.JID // the group, or the direct peer's primary JID
	pn    types.JID
	lid   types.JID
	phone string
	self  bool
}

func chatKeyFromIdentity(ci ProtocolChatIdentity) (chatKey, bool) {
	switch ci.Kind {
	case ProtocolChatGroup:
		if !isValidGroupJID(ci.GroupJID) {
			return chatKey{}, false
		}
		return chatKey{kind: contract.WhatsAppChatGroup, jid: ci.GroupJID.ToNonAD()}, true
	case ProtocolChatDirect:
		return peerChatKey(ci.Peer)
	}
	return chatKey{}, false
}

func peerChatKey(p ProtocolPeerIdentity) (chatKey, bool) {
	k := chatKey{kind: contract.WhatsAppChatDirect, pn: p.PN.ToNonAD(), lid: p.LID.ToNonAD(), self: p.IsSelf}
	if p.PN.IsEmpty() {
		k.pn = types.EmptyJID
	}
	if p.LID.IsEmpty() {
		k.lid = types.EmptyJID
	}
	switch {
	case !k.pn.IsEmpty():
		k.jid = k.pn
	case !k.lid.IsEmpty():
		k.jid = k.lid
	default:
		return chatKey{}, false
	}
	if e, ok := e164FromPNJID(k.pn); ok && contract.ValidE164(e) {
		k.phone = e
	}
	return k, true
}

func (k chatKey) aliases() []string {
	var out []string
	for _, j := range []types.JID{k.jid, k.pn, k.lid} {
		if j.IsEmpty() {
			continue
		}
		s := j.ToNonAD().String()
		dup := false
		for _, o := range out {
			dup = dup || o == s
		}
		if !dup {
			out = append(out, s)
		}
	}
	return out
}

func jidString(j types.JID) string {
	if j.IsEmpty() {
		return ""
	}
	return j.ToNonAD().String()
}

// findChat returns the chat holding any alias of k ("" when none), merging
// two chats that turn out to be the same person, and records aliases the
// chat did not have yet.
func (t *itx) findChat(k chatKey, create bool, name string, lastMS int64) (string, bool, error) {
	ids := map[string]bool{}
	var order []string
	for _, a := range k.aliases() {
		var id string
		err := t.tx.QueryRowContext(t.ctx, `SELECT chat_id FROM link_wa_alias WHERE jid = ?`, a).Scan(&id)
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return "", false, newAPIError(500, ErrCodeDatabase)
		}
		if !ids[id] {
			ids[id] = true
			order = append(order, id)
		}
	}
	created := false
	var chatID string
	switch {
	case len(order) == 0:
		if !create {
			return "", false, nil
		}
		chatID = string(contract.NewWhatsAppChatID())
		canSend := k.kind == contract.WhatsAppChatDirect
		if _, err := t.exec(`INSERT INTO link_wa_chat (chat_id, kind, jid, pn, lid, name, phone, can_send, self_chat, last_activity_ms, version)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`, chatID, string(k.kind), jidString(k.jid), jidString(k.pn), jidString(k.lid),
			cleanName(name), k.phone, boolInt(canSend), boolInt(k.self), lastMS, t.next()); err != nil {
			return "", false, err
		}
		created = true
	default:
		chatID = order[0]
		for _, other := range order[1:] {
			if err := t.mergeChats(chatID, other); err != nil {
				return "", false, err
			}
		}
	}
	if k.kind == contract.WhatsAppChatDirect {
		if err := t.fillDirectIdentity(chatID, k); err != nil {
			return "", false, err
		}
	}
	for _, a := range k.aliases() {
		if _, err := t.exec(`INSERT INTO link_wa_alias (jid, chat_id) VALUES (?, ?) ON CONFLICT(jid) DO NOTHING`, a, chatID); err != nil {
			return "", false, err
		}
	}
	if err := t.syncMute(k, chatID); err != nil {
		return "", false, err
	}
	return chatID, created, nil
}

// fillDirectIdentity completes a direct chat's PN, LID and number from a
// verified identity, never replacing one it already has.
func (t *itx) fillDirectIdentity(chatID string, k chatKey) error {
	var pn, lid, phone string
	if err := t.tx.QueryRowContext(t.ctx, `SELECT pn, lid, phone FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&pn, &lid, &phone); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	changed := false
	if pn == "" && !k.pn.IsEmpty() {
		pn, changed = jidString(k.pn), true
	}
	if lid == "" && !k.lid.IsEmpty() {
		lid, changed = jidString(k.lid), true
	}
	if phone == "" && k.phone != "" && pn == jidString(k.pn) {
		phone, changed = k.phone, true
	}
	if !changed {
		return nil
	}
	_, err := t.exec(`UPDATE link_wa_chat SET pn = ?, lid = ?, phone = ?, version = ? WHERE chat_id = ?`, pn, lid, phone, t.next(), chatID)
	return err
}

// mergeChats moves drop's messages and aliases into keep and removes drop.
func (t *itx) mergeChats(keep, drop string) error {
	var keepKind, dropKind string
	if err := t.tx.QueryRowContext(t.ctx, `SELECT kind FROM link_wa_chat WHERE chat_id = ?`, keep).Scan(&keepKind); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if err := t.tx.QueryRowContext(t.ctx, `SELECT kind FROM link_wa_chat WHERE chat_id = ?`, drop).Scan(&dropKind); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if keepKind != dropKind || keepKind != string(contract.WhatsAppChatDirect) {
		return nil // never merge a group with anything
	}
	rows, err := t.tx.QueryContext(t.ctx, `SELECT message_id, wa_id, from_me FROM link_wa_message WHERE chat_id = ?`, drop)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type mv struct {
		id, wa string
		fm     int
	}
	var ms []mv
	for rows.Next() {
		var m mv
		if err := rows.Scan(&m.id, &m.wa, &m.fm); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		ms = append(ms, m)
	}
	rows.Close()
	for _, m := range ms {
		var n int
		if err := t.tx.QueryRowContext(t.ctx, `SELECT count(*) FROM link_wa_message WHERE chat_id = ? AND wa_id = ? AND from_me = ?`, keep, m.wa, m.fm).Scan(&n); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
		if n > 0 {
			if err := t.removeMessage(m.id, drop, m.wa, m.fm == 1); err != nil {
				return err
			}
			continue
		}
		if _, err := t.exec(`UPDATE link_wa_message SET chat_id = ?, version = ? WHERE message_id = ?`, keep, t.next(), m.id); err != nil {
			return err
		}
	}
	if _, err := t.exec(`UPDATE link_wa_alias SET chat_id = ? WHERE chat_id = ?`, keep, drop); err != nil {
		return err
	}
	// The newer of the two chats' timers stands.
	var secs, settingTS, atMS int64
	err = t.tx.QueryRowContext(t.ctx, `SELECT secs, setting_ts, at_ms FROM link_wa_timer WHERE chat_id = ?`, drop).Scan(&secs, &settingTS, &atMS)
	if err == nil {
		if err := t.noteTimer(keep, uint32(secs), settingTS, atMS); err != nil {
			return err
		}
	} else if !errors.Is(err, sql.ErrNoRows) {
		return newAPIError(500, ErrCodeDatabase)
	}
	var pn, lid, phone, name string
	var mutedUntil int64
	if err := t.tx.QueryRowContext(t.ctx, `SELECT pn, lid, phone, name, muted_until_ms FROM link_wa_chat WHERE chat_id = ?`, drop).Scan(&pn, &lid, &phone, &name, &mutedUntil); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if _, err := t.exec(`UPDATE link_wa_chat SET
		pn = CASE WHEN pn = '' THEN ? ELSE pn END,
		lid = CASE WHEN lid = '' THEN ? ELSE lid END,
		phone = CASE WHEN phone = '' THEN ? ELSE phone END,
		name = CASE WHEN name = '' THEN ? ELSE name END,
		muted_until_ms = CASE WHEN muted_until_ms = 0 THEN ? ELSE muted_until_ms END
		WHERE chat_id = ?`, pn, lid, phone, name, mutedUntil, keep); err != nil {
		return err
	}
	if _, err := t.exec(`DELETE FROM link_wa_chat WHERE chat_id = ?`, drop); err != nil {
		return err
	}
	if err := t.tombstone("chat", drop, "", "", false); err != nil {
		return err
	}
	return t.recountChat(keep)
}

// chatOf finds an existing chat of a protocol chat identity.
func (t *itx) chatOf(ci ProtocolChatIdentity) (string, error) {
	k, ok := chatKeyFromIdentity(ci)
	if !ok {
		return "", nil
	}
	id, _, err := t.findChat(k, false, "", 0)
	return id, err
}

// ingestMeta is what the service learned outside the transaction.
type ingestMeta struct {
	chatName   string // contact or push name, or the group title from history
	fromBook   bool   // chatName came from the contact store
	senderName string // a group message's sender as WhatsApp names them
	live       bool   // received live, not handed over as history
}

// mapContent turns extracted content into the contract's kind, text and
// duration. View-once, unavailable and unsupported content keep no text.
func mapContent(c ProtocolMessageContent) (contract.WhatsAppMessageKind, string, int) {
	dur := int(c.DurationSeconds)
	switch c.Kind {
	case ProtocolContentText:
		return contract.WhatsAppKindText, c.Text, 0
	case ProtocolContentImage:
		return contract.WhatsAppKindPhoto, c.Caption, 0
	case ProtocolContentVideo, ProtocolContentGIF, ProtocolContentVideoNote:
		return contract.WhatsAppKindVideo, c.Caption, dur
	case ProtocolContentVoiceNote:
		return contract.WhatsAppKindVoice, "", dur
	case ProtocolContentAudio:
		return contract.WhatsAppKindAudio, "", dur
	case ProtocolContentDocument:
		return contract.WhatsAppKindDocument, c.Caption, 0
	case ProtocolContentSticker:
		return contract.WhatsAppKindSticker, "", 0
	case ProtocolContentLocation:
		return contract.WhatsAppKindLocation, "", 0
	case ProtocolContentContact:
		return contract.WhatsAppKindContact, "", 0
	case ProtocolContentPoll:
		return contract.WhatsAppKindPoll, "", 0
	default:
		return contract.WhatsAppKindOther, "", 0
	}
}

func (ib *inbox) beginGen(ctx context.Context, gen uint64) (*itx, error) {
	if gen != ib.gen || ib.sealed {
		return nil, errInboxStale
	}
	return ib.beginLocked(ctx)
}

// Deletions can reach a linked device before the corresponding history.
// An empty protocol ID (never valid for a message) records a chat clear.
// Store only identities and the cutoff, under the usual tombstone retention.
func (t *itx) rememberRemoval(chat ProtocolChatIdentity, id types.MessageID, fromMe bool, sender ProtocolPeerIdentity, at time.Time) error {
	key, ok := chatKeyFromIdentity(chat)
	if !ok || (id != "" && !isValidProtocolMessageID(id)) {
		return nil
	}
	now := t.ib.now()
	if at.IsZero() || at.After(now) {
		at = now
	}
	for _, alias := range key.aliases() {
		if _, err := t.exec(`INSERT INTO link_wa_deleted (jid, wa_id, from_me, sender_pn, sender_lid, created_ms)
			VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO UPDATE SET created_ms=max(created_ms, excluded.created_ms)`,
			alias, id, boolInt(fromMe), jidString(sender.PN), jidString(sender.LID), at.UnixMilli()); err != nil {
			return err
		}
	}
	return nil
}

// A group may have multiple senders using the same WhatsApp message ID.
// Compare all matching markers, even if the group was deleted more than once.
func (t *itx) wasDeleted(k chatKey, waID string, fromMe bool, sender ProtocolPeerIdentity) (bool, error) {
	aliases := k.aliases()
	rows, err := t.tx.QueryContext(t.ctx, `SELECT sender_pn, sender_lid FROM link_wa_deleted
		WHERE jid IN (?, ?) AND wa_id = ? AND from_me = ?`, aliases[0], aliases[len(aliases)-1], waID, boolInt(fromMe))
	if err != nil {
		return false, newAPIError(500, ErrCodeDatabase)
	}
	defer rows.Close()
	for rows.Next() {
		var pn, lid string
		if err := rows.Scan(&pn, &lid); err != nil {
			return false, newAPIError(500, ErrCodeDatabase)
		}
		if fromMe || k.kind == contract.WhatsAppChatDirect || (pn == "" && lid == "") || sameAuthor(pn, lid, sender) {
			return true, nil
		}
	}
	if rows.Err() != nil {
		return false, newAPIError(500, ErrCodeDatabase)
	}
	return false, nil
}

// applyMessage stores one new message. It reports the chat and whether the
// chat is a group without known metadata (the service then fetches it).
func (ib *inbox) applyMessage(ctx context.Context, gen uint64, ev *ProtocolMessageEvent, meta ingestMeta) (string, bool, error) {
	if ev == nil || ev.FromThisDevice || ev.MessageID == "" {
		return "", false, nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.paused {
		return "", false, nil
	}
	now := ib.now()
	created := ev.Timestamp
	if created.IsZero() || created.After(now.Add(time.Minute)) {
		created = now
	}
	if created.Before(now.Add(-contract.WhatsAppRetention)) {
		return "", false, nil
	}
	createdMS := created.UnixMilli()
	timerSecs := ev.Content.EphemeralExpirationSeconds
	if !ev.Content.IsEphemeral {
		timerSecs = 0
	}
	if timerSecs > 0 && createdMS+int64(timerSecs)*1000 <= now.UnixMilli() {
		return "", false, nil
	}
	key, ok := chatKeyFromIdentity(ev.Chat)
	if !ok {
		return "", false, nil
	}
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return "", false, err
	}
	defer t.rollback()
	waID := string(ev.MessageID)
	if !meta.live {
		aliases := key.aliases()
		var cleared int
		if err := t.tx.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_deleted
			WHERE jid IN (?, ?) AND wa_id = '' AND created_ms >= ?`, aliases[0], aliases[len(aliases)-1], createdMS).Scan(&cleared); err != nil {
			return "", false, newAPIError(500, ErrCodeDatabase)
		}
		if cleared > 0 {
			return "", false, nil
		}
	}
	removed, err := t.wasDeleted(key, waID, ev.IsFromMe, ev.Sender)
	if err != nil || removed {
		return "", false, err
	}
	if ev.IsFromMe {
		// Our own devices' ids are unique: an echo of one, under either
		// alias of the chat, is the same message.
		var n int
		if err := t.tx.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_message WHERE wa_id = ? AND from_me = 1`, waID).Scan(&n); err != nil {
			return "", false, newAPIError(500, ErrCodeDatabase)
		}
		if n > 0 {
			return "", false, nil
		}
	}
	chatID, _, err := t.findChat(key, true, meta.chatName, createdMS)
	if err != nil {
		return "", false, err
	}
	fromMe := ev.IsFromMe
	var dup int
	if err := t.tx.QueryRowContext(ctx, `SELECT
		(SELECT count(*) FROM link_wa_message WHERE chat_id = ?1 AND wa_id = ?2 AND from_me = ?3) +
		(SELECT count(*) FROM link_wa_removed WHERE chat_id = ?1 AND wa_id = ?2 AND from_me = ?3)`,
		chatID, waID, boolInt(fromMe)).Scan(&dup); err != nil {
		return "", false, newAPIError(500, ErrCodeDatabase)
	}
	if dup > 0 {
		return "", false, nil // a replay never resurrects or duplicates
	}
	if timerSecs > 0 {
		if err := t.noteTimer(chatID, timerSecs, 0, createdMS); err != nil {
			return "", false, err
		}
	} else if ev.Content.IsEphemeral {
		// A disappearing message that names no timer lives as long as
		// the chat's known timer, else the shortest WhatsApp offers.
		cur, err := t.chatTimer(chatID)
		if err != nil {
			return "", false, err
		}
		timerSecs = cur.Seconds
		if timerSecs == 0 {
			timerSecs = uint32(fallbackDisappearing / time.Second)
			// Protect replies too. A more recent explicit setting, including
			// one that disabled the timer, still takes precedence.
			if err := t.noteTimer(chatID, timerSecs, 0, createdMS); err != nil {
				return "", false, err
			}
		}
		if createdMS+int64(timerSecs)*1000 <= now.UnixMilli() {
			return "", false, nil
		}
	}
	var expiresMS int64
	if timerSecs > 0 {
		expiresMS = createdMS + int64(timerSecs)*1000
	}
	kind, text, dur := mapContent(ev.Content)
	text, truncated := clampText(text, contract.MaxWhatsAppStoredTextChars)
	if kind == contract.WhatsAppKindText && strings.TrimSpace(text) == "" {
		kind, text = contract.WhatsAppKindOther, ""
	}
	direction, status, origin := contract.DirectionInbound, contract.WhatsAppReceived, contract.WhatsAppOrigin("")
	isRead := boolInt(!meta.live)
	if fromMe {
		direction, status, isRead = contract.DirectionOutbound, contract.WhatsAppSent, 1
		origin = contract.WhatsAppFromPrimary
		if ev.SenderDevice != 0 {
			origin = contract.WhatsAppFromLinkedDevice
		}
		truncated = false
	}
	var senderName, senderPhone string
	if key.kind == contract.WhatsAppChatGroup && !fromMe {
		senderName = cleanName(meta.senderName)
		if e, ok := e164FromPNJID(ev.Sender.PN); ok && contract.ValidE164(e) {
			senderPhone = e
		}
	}
	var mutedUntil int64
	var metaKnown int
	if err := t.tx.QueryRowContext(ctx, `SELECT muted_until_ms, meta_known FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&mutedUntil, &metaKnown); err != nil {
		return "", false, newAPIError(500, ErrCodeDatabase)
	}
	muted := mutedUntil == -1 || mutedUntil > now.UnixMilli()
	notify := !fromMe && meta.live && !muted && now.Sub(created) <= contract.WhatsAppPushMaxAge
	seq := t.next()
	messageID := string(contract.NewWhatsAppMessageID())
	if _, err := t.exec(`INSERT INTO link_wa_message (message_id, chat_id, wa_id, from_me, sender_pn, sender_lid, direction, kind, body,
		truncated, duration_s, sender_name, sender_phone, status, origin, created_ms, sent_ms, expires_ms, is_read, notify, created_seq, version,
		raw_chat, raw_sender)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
		messageID, chatID, waID, boolInt(fromMe), jidString(ev.Sender.PN), jidString(ev.Sender.LID),
		string(direction), string(kind), text, boolInt(truncated), dur, senderName, senderPhone, string(status), string(origin),
		createdMS, map[bool]int64{true: createdMS}[fromMe], expiresMS, isRead, boolInt(notify), seq, seq,
		jidString(ev.Chat.RawJID), jidString(ev.Sender.RawJID)); err != nil {
		return "", false, err
	}
	// An ordinary photo, live or from history, can be fetched later. A
	// view-once one never carries a reference (protocol_extract.go).
	if kind == contract.WhatsAppKindPhoto && !ev.Content.IsViewOnce && !ev.Content.IsSpoiler {
		if err := t.storePhoto(messageID, ev.Content.Photo, nil); err != nil {
			return "", false, err
		}
	}
	if fromMe && meta.live {
		// Replying on another device reads the chat there.
		if err := t.markReadUpTo(chatID, createdMS+1, false, 0); err != nil {
			return "", false, err
		}
	}
	if key.kind == contract.WhatsAppChatDirect && meta.chatName != "" {
		if err := t.nameChat(chatID, meta.chatName, meta.fromBook); err != nil {
			return "", false, err
		}
	}
	if err := t.recountChat(chatID); err != nil {
		return "", false, err
	}
	if err := t.commit(); err != nil {
		return "", false, err
	}
	return chatID, key.kind == contract.WhatsAppChatGroup && metaKnown == 0, nil
}

// nameChat sets a direct chat's name: the contact store always, a push
// name only while the chat has none.
func (t *itx) nameChat(chatID, name string, fromBook bool) error {
	name = cleanName(name)
	if name == "" {
		return nil
	}
	q := `UPDATE link_wa_chat SET name = ?, version = ? WHERE chat_id = ? AND name != ?`
	if !fromBook {
		q = `UPDATE link_wa_chat SET name = ?, version = ? WHERE chat_id = ? AND name = '' AND ? != ''`
	}
	_, err := t.exec(q, name, t.next(), chatID, name)
	return err
}

// target finds the message an edit, revoke or delete points at, by its
// WhatsApp id, its chat and whether it is the owner's.
func (t *itx) target(chatID string, waID types.MessageID, fromMe bool) (id, senderPN, senderLID string, revoked bool, editedMS int64, ok bool, err error) {
	var rv int
	err = t.tx.QueryRowContext(t.ctx, `SELECT message_id, sender_pn, sender_lid, revoked, edited_ms FROM link_wa_message
		WHERE chat_id = ? AND wa_id = ? AND from_me = ?`, chatID, string(waID), boolInt(fromMe)).Scan(&id, &senderPN, &senderLID, &rv, &editedMS)
	if errors.Is(err, sql.ErrNoRows) {
		return "", "", "", false, 0, false, nil
	}
	if err != nil {
		return "", "", "", false, 0, false, newAPIError(500, ErrCodeDatabase)
	}
	return id, senderPN, senderLID, rv == 1, editedMS, true, nil
}

// sameAuthor checks a stored author against an event's actor: no PN or
// LID conflict and at least one equal.
func sameAuthor(pn, lid string, actor ProtocolPeerIdentity) bool {
	apn, alid := jidString(actor.PN), jidString(actor.LID)
	if pn != "" && apn != "" && pn != apn {
		return false
	}
	if lid != "" && alid != "" && lid != alid {
		return false
	}
	return (pn != "" && pn == apn) || (lid != "" && lid == alid)
}

// authorOK verifies that actor may change a stored message: the owner's own
// message only from the owner's devices; in a direct chat the peer's message
// from that chat; in a group the same participant.
func authorOK(kind contract.WhatsAppChatKind, fromMe, actorIsMe bool, pn, lid string, actor ProtocolPeerIdentity) bool {
	if fromMe || actorIsMe {
		return fromMe && actorIsMe
	}
	if kind == contract.WhatsAppChatDirect {
		return true // the chat already matched the peer
	}
	return sameAuthor(pn, lid, actor)
}

func (t *itx) chatKind(chatID string) (contract.WhatsAppChatKind, error) {
	var k string
	if err := t.tx.QueryRowContext(t.ctx, `SELECT kind FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&k); err != nil {
		return "", newAPIError(500, ErrCodeDatabase)
	}
	return contract.WhatsAppChatKind(k), nil
}

func (ib *inbox) applyEdit(ctx context.Context, gen uint64, ev *ProtocolEditEvent) error {
	if ev == nil || ev.FromThisDevice || ev.Content.IsViewOnce {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.paused {
		return nil
	}
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, err := t.chatOf(ev.Chat)
	if err != nil || chatID == "" {
		return err
	}
	id, pn, lid, revoked, editedMS, ok, err := t.target(chatID, ev.TargetMessageID, ev.IsFromMe)
	if err != nil || !ok || revoked {
		return err
	}
	kind, err := t.chatKind(chatID)
	if err != nil {
		return err
	}
	if !authorOK(kind, ev.IsFromMe, ev.IsFromMe || ev.Editor.IsSelf, pn, lid, ev.Editor) {
		return nil
	}
	at := ev.EditTimestamp
	if at.IsZero() {
		at = ib.now()
	}
	if at.UnixMilli() <= editedMS {
		return nil // an older edit never replaces a newer one
	}
	_, text, _ := mapContent(ev.Content)
	text, truncated := clampText(text, contract.MaxWhatsAppStoredTextChars)
	if strings.TrimSpace(text) == "" {
		return nil
	}
	if ev.IsFromMe {
		truncated = false
	}
	if _, err := t.exec(`UPDATE link_wa_message SET body = ?, truncated = ?, edited_ms = max(?, created_ms), version = ? WHERE message_id = ?`,
		text, boolInt(truncated), at.UnixMilli(), t.next(), id); err != nil {
		return err
	}
	if err := t.touchChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

func (ib *inbox) applyRevoke(ctx context.Context, gen uint64, ev *ProtocolRevokeEvent) error {
	if ev == nil || ev.FromThisDevice {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if ib.paused {
		return nil
	}
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, err := t.chatOf(ev.Chat)
	if err != nil {
		return err
	}
	key, valid := chatKeyFromIdentity(ev.Chat)
	if !valid {
		return nil
	}
	kind := key.kind
	targetFromMe := ev.IsFromMe
	if ev.RevokeKind == ProtocolRevokeAdmin {
		if kind != contract.WhatsAppChatGroup {
			return nil
		}
		targetFromMe = ev.TargetSender.IsSelf
	}
	id, pn, lid, revoked, _, ok, err := t.target(chatID, ev.TargetMessageID, targetFromMe)
	if err != nil || revoked {
		return err
	}
	if !ok {
		if ev.TargetMessageID == "" {
			return nil
		}
		if err := t.rememberRemoval(ev.Chat, ev.TargetMessageID, targetFromMe, ev.TargetSender, ev.Timestamp); err != nil {
			return err
		}
		return t.commit()
	}
	if ev.RevokeKind == ProtocolRevokeSender {
		if !authorOK(kind, targetFromMe, ev.IsFromMe || ev.Actor.IsSelf, pn, lid, ev.Actor) {
			return nil
		}
	} else if !targetFromMe && !ev.TargetSender.RawJID.IsEmpty() && !sameAuthor(pn, lid, ev.TargetSender) {
		return nil
	}
	if _, err := t.exec(`UPDATE link_wa_message SET revoked = 1, body = '', truncated = 0, version = ? WHERE message_id = ?`, t.next(), id); err != nil {
		return err
	}
	// Deleted for everyone: its photo goes too, cached or not.
	if err := t.forgetPhoto(id); err != nil {
		return err
	}
	if err := t.touchChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

func (ib *inbox) applyDeleteForMe(ctx context.Context, gen uint64, ev *ProtocolDeleteForMeEvent) error {
	if ev == nil || ev.MessageID == "" {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, err := t.chatOf(ev.Chat)
	if err != nil {
		return err
	}
	id, _, _, _, _, ok, err := t.target(chatID, ev.MessageID, ev.IsFromMe)
	if err != nil {
		return err
	}
	if !ok {
		if err := t.rememberRemoval(ev.Chat, ev.MessageID, ev.IsFromMe, ev.Sender, ev.Timestamp); err != nil {
			return err
		}
		return t.commit()
	}
	if err := t.removeMessage(id, chatID, string(ev.MessageID), ev.IsFromMe); err != nil {
		return err
	}
	if err := t.recountChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

// applyChatRead applies a read (or "mark as unread") from another of
// the owner's devices.
func (ib *inbox) applyChatRead(ctx context.Context, gen uint64, ev *ProtocolChatReadStateEvent) error {
	if ev == nil {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, err := t.chatOf(ev.Chat)
	if err != nil || chatID == "" {
		return err
	}
	if ev.Read {
		limit := int64(1<<62 - 1)
		if !ev.LastMessageTimestamp.IsZero() {
			limit = ev.LastMessageTimestamp.Add(time.Second).UnixMilli()
		}
		if err := t.markReadUpTo(chatID, limit, false, 0); err != nil {
			return err
		}
	} else {
		var unread int
		if err := t.tx.QueryRowContext(ctx, `SELECT unread FROM link_wa_chat WHERE chat_id = ?`, chatID).Scan(&unread); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
		if unread == 0 {
			if _, err := t.exec(`UPDATE link_wa_message SET is_read = 0, version = ? WHERE message_id =
				(SELECT message_id FROM link_wa_message WHERE chat_id = ? AND direction = 'inbound' AND revoked = 0
				 ORDER BY created_ms DESC, created_seq DESC LIMIT 1)`, t.next(), chatID); err != nil {
				return err
			}
		}
	}
	if err := t.recountChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

// The previous binary dispatches 1 using the current preference. Both
// saved choices must be invisible to it if this service is rolled back.
const (
	receiptLegacy = 1
	receiptPublic = 2
	receiptSelf   = 3
)

// markReadUpTo marks every unread inbound message of a chat created before
// limitMS read. Link phones also bound the final timestamp by arrival
// order. Reads synced from WhatsApp have no Link sequence or receipt.
func (t *itx) markReadUpTo(chatID string, limitMS int64, pending bool, throughSeq int64) error {
	receipt := 0
	if pending {
		receipt = receiptSelf
		if t.ib.readRcpt {
			receipt = receiptPublic
		}
	}
	rows, err := t.tx.QueryContext(t.ctx, `SELECT message_id FROM link_wa_message
		WHERE chat_id = ? AND direction = 'inbound' AND is_read = 0 AND created_ms < ?
		AND (? = 0 OR created_ms < ? OR created_seq <= ?)`, chatID, limitMS, throughSeq, limitMS-1, throughSeq)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		ids = append(ids, id)
	}
	rows.Close()
	for _, id := range ids {
		if _, err := t.exec(`UPDATE link_wa_message SET is_read = 1, receipt_pending = ?, version = ? WHERE message_id = ?`,
			receipt, t.next(), id); err != nil {
			return err
		}
	}
	return nil
}

// applySelfRead applies the owner's own devices reading inbound messages (a
// read-self receipt): those messages and older ones in the chat.
func (t *itx) applySelfRead(chatID string, ids []types.MessageID) error {
	var maxMS int64 = -1
	for _, wa := range ids {
		var ms int64
		err := t.tx.QueryRowContext(t.ctx, `SELECT created_ms FROM link_wa_message WHERE chat_id = ? AND wa_id = ? AND from_me = 0`,
			chatID, string(wa)).Scan(&ms)
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
		if ms > maxMS {
			maxMS = ms
		}
	}
	if maxMS < 0 {
		return nil
	}
	if err := t.markReadUpTo(chatID, maxMS+1, false, 0); err != nil {
		return err
	}
	return t.recountChat(chatID)
}

// groupMeta is what the service knows of a group.
type groupMeta struct {
	name    string
	members int
	canSend bool
	known   bool
	timer   *disappearing // the group's disappearing timer, when stated
}

// groupTimer is the disappearing timer group metadata states.
func groupTimer(m ProtocolGroupMetadata) *disappearing {
	d := &disappearing{}
	if m.IsEphemeral {
		d.Seconds = m.DisappearingTimerSecs
	}
	return d
}

// applyGroup creates or updates a group chat from its metadata.
func (ib *inbox) applyGroup(ctx context.Context, gen uint64, group types.JID, gm groupMeta, create bool) error {
	if !isValidGroupJID(group) {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, _, err := t.findChat(chatKey{kind: contract.WhatsAppChatGroup, jid: group}, create, gm.name, ib.now().UnixMilli())
	if err != nil || chatID == "" {
		return err
	}
	q := `UPDATE link_wa_chat SET version = ?`
	args := []any{t.next()}
	if n := cleanName(gm.name); n != "" {
		q += `, name = ?`
		args = append(args, n)
	}
	if gm.members > 0 {
		q += `, members = ?`
		args = append(args, gm.members)
	}
	if gm.known {
		q += `, can_send = ?, meta_known = 1`
		args = append(args, boolInt(gm.canSend))
	}
	q += ` WHERE chat_id = ?`
	args = append(args, chatID)
	if _, err := t.exec(q, args...); err != nil {
		return err
	}
	if gm.timer != nil {
		if err := t.noteTimer(chatID, gm.timer.Seconds, 0, ib.now().UnixMilli()); err != nil {
			return err
		}
	}
	return t.commit()
}

// applyGroupUpdate applies an incremental group change. It reports whether
// the group's send rights need a fresh metadata check.
func (ib *inbox) applyGroupUpdate(ctx context.Context, gen uint64, ev *ProtocolGroupUpdateEvent) (bool, error) {
	if ev == nil {
		return false, nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return false, err
	}
	defer t.rollback()
	chatID, _, err := t.findChat(chatKey{kind: contract.WhatsAppChatGroup, jid: ev.GroupJID}, false, "", 0)
	if err != nil || chatID == "" {
		return false, err
	}
	refresh := ev.AnnounceChanged || ev.SelfJoined || ev.SelfPromoted || ev.SelfDemoted || ev.Unsuspended || ev.LockedChanged
	q := `UPDATE link_wa_chat SET version = ?`
	args := []any{t.next()}
	if ev.NameChanged {
		if n := cleanName(ev.NewName); n != "" {
			q += `, name = ?`
			args = append(args, n)
		}
	}
	if ev.SelfLeft || ev.Deleted || ev.Suspended || refresh {
		// Until a fresh check says otherwise, Link may not post here.
		q += `, can_send = 0, meta_known = 0`
	}
	if d := len(ev.Joined) - len(ev.Left); d != 0 {
		q += `, members = max(0, members + ?)`
		args = append(args, d)
	}
	q += ` WHERE chat_id = ?`
	args = append(args, chatID)
	if _, err := t.exec(q, args...); err != nil {
		return false, err
	}
	if ev.EphemeralChanged {
		var secs uint32
		if ev.IsEphemeral {
			secs = ev.DisappearingTimerSecs
		}
		at := ev.Timestamp
		if at.IsZero() {
			at = ib.now()
		}
		if err := t.noteTimer(chatID, secs, 0, at.UnixMilli()); err != nil {
			return false, err
		}
	}
	if err := t.commit(); err != nil {
		return false, err
	}
	return refresh && !ev.SelfLeft && !ev.Deleted, nil
}

// applyName renames the direct chat of a peer when it exists.
func (ib *inbox) applyName(ctx context.Context, gen uint64, peer ProtocolPeerIdentity, name string, fromBook bool) error {
	k, ok := peerChatKey(peer)
	if !ok || name == "" {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	chatID, _, err := t.findChat(k, false, "", 0)
	if err != nil || chatID == "" {
		return err
	}
	if err := t.nameChat(chatID, name, fromBook); err != nil {
		return err
	}
	return t.commit()
}

// applyMappings records verified PN <-> LID pairs as aliases of the chats
// that already hold one side, merging two chats of one person.
func (ib *inbox) applyMappings(ctx context.Context, gen uint64, maps []ProtocolIdentityMapping) error {
	if len(maps) == 0 {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	for _, m := range maps {
		if !isValidDirectLIDJID(m.LID) || !isValidDirectPNJID(m.PN) {
			continue
		}
		k, ok := peerChatKey(ProtocolPeerIdentity{PN: m.PN, LID: m.LID})
		if !ok {
			continue
		}
		// A verified second alias may arrive after the original chat was deleted.
		for _, alias := range k.aliases() {
			if _, err := t.exec(`INSERT OR IGNORE INTO link_wa_deleted
				SELECT ?, wa_id, from_me, sender_pn, sender_lid, created_ms FROM link_wa_deleted WHERE jid IN (?, ?)`,
				alias, jidString(k.pn), jidString(k.lid)); err != nil {
				return err
			}
		}
		// In a group the chat stays the same, but the author can replay under
		// either name. Only fill the missing half of a verified identity.
		// If the mapping arrives while the message is live, rememberDeleted
		// must be able to copy both names later. No displayed fields change.
		if _, err := t.exec(`UPDATE link_wa_message SET sender_pn = ? WHERE sender_lid = ? AND sender_pn = ''`,
			jidString(k.pn), jidString(k.lid)); err != nil {
			return err
		}
		if _, err := t.exec(`UPDATE link_wa_message SET sender_lid = ? WHERE sender_pn = ? AND sender_lid = ''`,
			jidString(k.lid), jidString(k.pn)); err != nil {
			return err
		}
		if _, err := t.exec(`UPDATE OR IGNORE link_wa_deleted SET sender_pn = ? WHERE sender_lid = ? AND sender_pn = ''`,
			jidString(k.pn), jidString(k.lid)); err != nil {
			return err
		}
		if _, err := t.exec(`UPDATE OR IGNORE link_wa_deleted SET sender_lid = ? WHERE sender_pn = ? AND sender_lid = ''`,
			jidString(k.lid), jidString(k.pn)); err != nil {
			return err
		}
		id, _, err := t.findChat(k, false, "", 0)
		if err != nil {
			return err
		}
		if id == "" {
			if err := t.syncMute(k, ""); err != nil {
				return err
			}
		}
	}
	return t.commit()
}

// applyMute records a chat's mute from another of the owner's devices: until
// (unix ms), -1 for always, 0 for not muted.
func (ib *inbox) applyMute(ctx context.Context, gen uint64, ci ProtocolChatIdentity, until int64, at time.Time) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	k, ok := chatKeyFromIdentity(ci)
	if !ok {
		return nil
	}
	if at.IsZero() {
		at = ib.now()
	}
	// One sequence per arriving setting, shared by every verified name for it.
	// Keep it separate from the public changes cursor while no chat exists.
	var seq int64
	if err := t.tx.QueryRowContext(ctx, `SELECT coalesce(max(seq), 0) + 1 FROM link_wa_mute`).Scan(&seq); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	for _, jid := range k.aliases() {
		// A mapping may already have joined these settings before the first
		// message arrived, or the chat (and its aliases) may have been deleted.
		if _, err := t.exec(`UPDATE link_wa_mute SET until_ms = ?, at_ms = ?, seq = ?
			WHERE seq = (SELECT seq FROM link_wa_mute WHERE jid = ?) AND at_ms <= ?`, until, at.UnixMilli(), seq, jid, at.UnixMilli()); err != nil {
			return err
		}
		if err := t.storeMute(jid, until, at.UnixMilli(), seq); err != nil {
			return err
		}
	}
	id, _, err := t.findChat(k, false, "", 0)
	if err != nil {
		return err
	}
	if id == "" && len(k.aliases()) > 1 {
		if err := t.syncMute(k, ""); err != nil {
			return err
		}
	}
	return t.commit()
}

func (t *itx) storeMute(jid string, until, at, seq int64) error {
	_, err := t.exec(`INSERT INTO link_wa_mute(jid, until_ms, at_ms, seq) VALUES (?, ?, ?, ?)
		ON CONFLICT(jid) DO UPDATE SET until_ms = excluded.until_ms, at_ms = excluded.at_ms, seq = excluded.seq
		WHERE (excluded.at_ms, excluded.seq) > (link_wa_mute.at_ms, link_wa_mute.seq)`, jid, until, at, seq)
	return err
}

// Resolve the newest setting across verified aliases before computing the
// badge or a push. A mapping can arrive before either alias has a chat.
func (t *itx) syncMute(k chatKey, chatID string) error {
	var until, at, seq int64
	aliases := k.aliases()
	err := t.tx.QueryRowContext(t.ctx, `SELECT until_ms, at_ms, seq FROM link_wa_mute
		WHERE jid IN (?, ?) OR jid IN (SELECT jid FROM link_wa_alias WHERE chat_id = ?)
		ORDER BY at_ms DESC, seq DESC LIMIT 1`, aliases[0], aliases[len(aliases)-1], chatID).Scan(&until, &at, &seq)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	// findChat has already recorded every supplied alias. Copy only missing
	// or stale settings so a later sweep cannot resurrect an older mute.
	if chatID != "" {
		if _, err := t.exec(`INSERT INTO link_wa_mute(jid, until_ms, at_ms, seq)
			SELECT jid, ?, ?, ? FROM link_wa_alias WHERE chat_id = ?
			ON CONFLICT(jid) DO UPDATE SET until_ms = excluded.until_ms, at_ms = excluded.at_ms, seq = excluded.seq
			WHERE link_wa_mute.seq != excluded.seq`, until, at, seq, chatID); err != nil {
			return err
		}
	} else {
		for _, jid := range aliases {
			if err := t.storeMute(jid, until, at, seq); err != nil {
				return err
			}
		}
		return nil
	}
	var old int64
	if err := t.tx.QueryRowContext(t.ctx, `SELECT muted_until_ms FROM link_wa_chat WHERE chat_id=?`, chatID).Scan(&old); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if old == until {
		return nil
	}
	_, err = t.exec(`UPDATE link_wa_chat SET muted_until_ms = ?, version = ? WHERE chat_id = ?`, until, t.next(), chatID)
	return err
}

// applyClear removes a chat's messages (cleared on another device), or
// the whole chat (deleted).
func (ib *inbox) applyClear(ctx context.Context, gen uint64, ci ProtocolChatIdentity, at time.Time, deleteChat bool) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	if err := t.rememberRemoval(ci, "", false, ProtocolPeerIdentity{}, at); err != nil {
		return err
	}
	chatID, err := t.chatOf(ci)
	if err != nil {
		return err
	}
	if chatID == "" {
		return t.commit()
	}
	if deleteChat {
		if err := t.removeChat(chatID); err != nil {
			return err
		}
		return t.commit()
	}
	rows, err := t.tx.QueryContext(ctx, `SELECT message_id, wa_id, from_me FROM link_wa_message WHERE chat_id = ?`, chatID)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type v struct {
		id, wa string
		fm     int
	}
	var vs []v
	for rows.Next() {
		var x v
		if err := rows.Scan(&x.id, &x.wa, &x.fm); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		vs = append(vs, x)
	}
	rows.Close()
	for _, x := range vs {
		if err := t.removeMessage(x.id, chatID, x.wa, x.fm == 1); err != nil {
			return err
		}
	}
	if err := t.recountChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

// chatIDFor finds the chat of an identity without changing anything.
func (ib *inbox) chatIDFor(ctx context.Context, gen uint64, ci ProtocolChatIdentity) (contract.WhatsAppChatID, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return "", err
	}
	defer t.rollback()
	id, err := t.chatOf(ci)
	return contract.WhatsAppChatID(id), err
}

// groupsWithoutMeta lists group chats whose send rights are unknown.
func (ib *inbox) groupsWithoutMeta(ctx context.Context, max int) ([]types.JID, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	rows, err := ib.db.QueryContext(ctx, `SELECT jid FROM link_wa_chat WHERE kind = 'group' AND meta_known = 0
		ORDER BY last_activity_ms DESC LIMIT ?`, max)
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	defer rows.Close()
	var out []types.JID
	for rows.Next() {
		var s string
		if err := rows.Scan(&s); err != nil {
			return nil, newAPIError(500, ErrCodeDatabase)
		}
		if j, err := types.ParseJID(s); err == nil && isValidGroupJID(j) {
			out = append(out, j)
		}
	}
	return out, nil
}

// fallbackDisappearing is how long a disappearing message lives when
// neither it nor its chat says: the shortest timer WhatsApp offers.
const fallbackDisappearing = 24 * time.Hour

// noteTimer records what Link learned of a chat's disappearing timer at
// atMS (0 seconds: off). Older news never replaces newer; settingTS, when
// known, is when the timer was set (Unix seconds).
func (t *itx) noteTimer(chatID string, secs uint32, settingTS, atMS int64) error {
	_, err := t.exec(`INSERT INTO link_wa_timer (chat_id, secs, setting_ts, at_ms) VALUES (?, ?, ?, ?)
		ON CONFLICT(chat_id) DO UPDATE SET
			setting_ts = CASE WHEN excluded.setting_ts > 0 THEN excluded.setting_ts
				WHEN excluded.secs = link_wa_timer.secs THEN link_wa_timer.setting_ts ELSE 0 END,
			secs = excluded.secs, at_ms = excluded.at_ms
		WHERE excluded.at_ms >= link_wa_timer.at_ms`, chatID, int64(secs), settingTS, atMS)
	return err
}

// chatTimer is a chat's known disappearing timer; zero when off or not
// known.
func (t *itx) chatTimer(chatID string) (disappearing, error) {
	var d disappearing
	var secs int64
	err := t.tx.QueryRowContext(t.ctx, `SELECT secs, setting_ts FROM link_wa_timer WHERE chat_id = ?`, chatID).Scan(&secs, &d.SettingTS)
	if errors.Is(err, sql.ErrNoRows) {
		return disappearing{}, nil
	}
	if err != nil {
		return disappearing{}, newAPIError(500, ErrCodeDatabase)
	}
	if secs <= 0 || secs > int64(^uint32(0)) {
		return disappearing{}, nil
	}
	d.Seconds = uint32(secs)
	return d, nil
}

// applyTimer records a chat's disappearing-timer change, from the owner or the
// other person.
func (ib *inbox) applyTimer(ctx context.Context, gen uint64, ev *ProtocolChatEphemeralEvent) error {
	if ev == nil {
		return nil
	}
	key, ok := chatKeyFromIdentity(ev.Chat)
	if !ok {
		return nil
	}
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	at := ev.Timestamp
	if at.IsZero() || at.After(ib.now().Add(time.Minute)) {
		at = ib.now()
	}
	// A timer can be the first event for a contact. Keep it even before
	// the first text. No message or unread badge is generated.
	chatID, _, err := t.findChat(key, key.kind == contract.WhatsAppChatDirect && ev.ExpirationSeconds > 0, "", at.UnixMilli())
	if err != nil || chatID == "" {
		return err
	}
	if err := t.noteTimer(chatID, ev.ExpirationSeconds, at.Unix(), at.UnixMilli()); err != nil {
		return err
	}
	return t.commit()
}
