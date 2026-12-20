package httpapi

import (
	"encoding/json"
	"net/http"
	"os"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// TestBatteryCarePatchVectors sends every battery_care vector through PATCH
// /v1/settings: the stored group is set first, then the patch is the
// vector's 422 and changes nothing, or stores the vector's group, with a
// new version only when the group changed.
func TestBatteryCarePatchVectors(t *testing.T) {
	raw, err := os.ReadFile("../../contract/testdata/battery_care_rules.json")
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		PatchCases []struct {
			About  string                `json:"about"`
			Stored contract.BatteryCare  `json:"stored"`
			Patch  json.RawMessage       `json:"patch"`
			Want   *contract.BatteryCare `json:"want"`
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
	tok := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true).Credentials.APIToken

	bumps, same, refused := 0, 0, 0
	for _, v := range file.PatchCases {
		cur := env.settings(tok)
		if cur.BatteryCare != v.Stored {
			body, _ := json.Marshal(map[string]any{"version": cur.Version, "battery_care": v.Stored})
			cur = env.patchSettings(tok, string(body))
		}
		if cur.BatteryCare != v.Stored {
			t.Fatalf("%s: could not store %+v: %+v", v.About, v.Stored, cur)
		}
		body := `{"version":` + jsonInt(cur.Version) + `,"battery_care":` + string(v.Patch) + `}`
		res := env.patchSettingsRaw(tok, body)
		if v.Error != nil {
			refused++
			eb := errorOf(t, res)
			// No battery_care at all is a request without any group: the
			// settings answer that on quiet_hours, as before battery care.
			field := v.Error.Field
			if string(v.Patch) == "null" {
				field = contract.QuietHoursField
			}
			if res.code != v.Error.Status || eb.Code != v.Error.Code || eb.Field != field {
				t.Errorf("%s: %d %s, want %d %s on %s", v.About, res.code, res.body, v.Error.Status, v.Error.Code, field)
			}
			if after := env.settings(tok); after.Version != cur.Version || after.BatteryCare != v.Stored {
				t.Errorf("%s: a refused PATCH changed the settings: %+v", v.About, after)
			}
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
		if res.code != http.StatusOK || got.BatteryCare != *v.Want || got.Version != want ||
			got.QuietHours.Stored() != cur.QuietHours.Stored() {
			t.Errorf("%s: %d stored %+v version %d, want %+v version %d", v.About, res.code, got.BatteryCare, got.Version, *v.Want, want)
		}
	}
	if bumps < 5 || same < 1 || refused < 5 {
		t.Errorf("%d changes, %d identical groups, %d refusals: the vectors no longer exercise the API", bumps, same, refused)
	}
}

// TestBatteryCareRequests: the fixture's request works; wrong JSON types,
// a null field and unknown fields are 400 and change nothing.
func TestBatteryCareRequests(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("iPhone Duo", contract.PlatformIOS, true).Credentials.APIToken
	if got := env.settings(tok); got.BatteryCare != contract.DefaultBatteryCare() {
		t.Fatalf("a new server: %+v", got.BatteryCare)
	}
	for _, body := range []string{
		`{"version":0,"battery_care":{"limit_percent":"85"}}`,
		`{"version":0,"battery_care":{"limit_percent":85.5}}`,
		`{"version":0,"battery_care":{"limit_percent":null}}`,
		`{"version":0,"battery_care":{"enabled":null,"limit_percent":85}}`,
		`{"version":0,"battery_care":{"enabled":"yes"}}`,
		`{"version":0,"battery_care":{"enabled":true,"level":85}}`,
		`{"version":0,"battery_care":"on"}`,
		`{"version":0,"battery_care":{"enabled":true},"charge_limit":80}`,
	} {
		res := env.patchSettingsRaw(tok, body)
		if eb := errorOf(t, res); res.code != http.StatusBadRequest || eb.Code != contract.ErrBadRequest {
			t.Errorf("%s: %d %s, want 400 bad_request", body, res.code, res.body)
		}
		if after := env.settings(tok); after.Version != 0 || after.BatteryCare != contract.DefaultBatteryCare() {
			t.Fatalf("%s changed the settings: %+v", body, after)
		}
	}
	// The fixture's request, at the version it names.
	for range 4 {
		cur := env.settings(tok)
		env.patchSettings(tok, `{"version":`+jsonInt(cur.Version)+`,"quiet_hours":{"mode":"`+map[bool]string{true: "on", false: "off"}[cur.QuietHours.Mode == contract.QuietHoursOff]+`"}}`)
	}
	got := env.patchSettings(tok, compactFixture(t, "settings_patch_battery_care_request.json"))
	if got.Version != 5 || got.BatteryCare != (contract.BatteryCare{Enabled: true, LimitPercent: 85}) {
		t.Fatalf("fixture request: %+v", got)
	}
}
