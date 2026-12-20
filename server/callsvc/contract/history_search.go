package contract

import "strings"

// ---------------------------------------------------------------------------
// History search (POST /v1/history/search)

// MaxHistorySearchQueryRunes caps the trimmed search query, in Unicode
// characters.
const MaxHistorySearchQueryRunes = 120

// History search request fields, as invalid_field names them.
const (
	HistorySearchFieldQuery  = "query"
	HistorySearchFieldBefore = "before"
)

// HistorySearchRequest is POST /v1/history/search: the text to look for and,
// for a later page, the next_before of the previous page. The answer is a
// HistoryResponse of the entries that match, in the history order, with
// pages of DefaultHistoryLimit entries.
//
// The query is a POST body rather than a query parameter so it never lands
// in an access log or a proxy's URL record.
type HistorySearchRequest struct {
	Query  string  `json:"query"`
	Before *string `json:"before,omitempty"`
}

// HistorySearch is a checked HistorySearchRequest.
type HistorySearch struct {
	Matcher HistoryTextMatcher
	Before  *HistoryCursor // nil for the first (newest) page
}

// Validate checks the request:
//
//   - query, trimmed of whitespace at both ends, must be valid UTF-8 of 1 to
//     MaxHistorySearchQueryRunes characters without control characters, and
//     must keep at least one character after folding (a query of only
//     combining marks does not), else invalid_field with field "query";
//   - before, when present (null is absent), must be a next_before value the server produced
//     (of GET /v1/history or of an earlier search), else invalid_field with
//     field "before".
func (r HistorySearchRequest) Validate() (HistorySearch, *FieldError) {
	q := strings.TrimSpace(r.Query)
	if !validText(q, MaxHistorySearchQueryRunes) {
		return HistorySearch{}, fieldErr(ErrInvalidField, HistorySearchFieldQuery)
	}
	m := NewHistoryTextMatcher(q)
	if m.Empty() {
		return HistorySearch{}, fieldErr(ErrInvalidField, HistorySearchFieldQuery)
	}
	out := HistorySearch{Matcher: m}
	if r.Before != nil {
		c, ok := ParseHistoryCursor(*r.Before)
		if !ok {
			return HistorySearch{}, fieldErr(ErrInvalidField, HistorySearchFieldBefore)
		}
		out.Before = &c
	}
	return out, nil
}

// HistoryTextMatcher finds a search query anywhere in a text, ignoring case
// and diacritics. Query and text are folded as for contact search
// (foldSearchText: whitespace trimmed and runs of it made one space,
// combining marks dropped, case folded, Latin letters with diacritics and
// ligatures turned into their base letters). Unlike SearchName the match
// may start anywhere, inside a word too: "afspraak" matches "de AFSPRAAK"
// and "Afspraakje", "spraak" matches "afspraak", "cafe" matches "Café".
type HistoryTextMatcher struct {
	q []rune
}

// NewHistoryTextMatcher folds query once for repeated matching.
func NewHistoryTextMatcher(query string) HistoryTextMatcher {
	return HistoryTextMatcher{q: foldSearchText(query)}
}

// Empty reports whether the folded query has no characters; an empty
// matcher matches nothing.
func (m HistoryTextMatcher) Empty() bool { return len(m.q) == 0 }

// Match reports whether the folded query is a substring of the folded text.
func (m HistoryTextMatcher) Match(text string) bool {
	if len(m.q) == 0 || text == "" {
		return false
	}
	t := foldSearchText(text)
	for i := 0; i+len(m.q) <= len(t); i++ {
		if t[i] == m.q[0] && runesHavePrefix(t[i:], m.q) {
			return true
		}
	}
	return false
}
