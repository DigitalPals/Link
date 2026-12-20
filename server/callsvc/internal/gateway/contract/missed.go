package contract

// A call the Gateway couldn't forward (README, "Calls the Pixel couldn't
// forward"): a cellular call rang on the Pixel but never reached Link. The
// Pixel says so in a report, only to a Link whose poll answer listed
// AcceptsMissed. Fixed words and integers only: never a number, a name or
// any other identifier.

const (
	// AcceptsMissed covers Report.Missed.
	AcceptsMissed = "missed"

	// MaxMissedSeq bounds Missed.Seq, MaxMissedRingMs its ring time (10
	// minutes) and MaxMissedAgoMs how long ago the call ended (1 hour).
	MaxMissedSeq    = 999_999
	MaxMissedRingMs = 600_000
	MaxMissedAgoMs  = 3_600_000
	// MaxMissedReason is the longest reason word.
	MaxMissedReason = 32
)

// MissedEnd is how a call the Gateway couldn't forward ended on the Pixel.
type MissedEnd string

const (
	MissedEndMissed   MissedEnd = "missed"   // it rang out on the Pixel, unanswered
	MissedEndAnswered MissedEnd = "answered" // answered on the Pixel itself
	MissedEndDeclined MissedEnd = "declined" // declined on the Pixel itself
)

// AllMissedEnds lists every MissedEnd.
var AllMissedEnds = []MissedEnd{MissedEndMissed, MissedEndAnswered, MissedEndDeclined}

func (e MissedEnd) valid() bool {
	return e == MissedEndMissed || e == MissedEndAnswered || e == MissedEndDeclined
}

// MissedReason accepts why the Gateway couldn't forward a call: a fixed
// word of 1-32 characters, a lowercase ASCII letter then lowercase letters
// and underscores (^[a-z][a-z_]{0,31}$). Opaque to Link, which only logs it.
func MissedReason(s string) bool {
	if s == "" || len(s) > MaxMissedReason || s[0] < 'a' || s[0] > 'z' {
		return false
	}
	for i := 1; i < len(s); i++ {
		if c := s[i]; !('a' <= c && c <= 'z' || c == '_') {
			return false
		}
	}
	return true
}

// Missed is the report's last field, after spam, only for a Link whose
// poll answer listed AcceptsMissed: one call that rang on the Pixel and
// never reached Link. Seq counts such calls within one Gateway process (it
// starts again at 1 after a restart); the Pixel sends the same entry again
// until a report carrying it gets 200. RingMs is how long it rang on the
// Pixel, AgoMs how long ago it ended, on the Pixel's monotonic clock.
type Missed struct {
	Seq    int64     `json:"seq"`
	End    MissedEnd `json:"end"`
	Reason string    `json:"reason"`
	RingMs int64     `json:"ringMs"`
	AgoMs  int64     `json:"agoMs"`
}

func (m *Missed) valid() bool {
	return m == nil || m.Seq >= 1 && m.Seq <= MaxMissedSeq && m.End.valid() && MissedReason(m.Reason) &&
		m.RingMs >= 0 && m.RingMs <= MaxMissedRingMs && m.AgoMs >= 0 && m.AgoMs <= MaxMissedAgoMs
}
