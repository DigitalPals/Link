package contract

import (
	"net/url"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestParseActivityQuery(t *testing.T) {
	good := map[string]ActivityQuery{
		"":                    {Limit: DefaultActivityLimit},
		"limit=1":             {Limit: 1},
		"limit=200&before=17": {Limit: 200, Before: 17},
		"before=999999999999": {Limit: DefaultActivityLimit, Before: 999999999999},
		"before=1&limit=050":  {Limit: 50, Before: 1},
	}
	for raw, want := range good {
		q, _ := url.ParseQuery(raw)
		got, fe := ParseActivityQuery(q)
		if fe != nil || got != want {
			t.Errorf("%q: %+v %v, want %+v", raw, got, fe, want)
		}
	}
	bad := map[string]string{
		"limit=0": "limit", "limit=201": "limit", "limit=-1": "limit", "limit=a": "limit", "limit=1&limit=2": "limit",
		"limit=1000": "limit", "before=0": "before", "before=01": "before", "before=x": "before", "before=": "before",
		"before=1234567890123456789": "before", "before=1&before=2": "before",
	}
	for raw, field := range bad {
		q, _ := url.ParseQuery(raw)
		if _, fe := ParseActivityQuery(q); fe == nil || fe.Code != ErrInvalidField || fe.Field != field {
			t.Errorf("%q: %v, want invalid_field on %s", raw, fe, field)
		}
	}
	q, _ := url.ParseQuery("cursor=1")
	if _, fe := ParseActivityQuery(q); fe == nil || fe.Code != ErrBadRequest {
		t.Errorf("unknown parameter: %v", fe)
	}
	if n, ok := ParseActivityID(ActivityID(42)); !ok || n != 42 {
		t.Errorf("id round trip: %d %v", n, ok)
	}
}

func TestActivityEventValidate(t *testing.T) {
	at := time.Date(2026, 12, 15, 9, 41, 7, 0, time.UTC)
	good := []ActivityEvent{
		{Kind: ActivityQuietHoursOn, By: "Galaxy Z Fold8"},
		{Kind: ActivityReceptionistChanged},
		{Kind: ActivityGatewayPaired},
		{Kind: ActivityGatewayUpdated, Version: "0.9.4", PreviousVersion: "0.9.3"},
		{Kind: ActivityLineDown, Issue: LineTrunkUnregistered},
		{Kind: ActivityPhoneRenamed, Phone: "iPhone", By: "Galaxy Z Fold8"},
		{Kind: ActivityPhoneRemoved, Phone: "iPhone"},
		{Kind: ActivityServerStarted, Version: "0.31.0"},
		{Kind: ActivityServerRestart, Target: RestartAsterisk, By: "iPhone"},
		{Kind: ActivityBackupOK, Outcome: ActivityOutcome(BackupOK)},
		{Kind: ActivityBackupFailed, Outcome: ActivityOutcome(BackupFailed)},
		{Kind: ActivityGatewayCommand, Command: GatewayCommandTestCall, Outcome: ActivityOutcome(GatewayOutcomeAnswered), By: "iPhone"},
		{Kind: ActivityGatewayCommand, Command: GatewayCommandReconnect, Outcome: ActivityOutcome(GatewayOutcomeFailed)},
		{Kind: ActivityGatewayCommand, Command: GatewayCommandRestart}, // expired
	}
	for i, ev := range good {
		ev.ID, ev.At = ActivityID(int64(i+1)), at
		if fe := ev.Validate(); fe != nil {
			t.Errorf("%s refused: %v", ev.Kind, fe)
		}
	}
	bad := map[string]ActivityEvent{
		"id":               {ID: "0", At: at, Kind: ActivityGatewayPaired},
		"at":               {ID: "1", At: at.Add(time.Millisecond), Kind: ActivityGatewayPaired},
		"kind":             {ID: "1", At: at, Kind: "server_exploded"},
		"by":               {ID: "1", At: at, Kind: ActivityGatewayRemoved, By: "iPhone"},
		"phone":            {ID: "1", At: at, Kind: ActivityPhoneAdded},
		"issue":            {ID: "1", At: at, Kind: ActivityLineRestored, Issue: "broken"},
		"version":          {ID: "1", At: at, Kind: ActivityServerStarted},
		"previous_version": {ID: "1", At: at, Kind: ActivityGatewayUpdated, Version: "1.0"},
		"target":           {ID: "1", At: at, Kind: ActivityServerRestart, Target: "pve"},
		"outcome":          {ID: "1", At: at, Kind: ActivityBackupOK, Outcome: ActivityOutcome(BackupFailed)},
		"command":          {ID: "1", At: at, Kind: ActivityGatewayCommand, Outcome: ActivityOutcome(GatewayOutcomeDone)},
	}
	for field, ev := range bad {
		if fe := ev.Validate(); fe == nil || fe.Field != field {
			t.Errorf("%s: %v", field, fe)
		}
	}
	if fe := (ActivityEvent{ID: "1", At: at.In(SettingsLocation()), Kind: ActivityGatewayPaired}).Validate(); fe == nil || fe.Field != "at" {
		t.Errorf("local time accepted: %v", fe)
	}
	if fe := (ActivityEvent{ID: "1", At: at, Kind: ActivityPhoneAdded, Phone: strings.Repeat("x", MaxDeviceNameLength+1)}).Validate(); fe == nil {
		t.Error("long phone name accepted")
	}
	// gateway_command: a command kind and its outcome words; backups keep
	// ok and failed, and no other kind takes a command.
	command := ActivityEvent{ID: "1", At: at, Kind: ActivityGatewayCommand, Command: GatewayCommandSendLogs}
	for field, ev := range map[string]ActivityEvent{
		"command": {ID: "1", At: at, Kind: ActivityGatewayCommand, Command: "reboot"},
		"outcome": func() ActivityEvent { ev := command; ev.Outcome = ActivityOutcome(BackupOK); return ev }(),
		"by":      func() ActivityEvent { ev := command; ev.By = strings.Repeat("x", MaxDeviceNameLength+1); return ev }(),
		"phone":   func() ActivityEvent { ev := command; ev.Phone = "iPhone"; return ev }(),
		"version": func() ActivityEvent { ev := command; ev.Version = "0.9.4"; return ev }(),
	} {
		if fe := ev.Validate(); fe == nil || fe.Field != field {
			t.Errorf("gateway_command %s: %v", field, fe)
		}
	}
	for _, o := range AllGatewayCommandOutcomes {
		ev := command
		ev.Outcome = ActivityOutcome(o)
		if fe := ev.Validate(); fe != nil {
			t.Errorf("gateway_command outcome %s refused: %v", o, fe)
		}
	}
	if fe := (ActivityEvent{ID: "1", At: at, Kind: ActivityBackupFailed, Outcome: ActivityOutcome(GatewayOutcomeNoReply)}).Validate(); fe == nil || fe.Field != "outcome" {
		t.Errorf("a command outcome on a backup: %v", fe)
	}
	if fe := (ActivityEvent{ID: "1", At: at, Kind: ActivityServerRestart, Target: RestartAsterisk, Command: GatewayCommandRestart}).Validate(); fe == nil || fe.Field != "command" {
		t.Errorf("a command on server_restart: %v", fe)
	}
	for _, o := range AllBackupOutcomes {
		if !containsValue(AllActivityOutcomes, ActivityOutcome(o)) {
			t.Errorf("backup outcome %s not an activity outcome", o)
		}
	}
	for _, o := range AllGatewayCommandOutcomes {
		if !containsValue(AllActivityOutcomes, ActivityOutcome(o)) {
			t.Errorf("command outcome %s not an activity outcome", o)
		}
	}
	// A page is newest first.
	page := ActivityResponse{Events: []ActivityEvent{
		{ID: "3", At: at, Kind: ActivityGatewayPaired}, {ID: "2", At: at, Kind: ActivityGatewayRemoved},
	}}
	if fe := page.Validate(); fe != nil {
		t.Errorf("page refused: %v", fe)
	}
	page.Events[0], page.Events[1] = page.Events[1], page.Events[0]
	if page.Validate() == nil {
		t.Error("oldest first accepted")
	}
	if (ActivityResponse{}).Validate() == nil {
		t.Error("null events accepted")
	}
}

func TestSettingsActivity(t *testing.T) {
	base := DefaultSettings()
	with := func(f func(*Settings)) Settings {
		s := base
		f(&s)
		return s
	}
	cases := []struct {
		about string
		after Settings
		want  []ActivityKind
	}{
		{"nothing", base, nil},
		{"quiet hours on", with(func(s *Settings) { s.QuietHours.Mode = QuietHoursOn }), []ActivityKind{ActivityQuietHoursOn}},
		{"quiet hours scheduled", with(func(s *Settings) { s.QuietHours.Mode = QuietHoursScheduled }), []ActivityKind{ActivityQuietHoursScheduled}},
		{"new times while off", with(func(s *Settings) { s.QuietHours.From = "23:00" }), []ActivityKind{ActivityQuietHoursChanged}},
		{"battery limit", with(func(s *Settings) { s.BatteryCare.LimitPercent = 85 }), []ActivityKind{ActivityBatteryCareChanged}},
		{"battery off", with(func(s *Settings) { s.BatteryCare.Enabled = false }), []ActivityKind{ActivityBatteryCareOff}},
		{"transcripts on", with(func(s *Settings) { s.Transcripts.Enabled = true }), []ActivityKind{ActivityTranscriptsOn}},
		{"receptionist on and transcripts on", with(func(s *Settings) {
			s.Receptionist.Enabled = true
			s.Transcripts.Enabled = true
		}), []ActivityKind{ActivityTranscriptsOn, ActivityReceptionistOn}},
		{"receptionist delay", with(func(s *Settings) { s.Receptionist.AnswerAfterS = 12 }), []ActivityKind{ActivityReceptionistChanged}},
	}
	for _, c := range cases {
		if got := SettingsActivity(base, c.after); !reflect.DeepEqual(got, c.want) {
			t.Errorf("%s: %v, want %v", c.about, got, c.want)
		}
	}
	for _, change := range AllGatewayChanges {
		if k, ok := GatewayActivity(change); !ok || !containsValue(AllActivityKinds, k) || string(k) != "gateway_"+string(change) {
			t.Errorf("gateway change %s gives %q %v", change, k, ok)
		}
	}
}

func TestBackupsAndRestarts(t *testing.T) {
	now := time.Date(2026, 12, 15, 3, 5, 0, 0, time.UTC)
	at := now.Add(-3 * time.Minute).Add(400 * time.Millisecond)
	b, err := AdminRecordBackupRequest{At: &at, Outcome: BackupOK, SizeBytes: 1 << 30, DurationS: 90}.Backup(now)
	if err != nil || !b.At.Equal(at.Truncate(time.Second)) || b.Outcome != BackupOK || !b.Valid() {
		t.Errorf("backup %+v %v", b, err)
	}
	if b, err := (AdminRecordBackupRequest{Outcome: BackupFailed}).Backup(now); err != nil || !b.At.Equal(now) {
		t.Errorf("no at: %+v %v", b, err)
	}
	future, old := now.Add(time.Hour), now.AddDate(-2, 0, 0)
	for name, r := range map[string]AdminRecordBackupRequest{
		"outcome":  {Outcome: "maybe"},
		"size":     {Outcome: BackupOK, SizeBytes: -1},
		"duration": {Outcome: BackupOK, DurationS: MaxBackupDurationS + 1},
		"future":   {Outcome: BackupOK, At: &future},
		"old":      {Outcome: BackupOK, At: &old},
	} {
		if _, err := r.Backup(now); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
	page := BackupsResponse{Last: &b, Recent: []Backup{b, {At: b.At.Add(-time.Hour), Outcome: BackupFailed}}}
	if fe := page.Validate(); fe != nil {
		t.Errorf("page refused: %v", fe)
	}
	failed := Backup{At: b.At, Outcome: BackupFailed}
	if (BackupsResponse{Last: &failed, Recent: []Backup{}}).Validate() == nil {
		t.Error("a failed last accepted")
	}
	page.Recent[0], page.Recent[1] = page.Recent[1], page.Recent[0]
	if page.Validate() == nil {
		t.Error("oldest first accepted")
	}
	if (BackupsResponse{}).Validate() == nil {
		t.Error("null recent accepted")
	}
	for _, target := range AllRestartTargets {
		if fe := (RestartRequest{Target: target}).Validate(); fe != nil {
			t.Errorf("%s refused", target)
		}
	}
	if fe := (RestartRequest{Target: "pve"}).Validate(); fe == nil || fe.Field != "target" {
		t.Errorf("bad target: %v", fe)
	}
	if ErrCallsActive.HTTPStatus() != 409 || ErrRestartTooSoon.HTTPStatus() != 429 {
		t.Error("restart error statuses")
	}
}
