package store

import (
	"fmt"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func dirFSType(dir string) string {
	var st syscall.Statfs_t
	if err := syscall.Statfs(dir, &st); err != nil {
		return "unknown"
	}
	switch uint64(st.Type) {
	case 0x01021994:
		return "tmpfs"
	case 0xEF53:
		return "ext4"
	case 0x2FC12FC1:
		return "zfs"
	case 0x58465342:
		return "xfs"
	default:
		return fmt.Sprintf("0x%x", uint64(st.Type))
	}
}

func stateDirBytes(dir string) int64 {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	var total int64
	for _, e := range entries {
		if info, err := e.Info(); err == nil && !info.IsDir() {
			total += info.Size()
		}
	}
	return total
}

// buildFullBenchState builds a realistic worst-case production state:
// 8 enrolled devices, 60 recent calls (24h), 1000 call history entries,
// 1000 SMS messages, 2000 SMS tombstones, 24 favourites, and active rate-limit windows.
func buildFullBenchState(now time.Time) *State {
	st := newEmptyState()
	st.Favourites.Version = 12
	for i := 0; i < contract.MaxFavourites; i++ {
		st.Favourites.Numbers = append(st.Favourites.Numbers, fmt.Sprintf("+3161000%04d", i))
	}

	devIDs := make([]contract.DeviceID, 8)
	for i := 0; i < 8; i++ {
		id := contract.DeviceID(fmt.Sprintf("10000000-0000-4000-8000-%012d", i+1))
		devIDs[i] = id
		t := now.Add(-time.Duration(i+1) * time.Hour)
		prov := contract.PushAPNsVoIP
		env := contract.APNsProduction
		plat := contract.PlatformIOS
		alertTok := fmt.Sprintf("%064x", i+100)
		if i%2 == 1 {
			prov = contract.PushFCM
			env = ""
			plat = contract.PlatformAndroid
			alertTok = ""
		}
		st.Devices[id] = &Device{
			ID:           id,
			Name:         fmt.Sprintf("Phone %d", i+1),
			Platform:     plat,
			Enabled:      true,
			AppVersion:   "0.3.0",
			CreatedAt:    now.Add(-30 * 24 * time.Hour),
			LastSeenAt:   &t,
			APITokenHash: fmt.Sprintf("%064x", i+1),
			SIPMD5Cred:   fmt.Sprintf("%032x", i+1),
			PushKey:      "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
			Push: StoredPushRegistration{
				Registered:  true,
				Provider:    prov,
				Token:       fmt.Sprintf("%064x", i+1),
				Environment: env,
				AlertToken:  alertTok,
				UpdatedAt:   &t,
			},
		}
	}

	for i := 0; i < 60; i++ {
		cid := contract.CallID(fmt.Sprintf("20000000-0000-4000-8000-%012d", i+1))
		started := now.Add(-time.Duration(i+1) * 10 * time.Minute)
		answered := started.Add(4 * time.Second)
		ended := started.Add(120 * time.Second)
		st.Calls[cid] = &Call{
			ID:            cid,
			Version:       3,
			Direction:     contract.DirectionInbound,
			State:         contract.StateEnded,
			EndReason:     contract.EndCompleted,
			Remote:        contract.RemoteParty{Number: fmt.Sprintf("+3161234%04d", i), Presentation: contract.PresentationAllowed},
			OwnerDeviceID: devIDs[i%2],
			Devices: map[contract.DeviceID]contract.DeviceCallState{
				devIDs[0]: contract.DeviceAnswered,
				devIDs[1]: contract.DeviceAnsweredElsewhere,
			},
			PushedDevices: []contract.DeviceID{devIDs[0], devIDs[1]},
			CreatedAt:     started,
			AnsweredAt:    &answered,
			EndedAt:       &ended,
		}
	}

	st.History = make([]*HistoryRecord, 0, contract.MaxHistoryEntries)
	for i := 0; i < contract.MaxHistoryEntries; i++ {
		cid := contract.CallID(fmt.Sprintf("30000000-0000-4000-8000-%012d", contract.MaxHistoryEntries-i))
		started := now.Add(-time.Duration(i+1) * time.Hour)
		answered := started.Add(5 * time.Second)
		ended := started.Add(90 * time.Second)
		var ansPtr *time.Time
		reason := contract.EndCompleted
		if i%3 == 0 {
			reason = contract.EndCallerCancelled
		} else {
			ansPtr = &answered
		}
		st.History = append(st.History, &HistoryRecord{
			CallID:    cid,
			Direction: contract.DirectionInbound,
			EndReason: reason,
			Remote:    contract.RemoteParty{Number: fmt.Sprintf("+3162000%04d", i%50), Presentation: contract.PresentationAllowed},
			Devices: map[contract.DeviceID]contract.DeviceCallState{
				devIDs[0]: contract.DeviceAnswered,
				devIDs[1]: contract.DeviceAnsweredElsewhere,
			},
			HandledBy:  &contract.HandledBy{DeviceID: devIDs[0], Name: "Phone 1"},
			StartedAt:  started,
			AnsweredAt: ansPtr,
			EndedAt:    ended,
		})
	}
	st.History = sortHistory(st.History)

	st.SMS = make([]*SMSRecord, 0, contract.MaxSMSMessages)
	for i := 0; i < contract.MaxSMSMessages; i++ {
		mid := contract.MessageID(fmt.Sprintf("40000000-0000-4000-8000-%012d", contract.MaxSMSMessages-i))
		ts := now.Add(-time.Duration(i+1) * 30 * time.Minute)
		dir := contract.DirectionInbound
		status := contract.SMSStatusReceived
		var sentBy *contract.HandledBy
		if i%2 == 1 {
			dir = contract.DirectionOutbound
			status = contract.SMSStatusSent
			sentBy = &contract.HandledBy{DeviceID: devIDs[0], Name: "Phone 1"}
		}
		peer := fmt.Sprintf("+3163000%04d", i%40)
		body := fmt.Sprintf("Realistic SMS message #%d checking in about dinner tonight.", i)
		st.SMS = append(st.SMS, &SMSRecord{
			ID:          mid,
			Direction:   dir,
			Status:      status,
			Peer:        peer,
			Body:        body,
			ProviderID:  fmt.Sprintf("uid-%d", i+1),
			Fingerprint: SMSFingerprint(dir, peer, ts, body),
			SentBy:      sentBy,
			CreatedAt:   ts,
			UpdatedAt:   ts,
		})
	}
	st.SMS = SortSMS(st.SMS)

	st.SMSTombstones = make([]*SMSTombstone, 0, MaxSMSTombstones)
	for i := 0; i < MaxSMSTombstones; i++ {
		ts := now.Add(-time.Duration(i+1) * 20 * time.Minute)
		peer := fmt.Sprintf("+3164000%04d", i%100)
		body := fmt.Sprintf("Deleted message #%d", i)
		st.SMSTombstones = append(st.SMSTombstones, &SMSTombstone{
			Direction:   contract.DirectionInbound,
			ProviderID:  fmt.Sprintf("del-uid-%d", i+1),
			Fingerprint: SMSFingerprint(contract.DirectionInbound, peer, ts, body),
			PeerBody:    SMSPeerBodyHash(peer, body),
			CreatedAt:   ts,
		})
	}

	for i := 0; i < 16; i++ {
		st.RateLimits[fmt.Sprintf("outbound:dev:%d", i)] = []int64{now.Add(-time.Minute).UnixNano(), now.Add(-2 * time.Minute).UnixNano()}
	}
	return st
}

func BenchmarkFileStoreSaveFullState(b *testing.B) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	dir := b.TempDir()
	b.Logf("store temp dir filesystem: %s (%s)", dirFSType(dir), dir)
	fs, _, err := Open(dir)
	if err != nil {
		b.Fatal(err)
	}
	st := buildFullBenchState(now)
	if err := fs.Save(st); err != nil {
		b.Fatal(err)
	}

	b.ReportAllocs()
	b.ResetTimer()
	syncs := fs.SyncCount()
	for i := 0; i < b.N; i++ {
		if err := fs.Save(st); err != nil {
			b.Fatal(err)
		}
	}
	b.StopTimer()
	b.ReportMetric(float64(fs.SyncCount()-syncs)/float64(b.N), "fsyncs/op")
	b.ReportMetric(float64(stateDirBytes(dir)), "disk_bytes")
}

// BenchmarkFileStoreSaveHotState writes what a call transition changes:
// the devices, calls and limits (state.json since the split; the whole
// state before it).
func BenchmarkFileStoreSaveHotState(b *testing.B) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	dir := b.TempDir()
	b.Logf("store temp dir filesystem: %s (%s)", dirFSType(dir), dir)
	fs, _, err := Open(dir)
	if err != nil {
		b.Fatal(err)
	}
	st := buildFullBenchState(now)
	if err := fs.Save(st); err != nil {
		b.Fatal(err)
	}

	b.ReportAllocs()
	b.ResetTimer()
	syncs := fs.SyncCount()
	for i := 0; i < b.N; i++ {
		if err := fs.SaveDomains(st, DomainState); err != nil {
			b.Fatal(err)
		}
	}
	b.StopTimer()
	b.ReportMetric(float64(fs.SyncCount()-syncs)/float64(b.N), "fsyncs/op")
	b.ReportMetric(float64(stateDirBytes(dir)), "disk_bytes")
}

func BenchmarkFileStoreOpenFullState(b *testing.B) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	dir := b.TempDir()
	fs, _, err := Open(dir)
	if err != nil {
		b.Fatal(err)
	}
	st := buildFullBenchState(now)
	if err := fs.Save(st); err != nil {
		b.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dir, "state.json")); err != nil {
		b.Fatal(err)
	}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, _, err := Open(dir); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkPruneSMSFull(b *testing.B) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	st := buildFullBenchState(now)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.SMS = PruneSMS(st.SMS, now)
	}
}

func BenchmarkReceivedSMSIDs(b *testing.B) {
	st := buildFullBenchState(time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if st.ReceivedSMSIDs()["no-such-uid"] {
			b.Fatal("unexpected match")
		}
	}
}

func BenchmarkListHistoryPage(b *testing.B) {
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	st := buildFullBenchState(now)
	devID := contract.DeviceID("10000000-0000-4000-8000-000000000001")
	_, curStr := st.ListHistory(devID, 50, nil)
	cur, ok := contract.ParseHistoryCursor(curStr)
	if !ok {
		b.Fatal("bad cursor")
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		entries, _ := st.ListHistory(devID, 50, &cur)
		if len(entries) != 50 {
			b.Fatalf("got %d", len(entries))
		}
	}
}
