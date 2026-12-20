package main

import (
	"context"
	"database/sql"
	"errors"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Photos in the inbox. A photo message that Link can show has one row in
// link_wa_photo, in the same AES-XTS encrypted database as the message:
// WhatsApp's download reference and, once a phone asked for it, the JPEG
// the phone got (the cache). The row belongs to its message (ON DELETE
// CASCADE): expiry, deletion, retention, a cleared chat and a purge
// (unlink, remote logout, relink) take it with the message. A revoke
// removes it at once. View-once photos never get one. The cache is bounded
// by age since last use and by total size; the reference stays, so an
// evicted photo is downloaded again when it is asked for.

const photoSchemaSQL = `
CREATE TABLE IF NOT EXISTS link_wa_photo (
	message_id TEXT PRIMARY KEY REFERENCES link_wa_message(message_id) ON DELETE CASCADE,
	direct_path TEXT NOT NULL,
	media_key BLOB NOT NULL,
	file_sha256 BLOB NOT NULL,
	file_enc_sha256 BLOB NOT NULL,
	file_length INTEGER NOT NULL,
	mimetype TEXT NOT NULL,
	jpeg BLOB,
	jpeg_bytes INTEGER NOT NULL DEFAULT 0,
	used_ms INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS link_wa_photo_cache ON link_wa_photo(used_ms) WHERE jpeg_bytes > 0;
`

// The photo cache's bounds (variables for tests).
var (
	photoCacheTTL      = 7 * 24 * time.Hour
	photoCacheMaxBytes = int64(128 << 20)
)

// photoAvailableColumn is messageColumns' last column: whether the message
// is a photo Link can fetch now.
const photoAvailableColumn = `(kind = 'photo' AND revoked = 0 AND EXISTS
	(SELECT 1 FROM link_wa_photo p WHERE p.message_id = link_wa_message.message_id))`

// storePhoto keeps a new photo message's reference and, for a photo Link
// sent, the JPEG it sent.
func (t *itx) storePhoto(messageID string, ref *ProtocolPhotoRef, jpeg []byte) error {
	if !ref.valid() {
		return nil
	}
	var size int
	var used int64
	if len(jpeg) > 0 {
		size, used = len(jpeg), t.ib.now().UnixMilli()
	} else {
		jpeg = nil
	}
	_, err := t.exec(`INSERT INTO link_wa_photo (message_id, direct_path, media_key, file_sha256, file_enc_sha256, file_length, mimetype,
		jpeg, jpeg_bytes, used_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(message_id) DO NOTHING`,
		messageID, ref.DirectPath, ref.MediaKey, ref.FileSHA256, ref.FileEncSHA256, int64(ref.FileLength), ref.Mimetype,
		jpeg, size, used)
	return err
}

// forgetPhoto removes a message's photo (a revoke).
func (t *itx) forgetPhoto(messageID string) error {
	_, err := t.exec(`DELETE FROM link_wa_photo WHERE message_id = ?`, messageID)
	return err
}

// storedPhoto is a photo message's row: its reference, and its JPEG when
// cached.
type storedPhoto struct {
	ref  ProtocolPhotoRef
	jpeg []byte
}

// photo answers a photo message's row, if the message is a photo Link
// can show now. A cached JPEG counts as used.
func (ib *inbox) photo(ctx context.Context, id contract.WhatsAppMessageID) (storedPhoto, bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return storedPhoto{}, false, err
	}
	var p storedPhoto
	var length int64
	err := ib.db.QueryRowContext(ctx, `SELECT p.direct_path, p.media_key, p.file_sha256, p.file_enc_sha256, p.file_length, p.mimetype, p.jpeg
		FROM link_wa_photo p JOIN link_wa_message m ON m.message_id = p.message_id
		WHERE p.message_id = ? AND m.kind = 'photo' AND m.revoked = 0`, string(id)).
		Scan(&p.ref.DirectPath, &p.ref.MediaKey, &p.ref.FileSHA256, &p.ref.FileEncSHA256, &length, &p.ref.Mimetype, &p.jpeg)
	if errors.Is(err, sql.ErrNoRows) {
		return storedPhoto{}, false, nil
	}
	if err != nil {
		return storedPhoto{}, false, newAPIError(500, ErrCodeDatabase)
	}
	if length > 0 {
		p.ref.FileLength = uint64(length)
	}
	if len(p.jpeg) > 0 {
		_, _ = ib.db.ExecContext(ctx, `UPDATE link_wa_photo SET used_ms = ? WHERE message_id = ?`, ib.now().UnixMilli(), string(id))
	} else {
		p.jpeg = nil
	}
	return p, true, nil
}

// cachePhoto keeps the JPEG a phone got for a photo of the link gen. It
// reports false when the photo is gone meanwhile (revoked, expired,
// deleted, purged): nobody may get it then.
func (ib *inbox) cachePhoto(ctx context.Context, gen uint64, id contract.WhatsAppMessageID, jpeg []byte) (bool, error) {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.expireDueLocked(ctx); err != nil {
		return false, err
	}
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return false, err
	}
	defer t.rollback()
	res, err := t.exec(`UPDATE link_wa_photo SET jpeg = ?, jpeg_bytes = ?, used_ms = ?
		WHERE message_id = ? AND EXISTS (SELECT 1 FROM link_wa_message m WHERE m.message_id = ? AND m.kind = 'photo' AND m.revoked = 0)`,
		jpeg, len(jpeg), ib.now().UnixMilli(), string(id), string(id))
	if err != nil {
		return false, err
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		return false, nil
	}
	if err := t.trimPhotoCache(string(id)); err != nil {
		return false, err
	}
	return true, t.commit()
}

// dropPhoto forgets a photo WhatsApp can no longer give (expired on its
// servers, or failing its checks): the message stays, as a placeholder,
// and its new version tells the phones.
func (ib *inbox) dropPhoto(ctx context.Context, gen uint64, id contract.WhatsAppMessageID) error {
	ib.mu.Lock()
	defer ib.mu.Unlock()
	t, err := ib.beginGen(ctx, gen)
	if err != nil {
		return err
	}
	defer t.rollback()
	var chatID string
	err = t.tx.QueryRowContext(ctx, `SELECT m.chat_id FROM link_wa_photo p JOIN link_wa_message m ON m.message_id = p.message_id
		WHERE p.message_id = ?`, string(id)).Scan(&chatID)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if err := t.forgetPhoto(string(id)); err != nil {
		return err
	}
	if _, err := t.exec(`UPDATE link_wa_message SET version = ? WHERE message_id = ?`, t.next(), string(id)); err != nil {
		return err
	}
	if err := t.touchChat(chatID); err != nil {
		return err
	}
	return t.commit()
}

// trimPhotoCache drops cached JPEGs unused for photoCacheTTL, then the
// least recently used until the cache fits photoCacheMaxBytes. keep (the
// photo just cached) goes last. References stay.
func (t *itx) trimPhotoCache(keep string) error {
	cutoff := t.ib.now().Add(-photoCacheTTL).UnixMilli()
	if _, err := t.exec(`UPDATE link_wa_photo SET jpeg = NULL, jpeg_bytes = 0 WHERE jpeg_bytes > 0 AND used_ms < ? AND message_id != ?`,
		cutoff, keep); err != nil {
		return err
	}
	var total int64
	if err := t.tx.QueryRowContext(t.ctx, `SELECT coalesce(sum(jpeg_bytes), 0) FROM link_wa_photo`).Scan(&total); err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	if total <= photoCacheMaxBytes {
		return nil
	}
	rows, err := t.tx.QueryContext(t.ctx, `SELECT message_id, jpeg_bytes FROM link_wa_photo WHERE jpeg_bytes > 0
		ORDER BY message_id = ?, used_ms, message_id`, keep)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	var evict []string
	for rows.Next() && total > photoCacheMaxBytes {
		var id string
		var n int64
		if err := rows.Scan(&id, &n); err != nil {
			rows.Close()
			return newAPIError(500, ErrCodeDatabase)
		}
		evict = append(evict, id)
		total -= n
	}
	if err := rows.Close(); err != nil || rows.Err() != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	for _, id := range evict {
		if _, err := t.exec(`UPDATE link_wa_photo SET jpeg = NULL, jpeg_bytes = 0 WHERE message_id = ?`, id); err != nil {
			return err
		}
	}
	return nil
}
