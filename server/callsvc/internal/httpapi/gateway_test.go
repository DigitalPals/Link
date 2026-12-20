package httpapi

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"sync"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// fakeGateway records what the device API asks of the Gateway slot. The
// slot's own behaviour is tested in internal/gateway.
type fakeGateway struct {
	mu         sync.Mutex
	status     contract.GatewayStatus
	invitation contract.GatewayInvitation
	code       contract.ErrorCode
	invites    int
	switches   []contract.GatewaySwitchesRequest
	removes    int
	confirms   []contract.GatewayConfirmation
	health     contract.GatewayHealth
}

func (f *fakeGateway) Health() contract.GatewayHealth {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.health
}

func (f *fakeGateway) Status() contract.GatewayStatus {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.status
}

func (f *fakeGateway) Invite() (contract.GatewayInvitation, contract.ErrorCode) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.invites++
	if f.code != "" {
		return contract.GatewayInvitation{}, f.code
	}
	return f.invitation, ""
}

func (f *fakeGateway) SetSwitches(req contract.GatewaySwitchesRequest) (contract.GatewayStatus, contract.ErrorCode) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.switches = append(f.switches, req)
	return f.status, f.code
}

func (f *fakeGateway) Remove() (contract.GatewayStatus, contract.ErrorCode) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.removes++
	return f.status, f.code
}

func (f *fakeGateway) Confirm(req contract.GatewayConfirmation) (contract.GatewayStatus, contract.ErrorCode) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.confirms = append(f.confirms, req)
	return f.status, f.code
}

func gatewayFixture[T any](t *testing.T, name string) T {
	t.Helper()
	raw, err := os.ReadFile("../../api/fixtures/" + name)
	if err != nil {
		t.Fatal(err)
	}
	var v T
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&v); err != nil {
		t.Fatal(err)
	}
	return v
}

func strictBody[T any](t *testing.T, body []byte) T {
	t.Helper()
	var v T
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&v); err != nil {
		t.Fatalf("%v (%s)", err, body)
	}
	return v
}

func sameJSON(a, b any) bool {
	x, err1 := json.Marshal(a)
	y, err2 := json.Marshal(b)
	return err1 == nil && err2 == nil && bytes.Equal(x, y)
}

func gatewayError(t *testing.T, rec interface {
	Result() *http.Response
}, body []byte, status int, code contract.ErrorCode) {
	t.Helper()
	if got := rec.Result().StatusCode; got != status {
		t.Fatalf("HTTP %d, want %d (%s)", got, status, body)
	}
	if e := errorOf(t, &httpResult{status, body}); e.Code != code {
		t.Fatalf("code %s, want %s", e.Code, code)
	}
}

func TestGatewayEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("Pixel 9", contract.PlatformAndroid, false).Credentials.APIToken
	gw := &fakeGateway{
		status:     gatewayFixture[contract.GatewayStatus](t, "gateway_status_paired.json"),
		invitation: gatewayFixture[contract.GatewayInvitation](t, "gateway_invitation_response.json"),
	}
	// 10.42.0.30 is a Tailscale subnet router that gives remote phones its
	// own LAN address (SNAT).
	router := netip.MustParseAddr("10.42.0.30")
	h, err := NewDeviceHandler(env.eng, WithGateway(gw, router, netip.MustParseAddr("10.42.0.66")))
	if err != nil {
		t.Fatal(err)
	}

	// GET answers the slot's status unchanged.
	rec := doReq(h, http.MethodGet, contract.PathGateway, lanAddr, tok, nil)
	if rec.Code != http.StatusOK || !sameJSON(strictBody[contract.GatewayStatus](t, rec.Body.Bytes()), gw.status) {
		t.Fatalf("GET: %d %s", rec.Code, rec.Body)
	}

	// Pairing (invitation and confirmation): a phone on the home LAN only.
	// Tailscale is refused directly, through a subnet router that rewrites
	// the source to its own LAN address, and from Link's own address.
	confirmation := gatewayFixture[contract.GatewayConfirmation](t, "gateway_confirmation_request.json")
	for _, addr := range []string{"100.64.10.2:1234", "[fd7a:115c:a1e0::1]:1234", "127.0.0.1:1234", "10.42.0.30:41641", "[::ffff:10.42.0.30]:41641", "10.42.0.66:1234"} {
		rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, addr, tok, nil)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrGatewayLANOnly)
		rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, addr, tok, confirmation)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrGatewayLANOnly)
	}
	if gw.invites != 0 || len(gw.confirms) != 0 {
		t.Fatal("pairing from a remote phone")
	}
	// The same phones still read the status and change switches remotely.
	if rec = doReq(h, http.MethodGet, contract.PathGateway, "10.42.0.30:41641", tok, nil); rec.Code != http.StatusOK {
		t.Fatal("status through the subnet router")
	}
	for _, addr := range []string{lanAddr, "10.42.1.200:1234"} {
		rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, addr, tok, nil)
		if rec.Code != http.StatusCreated || rec.Header().Get("Cache-Control") != "no-store" ||
			!sameJSON(strictBody[contract.GatewayInvitation](t, rec.Body.Bytes()), gw.invitation) {
			t.Fatalf("POST from %s: %d %s", addr, rec.Code, rec.Body)
		}
	}
	rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, lanAddr, tok, strings.Repeat("x", contract.MaxRequestBodyBytes+1))
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusRequestEntityTooLarge, contract.ErrPayloadTooLarge)
	if gw.invites != 2 {
		t.Fatal("invitation count")
	}

	// Switches: only the fields sent, strictly decoded.
	sent := gatewayFixture[contract.GatewaySwitchesRequest](t, "gateway_switches_request.json")
	rec = doReq(h, http.MethodPatch, contract.PathGateway, "100.64.10.2:1234", tok, sent)
	if rec.Code != http.StatusOK || len(gw.switches) != 1 || gw.switches[0].Calls == nil || !*gw.switches[0].Calls || gw.switches[0].SMS != nil {
		t.Fatalf("PATCH: %d %s", rec.Code, rec.Body)
	}
	for body, want := range map[string]contract.ErrorCode{
		`{}`:                    contract.ErrInvalidField,
		`{"calls":null}`:        contract.ErrInvalidField,
		`{"calls":true,"x":1}`:  contract.ErrBadRequest,
		`{"calls":"on"}`:        contract.ErrBadRequest,
		`{"calls":true} {}`:     contract.ErrBadRequest,
		`[{"calls":true}]`:      contract.ErrBadRequest,
		`{"enabled":{"sms":1}}`: contract.ErrBadRequest,
	} {
		rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, body)
		gatewayError(t, rec, rec.Body.Bytes(), want.HTTPStatus(), want)
		if want == contract.ErrInvalidField && errorOf(t, &httpResult{rec.Code, rec.Body.Bytes()}).Field != "calls" {
			t.Fatal("field")
		}
	}
	if len(gw.switches) != 1 {
		t.Fatal("invalid PATCH reached the slot")
	}

	// The owner's tap: the code, strictly decoded, from the home LAN.
	rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, tok, confirmation)
	if rec.Code != http.StatusOK || len(gw.confirms) != 1 || gw.confirms[0] != confirmation ||
		!sameJSON(strictBody[contract.GatewayStatus](t, rec.Body.Bytes()), gw.status) {
		t.Fatalf("confirm: %d %s", rec.Code, rec.Body)
	}
	for body, want := range map[string]contract.ErrorCode{
		`{}`:                                contract.ErrInvalidField,
		`{"code":"3F9A0C47B2E81D65"}`:       contract.ErrInvalidField,
		`{"code":"3f9a 0c47 b2e8 1d65"}`:    contract.ErrInvalidField,
		`{"code":"3f9a0c47b2e81d65","x":1}`: contract.ErrBadRequest,
		`{"code":1}`:                        contract.ErrBadRequest,
		``:                                  contract.ErrBadRequest,
	} {
		rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, tok, body)
		gatewayError(t, rec, rec.Body.Bytes(), want.HTTPStatus(), want)
	}
	if len(gw.confirms) != 1 {
		t.Fatal("invalid confirmation reached the slot")
	}

	// Removal answers the new status; an empty slot answers 200 too.
	rec = doReq(h, http.MethodDelete, contract.PathGateway, lanAddr, tok, nil)
	if rec.Code != http.StatusOK || gw.removes != 1 {
		t.Fatalf("DELETE: %d", rec.Code)
	}

	// The slot's refusals pass through with their own status.
	for _, code := range []contract.ErrorCode{contract.ErrGatewayPaired, contract.ErrGatewayNotPaired, contract.ErrGatewayUnavailable, contract.ErrGatewayNotClaimed} {
		gw.code = code
		rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, lanAddr, tok, nil)
		gatewayError(t, rec, rec.Body.Bytes(), code.HTTPStatus(), code)
		rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, tok, confirmation)
		gatewayError(t, rec, rec.Body.Bytes(), code.HTTPStatus(), code)
		rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, `{"sms":false}`)
		gatewayError(t, rec, rec.Body.Bytes(), code.HTTPStatus(), code)
		rec = doReq(h, http.MethodDelete, contract.PathGateway, lanAddr, tok, nil)
		gatewayError(t, rec, rec.Body.Bytes(), code.HTTPStatus(), code)
	}
	gw.code = ""

	// Methods.
	for _, req := range []struct{ method, path string }{
		{http.MethodPut, contract.PathGateway}, {http.MethodPost, contract.PathGateway},
		{http.MethodGet, contract.PathGatewayInvitation}, {http.MethodDelete, contract.PathGatewayInvitation},
		{http.MethodGet, contract.PathGatewayConfirmation}, {http.MethodPut, contract.PathGatewayConfirmation},
	} {
		rec = doReq(h, req.method, req.path, lanAddr, tok, nil)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusMethodNotAllowed, contract.ErrMethodNotAllowed)
	}

	// Only the owner's enrolled, enabled devices: the same token check as
	// every device route, before anything else.
	calls := func() int { return gw.invites + len(gw.switches) + gw.removes + len(gw.confirms) }
	before := calls()
	for _, token := range []string{"", "not-a-token"} {
		for _, method := range []string{http.MethodGet, http.MethodPatch, http.MethodDelete} {
			rec = doReq(h, method, contract.PathGateway, lanAddr, token, `{"calls":true}`)
			gatewayError(t, rec, rec.Body.Bytes(), http.StatusUnauthorized, contract.ErrUnauthorized)
		}
		rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, "100.64.10.2:1234", token, nil)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusUnauthorized, contract.ErrUnauthorized)
		rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, token, confirmation)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusUnauthorized, contract.ErrUnauthorized)
	}
	rec = doReq(h, http.MethodGet, contract.PathGateway, "203.0.113.5:1234", tok, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrForbidden)
	no := false
	device := env.enroll("Old phone", contract.PlatformIOS, false)
	if rec := doReq(env.admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, device.Device.DeviceID), "", "",
		contract.AdminUpdateDeviceRequest{Enabled: &no}); rec.Code != http.StatusOK {
		t.Fatalf("disable: %d", rec.Code)
	}
	rec = doReq(h, http.MethodPost, contract.PathGatewayInvitation, lanAddr, device.Credentials.APIToken, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrDeviceDisabled)
	rec = doReq(h, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, device.Credentials.APIToken, confirmation)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrDeviceDisabled)
	if calls() != before {
		t.Fatal("an unauthorized request reached the slot")
	}
}

// Without a Gateway listener the state is unavailable and every change is
// 503; the LAN rule still answers first for the invitation.
func TestGatewayEndpointsWithoutListener(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("Pixel 9", contract.PlatformAndroid, false).Credentials.APIToken
	rec := doReq(env.devH, http.MethodGet, contract.PathGateway, lanAddr, tok, nil)
	st := strictBody[contract.GatewayStatus](t, rec.Body.Bytes())
	if rec.Code != http.StatusOK || st.State != contract.GatewayUnavailable || st.Validate() != nil ||
		st.Calls != contract.GatewayRouteOff || st.SMS != contract.GatewayRouteOff || st.Selected != (contract.GatewaySwitches{}) {
		t.Fatalf("GET: %d %s", rec.Code, rec.Body)
	}
	rec = doReq(env.devH, http.MethodPost, contract.PathGatewayInvitation, "100.64.10.2:1234", tok, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusForbidden, contract.ErrGatewayLANOnly)
	rec = doReq(env.devH, http.MethodPost, contract.PathGatewayInvitation, lanAddr, tok, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusServiceUnavailable, contract.ErrGatewayUnavailable)
	rec = doReq(env.devH, http.MethodPatch, contract.PathGateway, lanAddr, tok, `{"sms":true}`)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusServiceUnavailable, contract.ErrGatewayUnavailable)
	rec = doReq(env.devH, http.MethodDelete, contract.PathGateway, lanAddr, tok, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusServiceUnavailable, contract.ErrGatewayUnavailable)
	rec = doReq(env.devH, http.MethodPost, contract.PathGatewayConfirmation, lanAddr, tok, `{"code":"3f9a0c47b2e81d65"}`)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusServiceUnavailable, contract.ErrGatewayUnavailable)
}

// GET /v1/status joins the engine's view of the server, the line and the
// phones with the Gateway's own part; without a Gateway listener that part
// is unavailable. Any enabled device may read it.
func TestStatusEndpoint(t *testing.T) {
	env := newHistoryEnv(t, nil)
	pixel := env.enroll("Pixel 9", contract.PlatformAndroid, false)
	iphone := env.enroll("iPhone Duo", contract.PlatformIOS, false)
	want := gatewayFixture[contract.StatusResponse](t, "status_response.json")
	gw := &fakeGateway{health: want.Gateway}
	h, err := NewDeviceHandler(env.eng, WithGateway(gw))
	if err != nil {
		t.Fatal(err)
	}
	rec := doReq(h, http.MethodGet, contract.PathStatus, lanAddr, pixel.Credentials.APIToken, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET: %d %s", rec.Code, rec.Body)
	}
	got := strictBody[contract.StatusResponse](t, rec.Body.Bytes())
	if fe := got.Validate(); fe != nil {
		t.Fatalf("invalid status %v: %s", fe, rec.Body)
	}
	if !sameJSON(got.Gateway, want.Gateway) || got.Server.Version == "" || got.Line.Issues == nil || got.Line.Route != contract.LineRouteGateway {
		t.Fatalf("status %s", rec.Body)
	}
	// Both enrolled at the same instant here, so in device order: find them by name.
	this := func(s contract.StatusResponse) map[string]bool {
		out := map[string]bool{}
		for _, p := range s.Phones {
			out[p.Name+"/"+string(p.Platform)] = p.ThisDevice
		}
		return out
	}
	if seen := this(got); len(seen) != 2 || !seen["Pixel 9/android"] || seen["iPhone Duo/ios"] {
		t.Fatalf("phones %+v", got.Phones)
	}
	// No ID, token or SIP account in the answer.
	for _, secret := range []string{string(pixel.Device.DeviceID), string(iphone.Device.DeviceID), pixel.Credentials.APIToken,
		pixel.Credentials.SIPPassword, pixel.SIP.Username, "device_id", "token"} {
		if strings.Contains(rec.Body.String(), secret) {
			t.Fatalf("status leaks %q: %s", secret, rec.Body)
		}
	}
	// The other phone sees itself as this device.
	rec = doReq(h, http.MethodGet, contract.PathStatus, lanAddr, iphone.Credentials.APIToken, nil)
	if seen := this(strictBody[contract.StatusResponse](t, rec.Body.Bytes())); !seen["iPhone Duo/ios"] || seen["Pixel 9/android"] {
		t.Fatalf("iphone's status %s", rec.Body)
	}
	// Auth and method as for every device route.
	if rec := doReq(h, http.MethodGet, contract.PathStatus, lanAddr, "", nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token: %d", rec.Code)
	}
	if rec := doReq(h, http.MethodPost, contract.PathStatus, lanAddr, pixel.Credentials.APIToken, nil); rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST: %d", rec.Code)
	}

	// Without a Gateway listener.
	plain, err := NewDeviceHandler(env.eng)
	if err != nil {
		t.Fatal(err)
	}
	rec = doReq(plain, http.MethodGet, contract.PathStatus, lanAddr, pixel.Credentials.APIToken, nil)
	got = strictBody[contract.StatusResponse](t, rec.Body.Bytes())
	if rec.Code != http.StatusOK || got.Validate() != nil || got.Gateway.State != contract.GatewayUnavailable ||
		got.Gateway.RadioHistory == nil || got.Gateway.Radio != nil || got.Gateway.Online {
		t.Fatalf("status without a Gateway: %d %s", rec.Code, rec.Body)
	}
}

func TestGatewayManagementEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("Pixel 9", contract.PlatformAndroid, false).Credentials.APIToken
	managed := gatewayFixture[contract.GatewayStatus](t, "gateway_status_managed.json")
	gw := &fakeGateway{status: managed}
	h, err := NewDeviceHandler(env.eng, WithGateway(gw))
	if err != nil {
		t.Fatal(err)
	}

	// GET returns the managed status unchanged.
	rec := doReq(h, http.MethodGet, contract.PathGateway, lanAddr, tok, nil)
	if rec.Code != http.StatusOK || !sameJSON(strictBody[contract.GatewayStatus](t, rec.Body.Bytes()), managed) {
		t.Fatalf("GET managed: %d %s", rec.Code, rec.Body)
	}

	// PATCH with management fixture succeeds from any allowed network (Tailscale included).
	req := gatewayFixture[contract.GatewaySwitchesRequest](t, "gateway_management_request.json")
	rec = doReq(h, http.MethodPatch, contract.PathGateway, "100.64.10.2:1234", tok, req)
	if rec.Code != http.StatusOK || len(gw.switches) != 1 || gw.switches[0].Management == nil ||
		gw.switches[0].Management.Revision != "0123456789abcdef" || gw.switches[0].Management.Silent == nil || !*gw.switches[0].Management.Silent ||
		gw.switches[0].Calls != nil || gw.switches[0].SMS != nil {
		t.Fatalf("PATCH management: %d %s", rec.Code, rec.Body)
	}

	// PATCH with reapply: true alone succeeds.
	rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, `{"management":{"revision":"0123456789abcdef","reapply":true}}`)
	if rec.Code != http.StatusOK || len(gw.switches) != 2 || gw.switches[1].Management == nil ||
		gw.switches[1].Management.Reapply == nil || !*gw.switches[1].Management.Reapply {
		t.Fatalf("PATCH reapply: %d %s", rec.Code, rec.Body)
	}

	// Stale revision from slot returns 409 settings_changed.
	gw.code = contract.ErrSettingsChanged
	rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, req)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusConflict, contract.ErrSettingsChanged)
	gw.code = ""

	// Invalid management bodies never reach the slot.
	before := len(gw.switches)
	bad400 := []string{
		`{"management":null}`,
		`{"calls":true,"management":null}`,
		`{"management":{"revision":null,"silent":true}}`,
		`{"management":{"revision":"0123456789abcdef","silent":null}}`,
		`{"management":{"revision":"0123456789abcdef","reapply":null}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"extra":1}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"Silent":false}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true},"Management":{"revision":"0123456789abcdef","silent":false}}`,
	}
	for _, body := range bad400 {
		rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, body)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusBadRequest, contract.ErrBadRequest)
	}
	bad422 := map[string]string{
		`{"management":{}}`:                                                            "management.revision",
		`{"management":{"silent":true}}`:                                               "management.revision",
		`{"management":{"revision":"0123456789ABCDEF","silent":true}}`:                 "management.revision",
		`{"management":{"revision":"0123456789abcdef"}}`:                               "management",
		`{"management":{"revision":"0123456789abcdef","reapply":false}}`:               "management.reapply",
		`{"management":{"revision":"0123456789abcdef","silent":true,"reapply":false}}`: "management.reapply",
		`{"calls":true,"management":{"revision":"0123456789abcdef","silent":true}}`:    "management",
		`{"sms":false,"management":{"revision":"0123456789abcdef","reapply":true}}`:    "management",
	}
	for body, field := range bad422 {
		rec = doReq(h, http.MethodPatch, contract.PathGateway, lanAddr, tok, body)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusUnprocessableEntity, contract.ErrInvalidField)
		if gotField := errorOf(t, &httpResult{rec.Code, rec.Body.Bytes()}).Field; gotField != field {
			t.Errorf("%s: field %q, want %q", body, gotField, field)
		}
	}
	if len(gw.switches) != before {
		t.Fatal("invalid management PATCH reached the slot")
	}
}
