package httpapi

import (
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// handleSendToAssistant serves POST /v1/calls/{call_id}/assistant
// (call-service-api.md 4.16): the body is decoded strictly (400
// bad_request), the first name and the ring checked (422 invalid_field on
// first_name or ring), then the engine sends the call
// (engine.SendRingToAssistant). The first name is never logged or echoed.
func (s *deviceServer) handleSendToAssistant(w http.ResponseWriter, r *http.Request, devID contract.DeviceID, callID contract.CallID) {
	var req contract.AssistantRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	name, fe := req.Validate()
	if fe != nil {
		msg := "first_name must be 1 to 40 characters on one line"
		if fe.Field == contract.RingField {
			msg = "ring must be a whole number from 1"
		}
		writeError(w, fe.Code, msg, fe.Field, 0)
		return
	}
	resp, apiErr := s.eng.SendRingToAssistant(r.Context(), devID, callID, name, req.SentRing())
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}
