package contract

import (
	"strings"
	"unicode"
)

// Contact search (apps). The server does not use these; they exist so
// testdata/contact_search.json, which the Kotlin and Swift ports must pass,
// is checked by CI. An app shows a contact when SearchName matches its name
// or SearchNumber matches the key (ContactKey) of one of its numbers.

// SearchName reports whether a search query matches a name. Both strings are
// folded (foldSearchText): case and diacritics are ignored, whitespace is
// trimmed and runs of it become one space. An empty folded query matches
// nothing. Otherwise the name matches when the folded query is a prefix of
// the folded name at a word start: position 0, or right after a character
// that is not a letter or a digit. So "an" matches "Anna de Vries" and
// "Bakkerij Anker" but not "Daan Visser", "de vr" matches "Anna de Vries",
// "jan" matches "Anne-Jan" and "brien" matches "Femke O'Brien".
func SearchName(query, name string) bool {
	q := foldSearchText(query)
	if len(q) == 0 {
		return false
	}
	n := foldSearchText(name)
	for i := 0; i+len(q) <= len(n); i++ {
		if i > 0 && searchWordRune(n[i-1]) {
			continue
		}
		if runesHavePrefix(n[i:], q) {
			return true
		}
	}
	return false
}

// SearchNumber reports whether a search query matches a number, where number
// is a contact key (ContactKey output: "+" and digits, or a short code such
// as "1233"). Only the query's ASCII digits count; a leading "00" among them
// is dropped, and fewer than 2 digits match nothing. The digits match when
// they are a substring of the number's international digits (the key
// without "+") or, for a "+31" key, of its national digits ("0" and what
// follows "+31"). A short code has only its own digits. Anything that is not
// a key matches nothing. For "+31612345678", "0612", "612", "31612",
// "+31 6 12", "0031612" and "06-12" match; "0712" and "6" do not.
func SearchNumber(query, number string) bool {
	var b strings.Builder
	for i := 0; i < len(query); i++ {
		if c := query[i]; c >= '0' && c <= '9' {
			b.WriteByte(c)
		}
	}
	q := strings.TrimPrefix(b.String(), "00")
	if len(q) < 2 {
		return false
	}
	intl, plus := strings.CutPrefix(number, "+")
	if !allDigits(intl) {
		return false
	}
	if strings.Contains(intl, q) {
		return true
	}
	if national, ok := strings.CutPrefix(intl, "31"); plus && ok {
		return strings.Contains("0"+national, q)
	}
	return false
}

// foldSearchText folds a name or query for SearchName, character by
// character:
//
//  1. whitespace (unicode.IsSpace) is trimmed at both ends and every run of
//     it inside becomes one space;
//  2. combining diacritical marks (U+0300-U+036F) are dropped, as NFD
//     followed by removing marks does;
//  3. the character is case folded (simple case folding, here
//     ToLower(ToUpper(r)): "Å" and "å" both become "å");
//  4. a letter in searchFoldTable becomes its base letters ("å" -> "a",
//     "ø" -> "o", "ß" -> "ss", "æ" -> "ae", "ĳ" -> "ij").
func foldSearchText(s string) []rune {
	out := make([]rune, 0, len(s))
	space := false
	for _, r := range s {
		switch {
		case unicode.IsSpace(r):
			space = true
			continue
		case r >= 0x0300 && r <= 0x036f:
			continue
		}
		if space && len(out) > 0 {
			out = append(out, ' ')
		}
		space = false
		r = unicode.ToLower(unicode.ToUpper(r))
		if m, ok := searchFoldTable[r]; ok {
			out = append(out, []rune(m)...)
		} else {
			out = append(out, r)
		}
	}
	return out
}

// searchWordRune reports whether r continues a word: a letter or a decimal
// digit. A match may start only where the character before is not one.
func searchWordRune(r rune) bool {
	return unicode.IsLetter(r) || unicode.IsDigit(r)
}

func runesHavePrefix(s, prefix []rune) bool {
	if len(prefix) > len(s) {
		return false
	}
	for i := range prefix {
		if s[i] != prefix[i] {
			return false
		}
	}
	return true
}

// searchFoldTable maps the case-folded Latin letters with diacritics of
// Latin-1 Supplement (U+00C0-U+00FF) and Latin Extended-A (U+0100-U+017F) to
// their base letters, and the ligatures to their letters. NFD alone does not
// split ø đ ħ ł ŀ ŧ æ œ ĳ ß ð þ; the table covers them too. Case folding
// already turns ı into i and ſ into s, and İ into i. ĸ, ŉ and ŋ have no base
// letter and stay as they are, as do the non-letters × and ÷.
var searchFoldTable = func() map[rune]string {
	groups := []struct{ from, to string }{
		{"àáâãäåāăą", "a"},
		{"æ", "ae"},
		{"çćĉċč", "c"},
		{"ðďđ", "d"},
		{"èéêëēĕėęě", "e"},
		{"ĝğġģ", "g"},
		{"ĥħ", "h"},
		{"ìíîïĩīĭį", "i"},
		{"ĳ", "ij"},
		{"ĵ", "j"},
		{"ķ", "k"},
		{"ĺļľŀł", "l"},
		{"ñńņň", "n"},
		{"òóôõöøōŏő", "o"},
		{"œ", "oe"},
		{"ŕŗř", "r"},
		{"śŝşš", "s"},
		{"ß", "ss"},
		{"ţťŧ", "t"},
		{"þ", "th"},
		{"ùúûüũūŭůűų", "u"},
		{"ŵ", "w"},
		{"ýÿŷ", "y"},
		{"źżž", "z"},
	}
	m := map[rune]string{}
	for _, g := range groups {
		for _, r := range g.from {
			m[r] = g.to
		}
	}
	return m
}()
