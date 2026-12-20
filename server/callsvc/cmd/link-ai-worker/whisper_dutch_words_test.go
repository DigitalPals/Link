package main

import (
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestDutchDetailWords(t *testing.T) {
	for _, w := range []string{"dinsdag", "Maart", "december", "nul", "drie", "elf", "vijfentwintig",
		"tweeëntwintig", "tweehonderdvierendertig", "honderdvijftig", "tweeduizend", "duizendtweehonderd",
		"eerste", "derde", "achtste", "achttiende", "eenentwintigste", "honderdeerste", "zesde"} {
		if !isDutchDetailWord(wordKey(w)) {
			t.Errorf("%q should be a detail", w)
		}
	}
	for _, w := range []string{"een", "maar", "vieren", "achter", "eenheid", "zeventigers", "honderden", "de", "ste", ""} {
		if isDutchDetailWord(wordKey(w)) {
			t.Errorf("%q should not be a detail", w)
		}
	}
}

func TestBilingualDetailWords(t *testing.T) {
	for _, w := range []string{"Tuesday", "thursday", "February", "March", "fifteen", "twenty-five", "forty", "thousand", "first", "third", "twenty-second"} {
		if !isDetailWord(wordKey(w), "nl") {
			t.Errorf("%q should be a detail in mixed nl/en speech", w)
		}
	}
	// Ambiguous common words stay non-details; Dutch "ten" ("ten minste") is
	// only treated as a detail on English tracks.
	for _, w := range []string{"one", "may", "second", "ten"} {
		if isDetailWord(wordKey(w), "nl") {
			t.Errorf("%q should not be a detail in Dutch", w)
		}
	}
	if !isDetailWord("ten", "en") {
		t.Error(`"ten" should be a detail on English tracks`)
	}
	// Mixed Dutch-English turn: sentence-start English weekday and lowercase
	// English number word both get doubt marks and request a second listen.
	seg := reviewed(nil,
		tok(" Thursday", 0.45), tok(" om", 0.99), tok(" fifteen", 0.40), tok(" euro", 0.99),
		tok(" ten", 0.45), tok(" minste.", 0.99))
	if got := markedText(seg.Words); got != "Thursday (?) om fifteen (?) euro ten minste." {
		t.Fatalf("mixed detail marks = %q", got)
	}
	if !needsSecondLook([]*speechSegment{seg}) {
		t.Fatal("doubtful English weekday/number in mixed speech must request a second listen")
	}
}

func TestDutchSoundKey(t *testing.T) {
	for _, pair := range [][2]string{{"Meyer", "Meijer"}, {"Meier", "Meijer"}, {"Claassen", "Klaasen"}, {"Brand", "Brandt"},
		{"Janssen", "Jansen"}, {"Dykstra", "Dijkstra"}, {"Philips", "Filips"}, {"Thijs", "Tijs"}, {"Ruïne", "ruine"},
		{"Bruijn", "Bruin"}, {"Bruijn", "Bruyn"}, {"Kuijpers", "Kuipers"}, {"Bosch", "Bos"}, {"Visch", "Vis"}} {
		if a, b := dutchSoundKey(wordKey(pair[0])), dutchSoundKey(wordKey(pair[1])); a != b {
			t.Errorf("%q -> %q, %q -> %q: want the same key", pair[0], a, pair[1], b)
		}
	}
	if dutchSoundKey("bakker") == dutchSoundKey("visser") || dutchSoundKey("cees") != "ses" {
		t.Fatal("unrelated names must differ")
	}
}

func TestReviewOffersDutchSpellingThatSoundsAlike(t *testing.T) {
	// Meyer and Meijer are only 0.67 alike letter by letter, too far for a
	// hint before; they sound the same.
	seg := reviewed(sanitizeVocabulary([]string{"Ingrid Meijer", "Van Dijk"}),
		tok(" Met", 0.99), tok(" Ingrid", 0.97), tok(" Meyer", 0.95), tok(" van", 0.99), tok(" Dyk", 0.9), tok(".", 0.9))
	if got := markedText(seg.Words); got != "Met Ingrid Meyer (? Meijer) van Dyk (? Dijk)." {
		t.Fatal(got)
	}
	// Words that only partly sound alike get no other spelling; Fisser
	// still gets Visser from the letter rule (0.83 alike).
	other := reviewed([]string{"Romaanse", "Visser"}, tok(" De", .99), tok(" Roemeense", .95), tok(" Fisser", .95))
	if got := markedText(other.Words); got != "De Roemeense Fisser (? Visser)" {
		t.Fatal(got)
	}
	// Clearly heard common words are left alone, sounding alike or not.
	common := reviewed([]string{"Mei", "Weijers"}, tok(" Ik", .95), tok(" wijs", .95), tok(" mei", .95), tok(" wijzer", .95))
	if got := markedText(common.Words); got != "Ik wijs mei wijzer" {
		t.Fatal(got)
	}
}

func TestReviewMarksDoubtfulDutchDateAndNumberWords(t *testing.T) {
	seg := reviewed(nil,
		tok(" Uw", 0.99), tok(" afspraak", 0.97), tok(" op", 0.99), tok(" dinsdag", 0.45), tok(" drie", 0.9),
		tok(" maart", 0.5), tok(" kost", 0.95), tok(" vijfen", 0.98), tok("twintig", 0.4), tok(" euro", 0.95),
		tok(" voor", 0.95), tok(" een", 0.3), tok(" controle", 0.9), tok(".", 0.9))
	if got := markedText(seg.Words); got != "Uw afspraak op dinsdag (?) drie maart (?) kost vijfentwintig (?) euro voor een controle." {
		t.Fatal(got)
	}
	if !needsSecondLook([]*speechSegment{seg}) {
		t.Fatal("a doubtful date must ask for a second listen")
	}
	sure := reviewed(nil, tok(" Op", 0.99), tok(" dinsdag", 0.9), tok(" drie", 0.92), tok(" maart", 0.95))
	if needsSecondLook([]*speechSegment{sure}) || markedText(sure.Words) != "Op dinsdag drie maart" {
		t.Fatal("a clear date must stay as heard")
	}
}

func TestSummaryInputHidesDoubtfulDutchDetails(t *testing.T) {
	seg := contract.WorkerSegment{Track: contract.WorkerTrackRemote, Text: "Kom (dinsdag (?)) om half drie (?), een afspraak (?) voor vijfentwintig (?) euro."}
	got := formatSegmentLine(seg, "nl")
	want := "[00:00] Andere partij: Kom ([?]) om half [?], een afspraak (?) voor [?] euro."
	if got != want {
		t.Fatalf("got  %q\nwant %q", got, want)
	}
}
