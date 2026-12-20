package gateway

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"strings"
	"testing"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

type timingDirectionsJSON struct {
	ToLink  int64 `json:"to_link"`
	ToPhone int64 `json:"to_phone"`
}

type timingFlowJSON struct {
	ToLinkUnderruns   int64  `json:"to_link_underruns"`
	ToPhoneUnderruns  int64  `json:"to_phone_underruns"`
	ToLinkDrops       int64  `json:"to_link_drops"`
	ToPhoneDrops      int64  `json:"to_phone_drops"`
	ToLinkMaxDepth    int64  `json:"to_link_max_depth_frames"`
	ToPhoneMaxDepth   int64  `json:"to_phone_max_depth_frames"`
	ToLinkFirstGapMs  *int64 `json:"to_link_first_gap_ms"`
	ToPhoneFirstGapMs *int64 `json:"to_phone_first_gap_ms"`
	PeerLoss          int64  `json:"peer_loss"`
	GainCuts          int64  `json:"gain_cuts"`
	GainPeak          int64  `json:"gain_peak"`
	PumpMaxMs         int64  `json:"pump_max_ms"`
}

type timingReadoutJSON struct {
	CallsRecorded  int    `json:"calls_recorded"`
	Matched        int    `json:"matched"`
	PixelReporting bool   `json:"pixel_reporting"`
	ClockBasis     string `json:"clock_basis"`
	Summary        struct {
		Inbound                    int    `json:"inbound"`
		Outbound                   int    `json:"outbound"`
		MaxPixelRingMs             *int64 `json:"max_pixel_ring_ms"`
		MaxLinkRingMs              *int64 `json:"max_link_ari_ring_ms"`
		MaxPushFirstMs             *int64 `json:"max_push_first_ms"`
		MaxPixelTwoWayMs           *int64 `json:"max_pixel_two_way_ms"`
		MaxEstimatedAnswerTwoWayMs *int64 `json:"max_estimated_answer_to_two_way_ms"`
		MaxJitterMs                *int64 `json:"max_jitter_ms"`
		MaxGapMs                   *int64 `json:"max_gap_ms"`
		GapsOver40                 struct {
			TapDown  int64 `json:"tap_down"`
			TapUp    int64 `json:"tap_up"`
			TapWrite int64 `json:"tap_write"`
			Bridge   int64 `json:"bridge"`
		} `json:"gaps_over_40ms"`
		Underruns *timingDirectionsJSON `json:"underruns"`
		Drops     *timingDirectionsJSON `json:"drops"`
	} `json:"summary"`
	Calls []struct {
		At                 time.Time `json:"at"`
		Direction          c.CallDir `json:"direction"`
		Matched            bool      `json:"matched"`
		MatchDeltaMs       *int64    `json:"match_delta_ms"`
		MatchUncertaintyMs *int64    `json:"match_uncertainty_ms"`
		Link               *struct {
			End              string `json:"end"`
			DurationMs       int64  `json:"duration_ms"`
			ARIRingMs        *int64 `json:"ari_ring_ms"`
			PushFirstMs      *int64 `json:"push_first_ms"`
			AnswerToBridgeMs *int64 `json:"answer_to_bridge_ms"`
		} `json:"link"`
		Pixel *struct {
			Seq         int64     `json:"seq"`
			End         c.CallEnd `json:"end"`
			EndedAgoMs  int64     `json:"ended_ago_ms"`
			DurationMs  int64     `json:"duration_ms"`
			RingMs      *int64    `json:"ring_ms"`
			RingSleepMs *int64    `json:"ring_asleep_ms"`
			TwoWayMs    *int64    `json:"two_way_ms"`
			Audio       *struct {
				TapDownMaxMs  int64 `json:"tap_down_max_ms"`
				TapDownOver40 int64 `json:"tap_down_over_40ms"`
				TapUpOver40   int64 `json:"tap_up_over_40ms"`
				BridgeMaxMs   int64 `json:"bridge_max_ms"`
				BridgeOver40  int64 `json:"bridge_over_40ms"`
				RTPJitterMs   int64 `json:"rtp_jitter_ms"`
				FIFOUnderruns int64 `json:"fifo_underruns"`
			} `json:"audio"`
			Flow *timingFlowJSON `json:"flow"`
		} `json:"pixel"`
		Combined *struct {
			PixelSIPRingRTTMs         *int64 `json:"pixel_sip_ring_rtt_ms"`
			SIPRingTransitMs          *int64 `json:"sip_ring_transit_ms"`
			SIPOutboundTransitMs      *int64 `json:"sip_outbound_transit_ms"`
			EstimatedCellToPushMs     *int64 `json:"estimated_cell_to_push_ms"`
			EstimatedAnswerToTwoWayMs *int64 `json:"estimated_answer_to_two_way_ms"`
			ClockNote                 string `json:"clock_note"`
		} `json:"combined"`
	} `json:"calls"`
}

func i64(v int64) *int64 { return &v }

func readTiming(t *testing.T, r *rig) timingReadoutJSON {
	t.Helper()
	raw := r.admin("timing")
	var out timingReadoutJSON
	if err := json.Unmarshal([]byte(raw), &out); err != nil {
		t.Fatalf("decode timing JSON: %v\n%s", err, raw)
	}
	return out
}

// Inbound and outbound calls correlate cleanly across Link and Pixel using
// RTT-bracketed monotonic clocks even when wall clocks jump or differ by hours,
// Pixel sleeps before reporting, or reports arrive before Link finishes teardown.
func TestTimingCrossHostClockCorrelationAndArrivalOrders(t *testing.T) {
	r := newRig(t)
	var logBuf bytes.Buffer
	r.mu.Lock()
	r.timing.log = slog.New(slog.NewJSONHandler(&logBuf, nil))
	r.mu.Unlock()
	r.pair()
	r.sip = true
	r.admin("calls on")

	// 1. Link-first inbound call ends at monotonic t=100s.
	r.ticks = 100 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:        c.CallDirIn,
		EndReason:        "completed",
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

	// Simulate Link wall clock jumping +3 hours and Pixel sleeping 45 seconds before polling,
	// with a high 600 ms poll/report RTT (uncertainty ±300 ms).
	r.clock = r.clock.Add(3 * time.Hour)
	r.ticks = 145 * time.Second
	chal := r.poll(200)
	r.ticks += 600 * time.Millisecond // reportRecv = 145.6s, midpoint = 145.3s
	rep := ready(chal)
	rep.Clock = &c.Clock{ElapsedMs: 500_000, AwakeMs: 455_000, OffWifiMs: 0}
	rep.Call = &c.CallReport{
		Seq:         1,
		Dir:         c.CallDirIn,
		End:         c.CallEndNormal,
		EndedAgoMs:  45_100, // midpoint(145.3s) - 45.1s = 100.2s -> delta = +200ms vs Link 100.0s
		DurationMs:  25_000,
		AsleepMs:    350,
		DialMs:      i64(40),
		RingMs:      i64(200), // Pixel SIP ring RTT = 160ms; Link ARI ring = 80ms -> transit = 80ms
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
	}
	r.report(rep, c.Routes{Calls: true})

	// Diagnostic call reports must never affect call eligibility.
	if got := r.Routes(); !got.Calls {
		t.Fatal("audio gaps closed calls route")
	}

	// 2. Pixel-first outbound call: Pixel reports 250 ms BEFORE Link finishes teardown!
	r.ticks = 200 * time.Second
	chal2 := r.poll(200)
	r.ticks += 200 * time.Millisecond // midpoint = 200.1s, uncertainty = 100ms
	rep2 := ready(chal2)
	rep2.Clock = &c.Clock{ElapsedMs: 554_600, AwakeMs: 509_600, OffWifiMs: 0}
	rep2.Call = &c.CallReport{
		Seq:        2,
		Dir:        c.CallDirOut,
		End:        c.CallEndNormal,
		EndedAgoMs: 100, // pixelEndEst = 200.0s
		DurationMs: 12_000,
		AsleepMs:   0,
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
		EndReason:        "completed",
		EndedAt:          r.clock,
		EndedElapsed:     r.ticks,
		DurationMs:       12_400,
		JoinMs:           i64(200),
		OriginateMs:      i64(250),
		TrunkAnswerMs:    i64(2_370), // TrunkAnswer - Originate = 2120; minus pixel.AnswerMs(2000) = 120ms transit
		BridgedMs:        i64(2_420),
		AnswerToBridgeMs: i64(50),
	})

	out := readTiming(t, r)
	if out.CallsRecorded != 2 || out.Matched != 2 || !out.PixelReporting || out.ClockBasis != "local_monotonic_each_host" {
		t.Fatalf("unexpected header: %+v", out)
	}
	if out.Summary.Inbound != 1 || out.Summary.Outbound != 1 {
		t.Fatalf("unexpected direction summary: %+v", out.Summary)
	}
	if *out.Summary.MaxPixelRingMs != 200 || *out.Summary.MaxLinkRingMs != 80 || *out.Summary.MaxPushFirstMs != 410 {
		t.Fatalf("unexpected ring summary: %+v", out.Summary)
	}
	if *out.Summary.MaxPixelTwoWayMs != 310 || *out.Summary.MaxEstimatedAnswerTwoWayMs != 640 {
		t.Fatalf("expected MaxPixelTwoWayMs=310 MaxEstimatedAnswerTwoWayMs=640, got pixel=%v est=%v",
			out.Summary.MaxPixelTwoWayMs, out.Summary.MaxEstimatedAnswerTwoWayMs)
	}
	if *out.Summary.MaxGapMs != 74 || *out.Summary.MaxJitterMs != 27 {
		t.Fatalf("unexpected max gap/jitter: gap=%v jit=%v", out.Summary.MaxGapMs, out.Summary.MaxJitterMs)
	}
	if out.Summary.GapsOver40.TapDown != 3 || out.Summary.GapsOver40.TapUp != 1 || out.Summary.GapsOver40.TapWrite != 2 || out.Summary.GapsOver40.Bridge != 2 {
		t.Fatalf("unexpected >40ms summary: %+v", out.Summary.GapsOver40)
	}

	c0 := out.Calls[0]
	if !c0.Matched || *c0.MatchDeltaMs != 200 || *c0.MatchUncertaintyMs != 300 {
		t.Fatalf("unexpected inbound match: %+v", c0)
	}
	if c0.Combined == nil || *c0.Combined.PixelSIPRingRTTMs != 160 || *c0.Combined.SIPRingTransitMs != 80 ||
		*c0.Combined.EstimatedCellToPushMs != 490 || *c0.Combined.EstimatedAnswerToTwoWayMs != 640 || c0.Combined.ClockNote != "" {
		t.Fatalf("unexpected inbound combined: %+v", c0.Combined)
	}

	c1 := out.Calls[1]
	if !c1.Matched || *c1.MatchDeltaMs != -250 || *c1.MatchUncertaintyMs != 100 {
		t.Fatalf("unexpected outbound match: %+v", c1)
	}
	if c1.Combined == nil || *c1.Combined.SIPOutboundTransitMs != 120 || *c1.Combined.EstimatedAnswerToTwoWayMs != 190 || c1.Combined.ClockNote != "" {
		t.Fatalf("unexpected outbound combined: %+v", c1.Combined)
	}

	// Privacy check: logs contain only fixed words and numeric counters.
	logs := logBuf.String()
	if !strings.Contains(logs, `"msg":"gateway call timing"`) || !strings.Contains(logs, `"msg":"gateway pixel call timing"`) {
		t.Fatalf("missing timing logs: %s", logs)
	}
	for _, forbidden := range []string{"+31", "call_id", "device_id", "pixel-", "token"} {
		if strings.Contains(logs, forbidden) {
			t.Fatalf("forbidden string %q in logs: %s", forbidden, logs)
		}
	}
}

// Negative RTT inversions never emit bogus negative durations; retried reports
// are deduplicated while a Pixel restart with seq=1 is accepted; unpairing clears history.
func TestTimingInversionDedupRestartAndRevokeReset(t *testing.T) {
	r := newRig(t)
	r.mu.Lock()
	r.timing.log = slog.New(slog.NewTextHandler(io.Discard, nil))
	r.mu.Unlock()
	r.pair()
	r.sip = true
	r.admin("calls on")

	// 1. Clock-rate / ordering inversion: Link ARIRingMs (250) > Pixel SIP ring RTT (100).
	r.ticks = 50 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:    c.CallDirIn,
		EndReason:    "cancelled",
		EndedAt:      r.clock,
		EndedElapsed: r.ticks,
		DurationMs:   3_000,
		ARIRingMs:    i64(250),
		PushFirstMs:  i64(400),
	})
	r.ticks = 55 * time.Second
	chal := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep := ready(chal)
	rep.Clock = &c.Clock{ElapsedMs: 100_000, AwakeMs: 100_000, OffWifiMs: 0}
	rep.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirIn,
		End:        c.CallEndCancelled,
		EndedAgoMs: 5_000,
		DurationMs: 3_100,
		AsleepMs:   0,
		DialMs:     i64(50),
		RingMs:     i64(150), // RTT = 100 < Link ARIRingMs 250 -> negative transit!
	}
	r.report(rep, c.Routes{Calls: true})

	out := readTiming(t, r)
	if out.CallsRecorded != 1 || out.Matched != 1 {
		t.Fatalf("expected 1 matched call, got %+v", out)
	}
	comb := out.Calls[0].Combined
	if comb == nil || comb.SIPRingTransitMs != nil || comb.EstimatedCellToPushMs != nil || comb.ClockNote != "sip_ring_rtt_negative" {
		t.Fatalf("expected nil SIPRingTransitMs & nil EstimatedCellToPushMs + clock_note, got %+v", comb)
	}

	// 2. Retried report (lost HTTP 200): same seq=1, agoMs increased by 10s -> deduplicated!
	r.ticks += 10 * time.Second
	chalRetry := r.poll(200)
	r.ticks += 100 * time.Millisecond
	repRetry := ready(chalRetry)
	repRetry.Clock = &c.Clock{ElapsedMs: 110_100, AwakeMs: 110_100, OffWifiMs: 0}
	retryCall := *rep.Call
	retryCall.EndedAgoMs = 15_100
	repRetry.Call = &retryCall
	r.report(repRetry, c.Routes{Calls: true})

	out = readTiming(t, r)
	if out.CallsRecorded != 1 {
		t.Fatalf("retried call report was not deduplicated: %d calls", out.CallsRecorded)
	}

	// 3. Pixel restarts (Clock.ElapsedMs rolls back to 5_000) and reports a new call with seq=1.
	r.ticks += 20 * time.Second
	chalRestart := r.poll(200)
	r.ticks += 100 * time.Millisecond
	repRestart := ready(chalRestart)
	repRestart.Clock = &c.Clock{ElapsedMs: 5_000, AwakeMs: 5_000, OffWifiMs: 0}
	repRestart.Call = &c.CallReport{
		Seq:        1,
		Dir:        c.CallDirIn,
		End:        c.CallEndBusy,
		EndedAgoMs: 1_000,
		DurationMs: 500,
		AsleepMs:   0,
	}
	r.report(repRestart, c.Routes{Calls: true})

	out = readTiming(t, r)
	if out.CallsRecorded != 2 || out.Matched != 1 {
		t.Fatalf("expected restarted Pixel seq=1 to record as unmatched 2nd call, got %+v", out)
	}
	if out.Calls[1].Matched {
		t.Fatal("expected unmatched Pixel-only call")
	}

	// 4. Outbound negative RTT inversion emits nil transit + clock_note (never negative).
	r.ticks += 20 * time.Second
	r.RecordCall(LinkCallTiming{
		Direction:     c.CallDirOut,
		EndReason:     "completed",
		EndedAt:       r.clock,
		EndedElapsed:  r.ticks,
		DurationMs:    4_000,
		OriginateMs:   i64(200),
		TrunkAnswerMs: i64(1_000), // 800 ms Link dial-to-answer < 950 ms Pixel AnswerMs
	})
	r.ticks += 2 * time.Second
	chalOut := r.poll(200)
	r.ticks += 100 * time.Millisecond
	repOut := ready(chalOut)
	repOut.Clock = &c.Clock{ElapsedMs: 27_100, AwakeMs: 27_100, OffWifiMs: 0}
	repOut.Call = &c.CallReport{
		Seq:        2,
		Dir:        c.CallDirOut,
		End:        c.CallEndNormal,
		EndedAgoMs: 2_000,
		DurationMs: 4_000,
		AsleepMs:   0,
		AnswerMs:   i64(950),
	}
	r.report(repOut, c.Routes{Calls: true})
	out = readTiming(t, r)
	if out.CallsRecorded != 3 || out.Calls[2].Combined == nil ||
		out.Calls[2].Combined.SIPOutboundTransitMs != nil ||
		out.Calls[2].Combined.ClockNote != "sip_outbound_rtt_negative" {
		t.Fatalf("expected outbound negative RTT guard, got %+v", out.Calls[2].Combined)
	}

	// 5. History is strictly bounded at timingHistory (20 entries).
	for i := 0; i < 25; i++ {
		r.ticks += 10 * time.Second
		r.RecordCall(LinkCallTiming{
			Direction:    c.CallDirIn,
			EndReason:    "completed",
			EndedAt:      r.clock,
			EndedElapsed: r.ticks,
			DurationMs:   1_000,
		})
	}
	out = readTiming(t, r)
	if out.CallsRecorded != timingHistory {
		t.Fatalf("expected history bounded at %d, got %d", timingHistory, out.CallsRecorded)
	}

	// 6. Revoking the pairing clears all in-memory timing history.
	r.admin("revoke")
	out = readTiming(t, r)
	if out.CallsRecorded != 0 || out.Matched != 0 || out.PixelReporting || len(out.Calls) != 0 {
		t.Fatalf("expected timing history cleared on revoke, got %+v", out)
	}
}

// A Pixel that sends flow counters gets them in the readout per call and
// summed per direction; a call from an older Pixel, without them, shows none
// and adds nothing. A first gap of 0 means none and is left out.
func TestTimingFlowCounters(t *testing.T) {
	r := newRig(t)
	var logBuf bytes.Buffer
	r.mu.Lock()
	r.timing.log = slog.New(slog.NewJSONHandler(&logBuf, nil))
	r.mu.Unlock()
	r.pair()
	r.sip = true
	r.admin("calls on")

	r.ticks = 30 * time.Second
	chal := r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep := ready(chal)
	rep.Call = &c.CallReport{
		Seq: 1, Dir: c.CallDirIn, End: c.CallEndNormal, EndedAgoMs: 1_000, DurationMs: 20_000, TwoWayMs: i64(300),
		Audio: &c.CallAudioReport{BridgeMaxMs: 21, RTPJitterMs: 3},
		Flow: &c.CallFlowReport{ToLinkUnder: 4, ToPhoneUnder: 1, ToLinkDrop: 2, ToPhoneDrop: 0, ToLinkMaxDepth: 5,
			ToPhoneMaxDepth: 7, ToLinkFirstGapMs: 9_500, ToPhoneFirstGapMs: 0, PeerLoss: 3, GainCuts: 6, GainPeak: 180, PumpMaxMs: 24},
	}
	r.report(rep, c.Routes{Calls: true})

	r.ticks += 10 * time.Second
	chal = r.poll(200)
	r.ticks += 100 * time.Millisecond
	old := ready(chal)
	old.Call = &c.CallReport{Seq: 2, Dir: c.CallDirOut, End: c.CallEndNormal, EndedAgoMs: 500, DurationMs: 8_000,
		Audio: &c.CallAudioReport{BridgeMaxMs: 20}}
	r.report(old, c.Routes{Calls: true})

	r.ticks += 10 * time.Second
	chal = r.poll(200)
	r.ticks += 100 * time.Millisecond
	rep3 := ready(chal)
	rep3.Call = &c.CallReport{Seq: 3, Dir: c.CallDirOut, End: c.CallEndNormal, EndedAgoMs: 500, DurationMs: 9_000,
		Flow: &c.CallFlowReport{ToLinkUnder: 1, ToPhoneUnder: 2, ToPhoneDrop: 5, ToPhoneFirstGapMs: 700}}
	r.report(rep3, c.Routes{Calls: true})
	if !r.Routes().Calls {
		t.Fatal("flow counters closed the calls route")
	}

	out := readTiming(t, r)
	if out.CallsRecorded != 3 || len(out.Calls) != 3 {
		t.Fatalf("unexpected calls: %+v", out)
	}
	first, second, third := out.Calls[0].Pixel, out.Calls[1].Pixel, out.Calls[2].Pixel
	if first == nil || first.Flow == nil || second == nil || second.Flow != nil || third == nil || third.Flow == nil {
		t.Fatalf("unexpected pixel flow: %+v %+v %+v", first, second, third)
	}
	if f := first.Flow; f.ToLinkUnderruns != 4 || f.ToPhoneUnderruns != 1 || f.ToLinkDrops != 2 || f.ToPhoneDrops != 0 ||
		f.ToLinkMaxDepth != 5 || f.ToPhoneMaxDepth != 7 || f.ToLinkFirstGapMs == nil || *f.ToLinkFirstGapMs != 9_500 ||
		f.ToPhoneFirstGapMs != nil || f.PeerLoss != 3 || f.GainCuts != 6 || f.GainPeak != 180 || f.PumpMaxMs != 24 {
		t.Fatalf("unexpected first flow: %+v", f)
	}
	if f := third.Flow; f.ToLinkFirstGapMs != nil || f.ToPhoneFirstGapMs == nil || *f.ToPhoneFirstGapMs != 700 {
		t.Fatalf("unexpected third flow: %+v", f)
	}
	if u, d := out.Summary.Underruns, out.Summary.Drops; u == nil || d == nil ||
		*u != (timingDirectionsJSON{ToLink: 5, ToPhone: 3}) || *d != (timingDirectionsJSON{ToLink: 2, ToPhone: 5}) {
		t.Fatalf("unexpected flow totals: underruns=%+v drops=%+v", u, d)
	}
	raw := r.admin("timing")
	if strings.Count(raw, `"flow":`) != 2 {
		t.Fatalf("flow shown for a call without it: %s", raw)
	}
	logs := logBuf.String()
	if !strings.Contains(logs, `"to_link_underruns":4`) || !strings.Contains(logs, `"to_phone_drops":5`) {
		t.Fatalf("flow counters missing from logs: %s", logs)
	}

	// Without any flow report the totals stay out of the readout.
	r.admin("revoke")
	if raw := r.admin("timing"); strings.Contains(raw, "underruns") || strings.Contains(raw, "drops") {
		t.Fatalf("flow totals without flow: %s", raw)
	}
}
