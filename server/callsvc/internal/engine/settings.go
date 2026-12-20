package engine

import (
	"reflect"
	"slices"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// settingsChangedMessage is the message of the 409 settings_changed answer
// (fixture error_settings_changed.json).
const settingsChangedMessage = "the settings changed on another device: reload them and make the change again"

// Settings returns the shared settings as they stand now: the stored
// version and quiet hours, whether quiet hours apply at this moment and
// when that next changes, and whether the assistant can answer
// (receptionist.available, AssistantReady). Every enabled device sees the
// same document (AuthenticateDevice has already refused revoked and
// disabled devices).
func (e *Engine) Settings() contract.SettingsResponse {
	now := e.now()
	e.mu.RLock()
	resp := e.state.Settings.Response(now)
	e.mu.RUnlock()
	resp.Receptionist.Available = e.AssistantReady()
	return resp
}

// PatchSettings changes fields of the shared settings for deviceID (see
// contract/settings.go for the rules), in this order:
//
//   - a missing version is invalid_field on "version" (422);
//   - a version other than the stored one is settings_changed (409) and
//     changes nothing;
//   - the groups sent (quiet_hours, battery_care, transcripts,
//     receptionist, ai) are merged and checked
//     with contract.MergeSettings (422 with a field);
//   - a merge that changes nothing returns the stored settings and
//     version, with no write, no event and no notice;
//   - a change is saved with the version + 1 before the answer (undone
//     and 500 when the save fails). Then every enabled device's open
//     streams get the settings event, every other enabled phone one
//     server.changed push for each notice contract.SettingsNotices gives,
//     and a new battery care reaches the Gateway's next challenge.
//
// Logs carry versions, modes, the battery care switch and level, the
// transcripts switch, the receptionist's switch, delay and quiet-hours
// choice, the names of any changed AI settings fields (never selected
// numbers or personal values), and the notices; the quiet hours' times are
// settings, not personal data, but they are not logged either.
func (e *Engine) PatchSettings(deviceID contract.DeviceID, req contract.PatchSettingsRequest) (contract.SettingsResponse, *APIError) {
	now := e.now()
	e.mu.Lock()
	resp, notices, targets, apiErr := e.patchSettingsLocked(deviceID, req, now)
	e.mu.Unlock()
	if apiErr == nil {
		resp.Receptionist.Available = e.AssistantReady()
	}
	if apiErr != nil || len(notices) == 0 {
		return resp, apiErr
	}
	// The notices go to the other phones only: the one that made the
	// change knows. They never wait for delivery.
	for _, notice := range notices {
		e.log.Info("settings changed; alerting the other phones", "device_id", deviceID,
			"server_change", string(notice), "push_targets", len(targets))
		msg := contract.NewServerChangedPush(notice, now)
		for _, target := range targets {
			e.push.Enqueue(e.baseCtx, target, msg, nil)
		}
	}
	return resp, nil
}

func (e *Engine) patchSettingsLocked(deviceID contract.DeviceID, req contract.PatchSettingsRequest, now time.Time) (
	contract.SettingsResponse, []contract.ServerChange, []contract.PushTarget, *APIError) {
	s := &e.state.Settings
	if req.Version == nil {
		e.log.Info("settings change refused: no version", "device_id", deviceID)
		return contract.SettingsResponse{}, nil, nil, fieldAPIErr(contract.ErrInvalidField, contract.SettingsVersionField,
			"version is required: send the version from GET /v1/settings")
	}
	if *req.Version != s.Version {
		e.log.Info("settings change refused: stale version", "device_id", deviceID,
			"version", *req.Version, "stored_version", s.Version)
		return contract.SettingsResponse{}, nil, nil, apiErr(contract.ErrSettingsChanged, settingsChangedMessage)
	}
	stored := s.Settings()
	merged, fe := contract.MergeSettings(stored, req)
	if fe != nil {
		e.log.Info("settings change refused", "device_id", deviceID, "code", fe.Code, "field", fe.Field)
		return contract.SettingsResponse{}, nil, nil, fieldAPIErr(fe.Code, fe.Field, settingsRefusalMessage(fe.Field))
	}
	if reflect.DeepEqual(merged, stored) {
		return s.Response(now), nil, nil, nil
	}

	prev := *s
	notices := contract.SettingsNotices(stored, merged)
	s.SetSettings(merged)
	s.Version++
	if err := e.persistLocked("PatchSettings", store.DomainState); err != nil {
		*s = prev
		return contract.SettingsResponse{}, nil, nil, apiErr(contract.ErrInternal, "failed to persist settings")
	}
	if merged.AI.RetentionDays != stored.AI.RetentionDays {
		e.expireContentLocked(now)
		e.recomputePruneAtLocked(store.DomainHistory)
	}
	resp := s.Response(now)
	by := e.deviceNameLocked(deviceID)
	for _, kind := range contract.SettingsActivity(stored, merged) {
		e.recordActivityLocked(contract.ActivityEvent{Kind: kind, By: by})
	}
	e.saveAsyncLocked("PatchSettings", store.DomainActivity)
	attrs := []any{
		"device_id", deviceID, "version", resp.Version,
		"quiet_hours_mode", string(merged.QuietHours.Mode), "quiet_hours_active", resp.QuietHours.Active,
		"battery_care", merged.BatteryCare.Enabled, "battery_care_limit", merged.BatteryCare.LimitPercent,
		"transcripts", merged.Transcripts.Enabled, "receptionist", merged.Receptionist.Enabled,
		"receptionist_answer_after_s", merged.Receptionist.AnswerAfterS,
		"receptionist_quiet_hours", merged.Receptionist.DuringQuietHours, "receptionist_voice", merged.Receptionist.Voice,
		"receptionist_spam_to_assistant", merged.Receptionist.SpamToAssistant,
	}
	if aiChanged := changedAISettingsFields(stored.AI, merged.AI); len(aiChanged) > 0 {
		attrs = append(attrs, "ai_settings_changed", strings.Join(aiChanged, ","))
	}
	e.log.Info("settings changed", attrs...)
	if merged.BatteryCare != stored.BatteryCare && e.batteryCare != nil {
		e.batteryCare(merged.BatteryCare)
	}
	if !stored.Receptionist.Enabled && merged.Receptionist.Enabled {
		e.wakeOpenAIWatchLocked(true)
	}

	// Published under e.mu (Publish never blocks), so every stream sees the
	// versions in order.
	ev := contract.SettingsEvent{Version: resp.Version}
	enabled := e.enabledDevicesLocked()
	others := make([]*store.Device, 0, len(enabled))
	for _, d := range enabled {
		e.sse.Publish(d.ID, contract.EventSettings, ev)
		if d.ID != deviceID {
			others = append(others, d)
		}
	}
	var targets []contract.PushTarget
	if len(notices) > 0 {
		targets = notifyTargets(others, contract.PushServerChanged)
	}
	return resp, notices, targets, nil
}

// changedAISettingsFields returns the fixed canonical names of the AI settings
// fields whose persisted values actually changed, never any numbers or values.
func changedAISettingsFields(before, after contract.AISettings) []string {
	var changed []string
	if before.FavouritesBreakQuiet != after.FavouritesBreakQuiet {
		changed = append(changed, "favourites_break_quiet")
	}
	if !slices.Equal(before.KnownNumbers, after.KnownNumbers) {
		changed = append(changed, "known_numbers")
	}
	if before.FavouritesRule != after.FavouritesRule {
		changed = append(changed, "favourites_rule")
	}
	if before.KnownRule != after.KnownRule {
		changed = append(changed, "known_rule")
	}
	if before.UnknownRule != after.UnknownRule {
		changed = append(changed, "unknown_rule")
	}
	if before.RetentionDays != after.RetentionDays {
		changed = append(changed, "retention_days")
	}
	if before.BudgetCents != after.BudgetCents {
		changed = append(changed, "budget_cents")
	}
	if before.RateCentsPerMinute != after.RateCentsPerMinute {
		changed = append(changed, "rate_cents_per_minute")
	}
	return changed
}

// OnBatteryCare hands the stored battery care to fn now and after every
// change: the Gateway listener puts its charge limit in the next
// challenge. fn runs under e.mu, so it must not block or call the engine.
func (e *Engine) OnBatteryCare(fn func(contract.BatteryCare)) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.batteryCare = fn
	if fn != nil {
		fn(e.state.Settings.BatteryCare)
	}
}

func settingsRefusalMessage(field string) string {
	if field == "ai" || strings.HasPrefix(field, "ai.") {
		return "check the assistant rule, selected numbers, retention or cost limits"
	}
	switch field {
	case contract.QuietHoursField:
		return "send at least one group: quiet_hours with mode, from or until, battery_care, transcripts, receptionist or ai"
	case contract.QuietHoursModeField:
		return "mode must be off, on or scheduled"
	case contract.QuietHoursFromField:
		return "from must be a time from 00:00 to 23:59 (HH:MM)"
	case contract.BatteryCareField:
		return "battery_care must hold at least one of enabled and limit_percent"
	case contract.BatteryCareLimitPercentField:
		return "limit_percent must be 60 to 95 in steps of 5"
	case contract.TranscriptsField:
		return "transcripts must hold enabled"
	case contract.ReceptionistField:
		return "receptionist must hold at least one of enabled, answer_after_s, during_quiet_hours, voice and spam_to_assistant"
	case contract.ReceptionistAnswerAfterSField:
		return "answer_after_s must be 10 to 20 seconds"
	case contract.ReceptionistVoiceField:
		return "voice must be one of the ids of GET /v1/assistant/voices"
	}
	return "until must be a time from 00:00 to 23:59 (HH:MM), other than from"
}
