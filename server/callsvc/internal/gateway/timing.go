package gateway

import (
	"encoding/json"
	"log/slog"
	"sync"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Owner timing and audio gap diagnostics for calls through the Pixel
// (gateway/TIMING.md). Bounded to the last 20 calls and persisted atomically
// to a separate private file (timing.json) outside call-path locks, purged on
// unpair/reset, and never evidence: it cannot change route eligibility, call
// state or scheduling, and diagnostic failures never affect calls.
//
// Clock handling: Link records every stage on its own monotonic clock
// (CLOCK_BOOTTIME) and the Pixel records every stage and agoMs on its own
// monotonic clocks (elapsedRealtime and uptimeMillis). Neither host subtracts
// wall clocks from the other. A Pixel CallReport is placed on Link's monotonic
// timeline by subtracting agoMs from the midpoint of the poll/report RTT
// bracket (reportRecv - pollRTT/2 - agoMs, uncertainty ±pollRTT/2). Entries
// restored after a restart never carry or match against monotonic boot clocks.

const (
	timingHistory     = 20
	timingMatchWindow = 5 * time.Second
	timingMaxDurDiff  = 30_000 // ms
)

// LinkCallTiming is one finished call's privacy-safe stage durations measured
// strictly on Link's monotonic clock (CLOCK_BOOTTIME). Never carries call IDs,
// phone numbers, device IDs, channel names or SIP accounts.
//
// Exported JSON-tagged fields are persisted in private timing.json; tag any
// runtime-only field json:"-". When adding new typed fields (e.g. handset
// summaries or fixed technical termination reasons), use omitempty JSON tags
// and update cloneLinkTiming, validLinkTiming and timingReadout.
type LinkCallTiming struct {
	QualityRef   *QualityRef     `json:"-"`
	Handset      *HandsetQuality `json:"handset,omitempty"`
	Termination  string          `json:"termination,omitempty"`
	Direction    c.CallDir       `json:"direction"`         // "in" or "out"
	EndReason    string          `json:"end_reason"`        // fixed contract.EndReason word
	EndedAt      time.Time       `json:"ended_at,omitzero"` // Link's UTC wall clock (whole seconds, display only)
	EndedElapsed time.Duration   `json:"-"`                 // Link's monotonic clock when the call ended (runtime only; never persisted)
	DurationMs   int64           `json:"duration_ms"`       // monotonic total call duration on Link

	// Inbound setup and ring stages (ms from StasisStart on Link's monotonic clock).
	StateMs          *int64 `json:"state_ms,omitempty"`
	PushQueueMs      *int64 `json:"push_queue_ms,omitempty"`
	ARIRingMs        *int64 `json:"ari_ring_ms,omitempty"`
	PushFirstMs      *int64 `json:"push_first_ms,omitempty"`
	PushAllMs        *int64 `json:"push_all_ms,omitempty"`
	AnswerClaimMs    *int64 `json:"answer_claim_ms,omitempty"`
	JoinMs           *int64 `json:"join_ms,omitempty"`
	BridgedMs        *int64 `json:"bridged_ms,omitempty"`
	MediaWaitMs      *int64 `json:"media_wait_ms,omitempty"`
	MediaTimeout     bool   `json:"media_timeout,omitempty"`
	AnswerToJoinMs   *int64 `json:"answer_to_join_ms,omitempty"`
	JoinToBridgeMs   *int64 `json:"join_to_bridge_ms,omitempty"`
	AnswerToBridgeMs *int64 `json:"answer_to_bridge_ms,omitempty"`

	// Outbound setup stages (ms from PlaceCall on Link's monotonic clock).
	OriginateMs   *int64 `json:"originate_ms,omitempty"`
	TrunkAnswerMs *int64 `json:"trunk_answer_ms,omitempty"`

	// Inbound push delivery counts (fixed integers only).
	PushTargets  int `json:"push_targets,omitempty"`
	PushSent     int `json:"push_sent,omitempty"`
	PushFailed   int `json:"push_failed,omitempty"`
	PushAttempts int `json:"push_attempts,omitempty"`
}

type timingEntry struct {
	at               time.Time
	direction        c.CallDir
	link             *LinkCallTiming
	pixel            *c.CallReport
	pixelEndEst      time.Duration
	pixelUncertainty time.Duration
	matchDeltaMs     *int64
	liveClock        bool // true only for entries recorded in the current run; never persisted
}

type timingLog struct {
	entries         []*timingEntry // oldest first, capped at timingHistory
	pixelReporting  bool
	hasLast         bool
	lastSeq         int64
	lastDir         c.CallDir
	lastEnd         c.CallEnd
	lastDur         int64
	lastEndEst      time.Duration
	lastUncertainty time.Duration
	log             *slog.Logger

	// Persistence state. ioMu is never acquired while holding Slot.mu;
	// gen/writtenGen/pending/store/lastPersistErrKind are guarded by Slot.mu.
	wake               chan struct{} // One coalescing writer while the listener serves calls.
	ioMu               sync.Mutex
	store              *timingStore
	gen                uint64
	writtenGen         uint64
	pending            *timingWrite
	lastPersistErrKind uint8
}

func (l *timingLog) logger() *slog.Logger {
	if l.log != nil {
		return l.log
	}
	return slog.Default()
}

func (l *timingLog) reset() {
	l.entries = nil
	l.pixelReporting = false
	l.hasLast = false
	l.lastSeq = 0
	l.lastDir = ""
	l.lastEnd = ""
	l.lastDur = 0
	l.lastEndEst = 0
	l.lastUncertainty = 0
	if l.store != nil {
		l.gen++
		l.pending = &timingWrite{gen: l.gen, purge: true}
	}
}

func (l *timingLog) appendEntry(e *timingEntry) {
	l.entries = append(l.entries, e)
	if len(l.entries) > timingHistory {
		l.entries = l.entries[len(l.entries)-timingHistory:]
	}
}

func absDuration(d time.Duration) time.Duration {
	if d < 0 {
		return -d
	}
	return d
}

func absInt64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}

func cloneInt64Ptr(p *int64) *int64 {
	if p == nil {
		return nil
	}
	v := *p
	return &v
}

func cloneLinkTiming(t LinkCallTiming) *LinkCallTiming {
	cp := t
	cp.Handset = cloneHandset(t.Handset)
	cp.StateMs = cloneInt64Ptr(t.StateMs)
	cp.PushQueueMs = cloneInt64Ptr(t.PushQueueMs)
	cp.ARIRingMs = cloneInt64Ptr(t.ARIRingMs)
	cp.PushFirstMs = cloneInt64Ptr(t.PushFirstMs)
	cp.PushAllMs = cloneInt64Ptr(t.PushAllMs)
	cp.AnswerClaimMs = cloneInt64Ptr(t.AnswerClaimMs)
	cp.JoinMs = cloneInt64Ptr(t.JoinMs)
	cp.BridgedMs = cloneInt64Ptr(t.BridgedMs)
	cp.MediaWaitMs = cloneInt64Ptr(t.MediaWaitMs)
	cp.AnswerToJoinMs = cloneInt64Ptr(t.AnswerToJoinMs)
	cp.JoinToBridgeMs = cloneInt64Ptr(t.JoinToBridgeMs)
	cp.AnswerToBridgeMs = cloneInt64Ptr(t.AnswerToBridgeMs)
	cp.OriginateMs = cloneInt64Ptr(t.OriginateMs)
	cp.TrunkAnswerMs = cloneInt64Ptr(t.TrunkAnswerMs)
	return &cp
}

func cloneCallReport(r c.CallReport) *c.CallReport {
	cp := r
	cp.DialMs = cloneInt64Ptr(r.DialMs)
	cp.RingMs = cloneInt64Ptr(r.RingMs)
	cp.RingSleepMs = cloneInt64Ptr(r.RingSleepMs)
	cp.AnswerMs = cloneInt64Ptr(r.AnswerMs)
	cp.ActiveMs = cloneInt64Ptr(r.ActiveMs)
	cp.MediaMs = cloneInt64Ptr(r.MediaMs)
	cp.TwoWayMs = cloneInt64Ptr(r.TwoWayMs)
	if r.Audio != nil {
		a := *r.Audio
		cp.Audio = &a
	}
	if r.Flow != nil {
		f := *r.Flow
		cp.Flow = &f
	}
	return &cp
}

// RecordCall stores one finished call's Link-side monotonic timing and correlates
// it with any matching Pixel CallReport that arrived slightly earlier.
func (s *Slot) RecordCall(t LinkCallTiming) {
	if !validLinkTiming(&t) {
		return
	}
	s.mu.Lock()
	current := t.QualityRef == nil || t.QualityRef.pairGeneration == s.pairGeneration
	flushTiming := current && s.usable() && s.recordCallLocked(t)
	s.mu.Unlock()
	if flushTiming {
		s.flushTiming()
	}
}

func (s *Slot) recordCallLocked(t LinkCallTiming) bool {
	l := &s.timing
	cp := cloneLinkTiming(t)
	if cp.QualityRef != nil {
		cp.Handset = cloneHandset(cp.QualityRef.report)
	}
	if !cp.EndedAt.IsZero() {
		cp.EndedAt = cp.EndedAt.UTC().Truncate(time.Second)
	}

	var best *timingEntry
	var bestDelta time.Duration
	var bestDurDiff int64
	for _, e := range l.entries {
		if !e.liveClock || cp.Termination == "server_restart" || e.link != nil || e.pixel == nil || e.direction != cp.Direction {
			continue
		}
		delta := absDuration(e.pixelEndEst - cp.EndedElapsed)
		if delta > timingMatchWindow+e.pixelUncertainty {
			continue
		}
		durDiff := absInt64(cp.DurationMs - e.pixel.DurationMs)
		if durDiff > timingMaxDurDiff {
			continue
		}
		if best == nil || delta < bestDelta || (delta == bestDelta && durDiff < bestDurDiff) {
			best, bestDelta, bestDurDiff = e, delta, durDiff
		}
	}

	matched := false
	if best != nil {
		best.link = cp
		if !cp.EndedAt.IsZero() {
			best.at = cp.EndedAt
		}
		d := (best.pixelEndEst - cp.EndedElapsed).Milliseconds()
		best.matchDeltaMs = &d
		matched = true
	} else {
		at := cp.EndedAt
		if at.IsZero() {
			at = s.now().UTC().Truncate(time.Second)
		}
		l.appendEntry(&timingEntry{
			at:        at,
			direction: cp.Direction,
			link:      cp,
			liveClock: true,
		})
	}

	attrs := []any{
		"direction", string(cp.Direction),
		"call_end", cp.EndReason,
		"dur_ms", cp.DurationMs,
		"matched", matched,
	}
	if cp.ARIRingMs != nil {
		attrs = append(attrs, "ari_ring_ms", *cp.ARIRingMs)
	}
	if cp.PushFirstMs != nil {
		attrs = append(attrs, "push_first_ms", *cp.PushFirstMs)
	}
	if cp.PushTargets > 0 {
		attrs = append(attrs, "push_targets", cp.PushTargets, "push_sent", cp.PushSent, "push_failed", cp.PushFailed)
	}
	if cp.AnswerToBridgeMs != nil {
		attrs = append(attrs, "answer_to_bridge_ms", *cp.AnswerToBridgeMs)
	}
	l.logger().Info("gateway call timing", attrs...)
	return s.stageTimingSaveLocked()
}

// watchCallReport consumes a validated CallReport from an accepted Pixel
// report with s.mu held. pollIssued and reportRecv are on Link's monotonic
// clock so wall-clock differences between Pixel and Link never enter matching.
func (s *Slot) watchCallReport(call *c.CallReport, pollIssued, reportRecv time.Duration, newRun bool) {
	if call == nil {
		return
	}
	l := &s.timing
	pollRTT := max(reportRecv-pollIssued, 0)
	rttHalf := pollRTT / 2
	ago := time.Duration(call.EndedAgoMs) * time.Millisecond
	pixelEndEst := reportRecv - rttHalf - ago

	// Deduplicate a retried report (e.g. lost HTTP 200) without dropping a
	// genuine new call after a Pixel process restart where seq starts at 1.
	if !newRun && l.hasLast && call.Seq == l.lastSeq &&
		call.Dir == l.lastDir && call.End == l.lastEnd && call.DurationMs == l.lastDur &&
		absDuration(pixelEndEst-l.lastEndEst) <= 2*time.Second+rttHalf+l.lastUncertainty {
		return
	}

	l.pixelReporting = true
	l.hasLast = true
	l.lastSeq = call.Seq
	l.lastDir = call.Dir
	l.lastEnd = call.End
	l.lastDur = call.DurationMs
	l.lastEndEst = pixelEndEst
	l.lastUncertainty = rttHalf

	cp := cloneCallReport(*call)

	var best *timingEntry
	var bestDelta time.Duration
	var bestDurDiff int64
	for _, e := range l.entries {
		if !e.liveClock || e.pixel != nil || e.link == nil || e.link.Termination == "server_restart" || e.direction != cp.Dir {
			continue
		}
		delta := absDuration(pixelEndEst - e.link.EndedElapsed)
		if delta > timingMatchWindow+rttHalf {
			continue
		}
		durDiff := absInt64(e.link.DurationMs - cp.DurationMs)
		if durDiff > timingMaxDurDiff {
			continue
		}
		if best == nil || delta < bestDelta || (delta == bestDelta && durDiff < bestDurDiff) {
			best, bestDelta, bestDurDiff = e, delta, durDiff
		}
	}

	matched := false
	if best != nil {
		best.pixel = cp
		best.pixelEndEst = pixelEndEst
		best.pixelUncertainty = rttHalf
		d := (pixelEndEst - best.link.EndedElapsed).Milliseconds()
		best.matchDeltaMs = &d
		matched = true
	} else {
		l.appendEntry(&timingEntry{
			at:               s.now().Add(pixelEndEst - reportRecv).UTC().Truncate(time.Second),
			direction:        cp.Dir,
			pixel:            cp,
			pixelEndEst:      pixelEndEst,
			pixelUncertainty: rttHalf,
			liveClock:        true,
		})
	}

	s.stageTimingSaveLocked()

	attrs := []any{
		"direction", string(cp.Dir),
		"call_end", string(cp.End),
		"dur_ms", cp.DurationMs,
		"asleep_ms", cp.AsleepMs,
		"matched", matched,
	}
	if cp.RingMs != nil {
		attrs = append(attrs, "ring_ms", *cp.RingMs)
	}
	if cp.RingSleepMs != nil {
		attrs = append(attrs, "ring_asleep_ms", *cp.RingSleepMs)
	}
	if cp.TwoWayMs != nil {
		attrs = append(attrs, "two_way_ms", *cp.TwoWayMs)
	}
	if a := cp.Audio; a != nil {
		attrs = append(attrs,
			"tap_down_max_ms", a.DownMaxMs,
			"tap_down_over_40ms", a.DownOver40,
			"tap_up_max_ms", a.UpMaxMs,
			"tap_up_over_40ms", a.UpOver40,
			"bridge_max_ms", a.BridgeMaxMs,
			"bridge_over_40ms", a.BridgeOver40,
			"rtp_jitter_ms", a.RTPJitterMs,
		)
	}
	if f := cp.Flow; f != nil {
		attrs = append(attrs,
			"to_link_underruns", f.ToLinkUnder,
			"to_phone_underruns", f.ToPhoneUnder,
			"to_link_drops", f.ToLinkDrop,
			"to_phone_drops", f.ToPhoneDrop,
			"peer_loss", f.PeerLoss,
			"gain_cuts", f.GainCuts,
		)
	}
	l.logger().Info("gateway pixel call timing", attrs...)
}

// timingReadout is `link-callsvc gateway timing`: recent call ring stages,
// time to two-way audio, jitter, gaps over 40 ms and, from a Pixel that sends
// them, each audio direction's underruns and drops as fixed words and numbers.
func (s *Slot) timingReadout() (string, error) {
	l := &s.timing

	type gapsOver40Out struct {
		TapDown  int64 `json:"tap_down"`
		TapUp    int64 `json:"tap_up"`
		TapWrite int64 `json:"tap_write"`
		Bridge   int64 `json:"bridge"`
	}
	// Totals over the calls whose Pixel sent flow counters; absent when none did.
	type directionsOut struct {
		ToLink  int64 `json:"to_link"`
		ToPhone int64 `json:"to_phone"`
	}
	type summaryOut struct {
		Inbound                    int            `json:"inbound"`
		Outbound                   int            `json:"outbound"`
		MaxPixelRingMs             *int64         `json:"max_pixel_ring_ms,omitempty"`
		MaxLinkRingMs              *int64         `json:"max_link_ari_ring_ms,omitempty"`
		MaxPushFirstMs             *int64         `json:"max_push_first_ms,omitempty"`
		MaxPixelTwoWayMs           *int64         `json:"max_pixel_two_way_ms,omitempty"`
		MaxEstimatedAnswerTwoWayMs *int64         `json:"max_estimated_answer_to_two_way_ms,omitempty"`
		MaxJitterMs                *int64         `json:"max_jitter_ms,omitempty"`
		MaxGapMs                   *int64         `json:"max_gap_ms,omitempty"`
		GapsOver40                 gapsOver40Out  `json:"gaps_over_40ms"`
		Underruns                  *directionsOut `json:"underruns,omitempty"`
		Drops                      *directionsOut `json:"drops,omitempty"`
	}
	type linkOut struct {
		End              string `json:"end"`
		DurationMs       int64  `json:"duration_ms"`
		StateMs          *int64 `json:"state_ms,omitempty"`
		PushQueueMs      *int64 `json:"push_queue_ms,omitempty"`
		ARIRingMs        *int64 `json:"ari_ring_ms,omitempty"`
		PushFirstMs      *int64 `json:"push_first_ms,omitempty"`
		PushAllMs        *int64 `json:"push_all_ms,omitempty"`
		PushTargets      int    `json:"push_targets,omitempty"`
		PushSent         int    `json:"push_sent,omitempty"`
		PushFailed       int    `json:"push_failed,omitempty"`
		PushAttempts     int    `json:"push_attempts,omitempty"`
		AnswerClaimMs    *int64 `json:"answer_claim_ms,omitempty"`
		JoinMs           *int64 `json:"join_ms,omitempty"`
		OriginateMs      *int64 `json:"originate_ms,omitempty"`
		TrunkAnswerMs    *int64 `json:"trunk_answer_ms,omitempty"`
		BridgedMs        *int64 `json:"bridged_ms,omitempty"`
		MediaWaitMs      *int64 `json:"media_wait_ms,omitempty"`
		MediaTimeout     bool   `json:"media_timeout,omitempty"`
		AnswerToJoinMs   *int64 `json:"answer_to_join_ms,omitempty"`
		JoinToBridgeMs   *int64 `json:"join_to_bridge_ms,omitempty"`
		AnswerToBridgeMs *int64 `json:"answer_to_bridge_ms,omitempty"`
	}
	type pixelAudioOut struct {
		TapDownMaxMs    int64 `json:"tap_down_max_ms"`
		TapDownOver40   int64 `json:"tap_down_over_40ms"`
		TapDownJitterMs int64 `json:"tap_down_jitter_ms"`
		TapUpMaxMs      int64 `json:"tap_up_max_ms"`
		TapUpOver40     int64 `json:"tap_up_over_40ms"`
		TapUpJitterMs   int64 `json:"tap_up_jitter_ms"`
		TapWriteMaxMs   int64 `json:"tap_write_max_ms"`
		TapWriteOver40  int64 `json:"tap_write_over_40ms"`
		BridgeMaxMs     int64 `json:"bridge_max_ms"`
		BridgeOver40    int64 `json:"bridge_over_40ms"`
		BridgeJitterMs  int64 `json:"bridge_jitter_ms"`
		BridgeStarved   int64 `json:"bridge_starved"`
		RTPJitterMs     int64 `json:"rtp_jitter_ms"`
		RTPJitterMaxMs  int64 `json:"rtp_jitter_max_ms"`
		RTPLoss         int64 `json:"rtp_loss"`
		JBufMaxMs       int64 `json:"jbuf_max_ms"`
		JBufEmpty       int64 `json:"jbuf_empty"`
		RTTMs           int64 `json:"rtt_ms"`
		FIFODrops       int64 `json:"fifo_drops"`
		FIFOUnderruns   int64 `json:"fifo_underruns"`
	}
	// A first gap is absent when that direction had none.
	type pixelFlowOut struct {
		ToLinkUnderruns   int64  `json:"to_link_underruns"`
		ToPhoneUnderruns  int64  `json:"to_phone_underruns"`
		ToLinkDrops       int64  `json:"to_link_drops"`
		ToPhoneDrops      int64  `json:"to_phone_drops"`
		ToLinkMaxDepth    int64  `json:"to_link_max_depth_frames"`
		ToPhoneMaxDepth   int64  `json:"to_phone_max_depth_frames"`
		ToLinkFirstGapMs  *int64 `json:"to_link_first_gap_ms,omitempty"`
		ToPhoneFirstGapMs *int64 `json:"to_phone_first_gap_ms,omitempty"`
		PeerLoss          int64  `json:"peer_loss"`
		GainCuts          int64  `json:"gain_cuts"`
		GainPeak          int64  `json:"gain_peak"`
		PumpMaxMs         int64  `json:"pump_max_ms"`
	}
	type pixelOut struct {
		Seq         int64          `json:"seq"`
		End         c.CallEnd      `json:"end"`
		EndedAgoMs  int64          `json:"ended_ago_ms"`
		DurationMs  int64          `json:"duration_ms"`
		AsleepMs    int64          `json:"asleep_ms"`
		DialMs      *int64         `json:"dial_ms,omitempty"`
		RingMs      *int64         `json:"ring_ms,omitempty"`
		RingSleepMs *int64         `json:"ring_asleep_ms,omitempty"`
		AnswerReqMs *int64         `json:"answer_req_ms,omitempty"`
		ActiveMs    *int64         `json:"active_ms,omitempty"`
		MediaMs     *int64         `json:"media_ms,omitempty"`
		TwoWayMs    *int64         `json:"two_way_ms,omitempty"`
		Audio       *pixelAudioOut `json:"audio,omitempty"`
		Flow        *pixelFlowOut  `json:"flow,omitempty"`
	}
	type combinedOut struct {
		PixelSIPRingRTTMs         *int64 `json:"pixel_sip_ring_rtt_ms,omitempty"`
		SIPRingTransitMs          *int64 `json:"sip_ring_transit_ms,omitempty"`
		SIPOutboundTransitMs      *int64 `json:"sip_outbound_transit_ms,omitempty"`
		EstimatedCellToPushMs     *int64 `json:"estimated_cell_to_push_ms,omitempty"`
		EstimatedAnswerToTwoWayMs *int64 `json:"estimated_answer_to_two_way_ms,omitempty"`
		ClockNote                 string `json:"clock_note,omitempty"`
	}
	type callOut struct {
		Handset            *HandsetQuality `json:"handset,omitempty"`
		Termination        string          `json:"termination,omitempty"`
		At                 time.Time       `json:"at"`
		Direction          c.CallDir       `json:"direction"`
		Matched            bool            `json:"matched"`
		MatchDeltaMs       *int64          `json:"match_delta_ms,omitempty"`
		MatchUncertaintyMs *int64          `json:"match_uncertainty_ms,omitempty"`
		Link               *linkOut        `json:"link,omitempty"`
		Pixel              *pixelOut       `json:"pixel,omitempty"`
		Combined           *combinedOut    `json:"combined,omitempty"`
	}

	bumpMax := func(dst **int64, v int64) {
		if *dst == nil || v > **dst {
			n := v
			*dst = &n
		}
	}
	addTo := func(dst **directionsOut, toLink, toPhone int64) {
		if *dst == nil {
			*dst = &directionsOut{}
		}
		(*dst).ToLink += toLink
		(*dst).ToPhone += toPhone
	}
	gapMs := func(v int64) *int64 {
		if v <= 0 {
			return nil
		}
		return &v
	}

	out := struct {
		CallsRecorded  int        `json:"calls_recorded"`
		Matched        int        `json:"matched"`
		PixelReporting bool       `json:"pixel_reporting"`
		ClockBasis     string     `json:"clock_basis"`
		Summary        summaryOut `json:"summary"`
		Calls          []callOut  `json:"calls"`
	}{
		CallsRecorded:  len(l.entries),
		PixelReporting: l.pixelReporting,
		ClockBasis:     "local_monotonic_each_host",
		Calls:          make([]callOut, 0, len(l.entries)),
	}

	for _, e := range l.entries {
		if e.direction == c.CallDirIn {
			out.Summary.Inbound++
		} else {
			out.Summary.Outbound++
		}
		item := callOut{
			Termination: e.termination(),
			At:          e.at,
			Direction:   e.direction,
			Matched:     e.link != nil && e.pixel != nil,
		}
		if item.Matched {
			out.Matched++
			item.MatchDeltaMs = cloneInt64Ptr(e.matchDeltaMs)
		}
		if e.pixel != nil {
			u := e.pixelUncertainty.Milliseconds()
			item.MatchUncertaintyMs = &u
		}
		if lk := e.link; lk != nil {
			item.Handset = lk.Handset
			item.Link = &linkOut{
				End:              lk.EndReason,
				DurationMs:       lk.DurationMs,
				StateMs:          lk.StateMs,
				PushQueueMs:      lk.PushQueueMs,
				ARIRingMs:        lk.ARIRingMs,
				PushFirstMs:      lk.PushFirstMs,
				PushAllMs:        lk.PushAllMs,
				PushTargets:      lk.PushTargets,
				PushSent:         lk.PushSent,
				PushFailed:       lk.PushFailed,
				PushAttempts:     lk.PushAttempts,
				AnswerClaimMs:    lk.AnswerClaimMs,
				JoinMs:           lk.JoinMs,
				OriginateMs:      lk.OriginateMs,
				TrunkAnswerMs:    lk.TrunkAnswerMs,
				BridgedMs:        lk.BridgedMs,
				MediaWaitMs:      lk.MediaWaitMs,
				MediaTimeout:     lk.MediaTimeout,
				AnswerToJoinMs:   lk.AnswerToJoinMs,
				JoinToBridgeMs:   lk.JoinToBridgeMs,
				AnswerToBridgeMs: lk.AnswerToBridgeMs,
			}
			if lk.ARIRingMs != nil {
				bumpMax(&out.Summary.MaxLinkRingMs, *lk.ARIRingMs)
			}
			if lk.PushFirstMs != nil {
				bumpMax(&out.Summary.MaxPushFirstMs, *lk.PushFirstMs)
			}
		}
		if px := e.pixel; px != nil {
			pout := &pixelOut{
				Seq:         px.Seq,
				End:         px.End,
				EndedAgoMs:  px.EndedAgoMs,
				DurationMs:  px.DurationMs,
				AsleepMs:    px.AsleepMs,
				DialMs:      px.DialMs,
				RingMs:      px.RingMs,
				RingSleepMs: px.RingSleepMs,
				AnswerReqMs: px.AnswerMs,
				ActiveMs:    px.ActiveMs,
				MediaMs:     px.MediaMs,
				TwoWayMs:    px.TwoWayMs,
			}
			if px.RingMs != nil {
				bumpMax(&out.Summary.MaxPixelRingMs, *px.RingMs)
			}
			if px.TwoWayMs != nil {
				bumpMax(&out.Summary.MaxPixelTwoWayMs, *px.TwoWayMs)
			}
			if a := px.Audio; a != nil {
				pout.Audio = &pixelAudioOut{
					TapDownMaxMs:    a.DownMaxMs,
					TapDownOver40:   a.DownOver40,
					TapDownJitterMs: a.DownJitterMs,
					TapUpMaxMs:      a.UpMaxMs,
					TapUpOver40:     a.UpOver40,
					TapUpJitterMs:   a.UpJitterMs,
					TapWriteMaxMs:   a.WriteMaxMs,
					TapWriteOver40:  a.WriteOver40,
					BridgeMaxMs:     a.BridgeMaxMs,
					BridgeOver40:    a.BridgeOver40,
					BridgeJitterMs:  a.BridgeJitter,
					BridgeStarved:   a.BridgeStarved,
					RTPJitterMs:     a.RTPJitterMs,
					RTPJitterMaxMs:  a.RTPJitterMax,
					RTPLoss:         a.RTPLoss,
					JBufMaxMs:       a.JBufMaxMs,
					JBufEmpty:       a.JBufEmpty,
					RTTMs:           a.RTTMs,
					FIFODrops:       a.FIFODrops,
					FIFOUnderruns:   a.FIFOUnderruns,
				}
				out.Summary.GapsOver40.TapDown += a.DownOver40
				out.Summary.GapsOver40.TapUp += a.UpOver40
				out.Summary.GapsOver40.TapWrite += a.WriteOver40
				out.Summary.GapsOver40.Bridge += a.BridgeOver40
				for _, g := range []int64{a.DownMaxMs, a.UpMaxMs, a.WriteMaxMs, a.BridgeMaxMs} {
					bumpMax(&out.Summary.MaxGapMs, g)
				}
				for _, j := range []int64{a.DownJitterMs, a.UpJitterMs, a.BridgeJitter, a.RTPJitterMs, a.RTPJitterMax} {
					bumpMax(&out.Summary.MaxJitterMs, j)
				}
			}
			if f := px.Flow; f != nil {
				pout.Flow = &pixelFlowOut{
					ToLinkUnderruns:   f.ToLinkUnder,
					ToPhoneUnderruns:  f.ToPhoneUnder,
					ToLinkDrops:       f.ToLinkDrop,
					ToPhoneDrops:      f.ToPhoneDrop,
					ToLinkMaxDepth:    f.ToLinkMaxDepth,
					ToPhoneMaxDepth:   f.ToPhoneMaxDepth,
					ToLinkFirstGapMs:  gapMs(f.ToLinkFirstGapMs),
					ToPhoneFirstGapMs: gapMs(f.ToPhoneFirstGapMs),
					PeerLoss:          f.PeerLoss,
					GainCuts:          f.GainCuts,
					GainPeak:          f.GainPeak,
					PumpMaxMs:         f.PumpMaxMs,
				}
				addTo(&out.Summary.Underruns, f.ToLinkUnder, f.ToPhoneUnder)
				addTo(&out.Summary.Drops, f.ToLinkDrop, f.ToPhoneDrop)
			}
			item.Pixel = pout
		}
		if e.link != nil && e.pixel != nil {
			lk, px := e.link, e.pixel
			comb := &combinedOut{}
			hasComb := false
			switch e.direction {
			case c.CallDirIn:
				if px.DialMs != nil && px.RingMs != nil && *px.RingMs >= *px.DialMs {
					rtt := *px.RingMs - *px.DialMs
					comb.PixelSIPRingRTTMs = &rtt
					hasComb = true
					if lk.ARIRingMs != nil {
						transit := rtt - *lk.ARIRingMs
						if transit >= 0 {
							comb.SIPRingTransitMs = &transit
						} else {
							comb.ClockNote = "sip_ring_rtt_negative"
						}
					}
				}
				if px.DialMs != nil && lk.PushFirstMs != nil && comb.SIPRingTransitMs != nil {
					est := *px.DialMs + *lk.PushFirstMs + *comb.SIPRingTransitMs/2
					comb.EstimatedCellToPushMs = &est
					hasComb = true
				}
				if lk.AnswerToBridgeMs != nil && px.TwoWayMs != nil {
					est := *lk.AnswerToBridgeMs + *px.TwoWayMs
					comb.EstimatedAnswerToTwoWayMs = &est
					bumpMax(&out.Summary.MaxEstimatedAnswerTwoWayMs, est)
					hasComb = true
				}
			case c.CallDirOut:
				if lk.OriginateMs != nil && lk.TrunkAnswerMs != nil && *lk.TrunkAnswerMs >= *lk.OriginateMs && px.AnswerMs != nil {
					transit := (*lk.TrunkAnswerMs - *lk.OriginateMs) - *px.AnswerMs
					if transit >= 0 {
						comb.SIPOutboundTransitMs = &transit
					} else {
						comb.ClockNote = "sip_outbound_rtt_negative"
					}
					hasComb = true
				}
				if px.TwoWayMs != nil {
					v := *px.TwoWayMs
					comb.EstimatedAnswerToTwoWayMs = &v
					bumpMax(&out.Summary.MaxEstimatedAnswerTwoWayMs, v)
					hasComb = true
				}
			}
			if hasComb {
				item.Combined = comb
			}
		}
		out.Calls = append(out.Calls, item)
	}

	raw, err := json.Marshal(out)
	return string(raw), err
}
