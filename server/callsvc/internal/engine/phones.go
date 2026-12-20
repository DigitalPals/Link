package engine

import (
	"context"
	"sort"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Phones: the apps manage the enrolled phones (section 4.13). Every
// enabled phone may list, rename, disable, enable and remove the others;
// making a code to add a phone needs the home LAN, which the device API
// checks before it calls CreateAppEnrollmentCode.
//
// No lock-out. Each change checks the acting phone again under e.mu, in
// the same critical section as the change (actingLocked): a phone disabled
// or removed after its request was authenticated changes nothing. A phone
// never disables or removes itself here (device_self): DELETE
// /v1/devices/self signs it out, and the admin socket recovers.

// deviceSelfMessage is the message of the 409 device_self answer (fixture
// error_device_self.json).
const deviceSelfMessage = "this is the phone you are using: disable or remove it from another phone"

// ListPhones is GET /v1/devices: every phone that isn't removed, oldest
// first, with this_device for the one that asks.
func (e *Engine) ListPhones(deviceID contract.DeviceID) contract.DevicesResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()
	devices := make([]*store.Device, 0, len(e.state.Devices))
	for _, d := range e.state.Devices {
		if !d.Revoked {
			devices = append(devices, d)
		}
	}
	sort.Slice(devices, func(i, j int) bool {
		if devices[i].CreatedAt.Equal(devices[j].CreatedAt) {
			return devices[i].ID < devices[j].ID
		}
		return devices[i].CreatedAt.Before(devices[j].CreatedAt)
	})
	out := contract.DevicesResponse{Devices: make([]contract.PhoneView, 0, len(devices))}
	for _, d := range devices {
		out.Devices = append(out.Devices, e.phoneViewLocked(d, deviceID))
	}
	return out
}

func (e *Engine) phoneViewLocked(d *store.Device, asking contract.DeviceID) contract.PhoneView {
	return contract.PhoneView{
		DeviceID: d.ID, Name: d.Name, Platform: d.Platform, Enabled: d.Enabled, AppVersion: d.AppVersion,
		PushReady: d.Enabled && e.pushReadyLocked(d), ThisDevice: d.ID == asking,
		CreatedAt: d.CreatedAt, LastSeenAt: d.LastSeen(),
	}
}

// actingLocked checks the acting phone again under e.mu: it must still be
// enrolled and enabled. AuthenticateDevice checked it, but another phone or
// the admin may have disabled or removed it since.
func (e *Engine) actingLocked(actor contract.DeviceID) *APIError {
	d := e.state.Devices[actor]
	switch {
	case d == nil || d.Revoked:
		return apiErr(contract.ErrUnauthorized, "invalid or revoked device token")
	case !d.Enabled:
		return apiErr(contract.ErrDeviceDisabled, "this device is disabled")
	}
	return nil
}

// UpdatePhone is PATCH /v1/devices/{device_id} from the app of actor:
// rename, disable or enable a phone. Disabling has the admin's effect
// (AdminUpdateDevice). A change that changed the switch tells every
// enabled phone except actor, and phone_disabled also reaches the phone
// it is about, at the push address it had before. A rename, or a request
// that changes nothing, sends no notice.
func (e *Engine) UpdatePhone(ctx context.Context, actor, target contract.DeviceID, req contract.UpdateDeviceRequest) (contract.PhoneView, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.PhoneView{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	now := e.now()
	e.mu.Lock()
	if apiErr := e.actingLocked(actor); apiErr != nil {
		e.mu.Unlock()
		return contract.PhoneView{}, apiErr
	}
	d := e.state.Devices[target]
	if d == nil || d.Revoked {
		e.mu.Unlock()
		return contract.PhoneView{}, apiErr(contract.ErrNotFound, "device not found")
	}
	if target == actor && req.Enabled != nil && !*req.Enabled {
		e.mu.Unlock()
		e.log.Info("phone change refused: the acting phone itself", "device_id", actor)
		return contract.PhoneView{}, apiErr(contract.ErrDeviceSelf, deviceSelfMessage)
	}
	// The push address before the change: a disabled phone is told too.
	before := *d
	wasEnabled := d.Enabled
	by := e.deviceNameLocked(actor)
	upd, apiErr := e.updateDeviceLocked(d, req.Enabled, req.Name, "UpdatePhone")
	if apiErr != nil {
		e.mu.Unlock()
		e.log.Info("phone change refused", "device_id", actor, "target_device_id", target, "code", apiErr.Code)
		return contract.PhoneView{}, apiErr
	}
	view := e.phoneViewLocked(d, actor)
	if !upd.changed {
		e.mu.Unlock()
		return view, nil
	}
	e.recordPhoneUpdateLocked(by, before.Name, wasEnabled, d)
	var notice contract.ServerChange
	var targets []contract.PushTarget
	switch {
	case wasEnabled && !d.Enabled:
		notice = contract.ServerChangePhoneDisabled
		targets = e.phoneNoticeTargetsLocked(actor, &before)
	case !wasEnabled && d.Enabled:
		notice = contract.ServerChangePhoneEnabled
		targets = e.phoneNoticeTargetsLocked(actor, nil)
	}
	devView := d.View()
	ariConnected := e.ariConnected
	e.mu.Unlock()

	e.finishDeviceUpdate(ctx, target, devView, upd, ariConnected)
	e.log.Info("phone changed", "device_id", actor, "target_device_id", target, "enabled", view.Enabled,
		"renamed", before.Name != view.Name)
	if notice != "" {
		e.sendPhoneNotice(actor, notice, targets, now)
	}
	return view, nil
}

// RemovePhone is POST /v1/devices/{device_id}/revoke from the app of
// actor: it has the effect of DELETE /v1/devices/self on that phone. A
// phone that is already removed answers nil (204) again with no notice,
// never 401: a 401 would sign the acting phone out. Removing tells every
// enabled phone except actor, and the removed phone at the push address it
// had before.
func (e *Engine) RemovePhone(ctx context.Context, actor, target contract.DeviceID) *APIError {
	now := e.now()
	e.mu.Lock()
	if apiErr := e.actingLocked(actor); apiErr != nil {
		e.mu.Unlock()
		return apiErr
	}
	d := e.state.Devices[target]
	switch {
	case d == nil:
		e.mu.Unlock()
		return apiErr(contract.ErrNotFound, "device not found")
	case target == actor:
		e.mu.Unlock()
		e.log.Info("phone removal refused: the acting phone itself", "device_id", actor)
		return apiErr(contract.ErrDeviceSelf, deviceSelfMessage)
	case d.Revoked:
		e.mu.Unlock()
		return nil
	}
	before := *d
	fx := e.revokeDeviceLocked(d)
	targets := e.phoneNoticeTargetsLocked(actor, &before)
	e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneRemoved, Phone: before.Name, By: e.deviceNameLocked(actor)})
	e.saveAsyncLocked("RemovePhone", store.DomainActivity)
	ariConnected := e.ariConnected
	e.mu.Unlock()

	e.finishRevoke(ctx, target, ariConnected, fx)
	e.log.Info("phone removed", "device_id", actor, "target_device_id", target)
	e.sendPhoneNotice(actor, contract.ServerChangePhoneRemoved, targets, now)
	return nil
}

// CreateAppEnrollmentCode is POST /v1/enrollment-codes from the app of
// actor, which the device API has found on the home LAN: a one-time code
// for contract.AppEnrollmentCodeTTL that records actor as its issuer. It
// replaces any open code made in an app (the admin's codes stay), and
// tells the other enabled phones (enrollment_code_created). A phone may
// make contract.AppEnrollmentCodesPerDevice (rate_limited past it).
func (e *Engine) CreateAppEnrollmentCode(actor contract.DeviceID, req contract.AppEnrollmentCodeRequest) (contract.CreateEnrollmentCodeResponse, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.CreateEnrollmentCodeResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	now := e.nowSec()
	rawCode := contract.NewEnrollmentCode()
	expiresAt := now.Add(contract.AppEnrollmentCodeTTL)
	uri, err := contract.BuildEnrollURI(contract.EnrollInfo{APIBaseURL: e.cfg.APIBaseURL, Code: rawCode, SPKIPin: e.cfg.SPKIPin})
	if err != nil {
		return contract.CreateEnrollmentCodeResponse{}, apiErr(contract.ErrInternal, "failed to build enrollment uri")
	}

	e.mu.Lock()
	if apiErr := e.actingLocked(actor); apiErr != nil {
		e.mu.Unlock()
		return contract.CreateEnrollmentCodeResponse{}, apiErr
	}
	if e.state.Pairing.HasPIN() {
		e.mu.Unlock()
		return contract.CreateEnrollmentCodeResponse{}, apiErr(contract.ErrForbidden, "add phones with the pairing PIN")
	}
	// Each code tells every other phone: a few an hour per phone.
	bucket := "app_codes:dev:" + string(actor)
	if ok, retry := e.limiter.Check(bucket, contract.AppEnrollmentCodesPerDevice, now); !ok {
		e.mu.Unlock()
		return contract.CreateEnrollmentCodeResponse{}, retryAPIErr(contract.ErrRateLimited, "too many enrollment codes from this phone; retry later", retry)
	}
	e.limiter.Record(bucket, contract.AppEnrollmentCodesPerDevice, now)
	e.pruneLocked(now)
	prev := e.state.EnrollmentCodes
	kept := make([]*store.EnrollmentCode, 0, len(prev)+1)
	for _, ec := range prev {
		if ec.Issuer == "" {
			kept = append(kept, ec)
		}
	}
	e.state.EnrollmentCodes = append(kept, &store.EnrollmentCode{
		CodeHash:   contract.HashSecret(rawCode),
		DeviceName: req.DeviceName,
		CreatedAt:  now,
		ExpiresAt:  expiresAt,
		Issuer:     actor,
	})
	if err := e.persistLocked("CreateAppEnrollmentCode", store.DomainState); err != nil {
		e.state.EnrollmentCodes = prev
		e.mu.Unlock()
		return contract.CreateEnrollmentCodeResponse{}, apiErr(contract.ErrInternal, "failed to save state")
	}
	targets := e.phoneNoticeTargetsLocked(actor, nil)
	e.mu.Unlock()

	e.log.Info("app enrollment code created", "device_id", actor, "replaced", len(prev)-len(kept), "expires_at", expiresAt)
	e.sendPhoneNotice(actor, contract.ServerChangeEnrollmentCodeCreated, targets, now)
	return contract.CreateEnrollmentCodeResponse{
		Code:      contract.FormatEnrollmentCode(rawCode),
		EnrollURI: uri,
		ExpiresAt: expiresAt,
	}, nil
}

// issuerActiveLocked reports whether the phone that made an app code can
// still vouch for it: enrolled and enabled.
func (e *Engine) issuerActiveLocked(issuer contract.DeviceID) bool {
	d := e.state.Devices[issuer]
	return d != nil && !d.Revoked && d.Enabled
}

// dropAppCodesLocked deletes the open codes issuer made in an app: they
// die with their issuer being disabled or removed, and stay dead when it
// is enabled again. The caller saves the state.
func (e *Engine) dropAppCodesLocked(issuer contract.DeviceID) {
	kept := e.state.EnrollmentCodes[:0:0]
	for _, ec := range e.state.EnrollmentCodes {
		if ec.Issuer != issuer {
			kept = append(kept, ec)
		}
	}
	e.state.EnrollmentCodes = kept
}

// recordPhoneUpdateLocked records what a saved device update changed in
// the activity log: phone_disabled or phone_enabled for the switch, and
// phone_renamed (with the new name) for a new name. by is the acting
// phone's name, "" for the admin socket.
func (e *Engine) recordPhoneUpdateLocked(by, oldName string, wasEnabled bool, d *store.Device) {
	switch {
	case wasEnabled && !d.Enabled:
		e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneDisabled, Phone: d.Name, By: by})
	case !wasEnabled && d.Enabled:
		e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneEnabled, Phone: d.Name, By: by})
	}
	if d.Name != oldName {
		e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneRenamed, Phone: d.Name, By: by})
	}
	e.saveAsyncLocked("phone activity", store.DomainActivity)
}

// phoneNoticeTargetsLocked lists the push addresses of a phone notice:
// every enabled phone except skip, plus about (the phone a disable or a
// removal is about, as it was before the change) when it isn't one of
// them.
func (e *Engine) phoneNoticeTargetsLocked(skip contract.DeviceID, about *store.Device) []contract.PushTarget {
	devs := make([]*store.Device, 0, len(e.state.Devices)+1)
	for _, d := range e.enabledDevicesLocked() {
		if d.ID != skip && (about == nil || d.ID != about.ID) {
			devs = append(devs, d)
		}
	}
	if about != nil && about.ID != skip {
		devs = append(devs, about)
	}
	return notifyTargets(devs, contract.PushServerChanged)
}

// sendPhoneNotice sends a phone notice (fixed texts, no names) to targets,
// without waiting for delivery, and logs it with the acting phone's id.
func (e *Engine) sendPhoneNotice(actor contract.DeviceID, change contract.ServerChange, targets []contract.PushTarget, now time.Time) {
	e.log.Info("phones changed; alerting the phones", "device_id", actor,
		"server_change", string(change), "push_targets", len(targets))
	msg := contract.NewServerChangedPush(change, now)
	for _, target := range targets {
		e.push.Enqueue(e.baseCtx, target, msg, nil)
	}
}

// sendNoticeBefore sends a phone notice as sendPhoneNotice does, but with
// its own context of at most bound instead of the engine's, so a shutdown
// right after it (Close) doesn't stop it. The channel closes once every
// delivery is over, or bound has passed.
func (e *Engine) sendNoticeBefore(actor contract.DeviceID, change contract.ServerChange, targets []contract.PushTarget, now time.Time, bound time.Duration) <-chan struct{} {
	e.log.Info("phones changed; alerting the phones", "device_id", actor,
		"server_change", string(change), "push_targets", len(targets))
	msg := contract.NewServerChangedPush(change, now)
	ctx, cancel := context.WithTimeout(context.Background(), bound)
	var wg sync.WaitGroup
	for _, target := range targets {
		wg.Add(1)
		if !e.push.EnqueueThen(ctx, target, msg, wg.Done) {
			wg.Done()
		}
	}
	done := make(chan struct{})
	go func() {
		wg.Wait()
		cancel()
		close(done)
	}()
	return done
}
