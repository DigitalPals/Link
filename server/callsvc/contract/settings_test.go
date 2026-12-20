package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"reflect"
	"testing"
	"time"
)

// settingsVectorsFile holds the MergeQuietHours, QuietHoursNotice,
// QuietHoursActive and QuietHoursChangesAt vectors. The Kotlin and Swift
// ports read its patch_cases.
const settingsVectorsFile = "testdata/settings_rules.json"

type settingsPatchCase struct {
	About  string                 `json:"about"`
	Stored QuietHours             `json:"stored"`
	Patch  *QuietHoursPatch       `json:"patch"`
	Want   *QuietHours            `json:"want"`
	Error  *favouritesVectorError `json:"error"`
	Notice *ServerChange          `json:"notice"`
}

type settingsActiveCase struct {
	About     string         `json:"about"`
	Mode      QuietHoursMode `json:"mode"`
	From      string         `json:"from"`
	Until     string         `json:"until"`
	Now       time.Time      `json:"now"`
	Active    bool           `json:"active"`
	ChangesAt *time.Time     `json:"changes_at"`
}

func loadSettingsVectors(t *testing.T) ([]settingsPatchCase, []settingsActiveCase) {
	t.Helper()
	b, err := os.ReadFile(settingsVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string               `json:"description"`
		PatchCases  []settingsPatchCase  `json:"patch_cases"`
		ActiveCases []settingsActiveCase `json:"active_cases"`
	}
	if err := dec.Decode(&file); err != nil {
		t.Fatalf("%s: %v", settingsVectorsFile, err)
	}
	if file.Description == "" {
		t.Errorf("%s: no description", settingsVectorsFile)
	}
	return file.PatchCases, file.ActiveCases
}

func TestSettingsPatchRules(t *testing.T) {
	cases, _ := loadSettingsVectors(t)
	fields := map[string]bool{}
	notices := map[ServerChange]bool{}
	seen := map[string]bool{}
	for _, v := range cases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if (v.Want == nil) == (v.Error == nil) {
			t.Errorf("%s: needs exactly one of \"want\" and \"error\"", v.About)
			continue
		}
		if !v.Stored.Valid() {
			t.Errorf("%s: the stored group %+v is not one the server could hold", v.About, v.Stored)
		}
		got, fe := MergeQuietHours(v.Stored, v.Patch)
		if v.Error != nil {
			fields[v.Error.Field] = true
			if v.Error.Status != 422 || v.Error.Code != ErrInvalidField || v.Error.Code.HTTPStatus() != v.Error.Status {
				t.Errorf("%s: error %+v is not a 422 invalid_field", v.About, *v.Error)
			}
			if fe == nil || fe.Code != v.Error.Code || fe.Field != v.Error.Field {
				t.Errorf("%s: MergeQuietHours = %+v, %v; want %s on %s", v.About, got, fe, v.Error.Code, v.Error.Field)
			}
			if v.Notice != nil {
				t.Errorf("%s: a refused patch has a notice", v.About)
			}
			continue
		}
		if fe != nil || got != *v.Want {
			t.Errorf("%s: MergeQuietHours = %+v, %v; want %+v", v.About, got, fe, *v.Want)
			continue
		}
		if !got.Valid() {
			t.Errorf("%s: merged group %+v is not Valid", v.About, got)
		}
		want := ServerChange("")
		if v.Notice != nil {
			want = *v.Notice
			notices[want] = true
		}
		if n := QuietHoursNotice(v.Stored, got); n != want {
			t.Errorf("%s: QuietHoursNotice = %q, want %q", v.About, n, want)
		}
		if n := QuietHoursNotice(got, got); n != "" {
			t.Errorf("%s: no change gave notice %q", v.About, n)
		}
	}
	if len(cases) < 20 {
		t.Errorf("%d patch vectors: the file lost coverage", len(cases))
	}
	for _, f := range []string{QuietHoursField, QuietHoursModeField, QuietHoursFromField, QuietHoursUntilField} {
		if !fields[f] {
			t.Errorf("no vector for field %s", f)
		}
	}
	for _, c := range []ServerChange{ServerChangeQuietHoursOn, ServerChangeQuietHoursOff, ServerChangeQuietHoursScheduled} {
		if !notices[c] {
			t.Errorf("no vector gives notice %s", c)
		}
	}
}

func TestQuietHoursActiveRules(t *testing.T) {
	_, cases := loadSettingsVectors(t)
	modes := map[QuietHoursMode]bool{}
	seen := map[string]bool{}
	for _, v := range cases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		modes[v.Mode] = true
		q := QuietHours{Mode: v.Mode, From: v.From, Until: v.Until}
		if !q.Valid() {
			t.Errorf("%s: group %+v is not Valid", v.About, q)
			continue
		}
		if got := QuietHoursActive(q, v.Now); got != v.Active {
			t.Errorf("%s: QuietHoursActive = %v, want %v", v.About, got, v.Active)
		}
		got := QuietHoursChangesAt(q, v.Now)
		switch {
		case (got == nil) != (v.ChangesAt == nil):
			t.Errorf("%s: QuietHoursChangesAt = %v, want %v", v.About, got, v.ChangesAt)
		case got != nil && (!got.Equal(*v.ChangesAt) || got.Location() != time.UTC):
			t.Errorf("%s: QuietHoursChangesAt = %v, want %v", v.About, got, v.ChangesAt)
		}
		// The answer holds until changes_at, and the view says the same.
		if got != nil {
			if QuietHoursActive(q, got.Add(-time.Second)) != v.Active || QuietHoursActive(q, *got) == v.Active {
				t.Errorf("%s: the answer does not change at %v", v.About, got)
			}
		}
		view := NewSettingsResponse(3, Settings{AI: DefaultAISettings(), QuietHours: q, BatteryCare: DefaultBatteryCare(), Receptionist: DefaultReceptionist()}, v.Now)
		if view.QuietHours.Active != v.Active || view.QuietHours.Stored() != q || view.TimeZone != SettingsTimeZone {
			t.Errorf("%s: view %+v", v.About, view)
		}
		if fe := view.Validate(); fe != nil {
			t.Errorf("%s: view invalid: %v", v.About, fe)
		}
	}
	if len(cases) < 14 {
		t.Errorf("%d active vectors: the file lost coverage", len(cases))
	}
	for _, m := range AllQuietHoursModes {
		if !modes[m] {
			t.Errorf("no active vector for mode %s", m)
		}
	}
}

// TestQuietHoursChangesAtEveryMinute: for a wrapping and a daytime window,
// at every minute of a winter day, a summer day and both daylight-saving
// days, changes_at is the next whole minute at which the answer differs,
// and the answer is the same at every minute before it.
func TestQuietHoursChangesAtEveryMinute(t *testing.T) {
	loc := SettingsLocation()
	for _, q := range []QuietHours{
		{Mode: QuietHoursScheduled, From: "22:00", Until: "07:00"},
		{Mode: QuietHoursScheduled, From: "02:30", Until: "06:00"},
		{Mode: QuietHoursScheduled, From: "13:00", Until: "14:00"},
		{Mode: QuietHoursScheduled, From: "00:00", Until: "23:59"},
	} {
		for _, day := range []time.Time{
			time.Date(2026, 12, 14, 0, 0, 0, 0, loc),
			time.Date(2027, 7, 1, 0, 0, 0, 0, loc),
			time.Date(2027, 3, 28, 0, 0, 0, 0, loc),
			time.Date(2027, 10, 31, 0, 0, 0, 0, loc),
		} {
			for now := day; now.Before(day.Add(25 * time.Hour)); now = now.Add(7 * time.Minute) {
				active := QuietHoursActive(q, now.Add(17*time.Second))
				at := QuietHoursChangesAt(q, now.Add(17*time.Second))
				if at == nil || !at.After(now) || at.Sub(now) > 25*time.Hour || at.Second() != 0 {
					t.Fatalf("%+v at %v: changes_at %v", q, now, at)
				}
				for m := now.Add(time.Minute); m.Before(*at); m = m.Add(time.Minute) {
					if QuietHoursActive(q, m) != active {
						t.Fatalf("%+v at %v: changes at %v, before changes_at %v", q, now, m, at)
					}
				}
				if QuietHoursActive(q, *at) == active {
					t.Fatalf("%+v at %v: nothing changes at %v", q, now, at)
				}
			}
		}
	}
}

func TestQuietHoursEdges(t *testing.T) {
	now := time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)
	for _, q := range []QuietHours{
		{Mode: "sometimes", From: "22:00", Until: "07:00"},
		{Mode: QuietHoursScheduled, From: "7:00", Until: "08:00"},
		{Mode: QuietHoursScheduled, From: "07:00", Until: "07:00"},
		{Mode: QuietHoursScheduled, From: "", Until: "07:00"},
	} {
		if q.Valid() {
			t.Errorf("%+v is Valid", q)
		}
		// A broken group never keeps the phones from ringing.
		if QuietHoursActive(q, now) || QuietHoursChangesAt(q, now) != nil {
			t.Errorf("%+v applies", q)
		}
	}
	if d := DefaultQuietHours(); !d.Valid() || d.Mode != QuietHoursOff || d.From != "22:00" || d.Until != "07:00" {
		t.Errorf("defaults %+v", d)
	}
	if SettingsLocation().String() != "Europe/Amsterdam" || SettingsTimeZone != "Europe/Amsterdam" {
		t.Errorf("time zone %s", SettingsLocation())
	}
	for _, s := range []string{"00:00", "23:59", "07:30", "19:05"} {
		if _, ok := parseWallClock(s); !ok {
			t.Errorf("%q refused", s)
		}
	}
	for _, s := range []string{"", "0:00", "24:00", "23:60", "12:5", "12-00", "１２:００", "12:00 ", "+1:00", "1a:00"} {
		if _, ok := parseWallClock(s); ok {
			t.Errorf("%q accepted", s)
		}
	}
	if !containsValue(AllErrorCodes, ErrSettingsChanged) || ErrSettingsChanged.HTTPStatus() != 409 {
		t.Errorf("settings_changed must be a known 409 code")
	}
	if !containsValue(AllEventTypes, EventSettings) || !containsValue(DevicePaths, PathSettings) {
		t.Errorf("the settings event or path is not listed")
	}
	if b, _ := json.Marshal(SettingsEvent{Version: 5}); string(b) != string(mustCompactJSON(t, readFixture(t, "settings_event.json"))) {
		t.Errorf("settings event encodes as %s", b)
	}
}

// TestSettingsResponseFixtures: the default fixture is what a new server
// answers at any moment, and the scheduled one what a server with that
// group answers inside its window.
func TestSettingsResponseFixtures(t *testing.T) {
	for _, now := range []time.Time{
		time.Date(2026, 12, 14, 21, 30, 0, 0, time.UTC),
		time.Date(2033, 5, 18, 3, 33, 16, 0, time.UTC),
	} {
		b, err := json.Marshal(NewSettingsResponse(0, DefaultSettings(), now))
		if err != nil || string(b) != string(mustCompactJSON(t, readFixture(t, "settings_response_default.json"))) {
			t.Errorf("default response %s (%v)", b, err)
		}
	}
	q := QuietHours{Mode: QuietHoursScheduled, From: "22:30", Until: "07:00"}
	stored := Settings{AI: DefaultAISettings(), QuietHours: q, BatteryCare: BatteryCare{Enabled: true, LimitPercent: 85}, Transcripts: Transcripts{Enabled: true},
		Receptionist: Receptionist{Enabled: true, AnswerAfterS: 12, DuringQuietHours: false, Voice: DefaultReceptionistVoice}}
	// A service with an OpenAI key: the assistant is available.
	scheduled := NewSettingsResponse(4, stored, time.Date(2033, 5, 18, 3, 33, 16, 0, time.UTC))
	scheduled.Receptionist.Available = true
	b, err := json.Marshal(scheduled)
	if err != nil || string(b) != string(mustCompactJSON(t, readFixture(t, "settings_response.json"))) {
		t.Errorf("scheduled response %s (%v)", b, err)
	}
	if !reflect.DeepEqual(scheduled.Stored(), stored) || scheduled.Validate() != nil {
		t.Errorf("the view of %+v shows %+v", stored, scheduled.Stored())
	}
	// The fixture's request merges into its own change.
	var req PatchSettingsRequest
	if err := json.Unmarshal(readFixture(t, "settings_patch_request.json"), &req); err != nil {
		t.Fatal(err)
	}
	merged, fe := MergeSettings(stored, req)
	if fe != nil || merged.QuietHours.Mode != QuietHoursOn || merged.QuietHours.From != q.From || merged.QuietHours.Until != q.Until ||
		merged.BatteryCare != stored.BatteryCare || !reflect.DeepEqual(SettingsNotices(stored, merged), []ServerChange{ServerChangeQuietHoursOn}) {
		t.Errorf("fixture request: %+v %v", merged, fe)
	}
	// The battery care request changes only its group.
	var battery PatchSettingsRequest
	if err := json.Unmarshal(readFixture(t, "settings_patch_battery_care_request.json"), &battery); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(DefaultSettings(), battery)
	if fe != nil || battery.QuietHours != nil || merged.QuietHours != DefaultQuietHours() ||
		merged.BatteryCare != (BatteryCare{Enabled: true, LimitPercent: 85}) ||
		!reflect.DeepEqual(SettingsNotices(DefaultSettings(), merged), []ServerChange{ServerChangeBatteryCareOn}) {
		t.Errorf("battery care fixture request: %+v %v", merged, fe)
	}
	// So does the transcripts request.
	var transcripts PatchSettingsRequest
	if err := json.Unmarshal(readFixture(t, "settings_patch_transcripts_request.json"), &transcripts); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(DefaultSettings(), transcripts)
	if fe != nil || transcripts.QuietHours != nil || transcripts.BatteryCare != nil || merged.QuietHours != DefaultQuietHours() ||
		merged.BatteryCare != DefaultBatteryCare() || !merged.Transcripts.Enabled ||
		!reflect.DeepEqual(SettingsNotices(DefaultSettings(), merged), []ServerChange{ServerChangeTranscriptsOn}) {
		t.Errorf("transcripts fixture request: %+v %v", merged, fe)
	}
	if DefaultSettings().Transcripts.Enabled {
		t.Error("transcripts must be off by default")
	}
	// So does the receptionist request.
	var receptionist PatchSettingsRequest
	if err := json.Unmarshal(readFixture(t, "settings_patch_receptionist_request.json"), &receptionist); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(DefaultSettings(), receptionist)
	if fe != nil || receptionist.QuietHours != nil || receptionist.Transcripts != nil || merged.QuietHours != DefaultQuietHours() ||
		merged.Transcripts != DefaultTranscripts() ||
		merged.Receptionist != (Receptionist{Enabled: true, AnswerAfterS: 12, DuringQuietHours: true, Voice: DefaultReceptionistVoice,
			SpamToAssistant: true}) ||
		!reflect.DeepEqual(SettingsNotices(DefaultSettings(), merged), []ServerChange{ServerChangeReceptionistOn}) {
		t.Errorf("receptionist fixture request: %+v %v", merged, fe)
	}
	// The suspected spam request turns only spam_to_assistant off, and
	// tells the other phones nothing.
	var spam PatchSettingsRequest
	if err := json.Unmarshal(readFixture(t, "settings_patch_spam_request.json"), &spam); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(DefaultSettings(), spam)
	wantSpam := DefaultReceptionist()
	wantSpam.SpamToAssistant = false
	if fe != nil || spam.QuietHours != nil || spam.Transcripts != nil || merged.Receptionist != wantSpam ||
		len(SettingsNotices(DefaultSettings(), merged)) != 0 {
		t.Errorf("spam fixture request: %+v %v", merged, fe)
	}
	// A missing version stays distinguishable from version 0.
	var noVersion PatchSettingsRequest
	if err := json.Unmarshal([]byte(`{"quiet_hours":{"mode":"on"}}`), &noVersion); err != nil || noVersion.Version != nil {
		t.Errorf("missing version decoded as %v (%v)", noVersion.Version, err)
	}
	var zero PatchSettingsRequest
	if err := json.Unmarshal([]byte(`{"version":0,"quiet_hours":{}}`), &zero); err != nil || zero.Version == nil || *zero.Version != 0 || zero.QuietHours == nil {
		t.Errorf("version 0 decoded as %v (%v)", zero.Version, err)
	}
	// No group is the quiet hours' old 422; an empty group is its own.
	for body, field := range map[string]string{
		`{"version":4}`:                                                                QuietHoursField,
		`{"version":4,"quiet_hours":{}}`:                                               QuietHoursField,
		`{"version":4,"battery_care":{}}`:                                              BatteryCareField,
		`{"version":4,"transcripts":{}}`:                                               TranscriptsField,
		`{"version":4,"battery_care":{"limit_percent":1},"transcripts":{}}`:            BatteryCareLimitPercentField,
		`{"version":4,"battery_care":{"enabled":true},"transcripts":{}}`:               TranscriptsField,
		`{"version":4,"receptionist":{}}`:                                              ReceptionistField,
		`{"version":4,"transcripts":{"enabled":true},"receptionist":{}}`:               ReceptionistField,
		`{"version":4,"transcripts":{},"receptionist":{"answer_after_s":5}}`:           TranscriptsField,
		`{"version":4,"receptionist":{"answer_after_s":5}}`:                            ReceptionistAnswerAfterSField,
		`{"version":4,"quiet_hours":{"mode":"x"},"battery_care":{"limit_percent":1}}`:  QuietHoursModeField,
		`{"version":4,"quiet_hours":{"mode":"on"},"battery_care":{"limit_percent":1}}`: BatteryCareLimitPercentField,
	} {
		var r PatchSettingsRequest
		if err := json.Unmarshal([]byte(body), &r); err != nil {
			t.Fatal(err)
		}
		if _, fe := MergeSettings(stored, r); fe == nil || fe.Code != ErrInvalidField || fe.Field != field {
			t.Errorf("%s: %v, want %s", body, fe, field)
		}
	}
	// Both groups in one request: both merge, and both notices go out.
	var both PatchSettingsRequest
	if err := json.Unmarshal([]byte(`{"version":4,"quiet_hours":{"mode":"off"},"battery_care":{"enabled":false}}`), &both); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(stored, both)
	if fe != nil || merged.QuietHours.Mode != QuietHoursOff || merged.BatteryCare.Enabled || merged.BatteryCare.LimitPercent != 85 ||
		!reflect.DeepEqual(SettingsNotices(stored, merged), []ServerChange{ServerChangeQuietHoursOff, ServerChangeBatteryCareOff}) {
		t.Errorf("both groups: %+v %v", merged, fe)
	}
	// Every group in one request: each notice in group order.
	var all PatchSettingsRequest
	if err := json.Unmarshal([]byte(`{"version":4,"quiet_hours":{"mode":"off"},"battery_care":{"enabled":false},"transcripts":{"enabled":false},`+
		`"receptionist":{"enabled":false}}`), &all); err != nil {
		t.Fatal(err)
	}
	merged, fe = MergeSettings(stored, all)
	if fe != nil || merged.Transcripts.Enabled || merged.Receptionist.Enabled || !reflect.DeepEqual(SettingsNotices(stored, merged),
		[]ServerChange{ServerChangeQuietHoursOff, ServerChangeBatteryCareOff, ServerChangeTranscriptsOff, ServerChangeReceptionistOff}) {
		t.Errorf("every group: %+v %v", merged, fe)
	}
	// Strict decoding refuses a wrong type for enabled.
	for _, body := range []string{`{"enabled":"true"}`, `{"enabled":1}`} {
		var p TranscriptsPatch
		if json.Unmarshal([]byte(body), &p) == nil {
			t.Errorf("%s decoded", body)
		}
	}
	if n := SettingsNotices(stored, stored); len(n) != 0 {
		t.Errorf("no change gave notices %v", n)
	}

	// Validate refuses inconsistent views.
	good := NewSettingsResponse(4, stored, time.Date(2033, 5, 18, 3, 33, 16, 0, time.UTC))
	if !reflect.DeepEqual(good.Stored(), stored) {
		t.Errorf("stored %+v", good.Stored())
	}
	late := good.QuietHours.ChangesAt.Add(time.Hour)
	odd := good.QuietHours.ChangesAt.Add(time.Second)
	local := good.QuietHours.ChangesAt.In(SettingsLocation())
	for name, mutate := range map[string]func(*SettingsResponse){
		"negative version":    func(r *SettingsResponse) { r.Version = -1 },
		"other time zone":     func(r *SettingsResponse) { r.TimeZone = "UTC" },
		"bad mode":            func(r *SettingsResponse) { r.QuietHours.Mode = "sometimes" },
		"equal times":         func(r *SettingsResponse) { r.QuietHours.Until = r.QuietHours.From },
		"no changes_at":       func(r *SettingsResponse) { r.QuietHours.ChangesAt = nil },
		"wrong changes_at":    func(r *SettingsResponse) { r.QuietHours.ChangesAt = &late },
		"changes_at seconds":  func(r *SettingsResponse) { r.QuietHours.ChangesAt = &odd },
		"changes_at not UTC":  func(r *SettingsResponse) { r.QuietHours.ChangesAt = &local },
		"wrong active":        func(r *SettingsResponse) { r.QuietHours.Active = false },
		"changes_at while on": func(r *SettingsResponse) { r.QuietHours.Mode = QuietHoursOn },
		"battery limit 82":    func(r *SettingsResponse) { r.BatteryCare.LimitPercent = 82 },
		"no battery care":     func(r *SettingsResponse) { r.BatteryCare = BatteryCare{} },
		"receptionist at 9 s": func(r *SettingsResponse) { r.Receptionist.AnswerAfterS = 9 },
		"no receptionist":     func(r *SettingsResponse) { r.Receptionist = ReceptionistView{} },
		"no voice":            func(r *SettingsResponse) { r.Receptionist.Voice = "" },
		"unknown voice":       func(r *SettingsResponse) { r.Receptionist.Voice = "nl-nl-other-1" },
		"off but active": func(r *SettingsResponse) {
			r.QuietHours.Mode = QuietHoursOff
			r.QuietHours.ChangesAt = nil
		},
	} {
		r := good
		mutate(&r)
		if r.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	if fe := good.Validate(); fe != nil {
		t.Errorf("good view refused: %v", fe)
	}
}

// mustCompactJSON re-encodes a JSON document without spaces, keeping its key
// order.
func mustCompactJSON(t *testing.T, b []byte) []byte {
	t.Helper()
	var out bytes.Buffer
	if err := json.Compact(&out, b); err != nil {
		t.Fatal(err)
	}
	return out.Bytes()
}
