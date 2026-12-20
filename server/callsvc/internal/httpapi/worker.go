package httpapi

import (
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

// The worker's routes (call-service-api.md 4.15, contract/worker.go), on
// the device API's listener but apart from its routing: the apps never
// call them and they are not in openapi.json. Every request passes, in
// this order and failing closed:
//
//  1. the device API's networks (ServeHTTP, 403 forbidden);
//  2. the home LAN by phone management's not-home list, refused while it
//     isn't configured (403 home_lan_only);
//  3. the worker token (401 unauthorized, with the device API's failure
//     limits per source).
//
// Then the route and the method. Logs never carry the token.

// workerPrefix starts every worker path.
const workerPrefix = "/v1/worker/"

// workerHomeOnlyMessage is the message of a worker request refused away
// from home.
const workerHomeOnlyMessage = "worker requests are accepted from the home network only"

func (s *deviceServer) serveWorker(w http.ResponseWriter, r *http.Request, sourceIP string) {
	if !s.phonesAtHome(sourceIP) {
		writeError(w, contract.ErrHomeLANOnly, workerHomeOnlyMessage, "", 0)
		return
	}
	if apiErr := s.eng.AuthenticateWorker(sourceIP, extractBearer(r)); apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.Header().Set("Cache-Control", "no-store")

	path := r.URL.Path
	if path == contract.PathWorkerHeartbeat {
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.handleWorkerHeartbeat(w, r)
		return
	}
	if path == contract.PathWorkerJobsClaim {
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.handleWorkerClaim(w, r)
		return
	}
	rest, ok := strings.CutPrefix(path, workerPrefix+"jobs/")
	if !ok {
		writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
		return
	}
	parts := strings.Split(rest, "/")
	if len(parts) < 2 || parts[0] == "" {
		writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
		return
	}
	jobID := contract.JobID(parts[0])
	switch {
	case len(parts) == 3 && parts[1] == "audio" && parts[2] != "":
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		s.handleWorkerAudio(w, jobID, contract.WorkerTrack(parts[2]))
	case len(parts) == 2 && parts[1] == "result":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.handleWorkerResult(w, r, jobID)
	case len(parts) == 2 && parts[1] == "fail":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		s.handleWorkerFail(w, r, jobID)
	default:
		writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
	}
}

// handleWorkerClaim long-polls for a job: 200 with the job, or 204 when
// none could be claimed within wait_s.
func (s *deviceServer) handleWorkerClaim(w http.ResponseWriter, r *http.Request) {
	var req contract.WorkerClaimRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, "wait_s must be 0 to "+strconv.Itoa(contract.MaxWorkerClaimWaitSeconds), fe.Field, 0)
		return
	}
	corrections := r.Header.Get(contract.WorkerCorrectionsHeader) == "1"
	heartbeat := r.Header.Get(contract.WorkerHeartbeatHeader) == "1"
	wait := time.Duration(req.WaitSeconds) * time.Second
	s.eng.WorkerClaimStart(wait, heartbeat)
	job := s.eng.ClaimWorkerJob(r.Context(), wait, engine.WorkerFeatures{
		Corrections:     corrections,
		TranscriptFirst: corrections && r.Header.Get(contract.WorkerTranscriptFirstHeader) == "1",
	})
	s.eng.WorkerClaimEnd(job, r.Context().Err() == nil)
	if job == nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	writeJSON(w, http.StatusOK, contract.WorkerClaimResponse{Job: *job})
}

// handleWorkerHeartbeat records a worker liveness heartbeat (204).
func (s *deviceServer) handleWorkerHeartbeat(w http.ResponseWriter, r *http.Request) {
	var req contract.WorkerHeartbeatRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, "expected idle without a job, or busy with a valid job_id", fe.Field, 0)
		return
	}
	s.eng.WorkerHeartbeat(req.State, req.JobID)
	w.WriteHeader(http.StatusNoContent)
}

// handleWorkerAudio streams one track of a job's recording.
func (s *deviceServer) handleWorkerAudio(w http.ResponseWriter, jobID contract.JobID, track contract.WorkerTrack) {
	rc, size, apiErr := s.eng.OpenTranscriptAudio(jobID, track)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	defer rc.Close()
	s.eng.WorkerJobActivity(jobID, false)
	w.Header().Set("Content-Type", "audio/wav")
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(http.StatusOK)
	_, _ = io.CopyN(w, rc, size)
}

// handleWorkerResult stores a job's transcript and summary (204).
func (s *deviceServer) handleWorkerResult(w http.ResponseWriter, r *http.Request, jobID contract.JobID) {
	if !jobID.Valid() {
		writeError(w, contract.ErrNotFound, "job not found", "", 0)
		return
	}
	var req contract.WorkerResultRequest
	if !decodeStrictJSONLimit(w, r, &req, contract.MaxWorkerResultBodyBytes) {
		return
	}
	if fe := req.Validate(); fe != nil {
		// The field names where; the message never repeats the text.
		writeError(w, fe.Code, "the result is not valid", fe.Field, 0)
		return
	}
	if apiErr := s.eng.TranscriptResult(jobID, req); apiErr != nil {
		s.eng.WorkerJobActivity(jobID, apiErr.Code == contract.ErrNotFound)
		writeAPIError(w, apiErr)
		return
	}
	s.eng.WorkerJobActivity(jobID, true)
	w.WriteHeader(http.StatusNoContent)
}

// handleWorkerFail counts a failed attempt with a fixed word (204).
func (s *deviceServer) handleWorkerFail(w http.ResponseWriter, r *http.Request, jobID contract.JobID) {
	if !jobID.Valid() {
		writeError(w, contract.ErrNotFound, "job not found", "", 0)
		return
	}
	var req contract.WorkerFailRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, "reason must be one of the fixed failure words", fe.Field, 0)
		return
	}
	if apiErr := s.eng.TranscriptFailure(jobID, req.Reason); apiErr != nil {
		s.eng.WorkerJobActivity(jobID, apiErr.Code == contract.ErrNotFound)
		writeAPIError(w, apiErr)
		return
	}
	s.eng.WorkerJobActivity(jobID, true)
	w.WriteHeader(http.StatusNoContent)
}

// handleTranscript answers GET /v1/calls/{call_id}/transcript.
func (s *deviceServer) handleTranscript(w http.ResponseWriter, callID contract.CallID) {
	resp, apiErr := s.eng.GetTranscript(callID)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, resp)
}

func (s *deviceServer) handleVocabulary(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	w.Header().Set("Cache-Control", "no-store")
	if r.Method == http.MethodGet {
		writeJSON(w, http.StatusOK, s.eng.Vocabulary())
		return
	}
	var p contract.PutVocabularyRequest
	if !decodeStrictJSONLimit(w, r, &p, contract.MaxCorrectionBodyBytes) {
		return
	}
	v, err := s.eng.PutVocabulary(p)
	if err != nil {
		writeAPIError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, v)
}
