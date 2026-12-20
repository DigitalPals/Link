package engine

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

// The first name the tests send: it must never reach a log, a push, a
// call view, the history or the state file.
const sentName = "Marieke"

func sentJSON(t *testing.T, v any) string {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// gatedAssistant holds Prepare until the test lets it go (or the run's
// context ends), so a test can act while the session is being prepared.
type gatedAssistant struct {
	*fakeAssistant
	gate    chan struct{}
	entered chan receptionist.CallContext
}

func newGatedAssistant() *gatedAssistant {
	return &gatedAssistant{fakeAssistant: newFakeAssistant(), gate: make(chan struct{}), entered: make(chan receptionist.CallContext, 8)}
}

func (g *gatedAssistant) Prepare(ctx context.Context, call receptionist.CallContext, h receptionist.Handler) (AssistantSession, error) {
	g.entered <- call
	select {
	case <-g.gate:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	return g.fakeAssistant.Prepare(ctx, call, h)
}

// gatedMedia holds the media channel's creation until the test lets it go.
type gatedMedia struct {
	*fakeMedia
	gate    chan struct{}
	entered chan struct{}
}

func (g *gatedMedia) CreateExternalMedia(ctx context.Context, p ari.ExternalMediaParams) (*ari.Channel, error) {
	g.entered <- struct{}{}
	<-g.gate
	return g.fakeMedia.CreateExternalMedia(ctx, p)
}

// withAlertToken gives the iPhone an alert token, so it gets alert pushes.
func (env *assistantEnv) withAlertToken() {
	env.t.Helper()
	reg := contract.PushRegistration{Provider: contract.PushAPNsVoIP, Token: strings.Repeat("a1", 32), Environment: contract.APNsProduction,
		AlertToken: strings.Repeat("b2", 32)}
	if _, apiErr := env.eng.RegisterPush(env.ios.Device.DeviceID, reg); apiErr != nil {
		env.t.Fatal(apiErr)
	}
}

func (env *assistantEnv) send(dev contract.DeviceID, id contract.CallID, name string) contract.CallView {
	env.t.Helper()
	resp, apiErr := env.eng.SendToAssistant(context.Background(), dev, id, name)
	if apiErr != nil {
		env.t.Fatalf("SendToAssistant: %v", apiErr)
	}
	if fe := resp.Call.Validate(); fe != nil {
		env.t.Fatalf("view invalid: %v %+v", fe, resp.Call)
	}
	return resp.Call
}

func (env *assistantEnv) refused(dev contract.DeviceID, id contract.CallID, want contract.ErrorCode) {
	env.t.Helper()
	resp, apiErr := env.eng.SendToAssistant(context.Background(), dev, id, sentName)
	if apiErr == nil || apiErr.Code != want {
		env.t.Fatalf("SendToAssistant: %+v %v, want %s", resp, apiErr, want)
	}
}

// devices is every device's relation to the call.
func (env *assistantEnv) devices(id contract.CallID) map[contract.DeviceID]contract.DeviceCallState {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	out := map[contract.DeviceID]contract.DeviceCallState{}
	if c := env.eng.state.Calls[id]; c != nil {
		for d, st := range c.Devices {
			out[d] = st
		}
	}
	return out
}

// noNameStored checks that the first name is in no call view, history
// entry, push, state file or log.
func (env *assistantEnv) noNameStored(id contract.CallID) {
	env.t.Helper()
	env.waitIdle()
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if v, err := env.eng.GetCall(dev, id); err == nil && strings.Contains(sentJSON(env.t, v), sentName) {
			env.t.Fatalf("the view holds the name: %+v", v)
		}
	}
	if strings.Contains(sentJSON(env.t, env.eng.ListHistory(env.and.Device.DeviceID, contract.HistoryQuery{Limit: 50})), sentName) {
		env.t.Fatal("the history holds the name")
	}
	for _, p := range append(env.fcm.Sent(), env.apns.Sent()...) {
		if strings.Contains(sentJSON(env.t, p.msg), sentName) {
			env.t.Fatalf("a push holds the name: %+v", p.msg)
		}
	}
	env.eng.Flush()
	_ = filepath.Walk(filepath.Join(env.dir, "state"), func(path string, info os.FileInfo, err error) error {
		if err != nil || info.IsDir() {
			return nil
		}
		b, _ := os.ReadFile(path)
		if strings.Contains(string(b), sentName) {
			env.t.Fatalf("%s holds the name", path)
		}
		return nil
	})
	env.noPrivateLogs(sentName)
}

// TestSendToAssistant: with the receptionist off, the iPhone sends the
// ringing call with a first name. Every phone stops ringing at once
// (device assistant, call.ended reason assistant to Android) while the
// state stays ringing; answer and decline are refused while it connects;
// the session is prepared with the name and SentByOwner and answers at
// once; every phone gets assistant.answered once; repeats change nothing.
// The name goes only into the prompt.
func TestSendToAssistant(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.setReceptionist(false, true)
	env.withAlertToken()
	if !env.eng.Settings().Receptionist.Available {
		t.Fatal("receptionist.available false with an assistant")
	}
	events, unsub := env.eng.SSE().Subscribe(env.and.Device.DeviceID)
	defer unsub()
	env.simulateInbound("trunk-s1", "+31612345678")
	id := env.callID("trunk-s1")
	time.Sleep(50 * time.Millisecond)
	if env.ast.prepared() != 0 {
		t.Fatal("the receptionist is off, yet a session was prepared")
	}
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID

	start := time.Now()
	v := env.send(ios, id, sentName)
	if v.State != contract.StateRinging || v.Device != contract.DeviceAssistant || v.Assistant != nil || v.RingExpiresAt == nil {
		t.Fatalf("send view %+v", v)
	}
	// (The assistant may have answered already: it does so at once.)
	if v2 := env.view(and, id); v2.Device != contract.DeviceAssistant || v2.Version < v.Version {
		t.Fatalf("other phone %+v", v2)
	}
	// The other phone hears of it on its stream.
	deadline := time.After(2 * time.Second)
	for seen := false; !seen; {
		select {
		case ev := <-events:
			var cv contract.CallView
			if ev.Type == contract.EventCall && json.Unmarshal(ev.Data, &cv) == nil && cv.CallID == id && cv.Device == contract.DeviceAssistant {
				seen = true
			}
		case <-deadline:
			t.Fatal("no call event with device assistant")
		}
	}

	// It answers at once with the name, as sent by Alex.
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if d := time.Since(start); d > time.Second {
		t.Fatalf("answered after %v", d)
	}
	if cc := env.ast.calls[0]; cc.ContactName != sentName || !cc.SentByOwner || cc.QuietHours || cc.OwnerUnreachable ||
		!cc.CanPutThrough() || cc.Time.Location().String() != contract.SettingsTimeZone {
		t.Fatalf("call context %+v", cc)
	}
	for _, dev := range []contract.DeviceID{ios, and} {
		if v := env.view(dev, id); v.Device != contract.DeviceAssistant || v.Assistant == nil {
			t.Fatalf("view after the answer %+v", v)
		}
	}

	// Android stopped ringing once; both phones learn the assistant answered.
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 || ended[0].target.DeviceID != and ||
		ended[0].msg.Reason != contract.PushAssistantAnswered || ended[0].msg.Screened {
		t.Fatalf("call.ended %+v", ended)
	}
	answered := env.waitPushes(contract.PushAssistantAnswering, 2)
	if len(answered) != 2 {
		t.Fatalf("assistant.answered %+v", answered)
	}
	for _, p := range answered {
		m := p.msg
		if m.CallID != id || m.Validate() != nil || m.ExpiresAt != time.UnixMilli(m.SentAtMS).Add(contract.AssistantAnsweringPushTTL).Unix() ||
			m.Caller != "" || m.Reason != "" {
			t.Fatalf("push %+v", m)
		}
		if p.target.DeviceID == ios && !p.target.Alert {
			t.Fatalf("the iPhone's push went to its VoIP token: %+v", p.target)
		}
	}

	// Repeats change nothing.
	before := env.view(ios, id)
	if again := env.send(and, id, "Other"); again.State != contract.StateAssistant || again.Version != before.Version {
		t.Fatalf("repeat %+v", again)
	}
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 2 || env.ast.prepared() != 1 {
		t.Fatalf("%d assistant.answered pushes, %d sessions after a repeat", n, env.ast.prepared())
	}

	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	if h := env.history(id); h.Outcome != contract.OutcomeAssistant || h.EndReason != contract.EndAssistant ||
		h.Device != contract.DeviceAssistant || h.Assistant == nil {
		t.Fatalf("history %+v", h)
	}
	if n := len(env.pushesOf(contract.PushCallEnded)); n != 1 {
		t.Fatalf("%d call.ended pushes", n)
	}
	env.noNameStored(id)
	if logs := env.logText(); !strings.Contains(logs, `"assistant_step":"sent"`) || !strings.Contains(logs, `"first_name_given":true`) {
		t.Fatalf("no send in the logs:\n%s", logs)
	}
}

// TestSendToAssistantConnecting: while the call goes to the assistant,
// answer and decline are 409 invalid_call_state from every phone.
func TestSendToAssistantConnecting(t *testing.T) {
	ast := newGatedAssistant()
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = ast })
	env.ast = ast.fakeAssistant
	env.setReceptionist(false, true)
	env.simulateInbound("trunk-c1", "+31687654321") // not in the contact hook
	id := env.callID("trunk-c1")
	env.send(env.and.Device.DeviceID, id, "")
	<-ast.entered
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, apiErr := env.eng.AnswerCall(context.Background(), dev, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
			t.Fatalf("answer while connecting: %v", apiErr)
		}
		if _, apiErr := env.eng.DeclineCall(context.Background(), dev, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
			t.Fatalf("decline while connecting: %v", apiErr)
		}
		// Sending it again is a repeat.
		if v := env.send(dev, id, sentName); v.State != contract.StateRinging || v.Device != contract.DeviceAssistant {
			t.Fatalf("repeat while connecting %+v", v)
		}
	}
	close(ast.gate)
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if cc := ast.calls[0]; cc.ContactName != "" || !cc.SentByOwner {
		t.Fatalf("a repeat changed the name: %+v", cc)
	}
}

// TestSendToAssistantReceptionistRun: with the receptionist on, a send
// cuts its run's waits short. A session prepared before the send is
// reused when no name came with it, and prepared again with the name
// otherwise; a send before the prepare time prepares once, with the name.
func TestSendToAssistantReceptionistRun(t *testing.T) {
	slow := func(c *Config) {
		c.AssistantAnswerAfter = 4 * time.Second
		c.AssistantPrepareAhead = 3800 * time.Millisecond // prepared at 200 ms
	}
	cases := []struct {
		about       string
		name        string
		waitPrepare bool
		prepares    int
	}{
		{"prepared, no name: reused", "", true, 1},
		{"prepared, a name: prepared again", sentName, true, 2},
		{"not yet prepared, a name", sentName, false, 1},
	}
	for _, tc := range cases {
		t.Run(tc.about, func(t *testing.T) {
			env := newAssistantEnv(t, slow)
			env.simulateInbound("trunk-r1", "+31687654321")
			id := env.callID("trunk-r1")
			var first *fakeSession
			if tc.waitPrepare {
				first = env.session()
			}
			start := time.Now()
			env.send(env.ios.Device.DeviceID, id, tc.name)
			env.waitState(id, contract.StateAssistant)
			if d := time.Since(start); d > time.Second {
				t.Fatalf("answered after %v, not at once", d)
			}
			env.ast.mu.Lock()
			calls := append([]receptionist.CallContext(nil), env.ast.calls...)
			sessions := append([]*fakeSession(nil), env.ast.sessions...)
			env.ast.mu.Unlock()
			if len(calls) != tc.prepares {
				t.Fatalf("%d sessions prepared, want %d", len(calls), tc.prepares)
			}
			last := sessions[len(sessions)-1]
			if tc.name != "" && (calls[len(calls)-1].ContactName != tc.name || !calls[len(calls)-1].SentByOwner) {
				t.Fatalf("answering session %+v", calls[len(calls)-1])
			}
			if first != nil && tc.prepares == 2 && !first.closed.Load() {
				t.Fatal("the session without the name stayed open")
			}
			if last.connected.Load() == nil || env.media.count() != 1 {
				t.Fatalf("media %d", env.media.count())
			}
			last.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
			env.waitState(id, contract.StateEnded)
			env.waitIdle()
		})
	}
}

// TestSendToAssistantAtAutomaticAnswer: a send that arrives while the
// receptionist's own answer makes its media channel rides along: one
// session, one media channel, the call with the assistant.
func TestSendToAssistantAtAutomaticAnswer(t *testing.T) {
	media := &gatedMedia{fakeMedia: &fakeMedia{}, gate: make(chan struct{}), entered: make(chan struct{}, 4)}
	env := newAssistantEnv(t, func(c *Config) { c.Media = media })
	env.withAlertToken()
	env.simulateInbound("trunk-m1", "+31687654321")
	id := env.callID("trunk-m1")
	<-media.entered // the automatic answer is under way
	if v := env.send(env.ios.Device.DeviceID, id, sentName); v.State != contract.StateRinging || v.Device != contract.DeviceAssistant {
		t.Fatalf("send %+v", v)
	}
	close(media.gate)
	env.waitState(id, contract.StateAssistant)
	s := env.session()
	env.running(s)
	if env.ast.prepared() != 1 || media.count() != 1 {
		t.Fatalf("%d sessions, %d media channels", env.ast.prepared(), media.count())
	}
	if ended := env.waitPushes(contract.PushCallEnded, 1); len(ended) != 1 {
		t.Fatalf("call.ended %+v", ended)
	}
	if n := len(env.waitPushes(contract.PushAssistantAnswering, 2)); n != 2 {
		t.Fatalf("%d assistant.answered pushes", n)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushCallEnded)); n != 1 {
		t.Fatalf("%d call.ended pushes", n)
	}
}

// TestSendToAssistantFails: when the assistant can't start (OpenAI
// refuses, the media channel fails, or it is too late for Odido's
// voicemail) the call ends assistant_failed: busy (cause 17, so Odido's
// voicemail), every phone cleared, in the history as missed without the
// assistant's part or a transcript, never as a decline; no second
// call.ended, no assistant.answered and no assistant.message.
func TestSendToAssistantFails(t *testing.T) {
	cases := []struct {
		about string
		cfg   func(*Config)
		mod   func(*assistantEnv)
		step  string
	}{
		{"prepare", nil, func(env *assistantEnv) {
			env.ast.mu.Lock()
			env.ast.prepareErr = errors.New("dial: connection refused")
			env.ast.mu.Unlock()
		}, "prepare"},
		{"media", nil, func(env *assistantEnv) {
			env.media.mu.Lock()
			env.media.err = errors.New("ari: 500")
			env.media.mu.Unlock()
		}, "media"},
		{"too late", func(c *Config) { c.AssistantLatestAnswer = time.Nanosecond }, func(*assistantEnv) {}, "too_late"},
	}
	for _, tc := range cases {
		t.Run(tc.about, func(t *testing.T) {
			env := newAssistantEnv(t, tc.cfg)
			env.setReceptionist(false, true)
			tc.mod(env)
			env.simulateInbound("trunk-f1", "+31612345678")
			id := env.callID("trunk-f1")
			env.send(env.ios.Device.DeviceID, id, sentName)
			env.waitState(id, contract.StateEnded)
			env.waitIdle()
			// The fallback forgets the run before its hangups run.
			waitFor(t, "the trunk's hangup", func() bool { _, ok := env.ari.hangupCause("trunk-f1"); return ok })
			c := env.callFor(string(id))
			if c.EndReason != contract.EndAssistantFailed || c.Assistant != nil {
				t.Fatalf("call %+v", c)
			}
			if cause, _ := env.ari.hangupCause("trunk-f1"); cause != contract.CauseUserBusy {
				t.Fatalf("trunk cause %d", cause)
			}
			for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
				if v := env.view(dev, id); v.Device != contract.DeviceCleared || v.EndReason != contract.EndAssistantFailed || v.Assistant != nil {
					t.Fatalf("view %+v", v)
				}
				if h := env.historyFor(dev, id); h.Outcome != contract.OutcomeMissed || h.EndReason != contract.EndAssistantFailed ||
					h.Device != contract.DeviceCleared || h.Assistant != nil || h.Transcript != "" || h.Summary != "" {
					t.Fatalf("history %+v", h)
				}
			}
			env.noTranscript(id)
			env.eng.PushWait()
			if n := len(env.pushesOf(contract.PushCallEnded)); n != 1 {
				t.Fatalf("%d call.ended pushes", n)
			}
			if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 0 {
				t.Fatalf("%d assistant.answered pushes", n)
			}
			if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
				t.Fatalf("%d assistant.message pushes", n)
			}
			if _, ok := env.ari.hangupCause(store.AssistantChannelID(id)); tc.step == "media" && ok {
				t.Fatal("hung up a media channel that was never made")
			}
			if logs := env.logText(); !strings.Contains(logs, `"assistant_step":"`+tc.step+`"`) ||
				!strings.Contains(logs, "it ends assistant_failed") {
				t.Fatalf("logs:\n%s", logs)
			}
			env.noNameStored(id)
		})
	}
}

// TestSendToAssistantUnavailable: without an OpenAI key the answer is 503
// assistant_unavailable and nothing changes: the call keeps ringing.
// receptionist.available is false.
func TestSendToAssistantUnavailable(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = nil })
	if env.eng.Settings().Receptionist.Available {
		t.Fatal("receptionist.available true without an assistant")
	}
	env.simulateInbound("trunk-u1", "+31612345678")
	id := env.callID("trunk-u1")
	before := env.view(env.ios.Device.DeviceID, id)
	env.refused(env.ios.Device.DeviceID, id, contract.ErrAssistantUnavailable)
	after := env.view(env.ios.Device.DeviceID, id)
	if after.Version != before.Version || after.Device != contract.DeviceRinging || after.State != contract.StateRinging {
		t.Fatalf("a refused send changed the call: %+v", after)
	}
	if _, apiErr := env.eng.DeclineCall(context.Background(), env.ios.Device.DeviceID, id); apiErr != nil {
		t.Fatalf("decline after 503: %v", apiErr)
	}
}

// TestSendToAssistantRefused: the other answers, each changing nothing.
func TestSendToAssistantRefused(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.setReceptionist(false, true)
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID

	// Not a call, or not one this phone can see.
	env.refused(ios, contract.CallID("nope"), contract.ErrNotFound)
	env.refused(ios, contract.NewCallID(), contract.ErrNotFound)
	env.simulateInbound("trunk-x1", "+31612345678")
	id := env.callID("trunk-x1")
	late := env.enrollDevice("Pixel 9", contract.PlatformAndroid)
	env.refused(late.Device.DeviceID, id, contract.ErrNotFound)

	// This phone declined it; then another phone answers it: the winner
	// can't send it, nor can the phone that declined.
	if _, apiErr := env.eng.DeclineCall(context.Background(), ios, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.refused(ios, id, contract.ErrCallDeclined)
	resp, apiErr := env.eng.AnswerCall(context.Background(), and, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.refused(and, id, contract.ErrInvalidCallState)
	env.simulateJoin("dev-x1", and, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	env.refused(and, id, contract.ErrInvalidCallState)
	env.refused(ios, id, contract.ErrCallDeclined)

	// Ended.
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-x1"}})
	env.waitState(id, contract.StateEnded)
	env.refused(and, id, contract.ErrCallEnded)

	// Answered elsewhere.
	env.simulateInbound("trunk-x2", "+31612345678")
	id2 := env.callID("trunk-x2")
	if _, apiErr := env.eng.AnswerCall(context.Background(), and, id2); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.refused(ios, id2, contract.ErrAnsweredElsewhere)
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-x2"}})
	env.waitState(id2, contract.StateEnded)
	env.refused(ios, id2, contract.ErrCallEnded)
	env.waitIdle()
	if env.ast.prepared() != 0 {
		t.Fatal("a refused send prepared a session")
	}
	if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 0 {
		t.Fatalf("%d assistant.answered pushes", n)
	}
}

// TestSendToAssistantScreening: during the screened ring the phones
// decline instead; a send is a repeat that changes nothing.
func TestSendToAssistantScreening(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	env.simulateInbound("trunk-p1", "+31612345678")
	id := env.callID("trunk-p1")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	go s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Offerte"})
	env.waitState(id, contract.StateScreening)
	before := env.view(env.ios.Device.DeviceID, id)
	if v := env.send(env.ios.Device.DeviceID, id, sentName); v.State != contract.StateScreening || v.Version != before.Version ||
		v.Device != contract.DeviceRinging {
		t.Fatalf("send during screening %+v", v)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
}

// TestSendToAssistantCallerHangsUp: the caller hangs up while the session
// is prepared: the call ends caller_cancelled with the phones cleared,
// and no media channel is made.
func TestSendToAssistantCallerHangsUp(t *testing.T) {
	ast := newGatedAssistant()
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = ast })
	env.ast = ast.fakeAssistant
	env.setReceptionist(false, true)
	env.withAlertToken()
	env.simulateInbound("trunk-h1", "+31612345678")
	id := env.callID("trunk-h1")
	env.send(env.ios.Device.DeviceID, id, sentName)
	<-ast.entered
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-h1"}})
	env.waitState(id, contract.StateEnded)
	close(ast.gate)
	env.waitIdle()
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if v := env.view(dev, id); v.EndReason != contract.EndCallerCancelled || v.Device != contract.DeviceCleared {
			t.Fatalf("view %+v", v)
		}
	}
	if h := env.history(id); h.Outcome != contract.OutcomeMissed || h.Device != contract.DeviceCleared {
		t.Fatalf("history %+v", h)
	}
	if env.media.count() != 0 || len(env.pushesOf(contract.PushAssistantAnswering)) != 0 {
		t.Fatalf("media %d, pushes %+v", env.media.count(), env.pushesOf(contract.PushAssistantAnswering))
	}
	if n := len(env.pushesOf(contract.PushCallEnded)); n != 1 {
		t.Fatalf("%d call.ended pushes", n)
	}
}

// TestSendToAssistantRestart: the service stops while a sent call
// connects; the restarted engine ends it service_restart with the phones
// cleared (the assistant never had it), and its views and history entry
// are valid.
func TestSendToAssistantRestart(t *testing.T) {
	ast := newGatedAssistant()
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = ast })
	env.ast = ast.fakeAssistant
	env.setReceptionist(false, true)
	env.simulateInbound("trunk-rs", "+31612345678")
	id := env.callID("trunk-rs")
	env.send(env.ios.Device.DeviceID, id, sentName)
	<-ast.entered
	env.eng.Close()

	fs, st, err := store.Open(env.dir + "/state")
	if err != nil {
		t.Fatal(err)
	}
	saved := st.Calls[id]
	if saved == nil || saved.State != contract.StateRinging || saved.Devices[env.and.Device.DeviceID] != contract.DeviceAssistant {
		t.Fatalf("saved %+v", saved)
	}
	eng2 := New(Config{Logger: env.eng.log, Assistant: newFakeAssistant(), Media: &fakeMedia{}}, fs, st, newFakeARI(), nil, nil)
	defer eng2.Close()
	eng2.OnARIConnect(context.Background())
	eng2.mu.RLock()
	c := eng2.state.Calls[id]
	h := eng2.state.HistoryRecordFor(id)
	eng2.mu.RUnlock()
	if c.State != contract.StateEnded || c.EndReason != contract.EndServiceRestart || h == nil {
		t.Fatalf("after restart %+v %+v", c, h)
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		v, apiErr := eng2.GetCall(dev, id)
		if apiErr != nil || v.Validate() != nil || v.Device != contract.DeviceCleared {
			t.Fatalf("view after restart %+v %v", v, apiErr)
		}
		if e := h.EntryFor(dev); e.Validate() != nil || e.Device != contract.DeviceCleared {
			t.Fatalf("history after restart %+v", e)
		}
	}
}

// TestAssistantAnsweredPush: the assistant.answered push goes to every
// enabled phone with a push token when the assistant answers on its own,
// once per call (not again when a put-through comes back), and never for a
// call that arrived during quiet hours.
func TestAssistantAnsweredPush(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.withAlertToken()
	env.simulateInbound("trunk-a1", "+31612345678")
	id := env.callID("trunk-a1")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	pushes := env.waitPushes(contract.PushAssistantAnswering, 2)
	targets := map[contract.DeviceID]bool{}
	for _, p := range pushes {
		targets[p.target.DeviceID] = true
		if b, err := p.msg.AlertBody(); p.target.Alert && (err != nil || b.APS.Alert.Title != contract.AssistantAnsweringAlertTitle) {
			t.Fatalf("alert body %+v %v", b, err)
		}
	}
	if len(pushes) != 2 || !targets[env.ios.Device.DeviceID] || !targets[env.and.Device.DeviceID] {
		t.Fatalf("assistant.answered %+v", pushes)
	}

	// A put-through nobody takes comes back: no second push.
	if s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Offerte"}) {
		t.Fatal("put through")
	}
	env.waitState(id, contract.StateAssistant)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if n := len(env.pushesOf(contract.PushAssistantAnswering)); n != 2 {
		t.Fatalf("%d assistant.answered pushes after the put-through came back", n)
	}

	// Quiet hours: the assistant answers at once, and nobody is disturbed.
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, settingsPatch(env.eng.Settings().Version, "on", "", "")); err != nil {
		t.Fatal(err)
	}
	env.apns.reset()
	env.fcm.reset()
	env.simulateInbound("trunk-a2", "+31612345678")
	id2 := env.callID("trunk-a2")
	s2 := env.session()
	env.running(s2)
	env.waitState(id2, contract.StateAssistant)
	s2.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(id2, contract.StateEnded)
	env.waitIdle()
	if p := env.pushesOf(contract.PushAssistantAnswering); len(p) != 0 {
		t.Fatalf("assistant.answered during quiet hours %+v", p)
	}
}

// TestSentCallOpenAIRefusalLogsNoName: OpenAI refuses the setup with a
// close reason that echoes it, first name included. The failure is logged
// with the close code only (call-service-api.md 8).
func TestSentCallOpenAIRefusalLogsNoName(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := wsock.Upgrade(w, r, "")
		if err != nil {
			return
		}
		_, data, err := c.ReadMessage()
		if err != nil || !strings.Contains(string(data), sentName) {
			t.Error("the setup lacks the first name")
		}
		_ = c.CloseWith(1007, "Invalid value in setup: "+sentName)
	}))
	defer srv.Close()
	a, err := NewLiveAssistant(receptionist.Config{LiveURL: "ws" + strings.TrimPrefix(srv.URL, "http"), Models: []string{"test"}, APIKey: "test"},
		"http://127.0.0.1:8088")
	if err != nil {
		t.Fatal(err)
	}
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = a })
	env.setReceptionist(false, true)
	env.simulateInbound("trunk", "+31612345678")
	id := env.callID("trunk")
	env.send(env.and.Device.DeviceID, id, sentName)
	env.waitState(id, contract.StateEnded)
	if logs := env.logText(); !strings.Contains(logs, "close 1007") {
		t.Errorf("no close code in the logs:\n%s", logs)
	}
	env.noPrivateLogs(sentName)
}

// TestRelationsFollowEachTransition: a phone that declined the first ring
// sees device assistant once the assistant has the call (it may change
// transcribe), answered_elsewhere when another phone picks it up, and
// assistant again when that pickup fails; a phone that declines the
// screened ring is back to assistant too when no phone takes it.
func TestRelationsFollowEachTransition(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	ctx := context.Background()
	env.simulateInbound("trunk-rel", "+31612345678")
	id := env.callID("trunk-rel")
	and, ios := env.and.Device.DeviceID, env.ios.Device.DeviceID
	if _, apiErr := env.eng.DeclineCall(ctx, and, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.send(ios, id, "")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if v := env.view(and, id); v.Device != contract.DeviceAssistant {
		t.Fatalf("the phone that declined, with the assistant %+v", v)
	}
	if _, apiErr := env.eng.SetCallTranscribe(and, id, true); apiErr != nil {
		t.Fatalf("transcribe: %v", apiErr)
	}
	if _, apiErr := env.eng.PickupCall(ctx, ios, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s)
	if v := env.view(and, id); v.Device != contract.DeviceAnsweredElsewhere {
		t.Fatalf("while the other phone picks up %+v", v)
	}
	env.eng.onJoinTimeout(id)
	if v := env.view(and, id); v.Device != contract.DeviceAssistant {
		t.Fatalf("after the failed pickup %+v", v)
	}

	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(ctx, receptionist.Screening{Reason: "Lekkage"}) }()
	env.waitState(id, contract.StateScreening)
	if _, apiErr := env.eng.DeclineCall(ctx, and, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	if v := env.view(and, id); v.Device != contract.DeviceDeclined || v.State != contract.StateScreening {
		t.Fatalf("declined the screened ring %+v", v)
	}
	if _, apiErr := env.eng.DeclineCall(ctx, ios, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	if <-done {
		t.Fatal("put through")
	}
	for _, d := range []contract.DeviceID{and, ios} {
		if v := env.view(d, id); v.State != contract.StateAssistant || v.Device != contract.DeviceAssistant {
			t.Fatalf("after every phone declined the screened ring %+v", v)
		}
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
}

// TestClearedPhoneCantTakeASentCall: a phone disabled while the call rang
// (cleared) and enabled again neither answers nor declines the call
// another phone sent to the assistant: only a ringing phone does. Its
// decline would have ended the call declined.
func TestClearedPhoneCantTakeASentCall(t *testing.T) {
	ast := newGatedAssistant()
	env := newAssistantEnv(t, func(c *Config) { c.Assistant = ast })
	env.setReceptionist(false, true)
	ctx := context.Background()
	env.simulateInbound("trunk-cl", "+31612345678")
	id := env.callID("trunk-cl")
	ios := env.ios.Device.DeviceID
	for _, enabled := range []bool{false, true} {
		if _, apiErr := env.eng.AdminUpdateDevice(ctx, ios, contract.AdminUpdateDeviceRequest{Enabled: &enabled}); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	if v := env.view(ios, id); v.Device != contract.DeviceCleared {
		t.Fatalf("enabled again %+v", v)
	}
	env.send(env.and.Device.DeviceID, id, "")
	<-ast.entered
	if resp, apiErr := env.eng.AnswerCall(ctx, ios, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
		t.Fatalf("answer %+v %v", resp, apiErr)
	}
	if resp, apiErr := env.eng.DeclineCall(ctx, ios, id); apiErr == nil || apiErr.Code != contract.ErrInvalidCallState {
		t.Fatalf("decline %+v %v", resp, apiErr)
	}
	if st := env.state(id); st != contract.StateRinging {
		t.Fatalf("state %s", st)
	}
	close(ast.gate)
	var s *fakeSession
	select {
	case s = <-ast.newSession:
	case <-time.After(3 * time.Second):
		t.Fatal("no session prepared")
	}
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if v := env.view(ios, id); v.Device != contract.DeviceAssistant {
		t.Fatalf("once the assistant has it %+v", v)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
}

// TestDisabledPhoneLearnsNothingMore: a phone disabled while the assistant
// has a call keeps its stream open, but gets no call or live_transcript
// event any more: not the screening's name and reason, not a pickup, not
// a transcribe change, not what is said.
func TestDisabledPhoneLearnsNothingMore(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 300 * time.Millisecond })
	ctx := context.Background()
	id, s := env.assistantCall("trunk-dis")
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
	stream, unsub := env.eng.SSE().Subscribe(ios)
	defer unsub()
	off := false
	if _, apiErr := env.eng.AdminUpdateDevice(ctx, ios, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}
	done := make(chan bool, 1)
	go func() {
		done <- s.h.PutThrough(ctx, receptionist.Screening{CallerName: "Jan de Vries", Reason: "Lekkage"})
	}()
	env.waitState(id, contract.StateScreening)
	<-done // nobody answers the screened ring
	s.h.(receptionist.LiveHandler).OnLiveSegment(receptionist.LiveSegment{Index: 0, Speaker: "remote", StartMS: 900, Text: "Hallo?", Final: true})
	if _, apiErr := env.eng.SetCallTranscribe(and, id, true); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, apiErr := env.eng.PickupCall(ctx, and, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	handOverOf(t, s)
	timeout := time.After(400 * time.Millisecond)
	for {
		select {
		case ev, ok := <-stream:
			if !ok {
				t.Fatal("the stream closed")
			}
			if ev.Type == contract.EventCall || ev.Type == contract.EventLiveTranscript {
				t.Fatalf("the disabled phone got %s: %s", ev.Type, ev.Data)
			}
		case <-timeout:
			s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft}
			env.waitIdle()
			return
		}
	}
}

// A phone can still send a ringing call while ARI is removing a failed
// automatic session's media channel. The next session uses the same ID.
func TestSendToAssistantDuringMediaCleanup(t *testing.T) {
	media := &gatedMedia{fakeMedia: &fakeMedia{}, gate: make(chan struct{}), entered: make(chan struct{}, 2)}
	env := newAssistantEnv(t, func(c *Config) { c.Media = media })
	env.withAlertToken()
	a := &slowHangup{fakeARI: env.ari, started: make(chan struct{}), release: make(chan struct{})}
	env.eng.ari = a
	env.ast.connectErr = ari.ErrNotFound
	env.simulateInbound("trunk-cleanup", "+31687654321")
	id := env.callID("trunk-cleanup")
	a.id = store.AssistantChannelID(id)
	close(media.gate)
	defer func() {
		select {
		case <-a.release:
		default:
			close(a.release)
		}
	}()
	select {
	case <-a.started:
	case <-time.After(2 * time.Second):
		t.Fatal("automatic session never cleaned up its channel")
	}
	first := env.session()
	env.ast.mu.Lock()
	env.ast.connectErr = nil
	env.ast.mu.Unlock()
	env.send(env.ios.Device.DeviceID, id, sentName)
	if env.ast.prepared() != 1 || media.count() != 1 {
		t.Fatal("reused the media channel before cleanup finished")
	}
	close(a.release)
	env.waitState(id, contract.StateAssistant)
	second := env.session()
	env.running(second)
	env.ast.mu.Lock()
	last := env.ast.calls[len(env.ast.calls)-1]
	env.ast.mu.Unlock()
	if !last.SentByOwner || last.ContactName != sentName || env.ast.prepared() != 2 || media.count() != 2 {
		t.Fatal("send didn't prepare one fresh session with the phone's name")
	}
	second.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.eng.PushWait()
	if !first.closed.Load() || len(env.pushesOf(contract.PushCallEnded)) != 1 || len(env.pushesOf(contract.PushAssistantAnswering)) != 2 {
		t.Fatal("session left open or wrong number of notifications")
	}
}
