package engine

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// A call that goes to the assistant whatever the phones do (a phone or
// Link sent it, or its call rule is assistant) and that the assistant
// can't take ends assistant_failed from ringing: busy (cause 17), so
// Odido's voicemail, missed in the history without the assistant's part
// or a transcript, with the phones it was sent from cleared. It is never
// recorded as a decline; a phone that really declined keeps declined.

// historyFor is the history entry device dev sees for call id, checked.
func (env *assistantEnv) historyFor(dev contract.DeviceID, id contract.CallID) contract.HistoryEntry {
	env.t.Helper()
	for _, h := range env.eng.ListHistory(dev, contract.HistoryQuery{Limit: 50}).Entries {
		if h.CallID == id {
			if fe := h.Validate(); fe != nil {
				env.t.Fatalf("history entry invalid: %v %+v", fe, h)
			}
			return h
		}
	}
	env.t.Fatalf("no history entry for %s", id)
	return contract.HistoryEntry{}
}

// noTranscript checks that call id has no transcript: no file, no worker
// job, and GET answers not_found.
func (env *assistantEnv) noTranscript(id contract.CallID) {
	env.t.Helper()
	env.waitIdle()
	env.eng.mu.RLock()
	stored, job := env.eng.transcriptIDs[id], env.eng.state.TranscriptJobFor(id) != nil
	env.eng.mu.RUnlock()
	if stored || job {
		env.t.Fatalf("transcript stored %v, job %v", stored, job)
	}
	if _, apiErr := env.eng.GetTranscript(id); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		env.t.Fatalf("GetTranscript: %v", apiErr)
	}
}

// trunkCause waits for the hangup of trunk channel ch and returns its
// cause: the fallback forgets the run before its hangups run.
func (env *assistantEnv) trunkCause(ch string) int {
	env.t.Helper()
	waitFor(env.t, "the trunk's hangup", func() bool { _, ok := env.ari.hangupCause(ch); return ok })
	cause, _ := env.ari.hangupCause(ch)
	return cause
}

func (env *assistantEnv) refusePrepare() {
	env.ast.mu.Lock()
	env.ast.prepareErr = errors.New("dial: connection refused")
	env.ast.mu.Unlock()
}

// failedEarly checks call id on trunk channel ch ended assistant_failed
// before the assistant answered, for each phone in want (its relation),
// and left no transcript and no assistant push.
func (env *assistantEnv) failedEarly(ch string, id contract.CallID, want map[contract.DeviceID]contract.DeviceCallState) {
	env.t.Helper()
	if c := env.callFor(string(id)); c.EndReason != contract.EndAssistantFailed || c.Assistant != nil || c.AnsweredAt != nil {
		env.t.Fatalf("call %+v", c)
	}
	if cause := env.trunkCause(ch); cause != contract.CauseUserBusy {
		env.t.Fatalf("trunk cause %d, want busy", cause)
	}
	for dev, st := range want {
		if st != "" {
			if v := env.view(dev, id); v.Device != st || v.EndReason != contract.EndAssistantFailed || v.Assistant != nil {
				env.t.Fatalf("%s's view %+v", dev, v)
			}
		}
		h := env.historyFor(dev, id)
		if h.Outcome != contract.OutcomeMissed || h.EndReason != contract.EndAssistantFailed || h.Device != st ||
			h.Assistant != nil || h.Transcript != "" || h.Summary != "" || h.HandledBy != nil {
			env.t.Fatalf("%s's history %+v", dev, h)
		}
	}
	env.noTranscript(id)
	env.eng.PushWait()
	for _, k := range []contract.PushKind{contract.PushAssistantAnswering, contract.PushAssistantMessage} {
		if n := len(env.pushesOf(k)); n != 0 {
			env.t.Fatalf("%d %s pushes", n, k)
		}
	}
}

// TestAssistantFailedKeepsARealDecline: the iPhone declines, then the
// Android phone sends the call to the assistant, which can't start. The
// call ends assistant_failed: missed, busy; the iPhone keeps its decline,
// the Android phone is cleared. A decline by every phone is still a
// decline.
func TestAssistantFailedKeepsARealDecline(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.setReceptionist(false, true) // only the send runs the assistant
	env.refusePrepare()
	ctx := context.Background()
	ios, and := env.ios.Device.DeviceID, env.and.Device.DeviceID

	env.simulateInbound("trunk-rd", "+31612345678")
	id := env.callID("trunk-rd")
	if _, apiErr := env.eng.DeclineCall(ctx, ios, id); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.send(and, id, "")
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.failedEarly("trunk-rd", id, map[contract.DeviceID]contract.DeviceCallState{ios: contract.DeviceDeclined, and: contract.DeviceCleared})
	// A repeat of the iPhone's decline isn't answered as if it ended the
	// call: it didn't.
	if _, apiErr := env.eng.DeclineCall(ctx, ios, id); apiErr == nil || apiErr.Code != contract.ErrCallEnded {
		t.Fatalf("decline after the end: %v", apiErr)
	}
	if !strings.Contains(env.logText(), "it ends assistant_failed") {
		t.Fatal("no warning")
	}

	// Both phones decline: that is Alex's choice, a decline as always.
	env.simulateInbound("trunk-rd2", "+31612345678")
	id2 := env.callID("trunk-rd2")
	for _, dev := range []contract.DeviceID{ios, and} {
		if _, apiErr := env.eng.DeclineCall(ctx, dev, id2); apiErr != nil {
			t.Fatal(apiErr)
		}
	}
	env.waitState(id2, contract.StateEnded)
	if cause := env.trunkCause("trunk-rd2"); cause != contract.CauseUserBusy {
		t.Fatalf("decline cause %d", cause)
	}
	for _, dev := range []contract.DeviceID{ios, and} {
		if h := env.historyFor(dev, id2); h.Outcome != contract.OutcomeDeclined || h.EndReason != contract.EndDeclined ||
			h.Device != contract.DeviceDeclined {
			t.Fatalf("decline history %+v", h)
		}
	}
}

// TestAssistantFailedLateSend: the receptionist's own run can't start, so
// the phones keep ringing as with the receptionist off. A phone sends the
// call later; that run can't start either, and the call ends
// assistant_failed (busy, missed), its phones cleared.
func TestAssistantFailedLateSend(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.refusePrepare()
	env.simulateInbound("trunk-ls", "+31612345678")
	id := env.callID("trunk-ls")
	waitFor(t, "the receptionist's fallback", func() bool {
		return strings.Contains(env.log.String(), "it goes on as without the receptionist")
	})
	env.waitIdle()
	for dev, v := range env.views(id) {
		if v.State != contract.StateRinging || v.Device != contract.DeviceRinging {
			t.Fatalf("%s's view %+v", dev, v)
		}
	}
	env.send(env.ios.Device.DeviceID, id, sentName)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.failedEarly("trunk-ls", id, map[contract.DeviceID]contract.DeviceCallState{
		env.ios.Device.DeviceID: contract.DeviceCleared, env.and.Device.DeviceID: contract.DeviceCleared})
	if n := env.ast.prepared(); n != 2 {
		t.Fatalf("%d prepares, want the receptionist's and the send's", n)
	}
	env.noNameStored(id)
}

// TestAssistantFailedRule: everyone else's call rule is assistant, so no
// phone rings and the assistant answers at once; when it can't start, the
// call ends assistant_failed: busy, missed for every phone (none was
// involved), no push of any kind.
func TestAssistantFailedRule(t *testing.T) {
	env := newAssistantEnv(t, nil)
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, contract.PatchSettingsRequest{Version: ptr(env.eng.Settings().Version),
		AI: &contract.AISettingsPatch{UnknownRule: ptr(contract.RuleAssistant)}}); err != nil {
		t.Fatal(err)
	}
	env.eng.PushWait()
	env.apns.reset()
	env.fcm.reset()
	env.refusePrepare()
	known := env.callIDs()
	env.simulateInbound("trunk-rule", "+31687654321")
	id := env.newCallID("trunk-rule", known)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.failedEarly("trunk-rule", id, map[contract.DeviceID]contract.DeviceCallState{env.ios.Device.DeviceID: "", env.and.Device.DeviceID: ""})
	if n := len(env.fcm.Sent()) + len(env.apns.Sent()); n != 0 {
		t.Fatalf("%d pushes", n)
	}
	if logs := env.logText(); !strings.Contains(logs, `"assistant_step":"rule"`) || !strings.Contains(logs, "its rule gives it; it ends assistant_failed") {
		t.Fatalf("logs:\n%s", logs)
	}
}

// TestAssistantFailedNoDevices: with no phone to ring the assistant
// answers at once; when it can't start, the call still ends no_devices
// (cause 20), missed.
func TestAssistantFailedNoDevices(t *testing.T) {
	ast := newFakeAssistant()
	ast.prepareErr = errors.New("dial: connection refused")
	media := &fakeMedia{}
	h := newTestHarness(t, func(c *Config) { c.Assistant, c.Media = ast, media })
	env := &assistantEnv{testHarness: h, ast: ast, media: media}
	on := true
	if _, err := h.eng.PatchSettings("", receptionistPatch(0, &on, nil, nil)); err != nil {
		t.Fatal(err)
	}
	known := env.callIDs()
	env.simulateInbound("trunk-nd", "+31687654321")
	id := env.newCallID("trunk-nd", known)
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if c := env.callFor(string(id)); c.EndReason != contract.EndNoDevices || c.Assistant != nil {
		t.Fatalf("call %+v", c)
	}
	if cause := env.trunkCause("trunk-nd"); cause != contract.CauseSubscriberAbsent {
		t.Fatalf("cause %d", cause)
	}
	found := false
	for _, e := range h.eng.ListHistory("", contract.HistoryQuery{Limit: 10}).Entries {
		if e.CallID != id {
			continue
		}
		found = true
		if e.Outcome != contract.OutcomeMissed || e.EndReason != contract.EndNoDevices || e.Assistant != nil || e.Validate() != nil {
			t.Fatalf("history %+v", e)
		}
	}
	if !found {
		t.Fatal("no history entry")
	}
}

// TestAssistantFailedAfterAnswerCause: once the assistant answered, a
// failure still ends assistant_failed with a normal end (cause 16): the
// trunk leg was answered, and the entry is the assistant's.
func TestAssistantFailedAfterAnswerCause(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-aa", "+31687654321")
	id := env.callID("trunk-aa")
	s := env.session()
	env.running(s)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, Error: "openai: EOF"}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if cause := env.trunkCause("trunk-aa"); cause != contract.CauseNormalClearing {
		t.Fatalf("cause %d", cause)
	}
	if h := env.history(id); h.EndReason != contract.EndAssistantFailed || h.Outcome != contract.OutcomeAssistant || h.Assistant == nil ||
		h.Assistant.Outcome != contract.AssistantFailed {
		t.Fatalf("history %+v", h)
	}
	if v := env.view(env.ios.Device.DeviceID, id); v.Assistant == nil || v.Device != contract.DeviceAssistant {
		t.Fatalf("view %+v", v)
	}
}
