package main

import "strings"

// Dutch details written as words. Whisper often writes a date or a number
// in words ("dinsdag drie maart", "vijfentwintig euro"), and a doubtful one
// matters as much as a doubtful "3-3" or "25". These words count as details
// in the review, so an unsure one gets a doubt mark and a second listen, and
// the summary step never states it as fact (llama.go, tentativeDetail).

var dutchDateWords = map[string]bool{
	"maandag": true, "dinsdag": true, "woensdag": true, "donderdag": true,
	"vrijdag": true, "zaterdag": true, "zondag": true,
	"januari": true, "februari": true, "maart": true, "april": true, "mei": true, "juni": true,
	"juli": true, "augustus": true, "september": true, "oktober": true, "november": true, "december": true,
}

var (
	dutchUnits = []string{"een", "twee", "drie", "vier", "vijf", "zes", "zeven", "acht", "negen"}
	dutchTeens = []string{"tien", "elf", "twaalf", "dertien", "veertien", "vijftien", "zestien",
		"zeventien", "achttien", "negentien"}
	dutchTens = []string{"twintig", "dertig", "veertig", "vijftig", "zestig", "zeventig", "tachtig", "negentig"}
	// Ordinals that do not just add -de or -ste to the cardinal.
	dutchIrregularOrdinals = []string{"eerste", "derde", "achtste"}
)

var englishDateWords = map[string]bool{
	"monday": true, "tuesday": true, "wednesday": true, "thursday": true,
	"friday": true, "saturday": true, "sunday": true,
	// "april", "september", "november", "december" are already in dutchDateWords.
	// "may" is omitted because the modal verb ("may I") is far more common.
	"january": true, "february": true, "march": true, "june": true,
	"july": true, "august": true, "october": true,
}

var (
	englishUnits = []string{"two", "three", "four", "five", "six", "seven", "eight", "nine"}
	englishTeens = []string{"eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
		"seventeen", "eighteen", "nineteen"}
	englishTens = []string{"twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"}
	// Ordinals that differ from cardinal + "th" or are used in compounds.
	// "second" alone is excluded ("wait a second"), while "twentysecond" counts.
	englishOrdinals = map[string]bool{
		"first": true, "third": true, "fourth": true, "fifth": true, "sixth": true,
		"seventh": true, "eighth": true, "ninth": true, "tenth": true, "eleventh": true,
		"twelfth": true, "thirteenth": true, "fourteenth": true, "fifteenth": true,
		"sixteenth": true, "seventeenth": true, "eighteenth": true, "nineteenth": true,
		"twentieth": true, "thirtieth": true, "fortieth": true, "fiftieth": true,
		"sixtieth": true, "seventieth": true, "eightieth": true, "ninetieth": true,
		"hundredth": true, "thousandth": true,
	}
	englishCompoundTailOrdinals = []string{"first", "second", "third", "fourth", "fifth",
		"sixth", "seventh", "eighth", "ninth"}
)

// isDetailWord reports a Dutch or English weekday, month or number word.
// Mixed Dutch-English calls regularly mix English weekdays or numbers into
// Dutch speech ("Thursday om 15:00", "twenty-five euro"). "ten" is treated
// as a detail only on English tracks because Dutch uses "ten" as a common
// preposition ("ten minste", "ten slotte").
func isDetailWord(key, lang string) bool {
	if isDutchDetailWord(key) {
		return true
	}
	return isEnglishDetailWord(key, lang)
}

func isEnglishDetailWord(key, lang string) bool {
	key = foldAccents(key)
	if key == "" || key == "one" || key == "may" {
		return false
	}
	if englishDateWords[key] {
		return true
	}
	if key == "ten" {
		return strings.HasPrefix(strings.ToLower(strings.TrimSpace(lang)), "en")
	}
	return isEnglishNumberWord(key)
}

func isEnglishNumberWord(s string) bool {
	if s == "zero" || s == "hundred" || s == "thousand" ||
		oneOf(s, englishUnits) || oneOf(s, englishTeens) || oneOf(s, englishTens) ||
		englishOrdinals[s] {
		return true
	}
	// Hyphenated English compounds lose their hyphen in wordKey:
	// "twenty-five" -> "twentyfive", "twenty-second" -> "twentysecond".
	for _, t := range englishTens {
		if rest, ok := strings.CutPrefix(s, t); ok && rest != "" {
			if rest == "one" || oneOf(rest, englishUnits) || oneOf(rest, englishCompoundTailOrdinals) {
				return true
			}
		}
	}
	return false
}

// isDutchDetailWord reports a weekday, a month or a Dutch number word
// (cardinal or ordinal, "drieëntwintig", "tweehonderdvijftig", "achttiende").
// It takes a word's comparison key (wordKey). "een" alone is left out: it is
// far more often the article than the number.
func isDutchDetailWord(key string) bool {
	key = foldAccents(key)
	if dutchDateWords[key] {
		return true
	}
	if key == "een" || key == "" {
		return false
	}
	return isDutchNumberWord(key)
}

func isDutchNumberWord(s string) bool {
	if s == "nul" || dutchCardinal(s) {
		return true
	}
	for _, o := range dutchIrregularOrdinals {
		if s == o || (strings.HasSuffix(s, o) && dutchCardinalPrefix(strings.TrimSuffix(s, o))) {
			return true
		}
	}
	for _, suffix := range []string{"ste", "de"} {
		if base, ok := strings.CutSuffix(s, suffix); ok && base != "" && dutchCardinal(base) {
			return true
		}
	}
	return false
}

// dutchCardinalPrefix accepts the hundreds or thousands before an irregular
// ordinal: "honderd" in "honderdeerste", "tweeduizend" in "tweeduizendderde".
func dutchCardinalPrefix(s string) bool {
	return (strings.HasSuffix(s, "honderd") || strings.HasSuffix(s, "duizend")) && dutchCardinal(s)
}

// dutchCardinal parses s as a Dutch cardinal below one million written as
// one word: [below1000] "duizend" [below1000] | below1000.
func dutchCardinal(s string) bool {
	if head, tail, ok := strings.Cut(s, "duizend"); ok {
		return (head == "" || dutchBelow1000(head)) && (tail == "" || dutchBelow1000(tail))
	}
	return dutchBelow1000(s)
}

func dutchBelow1000(s string) bool {
	if head, tail, ok := strings.Cut(s, "honderd"); ok {
		return (head == "" || oneOf(head, dutchUnits)) && (tail == "" || dutchBelow100(tail))
	}
	return dutchBelow100(s)
}

func dutchBelow100(s string) bool {
	if oneOf(s, dutchUnits) || oneOf(s, dutchTeens) || oneOf(s, dutchTens) {
		return true
	}
	for _, u := range dutchUnits {
		if rest, ok := strings.CutPrefix(s, u); ok {
			if t, ok := strings.CutPrefix(rest, "en"); ok && oneOf(t, dutchTens) {
				return true
			}
		}
	}
	return false
}

func oneOf(s string, list []string) bool {
	for _, v := range list {
		if s == v {
			return true
		}
	}
	return false
}

// accentFold maps the accented letters of Dutch and its loanwords to plain ones.
var accentFold = strings.NewReplacer(
	"á", "a", "à", "a", "â", "a", "ä", "a", "é", "e", "è", "e", "ê", "e", "ë", "e",
	"í", "i", "ì", "i", "î", "i", "ï", "i", "ó", "o", "ò", "o", "ô", "o", "ö", "o",
	"ú", "u", "ù", "u", "û", "u", "ü", "u", "ç", "c", "ñ", "n", "ÿ", "y",
)

// foldAccents lower-cases s and drops accents: "tweeëntwintig" ->
// "tweeentwintig", "Hélène" -> "helene".
func foldAccents(s string) string {
	return accentFold.Replace(strings.ToLower(s))
}

// hintStopwords are short Dutch/English function words and Dutch tussenvoegsels
// (>= 3 letters) that commonly sit inside saved multi-word names ("Van der
// Meulen", "Het Klaverblad", "The Office"). Ignoring them as standalone keys
// keeps common speech from triggering name hints or false call-context hits.
var hintStopwords = map[string]bool{
	"aan": true, "bij": true, "dan": true, "dat": true, "den": true,
	"der": true, "des": true, "die": true, "dit": true, "een": true,
	"het": true, "met": true, "naar": true, "onder": true, "ook": true,
	"over": true, "ten": true, "ter": true, "tot": true, "uit": true,
	"van": true, "voor": true, "zijn": true,
	"and": true, "for": true, "from": true, "the": true, "with": true,
}

func isHintStopword(key string) bool {
	return hintStopwords[foldAccents(key)]
}

// dutchSoundKey is a rough key for Dutch spellings that sound alike, used
// only to offer a saved spelling as the other reading of a heard name: uij/uy
// and ui; ij, y and ei; au and ou; c and k; ph and f; th and t; dt, final d
// as t, final sch as s; doubled letters as one. "Meyer", "Meijer" and "Meier";
// "Bruijn", "Bruin" and "Bruyn"; "Bosch" and "Bos"; "Claassen" and "Klaasen";
// "Brand" and "Brandt" match. It never replaces a word.
func dutchSoundKey(key string) string {
	s := foldAccents(key)
	for _, r := range [][2]string{
		{"uij", "ui"}, {"uy", "ui"}, {"ij", "ei"}, {"y", "ei"}, {"ae", "aa"}, {"ph", "f"}, {"th", "t"},
		{"qu", "kw"}, {"ck", "k"}, {"x", "ks"}, {"au", "ou"}, {"dt", "t"},
	} {
		s = strings.ReplaceAll(s, r[0], r[1])
	}
	if len(s) > 3 && strings.HasSuffix(s, "sch") {
		s = s[:len(s)-2]
	}
	rs := []rune(s)
	out := make([]rune, 0, len(rs))
	for i, r := range rs {
		if r == 'c' {
			if i+1 < len(rs) && (rs[i+1] == 'e' || rs[i+1] == 'i') {
				r = 's'
			} else {
				r = 'k'
			}
		}
		if r == 'd' && i == len(rs)-1 {
			r = 't'
		}
		if len(out) > 0 && out[len(out)-1] == r {
			continue
		}
		out = append(out, r)
	}
	return string(out)
}
