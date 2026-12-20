package contract

import (
	"strings"
	"unicode"
	"unicode/utf8"
)

// MaxHistorySummaryRunes caps HistoryEntry.Summary.
const MaxHistorySummaryRunes = 160

// maxSummaryLabelRunes bounds the label of a labelled line ("Afspraak:",
// "Call back:").
const maxSummaryLabelRunes = 24

// ShortSummary is the line a call's history row shows: the first sentence
// of the transcript's summary. The worker writes an opening sentence about
// the outcome, then for a short call up to 5 sentences in all, or for a
// longer call paragraphs up to about a page, then, after a blank line,
// labelled lines such as "Afspraak: …" or "Call back: …"
// (cmd/link-ai-worker, buildFinalSystemPrompt). ShortSummary skips
// blank and labelled lines (a label is one to three words of letters
// before a colon), takes the first sentence of what remains, folds its
// white space, and cuts it at a word with "…" when it is longer than
// MaxHistorySummaryRunes. It is "" when nothing is left.
func ShortSummary(summary string) string {
	var para []string
	for _, line := range strings.Split(summary, "\n") {
		line = cleanSummaryLine(line)
		if line == "" || summaryLabelled(line) {
			if len(para) > 0 {
				break
			}
			continue
		}
		para = append(para, line)
	}
	if len(para) == 0 {
		return ""
	}
	return cutAtWord(firstSentence(strings.Join(para, " ")), MaxHistorySummaryRunes)
}

// cleanSummaryLine folds white space and control characters to single
// spaces, drops markdown emphasis and a leading bullet, and trims.
func cleanSummaryLine(line string) string {
	line = strings.NewReplacer("**", "", "__", "", "`", "").Replace(line)
	line = strings.Join(strings.FieldsFunc(line, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || r == utf8.RuneError
	}), " ")
	for _, bullet := range []string{"- ", "* ", "• "} {
		line = strings.TrimPrefix(line, bullet)
	}
	return strings.TrimSpace(line)
}

// summaryLabelled reports whether line starts with a label: one to three
// words of letters, at most maxSummaryLabelRunes, then a colon.
func summaryLabelled(line string) bool {
	label, _, ok := strings.Cut(line, ":")
	if !ok || label == "" || utf8.RuneCountInString(label) > maxSummaryLabelRunes {
		return false
	}
	words := strings.Fields(label)
	if len(words) == 0 || len(words) > 3 {
		return false
	}
	for _, w := range words {
		for _, r := range w {
			if !unicode.IsLetter(r) && r != '-' {
				return false
			}
		}
	}
	return true
}

// firstSentence is s up to and including the first ".", "!", "?" or "…"
// that ends a sentence: followed by the end, or by a space and a capital
// letter or a quote (so "o.a. de" and "ca. 10.30" don't end one).
func firstSentence(s string) string {
	rs := []rune(s)
	for i, r := range rs {
		if r != '.' && r != '!' && r != '?' && r != '…' {
			continue
		}
		if i == len(rs)-1 {
			return s
		}
		if rs[i+1] != ' ' || i+2 >= len(rs) {
			continue
		}
		if next := rs[i+2]; unicode.IsUpper(next) || next == '"' || next == '\'' || next == '“' || next == '‘' {
			return string(rs[:i+1])
		}
	}
	return s
}

// cutAtWord returns s when it has at most max runes, and otherwise its
// longest start that ends at a word and leaves room for "…", without
// trailing punctuation, plus "…".
func cutAtWord(s string, max int) string {
	s = strings.TrimSpace(s)
	rs := []rune(s)
	if len(rs) <= max {
		return s
	}
	cut := rs[:max-1]
	if i := lastSpace(cut); i > 0 && rs[max-1] != ' ' {
		cut = cut[:i]
	}
	out := strings.TrimRightFunc(string(cut), func(r rune) bool {
		return unicode.IsSpace(r) || r == ',' || r == ';' || r == ':' || r == '-' || r == '–'
	})
	return out + "…"
}

func lastSpace(rs []rune) int {
	for i := len(rs) - 1; i >= 0; i-- {
		if rs[i] == ' ' {
			return i
		}
	}
	return -1
}
