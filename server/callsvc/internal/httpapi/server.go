package httpapi

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/url"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	"github.com/DigitalPals/link/server/callsvc/internal/voicepreview"
)

// The apps' server pages (section 4.17): the activity log, the published
// releases, the backups and restarts; and the assistant's voices.

// VoicePreviews makes the assistant's voice samples (section 4.18). It is
// voicepreview.Cache in production.
type VoicePreviews interface {
	Preview(ctx context.Context, voice string) ([]byte, error)
}

// WithGatewayReleases shows the published Link Gateway release in
// GET /v1/releases. Without it the Gateway's release is null.
func WithGatewayReleases(rel *apprelease.Store) DeviceOption {
	return func(s *deviceServer) { s.gatewayReleases = rel }
}

// WithVoicePreviews serves the voice samples from p. Without it (no OpenAI
// key) a sample is 503 assistant_unavailable.
func WithVoicePreviews(p VoicePreviews) DeviceOption {
	return func(s *deviceServer) { s.voicePreviews = p }
}

// voicePreviewRetryAfterS: when a sample couldn't be made, try again after
// this long.
const voicePreviewRetryAfterS = 30

// serverPage reports whether path is one of the server pages' routes.
func serverPage(path string) bool {
	switch path {
	case contract.PathActivity, contract.PathReleases, contract.PathBackups, contract.PathServerRestart, contract.PathAssistantVoices:
		return true
	}
	return strings.HasPrefix(path, contract.PathAssistantVoices+"/")
}

// serveServerPage routes a serverPage path, every one behind the phone's
// token.
func (s *deviceServer) serveServerPage(w http.ResponseWriter, r *http.Request, sourceIP, path string) {
	method, handler := http.MethodGet, func(http.ResponseWriter, *http.Request, contract.DeviceID) {}
	switch path {
	case contract.PathActivity:
		handler = s.handleActivity
	case contract.PathReleases:
		handler = s.handleReleases
	case contract.PathBackups:
		handler = s.handleBackups
	case contract.PathServerRestart:
		method, handler = http.MethodPost, s.handleServerRestart
	case contract.PathAssistantVoices:
		handler = s.handleAssistantVoices
	default:
		rest := strings.TrimPrefix(path, contract.PathAssistantVoices+"/")
		voice, tail, ok := strings.Cut(rest, "/")
		if !ok || voice == "" || tail != "preview" {
			writeError(w, contract.ErrNotFound, "endpoint not found", "", 0)
			return
		}
		handler = func(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) { s.handleVoicePreview(w, r, voice) }
	}
	if r.Method != method {
		writeMethodNotAllowed(w, method)
		return
	}
	s.withAuth(w, r, sourceIP, handler)
}

// handleActivity serves GET /v1/activity.
func (s *deviceServer) handleActivity(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, contract.ErrBadRequest, "malformed query string", "", 0)
		return
	}
	q, fe := contract.ParseActivityQuery(values)
	if fe != nil {
		if fe.Code == contract.ErrBadRequest {
			writeError(w, fe.Code, "unknown query parameter", "", 0)
			return
		}
		writeError(w, fe.Code, "invalid "+fe.Field, fe.Field, 0)
		return
	}
	writeJSON(w, http.StatusOK, s.eng.Activity(q))
}

// handleReleases serves GET /v1/releases: each app's published release,
// null while none is.
func (s *deviceServer) handleReleases(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	var resp contract.ReleasesResponse
	for _, src := range []struct {
		store *apprelease.Store
		into  **contract.Release
	}{{s.releases, &resp.Android}, {s.gatewayReleases, &resp.Gateway}} {
		if src.store == nil {
			continue
		}
		rel, err := src.store.Current()
		if errors.Is(err, apprelease.ErrNotPublished) {
			continue
		}
		if err != nil {
			writeError(w, contract.ErrInternal, "could not read a release", "", 0)
			return
		}
		*src.into = contract.ReleaseOf(rel)
	}
	writeJSON(w, http.StatusOK, resp)
}

// handleBackups serves GET /v1/backups.
func (s *deviceServer) handleBackups(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	writeJSON(w, http.StatusOK, s.eng.Backups())
}

// handleServerRestart serves POST /v1/server/restart: 202 before the
// restart starts.
func (s *deviceServer) handleServerRestart(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.RestartRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	resp, apiErr := s.eng.RestartServer(devID, req)
	if apiErr != nil {
		writeAPIError(w, apiErr)
		return
	}
	writeJSON(w, http.StatusAccepted, resp)
}

// handleAssistantVoices serves GET /v1/assistant/voices.
func (s *deviceServer) handleAssistantVoices(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	writeJSON(w, http.StatusOK, contract.AssistantVoicesResponse{Voices: contract.ReceptionistVoices})
}

// handleVoicePreview serves GET /v1/assistant/voices/{voice_id}/preview:
// the voice's sample as audio/wav.
func (s *deviceServer) handleVoicePreview(w http.ResponseWriter, r *http.Request, voice string) {
	if !contract.ReceptionistVoiceValid(voice) {
		writeError(w, contract.ErrNotFound, "unknown voice", "", 0)
		return
	}
	if s.voicePreviews == nil {
		writeError(w, contract.ErrAssistantUnavailable, "the assistant has no OpenAI key", "", 0)
		return
	}
	wav, err := s.voicePreviews.Preview(r.Context(), voice)
	switch {
	case errors.Is(err, voicepreview.ErrUnknownVoice):
		writeError(w, contract.ErrNotFound, "unknown voice", "", 0)
		return
	case errors.Is(err, voicepreview.ErrNoAssistant):
		writeError(w, contract.ErrAssistantUnavailable, "the assistant has no working OpenAI key", "", 0)
		return
	case err != nil:
		if r.Context().Err() != nil {
			return // the phone has gone
		}
		slog.Warn("voice preview failed", "voice", voice, "error", err)
		writeError(w, contract.ErrServiceUnavailable, "could not make the sample, try again later", "", voicePreviewRetryAfterS)
		return
	}
	w.Header().Set("Content-Type", "audio/wav")
	w.Header().Set("Cache-Control", "private, max-age=86400")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(wav)
}
