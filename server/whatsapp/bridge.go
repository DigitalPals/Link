package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"syscall"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The bridge: link-callsvc's private way in (docs/call-service-api.md 4.20,
// "The bridge"; contract/whatsapp_bridge.go). HTTP/1.1 over a Unix socket
// next to the control socket, root peers only (SO_PEERCRED), no TCP. Every
// operation is POST /bridge/v1/<op> with a bounded JSON body; the answers
// are the contract's DTOs or its ErrorResponse, never with personal data,
// never cached.

const (
	bridgeSocketName  = "bridge.sock"
	bridgeMaxInFlight = 32
	// bridgeMaxPhotoOps bounds the photo operations at once: each may
	// hold a photo in memory several times over.
	bridgeMaxPhotoOps = 4
)

// defaultBridgeSocket is the bridge socket beside the control socket: in
// production /run/link-whatsapp/bridge.sock (contract.WhatsAppBridgeSocket).
func defaultBridgeSocket(controlSocket string) string {
	return filepath.Join(filepath.Dir(controlSocket), bridgeSocketName)
}

// bridgeMessages are the fixed English messages of the bridge's errors.
var bridgeMessages = map[contract.ErrorCode]string{
	contract.ErrBadRequest:             "the request is not valid JSON for this operation",
	contract.ErrPayloadTooLarge:        "the request body is too large",
	contract.ErrNotFound:               "not found",
	contract.ErrMethodNotAllowed:       "use POST",
	contract.ErrInvalidField:           "a field is not valid",
	contract.ErrIdempotencyKeyReused:   "this key was used for another message",
	contract.ErrRateLimited:            "too many requests; try again later",
	contract.ErrInternal:               "internal error",
	contract.ErrWhatsAppUnavailable:    "WhatsApp is not available on Link right now",
	contract.ErrWhatsAppNotLinked:      "no WhatsApp account is linked",
	contract.ErrWhatsAppAlreadyLinked:  "a WhatsApp account is linked; unlink it first",
	contract.ErrWhatsAppPaused:         "WhatsApp is paused on Link",
	contract.ErrWhatsAppCannotSend:     "Link cannot send this message now",
	contract.ErrWhatsAppNotOnWhatsApp:  "this number is not on WhatsApp",
	contract.ErrWhatsAppSendAbandoned:  "this send was looked up before it arrived and was not made; send again with a new key",
	contract.ErrWhatsAppResyncRequired: "read the WhatsApp chats again",
}

type bridgeServer struct {
	socketPath string
	listener   *peerCredListener
	httpServer *http.Server
}

func startBridgeServer(socketPath string, allowedUID uint32, svc *service) (*bridgeServer, error) {
	if err := prepareSocketPath(socketPath); err != nil {
		return nil, err
	}
	absSock, err := filepath.Abs(socketPath)
	if err != nil {
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	addr, err := net.ResolveUnixAddr("unix", absSock)
	if err != nil {
		return nil, newAPIError(500, ErrCodeSocket)
	}
	unixLis, err := net.ListenUnix("unix", addr)
	if err != nil {
		return nil, newAPIError(500, ErrCodeSocket)
	}
	unixLis.SetUnlinkOnClose(false)
	fail := func(code ErrorCode) (*bridgeServer, error) {
		_ = unixLis.Close()
		_ = os.Remove(absSock)
		return nil, newAPIError(500, code)
	}
	if err := os.Chmod(absSock, 0o600); err != nil {
		return fail(ErrCodeInvalidPermissions)
	}
	info, err := os.Lstat(absSock)
	if err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		return fail(ErrCodeInvalidPermissions)
	}
	if st, ok := info.Sys().(*syscall.Stat_t); !ok || st.Uid != uint32(os.Geteuid()) {
		return fail(ErrCodeInvalidPermissions)
	}
	pcl := &peerCredListener{UnixListener: unixLis, allowedUID: allowedUID}
	srv := &http.Server{
		Handler:           newBridgeHandler(svc),
		ErrorLog:          log.New(io.Discard, "", 0),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		// A changes long poll waits up to WhatsAppBridgeMaxWaitMS, a send
		// up to WhatsAppSendAckWait after a lookup.
		WriteTimeout:   time.Duration(contract.WhatsAppBridgeMaxWaitMS)*time.Millisecond + 30*time.Second,
		IdleTimeout:    60 * time.Second,
		MaxHeaderBytes: 8 << 10,
	}
	bs := &bridgeServer{socketPath: absSock, listener: pcl, httpServer: srv}
	go func() { _ = srv.Serve(pcl) }()
	return bs, nil
}

func (b *bridgeServer) Shutdown(ctx context.Context) error {
	if b == nil {
		return nil
	}
	err := b.httpServer.Shutdown(ctx)
	if err != nil {
		_ = b.httpServer.Close()
	}
	if info, lerr := os.Lstat(b.socketPath); lerr == nil && info.Mode()&os.ModeSocket != 0 {
		_ = os.Remove(b.socketPath)
	}
	return err
}

// bridgeOp decodes, validates and runs one operation.
type bridgeOp func(ctx context.Context, svc *service, body []byte) (any, error)

func decodeInto[T any](body []byte) (T, error) {
	var v T
	if len(bytes.TrimSpace(body)) == 0 {
		body = []byte("{}")
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	if err := dec.Decode(&v); err != nil {
		return v, bErr(contract.ErrBadRequest)
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		return v, bErr(contract.ErrBadRequest)
	}
	return v, nil
}

func fieldError(fe *contract.FieldError) error {
	if fe == nil {
		return nil
	}
	return &bridgeErr{code: fe.Code, field: fe.Field}
}

func op[T any, R any](validate func(T) *contract.FieldError, run func(*service, context.Context, T) (R, error)) bridgeOp {
	return func(ctx context.Context, svc *service, body []byte) (any, error) {
		req, err := decodeInto[T](body)
		if err != nil {
			return nil, err
		}
		if validate != nil {
			if err := fieldError(validate(req)); err != nil {
				return nil, err
			}
		}
		return run(svc, ctx, req)
	}
}

type emptyRequest struct{}

var bridgeOps = map[contract.WhatsAppBridgeOp]bridgeOp{
	contract.BridgeOpStatus: op(nil, func(s *service, ctx context.Context, _ emptyRequest) (contract.WhatsAppStatus, error) {
		return s.bridgeStatus(ctx)
	}),
	contract.BridgeOpSettings: op(contract.WhatsAppSettingsPatch.Validate, (*service).bridgeSettings),
	contract.BridgeOpLink: op(nil, func(s *service, ctx context.Context, _ emptyRequest) (contract.WhatsAppLinkCode, error) {
		return s.bridgeLink(ctx)
	}),
	contract.BridgeOpUnlink: op(contract.WhatsAppUnlinkRequest.Validate, func(s *service, ctx context.Context, _ contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error) {
		return s.bridgeUnlink(ctx)
	}),
	contract.BridgeOpChats: op(func(p contract.WhatsAppBridgePage) *contract.FieldError {
		if p.ChatID != "" {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return p.Validate()
	}, (*service).bridgeChats),
	contract.BridgeOpChat: op(func(c contract.WhatsAppBridgeChat) *contract.FieldError {
		if !c.ChatID.Valid() {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return nil
	}, func(s *service, ctx context.Context, c contract.WhatsAppBridgeChat) (contract.WhatsAppChatResponse, error) {
		return s.bridgeChat(ctx, c.ChatID)
	}),
	contract.BridgeOpMessages: op(func(p contract.WhatsAppBridgePage) *contract.FieldError {
		if p.ChatID == "" {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return p.Validate()
	}, (*service).bridgeMessages),
	contract.BridgeOpMessage: op(func(m contract.WhatsAppBridgeMessage) *contract.FieldError {
		if !m.MessageID.Valid() {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "message_id"}
		}
		return nil
	}, func(s *service, ctx context.Context, m contract.WhatsAppBridgeMessage) (contract.WhatsAppMessageResponse, error) {
		return s.bridgeMessage(ctx, m.MessageID)
	}),
	contract.BridgeOpPhoto: op(func(m contract.WhatsAppBridgeMessage) *contract.FieldError {
		if !m.MessageID.Valid() {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "message_id"}
		}
		return nil
	}, func(s *service, ctx context.Context, m contract.WhatsAppBridgeMessage) (contract.WhatsAppPhoto, error) {
		return s.bridgePhoto(ctx, m.MessageID)
	}),
	// Each send operation takes only its own kind, so a photo is never
	// sent as its caption alone (or a text by the photo route).
	contract.BridgeOpSend: op(func(s contract.WhatsAppBridgeSend) *contract.FieldError {
		if s.JPEG != nil {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "jpeg"}
		}
		return s.Validate()
	}, (*service).bridgeSend),
	contract.BridgeOpSendPhoto: op(func(s contract.WhatsAppBridgeSend) *contract.FieldError {
		switch {
		case len(s.JPEG) == 0:
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "jpeg"}
		case s.To != "":
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "to"}
		case s.ChatID == "":
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return s.Validate()
	}, (*service).bridgeSendPhoto),
	contract.BridgeOpSendLookup: op(contract.WhatsAppBridgeSendKey.Validate, (*service).bridgeSendLookup),
	contract.BridgeOpRead: op(func(r contract.WhatsAppBridgeRead) *contract.FieldError {
		if !r.ChatID.Valid() {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return contract.WhatsAppReadRequest{Through: r.Through, ThroughSeq: r.ThroughSeq}.Validate()
	}, (*service).bridgeRead),
	contract.BridgeOpTyping: op(func(t contract.WhatsAppBridgeTyping) *contract.FieldError {
		if !t.ChatID.Valid() {
			return &contract.FieldError{Code: contract.ErrInvalidField, Field: "chat_id"}
		}
		return contract.WhatsAppTypingRequest{State: t.State}.Validate()
	}, (*service).bridgeTyping),
	contract.BridgeOpSearch: func(ctx context.Context, s *service, body []byte) (any, error) {
		req, err := decodeInto[contract.WhatsAppSearchRequest](body)
		if err != nil {
			return nil, err
		}
		q, fe := req.Validate()
		if fe != nil {
			return nil, fieldError(fe)
		}
		return s.bridgeSearch(ctx, q)
	},
	contract.BridgeOpLookup:  op(contract.WhatsAppBridgeLookup.Validate, (*service).bridgeLookup),
	contract.BridgeOpChanges: op(contract.WhatsAppBridgeChangesRequest.Validate, (*service).bridgeChanges),
}

func newBridgeHandler(svc *service) http.Handler {
	slots := make(chan struct{}, bridgeMaxInFlight)
	photoSlots := make(chan struct{}, bridgeMaxPhotoOps)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Cache-Control", "no-store")
		h.Set("X-Content-Type-Options", "nosniff")
		name, ok := contract.ParseWhatsAppBridgePath(r.URL.Path)
		if !ok || r.URL.RawQuery != "" {
			writeBridgeError(w, bErr(contract.ErrNotFound))
			return
		}
		if r.Method != http.MethodPost {
			h.Set("Allow", http.MethodPost)
			writeBridgeError(w, bErr(contract.ErrMethodNotAllowed))
			return
		}
		if ct := r.Header.Get("Content-Type"); ct != "" {
			if mt, _, err := mime.ParseMediaType(ct); err != nil || mt != "application/json" {
				writeBridgeError(w, bErr(contract.ErrBadRequest))
				return
			}
		}
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			writeBridgeError(w, &bridgeErr{code: contract.ErrWhatsAppUnavailable, retryAfter: 1})
			return
		}
		limit := int64(contract.WhatsAppBridgeMaxRequestBytes)
		if name == contract.BridgeOpPhoto || name == contract.BridgeOpSendPhoto {
			select {
			case photoSlots <- struct{}{}:
				defer func() { <-photoSlots }()
			default:
				writeBridgeError(w, &bridgeErr{code: contract.ErrWhatsAppUnavailable, retryAfter: 1})
				return
			}
			if name == contract.BridgeOpSendPhoto {
				limit = contract.WhatsAppBridgeMaxPhotoRequestBytes
			}
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
		if err != nil {
			var tooBig *http.MaxBytesError
			if errors.As(err, &tooBig) {
				writeBridgeError(w, bErr(contract.ErrPayloadTooLarge))
			} else {
				writeBridgeError(w, bErr(contract.ErrBadRequest))
			}
			return
		}
		out, err := bridgeOps[name](r.Context(), svc, body)
		if err != nil {
			writeBridgeError(w, err)
			return
		}
		raw, err := json.Marshal(out)
		if err != nil || len(raw) > contract.WhatsAppBridgeMaxResponseBytes {
			writeBridgeError(w, bErr(contract.ErrInternal))
			return
		}
		h.Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(raw)
	})
}

// writeBridgeError answers an ErrorResponse. Errors other than the
// contract's become whatsapp_unavailable: nothing about them leaves.
func writeBridgeError(w http.ResponseWriter, err error) {
	var be *bridgeErr
	if !errors.As(err, &be) {
		be = bErr(contract.ErrWhatsAppUnavailable)
	}
	msg := bridgeMessages[be.code]
	if msg == "" {
		msg = "error"
	}
	body := contract.ErrorResponse{Error: contract.ErrorBody{Code: be.code, Message: msg, Field: be.field, RetryAfterSeconds: be.retryAfter}}
	if be.code == contract.ErrWhatsAppUnavailable && body.Error.RetryAfterSeconds == 0 {
		body.Error.RetryAfterSeconds = 1
	}
	if body.Error.RetryAfterSeconds > 0 {
		w.Header().Set("Retry-After", retryAfterHeader(body.Error.RetryAfterSeconds))
	}
	raw, _ := json.Marshal(body)
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(be.code.HTTPStatus())
	_, _ = w.Write(raw)
}
