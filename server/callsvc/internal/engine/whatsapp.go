package engine

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"sync/atomic"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
)

const (
	defaultWhatsAppChangesWait  = time.Duration(contract.WhatsAppBridgeMaxWaitMS) * time.Millisecond
	defaultWhatsAppBackoffBase  = 1 * time.Second
	defaultWhatsAppBackoffMax   = 30 * time.Second
	defaultWhatsAppUnlinkedPoll = 5 * time.Second
	defaultWhatsAppLinkingPoll  = 1 * time.Second
)

func (c *Config) applyWhatsAppDefaults() {
	if c.WhatsAppChangesWait <= 0 {
		c.WhatsAppChangesWait = defaultWhatsAppChangesWait
	}
	if maxWait := time.Duration(contract.WhatsAppBridgeMaxWaitMS) * time.Millisecond; c.WhatsAppChangesWait > maxWait {
		c.WhatsAppChangesWait = maxWait
	}
	if c.WhatsAppBackoffBase <= 0 {
		c.WhatsAppBackoffBase = defaultWhatsAppBackoffBase
	}
	if c.WhatsAppBackoffMax <= 0 {
		c.WhatsAppBackoffMax = defaultWhatsAppBackoffMax
	}
	if c.WhatsAppBackoffMax < c.WhatsAppBackoffBase {
		c.WhatsAppBackoffMax = c.WhatsAppBackoffBase
	}
	if c.WhatsAppUnlinkedPoll <= 0 {
		c.WhatsAppUnlinkedPoll = defaultWhatsAppUnlinkedPoll
	}
	if c.WhatsAppLinkingPoll <= 0 {
		c.WhatsAppLinkingPoll = defaultWhatsAppLinkingPoll
	}
}

// waState holds lock-free coordination flags for the WhatsApp fan-out loop.
// Kept separate from Engine.mu so WhatsApp bridge faults never contend with
// call or SMS state locks.
type waLoopSync struct {
	resetGen atomic.Uint64
	backoff  atomic.Bool
}

// ---------------------------------------------------------------------------
// Authenticated device operations (docs/call-service-api.md §4.20)

func (e *Engine) checkWhatsAppActor(deviceID contract.DeviceID) *APIError {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.actingLocked(deviceID)
}

// A phone can still be enrolled after another phone has unlinked WhatsApp.
// Discard private replies that crossed a link reset, including successful
// sends. The caller can check the original attempt without repeating it.
func (e *Engine) checkWhatsAppReply(deviceID contract.DeviceID, gen uint64) *APIError {
	if err := e.checkWhatsAppActor(deviceID); err != nil {
		return err
	}
	if gen != e.waSync.resetGen.Load() {
		return e.whatsAppUnavailableErr()
	}
	return nil
}

func (e *Engine) whatsAppUnavailableErr() *APIError {
	return &APIError{
		Code:       contract.ErrWhatsAppUnavailable,
		Message:    "WhatsApp on Link is not reachable; retry later",
		RetryAfter: whatsapp.DefaultRetryAfterSeconds,
	}
}

func (e *Engine) mapWhatsAppBridgeErr(err error) *APIError {
	if err == nil {
		return nil
	}
	var be *whatsapp.BridgeError
	if errors.As(err, &be) {
		return &APIError{
			Code:       be.Code,
			Message:    be.Message,
			Field:      be.Field,
			RetryAfter: be.RetryAfter,
		}
	}
	return e.whatsAppUnavailableErr()
}

func (e *Engine) wakeWhatsApp() {
	select {
	case e.waWake <- struct{}{}:
	default:
	}
}

// WhatsAppStatus returns the linked device status (GET /v1/whatsapp/status).
// Never fails with 503 when link-whatsapp is stopped or unreachable: answers
// state unavailable instead so calls and SMS stay isolated.
func (e *Engine) WhatsAppStatus(ctx context.Context, deviceID contract.DeviceID) (contract.WhatsAppStatus, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppStatus{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.UnavailableWhatsAppStatus(), nil
	}
	st, err := e.whatsapp.Status(ctx)
	if err != nil {
		if errors.Is(err, context.Canceled) && ctx.Err() != nil {
			return contract.WhatsAppStatus{}, e.whatsAppUnavailableErr()
		}
		return contract.UnavailableWhatsAppStatus(), nil
	}
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppStatus{}, apiErr
	}
	if gen != e.waSync.resetGen.Load() {
		return contract.UnavailableWhatsAppStatus(), nil
	}
	if e.waSync.backoff.Load() {
		e.wakeWhatsApp()
	}
	return st, nil
}

// WhatsAppPatchSettings updates pause/resume or read receipts
// (PATCH /v1/whatsapp/settings; caller already checked home LAN).
func (e *Engine) WhatsAppPatchSettings(ctx context.Context, deviceID contract.DeviceID, req contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppStatus{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppStatus{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.WhatsAppStatus{}, e.whatsAppUnavailableErr()
	}
	st, err := e.whatsapp.Settings(ctx, req)
	if err != nil {
		return contract.WhatsAppStatus{}, e.mapWhatsAppBridgeErr(err)
	}
	if st.State == contract.WhatsAppPaused {
		// Stop retrying pre-pause alerts even if the device resumes quickly.
		e.waSync.resetGen.Add(1)
	}
	e.wakeWhatsApp()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppStatus{}, apiErr
	}
	e.log.Info("whatsapp settings updated", "device_id", deviceID, "state", st.State, "read_receipts", st.ReadReceipts)
	return st, nil
}

// WhatsAppLink requests the current QR code to pair Link with WhatsApp
// (POST /v1/whatsapp/link; caller already checked home LAN).
// Per-device QR rate limiting is owned and persisted by link-callsvc.
func (e *Engine) WhatsAppLink(ctx context.Context, deviceID contract.DeviceID) (contract.WhatsAppLinkCode, *APIError) {
	gen := e.waSync.resetGen.Load()
	if e.whatsapp == nil {
		if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
			return contract.WhatsAppLinkCode{}, apiErr
		}
		return contract.WhatsAppLinkCode{}, e.whatsAppUnavailableErr()
	}
	now := e.now()
	e.mu.Lock()
	if apiErr := e.actingLocked(deviceID); apiErr != nil {
		e.mu.Unlock()
		return contract.WhatsAppLinkCode{}, apiErr
	}
	bucket := "wa:link:" + string(deviceID)
	if ok, retry := e.limiter.Allow(bucket, contract.WhatsAppLinkPerDevice, now); !ok {
		e.mu.Unlock()
		return contract.WhatsAppLinkCode{}, retryAPIErr(contract.ErrRateLimited, "too many WhatsApp link requests; retry later", retry)
	}
	if err := e.persistLocked("WhatsAppLink", store.DomainState); err != nil {
		e.mu.Unlock()
		return contract.WhatsAppLinkCode{}, apiErr(contract.ErrInternal, "failed to save state")
	}
	e.mu.Unlock()

	code, err := e.whatsapp.Link(ctx)
	if err != nil {
		return contract.WhatsAppLinkCode{}, e.mapWhatsAppBridgeErr(err)
	}
	e.wakeWhatsApp()
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppLinkCode{}, apiErr
	}
	// Never log code.Code (pairing secret).
	e.log.Info("whatsapp link code issued", "device_id", deviceID, "expires_at", code.ExpiresAt.UTC().Truncate(time.Second))
	return code, nil
}

// WhatsAppUnlink removes the linked WhatsApp device and clears its store
// (POST /v1/whatsapp/unlink; caller already checked home LAN).
func (e *Engine) WhatsAppUnlink(ctx context.Context, deviceID contract.DeviceID, req contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppUnlinkResponse{}, fieldAPIErr(fe.Code, fe.Field, "confirm must be \"unlink\"")
	}
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppUnlinkResponse{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.WhatsAppUnlinkResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Unlink(ctx, req)
	if err != nil {
		return contract.WhatsAppUnlinkResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	e.waSync.resetGen.Add(1)
	e.clearWhatsAppCursor()
	e.wakeWhatsApp()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppUnlinkResponse{}, apiErr
	}
	e.log.Info("whatsapp unlinked", "device_id", deviceID, "remote_removed", resp.RemoteRemoved)
	return resp, nil
}

// WhatsAppChats lists one page of WhatsApp chats (GET /v1/whatsapp/chats).
func (e *Engine) WhatsAppChats(ctx context.Context, deviceID contract.DeviceID, q contract.WhatsAppPageQuery) (contract.WhatsAppChatsResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppChatsResponse{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.WhatsAppChatsResponse{}, e.whatsAppUnavailableErr()
	}
	page := contract.WhatsAppBridgePage{Limit: q.Limit}
	if q.Before != nil {
		page.Before = q.Before.String()
	}
	resp, err := e.whatsapp.Chats(ctx, page)
	if err != nil {
		return contract.WhatsAppChatsResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppChatsResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppChat returns one WhatsApp chat (GET /v1/whatsapp/chats/{chat_id}).
func (e *Engine) WhatsAppChat(ctx context.Context, deviceID contract.DeviceID, chatID contract.WhatsAppChatID) (contract.WhatsAppChatResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppChatResponse{}, apiErr
	}
	if !chatID.Valid() {
		return contract.WhatsAppChatResponse{}, apiErr(contract.ErrNotFound, "chat not found")
	}
	if e.whatsapp == nil {
		return contract.WhatsAppChatResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Chat(ctx, chatID)
	if err != nil {
		return contract.WhatsAppChatResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppChatResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppMessages returns one page of a chat's messages
// (GET /v1/whatsapp/chats/{chat_id}/messages).
func (e *Engine) WhatsAppMessages(ctx context.Context, deviceID contract.DeviceID, chatID contract.WhatsAppChatID, q contract.WhatsAppPageQuery) (contract.WhatsAppMessagesResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppMessagesResponse{}, apiErr
	}
	if !chatID.Valid() {
		return contract.WhatsAppMessagesResponse{}, apiErr(contract.ErrNotFound, "chat not found")
	}
	if e.whatsapp == nil {
		return contract.WhatsAppMessagesResponse{}, e.whatsAppUnavailableErr()
	}
	page := contract.WhatsAppBridgePage{ChatID: chatID, Limit: q.Limit, ArrivalOrder: true}
	if q.Before != nil {
		page.Before = q.Before.String()
	}
	resp, err := e.whatsapp.Messages(ctx, page)
	if err != nil {
		return contract.WhatsAppMessagesResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppMessagesResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppMessage returns one WhatsApp message (GET /v1/whatsapp/messages/{message_id}).
func (e *Engine) WhatsAppMessage(ctx context.Context, deviceID contract.DeviceID, msgID contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppMessageResponse{}, apiErr
	}
	if !msgID.Valid() {
		return contract.WhatsAppMessageResponse{}, apiErr(contract.ErrNotFound, "message not found")
	}
	if e.whatsapp == nil {
		return contract.WhatsAppMessageResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Message(ctx, msgID)
	if err != nil {
		return contract.WhatsAppMessageResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppMessageResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppPhoto rejects data returned across an unlink, pause or revocation of this device.
func (e *Engine) WhatsAppPhoto(ctx context.Context, deviceID contract.DeviceID, id contract.WhatsAppMessageID) (contract.WhatsAppPhoto, *APIError) {
	gen := e.waSync.resetGen.Load()
	if err := e.checkWhatsAppActor(deviceID); err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	if !id.Valid() {
		return contract.WhatsAppPhoto{}, apiErr(contract.ErrNotFound, "message not found")
	}
	if e.whatsapp == nil {
		return contract.WhatsAppPhoto{}, e.whatsAppUnavailableErr()
	}
	photo, err := e.whatsapp.Photo(ctx, id)
	if err != nil {
		return contract.WhatsAppPhoto{}, e.mapWhatsAppBridgeErr(err)
	}
	if err := e.checkWhatsAppReply(deviceID, gen); err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	return photo, nil
}

// WhatsAppRead marks a chat read up to and including req.Through
// (POST /v1/whatsapp/chats/{chat_id}/read).
func (e *Engine) WhatsAppRead(ctx context.Context, deviceID contract.DeviceID, chatID contract.WhatsAppChatID, req contract.WhatsAppReadRequest) (contract.WhatsAppChatResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppChatResponse{}, apiErr
	}
	if !chatID.Valid() {
		return contract.WhatsAppChatResponse{}, apiErr(contract.ErrNotFound, "chat not found")
	}
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppChatResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if e.whatsapp == nil {
		return contract.WhatsAppChatResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Read(ctx, contract.WhatsAppBridgeRead{
		ChatID:     chatID,
		Through:    req.Through,
		ThroughSeq: req.ThroughSeq,
	})
	if err != nil {
		return contract.WhatsAppChatResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppChatResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppTyping sends a typing or stopped state for a chat
// (PUT /v1/whatsapp/chats/{chat_id}/typing).
func (e *Engine) WhatsAppTyping(ctx context.Context, deviceID contract.DeviceID, chatID contract.WhatsAppChatID, req contract.WhatsAppTypingRequest) *APIError {
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return apiErr
	}
	if !chatID.Valid() {
		return apiErr(contract.ErrNotFound, "chat not found")
	}
	if fe := req.Validate(); fe != nil {
		return fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if e.whatsapp == nil {
		return e.whatsAppUnavailableErr()
	}
	if err := e.whatsapp.Typing(ctx, contract.WhatsAppBridgeTyping{
		ChatID: chatID,
		State:  req.State,
	}); err != nil {
		return e.mapWhatsAppBridgeErr(err)
	}
	return nil
}

// WhatsAppSend dispatches a text or photo through link-whatsapp
// (POST /v1/whatsapp/messages or /photos). Send and lookup budgets and durable
// idempotency records live in link-whatsapp; link-callsvc validates input,
// attaches the authenticated DeviceID and DeviceName, and maps acknowledged
// messages to 201 and queued/sending/uncertain/failed to 202.
func (e *Engine) WhatsAppSend(ctx context.Context, deviceID contract.DeviceID, idempKey string, req contract.SendWhatsAppRequest) (contract.WhatsAppMessageResponse, int, *APIError) {
	gen := e.waSync.resetGen.Load()
	if !contract.ValidIdempotencyKey(idempKey) {
		return contract.WhatsAppMessageResponse{}, 0, fieldAPIErr(contract.ErrInvalidField, contract.HeaderIdempotencyKey, "Idempotency-Key must be a lowercase UUID")
	}
	target, text, fe := req.Validate()
	if fe != nil {
		return contract.WhatsAppMessageResponse{}, 0, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}

	e.mu.RLock()
	if apiErr := e.actingLocked(deviceID); apiErr != nil {
		e.mu.RUnlock()
		return contract.WhatsAppMessageResponse{}, 0, apiErr
	}
	devName := e.deviceNameLocked(deviceID)
	e.mu.RUnlock()

	if e.whatsapp == nil {
		return contract.WhatsAppMessageResponse{}, 0, e.whatsAppUnavailableErr()
	}

	breq := contract.WhatsAppBridgeSend{
		DeviceID:       deviceID,
		DeviceName:     devName,
		IdempotencyKey: idempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{
			ChatID: target.ChatID,
			To:     target.Number,
			Text:   text,
			JPEG:   req.JPEG,
		},
	}
	sent, err := e.whatsapp.Send(ctx, breq)
	if err != nil {
		return contract.WhatsAppMessageResponse{}, 0, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppMessageResponse{}, 0, apiErr
	}
	status := http.StatusAccepted
	if sent.Message.Status.Acknowledged() {
		status = http.StatusCreated
	}
	// Never log text or phone number.
	e.log.Info("whatsapp message submitted",
		"device_id", deviceID,
		"chat_id", sent.Message.ChatID,
		"message_id", sent.Message.MessageID,
		"status", sent.Message.Status,
		"replayed", sent.Replayed,
	)
	return contract.WhatsAppMessageResponse{Message: sent.Message}, status, nil
}

// WhatsAppSendLookup reconciles an earlier send attempt by this device
// without ever sending (GET /v1/whatsapp/sends/{idempotency_key}).
// Only a confirmed private 409 whatsapp_send_abandoned (mapped by the bridge
// client to 404 not_found) returns 404 to the phone.
func (e *Engine) WhatsAppSendLookup(ctx context.Context, deviceID contract.DeviceID, idempKey string) (contract.WhatsAppMessageResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppMessageResponse{}, apiErr
	}
	if !contract.ValidIdempotencyKey(idempKey) {
		return contract.WhatsAppMessageResponse{}, apiErr(contract.ErrNotFound, "no send with this key from this phone")
	}
	if e.whatsapp == nil {
		return contract.WhatsAppMessageResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.SendLookup(ctx, contract.WhatsAppBridgeSendKey{
		DeviceID:       deviceID,
		IdempotencyKey: idempKey,
	})
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppMessageResponse{}, apiErr
	}
	if err != nil {
		var be *whatsapp.BridgeError
		if errors.As(err, &be) && be.Code == contract.ErrWhatsAppSendAbandoned {
			// Defensive mapping in case a non-Client Bridge implementation
			// returned the raw private 409 whatsapp_send_abandoned code.
			return contract.WhatsAppMessageResponse{}, apiErr(contract.ErrNotFound, "no send with this key from this phone")
		}
		return contract.WhatsAppMessageResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	return resp, nil
}

// WhatsAppSearch searches chats and messages held by link-whatsapp
// (POST /v1/whatsapp/search). Per-device search rate limiting is owned and
// persisted by link-callsvc; queries are never logged.
func (e *Engine) WhatsAppSearch(ctx context.Context, deviceID contract.DeviceID, req contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	if _, fe := req.Validate(); fe != nil {
		return contract.WhatsAppSearchResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if e.whatsapp == nil {
		if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
			return contract.WhatsAppSearchResponse{}, apiErr
		}
		return contract.WhatsAppSearchResponse{}, e.whatsAppUnavailableErr()
	}
	now := e.now()
	e.mu.Lock()
	if apiErr := e.actingLocked(deviceID); apiErr != nil {
		e.mu.Unlock()
		return contract.WhatsAppSearchResponse{}, apiErr
	}
	bucket := "wa:search:" + string(deviceID)
	if ok, retry := e.limiter.Allow(bucket, contract.WhatsAppSearchPerDevice, now); !ok {
		e.mu.Unlock()
		return contract.WhatsAppSearchResponse{}, retryAPIErr(contract.ErrRateLimited, "too many WhatsApp searches; retry later", retry)
	}
	e.saveAsyncLocked("WhatsAppSearch", store.DomainState)
	e.mu.Unlock()

	resp, err := e.whatsapp.Search(ctx, req)
	if err != nil {
		return contract.WhatsAppSearchResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppSearchResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppLookup checks whether one normalized phone number is on WhatsApp
// (POST /v1/whatsapp/lookup). Lookup budgets live in link-whatsapp and share
// accounting with new-chat sends via the authenticated DeviceID supplied here.
func (e *Engine) WhatsAppLookup(ctx context.Context, deviceID contract.DeviceID, req contract.WhatsAppLookupRequest) (contract.WhatsAppLookupResponse, *APIError) {
	gen := e.waSync.resetGen.Load()
	norm, fe := req.Validate()
	if fe != nil {
		return contract.WhatsAppLookupResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppLookupResponse{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.WhatsAppLookupResponse{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Lookup(ctx, contract.WhatsAppBridgeLookup{
		DeviceID: deviceID,
		To:       norm,
	})
	if err != nil {
		return contract.WhatsAppLookupResponse{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppLookupResponse{}, apiErr
	}
	return resp, nil
}

// WhatsAppChanges returns one page of WhatsApp changes since q.Since
// (GET /v1/whatsapp/changes). Private bridge fields (notify, status, typing,
// live) are stripped before returning to the device.
func (e *Engine) WhatsAppChanges(ctx context.Context, deviceID contract.DeviceID, q contract.WhatsAppChangesQuery) (contract.WhatsAppChanges, *APIError) {
	gen := e.waSync.resetGen.Load()
	if apiErr := e.checkWhatsAppActor(deviceID); apiErr != nil {
		return contract.WhatsAppChanges{}, apiErr
	}
	if e.whatsapp == nil {
		return contract.WhatsAppChanges{}, e.whatsAppUnavailableErr()
	}
	resp, err := e.whatsapp.Changes(ctx, contract.WhatsAppBridgeChangesRequest{
		Since:  q.Since.String(),
		Limit:  q.Limit,
		WaitMS: 0,
		Live:   0,
	})
	if err != nil {
		return contract.WhatsAppChanges{}, e.mapWhatsAppBridgeErr(err)
	}
	if apiErr := e.checkWhatsAppReply(deviceID, gen); apiErr != nil {
		return contract.WhatsAppChanges{}, apiErr
	}
	// The private long poll can carry an unlinked status to the fan-out
	// loop. A phone may only receive changes while the store is linked.
	if resp.Status.State == contract.WhatsAppUnavailable {
		return contract.WhatsAppChanges{}, e.whatsAppUnavailableErr()
	}
	if !resp.Status.State.Linked() {
		return contract.WhatsAppChanges{}, apiErr(contract.ErrWhatsAppNotLinked, "no WhatsApp account is linked")
	}
	return resp.WhatsAppChanges, nil
}

// ---------------------------------------------------------------------------
// Persistent cursor helpers

func (e *Engine) whatsAppCursor() string {
	e.mu.RLock()
	cur := e.state.WhatsAppCursor
	e.mu.RUnlock()
	if cur != "" {
		if _, ok := contract.ParseWhatsAppChangesCursor(cur); !ok {
			return ""
		}
	}
	return cur
}

func (e *Engine) saveWhatsAppCursor(cur string) {
	e.saveWhatsAppCursorFor(cur, e.waSync.resetGen.Load())
}

func (e *Engine) saveWhatsAppCursorFor(cur string, gen uint64) {
	if cur != "" {
		if _, ok := contract.ParseWhatsAppChangesCursor(cur); !ok {
			return
		}
	}
	e.mu.Lock()
	if e.waSync.resetGen.Load() != gen || e.state.WhatsAppCursor == cur {
		e.mu.Unlock()
		return
	}
	e.state.WhatsAppCursor = cur
	_ = e.persistLocked("whatsapp cursor", store.DomainState)
	e.mu.Unlock()
}

func (e *Engine) clearWhatsAppCursor() {
	e.saveWhatsAppCursor("")
}

// ---------------------------------------------------------------------------
// Real-time event & push fan-out loop

// StartWhatsAppLoop starts the background WhatsApp changes long-poll, SSE hint
// fan-out, and private whatsapp.received push dispatcher when a WhatsApp bridge
// is configured. Safe to call more than once; exits promptly on Engine.Close.
func (e *Engine) StartWhatsAppLoop() {
	if e.whatsapp == nil {
		return
	}
	e.waWatchOnce.Do(func() {
		e.wg.Add(1)
		go e.runWhatsAppLoop()
	})
}

type waPushThrottleKey struct {
	chatID   contract.WhatsAppChatID
	deviceID contract.DeviceID
}

type waFanoutState struct {
	lastLive       int64
	hasLastStatus  bool
	lastStatus     contract.WhatsAppStatus
	unlinkedMode   bool
	morePending    bool
	wasUnavailable bool
	prevTyping     map[contract.WhatsAppChatID]contract.WhatsAppTypingEvent
	lastPush       map[waPushThrottleKey]time.Time
	backoff        time.Duration
}

func (e *Engine) runWhatsAppLoop() {
	defer e.wg.Done()
	defer e.waSync.backoff.Store(false)

	st := &waFanoutState{
		prevTyping: make(map[contract.WhatsAppChatID]contract.WhatsAppTypingEvent),
		lastPush:   make(map[waPushThrottleKey]time.Time),
		backoff:    e.cfg.WhatsAppBackoffBase,
	}

	for {
		if e.baseCtx.Err() != nil {
			return
		}
		if st.unlinkedMode {
			if !e.stepWhatsAppUnlinked(st) {
				return
			}
			continue
		}
		if !e.stepWhatsAppChanges(st) {
			return
		}
	}
}

func (e *Engine) stepWhatsAppUnlinked(st *waFanoutState) bool {
	status, err := e.whatsapp.Status(e.baseCtx)
	if err != nil {
		if e.baseCtx.Err() != nil {
			return false
		}
		return e.handleWhatsAppUnavailable(st)
	}
	st.backoff = e.cfg.WhatsAppBackoffBase
	st.wasUnavailable = false
	e.waSync.backoff.Store(false)

	if status.State == contract.WhatsAppUnavailable {
		return e.handleWhatsAppUnavailable(st)
	}
	e.emitWhatsAppStatusIfChanged(st, status)

	if status.State.Linked() {
		st.unlinkedMode = false
		st.lastLive = 0
		return true
	}

	wait := e.cfg.WhatsAppUnlinkedPoll
	if status.State == contract.WhatsAppLinking {
		wait = e.cfg.WhatsAppLinkingPoll
	}
	e.waSync.backoff.Store(true)
	ok := e.waitWhatsApp(wait)
	e.waSync.backoff.Store(false)
	return ok
}

func (e *Engine) stepWhatsAppChanges(st *waFanoutState) bool {
	gen := e.waSync.resetGen.Load()
	since := e.whatsAppCursor()
	bootstrapping := since == ""

	waitMS := int(e.cfg.WhatsAppChangesWait / time.Millisecond)
	if bootstrapping || st.morePending {
		waitMS = 0
	}
	req := contract.WhatsAppBridgeChangesRequest{
		Since:  since,
		Limit:  contract.DefaultWhatsAppChangesLimit,
		WaitMS: waitMS,
		Live:   st.lastLive,
		Fanout: true,
	}

	resp, err := e.whatsapp.Changes(e.baseCtx, req)
	if err != nil {
		if e.baseCtx.Err() != nil {
			return false
		}
		var be *whatsapp.BridgeError
		if errors.As(err, &be) {
			switch be.Code {
			case contract.ErrWhatsAppResyncRequired:
				// Epoch changed or cursor expired (>7d): restart from now
				// without sending pushes for historical messages.
				e.log.Info("whatsapp changes cursor expired; resyncing from now")
				e.waSync.resetGen.Add(1)
				e.clearWhatsAppCursor()
				st.lastLive = 0
				st.morePending = false
				st.backoff = e.cfg.WhatsAppBackoffBase
				st.wasUnavailable = false
				return true

			case contract.ErrWhatsAppNotLinked:
				e.waSync.resetGen.Add(1)
				e.clearWhatsAppCursor()
				st.lastLive = 0
				st.morePending = false
				st.unlinkedMode = true
				st.backoff = e.cfg.WhatsAppBackoffBase
				st.wasUnavailable = false
				e.clearWhatsAppTyping(st)
				// Fetch exact unlinked state immediately so SSE clients see
				// logged_out / unlinked / account_mismatch without delay.
				return e.stepWhatsAppUnlinked(st)
			}
		}
		return e.handleWhatsAppUnavailable(st)
	}

	if e.waSync.resetGen.Load() != gen {
		// Unlink raced with this in-flight poll; discard stale pre-unlink data.
		st.lastLive = 0
		st.morePending = false
		return true
	}

	// Guard against non-Client fake bridges returning invalid responses.
	if fe := resp.Validate(); fe != nil {
		e.log.Warn("whatsapp changes response failed validation", "field", fe.Field)
		return e.handleWhatsAppUnavailable(st)
	}

	st.backoff = e.cfg.WhatsAppBackoffBase
	st.wasUnavailable = false
	e.waSync.backoff.Store(false)
	st.lastLive = resp.Live

	// Collect enabled devices once for SSE + push fan-out.
	e.mu.RLock()
	enabled := e.enabledDevicesLocked()
	e.mu.RUnlock()

	// 1. Emit SSE hints (NEVER message text, chat bodies, numbers or QR codes).
	e.emitWhatsAppStatusIfChangedFor(st, resp.Status, enabled)
	if !bootstrapping {
		for _, ch := range resp.Chats {
			e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
				Kind:   contract.WhatsAppEventChat,
				ChatID: ch.ChatID,
			})
		}
		for _, m := range resp.Messages {
			e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
				Kind:      contract.WhatsAppEventMessage,
				MessageID: m.MessageID,
			})
		}
		if len(resp.RemovedChatIDs) > 0 || len(resp.RemovedMessageIDs) > 0 {
			e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
				Kind:              contract.WhatsAppEventRemoved,
				RemovedChatIDs:    resp.RemovedChatIDs,
				RemovedMessageIDs: resp.RemovedMessageIDs,
			})
		}
	}
	e.emitWhatsAppTypingDiff(st, resp.Typing, enabled)

	// 2. Enqueue private whatsapp.received pushes BEFORE persisting the cursor
	// so a crash before push dispatch replays the batch on restart with stable
	// delivery IDs. Never push during bootstrap/410 recovery or while paused.
	if !bootstrapping && len(resp.Notify) > 0 && resp.Status.State.Linked() && resp.Status.State != contract.WhatsAppPaused {
		e.enqueueWhatsAppPushes(st, resp, enabled, gen)
	}

	// 3. Persist the new cursor only when it changed (idle/typing/status polls
	// do not touch state.json).
	if resp.Cursor != since {
		e.saveWhatsAppCursorFor(resp.Cursor, gen)
	}

	// Catch up remaining pages immediately while More is true, guarding against
	// a broken bridge that sets More without advancing Cursor.
	if resp.More {
		if resp.Cursor == since {
			st.morePending = false
			e.log.Warn("whatsapp changes returned more=true without advancing cursor")
			return e.waitWhatsAppBackoff(st)
		}
		st.morePending = true
		return true
	}
	st.morePending = false
	return true
}

func (e *Engine) handleWhatsAppUnavailable(st *waFanoutState) bool {
	if !st.wasUnavailable {
		e.log.Info("whatsapp bridge unavailable; backing off")
		st.wasUnavailable = true
	}
	st.lastLive = 0
	st.morePending = false
	if st.hasLastStatus && st.lastStatus.State != contract.WhatsAppUnavailable {
		e.emitWhatsAppStatusIfChanged(st, contract.UnavailableWhatsAppStatus())
	}
	e.clearWhatsAppTyping(st)
	return e.waitWhatsAppBackoff(st)
}

func (e *Engine) waitWhatsAppBackoff(st *waFanoutState) bool {
	delay := st.backoff
	if delay <= 0 {
		delay = e.cfg.WhatsAppBackoffBase
	}
	next := delay * 2
	if next > e.cfg.WhatsAppBackoffMax {
		next = e.cfg.WhatsAppBackoffMax
	}
	st.backoff = next

	e.waSync.backoff.Store(true)
	ok := e.waitWhatsApp(delay)
	e.waSync.backoff.Store(false)
	return ok
}

func (e *Engine) waitWhatsApp(d time.Duration) bool {
	if d <= 0 {
		return e.baseCtx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-e.baseCtx.Done():
		return false
	case <-e.waWake:
		return e.baseCtx.Err() == nil
	case <-t.C:
		return e.baseCtx.Err() == nil
	}
}

func (e *Engine) emitWhatsAppStatusIfChanged(st *waFanoutState, next contract.WhatsAppStatus) {
	e.mu.RLock()
	enabled := e.enabledDevicesLocked()
	e.mu.RUnlock()
	e.emitWhatsAppStatusIfChangedFor(st, next, enabled)
}

func (e *Engine) emitWhatsAppStatusIfChangedFor(st *waFanoutState, next contract.WhatsAppStatus, enabled []*store.Device) {
	if st.hasLastStatus && whatsAppStatusEqual(st.lastStatus, next) {
		return
	}
	cp := cloneWhatsAppStatus(next)
	st.lastStatus = cp
	st.hasLastStatus = true
	e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
		Kind:   contract.WhatsAppEventStatus,
		Status: &cp,
	})
}

func (e *Engine) emitWhatsAppTypingDiff(st *waFanoutState, current []contract.WhatsAppTypingEvent, enabled []*store.Device) {
	nextActive := make(map[contract.WhatsAppChatID]contract.WhatsAppTypingEvent, len(current))
	for _, ev := range current {
		if ev.State == contract.WhatsAppStopped {
			if _, was := st.prevTyping[ev.ChatID]; was {
				cp := ev
				e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
					Kind:   contract.WhatsAppEventTyping,
					Typing: &cp,
				})
				delete(st.prevTyping, ev.ChatID)
			}
			continue
		}
		nextActive[ev.ChatID] = ev
		if prev, ok := st.prevTyping[ev.ChatID]; !ok || !whatsAppTypingEqual(prev, ev) {
			cp := ev
			e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
				Kind:   contract.WhatsAppEventTyping,
				Typing: &cp,
			})
		}
	}

	var gone []contract.WhatsAppChatID
	for chatID := range st.prevTyping {
		if _, ok := nextActive[chatID]; !ok {
			gone = append(gone, chatID)
		}
	}
	sort.Slice(gone, func(i, j int) bool { return gone[i] < gone[j] })
	nowSec := e.nowSec()
	for _, chatID := range gone {
		prev := st.prevTyping[chatID]
		stopped := contract.WhatsAppTypingEvent{
			ChatID:     chatID,
			State:      contract.WhatsAppStopped,
			SenderName: prev.SenderName,
			ExpiresAt:  nowSec,
		}
		e.publishWhatsAppEvent(enabled, contract.WhatsAppEvent{
			Kind:   contract.WhatsAppEventTyping,
			Typing: &stopped,
		})
	}
	st.prevTyping = nextActive
}

func (e *Engine) clearWhatsAppTyping(st *waFanoutState) {
	if len(st.prevTyping) == 0 {
		return
	}
	e.mu.RLock()
	enabled := e.enabledDevicesLocked()
	e.mu.RUnlock()
	e.emitWhatsAppTypingDiff(st, nil, enabled)
}

func (e *Engine) publishWhatsAppEvent(enabled []*store.Device, ev contract.WhatsAppEvent) {
	if len(enabled) == 0 {
		return
	}
	if fe := ev.Validate(); fe != nil {
		e.log.Warn("refused invalid whatsapp sse event", "kind", ev.Kind, "field", fe.Field)
		return
	}
	data, err := json.Marshal(ev)
	if err != nil {
		return
	}
	for _, d := range enabled {
		e.sse.publishRaw(d.ID, contract.EventWhatsApp, data, ev.Kind)
	}
}

func (e *Engine) enqueueWhatsAppPushes(st *waFanoutState, resp contract.WhatsAppBridgeChanges, enabled []*store.Device, gen uint64) {
	targets := notifyTargets(enabled, contract.PushWhatsAppReceived)
	if len(targets) == 0 {
		return
	}

	now := e.now()
	pruneWhatsAppPushThrottle(st.lastPush, now)

	mutedChats := make(map[contract.WhatsAppChatID]bool, len(resp.Chats))
	for _, c := range resp.Chats {
		if c.Muted {
			mutedChats[c.ChatID] = true
		}
	}
	byMsgID := make(map[contract.WhatsAppMessageID]contract.WhatsAppMessage, len(resp.Messages))
	for _, m := range resp.Messages {
		byMsgID[m.MessageID] = m
	}

	// Pick one deterministic representative message per qualifying chat so
	// multiple messages in the same batch coalesce to a single push per chat
	// and a crash replay produces the exact same DeliveryID.
	perChat := make(map[contract.WhatsAppChatID]contract.WhatsAppMessage)
	for _, id := range resp.Notify {
		m, ok := byMsgID[id]
		if !ok || m.Direction != contract.DirectionInbound {
			continue
		}
		if mutedChats[m.ChatID] {
			continue
		}
		if now.Sub(m.CreatedAt) > contract.WhatsAppPushMaxAge {
			continue
		}
		if cur, exists := perChat[m.ChatID]; !exists || m.Version > cur.Version || (m.Version == cur.Version && m.MessageID > cur.MessageID) {
			perChat[m.ChatID] = m
		}
	}
	if len(perChat) == 0 {
		return
	}

	chatIDs := make([]contract.WhatsAppChatID, 0, len(perChat))
	for chatID := range perChat {
		chatIDs = append(chatIDs, chatID)
	}
	sort.Slice(chatIDs, func(i, j int) bool { return chatIDs[i] < chatIDs[j] })

	for _, chatID := range chatIDs {
		msg := contract.NewWhatsAppReceivedPush(chatID, now)
		msg.SentAtMS = stableWhatsAppPushSentAtMS(perChat[chatID], now)
		for _, target := range targets {
			tKey := waPushThrottleKey{chatID: chatID, deviceID: target.DeviceID}
			if prev, ok := st.lastPush[tKey]; ok && now.Sub(prev) < contract.WhatsAppPushInterval {
				continue
			}
			devID, tok, alert := target.DeviceID, target.Token, target.Alert
			shouldContinue := func() bool {
				return e.waSync.resetGen.Load() == gen && e.deviceWantsWhatsAppPush(devID, tok, alert)
			}
			if e.push.Enqueue(e.baseCtx, target, msg, shouldContinue) {
				st.lastPush[tKey] = now
			}
		}
	}
}

func (e *Engine) deviceWantsWhatsAppPush(deviceID contract.DeviceID, token string, alert bool) bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked || !d.Enabled || !d.Push.Registered || !d.Push.WhatsAppAlerts {
		return false
	}
	if alert {
		return d.Push.AlertToken != "" && d.Push.AlertToken == token
	}
	return d.Push.Token != "" && d.Push.Token == token
}

func stableWhatsAppPushSentAtMS(m contract.WhatsAppMessage, fallback time.Time) int64 {
	secMS := m.CreatedAt.UTC().Truncate(time.Second).UnixMilli()
	if secMS <= 0 {
		return fallback.UnixMilli()
	}
	offset := m.Version % 1000
	if offset < 0 {
		offset = 0
	}
	return secMS + offset
}

func pruneWhatsAppPushThrottle(m map[waPushThrottleKey]time.Time, now time.Time) {
	if len(m) < 64 {
		return
	}
	cutoff := now.Add(-contract.WhatsAppPushInterval)
	for k, t := range m {
		if !t.After(cutoff) {
			delete(m, k)
		}
	}
}

func whatsAppStatusEqual(a, b contract.WhatsAppStatus) bool {
	return a.State == b.State &&
		a.ReadReceipts == b.ReadReceipts &&
		a.Syncing == b.Syncing &&
		a.UnreadChats == b.UnreadChats &&
		a.UnreadMessages == b.UnreadMessages &&
		a.Limits == b.Limits &&
		whatsAppAccountEqual(a.Account, b.Account) &&
		timePtrEqual(a.LastConnectedAt, b.LastConnectedAt) &&
		timePtrEqual(a.HistorySince, b.HistorySince)
}

func whatsAppAccountEqual(a, b *contract.WhatsAppAccount) bool {
	if a == nil || b == nil {
		return a == b
	}
	return a.NumberRedacted == b.NumberRedacted &&
		a.ShownAs == b.ShownAs &&
		a.LinkedAt.Equal(b.LinkedAt)
}

func timePtrEqual(a, b *time.Time) bool {
	if a == nil || b == nil {
		return a == b
	}
	return a.Equal(*b)
}

func cloneWhatsAppStatus(s contract.WhatsAppStatus) contract.WhatsAppStatus {
	out := s
	if s.Account != nil {
		acc := *s.Account
		out.Account = &acc
	}
	if s.LastConnectedAt != nil {
		t := *s.LastConnectedAt
		out.LastConnectedAt = &t
	}
	if s.HistorySince != nil {
		t := *s.HistorySince
		out.HistorySince = &t
	}
	return out
}

func whatsAppTypingEqual(a, b contract.WhatsAppTypingEvent) bool {
	return a.ChatID == b.ChatID &&
		a.State == b.State &&
		a.SenderName == b.SenderName &&
		a.ExpiresAt.Equal(b.ExpiresAt)
}
