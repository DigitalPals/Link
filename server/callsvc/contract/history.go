package contract

import (
	"encoding/base64"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// History order: newest started_at first; calls that started in the same
// millisecond (in practice the same second, the API's precision) are ordered
// by call id, larger first. The order is total, so a cursor names one exact
// position and paging never repeats or skips an entry.

// HistoryNewer reports whether the call (aStart, a) comes before the call
// (bStart, b) in the history order.
func HistoryNewer(aStart time.Time, a CallID, bStart time.Time, b CallID) bool {
	am, bm := aStart.UnixMilli(), bStart.UnixMilli()
	if am != bm {
		return am > bm
	}
	return a > b
}

// HistoryCursor is the position of the last entry of a history page; the
// next page holds the entries after it in the history order. Its String form
// is the next_before value and the ?before= parameter. Apps treat it as
// opaque and pass it back unchanged; it is defined here only so the server's
// encoder and parser live together and the fixture can be checked.
type HistoryCursor struct {
	StartedAt time.Time
	CallID    CallID
}

// maxHistoryCursorLength bounds what ParseHistoryCursor looks at; a real
// cursor is about 70 characters.
const maxHistoryCursorLength = 128

// String encodes the cursor: unpadded base64url of
// "<started_at as unix milliseconds>.<call_id>".
func (c HistoryCursor) String() string {
	raw := strconv.FormatInt(c.StartedAt.UnixMilli(), 10) + "." + string(c.CallID)
	return base64.RawURLEncoding.EncodeToString([]byte(raw))
}

// After reports whether the entry (startedAt, id) belongs after the cursor,
// on a later page.
func (c HistoryCursor) After(startedAt time.Time, id CallID) bool {
	return HistoryNewer(c.StartedAt, c.CallID, startedAt, id)
}

// ParseHistoryCursor decodes a cursor made by HistoryCursor.String. Only the
// exact form String produces is accepted.
func ParseHistoryCursor(s string) (HistoryCursor, bool) {
	if s == "" || len(s) > maxHistoryCursorLength {
		return HistoryCursor{}, false
	}
	raw, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return HistoryCursor{}, false
	}
	msText, id, ok := strings.Cut(string(raw), ".")
	if !ok {
		return HistoryCursor{}, false
	}
	ms, err := strconv.ParseInt(msText, 10, 64)
	if err != nil || ms < 0 {
		return HistoryCursor{}, false
	}
	c := HistoryCursor{StartedAt: time.UnixMilli(ms).UTC(), CallID: CallID(id)}
	// The round trip refuses leading zeros, signs, padding, line breaks and
	// other spellings the base64 and integer decoders tolerate.
	if !c.CallID.Valid() || c.String() != s {
		return HistoryCursor{}, false
	}
	return c, true
}

// HistoryQuery is the parsed query of GET /v1/history.
type HistoryQuery struct {
	Limit  int            // 1..MaxHistoryLimit
	Before *HistoryCursor // nil for the first (newest) page
}

// ParseHistoryQuery checks the query parameters of GET /v1/history:
//
//   - an unknown parameter is bad_request, like an unknown JSON field;
//   - limit, when present, must appear once and be a decimal integer from 1
//     to MaxHistoryLimit (default DefaultHistoryLimit), else invalid_field
//     with field "limit";
//   - before, when present, must appear once and be a next_before value the
//     server produced, else invalid_field with field "before".
func ParseHistoryQuery(q url.Values) (HistoryQuery, *FieldError) {
	for name := range q {
		if name != HistoryParamLimit && name != HistoryParamBefore {
			return HistoryQuery{}, &FieldError{Code: ErrBadRequest}
		}
	}
	out := HistoryQuery{Limit: DefaultHistoryLimit}
	if vs, ok := q[HistoryParamLimit]; ok {
		n, ok := parseHistoryLimit(vs)
		if !ok {
			return HistoryQuery{}, fieldErr(ErrInvalidField, HistoryParamLimit)
		}
		out.Limit = n
	}
	if vs, ok := q[HistoryParamBefore]; ok {
		if len(vs) != 1 {
			return HistoryQuery{}, fieldErr(ErrInvalidField, HistoryParamBefore)
		}
		c, ok := ParseHistoryCursor(vs[0])
		if !ok {
			return HistoryQuery{}, fieldErr(ErrInvalidField, HistoryParamBefore)
		}
		out.Before = &c
	}
	return out, nil
}

func parseHistoryLimit(vs []string) (int, bool) {
	if len(vs) != 1 || len(vs[0]) > 4 || !allDigits(vs[0]) {
		return 0, false
	}
	n, err := strconv.Atoi(vs[0])
	if err != nil || n < 1 || n > MaxHistoryLimit {
		return 0, false
	}
	return n, true
}
