package engine

import (
	"context"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Rings (contract/ring.go): a request names the ring it is for, and one
// for another ring than the call's ring now changes nothing.

// views is every phone's view of call id, for checking that a refused
// request changed nothing.
func (env *assistantEnv) views(id contract.CallID) map[contract.DeviceID]contract.CallView {
	env.t.Helper()
	out := map[contract.DeviceID]contract.CallView{}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		out[dev] = env.view(dev, id)
	}
	return out
}

func wantStaleRing(t *testing.T, what string, err *APIError) {
	t.Helper()
	if err == nil || err.Code != contract.ErrInvalidCallState || err.Message != staleRingMessage {
		t.Fatalf("%s: want invalid_call_state for another ring, got %v", what, err)
	}
}

// TestRingStaleRequestsDuringPutThrough: the first ring is ring 1 and the
// put-through ring 2, in the views and the pushes (call.incoming and the
// call.ended that ends each ring). A late answer, decline or send to the
// assistant from the first ring is refused during the put-through and
// changes nothing; a request without a ring works as before rings, and the
// put-through's own ring answers it.
func TestRingStaleRequestsDuringPutThrough(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	ctx := context.Background()
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID
	// A second Android phone, so one hears the put-through end elsewhere.
	pixel := env.enrollDevice("Pixel 9", contract.PlatformAndroid).Device.DeviceID
	env.simulateInbound("trunk-ring", "+31612345678")
	id := env.callID("trunk-ring")

	// The first ring.
	if v := env.view(ios, id); v.Ring != contract.FirstRing {
		t.Fatalf("first ring view %+v", v)
	}
	inc := env.waitPushes(contract.PushCallIncoming, 3)
	for _, p := range inc {
		if p.msg.Ring != contract.FirstRing || p.msg.Screened {
			t.Fatalf("first ring push %+v", p.msg)
		}
	}
	// A ring the call hasn't reached yet is refused.
	before := env.views(id)
	_, err := env.eng.AnswerRing(ctx, ios, id, contract.FirstRing+1)
	wantStaleRing(t, "answer to a later ring", err)
	if after := env.views(id); !reflect.DeepEqual(after, before) {
		t.Fatalf("a refused answer changed the call: %+v", after)
	}
	// Its own ring: the iPhone declines the first ring.
	if resp, err := env.eng.DeclineRing(ctx, ios, id, contract.FirstRing); err != nil || resp.Call.Device != contract.DeviceDeclined ||
		resp.Call.Ring != contract.FirstRing {
		t.Fatalf("decline of the first ring: %+v %v", resp.Call, err)
	}

	// Nobody answers: the assistant does, then puts the caller through.
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	if v := env.view(ios, id); v.Ring != contract.FirstRing || v.Device != contract.DeviceAssistant {
		t.Fatalf("with the assistant %+v", v)
	}
	// The first ring's call.ended to both Android phones: ring 1.
	ended := env.waitPushes(contract.PushCallEnded, 2)
	for _, p := range ended {
		if p.msg.Ring != contract.FirstRing || p.msg.Screened || p.msg.Reason != contract.PushAssistantAnswered {
			t.Fatalf("first ring's call.ended %+v", p.msg)
		}
	}
	env.apns.reset()
	env.fcm.reset()
	answered := make(chan bool, 1)
	go func() {
		answered <- s.h.PutThrough(ctx, receptionist.Screening{CallerName: "Jan de Vries"})
	}()
	env.waitState(id, contract.StateScreening)
	inc = env.waitPushes(contract.PushCallIncoming, 3)
	if len(inc) != 3 {
		t.Fatalf("screened pushes %+v", inc)
	}
	for _, p := range inc {
		if p.msg.Ring != contract.FirstRing+1 || !p.msg.Screened || p.msg.Validate() != nil {
			t.Fatalf("screened push %+v", p.msg)
		}
	}
	before = env.views(id)
	for dev, v := range before {
		if v.Ring != contract.FirstRing+1 || v.Device != contract.DeviceRinging {
			t.Fatalf("%s screening view %+v", dev, v)
		}
	}
	// Reports can arrive out of order, even after the next ring has started.
	elapsed := 12
	for _, ring := range []int{2, 1} {
		r := contract.RingReport{Ring: ring, Source: "view", Event: "telecom_accepted", ReceivedAtMS: time.Now().UnixMilli(), ElapsedMS: &elapsed}
		if err := env.eng.ReportRing(and, id, r); err != nil {
			t.Fatal(err)
		}
	}
	env.eng.PushWait()
	var seen []int
	for _, a := range env.eng.AdminListCalls().Calls[0].RingAttempts {
		if a.ProviderResult != "accepted" || a.ProviderAtMS <= 0 {
			t.Fatalf("missing provider acceptance for ring %d", a.Ring)
		}
		if a.DeviceID == and && len(a.Reports) == 1 && a.Reports[0].Ring == a.Ring {
			seen = append(seen, a.Ring)
		}
	}
	if !reflect.DeepEqual(seen, []int{1, 2}) {
		t.Fatalf("reported rings %v", seen)
	}
	// A retry of the first ring's push is no longer sent: the phone rings
	// for ring 2 now, with its own push.
	if env.eng.isDeviceStillRinging(id, and, contract.FirstRing) || !env.eng.isDeviceStillRinging(id, and, contract.FirstRing+1) {
		t.Fatal("a first ring's push would still be retried during the put-through")
	}

	// Late requests from the first ring: refused, nothing changes. Before
	// rings the decline would have declined the put-through, and the send
	// would have answered 200.
	_, err = env.eng.AnswerRing(ctx, ios, id, contract.FirstRing)
	wantStaleRing(t, "late answer", err)
	_, err = env.eng.DeclineRing(ctx, and, id, contract.FirstRing)
	wantStaleRing(t, "late decline", err)
	_, err = env.eng.SendRingToAssistant(ctx, ios, id, "", contract.FirstRing)
	wantStaleRing(t, "late send to the assistant", err)
	if after := env.views(id); !reflect.DeepEqual(after, before) {
		t.Fatalf("refused requests changed the call:\n%+v\n%+v", before, after)
	}
	if n := len(env.pushesOf(contract.PushCallEnded)); n != 0 {
		t.Fatalf("%d call.ended pushes after refused requests", n)
	}

	// No ring: as before rings. Android declines the put-through; the
	// iPhone still rings.
	if resp, err := env.eng.DeclineRing(ctx, and, id, 0); err != nil || resp.Call.Device != contract.DeviceDeclined {
		t.Fatalf("decline without a ring: %+v %v", resp.Call, err)
	}
	if st := env.state(id); st != contract.StateScreening {
		t.Fatalf("state %s after one decline", st)
	}

	// The put-through's own ring answers it; a repeat gets the same join.
	resp, err := env.eng.AnswerRing(ctx, ios, id, contract.FirstRing+1)
	if err != nil || resp.Join == nil || resp.Call.Ring != contract.FirstRing+1 || resp.Call.Device != contract.DeviceAnswered {
		t.Fatalf("answer to the put-through: %+v %v", resp, err)
	}
	again, err := env.eng.AnswerRing(ctx, ios, id, contract.FirstRing+1)
	if err != nil || again.Join == nil || again.Join.Extension != resp.Join.Extension {
		t.Fatalf("repeated answer: %+v %v", again, err)
	}
	// The winner's late answer from the first ring is refused too.
	_, err = env.eng.AnswerRing(ctx, ios, id, contract.FirstRing)
	wantStaleRing(t, "winner's late answer", err)
	// The Pixel still rang: its call.ended ends ring 2.
	ended = env.waitPushes(contract.PushCallEnded, 1)
	if len(ended) != 1 || ended[0].target.DeviceID != pixel || ended[0].msg.Ring != contract.FirstRing+1 || !ended[0].msg.Screened ||
		ended[0].msg.Reason != contract.PushAnsweredElsewhere || ended[0].msg.Validate() != nil {
		t.Fatalf("put-through's call.ended %+v", ended)
	}

	env.simulateJoin("dev-ring", ios, resp.Join.Extension)
	env.waitState(id, contract.StateConnected)
	select {
	case ok := <-answered:
		if !ok {
			t.Fatal("PutThrough returned false")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("PutThrough never returned")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough, Transcript: transcript()}
	env.waitIdle()
	if _, err := env.eng.HangupCall(ctx, ios, id); err != nil {
		t.Fatal(err)
	}
	// After its last ring the call keeps that ring's number.
	if v := env.view(and, id); v.State != contract.StateEnded || v.Ring != contract.FirstRing+1 {
		t.Fatalf("ended view %+v", v)
	}
	if logs := env.logText(); !containsAll(logs, `"msg":"request for another ring refused"`, `"action":"decline"`, `"call_ring":2`) {
		t.Fatalf("no log of the refused requests:\n%s", logs)
	}
}

func containsAll(s string, parts ...string) bool {
	for _, p := range parts {
		if !strings.Contains(s, p) {
			return false
		}
	}
	return true
}

// TestRingSendToAssistant: sending the first ring to the assistant with
// its ring works, a repeat with the same ring answers the current view,
// and a ring the call hasn't reached is refused without a change.
func TestRingSendToAssistant(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.setReceptionist(false, true)
	ctx := context.Background()
	ios := env.ios.Device.DeviceID
	env.simulateInbound("trunk-rs", "+31612345678")
	id := env.callID("trunk-rs")

	before := env.views(id)
	_, err := env.eng.SendRingToAssistant(ctx, ios, id, "", contract.FirstRing+1)
	wantStaleRing(t, "send for a later ring", err)
	if after := env.views(id); !reflect.DeepEqual(after, before) {
		t.Fatalf("a refused send changed the call: %+v", after)
	}
	if env.ast.prepared() != 0 {
		t.Fatal("a refused send prepared a session")
	}

	resp, err := env.eng.SendRingToAssistant(ctx, ios, id, "", contract.FirstRing)
	if err != nil || resp.Call.Device != contract.DeviceAssistant || resp.Call.Ring != contract.FirstRing {
		t.Fatalf("send: %+v %v", resp.Call, err)
	}
	if again, err := env.eng.SendRingToAssistant(ctx, ios, id, "", contract.FirstRing); err != nil || again.Call.Device != contract.DeviceAssistant {
		t.Fatalf("repeat: %+v %v", again.Call, err)
	}
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
}

// TestRingAfterRestart: the ring follows from the call record, so a call
// read back from the state file has the ring it had: the put-through's
// after a restart, and after a crash that the service tidies up on start.
func TestRingAfterRestart(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	ctx := context.Background()
	ios := env.ios.Device.DeviceID
	env.simulateInbound("trunk-rr", "+31612345678")
	id := env.callID("trunk-rr")
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	go s.h.PutThrough(ctx, receptionist.Screening{Reason: "Dringend"})
	env.waitState(id, contract.StateScreening)
	env.eng.Close()

	fs, st, err := store.Open(env.dir + "/state")
	if err != nil {
		t.Fatal(err)
	}
	c := st.Calls[id]
	if c == nil || c.EndReason != contract.EndServiceRestart || c.Ring() != contract.FirstRing+1 {
		t.Fatalf("after a restart %+v", c)
	}
	if v, ok := c.ViewFor(ios); !ok || v.Ring != contract.FirstRing+1 || v.Validate() != nil {
		t.Fatalf("view after a restart %+v", v)
	}

	// A crash during the put-through: the saved call still rings.
	c.State = contract.StateScreening
	c.EndReason = ""
	c.EndedAt = nil
	st.History = nil
	eng2 := New(Config{Logger: env.eng.log}, fs, st, newFakeARI(), nil, nil)
	defer eng2.Close()
	if v, err := eng2.GetCall(ios, id); err != nil || v.Ring != contract.FirstRing+1 {
		t.Fatalf("loaded view %+v %v", v, err)
	}
	eng2.OnARIConnect(ctx)
	v, apiErr := eng2.GetCall(ios, id)
	if apiErr != nil || v.State != contract.StateEnded || v.Ring != contract.FirstRing+1 {
		t.Fatalf("after a crash %+v %v", v, apiErr)
	}
	// Ringing calls end at a restart, so a request for any ring can't
	// act on one: the ended call answers call_ended without a ring, and
	// invalid_call_state for another ring.
	if _, apiErr := eng2.AnswerRing(ctx, ios, id, contract.FirstRing+1); apiErr == nil || apiErr.Code != contract.ErrCallEnded {
		t.Fatalf("answer after a crash: %v", apiErr)
	}
	_, apiErr = eng2.AnswerRing(ctx, ios, id, contract.FirstRing)
	wantStaleRing(t, "first ring's answer after a crash", apiErr)
}

// TestRingOfRecords: the ring of a call record, also one from a state
// file before rings (no ring field: it never had one).
func TestRingOfRecords(t *testing.T) {
	for _, tc := range []struct {
		c    store.Call
		want int
	}{
		{store.Call{Direction: contract.DirectionInbound}, contract.FirstRing},
		{store.Call{Direction: contract.DirectionInbound, Assistant: &store.CallAssistant{}}, contract.FirstRing},
		{store.Call{Direction: contract.DirectionInbound, Assistant: &store.CallAssistant{Screened: true}}, contract.FirstRing + 1},
		{store.Call{Direction: contract.DirectionOutbound}, 0},
	} {
		if got := tc.c.Ring(); got != tc.want {
			t.Errorf("%+v: ring %d, want %d", tc.c, got, tc.want)
		}
	}
}
