package engine

import (
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func batteryPatch(version int64, enabled *bool, limit *int) contract.PatchSettingsRequest {
	return contract.PatchSettingsRequest{Version: &version, BatteryCare: &contract.BatteryCarePatch{Enabled: enabled, LimitPercent: limit}}
}

// TestPatchBatteryCare walks the battery_care group through PATCH
// /v1/settings: the rules of quiet_hours (refusals change nothing, a change
// bumps the version, reaches every stream and notifies the other phones, a
// request that changes nothing sends nothing), its own notices, a PATCH of
// both groups, and the charge limit handed to the Gateway.
func TestPatchBatteryCare(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	dir := t.TempDir()
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	streams := subscribeAll(t, env.eng, iosAlert, iosOld, android)
	e := env.eng

	var told []contract.BatteryCare
	e.OnBatteryCare(func(b contract.BatteryCare) { told = append(told, b) })
	if len(told) != 1 || told[0] != contract.DefaultBatteryCare() || e.Settings().BatteryCare != contract.DefaultBatteryCare() {
		t.Fatalf("a new server: told %+v, settings %+v", told, e.Settings())
	}
	notices := func(step string, want ...contract.ServerChange) {
		t.Helper()
		e.PushWait()
		var got []contract.ServerChange
		for _, p := range env.serverPushes()[iosAlert] {
			got = append(got, p.msg.ServerChange)
		}
		// Pushes go out concurrently: compare them in any order.
		if !slices.Equal(sorted(changeNames(got)), sorted(changeNames(want))) {
			t.Fatalf("%s: the iPhone was told %v, want %v", step, got, want)
		}
		if n := len(env.serverPushes()[android]); n != 0 {
			t.Fatalf("%s: the phone that made the changes was told %d times", step, n)
		}
	}

	for _, c := range []struct {
		about string
		req   contract.PatchSettingsRequest
		field string
	}{
		{"an empty battery_care", batteryPatch(0, nil, nil), "battery_care"},
		{"a limit below 60", batteryPatch(0, nil, ptr(55)), "battery_care.limit_percent"},
		{"a limit above 95", batteryPatch(0, nil, ptr(100)), "battery_care.limit_percent"},
		{"a limit off the steps", batteryPatch(0, ptr(true), ptr(63)), "battery_care.limit_percent"},
		{"a good quiet_hours with a bad limit", contract.PatchSettingsRequest{Version: ptr(int64(0)),
			QuietHours: &contract.QuietHoursPatch{Mode: ptr("on")}, BatteryCare: &contract.BatteryCarePatch{LimitPercent: ptr(0)}},
			"battery_care.limit_percent"},
		{"a bad quiet_hours with a good limit", contract.PatchSettingsRequest{Version: ptr(int64(0)),
			QuietHours: &contract.QuietHoursPatch{Mode: ptr("sometimes")}, BatteryCare: &contract.BatteryCarePatch{LimitPercent: ptr(85)}},
			"quiet_hours.mode"},
	} {
		_, apiErr := e.PatchSettings(android, c.req)
		if apiErr == nil || apiErr.Code != contract.ErrInvalidField || apiErr.Field != c.field {
			t.Fatalf("%s: %+v, want invalid_field on %q", c.about, apiErr, c.field)
		}
		if got := e.Settings(); got.Version != 0 || got.BatteryCare != contract.DefaultBatteryCare() ||
			got.QuietHours.Stored() != contract.DefaultQuietHours() {
			t.Fatalf("%s changed the settings: %+v", c.about, got)
		}
		streams.expect(t, c.about)
		notices(c.about)
	}
	if _, apiErr := e.PatchSettings(android, batteryPatch(1, nil, ptr(85))); apiErr == nil || apiErr.Code != contract.ErrSettingsChanged {
		t.Fatalf("a stale version: %+v", apiErr)
	}
	if len(told) != 1 {
		t.Fatalf("refusals reached the Gateway: %+v", told)
	}

	// The default sent again changes nothing.
	if resp, apiErr := e.PatchSettings(android, batteryPatch(0, ptr(true), ptr(80))); apiErr != nil || resp.Version != 0 {
		t.Fatalf("no change: %+v %v", resp, apiErr)
	}
	streams.expect(t, "no change")
	notices("no change")

	// A new limit while on: battery_care_on, and the Gateway learns it.
	resp, apiErr := e.PatchSettings(android, batteryPatch(0, nil, ptr(85)))
	if apiErr != nil || resp.Version != 1 || resp.BatteryCare != (contract.BatteryCare{Enabled: true, LimitPercent: 85}) ||
		resp.QuietHours.Stored() != contract.DefaultQuietHours() || !reflect.DeepEqual(resp, e.Settings()) || resp.Validate() != nil {
		t.Fatalf("new limit: %+v %v", resp, apiErr)
	}
	streams.expect(t, "new limit", 1)
	notices("new limit", contract.ServerChangeBatteryCareOn)
	if len(told) != 2 || told[1].ChargeLimit() != 85 {
		t.Fatalf("new limit told the Gateway %+v", told)
	}

	// Off: battery_care_off, and the Gateway charges to 100%.
	if resp, apiErr := e.PatchSettings(android, batteryPatch(1, ptr(false), nil)); apiErr != nil || resp.Version != 2 ||
		resp.BatteryCare != (contract.BatteryCare{LimitPercent: 85}) {
		t.Fatalf("off: %+v %v", resp, apiErr)
	}
	streams.expect(t, "off", 2)
	notices("off", contract.ServerChangeBatteryCareOn, contract.ServerChangeBatteryCareOff)
	if len(told) != 3 || told[2].ChargeLimit() != contract.ChargeLimitNone {
		t.Fatalf("off told the Gateway %+v", told)
	}

	// A new limit while off: an event, no notice; the limit is kept.
	if resp, apiErr := e.PatchSettings(android, batteryPatch(2, nil, ptr(90))); apiErr != nil || resp.Version != 3 ||
		resp.BatteryCare != (contract.BatteryCare{LimitPercent: 90}) {
		t.Fatalf("limit while off: %+v %v", resp, apiErr)
	}
	streams.expect(t, "limit while off", 3)
	notices("limit while off", contract.ServerChangeBatteryCareOn, contract.ServerChangeBatteryCareOff)

	// Both groups in one PATCH: one version, both notices, quiet hours
	// first. (A later time: the push dispatcher takes the same notice in
	// the same millisecond for a repeat.)
	clock.Add(time.Second)
	both := contract.PatchSettingsRequest{Version: ptr(int64(3)), QuietHours: &contract.QuietHoursPatch{Mode: ptr("on")},
		BatteryCare: &contract.BatteryCarePatch{Enabled: ptr(true)}}
	if resp, apiErr := e.PatchSettings(android, both); apiErr != nil || resp.Version != 4 ||
		resp.QuietHours.Mode != contract.QuietHoursOn || resp.BatteryCare != (contract.BatteryCare{Enabled: true, LimitPercent: 90}) {
		t.Fatalf("both groups: %+v %v", resp, apiErr)
	}
	streams.expect(t, "both groups", 4)
	notices("both groups", contract.ServerChangeBatteryCareOn, contract.ServerChangeBatteryCareOff,
		contract.ServerChangeQuietHoursOn, contract.ServerChangeBatteryCareOn)
	if len(told) != 5 || told[4].ChargeLimit() != 90 {
		t.Fatalf("both groups told the Gateway %+v", told)
	}

	// Quiet hours alone don't reach the Gateway.
	if _, apiErr := e.PatchSettings(android, settingsPatch(4, "off", "", "")); apiErr != nil || len(told) != 5 {
		t.Fatalf("quiet hours alone: %v, told %+v", apiErr, told)
	}

	// It survives a restart, and the restarted engine tells the Gateway.
	e.Close()
	env2 := newLineEnv(t, dir, nil, clock)
	var after []contract.BatteryCare
	env2.eng.OnBatteryCare(func(b contract.BatteryCare) { after = append(after, b) })
	if got := env2.eng.Settings(); got.Version != 5 || got.BatteryCare != (contract.BatteryCare{Enabled: true, LimitPercent: 90}) ||
		len(after) != 1 || after[0] != got.BatteryCare {
		t.Fatalf("after restart: %+v, told %+v", got, after)
	}
	if logs := env.logs.String(); !strings.Contains(logs, `"server_change":"battery_care_off"`) ||
		!strings.Contains(logs, `"battery_care_limit":90`) {
		t.Fatalf("logs:\n%s", logs)
	}
}

func changeNames(c []contract.ServerChange) []string {
	out := make([]string, len(c))
	for i, v := range c {
		out[i] = string(v)
	}
	return out
}

func sorted(s []string) []string {
	out := slices.Clone(s)
	slices.Sort(out)
	return out
}
