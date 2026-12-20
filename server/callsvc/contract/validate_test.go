package contract

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestEnrollRequestValidate(t *testing.T) {
	var good EnrollRequest
	if err := json.Unmarshal(readFixture(t, "enroll_request.json"), &good); err != nil {
		t.Fatal(err)
	}
	if fe := good.Validate(); fe != nil {
		t.Fatalf("fixture invalid: %v", fe)
	}
	cases := []struct {
		name   string
		mutate func(*EnrollRequest)
		code   ErrorCode
		field  string
	}{
		{"bad code", func(r *EnrollRequest) { r.Code = "1234" }, ErrEnrollmentCodeInvalid, "code"},
		{"platform", func(r *EnrollRequest) { r.Platform = "windows" }, ErrInvalidField, "platform"},
		{"empty name", func(r *EnrollRequest) { r.DeviceName = "" }, ErrInvalidField, "device_name"},
		{"long name", func(r *EnrollRequest) { r.DeviceName = strings.Repeat("x", 65) }, ErrInvalidField, "device_name"},
		{"newline in name", func(r *EnrollRequest) { r.DeviceName = "a\nb" }, ErrInvalidField, "device_name"},
		{"app version", func(r *EnrollRequest) { r.AppVersion = "" }, ErrInvalidField, "app_version"},
		{"provider mismatch", func(r *EnrollRequest) { r.Push.Provider = PushFCM; r.Push.Environment = "" }, ErrInvalidPushProvider, "push.provider"},
		{"apns env", func(r *EnrollRequest) { r.Push.Environment = "" }, ErrInvalidField, "push.environment"},
		{"apns token not hex", func(r *EnrollRequest) { r.Push.Token = strings.Repeat("zz", 32) }, ErrInvalidField, "push.token"},
	}
	for _, c := range cases {
		r := good
		p := *good.Push
		r.Push = &p
		c.mutate(&r)
		fe := r.Validate()
		if fe == nil || fe.Code != c.code || fe.Field != c.field {
			t.Errorf("%s: got %v, want %s/%s", c.name, fe, c.code, c.field)
		}
	}
	// Multi-byte names count runes, not bytes.
	r := good
	r.DeviceName = strings.Repeat("é", 64)
	if fe := r.Validate(); fe != nil {
		t.Errorf("64-rune name refused: %v", fe)
	}
}

func TestPushRegistrationValidate(t *testing.T) {
	fcm := PushRegistration{Provider: PushFCM, Token: "abc:DEF-123"}
	if fe := fcm.Validate(PlatformAndroid); fe != nil {
		t.Fatal(fe)
	}
	if fe := fcm.Validate(PlatformIOS); fe == nil || fe.Code != ErrInvalidPushProvider {
		t.Fatal("fcm on ios accepted")
	}
	withEnv := fcm
	withEnv.Environment = APNsProduction
	if fe := withEnv.Validate(PlatformAndroid); fe == nil || fe.Field != "environment" {
		t.Fatal("fcm with environment accepted")
	}
	space := fcm
	space.Token = "abc def"
	if space.Validate(PlatformAndroid) == nil {
		t.Fatal("token with space accepted")
	}
	long := fcm
	long.Token = strings.Repeat("a", MaxPushTokenLength+1)
	if long.Validate(PlatformAndroid) == nil {
		t.Fatal("over-long token accepted")
	}
	unknown := PushRegistration{Provider: "webpush", Token: "x"}
	if fe := unknown.Validate(PlatformAndroid); fe == nil || fe.Code != ErrInvalidField {
		t.Fatal("unknown provider accepted")
	}

	// alert_token: an APNs hex token, iPhone only; app_version: optional text.
	hex := strings.Repeat("0a", 32)
	ios := PushRegistration{Provider: PushAPNsVoIP, Token: hex, Environment: APNsProduction, AlertToken: strings.Repeat("1b", 32), AppVersion: "0.2.0 (5)"}
	if fe := ios.Validate(PlatformIOS); fe != nil {
		t.Fatal(fe)
	}
	for name, mutate := range map[string]func(*PushRegistration){
		"alert token not hex":   func(r *PushRegistration) { r.AlertToken = strings.Repeat("zz", 32) },
		"alert token too short": func(r *PushRegistration) { r.AlertToken = "0a1b" },
		"app version control":   func(r *PushRegistration) { r.AppVersion = "1.0\n" },
		"app version too long":  func(r *PushRegistration) { r.AppVersion = strings.Repeat("v", MaxAppVersionLength+1) },
	} {
		r := ios
		mutate(&r)
		if r.Validate(PlatformIOS) == nil {
			t.Errorf("%s accepted", name)
		}
	}
	withAlert := fcm
	withAlert.AlertToken = hex
	if fe := withAlert.Validate(PlatformAndroid); fe == nil || fe.Field != "alert_token" {
		t.Fatal("fcm with alert_token accepted")
	}
	withVersion := fcm
	withVersion.AppVersion = "0.2.0 (5)"
	if fe := withVersion.Validate(PlatformAndroid); fe != nil {
		t.Fatal(fe)
	}
}

func TestSmallRequestValidators(t *testing.T) {
	if (RotateRequest{}).Validate() == nil {
		t.Error("empty rotate accepted")
	}
	if (RotateRequest{APIToken: true}).Validate() != nil {
		t.Error("rotate api token refused")
	}
	if (RotateRequest{PushKey: true}).Validate() != nil {
		t.Error("rotate push key refused")
	}
	if n, fe := (PlaceCallRequest{To: "+31 20 123 4567"}).Validate(); fe != nil || n != "+31201234567" {
		t.Errorf("place call: %q %v", n, fe)
	}
	if _, fe := (PlaceCallRequest{To: "112"}).Validate(); fe == nil || fe.Code != ErrNumberEmergency || fe.Field != "to" {
		t.Errorf("112: %v", fe)
	}
	if !ValidIdempotencyKey("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d") || ValidIdempotencyKey("5A6B7C8D-9E0F-4A1B-8C2D-3E4F5A6B7C8D") || ValidIdempotencyKey("abc") {
		t.Error("idempotency key format")
	}
	if (CreateEnrollmentCodeRequest{DeviceName: "Fold", TTLSeconds: 3601}).Validate() == nil {
		t.Error("ttl over max accepted")
	}
	if (CreateEnrollmentCodeRequest{DeviceName: "Fold"}).Validate() != nil {
		t.Error("default ttl refused")
	}
	if (AdminUpdateDeviceRequest{}).Validate() == nil {
		t.Error("empty update accepted")
	}
	empty := ""
	if (AdminUpdateDeviceRequest{Name: &empty}).Validate() == nil {
		t.Error("empty name accepted")
	}
}

func TestCallViewValidateRejectsInconsistentViews(t *testing.T) {
	var ringing CallView
	if err := json.Unmarshal(readFixture(t, "call_inbound_ringing.json"), &ringing); err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)
	cases := map[string]func(*CallView){
		"version 0":                 func(v *CallView) { v.Version = 0 },
		"outbound state on inbound": func(v *CallView) { v.State = StateDialing },
		"ended without reason": func(v *CallView) {
			v.State = StateEnded
			v.RingExpiresAt = nil
			v.EndedAt = &now
			v.Device = DeviceCleared
		},
		"reason without ended": func(v *CallView) { v.EndReason = EndTimeout },
		"unknown reason": func(v *CallView) {
			v.State = StateEnded
			v.EndReason = "bored"
			v.EndedAt = &now
			v.RingExpiresAt = nil
		},
		"ringing without deadline":    func(v *CallView) { v.RingExpiresAt = nil },
		"ringing with owner":          func(v *CallView) { v.OwnerDeviceID = testDev1 },
		"originator on inbound":       func(v *CallView) { v.Device = DeviceOriginator },
		"answering without owner":     func(v *CallView) { v.State = StateAnswering; v.RingExpiresAt = nil; v.Device = DeviceAnsweredElsewhere },
		"device ringing after answer": func(v *CallView) { v.State = StateAnswering; v.RingExpiresAt = nil; v.OwnerDeviceID = testDev1 },
		"number with restricted":      func(v *CallView) { v.Remote.Presentation = PresentationRestricted },
		"allowed without number":      func(v *CallView) { v.Remote.Number = "" },
		"bad owner id": func(v *CallView) {
			v.State = StateAnswering
			v.RingExpiresAt = nil
			v.Device = DeviceAnswered
			v.OwnerDeviceID = "x"
		},
		"bad call id":          func(v *CallView) { v.CallID = "x" },
		"unknown presentation": func(v *CallView) { v.Remote.Presentation = "secret" },
	}
	for name, mutate := range cases {
		v := ringing
		mutate(&v)
		if v.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	// Outbound views always carry the originator as owner.
	var out PlaceCallResponse
	if err := json.Unmarshal(readFixture(t, "place_call_response.json"), &out); err != nil {
		t.Fatal(err)
	}
	v := out.Call
	v.OwnerDeviceID = ""
	if v.Validate() == nil {
		t.Error("outbound without owner accepted")
	}
	v = out.Call
	v.Device = DeviceRinging
	if v.Validate() == nil {
		t.Error("outbound device ringing accepted")
	}
}
