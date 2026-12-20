package engine

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/pem"
	"fmt"
	"io"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	gwcontract "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

// signalingAttemptProvider simulates an AttemptProvider with controllable
// IncomingReady signals, ListMessages barriers, and transient failures.
type signalingAttemptProvider struct {
	mu       sync.Mutex
	inbox    []sms.RawMessage
	listErr  error
	listHook func(call int) ([]sms.RawMessage, error, bool)
	submit   func(id, to, body string) (sms.SendResult, error)
	lookup   func(id string) (sms.AttemptState, error)
	imported []string
	listN    atomic.Int64
	sendN    atomic.Int64
	sig      chan struct{}
}

func newSignalingAttemptProvider(buf int) *signalingAttemptProvider {
	return &signalingAttemptProvider{sig: make(chan struct{}, buf)}
}

func (p *signalingAttemptProvider) Name() string       { return "fake-pixel" }
func (p *signalingAttemptProvider) Limits() sms.Limits { return sms.DefaultLimits }
func (p *signalingAttemptProvider) Health(context.Context) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.listErr
}
func (p *signalingAttemptProvider) IncomingReady() <-chan struct{} { return p.sig }
func (p *signalingAttemptProvider) signal() {
	select {
	case p.sig <- struct{}{}:
	default:
	}
}
func (p *signalingAttemptProvider) ListMessages(context.Context) ([]sms.RawMessage, error) {
	n := int(p.listN.Add(1))
	p.mu.Lock()
	hook := p.listHook
	p.mu.Unlock()
	if hook != nil {
		if rows, err, handled := hook(n); handled {
			return rows, err
		}
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.listErr != nil {
		return nil, p.listErr
	}
	cp := make([]sms.RawMessage, len(p.inbox))
	copy(cp, p.inbox)
	return cp, nil
}
func (p *signalingAttemptProvider) SendAttempt(_ context.Context, id, to, body string) (sms.SendResult, error) {
	p.sendN.Add(1)
	p.mu.Lock()
	fn := p.submit
	p.mu.Unlock()
	if fn != nil {
		return fn(id, to, body)
	}
	return sms.SendResult{ProviderID: id}, nil
}
func (p *signalingAttemptProvider) LookupAttempt(_ context.Context, id string) (sms.AttemptState, error) {
	p.mu.Lock()
	fn := p.lookup
	p.mu.Unlock()
	if fn != nil {
		return fn(id)
	}
	return sms.AttemptUncertain, nil
}
func (p *signalingAttemptProvider) Imported(ids []string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.imported = append(p.imported, ids...)
	drop := make(map[string]bool, len(ids))
	for _, id := range ids {
		drop[id] = true
	}
	kept := p.inbox[:0]
	for _, m := range p.inbox {
		if !drop[m.ProviderID] {
			kept = append(kept, m)
		}
	}
	p.inbox = kept
	return nil
}

type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func newPollerTestEnv(t *testing.T, prov sms.AttemptProvider, pollInterval time.Duration) (*Engine, *fakePushSender, *fakePushSender, *syncBuffer, func() time.Time) {
	t.Helper()
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	var clockMu sync.Mutex
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	nowFn := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	logBuf := &syncBuffer{}
	logger := slog.New(slog.NewJSONHandler(logBuf, &slog.HandlerOptions{Level: slog.LevelDebug}))
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	eng := New(Config{
		Version:         "test",
		APIBaseURL:      "https://10.42.0.40:8443",
		SPKIPin:         strings.Repeat("B", 43),
		SMSProvider:     prov,
		SMSPollInterval: pollInterval,
		Now:             nowFn,
		Logger:          logger,
	}, fs, st, newFakeARI(), []contract.PushSender{apns, fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })
	return eng, apns, fcm, logBuf, nowFn
}

func waitUntil(t *testing.T, timeout time.Duration, desc string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", desc)
}

func drainSSE(ch <-chan SSEEvent) []SSEEvent {
	var out []SSEEvent
	for {
		select {
		case ev := <-ch:
			out = append(out, ev)
		default:
			return out
		}
	}
}

func TestSMSPollerTriggersImmediatelyAndCoalescesBurst(t *testing.T) {
	// Buffer > 1 proves Engine drains queued signals itself, not just cap-1 channels.
	prov := newSignalingAttemptProvider(8)
	eng, apns, fcm, _, nowFn := newPollerTestEnv(t, prov, time.Hour)
	iosID, androidID := enrollTwoPhones(t, eng)

	iosSSE, unsubIOS := eng.SSE().Subscribe(iosID)
	defer unsubIOS()
	andSSE, unsubAnd := eng.SSE().Subscribe(androidID)
	defer unsubAnd()

	initialDone := make(chan struct{})
	paused := make(chan struct{})
	release := make(chan struct{})
	var batchSizes []int
	prov.listHook = func(call int) ([]sms.RawMessage, error, bool) {
		switch call {
		case 1:
			defer close(initialDone)
			return nil, nil, false
		case 2:
			// Snapshot inbox BEFORE blocking so the subsequent burst genuinely
			// arrives after sync #2 already read the provider, forcing the
			// single coalesced follow-up sync (#3) to import all 10 burst texts.
			prov.mu.Lock()
			snap := append([]sms.RawMessage(nil), prov.inbox...)
			batchSizes = append(batchSizes, len(snap))
			prov.mu.Unlock()
			close(paused)
			<-release
			return snap, nil, true
		default:
			prov.mu.Lock()
			snap := append([]sms.RawMessage(nil), prov.inbox...)
			batchSizes = append(batchSizes, len(snap))
			prov.mu.Unlock()
			return snap, nil, true
		}
	}

	eng.StartSMSPoller()
	select {
	case <-initialDone:
	case <-time.After(3 * time.Second):
		t.Fatal("initial poll did not run")
	}

	// First receipt wakes the poller immediately (despite 1h poll interval) and pauses inside ListMessages.
	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{
		ProviderID: "burst-0", Direction: sms.DirectionInbound, Peer: "Odido", Body: "msg-0", Timestamp: nowFn(),
	})
	prov.mu.Unlock()
	prov.signal()

	select {
	case <-paused:
	case <-time.After(3 * time.Second):
		t.Fatal("triggered sync did not start immediately")
	}

	// While sync #2 is running, a burst of 10 more receipts and signals arrives.
	prov.mu.Lock()
	for i := 1; i <= 10; i++ {
		prov.inbox = append(prov.inbox, sms.RawMessage{
			ProviderID: fmt.Sprintf("burst-%d", i),
			Direction:  sms.DirectionInbound,
			Peer:       "Odido",
			Body:       fmt.Sprintf("msg-%d", i),
			Timestamp:  nowFn().Add(time.Duration(i) * time.Second),
		})
	}
	prov.mu.Unlock()
	for range 10 {
		prov.signal()
	}

	// Release sync #2: all 10 queued signals must coalesce into at most one follow-up sync.
	close(release)
	waitUntil(t, 3*time.Second, "all 11 burst messages imported and pushed", func() bool {
		return len(eng.ListSMSMessages(contract.SMSQuery{Limit: 50}).Messages) == 11 && len(fcm.Sent()) == 11
	})
	eng.PushWait()
	// Give the poller a brief moment to settle so any unexpected extra sync would show up.
	time.Sleep(30 * time.Millisecond)

	if calls := prov.listN.Load(); calls != 3 {
		t.Fatalf("expected 3 total syncs (1 initial + 1 paused + 1 coalesced follow-up), got %d", calls)
	}
	prov.mu.Lock()
	sizes := append([]int(nil), batchSizes...)
	prov.mu.Unlock()
	if len(sizes) != 2 || sizes[0] != 1 || sizes[1] != 10 {
		t.Fatalf("expected sync #2 to read 1 text and coalesced sync #3 to read 10, got %v", sizes)
	}
	if len(apns.Sent()) != 0 {
		t.Fatalf("APNs VoIP must receive 0 SMS pushes, got %d", len(apns.Sent()))
	}
	if got := len(fcm.Sent()); got != 11 {
		t.Fatalf("want 11 FCM pushes, got %d", got)
	}
	if got := len(drainSSE(iosSSE)); got != 11 {
		t.Fatalf("want 11 iOS SSE events, got %d", got)
	}
	if got := len(drainSSE(andSSE)); got != 11 {
		t.Fatalf("want 11 Android SSE events, got %d", got)
	}
}

func TestSMSPollerMissedSignalFallsBackToPeriodicPoll(t *testing.T) {
	t.Run("no_signal", func(t *testing.T) {
		prov := newSignalingAttemptProvider(1)
		eng, _, fcm, _, nowFn := newPollerTestEnv(t, prov, 25*time.Millisecond)
		_, androidID := enrollTwoPhones(t, eng)
		andSSE, unsub := eng.SSE().Subscribe(androidID)
		defer unsub()

		eng.StartSMSPoller()
		waitUntil(t, 2*time.Second, "initial sync", func() bool { return prov.listN.Load() >= 1 })

		// Add message without signaling: periodic polling fallback must pick it up.
		prov.mu.Lock()
		prov.inbox = append(prov.inbox, sms.RawMessage{
			ProviderID: "missed-1", Direction: sms.DirectionInbound, Peer: "Odido", Body: "fallback", Timestamp: nowFn(),
		})
		prov.mu.Unlock()

		waitUntil(t, 2*time.Second, "missed signal imported and pushed by fallback poll", func() bool {
			return len(eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 && len(fcm.Sent()) == 1
		})
		eng.PushWait()
		if len(fcm.Sent()) != 1 || len(drainSSE(andSSE)) != 1 {
			t.Fatalf("want 1 FCM push and 1 SSE event, got pushes=%d", len(fcm.Sent()))
		}
	})

	t.Run("closed_signal_channel", func(t *testing.T) {
		prov := newSignalingAttemptProvider(1)
		eng, _, fcm, _, nowFn := newPollerTestEnv(t, prov, 25*time.Millisecond)
		enrollTwoPhones(t, eng)

		eng.StartSMSPoller()
		waitUntil(t, 2*time.Second, "initial sync", func() bool { return prov.listN.Load() >= 1 })
		close(prov.sig)

		// A closed channel must not spin; wait briefly and confirm bounded sync count.
		before := prov.listN.Load()
		time.Sleep(80 * time.Millisecond)
		after := prov.listN.Load()
		if after-before > 10 {
			t.Fatalf("closed signal channel spun poller: %d syncs in 80ms", after-before)
		}

		// Periodic polling still imports messages arriving after channel close.
		prov.mu.Lock()
		prov.inbox = append(prov.inbox, sms.RawMessage{
			ProviderID: "after-close", Direction: sms.DirectionInbound, Peer: "Odido", Body: "still works", Timestamp: nowFn(),
		})
		prov.mu.Unlock()
		waitUntil(t, 2*time.Second, "periodic poll after closed channel", func() bool {
			return len(eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 && len(fcm.Sent()) == 1
		})
		eng.PushWait()
		if len(fcm.Sent()) != 1 {
			t.Fatalf("want 1 FCM push, got %d", len(fcm.Sent()))
		}
	})

	t.Run("transient_failure_then_recovery", func(t *testing.T) {
		prov := newSignalingAttemptProvider(1)
		eng, _, fcm, _, nowFn := newPollerTestEnv(t, prov, 25*time.Millisecond)
		enrollTwoPhones(t, eng)

		initialDone := make(chan struct{})
		failedOnce := make(chan struct{})
		prov.listHook = func(call int) ([]sms.RawMessage, error, bool) {
			switch call {
			case 1:
				close(initialDone)
				return nil, nil, false
			case 2:
				close(failedOnce)
				return nil, &sms.ProviderError{Kind: sms.ErrKindTransient, Message: "temporary"}, true
			default:
				return nil, nil, false
			}
		}

		eng.StartSMSPoller()
		select {
		case <-initialDone:
		case <-time.After(2 * time.Second):
			t.Fatal("initial sync did not run")
		}

		prov.mu.Lock()
		prov.inbox = append(prov.inbox, sms.RawMessage{
			ProviderID: "recover-1", Direction: sms.DirectionInbound, Peer: "Odido", Body: "recovered", Timestamp: nowFn(),
		})
		prov.mu.Unlock()
		prov.signal()

		select {
		case <-failedOnce:
		case <-time.After(2 * time.Second):
			t.Fatal("triggered sync did not hit transient error")
		}

		// No second signal is sent; periodic fallback recovers once the provider is healthy again.
		waitUntil(t, 2*time.Second, "periodic poll recovery after transient error", func() bool {
			return len(eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 && len(fcm.Sent()) == 1
		})
		eng.PushWait()
		if len(fcm.Sent()) != 1 {
			t.Fatalf("want 1 FCM push after recovery, got %d", len(fcm.Sent()))
		}
	})
}

func TestSMSPollerNeverResendsUncertainOutbound(t *testing.T) {
	prov := newSignalingAttemptProvider(1)
	var stateMu sync.Mutex
	attemptState := sms.AttemptUncertain
	var reservedID string
	prov.submit = func(id, to, body string) (sms.SendResult, error) {
		stateMu.Lock()
		reservedID = id
		stateMu.Unlock()
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, ProviderID: id}
	}
	prov.lookup = func(id string) (sms.AttemptState, error) {
		stateMu.Lock()
		defer stateMu.Unlock()
		if id != reservedID {
			return sms.AttemptUncertain, nil
		}
		return attemptState, nil
	}

	eng, _, fcm, _, nowFn := newPollerTestEnv(t, prov, 25*time.Millisecond)
	iosID, _ := enrollTwoPhones(t, eng)
	out, status, apiErr := eng.SendSMS(context.Background(), iosID, string(contract.NewCallID()), contract.SendSMSRequest{
		To:   "0612345678",
		Body: "uncertain outbound",
	})
	if apiErr != nil || status != http.StatusAccepted || out.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("SendSMS = %+v status=%d err=%v", out, status, apiErr)
	}

	eng.StartSMSPoller()
	waitUntil(t, 2*time.Second, "initial poll", func() bool { return prov.listN.Load() >= 1 })

	// Burst incoming texts that trigger immediate syncs while the outbound message is uncertain.
	for i := range 5 {
		prov.mu.Lock()
		prov.inbox = append(prov.inbox, sms.RawMessage{
			ProviderID: fmt.Sprintf("in-%d", i),
			Direction:  sms.DirectionInbound,
			Peer:       "Odido",
			Body:       fmt.Sprintf("inbound-%d", i),
			Timestamp:  nowFn().Add(time.Duration(i+1) * time.Second),
		})
		prov.mu.Unlock()
		prov.signal()
	}

	// Wait for all 5 inbound messages plus several periodic fallback ticks.
	waitUntil(t, 2*time.Second, "5 inbound messages + periodic ticks", func() bool {
		return len(eng.ListSMSMessages(contract.SMSQuery{Limit: 20}).Messages) == 6 &&
			len(fcm.Sent()) == 5 && prov.listN.Load() >= 5
	})
	eng.PushWait()

	got, apiErr := eng.GetSMSMessage(out.Message.MessageID)
	if apiErr != nil || got.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("uncertain outbound changed unexpectedly: %+v err=%v", got, apiErr)
	}
	if prov.sendN.Load() != 1 {
		t.Fatalf("uncertain outbound was resent: sendN=%d", prov.sendN.Load())
	}
	if _, _, retryErr := eng.RetrySMS(context.Background(), iosID, out.Message.MessageID); retryErr == nil || retryErr.Code != contract.ErrSMSReconcileRequired {
		t.Fatalf("expected sms_reconcile_required while uncertain, got %v", retryErr)
	}
	if prov.sendN.Load() != 1 {
		t.Fatalf("RetrySMS resent uncertain outbound: sendN=%d", prov.sendN.Load())
	}
	if len(fcm.Sent()) != 5 {
		t.Fatalf("want 5 FCM pushes for inbound messages only, got %d", len(fcm.Sent()))
	}

	// Positive evidence later reconciles the uncertain send to sent without resending.
	stateMu.Lock()
	attemptState = sms.AttemptSent
	stateMu.Unlock()
	waitUntil(t, 2*time.Second, "uncertain outbound reconciled to sent", func() bool {
		m, err := eng.GetSMSMessage(out.Message.MessageID)
		return err == nil && m.Message.Status == contract.SMSStatusSent
	})
	if prov.sendN.Load() != 1 {
		t.Fatalf("reconcile resent outbound: sendN=%d", prov.sendN.Load())
	}
}

// ---------------------------------------------------------------------------
// End-to-end offline simulation with real gateway.StartWithListener over TLS,
// real gateway.Texts durable journal on disk, and real Engine + FileStore.

type pipeListener struct {
	addr   net.Addr
	pixel  net.Addr
	conns  chan net.Conn
	closed chan struct{}
	once   sync.Once
}

type peerAddrConn struct {
	net.Conn
	remote net.Addr
}

func (c peerAddrConn) RemoteAddr() net.Addr { return c.remote }

func newPipeListener(listenAddr, pixelIP string) *pipeListener {
	return &pipeListener{
		addr:   &net.TCPAddr{IP: net.ParseIP(strings.Split(listenAddr, ":")[0]), Port: 9443},
		pixel:  &net.TCPAddr{IP: net.ParseIP(pixelIP), Port: 41000},
		conns:  make(chan net.Conn, 32),
		closed: make(chan struct{}),
	}
}

func (l *pipeListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.conns:
		return c, nil
	case <-l.closed:
		return nil, net.ErrClosed
	}
}
func (l *pipeListener) Close() error {
	l.once.Do(func() { close(l.closed) })
	return nil
}
func (l *pipeListener) Addr() net.Addr { return l.addr }

func (l *pipeListener) dial(ctx context.Context, _, _ string) (net.Conn, error) {
	clientConn, serverConn := net.Pipe()
	select {
	case l.conns <- peerAddrConn{Conn: serverConn, remote: l.pixel}:
		return clientConn, nil
	case <-l.closed:
		clientConn.Close()
		serverConn.Close()
		return nil, net.ErrClosed
	case <-ctx.Done():
		clientConn.Close()
		serverConn.Close()
		return nil, ctx.Err()
	}
}

type gatewayEngineRig struct {
	t        *testing.T
	root     string
	gwDir    string
	stateDir string
	claim    gwcontract.Claim
	certPEM  []byte

	lis   *pipeListener
	slot  *gateway.Slot
	stopG func()
	texts *gateway.Texts
	eng   *Engine
	apns  *fakePushSender
	fcm   *fakePushSender
	logs  *syncBuffer

	iosID     contract.DeviceID
	androidID contract.DeviceID
	iosSSE    <-chan SSEEvent
	andSSE    <-chan SSEEvent
	unsubIOS  func()
	unsubAnd  func()
}

func randomGWToken() gwcontract.Token {
	var b [32]byte
	_, _ = rand.Read(b[:])
	return gwcontract.Token(base64.RawURLEncoding.EncodeToString(b[:]))
}

func encodeGW[T gwcontract.Message](t *testing.T, msg T) []byte {
	t.Helper()
	b, err := gwcontract.Encode(msg)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func newGatewayEngineRig(t *testing.T, pollInterval time.Duration, startPoller bool) *gatewayEngineRig {
	t.Helper()
	root := t.TempDir()
	gwDir := filepath.Join(root, "gateway")
	stateDir := filepath.Join(root, "state")
	if err := os.Mkdir(gwDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}

	// Self-signed ECDSA P-256 cert for 10.42.0.66.
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "Link Gateway"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		IPAddresses:  []net.IP{net.ParseIP("10.42.0.66")},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if err := os.WriteFile(filepath.Join(gwDir, "link.crt"), certPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(gwDir, "link.key"), keyPEM, 0o600); err != nil {
		t.Fatal(err)
	}

	r := &gatewayEngineRig{
		t:        t,
		root:     root,
		gwDir:    gwDir,
		stateDir: stateDir,
		claim:    gwcontract.Claim{Credential: randomGWToken(), Binding: randomGWToken()},
		certPEM:  certPEM,
	}
	r.start(pollInterval, startPoller, true)
	t.Cleanup(func() { r.stop() })
	return r
}

func (r *gatewayEngineRig) stop() {
	if r.unsubIOS != nil {
		r.unsubIOS()
		r.unsubIOS = nil
	}
	if r.unsubAnd != nil {
		r.unsubAnd()
		r.unsubAnd = nil
	}
	if r.eng != nil {
		r.eng.Close()
		r.eng = nil
	}
	if r.stopG != nil {
		r.stopG()
		r.stopG = nil
	}
}

func (r *gatewayEngineRig) start(pollInterval time.Duration, startPoller bool, enrollDevices bool) {
	r.t.Helper()
	r.lis = newPipeListener("10.42.0.66:9443", "10.42.0.26")
	slot, stopG, err := gateway.StartWithListener(
		r.gwDir, "10.42.0.66:9443", contract.HomeLAN, netip.MustParseAddr("10.42.0.26"), nil,
		func(_, _ string) (net.Listener, error) { return r.lis, nil },
	)
	if err != nil {
		r.t.Fatal(err)
	}
	r.slot = slot
	r.stopG = stopG
	r.texts = slot.SelectSMS()

	fs, st, err := store.Open(r.stateDir)
	if err != nil {
		r.t.Fatal(err)
	}
	r.logs = &syncBuffer{}
	logger := slog.New(slog.NewJSONHandler(r.logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	r.apns = &fakePushSender{provider: contract.PushAPNsVoIP}
	r.fcm = &fakePushSender{provider: contract.PushFCM}
	r.eng = New(Config{
		Version:         "test",
		APIBaseURL:      "https://10.42.0.66:8443",
		SPKIPin:         strings.Repeat("B", 43),
		SMSProvider:     r.texts,
		SMSPollInterval: pollInterval,
		Logger:          logger,
	}, fs, st, newFakeARI(), []contract.PushSender{r.apns, r.fcm},
		&sipconf.Writer{Path: filepath.Join(r.root, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	r.eng.OnARIConnect(context.Background())

	if enrollDevices {
		c1, apiErr := r.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
		if apiErr != nil {
			r.t.Fatal(apiErr)
		}
		e1, apiErr := r.eng.Enroll(context.Background(), "10.42.0.11", contract.EnrollRequest{
			Code:       c1.Code,
			Platform:   contract.PlatformIOS,
			DeviceName: "iPhone Duo",
			AppVersion: "1.0",
			Push: &contract.PushRegistration{
				Provider:    contract.PushAPNsVoIP,
				Token:       strings.Repeat("a", 64),
				AlertToken:  strings.Repeat("b", 64),
				Environment: contract.APNsProduction,
			},
		})
		if apiErr != nil {
			r.t.Fatal(apiErr)
		}
		c2, apiErr := r.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Galaxy Z Fold8"})
		if apiErr != nil {
			r.t.Fatal(apiErr)
		}
		e2, apiErr := r.eng.Enroll(context.Background(), "10.42.0.12", contract.EnrollRequest{
			Code:       c2.Code,
			Platform:   contract.PlatformAndroid,
			DeviceName: "Galaxy Z Fold8",
			AppVersion: "1.0",
			Push: &contract.PushRegistration{
				Provider: contract.PushFCM,
				Token:    "fcm-token-fold8-xyz",
			},
		})
		if apiErr != nil {
			r.t.Fatal(apiErr)
		}
		r.iosID = e1.Device.DeviceID
		r.androidID = e2.Device.DeviceID
		// The second enrollment told the iPhone (phone_added): start the
		// tests' push counts after it.
		r.eng.PushWait()
		r.apns.reset()
		r.fcm.reset()
	}
	r.iosSSE, r.unsubIOS = r.eng.SSE().Subscribe(r.iosID)
	r.andSSE, r.unsubAnd = r.eng.SSE().Subscribe(r.androidID)
	if startPoller {
		r.eng.StartSMSPoller()
	}
}

func (r *gatewayEngineRig) restart(pollInterval time.Duration, startPoller bool) {
	r.t.Helper()
	r.stop()
	r.start(pollInterval, startPoller, false)
}

func (r *gatewayEngineRig) post(path string, bearer gwcontract.Token, body []byte) (int, []byte) {
	r.t.Helper()
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(r.certPEM)
	client := &http.Client{
		Timeout: 5 * time.Second,
		Transport: &http.Transport{
			DialContext:       r.lis.dial,
			TLSClientConfig:   &tls.Config{RootCAs: pool, ServerName: "10.42.0.66"},
			DisableKeepAlives: true,
		},
	}
	req, err := http.NewRequest(http.MethodPost, "https://10.42.0.66:9443"+path, bytes.NewReader(body))
	if err != nil {
		r.t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+string(bearer))
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		r.t.Fatalf("POST %s: %v", path, err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		r.t.Fatal(err)
	}
	return resp.StatusCode, raw
}

func (r *gatewayEngineRig) pairAndEnableSMS() {
	r.t.Helper()
	invOut, code := r.slot.Invite()
	if code != "" {
		r.t.Fatalf("Invite: %s", code)
	}
	inv, err := gwcontract.Decode[gwcontract.Invitation]([]byte(invOut.Invitation))
	if err != nil {
		r.t.Fatal(err)
	}
	if st, _ := r.post(gwcontract.ClaimPath, inv.Invite, encodeGW(r.t, r.claim)); st != 202 {
		r.t.Fatalf("claim status %d", st)
	}
	if _, code := r.slot.Confirm(contract.GatewayConfirmation{Code: string(r.claim.Confirmation(inv.Pin))}); code != "" {
		r.t.Fatalf("Confirm: %s", code)
	}
	if _, err := r.slot.Admin("sms on"); err != nil {
		r.t.Fatalf("sms on: %v", err)
	}
	r.reportSMSReady()
}

func (r *gatewayEngineRig) reportSMSReady() {
	r.t.Helper()
	st, raw := r.post(gwcontract.PollPath, r.claim.Credential, encodeGW(r.t, gwcontract.Poll{Binding: r.claim.Binding}))
	if st != 200 {
		r.t.Fatalf("poll status %d", st)
	}
	ch, err := gwcontract.Decode[gwcontract.Challenge](raw)
	if err != nil {
		r.t.Fatal(err)
	}
	rep := gwcontract.Report{
		Nonce:       ch.Nonce,
		Selection:   gwcontract.Matched,
		Network:     gwcontract.Ready,
		IncomingSIP: gwcontract.Unknown,
		Audio:       gwcontract.Unknown,
		SMS:         gwcontract.Ready,
	}
	st, raw = r.post(gwcontract.ReportPath, r.claim.Credential, encodeGW(r.t, rep))
	if st != 200 {
		r.t.Fatalf("report status %d", st)
	}
	routes, err := gwcontract.Decode[gwcontract.Routes](raw)
	if err != nil || !routes.SMS {
		r.t.Fatalf("SMS route not eligible: %+v err=%v", routes, err)
	}
}

func (r *gatewayEngineRig) incomingMessage(sender, body string, at time.Time) gwcontract.SMSIncoming {
	return gwcontract.SMSIncoming{
		Binding:  r.claim.Binding,
		ID:       randomGWToken(),
		Received: at.UnixMilli(),
		Sender:   gwcontract.EncodeSMSData(sender),
		Body:     gwcontract.EncodeSMSData(body),
	}
}

func (r *gatewayEngineRig) journalPath() string {
	cred := sha256.Sum256([]byte(r.claim.Credential))
	bind := sha256.Sum256([]byte(r.claim.Binding))
	scope := sha256.Sum256(append(cred[:], bind[:]...))
	return filepath.Join(r.gwDir, "sms-"+hex.EncodeToString(scope[:])+".json")
}

func TestGatewayIncomingSMSImmediateSyncAndBurst(t *testing.T) {
	r := newGatewayEngineRig(t, time.Hour, true)
	r.pairAndEnableSMS()

	const canaryBody = "CANARY-PIXEL-BODY 🌍\r\nline 2"
	const canarySender = "+31612345678"
	now := time.Now().UTC().Truncate(time.Second)

	msg := r.incomingMessage(canarySender, canaryBody, now)
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, msg)); st != 202 {
		t.Fatalf("incoming status %d", st)
	}

	// Must appear immediately without waiting for the 1-hour fallback poll.
	waitUntil(t, 3*time.Second, "single incoming SMS imported and pushed immediately", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 &&
			len(r.fcm.Sent()) == 1 && len(r.apns.Sent()) == 1
	})
	r.eng.PushWait()

	got := r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages
	if got[0].Peer != canarySender || got[0].Body != canaryBody || got[0].Status != contract.SMSStatusReceived {
		t.Fatalf("unexpected imported message: %+v", got[0])
	}
	waitUntil(t, 2*time.Second, "gateway journal payload cleared", func() bool {
		rows, err := r.texts.ListMessages(context.Background())
		return err == nil && len(rows) == 0
	})

	// Both phones got SSE; Android got minimal FCM; iOS got APNs alert (never VoIP).
	if len(drainSSE(r.iosSSE)) != 1 || len(drainSSE(r.andSSE)) != 1 {
		t.Fatal("missing EventSMS on subscribed phones")
	}
	fcmSent := r.fcm.Sent()
	apnsSent := r.apns.Sent()
	if len(fcmSent) != 1 || len(apnsSent) != 1 || !apnsSent[0].target.Alert {
		t.Fatalf("unexpected pushes: fcm=%d apns=%+v", len(fcmSent), apnsSent)
	}
	for _, secret := range []string{canaryBody, canarySender, "612345678"} {
		if strings.Contains(r.logs.String(), secret) {
			t.Fatalf("logs leaked %q", secret)
		}
	}

	// Send a burst of 15 distinct receipts (including two with identical sender/body/time).
	const burst = 15
	for i := range burst {
		body := fmt.Sprintf("burst-message-%d", i)
		ts := now.Add(time.Duration(i+1) * time.Second)
		if i == 1 || i == 2 {
			body = "identical-text-distinct-id"
			ts = now.Add(2 * time.Second)
		}
		item := r.incomingMessage("Odido", body, ts)
		if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, item)); st != 202 {
			t.Fatalf("burst[%d] status %d", i, st)
		}
	}

	waitUntil(t, 3*time.Second, "all 15 burst receipts imported and pushed immediately", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 50}).Messages) == 1+burst &&
			len(r.fcm.Sent()) == 1+burst && len(r.apns.Sent()) == 1+burst
	})
	r.eng.PushWait()
	if rows, err := r.texts.ListMessages(context.Background()); err != nil || len(rows) != 0 {
		t.Fatalf("burst payloads left in gateway journal: rows=%d err=%v", len(rows), err)
	}
	if len(r.fcm.Sent()) != 1+burst || len(r.apns.Sent()) != 1+burst {
		t.Fatalf("push counts mismatch: fcm=%d apns=%d want %d", len(r.fcm.Sent()), len(r.apns.Sent()), 1+burst)
	}
	if len(drainSSE(r.iosSSE)) != burst || len(drainSSE(r.andSSE)) != burst {
		t.Fatal("missing SSE events for burst")
	}
}

func TestGatewayIncomingSMSDuplicatesAndDeletion(t *testing.T) {
	r := newGatewayEngineRig(t, time.Hour, true)
	r.pairAndEnableSMS()

	now := time.Now().UTC().Truncate(time.Second)
	m1 := r.incomingMessage("Odido", "dedupe-me", now)
	raw1 := encodeGW(t, m1)
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, raw1); st != 202 {
		t.Fatalf("first post status %d", st)
	}
	waitUntil(t, 3*time.Second, "m1 imported and pushed", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 &&
			len(r.fcm.Sent()) == 1 && len(r.apns.Sent()) == 1
	})
	r.eng.PushWait()
	msgID := r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages[0].MessageID
	drainSSE(r.iosSSE)
	drainSSE(r.andSSE)

	// Identical redelivery returns 202 with no duplicate inbox entry or push.
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, raw1); st != 202 {
		t.Fatalf("duplicate status %d", st)
	}
	// Conflicting payload under the same ID is rejected with 409.
	conflict := m1
	conflict.Body = gwcontract.EncodeSMSData("tampered")
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, conflict)); st != 409 {
		t.Fatalf("conflict status %d", st)
	}

	// Delete m1 from shared inbox; redelivery must not resurrect it.
	if apiErr := r.eng.DeleteSMS(r.androidID, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{msgID}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, raw1); st != 202 {
		t.Fatalf("redelivery after delete status %d", st)
	}
	if _, apiErr := r.eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	r.eng.PushWait()
	if got := r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages; len(got) != 0 {
		t.Fatalf("deleted message resurrected: %+v", got)
	}
	if len(r.fcm.Sent()) != 1 {
		t.Fatalf("duplicate or deleted redelivery sent extra push: %d", len(r.fcm.Sent()))
	}

	// Concurrent manual SyncSMS racing with a triggered receipt imports it exactly once.
	m2 := r.incomingMessage("Odido", "race-sync", now.Add(time.Second))
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		_, _ = r.eng.SyncSMS(context.Background())
	}()
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, m2)); st != 202 {
		t.Fatalf("m2 status %d", st)
	}
	wg.Wait()
	waitUntil(t, 3*time.Second, "m2 imported and pushed once", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 &&
			len(r.fcm.Sent()) == 2
	})
	r.eng.PushWait()
	if _, apiErr := r.eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	r.eng.PushWait()
	if len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) != 1 || len(r.fcm.Sent()) != 2 {
		t.Fatalf("concurrent sync duplicated message or push: msgs=%d pushes=%d",
			len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages), len(r.fcm.Sent()))
	}
}

func TestGatewayIncomingSMSMissedSignalAndCommitFailureFallback(t *testing.T) {
	r := newGatewayEngineRig(t, 30*time.Millisecond, true)
	r.pairAndEnableSMS()

	// Force a durable inbox commit failure when the triggered sync fires.
	r.eng.Flush()
	smsFile := filepath.Join(r.stateDir, "sms.json")
	backup := smsFile + ".bak"
	if err := os.Rename(smsFile, backup); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(smsFile, 0o700); err != nil {
		t.Fatal(err)
	}
	restored := false
	restore := func() {
		if restored {
			return
		}
		restored = true
		_ = os.Remove(smsFile)
		_ = os.Rename(backup, smsFile)
	}
	t.Cleanup(restore)

	m := r.incomingMessage("Odido", "survive-commit-fail", time.Now().UTC().Truncate(time.Second))
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, m)); st != 202 {
		t.Fatalf("incoming status %d", st)
	}

	// Wait until the triggered sync actually ran, attempted the commit, failed, and rolled back.
	waitUntil(t, 2*time.Second, "triggered sync hit commit failure", func() bool {
		return len(r.texts.IncomingReady()) == 0 && !r.eng.AdminHealth().StateWritable
	})
	if len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) != 0 {
		t.Fatal("failed inbox commit published message")
	}
	if rows, err := r.texts.ListMessages(context.Background()); err != nil || len(rows) != 1 {
		t.Fatalf("failed commit discarded gateway receipt: rows=%d err=%v", len(rows), err)
	}

	// Restore sms.json without re-signaling; periodic polling fallback must import it once.
	restore()
	waitUntil(t, 2*time.Second, "fallback poll imported and pushed receipt after restore", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 1 &&
			len(r.fcm.Sent()) == 1 && len(r.apns.Sent()) == 1
	})
	r.eng.PushWait()
	if rows, err := r.texts.ListMessages(context.Background()); err != nil || len(rows) != 0 {
		t.Fatalf("payload not cleared after fallback import: rows=%d err=%v", len(rows), err)
	}
	if len(r.fcm.Sent()) != 1 || len(r.apns.Sent()) != 1 {
		t.Fatalf("unexpected pushes after recovery: fcm=%d apns=%d", len(r.fcm.Sent()), len(r.apns.Sent()))
	}
}

func TestGatewayIncomingSMSRestartAndUncertainOutbound(t *testing.T) {
	// Phase 1: Durable receipt saved + uncertain outbound before restart (no poller running yet).
	r := newGatewayEngineRig(t, time.Hour, false)
	r.pairAndEnableSMS()

	sendCtx, cancelSend := context.WithCancel(context.Background())
	sendDone := make(chan struct {
		resp   contract.SMSMessageResponse
		status int
		err    *APIError
	}, 1)
	go func() {
		resp, st, apiErr := r.eng.SendSMS(sendCtx, r.iosID, string(contract.NewCallID()), contract.SendSMSRequest{
			To:   "0612345678",
			Body: "uncertain-before-restart",
		})
		sendDone <- struct {
			resp   contract.SMSMessageResponse
			status int
			err    *APIError
		}{resp, st, apiErr}
	}()

	// Wait for the Pixel to pull the command over /gateway/v1/sms/next, then cancel without posting a result.
	waitUntil(t, 3*time.Second, "outbound command released to Pixel", func() bool {
		st, raw := r.post(gwcontract.SMSNextPath, r.claim.Credential, encodeGW(t, gwcontract.Poll{Binding: r.claim.Binding}))
		if st == 200 {
			cmd, err := gwcontract.Decode[gwcontract.SMSCommand](raw)
			if err != nil || !cmd.ID.Valid() {
				t.Fatalf("bad command: %v", err)
			}
			return true
		}
		return false
	})
	cancelSend()
	outRes := <-sendDone
	if outRes.err != nil || outRes.status != http.StatusAccepted || outRes.resp.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("expected uncertain outbound, got %+v", outRes)
	}
	uncertainID := outRes.resp.Message.MessageID

	// Save incoming receipt m1 durably in gateway journal before restarting.
	now := time.Now().UTC().Truncate(time.Second)
	m1 := r.incomingMessage("Odido", "saved-before-restart", now)
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, m1)); st != 202 {
		t.Fatalf("m1 status %d", st)
	}

	// Restart Link with poller running BEFORE the Pixel has sent a post-restart report.
	r.restart(30*time.Millisecond, true)
	time.Sleep(40 * time.Millisecond)
	// Pixel reconnects and reports SMS ready -> periodic fallback imports m1 without resending outbound.
	r.reportSMSReady()

	waitUntil(t, 2*time.Second, "m1 imported and pushed after restart", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages) == 2 &&
			len(r.fcm.Sent()) == 1
	})
	r.eng.PushWait()
	if got, err := r.eng.GetSMSMessage(uncertainID); err != nil || got.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("uncertain outbound altered across restart: %+v err=%v", got, err)
	}
	if st, _ := r.post(gwcontract.SMSNextPath, r.claim.Credential, encodeGW(t, gwcontract.Poll{Binding: r.claim.Binding})); st != 202 {
		t.Fatalf("restart offered a duplicate outbound command: status %d", st)
	}
	if len(r.fcm.Sent()) != 1 {
		t.Fatalf("want 1 FCM push for m1 after restart, got %d", len(r.fcm.Sent()))
	}

	// Phase 2: Simulate crash after sms.json persisted m2, BEFORE gateway Imported() cleared its payload.
	r.restart(time.Hour, false)
	r.reportSMSReady()
	m2 := r.incomingMessage("Odido", "crash-before-imported", now.Add(2*time.Second))
	if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, m2)); st != 202 {
		t.Fatalf("m2 status %d", st)
	}
	preImportedJournal, err := os.ReadFile(r.journalPath())
	if err != nil {
		t.Fatal(err)
	}
	if res, apiErr := r.eng.SyncSMS(context.Background()); apiErr != nil || res.NewInbound != 1 {
		t.Fatalf("sync m2: %+v err=%v", res, apiErr)
	}
	r.stop()
	if err := os.WriteFile(r.journalPath(), preImportedJournal, 0o600); err != nil {
		t.Fatal(err)
	}
	r.start(30*time.Millisecond, true, false)
	r.reportSMSReady()
	waitUntil(t, 2*time.Second, "leftover gateway payload cleared after restart", func() bool {
		rows, err := r.texts.ListMessages(context.Background())
		return err == nil && len(rows) == 0
	})
	r.eng.PushWait()
	if got := r.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages; len(got) != 3 {
		t.Fatalf("expected 3 messages (no duplicate m2), got %d", len(got))
	}
	if len(r.fcm.Sent()) != 0 || len(drainSSE(r.andSSE)) != 0 {
		t.Fatalf("crash-recovery cleanup re-notified m2: fcm=%d", len(r.fcm.Sent()))
	}

	// Phase 3: Incoming burst while an outbound SendSMS holds smsJournalSem -> no deadlock,
	// immediate import once send finishes, and never resend the uncertain outbound.
	r.restart(time.Hour, true)
	r.reportSMSReady()
	inFlightCtx, cancelInFlight := context.WithCancel(context.Background())
	inFlightDone := make(chan struct {
		resp   contract.SMSMessageResponse
		status int
		err    *APIError
	}, 1)
	go func() {
		resp, st, apiErr := r.eng.SendSMS(inFlightCtx, r.iosID, string(contract.NewCallID()), contract.SendSMSRequest{
			To:   "0687654321",
			Body: "in-flight-outbound",
		})
		inFlightDone <- struct {
			resp   contract.SMSMessageResponse
			status int
			err    *APIError
		}{resp, st, apiErr}
	}()
	waitUntil(t, 3*time.Second, "in-flight outbound released", func() bool {
		st, _ := r.post(gwcontract.SMSNextPath, r.claim.Credential, encodeGW(t, gwcontract.Poll{Binding: r.claim.Binding}))
		return st == 200
	})

	// SendSMS is still holding smsJournalSem waiting for SMSResultPath. Incoming SMS must still save and return 202.
	for i := range 3 {
		item := r.incomingMessage("Odido", fmt.Sprintf("during-send-%d", i), now.Add(time.Duration(10+i)*time.Second))
		if st, _ := r.post(gwcontract.SMSIncomingPath, r.claim.Credential, encodeGW(t, item)); st != 202 {
			t.Fatalf("incoming during send[%d] status %d", i, st)
		}
	}

	cancelInFlight()
	inFlightRes := <-inFlightDone
	if inFlightRes.err != nil || inFlightRes.status != http.StatusAccepted || inFlightRes.resp.Message.Status != contract.SMSStatusUncertain {
		t.Fatalf("expected uncertain in-flight send, got %+v", inFlightRes)
	}

	// All 3 incoming texts must import immediately (despite 1h poll interval) once SendSMS releases smsJournalSem.
	waitUntil(t, 3*time.Second, "3 incoming texts imported and pushed after in-flight send", func() bool {
		return len(r.eng.ListSMSMessages(contract.SMSQuery{Limit: 20}).Messages) == 7 &&
			len(r.fcm.Sent()) == 3
	})
	r.eng.PushWait()
	if st, _ := r.post(gwcontract.SMSNextPath, r.claim.Credential, encodeGW(t, gwcontract.Poll{Binding: r.claim.Binding})); st != 202 {
		t.Fatalf("uncertain in-flight outbound was re-offered: status %d", st)
	}
	if len(r.fcm.Sent()) != 3 {
		t.Fatalf("want 3 FCM pushes for phase 3 incoming texts, got %d", len(r.fcm.Sent()))
	}
}
