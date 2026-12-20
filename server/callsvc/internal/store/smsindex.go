package store

import "github.com/DigitalPals/link/server/callsvc/contract"

// SMSIndex tracks message IDs for inbox reads. Only the Gateway receipt
// ID can identify an incoming text during sync, including after deletion.
type SMSIndex struct {
	n           int
	base        **SMSRecord
	first, last *SMSRecord
	byID        map[contract.MessageID]*SMSRecord
}

func buildSMSIndex(recs []*SMSRecord) *SMSIndex {
	ix := &SMSIndex{byID: make(map[contract.MessageID]*SMSRecord, len(recs))}
	for _, r := range recs {
		ix.add(r)
	}
	if len(recs) > 0 {
		ix.base = &recs[0]
	}
	return ix
}

func (ix *SMSIndex) add(r *SMSRecord) {
	if ix.n == 0 {
		ix.first = r
	}
	ix.last = r
	ix.n++
	if r == nil {
		return
	}
	if _, dup := ix.byID[r.ID]; !dup {
		ix.byID[r.ID] = r
	}
}

// current reports whether ix still describes recs.
func (ix *SMSIndex) current(recs []*SMSRecord) bool {
	if ix == nil || ix.n != len(recs) {
		return false
	}
	return ix.n == 0 || (ix.base == &recs[0] && ix.first == recs[0] && ix.last == recs[len(recs)-1])
}

// SMSIndex returns the index of st.SMS, building it when st.SMS changed
// since (a new slice or records appended directly). The caller holds
// exclusive access to st.
func (st *State) SMSIndex() *SMSIndex {
	if !st.smsIdx.current(st.SMS) {
		st.smsIdx = buildSMSIndex(st.SMS)
	}
	return st.smsIdx
}

// CurrentSMSIndex returns the index when it still describes st.SMS, else nil
// (it never builds one, so it is safe under a shared lock).
func (st *State) CurrentSMSIndex() *SMSIndex {
	if st.smsIdx.current(st.SMS) {
		return st.smsIdx
	}
	return nil
}

// InvalidateSMSIndex drops the index after replacing records in place.
func (st *State) InvalidateSMSIndex() { st.smsIdx = nil }

// AppendSMS appends r to st.SMS, keeping a current index current.
func (st *State) AppendSMS(r *SMSRecord) {
	cur := st.smsIdx.current(st.SMS)
	st.SMS = append(st.SMS, r)
	if cur {
		st.smsIdx.add(r)
		st.smsIdx.base = &st.SMS[0]
	}
}

// SetSMS replaces st.SMS (a pruned or re-sorted list); the index is rebuilt
// when next needed.
func (st *State) SetSMS(records []*SMSRecord) {
	st.SMS = records
	st.smsIdx = nil
}

// ByID returns the record with id, or nil.
func (ix *SMSIndex) ByID(id contract.MessageID) *SMSRecord {
	return ix.byID[id]
}

// ReceivedSMSIDs returns a snapshot for a single Gateway journal batch.
// Include inbound deletion markers, but never identify messages by their
// text, timestamp or sender. A second identical text has its own ID.
func (st *State) ReceivedSMSIDs() map[string]bool {
	ids := make(map[string]bool, len(st.SMS)+len(st.SMSTombstones))
	for _, rec := range st.SMS {
		if rec != nil && rec.AttemptProvider && rec.Direction == contract.DirectionInbound && rec.ProviderID != "" {
			ids[rec.ProviderID] = true
		}
	}
	for _, tomb := range st.SMSTombstones {
		if tomb != nil && tomb.Direction == contract.DirectionInbound && tomb.ProviderID != "" {
			ids[tomb.ProviderID] = true
		}
	}
	return ids
}
