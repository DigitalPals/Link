package contract

import (
	"bytes"
	"encoding/json"
	"fmt"
	"log/slog"
	"strings"
	"time"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// Link Gateway management (GET, PATCH, DELETE /v1/gateway,
// POST /v1/gateway/invitation and POST /v1/gateway/confirmation, section 4.10)
//
// Link has one owner, and every enabled enrolled device is theirs: a device
// is enrolled only with a code made on the root-only admin socket. These
// endpoints take the same device token as every other route. The Gateway
// (a Pixel running Link Gateway) is not a device: its pairing credential is
// not a device token and only ever reaches the Gateway listener.

// GatewayState is the one Gateway slot on Link.
type GatewayState string

const (
	// GatewayUnavailable: Link runs no Gateway listener. It is not set up for
	// a Gateway (no Pixel address), or it stopped after a storage failure.
	GatewayUnavailable GatewayState = "unavailable"
	// GatewayEmpty: no Gateway. An invitation can be made.
	GatewayEmpty GatewayState = "empty"
	// GatewayInvited: an invitation is open until InvitationExpiresAt.
	GatewayInvited GatewayState = "invited"
	// GatewayClaimed: a Gateway claimed the invitation. Claim shows its name
	// and the code it displays; the owner confirms on the home LAN before
	// InvitationExpiresAt (POST /v1/gateway/confirmation), or the claim lapses.
	GatewayClaimed GatewayState = "claimed"
	// GatewayPaired: a Gateway is paired. Its switches decide what it may do.
	GatewayPaired GatewayState = "paired"
	// GatewayLegacyTrial: the Gateway was paired for the retired supervised
	// trial. Link keeps the pairing but gives it no route and no switch.
	// Remove it and pair again to use the Gateway.
	GatewayLegacyTrial GatewayState = "legacy_trial"
)

// AllGatewayStates lists every GatewayState.
var AllGatewayStates = []GatewayState{GatewayUnavailable, GatewayEmpty, GatewayInvited, GatewayClaimed, GatewayPaired, GatewayLegacyTrial}

// GatewayRouteState says whether calls or texts work through the Gateway now.
// The first that applies wins, in this order.
type GatewayRouteState string

const (
	// GatewayRouteOff: the switch is off. Always so unless the state is paired.
	GatewayRouteOff GatewayRouteState = "off"
	// GatewayRouteUnavailable: the switch is on, but Link can't use the
	// Gateway for this route. Its service isn't set up to send this route
	// through the Gateway (Selected), or Link's own side of it failed (the
	// SIP account or the text journal).
	GatewayRouteUnavailable GatewayRouteState = "unavailable"
	// GatewayRouteOffline: the switch is on, and no fresh report from the
	// Gateway is under 30 seconds old (Pixel is absent).
	GatewayRouteOffline GatewayRouteState = "offline"
	// GatewayRouteNotReady: the Gateway is connected but this route isn't
	// ready. Pixel shows what the Gateway reports. For calls Link also needs
	// a fresh SIP registration from the Gateway.
	GatewayRouteNotReady GatewayRouteState = "not_ready"
	// GatewayRouteReady: the route works through the Gateway now.
	GatewayRouteReady GatewayRouteState = "ready"
)

// AllGatewayRouteStates lists every GatewayRouteState.
var AllGatewayRouteStates = []GatewayRouteState{
	GatewayRouteOff, GatewayRouteUnavailable, GatewayRouteOffline, GatewayRouteNotReady, GatewayRouteReady,
}

// GatewaySelection is the Gateway's check of its saved SIM subscription. The
// values are the Gateway pairing contract's (gateway/contract/README.md).
type GatewaySelection string

const (
	GatewaySelectionMatched    GatewaySelection = "matched"
	GatewaySelectionMissing    GatewaySelection = "missing"
	GatewaySelectionChanged    GatewaySelection = "changed"
	GatewaySelectionUnverified GatewaySelection = "unverified"
)

// AllGatewaySelections lists every GatewaySelection.
var AllGatewaySelections = []GatewaySelection{
	GatewaySelectionMatched, GatewaySelectionMissing, GatewaySelectionChanged, GatewaySelectionUnverified,
}

// GatewaySignal is one readiness signal the Gateway reports, as in the
// Gateway pairing contract.
type GatewaySignal string

const (
	GatewaySignalReady           GatewaySignal = "ready"
	GatewaySignalUnknown         GatewaySignal = "unknown"
	GatewaySignalUnavailable     GatewaySignal = "unavailable"
	GatewaySignalNeedsPermission GatewaySignal = "needs_permission"
	GatewaySignalNeedsUnlock     GatewaySignal = "needs_unlock"
)

// AllGatewaySignals lists every GatewaySignal.
var AllGatewaySignals = []GatewaySignal{
	GatewaySignalReady, GatewaySignalUnknown, GatewaySignalUnavailable, GatewaySignalNeedsPermission, GatewaySignalNeedsUnlock,
}

// GatewayCodeLength is the length of a claim's confirmation code: lowercase
// hex, shown in four groups of four.
const GatewayCodeLength = 16

// GatewayNameMaxRunes bounds a claimed Gateway's name.
const GatewayNameMaxRunes = 40

// GatewayClaim is the Gateway waiting for the owner's confirmation.
type GatewayClaim struct {
	// Code is the 16-character code the Gateway shows on its own screen.
	// The owner confirms only if both are the same.
	Code string `json:"code"`
	// Name is the Pixel's own name, as it sent it: display only, never proof
	// of which device claimed. Empty for Gateway 0.9, which sends none.
	Name string `json:"name,omitempty"`
}

// GatewayConfirmation is POST /v1/gateway/confirmation: the code the app
// showed for the claim it confirms.
type GatewayConfirmation struct {
	Code string `json:"code"`
}

// Validate requires a well-formed code.
func (r GatewayConfirmation) Validate() *FieldError {
	if !GatewayCode(r.Code) {
		return fieldErr(ErrInvalidField, "code")
	}
	return nil
}

// GatewayCode reports whether code has the form of a confirmation code.
func GatewayCode(code string) bool {
	return len(code) == GatewayCodeLength && strings.Trim(code, "0123456789abcdef") == ""
}

// GatewayReportTTL is how long a Gateway report counts as fresh, from the
// moment Link issued the challenge it answers.
const GatewayReportTTL = 30 * time.Second

// GatewayInvitationTTL is how long an invitation stays open.
const GatewayInvitationTTL = 5 * time.Minute

// GatewaySwitches are the owner's two switches, or (as Selected) the routes
// Link's service is set up to send through the Gateway.
type GatewaySwitches struct {
	Calls bool `json:"calls"`
	SMS   bool `json:"sms"`
}

// GatewayReport is the Gateway's last fresh report: fixed states only, never
// an identifier, number or address.
type GatewayReport struct {
	Selection   GatewaySelection `json:"selection"`
	Network     GatewaySignal    `json:"network"`
	IncomingSIP GatewaySignal    `json:"incoming_sip"`
	Audio       GatewaySignal    `json:"audio"`
	SMS         GatewaySignal    `json:"sms"`
	// AgeSeconds counts whole seconds since Link issued the challenge the
	// report answers: 0-29.
	AgeSeconds int `json:"age_s"`
}

// GatewayService is the mobile service of the Gateway's selected SIM, as
// the Gateway reports it (gateway/contract/README.md, "The Pixel's mobile
// reception").
type GatewayService string

const (
	// GatewayServiceIn: on a mobile network. Calls and texts can reach the SIM.
	GatewayServiceIn GatewayService = "in"
	// GatewayServiceOut: no mobile network.
	GatewayServiceOut GatewayService = "out"
	// GatewayServiceEmergency: emergency calls only.
	GatewayServiceEmergency GatewayService = "emergency"
	// GatewayServiceOff: the radio is off (airplane mode).
	GatewayServiceOff GatewayService = "off"
	// GatewayServiceUnknown: Android gave no answer in time.
	GatewayServiceUnknown GatewayService = "unknown"
)

// AllGatewayServices lists every GatewayService.
var AllGatewayServices = []GatewayService{
	GatewayServiceIn, GatewayServiceOut, GatewayServiceEmergency, GatewayServiceOff, GatewayServiceUnknown,
}

// GatewayRAT is the kind of mobile network the Gateway's selected SIM uses.
type GatewayRAT string

const (
	GatewayRATNR      GatewayRAT = "nr"      // 5G standalone
	GatewayRATNRNSA   GatewayRAT = "nr_nsa"  // 5G on a 4G anchor (non-standalone)
	GatewayRATLTE     GatewayRAT = "lte"     // 4G
	GatewayRATUMTS    GatewayRAT = "umts"    // 3G (UMTS, HSPA)
	GatewayRATGSM     GatewayRAT = "gsm"     // 2G (GSM, GPRS, EDGE)
	GatewayRATNone    GatewayRAT = "none"    // no mobile network
	GatewayRATUnknown GatewayRAT = "unknown" // Android named none of these
)

// AllGatewayRATs lists every GatewayRAT.
var AllGatewayRATs = []GatewayRAT{
	GatewayRATNR, GatewayRATNRNSA, GatewayRATLTE, GatewayRATUMTS, GatewayRATGSM, GatewayRATNone, GatewayRATUnknown,
}

// The ranges of a Gateway radio sample. Level is Android's signal bars for
// the selected SIM. RSRP, RSRQ and SINR are whole dBm and dB, for 4G (LTE)
// or 5G (SS-RSRP, SS-RSRQ, SS-SINR): the union of both ranges in 3GPP TS
// 36.133 and 38.133.
const (
	GatewayLevelMax = 4
	GatewayRSRPMin  = -156
	GatewayRSRPMax  = -31
	GatewayRSRQMin  = -43
	GatewayRSRQMax  = 20
	GatewaySINRMin  = -23
	GatewaySINRMax  = 40
)

// GatewayRadioValid is the one rule for a radio sample, on the Gateway's
// wire and in the device API: known words, level 0-4, and the signal
// numbers in range and only for 4G or 5G (lte, nr_nsa, nr). Each number is
// optional.
func GatewayRadioValid(service GatewayService, level int, rat GatewayRAT, rsrp, rsrq, sinr *int) bool {
	if !containsValue(AllGatewayServices, service) || !containsValue(AllGatewayRATs, rat) || level < 0 || level > GatewayLevelMax {
		return false
	}
	numbers := rsrp != nil || rsrq != nil || sinr != nil
	if numbers && rat != GatewayRATLTE && rat != GatewayRATNRNSA && rat != GatewayRATNR {
		return false
	}
	in := func(v *int, low, high int) bool { return v == nil || *v >= low && *v <= high }
	return in(rsrp, GatewayRSRPMin, GatewayRSRPMax) && in(rsrq, GatewayRSRQMin, GatewayRSRQMax) && in(sinr, GatewaySINRMin, GatewaySINRMax)
}

// GatewayRadio is the Gateway's latest mobile reception while it is fresh:
// fixed words and signal numbers only, never a cell, band, operator,
// location or any other identifier.
type GatewayRadio struct {
	Service GatewayService `json:"service"`
	// Level is Android's signal bars for the selected SIM: 0-4.
	Level int        `json:"level"`
	RAT   GatewayRAT `json:"rat"`
	// RSRP (dBm), RSRQ (dB) and SINR (dB) of the 4G or 5G cell, when
	// Android reports them.
	RSRP    *int `json:"rsrp,omitempty"`
	RSRQ    *int `json:"rsrq,omitempty"`
	SINR    *int `json:"sinr,omitempty"`
	Roaming bool `json:"roaming"`
	// AgeSeconds counts whole seconds since Link issued the challenge the
	// sample answers: 0-29.
	AgeSeconds int `json:"age_s"`
}

func (r *GatewayRadio) valid() bool {
	return GatewayRadioValid(r.Service, r.Level, r.RAT, r.RSRP, r.RSRQ, r.SINR) &&
		r.AgeSeconds >= 0 && r.AgeSeconds < int(GatewayReportTTL/time.Second)
}

// GatewayStatus is GET /v1/gateway and the answer to PATCH and DELETE.
type GatewayStatus struct {
	State GatewayState `json:"state"`
	// InvitationExpiresAt is set only while State is invited or claimed:
	// the deadline to claim and to confirm.
	InvitationExpiresAt *time.Time `json:"invitation_expires_at,omitempty"`
	// Claim is set only while State is claimed.
	Claim *GatewayClaim `json:"claim,omitempty"`
	// Switches are the owner's switches. Both are off unless State is paired.
	Switches GatewaySwitches `json:"switches"`
	// Selected says which routes Link's service sends through the Gateway.
	// It is a startup choice on the container. A switch for a route that is
	// not selected does nothing.
	Selected GatewaySwitches   `json:"selected"`
	Calls    GatewayRouteState `json:"calls"`
	SMS      GatewayRouteState `json:"sms"`
	// Pixel is the Gateway's report while it is fresh, for paired and
	// legacy_trial only.
	Pixel *GatewayReport `json:"pixel,omitempty"`
	// LastSeenAt is when Link accepted the Gateway's last report, in whole
	// seconds, kept after Pixel goes stale. For paired and legacy_trial
	// only. Held in memory: absent until the first report after Link
	// starts, and cleared by removal and by a new pairing.
	LastSeenAt *time.Time `json:"last_seen_at,omitempty"`
	// AppVersion is the Link Gateway version in that report (GatewayAppVersion);
	// empty when it carried none (Gateway 0.9.3 and older).
	AppVersion string `json:"app_version,omitempty"`
	// Radio is the Gateway's latest mobile reception while it is under 30
	// seconds old and Pixel is set (so for paired and legacy_trial only).
	// Absent from Gateways that don't send it.
	Radio *GatewayRadio `json:"radio,omitempty"`
	// Commands is remote control (POST /v1/gateway/commands), for paired
	// only. Absent from a Link without it.
	Commands *GatewayCommands `json:"commands,omitempty"`
	// Management is Pixel device management (silence, screen wakes, media),
	// for paired only. Absent from a Link without it and in every other
	// state.
	Management *GatewayManagement `json:"management,omitempty"`
}

// GatewayAppVersion reports whether v has the form of a Link Gateway
// version in a report: three dot-separated numbers of 1-3 digits, and an
// optional suffix of 1-8 lowercase letters and digits after a hyphen
// ("0.9.4", "0.9.4-dev").
func GatewayAppVersion(v string) bool {
	core, suffix, hasSuffix := strings.Cut(v, "-")
	if hasSuffix && (len(suffix) < 1 || len(suffix) > 8 || strings.Trim(suffix, "abcdefghijklmnopqrstuvwxyz0123456789") != "") {
		return false
	}
	parts := strings.Split(core, ".")
	if len(parts) != 3 {
		return false
	}
	for _, p := range parts {
		if len(p) < 1 || len(p) > 3 || strings.Trim(p, "0123456789") != "" {
			return false
		}
	}
	return true
}

// GatewayInvitation is the 201 answer to POST /v1/gateway/invitation.
type GatewayInvitation struct {
	// Invitation is the Gateway invitation (gateway/contract/README.md) as
	// compact JSON: the exact bytes the Pixel takes. Show it as a QR code of
	// exactly these bytes for Link Gateway's own scanner and as text in short
	// groups to type; offer no copy or share, and never store or log it.
	Invitation string `json:"invitation"`
	// ExpiresAt is the invitation's "expires": claim it before then.
	ExpiresAt time.Time `json:"expires_at"`
}

// Format and LogValue keep the invitation out of logs and error text. Only
// the device API's JSON answer carries it.
func (GatewayInvitation) Format(f fmt.State, _ rune) { fmt.Fprint(f, "[gateway invitation]") }
func (GatewayInvitation) LogValue() slog.Value       { return slog.StringValue("[gateway invitation]") }

// GatewaySwitchesRequest is PATCH /v1/gateway: either calls and/or sms
// switches (a missing field keeps that switch) or management alone (never
// mixed).
type GatewaySwitchesRequest struct {
	Calls      *bool                   `json:"calls,omitempty"`
	SMS        *bool                   `json:"sms,omitempty"`
	Management *GatewayManagementPatch `json:"management,omitempty"`
}

// UnmarshalJSON decodes the request strictly: duplicate member names
// (case-folded), unknown fields and a null management object are rejected
// (400 bad_request). A null calls or sms still decodes as absent so empty
// switch requests keep returning 422 invalid_field on calls.
func (r *GatewaySwitchesRequest) UnmarshalJSON(raw []byte) error {
	fields, err := strictMembers(raw)
	if err != nil {
		return err
	}
	if v, ok := fields[foldName("management")]; ok {
		if isJSONNull(v) {
			return errNullGatewayManagement
		}
		for k, other := range fields {
			if k != foldName("management") && isJSONNull(other) {
				return errNullGatewayManagementField
			}
		}
	}
	type plain GatewaySwitchesRequest
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var out plain
	if err := dec.Decode(&out); err != nil {
		return err
	}
	*r = GatewaySwitchesRequest(out)
	return nil
}

// Validate requires either at least one switch (without management) or a valid
// management patch alone (never mixed with calls or sms).
func (r GatewaySwitchesRequest) Validate() *FieldError {
	if r.Management != nil {
		if r.Calls != nil || r.SMS != nil {
			return fieldErr(ErrInvalidField, GatewayManagementField)
		}
		return r.Management.Validate()
	}
	if r.Calls == nil && r.SMS == nil {
		return fieldErr(ErrInvalidField, "calls")
	}
	return nil
}

// Apply returns the switches after the request.
func (r GatewaySwitchesRequest) Apply(to GatewaySwitches) GatewaySwitches {
	if r.Calls != nil {
		to.Calls = *r.Calls
	}
	if r.SMS != nil {
		to.SMS = *r.SMS
	}
	return to
}

// GatewayRoute is the rule behind GatewayStatus.Calls and .SMS, in its
// order. switchOn and selected are the route's switch and Selected value.
// linkReady says Link's own side of the route works. fresh says a report
// under 30 seconds old exists. eligible says the route works end to end now,
// for calls including Link's own fresh SIP registration check.
func GatewayRoute(switchOn, selected, linkReady, fresh, eligible bool) GatewayRouteState {
	switch {
	case !switchOn:
		return GatewayRouteOff
	case !selected || !linkReady:
		return GatewayRouteUnavailable
	case !fresh:
		return GatewayRouteOffline
	case !eligible:
		return GatewayRouteNotReady
	}
	return GatewayRouteReady
}

// Validate checks a status as the service builds it.
func (s GatewayStatus) Validate() *FieldError {
	switch {
	case !containsValue(AllGatewayStates, s.State):
		return fieldErr(ErrInvalidField, "state")
	case (s.State == GatewayInvited || s.State == GatewayClaimed) != (s.InvitationExpiresAt != nil):
		return fieldErr(ErrInvalidField, "invitation_expires_at")
	case (s.State == GatewayClaimed) != (s.Claim != nil) ||
		s.Claim != nil && (!GatewayCode(s.Claim.Code) || !utf8.ValidString(s.Claim.Name) || utf8.RuneCountInString(s.Claim.Name) > GatewayNameMaxRunes):
		return fieldErr(ErrInvalidField, "claim")
	case s.State != GatewayPaired && s.Switches != (GatewaySwitches{}):
		return fieldErr(ErrInvalidField, "switches")
	case s.Pixel != nil && s.State != GatewayPaired && s.State != GatewayLegacyTrial:
		return fieldErr(ErrInvalidField, "pixel")
	case s.Pixel != nil && !s.Pixel.valid():
		return fieldErr(ErrInvalidField, "pixel")
	case s.Radio != nil && (s.Pixel == nil || !s.Radio.valid()):
		return fieldErr(ErrInvalidField, "radio")
	case s.Commands != nil && (s.State != GatewayPaired || !s.Commands.valid()):
		return fieldErr(ErrInvalidField, "commands")
	case s.Management != nil && (s.State != GatewayPaired || s.Management.Validate() != nil || (s.Management.Report != nil && s.Pixel == nil)):
		return fieldErr(ErrInvalidField, GatewayManagementField)
	case !s.routeValid(s.Switches.Calls, s.Selected.Calls, s.Calls, s.Pixel.callsReady()):
		return fieldErr(ErrInvalidField, "calls")
	case !s.routeValid(s.Switches.SMS, s.Selected.SMS, s.SMS, s.Pixel.smsReady()):
		return fieldErr(ErrInvalidField, "sms")
	}
	return nil
}

// routeValid checks the parts of a route state the status itself shows.
// Link's own readiness and SIP check are not part of the view.
func (s GatewayStatus) routeValid(switchOn, selected bool, state GatewayRouteState, pixelReady bool) bool {
	switch state {
	case GatewayRouteOff:
		return !switchOn
	case GatewayRouteUnavailable:
		return switchOn
	case GatewayRouteOffline:
		return switchOn && selected && s.Pixel == nil
	case GatewayRouteNotReady:
		return switchOn && selected && s.Pixel != nil
	case GatewayRouteReady:
		return switchOn && selected && pixelReady
	}
	return false
}

func (r *GatewayReport) valid() bool {
	return containsValue(AllGatewaySelections, r.Selection) && containsValue(AllGatewaySignals, r.Network) &&
		containsValue(AllGatewaySignals, r.IncomingSIP) && containsValue(AllGatewaySignals, r.Audio) &&
		containsValue(AllGatewaySignals, r.SMS) && r.AgeSeconds >= 0 && r.AgeSeconds < int(GatewayReportTTL/time.Second)
}

func (r *GatewayReport) base() bool {
	return r != nil && r.Selection == GatewaySelectionMatched && r.Network == GatewaySignalReady
}

func (r *GatewayReport) callsReady() bool {
	return r.base() && r.IncomingSIP == GatewaySignalReady && r.Audio == GatewaySignalReady
}

func (r *GatewayReport) smsReady() bool { return r.base() && r.SMS == GatewaySignalReady }

// GatewayChange is what a gateway.changed push announces (section 5).
type GatewayChange string

const (
	GatewayChangePaired   GatewayChange = "paired"    // the owner confirmed a new Gateway
	GatewayChangeRemoved  GatewayChange = "removed"   // the pairing ended: removed, or the Gateway's SIM changed
	GatewayChangeCallsOn  GatewayChange = "calls_on"  // the calls switch turned on
	GatewayChangeCallsOff GatewayChange = "calls_off" // the calls switch turned off
	GatewayChangeSMSOn    GatewayChange = "sms_on"    // the texts switch turned on
	GatewayChangeSMSOff   GatewayChange = "sms_off"   // the texts switch turned off
	// GatewayChangeCallMissed: a call rang only on the Pixel, unanswered,
	// and never reached Link (the Gateway's missed report). Not sent
	// during quiet hours.
	GatewayChangeCallMissed GatewayChange = "call_missed"
	GatewayChangeWarning    GatewayChange = "warning"
	GatewayChangeRecovered  GatewayChange = "recovered"
)

// AllGatewayChanges lists every GatewayChange.
var AllGatewayChanges = []GatewayChange{
	GatewayChangePaired, GatewayChangeRemoved, GatewayChangeCallsOn, GatewayChangeCallsOff, GatewayChangeSMSOn, GatewayChangeSMSOff,
	GatewayChangeCallMissed, GatewayChangeWarning, GatewayChangeRecovered,
}

// GatewayPushTTL is how long a gateway.changed push may wait for an offline
// phone.
const GatewayPushTTL = time.Hour

// GatewayAlertText is the notification text of a gateway.changed push: the
// server puts it in the APNs alert, and the Android app shows the same words
// for the FCM data push. Both apps must keep these strings identical.
func GatewayAlertText(change GatewayChange) (title, body string) {
	switch change {
	case GatewayChangePaired:
		return "Gateway paired", "A Pixel is now Link's Gateway. If you didn't pair it, remove it in Settings › Gateway."
	case GatewayChangeRemoved:
		return "Gateway removed", "The Pixel is no longer Link's Gateway."
	case GatewayChangeCallsOn:
		return "Gateway calls on", "Calls can now go through the Gateway."
	case GatewayChangeCallsOff:
		return "Gateway calls off", "Calls no longer go through the Gateway."
	case GatewayChangeSMSOn:
		return "Gateway texts on", "Texts can now go through the Gateway."
	case GatewayChangeSMSOff:
		return "Gateway texts off", "Texts no longer go through the Gateway."
	case GatewayChangeWarning:
		return "Check the Pixel", "Open Gateway in Link to check power and device settings."
	case GatewayChangeRecovered:
		return "Pixel warning cleared", "The Pixel no longer reports a problem with power or device settings."
	case GatewayChangeCallMissed:
		return "Missed call on the Pixel", "A call rang only on the Pixel and didn't reach Link. Check the Pixel's recent calls."
	}
	return "", ""
}
