package httpapi

import (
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

// settingsVectors are the shared MergeQuietHours vectors; every patch case
// also goes through PATCH /v1/settings here.
const settingsVectors = "../../contract/testdata/settings_rules.json"

func (env *historyEnv) getSettingsRaw(token string) *httpResult {
	rec := doReq(env.devH, http.MethodGet, contract.PathSettings, lanAddr, token, nil)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

func (env *historyEnv) patchSettingsRaw(token string, body any) *httpResult {
	rec := doReq(env.devH, http.MethodPatch, contract.PathSettings, lanAddr, token, body)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

func decodeSettings(t *testing.T, res *httpResult) contract.SettingsResponse {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	var sr contract.SettingsResponse
	if err := dec.Decode(&sr); err != nil {
		t.Fatalf("decode settings: %v (%s)", err, res.body)
	}
	if fe := sr.Validate(); fe != nil {
		t.Fatalf("settings answer invalid: %v (%s)", fe, res.body)
	}
	return sr
}

// settings fetches the settings strictly decoded.
func (env *historyEnv) settings(token string) contract.SettingsResponse {
	env.t.Helper()
	res := env.getSettingsRaw(token)
	if res.code != http.StatusOK {
		env.t.Fatalf("GET /v1/settings: %d %s", res.code, res.body)
	}
	return decodeSettings(env.t, res)
}

// patchSettings sends a PATCH that must succeed and returns the answer.
func (env *historyEnv) patchSettings(token string, body string) contract.SettingsResponse {
	env.t.Helper()
	res := env.patchSettingsRaw(token, body)
	if res.code != http.StatusOK {
		env.t.Fatalf("PATCH /v1/settings %s: %d %s", body, res.code, res.body)
	}
	return decodeSettings(env.t, res)
}

func compactFixture(t *testing.T, name string) string {
	t.Helper()
	raw, err := os.ReadFile("../../api/fixtures/" + name)
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	if err := json.Compact(&out, raw); err != nil {
		t.Fatal(err)
	}
	return out.String()
}

func TestSettingsAuthAndMethods(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken

	// A new server answers the default fixture, byte for byte.
	res := env.getSettingsRaw(tok)
	if res.code != http.StatusOK || string(res.body) != compactFixture(t, "settings_response_default.json")+"\n" {
		t.Fatalf("default settings: %d %s", res.code, res.body)
	}

	// No, malformed or unknown token: 401 unauthorized, for GET and PATCH.
	for _, bad := range []string{"", "lnkd_nope", "lnkd_" + strings.Repeat("A", 43)} {
		for _, res := range []*httpResult{env.getSettingsRaw(bad), env.patchSettingsRaw(bad, `{"version":0,"quiet_hours":{"mode":"on"}}`)} {
			if res.code != http.StatusUnauthorized || errorOf(t, res).Code != contract.ErrUnauthorized {
				t.Fatalf("token %q: %d %s", bad, res.code, res.body)
			}
		}
	}
	// Source outside LAN/Tailscale: 403 forbidden.
	for _, method := range []string{http.MethodGet, http.MethodPatch} {
		rec := doReq(env.devH, method, contract.PathSettings, "203.0.113.5:1", tok, `{"version":0,"quiet_hours":{"mode":"on"}}`)
		if rec.Code != http.StatusForbidden || !strings.Contains(rec.Body.String(), string(contract.ErrForbidden)) {
			t.Fatalf("%s from a public source: %d %s", method, rec.Code, rec.Body)
		}
	}
	// Other methods: 405 with Allow.
	for _, method := range []string{http.MethodPost, http.MethodPut, http.MethodDelete} {
		rec := doReq(env.devH, method, contract.PathSettings, lanAddr, tok, nil)
		if rec.Code != http.StatusMethodNotAllowed || rec.Header().Get("Allow") != "GET, PATCH" {
			t.Fatalf("%s: %d allow %q", method, rec.Code, rec.Header().Get("Allow"))
		}
	}

	// Disabled: 403 device_disabled for both, and nothing changes.
	no, yes := false, true
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &no}); rec.Code != http.StatusOK {
		t.Fatalf("disable: %d", rec.Code)
	}
	for _, res := range []*httpResult{env.getSettingsRaw(tok), env.patchSettingsRaw(tok, `{"version":0,"quiet_hours":{"mode":"on"}}`)} {
		if res.code != http.StatusForbidden || errorOf(t, res).Code != contract.ErrDeviceDisabled {
			t.Fatalf("disabled device: %d %s", res.code, res.body)
		}
	}
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, ios.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &yes}); rec.Code != http.StatusOK {
		t.Fatalf("enable: %d", rec.Code)
	}
	if s := env.settings(tok); s.Version != 0 || s.QuietHours.Mode != contract.QuietHoursOff {
		t.Fatalf("the disabled device's PATCH changed the settings: %+v", s)
	}
}

// TestSettingsBadRequestsAndConflicts: every refusal is answered in the
// spec's order and changes nothing.
func TestSettingsBadRequestsAndConflicts(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken
	stored := env.patchSettings(tok, `{"version":0,"quiet_hours":{"mode":"scheduled","from":"22:30"}}`)
	if stored.Version != 1 || stored.QuietHours.Mode != contract.QuietHoursScheduled || stored.QuietHours.From != "22:30" ||
		stored.QuietHours.Until != "07:00" {
		t.Fatalf("first PATCH: %+v", stored)
	}

	cases := []struct {
		about string
		body  string
		code  contract.ErrorCode
		field string
	}{
		{"the read-only time zone", `{"version":1,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"on"}}`, contract.ErrBadRequest, ""},
		{"the read-only active", `{"version":1,"quiet_hours":{"mode":"on","active":true}}`, contract.ErrBadRequest, ""},
		{"the read-only changes_at", `{"version":1,"quiet_hours":{"mode":"on","changes_at":"2033-05-18T05:00:00Z"}}`, contract.ErrBadRequest, ""},
		{"an unknown top-level field", `{"version":1,"quiet_hours":{"mode":"on"},"device":"x"}`, contract.ErrBadRequest, ""},
		{"an unknown group", `{"version":1,"voicemail":{}}`, contract.ErrBadRequest, ""},
		{"an unknown field before a stale version", `{"version":0,"quiet_hours":{"mode":"on","name":"x"}}`, contract.ErrBadRequest, ""},
		{"malformed JSON", `{"version":1,"quiet_hours":{`, contract.ErrBadRequest, ""},
		{"version as a string", `{"version":"1","quiet_hours":{"mode":"on"}}`, contract.ErrBadRequest, ""},
		{"mode as a bool", `{"version":1,"quiet_hours":{"mode":true}}`, contract.ErrBadRequest, ""},
		{"quiet_hours as a string", `{"version":1,"quiet_hours":"on"}`, contract.ErrBadRequest, ""},
		{"trailing data", `{"version":1,"quiet_hours":{"mode":"on"}} {}`, contract.ErrBadRequest, ""},
		{"too large", `{"version":1,"quiet_hours":{"mode":"` + strings.Repeat("o", 9000) + `"}}`, contract.ErrPayloadTooLarge, ""},
		{"no version", `{"quiet_hours":{"mode":"on"}}`, contract.ErrInvalidField, "version"},
		{"a null version", `{"version":null,"quiet_hours":{"mode":"on"}}`, contract.ErrInvalidField, "version"},
		{"an empty body", `{}`, contract.ErrInvalidField, "version"},
		{"a stale version", `{"version":0,"quiet_hours":{"mode":"on"}}`, contract.ErrSettingsChanged, ""},
		{"a future version", `{"version":2,"quiet_hours":{"mode":"on"}}`, contract.ErrSettingsChanged, ""},
		{"the version is checked before the fields", `{"version":0,"quiet_hours":{"mode":"always"}}`, contract.ErrSettingsChanged, ""},
		{"no quiet_hours", `{"version":1}`, contract.ErrInvalidField, "quiet_hours"},
		{"a null quiet_hours", `{"version":1,"quiet_hours":null}`, contract.ErrInvalidField, "quiet_hours"},
		{"an empty quiet_hours", `{"version":1,"quiet_hours":{}}`, contract.ErrInvalidField, "quiet_hours"},
		{"a null mode only", `{"version":1,"quiet_hours":{"mode":null}}`, contract.ErrInvalidField, "quiet_hours"},
		{"an unknown mode", `{"version":1,"quiet_hours":{"mode":"always"}}`, contract.ErrInvalidField, "quiet_hours.mode"},
		{"a bad from", `{"version":1,"quiet_hours":{"from":"7:00"}}`, contract.ErrInvalidField, "quiet_hours.from"},
		{"a bad until", `{"version":1,"quiet_hours":{"until":"07:60"}}`, contract.ErrInvalidField, "quiet_hours.until"},
		{"from equal to the stored until", `{"version":1,"quiet_hours":{"from":"07:00"}}`, contract.ErrInvalidField, "quiet_hours.until"},
	}
	for _, c := range cases {
		res := env.patchSettingsRaw(tok, c.body)
		eb := errorOf(t, res)
		if res.code != c.code.HTTPStatus() || eb.Code != c.code || eb.Field != c.field {
			t.Errorf("%s: %d %s, want %s field %q", c.about, res.code, res.body, c.code, c.field)
		}
		if after := env.settings(tok); after.Version != stored.Version || after.QuietHours.Stored() != stored.QuietHours.Stored() {
			t.Fatalf("%s changed the settings: %+v", c.about, after)
		}
	}
	// The 409 body is the fixture, byte for byte; the fixture's own request
	// (version 4) is stale here.
	res := env.patchSettingsRaw(tok, compactFixture(t, "settings_patch_request.json"))
	if res.code != http.StatusConflict || strings.TrimSuffix(string(res.body), "\n") != compactFixture(t, "error_settings_changed.json") {
		t.Fatalf("409 body: %d %s", res.code, res.body)
	}
}

// TestSettingsPatchVectors sends every shared patch vector through the API:
// the stored group is set first, then the patch is the vector's 422 and
// changes nothing, or stores the vector's group, with a new version only
// when the group changed.
func TestSettingsPatchVectors(t *testing.T) {
	raw, err := os.ReadFile(settingsVectors)
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		PatchCases []struct {
			About  string               `json:"about"`
			Stored contract.QuietHours  `json:"stored"`
			Patch  json.RawMessage      `json:"patch"`
			Want   *contract.QuietHours `json:"want"`
			Error  *struct {
				Status int                `json:"status"`
				Code   contract.ErrorCode `json:"code"`
				Field  string             `json:"field"`
			} `json:"error"`
		} `json:"patch_cases"`
	}
	if err := json.Unmarshal(raw, &file); err != nil {
		t.Fatal(err)
	}
	env := newHistoryEnv(t, nil)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	tok := fold.Credentials.APIToken

	bumps, same, refused := 0, 0, 0
	for _, v := range file.PatchCases {
		cur := env.settings(tok)
		storedBody, _ := json.Marshal(map[string]any{"version": cur.Version, "quiet_hours": v.Stored})
		cur = env.patchSettings(tok, string(storedBody))
		if cur.QuietHours.Stored() != v.Stored {
			t.Fatalf("%s: could not store %+v: %+v", v.About, v.Stored, cur)
		}
		body := `{"version":` + jsonInt(cur.Version) + `,"quiet_hours":` + string(v.Patch) + `}`
		res := env.patchSettingsRaw(tok, body)
		if v.Error != nil {
			refused++
			eb := errorOf(t, res)
			if res.code != v.Error.Status || eb.Code != v.Error.Code || eb.Field != v.Error.Field {
				t.Errorf("%s: %d %s, want %d %s on %s", v.About, res.code, res.body, v.Error.Status, v.Error.Code, v.Error.Field)
			}
			if after := env.settings(tok); after.Version != cur.Version || after.QuietHours.Stored() != v.Stored {
				t.Errorf("%s: a refused PATCH changed the settings: %+v", v.About, after)
			}
			continue
		}
		if res.code != http.StatusOK {
			t.Errorf("%s: %d %s", v.About, res.code, res.body)
			continue
		}
		got := decodeSettings(t, res)
		want := cur.Version
		if *v.Want != v.Stored {
			want++
			bumps++
		} else {
			same++
		}
		if got.QuietHours.Stored() != *v.Want || got.Version != want {
			t.Errorf("%s: stored %+v version %d, want %+v version %d", v.About, got.QuietHours.Stored(), got.Version, *v.Want, want)
		}
		if after := env.settings(tok); after.Version != got.Version || after.QuietHours.Stored() != got.QuietHours.Stored() {
			t.Errorf("%s: GET %+v differs from the PATCH answer %+v", v.About, after, got)
		}
	}
	if bumps < 5 || same < 1 || refused < 10 {
		t.Errorf("%d changes, %d identical groups, %d refusals: the vectors no longer exercise the API", bumps, same, refused)
	}
}

func jsonInt(v int64) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// TestSettingsSharedVersionAndEvents: both phones see one document; every
// change reaches every device's open stream (the sender's too) as the
// settings event; an identical PATCH keeps the version and sends nothing.
// The answer and GET say whether quiet hours apply now.
func TestSettingsSharedVersionAndEvents(t *testing.T) {
	env := newHistoryEnv(t, nil) // 22:00 CET
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	iosTok, foldTok := ios.Credentials.APIToken, fold.Credentials.APIToken

	srv := httptest.NewServer(env.devH)
	defer srv.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	iosStream := openStream(t, ctx, srv, iosTok)
	foldStream := openStream(t, ctx, srv, foldTok)
	expectEvent := func(who string, s *sseStream, version int64) {
		t.Helper()
		ev, data := s.next()
		want, _ := json.Marshal(contract.SettingsEvent{Version: version})
		if ev != string(contract.EventSettings) || data != string(want) {
			t.Fatalf("%s: event %q %s, want settings %s", who, ev, data, want)
		}
	}
	foldHub, unsub := env.eng.SSE().Subscribe(fold.Device.DeviceID)
	defer unsub()
	noEvent := func(step string) {
		t.Helper()
		select {
		case ev := <-foldHub:
			t.Fatalf("%s: unexpected %s event %s", step, ev.Type, ev.Data)
		default:
		}
	}
	hubEvent := func(version int64) {
		t.Helper()
		select {
		case ev := <-foldHub:
			want, _ := json.Marshal(contract.SettingsEvent{Version: version})
			if ev.Type != contract.EventSettings || string(ev.Data) != string(want) {
				t.Fatalf("hub event %s %s, want settings version %d", ev.Type, ev.Data, version)
			}
		default:
			t.Fatalf("no hub event for version %d", version)
		}
	}

	// The iPhone schedules quiet hours from 22:00: they apply now.
	v1 := env.patchSettings(iosTok, `{"version":0,"quiet_hours":{"mode":"scheduled"}}`)
	if v1.Version != 1 || !v1.QuietHours.Active || v1.QuietHours.ChangesAt == nil ||
		!v1.QuietHours.ChangesAt.Equal(time.Date(2026, 12, 11, 6, 0, 0, 0, time.UTC)) {
		t.Fatalf("schedule: %+v", v1)
	}
	hubEvent(1)
	expectEvent("iPhone (sender)", iosStream, 1)
	expectEvent("Fold", foldStream, 1)
	if s := env.settings(foldTok); s.Version != 1 || s.QuietHours.Stored() != v1.QuietHours.Stored() || !s.QuietHours.Active ||
		!s.QuietHours.ChangesAt.Equal(*v1.QuietHours.ChangesAt) {
		t.Fatalf("Fold GET: %+v", s)
	}

	// The Fold sends the same values: no change, no event.
	if s := env.patchSettings(foldTok, `{"version":1,"quiet_hours":{"mode":"scheduled","from":"22:00","until":"07:00"}}`); s.Version != 1 {
		t.Fatalf("identical PATCH bumped the version: %+v", s)
	}
	noEvent("identical PATCH")

	// Later that night the Fold turns them off: version 2 on both streams.
	env.clock.Advance(3 * time.Hour)
	v2 := env.patchSettings(foldTok, `{"version":1,"quiet_hours":{"mode":"off"}}`)
	if v2.Version != 2 || v2.QuietHours.Active || v2.QuietHours.ChangesAt != nil || v2.QuietHours.From != "22:00" {
		t.Fatalf("turn off: %+v", v2)
	}
	hubEvent(2)
	expectEvent("iPhone", iosStream, 2)
	expectEvent("Fold (sender)", foldStream, 2)
	if b, _ := json.Marshal(contract.SettingsEvent{Version: 5}); string(b) != compactFixture(t, "settings_event.json") {
		t.Fatalf("settings event encodes as %s", b)
	}
}

// TestSettingsPersistence: the settings survive a restart and revoking
// every device, and a state file from before settings starts with the
// defaults at version 0.
func TestSettingsPersistence(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	stored := env.patchSettings(ios.Credentials.APIToken, `{"version":0,"quiet_hours":{"mode":"on","until":"06:30"}}`)

	env.restart()
	if s := env.settings(ios.Credentials.APIToken); s.Version != 1 || s.QuietHours.Stored() != stored.QuietHours.Stored() {
		t.Fatalf("after restart: %+v", s)
	}
	if rec := doReq(env.devH, http.MethodDelete, contract.PathDeviceSelf, lanAddr, ios.Credentials.APIToken, nil); rec.Code != http.StatusNoContent {
		t.Fatalf("self revoke: %d", rec.Code)
	}
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	if s := env.settings(fold.Credentials.APIToken); s.Version != 1 || s.QuietHours.Mode != contract.QuietHoursOn {
		t.Fatalf("after revoking every device: %+v", s)
	}

	// An old state file (no settings key): the defaults at version 0, and
	// the first PATCH at version 0 works.
	env.eng.Close()
	path := filepath.Join(env.dir, "state", "state.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]json.RawMessage
	if err := json.Unmarshal(raw, &doc); err != nil || doc["settings"] == nil {
		t.Fatalf("state file: %v %s", err, raw)
	}
	delete(doc, "settings")
	old, _ := json.Marshal(doc)
	if err := os.WriteFile(path, old, 0o600); err != nil {
		t.Fatal(err)
	}
	env.start(nil)
	if res := env.getSettingsRaw(fold.Credentials.APIToken); string(res.body) != compactFixture(t, "settings_response_default.json")+"\n" {
		t.Fatalf("old state file: %s", res.body)
	}
	if s := env.patchSettings(fold.Credentials.APIToken, `{"version":0,"quiet_hours":{"mode":"on"}}`); s.Version != 1 {
		t.Fatalf("first PATCH on an old state file: %+v", s)
	}
}

// TestReceptionistPatchVectors sends every receptionist vector through
// PATCH /v1/settings, and the fixture's request: the answer and GET agree
// with the vector, a refusal changes nothing.
func TestReceptionistPatchVectors(t *testing.T) {
	raw, err := os.ReadFile("../../contract/testdata/receptionist_rules.json")
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		PatchCases []struct {
			About  string                 `json:"about"`
			Stored contract.Receptionist  `json:"stored"`
			Patch  json.RawMessage        `json:"patch"`
			Want   *contract.Receptionist `json:"want"`
			Error  *struct {
				Status int                `json:"status"`
				Code   contract.ErrorCode `json:"code"`
				Field  string             `json:"field"`
			} `json:"error"`
		} `json:"patch_cases"`
	}
	if err := json.Unmarshal(raw, &file); err != nil {
		t.Fatal(err)
	}
	env := newHistoryEnv(t, nil)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	tok := fold.Credentials.APIToken

	done := 0
	for _, v := range file.PatchCases {
		if string(v.Patch) == "null" || len(v.Patch) == 0 {
			continue // a request without the group is another group's case
		}
		cur := env.settings(tok)
		storedBody, _ := json.Marshal(map[string]any{"version": cur.Version, "receptionist": v.Stored})
		cur = env.patchSettings(tok, string(storedBody))
		if cur.Receptionist.Stored() != v.Stored {
			t.Fatalf("%s: could not store %+v: %+v", v.About, v.Stored, cur)
		}
		res := env.patchSettingsRaw(tok, `{"version":`+jsonInt(cur.Version)+`,"receptionist":`+string(v.Patch)+`}`)
		done++
		if v.Error != nil {
			eb := errorOf(t, res)
			if res.code != v.Error.Status || eb.Code != v.Error.Code || eb.Field != v.Error.Field {
				t.Errorf("%s: %d %s, want %d %s on %s", v.About, res.code, res.body, v.Error.Status, v.Error.Code, v.Error.Field)
			}
			if after := env.settings(tok); after.Version != cur.Version || after.Receptionist.Stored() != v.Stored {
				t.Errorf("%s: a refused PATCH changed the settings: %+v", v.About, after)
			}
			continue
		}
		if res.code != http.StatusOK {
			t.Errorf("%s: %d %s", v.About, res.code, res.body)
			continue
		}
		got := decodeSettings(t, res)
		want := cur.Version
		if *v.Want != v.Stored {
			want++
		}
		if got.Receptionist.Stored() != *v.Want || got.Version != want {
			t.Errorf("%s: stored %+v version %d, want %+v version %d", v.About, got.Receptionist, got.Version, *v.Want, want)
		}
	}
	if done < 10 {
		t.Fatalf("only %d vectors went through the API", done)
	}

	// The fixture's request, with the version it is sent at.
	var req map[string]json.RawMessage
	_ = json.Unmarshal([]byte(compactFixture(t, "settings_patch_receptionist_request.json")), &req)
	cur := env.settings(tok)
	body := `{"version":` + jsonInt(cur.Version) + `,"receptionist":` + string(req["receptionist"]) + `}`
	got := env.patchSettings(tok, body)
	if !got.Receptionist.Enabled || got.Receptionist.AnswerAfterS != 12 {
		t.Fatalf("fixture request: %+v", got.Receptionist)
	}
}

// TestReceptionistNullFields: a null receptionist field is a wrong JSON
// type, 400 bad_request, and changes nothing: alone, and beside a real
// change that would otherwise go through on its own. So are a null
// receptionist and a field sent twice.
func TestReceptionistNullFields(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true).Credentials.APIToken
	before := env.settings(tok)
	for _, group := range []string{
		`{"spam_to_assistant":null}`,
		`{"enabled":true,"spam_to_assistant":null}`,
		`{"enabled":null}`,
		`{"answer_after_s":null,"enabled":true}`,
		`{"during_quiet_hours":null}`,
		`{"voice":null,"spam_to_assistant":false}`,
	} {
		body := `{"version":` + jsonInt(before.Version) + `,"receptionist":` + group + `}`
		res := env.patchSettingsRaw(tok, body)
		if eb := errorOf(t, res); res.code != http.StatusBadRequest || eb.Code != contract.ErrBadRequest {
			t.Errorf("%s: %d %s, want 400 bad_request", group, res.code, res.body)
		}
		if after := env.settings(tok); after.Version != before.Version || after.Receptionist != before.Receptionist {
			t.Fatalf("%s changed the settings: %+v", group, after.Receptionist)
		}
	}
	v := jsonInt(before.Version)
	for _, body := range []string{
		`{"version":` + v + `,"quiet_hours":{"mode":"on"},"receptionist":null}`,
		`{"version":` + v + `,"receptionist":{"spam_to_assistant":null,"spam_to_assistant":false}}`,
		`{"version":` + v + `,"receptionist":{"enabled":true,"Enabled":false}}`,
	} {
		res := env.patchSettingsRaw(tok, body)
		if eb := errorOf(t, res); res.code != http.StatusBadRequest || eb.Code != contract.ErrBadRequest {
			t.Errorf("%s: %d %s, want 400 bad_request", body, res.code, res.body)
		}
		if after := env.settings(tok); after.Version != before.Version || after.QuietHours.Mode != before.QuietHours.Mode {
			t.Fatalf("%s changed the settings", body)
		}
	}
}
