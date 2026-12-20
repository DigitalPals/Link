package engine

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// phoneNotices returns the server.changed pushes sent since the last
// reset, as device → server_change, and resets the senders.
func (env *lineEnv) phoneNotices() map[contract.DeviceID][]contract.ServerChange {
	env.eng.PushWait()
	out := map[contract.DeviceID][]contract.ServerChange{}
	for _, p := range append(env.fcm.Sent(), env.apns.Sent()...) {
		if p.msg.Kind != contract.PushServerChanged {
			env.t.Fatalf("not a server.changed push: %+v", p.msg)
		}
		if p.target.Provider == contract.PushAPNsVoIP && !p.target.Alert {
			env.t.Fatalf("server.changed sent as a VoIP push: %+v", p)
		}
		out[p.target.DeviceID] = append(out[p.target.DeviceID], p.msg.ServerChange)
	}
	env.fcm.reset()
	env.apns.reset()
	return out
}

func (env *lineEnv) expectNotices(step string, want map[contract.DeviceID][]contract.ServerChange) {
	env.t.Helper()
	got := env.phoneNotices()
	if len(got) != len(want) {
		env.t.Fatalf("%s: notices %v, want %v", step, got, want)
	}
	for id, w := range want {
		if strings.Join(changeNames(got[id]), ",") != strings.Join(changeNames(w), ",") {
			env.t.Fatalf("%s: notices %v, want %v", step, got, want)
		}
	}
	env.clock.Add(time.Second) // The next notice is a new push, not a repeat.
}

func sipEndpoints(t *testing.T, dir string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(dir, "mobile_endpoints.conf"))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// TestPhoneChanges: renaming, disabling, enabling and removing a phone from
// another phone's app. The admin's effects (SIP, ringing, the device event),
// notices to every enabled phone except the acting one and to the phone a
// disable or a removal is about, and none for a rename, a change that
// changes nothing or a repeated removal.
func TestPhoneChanges(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	e := env.eng
	ctx := context.Background()
	type notices = map[contract.DeviceID][]contract.ServerChange

	list := e.ListPhones(android)
	if fe := list.Validate(); fe != nil || len(list.Devices) != 3 {
		t.Fatalf("list %+v %v", list, fe)
	}
	for _, p := range list.Devices {
		if p.ThisDevice != (p.DeviceID == android) {
			t.Fatalf("this_device %+v", p)
		}
	}
	phone := func(id contract.DeviceID) contract.PhoneView {
		t.Helper()
		for _, p := range e.ListPhones(android).Devices {
			if p.DeviceID == id {
				return p
			}
		}
		t.Fatalf("no phone %s", id)
		return contract.PhoneView{}
	}

	// A rename: the name only, no notice.
	view, apiErr := e.UpdatePhone(ctx, iosAlert, android, contract.UpdateDeviceRequest{Name: ptr("Work Fold")})
	if apiErr != nil || view.Name != "Work Fold" || !view.Enabled || view.ThisDevice || !view.PushReady {
		t.Fatalf("rename: %+v %v", view, apiErr)
	}
	env.expectNotices("rename", notices{})

	// The Fold is ringing when the iPhone disables it.
	env.inbound("trunk-ringing")
	env.fcm.reset()
	env.apns.reset()
	devEvents, unsub := e.SSE().Subscribe(android)
	defer unsub()
	sipUser := contract.SIPUsername(android)
	if !strings.Contains(sipEndpoints(t, dir), sipUser) {
		t.Fatal("no SIP endpoint before")
	}
	view, apiErr = e.UpdatePhone(ctx, iosAlert, android, contract.UpdateDeviceRequest{Enabled: ptr(false)})
	if apiErr != nil || view.Enabled || view.PushReady {
		t.Fatalf("disable: %+v %v", view, apiErr)
	}
	if strings.Contains(sipEndpoints(t, dir), sipUser) {
		t.Fatal("the disabled phone kept its SIP endpoint")
	}
	if calls := e.ActiveCallsFor(android); len(calls) != 1 || calls[0].Device != contract.DeviceCleared {
		t.Fatalf("the disabled phone still rings: %+v", calls)
	}
	sawDevice := false
	for done := false; !done; {
		select {
		case ev := <-devEvents:
			sawDevice = sawDevice || ev.Type == contract.EventDevice
		default:
			done = true
		}
	}
	if !sawDevice {
		t.Fatal("the disabled phone's stream got no device event")
	}
	// The Fold itself is told (at its push address from before), the
	// iPhone that acted is not, the old iPhone has no alert token.
	got := env.phoneNotices()
	if want := []contract.ServerChange{contract.ServerChangePhoneDisabled}; len(got) != 1 || len(got[android]) != 1 || got[android][0] != want[0] {
		t.Fatalf("disable notices %v", got)
	}
	clock.Add(time.Second)

	// Disabling it again changes nothing and tells nobody.
	if view, apiErr := e.UpdatePhone(ctx, iosAlert, android, contract.UpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil || view.Enabled {
		t.Fatalf("disable again: %+v %v", view, apiErr)
	}
	env.expectNotices("disable again", notices{})

	// A disabled phone can't act, even with a request that got past auth.
	if _, apiErr := e.UpdatePhone(ctx, android, iosOld, contract.UpdateDeviceRequest{Name: ptr("x")}); apiErr == nil || apiErr.Code != contract.ErrDeviceDisabled {
		t.Fatalf("a disabled phone acted: %v", apiErr)
	}
	if apiErr := e.RemovePhone(ctx, android, iosOld); apiErr == nil || apiErr.Code != contract.ErrDeviceDisabled {
		t.Fatalf("a disabled phone removed one: %v", apiErr)
	}

	// Enabled again: the Fold is enabled now, so it is told too.
	if view, apiErr := e.UpdatePhone(ctx, iosAlert, android, contract.UpdateDeviceRequest{Enabled: ptr(true)}); apiErr != nil || !view.Enabled || !view.PushReady {
		t.Fatalf("enable: %+v %v", view, apiErr)
	}
	if !strings.Contains(sipEndpoints(t, dir), sipUser) {
		t.Fatal("no SIP endpoint after enabling")
	}
	env.expectNotices("enable", notices{android: {contract.ServerChangePhoneEnabled}})

	// The Fold disables the iPhone: it is told through its alert token.
	if _, apiErr := e.UpdatePhone(ctx, android, iosAlert, contract.UpdateDeviceRequest{Enabled: ptr(false), Name: ptr("Lost iPhone")}); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.expectNotices("disable the iPhone", notices{iosAlert: {contract.ServerChangePhoneDisabled}})
	if _, apiErr := e.UpdatePhone(ctx, android, iosAlert, contract.UpdateDeviceRequest{Enabled: ptr(true)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.expectNotices("enable the iPhone", notices{iosAlert: {contract.ServerChangePhoneEnabled}})

	// No lock-out: a phone never disables or removes itself here.
	for _, req := range []contract.UpdateDeviceRequest{{Enabled: ptr(false)}, {Enabled: ptr(false), Name: ptr("x")}} {
		if _, apiErr := e.UpdatePhone(ctx, android, android, req); apiErr == nil || apiErr.Code != contract.ErrDeviceSelf ||
			apiErr.Message != fixtureMessage(t, "error_device_self.json") {
			t.Fatalf("disable itself: %+v", apiErr)
		}
	}
	if apiErr := e.RemovePhone(ctx, android, android); apiErr == nil || apiErr.Code != contract.ErrDeviceSelf {
		t.Fatalf("remove itself: %+v", apiErr)
	}
	if got := phone(android); got.Name != "Work Fold" || !got.Enabled {
		t.Fatalf("the refusal changed the phone: %+v", got)
	}
	// Renaming itself, or enabling itself, is fine.
	if view, apiErr := e.UpdatePhone(ctx, android, android, contract.UpdateDeviceRequest{Name: ptr("Fold"), Enabled: ptr(true)}); apiErr != nil || view.Name != "Fold" || !view.ThisDevice {
		t.Fatalf("rename itself: %+v %v", view, apiErr)
	}
	env.expectNotices("rename itself", notices{})

	// Refusals.
	unknown := contract.NewDeviceID()
	for _, c := range []struct {
		about  string
		target contract.DeviceID
		req    contract.UpdateDeviceRequest
		code   contract.ErrorCode
		field  string
	}{
		{"an empty request", iosOld, contract.UpdateDeviceRequest{}, contract.ErrInvalidField, "enabled"},
		{"an empty name", iosOld, contract.UpdateDeviceRequest{Name: ptr("")}, contract.ErrInvalidField, "name"},
		{"a control character", iosOld, contract.UpdateDeviceRequest{Name: ptr("a\nb")}, contract.ErrInvalidField, "name"},
		{"a long name", iosOld, contract.UpdateDeviceRequest{Name: ptr(strings.Repeat("x", 65))}, contract.ErrInvalidField, "name"},
		{"an unknown phone", unknown, contract.UpdateDeviceRequest{Enabled: ptr(false)}, contract.ErrNotFound, ""},
	} {
		if _, apiErr := e.UpdatePhone(ctx, android, c.target, c.req); apiErr == nil || apiErr.Code != c.code || apiErr.Field != c.field {
			t.Fatalf("%s: %+v", c.about, apiErr)
		}
	}
	if apiErr := e.RemovePhone(ctx, android, unknown); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("remove an unknown phone: %+v", apiErr)
	}
	env.expectNotices("refusals", notices{})

	// The Fold removes the iPhone: it is told at its old address, and so
	// would every other enabled phone be (the old iPhone has no alert
	// token).
	removed, unsubRemoved := e.SSE().Subscribe(iosAlert)
	defer unsubRemoved()
	if apiErr := e.RemovePhone(ctx, android, iosAlert); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, open := <-removed; open {
		t.Fatal("the removed phone's stream stayed open")
	}
	if strings.Contains(sipEndpoints(t, dir), contract.SIPUsername(iosAlert)) {
		t.Fatal("the removed phone kept its SIP endpoint")
	}
	env.expectNotices("remove", notices{iosAlert: {contract.ServerChangePhoneRemoved}})
	if got := e.ListPhones(android); len(got.Devices) != 2 || got.Validate() != nil {
		t.Fatalf("after removal %+v", got)
	}
	// Removing it again: 204 (nil), no notice, never 401.
	if apiErr := e.RemovePhone(ctx, android, iosAlert); apiErr != nil {
		t.Fatalf("remove again: %+v", apiErr)
	}
	if _, apiErr := e.UpdatePhone(ctx, android, iosAlert, contract.UpdateDeviceRequest{Name: ptr("x")}); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("a removed phone changed: %+v", apiErr)
	}
	env.expectNotices("remove again", notices{})
	// A removed phone can't act.
	if apiErr := e.RemovePhone(ctx, iosAlert, iosOld); apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
		t.Fatalf("a removed phone acted: %+v", apiErr)
	}

	// The logs carry ids and the change, never a name.
	logs := env.logs.String()
	if !strings.Contains(logs, `"msg":"phones changed; alerting the phones"`) || !strings.Contains(logs, `"server_change":"phone_removed"`) ||
		strings.Contains(logs, "Work Fold") || strings.Contains(logs, "Lost iPhone") {
		t.Fatalf("logs:\n%s", logs)
	}
}

// TestPhoneLimit: enabling past MaxEnabledDevices is device_limit_reached.
func TestPhoneLimit(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	ctx := context.Background()
	var last contract.DeviceID
	for i := 4; i <= contract.MaxEnabledDevices; i++ {
		code, _ := env.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "x"})
		r, apiErr := env.eng.Enroll(ctx, "10.42.0.11", contract.EnrollRequest{Code: code.Code, Platform: contract.PlatformAndroid, DeviceName: "x", AppVersion: "1"})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		last = r.Device.DeviceID
	}
	if _, apiErr := env.eng.UpdatePhone(ctx, android, last, contract.UpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	code, _ := env.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "x"})
	if _, apiErr := env.eng.Enroll(ctx, "10.42.0.11", contract.EnrollRequest{Code: code.Code, Platform: contract.PlatformIOS, DeviceName: "x", AppVersion: "1"}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := env.eng.UpdatePhone(ctx, android, last, contract.UpdateDeviceRequest{Enabled: ptr(true)}); apiErr == nil || apiErr.Code != contract.ErrDeviceLimit {
		t.Fatalf("enable past the limit: %+v", apiErr)
	}
}

// TestAppEnrollmentCodes: a code made in an app lasts 10 minutes, is the
// only open app code, needs the home LAN when it is used, and dies with
// its issuer being disabled or removed. The admin's codes are untouched.
// Making one tells the other phones, and every enrollment tells every
// phone but the new one.
func TestAppEnrollmentCodes(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	e := env.eng
	ctx := context.Background()
	type notices = map[contract.DeviceID][]contract.ServerChange
	enroll := func(code string, home bool) (contract.DeviceID, *APIError) {
		t.Helper()
		r, apiErr := e.EnrollFrom(ctx, "10.42.0.77", home, contract.EnrollRequest{Code: code, Platform: contract.PlatformAndroid,
			DeviceName: "New phone", AppVersion: "1.0", Push: &contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-new-" + code}})
		return r.Device.DeviceID, apiErr
	}
	invalid := func(step string, apiErr *APIError) {
		t.Helper()
		if apiErr == nil || apiErr.Code != contract.ErrEnrollmentCodeInvalid {
			t.Fatalf("%s: %+v", step, apiErr)
		}
	}
	newCode := func(actor contract.DeviceID) contract.CreateEnrollmentCodeResponse {
		t.Helper()
		resp, apiErr := e.CreateAppEnrollmentCode(actor, contract.AppEnrollmentCodeRequest{DeviceName: "New phone"})
		if apiErr != nil || !resp.ExpiresAt.Equal(clock.Now().Truncate(time.Second).Add(10*time.Minute)) ||
			!strings.HasPrefix(resp.EnrollURI, "link://enroll?") {
			t.Fatalf("make a code: %+v %v", resp, apiErr)
		}
		return resp
	}

	if _, apiErr := e.CreateAppEnrollmentCode(android, contract.AppEnrollmentCodeRequest{DeviceName: ""}); apiErr == nil ||
		apiErr.Code != contract.ErrInvalidField || apiErr.Field != "device_name" {
		t.Fatalf("no name: %+v", apiErr)
	}
	code := newCode(android)
	env.expectNotices("make a code", notices{iosAlert: {contract.ServerChangeEnrollmentCodeCreated}})

	// Away from home: used up and refused like any unusable code.
	_, apiErr := enroll(code.Code, false)
	invalid("away from home", apiErr)
	_, apiErr = enroll(code.Code, true)
	invalid("used up", apiErr)
	env.expectNotices("refused", notices{})

	// One open code: a new one replaces the open one; the admin's stays.
	admin, _ := e.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Admin phone"})
	first := newCode(android)
	second := newCode(android)
	env.phoneNotices()
	_, apiErr = enroll(first.Code, true)
	invalid("replaced", apiErr)
	added, apiErr := enroll(second.Code, true)
	if apiErr != nil {
		t.Fatalf("at home: %v", apiErr)
	}
	env.expectNotices("enrolled", notices{iosAlert: {contract.ServerChangePhoneAdded}, android: {contract.ServerChangePhoneAdded}})
	// The admin's code works from anywhere, as before, and tells every
	// phone but the new one too.
	if _, apiErr := enroll(admin.Code, false); apiErr != nil {
		t.Fatalf("admin code: %v", apiErr)
	}
	env.expectNotices("admin code", notices{iosAlert: {contract.ServerChangePhoneAdded}, android: {contract.ServerChangePhoneAdded},
		added: {contract.ServerChangePhoneAdded}})

	// Ten minutes: at 9:59 it works, at 10:00 it is gone.
	soon := newCode(iosAlert)
	clock.Add(10*time.Minute - time.Second)
	if _, apiErr := enroll(soon.Code, true); apiErr != nil {
		t.Fatalf("within 10 minutes: %v", apiErr)
	}
	late := newCode(iosAlert)
	clock.Add(10 * time.Minute)
	_, apiErr = enroll(late.Code, true)
	invalid("after 10 minutes", apiErr)
	env.phoneNotices()

	// The issuer disabled: the code dies, and stays dead when the issuer
	// is enabled again.
	dies := newCode(iosAlert)
	if _, apiErr := e.UpdatePhone(ctx, android, iosAlert, contract.UpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := e.UpdatePhone(ctx, android, iosAlert, contract.UpdateDeviceRequest{Enabled: ptr(true)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	_, apiErr = enroll(dies.Code, true)
	invalid("issuer disabled", apiErr)
	// The same through the admin socket, and by removal.
	viaAdmin := newCode(iosAlert)
	if _, apiErr := e.AdminUpdateDevice(ctx, iosAlert, contract.AdminUpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := e.AdminUpdateDevice(ctx, iosAlert, contract.AdminUpdateDeviceRequest{Enabled: ptr(true)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	_, apiErr = enroll(viaAdmin.Code, true)
	invalid("issuer disabled by the admin", apiErr)
	removedIssuer := newCode(added)
	if apiErr := e.RemovePhone(ctx, android, added); apiErr != nil {
		t.Fatal(apiErr)
	}
	_, apiErr = enroll(removedIssuer.Code, true)
	invalid("issuer removed", apiErr)

	// A disabled phone can't make one.
	if _, apiErr := e.UpdatePhone(ctx, android, iosOld, contract.UpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := e.CreateAppEnrollmentCode(iosOld, contract.AppEnrollmentCodeRequest{DeviceName: "x"}); apiErr == nil || apiErr.Code != contract.ErrDeviceDisabled {
		t.Fatalf("a disabled phone made a code: %+v", apiErr)
	}

	// The failed attempts counted.
	if logs := env.logs.String(); !strings.Contains(logs, "app enrollment code refused away from home") ||
		strings.Contains(logs, code.Code) || strings.Contains(logs, strings.ReplaceAll(code.Code, "-", "")) {
		t.Fatalf("logs:\n%s", logs)
	}
}

// fixtureMessage is the message of an error fixture.
func fixtureMessage(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile("../../api/fixtures/" + name)
	if err != nil {
		t.Fatal(err)
	}
	_, after, _ := strings.Cut(string(b), `"message": "`)
	msg, _, _ := strings.Cut(after, `"`)
	return msg
}

// TestRefusedAppCodeIsUsedUpOnDisk: a code made in an app and refused away
// from home is used up on disk before the answer, not only in memory, so a
// crash before the background writer runs can't bring it back.
func TestRefusedAppCodeIsUsedUpOnDisk(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	_, _, android := env.enrollPhones(t)
	e := env.eng
	code, apiErr := e.CreateAppEnrollmentCode(android, contract.AppEnrollmentCodeRequest{DeviceName: "New phone"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	onDisk := func() int {
		t.Helper()
		_, st, err := store.Open(filepath.Join(dir, "state"))
		if err != nil {
			t.Fatal(err)
		}
		return len(st.EnrollmentCodes)
	}
	if n := onDisk(); n != 1 {
		t.Fatalf("%d codes on disk after making one", n)
	}

	// Stall the background writer on another file, so only a barrier
	// reaches the disk while the code is refused.
	smsIdx := store.DomainSMS.Index()
	e.persist.writeMu[smsIdx].Lock()
	e.persist.submit(store.DomainSMS, &pendingWrite{what: "stall"})
	for {
		e.persist.mu.Lock()
		taken := e.persist.pending[smsIdx] == nil && e.persist.busy == 1
		e.persist.mu.Unlock()
		if taken {
			break
		}
		time.Sleep(time.Millisecond)
	}
	_, apiErr = e.EnrollFrom(context.Background(), "100.64.1.2", false, contract.EnrollRequest{Code: code.Code,
		Platform: contract.PlatformAndroid, DeviceName: "New phone", AppVersion: "1.0"})
	if apiErr == nil || apiErr.Code != contract.ErrEnrollmentCodeInvalid {
		t.Fatalf("away from home: %+v", apiErr)
	}
	n := onDisk()
	e.persist.writeMu[smsIdx].Unlock()
	if n != 0 {
		t.Fatalf("the refused code is still on disk (%d codes)", n)
	}
}

// TestAppEnrollmentCodesAreLimitedPerPhone: each code tells every other
// phone, so one phone may make at most 5 an hour (rate_limited with a
// retry time); another phone keeps its own allowance.
func TestAppEnrollmentCodesAreLimitedPerPhone(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, _, android := env.enrollPhones(t)
	e := env.eng
	newCode := func(actor contract.DeviceID) *APIError {
		_, apiErr := e.CreateAppEnrollmentCode(actor, contract.AppEnrollmentCodeRequest{DeviceName: "New phone"})
		return apiErr
	}
	for i := 0; i < 5; i++ {
		if apiErr := newCode(android); apiErr != nil {
			t.Fatalf("code %d: %+v", i+1, apiErr)
		}
		clock.Add(time.Minute)
	}
	env.phoneNotices()
	apiErr := newCode(android)
	if apiErr == nil || apiErr.Code != contract.ErrRateLimited || apiErr.RetryAfter != 55*60 {
		t.Fatalf("the sixth code: %+v", apiErr)
	}
	env.expectNotices("refused", map[contract.DeviceID][]contract.ServerChange{})
	if apiErr := newCode(iosAlert); apiErr != nil {
		t.Fatalf("another phone: %+v", apiErr)
	}
	clock.Add(55 * time.Minute)
	if apiErr := newCode(android); apiErr != nil {
		t.Fatalf("an hour after the first: %+v", apiErr)
	}
}
