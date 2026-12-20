package gateway

import (
	"crypto/tls"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

type handler struct {
	slot          *Slot
	lan           netip.Prefix
	pixel         netip.Addr // The Pixel's reserved address: the only one served.
	mu            sync.Mutex
	window        time.Duration
	requests      int
	smsRequests   int
	mediaRequests int
	logUploads    int
}

// maxLogUploads is the Pixel's budget for c.LogsPath a minute, apart from
// the others: an upload is up to 16 KiB.
const maxLogUploads = 4

// SMS, logs and readiness retries must leave the polling budget intact.
func (h *handler) allow(path string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if now := h.slot.elapsed(); now-h.window >= time.Minute {
		h.window = now
		h.requests, h.smsRequests, h.logUploads, h.mediaRequests = 0, 0, 0, 0
	}
	switch {
	case path == c.MediaPath:
		h.mediaRequests++
		return h.mediaRequests <= 60
	case path == c.LogsPath:
		h.logUploads++
		return h.logUploads <= maxLogUploads
	case smsPath(path):
		h.smsRequests++
		return h.smsRequests <= 120
	default:
		h.requests++
		return h.requests <= 60
	}
}

func (h *handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", "0")
	addr, err := netip.ParseAddrPort(r.RemoteAddr)
	if err != nil || !h.lan.Contains(addr.Addr()) || addr.Addr().Unmap() != h.pixel || r.TLS == nil || r.TLS.Version < tls.VersionTLS12 {
		// Another home device never consumes the invitation, learns about the
		// pairing or uses up the Pixel's request budget.
		w.WriteHeader(401)
		return
	}
	path := r.RequestURI
	sms := smsPath(path)
	allowed := h.allow(path)
	badRequest := 400
	if !allowed {
		badRequest = 429
	}
	if r.Method != "POST" || (path != c.ClaimPath && path != c.PollPath && path != c.ReportPath && path != c.VoicePath && path != c.MediaPath && !sms && !releasePath(path) && path != c.LogsPath) {
		w.WriteHeader(badRequest)
		return
	}
	auth := r.Header.Values("Authorization")
	if len(auth) != 1 || !strings.HasPrefix(auth[0], "Bearer ") {
		w.WriteHeader(badRequest)
		return
	}
	token := c.Token(strings.TrimPrefix(auth[0], "Bearer "))
	if !token.Valid() {
		w.WriteHeader(badRequest)
		return
	}
	if !allowed {
		// Do not read a throttled request. Invalidate previous authenticated evidence.
		h.slot.exchange(path, token, nil, false)
		w.WriteHeader(429)
		return
	}
	limit := c.MaxBytes
	if path == c.SMSIncomingPath {
		limit = c.MaxSMSBytes
	} else if path == c.LogsPath {
		limit = c.MaxLogsBytes
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, int64(limit+1)))
	valid := err == nil && len(body) <= limit && len(r.Header.Values("Content-Type")) == 1 &&
		r.Header.Get("Content-Type") == "application/json" && r.Header.Get("Content-Encoding") == "" &&
		len(r.Trailer) == 0
	if path == c.ReleaseAPKPath {
		h.slot.serveRelease(w, token, body, valid) // Streams the APK: its own headers and pace.
		return
	}
	var reads map[string]bool
	if path == c.PollPath {
		// The optional challenge fields this Gateway decodes. A malformed
		// header lists nothing and never fails the poll.
		reads = c.Reads(r.Header.Values(c.ReadsHeader))
	}
	status, out := h.slot.exchangeReads(path, token, body, valid, reads)
	if path == c.PollPath && status == 200 {
		// The challenge's report may carry the Pixel's clock, call timing
		// diagnostics, a command's outcome and a call it couldn't forward.
		accepts := c.AcceptsAll
		if reads[c.MediaFeature] {
			accepts += "," + c.MediaFeature
		}
		w.Header().Set(c.AcceptsHeader, accepts)
	}
	if len(out) > 0 {
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Content-Length", strconv.Itoa(len(out)))
	}
	w.WriteHeader(status)
	if len(out) > 0 {
		_, _ = w.Write(out)
	}
}

func prepare(directory, address, subnet string, pixel netip.Addr) (*listenerState, error) {
	return prepareWithListen(directory, address, subnet, pixel, net.Listen)
}

func prepareWithListen(directory, address, subnet string, pixel netip.Addr, listen func(network, address string) (net.Listener, error)) (*listenerState, error) {
	if listen == nil {
		listen = net.Listen
	}
	endpoint, err := netip.ParseAddrPort(address)
	if err != nil || endpoint.String() != address || !endpoint.Addr().Is4() || !endpoint.Addr().IsPrivate() || endpoint.Port() == 0 {
		return nil, unavailable("invalid gateway listener address")
	}
	lan, err := client.ParseHomeLAN(subnet)
	if err != nil || !client.LANHost(lan, endpoint.Addr()) {
		return nil, unavailable("invalid gateway home LAN prefix")
	}
	if !client.LANHost(lan, pixel) || pixel == endpoint.Addr() {
		return nil, unavailable("invalid Pixel address for gateway listener")
	}
	if reason := checkPrivate(directory, true); reason != "" {
		return nil, unavailable("gateway secrets directory " + reason)
	}
	dir, err := os.Open(directory)
	if err != nil {
		return nil, unavailable("cannot open gateway secrets directory")
	}
	ok := false
	defer func() {
		if !ok {
			dir.Close()
		}
	}()
	key := filepath.Join(directory, "link.key")
	if reason := checkPrivate(key, false); reason != "" {
		return nil, unavailable("link.key " + reason)
	}
	cert, err := tls.LoadX509KeyPair(filepath.Join(directory, "link.crt"), key)
	if err != nil {
		return nil, unavailable("cannot load link.crt and link.key")
	}

	s, err := open(dir, endpoint.Addr().String(), int(endpoint.Port()), cert, nil)
	if err != nil {
		return nil, err
	}
	listener, err := listen("tcp4", address)
	if err != nil {
		return nil, unavailable("cannot bind gateway listener")
	}
	listener = onlyFrom{listener, pixel}
	server := &http.Server{
		Handler: &handler{slot: s, lan: lan, pixel: pixel}, ReadTimeout: 5 * time.Second, WriteTimeout: 5 * time.Second,
		MaxHeaderBytes: 4096, ErrorLog: log.New(io.Discard, "", 0),
		TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{cert}},
	}
	server.SetKeepAlivesEnabled(false)
	ok = true
	return &listenerState{s, dir, server, listener}, nil
}

// onlyFrom closes a connection from any address but the Pixel's before its
// TLS handshake, so other home devices can't load the listener.
type onlyFrom struct {
	net.Listener
	pixel netip.Addr
}

func (l onlyFrom) Accept() (net.Conn, error) {
	for {
		conn, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		if a, ok := conn.RemoteAddr().(*net.TCPAddr); ok && a.AddrPort().Addr().Unmap() == l.pixel {
			return conn, nil
		}
		conn.Close()
	}
}

type listenerState struct {
	*Slot
	dir      *os.File
	server   *http.Server
	listener net.Listener
}

func (l *listenerState) close() {
	l.server.Close()
	l.listener.Close()
	l.dir.Close()
}

// VoiceSetup is the Asterisk side of the Pixel voice route.
type VoiceSetup struct {
	Source  RegistrationSource
	Publish func(account, password string) error
}

// Start opens the Gateway listener, paired or not, and keeps it open until
// close. With voice, the Pixel is Link's voice route; add SMS with
// SelectSMS. The owner pairs through the device API (section 4.10) and the
// SIP account is provisioned at claim. A listener failure closes both routes.
func Start(directory, address, subnet string, pixel netip.Addr, voice *VoiceSetup) (*Slot, func(), error) {
	return StartWithListener(directory, address, subnet, pixel, voice, net.Listen)
}

// StartWithListener behaves like Start, binding the TCP listener with listen
// instead of net.Listen. Used by tests on hosts that do not hold address.
func StartWithListener(directory, address, subnet string, pixel netip.Addr, voice *VoiceSetup, listen func(network, address string) (net.Listener, error)) (*Slot, func(), error) {
	l, err := prepareWithListen(directory, address, subnet, pixel, listen)
	if err != nil {
		return nil, nil, err
	}
	return start(l, voice)
}

// cleanupTicks is how often, in seconds, a failed Asterisk reload is retried.
var cleanupTicks = 15

func start(l *listenerState, voice *VoiceSetup) (*Slot, func(), error) {
	s := l.Slot
	var err error
	s.mu.Lock()
	if voice != nil {
		v := &Voice{Slot: s, source: voice.Source, publish: voice.Publish}
		err = v.attach()
		if err != nil {
			_ = v.disable()
		}
	} else {
		err = s.provision()
	}
	s.mu.Unlock()
	if err != nil {
		l.close()
		return nil, nil, err
	}
	stopWriter := s.startTimingWriter()
	stop := make(chan struct{})
	done := make(chan struct{}, 2)
	go func() {
		defer func() { done <- struct{}{} }()
		_ = l.server.ServeTLS(l.listener, "", "")
		s.mu.Lock()
		s.failed = true
		if s.voice != nil {
			_ = s.voice.disable()
		}
		s.mu.Unlock()
	}()
	go func() {
		defer func() { done <- struct{}{} }()
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		for tick := 1; ; tick++ {
			select {
			case <-stop:
				return
			case <-ticker.C:
				s.mu.Lock()
				s.phase() // Erase an expired invitation or claim even when no one asks.
				if tick%cleanupTicks == 0 && s.voice != nil && s.voice.stale {
					_ = s.voice.sync() // Retry a failed Asterisk reload.
				}
				if tick%watchTicks == 0 {
					s.watchStep() // Notices a report that expired with no one asking.
				}
				finished := s.remoteTick() // A command whose time ran out.
				s.mu.Unlock()
				if finished {
					s.flush()
				}
			}
		}
	}()
	return s, func() {
		close(stop)
		l.server.Close()
		<-done
		<-done
		stopWriter()
		l.close()
	}, nil
}

// Voice is the Pixel voice route chosen at startup, or nil.
func (s *Slot) Voice() *Voice {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.voice
}
