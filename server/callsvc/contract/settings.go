package contract

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"slices"
	"time"
	_ "time/tzdata" // SettingsTimeZone loads without the system's zoneinfo
)

// ---------------------------------------------------------------------------
// Settings (GET/PATCH /v1/settings)
//
// Settings are one document on the server, shared by every enabled device,
// with one version that counts its changes. It holds groups: quiet_hours,
// battery_care, transcripts, receptionist and ai today; later features add
// their own groups to the same document.
//
// GET returns the document at the moment of the request. PATCH carries the
// version the phone last saw and only the fields it changes, in one or
// more groups:
//
//   - a missing or null version is invalid_field, field "version";
//   - a version that differs from the stored one is 409 settings_changed and
//     changes nothing: the phone reloads with GET, applies its one change
//     again and sends it once more;
//   - the fields are merged into the stored groups with MergeSettings (422
//     with a field on failure; a PATCH without any group is invalid_field
//     "quiet_hours", as before battery_care existed);
//   - the version becomes the stored version + 1 only when the merged
//     document differs from the stored one; an identical PATCH returns 200
//     with the same version, and sends no event and no notice;
//   - after a change every open event stream (every device, the sender's
//     too) gets EventSettings with SettingsEvent{Version}, and every other
//     enabled phone gets one server.changed push for each value
//     SettingsNotices gives.
//
// A server that was never changed answers version 0 with the defaults
// (DefaultSettings). The vectors in testdata/settings_rules.json fix the
// quiet hours for the Kotlin and Swift ports (patch_cases) and for the Go
// server (active_cases); testdata/battery_care_rules.json,
// testdata/transcripts_rules.json and testdata/receptionist_rules.json fix
// the battery care, transcripts and receptionist groups.

// SettingsTimeZone is the time zone of every wall-clock time in the
// settings. The binary embeds its rules (time/tzdata).
const SettingsTimeZone = "Europe/Amsterdam"

// settingsLocation is SettingsTimeZone, loaded once.
var settingsLocation = func() *time.Location {
	loc, err := time.LoadLocation(SettingsTimeZone)
	if err != nil {
		panic(fmt.Sprintf("contract: load %s: %v", SettingsTimeZone, err))
	}
	return loc
}()

// SettingsLocation returns SettingsTimeZone as a *time.Location.
func SettingsLocation() *time.Location { return settingsLocation }

// QuietHoursMode says when quiet hours apply.
type QuietHoursMode string

const (
	// QuietHoursOff: never (the default).
	QuietHoursOff QuietHoursMode = "off"
	// QuietHoursOn: always, until the mode changes.
	QuietHoursOn QuietHoursMode = "on"
	// QuietHoursScheduled: every day from From until Until.
	QuietHoursScheduled QuietHoursMode = "scheduled"
)

// AllQuietHoursModes lists every QuietHoursMode.
var AllQuietHoursModes = []QuietHoursMode{QuietHoursOff, QuietHoursOn, QuietHoursScheduled}

// The default quiet hours: off, with the schedule 22:00 to 07:00 ready.
const (
	DefaultQuietHoursFrom  = "22:00"
	DefaultQuietHoursUntil = "07:00"
)

// Fields of a 422 in PATCH /v1/settings.
const (
	SettingsVersionField         = "version"
	QuietHoursField              = "quiet_hours"
	QuietHoursModeField          = "quiet_hours.mode"
	QuietHoursFromField          = "quiet_hours.from"
	QuietHoursUntilField         = "quiet_hours.until"
	BatteryCareField             = "battery_care"
	BatteryCareLimitPercentField = "battery_care.limit_percent"
)

// QuietHours is the stored quiet hours group. From and Until are "HH:MM"
// wall-clock times in SettingsTimeZone; they are kept when the mode
// changes, so turning the schedule off and on again keeps its times.
type QuietHours struct {
	Mode  QuietHoursMode `json:"mode"`
	From  string         `json:"from"`
	Until string         `json:"until"`
}

// DefaultQuietHours is the group of a server that was never changed.
func DefaultQuietHours() QuietHours {
	return QuietHours{Mode: QuietHoursOff, From: DefaultQuietHoursFrom, Until: DefaultQuietHoursUntil}
}

// Valid reports whether q is a group MergeQuietHours could have stored: a
// known mode, two valid times, and From different from Until.
func (q QuietHours) Valid() bool {
	from, okFrom := parseWallClock(q.From)
	until, okUntil := parseWallClock(q.Until)
	return containsValue(AllQuietHoursModes, q.Mode) && okFrom && okUntil && from != until
}

// QuietHoursView is the quiet_hours group of GET /v1/settings: the stored
// group plus whether quiet hours apply now (Active) and, only while the
// mode is scheduled, the next instant Active changes (ChangesAt, RFC 3339
// UTC).
type QuietHoursView struct {
	Mode      QuietHoursMode `json:"mode"`
	From      string         `json:"from"`
	Until     string         `json:"until"`
	Active    bool           `json:"active"`
	ChangesAt *time.Time     `json:"changes_at,omitempty"`
}

// SettingsResponse is GET /v1/settings and the 200 answer to PATCH.
// TimeZone is always SettingsTimeZone; it, Active, ChangesAt and the
// receptionist's Available are read-only. An older server sends no
// battery_care, no transcripts or no receptionist: the apps then hide that
// group's controls.
type SettingsResponse struct {
	Version      int64            `json:"version"`
	TimeZone     string           `json:"time_zone"`
	QuietHours   QuietHoursView   `json:"quiet_hours"`
	BatteryCare  BatteryCare      `json:"battery_care"`
	Transcripts  Transcripts      `json:"transcripts"`
	Receptionist ReceptionistView `json:"receptionist"`
	AI           AISettings       `json:"ai"`
}

// Settings is the stored document without its version: every group.
type Settings struct {
	QuietHours   QuietHours
	BatteryCare  BatteryCare
	Transcripts  Transcripts
	Receptionist Receptionist
	AI           AISettings
}

// DefaultSettings is the document of a server that was never changed.
func DefaultSettings() Settings {
	return Settings{QuietHours: DefaultQuietHours(), BatteryCare: DefaultBatteryCare(), Transcripts: DefaultTranscripts(),
		Receptionist: DefaultReceptionist(), AI: DefaultAISettings()}
}

// Valid reports whether every group is one MergeSettings could have stored.
func (s Settings) Valid() bool {
	return s.QuietHours.Valid() && s.BatteryCare.Valid() && s.Transcripts.Valid() && s.Receptionist.Valid() && s.AI.ValidateStored() == nil
}

// NewSettingsResponse is the GET body for the stored version and settings
// at now. The receptionist's Available is false: the service sets it to
// whether it can run the assistant (ReceptionistView).
func NewSettingsResponse(version int64, s Settings, now time.Time) SettingsResponse {
	q := s.QuietHours
	s.AI.KnownNumbers = slices.Clone(s.AI.KnownNumbers)
	return SettingsResponse{
		Version:  version,
		TimeZone: SettingsTimeZone,
		QuietHours: QuietHoursView{
			Mode:      q.Mode,
			From:      q.From,
			Until:     q.Until,
			Active:    QuietHoursActive(q, now),
			ChangesAt: QuietHoursChangesAt(q, now),
		},
		BatteryCare:  s.BatteryCare,
		Transcripts:  s.Transcripts,
		Receptionist: NewReceptionistView(s.Receptionist, false),
		AI:           s.AI,
	}
}

// Stored returns the stored settings the response shows.
func (r SettingsResponse) Stored() Settings {
	return Settings{QuietHours: r.QuietHours.Stored(), BatteryCare: r.BatteryCare, Transcripts: r.Transcripts,
		Receptionist: r.Receptionist.Stored(), AI: r.AI}
}

// Stored returns the stored group the view shows.
func (v QuietHoursView) Stored() QuietHours {
	return QuietHours{Mode: v.Mode, From: v.From, Until: v.Until}
}

// Validate checks a SettingsResponse's internal consistency: the time
// zone, valid groups, changes_at exactly while scheduled (whole minutes,
// UTC), and that Active really changes at changes_at.
func (r SettingsResponse) Validate() *FieldError {
	if r.Version < 0 {
		return fieldErr(ErrInvalidField, SettingsVersionField)
	}
	if r.TimeZone != SettingsTimeZone {
		return fieldErr(ErrInvalidField, "time_zone")
	}
	q := r.QuietHours.Stored()
	if !q.Valid() {
		return fieldErr(ErrInvalidField, QuietHoursField)
	}
	if !r.BatteryCare.Valid() {
		return fieldErr(ErrInvalidField, BatteryCareField)
	}
	if !r.Transcripts.Valid() {
		return fieldErr(ErrInvalidField, TranscriptsField)
	}
	if !r.Receptionist.Stored().Valid() {
		return fieldErr(ErrInvalidField, ReceptionistField)
	}
	if fe := r.AI.ValidateStored(); fe != nil {
		return fe
	}
	at := r.QuietHours.ChangesAt
	if (q.Mode == QuietHoursScheduled) != (at != nil) {
		return fieldErr(ErrInvalidField, "quiet_hours.changes_at")
	}
	switch {
	case q.Mode == QuietHoursOn && !r.QuietHours.Active, q.Mode == QuietHoursOff && r.QuietHours.Active:
		return fieldErr(ErrInvalidField, "quiet_hours.active")
	case at != nil:
		if at.Location() != time.UTC || !at.Equal(at.Truncate(time.Minute)) ||
			QuietHoursActive(q, at.Add(-time.Second)) != r.QuietHours.Active || QuietHoursActive(q, *at) == r.QuietHours.Active {
			return fieldErr(ErrInvalidField, "quiet_hours.changes_at")
		}
	}
	return nil
}

// QuietHoursPatch is the quiet_hours object of PATCH /v1/settings: only the
// fields the phone changes. An absent field keeps the stored one.
type QuietHoursPatch struct {
	Mode  *string `json:"mode,omitempty"`
	From  *string `json:"from,omitempty"`
	Until *string `json:"until,omitempty"`
}

// PatchSettingsRequest is PATCH /v1/settings: the version the phone last
// saw (from GET, a PATCH answer or a settings event) and the fields it
// changes, in one or more groups. The version and at least one group are
// required; a missing one is a 422, not a 400. An app sends only the group
// it changes.
type PatchSettingsRequest struct {
	Version      *int64             `json:"version"`
	QuietHours   *QuietHoursPatch   `json:"quiet_hours,omitempty"`
	BatteryCare  *BatteryCarePatch  `json:"battery_care,omitempty"`
	Transcripts  *TranscriptsPatch  `json:"transcripts,omitempty"`
	Receptionist *ReceptionistPatch `json:"receptionist,omitempty"`
	AI           *AISettingsPatch   `json:"ai,omitempty"`
}

// UnmarshalJSON decodes the request strictly: an unknown field, or one sent
// twice, is an error (400 bad_request), and so is a null receptionist,
// like its null fields (ReceptionistPatch). A null quiet_hours,
// battery_care or transcripts still counts as absent, as before.
func (r *PatchSettingsRequest) UnmarshalJSON(raw []byte) error {
	fields, err := strictMembers(raw)
	if err != nil {
		return err
	}
	if v, ok := fields[foldName("receptionist")]; ok && isJSONNull(v) {
		return errNullReceptionist
	}
	if v, ok := fields[foldName("ai")]; ok && isJSONNull(v) {
		return errNullAI
	}
	type plain PatchSettingsRequest
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var out plain
	if err := dec.Decode(&out); err != nil {
		return err
	}
	*r = PatchSettingsRequest(out)
	return nil
}

var errNullReceptionist = errors.New("receptionist is null")

// MergeSettings merges a PATCH's groups into the stored settings and
// checks the result. Without any group it is invalid_field "quiet_hours"
// (MergeQuietHours with no patch). Otherwise quiet_hours is merged first
// when present (MergeQuietHours), then battery_care when present
// (MergeBatteryCare), then transcripts when present (MergeTranscripts),
// then receptionist and ai when present; the first failure is
// the answer. An absent group is kept as stored.
func MergeSettings(stored Settings, req PatchSettingsRequest) (Settings, *FieldError) {
	if req.QuietHours == nil && req.BatteryCare == nil && req.Transcripts == nil && req.Receptionist == nil && req.AI == nil {
		return Settings{}, fieldErr(ErrInvalidField, QuietHoursField)
	}
	merged := stored
	if req.QuietHours != nil {
		q, fe := MergeQuietHours(stored.QuietHours, req.QuietHours)
		if fe != nil {
			return Settings{}, fe
		}
		merged.QuietHours = q
	}
	if req.BatteryCare != nil {
		b, fe := MergeBatteryCare(stored.BatteryCare, req.BatteryCare)
		if fe != nil {
			return Settings{}, fe
		}
		merged.BatteryCare = b
	}
	if req.Transcripts != nil {
		tr, fe := MergeTranscripts(stored.Transcripts, req.Transcripts)
		if fe != nil {
			return Settings{}, fe
		}
		merged.Transcripts = tr
	}
	if req.Receptionist != nil {
		rc, fe := MergeReceptionist(stored.Receptionist, req.Receptionist)
		if fe != nil {
			return Settings{}, fe
		}
		merged.Receptionist = rc
	}
	if req.AI != nil {
		a, fe := stored.AI.Merge(*req.AI)
		if fe != nil {
			return Settings{}, fe
		}
		merged.AI = a
	}
	return merged, nil
}

// SettingsNotices lists the server_change values the other phones are told
// about when the stored settings change from before to after: the quiet
// hours notice, then the battery care notice, then the transcripts
// notice, then the receptionist notice, each only when it gives one.
// Empty when nothing worth a notice changed.
func SettingsNotices(before, after Settings) []ServerChange {
	var out []ServerChange
	if n := QuietHoursNotice(before.QuietHours, after.QuietHours); n != "" {
		out = append(out, n)
	}
	if n := BatteryCareNotice(before.BatteryCare, after.BatteryCare); n != "" {
		out = append(out, n)
	}
	if n := TranscriptsNotice(before.Transcripts, after.Transcripts); n != "" {
		out = append(out, n)
	}
	if n := ReceptionistNotice(before.Receptionist, after.Receptionist); n != "" {
		out = append(out, n)
	}
	if !reflect.DeepEqual(before.AI, after.AI) {
		out = append(out, ServerChangeAISettings)
	}
	return out
}

// SettingsEvent is the data of the settings event, sent to every open event
// stream after the settings changed. The phone reloads with GET when
// Version is not the one it holds.
type SettingsEvent struct {
	Version int64 `json:"version"`
}

// MergeQuietHours merges a PATCH's quiet_hours into the stored group and
// checks the result. The checks, in this order, each invalid_field (422):
//
//  1. no quiet_hours, or one without any field: "quiet_hours";
//  2. a mode other than off, on or scheduled: "quiet_hours.mode";
//  3. a from that isn't "HH:MM" from 00:00 to 23:59: "quiet_hours.from";
//  4. the same for until: "quiet_hours.until";
//  5. a merged from equal to the merged until: "quiet_hours.until".
//
// A present field replaces the stored one; an absent one is kept.
func MergeQuietHours(stored QuietHours, patch *QuietHoursPatch) (QuietHours, *FieldError) {
	if patch == nil || (patch.Mode == nil && patch.From == nil && patch.Until == nil) {
		return QuietHours{}, fieldErr(ErrInvalidField, QuietHoursField)
	}
	merged := stored
	if patch.Mode != nil {
		m := QuietHoursMode(*patch.Mode)
		if !containsValue(AllQuietHoursModes, m) {
			return QuietHours{}, fieldErr(ErrInvalidField, QuietHoursModeField)
		}
		merged.Mode = m
	}
	if patch.From != nil {
		if _, ok := parseWallClock(*patch.From); !ok {
			return QuietHours{}, fieldErr(ErrInvalidField, QuietHoursFromField)
		}
		merged.From = *patch.From
	}
	if patch.Until != nil {
		if _, ok := parseWallClock(*patch.Until); !ok {
			return QuietHours{}, fieldErr(ErrInvalidField, QuietHoursUntilField)
		}
		merged.Until = *patch.Until
	}
	if merged.From == merged.Until {
		return QuietHours{}, fieldErr(ErrInvalidField, QuietHoursUntilField)
	}
	return merged, nil
}

// QuietHoursNotice is the server_change the other phones are told about
// when the stored quiet hours change from before to after, or "" for none: a new
// mode gives quiet_hours_on, quiet_hours_off or quiet_hours_scheduled; new
// times while the mode stays scheduled give quiet_hours_scheduled; anything
// else (no change, or new times while off or on) gives none.
func QuietHoursNotice(before, after QuietHours) ServerChange {
	switch {
	case before.Mode != after.Mode:
		switch after.Mode {
		case QuietHoursOn:
			return ServerChangeQuietHoursOn
		case QuietHoursOff:
			return ServerChangeQuietHoursOff
		case QuietHoursScheduled:
			return ServerChangeQuietHoursScheduled
		}
	case after.Mode == QuietHoursScheduled && (before.From != after.From || before.Until != after.Until):
		return ServerChangeQuietHoursScheduled
	}
	return ""
}

// QuietHoursActive reports whether quiet hours apply at now: always when
// on, never when off, and when scheduled while the wall-clock time in
// SettingsTimeZone is in [From, Until), wrapping past midnight when From is
// later than Until. Around a daylight-saving change the wall clock decides:
// a time inside the skipped hour takes effect when the clock jumps past it,
// and the repeated hour counts twice. A group that isn't Valid never
// applies, so the phones ring.
func QuietHoursActive(q QuietHours, now time.Time) bool {
	switch q.Mode {
	case QuietHoursOn:
		return true
	case QuietHoursScheduled:
		from, okFrom := parseWallClock(q.From)
		until, okUntil := parseWallClock(q.Until)
		if !okFrom || !okUntil || from == until {
			return false
		}
		local := now.In(settingsLocation)
		m := local.Hour()*60 + local.Minute()
		if from < until {
			return from <= m && m < until
		}
		return m >= from || m < until
	}
	return false
}

// quietHoursScanLimit bounds QuietHoursChangesAt's search: a scheduled
// group changes at least twice a day, so two days and a daylight-saving
// hour always hold the next change.
const quietHoursScanLimit = 2*24*60 + 60

// QuietHoursChangesAt is the first instant after now at which
// QuietHoursActive gives another answer, in UTC; nil unless the mode is
// scheduled (and the group Valid). The answer can change only on a whole
// minute, because SettingsTimeZone's offsets are whole hours, so it scans
// the minutes after now, at most quietHoursScanLimit of them.
func QuietHoursChangesAt(q QuietHours, now time.Time) *time.Time {
	if q.Mode != QuietHoursScheduled || !q.Valid() {
		return nil
	}
	active := QuietHoursActive(q, now)
	t := now.UTC().Truncate(time.Minute)
	for i := 0; i < quietHoursScanLimit; i++ {
		t = t.Add(time.Minute)
		if QuietHoursActive(q, t) != active {
			return &t
		}
	}
	return nil
}

// parseWallClock reads "HH:MM" (exactly two digits, a colon and two
// digits, 00:00 to 23:59) as minutes after midnight.
func parseWallClock(s string) (int, bool) {
	if len(s) != 5 || s[2] != ':' {
		return 0, false
	}
	for _, i := range []int{0, 1, 3, 4} {
		if s[i] < '0' || s[i] > '9' {
			return 0, false
		}
	}
	h := int(s[0]-'0')*10 + int(s[1]-'0')
	m := int(s[3]-'0')*10 + int(s[4]-'0')
	if h > 23 || m > 59 {
		return 0, false
	}
	return h*60 + m, true
}

// ---------------------------------------------------------------------------
// The server.changed notice

// ServerChange is what a server.changed push announces (section 5.5): a
// shared setting, or the enrolled phones, changed.
type ServerChange string

const (
	ServerChangeQuietHoursOn        ServerChange = "quiet_hours_on"        // quiet hours turned on
	ServerChangeQuietHoursOff       ServerChange = "quiet_hours_off"       // quiet hours turned off
	ServerChangeQuietHoursScheduled ServerChange = "quiet_hours_scheduled" // quiet hours scheduled, or the schedule's times changed
	ServerChangeBatteryCareOn       ServerChange = "battery_care_on"       // battery care turned on, or its limit changed while on
	ServerChangeBatteryCareOff      ServerChange = "battery_care_off"      // battery care turned off
	ServerChangeTranscriptsOn       ServerChange = "transcripts_on"        // transcripts turned on
	ServerChangeTranscriptsOff      ServerChange = "transcripts_off"       // transcripts turned off
	ServerChangeReceptionistOn      ServerChange = "receptionist_on"       // the receptionist turned on, or its delay or quiet-hours choice changed while on
	ServerChangeReceptionistOff     ServerChange = "receptionist_off"      // the receptionist turned off
	// The phones (section 4.13). These go to every enabled phone except the
	// one that acted, and phone_disabled and phone_removed also to the
	// phone they are about.
	ServerChangePhoneAdded            ServerChange = "phone_added"             // a phone enrolled, with any code
	ServerChangePhoneDisabled         ServerChange = "phone_disabled"          // a phone was disabled from an app
	ServerChangePhoneEnabled          ServerChange = "phone_enabled"           // a disabled phone was enabled again from an app
	ServerChangePhoneRemoved          ServerChange = "phone_removed"           // a phone was removed from an app
	ServerChangeEnrollmentCodeCreated ServerChange = "enrollment_code_created" // an app made a code to add a phone
	// The server (section 4.17): another phone restarted the call service
	// or Asterisk. It goes to every enabled phone except the one that asked.
	ServerChangeServerRestart        ServerChange = "server_restart"
	ServerChangeOpenAIUnavailable    ServerChange = "openai_unavailable"
	ServerChangeTranscriptionStalled ServerChange = "transcription_stalled"
	ServerChangeSummariesFailing     ServerChange = "summaries_failing"
	ServerChangeBudgetWarning        ServerChange = "budget_warning"
	ServerChangeAISettings           ServerChange = "ai_settings"
)

// AllServerChanges lists every ServerChange.
var AllServerChanges = []ServerChange{
	ServerChangeQuietHoursOn, ServerChangeQuietHoursOff, ServerChangeQuietHoursScheduled,
	ServerChangeBatteryCareOn, ServerChangeBatteryCareOff,
	ServerChangeTranscriptsOn, ServerChangeTranscriptsOff,
	ServerChangeReceptionistOn, ServerChangeReceptionistOff,
	ServerChangePhoneAdded, ServerChangePhoneDisabled, ServerChangePhoneEnabled, ServerChangePhoneRemoved,
	ServerChangeEnrollmentCodeCreated,
	ServerChangeServerRestart,
	ServerChangeOpenAIUnavailable,
	ServerChangeTranscriptionStalled,
	ServerChangeSummariesFailing,
	ServerChangeBudgetWarning,
	ServerChangeAISettings,
}

// ServerPushTTL is how long a server.changed push may wait for an offline
// phone.
const ServerPushTTL = time.Hour

// ServerAlertText is the notification text of a server.changed push: the
// server puts it in the APNs alert, and the Android app shows the same
// words for the FCM data push. Both apps must keep these strings identical.
// The texts are fixed: never a phone's name or anything a person typed.
// The phone texts read right on every phone that gets them, the one they
// are about included.
func ServerAlertText(change ServerChange) (title, body string) {
	switch change {
	case ServerChangeQuietHoursOn:
		return "Quiet hours on", "Changed on another phone. Calls are silenced unless you allow Favourites."
	case ServerChangeQuietHoursScheduled:
		return "Quiet hours scheduled", "Changed on another phone. During quiet hours, only allowed Favourites can ring."
	case ServerChangeQuietHoursOff:
		return "Quiet hours off", "Changed on another phone. Your phones ring again."
	case ServerChangeBatteryCareOn:
		return "Battery care on", "Changed on another phone. The Pixel gateway stops charging at the set level to keep its battery healthy."
	case ServerChangeBatteryCareOff:
		return "Battery care off", "Changed on another phone. The Pixel gateway charges to 100% again."
	case ServerChangeTranscriptsOn:
		return "Transcripts on", "Changed on another phone. Calls are now recorded, transcribed and summarised at home, and the audio is deleted afterwards."
	case ServerChangeTranscriptsOff:
		return "Transcripts off", "Changed on another phone. Calls are no longer recorded or transcribed."
	case ServerChangeReceptionistOn:
		return "Assistant on", "Changed on another phone. The assistant answers calls you don't pick up and takes a message."
	case ServerChangeReceptionistOff:
		return "Assistant off", "Changed on another phone. Calls you don't pick up go to voicemail again."
	case ServerChangePhoneAdded:
		return "Phone added", "A new phone can now use Link. If you didn't add it, remove it in Settings › Phones."
	case ServerChangePhoneDisabled:
		return "Phone disabled", "Changed on another phone. A phone was disabled and can't use Link until it is enabled again."
	case ServerChangePhoneEnabled:
		return "Phone enabled", "Changed on another phone. A disabled phone can use Link again."
	case ServerChangePhoneRemoved:
		return "Phone removed", "Changed on another phone. A removed phone must pair again to use Link."
	case ServerChangeEnrollmentCodeCreated:
		return "Code to add a phone", "Made on another phone. For the next 10 minutes it can add a phone to Link at home."
	case ServerChangeOpenAIUnavailable:
		return "Assistant unavailable", "Link could not reach OpenAI. Check the assistant in Link."
	case ServerChangeTranscriptionStalled:
		return "Check transcription", "The AI worker may be offline or falling behind. Check Link AI."
	case ServerChangeSummariesFailing:
		return "Summaries delayed", "Several attempts to summarise a call failed. Check the AI worker."
	case ServerChangeBudgetWarning:
		return "OpenAI budget warning", "Estimated usage has reached 80% of your monthly budget."
	case ServerChangeAISettings:
		return "Assistant settings changed", "Another phone changed call rules, retention or cost settings."
	case ServerChangeServerRestart:
		return "Link server restarting", "Restarted from another phone. Calls and texts can pause for up to a minute."
	}
	return "", ""
}
