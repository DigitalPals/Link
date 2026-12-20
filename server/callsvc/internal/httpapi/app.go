package httpapi

import (
	"errors"
	"log/slog"
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

// handleAndroidRelease is GET /v1/app/android: the published release, or
// 404 not_found when there is none.
func (s *deviceServer) handleAndroidRelease(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	if s.releases == nil {
		writeError(w, contract.ErrNotFound, "no android release published", "", 0)
		return
	}
	rel, err := s.releases.Current()
	if errors.Is(err, apprelease.ErrNotPublished) {
		writeError(w, contract.ErrNotFound, "no android release published", "", 0)
		return
	}
	if err != nil {
		slog.Error("android release unreadable", "error", err)
		writeError(w, contract.ErrInternal, "android release unreadable", "", 0)
		return
	}
	writeJSON(w, http.StatusOK, rel)
}

// handleAndroidAPK is GET /v1/app/android/apk: the APK, with Range,
// If-Range and If-None-Match handled by http.ServeContent against the
// SHA-256 ETag.
func (s *deviceServer) handleAndroidAPK(w http.ResponseWriter, r *http.Request, _ contract.DeviceID) {
	if s.releases == nil {
		writeError(w, contract.ErrNotFound, "no android release published", "", 0)
		return
	}
	f, rel, err := s.releases.Open()
	if errors.Is(err, apprelease.ErrNotPublished) {
		writeError(w, contract.ErrNotFound, "no android release published", "", 0)
		return
	}
	if err != nil {
		slog.Error("android apk unreadable", "error", err)
		writeError(w, contract.ErrInternal, "android apk unreadable", "", 0)
		return
	}
	defer f.Close()
	h := w.Header()
	h.Set("Content-Type", contract.AndroidAPKContentType)
	h.Set("ETag", `"`+rel.SHA256+`"`)
	h.Set("Cache-Control", "no-cache")
	h.Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, "", rel.PublishedAt, f)
}
