package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

const lanAddr = "10.42.0.55:1234"

type testClock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *testClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *testClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

// historyEnv is a call service with a fake clock whose state directory can
// be reopened, as after a restart.
type historyEnv struct {
	t     *testing.T
	dir   string
	clock *testClock
	logs  *bytes.Buffer
	eng   *engine.Engine
	devH  http.Handler
	admH  http.Handler
	seq   int
	// configure, when set, changes the engine's config at every start.
	configure func(*engine.Config)
}

func newHistoryEnv(t *testing.T, seed func(*store.State)) *historyEnv {
	t.Helper()
	env := &historyEnv{
		t:     t,
		dir:   t.TempDir(),
		clock: &testClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)},
		logs:  &bytes.Buffer{},
	}
	env.start(seed)
	return env
}

// start opens the state directory and starts an engine on it.
func (env *historyEnv) start(seed func(*store.State)) {
	t := env.t
	t.Helper()
	fs, st, err := store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if seed != nil {
		seed(st)
	}
	cfg := engine.Config{
		Mobile:              httpPixelVoice{},
		Version:             "test",
		APIBaseURL:          "https://10.42.0.40:8443",
		SPKIPin:             strings.Repeat("C", 43),
		RingTimeout:         time.Hour, // the fake clock drives everything; no timer fires
		JoinTimeout:         time.Hour,
		OutboundJoinTimeout: time.Hour,
		OutboundDialTimeout: time.Hour,
		Now:                 env.clock.Now,
		Logger:              slog.New(slog.NewTextHandler(env.logs, nil)),
	}
	if env.configure != nil {
		env.configure(&cfg)
	}
	eng := engine.New(cfg, fs, st, noopARI{}, []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(env.dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	devH, err := NewDeviceHandler(eng)
	if err != nil {
		t.Fatal(err)
	}
	env.eng, env.devH, env.admH = eng, devH, NewAdminHandler(eng)
	t.Cleanup(eng.Close)
}

// restart closes the engine and starts a new one on the same state.
func (env *historyEnv) restart() {
	env.eng.Close()
	env.start(nil)
}

func (env *historyEnv) enroll(name string, platform contract.Platform, withPush bool) contract.EnrollResponse {
	env.t.Helper()
	code, apiErr := env.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: name})
	if apiErr != nil {
		env.t.Fatal(apiErr)
	}
	req := contract.EnrollRequest{Code: code.Code, Platform: platform, DeviceName: name, AppVersion: "0.1.0"}
	if withPush && platform == contract.PlatformIOS {
		req.Push = &contract.PushRegistration{Provider: contract.PushAPNsVoIP, Token: strings.Repeat("ab", 32), Environment: contract.APNsProduction}
	} else if withPush {
		req.Push = &contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-" + strings.ReplaceAll(name, " ", "-")}
	}
	resp, apiErr := env.eng.Enroll(context.Background(), "10.42.0.55", req)
	if apiErr != nil {
		env.t.Fatal(apiErr)
	}
	return resp
}

// ring starts an inbound call and returns its id (seen by ringingDev).
func (env *historyEnv) ring(number string, ringingDev contract.DeviceID) (contract.CallID, string) {
	env.t.Helper()
	env.seq++
	trunk := fmt.Sprintf("trunk-%d", env.seq)
	env.eng.HandleARIEvent(context.Background(), pixelInboundEvent(trunk, number, nil))
	active := env.eng.ActiveCallsFor(ringingDev)
	if len(active) != 1 || active[0].State != contract.StateRinging {
		env.t.Fatalf("expected one ringing call, got %+v", active)
	}
	return active[0].CallID, trunk
}

func (env *historyEnv) channelGone(id string) {
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: id}, Cause: 16})
}

// missedCall rings and lets the caller hang up: inbound, caller_cancelled.
func (env *historyEnv) missedCall(number string, ringingDev contract.DeviceID) contract.CallID {
	env.t.Helper()
	id, trunk := env.ring(number, ringingDev)
	env.clock.Advance(10 * time.Second)
	env.channelGone(trunk)
	return id
}

// answeredCall rings, dev answers and joins, then hangs up: inbound, completed.
func (env *historyEnv) answeredCall(number string, dev contract.DeviceID) contract.CallID {
	env.t.Helper()
	id, _ := env.ring(number, dev)
	env.clock.Advance(5 * time.Second)
	ans, apiErr := env.eng.AnswerCall(context.Background(), dev, id)
	if apiErr != nil || ans.Join == nil {
		env.t.Fatalf("answer: %+v %v", ans, apiErr)
	}
	devChan := fmt.Sprintf("dev-%d", env.seq)
	env.eng.HandleARIEvent(context.Background(), ari.Event{
		Type: "StasisStart", Application: contract.StasisApp, Args: []string{"join"},
		Channel: &ari.Channel{ID: devChan, Name: "PJSIP/" + contract.SIPUsername(dev) + "-0002",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension}},
	})
	if v, _ := env.eng.GetCall(dev, id); v.State != contract.StateConnected {
		env.t.Fatalf("call not connected: %+v", v)
	}
	env.clock.Advance(2 * time.Minute)
	env.channelGone(devChan)
	return id
}

// cancelledOutbound places a call from dev and hangs it up before it
// connects: outbound, cancelled.
func (env *historyEnv) cancelledOutbound(to string, dev contract.DeviceID) contract.CallID {
	env.t.Helper()
	resp, apiErr := env.eng.PlaceCall(context.Background(), dev, string(contract.NewCallID()), contract.PlaceCallRequest{To: to})
	if apiErr != nil {
		env.t.Fatal(apiErr)
	}
	env.clock.Advance(3 * time.Second)
	if _, apiErr := env.eng.HangupCall(context.Background(), dev, resp.Call.CallID); apiErr != nil {
		env.t.Fatal(apiErr)
	}
	return resp.Call.CallID
}

func (env *historyEnv) get(token, rawQuery string) *httpResult {
	path := contract.PathHistory
	if rawQuery != "" {
		path += "?" + rawQuery
	}
	rec := doReq(env.devH, http.MethodGet, path, lanAddr, token, nil)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

type httpResult struct {
	code int
	body []byte
}

// history fetches one page strictly decoded and checks every entry.
func (env *historyEnv) history(token, rawQuery string) contract.HistoryResponse {
	env.t.Helper()
	res := env.get(token, rawQuery)
	if res.code != http.StatusOK {
		env.t.Fatalf("GET /v1/history?%s: %d %s", rawQuery, res.code, res.body)
	}
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	var hr contract.HistoryResponse
	if err := dec.Decode(&hr); err != nil {
		env.t.Fatalf("decode history: %v (%s)", err, res.body)
	}
	if hr.Entries == nil {
		env.t.Fatalf("entries must be an array, got %s", res.body)
	}
	for _, e := range hr.Entries {
		if fe := e.Validate(); fe != nil {
			env.t.Fatalf("entry %s invalid: %v (%s)", e.CallID, fe, res.body)
		}
	}
	return hr
}

// all pages through the whole history with the given page size.
func (env *historyEnv) all(token string, limit int) ([]contract.HistoryEntry, int) {
	env.t.Helper()
	var out []contract.HistoryEntry
	q := url.Values{"limit": {fmt.Sprint(limit)}}
	for pages := 1; ; pages++ {
		hr := env.history(token, q.Encode())
		out = append(out, hr.Entries...)
		if hr.NextBefore == "" {
			return out, pages
		}
		if len(hr.Entries) != limit {
			env.t.Fatalf("page %d has %d entries and a next cursor", pages, len(hr.Entries))
		}
		if pages > 100 {
			env.t.Fatal("paging does not end")
		}
		q.Set("before", hr.NextBefore)
	}
}

func errorOf(t *testing.T, res *httpResult) contract.ErrorBody {
	t.Helper()
	var er contract.ErrorResponse
	if err := json.Unmarshal(res.body, &er); err != nil {
		t.Fatalf("error body: %v (%s)", err, res.body)
	}
	return er.Error
}

func entryByID(entries []contract.HistoryEntry, id contract.CallID) *contract.HistoryEntry {
	for i := range entries {
		if entries[i].CallID == id {
			return &entries[i]
		}
	}
	return nil
}

func TestHistoryAuthAndQueryValidation(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken

	// Empty history: an empty array, no cursor.
	if hr := env.history(tok, ""); len(hr.Entries) != 0 || hr.NextBefore != "" {
		t.Fatalf("empty history: %+v", hr)
	}

	// No, malformed or unknown token: 401 unauthorized.
	for _, bad := range []string{"", "lnkd_nope", "lnkd_" + strings.Repeat("A", 43)} {
		if res := env.get(bad, ""); res.code != http.StatusUnauthorized || errorOf(t, res).Code != contract.ErrUnauthorized {
			t.Fatalf("token %q: %d %s", bad, res.code, res.body)
		}
	}
	// Source outside LAN/Tailscale: 403 forbidden.
	if rec := doReq(env.devH, http.MethodGet, contract.PathHistory, "203.0.113.5:1", tok, nil); rec.Code != http.StatusForbidden {
		t.Fatalf("public source: %d", rec.Code)
	}
	// Wrong method: 405.
	if rec := doReq(env.devH, http.MethodPost, contract.PathHistory, lanAddr, tok, nil); rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST: %d", rec.Code)
	}

	cursor := contract.HistoryCursor{StartedAt: env.clock.Now(), CallID: contract.NewCallID()}.String()
	cases := []struct {
		query string
		code  contract.ErrorCode
		field string
	}{
		{"limit=0", contract.ErrInvalidField, "limit"},
		{"limit=201", contract.ErrInvalidField, "limit"},
		{"limit=-5", contract.ErrInvalidField, "limit"},
		{"limit=ten", contract.ErrInvalidField, "limit"},
		{"limit=", contract.ErrInvalidField, "limit"},
		{"limit=5&limit=6", contract.ErrInvalidField, "limit"},
		{"before=", contract.ErrInvalidField, "before"},
		{"before=not-a-cursor", contract.ErrInvalidField, "before"},
		{"before=" + cursor + "AA", contract.ErrInvalidField, "before"},
		{"before=" + string(contract.NewCallID()), contract.ErrInvalidField, "before"},
		{"offset=10", contract.ErrBadRequest, ""},
		{"limit=5;before=x", contract.ErrBadRequest, ""},
		{"limit=%zz", contract.ErrBadRequest, ""},
	}
	for _, c := range cases {
		res := env.get(tok, c.query)
		eb := errorOf(t, res)
		if res.code != c.code.HTTPStatus() || eb.Code != c.code || eb.Field != c.field {
			t.Errorf("?%s: %d %s, want %s field %q", c.query, res.code, res.body, c.code, c.field)
		}
	}
	for _, ok := range []string{"limit=1", "limit=200", "before=" + cursor, "limit=7&before=" + cursor} {
		env.history(tok, ok)
	}

	// Disabled: 403 device_disabled; enabled again: 200; revoked: 401.
	no, yes := false, true
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &no}); rec.Code != http.StatusOK {
		t.Fatalf("disable: %d", rec.Code)
	}
	if res := env.get(tok, ""); res.code != http.StatusForbidden || errorOf(t, res).Code != contract.ErrDeviceDisabled {
		t.Fatalf("disabled device: %d %s", res.code, res.body)
	}
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &yes}); rec.Code != http.StatusOK {
		t.Fatalf("enable: %d", rec.Code)
	}
	env.history(tok, "")
	if rec := doReq(env.devH, http.MethodDelete, contract.PathDeviceSelf, lanAddr, tok, nil); rec.Code != http.StatusNoContent {
		t.Fatalf("self revoke: %d", rec.Code)
	}
	if res := env.get(tok, ""); res.code != http.StatusUnauthorized {
		t.Fatalf("revoked device: %d %s", res.code, res.body)
	}
}

func TestHistoryPagingVisibilityAndSnapshots(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	// Enrolled without a push token: never rung, so involved in no call.
	tablet := env.enroll("Tab S11", contract.PlatformAndroid, false)
	iosID, foldID := ios.Device.DeviceID, fold.Device.DeviceID

	answered := env.answeredCall("+31201234567", iosID)
	env.clock.Advance(time.Minute)
	outbound := env.cancelledOutbound("0612345678", foldID)
	env.clock.Advance(time.Minute)
	missed := env.missedCall("+31301234567", iosID)

	// Declined on the Fold, then the caller gave up while the iPhone rang.
	env.clock.Advance(time.Minute)
	declinedHere, trunk := env.ring("+31401234567", foldID)
	if _, apiErr := env.eng.DeclineCall(context.Background(), foldID, declinedHere); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.channelGone(trunk)

	// Five more missed calls, three of them in the same second, so pages
	// split calls that tie on started_at.
	var extra []contract.CallID
	for i := 0; i < 5; i++ {
		env.clock.Advance(time.Minute)
		id, trunk := env.ring(fmt.Sprintf("+3150123456%d", i), iosID)
		env.channelGone(trunk)
		extra = append(extra, id)
	}
	for i := 0; i < 3; i++ {
		id, trunk := env.ring(fmt.Sprintf("+3160123456%d", i), iosID)
		env.channelGone(trunk)
		extra = append(extra, id)
	}
	total := 4 + len(extra)

	// Paging: every page size gives every call exactly once, in order.
	reference, _ := env.all(tablet.Credentials.APIToken, contract.MaxHistoryLimit)
	if len(reference) != total {
		t.Fatalf("history has %d entries, want %d", len(reference), total)
	}
	for _, limit := range []int{1, 2, 3, 5, total, total + 1} {
		got, pages := env.all(ios.Credentials.APIToken, limit)
		if wantPages := (total + limit - 1) / limit; pages != wantPages {
			t.Errorf("limit %d: %d pages, want %d", limit, pages, wantPages)
		}
		seen := map[contract.CallID]bool{}
		for i, e := range got {
			if seen[e.CallID] {
				t.Fatalf("limit %d: %s on two pages", limit, e.CallID)
			}
			seen[e.CallID] = true
			if e.CallID != reference[i].CallID {
				t.Fatalf("limit %d: entry %d is %s, want %s", limit, i, e.CallID, reference[i].CallID)
			}
			if i > 0 && !contract.HistoryNewer(got[i-1].StartedAt, got[i-1].CallID, e.StartedAt, e.CallID) {
				t.Fatalf("limit %d: entries %d and %d out of order", limit, i-1, i)
			}
		}
		if len(got) != total {
			t.Fatalf("limit %d: %d entries, want %d", limit, len(got), total)
		}
	}
	if hr := env.history(ios.Credentials.APIToken, ""); len(hr.Entries) != total || hr.NextBefore != "" {
		t.Fatalf("default limit page: %d entries, next %q", len(hr.Entries), hr.NextBefore)
	}

	// What each phone sees.
	iosAll, _ := env.all(ios.Credentials.APIToken, 50)
	foldAll, _ := env.all(fold.Credentials.APIToken, 50)
	check := func(who string, entries []contract.HistoryEntry, id contract.CallID, outcome contract.HistoryOutcome,
		reason contract.EndReason, device contract.DeviceCallState, handledBy contract.DeviceID) *contract.HistoryEntry {
		t.Helper()
		e := entryByID(entries, id)
		if e == nil {
			t.Fatalf("%s: call %s missing", who, id)
		}
		var hb contract.DeviceID
		if e.HandledBy != nil {
			hb = e.HandledBy.DeviceID
		}
		if e.Outcome != outcome || e.EndReason != reason || e.Device != device || hb != handledBy {
			t.Fatalf("%s: call %s = %+v, want %s/%s device %q handled_by %q", who, id, e, outcome, reason, device, handledBy)
		}
		return e
	}
	a := check("ios", iosAll, answered, contract.OutcomeAnswered, contract.EndCompleted, contract.DeviceAnswered, iosID)
	if a.AnsweredAt == nil || a.HandledBy.Name != "iPhone Duo" || a.Remote.Number != "+31201234567" ||
		!a.EndedAt.Equal(a.AnsweredAt.Add(2*time.Minute)) || !a.AnsweredAt.Equal(a.StartedAt.Add(5*time.Second)) {
		t.Fatalf("answered entry: %+v", a)
	}
	check("fold", foldAll, answered, contract.OutcomeAnswered, contract.EndCompleted, contract.DeviceAnsweredElsewhere, iosID)
	check("tablet", reference, answered, contract.OutcomeAnswered, contract.EndCompleted, "", iosID)

	// The Fold's outbound call shows on the iPhone, which was not involved.
	check("fold", foldAll, outbound, contract.OutcomeNotConnected, contract.EndCancelled, contract.DeviceOriginator, foldID)
	o := check("ios", iosAll, outbound, contract.OutcomeNotConnected, contract.EndCancelled, "", foldID)
	if o.AnsweredAt != nil || o.HandledBy.Name != "Galaxy Z Fold8" || o.Remote.Number != "+31612345678" {
		t.Fatalf("outbound entry seen by the iPhone: %+v", o)
	}

	check("ios", iosAll, missed, contract.OutcomeMissed, contract.EndCallerCancelled, contract.DeviceCleared, "")
	check("fold", foldAll, missed, contract.OutcomeMissed, contract.EndCallerCancelled, contract.DeviceCleared, "")
	check("tablet", reference, missed, contract.OutcomeMissed, contract.EndCallerCancelled, "", "")
	check("fold", foldAll, declinedHere, contract.OutcomeMissed, contract.EndCallerCancelled, contract.DeviceDeclined, "")
	check("ios", iosAll, declinedHere, contract.OutcomeMissed, contract.EndCallerCancelled, contract.DeviceCleared, "")

	// Name snapshot: rename the Fold, then revoke it. Its calls keep the
	// name it had when they ended; it can no longer read the history.
	name := "Old Fold"
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, foldID), "", "",
		contract.AdminUpdateDeviceRequest{Name: &name}); rec.Code != http.StatusOK {
		t.Fatalf("rename: %d", rec.Code)
	}
	if rec := doReq(env.admH, http.MethodPost, contract.DevicePath(contract.PathAdminDeviceRevoke, foldID), "", "", nil); rec.Code != http.StatusNoContent {
		t.Fatalf("revoke: %d", rec.Code)
	}
	if res := env.get(fold.Credentials.APIToken, ""); res.code != http.StatusUnauthorized {
		t.Fatalf("revoked Fold reads history: %d", res.code)
	}
	afterRevoke, _ := env.all(ios.Credentials.APIToken, 50)
	if e := entryByID(afterRevoke, outbound); e == nil || e.HandledBy == nil || e.HandledBy.Name != "Galaxy Z Fold8" || e.HandledBy.DeviceID != foldID {
		t.Fatalf("outbound entry after rename and revocation: %+v", e)
	}

	// Persistence: a restart keeps the history exactly, and the 24 h pruning
	// of call records does not touch it.
	before := string(mustJSON(t, afterRevoke))
	env.restart()
	afterRestart, _ := env.all(ios.Credentials.APIToken, 50)
	if string(mustJSON(t, afterRestart)) != before {
		t.Fatalf("history changed across a restart:\n%s\n%s", before, mustJSON(t, afterRestart))
	}
	env.clock.Advance(contract.EndedCallRetention + time.Hour)
	if rec := doReq(env.devH, http.MethodGet, contract.CallPath(contract.PathCall, answered), lanAddr, ios.Credentials.APIToken, nil); rec.Code != http.StatusNotFound {
		t.Fatalf("call record still there after 25 h: %d", rec.Code)
	}
	if got, _ := env.all(ios.Credentials.APIToken, 50); len(got) != total {
		t.Fatalf("history after call records were pruned: %d entries, want %d", len(got), total)
	}

	// No phone number reaches the log.
	for _, n := range []string{"+31201234567", "201234567", "+31612345678", "612345678", "0612345678", "301234567"} {
		if strings.Contains(env.logs.String(), n) {
			t.Fatalf("log contains %q", n)
		}
	}
}

func mustJSON(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestHistoryRetentionByAge(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	first := env.missedCall("+31201234567", ios.Device.DeviceID)
	env.clock.Advance(10 * 24 * time.Hour)
	second := env.missedCall("+31201234568", ios.Device.DeviceID)

	// 90 days after the first call ended it is still there; a minute later
	// it is gone, and the second stays.
	firstEnd := entryByID(env.history(ios.Credentials.APIToken, "").Entries, first).EndedAt
	env.clock.Advance(firstEnd.Add(contract.HistoryRetention).Sub(env.clock.Now()))
	if hr := env.history(ios.Credentials.APIToken, ""); len(hr.Entries) != 2 {
		t.Fatalf("at exactly 90 days: %d entries, want 2", len(hr.Entries))
	}
	env.clock.Advance(time.Minute)
	hr := env.history(ios.Credentials.APIToken, "")
	if len(hr.Entries) != 1 || hr.Entries[0].CallID != second {
		t.Fatalf("after 90 days: %+v", hr.Entries)
	}
	// And it stays gone after a restart.
	env.restart()
	if hr := env.history(ios.Credentials.APIToken, ""); len(hr.Entries) != 1 {
		t.Fatalf("after restart: %d entries", len(hr.Entries))
	}
}

func TestHistoryRetentionByCount(t *testing.T) {
	start := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	// A history that is already full, the oldest entry 1000 minutes ago.
	seed := func(st *store.State) {
		for i := 0; i < contract.MaxHistoryEntries; i++ {
			started := start.Add(-time.Duration(contract.MaxHistoryEntries-i) * time.Minute)
			st.AddHistory(&store.HistoryRecord{
				CallID:    contract.NewCallID(),
				Direction: contract.DirectionInbound,
				EndReason: contract.EndNoDevices,
				Remote:    contract.RemoteParty{Presentation: contract.PresentationUnavailable},
				Devices:   map[contract.DeviceID]contract.DeviceCallState{},
				StartedAt: started,
				EndedAt:   started,
			})
		}
	}
	env := newHistoryEnv(t, seed)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken

	full, _ := env.all(tok, contract.MaxHistoryLimit)
	if len(full) != contract.MaxHistoryEntries {
		t.Fatalf("seeded history: %d entries", len(full))
	}
	oldest := full[len(full)-1].CallID

	newest := env.missedCall("+31201234567", ios.Device.DeviceID)
	got, pages := env.all(tok, contract.MaxHistoryLimit)
	if len(got) != contract.MaxHistoryEntries || pages != contract.MaxHistoryEntries/contract.MaxHistoryLimit {
		t.Fatalf("after one more call: %d entries on %d pages", len(got), pages)
	}
	if got[0].CallID != newest || entryByID(got, oldest) != nil {
		t.Fatal("the newest call was not added or the oldest entry was not dropped")
	}
	env.restart()
	if again, _ := env.all(tok, contract.MaxHistoryLimit); len(again) != contract.MaxHistoryEntries || again[0].CallID != newest {
		t.Fatalf("after restart: %d entries", len(again))
	}
}
