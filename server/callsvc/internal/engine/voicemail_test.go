package engine

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// newVoicemailEnv is newAssistantEnv with a recorder, and short recording
// limits so the test needs no fake clock.
func newVoicemailEnv(t *testing.T) (*assistantEnv, *fakeRecorder) {
	return newVoicemailEnvWith(t, false)
}

// eventsOnly hides the fake recorder's live recordings: Asterisk's events
// alone tell that a recording writes.
type eventsOnly struct{ ari.Recorder }

// newVoicemailEnvWith is newVoicemailEnv, with a recorder that can't read
// live recordings when eventsOnly is set.
func newVoicemailEnvWith(t *testing.T, events bool) (*assistantEnv, *fakeRecorder) {
	t.Helper()
	recDir := filepath.Join(t.TempDir(), "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	rec := newFakeRecorder(recDir)
	var recorder ari.Recorder = rec
	if events {
		recorder = eventsOnly{rec}
	}
	env := newAssistantEnv(t, func(c *Config) {
		c.Recorder = recorder
		c.RecordingDir = recDir
		c.TranscriptMinDuration = 10 * time.Millisecond
		c.RecordingSettle = time.Millisecond
	})
	return env, rec
}

// voicemailSnoops waits for the call's snoop channels VoicemailStart made.
func voicemailSnoops(t *testing.T, rec *fakeRecorder, id contract.CallID, n int) []ari.SnoopParams {
	t.Helper()
	var snoops []ari.SnoopParams
	waitFor(t, "the snoop channels", func() bool {
		rec.mu.Lock()
		defer rec.mu.Unlock()
		snoops = snoops[:0]
		for _, p := range rec.snoops {
			if strings.Contains(p.AppArgs, string(id)) {
				snoops = append(snoops, p)
			}
		}
		return len(snoops) == n
	})
	return snoops
}

// snoopEnters plays Asterisk: a snoop channel enters Stasis.
func snoopEnters(env *assistantEnv, p ari.SnoopParams) {
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Args: strings.Split(p.AppArgs, ","),
		Channel: &ari.Channel{ID: p.SnoopID, Name: "Snoop/x-00000001"}})
}

// startVoicemailSnoops plays Asterisk: the call's two snoop channels enter
// Stasis.
func startVoicemailSnoops(t *testing.T, env *assistantEnv, rec *fakeRecorder, id contract.CallID) {
	t.Helper()
	for _, p := range voicemailSnoops(t, rec, id, 2) {
		snoopEnters(env, p)
	}
	waitFor(t, "both tracks recording", func() bool {
		rec.mu.Lock()
		defer rec.mu.Unlock()
		n := 0
		for _, r := range rec.records {
			if strings.Contains(r.Name, string(id)) {
				n++
			}
		}
		return n == 2
	})
}

// asyncVoicemailStart calls VoicemailStart as the bridge does, from a goroutine
// of its own; the result comes on the channel.
func asyncVoicemailStart(ctx context.Context, vh receptionist.VoicemailHandler) <-chan bool {
	res := make(chan bool, 1)
	go func() { res <- vh.VoicemailStart(ctx) }()
	return res
}

func startResult(t *testing.T, res <-chan bool, within time.Duration) bool {
	t.Helper()
	select {
	case ok := <-res:
		return ok
	case <-time.After(within):
		t.Fatalf("VoicemailStart didn't return within %v", within)
		return false
	}
}

// startVoicemail starts the voicemail of call id, with Asterisk's part.
func startVoicemail(t *testing.T, env *assistantEnv, rec *fakeRecorder, vh receptionist.VoicemailHandler, id contract.CallID) {
	t.Helper()
	res := asyncVoicemailStart(context.Background(), vh)
	startVoicemailSnoops(t, env, rec, id)
	if !startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: false with both tracks recording")
	}
}

// TestAssistantFailsVoicemail: OpenAI fails after the answer; the bridge
// apologises and the caller leaves a message. The engine records it as a
// connected call is recorded (also with transcripts off), refuses a
// pickup, plays no congestion tone, queues the transcript job after the
// assistant's part and tells the phones a message came in.
func TestAssistantFailsVoicemail(t *testing.T) {
	env, rec := newVoicemailEnv(t)
	env.simulateInbound("trunk-vm", "+31687654321")
	id := env.callID("trunk-vm")
	s := env.session()
	env.running(s)
	vh, ok := s.h.(receptionist.VoicemailHandler)
	if !ok {
		t.Fatal("the engine's handler takes no voicemail")
	}
	if !vh.VoicemailReady() {
		t.Fatal("VoicemailReady: false with a recorder")
	}
	if _, apiErr := env.eng.PickupCall(context.Background(), env.and.Device.DeviceID, id); apiErr == nil ||
		apiErr.Code != contract.ErrInvalidCallState {
		t.Fatalf("pickup during the apology: %v", apiErr)
	}
	startVoicemail(t, env, rec, vh, id)
	time.Sleep(50 * time.Millisecond)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 8000, VoicemailSpoke: true, Transcript: transcript(), Error: "openai: EOF"}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()

	if p := env.media.played["trunk-vm"]; p != "" {
		t.Errorf("played %q after the apology", p)
	}
	h := env.history(id)
	if h.EndReason != contract.EndAssistantFailed || h.Assistant.Outcome != contract.AssistantFailed ||
		h.Transcript != contract.TranscriptPending {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	env.waitPushes(contract.PushAssistantMessage, 1)

	time.Sleep(10 * time.Millisecond) // the settle
	job := env.eng.ClaimWorkerJob(context.Background(), time.Second, WorkerFeatures{Corrections: true, TranscriptFirst: true})
	if job == nil || job.CallID != id || !job.TranscriptFirst {
		t.Fatalf("job %+v", job)
	}
	if apiErr := env.eng.TranscriptResult(job.JobID, contract.WorkerResultRequest{Language: "nl",
		SummaryLater: true,
		Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackOwner, StartMS: 0, EndMS: 400, Text: "Noise on tone track"}, {Track: contract.WorkerTrackRemote, StartMS: 500, EndMS: 3000,
			Text: "Met Jan, wilt u mij terugbellen?"}},
		Models: contract.WorkerModels{STT: "whisper-large-v3"}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	tr, apiErr := env.eng.GetTranscript(id)
	if apiErr != nil || tr.State != contract.TranscriptReady || !tr.SummaryPending || len(tr.Segments) != 3 {
		t.Fatalf("transcript %+v %v", tr, apiErr)
	}
	// The message counts from the assistant's answer, never before it (the
	// test's assistant part is made up).
	found := false
	for _, seg := range tr.Segments {
		if seg.Text == "Met Jan, wilt u mij terugbellen?" {
			found = seg.Speaker == contract.SpeakerRemote && seg.StartMS >= 500
		}
	}
	if !found {
		t.Fatalf("the voicemail isn't shifted after the answer: %+v", tr.Segments)
	}
	env.noPrivateLogs("terugbellen", "+31687654321")
}

// TestAssistantFailsApologyOnly: without a recorder the bridge apologises
// only: no tone after it, no recording, no message push.
func TestAssistantFailsApologyOnly(t *testing.T) {
	env := newAssistantEnv(t, nil)
	env.simulateInbound("trunk-ap", "+31687654321")
	id := env.callID("trunk-ap")
	s := env.session()
	env.running(s)
	vh := s.h.(receptionist.VoicemailHandler)
	if vh.VoicemailReady() || vh.VoicemailStart(context.Background()) {
		t.Fatal("a voicemail without a recorder")
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackApology}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if p := env.media.played["trunk-ap"]; p != "" {
		t.Errorf("played %q after the apology", p)
	}
	h := env.history(id)
	if h.EndReason != contract.EndAssistantFailed || h.Assistant.Outcome != contract.AssistantFailed {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Errorf("%d message pushes", n)
	}
}

// TestVoicemailSnoopOnlyForItsCall: a snoop of a call the assistant has,
// without a voicemail, is still hung up.
func TestVoicemailSnoopOnlyForItsCall(t *testing.T) {
	c := &store.Call{State: contract.StateAssistant, Assistant: &store.CallAssistant{}}
	if recordsNow(c) {
		t.Error("an assistant call records without a voicemail")
	}
	c.Assistant.Voicemail = true
	if !recordsNow(c) {
		t.Error("a voicemail isn't recorded")
	}
	if !recordsNow(&store.Call{State: contract.StateConnected}) {
		t.Error("a connected call isn't recorded")
	}
}

func TestSilentVoicemailDoesNotAnnounceAMessage(t *testing.T) {
	env, rec := newVoicemailEnv(t)
	env.simulateInbound("trunk-silent", "+31687654321")
	id := env.callID("trunk-silent")
	s := env.session()
	env.running(s)
	vh := s.h.(receptionist.VoicemailHandler)
	if !vh.VoicemailReady() {
		t.Fatal("voicemail not ready")
	}
	startVoicemail(t, env, rec, vh, id)
	time.Sleep(50 * time.Millisecond)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 10000, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.eng.PushWait()
	if env.eng.TranscriptJobCount() != 1 || len(env.pushesOf(contract.PushAssistantMessage)) != 0 {
		t.Fatal("a silent recording should be checked without announcing a message")
	}
}

// TestVoicemailDuringQuietHoursSendsNoPush: a voicemail left while quiet
// hours apply becomes a transcript job and shows in Recents as usual, but
// no assistant.message push goes out, now or later.
func TestVoicemailDuringQuietHoursSendsNoPush(t *testing.T) {
	env, rec := newVoicemailEnv(t)
	env.simulateInbound("trunk-vq", "+31687654321")
	id := env.callID("trunk-vq")
	s := env.session()
	env.running(s)
	if _, err := env.eng.PatchSettings(env.and.Device.DeviceID, settingsPatch(env.eng.Settings().Version, "on", "", "")); err != nil {
		t.Fatal(err)
	}
	vh := s.h.(receptionist.VoicemailHandler)
	if !vh.VoicemailReady() {
		t.Fatal("voicemail not ready")
	}
	startVoicemail(t, env, rec, vh, id)
	time.Sleep(50 * time.Millisecond)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 8000, VoicemailSpoke: true, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	env.eng.PushWait()
	if env.eng.TranscriptJobCount() != 1 {
		t.Fatal("the voicemail is no transcript job")
	}
	if h := env.history(id); h.Transcript != contract.TranscriptPending || h.Assistant.Outcome != contract.AssistantFailed {
		t.Fatalf("history %+v %+v", h, h.Assistant)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Fatalf("%d message pushes during quiet hours", n)
	}
	if !strings.Contains(env.logText(), "without a push: quiet hours") {
		t.Fatal("no log line for the kept message")
	}
}

// voicemailRecording is call id's recording state: whether it records,
// and whether it is still a voicemail.
func (env *assistantEnv) voicemailRecording(id contract.CallID) (recording, voicemail bool) {
	env.eng.mu.RLock()
	defer env.eng.mu.RUnlock()
	c := env.eng.state.Calls[id]
	if c == nil {
		return false, false
	}
	return c.Recording != nil, c.Assistant != nil && c.Assistant.Voicemail
}

// failedVoicemailEnv is a call whose OpenAI failed, with VoicemailReady.
func failedVoicemailEnv(t *testing.T, trunk string) (*assistantEnv, *fakeRecorder, *fakeSession, receptionist.VoicemailHandler, contract.CallID) {
	t.Helper()
	return failedVoicemailEnvWith(t, trunk, false)
}

// failedVoicemailEnvWith is failedVoicemailEnv, with events alone telling
// that a recording writes when events is set.
func failedVoicemailEnvWith(t *testing.T, trunk string, events bool) (*assistantEnv, *fakeRecorder, *fakeSession, receptionist.VoicemailHandler, contract.CallID) {
	t.Helper()
	env, rec := newVoicemailEnvWith(t, events)
	env.simulateInbound(trunk, "+31687654321")
	id := env.callID(trunk)
	s := env.session()
	env.running(s)
	vh := s.h.(receptionist.VoicemailHandler)
	if !vh.VoicemailReady() {
		t.Fatal("voicemail not ready")
	}
	return env, rec, s, vh, id
}

// endWithApology ends the run the way the bridge does after the apology
// alone, and checks that the call recorded nothing.
func endWithApology(t *testing.T, env *assistantEnv, s *fakeSession, id contract.CallID) {
	t.Helper()
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackApology, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if n := env.eng.TranscriptJobCount(); n != 0 {
		t.Errorf("%d transcript jobs for a voicemail that never recorded", n)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Errorf("%d message pushes", n)
	}
}

// TestVoicemailStartWaitsForBothTracks: VoicemailStart returns only once
// Asterisk records both tracks, and not after the first.
func TestVoicemailStartWaitsForBothTracks(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-wait")
	res := asyncVoicemailStart(context.Background(), vh)
	snoops := voicemailSnoops(t, rec, id, 2)
	select {
	case ok := <-res:
		t.Fatalf("VoicemailStart returned %v before any track recorded", ok)
	case <-time.After(100 * time.Millisecond):
	}
	snoopEnters(env, snoops[0])
	select {
	case ok := <-res:
		t.Fatalf("VoicemailStart returned %v with one track recording", ok)
	case <-time.After(100 * time.Millisecond):
	}
	snoopEnters(env, snoops[1])
	if !startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: false with both tracks recording")
	}
	if recording, voicemail := env.voicemailRecording(id); !recording || !voicemail {
		t.Fatalf("recording %v voicemail %v", recording, voicemail)
	}
	time.Sleep(50 * time.Millisecond) // the message
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 3000, VoicemailSpoke: true, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if env.eng.TranscriptJobCount() != 1 {
		t.Fatal("the voicemail is no transcript job")
	}
}

// TestVoicemailSnoopFails: a snoop Asterisk refuses ends the wait at once;
// the call records nothing and the run ends with the apology alone.
func TestVoicemailSnoopFails(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-snoopfail")
	rec.mu.Lock()
	rec.snoopErr = errors.New("ari: 500")
	rec.mu.Unlock()
	start := time.Now()
	if startResult(t, asyncVoicemailStart(context.Background(), vh), 2*time.Second) {
		t.Fatal("VoicemailStart: true without a snoop channel")
	}
	if el := time.Since(start); el > time.Second {
		t.Errorf("a refused snoop took %v to report", el)
	}
	if recording, voicemail := env.voicemailRecording(id); recording || voicemail {
		t.Fatalf("after the failure: recording %v voicemail %v", recording, voicemail)
	}
	for _, tr := range contract.AllWorkerTracks {
		if _, ok := env.ari.hangupCause(store.SnoopChannelID(id, tr)); !ok {
			t.Errorf("snoop %s not hung up", tr)
		}
	}
	endWithApology(t, env, s, id)
	if !strings.Contains(env.logText(), `"voicemail_step":"snoop"`) {
		t.Error("no log line with the failed step")
	}
}

// TestVoicemailRecordFails: Asterisk refuses to record a track: the wait
// ends, both snoops are hung up and their recordings deleted.
func TestVoicemailRecordFails(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-recfail")
	rec.mu.Lock()
	rec.recordErr = errors.New("ari: 422")
	rec.mu.Unlock()
	res := asyncVoicemailStart(context.Background(), vh)
	for _, p := range voicemailSnoops(t, rec, id, 2) {
		snoopEnters(env, p)
	}
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true while recording failed")
	}
	if recording, voicemail := env.voicemailRecording(id); recording || voicemail {
		t.Fatalf("after the failure: recording %v voicemail %v", recording, voicemail)
	}
	waitFor(t, "the recordings deleted", func() bool {
		rec.mu.Lock()
		defer rec.mu.Unlock()
		n := 0
		for _, d := range rec.deleted {
			if strings.Contains(d, string(id)) {
				n++
			}
		}
		return n == 2
	})
	endWithApology(t, env, s, id)
}

// TestVoicemailRecordingTimesOut: a snoop that never enters Stasis ends
// the wait when its time is up. One track that did record is hung up and
// deleted, and the other snoop, entering Stasis late, is hung up without
// recording.
func TestVoicemailRecordingTimesOut(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-late")
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	start := time.Now()
	res := asyncVoicemailStart(ctx, vh)
	snoops := voicemailSnoops(t, rec, id, 2)
	snoopEnters(env, snoops[0])
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true with one track")
	}
	if el := time.Since(start); el < 250*time.Millisecond || el > time.Second {
		t.Errorf("the wait lasted %v, want its 300 ms", el)
	}
	if recording, voicemail := env.voicemailRecording(id); recording || voicemail {
		t.Fatalf("after the timeout: recording %v voicemail %v", recording, voicemail)
	}
	if _, ok := env.ari.hangupCause(snoops[0].SnoopID); !ok {
		t.Error("the recording snoop wasn't hung up")
	}
	rec.mu.Lock()
	records := len(rec.records)
	rec.mu.Unlock()
	snoopEnters(env, snoops[1]) // late
	rec.mu.Lock()
	lateRecords := len(rec.records)
	rec.mu.Unlock()
	if lateRecords != records {
		t.Error("a late snoop recorded after the voicemail was given up")
	}
	if recording, _ := env.voicemailRecording(id); recording {
		t.Error("a late snoop brought the recording back")
	}
	endWithApology(t, env, s, id)
	if !strings.Contains(env.logText(), `"voicemail_step":"timeout"`) {
		t.Error("no log line with the timeout")
	}
}

// TestVoicemailCallerHangsUpWhileStarting: the caller hangs up while the
// recording starts. The run's end cancels the wait; the call's end takes
// care of what was started, and no job or push follows.
func TestVoicemailCallerHangsUpWhileStarting(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-gone")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	res := asyncVoicemailStart(ctx, vh)
	snoops := voicemailSnoops(t, rec, id, 2)
	snoopEnters(env, snoops[0])
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-gone"}, Cause: 16})
	env.waitState(id, contract.StateEnded)
	cancel() // the bridge sees the media leg go
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true for a call that ended")
	}
	snoopEnters(env, snoops[1])
	select {
	case s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackApology}:
	default:
	}
	env.waitIdle()
	if n := env.eng.TranscriptJobCount(); n != 0 {
		t.Errorf("%d transcript jobs", n)
	}
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Errorf("%d message pushes", n)
	}
	for _, p := range snoops {
		if _, ok := env.ari.hangupCause(p.SnoopID); !ok {
			t.Errorf("snoop %s not hung up", p.SnoopID)
		}
	}
}

// TestVoicemailStartOnlyOnce: a second VoicemailStart for the same call
// records nothing more.
func TestVoicemailStartOnlyOnce(t *testing.T) {
	env, rec, _, vh, id := failedVoicemailEnv(t, "trunk-twice")
	startVoicemail(t, env, rec, vh, id)
	if startResult(t, asyncVoicemailStart(context.Background(), vh), time.Second) {
		t.Fatal("a second voicemail started")
	}
	if recording, voicemail := env.voicemailRecording(id); !recording || !voicemail {
		t.Fatalf("the first voicemail was undone: recording %v voicemail %v", recording, voicemail)
	}
}

// recordingEvent plays Asterisk: a Recording* event of one track of call
// id, recording that track's snoop channel.
func recordingEvent(env *assistantEnv, typ, state string, id contract.CallID, tr contract.WorkerTrack) {
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: typ, Application: contract.StasisApp,
		Recording: &ari.LiveRecording{Name: store.RecordingName(id, tr), Format: store.RecordingFormat,
			TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, tr)), State: state}})
}

// noStartResult fails when VoicemailStart returns within d.
func noStartResult(t *testing.T, res <-chan bool, d time.Duration, why string) {
	t.Helper()
	select {
	case ok := <-res:
		t.Fatalf("VoicemailStart returned %v %s", ok, why)
	case <-time.After(d):
	}
}

// recordingNames are the stored recordings of call id's two tracks.
func recordingNames(id contract.CallID) []string {
	var names []string
	for _, tr := range contract.AllWorkerTracks {
		names = append(names, store.RecordingName(id, tr))
	}
	return names
}

// undone checks that a voicemail that never got its tone left nothing:
// the call records nothing, both snoops are hung up and both recordings
// deleted.
func undone(t *testing.T, env *assistantEnv, rec *fakeRecorder, id contract.CallID) {
	t.Helper()
	if recording, voicemail := env.voicemailRecording(id); recording || voicemail {
		t.Fatalf("recording %v voicemail %v", recording, voicemail)
	}
	waitFor(t, "both snoops hung up", func() bool {
		for _, tr := range contract.AllWorkerTracks {
			if _, ok := env.ari.hangupCause(store.SnoopChannelID(id, tr)); !ok {
				return false
			}
		}
		return true
	})
	waitFor(t, "both recordings deleted", func() bool {
		del := rec.deletedNames()
		for _, n := range recordingNames(id) {
			if !slices.Contains(del, n) {
				return false
			}
		}
		return true
	})
}

// TestVoicemailToneWaitsForAsteriskToWrite: Asterisk accepted both record
// requests, but its recordings are only queued: no yes until both are read
// back writing, and a RecordingStarted of one track isn't enough.
func TestVoicemailToneWaitsForAsteriskToWrite(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-queued")
	remote, owner := store.RecordingName(id, contract.WorkerTrackRemote), store.RecordingName(id, contract.WorkerTrackOwner)
	rec.setLive(ari.RecordingQueued, remote, owner)
	res := asyncVoicemailStart(context.Background(), vh)
	startVoicemailSnoops(t, env, rec, id)
	noStartResult(t, res, 3*voicemailPoll, "with both recordings queued")
	rec.setLive(ari.RecordingRecording, remote)
	recordingEvent(env, ari.EventRecordingStarted, ari.RecordingRecording, id, contract.WorkerTrackRemote)
	noStartResult(t, res, 3*voicemailPoll, "with one track writing")
	rec.setLive(ari.RecordingRecording, owner) // no event: the reads find it
	if !startResult(t, res, time.Second) {
		t.Fatal("VoicemailStart: false with both tracks writing")
	}
	if recording, voicemail := env.voicemailRecording(id); !recording || !voicemail {
		t.Fatalf("recording %v voicemail %v", recording, voicemail)
	}
	time.Sleep(50 * time.Millisecond)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 3000, VoicemailSpoke: true, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if env.eng.TranscriptJobCount() != 1 {
		t.Fatal("the voicemail is no transcript job")
	}
}

// TestVoicemailEventsDecide: without live reads (or when they fail) the
// RecordingStarted events decide. Only an event of this call's track, for
// that track's snoop and in the state "recording", counts: events of other
// calls, other recordings, other channels, other states and repeats don't.
func TestVoicemailEventsDecide(t *testing.T) {
	for _, tc := range []struct {
		name       string
		eventsOnly bool
		readErr    error
	}{
		{"events only", true, nil},
		{"live reads fail", false, errors.New("ari: status 500")},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env, rec, _, vh, id := failedVoicemailEnvWith(t, "trunk-ev", tc.eventsOnly)
			rec.mu.Lock()
			rec.liveErr = tc.readErr
			rec.mu.Unlock()
			res := asyncVoicemailStart(context.Background(), vh)
			startVoicemailSnoops(t, env, rec, id)
			noStartResult(t, res, 3*voicemailPoll, "with both requests accepted and no RecordingStarted")

			ctx := context.Background()
			other := contract.NewCallID()
			remote := store.RecordingName(id, contract.WorkerTrackRemote)
			for _, ev := range []ari.Event{
				{Type: ari.EventRecordingStarted},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: "other", TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackOwner)), State: ari.RecordingRecording}},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: store.RecordingName(other, contract.WorkerTrackOwner), TargetURI: ari.ChannelTarget(store.SnoopChannelID(other, contract.WorkerTrackOwner)), State: ari.RecordingRecording}},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: store.RecordingName(id, contract.WorkerTrackOwner), TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackRemote)), State: ari.RecordingRecording}},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: store.RecordingName(id, contract.WorkerTrackOwner), TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackOwner)), State: ari.RecordingQueued}},
				{Type: "RecordingPaused", Recording: &ari.LiveRecording{Name: store.RecordingName(id, contract.WorkerTrackOwner), TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackOwner)), State: ari.RecordingRecording}},
				// Another call's recording that ends fails nothing here.
				{Type: ari.EventRecordingFinished, Recording: &ari.LiveRecording{Name: store.RecordingName(other, contract.WorkerTrackRemote), TargetURI: ari.ChannelTarget(store.SnoopChannelID(other, contract.WorkerTrackRemote)), State: ari.RecordingDone}},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: remote, TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackRemote)), State: ari.RecordingRecording}},
				{Type: ari.EventRecordingStarted, Recording: &ari.LiveRecording{Name: remote, TargetURI: ari.ChannelTarget(store.SnoopChannelID(id, contract.WorkerTrackRemote)), State: ari.RecordingRecording}},
			} {
				env.eng.HandleARIEvent(ctx, ev)
			}
			noStartResult(t, res, 3*voicemailPoll, "with only the remote track's RecordingStarted")
			recordingEvent(env, ari.EventRecordingStarted, ari.RecordingRecording, id, contract.WorkerTrackOwner)
			if !startResult(t, res, time.Second) {
				t.Fatal("VoicemailStart: false with both RecordingStarted")
			}
			if recording, voicemail := env.voicemailRecording(id); !recording || !voicemail {
				t.Fatalf("recording %v voicemail %v", recording, voicemail)
			}
		})
	}
}

// TestVoicemailRecordingEndsBeforeTheTone: a recording that fails or ends
// before both write ends the wait at once, early or late in it: no yes,
// nothing left over, no job and no push.
func TestVoicemailRecordingEndsBeforeTheTone(t *testing.T) {
	for _, tc := range []struct {
		name, step string
		eventsOnly bool
		// end plays Asterisk once the remote snoop recorded, before the
		// owner's (early) or after it (late).
		early bool
		end   func(env *assistantEnv, rec *fakeRecorder, id contract.CallID)
	}{
		{"finished before the other track", vmRecordEnded, true, true, func(env *assistantEnv, _ *fakeRecorder, id contract.CallID) {
			recordingEvent(env, ari.EventRecordingFinished, ari.RecordingDone, id, contract.WorkerTrackRemote)
		}},
		{"failed", vmRecordFailed, true, false, func(env *assistantEnv, _ *fakeRecorder, id contract.CallID) {
			recordingEvent(env, ari.EventRecordingFailed, ari.RecordingFailed, id, contract.WorkerTrackOwner)
		}},
		{"canceled", vmRecordEnded, false, false, func(env *assistantEnv, _ *fakeRecorder, id contract.CallID) {
			recordingEvent(env, ari.EventRecordingFinished, ari.RecordingCanceled, id, contract.WorkerTrackOwner)
		}},
		{"live recording over", vmRecordEnded, false, false, func(_ *assistantEnv, rec *fakeRecorder, id contract.CallID) {
			rec.setLive("gone", store.RecordingName(id, contract.WorkerTrackRemote))
		}},
		{"live recording done", vmRecordEnded, false, false, func(_ *assistantEnv, rec *fakeRecorder, id contract.CallID) {
			rec.setLive(ari.RecordingDone, store.RecordingName(id, contract.WorkerTrackOwner))
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env, rec, s, vh, id := failedVoicemailEnvWith(t, "trunk-end", tc.eventsOnly)
			rec.setLive(ari.RecordingQueued, recordingNames(id)...)
			res := asyncVoicemailStart(context.Background(), vh)
			snoops := voicemailSnoops(t, rec, id, 2)
			snoopEnters(env, snoops[0])
			if tc.early {
				tc.end(env, rec, id)
				snoopEnters(env, snoops[1])
			} else {
				snoopEnters(env, snoops[1])
				noStartResult(t, res, 2*voicemailPoll, "with both recordings queued")
				tc.end(env, rec, id)
			}
			start := time.Now()
			if startResult(t, res, 2*time.Second) {
				t.Fatal("VoicemailStart: true for a recording that ended")
			}
			if el := time.Since(start); el > 500*time.Millisecond {
				t.Errorf("the end took %v to report", el)
			}
			undone(t, env, rec, id)
			// What Asterisk says afterwards changes nothing.
			rec.setLive(ari.RecordingRecording, recordingNames(id)...)
			for _, tr := range contract.AllWorkerTracks {
				recordingEvent(env, ari.EventRecordingStarted, ari.RecordingRecording, id, tr)
			}
			if recording, _ := env.voicemailRecording(id); recording {
				t.Fatal("a late RecordingStarted brought the recording back")
			}
			endWithApology(t, env, s, id)
			if !strings.Contains(env.logText(), `"voicemail_step":"`+tc.step+`"`) {
				t.Errorf("no log line with the step %s", tc.step)
			}
		})
	}
}

// TestVoicemailEndDuringTheLastCheck: a RecordingFinished that comes while
// the live recordings are read back for the last time still fails the
// start, though both reads said "recording".
func TestVoicemailEndDuringTheLastCheck(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-race")
	owner := store.RecordingName(id, contract.WorkerTrackOwner)
	var once sync.Once
	rec.mu.Lock()
	rec.onLive = func(name string) {
		if name == owner {
			once.Do(func() {
				recordingEvent(env, ari.EventRecordingFinished, ari.RecordingDone, id, contract.WorkerTrackRemote)
			})
		}
	}
	rec.mu.Unlock()
	res := asyncVoicemailStart(context.Background(), vh)
	startVoicemailSnoops(t, env, rec, id)
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true after a track's recording finished")
	}
	undone(t, env, rec, id)
	endWithApology(t, env, s, id)
}

// TestVoicemailQueuedForever: recordings that stay queued (a snoop that
// never gets to record) end the wait at its limit with nothing left over;
// a recording that starts after that changes nothing.
func TestVoicemailQueuedForever(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-stuck")
	rec.setLive(ari.RecordingQueued, recordingNames(id)...)
	ctx, cancel := context.WithTimeout(context.Background(), 400*time.Millisecond)
	defer cancel()
	start := time.Now()
	res := asyncVoicemailStart(ctx, vh)
	startVoicemailSnoops(t, env, rec, id)
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true with both recordings queued")
	}
	if el := time.Since(start); el < 350*time.Millisecond || el > time.Second {
		t.Errorf("the wait lasted %v, want its 400 ms", el)
	}
	undone(t, env, rec, id)
	rec.setLive(ari.RecordingRecording, recordingNames(id)...)
	for _, tr := range contract.AllWorkerTracks {
		recordingEvent(env, ari.EventRecordingStarted, ari.RecordingRecording, id, tr)
	}
	if recording, _ := env.voicemailRecording(id); recording {
		t.Fatal("a late start brought the recording back")
	}
	endWithApology(t, env, s, id)
	if !strings.Contains(env.logText(), `"voicemail_step":"timeout"`) {
		t.Error("no log line with the timeout")
	}
}

// TestVoicemailCancelEndsTheWait: the bridge stops waiting: the engine's
// wait ends at once and undoes the recording.
func TestVoicemailCancelEndsTheWait(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-cancel")
	rec.setLive(ari.RecordingQueued, recordingNames(id)...)
	res := asyncVoicemailStart(context.Background(), vh)
	startVoicemailSnoops(t, env, rec, id)
	noStartResult(t, res, 2*voicemailPoll, "with both recordings queued")
	vh.VoicemailCancel()
	if startResult(t, res, 500*time.Millisecond) {
		t.Fatal("VoicemailStart: true after VoicemailCancel")
	}
	undone(t, env, rec, id)
	endWithApology(t, env, s, id)
	if !strings.Contains(env.logText(), `"voicemail_step":"cancelled"`) {
		t.Error("no log line with the cancel")
	}
}

// TestVoicemailCancelUndoesALateYes: VoicemailStart said yes after the
// bridge had stopped waiting (no tone played): VoicemailCancel undoes the
// recording, so the call gets no transcript job and the phones no message.
func TestVoicemailCancelUndoesALateYes(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-lateyes")
	startVoicemail(t, env, rec, vh, id)
	vh.VoicemailCancel()
	undone(t, env, rec, id)
	vh.VoicemailCancel() // twice changes nothing
	endWithApology(t, env, s, id)
	if !strings.Contains(env.logText(), "was dropped") {
		t.Error("no log line for the dropped recording")
	}
}

// TestVoicemailLateEventsChangeNothing: once the tone may play, Recording*
// events of the call's tracks don't undo the recording: the message is a
// job as usual.
func TestVoicemailLateEventsChangeNothing(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-lateev")
	startVoicemail(t, env, rec, vh, id)
	recordingEvent(env, ari.EventRecordingStarted, ari.RecordingRecording, id, contract.WorkerTrackRemote)
	recordingEvent(env, ari.EventRecordingFailed, ari.RecordingFailed, id, contract.WorkerTrackOwner)
	recordingEvent(env, ari.EventRecordingFinished, ari.RecordingDone, id, contract.WorkerTrackRemote)
	if recording, voicemail := env.voicemailRecording(id); !recording || !voicemail {
		t.Fatalf("recording %v voicemail %v after late events", recording, voicemail)
	}
	time.Sleep(50 * time.Millisecond)
	s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed,
		Fallback: receptionist.FallbackVoicemail, VoicemailMS: 3000, VoicemailSpoke: true, Transcript: transcript()}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	if env.eng.TranscriptJobCount() != 1 {
		t.Fatal("the voicemail is no transcript job")
	}
	env.waitPushes(contract.PushAssistantMessage, 1)
}

// Both record requests can be accepted long before either track writes.
// The trunk can go away before the bridge learns that its wait is over.
func TestVoicemailCallerHangsUpWithBothTracksQueued(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-queued-gone")
	rec.setLive(ari.RecordingQueued, recordingNames(id)...)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	res := asyncVoicemailStart(ctx, vh)
	startVoicemailSnoops(t, env, rec, id)
	noStartResult(t, res, 3*env.eng.cfg.TranscriptMinDuration, "with both recordings queued")
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-queued-gone"}, Cause: 16})
	env.waitState(id, contract.StateEnded)
	cancel()
	if startResult(t, res, 2*time.Second) {
		t.Fatal("VoicemailStart: true for a call that ended")
	}
	select {
	case s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, Fallback: receptionist.FallbackApology}:
	default:
	}
	env.waitIdle()
	if n := env.eng.TranscriptJobCount(); n != 0 {
		t.Fatalf("%d transcript jobs before the voicemail tone", n)
	}
	env.eng.PushWait()
	if n := len(env.pushesOf(contract.PushAssistantMessage)); n != 0 {
		t.Errorf("%d message pushes before the voicemail tone", n)
	}
	undone(t, env, rec, id)
}

// On restart the service reconciles the saved call without the original
// assistantRun. Accepted record requests still do not prove a message began.
func TestVoicemailRestartBeforeBothTracksWrite(t *testing.T) {
	env, rec, s, vh, id := failedVoicemailEnv(t, "trunk-restart-queued")
	rec.setLive(ari.RecordingQueued, recordingNames(id)...)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	res := asyncVoicemailStart(ctx, vh)
	startVoicemailSnoops(t, env, rec, id)
	env.eng.Flush()
	dir := t.TempDir()
	if err := os.CopyFS(filepath.Join(dir, "state"), os.DirFS(filepath.Join(env.dir, "state"))); err != nil {
		t.Fatal(err)
	}
	cancel()
	if startResult(t, res, time.Second) {
		t.Fatal("recording started while queued")
	}
	endWithApology(t, env, s, id)

	restarted := startTranscriptEngine(t, dir, &fakeClock{t: time.Now().Add(4 * time.Second)}, newFakeRecorder(t.TempDir()), newFakeARI(), &lockedBuffer{})
	defer restarted.Close()
	rows := restarted.ListHistory(env.ios.Device.DeviceID, contract.HistoryQuery{}).Entries
	if len(rows) != 1 || rows[0].CallID != id || rows[0].EndReason != contract.EndServiceRestart {
		t.Fatal("expected the unfinished call to end on restart")
	}
	if n := restarted.TranscriptJobCount(); n != 0 {
		t.Fatalf("%d transcript jobs for unconfirmed voicemail on restart", n)
	}
}
