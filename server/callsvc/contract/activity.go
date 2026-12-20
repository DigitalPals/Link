package contract

import (
	"net/url"
	"strconv"
	"time"
)

// ---------------------------------------------------------------------------
// The activity log (GET /v1/activity)
//
// Link keeps a short log of what happened to it, newest first: changes to
// the shared settings, the Gateway, its remote commands and the phones,
// the line going down and coming back, the service starting and
// restarting, and the backups. Every enabled phone reads the same log. It
// holds fixed words, phone names and version numbers only: never a phone
// number, a text, a transcript, a token or a code. The server keeps the
// newest MaxActivityEvents.

// ActivityKind is what an activity event says happened.
type ActivityKind string

const (
	// The shared settings (PATCH /v1/settings): one event per group that
	// changed, by the phone that changed it. The names follow the
	// server.changed notices; *_changed is a change that leaves the switch
	// as it was (new quiet hours times while not scheduled, a new battery
	// limit, a new delay, quiet-hours choice or voice for the assistant).
	ActivityQuietHoursOn        ActivityKind = "quiet_hours_on"
	ActivityQuietHoursOff       ActivityKind = "quiet_hours_off"
	ActivityQuietHoursScheduled ActivityKind = "quiet_hours_scheduled"
	ActivityQuietHoursChanged   ActivityKind = "quiet_hours_changed"
	ActivityBatteryCareOn       ActivityKind = "battery_care_on"
	ActivityBatteryCareOff      ActivityKind = "battery_care_off"
	ActivityBatteryCareChanged  ActivityKind = "battery_care_changed"
	ActivityTranscriptsOn       ActivityKind = "transcripts_on"
	ActivityTranscriptsOff      ActivityKind = "transcripts_off"
	ActivityReceptionistOn      ActivityKind = "receptionist_on"
	ActivityReceptionistOff     ActivityKind = "receptionist_off"
	ActivityReceptionistChanged ActivityKind = "receptionist_changed"
	// The Link Gateway: what a gateway.changed notice announces (no by:
	// the Gateway listener doesn't say which phone), and a new Link
	// Gateway version on the paired Pixel (version, previous_version).
	ActivityGatewayPaired   ActivityKind = "gateway_paired"
	ActivityGatewayRemoved  ActivityKind = "gateway_removed"
	ActivityGatewayCallsOn  ActivityKind = "gateway_calls_on"
	ActivityGatewayCallsOff ActivityKind = "gateway_calls_off"
	ActivityGatewaySMSOn    ActivityKind = "gateway_sms_on"
	ActivityGatewaySMSOff   ActivityKind = "gateway_sms_off"
	ActivityGatewayUpdated  ActivityKind = "gateway_updated"
	// A call rang only on the Pixel, unanswered, and never reached Link:
	// the gateway.changed call_missed notice, recorded also during quiet
	// hours, when no push goes out.
	ActivityGatewayCallMissed ActivityKind = "gateway_call_missed"
	ActivityGatewayWarning    ActivityKind = "gateway_warning"
	ActivityGatewayRecovered  ActivityKind = "gateway_recovered"
	// A remote command to the Link Gateway (section 4.10) finished: done,
	// failed or expired (command, outcome unless it expired, by when Link
	// knows which phone asked).
	ActivityGatewayCommand ActivityKind = "gateway_command"
	// The line (line.status, section 5.3): issue.
	ActivityLineDown     ActivityKind = "line_down"
	ActivityLineRestored ActivityKind = "line_restored"
	// The phones (section 4.13): phone is the name of the phone the event
	// is about, by the phone that made the change (absent for the admin
	// socket and an admin-made code).
	ActivityPhoneAdded    ActivityKind = "phone_added"
	ActivityPhoneRemoved  ActivityKind = "phone_removed"
	ActivityPhoneDisabled ActivityKind = "phone_disabled"
	ActivityPhoneEnabled  ActivityKind = "phone_enabled"
	ActivityPhoneRenamed  ActivityKind = "phone_renamed" // phone is the new name
	// The call service: it started (version), and a phone asked for a
	// restart (target, by).
	ActivityServerStarted ActivityKind = "server_started"
	ActivityServerRestart ActivityKind = "server_restart"
	// A backup of the container was recorded (outcome).
	ActivityBackupOK     ActivityKind = "backup_ok"
	ActivityBackupFailed ActivityKind = "backup_failed"
)

// AllActivityKinds lists every ActivityKind.
var AllActivityKinds = []ActivityKind{
	ActivityQuietHoursOn, ActivityQuietHoursOff, ActivityQuietHoursScheduled, ActivityQuietHoursChanged,
	ActivityBatteryCareOn, ActivityBatteryCareOff, ActivityBatteryCareChanged,
	ActivityTranscriptsOn, ActivityTranscriptsOff,
	ActivityReceptionistOn, ActivityReceptionistOff, ActivityReceptionistChanged,
	ActivityGatewayPaired, ActivityGatewayRemoved, ActivityGatewayCallsOn, ActivityGatewayCallsOff,
	ActivityGatewaySMSOn, ActivityGatewaySMSOff, ActivityGatewayUpdated, ActivityGatewayCommand, ActivityGatewayCallMissed, ActivityGatewayWarning, ActivityGatewayRecovered,
	ActivityLineDown, ActivityLineRestored,
	ActivityPhoneAdded, ActivityPhoneRemoved, ActivityPhoneDisabled, ActivityPhoneEnabled, ActivityPhoneRenamed,
	ActivityServerStarted, ActivityServerRestart,
	ActivityBackupOK, ActivityBackupFailed,
}

// ActivityEvent is one entry of the activity log. ID is opaque: the app
// passes it back unchanged as ?before= for older events. Only the fields
// that go with the kind are set (activityFields).
type ActivityEvent struct {
	ID   string       `json:"id"`
	At   time.Time    `json:"at"`
	Kind ActivityKind `json:"kind"`
	// By is the name of the enabled phone that made the change, as it was
	// then; absent when the server itself did it (the admin socket, the
	// line watch, a start).
	By string `json:"by,omitempty"`
	// Phone is the name of the phone a phone_* event is about.
	Phone string `json:"phone,omitempty"`
	// Issue is the line issue of line_down and line_restored.
	Issue LineIssue `json:"issue,omitempty"`
	// Version is the call service's version (server_started) or the new
	// Link Gateway version (gateway_updated); PreviousVersion the Gateway
	// version before it.
	Version         string `json:"version,omitempty"`
	PreviousVersion string `json:"previous_version,omitempty"`
	// Target is what server_restart restarts.
	Target RestartTarget `json:"target,omitempty"`
	// Command is what gateway_command asked the Gateway.
	Command GatewayCommandKind `json:"command,omitempty"`
	// Outcome is the backup's outcome (backup_ok, backup_failed: a
	// BackupOutcome) or the Gateway command's (gateway_command: a
	// GatewayCommandOutcome, absent when it expired).
	Outcome ActivityOutcome `json:"outcome,omitempty"`
}

// ActivityOutcome is an event's outcome: a BackupOutcome or a
// GatewayCommandOutcome, by its kind.
type ActivityOutcome string

// AllActivityOutcomes lists every ActivityOutcome: the backup outcomes,
// then the Gateway command outcomes that aren't one.
var AllActivityOutcomes = func() []ActivityOutcome {
	var out []ActivityOutcome
	for _, o := range AllBackupOutcomes {
		out = append(out, ActivityOutcome(o))
	}
	for _, o := range AllGatewayCommandOutcomes {
		if !containsValue(out, ActivityOutcome(o)) {
			out = append(out, ActivityOutcome(o))
		}
	}
	return out
}()

// ActivityResponse is GET /v1/activity: newest first, at most the limit
// asked for. More says older events follow; the app asks for them with
// ?before= the last event's id.
type ActivityResponse struct {
	Events []ActivityEvent `json:"events"`
	More   bool            `json:"more"`
}

// Activity log limits and query parameters.
const (
	MaxActivityEvents    = 500
	DefaultActivityLimit = 50
	MaxActivityLimit     = 200
	ActivityParamLimit   = "limit"
	ActivityParamBefore  = "before"
	// maxActivityIDDigits bounds an id: a decimal sequence number.
	maxActivityIDDigits = 18
)

// ActivityQuery is the parsed query of GET /v1/activity. Before is 0 for
// the newest page.
type ActivityQuery struct {
	Limit  int
	Before int64
}

// ParseActivityQuery reads limit (1 to MaxActivityLimit, default
// DefaultActivityLimit) and before (an event id). An unknown parameter is
// bad_request; a bad value invalid_field on its name.
func ParseActivityQuery(q url.Values) (ActivityQuery, *FieldError) {
	for name := range q {
		if name != ActivityParamLimit && name != ActivityParamBefore {
			return ActivityQuery{}, &FieldError{Code: ErrBadRequest}
		}
	}
	out := ActivityQuery{Limit: DefaultActivityLimit}
	if vs, ok := q[ActivityParamLimit]; ok {
		if len(vs) != 1 || len(vs[0]) > 3 || !allDigits(vs[0]) {
			return ActivityQuery{}, fieldErr(ErrInvalidField, ActivityParamLimit)
		}
		n, err := strconv.Atoi(vs[0])
		if err != nil || n < 1 || n > MaxActivityLimit {
			return ActivityQuery{}, fieldErr(ErrInvalidField, ActivityParamLimit)
		}
		out.Limit = n
	}
	if vs, ok := q[ActivityParamBefore]; ok {
		if len(vs) != 1 {
			return ActivityQuery{}, fieldErr(ErrInvalidField, ActivityParamBefore)
		}
		n, ok := ParseActivityID(vs[0])
		if !ok {
			return ActivityQuery{}, fieldErr(ErrInvalidField, ActivityParamBefore)
		}
		out.Before = n
	}
	return out, nil
}

// ActivityID is the id of the n-th event (n from 1): its decimal form.
func ActivityID(n int64) string { return strconv.FormatInt(n, 10) }

// ParseActivityID reads an id ActivityID made.
func ParseActivityID(s string) (int64, bool) {
	if len(s) == 0 || len(s) > maxActivityIDDigits || !allDigits(s) || s[0] == '0' {
		return 0, false
	}
	n, err := strconv.ParseInt(s, 10, 64)
	return n, err == nil && n > 0
}

// activityField names the optional fields of an event.
type activityField uint8

const (
	fieldBy activityField = 1 << iota
	fieldPhone
	fieldIssue
	fieldVersion
	fieldPreviousVersion
	fieldTarget
	fieldOutcome
	fieldCommand
)

// activityFields gives the fields a kind requires and the ones it may
// have; every other field is absent.
func activityFields(k ActivityKind) (required, allowed activityField) {
	switch k {
	case ActivityGatewayPaired, ActivityGatewayRemoved, ActivityGatewayCallsOn, ActivityGatewayCallsOff,
		ActivityGatewaySMSOn, ActivityGatewaySMSOff, ActivityGatewayCallMissed, ActivityGatewayWarning, ActivityGatewayRecovered:
		return 0, 0
	case ActivityGatewayUpdated:
		return fieldVersion | fieldPreviousVersion, fieldVersion | fieldPreviousVersion
	case ActivityGatewayCommand:
		return fieldCommand, fieldCommand | fieldOutcome | fieldBy
	case ActivityLineDown, ActivityLineRestored:
		return fieldIssue, fieldIssue
	case ActivityPhoneAdded, ActivityPhoneRemoved, ActivityPhoneDisabled, ActivityPhoneEnabled, ActivityPhoneRenamed:
		return fieldPhone, fieldPhone | fieldBy
	case ActivityServerStarted:
		return fieldVersion, fieldVersion
	case ActivityServerRestart:
		return fieldTarget, fieldTarget | fieldBy
	case ActivityBackupOK, ActivityBackupFailed:
		return fieldOutcome, fieldOutcome
	}
	return 0, fieldBy // the settings
}

// Validate checks one event: a valid id and time, a known kind, exactly
// the fields its kind has, names as device names, versions as app
// versions, a Gateway command's kind and outcome as one, and the outcome
// that matches a backup kind.
func (ev ActivityEvent) Validate() *FieldError {
	if _, ok := ParseActivityID(ev.ID); !ok {
		return fieldErr(ErrInvalidField, "id")
	}
	if ev.At.IsZero() || ev.At.Location() != time.UTC || !ev.At.Equal(ev.At.Truncate(time.Second)) {
		return fieldErr(ErrInvalidField, "at")
	}
	if !containsValue(AllActivityKinds, ev.Kind) {
		return fieldErr(ErrInvalidField, "kind")
	}
	required, allowed := activityFields(ev.Kind)
	outcome := containsValue(AllBackupOutcomes, BackupOutcome(ev.Outcome))
	if ev.Kind == ActivityGatewayCommand {
		outcome = containsValue(AllGatewayCommandOutcomes, GatewayCommandOutcome(ev.Outcome))
	}
	checks := []struct {
		f     activityField
		name  string
		set   bool
		valid bool
	}{
		{fieldBy, "by", ev.By != "", validText(ev.By, MaxDeviceNameLength)},
		{fieldPhone, "phone", ev.Phone != "", validText(ev.Phone, MaxDeviceNameLength)},
		{fieldIssue, "issue", ev.Issue != "", containsValue(AllLineIssues, ev.Issue)},
		{fieldVersion, "version", ev.Version != "", validText(ev.Version, MaxAppVersionLength)},
		{fieldPreviousVersion, "previous_version", ev.PreviousVersion != "", validText(ev.PreviousVersion, MaxAppVersionLength)},
		{fieldTarget, "target", ev.Target != "", containsValue(AllRestartTargets, ev.Target)},
		{fieldOutcome, "outcome", ev.Outcome != "", outcome},
		{fieldCommand, "command", ev.Command != "", containsValue(AllGatewayCommandKinds, ev.Command)},
	}
	for _, c := range checks {
		switch {
		case c.set && allowed&c.f == 0, !c.set && required&c.f != 0, c.set && !c.valid:
			return fieldErr(ErrInvalidField, c.name)
		}
	}
	if ev.Kind == ActivityBackupOK && ev.Outcome != ActivityOutcome(BackupOK) ||
		ev.Kind == ActivityBackupFailed && ev.Outcome != ActivityOutcome(BackupFailed) {
		return fieldErr(ErrInvalidField, "outcome")
	}
	return nil
}

// Validate checks a page: at most MaxActivityLimit valid events, newest
// first (ids falling, times not rising).
func (r ActivityResponse) Validate() *FieldError {
	if r.Events == nil || len(r.Events) > MaxActivityLimit {
		return fieldErr(ErrInvalidField, "events")
	}
	for i, ev := range r.Events {
		if fe := ev.Validate(); fe != nil {
			return fieldErr(fe.Code, "events."+fe.Field)
		}
		if i > 0 {
			prev := r.Events[i-1]
			p, _ := ParseActivityID(prev.ID)
			n, _ := ParseActivityID(ev.ID)
			if n >= p || ev.At.After(prev.At) {
				return fieldErr(ErrInvalidField, "events")
			}
		}
	}
	return nil
}

// SettingsActivity lists the activity kinds of a settings change from
// before to after: one per group that changed, in the order of the
// groups. Quiet hours: a new mode gives its _on, _off or _scheduled;
// new times give quiet_hours_scheduled while scheduled and
// quiet_hours_changed otherwise. Battery care and the receptionist: a
// new switch gives _on or _off, any other change _changed. Transcripts:
// _on or _off.
func SettingsActivity(before, after Settings) []ActivityKind {
	var out []ActivityKind
	switch bq, aq := before.QuietHours, after.QuietHours; {
	case bq == aq:
	case bq.Mode != aq.Mode && aq.Mode == QuietHoursOn:
		out = append(out, ActivityQuietHoursOn)
	case bq.Mode != aq.Mode && aq.Mode == QuietHoursOff:
		out = append(out, ActivityQuietHoursOff)
	case aq.Mode == QuietHoursScheduled:
		out = append(out, ActivityQuietHoursScheduled)
	default:
		out = append(out, ActivityQuietHoursChanged)
	}
	out = appendSwitchActivity(out, before.BatteryCare != after.BatteryCare, before.BatteryCare.Enabled, after.BatteryCare.Enabled,
		ActivityBatteryCareOn, ActivityBatteryCareOff, ActivityBatteryCareChanged)
	out = appendSwitchActivity(out, before.Transcripts != after.Transcripts, before.Transcripts.Enabled, after.Transcripts.Enabled,
		ActivityTranscriptsOn, ActivityTranscriptsOff, ActivityTranscriptsOn)
	out = appendSwitchActivity(out, before.Receptionist != after.Receptionist, before.Receptionist.Enabled, after.Receptionist.Enabled,
		ActivityReceptionistOn, ActivityReceptionistOff, ActivityReceptionistChanged)
	return out
}

func appendSwitchActivity(out []ActivityKind, changed, was, is bool, on, off, other ActivityKind) []ActivityKind {
	switch {
	case !changed:
		return out
	case was != is && is:
		return append(out, on)
	case was != is:
		return append(out, off)
	}
	return append(out, other)
}

// GatewayActivity is the activity kind of a gateway.changed notice.
func GatewayActivity(change GatewayChange) (ActivityKind, bool) {
	switch change {
	case GatewayChangePaired:
		return ActivityGatewayPaired, true
	case GatewayChangeRemoved:
		return ActivityGatewayRemoved, true
	case GatewayChangeCallsOn:
		return ActivityGatewayCallsOn, true
	case GatewayChangeCallsOff:
		return ActivityGatewayCallsOff, true
	case GatewayChangeSMSOn:
		return ActivityGatewaySMSOn, true
	case GatewayChangeSMSOff:
		return ActivityGatewaySMSOff, true
	case GatewayChangeWarning:
		return ActivityGatewayWarning, true
	case GatewayChangeRecovered:
		return ActivityGatewayRecovered, true
	case GatewayChangeCallMissed:
		return ActivityGatewayCallMissed, true
	}
	return "", false
}
