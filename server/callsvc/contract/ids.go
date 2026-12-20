package contract

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"strings"
)

// CallID is the one server-side identifier of a call. It is a lowercase,
// canonical, random (version 4) UUID so that iOS can use it unchanged as the
// CallKit call UUID and Android as the Core-Telecom call id.
type CallID string

// DeviceID identifies one enrolled device. Same format as CallID.
type DeviceID string

// MessageID identifies one SMS message in the shared inbox. Same format as CallID.
type MessageID string

// NewCallID returns a fresh random call id.
func NewCallID() CallID { return CallID(newUUIDv4()) }

// NewDeviceID returns a fresh random device id.
func NewDeviceID() DeviceID { return DeviceID(newUUIDv4()) }

// NewMessageID returns a fresh random SMS message id.
func NewMessageID() MessageID { return MessageID(newUUIDv4()) }

// Valid reports whether id is a lowercase canonical version 4 UUID.
func (id CallID) Valid() bool { return validUUIDv4(string(id)) }

// Valid reports whether id is a lowercase canonical version 4 UUID.
func (id DeviceID) Valid() bool { return validUUIDv4(string(id)) }

// Valid reports whether id is a lowercase canonical version 4 UUID.
func (id MessageID) Valid() bool { return validUUIDv4(string(id)) }

func newUUIDv4() string {
	var b [16]byte
	mustRandom(b[:])
	b[6] = (b[6] & 0x0f) | 0x40 // version 4
	b[8] = (b[8] & 0x3f) | 0x80 // RFC 4122 variant
	return formatUUID(b)
}

func formatUUID(b [16]byte) string {
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}

func validUUIDv4(s string) bool {
	if len(s) != 36 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return false
			}
		default:
			if !isLowerHex(c) {
				return false
			}
		}
	}
	if s[14] != '4' {
		return false
	}
	switch s[19] {
	case '8', '9', 'a', 'b':
		return true
	}
	return false
}

func isLowerHex(c byte) bool { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') }

func mustRandom(b []byte) {
	if _, err := rand.Read(b); err != nil {
		// crypto/rand never fails on supported platforms; a failure means the
		// system cannot produce secrets, so refusing to continue is correct.
		panic(fmt.Sprintf("crypto/rand: %v", err))
	}
}

// ---------------------------------------------------------------------------
// Device API token

// APITokenPrefix starts every device API token, so a leaked token is easy to
// recognise in a scan and never mistaken for another secret.
const APITokenPrefix = "lnkd_"

// apiTokenRandomBytes is the token's entropy: 256 bits.
const apiTokenRandomBytes = 32

// APITokenLength is the full length of a device API token.
var APITokenLength = len(APITokenPrefix) + base64.RawURLEncoding.EncodedLen(apiTokenRandomBytes)

// NewAPIToken returns a fresh device API token. The server returns it to the
// device exactly once and stores only HashSecret(token).
func NewAPIToken() string {
	b := make([]byte, apiTokenRandomBytes)
	mustRandom(b)
	return APITokenPrefix + base64.RawURLEncoding.EncodeToString(b)
}

// ValidAPITokenFormat reports whether s looks like a device API token. It
// says nothing about whether the token is enrolled.
func ValidAPITokenFormat(s string) bool {
	if len(s) != APITokenLength || !strings.HasPrefix(s, APITokenPrefix) {
		return false
	}
	return isBase64URL(s[len(APITokenPrefix):])
}

// ---------------------------------------------------------------------------
// SIP password

// sipPasswordRandomBytes gives 192 bits; the base64url form is 32 characters
// and never contains characters that need escaping in pjsip.conf.
const sipPasswordRandomBytes = 24

// SIPPasswordLength is the length of a device SIP password.
var SIPPasswordLength = base64.RawURLEncoding.EncodedLen(sipPasswordRandomBytes)

// NewSIPPassword returns a fresh per-device SIP password.
func NewSIPPassword() string {
	b := make([]byte, sipPasswordRandomBytes)
	mustRandom(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// ValidSIPPasswordFormat reports whether s has the SIP password format.
func ValidSIPPasswordFormat(s string) bool {
	return len(s) == SIPPasswordLength && isBase64URL(s)
}

func isBase64URL(s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

// ---------------------------------------------------------------------------
// Join token

// JoinTokenLength is the length of a join token: 128 random bits as lowercase
// hex, so it is a valid Asterisk extension character set.
const JoinTokenLength = 32

// NewJoinToken returns a fresh one-time join token.
func NewJoinToken() string {
	b := make([]byte, JoinTokenLength/2)
	mustRandom(b)
	return hex.EncodeToString(b)
}

// ValidJoinTokenFormat reports whether s has the join token format.
func ValidJoinTokenFormat(s string) bool {
	if len(s) != JoinTokenLength {
		return false
	}
	for i := 0; i < len(s); i++ {
		if !isLowerHex(s[i]) {
			return false
		}
	}
	return true
}

// ---------------------------------------------------------------------------
// Enrollment code

// EnrollmentCodeLength is the number of significant characters in a one-time
// enrollment code: 12 Crockford base32 characters, 60 bits.
const EnrollmentCodeLength = 12

const crockfordAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

// NewEnrollmentCode returns a fresh one-time enrollment code in its canonical
// form (12 characters, no separators). Use FormatEnrollmentCode for display.
func NewEnrollmentCode() string {
	b := make([]byte, EnrollmentCodeLength)
	mustRandom(b)
	out := make([]byte, EnrollmentCodeLength)
	for i, v := range b {
		out[i] = crockfordAlphabet[v&31]
	}
	return string(out)
}

// NormalizeEnrollmentCode turns what a person typed or scanned into the
// canonical code: separators (space, '-') are dropped, letters are upper-cased
// and the Crockford look-alikes are mapped (O to 0, I and L to 1). ok is false
// when the result is not exactly EnrollmentCodeLength valid characters.
func NormalizeEnrollmentCode(s string) (code string, ok bool) {
	var b strings.Builder
	for _, r := range s {
		switch {
		case r == ' ' || r == '-':
			continue
		case r >= 'a' && r <= 'z':
			r -= 'a' - 'A'
		}
		switch r {
		case 'O':
			r = '0'
		case 'I', 'L':
			r = '1'
		}
		if r > 127 || !strings.ContainsRune(crockfordAlphabet, r) {
			return "", false
		}
		b.WriteRune(r)
	}
	if b.Len() != EnrollmentCodeLength {
		return "", false
	}
	return b.String(), true
}

// FormatEnrollmentCode groups a canonical code for display: XXXX-XXXX-XXXX.
func FormatEnrollmentCode(code string) string {
	if len(code) != EnrollmentCodeLength {
		return code
	}
	return code[0:4] + "-" + code[4:8] + "-" + code[8:12]
}

// ---------------------------------------------------------------------------
// Storing secrets

// HashSecret is how the server stores API tokens and enrollment codes: the
// lowercase hex SHA-256 of the canonical value. The values are random with at
// least 60 bits of entropy and are rate-limited, so an unsalted fast hash is
// enough; the point is that the state file never holds a usable secret.
func HashSecret(secret string) string {
	sum := sha256.Sum256([]byte(secret))
	return hex.EncodeToString(sum[:])
}

// SecretMatches compares a presented secret with a stored HashSecret value in
// constant time.
func SecretMatches(presented, storedHash string) bool {
	got := HashSecret(presented)
	return subtle.ConstantTimeCompare([]byte(got), []byte(storedHash)) == 1
}
