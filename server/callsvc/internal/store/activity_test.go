package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// TestActivityLog: ids grow, the newest comes first, the log keeps the
// newest 500, and pages walk it with ?before=.
func TestActivityLog(t *testing.T) {
	var l ActivityLog
	at := time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)
	for i := 0; i < contract.MaxActivityEvents+20; i++ {
		ev := l.Add(contract.ActivityEvent{At: at.Add(time.Duration(i) * time.Second).Add(300 * time.Millisecond), Kind: contract.ActivityGatewayCallsOn})
		if ev.ID != contract.ActivityID(int64(i+1)) || ev.At.Nanosecond() != 0 {
			t.Fatalf("event %d: %+v", i, ev)
		}
	}
	if len(l.Events) != contract.MaxActivityEvents || l.Events[0].ID != "520" || l.Events[len(l.Events)-1].ID != "21" {
		t.Fatalf("kept %d, newest %s, oldest %s", len(l.Events), l.Events[0].ID, l.Events[len(l.Events)-1].ID)
	}
	page, more := l.Page(3, 0)
	if len(page) != 3 || !more || page[0].ID != "520" || page[2].ID != "518" {
		t.Fatalf("first page %v %v", page, more)
	}
	page, more = l.Page(200, 518)
	if len(page) != 200 || !more || page[0].ID != "517" {
		t.Fatalf("second page starts %s, more %v", page[0].ID, more)
	}
	page, more = l.Page(200, 22)
	if len(page) != 1 || more || page[0].ID != "21" {
		t.Fatalf("last page %v %v", page, more)
	}
	if page, more := l.Page(50, 21); len(page) != 0 || more || page == nil {
		t.Fatalf("past the end %v %v", page, more)
	}
	resp := contract.ActivityResponse{Events: l.Events[:contract.MaxActivityLimit]}
	if fe := resp.Validate(); fe != nil {
		t.Fatalf("page invalid: %v", fe)
	}
}

// TestBackupsKeepTheNewest: recent is newest first and ten long; last is
// the newest success, even after it left recent.
func TestBackupsKeepTheNewest(t *testing.T) {
	var l ActivityLog
	day := time.Date(2026, 12, 1, 3, 0, 0, 0, time.UTC)
	l.AddBackup(contract.Backup{At: day, Outcome: contract.BackupOK, SizeBytes: 1 << 30, DurationS: 90})
	for i := 1; i <= 12; i++ {
		l.AddBackup(contract.Backup{At: day.AddDate(0, 0, i), Outcome: contract.BackupFailed})
	}
	// One that ended earlier arrives late.
	l.AddBackup(contract.Backup{At: day.AddDate(0, 0, 5).Add(time.Hour), Outcome: contract.BackupFailed})
	resp := l.BackupsResponse()
	if fe := resp.Validate(); fe != nil {
		t.Fatalf("backups invalid: %v", fe)
	}
	if len(resp.Recent) != contract.MaxRecentBackups || !resp.Recent[0].At.Equal(day.AddDate(0, 0, 12)) {
		t.Fatalf("recent %+v", resp.Recent)
	}
	if resp.Last == nil || !resp.Last.At.Equal(day) || resp.Last.SizeBytes != 1<<30 {
		t.Fatalf("last %+v", resp.Last)
	}
	// An older success never replaces a newer one.
	l.AddBackup(contract.Backup{At: day.AddDate(0, 0, 20), Outcome: contract.BackupOK})
	l.AddBackup(contract.Backup{At: day.AddDate(0, 0, 19), Outcome: contract.BackupOK})
	if last := l.BackupsResponse().Last; !last.At.Equal(day.AddDate(0, 0, 20)) {
		t.Fatalf("last after an older success %+v", last)
	}
	if empty := (&ActivityLog{}).BackupsResponse(); empty.Last != nil || empty.Recent == nil || empty.Validate() != nil {
		t.Fatalf("empty %+v", empty)
	}
}

// TestActivityFile: activity.json is its own file, never in state.json;
// a directory from before it starts empty; a damaged event is dropped and
// the ids keep growing.
func TestActivityFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st.Activity.Events) != 0 || st.Activity.NextID != 0 {
		t.Fatalf("new log %+v", st.Activity)
	}
	at := time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)
	st.Activity.Add(contract.ActivityEvent{At: at, Kind: contract.ActivityServerStarted, Version: "0.31.0"})
	st.Activity.Add(contract.ActivityEvent{At: at, Kind: contract.ActivityPhoneAdded, Phone: "iPhone", By: "Galaxy Z Fold8"})
	st.Activity.AddBackup(contract.Backup{At: at, Outcome: contract.BackupOK})
	st.Activity.GatewayVersion = "0.9.4"
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(filepath.Join(dir, "state.json"))
	if err != nil || strings.Contains(string(raw), "Galaxy") || strings.Contains(string(raw), "gateway_version") {
		t.Fatalf("state.json carries the log: %s (%v)", raw, err)
	}
	if info, err := os.Stat(filepath.Join(dir, "activity.json")); err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("activity.json: %v %v", info, err)
	}
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st2.Activity.Events) != 2 || st2.Activity.Events[0].Phone != "iPhone" || st2.Activity.GatewayVersion != "0.9.4" ||
		st2.Activity.LastOKBackup == nil || st2.Activity.NextID != 2 {
		t.Fatalf("after reopen %+v", st2.Activity)
	}

	// A damaged event goes; the next id is past every id kept.
	doc := readJSONKeys(t, filepath.Join(dir, "activity.json"))
	doc["events"] = json.RawMessage(`[{"id":"7","at":"2026-12-15T09:00:00Z","kind":"gateway_paired"},{"id":"6","at":"2026-12-15T09:00:00Z","kind":"nonsense"}]`)
	doc["next_id"] = json.RawMessage(`3`)
	b, _ := json.Marshal(doc)
	if err := os.WriteFile(filepath.Join(dir, "activity.json"), b, 0o600); err != nil {
		t.Fatal(err)
	}
	_, st3, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(st3.Activity.Events) != 1 || st3.Activity.NextID != 7 {
		t.Fatalf("repaired %+v", st3.Activity)
	}
	if ev := st3.Activity.Add(contract.ActivityEvent{At: at, Kind: contract.ActivityGatewayRemoved}); ev.ID != "8" {
		t.Fatalf("next id %s", ev.ID)
	}
}

// TestDamagedActivityFile: an activity.json that can't be decoded never
// stops the service: it is moved aside with a timestamped name, the log
// starts empty, and the rest of the state loads.
func TestDamagedActivityFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	st.Favourites.Version = 4
	st.Activity.Add(contract.ActivityEvent{At: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC), Kind: contract.ActivityGatewayPaired})
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	if aside := fs.ActivityMovedAside(); aside != (ActivityAside{}) {
		t.Fatalf("a good file moved aside: %+v", aside)
	}
	damaged := []byte(`{"version":1,"events":[{"id":`)
	if err := os.WriteFile(filepath.Join(dir, "activity.json"), damaged, 0o600); err != nil {
		t.Fatal(err)
	}
	fs2, st2, err := Open(dir)
	if err != nil {
		t.Fatalf("a damaged activity log stopped the start: %v", err)
	}
	if len(st2.Activity.Events) != 0 || st2.Activity.NextID != 0 || st2.Favourites.Version != 4 {
		t.Fatalf("after the damaged log: %+v, favourites %d", st2.Activity, st2.Favourites.Version)
	}
	aside := fs2.ActivityMovedAside()
	if aside.Failed || aside.Reason != "decode" || !strings.HasPrefix(aside.Name, "activity.json.bad-") {
		t.Fatalf("moved aside %+v", aside)
	}
	kept, err := os.ReadFile(filepath.Join(dir, aside.Name))
	if err != nil || string(kept) != string(damaged) {
		t.Fatalf("the damaged file was not kept: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "activity.json")); !os.IsNotExist(err) {
		t.Fatalf("activity.json still there: %v", err)
	}
	// The next save writes a fresh log.
	st2.Activity.Add(contract.ActivityEvent{At: time.Date(2026, 12, 15, 9, 1, 0, 0, time.UTC), Kind: contract.ActivityGatewayRemoved})
	if err := fs2.Save(st2); err != nil {
		t.Fatal(err)
	}
	if _, st3, err := Open(dir); err != nil || len(st3.Activity.Events) != 1 {
		t.Fatalf("after the fresh save: %v", err)
	}
}
