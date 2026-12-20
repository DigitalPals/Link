package httpapi

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

const (
	whatsAppPrefix         = "/v1/whatsapp/"
	whatsAppHomeLANMessage = "manage WhatsApp from the home network"
	// Leave room for a 2 MiB photo plus base64 on a slow mobile connection.
	whatsAppPhotoTransferTimeout = 30 * time.Second
)

var (
	whatsAppHTTPReadTimeout  = 10 * time.Second
	whatsAppHTTPWriteTimeout = 10 * time.Second
)

// serveWhatsApp dispatches the fixed WhatsApp device API routes
// (contract.WhatsAppPaths, docs/call-service-api.md §4.20).
//
// Every response carries Cache-Control: no-store. Settings, link and unlink
// enforce the same fail-closed home LAN check as phone management (403
// home_lan_only). Path parameters are validated strictly after authentication
// and never logged.
func (s *deviceServer) serveWhatsApp(w http.ResponseWriter, r *http.Request, sourceIP string) {
	w.Header().Set("Cache-Control", "no-store")

	// Reject percent-encoded path separators inside opaque ID segments.
	if r.URL.RawPath != "" && strings.Contains(strings.ToLower(r.URL.RawPath), "%2f") {
		writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
		return
	}

	rc := http.NewResponseController(w)
	defer func() {
		_ = rc.SetReadDeadline(time.Time{})
		_ = rc.SetWriteDeadline(time.Time{})
	}()

	rest := strings.TrimPrefix(r.URL.Path, whatsAppPrefix)
	parts := strings.Split(rest, "/")

	switch {
	case rest == "status":
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			resp, apiErr := s.eng.WhatsAppStatus(r.Context(), devID)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "settings":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPatch, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !s.phonesAtHome(sourceIP) {
				writeError(w, contract.ErrHomeLANOnly, whatsAppHomeLANMessage, "", 0)
				return
			}
			var req contract.WhatsAppSettingsPatch
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			resp, apiErr := s.eng.WhatsAppPatchSettings(r.Context(), devID, req)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "link":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !s.phonesAtHome(sourceIP) {
				writeError(w, contract.ErrHomeLANOnly, whatsAppHomeLANMessage, "", 0)
				return
			}
			if !readOptionalEmptyObject(rc, w, r) {
				return
			}
			resp, apiErr := s.eng.WhatsAppLink(r.Context(), devID)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "unlink":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !s.phonesAtHome(sourceIP) {
				writeError(w, contract.ErrHomeLANOnly, whatsAppHomeLANMessage, "", 0)
				return
			}
			var req contract.WhatsAppUnlinkRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			resp, apiErr := s.eng.WhatsAppUnlink(r.Context(), devID, req)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "chats":
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			q, ok := parseWhatsAppPageQuery(w, r, contract.ParseWhatsAppChatsQuery)
			if !ok {
				return
			}
			resp, apiErr := s.eng.WhatsAppChats(r.Context(), devID, q)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 2 && parts[0] == "chats" && parts[1] != "":
		chatID := contract.WhatsAppChatID(parts[1])
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			if !chatID.Valid() {
				writeError(w, contract.ErrNotFound, "chat not found", "", 0)
				return
			}
			resp, apiErr := s.eng.WhatsAppChat(r.Context(), devID, chatID)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 3 && parts[0] == "chats" && parts[1] != "" && parts[2] == "messages":
		chatID := contract.WhatsAppChatID(parts[1])
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			if !chatID.Valid() {
				writeError(w, contract.ErrNotFound, "chat not found", "", 0)
				return
			}
			q, ok := parseWhatsAppPageQuery(w, r, contract.ParseWhatsAppMessagesQuery)
			if !ok {
				return
			}
			resp, apiErr := s.eng.WhatsAppMessages(r.Context(), devID, chatID, q)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 3 && parts[0] == "chats" && parts[1] != "" && parts[2] == "read":
		chatID := contract.WhatsAppChatID(parts[1])
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !chatID.Valid() {
				writeError(w, contract.ErrNotFound, "chat not found", "", 0)
				return
			}
			var req contract.WhatsAppReadRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			resp, apiErr := s.eng.WhatsAppRead(r.Context(), devID, chatID, req)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 3 && parts[0] == "chats" && parts[1] != "" && parts[2] == "typing":
		chatID := contract.WhatsAppChatID(parts[1])
		s.whatsAppRoute(w, r, sourceIP, http.MethodPut, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !chatID.Valid() {
				writeError(w, contract.ErrNotFound, "chat not found", "", 0)
				return
			}
			var req contract.WhatsAppTypingRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			apiErr := s.eng.WhatsAppTyping(r.Context(), devID, chatID, req)
			if r.Context().Err() != nil && errors.Is(r.Context().Err(), context.Canceled) {
				return
			}
			_ = rc.SetWriteDeadline(time.Now().Add(whatsAppHTTPWriteTimeout))
			if apiErr != nil {
				writeAPIError(w, apiErr)
				return
			}
			w.Header().Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusNoContent)
		})
		return

	case len(parts) == 3 && parts[0] == "chats" && parts[1] != "" && parts[2] == "suggestions":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			var req contract.WhatsAppSuggestionsRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			// An older client only obtained permission to share text with the previous provider.
			if req.Provider != "openai" {
				writeError(w, contract.ErrBadRequest, "OpenAI opt-in required", "", 0)
				return
			}
			resp, apiErr := s.eng.WhatsAppSuggestions(r.Context(), devID, contract.WhatsAppChatID(parts[1]), req.MessageID)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 3 && parts[0] == "messages" && parts[1] != "" && parts[2] == "photo":
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			resp, apiErr := s.eng.WhatsAppPhoto(r.Context(), devID, contract.WhatsAppMessageID(parts[1]))
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "messages" || rest == "photos":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			idempKey, ok := requireIdempotencyKey(w, r)
			if !ok {
				return
			}
			var req contract.SendWhatsAppRequest
			// Separate wire types prevent an invalid photo from sending its caption alone.
			if rest == "photos" {
				var photo contract.SendWhatsAppPhotoRequest
				_ = rc.SetReadDeadline(time.Now().Add(whatsAppPhotoTransferTimeout))
				ok := decodeStrictJSONLimit(w, r, &photo, contract.MaxWhatsAppPhotoBodyBytes)
				_ = rc.SetReadDeadline(time.Time{})
				if !ok {
					return
				}
				if len(photo.JPEG) == 0 {
					writeError(w, contract.ErrInvalidField, "invalid jpeg", "jpeg", 0)
					return
				}
				req = contract.SendWhatsAppRequest{ChatID: photo.ChatID, Text: photo.Text, JPEG: photo.JPEG}
			} else {
				var text contract.SendWhatsAppTextRequest
				if !readStrictJSON(rc, w, r, &text) {
					return
				}
				req = contract.SendWhatsAppRequest{ChatID: text.ChatID, To: text.To, Text: text.Text}
			}
			resp, status, apiErr := s.eng.WhatsAppSend(r.Context(), devID, idempKey, req)
			s.writeWhatsAppResult(w, r, rc, status, resp, apiErr)
		})
		return

	case len(parts) == 2 && parts[0] == "messages" && parts[1] != "":
		msgID := contract.WhatsAppMessageID(parts[1])
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			if !msgID.Valid() {
				writeError(w, contract.ErrNotFound, "message not found", "", 0)
				return
			}
			resp, apiErr := s.eng.WhatsAppMessage(r.Context(), devID, msgID)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case len(parts) == 2 && parts[0] == "sends" && parts[1] != "":
		key := parts[1]
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			if !contract.ValidIdempotencyKey(key) {
				writeError(w, contract.ErrNotFound, "no send with this key from this phone", "", 0)
				return
			}
			resp, apiErr := s.eng.WhatsAppSendLookup(r.Context(), devID, key)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "search":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			var req contract.WhatsAppSearchRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			resp, apiErr := s.eng.WhatsAppSearch(r.Context(), devID, req)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "lookup":
		s.whatsAppRoute(w, r, sourceIP, http.MethodPost, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			var req contract.WhatsAppLookupRequest
			if !readStrictJSON(rc, w, r, &req) {
				return
			}
			resp, apiErr := s.eng.WhatsAppLookup(r.Context(), devID, req)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return

	case rest == "changes":
		s.whatsAppRoute(w, r, sourceIP, http.MethodGet, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			if !readDiscardBoundedBody(rc, w, r) {
				return
			}
			values, err := url.ParseQuery(r.URL.RawQuery)
			if err != nil {
				writeError(w, contract.ErrBadRequest, "malformed query string", "", 0)
				return
			}
			q, fe := contract.ParseWhatsAppChangesQuery(values)
			if fe != nil {
				if fe.Code == contract.ErrBadRequest {
					writeError(w, fe.Code, "unknown query parameter", "", 0)
					return
				}
				writeError(w, fe.Code, "invalid "+fe.Field, fe.Field, 0)
				return
			}
			resp, apiErr := s.eng.WhatsAppChanges(r.Context(), devID, q)
			s.writeWhatsAppResult(w, r, rc, http.StatusOK, resp, apiErr)
		})
		return
	}

	writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
}

func (s *deviceServer) whatsAppRoute(
	w http.ResponseWriter,
	r *http.Request,
	sourceIP string,
	method string,
	next func(http.ResponseWriter, *http.Request, contract.DeviceID),
) {
	if r.Method != method {
		writeMethodNotAllowed(w, method)
		return
	}
	s.withAuth(w, r, sourceIP, next)
}

func (s *deviceServer) writeWhatsAppResult(
	w http.ResponseWriter,
	r *http.Request,
	rc *http.ResponseController,
	status int,
	resp any,
	apiErr *engine.APIError,
) {
	if r.Context().Err() != nil && errors.Is(r.Context().Err(), context.Canceled) {
		return
	}
	timeout := whatsAppHTTPWriteTimeout
	if _, photo := resp.(contract.WhatsAppPhoto); photo && apiErr == nil {
		timeout = whatsAppPhotoTransferTimeout
	}
	_ = rc.SetWriteDeadline(time.Now().Add(timeout))
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, status, resp)
}

func parseWhatsAppPageQuery(
	w http.ResponseWriter,
	r *http.Request,
	parse func(url.Values) (contract.WhatsAppPageQuery, *contract.FieldError),
) (contract.WhatsAppPageQuery, bool) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, contract.ErrBadRequest, "malformed query string", "", 0)
		return contract.WhatsAppPageQuery{}, false
	}
	q, fe := parse(values)
	if fe != nil {
		if fe.Code == contract.ErrBadRequest {
			writeError(w, fe.Code, "unknown query parameter", "", 0)
			return contract.WhatsAppPageQuery{}, false
		}
		writeError(w, fe.Code, "invalid "+fe.Field, fe.Field, 0)
		return contract.WhatsAppPageQuery{}, false
	}
	return q, true
}

// Body-read deadline wrappers clear the read deadline immediately after the
// request body is consumed so HTTP/1.1 background disconnect detection never
// mistakes an idle read timeout during a 10-20s WhatsApp send for client EOF.
func readStrictJSON(rc *http.ResponseController, w http.ResponseWriter, r *http.Request, dst any) bool {
	_ = rc.SetReadDeadline(time.Now().Add(whatsAppHTTPReadTimeout))
	defer func() { _ = rc.SetReadDeadline(time.Time{}) }()
	return decodeStrictJSON(w, r, dst)
}

func readOptionalEmptyObject(rc *http.ResponseController, w http.ResponseWriter, r *http.Request) bool {
	_ = rc.SetReadDeadline(time.Now().Add(whatsAppHTTPReadTimeout))
	defer func() { _ = rc.SetReadDeadline(time.Time{}) }()
	return decodeOptionalEmptyObject(w, r)
}

func readDiscardBoundedBody(rc *http.ResponseController, w http.ResponseWriter, r *http.Request) bool {
	_ = rc.SetReadDeadline(time.Now().Add(whatsAppHTTPReadTimeout))
	defer func() { _ = rc.SetReadDeadline(time.Time{}) }()
	return discardBoundedBody(w, r)
}
