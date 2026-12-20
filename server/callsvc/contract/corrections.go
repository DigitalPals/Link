package contract

import (
	"slices"
	"strings"
)

const (
	MaxVocabularyTerms     = 128
	MaxVocabularyTermRunes = 80
	// Allows JSON escaping of two long segments or a full vocabulary.
	MaxCorrectionBodyBytes = 128 << 10
)

// Vocabulary is shared only by the phones and the home worker. No contact
// identifiers, phone numbers or links back to a source call are needed.
// Terms retain the order supplied by the phones, with the most recently
// remembered spelling last. Workers can use this order to break ties.
type Vocabulary struct {
	Version int64    `json:"version"`
	Terms   []string `json:"terms"`
}

type PutVocabularyRequest struct {
	Version *int64   `json:"version"`
	Terms   []string `json:"terms"`
}

func validTerm(s string) bool {
	return validText(s, MaxVocabularyTermRunes) && strings.TrimSpace(s) == s && !strings.ContainsAny(s, "\u2028\u2029")
}

func (v Vocabulary) Validate() *FieldError {
	if v.Version < 0 {
		return fieldErr(ErrInvalidField, "version")
	}
	if v.Terms == nil || len(v.Terms) > MaxVocabularyTerms {
		return fieldErr(ErrInvalidField, "terms")
	}
	for i, term := range v.Terms {
		if !validTerm(term) || slices.ContainsFunc(v.Terms[:i], func(t string) bool { return strings.EqualFold(t, term) }) {
			return fieldErr(ErrInvalidField, "terms")
		}
	}
	return nil
}

// TranscriptPatchRequest edits exactly one segment, or requests a fresh
// summary. A stale copy must not overwrite an edit made on another phone.
type TranscriptPatchRequest struct {
	Index      *int   `json:"index,omitempty"`
	Expected   string `json:"expected,omitempty"`
	Text       string `json:"text,omitempty"`
	Remember   string `json:"remember,omitempty"`
	Regenerate bool   `json:"regenerate,omitempty"`
}

func (p TranscriptPatchRequest) Validate() *FieldError {
	if p.Regenerate {
		if p.Index != nil || p.Expected != "" || p.Text != "" || p.Remember != "" {
			return fieldErr(ErrInvalidField, "regenerate")
		}
		return nil
	}
	if p.Index == nil || *p.Index < 0 || *p.Index >= MaxTranscriptSegments {
		return fieldErr(ErrInvalidField, "index")
	}
	if !validText(p.Expected, MaxTranscriptSegmentTextRunes) || isBlank(p.Expected) {
		return fieldErr(ErrInvalidField, "expected")
	}
	if !validText(p.Text, MaxTranscriptSegmentTextRunes) || isBlank(p.Text) || strings.ContainsAny(p.Text, "\u2028\u2029") {
		return fieldErr(ErrInvalidField, "text")
	}
	if p.Remember != "" && !validTerm(p.Remember) {
		return fieldErr(ErrInvalidField, "remember")
	}
	return nil
}
