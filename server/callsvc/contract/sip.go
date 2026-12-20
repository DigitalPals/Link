package contract

import (
	"errors"
	"net/url"
	"strings"
)

// SIP naming shared by the service, the Asterisk configuration it writes and
// the apps.

// StasisApp is the ARI application name the dialplan hands calls to.
const StasisApp = "link"

// SIPRealm is the digest realm of every device endpoint.
const SIPRealm = "link"

// SIPUsernamePrefix starts every device SIP username / PJSIP endpoint name.
const SIPUsernamePrefix = "dev-"

// SIPUsername is the PJSIP endpoint, auth and AOR name of a device:
// "dev-" + the device id without dashes (36 characters).
func SIPUsername(id DeviceID) string {
	return SIPUsernamePrefix + strings.ReplaceAll(string(id), "-", "")
}

// DeviceIDFromSIPUsername reverses SIPUsername.
func DeviceIDFromSIPUsername(u string) (DeviceID, bool) {
	if !strings.HasPrefix(u, SIPUsernamePrefix) {
		return "", false
	}
	h := u[len(SIPUsernamePrefix):]
	if len(h) != 32 {
		return "", false
	}
	id := DeviceID(h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32])
	return id, id.Valid()
}

// JoinExtensionPrefix starts the dialled extension of a join leg: the
// extension is "attach" followed directly by the 32-hex join token, e.g.
// attach0f1e2d3c4b5a69788796a5b4c3d2e1f0.
//
// The prefix is chosen so that it means the same thing literally and inside
// an Asterisk "_" pattern: in patterns X, Z and N (either case) are digit
// wildcards, '.' and '!' are wildcards, '[' opens a character class and '-'
// is ignored, so a prefix like "link-join-" would never match. "attach" has
// none of those characters, no phone number starts with a letter, and no
// separator is needed because the token has a fixed length.
const JoinExtensionPrefix = "attach"

// JoinDialplanPattern is the exact [from-mobile] extension pattern that hands
// join legs to Stasis(link,join). The '.' matches the token; the service, not
// the dialplan, decides whether the token is valid.
const JoinDialplanPattern = "_" + JoinExtensionPrefix + "."

// JoinExtension is the extension a device dials to join a call.
func JoinExtension(token string) string { return JoinExtensionPrefix + token }

// ParseJoinExtension extracts the join token from a dialled extension.
func ParseJoinExtension(ext string) (token string, ok bool) {
	if !strings.HasPrefix(ext, JoinExtensionPrefix) {
		return "", false
	}
	t := ext[len(JoinExtensionPrefix):]
	return t, ValidJoinTokenFormat(t)
}

// JoinSIPHeader is set by the app on the join INVITE with the call id, so the
// app's SIP stack and logs can match the INVITE to the CallKit / Telecom call.
// The service does not trust it: the token decides.
const JoinSIPHeader = "X-Link-Call-Id"

// ---------------------------------------------------------------------------
// Enrollment URI

// EnrollURIScheme and host of the enrollment link shown as a QR code.
const (
	EnrollURIScheme = "link"
	EnrollURIHost   = "enroll"
)

// EnrollInfo is what an enrollment QR code carries.
type EnrollInfo struct {
	// APIBaseURL is https://<host>:<port> with no path, the address the phone
	// should use on the LAN (the app may also be given a Tailscale name later).
	APIBaseURL string
	// Code is the canonical one-time enrollment code.
	Code string
	// SPKIPin is the base64url (no padding) SHA-256 of the API server
	// certificate's SubjectPublicKeyInfo. The app pins it for every request.
	SPKIPin string
}

// BuildEnrollURI encodes info as link://enroll?v=1&api=...&code=...&pin=...
func BuildEnrollURI(info EnrollInfo) (string, error) {
	if err := info.validate(); err != nil {
		return "", err
	}
	q := url.Values{}
	q.Set("v", "1")
	q.Set("api", info.APIBaseURL)
	q.Set("code", info.Code)
	q.Set("pin", info.SPKIPin)
	u := url.URL{Scheme: EnrollURIScheme, Host: EnrollURIHost, RawQuery: q.Encode()}
	return u.String(), nil
}

// ParseEnrollURI decodes an enrollment link; the code is normalised.
func ParseEnrollURI(s string) (EnrollInfo, error) {
	u, err := url.Parse(s)
	if err != nil {
		return EnrollInfo{}, errors.New("enroll uri: malformed")
	}
	if u.Scheme != EnrollURIScheme || u.Host != EnrollURIHost {
		return EnrollInfo{}, errors.New("enroll uri: not a link enrollment uri")
	}
	q := u.Query()
	if q.Get("v") != "1" {
		return EnrollInfo{}, errors.New("enroll uri: unsupported version")
	}
	code, ok := NormalizeEnrollmentCode(q.Get("code"))
	if !ok {
		return EnrollInfo{}, errors.New("enroll uri: invalid code")
	}
	info := EnrollInfo{APIBaseURL: q.Get("api"), Code: code, SPKIPin: q.Get("pin")}
	return info, info.validate()
}

func (info EnrollInfo) validate() error {
	u, err := url.Parse(info.APIBaseURL)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.Port() == "" ||
		(u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.User != nil || u.Fragment != "" {
		return errors.New("enroll uri: api must be https://host:port")
	}
	if _, ok := NormalizeEnrollmentCode(info.Code); !ok {
		return errors.New("enroll uri: invalid code")
	}
	if len(info.SPKIPin) != 43 || !isBase64URL(info.SPKIPin) {
		return errors.New("enroll uri: pin must be base64url sha-256")
	}
	return nil
}
