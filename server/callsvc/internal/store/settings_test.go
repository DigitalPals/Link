package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestSettingsKeepKnownCallersAcrossProfileChange(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	old := []string{"+32470123456", "+32470123457"}
	if contract.ActiveDialingProfile() == contract.BEGeneric {
		old = []string{"+31612345678", "1233"}
	}
	ai := contract.DefaultAISettings()
	ai.KnownNumbers, ai.KnownRule = old, contract.RuleRing
	ai.RetentionDays, ai.BudgetCents, ai.RateCentsPerMinute = 7, 1250, 5
	st.Settings.Version, st.Settings.AI = 3, ai
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, loaded, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	s := loaded.Settings
	if s.Version != 3 || !reflect.DeepEqual(s.AI, ai) || !s.Settings().Valid() || s.Response(time.Now()).Validate() != nil {
		t.Fatal("old known callers reset AI settings or invalidated the settings response")
	}
	budget := 1500
	updated, fe := s.AI.Merge(contract.AISettingsPatch{BudgetCents: &budget})
	if fe != nil || updated.BudgetCents != budget || !reflect.DeepEqual(updated.KnownNumbers, old) {
		t.Fatal("budget change failed with old known callers")
	}
	kept := old[:1]
	updated, fe = updated.Merge(contract.AISettingsPatch{KnownNumbers: &kept})
	if fe != nil || !reflect.DeepEqual(updated.KnownNumbers, kept) {
		t.Fatal("could not remove one old caller")
	}
	if _, fe := updated.Merge(contract.AISettingsPatch{KnownNumbers: &old}); fe == nil || fe.Field != "ai.known_numbers" {
		t.Fatal("re-added an out-of-profile number")
	}
	if updated.Validate() == nil {
		t.Fatal("accepted out-of-profile callers as a new list")
	}
	for _, caller := range updated.KnownNumbers {
		if _, fe := (contract.PlaceCallRequest{To: caller}).Validate(); fe == nil {
			t.Fatal("could call an out-of-profile stored number")
		}
		if _, _, fe := (contract.SendSMSRequest{To: caller, Body: "test"}).Validate(); fe == nil {
			t.Fatal("could text an out-of-profile stored number")
		}
		if _, fe := contract.ValidateFavourites([]contract.FavouriteEntry{{Number: caller}}); fe == nil {
			t.Fatal("could add an out-of-profile favourite")
		}
	}
	for _, bad := range [][]string{{"112"}, {"0612345678"}, {"+32470123456;ext=1"}, {old[0], old[0]}} {
		s.AI.KnownNumbers = bad
		if s.Settings().Valid() {
			t.Fatal("accepted invalid stored callers")
		}
	}
}

// TestSettingsPersistAndOldStateFile: a new state holds the default
// settings at version 0; a change survives a reopen in both forms of
// state.json (split and pre-split); and a state file from before settings
// (no "settings" key, or one with missing fields) loads with the defaults:
// transcripts off.
func TestSettingsPersistAndOldStateFile(t *testing.T) {
	now := time.Date(2026, 12, 14, 21, 30, 0, 0, time.UTC)
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if st.Settings.Version != 0 || st.Settings.QuietHours != contract.DefaultQuietHours() ||
		st.Settings.BatteryCare != contract.DefaultBatteryCare() {
		t.Fatalf("new state: %+v", st.Settings)
	}
	b, _ := json.Marshal(st.Settings.Response(now))
	want := `{"version":0,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false},"battery_care":{"enabled":true,"limit_percent":80},"transcripts":{"enabled":false},"receptionist":{"enabled":false,"answer_after_s":15,"during_quiet_hours":true,"voice":"cedar","available":false,"spam_to_assistant":true},"ai":{"favourites_break_quiet":false,"known_numbers":[],"favourites_rule":"normal","known_rule":"normal","unknown_rule":"normal","retention_days":90,"budget_cents":0,"rate_cents_per_minute":0}}`
	if string(b) != want {
		t.Fatalf("new state response %s", b)
	}

	changed := SettingsRecord{AI: contract.DefaultAISettings(), Version: 3, QuietHours: contract.QuietHours{Mode: contract.QuietHoursScheduled, From: "22:30", Until: "06:45"},
		BatteryCare: contract.BatteryCare{Enabled: false, LimitPercent: 85}, Transcripts: contract.Transcripts{Enabled: true},
		Receptionist: contract.Receptionist{Enabled: true, AnswerAfterS: 12, DuringQuietHours: false, Voice: contract.DefaultReceptionistVoice}}
	st.Settings = changed
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(st2.Settings, changed) {
		t.Fatalf("after reopen: %+v", st2.Settings)
	}
	// The split state.json (hotDoc) holds the record.
	path := filepath.Join(dir, "state.json")
	doc := readJSONKeys(t, path)
	if _, err := os.Stat(filepath.Join(dir, "history.json")); err != nil {
		t.Fatalf("expected the split form: %v", err)
	}
	var onDisk SettingsRecord
	if err := json.Unmarshal(doc["settings"], &onDisk); err != nil || !reflect.DeepEqual(onDisk, changed) {
		t.Fatalf("state file settings: %s (%v)", doc["settings"], err)
	}

	// Older state files: no key at all, an empty object, a record without
	// its groups, or one from before battery care; and a damaged limit.
	for _, old := range []string{"", `{}`, `{"version":2}`, `{"version":2,"quiet_hours":{"mode":"on"}}`,
		`{"version":2,"battery_care":{"enabled":false,"limit_percent":63}}`, `{"version":2,"transcripts":{"enabled":true}}`,
		`{"version":2,"receptionist":{"enabled":true,"answer_after_s":99,"during_quiet_hours":false}}`,
		`{"version":2,"receptionist":{"enabled":true,"answer_after_s":12,"during_quiet_hours":false,"voice":"nl-nl-gone-1"}}`} {
		doc := readJSONKeys(t, path)
		if old == "" {
			delete(doc, "settings")
		} else {
			doc["settings"] = json.RawMessage(old)
		}
		raw, _ := json.Marshal(doc)
		if err := os.WriteFile(path, raw, 0o600); err != nil {
			t.Fatal(err)
		}
		fs3, st3, err := Open(dir)
		if err != nil {
			t.Fatal(err)
		}
		var want SettingsRecord
		switch old {
		case "", `{}`:
			want = SettingsRecord{QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare()}
		case `{"version":2}`:
			want = SettingsRecord{Version: 2, QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare()}
		case `{"version":2,"transcripts":{"enabled":true}}`:
			want = SettingsRecord{Version: 2, QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare(),
				Transcripts: contract.Transcripts{Enabled: true}}
		case `{"version":2,"battery_care":{"enabled":false,"limit_percent":63}}`:
			want = SettingsRecord{Version: 2, QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.BatteryCare{LimitPercent: 80}}
		case `{"version":2,"receptionist":{"enabled":true,"answer_after_s":99,"during_quiet_hours":false}}`:
			want = SettingsRecord{Version: 2, QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare(),
				// Stored before voice and spam_to_assistant existed: the
				// default voice, and spam to the assistant on.
				Receptionist: contract.Receptionist{Enabled: true, AnswerAfterS: 15, Voice: contract.DefaultReceptionistVoice, SpamToAssistant: true}}
		case `{"version":2,"receptionist":{"enabled":true,"answer_after_s":12,"during_quiet_hours":false,"voice":"nl-nl-gone-1"}}`:
			want = SettingsRecord{Version: 2, QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare(),
				Receptionist: contract.Receptionist{Enabled: true, AnswerAfterS: 12, Voice: contract.DefaultReceptionistVoice, SpamToAssistant: true}}
		default:
			want = SettingsRecord{Version: 2, QuietHours: contract.QuietHours{Mode: contract.QuietHoursOn, From: "22:00", Until: "07:00"},
				BatteryCare: contract.DefaultBatteryCare()}
		}
		want.AI = contract.DefaultAISettings()
		if want.Receptionist == (contract.Receptionist{}) {
			want.Receptionist = contract.DefaultReceptionist()
		}
		if !reflect.DeepEqual(st3.Settings, want) {
			t.Fatalf("old state file %q: %+v, want %+v", old, st3.Settings, want)
		}
		if fe := st3.Settings.Response(now).Validate(); fe != nil {
			t.Fatalf("old state file %q: response invalid: %v", old, fe)
		}
		if err := fs3.Save(st3); err != nil {
			t.Fatal(err)
		}
		var saved SettingsRecord
		if err := json.Unmarshal(readJSONKeys(t, path)["settings"], &saved); err != nil || !reflect.DeepEqual(saved, want) {
			t.Fatalf("old state file %q saved as %s (%v)", old, readJSONKeys(t, path)["settings"], err)
		}
	}

	// The pre-split form (no cold files yet) keeps the record too.
	legacyDir := filepath.Join(t.TempDir(), "legacy")
	if err := os.MkdirAll(legacyDir, 0o700); err != nil {
		t.Fatal(err)
	}
	legacy, _ := json.Marshal(legacyTestState(now))
	var legacyDoc map[string]json.RawMessage
	_ = json.Unmarshal(legacy, &legacyDoc)
	delete(legacyDoc, "settings")
	legacy, _ = json.Marshal(legacyDoc)
	if err := os.WriteFile(filepath.Join(legacyDir, "state.json"), legacy, 0o600); err != nil {
		t.Fatal(err)
	}
	fs4, st4, err := Open(legacyDir)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(st4.Settings, SettingsRecord{AI: contract.DefaultAISettings(), QuietHours: contract.DefaultQuietHours(), BatteryCare: contract.DefaultBatteryCare(),
		Receptionist: contract.DefaultReceptionist()}) {
		t.Fatalf("legacy state file: %+v", st4.Settings)
	}
	st4.Settings = changed
	if err := fs4.SaveDomains(st4, DomainState); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(legacyDir, "history.json")); !os.IsNotExist(err) {
		t.Fatalf("expected the pre-split form: %v", err)
	}
	_, st5, err := Open(legacyDir)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(st5.Settings, changed) {
		t.Fatalf("legacy form after save: %+v", st5.Settings)
	}
}

func TestRetiredAssistantVoiceAndUsage(t *testing.T) {
	var saved SettingsRecord
	if err := json.Unmarshal([]byte(`{"version":7,"receptionist":{"enabled":true,"answer_after_s":12,"voice":"nl-nl-concierge-2","spam_to_assistant":false}}`), &saved); err != nil {
		t.Fatal(err)
	}
	saved.ensureDefaults()
	if saved.Receptionist.Voice != "cedar" || !saved.Receptionist.Enabled || saved.Receptionist.AnswerAfterS != 12 || saved.Receptionist.SpamToAssistant || saved.Version != 7 {
		t.Fatalf("unexpected settings after migration: %+v", saved)
	}
	var usage AIUsage
	if err := json.Unmarshal([]byte(`{"month":"2026-12","milliseconds":480000,"summary_failures":2}`), &usage); err != nil {
		t.Fatal(err)
	}
	if usage.Milliseconds != 0 || usage.SummaryFailures != 2 {
		t.Fatal("previous provider time counted against OpenAI or worker state lost")
	}
}
