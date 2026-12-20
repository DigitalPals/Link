package store

import (
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestReceivedSMSIDsUseOnlyGatewayReceiptsAndInboundDeletionMarkers(t *testing.T) {
	st := newEmptyState()
	at := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	add := func(dir contract.Direction, id string, pixel bool) *SMSRecord {
		r := &SMSRecord{ID: contract.NewMessageID(), Direction: dir, Peer: "+31612345678", Body: "hoi",
			AttemptProvider: pixel, ProviderID: id, Fingerprint: SMSFingerprint(dir, "+31612345678", at, "hoi"), CreatedAt: at}
		st.AppendSMS(r)
		return r
	}
	first := add(contract.DirectionInbound, "first", true)
	add(contract.DirectionInbound, "second", true)
	old := add(contract.DirectionInbound, "", false)
	add(contract.DirectionInbound, "historical", false)
	send := add(contract.DirectionOutbound, "outgoing", true)
	st.DeleteSMS([]contract.MessageID{first.ID, old.ID, send.ID}, "")
	ids := st.ReceivedSMSIDs()
	if len(ids) != 2 || !ids["first"] || !ids["second"] {
		t.Fatal("only the received and deleted Pixel receipt IDs should match")
	}
	ids["new"] = true
	if st.ReceivedSMSIDs()["new"] {
		t.Fatal("adding a receipt to an uncommitted batch changed the persisted view")
	}
	if marker := st.SMSTombstones[0]; marker.Fingerprint != first.Fingerprint || marker.PeerBody != SMSPeerBodyHash(first.Peer, first.Body) || marker.ProviderID != first.ProviderID {
		t.Fatal("deletion must retain the existing on-disk fields")
	}
}

func TestPruneSMSTombstonesKeepsTheNewest(t *testing.T) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	st := newEmptyState()
	for i := 0; i < MaxSMSTombstones+5; i++ {
		st.SMSTombstones = append(st.SMSTombstones, &SMSTombstone{Fingerprint: "f", CreatedAt: now.Add(-time.Duration(i) * time.Minute)})
	}
	st.SMSTombstones = append(st.SMSTombstones, &SMSTombstone{CreatedAt: now.Add(-contract.SMSRetention - time.Hour)}, nil)
	st.PruneSMSTombstones(now)
	if len(st.SMSTombstones) != MaxSMSTombstones {
		t.Fatalf("%d tombstones kept", len(st.SMSTombstones))
	}
	for _, ts := range st.SMSTombstones {
		if ts.CreatedAt.Before(now.Add(-time.Duration(MaxSMSTombstones-1) * time.Minute)) {
			t.Fatal("an older tombstone was kept over a newer one")
		}
	}
}
