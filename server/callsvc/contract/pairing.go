package contract

import "time"

// PairingMode is public on the home LAN. A client must echo the mode it
// showed the owner, so a stale setup screen can never submit a join.
type PairingMode string

const (
	PairingSetup       PairingMode = "setup"
	PairingJoin        PairingMode = "join"
	PairingLocked      PairingMode = "locked"
	PairingSetupWindow             = 15 * time.Minute
)

// Both joining and changing the PIN draw from the same budget.
var PairingFailures = []RateLimit{{Count: 5, Window: 15 * time.Minute}, {Count: 20, Window: 24 * time.Hour}}

type PairingStatus struct {
	Mode PairingMode `json:"mode"`
}

type PairingRequest struct {
	Mode       PairingMode       `json:"mode"`
	PIN        string            `json:"pin"`
	Platform   Platform          `json:"platform"`
	DeviceName string            `json:"device_name"`
	AppVersion string            `json:"app_version"`
	Push       *PushRegistration `json:"push,omitempty"`
}

type PairingPINRequest struct {
	PIN        string `json:"pin"`
	CurrentPIN string `json:"current_pin,omitempty"`
}

func validPIN(pin string) bool {
	if len(pin) != 6 {
		return false
	}
	for i := range len(pin) {
		if pin[i] < '0' || pin[i] > '9' {
			return false
		}
	}
	return true
}

// Device returns just the device fields shared with one-time enrollment.
func (r PairingRequest) Device() EnrollRequest {
	return EnrollRequest{Platform: r.Platform, DeviceName: r.DeviceName, AppVersion: r.AppVersion, Push: r.Push}
}

func (r PairingRequest) Validate() *FieldError {
	if r.Mode != PairingSetup && r.Mode != PairingJoin {
		return fieldErr(ErrInvalidField, "mode")
	}
	if !validPIN(r.PIN) {
		return fieldErr(ErrInvalidField, "pin")
	}
	return r.Device().validateDevice()
}

func (r PairingPINRequest) Validate() *FieldError {
	if !validPIN(r.PIN) {
		return fieldErr(ErrInvalidField, "pin")
	}
	if r.CurrentPIN != "" && !validPIN(r.CurrentPIN) {
		return fieldErr(ErrInvalidField, "current_pin")
	}
	return nil
}
