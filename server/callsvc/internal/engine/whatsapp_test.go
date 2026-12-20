package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
)

const (
	waTestChatAnna  = contract.WhatsAppChatID("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718")
	waTestChatTexel = contract.WhatsAppChatID("wc_9a8b7c6d5e4f30211203a4b5c6d7e8f9")
	waTestMsg1      = contract.WhatsAppMessageID("wm_8e7d6c5b4a39281706f5e4d3c2b1a090")
	waTestMsg2      = contract.WhatsAppMessageID("wm_0f5e4d3c2b1a09988776655aa4433221")
	waTestMsg3      = contract.WhatsAppMessageID("wm_11223344556677889900aabbccddeeff")
	waTestEpoch1    = "3f9a1c0e7b2d4a68"
	waTestEpoch2    = "a0b1c2d3e4f50617"
)

type waLogBuf struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *waLogBuf) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *waLogBuf) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

type waClock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *waClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *waClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

type fakeWABridge struct {
	mu         sync.Mutex
	statusFn   func(context.Context) (contract.WhatsAppStatus, error)
	settingsFn func(context.Context, contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error)
	linkFn     func(context.Context) (contract.WhatsAppLinkCode, error)
	unlinkFn   func(context.Context, contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error)
	chatsFn    func(context.Context, contract.WhatsAppBridgePage) (contract.WhatsAppChatsResponse, error)
	chatFn     func(context.Context, contract.WhatsAppChatID) (contract.WhatsAppChatResponse, error)
	messagesFn func(context.Context, contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error)
	messageFn  func(context.Context, contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error)
	sendFn     func(context.Context, contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error)
	lookupSFn  func(context.Context, contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error)
	readFn     func(context.Context, contract.WhatsAppBridgeRead) (contract.WhatsAppChatResponse, error)
	typingFn   func(context.Context, contract.WhatsAppBridgeTyping) error
	searchFn   func(context.Context, contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, error)
	lookupFn   func(context.Context, contract.WhatsAppBridgeLookup) (contract.WhatsAppLookupResponse, error)
	changesFn  func(context.Context, contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error)
}

func (f *fakeWABridge) Status(ctx context.Context) (contract.WhatsAppStatus, error) {
	f.mu.Lock()
	fn := f.statusFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppStatus{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx)
}
func (f *fakeWABridge) Settings(ctx context.Context, r contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error) {
	f.mu.Lock()
	fn := f.settingsFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppStatus{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Link(ctx context.Context) (contract.WhatsAppLinkCode, error) {
	f.mu.Lock()
	fn := f.linkFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppLinkCode{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx)
}
func (f *fakeWABridge) Unlink(ctx context.Context, r contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error) {
	f.mu.Lock()
	fn := f.unlinkFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppUnlinkResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Chats(ctx context.Context, r contract.WhatsAppBridgePage) (contract.WhatsAppChatsResponse, error) {
	f.mu.Lock()
	fn := f.chatsFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppChatsResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Chat(ctx context.Context, id contract.WhatsAppChatID) (contract.WhatsAppChatResponse, error) {
	f.mu.Lock()
	fn := f.chatFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppChatResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, id)
}
func (f *fakeWABridge) Messages(ctx context.Context, r contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error) {
	f.mu.Lock()
	fn := f.messagesFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppMessagesResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Message(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error) {
	f.mu.Lock()
	fn := f.messageFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppMessageResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, id)
}
func (f *fakeWABridge) Photo(context.Context, contract.WhatsAppMessageID) (contract.WhatsAppPhoto, error) {
	return contract.WhatsAppPhoto{}, whatsapp.UnavailableError(30)
}

func (f *fakeWABridge) Send(ctx context.Context, r contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error) {
	f.mu.Lock()
	fn := f.sendFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppBridgeSent{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) SendLookup(ctx context.Context, r contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error) {
	f.mu.Lock()
	fn := f.lookupSFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppMessageResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Read(ctx context.Context, r contract.WhatsAppBridgeRead) (contract.WhatsAppChatResponse, error) {
	f.mu.Lock()
	fn := f.readFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppChatResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Typing(ctx context.Context, r contract.WhatsAppBridgeTyping) error {
	f.mu.Lock()
	fn := f.typingFn
	f.mu.Unlock()
	if fn == nil {
		return whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Search(ctx context.Context, r contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, error) {
	f.mu.Lock()
	fn := f.searchFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppSearchResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Lookup(ctx context.Context, r contract.WhatsAppBridgeLookup) (contract.WhatsAppLookupResponse, error) {
	f.mu.Lock()
	fn := f.lookupFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppLookupResponse{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}
func (f *fakeWABridge) Changes(ctx context.Context, r contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
	f.mu.Lock()
	fn := f.changesFn
	f.mu.Unlock()
	if fn == nil {
		return contract.WhatsAppBridgeChanges{}, whatsapp.UnavailableError(30)
	}
	return fn(ctx, r)
}

func waConnectedStatus(now time.Time) contract.WhatsAppStatus {
	linked := now.Add(-time.Hour)
	return contract.WhatsAppStatus{
		State:           contract.WhatsAppConnected,
		ReadReceipts:    true,
		Account:         &contract.WhatsAppAccount{NumberRedacted: contract.RedactNumber("+31612345678"), LinkedAt: linked, ShownAs: "Link server"},
		LastConnectedAt: &now,
		HistorySince:    &linked,
		UnreadChats:     1,
		UnreadMessages:  1,
		Limits:          contract.DefaultWhatsAppLimits,
	}
}

func waInboundMsg(id contract.WhatsAppMessageID, chatID contract.WhatsAppChatID, ver int64, created time.Time, text string) contract.WhatsAppMessage {
	return contract.WhatsAppMessage{
		MessageID: id,
		ChatID:    chatID,
		Version:   ver,
		Direction: contract.DirectionInbound,
		Kind:      contract.WhatsAppKindText,
		Text:      text,
		Status:    contract.WhatsAppReceived,
		CreatedAt: created,
	}
}

func waChat(chatID contract.WhatsAppChatID, ver int64, at time.Time, muted bool, last *contract.WhatsAppMessage) contract.WhatsAppChat {
	return contract.WhatsAppChat{
		ChatID:         chatID,
		Version:        ver,
		Kind:           contract.WhatsAppChatDirect,
		Name:           "Anna de Vries",
		Phone:          "+31612345678",
		Unread:         1,
		Muted:          muted,
		CanSend:        true,
		LastActivityAt: at,
		LastMessage:    last,
	}
}

func newWAEngineEnv(t *testing.T, stateDir string, clock *waClock, br whatsapp.Bridge, backoff []time.Duration) (*Engine, *fakePushSender, *fakePushSender, *waLogBuf) {
	t.Helper()
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	apns := &fakePushSender{provider: contract.PushAPNsVoIP}
	fcm := &fakePushSender{provider: contract.PushFCM}
	logs := &waLogBuf{}
	if len(backoff) == 0 {
		backoff = []time.Duration{5 * time.Millisecond}
	}
	eng := New(Config{
		Mobile:               &mobileFixture{},
		Version:              "test",
		APIBaseURL:           "https://10.42.0.40:8443",
		SPKIPin:              strings.Repeat("W", 43),
		Now:                  clock.Now,
		Logger:               slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelInfo})),
		WhatsApp:             br,
		WhatsAppChangesWait:  50 * time.Millisecond,
		WhatsAppBackoffBase:  15 * time.Millisecond,
		WhatsAppBackoffMax:   60 * time.Millisecond,
		WhatsAppUnlinkedPoll: 20 * time.Millisecond,
		WhatsAppLinkingPoll:  10 * time.Millisecond,
	}, fs, st, newFakeARI(), []contract.PushSender{apns, fcm}, &sipconf.Writer{Path: filepath.Join(t.TempDir(), "mobile.conf")},
		push.WithBackoff(backoff))
	eng.OnARIConnect(context.Background())
	return eng, apns, fcm, logs
}

func enrollWAPhone(t *testing.T, eng *Engine, name string, platform contract.Platform, reg *contract.PushRegistration) contract.EnrollResponse {
	t.Helper()
	code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: name})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	res, apiErr := eng.Enroll(context.Background(), "10.42.0.50", contract.EnrollRequest{
		Code:       code.Code,
		Platform:   platform,
		DeviceName: name,
		AppVersion: "1.7.0",
		Push:       reg,
	})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	return res
}

func waWaitUntil(t *testing.T, timeout time.Duration, desc string, cond func() bool) {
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

func TestWhatsAppPushOptInPersistenceAlertOnlyAndTokenRotation(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 10, 0, 0, 0, time.UTC)}
	eng, _, _, logs := newWAEngineEnv(t, stateDir, clock, nil, nil)

	voipTok := strings.Repeat("a1", 32)
	alertTok := strings.Repeat("b2", 32)
	fcmTok := "fcm-token-fold-1"

	iosNoAlert := enrollWAPhone(t, eng, "iPhone VoIP Only", contract.PlatformIOS, &contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: strings.Repeat("c3", 32), Environment: contract.APNsProduction, WhatsAppAlerts: true,
	})
	ios := enrollWAPhone(t, eng, "iPhone Duo", contract.PlatformIOS, &contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: voipTok, Environment: contract.APNsProduction, AlertToken: alertTok,
	})
	android := enrollWAPhone(t, eng, "Galaxy Z Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: fcmTok,
	})

	// Before opting in: zero WhatsApp push targets (existing devices stay opted out).
	eng.mu.RLock()
	targets := notifyTargets(eng.enabledDevicesLocked(), contract.PushWhatsAppReceived)
	eng.mu.RUnlock()
	if len(targets) != 0 {
		t.Fatalf("opted-out/voip-only targets = %+v, want none", targets)
	}

	// Flip ONLY whatsapp_alerts to true on both phones: must be detected as a change and persisted.
	clock.Advance(2 * time.Second)
	beforeView, _ := eng.GetDevice(ios.Device.DeviceID)
	afterView, apiErr := eng.RegisterPush(ios.Device.DeviceID, contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: voipTok, Environment: contract.APNsProduction, AlertToken: alertTok, WhatsAppAlerts: true,
	})
	if apiErr != nil || afterView.Push.UpdatedAt.Equal(*beforeView.Push.UpdatedAt) {
		t.Fatalf("iOS whatsapp_alerts opt-in not detected as change: %+v %v", afterView.Push, apiErr)
	}
	if _, apiErr := eng.RegisterPush(android.Device.DeviceID, contract.PushRegistration{
		Provider: contract.PushFCM, Token: fcmTok, WhatsAppAlerts: true,
	}); apiErr != nil {
		t.Fatal(apiErr)
	}

	// Re-registering identical values (including whatsapp_alerts: true) is a no-op.
	clock.Advance(5 * time.Second)
	statePath := filepath.Join(stateDir, "state.json")
	eng.Flush()
	infoBefore, _ := os.Stat(statePath)
	repeatView, apiErr := eng.RegisterPush(ios.Device.DeviceID, contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: voipTok, Environment: contract.APNsProduction, AlertToken: alertTok, WhatsAppAlerts: true,
	})
	if apiErr != nil || !repeatView.Push.UpdatedAt.Equal(*afterView.Push.UpdatedAt) {
		t.Fatalf("unchanged whatsapp_alerts rewrote updated_at: %+v", repeatView.Push)
	}
	eng.Flush()
	infoAfter, _ := os.Stat(statePath)
	if !os.SameFile(infoBefore, infoAfter) {
		t.Fatal("unchanged push registration rewrote state.json")
	}

	// Token rotation (api_token + push_key) preserves WhatsAppAlerts opt-in.
	if _, apiErr := eng.RotateCredentials(context.Background(), android.Device.DeviceID, contract.RotateRequest{APIToken: true, PushKey: true}); apiErr != nil {
		t.Fatal(apiErr)
	}

	// Targets now contain iOS alert target (NEVER VoIP) and Android FCM; iPhone without alert_token excluded.
	eng.mu.RLock()
	targets = notifyTargets(eng.enabledDevicesLocked(), contract.PushWhatsAppReceived)
	eng.mu.RUnlock()
	if len(targets) != 2 {
		t.Fatalf("targets = %+v, want 2", targets)
	}
	for _, tgt := range targets {
		if tgt.DeviceID == iosNoAlert.Device.DeviceID {
			t.Fatal("iPhone without alert_token targeted for whatsapp.received (must never use VoIP)")
		}
		if tgt.DeviceID == ios.Device.DeviceID && (!tgt.Alert || tgt.Token != alertTok) {
			t.Fatalf("iOS target must be alert token, got %+v", tgt)
		}
		if tgt.DeviceID == android.Device.DeviceID && (tgt.Alert || tgt.Token != fcmTok) {
			t.Fatalf("Android target mismatch: %+v", tgt)
		}
	}

	// Restart from disk: WhatsAppAlerts must survive persistence!
	eng.Close()
	eng2, _, _, _ := newWAEngineEnv(t, stateDir, clock, nil, nil)
	defer eng2.Close()
	eng2.mu.RLock()
	targets2 := notifyTargets(eng2.enabledDevicesLocked(), contract.PushWhatsAppReceived)
	eng2.mu.RUnlock()
	if len(targets2) != 2 {
		t.Fatalf("after restart targets = %+v, want 2", targets2)
	}

	// Invalidating iOS alert token clears alert token and removes it from WhatsApp targets without clearing VoIP token.
	eng2.handlePushTokenInvalid(ios.Device.DeviceID, alertTok)
	eng2.mu.RLock()
	targets3 := notifyTargets(eng2.enabledDevicesLocked(), contract.PushWhatsAppReceived)
	eng2.mu.RUnlock()
	if len(targets3) != 1 || targets3[0].DeviceID != android.Device.DeviceID {
		t.Fatalf("after alert token invalidation targets = %+v, want android only", targets3)
	}
	v, _ := eng2.GetDevice(ios.Device.DeviceID)
	if !v.Push.Registered || v.Push.AlertRegistered {
		t.Fatalf("iOS push status after alert invalidation: %+v", v.Push)
	}

	// Opting out on Android removes it immediately.
	if _, apiErr := eng2.RegisterPush(android.Device.DeviceID, contract.PushRegistration{
		Provider: contract.PushFCM, Token: fcmTok, WhatsAppAlerts: false,
	}); apiErr != nil {
		t.Fatal(apiErr)
	}
	eng2.mu.RLock()
	targets4 := notifyTargets(eng2.enabledDevicesLocked(), contract.PushWhatsAppReceived)
	eng2.mu.RUnlock()
	if len(targets4) != 0 {
		t.Fatalf("after opt-out targets = %+v, want none", targets4)
	}

	for _, secret := range []string{voipTok, alertTok, fcmTok} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("push token %q leaked into logs", secret)
		}
	}
}

func TestWhatsAppFanoutSSEHintsPushesThrottleAndCursorPersistence(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 10, 0, 0, 0, time.UTC)}

	cur0 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 10}.String()
	cur1 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 12}.String()
	cur2 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 13}.String()
	cur3 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 14}.String()

	type pollStep struct {
		resp contract.WhatsAppBridgeChanges
		err  error
	}
	stepCh := make(chan pollStep, 16)
	reqCh := make(chan contract.WhatsAppBridgeChangesRequest, 16)

	br := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			select {
			case reqCh <- req:
			default:
			}
			select {
			case <-ctx.Done():
				return contract.WhatsAppBridgeChanges{}, ctx.Err()
			case s := <-stepCh:
				return s.resp, s.err
			}
		},
	}

	eng, apns, fcm, logs := newWAEngineEnv(t, stateDir, clock, br, nil)
	defer eng.Close()

	alertTok := strings.Repeat("d4", 32)
	ios := enrollWAPhone(t, eng, "iPhone Duo", contract.PlatformIOS, &contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: strings.Repeat("a1", 32), Environment: contract.APNsProduction,
		AlertToken: alertTok, WhatsAppAlerts: true,
	})
	android := enrollWAPhone(t, eng, "Galaxy Z Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	optedOut := enrollWAPhone(t, eng, "Old Android", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-old", WhatsAppAlerts: false,
	})
	disabled := enrollWAPhone(t, eng, "Disabled Phone", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-disabled", WhatsAppAlerts: true,
	})
	off := false
	if _, apiErr := eng.AdminUpdateDevice(context.Background(), disabled.Device.DeviceID, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}

	sseCh, unsub := eng.SSE().Subscribe(android.Device.DeviceID)
	defer unsub()
	disabledSSE, unsubDis := eng.SSE().Subscribe(disabled.Device.DeviceID)
	defer unsubDis()

	// Step 0 (bootstrap, since == ""): even if bridge includes old message + notify,
	// bootstrap MUST send zero historical pushes and zero chat/message SSE floods!
	oldMsg := waInboundMsg(waTestMsg1, waTestChatAnna, 10, clock.Now().Add(-time.Minute), "CANARY-HISTORY-TEXT-0")
	oldChat := waChat(waTestChatAnna, 10, clock.Now().Add(-time.Minute), false, &oldMsg)
	stepCh <- pollStep{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{oldChat}, Messages: []contract.WhatsAppMessage{oldMsg},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: cur0,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg1},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   1,
	}}

	eng.StartWhatsAppLoop()

	req0 := <-reqCh
	if !req0.Fanout || req0.Since != "" || req0.WaitMS != 0 {
		t.Fatalf("bootstrap req = %+v, want since='' wait_ms=0", req0)
	}
	// Expect status SSE event on initial discovery, and cursor saved, zero pushes.
	ev0 := <-sseCh
	if ev0.Type != contract.EventWhatsApp {
		t.Fatalf("first event = %s, want whatsapp", ev0.Type)
	}
	var we0 contract.WhatsAppEvent
	_ = json.Unmarshal(ev0.Data, &we0)
	if we0.Kind != contract.WhatsAppEventStatus || we0.Status.State != contract.WhatsAppConnected {
		t.Fatalf("bootstrap SSE = %+v, want status connected", we0)
	}
	waWaitUntil(t, time.Second, "cursor cur0 persisted", func() bool { return eng.whatsAppCursor() == cur0 })
	eng.PushWait()
	if len(incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)) != 0 || len(incomingPushes(apns.Sent(), contract.PushWhatsAppReceived)) != 0 {
		t.Fatal("bootstrap sent historical pushes")
	}

	// Step 1 (live batch): chat, message, removed, typing, notify -> SSE hints + pushes!
	msg1 := waInboundMsg(waTestMsg1, waTestChatAnna, 11, clock.Now(), "CANARY-LIVE-SECRET-BODY")
	chat1 := waChat(waTestChatAnna, 12, clock.Now(), false, &msg1)
	typingEv := contract.WhatsAppTypingEvent{
		ChatID: waTestChatTexel, State: contract.WhatsAppTyping, SenderName: "Noor Bakker", ExpiresAt: clock.Now().Add(15 * time.Second),
	}
	stepCh <- pollStep{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats:             []contract.WhatsAppChat{chat1},
			Messages:          []contract.WhatsAppMessage{msg1},
			RemovedChatIDs:    []contract.WhatsAppChatID{},
			RemovedMessageIDs: []contract.WhatsAppMessageID{waTestMsg3},
			Cursor:            cur1,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg1},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{typingEv},
		Live:   2,
	}}

	req1 := <-reqCh
	if !req1.Fanout || req1.Since != cur0 || req1.Live != 1 {
		t.Fatalf("poll 1 req = %+v, want since=%s live=1", req1, cur0)
	}

	// Read the 4 SSE events (chat hint, message hint, removed, typing). Status didn't change so no status SSE.
	var gotKinds []contract.WhatsAppEventKind
	for range 4 {
		ev := <-sseCh
		if ev.Type != contract.EventWhatsApp {
			t.Fatalf("unexpected SSE type %s", ev.Type)
		}
		// Privacy: NEVER message text or phone number in SSE!
		if strings.Contains(string(ev.Data), "CANARY-LIVE-SECRET-BODY") || strings.Contains(string(ev.Data), "+31612345678") {
			t.Fatalf("PII leaked into SSE event: %s", ev.Data)
		}
		var we contract.WhatsAppEvent
		if err := json.Unmarshal(ev.Data, &we); err != nil || we.Validate() != nil {
			t.Fatalf("invalid SSE event %s: %v", ev.Data, err)
		}
		gotKinds = append(gotKinds, we.Kind)
	}
	wantKinds := []contract.WhatsAppEventKind{
		contract.WhatsAppEventChat, contract.WhatsAppEventMessage, contract.WhatsAppEventRemoved, contract.WhatsAppEventTyping,
	}
	for i := range wantKinds {
		if gotKinds[i] != wantKinds[i] {
			t.Fatalf("SSE kinds = %v, want %v", gotKinds, wantKinds)
		}
	}

	// Wait for cursor save & push delivery.
	waWaitUntil(t, time.Second, "cursor cur1 persisted", func() bool { return eng.whatsAppCursor() == cur1 })
	eng.PushWait()

	apnsPushes := incomingPushes(apns.Sent(), contract.PushWhatsAppReceived)
	fcmPushes := incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)
	if len(apnsPushes) != 1 || !apnsPushes[0].target.Alert || apnsPushes[0].target.DeviceID != ios.Device.DeviceID || apnsPushes[0].msg.ChatID != waTestChatAnna {
		t.Fatalf("APNs whatsapp pushes = %+v", apnsPushes)
	}
	if len(fcmPushes) != 1 || fcmPushes[0].target.DeviceID != android.Device.DeviceID || fcmPushes[0].msg.ChatID != waTestChatAnna {
		t.Fatalf("FCM whatsapp pushes = %+v", fcmPushes)
	}
	for _, p := range fcmPushes {
		if p.target.DeviceID == optedOut.Device.DeviceID || p.target.DeviceID == disabled.Device.DeviceID {
			t.Fatalf("disallowed device %s received push", p.target.DeviceID)
		}
	}
	// Disabled device's open SSE stream must have received ZERO events!
	select {
	case ev := <-disabledSSE:
		t.Fatalf("disabled device received SSE event: %+v", ev)
	default:
	}

	// Step 2 (typing-only poll, same cursor cur1, typing gone -> stopped SSE, state.json NOT rewritten!).
	eng.Flush()
	statePath := filepath.Join(stateDir, "state.json")
	statBefore, _ := os.Stat(statePath)
	stepCh <- pollStep{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: cur1,
		},
		Notify: []contract.WhatsAppMessageID{},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   3,
	}}
	<-reqCh
	evStop := <-sseCh
	var weStop contract.WhatsAppEvent
	_ = json.Unmarshal(evStop.Data, &weStop)
	if weStop.Kind != contract.WhatsAppEventTyping || weStop.Typing.ChatID != waTestChatTexel || weStop.Typing.State != contract.WhatsAppStopped {
		t.Fatalf("typing gone event = %+v, want stopped for texel", weStop)
	}
	eng.Flush()
	statAfter, _ := os.Stat(statePath)
	if !os.SameFile(statBefore, statAfter) {
		t.Fatal("typing-only poll with unchanged cursor rewrote state.json")
	}

	// Step 3 (10s later, within 30s throttle): another notify in same chat -> suppressed for existing phones!
	clock.Advance(10 * time.Second)
	msg2 := waInboundMsg(waTestMsg2, waTestChatAnna, 13, clock.Now(), "CANARY-THROTTLED-BODY")
	stepCh <- pollStep{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{msg2},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: cur2,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg2},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   3,
	}}
	<-reqCh
	<-sseCh // message hint
	waWaitUntil(t, time.Second, "cursor cur2 persisted", func() bool { return eng.whatsAppCursor() == cur2 })
	eng.PushWait()
	if len(incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)) != 1 {
		t.Fatalf("30s throttle failed: fcm pushes = %d, want still 1", len(incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)))
	}

	// Step 4 (after 30s interval): muted chat, old (>24h) message, and fresh message!
	clock.Advance(contract.WhatsAppPushInterval)
	mutedMsg := waInboundMsg(waTestMsg3, waTestChatTexel, 14, clock.Now(), "CANARY-MUTED-BODY")
	mutedChat := waChat(waTestChatTexel, 14, clock.Now(), true, &mutedMsg)
	freshMsg := waInboundMsg(waTestMsg2, waTestChatAnna, 14, clock.Now(), "CANARY-AFTER-THROTTLE")
	stepCh <- pollStep{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{mutedChat}, Messages: []contract.WhatsAppMessage{mutedMsg, freshMsg},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: cur3,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg3, waTestMsg2},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   3,
	}}
	<-reqCh
	waWaitUntil(t, time.Second, "cursor cur3 persisted", func() bool { return eng.whatsAppCursor() == cur3 })
	eng.PushWait()
	fcmAll := incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)
	if len(fcmAll) != 2 || fcmAll[1].msg.ChatID != waTestChatAnna {
		t.Fatalf("post-throttle/muted pushes = %+v, want 2 pushes for anna only", fcmAll)
	}
	if fcmAll[0].msg.DeliveryID(android.Device.DeviceID) == fcmAll[1].msg.DeliveryID(android.Device.DeviceID) {
		t.Fatal("later notice after 30s reused the same DeliveryID")
	}

	// Verify ZERO WhatsApp message content or phone numbers on disk (state.json) or in logs!
	rawState, err := os.ReadFile(statePath)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{"CANARY-HISTORY-TEXT-0", "CANARY-LIVE-SECRET-BODY", "CANARY-THROTTLED-BODY", "CANARY-MUTED-BODY", "CANARY-AFTER-THROTTLE", "+31612345678", "Anna de Vries"} {
		if strings.Contains(string(rawState), secret) {
			t.Fatalf("%q leaked into state.json", secret)
		}
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("%q leaked into logs", secret)
		}
	}
}

func TestWhatsAppRestartRecoveryCrashReplayAnd410Resync(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 11, 0, 0, 0, time.UTC)}

	cur0 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 20}.String()
	cur1 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 21}.String()
	curEpoch2 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch2, Seq: 5}.String()

	// 1. Run Engine 1, bootstrap cur0, then simulate a batch at cur1 -> capture its DeliveryID.
	msg := waInboundMsg(waTestMsg1, waTestChatAnna, 21, clock.Now(), "Crash replay check")
	batch := contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{msg},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: cur1,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg1},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   2,
	}

	step1 := make(chan contract.WhatsAppBridgeChanges, 4)
	br1 := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			select {
			case <-ctx.Done():
				return contract.WhatsAppBridgeChanges{}, ctx.Err()
			case r := <-step1:
				return r, nil
			}
		},
	}
	eng1, _, fcm1, _ := newWAEngineEnv(t, stateDir, clock, br1, nil)
	android := enrollWAPhone(t, eng1, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	eng1.saveWhatsAppCursor(cur0)
	// Snapshot state.json at cur0 to simulate crash BEFORE cur1 is persisted.
	stateAtCur0, err := os.ReadFile(filepath.Join(stateDir, "state.json"))
	if err != nil {
		t.Fatal(err)
	}

	step1 <- batch
	eng1.StartWhatsAppLoop()
	waWaitUntil(t, time.Second, "engine1 processed cur1", func() bool { return eng1.whatsAppCursor() == cur1 })
	eng1.PushWait()
	eng1.Close()

	pushes1 := incomingPushes(fcm1.Sent(), contract.PushWhatsAppReceived)
	if len(pushes1) != 1 {
		t.Fatalf("engine1 pushes = %d, want 1", len(pushes1))
	}
	delivery1 := pushes1[0].msg.DeliveryID(android.Device.DeviceID)

	// 2. Simulate crash before cursor cur1 reached disk by restoring stateAtCur0;
	// advance wall clock 2 seconds and restart -> replayed batch MUST have the EXACT SAME DeliveryID!
	if err := os.WriteFile(filepath.Join(stateDir, "state.json"), stateAtCur0, 0o600); err != nil {
		t.Fatal(err)
	}
	clock.Advance(2 * time.Second)
	step2 := make(chan struct {
		resp contract.WhatsAppBridgeChanges
		err  error
	}, 4)
	seenSince := make(chan string, 4)
	br2 := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			seenSince <- req.Since
			select {
			case <-ctx.Done():
				return contract.WhatsAppBridgeChanges{}, ctx.Err()
			case s := <-step2:
				return s.resp, s.err
			}
		},
	}
	eng2, _, fcm2, _ := newWAEngineEnv(t, stateDir, clock, br2, nil)
	defer eng2.Close()

	// Replay same batch, then return 410 whatsapp_resync_required, then new epoch curEpoch2.
	step2 <- struct {
		resp contract.WhatsAppBridgeChanges
		err  error
	}{resp: batch}
	step2 <- struct {
		resp contract.WhatsAppBridgeChanges
		err  error
	}{err: &whatsapp.BridgeError{Code: contract.ErrWhatsAppResyncRequired, Message: "resync"}}
	oldEpoch2Msg := waInboundMsg(waTestMsg2, waTestChatAnna, 5, clock.Now(), "History in new epoch")
	step2 <- struct {
		resp contract.WhatsAppBridgeChanges
		err  error
	}{resp: contract.WhatsAppBridgeChanges{
		WhatsAppChanges: contract.WhatsAppChanges{
			Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{oldEpoch2Msg},
			RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
			Cursor: curEpoch2,
		},
		Notify: []contract.WhatsAppMessageID{waTestMsg2},
		Status: waConnectedStatus(clock.Now()),
		Typing: []contract.WhatsAppTypingEvent{},
		Live:   1,
	}}

	eng2.StartWhatsAppLoop()

	if s := <-seenSince; s != cur0 {
		t.Fatalf("restart since = %q, want %q", s, cur0)
	}
	if s := <-seenSince; s != cur1 {
		t.Fatalf("second poll since = %q, want %q", s, cur1)
	}
	if s := <-seenSince; s != "" {
		t.Fatalf("after 410 since = %q, want empty bootstrap", s)
	}
	waWaitUntil(t, time.Second, "new epoch cursor saved", func() bool { return eng2.whatsAppCursor() == curEpoch2 })
	eng2.PushWait()

	pushes2 := incomingPushes(fcm2.Sent(), contract.PushWhatsAppReceived)
	if len(pushes2) != 1 {
		t.Fatalf("engine2 pushes = %d, want 1 (replay only, zero pushes on 410 resync)", len(pushes2))
	}
	delivery2 := pushes2[0].msg.DeliveryID(android.Device.DeviceID)
	if delivery2 != delivery1 {
		t.Fatalf("crash-replay DeliveryID changed: %s != %s", delivery2, delivery1)
	}
}

func TestWhatsAppPrivateReadsStopAtUnlink(t *testing.T) {
	ctx := context.Background()
	clock := &waClock{t: time.Now().UTC()}
	br := &fakeWABridge{}
	eng, _, _, _ := newWAEngineEnv(t, filepath.Join(t.TempDir(), "state"), clock, br, nil)
	defer eng.Close()
	dev := enrollWAPhone(t, eng, "Test phone", contract.PlatformAndroid, nil).Device.DeviceID
	other := enrollWAPhone(t, eng, "Second phone", contract.PlatformIOS, nil).Device.DeviceID
	unlinked := contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, Limits: contract.DefaultWhatsAppLimits}
	br.unlinkFn = func(context.Context, contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error) {
		return contract.WhatsAppUnlinkResponse{Status: unlinked, RemoteRemoved: true}, nil
	}
	br.messageFn = func(context.Context, contract.WhatsAppMessageID) (contract.WhatsAppMessageResponse, error) {
		m := waInboundMsg(waTestMsg2, waTestChatAnna, 2, clock.Now(), "Previous session")
		// The message has already left the private service. Another phone
		// unlinks before the reply arrives at the device API.
		_, err := eng.WhatsAppUnlink(ctx, other, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation})
		if err != nil {
			t.Fatal("unlink failed")
		}
		return contract.WhatsAppMessageResponse{Message: m}, nil
	}
	if out, err := eng.WhatsAppMessage(ctx, dev, waTestMsg2); err == nil || out.Message.Text != "" {
		t.Error("device could read a stale message after unlink")
	}
	br.changesFn = func(_ context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
		if req.Fanout {
			t.Error("device request may not advance pending notifications")
		}
		// The private long poll can report a status without any records.
		return contract.WhatsAppBridgeChanges{Status: unlinked, WhatsAppChanges: contract.WhatsAppChanges{Cursor: req.Since}}, nil
	}
	q := contract.WhatsAppChangesQuery{Since: contract.WhatsAppChangesCursor{Epoch: waTestEpoch2}, Limit: 5}
	if out, err := eng.WhatsAppChanges(ctx, dev, q); err == nil || err.Code != contract.ErrWhatsAppNotLinked || out.Cursor != "" {
		t.Error("unlinked phone received a history cursor")
	}
}

func TestWhatsAppUnlinkedStatusPollingRelinkAndUnlinkRace(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)}

	curOld := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 5}.String()
	curNew := contract.WhatsAppChangesCursor{Epoch: waTestEpoch2, Seq: 1}.String()

	var phase atomic.Int32
	inFlightStarted := make(chan struct{})
	releaseInFlight := make(chan struct{})
	statusSeq := atomic.Int32{}

	br := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			p := phase.Load()
			if p == 0 {
				// Signal we are mid-flight, then wait until Unlink completes, then return stale old-epoch data!
				select {
				case inFlightStarted <- struct{}{}:
				default:
				}
				select {
				case <-ctx.Done():
					return contract.WhatsAppBridgeChanges{}, ctx.Err()
				case <-releaseInFlight:
				}
				staleMsg := waInboundMsg(waTestMsg1, waTestChatAnna, 6, clock.Now(), "STALE-PRE-UNLINK")
				return contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{staleMsg},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 6}.String(),
					},
					Notify: []contract.WhatsAppMessageID{waTestMsg1},
					Status: waConnectedStatus(clock.Now()),
					Typing: []contract.WhatsAppTypingEvent{},
					Live:   9,
				}, nil
			}
			if p == 1 {
				return contract.WhatsAppBridgeChanges{}, &whatsapp.BridgeError{Code: contract.ErrWhatsAppNotLinked, Message: "not linked"}
			}
			if req.Since == "" {
				return contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: curNew,
					},
					Notify: []contract.WhatsAppMessageID{},
					Status: waConnectedStatus(clock.Now()),
					Typing: []contract.WhatsAppTypingEvent{},
					Live:   1,
				}, nil
			}
			<-ctx.Done()
			return contract.WhatsAppBridgeChanges{}, ctx.Err()
		},
		unlinkFn: func(ctx context.Context, req contract.WhatsAppUnlinkRequest) (contract.WhatsAppUnlinkResponse, error) {
			return contract.WhatsAppUnlinkResponse{
				Status:        contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits},
				RemoteRemoved: true,
			}, nil
		},
		statusFn: func(ctx context.Context) (contract.WhatsAppStatus, error) {
			switch statusSeq.Add(1) {
			case 1:
				return contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits}, nil
			case 2:
				return contract.WhatsAppStatus{State: contract.WhatsAppLinking, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits}, nil
			default:
				phase.Store(2)
				return waConnectedStatus(clock.Now()), nil
			}
		},
	}

	eng, _, fcm, _ := newWAEngineEnv(t, stateDir, clock, br, nil)
	defer eng.Close()

	android := enrollWAPhone(t, eng, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	eng.saveWhatsAppCursor(curOld)
	sseCh, unsub := eng.SSE().Subscribe(android.Device.DeviceID)
	defer unsub()

	eng.StartWhatsAppLoop()
	<-inFlightStarted

	// Unlink while changes(curOld) is in flight!
	phase.Store(1)
	if _, apiErr := eng.WhatsAppUnlink(context.Background(), android.Device.DeviceID, contract.WhatsAppUnlinkRequest{
		Confirm: contract.WhatsAppUnlinkConfirmation,
	}); apiErr != nil {
		t.Fatal(apiErr)
	}
	close(releaseInFlight)

	// Wait until relinked and new epoch cursor saved.
	waWaitUntil(t, 2*time.Second, "new epoch cursor after relink", func() bool { return eng.whatsAppCursor() == curNew })
	eng.PushWait()

	// Stale pre-unlink message MUST NOT have triggered a push!
	if n := len(incomingPushes(fcm.Sent(), contract.PushWhatsAppReceived)); n != 0 {
		t.Fatalf("stale pre-unlink message triggered %d pushes, want 0", n)
	}

	// Collect SSE status transitions: unlinked -> linking -> connected.
	var states []contract.WhatsAppState
	for len(states) < 3 {
		select {
		case ev := <-sseCh:
			var we contract.WhatsAppEvent
			_ = json.Unmarshal(ev.Data, &we)
			if we.Kind == contract.WhatsAppEventMessage {
				t.Fatalf("stale pre-unlink message leaked to SSE: %+v", we)
			}
			if we.Kind == contract.WhatsAppEventStatus {
				states = append(states, we.Status.State)
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("timed out reading status SSE transitions; got %v", states)
		}
	}
	want := []contract.WhatsAppState{contract.WhatsAppUnlinked, contract.WhatsAppLinking, contract.WhatsAppConnected}
	for i := range want {
		if states[i] != want[i] {
			t.Fatalf("status SSE transitions = %v, want %v", states, want)
		}
	}
}

func TestWhatsAppBurstKeepsTheCallStreamOpen(t *testing.T) {
	hub := NewSSEHub()
	eng := &Engine{sse: hub}
	dev := &store.Device{ID: "synthetic"}
	devs := []*store.Device{dev}
	stream, stop := hub.Subscribe(dev.ID)
	defer stop()
	// A catch-up page can contain more hints than the shared stream buffer.
	for range contract.DefaultWhatsAppChangesLimit {
		eng.publishWhatsAppEvent(devs, contract.WhatsAppEvent{
			Kind: contract.WhatsAppEventMessage, MessageID: contract.NewWhatsAppMessageID(),
		})
	}
	hub.PublishRaw(dev.ID, contract.EventCall, []byte("{}"))
	var hinted bool
	for range cap(stream) {
		select {
		case ev, ok := <-stream:
			if !ok {
				t.Fatal("WhatsApp burst disconnected the call stream")
			}
			if ev.Type == contract.EventWhatsApp {
				hinted = true
			}
			if ev.Type == contract.EventCall && hinted {
				return
			}
		default:
			t.Fatal("missing call or WhatsApp catch-up hint")
		}
	}
	t.Fatal("WhatsApp burst displaced the call")
}

// The phone can lose access between dispatch and the reply. A 403 must
// withhold the body even if WhatsApp already accepted this exact message.
func TestWhatsAppDisableDuringSendAndCheckAfterResume(t *testing.T) {
	ctx := context.Background()
	clock := &waClock{t: time.Date(2026, 12, 19, 10, 0, 0, 0, time.UTC)}
	br := &fakeWABridge{}
	eng, _, _, _ := newWAEngineEnv(t, filepath.Join(t.TempDir(), "state"), clock, br, nil)
	defer eng.Close()
	id := enrollWAPhone(t, eng, "Test phone", contract.PlatformAndroid, nil).Device.DeviceID
	setEnabled := func(on bool) {
		t.Helper()
		if _, err := eng.AdminUpdateDevice(ctx, id, contract.AdminUpdateDeviceRequest{Enabled: &on}); err != nil {
			t.Fatal(err)
		}
	}
	const key = "550e8400-e29b-41d4-a716-446655440099"
	var saved contract.WhatsAppMessage
	sends := 0
	br.sendFn = func(_ context.Context, req contract.WhatsAppBridgeSend) (contract.WhatsAppBridgeSent, error) {
		sends++
		saved = contract.WhatsAppMessage{
			MessageID: waTestMsg1, ChatID: req.ChatID, Version: 1, Direction: contract.DirectionOutbound,
			Kind: contract.WhatsAppKindText, Text: req.Text, Status: contract.WhatsAppSent, Origin: contract.WhatsAppFromLink,
			SentBy: &contract.HandledBy{DeviceID: req.DeviceID, Name: req.DeviceName}, CreatedAt: clock.Now(),
		}
		setEnabled(false)
		return contract.WhatsAppBridgeSent{Message: saved}, nil
	}
	br.lookupSFn = func(_ context.Context, req contract.WhatsAppBridgeSendKey) (contract.WhatsAppMessageResponse, error) {
		if req.DeviceID != id || req.IdempotencyKey != key {
			t.Fatal("lookup for a different phone or attempt")
		}
		return contract.WhatsAppMessageResponse{Message: saved}, nil
	}
	req := contract.SendWhatsAppRequest{ChatID: waTestChatAnna, Text: "synthetic test"}
	got, _, err := eng.WhatsAppSend(ctx, id, key, req)
	if err == nil || err.Code != contract.ErrDeviceDisabled || got.Message.MessageID != "" || got.Message.Text != "" {
		t.Fatal("the disabled phone must receive only an access refusal")
	}
	setEnabled(true)
	checked, err := eng.WhatsAppSendLookup(ctx, id, key)
	if err != nil || checked.Message.MessageID != waTestMsg1 || checked.Message.Status != contract.WhatsAppSent || sends != 1 {
		t.Fatal("checking on resume must recover the first send without dispatching again")
	}
}

func TestWhatsAppDisabledDeviceStopsInFlightPushRetries(t *testing.T) {
	testWhatsAppStopPushRetries(t, false)
}

func TestWhatsAppPausedAccountStopsInFlightPushRetries(t *testing.T) {
	testWhatsAppStopPushRetries(t, true)
}

func testWhatsAppStopPushRetries(t *testing.T, pause bool) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 13, 0, 0, 0, time.UTC)}

	cur0 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 1}.String()
	cur1 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 2}.String()
	sentBatch := atomic.Bool{}
	br := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			if sentBatch.CompareAndSwap(false, true) {
				m := waInboundMsg(waTestMsg1, waTestChatAnna, 2, clock.Now(), "Retry test")
				return contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{m},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur1,
					},
					Notify: []contract.WhatsAppMessageID{waTestMsg1},
					Status: waConnectedStatus(clock.Now()),
					Typing: []contract.WhatsAppTypingEvent{},
					Live:   1,
				}, nil
			}
			<-ctx.Done()
			return contract.WhatsAppBridgeChanges{}, ctx.Err()
		},
	}

	// Long retry backoff gives us time to disable the device between attempt 1 and attempt 2.
	eng, _, fcm, _ := newWAEngineEnv(t, stateDir, clock, br, []time.Duration{80 * time.Millisecond, 80 * time.Millisecond})
	defer eng.Close()

	android := enrollWAPhone(t, eng, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	eng.saveWhatsAppCursor(cur0)

	fcm.mu.Lock()
	fcm.nextErr = &contract.PushError{Failure: contract.PushTransient, Status: "UNAVAILABLE"}
	fcm.mu.Unlock()

	eng.StartWhatsAppLoop()
	// Wait for attempt 1 to fail transiently.
	waWaitUntil(t, time.Second, "attempt 1 recorded", func() bool { return len(fcm.Sent()) == 1 })

	if pause {
		br.mu.Lock()
		br.settingsFn = func(context.Context, contract.WhatsAppSettingsPatch) (contract.WhatsAppStatus, error) {
			st := waConnectedStatus(clock.Now())
			st.State = contract.WhatsAppPaused
			return st, nil
		}
		br.mu.Unlock()
		if _, apiErr := eng.WhatsAppPatchSettings(context.Background(), android.Device.DeviceID, contract.WhatsAppSettingsPatch{Paused: &pause}); apiErr != nil {
			t.Fatal(apiErr)
		}
	} else {
		off := false
		if _, apiErr := eng.AdminUpdateDevice(context.Background(), android.Device.DeviceID, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	eng.PushWait()
	if got := len(fcm.Sent()); got != 1 {
		t.Fatalf("retried push after disabling the phone or pausing: %d attempts, want 1", got)
	}
}

func TestWhatsAppUnavailableIsolationFromCallsAndHealth(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 14, 0, 0, 0, time.UTC)}

	var bridgeUp atomic.Bool
	bridgeUp.Store(true)
	cur0 := contract.WhatsAppChangesCursor{Epoch: waTestEpoch1, Seq: 1}.String()

	br := &fakeWABridge{
		changesFn: func(ctx context.Context, req contract.WhatsAppBridgeChangesRequest) (contract.WhatsAppBridgeChanges, error) {
			if !bridgeUp.Load() {
				return contract.WhatsAppBridgeChanges{}, whatsapp.UnavailableError(30)
			}
			if req.Since == "" {
				return contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur0,
					},
					Notify: []contract.WhatsAppMessageID{},
					Status: waConnectedStatus(clock.Now()),
					Typing: []contract.WhatsAppTypingEvent{},
					Live:   1,
				}, nil
			}
			// Wait a moment so bridgeUp toggle triggers unavailable cleanly.
			select {
			case <-ctx.Done():
				return contract.WhatsAppBridgeChanges{}, ctx.Err()
			case <-time.After(15 * time.Millisecond):
				if !bridgeUp.Load() {
					return contract.WhatsAppBridgeChanges{}, whatsapp.UnavailableError(30)
				}
				return contract.WhatsAppBridgeChanges{}, whatsapp.UnavailableError(30)
			}
		},
	}

	eng, _, _, _ := newWAEngineEnv(t, stateDir, clock, br, nil)
	defer eng.Close()
	android := enrollWAPhone(t, eng, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	sseCh, unsub := eng.SSE().Subscribe(android.Device.DeviceID)
	defer unsub()

	eng.StartWhatsAppLoop()

	// Connected then unavailable SSE transition.
	ev1 := <-sseCh
	var we1 contract.WhatsAppEvent
	_ = json.Unmarshal(ev1.Data, &we1)
	if we1.Kind != contract.WhatsAppEventStatus || we1.Status.State != contract.WhatsAppConnected {
		t.Fatalf("first status = %+v, want connected", we1)
	}
	bridgeUp.Store(false)
	ev2 := <-sseCh
	var we2 contract.WhatsAppEvent
	_ = json.Unmarshal(ev2.Data, &we2)
	if we2.Kind != contract.WhatsAppEventStatus || we2.Status.State != contract.WhatsAppUnavailable {
		t.Fatalf("second status = %+v, want unavailable", we2)
	}

	// While WhatsApp is unavailable:
	// - WhatsAppStatus returns 200 unavailable (no error).
	// - Health and VoiceHealth stay "ok", free of WhatsApp details.
	// - Outbound calls still work unaffected.
	st, apiErr := eng.WhatsAppStatus(context.Background(), android.Device.DeviceID)
	if apiErr != nil || st.State != contract.WhatsAppUnavailable {
		t.Fatalf("WhatsAppStatus while down: %+v %v", st, apiErr)
	}
	ah := eng.AdminHealth()
	if ah.Status != "ok" {
		t.Fatalf("AdminHealth degraded by WhatsApp outage: %+v", ah)
	}
	if vh := eng.VoiceHealth(); vh != "ok" {
		t.Fatalf("VoiceHealth degraded by WhatsApp outage: %s", vh)
	}
	ahBytes, _ := json.Marshal(ah)
	if strings.Contains(strings.ToLower(string(ahBytes)), "whatsapp") {
		t.Fatalf("AdminHealth contains WhatsApp data: %s", ahBytes)
	}
	if _, callErr := eng.PlaceCall(context.Background(), android.Device.DeviceID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "+31612345678"}); callErr != nil {
		t.Fatalf("PlaceCall failed while WhatsApp unavailable: %v", callErr)
	}
}

func TestWhatsAppLinkAndSearchRateLimitsPerDevicePersisted(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "state")
	clock := &waClock{t: time.Date(2026, 12, 19, 15, 0, 0, 0, time.UTC)}

	br := &fakeWABridge{
		linkFn: func(context.Context) (contract.WhatsAppLinkCode, error) {
			return contract.WhatsAppLinkCode{Code: "2@EXAMPLE-QR-CODE", ExpiresAt: clock.Now().Add(20 * time.Second)}, nil
		},
		searchFn: func(context.Context, contract.WhatsAppSearchRequest) (contract.WhatsAppSearchResponse, error) {
			return contract.WhatsAppSearchResponse{Hits: []contract.WhatsAppSearchHit{}}, nil
		},
	}

	eng, _, _, logs := newWAEngineEnv(t, stateDir, clock, br, nil)
	dev1 := enrollWAPhone(t, eng, "Phone 1", contract.PlatformAndroid, nil)
	dev2 := enrollWAPhone(t, eng, "Phone 2", contract.PlatformIOS, nil)

	// Link limit: 30 / hour per device.
	for i := 0; i < 30; i++ {
		if _, apiErr := eng.WhatsAppLink(context.Background(), dev1.Device.DeviceID); apiErr != nil {
			t.Fatalf("link %d failed: %v", i+1, apiErr)
		}
	}
	if _, apiErr := eng.WhatsAppLink(context.Background(), dev1.Device.DeviceID); apiErr == nil || apiErr.Code != contract.ErrRateLimited || apiErr.RetryAfter < 1 {
		t.Fatalf("31st link = %v, want 429 rate_limited", apiErr)
	}
	// Device 2 is unaffected.
	if _, apiErr := eng.WhatsAppLink(context.Background(), dev2.Device.DeviceID); apiErr != nil {
		t.Fatalf("dev2 link blocked by dev1: %v", apiErr)
	}

	// Search limit: 30 / minute per device.
	for i := 0; i < 30; i++ {
		if _, apiErr := eng.WhatsAppSearch(context.Background(), dev1.Device.DeviceID, contract.WhatsAppSearchRequest{Query: "CANARY-SEARCH-TERM"}); apiErr != nil {
			t.Fatalf("search %d failed: %v", i+1, apiErr)
		}
	}
	if _, apiErr := eng.WhatsAppSearch(context.Background(), dev1.Device.DeviceID, contract.WhatsAppSearchRequest{Query: "CANARY-SEARCH-TERM"}); apiErr == nil || apiErr.Code != contract.ErrRateLimited || apiErr.RetryAfter < 1 {
		t.Fatalf("31st search = %v, want 429 rate_limited", apiErr)
	}
	if _, apiErr := eng.WhatsAppSearch(context.Background(), dev2.Device.DeviceID, contract.WhatsAppSearchRequest{Query: "CANARY-SEARCH-TERM"}); apiErr != nil {
		t.Fatalf("dev2 search blocked by dev1: %v", apiErr)
	}

	// Restart: both rate limits must persist!
	eng.Close()
	eng2, _, _, _ := newWAEngineEnv(t, stateDir, clock, br, nil)
	defer eng2.Close()
	if _, apiErr := eng2.WhatsAppLink(context.Background(), dev1.Device.DeviceID); apiErr == nil || apiErr.Code != contract.ErrRateLimited {
		t.Fatalf("after restart link = %v, want 429 rate_limited", apiErr)
	}
	if _, apiErr := eng2.WhatsAppSearch(context.Background(), dev1.Device.DeviceID, contract.WhatsAppSearchRequest{Query: "CANARY-SEARCH-TERM"}); apiErr == nil || apiErr.Code != contract.ErrRateLimited {
		t.Fatalf("after restart search = %v, want 429 rate_limited", apiErr)
	}

	// Privacy: QR code and search term never logged.
	for _, secret := range []string{"EXAMPLE-QR-CODE", "CANARY-SEARCH-TERM"} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("%q leaked into engine logs", secret)
		}
	}
}

func TestWhatsAppSuggestionsBoundToCurrentConversation(t *testing.T) {
	clock := &waClock{t: time.Now().UTC()}
	br := &fakeWABridge{}
	eng, _, _, logs := newWAEngineEnv(t, filepath.Join(t.TempDir(), "state"), clock, br, nil)
	defer eng.Close()
	dev := enrollWAPhone(t, eng, "Test phone", contract.PlatformAndroid, nil).Device.DeviceID
	msg := waInboundMsg(waTestMsg1, waTestChatAnna, 2, clock.Now(), "Canary question")
	state := waConnectedStatus(clock.Now())
	br.statusFn = func(context.Context) (contract.WhatsAppStatus, error) { return state, nil }
	br.messagesFn = func(_ context.Context, req contract.WhatsAppBridgePage) (contract.WhatsAppMessagesResponse, error) {
		if req.Limit != whatsapp.SuggestionWindow || !req.ArrivalOrder || req.ChatID != waTestChatAnna {
			t.Fatal("wrong page")
		}
		return contract.WhatsAppMessagesResponse{Chat: waChat(waTestChatAnna, 3, msg.CreatedAt, false, &msg), Messages: []contract.WhatsAppMessage{msg}}, nil
	}
	ask := func(id contract.WhatsAppMessageID) []string {
		out, err := eng.WhatsAppSuggestions(t.Context(), dev, waTestChatAnna, id)
		if err != nil || out.Replies == nil {
			t.Fatal("expected a replies array")
		}
		return out.Replies
	}
	calls := 0
	eng.cfg.WhatsAppSuggest = func(_ context.Context, c whatsapp.ReplyContext) []string {
		calls++
		if len(c.Turns) != 1 || c.Turns[0].Text != "Canary question" {
			t.Fatal("wrong conversation")
		}
		return []string{"Canary answer"}
	}
	if len(ask(waTestMsg2)) != 0 || calls != 0 {
		t.Error("sent stale context")
	}
	state.State = contract.WhatsAppPaused
	if len(ask(waTestMsg1)) != 0 || calls != 0 {
		t.Error("sent paused context")
	}
	state.State = contract.WhatsAppConnected
	if len(ask(waTestMsg1)) != 1 || calls != 1 {
		t.Error("missed valid reply")
	}
	// Repeated opens are bounded per phone. Exhaustion is ordinary silence,
	// and another enrolled phone can still ask about this same chat.
	clock.Advance(2 * time.Minute)
	before := calls
	for range 20 {
		if len(ask(waTestMsg1)) != 1 {
			t.Fatal("limited too early")
		}
	}
	if len(ask(waTestMsg1)) != 0 || calls != before+20 {
		t.Fatal("exhausted phone reached the provider")
	}
	other := enrollWAPhone(t, eng, "Second phone", contract.PlatformIOS, nil).Device.DeviceID
	if out, err := eng.WhatsAppSuggestions(t.Context(), other, waTestChatAnna, waTestMsg1); err != nil || len(out.Replies) != 1 {
		t.Fatal("one phone exhausted another phone's limit")
	}
	clock.Advance(2 * time.Minute)
	eng.cfg.WhatsAppSuggest = func(context.Context, whatsapp.ReplyContext) []string {
		msg.Text = "edited"
		return []string{"Old answer"}
	}
	if len(ask(waTestMsg1)) != 0 {
		t.Error("returned stale answer after edit")
	}
	eng.cfg.WhatsAppSuggest = func(context.Context, whatsapp.ReplyContext) []string {
		eng.waSync.resetGen.Add(1)
		return []string{"Old session"}
	}
	if out, err := eng.WhatsAppSuggestions(t.Context(), dev, waTestChatAnna, waTestMsg1); err == nil || len(out.Replies) != 0 {
		t.Error("retained old session")
	}
	if strings.Contains(logs.String(), "Canary") {
		t.Fatal("logged conversation content")
	}
}
