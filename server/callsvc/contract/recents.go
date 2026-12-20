package contract

import "time"

// FoldHistory is the reference implementation of how the apps fold calls in
// a row into one Recents row. The server does not use it; it exists so
// testdata/recents_folding.json, which the Kotlin and Swift ports must pass,
// is checked by CI.
//
// entries are in history order (newest first, as GET /v1/history returns
// them) and loc is the phone's time zone. FoldHistory walks the entries in
// order; an entry joins the current group when all of these equal the
// group's first entry's:
//
//   - remote.number, with presentation allowed and a number on both (a
//     withheld or unavailable number never joins and is never joined);
//   - direction;
//   - outcome;
//   - device (this device's own relation, which may be absent on both);
//   - the calendar day of started_at in loc.
//
// Otherwise the entry starts a new group, so another call in between breaks
// a fold. The result holds every entry's call id once, in order: one slice
// per Recents row (never nil; empty for no entries).
func FoldHistory(entries []HistoryEntry, loc *time.Location) [][]CallID {
	groups := [][]CallID{}
	var first HistoryEntry
	for i, e := range entries {
		if i > 0 && historyFolds(first, e, loc) {
			last := len(groups) - 1
			groups[last] = append(groups[last], e.CallID)
			continue
		}
		groups = append(groups, []CallID{e.CallID})
		first = e
	}
	return groups
}

// historyFolds reports whether entry e joins the group that first started.
func historyFolds(first, e HistoryEntry, loc *time.Location) bool {
	if first.Remote.Presentation != PresentationAllowed || e.Remote.Presentation != PresentationAllowed ||
		first.Remote.Number == "" || first.Remote.Number != e.Remote.Number {
		return false
	}
	if first.Direction != e.Direction || first.Outcome != e.Outcome || first.Device != e.Device {
		return false
	}
	fy, fm, fd := first.StartedAt.In(loc).Date()
	ey, em, ed := e.StartedAt.In(loc).Date()
	return fy == ey && fm == em && fd == ed
}
