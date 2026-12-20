package engine

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/ratelimit"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

func engineBenchFSType(dir string) string {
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
	default:
		return fmt.Sprintf("0x%x", uint64(st.Type))
	}
}

// latencyARI wraps fakeARI and optionally simulates loopback ARI HTTP RTT.
type latencyARI struct {
	*fakeARI
	rtt time.Duration
}

func (l *latencyARI) sleep() {
	if l.rtt > 0 {
		time.Sleep(l.rtt)
	}
}

func (l *latencyARI) RingChannel(ctx context.Context, id string) error {
	l.sleep()
	return l.fakeARI.RingChannel(ctx, id)
}

func (l *latencyARI) AnswerChannel(ctx context.Context, id string) error {
	l.sleep()
	return l.fakeARI.AnswerChannel(ctx, id)
}

func (l *latencyARI) HangupChannel(ctx context.Context, id string, cause int) error {
	l.sleep()
	return l.fakeARI.HangupChannel(ctx, id, cause)
}

func (l *latencyARI) OriginateChannel(ctx context.Context, p ari.OriginateParams) (*ari.Channel, error) {
	l.sleep()
	return l.fakeARI.OriginateChannel(ctx, p)
}

func (l *latencyARI) CreateBridge(ctx context.Context, bridgeType string) (*ari.Bridge, error) {
	l.sleep()
	return l.fakeARI.CreateBridge(ctx, bridgeType)
}

func (l *latencyARI) AddChannelsToBridge(ctx context.Context, bridgeID string, channelIDs ...string) error {
	l.sleep()
	return l.fakeARI.AddChannelsToBridge(ctx, bridgeID, channelIDs...)
}

func (l *latencyARI) DestroyBridge(ctx context.Context, bridgeID string) error {
	l.sleep()
	return l.fakeARI.DestroyBridge(ctx, bridgeID)
}

type benchEnv struct {
	stateDir string
	eng      *Engine
	ari      *latencyARI
	smsProv  *fakeSMSProvider
	dev1     contract.DeviceID
	dev2     contract.DeviceID
	tok1     string
	tok2     string
	baseNow  time.Time
	now      *atomic.Int64
}

func newFullBenchEnv(b *testing.B, ariRTT time.Duration) *benchEnv {
	b.Helper()
	dir := b.TempDir()
	b.Logf("engine temp dir filesystem: %s (%s)", engineBenchFSType(dir), dir)
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		b.Fatal(err)
	}
	baseNow := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	var nowUnix atomic.Int64
	nowUnix.Store(baseNow.UnixNano())
	nowFn := func() time.Time { return time.Unix(0, nowUnix.Load()).UTC() }

	placeholderDev1 := contract.DeviceID("10000000-0000-4000-8000-000000000001")
	placeholderDev2 := contract.DeviceID("10000000-0000-4000-8000-000000000002")

	// Populate realistic worst-case state matching store/bench_test.go:
	// 60 calls (24h), 1000 history (with HandledBy & Devices), 1000 SMS (with SentBy),
	// 2000 tombstones, 24 favourites.
	st.Favourites.Version = 12
	for i := 0; i < contract.MaxFavourites; i++ {
		st.Favourites.Numbers = append(st.Favourites.Numbers, fmt.Sprintf("+3161000%04d", i))
	}
	for i := 0; i < 60; i++ {
		cid := contract.CallID(fmt.Sprintf("20000000-0000-4000-8000-%012d", i+1))
		started := baseNow.Add(-time.Duration(i+1) * 10 * time.Minute)
		answered := started.Add(4 * time.Second)
		ended := started.Add(120 * time.Second)
		st.Calls[cid] = &store.Call{
			ID:            cid,
			Version:       3,
			Direction:     contract.DirectionInbound,
			State:         contract.StateEnded,
			EndReason:     contract.EndCompleted,
			Remote:        contract.RemoteParty{Number: fmt.Sprintf("+3161234%04d", i), Presentation: contract.PresentationAllowed},
			OwnerDeviceID: placeholderDev1,
			Devices: map[contract.DeviceID]contract.DeviceCallState{
				placeholderDev1: contract.DeviceAnswered,
				placeholderDev2: contract.DeviceAnsweredElsewhere,
			},
			PushedDevices: []contract.DeviceID{placeholderDev1, placeholderDev2},
			CreatedAt:     started,
			AnsweredAt:    &answered,
			EndedAt:       &ended,
		}
	}
	for i := 0; i < contract.MaxHistoryEntries; i++ {
		cid := contract.CallID(fmt.Sprintf("30000000-0000-4000-8000-%012d", contract.MaxHistoryEntries-i))
		started := baseNow.Add(-time.Duration(i+1) * time.Hour)
		answered := started.Add(5 * time.Second)
		ended := started.Add(90 * time.Second)
		st.History = append(st.History, &store.HistoryRecord{
			CallID:    cid,
			Direction: contract.DirectionInbound,
			EndReason: contract.EndCompleted,
			Remote:    contract.RemoteParty{Number: fmt.Sprintf("+3162000%04d", i%50), Presentation: contract.PresentationAllowed},
			Devices: map[contract.DeviceID]contract.DeviceCallState{
				placeholderDev1: contract.DeviceAnswered,
				placeholderDev2: contract.DeviceAnsweredElsewhere,
			},
			HandledBy:  &contract.HandledBy{DeviceID: placeholderDev1, Name: "iPhone Duo"},
			StartedAt:  started,
			AnsweredAt: &answered,
			EndedAt:    ended,
		})
	}
	// Gateway journal contains 150 active and 50 deleted receipts.
	inbox := make([]sms.RawMessage, 0, 200)
	for i := 0; i < contract.MaxSMSMessages; i++ {
		mid := contract.MessageID(fmt.Sprintf("40000000-0000-4000-8000-%012d", contract.MaxSMSMessages-i))
		ts := baseNow.Add(-time.Duration(i+1) * 30 * time.Minute)
		dir := contract.DirectionInbound
		status := contract.SMSStatusReceived
		var sentBy *contract.HandledBy
		if i%2 == 1 {
			dir = contract.DirectionOutbound
			status = contract.SMSStatusSent
			sentBy = &contract.HandledBy{DeviceID: placeholderDev1, Name: "iPhone Duo"}
		}
		peer := fmt.Sprintf("+3163000%04d", i%40)
		body := fmt.Sprintf("Realistic SMS message #%d checking in about dinner tonight.", i)
		uid := fmt.Sprintf("uid-%d", i+1)
		st.SMS = append(st.SMS, &store.SMSRecord{AttemptProvider: true,
			ID:          mid,
			Direction:   dir,
			Status:      status,
			Peer:        peer,
			Body:        body,
			ProviderID:  uid,
			Fingerprint: store.SMSFingerprint(dir, peer, ts, body),
			SentBy:      sentBy,
			CreatedAt:   ts,
			UpdatedAt:   ts,
		})
		if i < 300 && dir == contract.DirectionInbound {
			inbox = append(inbox, sms.RawMessage{
				ProviderID: uid,
				Direction:  sms.DirectionInbound,
				Peer:       peer,
				Body:       body,
				Timestamp:  ts,
			})
		}
	}
	st.SMS = store.SortSMS(st.SMS)
	for i := 0; i < store.MaxSMSTombstones; i++ {
		ts := baseNow.Add(-time.Duration(i+1) * 20 * time.Minute)
		peer := fmt.Sprintf("+3164000%04d", i%100)
		body := fmt.Sprintf("Deleted message #%d", i)
		uid := fmt.Sprintf("del-uid-%d", i+1)
		st.SMSTombstones = append(st.SMSTombstones, &store.SMSTombstone{
			Direction:   contract.DirectionInbound,
			ProviderID:  uid,
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, peer, ts, body),
			PeerBody:    store.SMSPeerBodyHash(peer, body),
			CreatedAt:   ts,
		})
		if i < 50 {
			inbox = append(inbox, sms.RawMessage{
				ProviderID: uid,
				Direction:  sms.DirectionInbound,
				Peer:       peer,
				Body:       body,
				Timestamp:  ts,
			})
		}
	}
	if err := fs.Save(st); err != nil {
		b.Fatal(err)
	}

	smsProv := &fakeSMSProvider{inbox: inbox}
	la := &latencyARI{fakeARI: newFakeARI(), rtt: ariRTT}
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))

	mob := &mobileFixture{}
	eng := New(Config{
		Mobile:      mob,
		Version:     "bench",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("B", 43),
		SMSProvider: smsProv,
		Now:         nowFn,
		Logger:      logger,
	}, fs, st, la, []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	eng.OnARIConnect(context.Background())

	enroll := func(name string, plat contract.Platform, prov contract.PushProvider, env contract.APNsEnvironment, ip string) (contract.DeviceID, string) {
		code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: name})
		if apiErr != nil {
			b.Fatal(apiErr)
		}
		tok := fmt.Sprintf("%064x", len(name)+int(ip[len(ip)-1]))
		if prov == contract.PushFCM {
			tok = fmt.Sprintf("fcm-tok-%048x", len(name)+int(ip[len(ip)-1]))
		}
		reg := &contract.PushRegistration{
			Provider:    prov,
			Token:       tok,
			Environment: env,
		}
		res, apiErr := eng.Enroll(context.Background(), ip, contract.EnrollRequest{
			Code:       code.Code,
			Platform:   plat,
			DeviceName: name,
			AppVersion: "0.3.0",
			Push:       reg,
		})
		if apiErr != nil {
			b.Fatal(apiErr)
		}
		return res.Device.DeviceID, res.Credentials.APIToken
	}

	dev1, tok1 := enroll("iPhone Duo", contract.PlatformIOS, contract.PushAPNsVoIP, contract.APNsProduction, "10.42.0.11")
	dev2, tok2 := enroll("Galaxy Z Fold8", contract.PlatformAndroid, contract.PushFCM, "", "10.42.0.12")
	for i := 3; i <= 8; i++ {
		_, _ = enroll(fmt.Sprintf("Extra %d", i), contract.PlatformAndroid, contract.PushFCM, "", fmt.Sprintf("10.42.0.%d", 10+i))
	}

	b.Cleanup(func() { eng.Close() })
	return &benchEnv{stateDir: filepath.Join(dir, "state"), eng: eng, ari: la, smsProv: smsProv, dev1: dev1, dev2: dev2, tok1: tok1, tok2: tok2, baseNow: baseNow, now: &nowUnix}
}

// benchDiskStart and report add the disk side of an engine benchmark:
// fsyncs/op (file and directory fsyncs, background writes included),
// flush_us/op (draining the background writer inside the loop, so
// deferred writes are paid for in ns/op too) and disk_bytes (the state
// directory after the run).
func (env *benchEnv) benchDiskStart() int64 { return env.eng.store.SyncCount() }

func (env *benchEnv) report(b *testing.B, syncs0 int64, flushTotal time.Duration) {
	b.ReportMetric(float64(env.eng.store.SyncCount()-syncs0)/float64(b.N), "fsyncs/op")
	b.ReportMetric(float64(flushTotal.Microseconds())/float64(b.N), "flush_us/op")
	var total int64
	if entries, err := os.ReadDir(env.stateDir); err == nil {
		for _, de := range entries {
			if info, err := de.Info(); err == nil && !info.IsDir() {
				total += info.Size()
			}
		}
	}
	b.ReportMetric(float64(total), "disk_bytes")
}

// flush drains the background writer, timed.
func (env *benchEnv) flush(total *time.Duration) {
	t := time.Now()
	env.eng.Flush()
	*total += time.Since(t)
}

// BenchmarkInboundCallPhases_Disk0msARI measures each user-felt critical phase
// of an inbound call separately WITHOUT clock drift (keeps all 90-day state intact):
//   - ring_us/op: StasisStart -> push enqueued + 180 RingChannel
//   - answer_us/op: waking AuthenticateDevice + AnswerCall return
//   - bridge_us/op: StasisStart(join) -> bridged & StateConnected
//   - ns/op includes draining background persistence (Flush, each iteration,
//     also flush_us/op) and pushes, so deferred work is never left out.
func BenchmarkInboundCallPhases_Disk0msARI(b *testing.B) {
	benchmarkInboundCallPhases(b, 0)
}

func BenchmarkInboundCallPhases_Disk1msARI(b *testing.B) {
	benchmarkInboundCallPhases(b, 1*time.Millisecond)
}

func benchmarkInboundCallPhases(b *testing.B, ariRTT time.Duration) {
	env := newFullBenchEnv(b, ariRTT)
	ctx := context.Background()
	sipUser1 := contract.SIPUsername(env.dev1)

	var ringTotal, answerTotal, bridgeTotal, flushTotal time.Duration
	env.eng.Flush()
	b.ReportAllocs()
	b.ResetTimer()
	syncs0 := env.benchDiskStart()
	for i := 0; i < b.N; i++ {
		// Force LastSeenAt stale (>1 min) without drifting the clock across days/months!
		b.StopTimer()
		env.eng.mu.Lock()
		env.eng.state.Devices[env.dev1].SetLastSeen(env.baseNow.Add(-5 * time.Minute))
		env.eng.mu.Unlock()
		b.StartTimer()

		trunkID := fmt.Sprintf("trunk-%d", i)
		devChanID := fmt.Sprintf("dev-%d", i)

		// Phase 1: StasisStart -> push enqueued & RingChannel sent
		t0 := time.Now()
		mob := env.eng.cfg.Mobile.(*mobileFixture)
		env.eng.HandleARIEvent(ctx, mob.offer(trunkID, "+31612345678"))
		ringTotal += time.Since(t0)

		// Phase 2: Waking phone authenticates and answers
		t1 := time.Now()
		dev, apiErr := env.eng.AuthenticateDevice("10.42.0.11", env.tok1)
		if apiErr != nil {
			b.Fatal(apiErr)
		}
		active := env.eng.ActiveCallsFor(dev.ID)
		if len(active) != 1 {
			b.Fatalf("active=%d", len(active))
		}
		ans, apiErr := env.eng.AnswerCall(ctx, dev.ID, active[0].CallID)
		if apiErr != nil || ans.Join == nil {
			b.Fatalf("answer err=%v", apiErr)
		}
		answerTotal += time.Since(t1)

		// Phase 3: Join leg arrives -> bridged & connected
		t2 := time.Now()
		env.eng.HandleARIEvent(ctx, ari.Event{
			Type: "StasisStart",
			Args: []string{"join"},
			Channel: &ari.Channel{
				ID:       devChanID,
				Name:     "PJSIP/" + sipUser1 + "-0001",
				Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension},
			},
		})
		v, apiErr := env.eng.GetCall(dev.ID, active[0].CallID)
		if apiErr != nil || v.State != contract.StateConnected {
			b.Fatalf("expected connected after join, got state=%q err=%v", v.State, apiErr)
		}
		bridgeTotal += time.Since(t2)

		// Phase 4: Hangup
		env.eng.HandleARIEvent(ctx, ari.Event{
			Type:    "ChannelDestroyed",
			Channel: &ari.Channel{ID: trunkID},
			Cause:   16,
		})
		env.flush(&flushTotal)
	}
	// Drain all queued pushes so async work is accounted for before stopping the timer.
	env.eng.PushWait()
	b.StopTimer()
	env.report(b, syncs0, flushTotal)
	b.ReportMetric(float64(ringTotal.Microseconds())/float64(b.N), "ring_us/op")
	b.ReportMetric(float64(answerTotal.Microseconds())/float64(b.N), "answer_us/op")
	b.ReportMetric(float64(bridgeTotal.Microseconds())/float64(b.N), "bridge_us/op")
}

// BenchmarkOutboundPlaceCall_Disk places outbound calls without advancing clock across 90-day retention.
func BenchmarkOutboundPlaceCall_Disk(b *testing.B) {
	env := newFullBenchEnv(b, 0)
	ctx := context.Background()

	var flushTotal time.Duration
	env.eng.Flush()
	b.ReportAllocs()
	b.ResetTimer()
	syncs0 := env.benchDiskStart()
	for i := 0; i < b.N; i++ {
		if i%4 == 0 {
			// Reset outbound rate-limit buckets cleanly while timer is stopped so clock never drifts.
			b.StopTimer()
			env.eng.mu.Lock()
			env.eng.limiter = ratelimit.New(nil)
			env.eng.mu.Unlock()
			b.StartTimer()
		}
		idemp := fmt.Sprintf("50000000-0000-4000-8000-%012d", i+1)
		res, apiErr := env.eng.PlaceCall(ctx, env.dev1, idemp, contract.PlaceCallRequest{To: "06 1234 5678"})
		if apiErr != nil {
			b.Fatal(apiErr)
		}
		if _, apiErr := env.eng.HangupCall(ctx, env.dev1, res.Call.CallID); apiErr != nil {
			b.Fatal(apiErr)
		}
		env.flush(&flushTotal)
	}
	b.StopTimer()
	env.report(b, syncs0, flushTotal)
}

// BenchmarkConcurrentReadLatencyUnderAuthStorm runs a real concurrent auth-failure
// storm across unbounded rotating IPs (never saturating 20/min buckets) while measuring
// legitimate phone read latency (p50 and p99 microseconds).
func BenchmarkConcurrentReadLatencyUnderAuthStorm(b *testing.B) {
	env := newFullBenchEnv(b, 0)
	var ipSeq atomic.Uint64
	stop := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			select {
			case <-stop:
				return
			default:
				n := ipSeq.Add(1)
				src := fmt.Sprintf("10.42.%d.%d", (n/250)%250, 1+(n%250))
				_, _ = env.eng.AuthenticateDevice(src, "lnkd_invalid_token_format")
			}
		}
	}()

	// Wait briefly until writer goroutine has entered the storm.
	for ipSeq.Load() < 2 {
		time.Sleep(100 * time.Microsecond)
	}

	latencies := make([]int64, 0, b.N)
	b.ReportAllocs()
	b.ResetTimer()
	syncs0 := env.benchDiskStart()
	for i := 0; i < b.N; i++ {
		t0 := time.Now()
		dev, apiErr := env.eng.AuthenticateDevice("10.42.0.11", env.tok1)
		if apiErr != nil {
			b.Fatal(apiErr)
		}
		res := env.eng.ListHistory(dev.ID, contract.HistoryQuery{Limit: 50})
		if len(res.Entries) != 50 {
			b.Fatalf("entries=%d", len(res.Entries))
		}
		latencies = append(latencies, time.Since(t0).Microseconds())
	}
	b.StopTimer()
	close(stop)
	wg.Wait()
	b.ReportMetric(float64(env.eng.store.SyncCount()-syncs0)/float64(b.N), "fsyncs/op")

	sort.Slice(latencies, func(i, j int) bool { return latencies[i] < latencies[j] })
	p50 := latencies[len(latencies)/2]
	p99 := latencies[(len(latencies)*99)/100]
	b.ReportMetric(float64(p50), "p50_us")
	b.ReportMetric(float64(p99), "p99_us")
}

// BenchmarkSMSSyncMixed_200vs1000And2000Tombstones benchmarks SyncSMS with 150 active
// messages + 50 tombstoned entries against 1000 SMS & 2000 tombstones.
func BenchmarkSMSSyncMixed_200vs1000And2000Tombstones(b *testing.B) {
	env := newFullBenchEnv(b, 0)
	ctx := context.Background()
	_, _ = env.eng.SyncSMS(ctx)

	var flushTotal time.Duration
	env.eng.Flush()
	b.ReportAllocs()
	b.ResetTimer()
	syncs0 := env.benchDiskStart()
	for i := 0; i < b.N; i++ {
		if _, apiErr := env.eng.SyncSMS(ctx); apiErr != nil {
			b.Fatal(apiErr)
		}
		env.flush(&flushTotal)
	}
	b.StopTimer()
	env.report(b, syncs0, flushTotal)
}

func BenchmarkSMSSyncNoUID_200vs1000And2000Tombstones(b *testing.B) {
	env := newFullBenchEnv(b, 0)
	for i := range env.smsProv.inbox {
		env.smsProv.inbox[i].ProviderID = ""
	}
	ctx := context.Background()
	_, _ = env.eng.SyncSMS(ctx)

	var flushTotal time.Duration
	env.eng.Flush()
	b.ReportAllocs()
	b.ResetTimer()
	syncs0 := env.benchDiskStart()
	for i := 0; i < b.N; i++ {
		if _, apiErr := env.eng.SyncSMS(ctx); apiErr != nil {
			b.Fatal(apiErr)
		}
		env.flush(&flushTotal)
	}
	b.StopTimer()
	env.report(b, syncs0, flushTotal)
}

func BenchmarkReadPathsFullState(b *testing.B) {
	env := newFullBenchEnv(b, 0)

	b.Run("ListHistory_Page1", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			r := env.eng.ListHistory(env.dev1, contract.HistoryQuery{Limit: 50})
			if len(r.Entries) != 50 {
				b.Fatalf("got %d", len(r.Entries))
			}
		}
	})

	b.Run("ListSMS_Page5Cursor", func(b *testing.B) {
		var cur *contract.SMSCursor
		for p := 0; p < 4; p++ {
			r := env.eng.ListSMSMessages(contract.SMSQuery{Limit: 50, Before: cur})
			parsed, ok := contract.ParseSMSCursor(r.NextBefore)
			if !ok {
				b.Fatal("bad cursor")
			}
			cur = &parsed
		}
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			r := env.eng.ListSMSMessages(contract.SMSQuery{Limit: 50, Before: cur})
			if len(r.Messages) != 50 {
				b.Fatalf("got %d", len(r.Messages))
			}
		}
	})

	b.Run("GetSMS_OldestMessage", func(b *testing.B) {
		oldestID := contract.MessageID("40000000-0000-4000-8000-000000000001")
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			if _, apiErr := env.eng.GetSMSMessage(oldestID); apiErr != nil {
				b.Fatal(apiErr)
			}
		}
	})
}
