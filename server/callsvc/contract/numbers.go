package contract

import "strings"

// The service validates destinations before issuing a call. The Gateway
// accepts only canonical targets. Phones can join a call over SIP but
// cannot dial a number through the mobile dialplan.
//
//   - NL profiles: Dutch geographic and mobile numbers 01x-07x (0[1-7] + 8 digits),
//     085/088 (08[58] + 7 digits) and freephone 0800 (0800 + 4 to 7 digits),
//     written nationally (0...), as +31... or as 0031...;
//   - nl-odido only: exactly 1233 (Odido voicemail), returned as "1233", the only
//     result that is not E.164;
//   - be-generic only: Belgian mobile +324[5-9] and seven digits, no
//     national or 00 input and no Dutch destinations;
//   - emergency (112, 911 in every form) is refused: use the carrier dialer;
//   - premium rate 0900/0906/0909 is refused;
//   - every other + or 00 number is international and refused;
//   - keypad codes (* or #), every other short code and every other domestic
//     range (084, 087, 097, ...) are refused.
//
// Formatting characters a person may type (space, '-', '.', '(', ')') are
// ignored; anything else makes the number invalid.

// NumberError is the reason NormalizeOutbound refused a number. It is one of
// the number_* ErrorCodes.
type NumberError = ErrorCode

// maxDialInputLength bounds what the API accepts in "to" before parsing.
const maxDialInputLength = 32

// OdidoVoicemail is the one short code Link dials: Odido's voicemail.
const OdidoVoicemail = "1233"

// NormalizeOutbound validates a dialled number and returns it as canonical
// E.164, or OdidoVoicemail. On refusal it returns "" and the error
// code to send.
func NormalizeOutbound(raw string) (e164 string, refusal NumberError) {
	return ActiveDialingProfile().NormalizeOutbound(raw)
}

// NormalizeOutbound applies one profile to a dial string. All service entry
// points use the package function, which fixes the profile at startup.
func (p DialingProfile) NormalizeOutbound(raw string) (e164 string, refusal NumberError) {
	if len(raw) == 0 || len(raw) > maxDialInputLength {
		return "", ErrNumberInvalid
	}
	var b strings.Builder
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		switch {
		case c == ' ' || c == '-' || c == '.' || c == '(' || c == ')':
			continue
		case c >= '0' && c <= '9', c == '*', c == '#':
			b.WriteByte(c)
		case c == '+' && b.Len() == 0:
			b.WriteByte(c)
		default:
			return "", ErrNumberInvalid
		}
	}
	s := b.String()
	if len(s) < 2 {
		return "", ErrNumberInvalid
	}
	switch s {
	case "112", "911", "+31112", "0031112":
		return "", ErrNumberEmergency
	case OdidoVoicemail:
		if p.HasVoicemailShortcut() {
			return OdidoVoicemail, ""
		}
		return "", ErrNumberNotAllowed
	}
	if s[0] == '*' || s[0] == '#' {
		return "", ErrNumberNotAllowed
	}
	if strings.ContainsAny(s, "*#") {
		return "", ErrNumberInvalid
	}

	if p == BEGeneric {
		return belgianMobile(s)
	}
	if !p.isDutch() {
		return "", ErrNumberNotAllowed
	}

	// Convert Dutch international prefixes to the national leading 0.
	var national string
	switch {
	case strings.HasPrefix(s, "+31"):
		national = "0" + s[3:]
	case strings.HasPrefix(s, "0031"):
		national = "0" + s[4:]
	case strings.HasPrefix(s, "+"), strings.HasPrefix(s, "00") && len(s) > 2:
		// "00" alone is a short code.
		return "", ErrNumberInternational
	default:
		national = s
	}

	if isPremium(national) {
		return "", ErrNumberPremium
	}
	if allowedNational(national) {
		return "+31" + national[1:], ""
	}
	if national != s {
		// A +31 or 0031 destination outside the allowlist.
		return "", ErrNumberInternational
	}
	return "", ErrNumberNotAllowed
}

// Only explicit +32 mobile destinations. Belgian 04… numbers also look
// like Dutch national numbers, so never guess the country from those.
func belgianMobile(s string) (string, NumberError) {
	switch s {
	case "100", "101", "+32100", "+32101", "+32112", "+32911", "0032100", "0032101", "0032112", "0032911":
		return "", ErrNumberEmergency
	}
	if len(s) == 12 && strings.HasPrefix(s, "+324") && s[4] >= '5' && s[4] <= '9' && allDigits(s[5:]) {
		return s, ""
	}
	if strings.HasPrefix(s, "090") || strings.HasPrefix(s, "+3290") || strings.HasPrefix(s, "003290") {
		return "", ErrNumberPremium
	}
	if strings.HasPrefix(s, "+") || strings.HasPrefix(s, "00") && len(s) > 2 {
		return "", ErrNumberInternational
	}
	return "", ErrNumberNotAllowed
}

// isPremium matches 090[069] followed by at least one digit.
func isPremium(national string) bool {
	return len(national) >= 5 && strings.HasPrefix(national, "090") &&
		(national[3] == '0' || national[3] == '6' || national[3] == '9')
}

func allowedNational(n string) bool {
	if !allDigits(n) || n[0] != '0' {
		return false
	}
	if strings.HasPrefix(n, "0800") {
		// Freephone: 0800 + 4 to 7 digits.
		return len(n) >= 8 && len(n) <= 11
	}
	if len(n) != 10 {
		return false
	}
	if n[1] >= '1' && n[1] <= '7' {
		return true
	}
	return n[1] == '8' && (n[2] == '5' || n[2] == '8')
}

func allDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return s != ""
}

// RedactNumber is the only form in which a phone number may appear in a log
// line, metric label or push payload. It keeps the leading "+31" (or the
// first three characters) and the last two digits and masks the rest, so two
// calls from the same number can be told apart by a person reading logs
// without the number being recoverable:
//
//	+31612345678 -> +31*******78
//	0612345678   -> 061*****78
//	""           -> (none)
//	"anonymous"  -> (withheld)
//
// Inputs of six characters or fewer are fully masked.
func RedactNumber(n string) string {
	switch {
	case n == "":
		return "(none)"
	case !looksLikeNumber(n):
		return "(withheld)"
	case len(n) <= 6:
		return strings.Repeat("*", len(n))
	}
	return n[:3] + strings.Repeat("*", len(n)-5) + n[len(n)-2:]
}

func looksLikeNumber(n string) bool {
	for i := 0; i < len(n); i++ {
		c := n[i]
		if !(c >= '0' && c <= '9') && c != '+' {
			return false
		}
	}
	return true
}
