package httpapi

import (
	"encoding/json"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func TestConsoleOwnerOnConfiguredLAN(t *testing.T) {
	const base = "https://192.168.30.5:8443"
	const local = "192.168.30.40:5012"
	const router = "192.168.30.254:5012"
	env := freshPairing(t)
	env.eng.Close()
	if _, _, err := store.OpenForService(filepath.Join(env.dir, "state"), true); err != nil {
		t.Fatal(err)
	}
	env.configure = func(cfg *engine.Config) {
		cfg.ConsoleEnrollmentAtHome = true
		cfg.APIBaseURL = base
	}
	env.start(nil)
	exclude := []netip.Addr{netip.MustParseAddr("192.168.30.254"), netip.MustParseAddr("192.168.30.5")}
	network := WithHomeLAN(netip.MustParsePrefix("192.168.30.0/24"))
	h, err := NewDeviceHandler(env.eng, network,
		WithPhonesNotHome(exclude), WithGateway(&fakeGateway{}, exclude...), WithServerAddresses([]string{base}))
	if err != nil {
		t.Fatal(err)
	}
	for _, peer := range []string{homePhone, "192.168.31.5:80", "8.8.8.8:80"} {
		expectError(t, peer, call(h, "GET", contract.PathHealth, peer, "", nil), contract.ErrForbidden, "")
	}
	if mode := env.eng.PairingStatus().Mode; mode != contract.PairingLocked {
		t.Fatalf("anonymous PIN claim available: %s", mode)
	}
	expectError(t, "anonymous claim", call(h, "POST", contract.PathPairing, local, "", pairRequest(contract.PairingSetup, "012345")), contract.ErrForbidden, "")
	code := func() contract.EnrollRequest {
		t.Helper()
		out, e := env.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Owner"})
		if e != nil {
			t.Fatal(e)
		}
		info, err := contract.ParseEnrollURI(out.EnrollURI)
		if err != nil || info.APIBaseURL != base || info.SPKIPin != strings.Repeat("C", 43) {
			t.Fatal("console URI did not bind the installation key and address")
		}
		return contract.EnrollRequest{Code: info.Code, DeviceName: "Owner", Platform: contract.PlatformAndroid, AppVersion: "1.0.0"}
	}
	disabled, err := NewDeviceHandler(env.eng, network)
	if err != nil {
		t.Fatal(err)
	}
	expectError(t, "no exclusions", call(disabled, "POST", contract.PathEnroll, local, "", code()), contract.ErrEnrollmentCodeInvalid, "")
	for _, peer := range []string{router, tailscalePeer} {
		req := code()
		expectError(t, peer, call(h, "POST", contract.PathEnroll, peer, "", req), contract.ErrEnrollmentCodeInvalid, "")
		expectError(t, "consumed", call(h, "POST", contract.PathEnroll, local, "", req), contract.ErrEnrollmentCodeInvalid, "")
	}
	req := code()
	resp := call(h, "POST", contract.PathEnroll, local, "", req)
	var owner contract.EnrollResponse
	if resp.code != 201 || json.Unmarshal(resp.body, &owner) != nil || owner.Credentials.APIToken == "" {
		t.Fatalf("owner enrollment: %d", resp.code)
	}
	token := owner.Credentials.APIToken
	expectError(t, "replay", call(h, "POST", contract.PathEnroll, local, "", req), contract.ErrEnrollmentCodeInvalid, "")
	for _, peer := range []string{router, "[::ffff:192.168.30.254]:80", tailscalePeer, loopbackPeer, "[fd7a:115c:a1e0::3]:80", "192.168.30.5:80", "192.168.30.0:80", "192.168.30.255:80"} {
		expectError(t, peer, call(h, "GET", contract.PathPairing, peer, "", nil), contract.ErrHomeLANOnly, "")
		expectError(t, peer, call(h, "POST", contract.PathWorkerHeartbeat, peer, "", nil), contract.ErrHomeLANOnly, "")
		expectError(t, peer, call(h, "POST", contract.PathGatewayInvitation, peer, token, nil), contract.ErrGatewayLANOnly, "")
	}
	if resp := call(h, "POST", contract.PathGatewayInvitation, local, token, nil); resp.code != 201 {
		t.Fatalf("owner invitation: %d", resp.code)
	}
	if resp := call(h, "PUT", contract.PathPairing, local, token, contract.PairingPINRequest{PIN: "012345"}); resp.code != 204 {
		t.Fatalf("owner set PIN: %d", resp.code)
	}
	if resp := call(h, "POST", contract.PathPairing, local, "", pairRequest(contract.PairingJoin, "012345")); resp.code != 201 {
		t.Fatalf("join: %d", resp.code)
	}
}
