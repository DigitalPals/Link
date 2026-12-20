package gateway

import (
	"log/slog"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Calls the Pixel couldn't forward (gateway/contract/README.md): a cellular
// call rang on the Pixel but never reached Link. The Gateway reports each
// one in its next report, again until one gets 200. Link logs each call
// once and tells the phones about one that rang out unanswered
// (gateway.changed call_missed). Memory only, never saved.

const (
	// missedKeep is how long Link remembers a reported call, after its
	// estimated end and beyond that estimate's own uncertainty, to
	// recognise the Gateway sending it again: as long as the Gateway keeps
	// it (c.MaxMissedAgoMs), plus the tolerance, plus a full c.ReportTTL.
	// A resend's estimate lies its own uncertainty (under half a
	// c.ReportTTL) before it arrives, and the match allows that
	// uncertainty once more.
	missedKeep = time.Duration(c.MaxMissedAgoMs)*time.Millisecond + missedTolerance + c.ReportTTL
	// missedTolerance is how far two estimates of one call's end may lie
	// apart, beyond the reports' own uncertainty: both come from the
	// Pixel's monotonic clock, so they differ by the time each report took.
	missedTolerance = 5 * time.Second
	// missedHistory bounds the calls remembered.
	missedHistory = 64
)

// missedCall is one reported call: its fields and when it ended on Link's
// monotonic clock, estimated from when its report arrived minus agoMs, give
// or take half the exchange's round trip.
type missedCall struct {
	entry       c.Missed // AgoMs is that of the first report
	end         time.Duration
	uncertainty time.Duration
}

type missedLog struct {
	calls []missedCall // oldest first
	log   *slog.Logger
}

func (l *missedLog) logger() *slog.Logger {
	if l.log != nil {
		return l.log
	}
	return slog.Default()
}

func (l *missedLog) reset() { l.calls = nil }

// seen remembers m, ended at end, and reports whether it was already known:
// the same seq, end, reason and ring time, ending at the same moment within
// the tolerance. A restarted Gateway counts from 1 again, so a seq alone
// never matches a new call; the end time tells them apart.
func (l *missedLog) seen(m c.Missed, end, uncertainty, now time.Duration) bool {
	kept := l.calls[:0]
	for _, k := range l.calls {
		if now-k.end <= missedKeep+k.uncertainty {
			kept = append(kept, k)
		}
	}
	l.calls = kept
	for _, k := range l.calls {
		if k.entry.Seq == m.Seq && k.entry.End == m.End && k.entry.Reason == m.Reason && k.entry.RingMs == m.RingMs &&
			absDuration(end-k.end) <= missedTolerance+uncertainty+k.uncertainty {
			return true
		}
	}
	l.calls = append(l.calls, missedCall{entry: m, end: end, uncertainty: uncertainty})
	if len(l.calls) > missedHistory {
		l.calls = l.calls[len(l.calls)-missedHistory:]
	}
	return false
}

// reportMissed takes an accepted report's missed call with s.mu held.
// pollIssued and received are on Link's monotonic clock. A new call is
// logged once; one that rang out unanswered queues a call_missed notice,
// dated when Link learnt of it, so its push lives a full GatewayPushTTL,
// but only while Link sends calls through the Pixel: a usable pairing,
// the Gateway chosen as the voice route and the owner's calls switch on.
// Otherwise the phones were never meant to ring, so Link only logs it.
// Fixed words and integers only, never an identifier.
func (s *Slot) reportMissed(m *c.Missed, pollIssued, received time.Duration) {
	if m == nil {
		return
	}
	l := &s.missed
	half := max(received-pollIssued, 0) / 2
	ago := time.Duration(m.AgoMs) * time.Millisecond
	if l.seen(*m, received-half-ago, half, received) {
		return // The Gateway sent it again: Link's 200 was lost.
	}
	l.logger().Info("gateway call not forwarded", "end", string(m.End), "reason", m.Reason, "ring_ms", m.RingMs)
	if m.End == c.MissedEndMissed && s.notify != nil && s.usable() && s.contact != nil && s.pair.Enabled.Calls {
		s.notices = append(s.notices, notice{client.GatewayChangeCallMissed, s.now()})
	}
}
