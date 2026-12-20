package engine

import (
	"context"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestPairingRequiresEnabledOwnerAndAnnouncesJoin(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 17, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iphone, old, android := env.enrollPhones(t)
	e := env.eng
	ctx := context.Background()
	set := contract.PairingPINRequest{PIN: "012345"}
	if _, err := e.UpdatePhone(ctx, iphone, old, contract.UpdateDeviceRequest{Enabled: ptr(false)}); err != nil {
		t.Fatal(err)
	}
	if err := e.SetPairingPIN(old, set); err == nil || err.Code != contract.ErrDeviceDisabled {
		t.Fatal("disabled phone could set PIN")
	}
	if err := e.RemovePhone(ctx, iphone, old); err != nil {
		t.Fatal(err)
	}
	if err := e.SetPairingPIN(old, set); err == nil || err.Code != contract.ErrUnauthorized {
		t.Fatal("removed phone could set PIN")
	}
	env.phoneNotices()
	clock.Add(time.Second) // A distinct phone_added delivery ID from the fixture enrollments.
	if err := e.SetPairingPIN(iphone, set); err != nil {
		t.Fatal(err)
	}
	if err := e.SetPairingPIN(android, set); err == nil || err.Code != contract.ErrForbidden {
		t.Fatal("second phone could replace PIN without current PIN")
	}

	req := contract.PairingRequest{Mode: contract.PairingJoin, PIN: set.PIN, Platform: contract.PlatformAndroid, DeviceName: "New phone", AppVersion: "1.0", Push: &contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-test-phone"}}
	if _, err := e.PairPhone(ctx, req); err != nil {
		t.Fatal(err)
	}
	env.expectNotices("joined with PIN", map[contract.DeviceID][]contract.ServerChange{
		iphone: {contract.ServerChangePhoneAdded}, android: {contract.ServerChangePhoneAdded},
	})
}

func TestPairingDailyLimitOutlastsShortWindow(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 17, 12, 0, 0, 0, time.UTC)}
	e := newLineEnv(t, t.TempDir(), nil, clock).eng
	// Four groups of attempts spaced far enough apart for the short
	// window to expire. Avoid doing 20 expensive hashes in this test.
	for range 4 {
		for range 5 {
			e.limiter.Record(pairingBucket, contract.PairingFailures, e.now())
		}
		clock.Add(time.Hour)
	}
	p := newPairingPIN("012345")
	if err := e.checkPairingPIN(p, "012345"); err == nil || err.Code != contract.ErrRateLimited {
		t.Fatal("daily limit was lost when the short window expired")
	}
	clock.Add(20*time.Hour + time.Second)
	if err := e.checkPairingPIN(p, "012345"); err != nil {
		t.Fatal("daily limit didn't expire")
	}
}
