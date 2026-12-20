package store

import (
	"crypto/sha256"
	"encoding/hex"
	"sort"
	"strconv"
	"time"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// SMSRecord is one persisted inbound or outbound SMS in the shared inbox.
type SMSRecord struct {
	AttemptProvider    bool                `json:"attempt_provider,omitempty"`
	ID                 contract.MessageID  `json:"id"`
	Direction          contract.Direction  `json:"direction"`
	Status             contract.SMSStatus  `json:"status"`
	Peer               string              `json:"peer"`
	Body               string              `json:"body"`
	ProviderID         string              `json:"provider_id,omitempty"`
	PriorAttemptIDs    []string            `json:"prior_attempt_ids,omitempty"`
	Fingerprint        string              `json:"fingerprint"`
	SentBy             *contract.HandledBy `json:"sent_by,omitempty"`
	CreatedAt          time.Time           `json:"created_at"`
	RetryAt            *time.Time          `json:"retry_at,omitempty"`
	UpdatedAt          time.Time           `json:"updated_at"`
	SentAt             *time.Time          `json:"sent_at,omitempty"`
	UncertainSince     *time.Time          `json:"uncertain_since,omitempty"`
	ReconcileCheckedAt *time.Time          `json:"reconcile_checked_at,omitempty"`
	FailureReason      string              `json:"failure_reason,omitempty"`
}

// JournalTime is the attempt time kept on disk (for tombstone retention and
// peer renormalization). A retry can be hours later than CreatedAt, which
// stays fixed for inbox pagination.
func (r *SMSRecord) JournalTime() time.Time {
	if r.RetryAt != nil {
		return *r.RetryAt
	}
	return r.CreatedAt
}

// SMSAttempt is the single outbound send protected by the send semaphore.
// On disk it is an ordinary uncertain message alongside its request key,
// so a restart uses the existing reconciliation path and never auto-sends.
type SMSAttempt struct {
	Record *SMSRecord
	Retry  bool
}

func (st *State) smsForDisk() []*SMSRecord {
	a := st.Sending
	if a == nil {
		return st.SMS
	}
	rows := append([]*SMSRecord(nil), st.SMS...)
	if !a.Retry {
		return append(rows, a.Record)
	}
	for i, r := range rows {
		if r.ID == a.Record.ID {
			rows[i] = a.Record
			break
		}
	}
	// A delete while a retry was on its way must stay deleted.
	return rows
}

// SMSIdempotencyEntry remembers an accepted or blocked key for 24 h.
type SMSIdempotencyEntry struct {
	Blocked   bool               `json:"blocked,omitempty"`
	DeviceID  contract.DeviceID  `json:"device_id"`
	Key       string             `json:"key"`
	RawTo     string             `json:"raw_to"`
	Body      string             `json:"body"`
	MessageID contract.MessageID `json:"message_id"`
	CreatedAt time.Time          `json:"created_at"`
	ExpiresAt time.Time          `json:"expires_at"`
}

// View builds the authenticated device API representation of an SMSRecord.
func (r *SMSRecord) View() contract.SMSMessage {
	var sentBy *contract.HandledBy
	if r.SentBy != nil {
		cp := *r.SentBy
		sentBy = &cp
	}
	return contract.SMSMessage{
		MessageID:          r.ID,
		Direction:          r.Direction,
		Status:             r.Status,
		Peer:               r.Peer,
		Body:               r.Body,
		SentBy:             sentBy,
		CreatedAt:          r.CreatedAt.UTC().Truncate(time.Second),
		UpdatedAt:          r.UpdatedAt.UTC().Truncate(time.Second),
		SentAt:             cloneTime(r.SentAt),
		ReconcileCheckedAt: cloneTime(r.ReconcileCheckedAt),
		FailureReason:      r.FailureReason,
	}
}

// AdminView builds the redacted admin API view: zero message body, redacted peer.
func (r *SMSRecord) AdminView() contract.AdminSMSView {
	var sentBy *contract.HandledBy
	if r.SentBy != nil {
		cp := *r.SentBy
		sentBy = &cp
	}
	providerID, peer := r.ProviderID, contract.RedactPeer(r.Peer)
	if r.AttemptProvider {
		providerID, peer = "", "[private]"
	}
	return contract.AdminSMSView{
		MessageID:    r.ID,
		Direction:    r.Direction,
		Status:       r.Status,
		PeerRedacted: peer,
		BodyChars:    utf8.RuneCountInString(r.Body),
		ProviderID:   providerID,
		SentBy:       sentBy,
		CreatedAt:    r.CreatedAt.UTC().Truncate(time.Second),
		UpdatedAt:    r.UpdatedAt.UTC().Truncate(time.Second),
	}
}

// SMSFingerprint returns a deterministic SHA-256 fingerprint for deduplicating
// messages that lack a stable provider_id (timestamp truncated to the minute
// for compatibility with historical records).
func SMSFingerprint(dir contract.Direction, normalizedPeer string, ts time.Time, body string) string {
	h := sha256.New()
	h.Write([]byte(string(dir)))
	h.Write([]byte{0})
	h.Write([]byte(normalizedPeer))
	h.Write([]byte{0})
	h.Write([]byte(strconv.FormatInt(ts.UTC().Truncate(time.Minute).Unix(), 10)))
	h.Write([]byte{0})
	h.Write([]byte(body))
	return hex.EncodeToString(h.Sum(nil))
}

// SortSMS sorts records in the shared inbox order: newest CreatedAt first,
// tie-broken by MessageID descending, filtering out any nil entries.
func SortSMS(records []*SMSRecord) []*SMSRecord {
	out := make([]*SMSRecord, 0, len(records))
	for _, r := range records {
		if r != nil {
			out = append(out, r)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		return contract.SMSNewer(out[i].CreatedAt, out[i].ID, out[j].CreatedAt, out[j].ID)
	})
	return out
}

// A late delivery report can dispute a Pixel refusal. Keep its IDs too
// while the refusal remains in retention, even across a provider change.
func (r *SMSRecord) protectsSend() bool {
	return r.Status == contract.SMSStatusUncertain ||
		r.AttemptProvider && r.Direction == contract.DirectionOutbound && r.Status == contract.SMSStatusFailed
}

func ordinarySMSSlots(records []*SMSRecord) int {
	slots := contract.MaxSMSMessages
	for _, r := range records {
		if r != nil && r.protectsSend() {
			slots--
		}
	}
	return slots
}

// HasSMSRoom reports whether another row can be reserved without losing
// send evidence. Explicit retries reuse the existing row.
func (st *State) HasSMSRoom() bool {
	return len(st.SMS) < contract.MaxSMSMessages || ordinarySMSSlots(st.SMS) > 0
}

// PruneSMS keeps outstanding attempts and fills the remaining slots with
// the newest ordinary messages, preserving the shared inbox cursor order.
func PruneSMS(records []*SMSRecord, now time.Time) []*SMSRecord {
	cutoff := now.Add(-contract.SMSRetention)
	kept := make([]*SMSRecord, 0, len(records))
	for _, r := range records {
		if r == nil {
			continue
		}
		if r.Status != contract.SMSStatusUncertain && r.UpdatedAt.Before(cutoff) {
			continue
		}
		kept = append(kept, r)
	}
	kept = SortSMS(kept)
	if len(kept) > contract.MaxSMSMessages {
		slots := ordinarySMSSlots(kept)
		out := kept[:0]
		for _, r := range kept {
			if !r.protectsSend() {
				if slots <= 0 {
					continue
				}
				slots--
			}
			out = append(out, r)
		}
		clear(kept[len(out):])
		kept = out
	}
	return kept
}

// SMSTombstone keeps the deduplication keys of a deleted message so a later
// sync does not import it again. It holds no number and no text: the peer and
// body only as a SHA-256 hash.
type SMSTombstone struct {
	Direction   contract.Direction `json:"direction"`
	ProviderID  string             `json:"provider_id,omitempty"`
	Fingerprint string             `json:"fingerprint"`
	// Preserve the hashed fields for compatibility with saved inboxes.
	PeerBody  string    `json:"peer_body"`
	CreatedAt time.Time `json:"created_at"`
}

// Keep the same retention margin as previous releases.
const SMSTombstoneRetention = contract.SMSRetention + 10*time.Minute

// MaxSMSTombstones caps the kept tombstones; past it the oldest go first.
const MaxSMSTombstones = 2000

// SMSPeerBodyHash hashes a message's peer and body for SMSTombstone.
func SMSPeerBodyHash(normalizedPeer, body string) string {
	h := sha256.New()
	h.Write([]byte(normalizedPeer))
	h.Write([]byte{0})
	h.Write([]byte(body))
	return hex.EncodeToString(h.Sum(nil))
}

// Tombstone builds the SMSTombstone of r.
func (r *SMSRecord) Tombstone() *SMSTombstone {
	return &SMSTombstone{
		Direction:   r.Direction,
		ProviderID:  r.ProviderID,
		Fingerprint: r.Fingerprint,
		PeerBody:    SMSPeerBodyHash(r.Peer, r.Body),
		CreatedAt:   r.JournalTime().UTC().Truncate(time.Second),
	}
}

// DeleteSMS removes the messages whose id is in ids, or, when ids is nil,
// every message with the peer peer, and keeps a tombstone of each. It
// returns the removed message ids in the inbox order (newest first).
func (st *State) DeleteSMS(ids []contract.MessageID, peer string) []contract.MessageID {
	want := make(map[contract.MessageID]bool, len(ids))
	for _, id := range ids {
		want[id] = true
	}
	altPeer := contract.NormalizeInboundPeer(peer)
	var removed []contract.MessageID
	kept := make([]*SMSRecord, 0, len(st.SMS))
	for _, r := range st.SMS {
		hit := want[r.ID]
		if ids == nil {
			hit = r.Peer == peer || r.Peer == altPeer
		}
		if hit {
			removed = append(removed, r.ID)
			st.SMSTombstones = append(st.SMSTombstones, r.Tombstone())
			// A retry in flight is still shown as the previous attempt.
			// Retain the second marker if the retry completes after deletion.
			if a := st.Sending; a != nil && a.Retry && a.Record.ID == r.ID {
				st.SMSTombstones = append(st.SMSTombstones, a.Record.Tombstone())
			}
			continue
		}
		kept = append(kept, r)
	}
	st.SMS = kept
	if len(removed) > 0 {
		st.smsIdx = nil
	}
	return removed
}

// PruneSMSTombstones retains the newest deletion markers within the limit.
func (st *State) PruneSMSTombstones(now time.Time) {
	cutoff := now.Add(-SMSTombstoneRetention)
	kept := st.SMSTombstones[:0]
	for _, t := range st.SMSTombstones {
		if t != nil && !t.CreatedAt.Before(cutoff) {
			kept = append(kept, t)
		}
	}
	for i := len(kept); i < len(st.SMSTombstones); i++ {
		st.SMSTombstones[i] = nil
	}
	if len(kept) > MaxSMSTombstones {
		sort.SliceStable(kept, func(i, j int) bool { return kept[i].CreatedAt.After(kept[j].CreatedAt) })
		for i := MaxSMSTombstones; i < len(kept); i++ {
			kept[i] = nil
		}
		kept = kept[:MaxSMSTombstones]
	}
	st.SMSTombstones = kept
}
