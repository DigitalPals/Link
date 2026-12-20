package engine

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func parseEngineLogLines(t *testing.T, raw string) []map[string]any {
	t.Helper()
	var records []map[string]any
	for _, line := range strings.Split(strings.TrimSpace(raw), "\n") {
		if line == "" {
			continue
		}
		var rec map[string]any
		if err := json.Unmarshal([]byte(line), &rec); err != nil {
			t.Fatalf("parse log line %q: %v", line, err)
		}
		records = append(records, rec)
	}
	return records
}

func settingsChangedRecords(t *testing.T, raw string) []map[string]any {
	t.Helper()
	var out []map[string]any
	for _, rec := range parseEngineLogLines(t, raw) {
		if rec["msg"] == "settings changed" {
			out = append(out, rec)
		}
	}
	return out
}

func TestChangedAISettingsFieldsUnit(t *testing.T) {
	base := contract.DefaultAISettings()
	if got := changedAISettingsFields(base, base); len(got) != 0 {
		t.Fatalf("identical settings returned %v", got)
	}
	after := contract.AISettings{
		FavouritesBreakQuiet: true,
		KnownNumbers:         []string{"+31612345678"},
		FavouritesRule:       contract.RuleRing,
		KnownRule:            contract.RuleAssistant,
		UnknownRule:          contract.RuleAssistant,
		RetentionDays:        30,
		BudgetCents:          500,
		RateCentsPerMinute:   25,
	}
	wantAll := []string{
		"favourites_break_quiet",
		"known_numbers",
		"favourites_rule",
		"known_rule",
		"unknown_rule",
		"retention_days",
		"budget_cents",
		"rate_cents_per_minute",
	}
	if got := changedAISettingsFields(base, after); !slices.Equal(got, wantAll) {
		t.Fatalf("all fields changed: got %v, want %v", got, wantAll)
	}
}

func TestAISettingsChangeDiagnosticsRealChangesOnlyAndPrivacy(t *testing.T) {
	const (
		canaryNumberA = "+31699887766"
		canaryNumberB = "+31611223344"
	)
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng

	assertNoCanary := func(step, logs string) {
		t.Helper()
		for _, canary := range []string{canaryNumberA, "99887766", canaryNumberB, "11223344"} {
			if strings.Contains(logs, canary) {
				t.Fatalf("%s: canary %q leaked into logs:\n%s", step, canary, logs)
			}
		}
	}

	// 1. Change known_numbers + retention_days while sending unchanged unknown_rule ("normal").
	// Only the two genuinely changed fields must be logged, and never the phone numbers.
	before := env.logs.Len()
	resp, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI: &contract.AISettingsPatch{
			KnownNumbers:  ptr([]string{canaryNumberA, canaryNumberB}),
			RetentionDays: ptr(30),
			UnknownRule:   ptr(contract.RuleNormal),
		},
	})
	if apiErr != nil || resp.Version != 1 {
		t.Fatalf("patch 1: resp=%+v err=%+v", resp, apiErr)
	}
	e.PushWait()
	slice1 := env.logs.String()[before:]
	assertNoCanary("patch 1", slice1)
	recs := settingsChangedRecords(t, slice1)
	if len(recs) != 1 || recs[0]["ai_settings_changed"] != "known_numbers,retention_days" {
		t.Fatalf("patch 1 settings changed logs: %#v", recs)
	}

	// 2. Identical AI patch (no-op): must emit no settings changed log at all.
	before = env.logs.Len()
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI: &contract.AISettingsPatch{
			KnownNumbers:  ptr([]string{canaryNumberA, canaryNumberB}),
			RetentionDays: ptr(30),
		},
	}); apiErr != nil {
		t.Fatalf("no-op patch: %+v", apiErr)
	}
	slice2 := env.logs.String()[before:]
	assertNoCanary("no-op patch", slice2)
	if recs := settingsChangedRecords(t, slice2); len(recs) != 0 {
		t.Fatalf("no-op patch logged settings changed: %#v", recs)
	}

	// 3. Non-AI change (quiet_hours) alongside an unchanged AI field:
	// logs settings changed, but omits ai_settings_changed.
	before = env.logs.Len()
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version:    ptr(e.Settings().Version),
		QuietHours: &contract.QuietHoursPatch{Mode: ptr("on")},
		AI:         &contract.AISettingsPatch{RetentionDays: ptr(30)},
	}); apiErr != nil {
		t.Fatalf("quiet_hours + unchanged ai patch: %+v", apiErr)
	}
	e.PushWait()
	slice3 := env.logs.String()[before:]
	recs = settingsChangedRecords(t, slice3)
	if len(recs) != 1 {
		t.Fatalf("expected 1 settings changed log: %#v", recs)
	}
	if _, present := recs[0]["ai_settings_changed"]; present {
		t.Fatalf("unchanged ai field emitted ai_settings_changed: %#v", recs[0])
	}

	// 4. Reordering / clearing known_numbers logs known_numbers without numbers.
	before = env.logs.Len()
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI:      &contract.AISettingsPatch{KnownNumbers: ptr([]string{})},
	}); apiErr != nil {
		t.Fatalf("clear known_numbers: %+v", apiErr)
	}
	e.PushWait()
	slice4 := env.logs.String()[before:]
	assertNoCanary("clear known_numbers", slice4)
	recs = settingsChangedRecords(t, slice4)
	if len(recs) != 1 || recs[0]["ai_settings_changed"] != "known_numbers" {
		t.Fatalf("clear known_numbers logs: %#v", recs)
	}

	// 5. Remaining AI fields each emit their named field.
	before = env.logs.Len()
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI: &contract.AISettingsPatch{
			FavouritesBreakQuiet: ptr(true),
			FavouritesRule:       ptr(contract.RuleRing),
			KnownRule:            ptr(contract.RuleAssistant),
			UnknownRule:          ptr(contract.RuleAssistant),
			BudgetCents:          ptr(2500),
			RateCentsPerMinute:   ptr(15),
		},
	}); apiErr != nil {
		t.Fatalf("remaining ai fields: %+v", apiErr)
	}
	e.PushWait()
	slice5 := env.logs.String()[before:]
	recs = settingsChangedRecords(t, slice5)
	wantFields := "favourites_break_quiet,favourites_rule,known_rule,unknown_rule,budget_cents,rate_cents_per_minute"
	if len(recs) != 1 || recs[0]["ai_settings_changed"] != wantFields {
		t.Fatalf("remaining ai fields logs: got %#v, want %q", recs, wantFields)
	}

	// 6. Refused patches (invalid number / stale version) emit no settings changed log and never leak values.
	before = env.logs.Len()
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI:      &contract.AISettingsPatch{KnownNumbers: ptr([]string{"0699887766"})},
	}); apiErr == nil || apiErr.Code != contract.ErrInvalidField {
		t.Fatalf("invalid number expected 422, got %+v", apiErr)
	}
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(int64(0)),
		AI:      &contract.AISettingsPatch{KnownNumbers: ptr([]string{canaryNumberA})},
	}); apiErr == nil || apiErr.Code != contract.ErrSettingsChanged {
		t.Fatalf("stale version expected 409, got %+v", apiErr)
	}
	slice6 := env.logs.String()[before:]
	assertNoCanary("refused patches", slice6)
	if recs := settingsChangedRecords(t, slice6); len(recs) != 0 {
		t.Fatalf("refused patches emitted settings changed: %#v", recs)
	}
}

func TestAISettingsChangeNotLoggedWhenPersistFails(t *testing.T) {
	const canaryNumber = "+31699887766"
	clock := &fakeClock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	e.Flush()

	before := env.logs.Len()
	statePath := filepath.Join(e.store.Dir(), "state.json")
	if os.Rename(statePath, statePath+".old") != nil || os.Mkdir(statePath, 0o700) != nil {
		t.Fatal("failed to stage state.json write error")
	}
	_, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{
		Version: ptr(e.Settings().Version),
		AI: &contract.AISettingsPatch{
			KnownNumbers:  ptr([]string{canaryNumber}),
			RetentionDays: ptr(7),
		},
	})
	if os.Remove(statePath) != nil || os.Rename(statePath+".old", statePath) != nil {
		t.Fatal("failed to restore state.json")
	}
	if apiErr == nil || apiErr.Code != contract.ErrInternal {
		t.Fatalf("expected ErrInternal on persist failure, got %+v", apiErr)
	}

	logs := env.logs.String()[before:]
	if strings.Contains(logs, canaryNumber) || strings.Contains(logs, "99887766") {
		t.Fatalf("canary number leaked on failed save:\n%s", logs)
	}
	if strings.Contains(logs, "ai_settings_changed") || len(settingsChangedRecords(t, logs)) != 0 {
		t.Fatalf("failed persist must not log settings change:\n%s", logs)
	}
}
