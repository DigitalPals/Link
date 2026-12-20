package contract

import (
	"time"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// Phones: manage the enrolled phones from the apps (section 4.13)
//
// Every enabled phone may list the phones, rename one, disable or enable
// one, and remove one, from any allowed network: a lost phone must be cut
// off from wherever the owner is. Making a code to add a phone works only
// from the home LAN (ErrHomeLANOnly). The apps ask for a fingerprint, face
// or the phone's passcode before they show any of it.
//
// No lock-out, checked in the same critical section as the change:
//
//   - the acting phone must still be enabled and not removed;
//   - disabling or removing the acting phone itself is 409 device_self
//     (DELETE /v1/devices/self stays the way to sign this phone out);
//   - removing a phone that is already removed answers 204, never 401;
//   - recovery is the admin socket (link-callsvc device), as before.
//
// Notices (server.changed, fixed texts, no names), to every enabled phone
// except the acting one: phone_disabled, phone_enabled and phone_removed
// for a change that changed something, phone_added when a phone enrolls,
// enrollment_code_created when an app makes a code. phone_disabled and
// phone_removed also go to the phone they are about: the server takes its
// push address before the change. A rename, a PATCH that changes nothing
// and a repeated removal send none.

// PhoneView is one enrolled phone in GET /v1/devices: the Status screen's
// phone row plus its ID, whether it is enabled and when it enrolled. Never
// a SIP username, token, push token or key.
type PhoneView struct {
	DeviceID   DeviceID `json:"device_id"`
	Name       string   `json:"name"`
	Platform   Platform `json:"platform"`
	Enabled    bool     `json:"enabled"`
	AppVersion string   `json:"app_version"`
	// PushReady: Link can ring it: enabled, a registered call push token
	// and a configured sender for its provider. False while disabled.
	PushReady bool `json:"push_ready"`
	// ThisDevice: the phone that asked. The apps offer no disable or
	// remove for it.
	ThisDevice bool       `json:"this_device"`
	CreatedAt  time.Time  `json:"created_at"`
	LastSeenAt *time.Time `json:"last_seen_at,omitempty"`
}

// DevicesResponse is GET /v1/devices: every enrolled phone, enabled or
// disabled, oldest first (created_at, then device_id). Removed phones are
// left out.
type DevicesResponse struct {
	Devices []PhoneView `json:"devices"`
}

// UpdateDeviceRequest is PATCH /v1/devices/{device_id}: a new name, enabled
// or disabled, or both. At least one field. The answer is 200 with the
// phone's PhoneView after the change (unchanged when nothing changed).
//
//   - an empty request: invalid_field "enabled";
//   - a name that isn't 1-64 characters of text without control
//     characters: invalid_field "name";
//   - an unknown or removed device: 404 not_found;
//   - "enabled": false for the acting phone: 409 device_self;
//   - "enabled": true past MaxEnabledDevices: 409 device_limit_reached.
//
// Disabling has the admin's effect: no pushes, 403 device_disabled for its
// API calls, its SIP account removed until it is enabled again, and its
// event stream gets the device event.
type UpdateDeviceRequest struct {
	Name    *string `json:"name,omitempty"`
	Enabled *bool   `json:"enabled,omitempty"`
}

// Validate checks an UpdateDeviceRequest on its own; the server checks
// the device and the acting phone.
func (r UpdateDeviceRequest) Validate() *FieldError {
	if r.Enabled == nil && r.Name == nil {
		return fieldErr(ErrInvalidField, "enabled")
	}
	if r.Name != nil && !validText(*r.Name, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "name")
	}
	return nil
}

// POST /v1/devices/{device_id}/revoke removes a phone, with no body: 204.
// It has the effect of DELETE /v1/devices/self on that phone. The acting
// phone itself is 409 device_self; an unknown device 404 not_found; an
// already removed one 204 again, with no notice.

// AppEnrollmentCodeTTL is how long a code made in an app works.
const AppEnrollmentCodeTTL = 10 * time.Minute

// AppEnrollmentCodeRequest is POST /v1/enrollment-codes: a one-time code to
// add a phone, made in an app. The answer is 201 CreateEnrollmentCodeResponse,
// like the admin's. Unlike the admin's request it has no ttl_s: the code
// works for AppEnrollmentCodeTTL.
//
//   - Home LAN only: a request from elsewhere, Tailscale included, or while
//     Link's not-home list isn't configured, is 403 home_lan_only.
//   - One open code: a new one replaces the open one, which stops working.
//   - The code records the phone that made it. It stops working when that
//     phone is disabled or removed.
//   - Enrolling with it also needs the home LAN: from elsewhere it answers
//     403 enrollment_code_invalid like any unusable code, and counts as a
//     failed attempt. As always, the first request uses the code up.
//   - DeviceName is the suggested name, as in the admin request.
type AppEnrollmentCodeRequest struct {
	DeviceName string `json:"device_name"`
}

// Validate checks an AppEnrollmentCodeRequest.
func (r AppEnrollmentCodeRequest) Validate() *FieldError {
	if !validText(r.DeviceName, MaxDeviceNameLength) {
		return fieldErr(ErrInvalidField, "device_name")
	}
	return nil
}

// Validate checks a DevicesResponse as the service builds it: valid
// phones, oldest first, unique IDs, exactly one this_device (the asking
// phone, which is enabled), push_ready only while enabled.
func (r DevicesResponse) Validate() *FieldError {
	if r.Devices == nil {
		return fieldErr(ErrInvalidField, "devices")
	}
	this := 0
	seen := map[DeviceID]bool{}
	for i, d := range r.Devices {
		if !d.DeviceID.Valid() || seen[d.DeviceID] || d.Name == "" || !utf8.ValidString(d.Name) ||
			!containsValue(AllPlatforms, d.Platform) || d.CreatedAt.IsZero() || d.PushReady && !d.Enabled {
			return fieldErr(ErrInvalidField, "devices")
		}
		seen[d.DeviceID] = true
		if d.ThisDevice {
			this++
			if !d.Enabled {
				return fieldErr(ErrInvalidField, "devices")
			}
		}
		if i > 0 {
			prev := r.Devices[i-1]
			if d.CreatedAt.Before(prev.CreatedAt) || d.CreatedAt.Equal(prev.CreatedAt) && d.DeviceID <= prev.DeviceID {
				return fieldErr(ErrInvalidField, "devices")
			}
		}
	}
	if this != 1 {
		return fieldErr(ErrInvalidField, "devices")
	}
	return nil
}
