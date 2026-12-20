package contract

import (
	"bytes"
	"encoding/json"
	"errors"
	"slices"
)

const (
	RuleNormal      = "normal"
	RuleRing        = "ring"
	RuleAssistant   = "assistant"
	MaxKnownNumbers = 128
)

// AISettings holds only explicitly selected phone numbers. No names or
// contact identifiers are needed to decide how an inbound call rings.
type AISettings struct {
	FavouritesBreakQuiet bool     `json:"favourites_break_quiet"`
	KnownNumbers         []string `json:"known_numbers"`
	FavouritesRule       string   `json:"favourites_rule"`
	KnownRule            string   `json:"known_rule"`
	UnknownRule          string   `json:"unknown_rule"`
	RetentionDays        int      `json:"retention_days"`
	BudgetCents          int      `json:"budget_cents"`
	RateCentsPerMinute   int      `json:"rate_cents_per_minute"`
}

func DefaultAISettings() AISettings {
	return AISettings{KnownNumbers: []string{}, FavouritesRule: RuleNormal, KnownRule: RuleNormal, UnknownRule: RuleNormal, RetentionDays: 90}
}

type AISettingsPatch struct {
	FavouritesBreakQuiet *bool     `json:"favourites_break_quiet,omitempty"`
	KnownNumbers         *[]string `json:"known_numbers,omitempty"`
	FavouritesRule       *string   `json:"favourites_rule,omitempty"`
	KnownRule            *string   `json:"known_rule,omitempty"`
	UnknownRule          *string   `json:"unknown_rule,omitempty"`
	RetentionDays        *int      `json:"retention_days,omitempty"`
	BudgetCents          *int      `json:"budget_cents,omitempty"`
	RateCentsPerMinute   *int      `json:"rate_cents_per_minute,omitempty"`
}

var errNullAI = errors.New("null AI setting")

func (p *AISettingsPatch) UnmarshalJSON(raw []byte) error {
	fields, err := strictMembers(raw)
	if err != nil {
		return err
	}
	for _, v := range fields {
		if isJSONNull(v) {
			return errNullAI
		}
	}
	type plain AISettingsPatch
	var patch plain
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&patch); err != nil {
		return err
	}
	*p = AISettingsPatch(patch)
	return nil
}

func (a AISettings) Validate() *FieldError {
	return a.validate(nil)
}

// ValidateStored also accepts canonical caller IDs saved under a previous
// profile. These identify inbound callers only, never outbound destinations.
func (a AISettings) ValidateStored() *FieldError {
	return a.validate(a.KnownNumbers)
}

func validKnownNumber(n string, previous []string) bool {
	if num, refusal := NormalizeOutbound(n); refusal == "" && num == n {
		return true
	}
	if slices.Contains(previous, n) {
		for _, profile := range []DialingProfile{NLOdido, NLGeneric, BEGeneric} {
			if num, refusal := profile.NormalizeOutbound(n); refusal == "" && num == n {
				return true
			}
		}
	}
	return false
}

func (a AISettings) validate(previous []string) *FieldError {
	if a.KnownNumbers == nil || len(a.KnownNumbers) > MaxKnownNumbers {
		return fieldErr(ErrInvalidField, "ai.known_numbers")
	}
	seen := make(map[string]bool, len(a.KnownNumbers))
	for _, n := range a.KnownNumbers {
		if seen[n] || !validKnownNumber(n, previous) {
			return fieldErr(ErrInvalidField, "ai.known_numbers")
		}
		seen[n] = true
	}
	for _, v := range []struct{ name, rule string }{{"favourites_rule", a.FavouritesRule}, {"known_rule", a.KnownRule}, {"unknown_rule", a.UnknownRule}} {
		switch v.rule {
		case RuleNormal, RuleAssistant, RuleRing:
		default:
			return fieldErr(ErrInvalidField, "ai."+v.name)
		}
	}
	switch a.RetentionDays {
	case 7, 30, 90:
	default:
		return fieldErr(ErrInvalidField, "ai.retention_days")
	}
	if a.BudgetCents < 0 || a.BudgetCents > 1000000 {
		return fieldErr(ErrInvalidField, "ai.budget_cents")
	}
	if a.RateCentsPerMinute < 0 || a.RateCentsPerMinute > 10000 {
		return fieldErr(ErrInvalidField, "ai.rate_cents_per_minute")
	}
	return nil
}

func (a AISettings) Merge(p AISettingsPatch) (AISettings, *FieldError) {
	previous := a.KnownNumbers
	if p == (AISettingsPatch{}) {
		return AISettings{}, fieldErr(ErrInvalidField, "ai")
	}
	if p.FavouritesBreakQuiet != nil {
		a.FavouritesBreakQuiet = *p.FavouritesBreakQuiet
	}
	if p.KnownNumbers != nil {
		a.KnownNumbers = slices.Clone(*p.KnownNumbers)
	}
	if p.FavouritesRule != nil {
		a.FavouritesRule = *p.FavouritesRule
	}
	if p.KnownRule != nil {
		a.KnownRule = *p.KnownRule
	}
	if p.UnknownRule != nil {
		a.UnknownRule = *p.UnknownRule
	}
	if p.RetentionDays != nil {
		a.RetentionDays = *p.RetentionDays
	}
	if p.BudgetCents != nil {
		a.BudgetCents = *p.BudgetCents
	}
	if p.RateCentsPerMinute != nil {
		a.RateCentsPerMinute = *p.RateCentsPerMinute
	}
	return a, a.validate(previous)
}

// IncomingRule only trusts an exact match on a presented, canonical
// number. A withheld caller or an assistant's assessment of urgency can
// never override quiet hours.
func (a AISettings) IncomingRule(remote RemoteParty, favourites []string, quiet bool) (rule string, silence bool) {
	if remote.Presentation == PresentationAllowed && remote.Number != "" {
		if slices.Contains(favourites, remote.Number) {
			if quiet && a.FavouritesBreakQuiet {
				return RuleRing, false
			}
			return a.FavouritesRule, quiet
		}
		if slices.Contains(a.KnownNumbers, remote.Number) {
			return a.KnownRule, quiet
		}
	}
	return a.UnknownRule, quiet
}

type AIStatus struct {
	Month          string   `json:"month"`
	Seconds        int64    `json:"seconds"`
	EstimatedCents int64    `json:"estimated_cents"`
	Issues         []string `json:"issues"`
}
