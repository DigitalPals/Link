package contract

import "strings"

// ContactKey is the reference implementation of the contact number key the
// apps use to match a number Link shows (a call's remote.number, an SMS peer,
// a history number) with a number in the phone's own address book. Both
// sides go through the same key and match on exact equality. The server does
// not use it; it exists so testdata/contact_numbers.json, which the Kotlin
// and Swift ports (ContactNumber.key) must pass, is checked by CI.
//
// The rules, in order:
//
//  1. Drop a leading "tel:" (any case).
//  2. Cut at the first extension marker: ',' ';' 'p' 'P' 'w' 'W' 'x' 'X',
//     or "ext" (any case).
//  3. Remove whitespace (the Unicode White_Space characters: U+0009-U+000D,
//     U+0020, U+0085, U+00A0, U+1680, U+2000-U+200A, U+2028, U+2029,
//     U+202F, U+205F, U+3000), format and direction marks (U+200B-U+200F,
//     U+202A-U+202E, U+2060-U+2069, U+FEFF), and '-' '.' '/' '(' ')' and
//     the dashes U+2010-U+2015.
//  4. What remains must be an optional leading '+' and ASCII digits;
//     otherwise there is no key.
//  5. A leading "00" becomes "+".
//  6. "+310" followed by a digit becomes "+31" and the rest (the
//     "+31 (0)6..." form).
//  7. In Dutch profiles, without '+', one leading '0' followed by 1-9
//     becomes "+31" and the rest without the 0.
//  8. Anything else keeps its digits as they are (short codes like 1233, 112).
//  9. A result with fewer than 3 or more than 15 digits has no key.
//
// ok is false when there is no key (alphanumeric SMS senders, for example).
func ContactKey(raw string) (key string, ok bool) {
	s := raw
	// 1. tel:
	if len(s) >= 4 && strings.EqualFold(s[:4], "tel:") {
		s = s[4:]
	}
	// 2. Extension markers.
	for i := 0; i < len(s); i++ {
		if len(s)-i >= 3 && strings.EqualFold(s[i:i+3], "ext") {
			s = s[:i]
			break
		}
		if strings.IndexByte(",;pPwWxX", s[i]) >= 0 {
			s = s[:i]
			break
		}
	}
	// 3 and 4. Drop separators; keep only an optional leading '+' and digits.
	var b strings.Builder
	for _, r := range s {
		switch {
		case contactSeparator(r):
			continue
		case r >= '0' && r <= '9':
			b.WriteRune(r)
		case r == '+' && b.Len() == 0:
			b.WriteRune(r)
		default:
			return "", false
		}
	}
	s = b.String()
	// 5. 00 -> +
	if strings.HasPrefix(s, "00") {
		s = "+" + s[2:]
	}
	switch {
	case len(s) >= 5 && strings.HasPrefix(s, "+310"):
		// 6. +31 (0)6... (s[4] is a digit: only digits follow the '+')
		s = "+31" + s[4:]
	case ActiveDialingProfile().isDutch() && len(s) >= 2 && s[0] == '0' && s[1] >= '1' && s[1] <= '9':
		// 7. National
		s = "+31" + s[1:]
	}
	// 8. Anything else stays as it is.
	// 9.
	digits := strings.TrimPrefix(s, "+")
	if len(digits) < 3 || len(digits) > 15 {
		return "", false
	}
	return s, true
}

func contactSeparator(r rune) bool {
	switch {
	case r >= 0x09 && r <= 0x0d, r == ' ', r == 0x85, r == 0xa0, r == 0x1680,
		r >= 0x2000 && r <= 0x200a, r == 0x2028, r == 0x2029, r == 0x202f, r == 0x205f, r == 0x3000:
		return true // White_Space
	case r >= 0x200b && r <= 0x200f, r >= 0x202a && r <= 0x202e, r >= 0x2060 && r <= 0x2069, r == 0xfeff:
		return true // format and direction marks
	case r == '-', r == '.', r == '/', r == '(', r == ')', r >= 0x2010 && r <= 0x2015:
		return true
	}
	return false
}
