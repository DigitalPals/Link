package httpapi

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func freshPairing(t *testing.T) *historyEnv {
	t.Helper()
	var start time.Time
	env := newHistoryEnv(t, func(st *store.State) {
		if st.Pairing.SetupUntil.IsZero() {
			t.Fatal("no initial setup window")
		}
		start = st.Pairing.SetupUntil.Add(-contract.PairingSetupWindow)
	})
	env.clock.Advance(start.Sub(env.clock.Now()))
	return env
}

func pairingMode(t *testing.T, h http.Handler, want contract.PairingMode) {
	t.Helper()
	rec := doReq(h, "GET", contract.PathPairing, homePhone, "", nil)
	var status contract.PairingStatus
	if rec.Code != 200 || rec.Header().Get("Cache-Control") != "no-store" || json.Unmarshal(rec.Body.Bytes(), &status) != nil || status.Mode != want || len(jsonKeys(t, rec.Body.Bytes())) != 1 {
		t.Fatalf("want %s, got %d %s", want, rec.Code, rec.Body.String())
	}
}

func pairRequest(mode contract.PairingMode, pin string) contract.PairingRequest {
	return contract.PairingRequest{Mode: mode, PIN: pin, Platform: contract.PlatformIOS, DeviceName: "iPhone", AppVersion: "1.0.0"}
}

func paired(t *testing.T, h http.Handler, req any) contract.EnrollResponse {
	t.Helper()
	rec := doReq(h, "POST", contract.PathPairing, homePhone, "", req)
	var resp contract.EnrollResponse
	if rec.Code != 201 || rec.Header().Get("Cache-Control") != "no-store" || json.Unmarshal(rec.Body.Bytes(), &resp) != nil ||
		!contract.ValidAPITokenFormat(resp.Credentials.APIToken) || !contract.ValidSIPPasswordFormat(resp.Credentials.SIPPassword) ||
		!contract.ValidPushKeyFormat(resp.Credentials.PushKey) || resp.SIP.Username != contract.SIPUsername(resp.Device.DeviceID) {
		t.Fatalf("expected normal phone credentials, status %d", rec.Code)
	}
	return resp
}

func TestPairingSetupJoinChangeAndRevoke(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	pairingMode(t, h, contract.PairingSetup)
	first := pairRequest(contract.PairingSetup, "012345")
	join := compactFixture(t, "pairing_request.json")
	expectError(t, "join before setup", call(h, "POST", contract.PathPairing, homePhone, "", join), contract.ErrForbidden, "")
	addresses := []string{"https://10.42.0.66:8443", "https://100.64.0.20:8443"}
	withAddresses, err := NewDeviceHandler(env.eng, WithServerAddresses(addresses), WithPhonesNotHome([]netip.Addr{netip.MustParseAddr("10.42.1.23")}))
	if err != nil {
		t.Fatal(err)
	}
	owner := paired(t, withAddresses, first)
	if !slices.Equal(owner.Device.ServerAddresses, addresses) {
		t.Fatal("pairing lost the home and Tailscale addresses")
	}
	tok := owner.Credentials.APIToken
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingJoin)
	expectError(t, "stale setup", call(h, "POST", contract.PathPairing, homePhone, "", first), contract.ErrForbidden, "")
	other := paired(t, h, join)
	if owner.Device.DeviceID == other.Device.DeviceID {
		t.Fatal("two phones share an identity")
	}
	change := contract.PairingPINRequest{PIN: "654321"}
	expectError(t, "no token", call(h, "PUT", contract.PathPairing, homePhone, "", change), contract.ErrUnauthorized, "")
	expectError(t, "missing current PIN", call(h, "PUT", contract.PathPairing, homePhone, tok, change), contract.ErrForbidden, "")
	change.CurrentPIN = "012345"
	if got := call(h, "PUT", contract.PathPairing, homePhone, tok, change).code; got != 204 {
		t.Fatalf("change PIN: %d", got)
	}
	env.restart()
	h = phonesHandler(t, env)
	expectError(t, "old PIN", call(h, "POST", contract.PathPairing, homePhone, "", join), contract.ErrForbidden, "")
	for _, token := range []string{tok, other.Credentials.APIToken} {
		if got := call(h, "DELETE", contract.PathDeviceSelf, homePhone, token, nil).code; got != 204 {
			t.Fatalf("sign out: %d", got)
		}
	}
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingJoin)
	expectError(t, "setup after last phone removed", call(h, "POST", contract.PathPairing, homePhone, "", first), contract.ErrForbidden, "")
	paired(t, h, pairRequest(contract.PairingJoin, "654321"))
	state, err := os.ReadFile(filepath.Join(env.dir, "state", "state.json"))
	if err != nil {
		t.Fatal(err)
	}
	for _, pin := range []string{"012345", "654321"} {
		if bytes.Contains(state, []byte(`"`+pin+`"`)) || bytes.Contains(env.logs.Bytes(), []byte("="+pin)) {
			t.Fatal("PIN stored or logged in plaintext")
		}
	}
}

func TestPairingUpgradeKeepsBothPhones(t *testing.T) {
	env := newHistoryEnv(t, func(st *store.State) { st.Pairing = store.Pairing{} })
	ios := env.enroll("iPhone", contract.PlatformIOS, true)
	android := env.enroll("Android", contract.PlatformAndroid, true)
	tok := ios.Credentials.APIToken
	file := filepath.Join(env.dir, "mobile_endpoints.conf")
	before, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	env.restart()
	h := phonesHandler(t, env)
	pairingMode(t, h, contract.PairingLocked)
	expectError(t, "upgrade claim", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingSetup, "012345")), contract.ErrForbidden, "")
	req := contract.AppEnrollmentCodeRequest{DeviceName: "Phone"}
	code, apiErr := env.eng.CreateAppEnrollmentCode(ios.Device.DeviceID, req)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	// A PIN change during a ring must leave both legs alone.
	id, trunk := env.ring("+31612345678", ios.Device.DeviceID)
	if got := call(h, "PUT", contract.PathPairing, homePhone, tok, contract.PairingPINRequest{PIN: "012345"}).code; got != 204 {
		t.Fatalf("set PIN: %d", got)
	}
	for _, phone := range []contract.EnrollResponse{ios, android} {
		active := env.eng.ActiveCallsFor(phone.Device.DeviceID)
		if len(active) != 1 || active[0].CallID != id || active[0].State != contract.StateRinging {
			t.Fatal("setting the PIN interrupted ringing")
		}
	}
	env.channelGone(trunk)
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingJoin)
	expectError(t, "code creation after setting PIN", call(h, "POST", contract.PathEnrollmentCodes, homePhone, tok, req), contract.ErrForbidden, "")
	old := contract.EnrollRequest{Code: code.Code, Platform: contract.PlatformIOS, DeviceName: "Phone", AppVersion: "1"}
	expectError(t, "app invitation after setting PIN", call(h, "POST", contract.PathEnroll, homePhone, "", old), contract.ErrEnrollmentCodeInvalid, "")
	after, err := os.ReadFile(file)
	if err != nil || !bytes.Equal(before, after) {
		t.Fatalf("SIP accounts changed: %v", err)
	}
	if health := env.eng.AdminHealth(); health.EnabledDevices != 2 || health.PushReady != 2 {
		t.Fatal("lost existing phones or push registrations")
	}
	for _, phone := range []contract.EnrollResponse{ios, android} {
		rec := call(h, "GET", contract.PathDeviceSelf, tailscalePeer, phone.Credentials.APIToken, nil)
		var view contract.DeviceView
		if rec.code != 200 || json.Unmarshal(rec.body, &view) != nil || view.DeviceID != phone.Device.DeviceID || !view.PushKeySet || !view.Push.Registered {
			t.Fatal("an existing phone lost its enrollment")
		}
	}
	// Exercise answering and joining the SIP leg using each existing account.
	env.answeredCall("+31612345678", ios.Device.DeviceID)
	env.answeredCall("+31612345678", android.Device.DeviceID)
	_ = env.enroll("Recovery", contract.PlatformAndroid, false)
	pairingMode(t, h, contract.PairingJoin)
}

func TestPairingHomeOnlyAndWindow(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	for _, method := range []string{"GET", "POST", "PUT"} {
		for _, addr := range []string{tailscalePeer, subnetRouter, homeRouter, loopbackPeer, "10.42.0.66:22"} {
			expectError(t, method+addr, call(h, method, contract.PathPairing, addr, "", nil), contract.ErrHomeLANOnly, "")
		}
		expectError(t, "not configured", call(env.devH, method, contract.PathPairing, homePhone, "", nil), contract.ErrHomeLANOnly, "")
	}
	expectError(t, "unknown field", call(h, "POST", contract.PathPairing, homePhone, "", `{"code":"x"}`), contract.ErrBadRequest, "")
	expectError(t, "bad mode", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingLocked, "123456")), contract.ErrInvalidField, "mode")
	for _, pin := range []string{"", "12345", "1234567", " 12345", "1234ab", "１２３４５６"} {
		expectError(t, "invalid PIN", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingSetup, pin)), contract.ErrInvalidField, "pin")
	}
	env.clock.Advance(contract.PairingSetupWindow - time.Second)
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingSetup)
	env.clock.Advance(time.Second)
	pairingMode(t, h, contract.PairingLocked)
	expectError(t, "expired", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingSetup, "123456")), contract.ErrForbidden, "")
}

func TestPairingWrongPINBudgetSurvivesRestart(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	owner := paired(t, h, pairRequest(contract.PairingSetup, "012345"))
	for range 4 {
		expectError(t, "wrong PIN", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingJoin, "512345")), contract.ErrForbidden, "")
	}
	change := contract.PairingPINRequest{PIN: "412345", CurrentPIN: "512345"}
	expectError(t, "wrong current PIN", call(h, "PUT", contract.PathPairing, homePhone, owner.Credentials.APIToken, change), contract.ErrForbidden, "")
	env.restart()
	h = phonesHandler(t, env)
	join := pairRequest(contract.PairingJoin, "012345")
	rec := doReq(h, "POST", contract.PathPairing, "10.42.1.88:2345", "", join)
	if rec.Code != 429 || rec.Header().Get("Retry-After") != "900" {
		t.Fatalf("expected a 15 minute lockout, got %d", rec.Code)
	}
	if call(h, "GET", contract.PathDeviceSelf, homePhone, owner.Credentials.APIToken, nil).code != 200 {
		t.Fatal("lockout affected a paired phone")
	}
	env.clock.Advance(15*time.Minute + time.Second)
	paired(t, h, join)
}

func TestPairingOnlyOneFirstPhone(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	results := make(chan int, 2)
	for _, pin := range []string{"012345", "012346"} {
		go func() {
			results <- call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingSetup, pin)).code
		}()
	}
	a, b := <-results, <-results
	if a != 201 {
		a, b = b, a
	}
	if a != 201 || (b != 403 && b != 429) || env.eng.AdminHealth().EnabledDevices != 1 {
		t.Fatalf("two setup requests: %d %d", a, b)
	}
}

func TestPairingSetupSaveFailure(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	path := filepath.Join(env.dir, "state", "state.json")
	if err := os.Rename(path, path+".old"); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	req := pairRequest(contract.PairingSetup, "012345")
	expectError(t, "save failed", call(h, "POST", contract.PathPairing, homePhone, "", req), contract.ErrInternal, "")
	pairingMode(t, h, contract.PairingSetup)
	if env.eng.AdminHealth().EnabledDevices != 0 {
		t.Fatal("failed setup left a phone")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".old", path); err != nil {
		t.Fatal(err)
	}
	paired(t, h, req)
}

func TestPairingResetOnlyFromAdminSocket(t *testing.T) {
	env := freshPairing(t)
	h := phonesHandler(t, env)
	owner := paired(t, h, pairRequest(contract.PairingSetup, "012345"))
	token := owner.Credentials.APIToken
	reset := func() int {
		return call(NewAdminHandler(env.eng), "DELETE", contract.PathAdminPairing, loopbackPeer, "", nil).code
	}
	expectError(t, "reset over device listener", call(h, "DELETE", contract.PathAdminPairing, homePhone, token, nil), contract.ErrNotFound, "")
	if got := call(h, "DELETE", contract.PathPairing, homePhone, token, nil).code; got != 405 {
		t.Fatalf("device pairing DELETE: %d", got)
	}
	pairingMode(t, h, contract.PairingJoin)
	if got := reset(); got != 204 {
		t.Fatalf("admin reset: %d", got)
	}
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingLocked)
	expectError(t, "old PIN after reset", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingJoin, "012345")), contract.ErrForbidden, "")
	if got := call(h, "PUT", contract.PathPairing, homePhone, token, contract.PairingPINRequest{PIN: "765432"}).code; got != 204 {
		t.Fatalf("existing phone could not set replacement PIN: %d", got)
	}
	if got := call(h, "DELETE", contract.PathDeviceSelf, homePhone, token, nil).code; got != 204 {
		t.Fatal("could not remove last phone")
	}
	if got := reset(); got != 204 {
		t.Fatalf("reset without phones: %d", got)
	}
	env.restart()
	h = phonesHandler(t, env)
	pairingMode(t, h, contract.PairingLocked)
	expectError(t, "first setup after admin reset", call(h, "POST", contract.PathPairing, homePhone, "", pairRequest(contract.PairingSetup, "765432")), contract.ErrForbidden, "")
}
