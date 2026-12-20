package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

// DeviceOption customizes the Device API HTTP handler.
type DeviceOption func(*deviceServer)

// WithHomeLAN sets the same prefix for ordinary API access and home-only actions.
func WithHomeLAN(home netip.Prefix) DeviceOption {
	return func(s *deviceServer) {
		s.homeLAN = home
		s.allowedCIDRs = contract.ClientNetworks(home)
	}
}

// WithAllowedNetworks overrides contract.AllowedClientNetworks (useful in tests).
func WithAllowedNetworks(cidrs []string) DeviceOption {
	return func(s *deviceServer) { s.allowedCIDRs = cidrs }
}

// WithAndroidReleases serves the Android in-app updates from rel
// (GET /v1/app/android and /v1/app/android/apk). Without it both are 404.
func WithAndroidReleases(rel *apprelease.Store) DeviceOption {
	return func(s *deviceServer) { s.releases = rel }
}

// Gateway is the owner's side of the Link Gateway (section 4.10).
type Gateway interface {
	Status() contract.GatewayStatus
	Invite() (contract.GatewayInvitation, contract.ErrorCode)
	SetSwitches(contract.GatewaySwitchesRequest) (contract.GatewayStatus, contract.ErrorCode)
	Remove() (contract.GatewayStatus, contract.ErrorCode)
	Confirm(contract.GatewayConfirmation) (contract.GatewayStatus, contract.ErrorCode)
	// Health is the Gateway's part of GET /v1/status.
	Health() contract.GatewayHealth
}

// WithGateway serves /v1/gateway from g, the running Gateway listener's
// slot. Without it the state is unavailable and changes are 503. Pairing
// (invitation and confirmation) needs a phone on the home LAN: notHome
// lists home-LAN addresses that carry traffic from elsewhere, such as a
// Tailscale subnet router that gives remote phones its own address.
func WithGateway(g Gateway, notHome ...netip.Addr) DeviceOption {
	return func(s *deviceServer) {
		s.gateway = g
		s.notHome = append([]netip.Addr(nil), notHome...)
	}
}

// WithPhonesNotHome configures the device API's own not-home list for
// phone management (section 4.13): home-LAN addresses whose traffic may
// come from elsewhere (each Tailscale subnet router, the home router, the
// line's box, Link's own address). Making a code to add a phone, and using
// a code made in an app, need a source on the home LAN that isn't one of
// them. Without this option, or with an empty list, the list isn't
// configured and both are refused: it fails closed. It is apart from the
// Gateway's list (WithGateway).
func WithPhonesNotHome(notHome []netip.Addr) DeviceOption {
	return func(s *deviceServer) {
		// nil for an empty list: never "configured" without an address.
		s.phonesNotHome = append([]netip.Addr(nil), notHome...)
	}
}

// WithServerAddresses sets the addresses the enrollment answer and
// GET /v1/devices/self give the phone (contract.ServerAddressList): the
// server's home network address and its others, such as its Tailscale
// address. Without it the field is left out, as from an older server.
func WithServerAddresses(addresses []string) DeviceOption {
	return func(s *deviceServer) {
		s.serverAddresses = append([]string(nil), addresses...)
	}
}

// WithKeepAlive overrides contract.EventKeepAlive (useful in tests).
func WithKeepAlive(d time.Duration) DeviceOption {
	return func(s *deviceServer) { s.keepAlive = d }
}

type deviceServer struct {
	eng          *engine.Engine
	homeLAN      netip.Prefix
	allowedCIDRs []string
	allowlist    *networkAllowlist
	keepAlive    time.Duration
	releases     *apprelease.Store
	gateway      Gateway
	notHome      []netip.Addr
	// phonesNotHome is the not-home list for phone management; empty while
	// it isn't configured, which refuses every home-only request.
	phonesNotHome []netip.Addr
	// serverAddresses goes to the phone in the enrollment answer and
	// GET /v1/devices/self (WithServerAddresses).
	serverAddresses []string

	// The server pages and the assistant's voices (server.go).
	gatewayReleases *apprelease.Store
	voicePreviews   VoicePreviews
}

// NewDeviceHandler builds the HTTPS Device API handler enforcing the client
// network allowlist, strict JSON decoding, Bearer auth, and all v1 routes.
func NewDeviceHandler(eng *engine.Engine, opts ...DeviceOption) (http.Handler, error) {
	s := &deviceServer{
		eng:          eng,
		homeLAN:      netip.MustParsePrefix(contract.HomeLAN),
		allowedCIDRs: contract.AllowedClientNetworks,
		keepAlive:    contract.EventKeepAlive,
	}
	for _, opt := range opts {
		opt(s)
	}
	al, err := newNetworkAllowlist(s.allowedCIDRs)
	if err != nil {
		return nil, err
	}
	s.allowlist = al
	return s, nil
}

func (s *deviceServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	sourceIP, allowed := s.allowlist.contains(r.RemoteAddr)
	if !allowed {
		writeError(w, contract.ErrForbidden, "client network is not allowed", "", 0)
		return
	}

	path := r.URL.Path
	switch {
	case path == contract.PathHealth:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		writeJSON(w, http.StatusOK, contract.HealthResponse{
			Status:     s.eng.VoiceHealth(),
			APIVersion: contract.APIVersion,
		})
		return

	case path == contract.PathPairing:
		s.handlePairing(w, r, sourceIP)
		return

	case path == contract.PathEnroll:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.handleEnroll(w, r, sourceIP)
		return

	case path == contract.PathDeviceSelf:
		switch r.Method {
		case http.MethodGet:
			s.withAuth(w, r, sourceIP, s.handleGetSelf)
		case http.MethodDelete:
			s.withAuth(w, r, sourceIP, s.handleRevokeSelf)
		default:
			writeMethodNotAllowed(w, http.MethodGet+", "+http.MethodDelete)
		}
		return

	case path == contract.PathDevices:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleListPhones)
		return

	case path == contract.PathEnrollmentCodes:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			s.handleAppEnrollmentCode(w, r, sourceIP, devID)
		})
		return

	case path == contract.PathDevicePush:
		if r.Method != http.MethodPut {
			writeMethodNotAllowed(w, http.MethodPut)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleRegisterPush)
		return

	case path == contract.PathDeviceRotate:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleRotate)
		return

	case path == contract.PathCalls:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handlePlaceCall)
		return

	case path == contract.PathCallsActive:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleActiveCalls)
		return

	case path == contract.PathEvents:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleEvents)
		return

	case path == contract.PathHistory:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleHistory)
		return

	case path == contract.PathHistoryDelete:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleDeleteHistory)
		return

	case path == contract.PathHistorySearch:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleSearchHistory)
		return

	case path == contract.PathSMSDelete:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleDeleteSMS)
		return

	case path == contract.PathFavourites:
		switch r.Method {
		case http.MethodGet:
			s.withAuth(w, r, sourceIP, s.handleGetFavourites)
		case http.MethodPut:
			s.withAuth(w, r, sourceIP, s.handlePutFavourites)
		default:
			writeError(w, contract.ErrMethodNotAllowed, "method not allowed", "", 0)
		}
		return

	case path == contract.PathVocabulary:
		if r.Method != http.MethodGet && r.Method != http.MethodPut {
			writeMethodNotAllowed(w, "GET, PUT")
			return
		}
		s.withAuth(w, r, sourceIP, s.handleVocabulary)
		return
	case path == contract.PathSettings:
		switch r.Method {
		case http.MethodGet:
			s.withAuth(w, r, sourceIP, s.handleGetSettings)
		case http.MethodPatch:
			s.withAuth(w, r, sourceIP, s.handlePatchSettings)
		default:
			writeMethodNotAllowed(w, http.MethodGet+", "+http.MethodPatch)
		}
		return

	case path == contract.PathSMSCheck:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleCheckSMS)
		return

	case path == contract.PathSMSMessages:
		switch r.Method {
		case http.MethodGet:
			s.withAuth(w, r, sourceIP, s.handleListSMS)
		case http.MethodPost:
			s.withAuth(w, r, sourceIP, s.handleSendSMS)
		default:
			writeMethodNotAllowed(w, http.MethodGet+", "+http.MethodPost)
		}
		return

	case path == contract.PathAppAndroid || path == contract.PathAppAndroidAPK:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		if path == contract.PathAppAndroid {
			s.withAuth(w, r, sourceIP, s.handleAndroidRelease)
		} else {
			s.withAuth(w, r, sourceIP, s.handleAndroidAPK)
		}
		return

	case path == contract.PathGateway:
		switch r.Method {
		case http.MethodGet:
			s.withAuth(w, r, sourceIP, s.handleGatewayStatus)
		case http.MethodPatch:
			s.withAuth(w, r, sourceIP, s.handleGatewaySwitches)
		case http.MethodDelete:
			s.withAuth(w, r, sourceIP, s.handleGatewayRemove)
		default:
			writeMethodNotAllowed(w, http.MethodGet+", "+http.MethodPatch+", "+http.MethodDelete)
		}
		return

	case path == contract.PathAIStatus:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
			writeJSON(w, http.StatusOK, s.eng.AIStatus())
		})
		return

	case path == contract.PathStatus:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleStatus)
		return

	case path == contract.PathGatewayInvitation:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			s.handleGatewayInvitation(w, r, sourceIP)
		})
		return

	case path == contract.PathGatewayConfirmation:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			s.handleGatewayConfirmation(w, r, sourceIP)
		})
		return

	case path == contract.PathGatewayCommands || path == contract.PathGatewayLogs || path == contract.PathGatewayTiming:
		s.routeGatewayRemote(w, r, sourceIP, path) // gateway_remote.go
		return

	case path == contract.PathSMSSync:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, s.handleSyncSMS)
		return

	// The server pages and the assistant's voices (server.go).
	case serverPage(path):
		s.serveServerPage(w, r, sourceIP, path)
		return

	case strings.HasPrefix(path, "/v1/sms/messages/"):
		s.routeSMSPath(w, r, sourceIP, strings.TrimPrefix(path, "/v1/sms/messages/"))
		return

	case strings.HasPrefix(path, "/v1/calls/"):
		s.routeCallPath(w, r, sourceIP, strings.TrimPrefix(path, "/v1/calls/"))
		return

	case strings.HasPrefix(path, whatsAppPrefix):
		s.serveWhatsApp(w, r, sourceIP)
		return

	// The worker's routes (worker.go): their own access rules.
	case strings.HasPrefix(path, workerPrefix):
		s.serveWorker(w, r, sourceIP)
		return

	// After /v1/devices/self and its exact paths above: "self" is never a
	// device ID, so anything else under it is not found.
	case strings.HasPrefix(path, "/v1/devices/") && path != contract.PathDeviceSelf &&
		!strings.HasPrefix(path, contract.PathDeviceSelf+"/"):
		s.routePhonePath(w, r, sourceIP, strings.TrimPrefix(path, "/v1/devices/"))
		return
	}

	writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
}

func (s *deviceServer) routeCallPath(w http.ResponseWriter, r *http.Request, sourceIP, rest string) {
	parts := strings.Split(rest, "/")
	if len(parts) == 1 && parts[0] != "" {
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		callID := contract.CallID(parts[0])
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			view, apiErr := s.eng.GetCall(devID, callID)
			if apiErr != nil {
				writeAPIError(w, apiErr)
				return
			}
			writeJSON(w, http.StatusOK, view)
		})
		return
	}
	if len(parts) == 2 && parts[0] != "" {
		callID := contract.CallID(parts[0])
		action := parts[1]
		switch action {
		case "live-transcript", "pickup":
			s.serveAssistantLive(w, r, sourceIP, callID, action)
			return
		case "transcript":
			if r.Method == http.MethodPatch {
				s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
					var p contract.TranscriptPatchRequest
					if !decodeStrictJSONLimit(w, r, &p, contract.MaxCorrectionBodyBytes) {
						return
					}
					resp, err := s.eng.PatchTranscript(callID, p)
					if err != nil {
						writeAPIError(w, err)
						return
					}
					w.Header().Set("Cache-Control", "no-store")
					writeJSON(w, http.StatusOK, resp)
				})
				return
			}
			if r.Method != http.MethodGet {
				writeMethodNotAllowed(w, "GET, PATCH")
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
				s.handleTranscript(w, callID)
			})
			return
		case "ring-report":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				var q contract.RingReport
				if !decodeStrictJSON(w, r, &q) {
					return
				}
				if err := s.eng.ReportRing(devID, callID, q); err != nil {
					writeAPIError(w, err)
					return
				}
				w.WriteHeader(http.StatusNoContent)
			})
			return
		case "quality":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				var q contract.CallQuality
				if !decodeStrictJSON(w, r, &q) {
					return
				}
				if err := s.eng.ReportQuality(devID, callID, q); err != nil {
					writeAPIError(w, err)
					return
				}
				w.WriteHeader(http.StatusNoContent)
			})
			return
		case "transcribe":
			if r.Method != http.MethodPut {
				writeMethodNotAllowed(w, http.MethodPut)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				s.handleCallTranscribe(w, r, devID, callID)
			})
			return
		case "assistant":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				s.handleSendToAssistant(w, r, devID, callID)
			})
			return
		case "answer", "decline", "hangup":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				// Answer and decline may name the ring they are for
				// (contract.RingRequest): no body, {} or {"ring": n}.
				var ring contract.RingRequest
				if action == "hangup" {
					if !discardBoundedBody(w, r) {
						return
					}
				} else {
					if !decodeOptionalStrictJSON(w, r, &ring) {
						return
					}
					if fe := ring.Validate(); fe != nil {
						writeError(w, fe.Code, "ring must be a whole number from 1", fe.Field, 0)
						return
					}
				}
				switch action {
				case "answer":
					resp, apiErr := s.eng.AnswerRing(r.Context(), devID, callID, ring.SentRing())
					if apiErr != nil {
						writeAPIError(w, apiErr)
						return
					}
					writeJSON(w, http.StatusOK, resp)
				case "decline":
					resp, apiErr := s.eng.DeclineRing(r.Context(), devID, callID, ring.SentRing())
					if apiErr != nil {
						writeAPIError(w, apiErr)
						return
					}
					writeJSON(w, http.StatusOK, resp)
				case "hangup":
					resp, apiErr := s.eng.HangupCall(r.Context(), devID, callID)
					if apiErr != nil {
						writeAPIError(w, apiErr)
						return
					}
					writeJSON(w, http.StatusOK, resp)
				}
			})
			return
		}
	}
	writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
}

// routePhonePath serves PATCH /v1/devices/{device_id} and POST
// /v1/devices/{device_id}/revoke. An {device_id} that isn't a device ID is
// 404 not_found, after authentication.
func (s *deviceServer) routePhonePath(w http.ResponseWriter, r *http.Request, sourceIP, rest string) {
	parts := strings.Split(rest, "/")
	var method string
	var next func(http.ResponseWriter, *http.Request, contract.DeviceID, contract.DeviceID)
	switch {
	case len(parts) == 1 && parts[0] != "":
		method, next = http.MethodPatch, s.handleUpdatePhone
	case len(parts) == 2 && parts[0] != "" && parts[1] == "revoke":
		method, next = http.MethodPost, s.handleRemovePhone
	default:
		writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
		return
	}
	if r.Method != method {
		writeMethodNotAllowed(w, method)
		return
	}
	target := contract.DeviceID(parts[0])
	s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
		if !target.Valid() {
			writeError(w, contract.ErrNotFound, "device not found", "", 0)
			return
		}
		next(w, r, devID, target)
	})
}

func (s *deviceServer) handleListPhones(w http.ResponseWriter, _ *http.Request, devID contract.DeviceID) {
	writeJSON(w, http.StatusOK, s.eng.ListPhones(devID))
}

func (s *deviceServer) handleUpdatePhone(w http.ResponseWriter, r *http.Request, devID, target contract.DeviceID) {
	var req contract.UpdateDeviceRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	view, apiErr := s.eng.UpdatePhone(r.Context(), devID, target, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, view)
}

func (s *deviceServer) handleRemovePhone(w http.ResponseWriter, r *http.Request, devID, target contract.DeviceID) {
	if !discardBoundedBody(w, r) {
		return
	}
	if apiErr := s.eng.RemovePhone(r.Context(), devID, target); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// homeLANOnlyMessage is the message of the 403 home_lan_only answer
// (fixture error_home_lan_only.json).
const homeLANOnlyMessage = "add a phone from the home network"

// handleAppEnrollmentCode makes a one-time code to add a phone, for a phone
// on the home LAN only (phonesAtHome). The answer is never cached.
func (s *deviceServer) handleAppEnrollmentCode(w http.ResponseWriter, r *http.Request, sourceIP string, devID contract.DeviceID) {
	if !s.phonesAtHome(sourceIP) {
		writeError(w, contract.ErrHomeLANOnly, homeLANOnlyMessage, "", 0)
		return
	}
	var req contract.AppEnrollmentCodeRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.CreateAppEnrollmentCode(devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, resp)
}

// phonesAtHome reports whether a request comes from a phone on the home
// LAN by phone management's own not-home list: never over Tailscale or
// loopback, never from an address on the list, and never while the list
// isn't configured (fails closed).
func (s *deviceServer) phonesAtHome(sourceIP string) bool {
	if len(s.phonesNotHome) == 0 {
		return false
	}
	addr, err := netip.ParseAddr(sourceIP)
	if err != nil || !contract.LANHost(s.homeLAN, addr.Unmap()) {
		return false
	}
	return !slices.Contains(s.phonesNotHome, addr.Unmap())
}

func (s *deviceServer) withAuth(w http.ResponseWriter, r *http.Request, sourceIP string, next func(http.ResponseWriter, *http.Request, contract.DeviceID)) {
	dev, apiErr := s.eng.AuthenticateDevice(sourceIP, extractBearer(r))
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	next(w, r, dev.ID)
}

func (s *deviceServer) handleEnroll(w http.ResponseWriter, r *http.Request, sourceIP string) {
	var req contract.EnrollRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	// A code made in an app needs the home LAN again when it is used.
	resp, apiErr := s.eng.EnrollFrom(r.Context(), sourceIP, s.phonesAtHome(sourceIP), req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	resp.Device.ServerAddresses = s.serverAddresses
	writeJSON(w, http.StatusCreated, resp)
}

func (s *deviceServer) handleGetSelf(w http.ResponseWriter, _ *http.Request, devID contract.DeviceID) {
	view, apiErr := s.eng.GetDevice(devID)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	view.ServerAddresses = s.serverAddresses
	writeJSON(w, http.StatusOK, view)
}

func (s *deviceServer) handleRevokeSelf(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	if !discardBoundedBody(w, r) {
		return
	}
	if apiErr := s.eng.RevokeDevice(r.Context(), devID, false); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *deviceServer) handleRegisterPush(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.PushRegistration
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	view, apiErr := s.eng.RegisterPush(devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, view)
}

func (s *deviceServer) handleRotate(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.RotateRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.RotateCredentials(r.Context(), devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) handlePlaceCall(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	idempKey, ok := requireIdempotencyKey(w, r)
	if !ok {
		return
	}
	var req contract.PlaceCallRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.PlaceCall(r.Context(), devID, idempKey, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusCreated, resp)
}

func (s *deviceServer) handleActiveCalls(w http.ResponseWriter, _ *http.Request, devID contract.DeviceID) {
	writeJSON(w, http.StatusOK, contract.ActiveCallsResponse{
		Calls: s.eng.ActiveCallsFor(devID),
	})
}

// handleHistory serves GET /v1/history. Authentication comes first, so an
// unauthenticated request learns nothing about the query rules.
func (s *deviceServer) handleHistory(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, contract.ErrBadRequest, "malformed query string", "", 0)
		return
	}
	q, fe := contract.ParseHistoryQuery(values)
	if fe != nil {
		if fe.Code == contract.ErrBadRequest {
			writeError(w, fe.Code, "unknown query parameter", "", 0)
			return
		}
		writeError(w, fe.Code, "invalid "+fe.Field, fe.Field, 0)
		return
	}
	writeJSON(w, http.StatusOK, s.eng.ListHistory(devID, q))
}

// handleDeleteHistory serves POST /v1/history/delete: 204 whether or not
// any id had an entry.
func (s *deviceServer) handleDeleteHistory(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.HistoryDeleteRequest
	if !decodeStrictJSONLimit(w, r, &req, contract.MaxDeleteRequestBodyBytes) {
		return
	}
	if apiErr := s.eng.DeleteHistory(devID, req); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusNoContent)
}

// handleSearchHistory serves POST /v1/history/search. The query is never
// logged.
func (s *deviceServer) handleSearchHistory(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.HistorySearchRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.SearchHistory(r.Context(), devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

// handleDeleteSMS serves POST /v1/sms/delete: 204 whether or not anything
// matched. The peer of a conversation delete comes in the body only.
func (s *deviceServer) handleDeleteSMS(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.SMSDeleteRequest
	if !decodeStrictJSONLimit(w, r, &req, contract.MaxDeleteRequestBodyBytes) {
		return
	}
	if apiErr := s.eng.DeleteSMS(devID, req); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusNoContent)
}

// Every enabled enrolled device is the owner's: withAuth is the owner check.
func (s *deviceServer) handleGatewayStatus(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	if s.gateway == nil {
		writeJSON(w, http.StatusOK, gatewayUnavailable())
		return
	}
	writeJSON(w, http.StatusOK, s.gateway.Status())
}

func gatewayUnavailable() contract.GatewayStatus {
	return contract.GatewayStatus{State: contract.GatewayUnavailable, Calls: contract.GatewayRouteOff, SMS: contract.GatewayRouteOff}
}

// handleStatus serves GET /v1/status: Link's health for the apps' Status
// screen. Every enabled device is the owner's, so any may read it.
func (s *deviceServer) handleStatus(w http.ResponseWriter, _ *http.Request, devID contract.DeviceID) {
	status := s.eng.Status(devID)
	if s.gateway == nil {
		status.Gateway = contract.GatewayHealth{State: contract.GatewayUnavailable, Calls: contract.GatewayRouteOff,
			SMS: contract.GatewayRouteOff, RadioHistory: []contract.GatewayRadioBucket{}}
	} else {
		status.Gateway = s.gateway.Health()
	}
	writeJSON(w, http.StatusOK, status)
}

// atHome reports whether a request comes from a phone on the home LAN:
// never over Tailscale, directly (100.64.0.0/10) or through a subnet
// router that rewrites the source to its own LAN address.
func (s *deviceServer) atHome(sourceIP string) bool {
	addr, err := netip.ParseAddr(sourceIP)
	if err != nil || !contract.LANHost(s.homeLAN, addr.Unmap()) {
		return false
	}
	return !slices.Contains(s.notHome, addr.Unmap())
}

// handleGatewayInvitation makes the one-time invitation the owner types on
// the Pixel. Only a phone at home may ask; the Gateway listener separately serves only the
// Pixel's reserved address.
func (s *deviceServer) handleGatewayInvitation(w http.ResponseWriter, r *http.Request, sourceIP string) {
	if !s.atHome(sourceIP) {
		writeError(w, contract.ErrGatewayLANOnly, "pair the Gateway from the home network, with Tailscale off", "", 0)
		return
	}
	if !discardBoundedBody(w, r) {
		return
	}
	if s.gateway == nil {
		writeError(w, contract.ErrGatewayUnavailable, "Link runs no Gateway listener", "", 0)
		return
	}
	invitation, code := s.gateway.Invite()
	if code != "" {
		writeError(w, code, gatewayMessage(code), "", 0)
		return
	}
	writeJSON(w, http.StatusCreated, invitation)
}

// handleGatewayConfirmation pairs the claimed Gateway after the owner
// checked its name and code. Home LAN only, like the invitation.
func (s *deviceServer) handleGatewayConfirmation(w http.ResponseWriter, r *http.Request, sourceIP string) {
	if !s.atHome(sourceIP) {
		writeError(w, contract.ErrGatewayLANOnly, "confirm the Gateway from the home network, with Tailscale off", "", 0)
		return
	}
	var req contract.GatewayConfirmation
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, "send the code the Gateway shows", fe.Field, 0)
		return
	}
	if s.gateway == nil {
		writeError(w, contract.ErrGatewayUnavailable, "Link runs no Gateway listener", "", 0)
		return
	}
	status, code := s.gateway.Confirm(req)
	if code != "" {
		writeError(w, code, gatewayMessage(code), "", 0)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *deviceServer) handleGatewaySwitches(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	var req contract.GatewaySwitchesRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, gatewayPatchMessage(fe.Field), fe.Field, 0)
		return
	}
	if s.gateway == nil {
		writeError(w, contract.ErrGatewayUnavailable, "Link runs no Gateway listener", "", 0)
		return
	}
	status, code := s.gateway.SetSwitches(req)
	if code != "" {
		writeError(w, code, gatewayMessage(code), "", 0)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *deviceServer) handleGatewayRemove(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	if !discardBoundedBody(w, r) {
		return
	}
	if s.gateway == nil {
		writeError(w, contract.ErrGatewayUnavailable, "Link runs no Gateway listener", "", 0)
		return
	}
	status, code := s.gateway.Remove()
	if code != "" {
		writeError(w, code, gatewayMessage(code), "", 0)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func gatewayPatchMessage(field string) string {
	switch field {
	case contract.GatewayManagementRevisionField:
		return "management.revision must be 16 lowercase hex characters"
	case contract.GatewayManagementReapplyField:
		return "management.reapply must be true when set"
	case contract.GatewayManagementField:
		return "send management alone with at least one setting or reapply"
	}
	return "set calls or sms"
}

func gatewayMessage(code contract.ErrorCode) string {
	switch code {
	case contract.ErrGatewayPaired:
		return "remove the paired Gateway first"
	case contract.ErrGatewayNotPaired:
		return "no Gateway is paired"
	case contract.ErrGatewayNotClaimed:
		return "no Gateway claim with this code is waiting"
	case contract.ErrSettingsChanged:
		return "the settings changed on another device: reload them and make the change again"
	}
	return "the Gateway is unavailable"
}

func (s *deviceServer) handleGetFavourites(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	writeJSON(w, http.StatusOK, s.eng.Favourites())
}

// handlePutFavourites serves PUT /v1/favourites: the body is decoded
// strictly (an unknown field, such as a name, is 400) before the engine
// checks the version and the list.
func (s *deviceServer) handlePutFavourites(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.PutFavouritesRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.PutFavourites(devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) handleGetSettings(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	writeJSON(w, http.StatusOK, s.eng.Settings())
}

// handlePatchSettings serves PATCH /v1/settings: the body is decoded
// strictly (an unknown field, the read-only time_zone, active and
// changes_at included, is 400) before the engine checks the version and
// merges the fields.
func (s *deviceServer) handlePatchSettings(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.PatchSettingsRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.PatchSettings(devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) handleListSMS(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, contract.ErrBadRequest, "malformed query string", "", 0)
		return
	}
	q, fe := contract.ParseSMSQuery(values)
	if fe != nil {
		if fe.Code == contract.ErrBadRequest {
			writeError(w, fe.Code, "unknown query parameter", "", 0)
			return
		}
		writeError(w, fe.Code, "invalid "+fe.Field, fe.Field, 0)
		return
	}
	writeJSON(w, http.StatusOK, s.eng.ListSMSMessages(q))
}

func (s *deviceServer) handleCheckSMS(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.SMSCheckRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, err := s.eng.CheckSMS(r.Context(), devID, req)
	if err != nil {
		writeAPIError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) handleSendSMS(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	idempKey, ok := requireIdempotencyKey(w, r)
	if !ok {
		return
	}
	var req contract.SendSMSRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, status, apiErr := s.eng.SendSMS(r.Context(), devID, idempKey, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, status, resp)
}

func (s *deviceServer) handleSyncSMS(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	if !discardBoundedBody(w, r) {
		return
	}
	resp, apiErr := s.eng.SyncSMS(r.Context())
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) routeSMSPath(w http.ResponseWriter, r *http.Request, sourceIP, rest string) {
	parts := strings.Split(rest, "/")
	if len(parts) == 1 && parts[0] != "" {
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		msgID := contract.MessageID(parts[0])
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
			resp, apiErr := s.eng.GetSMSMessage(msgID)
			if apiErr != nil {
				writeAPIError(w, apiErr)
				return
			}
			writeJSON(w, http.StatusOK, resp)
		})
		return
	}
	if len(parts) == 2 && parts[0] != "" {
		msgID := contract.MessageID(parts[0])
		switch parts[1] {
		case "reconcile":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
				if !discardBoundedBody(w, r) {
					return
				}
				resp, apiErr := s.eng.ReconcileSMS(r.Context(), msgID)
				if apiErr != nil {
					writeAPIError(w, apiErr)
					return
				}
				writeJSON(w, http.StatusOK, resp)
			})
			return
		case "retry":
			if r.Method != http.MethodPost {
				writeMethodNotAllowed(w, http.MethodPost)
				return
			}
			s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
				if !discardBoundedBody(w, r) {
					return
				}
				resp, status, apiErr := s.eng.RetrySMS(r.Context(), devID, msgID)
				if apiErr != nil {
					writeAPIError(w, apiErr)
					return
				}
				writeJSON(w, status, resp)
			})
			return
		}
	}
	writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
}

func (s *deviceServer) handleEvents(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeError(w, contract.ErrInternal, "streaming unsupported", "", 0)
		return
	}

	// Allocate the hello event ID BEFORE subscribing so queued events have
	// strictly higher IDs than hello; subscribe BEFORE snapshotting hello so
	// no event between snapshot and subscribe is lost.
	helloID := s.eng.SSE().NextID()
	ch, unsub := s.eng.SSE().Subscribe(devID)
	defer unsub()

	hello := s.eng.HelloEventFor(devID)
	helloBytes, err := json.Marshal(hello)
	if err != nil {
		writeError(w, contract.ErrInternal, "failed to encode hello event", "", 0)
		return
	}

	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	// Connection is a hop-by-hop header HTTP/2 forbids; it is only sent
	// on HTTP/1.x (where it tells proxies to keep the stream open).
	if r.ProtoMajor == 1 {
		w.Header().Set("Connection", "keep-alive")
	}
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)

	rc := http.NewResponseController(w)
	const sseWriteTimeout = 10 * time.Second
	writeWithDeadline := func(fn func() error) error {
		_ = rc.SetWriteDeadline(time.Now().Add(sseWriteTimeout))
		if err := fn(); err != nil {
			return err
		}
		flusher.Flush()
		_ = rc.SetWriteDeadline(time.Time{})
		return nil
	}

	if err := writeWithDeadline(func() error {
		return writeSSEEvent(w, helloID, contract.EventHello, helloBytes)
	}); err != nil {
		return
	}

	ticker := time.NewTicker(s.keepAlive)
	defer ticker.Stop()

	for {
		select {
		case <-r.Context().Done():
			return
		case ev, open := <-ch:
			if !open {
				return
			}
			if err := writeWithDeadline(func() error {
				return writeSSEEvent(w, ev.ID, ev.Type, ev.Data)
			}); err != nil {
				return
			}
		case <-ticker.C:
			if err := writeWithDeadline(func() error {
				_, err := fmt.Fprint(w, ": ping\n\n")
				return err
			}); err != nil {
				return
			}
		}
	}
}

func writeSSEEvent(w http.ResponseWriter, id int64, evType contract.EventType, data []byte) error {
	_, err := fmt.Fprintf(w, "id: %d\nevent: %s\ndata: %s\n\n", id, evType, data)
	return err
}
