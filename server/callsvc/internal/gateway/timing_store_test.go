package gateway

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

func timingFilePath(r *rig) string {
	return filepath.Join(r.dir.Name(), timingFileName)
}

func discardTimingLog(r *rig) {
	r.mu.Lock()
	r.timing.log = slog.New(slog.NewTextHandler(io.Discard, nil))
	r.mu.Unlock()
}

func captureTimingLog(r *rig) *bytes.Buffer {
	var buf bytes.Buffer
	r.mu.Lock()
	r.timing.log = slog.New(slog.NewJSONHandler(&buf, nil))
	r.mu.Unlock()
	return &buf
}

func TestTimingPersistenceRestartRoundTripAndPrivacy(t *testing.T) {
	r := newRig(t)
	r.claim.Name = "Pixel 9 Pro XL"
	r.pair()
	discardTimingLog(r)
	r.sip = true
	r.admin("calls on")

	// No timing file is created on an empty paired slot before any call timing exists.
	if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
		t.Fatalf("unexpected timing file before any call: %v", err)
	}

	// 1. Matched inbound call (Link-first + Pixel report with Audio and Flow).
	r.ticks = 100 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:        c.CallDirIn,
		EndReason:        string(client.EndCompleted),
		EndedAt:          r.clock,
		EndedElapsed:     r.ticks,
		DurationMs:       24_500,
		StateMs:          i64(4),
		PushQueueMs:      i64(12),
		ARIRingMs:        i64(80),
		PushFirstMs:      i64(410),
		PushAllMs:        i64(410),
		PushTargets:      1,
		PushSent:         1,
		PushAttempts:     1,
		AnswerClaimMs:    i64(2_100),
		JoinMs:           i64(2_340),
		BridgedMs:        i64(2_430),
		AnswerToJoinMs:   i64(240),
		JoinToBridgeMs:   i64(90),
		AnswerToBridgeMs: i64(330),
	})

	r.ticks = 145 * time.Second
	chal := r.poll(200)
	r.ticks += 600 * time.Millisecond
	rep := ready(chal)
	rep.Call = &c.CallReport{
		Seq:         1,
		Dir:         c.CallDirIn,
		End:         c.CallEndNormal,
		EndedAgoMs:  45_100,
		DurationMs:  25_000,
		AsleepMs:    350,
		DialMs:      i64(40),
		RingMs:      i64(200),
		RingSleepMs: i64(350),
		AnswerMs:    i64(2_600),
		ActiveMs:    i64(170),
		MediaMs:     i64(120),
		TwoWayMs:    i64(310),
		Audio: &c.CallAudioReport{
			DownMaxMs: 68, DownOver40: 3, DownJitterMs: 8,
			UpMaxMs: 45, UpOver40: 1, UpJitterMs: 5,
			WriteMaxMs: 52, WriteOver40: 2,
			BridgeMaxMs: 74, BridgeOver40: 2, BridgeJitter: 7, BridgeStarved: 1,
			RTPJitterMs: 11, RTPJitterMax: 27, RTPLoss: 2,
			JBufMaxMs: 40, JBufEmpty: 1, RTTMs: 16,
			FIFODrops: 1, FIFOUnderruns: 3,
		},
		Flow: &c.CallFlowReport{
			ToLinkUnder: 4, ToPhoneUnder: 1, ToLinkDrop: 2, ToPhoneDrop: 0,
			ToLinkMaxDepth: 5, ToPhoneMaxDepth: 7, ToLinkFirstGapMs: 9_500,
			PeerLoss: 3, GainCuts: 6, GainPeak: 180, PumpMaxMs: 24,
		},
	}
	r.report(rep, c.Routes{Calls: true})

	// 2. Matched outbound call (Pixel-first + Link call).
	r.clock = r.clock.Add(time.Minute)
	r.ticks = 200 * time.Second
	chal2 := r.poll(200)
	r.ticks += 200 * time.Millisecond
	rep2 := ready(chal2)
	rep2.Call = &c.CallReport{
		Seq:        2,
		Dir:        c.CallDirOut,
		End:        c.CallEndNormal,
		EndedAgoMs: 100,
		DurationMs: 12_000,
		DialMs:     i64(20),
		RingMs:     i64(60),
		AnswerMs:   i64(2_000),
		ActiveMs:   i64(40),
		MediaMs:    i64(80),
		TwoWayMs:   i64(190),
	}
	r.report(rep2, c.Routes{Calls: true})

	r.ticks = 200*time.Second + 250*time.Millisecond
	r.RecordCall(LinkCallTiming{
		Direction:        c.CallDirOut,
		EndReason:        string(client.EndCompleted),
		EndedAt:          r.clock,
		EndedElapsed:     r.ticks,
		DurationMs:       12_400,
		JoinMs:           i64(200),
		OriginateMs:      i64(250),
		TrunkAnswerMs:    i64(2_370),
		BridgedMs:        i64(2_420),
		AnswerToBridgeMs: i64(50),
	})

	// 3. Matched inbound call with negative RTT inversion (clock_note preserved).
	r.clock = r.clock.Add(time.Minute)
	r.ticks = 300 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirIn,
		EndReason:    string(client.EndCancelled),
		EndedAt:      r.clock,
		EndedElapsed: r.ticks,
		DurationMs:   3_000,
		ARIRingMs:    i64(250),
		PushFirstMs:  i64(400),
	})
	r.ticks = 305 * time.Second
	chal3 := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep3 := ready(chal3)
	rep3.Call = &c.CallReport{
		Seq:        3,
		Dir:        c.CallDirIn,
		End:        c.CallEndCancelled,
		EndedAgoMs: 5_000,
		DurationMs: 3_100,
		DialMs:     i64(50),
		RingMs:     i64(150),
	}
	r.report(rep3, c.Routes{Calls: true})

	// 4. Unmatched Link-only call and 5. Unmatched Pixel-only call.
	r.clock = r.clock.Add(time.Minute)
	r.ticks = 400 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirIn,
		EndReason:    string(client.EndNoDevices),
		EndedAt:      r.clock,
		EndedElapsed: r.ticks,
		DurationMs:   50,
	})
	r.clock = r.clock.Add(time.Minute)
	r.ticks = 450 * time.Second
	chal4 := r.poll(200)
	r.ticks += 80 * time.Millisecond
	rep4 := ready(chal4)
	rep4.Call = &c.CallReport{
		Seq:        4,
		Dir:        c.CallDirOut,
		End:        c.CallEndBusy,
		EndedAgoMs: 400,
		DurationMs: 1_500,
	}
	r.report(rep4, c.Routes{Calls: true})

	// Separate private file with owner-only 0600 permissions.
	tPath := timingFilePath(r)
	if !private(tPath, false) {
		t.Fatal("timing.json is missing or not private")
	}
	info, err := os.Lstat(tPath)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("unexpected timing.json mode: %v %v", info.Mode(), err)
	}
	raw, err := os.ReadFile(tPath)
	if err != nil {
		t.Fatal(err)
	}
	rawStr := string(raw)
	for _, forbidden := range []string{
		string(r.claim.Credential),
		string(r.claim.Binding),
		r.Slot.pair.Account,
		r.Slot.pair.Password,
		string(r.target.Pin),
		host,
		r.claim.Name,
		string(chal.Nonce),
		string(chal4.Nonce),
		"+31",
		"call_id",
		"device_id",
		"pixel-",
		"EndedElapsed",
		"ended_elapsed",
		"pixelEndEst",
		"lastEndEst",
		"boot_id",
		"pcm",
	} {
		if forbidden != "" && strings.Contains(rawStr, forbidden) {
			t.Fatalf("forbidden data %q persisted in timing.json: %s", forbidden, rawStr)
		}
	}

	beforeAdmin := r.admin("timing")
	beforeView := r.Timing()
	if beforeView.Validate() != nil {
		t.Fatalf("beforeView invalid: %v", beforeView.Validate())
	}

	// Normal paired restart restores the exact history and readouts.
	r.restart()
	discardTimingLog(r)

	afterAdmin := r.admin("timing")
	afterView := r.Timing()
	if afterView.Validate() != nil {
		t.Fatalf("afterView invalid: %v", afterView.Validate())
	}
	if beforeAdmin != afterAdmin {
		t.Fatalf("timing readout changed across restart:\nbefore: %s\nafter:  %s", beforeAdmin, afterAdmin)
	}
	if !reflect.DeepEqual(beforeView, afterView) {
		t.Fatalf("Timing() view changed across restart:\nbefore: %+v\nafter:  %+v", beforeView, afterView)
	}
}

func TestTimingPersistenceBoundedAt20AcrossRestarts(t *testing.T) {
	r := newRig(t)
	r.pair()
	discardTimingLog(r)

	for i := 1; i <= 25; i++ {
		r.clock = r.clock.Add(time.Second)
		r.ticks = time.Duration(i*10) * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   int64(i * 1_000),
		})
	}

	r.restart()
	discardTimingLog(r)

	out := readTiming(t, r)
	if out.CallsRecorded != timingHistory {
		t.Fatalf("got %d restored calls, want %d", out.CallsRecorded, timingHistory)
	}
	if out.Calls[0].Link.DurationMs != 6_000 || out.Calls[timingHistory-1].Link.DurationMs != 25_000 {
		t.Fatalf("unexpected restored range: first=%d last=%d", out.Calls[0].Link.DurationMs, out.Calls[timingHistory-1].Link.DurationMs)
	}

	// Recording 5 more calls after restart evicts the oldest 5 restored entries.
	for i := 26; i <= 30; i++ {
		r.clock = r.clock.Add(time.Second)
		r.ticks = time.Duration(i*10) * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirOut,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   int64(i * 1_000),
		})
	}

	r.restart()
	out = readTiming(t, r)
	if out.CallsRecorded != timingHistory {
		t.Fatalf("got %d restored calls after second restart, want %d", out.CallsRecorded, timingHistory)
	}
	if out.Calls[0].Link.DurationMs != 11_000 || out.Calls[timingHistory-1].Link.DurationMs != 30_000 {
		t.Fatalf("unexpected second restored range: first=%d last=%d", out.Calls[0].Link.DurationMs, out.Calls[timingHistory-1].Link.DurationMs)
	}
}

func TestTimingNeverMixesOldAndNewBootClocks(t *testing.T) {
	r := newRig(t)
	r.pair()
	discardTimingLog(r)
	r.sip = true
	r.admin("calls on")

	// Pre-restart: one unmatched Link-only inbound call and one unmatched Pixel-only outbound call at t=100s.
	r.ticks = 100 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirIn,
		EndReason:    string(client.EndCompleted),
		EndedAt:      r.clock,
		EndedElapsed: r.ticks,
		DurationMs:   10_000,
	})
	chal := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep := ready(chal)
	rep.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirOut,
		End:        c.CallEndNormal,
		EndedAgoMs: 50,
		DurationMs: 8_000,
	}
	r.report(rep, c.Routes{Calls: true})

	// Restart 1: keep the exact same r.ticks=100s (simulated reboot reaching same uptime).
	r.restart()
	discardTimingLog(r)
	r.ticks = 100 * time.Second

	// A post-restart Pixel inbound report at pixelEndEst=100s must NOT match the restored Link-only call.
	chal2 := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep2 := ready(chal2)
	rep2.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirIn,
		End:        c.CallEndNormal,
		EndedAgoMs: 50,
		DurationMs: 10_000,
	}
	r.report(rep2, c.Routes{Calls: true})

	// A post-restart Link outbound call at EndedElapsed=100s must NOT match the restored Pixel-only call.
	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirOut,
		EndReason:    string(client.EndCompleted),
		EndedAt:      r.clock,
		EndedElapsed: 100 * time.Second,
		DurationMs:   8_000,
	})

	// A post-restart Pixel outbound report with same seq=1/dir/end/dur at t=100s must NOT be
	// deduplicated against the pre-restart boot clock's lastEndEst.
	chal3 := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep3 := ready(chal3)
	rep3.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirOut,
		End:        c.CallEndNormal,
		EndedAgoMs: 150,
		DurationMs: 8_000,
	}
	// Note: rep3 has dir=out and dur=8000 at pixelEndEst~100.1s, so it WILL match the new
	// post-restart live Link outbound call recorded just above (also at 100s), proving live
	// post-restart calls still correlate while pre-restart restored entries never do!
	r.report(rep3, c.Routes{Calls: true})

	out := readTiming(t, r)
	if out.CallsRecorded != 4 || out.Matched != 1 {
		t.Fatalf("expected 4 calls (2 restored unmatched, 1 post-restart unmatched, 1 post-restart matched), got recorded=%d matched=%d",
			out.CallsRecorded, out.Matched)
	}
	if out.Calls[0].Matched || out.Calls[1].Matched {
		t.Fatalf("restored pre-restart entries matched post-restart boot clock: %+v %+v", out.Calls[0], out.Calls[1])
	}
	if !out.Calls[3].Matched {
		t.Fatalf("post-restart live calls failed to correlate: %+v", out.Calls[3])
	}

	// Restart 2: fresh boot with clock near zero (t=1s -> pixelEndEst=500ms, within 5s of 0).
	// Restored entries have EndedElapsed=0 and pixelEndEst=0 on load and must STILL never match!
	r.restart()
	discardTimingLog(r)
	r.ticks = time.Second

	chal4 := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep4 := ready(chal4)
	rep4.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirIn,
		End:        c.CallEndNormal,
		EndedAgoMs: 550, // pixelEndEst = 500ms (within 5s of zeroed EndedElapsed=0)
		DurationMs: 10_000,
	}
	r.report(rep4, c.Routes{Calls: true})

	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirOut,
		EndReason:    string(client.EndCompleted),
		EndedAt:      r.clock,
		EndedElapsed: 500 * time.Millisecond, // within 5s of zeroed pixelEndEst=0
		DurationMs:   8_000,
	})

	out = readTiming(t, r)
	if out.CallsRecorded != 6 || out.Matched != 1 {
		t.Fatalf("near-zero boot clock matched restored entries: recorded=%d matched=%d", out.CallsRecorded, out.Matched)
	}
}

func TestTimingPurgeOnUnpairResetAndSIMChange(t *testing.T) {
	t.Run("revoke_and_late_record_after_unpair", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.ticks = 50 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   2_000,
		})
		if _, err := os.Lstat(timingFilePath(r)); err != nil {
			t.Fatalf("expected timing.json after RecordCall: %v", err)
		}

		r.admin("revoke")
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("timing.json survived revoke: %v", err)
		}

		// A late RecordCall racing after unpair must not recreate timing.json on disk.
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks + time.Second,
			DurationMs:   1_000,
		})
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("late RecordCall after unpair recreated timing.json: %v", err)
		}

		r.restart()
		if out := readTiming(t, r); out.CallsRecorded != 0 || out.PixelReporting {
			t.Fatalf("expected empty timing after revoke+restart, got %+v", out)
		}
	})

	t.Run("sim_changed_unpair", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.ticks = 50 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirOut,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   3_000,
		})
		if _, err := os.Lstat(timingFilePath(r)); err != nil {
			t.Fatalf("expected timing.json: %v", err)
		}
		rep := ready(r.poll(200))
		rep.Selection = c.Changed
		r.request(c.ReportPath, r.claim.Credential, wire(rep), 401)
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("timing.json survived SIM change: %v", err)
		}
		r.restart()
		if out := readTiming(t, r); out.CallsRecorded != 0 {
			t.Fatalf("timing survived SIM change+restart: %+v", out)
		}
	})

	t.Run("external_reset_purges_on_unpaired_startup", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.ticks = 50 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   4_000,
		})
		if err := os.Remove(filepath.Join(r.dir.Name(), "pairing.json")); err != nil {
			t.Fatal(err)
		}
		r.restart()
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("leftover timing.json was not purged on unpaired startup: %v", err)
		}
		if out := readTiming(t, r); out.CallsRecorded != 0 {
			t.Fatalf("expected empty timing on unpaired startup, got %+v", out)
		}
	})

	t.Run("legacy_supervised_startup_purges", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.ticks = 50 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   4_000,
		})
		next := r.Slot.pair
		next.Supervised, next.Spent, next.Enabled = true, 3, c.Routes{}
		if err := r.save(next); err != nil {
			t.Fatal(err)
		}
		r.restart()
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("leftover timing.json survived legacy startup: %v", err)
		}
		if out := readTiming(t, r); out.CallsRecorded != 0 {
			t.Fatalf("expected empty timing on legacy startup, got %+v", out)
		}
	})

	t.Run("unpaired_remove_and_new_confirm_purge_stray_file", func(t *testing.T) {
		r := newRig(t)
		stray := `{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","link":{"direction":"in","end_reason":"completed","duration_ms":1000}}]}`
		if err := os.WriteFile(timingFilePath(r), []byte(stray), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, code := r.Remove(); code != "" {
			t.Fatalf("unpaired Remove failed: %s", code)
		}
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("stray timing.json survived unpaired Remove: %v", err)
		}

		// Confirming a new pairing also clears any stray timing.json.
		if err := os.WriteFile(timingFilePath(r), []byte(stray), 0o600); err != nil {
			t.Fatal(err)
		}
		r.pair()
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("stray timing.json survived new pairing confirm: %v", err)
		}
	})
}

func TestTimingRejectsSnapshotFromPreviousPairing(t *testing.T) {
	for _, changeBinding := range []bool{false, true} {
		r := newRig(t)
		r.pair()
		r.RecordCall(LinkCallTiming{Direction: c.CallDirIn, EndedAt: r.clock, EndReason: string(client.EndCompleted)})
		// Simulate an undeletable snapshot left behind across unpair and setup.
		r.timing.store.removeFn = func() error { return os.ErrPermission }
		r.admin("revoke")
		if changeBinding {
			r.claim.Binding = randomToken()
		} else {
			r.claim.Credential = randomToken()
		}
		r.pair()
		if _, err := os.Stat(timingFilePath(r)); err != nil {
			t.Fatal(err)
		}
		r.restart()
		if got := readTiming(t, r); got.CallsRecorded != 0 {
			t.Fatal("restored a previous pairing's history")
		}
	}
}

func wrapTestTiming(t *testing.T, r *rig, data []byte) []byte {
	t.Helper()
	wire, err := r.Slot.pair.wrapTiming(data)
	if err != nil {
		t.Fatal(err)
	}
	return wire
}

func TestTimingDiagnosticFailuresNeverAffectCalls(t *testing.T) {
	tooManyCalls := func() []byte {
		calls := make([]persistedTimingCall, timingHistory+1)
		now := time.Date(2026, 12, 16, 6, 0, 0, 0, time.UTC)
		for i := range calls {
			calls[i] = persistedTimingCall{
				At:        now.Add(time.Duration(i) * time.Second),
				Direction: c.CallDirIn,
				Link:      &LinkCallTiming{Direction: c.CallDirIn, EndReason: "completed", DurationMs: 1_000},
			}
		}
		raw, _ := json.Marshal(persistedTimingFile{Version: timingSchemaVersion, Calls: calls})
		return raw
	}

	cases := []struct {
		name  string
		setup func(t *testing.T, dir, path string)
	}{
		{
			name: "corrupt_json",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte("{corrupt +31612345678"), 0o600)
			},
		},
		{
			name: "world_readable_perms",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[]}`), 0o644)
			},
		},
		{
			name: "symlink",
			setup: func(t *testing.T, dir, path string) {
				target := filepath.Join(dir, "other.json")
				_ = os.WriteFile(target, []byte(`{"version":1,"calls":[]}`), 0o600)
				_ = os.Symlink(target, path)
			},
		},
		{
			name: "directory_instead_of_file",
			setup: func(t *testing.T, _, path string) {
				_ = os.Mkdir(path, 0o700)
			},
		},
		{
			name: "oversized",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, bytes.Repeat([]byte(" "), maxTimingFileBytes+1), 0o600)
			},
		},
		{
			name: "bad_version",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":99,"calls":[]}`), 0o600)
			},
		},
		{
			name: "too_many_calls",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, tooManyCalls(), 0o600)
			},
		},
		{
			name: "invalid_end_reason",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","link":{"direction":"in","end_reason":"+31612345678","duration_ms":1000}}]}`), 0o600)
			},
		},
		{
			name: "negative_duration",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","link":{"direction":"in","end_reason":"completed","duration_ms":-1}}]}`), 0o600)
			},
		},
		{
			name: "invalid_pixel_seq",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","pixel":{"seq":0,"dir":"in","end":"normal","agoMs":10,"durMs":1000,"sleepMs":0}}]}`), 0o600)
			},
		},
		{
			name: "match_delta_without_match",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","match_delta_ms":10,"link":{"direction":"in","end_reason":"completed","duration_ms":1000}}]}`), 0o600)
			},
		},
		{
			name: "uncertainty_without_pixel",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","match_uncertainty_ms":50,"link":{"direction":"in","end_reason":"completed","duration_ms":1000}}]}`), 0o600)
			},
		},
		{
			name: "direction_mismatch",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","link":{"direction":"out","end_reason":"completed","duration_ms":1000}}]}`), 0o600)
			},
		},
		{
			name: "zero_at",
			setup: func(t *testing.T, _, path string) {
				_ = os.WriteFile(path, []byte(`{"version":1,"calls":[{"at":"0001-01-01T00:00:00Z","direction":"in","link":{"direction":"in","end_reason":"completed","duration_ms":1000}}]}`), 0o600)
			},
		},
	}

	for _, tc := range cases {
		t.Run("startup_"+tc.name, func(t *testing.T) {
			r := newRig(t)
			r.pair()
			r.sip = true
			r.admin("calls on")
			tc.setup(t, r.dir.Name(), timingFilePath(r))
			// Exercise the data validators even for correctly tagged snapshots.
			if path := timingFilePath(r); private(path, false) {
				if raw, err := os.ReadFile(path); err == nil && json.Valid(raw) {
					if err := os.WriteFile(path, wrapTestTiming(t, r, raw), 0o600); err != nil {
						t.Fatal(err)
					}
				}
			}

			var logBuf bytes.Buffer
			prevDefault := slog.Default()
			slog.SetDefault(slog.New(slog.NewJSONHandler(&logBuf, nil)))
			defer slog.SetDefault(prevDefault)

			// Startup must succeed and calls route must work normally.
			r.restart()
			r.report(ready(r.poll(200)), c.Routes{Calls: true})
			if !r.Routes().Calls {
				t.Fatal("invalid timing file affected calls route")
			}
			if out := readTiming(t, r); out.CallsRecorded != 0 {
				t.Fatalf("expected empty timing on invalid file, got %+v", out)
			}
			logs := logBuf.String()
			if strings.Contains(logs, "+31612345678") || strings.Contains(logs, r.dir.Name()) {
				t.Fatalf("startup warning leaked file content or path: %s", logs)
			}
		})
	}

	t.Run("runtime_save_and_purge_failures", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		logBuf := captureTimingLog(r)
		r.sip = true
		r.admin("calls on")
		r.report(ready(r.poll(200)), c.Routes{Calls: true})

		r.mu.Lock()
		r.timing.store.saveFn = func([]byte) error { return io.ErrShortWrite }
		r.mu.Unlock()

		// Two consecutive save failures must keep calls healthy and log warning only once.
		for i := range 2 {
			r.ticks += 10 * time.Second
			r.RecordCall(LinkCallTiming{
				Direction:    c.CallDirIn,
				EndReason:    string(client.EndCompleted),
				EndedAt:      r.clock,
				EndedElapsed: r.ticks,
				DurationMs:   int64((i + 1) * 1_000),
			})
		}
		if !r.Routes().Calls || r.Status().State != client.GatewayPaired {
			t.Fatal("timing save failure affected calls route or pairing")
		}
		if out := readTiming(t, r); out.CallsRecorded != 2 {
			t.Fatalf("expected 2 in-memory calls despite save failure, got %d", out.CallsRecorded)
		}
		if n := strings.Count(logBuf.String(), "gateway timing history could not be saved"); n != 1 {
			t.Fatalf("expected 1 save warning, got %d: %s", n, logBuf.String())
		}

		// Recovery: once disk works again, the next call persists all 3 calls cleanly.
		r.mu.Lock()
		r.timing.store.saveFn = nil
		r.mu.Unlock()

		r.ticks += 10 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   3_000,
		})
		r.restart()
		logBuf = captureTimingLog(r)
		if out := readTiming(t, r); out.CallsRecorded != 3 {
			t.Fatalf("expected 3 restored calls after recovery, got %d", out.CallsRecorded)
		}

		// Purge failure never prevents unpairing.
		r.mu.Lock()
		r.timing.store.removeFn = func() error { return io.ErrShortWrite }
		r.mu.Unlock()
		if st, code := r.Remove(); code != "" || st.State != client.GatewayEmpty {
			t.Fatalf("purge failure broke Remove: state=%s code=%q", st.State, code)
		}
		if out := readTiming(t, r); out.CallsRecorded != 0 {
			t.Fatalf("in-memory timing not cleared on Remove: %d", out.CallsRecorded)
		}
		if n := strings.Count(logBuf.String(), "gateway timing history could not be removed"); n != 1 {
			t.Fatalf("expected 1 purge warning, got %d: %s", n, logBuf.String())
		}
	})

	t.Run("refuses_to_persist_non_contract_end_reason", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		logBuf := captureTimingLog(r)
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    "+31612345678",
			EndedAt:      r.clock,
			EndedElapsed: 10 * time.Second,
			DurationMs:   1_000,
		})
		if _, err := os.Lstat(timingFilePath(r)); !os.IsNotExist(err) {
			t.Fatalf("non-contract EndReason should not have been written to disk: %v", err)
		}
		if strings.Contains(logBuf.String(), "+31612345678") {
			t.Fatalf("log leaked invalid EndReason: %s", logBuf.String())
		}
		if out := readTiming(t, r); out.CallsRecorded != 0 {
			t.Fatalf("invalid LinkCallTiming should not be recorded: %+v", out)
		}
		// Subsequent valid call still records and persists cleanly.
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    string(client.EndCompleted),
			EndedAt:      r.clock,
			EndedElapsed: 20 * time.Second,
			DurationMs:   2_000,
		})
		r.restart()
		if out := readTiming(t, r); out.CallsRecorded != 1 {
			t.Fatalf("subsequent valid call did not persist: %+v", out)
		}
	})
}

func TestTimingDiskIONeverBlocksCallPathLocks(t *testing.T) {
	t.Run("record_call_and_watch_report_do_not_hold_slot_mu", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.sip = true
		r.admin("calls on")
		r.report(ready(r.poll(200)), c.Routes{Calls: true})

		started := make(chan struct{})
		release := make(chan struct{})
		var savedBytes atomic.Pointer[[]byte]

		r.mu.Lock()
		r.timing.store.saveFn = func(data []byte) error {
			cp := append([]byte(nil), data...)
			savedBytes.Store(&cp)
			select {
			case <-started:
			default:
				close(started)
			}
			<-release
			return nil
		}
		r.mu.Unlock()

		ref := &QualityRef{pairGeneration: r.pairGeneration}
		done := make(chan struct{})
		go func() {
			defer close(done)
			r.RecordCall(LinkCallTiming{QualityRef: ref,
				Direction:    c.CallDirIn,
				EndReason:    string(client.EndCompleted),
				EndedAt:      r.clock,
				EndedElapsed: 100 * time.Second,
				DurationMs:   5_000,
			})
		}()

		select {
		case <-started:
		case <-time.After(2 * time.Second):
			t.Fatal("saveFn did not start")
		}

		// While disk write is blocked, Slot.mu and routine polls/reports must not block!
		callPathDone := make(chan struct{})
		go func() {
			defer close(callPathDone)
			if !r.Routes().Calls {
				t.Error("calls route closed while saving timing")
			}
			_ = r.Status()
			if got := r.Timing(); len(got.Calls) != 1 {
				t.Errorf("expected 1 call visible while saving, got %d", len(got.Calls))
			}
			if out := readTiming(t, r); out.CallsRecorded != 1 {
				t.Errorf("expected 1 call in admin readout while saving, got %d", out.CallsRecorded)
			}
			// Routine heartbeat poll+report (no CallReport) must not wait on timing ioMu either!
			r.report(ready(r.poll(200)), c.Routes{Calls: true})
		}()

		select {
		case <-callPathDone:
		case <-time.After(2 * time.Second):
			close(release)
			t.Fatal("call path blocked while timing disk I/O was in flight")
		}

		close(release)
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Fatal("RecordCall did not finish after releasing disk I/O")
		}
		if savedBytes.Load() == nil {
			t.Fatal("expected saved bytes")
		}

		// Repeat for watchCallReport (Pixel report carrying Call).
		started2 := make(chan struct{})
		release2 := make(chan struct{})
		r.mu.Lock()
		r.timing.store.saveFn = func(data []byte) error {
			select {
			case <-started2:
			default:
				close(started2)
			}
			<-release2
			return nil
		}
		r.mu.Unlock()

		r.ticks = 102 * time.Second
		chal := r.poll(200)
		r.ticks += 100 * time.Millisecond
		rep := ready(chal)
		rep.Call = &c.CallReport{
			Seq:        1,
			Dir:        c.CallDirIn,
			End:        c.CallEndNormal,
			EndedAgoMs: 2_050,
			DurationMs: 5_000,
		}
		reportDone := make(chan struct{})
		go func() {
			defer close(reportDone)
			r.report(rep, c.Routes{Calls: true})
		}()

		select {
		case <-started2:
		case <-time.After(2 * time.Second):
			t.Fatal("watchCallReport saveFn did not start")
		}

		routesDone := make(chan bool, 1)
		go func() { routesDone <- r.Routes().Calls }()
		select {
		case ok := <-routesDone:
			if !ok {
				t.Fatal("calls route closed during Pixel timing save")
			}
		case <-time.After(2 * time.Second):
			close(release2)
			t.Fatal("Routes() blocked during Pixel timing save")
		}
		close(release2)
		<-reportDone

		// Repeat for RecordHandset.
		started3 := make(chan struct{})
		release3 := make(chan struct{})
		r.mu.Lock()
		r.timing.store.saveFn = func(data []byte) error {
			select {
			case <-started3:
			default:
				close(started3)
			}
			<-release3
			return nil
		}
		r.mu.Unlock()

		q := handsetFixture(t)
		updateDone := make(chan struct{})
		go func() {
			defer close(updateDone)
			r.RecordHandset(ref, client.PlatformIOS, q)
		}()

		select {
		case <-started3:
		case <-time.After(2 * time.Second):
			t.Fatal("RecordHandset saveFn did not start")
		}

		updateRoutesDone := make(chan bool, 1)
		go func() { updateRoutesDone <- r.Routes().Calls }()
		select {
		case ok := <-updateRoutesDone:
			if !ok {
				t.Fatal("calls route closed during RecordHandset save")
			}
		case <-time.After(2 * time.Second):
			close(release3)
			t.Fatal("Routes() blocked during RecordHandset save")
		}
		close(release3)
		<-updateDone
		if ref.report == nil {
			t.Fatal("expected RecordHandset to succeed")
		}
	})

	t.Run("remove_during_inflight_save_leaves_file_purged", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)

		started := make(chan struct{})
		release := make(chan struct{})
		dirPath := r.dir.Name()
		tPath := timingFilePath(r)

		r.mu.Lock()
		r.timing.store.saveFn = func(data []byte) error {
			close(started)
			<-release
			return persistTimingBytes(dirPath, tPath, data)
		}
		r.mu.Unlock()

		saveDone := make(chan struct{})
		go func() {
			defer close(saveDone)
			r.RecordCall(LinkCallTiming{
				Direction:    c.CallDirIn,
				EndReason:    string(client.EndCompleted),
				EndedAt:      r.clock,
				EndedElapsed: 100 * time.Second,
				DurationMs:   5_000,
			})
		}()

		<-started

		removeDone := make(chan client.ErrorCode, 1)
		go func() {
			_, code := r.Remove()
			removeDone <- code
		}()

		// Wait until Remove has cleared pairing under Slot.mu (proving it didn't block on Slot.mu).
		deadline := time.Now().Add(2 * time.Second)
		for r.Status().State != client.GatewayEmpty {
			if time.Now().After(deadline) {
				close(release)
				t.Fatal("Remove blocked before updating pairing state")
			}
			time.Sleep(time.Millisecond)
		}

		// Now unblock the older save; Remove must drain the newer purge after it!
		close(release)
		<-saveDone
		if code := <-removeDone; code != "" {
			t.Fatalf("Remove failed: %s", code)
		}
		if _, err := os.Lstat(tPath); !os.IsNotExist(err) {
			t.Fatalf("older in-flight save resurrected timing.json after Remove: %v", err)
		}
	})

	t.Run("concurrent_access_race_free", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.sip = true
		r.admin("calls on")

		q := handsetFixture(t)
		var wg sync.WaitGroup
		for g := range 4 {
			wg.Add(1)
			go func(id int) {
				defer wg.Done()
				for i := range 15 {
					elapsed := time.Duration((id*100+i+1)*10) * time.Second
					ref := &QualityRef{pairGeneration: r.pairGeneration}
					r.RecordCall(LinkCallTiming{QualityRef: ref,
						Direction:    c.CallDirIn,
						EndReason:    string(client.EndCompleted),
						EndedAt:      r.clock,
						EndedElapsed: elapsed,
						DurationMs:   int64(1_000 + i),
					})
					r.RecordHandset(ref, client.PlatformAndroid, q)
					_ = r.Routes()
					_ = r.Status()
					_ = r.Timing()
					_, _ = r.Admin("timing")
				}
			}(g)
		}
		wg.Wait()

		r.restart()
		out := readTiming(t, r)
		if out.CallsRecorded != timingHistory {
			t.Fatalf("expected %d persisted calls after concurrent stress, got %d", timingHistory, out.CallsRecorded)
		}
	})
}

func TestTimingExtensionForwardCompatAndLateUpdate(t *testing.T) {
	t.Run("unknown_future_fields_ignored_on_load", func(t *testing.T) {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)

		// Simulate a timing.json written by a newer binary that added extra media
		// and technical termination reason fields on LinkCallTiming.
		futureJSON := `{"version":1,"pixel_reporting":true,"calls":[{"at":"2026-12-16T06:00:00Z","direction":"in","link":{"direction":"in","end_reason":"completed","duration_ms":12345,"ari_ring_ms":90,"tech_end_reason":"sip_bye_remote","future_stats":{"platform":"ios","audio_gap_ms":42}}}]}`
		if err := os.WriteFile(timingFilePath(r), wrapTestTiming(t, r, []byte(futureJSON)), 0o600); err != nil {
			t.Fatal(err)
		}

		r.restart()
		out := readTiming(t, r)
		if out.CallsRecorded != 1 || !out.PixelReporting || out.Calls[0].Link == nil ||
			out.Calls[0].Link.DurationMs != 12345 || *out.Calls[0].Link.ARIRingMs != 90 {
			t.Fatalf("unexpected readout from future schema: %+v", out)
		}
	})

	for _, before := range []bool{true, false} {
		r := newRig(t)
		r.pair()
		discardTimingLog(r)
		r.sip = true
		r.admin("calls on")
		r.ticks = 100 * time.Second
		ref := &QualityRef{pairGeneration: r.pairGeneration}
		r.RecordCall(LinkCallTiming{QualityRef: ref, Direction: c.CallDirIn, EndReason: string(client.EndCompleted),
			Termination: "normal", EndedAt: r.clock, EndedElapsed: r.ticks, DurationMs: 15_000, ARIRingMs: i64(75), PushFirstMs: i64(320), AnswerToBridgeMs: i64(220)})
		q := handsetFixture(t)
		q.End = "network"
		send := func() { r.RecordHandset(ref, client.PlatformIOS, q) }
		if before {
			send()
		}
		r.ticks = 102 * time.Second
		chal := r.poll(200)
		r.ticks += 100 * time.Millisecond
		rep := ready(chal)
		rep.Call = &c.CallReport{Seq: 1, Dir: c.CallDirIn, End: c.CallEndNormal, EndedAgoMs: 2050, DurationMs: 15100, DialMs: i64(40), RingMs: i64(195), TwoWayMs: i64(280)}
		r.report(rep, c.Routes{Calls: true})
		if !before {
			send()
		}
		*q.RxLossPct = 99
		if *r.timing.entries[0].link.Handset.Quality.RxLossPct != 3 {
			t.Fatal("mutated submitted quality")
		}
		var writes int
		r.timing.store.saveFn = func([]byte) error { writes++; return nil }
		send()
		q.End = "private"
		r.RecordHandset(&QualityRef{pairGeneration: r.pairGeneration}, client.PlatformIOS, q)
		if writes != 0 {
			t.Fatal("duplicate or invalid update wrote disk")
		}
		r.restart()
		discardTimingLog(r)
		out := readTiming(t, r)
		if out.CallsRecorded != 1 || out.Matched != 1 || out.Calls[0].Link == nil ||
			*out.Calls[0].Link.PushFirstMs != 320 || *out.Calls[0].Link.AnswerToBridgeMs != 220 ||
			out.Calls[0].Combined == nil || *out.Calls[0].Combined.EstimatedAnswerToTwoWayMs != 500 {
			t.Fatal("late updates or Pixel match lost across restart")
		}
		restored := r.timing.entries[0]
		if restored.termination() != "network" || restored.link.QualityRef != nil || restored.link.Handset == nil || *restored.link.Handset.Quality.RxLossPct != 3 {
			t.Fatal("lost handset details or restored a live reference")
		}
		r.timing.store.saveFn = func([]byte) error { writes++; return nil }
		r.RecordHandset(&QualityRef{pairGeneration: r.pairGeneration}, client.PlatformAndroid, handsetFixture(t))
		if writes != 0 || restored.link.Handset.Platform != client.PlatformIOS {
			t.Fatal("late report matched a prior run")
		}
	}
}

func TestTimingRejectsInvalidDiagnosticFields(t *testing.T) {
	r := newRig(t)
	r.pair()
	q := handsetFixture(t)
	r.RecordCall(LinkCallTiming{Direction: c.CallDirIn, EndReason: string(client.EndCompleted), EndedAt: r.clock,
		Handset: &HandsetQuality{Platform: client.PlatformIOS, Quality: q}, Termination: "normal"})
	data, err := os.ReadFile(timingFilePath(r))
	if err != nil {
		t.Fatal(err)
	}
	altered := bytes.Replace(data, []byte(`"platform":"ios"`), []byte(`"platform":"android"`), 1)
	if _, _, err := r.Slot.pair.readTiming(altered); err == nil {
		t.Fatal("accepted a modified snapshot")
	}
	var envelope timingEnvelope
	if err := json.Unmarshal(data, &envelope); err != nil {
		t.Fatal(err)
	}
	data = envelope.Snapshot
	for _, field := range []string{`"platform":"ios"`, `"end":"normal"`, `"codec":"opus"`, `"termination":"normal"`, `"late_packets":2`} {
		bad := bytes.Replace(data, []byte(field), []byte(strings.Split(field, ":")[0]+`:"private"`), 1)
		if _, _, err := decodeTimingSnapshot(bad); err == nil {
			t.Fatalf("accepted invalid %s", field)
		}
	}
}

func TestSlowTimingDriveDoesNotDelaySignalling(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.sip = true
	r.admin("calls on")
	discardTimingLog(r)
	started, release := make(chan struct{}), make(chan struct{})
	var saved []byte
	var writes int
	r.timing.store.saveFn = func(data []byte) error {
		writes++
		if writes == 1 {
			close(started)
			<-release
		}
		saved = data
		return nil
	}
	stop := r.startTimingWriter()
	defer func() {
		close(release)
		stop()
		entries, _, err := r.Slot.pair.readTiming(saved)
		if err != nil || writes != 2 || len(entries) != 1 || entries[0].pixel == nil || entries[0].link == nil || entries[0].link.Handset == nil {
			t.Errorf("final snapshot missing on shutdown, %d writes", writes)
		}
	}()
	ref := &QualityRef{pairGeneration: r.pairGeneration}
	q := handsetFixture(t)
	done := make(chan struct{})
	go func() {
		r.RecordCall(LinkCallTiming{Direction: c.CallDirIn, EndedAt: r.clock, EndReason: string(client.EndCompleted), QualityRef: ref})
		<-started
		r.RecordHandset(ref, client.PlatformIOS, q)
		report := ready(r.poll(200))
		report.Call = &c.CallReport{Seq: 1, Dir: c.CallDirIn, End: c.CallEndNormal}
		r.report(report, c.Routes{Calls: true})
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Error("diagnostic disk write blocked a call or report")
	}
}
