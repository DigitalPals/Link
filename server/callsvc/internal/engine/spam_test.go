package engine

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// Made-up SIP Call-IDs in the one shape a label names: a lowercase UUID.
const (
	spamA = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
	spamB = "6f1c2d3e-4a5b-4c6d-8e7f-9a0b1c2d3e4f"
	spamC = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
	spamD = "9d8c7b6a-5f4e-4d3c-8b2a-1f0e9d8c7b6a"
)

// spamCaller is a made-up number the ContactName hook doesn't know, so the
// prompt's name comes only from what Link sends.
const spamCaller = "+31687654321"

// spamEnv is the assistant's test env on the Pixel route, the receptionist
// off: two phones, the iPhone with an alert token.
type spamEnv struct {
	*assistantEnv
	m *mobileFixture
}

func newSpamEnv(t *testing.T, mod func(*Config)) *spamEnv {
	t.Helper()
	m := &mobileFixture{}
	env := newAssistantEnv(t, func(c *Config) {
		c.Mobile = m
		if mod != nil {
			mod(c)
		}
	})
	env.setReceptionist(false, true)
	env.withAlertToken()
	return &spamEnv{assistantEnv: env, m: m}
}

// ring offers a Pixel inbound call on channel trunk whose INVITE had SIP
// Call-ID sipID ("" for none) and returns its call id.
func (env *spamEnv) ring(trunk, sipID string) contract.CallID {
	env.t.Helper()
	return env.ringFrom(trunk, sipID, spamCaller)
}

// ringFrom is ring with the caller's number.
func (env *spamEnv) ringFrom(trunk, sipID, caller string) contract.CallID {
	env.t.Helper()
	env.eng.HandleARIEvent(context.Background(), env.offer(trunk, sipID, caller))
	return env.callID(trunk)
}

// offer is the StasisStart of a Pixel inbound call on channel trunk whose
// INVITE had SIP Call-ID sipID: the dialplan's LINK_SIP_CALLID, which
// comes with the event ("" for none, as from an Asterisk without that
// line).
func (env *spamEnv) offer(trunk, sipID, caller string) ari.Event {
	offer := env.m.offer(trunk, caller)
	if sipID != "" {
		offer.Channel.ChannelVars[sipCallIDVar] = sipID
	}
	return offer
}

// known reports whether the engine keeps call id's SIP Call-ID.
func (env *spamEnv) known(id contract.CallID) bool {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	pc := env.eng.pixelCalls[id]
	return pc != nil && pc.sipCallID != ""
}

// waitKnown checks that the engine keeps call id's SIP Call-ID: it does,
// once its StasisStart was handled.
func (env *spamEnv) waitKnown(id contract.CallID) {
	env.t.Helper()
	if !env.known(id) {
		env.t.Fatal("the call's SIP Call-ID was not kept as it arrived")
	}
}

// hangUp is the caller hanging up the Pixel call on channel trunk.
func (env *spamEnv) hangUp(trunk string) {
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunk}, Cause: 16})
}

// callViews collects the call events of call id on a stream for d.
func callViews(events <-chan SSEEvent, id contract.CallID, d time.Duration) []contract.CallView {
	var out []contract.CallView
	deadline := time.After(d)
	for {
		select {
		case ev := <-events:
			var cv contract.CallView
			if ev.Type == contract.EventCall && json.Unmarshal(ev.Data, &cv) == nil && cv.CallID == id {
				out = append(out, cv)
			}
		case <-deadline:
			return out
		}
	}
}

// spamLogs is the "suspected spam" lines of the log, in order.
func (env *spamEnv) spamLogs() []map[string]any {
	var out []map[string]any
	for _, line := range strings.Split(env.logText(), "\n") {
		var m map[string]any
		if json.Unmarshal([]byte(line), &m) == nil && m["msg"] == "suspected spam" {
			out = append(out, m)
		}
	}
	return out
}

// noCallIDStored checks that no SIP Call-ID reached a log or a state file.
func (env *spamEnv) noCallIDStored(ids ...string) {
	env.t.Helper()
	env.noPrivateLogs(ids...)
	env.eng.Flush()
	_ = filepath.Walk(filepath.Join(env.dir, "state"), func(path string, info os.FileInfo, err error) error {
		if err != nil || info.IsDir() {
			return nil
		}
		b, _ := os.ReadFile(path)
		for _, id := range ids {
			if strings.Contains(string(b), id) {
				env.t.Fatalf("%s holds a SIP Call-ID", path)
			}
		}
		return nil
	})
}

// TestSpamLabelSendsTheCallToTheAssistant: a ringing Pixel call, the
// setting on (the default) and the assistant available: the label and
// Link's send are one version (no view with device assistant lacks the
// label), the phones stop ringing, the session has neither SentByOwner nor
// a first name and nothing about the label, every phone gets the spam
// assistant.answered, a phone's own send afterwards is a 200 with the
// view, a second label changes nothing, and the history keeps the label.
// One log line per label, never the Call-ID.
func TestSpamLabelSendsTheCallToTheAssistant(t *testing.T) {
	env := newSpamEnv(t, nil)
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
	events, unsub := env.eng.SSE().Subscribe(and)
	defer unsub()
	id := env.ring("in-s1", spamA)
	env.waitKnown(id)
	ringing := env.view(and, id)
	if ringing.SuspectedSpam || ringing.Device != contract.DeviceRinging {
		t.Fatalf("ringing view %+v", ringing)
	}
	env.eng.SuspectedSpam(spamA)
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)

	views := callViews(events, id, 200*time.Millisecond)
	var sent *contract.CallView
	for i, v := range views {
		if v.Device == contract.DeviceAssistant && !v.SuspectedSpam {
			t.Fatalf("a view with device assistant lacks the label: %+v", v)
		}
		if sent == nil && v.Version > ringing.Version {
			sent = &views[i]
		}
	}
	if sent == nil || sent.Version != ringing.Version+1 || sent.State != contract.StateRinging || sent.Device != contract.DeviceAssistant ||
		!sent.SuspectedSpam || sent.Validate() != nil {
		t.Fatalf("the send's view %+v (all %+v)", sent, views)
	}
	cc := env.ast.calls[0]
	if cc.SentByOwner || cc.ContactName != "" || strings.Contains(strings.ToLower(sentJSON(t, cc)), "spam") {
		t.Fatalf("prompt context %+v", cc)
	}
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || ended[0].target.DeviceID != and ||
		ended[0].msg.Reason != contract.PushAssistantAnswered {
		t.Fatalf("call.ended %+v", ended)
	}
	answered := env.waitPushes(contract.PushAssistantAnswering, 2)
	if len(answered) != 2 {
		t.Fatalf("assistant.answered %+v", answered)
	}
	for _, p := range answered {
		if !p.msg.SuspectedSpam || p.msg.Validate() != nil {
			t.Fatalf("push %+v", p.msg)
		}
		if p.target.DeviceID == ios {
			if body, err := p.msg.AlertBody(); err != nil || body.APS.Alert.Title != contract.SpamAnsweringAlertTitle ||
				body.APS.Alert.Body != contract.SpamAnsweringAlertBody {
				t.Fatalf("alert %+v %v", body, err)
			}
		}
	}

	// A phone's own send afterwards: 200 with the current view.
	if v := env.send(ios, id, sentName); v.State != contract.StateAssistant || !v.SuspectedSpam {
		t.Fatalf("send afterwards %+v", v)
	}
	// A second label changes nothing.
	before := env.view(and, id)
	env.eng.SuspectedSpam(spamA)
	if after := env.view(and, id); after.Version != before.Version {
		t.Fatalf("a second label changed the call: %d -> %d", before.Version, after.Version)
	}

	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft, Transcript: []receptionist.Segment{}}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if h := env.history(id); !h.SuspectedSpam || h.Assistant == nil {
		t.Fatalf("history %+v", h)
	}
	logs := env.spamLogs()
	if len(logs) != 2 || logs[0]["spam_action"] != "assistant" || logs[0]["call_id"] != string(id) || logs[1]["spam_action"] != "ignore" {
		t.Fatalf("logs %v", logs)
	}
	if !strings.Contains(env.logText(), `"spam_matchable":true`) {
		t.Fatal("no spam_matchable line")
	}
	env.noCallIDStored(spamA)
	env.noPrivateLogs(spamCaller)
}

// TestSpamLabelOnly: the label alone (one version and a call event; the
// phones keep ringing) when the call's setting was off when it arrived
// (turning it on later changes nothing), when the assistant isn't
// available, and when a phone answered first. A phone can still answer a
// labelled call.
func TestSpamLabelOnly(t *testing.T) {
	ctx := context.Background()
	t.Run("setting off at arrival", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		and := env.and.Device.DeviceID
		patch := func(on bool) {
			v := env.eng.Settings().Version
			if _, err := env.eng.PatchSettings(and, contract.PatchSettingsRequest{Version: &v,
				Receptionist: &contract.ReceptionistPatch{SpamToAssistant: &on}}); err != nil {
				t.Fatal(err)
			}
		}
		patch(false)
		events, unsub := env.eng.SSE().Subscribe(and)
		defer unsub()
		id := env.ring("in-o1", spamA)
		env.waitKnown(id)
		patch(true) // The call keeps its own: off.
		before := env.view(and, id)
		env.eng.SuspectedSpam(spamA)
		v := env.view(and, id)
		if v.Version != before.Version+1 || !v.SuspectedSpam || v.Device != contract.DeviceRinging || v.State != contract.StateRinging ||
			v.RingExpiresAt == nil || !v.RingExpiresAt.Equal(*before.RingExpiresAt) {
			t.Fatalf("labelled view %+v", v)
		}
		if got := callViews(events, id, 100*time.Millisecond); len(got) == 0 || !got[len(got)-1].SuspectedSpam {
			t.Fatalf("no call event with the label: %+v", got)
		}
		time.Sleep(50 * time.Millisecond)
		if env.ast.prepared() != 0 {
			t.Fatal("the assistant was started")
		}
		resp, apiErr := env.eng.AnswerCall(ctx, env.ios.Device.DeviceID, id)
		if apiErr != nil || !resp.Call.SuspectedSpam || resp.Call.State != contract.StateAnswering {
			t.Fatalf("answer %+v %v", resp, apiErr)
		}
		env.hangUp("in-o1")
		if h := env.history(id); !h.SuspectedSpam {
			t.Fatalf("history %+v", h)
		}
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("assistant unavailable", func(t *testing.T) {
		env := newSpamEnv(t, func(c *Config) { c.Assistant, c.Media = nil, nil })
		if env.eng.Settings().Receptionist.Available {
			t.Fatal("available without an assistant")
		}
		id := env.ring("in-u1", spamA)
		env.waitKnown(id)
		env.eng.SuspectedSpam(spamA)
		for _, d := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
			if v := env.view(d, id); !v.SuspectedSpam || v.Device != contract.DeviceRinging || v.State != contract.StateRinging {
				t.Fatalf("view %+v", v)
			}
		}
		if _, apiErr := env.eng.DeclineCall(ctx, env.ios.Device.DeviceID, id); apiErr != nil {
			t.Fatal(apiErr)
		}
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("a phone answered first", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		ios := env.ios.Device.DeviceID
		id := env.ring("in-a1", spamA)
		env.waitKnown(id)
		resp, apiErr := env.eng.AnswerCall(ctx, ios, id)
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		env.eng.SuspectedSpam(spamA)
		if v := env.view(ios, id); !v.SuspectedSpam || v.State != contract.StateAnswering || v.Device != contract.DeviceAnswered {
			t.Fatalf("view %+v", v)
		}
		env.simulateJoin("dev-a1", ios, resp.Join.Extension)
		env.waitState(id, contract.StateConnected)
		if v := env.view(ios, id); !v.SuspectedSpam {
			t.Fatalf("connected view %+v", v)
		}
		if env.ast.prepared() != 0 {
			t.Fatal("the assistant was started")
		}
	})
}

// TestSpamToAssistantSetting: the setting is on for a new server, a PATCH
// with it alone is valid, bumps the version and sends no server.changed
// notice, and it survives a restart.
func TestSpamToAssistantSetting(t *testing.T) {
	env := newSpamEnv(t, nil)
	and := env.and.Device.DeviceID
	if !env.eng.Settings().Receptionist.SpamToAssistant {
		t.Fatal("off by default")
	}
	env.eng.PushWait()
	env.apns.reset()
	env.fcm.reset()
	v := env.eng.Settings().Version
	resp, apiErr := env.eng.PatchSettings(and, contract.PatchSettingsRequest{Version: &v,
		Receptionist: &contract.ReceptionistPatch{SpamToAssistant: ptr(false)}})
	if apiErr != nil || resp.Version != v+1 || resp.Receptionist.SpamToAssistant || resp.Validate() != nil {
		t.Fatalf("patch %+v %v", resp, apiErr)
	}
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushServerChanged)); n != 0 {
		t.Fatalf("%d server.changed notices", n)
	}
	// The activity log shows it as a change to the receptionist, by the
	// phone that made it.
	if ev := newestActivity(t, env.eng); ev.Kind != contract.ActivityReceptionistChanged || ev.By == "" {
		t.Fatalf("activity %+v", ev)
	}
	e := restartPixel(t, env.testHarness, env.ari)
	if got := e.Settings().Receptionist; got.SpamToAssistant || got.Enabled {
		t.Fatalf("after a restart %+v", got)
	}
}

// TestSpamLabelBeforeItsCall: a label can beat the call: it waits for the
// call's StasisStart, or for the read of its Call-ID, and takes effect as
// the Call-ID is known. Neither the ring nor its pushes wait for the read.
func TestSpamLabelBeforeItsCall(t *testing.T) {
	t.Run("before the StasisStart", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		env.eng.SuspectedSpam(spamB)
		id := env.ring("in-e1", spamB)
		s := env.session()
		env.running(s)
		env.waitState(id, contract.StateAssistant)
		if v := env.view(env.ios.Device.DeviceID, id); !v.SuspectedSpam {
			t.Fatalf("view %+v", v)
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
		env.waitIdle()
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "assistant" {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("the phones see it ring first", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		and := env.and.Device.DeviceID
		events, unsub := env.eng.SSE().Subscribe(and)
		defer unsub()
		env.eng.SuspectedSpam(spamB)
		id := env.ring("in-e2", spamB)
		env.ari.mu.Lock()
		rang := len(env.ari.ringed) == 1 && env.ari.ringed[0] == "in-e2"
		env.ari.mu.Unlock()
		if !rang {
			t.Fatal("the call was not rung as always")
		}
		if v := env.view(and, id); !v.SuspectedSpam || v.Device != contract.DeviceAssistant {
			t.Fatalf("view %+v", v)
		}
		// The phones saw it ring first, then the label and the send.
		views := callViews(events, id, 100*time.Millisecond)
		if len(views) < 2 || views[0].SuspectedSpam || views[0].Device != contract.DeviceRinging ||
			!views[len(views)-1].SuspectedSpam || views[len(views)-1].Device != contract.DeviceAssistant {
			t.Fatalf("views %+v", views)
		}
		s := env.session()
		env.running(s)
		env.waitState(id, contract.StateAssistant)
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
		env.waitIdle()
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "assistant" {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("the phones decline at once", func(t *testing.T) {
		// The label came first, and both phones decline as soon as the
		// call rings: the ended call keeps the label.
		env := newSpamEnv(t, nil)
		ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
		off := false
		v0 := env.eng.Settings().Version
		if _, err := env.eng.PatchSettings(and, contract.PatchSettingsRequest{Version: &v0,
			Receptionist: &contract.ReceptionistPatch{SpamToAssistant: &off}}); err != nil {
			t.Fatal(err)
		}
		env.eng.SuspectedSpam(spamC)
		id := env.ring("in-e3", spamC)
		for _, d := range []contract.DeviceID{ios, and} {
			if _, apiErr := env.eng.DeclineCall(context.Background(), d, id); apiErr != nil {
				t.Fatal(apiErr)
			}
		}
		env.waitState(id, contract.StateEnded)
		if h := env.history(id); !h.SuspectedSpam || h.Outcome != contract.OutcomeDeclined {
			t.Fatalf("history %+v", h)
		}
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
			t.Fatalf("logs %v", logs)
		}
	})
}

// TestSpamNoCallIDWithTheStasisStart: an Asterisk without the dialplan
// line that sets LINK_SIP_CALLID sends none, and a value of another shape
// names no call either. The call is not matchable (logged so, never the
// value), a label for it changes nothing, and the call works as always:
// it rings every phone, and a phone answers it.
func TestSpamNoCallIDWithTheStasisStart(t *testing.T) {
	for _, tc := range []struct{ name, sipID string }{
		{"none", ""},
		{"another shape", "3B2F6C1E-8D4A-4F7B-9C2E-5A1D0E6F7B8C@10.42.0.66"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env := newSpamEnv(t, nil)
			and := env.and.Device.DeviceID
			id := env.ring("in-x1", tc.sipID)
			if env.known(id) {
				t.Fatal("a Call-ID was kept")
			}
			if n := len(env.waitPushes(contract.PushCallIncoming, 2)); n != 2 {
				t.Fatalf("%d call.incoming pushes", n)
			}
			env.eng.SuspectedSpam(spamA)
			if v := env.view(and, id); v.SuspectedSpam || v.Device != contract.DeviceRinging {
				t.Fatalf("view %+v", v)
			}
			if _, apiErr := env.eng.AnswerCall(context.Background(), and, id); apiErr != nil {
				t.Fatalf("answer: %v", apiErr)
			}
			env.waitState(id, contract.StateAnswering)
			logs := env.logText()
			if !strings.Contains(logs, `"msg":"pixel call's sip call-id","call_id":"`+string(id)+`","spam_matchable":false`) {
				t.Fatalf("no matchable line:\n%s", logs)
			}
			if len(env.spamLogs()) != 0 {
				t.Fatalf("the label did something: %v", env.spamLogs())
			}
			if tc.sipID != "" {
				env.noPrivateLogs(tc.sipID)
			}
		})
	}
}

// TestSpamLabelWindows: a label waits at most 15 s for its call and marks
// an ended call's history up to 60 s after the end, without an event or a
// push; later ones are ignored and logged so. A Call-ID that names no
// call changes nothing. (A clock the test moves.)
func TestSpamLabelWindows(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 14, 0, 0, 0, time.UTC)}
	env := newSpamEnv(t, func(c *Config) { c.Now = clock.Now; c.Assistant, c.Media = nil, nil })
	and := env.and.Device.DeviceID

	// Early: 14 s is in time, 16 s too late.
	env.eng.SuspectedSpam(spamA)
	clock.Add(14 * time.Second)
	id := env.ring("in-w1", spamA)
	env.waitKnown(id)
	if v := env.view(and, id); !v.SuspectedSpam {
		t.Fatalf("a label 14 s early was lost: %+v", v)
	}
	env.hangUp("in-w1")
	env.eng.SuspectedSpam(spamB)
	clock.Add(16 * time.Second)
	id2 := env.ring("in-w2", spamB)
	env.waitKnown(id2)
	if v := env.view(and, id2); v.SuspectedSpam {
		t.Fatalf("a label 16 s early took effect: %+v", v)
	}
	env.hangUp("in-w2")

	// Late: 30 s and exactly 60 s after the end label the history and the
	// ended view, without an event or a push; 61 s is ignored.
	events, unsub := env.eng.SSE().Subscribe(and)
	defer unsub()
	for _, c := range []struct {
		trunk, sip string
		after      time.Duration
		labelled   bool
	}{
		{"in-l1", spamC, 30 * time.Second, true},
		{"in-l2", spamA, 60 * time.Second, true},
		{"in-l3", spamB, 61 * time.Second, false},
	} {
		id := env.ring(c.trunk, c.sip)
		env.waitKnown(id)
		env.hangUp(c.trunk)
		ended := env.view(and, id)
		callViews(events, id, 50*time.Millisecond)
		env.eng.PushWait()
		pushes := len(env.fcm.Sent()) + len(env.apns.Sent())
		clock.Add(c.after)
		env.eng.SuspectedSpam(c.sip)
		v := env.view(and, id)
		if h := env.history(id); h.SuspectedSpam != c.labelled || v.SuspectedSpam != c.labelled ||
			(c.labelled && v.Version != ended.Version+1) || (!c.labelled && v.Version != ended.Version) {
			t.Fatalf("%s: history %+v, view %+v", c.trunk, h, v)
		}
		if got := callViews(events, id, 50*time.Millisecond); len(got) != 0 {
			t.Fatalf("%s: events for an ended call %+v", c.trunk, got)
		}
		env.eng.PushWait()
		if n := len(env.fcm.Sent()) + len(env.apns.Sent()); n != pushes {
			t.Fatalf("%s: %d pushes for a late label", c.trunk, n-pushes)
		}
	}

	// A Call-ID that names no call: nothing changes; it is logged as
	// ignored once its wait is over, as is the label 61 s late (its call's
	// Call-ID was forgotten, so it waited too). The timer runs on the wall
	// clock: prune as it would.
	env.eng.SuspectedSpam("00000000-0000-4000-8000-000000000000")
	clock.Add(spamWaitKept + time.Second)
	env.eng.mu.Lock()
	env.eng.pruneSpamLocked(env.eng.now())
	env.eng.mu.Unlock()
	var actions []any
	for _, l := range env.spamLogs() {
		actions = append(actions, l["spam_action"])
	}
	// in-w1 label, in-w2's label dropped, the two late labels, then the
	// 61-s label and the unknown Call-ID dropped.
	want := []any{"label", "ignore", "label", "label", "ignore", "ignore"}
	if len(actions) != len(want) || sentJSON(t, actions) != sentJSON(t, want) {
		t.Fatalf("actions %v, want %v", actions, want)
	}
	env.eng.mu.RLock()
	calls, waiting := len(env.eng.pixelCalls), len(env.eng.spamWaiting)
	env.eng.mu.RUnlock()
	if calls != 0 || waiting != 0 {
		t.Fatalf("kept %d Call-IDs and %d waiting labels", calls, waiting)
	}
	env.noCallIDStored(spamA, spamB, spamC)
}

// TestSpamLabelIgnoresOutboundCalls: an outbound call never gets the
// label, not even when its Call-ID were known.
func TestSpamLabelIgnoresOutboundCalls(t *testing.T) {
	env := newSpamEnv(t, nil)
	and := env.and.Device.DeviceID
	resp, apiErr := env.eng.PlaceCall(context.Background(), and, string(contract.NewCallID()), contract.PlaceCallRequest{To: "1233"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	id := resp.Call.CallID
	env.eng.mu.Lock()
	env.eng.pixelCalls[id] = &pixelCall{sipCallID: spamA, toAssistant: true, settled: true}
	env.eng.mu.Unlock()
	before := env.view(and, id)
	env.eng.SuspectedSpam(spamA)
	if v := env.view(and, id); v.SuspectedSpam || v.Version != before.Version {
		t.Fatalf("outbound view %+v", v)
	}
	if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "ignore" {
		t.Fatalf("logs %v", logs)
	}
}

// TestSpamLabelRacesAPhonesAnswer: a label and a phone's answer at the same
// moment: exactly one wins. Either the phone has the call (and it is
// labelled), or Link sent it to the assistant and the answer is refused.
func TestSpamLabelRacesAPhonesAnswer(t *testing.T) {
	env := newSpamEnv(t, nil)
	ios := env.ios.Device.DeviceID
	ids := []string{spamA, spamB, spamC, "11111111-2222-4333-8444-555555555555", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
		"01234567-89ab-4cde-8f01-23456789abcd"}
	answers, sends := 0, 0
	for i, sip := range ids {
		trunk := "in-r" + string(rune('a'+i))
		id := env.ring(trunk, sip)
		env.waitKnown(id)
		var wg sync.WaitGroup
		start := make(chan struct{})
		var apiErr *APIError
		wg.Add(2)
		go func() {
			defer wg.Done()
			<-start
			_, apiErr = env.eng.AnswerCall(context.Background(), ios, id)
		}()
		go func() {
			defer wg.Done()
			<-start
			env.eng.SuspectedSpam(sip)
		}()
		close(start)
		wg.Wait()
		v := env.view(ios, id)
		if !v.SuspectedSpam {
			t.Fatalf("%s: no label %+v", trunk, v)
		}
		switch {
		case apiErr == nil:
			answers++
			if v.State != contract.StateAnswering || v.Device != contract.DeviceAnswered {
				t.Fatalf("%s: answered view %+v", trunk, v)
			}
		case apiErr.Code == contract.ErrInvalidCallState:
			sends++
			env.running(env.session())
			env.waitState(id, contract.StateAssistant)
		default:
			t.Fatalf("%s: answer %v", trunk, apiErr)
		}
		env.hangUp(trunk)
		env.waitState(id, contract.StateEnded)
		env.waitIdle()
	}
	t.Logf("%d answers, %d sends", answers, sends)
}

// TestSpamLabelAndTheAutomaticAnswer: with the receptionist on, a label
// well before its answer time makes the assistant answer at once with the
// spam push; one after it answered labels the call and sends no second
// push; one at the answer time ends with one assistant run and one push
// per phone, whichever came first.
func TestSpamLabelAndTheAutomaticAnswer(t *testing.T) {
	for _, c := range []struct {
		about    string
		answerIn time.Duration
		at       time.Duration // the label, after the ring; 0: once the assistant answered
		spam     int           // 1: the spam push, 0: the plain one, -1: either
	}{
		{"before", 3 * time.Second, time.Millisecond, 1},
		{"at", 300 * time.Millisecond, 300 * time.Millisecond, -1},
		{"after", 300 * time.Millisecond, 0, 0},
	} {
		t.Run(c.about, func(t *testing.T) {
			env := newSpamEnv(t, func(cfg *Config) { cfg.AssistantAnswerAfter = c.answerIn })
			env.setReceptionist(true, true)
			start := time.Now()
			id := env.ring("in-x", spamA)
			env.waitKnown(id)
			if c.at > 0 {
				time.Sleep(time.Until(start.Add(c.at)))
				env.eng.SuspectedSpam(spamA)
			}
			s := env.session()
			env.running(s)
			env.waitState(id, contract.StateAssistant)
			if c.spam == 1 && time.Since(start) > c.answerIn/2 {
				t.Fatalf("answered after %v, not at once", time.Since(start))
			}
			if c.at == 0 {
				env.waitPushes(contract.PushAssistantAnswering, 2)
				env.eng.SuspectedSpam(spamA)
			}
			if v := env.view(env.ios.Device.DeviceID, id); !v.SuspectedSpam {
				t.Fatalf("view %+v", v)
			}
			time.Sleep(50 * time.Millisecond)
			env.eng.PushWait()
			answered := env.pushesOf(contract.PushAssistantAnswering)
			if len(answered) != 2 || env.ast.prepared() != 1 {
				t.Fatalf("%d pushes, %d sessions", len(answered), env.ast.prepared())
			}
			for _, p := range answered {
				if c.spam >= 0 && p.msg.SuspectedSpam != (c.spam == 1) {
					t.Fatalf("push %+v", p.msg)
				}
			}
			s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
			env.waitIdle()
		})
	}
}

// TestSpamLabelWhileAPhonesSendConnects: a phone sent the call (with a
// first name) and the label arrives while the assistant connects: the
// label only. The phone's send stays as it was (SentByOwner, the name),
// and the assistant.answered push says suspected spam.
func TestSpamLabelWhileAPhonesSendConnects(t *testing.T) {
	gated := newGatedAssistant()
	env := newSpamEnv(t, func(c *Config) { c.Assistant = gated })
	id := env.ring("in-p1", spamA)
	env.waitKnown(id)
	env.send(env.ios.Device.DeviceID, id, sentName)
	<-gated.entered
	before := env.view(env.and.Device.DeviceID, id)
	env.eng.SuspectedSpam(spamA)
	if v := env.view(env.and.Device.DeviceID, id); !v.SuspectedSpam || v.Version != before.Version+1 || v.Device != contract.DeviceAssistant {
		t.Fatalf("view %+v", v)
	}
	close(gated.gate)
	var s *fakeSession
	select {
	case s = <-gated.newSession:
	case <-time.After(3 * time.Second):
		t.Fatal("no session prepared")
	}
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if cc := gated.calls[0]; !cc.SentByOwner || cc.ContactName != sentName {
		t.Fatalf("prompt context %+v", cc)
	}
	answered := env.waitPushes(contract.PushAssistantAnswering, 2)
	if len(answered) != 2 {
		t.Fatalf("%d assistant.answered pushes", len(answered))
	}
	for _, p := range answered {
		if !p.msg.SuspectedSpam {
			t.Fatalf("push %+v", p.msg)
		}
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
	if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
		t.Fatalf("logs %v", logs)
	}
	env.noNameStored(id)
}

// TestSpamLabelAssistantCantStart: Link sent the call and OpenAI refuses:
// the call ends assistant_failed (busy, so voicemail), every phone
// cleared, missed in the history (no phone declined it), which keeps the
// label.
func TestSpamLabelAssistantCantStart(t *testing.T) {
	env := newSpamEnv(t, nil)
	env.ast.mu.Lock()
	env.ast.prepareErr = errors.New("dial: connection refused")
	env.ast.mu.Unlock()
	id := env.ring("in-f1", spamA)
	env.waitKnown(id)
	env.eng.SuspectedSpam(spamA)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	c := env.callFor("in-f1")
	if c.EndReason != contract.EndAssistantFailed || !c.SuspectedSpam || c.Assistant != nil {
		t.Fatalf("call %+v", c)
	}
	for _, st := range env.devices(id) {
		if st != contract.DeviceCleared {
			t.Fatalf("devices %v", env.devices(id))
		}
	}
	deadline := time.Now().Add(2 * time.Second)
	for cause, _ := env.ari.hangupCause("in-f1"); cause != contract.CauseUserBusy; cause, _ = env.ari.hangupCause("in-f1") {
		if time.Now().After(deadline) {
			t.Fatalf("cause %d", cause)
		}
		time.Sleep(5 * time.Millisecond)
	}
	if h := env.history(id); !h.SuspectedSpam || h.EndReason != contract.EndAssistantFailed || h.Outcome != contract.OutcomeMissed ||
		h.Device != contract.DeviceCleared || h.Assistant != nil || h.Transcript != "" {
		t.Fatalf("history %+v", h)
	}
	if !strings.Contains(env.logText(), "suspected spam call Link sent it") {
		t.Fatal("no warning for Link's own send")
	}
}

// TestSpamLabelDuringQuietHours: a call the assistant takes at once during
// quiet hours is on its way already: the label only. It still ends
// quiet_hours when the assistant can't start, and no push goes out.
func TestSpamLabelDuringQuietHours(t *testing.T) {
	gated := newGatedAssistant()
	env := newSpamEnv(t, func(c *Config) { c.Assistant = gated })
	env.setReceptionist(true, true)
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, settingsPatch(env.eng.Settings().Version, "on", "", "")); err != nil {
		t.Fatal(err)
	}
	env.eng.PushWait()
	env.apns.reset()
	env.fcm.reset()
	id := env.ring("in-q1", spamA)
	env.waitKnown(id)
	<-gated.entered
	env.eng.SuspectedSpam(spamA)
	if c := env.callFor("in-q1"); !c.SuspectedSpam || c.State != contract.StateRinging {
		t.Fatalf("call %+v", c)
	}
	gated.mu.Lock()
	gated.prepareErr = errors.New("dial: connection refused")
	gated.mu.Unlock()
	close(gated.gate)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if c := env.callFor("in-q1"); c.EndReason != contract.EndQuietHours {
		t.Fatalf("ended %s", c.EndReason)
	}
	if h := env.history(id); !h.SuspectedSpam {
		t.Fatalf("history %+v", h)
	}
	if n := len(env.fcm.Sent()) + len(env.apns.Sent()); n != 0 {
		t.Fatalf("%d pushes during quiet hours", n)
	}
	if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
		t.Fatalf("logs %v", logs)
	}
}

// TestSpamCallPutThroughAndPickup: a call Link sent to the assistant works
// as every call there: the screened ring shows the label, a pickup and an
// owner's hangup before the join keep it, and so does the history.
func TestSpamCallPutThroughAndPickup(t *testing.T) {
	ctx := context.Background()
	env := newSpamEnv(t, nil)
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
	id := env.ring("in-t1", spamA)
	env.waitKnown(id)
	// The ring's pushes leave before the label stops the phones ringing.
	env.eng.PushWait()
	env.eng.SuspectedSpam(spamA)
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)

	// Put through, nobody answers: back to the assistant.
	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(ctx, receptionist.Screening{Reason: "Een offerte"}) }()
	env.waitState(id, contract.StateScreening)
	if v := env.view(ios, id); !v.SuspectedSpam || v.Device != contract.DeviceRinging {
		t.Fatalf("screened ring %+v", v)
	}
	// Two at the first ring, two for the screened one.
	incoming := env.waitPushes(contract.PushCallIncoming, 4)
	if len(incoming) != 4 {
		t.Fatalf("%d call.incoming pushes", len(incoming))
	}
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushCallIncoming)); n != 4 {
		t.Fatalf("%d call.incoming pushes", n)
	}
	for _, p := range incoming {
		if p.msg.SuspectedSpam {
			t.Fatalf("call.incoming carries the label: %+v", p.msg)
		}
	}
	if <-done {
		t.Fatal("put through without a phone")
	}
	env.waitState(id, contract.StateAssistant)

	// A pickup, then the owner hangs up before the join: back again.
	resp, apiErr := env.eng.PickupCall(ctx, and, id)
	if apiErr != nil || !resp.Call.SuspectedSpam || resp.Call.State != contract.StateAnswering {
		t.Fatalf("pickup %+v %v", resp, apiErr)
	}
	h := handOverOf(t, s)
	hang, apiErr := env.eng.HangupCall(ctx, and, id)
	if apiErr != nil || hang.Call.State != contract.StateAssistant || !hang.Call.SuspectedSpam {
		t.Fatalf("hangup %+v %v", hang, apiErr)
	}
	if handOverResult(t, h) {
		t.Fatal("the hand-over said connected")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
	if h := env.history(id); !h.SuspectedSpam {
		t.Fatalf("history %+v", h)
	}
	if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 2 {
		t.Fatalf("%d assistant.answered pushes", n)
	}
}

// TestSpamLabelSurvivesARestart: the label is in the call record and the
// history entry on disk; the Call-ID isn't, so after a restart the same
// Call-ID names no call.
func TestSpamLabelSurvivesARestart(t *testing.T) {
	env := newSpamEnv(t, func(c *Config) { c.Assistant, c.Media = nil, nil })
	and := env.and.Device.DeviceID
	id := env.ring("in-k1", spamA)
	env.waitKnown(id)
	env.eng.SuspectedSpam(spamA)
	env.hangUp("in-k1")
	env.noCallIDStored(spamA)

	e := restartPixel(t, env.testHarness, env.ari)
	e.OnARIConnect(context.Background())
	v, apiErr := e.GetCall(and, id)
	if apiErr != nil || !v.SuspectedSpam || v.State != contract.StateEnded {
		t.Fatalf("after a restart %+v %v", v, apiErr)
	}
	var found bool
	for _, h := range e.ListHistory(and, contract.HistoryQuery{Limit: 10}).Entries {
		if h.CallID == id {
			found = h.SuspectedSpam
		}
	}
	if !found {
		t.Fatal("the history lost the label")
	}
	e.SuspectedSpam(spamA)
	e.mu.RLock()
	known := len(e.pixelCalls)
	e.mu.RUnlock()
	if v2, _ := e.GetCall(and, id); v2.Version != v.Version || known != 0 {
		t.Fatalf("a restart kept the Call-ID: %+v, %d", v2, known)
	}
}

// TestSpamLabelOnRefusedCalls: a Pixel call refused as it arrives (quiet
// hours with the receptionist off, a busy line, no phone to ring) has its
// Call-ID read too, so a label within 60 s of the end marks its history,
// whether it came before the call or after it. No event and no push.
func TestSpamLabelOnRefusedCalls(t *testing.T) {
	ctx := context.Background()
	historyOf := func(env *spamEnv, id contract.CallID) bool {
		env.eng.mu.RLock()
		defer env.eng.mu.RUnlock()
		h := env.eng.state.HistoryRecordFor(id)
		c := env.eng.state.Calls[id]
		if h == nil || c == nil {
			env.t.Fatalf("no record of %s", id)
		}
		return h.SuspectedSpam && c.SuspectedSpam
	}
	t.Run("quiet hours, the label after", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, settingsPatch(env.eng.Settings().Version, "on", "", "")); err != nil {
			t.Fatal(err)
		}
		env.eng.PushWait()
		env.apns.reset()
		env.fcm.reset()
		id := env.ring("in-r1", spamA)
		if c := env.callFor("in-r1"); c.EndReason != contract.EndQuietHours {
			t.Fatalf("end %s", c.EndReason)
		}
		env.eng.SuspectedSpam(spamA)
		if !historyOf(env, id) || !env.history(id).SuspectedSpam {
			t.Fatal("the refused call has no label")
		}
		env.eng.PushWait()
		if n := len(env.fcm.Sent()) + len(env.apns.Sent()); n != 0 {
			t.Fatalf("%d pushes", n)
		}
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" || logs[0]["call_id"] != string(id) {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("a busy line, the label before", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		first := env.ring("in-r2", spamA)
		env.eng.SuspectedSpam(spamB)
		id := env.ring("in-r3", spamB)
		if c := env.callFor("in-r3"); c.EndReason != contract.EndLineBusy {
			t.Fatalf("end %s", c.EndReason)
		}
		if !historyOf(env, id) {
			t.Fatal("the refused call has no label")
		}
		if v := env.view(env.and.Device.DeviceID, first); v.SuspectedSpam || v.Device != contract.DeviceRinging {
			t.Fatalf("the ringing call changed: %+v", v)
		}
		env.hangUp("in-r2")
		if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" || logs[0]["call_id"] != string(id) {
			t.Fatalf("logs %v", logs)
		}
	})
	t.Run("no phone to ring", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		for _, d := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
			if apiErr := env.eng.RevokeDevice(ctx, d, true); apiErr != nil {
				t.Fatal(apiErr)
			}
		}
		id := env.ring("in-r4", spamC)
		if c := env.callFor("in-r4"); c.EndReason != contract.EndNoDevices {
			t.Fatalf("end %s", c.EndReason)
		}
		env.eng.SuspectedSpam(spamC)
		if !historyOf(env, id) {
			t.Fatal("the refused call has no label")
		}
	})
}

// TestSpamLabelEarlyWindowCountsTheArrival: the 15 s a label waits run to
// the moment its call arrives. (A clock the test moves.)
func TestSpamLabelEarlyWindowCountsTheArrival(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 15, 14, 0, 0, 0, time.UTC)}
	env := newSpamEnv(t, func(c *Config) { c.Now = clock.Now; c.Assistant, c.Media = nil, nil })
	and := env.and.Device.DeviceID

	// The call arrives 14.9 s after the label; a prune just before keeps
	// the label.
	env.eng.SuspectedSpam(spamA)
	clock.Add(14900 * time.Millisecond)
	env.eng.mu.Lock()
	env.eng.pruneSpamLocked(env.eng.now())
	env.eng.mu.Unlock()
	id := env.ring("in-v1", spamA)
	if v := env.view(and, id); !v.SuspectedSpam {
		t.Fatalf("a call that arrived in time lost its label: %+v", v)
	}
	env.hangUp("in-v1")

	// A call that arrives 15.1 s after its label is too late, though the
	// label is still kept a little longer.
	env.eng.SuspectedSpam(spamB)
	clock.Add(15100 * time.Millisecond)
	id2 := env.ring("in-v2", spamB)
	if v := env.view(and, id2); v.SuspectedSpam {
		t.Fatalf("a call 15.1 s late took the label: %+v", v)
	}
	env.hangUp("in-v2")
	if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" || logs[0]["call_id"] != string(id) {
		t.Fatalf("logs %v", logs)
	}
}

// TestSpamLabelReusedCallID: should two Pixel calls have the same Call-ID,
// the label goes to the one still live, else to the one that arrived
// last.
func TestSpamLabelReusedCallID(t *testing.T) {
	env := newSpamEnv(t, func(c *Config) { c.Assistant, c.Media = nil, nil })
	and := env.and.Device.DeviceID

	old := env.ring("in-u1", spamA)
	env.hangUp("in-u1")
	live := env.ring("in-u2", spamA)
	env.eng.SuspectedSpam(spamA)
	if v := env.view(and, live); !v.SuspectedSpam {
		t.Fatalf("the live call has no label: %+v", v)
	}
	if h := env.history(old); h.SuspectedSpam {
		t.Fatal("the ended call took the label")
	}
	env.hangUp("in-u2")

	first := env.ring("in-u3", spamB)
	env.hangUp("in-u3")
	last := env.ring("in-u4", spamB)
	env.hangUp("in-u4")
	env.eng.SuspectedSpam(spamB)
	if env.history(first).SuspectedSpam || !env.history(last).SuspectedSpam {
		t.Fatal("the label did not go to the call that arrived last")
	}
}

// TestSpamSendNamesNoContact: Link's own send never gives the assistant a
// name, not even the one the contacts know for the caller: when it starts
// the run, and when the receptionist's own run had prepared a session with
// that name (it is prepared again without it).
func TestSpamSendNamesNoContact(t *testing.T) {
	const known = "+31612345678" // The ContactName hook knows Jan de Vries.
	contexts := func(env *spamEnv) []receptionist.CallContext {
		env.ast.mu.Lock()
		defer env.ast.mu.Unlock()
		return append([]receptionist.CallContext(nil), env.ast.calls...)
	}
	t.Run("Link starts the run", func(t *testing.T) {
		env := newSpamEnv(t, nil)
		id := env.ringFrom("in-n1", spamA, known)
		env.eng.SuspectedSpam(spamA)
		s := env.session()
		env.running(s)
		env.waitState(id, contract.StateAssistant)
		if cc := contexts(env); len(cc) != 1 || cc[0].ContactName != "" || cc[0].SentByOwner {
			t.Fatalf("prompt contexts %+v", cc)
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
		env.waitIdle()
	})
	t.Run("the receptionist prepared with the name", func(t *testing.T) {
		env := newSpamEnv(t, func(c *Config) {
			c.AssistantAnswerAfter = 3 * time.Second
			c.AssistantPrepareAhead = 2900 * time.Millisecond // Prepares at 100 ms.
		})
		env.setReceptionist(true, true)
		id := env.ringFrom("in-n2", spamB, known)
		env.session()
		if cc := contexts(env); len(cc) != 1 || cc[0].ContactName != "Jan de Vries" {
			t.Fatalf("the receptionist's own session %+v", cc)
		}
		start := time.Now()
		env.eng.SuspectedSpam(spamB)
		s := env.session()
		env.running(s)
		env.waitState(id, contract.StateAssistant)
		if time.Since(start) > time.Second {
			t.Fatal("the assistant waited for its own time")
		}
		if cc := contexts(env); len(cc) != 2 || cc[1].ContactName != "" || cc[1].SentByOwner {
			t.Fatalf("prompt contexts %+v", cc)
		}
		s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
		env.waitIdle()
	})
}

// TestSpamLabelWhileTheReceptionistAnswers: the receptionist's own run
// reached its answer time and makes its media channel with a session
// prepared with the contacts' name: a label then only labels the call. It
// is on its way to the assistant already, so Link never sends it, and the
// session answers as for any call the receptionist answers on its own.
func TestSpamLabelWhileTheReceptionistAnswers(t *testing.T) {
	const known = "+31612345678" // The ContactName hook knows Jan de Vries.
	env := newSpamEnv(t, nil)
	env.setReceptionist(true, true)
	hold, entered := make(chan struct{}), make(chan struct{}, 1)
	env.media.mu.Lock()
	env.media.hold, env.media.entered = hold, entered
	env.media.mu.Unlock()
	defer func() {
		select {
		case <-hold:
		default:
			close(hold)
		}
	}()
	id := env.ringFrom("in-m1", spamA, known)
	s := env.session()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("no media channel made")
	}
	before := env.view(env.and.Device.DeviceID, id)
	env.eng.SuspectedSpam(spamA)
	if v := env.view(env.and.Device.DeviceID, id); !v.SuspectedSpam || v.Device != contract.DeviceRinging || v.Version != before.Version+1 {
		t.Fatalf("labelled view %+v", v)
	}
	close(hold)
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	env.ast.mu.Lock()
	calls := append([]receptionist.CallContext(nil), env.ast.calls...)
	env.ast.mu.Unlock()
	if len(calls) != 1 || calls[0].ContactName != "Jan de Vries" || calls[0].SentByOwner {
		t.Fatalf("prompt contexts %+v", calls)
	}
	answered := env.waitPushes(contract.PushAssistantAnswering, 2)
	if len(answered) != 2 {
		t.Fatalf("%d assistant.answered pushes", len(answered))
	}
	for _, p := range answered {
		if !p.msg.SuspectedSpam {
			t.Fatalf("push %+v", p.msg)
		}
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
	if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
		t.Fatalf("logs %v", logs)
	}
}

// TestSpamLabelKeepsProtectedCallsRinging: Google Phone's label can be
// wrong, so it only marks a call from a Favourite (whatever its rule) or a
// call whose rule is ring (a selected number, everyone else, and a
// Favourite ringing through quiet hours): the phones keep ringing, Link
// prepares no session, and a phone can still send the call itself. A
// selected number whose rule isn't ring, and every other caller, still go
// to the assistant.
func TestSpamLabelKeepsProtectedCallsRinging(t *testing.T) {
	const (
		favourite = "+31611111111"
		selected  = "+31622222222"
	)
	cases := []struct {
		about   string
		caller  string
		ai      contract.AISettingsPatch
		quiet   bool
		protect bool
	}{
		{"favourite, usual rule", favourite, contract.AISettingsPatch{FavouritesRule: ptr(contract.RuleNormal)}, false, true},
		{"favourite, ring", favourite, contract.AISettingsPatch{FavouritesRule: ptr(contract.RuleRing)}, false, true},
		{"favourite through quiet hours", favourite, contract.AISettingsPatch{FavouritesBreakQuiet: ptr(true)}, true, true},
		{"selected number, ring", selected, contract.AISettingsPatch{KnownNumbers: ptr([]string{selected}),
			KnownRule: ptr(contract.RuleRing)}, false, true},
		{"everyone else, ring", spamCaller, contract.AISettingsPatch{UnknownRule: ptr(contract.RuleRing)}, false, true},
		{"selected number, usual rule", selected, contract.AISettingsPatch{KnownNumbers: ptr([]string{selected})}, false, false},
		{"everyone else, usual rule", spamCaller, contract.AISettingsPatch{RetentionDays: ptr(30)}, false, false},
	}
	for _, tc := range cases {
		t.Run(tc.about, func(t *testing.T) {
			env := newSpamEnv(t, nil)
			e := env.eng
			ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
			if _, err := e.PutFavourites(and, contract.PutFavouritesRequest{Favourites: []contract.FavouriteEntry{{Number: favourite}}}); err != nil {
				t.Fatal(err)
			}
			ai := tc.ai
			if _, err := e.PatchSettings(and, contract.PatchSettingsRequest{Version: ptr(e.Settings().Version), AI: &ai}); err != nil {
				t.Fatal(err)
			}
			if tc.quiet {
				if _, err := e.PatchSettings(and, settingsPatch(e.Settings().Version, "on", "", "")); err != nil {
					t.Fatal(err)
				}
			}
			id := env.ringFrom("in-p1", spamA, tc.caller)
			env.waitKnown(id)
			env.eng.SuspectedSpam(spamA)
			if !tc.protect {
				s := env.session()
				env.running(s)
				env.waitState(id, contract.StateAssistant)
				s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft, Transcript: []receptionist.Segment{}}
				env.waitState(id, contract.StateEnded)
				if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "assistant" {
					t.Fatalf("logs %v", logs)
				}
				return
			}

			for dev, v := range env.views(id) {
				if v.State != contract.StateRinging || v.Device != contract.DeviceRinging || !v.SuspectedSpam {
					t.Fatalf("%s's view %+v", dev, v)
				}
			}
			time.Sleep(100 * time.Millisecond)
			if n := env.ast.prepared(); n != 0 {
				t.Fatalf("%d sessions prepared for a protected call", n)
			}
			if logs := env.spamLogs(); len(logs) != 1 || logs[0]["spam_action"] != "label" {
				t.Fatalf("logs %v", logs)
			}

			// A phone may still send it.
			if v := env.send(ios, id, ""); v.Device != contract.DeviceAssistant || !v.SuspectedSpam {
				t.Fatalf("send %+v", v)
			}
			s := env.session()
			env.running(s)
			env.waitState(id, contract.StateAssistant)
			if cc := env.ast.calls[0]; !cc.SentByOwner {
				t.Fatalf("prompt context %+v", cc)
			}
			s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft, Transcript: []receptionist.Segment{}}
			env.waitState(id, contract.StateEnded)
			env.waitIdle()
			if h := env.history(id); !h.SuspectedSpam || h.Assistant == nil {
				t.Fatalf("history %+v", h)
			}
			env.noCallIDStored(spamA)
			env.noPrivateLogs(tc.caller)
		})
	}
}

// TestSpamProtected fixes which calls a label may only mark.
func TestSpamProtected(t *testing.T) {
	favs := []string{"+31611111111"}
	allowed := func(n string) contract.RemoteParty {
		return contract.RemoteParty{Number: n, Presentation: contract.PresentationAllowed}
	}
	cases := []struct {
		about  string
		remote contract.RemoteParty
		rule   string
		want   bool
	}{
		{"favourite, normal", allowed("+31611111111"), contract.RuleNormal, true},
		{"favourite, assistant", allowed("+31611111111"), contract.RuleAssistant, true},
		{"anyone, ring", allowed("+31622222222"), contract.RuleRing, true},
		{"withheld, ring", contract.RemoteParty{Presentation: contract.PresentationRestricted}, contract.RuleRing, true},
		{"anyone, normal", allowed("+31622222222"), contract.RuleNormal, false},
		{"anyone, assistant", allowed("+31622222222"), contract.RuleAssistant, false},
		{"withheld favourite number", contract.RemoteParty{Number: "+31611111111", Presentation: contract.PresentationRestricted},
			contract.RuleNormal, false},
	}
	for _, tc := range cases {
		if got := spamProtected(tc.remote, favs, tc.rule); got != tc.want {
			t.Errorf("%s: spamProtected = %v, want %v", tc.about, got, tc.want)
		}
	}
}
