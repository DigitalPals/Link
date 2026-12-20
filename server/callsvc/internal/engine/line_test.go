package engine

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

type fakeTrunkProbe struct {
	mu         sync.Mutex
	registered bool
	err        error
	calls      int
}

func (p *fakeTrunkProbe) TrunkRegistered(context.Context) (bool, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.calls++
	return p.registered, p.err
}

func (p *fakeTrunkProbe) VoiceHealthy() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.registered && p.err == nil
}

func (p *fakeTrunkProbe) Account() string { return "pixel-" + strings.Repeat("a", 32) }

func (p *fakeTrunkProbe) Admit() (gateway.Line, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return gateway.Line{Account: p.Account(), Local: "192.168.10.2:5061", Peer: "192.168.10.5:32000", Contact: "one"}, p.registered && p.err == nil
}

func (p *fakeTrunkProbe) Alive(line gateway.Line) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return line.Account == p.Account() && p.registered && p.err == nil
}

func (p *fakeTrunkProbe) set(registered bool, err error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.registered, p.err = registered, err
}

type fakeClock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *fakeClock) Add(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

type lineEnv struct {
	t     *testing.T
	eng   *Engine
	ari   *fakeARI
	probe *fakeTrunkProbe
	clock *fakeClock
	apns  *fakePushSender
	fcm   *fakePushSender
	logs  *bytes.Buffer
}

// newLineEnv starts an engine on the state in dir with a fake trunk probe
// (registered) and clock; prov may be nil (SMS not configured).
func newLineEnv(t *testing.T, dir string, prov sms.AttemptProvider, clock *fakeClock, opts ...func(*Config)) *lineEnv {
	t.Helper()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	env := &lineEnv{
		t:     t,
		ari:   newFakeARI(),
		probe: &fakeTrunkProbe{registered: true},
		clock: clock,
		apns:  &fakePushSender{provider: contract.PushAPNsVoIP},
		fcm:   &fakePushSender{provider: contract.PushFCM},
		logs:  &bytes.Buffer{},
	}
	cfg := Config{
		Mobile:      env.probe,
		Version:     "test",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("C", 43),
		TrunkProbe:  env.probe,
		Now:         clock.Now,
		Logger:      slog.New(slog.NewJSONHandler(env.logs, &slog.HandlerOptions{Level: slog.LevelDebug})),
		SMSProvider: prov,
	}
	for _, opt := range opts {
		opt(&cfg)
	}
	env.eng = New(cfg, fs, st, env.ari, []contract.PushSender{env.apns, env.fcm},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}))
	env.eng.OnARIConnect(context.Background())
	t.Cleanup(func() { env.eng.Close() })
	return env
}

// check runs one line check after advancing the clock by d and waits for
// the pushes it sent.
func (env *lineEnv) check(d time.Duration) {
	env.clock.Add(d)
	env.eng.checkLine(context.Background())
	env.eng.PushWait()
}

// linePushes returns the line.status pushes sent so far: FCM data pushes and
// APNs alert pushes (target.Alert).
func (env *lineEnv) linePushes() (fcm, alert []sentPush) {
	for _, p := range env.fcm.Sent() {
		if p.msg.Kind == contract.PushLineStatus {
			fcm = append(fcm, p)
		}
	}
	for _, p := range env.apns.Sent() {
		if p.msg.Kind != contract.PushLineStatus {
			continue
		}
		if !p.target.Alert {
			env.t.Fatalf("line.status sent as a VoIP push: %+v", p)
		}
		alert = append(alert, p)
	}
	return fcm, alert
}

// enrollLinePhones enrolls an iPhone with an alert token, an iPhone without
// one (an older app) and an Android phone.
// enrollPhones enrolls the three test phones and forgets the pushes their
// enrollment sent (phone_added), so the tests count from there.
func (env *lineEnv) enrollPhones(t *testing.T) (iosAlert, iosOld, android contract.DeviceID) {
	t.Helper()
	iosAlert, iosOld, android = enrollLinePhones(t, env.eng)
	env.eng.PushWait()
	env.apns.reset()
	env.fcm.reset()
	return iosAlert, iosOld, android
}

func enrollLinePhones(t *testing.T, eng *Engine) (iosAlert, iosOld, android contract.DeviceID) {
	t.Helper()
	enroll := func(name string, p contract.Platform, reg contract.PushRegistration) contract.DeviceID {
		code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: name})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		r, apiErr := eng.Enroll(context.Background(), "10.42.0.11", contract.EnrollRequest{
			Code: code.Code, Platform: p, DeviceName: name, AppVersion: "1.0", Push: &reg,
		})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		return r.Device.DeviceID
	}
	iosReg := contract.PushRegistration{Provider: contract.PushAPNsVoIP, Token: strings.Repeat("a1", 32), Environment: contract.APNsProduction,
		AlertToken: strings.Repeat("b2", 32)}
	iosAlert = enroll("iPhone Duo", contract.PlatformIOS, iosReg)
	iosReg.Token, iosReg.AlertToken = strings.Repeat("c3", 32), ""
	iosOld = enroll("Old iPhone", contract.PlatformIOS, iosReg)
	android = enroll("Galaxy Z Fold8", contract.PlatformAndroid, contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-token-fold8"})
	return iosAlert, iosOld, android
}

func TestLineWatchTrunkDownAfterThreeMinutesAndRestoredAfterOne(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, _, android := env.enrollPhones(t)

	env.check(0)
	if h := env.eng.AdminHealth(); !h.TrunkRegistered || len(h.LineIssues) != 0 || h.LineIssues == nil {
		t.Fatalf("healthy line: %+v", h)
	}

	// The trunk drops. Nothing is sent before it has been bad for 3 minutes.
	env.probe.set(false, nil)
	env.check(30 * time.Second)
	if h := env.eng.AdminHealth(); h.TrunkRegistered || len(h.LineIssues) != 0 {
		t.Fatalf("trunk just dropped: %+v", h)
	}
	for i := 0; i < 5; i++ {
		env.check(30 * time.Second) // 2.5 minutes bad
	}
	if fcm, alert := env.linePushes(); len(fcm)+len(alert) != 0 {
		t.Fatalf("pushed after 2.5 minutes: %d %d", len(fcm), len(alert))
	}
	env.check(30 * time.Second) // 3 minutes bad
	fcm, alert := env.linePushes()
	if len(fcm) != 1 || len(alert) != 1 {
		t.Fatalf("down: %d FCM, %d alert pushes; want 1 and 1 (no push to the iPhone without alert token)", len(fcm), len(alert))
	}
	if fcm[0].target.DeviceID != android || alert[0].target.DeviceID != iosAlert || alert[0].target.Token != strings.Repeat("b2", 32) {
		t.Fatalf("wrong targets: %+v %+v", fcm[0].target, alert[0].target)
	}
	down := fcm[0].msg
	if down.Issue != contract.LineTrunkUnregistered || down.Status != contract.LineDown ||
		down.ExpiresAt != clock.Now().Add(contract.LinePushTTL).Unix() || down.SentAtMS != clock.Now().UnixMilli() || alert[0].msg != down {
		t.Fatalf("down push %+v", down)
	}
	body, err := alert[0].msg.AlertBody()
	if err != nil || body.APS.Alert.Title != "Calls can't reach you" || body.APS.ThreadID != "line" {
		t.Fatalf("alert body %+v %v", body, err)
	}
	if h := env.eng.AdminHealth(); len(h.LineIssues) != 1 || h.LineIssues[0] != contract.LineTrunkUnregistered {
		t.Fatalf("health while down: %+v", h)
	}

	// Still down: no second push.
	env.check(30 * time.Second)
	env.check(30 * time.Minute)
	if fcm, alert := env.linePushes(); len(fcm) != 1 || len(alert) != 1 {
		t.Fatalf("repeated down pushes: %d %d", len(fcm), len(alert))
	}

	// Back for 30 s, then gone again: the restore timer starts over.
	env.probe.set(true, nil)
	env.check(30 * time.Second)
	env.check(30 * time.Second) // good for 30 s
	env.probe.set(false, nil)
	env.check(30 * time.Second)
	env.probe.set(true, nil)
	env.check(30 * time.Second)
	env.check(30 * time.Second) // good for 30 s again
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("restored too early: %d pushes", len(fcm))
	}
	env.check(30 * time.Second) // good for 1 minute
	fcm, alert = env.linePushes()
	if len(fcm) != 2 || len(alert) != 2 {
		t.Fatalf("restored: %d FCM, %d alert pushes", len(fcm), len(alert))
	}
	restored := fcm[1].msg
	if restored.Issue != contract.LineTrunkUnregistered || restored.Status != contract.LineRestored {
		t.Fatalf("restored push %+v", restored)
	}
	if fcm[0].msg.DeliveryID(android) == restored.DeliveryID(android) {
		t.Fatal("down and restored share a delivery id")
	}
	if h := env.eng.AdminHealth(); !h.TrunkRegistered || len(h.LineIssues) != 0 {
		t.Fatalf("health after restore: %+v", h)
	}

	logs := env.logs.String()
	if !strings.Contains(logs, "line issue down; alerting phones") || !strings.Contains(logs, "line issue restored; alerting phones") ||
		!strings.Contains(logs, `"issue":"trunk_unregistered"`) {
		t.Fatalf("transitions not logged: %s", logs)
	}
	if strings.Count(logs, "line issue down") != 1 {
		t.Fatal("down logged more than once")
	}
}

func TestLineWatchSurvivesRestart(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	_, _, android := env.enrollPhones(t)
	env.probe.set(false, nil)
	env.check(0)
	env.check(contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("down: %d pushes", len(fcm))
	}
	env.eng.Close()

	// A restart while the trunk is still down sends no second "down"...
	clock.Add(time.Minute)
	env2 := newLineEnv(t, dir, nil, clock)
	env2.probe.set(false, nil)
	env2.check(0)
	env2.check(contract.LineDownAfter)
	if fcm, alert := env2.linePushes(); len(fcm)+len(alert) != 0 {
		t.Fatalf("restart re-sent down: %d %d", len(fcm), len(alert))
	}
	if h := env2.eng.AdminHealth(); len(h.LineIssues) != 1 {
		t.Fatalf("health after restart: %+v", h)
	}
	// ...and still sends "restored".
	env2.probe.set(true, nil)
	env2.check(30 * time.Second)
	env2.check(contract.LineRestoredAfter)
	fcm, _ := env2.linePushes()
	if len(fcm) != 1 || fcm[0].msg.Status != contract.LineRestored || fcm[0].target.DeviceID != android {
		t.Fatalf("restored after restart: %+v", fcm)
	}
	env2.eng.Close()

	_, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if len(st.LineDown) != 0 {
		t.Fatalf("restored issue still persisted: %v", st.LineDown)
	}
}

func TestLineWatchAsteriskAndSMS(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	prov := &fakeSMSProvider{}
	env := newLineEnv(t, dir, prov, clock)
	env.enrollPhones(t)

	env.eng.OnARIDisconnect()
	prov.mu.Lock()
	prov.listErr = &sms.ProviderError{Kind: sms.ErrKindTransient, Message: "gateway offline"}
	prov.mu.Unlock()
	if _, apiErr := env.eng.SyncSMS(context.Background()); apiErr == nil {
		t.Fatal("sync with a failing SMS provider succeeded")
	}
	env.check(0)
	env.check(contract.LineDownAfter)
	fcm, alert := env.linePushes()
	if len(fcm) != 2 || len(alert) != 2 {
		t.Fatalf("down: %d FCM, %d alert pushes, want 2 and 2", len(fcm), len(alert))
	}
	issues := map[contract.LineIssue]bool{}
	for _, p := range fcm {
		issues[p.msg.Issue] = p.msg.Status == contract.LineDown
	}
	if !issues[contract.LineAsteriskUnreachable] || !issues[contract.LineSMSUnavailable] || len(issues) != 2 {
		t.Fatalf("issues %v", issues)
	}
	if h := env.eng.AdminHealth(); strings.Join(stringsOfIssues(h.LineIssues), ",") != "asterisk_unreachable,sms_unavailable" {
		t.Fatalf("health: %+v", h)
	}

	// ARI reconnects and the SMS provider answers again: both are restored after
	// a minute of good checks.
	env.eng.OnARIConnect(context.Background())
	prov.mu.Lock()
	prov.listErr = nil
	prov.mu.Unlock()
	if _, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.check(30 * time.Second)
	env.check(contract.LineRestoredAfter)
	fcm, _ = env.linePushes()
	if len(fcm) != 4 {
		t.Fatalf("restored: %d pushes", len(fcm))
	}
	for _, p := range fcm[2:] {
		if p.msg.Status != contract.LineRestored {
			t.Fatalf("expected restored: %+v", p.msg)
		}
	}

	// Firmware without SMS support is not a line issue.
	prov.mu.Lock()
	prov.listErr = &sms.ProviderError{Kind: sms.ErrKindUnsupported, Message: "no smsListData"}
	prov.mu.Unlock()
	_, _ = env.eng.SyncSMS(context.Background())
	env.check(30 * time.Second)
	env.check(2 * contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 4 || env.eng.AdminHealth().SMSStatus != contract.SMSAvailabilityUnsupported {
		t.Fatalf("unsupported SMS raised an issue: %d pushes", len(fcm))
	}
}

// SMS announced down that turns out to be unsupported (firmware or SIM
// without SMS) is cleared without a push: unsupported is never alerted, and
// "Texts work again" would be untrue.
func TestLineWatchSMSDownThenUnsupportedIsClearedQuietly(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	prov := &fakeSMSProvider{}
	env := newLineEnv(t, dir, prov, clock)
	env.enrollPhones(t)

	prov.mu.Lock()
	prov.listErr = &sms.ProviderError{Kind: sms.ErrKindTransient, Message: "gateway offline"}
	prov.mu.Unlock()
	_, _ = env.eng.SyncSMS(context.Background())
	env.check(0)
	env.check(contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 || fcm[0].msg.Status != contract.LineDown {
		t.Fatalf("down: %+v", fcm)
	}

	prov.mu.Lock()
	prov.listErr = &sms.ProviderError{Kind: sms.ErrKindUnsupported, Message: "no smsListData"}
	prov.mu.Unlock()
	_, _ = env.eng.SyncSMS(context.Background())
	env.check(30 * time.Second)
	if h := env.eng.AdminHealth(); len(h.LineIssues) != 0 {
		t.Fatalf("health still lists %v", h.LineIssues)
	}
	env.check(contract.LineRestoredAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("unsupported after down sent a push: %+v", fcm)
	}
	if !strings.Contains(env.logs.String(), "line issue no longer applies") {
		t.Fatal("quiet clear not logged")
	}
}

// SMS announced down, then briefly "unsupported", then working again:
// the quiet clear doesn't swallow the "restored", so the phones don't keep
// "Texts aren't working" while texts work.
func TestLineWatchSMSDownThenBrieflyUnsupportedThenReadyIsRestored(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	prov := &fakeSMSProvider{}
	env := newLineEnv(t, dir, prov, clock)
	env.enrollPhones(t)

	setListErr := func(err error) {
		prov.mu.Lock()
		prov.listErr = err
		prov.mu.Unlock()
		_, _ = env.eng.SyncSMS(context.Background())
	}
	setListErr(&sms.ProviderError{Kind: sms.ErrKindTransient, Message: "gateway unreachable"})
	env.check(0)
	env.check(contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 || fcm[0].msg.Status != contract.LineDown {
		t.Fatalf("down: %+v", fcm)
	}

	setListErr(&sms.ProviderError{Kind: sms.ErrKindUnsupported, Message: "no smsListData"})
	env.check(30 * time.Second)
	if h := env.eng.AdminHealth(); len(h.LineIssues) != 0 {
		t.Fatalf("health still lists %v", h.LineIssues)
	}

	// The SMS provider answers again: "restored" after the usual minute, not before.
	setListErr(nil)
	env.check(30 * time.Second)
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("restored before a minute of good checks: %+v", fcm)
	}
	env.check(contract.LineRestoredAfter)
	fcm, alert := env.linePushes()
	if len(fcm) != 2 || fcm[1].msg.Status != contract.LineRestored || fcm[1].msg.Issue != contract.LineSMSUnavailable {
		t.Fatalf("no restored after the quiet clear: %+v", fcm)
	}
	if len(alert) != 2 || alert[1].msg.Status != contract.LineRestored {
		t.Fatalf("iPhone alert pushes: %+v", alert)
	}

	// Once: more good checks send nothing more.
	env.check(contract.LineRestoredAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 2 {
		t.Fatalf("restored sent twice: %d", len(fcm))
	}
}

func TestLineWatchIgnoresUnconfiguredSMSAndFailedChecks(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock) // SMS not configured
	env.enrollPhones(t)

	// The trunk check itself fails (Asterisk CLI missing, timeout): the
	// trunk state is unknown, nothing is announced, and the failure is
	// logged once.
	env.probe.set(false, errors.New("asterisk -rx: exit status 1"))
	env.check(0)
	for i := 0; i < 10; i++ {
		env.check(time.Minute)
	}
	if fcm, alert := env.linePushes(); len(fcm)+len(alert) != 0 {
		t.Fatalf("pushed on unknown trunk state: %d %d", len(fcm), len(alert))
	}
	if h := env.eng.AdminHealth(); h.TrunkRegistered || len(h.LineIssues) != 0 || h.SMSStatus != contract.SMSAvailabilityUnconfigured {
		t.Fatalf("health: %+v", h)
	}
	logs := env.logs.String()
	if strings.Count(logs, "trunk registration check failed") != 1 {
		t.Fatalf("probe failure not logged exactly once: %s", logs)
	}
	env.probe.set(true, nil)
	env.check(30 * time.Second)
	if !strings.Contains(env.logs.String(), "trunk registration check works again") || !env.eng.AdminHealth().TrunkRegistered {
		t.Fatal("probe recovery not noticed")
	}
}

// TestLineWatchClearsPersistedIssuesItNoLongerWatches: an issue announced
// down before a restart that is no longer watched (here SMS is no longer
// configured) is cleared at the first check without a push ("Texts work
// again" would be untrue), so health stops listing it; a watched one still
// gets its "restored".
func TestLineWatchClearsPersistedIssuesItNoLongerWatches(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, _, android := env.enrollPhones(t)
	env.eng.Close()

	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	st.LineDown[contract.LineSMSUnavailable] = time.Date(2026, 12, 10, 20, 0, 0, 0, time.UTC)
	st.LineDown[contract.LineTrunkUnregistered] = time.Date(2026, 12, 10, 20, 0, 0, 0, time.UTC)
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	env = newLineEnv(t, dir, nil, clock) // SMS is no longer configured
	if got := env.eng.AdminHealth().LineIssues; len(got) != 1 || got[0] != contract.LineTrunkUnregistered {
		t.Fatalf("line issues after start: %v", got)
	}

	// The unwatched issue is cleared without a push: "Texts work again"
	// would be untrue, and "Texts aren't working" on the phones still holds.
	env.check(0)
	if fcm, alert := env.linePushes(); len(fcm) != 0 || len(alert) != 0 {
		t.Fatalf("pushes at the first check: %+v %+v", fcm, alert)
	}
	if !strings.Contains(env.logs.String(), "line issue no longer watched") {
		t.Fatal("unwatched clear not logged")
	}
	// Line alerts are written by the background writer; Flush drains it.
	env.eng.Flush()
	_, st, err = store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := st.LineDown[contract.LineSMSUnavailable]; ok || len(st.LineDown) != 1 {
		t.Fatalf("persisted line issues after the clear: %v", st.LineDown)
	}

	// The watched trunk issue follows its own timer.
	env.check(30 * time.Second)
	env.check(contract.LineRestoredAfter)
	fcm, alert := env.linePushes()
	if len(fcm) != 1 || fcm[0].msg.Issue != contract.LineTrunkUnregistered || fcm[0].msg.Status != contract.LineRestored || fcm[0].target.DeviceID != android {
		t.Fatalf("trunk restore: %+v", fcm)
	}
	if len(alert) != 1 || alert[0].target.DeviceID != iosAlert {
		t.Fatalf("trunk restore alert: %+v", alert)
	}
}

// TestLineWatchSMSUnknownAfterRestartUntilTheGatewayAnswers: SMS was down
// before a restart and the Gateway still refuses. The engine starts with
// SMS "ready" before any poll; that must not count as good, or the phones
// get a false "Texts work again".
func TestLineWatchSMSUnknownAfterRestartUntilTheGatewayAnswers(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	prov := &fakeSMSProvider{listErr: &sms.ProviderError{Kind: sms.ErrKindTransient, Message: "gateway offline"}}
	env := newLineEnv(t, dir, prov, clock)
	env.enrollPhones(t)
	if _, apiErr := env.eng.SyncSMS(context.Background()); apiErr == nil {
		t.Fatal("sync with a failing SMS provider succeeded")
	}
	env.check(0)
	env.check(contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 || fcm[0].msg.Issue != contract.LineSMSUnavailable || fcm[0].msg.Status != contract.LineDown {
		t.Fatalf("down: %+v", fcm)
	}
	env.eng.Close()

	clock.Add(time.Minute)
	env2 := newLineEnv(t, dir, prov, clock)
	// No poll has answered yet: unknown, however long that takes.
	env2.check(0)
	env2.check(contract.LineRestoredAfter)
	env2.check(contract.LineRestoredAfter)
	if fcm, alert := env2.linePushes(); len(fcm)+len(alert) != 0 {
		t.Fatalf("pushed before the Gateway answered: %+v %+v", fcm, alert)
	}
	// The Gateway still refuses: still down, nothing sent.
	if _, apiErr := env2.eng.SyncSMS(context.Background()); apiErr == nil {
		t.Fatal("sync with a failing Gateway succeeded")
	}
	env2.check(30 * time.Second)
	env2.check(contract.LineRestoredAfter)
	if fcm, alert := env2.linePushes(); len(fcm)+len(alert) != 0 {
		t.Fatalf("pushed while SMS is still down: %+v %+v", fcm, alert)
	}
	if h := env2.eng.AdminHealth(); len(h.LineIssues) != 1 || h.LineIssues[0] != contract.LineSMSUnavailable {
		t.Fatalf("health: %+v", h)
	}
	// The Gateway answers: restored after a minute of good checks, quietly.
	prov.mu.Lock()
	prov.listErr = nil
	prov.mu.Unlock()
	if _, apiErr := env2.eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	env2.check(30 * time.Second)
	env2.check(contract.LineRestoredAfter)
	fcm, alert := env2.linePushes()
	if len(fcm) != 1 || len(alert) != 1 || fcm[0].msg.Status != contract.LineRestored || fcm[0].msg.Issue != contract.LineSMSUnavailable {
		t.Fatalf("restored: %+v %+v", fcm, alert)
	}
	if raw, err := alert[0].msg.APNsAlertPayload(); err != nil || strings.Contains(string(raw), `"sound"`) {
		t.Fatalf("restored alert plays a sound: %s %v", raw, err)
	}
}

func TestStartLineWatchChecksAtOnce(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	env.eng.StartLineWatch()
	deadline := time.Now().Add(2 * time.Second)
	for {
		env.probe.mu.Lock()
		calls := env.probe.calls
		env.probe.mu.Unlock()
		if calls > 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("line watch did not check at start")
		}
		time.Sleep(5 * time.Millisecond)
	}
	env.eng.Close() // stops the watch
	if !env.eng.AdminHealth().TrunkRegistered {
		t.Fatal("first check not recorded")
	}
}

func stringsOfIssues(in []contract.LineIssue) []string {
	out := make([]string, len(in))
	for i, v := range in {
		out[i] = string(v)
	}
	return out
}

// fakeGatewayService stands in for the Gateway slot's LineService.
type fakeGatewayService struct {
	mu      sync.Mutex
	service gateway.Service
	broke   bool
}

func (g *fakeGatewayService) LineService() (gateway.Service, bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	broke := g.broke
	g.broke = false
	return g.service, broke
}

func (g *fakeGatewayService) set(service gateway.Service, broke bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.service, g.broke = service, broke
}

// The Pixel without mobile service is announced after 3 minutes without a
// break and restored after 1 minute of service. Stopped reports and no
// pairing never raise it.
func TestLineWatchGatewayNoService(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	gw := &fakeGatewayService{service: gateway.ServiceIn}
	env := newLineEnv(t, dir, nil, clock, func(c *Config) { c.Gateway = gw })
	env.enrollPhones(t)
	issue := func() []contract.LineIssue { return env.eng.AdminHealth().LineIssues }

	// Unknown (reports stopped) and not paired never raise it.
	env.check(0)
	gw.set(gateway.ServiceUnknown, false)
	env.check(contract.LineDownAfter)
	env.check(contract.LineDownAfter)
	gw.set(gateway.ServiceNotPaired, false)
	env.check(contract.LineDownAfter)
	if fcm, alert := env.linePushes(); len(fcm)+len(alert) != 0 || len(issue()) != 0 {
		t.Fatalf("raised without a known bad sample: %d %d %v", len(fcm), len(alert), issue())
	}

	// No service, broken once by a good sample between two checks: the 3
	// minutes start again from that check.
	gw.set(gateway.ServiceOut, true)
	env.check(30 * time.Second)
	env.check(2 * time.Minute)
	gw.set(gateway.ServiceOut, true) // in, then out again, between checks
	env.check(30 * time.Second)
	env.check(2 * time.Minute)
	if fcm, _ := env.linePushes(); len(fcm) != 0 {
		t.Fatalf("down despite a break: %d", len(fcm))
	}
	env.check(time.Minute) // 3 minutes without a break
	fcm, alert := env.linePushes()
	if len(fcm) != 1 || len(alert) != 1 || fcm[0].msg.Issue != contract.LineGatewayNoService || fcm[0].msg.Status != contract.LineDown {
		t.Fatalf("down: %+v %+v", fcm, alert)
	}
	if body, err := alert[0].msg.AlertBody(); err != nil || body.APS.Alert.Title != "Calls can't reach you" ||
		body.APS.Alert.Body != "The Pixel has no mobile signal. Calls to your number go to voicemail." {
		t.Fatalf("alert %+v %v", body, err)
	}
	if got := issue(); len(got) != 1 || got[0] != contract.LineGatewayNoService {
		t.Fatalf("health %v", got)
	}
	if st := env.eng.Status(""); len(st.Line.Issues) != 1 || st.Line.Issues[0] != contract.LineGatewayNoService {
		t.Fatalf("status %+v", st.Line)
	}

	// Reports stop while down: it stays down, with no second push.
	gw.set(gateway.ServiceUnknown, false)
	env.check(10 * time.Minute)
	// Service again for a minute: restored.
	gw.set(gateway.ServiceIn, true)
	env.check(30 * time.Second)
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("restored too early: %d", len(fcm))
	}
	env.check(time.Minute)
	fcm, alert = env.linePushes()
	if len(fcm) != 2 || fcm[1].msg.Status != contract.LineRestored || fcm[1].msg.Issue != contract.LineGatewayNoService {
		t.Fatalf("restored: %+v", fcm)
	}
	if body, _ := alert[1].msg.AlertBody(); body.APS.Alert.Body != "The Pixel has mobile signal again." || body.APS.Sound != "" {
		t.Fatalf("restored alert %+v", body)
	}

	// Down again, then the Gateway is removed: cleared without a push.
	gw.set(gateway.ServiceOut, true)
	env.check(30 * time.Second)
	env.check(contract.LineDownAfter)
	gw.set(gateway.ServiceNotPaired, false)
	env.check(30 * time.Second)
	if fcm, _ := env.linePushes(); len(fcm) != 3 || len(issue()) != 0 {
		t.Fatalf("removal: %d pushes, issues %v", len(fcm), issue())
	}
	if !strings.Contains(env.logs.String(), "line issue no longer applies") {
		t.Fatal("quiet clear not logged")
	}
}

// Without a Gateway listener the issue isn't watched: one announced before
// a restart is cleared quietly.
func TestLineWatchGatewayUnwatched(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	gw := &fakeGatewayService{service: gateway.ServiceOut, broke: true}
	env := newLineEnv(t, dir, nil, clock, func(c *Config) { c.Gateway = gw })
	env.enrollPhones(t)
	env.check(0)
	env.check(contract.LineDownAfter)
	if fcm, _ := env.linePushes(); len(fcm) != 1 {
		t.Fatalf("down: %d", len(fcm))
	}
	env.eng.Close()
	env2 := newLineEnv(t, dir, nil, clock)
	env2.check(30 * time.Second)
	if fcm, alert := env2.linePushes(); len(fcm)+len(alert) != 0 || len(env2.eng.AdminHealth().LineIssues) != 0 {
		t.Fatalf("unwatched issue: %d %d %v", len(fcm), len(alert), env2.eng.AdminHealth().LineIssues)
	}
}

// Status reports the server, the line and the enabled phones without IDs.
func TestEngineStatus(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, _, android := env.enrollPhones(t)
	st := env.eng.Status(android)
	if st.Server.Version != "test" || !st.Server.ARIConnected || !st.Server.StorageWritable || st.Server.StartedAt.IsZero() {
		t.Fatalf("server %+v", st.Server)
	}
	if st.Line.Route != contract.LineRouteGateway || st.Line.Registration != contract.LineRegistrationUnknown ||
		st.Line.SMS != contract.SMSAvailabilityUnconfigured || st.Line.Issues == nil {
		t.Fatalf("line before a check %+v", st.Line)
	}
	env.check(0)
	if st := env.eng.Status(android); st.Line.Registration != contract.LineRegistered {
		t.Fatalf("line %+v", st.Line)
	}
	env.probe.set(false, nil)
	env.check(30 * time.Second)
	if st := env.eng.Status(android); st.Line.Registration != contract.LineUnregistered {
		t.Fatalf("line %+v", st.Line)
	}
	env.probe.set(false, errors.New("exit status 1"))
	env.check(30 * time.Second)
	if st := env.eng.Status(android); st.Line.Registration != contract.LineRegistrationUnknown {
		t.Fatalf("line while the check fails %+v", st.Line)
	}
	if len(st.Phones) != 3 {
		t.Fatalf("phones %+v", st.Phones)
	}
	this := 0
	for _, p := range st.Phones {
		if p.ThisDevice {
			this++
			if p.Name != "Galaxy Z Fold8" || p.Platform != contract.PlatformAndroid || !p.PushReady {
				t.Fatalf("this phone %+v", p)
			}
		}
	}
	if this != 1 {
		t.Fatalf("this device %d times", this)
	}
	// A disabled phone isn't listed.
	enabled := false
	if _, apiErr := env.eng.AdminUpdateDevice(context.Background(), iosAlert, contract.AdminUpdateDeviceRequest{Enabled: &enabled}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if st := env.eng.Status(android); len(st.Phones) != 2 {
		t.Fatalf("disabled phone listed: %+v", st.Phones)
	}
}

func TestLineWatchRecoveryNamesOnlyTheRestoredService(t *testing.T) {
	for _, tc := range []struct {
		name            string
		asterisk, pixel bool
	}{{"asterisk only", true, false}, {"pixel only", false, true}, {"both", true, true}} {
		t.Run(tc.name, func(t *testing.T) {
			clock := &fakeClock{t: time.Now()}
			env := newLineEnv(t, t.TempDir(), nil, clock)
			env.enrollPhones(t)
			env.probe.set(false, nil)
			env.eng.OnARIDisconnect()
			env.check(0)
			env.check(contract.LineDownAfter)
			if len(env.eng.AdminHealth().LineIssues) != 2 {
				t.Fatal("expected 2 issues")
			}
			want := map[contract.LineIssue]string{}
			if tc.asterisk {
				env.eng.OnARIConnect(context.Background())
				want[contract.LineAsteriskUnreachable] = "Asterisk reconnected"
			}
			if tc.pixel {
				env.probe.set(true, nil)
				want[contract.LineTrunkUnregistered] = "Pixel reconnected for calls"
			}
			env.check(30 * time.Second)
			env.check(contract.LineRestoredAfter)
			fcm, apns := env.linePushes()
			if len(apns) != 2+len(want) || len(fcm) != len(apns) || len(env.eng.AdminHealth().LineIssues) != 2-len(want) {
				t.Fatal("wrong number of recovery pushes or remaining issues")
			}
			for _, p := range fcm[2:] {
				if want[p.msg.Issue] == "" || p.msg.Status != contract.LineRestored {
					t.Fatal("wrong Android recovery")
				}
			}
			for _, p := range apns[2:] {
				payload, err := p.msg.AlertBody()
				if err != nil || payload.APS.Alert.Title != want[p.msg.Issue] || p.msg.Status != contract.LineRestored {
					t.Fatal("wrong iPhone recovery")
				}
				delete(want, p.msg.Issue)
			}
		})
	}
}
