package contract

import "time"

type Selection string

const (
	Matched    Selection = "matched"
	Missing    Selection = "missing"
	Changed    Selection = "changed"
	Unverified Selection = "unverified"
)

func (s Selection) valid() bool {
	return s == Matched || s == Missing || s == Changed || s == Unverified
}

type Signal string

const (
	Ready           Signal = "ready"
	Unknown         Signal = "unknown"
	Unavailable     Signal = "unavailable"
	NeedsPermission Signal = "needs_permission"
	NeedsUnlock     Signal = "needs_unlock"
)

func (s Signal) valid() bool {
	return s == Ready || s == Unknown || s == Unavailable || s == NeedsPermission || s == NeedsUnlock
}

func (c Challenge) current(confirmed bool, report *Report, age time.Duration) bool {
	return confirmed && report != nil && report.Valid() && report.Nonce == c.Nonce &&
		age >= 0 && age < ReportTTL && report.Selection == Matched && report.Network == Ready
}

// Eligible is an upper bound, never an instruction to start a route.
// Age starts at challenge issuance. Supply only an authenticated snapshot
// from the current pairing, with independent local checks applied as well.
func (c Challenge) Eligible(confirmed bool, report *Report, age time.Duration) Routes {
	if !c.current(confirmed, report, age) {
		return Routes{}
	}
	return Routes{
		Calls: c.Enabled.Calls && report.IncomingSIP == Ready && report.Audio == Ready,
		SMS:   c.Enabled.SMS && report.SMS == Ready,
	}
}

// Phase describes the single slot on Link. Authorization, token verification,
// atomic transitions and durable storage belong to the server.
type Phase uint8

const (
	Empty Phase = iota
	Invited
	Pending
	Paired
)

// Setup tracks one in-progress invitation under the server's slot lock.
// The zero value is empty. Never restore an incomplete setup after restart.
type Setup struct {
	phase   Phase
	expires int64
	latest  int64
}

func (s Setup) Phase() Phase   { return s.phase }
func (s Setup) Expires() int64 { return s.expires }

// Current checks an outstanding invitation, including at a pending poll.
// Expiry and observed clock rollback permanently invalidate this attempt.
func (s *Setup) Current(now int64) bool {
	if s.phase != Invited && s.phase != Pending {
		return false
	}
	if now < s.latest || now >= s.expires {
		*s = Setup{}
		return false
	}
	s.latest = now
	return true
}

// Advance checks a transition after authentication. Only issuance sets the
// deadline. The caller must also discard pending secrets if the slot clears.
func (s *Setup) Advance(to Phase, now int64) bool {
	switch {
	case to == Empty:
		*s = Setup{}
	case s.phase == Empty && to == Invited:
		expires := now + int64(InviteTTL/time.Second)
		if now < 0 || expires <= now {
			return false
		}
		*s = Setup{phase: Invited, latest: now, expires: expires}
	case s.phase == Invited && to == Pending:
		if !s.Current(now) {
			return false
		}
		s.phase = Pending
	case s.phase == Pending && to == Paired:
		if !s.Current(now) {
			return false
		}
		*s = Setup{phase: Paired}
	default:
		return false
	}
	return true
}
