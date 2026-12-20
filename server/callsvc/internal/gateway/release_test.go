package gateway

import (
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"errors"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// gatewayAPK publishes a made-up Gateway APK of size bytes and returns its
// release and content.
func gatewayAPK(t *testing.T, store *apprelease.Store, code int, name string, size int) (client.AndroidAppRelease, []byte) {
	t.Helper()
	data := make([]byte, size)
	copy(data, "PK\x03\x04")
	for i := 4; i < size; i++ {
		data[i] = byte(i*7 + code)
	}
	path := filepath.Join(t.TempDir(), "gateway.apk")
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	rel, err := store.Publish(apprelease.PublishRequest{APKPath: path, VersionCode: code, VersionName: name, Now: time.Now()})
	if err != nil {
		t.Fatal(err)
	}
	return rel, data
}

func hexSum(b []byte) string {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:])
}

func (r *rig) checkRelease(want int) c.Release {
	r.Helper()
	body := r.request(c.ReleasePath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), want)
	if want != 200 {
		return c.Release{}
	}
	rel, err := c.Decode[c.Release](body)
	if err != nil {
		r.Fatal(err)
	}
	return rel
}

// Only the confirmed pairing hears about a release, and only after it
// proves both its credential and binding. Nobody else learns whether one
// exists.
func TestReleaseOnlyForThePairing(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	published, _ := gatewayAPK(t, store, 16, "0.12.0", 4096)
	poll := wire(c.Poll{Binding: r.claim.Binding})

	r.request(c.ReleasePath, r.claim.Credential, poll, 401) // No pairing.
	r.claimed()
	r.request(c.ReleasePath, r.claim.Credential, poll, 401) // Claimed, not yet confirmed.
	r.pair()
	r.request(c.ReleasePath, randomToken(), poll, 401)
	r.request(c.ReleasePath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
	r.request(c.ReleasePath, r.claim.Binding, wire(c.Poll{Binding: r.claim.Credential}), 401)
	r.request(c.ReleasePath, r.claim.Credential, []byte(`{"binding":"x"}`), 400)
	if status, _ := r.exchange(c.ReleasePath, r.claim.Credential, poll, false); status != 400 {
		t.Fatal("invalid request accepted")
	}
	// The APK path never answers through the small-message exchange.
	if status, out := r.exchange(c.ReleaseAPKPath, r.claim.Credential, poll, true); status != 400 || out != nil {
		t.Fatal("apk through exchange")
	}

	got := r.checkRelease(200)
	if got != apprelease.Wire(published) || !got.Valid() {
		t.Fatalf("release %+v want %+v", got, published)
	}

	// Removal ends it: the old credential is refused again.
	if _, code := r.Remove(); code != "" {
		t.Fatal(code)
	}
	r.request(c.ReleasePath, r.claim.Credential, poll, 401)
}

func TestReleaseNotPublished(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.checkRelease(404) // Link without a release store.
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	r.checkRelease(404) // Nothing published.
	// The Link app's release is never the Gateway's.
	state := filepath.Dir(filepath.Dir(store.Dir()))
	link := apprelease.New(state)
	apk := filepath.Join(t.TempDir(), "link.apk")
	if err := os.WriteFile(apk, []byte("PK\x03\x04link app"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := link.Publish(apprelease.PublishRequest{APKPath: apk, VersionCode: 99, VersionName: "0.9.9"}); err != nil {
		t.Fatal(err)
	}
	r.checkRelease(404)
	// A damaged manifest is Link's problem, not a release: 503, nothing served.
	gatewayAPK(t, store, 16, "0.12.0", 64)
	if err := os.WriteFile(filepath.Join(store.Dir(), "manifest.json"), []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
	r.checkRelease(503)
}

// Asking for a release never changes what Link knows about the Pixel's
// readiness, the challenge or the routes; the old trial pairing may update
// too; a failed slot answers 503.
func TestReleaseLeavesRoutesAlone(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	gatewayAPK(t, store, 16, "0.12.0", 128)
	r.pair()
	r.sip = true
	r.admin("calls on")
	r.admin("sms on")
	both := c.Routes{Calls: true, SMS: true}
	next := r.poll(200)
	r.report(ready(next), both)
	pending := r.poll(200)
	for range 3 {
		r.checkRelease(200)
		r.request(c.ReleasePath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
	}
	if r.Routes() != both {
		t.Fatal("release check changed the routes")
	}
	r.report(ready(pending), both) // The challenge is still the one the poll issued.

	r.mu.Lock()
	legacy := r.Slot.pair
	legacy.Supervised, legacy.Spent, legacy.Enabled = true, 3, c.Routes{}
	if r.commit(legacy) != nil {
		t.Fatal("legacy fixture")
	}
	r.mu.Unlock()
	if r.Status().State != client.GatewayLegacyTrial {
		t.Fatal("not legacy")
	}
	r.checkRelease(200)

	r.mu.Lock()
	r.failed = true
	r.mu.Unlock()
	r.checkRelease(503)
}

// pixelServer serves the Gateway handler over TLS to 127.0.0.1 as the
// Pixel, with the listener's own timeouts.
func pixelServer(t *testing.T, r *rig, writeTimeout time.Duration) (*handler, *http.Client, string) {
	t.Helper()
	h := &handler{slot: r.Slot, lan: netip.MustParsePrefix("127.0.0.0/8"), pixel: netip.MustParseAddr("127.0.0.1")}
	srv := httptest.NewUnstartedServer(h)
	srv.Config.ErrorLog = log.New(io.Discard, "", 0)
	srv.Config.ReadTimeout, srv.Config.WriteTimeout = 5*time.Second, writeTimeout
	srv.Config.SetKeepAlivesEnabled(false)
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{r.cert}, MinVersion: tls.VersionTLS12}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	cl := &http.Client{Transport: &http.Transport{
		TLSClientConfig:    &tls.Config{InsecureSkipVerify: true}, // The pin is checked by the Pixel's own tests.
		DisableCompression: true,
	}}
	return h, cl, srv.URL
}

func (r *rig) downloadRequest(url string, sum string) *http.Request {
	r.Helper()
	body := wire(c.Download{Binding: r.claim.Binding, SHA256: sum})
	req, err := http.NewRequest("POST", url+c.ReleaseAPKPath, bytes.NewReader(body))
	if err != nil {
		r.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+string(r.claim.Credential))
	req.Header.Set("Content-Type", "application/json")
	return req
}

// The paired Pixel downloads exactly the release it checked: the APK's
// bytes with an exact length, no caching and the APK type. A download
// takes longer than the listener's write timeout for small answers.
func TestReleaseDownload(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	rel, data := gatewayAPK(t, store, 16, "0.12.0", 16<<20+17)
	r.pair()
	defer func(size int) { chunkBytes = size }(chunkBytes)
	chunkBytes = 64 << 10
	_, cl, url := pixelServer(t, r, 100*time.Millisecond)

	// The release check over the wire.
	req, _ := http.NewRequest("POST", url+c.ReleasePath, bytes.NewReader(wire(c.Poll{Binding: r.claim.Binding})))
	req.Header.Set("Authorization", "Bearer "+string(r.claim.Credential))
	req.Header.Set("Content-Type", "application/json")
	resp, err := cl.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	checked, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 200 || resp.Header.Get("Cache-Control") != "no-store" || !bytes.Equal(checked, wire(apprelease.Wire(rel))) {
		t.Fatalf("check %d %s", resp.StatusCode, checked)
	}

	resp, err = cl.Do(r.downloadRequest(url, rel.SHA256))
	if err != nil {
		t.Fatal(err)
	}
	h := resp.Header
	if resp.StatusCode != 200 || h.Get("Content-Type") != c.APKContentType || h.Get("Cache-Control") != "no-store" ||
		h.Get("Content-Length") != strconv.Itoa(len(data)) || resp.ContentLength != int64(len(data)) ||
		len(resp.TransferEncoding) != 0 || h.Get("Content-Encoding") != "" {
		t.Fatalf("download %d %v", resp.StatusCode, h)
	}
	// Read slowly: the server still writes well past the 100 ms write
	// timeout for small answers, with the socket buffers full.
	var got bytes.Buffer
	start := time.Now()
	for {
		n, err := io.CopyN(&got, resp.Body, 512<<10)
		if errors.Is(err, io.EOF) && n < 512<<10 {
			break
		}
		if err != nil {
			t.Fatalf("after %d bytes: %v", got.Len(), err)
		}
		time.Sleep(25 * time.Millisecond)
	}
	if time.Since(start) < 500*time.Millisecond {
		t.Fatal("the download was too quick to outlast the write timeout")
	}
	resp.Body.Close()
	if !bytes.Equal(got.Bytes(), data) || hexSum(got.Bytes()) != rel.SHA256 {
		t.Fatalf("got %d bytes, want %d", got.Len(), len(data))
	}

	// Someone else, or the wrong binding, gets nothing.
	other := r.downloadRequest(url, rel.SHA256)
	other.Header.Set("Authorization", "Bearer "+string(randomToken()))
	if resp, err := cl.Do(other); err != nil || resp.StatusCode != 401 || resp.ContentLength != 0 {
		t.Fatal("download without the credential")
	}
	wrong := wire(c.Download{Binding: randomToken(), SHA256: rel.SHA256})
	other = r.downloadRequest(url, rel.SHA256)
	other.Body, other.ContentLength = io.NopCloser(bytes.NewReader(wrong)), int64(len(wrong))
	if resp, err := cl.Do(other); err != nil || resp.StatusCode != 401 {
		t.Fatal("download with another binding")
	}
}

// A publish between the Pixel's check and its download: the old release
// is 409 (check again), the new one downloads. Nothing published is 404.
func TestReleaseDownloadOfAnotherRelease(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.pair()
	_, cl, url := pixelServer(t, r, 5*time.Second)
	do := func(sum string) (int, []byte) {
		resp, err := cl.Do(r.downloadRequest(url, sum))
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		body, err := io.ReadAll(resp.Body)
		if err != nil {
			t.Fatal(err)
		}
		return resp.StatusCode, body
	}
	if status, body := do(hexSum(nil)); status != 404 || len(body) != 0 {
		t.Fatal("download without a store")
	}
	r.Releases(store)
	if status, _ := do(hexSum(nil)); status != 404 {
		t.Fatal("download with nothing published")
	}
	first, _ := gatewayAPK(t, store, 16, "0.12.0", 1000)
	second, data := gatewayAPK(t, store, 17, "0.12.1", 2000)
	if status, body := do(first.SHA256); status != 409 || len(body) != 0 {
		t.Fatalf("old release: %d", status)
	}
	if status, body := do(second.SHA256); status != 200 || !bytes.Equal(body, data) {
		t.Fatalf("new release: %d", status)
	}
	// One download at a time.
	r.fetching.Store(true)
	if status, _ := do(second.SHA256); status != 429 {
		t.Fatal("second download at once")
	}
	r.fetching.Store(false)
	if status, _ := do(second.SHA256); status != 200 {
		t.Fatal("download after the other ended")
	}
	r.mu.Lock()
	r.failed = true
	r.mu.Unlock()
	if status, _ := do(second.SHA256); status != 503 {
		t.Fatal("download from a failed slot")
	}
}

// stalled is a ResponseWriter whose Write runs a hook after each chunk.
type stalled struct {
	*httptest.ResponseRecorder
	after    func(n int)
	deadline time.Time
}

func (s *stalled) Write(b []byte) (int, error) {
	n, err := s.ResponseRecorder.Write(b)
	s.after(n)
	return n, err
}

func (s *stalled) SetWriteDeadline(t time.Time) error {
	s.deadline = t
	return nil
}

// Removing the Gateway, or a failed slot, during a download ends it short
// of its Content-Length, so the Pixel discards what it got.
func TestReleaseDownloadEndsWithThePairing(t *testing.T) {
	for _, end := range []string{"removed", "failed", "paired again"} {
		t.Run(end, func(t *testing.T) {
			r := newRig(t)
			store := apprelease.NewGateway(t.TempDir())
			r.Releases(store)
			rel, data := gatewayAPK(t, store, 16, "0.12.0", 1<<20)
			r.pair()
			defer func(size int) { chunkBytes = size }(chunkBytes)
			chunkBytes = 64 << 10
			chunks := 0
			w := &stalled{ResponseRecorder: httptest.NewRecorder()}
			w.after = func(int) {
				if chunks++; chunks != 2 {
					return
				}
				switch end {
				case "removed":
					if _, code := r.Remove(); code != "" {
						t.Fatal(code)
					}
				case "failed":
					r.mu.Lock()
					r.failed = true
					r.mu.Unlock()
				case "paired again":
					if _, code := r.Remove(); code != "" {
						t.Fatal(code)
					}
					r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
					r.pair()
				}
			}
			r.serveRelease(w, r.claim.Credential, wire(c.Download{Binding: r.claim.Binding, SHA256: rel.SHA256}), true)
			if w.Code != 200 || w.Body.Len() != 2*chunkBytes || w.Body.Len() >= len(data) || r.fetching.Load() {
				t.Fatalf("%d: %d bytes of %d", w.Code, w.Body.Len(), len(data))
			}
			if w.deadline.IsZero() || time.Until(w.deadline) > chunkTimeout {
				t.Fatal("no pace for the download")
			}
		})
	}
}

// A connection without its own write deadline can't carry the slow APK:
// Link answers 503, empty, with no APK headers.
func TestReleaseDownloadWithoutAPace(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	rel, _ := gatewayAPK(t, store, 16, "0.12.0", 1000)
	r.pair()
	w := httptest.NewRecorder()
	w.Header().Set("Content-Length", "0") // As the handler sets it for every empty answer.
	r.serveRelease(w, r.claim.Credential, wire(c.Download{Binding: r.claim.Binding, SHA256: rel.SHA256}), true)
	if w.Code != 503 || w.Body.Len() != 0 || w.Header().Get("Content-Length") != "0" ||
		w.Header().Get("Content-Type") != "" || r.fetching.Load() {
		t.Fatalf("%d %q %q", w.Code, w.Header().Get("Content-Length"), w.Header().Get("Content-Type"))
	}
}

// A Pixel that stops reading is cut off: each chunk has its own deadline.
func TestReleaseDownloadStalledReader(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	rel, data := gatewayAPK(t, store, 16, "0.12.0", 48<<20)
	r.pair()
	defer func(d time.Duration) { chunkTimeout = d }(chunkTimeout)
	chunkTimeout = 200 * time.Millisecond
	_, cl, url := pixelServer(t, r, 5*time.Second)
	resp, err := cl.Do(r.downloadRequest(url, rel.SHA256))
	if err != nil || resp.StatusCode != 200 {
		t.Fatal("download")
	}
	defer resp.Body.Close()
	time.Sleep(time.Second) // Long past a chunk's deadline, with socket buffers full.
	got, err := io.ReadAll(resp.Body)
	if err == nil || len(got) >= len(data) {
		t.Fatalf("stalled download completed: %d of %d bytes, %v", len(got), len(data), err)
	}
	// The slot is free again for the next try.
	deadline := time.Now().Add(5 * time.Second)
	for r.fetching.Load() && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if r.fetching.Load() {
		t.Fatal("stalled download kept the slot")
	}
}

// Many checks and downloads at once from the Pixel: each answer is whole
// or refused, never two releases mixed, and the slot ends free.
func TestReleaseOverlappingRequests(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	rel, data := gatewayAPK(t, store, 16, "0.12.0", 512<<10)
	r.pair()
	h, cl, url := pixelServer(t, r, 5*time.Second)
	var wg sync.WaitGroup
	statuses := make(chan int, 8)
	for range cap(statuses) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			resp, err := cl.Do(r.downloadRequest(url, rel.SHA256))
			if err != nil {
				statuses <- -1
				return
			}
			body, err := io.ReadAll(resp.Body)
			resp.Body.Close()
			if resp.StatusCode == 200 && (err != nil || !bytes.Equal(body, data)) {
				statuses <- -2
				return
			}
			statuses <- resp.StatusCode
		}()
	}
	wg.Wait()
	close(statuses)
	ok := 0
	for s := range statuses {
		switch s {
		case 200:
			ok++
		case 429:
		default:
			t.Fatalf("status %d", s)
		}
	}
	if ok == 0 || r.fetching.Load() {
		t.Fatalf("%d downloads", ok)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.requests != cap(statuses) {
		t.Fatalf("%d requests counted", h.requests)
	}
}

// The listener refuses another home device before TLS, release paths too.
func TestReleaseOnlyFromThePixel(t *testing.T) {
	r := newRig(t)
	store := apprelease.NewGateway(t.TempDir())
	r.Releases(store)
	rel, _ := gatewayAPK(t, store, 16, "0.12.0", 64)
	r.pair()
	h := &handler{slot: r.Slot, lan: netip.MustParsePrefix("192.168.10.0/24"), pixel: netip.MustParseAddr("192.168.10.5")}
	for _, path := range []string{c.ReleasePath, c.ReleaseAPKPath} {
		for _, from := range []string{"192.168.10.9:4000", "10.1.1.1:4000"} {
			body := wire(c.Download{Binding: r.claim.Binding, SHA256: rel.SHA256})
			req := httptest.NewRequest("POST", path, bytes.NewReader(body))
			req.RemoteAddr = from
			req.TLS = &tls.ConnectionState{Version: tls.VersionTLS13}
			req.Header.Set("Authorization", "Bearer "+string(r.claim.Credential))
			req.Header.Set("Content-Type", "application/json")
			w := httptest.NewRecorder()
			h.ServeHTTP(w, req)
			if w.Code != 401 || w.Body.Len() != 0 {
				t.Fatalf("%s from %s: %d", path, from, w.Code)
			}
		}
	}
	if h.requests != 0 {
		t.Fatal("another device used the Pixel's budget")
	}
}
