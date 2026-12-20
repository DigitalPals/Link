package receptionist

import (
	"go/build"
	"strings"
	"testing"
	"time"
)

func selfHostPackage(t *testing.T) *build.Package {
	t.Helper()
	ctx := build.Default
	ctx.BuildTags = []string{"link_selfhost"}
	pkg, err := ctx.ImportDir(".", 0)
	if err != nil {
		t.Fatal(err)
	}
	return pkg
}

// TestPromptGreetsByName: with a first name from the phone the assistant
// greets the caller by it at once, and goes along when it is someone else.
func TestPromptGreetsByName(t *testing.T) {
	evening := time.Date(2026, 12, 15, 20, 15, 0, 0, time.UTC)
	c := CallContext{Time: evening, ContactName: "Jan", SentByOwner: true}
	p := SystemPrompt(c)
	for _, want := range []string{
		"Begroet de beller met 'Goedenavond Jan'",
		"dit nummer van Jan", "Spreek de beller aan als Jan", "iemand anders", "zonder opnieuw te groeten", "vraag naar de naam",
		wantSentByOwner, // the owner sent it
		"put_through",   // and may still be rung again
	} {
		if !strings.Contains(p, want) {
			t.Errorf("prompt lacks %q:\n%s", want, p)
		}
	}
	if strings.Contains(p, "niet in "+wantContacts) || strings.Contains(p, "vraag vriendelijk of je met") {
		t.Errorf("prompt doubts the name:\n%s", p)
	}
	cue := greetingCue(c)
	if !strings.Contains(cue, "bij naam") ||
		!strings.Contains(cue, "'Goedenavond Jan, u spreekt met "+wantAssistantTitle+". Waarmee kan ik u helpen?'") {
		t.Errorf("greeting cue %q", cue)
	}

	// Without a name: as before.
	n := SystemPrompt(CallContext{Time: evening})
	if !strings.Contains(n, "niet in "+wantContacts) || !strings.Contains(n, "Begroet de beller met 'Goedenavond'.") ||
		strings.Contains(n, wantSentByOwner) {
		t.Errorf("prompt without a name:\n%s", n)
	}
	if cue := greetingCue(CallContext{Time: evening}); strings.Contains(cue, "bij naam") ||
		!strings.Contains(cue, "'Goedenavond, u spreekt met "+wantAssistantTitle+".") {
		t.Errorf("greeting cue without a name %q", cue)
	}
	if cue := greetingCue(CallContext{ContactName: "Jan"}); !strings.Contains(cue, "'Goedendag Jan, u spreekt") {
		t.Errorf("greeting cue without a time %q", cue)
	}
}

// TestPromptPutThrough: the caller hears a short line before a transfer,
// even when the owner sent the call. The reason stays short. If no one
// answers, the assistant offers to take a message.
// The honesty rule stays.
func TestPromptPutThrough(t *testing.T) {
	for _, c := range []CallContext{{}, {SentByOwner: true, ContactName: "Jan"}} {
		if !c.CanPutThrough() || len(tools(c)) != 3 {
			t.Fatalf("%+v: no put_through", c)
		}
		p := SystemPrompt(c)
		for _, want := range []string{
			wantPutThrough, "naam of de reden nog niet",
			wantCheckingLine, "in de taal van de beller", "meteen put_through aan",
			"de naam van de beller en de reden in een paar woorden", wantNotAnswered,
			wantHonesty,
		} {
			if !strings.Contains(p, want) {
				t.Errorf("%+v: prompt lacks %q", c, want)
			}
		}
	}
	for _, c := range []CallContext{{QuietHours: true, SentByOwner: true}, {OwnerUnreachable: true, SentByOwner: true}} {
		if c.CanPutThrough() || strings.Contains(SystemPrompt(c), "Momentje") {
			t.Errorf("%+v offers put_through", c)
		}
	}
	if !strings.Contains(cueNotAnswered, wantNotAnswered) ||
		!strings.Contains(cueNotAnswered, "taal van de beller") {
		t.Errorf("not-answered cue %q", cueNotAnswered)
	}
}

func TestFarewellFollowsTheTimeOfDay(t *testing.T) {
	at := func(h int) time.Time { return time.Date(2026, 12, 15, h, 15, 0, 0, time.UTC) }
	for _, c := range []struct {
		hour int
		want string
	}{{3, "Fijne avond nog"}, {6, "Fijne dag nog"}, {14, "Fijne dag nog"}, {17, "Fijne dag nog"}, {18, "Fijne avond nog"}, {20, "Fijne avond nog"}} {
		if got := Farewell(at(c.hour)); got != c.want {
			t.Errorf("Farewell(%02d:15) = %q, want %q", c.hour, got, c.want)
		}
	}
	if p := SystemPrompt(CallContext{Time: at(20)}); !strings.Contains(p, "Fijne avond nog, dag!") || strings.Contains(p, "Fijne dag nog") {
		t.Error("an evening prompt should say goodbye with 'Fijne avond nog'")
	}
	if p := SystemPrompt(CallContext{Time: at(10)}); !strings.Contains(p, "Fijne dag nog, dag!") {
		t.Error("a morning prompt should say goodbye with 'Fijne dag nog'")
	}
}
