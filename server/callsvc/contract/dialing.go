package contract

import "os"

// DialingProfile is a closed set of country and carrier policies. A client
// or a Gateway report must never select or extend the service's policy.
type DialingProfile string

const (
	NLOdido   DialingProfile = "nl-odido"
	NLGeneric DialingProfile = "nl-generic"
	BEGeneric DialingProfile = "be-generic"
)

func (p DialingProfile) isDutch() bool { return p == NLOdido || p == NLGeneric }

// HasVoicemailShortcut governs both user calls and the Gateway voice self-test.
func (p DialingProfile) HasVoicemailShortcut() bool { return p == NLOdido }

// Snapshot the process setting once. In particular a retry, an SMS journal
// entry and a Gateway SIP target must all see the same policy.
var activeDialingProfile = dialingProfile(os.LookupEnv("LINK_DIALING_PROFILE"))

func dialingProfile(value string, set bool) DialingProfile {
	if !set {
		return NLOdido // Existing installations predate the setting.
	}
	switch p := DialingProfile(value); p {
	case NLOdido, NLGeneric, BEGeneric:
		return p
	}
	return "" // Explicit empty and unknown settings fail closed.
}

// ActiveDialingProfile reports the startup selection, or "" for invalid configuration.
func ActiveDialingProfile() DialingProfile { return activeDialingProfile }
