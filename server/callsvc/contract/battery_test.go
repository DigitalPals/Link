package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"
)

// batteryCareVectorsFile holds the MergeBatteryCare and BatteryCareNotice
// vectors. The Kotlin and Swift ports read its patch_cases.
const batteryCareVectorsFile = "testdata/battery_care_rules.json"

type batteryCarePatchCase struct {
	About  string                 `json:"about"`
	Stored BatteryCare            `json:"stored"`
	Patch  *BatteryCarePatch      `json:"patch"`
	Want   *BatteryCare           `json:"want"`
	Error  *favouritesVectorError `json:"error"`
	Notice *ServerChange          `json:"notice"`
}

func TestBatteryCarePatchRules(t *testing.T) {
	b, err := os.ReadFile(batteryCareVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string                 `json:"description"`
		PatchCases  []batteryCarePatchCase `json:"patch_cases"`
	}
	if err := dec.Decode(&file); err != nil || file.Description == "" {
		t.Fatalf("%s: %v", batteryCareVectorsFile, err)
	}
	fields := map[string]bool{}
	notices := map[ServerChange]bool{}
	seen := map[string]bool{}
	for _, v := range file.PatchCases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if (v.Want == nil) == (v.Error == nil) {
			t.Errorf("%s: needs exactly one of \"want\" and \"error\"", v.About)
			continue
		}
		if !v.Stored.Valid() {
			t.Errorf("%s: the stored group %+v is not one the server could hold", v.About, v.Stored)
		}
		got, fe := MergeBatteryCare(v.Stored, v.Patch)
		if v.Error != nil {
			fields[v.Error.Field] = true
			if v.Error.Status != 422 || v.Error.Code != ErrInvalidField || v.Error.Code.HTTPStatus() != v.Error.Status {
				t.Errorf("%s: error %+v is not a 422 invalid_field", v.About, *v.Error)
			}
			if fe == nil || fe.Code != v.Error.Code || fe.Field != v.Error.Field {
				t.Errorf("%s: MergeBatteryCare = %+v, %v; want %s on %s", v.About, got, fe, v.Error.Code, v.Error.Field)
			}
			if v.Notice != nil {
				t.Errorf("%s: a refused patch has a notice", v.About)
			}
			// The same patch inside a whole request fails the same way.
			if v.Patch != nil {
				version := int64(1)
				if _, fe := MergeSettings(Settings{QuietHours: DefaultQuietHours(), BatteryCare: v.Stored},
					PatchSettingsRequest{Version: &version, BatteryCare: v.Patch}); fe == nil || fe.Field != v.Error.Field {
					t.Errorf("%s: MergeSettings gave %v", v.About, fe)
				}
			}
			continue
		}
		if fe != nil || got != *v.Want || !got.Valid() {
			t.Errorf("%s: MergeBatteryCare = %+v, %v; want %+v", v.About, got, fe, *v.Want)
			continue
		}
		want := ServerChange("")
		if v.Notice != nil {
			want = *v.Notice
			notices[want] = true
		}
		if n := BatteryCareNotice(v.Stored, got); n != want {
			t.Errorf("%s: BatteryCareNotice = %q, want %q", v.About, n, want)
		}
		if n := BatteryCareNotice(got, got); n != "" {
			t.Errorf("%s: no change gave notice %q", v.About, n)
		}
	}
	if len(file.PatchCases) < 15 {
		t.Errorf("%d patch vectors: the file lost coverage", len(file.PatchCases))
	}
	for _, f := range []string{BatteryCareField, BatteryCareLimitPercentField} {
		if !fields[f] {
			t.Errorf("no vector for field %s", f)
		}
	}
	for _, c := range []ServerChange{ServerChangeBatteryCareOn, ServerChangeBatteryCareOff} {
		if !notices[c] {
			t.Errorf("no vector gives notice %s", c)
		}
	}
}

func TestBatteryCareRules(t *testing.T) {
	if d := DefaultBatteryCare(); !d.Valid() || !d.Enabled || d.LimitPercent != 80 || d.ChargeLimit() != 80 {
		t.Errorf("default %+v", d)
	}
	var valid []int
	for p := -5; p <= 105; p++ {
		if BatteryCareLimitValid(p) {
			valid = append(valid, p)
		}
	}
	if want := []int{60, 65, 70, 75, 80, 85, 90, 95}; !equalInts(valid, want) {
		t.Errorf("valid limits %v, want %v", valid, want)
	}
	if (BatteryCare{Enabled: false, LimitPercent: 70}).ChargeLimit() != ChargeLimitNone || ChargeLimitNone != 100 {
		t.Error("off must charge to 100")
	}
	if (BatteryCare{Enabled: true, LimitPercent: 65}).ChargeLimit() != 65 {
		t.Error("on must give its limit")
	}
	// The JSON decode itself refuses what isn't a whole number.
	for _, body := range []string{`{"limit_percent":80.5}`, `{"limit_percent":"80"}`, `{"enabled":"true"}`} {
		var p BatteryCarePatch
		if json.Unmarshal([]byte(body), &p) == nil {
			t.Errorf("%s decoded", body)
		}
	}
}

func TestGatewayBatteryCareValid(t *testing.T) {
	n := func(v int) *int { return &v }
	for _, c := range []struct {
		health GatewayBatteryHealth
		cycles *int
		care   GatewayBatteryCare
		limit  *int
		ok     bool
	}{
		{"", nil, "", nil, true}, // a Gateway that sends no battery
		{GatewayBatteryGood, n(312), GatewayBatteryCareOn, n(80), true},
		{GatewayBatteryGood, nil, GatewayBatteryCareOn, n(60), true},
		{GatewayBatteryOverheat, n(0), GatewayBatteryCareOff, nil, true},
		{GatewayBatteryUnknown, n(MaxBatteryCycles), GatewayBatteryCareUnavailable, nil, true},
		{GatewayBatteryGood, nil, "", nil, false},
		{"", nil, GatewayBatteryCareOff, nil, false},
		{"", n(3), "", nil, false},
		{"fine", nil, GatewayBatteryCareOff, nil, false},
		{GatewayBatteryGood, nil, "maybe", nil, false},
		{GatewayBatteryGood, n(-1), GatewayBatteryCareOff, nil, false},
		{GatewayBatteryGood, n(MaxBatteryCycles + 1), GatewayBatteryCareOff, nil, false},
		{GatewayBatteryGood, nil, GatewayBatteryCareOn, nil, false},
		{GatewayBatteryGood, nil, GatewayBatteryCareOff, n(80), false},
		{GatewayBatteryGood, nil, GatewayBatteryCareUnavailable, n(80), false},
		{GatewayBatteryGood, nil, GatewayBatteryCareOn, n(100), false},
		{GatewayBatteryGood, nil, GatewayBatteryCareOn, n(82), false},
	} {
		if got := GatewayBatteryCareValid(c.health, c.cycles, c.care, c.limit); got != c.ok {
			t.Errorf("%q %v %q %v: %v, want %v", c.health, c.cycles, c.care, c.limit, got, c.ok)
		}
	}
}

// TestStatusBattery: the status fixture's battery carries the new fields,
// and Validate refuses the broken ones.
func TestStatusBattery(t *testing.T) {
	var s StatusResponse
	if err := json.Unmarshal(readFixture(t, "status_response.json"), &s); err != nil {
		t.Fatal(err)
	}
	b := s.Gateway.Battery
	if b == nil || b.Health != GatewayBatteryGood || b.Cycles == nil || *b.Cycles != 312 || b.Care != GatewayBatteryCareOn ||
		b.CareLimitPercent == nil || *b.CareLimitPercent != 80 {
		t.Fatalf("battery %+v", b)
	}
	old := *b
	old.Health, old.Cycles, old.Care, old.CareLimitPercent = "", nil, "", nil
	for name, mutate := range map[string]func(*GatewayBattery){
		"no limit while on": func(b *GatewayBattery) { b.CareLimitPercent = nil },
		"limit while off":   func(b *GatewayBattery) { b.Care = GatewayBatteryCareOff },
		"unknown health":    func(b *GatewayBattery) { b.Health = "tired" },
		"no care":           func(b *GatewayBattery) { b.Care, b.CareLimitPercent = "", nil },
		"bad percent":       func(b *GatewayBattery) { b.Percent = 101 },
	} {
		c := *b
		mutate(&c)
		g := s.Gateway
		g.Battery = &c
		if g.Validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}
	g := s.Gateway
	g.Battery = &old
	if fe := g.Validate(); fe != nil {
		t.Errorf("a battery without the new fields refused: %v", fe)
	}
	if out, _ := json.Marshal(old); string(out) != `{"percent":78,"charge":"charging","deci_c":304}` {
		t.Errorf("old battery encodes as %s", out)
	}
}

func equalInts(a, b []int) bool {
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
