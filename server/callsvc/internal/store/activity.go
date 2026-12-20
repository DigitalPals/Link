package store

import (
	"sort"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// ActivityLog is activity.json (DomainActivity): the activity log behind
// GET /v1/activity, the recorded backups behind GET /v1/backups, and the
// little the engine remembers to make them: the Link Gateway version it
// last saw and when a phone last asked for a restart. It holds fixed
// words, phone names and versions only, never a number, text or token.
// A directory from before the log has no file: the log starts empty.
type ActivityLog struct {
	// Events is newest first, at most contract.MaxActivityEvents.
	Events []contract.ActivityEvent `json:"events"`
	// NextID is the number of the last event's id; ids only grow.
	NextID int64 `json:"next_id"`
	// Backups is newest first, at most contract.MaxRecentBackups.
	Backups []contract.Backup `json:"backups"`
	// LastOKBackup is the newest backup that succeeded, kept after it
	// left Backups; nil while none was recorded.
	LastOKBackup *contract.Backup `json:"last_ok_backup,omitempty"`
	// GatewayVersion is the Link Gateway version the engine last saw on
	// the paired Pixel, so a new one is recorded once (gateway_updated).
	GatewayVersion string `json:"gateway_version,omitempty"`
	// LastRestartAt is when a phone last asked for a restart, for
	// contract.RestartMinInterval across the call service's own restart.
	LastRestartAt *time.Time `json:"last_restart_at,omitempty"`
}

// activityDoc is activity.json.
type activityDoc struct {
	Version int `json:"version"`
	ActivityLog
}

// Add gives ev the next id, puts it first and drops the oldest past
// contract.MaxActivityEvents. It returns the event as stored.
func (l *ActivityLog) Add(ev contract.ActivityEvent) contract.ActivityEvent {
	l.NextID++
	ev.ID = contract.ActivityID(l.NextID)
	ev.At = ev.At.UTC().Truncate(time.Second)
	l.Events = append([]contract.ActivityEvent{ev}, l.Events...)
	if len(l.Events) > contract.MaxActivityEvents {
		l.Events = l.Events[:contract.MaxActivityEvents]
	}
	return ev
}

// Page is one page of the log: at most limit events older than the event
// id before (0: from the newest), and whether older ones follow. The
// events are copies.
func (l *ActivityLog) Page(limit int, before int64) ([]contract.ActivityEvent, bool) {
	out := make([]contract.ActivityEvent, 0, min(limit, len(l.Events)))
	for _, ev := range l.Events {
		if before > 0 {
			if n, ok := contract.ParseActivityID(ev.ID); !ok || n >= before {
				continue
			}
		}
		if len(out) == limit {
			return out, true
		}
		out = append(out, ev)
	}
	return out, false
}

// AddBackup records one backup: Backups stays newest first (by its end
// time) and at most contract.MaxRecentBackups long, and a successful
// backup newer than LastOKBackup replaces it.
func (l *ActivityLog) AddBackup(b contract.Backup) {
	b.At = b.At.UTC().Truncate(time.Second)
	l.Backups = append(l.Backups, b)
	sort.SliceStable(l.Backups, func(i, j int) bool { return l.Backups[i].At.After(l.Backups[j].At) })
	if len(l.Backups) > contract.MaxRecentBackups {
		l.Backups = l.Backups[:contract.MaxRecentBackups]
	}
	if b.Outcome == contract.BackupOK && (l.LastOKBackup == nil || !b.At.Before(l.LastOKBackup.At)) {
		ok := b
		l.LastOKBackup = &ok
	}
}

// BackupsResponse is GET /v1/backups.
func (l *ActivityLog) BackupsResponse() contract.BackupsResponse {
	out := contract.BackupsResponse{Recent: append([]contract.Backup{}, l.Backups...)}
	if l.LastOKBackup != nil {
		last := *l.LastOKBackup
		out.Last = &last
	}
	return out
}

// ensure gives the lists their empty value, so the file never holds null.
func (l *ActivityLog) ensure() {
	if l.Events == nil {
		l.Events = []contract.ActivityEvent{}
	}
	if l.Backups == nil {
		l.Backups = []contract.Backup{}
	}
}

// repair fixes what an older or damaged file may hold: events newest first
// without an invalid one, at most contract.MaxActivityEvents, and a NextID
// past every id.
func (l *ActivityLog) repair() {
	l.ensure()
	kept := l.Events[:0]
	for _, ev := range l.Events {
		if ev.Validate() == nil {
			kept = append(kept, ev)
		}
	}
	l.Events = kept
	sort.SliceStable(l.Events, func(i, j int) bool {
		a, _ := contract.ParseActivityID(l.Events[i].ID)
		b, _ := contract.ParseActivityID(l.Events[j].ID)
		return a > b
	})
	if len(l.Events) > contract.MaxActivityEvents {
		l.Events = l.Events[:contract.MaxActivityEvents]
	}
	if len(l.Events) > 0 {
		if n, _ := contract.ParseActivityID(l.Events[0].ID); n > l.NextID {
			l.NextID = n
		}
	}
	if l.NextID < 0 {
		l.NextID = 0
	}
}
