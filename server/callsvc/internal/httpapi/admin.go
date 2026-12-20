package httpapi

import (
	"errors"
	"io"
	"net/http"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

type adminServer struct {
	eng *engine.Engine
}

// NewAdminHandler builds the local Unix-socket Admin API handler.
func NewAdminHandler(eng *engine.Engine) http.Handler {
	return &adminServer{eng: eng}
}

func (s *adminServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := r.URL.Path
	switch {
	case path == contract.PathAdminHealth:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		writeJSON(w, http.StatusOK, s.eng.AdminHealth())
		return

	case path == contract.PathAdminPairing:
		if r.Method != http.MethodDelete {
			writeMethodNotAllowed(w, http.MethodDelete)
			return
		}
		if apiErr := s.eng.AdminResetPairingPIN(); apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		w.WriteHeader(http.StatusNoContent)
		return

	case path == contract.PathAdminEnrollmentCodes:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		var req contract.CreateEnrollmentCodeRequest
		if !decodeStrictJSON(w, r, &req) {
			return
		}
		resp, apiErr := s.eng.CreateEnrollmentCode(req)
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		writeJSON(w, http.StatusCreated, resp)
		return

	case path == contract.PathAdminDevices:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		writeJSON(w, http.StatusOK, s.eng.ListDevices())
		return

	case path == contract.PathAdminCalls:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		writeJSON(w, http.StatusOK, s.eng.AdminListCalls())
		return

	case path == contract.PathAdminSMS:
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		writeJSON(w, http.StatusOK, s.eng.AdminListSMS())
		return

	case path == contract.PathAdminSMSSync:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		if !discardBoundedBody(w, r) {
			return
		}
		resp, apiErr := s.eng.SyncSMS(r.Context())
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		writeJSON(w, http.StatusOK, resp)
		return

	case path == contract.PathAdminWorkerToken:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		if !discardBoundedBody(w, r) {
			return
		}
		token, apiErr := s.eng.NewWorkerToken()
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusCreated, contract.AdminWorkerTokenResponse{Token: token})
		return

	case path == contract.PathAdminReceptionistSelfTest:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		body := http.MaxBytesReader(w, r.Body, contract.MaxSelfTestCallerBytes)
		pcm, err := io.ReadAll(body)
		if err != nil {
			var maxErr *http.MaxBytesError
			if errors.As(err, &maxErr) {
				writeError(w, contract.ErrPayloadTooLarge, "the caller recording is longer than 60 s", "", 0)
				return
			}
			writeError(w, contract.ErrBadRequest, "could not read the caller recording", "", 0)
			return
		}
		rep, apiErr := s.eng.ReceptionistSelfTest(r.Context(), pcm)
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusOK, rep)
		return

	// The Proxmox backup hook's report (link-callsvc backup record).
	case path == contract.PathAdminBackups:
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		var req contract.AdminRecordBackupRequest
		if !decodeStrictJSON(w, r, &req) {
			return
		}
		b, apiErr := s.eng.RecordBackup(req)
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		writeJSON(w, http.StatusCreated, b)
		return

	case strings.HasPrefix(path, "/admin/v1/devices/"):
		s.routeDevicePath(w, r, strings.TrimPrefix(path, "/admin/v1/devices/"))
		return
	}

	writeError(w, contract.ErrNotFound, "admin endpoint not found", "", 0)
}

func (s *adminServer) routeDevicePath(w http.ResponseWriter, r *http.Request, rest string) {
	parts := strings.Split(rest, "/")
	if len(parts) == 1 && parts[0] != "" {
		if r.Method != http.MethodPatch {
			writeMethodNotAllowed(w, http.MethodPatch)
			return
		}
		devID := contract.DeviceID(parts[0])
		if !devID.Valid() {
			writeError(w, contract.ErrNotFound, "device not found", "", 0)
			return
		}
		var req contract.AdminUpdateDeviceRequest
		if !decodeStrictJSON(w, r, &req) {
			return
		}
		view, apiErr := s.eng.AdminUpdateDevice(r.Context(), devID, req)
		if apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		writeJSON(w, http.StatusOK, view)
		return
	}

	if len(parts) == 2 && parts[0] != "" && parts[1] == "revoke" {
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		if !discardBoundedBody(w, r) {
			return
		}
		devID := contract.DeviceID(parts[0])
		if !devID.Valid() {
			writeError(w, contract.ErrNotFound, "device not found", "", 0)
			return
		}
		if apiErr := s.eng.RevokeDevice(r.Context(), devID, true); apiErr != nil {
			writeAPIError(w, apiErr)
			return
		}
		w.WriteHeader(http.StatusNoContent)
		return
	}

	writeError(w, contract.ErrNotFound, "admin endpoint not found", "", 0)
}
