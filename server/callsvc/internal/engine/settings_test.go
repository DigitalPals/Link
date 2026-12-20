package engine

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
)

func ptr[T any](v T) *T { return &v }

func settingsPatch(version int64, mode, from, until string) contract.PatchSettingsRequest {
	req := contract.PatchSettingsRequest{Version: &version, QuietHours: &contract.QuietHoursPatch{}}
	if mode != "" {
		req.QuietHours.Mode = &mode
	}
	if from != "" {
		req.QuietHours.From = &from
	}
	if until != "" {
		req.QuietHours.Until = &until
	}
	return req
}

// settingsStreams subscribes to the event hub of each device.
type settingsStreams map[contract.DeviceID]<-chan SSEEvent

func subscribeAll(t *testing.T, e *Engine, ids ...contract.DeviceID) settingsStreams {
	t.Helper()
	out := settingsStreams{}
	for _, id := range ids {
		ch, unsub := e.SSE().Subscribe(id)
		t.Cleanup(unsub)
		out[id] = ch
	}
	return out
}

// expect checks that each device's hub got exactly the settings events of
// the given versions (none when want is empty) and nothing else.
func (s settingsStreams) expect(t *testing.T, step string, want ...int64) {
	t.Helper()
	for id, ch := range s {
		var got []int64
		for done := false; !done; {
			select {
			case ev := <-ch:
				if ev.Type != contract.EventSettings {
					t.Fatalf("%s: device %s got a %s event %s", step, id, ev.Type, ev.Data)
				}
				var se contract.SettingsEvent
				if err := json.Unmarshal(ev.Data, &se); err != nil {
					t.Fatal(err)
				}
				got = append(got, se.Version)
			default:
				done = true
			}
		}
		if len(got) != len(want) || (len(want) > 0 && got[0] != want[0]) {
			t.Fatalf("%s: device %s got settings events %v, want %v", step, id, got, want)
		}
	}
}

// serverPushes returns the server.changed pushes sent so far, by device.
func (env *lineEnv) serverPushes() map[contract.DeviceID][]sentPush {
	out := map[contract.DeviceID][]sentPush{}
	for _, p := range append(env.fcm.Sent(), env.apns.Sent()...) {
		if p.msg.Kind == contract.PushServerChanged {
			out[p.target.DeviceID] = append(out[p.target.DeviceID], p)
		}
	}
	return out
}

// TestPatchSettings walks PATCH /v1/settings through the engine: refusals
// change nothing and send nothing; a change bumps the version, reaches
// every enabled device's streams and notifies the other phones only; a
// request that changes nothing keeps the version and sends nothing.
func TestPatchSettings(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	streams := subscribeAll(t, env.eng, iosAlert, iosOld, android)
	e := env.eng

	if got := e.Settings(); !reflect.DeepEqual(got, contract.NewSettingsResponse(0, contract.DefaultSettings(), clock.Now())) {
		t.Fatalf("a new server: %+v", got)
	}
	unchanged := func(step string, version int64, q contract.QuietHours) {
		t.Helper()
		got := e.Settings()
		if got.Version != version || got.QuietHours.Stored() != q {
			t.Fatalf("%s changed the settings: %+v", step, got)
		}
		streams.expect(t, step)
		e.PushWait()
		if n := len(env.serverPushes()); n != 0 {
			t.Fatalf("%s: %d devices notified", step, n)
		}
	}

	// Refusals, in the order of the checks.
	for _, c := range []struct {
		about string
		req   contract.PatchSettingsRequest
		code  contract.ErrorCode
		field string
	}{
		{"no version", contract.PatchSettingsRequest{QuietHours: &contract.QuietHoursPatch{Mode: ptr("on")}}, contract.ErrInvalidField, "version"},
		{"no version and no fields", contract.PatchSettingsRequest{}, contract.ErrInvalidField, "version"},
		{"a stale version", settingsPatch(1, "on", "", ""), contract.ErrSettingsChanged, ""},
		{"a negative version", settingsPatch(-1, "on", "", ""), contract.ErrSettingsChanged, ""},
		{"the version before the fields", settingsPatch(3, "sometimes", "", ""), contract.ErrSettingsChanged, ""},
		{"no quiet_hours", contract.PatchSettingsRequest{Version: ptr(int64(0))}, contract.ErrInvalidField, "quiet_hours"},
		{"an empty quiet_hours", settingsPatch(0, "", "", ""), contract.ErrInvalidField, "quiet_hours"},
		{"an unknown mode", settingsPatch(0, "sometimes", "", ""), contract.ErrInvalidField, "quiet_hours.mode"},
		{"a bad from", settingsPatch(0, "", "7:00", ""), contract.ErrInvalidField, "quiet_hours.from"},
		{"a bad until", settingsPatch(0, "", "", "24:00"), contract.ErrInvalidField, "quiet_hours.until"},
		{"from equal to until", settingsPatch(0, "scheduled", "07:00", ""), contract.ErrInvalidField, "quiet_hours.until"},
	} {
		_, apiErr := e.PatchSettings(android, c.req)
		if apiErr == nil || apiErr.Code != c.code || apiErr.Field != c.field {
			t.Fatalf("%s: %+v, want %s on %q", c.about, apiErr, c.code, c.field)
		}
		if c.code == contract.ErrSettingsChanged {
			var fixture contract.ErrorResponse
			b, _ := os.ReadFile("../../api/fixtures/error_settings_changed.json")
			if err := json.Unmarshal(b, &fixture); err != nil || apiErr.Message != fixture.Error.Message {
				t.Fatalf("%s: message %q, fixture %q", c.about, apiErr.Message, fixture.Error.Message)
			}
		}
		unchanged(c.about, 0, contract.DefaultQuietHours())
	}

	// The Fold turns quiet hours on: version 1 on every stream, and the
	// iPhone with an alert token is told. The Fold itself and the iPhone
	// without an alert token get nothing.
	resp, apiErr := e.PatchSettings(android, settingsPatch(0, "on", "", ""))
	if apiErr != nil || resp.Version != 1 || resp.QuietHours.Mode != contract.QuietHoursOn || !resp.QuietHours.Active ||
		resp.QuietHours.ChangesAt != nil || !reflect.DeepEqual(resp, e.Settings()) {
		t.Fatalf("turn on: %+v %v", resp, apiErr)
	}
	if fe := resp.Validate(); fe != nil {
		t.Fatalf("answer invalid: %v", fe)
	}
	streams.expect(t, "turn on", 1)
	e.PushWait()
	pushes := env.serverPushes()
	want := contract.NewServerChangedPush(contract.ServerChangeQuietHoursOn, clock.Now())
	if len(pushes) != 1 || len(pushes[iosAlert]) != 1 || pushes[iosAlert][0].msg != want || !pushes[iosAlert][0].target.Alert ||
		pushes[iosAlert][0].target.Token != strings.Repeat("b2", 32) {
		t.Fatalf("turn on notified %+v", pushes)
	}

	// The same again changes nothing: version 1, no event, no notice.
	if resp, apiErr := e.PatchSettings(iosAlert, settingsPatch(1, "on", "22:00", "")); apiErr != nil || resp.Version != 1 {
		t.Fatalf("no change: %+v %v", resp, apiErr)
	}
	streams.expect(t, "no change")
	e.PushWait()
	if len(env.serverPushes()[iosAlert]) != 1 || len(env.serverPushes()) != 1 {
		t.Fatalf("no change notified: %+v", env.serverPushes())
	}

	// New times while on: version 2 and an event, but no notice.
	if resp, apiErr := e.PatchSettings(android, settingsPatch(1, "", "", "08:00")); apiErr != nil || resp.Version != 2 ||
		resp.QuietHours.Until != "08:00" || resp.QuietHours.From != "22:00" {
		t.Fatalf("new end while on: %+v %v", resp, apiErr)
	}
	streams.expect(t, "new end while on", 2)
	e.PushWait()
	if len(env.serverPushes()) != 1 {
		t.Fatalf("new times while on notified: %+v", env.serverPushes())
	}

	// The iPhone schedules them: the Fold is told over FCM, the iPhone
	// itself is not.
	clock.Add(time.Minute)
	resp, apiErr = e.PatchSettings(iosAlert, settingsPatch(2, "scheduled", "", ""))
	if apiErr != nil || resp.Version != 3 || resp.QuietHours.Mode != contract.QuietHoursScheduled || resp.QuietHours.Active ||
		resp.QuietHours.ChangesAt == nil || !resp.QuietHours.ChangesAt.Equal(time.Date(2026, 12, 14, 21, 0, 0, 0, time.UTC)) {
		t.Fatalf("schedule: %+v %v", resp, apiErr)
	}
	streams.expect(t, "schedule", 3)
	e.PushWait()
	pushes = env.serverPushes()
	want = contract.NewServerChangedPush(contract.ServerChangeQuietHoursScheduled, clock.Now())
	if len(pushes) != 2 || len(pushes[iosAlert]) != 1 || len(pushes[android]) != 1 || pushes[android][0].msg != want ||
		pushes[android][0].target.Provider != contract.PushFCM {
		t.Fatalf("schedule notified %+v", pushes)
	}

	// A disabled phone gets neither the event nor the notice.
	if _, apiErr := e.AdminUpdateDevice(context.Background(), android, contract.AdminUpdateDeviceRequest{Enabled: ptr(false)}); apiErr != nil {
		t.Fatal(apiErr)
	}
	drain(streams[android])
	if resp, apiErr := e.PatchSettings(iosAlert, settingsPatch(3, "off", "", "")); apiErr != nil || resp.Version != 4 {
		t.Fatalf("turn off: %+v %v", resp, apiErr)
	}
	delete(streams, android)
	streams.expect(t, "turn off", 4)
	e.PushWait()
	if pushes := env.serverPushes(); len(pushes[android]) != 1 || len(pushes[iosAlert]) != 1 {
		t.Fatalf("turn off notified %+v", pushes)
	}

	// The logs carry the change, never a time of day. Look for it as a
	// logged value ("08:00"), not as text: each line's own timestamp can
	// contain 08:00 (for example at 00:08:00).
	logs := env.logs.String()
	if !strings.Contains(logs, `"server_change":"quiet_hours_on"`) || !strings.Contains(logs, `"msg":"settings changed"`) ||
		strings.Contains(logs, `"08:00"`) || strings.Contains(logs, `=08:00`) {
		t.Fatalf("logs:\n%s", logs)
	}
}

func drain(ch <-chan SSEEvent) {
	for {
		select {
		case <-ch:
		default:
			return
		}
	}
}

// TestPatchSettingsFailedSave: when the state file cannot be written, the
// change is undone and answered 500; nothing is announced, and the next
// PATCH works from the stored version.
func TestPatchSettingsFailedSave(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, t.TempDir(), nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	streams := subscribeAll(t, env.eng, iosAlert, iosOld, android)
	e := env.eng
	e.Flush()

	path := filepath.Join(e.store.Dir(), "state.json")
	if os.Rename(path, path+".old") != nil || os.Mkdir(path, 0o700) != nil {
		t.Fatal("write failure fixture")
	}
	_, apiErr := e.PatchSettings(android, settingsPatch(0, "on", "", ""))
	if os.Remove(path) != nil || os.Rename(path+".old", path) != nil {
		t.Fatal("restore fixture")
	}
	if apiErr == nil || apiErr.Code != contract.ErrInternal {
		t.Fatalf("failed save: %+v", apiErr)
	}
	if got := e.Settings(); got.Version != 0 || got.QuietHours.Stored() != contract.DefaultQuietHours() {
		t.Fatalf("failed save kept the change: %+v", got)
	}
	streams.expect(t, "failed save")
	e.PushWait()
	if n := len(env.serverPushes()); n != 0 {
		t.Fatalf("failed save notified %d devices", n)
	}
	// Quiet hours did not start: an incoming call rings.
	env.inbound("trunk-after-failed-save")
	if c, ok := env.ari.hangupCause("trunk-after-failed-save"); ok {
		t.Fatalf("call ended with cause %d after a failed save", c)
	}
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-after-failed-save"}, Cause: 16})
	drain(streams[iosAlert])
	drain(streams[iosOld])
	drain(streams[android])

	if resp, apiErr := e.PatchSettings(android, settingsPatch(0, "on", "", "")); apiErr != nil || resp.Version != 1 {
		t.Fatalf("after the failure: %+v %v", resp, apiErr)
	}
	streams.expect(t, "after the failure", 1)
}

// TestSettingsSurviveRestart: the change is on disk before the answer.
func TestSettingsSurviveRestart(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	_, _, android := env.enrollPhones(t)
	want, apiErr := env.eng.PatchSettings(android, settingsPatch(0, "scheduled", "22:30", "06:45"))
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.eng.Close()
	env2 := newLineEnv(t, dir, nil, clock)
	if got := env2.eng.Settings(); !reflect.DeepEqual(got, want) || got.Version != 1 || got.QuietHours.ChangesAt == nil {
		t.Fatalf("after restart: %+v, want %+v", got, want)
	}
}

// inbound offers an inbound call from the Pixel Gateway trunk.
func (env *lineEnv) inbound(trunkID string) {
	env.t.Helper()
	line, _ := env.probe.Admit()
	ch := ari.Channel{
		ID:       trunkID,
		Name:     "PJSIP/" + line.Account + "-0001",
		Dialplan: ari.DialplanCEP{Context: "from-link-gateway", Exten: "link-incoming"},
		ChannelVars: map[string]string{
			"LINK_PEER":         line.Peer,
			"LINK_LOCAL":        line.Local,
			"LINK_CALLER":       "+31612345678",
			"LINK_CALLER_COUNT": "1",
		},
	}
	env.ari.mu.Lock()
	env.ari.channels[trunkID] = ch
	env.ari.mu.Unlock()
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Application: contract.StasisApp, Args: []string{"pixel"}, Channel: &ch})
	env.eng.PushWait()
}

func (env *lineEnv) ringed(trunkID string) bool {
	env.ari.mu.Lock()
	defer env.ari.mu.Unlock()
	for _, id := range env.ari.ringed {
		if id == trunkID {
			return true
		}
	}
	return false
}
