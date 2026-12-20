package gateway

import "github.com/DigitalPals/link/server/callsvc/contract"

// QualityRef is never serialized. Slot.mu protects both early and late
// reports. The first valid report wins, including a retransmission.
type QualityRef struct {
	pairGeneration uint64
	report         *HandsetQuality
}

// Bind teardown to the admitted pairing without retaining any line identity.
func (l Line) NewQualityRef() *QualityRef { return &QualityRef{pairGeneration: l.pairGeneration} }

type HandsetQuality struct {
	Platform contract.Platform    `json:"platform"`
	Quality  contract.CallQuality `json:"quality"`
}

func (h *HandsetQuality) valid() bool {
	return (h.Platform == contract.PlatformIOS || h.Platform == contract.PlatformAndroid) && h.Quality.Validate() == nil
}

func cloneHandset(h *HandsetQuality) *HandsetQuality {
	if h == nil {
		return nil
	}
	cp := *h
	q := &cp.Quality
	for _, p := range []**int{&q.RxLossPct, &q.TxLossPct, &q.RxJitterMs, &q.TxJitterMs, &q.JitterBufferMs, &q.RTTMs, &q.LostPackets, &q.LatePackets, &q.RouteChanges, &q.NetworkChanges} {
		if *p != nil {
			value := **p
			*p = &value
		}
	}
	return &cp
}

func (s *Slot) RecordHandset(ref *QualityRef, platform contract.Platform, q contract.CallQuality) {
	report := &HandsetQuality{Platform: platform, Quality: q}
	if ref == nil || !report.valid() {
		return
	}
	s.mu.Lock()
	save := false
	if ref.report == nil && ref.pairGeneration == s.pairGeneration && s.usable() {
		ref.report = cloneHandset(report)
		for _, entry := range s.timing.entries {
			if link := entry.link; entry.liveClock && link != nil && link.QualityRef == ref {
				link.Handset = ref.report
				save = s.stageTimingSaveLocked()
				break
			}
		}
	}
	s.mu.Unlock()
	if save {
		s.flushTiming()
	}
}

// Keep the user-facing outcome intact. Prefer explicit service/line
// failures, then evidence at either endpoint, over channel clearing.
func (e *timingEntry) termination() string {
	var reason string
	if e.link != nil {
		reason = e.link.Termination
		if reason == "gateway" || reason == "server_restart" {
			return reason
		}
	}
	if e.pixel != nil {
		if f := e.pixel.Fault; f != "" {
			return f
		}
		if e.pixel.End == "network" {
			return "network"
		}
	}
	if e.link != nil && e.link.Handset != nil {
		if end := e.link.Handset.Quality.End; end == "audio" || end == "network" {
			return end
		}
	}
	if reason == "unknown" && ((e.pixel != nil && e.pixel.End == "normal") ||
		(e.link != nil && e.link.Handset != nil && e.link.Handset.Quality.End == "normal")) {
		return "normal"
	}
	return reason
}
