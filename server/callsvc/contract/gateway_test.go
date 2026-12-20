package contract

import (
	"bytes"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestGatewaySwitchesRequest(t *testing.T) {
	on, off := true, false
	if fe := (GatewaySwitchesRequest{}).Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != "calls" {
		t.Fatalf("an empty switch change was accepted: %v", fe)
	}
	both := GatewaySwitches{Calls: true, SMS: true}
	for _, c := range []struct {
		req  GatewaySwitchesRequest
		from GatewaySwitches
		want GatewaySwitches
	}{
		// A missing field keeps that switch, so two phones changing different
		// switches at once never undo each other.
		{GatewaySwitchesRequest{Calls: &on}, GatewaySwitches{SMS: true}, both},
		{GatewaySwitchesRequest{SMS: &off}, both, GatewaySwitches{Calls: true}},
		{GatewaySwitchesRequest{Calls: &off, SMS: &off}, both, GatewaySwitches{}},
		{GatewaySwitchesRequest{Calls: &on}, both, both},
	} {
		if fe := c.req.Validate(); fe != nil {
			t.Errorf("valid change refused: %v", fe)
		}
		if got := c.req.Apply(c.from); got != c.want {
			t.Errorf("%+v from %+v: got %+v", c.req, c.from, got)
		}
	}
	// The request travels as JSON: an absent field stays absent.
	raw, _ := json.Marshal(GatewaySwitchesRequest{SMS: &off})
	if string(raw) != `{"sms":false}` {
		t.Fatalf("encoded %s", raw)
	}
	for _, bad := range []string{`{"calls":null}`, `{"calls":"on"}`, `{"calls":true,"extra":1}`} {
		var r GatewaySwitchesRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(bad)))
		dec.DisallowUnknownFields()
		if dec.Decode(&r) == nil && r.Validate() == nil {
			t.Errorf("%s accepted", bad)
		}
	}
}

func TestGatewayRouteOrder(t *testing.T) {
	for _, c := range []struct {
		switchOn, selected, linkReady, fresh, eligible bool
		want                                           GatewayRouteState
	}{
		{false, true, true, true, true, GatewayRouteOff},
		{false, false, false, false, false, GatewayRouteOff},
		{true, false, true, true, true, GatewayRouteUnavailable},
		{true, true, false, true, true, GatewayRouteUnavailable},
		{true, true, true, false, false, GatewayRouteOffline},
		{true, true, true, true, false, GatewayRouteNotReady},
		{true, true, true, true, true, GatewayRouteReady},
	} {
		if got := GatewayRoute(c.switchOn, c.selected, c.linkReady, c.fresh, c.eligible); got != c.want {
			t.Errorf("%+v: got %s", c, got)
		}
	}
}

func TestGatewayStatusValidate(t *testing.T) {
	expires := time.Date(2033, 5, 18, 3, 38, 20, 0, time.UTC)
	ready := &GatewayReport{GatewaySelectionMatched, GatewaySignalReady, GatewaySignalReady, GatewaySignalReady, GatewaySignalReady, 3}
	paired := GatewayStatus{
		State: GatewayPaired, Switches: GatewaySwitches{true, true}, Selected: GatewaySwitches{true, true},
		Calls: GatewayRouteReady, SMS: GatewayRouteReady, Pixel: ready,
	}
	good := map[string]GatewayStatus{
		"unavailable": {State: GatewayUnavailable, Calls: GatewayRouteOff, SMS: GatewayRouteOff},
		"empty":       {State: GatewayEmpty, Selected: GatewaySwitches{SMS: true}, Calls: GatewayRouteOff, SMS: GatewayRouteOff},
		"invited":     {State: GatewayInvited, InvitationExpiresAt: &expires, Calls: GatewayRouteOff, SMS: GatewayRouteOff},
		"claimed": {State: GatewayClaimed, InvitationExpiresAt: &expires, Claim: &GatewayClaim{Code: "3f9a0c47b2e81d65", Name: "Pixel 8"},
			Calls: GatewayRouteOff, SMS: GatewayRouteOff},
		"claimed by 0.9": {State: GatewayClaimed, InvitationExpiresAt: &expires, Claim: &GatewayClaim{Code: "3f9a0c47b2e81d65"},
			Calls: GatewayRouteOff, SMS: GatewayRouteOff},
		"paired ready": paired,
		"legacy trial": {State: GatewayLegacyTrial, Calls: GatewayRouteOff, SMS: GatewayRouteOff, Pixel: ready},
		"legacy trial with radio": {State: GatewayLegacyTrial, Calls: GatewayRouteOff, SMS: GatewayRouteOff, Pixel: ready,
			Radio: &GatewayRadio{Service: GatewayServiceOut, RAT: GatewayRATNone, AgeSeconds: 29}},
	}
	for name, s := range good {
		if fe := s.Validate(); fe != nil {
			t.Errorf("%s: %v", name, fe)
		}
	}
	bad := map[string]func(*GatewayStatus){
		"unknown state":            func(s *GatewayStatus) { s.State = "pending" },
		"expiry without invite":    func(s *GatewayStatus) { s.InvitationExpiresAt = &expires },
		"switch on while unpaired": func(s *GatewayStatus) { s.State = GatewayEmpty; s.Pixel = nil },
		"legacy trial with switch": func(s *GatewayStatus) { s.State = GatewayLegacyTrial },
		"report while empty": func(s *GatewayStatus) {
			s.State, s.Switches, s.Calls, s.SMS = GatewayEmpty, GatewaySwitches{}, GatewayRouteOff, GatewayRouteOff
		},
		"stale report":          func(s *GatewayStatus) { r := *ready; r.AgeSeconds = 30; s.Pixel = &r },
		"negative age":          func(s *GatewayStatus) { r := *ready; r.AgeSeconds = -1; s.Pixel = &r },
		"unknown signal":        func(s *GatewayStatus) { r := *ready; r.Audio = "fine"; s.Pixel = &r },
		"off with switch on":    func(s *GatewayStatus) { s.Calls = GatewayRouteOff },
		"on with switch off":    func(s *GatewayStatus) { s.Switches.SMS = false },
		"ready without report":  func(s *GatewayStatus) { s.Pixel = nil },
		"offline with report":   func(s *GatewayStatus) { s.Calls = GatewayRouteOffline },
		"ready when unselected": func(s *GatewayStatus) { s.Selected.Calls = false },
		"calls ready without audio": func(s *GatewayStatus) {
			r := *ready
			r.Audio = GatewaySignalNeedsPermission
			s.Pixel = &r
		},
		"texts ready on changed SIM": func(s *GatewayStatus) {
			r := *ready
			r.Selection = GatewaySelectionChanged
			s.Pixel, s.Calls = &r, GatewayRouteNotReady
		},
		"unknown route state": func(s *GatewayStatus) { s.SMS = "maybe" },
		"claim while paired":  func(s *GatewayStatus) { s.Claim = &GatewayClaim{Code: "3f9a0c47b2e81d65"} },
		"radio while empty": func(s *GatewayStatus) {
			s.State, s.Switches, s.Calls, s.SMS, s.Pixel = GatewayEmpty, GatewaySwitches{}, GatewayRouteOff, GatewayRouteOff, nil
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, Level: 3, RAT: GatewayRATLTE}
		},
		"radio offline": func(s *GatewayStatus) {
			s.Pixel, s.Calls, s.SMS = nil, GatewayRouteOffline, GatewayRouteOffline
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, Level: 3, RAT: GatewayRATLTE}
		},
		"stale radio": func(s *GatewayStatus) {
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, RAT: GatewayRATLTE, AgeSeconds: 30}
		},
		"five bars": func(s *GatewayStatus) {
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, Level: 5, RAT: GatewayRATLTE}
		},
		"unknown rat": func(s *GatewayStatus) { s.Radio = &GatewayRadio{Service: GatewayServiceIn, Level: 2, RAT: "5g"} },
		"3G with rsrp": func(s *GatewayStatus) {
			v := -98
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, RAT: GatewayRATUMTS, RSRP: &v}
		},
		"rsrp too low": func(s *GatewayStatus) {
			v := -157
			s.Radio = &GatewayRadio{Service: GatewayServiceIn, RAT: GatewayRATLTE, RSRP: &v}
		},
		"unknown service": func(s *GatewayStatus) { s.Radio = &GatewayRadio{Service: "roaming", RAT: GatewayRATLTE} },
	}
	for name, edit := range bad {
		s := paired
		edit(&s)
		if s.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	claimed := good["claimed"]
	for name, edit := range map[string]func(*GatewayStatus){
		"no claim":     func(s *GatewayStatus) { s.Claim = nil },
		"no deadline":  func(s *GatewayStatus) { s.InvitationExpiresAt = nil },
		"short code":   func(s *GatewayStatus) { s.Claim = &GatewayClaim{Code: "3f9a0c47"} },
		"upper code":   func(s *GatewayStatus) { s.Claim = &GatewayClaim{Code: "3F9A0C47B2E81D65"} },
		"grouped code": func(s *GatewayStatus) { s.Claim = &GatewayClaim{Code: "3f9a 0c47 b2e8 1d"} },
		"long name": func(s *GatewayStatus) {
			s.Claim = &GatewayClaim{Code: "3f9a0c47b2e81d65", Name: string(make([]rune, 41))}
		},
		"invalid utf-8":  func(s *GatewayStatus) { s.Claim = &GatewayClaim{Code: "3f9a0c47b2e81d65", Name: "\xff"} },
		"claim invited":  func(s *GatewayStatus) { s.State = GatewayInvited },
		"switch claimed": func(s *GatewayStatus) { s.Switches.Calls = true },
	} {
		s := claimed
		edit(&s)
		if s.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

// The invitation is a secret: printing or logging it shows a placeholder.
// Its JSON form is the device API's answer, so never log it as JSON.
func TestGatewayInvitationRedacted(t *testing.T) {
	secret := `{"version":1,"invite":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}`
	inv := GatewayInvitation{Invitation: secret, ExpiresAt: time.Unix(2000000300, 0).UTC()}
	var buf bytes.Buffer
	slog.New(slog.NewJSONHandler(&buf, nil)).Info("x", "invitation", inv, "pointer", &inv)
	slog.New(slog.NewTextHandler(&buf, nil)).Info("x", "invitation", inv)
	out := fmt.Sprintf("%v %+v %#v %s", inv, inv, inv, inv) + buf.String()
	if strings.Contains(out, "AAAA") {
		t.Fatalf("invitation in log text: %s", out)
	}
	raw, err := json.Marshal(inv)
	if err != nil || !strings.Contains(string(raw), "AAAA") {
		t.Fatal("the API answer lost the invitation")
	}
}

func TestGatewayConfirmation(t *testing.T) {
	if fe := (GatewayConfirmation{Code: "3f9a0c47b2e81d65"}).Validate(); fe != nil {
		t.Fatal(fe)
	}
	for _, code := range []string{"", "3f9a0c47", "3F9A0C47B2E81D65", "3f9a0c47b2e81d6g", "3f9a 0c47 b2e8 1d65", "3f9a0c47b2e81d650"} {
		if fe := (GatewayConfirmation{Code: code}).Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != "code" {
			t.Errorf("%q: %v", code, fe)
		}
	}
}

func TestGatewayErrorStatuses(t *testing.T) {
	for code, want := range map[ErrorCode]int{
		ErrGatewayUnavailable: 503, ErrGatewayLANOnly: 403, ErrGatewayPaired: 409, ErrGatewayNotPaired: 409, ErrGatewayNotClaimed: 409,
	} {
		if code.HTTPStatus() != want {
			t.Errorf("%s: %d", code, code.HTTPStatus())
		}
	}
}

// Only the home LAN may ask for an invitation. Tailscale and loopback are
// allowed device networks, but never pairing networks.
func TestGatewayHomeLAN(t *testing.T) {
	lan, err := netip.ParsePrefix(HomeLAN)
	if err != nil || lan != lan.Masked() {
		t.Fatal("home LAN is not a network")
	}
	al := func(addr string) bool { return lan.Contains(netip.MustParseAddr(addr)) }
	for addr, want := range map[string]bool{
		"10.42.0.6": true, "10.42.1.254": true, "10.42.2.1": false, "100.101.102.103": false,
		"127.0.0.1": false, "fd7a:115c:a1e0::1": false, "192.168.10.2": false,
	} {
		if al(addr) != want {
			t.Errorf("%s: want %t", addr, want)
		}
	}
	found := false
	for _, n := range AllowedClientNetworks {
		found = found || n == HomeLAN
	}
	if !found {
		t.Fatal("the home LAN is not an allowed device network")
	}
}

func TestGatewayAppVersion(t *testing.T) {
	for _, v := range []string{"0.9.4", "0.10.0", "999.999.999", "0.9.4-dev", "1.2.3-rc1", "1.2.3-abcdefgh"} {
		if !GatewayAppVersion(v) {
			t.Errorf("%q refused", v)
		}
	}
	for _, v := range []string{"", "0.9", "0.9.4.1", "v0.9.4", "0.9.4 ", " 0.9.4", "1000.0.0", "0..4", "0.9.4-",
		"0.9.4-DEV", "0.9.4-abcdefghi", "0.9.4-dev-x", "0.9.4+1", "0.9.4\n", "٠.٩.٤"} {
		if GatewayAppVersion(v) {
			t.Errorf("%q accepted", v)
		}
	}
}
