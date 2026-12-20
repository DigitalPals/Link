package engine

import (
	"context"
	"io"
	"log/slog"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// activityKinds lists the kinds of the newest n events, newest first.
func activityKinds(e *Engine, n int) []contract.ActivityKind {
	page := e.Activity(contract.ActivityQuery{Limit: n})
	out := make([]contract.ActivityKind, 0, len(page.Events))
	for _, ev := range page.Events {
		out = append(out, ev.Kind)
	}
	return out
}

func newestActivity(t *testing.T, e *Engine) contract.ActivityEvent {
	t.Helper()
	page := e.Activity(contract.ActivityQuery{Limit: 1})
	if len(page.Events) != 1 {
		t.Fatal("the log is empty")
	}
	return page.Events[0]
}

// TestActivityLog follows the log through what the service records: its
// start, the phones, the settings, the Gateway with a new version, and the
// line; then a restart of the service keeps it.
func TestActivityLog(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	dir := t.TempDir()
	var gwVersion string
	var gwMu sync.Mutex
	withVersion := func(c *Config) {
		c.GatewayVersion = func() string {
			gwMu.Lock()
			defer gwMu.Unlock()
			return gwVersion
		}
	}
	setVersion := func(v string) {
		gwMu.Lock()
		gwVersion = v
		gwMu.Unlock()
	}
	env := newLineEnv(t, dir, nil, clock, withVersion)
	e := env.eng
	if got := newestActivity(t, e); got.Kind != contract.ActivityServerStarted || got.Version != "test" || got.ID != "1" {
		t.Fatalf("start: %+v", got)
	}
	iosAlert, iosOld, android := env.enrollPhones(t)
	if got := activityKinds(e, 3); !slices.Equal(got, []contract.ActivityKind{contract.ActivityPhoneAdded, contract.ActivityPhoneAdded, contract.ActivityPhoneAdded}) {
		t.Fatalf("enrolled: %v", got)
	}
	if got := newestActivity(t, e); got.Phone != "Galaxy Z Fold8" || got.By != "" {
		t.Fatalf("an admin code adds a phone by no one: %+v", got)
	}

	// Settings: one event per group, by the phone that changed it.
	on, version := string(contract.QuietHoursOn), int64(0)
	transcripts := true
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{Version: &version,
		QuietHours: &contract.QuietHoursPatch{Mode: &on}, Transcripts: &contract.TranscriptsPatch{Enabled: &transcripts}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := activityKinds(e, 2); !slices.Equal(got, []contract.ActivityKind{contract.ActivityTranscriptsOn, contract.ActivityQuietHoursOn}) {
		t.Fatalf("settings: %v", got)
	}
	if got := newestActivity(t, e); got.By != "Galaxy Z Fold8" {
		t.Fatalf("settings by %q", got.By)
	}
	// A refused or empty change records nothing.
	if _, apiErr := e.PatchSettings(android, contract.PatchSettingsRequest{Version: &version, QuietHours: &contract.QuietHoursPatch{Mode: &on}}); apiErr == nil {
		t.Fatal("a stale version was taken")
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityTranscriptsOn {
		t.Fatalf("a refused change recorded %s", got.Kind)
	}

	// The phones: rename and disable in one request, then remove.
	name, off := "Kitchen iPhone", false
	if _, apiErr := e.UpdatePhone(context.Background(), android, iosOld, contract.UpdateDeviceRequest{Name: &name, Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := activityKinds(e, 2); !slices.Equal(got, []contract.ActivityKind{contract.ActivityPhoneRenamed, contract.ActivityPhoneDisabled}) {
		t.Fatalf("update: %v", got)
	}
	if got := newestActivity(t, e); got.Phone != "Kitchen iPhone" || got.By != "Galaxy Z Fold8" {
		t.Fatalf("rename: %+v", got)
	}
	if apiErr := e.RemovePhone(context.Background(), android, iosOld); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityPhoneRemoved || got.Phone != "Kitchen iPhone" || got.By != "Galaxy Z Fold8" {
		t.Fatalf("remove: %+v", got)
	}
	if apiErr := e.RevokeDevice(context.Background(), iosAlert, true); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityPhoneRemoved || got.Phone != "iPhone Duo" || got.By != "" {
		t.Fatalf("admin remove: %+v", got)
	}

	// The Gateway: its notices, and a new version once (the first one seen
	// is only remembered).
	e.NotifyGateway(contract.GatewayChangePaired, clock.Now())
	if got := newestActivity(t, e); got.Kind != contract.ActivityGatewayPaired || got.By != "" {
		t.Fatalf("gateway: %+v", got)
	}
	setVersion("0.9.3")
	e.checkGatewayVersion()
	e.checkGatewayVersion()
	if got := newestActivity(t, e); got.Kind != contract.ActivityGatewayPaired {
		t.Fatalf("the first version seen recorded %s", got.Kind)
	}
	setVersion("0.9.4")
	e.checkGatewayVersion()
	e.checkGatewayVersion()
	if got := newestActivity(t, e); got.Kind != contract.ActivityGatewayUpdated || got.Version != "0.9.4" || got.PreviousVersion != "0.9.3" {
		t.Fatalf("gateway updated: %+v", got)
	}
	// No Gateway (no version) changes nothing.
	setVersion("")
	e.checkGatewayVersion()
	if got := newestActivity(t, e); got.Kind != contract.ActivityGatewayUpdated || got.Version != "0.9.4" {
		t.Fatalf("no Gateway recorded %+v", got)
	}

	// The line: down after 3 minutes, restored after 1.
	env.check(0)
	env.probe.set(false, nil)
	env.check(time.Second)
	env.check(contract.LineDownAfter)
	if got := newestActivity(t, e); got.Kind != contract.ActivityLineDown || got.Issue != contract.LineTrunkUnregistered {
		t.Fatalf("line down: %+v", got)
	}
	env.probe.set(true, nil)
	env.check(time.Second)
	env.check(contract.LineRestoredAfter)
	if got := newestActivity(t, e); got.Kind != contract.ActivityLineRestored || got.Issue != contract.LineTrunkUnregistered {
		t.Fatalf("line restored: %+v", got)
	}

	// Every page is valid, newest first, and pages walk the whole log.
	all := e.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit})
	if fe := all.Validate(); fe != nil || all.More {
		t.Fatalf("log invalid: %v (more %v)", fe, all.More)
	}
	first := e.Activity(contract.ActivityQuery{Limit: 5})
	before, _ := contract.ParseActivityID(first.Events[4].ID)
	rest := e.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit, Before: before})
	if !first.More || len(first.Events)+len(rest.Events) != len(all.Events) || rest.Events[0].ID != all.Events[5].ID {
		t.Fatalf("pages: %d + %d of %d", len(first.Events), len(rest.Events), len(all.Events))
	}
	// Never a number or a token in the log or its log lines.
	for _, ev := range all.Events {
		if strings.Contains(ev.By+ev.Phone, "+31") {
			t.Fatalf("a number in %+v", ev)
		}
	}

	// A restart keeps the log and adds its start.
	n := len(all.Events)
	e.Close()
	env2 := newLineEnv(t, dir, nil, clock, withVersion)
	again := env2.eng.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit})
	if len(again.Events) != n+1 || again.Events[0].Kind != contract.ActivityServerStarted || again.Events[1].ID != all.Events[0].ID {
		t.Fatalf("after a restart: %d events, newest %+v", len(again.Events), again.Events[0])
	}
	// The Gateway version seen survives too: the same version records nothing.
	setVersion("0.9.4")
	env2.eng.checkGatewayVersion()
	if got := newestActivity(t, env2.eng); got.Kind != contract.ActivityServerStarted {
		t.Fatalf("a known version recorded %s after a restart", got.Kind)
	}
}

// TestRestartServer: refused while a call is active and within a minute of
// the last one; accepted, it is recorded, the other phones are told, and
// the restart starts after the answer.
func TestRestartServer(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	restarted := make(chan struct{}, 2)
	asterisk := make(chan struct{}, 2)
	env := newLineEnv(t, t.TempDir(), nil, clock, func(c *Config) {
		c.RestartCallService = func() { restarted <- struct{}{} }
		c.RestartAsterisk = func(context.Context) error { asterisk <- struct{}{}; return nil }
		c.RestartDelay = time.Millisecond
	})
	iosAlert, _, android := env.enrollPhones(t)
	e := env.eng

	if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: "proxmox"}); apiErr == nil ||
		apiErr.Code != contract.ErrInvalidField || apiErr.Field != "target" {
		t.Fatalf("bad target: %v", apiErr)
	}

	// A ringing call: nothing restarts.
	callID := contract.NewCallID()
	e.mu.Lock()
	e.state.Calls[callID] = &store.Call{ID: callID, State: contract.StateRinging, Direction: contract.DirectionInbound,
		CreatedAt: clock.Now(), Devices: map[contract.DeviceID]contract.DeviceCallState{}}
	e.mu.Unlock()
	if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService}); apiErr == nil || apiErr.Code != contract.ErrCallsActive {
		t.Fatalf("during a call: %v", apiErr)
	}
	e.mu.Lock()
	delete(e.state.Calls, callID)
	e.mu.Unlock()

	resp, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService})
	if apiErr != nil || resp.Target != contract.RestartCallService || !resp.At.Equal(clock.Now().Truncate(time.Second)) {
		t.Fatalf("restart: %+v %v", resp, apiErr)
	}
	select {
	case <-restarted:
	case <-time.After(5 * time.Second):
		t.Fatal("the call service was not restarted")
	}
	ev := newestActivity(t, e)
	if ev.Kind != contract.ActivityServerRestart || ev.Target != contract.RestartCallService || ev.By != "Galaxy Z Fold8" {
		t.Fatalf("recorded %+v", ev)
	}
	e.PushWait()
	pushes := env.serverPushes()
	if len(pushes[iosAlert]) != 1 || pushes[iosAlert][0].msg.ServerChange != contract.ServerChangeServerRestart || len(pushes[android]) != 0 {
		t.Fatalf("notices: %+v", pushes)
	}

	// Within a minute: 429 with the seconds left.
	clock.Add(20 * time.Second)
	if _, apiErr := e.RestartServer(iosAlert, contract.RestartRequest{Target: contract.RestartAsterisk}); apiErr == nil ||
		apiErr.Code != contract.ErrRestartTooSoon || apiErr.RetryAfter != 40 {
		t.Fatalf("too soon: %+v", apiErr)
	}
	clock.Add(40 * time.Second)
	if _, apiErr := e.RestartServer(iosAlert, contract.RestartRequest{Target: contract.RestartAsterisk}); apiErr != nil {
		t.Fatal(apiErr)
	}
	select {
	case <-asterisk:
	case <-time.After(5 * time.Second):
		t.Fatal("asterisk was not restarted")
	}
	if ev := newestActivity(t, e); ev.Target != contract.RestartAsterisk || ev.By != "iPhone Duo" {
		t.Fatalf("recorded %+v", ev)
	}
	select {
	case <-restarted:
		t.Fatal("the call service restarted twice")
	default:
	}
}

// TestRestartWithoutARestarter: a service that can't restart a target
// refuses it and records nothing.
func TestRestartWithoutARestarter(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	_, _, android := env.enrollPhones(t)
	if _, apiErr := env.eng.RestartServer(android, contract.RestartRequest{Target: contract.RestartAsterisk}); apiErr == nil || apiErr.Code != contract.ErrInternal {
		t.Fatalf("no restarter: %v", apiErr)
	}
	if got := newestActivity(t, env.eng); got.Kind == contract.ActivityServerRestart {
		t.Fatal("a refused restart was recorded")
	}
}

// TestRecordBackup: backups land in GET /v1/backups and the log.
func TestRecordBackup(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 3, 5, 0, 0, time.UTC)}
	dir := t.TempDir()
	env := newLineEnv(t, dir, nil, clock)
	e := env.eng
	if b := e.Backups(); b.Last != nil || len(b.Recent) != 0 || b.Recent == nil {
		t.Fatalf("no backups: %+v", b)
	}
	at := clock.Now().Add(-2 * time.Minute)
	if _, apiErr := e.RecordBackup(contract.AdminRecordBackupRequest{At: &at, Outcome: contract.BackupOK, SizeBytes: 1 << 30, DurationS: 95}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityBackupOK || got.Outcome != contract.ActivityOutcome(contract.BackupOK) {
		t.Fatalf("ok: %+v", got)
	}
	clock.Add(24 * time.Hour)
	if _, apiErr := e.RecordBackup(contract.AdminRecordBackupRequest{Outcome: contract.BackupFailed}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := newestActivity(t, e); got.Kind != contract.ActivityBackupFailed {
		t.Fatalf("failed: %+v", got)
	}
	if _, apiErr := e.RecordBackup(contract.AdminRecordBackupRequest{Outcome: "maybe"}); apiErr == nil {
		t.Fatal("a bad outcome was taken")
	}
	b := e.Backups()
	if fe := b.Validate(); fe != nil || len(b.Recent) != 2 || b.Recent[0].Outcome != contract.BackupFailed || b.Last == nil ||
		!b.Last.At.Equal(at.Truncate(time.Second)) || b.Last.SizeBytes != 1<<30 {
		t.Fatalf("backups %+v (%v)", b, fe)
	}
	// Written before the answer: a restart keeps them.
	e.Close()
	env2 := newLineEnv(t, dir, nil, clock)
	if b2 := env2.eng.Backups(); len(b2.Recent) != 2 || b2.Last == nil {
		t.Fatalf("after a restart %+v", b2)
	}
}

// TestGatewayCommandActivity: each finished Gateway command records one
// gateway_command event with its kind and outcome, by the phone that asked
// when the engine was told; an open command records nothing.
func TestGatewayCommandActivity(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, _, android := env.enrollPhones(t)
	e := env.eng
	requested := clock.Now().Truncate(time.Second)
	command := func(id string, kind contract.GatewayCommandKind, state contract.GatewayCommandState, outcome contract.GatewayCommandOutcome) contract.GatewayCommand {
		v := contract.GatewayCommand{ID: id, Kind: kind, State: state, Outcome: outcome, RequestedAt: requested}
		if v.Finished() {
			at := requested.Add(5 * time.Second)
			v.FinishedAt = &at
		}
		if fe := v.Validate(); fe != nil {
			t.Fatalf("test command %+v: %v", v, fe)
		}
		return v
	}
	finish := func(v contract.GatewayCommand) (contract.ActivityEvent, int) {
		t.Helper()
		before := len(e.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit}).Events)
		e.GatewayCommandFinished(v)
		return newestActivity(t, e), len(e.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit}).Events) - before
	}

	// Asked by a phone: by names it.
	e.GatewayCommandRequested("7c2b9e4f1a0d3865", android)
	got, n := finish(command("7c2b9e4f1a0d3865", contract.GatewayCommandTestCall, contract.GatewayCommandDone, contract.GatewayOutcomeAnswered))
	want := contract.ActivityEvent{ID: got.ID, At: clock.Now().Truncate(time.Second), Kind: contract.ActivityGatewayCommand,
		Command: contract.GatewayCommandTestCall, Outcome: contract.ActivityOutcome(contract.GatewayOutcomeAnswered), By: "Galaxy Z Fold8"}
	if n != 1 || got != want {
		t.Fatalf("done: %d events, %+v", n, got)
	}
	// The requester went with the finish: the same ID again has no by.
	if got, n := finish(command("7c2b9e4f1a0d3865", contract.GatewayCommandTestCall, contract.GatewayCommandFailed, contract.GatewayOutcomeNoAnswer)); n != 1 || got.By != "" {
		t.Fatalf("again: %d events, %+v", n, got)
	}
	// Not asked through the engine: no by.
	got, n = finish(command("0f1e2d3c4b5a6978", contract.GatewayCommandReconnect, contract.GatewayCommandFailed, contract.GatewayOutcomeNoRoot))
	if n != 1 || got.Command != contract.GatewayCommandReconnect || got.Outcome != contract.ActivityOutcome(contract.GatewayOutcomeNoRoot) || got.By != "" {
		t.Fatalf("unknown requester: %d events, %+v", n, got)
	}
	// Expired: no outcome.
	e.GatewayCommandRequested("aaaaaaaaaaaaaaaa", iosAlert)
	got, n = finish(command("aaaaaaaaaaaaaaaa", contract.GatewayCommandRestart, contract.GatewayCommandExpired, ""))
	if n != 1 || got.Command != contract.GatewayCommandRestart || got.Outcome != "" || got.By != "iPhone Duo" {
		t.Fatalf("expired: %d events, %+v", n, got)
	}
	// Still open: nothing.
	if _, n := finish(command("bbbbbbbbbbbbbbbb", contract.GatewayCommandSendLogs, contract.GatewayCommandSent, "")); n != 0 {
		t.Fatalf("an open command recorded %d events", n)
	}
	if fe := e.Activity(contract.ActivityQuery{Limit: contract.MaxActivityLimit}).Validate(); fe != nil {
		t.Fatalf("log invalid: %v", fe)
	}

	// Bounded: commands that never finish (the pairing ended) are
	// forgotten oldest first; an unknown phone is not remembered.
	e.GatewayCommandRequested("cccccccccccccccc", contract.DeviceID("00000000-0000-4000-8000-000000000000"))
	ids := []string{"1111111111111111", "2222222222222222", "3333333333333333", "4444444444444444", "5555555555555555", "6666666666666666"}
	for _, id := range ids {
		e.GatewayCommandRequested(id, android)
	}
	e.mu.Lock()
	kept := len(e.gwRequesters)
	e.mu.Unlock()
	if kept != maxGatewayRequesters {
		t.Fatalf("%d requesters kept", kept)
	}
	if got, _ := finish(command(ids[0], contract.GatewayCommandCheckUpdate, contract.GatewayCommandDone, contract.GatewayOutcomeUpToDate)); got.By != "" {
		t.Fatalf("the oldest was kept: %+v", got)
	}
	if got, _ := finish(command(ids[len(ids)-1], contract.GatewayCommandTestText, contract.GatewayCommandDone, contract.GatewayOutcomeDelivered)); got.By != "Galaxy Z Fold8" {
		t.Fatalf("the newest was forgotten: %+v", got)
	}
}

// TestRestartRefusedWhileTheLineIsBusy: not only a call holds the line: a
// call being set up or a channel still being hung up through the Pixel, a
// Gateway test call, a receptionist self-test and a text being sent each
// refuse a restart with calls_active, and nothing is recorded.
func TestRestartRefusedWhileTheLineIsBusy(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	restarted := make(chan struct{}, 1)
	env := newLineEnv(t, t.TempDir(), nil, clock, func(c *Config) {
		c.RestartCallService = func() { restarted <- struct{}{} }
		c.RestartDelay = time.Millisecond
	})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	for _, busy := range []struct {
		name string
		set  func(on bool)
	}{
		{"mobile work", func(on bool) { e.mobileWork = map[bool]int{true: 1}[on] }},
		{"self-test", func(on bool) { e.selfTesting = on }},
		{"gateway test call", func(on bool) {
			e.gwCheck = nil
			if on {
				e.gwCheck = &gatewayCheck{id: gatewayCheckPrefix + "x"}
			}
		}},
		{"text being sent", func(on bool) {
			e.state.Sending = nil
			if on {
				e.state.Sending = &store.SMSAttempt{Record: &store.SMSRecord{}}
			}
		}},
	} {
		e.mu.Lock()
		busy.set(true)
		e.mu.Unlock()
		if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService}); apiErr == nil || apiErr.Code != contract.ErrCallsActive {
			t.Fatalf("%s: %v", busy.name, apiErr)
		}
		e.mu.Lock()
		busy.set(false)
		e.mu.Unlock()
	}
	if got := newestActivity(t, e); got.Kind == contract.ActivityServerRestart {
		t.Fatal("a refused restart was recorded")
	}
	select {
	case <-restarted:
		t.Fatal("restarted while the line was busy")
	case <-time.After(20 * time.Millisecond):
	}
}

// TestRestartHoldsCallsAndTexts: once a restart is accepted, calls and
// texts from the phones and Link's Gateway tests are refused until it is
// done.
func TestRestartHoldsCallsAndTexts(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	prov := &fakeSMSProvider{}
	restarted := make(chan struct{}, 1)
	env := newLineEnv(t, t.TempDir(), prov, clock, func(c *Config) {
		c.RestartCallService = func() { restarted <- struct{}{} } // The process would exit.
		c.RestartDelay = time.Millisecond
	})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService}); apiErr != nil {
		t.Fatal(apiErr)
	}
	_, apiErr := e.PlaceCall(context.Background(), android, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if apiErr == nil || apiErr.Code != contract.ErrServiceUnavailable || apiErr.RetryAfter != 5 || !strings.Contains(apiErr.Message, "restart") {
		t.Fatalf("a call during the restart: %v", apiErr)
	}
	_, _, apiErr = e.SendSMS(context.Background(), android, string(contract.NewCallID()), contract.SendSMSRequest{To: "0612345678", Body: "Hello"})
	if apiErr == nil || apiErr.Code != contract.ErrSMSUnavailable || apiErr.RetryAfter != 5 {
		t.Fatalf("a text during the restart: %v", apiErr)
	}
	prov.mu.Lock()
	sent := len(prov.sent)
	prov.mu.Unlock()
	e.mu.Lock()
	recorded, calls := len(e.state.SMS), len(e.state.Calls)
	e.mu.Unlock()
	if sent != 0 || recorded != 0 || calls != 0 {
		t.Fatalf("during the restart: %d sent, %d texts and %d calls recorded", sent, recorded, calls)
	}
	if _, ok := e.TestText(); ok {
		t.Fatal("a Gateway test text during the restart")
	}
	// The restart's timer reads restartNoticeWait: let it finish before a
	// later test sets it (TestRestartNoticeOutlivesTheShutdown).
	select {
	case <-restarted:
	case <-time.After(5 * time.Second):
		t.Fatal("the call service was not restarted")
	}
}

// TestAsteriskRestartAbortedWhenChannelsStayUp: `core restart gracefully`
// waits while a channel is up and Asterisk refuses new calls meanwhile;
// when the wait runs out the engine sends `core abort shutdown`, logs the
// outcome and lets calls through again. A restart that happens needs no
// abort.
func TestAsteriskRestartAbortedWhenChannelsStayUp(t *testing.T) {
	defer func(restart, abort time.Duration) { asteriskRestartTimeout, asteriskAbortTimeout = restart, abort }(asteriskRestartTimeout, asteriskAbortTimeout)
	asteriskRestartTimeout, asteriskAbortTimeout = 100*time.Millisecond, time.Second
	clock := &fakeClock{t: time.Date(2026, 12, 15, 9, 0, 0, 0, time.UTC)}
	restartAnswers := make(chan error, 1)
	aborted := make(chan struct{}, 2)
	env := newLineEnv(t, t.TempDir(), nil, clock, func(c *Config) {
		c.RestartAsterisk = func(ctx context.Context) error {
			select {
			case err := <-restartAnswers:
				return err
			case <-ctx.Done():
				return ctx.Err() // A channel is still up.
			}
		}
		c.AbortAsteriskRestart = func(ctx context.Context) error {
			if _, ok := ctx.Deadline(); !ok {
				t.Error("abort without a deadline")
			}
			aborted <- struct{}{}
			return nil
		}
	})
	_, _, android := env.enrollPhones(t)
	e := env.eng
	underWay := func() bool {
		e.mu.Lock()
		defer e.mu.Unlock()
		return e.restarting != ""
	}
	if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartAsterisk}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := e.PlaceCall(context.Background(), android, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"}); apiErr == nil ||
		apiErr.Code != contract.ErrServiceUnavailable || !strings.Contains(apiErr.Message, "restart") {
		t.Fatalf("a call while asterisk waits to restart: %v", apiErr)
	}
	select {
	case <-aborted:
	case <-time.After(5 * time.Second):
		t.Fatal("the waiting restart was not aborted")
	}
	for deadline := time.Now().Add(2 * time.Second); underWay(); time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("calls stayed refused after the abort")
		}
	}
	if logs := env.logs.String(); !strings.Contains(logs, `"msg":"asterisk restart aborted; asterisk takes calls again","outcome":"aborted","timed_out":true`) {
		t.Fatalf("the abort was not logged:\n%s", logs)
	}

	// A restart that happens: no abort.
	clock.Add(contract.RestartMinInterval)
	restartAnswers <- nil
	if _, apiErr := e.RestartServer(android, contract.RestartRequest{Target: contract.RestartAsterisk}); apiErr != nil {
		t.Fatal(apiErr)
	}
	for deadline := time.Now().Add(2 * time.Second); underWay(); time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("the restart never finished")
		}
	}
	select {
	case <-aborted:
		t.Fatal("a restart that happened was aborted")
	default:
	}
}

// slowPushSender delivers after delay, unless its context ends first.
type slowPushSender struct {
	provider contract.PushProvider
	mu       sync.Mutex
	delay    time.Duration
	sent     []sentPush
}

func (f *slowPushSender) Provider() contract.PushProvider { return f.provider }

func (f *slowPushSender) Send(ctx context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	f.mu.Lock()
	delay := f.delay
	f.mu.Unlock()
	wait := time.NewTimer(delay)
	defer wait.Stop()
	select {
	case <-wait.C:
	case <-ctx.Done():
		return ctx.Err()
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, sentPush{target: target, msg: msg})
	return nil
}

func (f *slowPushSender) restartNotices() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := 0
	for _, p := range f.sent {
		if p.msg.Kind == contract.PushServerChanged && p.msg.ServerChange == contract.ServerChangeServerRestart {
			n++
		}
	}
	return n
}

// TestRestartNoticeOutlivesTheShutdown: the server_restart notice to the
// other phones is not cut off by the call service's own shutdown, which
// cancels the engine's context: the restart waits for it, up to
// restartNoticeWait, and the answer never waits.
func TestRestartNoticeOutlivesTheShutdown(t *testing.T) {
	defer func(w time.Duration) { restartNoticeWait = w }(restartNoticeWait)
	start := func(t *testing.T, delay time.Duration) (*Engine, *slowPushSender, contract.DeviceID, chan time.Time) {
		// The real time: a push's attempt deadline is reckoned by this clock.
		clock := &fakeClock{t: time.Now().UTC()}
		dir := t.TempDir()
		fs, st, err := store.Open(filepath.Join(dir, "state"))
		if err != nil {
			t.Fatal(err)
		}
		apns := &slowPushSender{provider: contract.PushAPNsVoIP}
		restarted := make(chan time.Time, 1)
		var eng *Engine
		shutdown := sync.OnceFunc(func() { eng.Close() })
		eng = New(Config{
			Version: "test", APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43),
			TrunkProbe: &fakeTrunkProbe{registered: true}, Now: clock.Now,
			Logger:       slog.New(slog.NewJSONHandler(io.Discard, nil)),
			RestartDelay: time.Millisecond,
			// As in link-callsvc: the shutdown closes the engine.
			RestartCallService: func() { restarted <- time.Now(); shutdown() },
		}, fs, st, newFakeARI(), []contract.PushSender{apns, &fakePushSender{provider: contract.PushFCM}},
			&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")}, push.WithBackoff([]time.Duration{time.Millisecond}))
		t.Cleanup(shutdown)
		_, _, android := enrollLinePhones(t, eng)
		eng.PushWait()
		apns.mu.Lock()
		apns.delay = delay
		apns.mu.Unlock()
		return eng, apns, android, restarted
	}

	t.Run("delivered first", func(t *testing.T) {
		restartNoticeWait = 3 * time.Second
		eng, apns, android, restarted := start(t, 300*time.Millisecond)
		asked := time.Now()
		if _, apiErr := eng.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService}); apiErr != nil {
			t.Fatal(apiErr)
		}
		if took := time.Since(asked); took > 200*time.Millisecond {
			t.Fatalf("the answer waited %v for the notice", took)
		}
		select {
		case <-restarted:
		case <-time.After(5 * time.Second):
			t.Fatal("no restart")
		}
		if n := apns.restartNotices(); n != 1 {
			t.Fatalf("the notice was cut off by the shutdown: %d delivered", n)
		}
	})

	t.Run("bounded", func(t *testing.T) {
		restartNoticeWait = 200 * time.Millisecond
		eng, apns, android, restarted := start(t, time.Hour)
		asked := time.Now()
		if _, apiErr := eng.RestartServer(android, contract.RestartRequest{Target: contract.RestartCallService}); apiErr != nil {
			t.Fatal(apiErr)
		}
		select {
		case at := <-restarted:
			if waited := at.Sub(asked); waited < 150*time.Millisecond || waited > 2*time.Second {
				t.Fatalf("restarted after %v", waited)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("a notice that never arrives held the restart")
		}
		if n := apns.restartNotices(); n != 0 {
			t.Fatalf("%d delivered", n)
		}
	})
}
