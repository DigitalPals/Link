package main

import (
	"context"
	"fmt"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// parsedSummary splits a Dutch plain-text summary into its lead overview and
// its labelled item lines so factual checks verify section-level meaning
// (appointments, who promised what, amounts, cancellations) rather than mere
// whole-string keyword hits.
type parsedSummary struct {
	raw           string
	lead          string
	appointments  []string
	ownerActions  []string
	remoteActions []string
	callbacks     []string
	unclear       []string
}

func parseDutchSummary(summary string) parsedSummary {
	var p parsedSummary
	p.raw = strings.ToLower(summary)
	var leadLines []string
	for _, rawLine := range strings.Split(summary, "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}
		lower := strings.ToLower(line)
		switch {
		case strings.HasPrefix(lower, "afspraak:"):
			p.appointments = append(p.appointments, strings.TrimSpace(strings.TrimPrefix(lower, "afspraak:")))
		case strings.HasPrefix(lower, "jouw actie:"):
			p.ownerActions = append(p.ownerActions, strings.TrimSpace(strings.TrimPrefix(lower, "jouw actie:")))
		case strings.HasPrefix(lower, "actie andere partij:"):
			p.remoteActions = append(p.remoteActions, strings.TrimSpace(strings.TrimPrefix(lower, "actie andere partij:")))
		case strings.HasPrefix(lower, "terugbellen:"):
			p.callbacks = append(p.callbacks, strings.TrimSpace(strings.TrimPrefix(lower, "terugbellen:")))
		case strings.HasPrefix(lower, "nog onduidelijk:"):
			p.unclear = append(p.unclear, strings.TrimSpace(strings.TrimPrefix(lower, "nog onduidelijk:")))
		default:
			leadLines = append(leadLines, lower)
		}
	}
	p.lead = strings.Join(leadLines, "\n")
	return p
}

// summaryExpectation encodes structured factual assertions for a call summary.
// Each [][]string field is an AND of OR-groups: every inner group must match
// at least one alternative in that section.
type summaryExpectation struct {
	leadMustAny        [][]string
	leadForbid         []string
	forbidAppointment  bool
	appointmentMustAny [][]string
	appointmentForbid  []string
	ownerMustAny       [][]string
	ownerOrCbMustAny   [][]string
	ownerForbid        []string
	remoteMustAny      [][]string
	remoteForbid       []string
	callbackMustAny    [][]string
	callbackForbid     []string
	fullMustAny        [][]string
	fullForbid         []string
}

// Keep word stems for Dutch inflections, but compare amounts and clock
// times as whole values. For example, 1.385,50 cannot confirm 385,50.
var summaryNumber = regexp.MustCompile(`[-−]?[0-9]+([.,:][0-9]+)*`)

func containsFact(text, fact string) bool {
	if len(fact) > 0 && fact[0] >= '0' && fact[0] <= '9' {
		return slices.Contains(summaryNumber.FindAllString(text, -1), fact)
	}
	return strings.Contains(text, strings.ToLower(fact))
}

func containsAny(haystack string, alts []string) bool {
	for _, a := range alts {
		if containsFact(haystack, a) {
			return true
		}
	}
	return false
}

func checkGroups(sectionName, text string, groups [][]string) []string {
	var errs []string
	for _, g := range groups {
		if !containsAny(text, g) {
			errs = append(errs, fmt.Sprintf("%s missing any of %q", sectionName, g))
		}
	}
	return errs
}

func checkForbid(sectionName, text string, forbidden []string) []string {
	var errs []string
	for _, f := range forbidden {
		if containsFact(text, f) {
			errs = append(errs, fmt.Sprintf("%s must not contain %q", sectionName, f))
		}
	}
	return errs
}

func checkDutchSummary(summary string, exp summaryExpectation) []string {
	p := parseDutchSummary(summary)
	appts := strings.Join(p.appointments, "\n")
	owner := strings.Join(p.ownerActions, "\n")
	remote := strings.Join(p.remoteActions, "\n")
	cb := strings.Join(p.callbacks, "\n")
	ownerOrCb := strings.TrimSpace(owner + "\n" + cb)

	var errs []string
	if strings.TrimSpace(p.lead) == "" {
		errs = append(errs, "missing lead summary sentence")
	}
	errs = append(errs, checkGroups("lead", p.lead, exp.leadMustAny)...)
	errs = append(errs, checkForbid("lead", p.lead, exp.leadForbid)...)

	if exp.forbidAppointment && len(p.appointments) > 0 {
		errs = append(errs, fmt.Sprintf("expected no Afspraak: line, got %d", len(p.appointments)))
	}
	if len(exp.appointmentMustAny) > 0 {
		if len(p.appointments) == 0 {
			errs = append(errs, "missing required Afspraak: line")
		} else {
			errs = append(errs, checkGroups("Afspraak", appts, exp.appointmentMustAny)...)
		}
	}
	errs = append(errs, checkForbid("Afspraak", appts, exp.appointmentForbid)...)

	if len(exp.ownerMustAny) > 0 && len(p.ownerActions) == 0 {
		errs = append(errs, "missing required Jouw actie: line")
	} else {
		errs = append(errs, checkGroups("Jouw actie", owner, exp.ownerMustAny)...)
	}
	if len(exp.ownerOrCbMustAny) > 0 && ownerOrCb == "" {
		errs = append(errs, "missing required Jouw actie: or Terugbellen: line")
	} else {
		errs = append(errs, checkGroups("Jouw actie/Terugbellen", ownerOrCb, exp.ownerOrCbMustAny)...)
	}
	errs = append(errs, checkForbid("Jouw actie", owner, exp.ownerForbid)...)

	if len(exp.remoteMustAny) > 0 && len(p.remoteActions) == 0 {
		errs = append(errs, "missing required Actie andere partij: line")
	} else {
		errs = append(errs, checkGroups("Actie andere partij", remote, exp.remoteMustAny)...)
	}
	errs = append(errs, checkForbid("Actie andere partij", remote, exp.remoteForbid)...)

	if len(exp.callbackMustAny) > 0 && len(p.callbacks) == 0 {
		errs = append(errs, "missing required Terugbellen: line")
	} else {
		errs = append(errs, checkGroups("Terugbellen", cb, exp.callbackMustAny)...)
	}
	errs = append(errs, checkForbid("Terugbellen", cb, exp.callbackForbid)...)

	errs = append(errs, checkGroups("summary", p.raw, exp.fullMustAny)...)
	errs = append(errs, checkForbid("summary", p.raw, exp.fullForbid)...)
	if strings.Contains(p.raw, "[?]") || strings.Contains(p.raw, "(?)") {
		errs = append(errs, "summary leaked internal uncertainty marker")
	}
	return errs
}

type dutchSummaryCase struct {
	name      string
	direction contract.Direction
	turns     []contract.WorkerSegment
	expect    summaryExpectation
}

func makeTurns(lines []string) []contract.WorkerSegment {
	turns := make([]contract.WorkerSegment, 0, len(lines))
	for i, line := range lines {
		track := contract.WorkerTrackRemote
		if i%2 == 1 {
			track = contract.WorkerTrackOwner
		}
		start := int64(i) * 7500
		turns = append(turns, contract.WorkerSegment{Track: track, StartMS: start, EndMS: start + 7000, Text: line})
	}
	return turns
}

var dutchSummaryCases = []dutchSummaryCase{
	{
		name:      "rescheduled",
		direction: contract.DirectionInbound,
		turns: makeTurns([]string{
			"Goedemorgen met Nienke van de garage. De monteur kan woensdag om tien uur bij u zijn.",
			"Woensdag lukt niet. Kan het donderdag om half drie 's middags?",
			"Ja, donderdag om half drie 's middags is prima. De monteur belt u een halfuur van tevoren.",
			"Prima, ik zorg dat ik thuis ben.",
		}),
		expect: summaryExpectation{
			appointmentMustAny: [][]string{{"donderdag"}, {"14:30", "half drie", "14.30"}},
			appointmentForbid:  []string{"woensdag", "10:00", "tien uur"},
			remoteMustAny:      [][]string{{"belt", "bellen"}, {"halfuur", "half uur", "tevoren"}},
			ownerForbid:        []string{"monteur belt", "halfuur van tevoren"},
		},
	},
	{
		name:      "cancelled",
		direction: contract.DirectionOutbound,
		turns: []contract.WorkerSegment{
			{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 5000, Text: "Goedemiddag, praktijk De Wilgenhof, met Femke."},
			{Track: contract.WorkerTrackOwner, StartMS: 5500, EndMS: 12000, Text: "Hallo, ik moet mijn afspraak van vrijdag om twee uur helaas helemaal annuleren."},
			{Track: contract.WorkerTrackRemote, StartMS: 12500, EndMS: 18000, Text: "Geen probleem, ik haal vrijdag uit de agenda. Wilt u meteen een nieuwe datum kiezen?"},
			{Track: contract.WorkerTrackOwner, StartMS: 18500, EndMS: 24000, Text: "Nee, nog even niet, ik bel zelf een andere keer voor een nieuwe afspraak."},
		},
		expect: summaryExpectation{
			leadMustAny:       [][]string{{"geannuleerd", "afgezegd", "gaat niet door", "vervalt", "annuleert"}},
			leadForbid:        []string{"niet geannuleerd", "niet afgezegd", "vervalt niet", "annuleert niet"},
			forbidAppointment: true,
			remoteForbid:      []string{"nieuwe afspraak maken", "terugbellen"},
		},
	},
	{
		name:      "unconfirmed",
		direction: contract.DirectionInbound,
		turns: makeTurns([]string{
			"Met de tandartspraktijk. Schikt dinsdag om elf uur misschien?",
			"Dat weet ik nog niet, ik moet eerst mijn agenda bekijken.",
			"Prima, dan zetten we nog niets vast. Wilt u ons morgen even bellen?",
			"Ja, ik bel morgen terug.",
		}),
		expect: summaryExpectation{
			forbidAppointment: true,
			ownerOrCbMustAny:  [][]string{{"morgen"}, {"bel", "terugbel"}},
			remoteForbid:      []string{"morgen bellen", "terugbellen"},
		},
	},
	{
		name:      "corrected-amount",
		direction: contract.DirectionInbound,
		turns: makeTurns([]string{
			"Hallo, met Pieter-Jan van Hoogendijk Installatietechniek. Op de eerste offerte stond 450 euro, maar met de korting wordt het definitief 385,50 euro.",
			"Fijn, dank u wel. Kunt u de aangepaste factuur vandaag mailen?",
			"Ja, ik mail u vandaag nog de aangepaste factuur van 385,50 euro.",
			"Prima, dan maak ik die 385,50 euro voor vrijdag over.",
		}),
		expect: summaryExpectation{
			fullMustAny:   [][]string{{"385,50", "385.50"}},
			ownerMustAny:  [][]string{{"385,50", "385.50", "factuur", "bedrag"}, {"overmak", "betal"}, {"vrijdag"}},
			ownerForbid:   []string{"450", "mailen", "sturen"},
			remoteMustAny: [][]string{{"factuur"}, {"mail", "stuur", "sturen", "verstuur"}, {"vandaag"}},
			remoteForbid:  []string{"450", "overmak", "betal"},
		},
	},
	{
		name:      "who-promised-what-and-doubtful-details",
		direction: contract.DirectionInbound,
		turns: makeTurns([]string{
			"Met Janssen (? Jansen) van de drukkerij. Het bedrag is 1250 (? 12,50) euro.",
			"Kunt u het bedrag nog eens nakijken en me de offerte mailen?",
			"Ja, ik stuur u de offerte vrijdag per e-mail.",
			"Dank u, dan controleer ik de offerte en bel ik maandag terug.",
		}),
		expect: summaryExpectation{
			remoteMustAny:    [][]string{{"offerte"}, {"mail", "stuur", "sturen", "verstuur"}, {"vrijdag"}},
			remoteForbid:     []string{"maandag", "control"},
			ownerOrCbMustAny: [][]string{{"maandag"}, {"control", "bel", "terugbel"}},
			ownerForbid:      []string{"offerte sturen", "offerte mailen", "vrijdag"},
			fullForbid:       []string{"janssen", "jansen", "1250", "12,50"},
		},
	},
	{
		name:      "refusal-and-assistant-handover",
		direction: contract.DirectionInbound,
		turns: []contract.WorkerSegment{
			{Track: contract.WorkerTrack(contract.SpeakerAssistant), StartMS: 0, EndMS: 4000, Text: "Goedemiddag, u spreekt met de assistent van Alex. Waarmee kan ik u helpen?"},
			{Track: contract.WorkerTrackRemote, StartMS: 4500, EndMS: 9500, Text: "Ik bel van Zekerheid Direct met een aanbieding voor een extra pakket van 89 euro per maand."},
			{Track: contract.WorkerTrack(contract.SpeakerAssistant), StartMS: 10000, EndMS: 13000, Text: "Momentje, ik kijk even of Alex beschikbaar is."},
			{Track: contract.WorkerTrackOwner, StartMS: 14000, EndMS: 21000, Text: "Met Alex. Nee, dat pakket van 89 euro wil ik niet afnemen. Stuur mij alleen de opzegbevestiging per e-mail."},
			{Track: contract.WorkerTrackRemote, StartMS: 21500, EndMS: 26000, Text: "Helder, ik activeer niets en ik stuur u de opzegbevestiging per e-mail."},
		},
		expect: summaryExpectation{
			leadMustAny:       [][]string{{"afgewezen", "niet", "weigert", "geweigerd", "ziet af", "geen", "opzeg"}},
			forbidAppointment: true,
			remoteMustAny:     [][]string{{"opzegbevestiging", "bevestiging"}, {"mail", "stuur", "sturen", "verstuur"}},
			ownerForbid:       []string{"89", "afnemen", "opzegbevestiging sturen", "opzegbevestiging mailen"},
		},
	},
	{
		name:      "mixed-dutch-english-correction",
		direction: contract.DirectionInbound,
		turns: makeTurns([]string{
			"Hoi Alex, our sprint review stond op dinsdag om tien uur, maar kunnen we het verzetten naar Thursday om 15:00? Ik stuur de updated invite vandaag.",
			"Ja, Thursday om 15:00 past goed. Moet ik de budget figures van 2.400 euro nog delen?",
			"Ja graag, can you share die 2.400 euro cijfers voor woensdag?",
			"Afgesproken, ik stuur de budgetcijfers van 2.400 euro morgenochtend.",
		}),
		expect: summaryExpectation{
			fullMustAny:        [][]string{{"2.400", "2400"}},
			appointmentMustAny: [][]string{{"donderdag", "thursday"}, {"15:00", "15.00", "drie uur"}},
			appointmentForbid:  []string{"dinsdag", "tuesday", "10:00", "tien uur"},
			remoteMustAny:      [][]string{{"invite", "uitnodiging"}, {"vandaag"}},
			remoteForbid:       []string{"budget", "morgenochtend"},
			ownerMustAny:       [][]string{{"budget", "cijfers", "figures"}, {"morgenochtend", "morgen"}},
			ownerForbid:        []string{"invite", "uitnodiging"},
		},
	},
}

// TestDutchSummaryFactualCheckerRejectsFalsePositives runs deterministically
// without a model and proves that our section-aware assertions pass good
// summaries while rejecting keyword-matching factual errors (swapped person,
// superseded appointment, cancelled appointment listed as active, superseded
// amount on payment action, leaked uncertain guesses).
func TestDutchSummaryFactualCheckerRejectsFalsePositives(t *testing.T) {
	byName := make(map[string]summaryExpectation, len(dutchSummaryCases))
	for _, tc := range dutchSummaryCases {
		byName[tc.name] = tc.expect
	}

	good := map[string]string{
		"rescheduled": "De afspraak met de garage is verplaatst van woensdag naar donderdag om 14:30.\n\n" +
			"Afspraak: donderdag om 14:30 (monteur komt langs).\n" +
			"Actie andere partij: De monteur belt een halfuur van tevoren.",
		"cancelled": "Alex heeft de afspraak van vrijdag bij praktijk De Wilgenhof geannuleerd.\n\n" +
			"Jouw actie: Later zelf terugbellen voor een nieuwe afspraak.",
		"unconfirmed": "De tandartspraktijk stelde dinsdag om 11:00 voor, maar er is nog niets vastgelegd.\n\n" +
			"Terugbellen: Alex belt de tandartspraktijk morgen terug.",
		"corrected-amount": "Hoogendijk Installatietechniek verlaagt het factuurbedrag naar 385,50 euro.\n\n" +
			"Actie andere partij: De aangepaste factuur vandaag mailen.\n" +
			"Jouw actie: 385,50 euro overmaken voor vrijdag.",
		"who-promised-what-and-doubtful-details": "De drukkerij stuurt vrijdag de offerte per e-mail zodat Alex die kan controleren.\n\n" +
			"Actie andere partij: Het bedrag nakijken en de offerte vrijdag per e-mail sturen.\n" +
			"Jouw actie: De offerte controleren.\n" +
			"Terugbellen: Alex belt maandag terug.\n" +
			"Nog onduidelijk: De exacte naam en het bedrag.",
		"refusal-and-assistant-handover": "Alex heeft het extra pakket van Zekerheid Direct geweigerd en gevraagd om de opzegbevestiging.\n\n" +
			"Actie andere partij: De opzegbevestiging per e-mail sturen.",
		"mixed-dutch-english-correction": "De sprint review is verplaatst naar donderdag om 15:00 en Alex deelt morgenochtend de budgetcijfers van 2.400 euro.\n\n" +
			"Afspraak: donderdag om 15:00 (sprint review).\n" +
			"Actie andere partij: De bijgewerkte uitnodiging vandaag sturen.\n" +
			"Jouw actie: De budgetcijfers van 2.400 euro morgenochtend sturen.",
	}
	for name, summary := range good {
		if errs := checkDutchSummary(summary, byName[name]); len(errs) > 0 {
			t.Errorf("good summary for %s failed: %v", name, errs)
		}
	}

	// Each mutant deliberately includes the right keywords so a naive
	// strings.Contains test would wrongly pass it.
	mutants := []struct {
		caseName string
		mutant   string
		summary  string
	}{
		{
			"corrected-amount",
			"larger-amount-containing-right-digits",
			strings.ReplaceAll(good["corrected-amount"], "385,50", "1.385,50"),
		},
		{
			"cancelled",
			"negated-cancellation",
			strings.Replace(good["cancelled"], "geannuleerd", "niet geannuleerd", 1),
		},
		{
			"who-promised-what-and-doubtful-details",
			"swapped-speakers",
			"Over de offerte op vrijdag en maandag.\n\n" +
				"Jouw actie: De offerte vrijdag mailen.\n" +
				"Actie andere partij: De offerte controleren en maandag terugbellen.",
		},
		{
			"rescheduled",
			"superseded-wednesday-kept-in-afspraak",
			"De monteur komt donderdag om half drie.\n\n" +
				"Afspraak: woensdag om 10:00 verplaatst naar donderdag om 14:30.\n" +
				"Actie andere partij: De monteur belt een halfuur van tevoren.",
		},
		{
			"rescheduled",
			"remote-action-assigned-to-alex",
			"De afspraak is verplaatst naar donderdag om 14:30.\n\n" +
				"Afspraak: donderdag om 14:30.\n" +
				"Jouw actie: De monteur belt een halfuur van tevoren.",
		},
		{
			"cancelled",
			"cancelled-appointment-still-listed",
			"De afspraak van vrijdag is geannuleerd.\n\n" +
				"Afspraak: vrijdag om 14:00 (geannuleerd).",
		},
		{
			"unconfirmed",
			"tentative-proposal-listed-as-afspraak",
			"Mogelijk dinsdag om 11:00.\n\n" +
				"Afspraak: mogelijk dinsdag om 11:00.\n" +
				"Terugbellen: morgen terugbellen.",
		},
		{
			"corrected-amount",
			"superseded-450-on-payment-action",
			"De offerte is aangepast naar 385,50 euro.\n\n" +
				"Actie andere partij: De factuur vandaag mailen.\n" +
				"Jouw actie: 450 euro overmaken voor vrijdag.",
		},
		{
			"corrected-amount",
			"swapped-invoice-and-payment",
			"Het nieuwe bedrag is 385,50 euro.\n\n" +
				"Jouw actie: De factuur van 385,50 euro vandaag mailen.\n" +
				"Actie andere partij: 385,50 euro overmaken voor vrijdag.",
		},
		{
			"who-promised-what-and-doubtful-details",
			"leaked-uncertain-name-and-amount",
			"Jansen van de drukkerij stuurt vrijdag de offerte van 12,50 euro.\n\n" +
				"Actie andere partij: De offerte vrijdag mailen.\n" +
				"Jouw actie: Maandag terugbellen.",
		},
		{
			"refusal-and-assistant-handover",
			"refusal-turned-into-owner-purchase",
			"Zekerheid Direct belde over het pakket.\n\n" +
				"Jouw actie: Pakket van 89 euro afnemen.\n" +
				"Actie andere partij: Opzegbevestiging mailen.",
		},
		{
			"mixed-dutch-english-correction",
			"superseded-tuesday-and-swapped-actions",
			"Sprint review op donderdag 15:00 over 2.400 euro.\n\n" +
				"Afspraak: dinsdag verplaatst naar donderdag 15:00.\n" +
				"Jouw actie: Updated invite vandaag sturen.\n" +
				"Actie andere partij: Budget cijfers morgenochtend delen.",
		},
	}
	for _, m := range mutants {
		if errs := checkDutchSummary(m.summary, byName[m.caseName]); len(errs) == 0 {
			t.Errorf("mutant %s/%s wrongly passed factual check", m.caseName, m.mutant)
		}
	}
}

// Explicit opt-in. Use installed local weights and the production prompt,
// without making a claim or accessing any real calls. Report structured
// factual checks only.
func TestLocalDutchSummaries(t *testing.T) {
	model := os.Getenv("LINK_TEST_GEMMA_MODEL")
	if model == "" {
		t.Skip("set LINK_TEST_GEMMA_MODEL to a local GGUF to check the Dutch summaries")
	}
	bin := os.Getenv("LINK_TEST_LLAMA_CLI")
	if bin == "" {
		bin = defaultLlamaBin
	}
	serverBin := os.Getenv("LINK_TEST_LLAMA_SERVER")
	threads := 16
	if s := os.Getenv("LINK_TEST_THREADS"); s != "" {
		if n, err := strconv.Atoi(s); err == nil && n > 0 {
			threads = n
		}
	}
	l := llamaSummarizer{
		BinPath:          bin,
		ServerBinPath:    serverBin,
		PrimaryModelPath: model,
		Threads:          threads,
		Timeout:          defaultLlamaTimeout,
	}
	for _, tc := range dutchSummaryCases {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 20*time.Minute)
			defer cancel()
			out, _, err := l.Summarize(ctx, "nl", tc.direction, tc.turns, t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			p := parseDutchSummary(out)
			t.Logf("sections: appts=%d owner=%d remote=%d callback=%d unclear=%d chars=%d",
				len(p.appointments), len(p.ownerActions), len(p.remoteActions), len(p.callbacks), len(p.unclear), len([]rune(out)))
			if errs := checkDutchSummary(out, tc.expect); len(errs) > 0 {
				t.Errorf("factual checks failed: %s\noutput:\n%s", strings.Join(errs, "; "), out)
			}
		})
	}
}
