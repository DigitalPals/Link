package httpapi

import (
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// handleCallTranscribe serves PUT /v1/calls/{call_id}/transcribe
// (call-service-api.md 4.14, "Transcribing one call"): the body is decoded
// strictly (an unknown field or a wrong type is 400 bad_request), a
// missing or null enabled is 422 invalid_field "enabled", and the engine
// decides who and when.
func (s *deviceServer) handleCallTranscribe(w http.ResponseWriter, r *http.Request, devID contract.DeviceID, callID contract.CallID) {
	var req contract.TranscribeRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	enabled, fe := req.Validate()
	if fe != nil {
		writeError(w, fe.Code, "enabled is required", fe.Field, 0)
		return
	}
	resp, apiErr := s.eng.SetCallTranscribe(devID, callID, enabled)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusOK, resp)
}
