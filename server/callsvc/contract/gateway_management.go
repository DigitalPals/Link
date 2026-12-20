package contract

import (
	"bytes"
	"encoding/json"
	"errors"
	"math"
	"strings"
)

// ---------------------------------------------------------------------------
// Pixel device management (GET /v1/gateway management, PATCH /v1/gateway
// with sole key management, section 4.10)
//
// Controls for keeping the dedicated Pixel quiet and dark (silence, screen
// wakes, media mute) are scoped to the current pairing and default off for
// every pairing. The server tracks a 16-character lowercase hex revision that
// rotates on every change and on reapply, independent of call/SMS switches
// and without disturbing call/SMS readiness or routes.

// GatewayManagementRevisionLength is the length of a management revision:
// 16 lowercase hex characters, unique per pairing and change, non-secret.
const GatewayManagementRevisionLength = 16

// Bounds for Pixel management report counters and temperature.
const (
	GatewayManagementCounterMax = math.MaxInt32 // 2147483647
	GatewayManagementTempMin    = -500
	GatewayManagementTempMax    = 1000
)

// Field names of 422 invalid_field for management requests on PATCH /v1/gateway.
const (
	GatewayManagementField         = "management"
	GatewayManagementRevisionField = "management.revision"
	GatewayManagementReapplyField  = "management.reapply"
)

// GatewayManagementRevision reports whether rev has the form of a management
// revision: 16 lowercase hex characters.
func GatewayManagementRevision(rev string) bool {
	return len(rev) == GatewayManagementRevisionLength && strings.Trim(rev, "0123456789abcdef") == ""
}

// GatewayManagementState is how one managed Pixel setting stands on the Pixel.
type GatewayManagementState string

const (
	GatewayManagementOff         GatewayManagementState = "off"
	GatewayManagementApplied     GatewayManagementState = "applied"
	GatewayManagementPending     GatewayManagementState = "pending"
	GatewayManagementChanged     GatewayManagementState = "changed"
	GatewayManagementUnavailable GatewayManagementState = "unavailable"
)

// AllGatewayManagementStates lists every GatewayManagementState.
var AllGatewayManagementStates = []GatewayManagementState{
	GatewayManagementOff,
	GatewayManagementApplied,
	GatewayManagementPending,
	GatewayManagementChanged,
	GatewayManagementUnavailable,
}

// GatewayDisplayState is the Pixel's display state.
type GatewayDisplayState string

const (
	GatewayDisplayOn      GatewayDisplayState = "on"
	GatewayDisplayOff     GatewayDisplayState = "off"
	GatewayDisplayDoze    GatewayDisplayState = "doze"
	GatewayDisplayUnknown GatewayDisplayState = "unknown"
)

// AllGatewayDisplayStates lists every GatewayDisplayState.
var AllGatewayDisplayStates = []GatewayDisplayState{
	GatewayDisplayOn,
	GatewayDisplayOff,
	GatewayDisplayDoze,
	GatewayDisplayUnknown,
}

// GatewayPowerState is the Pixel's power condition.
type GatewayPowerState string

const (
	GatewayPowerOK        GatewayPowerState = "ok"
	GatewayPowerHot       GatewayPowerState = "hot"
	GatewayPowerUnplugged GatewayPowerState = "unplugged"
	GatewayPowerDraining  GatewayPowerState = "draining"
	GatewayPowerUnknown   GatewayPowerState = "unknown"
)

// AllGatewayPowerStates lists every GatewayPowerState.
var AllGatewayPowerStates = []GatewayPowerState{
	GatewayPowerOK,
	GatewayPowerHot,
	GatewayPowerUnplugged,
	GatewayPowerDraining,
	GatewayPowerUnknown,
}

// GatewayManagementReport is the Pixel's reported management state and display
// and power telemetry from the fresh Gateway report (age from pixel.age_s).
// The private Gateway wire uses the exact same JSON schema and key order.
type GatewayManagementReport struct {
	Revision  string                 `json:"revision"`
	Silent    GatewayManagementState `json:"silent"`
	Screen    GatewayManagementState `json:"screen"`
	Media     GatewayManagementState `json:"media"`
	Consent   bool                   `json:"consent"`
	Root      bool                   `json:"root"`
	Unlocked  bool                   `json:"unlocked"`
	Spam      bool                   `json:"spam"`
	Standby   bool                   `json:"standby"`
	Display   GatewayDisplayState    `json:"display"`
	ScreenOnS int                    `json:"screen_on_s"`
	Wakes     int                    `json:"wakes"`
	Power     GatewayPowerState      `json:"power"`
	TempDeciC *int                   `json:"temp_deci_c,omitempty"`
}

// Validate checks a management report's values and bounds.
func (r GatewayManagementReport) Validate() *FieldError {
	switch {
	case !GatewayManagementRevision(r.Revision):
		return fieldErr(ErrInvalidField, "management.report.revision")
	case !containsValue(AllGatewayManagementStates, r.Silent):
		return fieldErr(ErrInvalidField, "management.report.silent")
	case !containsValue(AllGatewayManagementStates, r.Screen):
		return fieldErr(ErrInvalidField, "management.report.screen")
	case !containsValue(AllGatewayManagementStates, r.Media):
		return fieldErr(ErrInvalidField, "management.report.media")
	case !containsValue(AllGatewayDisplayStates, r.Display):
		return fieldErr(ErrInvalidField, "management.report.display")
	case r.ScreenOnS < 0 || r.ScreenOnS > GatewayManagementCounterMax:
		return fieldErr(ErrInvalidField, "management.report.screen_on_s")
	case r.Wakes < 0 || r.Wakes > GatewayManagementCounterMax:
		return fieldErr(ErrInvalidField, "management.report.wakes")
	case !containsValue(AllGatewayPowerStates, r.Power):
		return fieldErr(ErrInvalidField, "management.report.power")
	case r.TempDeciC != nil && (*r.TempDeciC < GatewayManagementTempMin || *r.TempDeciC > GatewayManagementTempMax):
		return fieldErr(ErrInvalidField, "management.report.temp_deci_c")
	}
	return nil
}

// GatewayManagement is GatewayStatus.Management: the pairing's saved management
// choices and, while the Pixel's report is fresh (pixel != nil), its reported
// management status.
type GatewayManagement struct {
	Revision string                   `json:"revision"`
	Silent   bool                     `json:"silent"`
	Screen   bool                     `json:"screen"`
	Media    bool                     `json:"media"`
	Report   *GatewayManagementReport `json:"report,omitempty"`
}

// Validate checks a GatewayManagement view.
func (m GatewayManagement) Validate() *FieldError {
	if !GatewayManagementRevision(m.Revision) {
		return fieldErr(ErrInvalidField, GatewayManagementRevisionField)
	}
	if m.Report != nil {
		if fe := m.Report.Validate(); fe != nil {
			return fe
		}
	}
	return nil
}

// GatewayManagementPatch is the management object of PATCH /v1/gateway.
// Revision is required; at least one of Silent, Screen, Media, or Reapply=true
// must be set. Reapply rotates the revision even when no value changes.
type GatewayManagementPatch struct {
	Revision string `json:"revision"`
	Silent   *bool  `json:"silent,omitempty"`
	Screen   *bool  `json:"screen,omitempty"`
	Media    *bool  `json:"media,omitempty"`
	Reapply  *bool  `json:"reapply,omitempty"`
}

var (
	errNullGatewayManagement      = errors.New("management is null")
	errNullGatewayManagementField = errors.New("management: a field is null")
)

// UnmarshalJSON decodes a management patch strictly: unknown fields, duplicate
// member names (case-folded) and null values are rejected (400 bad_request).
func (p *GatewayManagementPatch) UnmarshalJSON(raw []byte) error {
	fields, err := strictMembers(raw)
	if err != nil {
		return err
	}
	for _, v := range fields {
		if isJSONNull(v) {
			return errNullGatewayManagementField
		}
	}
	type plain GatewayManagementPatch
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var out plain
	if err := dec.Decode(&out); err != nil {
		return err
	}
	*p = GatewayManagementPatch(out)
	return nil
}

// Validate checks a management patch: revision must be 16 lowercase hex chars,
// reapply must be true when set, and at least one change field or reapply=true
// must be present.
func (p GatewayManagementPatch) Validate() *FieldError {
	if !GatewayManagementRevision(p.Revision) {
		return fieldErr(ErrInvalidField, GatewayManagementRevisionField)
	}
	if p.Reapply != nil && !*p.Reapply {
		return fieldErr(ErrInvalidField, GatewayManagementReapplyField)
	}
	if p.Silent == nil && p.Screen == nil && p.Media == nil && p.Reapply == nil {
		return fieldErr(ErrInvalidField, GatewayManagementField)
	}
	return nil
}
