package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// favouritesVectors are the shared ValidateFavourites vectors; every one of
// them also goes through PUT /v1/favourites here.
const favouritesVectors = "../../contract/testdata/favourites_rules.json"

func (env *historyEnv) getFavouritesRaw(token string) *httpResult {
	rec := doReq(env.devH, http.MethodGet, contract.PathFavourites, lanAddr, token, nil)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

// favourites fetches the list strictly decoded.
func (env *historyEnv) favourites(token string) contract.FavouritesResponse {
	env.t.Helper()
	res := env.getFavouritesRaw(token)
	if res.code != http.StatusOK {
		env.t.Fatalf("GET /v1/favourites: %d %s", res.code, res.body)
	}
	return decodeFavourites(env.t, res)
}

func decodeFavourites(t *testing.T, res *httpResult) contract.FavouritesResponse {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	var fr contract.FavouritesResponse
	if err := dec.Decode(&fr); err != nil {
		t.Fatalf("decode favourites: %v (%s)", err, res.body)
	}
	if fr.Favourites == nil {
		t.Fatalf("favourites must be an array, got %s", res.body)
	}
	return fr
}

func (env *historyEnv) putFavouritesRaw(token string, body any) *httpResult {
	rec := doReq(env.devH, http.MethodPut, contract.PathFavourites, lanAddr, token, body)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

func putBody(version int64, numbers ...string) contract.PutFavouritesRequest {
	req := contract.PutFavouritesRequest{Favourites: []contract.FavouriteEntry{}, Version: version}
	for _, n := range numbers {
		req.Favourites = append(req.Favourites, contract.FavouriteEntry{Number: n})
	}
	return req
}

// putFavourites sends a PUT that must succeed and returns the answer.
func (env *historyEnv) putFavourites(token string, version int64, numbers ...string) contract.FavouritesResponse {
	env.t.Helper()
	res := env.putFavouritesRaw(token, putBody(version, numbers...))
	if res.code != http.StatusOK {
		env.t.Fatalf("PUT /v1/favourites %v (version %d): %d %s", numbers, version, res.code, res.body)
	}
	return decodeFavourites(env.t, res)
}

func numbersOf(fr contract.FavouritesResponse) []string {
	out := make([]string, len(fr.Favourites))
	for i, e := range fr.Favourites {
		out[i] = e.Number
	}
	return out
}

func sameNumbers(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// checkNoNumbersLogged fails when a log line carries one of the numbers
// (its last nine digits catch every written form).
func checkNoNumbersLogged(t *testing.T, env *historyEnv, numbers ...string) {
	t.Helper()
	logs := env.logs.String()
	for _, n := range numbers {
		if len(n) > 9 && strings.Contains(logs, n[len(n)-9:]) {
			t.Errorf("a log line carries %s:\n%s", contract.RedactNumber(n), logs)
		}
	}
	if !strings.Contains(logs, "favourites") {
		t.Errorf("no favourites log lines at all:\n%s", logs)
	}
}

func TestFavouritesAuthAndMethods(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken

	// An empty list at version 0, as an array.
	res := env.getFavouritesRaw(tok)
	if res.code != http.StatusOK || string(res.body) != "{\"favourites\":[],\"version\":0}\n" {
		t.Fatalf("empty favourites: %d %s", res.code, res.body)
	}

	// No, malformed or unknown token: 401 unauthorized, for GET and PUT.
	for _, bad := range []string{"", "lnkd_nope", "lnkd_" + strings.Repeat("A", 43)} {
		for _, res := range []*httpResult{env.getFavouritesRaw(bad), env.putFavouritesRaw(bad, putBody(0, "0612345678"))} {
			if res.code != http.StatusUnauthorized || errorOf(t, res).Code != contract.ErrUnauthorized {
				t.Fatalf("token %q: %d %s", bad, res.code, res.body)
			}
		}
	}
	// Source outside LAN/Tailscale: 403 forbidden.
	for _, method := range []string{http.MethodGet, http.MethodPut} {
		rec := doReq(env.devH, method, contract.PathFavourites, "203.0.113.5:1", tok, putBody(0, "0612345678"))
		if rec.Code != http.StatusForbidden || !strings.Contains(rec.Body.String(), string(contract.ErrForbidden)) {
			t.Fatalf("%s from a public source: %d %s", method, rec.Code, rec.Body)
		}
	}
	// Other methods: 405.
	for _, method := range []string{http.MethodPost, http.MethodDelete, http.MethodPatch} {
		if rec := doReq(env.devH, method, contract.PathFavourites, lanAddr, tok, nil); rec.Code != http.StatusMethodNotAllowed {
			t.Fatalf("%s: %d", method, rec.Code)
		}
	}

	// Disabled: 403 device_disabled for both; enabled again: 200; revoked: 401.
	no, yes := false, true
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &no}); rec.Code != http.StatusOK {
		t.Fatalf("disable: %d", rec.Code)
	}
	for _, res := range []*httpResult{env.getFavouritesRaw(tok), env.putFavouritesRaw(tok, putBody(0, "0612345678"))} {
		if res.code != http.StatusForbidden || errorOf(t, res).Code != contract.ErrDeviceDisabled {
			t.Fatalf("disabled device: %d %s", res.code, res.body)
		}
	}
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &yes}); rec.Code != http.StatusOK {
		t.Fatalf("enable: %d", rec.Code)
	}
	if fr := env.favourites(tok); fr.Version != 0 || len(fr.Favourites) != 0 {
		t.Fatalf("the disabled device's PUT changed the list: %+v", fr)
	}
	if fr := env.putFavourites(tok, 0, "0612345678"); fr.Version != 1 {
		t.Fatalf("PUT: %+v", fr)
	}
	if rec := doReq(env.devH, http.MethodDelete, contract.PathDeviceSelf, lanAddr, tok, nil); rec.Code != http.StatusNoContent {
		t.Fatalf("self revoke: %d", rec.Code)
	}
	for _, res := range []*httpResult{env.getFavouritesRaw(tok), env.putFavouritesRaw(tok, putBody(1))} {
		if res.code != http.StatusUnauthorized {
			t.Fatalf("revoked device: %d %s", res.code, res.body)
		}
	}
	checkNoNumbersLogged(t, env, "+31612345678")
}

// TestFavouritesPutVectors sends every shared vector through the API: a
// refused list is the vector's 422 and changes nothing; an accepted one is
// stored as the vector's normalised list, and the version goes up only when
// that list differs from the stored one.
func TestFavouritesPutVectors(t *testing.T) {
	raw, err := os.ReadFile(favouritesVectors)
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		Cases []struct {
			About string   `json:"about"`
			In    []string `json:"in"`
			Want  []string `json:"want"`
			Error *struct {
				Status int                `json:"status"`
				Code   contract.ErrorCode `json:"code"`
				Field  string             `json:"field"`
			} `json:"error"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(raw, &file); err != nil {
		t.Fatal(err)
	}
	env := newHistoryEnv(t, nil)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	tok := fold.Credentials.APIToken

	cur := env.favourites(tok)
	bumps, same, refused := 0, 0, 0
	var logged []string
	for _, v := range file.Cases {
		res := env.putFavouritesRaw(tok, putBody(cur.Version, v.In...))
		if v.Error != nil {
			refused++
			eb := errorOf(t, res)
			if res.code != v.Error.Status || eb.Code != v.Error.Code || eb.Field != v.Error.Field {
				t.Errorf("%s: %d %s, want %d %s on %s", v.About, res.code, res.body, v.Error.Status, v.Error.Code, v.Error.Field)
			}
			if after := env.favourites(tok); after.Version != cur.Version || !sameNumbers(numbersOf(after), numbersOf(cur)) {
				t.Errorf("%s: a refused PUT changed the list: %+v", v.About, after)
			}
			continue
		}
		if res.code != http.StatusOK {
			t.Errorf("%s: %d %s", v.About, res.code, res.body)
			continue
		}
		got := decodeFavourites(t, res)
		want := cur.Version
		if !sameNumbers(v.Want, numbersOf(cur)) {
			want++
			bumps++
		} else {
			same++
		}
		if !sameNumbers(numbersOf(got), v.Want) || got.Version != want {
			t.Errorf("%s: stored %v version %d, want %v version %d", v.About, numbersOf(got), got.Version, v.Want, want)
		}
		if after := env.favourites(tok); after.Version != got.Version || !sameNumbers(numbersOf(after), numbersOf(got)) {
			t.Errorf("%s: GET %+v differs from the PUT answer %+v", v.About, after, got)
		}
		cur = got
		logged = append(logged, v.Want...)
	}
	if bumps < 5 || same < 3 || refused < 10 {
		t.Errorf("%d changes, %d identical lists, %d refusals: the vectors no longer exercise the API", bumps, same, refused)
	}
	checkNoNumbersLogged(t, env, logged...)
}

func TestFavouritesBadRequestsAndConflicts(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken
	stored := env.putFavourites(tok, 0, "0612345678", "020 123 4567")
	if stored.Version != 1 || !sameNumbers(numbersOf(stored), []string{"+31612345678", "+31201234567"}) {
		t.Fatalf("first PUT: %+v", stored)
	}

	cases := []struct {
		about string
		body  string
		code  contract.ErrorCode
		field string
	}{
		{"a name next to the number", `{"favourites":[{"number":"+31612345678","name":"Anna"}],"version":1}`, contract.ErrBadRequest, ""},
		{"an unknown top-level field", `{"favourites":[],"version":1,"device":"x"}`, contract.ErrBadRequest, ""},
		{"malformed JSON", `{"favourites":[`, contract.ErrBadRequest, ""},
		{"version as a string", `{"favourites":[],"version":"1"}`, contract.ErrBadRequest, ""},
		{"favourites as an object", `{"favourites":{"number":"+31612345678"},"version":1}`, contract.ErrBadRequest, ""},
		{"a bare number in the list", `{"favourites":["+31612345678"],"version":1}`, contract.ErrBadRequest, ""},
		{"trailing data", `{"favourites":[],"version":1} {}`, contract.ErrBadRequest, ""},
		{"too large", `{"favourites":[{"number":"` + strings.Repeat("0", 9000) + `"}],"version":1}`, contract.ErrPayloadTooLarge, ""},
		{"no list", `{"version":1}`, contract.ErrInvalidField, "favourites"},
		{"a null list", `{"favourites":null,"version":1}`, contract.ErrInvalidField, "favourites"},
		{"a stale version", `{"favourites":[],"version":0}`, contract.ErrFavouritesChanged, ""},
		{"a future version", `{"favourites":[],"version":2}`, contract.ErrFavouritesChanged, ""},
		{"a negative version", `{"favourites":[],"version":-1}`, contract.ErrFavouritesChanged, ""},
		{"no version", `{"favourites":[]}`, contract.ErrFavouritesChanged, ""},
		{"the version is checked before the list", `{"favourites":[{"number":"112"}],"version":0}`, contract.ErrFavouritesChanged, ""},
		{"a refused number", `{"favourites":[{"number":"+31612345678"},{"number":"0900 1234567"}],"version":1}`,
			contract.ErrNumberPremium, "favourites[1].number"},
	}
	for _, c := range cases {
		res := env.putFavouritesRaw(tok, c.body)
		eb := errorOf(t, res)
		if res.code != c.code.HTTPStatus() || eb.Code != c.code || eb.Field != c.field {
			t.Errorf("%s: %d %s, want %s field %q", c.about, res.code, res.body, c.code, c.field)
		}
		if after := env.favourites(tok); after.Version != stored.Version || !sameNumbers(numbersOf(after), numbersOf(stored)) {
			t.Fatalf("%s changed the list: %+v", c.about, after)
		}
	}
	// The 409 body is the fixture's shape: a code and a message, no field.
	res := env.putFavouritesRaw(tok, putBody(0))
	var er contract.ErrorResponse
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&er); err != nil || er.Error.Code != contract.ErrFavouritesChanged || er.Error.Message == "" {
		t.Fatalf("409 body: %s (%v)", res.body, err)
	}
	checkNoNumbersLogged(t, env, "+31612345678", "+31201234567")
}

// sseStream is one device's live GET /v1/events stream.
type sseStream struct {
	t  *testing.T
	sc *bufio.Scanner
}

func openStream(t *testing.T, ctx context.Context, srv *httptest.Server, token string) *sseStream {
	t.Helper()
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+contract.PathEvents, nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("events: %d", resp.StatusCode)
	}
	s := &sseStream{t: t, sc: bufio.NewScanner(resp.Body)}
	t.Cleanup(func() { _ = resp.Body.Close() })
	if ev, _ := s.next(); ev != string(contract.EventHello) {
		t.Fatalf("first event %q, want hello", ev)
	}
	return s
}

func (s *sseStream) next() (string, string) {
	var evType, data string
	for s.sc.Scan() {
		line := s.sc.Text()
		switch {
		case strings.HasPrefix(line, "event: "):
			evType = strings.TrimPrefix(line, "event: ")
		case strings.HasPrefix(line, "data: "):
			data = strings.TrimPrefix(line, "data: ")
		case line == "" && evType != "":
			return evType, data
		}
	}
	return "", ""
}

// expectFavouritesEvent reads the next event, which must be the favourites
// event with exactly this version.
func (s *sseStream) expectFavouritesEvent(who string, version int64) {
	s.t.Helper()
	ev, data := s.next()
	want, _ := json.Marshal(contract.FavouritesEvent{Version: version})
	if ev != string(contract.EventFavourites) || data != string(want) {
		s.t.Fatalf("%s: event %q %s, want favourites %s", who, ev, data, want)
	}
}

// TestFavouritesSharedVersionAndEvents: both phones see and edit one list;
// every change reaches every device's open stream (the sender's too) with
// the new version; an identical PUT keeps the version and sends nothing.
func TestFavouritesSharedVersionAndEvents(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	iosTok, foldTok := ios.Credentials.APIToken, fold.Credentials.APIToken

	srv := httptest.NewServer(env.devH)
	defer srv.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	iosStream := openStream(t, ctx, srv, iosTok)
	foldStream := openStream(t, ctx, srv, foldTok)
	// A second stream of one device gets the event too.
	foldStream2 := openStream(t, ctx, srv, foldTok)
	// Hub subscribers see exactly what was published, so "no event" can be
	// checked without waiting.
	iosHub, unsub := env.eng.SSE().Subscribe(ios.Device.DeviceID)
	defer unsub()
	noEvent := func(step string) {
		t.Helper()
		select {
		case ev := <-iosHub:
			t.Fatalf("%s: unexpected %s event %s", step, ev.Type, ev.Data)
		default:
		}
	}
	hubEvent := func(version int64) {
		t.Helper()
		select {
		case ev := <-iosHub:
			want, _ := json.Marshal(contract.FavouritesEvent{Version: version})
			if ev.Type != contract.EventFavourites || string(ev.Data) != string(want) {
				t.Fatalf("hub event %s %s, want favourites version %d", ev.Type, ev.Data, version)
			}
		default:
			t.Fatalf("no hub event for version %d", version)
		}
	}

	// The iPhone adds two favourites: version 1 on every stream.
	v1 := env.putFavourites(iosTok, 0, "06 1234 5678", "+31 20 123 4567")
	if v1.Version != 1 {
		t.Fatalf("first change: %+v", v1)
	}
	hubEvent(1)
	iosStream.expectFavouritesEvent("iPhone (sender)", 1)
	foldStream.expectFavouritesEvent("Fold", 1)
	foldStream2.expectFavouritesEvent("Fold, second stream", 1)

	// The Fold sees the same list.
	if fr := env.favourites(foldTok); fr.Version != 1 || !sameNumbers(numbersOf(fr), []string{"+31612345678", "+31201234567"}) {
		t.Fatalf("Fold GET: %+v", fr)
	}
	// The Fold sends the same list in another spelling: no change, no event.
	if fr := env.putFavourites(foldTok, 1, "0612345678", "020-1234567"); fr.Version != 1 {
		t.Fatalf("identical list bumped the version: %+v", fr)
	}
	noEvent("identical PUT")
	// A Fold with a stale version: 409, nothing changes, no event.
	if res := env.putFavouritesRaw(foldTok, putBody(0, "1233")); res.code != http.StatusConflict ||
		errorOf(t, res).Code != contract.ErrFavouritesChanged {
		t.Fatalf("stale PUT: %d %s", res.code, res.body)
	}
	noEvent("stale PUT")
	// A refused list sends nothing either.
	if res := env.putFavouritesRaw(foldTok, putBody(1, "112")); res.code != http.StatusUnprocessableEntity {
		t.Fatalf("refused PUT: %d %s", res.code, res.body)
	}
	noEvent("refused PUT")

	// The Fold moves the landline up: version 2. The next event on every
	// stream is version 2, so the identical PUT sent none.
	v2 := env.putFavourites(foldTok, 1, "+31201234567", "+31612345678")
	if v2.Version != 2 {
		t.Fatalf("reorder: %+v", v2)
	}
	hubEvent(2)
	iosStream.expectFavouritesEvent("iPhone", 2)
	foldStream.expectFavouritesEvent("Fold (sender)", 2)
	foldStream2.expectFavouritesEvent("Fold, second stream", 2)

	// The iPhone clears the list: version 3.
	if fr := env.putFavourites(iosTok, 2); fr.Version != 3 || len(fr.Favourites) != 0 {
		t.Fatalf("clear: %+v", fr)
	}
	hubEvent(3)
	iosStream.expectFavouritesEvent("iPhone", 3)
	foldStream.expectFavouritesEvent("Fold", 3)
	checkNoNumbersLogged(t, env, "+31612345678", "+31201234567")
}

// TestFavouritesPersistence: the list survives a restart and revoking
// devices (even every device), and a state file from before favourites
// starts with an empty list at version 0.
func TestFavouritesPersistence(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	stored := env.putFavourites(ios.Credentials.APIToken, 0, "0612345678", "1233", "020 123 4567")
	want := []string{"+31612345678", "1233", "+31201234567"}

	env.restart()
	if fr := env.favourites(ios.Credentials.APIToken); fr.Version != stored.Version || !sameNumbers(numbersOf(fr), want) {
		t.Fatalf("after restart: %+v", fr)
	}

	// Revoking the only device leaves the list; a new phone sees it.
	if rec := doReq(env.devH, http.MethodDelete, contract.PathDeviceSelf, lanAddr, ios.Credentials.APIToken, nil); rec.Code != http.StatusNoContent {
		t.Fatalf("self revoke: %d", rec.Code)
	}
	env.restart()
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	if fr := env.favourites(fold.Credentials.APIToken); fr.Version != stored.Version || !sameNumbers(numbersOf(fr), want) {
		t.Fatalf("after revoking every device: %+v", fr)
	}

	// The state file holds the list and its version.
	path := filepath.Join(env.dir, "state", "state.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]json.RawMessage
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	var rec struct {
		Numbers []string `json:"numbers"`
		Version int64    `json:"version"`
	}
	if err := json.Unmarshal(doc["favourites"], &rec); err != nil || rec.Version != 1 || !sameNumbers(rec.Numbers, want) {
		t.Fatalf("state file favourites: %s (%v)", doc["favourites"], err)
	}

	// An old state file (no favourites key): empty at version 0, and the
	// first PUT at version 0 works.
	env.eng.Close()
	delete(doc, "favourites")
	old, _ := json.Marshal(doc)
	if err := os.WriteFile(path, old, 0o600); err != nil {
		t.Fatal(err)
	}
	env.start(nil)
	if fr := env.favourites(fold.Credentials.APIToken); fr.Version != 0 || len(fr.Favourites) != 0 {
		t.Fatalf("old state file: %+v", fr)
	}
	if fr := env.putFavourites(fold.Credentials.APIToken, 0, "0612345678"); fr.Version != 1 {
		t.Fatalf("first PUT on an old state file: %+v", fr)
	}
	checkNoNumbersLogged(t, env, want...)
}
