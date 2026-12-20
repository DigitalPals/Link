package engine

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// fakeRecorder plays Asterisk's part in recording: snoop channels, a WAV
// file per recording in dir, the stored recordings list and deletes, and
// the live recordings (ari.LiveRecorder).
type fakeRecorder struct {
	mu        sync.Mutex
	dir       string
	snoops    []ari.SnoopParams
	snoopOn   []string
	records   []ari.RecordParams
	deleted   []string
	stored    map[string]bool
	snoopErr  error
	recordErr error
	audio     int // bytes of samples per file
	// The live recordings: the channel each records, and the state a test
	// set ("recording" when none, "gone" for one that is over). liveErr
	// fails every read; onLive runs on each read, before its answer.
	target  map[string]string
	live    map[string]string
	liveErr error
	onLive  func(name string)
	reads   int
}

func newFakeRecorder(dir string) *fakeRecorder {
	return &fakeRecorder{dir: dir, stored: map[string]bool{}, audio: 3200,
		target: map[string]string{}, live: map[string]string{}}
}

// testWAV is a 16 kHz mono 16-bit WAV with n bytes of silence.
func testWAV(n int) []byte {
	var b bytes.Buffer
	b.WriteString("RIFF")
	_ = binary.Write(&b, binary.LittleEndian, uint32(36+n))
	b.WriteString("WAVEfmt ")
	_ = binary.Write(&b, binary.LittleEndian, []any{uint32(16), uint16(1), uint16(1), uint32(16000), uint32(32000), uint16(2), uint16(16)})
	b.WriteString("data")
	_ = binary.Write(&b, binary.LittleEndian, uint32(n))
	b.Write(make([]byte, n))
	return b.Bytes()
}

func (f *fakeRecorder) SnoopChannel(_ context.Context, channelID string, p ari.SnoopParams) (*ari.Channel, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.snoopErr != nil {
		return nil, f.snoopErr
	}
	f.snoops = append(f.snoops, p)
	f.snoopOn = append(f.snoopOn, channelID)
	return &ari.Channel{ID: p.SnoopID, Name: "Snoop/" + channelID + "-00000001"}, nil
}

func (f *fakeRecorder) RecordChannel(_ context.Context, channelID string, p ari.RecordParams) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.recordErr != nil {
		return f.recordErr
	}
	f.records = append(f.records, p)
	f.target[p.Name] = channelID
	f.stored[p.Name] = true
	return os.WriteFile(filepath.Join(f.dir, p.Name+"."+p.Format), testWAV(f.audio), 0o640)
}

func (f *fakeRecorder) LiveRecording(_ context.Context, name string) (*ari.LiveRecording, error) {
	f.mu.Lock()
	hook := f.onLive
	f.reads++
	f.mu.Unlock()
	if hook != nil {
		hook(name)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.liveErr != nil {
		return nil, f.liveErr
	}
	target, ok := f.target[name]
	state := f.live[name]
	if !ok || state == "gone" {
		return nil, ari.ErrNotFound
	}
	if state == "" {
		state = ari.RecordingRecording
	}
	return &ari.LiveRecording{Name: name, Format: "wav16", TargetURI: ari.ChannelTarget(target), State: state}, nil
}

// setLive sets the live state of recordings ("gone": over).
func (f *fakeRecorder) setLive(state string, names ...string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, n := range names {
		f.live[n] = state
	}
}

func (f *fakeRecorder) ListStoredRecordings(context.Context) ([]ari.StoredRecording, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []ari.StoredRecording
	for n := range f.stored {
		out = append(out, ari.StoredRecording{Name: n, Format: "wav16"})
	}
	return out, nil
}

func (f *fakeRecorder) DeleteStoredRecording(_ context.Context, name string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.deleted = append(f.deleted, name)
	delete(f.stored, name)
	_ = os.Remove(filepath.Join(f.dir, name+".wav16"))
	return nil
}

// addStored puts a recording Link didn't make (or an orphan) in place.
func (f *fakeRecorder) addStored(name string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.stored[name] = true
	_ = os.WriteFile(filepath.Join(f.dir, name+".wav16"), testWAV(f.audio), 0o640)
}

func (f *fakeRecorder) snoopCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.snoops)
}

func (f *fakeRecorder) deletedNames() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.deleted)
}

func (f *fakeRecorder) isStored(name string) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.stored[name]
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// transcriptEnv is an engine with a fake ARI, a fake recorder and a fake
// clock on a state directory that a test can start again (a restart).
type transcriptEnv struct {
	*testHarness
	clock *fakeClock
	rec   *fakeRecorder
	logs  *syncBuffer
	devID contract.DeviceID
}

func startTranscriptEngine(t *testing.T, dir string, clock *fakeClock, rec *fakeRecorder, fa *fakeARI, logs io.Writer) *Engine {
	t.Helper()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	eng := New(Config{
		Mobile:              &mobileFixture{},
		Version:             "test",
		APIBaseURL:          "https://10.42.0.40:8443",
		SPKIPin:             strings.Repeat("C", 43),
		RingTimeout:         5 * time.Second,
		JoinTimeout:         5 * time.Second,
		OutboundJoinTimeout: 5 * time.Second,
		OutboundDialTimeout: 5 * time.Second,
		Now:                 clock.Now,
		Logger:              slog.New(slog.NewJSONHandler(logs, nil)),
		Recorder:            rec,
		RecordingDir:        rec.dir,
	}, fs, st, fa, []contract.PushSender{&fakePushSender{provider: contract.PushAPNsVoIP}, &fakePushSender{provider: contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")}, push.WithBackoff([]time.Duration{5 * time.Millisecond}))
	eng.OnARIConnect(context.Background())
	return eng
}

func newTranscriptEnv(t *testing.T, enabled bool) *transcriptEnv {
	t.Helper()
	dir := t.TempDir()
	recDir := filepath.Join(dir, "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: time.Date(2026, 12, 14, 20, 0, 0, 0, time.UTC)}
	rec := newFakeRecorder(recDir)
	fa := newFakeARI()
	logs := &syncBuffer{}
	eng := startTranscriptEngine(t, dir, clock, rec, fa, logs)
	env := &transcriptEnv{
		testHarness: &testHarness{t: t, dir: dir, ari: fa, eng: eng},
		clock:       clock,
		rec:         rec,
		logs:        logs,
	}
	t.Cleanup(func() { env.eng.Close() })
	env.devID = env.enrollDevice("Pixel", contract.PlatformAndroid).Device.DeviceID
	if enabled {
		env.setTranscripts(true)
	}
	return env
}

func (env *transcriptEnv) setTranscripts(on bool) {
	env.t.Helper()
	v := env.eng.Settings().Version
	if _, apiErr := env.eng.PatchSettings(env.devID, contract.PatchSettingsRequest{Version: &v,
		Transcripts: &contract.TranscriptsPatch{Enabled: &on}}); apiErr != nil {
		env.t.Fatalf("PatchSettings: %v", apiErr)
	}
}

// restart closes the engine and starts a new one on the same state.
func (env *transcriptEnv) restart() {
	env.t.Helper()
	env.eng.Close()
	env.ari = newFakeARI()
	env.eng = startTranscriptEngine(env.t, env.dir, env.clock, env.rec, env.ari, env.logs)
}

// connectInbound rings, answers and joins an inbound call to connected.
func (env *transcriptEnv) connectInbound(trunkID string) contract.CallID {
	env.t.Helper()
	ctx := context.Background()
	env.simulateInbound(trunkID, "+31612345678")
	env.eng.PushWait()
	active := env.eng.ActiveCallsFor(env.devID)
	if len(active) != 1 {
		env.t.Fatalf("active calls: %+v", active)
	}
	callID := active[0].CallID
	ans, apiErr := env.eng.AnswerCall(ctx, env.devID, callID)
	if apiErr != nil || ans.Join == nil {
		env.t.Fatalf("AnswerCall: %+v %v", ans, apiErr)
	}
	env.simulateJoin("dev-"+trunkID, env.devID, ans.Join.Extension)
	if v, _ := env.eng.GetCall(env.devID, callID); v.State != contract.StateConnected {
		env.t.Fatalf("call not connected: %+v", v)
	}
	return callID
}

// startSnoops delivers the snoop channels' StasisStart events as Asterisk
// would once it created them.
func (env *transcriptEnv) startSnoops(callID contract.CallID) {
	env.t.Helper()
	var snoops []ari.SnoopParams
	waitFor(env.t, "two snoop channels", func() bool {
		env.rec.mu.Lock()
		defer env.rec.mu.Unlock()
		snoops = snoops[:0]
		for _, p := range env.rec.snoops {
			if strings.Contains(p.AppArgs, string(callID)) {
				snoops = append(snoops, p)
			}
		}
		return len(snoops) == 2
	})
	for _, p := range snoops {
		env.eng.HandleARIEvent(context.Background(), ari.Event{
			Type:    "StasisStart",
			Args:    strings.Split(p.AppArgs, ","),
			Channel: &ari.Channel{ID: p.SnoopID, Name: "Snoop/x-00000001"},
		})
	}
}

// hangupTrunk ends a connected call from the line's side.
func (env *transcriptEnv) hangupTrunk(trunkID string) {
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunkID}, Cause: 16})
}

func (env *transcriptEnv) historyTranscript(callID contract.CallID) contract.TranscriptState {
	env.t.Helper()
	for _, e := range env.eng.ListHistory(env.devID, contract.HistoryQuery{Limit: 100}).Entries {
		if e.CallID == callID {
			return e.Transcript
		}
	}
	env.t.Fatalf("no history entry for %s", callID)
	return ""
}

// recordedCall makes a connected, recorded call of d and ends it.
func (env *transcriptEnv) recordedCall(trunkID string, d time.Duration) contract.CallID {
	env.t.Helper()
	callID := env.connectInbound(trunkID)
	env.startSnoops(callID)
	env.clock.Add(d)
	env.hangupTrunk(trunkID)
	return callID
}

func nextTranscriptEvent(t *testing.T, ch <-chan SSEEvent) contract.TranscriptEvent {
	t.Helper()
	timeout := time.After(2 * time.Second)
	for {
		select {
		case ev := <-ch:
			if ev.Type != contract.EventTranscript {
				continue
			}
			var te contract.TranscriptEvent
			if err := json.Unmarshal(ev.Data, &te); err != nil {
				t.Fatal(err)
			}
			if fe := te.Validate(); fe != nil {
				t.Fatalf("invalid transcript event: %v", fe)
			}
			return te
		case <-timeout:
			t.Fatal("no transcript event")
		}
	}
}

func noTranscriptEvent(t *testing.T, ch <-chan SSEEvent) {
	t.Helper()
	for {
		select {
		case ev := <-ch:
			if ev.Type == contract.EventTranscript {
				t.Fatalf("unexpected transcript event: %s", ev.Data)
			}
		case <-time.After(50 * time.Millisecond):
			return
		}
	}
}

func testResult() contract.WorkerResultRequest {
	return contract.WorkerResultRequest{
		Language: "nl",
		Segments: []contract.WorkerSegment{
			{Track: contract.WorkerTrackRemote, StartMS: 600, EndMS: 2100, Text: "Tandartspraktijk De Linde, goedemiddag."},
			{Track: contract.WorkerTrackOwner, StartMS: 2400, EndMS: 6800, Text: "Goedemiddag, ik wil mijn afspraak verzetten."},
		},
		Summary: "Alex verzette zijn afspraak bij de tandarts naar dinsdag.",
		Models:  contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
	}
}

// TestTranscriptRecordingAndJobFlow: with transcripts on, a connected call
// gets two snoop channels on its trunk leg (spy in = remote, spy out =
// owner), each recorded to wav16 with the 2-hour cap; the snoops' own
// events never touch the call; when it ends, a job is queued, the entry
// shows pending and the streams hear it; the worker claims it with a
// 30-minute lease, downloads both tracks and posts the result, which makes
// it ready, deletes the audio and ends the job.
func TestTranscriptRecordingAndJobFlow(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	stream, unsub := env.eng.SSE().Subscribe(env.devID)
	defer unsub()

	callID := env.connectInbound("trunk-rec-1")
	waitFor(t, "two snoop channels", func() bool { return env.rec.snoopCount() == 2 })
	env.rec.mu.Lock()
	snoops, on := slices.Clone(env.rec.snoops), slices.Clone(env.rec.snoopOn)
	env.rec.mu.Unlock()
	if on[0] != "trunk-rec-1" || on[1] != "trunk-rec-1" {
		t.Fatalf("snoops not on the trunk leg: %v", on)
	}
	want := map[string]string{"in": "remote", "out": "owner"}
	for _, p := range snoops {
		if p.App != contract.StasisApp || p.AppArgs != "snoop,"+string(callID)+","+want[p.Spy] ||
			p.SnoopID != store.SnoopChannelID(callID, contract.WorkerTrack(want[p.Spy])) {
			t.Fatalf("snoop params %+v", p)
		}
	}

	env.startSnoops(callID)
	env.rec.mu.Lock()
	records := slices.Clone(env.rec.records)
	env.rec.mu.Unlock()
	if len(records) != 2 {
		t.Fatalf("records = %+v", records)
	}
	for _, r := range records {
		if r.Format != "wav16" || r.MaxDurationSeconds != 7200 || r.IfExists != "fail" ||
			(r.Name != store.RecordingName(callID, "remote") && r.Name != store.RecordingName(callID, "owner")) {
			t.Fatalf("record params %+v", r)
		}
	}
	// A repeated StasisStart of a snoop changes nothing; neither does its
	// channel going while the call lasts.
	env.startSnoops(callID)
	env.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisEnd", Channel: &ari.Channel{ID: store.SnoopChannelID(callID, "remote")}})
	env.eng.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: store.SnoopChannelID(callID, "owner")}})
	if v, _ := env.eng.GetCall(env.devID, callID); v.State != contract.StateConnected {
		t.Fatalf("a snoop's events ended the call: %+v", v)
	}
	if active := env.eng.ActiveCallsFor(env.devID); len(active) != 1 {
		t.Fatalf("a snoop became a call: %+v", active)
	}
	if _, hung := env.ari.hangupCause(store.SnoopChannelID(callID, "remote")); hung {
		t.Fatal("a snoop of a connected call was hung up")
	}

	env.clock.Add(42 * time.Second)
	env.hangupTrunk("trunk-rec-1")
	if ev := nextTranscriptEvent(t, stream); ev.CallID != callID || ev.State != contract.TranscriptPending {
		t.Fatalf("event %+v", ev)
	}
	for _, tr := range contract.AllWorkerTracks {
		if _, hung := env.ari.hangupCause(store.SnoopChannelID(callID, tr)); !hung {
			t.Fatalf("snoop %s not hung up with the call", tr)
		}
	}
	if got := env.historyTranscript(callID); got != contract.TranscriptPending {
		t.Fatalf("history transcript %q", got)
	}
	if tr, apiErr := env.eng.GetTranscript(callID); apiErr != nil || tr.State != contract.TranscriptPending || tr.Validate() != nil {
		t.Fatalf("GetTranscript pending = %+v %v", tr, apiErr)
	}

	// Not before the recording settled.
	if job := env.eng.ClaimTranscriptJob(ctx, 0); job != nil {
		t.Fatalf("claimed before the recording settled: %+v", job)
	}
	env.clock.Add(6 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil {
		t.Fatal("no job")
	}
	if fe := (contract.WorkerClaimResponse{Job: *job}).Validate(); fe != nil {
		t.Fatalf("invalid job: %v", fe)
	}
	if job.CallID != callID || job.Direction != contract.DirectionInbound || job.DurationS != 42 ||
		!job.LeaseExpiresAt.Equal(env.clock.Now().Add(30*time.Minute)) {
		t.Fatalf("job %+v", job)
	}
	if again := env.eng.ClaimTranscriptJob(ctx, 0); again != nil {
		t.Fatalf("a leased job was claimed again: %+v", again)
	}

	for _, tr := range contract.AllWorkerTracks {
		rc, size, apiErr := env.eng.OpenTranscriptAudio(job.JobID, tr)
		if apiErr != nil {
			t.Fatalf("audio %s: %v", tr, apiErr)
		}
		b, _ := io.ReadAll(rc)
		_ = rc.Close()
		if int64(len(b)) != size || string(b[:4]) != "RIFF" || string(b[8:12]) != "WAVE" {
			t.Fatalf("audio %s: %d bytes of %d", tr, len(b), size)
		}
	}
	if _, _, apiErr := env.eng.OpenTranscriptAudio(job.JobID, "assistant"); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("unknown track: %v", apiErr)
	}

	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatalf("TranscriptResult: %v", apiErr)
	}
	if ev := nextTranscriptEvent(t, stream); ev.CallID != callID || ev.State != contract.TranscriptReady {
		t.Fatalf("event %+v", ev)
	}
	tr, apiErr := env.eng.GetTranscript(callID)
	if apiErr != nil || tr.State != contract.TranscriptReady || tr.Language != "nl" || len(tr.Segments) != 2 ||
		tr.Segments[0].Speaker != contract.SpeakerRemote || tr.Segments[1].Speaker != contract.SpeakerOwner || tr.Validate() != nil {
		t.Fatalf("GetTranscript ready = %+v %v", tr, apiErr)
	}
	if got := env.historyTranscript(callID); got != contract.TranscriptReady {
		t.Fatalf("history transcript %q", got)
	}
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("the job is still there")
	}
	waitFor(t, "audio deleted", func() bool {
		d := env.rec.deletedNames()
		return slices.Contains(d, store.RecordingName(callID, "remote")) && slices.Contains(d, store.RecordingName(callID, "owner"))
	})
	// The file is 0600 in the 0700 transcripts directory.
	p := filepath.Join(env.dir, "state", "transcripts", string(callID)+".json")
	if info, err := os.Stat(p); err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("transcript file %v %v", info, err)
	}
	// Answers for a job that is gone.
	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("second result: %v", apiErr)
	}
	if apiErr := env.eng.TranscriptFailure(job.JobID, contract.WorkerFailInternal); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("failure after the result: %v", apiErr)
	}
	if _, _, apiErr := env.eng.OpenTranscriptAudio(job.JobID, "remote"); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("audio after the result: %v", apiErr)
	}

	// Privacy: no word of the call, no summary and no number in the logs.
	logs := env.logs.String()
	for _, secret := range []string{"Tandartspraktijk", "afspraak", "dinsdag", "+31612345678", "0612345678"} {
		if strings.Contains(logs, secret) {
			t.Fatalf("logs carry %q", secret)
		}
	}
}

// TestTranscriptsOffShortAndIncompleteCalls: with transcripts off nothing
// is recorded; a call keeps the value it took when it was created, so the
// setting changed during the call changes nothing (transcribe_test.go has
// the per-call rules); a short
// call or one whose track never started gets no transcript and its audio
// is deleted.
func TestTranscriptsOffShortAndIncompleteCalls(t *testing.T) {
	env := newTranscriptEnv(t, false)
	stream, unsub := env.eng.SSE().Subscribe(env.devID)
	defer unsub()

	off := env.connectInbound("trunk-off")
	env.setTranscripts(true) // during the call: doesn't start a recording
	time.Sleep(20 * time.Millisecond)
	if env.rec.snoopCount() != 0 {
		t.Fatal("a call that connected with transcripts off was recorded")
	}
	env.clock.Add(time.Minute)
	env.hangupTrunk("trunk-off")
	if got := env.historyTranscript(off); got != "" {
		t.Fatalf("transcript %q for an unrecorded call", got)
	}
	if _, apiErr := env.eng.GetTranscript(off); apiErr == nil || apiErr.Code != contract.ErrNotFound {
		t.Fatalf("GetTranscript of an unrecorded call: %v", apiErr)
	}

	// Turned off during a recorded call: the recording is finished.
	on := env.connectInbound("trunk-on")
	env.startSnoops(on)
	env.setTranscripts(false)
	env.clock.Add(10 * time.Second)
	env.hangupTrunk("trunk-on")
	if got := env.historyTranscript(on); got != contract.TranscriptPending {
		t.Fatalf("turning transcripts off dropped a recorded call: %q", got)
	}
	_ = nextTranscriptEvent(t, stream)

	// Short call.
	env.setTranscripts(true)
	short := env.recordedCall("trunk-short", 2*time.Second)
	if got := env.historyTranscript(short); got != "" {
		t.Fatalf("short call transcript %q", got)
	}
	noTranscriptEvent(t, stream)
	waitFor(t, "short call audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(short, "owner"))
	})

	// A track whose recording failed.
	env.rec.mu.Lock()
	env.rec.recordErr = errors.New("record refused")
	env.rec.mu.Unlock()
	broken := env.connectInbound("trunk-broken")
	env.startSnoops(broken)
	if _, hung := env.ari.hangupCause(store.SnoopChannelID(broken, "remote")); !hung {
		t.Fatal("a snoop whose recording failed was not hung up")
	}
	env.clock.Add(time.Minute)
	env.hangupTrunk("trunk-broken")
	if got := env.historyTranscript(broken); got != "" {
		t.Fatalf("incomplete recording transcript %q", got)
	}
	env.rec.mu.Lock()
	env.rec.recordErr = nil
	env.rec.mu.Unlock()

	// A snoop that belongs to no call is hung up, never a call.
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Args: []string{"snoop", string(off), "remote"},
		Channel: &ari.Channel{ID: store.SnoopChannelID(off, "remote")}})
	if _, hung := env.ari.hangupCause(store.SnoopChannelID(off, "remote")); !hung {
		t.Fatal("a stray snoop was not hung up")
	}
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Args: []string{"snoop"},
		Channel: &ari.Channel{ID: "link-snoop-bogus"}})
	if _, hung := env.ari.hangupCause("link-snoop-bogus"); !hung {
		t.Fatal("a malformed snoop was not hung up")
	}
	if active := env.eng.ActiveCallsFor(env.devID); len(active) != 0 {
		t.Fatalf("a snoop became a call: %+v", active)
	}
}

// TestTranscriptOutboundCallRecorded: an outbound call is recorded on its
// trunk leg too.
func TestTranscriptOutboundCallRecorded(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	placed, apiErr := env.eng.PlaceCall(ctx, env.devID, string(contract.NewCallID()), contract.PlaceCallRequest{To: "0612345678"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	callID := placed.Call.CallID
	env.simulateJoin("dev-out", env.devID, placed.Join.Extension)
	env.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Args: []string{"outbound", string(callID)},
		Channel: &ari.Channel{ID: "out-" + string(callID), Name: "PJSIP/" + env.eng.cfg.Mobile.Account() + "-0002"}})
	env.startSnoops(callID)
	env.rec.mu.Lock()
	on := slices.Clone(env.rec.snoopOn)
	env.rec.mu.Unlock()
	if on[0] != "out-"+string(callID) {
		t.Fatalf("snoop on %v", on)
	}
	env.clock.Add(20 * time.Second)
	if _, apiErr := env.eng.HangupCall(ctx, env.devID, callID); apiErr != nil {
		t.Fatal(apiErr)
	}
	if got := env.historyTranscript(callID); got != contract.TranscriptPending {
		t.Fatalf("outbound transcript %q", got)
	}
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.Direction != contract.DirectionOutbound || job.DurationS != 20 {
		t.Fatalf("job %+v", job)
	}
}

// TestTranscriptLeaseRetriesAndFailure: an expired lease makes the job
// claimable again without an attempt; failures wait 10 and 20 minutes;
// the third fails the transcript and deletes the audio.
func TestTranscriptLeaseRetriesAndFailure(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	stream, unsub := env.eng.SSE().Subscribe(env.devID)
	defer unsub()
	callID := env.recordedCall("trunk-retry", 30*time.Second)
	_ = nextTranscriptEvent(t, stream)
	env.clock.Add(10 * time.Second)

	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil {
		t.Fatal("no job")
	}
	env.clock.Add(29 * time.Minute)
	if env.eng.ClaimTranscriptJob(ctx, 0) != nil {
		t.Fatal("claimed inside the lease")
	}
	env.clock.Add(time.Minute)
	again := env.eng.ClaimTranscriptJob(ctx, 0)
	if again == nil || again.JobID != job.JobID {
		t.Fatalf("after the lease: %+v", again)
	}

	for attempt := 1; attempt <= 2; attempt++ {
		if apiErr := env.eng.TranscriptFailure(job.JobID, contract.WorkerFailTranscribeFailed); apiErr != nil {
			t.Fatal(apiErr)
		}
		wait := time.Duration(attempt) * 10 * time.Minute
		env.clock.Add(wait - time.Second)
		if env.eng.ClaimTranscriptJob(ctx, 0) != nil {
			t.Fatalf("attempt %d: claimed inside the backoff", attempt)
		}
		env.clock.Add(time.Second)
		if j := env.eng.ClaimTranscriptJob(ctx, 0); j == nil || j.JobID != job.JobID {
			t.Fatalf("attempt %d: not claimable after the backoff: %+v", attempt, j)
		}
	}
	noTranscriptEvent(t, stream)
	if apiErr := env.eng.TranscriptFailure(job.JobID, contract.WorkerFailGPUUnavailable); apiErr != nil {
		t.Fatal(apiErr)
	}
	if ev := nextTranscriptEvent(t, stream); ev.State != contract.TranscriptFailed || ev.CallID != callID {
		t.Fatalf("event %+v", ev)
	}
	if got := env.historyTranscript(callID); got != contract.TranscriptFailed {
		t.Fatalf("history %q", got)
	}
	if tr, apiErr := env.eng.GetTranscript(callID); apiErr != nil || tr.State != contract.TranscriptFailed || tr.Validate() != nil {
		t.Fatalf("GetTranscript failed = %+v %v", tr, apiErr)
	}
	waitFor(t, "audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(callID, "remote"))
	})
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("the job is still there")
	}
	if !strings.Contains(env.logs.String(), `"reason":"gpu_unavailable"`) {
		t.Fatal("the fixed reason word is not logged")
	}
}

// TestTranscriptClaimWaitsForAJob: a claim waits until a job is queued,
// and returns nil when none comes within the wait.
func TestTranscriptClaimWaitsForAJob(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	start := time.Now()
	if job := env.eng.ClaimTranscriptJob(ctx, 100*time.Millisecond); job != nil {
		t.Fatalf("job from an empty queue: %+v", job)
	}
	if time.Since(start) < 90*time.Millisecond {
		t.Fatal("the claim didn't wait")
	}
	// A cancelled request stops waiting.
	cctx, cancel := context.WithCancel(ctx)
	cancel()
	if job := env.eng.ClaimTranscriptJob(cctx, time.Minute); job != nil {
		t.Fatal("job after cancel")
	}

	got := make(chan *contract.WorkerJob, 1)
	go func() { got <- env.eng.ClaimTranscriptJob(ctx, 5*time.Second) }()
	time.Sleep(30 * time.Millisecond)
	callID := env.recordedCall("trunk-wait", 10*time.Second)
	env.clock.Add(10 * time.Second) // past the settle time: the waiting claim wakes at the next check
	select {
	case job := <-got:
		if job == nil || job.CallID != callID {
			t.Fatalf("job %+v", job)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the waiting claim got nothing")
	}
}

// TestTranscriptMissingTrackAndRetention: a job whose track file is gone
// fails at claim; one that no worker took within 7 days fails at the
// sweep; recordings that belong to no job are deleted when ARI connects.
func TestTranscriptMissingTrackAndRetention(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()

	missing := env.recordedCall("trunk-missing", 10*time.Second)
	if err := os.Remove(filepath.Join(env.rec.dir, store.RecordingName(missing, "owner")+".wav16")); err != nil {
		t.Fatal(err)
	}
	env.clock.Add(10 * time.Second)
	if job := env.eng.ClaimTranscriptJob(ctx, 0); job != nil {
		t.Fatalf("claimed a job without its track: %+v", job)
	}
	if got := env.historyTranscript(missing); got != contract.TranscriptFailed {
		t.Fatalf("missing track: %q", got)
	}

	old := env.recordedCall("trunk-old", 10*time.Second)
	env.clock.Add(7*24*time.Hour - 20*time.Second)
	env.eng.SweepTranscripts(ctx)
	if got := env.historyTranscript(old); got != contract.TranscriptPending {
		t.Fatalf("expired early: %q", got)
	}
	env.clock.Add(time.Minute)
	env.eng.SweepTranscripts(ctx)
	if got := env.historyTranscript(old); got != contract.TranscriptFailed {
		t.Fatalf("not expired after 7 days: %q", got)
	}
	waitFor(t, "expired audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(old, "remote"))
	})

	// Orphans: Link's names without a job go; other recordings stay.
	orphan := store.RecordingName(contract.NewCallID(), "remote")
	env.rec.addStored(orphan)
	env.rec.addStored("voicemail-greeting")
	kept := env.recordedCall("trunk-kept", 10*time.Second)
	env.eng.OnARIConnect(ctx)
	waitFor(t, "orphan recording deleted", func() bool { return !env.rec.isStored(orphan) })
	if !env.rec.isStored("voicemail-greeting") {
		t.Fatal("a recording Link didn't make was deleted")
	}
	if !env.rec.isStored(store.RecordingName(kept, "owner")) {
		t.Fatal("a job's recording was deleted")
	}
}

// TestTranscriptDeleteAndPruneCascade: deleting a history entry deletes
// its transcript file, its job and its audio, with no transcript event;
// the history's retention prunes them together.
func TestTranscriptDeleteAndPruneCascade(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()

	ready := env.recordedCall("trunk-ready", 10*time.Second)
	pending := env.recordedCall("trunk-pending", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.CallID != ready {
		t.Fatalf("job %+v", job)
	}
	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatal(apiErr)
	}
	file := filepath.Join(env.dir, "state", "transcripts", string(ready)+".json")
	if _, err := os.Stat(file); err != nil {
		t.Fatal(err)
	}
	stream, unsub := env.eng.SSE().Subscribe(env.devID)
	defer unsub()
	if apiErr := env.eng.DeleteHistory(env.devID, contract.HistoryDeleteRequest{CallIDs: []contract.CallID{ready, pending}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if _, err := os.Stat(file); !os.IsNotExist(err) {
		t.Fatalf("transcript file kept: %v", err)
	}
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("the pending call's job was kept")
	}
	waitFor(t, "pending audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(pending, "owner"))
	})
	noTranscriptEvent(t, stream)
	for _, id := range []contract.CallID{ready, pending} {
		if _, apiErr := env.eng.GetTranscript(id); apiErr == nil || apiErr.Code != contract.ErrNotFound {
			t.Fatalf("GetTranscript after delete: %v", apiErr)
		}
	}

	// Pruned by the history's retention.
	pruned := env.recordedCall("trunk-pruned", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job = env.eng.ClaimTranscriptJob(ctx, 0)
	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatal(apiErr)
	}
	waiting := env.recordedCall("trunk-waiting", 10*time.Second)
	file = filepath.Join(env.dir, "state", "transcripts", string(pruned)+".json")
	env.clock.Add(contract.HistoryRetention + time.Hour)
	env.recordedCall("trunk-new", 10*time.Second) // ending a call applies the retention
	if _, err := os.Stat(file); !os.IsNotExist(err) {
		t.Fatalf("pruned transcript kept: %v", err)
	}
	if env.eng.TranscriptJobCount() != 1 {
		t.Fatalf("jobs after the prune: %d", env.eng.TranscriptJobCount())
	}
	waitFor(t, "pruned job's audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(waiting, "remote"))
	})
}

// TestTranscriptsSurviveARestart: the queue, a lease and a ready
// transcript survive a restart; a pending entry without its job (a crash
// between two writes) becomes failed.
func TestTranscriptsSurviveARestart(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	done := env.recordedCall("trunk-done", 10*time.Second)
	queued := env.recordedCall("trunk-queued", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.CallID != done {
		t.Fatalf("job %+v", job)
	}
	if apiErr := env.eng.TranscriptResult(job.JobID, testResult()); apiErr != nil {
		t.Fatal(apiErr)
	}
	leased := env.eng.ClaimTranscriptJob(ctx, 0)
	if leased == nil || leased.CallID != queued {
		t.Fatalf("leased %+v", leased)
	}

	env.restart()
	if tr, apiErr := env.eng.GetTranscript(done); apiErr != nil || tr.State != contract.TranscriptReady || len(tr.Segments) != 2 {
		t.Fatalf("ready transcript after restart: %+v %v", tr, apiErr)
	}
	if env.eng.ClaimTranscriptJob(ctx, 0) != nil {
		t.Fatal("the lease was lost in the restart")
	}
	env.clock.Add(31 * time.Minute)
	if j := env.eng.ClaimTranscriptJob(ctx, 0); j == nil || j.JobID != leased.JobID {
		t.Fatalf("queue lost in the restart: %+v", j)
	}

	// A crash that saved the pending entry but not its job.
	env.eng.Close()
	fs, st, err := store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	st.TranscriptJobs = map[contract.JobID]*store.TranscriptJob{}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	env.eng = startTranscriptEngine(t, env.dir, env.clock, env.rec, newFakeARI(), env.logs)
	if got := env.historyTranscript(queued); got != contract.TranscriptFailed {
		t.Fatalf("pending without a job after restart: %q", got)
	}
}

// TestTranscriptCallConnectedAtRestart: a call that is still being
// recorded when the service restarts ends with service_restart and is
// queued like any other.
func TestTranscriptCallConnectedAtRestart(t *testing.T) {
	env := newTranscriptEnv(t, true)
	callID := env.connectInbound("trunk-restart")
	env.startSnoops(callID)
	env.clock.Add(time.Minute)
	env.eng.Flush()
	env.restart()
	if got := env.historyTranscript(callID); got != contract.TranscriptPending {
		t.Fatalf("restarted call transcript %q", got)
	}
	for _, tr := range contract.AllWorkerTracks {
		if _, hung := env.ari.hangupCause(store.SnoopChannelID(callID, tr)); !hung {
			t.Fatalf("snoop %s not hung up after the restart", tr)
		}
	}
}

// TestWorkerToken: a new token works, replaces the old one at once, and
// only its hash is saved; anything else is unauthorized and counts
// against the source.
func TestWorkerToken(t *testing.T) {
	env := newTranscriptEnv(t, false)
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", contract.NewWorkerToken()); apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
		t.Fatalf("auth with no token made: %v", apiErr)
	}
	first, apiErr := env.eng.NewWorkerToken()
	if apiErr != nil || !contract.ValidWorkerTokenFormat(first) {
		t.Fatalf("NewWorkerToken = %q %v", first, apiErr)
	}
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", first); apiErr != nil {
		t.Fatalf("auth: %v", apiErr)
	}
	second, _ := env.eng.NewWorkerToken()
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", first); apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
		t.Fatalf("the old token still works: %v", apiErr)
	}
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", second); apiErr != nil {
		t.Fatalf("auth: %v", apiErr)
	}
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", ""); apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
		t.Fatalf("empty token: %v", apiErr)
	}
	// A device token is no worker token.
	dev := env.enrollDevice("Other", contract.PlatformIOS)
	if apiErr := env.eng.AuthenticateWorker("10.42.0.67", dev.Credentials.APIToken); apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
		t.Fatalf("device token: %v", apiErr)
	}
	env.eng.Flush()
	raw, err := os.ReadFile(filepath.Join(env.dir, "state", "state.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), second) || !strings.Contains(string(raw), contract.HashSecret(second)) {
		t.Fatal("the state file holds the token, or not its hash")
	}
	if strings.Contains(env.logs.String(), second) || strings.Contains(env.logs.String(), first) {
		t.Fatal("a worker token was logged")
	}
	// Too many failures from one source are rate limited.
	var last *APIError
	for range contract.AuthFailuresPerSource[0].Count + 1 {
		last = env.eng.AuthenticateWorker("10.42.0.99", "lnkw_wrong")
	}
	if last == nil || last.Code != contract.ErrRateLimited || last.RetryAfter < 1 {
		t.Fatalf("no rate limit: %v", last)
	}
	// As on the device API, the valid token still works from that source.
	if apiErr := env.eng.AuthenticateWorker("10.42.0.99", second); apiErr != nil {
		t.Fatalf("the valid token was refused: %v", apiErr)
	}
}

// TestTranscriptsSettingNotice: turning transcripts on or off is saved and
// tells the other phones.
func TestTranscriptsSettingNotice(t *testing.T) {
	env := newTranscriptEnv(t, false)
	if env.eng.Settings().Transcripts.Enabled {
		t.Fatal("transcripts on by default")
	}
	env.setTranscripts(true)
	if !env.eng.Settings().Transcripts.Enabled {
		t.Fatal("not on")
	}
	env.restart()
	if !env.eng.Settings().Transcripts.Enabled {
		t.Fatal("lost in a restart")
	}
	if !strings.Contains(env.logs.String(), `"server_change":"transcripts_on"`) {
		t.Fatal("no notice logged")
	}
}

// TestTranscriptClaimRacesFailure: a /fail that comes in while a claim
// is still logging its job never races the claim (run with -race).
func TestTranscriptClaimRacesFailure(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	env.recordedCall("trunk-race", 30*time.Second)
	env.clock.Add(10 * time.Second)
	var jobID contract.JobID
	env.eng.mu.RLock()
	for id := range env.eng.state.TranscriptJobs {
		jobID = id
	}
	env.eng.mu.RUnlock()

	failed := make(chan *APIError, 1)
	go func() {
		// Fail the job as soon as it is leased: the claim may still be on
		// its way out.
		for {
			env.eng.mu.RLock()
			j := env.eng.state.TranscriptJobs[jobID]
			leased := j != nil && j.LeaseExpiresAt != nil
			env.eng.mu.RUnlock()
			if leased {
				failed <- env.eng.TranscriptFailure(jobID, contract.WorkerFailTranscribeFailed)
				return
			}
			runtime.Gosched()
		}
	}()
	if job := env.eng.ClaimTranscriptJob(ctx, 0); job == nil || job.JobID != jobID {
		t.Fatalf("job %+v", job)
	}
	if apiErr := <-failed; apiErr != nil {
		t.Fatal(apiErr)
	}
}

// TestTranscriptSnoopStartWithoutRecordingMap: a call record whose
// recording map came back empty from the state file (saved before any
// track recorded, then a restart) still records its snoops.
func TestTranscriptSnoopStartWithoutRecordingMap(t *testing.T) {
	env := newTranscriptEnv(t, true)
	callID := env.connectInbound("trunk-nilmap")
	env.eng.mu.Lock()
	env.eng.state.Calls[callID].Recording.Recording = nil
	env.eng.mu.Unlock()
	env.startSnoops(callID)
	env.eng.mu.RLock()
	complete := env.eng.state.Calls[callID].Recording.Complete()
	env.eng.mu.RUnlock()
	if !complete {
		t.Fatal("tracks not marked as recording")
	}
}

// TestTranscriptClaimsAreBounded: a job whose lease runs out every time
// (it crashes the worker, or its result is never taken) is handed out
// contract.WorkerMaxClaims times, then ends as failed instead of running
// every 30 minutes for 7 days. The count survives a restart.
func TestTranscriptClaimsAreBounded(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	callID := env.recordedCall("trunk-claims", 30*time.Second)
	env.clock.Add(10 * time.Second)
	for claim := 1; claim <= contract.WorkerMaxClaims; claim++ {
		job := env.eng.ClaimTranscriptJob(ctx, 0)
		if job == nil || job.CallID != callID {
			t.Fatalf("claim %d: %+v", claim, job)
		}
		env.eng.Flush()
		if claim == 2 {
			env.restart()
		}
		env.clock.Add(contract.WorkerLeaseDuration)
	}
	if job := env.eng.ClaimTranscriptJob(ctx, 0); job != nil {
		t.Fatalf("handed out a 7th time: %+v", job)
	}
	if env.eng.TranscriptJobCount() != 0 {
		t.Fatal("the job is still there")
	}
	if got := env.historyTranscript(callID); got != contract.TranscriptFailed {
		t.Fatalf("history %q", got)
	}
	waitFor(t, "audio deleted", func() bool {
		return slices.Contains(env.rec.deletedNames(), store.RecordingName(callID, contract.WorkerTrackRemote))
	})
}

// TestHistorySummary: a ready transcript gives its history entry the first
// sentence of its summary, kept across a restart; entries made before
// summaries get theirs once at the next start; a failed transcript has
// none.
func TestHistorySummary(t *testing.T) {
	env := newTranscriptEnv(t, true)
	ctx := context.Background()
	entry := func(id contract.CallID) contract.HistoryEntry {
		t.Helper()
		for _, e := range env.eng.ListHistory(env.devID, contract.HistoryQuery{Limit: 100}).Entries {
			if e.CallID == id {
				if fe := e.Validate(); fe != nil {
					t.Fatalf("entry invalid: %v", fe)
				}
				return e
			}
		}
		t.Fatalf("no history entry for %s", id)
		return contract.HistoryEntry{}
	}

	done := env.recordedCall("trunk-done", 10*time.Second)
	failed := env.recordedCall("trunk-failed", 10*time.Second)
	env.clock.Add(10 * time.Second)
	job := env.eng.ClaimTranscriptJob(ctx, 0)
	if job == nil || job.CallID != done {
		t.Fatalf("job %+v", job)
	}
	if e := entry(done); e.Summary != "" {
		t.Fatalf("summary while pending: %q", e.Summary)
	}
	res := testResult()
	res.Summary = "Kort: verzetten\n\nDe tandarts verzet de afspraak naar dinsdag. Bel terug voor vrijdag."
	if apiErr := env.eng.TranscriptResult(job.JobID, res); apiErr != nil {
		t.Fatal(apiErr)
	}
	const want = "De tandarts verzet de afspraak naar dinsdag."
	if e := entry(done); e.Transcript != contract.TranscriptReady || e.Summary != want {
		t.Fatalf("ready entry: %q %q", e.Transcript, e.Summary)
	}
	for j := env.eng.ClaimTranscriptJob(ctx, 0); j != nil; j = env.eng.ClaimTranscriptJob(ctx, 0) {
		for range contract.WorkerMaxAttempts {
			_ = env.eng.TranscriptFailure(j.JobID, contract.WorkerFailInternal)
		}
		env.clock.Add(time.Hour)
	}
	if e := entry(failed); e.Transcript != contract.TranscriptFailed || e.Summary != "" {
		t.Fatalf("failed entry: %q %q", e.Transcript, e.Summary)
	}

	env.restart()
	if e := entry(done); e.Summary != want {
		t.Fatalf("summary after restart: %q", e.Summary)
	}

	// An entry from before summaries: filled in once, at the next start.
	env.eng.Close()
	fs, st, err := store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	st.HistoryRecordFor(done).Summary = ""
	st.SummariesFilled = false
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	env.eng = startTranscriptEngine(t, env.dir, env.clock, env.rec, newFakeARI(), env.logs)
	if e := entry(done); e.Summary != want {
		t.Fatalf("summary not filled in: %q", e.Summary)
	}
	if !strings.Contains(env.logs.String(), "summaries filled in") || strings.Contains(env.logs.String(), "tandarts") {
		t.Errorf("fill log: %s", env.logs.String())
	}

	// Once only: a summary dropped afterwards stays empty.
	env.eng.Close()
	fs, st, err = store.Open(filepath.Join(env.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if !st.SummariesFilled {
		t.Fatal("the fill was not saved")
	}
	st.HistoryRecordFor(done).Summary = ""
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	env.eng = startTranscriptEngine(t, env.dir, env.clock, env.rec, newFakeARI(), env.logs)
	if e := entry(done); e.Summary != "" {
		t.Fatalf("filled in twice: %q", e.Summary)
	}
}
