// Package whatsapp implements link-callsvc's private Unix-socket bridge client
// to link-whatsapp (docs/call-service-api.md section 4.20, "The bridge").
//
// Only the fixed operations in contract.AllWhatsAppBridgeOps are called.
// Requests are never retried automatically, raw upstream errors are never
// forwarded, and message bodies, phone numbers, names, search queries and QR
// codes are never logged.
package whatsapp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	bridgeBaseURL = "http://link-whatsapp.unix"

	// DefaultRetryAfterSeconds is returned with 503 whatsapp_unavailable when
	// link-whatsapp is unreachable, timed out, or returned an invalid reply.
	DefaultRetryAfterSeconds = 30

	maxBridgeErrorBytes  = 16 << 10
	maxDialTimeout       = 2 * time.Second
	maxRateLimitRetryS   = 24 * 60 * 60
	maxUnavailableRetryS = 60 * 60
)

// Bridge is the typed boundary between link-callsvc and link-whatsapp.
// Production uses *Client over contract.WhatsAppBridgeSocket; tests may use
// either *Client over a temporary Unix socket or an in-memory implementation.
type Bridge interface {
	Status(ctx context.Context) (contract.WhatsAppStatus, error)
	Settings(ctx context.Context, req contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error)
	Link(ctx context.Context) (contract.WhatsAppLinkCode, error)
	Unlink(ctx context.Context, req contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error)
	Chats(ctx context.Context, req contract.WhatsAppBridgePage) (contract.WhatsAppChatsResponse, error)
	Chat(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChatResponse, error)
	Messages(ctx context.Context, req contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error)
	Message(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error)
	Photo(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppPhoto, error)
	Send(ctx context.Context, req contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error)
	SendLookup(ctx context.Context, req contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error)
	Read(ctx context.Context, req contract.WhatsAppBridgeRead) (contract.WhatsAppChatResponse, error)
	Typing(ctx context.Context, req contract.WhatsAppBridgeTyping) error
	Search(ctx context.Context, req contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, error)
	Lookup(ctx context.Context, req contract.WhatsAppBridgeLookup) (contract.WhatsAppLookupResponse, error)
	Changes(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error)
}

// BridgeError is a validated, sanitized error returned by the WhatsApp bridge.
// Message is always fixed English owned by link-callsvc; raw upstream text is
// never echoed.
type BridgeError struct {
	Code        contract.ErrorCode
	Message     string
	Field       string
	RetryAfter  int  // seconds; set for rate_limited and whatsapp_unavailable
	Unavailable bool // true when link-whatsapp is absent, timed out, or answered invalidly
}

func (e *BridgeError) Error() string {
	return fmt.Sprintf("whatsapp bridge: %s", e.Code)
}

// IsUnavailable reports whether err represents an unreachable, slow, or
// malfunctioning link-whatsapp service.
func IsUnavailable(err error) bool {
	var be *BridgeError
	return errors.As(err, &be) && (be.Unavailable || be.Code == contract.ErrWhatsAppUnavailable)
}

// UnavailableError constructs the standard 503 whatsapp_unavailable error.
func UnavailableError(retryAfterS int) *BridgeError {
	if retryAfterS < 1 {
		retryAfterS = DefaultRetryAfterSeconds
	}
	if retryAfterS > maxUnavailableRetryS {
		retryAfterS = maxUnavailableRetryS
	}
	return &BridgeError{
		Code:        contract.ErrWhatsAppUnavailable,
		Message:     fixedBridgeMessage(contract.ErrWhatsAppUnavailable, ""),
		RetryAfter:  retryAfterS,
		Unavailable: true,
	}
}

// Option customizes a Client.
type Option func(*Client)

// WithTimeout overrides contract.WhatsAppBridgeTimeout (base timeout per op).
func WithTimeout(d time.Duration) Option {
	return func(c *Client) {
		if d > 0 {
			c.baseTimeout = d
		}
	}
}

// WithSendAckWait overrides contract.WhatsAppSendAckWait added to send's timeout.
func WithSendAckWait(d time.Duration) Option {
	return func(c *Client) {
		if d > 0 {
			c.sendAckWait = d
		}
	}
}

// WithLogger sets the structured logger used for safe protocol diagnostics.
func WithLogger(l *slog.Logger) Option {
	return func(c *Client) {
		if l != nil {
			c.log = l
		}
	}
}

// Client calls link-whatsapp over its private local Unix domain socket using
// HTTP/1.1 with keep-alives disabled so net/http never auto-replays any POST.
type Client struct {
	socketPath  string
	baseTimeout time.Duration
	sendAckWait time.Duration
	log         *slog.Logger
	httpClient  *http.Client
}

// NewClient constructs a Unix-socket bridge client for socketPath.
func NewClient(socketPath string, opts ...Option) *Client {
	c := &Client{
		socketPath:  socketPath,
		baseTimeout: contract.WhatsAppBridgeTimeout,
		sendAckWait: contract.WhatsAppSendAckWait,
		log:         slog.Default(),
	}
	for _, opt := range opts {
		opt(c)
	}
	dialTimeout := maxDialTimeout
	if c.baseTimeout < dialTimeout {
		dialTimeout = c.baseTimeout
	}
	transport := &http.Transport{
		Proxy:              nil,
		DisableKeepAlives:  true,
		DisableCompression: true,
		MaxIdleConns:       -1,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			if err := verifyUnixSocket(c.socketPath); err != nil {
				return nil, err
			}
			d := net.Dialer{Timeout: dialTimeout}
			return d.DialContext(ctx, "unix", c.socketPath)
		},
	}
	c.httpClient = &http.Client{
		Transport: transport,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	return c
}

func verifyUnixSocket(path string) error {
	if path == "" {
		return errors.New("empty bridge socket path")
	}
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || info.Mode()&os.ModeSocket == 0 {
		return errors.New("bridge path is not a unix socket")
	}
	return nil
}

func (c *Client) Status(ctx context.Context) (contract.WhatsAppStatus, error) {
	var out contract.WhatsAppStatus
	if err := c.do(ctx, contract.BridgeOpStatus, struct{}{}, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppStatus{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppStatus{}, c.invalidResponse(contract.BridgeOpStatus, fe.Field)
	}
	return out, nil
}

func (c *Client) Settings(ctx context.Context, req contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppStatus{}, localFieldError(fe)
	}
	var out contract.WhatsAppStatus
	if err := c.do(ctx, contract.BridgeOpSettings, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppStatus{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppStatus{}, c.invalidResponse(contract.BridgeOpSettings, fe.Field)
	}
	return out, nil
}

func (c *Client) Link(ctx context.Context) (contract.WhatsAppLinkCode, error) {
	var out contract.WhatsAppLinkCode
	if err := c.do(ctx, contract.BridgeOpLink, struct{}{}, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppLinkCode{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppLinkCode{}, c.invalidResponse(contract.BridgeOpLink, fe.Field)
	}
	return out, nil
}

func (c *Client) Unlink(ctx context.Context, req contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppUnlinkResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppUnlinkResponse
	if err := c.do(ctx, contract.BridgeOpUnlink, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppUnlinkResponse{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppUnlinkResponse{}, c.invalidResponse(contract.BridgeOpUnlink, fe.Field)
	}
	return out, nil
}

func (c *Client) Chats(ctx context.Context, req contract.WhatsAppBridgePage) (contract.WhatsAppChatsResponse, error) {
	if req.ChatID != "" {
		return contract.WhatsAppChatsResponse{}, localFieldError(&contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"})
	}
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppChatsResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppChatsResponse
	if err := c.do(ctx, contract.BridgeOpChats, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppChatsResponse{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppChatsResponse{}, c.invalidResponse(contract.BridgeOpChats, fe.Field)
	}
	return out, nil
}

func (c *Client) Chat(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChatResponse, error) {
	if !id.Valid() {
		return contract.WhatsAppChatResponse{}, &BridgeError{Code: contract.ErrNotFound, Message: "chat not found"}
	}
	var out contract.WhatsAppChatResponse
	if err := c.do(ctx, contract.BridgeOpChat, contract.WhatsAppBridgeChat{ChatID: id}, c.baseTimeout, true, &out); err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	if fe := out.Chat.Validate(); fe != nil {
		return contract.WhatsAppChatResponse{}, c.invalidResponse(contract.BridgeOpChat, fe.Field)
	}
	if out.Chat.ChatID != id {
		return contract.WhatsAppChatResponse{}, c.invalidResponse(contract.BridgeOpChat, "chat_id")
	}
	return out, nil
}

func (c *Client) Messages(ctx context.Context, req contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error) {
	if !req.ChatID.Valid() {
		return contract.WhatsAppMessagesResponse{}, &BridgeError{Code: contract.ErrNotFound, Message: "chat not found"}
	}
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppMessagesResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppMessagesResponse
	if err := c.do(ctx, contract.BridgeOpMessages, req, c.baseTimeout, true, &out); err != nil {
		return contract.WhatsAppMessagesResponse{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppMessagesResponse{}, c.invalidResponse(contract.BridgeOpMessages, fe.Field)
	}
	if out.Chat.ChatID != req.ChatID {
		return contract.WhatsAppMessagesResponse{}, c.invalidResponse(contract.BridgeOpMessages, "chat.chat_id")
	}
	return out, nil
}

func (c *Client) Message(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error) {
	if !id.Valid() {
		return contract.WhatsAppMessageResponse{}, &BridgeError{Code: contract.ErrNotFound, Message: "message not found"}
	}
	var out contract.WhatsAppMessageResponse
	if err := c.do(ctx, contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: id}, c.baseTimeout, true, &out); err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	if fe := out.Message.Validate(); fe != nil {
		return contract.WhatsAppMessageResponse{}, c.invalidResponse(contract.BridgeOpMessage, fe.Field)
	}
	if out.Message.MessageID != id {
		return contract.WhatsAppMessageResponse{}, c.invalidResponse(contract.BridgeOpMessage, "message_id")
	}
	return out, nil
}

func (c *Client) Photo(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppPhoto, error) {
	if !id.Valid() {
		return contract.WhatsAppPhoto{}, &BridgeError{Code: contract.ErrNotFound, Message: "message not found"}
	}
	var photo contract.WhatsAppPhoto
	if err := c.do(ctx, contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: id}, c.baseTimeout, true, &photo); err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	if fe := contract.ValidateWhatsAppPhoto(photo.JPEG); fe != nil {
		return contract.WhatsAppPhoto{}, c.invalidResponse(contract.BridgeOpPhoto, fe.Field)
	}
	return photo, nil
}

func (c *Client) Send(ctx context.Context, req contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppBridgeSent{}, localFieldError(fe)
	}
	op, kind := contract.BridgeOpSend, contract.WhatsAppKindText
	if req.JPEG != nil {
		op, kind = contract.BridgeOpSendPhoto, contract.WhatsAppKindPhoto
	}
	var out contract.WhatsAppBridgeSent
	// Only a send targeting an existing chat_id may legitimately receive 404 not_found.
	// A send by phone number returning 404 is ambiguous/unsupported and becomes 503.
	allowNotFound := req.ChatID != ""
	timeout := c.baseTimeout + c.sendAckWait
	if err := c.do(ctx, op, req, timeout, allowNotFound, &out); err != nil {
		return contract.WhatsAppBridgeSent{}, err
	}
	if fe := out.Message.Validate(); fe != nil {
		return contract.WhatsAppBridgeSent{}, c.invalidResponse(op, fe.Field)
	}
	if out.Message.Kind != kind {
		return contract.WhatsAppBridgeSent{}, c.invalidResponse(op, "kind")
	}
	if out.Message.Direction != contract.DirectionOutbound {
		return contract.WhatsAppBridgeSent{}, c.invalidResponse(op, "direction")
	}
	if req.ChatID != "" && out.Message.ChatID != req.ChatID {
		return contract.WhatsAppBridgeSent{}, c.invalidResponse(op, "chat_id")
	}
	if out.Message.Origin != contract.WhatsAppFromLink || out.Message.SentBy == nil || out.Message.SentBy.DeviceID != req.DeviceID {
		return contract.WhatsAppBridgeSent{}, c.invalidResponse(op, "sent_by")
	}
	return out, nil
}

func (c *Client) SendLookup(ctx context.Context, req contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppMessageResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppMessageResponse
	// allowNotFound is ALWAYS false for send_lookup: an upstream 404 is ambiguous
	// (e.g. unknown bridge route) and MUST become 503 whatsapp_unavailable.
	// Only a confirmed private 409 whatsapp_send_abandoned maps to public 404 not_found.
	if err := c.do(ctx, contract.BridgeOpSendLookup, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppMessageResponse{}, err
	}
	if fe := out.Message.Validate(); fe != nil {
		return contract.WhatsAppMessageResponse{}, c.invalidResponse(contract.BridgeOpSendLookup, fe.Field)
	}
	if out.Message.Direction != contract.DirectionOutbound {
		return contract.WhatsAppMessageResponse{}, c.invalidResponse(contract.BridgeOpSendLookup, "direction")
	}
	if out.Message.Origin != contract.WhatsAppFromLink || out.Message.SentBy == nil || out.Message.SentBy.DeviceID != req.DeviceID {
		return contract.WhatsAppMessageResponse{}, c.invalidResponse(contract.BridgeOpSendLookup, "sent_by")
	}
	return out, nil
}

func (c *Client) Read(ctx context.Context, req contract.WhatsAppBridgeRead) (contract.WhatsAppChatResponse, error) {
	if !req.ChatID.Valid() {
		return contract.WhatsAppChatResponse{}, &BridgeError{Code: contract.ErrNotFound, Message: "chat not found"}
	}
	if fe := (contract.WhatsAppReadRequest{Through: req.Through, ThroughSeq: req.ThroughSeq}).Validate(); fe != nil {
		return contract.WhatsAppChatResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppChatResponse
	if err := c.do(ctx, contract.BridgeOpRead, req, c.baseTimeout, true, &out); err != nil {
		return contract.WhatsAppChatResponse{}, err
	}
	if fe := out.Chat.Validate(); fe != nil {
		return contract.WhatsAppChatResponse{}, c.invalidResponse(contract.BridgeOpRead, fe.Field)
	}
	if out.Chat.ChatID != req.ChatID {
		return contract.WhatsAppChatResponse{}, c.invalidResponse(contract.BridgeOpRead, "chat_id")
	}
	return out, nil
}

func (c *Client) Typing(ctx context.Context, req contract.WhatsAppBridgeTyping) error {
	if !req.ChatID.Valid() {
		return &BridgeError{Code: contract.ErrNotFound, Message: "chat not found"}
	}
	if fe := (contract.WhatsAppTypingRequest{State: req.State}).Validate(); fe != nil {
		return localFieldError(fe)
	}
	var out map[string]json.RawMessage
	if err := c.do(ctx, contract.BridgeOpTyping, req, c.baseTimeout, true, &out); err != nil {
		return err
	}
	if out == nil {
		return c.invalidResponse(contract.BridgeOpTyping, "body")
	}
	return nil
}

func (c *Client) Search(ctx context.Context, req contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, error) {
	if _, fe := req.Validate(); fe != nil {
		return contract.WhatsAppSearchResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppSearchResponse
	if err := c.do(ctx, contract.BridgeOpSearch, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppSearchResponse{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppSearchResponse{}, c.invalidResponse(contract.BridgeOpSearch, fe.Field)
	}
	return out, nil
}

func (c *Client) Lookup(ctx context.Context, req contract.WhatsAppBridgeLookup) (contract.WhatsAppLookupResponse, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppLookupResponse{}, localFieldError(fe)
	}
	var out contract.WhatsAppLookupResponse
	if err := c.do(ctx, contract.BridgeOpLookup, req, c.baseTimeout, false, &out); err != nil {
		return contract.WhatsAppLookupResponse{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppLookupResponse{}, c.invalidResponse(contract.BridgeOpLookup, fe.Field)
	}
	return out, nil
}

func (c *Client) Changes(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
	if fe := req.Validate(); fe != nil {
		return contract.WhatsAppBridgeChanges{}, localFieldError(fe)
	}
	timeout := c.baseTimeout + time.Duration(req.WaitMS)*time.Millisecond
	var out contract.WhatsAppBridgeChanges
	if err := c.do(ctx, contract.BridgeOpChanges, req, timeout, false, &out); err != nil {
		return contract.WhatsAppBridgeChanges{}, err
	}
	if fe := out.Validate(); fe != nil {
		return contract.WhatsAppBridgeChanges{}, c.invalidResponse(contract.BridgeOpChanges, fe.Field)
	}
	return out, nil
}

func (c *Client) do(ctx context.Context, op contract.WhatsAppBridgeOp, body any, timeout time.Duration, allowNotFound bool, dst any) error {
	if _, ok := contract.ParseWhatsAppBridgePath(op.Path()); !ok {
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	// Upload/download may take 30 s at WhatsApp. Keep text and status
	// deadlines independent of a slow photo transfer.
	if op == contract.BridgeOpPhoto || op == contract.BridgeOpSendPhoto {
		timeout += contract.WhatsAppBridgePhotoExtra
	}
	limit := contract.WhatsAppBridgeMaxRequestBytes
	if op == contract.BridgeOpSendPhoto {
		limit = contract.WhatsAppBridgeMaxPhotoRequestBytes
	}
	if len(payload) > limit {
		c.log.Warn("whatsapp bridge request exceeds cap", "op", op, "bytes", len(payload))
		return UnavailableError(DefaultRetryAfterSeconds)
	}

	opCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	// Wrap bytes.NewReader in io.NopCloser and keep GetBody nil so net/http can
	// never automatically replay a POST request on any transport failure.
	req, err := http.NewRequestWithContext(opCtx, http.MethodPost, bridgeBaseURL+op.Path(), io.NopCloser(bytes.NewReader(payload)))
	if err != nil {
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	req.GetBody = nil
	req.ContentLength = int64(len(payload))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		if ctx.Err() != nil && errors.Is(ctx.Err(), context.Canceled) {
			return ctx.Err()
		}
		if errors.Is(opCtx.Err(), context.DeadlineExceeded) {
			c.log.Warn("whatsapp bridge request timed out", "op", op)
		}
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	defer resp.Body.Close()

	if resp.StatusCode == http.StatusOK {
		raw, err := readBounded(resp.Body, contract.WhatsAppBridgeMaxResponseBytes)
		if err != nil {
			if ctx.Err() != nil && errors.Is(ctx.Err(), context.Canceled) {
				return ctx.Err()
			}
			c.log.Warn("whatsapp bridge response unreadable", "op", op, "reason", classifyReadErr(err, opCtx))
			return UnavailableError(DefaultRetryAfterSeconds)
		}
		if err := decodeJSONObject(raw, dst); err != nil {
			c.log.Warn("whatsapp bridge response malformed json", "op", op)
			return UnavailableError(DefaultRetryAfterSeconds)
		}
		return nil
	}

	raw, err := readBounded(resp.Body, maxBridgeErrorBytes)
	if err != nil {
		if ctx.Err() != nil && errors.Is(ctx.Err(), context.Canceled) {
			return ctx.Err()
		}
		c.log.Warn("whatsapp bridge error body unreadable", "op", op, "status", resp.StatusCode, "reason", classifyReadErr(err, opCtx))
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	return c.mapErrorResponse(op, resp.StatusCode, resp.Header.Get(contract.HeaderRetryAfter), raw, allowNotFound)
}

var errResponseTooLarge = errors.New("bridge response exceeds limit")

func readBounded(r io.Reader, limit int64) ([]byte, error) {
	raw, err := io.ReadAll(io.LimitReader(r, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(raw)) > limit {
		return nil, errResponseTooLarge
	}
	return raw, nil
}

func classifyReadErr(err error, ctx context.Context) string {
	switch {
	case errors.Is(err, errResponseTooLarge):
		return "response_too_large"
	case errors.Is(ctx.Err(), context.DeadlineExceeded):
		return "timeout"
	default:
		return "read_error"
	}
}

// decodeJSONObject decodes a single JSON object while ignoring unknown fields
// (bridge forward compatibility) and rejecting null, non-objects, and trailing data.
func decodeJSONObject(raw []byte, dst any) error {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 || trimmed[0] != '{' {
		return errors.New("not a JSON object")
	}
	dec := json.NewDecoder(bytes.NewReader(trimmed))
	if err := dec.Decode(dst); err != nil {
		return err
	}
	var trailing any
	if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
		return errors.New("trailing JSON data")
	}
	return nil
}

func (c *Client) invalidResponse(op contract.WhatsAppBridgeOp, field string) *BridgeError {
	c.log.Warn("whatsapp bridge response failed validation", "op", op, "field", field)
	return UnavailableError(DefaultRetryAfterSeconds)
}

func (c *Client) mapErrorResponse(op contract.WhatsAppBridgeOp, status int, retryHeader string, raw []byte, allowNotFound bool) *BridgeError {
	var er contract.ErrorResponse
	if err := decodeJSONObject(raw, &er); err != nil || er.Error.Code == "" {
		c.log.Warn("whatsapp bridge returned malformed error", "op", op, "status", status)
		return UnavailableError(DefaultRetryAfterSeconds)
	}
	code := er.Error.Code
	// Require exact agreement between the bridge HTTP status and the contract code
	// so ambiguous or mismatched upstream responses never leak misleading states.
	if status != code.HTTPStatus() {
		c.log.Warn("whatsapp bridge status mismatched error code", "op", op, "status", status)
		return UnavailableError(DefaultRetryAfterSeconds)
	}

	// Special safety rule: ONLY a confirmed private 409 whatsapp_send_abandoned on
	// send_lookup translates to public 404 not_found (key fenced; safe to retry
	// with a new key). Any private 404 on send_lookup is ambiguous -> 503.
	if op == contract.BridgeOpSendLookup {
		switch code {
		case contract.ErrWhatsAppSendAbandoned:
			return &BridgeError{
				Code:    contract.ErrNotFound,
				Message: "no send with this key from this phone",
			}
		case contract.ErrWhatsAppNotLinked, contract.ErrWhatsAppResyncRequired:
			return &BridgeError{Code: code, Message: fixedBridgeMessage(code, "")}
		case contract.ErrWhatsAppUnavailable:
			return UnavailableError(parseRetrySeconds(er.Error.RetryAfterSeconds, retryHeader, DefaultRetryAfterSeconds, maxUnavailableRetryS))
		default:
			c.log.Warn("whatsapp bridge returned unexpected error for send_lookup", "status", status)
			return UnavailableError(DefaultRetryAfterSeconds)
		}
	}

	if !opAllowsBridgeError(op, code, allowNotFound) {
		c.log.Warn("whatsapp bridge returned disallowed error for op", "op", op, "status", status)
		return UnavailableError(DefaultRetryAfterSeconds)
	}

	switch code {
	case contract.ErrWhatsAppUnavailable:
		return UnavailableError(parseRetrySeconds(er.Error.RetryAfterSeconds, retryHeader, DefaultRetryAfterSeconds, maxUnavailableRetryS))
	case contract.ErrRateLimited:
		return &BridgeError{
			Code:       contract.ErrRateLimited,
			Message:    fixedBridgeMessage(code, ""),
			RetryAfter: parseRetrySeconds(er.Error.RetryAfterSeconds, retryHeader, 5, maxRateLimitRetryS),
		}
	case contract.ErrInvalidField:
		field := sanitizeBridgeField(er.Error.Field)
		if field == "" {
			c.log.Warn("whatsapp bridge returned invalid_field with unsafe field name", "op", op)
			return UnavailableError(DefaultRetryAfterSeconds)
		}
		return &BridgeError{
			Code:    contract.ErrInvalidField,
			Field:   field,
			Message: fixedBridgeMessage(code, field),
		}
	case contract.ErrNotFound:
		return &BridgeError{
			Code:    contract.ErrNotFound,
			Message: notFoundMessage(op),
		}
	default:
		return &BridgeError{
			Code:    code,
			Message: fixedBridgeMessage(code, ""),
		}
	}
}

func opAllowsBridgeError(op contract.WhatsAppBridgeOp, code contract.ErrorCode, allowNotFound bool) bool {
	if code == contract.ErrWhatsAppUnavailable {
		return true
	}
	switch op {
	case contract.BridgeOpStatus:
		return false
	case contract.BridgeOpSettings:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpLink:
		return code == contract.ErrWhatsAppAlreadyLinked || code == contract.ErrRateLimited
	case contract.BridgeOpUnlink:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpChats:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpChat:
		return (allowNotFound && code == contract.ErrNotFound) || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpMessages:
		return code == contract.ErrInvalidField || (allowNotFound && code == contract.ErrNotFound) || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpPhoto:
		return (allowNotFound && code == contract.ErrNotFound) || code == contract.ErrWhatsAppNotLinked || code == contract.ErrWhatsAppPaused
	case contract.BridgeOpMessage:
		return (allowNotFound && code == contract.ErrNotFound) || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpSend, contract.BridgeOpSendPhoto:
		switch code {
		case contract.ErrInvalidField, contract.ErrIdempotencyKeyReused, contract.ErrRateLimited,
			contract.ErrWhatsAppNotLinked, contract.ErrWhatsAppPaused, contract.ErrWhatsAppCannotSend,
			contract.ErrWhatsAppNotOnWhatsApp, contract.ErrWhatsAppSendAbandoned, contract.ErrWhatsAppResyncRequired:
			return true
		case contract.ErrNotFound:
			return allowNotFound
		}
		return false
	case contract.BridgeOpRead:
		return code == contract.ErrInvalidField || (allowNotFound && code == contract.ErrNotFound) ||
			code == contract.ErrWhatsAppNotLinked || code == contract.ErrWhatsAppPaused
	case contract.BridgeOpTyping:
		return code == contract.ErrInvalidField || (allowNotFound && code == contract.ErrNotFound) || code == contract.ErrWhatsAppNotLinked
	case contract.BridgeOpSearch:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked || code == contract.ErrRateLimited
	case contract.BridgeOpLookup:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked ||
			code == contract.ErrWhatsAppPaused || code == contract.ErrRateLimited
	case contract.BridgeOpChanges:
		return code == contract.ErrInvalidField || code == contract.ErrWhatsAppNotLinked || code == contract.ErrWhatsAppResyncRequired
	}
	return false
}

func parseRetrySeconds(bodySecs int, headerVal string, def, max int) int {
	secs := bodySecs
	if secs <= 0 && headerVal != "" {
		if n, err := strconv.Atoi(strings.TrimSpace(headerVal)); err == nil && n > 0 {
			secs = n
		}
	}
	if secs <= 0 {
		secs = def
	}
	if secs > max {
		secs = max
	}
	return secs
}

var allowedBridgeFields = map[string]bool{
	"paused":          true,
	"read_receipts":   true,
	"confirm":         true,
	"limit":           true,
	"before":          true,
	"since":           true,
	"chat_id":         true,
	"message_id":      true,
	"idempotency_key": true,
	"Idempotency-Key": true,
	"to":              true,
	"text":            true,
	"jpeg":            true,
	"through":         true,
	"state":           true,
	"query":           true,
}

func sanitizeBridgeField(field string) string {
	if allowedBridgeFields[field] {
		return field
	}
	return ""
}

func localFieldError(fe *contract.FieldError) *BridgeError {
	return &BridgeError{
		Code:    fe.Code,
		Field:   fe.Field,
		Message: fixedBridgeMessage(fe.Code, fe.Field),
	}
}

func notFoundMessage(op contract.WhatsAppBridgeOp) string {
	switch op {
	case contract.BridgeOpChat, contract.BridgeOpMessages, contract.BridgeOpTyping, contract.BridgeOpSend, contract.BridgeOpSendPhoto:
		return "chat not found"
	case contract.BridgeOpMessage, contract.BridgeOpPhoto:
		return "message not found"
	case contract.BridgeOpRead:
		return "chat or message not found"
	default:
		return "not found"
	}
}

func fixedBridgeMessage(code contract.ErrorCode, field string) string {
	switch code {
	case contract.ErrWhatsAppUnavailable:
		return "WhatsApp on Link is not reachable; retry later"
	case contract.ErrWhatsAppNotLinked:
		return "no WhatsApp account is linked"
	case contract.ErrWhatsAppAlreadyLinked:
		return "a WhatsApp account is already linked; unlink it first"
	case contract.ErrWhatsAppPaused:
		return "WhatsApp is paused on Link; nothing was sent"
	case contract.ErrWhatsAppCannotSend:
		return "cannot send to this WhatsApp chat right now"
	case contract.ErrWhatsAppNotOnWhatsApp:
		return "the number has no WhatsApp account"
	case contract.ErrWhatsAppSendAbandoned:
		return "this send was looked up before it arrived and was not made; send again with a new key"
	case contract.ErrWhatsAppResyncRequired:
		return "the previous WhatsApp history is no longer available. Refresh the chats"
	case contract.ErrIdempotencyKeyReused:
		return "Idempotency-Key was already used for a different request"
	case contract.ErrRateLimited:
		return "too many WhatsApp requests; retry later"
	case contract.ErrInvalidField:
		if field != "" {
			return "invalid " + field
		}
		return "invalid request field"
	case contract.ErrNotFound:
		return "not found"
	default:
		return "WhatsApp request failed"
	}
}
