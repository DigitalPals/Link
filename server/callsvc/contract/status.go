package contract

import (
	"time"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// Link's health for the apps' Status screen (GET /v1/status, section 4.11)
//
// One view of the server, the line, the Gateway and the phones, for every
// enabled device (they are all the owner's). Fixed states and numbers only:
// never a phone number, SMS text, token, SIM, cell or other identifier, and
// no device ID.

// LineRoute describes the configured path even when the Pixel is offline or unpaired.
type LineRoute string

const LineRouteGateway LineRoute = "gateway"

// AllLineRoutes lists every LineRoute.
var AllLineRoutes = []LineRoute{LineRouteGateway}

// LineRegistration is the last check of that route's SIP registration.
type LineRegistration string

const (
	LineRegistered   LineRegistration = "registered"
	LineUnregistered LineRegistration = "unregistered"
	// LineRegistrationUnknown: before the first check, while the check
	// itself fails, or when Link doesn't check it.
	LineRegistrationUnknown LineRegistration = "unknown"
)

// AllLineRegistrations lists every LineRegistration.
var AllLineRegistrations = []LineRegistration{LineRegistered, LineUnregistered, LineRegistrationUnknown}

// GatewayCharge is the Gateway's power, from its background evidence.
type GatewayCharge string

const (
	GatewayCharging  GatewayCharge = "charging"
	GatewayFull      GatewayCharge = "full"
	GatewayPaused    GatewayCharge = "paused" // on external power, not charging
	GatewayUnplugged GatewayCharge = "unplugged"
)

// AllGatewayCharges lists every GatewayCharge.
var AllGatewayCharges = []GatewayCharge{GatewayCharging, GatewayFull, GatewayPaused, GatewayUnplugged}

// StatusResponse is GET /v1/status.
type StatusResponse struct {
	Server  ServerHealth  `json:"server"`
	Line    LineHealth    `json:"line"`
	Gateway GatewayHealth `json:"gateway"`
	// Phones lists every enabled device, oldest first.
	Phones []PhoneHealth `json:"phones"`
}

// ServerHealth is link-callsvc itself.
type ServerHealth struct {
	Version   string    `json:"version"`
	StartedAt time.Time `json:"started_at"`
	// ARIConnected: the call service reaches Asterisk.
	ARIConnected bool `json:"ari_connected"`
	// StorageWritable: the call service can save its state.
	StorageWritable bool `json:"storage_writable"`
	ActiveCalls     int  `json:"active_calls"`
}

// LineHealth is the phone line: how calls reach Link, whether that route
// is registered, texts, and the line issues announced to the phones.
type LineHealth struct {
	Route        LineRoute        `json:"route"`
	Registration LineRegistration `json:"registration"`
	SMS          SMSAvailability  `json:"sms"`
	// Issues lists the issues announced down to the phones (line.status)
	// and not yet restored, in AllLineIssues order; empty when none.
	Issues []LineIssue `json:"issues"`
}

// GatewayHealth is the Gateway's part of the status.
type GatewayHealth struct {
	State GatewayState `json:"state"`
	// Online: a report under 30 seconds old.
	Online bool              `json:"online"`
	Calls  GatewayRouteState `json:"calls"`
	SMS    GatewayRouteState `json:"sms"`
	// LastSeenAt and AppVersion are GET /v1/gateway's.
	LastSeenAt *time.Time `json:"last_seen_at,omitempty"`
	AppVersion string     `json:"app_version,omitempty"`
	// Radio is the latest mobile reception while it is fresh.
	Radio *GatewayRadio `json:"radio,omitempty"`
	// RadioHistory is the last 24 hours of reception in 5-minute buckets,
	// oldest first, only buckets with a sample; empty when none. Kept
	// across a restart; a new or ended pairing empties it.
	RadioHistory []GatewayRadioBucket `json:"radio_history"`
	// Battery is from the Gateway's fresh report while it carries
	// background evidence (both switches on).
	Battery *GatewayBattery `json:"battery,omitempty"`
}

// GatewayRadioBucketDuration is one bucket of GatewayHealth.RadioHistory.
const GatewayRadioBucketDuration = 5 * time.Minute

// GatewayRadioHistory is how far back GatewayHealth.RadioHistory goes.
const GatewayRadioHistory = 24 * time.Hour

// GatewayRadioBucket is five minutes of the Gateway's reception.
type GatewayRadioBucket struct {
	// At is when the bucket begins, on a 5-minute boundary, UTC.
	At time.Time `json:"at"`
	// Low and High are the fewest and most bars of its samples (0-4).
	Low  int `json:"low"`
	High int `json:"high"`
	// RAT is the most common network kind of its samples.
	RAT GatewayRAT `json:"rat"`
	// NoService: at least one sample's service was not in.
	NoService bool `json:"no_service"`
}

// GatewayBattery is the Gateway's battery: percent 0-100 and temperature in
// tenths of a degree Celsius (-500 to 1000), from its background evidence.
// The rest comes from the same fresh report's battery, which a Gateway
// sends when Link accepts it; all four are absent without one:
// Health and Care always together, Cycles when Android gives a count, and
// CareLimitPercent exactly while Care is on (GatewayBatteryCareValid).
type GatewayBattery struct {
	Percent          int                  `json:"percent"`
	Charge           GatewayCharge        `json:"charge"`
	DeciC            int                  `json:"deci_c"`
	Health           GatewayBatteryHealth `json:"health,omitempty"`
	Cycles           *int                 `json:"cycles,omitempty"`
	Care             GatewayBatteryCare   `json:"care,omitempty"`
	CareLimitPercent *int                 `json:"care_limit_percent,omitempty"`
}

func (b *GatewayBattery) valid() bool {
	return containsValue(AllGatewayCharges, b.Charge) && b.Percent >= 0 && b.Percent <= 100 &&
		b.DeciC >= -500 && b.DeciC <= 1000 && GatewayBatteryCareValid(b.Health, b.Cycles, b.Care, b.CareLimitPercent)
}

// PhoneHealth is one enabled phone. No ID, token or SIP account.
type PhoneHealth struct {
	Name       string   `json:"name"`
	Platform   Platform `json:"platform"`
	AppVersion string   `json:"app_version"`
	// PushReady: Link can ring it: a registered call push token and a
	// configured sender for its provider.
	PushReady bool `json:"push_ready"`
	// ThisDevice: the phone that asked.
	ThisDevice bool       `json:"this_device"`
	LastSeenAt *time.Time `json:"last_seen_at,omitempty"`
}

// StatusPollInterval is how often an app polls GET /v1/status while its
// Status screen is visible.
const StatusPollInterval = 5 * time.Second

// Validate checks a status as the service builds it.
func (s StatusResponse) Validate() *FieldError {
	switch {
	case s.Server.Version == "" || s.Server.StartedAt.IsZero() || s.Server.ActiveCalls < 0:
		return fieldErr(ErrInvalidField, "server")
	case !containsValue(AllLineRoutes, s.Line.Route) || !containsValue(AllLineRegistrations, s.Line.Registration) ||
		!containsValue(AllSMSAvailabilities, s.Line.SMS) || s.Line.Issues == nil:
		return fieldErr(ErrInvalidField, "line")
	}
	for _, issue := range s.Line.Issues {
		if !containsValue(AllLineIssues, issue) {
			return fieldErr(ErrInvalidField, "line")
		}
	}
	if fe := s.Gateway.Validate(); fe != nil {
		return fe
	}
	if s.Phones == nil {
		return fieldErr(ErrInvalidField, "phones")
	}
	this := 0
	for _, p := range s.Phones {
		if p.Name == "" || !utf8.ValidString(p.Name) || !containsValue(AllPlatforms, p.Platform) {
			return fieldErr(ErrInvalidField, "phones")
		}
		if p.ThisDevice {
			this++
		}
	}
	if this > 1 {
		return fieldErr(ErrInvalidField, "phones")
	}
	return nil
}

// Validate checks the Gateway's part of a status.
func (g GatewayHealth) Validate() *FieldError {
	paired := g.State == GatewayPaired || g.State == GatewayLegacyTrial
	switch {
	case !containsValue(AllGatewayStates, g.State) ||
		!containsValue(AllGatewayRouteStates, g.Calls) || !containsValue(AllGatewayRouteStates, g.SMS):
		return fieldErr(ErrInvalidField, "gateway")
	case g.Online && !paired, g.LastSeenAt != nil && !paired, g.AppVersion != "" && !GatewayAppVersion(g.AppVersion):
		return fieldErr(ErrInvalidField, "gateway")
	case g.Radio != nil && (!paired || !g.Online || !g.Radio.valid()):
		return fieldErr(ErrInvalidField, "gateway.radio")
	case g.Battery != nil && (!g.Online || !g.Battery.valid()):
		return fieldErr(ErrInvalidField, "gateway.battery")
	case g.RadioHistory == nil || len(g.RadioHistory) > int(GatewayRadioHistory/GatewayRadioBucketDuration)+1:
		return fieldErr(ErrInvalidField, "gateway.radio_history")
	}
	for i, b := range g.RadioHistory {
		if b.At.IsZero() || b.At.Location() != time.UTC || !b.At.Equal(b.At.Truncate(GatewayRadioBucketDuration)) ||
			b.Low < 0 || b.Low > b.High || b.High > GatewayLevelMax || !containsValue(AllGatewayRATs, b.RAT) ||
			i > 0 && !g.RadioHistory[i-1].At.Before(b.At) {
			return fieldErr(ErrInvalidField, "gateway.radio_history")
		}
	}
	return nil
}
