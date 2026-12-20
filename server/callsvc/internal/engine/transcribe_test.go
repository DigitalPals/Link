package engine

import (
	"context"
	"encoding/json"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Per-call transcribe (call-service-api.md 4.14, "Transcribing one call").

// view is the call as dev sees it; it must be visible and valid.
func (env *transcriptEnv) view(dev contract.DeviceID, id contract.CallID) contract.CallView {
	env.t.Helper()
	v, apiErr := env.eng.GetCall(dev, id)
	if apiErr != nil {
		env.t.Fatalf("GetCall: %v", apiErr)
	}
	if fe := v.Validate(); fe != nil {
		env.t.Fatalf("call view invalid: %v %+v", fe, v)
	}
	return v
}

// ring starts an inbound call and returns its id.
func (env *transcriptEnv) ring(trunkID string) contract.CallID {
	env.t.Helper()
	env.simulateInbound(trunkID, "+31612345678")
	env.eng.PushWait()
	active := env.eng.ActiveCallsFor(env.devID)
	if len(active) != 1 || active[0].State != contract.StateRinging {
		env.t.Fatalf("active calls: %+v", active)
	}
	return active[0].CallID
}

// answerAndJoin connects a ringing (or screened) call on dev.
func (env *transcriptEnv) answerAndJoin(dev contract.DeviceID, id contract.CallID, devChan string) {
	env.t.Helper()
	ans, apiErr := env.eng.AnswerCall(context.Background(), dev, id)
	if apiErr != nil || ans.Join == nil {
		env.t.Fatalf("AnswerCall: %+v %v", ans, apiErr)
	}
	env.simulateJoin(devChan, dev, ans.Join.Extension)
}

// setTranscribe sends PUT /v1/calls/{id}/transcribe for dev; it must be
// accepted.
func (env *transcriptEnv) setTranscribe(dev contract.DeviceID, id contract.CallID, on bool) contract.CallView {
	env.t.Helper()
	resp, apiErr := env.eng.SetCallTranscribe(dev, id, on)
	if apiErr != nil {
		env.t.Fatalf("SetCallTranscribe(%v): %v", on, apiErr)
	}
	if fe := resp.Call.Validate(); fe != nil || resp.Call.CallID != id || resp.Call.Transcribe != on {
		env.t.Fatalf("SetCallTranscribe(%v) = %+v (%v)", on, resp.Call, fe)
	}
	return resp.Call
}

// refuseTranscribe sends the PUT and wants the error code.
func (env *transcriptEnv) refuseTranscribe(dev contract.DeviceID, id contract.CallID, on bool, want contract.ErrorCode) {
	env.t.Helper()
	if resp, apiErr := env.eng.SetCallTranscribe(dev, id, on); apiErr == nil || apiErr.Code != want {
		env.t.Fatalf("SetCallTranscribe(%v) = %+v %v, want %s", on, resp, apiErr, want)
	}
}

// snoopsOn counts the snoop channels made on a trunk channel.
func (env *transcriptEnv) snoopsOn(trunkID string) int {
	env.rec.mu.Lock()
	defer env.rec.mu.Unlock()
	n := 0
	for _, on := range env.rec.snoopOn {
		if on == trunkID {
			n++
		}
	}
	return n
}

// nextCallView waits for the next call event of id on a stream.
func nextCallView(t *testing.T, ch <-chan SSEEvent, id contract.CallID) contract.CallView {
	t.Helper()
	timeout := time.After(2 * time.Second)
	for {
		select {
		case ev := <-ch:
			if ev.Type != contract.EventCall {
				continue
			}
			var v contract.CallView
			if err := json.Unmarshal(ev.Data, &v); err != nil {
				t.Fatal(err)
			}
			if v.CallID == id {
				return v
			}
		case <-timeout:
			t.Fatal("no call event")
		}
	}
}

// noCallEvent checks that a stream gets no call event for a moment.
func noCallEvent(t *testing.T, ch <-chan SSEEvent) {
	t.Helper()
	for {
		select {
		case ev := <-ch:
			if ev.Type == contract.EventCall {
				t.Fatalf("unexpected call event: %s", ev.Data)
			}
		case <-time.After(50 * time.Millisecond):
			return
		}
	}
}

// TestCallTranscribeTakesTheSettingAtCreation: an inbound call takes the
// transcripts setting when it arrives and an outbound call when it is
// placed; changing the setting before the call connects changes neither,
// and the call is recorded at connect by its own value.
func TestCallTranscribeTakesTheSettingAtCreation(t *testing.T) {
	env := newTranscriptEnv(t, true)

	// On at arrival; the setting turned off before the answer: recorded.
	on := env.ring("trunk-on")
	if v := env.view(env.devID, on); !v.Transcribe || v.Version != 1 {
		t.Fatalf("ringing view %+v", v)
	}
	env.setTranscripts(false)
	if v := env.view(env.devID, on); !v.Transcribe {
		t.Fatal("the setting changed a call that exists")
	}
	env.answerAndJoin(env.devID, on, "dev-on")
	if v := env.view(env.devID, on); v.State != contract.StateConnected || !v.Transcribe {
		t.Fatalf("connected view %+v", v)
	}
	waitFor(t, "two snoop channels", func() bool { return env.snoopsOn("trunk-on") == 2 })
	env.startSnoops(on)
	env.clock.Add(10 * time.Second)
	env.hangupTrunk("trunk-on")
	if got := env.historyTranscript(on); got != contract.TranscriptPending {
		t.Fatalf("transcript %q, want pending", got)
	}

	// Off at arrival; the setting turned on before the answer: not
	// recorded.
	off := env.ring("trunk-off")
	if v := env.view(env.devID, off); v.Transcribe {
		t.Fatalf("ringing view %+v", v)
	}
	env.setTranscripts(true)
	env.answerAndJoin(env.devID, off, "dev-off")
	if v := env.view(env.devID, off); v.State != contract.StateConnected || v.Transcribe {
		t.Fatalf("connected view %+v", v)
	}
	time.Sleep(20 * time.Millisecond)
	if n := env.snoopsOn("trunk-off"); n != 0 {
		t.Fatalf("%d snoops for a call created with transcripts off", n)
	}
	env.clock.Add(10 * time.Second)
	env.hangupTrunk("trunk-off")
	if got := env.historyTranscript(off); got != "" {
		t.Fatalf("transcript %q for an unrecorded call", got)
	}

	// Outbound: placed with the setting on, turned off right after the
	// 201 as the dialer does: not recorded; the next one, left on, is.
	place := func(turnOff bool) (contract.CallID, string) {
		t.Helper()
		resp, apiErr := env.eng.PlaceCall(context.Background(), env.devID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0687654321"})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		if !resp.Call.Transcribe || resp.Call.Validate() != nil {
			t.Fatalf("placed call %+v", resp.Call)
		}
		if turnOff {
			if v := env.setTranscribe(env.devID, resp.Call.CallID, false); v.State != contract.StatePending || v.Version != resp.Call.Version+1 {
				t.Fatalf("after the PUT %+v", v)
			}
		}
		env.ari.mu.Lock()
		n := len(env.ari.originated)
		env.ari.mu.Unlock()
		env.simulateJoin("dev-"+string(resp.Call.CallID), env.devID, resp.Join.Extension)
		env.ari.mu.Lock()
		trunk := env.ari.originated[n].ChannelID
		env.ari.mu.Unlock()
		env.eng.HandleARIEvent(context.Background(), ari.Event{
			Type: "StasisStart", Application: contract.StasisApp, Args: []string{"outbound", string(resp.Call.CallID)},
			Channel: &ari.Channel{ID: trunk, Name: "PJSIP/" + env.eng.cfg.Mobile.Account() + "-out"},
		})
		if v := env.view(env.devID, resp.Call.CallID); v.State != contract.StateConnected || v.Transcribe == turnOff {
			t.Fatalf("outbound connected %+v", v)
		}
		return resp.Call.CallID, trunk
	}
	outOff, trunkOff := place(true)
	time.Sleep(20 * time.Millisecond)
	if n := env.snoopsOn(trunkOff); n != 0 {
		t.Fatalf("%d snoops for an outbound call turned off", n)
	}
	env.clock.Add(10 * time.Second)
	env.hangupTrunk(trunkOff)
	if got := env.historyTranscript(outOff); got != "" {
		t.Fatalf("transcript %q for an unrecorded outbound call", got)
	}
	outOn, trunkOn := place(false)
	waitFor(t, "two snoop channels on the outbound trunk", func() bool { return env.snoopsOn(trunkOn) == 2 })
	env.startSnoops(outOn)
	env.clock.Add(10 * time.Second)
	env.hangupTrunk(trunkOn)
	if got := env.historyTranscript(outOn); got != contract.TranscriptPending {
		t.Fatalf("outbound transcript %q, want pending", got)
	}
}

// TestCallTranscribeWhoAndWhen: the devices a call rings for and its owner
// may change it, others get not_found; off is allowed until the call
// connects, on at any time; a connected call that is recorded is locked;
// an ended call is call_ended. A change raises the version and reaches
// every device that sees the call; the same value changes nothing.
func TestCallTranscribeWhoAndWhen(t *testing.T) {
	env := newTranscriptEnv(t, true)
	pixel := env.devID
	iphone := env.enrollDevice("iPhone", contract.PlatformIOS).Device.DeviceID
	pStream, pUnsub := env.eng.SSE().Subscribe(pixel)
	defer pUnsub()
	iStream, iUnsub := env.eng.SSE().Subscribe(iphone)
	defer iUnsub()

	id := env.ring("trunk-who")
	late := env.enrollDevice("Late phone", contract.PlatformAndroid).Device.DeviceID
	nextCallView(t, pStream, id)
	nextCallView(t, iStream, id)

	// Not a call, an unknown call, a device the call never rang for.
	env.refuseTranscribe(pixel, "nope", false, contract.ErrNotFound)
	env.refuseTranscribe(pixel, contract.NewCallID(), false, contract.ErrNotFound)
	env.refuseTranscribe(late, id, false, contract.ErrNotFound)

	// A ringing device turns it off: version + 1, both phones hear it.
	v := env.setTranscribe(iphone, id, false)
	if v.Version != 2 || v.Device != contract.DeviceRinging || v.State != contract.StateRinging {
		t.Fatalf("after off %+v", v)
	}
	for _, s := range []<-chan SSEEvent{pStream, iStream} {
		if ev := nextCallView(t, s, id); ev.Version != 2 || ev.Transcribe {
			t.Fatalf("call event %+v", ev)
		}
	}
	// The same value again: 200, nothing changes, no event.
	if v := env.setTranscribe(pixel, id, false); v.Version != 2 {
		t.Fatalf("repeat changed the version: %+v", v)
	}
	noCallEvent(t, pStream)
	noCallEvent(t, iStream)

	// The Pixel answers: the iPhone, answered elsewhere, may no longer
	// change it; the owner may, while answering.
	ans, apiErr := env.eng.AnswerCall(context.Background(), pixel, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.refuseTranscribe(iphone, id, true, contract.ErrNotFound)
	if v := env.setTranscribe(pixel, id, true); v.State != contract.StateAnswering || v.Device != contract.DeviceAnswered {
		t.Fatalf("answering %+v", v)
	}
	if v := env.setTranscribe(pixel, id, false); v.Transcribe {
		t.Fatalf("answering, off again %+v", v)
	}
	env.simulateJoin("dev-who", pixel, ans.Join.Extension)

	// Connected and not recorded: off stays off; on starts the recording.
	if v := env.view(pixel, id); v.State != contract.StateConnected || v.Transcribe {
		t.Fatalf("connected %+v", v)
	}
	env.setTranscribe(pixel, id, false)
	time.Sleep(20 * time.Millisecond)
	if n := env.snoopsOn("trunk-who"); n != 0 {
		t.Fatalf("%d snoops while off", n)
	}
	before := env.view(pixel, id).Version
	if v := env.setTranscribe(pixel, id, true); v.Version != before+1 {
		t.Fatalf("on while connected %+v", v)
	}
	waitFor(t, "two snoop channels", func() bool { return env.snoopsOn("trunk-who") == 2 })

	// Recorded: locked; on again is a no-op.
	env.refuseTranscribe(pixel, id, false, contract.ErrTranscribeLocked)
	if v := env.setTranscribe(pixel, id, true); v.Version != before+1 {
		t.Fatalf("repeat on %+v", v)
	}
	if n := env.snoopsOn("trunk-who"); n != 2 {
		t.Fatalf("a repeated on made %d snoops", n)
	}

	// Ended: call_ended for the owner; not_found for the others.
	env.hangupTrunk("trunk-who")
	env.refuseTranscribe(pixel, id, true, contract.ErrCallEnded)
	env.refuseTranscribe(pixel, id, false, contract.ErrCallEnded)
	env.refuseTranscribe(iphone, id, true, contract.ErrNotFound)

	// A device that declined may no longer change it.
	id2 := env.ring("trunk-declined")
	if _, apiErr := env.eng.DeclineCall(context.Background(), iphone, id2); apiErr != nil {
		t.Fatal(apiErr)
	}
	env.refuseTranscribe(iphone, id2, false, contract.ErrNotFound)
	env.setTranscribe(pixel, id2, false)
	env.hangupTrunk("trunk-declined")

	// Privacy: the log line carries ids and the value, never the number.
	if logs := env.logs.String(); !strings.Contains(logs, "call transcribe changed") || strings.Contains(logs, "+31612345678") {
		t.Fatal("logs: missing the change, or carrying the number")
	}
}

// TestCallTranscribeStartsMidCall: turned on while connected, the call is
// recorded from that moment: the minimum length and the job's duration
// count from the recording's start, not the answer.
func TestCallTranscribeStartsMidCall(t *testing.T) {
	env := newTranscriptEnv(t, false)
	ctx := context.Background()

	// Connected a minute, recorded the last 2 s: too short.
	short := env.connectInbound("trunk-short")
	env.clock.Add(time.Minute)
	env.setTranscribe(env.devID, short, true)
	env.startSnoops(short)
	env.clock.Add(2 * time.Second)
	env.hangupTrunk("trunk-short")
	if got := env.historyTranscript(short); got != "" {
		t.Fatalf("transcript %q for 2 s of recording", got)
	}
	waitFor(t, "short audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(short, contract.WorkerTrackOwner))
	})

	// Connected a minute, recorded the last 20 s: a 20 s job.
	long := env.connectInbound("trunk-long")
	env.clock.Add(time.Minute)
	if v := env.setTranscribe(env.devID, long, true); v.State != contract.StateConnected {
		t.Fatalf("view %+v", v)
	}
	env.startSnoops(long)
	env.clock.Add(20 * time.Second)
	env.hangupTrunk("trunk-long")
	if got := env.historyTranscript(long); got != contract.TranscriptPending {
		t.Fatalf("transcript %q, want pending", got)
	}
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.CallID != long || job.DurationS != 20 {
		t.Fatalf("job %+v", job)
	}
	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := env.historyTranscript(long); got != contract.TranscriptReady {
		t.Fatalf("transcript %q, want ready", got)
	}
}

// TestCallTranscribeKeptAcrossRestart: a call record saved before calls had
// their own transcribe field, and recorded, still loads as transcribe=true,
// and a Pixel call interrupted by restart ends service_restart and still
// queues its transcript when long enough.
func TestCallTranscribeKeptAcrossRestart(t *testing.T) {
	env := newTranscriptEnv(t, true)
	restartKeepingCalls := func() {
		t.Helper()
		env.eng.Flush()
		env.eng.Close()
		env.eng = startTranscriptEngine(t, env.dir, env.clock, env.rec, env.ari, env.logs)
	}

	id := env.ring("trunk-rec-1")
	env.setTranscribe(env.devID, id, false)
	env.answerAndJoin(env.devID, id, "dev-rec-1")
	if n := env.snoopsOn("trunk-rec-1"); n != 0 {
		t.Fatalf("a call turned off was recorded: %d snoops", n)
	}
	// Turning transcribe on mid-call starts recording and locks it.
	env.setTranscribe(env.devID, id, true)
	env.startSnoops(id)
	env.refuseTranscribe(env.devID, id, false, contract.ErrTranscribeLocked)
	env.clock.Add(10 * time.Second)

	// Simulate an older state.json with a recorded call missing "transcribe".
	env.eng.Flush()
	env.eng.Close()
	fs, st, err := store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	st.Calls[id].Transcribe = false // omitted from the file, as before
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(filepath.Join(env.dir, "state", "state.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), `"transcribe"`) {
		t.Fatal("transcribe saved although false")
	}
	// Loading from disk restores Transcribe=true for recorded calls.
	_, reloaded, err := store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if !reloaded.Calls[id].Transcribe {
		t.Fatalf("old recorded record lost transcribe: %+v", reloaded.Calls[id])
	}
	// On restart, Pixel calls end with service_restart and queue their recording.
	restartKeepingCalls()
	if v := env.view(env.devID, id); v.State != contract.StateEnded || v.EndReason != contract.EndServiceRestart || !v.Transcribe {
		t.Fatalf("call after restart %+v", v)
	}
	if got := env.historyTranscript(id); got != contract.TranscriptPending {
		t.Fatalf("transcript %q, want pending", got)
	}
}

// newRecordedAssistantEnv: one Pixel, a recorder, the receptionist on
// (answering after 50 ms) and transcripts as given.
func newRecordedAssistantEnv(t *testing.T, transcripts bool) (*transcriptEnv, *assistantEnv) {
	t.Helper()
	dir := t.TempDir()
	recDir := filepath.Join(dir, "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: time.Date(2026, 12, 14, 20, 0, 0, 0, time.UTC)}
	rec := newFakeRecorder(recDir)
	fa := newFakeARI()
	ast := newFakeAssistant()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	logs := &syncBuffer{}
	mob := &mobileFixture{}
	eng := New(Config{
		Mobile:     mob,
		APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43),
		RingTimeout: 5 * time.Second, JoinTimeout: 5 * time.Second, Now: clock.Now,
		Logger: slog.New(slog.NewJSONHandler(logs, nil)), Recorder: rec, RecordingDir: recDir,
		Assistant: ast, Media: &fakeMedia{}, AssistantAnswerAfter: 50 * time.Millisecond, PutThroughRingTimeout: 3 * time.Second,
	}, fs, st, fa, []contract.PushSender{&fakePushSender{provider: contract.PushFCM}}, nil)
	eng.OnARIConnect(context.Background())
	t.Cleanup(eng.Close)
	env := &transcriptEnv{testHarness: &testHarness{t: t, dir: dir, ari: fa, mobile: mob, eng: eng}, clock: clock, rec: rec, logs: logs}
	env.devID = env.enrollDevice("Pixel", contract.PlatformAndroid).Device.DeviceID
	env.setTranscripts(transcripts)
	on := true
	if _, apiErr := eng.PatchSettings(env.devID, receptionistPatch(eng.Settings().Version, &on, nil, nil)); apiErr != nil {
		t.Fatal(apiErr)
	}
	return env, &assistantEnv{testHarness: env.testHarness, ast: ast}
}

// TestCallTranscribeAssistantPutThrough: a put-through call records Alex's
// part iff its own value is on. While the assistant has the call every
// device may change it (device assistant), and during the screened ring
// the rung phone may: off with transcripts on leaves only the assistant's
// part; on with transcripts off records Alex's part too.
func TestCallTranscribeAssistantPutThrough(t *testing.T) {
	for _, tc := range []struct {
		name        string
		transcripts bool
		duringAsst  bool // change it while the assistant talks, else during the screened ring
	}{
		{"off while the assistant talks", true, true},
		{"on during the screened ring", false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env, aenv := newRecordedAssistantEnv(t, tc.transcripts)
			want := !tc.transcripts
			env.simulateInbound("trunk-pt", "+31612345678")
			id := aenv.callID("trunk-pt")
			if v := env.view(env.devID, id); v.Transcribe != tc.transcripts {
				t.Fatalf("ringing view %+v", v)
			}
			s := aenv.session()
			aenv.running(s)
			aenv.waitState(id, contract.StateAssistant)
			if tc.duringAsst {
				if v := env.setTranscribe(env.devID, id, want); v.Device != contract.DeviceAssistant || v.State != contract.StateAssistant {
					t.Fatalf("while the assistant talks %+v", v)
				}
			}
			env.clock.Add(10 * time.Second)
			done := make(chan bool, 1)
			go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Dringend"}) }()
			aenv.waitState(id, contract.StateScreening)
			if !tc.duringAsst {
				if v := env.setTranscribe(env.devID, id, want); v.Device != contract.DeviceRinging || v.State != contract.StateScreening {
					t.Fatalf("during the screened ring %+v", v)
				}
			}
			env.answerAndJoin(env.devID, id, "dev-pt")
			if !<-done {
				t.Fatal("not put through")
			}
			if v := env.view(env.devID, id); v.State != contract.StateConnected || v.Transcribe != want {
				t.Fatalf("connected %+v", v)
			}
			if want {
				waitFor(t, "two snoop channels", func() bool { return env.snoopsOn("trunk-pt") == 2 })
				env.startSnoops(id)
			} else {
				time.Sleep(20 * time.Millisecond)
				if n := env.snoopsOn("trunk-pt"); n != 0 {
					t.Fatalf("%d snoops for a put-through call turned off", n)
				}
			}
			s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough, Transcript: transcript()}
			aenv.waitIdle()
			env.clock.Add(30 * time.Second)
			env.hangupTrunk("trunk-pt")
			got := env.historyTranscript(id)
			switch {
			case want && got != contract.TranscriptPending:
				t.Fatalf("transcript %q, want pending (Alex's part recorded)", got)
			case !want && got != contract.TranscriptReady:
				t.Fatalf("transcript %q, want ready (the assistant's part alone)", got)
			}
			if !want {
				if env.eng.TranscriptJobCount() != 0 {
					t.Fatal("a job for a call that wasn't recorded")
				}
				tr, apiErr := env.eng.GetTranscript(id)
				if apiErr != nil || len(tr.Segments) != len(transcript()) || tr.Summary != "" {
					t.Fatalf("assistant's part %+v %v", tr, apiErr)
				}
				return
			}
			env.clock.Add(10 * time.Second)
			job := env.eng.ClaimTranscriptJob(context.Background(), 0)
			if job == nil || job.CallID != id || job.DurationS != 30 {
				t.Fatalf("job %+v", job)
			}
		})
	}
}

// TestCallTranscribeOnlyTheOwnerOnceTaken: a phone the screened ring
// can't reach (its push token was cleared) keeps device assistant while
// the phones ring; once another phone answers, it is answered_elsewhere
// like every other phone, and neither it nor anyone but the owner may
// change transcribe: it can't start a second recording of Alex's call.
func TestCallTranscribeOnlyTheOwnerOnceTaken(t *testing.T) {
	env, aenv := newRecordedAssistantEnv(t, false)
	other := env.enrollDevice("Another", contract.PlatformAndroid).Device.DeviceID
	env.eng.mu.RLock()
	token := env.eng.state.Devices[other].Push.Token
	env.eng.mu.RUnlock()
	env.eng.handlePushTokenInvalid(other, token)

	id, s := aenv.assistantCall("trunk-own")
	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Lekkage"}) }()
	aenv.waitState(id, contract.StateScreening)
	if v := env.view(other, id); v.Device != contract.DeviceAssistant {
		t.Fatalf("unreached phone during the screened ring %+v", v)
	}
	ans, apiErr := env.eng.AnswerCall(context.Background(), env.devID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if v := env.view(other, id); v.Device != contract.DeviceAnsweredElsewhere {
		t.Fatalf("other phone while answering %+v", v)
	}
	env.refuseTranscribe(other, id, true, contract.ErrNotFound)
	env.simulateJoin("dev-own", env.devID, ans.Join.Extension)
	if !<-done {
		t.Fatal("not connected")
	}
	aenv.waitState(id, contract.StateConnected)
	if v := env.view(other, id); v.Device != contract.DeviceAnsweredElsewhere {
		t.Fatalf("other phone once connected %+v", v)
	}
	env.refuseTranscribe(other, id, true, contract.ErrNotFound)
	// The owner may: Alex's part is recorded from now, once.
	if v := env.setTranscribe(env.devID, id, true); !v.Transcribe {
		t.Fatalf("owner %+v", v)
	}
	waitFor(t, "two snoop channels", func() bool { return env.snoopsOn("trunk-own") == 2 })
	time.Sleep(50 * time.Millisecond)
	if n := env.snoopsOn("trunk-own"); n != 2 {
		t.Fatalf("%d snoop channels", n)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultPutThrough, EndReason: receptionist.EndPutThrough}
	aenv.waitIdle()
}
