package httpapi

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

type recordingARI struct {
	mu           sync.Mutex
	ringed       []string
	answered     []string
	hangups      map[string]int
	originated   []ari.OriginateParams
	bridges      map[string]ari.Bridge
	channels     map[string]*ari.Channel
	nextOutSeq   int
	nextBridgeID int
}

func newRecordingARI() *recordingARI {
	return &recordingARI{
		hangups:  make(map[string]int),
		bridges:  make(map[string]ari.Bridge),
		channels: make(map[string]*ari.Channel),
	}
}

func (r *recordingARI) SetChannel(ch *ari.Channel) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.channels[ch.ID] = ch
}

func (r *recordingARI) RingChannel(_ context.Context, id string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.ringed = append(r.ringed, id)
	return nil
}

func (r *recordingARI) AnswerChannel(_ context.Context, id string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.answered = append(r.answered, id)
	return nil
}

func (r *recordingARI) HangupChannel(_ context.Context, id string, cause int) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.hangups[id] = cause
	return nil
}

func (r *recordingARI) OriginateChannel(_ context.Context, p ari.OriginateParams) (*ari.Channel, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.nextOutSeq++
	id := fmt.Sprintf("trunk-out-%d", r.nextOutSeq)
	r.originated = append(r.originated, p)
	ch := &ari.Channel{
		ID:   id,
		Name: "PJSIP/" + testPixelAccount + "-out",
		ChannelVars: map[string]string{
			"CHANNEL(audionativeformat)": "(g722)",
			"CHANNEL(audioreadformat)":   "g722",
			"CHANNEL(audiowriteformat)":  "g722",
		},
	}
	r.channels[id] = ch
	return ch, nil
}

func (r *recordingARI) GetChannelVariables(_ context.Context, id string, _ ...string) (map[string]string, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if ch, ok := r.channels[id]; ok {
		return ch.ChannelVars, nil
	}
	return nil, ari.ErrNotFound
}

func (r *recordingARI) ListChannels(context.Context) ([]ari.Channel, error) { return nil, nil }

func (r *recordingARI) CreateBridge(_ context.Context, _ string) (*ari.Bridge, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.nextBridgeID++
	id := fmt.Sprintf("br-%d", r.nextBridgeID)
	bridge := ari.Bridge{ID: id, Technology: "native_rtp"}
	r.bridges[id] = bridge
	return &bridge, nil
}

func (r *recordingARI) GetBridge(_ context.Context, id string) (*ari.Bridge, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	bridge, ok := r.bridges[id]
	if !ok {
		return nil, ari.ErrNotFound
	}
	return &bridge, nil
}

func (r *recordingARI) AddChannelsToBridge(_ context.Context, id string, channels ...string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	bridge := r.bridges[id]
	bridge.Channels = channels
	r.bridges[id] = bridge
	return nil
}

func (r *recordingARI) DestroyBridge(context.Context, string) error       { return nil }
func (r *recordingARI) ListBridges(context.Context) ([]ari.Bridge, error) { return nil, nil }
func (r *recordingARI) GetApplication(context.Context, string) (*ari.Application, error) {
	return nil, ari.ErrNotFound
}
func (r *recordingARI) ReloadModule(context.Context, string) error { return nil }

func (r *recordingARI) hangupCause(id string) (int, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	c, ok := r.hangups[id]
	return c, ok
}

type sentPushRecord struct {
	Target  contract.PushTarget
	Message contract.PushMessage
}

type recordingPush struct {
	provider contract.PushProvider
	mu       sync.Mutex
	sent     []sentPushRecord
}

func (p *recordingPush) Provider() contract.PushProvider { return p.provider }
func (p *recordingPush) Send(_ context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.sent = append(p.sent, sentPushRecord{Target: target, Message: msg})
	return nil
}

func (p *recordingPush) countKind(kind contract.PushKind) int {
	p.mu.Lock()
	defer p.mu.Unlock()
	n := 0
	for _, s := range p.sent {
		if s.Message.Kind == kind {
			n++
		}
	}
	return n
}

func (p *recordingPush) records() []sentPushRecord {
	p.mu.Lock()
	defer p.mu.Unlock()
	cp := make([]sentPushRecord, len(p.sent))
	copy(cp, p.sent)
	return cp
}

type step7Rig struct {
	dir    string
	eng    *engine.Engine
	devH   http.Handler
	admH   http.Handler
	ari    *recordingARI
	apns   *recordingPush
	fcm    *recordingPush
	logs   *lockedBuffer
	tlsMat *tlsutil.Material
	iphone contract.EnrollResponse
	fold   contract.EnrollResponse
}

// lockedBuffer is the rig's log sink: the engine also logs from background
// goroutines (the connected-call codec query), which a test reads while they
// may still write.
type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

// waitFor returns the log once it contains want, or after timeout.
func (b *lockedBuffer) waitFor(want string, timeout time.Duration) string {
	deadline := time.Now().Add(timeout)
	for {
		s := b.String()
		if strings.Contains(s, want) || time.Now().After(deadline) {
			return s
		}
		time.Sleep(2 * time.Millisecond)
	}
}

func newStep7Rig(t *testing.T, ringTimeout time.Duration) *step7Rig {
	t.Helper()
	dir := t.TempDir()
	stateDir := filepath.Join(dir, "state")
	tlsMat, err := tlsutil.LoadOrCreate(stateDir, []string{"10.42.0.40", "100.64.0.40"})
	if err != nil {
		t.Fatal(err)
	}
	r := &step7Rig{
		dir:    dir,
		ari:    newRecordingARI(),
		apns:   &recordingPush{provider: contract.PushAPNsVoIP},
		fcm:    &recordingPush{provider: contract.PushFCM},
		logs:   &lockedBuffer{},
		tlsMat: tlsMat,
	}
	r.startEngine(t, ringTimeout)
	r.iphone = r.enrollDevice(t, "iPhone Duo", contract.PlatformIOS, "100.64.10.11:51001", &contract.PushRegistration{
		Provider:    contract.PushAPNsVoIP,
		Token:       strings.Repeat("ab", 32),
		Environment: contract.APNsProduction,
	})
	r.fold = r.enrollDevice(t, "Galaxy Z Fold8", contract.PlatformAndroid, "100.64.10.12:51002", &contract.PushRegistration{
		Provider: contract.PushFCM,
		Token:    "fcm-fold-token-0123456789abcdef0123456789abcdef",
	})
	return r
}

func (r *step7Rig) startEngine(t *testing.T, ringTimeout time.Duration) {
	t.Helper()
	stateDir := filepath.Join(r.dir, "state")
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewJSONHandler(r.logs, &slog.HandlerOptions{Level: slog.LevelInfo}))
	r.eng = engine.New(engine.Config{
		Mobile:      httpPixelVoice{},
		Version:     "test-step7",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     r.tlsMat.SPKIPin,
		RingTimeout: ringTimeout,
		Logger:      logger,
	}, fs, st, r.ari, []contract.PushSender{r.apns, r.fcm},
		&sipconf.Writer{Path: filepath.Join(r.dir, "mobile_endpoints.conf")})
	r.eng.OnARIConnect(context.Background())
	t.Cleanup(func() {
		if r.eng != nil {
			r.eng.Close()
		}
	})

	devH, err := NewDeviceHandler(r.eng, WithKeepAlive(50*time.Millisecond))
	if err != nil {
		t.Fatal(err)
	}
	r.devH = devH
	r.admH = NewAdminHandler(r.eng)
}

func (r *step7Rig) enrollDevice(t *testing.T, name string, platform contract.Platform, remoteAddr string, pushReg *contract.PushRegistration) contract.EnrollResponse {
	t.Helper()
	rec := doReq(r.admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{
		DeviceName: name,
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("create code for %s: %d %s", name, rec.Code, rec.Body.String())
	}
	var codeResp contract.CreateEnrollmentCodeResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &codeResp); err != nil {
		t.Fatal(err)
	}
	rec = doReq(r.devH, http.MethodPost, contract.PathEnroll, remoteAddr, "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   platform,
		DeviceName: name,
		AppVersion: "0.1.0",
		Push:       pushReg,
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll %s: %d %s", name, rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &enr); err != nil {
		t.Fatal(err)
	}
	return enr
}

func (r *step7Rig) triggerInbound(trunkID, callerNum string) {
	ev := pixelInboundEvent(trunkID, callerNum, map[string]string{
		"CHANNEL(audionativeformat)": "(g722)",
		"CHANNEL(audioreadformat)":   "g722",
		"CHANNEL(audiowriteformat)":  "g722",
	})
	r.ari.SetChannel(ev.Channel)
	r.eng.HandleARIEvent(context.Background(), ev)
}

func (r *step7Rig) mustActiveCallID(t *testing.T, remoteAddr, token string) contract.CallID {
	t.Helper()
	rec := doReq(r.devH, http.MethodGet, contract.PathCallsActive, remoteAddr, token, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /v1/calls/active status = %d: %s", rec.Code, rec.Body.String())
	}
	var active contract.ActiveCallsResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &active); err != nil {
		t.Fatalf("decode active calls: %v", err)
	}
	if len(active.Calls) != 1 {
		t.Fatalf("expected 1 active call, got %d (%+v)", len(active.Calls), active.Calls)
	}
	return active.Calls[0].CallID
}

func (r *step7Rig) joinDeviceLeg(devChanID, sipUser, joinExt, codec string) {
	ch := &ari.Channel{
		ID:       devChanID,
		Name:     "PJSIP/" + sipUser + "-00000001",
		Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: joinExt},
		ChannelVars: map[string]string{
			"CHANNEL(audionativeformat)": "(" + codec + ")",
			"CHANNEL(audioreadformat)":   codec,
			"CHANNEL(audiowriteformat)":  codec,
		},
	}
	r.ari.SetChannel(ch)
	r.eng.HandleARIEvent(context.Background(), ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"join"},
		Channel:     ch,
	})
}

func TestStep7AwayFromHomeLiveVerificationScenarios(t *testing.T) {
	t.Run("TailscaleAndLANNetworkMatrix", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)

		// Allowed client networks: home LAN, Tailscale subnet router SNAT, Tailscale IPv4/IPv6, loopback.
		allowed := []string{
			"10.42.0.55:44321",
			"10.42.1.79:44322",
			"100.64.0.10:44323",
			"100.127.255.254:44324",
			"[fd7a:115c:a1e0::1234]:44325",
			"127.0.0.1:44326",
			"[::1]:44327",
		}
		for _, addr := range allowed {
			rec := doReq(rig.devH, http.MethodGet, contract.PathHealth, addr, "", nil)
			if rec.Code != http.StatusOK {
				t.Errorf("expected 200 for allowed source %s, got %d", addr, rec.Code)
			}
		}

		// Public internet and unrelated private subnets must be refused with 403 forbidden.
		blocked := []string{
			"203.0.113.10:50001",
			"198.51.100.5:50002",
			"8.8.8.8:50003",
			"[2001:db8::1]:50004",
			"192.168.1.50:50005",
			"172.16.0.10:50006",
			"10.42.2.5:50007",
		}
		for _, addr := range blocked {
			rec := doReq(rig.devH, http.MethodGet, contract.PathHealth, addr, "", nil)
			if rec.Code != http.StatusForbidden {
				t.Errorf("expected 403 for non-allowlisted source %s, got %d", addr, rec.Code)
			}
		}

		// Verify real HTTPS TLS handshake exposes the exact SPKI pin enrolled into the apps.
		srv := httptest.NewUnstartedServer(rig.devH)
		srv.TLS = rig.tlsMat.ServerTLSConfig()
		srv.StartTLS()
		defer srv.Close()

		client := &http.Client{
			Transport: &http.Transport{
				TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
			},
		}
		resp, err := client.Get(srv.URL + contract.PathHealth)
		if err != nil {
			t.Fatalf("TLS /v1/health failed: %v", err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK || resp.TLS == nil || len(resp.TLS.PeerCertificates) == 0 {
			t.Fatalf("unexpected TLS health response: status=%d tls=%v", resp.StatusCode, resp.TLS)
		}
		gotPin := tlsutil.SPKIPin(resp.TLS.PeerCertificates[0])
		if gotPin != rig.tlsMat.SPKIPin {
			t.Fatalf("SPKI pin mismatch: got %s want %s", gotPin, rig.tlsMat.SPKIPin)
		}
	})

	t.Run("PushWakeupOverTailscaleAndAnswerRace", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)

		// Inbound call arrives while neither phone has an open SSE stream (locked/backgrounded on cellular).
		rig.triggerInbound("trunk-race-1", "+31612345678")
		rig.eng.PushWait()

		if rig.apns.countKind(contract.PushCallIncoming) != 1 || rig.fcm.countKind(contract.PushCallIncoming) != 1 {
			t.Fatalf("expected 1 APNs + 1 FCM incoming push, got apns=%d fcm=%d",
				rig.apns.countKind(contract.PushCallIncoming), rig.fcm.countKind(contract.PushCallIncoming))
		}
		// Minimal push check: raw phone number never appears in any push payload.
		for _, rec := range append(rig.apns.records(), rig.fcm.records()...) {
			b, _ := json.Marshal(rec.Message)
			if strings.Contains(string(b), "612345678") {
				t.Fatalf("push payload leaked phone number: %s", string(b))
			}
		}

		// Both phones wake up over Tailscale IPv4 and query active calls.
		actIOS := doReq(rig.devH, http.MethodGet, contract.PathCallsActive, "100.64.10.11:51111", rig.iphone.Credentials.APIToken, nil)
		actFold := doReq(rig.devH, http.MethodGet, contract.PathCallsActive, "100.64.10.12:51112", rig.fold.Credentials.APIToken, nil)
		if actIOS.Code != http.StatusOK || actFold.Code != http.StatusOK {
			t.Fatalf("active calls failed: ios=%d fold=%d", actIOS.Code, actFold.Code)
		}
		var active contract.ActiveCallsResponse
		_ = json.Unmarshal(actIOS.Body.Bytes(), &active)
		if len(active.Calls) != 1 || active.Calls[0].State != contract.StateRinging {
			t.Fatalf("expected 1 ringing call, got %+v", active.Calls)
		}
		callID := active.Calls[0].CallID

		// Simultaneous answer over Tailscale HTTPS from both phones.
		ansPath := contract.CallPath(contract.PathCallAnswer, callID)
		var wg sync.WaitGroup
		wg.Add(2)
		var resIOS, resFold *httptest.ResponseRecorder
		start := make(chan struct{})
		go func() {
			defer wg.Done()
			<-start
			resIOS = doReq(rig.devH, http.MethodPost, ansPath, "100.64.10.11:51113", rig.iphone.Credentials.APIToken, nil)
		}()
		go func() {
			defer wg.Done()
			<-start
			resFold = doReq(rig.devH, http.MethodPost, ansPath, "100.64.10.12:51114", rig.fold.Credentials.APIToken, nil)
		}()
		close(start)
		wg.Wait()
		rig.eng.PushWait()

		wins := 0
		conflicts := 0
		var winnerSIP string
		var joinExt string
		if resIOS.Code == http.StatusOK {
			wins++
			var ar contract.AnswerResponse
			_ = json.Unmarshal(resIOS.Body.Bytes(), &ar)
			winnerSIP = rig.iphone.SIP.Username
			joinExt = ar.Join.Extension
		} else if resIOS.Code == http.StatusConflict {
			conflicts++
		}
		if resFold.Code == http.StatusOK {
			wins++
			var ar contract.AnswerResponse
			_ = json.Unmarshal(resFold.Body.Bytes(), &ar)
			winnerSIP = rig.fold.SIP.Username
			joinExt = ar.Join.Extension
		} else if resFold.Code == http.StatusConflict {
			conflicts++
		}
		if wins != 1 || conflicts != 1 {
			t.Fatalf("simultaneous answer race must yield 1 win + 1 conflict, got ios=%d fold=%d", resIOS.Code, resFold.Code)
		}
		if rig.apns.countKind(contract.PushCallEnded) != 0 {
			t.Fatalf("iOS must never receive call.ended APNs VoIP pushes, got %d", rig.apns.countKind(contract.PushCallEnded))
		}

		// Winner joins SIP leg and bridges cleanly.
		rig.joinDeviceLeg("dev-race-1", winnerSIP, joinExt, "opus")
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "dev-race-1"},
			Cause:       contract.CauseNormalClearing,
		})
	})

	t.Run("EitherPhoneAnsweringClearsOther", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)

		// 1. iPhone answers -> Fold clears promptly and receives FCM call.ended.
		rig.triggerInbound("trunk-either-1", "+31612345678")
		rig.eng.PushWait()
		call1 := rig.mustActiveCallID(t, "100.64.10.11:51200", rig.iphone.Credentials.APIToken)

		ans1 := doReq(rig.devH, http.MethodPost, contract.CallPath(contract.PathCallAnswer, call1), "100.64.10.11:51201", rig.iphone.Credentials.APIToken, nil)
		if ans1.Code != http.StatusOK {
			t.Fatalf("iPhone answer failed: %d", ans1.Code)
		}
		rig.eng.PushWait()
		if rig.fcm.countKind(contract.PushCallEnded) != 1 {
			t.Fatalf("expected Fold to get 1 FCM call.ended push when iPhone answered, got %d", rig.fcm.countKind(contract.PushCallEnded))
		}
		foldViewRec := doReq(rig.devH, http.MethodGet, contract.CallPath(contract.PathCall, call1), "100.64.10.12:51202", rig.fold.Credentials.APIToken, nil)
		var foldView contract.CallView
		_ = json.Unmarshal(foldViewRec.Body.Bytes(), &foldView)
		if foldView.Device != contract.DeviceAnsweredElsewhere {
			t.Fatalf("Fold view device = %s, want answered_elsewhere", foldView.Device)
		}
		var ar1 contract.AnswerResponse
		_ = json.Unmarshal(ans1.Body.Bytes(), &ar1)
		rig.joinDeviceLeg("dev-either-1", rig.iphone.SIP.Username, ar1.Join.Extension, "g722")
		rig.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Application: contract.StasisApp, Channel: &ari.Channel{ID: "dev-either-1"}, Cause: contract.CauseNormalClearing})

		// 2. Fold answers -> iPhone clears via API/SSE (zero APNs call.ended push).
		rig.triggerInbound("trunk-either-2", "+31201234567")
		rig.eng.PushWait()
		call2 := rig.mustActiveCallID(t, "100.64.10.12:51203", rig.fold.Credentials.APIToken)

		ans2 := doReq(rig.devH, http.MethodPost, contract.CallPath(contract.PathCallAnswer, call2), "100.64.10.12:51204", rig.fold.Credentials.APIToken, nil)
		if ans2.Code != http.StatusOK {
			t.Fatalf("Fold answer failed: %d", ans2.Code)
		}
		rig.eng.PushWait()
		if rig.apns.countKind(contract.PushCallEnded) != 0 {
			t.Fatalf("iPhone must never receive APNs call.ended push, got %d", rig.apns.countKind(contract.PushCallEnded))
		}
		iosViewRec := doReq(rig.devH, http.MethodGet, contract.CallPath(contract.PathCall, call2), "100.64.10.11:51205", rig.iphone.Credentials.APIToken, nil)
		var iosView contract.CallView
		_ = json.Unmarshal(iosViewRec.Body.Bytes(), &iosView)
		if iosView.Device != contract.DeviceAnsweredElsewhere {
			t.Fatalf("iPhone view device = %s, want answered_elsewhere", iosView.Device)
		}
	})

	t.Run("CallerCancelAndRingTimeout", func(t *testing.T) {
		// 1. Caller cancels before answer (long ring timeout so slow CI fsyncs never race it).
		cancelRig := newStep7Rig(t, 60*time.Second)
		cancelRig.triggerInbound("trunk-cancel-1", "+31612345678")
		cancelRig.eng.PushWait()
		cancelID := cancelRig.mustActiveCallID(t, "100.64.10.11:51300", cancelRig.iphone.Credentials.APIToken)

		cancelRig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "trunk-cancel-1"},
			Cause:       contract.CauseNormalClearing,
		})
		cancelRig.eng.PushWait()

		var cv contract.CallView
		_ = json.Unmarshal(doReq(cancelRig.devH, http.MethodGet, contract.CallPath(contract.PathCall, cancelID), "100.64.10.11:51301", cancelRig.iphone.Credentials.APIToken, nil).Body.Bytes(), &cv)
		if cv.State != contract.StateEnded || cv.EndReason != contract.EndCallerCancelled || cv.Device != contract.DeviceCleared {
			t.Fatalf("caller cancel view unexpected: %+v", cv)
		}

		// 2. Ring timeout (no phone answers -> Q.850 cause 19).
		timeoutRig := newStep7Rig(t, 150*time.Millisecond)
		timeoutRig.triggerInbound("trunk-timeout-1", "+31201234567")
		deadline := time.Now().Add(5 * time.Second)
		for time.Now().Before(deadline) {
			if cause, ok := timeoutRig.ari.hangupCause("trunk-timeout-1"); ok {
				if cause != contract.CauseNoAnswer {
					t.Fatalf("timeout trunk hangup cause = %d, want %d", cause, contract.CauseNoAnswer)
				}
				return
			}
			time.Sleep(15 * time.Millisecond)
		}
		t.Fatal("ring timeout did not hang up trunk channel")
	})

	t.Run("OutboundFromEachPhoneAndBusyNoAnswer", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)

		place := func(dev contract.EnrollResponse, remoteAddr, key, to string) *httptest.ResponseRecorder {
			req := httptest.NewRequest(http.MethodPost, contract.PathCalls, strings.NewReader(`{"to":"`+to+`"}`))
			req.RemoteAddr = remoteAddr
			req.Header.Set("Authorization", "Bearer "+dev.Credentials.APIToken)
			req.Header.Set(contract.HeaderIdempotencyKey, key)
			rec := httptest.NewRecorder()
			rig.devH.ServeHTTP(rec, req)
			return rec
		}

		// Blocked numbers refused before dialing (112, 0900, +49).
		for i, bad := range []string{"112", "09001234", "+4930123456"} {
			rec := place(rig.iphone, "100.64.10.11:51400", fmt.Sprintf("00000000-0000-4000-8000-00000000000%d", i+1), bad)
			if rec.Code != http.StatusUnprocessableEntity {
				t.Fatalf("expected 422 for blocked number %s, got %d", bad, rec.Code)
			}
		}

		// 1. Outbound from iPhone Duo -> connects and completes.
		recIOS := place(rig.iphone, "100.64.10.11:51401", "11111111-1111-4111-8111-111111111111", "0612345678")
		if recIOS.Code != http.StatusCreated {
			t.Fatalf("iPhone outbound failed: %d %s", recIOS.Code, recIOS.Body.String())
		}
		var outIOS contract.PlaceCallResponse
		_ = json.Unmarshal(recIOS.Body.Bytes(), &outIOS)
		rig.joinDeviceLeg("dev-out-ios", rig.iphone.SIP.Username, outIOS.Join.Extension, "g722")
		if len(rig.ari.originated) != 1 || rig.ari.originated[0].Endpoint != "PJSIP/+31612345678@"+testPixelAccount {
			t.Fatalf("expected Pixel dial PJSIP/+31612345678@%s, got %+v", testPixelAccount, rig.ari.originated)
		}
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "StasisStart",
			Application: contract.StasisApp,
			Args:        []string{"outbound", string(outIOS.Call.CallID)},
			Channel:     &ari.Channel{ID: "trunk-out-1", Name: "PJSIP/" + testPixelAccount + "-0001", State: "Up"},
		})
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "dev-out-ios"},
			Cause:       contract.CauseNormalClearing,
		})

		// 2. Outbound from Galaxy Z Fold8 -> remote busy (cause 17 -> remote_busy).
		recFold := place(rig.fold, "100.64.10.12:51402", "22222222-2222-4222-8222-222222222222", "+31201234567")
		if recFold.Code != http.StatusCreated {
			t.Fatalf("Fold outbound failed: %d %s", recFold.Code, recFold.Body.String())
		}
		var outFold contract.PlaceCallResponse
		_ = json.Unmarshal(recFold.Body.Bytes(), &outFold)
		rig.joinDeviceLeg("dev-out-fold", rig.fold.SIP.Username, outFold.Join.Extension, "opus")
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "trunk-out-2"},
			Cause:       contract.CauseUserBusy,
		})
		var foldBusy contract.CallView
		_ = json.Unmarshal(doReq(rig.devH, http.MethodGet, contract.CallPath(contract.PathCall, outFold.Call.CallID), "100.64.10.12:51403", rig.fold.Credentials.APIToken, nil).Body.Bytes(), &foldBusy)
		if foldBusy.EndReason != contract.EndRemoteBusy {
			t.Fatalf("outbound busy end_reason = %s, want remote_busy", foldBusy.EndReason)
		}

		// 3. Outbound no-answer (cause 19 -> timeout).
		recNoAns := place(rig.fold, "100.64.10.12:51404", "33333333-3333-4333-8333-333333333333", "0031301234567")
		if recNoAns.Code != http.StatusCreated {
			t.Fatalf("Fold no-answer outbound failed: %d %s", recNoAns.Code, recNoAns.Body.String())
		}
		var outNoAns contract.PlaceCallResponse
		_ = json.Unmarshal(recNoAns.Body.Bytes(), &outNoAns)
		rig.joinDeviceLeg("dev-out-noans", rig.fold.SIP.Username, outNoAns.Join.Extension, "g722")
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "trunk-out-3"},
			Cause:       contract.CauseNoAnswer,
		})
		var noAnsView contract.CallView
		_ = json.Unmarshal(doReq(rig.devH, http.MethodGet, contract.CallPath(contract.PathCall, outNoAns.Call.CallID), "100.64.10.12:51405", rig.fold.Credentials.APIToken, nil).Body.Bytes(), &noAnsView)
		if noAnsView.EndReason != contract.EndTimeout {
			t.Fatalf("outbound no-answer end_reason = %s, want timeout", noAnsView.EndReason)
		}

		// 4. Inbound busy (one phone declines -> other keeps ringing; both decline -> Q.850 cause 17).
		rig.triggerInbound("trunk-decline-1", "+31612345678")
		rig.eng.PushWait()
		decID := rig.mustActiveCallID(t, "100.64.10.11:51406", rig.iphone.Credentials.APIToken)
		doReq(rig.devH, http.MethodPost, contract.CallPath(contract.PathCallDecline, decID), "100.64.10.11:51407", rig.iphone.Credentials.APIToken, nil)
		if _, hungUp := rig.ari.hangupCause("trunk-decline-1"); hungUp {
			t.Fatal("single phone decline must NOT hang up trunk while other phone is ringing")
		}
		doReq(rig.devH, http.MethodPost, contract.CallPath(contract.PathCallDecline, decID), "100.64.10.12:51408", rig.fold.Credentials.APIToken, nil)
		if cause, ok := rig.ari.hangupCause("trunk-decline-1"); !ok || cause != contract.CauseUserBusy {
			t.Fatalf("all-declined trunk hangup cause = %d (ok=%v), want %d", cause, ok, contract.CauseUserBusy)
		}
	})

	t.Run("RestartRecoveryPreservesStateAndAcceptsNewCalls", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)
		pinBefore := rig.tlsMat.SPKIPin

		// Leave an inbound call ringing when container restarts.
		rig.triggerInbound("trunk-pre-reboot", "+31612345678")
		rig.eng.PushWait()
		orphanID := rig.mustActiveCallID(t, "100.64.10.11:51500", rig.iphone.Credentials.APIToken)

		// Simulate LXC container restart: close engine, reload TLS + store + engine from disk.
		rig.eng.Close()
		rig.eng = nil
		reloadedTLS, err := tlsutil.LoadOrCreate(filepath.Join(rig.dir, "state"), []string{"10.42.0.40"})
		if err != nil {
			t.Fatal(err)
		}
		if reloadedTLS.SPKIPin != pinBefore {
			t.Fatalf("SPKI pin changed across restart: %s -> %s", pinBefore, reloadedTLS.SPKIPin)
		}
		rig.tlsMat = reloadedTLS
		rig.startEngine(t, 60*time.Second)

		// Existing Tailscale device tokens survive restart, orphan call reconciled to service_restart.
		recSelf := doReq(rig.devH, http.MethodGet, contract.PathDeviceSelf, "100.64.10.11:51501", rig.iphone.Credentials.APIToken, nil)
		if recSelf.Code != http.StatusOK {
			t.Fatalf("enrolled device auth failed after restart: %d", recSelf.Code)
		}
		var orphanView contract.CallView
		_ = json.Unmarshal(doReq(rig.devH, http.MethodGet, contract.CallPath(contract.PathCall, orphanID), "100.64.10.11:51502", rig.iphone.Credentials.APIToken, nil).Body.Bytes(), &orphanView)
		if orphanView.State != contract.StateEnded || orphanView.EndReason != contract.EndServiceRestart {
			t.Fatalf("orphan call after restart = %+v, want ended/service_restart", orphanView)
		}

		// New inbound call works immediately after restart.
		rig.triggerInbound("trunk-post-reboot", "+31201234567")
		rig.eng.PushWait()
		var activeAfter contract.ActiveCallsResponse
		_ = json.Unmarshal(doReq(rig.devH, http.MethodGet, contract.PathCallsActive, "100.64.10.12:51503", rig.fold.Credentials.APIToken, nil).Body.Bytes(), &activeAfter)
		if len(activeAfter.Calls) != 1 || activeAfter.Calls[0].State != contract.StateRinging {
			t.Fatalf("expected new ringing call after restart, got %+v", activeAfter.Calls)
		}
	})

	t.Run("CodecLoggingLatencyAndZeroNumberLeaks", func(t *testing.T) {
		rig := newStep7Rig(t, 60*time.Second)

		rig.triggerInbound("trunk-codec-1", "+31612345678")
		rig.eng.PushWait()
		callID := rig.mustActiveCallID(t, "100.64.10.11:51600", rig.iphone.Credentials.APIToken)
		ans := doReq(rig.devH, http.MethodPost, contract.CallPath(contract.PathCallAnswer, callID), "100.64.10.11:51601", rig.iphone.Credentials.APIToken, nil)
		var ar contract.AnswerResponse
		_ = json.Unmarshal(ans.Body.Bytes(), &ar)
		rig.joinDeviceLeg("dev-codec-1", rig.iphone.SIP.Username, ar.Join.Extension, "g722")
		rig.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:        "ChannelDestroyed",
			Application: contract.StasisApp,
			Channel:     &ari.Channel{ID: "dev-codec-1"},
			Cause:       contract.CauseNormalClearing,
		})

		// "call connected" is logged by a background goroutine once the
		// codec query returns (within its 3 s timeout); state writes no
		// longer hold the event handler long enough to hide that.
		logText := rig.logs.waitFor(`"msg":"call connected"`, 5*time.Second)
		// Zero raw phone numbers in logs.
		for _, leaked := range []string{"+31612345678", "0612345678", "612345678"} {
			if strings.Contains(logText, leaked) {
				t.Fatalf("log leaked raw phone number %q:\n%s", leaked, logText)
			}
		}

		// Structured JSON logs must carry both 'inbound call ringing' and 'call connected' with per-leg codecs.
		var sawRinging, sawConnected bool
		for _, line := range strings.Split(strings.TrimSpace(logText), "\n") {
			var obj map[string]any
			if err := json.Unmarshal([]byte(line), &obj); err != nil {
				continue
			}
			switch obj["msg"] {
			case "inbound call ringing":
				if obj["call_id"] == string(callID) && obj["carrier_codec"] == "unknown" && obj["time"] != "" {
					sawRinging = true
				}
			case "call connected":
				if obj["call_id"] == string(callID) &&
					obj["bridge_technology"] == "native_rtp" &&
					obj["trunk_native"] == "(g722)" &&
					obj["trunk_read"] == "g722" &&
					obj["trunk_write"] == "g722" &&
					obj["device_native"] == "(g722)" &&
					obj["device_read"] == "g722" &&
					obj["device_write"] == "g722" &&
					obj["carrier_codec"] == "unknown" &&
					obj["time"] != "" {
					sawConnected = true
				}
			}
		}
		if !sawRinging || !sawConnected {
			t.Fatalf("expected structured ringing and connected codec logs (sawRinging=%v sawConnected=%v):\n%s", sawRinging, sawConnected, logText)
		}
	})
}
