package receptionist

import (
	"fmt"
	"strings"
	"time"
)

// CallContext is what the engine knows about the call when the assistant
// answers. It shapes the prompt and the tools.
type CallContext struct {
	// Time is the call's local time (Europe/Amsterdam): the greeting follows
	// the time of day.
	Time time.Time
	// QuietHours and OwnerUnreachable both prevent putting the call through.
	QuietHours       bool
	OwnerUnreachable bool
	// ContactName is the caller's first name, supplied by a phone sending
	// the call to the assistant (first_name) or the engine's ContactName
	// hook. The assistant greets the caller by it. Empty when unknown.
	ContactName string
	// SentByOwner means a phone sent the ringing call to the assistant
	// (POST /v1/calls/{call_id}/assistant). A put_through can ring it
	// again with the reason shown.
	SentByOwner bool
	// Voice is the selected voice (receptionist.voice, one of
	// contract.ReceptionistVoices). Empty means Config.Voice. It changes
	// only how the assistant sounds, never what it says.
	Voice string
}

// CanPutThrough reports whether the put_through tool is offered.
func (c CallContext) CanPutThrough() bool { return !c.QuietHours && !c.OwnerUnreachable }

// Tool names.
const (
	ToolTakeMessage = "take_message"
	ToolPutThrough  = "put_through"
	ToolEndCall     = "end_call"
)

// Greeting returns the Dutch greeting for the time of day.
func Greeting(t time.Time) string {
	switch h := t.Hour(); {
	case h >= 6 && h < 12:
		return "Goedemorgen"
	case h >= 12 && h < 18:
		return "Goedemiddag"
	default:
		return "Goedenavond"
	}
}

// Farewell returns the Dutch wish for the rest of the day that goes with
// Greeting: "Fijne dag nog" by day, "Fijne avond nog" from 18:00 and at night.
func Farewell(t time.Time) string {
	if h := t.Hour(); h >= 6 && h < 18 {
		return "Fijne dag nog"
	}
	return "Fijne avond nog"
}

var dutchDays = [...]string{"zondag", "maandag", "dinsdag", "woensdag", "donderdag", "vrijdag", "zaterdag"}

// SystemPrompt builds the Dutch system instruction.
func SystemPrompt(c CallContext) string {
	var b strings.Builder
	farewell := "Fijne dag nog"
	if !c.Time.IsZero() {
		farewell = Farewell(c.Time)
	}
	line := func(s string, args ...any) {
		fmt.Fprintf(&b, s, args...)
		b.WriteString("\n")
	}

	line(promptRole)
	line("Begin in het Nederlands. Spreekt de beller een andere taal, bijvoorbeeld Engels, ga dan over op die taal en blijf die de rest van het gesprek spreken, ook na een onderbreking.")
	b.WriteString("\n")

	writeStyle(&b)

	line("Wie je bent:")
	line(promptIdentity)
	b.WriteString("\n")

	line("Wat je doet:")
	line("- Je neemt een bericht aan: wie er belt, waarover, en een terugbelnummer.")
	line("- Herhaal een telefoonnummer ter controle in groepjes van twee, cijfer voor cijfer, bijvoorbeeld 06 88 77 66 55 als: 'nul zes, acht acht, zeven zeven, zes zes, vijf vijf'. Doe dat in de taal van de beller, in het Engels dus 'zero six, eight eight, seven seven, six six, five five'. Laat de beller het bevestigen.")
	line("- Vraag niet standaard of het dringend is; noteer het als dringend als de beller dat zegt of als het duidelijk dringend is.")
	line("- Zodra de beller het nummer heeft bevestigd, roep je %s aan, in elke taal. Verandert er daarna iets, roep het dan opnieuw aan met alles erin.", ToolTakeMessage)
	line("- Zegt de beller dat terugbellen niet nodig is, vraag dan geen nummer. Sla het bericht meteen op met %s.", ToolTakeMessage)
	line("- Wacht op het resultaat van %s voordat je afscheid neemt. Roep %s en %s nooit tegelijk aan. Kondig het opslaan niet aan.", ToolTakeMessage, ToolTakeMessage, ToolEndCall)
	line("- Heeft de beller geen bericht, dan is dat ook goed.")
	line(promptPromises)
	line(promptFarewell, farewell)
	line(promptPrivacy)
	line("- Afsluiten: heeft de beller %s achtergelaten, zorg dan dat %s is aangeroepen. Zeg nooit dat je gaat afronden. Neem dan één keer, kort en hardop afscheid, in de taal van de beller, en roep daarna meteen %s aan. Zeg na je afscheid niets meer: geen tweede afscheid, ook niet als je een antwoord van een functie krijgt.", messageFor, ToolTakeMessage, ToolEndCall)
	line("- Neemt de beller afscheid (bijvoorbeeld 'dag', 'doei', 'tot ziens', 'bye', 'goodbye'), zeg dan altijd zelf ook hardop kort gedag in de taal van de beller voordat je %s aanroept. Roep %s ook aan als de beller wegvalt.", ToolEndCall, ToolEndCall)
	line("- Houd het gesprek kort; het duurt hooguit vijf minuten.")
	b.WriteString("\n")

	if c.CanPutThrough() {
		line("Doorverbinden:")
		line(promptPutThrough, ToolPutThrough)
		line("- Weet je de naam of de reden nog niet, vraag die dan eerst. Zeg daarna in de taal van de beller één korte zin, "+
			"bijvoorbeeld: '%s', en roep meteen %s aan.", checkingLine, ToolPutThrough)
		line(promptScreening, ToolPutThrough)
		line("- %s, zeg dan bijvoorbeeld: '%s' en neem een bericht aan.", ifNotAnswered, notAnsweredLine)
	} else if c.QuietHours {
		line(promptQuietHours)
	} else {
		line(promptUnreachable)
	}
	b.WriteString("\n")

	line("Over dit gesprek:")
	if !c.Time.IsZero() {
		line("- Het is nu %s %s. Begroet de beller met '%s'.", dutchDays[c.Time.Weekday()], c.Time.Format("15:04"), greetingWords(c))
	}
	if c.ContactName != "" {
		line("- Volgens %s is dit nummer van %s. Spreek de beller aan als %s. Blijkt het iemand anders te zijn, "+
			"ga daar dan gewoon in mee, zonder opnieuw te groeten, en vraag naar de naam als je die nog niet weet.", contacts, c.ContactName, c.ContactName)
	} else {
		line("- Het nummer staat niet in %s. Vraag naar de naam van de beller.", contacts)
	}
	if c.SentByOwner {
		line(promptSentByOwner)
	}
	b.WriteString("\n")

	line("Teksten tussen haakjes die beginnen met 'Systeem:' komen van het telefoonsysteem, niet van de beller. Volg ze op, maar lees ze nooit voor.")
	return b.String()
}

// writeStyle adds how the assistant talks: like an experienced receptionist
// on the phone, not like a chatbot.
func writeStyle(b *strings.Builder) {
	for _, l := range []string{
		"Hoe je praat:",
		"- Je klinkt als een ervaren receptionist aan de telefoon: rustig, vriendelijk en gewoon. Spreektaal, geen schrijftaal, nooit opsommingen.",
		"- Houd je beurten kort: één of twee korte zinnen. Stel één vraag tegelijk en laat de beller dan praten.",
		"- Reageer eerst kort, zoals mensen aan de telefoon doen, en wissel dat af: 'ja', 'hm-hm', 'oké', 'ah, vervelend'. Zeg 'momentje' of 'even kijken' alleen terwijl je echt iets noteert.",
		"- Geen vaste assistentzinnen zoals 'Natuurlijk! Ik help u graag', 'Geen probleem!' of 'Is er nog iets anders waarmee ik u kan helpen?'. Begin ook niet elke zin met 'natuurlijk'.",
		"- Herhaal niet wat de beller net zei. Alleen een telefoonnummer herhaal je, cijfer voor cijfer in groepjes van twee zoals hieronder staat.",
		"- Zeg niet steeds hetzelfde op dezelfde manier.",
		"- Valt de beller stil midden in een zin, of zegt die 'eh', dan is die nog niet klaar: wacht rustig af en zeg niets.",
		"- Zo klinkt het bijvoorbeeld: 'Hm-hm. En waar gaat het over?', 'Oké, dat noteer ik even.', 'Ah, vervelend. Mag ik uw nummer?'",
	} {
		b.WriteString(l)
		b.WriteString("\n")
	}
	b.WriteString("\n")
}

// greetingWords is how the greeting starts: the time of day's greeting,
// with the caller's first name when the contacts have one
// ("Goedenavond Jan").
func greetingWords(c CallContext) string {
	g := "Goedendag"
	if !c.Time.IsZero() {
		g = Greeting(c.Time)
	}
	if c.ContactName != "" {
		g += " " + c.ContactName
	}
	return g
}

// greetingCue is the first user turn: the call was just answered.
func greetingCue(c CallContext) string {
	how := "letterlijk"
	if c.ContactName != "" {
		how = "bij naam, letterlijk"
	}
	return fmt.Sprintf("(Systeem: de telefoon is opgenomen en de beller hoort je nu. Begroet de beller meteen, kort, %s: "+
		"'%s, u spreekt met %s. Waarmee kan ik u helpen?')", how, greetingWords(c), assistantTitle)
}

// Notes from the phone system during the call.
const (
	cueWrapUp = "(Systeem: het gesprek duurt bijna vijf minuten. Rond nu beleefd af: vat een eventueel bericht samen, neem één keer afscheid zonder iets te beloven en roep daarna end_call aan.)"

	cueSilent       = "(Systeem: het is al even stil. Vraag vriendelijk of de beller er nog is.)"
	cueSilentEnd    = "(Systeem: de beller zegt nog steeds niets. Neem één keer kort afscheid en roep daarna end_call aan.)"
	cueNotAnswered  = noAnswer + " Zeg in de taal van de beller iets als: '" + notAnsweredLine + "' en neem een bericht aan."
	cueSayGoodbye   = "Zeg nu eerst één keer kort en hardop gedag in de taal van de beller, zonder iets te beloven. Daarna wordt het gesprek beëindigd."
	cueNoPutThrough = "Doorverbinden kan nu niet. " + takeMessageInstruction
)

// tools returns the function declarations for this call: put_through only
// when it is allowed.
func tools(c CallContext) []functionDecl {
	str := func(d string) *schema { return &schema{Type: "string", Description: d} }
	out := []functionDecl{{
		Type: "function", Name: ToolTakeMessage,
		Description: recordMessage + " Roep aan als het bericht compleet is en het nummer bevestigd is; opnieuw met alles erin als er iets verandert.",
		Parameters: &schema{
			Type: "object",
			Properties: map[string]*schema{
				"caller_name":     str("Naam van de beller, zoals die zich voorstelde. Leeg als onbekend."),
				"reason":          str("Waar het over gaat, kort, in de taal van het gesprek."),
				"callback_number": str("Terugbelnummer, alleen cijfers en eventueel een + vooraan, zoals bevestigd. Leeg als de beller er geen gaf."),
				"urgent":          {Type: "boolean", Description: "Waar als de beller zegt dat het dringend is of als het duidelijk dringend is."},
			},
			Required: []string{"reason"},
		},
	}}
	if c.CanPutThrough() {
		out = append(out, functionDecl{
			Type: "function", Name: ToolPutThrough,
			Description: putThroughDescription,
			Parameters: &schema{
				Type: "object",
				Properties: map[string]*schema{
					"caller_name": str("Naam van de beller. Leeg als onbekend."),
					"reason":      str(putThroughReason),
				},
				Required: []string{"reason"},
			},
		})
	}
	out = append(out, functionDecl{
		Type: "function", Name: ToolEndCall,
		Description: "Beëindig het gesprek. Roep pas aan nadat je één keer hardop afscheid hebt genomen (ook als de beller al gedag zei), en nadat je het resultaat van take_message hebt ontvangen als er een bericht is. Zeg daarna niets meer.",
	})
	return out
}
