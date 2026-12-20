package contract

import (
	"bytes"
	"encoding/json"
	"math"
	"testing"
)

func TestGatewayManagementRevision(t *testing.T) {
	for _, good := range []string{"0123456789abcdef", "0000000000000000", "ffffffffffffffff", "a1b2c3d4e5f60718"} {
		if !GatewayManagementRevision(good) {
			t.Errorf("%q refused", good)
		}
	}
	for _, bad := range []string{"", "0123456789abcde", "0123456789abcdef0", "0123456789ABCDEF", "0123456789abcdeg", "0123 4567 89ab cd", "0123456789abcde\n"} {
		if GatewayManagementRevision(bad) {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestGatewayManagementReportValidate(t *testing.T) {
	temp := 264
	valid := GatewayManagementReport{
		Revision:  "0123456789abcdef",
		Silent:    GatewayManagementApplied,
		Screen:    GatewayManagementChanged,
		Media:     GatewayManagementOff,
		Consent:   true,
		Root:      true,
		Unlocked:  true,
		Spam:      false,
		Standby:   false,
		Display:   GatewayDisplayOff,
		ScreenOnS: 90,
		Wakes:     3,
		Power:     GatewayPowerOK,
		TempDeciC: &temp,
	}
	if fe := valid.Validate(); fe != nil {
		t.Fatalf("valid report refused: %v", fe)
	}
	// Every enum value, boundary counter and optional temperature.
	for _, st := range AllGatewayManagementStates {
		r := valid
		r.Silent, r.Screen, r.Media = st, st, st
		if fe := r.Validate(); fe != nil {
			t.Errorf("state %q refused: %v", st, fe)
		}
	}
	for _, d := range AllGatewayDisplayStates {
		r := valid
		r.Display = d
		if fe := r.Validate(); fe != nil {
			t.Errorf("display %q refused: %v", d, fe)
		}
	}
	for _, p := range AllGatewayPowerStates {
		r := valid
		r.Power = p
		if fe := r.Validate(); fe != nil {
			t.Errorf("power %q refused: %v", p, fe)
		}
	}
	noTemp := valid
	noTemp.TempDeciC = nil
	noTemp.ScreenOnS, noTemp.Wakes = 0, 0
	if fe := noTemp.Validate(); fe != nil {
		t.Fatalf("nil temp and zero counters refused: %v", fe)
	}
	minTemp, maxTemp := GatewayManagementTempMin, GatewayManagementTempMax
	edges := valid
	edges.ScreenOnS, edges.Wakes, edges.TempDeciC = math.MaxInt32, math.MaxInt32, &minTemp
	if fe := edges.Validate(); fe != nil {
		t.Fatalf("edge bounds refused: %v", fe)
	}
	edges.TempDeciC = &maxTemp
	if fe := edges.Validate(); fe != nil {
		t.Fatalf("max temp refused: %v", fe)
	}

	lowTemp, highTemp := GatewayManagementTempMin-1, GatewayManagementTempMax+1
	for name, edit := range map[string]func(*GatewayManagementReport){
		"bad revision":    func(r *GatewayManagementReport) { r.Revision = "bad" },
		"upper revision":  func(r *GatewayManagementReport) { r.Revision = "0123456789ABCDEF" },
		"unknown silent":  func(r *GatewayManagementReport) { r.Silent = "on" },
		"unknown screen":  func(r *GatewayManagementReport) { r.Screen = "unknown" },
		"unknown media":   func(r *GatewayManagementReport) { r.Media = "" },
		"unknown display": func(r *GatewayManagementReport) { r.Display = "sleep" },
		"negative screen": func(r *GatewayManagementReport) { r.ScreenOnS = -1 },
		"overflow screen": func(r *GatewayManagementReport) { r.ScreenOnS = GatewayManagementCounterMax + 1 },
		"negative wakes":  func(r *GatewayManagementReport) { r.Wakes = -1 },
		"overflow wakes":  func(r *GatewayManagementReport) { r.Wakes = GatewayManagementCounterMax + 1 },
		"unknown power":   func(r *GatewayManagementReport) { r.Power = "charging" },
		"temp too low":    func(r *GatewayManagementReport) { r.TempDeciC = &lowTemp },
		"temp too high":   func(r *GatewayManagementReport) { r.TempDeciC = &highTemp },
	} {
		r := valid
		edit(&r)
		if r.Validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

func TestGatewayStatusManagementValidate(t *testing.T) {
	ready := &GatewayReport{GatewaySelectionMatched, GatewaySignalReady, GatewaySignalReady, GatewaySignalReady, GatewaySignalReady, 4}
	temp := 264
	report := &GatewayManagementReport{
		Revision: "fedcba9876543210", Silent: GatewayManagementApplied, Screen: GatewayManagementPending,
		Media: GatewayManagementOff, Consent: true, Root: true, Unlocked: true,
		Display: GatewayDisplayOff, ScreenOnS: 90, Wakes: 3, Power: GatewayPowerOK, TempDeciC: &temp,
	}
	paired := GatewayStatus{
		State: GatewayPaired, Switches: GatewaySwitches{Calls: true, SMS: true},
		Selected: GatewaySwitches{Calls: true, SMS: true},
		Calls:    GatewayRouteReady, SMS: GatewayRouteReady, Pixel: ready,
		Management: &GatewayManagement{Revision: "0123456789abcdef", Silent: true, Screen: true, Media: false, Report: report},
	}
	// Report revision may differ from desired revision while the Pixel catches up.
	if fe := paired.Validate(); fe != nil {
		t.Fatalf("paired with management report refused: %v", fe)
	}
	// Paired offline: management without report is valid.
	offline := paired
	offline.Pixel, offline.Calls, offline.SMS = nil, GatewayRouteOffline, GatewayRouteOffline
	m := *paired.Management
	m.Report = nil
	offline.Management = &m
	if fe := offline.Validate(); fe != nil {
		t.Fatalf("offline with management without report refused: %v", fe)
	}

	for name, edit := range map[string]func(*GatewayStatus){
		"report while offline": func(s *GatewayStatus) {
			s.Pixel, s.Calls, s.SMS = nil, GatewayRouteOffline, GatewayRouteOffline
		},
		"management while legacy": func(s *GatewayStatus) {
			s.State, s.Switches, s.Calls, s.SMS = GatewayLegacyTrial, GatewaySwitches{}, GatewayRouteOff, GatewayRouteOff
		},
		"management while empty": func(s *GatewayStatus) {
			s.State, s.Switches, s.Calls, s.SMS, s.Pixel = GatewayEmpty, GatewaySwitches{}, GatewayRouteOff, GatewayRouteOff, nil
			cp := *s.Management
			cp.Report = nil
			s.Management = &cp
		},
		"management while unavailable": func(s *GatewayStatus) {
			s.State, s.Switches, s.Calls, s.SMS, s.Pixel = GatewayUnavailable, GatewaySwitches{}, GatewayRouteOff, GatewayRouteOff, nil
			cp := *s.Management
			cp.Report = nil
			s.Management = &cp
		},
		"invalid revision": func(s *GatewayStatus) {
			cp := *s.Management
			cp.Revision = "short"
			s.Management = &cp
		},
		"invalid report": func(s *GatewayStatus) {
			cp := *s.Management
			rep := *cp.Report
			rep.Power = "bad"
			cp.Report = &rep
			s.Management = &cp
		},
	} {
		s := paired
		edit(&s)
		if fe := s.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != GatewayManagementField {
			t.Errorf("%s: got %v, want invalid_field management", name, fe)
		}
	}
}

func TestGatewayManagementPatchDecodeAndValidate(t *testing.T) {
	good := []string{
		`{"management":{"revision":"0123456789abcdef","silent":true}}`,
		`{"management":{"revision":"0123456789abcdef","screen":false}}`,
		`{"management":{"revision":"0123456789abcdef","media":true}}`,
		`{"management":{"revision":"0123456789abcdef","reapply":true}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"screen":false,"media":true,"reapply":true}}`,
	}
	for _, raw := range good {
		var req GatewaySwitchesRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(raw)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil {
			t.Fatalf("%s: decode %v", raw, err)
		}
		if fe := req.Validate(); fe != nil {
			t.Fatalf("%s: validate %v", raw, fe)
		}
	}

	// Strict JSON decode refusals (400 bad_request).
	badJSON := []string{
		`{"management":null}`,
		`{"calls":true,"management":null}`,
		`{"calls":null,"management":{"revision":"0123456789abcdef","silent":true}}`,
		`{"sms":null,"management":{"revision":"0123456789abcdef","silent":true}}`,
		`{"management":true}`,
		`{"management":[]}`,
		`{"management":{"revision":null,"silent":true}}`,
		`{"management":{"revision":"0123456789abcdef","silent":null}}`,
		`{"management":{"revision":"0123456789abcdef","screen":null}}`,
		`{"management":{"revision":"0123456789abcdef","media":null}}`,
		`{"management":{"revision":"0123456789abcdef","reapply":null}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"extra":1}}`,
		`{"management":{"revision":"0123456789abcdef","silent":"true"}}`,
		`{"management":{"revision":123,"silent":true}}`,
		`{"management":{"revision":"0123456789abcdef","reapply":1}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"Silent":false}}`,
		`{"management":{"revision":"0123456789abcdef","silent":true},"Management":{"revision":"0123456789abcdef","silent":false}}`,
		`{"calls":true,"Calls":false}`,
	}
	for _, raw := range badJSON {
		var req GatewaySwitchesRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(raw)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err == nil {
			t.Errorf("%s: decoded without error: %+v", raw, req)
		}
	}

	// Validation refusals (422 invalid_field) with exact field names.
	badFields := map[string]string{
		`{}`:                             `"calls"`,
		`{"calls":null}`:                 `"calls"`,
		`{"management":{}}`:              `"management.revision"`,
		`{"management":{"silent":true}}`: `"management.revision"`,
		`{"management":{"revision":"0123456789ABCDEF","silent":true}}`:                         `"management.revision"`,
		`{"management":{"revision":"0123","silent":true}}`:                                     `"management.revision"`,
		`{"management":{"revision":"0123456789abcdef"}}`:                                       `"management"`,
		`{"management":{"revision":"0123456789abcdef","reapply":false}}`:                       `"management.reapply"`,
		`{"management":{"revision":"0123456789abcdef","silent":true,"reapply":false}}`:         `"management.reapply"`,
		`{"calls":true,"management":{"revision":"0123456789abcdef","silent":true}}`:            `"management"`,
		`{"sms":false,"management":{"revision":"0123456789abcdef","reapply":true}}`:            `"management"`,
		`{"calls":true,"sms":false,"management":{"revision":"0123456789abcdef","media":true}}`: `"management"`,
	}
	for raw, wantQuoted := range badFields {
		var req GatewaySwitchesRequest
		dec := json.NewDecoder(bytes.NewReader([]byte(raw)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil {
			t.Fatalf("%s: unexpected decode error: %v", raw, err)
		}
		wantField := wantQuoted[1 : len(wantQuoted)-1]
		if fe := req.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != wantField {
			t.Errorf("%s: got %v, want invalid_field %q", raw, fe, wantField)
		}
	}
}

func TestGatewayManagementFixtures(t *testing.T) {
	var managed GatewayStatus
	if err := json.Unmarshal(readFixture(t, "gateway_status_managed.json"), &managed); err != nil {
		t.Fatal(err)
	}
	if managed.Management == nil || managed.Management.Revision != "0123456789abcdef" ||
		!managed.Management.Silent || !managed.Management.Screen || managed.Management.Media {
		t.Fatalf("unexpected management: %+v", managed.Management)
	}
	rep := managed.Management.Report
	if rep == nil || rep.Revision != "0123456789abcdef" || rep.Silent != GatewayManagementApplied ||
		rep.Screen != GatewayManagementChanged || rep.Media != GatewayManagementOff ||
		!rep.Consent || !rep.Root || !rep.Unlocked || rep.Spam || rep.Standby ||
		rep.Display != GatewayDisplayOff || rep.ScreenOnS != 90 || rep.Wakes != 3 ||
		rep.Power != GatewayPowerOK || rep.TempDeciC == nil || *rep.TempDeciC != 264 {
		t.Fatalf("unexpected report: %+v", rep)
	}
	// Existing paired fixture remains without management.
	var paired GatewayStatus
	if err := json.Unmarshal(readFixture(t, "gateway_status_paired.json"), &paired); err != nil {
		t.Fatal(err)
	}
	if paired.Management != nil {
		t.Fatalf("gateway_status_paired.json gained management: %+v", paired.Management)
	}
	// Management request fixture matches the exact expected payload.
	var req GatewaySwitchesRequest
	if err := json.Unmarshal(readFixture(t, "gateway_management_request.json"), &req); err != nil {
		t.Fatal(err)
	}
	encoded, err := json.Marshal(req)
	if err != nil || string(encoded) != `{"management":{"revision":"0123456789abcdef","silent":true}}` {
		t.Fatalf("request encoded as %s (%v)", encoded, err)
	}
}
