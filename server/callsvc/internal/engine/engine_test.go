package engine

import (
	"bytes"
	"context"
	"fmt"
	"log/slog"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// ---------------------------------------------------------------------------
// Fakes for ARI & Push

type fakeARI struct {
	mu           sync.Mutex
	ringed       []string
	answered     []string
	hangups      map[string]int
	bridges      map[string][]string
	destroyedBr  []string
	originated   []ari.OriginateParams
	channels     map[string]ari.Channel
	appChannels  []string
	appBridges   []string
	reloads      []string
	originateErr error
	nextBridge   int
	// mediaLate refuses this many bridge adds that hold a receptionist
	// media channel with 422, as Asterisk does until the channel entered
	// Stasis; mediaAdds counts the adds that held one.
	mediaLate int
	mediaAdds int
}

func newFakeARI() *fakeARI {
	return &fakeARI{
		hangups:  make(map[string]int),
		bridges:  make(map[string][]string),
		channels: make(map[string]ari.Channel),
	}
}

func (f *fakeARI) RingChannel(_ context.Context, id string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.ringed = append(f.ringed, id)
	return nil
}

func (f *fakeARI) AnswerChannel(_ context.Context, id string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.answered = append(f.answered, id)
	return nil
}

func (f *fakeARI) HangupChannel(_ context.Context, id string, cause int) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.hangups[id] = cause
	delete(f.channels, id)
	return nil
}

func (f *fakeARI) OriginateChannel(_ context.Context, p ari.OriginateParams) (*ari.Channel, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.originated = append(f.originated, p)
	if f.originateErr != nil {
		return nil, f.originateErr
	}
	ch := ari.Channel{
		ID:   p.ChannelID,
		Name: p.Endpoint + "-0001",
		ChannelVars: map[string]string{
			"CHANNEL(audionativeformat)": "g722",
			"CHANNEL(audioreadformat)":   "g722",
			"CHANNEL(audiowriteformat)":  "g722",
		},
	}
	f.channels[ch.ID] = ch
	return &ch, nil
}

func (f *fakeARI) GetChannelVariables(_ context.Context, id string, _ ...string) (map[string]string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if ch, ok := f.channels[id]; ok {
		return ch.ChannelVars, nil
	}
	return nil, ari.ErrNotFound
}

func (f *fakeARI) ListChannels(_ context.Context) ([]ari.Channel, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]ari.Channel, 0, len(f.channels))
	for _, ch := range f.channels {
		out = append(out, ch)
	}
	return out, nil
}

func (f *fakeARI) CreateBridge(_ context.Context, bridgeType string) (*ari.Bridge, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.nextBridge++
	id := fmt.Sprintf("br-%d", f.nextBridge)
	f.bridges[id] = nil
	return &ari.Bridge{ID: id, BridgeType: bridgeType}, nil
}

func (f *fakeARI) GetBridge(_ context.Context, id string) (*ari.Bridge, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	channels, ok := f.bridges[id]
	if !ok {
		return nil, ari.ErrNotFound
	}
	return &ari.Bridge{ID: id, Technology: "native_rtp", Channels: slices.Clone(channels)}, nil
}

func (f *fakeARI) AddChannelsToBridge(_ context.Context, bridgeID string, channelIDs ...string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if slices.ContainsFunc(channelIDs, store.IsAssistantChannelID) {
		f.mediaAdds++
		if f.mediaLate > 0 {
			f.mediaLate--
			return &ari.StatusError{Method: "POST", Path: "/ari/bridges/" + bridgeID + "/addChannel", Code: 422}
		}
	}
	f.bridges[bridgeID] = append(f.bridges[bridgeID], channelIDs...)
	return nil
}

func (f *fakeARI) DestroyBridge(_ context.Context, bridgeID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	delete(f.bridges, bridgeID)
	f.destroyedBr = append(f.destroyedBr, bridgeID)
	return nil
}

func (f *fakeARI) ListBridges(_ context.Context) ([]ari.Bridge, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]ari.Bridge, 0, len(f.bridges))
	for id, chs := range f.bridges {
		out = append(out, ari.Bridge{ID: id, Channels: chs})
	}
	return out, nil
}

func (f *fakeARI) GetApplication(_ context.Context, app string) (*ari.Application, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return &ari.Application{
		Name:       app,
		ChannelIDs: append([]string(nil), f.appChannels...),
		BridgeIDs:  append([]string(nil), f.appBridges...),
	}, nil
}

func (f *fakeARI) ReloadModule(_ context.Context, mod string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.reloads = append(f.reloads, mod)
	return nil
}

func (f *fakeARI) hangupCause(id string) (int, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	c, ok := f.hangups[id]
	return c, ok
}

type sentPush struct {
	target contract.PushTarget
	msg    contract.PushMessage
}

type fakePushSender struct {
	provider contract.PushProvider
	mu       sync.Mutex
	sent     []sentPush
	nextErr  error
}

func (f *fakePushSender) Provider() contract.PushProvider { return f.provider }

func (f *fakePushSender) Send(_ context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, sentPush{target: target, msg: msg})
	if f.nextErr != nil {
		err := f.nextErr
		f.nextErr = nil
		return err
	}
	return nil
}

// reset forgets the pushes sent so far.
func (f *fakePushSender) reset() {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = nil
}

func (f *fakePushSender) Sent() []sentPush {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]sentPush, len(f.sent))
	copy(out, f.sent)
	return out
}

type testHarness struct {
	t      *testing.T
	dir    string
	sipOut string
	ari    *fakeARI
	apns   *fakePushSender
	fcm    *fakePushSender
	mobile *mobileFixture
	logs   *bytes.Buffer
	eng    *Engine
}

func newTestHarness(t *testing.T, cfgMod func(*Config)) *testHarness {
	t.Helper()
	dir := t.TempDir()
	sipOut := filepath.Join(dir, "mobile_endpoints.conf")
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	fa := newFakeARI()
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	mob := &mobileFixture{}
	var logBuf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logBuf, &slog.HandlerOptions{Level: slog.LevelInfo}))

	cfg := Config{
		Mobile:              mob,
		Version:             "test",
		APIBaseURL:          "https://10.42.0.40:8443",
		SPKIPin:             strings.Repeat("A", 43),
		RingTimeout:         200 * time.Millisecond,
		JoinTimeout:         200 * time.Millisecond,
		OutboundJoinTimeout: 200 * time.Millisecond,
		OutboundDialTimeout: 200 * time.Millisecond,
		Logger:              logger,
	}
	if cfgMod != nil {
		cfgMod(&cfg)
	}
	if custom, ok := cfg.Mobile.(*mobileFixture); ok {
		mob = custom
	}
	eng := New(cfg, fs, st, fa, []contract.PushSender{apns, fcm}, &sipconf.Writer{Path: sipOut},
		push.WithBackoff([]time.Duration{5 * time.Millisecond}))
	eng.OnARIConnect(context.Background())

	t.Cleanup(func() { eng.Close() })
	return &testHarness{
		t:      t,
		dir:    dir,
		sipOut: sipOut,
		ari:    fa,
		apns:   apns,
		fcm:    fcm,
		mobile: mob,
		logs:   &logBuf,
		eng:    eng,
	}
}

func (h *testHarness) enrollDevice(name string, platform contract.Platform) contract.EnrollResponse {
	h.t.Helper()
	codeResp, apiErr := h.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: name})
	if apiErr != nil {
		h.t.Fatalf("CreateEnrollmentCode: %v", apiErr)
	}
	var pushReg *contract.PushRegistration
	if platform == contract.PlatformIOS {
		pushReg = &contract.PushRegistration{
			Provider:    contract.PushAPNsVoIP,
			Token:       strings.Repeat("a1", 32),
			Environment: contract.APNsProduction,
		}
	} else {
		pushReg = &contract.PushRegistration{
			Provider: contract.PushFCM,
			Token:    "fcm-token-" + strings.ReplaceAll(name, " ", "-"),
		}
	}
	resp, apiErr := h.eng.Enroll(context.Background(), "10.42.0.50", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   platform,
		DeviceName: name,
		AppVersion: "0.1.0",
		Push:       pushReg,
	})
	if apiErr != nil {
		h.t.Fatalf("Enroll %s: %v", name, apiErr)
	}
	return resp
}

func (h *testHarness) simulateInbound(trunkID, callerNum string) {
	h.t.Helper()
	account := "pixel-" + strings.Repeat("a", 32)
	peer, local := "192.168.10.5:32000", "192.168.10.2:5061"
	if h.eng.cfg.Mobile != nil {
		if a := h.eng.cfg.Mobile.Account(); a != "" {
			account = a
		}
		if line, ok := h.eng.cfg.Mobile.Admit(); ok {
			account, peer, local = line.Account, line.Peer, line.Local
		}
	}
	ch := ari.Channel{
		ID:       trunkID,
		Name:     "PJSIP/" + account + "-0001",
		Dialplan: ari.DialplanCEP{Context: "from-link-gateway", Exten: "link-incoming"},
		ChannelVars: map[string]string{
			"LINK_PEER":                  peer,
			"LINK_LOCAL":                 local,
			"LINK_CALLER":                callerNum,
			"LINK_CALLER_COUNT":          "1",
			"CHANNEL(audionativeformat)": "g722",
			"CHANNEL(audioreadformat)":   "g722",
			"CHANNEL(audiowriteformat)":  "g722",
		},
	}
	h.ari.mu.Lock()
	h.ari.channels[trunkID] = ch
	h.ari.mu.Unlock()
	h.eng.HandleARIEvent(context.Background(), ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"pixel"},
		Channel:     &ch,
	})
}

func (h *testHarness) simulateJoin(devChanID string, devID contract.DeviceID, exten string) {
	h.t.Helper()
	ch := ari.Channel{
		ID:       devChanID,
		Name:     "PJSIP/" + contract.SIPUsername(devID) + "-0002",
		Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: exten},
		ChannelVars: map[string]string{
			"CHANNEL(audionativeformat)": "g722",
			"CHANNEL(audioreadformat)":   "g722",
			"CHANNEL(audiowriteformat)":  "g722",
		},
	}
	h.ari.mu.Lock()
	h.ari.channels[devChanID] = ch
	h.ari.mu.Unlock()
	h.eng.HandleARIEvent(context.Background(), ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"join"},
		Channel:     &ch,
	})
}

// ---------------------------------------------------------------------------
// Tests

func TestSimultaneousAnswersFirstWinsAtomically(t *testing.T) {
	h := newTestHarness(t, func(c *Config) {
		c.RingTimeout = 5 * time.Second
		c.JoinTimeout = 5 * time.Second
	})

	ios := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	android := h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)

	iosStream, unsubIOS := h.eng.SSE().Subscribe(ios.Device.DeviceID)
	defer unsubIOS()
	andStream, unsubAnd := h.eng.SSE().Subscribe(android.Device.DeviceID)
	defer unsubAnd()

	h.simulateInbound("trunk-race-1", "+31612345678")
	h.eng.PushWait()

	// Trunk must be held ringing (180), NEVER answered early!
	if len(h.ari.ringed) != 1 || h.ari.ringed[0] != "trunk-race-1" {
		t.Fatalf("expected RingChannel on trunk-race-1, got %v", h.ari.ringed)
	}
	if len(h.ari.answered) != 0 {
		t.Fatalf("trunk answered early: %v", h.ari.answered)
	}

	// Both devices received call.incoming pushes with one shared call_id.
	apnsPushes := h.apns.Sent()
	fcmPushes := h.fcm.Sent()
	if len(apnsPushes) != 1 || len(fcmPushes) != 1 {
		t.Fatalf("expected 1 APNs and 1 FCM push, got %d and %d", len(apnsPushes), len(fcmPushes))
	}
	callID := apnsPushes[0].msg.CallID
	if fcmPushes[0].msg.CallID != callID {
		t.Fatalf("devices got different call IDs: %s vs %s", callID, fcmPushes[0].msg.CallID)
	}

	// Race simultaneous answers from both phones (plus extra concurrent retries).
	type result struct {
		dev  contract.DeviceID
		resp contract.AnswerResponse
		err  *APIError
	}
	devices := []contract.DeviceID{ios.Device.DeviceID, android.Device.DeviceID}
	resCh := make(chan result, len(devices))
	start := make(chan struct{})
	var wg sync.WaitGroup
	for _, dev := range devices {
		d := dev
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			resp, err := h.eng.AnswerCall(context.Background(), d, callID)
			resCh <- result{dev: d, resp: resp, err: err}
		}()
	}
	close(start)
	wg.Wait()
	close(resCh)

	var winner result
	winners := 0
	losers := 0
	for r := range resCh {
		if r.err == nil {
			winners++
			winner = r
			if fe := r.resp.Call.Validate(); fe != nil {
				t.Errorf("winner CallView invalid: %v", fe)
			}
			if r.resp.Join == nil {
				t.Errorf("winner missing join instructions")
			}
		} else if r.err.Code == contract.ErrAnsweredElsewhere {
			losers++
		} else {
			t.Errorf("unexpected error from losing device: %v", r.err)
		}
	}
	if winners != 1 || losers != 1 {
		t.Fatalf("expected exactly 1 winner and 1 answered_elsewhere loser, got %d winners, %d losers", winners, losers)
	}
	h.eng.PushWait()

	// Idempotent repeat of AnswerCall by winner returns identical join token.
	repeat, err := h.eng.AnswerCall(context.Background(), winner.dev, callID)
	if err != nil {
		t.Fatalf("repeat answer from winner failed: %v", err)
	}
	if repeat.Join == nil || repeat.Join.Extension != winner.resp.Join.Extension {
		t.Fatalf("repeat answer changed join extension: %+v vs %+v", repeat.Join, winner.resp.Join)
	}

	// APNs must NEVER receive call.ended, even if iOS lost.
	for _, p := range h.apns.Sent() {
		if p.msg.Kind == contract.PushCallEnded {
			t.Fatal("APNs must never receive call.ended push")
		}
	}
	// If iOS won, Android must receive call.ended(answered_elsewhere) over FCM.
	if winner.dev == ios.Device.DeviceID {
		gotEnded := false
		for _, p := range h.fcm.Sent() {
			if p.msg.Kind == contract.PushCallEnded && p.msg.Reason == contract.PushAnsweredElsewhere {
				gotEnded = true
			}
		}
		if !gotEnded {
			t.Fatal("Android loser did not receive FCM call.ended(answered_elsewhere)")
		}
	}

	// Verify SSE delivered answered_elsewhere to the losing device.
	loserStream := andStream
	if winner.dev == android.Device.DeviceID {
		loserStream = iosStream
	}
	sawElsewhere := false
	drainDeadline := time.After(500 * time.Millisecond)
	for !sawElsewhere {
		select {
		case ev := <-loserStream:
			if ev.Type == contract.EventCall && strings.Contains(string(ev.Data), `"answered_elsewhere"`) {
				sawElsewhere = true
			}
		case <-drainDeadline:
			t.Fatal("loser did not receive SSE answered_elsewhere event")
		}
	}

	// Unauthorized device trying to join with winner's token must be hung up (cause 21).
	loserID := android.Device.DeviceID
	if winner.dev == android.Device.DeviceID {
		loserID = ios.Device.DeviceID
	}
	h.simulateJoin("dev-spoof-1", loserID, winner.resp.Join.Extension)
	if h.ari.hangups["dev-spoof-1"] != contract.CauseCallRejected {
		t.Fatalf("expected cause 21 on spoofed join leg, got %v", h.ari.hangups)
	}

	// Winner joins with its token -> both legs answered & bridged!
	h.simulateJoin("dev-win-1", winner.dev, winner.resp.Join.Extension)
	v, getErr := h.eng.GetCall(winner.dev, callID)
	if getErr != nil || v.State != contract.StateConnected || v.AnsweredAt == nil {
		t.Fatalf("expected connected call, got %+v err=%v", v, getErr)
	}
	if fe := v.Validate(); fe != nil {
		t.Fatalf("connected CallView invalid: %v", fe)
	}

	// Reusing the one-time join token must be rejected with cause 21.
	h.simulateJoin("dev-reuse-1", winner.dev, winner.resp.Join.Extension)
	if h.ari.hangups["dev-reuse-1"] != contract.CauseCallRejected {
		t.Fatalf("expected cause 21 on reused join token, got %v", h.ari.hangups)
	}

	// Winner repeating Answer while connected gets 200 without join.
	connAns, err := h.eng.AnswerCall(context.Background(), winner.dev, callID)
	if err != nil || connAns.Join != nil {
		t.Fatalf("connected repeat answer: resp=%+v err=%v", connAns, err)
	}

	// Device hangs up -> bridge destroyed, trunk hung up with cause 16, call completed.
	h.eng.HandleARIEvent(context.Background(), ari.Event{
		Type:    "ChannelDestroyed",
		Channel: &ari.Channel{ID: "dev-win-1"},
		Cause:   16,
	})
	vEnd, _ := h.eng.GetCall(winner.dev, callID)
	if vEnd.State != contract.StateEnded || vEnd.EndReason != contract.EndCompleted {
		t.Fatalf("expected completed call, got %+v", vEnd)
	}
	if h.ari.hangups["trunk-race-1"] != contract.CauseNormalClearing {
		t.Fatalf("expected trunk hangup cause 16, got %v", h.ari.hangups)
	}
	if len(h.ari.destroyedBr) != 1 {
		t.Fatalf("expected bridge destroyed, got %v", h.ari.destroyedBr)
	}

	// Verify ZERO raw phone numbers or secrets leaked in logs.
	logText := h.logs.String()
	for _, secret := range []string{
		"+31612345678", "612345678",
		ios.Credentials.APIToken, ios.Credentials.SIPPassword,
		android.Credentials.APIToken, android.Credentials.SIPPassword,
		winner.resp.Join.Extension,
	} {
		if strings.Contains(logText, secret) {
			t.Fatalf("sensitive value %q leaked into logs:\n%s", secret, logText)
		}
	}
	if !strings.Contains(logText, "+31*******78") || !strings.Contains(logText, "carrier_codec") {
		t.Fatalf("expected redacted number and codec logging in logs:\n%s", logText)
	}
}

func TestDeclineOnOnePhoneKeepsOtherRingingThenAllDeclinedEndsCall(t *testing.T) {
	h := newTestHarness(t, func(c *Config) { c.RingTimeout = 5 * time.Second })
	ios := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	android := h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)

	h.simulateInbound("trunk-dec-1", "+31201234567")
	h.eng.PushWait()
	callID := h.apns.Sent()[0].msg.CallID

	// iPhone declines -> call stays ringing for Android; trunk NOT hung up.
	d1, err := h.eng.DeclineCall(context.Background(), ios.Device.DeviceID, callID)
	if err != nil {
		t.Fatalf("DeclineCall iOS: %v", err)
	}
	if d1.Call.State != contract.StateRinging || d1.Call.Device != contract.DeviceDeclined {
		t.Fatalf("unexpected decline view: %+v", d1.Call)
	}
	if _, hung := h.ari.hangups["trunk-dec-1"]; hung {
		t.Fatal("trunk must stay ringing when one phone still rings")
	}

	// Declining twice on iOS is idempotent.
	d1b, err := h.eng.DeclineCall(context.Background(), ios.Device.DeviceID, callID)
	if err != nil || d1b.Call.Version != d1.Call.Version {
		t.Fatalf("idempotent decline failed: %+v err=%v", d1b, err)
	}

	// Answering after declining is 409 call_declined.
	if _, err := h.eng.AnswerCall(context.Background(), ios.Device.DeviceID, callID); err == nil || err.Code != contract.ErrCallDeclined {
		t.Fatalf("expected call_declined, got %v", err)
	}

	// Android also declines -> call ends declined with Q.850 cause 17 (busy).
	d2, err := h.eng.DeclineCall(context.Background(), android.Device.DeviceID, callID)
	if err != nil {
		t.Fatalf("DeclineCall Android: %v", err)
	}
	if d2.Call.State != contract.StateEnded || d2.Call.EndReason != contract.EndDeclined {
		t.Fatalf("expected ended/declined, got %+v", d2.Call)
	}
	if h.ari.hangups["trunk-dec-1"] != contract.CauseUserBusy {
		t.Fatalf("expected trunk hangup cause 17, got %v", h.ari.hangups)
	}
}

func TestDuplicateEventsCallerCancelAndTimeout(t *testing.T) {
	h := newTestHarness(t, func(c *Config) {
		c.RingTimeout = 60 * time.Millisecond
	})
	ios := h.enrollDevice("iPhone Duo", contract.PlatformIOS)
	android := h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)

	// 1. Duplicate StasisStart -> single call, single push per device.
	h.simulateInbound("trunk-dup-1", "restricted")
	h.simulateInbound("trunk-dup-1", "restricted")
	h.eng.PushWait()
	if len(h.apns.Sent()) != 1 || len(h.fcm.Sent()) != 1 {
		t.Fatalf("duplicate StasisStart caused duplicate pushes: apns=%d fcm=%d", len(h.apns.Sent()), len(h.fcm.Sent()))
	}
	call1 := h.apns.Sent()[0].msg.CallID
	v, _ := h.eng.GetCall(ios.Device.DeviceID, call1)
	if v.Remote.Presentation != contract.PresentationRestricted || v.Remote.Number != "" {
		t.Fatalf("expected restricted caller presentation, got %+v", v.Remote)
	}

	// Caller cancels + duplicate ChannelDestroyed/StasisEnd events.
	h.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: "trunk-dup-1"}})
	h.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-dup-1"}, Cause: 16})
	h.eng.PushWait()

	v1, _ := h.eng.GetCall(android.Device.DeviceID, call1)
	if v1.State != contract.StateEnded || v1.EndReason != contract.EndCallerCancelled || v1.Device != contract.DeviceCleared {
		t.Fatalf("unexpected caller_cancelled view: %+v", v1)
	}
	// Exactly one FCM call.ended(caller_cancelled); zero APNs call.ended.
	fcmEnded := 0
	for _, p := range h.fcm.Sent() {
		if p.msg.CallID == call1 && p.msg.Kind == contract.PushCallEnded && p.msg.Reason == contract.PushEndReason(contract.EndCallerCancelled) {
			fcmEnded++
		}
	}
	if fcmEnded != 1 {
		t.Fatalf("expected exactly 1 FCM caller_cancelled push, got %d", fcmEnded)
	}

	// 2. Ring timeout -> ends with timeout (cause 19) + FCM call.ended(timeout).
	h.simulateInbound("trunk-to-1", "+31612345678")
	time.Sleep(150 * time.Millisecond)
	h.eng.PushWait()

	if c, ok := h.ari.hangupCause("trunk-to-1"); !ok || c != contract.CauseNoAnswer {
		t.Fatalf("expected cause 19 on ring timeout, got %d (ok=%v)", c, ok)
	}
	foundTimeoutPush := false
	for _, p := range h.fcm.Sent() {
		if p.msg.Kind == contract.PushCallEnded && p.msg.Reason == contract.PushEndReason(contract.EndTimeout) {
			foundTimeoutPush = true
		}
	}
	if !foundTimeoutPush {
		t.Fatal("expected FCM call.ended(timeout) push")
	}
}

func TestOutboundJoinRechecksStoredTarget(t *testing.T) {
	allowed, other := "+31612345678", "+32470123456"
	if contract.ActiveDialingProfile() == contract.BEGeneric {
		allowed, other = other, allowed
	}
	for _, target := range []string{other, "112", allowed + ";user=phone"} {
		h := newTestHarness(t, nil)
		dev := h.enrollDevice("Test phone", contract.PlatformIOS)
		resp, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: allowed})
		if err != nil {
			t.Fatal(err)
		}
		// A valid join token must not authorize an old or corrupted destination.
		h.eng.mu.Lock()
		h.eng.state.Calls[resp.Call.CallID].Remote.Number = target
		h.eng.mu.Unlock()
		h.simulateJoin("dev-out-stale", dev.Device.DeviceID, resp.Join.Extension)
		call, err := h.eng.GetCall(dev.Device.DeviceID, resp.Call.CallID)
		if err != nil || call.State != contract.StateEnded || len(h.ari.originated) != 0 {
			t.Fatal("joined a call with a disallowed stored target")
		}
	}
}

func TestOutboundValidationIdempotencyRateLimitsAndCallFlow(t *testing.T) {
	h := newTestHarness(t, func(c *Config) {
		c.OutboundJoinTimeout = 5 * time.Second
		c.OutboundDialTimeout = 5 * time.Second
	})
	dev := h.enrollDevice("iPhone Duo", contract.PlatformIOS)

	// Blocked numbers return 422 with exact policy codes AND count towards rate limit.
	blocked := []struct {
		to   string
		want contract.ErrorCode
	}{
		{"112", contract.ErrNumberEmergency},
		{"09001234", contract.ErrNumberPremium},
		{"+4930123456", contract.ErrNumberInternational},
		{"*21#", contract.ErrNumberNotAllowed},
	}
	for _, tc := range blocked {
		_, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: tc.to})
		if err == nil || err.Code != tc.want {
			t.Fatalf("PlaceCall(%q) = %v, want %s", tc.to, err, tc.want)
		}
	}

	// 5th call in 1 minute (valid Dutch number) succeeds!
	key := string(contract.NewCallID())
	resp, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, key, contract.PlaceCallRequest{To: "06 1234 5678"})
	if err != nil {
		t.Fatalf("PlaceCall valid: %v", err)
	}
	if resp.Call.Remote.Number != "+31612345678" || resp.Call.State != contract.StatePending || resp.Call.Device != contract.DeviceOriginator {
		t.Fatalf("unexpected PlaceCallResponse: %+v", resp)
	}
	if fe := resp.Call.Validate(); fe != nil {
		t.Fatalf("outbound CallView invalid: %v", fe)
	}

	// Retry with same Idempotency-Key & body returns original 201 (even though call is active & limit hit!).
	retryResp, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, key, contract.PlaceCallRequest{To: "06 1234 5678"})
	if err != nil || retryResp.Call.CallID != resp.Call.CallID || retryResp.Join.Extension != resp.Join.Extension {
		t.Fatalf("idempotent retry failed: %+v err=%v", retryResp, err)
	}

	// Same Idempotency-Key with different number -> 422 idempotency_key_reused.
	if _, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, key, contract.PlaceCallRequest{To: "0201234567"}); err == nil || err.Code != contract.ErrIdempotencyKeyReused {
		t.Fatalf("expected idempotency_key_reused, got %v", err)
	}

	// 6th distinct attempt in 1 minute -> 429 rate_limited!
	if _, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); err == nil || err.Code != contract.ErrRateLimited || err.RetryAfter < 1 {
		t.Fatalf("expected rate_limited on 6th outbound/min, got %v", err)
	}

	// Device joins outbound call -> originates PJSIP/+31612345678@pixel-... -> remote answers -> bridged!
	h.simulateJoin("dev-out-1", dev.Device.DeviceID, resp.Join.Extension)
	wantEndpoint := "PJSIP/+31612345678@" + h.mobile.Account()
	if len(h.ari.originated) != 1 || h.ari.originated[0].Endpoint != wantEndpoint {
		t.Fatalf("unexpected originate params: %+v", h.ari.originated)
	}
	if got := h.ari.originated[0].CallerID; got != "" {
		t.Fatalf("outbound trunk caller ID = %q, want empty", got)
	}
	vDial, _ := h.eng.GetCall(dev.Device.DeviceID, resp.Call.CallID)
	if got := h.ari.originated[0].Formats; !slices.Equal(got, []string{"opus", "ulaw", "alaw"}) {
		t.Fatalf("outbound trunk formats = %v, want opus/ulaw/alaw", got)
	}
	if vDial.State != contract.StateDialing {
		t.Fatalf("expected dialing, got %s", vDial.State)
	}

	// Remote answers -> StasisStart(outbound, callID) -> connected!
	trunkCh := ari.Channel{ID: h.ari.originated[0].ChannelID, Name: "PJSIP/" + h.mobile.Account() + "-out"}
	h.eng.HandleARIEvent(context.Background(), ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"outbound", string(resp.Call.CallID)},
		Channel:     &trunkCh,
	})
	vConn, _ := h.eng.GetCall(dev.Device.DeviceID, resp.Call.CallID)
	if vConn.State != contract.StateConnected {
		t.Fatalf("expected connected outbound call, got %+v", vConn)
	}

	// Hangup via API ends call and is idempotent on repeat.
	hu1, err := h.eng.HangupCall(context.Background(), dev.Device.DeviceID, resp.Call.CallID)
	if err != nil || hu1.Call.State != contract.StateEnded || hu1.Call.EndReason != contract.EndCompleted {
		t.Fatalf("HangupCall: %+v err=%v", hu1, err)
	}
	hu2, err := h.eng.HangupCall(context.Background(), dev.Device.DeviceID, resp.Call.CallID)
	if err != nil || hu2.Call.State != contract.StateEnded {
		t.Fatalf("repeat HangupCall: %+v err=%v", hu2, err)
	}
}

func TestEnrollmentRotationRevocationAndRestartReconciliation(t *testing.T) {
	dir := t.TempDir()
	stateDir := filepath.Join(dir, "state")
	sipOut := filepath.Join(dir, "mobile_endpoints.conf")

	fs1, st1, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	fa1 := newFakeARI()
	apns1 := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm1 := &fakePushSender{provider: contract.PushFCM}

	mob1 := &mobileFixture{}
	eng1 := New(Config{
		Mobile:      mob1,
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("B", 43),
		RingTimeout: 5 * time.Second,
		JoinTimeout: 5 * time.Second,
	}, fs1, st1, fa1, []contract.PushSender{apns1, fcm1}, &sipconf.Writer{Path: sipOut})
	eng1.OnARIConnect(context.Background())

	// Enrollment code consumed even on validation failure.
	code1, _ := eng1.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Bad"})
	_, apiErr := eng1.Enroll(context.Background(), "10.42.0.10", contract.EnrollRequest{
		Code:       code1.Code,
		Platform:   "windows", // invalid platform
		DeviceName: "Bad",
		AppVersion: "0.1",
	})
	if apiErr == nil || apiErr.Code != contract.ErrInvalidField {
		t.Fatalf("expected invalid_field, got %v", apiErr)
	}
	// Reusing the same code now gives enrollment_code_invalid!
	_, apiErr = eng1.Enroll(context.Background(), "10.42.0.10", contract.EnrollRequest{
		Code:       code1.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone",
		AppVersion: "0.1",
	})
	if apiErr == nil || apiErr.Code != contract.ErrEnrollmentCodeInvalid {
		t.Fatalf("expected enrollment_code_invalid after consumption, got %v", apiErr)
	}

	// Valid enroll + independent token rotation.
	code2, _ := eng1.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
	enr, apiErr := eng1.Enroll(context.Background(), "10.42.0.10", contract.EnrollRequest{
		Code:       code2.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "0.1",
		Push: &contract.PushRegistration{
			Provider:    contract.PushAPNsVoIP,
			Token:       strings.Repeat("cc", 32),
			Environment: contract.APNsProduction,
		},
	})
	if apiErr != nil {
		t.Fatalf("Enroll: %v", apiErr)
	}

	rot, apiErr := eng1.RotateCredentials(context.Background(), enr.Device.DeviceID, contract.RotateRequest{APIToken: true})
	if apiErr != nil || rot.Credentials.APIToken == "" || rot.Credentials.SIPPassword != "" {
		t.Fatalf("Rotate API token only: %+v err=%v", rot, apiErr)
	}
	// Old API token stops working at once; new token works.
	if _, err := eng1.AuthenticateDevice("10.42.0.10", enr.Credentials.APIToken); err == nil || err.Code != contract.ErrUnauthorized {
		t.Fatalf("old token should be rejected, got %v", err)
	}
	if _, err := eng1.AuthenticateDevice("10.42.0.10", rot.Credentials.APIToken); err != nil {
		t.Fatalf("new token should authenticate: %v", err)
	}

	// Simulate an active connected call AND an orphan channel, then restart the Engine!
	offer := mob1.offer("trunk-live", "+31612345678")
	trunkCh := *offer.Channel
	fa1.channels["trunk-live"] = trunkCh
	eng1.HandleARIEvent(context.Background(), offer)
	eng1.PushWait()
	callID := apns1.Sent()[0].msg.CallID
	ans, _ := eng1.AnswerCall(context.Background(), enr.Device.DeviceID, callID)
	devCh := ari.Channel{ID: "dev-live", Name: "PJSIP/" + contract.SIPUsername(enr.Device.DeviceID) + "-1", Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension}}
	fa1.channels["dev-live"] = devCh
	eng1.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Application: contract.StasisApp, Args: []string{"join"}, Channel: &devCh})
	eng1.Close()

	// Restart: reopen state dir with a fresh Engine and a fresh fakeARI preserving the live call + adding an orphan channel.
	fs2, st2, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	fa2 := newFakeARI()
	fa2.channels["trunk-live"] = trunkCh
	fa2.channels["dev-live"] = devCh
	fa2.bridges["br-1"] = []string{"trunk-live", "dev-live"}
	fa2.appChannels = []string{"trunk-live", "dev-live", "orphan-chan-99"}

	eng2 := New(Config{
		Mobile:     &mobileFixture{},
		APIBaseURL: "https://10.42.0.40:8443",
		SPKIPin:    strings.Repeat("B", 43),
	}, fs2, st2, fa2, []contract.PushSender{apns1, fcm1}, &sipconf.Writer{Path: sipOut})
	defer eng2.Close()

	// Before ARI reconnects, answer/outbound would return 503, device auth still works!
	if _, err := eng2.AuthenticateDevice("10.42.0.10", rot.Credentials.APIToken); err != nil {
		t.Fatalf("token failed after restart: %v", err)
	}
	if h := eng2.AdminHealth(); h.Status != "degraded" || h.ARIConnected {
		t.Fatalf("expected degraded before ARI connect, got %+v", h)
	}

	// Reconnect ARI: Pixel calls are not adopted (ended with service_restart); orphan channel hung up!
	eng2.OnARIConnect(context.Background())
	if v, err := eng2.GetCall(enr.Device.DeviceID, callID); err != nil || v.State != contract.StateEnded || v.EndReason != contract.EndServiceRestart {
		t.Fatalf("expected ended/service_restart call after restart, got %+v err=%v", v, err)
	}
	if fa2.hangups["orphan-chan-99"] != contract.CauseTemporaryFailure {
		t.Fatalf("expected orphan channel hung up with cause 41, got %v", fa2.hangups)
	}
}

func TestEdgeCasesJoinTimeoutBusyNoDevicesARIUnavailableAndRestartRinging(t *testing.T) {
	// 1. No push-ready devices -> EndNoDevices (cause 20).
	h := newTestHarness(t, func(c *Config) {
		c.RingTimeout = 5 * time.Second
		c.JoinTimeout = 50 * time.Millisecond
		c.OutboundJoinTimeout = 50 * time.Millisecond
	})
	h.simulateInbound("trunk-nodev", "+31612345678")
	if c, ok := h.ari.hangupCause("trunk-nodev"); !ok || c != contract.CauseSubscriberAbsent {
		t.Fatalf("expected cause 20 for no_devices, got %d (ok=%v)", c, ok)
	}

	// 2. JoinTimeout after answer -> EndAnswerFailed (cause 19); second inbound while active -> EndLineBusy (cause 17).
	android := h.enrollDevice("Galaxy Z Fold8", contract.PlatformAndroid)
	h.simulateInbound("trunk-jto", "+31612345678")
	h.eng.PushWait()
	callID := h.fcm.Sent()[0].msg.CallID

	// Second inbound while first is ringing -> line_busy (cause 17).
	h.simulateInbound("trunk-busy2", "+31201234567")
	if c, ok := h.ari.hangupCause("trunk-busy2"); !ok || c != contract.CauseUserBusy {
		t.Fatalf("expected cause 17 for line_busy, got %d (ok=%v)", c, ok)
	}

	// Outbound while active -> 409 line_busy.
	if _, err := h.eng.PlaceCall(context.Background(), android.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); err == nil || err.Code != contract.ErrLineBusy {
		t.Fatalf("expected line_busy, got %v", err)
	}

	// Answer but never join -> JoinTimeout fires -> answer_failed (cause 19).
	if _, err := h.eng.AnswerCall(context.Background(), android.Device.DeviceID, callID); err != nil {
		t.Fatal(err)
	}
	time.Sleep(120 * time.Millisecond)
	v, _ := h.eng.GetCall(android.Device.DeviceID, callID)
	if v.State != contract.StateEnded || v.EndReason != contract.EndAnswerFailed {
		t.Fatalf("expected answer_failed, got %+v", v)
	}
	if c, ok := h.ari.hangupCause("trunk-jto"); !ok || c != contract.CauseNoAnswer {
		t.Fatalf("expected cause 19 on answer_failed, got %d (ok=%v)", c, ok)
	}

	// 3. OutboundJoinTimeout -> setup_failed.
	outResp, err := h.eng.PlaceCall(context.Background(), android.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(120 * time.Millisecond)
	vOut, _ := h.eng.GetCall(android.Device.DeviceID, outResp.Call.CallID)
	if vOut.State != contract.StateEnded || vOut.EndReason != contract.EndSetupFailed {
		t.Fatalf("expected setup_failed, got %+v", vOut)
	}

	// 4. Outbound remote busy (cause 17 -> remote_busy).
	outBusy, err := h.eng.PlaceCall(context.Background(), android.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if err != nil {
		t.Fatal(err)
	}
	h.simulateJoin("dev-ob-1", android.Device.DeviceID, outBusy.Join.Extension)
	trunkID := h.ari.originated[len(h.ari.originated)-1].ChannelID
	h.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunkID}, Cause: contract.CauseUserBusy})
	vBusy, _ := h.eng.GetCall(android.Device.DeviceID, outBusy.Call.CallID)
	if vBusy.State != contract.StateEnded || vBusy.EndReason != contract.EndRemoteBusy {
		t.Fatalf("expected remote_busy, got %+v", vBusy)
	}

	// 5. ARI disconnect -> answer and PlaceCall return 503 service_unavailable.
	h.simulateInbound("trunk-ari-down", "+31612345678")
	h.eng.PushWait()
	callDown := h.fcm.Sent()[len(h.fcm.Sent())-1].msg.CallID
	h.eng.OnARIDisconnect()

	if _, err := h.eng.AnswerCall(context.Background(), android.Device.DeviceID, callDown); err == nil || err.Code != contract.ErrServiceUnavailable {
		t.Fatalf("expected service_unavailable on answer while ARI down, got %v", err)
	}
	if _, err := h.eng.PlaceCall(context.Background(), android.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); err == nil || err.Code != contract.ErrServiceUnavailable {
		t.Fatalf("expected service_unavailable on PlaceCall while ARI down, got %v", err)
	}

	// 6. ARI reconnect reconciles unfinished ringing call -> service_restart (cause 41) + FCM call.ended(service_restart).
	h.eng.OnARIConnect(context.Background())
	h.eng.PushWait()
	vRestart, _ := h.eng.GetCall(android.Device.DeviceID, callDown)
	if vRestart.State != contract.StateEnded || vRestart.EndReason != contract.EndServiceRestart {
		t.Fatalf("expected service_restart on reconnect, got %+v", vRestart)
	}
	if c, ok := h.ari.hangupCause("trunk-ari-down"); !ok || c != contract.CauseTemporaryFailure {
		t.Fatalf("expected cause 41 on service_restart, got %d (ok=%v)", c, ok)
	}
	gotRestartPush := false
	for _, p := range h.fcm.Sent() {
		if p.msg.CallID == callDown && p.msg.Kind == contract.PushCallEnded && p.msg.Reason == contract.PushEndReason(contract.EndServiceRestart) {
			gotRestartPush = true
		}
	}
	if !gotRestartPush {
		t.Fatal("expected FCM call.ended(service_restart) push")
	}

	// 7. Every one of those ends wrote a history entry, including the calls
	// that were created ended (no_devices, line_busy) and the restart.
	hist := h.eng.ListHistory(android.Device.DeviceID, contract.HistoryQuery{Limit: contract.MaxHistoryLimit})
	if hist.NextBefore != "" {
		t.Fatalf("unexpected second history page")
	}
	type want struct {
		outcome contract.HistoryOutcome
		device  contract.DeviceCallState
		handled bool
	}
	wantByReason := map[contract.EndReason]want{
		contract.EndNoDevices:      {contract.OutcomeMissed, "", false}, // before the Fold enrolled
		contract.EndLineBusy:       {contract.OutcomeMissed, "", false}, // never rang anyone
		contract.EndAnswerFailed:   {contract.OutcomeMissed, contract.DeviceAnswered, true},
		contract.EndSetupFailed:    {contract.OutcomeNotConnected, contract.DeviceOriginator, true},
		contract.EndRemoteBusy:     {contract.OutcomeNotConnected, contract.DeviceOriginator, true},
		contract.EndServiceRestart: {contract.OutcomeMissed, contract.DeviceCleared, false},
	}
	if len(hist.Entries) != len(wantByReason) {
		t.Fatalf("history has %d entries, want %d: %+v", len(hist.Entries), len(wantByReason), hist.Entries)
	}
	for _, e := range hist.Entries {
		if fe := e.Validate(); fe != nil {
			t.Fatalf("history entry %+v invalid: %v", e, fe)
		}
		w, ok := wantByReason[e.EndReason]
		if !ok {
			t.Fatalf("unexpected history entry %+v", e)
		}
		delete(wantByReason, e.EndReason)
		if e.Outcome != w.outcome || e.Device != w.device || (e.HandledBy != nil) != w.handled {
			t.Fatalf("history entry for %s: %+v", e.EndReason, e)
		}
		if w.handled && (e.HandledBy.DeviceID != android.Device.DeviceID || e.HandledBy.Name != "Galaxy Z Fold8") {
			t.Fatalf("history entry for %s handled by %+v", e.EndReason, e.HandledBy)
		}
	}
	restarted := false
	for _, e := range hist.Entries {
		restarted = restarted || (e.CallID == callDown && e.EndReason == contract.EndServiceRestart)
	}
	if !restarted {
		t.Fatal("the call ended by reconciliation has no service_restart history entry")
	}
}

// TestHistoryBackfillsEndedCallsOnStart: calls that ended before the service
// kept a history (still in the 24 h call records) get an entry on start.
func TestHistoryBackfillsEndedCallsOnStart(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Second)
	devID := contract.NewDeviceID()
	st.Devices[devID] = &store.Device{ID: devID, Name: "iPhone Duo", Platform: contract.PlatformIOS, Enabled: true, CreatedAt: now}
	ended := now.Add(-time.Minute)
	callID := contract.NewCallID()
	st.Calls[callID] = &store.Call{
		ID: callID, Version: 3, Direction: contract.DirectionOutbound, State: contract.StateEnded,
		EndReason: contract.EndRemoteBusy, Remote: contract.RemoteParty{Number: "+31612345678", Presentation: contract.PresentationAllowed},
		OwnerDeviceID: devID, Devices: map[contract.DeviceID]contract.DeviceCallState{devID: contract.DeviceOriginator},
		PushedDevices: []contract.DeviceID{}, CreatedAt: now.Add(-2 * time.Minute), EndedAt: &ended,
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	fs2, st2, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	eng := New(Config{APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("D", 43)}, fs2, st2, newFakeARI(), nil, nil)
	defer eng.Close()
	hist := eng.ListHistory(contract.NewDeviceID(), contract.HistoryQuery{Limit: 10})
	if len(hist.Entries) != 1 {
		t.Fatalf("backfilled history: %+v", hist)
	}
	e := hist.Entries[0]
	if e.CallID != callID || e.Outcome != contract.OutcomeNotConnected || e.Device != "" ||
		e.HandledBy == nil || e.HandledBy.Name != "iPhone Duo" || e.Validate() != nil {
		t.Fatalf("backfilled entry: %+v", e)
	}
}

func TestEnrollRateLimitsAndDeviceLimit(t *testing.T) {
	h := newTestHarness(t, nil)

	// 5 failed enrolls from same source IP -> 6th gets 429 rate_limited even with a valid code.
	for i := 0; i < 5; i++ {
		_, err := h.eng.Enroll(context.Background(), "10.42.0.99", contract.EnrollRequest{
			Code:       "AAAA-BBBB-CCCC",
			Platform:   contract.PlatformIOS,
			DeviceName: "Bad",
			AppVersion: "0.1",
		})
		if err == nil || err.Code != contract.ErrEnrollmentCodeInvalid {
			t.Fatalf("attempt %d: expected enrollment_code_invalid, got %v", i+1, err)
		}
	}
	validCode, _ := h.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Legit"})
	if _, err := h.eng.Enroll(context.Background(), "10.42.0.99", contract.EnrollRequest{
		Code:       validCode.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "Legit",
		AppVersion: "0.1",
	}); err == nil || err.Code != contract.ErrRateLimited {
		t.Fatalf("expected rate_limited after 5 source failures, got %v", err)
	}

	// Enroll 8 devices from a clean IP; 9th gets 409 device_limit_reached.
	for i := 0; i < contract.MaxEnabledDevices; i++ {
		h.enrollDevice(fmt.Sprintf("Phone %d", i+1), contract.PlatformIOS)
	}
	extraCode, _ := h.eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Phone 9"})
	if _, err := h.eng.Enroll(context.Background(), "10.42.0.50", contract.EnrollRequest{
		Code:       extraCode.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "Phone 9",
		AppVersion: "0.1",
	}); err == nil || err.Code != contract.ErrDeviceLimit {
		t.Fatalf("expected device_limit_reached on 9th device, got %v", err)
	}
}

func TestFailedOriginateNeverLeaksDialedNumberInLogs(t *testing.T) {
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	var logBuf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logBuf, &slog.HandlerOptions{Level: slog.LevelInfo}))

	// Real ari.HTTPClient pointing at an unreachable loopback port so OriginateChannel
	// fails inside net/http.Client.Do (where Go's *url.Error contains the full query string).
	testARIPass := contract.NewSIPPassword()
	realARI, err := ari.NewHTTPClient(ari.Config{
		BaseURL:  "http://127.0.0.1:1",
		Username: "link-callsvc",
		Password: testARIPass,
		App:      contract.StasisApp,
		Logger:   logger,
	})
	if err != nil {
		t.Fatal(err)
	}

	eng := New(Config{
		Mobile:     &mobileFixture{},
		Version:    "test",
		APIBaseURL: "https://10.42.0.40:8443",
		SPKIPin:    strings.Repeat("D", 43),
		Logger:     logger,
	}, fs, st, realARI, nil, &sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	defer eng.Close()
	eng.OnARIConnect(context.Background())

	codeResp, _ := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
	dev, apiErr := eng.Enroll(context.Background(), "10.42.0.50", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "0.1.0",
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}

	outResp, apiErr := eng.PlaceCall(context.Background(), dev.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{
		To: "+31612345678",
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}

	// Trigger join -> startOutboundDial -> realARI.OriginateChannel fails (connection refused).
	eng.HandleARIEvent(context.Background(), ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"join"},
		Channel: &ari.Channel{
			ID:       "dev-join-err-1",
			Name:     "PJSIP/" + contract.SIPUsername(dev.Device.DeviceID) + "-0001",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: outResp.Join.Extension},
		},
	})

	v, _ := eng.GetCall(dev.Device.DeviceID, outResp.Call.CallID)
	if v.State != contract.StateEnded || v.EndReason != contract.EndSetupFailed {
		t.Fatalf("expected setup_failed after failed originate, got %+v", v)
	}

	logText := logBuf.String()
	for _, leak := range []string{"0612345678", "+31612345678", "612345678", testARIPass} {
		if strings.Contains(logText, leak) {
			t.Fatalf("failed originate leaked %q into logs:\n%s", leak, logText)
		}
	}
}

func TestAuthRateLimitDoesNotLockOutValidSharedIPDevice(t *testing.T) {
	h := newTestHarness(t, nil)
	good := h.enrollDevice("Good Phone", contract.PlatformIOS)
	const sharedIP = "10.42.1.50"

	// Missing token returns 401 without burning the source IP failure bucket.
	for i := 0; i < 25; i++ {
		if _, err := h.eng.AuthenticateDevice(sharedIP, ""); err == nil || err.Code != contract.ErrUnauthorized {
			t.Fatalf("missing token #%d: got %v, want unauthorized", i, err)
		}
	}

	// 25 bad tokens trigger 429 for bad tokens from sharedIP.
	var sawRateLimit bool
	for i := 0; i < 25; i++ {
		_, err := h.eng.AuthenticateDevice(sharedIP, "lnkd_invalid_token_value")
		if err != nil && err.Code == contract.ErrRateLimited {
			sawRateLimit = true
		}
	}
	if !sawRateLimit {
		t.Fatal("expected bad tokens to hit rate_limited")
	}

	// A valid device behind the same SNAT IP must still authenticate immediately.
	if dev, err := h.eng.AuthenticateDevice(sharedIP, good.Credentials.APIToken); err != nil || dev.ID != good.Device.DeviceID {
		t.Fatalf("valid token behind rate-limited IP failed: dev=%v err=%v", dev, err)
	}
}

func TestPlaceCallMalformedIdempotencyKeyReturnsInvalidField(t *testing.T) {
	h := newTestHarness(t, nil)
	dev := h.enrollDevice("Phone", contract.PlatformIOS)
	_, err := h.eng.PlaceCall(context.Background(), dev.Device.DeviceID, "not-a-uuid", contract.PlaceCallRequest{To: "+31612345678"})
	if err == nil || err.Code != contract.ErrInvalidField || err.Field != contract.HeaderIdempotencyKey {
		t.Fatalf("got %+v, want invalid_field on Idempotency-Key", err)
	}
}

func TestSlowSSEConsumerIsDisconnectedOnOverflow(t *testing.T) {
	hub := NewSSEHub()
	devID := contract.NewDeviceID()
	ch, unsub := hub.Subscribe(devID)
	defer unsub()

	for i := 0; i < 40; i++ {
		hub.Publish(devID, contract.EventCall, map[string]int{"n": i})
	}
	closed := false
	for {
		if _, ok := <-ch; !ok {
			closed = true
			break
		}
	}
	if !closed {
		t.Fatal("expected slow SSE subscriber channel to close on overflow")
	}
}

func TestAdminHealthRequiresMatchingPushSender(t *testing.T) {
	h := newTestHarness(t, nil)
	enrollTwoPhones(t, h.eng)
	for _, tc := range []struct {
		name    string
		senders []contract.PushSender
		ready   int
		status  string
	}{
		{"both", []contract.PushSender{h.apns, h.fcm}, 2, "ok"},
		{"only ios", []contract.PushSender{h.apns}, 1, "degraded"},
		{"only android", []contract.PushSender{h.fcm}, 1, "degraded"},
		{"none", nil, 0, "degraded"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, st, err := store.Open(h.eng.store.Dir())
			if err != nil {
				t.Fatal(err)
			}
			e := New(h.eng.cfg, nil, st, newFakeARI(), tc.senders, nil)
			defer e.Close()
			e.OnARIConnect(context.Background())
			health := e.AdminHealth()
			if health.EnabledDevices != 2 || health.PushReady != tc.ready || health.Status != tc.status {
				t.Fatalf("health with %s: %+v", tc.name, health)
			}
			if len(h.apns.Sent())+len(h.fcm.Sent()) != 0 {
				t.Fatal("health check sent a push")
			}
		})
	}
}
