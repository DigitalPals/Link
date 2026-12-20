package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"
)

func TestPhonesContract(t *testing.T) {
	for _, c := range []ErrorCode{ErrDeviceSelf, ErrHomeLANOnly} {
		if !containsValue(AllErrorCodes, c) {
			t.Errorf("%s is not listed", c)
		}
	}
	if ErrDeviceSelf.HTTPStatus() != 409 || ErrHomeLANOnly.HTTPStatus() != 403 {
		t.Error("device_self is a 409, home_lan_only a 403")
	}
	for _, p := range []string{PathDevices, PathDevice, PathDeviceRevoke, PathEnrollmentCodes} {
		if !containsValue(DevicePaths, p) {
			t.Errorf("%s is not a device path", p)
		}
	}
	if DevicePath(PathDeviceRevoke, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d") != "/v1/devices/9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d/revoke" {
		t.Error("device path template")
	}
	// "self" never passes for a device ID, so /v1/devices/self can't reach
	// /v1/devices/{device_id}.
	if DeviceID("self").Valid() {
		t.Error("self is a device ID")
	}
	if AppEnrollmentCodeTTL != 10*time.Minute {
		t.Error("an app-made code works for 10 minutes")
	}
	// The app's code request has no ttl_s.
	dec := json.NewDecoder(strings.NewReader(`{"device_name":"x","ttl_s":600}`))
	dec.DisallowUnknownFields()
	var r AppEnrollmentCodeRequest
	if dec.Decode(&r) == nil {
		t.Error("an app-made code took a ttl_s")
	}
	for _, name := range []string{"", "a\nb", strings.Repeat("x", MaxDeviceNameLength+1)} {
		if (AppEnrollmentCodeRequest{DeviceName: name}).Validate() == nil {
			t.Errorf("code name %q accepted", name)
		}
	}

	no, yes, bad := false, true, "a\tb"
	good := "Work phone"
	for _, c := range []struct {
		r     UpdateDeviceRequest
		field string
	}{
		{UpdateDeviceRequest{}, "enabled"},
		{UpdateDeviceRequest{Name: &bad}, "name"},
		{UpdateDeviceRequest{Name: &bad, Enabled: &yes}, "name"},
		{UpdateDeviceRequest{Enabled: &no}, ""},
		{UpdateDeviceRequest{Name: &good}, ""},
		{UpdateDeviceRequest{Name: &good, Enabled: &yes}, ""},
	} {
		fe := c.r.Validate()
		if (fe == nil) != (c.field == "") || fe != nil && (fe.Code != ErrInvalidField || fe.Field != c.field) {
			t.Errorf("%+v: %v, want %q", c.r, fe, c.field)
		}
	}
}

// TestPhoneViewHasNoSecrets: the phone list never carries a SIP username,
// token or key, whatever DeviceView carries.
func TestPhoneViewHasNoSecrets(t *testing.T) {
	raw := readFixture(t, "devices_response.json")
	for _, word := range []string{"sip", "token", "key", "push\""} {
		if bytes.Contains(raw, []byte(word)) {
			t.Errorf("devices_response.json mentions %q", word)
		}
	}
	var r DevicesResponse
	if err := json.Unmarshal(raw, &r); err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(PhoneView{})
	for _, word := range []string{"sip", "token", "key"} {
		if strings.Contains(string(b), word) {
			t.Errorf("PhoneView has a field with %q: %s", word, b)
		}
	}
	good := r
	if fe := good.Validate(); fe != nil {
		t.Fatalf("fixture: %v", fe)
	}
	for name, mutate := range map[string]func(*DevicesResponse){
		"nil list":                func(r *DevicesResponse) { r.Devices = nil },
		"no asking phone":         func(r *DevicesResponse) { r.Devices[1].ThisDevice = false },
		"two asking phones":       func(r *DevicesResponse) { r.Devices[0].ThisDevice = true },
		"asking phone disabled":   func(r *DevicesResponse) { r.Devices[1].Enabled, r.Devices[1].PushReady = false, false },
		"disabled but push ready": func(r *DevicesResponse) { r.Devices[2].PushReady = true },
		"newest first":            func(r *DevicesResponse) { r.Devices[0], r.Devices[2] = r.Devices[2], r.Devices[0] },
		"repeated id":             func(r *DevicesResponse) { r.Devices[2].DeviceID = r.Devices[0].DeviceID },
		"bad id":                  func(r *DevicesResponse) { r.Devices[0].DeviceID = "self" },
		"no name":                 func(r *DevicesResponse) { r.Devices[0].Name = "" },
		"unknown platform":        func(r *DevicesResponse) { r.Devices[0].Platform = "web" },
		"no created_at":           func(r *DevicesResponse) { r.Devices[0].CreatedAt = time.Time{} },
	} {
		c := DevicesResponse{Devices: append([]PhoneView(nil), good.Devices...)}
		mutate(&c)
		if c.Validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

// TestServerAlertTextsFile: testdata/server_alerts.json, which both apps check
// their texts against, holds exactly ServerAlertText for every change.
func TestServerAlertTextsFile(t *testing.T) {
	b, err := os.ReadFile("testdata/server_alerts.json")
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string `json:"description"`
		Alerts      []struct {
			ServerChange ServerChange `json:"server_change"`
			Title        string       `json:"title"`
			Body         string       `json:"body"`
		} `json:"alerts"`
	}
	if err := dec.Decode(&file); err != nil || file.Description == "" {
		t.Fatalf("server_alerts.json: %v", err)
	}
	if len(file.Alerts) != len(AllServerChanges) {
		t.Fatalf("%d alerts for %d changes", len(file.Alerts), len(AllServerChanges))
	}
	for i, a := range file.Alerts {
		if a.ServerChange != AllServerChanges[i] {
			t.Errorf("alert %d is %s, want %s", i, a.ServerChange, AllServerChanges[i])
		}
		title, body := ServerAlertText(a.ServerChange)
		if title == "" || body == "" || title != a.Title || body != a.Body {
			t.Errorf("%s: %q / %q, file %q / %q", a.ServerChange, title, body, a.Title, a.Body)
		}
		// Every change is a valid push with that text.
		m := NewServerChangedPush(a.ServerChange, time.Unix(1796936645, 0))
		alert, err := m.AlertBody()
		if err != nil || alert.APS.Alert.Title != title || alert.APS.Alert.Body != body {
			t.Errorf("%s: alert %+v %v", a.ServerChange, alert.APS, err)
		}
		if _, err := m.FCMData(); err != nil {
			t.Errorf("%s: %v", a.ServerChange, err)
		}
	}
}
