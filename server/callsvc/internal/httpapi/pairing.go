package httpapi

import (
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func (s *deviceServer) handlePairing(w http.ResponseWriter, r *http.Request, sourceIP string) {
	w.Header().Set("Cache-Control", "no-store")
	if !s.phonesAtHome(sourceIP) {
		writeError(w, contract.ErrHomeLANOnly, homeLANOnlyMessage, "", 0)
		return
	}
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, s.eng.PairingStatus())
	case http.MethodPost:
		var req contract.PairingRequest
		if !decodeStrictJSON(w, r, &req) {
			return
		}
		resp, apiErr := s.eng.PairPhone(r.Context(), req)
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		resp.Device.ServerAddresses = s.serverAddresses
		writeJSON(w, http.StatusCreated, resp)
	case http.MethodPut:
		s.withAuth(w, r, sourceIP, s.handleSetPairingPIN)
	default:
		writeMethodNotAllowed(w, "GET, POST, PUT")
	}
}

func (s *deviceServer) handleSetPairingPIN(w http.ResponseWriter, r *http.Request, actor contract.DeviceID) {
	var req contract.PairingPINRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if apiErr := s.eng.SetPairingPIN(actor, req); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
