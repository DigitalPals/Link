package main

import (
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Doubt marks (docs/dutch-speech.md). A doubtful word keeps what Whisper
// heard and gets " (?)" after it; when a second decode or a spelling hint
// offers another spelling, that goes inside: "Janssen (? Jansen)". Nothing is
// ever replaced: the summary step reads the marks as "not sure".
const (
	doubtMark       = "(?)"
	doubtMarkPrefix = "(? "
)

// Thresholds on Whisper's token probabilities (the lowest token of a word).
const (
	// detailDoubtP: a name, number or other detail below this is doubtful.
	detailDoubtP = 0.60
	// wordDoubtP: any other word of 4+ letters below this is doubtful.
	wordDoubtP = 0.25
	// confirmP: a second decode that hears the same word at least this
	// sure removes the doubt.
	confirmP = 0.50
	// hintSimilarity: how close a heard word must be to a hinted word for
	// the hint to be offered as the other spelling.
	hintSimilarity = 0.75
	// altSimilarity: how close a word from the second decode must be to
	// count as its other reading of the same word.
	altSimilarity = 0.50
)

type whisperToken struct {
	Text string
	P    float64
}

// speechSegment is one Whisper segment during review.
type speechSegment struct {
	StartMS, EndMS int64
	Text           string
	Words          []*speechWord // nil when Whisper wrote no tokens
}

// speechWord is one spoken word with the confidence of its least sure token.
type speechWord struct {
	Text string  // as Whisper wrote it, with its punctuation
	P    float64 // lowest probability of its letter or digit tokens

	detail   bool   // a number, a name, a Dutch date or number word, or close to a hinted word
	doubtful bool   // gets a doubt mark
	alt      string // another reading, shown inside the mark
	hint     string // the hinted word it resembles, if any
}

// isSpecialToken reports whisper.cpp's special tokens ([_BEG_], [_TT_42],
// <|nl|>, ...), which -ojf lists among a segment's tokens.
func isSpecialToken(s string) bool {
	t := strings.TrimSpace(s)
	return (strings.HasPrefix(t, "[_") && strings.HasSuffix(t, "]")) ||
		(strings.HasPrefix(t, "<|") && strings.HasSuffix(t, "|>"))
}

// wordsFromTokens joins Whisper's sub-word tokens into words: a token that
// starts with a space starts a new word. Punctuation never lowers a word's
// confidence.
func wordsFromTokens(tokens []whisperToken) []*speechWord {
	var words []*speechWord
	var cur *speechWord
	for _, tok := range tokens {
		if isSpecialToken(tok.Text) || tok.Text == "" {
			continue
		}
		text := strings.ToValidUTF8(tok.Text, "")
		if cur == nil || strings.HasPrefix(text, " ") || strings.HasPrefix(text, "\t") {
			cur = &speechWord{P: 1}
			words = append(words, cur)
		}
		cur.Text += strings.TrimLeft(text, " \t")
		if hasLetterOrDigit(text) {
			p := tok.P
			if p != p || p < 0 { // NaN or nonsense
				p = 0
			}
			if p < cur.P {
				cur.P = p
			}
		}
	}
	out := words[:0]
	for _, w := range words {
		w.Text = cleanSegmentText(w.Text)
		if w.Text != "" {
			out = append(out, w)
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

func hasLetterOrDigit(s string) bool {
	for _, r := range s {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			return true
		}
	}
	return false
}

// splitWord separates leading and trailing punctuation from a word's core.
func splitWord(s string) (lead, core, trail string) {
	start := strings.IndexFunc(s, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) })
	if start < 0 {
		return s, "", ""
	}
	end := strings.LastIndexFunc(s, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) })
	_, size := utf8.DecodeRuneInString(s[end:])
	return s[:start], s[start : end+size], s[end+size:]
}

// wordKey is a word's comparison form: lower case, letters and digits only.
func wordKey(s string) string {
	var b strings.Builder
	for _, r := range s {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(unicode.ToLower(r))
		}
	}
	return b.String()
}

func hasDigit(s string) bool {
	return strings.IndexFunc(s, unicode.IsDigit) >= 0
}

// vocabEntry tracks one distinctive word extracted from the saved vocabulary,
// keeping the latest saved spelling, its recency index and partner words from
// multi-word entries ("Ingrid" for "Meyer" in "Ingrid Meyer").
type vocabEntry struct {
	spelled  string
	recency  int
	partners map[string]bool
}

// vocabIndex splits the spelling hints into distinctive words of three or more
// letters (excluding common Dutch/English function words and tussenvoegsels),
// keyed by wordKey. Later entries in terms represent more recently saved
// spellings and update recency and preferred capitalization.
func vocabIndex(terms []string) map[string]vocabEntry {
	words := make(map[string]vocabEntry)
	for idx, term := range terms {
		type part struct {
			key, core string
		}
		var parts []part
		for _, f := range strings.Fields(term) {
			_, core, _ := splitWord(f)
			k := wordKey(core)
			if utf8.RuneCountInString(k) < 3 || isHintStopword(k) {
				continue
			}
			parts = append(parts, part{key: k, core: core})
		}
		for _, p := range parts {
			e, ok := words[p.key]
			if !ok {
				e = vocabEntry{spelled: p.core, recency: idx}
			} else {
				e.spelled = p.core
				e.recency = idx
			}
			for _, other := range parts {
				if other.key == p.key || hasDigit(other.key) {
					continue
				}
				if e.partners == nil {
					e.partners = make(map[string]bool)
				}
				e.partners[other.key] = true
			}
			words[p.key] = e
		}
	}
	return words
}

func hasActivePartner(e vocabEntry, active map[string]bool) bool {
	if len(e.partners) == 0 || len(active) == 0 {
		return false
	}
	for p := range e.partners {
		if active[p] {
			return true
		}
	}
	return false
}

// closestHint returns the hinted word most like key, if it is close enough
// but not the same word. Ties prefer a hint whose multi-word partner appeared
// in this call, then the more recently saved spelling, then alphabetical order.
// When onlyPartner is true, only candidates with a partner in active qualify
// (used for clearly heard lowercase words right next to a contact's other word).
func closestHint(key string, hints map[string]vocabEntry, active map[string]bool, onlyPartner bool) (string, bool) {
	var best vocabEntry
	bestSim := 0.0
	bestPartner := false
	keyLen := utf8.RuneCountInString(key)
	sound := dutchSoundKey(key)
	for k, entry := range hints {
		if k == key {
			return "", false
		}
		if hasDigit(k) {
			continue
		}
		partner := hasActivePartner(entry, active)
		if onlyPartner && !partner {
			continue
		}
		// A Dutch spelling that sounds the same (Meyer, Meijer; Dyk, Dijk)
		// is as close as it gets. Only an exact sound match counts: a
		// looser one pairs different names.
		sim := 0.0
		if dutchSoundKey(k) == sound {
			sim = 1
		} else if n := utf8.RuneCountInString(k); float64(min(keyLen, n)) >= hintSimilarity*float64(max(keyLen, n)) {
			// Even a perfect prefix cannot reach the cutoff if lengths differ too much.
			sim = similarity(key, k)
		}
		if sim < hintSimilarity {
			continue
		}
		better := false
		switch {
		case sim != bestSim:
			better = sim > bestSim
		case partner != bestPartner:
			better = partner
		case entry.recency != best.recency:
			better = entry.recency > best.recency
		default:
			better = best.spelled == "" || entry.spelled < best.spelled
		}
		if better {
			best, bestSim, bestPartner = entry, sim, partner
		}
	}
	if bestSim >= hintSimilarity {
		return best.spelled, true
	}
	return "", false
}

// reviewWords decides which words are details and which are doubtful. It
// never changes a word.
func reviewWords(segs []*speechSegment, vocab []string) {
	reviewWordsWithContext(segs, vocab, nil, "nl")
}

func reviewWordsWithContext(segs []*speechSegment, vocab []string, prior []contract.WorkerSegment, lang string) {
	hints := vocabIndex(vocab)
	_, _, callCtx := collectCallContext(segs, prior)
	for _, seg := range segs {
		sentenceStart := true
		for i, w := range seg.Words {
			_, core, trail := splitWord(w.Text)
			if core == "" {
				continue
			}
			key := wordKey(core)
			_, exactHint := hints[key]
			first, _ := utf8.DecodeRuneInString(core)
			capitalized := unicode.IsUpper(first) && !sentenceStart
			w.detail = hasDigit(core) || capitalized || exactHint || isDetailWord(key, lang)
			// Do not suggest a stored name for a clearly heard common word
			// ("maar" vs "Maart") or for a number in an unrelated call.
			if !exactHint && !hasDigit(core) && utf8.RuneCountInString(key) >= 3 && !isHintStopword(key) {
				if unicode.IsUpper(first) || w.P < detailDoubtP {
					if hint, ok := closestHint(key, hints, callCtx.exact, false); ok {
						w.hint = hint
						w.detail = true
					}
				} else if neighbors := neighborKeys(seg.Words, i); len(neighbors) > 0 {
					// A clearly heard lowercase word right next to a contact's
					// other saved word ("Ingrid meyer" -> "Ingrid Meijer") can
					// still offer that contact's saved spelling.
					if hint, ok := closestHint(key, hints, neighbors, true); ok {
						w.hint = hint
						w.detail = true
					}
				}
			}
			switch {
			case exactHint && !hasDigit(core) && w.P >= wordDoubtP:
				// A plausible spelling match helps, but cannot confirm
				// a number or a word that was barely audible.
			case w.hint != "":
				w.doubtful = true
			case w.detail && w.P < detailDoubtP:
				w.doubtful = true
			case utf8.RuneCountInString(key) >= 4 && w.P < wordDoubtP:
				w.doubtful = true
			}
			sentenceStart = strings.ContainsAny(trail, ".?!")
		}
	}
}

func neighborKeys(words []*speechWord, idx int) map[string]bool {
	var out map[string]bool
	for _, j := range []int{idx - 1, idx + 1} {
		if j < 0 || j >= len(words) {
			continue
		}
		_, core, _ := splitWord(words[j].Text)
		k := wordKey(core)
		if utf8.RuneCountInString(k) < 3 || hasDigit(k) || isHintStopword(k) {
			continue
		}
		if out == nil {
			out = make(map[string]bool, 2)
		}
		out[k] = true
	}
	return out
}

// needsSecondLook reports whether any doubtful detail is worth decoding again.
func needsSecondLook(segs []*speechSegment) bool {
	for _, seg := range segs {
		if segmentNeedsSecondLook(seg) {
			return true
		}
	}
	return false
}

func segmentNeedsSecondLook(seg *speechSegment) bool {
	for _, w := range seg.Words {
		if w.doubtful && w.detail {
			return true
		}
	}
	return false
}

// A window may contain several names or a corrected amount. Align the two
// word sequences in order. Only use a match if every minimum-edit alignment
// pairs that word with the same word in the other reading.
func applySecondLook(segs []*speechSegment, again []*speechWord) {
	var first []*speechWord
	for _, seg := range segs {
		first = append(first, seg.Words...)
	}
	n, m := len(first), len(again)
	// A window lasts at most 28 s. Leave pathological repetitions marked.
	if n == 0 || m == 0 || n > 512 || m > 512 {
		return
	}
	keys := func(words []*speechWord) []string {
		out := make([]string, len(words))
		for i, w := range words {
			_, core, _ := splitWord(w.Text)
			// Separators matter: 12,50 and 1250 are different amounts.
			out[i] = strings.ToLower(core)
		}
		return out
	}
	a, b := keys(first), keys(again)
	cost := func(i, j int) int {
		if a[i] == b[j] {
			return 0
		}
		return 1
	}
	// Minimum edits for each pair of prefixes.
	d := make([][]int, n+1)
	for i := range d {
		d[i] = make([]int, m+1)
		for j := range d[i] {
			if i == 0 || j == 0 {
				d[i][j] = i + j
			} else {
				d[i][j] = min(d[i-1][j]+1, d[i][j-1]+1, d[i-1][j-1]+cost(i-1, j-1))
			}
		}
	}
	// Walk backwards through all optimal paths. A deletion or multiple
	// possible positions means the second pass cannot resolve this word.
	reachable := make([]bool, m+1)
	reachable[m] = true
	for i := n; i > 0; i-- {
		prev := make([]bool, m+1)
		match := -1
		ambiguous := false
		for j := m; j >= 0; j-- {
			if !reachable[j] {
				continue
			}
			if d[i][j] == d[i-1][j]+1 {
				prev[j] = true
				ambiguous = true
			}
			if j == 0 {
				continue
			}
			if d[i][j] == d[i][j-1]+1 {
				reachable[j-1] = true
			}
			if d[i][j] == d[i-1][j-1]+cost(i-1, j-1) {
				prev[j-1] = true
				if match >= 0 {
					ambiguous = true
				}
				match = j - 1
			}
		}
		reachable = prev
		w := first[i-1]
		if ambiguous || match < 0 || !w.doubtful || !w.detail {
			continue
		}
		other := again[match]
		x, y := a[i-1], b[match]
		if x == y {
			if other.P >= confirmP && w.hint == "" {
				w.doubtful = false
			}
		} else if other.P > w.P && hasDigit(x) == hasDigit(y) && similarity(x, y) >= altSimilarity {
			_, w.alt, _ = splitWord(other.Text)
		}
	}
}

// renderSegments turns reviewed segments into contract segments, with doubt
// marks after doubtful words.
func renderSegments(segs []*speechSegment, track contract.WorkerTrack) []contract.WorkerSegment {
	out := make([]contract.WorkerSegment, 0, len(segs))
	for _, seg := range segs {
		text := seg.Text
		if seg.Words != nil {
			text = cleanSegmentText(markedText(seg.Words))
		}
		if text == "" {
			continue
		}
		out = append(out, contract.WorkerSegment{
			Track:   track,
			StartMS: seg.StartMS,
			EndMS:   seg.EndMS,
			Text:    text,
		})
	}
	return out
}

func markedText(words []*speechWord) string {
	parts := make([]string, 0, len(words))
	for _, w := range words {
		if !w.doubtful {
			parts = append(parts, w.Text)
			continue
		}
		lead, core, trail := splitWord(w.Text)
		alt := w.alt
		if alt == "" {
			alt = w.hint
		}
		mark := doubtMark
		if alt != "" && !strings.EqualFold(alt, core) {
			mark = doubtMarkPrefix + alt + ")"
		}
		parts = append(parts, lead+core+" "+mark+trail)
	}
	return strings.Join(parts, " ")
}

// subtitleCredits are lines Whisper learned from subtitled video and writes
// on silence or noise. No phone caller says them as a standalone line, so a
// segment that is only such a line is dropped.
var subtitleCredits = []string{
	"ondertiteling door",
	"ondertiteld door",
	"ondertitels door",
	"ondertitels ingediend door",
	"ondertiteling ingediend door",
	"subtitles by",
	"bedankt voor het kijken",
	"vergeet niet te abonneren",
	"abonneer je op",
	"like en abonneer",
	"tot de volgende video",
	"thank you for watching",
	"thanks for watching",
	"please subscribe",
}

func isSubtitleCredit(text string) bool {
	lower := strings.ToLower(text)
	if strings.TrimRight(strings.TrimSpace(lower), ".!") == "amara.org" {
		return true
	}
	norm := strings.Join(strings.FieldsFunc(lower, func(r rune) bool {
		return !unicode.IsLetter(r) && !unicode.IsDigit(r)
	}), " ")
	for _, p := range subtitleCredits {
		if (norm == p || strings.HasPrefix(norm, p+" ")) && len(strings.Fields(norm)) <= 9 && !strings.ContainsAny(strings.TrimRight(lower, ".! "), "?!") {
			return true
		}
	}
	return false
}

// similarity is 1 minus the edit distance over the longer length, on runes.
func similarity(a, b string) float64 {
	ra, rb := []rune(a), []rune(b)
	n := max(len(ra), len(rb))
	if n == 0 {
		return 1
	}
	return 1 - float64(levenshtein(ra, rb))/float64(n)
}

func levenshtein(a, b []rune) int {
	prev := make([]int, len(b)+1)
	cur := make([]int, len(b)+1)
	for j := range prev {
		prev[j] = j
	}
	for i := 1; i <= len(a); i++ {
		cur[0] = i
		for j := 1; j <= len(b); j++ {
			cost := 1
			if a[i-1] == b[j-1] {
				cost = 0
			}
			cur[j] = min(prev[j]+1, cur[j-1]+1, prev[j-1]+cost)
		}
		prev, cur = cur, prev
	}
	return prev[len(b)]
}
