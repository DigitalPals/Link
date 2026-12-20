package contract

import (
	"fmt"
	"log/slog"
	"regexp"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

// The paired address and trust anchor are fixed. No host, dial string,
// transport, alternate line or routing switch is accepted from a profile.
const (
	VoicePath       = "/gateway/v1/voice"
	SIPPort         = 5061
	RegisterSeconds = 300
	IncomingTarget  = "link-incoming"
	CallerHeader    = "X-Link-Caller"
	VoiceCodecs     = "opus,ulaw,alaw"
)

var accountPattern = regexp.MustCompile(`^pixel-[0-9a-f]{32}$`)

type voiceProfile[T ~string] struct {
	Binding  T      `json:"binding"`
	Account  string `json:"account"`
	Password T      `json:"password"`
}

type VoiceProfile voiceProfile[Token]

func (VoiceProfile) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[voice profile]") }
func (VoiceProfile) LogValue() slog.Value       { return slog.StringValue("[voice profile]") }

func (p VoiceProfile) wire() any {
	return voiceProfile[string]{string(p.Binding), p.Account, string(p.Password)}
}

func (p VoiceProfile) Valid() bool {
	return p.Binding.Valid() && accountPattern.MatchString(p.Account) &&
		p.Password.Valid() && p.Password != p.Binding
}

func (p VoiceProfile) Matches(claim Claim) bool {
	return p.Valid() && claim.Valid() && p.Binding == claim.Binding && p.Password != claim.Credential
}

// CanProvisionVoice runs after authenticating the credential and binding.
// Provisioning precedes REGISTER and never authorizes a call.
func (c Challenge) CanProvisionVoice(selected, confirmed bool, report *Report, age time.Duration) bool {
	return selected && c.Enabled.Calls && c.current(confirmed, report, age)
}

// Registration describes one authenticated REGISTER, never an outbound
// registration. Measure age since acceptance, including sleep.
type Registration struct {
	Account         string
	Authenticated   bool
	LifetimeSeconds int
	Age             time.Duration
	Reachable       bool
	QualifyAge      time.Duration
}

func (Registration) Format(s fmt.State, _ rune)   { fmt.Fprint(s, "[registration]") }
func (Registration) LogValue() slog.Value         { return slog.StringValue("[registration]") }
func (Registration) MarshalJSON() ([]byte, error) { return nil, errSensitive }

func (r Registration) Current(account string) bool {
	return accountPattern.MatchString(account) && r.Account == account && r.Authenticated &&
		r.LifetimeSeconds > 0 && r.LifetimeSeconds <= RegisterSeconds &&
		r.Age >= 0 && r.Age < time.Duration(r.LifetimeSeconds)*time.Second
}

// Registered requires exactly one dynamic contact and recent qualification
// of that same contact. Supply every contact on the AoR, even if unreachable.
func Registered(account string, contacts []Registration) bool {
	if len(contacts) != 1 {
		return false
	}
	r := contacts[0]
	return r.Current(account) && r.Reachable && r.QualifyAge >= 0 && r.QualifyAge < ReportTTL
}

type Admission string

const (
	Admit   Admission = "admit"
	Busy    Admission = "busy"
	NoVoice Admission = "unavailable"
)

// Check under the line lock before reserving either direction. Only the
// operator's startup choice can select the Pixel. Never infer it from health.
func (r Routes) AdmitCall(selected, registered, occupied bool) Admission {
	if !selected {
		return NoVoice
	}
	// A lost registration can close the route without releasing the line.
	if occupied {
		return Busy
	}
	if !r.Calls || !registered {
		return NoVoice
	}
	return Admit
}

// DialTarget accepts only the exact Request-URI user after Link normalization.
func DialTarget(user string) bool {
	number, refusal := client.NormalizeOutbound(user)
	return refusal == "" && user == number
}

var callerPattern = regexp.MustCompile(`^\+[1-9][0-9]{5,14}$`)

// IncomingCaller reads only the authenticated Pixel header. Never recover a
// number from another SIP field if the presentation is missing or private.
func IncomingCaller(value string) client.RemoteParty {
	switch {
	case value == "restricted":
		return client.RemoteParty{Presentation: client.PresentationRestricted}
	case callerPattern.MatchString(value):
		return client.RemoteParty{Presentation: client.PresentationAllowed, Number: value}
	default:
		return client.RemoteParty{Presentation: client.PresentationUnavailable}
	}
}
