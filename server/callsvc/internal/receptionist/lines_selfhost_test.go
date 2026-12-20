package receptionist

import (
	"strings"
	"testing"
	"time"
)

const (
	wantAssistantTitle  = "de digitale assistent"
	wantNoImpersonation = "nooit voor als de gebelde persoon"
	wantContacts        = "de contacten"
	wantSentByOwner     = "heeft het gesprek aan jou doorgestuurd"
	wantPutThrough      = "Wil de beller worden doorverbonden"
	wantCheckingLine    = "'Momentje, ik kijk even of ik u kan doorverbinden.'"
	wantNotAnswered     = "Er wordt helaas niet opgenomen. Zal ik een bericht aannemen?"
	wantHonesty         = "zeg eerlijk dat je een digitale assistent bent. Ontken dat nooit."
)

func TestSelfHostReceptionist(t *testing.T) {
	for _, call := range []CallContext{{}, {Time: afternoon(), SentByOwner: true, ContactName: "Jan"},
		{QuietHours: true}, {OwnerUnreachable: true}} {
		if !strings.Contains(SystemPrompt(call), "Noem of bevestig geen naam van de gebelde persoon.") {
			t.Error("missing owner privacy instruction")
		}
	}
	for _, tool := range tools(CallContext{}) {
		switch tool.Name {
		case ToolTakeMessage:
			if !strings.HasPrefix(tool.Description, "Leg het bericht vast.") {
				t.Error("expected a generic message instruction")
			}
		case ToolPutThrough:
			if !strings.HasPrefix(tool.Description, "Probeer de beller door te verbinden.") ||
				tool.Parameters.Properties["reason"].Description != "Waarom de beller wil worden doorverbonden, in een paar woorden." {
				t.Error("expected generic transfer instructions")
			}
		}
	}
	for _, cue := range []string{cueHandOverFailed, cueHandOverFailedWrapUp, cueNoPutThrough} {
		if !strings.Contains(cue, "Zeg dat doorverbinden") {
			t.Error("missing transfer failure instruction")
		}
	}
}

func TestSelfHostHasNoRecordedLines(t *testing.T) {
	// Returning nil at playback would still leak the WAVs if the private
	// embed directive were ever moved into a file shared by both builds.
	pkg := selfHostPackage(t)
	if len(pkg.EmbedPatterns) != 0 {
		t.Errorf("unexpected embedded files in the self-hosted receptionist: %v", pkg.EmbedPatterns)
	}
	for name := range testClips {
		if clipAudio(name, "") != nil || clipAudio(name, DefaultVoice) != nil {
			t.Errorf("self-hosted build contains %s audio", name)
		}
	}
}

func TestSelfHostPickupUsesLiveSession(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, func(c *Config) {
		c.OpenAIHandOverLine = false // production default, no test clips
	})
	hs.live.expect(t, "message", 2*time.Second)
	p := lr.pickUp(t)
	hs.live.expectText(t, "Zeg in de taal van de beller alleen één korte zin, bijvoorbeeld: 'Momentje, ik verbind u door.'", time.Second)
	hs.live.speak(t, tone24(500, 300*time.Millisecond), "Momentje, ik verbind u door.", true)
	p.waitSaid(t, 2*time.Second)
	p.result <- true
	if o := hs.outcome(t, 3*time.Second); o.Result != ResultPutThrough {
		t.Fatalf("pickup ended with %s", o.Result)
	}
}

func TestSelfHostFailureNeverOffersVoicemail(t *testing.T) {
	for language, said := range map[string]string{"Dutch": "Hallo, met Jan.", "English": "Hi, this is Jan."} {
		t.Run(language, func(t *testing.T) {
			checkLeaks(t)
			v := &vmRec{recHandler: &recHandler{}, ready: true, startOK: true}
			hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, nil)
			failOpenAIAfter(t, hs, said)
			o := hs.outcome(t, 2*time.Second)
			if o.EndReason != EndAIFailed || o.Fallback != "" || v.startN.Load() != 0 || !firstTone(hs.line).IsZero() {
				t.Fatalf("unexpected fallback %q, recording starts %d, end %s", o.Fallback, v.startN.Load(), o.EndReason)
			}
		})
	}
}
