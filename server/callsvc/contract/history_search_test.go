package contract

import (
	"strings"
	"testing"
	"time"
)

func TestHistoryTextMatcher(t *testing.T) {
	for _, tc := range []struct {
		query, text string
		match       bool
	}{
		{"afspraak", "Ik bel over de AFSPRAAK.", true},
		{"spraak", "afspraakje", true},
		{"cafe", "Bij het Café", true},
		{"CAFÉ", "cafe", true},
		{"zoe", "Zoë", true},
		{"strasse", "Straße", true},
		{"van morgen", "van \n  morgen", true},
		{"van  morgen", "van morgen", true},
		{"afspraak", "afspra ak", false},
		{"afspraak", "", false},
		{"0612", "+31 0612 345", true},
	} {
		if got := NewHistoryTextMatcher(tc.query).Match(tc.text); got != tc.match {
			t.Errorf("%q in %q: %v", tc.query, tc.text, got)
		}
	}
	if !NewHistoryTextMatcher("́").Empty() {
		t.Error("a query of combining marks must be empty")
	}
}

func TestHistorySearchRequestValidate(t *testing.T) {
	cursor := HistoryCursor{StartedAt: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC), CallID: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"}.String()
	empty, bad := "", "x"
	for _, tc := range []struct {
		req   HistorySearchRequest
		field string
	}{
		{HistorySearchRequest{Query: "afspraak"}, ""},
		{HistorySearchRequest{Query: "  " + strings.Repeat("ß", MaxHistorySearchQueryRunes) + "\n"}, ""},
		{HistorySearchRequest{Query: "afspraak", Before: &cursor}, ""},
		{HistorySearchRequest{Query: ""}, HistorySearchFieldQuery},
		{HistorySearchRequest{Query: "   "}, HistorySearchFieldQuery},
		{HistorySearchRequest{Query: strings.Repeat("ß", MaxHistorySearchQueryRunes+1)}, HistorySearchFieldQuery},
		{HistorySearchRequest{Query: "a\u0007"}, HistorySearchFieldQuery},
		{HistorySearchRequest{Query: "\xff"}, HistorySearchFieldQuery},
		{HistorySearchRequest{Query: "afspraak", Before: &empty}, HistorySearchFieldBefore},
		{HistorySearchRequest{Query: "afspraak", Before: &bad}, HistorySearchFieldBefore},
	} {
		got, fe := tc.req.Validate()
		switch {
		case tc.field == "" && fe != nil:
			t.Errorf("%+v: %v", tc.req, fe)
		case tc.field != "" && (fe == nil || fe.Code != ErrInvalidField || fe.Field != tc.field):
			t.Errorf("%+v: want %s, got %v", tc.req, tc.field, fe)
		case tc.field == "" && (tc.req.Before != nil) != (got.Before != nil):
			t.Errorf("%+v: before %v", tc.req, got.Before)
		}
	}
}
