package store

import (
	"encoding/json"
	"fmt"
	"math/rand/v2"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func readJSONKeys(t *testing.T, path string) map[string]json.RawMessage {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]json.RawMessage
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("%s: %v", path, err)
	}
	return m
}

func legacyTestState(now time.Time) *State {
	st := newEmptyState()
	dev := &Device{ID: contract.DeviceID("10000000-0000-4000-8000-000000000001"), Name: "iPhone Duo", Enabled: true, CreatedAt: now}
	st.Devices[dev.ID] = dev
	st.LineDown[contract.LineTrunkUnregistered] = now
	ended := now.Add(-time.Hour)
	st.History = []*HistoryRecord{{CallID: contract.CallID("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"), Remote: contract.RemoteParty{Number: "+31612345678"}, EndedAt: ended}}
	st.SMS = []*SMSRecord{{
		ID: contract.NewMessageID(), Direction: contract.DirectionInbound, Status: contract.SMSStatusReceived,
		Peer: "+31612345678", Body: "Hoi", ProviderID: "101",
		Fingerprint: SMSFingerprint(contract.DirectionInbound, "+31612345678", now, "Hoi"), CreatedAt: now, UpdatedAt: now,
	}}
	st.SMSTombstones = []*SMSTombstone{{Direction: contract.DirectionInbound, ProviderID: "99", Fingerprint: "fp", PeerBody: "pb", CreatedAt: now}}
	st.SMSLastSyncedAt = &now
	return st
}

// TestOpenMigratesLegacyStateFile: a single pre-split state.json opens
// unchanged; the first save writes history.json and sms.json before
// state.json drops their records, and a failed cold write leaves the
// legacy state.json (still holding them) in place.
func TestOpenMigratesLegacyStateFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	legacy, err := json.MarshalIndent(legacyTestState(now), "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	statePath := filepath.Join(dir, "state.json")
	if err := os.WriteFile(statePath, legacy, 0o600); err != nil {
		t.Fatal(err)
	}

	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st.Devices) != 1 || len(st.History) != 1 || len(st.SMS) != 1 || len(st.SMSTombstones) != 1 || st.SMSLastSyncedAt == nil {
		t.Fatalf("legacy state not loaded: %d devices, %d history, %d sms", len(st.Devices), len(st.History), len(st.SMS))
	}

	// sms.json cannot be written (a directory is in the way): history.json
	// is written, state.json keeps the texts.
	blocker := filepath.Join(dir, "sms.json")
	if err := os.MkdirAll(filepath.Join(blocker, "x"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := fs.Save(st); err == nil {
		t.Fatal("save with sms.json blocked succeeded")
	}
	if fs.Writable() || fs.FailedDomains() != DomainSMS {
		t.Fatalf("writable=%v failed=%v after a failed sms write", fs.Writable(), fs.FailedDomains())
	}
	if keys := readJSONKeys(t, statePath); keys["sms"] == nil || keys["history"] == nil {
		t.Fatal("state.json lost records whose own file was not written")
	}
	if err := os.RemoveAll(blocker); err != nil {
		t.Fatal(err)
	}
	if _, st2, err := Open(dir); err != nil || len(st2.SMS) != 1 || len(st2.History) != 1 {
		t.Fatalf("reopen after the failed save: %v", err)
	}

	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	if !fs.Writable() || fs.FailedDomains() != 0 {
		t.Fatal("store not writable after a good save")
	}
	keys := readJSONKeys(t, statePath)
	for _, k := range []string{"sms", "sms_tombstones", "sms_last_synced_at", "history", "deleted_history"} {
		if _, ok := keys[k]; ok {
			t.Fatalf("split state.json still holds %q", k)
		}
	}
	for _, k := range []string{"devices", "line_down"} {
		if _, ok := keys[k]; !ok {
			t.Fatalf("state.json lacks %q", k)
		}
	}
	for _, name := range []string{"state.json", "history.json", "sms.json"} {
		info, err := os.Stat(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		if info.Mode().Perm() != 0o600 {
			t.Fatalf("%s mode %v, want 0600", name, info.Mode().Perm())
		}
	}
	matches, _ := filepath.Glob(filepath.Join(dir, "*.tmp*"))
	if len(matches) != 0 {
		t.Fatalf("temp files left: %v", matches)
	}

	_, st3, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st3.Devices) != 1 || len(st3.History) != 1 || len(st3.SMS) != 1 || len(st3.SMSTombstones) != 1 ||
		st3.SMSLastSyncedAt == nil || !st3.SMSLastSyncedAt.Equal(now) || st3.SMS[0].Body != "Hoi" {
		t.Fatal("split files did not reopen to the same state")
	}

	// Each domain writes only its own file.
	before := map[string]os.FileInfo{}
	for _, name := range []string{"state.json", "history.json", "sms.json"} {
		before[name], _ = os.Stat(filepath.Join(dir, name))
	}
	if err := fs.SaveDomains(st, DomainSMS); err != nil {
		t.Fatal(err)
	}
	for name, info := range before {
		after, _ := os.Stat(filepath.Join(dir, name))
		if same := os.SameFile(info, after); same != (name != "sms.json") {
			t.Fatalf("%s rewritten=%v by an SMS-only save", name, !same)
		}
	}
}

func linearByID(recs []*SMSRecord, id contract.MessageID) *SMSRecord {
	for _, r := range recs {
		if r.ID == id {
			return r
		}
	}
	return nil
}

// Compare indexed reads and Gateway deduplication to linear scans
// across imports, deletions, edits and changes in inbox order.
func TestSMSIndexesMatchTheLinearScans(t *testing.T) {
	rng := rand.New(rand.NewPCG(6850, 851))
	base := time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)
	peers := []string{"+31612345678", "+31687654321", "Odido", "+31201234567"}
	bodies := []string{"Hoi", "Ja", "Tot straks", ""}
	dirs := []contract.Direction{contract.DirectionInbound, contract.DirectionOutbound}
	uid := func() string {
		if rng.IntN(3) == 0 {
			return ""
		}
		return fmt.Sprint(100 + rng.IntN(40))
	}
	when := func() time.Time { return base.Add(time.Duration(rng.IntN(7200)) * time.Second) }
	newRec := func() *SMSRecord {
		dir, peer, body, at := dirs[rng.IntN(2)], peers[rng.IntN(len(peers))], bodies[rng.IntN(len(bodies))], when()
		return &SMSRecord{
			ID: contract.NewMessageID(), Direction: dir, Status: contract.SMSStatusSent, Peer: peer, Body: body,
			AttemptProvider: rng.IntN(2) == 1, ProviderID: uid(), Fingerprint: SMSFingerprint(dir, peer, at, body), CreatedAt: at, UpdatedAt: at,
		}
	}

	st := newEmptyState()
	for i := 0; i < 60; i++ {
		st.SMS = append(st.SMS, newRec())
	}

	for step := 0; step < 3000; step++ {
		switch op := rng.IntN(20); {
		case op < 4:
			st.AppendSMS(newRec())
		case op < 7 && len(st.SMS) > 0:
			r := st.SMS[rng.IntN(len(st.SMS))]
			r.ProviderID = uid()
		case op == 7:
			st.SetSMS(SortSMS(st.SMS))
		case op == 8 && len(st.SMS) > 0:
			r := st.SMS[rng.IntN(len(st.SMS))]
			r.Peer = peers[rng.IntN(len(peers))]
			r.Fingerprint = SMSFingerprint(r.Direction, r.Peer, r.CreatedAt, r.Body)
			st.InvalidateSMSIndex()
		case op == 9 && len(st.SMS) > 0:
			r := st.SMS[rng.IntN(len(st.SMS))]
			st.DeleteSMS([]contract.MessageID{r.ID}, r.Peer)
		case op == 10:
			// Records appended straight to the slice rebuild the index.
			st.SMS = append(st.SMS, newRec())
		}

		ix := st.SMSIndex()
		seen := st.ReceivedSMSIDs()
		for q := 0; q < 5; q++ {
			pid := uid()
			want := false
			for _, r := range st.SMS {
				if pid != "" && r.AttemptProvider && r.Direction == contract.DirectionInbound && pid == r.ProviderID {
					want = true
				}
			}
			for _, marker := range st.SMSTombstones {
				if pid != "" && marker.Direction == contract.DirectionInbound && pid == marker.ProviderID {
					want = true
				}
			}
			if seen[pid] != want {
				t.Fatalf("step %d: receipt lookup disagrees with inbox and deletion markers", step)
			}
		}
		if len(st.SMS) > 0 {
			id := st.SMS[rng.IntN(len(st.SMS))].ID
			if ix.ByID(id) != linearByID(st.SMS, id) {
				t.Fatalf("step %d: ByID differs", step)
			}
			if cur := st.CurrentSMSIndex(); cur != ix {
				t.Fatalf("step %d: index not current right after SMSIndex", step)
			}
		}
	}
}
