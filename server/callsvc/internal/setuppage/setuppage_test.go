package setuppage

import (
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

const (
	androidUA = "Mozilla/5.0 (Linux; Android 16; Pixel 9 Pro XL) AppleWebKit/537.36 Chrome/140.0 Mobile Safari/537.36"
	iPhoneUA  = "Mozilla/5.0 (iPhone; CPU iPhone OS 26_1 like Mac OS X) AppleWebKit/605.1.15 Version/26.1 Mobile/15E148 Safari/604.1"
	desktopUA = "Mozilla/5.0 (X11; Linux x86_64) Firefox/146.0"
	testPin   = "q3VxTz8LKa2Mabcdefghijklmnopqrstuvwxyz0123456"
)

func published(t *testing.T) (*apprelease.Store, []byte) {
	t.Helper()
	data := append([]byte("PK\x03\x04"), []byte(strings.Repeat("link", 1000))...)
	apk := filepath.Join(t.TempDir(), "app-release.apk")
	if err := os.WriteFile(apk, data, 0o644); err != nil {
		t.Fatal(err)
	}
	s := apprelease.New(t.TempDir())
	when := time.Date(2026, 12, 17, 17, 22, 0, 0, time.UTC)
	if _, err := s.Publish(apprelease.PublishRequest{APKPath: apk, VersionCode: 1455, VersionName: "1.5.0", Now: when}); err != nil {
		t.Fatal(err)
	}
	return s, data
}

func handler(t *testing.T, releases *apprelease.Store, st Status) *Handler {
	t.Helper()
	h, err := New(Config{
		Releases:        releases,
		Status:          func() Status { return st },
		SPKIPin:         testPin,
		ServerAddresses: []string{"https://10.42.0.66:8443", "https://100.88.44.22:8443", "https://link.example.ts.net:8443"},
		Hosts:           []string{"10.42.0.66", "demo-pbx", "localhost"},
		NotHome:         []netip.Addr{netip.MustParseAddr("10.42.1.23")},
		Version:         "pin-69b1f0d87a",
	})
	if err != nil {
		t.Fatal(err)
	}
	return h
}

var ready = Status{CallsReady: true, TextsReady: true, Pairing: contract.PairingJoin}

func get(h http.Handler, remote, host, path, ua string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodGet, "http://"+host+path, nil)
	r.RemoteAddr = remote
	r.Host = host
	if ua != "" {
		r.Header.Set("User-Agent", ua)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func mustContain(t *testing.T, body string, want ...string) {
	t.Helper()
	for _, s := range want {
		if !strings.Contains(body, s) {
			t.Errorf("page lacks %q", s)
		}
	}
}

func mustLack(t *testing.T, body string, unwanted ...string) {
	t.Helper()
	for _, s := range unwanted {
		if strings.Contains(body, s) {
			t.Errorf("page has %q", s)
		}
	}
}

func TestAndroidAtHome(t *testing.T) {
	rel, _ := published(t)
	w := get(handler(t, rel, ready), "10.42.0.140:51234", "10.42.0.66", "/", androidUA)
	if w.Code != http.StatusOK {
		t.Fatalf("status %d: %s", w.Code, w.Body)
	}
	if ct := w.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
		t.Errorf("Content-Type %q", ct)
	}
	for k, v := range map[string]string{"Cache-Control": "no-store", "X-Frame-Options": "DENY", "Referrer-Policy": "no-referrer"} {
		if got := w.Header().Get(k); got != v {
			t.Errorf("%s = %q, want %q", k, got, v)
		}
	}
	if csp := w.Header().Get("Content-Security-Policy"); !strings.Contains(csp, "default-src 'none'") || strings.Contains(csp, "script-src") {
		t.Errorf("CSP %q", csp)
	}
	body := w.Body.String()
	mustContain(t, body,
		"Calls and texts ready", "· home",
		"Link for Android", "1.5.0 · 4 KB", "17 Dec", `href="/download/link.apk"`,
		"Enter your PIN in Link", "<span>q3Vx</span><span>Tz8L</span><span>Ka2M</span>",
		// Open Link comes back here (Android steps) when Link isn't installed or is too old.
		`href="intent://open#Intent;scheme=link;package=nl.digitalpals.link;S.browser_fallback_url=http%3A%2F%2F10.42.0.66%2F%3Fphone%3Dandroid;end"`,
		"100.88.44.22", "link.example.ts.net", tailscalePlay,
		`<a href="?phone=android" aria-current="page">Android</a>`, `<a href="?phone=iphone">iPhone</a>`,
		`fill="#34DA4F"`, `<link rel="icon" href="data:image/svg&#43;xml;base64,`,
		"Link server pin-69b1f0d87a")
	mustLack(t, body, "Link for iPhone", tailscaleAppStore, "Allow Local Network", "<script", "ZgotmplZ")
}

func TestIPhoneAtHome(t *testing.T) {
	rel, _ := published(t)
	body := get(handler(t, rel, ready), "10.42.0.141:443", "10.42.0.66", "/", iPhoneUA).Body.String()
	mustContain(t, body, "Link for iPhone", testFlightAppStore, `href="itms-beta://"`,
		"Allow Local Network", tailscaleAppStore, `href="link://open"`,
		`<a href="?phone=iphone" aria-current="page">iPhone</a>`)
	mustLack(t, body, "Link for Android", "/download/link.apk", tailscalePlay, "intent://", "ZgotmplZ")
}

func TestPhoneChoiceOverridesUserAgent(t *testing.T) {
	rel, _ := published(t)
	body := get(handler(t, rel, ready), "10.42.0.141:443", "10.42.0.66", "/?phone=android", iPhoneUA).Body.String()
	mustContain(t, body, "Link for Android")
	mustLack(t, body, "Link for iPhone")
}

func TestComputerSeesBothPhones(t *testing.T) {
	rel, _ := published(t)
	body := get(handler(t, rel, ready), "10.42.0.20:443", "10.42.0.66", "/", desktopUA).Body.String()
	mustContain(t, body, "Link for Android", "Link for iPhone", "Get Tailscale for Android", "Get Tailscale for iPhone")
	mustLack(t, body, `aria-current="page"`)
}

func TestOverTailscaleSkipsPairing(t *testing.T) {
	rel, _ := published(t)
	h := handler(t, rel, ready)
	for _, tc := range []struct{ remote, host string }{
		{"100.101.102.103:5000", "100.88.44.22"},
		{"100.101.102.103:5000", "link.example.ts.net"},
		{"100.101.102.103:5000", "link"},             // MagicDNS short name
		{"[fd7a:115c:a1e0::1]:5000", "100.88.44.22"}, // Tailscale IPv6
	} {
		w := get(h, tc.remote, tc.host, "/", androidUA)
		if w.Code != http.StatusOK {
			t.Fatalf("%v: status %d", tc, w.Code)
		}
		body := w.Body.String()
		mustContain(t, body, "· Tailscale", "Pair at home", "http://10.42.0.66", "Tailscale is working", "Download Link",
			// The fallback returns to the address this page was opened by.
			"S.browser_fallback_url=http%3A%2F%2F"+url.QueryEscape(tc.host))
		mustLack(t, body, "Enter your PIN", "q3Vx", tailscalePlay)
	}
}

// A router can rewrite either local or VPN traffic to its own address.
// Keep pairing off without claiming to know which path the phone used.
func TestSubnetRouterCannotProveTailscale(t *testing.T) {
	rel, _ := published(t)
	h := handler(t, rel, ready)
	w := get(h, "10.42.1.23:5000", "10.42.0.66", "/", androidUA)
	if w.Code != http.StatusOK {
		t.Fatalf("status %d", w.Code)
	}
	body := w.Body.String()
	mustContain(t, body, "Pair at home", "http://10.42.0.66", "Download Link", "Tailscale settings",
		"S.browser_fallback_url=http%3A%2F%2F10.42.0.66", "can’t tell whether")
	mustLack(t, body, "· home", "· Tailscale", "Tailscale is working", "Enter your PIN", "q3Vx", tailscalePlay)
}

func TestPairingModes(t *testing.T) {
	rel, _ := published(t)
	for mode, want := range map[contract.PairingMode]string{
		contract.PairingJoin:   "Enter your PIN in Link",
		contract.PairingSetup:  "Choose a PIN in Link",
		contract.PairingLocked: "Set a PIN first",
	} {
		st := ready
		st.Pairing = mode
		mustContain(t, get(handler(t, rel, st), "10.42.0.140:1", "10.42.0.66", "/", androidUA).Body.String(), want)
	}
}

func TestLineStatus(t *testing.T) {
	rel, _ := published(t)
	for st, want := range map[Status]string{
		{CallsReady: true}: "Calls ready, texts unavailable",
		{TextsReady: true}: "Texts ready, calls unavailable",
		{}:                 "The line needs attention",
	} {
		body := get(handler(t, rel, st), "10.42.0.140:1", "10.42.0.66", "/", androidUA).Body.String()
		mustContain(t, body, want, `class="dot warn"`)
	}
}

func TestNoRelease(t *testing.T) {
	for name, rel := range map[string]*apprelease.Store{"none published": apprelease.New(t.TempDir()), "no store": nil} {
		h := handler(t, rel, ready)
		body := get(h, "10.42.0.140:1", "10.42.0.66", "/", androidUA).Body.String()
		mustContain(t, body, "No Android release is published yet")
		mustLack(t, body, `href="/download/link.apk"`)
		if w := get(h, "10.42.0.140:1", "10.42.0.66", PathAPK, androidUA); w.Code != http.StatusNotFound {
			t.Errorf("%s: apk status %d", name, w.Code)
		}
	}
}

func TestNoTailscaleAddress(t *testing.T) {
	h, err := New(Config{Status: func() Status { return ready }, ServerAddresses: []string{"https://10.42.0.66:8443"}})
	if err != nil {
		t.Fatal(err)
	}
	body := get(h, "10.42.0.140:1", "10.42.0.66", "/", androidUA).Body.String()
	mustContain(t, body, "Link has no Tailscale address set up yet", "Phone pairing is off")
	mustLack(t, body, tailscalePlay, "server key is", "Enter your PIN", "Tailscale is working")
	mustContain(t, body, `class="num muted">3`)
}

func TestAPKDownload(t *testing.T) {
	rel, data := published(t)
	h := handler(t, rel, ready)
	for _, remote := range []string{"10.42.0.140:1", "100.101.102.103:1"} {
		w := get(h, remote, "10.42.0.66", PathAPK, androidUA)
		if w.Code != http.StatusOK {
			t.Fatalf("%s: status %d", remote, w.Code)
		}
		if w.Body.String() != string(data) {
			t.Fatalf("%s: body differs", remote)
		}
		for k, v := range map[string]string{
			"Content-Type":           contract.AndroidAPKContentType,
			"Content-Disposition":    `attachment; filename="Link-1.5.0.apk"`,
			"X-Content-Type-Options": "nosniff",
		} {
			if got := w.Header().Get(k); got != v {
				t.Errorf("%s = %q, want %q", k, got, v)
			}
		}
	}
	// Resumed downloads work.
	r := httptest.NewRequest(http.MethodGet, PathAPK, nil)
	r.RemoteAddr, r.Host = "10.42.0.140:1", "10.42.0.66"
	r.Header.Set("Range", "bytes=0-3")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusPartialContent || w.Body.String() != "PK\x03\x04" {
		t.Fatalf("range: %d %q", w.Code, w.Body)
	}
}

func TestRefusals(t *testing.T) {
	rel, _ := published(t)
	h := handler(t, rel, ready)
	for _, tc := range []struct {
		name, remote, host, path string
		want                     int
	}{
		{"outside network", "192.168.1.5:1", "10.42.0.66", "/", http.StatusForbidden},
		{"public address", "8.8.8.8:1", "10.42.0.66", PathAPK, http.StatusForbidden},
		{"rebound name", "10.42.0.140:1", "evil.example", "/", http.StatusMisdirectedRequest},
		{"no host", "10.42.0.140:1", "", "/", http.StatusMisdirectedRequest},
		{"unknown path", "10.42.0.140:1", "10.42.0.66", "/v1/health", http.StatusNotFound},
		{"gateway apk", "10.42.0.140:1", "10.42.0.66", "/download/gateway.apk", http.StatusNotFound},
	} {
		if w := get(h, tc.remote, tc.host, tc.path, androidUA); w.Code != tc.want {
			t.Errorf("%s: status %d, want %d", tc.name, w.Code, tc.want)
		}
	}
	for _, host := range []string{"demo-pbx", "DEMO-PBX:80", "localhost", "[::1]:80", "10.42.0.66:80"} {
		if w := get(h, "127.0.0.1:1", host, "/", ""); w.Code != http.StatusOK {
			t.Errorf("host %q: status %d", host, w.Code)
		}
	}
	r := httptest.NewRequest(http.MethodPost, "/", strings.NewReader("pin=123456"))
	r.RemoteAddr, r.Host = "10.42.0.140:1", "10.42.0.66"
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusMethodNotAllowed || w.Header().Get("Allow") != "GET, HEAD" {
		t.Fatalf("POST: %d, Allow %q", w.Code, w.Header().Get("Allow"))
	}
}

func TestHead(t *testing.T) {
	rel, _ := published(t)
	r := httptest.NewRequest(http.MethodHead, "/", nil)
	r.RemoteAddr, r.Host = "10.42.0.140:1", "10.42.0.66"
	w := httptest.NewRecorder()
	handler(t, rel, ready).ServeHTTP(w, r)
	if w.Code != http.StatusOK || w.Body.Len() != 0 {
		t.Fatalf("HEAD: %d with %d bytes", w.Code, w.Body.Len())
	}
}

func TestKeyPrefix(t *testing.T) {
	for in, want := range map[string]string{
		testPin:  "q3Vx Tz8L Ka2M",
		"abcdef": "abcd ef",
		"":       "",
	} {
		if got := keyPrefix(in); got != want {
			t.Errorf("keyPrefix(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestAPKFileName(t *testing.T) {
	for in, want := range map[string]string{"1.5.0": "Link-1.5.0.apk", `1.5"; x=y`: "Link-1.5xy.apk", "": "Link.apk", "é": "Link.apk"} {
		if got := apkFileName(in); got != want {
			t.Errorf("apkFileName(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestSizeText(t *testing.T) {
	for in, want := range map[int64]string{1: "1 KB", 4004: "4 KB", 48293653: "46 MB"} {
		if got := sizeText(in); got != want {
			t.Errorf("sizeText(%d) = %q, want %q", in, got, want)
		}
	}
}

func TestConfiguredNetwork(t *testing.T) {
	cfg := Config{HomeLAN: netip.MustParsePrefix("172.22.1.0/24"), NotHome: []netip.Addr{netip.MustParseAddr("172.22.1.254")},
		Status: func() Status { return ready }, SPKIPin: testPin, ServerAddresses: []string{"https://172.22.1.7:8443"}}
	h, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	for _, peer := range []string{"10.42.0.55", "172.22.2.8", "8.8.8.8"} {
		if w := get(h, peer+":5020", "172.22.1.7", "/", desktopUA); w.Code != http.StatusForbidden {
			t.Errorf("%s: status %d", peer, w.Code)
		}
	}
	for _, peer := range []string{"172.22.1.254", "100.64.1.2", "127.0.0.1"} {
		body := get(h, peer+":5020", "172.22.1.7", "/", desktopUA).Body.String()
		mustContain(t, body, "Pair at home")
		mustLack(t, body, "Enter your PIN", "q3Vx")
		if peer != "100.64.1.2" {
			mustLack(t, body, "Tailscale is working")
		}
	}
	mustContain(t, get(h, "172.22.1.22:5020", "172.22.1.7", "/", desktopUA).Body.String(), "Enter your PIN", "172.22.1.7", "Compare the server key")
	cfg.NotHome = nil
	h, err = New(cfg)
	if err != nil || h.atHome(netip.MustParseAddr("172.22.1.22")) {
		t.Fatalf("missing exclusion list: %v", err)
	}
}
