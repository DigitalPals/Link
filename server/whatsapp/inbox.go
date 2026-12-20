package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"errors"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The inbox is link-whatsapp's private message store for the device API
// (docs/call-service-api.md 4.20). It lives in the same AES-XTS encrypted
// SQLite database as the Whatsmeow session, so message text, names,
// numbers, search input, send records and their digests are never written
// in plaintext. Nothing here logs.
//
// Every change of a chat or message takes the next value of the store's
// change sequence as its version; removals leave a tombstone with their
// own sequence value. A changes cursor is the store's epoch and a sequence
// value. A new link, a remote logout or a different linked account purges
// the store and starts a new epoch, so no cursor, id or callback of an
// earlier link applies to the new one.
//
// Locking: inbox.mu serialises every read and write of the inbox tables and
// guards the in-memory state. Callers never hold the service mutex while
// they take inbox.mu, and the inbox never calls Whatsmeow or the network:
// the database has a single connection that Whatsmeow's own store shares,
// so any store lookup must happen before a transaction begins.

const inboxSchemaSQL = `
CREATE TABLE IF NOT EXISTS link_wa_meta (
	k TEXT PRIMARY KEY,
	v TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS link_wa_chat (
	chat_id TEXT PRIMARY KEY,
	kind TEXT NOT NULL,
	jid TEXT NOT NULL,
	pn TEXT NOT NULL DEFAULT '',
	lid TEXT NOT NULL DEFAULT '',
	name TEXT NOT NULL DEFAULT '',
	phone TEXT NOT NULL DEFAULT '',
	members INTEGER NOT NULL DEFAULT 0,
	unread INTEGER NOT NULL DEFAULT 0,
	muted_until_ms INTEGER NOT NULL DEFAULT 0,
	can_send INTEGER NOT NULL DEFAULT 0,
	meta_known INTEGER NOT NULL DEFAULT 0,
	self_chat INTEGER NOT NULL DEFAULT 0,
	last_activity_ms INTEGER NOT NULL,
	version INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS link_wa_chat_order ON link_wa_chat(last_activity_ms, chat_id);
CREATE INDEX IF NOT EXISTS link_wa_chat_version ON link_wa_chat(version);
CREATE TABLE IF NOT EXISTS link_wa_alias (
	jid TEXT PRIMARY KEY,
	chat_id TEXT NOT NULL REFERENCES link_wa_chat(chat_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS link_wa_alias_chat ON link_wa_alias(chat_id);
CREATE TABLE IF NOT EXISTS link_wa_message (
	message_id TEXT PRIMARY KEY,
	chat_id TEXT NOT NULL REFERENCES link_wa_chat(chat_id) ON DELETE CASCADE,
	wa_id TEXT NOT NULL,
	from_me INTEGER NOT NULL,
	sender_pn TEXT NOT NULL DEFAULT '',
	sender_lid TEXT NOT NULL DEFAULT '',
	direction TEXT NOT NULL,
	kind TEXT NOT NULL,
	body TEXT NOT NULL DEFAULT '',
	truncated INTEGER NOT NULL DEFAULT 0,
	duration_s INTEGER NOT NULL DEFAULT 0,
	sender_name TEXT NOT NULL DEFAULT '',
	sender_phone TEXT NOT NULL DEFAULT '',
	status TEXT NOT NULL,
	failure TEXT NOT NULL DEFAULT '',
	origin TEXT NOT NULL DEFAULT '',
	sent_by_device TEXT NOT NULL DEFAULT '',
	sent_by_name TEXT NOT NULL DEFAULT '',
	created_ms INTEGER NOT NULL,
	sent_ms INTEGER NOT NULL DEFAULT 0,
	edited_ms INTEGER NOT NULL DEFAULT 0,
	revoked INTEGER NOT NULL DEFAULT 0,
	expires_ms INTEGER NOT NULL DEFAULT 0,
	is_read INTEGER NOT NULL DEFAULT 1,
	receipt_pending INTEGER NOT NULL DEFAULT 0,
	notify INTEGER NOT NULL DEFAULT 0,
	created_seq INTEGER NOT NULL,
	version INTEGER NOT NULL,
	dispatch_ms INTEGER NOT NULL DEFAULT 0,
	group_recipients INTEGER NOT NULL DEFAULT 0,
	raw_chat TEXT NOT NULL DEFAULT '',
	raw_sender TEXT NOT NULL DEFAULT '',
	UNIQUE(chat_id, wa_id, from_me)
);
CREATE INDEX IF NOT EXISTS link_wa_message_lid ON link_wa_message(sender_lid) WHERE sender_pn = '';
CREATE INDEX IF NOT EXISTS link_wa_message_pn ON link_wa_message(sender_pn) WHERE sender_lid = '';
CREATE INDEX IF NOT EXISTS link_wa_message_order ON link_wa_message(chat_id, created_ms, message_id);
CREATE INDEX IF NOT EXISTS link_wa_message_arrival ON link_wa_message(chat_id, created_ms, created_seq);
CREATE INDEX IF NOT EXISTS link_wa_message_all ON link_wa_message(created_ms, message_id);
CREATE INDEX IF NOT EXISTS link_wa_message_version ON link_wa_message(version);
CREATE INDEX IF NOT EXISTS link_wa_message_wa ON link_wa_message(wa_id);
DROP INDEX IF EXISTS link_wa_message_receipt;
CREATE INDEX IF NOT EXISTS link_wa_queued_reads ON link_wa_message(created_ms) WHERE receipt_pending > 0;
CREATE TABLE IF NOT EXISTS link_wa_receipt (
	message_id TEXT NOT NULL REFERENCES link_wa_message(message_id) ON DELETE CASCADE,
	actor TEXT NOT NULL,
	level INTEGER NOT NULL,
	PRIMARY KEY (message_id, actor)
);
CREATE INDEX IF NOT EXISTS link_wa_message_expiry ON link_wa_message(expires_ms) WHERE expires_ms > 0;
CREATE TABLE IF NOT EXISTS link_wa_timer (
	chat_id TEXT PRIMARY KEY REFERENCES link_wa_chat(chat_id) ON DELETE CASCADE,
	secs INTEGER NOT NULL,
	setting_ts INTEGER NOT NULL DEFAULT 0,
	at_ms INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS link_wa_roster (
	message_id TEXT NOT NULL REFERENCES link_wa_message(message_id) ON DELETE CASCADE,
	alias TEXT NOT NULL,
	member INTEGER NOT NULL,
	PRIMARY KEY (message_id, alias)
);
CREATE TABLE IF NOT EXISTS link_wa_mute (
	jid TEXT PRIMARY KEY, until_ms INTEGER NOT NULL, at_ms INTEGER NOT NULL, seq INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS link_wa_mute_seq ON link_wa_mute(seq);
CREATE TABLE IF NOT EXISTS link_wa_deleted (
	jid TEXT NOT NULL, wa_id TEXT NOT NULL, from_me INTEGER NOT NULL,
	sender_pn TEXT NOT NULL, sender_lid TEXT NOT NULL, created_ms INTEGER NOT NULL,
	PRIMARY KEY (jid, wa_id, from_me, sender_pn, sender_lid)
);
CREATE INDEX IF NOT EXISTS link_wa_deleted_age ON link_wa_deleted(created_ms);
CREATE INDEX IF NOT EXISTS link_wa_deleted_lid ON link_wa_deleted(sender_lid) WHERE sender_pn = '';
CREATE INDEX IF NOT EXISTS link_wa_deleted_pn ON link_wa_deleted(sender_pn) WHERE sender_lid = '';
CREATE TABLE IF NOT EXISTS link_wa_removed (
	seq INTEGER PRIMARY KEY,
	kind TEXT NOT NULL,
	id TEXT NOT NULL,
	chat_id TEXT NOT NULL DEFAULT '',
	wa_id TEXT NOT NULL DEFAULT '',
	from_me INTEGER NOT NULL DEFAULT 0,
	at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS link_wa_removed_wa ON link_wa_removed(chat_id, wa_id, from_me);
CREATE TABLE IF NOT EXISTS link_wa_send (
	device_id TEXT NOT NULL,
	idem_key TEXT NOT NULL,
	digest BLOB NOT NULL,
	message_id TEXT NOT NULL DEFAULT '',
	state TEXT NOT NULL,
	created_ms INTEGER NOT NULL,
	PRIMARY KEY (device_id, idem_key)
);
CREATE TABLE IF NOT EXISTS link_wa_rate (
	id INTEGER PRIMARY KEY,
	bucket TEXT NOT NULL,
	at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS link_wa_rate_bucket ON link_wa_rate(bucket, at_ms);
`

// Meta keys.
const (
	metaEpoch        = "epoch"
	metaSeq          = "seq"
	metaPrunedSeq    = "pruned_seq"
	metaAccountTag   = "account_tag"
	metaLinkedAtMS   = "linked_at_ms"
	metaLastConnMS   = "last_connected_ms"
	metaPaused       = "paused"
	metaReadReceipts = "read_receipts"
	metaLoggedOut    = "logged_out"
	// retiredTag replaces the account tag the moment a link ends (an
	// unlink, a remote logout): it matches no device, so a purge that
	// fails or never runs (a crash) still leaves the history unreadable,
	// and the next start or link purges it.
	retiredTag         = "retired"
	accountTagDomain   = "link-whatsapp:account:v1:"
	sendDigestDomain   = "link-whatsapp:send:v1:"
	maxNameRunes       = contract.MaxWhatsAppNameChars
	maxPendingReceipts = 256
	maxTypingEntries   = 256
	// responseBudget keeps every bridge answer below the 4 MiB cap with
	// room for the envelope: pages stop early when they would pass it.
	responseBudget = 3 << 20
)

// Send record states.
const (
	sendReserved   = "reserved"   // reserved, never handed to WhatsApp
	sendDispatched = "dispatched" // handed over (or about to be): never again
	sendFenced     = "fenced"     // looked up before it arrived: never sent
	sendOrphaned   = "orphaned"   // its link was replaced: outcome unknown here
)

var errInboxStale = errors.New("inbox generation changed")

type typingEntry struct {
	state     contract.WhatsAppTypingState
	sender    string
	expiresAt time.Time
}

// inbox is the private message store and change feed.
type inbox struct {
	db     *sql.DB
	macKey []byte
	now    func() time.Time

	// sig moves whenever the store, the status or typing changes. It has
	// its own lock, so a status change never waits for a busy store.
	sig liveSignal

	mu       sync.Mutex
	epoch    string
	seq      int64
	gen      uint64
	typing   map[contract.WhatsAppChatID]typingEntry
	pending  map[string][]pendingReceipt
	nPending int
	paused   bool
	readRcpt bool
	// tag is the account tag the store is bound to (metaAccountTag).
	tag string
	// sealed: a purge is due or failed. No history is served until a
	// purge succeeds (historyOpen); sealLoggedOut is what it records.
	sealed        bool
	sealLoggedOut bool

	klMu     sync.Mutex
	keyLocks map[string]*keyLock
}

type keyLock struct {
	ch   chan struct{}
	refs int
}

// liveSignal is a counter with a channel closed at each move.
type liveSignal struct {
	mu   sync.Mutex
	live int64
	ch   chan struct{}
}

func (l *liveSignal) bump() {
	l.mu.Lock()
	l.live++
	close(l.ch)
	l.ch = make(chan struct{})
	l.mu.Unlock()
}

func (l *liveSignal) wait() (<-chan struct{}, int64) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.ch, l.live
}

func openInbox(ctx context.Context, db *sql.DB, macKey []byte, now func() time.Time) (*inbox, error) {
	if db == nil || len(macKey) == 0 {
		return nil, newAPIError(500, ErrCodeInvalidConfig)
	}
	if now == nil {
		now = time.Now
	}
	if _, err := db.ExecContext(ctx, inboxSchemaSQL); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	if _, err := db.ExecContext(ctx, photoSchemaSQL); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	ib := &inbox{
		db:       db,
		macKey:   append([]byte(nil), macKey...),
		now:      now,
		sig:      liveSignal{live: now().UnixMilli(), ch: make(chan struct{})},
		typing:   make(map[contract.WhatsAppChatID]typingEntry),
		pending:  make(map[string][]pendingReceipt),
		keyLocks: make(map[string]*keyLock),
		readRcpt: true,
	}
	if err := ib.load(ctx); err != nil {
		return nil, err
	}
	return ib, nil
}

func (ib *inbox) load(ctx context.Context) error {
	tx, err := ib.db.BeginTx(ctx, nil)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	defer tx.Rollback()
	// A queued read from an older service has no saved privacy choice.
	// Keep it private, including if the old worker later opens this store.
	if _, err := tx.ExecContext(ctx, `UPDATE link_wa_message SET receipt_pending = ? WHERE receipt_pending = ?`, receiptSelf, receiptLegacy); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	epoch, _ := getMeta(ctx, tx, metaEpoch)
	if len(epoch) != contract.WhatsAppEpochLength {
		epoch = contract.NewWhatsAppEpoch()
		if err := setMeta(ctx, tx, metaEpoch, epoch); err != nil {
			return err
		}
		if err := setMeta(ctx, tx, metaSeq, "0"); err != nil {
			return err
		}
	}
	seqText, _ := getMeta(ctx, tx, metaSeq)
	seq, _ := strconv.ParseInt(seqText, 10, 64)
	paused, _ := getMeta(ctx, tx, metaPaused)
	rr, _ := getMeta(ctx, tx, metaReadReceipts)
	tag, _ := getMeta(ctx, tx, metaAccountTag)
	// Every attempt left queued never reached WhatsApp: it failed. Every
	// attempt left sending may have arrived: it is uncertain, never resent.
	rows, err := tx.QueryContext(ctx, `SELECT message_id, chat_id, status FROM link_wa_message
		WHERE direction = 'outbound' AND status IN ('queued', 'sending')`)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type fix struct{ id, chat, status string }
	var fixes []fix
	for rows.Next() {
		var f fix
		if err := rows.Scan(&f.id, &f.chat, &f.status); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		fixes = append(fixes, f)
	}
	rows.Close()
	for _, f := range fixes {
		seq++
		var q string
		var args []any
		if f.status == string(contract.WhatsAppQueued) {
			q = `UPDATE link_wa_message SET status = 'failed', failure = ?, version = ? WHERE message_id = ?`
			args = []any{string(contract.WhatsAppFailureOfflineTooLong), seq, f.id}
		} else {
			q = `UPDATE link_wa_message SET status = 'uncertain', version = ? WHERE message_id = ?`
			args = []any{seq, f.id}
		}
		if _, err := tx.ExecContext(ctx, q, args...); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
		seq++
		if _, err := tx.ExecContext(ctx, `UPDATE link_wa_chat SET version = ? WHERE chat_id = ?`, seq, f.chat); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
	}
	// A reservation that never became a dispatch belongs to a failed message.
	if _, err := tx.ExecContext(ctx, `UPDATE link_wa_send SET state = ? WHERE state = ?`, sendDispatched, sendReserved); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if err := setMeta(ctx, tx, metaSeq, strconv.FormatInt(seq, 10)); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	ib.epoch, ib.seq = epoch, seq
	ib.paused = paused == "1"
	ib.readRcpt = rr != "0"
	ib.tag = tag
	return nil
}

func getMeta(ctx context.Context, q queryer, k string) (string, error) {
	var v string
	err := q.QueryRowContext(ctx, `SELECT v FROM link_wa_meta WHERE k = ?`, k).Scan(&v)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", newAPIError(500, ErrCodeDatabase)
	}
	return v, nil
}

func setMeta(ctx context.Context, tx *sql.Tx, k, v string) error {
	if _, err := tx.ExecContext(ctx, `INSERT INTO link_wa_meta (k, v) VALUES (?, ?)
		ON CONFLICT(k) DO UPDATE SET v = excluded.v`, k, v); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	return nil
}

type queryer interface {
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
}

// ---------------------------------------------------------------------------
// Transactions and the change sequence

// itx is one write transaction of the inbox. Callers hold ib.mu.
type itx struct {
	ib      *inbox
	tx      *sql.Tx
	ctx     context.Context
	seq     int64
	touched bool
}

func (ib *inbox) beginLocked(ctx context.Context) (*itx, error) {
	tx, err := ib.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	return &itx{ib: ib, tx: tx, ctx: ctx, seq: ib.seq}, nil
}

func (t *itx) next() int64 {
	t.seq++
	t.touched = true
	return t.seq
}

func (t *itx) exec(q string, args ...any) (sql.Result, error) {
	res, err := t.tx.ExecContext(t.ctx, q, args...)
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	return res, nil
}

func (t *itx) commit() error {
	if t.touched {
		if err := setMeta(t.ctx, t.tx, metaSeq, strconv.FormatInt(t.seq, 10)); err != nil {
			_ = t.tx.Rollback()
			return err
		}
	}
	if err := t.tx.Commit(); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if t.touched {
		t.ib.seq = t.seq
		t.ib.bumpLocked()
	}
	return nil
}

func (t *itx) rollback() { _ = t.tx.Rollback() }

// bumpLocked moves the live counter and wakes every long poll.
func (ib *inbox) bumpLocked() { ib.sig.bump() }

// bump moves the live counter without the store lock (a status change).
func (ib *inbox) bump() { ib.sig.bump() }

func (t *itx) touchChat(chatID string) error {
	_, err := t.exec(`UPDATE link_wa_chat SET version = ? WHERE chat_id = ?`, t.next(), chatID)
	return err
}

// recountChat recomputes a chat's unread count and last activity.
func (t *itx) recountChat(chatID string) error {
	_, err := t.exec(`UPDATE link_wa_chat SET
		unread = (SELECT count(*) FROM link_wa_message WHERE chat_id = ?1 AND direction = 'inbound' AND is_read = 0),
		last_activity_ms = max(last_activity_ms, coalesce((SELECT max(created_ms) FROM link_wa_message WHERE chat_id = ?1), 0)),
		version = ?2
		WHERE chat_id = ?1`, chatID, t.next())
	return err
}

func (t *itx) tombstone(kind, id, chatID, waID string, fromMe bool) error {
	_, err := t.exec(`INSERT INTO link_wa_removed (seq, kind, id, chat_id, wa_id, from_me, at_ms) VALUES (?, ?, ?, ?, ?, ?, ?)`,
		t.next(), kind, id, chatID, waID, boolInt(fromMe), t.ib.now().UnixMilli())
	return err
}

// Changes-feed tombstones use short-lived Link IDs. Keep the protocol
// identity (never the content) for as long as a replay can be ingested.
func (t *itx) rememberDeleted(chatID, messageID string) error {
	q := `INSERT OR IGNORE INTO link_wa_deleted
		SELECT a.jid, m.wa_id, m.from_me, m.sender_pn, m.sender_lid, m.created_ms
		FROM link_wa_message m JOIN link_wa_alias a ON a.chat_id = m.chat_id
		WHERE m.chat_id = ?`
	args := []any{chatID}
	if messageID != "" {
		q += " AND m.message_id = ?"
		args = append(args, messageID)
	}
	_, err := t.exec(q, args...)
	return err
}

// removeMessage deletes one message and leaves a tombstone, so it never
// comes back from a replay.
func (t *itx) removeMessage(messageID, chatID, waID string, fromMe bool) error {
	if err := t.rememberDeleted(chatID, messageID); err != nil {
		return err
	}
	if _, err := t.exec(`DELETE FROM link_wa_message WHERE message_id = ?`, messageID); err != nil {
		return err
	}
	return t.tombstone("message", messageID, chatID, waID, fromMe)
}

// removeChat deletes a chat with its messages and aliases, tombstoning the
// chat and each message.
func (t *itx) removeChat(chatID string) error {
	if err := t.rememberDeleted(chatID, ""); err != nil {
		return err
	}
	rows, err := t.tx.QueryContext(t.ctx, `SELECT message_id, wa_id, from_me FROM link_wa_message WHERE chat_id = ?`, chatID)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type m struct {
		id, wa string
		fromMe bool
	}
	var ms []m
	for rows.Next() {
		var x m
		var fm int
		if err := rows.Scan(&x.id, &x.wa, &fm); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		x.fromMe = fm == 1
		ms = append(ms, x)
	}
	rows.Close()
	for _, x := range ms {
		if err := t.tombstone("message", x.id, chatID, x.wa, x.fromMe); err != nil {
			return err
		}
	}
	if _, err := t.exec(`DELETE FROM link_wa_chat WHERE chat_id = ?`, chatID); err != nil {
		return err
	}
	return t.tombstone("chat", chatID, "", "", false)
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

// ---------------------------------------------------------------------------
// Epochs, accounts and settings

func (ib *inbox) accountTag(jid string) string {
	m := hmac.New(sha256.New, ib.macKey)
	_, _ = m.Write([]byte(accountTagDomain))
	_, _ = m.Write([]byte(jid))
	return hexString(m.Sum(nil))
}

func hexString(b []byte) string {
	const digits = "0123456789abcdef"
	out := make([]byte, 2*len(b))
	for i, c := range b {
		out[2*i], out[2*i+1] = digits[c>>4], digits[c&0x0f]
	}
	return string(out)
}

// adoptAccount binds the store to the linked device jid (user, device
// number and server). The first device with the bridge keeps its store; a
// different device (a new link, another account) purges it and starts a
// new epoch. It reports whether it purged.
func (ib *inbox) adoptAccount(ctx context.Context, jid string) (bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.adoptAccountLocked(ctx, jid)
}

func (ib *inbox) adoptAccountLocked(ctx context.Context, jid string) (bool, error) {
	if jid == "" {
		return false, nil
	}
	tag := ib.accountTag(jid)
	cur, err := getMeta(ctx, ib.db, metaAccountTag)
	if err != nil {
		return false, err
	}
	if cur == tag {
		return false, nil
	}
	if cur == "" {
		// A session linked before the bridge existed keeps working: its
		// store starts now, in the epoch it already has.
		tx, err := ib.beginLocked(ctx)
		if err != nil {
			return false, err
		}
		if err := setMeta(ctx, tx.tx, metaAccountTag, tag); err != nil {
			tx.rollback()
			return false, err
		}
		if err := setMeta(ctx, tx.tx, metaLinkedAtMS, strconv.FormatInt(ib.now().UnixMilli(), 10)); err != nil {
			tx.rollback()
			return false, err
		}
		if err := setMeta(ctx, tx.tx, metaLoggedOut, ""); err != nil {
			tx.rollback()
			return false, err
		}
		if err := tx.commit(); err != nil {
			return false, err
		}
		ib.tag = tag
		ib.bumpLocked()
		return false, nil
	}
	if err := ib.purgeLocked(ctx, tag, false); err != nil {
		return false, err
	}
	return true, nil
}

// purge clears the whole store and starts a new epoch: after an unlink,
// a remote logout (loggedOut), or before a new link. Fenced send keys
// stay fenced; every other send record keeps only its key and digest, so
// a replay is never sent again and its outcome reads as unknown.
func (ib *inbox) purge(ctx context.Context, loggedOut bool) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.purgeLocked(ctx, "", loggedOut)
}

func (ib *inbox) purgeLocked(ctx context.Context, tag string, loggedOut bool) error {
	// Until this commits, nothing of the store is served (historyOpen).
	ib.sealed, ib.sealLoggedOut = true, loggedOut
	tx, err := ib.db.BeginTx(ctx, nil)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	defer tx.Rollback()
	for _, q := range []string{
		`DELETE FROM link_wa_receipt`,
		`DELETE FROM link_wa_roster`,
		`DELETE FROM link_wa_photo`,
		`DELETE FROM link_wa_message`,
		`DELETE FROM link_wa_alias`,
		`DELETE FROM link_wa_timer`,
		`DELETE FROM link_wa_chat`,
		`DELETE FROM link_wa_removed`,
		`DELETE FROM link_wa_deleted`,
		`DELETE FROM link_wa_mute`,
	} {
		if _, err := tx.ExecContext(ctx, q); err != nil {
			return newAPIError(500, ErrCodeDatabase)
		}
	}
	if _, err := tx.ExecContext(ctx, `UPDATE link_wa_send SET state = ?, message_id = '' WHERE state != ?`, sendOrphaned, sendFenced); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	epoch := contract.NewWhatsAppEpoch()
	for k, v := range map[string]string{
		metaEpoch: epoch, metaSeq: "0", metaPrunedSeq: "0", metaAccountTag: tag, metaPaused: "",
		metaLinkedAtMS: strconv.FormatInt(ib.now().UnixMilli(), 10), metaLoggedOut: map[bool]string{true: "1"}[loggedOut],
	} {
		if err := setMeta(ctx, tx, k, v); err != nil {
			return err
		}
	}
	if err := tx.Commit(); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	ib.epoch, ib.seq = epoch, 0
	ib.gen++
	ib.tag, ib.sealed = tag, false
	ib.paused = false
	ib.typing = make(map[contract.WhatsAppChatID]typingEntry)
	ib.pending = make(map[string][]pendingReceipt)
	ib.nPending = 0
	ib.bumpLocked()
	return nil
}

// retire ends the store's link before its purge: history closes at once,
// and durably (retiredTag), so a purge that fails, or a stop before it,
// never leaves the old history readable under this or another link.
func (ib *inbox) retire(ctx context.Context, loggedOut bool) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	ib.retireLocked(ctx, loggedOut)
}

func (ib *inbox) retireLocked(ctx context.Context, loggedOut bool) {
	ib.sealed, ib.sealLoggedOut = true, loggedOut
	tx, err := ib.db.BeginTx(ctx, nil)
	if err != nil {
		return
	}
	defer tx.Rollback()
	if setMeta(ctx, tx, metaAccountTag, retiredTag) != nil {
		return
	}
	if loggedOut && setMeta(ctx, tx, metaLoggedOut, "1") != nil {
		return
	}
	if tx.Commit() == nil {
		ib.tag = retiredTag
		ib.bumpLocked()
	}
}

// historyOpen reports whether the store may be read for the linked
// device jid: it is bound to that device and no purge is due.
func (ib *inbox) historyOpen(jid string) bool {
	if jid == "" {
		return false
	}
	tag := ib.accountTag(jid)
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return !ib.sealed && ib.tag == tag
}

func (ib *inbox) isSealed() bool {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.sealed
}

// retryPurge runs a purge that is due (one that failed), once. It reports
// whether it purged.
func (ib *inbox) retryPurge(ctx context.Context) (bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if !ib.sealed {
		return false, nil
	}
	if err := ib.purgeLocked(ctx, "", ib.sealLoggedOut); err != nil {
		return false, err
	}
	return true, nil
}

// generation is the current purge generation: work that started before a
// purge carries the old value and is dropped.
func (ib *inbox) generation() uint64 {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.gen
}

func (ib *inbox) loggedOut(ctx context.Context) bool {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	v, _ := getMeta(ctx, ib.db, metaLoggedOut)
	return v == "1"
}

func (ib *inbox) settings() (paused, readReceipts bool) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.paused, ib.readRcpt
}

func (ib *inbox) saveSettings(ctx context.Context, paused, readReceipts *bool) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	tx, err := ib.beginLocked(ctx)
	if err != nil {
		return err
	}
	if paused != nil {
		if err := setMeta(ctx, tx.tx, metaPaused, map[bool]string{true: "1"}[*paused]); err != nil {
			tx.rollback()
			return err
		}
	}
	if readReceipts != nil {
		if err := setMeta(ctx, tx.tx, metaReadReceipts, map[bool]string{true: "1", false: "0"}[*readReceipts]); err != nil {
			tx.rollback()
			return err
		}
	}
	if err := tx.commit(); err != nil {
		return err
	}
	if paused != nil {
		ib.paused = *paused
	}
	if readReceipts != nil {
		ib.readRcpt = *readReceipts
	}
	ib.bumpLocked()
	return nil
}

func (ib *inbox) markConnectedLocked(ctx context.Context) {
	tx, err := ib.beginLocked(ctx)
	if err != nil {
		return
	}
	if setMeta(ctx, tx.tx, metaLastConnMS, strconv.FormatInt(ib.now().UnixMilli(), 10)) != nil {
		tx.rollback()
		return
	}
	_ = tx.commit()
	ib.bumpLocked()
}

// statusFacts are the inbox's part of a WhatsAppStatus.
type statusFacts struct {
	linkedAt        time.Time
	lastConnectedAt *time.Time
	historySince    *time.Time
	unreadChats     int
	unreadMessages  int
	paused          bool
	readReceipts    bool
	loggedOut       bool
}

func (ib *inbox) statusFacts(ctx context.Context) (statusFacts, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	f := statusFacts{paused: ib.paused, readReceipts: ib.readRcpt}
	if err := ib.expireDueLocked(ctx); err != nil {
		return f, err
	}
	if v, err := getMeta(ctx, ib.db, metaLinkedAtMS); err != nil {
		return f, err
	} else if ms, err := strconv.ParseInt(v, 10, 64); err == nil && ms > 0 {
		f.linkedAt = time.UnixMilli(ms).UTC()
	}
	if v, err := getMeta(ctx, ib.db, metaLastConnMS); err != nil {
		return f, err
	} else if ms, err := strconv.ParseInt(v, 10, 64); err == nil && ms > 0 {
		t := time.UnixMilli(ms).UTC()
		f.lastConnectedAt = &t
	}
	if v, err := getMeta(ctx, ib.db, metaLoggedOut); err != nil {
		return f, err
	} else {
		f.loggedOut = v == "1"
	}
	var oldest sql.NullInt64
	if err := ib.db.QueryRowContext(ctx, `SELECT min(created_ms) FROM link_wa_message`).Scan(&oldest); err != nil {
		return f, newAPIError(500, ErrCodeDatabase)
	}
	if oldest.Valid {
		t := time.UnixMilli(oldest.Int64).UTC()
		f.historySince = &t
	}
	nowMS := ib.now().UnixMilli()
	if err := ib.db.QueryRowContext(ctx, `SELECT count(*), coalesce(sum(unread), 0) FROM link_wa_chat
		WHERE unread > 0 AND NOT (muted_until_ms = -1 OR muted_until_ms > ?)`, nowMS).Scan(&f.unreadChats, &f.unreadMessages); err != nil {
		return f, newAPIError(500, ErrCodeDatabase)
	}
	return f, nil
}

// ---------------------------------------------------------------------------
// Reading chats and messages

const chatColumns = `chat_id, kind, pn, lid, name, phone, members, unread, muted_until_ms, can_send, last_activity_ms, version`

type chatRow struct {
	ChatID       contract.WhatsAppChatID
	Kind         contract.WhatsAppChatKind
	PN, LID      string
	Name, Phone  string
	Members      int
	Unread       int
	MutedUntilMS int64
	CanSend      bool
	LastMS       int64
	Version      int64
}

func scanChat(sc interface{ Scan(...any) error }) (chatRow, error) {
	var c chatRow
	var canSend int
	err := sc.Scan(&c.ChatID, &c.Kind, &c.PN, &c.LID, &c.Name, &c.Phone, &c.Members, &c.Unread, &c.MutedUntilMS, &canSend, &c.LastMS, &c.Version)
	c.CanSend = canSend == 1
	return c, err
}

const messageColumns = `message_id, chat_id, direction, kind, body, truncated, duration_s, sender_name, sender_phone,
	status, failure, origin, sent_by_device, sent_by_name, created_ms, sent_ms, edited_ms, revoked, version, created_seq, ` + photoAvailableColumn

func scanMessage(sc interface{ Scan(...any) error }) (contract.WhatsAppMessage, error) {
	var m contract.WhatsAppMessage
	var truncated, revoked, photo int
	var senderName, senderPhone, sentByDevice, sentByName string
	var createdMS, sentMS, editedMS int64
	err := sc.Scan(&m.MessageID, &m.ChatID, &m.Direction, &m.Kind, &m.Text, &truncated, &m.DurationSeconds,
		&senderName, &senderPhone, &m.Status, &m.Failure, &m.Origin, &sentByDevice, &sentByName,
		&createdMS, &sentMS, &editedMS, &revoked, &m.Version, &m.CreatedSeq, &photo)
	if err != nil {
		return m, err
	}
	m.Truncated = truncated == 1
	m.Revoked = revoked == 1
	m.PhotoAvailable = photo == 1
	if senderName != "" || senderPhone != "" {
		m.Sender = &contract.WhatsAppSender{Name: senderName, Phone: senderPhone}
	}
	if sentByDevice != "" {
		m.SentBy = &contract.HandledBy{DeviceID: contract.DeviceID(sentByDevice), Name: sentByName}
	}
	m.CreatedAt = time.UnixMilli(createdMS).UTC()
	// WhatsApp timestamps are in whole seconds. If its clock is behind
	// Link's, omit an impossible time rather than invalidating the entire
	// chat page. The acknowledgement still establishes delivery status.
	if sentMS > 0 && sentMS >= m.CreatedAt.Truncate(time.Second).UnixMilli() {
		t := time.UnixMilli(sentMS).UTC()
		m.SentAt = &t
	}
	if editedMS > 0 {
		t := time.UnixMilli(editedMS).UTC()
		m.EditedAt = &t
	}
	return m, nil
}

func (ib *inbox) cursorLocked() string {
	return contract.WhatsAppChangesCursor{Epoch: ib.epoch, Seq: ib.seq}.String()
}

func (ib *inbox) chatViewLocked(ctx context.Context, c chatRow) (contract.WhatsAppChat, error) {
	out := contract.WhatsAppChat{
		ChatID:         c.ChatID,
		Version:        c.Version,
		Kind:           c.Kind,
		Name:           c.Name,
		Phone:          c.Phone,
		Members:        c.Members,
		Unread:         c.Unread,
		Muted:          c.MutedUntilMS == -1 || c.MutedUntilMS > ib.now().UnixMilli(),
		CanSend:        c.CanSend,
		LastActivityAt: time.UnixMilli(c.LastMS).UTC(),
	}
	if c.Kind != contract.WhatsAppChatDirect {
		out.Phone = ""
	} else {
		out.Members = 0
	}
	row := ib.db.QueryRowContext(ctx, `SELECT `+messageColumns+` FROM link_wa_message WHERE chat_id = ?
		ORDER BY created_ms DESC, created_seq DESC LIMIT 1`, string(c.ChatID))
	m, err := scanMessage(row)
	if err == nil {
		out.LastMessage = &m
	} else if !errors.Is(err, sql.ErrNoRows) {
		return out, newAPIError(500, ErrCodeDatabase)
	}
	return out, nil
}

func (ib *inbox) chatLocked(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChat, bool, error) {
	c, err := scanChat(ib.db.QueryRowContext(ctx, `SELECT `+chatColumns+` FROM link_wa_chat WHERE chat_id = ?`, string(id)))
	if errors.Is(err, sql.ErrNoRows) {
		return contract.WhatsAppChat{}, false, nil
	}
	if err != nil {
		return contract.WhatsAppChat{}, false, newAPIError(500, ErrCodeDatabase)
	}
	v, err := ib.chatViewLocked(ctx, c)
	return v, err == nil, err
}

// Chat answers one chat.
func (ib *inbox) Chat(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChat, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppChat{}, false, err
	}
	return ib.chatLocked(ctx, id)
}

// Chats answers one page of chats, newest activity first.
func (ib *inbox) Chats(ctx context.Context, limit int, before *contract.WhatsAppPageCursor) (contract.WhatsAppChatsResponse, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppChatsResponse{}, err
	}
	q := `SELECT ` + chatColumns + ` FROM link_wa_chat`
	var args []any
	if before != nil {
		q += ` WHERE last_activity_ms < ? OR (last_activity_ms = ? AND chat_id < ?)`
		ms := before.At.UnixMilli()
		args = append(args, ms, ms, before.ID)
	}
	q += ` ORDER BY last_activity_ms DESC, chat_id DESC LIMIT ?`
	args = append(args, limit+1)
	rows, err := ib.db.QueryContext(ctx, q, args...)
	if err != nil {
		return contract.WhatsAppChatsResponse{}, newAPIError(500, ErrCodeDatabase)
	}
	var crs []chatRow
	for rows.Next() {
		c, err := scanChat(rows)
		if err != nil {
			rows.Close()
			return contract.WhatsAppChatsResponse{}, newAPIError(500, ErrCodeDatabase)
		}
		crs = append(crs, c)
	}
	rows.Close()
	out := contract.WhatsAppChatsResponse{Chats: []contract.WhatsAppChat{}, Cursor: ib.cursorLocked()}
	budget := 0
	for i, c := range crs {
		if i == limit {
			break
		}
		v, err := ib.chatViewLocked(ctx, c)
		if err != nil {
			return contract.WhatsAppChatsResponse{}, err
		}
		budget += chatCost(v)
		if budget > responseBudget && len(out.Chats) > 0 {
			break
		}
		out.Chats = append(out.Chats, v)
	}
	if len(out.Chats) < len(crs) {
		last := out.Chats[len(out.Chats)-1]
		out.NextBefore = contract.WhatsAppPageCursor{At: last.LastActivityAt, ID: string(last.ChatID)}.String()
	}
	return out, nil
}

func chatCost(c contract.WhatsAppChat) int {
	n := 512 + len(c.Name)*6
	if c.LastMessage != nil {
		n += messageCost(*c.LastMessage)
	}
	return n
}

// messageCost bounds a message's JSON size (escaping can make a byte six).
func messageCost(m contract.WhatsAppMessage) int {
	return 768 + 6*len(m.Text)
}

// Messages answers one chat and a page of its messages, newest first.
func (ib *inbox) Messages(ctx context.Context, chat contract.WhatsAppChatID, limit int, before *contract.WhatsAppPageCursor, arrivalOrder bool) (contract.WhatsAppMessagesResponse, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppMessagesResponse{}, false, err
	}
	c, ok, err := ib.chatLocked(ctx, chat)
	if err != nil || !ok {
		return contract.WhatsAppMessagesResponse{}, ok, err
	}
	q := `SELECT ` + messageColumns + ` FROM link_wa_message WHERE chat_id = ?`
	args := []any{string(chat)}
	// Finish any page sequence begun before the upgrade in its original order.
	arrivalOrder = arrivalOrder && (before == nil || before.CreatedSeq > 0)
	tie := "message_id"
	if arrivalOrder {
		tie = "created_seq"
	}
	if before != nil {
		q += ` AND (created_ms, ` + tie + `) < (?, ?)`
		args = append(args, before.At.UnixMilli())
		if arrivalOrder {
			args = append(args, before.CreatedSeq)
		} else {
			args = append(args, before.ID)
		}
	}
	q += ` ORDER BY created_ms DESC, ` + tie + ` DESC LIMIT ?`
	args = append(args, limit+1)
	ms, err := ib.queryMessagesLocked(ctx, q, args...)
	if err != nil {
		return contract.WhatsAppMessagesResponse{}, true, err
	}
	out := contract.WhatsAppMessagesResponse{Chat: c, Messages: []contract.WhatsAppMessage{}, Cursor: ib.cursorLocked()}
	budget := chatCost(c)
	for i, m := range ms {
		if i == limit {
			break
		}
		budget += messageCost(m)
		if budget > responseBudget && len(out.Messages) > 0 {
			break
		}
		if !arrivalOrder {
			m.CreatedSeq = 0
		}
		out.Messages = append(out.Messages, m)
	}
	if len(out.Messages) < len(ms) {
		last := out.Messages[len(out.Messages)-1]
		out.NextBefore = contract.WhatsAppPageCursor{At: last.CreatedAt, ID: string(last.MessageID), CreatedSeq: last.CreatedSeq}.String()
	}
	return out, true, nil
}

func (ib *inbox) queryMessagesLocked(ctx context.Context, q string, args ...any) ([]contract.WhatsAppMessage, error) {
	rows, err := ib.db.QueryContext(ctx, q, args...)
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	defer rows.Close()
	var out []contract.WhatsAppMessage
	for rows.Next() {
		m, err := scanMessage(rows)
		if err != nil {
			return nil, newAPIError(500, ErrCodeDatabase)
		}
		out = append(out, m)
	}
	if rows.Err() != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	return out, nil
}

func (ib *inbox) messageLocked(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessage, bool, error) {
	m, err := scanMessage(ib.db.QueryRowContext(ctx, `SELECT `+messageColumns+` FROM link_wa_message WHERE message_id = ?`, string(id)))
	if errors.Is(err, sql.ErrNoRows) {
		return contract.WhatsAppMessage{}, false, nil
	}
	if err != nil {
		return contract.WhatsAppMessage{}, false, newAPIError(500, ErrCodeDatabase)
	}
	return m, true, nil
}

// Message answers one message.
func (ib *inbox) Message(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessage, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppMessage{}, false, err
	}
	return ib.messageLocked(ctx, id)
}

// ---------------------------------------------------------------------------
// Search

// Search matches chat names and numbers (first page only) and then message
// texts, newest first.
func (ib *inbox) Search(ctx context.Context, s contract.WhatsAppSearch) (contract.WhatsAppSearchResponse, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return contract.WhatsAppSearchResponse{}, err
	}
	out := contract.WhatsAppSearchResponse{Hits: []contract.WhatsAppSearchHit{}}
	chats := map[contract.WhatsAppChatID]contract.WhatsAppChat{}
	view := func(id contract.WhatsAppChatID) (contract.WhatsAppChat, bool, error) {
		if c, ok := chats[id]; ok {
			return c, true, nil
		}
		c, ok, err := ib.chatLocked(ctx, id)
		if ok {
			chats[id] = c
		}
		return c, ok, err
	}
	if s.Before == nil {
		rows, err := ib.db.QueryContext(ctx, `SELECT `+chatColumns+` FROM link_wa_chat ORDER BY last_activity_ms DESC, chat_id DESC`)
		if err != nil {
			return out, newAPIError(500, ErrCodeDatabase)
		}
		var hits []chatRow
		for rows.Next() {
			c, err := scanChat(rows)
			if err != nil {
				rows.Close()
				return out, newAPIError(500, ErrCodeDatabase)
			}
			if s.Matcher.Match(c.Name) || (c.Kind == contract.WhatsAppChatDirect && c.Phone != "" && s.Matcher.Match(c.Phone)) {
				hits = append(hits, c)
				if len(hits) == contract.WhatsAppSearchPageSize {
					break
				}
			}
		}
		rows.Close()
		for _, c := range hits {
			v, err := ib.chatViewLocked(ctx, c)
			if err != nil {
				return out, err
			}
			chats[v.ChatID] = v
			out.Hits = append(out.Hits, contract.WhatsAppSearchHit{Chat: v})
		}
	}
	q := `SELECT ` + messageColumns + ` FROM link_wa_message WHERE revoked = 0 AND body != ''`
	var args []any
	if s.Before != nil {
		ms := s.Before.At.UnixMilli()
		q += ` AND (created_ms < ? OR (created_ms = ? AND message_id < ?))`
		args = append(args, ms, ms, s.Before.ID)
	}
	q += ` ORDER BY created_ms DESC, message_id DESC`
	rows, err := ib.db.QueryContext(ctx, q, args...)
	if err != nil {
		return out, newAPIError(500, ErrCodeDatabase)
	}
	var found []contract.WhatsAppMessage
	more := false
	for rows.Next() {
		m, err := scanMessage(rows)
		if err != nil {
			rows.Close()
			return out, newAPIError(500, ErrCodeDatabase)
		}
		if !s.Matcher.Match(m.Text) {
			continue
		}
		if len(found) == contract.WhatsAppSearchPageSize {
			more = true
			break
		}
		found = append(found, m)
	}
	rows.Close()
	for _, m := range found {
		c, ok, err := view(m.ChatID)
		if err != nil {
			return out, err
		}
		if !ok {
			continue
		}
		mm := m
		out.Hits = append(out.Hits, contract.WhatsAppSearchHit{Chat: c, Message: &mm})
	}
	if more && len(found) > 0 {
		last := found[len(found)-1]
		out.NextBefore = contract.WhatsAppPageCursor{At: last.CreatedAt, ID: string(last.MessageID)}.String()
	}
	return out, nil
}

// ---------------------------------------------------------------------------
// Changes

// changesPage is one answer of the changes feed.
type changesPage struct {
	contract.WhatsAppChanges
	Notify []contract.WhatsAppMessageID
	Typing []contract.WhatsAppTypingEvent
}

type changeRef struct {
	kind    string // chat, message, rchat, rmessage
	id      string
	version int64
}

// Changes answers the records after since (an empty since is "from now").
// It reports resync when since belongs to another epoch or is too old.
// Without records (no linked account) it answers none and keeps since.
func (ib *inbox) Changes(ctx context.Context, since string, limit int, records, fanout bool) (changesPage, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return changesPage{}, false, err
	}
	page := changesPage{WhatsAppChanges: contract.WhatsAppChanges{
		Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
		RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
	}, Notify: []contract.WhatsAppMessageID{}}
	page.Typing = []contract.WhatsAppTypingEvent{}
	if records {
		page.Typing = ib.typingLocked()
	}
	if since == "" {
		page.Cursor = ib.cursorLocked()
		return page, false, nil
	}
	cur, ok := contract.ParseWhatsAppChangesCursor(since)
	if !ok {
		return page, true, nil
	}
	pruned := int64(0)
	if v, err := getMeta(ctx, ib.db, metaPrunedSeq); err != nil {
		return page, false, err
	} else {
		pruned, _ = strconv.ParseInt(v, 10, 64)
	}
	if cur.Epoch != ib.epoch || cur.Seq > ib.seq || cur.Seq < pruned {
		return page, true, nil
	}
	if !records {
		page.Cursor = since
		return page, false, nil
	}
	rows, err := ib.db.QueryContext(ctx, `
		SELECT 'chat', chat_id, version FROM link_wa_chat WHERE version > ?1
		UNION ALL SELECT 'message', message_id, version FROM link_wa_message WHERE version > ?1
		UNION ALL SELECT CASE kind WHEN 'chat' THEN 'rchat' ELSE 'rmessage' END, id, seq FROM link_wa_removed WHERE seq > ?1
		ORDER BY 3 LIMIT ?2`, cur.Seq, limit+1)
	if err != nil {
		return page, false, newAPIError(500, ErrCodeDatabase)
	}
	var refs []changeRef
	for rows.Next() {
		var r changeRef
		if err := rows.Scan(&r.kind, &r.id, &r.version); err != nil {
			rows.Close()
			return page, false, newAPIError(500, ErrCodeDatabase)
		}
		refs = append(refs, r)
	}
	rows.Close()
	more := len(refs) > limit
	if more {
		refs = refs[:limit]
	}
	cursorSeq := ib.seq
	if more {
		cursorSeq = refs[len(refs)-1].version
	}
	budget := 0
	for i, r := range refs {
		switch r.kind {
		case "chat":
			c, ok, err := ib.chatLocked(ctx, contract.WhatsAppChatID(r.id))
			if err != nil {
				return page, false, err
			}
			if ok {
				budget += chatCost(c)
				page.Chats = append(page.Chats, c)
			}
		case "message":
			m, ok, err := ib.messageLocked(ctx, contract.WhatsAppMessageID(r.id))
			if err != nil {
				return page, false, err
			}
			if ok {
				budget += messageCost(m)
				page.Messages = append(page.Messages, m)
				var notify, createdSeq int64
				if err := ib.db.QueryRowContext(ctx, `SELECT notify, created_seq FROM link_wa_message WHERE message_id = ?`, r.id).Scan(&notify, &createdSeq); err != nil {
					return page, false, newAPIError(500, ErrCodeDatabase)
				}
				if notify > 0 && max(createdSeq, notify) > cur.Seq && m.Direction == contract.DirectionInbound {
					page.Notify = append(page.Notify, m.MessageID)
				}
			}
		case "rchat":
			page.RemovedChatIDs = append(page.RemovedChatIDs, contract.WhatsAppChatID(r.id))
		case "rmessage":
			page.RemovedMessageIDs = append(page.RemovedMessageIDs, contract.WhatsAppMessageID(r.id))
		}
		budget += 64
		if budget > responseBudget && i+1 < len(refs) {
			more = true
			cursorSeq = r.version
			break
		}
	}
	if more && fanout {
		// notify is 0 for suppressed messages and 1 for new arrivals.
		// An edit can move a message beyond either page limit while its
		// creation falls inside this page. In that case carry eligibility
		// to the next sequence, durably, before returning the push cursor.
		// This marker never exceeds the message's version. Replaying a
		// page is harmless, and later edits cannot re-arm a delivered ID.
		if _, err := ib.db.ExecContext(ctx, `UPDATE link_wa_message SET notify = ?2 + 1
			WHERE version > ?2 AND notify > 0 AND max(created_seq, notify) > ?1
			AND max(created_seq, notify) <= ?2`, cur.Seq, cursorSeq); err != nil {
			return page, false, newAPIError(500, ErrCodeDatabase)
		}
	}
	page.More = more
	page.Cursor = contract.WhatsAppChangesCursor{Epoch: ib.epoch, Seq: cursorSeq}.String()
	return page, false, nil
}

// waitChange returns a channel closed at the next change of the store,
// the status or typing, and the live counter now.
func (ib *inbox) waitChange() (<-chan struct{}, int64) { return ib.sig.wait() }

// ---------------------------------------------------------------------------
// Typing (never stored)

func (ib *inbox) typingLocked() []contract.WhatsAppTypingEvent {
	now := ib.now()
	out := []contract.WhatsAppTypingEvent{}
	for id, t := range ib.typing {
		if !t.expiresAt.After(now) || t.state == contract.WhatsAppStopped {
			delete(ib.typing, id)
			continue
		}
		out = append(out, contract.WhatsAppTypingEvent{ChatID: id, State: t.state, SenderName: t.sender, ExpiresAt: t.expiresAt})
	}
	return out
}

func (ib *inbox) setTyping(gen uint64, chat contract.WhatsAppChatID, state contract.WhatsAppTypingState, sender string) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if gen != ib.gen || ib.paused {
		return
	}
	if state == contract.WhatsAppStopped {
		if _, ok := ib.typing[chat]; ok {
			delete(ib.typing, chat)
			ib.bumpLocked()
		}
		return
	}
	if _, ok := ib.typing[chat]; !ok && len(ib.typing) >= maxTypingEntries {
		return
	}
	ib.typing[chat] = typingEntry{state: state, sender: sender, expiresAt: ib.now().Add(contract.WhatsAppTypingTTL).UTC()}
	ib.bumpLocked()
}

// clearTyping forgets every typing state (a pause).
func (ib *inbox) clearTyping() {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if len(ib.typing) > 0 {
		ib.typing = make(map[contract.WhatsAppChatID]typingEntry)
		ib.bumpLocked()
	}
}

// expireTyping drops typing states past their time and wakes long polls
// when one went.
func (ib *inbox) expireTyping() {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	now := ib.now()
	gone := false
	for id, t := range ib.typing {
		if !t.expiresAt.After(now) {
			delete(ib.typing, id)
			gone = true
		}
	}
	if gone {
		ib.bumpLocked()
	}
}

// ---------------------------------------------------------------------------
// Retention

// expireDue removes disappearing messages whose time has come.
func (ib *inbox) expireDue(ctx context.Context) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	return ib.expireDueLocked(ctx)
}

// expireDueLocked removes disappearing messages whose time has come
// (tombstoned, so a replay never brings one back). Every read runs it
// first: none is served past its expiry, whenever the sweep last ran.
func (ib *inbox) expireDueLocked(ctx context.Context) error {
	nowMS := ib.now().UnixMilli()
	var due int
	if err := ib.db.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_message WHERE expires_ms > 0 AND expires_ms <= ?`, nowMS).
		Scan(&due); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if due == 0 {
		return nil
	}
	t, err := ib.beginLocked(ctx)
	if err != nil {
		return err
	}
	defer t.rollback()
	rows, err := t.tx.QueryContext(ctx, `SELECT message_id, chat_id, wa_id, from_me FROM link_wa_message
		WHERE expires_ms > 0 AND expires_ms <= ?`, nowMS)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	type victim struct {
		id, chat, wa string
		fromMe       int
	}
	var vs []victim
	for rows.Next() {
		var v victim
		if err := rows.Scan(&v.id, &v.chat, &v.wa, &v.fromMe); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		vs = append(vs, v)
	}
	if err := rows.Close(); err != nil || rows.Err() != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	chats := map[string]bool{}
	for _, v := range vs {
		if err := t.removeMessage(v.id, v.chat, v.wa, v.fromMe == 1); err != nil {
			return err
		}
		chats[v.chat] = true
	}
	for c := range chats {
		if err := t.recountChat(c); err != nil {
			return err
		}
	}
	return t.commit()
}

// sweep enforces the store's bounds: message retention and expiry, the
// chat and message caps, tombstone and send-key retention, rate windows,
// and sends whose acknowledgement never came.
func (ib *inbox) sweep(ctx context.Context) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	now := ib.now()
	nowMS := now.UnixMilli()
	tx, err := ib.beginLocked(ctx)
	if err != nil {
		return err
	}
	defer tx.rollback()
	type victim struct {
		id, chat, wa string
		fromMe       bool
	}
	collect := func(q string, args ...any) ([]victim, error) {
		rows, err := tx.tx.QueryContext(ctx, q, args...)
		if err != nil {
			return nil, newAPIError(500, ErrCodeDatabase)
		}
		defer rows.Close()
		var out []victim
		for rows.Next() {
			var v victim
			var fm int
			if err := rows.Scan(&v.id, &v.chat, &v.wa, &fm); err != nil {
				return nil, newAPIError(500, ErrCodeDatabase)
			}
			v.fromMe = fm == 1
			out = append(out, v)
		}
		return out, nil
	}
	cutoff := now.Add(-contract.WhatsAppRetention).UnixMilli()
	victims, err := collect(`SELECT message_id, chat_id, wa_id, from_me FROM link_wa_message
		WHERE created_ms < ? OR (expires_ms > 0 AND expires_ms <= ?)`, cutoff, nowMS)
	if err != nil {
		return err
	}
	var total int
	if err := tx.tx.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_message`).Scan(&total); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if over := total - len(victims) - contract.MaxWhatsAppMessages; over > 0 {
		extra, err := collect(`SELECT message_id, chat_id, wa_id, from_me FROM link_wa_message
			WHERE NOT (created_ms < ? OR (expires_ms > 0 AND expires_ms <= ?))
			ORDER BY created_ms, message_id LIMIT ?`, cutoff, nowMS, over)
		if err != nil {
			return err
		}
		victims = append(victims, extra...)
	}
	chats := map[string]bool{}
	for _, v := range victims {
		if err := tx.removeMessage(v.id, v.chat, v.wa, v.fromMe); err != nil {
			return err
		}
		chats[v.chat] = true
	}
	for c := range chats {
		if err := tx.recountChat(c); err != nil {
			return err
		}
	}
	var chatCount int
	if err := tx.tx.QueryRowContext(ctx, `SELECT count(*) FROM link_wa_chat`).Scan(&chatCount); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if over := chatCount - contract.MaxWhatsAppChats; over > 0 {
		rows, err := tx.tx.QueryContext(ctx, `SELECT chat_id FROM link_wa_chat ORDER BY last_activity_ms, chat_id LIMIT ?`, over)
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
			if err := tx.removeChat(id); err != nil {
				return err
			}
		}
	}
	// Keep recent unmute events too, so older app-state events cannot win.
	if _, err := tx.exec(`DELETE FROM link_wa_mute WHERE (until_ms >= 0 AND until_ms <= ? AND at_ms < ?)
		OR jid IN (SELECT jid FROM link_wa_mute ORDER BY at_ms DESC, seq DESC LIMIT -1 OFFSET ?)`, nowMS, cutoff, 4*contract.MaxWhatsAppChats); err != nil {
		return err
	}
	if _, err := tx.exec(`DELETE FROM link_wa_deleted WHERE created_ms < ?`, cutoff); err != nil {
		return err
	}
	if _, err := tx.exec(`DELETE FROM link_wa_deleted WHERE rowid IN
		(SELECT rowid FROM link_wa_deleted ORDER BY created_ms DESC LIMIT -1 OFFSET ?)`, 4*contract.MaxWhatsAppMessages); err != nil {
		return err
	}
	// Tombstones older than the cursor retention go; cursors before them
	// answer 410.
	retain := now.Add(-contract.WhatsAppChangesRetention).UnixMilli()
	var maxGone sql.NullInt64
	if err := tx.tx.QueryRowContext(ctx, `SELECT max(seq) FROM link_wa_removed WHERE at_ms < ?`, retain).Scan(&maxGone); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if maxGone.Valid {
		if _, err := tx.exec(`DELETE FROM link_wa_removed WHERE seq <= ?`, maxGone.Int64); err != nil {
			return err
		}
		if err := setMeta(ctx, tx.tx, metaPrunedSeq, strconv.FormatInt(maxGone.Int64, 10)); err != nil {
			return err
		}
	}
	if _, err := tx.exec(`DELETE FROM link_wa_send WHERE created_ms < ?`, now.Add(-contract.WhatsAppIdempotencyTTL).UnixMilli()); err != nil {
		return err
	}
	if _, err := tx.exec(`DELETE FROM link_wa_rate WHERE at_ms < ?`, now.Add(-25*time.Hour).UnixMilli()); err != nil {
		return err
	}
	// A message sending past WhatsAppSendTimeout without an
	// acknowledgement is uncertain: it may have arrived, it is never resent.
	stuck, err := collect(`SELECT message_id, chat_id, wa_id, from_me FROM link_wa_message
		WHERE status = 'sending' AND dispatch_ms > 0 AND dispatch_ms <= ?`, now.Add(-contract.WhatsAppSendTimeout).UnixMilli())
	if err != nil {
		return err
	}
	for _, v := range stuck {
		if _, err := tx.exec(`UPDATE link_wa_message SET status = 'uncertain', version = ? WHERE message_id = ?`, tx.next(), v.id); err != nil {
			return err
		}
		if err := tx.touchChat(v.chat); err != nil {
			return err
		}
	}
	if err := tx.trimPhotoCache(""); err != nil {
		return err
	}
	// A read receipt that could not be sent for a week is dropped.
	if _, err := tx.exec(`UPDATE link_wa_message SET receipt_pending = 0 WHERE receipt_pending > 0 AND created_ms < ?`, now.Add(-7*24*time.Hour).UnixMilli()); err != nil {
		return err
	}
	return tx.commit()
}

// ---------------------------------------------------------------------------
// Text helpers

// cleanName makes a WhatsApp-supplied name safe for the contract: no
// control characters or U+FFFD, trimmed, at most MaxWhatsAppNameChars.
func cleanName(s string) string {
	s = strings.ToValidUTF8(s, "")
	var b strings.Builder
	n := 0
	for _, r := range s {
		if unicode.IsControl(r) || r == utf8.RuneError || r == '\u2028' || r == '\u2029' {
			continue
		}
		if n == maxNameRunes {
			break
		}
		b.WriteRune(r)
		n++
	}
	return strings.TrimSpace(b.String())
}

// clampText keeps at most max Unicode scalar values of valid UTF-8 text.
func clampText(s string, max int) (string, bool) {
	s = strings.ToValidUTF8(s, "")
	if utf8.RuneCountInString(s) <= max {
		return s, false
	}
	n := 0
	for i := range s {
		if n == max {
			return s[:i], true
		}
		n++
	}
	return s, false
}
