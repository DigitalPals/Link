package store

import (
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// SettingsRecord is the shared settings document behind GET/PATCH
// /v1/settings: every group and the version that counts the changes. A
// state file from before settings loads with version 0 and the defaults;
// one from before battery care loads it as on at 80%, and one from before
// transcripts loads them off (ensureHotMaps fills in what is missing). An
// older Link ignores the keys it doesn't know and drops them with its next
// save: those groups are then back at their defaults.
type SettingsRecord struct {
	Version     int64                `json:"version"`
	QuietHours  contract.QuietHours  `json:"quiet_hours"`
	BatteryCare contract.BatteryCare `json:"battery_care"`
	Transcripts contract.Transcripts `json:"transcripts"`
	// Receptionist is absent from a state file from before the
	// receptionist: ensureDefaults gives it the default (off).
	Receptionist contract.Receptionist `json:"receptionist"`
	AI           contract.AISettings   `json:"ai"`
}

// Settings returns the stored groups without the version.
func (s *SettingsRecord) Settings() contract.Settings {
	return contract.Settings{QuietHours: s.QuietHours, BatteryCare: s.BatteryCare, Transcripts: s.Transcripts,
		Receptionist: s.Receptionist, AI: s.AI}
}

// SetSettings stores the groups, keeping the version.
func (s *SettingsRecord) SetSettings(v contract.Settings) {
	s.AI = v.AI
	s.QuietHours, s.BatteryCare, s.Transcripts, s.Receptionist = v.QuietHours, v.BatteryCare, v.Transcripts, v.Receptionist
}

// Response builds the API answer at now.
func (s *SettingsRecord) Response(now time.Time) contract.SettingsResponse {
	return contract.NewSettingsResponse(s.Version, s.Settings(), now)
}

// ensureDefaults fills in the defaults for whatever an older state file
// does not hold.
func (s *SettingsRecord) ensureDefaults() {
	if s.AI.ValidateStored() != nil {
		s.AI = contract.DefaultAISettings()
	}
	d := contract.DefaultQuietHours()
	if s.QuietHours.Mode == "" {
		s.QuietHours.Mode = d.Mode
	}
	if s.QuietHours.From == "" {
		s.QuietHours.From = d.From
	}
	if s.QuietHours.Until == "" {
		s.QuietHours.Until = d.Until
	}
	// A stored group always has a valid limit, so none means the group
	// was never stored: the default, on at 80%. A limit that isn't valid
	// (a damaged file) goes back to 80% and keeps the switch.
	switch {
	case s.BatteryCare.LimitPercent == 0:
		s.BatteryCare = contract.DefaultBatteryCare()
	case !s.BatteryCare.Valid():
		s.BatteryCare.LimitPercent = contract.DefaultBatteryCarePercent
	}
	// A stored receptionist always has a valid delay, so none means the
	// group was never stored: the default (off, 15 s, during quiet hours,
	// the default voice). A delay that isn't valid (a damaged file) goes
	// back to 15 s. A group from before the voice, or with a voice Link no
	// longer offers, gets the default voice.
	switch {
	case s.Receptionist.AnswerAfterS == 0:
		s.Receptionist = contract.DefaultReceptionist()
	case !contract.ReceptionistAnswerAfterValid(s.Receptionist.AnswerAfterS):
		s.Receptionist.AnswerAfterS = contract.DefaultReceptionistAnswerAfterS
	}
	if !contract.ReceptionistVoiceValid(s.Receptionist.Voice) {
		s.Receptionist.Voice = contract.DefaultReceptionistVoice
	}
}

// AIUsage survives restarts and deleting a call's history. Counters only.
type AIUsage struct {
	Month string `json:"month"`
	// Do not price the previous provider's minutes as OpenAI usage.
	Milliseconds    int64    `json:"openai_milliseconds"`
	OpenAIFailed    bool     `json:"openai_failed"`
	SummaryFailures int      `json:"summary_failures"`
	Announced       []string `json:"announced,omitempty"`
	AlertMonth      string   `json:"alert_month,omitempty"`
}
