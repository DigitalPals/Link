package contract

import (
	"encoding/base64"
	"encoding/json"
	"net/url"
	"strings"
	"testing"
	"time"
)

// TestHistoryOutcomeFor fixes the outcome of every end reason in both
// directions, connected or not. A new EndReason fails this test until its
// outcome is decided here.
func TestHistoryOutcomeFor(t *testing.T) {
	type row struct {
		inbound, inboundConnected, outbound, outboundConnected HistoryOutcome
	}
	missed := row{OutcomeMissed, OutcomeAnswered, OutcomeNotConnected, OutcomeCompleted}
	want := map[EndReason]row{
		EndCompleted:         missed, // only reachable connected: answered / completed
		EndCallerCancelled:   missed,
		EndTimeout:           missed,
		EndDeclined:          {OutcomeDeclined, OutcomeAnswered, OutcomeNotConnected, OutcomeCompleted},
		EndNoDevices:         missed,
		EndLineBusy:          missed,
		EndAnswerFailed:      missed,
		EndCancelled:         missed,
		EndRemoteBusy:        missed,
		EndRemoteUnavailable: missed,
		EndSetupFailed:       missed,
		EndServiceRestart:    missed, // a connected call whose legs were gone after a restart was answered
		EndQuietHours:        missed, // never rang a phone
		EndAssistant:         missed, // only reachable after the assistant answered: assistant
		EndAssistantFailed:   missed, // before the assistant answered (it couldn't start): missed; after: assistant
	}
	if len(want) != len(AllEndReasons) {
		t.Fatalf("table has %d end reasons, contract has %d", len(want), len(AllEndReasons))
	}
	for _, r := range AllEndReasons {
		w, ok := want[r]
		if !ok {
			t.Errorf("end reason %s has no expected outcome", r)
			continue
		}
		cases := []struct {
			d         Direction
			connected bool
			want      HistoryOutcome
		}{
			{DirectionInbound, false, w.inbound},
			{DirectionInbound, true, w.inboundConnected},
			{DirectionOutbound, false, w.outbound},
			{DirectionOutbound, true, w.outboundConnected},
		}
		for _, c := range cases {
			got := HistoryOutcomeFor(c.d, r, c.connected, false)
			if got != c.want {
				t.Errorf("HistoryOutcomeFor(%s, %s, connected=%v) = %s, want %s", c.d, r, c.connected, got, c.want)
			}
			// A call the assistant answered: assistant unless a phone took it
			// (put through); outbound calls never have one.
			withAssistant := c.want
			if c.d == DirectionInbound && !c.connected {
				withAssistant = OutcomeAssistant
			}
			if got := HistoryOutcomeFor(c.d, r, c.connected, true); got != withAssistant {
				t.Errorf("HistoryOutcomeFor(%s, %s, connected=%v, assistant) = %s, want %s", c.d, r, c.connected, got, withAssistant)
			}
			if !containsValue(AllHistoryOutcomes, got) {
				t.Errorf("outcome %q is not in AllHistoryOutcomes", got)
			}
		}
	}
	// The ordinary ends, as a reader would check them.
	if HistoryOutcomeFor(DirectionInbound, EndCompleted, true, false) != OutcomeAnswered ||
		HistoryOutcomeFor(DirectionInbound, EndDeclined, false, false) != OutcomeDeclined ||
		HistoryOutcomeFor(DirectionInbound, EndCallerCancelled, false, false) != OutcomeMissed ||
		HistoryOutcomeFor(DirectionOutbound, EndCompleted, true, false) != OutcomeCompleted ||
		HistoryOutcomeFor(DirectionOutbound, EndRemoteBusy, false, false) != OutcomeNotConnected ||
		HistoryOutcomeFor(DirectionInbound, EndAssistant, false, true) != OutcomeAssistant ||
		HistoryOutcomeFor(DirectionInbound, EndAssistantFailed, false, true) != OutcomeAssistant ||
		HistoryOutcomeFor(DirectionInbound, EndAssistantFailed, false, false) != OutcomeMissed ||
		HistoryOutcomeFor(DirectionInbound, EndCallerCancelled, false, true) != OutcomeAssistant ||
		HistoryOutcomeFor(DirectionInbound, EndCompleted, true, true) != OutcomeAnswered {
		t.Fatal("ordinary outcomes wrong")
	}
}

func TestHistoryCursorRoundTrip(t *testing.T) {
	c := HistoryCursor{StartedAt: time.Date(2026, 12, 10, 20, 51, 2, 0, time.UTC), CallID: "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"}
	s := c.String()
	if strings.ContainsAny(s, "+/=") {
		t.Fatalf("cursor %q is not unpadded base64url", s)
	}
	got, ok := ParseHistoryCursor(s)
	if !ok || got.CallID != c.CallID || !got.StartedAt.Equal(c.StartedAt) {
		t.Fatalf("ParseHistoryCursor(%q) = %+v, %v", s, got, ok)
	}

	enc := func(raw string) string { return base64.RawURLEncoding.EncodeToString([]byte(raw)) }
	id := string(c.CallID)
	bad := map[string]string{
		"empty":             "",
		"padded":            base64.URLEncoding.EncodeToString([]byte("1796935862000." + id)),
		"std alphabet":      s[:len(s)-1] + "+",
		"not base64":        "!!!!",
		"line break":        s[:10] + "\n" + s[10:],
		"too long":          strings.Repeat("A", maxHistoryCursorLength+4),
		"no separator":      enc("1796935862000" + id),
		"negative time":     enc("-1." + id),
		"signed time":       enc("+1796935862000." + id),
		"leading zero":      enc("01796935862000." + id),
		"not a number":      enc("abc." + id),
		"uppercase id":      enc("1796935862000." + strings.ToUpper(id)),
		"not a uuid v4":     enc("1796935862000.5a6b7c8d-9e0f-1a1b-8c2d-3e4f5a6b7c8d"),
		"trailing data":     enc("1796935862000." + id + ".x"),
		"empty id":          enc("1796935862000."),
		"empty time":        enc("." + id),
		"call id, not json": id,
	}
	for name, in := range bad {
		if _, ok := ParseHistoryCursor(in); ok {
			t.Errorf("%s: ParseHistoryCursor(%q) accepted", name, in)
		}
	}
}

func TestHistoryOrderAndCursorAfter(t *testing.T) {
	t0 := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	a, b := CallID("aaaaaaaa-0000-4000-8000-000000000000"), CallID("bbbbbbbb-0000-4000-8000-000000000000")
	if !HistoryNewer(t0.Add(time.Second), a, t0, b) {
		t.Error("later start must come first")
	}
	if !HistoryNewer(t0, b, t0, a) || HistoryNewer(t0, a, t0, b) {
		t.Error("same start: larger call id must come first")
	}
	if HistoryNewer(t0, a, t0, a) {
		t.Error("an entry is not newer than itself")
	}
	cur := HistoryCursor{StartedAt: t0, CallID: b}
	if !cur.After(t0, a) || cur.After(t0, b) || cur.After(t0.Add(time.Second), a) || !cur.After(t0.Add(-time.Second), b) {
		t.Error("HistoryCursor.After disagrees with the history order")
	}
}

func TestParseHistoryQuery(t *testing.T) {
	cursor := HistoryCursor{StartedAt: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC), CallID: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"}.String()

	q, fe := ParseHistoryQuery(url.Values{})
	if fe != nil || q.Limit != DefaultHistoryLimit || q.Before != nil {
		t.Fatalf("empty query: %+v %v", q, fe)
	}
	q, fe = ParseHistoryQuery(url.Values{"limit": {"200"}, "before": {cursor}})
	if fe != nil || q.Limit != MaxHistoryLimit || q.Before == nil || q.Before.String() != cursor {
		t.Fatalf("full query: %+v %v", q, fe)
	}
	if q, fe := ParseHistoryQuery(url.Values{"limit": {"1"}}); fe != nil || q.Limit != 1 {
		t.Fatalf("limit=1: %+v %v", q, fe)
	}

	cases := []struct {
		q     url.Values
		code  ErrorCode
		field string
	}{
		{url.Values{"limit": {"0"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"201"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"-1"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"+5"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {""}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"abc"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"1.5"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {" 5"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"99999999999999999999"}}, ErrInvalidField, "limit"},
		{url.Values{"limit": {"5", "6"}}, ErrInvalidField, "limit"},
		{url.Values{"before": {""}}, ErrInvalidField, "before"},
		{url.Values{"before": {"garbage"}}, ErrInvalidField, "before"},
		{url.Values{"before": {cursor, cursor}}, ErrInvalidField, "before"},
		{url.Values{"cursor": {cursor}}, ErrBadRequest, ""},
		{url.Values{"limit": {"0"}, "offset": {"5"}}, ErrBadRequest, ""},
	}
	for _, c := range cases {
		_, fe := ParseHistoryQuery(c.q)
		if fe == nil || fe.Code != c.code || fe.Field != c.field {
			t.Errorf("ParseHistoryQuery(%v) = %v, want %s/%q", c.q, fe, c.code, c.field)
		}
	}
}

func TestHistoryEntryValidate(t *testing.T) {
	var resp HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response.json"), &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Entries) < 2 {
		t.Fatal("fixture needs an inbound and an outbound entry")
	}
	in, out := resp.Entries[0], resp.Entries[1]
	if in.Direction != DirectionInbound || in.HandledBy != nil || out.Direction != DirectionOutbound || out.HandledBy == nil {
		t.Fatal("fixture entries are not the inbound missed and outbound completed examples")
	}
	for _, e := range []HistoryEntry{in, out} {
		if fe := e.Validate(); fe != nil {
			t.Fatalf("fixture entry %s invalid: %v", e.CallID, fe)
		}
	}
	notInvolved := in
	notInvolved.Device = ""
	if fe := notInvolved.Validate(); fe != nil {
		t.Fatalf("entry without device refused: %v", fe)
	}

	late := out.StartedAt.Add(-time.Hour)
	cases := []struct {
		name   string
		base   HistoryEntry
		mutate func(*HistoryEntry)
		field  string
	}{
		{"call id", in, func(e *HistoryEntry) { e.CallID = "x" }, "call_id"},
		{"direction", in, func(e *HistoryEntry) { e.Direction = "sideways" }, "direction"},
		{"end reason", in, func(e *HistoryEntry) { e.EndReason = "" }, "end_reason"},
		{"outcome mismatch", in, func(e *HistoryEntry) { e.Outcome = OutcomeDeclined }, "outcome"},
		{"outbound outcome on inbound", in, func(e *HistoryEntry) { e.Outcome = OutcomeNotConnected }, "outcome"},
		{"ringing after end", in, func(e *HistoryEntry) { e.Device = DeviceRinging }, "device"},
		{"originator inbound", in, func(e *HistoryEntry) { e.Device = DeviceOriginator }, "device"},
		{"answered outbound", out, func(e *HistoryEntry) { e.Device = DeviceAnswered }, "device"},
		{"unknown device", in, func(e *HistoryEntry) { e.Device = "maybe" }, "device"},
		{"outbound without handler", out, func(e *HistoryEntry) { e.HandledBy = nil }, "handled_by"},
		{"answered here without handler", in, func(e *HistoryEntry) { e.Device = DeviceAnswered }, "handled_by"},
		{"handler id", out, func(e *HistoryEntry) { e.HandledBy = &HandledBy{DeviceID: "x", Name: "Fold"} }, "handled_by.device_id"},
		{"handler name", out, func(e *HistoryEntry) { e.HandledBy = &HandledBy{DeviceID: out.HandledBy.DeviceID} }, "handled_by.name"},
		{"number while withheld", in, func(e *HistoryEntry) { e.Remote.Presentation = PresentationRestricted }, "remote.number"},
		{"presentation", in, func(e *HistoryEntry) { e.Remote.Presentation = "" }, "remote.presentation"},
		{"no start", in, func(e *HistoryEntry) { e.StartedAt = time.Time{} }, "started_at"},
		{"answered before start", out, func(e *HistoryEntry) { e.AnsweredAt = &late }, "answered_at"},
		{"ended before start", in, func(e *HistoryEntry) { e.EndedAt = e.StartedAt.Add(-time.Second) }, "ended_at"},
	}
	for _, c := range cases {
		e := c.base
		if c.base.HandledBy != nil {
			hb := *c.base.HandledBy
			e.HandledBy = &hb
		}
		c.mutate(&e)
		if fe := e.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: got %v, want invalid_field/%s", c.name, fe, c.field)
		}
	}
}
