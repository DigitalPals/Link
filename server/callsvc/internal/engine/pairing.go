package engine

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"slices"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"golang.org/x/crypto/argon2"
)

const pairingBucket = "pairing:failures"

func (e *Engine) PairingStatus() contract.PairingStatus {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return contract.PairingStatus{Mode: e.pairingModeLocked()}
}

func (e *Engine) pairingModeLocked() contract.PairingMode {
	p := e.state.Pairing
	if p.HasPIN() {
		return contract.PairingJoin
	}
	now := e.now()
	if len(e.state.Devices) == 0 && now.Before(p.SetupUntil) && !now.Before(p.SetupUntil.Add(-contract.PairingSetupWindow)) {
		return contract.PairingSetup
	}
	return contract.PairingLocked
}

// RFC 9106's second recommended Argon2id profile. Only one hash can
// run at a time and the engine lock is never held while it runs.
func pairingDigest(pin string, salt []byte) []byte {
	return argon2.IDKey([]byte(pin), salt, 3, 64*1024, 4, 32)
}

func newPairingPIN(pin string) store.Pairing {
	salt := make([]byte, 16)
	rand.Read(salt)
	return store.Pairing{Salt: salt, Digest: pairingDigest(pin, salt)}
}

func pairingDenied() *APIError {
	return apiErr(contract.ErrForbidden, "pairing not accepted")
}

func pairingBusy() *APIError {
	return retryAPIErr(contract.ErrRateLimited, "pairing busy; retry later", time.Second)
}

// Caller holds pairingMu across the check and commit. PIN changes cannot
// race a join. Even phones trying from different addresses share one budget.
func (e *Engine) checkPairingPIN(p store.Pairing, pin string) *APIError {
	if ok, retry := e.limiter.Check(pairingBucket, contract.PairingFailures, e.now()); !ok {
		return retryAPIErr(contract.ErrRateLimited, "too many attempts; retry later", retry)
	}
	if len(p.Salt) == 16 && len(p.Digest) == 32 && subtle.ConstantTimeCompare(p.Digest, pairingDigest(pin, p.Salt)) == 1 {
		return nil
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.limiter.Record(pairingBucket, contract.PairingFailures, e.now())
	if err := e.persistLocked("pairing refused", store.DomainState); err != nil {
		return apiErr(contract.ErrInternal, "failed to save state")
	}
	return pairingDenied()
}

// PairPhone only runs after the device API's home network check.
func (e *Engine) PairPhone(ctx context.Context, req contract.PairingRequest) (contract.EnrollResponse, *APIError) {
	var empty contract.EnrollResponse
	if fe := req.Validate(); fe != nil {
		return empty, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if !e.pairingMu.TryLock() {
		return empty, pairingBusy()
	}
	defer e.pairingMu.Unlock()

	e.mu.RLock()
	mode, p := e.pairingModeLocked(), e.state.Pairing
	full := e.enabledDeviceCountLocked() >= contract.MaxEnabledDevices
	e.mu.RUnlock()
	if mode != req.Mode {
		return empty, pairingDenied()
	}
	if full {
		return empty, apiErr(contract.ErrDeviceLimit, "maximum number of enabled devices reached")
	}

	var firstPIN *store.Pairing
	if mode == contract.PairingSetup {
		fresh := newPairingPIN(req.PIN)
		firstPIN = &fresh
	} else if err := e.checkPairingPIN(p, req.PIN); err != nil {
		return empty, err
	}

	// A code may have been used or the setup window may have ended
	// during hashing. Check again in the same step as enrollment.
	e.mu.Lock()
	if e.pairingModeLocked() != mode || ctx.Err() != nil {
		e.mu.Unlock()
		return empty, pairingDenied()
	}
	return e.addPhoneLocked(ctx, req.Device(), "", e.now(), firstPIN)
}

// SetPairingPIN lets an already enrolled owner adopt PIN pairing without
// touching any device credential. Later changes require the current PIN.
func (e *Engine) SetPairingPIN(actor contract.DeviceID, req contract.PairingPINRequest) *APIError {
	if fe := req.Validate(); fe != nil {
		return fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if !e.pairingMu.TryLock() {
		return pairingBusy()
	}
	defer e.pairingMu.Unlock()

	e.mu.RLock()
	previous, actorErr := e.state.Pairing, e.actingLocked(actor)
	e.mu.RUnlock()
	if actorErr != nil {
		return actorErr
	}
	if previous.HasPIN() != (req.CurrentPIN != "") {
		return pairingDenied()
	}
	if previous.HasPIN() {
		if err := e.checkPairingPIN(previous, req.CurrentPIN); err != nil {
			return err
		}
	}
	next := newPairingPIN(req.PIN)
	e.mu.Lock()
	defer e.mu.Unlock()
	if err := e.actingLocked(actor); err != nil {
		return err
	}
	// Invalidate outstanding app invitations. Root-only recovery codes
	// retain their existing expiry and one-use semantics.
	codes := e.state.EnrollmentCodes
	e.state.EnrollmentCodes = slices.DeleteFunc(slices.Clone(codes), func(c *store.EnrollmentCode) bool { return c.Issuer != "" })
	e.state.Pairing = next
	if err := e.persistLocked("set pairing PIN", store.DomainState); err != nil {
		e.state.Pairing = previous
		e.state.EnrollmentCodes = codes
		return apiErr(contract.ErrInternal, "failed to save state")
	}
	e.log.Info("pairing PIN changed", "device_id", actor)
	return nil
}

// AdminResetPairingPIN is only reachable on the root-owned admin socket.
// Wait for a concurrent PIN operation before clearing the verifier. A zero
// deadline keeps setup closed even if every phone has been removed.
func (e *Engine) AdminResetPairingPIN() *APIError {
	e.pairingMu.Lock()
	defer e.pairingMu.Unlock()
	e.mu.Lock()
	defer e.mu.Unlock()

	previous := e.state.Pairing
	e.state.Pairing = store.Pairing{}
	if err := e.persistLocked("reset pairing PIN", store.DomainState); err != nil {
		e.state.Pairing = previous
		return apiErr(contract.ErrInternal, "failed to save state")
	}
	e.log.Info("pairing PIN reset by administrator")
	return nil
}
