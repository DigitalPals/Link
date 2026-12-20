// Package setuppage serves Link's setup page: a read-only web page on plain
// HTTP (port 80) that helps the owner set up a new phone. It offers the
// published Link app for Android, points an iPhone at TestFlight, explains
// pairing with the home PIN and shows the server key and Tailscale addresses.
//
// It answers only the networks the device API answers (the home LAN, Tailscale
// and loopback) and only for Host names Link knows, so a web page elsewhere
// can't read it through DNS rebinding. It has no forms and no secrets: pairing
// itself stays in the apps (/v1/pairing). The Link Gateway's APK is never
// offered here.
package setuppage

import (
	"bytes"
	"embed"
	"encoding/base64"
	"errors"
	"fmt"
	"html/template"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

// Paths the setup page serves.
const (
	PathPage = "/"
	PathAPK  = "/download/link.apk"
)

// Store links. The iPhone app comes from TestFlight's internal "Link" group,
// which has no public link: the owner signs in to TestFlight with the Apple ID
// in the team and finds Link there.
const (
	testFlightAppStore = "https://apps.apple.com/app/testflight/id899247664"
	testFlightOpen     = "itms-beta://"
	// openLink opens an installed Link app (Android since 1.6.0; the iPhone
	// app opens for any link:// address and enrolls only from link://enroll).
	openLink          = "link://open"
	androidPackage    = "nl.digitalpals.link"
	tailscaleAppStore = "https://apps.apple.com/app/tailscale/id1470499037"
	tailscalePlay     = "https://play.google.com/store/apps/details?id=com.tailscale.ipn"
)

// Status is what the page tells about the line and pairing right now.
type Status struct {
	CallsReady bool
	TextsReady bool
	Pairing    contract.PairingMode
}

// Config is the page's view of the server.
type Config struct {
	HomeLAN netip.Prefix
	// Releases is the Link app's Android release store; nil offers none.
	Releases *apprelease.Store
	// Status reads the line and pairing state for each page.
	Status func() Status
	// SPKIPin is the device API key's pin (base64url SHA-256 of its SPKI).
	SPKIPin string
	// ServerAddresses are the device API's addresses (https://host:port), as
	// the phones get them. The page shows the Tailscale ones.
	ServerAddresses []string
	// Hosts are the names and addresses the page answers to besides IP
	// literals, such as link-asterisk and the Tailscale name.
	Hosts []string
	// NotHome lists routers and infrastructure addresses excluded from phone
	// pairing. An empty list turns pairing off, as on the device API.
	NotHome []netip.Addr
	// Version is the call service's version, shown in the footer.
	Version string
}

// Handler serves the setup page.
type Handler struct {
	cfg       Config
	allowed   []netip.Prefix
	hosts     map[string]bool
	tailscale []tailscaleAddress
	home      string
}

// New returns the setup page handler.
func New(cfg Config) (*Handler, error) {
	if cfg.Status == nil {
		return nil, errors.New("setuppage: Status is required")
	}
	if !cfg.HomeLAN.IsValid() {
		cfg.HomeLAN = netip.MustParsePrefix(contract.HomeLAN)
	}
	h := &Handler{cfg: cfg, hosts: map[string]bool{}}
	for _, s := range contract.ClientNetworks(cfg.HomeLAN) {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			return nil, fmt.Errorf("setuppage: %w", err)
		}
		h.allowed = append(h.allowed, p)
	}
	for _, name := range cfg.Hosts {
		h.addHost(name)
	}
	for _, a := range cfg.ServerAddresses {
		host := addressHost(a)
		if host == "" {
			continue
		}
		h.addHost(host)
		if isTailscaleHost(host) {
			label := "Name"
			if _, err := netip.ParseAddr(host); err == nil {
				label = "Address"
			}
			h.tailscale = append(h.tailscale, tailscaleAddress{Label: label, Host: host})
		} else if h.home == "" {
			h.home = host
		}
	}
	return h, nil
}

// addHost lets the page answer to name and, for a MagicDNS name such as
// link.tailnet.ts.net, to its short form (link).
func (h *Handler) addHost(name string) {
	name = strings.ToLower(strings.TrimSuffix(strings.TrimSpace(name), "."))
	if name == "" {
		return
	}
	h.hosts[name] = true
	if strings.HasSuffix(name, ".ts.net") {
		if short, _, ok := strings.Cut(name, "."); ok {
			h.hosts[short] = true
		}
	}
}

// addressHost is the host of an https://host:port address, or "".
func addressHost(address string) string {
	rest, ok := strings.CutPrefix(address, "https://")
	if !ok {
		return ""
	}
	host, _, err := net.SplitHostPort(rest)
	if err != nil {
		return strings.Trim(rest, "[]")
	}
	return host
}

// isTailscaleHost reports a Tailscale address (100.64.0.0/10) or MagicDNS name.
func isTailscaleHost(host string) bool {
	if addr, err := netip.ParseAddr(host); err == nil {
		return netip.MustParsePrefix("100.64.0.0/10").Contains(addr.Unmap()) ||
			netip.MustParsePrefix("fd7a:115c:a1e0::/48").Contains(addr)
	}
	return strings.HasSuffix(strings.ToLower(host), ".ts.net")
}

func (h *Handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	hdr := w.Header()
	hdr.Set("X-Content-Type-Options", "nosniff")
	hdr.Set("X-Frame-Options", "DENY")
	hdr.Set("Referrer-Policy", "no-referrer")

	source, ok := h.source(r.RemoteAddr)
	if !ok {
		http.Error(w, "Link's setup page answers only the home network and Tailscale.", http.StatusForbidden)
		return
	}
	if !h.knownHost(r.Host) {
		http.Error(w, "Open this page by Link's address.", http.StatusMisdirectedRequest)
		return
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		hdr.Set("Allow", "GET, HEAD")
		http.Error(w, "Method not allowed.", http.StatusMethodNotAllowed)
		return
	}
	switch r.URL.Path {
	case PathPage:
		h.servePage(w, r, source)
	case PathAPK:
		h.serveAPK(w, r)
	default:
		http.NotFound(w, r)
	}
}

// source is the request's source address when it is on an allowed network.
func (h *Handler) source(remoteAddr string) (netip.Addr, bool) {
	host, _, err := net.SplitHostPort(remoteAddr)
	if err != nil {
		host = remoteAddr
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}, false
	}
	addr = addr.Unmap()
	for _, p := range h.allowed {
		if p.Contains(addr) {
			return addr, true
		}
	}
	return addr, false
}

// knownHost reports whether the Host header names Link: an IP literal or one
// of its names. Anything else may be a rebound name on someone else's page.
func (h *Handler) knownHost(hostport string) bool {
	host := hostport
	if hh, _, err := net.SplitHostPort(hostport); err == nil {
		host = hh
	}
	host = strings.Trim(host, "[]")
	if host == "" {
		return false
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return true
	}
	return h.hosts[strings.ToLower(strings.TrimSuffix(host, "."))]
}

// atHome reports a source on the home LAN that isn't a Tailscale subnet router.
func (h *Handler) atHome(source netip.Addr) bool {
	return len(h.cfg.NotHome) > 0 && contract.LANHost(h.cfg.HomeLAN, source) && !slices.Contains(h.cfg.NotHome, source)
}

func (h *Handler) serveAPK(w http.ResponseWriter, r *http.Request) {
	if h.cfg.Releases == nil {
		http.Error(w, "No Android release is published.", http.StatusNotFound)
		return
	}
	f, rel, err := h.cfg.Releases.Open()
	if errors.Is(err, apprelease.ErrNotPublished) {
		http.Error(w, "No Android release is published.", http.StatusNotFound)
		return
	}
	if err != nil {
		slog.Error("setup page: android apk unreadable", "error", err)
		http.Error(w, "The Android release can't be read.", http.StatusInternalServerError)
		return
	}
	defer f.Close()
	hdr := w.Header()
	hdr.Set("Content-Type", contract.AndroidAPKContentType)
	hdr.Set("Content-Disposition", `attachment; filename="`+apkFileName(rel.VersionName)+`"`)
	hdr.Set("ETag", `"`+rel.SHA256+`"`)
	hdr.Set("Cache-Control", "no-cache")
	http.ServeContent(w, r, "", rel.PublishedAt, f)
}

// apkFileName is the download's name, such as Link-1.5.0.apk, with only safe
// characters from the version.
func apkFileName(version string) string {
	var b strings.Builder
	for _, c := range version {
		if c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '.' || c == '-' {
			b.WriteRune(c)
		}
	}
	if b.Len() == 0 {
		return "Link.apk"
	}
	return "Link-" + b.String() + ".apk"
}

// Phone kinds the page writes its steps for.
const (
	phoneAndroid = "android"
	phoneIPhone  = "iphone"
	phoneBoth    = ""
)

// phoneOf picks the steps to show: ?phone= first, then the User-Agent; a
// computer gets both.
func phoneOf(r *http.Request) string {
	switch r.URL.Query().Get("phone") {
	case phoneAndroid:
		return phoneAndroid
	case phoneIPhone:
		return phoneIPhone
	}
	ua := r.UserAgent()
	switch {
	case strings.Contains(ua, "iPhone"), strings.Contains(ua, "iPad"), strings.Contains(ua, "iPod"):
		return phoneIPhone
	case strings.Contains(ua, "Android"):
		return phoneAndroid
	}
	return phoneBoth
}

// keyPrefix is the server key as the apps show it for comparing: the pin's
// first 12 characters in groups of four.
func keyPrefix(pin string) string {
	if len(pin) > 12 {
		pin = pin[:12]
	}
	var groups []string
	for len(pin) > 4 {
		groups, pin = append(groups, pin[:4]), pin[4:]
	}
	if pin != "" {
		groups = append(groups, pin)
	}
	return strings.Join(groups, " ")
}

// tailscaleAddress is one Tailscale address or name the page lists.
type tailscaleAddress struct {
	Label string // "Address" or "Name"
	Host  string
}

type pageData struct {
	Phone        string // phoneAndroid, phoneIPhone or both ("")
	AtHome       bool
	PairingOff   bool
	ViaTailscale bool
	Ready        bool
	StatusText   string
	Android      *contract.AndroidAppRelease
	APKPath      string
	APKSizeMB    string
	Pairing      string
	KeyGroups    []string
	OpenLink     template.URL
	Logo         template.HTML
	Favicon      template.URL
	Home         string
	Tailscale    []tailscaleAddress
	Version      string

	TestFlightAppStore, TestFlightOpen template.URL
	TailscaleAppStore, TailscalePlay   string
}

func (d pageData) ShowAndroid() bool { return d.Phone != phoneIPhone }
func (d pageData) ShowIPhone() bool  { return d.Phone != phoneAndroid }

func (h *Handler) servePage(w http.ResponseWriter, r *http.Request, source netip.Addr) {
	st := h.cfg.Status()
	d := pageData{
		Phone:              phoneOf(r),
		AtHome:             h.atHome(source),
		PairingOff:         len(h.cfg.NotHome) == 0,
		ViaTailscale:       isTailscaleHost(source.String()),
		Ready:              st.CallsReady && st.TextsReady,
		Pairing:            string(st.Pairing),
		KeyGroups:          strings.Fields(keyPrefix(h.cfg.SPKIPin)),
		OpenLink:           openURL(phoneOf(r), r.Host),
		Logo:               logoHTML,
		Favicon:            faviconURL,
		Home:               h.home,
		Tailscale:          h.tailscale,
		Version:            h.cfg.Version,
		APKPath:            PathAPK,
		TestFlightAppStore: testFlightAppStore,
		TestFlightOpen:     template.URL(testFlightOpen), // A fixed app scheme html/template would otherwise drop.
		TailscaleAppStore:  tailscaleAppStore,
		TailscalePlay:      tailscalePlay,
	}
	switch {
	case d.Ready:
		d.StatusText = "Calls and texts ready"
	case st.CallsReady:
		d.StatusText = "Calls ready, texts unavailable"
	case st.TextsReady:
		d.StatusText = "Texts ready, calls unavailable"
	default:
		d.StatusText = "The line needs attention: open Link on a paired phone"
	}
	if h.cfg.Releases != nil {
		rel, err := h.cfg.Releases.Current()
		switch {
		case err == nil:
			d.Android = &rel
			d.APKSizeMB = sizeText(rel.SizeBytes)
		case !errors.Is(err, apprelease.ErrNotPublished):
			slog.Error("setup page: android release unreadable", "error", err)
		}
	}
	var buf bytes.Buffer
	if err := page.Execute(&buf, d); err != nil {
		slog.Error("setup page: render", "error", err)
		http.Error(w, "The setup page can't be shown.", http.StatusInternalServerError)
		return
	}
	hdr := w.Header()
	hdr.Set("Content-Type", "text/html; charset=utf-8")
	hdr.Set("Cache-Control", "no-store")
	hdr.Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(buf.Bytes())
}

// sizeText is a download's size for people: 46 MB, or 4 KB below a megabyte.
func sizeText(n int64) string {
	if n < 1<<20 {
		return fmt.Sprintf("%.0f KB", max(1, float64(n)/(1<<10)))
	}
	return fmt.Sprintf("%.0f MB", float64(n)/(1<<20))
}

// openURL is the Open Link button's address. On Android it is an intent
// link for Link's package, so Chrome comes back to this page (Android
// steps) instead of failing when Link isn't installed or is older than
// link://open; host is the request's Host, already one knownHost accepts.
func openURL(phone, host string) template.URL {
	if phone != phoneAndroid {
		return openLink
	}
	fallback := url.QueryEscape("http://" + host + PathPage + "?phone=android")
	return template.URL("intent://open#Intent;scheme=link;package=" + androidPackage + ";S.browser_fallback_url=" + fallback + ";end")
}

//go:embed page.html logo.svg
var files embed.FS

var (
	page       = template.Must(template.ParseFS(files, "page.html"))
	logoSVG    = must(files.ReadFile("logo.svg"))
	logoHTML   = template.HTML(logoSVG) // Link's icon (docs/design/icon/link-icon.svg).
	faviconURL = template.URL("data:image/svg+xml;base64," + base64.StdEncoding.EncodeToString(logoSVG))
)

func must(b []byte, err error) []byte {
	if err != nil {
		panic(err)
	}
	return b
}
