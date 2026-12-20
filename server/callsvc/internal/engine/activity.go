package engine

import (
	"context"
	"errors"
	"slices"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// The activity log (GET /v1/activity), the recorded backups (GET
// /v1/backups) and restarts from the apps (POST /v1/server/restart). The
// log lives in activity.json (store.DomainActivity) and holds fixed words,
// phone names and versions only: never a number, text, transcript, token
// or code.

// gatewayVersionInterval is how often the engine looks for a new Link
// Gateway version on the paired Pixel (gateway_updated).
const gatewayVersionInterval = time.Minute

// asteriskRestartTimeout bounds `core restart gracefully`, which answers
// once Asterisk restarts: when its last channel is gone. Asterisk refuses
// new calls while it waits, so when the wait runs out the engine sends
// `core abort shutdown` (bounded by asteriskAbortTimeout) to open the line
// again. Variables for tests.
var (
	asteriskRestartTimeout = 30 * time.Second
	asteriskAbortTimeout   = 10 * time.Second
)

// restartNoticeWait is the longest the call service waits, after
// RestartDelay, for the server_restart notice to the other phones to be
// delivered before it shuts down. A variable for tests.
var restartNoticeWait = 3 * time.Second

// restartRetryAfter is the retry_after_s of a call or text refused while a
// restart is under way (restartUnderWayLocked).
const restartRetryAfter = 5 * time.Second

// recordActivityLocked adds ev to the log at now and marks the log for the
// next save; the caller saves (saveAsyncLocked or persistLocked). Callers
// record only after the change itself is saved, so a rolled-back change
// leaves no event. An event that isn't valid (a name or version Link would
// not show) is logged and dropped.
func (e *Engine) recordActivityLocked(ev contract.ActivityEvent) {
	if ev.At.IsZero() {
		ev.At = e.nowSec()
	}
	ev.At = ev.At.UTC().Truncate(time.Second)
	ev.ID = contract.ActivityID(e.state.Activity.NextID + 1)
	if fe := ev.Validate(); fe != nil {
		e.log.Warn("activity event not recorded", "kind", string(ev.Kind), "field", fe.Field)
		return
	}
	stored := e.state.Activity.Add(ev)
	e.markDirtyLocked(store.DomainActivity)
	e.log.Info("activity recorded", "kind", string(stored.Kind), "activity_id", stored.ID)
}

// RecordActivity adds one event to the log and saves it in the background.
// For other parts of the service, such as a Gateway command; the kind
// must be one of contract.AllActivityKinds with its fields.
func (e *Engine) RecordActivity(ev contract.ActivityEvent) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.recordActivityLocked(ev)
	e.saveAsyncLocked("RecordActivity", store.DomainActivity)
}

// Activity is GET /v1/activity: one page, newest first.
func (e *Engine) Activity(q contract.ActivityQuery) contract.ActivityResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()
	events, more := e.state.Activity.Page(q.Limit, q.Before)
	return contract.ActivityResponse{Events: events, More: more}
}

// ---------------------------------------------------------------------------
// Backups

// Backups is GET /v1/backups.
func (e *Engine) Backups() contract.BackupsResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.state.Activity.BackupsResponse()
}

// RecordBackup records one backup of the container (the admin socket's
// POST /admin/v1/backups, from the Proxmox vzdump hook) with its
// backup_ok or backup_failed event, written before it answers.
func (e *Engine) RecordBackup(req contract.AdminRecordBackupRequest) (contract.Backup, *APIError) {
	b, err := req.Backup(e.now())
	if err != nil {
		return contract.Backup{}, apiErr(contract.ErrInvalidField, err.Error())
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	prev := cloneActivity(e.state.Activity)
	e.state.Activity.AddBackup(b)
	kind := contract.ActivityBackupOK
	if b.Outcome == contract.BackupFailed {
		kind = contract.ActivityBackupFailed
	}
	e.recordActivityLocked(contract.ActivityEvent{Kind: kind, Outcome: contract.ActivityOutcome(b.Outcome)})
	if err := e.persistLocked("RecordBackup", store.DomainActivity); err != nil {
		e.state.Activity = prev
		return contract.Backup{}, apiErr(contract.ErrInternal, "failed to save the backup")
	}
	e.log.Info("backup recorded", "outcome", string(b.Outcome), "at", b.At, "size_bytes", b.SizeBytes, "duration_s", b.DurationS)
	return b, nil
}

// cloneActivity copies the log for a rollback.
func cloneActivity(l store.ActivityLog) store.ActivityLog {
	l.Events = slices.Clone(l.Events)
	l.Backups = slices.Clone(l.Backups)
	if l.LastOKBackup != nil {
		b := *l.LastOKBackup
		l.LastOKBackup = &b
	}
	if l.LastRestartAt != nil {
		t := *l.LastRestartAt
		l.LastRestartAt = &t
	}
	return l
}

// ---------------------------------------------------------------------------
// Restarts

// RestartServer is POST /v1/server/restart from the app of actor.
// The app checks the phone's fingerprint or screen lock first. It is refused while
// the line is busy (409 calls_active): a call, a call being set up, a
// Gateway test call, a receptionist self-test, a channel still being hung
// up, or a text being sent; and within contract.RestartMinInterval of the
// last accepted restart (429 restart_too_soon). Accepted, it records
// server_restart, tells the other enabled phones (server_restart) and then
// restarts: the call service shuts down gracefully
// contract.RestartCallServiceDelay after the answer, once that notice is
// delivered or restartNoticeWait has passed (systemd starts it again);
// Asterisk restarts gracefully at once. From then on until the
// restart is done, calls and texts from the phones are refused
// (restartUnderWayLocked).
func (e *Engine) RestartServer(actor contract.DeviceID, req contract.RestartRequest) (contract.RestartResponse, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.RestartResponse{}, fieldAPIErr(fe.Code, fe.Field, "target must be callsvc or asterisk")
	}
	restart := e.restarterFor(req.Target)
	now := e.nowSec()
	e.mu.Lock()
	if apiErr := e.actingLocked(actor); apiErr != nil {
		e.mu.Unlock()
		return contract.RestartResponse{}, apiErr
	}
	if restart == nil {
		e.mu.Unlock()
		e.log.Warn("restart refused: this service can't restart it", "device_id", actor, "target", string(req.Target))
		return contract.RestartResponse{}, apiErr(contract.ErrInternal, "this service can't restart "+string(req.Target))
	}
	if c := e.activeCallLocked(); c != nil {
		e.mu.Unlock()
		e.log.Info("restart refused: a call is active", "device_id", actor, "target", string(req.Target), "call_id", c.ID)
		return contract.RestartResponse{}, apiErr(contract.ErrCallsActive, "a call is active: restart when the line is idle")
	}
	if e.lineBusyLocked() || e.state.Sending != nil {
		e.mu.Unlock()
		e.log.Info("restart refused: the line is busy", "device_id", actor, "target", string(req.Target),
			"mobile_work", e.mobileWork, "self_test", e.selfTesting, "test_call", e.gwCheck != nil, "sending_text", e.state.Sending != nil)
		return contract.RestartResponse{}, apiErr(contract.ErrCallsActive, "the line is busy: restart when it is idle")
	}
	if last := e.state.Activity.LastRestartAt; last != nil {
		if wait := last.Add(contract.RestartMinInterval).Sub(now); wait > 0 {
			e.mu.Unlock()
			e.log.Info("restart refused: too soon after the last one", "device_id", actor, "target", string(req.Target))
			return contract.RestartResponse{}, retryAPIErr(contract.ErrRestartTooSoon, "a restart was asked for less than a minute ago", wait)
		}
	}
	prev := cloneActivity(e.state.Activity)
	e.state.Activity.LastRestartAt = &now
	e.recordActivityLocked(contract.ActivityEvent{At: now, Kind: contract.ActivityServerRestart, Target: req.Target, By: e.deviceNameLocked(actor)})
	if err := e.persistLocked("RestartServer", store.DomainActivity); err != nil {
		e.state.Activity = prev
		e.mu.Unlock()
		return contract.RestartResponse{}, apiErr(contract.ErrInternal, "failed to save the restart")
	}
	targets := e.phoneNoticeTargetsLocked(actor, nil)
	// Under the same lock as the checks above: no call or text starts now.
	e.restarting = req.Target
	e.mu.Unlock()

	e.log.Warn("restart requested from an app", "device_id", actor, "target", string(req.Target))
	var noticed <-chan struct{}
	if req.Target == contract.RestartCallService {
		// Its own deadline, not the engine's context: the shutdown cancels that.
		noticed = e.sendNoticeBefore(actor, contract.ServerChangeServerRestart, targets, now, e.restartDelay()+restartNoticeWait)
	} else {
		e.sendPhoneNotice(actor, contract.ServerChangeServerRestart, targets, now)
	}
	restart(noticed)
	return contract.RestartResponse{Target: req.Target, At: now}, nil
}

// restartDelay is how long after its answer the call service starts its
// own restart.
func (e *Engine) restartDelay() time.Duration {
	if d := e.cfg.RestartDelay; d > 0 {
		return d
	}
	return contract.RestartCallServiceDelay
}

// restarterFor is what starts the restart of target once the request is
// accepted, nil when this service has no way to. The call service waits,
// after its delay, up to restartNoticeWait more for noticed (the
// server_restart notice delivered) before it shuts down; the answer never
// waits for it.
func (e *Engine) restarterFor(target contract.RestartTarget) func(noticed <-chan struct{}) {
	switch target {
	case contract.RestartCallService:
		if fn := e.cfg.RestartCallService; fn != nil {
			return func(noticed <-chan struct{}) {
				time.AfterFunc(e.restartDelay(), func() {
					if noticed != nil {
						wait := time.NewTimer(restartNoticeWait)
						select {
						case <-noticed:
						case <-wait.C:
							e.log.Warn("restarting before the restart notice reached every phone")
						}
						wait.Stop()
					}
					fn()
				})
			}
		}
	case contract.RestartAsterisk:
		if fn := e.cfg.RestartAsterisk; fn != nil {
			return func(<-chan struct{}) { go e.restartAsterisk(fn) }
		}
	}
	return nil
}

// restartAsterisk runs `core restart gracefully` for up to
// asteriskRestartTimeout. It answers when Asterisk restarts; until then
// Asterisk refuses new calls. When it doesn't answer in time (a channel
// is still up) or fails, the engine sends `core abort shutdown` so the
// line can't stay closed, and logs the outcome: restarting, aborted or
// abort_failed. Calls and texts from the phones are let through again
// once it is done.
func (e *Engine) restartAsterisk(fn func(context.Context) error) {
	defer func() {
		e.mu.Lock()
		if e.restarting == contract.RestartAsterisk {
			e.restarting = ""
		}
		e.mu.Unlock()
	}()
	ctx, cancel := context.WithTimeout(context.Background(), asteriskRestartTimeout)
	err := fn(ctx)
	cancel()
	if err == nil {
		e.log.Info("asterisk restarting gracefully", "outcome", "restarting")
		return
	}
	timedOut := errors.Is(err, context.DeadlineExceeded)
	e.log.Warn("asterisk restart did not happen; reopening the line", "timed_out", timedOut, "error", err)
	abort := e.cfg.AbortAsteriskRestart
	if abort == nil {
		e.log.Error("asterisk restart: no way to abort it; asterisk may refuse new calls until its channels end", "outcome", "abort_failed")
		return
	}
	actx, acancel := context.WithTimeout(context.Background(), asteriskAbortTimeout)
	defer acancel()
	if err := abort(actx); err != nil {
		e.log.Error("asterisk restart abort failed; asterisk may refuse new calls until its channels end", "outcome", "abort_failed", "error", err)
		return
	}
	e.log.Warn("asterisk restart aborted; asterisk takes calls again", "outcome", "aborted", "timed_out", timedOut)
}

// restartUnderWayLocked refuses a call or text from a phone while a
// restart is accepted and not done: 503 with code (service_unavailable for
// a call, sms_unavailable for a text) and retry_after_s. nil otherwise.
func (e *Engine) restartUnderWayLocked(code contract.ErrorCode) *APIError {
	if e.restarting == "" {
		return nil
	}
	return retryAPIErr(code, "a restart of "+string(e.restarting)+" is under way", restartRetryAfter)
}

// ---------------------------------------------------------------------------
// The Link Gateway's version

// watchGatewayVersion looks for a new Link Gateway version on the paired
// Pixel every gatewayVersionInterval until Close.
func (e *Engine) watchGatewayVersion() {
	defer e.wg.Done()
	t := time.NewTicker(gatewayVersionInterval)
	defer t.Stop()
	for {
		select {
		case <-e.baseCtx.Done():
			return
		case <-t.C:
			e.checkGatewayVersion()
		}
	}
}

// checkGatewayVersion records gateway_updated when the paired Pixel runs
// another Link Gateway version than the one last seen. The first version
// ever seen is remembered without an event; no Gateway (an empty version)
// changes nothing.
func (e *Engine) checkGatewayVersion() {
	if e.cfg.GatewayVersion == nil {
		return
	}
	v := e.cfg.GatewayVersion() // outside e.mu: the Gateway listener has its own lock
	if v == "" || !contract.GatewayAppVersion(v) {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	prev := e.state.Activity.GatewayVersion
	if prev == v {
		return
	}
	e.state.Activity.GatewayVersion = v
	e.markDirtyLocked(store.DomainActivity)
	if prev != "" {
		e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityGatewayUpdated, Version: v, PreviousVersion: prev})
		e.log.Info("link gateway updated", "version", v, "previous_version", prev)
	}
	e.saveAsyncLocked("checkGatewayVersion", store.DomainActivity)
}
