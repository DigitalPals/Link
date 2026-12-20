package contract

import (
	"encoding/json"
	"testing"
)

func TestAISettingsPatch(t *testing.T) {
	for _, bad := range []string{"null", `{"known_numbers":null}`, `{"budget_cents":0,"budget_cents":2}`, `{"unknown":true}`, `{"favourites_break_quiet":1}`} {
		var req PatchSettingsRequest
		if json.Unmarshal([]byte(`{"version":0,"ai":`+bad+"}"), &req) == nil {
			t.Errorf("accepted %s", bad)
		}
	}
	for _, bad := range []string{`{}`, `{"known_numbers":["0612345678"]}`, `{"known_numbers":["+31612345678","+31612345678"]}`, `{"budget_cents":-1}`, `{"rate_cents_per_minute":10001}`, `{"unknown_rule":"allow"}`, `{"retention_days":0}`} {
		var req PatchSettingsRequest
		if err := json.Unmarshal([]byte(`{"version":0,"ai":`+bad+"}"), &req); err != nil {
			t.Fatal(err)
		}
		if _, fe := MergeSettings(DefaultSettings(), req); fe == nil {
			t.Errorf("accepted %s", bad)
		}
	}
}

func TestAIIncomingRules(t *testing.T) {
	a := DefaultAISettings()
	a.FavouritesRule = RuleAssistant
	a.KnownRule = RuleRing
	a.KnownNumbers = []string{"+31612345678", "+31687654321"}
	favourites := a.KnownNumbers[:1]
	r := RemoteParty{Presentation: PresentationAllowed, Number: favourites[0]}
	if _, silent := a.IncomingRule(r, favourites, true); !silent {
		t.Fatal("bypass was not enabled")
	}
	a.FavouritesBreakQuiet = true
	for _, tc := range []struct {
		number       string
		presentation Presentation
		quiet        bool
		rule         string
		silent       bool
	}{
		{r.Number, PresentationAllowed, false, RuleAssistant, false},
		{r.Number, PresentationAllowed, true, RuleRing, false},
		{r.Number, PresentationRestricted, true, RuleNormal, true},
		{"", PresentationUnavailable, true, RuleNormal, true},
		{a.KnownNumbers[1], PresentationAllowed, true, RuleRing, true},
		{"+31612345679", PresentationAllowed, true, RuleNormal, true},
	} {
		got, silent := a.IncomingRule(RemoteParty{Presentation: tc.presentation, Number: tc.number}, favourites, tc.quiet)
		if got != tc.rule || silent != tc.silent {
			t.Errorf("%+v got %s silent=%t", tc, got, silent)
		}
	}
}
