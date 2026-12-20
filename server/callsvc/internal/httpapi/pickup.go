package httpapi

import (
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The receptionist's live routes (call-service-api.md 4.16): GET
// /v1/calls/{call_id}/live-transcript and POST /v1/calls/{call_id}/pickup.
func (s *deviceServer) serveAssistantLive(w http.ResponseWriter, r *http.Request, sourceIP string, callID contract.CallID, action string) {
	switch action {
	case "live-transcript":
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, _ *http.Request, devID contract.DeviceID) {
			lt, apiErr := s.eng.LiveTranscriptFor(devID, callID)
			if apiErr != nil {
				writeAPIError(w, apiErr)
				return
			}
			writeJSON(w, http.StatusOK, lt)
		})
	case "pickup":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.withAuth(w, r, sourceIP, func(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
			// No body, or {}: anything else is 400 bad_request and claims
			// nothing.
			if !decodeOptionalEmptyObject(w, r) {
				return
			}
			resp, apiErr := s.eng.PickupCall(r.Context(), devID, callID)
			if apiErr != nil {
				writeAPIError(w, apiErr)
				return
			}
			writeJSON(w, http.StatusOK, resp)
		})
	}
}
