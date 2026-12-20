package contract

import (
	"strings"
	"testing"
	"unicode/utf8"
)

func TestShortSummary(t *testing.T) {
	long := strings.Repeat("woord ", 40) + "einde."
	cases := []struct{ about, in, want string }{
		{"empty", "", ""},
		{"blank lines only", "\n \n\t\n", ""},
		{"one sentence", "De beller vroeg naar de offerte.", "De beller vroeg naar de offerte."},
		{"the first of several", "De beller vroeg naar de offerte. Hij belt morgen terug. Verder niets.", "De beller vroeg naar de offerte."},
		{"labelled lines skipped", "Afspraak: dinsdag 10:00\nTerugbellen: morgen\n\nDe tandarts verzet de afspraak. Meer niet.", "De tandarts verzet de afspraak."},
		{"labelled lines after the paragraph", "The caller asked about the invoice! It is paid.\n\nCall back: tomorrow\nPromise: send it", "The caller asked about the invoice!"},
		{"a preamble label alone", "Samenvatting:\nHet pakket komt vrijdag. Graag tekenen.", "Het pakket komt vrijdag."},
		{"a wrapped sentence", "De beller wil\nde afspraak verzetten. Daarna niets.", "De beller wil de afspraak verzetten."},
		{"abbreviations and times", "Hij komt o.a. om ca. 10.30 langs. Prima.", "Hij komt o.a. om ca. 10.30 langs."},
		{"a colon after a number is no label", "Om 10:00 belde de garage. De auto is klaar.", "Om 10:00 belde de garage."},
		{"markdown and a bullet", "- **De garage** belde over de `auto`. Klaar.", "De garage belde over de auto."},
		{"white space folded", "  De   beller\tvroeg  iets.  ", "De beller vroeg iets."},
		{"no sentence end", "De beller vroeg iets", "De beller vroeg iets"},
		{"cut at a word", long, strings.TrimSpace(strings.Repeat("woord ", 26)) + "…"},
	}
	for _, c := range cases {
		got := ShortSummary(c.in)
		if got != c.want {
			t.Errorf("%s: ShortSummary(%q) = %q, want %q", c.about, c.in, got, c.want)
		}
		if n := utf8.RuneCountInString(got); n > MaxHistorySummaryRunes || got != "" && !validText(got, MaxHistorySummaryRunes) {
			t.Errorf("%s: %q is no valid summary (%d runes)", c.about, got, n)
		}
	}
	// One long word is cut inside it.
	if got := ShortSummary(strings.Repeat("a", 300)); utf8.RuneCountInString(got) != MaxHistorySummaryRunes || !strings.HasSuffix(got, "…") {
		t.Errorf("long word: %q", got)
	}
}
