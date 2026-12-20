package engine

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

const smsSyncPersistInterval = 5 * time.Minute

// An SMS provider can signal after durably saving an incoming receipt so the
// poller imports it immediately instead of waiting for the next periodic tick.
// Multiple receipts coalesce into one signal; periodic polling stays as fallback.
type smsIncomingNotifier interface {
	IncomingReady() <-chan struct{}
}

var _ smsIncomingNotifier = (*gateway.Texts)(nil)

// drainSignal consumes any queued wakeups before a sync reads the provider so
// a burst coalesces into one sync, while any signal sent after this point stays
// queued for a follow-up sync. Returns false if ch is nil or closed.
func drainSignal(ch <-chan struct{}) bool {
	if ch == nil {
		return false
	}
	for {
		select {
		case _, ok := <-ch:
			if !ok {
				return false
			}
		default:
			return true
		}
	}
}

func (e *Engine) pollSMS(ctx context.Context, incoming *<-chan struct{}) {
	if ctx.Err() != nil {
		return
	}
	if err := acquireSem(ctx, e.smsJournalSem); err != nil {
		return
	}
	defer releaseSem(e.smsJournalSem)
	if !drainSignal(*incoming) {
		*incoming = nil
	}
	if ctx.Err() != nil {
		return
	}
	_, _ = e.syncSMS(ctx)
}

// StartSMSPoller launches the background inbox poller and reconciler when an
// SMS provider is configured. It exits when Engine.Close is called.
func (e *Engine) StartSMSPoller() {
	if e.sms == nil {
		return
	}
	var incoming <-chan struct{}
	if n, ok := e.sms.(smsIncomingNotifier); ok {
		incoming = n.IncomingReady()
	}
	e.wg.Add(1)
	go func() {
		defer e.wg.Done()
		// Initial poll shortly after start so the inbox is populated right away.
		e.pollSMS(e.baseCtx, &incoming)
		ticker := time.NewTicker(e.cfg.SMSPollInterval)
		defer ticker.Stop()
		for {
			select {
			case <-e.baseCtx.Done():
				return
			case _, ok := <-incoming:
				if !ok {
					incoming = nil
					continue
				}
				if e.baseCtx.Err() != nil {
					return
				}
				e.pollSMS(e.baseCtx, &incoming)
			case <-ticker.C:
				if e.baseCtx.Err() != nil {
					return
				}
				e.pollSMS(e.baseCtx, &incoming)
			}
		}
	}()
}

// ListSMSMessages returns one page of the shared SMS inbox (newest first),
// along with active firmware limits and provider status.
func (e *Engine) ListSMSMessages(q contract.SMSQuery) contract.SMSMessagesResponse {
	defer e.lockForRead()()

	limits := e.smsLimitsLocked()
	var lastSynced *time.Time
	if e.state.SMSLastSyncedAt != nil {
		t := e.state.SMSLastSyncedAt.UTC().Truncate(time.Second)
		lastSynced = &t
	}

	// The store is kept in the inbox order (newest first), so the page
	// after the cursor starts at a binary-searched index.
	recs := e.state.SMS
	start := 0
	if q.Before != nil {
		start = sort.Search(len(recs), func(i int) bool { return q.Before.After(recs[i].CreatedAt, recs[i].ID) })
	}
	end := start + max(q.Limit, 0)
	if end > len(recs) {
		end = len(recs)
	}
	out := make([]contract.SMSMessage, 0, end-start)
	for _, rec := range recs[start:end] {
		out = append(out, rec.View())
	}
	var nextBefore string
	if end < len(recs) && len(out) > 0 {
		last := out[len(out)-1]
		nextBefore = contract.SMSCursor{CreatedAt: last.CreatedAt, MessageID: last.MessageID}.String()
	}

	return contract.SMSMessagesResponse{
		Status:       e.smsStatus,
		Limits:       limits,
		LastSyncedAt: lastSynced,
		Messages:     out,
		NextBefore:   nextBefore,
	}
}

// GetSMSMessage returns a single SMS message from the shared store.
func (e *Engine) GetSMSMessage(id contract.MessageID) (contract.SMSMessageResponse, *APIError) {
	if !id.Valid() {
		return contract.SMSMessageResponse{}, apiErr(contract.ErrNotFound, "sms message not found")
	}
	e.mu.RLock()
	ix := e.state.CurrentSMSIndex()
	if ix == nil {
		// The index is rebuilt under the write lock (rare: right after the
		// store changed outside the engine's own updates).
		e.mu.RUnlock()
		e.mu.Lock()
		defer e.mu.Unlock()
		ix = e.state.SMSIndex()
	} else {
		defer e.mu.RUnlock()
	}
	rec := ix.ByID(id)
	if rec == nil {
		return contract.SMSMessageResponse{}, apiErr(contract.ErrNotFound, "sms message not found")
	}
	return contract.SMSMessageResponse{Message: rec.View()}, nil
}

// AdminListSMS returns SMS provider status and redacted message metadata (never
// message bodies or raw phone numbers).
func (e *Engine) AdminListSMS() contract.AdminSMSResponse {
	defer e.lockForRead()()

	var lastSynced *time.Time
	if e.state.SMSLastSyncedAt != nil {
		t := e.state.SMSLastSyncedAt.UTC().Truncate(time.Second)
		lastSynced = &t
	}
	out := make([]contract.AdminSMSView, 0, len(e.state.SMS))
	for _, rec := range e.state.SMS {
		out = append(out, rec.AdminView())
	}
	return contract.AdminSMSResponse{
		Status:       e.smsStatus,
		LastSyncedAt: lastSynced,
		Messages:     out,
	}
}

// SyncSMS polls the configured SMS provider, reconciles any pending outbound
// attempts, ingests and deduplicates new inbound messages, emits SSE events,
// and sends minimal sms.received pushes (zero body): FCM data to Android, an
// APNs alert to an iPhone with an alert token.
// The state file is written only when a message changed; last_synced_at is
// kept in memory until then.
func (e *Engine) SyncSMS(ctx context.Context) (contract.SMSSyncResponse, *APIError) {
	if e.sms == nil {
		return contract.SMSSyncResponse{}, apiErr(contract.ErrSMSUnavailable, "SMS is not configured")
	}
	if err := acquireSem(ctx, e.smsJournalSem); err != nil {
		return contract.SMSSyncResponse{}, smsBusyErr()
	}
	defer releaseSem(e.smsJournalSem)
	return e.syncSMS(ctx)
}

// acquireSem takes a channel semaphore, giving up when ctx ends.
func acquireSem(ctx context.Context, sem chan struct{}) error {
	select {
	case sem <- struct{}{}:
		return nil
	default:
	}
	select {
	case sem <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func releaseSem(sem chan struct{}) { <-sem }

func smsBusyErr() *APIError {
	return retryAPIErr(contract.ErrSMSUnavailable, "SMS is busy, try again", time.Second)
}

// syncSMS runs holding smsJournalSem, including when a send or retry
// reconciles first.
func (e *Engine) syncSMS(ctx context.Context) (contract.SMSSyncResponse, *APIError) {
	if e.sms == nil {
		return contract.SMSSyncResponse{}, apiErr(contract.ErrSMSUnavailable, "SMS is not configured")
	}

	rawMsgs, err := e.sms.ListMessages(ctx)
	if err != nil {
		apiE := e.recordSMSProviderFailure(err)
		return contract.SMSSyncResponse{}, apiE
	}

	outcomes := e.lookupAttempts(ctx, e.sms)

	e.mu.Lock()
	now := e.now()
	nowSec := now.Truncate(time.Second)
	// Expiration is independent of the import transaction.
	e.pruneLocked(now)
	oldInbox, oldSync := e.state.SMS, e.state.SMSLastSyncedAt
	oldStatus, oldKnown := e.smsStatus, e.smsStatusKnown
	type attemptChange struct {
		row    *store.SMSRecord
		before store.SMSRecord
	}
	var undo []attemptChange
	e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityReady, true
	e.state.SMSLastSyncedAt = &nowSec

	type normRaw struct {
		raw   sms.RawMessage
		peer  string
		body  string
		fp    string
		hasFP bool
	}
	fingerprint := func(it *normRaw) string {
		if !it.hasFP {
			it.fp, it.hasFP = store.SMSFingerprint(contract.DirectionInbound, it.peer, it.raw.Timestamp, it.body), true
		}
		return it.fp
	}
	items := make([]normRaw, 0, len(rawMsgs))
	var imported []string
	var seen map[string]bool
	if len(rawMsgs) > 0 {
		seen = e.state.ReceivedSMSIDs()
	}
	for _, rm := range rawMsgs {
		if contract.Direction(rm.Direction) != contract.DirectionInbound || rm.ProviderID == "" {
			continue
		}
		imported = append(imported, rm.ProviderID)
		if seen[rm.ProviderID] {
			continue
		}
		seen[rm.ProviderID] = true
		it := normRaw{
			raw:  rm,
			peer: contract.NormalizeInboundPeer(rm.Peer),
			body: rm.Body,
		}
		it.raw.Timestamp = rm.Timestamp.UTC().Truncate(time.Second)
		if it.raw.Timestamp.IsZero() {
			// A poll time is useful for display and retention but cannot be
			// part of an undated text's identity. Hash the missing time first.
			fingerprint(&it)
			it.raw.Timestamp = nowSec
		}
		items = append(items, it)
	}

	var changed []*store.SMSRecord
	var newInbound []*store.SMSRecord
	reconciledSent := 0
	reconciledFailed := 0

	// 1. Reconcile outbound Pixel attempts (rechecking refusals too: a late
	// delivery report can dispute one). Historical records from retired
	// providers (!rec.AttemptProvider) are never modified or resent.
	for _, rec := range e.state.SMS {
		if !rec.AttemptProvider || rec.Direction != contract.DirectionOutbound ||
			(rec.Status != contract.SMSStatusUncertain && rec.Status != contract.SMSStatusFailed) {
			continue
		}
		before := *rec
		switch outcomes[rec.ID] {
		case sms.AttemptSent:
			rec.Status, rec.SentAt, rec.FailureReason, rec.UncertainSince = contract.SMSStatusSent, &nowSec, "", nil
			reconciledSent++
		case sms.AttemptFailed:
			if rec.Status == contract.SMSStatusFailed {
				continue
			}
			rec.Status, rec.FailureReason, rec.UncertainSince = contract.SMSStatusFailed, "rejected", nil
			reconciledFailed++
		case sms.AttemptUncertain:
			if rec.Status == contract.SMSStatusUncertain {
				continue
			}
			rec.Status, rec.FailureReason, rec.UncertainSince = contract.SMSStatusUncertain, "", &nowSec
		default:
			continue
		}
		undo = append(undo, attemptChange{rec, before})
		rec.UpdatedAt, rec.ReconcileCheckedAt = nowSec, &nowSec
		changed = append(changed, rec)
	}

	// Reconciliation above can free a slot. If every row still protects
	// a send, leave new receipts in the provider's durable journal.
	inboxFull := len(items) > 0 && !e.state.HasSMSRoom()
	if inboxFull {
		items, imported = nil, nil
		e.smsStatus = contract.SMSAvailabilityUnavailable
		e.state.SMSLastSyncedAt = oldSync
	}

	// 2. Ingest new inbound receipts from the provider journal.
	appended := false
	retentionCutoff := now.Add(-contract.SMSRetention)
	for i := range items {
		it := &items[i]
		// Never import entries already older than SMSRetention; otherwise
		// PruneSMS immediately drops them.
		if it.raw.Timestamp.Before(retentionCutoff) {
			continue
		}
		rec := &store.SMSRecord{
			AttemptProvider: true,
			ID:              contract.NewMessageID(),
			Direction:       contract.DirectionInbound,
			Status:          contract.SMSStatusReceived,
			Peer:            it.peer,
			Body:            it.body,
			ProviderID:      it.raw.ProviderID,
			Fingerprint:     fingerprint(it),
			CreatedAt:       it.raw.Timestamp,
			UpdatedAt:       it.raw.Timestamp,
		}
		e.state.AppendSMS(rec)
		appended = true
		changed = append(changed, rec)
		newInbound = append(newInbound, rec)
	}

	prevCount, prevTombstones := len(e.state.SMS), len(e.state.SMSTombstones)
	if appended {
		// Back in the inbox order, within MaxSMSMessages.
		e.state.SetSMS(store.PruneSMS(e.state.SMS, now))
	}
	// Retention runs once something is due to expire (pruneLocked).
	e.pruneLocked(now)
	pruned := len(e.state.SMS) != prevCount || len(e.state.SMSTombstones) != prevTombstones
	ix := e.state.SMSIndex()

	// Only emit SSE events and FCM pushes for records that survived pruning.
	if pruned {
		keptChanged := changed[:0]
		for _, rec := range changed {
			if ix.ByID(rec.ID) == rec {
				keptChanged = append(keptChanged, rec)
			}
		}
		changed = keptChanged
		keptNewInbound := newInbound[:0]
		for _, rec := range newInbound {
			if ix.ByID(rec.ID) == rec {
				keptNewInbound = append(keptNewInbound, rec)
			}
		}
		newInbound = keptNewInbound
	}

	// Avoid rewriting the SMS file on every no-op poll; a change goes
	// to disk synchronously before acknowledging receipts, or async for
	// pruning / periodic sync timestamps.
	if len(imported) > 0 || len(changed) > 0 {
		// Do not publish, notify or discard the provider copy until
		// the durable inbox contains its ID, including on redelivery.
		if e.persistLocked("import SMS", store.DomainSMS) != nil {
			// Leave no in-memory duplicates to suppress the next successful
			// poll's notifications. Rebuild the index from the original rows.
			for _, change := range undo {
				*change.row = change.before
			}
			e.state.SetSMS(oldInbox)
			e.state.SMSLastSyncedAt = oldSync
			e.smsStatus, e.smsStatusKnown = oldStatus, oldKnown
			e.mu.Unlock()
			return contract.SMSSyncResponse{}, apiErr(contract.ErrInternal, "could not save SMS")
		}
		e.lastSMSSyncPersist = now
	} else if pruned || e.lastSMSSyncPersist.IsZero() || now.Sub(e.lastSMSSyncPersist) >= smsSyncPersistInterval {
		e.saveAsyncLocked("syncSMS", store.DomainSMS)
		e.lastSMSSyncPersist = now
	}

	enabledDevices := e.enabledDevicesLocked()
	e.mu.Unlock()

	var importErr *APIError
	if p, ok := e.sms.(interface{ Imported([]string) error }); ok && len(imported) > 0 {
		if err := p.Imported(imported); err != nil {
			importErr = e.recordSMSProviderFailure(err)
		}
	}
	for _, rec := range changed {
		data, err := json.Marshal(rec.View())
		if err != nil {
			continue
		}
		for _, d := range enabledDevices {
			e.sse.PublishRaw(d.ID, contract.EventSMS, data)
		}
	}
	targets := notifyTargets(enabledDevices, contract.PushSMSReceived)
	for _, rec := range newInbound {
		// Do not push historical messages older than SMSPushTTL (e.g. on first
		// sync or after state loss); apps still receive them via list/SSE.
		if now.Sub(rec.CreatedAt) > contract.SMSPushTTL {
			continue
		}
		pushMsg := contract.NewSMSReceivedPush(rec.ID, now)
		for _, target := range targets {
			e.push.Enqueue(e.baseCtx, target, pushMsg, nil)
		}
	}

	if inboxFull {
		return contract.SMSSyncResponse{}, smsCapacityError()
	}
	if importErr != nil {
		return contract.SMSSyncResponse{}, importErr
	}
	return contract.SMSSyncResponse{
		Status:           contract.SMSAvailabilityReady,
		NewInbound:       len(newInbound),
		ReconciledSent:   reconciledSent,
		ReconciledFailed: reconciledFailed,
		LastSyncedAt:     nowSec,
	}, nil
}

func smsSendUnknown() *APIError {
	return apiErr(contract.ErrSMSSendUnknown, "SMS delivery could not be confirmed")
}

// CheckSMS serializes with the whole send, including the provider call.
// A missing key could be an expired result. Block a delayed original but
// never tell the phone it is safe to retry.
func (e *Engine) CheckSMS(ctx context.Context, deviceID contract.DeviceID, req contract.SMSCheckRequest) (contract.SMSMessageResponse, *APIError) {
	var empty contract.SMSMessageResponse
	if fe := req.Validate(); fe != nil {
		return empty, fieldAPIErr(fe.Code, fe.Field, "invalid SMS key")
	}
	if err := acquireSem(ctx, e.smsSendSem); err != nil {
		return empty, smsBusyErr()
	}
	defer releaseSem(e.smsSendSem)
	e.mu.Lock()
	defer e.mu.Unlock()
	dev := e.state.Devices[deviceID]
	if dev == nil || dev.Revoked {
		return empty, apiErr(contract.ErrUnauthorized, "device not found")
	}
	if !dev.Enabled {
		return empty, apiErr(contract.ErrDeviceDisabled, "device disabled")
	}
	now := e.now()
	e.pruneLocked(now)
	scoped := string(deviceID) + ":" + req.IdempotencyKey
	if ent := e.state.SMSIdempotency[scoped]; ent != nil && now.Before(ent.ExpiresAt) {
		if !ent.Blocked {
			if rec := e.findSMSLocked(ent.MessageID); rec != nil {
				return contract.SMSMessageResponse{Message: rec.View()}, nil
			}
		}
		return empty, smsSendUnknown()
	}
	// Bound persisted misses independently of the outbound send budget.
	blocked := 0
	for _, ent := range e.state.SMSIdempotency {
		if ent.DeviceID == deviceID && ent.Blocked {
			blocked++
		}
	}
	if blocked >= 100 {
		return empty, retryAPIErr(contract.ErrRateLimited, "too many missing SMS keys", time.Hour)
	}
	e.state.SMSIdempotency[scoped] = &store.SMSIdempotencyEntry{DeviceID: deviceID, Key: req.IdempotencyKey, CreatedAt: now, ExpiresAt: now.Add(contract.IdempotencyKeyTTL), Blocked: true}
	if err := e.persistLocked("CheckSMS", store.DomainSMS); err != nil {
		delete(e.state.SMSIdempotency, scoped)
		return empty, apiErr(contract.ErrInternal, "could not save SMS check")
	}
	return empty, smsSendUnknown()
}

// SendSMS validates the recipient and firmware body limits, checks idempotency
// and rate limits, guards against blind duplicates while an uncertain send is
// unreconciled, and submits to the server-side SMS provider.
//
// Returns HTTP status 201 when confirmed sent, or 202 when the commit timed out
// (status=uncertain, "not sure it was sent").
func (e *Engine) SendSMS(ctx context.Context, deviceID contract.DeviceID, idempKey string, req contract.SendSMSRequest) (contract.SMSMessageResponse, int, *APIError) {
	if !contract.ValidIdempotencyKey(idempKey) {
		return contract.SMSMessageResponse{}, 0, fieldAPIErr(contract.ErrInvalidField, "Idempotency-Key", "Idempotency-Key must be a lowercase UUID")
	}

	// Serialize outbound sends so concurrent retries with the same
	// Idempotency-Key or payload wait for the in-flight send to record its
	// outcome rather than sending the same SMS twice.
	if err := acquireSem(ctx, e.smsSendSem); err != nil {
		return contract.SMSMessageResponse{}, 0, smsBusyErr()
	}
	defer releaseSem(e.smsSendSem)

	now := e.now()
	scopedKey := string(deviceID) + ":" + idempKey

	e.mu.Lock()
	e.pruneLocked(now)
	dev, ok := e.state.Devices[deviceID]
	if !ok || dev.Revoked {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrUnauthorized, "device not found")
	}
	if !dev.Enabled {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrDeviceDisabled, "device disabled")
	}

	// Idempotency replay check BEFORE rate limits & provider calls.
	if ent, exists := e.state.SMSIdempotency[scopedKey]; exists && now.Before(ent.ExpiresAt) {
		if ent.Blocked {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, smsSendUnknown()
		}
		if ent.RawTo != req.To || ent.Body != req.Body {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrIdempotencyKeyReused, "Idempotency-Key was already used with a different SMS request")
		}
		if rec := e.findSMSLocked(ent.MessageID); rec != nil {
			view := rec.View()
			e.mu.Unlock()
			return smsSubmissionResponse(view)
		}
		// Record was already accepted under this key and later pruned; never re-send.
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSAlreadySent, "this Idempotency-Key was already used for a sent SMS")
	}

	// Rate limits (refused attempts count too, matching outbound call policy).
	devBucket := "sms_out:dev:" + string(deviceID)
	globalBucket := "sms_out:global"
	if ok, retry := e.limiter.Check(devBucket, contract.SMSOutboundPerDevice, now); !ok {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, retryAPIErr(contract.ErrRateLimited, "device outbound SMS rate limit exceeded", retry)
	}
	if ok, retry := e.limiter.Check(globalBucket, contract.SMSOutboundGlobal, now); !ok {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, retryAPIErr(contract.ErrRateLimited, "global outbound SMS rate limit exceeded", retry)
	}
	e.limiter.Record(devBucket, contract.SMSOutboundPerDevice, now)
	e.limiter.Record(globalBucket, contract.SMSOutboundGlobal, now)
	// The reservation is on disk before the provider is asked to send.
	if err := e.persistLocked("SendSMS", store.DomainState); err != nil {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrInternal, "failed to reserve SMS rate limit")
	}
	e.mu.Unlock()

	// Validate recipient number policy and body length/character limits.
	e164, normBody, fe := req.Validate()
	if fe != nil {
		return contract.SMSMessageResponse{}, 0, fieldAPIErr(fe.Code, fe.Field, smsValidationMessage(fe.Code))
	}
	if !strings.HasPrefix(e164, "+") {
		// The shared number rules also allow voice-only short codes.
		return contract.SMSMessageResponse{}, 0, fieldAPIErr(contract.ErrNumberNotAllowed, "to", "SMS requires a full phone number")
	}
	if e.sms == nil {
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSUnavailable, "SMS is not configured")
	}

	// A fresh key must not bypass the explicit retry checks for a refusal or
	// uncertain send. Only the saved attempt IDs can establish its outcome.
	if priorID, priorKeyed := e.findUnresolvedSMS(e164, normBody); priorID != "" {
		if !priorKeyed {
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check the previous send with its original provider")
		}
		if _, syncErr := e.syncSMSExclusive(ctx); syncErr != nil {
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "previous SMS timed out; check SMS status before retrying")
		}
		e.mu.Lock()
		rec := e.findSMSLocked(priorID)
		var st contract.SMSStatus
		if rec != nil {
			st = rec.Status
		}
		e.mu.Unlock()
		if st == contract.SMSStatusSent {
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSAlreadySent, "previous SMS was confirmed sent during reconciliation")
		}
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check the previous send before retrying")
	}

	return e.submitSMS(ctx, deviceID, &store.SMSIdempotencyEntry{
		DeviceID: deviceID, Key: idempKey, RawTo: req.To, Body: req.Body,
		MessageID: contract.NewMessageID(),
	}, &store.SMSRecord{Direction: contract.DirectionOutbound, Peer: e164, Body: normBody})
}

// ReconcileSMS checks for evidence of submission, including disputed refusals.
func (e *Engine) ReconcileSMS(ctx context.Context, id contract.MessageID) (contract.SMSMessageResponse, *APIError) {
	if !id.Valid() {
		return contract.SMSMessageResponse{}, apiErr(contract.ErrNotFound, "sms message not found")
	}
	e.mu.Lock()
	rec := e.findSMSLocked(id)
	if rec == nil {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, apiErr(contract.ErrNotFound, "sms message not found")
	}
	if rec.Status != contract.SMSStatusUncertain && !(rec.AttemptProvider && rec.Status == contract.SMSStatusFailed) {
		view := rec.View()
		e.mu.Unlock()
		return contract.SMSMessageResponse{Message: view}, nil
	}
	e.mu.Unlock()

	if _, apiErr := e.SyncSMS(ctx); apiErr != nil {
		return contract.SMSMessageResponse{}, apiErr
	}

	e.mu.Lock()
	defer e.mu.Unlock()
	rec = e.findSMSLocked(id)
	if rec == nil {
		return contract.SMSMessageResponse{}, apiErr(contract.ErrNotFound, "sms message not found")
	}
	return contract.SMSMessageResponse{Message: rec.View()}, nil
}

// RetrySMS requires evidence that the previous submission failed.
func (e *Engine) RetrySMS(ctx context.Context, deviceID contract.DeviceID, id contract.MessageID) (contract.SMSMessageResponse, int, *APIError) {
	if !id.Valid() {
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrNotFound, "sms message not found")
	}
	if e.sms == nil {
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSUnavailable, "SMS is not configured")
	}

	if err := acquireSem(ctx, e.smsSendSem); err != nil {
		return contract.SMSMessageResponse{}, 0, smsBusyErr()
	}
	defer releaseSem(e.smsSendSem)

	e.mu.Lock()
	rec := e.findSMSLocked(id)
	if rec == nil {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrNotFound, "sms message not found")
	}
	if rec.Direction != contract.DirectionOutbound {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSInvalidState, "inbound messages cannot be retried")
	}
	if rec.Status == contract.SMSStatusSent {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSAlreadySent, "this SMS was already sent")
	}
	if !rec.AttemptProvider {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check the previous send with its original provider")
	}
	if !strings.HasPrefix(rec.Peer, "+") {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, fieldAPIErr(contract.ErrNumberNotAllowed, "to", "SMS requires a full phone number")
	}
	needsReconcile := rec.Status == contract.SMSStatusUncertain
	previous := attemptIDs(rec)
	e.mu.Unlock()

	if needsReconcile {
		if _, syncErr := e.syncSMSExclusive(ctx); syncErr != nil {
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check the previous send before retrying")
		}
		e.mu.Lock()
		rec = e.findSMSLocked(id)
		if rec == nil {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrNotFound, "sms message not found")
		}
		if rec.Status == contract.SMSStatusSent || rec.Status == contract.SMSStatusFailed {
			// A retry requested while uncertain can discover failure but
			// only a subsequent, informed request may start a new attempt.
			view := rec.View()
			e.mu.Unlock()
			return contract.SMSMessageResponse{Message: view}, http.StatusOK, nil
		}
		if rec.Status == contract.SMSStatusUncertain {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "SMS is still uncertain, check status again before retrying")
		}
		e.mu.Unlock()
	}

	// Rate limit check for the retry attempt.
	now := e.now()
	e.mu.Lock()
	dev, ok := e.state.Devices[deviceID]
	if !ok || dev.Revoked {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrUnauthorized, "device not found")
	}
	devBucket := "sms_out:dev:" + string(deviceID)
	globalBucket := "sms_out:global"
	if ok, retry := e.limiter.Check(devBucket, contract.SMSOutboundPerDevice, now); !ok {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, retryAPIErr(contract.ErrRateLimited, "device outbound SMS rate limit exceeded", retry)
	}
	if ok, retry := e.limiter.Check(globalBucket, contract.SMSOutboundGlobal, now); !ok {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, retryAPIErr(contract.ErrRateLimited, "global outbound SMS rate limit exceeded", retry)
	}
	e.limiter.Record(devBucket, contract.SMSOutboundPerDevice, now)
	e.limiter.Record(globalBucket, contract.SMSOutboundGlobal, now)
	// The reservation is on disk before the provider is asked to send.
	if err := e.persistLocked("RetrySMS", store.DomainState); err != nil {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrInternal, "failed to reserve SMS rate limit")
	}
	e.mu.Unlock()

	return e.submitSMS(ctx, deviceID, nil, &store.SMSRecord{ID: id, PriorAttemptIDs: previous})
}

// A provider with a waiting command can also check the original refusal
// at the instant it releases the retry, after the engine's last lookup.
type smsRetryProvider interface {
	RetryAttempt(ctx context.Context, previous, id, to, body string) (sms.SendResult, error)
}

// submitSMS runs under smsSendSem. A nil key means an explicit retry of
// an existing row. The provider may accept the text just before a crash, so
// save the attempt and its key together BEFORE calling the provider.
func (e *Engine) submitSMS(ctx context.Context, deviceID contract.DeviceID, key *store.SMSIdempotencyEntry, rec *store.SMSRecord) (contract.SMSMessageResponse, int, *APIError) {
	release, werr := e.acquireSendJournal(ctx)
	if werr != nil {
		return contract.SMSMessageResponse{}, 0, werr
	}
	defer release()

	previous := rec.PriorAttemptIDs
	if err := e.sms.Health(ctx); err != nil {
		return contract.SMSMessageResponse{}, 0, e.recordSMSProviderFailure(err)
	}
	if key == nil && lookupSubmission(ctx, e.sms, previous) != sms.AttemptFailed {
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check SMS status before retrying")
	}
	e.mu.Lock()
	dev := e.state.Devices[deviceID]
	if dev == nil || dev.Revoked {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrUnauthorized, "device not found")
	}
	if !dev.Enabled {
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrDeviceDisabled, "device disabled")
	}
	// Under the same lock as RestartServer's check of Sending.
	if apiErr := e.restartUnderWayLocked(contract.ErrSMSUnavailable); apiErr != nil {
		e.mu.Unlock()
		e.log.Info("sms send refused: a restart is under way", "device_id", deviceID)
		return contract.SMSMessageResponse{}, 0, apiErr
	}
	sendStart := e.nowSec()
	scopedKey := ""
	httpStatus := http.StatusOK
	if key != nil {
		if !e.state.HasSMSRoom() {
			e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityUnavailable, true
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, smsCapacityError()
		}
		scopedKey = string(deviceID) + ":" + key.Key
		key.CreatedAt, key.ExpiresAt = sendStart, sendStart.Add(contract.IdempotencyKeyTTL)
		e.state.SMSIdempotency[scopedKey] = key
		rec.ID, rec.CreatedAt = key.MessageID, sendStart
		rec.SentBy = &contract.HandledBy{DeviceID: dev.ID, Name: dev.Name}
	} else {
		// Recheck after taking the journal, and never retry a deleted text.
		old := e.findSMSLocked(rec.ID)
		if old == nil {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrNotFound, "sms message not found")
		}
		if old.Status == contract.SMSStatusSent {
			view := old.View()
			e.mu.Unlock()
			return contract.SMSMessageResponse{Message: view}, http.StatusOK, nil
		}
		if old.Status != contract.SMSStatusFailed || !old.AttemptProvider ||
			len(previous) == 0 || previous[len(previous)-1] != old.ProviderID {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSReconcileRequired, "check SMS status before retrying")
		}
		*rec = *old
		// The reservation written before dispatch must already contain
		// every ID, including the attempt this retry replaces.
		rec.PriorAttemptIDs = previous
		rec.RetryAt = &sendStart
		rec.ProviderID, rec.FailureReason, rec.ReconcileCheckedAt = "", "", nil
	}
	var id [32]byte
	rand.Read(id[:])
	rec.AttemptProvider = true
	rec.ProviderID = base64.RawURLEncoding.EncodeToString(id[:])
	rec.Fingerprint = store.SMSFingerprint(rec.Direction, rec.Peer, sendStart, rec.Body)
	rec.Status, rec.UpdatedAt = contract.SMSStatusUncertain, sendStart
	// A nil UncertainSince identifies an interrupted attempt on startup.
	rec.UncertainSince = nil
	e.state.Sending = &store.SMSAttempt{Record: rec, Retry: key == nil}
	if err := e.persistLocked("reserve SMS", store.DomainSMS); err != nil {
		e.state.Sending = nil
		if key != nil {
			delete(e.state.SMSIdempotency, scopedKey)
		}
		e.mu.Unlock()
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrInternal, "failed to save SMS attempt")
	}
	e.mu.Unlock()

	var res sms.SendResult
	var sendErr error
	if retry, ok := e.sms.(smsRetryProvider); ok && len(previous) > 0 {
		res, sendErr = retry.RetryAttempt(ctx, previous[len(previous)-1], rec.ProviderID, rec.Peer, rec.Body)
	} else {
		res, sendErr = e.sms.SendAttempt(ctx, rec.ProviderID, rec.Peer, rec.Body)
	}
	if sendErr == nil && res.ProviderID != rec.ProviderID {
		sendErr = &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true}
	}
	doneAt := e.nowSec()
	if doneAt.Before(sendStart) {
		doneAt = sendStart
	}

	e.mu.Lock()
	e.state.Sending = nil
	rec.UpdatedAt = doneAt
	if sendErr == nil {
		e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityReady, true
		rec.Status, rec.ProviderID = contract.SMSStatusSent, res.ProviderID
		sentAt := res.SentAt.UTC().Truncate(time.Second)
		if sentAt.IsZero() {
			sentAt = doneAt
		}
		rec.SentAt = &sentAt
	} else if !sms.IsAmbiguous(sendErr) && sms.KindOf(sendErr) == sms.ErrKindRejected && sms.ProviderIDFrom(sendErr) == rec.ProviderID {
		rec.Status, rec.FailureReason = contract.SMSStatusFailed, "rejected"
	} else {
		rec.UncertainSince = &doneAt
		httpStatus = http.StatusAccepted
	}
	if key != nil {
		e.state.SetSMS(store.PruneSMS(append(e.state.SMS, rec), e.now()))
	} else {
		old := e.findSMSLocked(rec.ID)
		if old == nil {
			e.mu.Unlock()
			return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrNotFound, "sms message not found")
		}
		*old = *rec
		e.state.InvalidateSMSIndex()
	}
	// The durable uncertain row still protects a failed final write. Health
	// reports the failure and the background flush retries the new outcome.
	_ = e.persistLocked("record SMS", store.DomainSMS)
	enabledDevices := e.enabledDevicesLocked()
	view := rec.View()
	e.mu.Unlock()
	release()

	if data, err := json.Marshal(view); err == nil {
		for _, d := range enabledDevices {
			e.sse.PublishRaw(d.ID, contract.EventSMS, data)
		}
	}
	if key != nil {
		return smsSubmissionResponse(view)
	}
	return contract.SMSMessageResponse{Message: view}, httpStatus, nil
}

// ---------------------------------------------------------------------------
// Internal helpers

func (e *Engine) smsLimitsLocked() contract.SMSLimits {
	if e.sms == nil {
		return contract.DefaultSMSLimits
	}
	lim := e.sms.Limits()
	if lim.MaxChars <= 0 {
		return contract.DefaultSMSLimits
	}
	return contract.SMSLimits{
		MaxChars:   lim.MaxChars,
		Encoding:   lim.Encoding,
		AllowEmoji: lim.AllowEmoji,
	}
}

// syncSMSExclusive runs syncSMS holding the journal semaphore, for a send or
// retry (which hold smsSendSem) that reconciles first.
func (e *Engine) syncSMSExclusive(ctx context.Context) (contract.SMSSyncResponse, *APIError) {
	if err := acquireSem(ctx, e.smsJournalSem); err != nil {
		return contract.SMSSyncResponse{}, smsBusyErr()
	}
	defer releaseSem(e.smsJournalSem)
	return e.syncSMS(ctx)
}

// acquireSendJournal takes the journal semaphore for a send's provider steps
// and its local record. The returned release is safe to call twice.
func (e *Engine) acquireSendJournal(ctx context.Context) (release func(), apiE *APIError) {
	if err := acquireSem(ctx, e.smsJournalSem); err != nil {
		return func() {}, smsBusyErr()
	}
	released := false
	return func() {
		if !released {
			released = true
			releaseSem(e.smsJournalSem)
		}
	}, nil
}

func (e *Engine) findSMSLocked(id contract.MessageID) *store.SMSRecord {
	return e.state.SMSIndex().ByID(id)
}

// An unresolved send blocks a blind resend with a fresh key. Prefer a Pixel
// attempt (whose evidence may have changed after the last poll) over any
// historical uncertain record.
func (e *Engine) findUnresolvedSMS(peer, body string) (contract.MessageID, bool) {
	e.mu.RLock()
	defer e.mu.RUnlock()
	var pending contract.MessageID
	for _, rec := range e.state.SMS {
		if rec.Direction != contract.DirectionOutbound || rec.Peer != peer || rec.Body != body {
			continue
		}
		if rec.AttemptProvider && (rec.Status == contract.SMSStatusFailed || rec.Status == contract.SMSStatusUncertain) {
			return rec.ID, true
		}
		if pending == "" && rec.Status == contract.SMSStatusUncertain {
			pending = rec.ID
		}
	}
	return pending, false
}

// notifyTargets lists where a push that informs phones (sms.received,
// line.status, whatsapp.received) goes, for devices from enabledDevicesLocked:
// each device's own provider when it carries kind k (FCM), otherwise an
// iPhone's APNs alert token; an iPhone without one gets nothing.
// whatsapp.received goes only to devices that opted in (WhatsAppAlerts).
func notifyTargets(devs []*store.Device, k contract.PushKind) []contract.PushTarget {
	var out []contract.PushTarget
	for _, d := range devs {
		if !d.Push.Registered {
			continue
		}
		if k == contract.PushWhatsAppReceived && !d.Push.WhatsAppAlerts {
			continue
		}
		t := contract.PushTarget{
			DeviceID:    d.ID,
			Provider:    d.Push.Provider,
			Token:       d.Push.Token,
			Environment: d.Push.Environment,
		}
		if !t.Supports(k) {
			if d.Push.AlertToken == "" {
				continue
			}
			t.Token = d.Push.AlertToken
			t.Alert = true
			if !t.Supports(k) {
				continue
			}
		}
		out = append(out, t)
	}
	return out
}

// restoreSMSLocked recovers interrupted sends and runs stored peers through
// contract.NormalizeInboundPeer once at start, so a stored thread follows a
// change of the number rules.
func (e *Engine) restoreSMSLocked() {
	n := 0
	for _, rec := range e.state.SMS {
		if rec.Status == contract.SMSStatusUncertain && rec.UncertainSince == nil {
			// Interrupted while the provider was sending.
			at := e.nowSec()
			rec.UncertainSince = &at
		}
		peer := contract.NormalizeInboundPeer(rec.Peer)
		if peer == rec.Peer {
			continue
		}
		ts := rec.JournalTime()
		if rec.Direction == contract.DirectionInbound && rec.Fingerprint == store.SMSFingerprint(rec.Direction, rec.Peer, time.Time{}, rec.Body) {
			ts = time.Time{}
		}
		rec.Peer = peer
		rec.Fingerprint = store.SMSFingerprint(rec.Direction, peer, ts, rec.Body)
		n++
	}
	if n > 0 {
		e.state.InvalidateSMSIndex()
		e.log.Info("renormalized stored sms peers", "messages", n)
	}
}

func (e *Engine) enabledDevicesLocked() []*store.Device {
	out := make([]*store.Device, 0, len(e.state.Devices))
	for _, d := range e.state.Devices {
		if !d.Revoked && d.Enabled {
			cp := *d
			out = append(out, &cp)
		}
	}
	return out
}

func (e *Engine) recordSMSProviderFailure(err error) *APIError {
	kind := sms.KindOf(err)
	var retryAfter time.Duration
	var pe *sms.ProviderError
	if errors.As(err, &pe) {
		retryAfter = pe.RetryAfter
	}

	if kind == sms.ErrKindDisabled {
		e.mu.Lock()
		e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityUnconfigured, true
		e.mu.Unlock()
		return apiErr(contract.ErrSMSUnavailable, "SMS is turned off")
	}

	e.mu.Lock()
	switch kind {
	case sms.ErrKindUnsupported:
		e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityUnsupported, true
	case sms.ErrKindTransient, sms.ErrKindTimeout:
		e.smsStatus, e.smsStatusKnown = contract.SMSAvailabilityUnavailable, true
	}
	status := e.smsStatus
	e.mu.Unlock()

	e.log.Warn("sms provider error", "kind", kind, "status", status)
	switch kind {
	case sms.ErrKindUnsupported:
		return apiErr(contract.ErrSMSUnsupported, "SMS is not supported by the gateway; voice is unaffected")
	case sms.ErrKindRejected:
		return fieldAPIErr(contract.ErrInvalidField, "body", "SMS gateway rejected the message")
	default:
		if retryAfter > 0 {
			return retryAPIErr(contract.ErrSMSUnavailable, "SMS is temporarily unavailable", retryAfter)
		}
		return apiErr(contract.ErrSMSUnavailable, "SMS is temporarily unavailable")
	}
}

func smsCapacityError() *APIError {
	return apiErr(contract.ErrSMSUnavailable, "SMS storage is full, check outstanding sends")
}

// The initial POST and a replay of its request key share one response
// mapping. Only the separate retry endpoint returns 200 for a refusal.
func smsSubmissionResponse(view contract.SMSMessage) (contract.SMSMessageResponse, int, *APIError) {
	switch view.Status {
	case contract.SMSStatusUncertain:
		return contract.SMSMessageResponse{Message: view}, http.StatusAccepted, nil
	case contract.SMSStatusSent:
		return contract.SMSMessageResponse{Message: view}, http.StatusCreated, nil
	case contract.SMSStatusFailed:
		message := "SMS submission failed"
		if view.FailureReason == "rejected" {
			message = "SMS submission was refused"
		}
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSUnavailable, message)
	default:
		return contract.SMSMessageResponse{}, 0, apiErr(contract.ErrSMSInvalidState, "invalid SMS submission state")
	}
}

func smsValidationMessage(code contract.ErrorCode) string {
	switch code {
	case contract.ErrSMSBodyEmpty:
		return "SMS message body cannot be empty"
	case contract.ErrSMSBodyTooLong:
		return "SMS message exceeds the 70-character limit"
	case contract.ErrSMSBodyUnsupportedChars:
		return "SMS message contains unsupported characters (emojis and control characters are not allowed)"
	default:
		return numberRefusalMessage(code)
	}
}

// Snapshot the IDs under the engine lock. A retry from an older store
// without its predecessors can never prove that every attempt failed.
func attemptIDs(r *store.SMSRecord) []string {
	if r.ProviderID == "" || r.RetryAt != nil && len(r.PriorAttemptIDs) == 0 {
		return nil
	}
	ids := make([]string, len(r.PriorAttemptIDs)+1)
	copy(ids, r.PriorAttemptIDs)
	ids[len(ids)-1] = r.ProviderID
	return ids
}

// One confirmed submission rules out retry. Otherwise every attempt must
// still be conclusively refused, even after a later attempt also failed.
func lookupSubmission(ctx context.Context, p sms.AttemptProvider, ids []string) sms.AttemptState {
	if len(ids) == 0 {
		return sms.AttemptUncertain
	}
	result := sms.AttemptFailed
	for _, id := range ids {
		if id == "" {
			result = sms.AttemptUncertain
			continue
		}
		state, err := p.LookupAttempt(ctx, id)
		if err == nil && state == sms.AttemptSent {
			return sms.AttemptSent
		}
		if err != nil || state != sms.AttemptFailed {
			result = sms.AttemptUncertain
		}
	}
	return result
}

// The journal semaphore protects sends during reconciliation. Never wait
// on a provider under the engine lock used by calls.
func (e *Engine) lookupAttempts(ctx context.Context, p sms.AttemptProvider) map[contract.MessageID]sms.AttemptState {
	e.mu.RLock()
	groups := make(map[contract.MessageID][]string)
	for _, r := range e.state.SMS {
		if r.AttemptProvider && r.Direction == contract.DirectionOutbound &&
			(r.Status == contract.SMSStatusUncertain || r.Status == contract.SMSStatusFailed) {
			groups[r.ID] = attemptIDs(r)
		}
	}
	e.mu.RUnlock()
	results := make(map[contract.MessageID]sms.AttemptState, len(groups))
	for message, ids := range groups {
		results[message] = lookupSubmission(ctx, p, ids)
	}
	return results
}
