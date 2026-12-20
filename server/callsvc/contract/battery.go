package contract

import (
	"bytes"
	"encoding/json"
	"errors"
)

// ---------------------------------------------------------------------------
// Battery care (the battery_care group of GET/PATCH /v1/settings)
//
// The Pixel Gateway is always on its charger, and a lithium battery kept
// at 100% wears out. With battery care on, the Gateway stops charging at
// LimitPercent (and starts again 5 points lower). Link tells the paired
// Gateway the limit in its challenge (BatteryCare.ChargeLimit); the
// Gateway's own default, before it is told, is the same as Link's: on at
// 80%. The rules of PATCH are those of quiet_hours: a merge of the fields
// sent, the version check, 409 settings_changed and a notice to the other
// phones (BatteryCareNotice). Vectors: testdata/battery_care_rules.json.

// Battery care limits: 60 to 95 percent in steps of 5, 80 by default.
const (
	BatteryCareMinPercent     = 60
	BatteryCareMaxPercent     = 95
	BatteryCareStepPercent    = 5
	DefaultBatteryCarePercent = 80
	// ChargeLimitNone is the challenge's charge limit while battery care is
	// off: charge to 100%.
	ChargeLimitNone = 100
	// MaxBatteryCycles bounds the Gateway's reported charge cycle count.
	MaxBatteryCycles = 100000
)

// BatteryCare is the stored battery_care group, and its view in GET
// /v1/settings: the same two fields, none read-only.
type BatteryCare struct {
	Enabled      bool `json:"enabled"`
	LimitPercent int  `json:"limit_percent"`
}

// DefaultBatteryCare is the group of a server that never stored one: on,
// at 80%.
func DefaultBatteryCare() BatteryCare {
	return BatteryCare{Enabled: true, LimitPercent: DefaultBatteryCarePercent}
}

// BatteryCareLimitValid reports whether p is a limit a phone may set and a
// Gateway may apply: 60 to 95, a multiple of 5.
func BatteryCareLimitValid(p int) bool {
	return p >= BatteryCareMinPercent && p <= BatteryCareMaxPercent && p%BatteryCareStepPercent == 0
}

// Valid reports whether b is a group MergeBatteryCare could have stored.
// The limit is kept (and checked) while battery care is off, so turning
// it on again keeps the level.
func (b BatteryCare) Valid() bool { return BatteryCareLimitValid(b.LimitPercent) }

// ChargeLimit is the charge limit Link puts in the Gateway's challenge:
// LimitPercent while enabled, ChargeLimitNone (100) while off.
func (b BatteryCare) ChargeLimit() int {
	if !b.Enabled {
		return ChargeLimitNone
	}
	return b.LimitPercent
}

// BatteryCarePatch is the battery_care object of PATCH /v1/settings: only
// the fields the phone changes. An absent field keeps the stored one.
type BatteryCarePatch struct {
	Enabled      *bool `json:"enabled,omitempty"`
	LimitPercent *int  `json:"limit_percent,omitempty"`
}

// UnmarshalJSON decodes a battery_care patch strictly: an unknown field or
// a null field is an error (400 bad_request), like a string or a fraction.
// Unlike quiet_hours, whose null fields count as absent, a null here could
// only be a mistake: "enabled" and "limit_percent" have no "unset".
func (p *BatteryCarePatch) UnmarshalJSON(raw []byte) error {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(raw, &fields); err != nil {
		return err
	}
	for _, v := range fields {
		if bytes.Equal(bytes.TrimSpace(v), []byte("null")) {
			return errNullBatteryCareField
		}
	}
	type plain BatteryCarePatch
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var out plain
	if err := dec.Decode(&out); err != nil {
		return err
	}
	*p = BatteryCarePatch(out)
	return nil
}

var errNullBatteryCareField = errors.New("battery_care: a field is null")

// MergeBatteryCare merges a PATCH's battery_care into the stored group and
// checks the result. The checks, in this order, each invalid_field (422):
//
//  1. no battery_care, or one without any field: "battery_care";
//  2. a limit_percent that isn't 60 to 95 in steps of 5:
//     "battery_care.limit_percent".
//
// A present field replaces the stored one; an absent one is kept. A
// wrong JSON type (a string, a fraction, null) is a 400 bad_request from
// the strict decode, before this.
func MergeBatteryCare(stored BatteryCare, patch *BatteryCarePatch) (BatteryCare, *FieldError) {
	if patch == nil || (patch.Enabled == nil && patch.LimitPercent == nil) {
		return BatteryCare{}, fieldErr(ErrInvalidField, BatteryCareField)
	}
	merged := stored
	if patch.Enabled != nil {
		merged.Enabled = *patch.Enabled
	}
	if patch.LimitPercent != nil {
		if !BatteryCareLimitValid(*patch.LimitPercent) {
			return BatteryCare{}, fieldErr(ErrInvalidField, BatteryCareLimitPercentField)
		}
		merged.LimitPercent = *patch.LimitPercent
	}
	return merged, nil
}

// BatteryCareNotice is the server_change the other phones are told about
// when the stored group changes from before to after, or "" for none:
// turned on gives battery_care_on, turned off battery_care_off, a new
// limit while it stays on battery_care_on; anything else (no change, or a
// new limit while off) gives none.
func BatteryCareNotice(before, after BatteryCare) ServerChange {
	switch {
	case before.Enabled != after.Enabled && after.Enabled:
		return ServerChangeBatteryCareOn
	case before.Enabled != after.Enabled:
		return ServerChangeBatteryCareOff
	case after.Enabled && before.LimitPercent != after.LimitPercent:
		return ServerChangeBatteryCareOn
	}
	return ""
}

// ---------------------------------------------------------------------------
// The Gateway's battery in GET /v1/status (gateway.battery)

// GatewayBatteryHealth is Android's battery health (BatteryManager
// EXTRA_HEALTH): failure is BATTERY_HEALTH_UNSPECIFIED_FAILURE, unknown
// anything Android doesn't know or a value the Gateway doesn't map.
type GatewayBatteryHealth string

const (
	GatewayBatteryGood        GatewayBatteryHealth = "good"
	GatewayBatteryOverheat    GatewayBatteryHealth = "overheat"
	GatewayBatteryDead        GatewayBatteryHealth = "dead"
	GatewayBatteryOverVoltage GatewayBatteryHealth = "over_voltage"
	GatewayBatteryCold        GatewayBatteryHealth = "cold"
	GatewayBatteryFailure     GatewayBatteryHealth = "failure"
	GatewayBatteryUnknown     GatewayBatteryHealth = "unknown"
)

// AllGatewayBatteryHealths lists every GatewayBatteryHealth.
var AllGatewayBatteryHealths = []GatewayBatteryHealth{
	GatewayBatteryGood, GatewayBatteryOverheat, GatewayBatteryDead, GatewayBatteryOverVoltage,
	GatewayBatteryCold, GatewayBatteryFailure, GatewayBatteryUnknown,
}

// GatewayBatteryCare says whether the Gateway limits its charge now.
type GatewayBatteryCare string

const (
	// GatewayBatteryCareOn: the Gateway applies a charge limit.
	GatewayBatteryCareOn GatewayBatteryCare = "on"
	// GatewayBatteryCareOff: it charges to 100% (care turned off, and the
	// Pixel's original charge levels restored).
	GatewayBatteryCareOff GatewayBatteryCare = "off"
	// GatewayBatteryCareUnavailable: the Pixel can't limit its charge (no
	// charge nodes, or root not granted); nothing was changed.
	GatewayBatteryCareUnavailable GatewayBatteryCare = "unavailable"
)

// AllGatewayBatteryCares lists every GatewayBatteryCare.
var AllGatewayBatteryCares = []GatewayBatteryCare{GatewayBatteryCareOn, GatewayBatteryCareOff, GatewayBatteryCareUnavailable}

// GatewayBatteryCareValid checks the battery fields of a Gateway report
// as they reach the status: health and care are known words (or both
// absent, from a Gateway that sends no battery), cycles is 0 to
// MaxBatteryCycles when present, and a limit is present exactly while
// care is on, 60 to 95 in steps of 5.
func GatewayBatteryCareValid(health GatewayBatteryHealth, cycles *int, care GatewayBatteryCare, limit *int) bool {
	if health == "" && care == "" {
		return cycles == nil && limit == nil
	}
	return containsValue(AllGatewayBatteryHealths, health) && containsValue(AllGatewayBatteryCares, care) &&
		(cycles == nil || *cycles >= 0 && *cycles <= MaxBatteryCycles) &&
		(limit != nil) == (care == GatewayBatteryCareOn) && (limit == nil || BatteryCareLimitValid(*limit))
}
