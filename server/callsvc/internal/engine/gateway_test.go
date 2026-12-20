package engine

import (
	"context"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// A Gateway change reaches every enabled phone that can show it: Android
// over FCM, an iPhone through its alert token. An iPhone without one, and a
// disabled phone, get nothing.
func TestNotifyGateway(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	at := clock.Now().Add(-time.Second)
	env.eng.NotifyGateway(contract.GatewayChangePaired, at)
	env.eng.PushWait()
	want := contract.NewGatewayChangedPush(contract.GatewayChangePaired, at)
	got := map[contract.DeviceID]bool{}
	for _, p := range env.fcm.Sent() {
		if p.msg != want || p.target.DeviceID != android {
			t.Fatalf("FCM %+v", p)
		}
		got[p.target.DeviceID] = true
	}
	for _, p := range env.apns.Sent() {
		if p.msg != want || !p.target.Alert || p.target.DeviceID != iosAlert {
			t.Fatalf("APNs %+v", p)
		}
		got[p.target.DeviceID] = true
	}
	if len(got) != 2 || got[iosOld] {
		t.Fatalf("targets %v", got)
	}
	disabled := false
	if _, apiErr := env.eng.AdminUpdateDevice(context.Background(), android, contract.AdminUpdateDeviceRequest{Enabled: &disabled}); apiErr != nil {
		t.Fatal(apiErr)
	}
	before := len(env.fcm.Sent())
	env.eng.NotifyGateway(contract.GatewayChangeRemoved, at.Add(time.Second))
	env.eng.PushWait()
	if len(env.fcm.Sent()) != before {
		t.Fatal("disabled phone notified")
	}
	if logs := env.logs.String(); !strings.Contains(logs, `"change":"removed"`) {
		t.Fatal("change not logged")
	}
}

// A call that rang only on the Pixel is a gateway.changed call_missed push
// to every phone and a gateway_call_missed activity event. During quiet
// hours the event is recorded but no push goes out.
func TestNotifyGatewayCallMissed(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 14, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	e.NotifyGateway(contract.GatewayChangeCallMissed, clock.Now())
	e.PushWait()
	want := contract.NewGatewayChangedPush(contract.GatewayChangeCallMissed, clock.Now())
	if sent := env.fcm.Sent(); len(sent) != 1 || sent[0].msg != want || sent[0].target.DeviceID != android {
		t.Fatalf("FCM %+v", sent)
	}
	if sent := env.apns.Sent(); len(sent) != 1 || sent[0].msg != want || !sent[0].target.Alert {
		t.Fatalf("APNs %+v", sent)
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityGatewayCallMissed || got.By != "" || got.Validate() != nil {
		t.Fatalf("activity %+v", got)
	}

	on, version := string(contract.QuietHoursOn), int64(0)
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{Version: &version,
		QuietHours: &contract.QuietHoursPatch{Mode: &on}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	e.PushWait()
	env.fcm.reset()
	env.apns.reset()
	clock.Add(time.Minute)
	e.NotifyGateway(contract.GatewayChangeCallMissed, clock.Now())
	e.PushWait()
	if len(env.fcm.Sent()) != 0 || len(env.apns.Sent()) != 0 {
		t.Fatalf("pushed during quiet hours: %+v %+v", env.fcm.Sent(), env.apns.Sent())
	}
	if got := activityKinds(e, 2); got[0] != contract.ActivityGatewayCallMissed || got[1] != contract.ActivityQuietHoursOn {
		t.Fatalf("activity during quiet hours %v", got)
	}
	if logs := env.logs.String(); !strings.Contains(logs, `"msg":"gateway changed; quiet hours, no push","change":"call_missed"`) {
		t.Fatal("quiet hours not logged")
	}
	// Quiet hours never hold back the other Gateway notices.
	e.NotifyGateway(contract.GatewayChangeRemoved, clock.Now())
	e.PushWait()
	if len(env.fcm.Sent()) != 1 || len(env.apns.Sent()) != 1 {
		t.Fatal("quiet hours held back a Gateway change")
	}
}

func TestPixelWarningAndRecoveryReachBothPhones(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 16, 11, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	ios, _, android := env.enrollPhones(t)
	for _, notice := range []struct {
		change contract.GatewayChange
		kind   contract.ActivityKind
	}{
		{contract.GatewayChangeWarning, contract.ActivityGatewayWarning},
		{contract.GatewayChangeRecovered, contract.ActivityGatewayRecovered},
	} {
		env.eng.NotifyGateway(notice.change, clock.Now())
		env.eng.PushWait()
		want := contract.NewGatewayChangedPush(notice.change, clock.Now())
		if sent := env.fcm.Sent(); len(sent) != 1 || sent[0].msg != want || sent[0].target.DeviceID != android {
			t.Fatalf("FCM did not deliver %s", notice.change)
		}
		if sent := env.apns.Sent(); len(sent) != 1 || sent[0].msg != want || sent[0].target.DeviceID != ios {
			t.Fatalf("APNs did not deliver %s", notice.change)
		}
		if got := newestActivity(t, env.eng); got.Kind != notice.kind || got.By != "" || got.Validate() != nil {
			t.Fatalf("activity %+v", got)
		}
		env.fcm.reset()
		env.apns.reset()
		clock.Add(time.Minute)
	}
}
