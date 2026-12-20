package httpapi

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

// appEnv is a call service with an Android release store and one enrolled
// Android phone.
type appEnv struct {
	*historyEnv
	releases *apprelease.Store
	devH     http.Handler
	token    string
}

func newAppEnv(t *testing.T) *appEnv {
	t.Helper()
	env := newHistoryEnv(t, nil)
	rel := apprelease.New(filepath.Join(env.dir, "state"))
	h, err := NewDeviceHandler(env.eng, WithAndroidReleases(rel))
	if err != nil {
		t.Fatal(err)
	}
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false)
	return &appEnv{historyEnv: env, releases: rel, devH: h, token: fold.Credentials.APIToken}
}

func (env *appEnv) publish(code int, body string) (contract.AndroidAppRelease, []byte) {
	env.t.Helper()
	data := append([]byte("PK\x03\x04"), []byte(body)...)
	p := filepath.Join(env.t.TempDir(), "app.apk")
	if err := os.WriteFile(p, data, 0o600); err != nil {
		env.t.Fatal(err)
	}
	rel, err := env.releases.Publish(apprelease.PublishRequest{
		APKPath: p, VersionCode: code, VersionName: "0.3.0", Notes: "Clearer calls.",
		Now: time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC),
	})
	if err != nil {
		env.t.Fatal(err)
	}
	return rel, data
}

func (env *appEnv) get(path, token string, header map[string]string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, path, nil)
	req.RemoteAddr = lanAddr
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for k, v := range header {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	env.devH.ServeHTTP(rec, req)
	return rec
}

func errorCode(t *testing.T, rec *httptest.ResponseRecorder) contract.ErrorCode {
	t.Helper()
	var er contract.ErrorResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &er); err != nil {
		t.Fatalf("error body %q: %v", rec.Body.String(), err)
	}
	return er.Error.Code
}

func TestAndroidAppNeedsAuthAndAllowedNetwork(t *testing.T) {
	env := newAppEnv(t)
	env.publish(57, "apk")
	for _, path := range []string{contract.PathAppAndroid, contract.PathAppAndroidAPK} {
		if rec := env.get(path, "", nil); rec.Code != http.StatusUnauthorized || errorCode(t, rec) != contract.ErrUnauthorized {
			t.Errorf("%s without token: %d %s", path, rec.Code, rec.Body)
		}
		if rec := env.get(path, "lnkd_"+strings.Repeat("A", 43), nil); rec.Code != http.StatusUnauthorized {
			t.Errorf("%s with an unknown token: %d", path, rec.Code)
		}
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.RemoteAddr = "203.0.113.5:443"
		req.Header.Set("Authorization", "Bearer "+env.token)
		rec := httptest.NewRecorder()
		env.devH.ServeHTTP(rec, req)
		if rec.Code != http.StatusForbidden || errorCode(t, rec) != contract.ErrForbidden {
			t.Errorf("%s from the internet: %d", path, rec.Code)
		}
	}
}

func TestAndroidAppNotFoundWhenNothingPublished(t *testing.T) {
	env := newAppEnv(t)
	for _, path := range []string{contract.PathAppAndroid, contract.PathAppAndroidAPK} {
		rec := env.get(path, env.token, nil)
		if rec.Code != http.StatusNotFound || errorCode(t, rec) != contract.ErrNotFound {
			t.Errorf("%s: %d %s, want 404 not_found", path, rec.Code, rec.Body)
		}
	}
	// A service started without a release store answers the same.
	h, err := NewDeviceHandler(env.eng)
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{contract.PathAppAndroid, contract.PathAppAndroidAPK} {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.RemoteAddr = lanAddr
		req.Header.Set("Authorization", "Bearer "+env.token)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != http.StatusNotFound || errorCode(t, rec) != contract.ErrNotFound {
			t.Errorf("%s without a store: %d", path, rec.Code)
		}
	}
}

func TestAndroidAppMethods(t *testing.T) {
	env := newAppEnv(t)
	env.publish(57, "apk")
	for _, path := range []string{contract.PathAppAndroid, contract.PathAppAndroidAPK} {
		for _, m := range []string{http.MethodPost, http.MethodPut, http.MethodDelete} {
			rec := doReq(env.devH, m, path, lanAddr, env.token, nil)
			if rec.Code != http.StatusMethodNotAllowed || errorCode(t, rec) != contract.ErrMethodNotAllowed || rec.Header().Get("Allow") != http.MethodGet {
				t.Errorf("%s %s: %d allow=%q", m, path, rec.Code, rec.Header().Get("Allow"))
			}
		}
	}
	if rec := env.get("/v1/app/ios", env.token, nil); rec.Code != http.StatusNotFound {
		t.Errorf("/v1/app/ios: %d", rec.Code)
	}
}

func TestAndroidAppManifest(t *testing.T) {
	env := newAppEnv(t)
	_, data := env.publish(57, "the apk bytes")
	rec := env.get(contract.PathAppAndroid, env.token, nil)
	if rec.Code != http.StatusOK || rec.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("manifest: %d %q", rec.Code, rec.Header().Get("Content-Type"))
	}
	dec := json.NewDecoder(bytes.NewReader(rec.Body.Bytes()))
	dec.DisallowUnknownFields()
	var got contract.AndroidAppRelease
	if err := dec.Decode(&got); err != nil {
		t.Fatal(err)
	}
	h := sha256.Sum256(data)
	want := contract.AndroidAppRelease{
		VersionCode: 57, VersionName: "0.3.0", SizeBytes: int64(len(data)), SHA256: hex.EncodeToString(h[:]),
		ReleaseNotes: "Clearer calls.", PublishedAt: time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC),
		DownloadPath: contract.PathAppAndroidAPK,
	}
	if got != want {
		t.Fatalf("manifest %+v\nwant %+v", got, want)
	}
	var raw map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &raw)
	for _, k := range []string{"version_code", "version_name", "size_bytes", "sha256", "release_notes", "published_at", "download_path"} {
		if _, ok := raw[k]; !ok {
			t.Errorf("manifest lacks %s", k)
		}
	}
	// A new publish shows at once, without a restart.
	env.publish(58, "newer")
	rec = env.get(contract.PathAppAndroid, env.token, nil)
	_ = json.Unmarshal(rec.Body.Bytes(), &got)
	if got.VersionCode != 58 {
		t.Fatalf("after a publish the manifest says %d", got.VersionCode)
	}
}

func TestAndroidAppDownloadRangeAndETag(t *testing.T) {
	env := newAppEnv(t)
	rel, data := env.publish(57, strings.Repeat("0123456789", 100))
	etag := `"` + rel.SHA256 + `"`

	rec := env.get(contract.PathAppAndroidAPK, env.token, nil)
	if rec.Code != http.StatusOK || !bytes.Equal(rec.Body.Bytes(), data) {
		t.Fatalf("download: %d, %d bytes", rec.Code, rec.Body.Len())
	}
	hdr := rec.Header()
	if hdr.Get("Content-Type") != contract.AndroidAPKContentType || hdr.Get("ETag") != etag ||
		hdr.Get("Accept-Ranges") != "bytes" || hdr.Get("Content-Length") != "1004" {
		t.Fatalf("download headers %v", hdr)
	}

	// Resume from byte 500.
	rec = env.get(contract.PathAppAndroidAPK, env.token, map[string]string{"Range": "bytes=500-"})
	if rec.Code != http.StatusPartialContent || !bytes.Equal(rec.Body.Bytes(), data[500:]) ||
		rec.Header().Get("Content-Range") != "bytes 500-1003/1004" {
		t.Fatalf("range: %d %q", rec.Code, rec.Header().Get("Content-Range"))
	}
	// If-Range with the current ETag keeps the range; a stale one gets everything.
	rec = env.get(contract.PathAppAndroidAPK, env.token, map[string]string{"Range": "bytes=0-3", "If-Range": etag})
	if rec.Code != http.StatusPartialContent || rec.Body.String() != "PK\x03\x04" {
		t.Fatalf("if-range current: %d %q", rec.Code, rec.Body.String())
	}
	rec = env.get(contract.PathAppAndroidAPK, env.token, map[string]string{"Range": "bytes=0-3", "If-Range": `"` + strings.Repeat("0", 64) + `"`})
	if rec.Code != http.StatusOK || rec.Body.Len() != len(data) {
		t.Fatalf("if-range stale: %d", rec.Code)
	}
	rec = env.get(contract.PathAppAndroidAPK, env.token, map[string]string{"Range": "bytes=5000-"})
	if rec.Code != http.StatusRequestedRangeNotSatisfiable {
		t.Fatalf("range past the end: %d", rec.Code)
	}
	rec = env.get(contract.PathAppAndroidAPK, env.token, map[string]string{"If-None-Match": etag})
	if rec.Code != http.StatusNotModified {
		t.Fatalf("if-none-match: %d", rec.Code)
	}
}

func TestAndroidAppDisabledDeviceIsRefused(t *testing.T) {
	env := newAppEnv(t)
	env.publish(57, "apk")
	fold := env.enroll("Second", contract.PlatformAndroid, false)
	off := false
	if _, apiErr := env.eng.AdminUpdateDevice(context.Background(), fold.Device.DeviceID, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}
	rec := env.get(contract.PathAppAndroidAPK, fold.Credentials.APIToken, nil)
	if rec.Code != http.StatusForbidden || errorCode(t, rec) != contract.ErrDeviceDisabled {
		t.Fatalf("disabled device: %d %s", rec.Code, rec.Body)
	}
}
