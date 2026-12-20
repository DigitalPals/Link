package httpapi

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/netip"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Addresses for the home-only checks: a phone at home, a Tailscale subnet
// router on the not-home list (as on the container), the home router, a
// phone over Tailscale and loopback.
const (
	homePhone     = "10.42.0.55:1234"
	subnetRouter  = "10.42.1.23:1234"
	homeRouter    = "10.42.0.1:1234"
	tailscalePeer = "100.64.1.2:1234"
	loopbackPeer  = "127.0.0.1:1234"
)

// phonesHandler is the device API with the not-home list configured as on
// the container: the fixed addresses and one subnet router.
func phonesHandler(t *testing.T, env *historyEnv) http.Handler {
	t.Helper()
	h, err := NewDeviceHandler(env.eng, WithPhonesNotHome([]netip.Addr{
		netip.MustParseAddr("10.42.0.1"), netip.MustParseAddr("10.42.0.25"), netip.MustParseAddr("10.42.0.66"),
		netip.MustParseAddr("10.42.1.23"),
	}))
	if err != nil {
		t.Fatal(err)
	}
	return h
}

func call(h http.Handler, method, path, addr, token string, body any) *httpResult {
	rec := doReq(h, method, path, addr, token, body)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

func expectError(t *testing.T, step string, res *httpResult, code contract.ErrorCode, field string) {
	t.Helper()
	eb := errorOf(t, res)
	if res.code != code.HTTPStatus() || eb.Code != code || eb.Field != field {
		t.Fatalf("%s: %d %s, want %s on %q", step, res.code, res.body, code, field)
	}
}

func jsonKeys(t *testing.T, raw []byte) []string {
	t.Helper()
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

// TestPhonesEndpoints: GET /v1/devices, PATCH /v1/devices/{id} and POST
// /v1/devices/{id}/revoke through the device API: the routing (self
// first), the fixtures, no lock-out (device_self, a repeated removal is
// 204), and the auth of every device route.
func TestPhonesEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	h := phonesHandler(t, env)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	env.clock.Advance(time.Second)
	iphone := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok, other := fold.Credentials.APIToken, iphone.Credentials.APIToken
	foldID, iphoneID := fold.Device.DeviceID, iphone.Device.DeviceID

	if res := call(h, http.MethodGet, contract.PathDevices, lanAddr, other, nil); res.code != http.StatusOK {
		t.Fatalf("the iPhone's list: %d %s", res.code, res.body)
	}

	// The list, from any allowed network: the fixture's fields, never a
	// SIP username, token or key.
	res := call(h, http.MethodGet, contract.PathDevices, tailscalePeer, tok, nil)
	var list contract.DevicesResponse
	if res.code != http.StatusOK || json.Unmarshal(res.body, &list) != nil || list.Validate() != nil || len(list.Devices) != 2 ||
		list.Devices[0].DeviceID != foldID || !list.Devices[0].ThisDevice || list.Devices[1].Name != "iPhone Duo" {
		t.Fatalf("list: %d %s", res.code, res.body)
	}
	var raw struct {
		Devices []json.RawMessage `json:"devices"`
	}
	_ = json.Unmarshal(res.body, &raw)
	var fixture struct {
		Devices []json.RawMessage `json:"devices"`
	}
	_ = json.Unmarshal([]byte(compactFixture(t, "devices_response.json")), &fixture)
	if got, want := strings.Join(jsonKeys(t, raw.Devices[0]), ","), strings.Join(jsonKeys(t, fixture.Devices[0]), ","); got != want {
		t.Fatalf("phone fields %s, fixture %s", got, want)
	}
	if bytes.Contains(res.body, []byte("sip")) || bytes.Contains(res.body, []byte("token")) || bytes.Contains(res.body, []byte("key")) {
		t.Fatalf("list leaks: %s", res.body)
	}

	// Routing: self and its paths first; "self" is never a device ID.
	if res := call(h, http.MethodGet, contract.PathDeviceSelf, lanAddr, tok, nil); res.code != http.StatusOK ||
		!bytes.Contains(res.body, []byte(`"sip_username"`)) {
		t.Fatalf("GET self: %d %s", res.code, res.body)
	}
	expectError(t, "revoke self path", call(h, http.MethodPost, "/v1/devices/self/revoke", lanAddr, tok, nil), contract.ErrNotFound, "")
	expectError(t, "PATCH self", call(h, http.MethodPatch, contract.PathDeviceSelf, lanAddr, tok, `{"enabled":false}`), contract.ErrMethodNotAllowed, "")
	expectError(t, "not an id", call(h, http.MethodPatch, "/v1/devices/fold", lanAddr, tok, `{"enabled":false}`), contract.ErrNotFound, "")
	expectError(t, "an unknown id", call(h, http.MethodPatch, "/v1/devices/"+string(contract.NewDeviceID()), lanAddr, tok, `{"enabled":false}`), contract.ErrNotFound, "")
	expectError(t, "an unknown action", call(h, http.MethodPost, "/v1/devices/"+string(iphoneID)+"/disable", lanAddr, tok, nil), contract.ErrNotFound, "")
	expectError(t, "a trailing slash", call(h, http.MethodPatch, "/v1/devices/"+string(iphoneID)+"/", lanAddr, tok, `{}`), contract.ErrNotFound, "")
	expectError(t, "POST the list", call(h, http.MethodPost, contract.PathDevices, lanAddr, tok, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "GET a phone", call(h, http.MethodGet, "/v1/devices/"+string(iphoneID), lanAddr, tok, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "GET revoke", call(h, http.MethodGet, "/v1/devices/"+string(iphoneID)+"/revoke", lanAddr, tok, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "no token", call(h, http.MethodPatch, "/v1/devices/"+string(iphoneID), lanAddr, "", `{"enabled":false}`), contract.ErrUnauthorized, "")
	expectError(t, "a public address", call(h, http.MethodGet, contract.PathDevices, "203.0.113.5:1", tok, nil), contract.ErrForbidden, "")

	// Bad requests.
	patch := "/v1/devices/" + string(iphoneID)
	expectError(t, "an empty request", call(h, http.MethodPatch, patch, lanAddr, tok, `{}`), contract.ErrInvalidField, "enabled")
	expectError(t, "a bad name", call(h, http.MethodPatch, patch, lanAddr, tok, `{"name":""}`), contract.ErrInvalidField, "name")
	expectError(t, "an unknown field", call(h, http.MethodPatch, patch, lanAddr, tok, `{"enabled":false,"push":true}`), contract.ErrBadRequest, "")
	expectError(t, "a wrong type", call(h, http.MethodPatch, patch, lanAddr, tok, `{"enabled":"no"}`), contract.ErrBadRequest, "")

	// No lock-out: the Fold can't disable or remove itself.
	res = call(h, http.MethodPatch, "/v1/devices/"+string(foldID), lanAddr, tok, compactFixture(t, "device_update_request.json"))
	if res.code != http.StatusConflict || strings.TrimSpace(string(res.body)) != compactFixture(t, "error_device_self.json") {
		t.Fatalf("disable itself: %d %s", res.code, res.body)
	}
	expectError(t, "remove itself", call(h, http.MethodPost, "/v1/devices/"+string(foldID)+"/revoke", lanAddr, tok, nil), contract.ErrDeviceSelf, "")

	// Disable the iPhone with the fixture's request, away from home: the
	// answer has the fixture's fields; the iPhone is refused from now on.
	res = call(h, http.MethodPatch, patch, tailscalePeer, tok, compactFixture(t, "device_update_request.json"))
	var view contract.PhoneView
	if res.code != http.StatusOK || json.Unmarshal(res.body, &view) != nil || view.Enabled || view.PushReady || view.ThisDevice ||
		view.DeviceID != iphoneID {
		t.Fatalf("disable: %d %s", res.code, res.body)
	}
	if got, want := strings.Join(jsonKeys(t, res.body), ","), strings.Join(jsonKeys(t, []byte(compactFixture(t, "device_update_response.json"))), ","); got != want {
		t.Fatalf("answer fields %s, fixture %s", got, want)
	}
	expectError(t, "the disabled iPhone", call(h, http.MethodGet, contract.PathDevices, lanAddr, other, nil), contract.ErrDeviceDisabled, "")
	expectError(t, "the disabled iPhone acts", call(h, http.MethodPost, "/v1/devices/"+string(foldID)+"/revoke", lanAddr, other, nil), contract.ErrDeviceDisabled, "")
	res = call(h, http.MethodPatch, patch, lanAddr, tok, `{"enabled":true,"name":"iPhone"}`)
	if res.code != http.StatusOK || json.Unmarshal(res.body, &view) != nil || !view.Enabled || view.Name != "iPhone" {
		t.Fatalf("enable: %d %s", res.code, res.body)
	}
	if res := call(h, http.MethodGet, contract.PathDevices, lanAddr, other, nil); res.code != http.StatusOK {
		t.Fatalf("the enabled iPhone: %d %s", res.code, res.body)
	}

	// Remove it: 204, its token stops working; again: 204, never 401.
	for i := range 2 {
		res = call(h, http.MethodPost, patch+"/revoke", lanAddr, tok, nil)
		if res.code != http.StatusNoContent || len(res.body) != 0 {
			t.Fatalf("remove %d: %d %s", i, res.code, res.body)
		}
	}
	expectError(t, "the removed iPhone", call(h, http.MethodGet, contract.PathDevices, lanAddr, other, nil), contract.ErrUnauthorized, "")
	expectError(t, "a removed phone's PATCH", call(h, http.MethodPatch, patch, lanAddr, tok, `{"name":"x"}`), contract.ErrNotFound, "")
	if res := call(h, http.MethodGet, contract.PathDevices, lanAddr, tok, nil); res.code != http.StatusOK || json.Unmarshal(res.body, &list) != nil ||
		len(list.Devices) != 1 {
		t.Fatalf("after removal: %d %s", res.code, res.body)
	}
}

// TestAppEnrollmentCodesHomeOnly: POST /v1/enrollment-codes needs a phone
// on the home LAN by the device API's own not-home list, fails closed
// while that list isn't configured, and a code made in an app needs the
// home LAN again when it is used. The admin's codes are unchanged.
func TestAppEnrollmentCodesHomeOnly(t *testing.T) {
	env := newHistoryEnv(t, nil)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	tok := fold.Credentials.APIToken
	body := compactFixture(t, "enrollment_code_request.json")

	// Not configured: refused from everywhere, the home LAN included.
	for _, addr := range []string{homePhone, tailscalePeer} {
		res := call(env.devH, http.MethodPost, contract.PathEnrollmentCodes, addr, tok, body)
		if res.code != http.StatusForbidden || strings.TrimSpace(string(res.body)) != compactFixture(t, "error_home_lan_only.json") {
			t.Fatalf("unconfigured from %s: %d %s", addr, res.code, res.body)
		}
	}

	// An empty or nil list is not configured either: it never opens the
	// home LAN (fails closed).
	for _, list := range [][]netip.Addr{nil, {}} {
		empty, err := NewDeviceHandler(env.eng, WithPhonesNotHome(list))
		if err != nil {
			t.Fatal(err)
		}
		expectError(t, "an empty list", call(empty, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, body), contract.ErrHomeLANOnly, "")
	}

	h := phonesHandler(t, env)
	for _, addr := range []string{tailscalePeer, subnetRouter, homeRouter, "10.42.0.25:1", "10.42.0.66:1", loopbackPeer, "[::ffff:10.42.1.23]:1"} {
		expectError(t, "from "+addr, call(h, http.MethodPost, contract.PathEnrollmentCodes, addr, tok, body), contract.ErrHomeLANOnly, "")
	}
	expectError(t, "a ttl", call(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, `{"device_name":"x","ttl_s":60}`), contract.ErrBadRequest, "")
	expectError(t, "no name", call(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, `{"device_name":""}`), contract.ErrInvalidField, "device_name")
	expectError(t, "GET", call(h, http.MethodGet, contract.PathEnrollmentCodes, homePhone, tok, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "no token", call(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, "", body), contract.ErrUnauthorized, "")

	makeCode := func() contract.CreateEnrollmentCodeResponse {
		t.Helper()
		rec := doReq(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, body)
		res := &httpResult{code: rec.Code, body: rec.Body.Bytes()}
		var code contract.CreateEnrollmentCodeResponse
		if res.code != http.StatusCreated || json.Unmarshal(res.body, &code) != nil || rec.Header().Get("Cache-Control") != "no-store" ||
			!code.ExpiresAt.Equal(env.clock.Now().Truncate(time.Second).Add(10*time.Minute)) {
			t.Fatalf("make a code: %d %s", res.code, res.body)
		}
		if got, want := strings.Join(jsonKeys(t, res.body), ","), strings.Join(jsonKeys(t, []byte(compactFixture(t, "enrollment_code_response.json"))), ","); got != want {
			t.Fatalf("code fields %s, fixture %s", got, want)
		}
		return code
	}
	enroll := func(handler http.Handler, addr, code string) *httpResult {
		return call(handler, http.MethodPost, contract.PathEnroll, addr, "", contract.EnrollRequest{
			Code: code, Platform: contract.PlatformIOS, DeviceName: "Work iPhone", AppVersion: "0.1.0"})
	}

	// Used away from home (Tailscale, or through the subnet router): used
	// up and refused like any unusable code.
	for _, addr := range []string{tailscalePeer, subnetRouter} {
		code := makeCode()
		expectError(t, "enroll from "+addr, enroll(h, addr, code.Code), contract.ErrEnrollmentCodeInvalid, "")
		expectError(t, "then at home", enroll(h, homePhone, code.Code), contract.ErrEnrollmentCodeInvalid, "")
	}
	// A handler without the list (fails closed) refuses it at home too.
	code := makeCode()
	expectError(t, "unconfigured enroll", enroll(env.devH, homePhone, code.Code), contract.ErrEnrollmentCodeInvalid, "")

	// One open code; at home the newest works.
	first, second := makeCode(), makeCode()
	expectError(t, "the replaced code", enroll(h, homePhone, first.Code), contract.ErrEnrollmentCodeInvalid, "")
	if res := enroll(h, homePhone, second.Code); res.code != http.StatusCreated {
		t.Fatalf("enroll at home: %d %s", res.code, res.body)
	}

	// Five codes an hour per phone (five made above): then 429
	// rate_limited with Retry-After.
	expectError(t, "the sixth code", call(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, body), contract.ErrRateLimited, "")
	env.clock.Advance(time.Hour)
	for i := 0; i < 5; i++ {
		_ = makeCode()
	}
	rec := doReq(h, http.MethodPost, contract.PathEnrollmentCodes, homePhone, tok, body)
	if eb := errorOf(t, &httpResult{code: rec.Code, body: rec.Body.Bytes()}); rec.Code != http.StatusTooManyRequests ||
		eb.Code != contract.ErrRateLimited || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("the sixth code in an hour: %d %s", rec.Code, rec.Body.Bytes())
	}
	env.clock.Advance(time.Hour)

	// The admin's codes are unchanged: from anywhere, with or without the
	// list.
	admin, apiErr := env.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Admin phone"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if res := enroll(env.devH, tailscalePeer, admin.Code); res.code != http.StatusCreated {
		t.Fatalf("admin code over Tailscale: %d %s", res.code, res.body)
	}
}
