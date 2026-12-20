package main

import (
	"bytes"
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/httpapi"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

// The end-to-end test: this worker's real client and pipeline (with the
// fake whisper-cli and llama-cli of writeFakeTools) against link-callsvc's
// real engine and device API over TLS pinned to its SPKI, with a fake
// Asterisk that records into a temp folder.

// e2eARI is just enough of Asterisk to connect an inbound call.
type e2eARI struct{}

func (e2eARI) RingChannel(context.Context, string) error        { return nil }
func (e2eARI) AnswerChannel(context.Context, string) error      { return nil }
func (e2eARI) HangupChannel(context.Context, string, int) error { return nil }
func (e2eARI) OriginateChannel(context.Context, ari.OriginateParams) (*ari.Channel, error) {
	return nil, ari.ErrNotFound
}
func (e2eARI) GetChannelVariables(context.Context, string, ...string) (map[string]string, error) {
	return nil, ari.ErrNotFound
}
func (e2eARI) ListChannels(context.Context) ([]ari.Channel, error) { return nil, nil }
func (e2eARI) CreateBridge(context.Context, string) (*ari.Bridge, error) {
	return &ari.Bridge{ID: "br-1"}, nil
}
func (e2eARI) GetBridge(context.Context, string) (*ari.Bridge, error)       { return nil, ari.ErrNotFound }
func (e2eARI) AddChannelsToBridge(context.Context, string, ...string) error { return nil }
func (e2eARI) DestroyBridge(context.Context, string) error                  { return nil }
func (e2eARI) ListBridges(context.Context) ([]ari.Bridge, error)            { return nil, nil }
func (e2eARI) GetApplication(context.Context, string) (*ari.Application, error) {
	return nil, ari.ErrNotFound
}
func (e2eARI) ReloadModule(context.Context, string) error { return nil }

// e2eRecorder writes each recording as a WAV file, as Asterisk would.
type e2eRecorder struct {
	mu      sync.Mutex
	dir     string
	snoops  []ari.SnoopParams
	deleted []string
}

func (r *e2eRecorder) SnoopChannel(_ context.Context, _ string, p ari.SnoopParams) (*ari.Channel, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.snoops = append(r.snoops, p)
	return &ari.Channel{ID: p.SnoopID}, nil
}

func (r *e2eRecorder) RecordChannel(_ context.Context, _ string, p ari.RecordParams) error {
	return os.WriteFile(filepath.Join(r.dir, p.Name+"."+p.Format), minimalWAV(16000), 0o640)
}

func (r *e2eRecorder) ListStoredRecordings(context.Context) ([]ari.StoredRecording, error) {
	return nil, nil
}

func (r *e2eRecorder) DeleteStoredRecording(_ context.Context, name string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.deleted = append(r.deleted, name)
	return os.Remove(filepath.Join(r.dir, name+".wav16"))
}

// e2eLogs is a log buffer safe to read while the worker writes.
type e2eLogs struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (l *e2eLogs) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.Write(p)
}

func (l *e2eLogs) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.String()
}

type e2eLink struct {
	eng   *engine.Engine
	rec   *e2eRecorder
	url   string
	pin   string
	token string
	dev   contract.DeviceID
}

type e2eMobile struct{}

func (e2eMobile) TrunkRegistered(context.Context) (bool, error) { return true, nil }
func (e2eMobile) VoiceHealthy() bool                            { return true }
func (e2eMobile) Account() string                               { return "pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }
func (e2eMobile) Admit() (gateway.Line, bool) {
	return gateway.Line{Account: "pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", Peer: "10.42.0.26:32000", Local: "10.42.0.66:5061", Contact: "c1"}, true
}
func (e2eMobile) Alive(gateway.Line) bool { return true }

func startE2ELink(t *testing.T) *e2eLink {
	t.Helper()
	dir := t.TempDir()
	recDir := filepath.Join(dir, "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	rec := &e2eRecorder{dir: recDir}
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	eng := engine.New(engine.Config{
		Mobile:                e2eMobile{},
		Version:               "test",
		APIBaseURL:            "https://10.42.0.66:8443",
		SPKIPin:               strings.Repeat("D", 43),
		RingTimeout:           time.Minute,
		JoinTimeout:           time.Minute,
		Logger:                slog.New(slog.NewJSONHandler(&bytes.Buffer{}, nil)),
		Recorder:              rec,
		RecordingDir:          recDir,
		TranscriptMinDuration: time.Millisecond,
		RecordingSettle:       time.Millisecond,
	}, fs, st, e2eARI{}, []contract.PushSender{e2ePush{contract.PushFCM}, e2ePush{contract.PushAPNsVoIP}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	t.Cleanup(eng.Close)
	eng.OnARIConnect(context.Background())

	devH, err := httpapi.NewDeviceHandler(eng, httpapi.WithPhonesNotHome([]netip.Addr{netip.MustParseAddr("10.42.1.23")}))
	if err != nil {
		t.Fatal(err)
	}
	// the AI guest's address on the home LAN, as the TLS listener would see it.
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		r.RemoteAddr = "10.42.0.67:40000"
		devH.ServeHTTP(w, r)
	}))
	t.Cleanup(srv.Close)

	token, apiErr := eng.NewWorkerToken()
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Pixel"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	enrolled, apiErr := eng.Enroll(context.Background(), "10.42.0.55", contract.EnrollRequest{Code: code.Code, Platform: contract.PlatformAndroid,
		DeviceName: "Pixel", AppVersion: "0.1.0", Push: &contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-pixel"}})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	on := true
	v := int64(0)
	if _, apiErr := eng.PatchSettings(enrolled.Device.DeviceID, contract.PatchSettingsRequest{Version: &v,
		Transcripts: &contract.TranscriptsPatch{Enabled: &on}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	return &e2eLink{eng: eng, rec: rec, url: srv.URL, pin: tlsutil.SPKIPin(srv.Certificate()), token: token, dev: enrolled.Device.DeviceID}
}

type e2ePush struct{ p contract.PushProvider }

func (n e2ePush) Provider() contract.PushProvider { return n.p }
func (n e2ePush) Send(context.Context, contract.PushTarget, contract.PushMessage) error {
	return nil
}

// recordedCall connects an inbound call, records both tracks and ends it.
func (l *e2eLink) recordedCall(t *testing.T, trunk string) contract.CallID {
	t.Helper()
	ctx := context.Background()
	l.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Application: contract.StasisApp, Args: []string{"pixel"},
		Channel: &ari.Channel{ID: trunk, Name: "PJSIP/pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-0001",
			Dialplan: ari.DialplanCEP{Context: "from-link-gateway", Exten: voice.IncomingTarget},
			ChannelVars: map[string]string{
				"LINK_PEER":         "10.42.0.26:32000",
				"LINK_LOCAL":        "10.42.0.66:5061",
				"LINK_CALLER":       "+31612345678",
				"LINK_CALLER_COUNT": "1",
			}}})
	active := l.eng.ActiveCallsFor(l.dev)
	if len(active) != 1 {
		t.Fatalf("active %+v", active)
	}
	callID := active[0].CallID
	ans, apiErr := l.eng.AnswerCall(ctx, l.dev, callID)
	if apiErr != nil || ans.Join == nil {
		t.Fatalf("answer %+v %v", ans, apiErr)
	}
	l.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Application: contract.StasisApp, Args: []string{"join"},
		Channel: &ari.Channel{ID: "dev-" + trunk, Name: "PJSIP/" + contract.SIPUsername(l.dev) + "-0002",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension}}})
	deadline := time.Now().Add(3 * time.Second)
	for {
		l.rec.mu.Lock()
		var mine []ari.SnoopParams
		for _, p := range l.rec.snoops {
			if strings.Contains(p.AppArgs, string(callID)) {
				mine = append(mine, p)
			}
		}
		l.rec.mu.Unlock()
		if len(mine) == 2 {
			for _, p := range mine {
				l.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Application: contract.StasisApp,
					Args: strings.Split(p.AppArgs, ","), Channel: &ari.Channel{ID: p.SnoopID}})
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("no snoops")
		}
		time.Sleep(5 * time.Millisecond)
	}
	time.Sleep(10 * time.Millisecond)
	l.eng.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunk}, Cause: 16})
	return callID
}

func (l *e2eLink) worker(t *testing.T, logs *e2eLogs) *worker {
	t.Helper()
	toolsDir := t.TempDir()
	workDir := filepath.Join(t.TempDir(), "work")
	if err := os.MkdirAll(workDir, 0o700); err != nil {
		t.Fatal(err)
	}
	whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)
	return &worker{
		client:      newAPIClient(l.url, []string{l.pin}, l.token, 5*time.Second, 5*time.Second),
		transcriber: &whisperRunner{BinPath: whisperBin, ModelPath: whisperModel, VADModel: vadModel, Language: "nl", Threads: 2, Timeout: 10 * time.Second},
		summarizer:  &llamaSummarizer{BinPath: llamaBin, PrimaryModelPath: llm31B, FallbackModelPath: llm26B, Threads: 2, CtxSize: 4096, Timeout: 10 * time.Second},
		workDir:     workDir,
		language:    "nl",
		claimWaitS:  1,
		backoff:     []time.Duration{10 * time.Millisecond},
		log:         newLogger(logs),
	}
}

// runUntil runs the worker until done reports true (or a timeout).
func runUntil(t *testing.T, w *worker, logs *e2eLogs, done func() bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	finished := make(chan error, 1)
	go func() { finished <- w.Run(ctx) }()
	for !done() {
		if ctx.Err() != nil {
			t.Fatalf("the worker did not finish the job in time; worker log:\n%s", logs.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
	cancel()
	if err := <-finished; err != nil {
		t.Fatalf("worker Run: %v", err)
	}
}

func TestWorkerAgainstLinkEndToEnd(t *testing.T) {
	link := startE2ELink(t)
	callID := link.recordedCall(t, "trunk-e2e")
	logs := &e2eLogs{}
	w := link.worker(t, logs)

	// Transcript first: the text, then the summary as its own job.
	runUntil(t, w, logs, func() bool {
		tr, apiErr := link.eng.GetTranscript(callID)
		return apiErr == nil && tr.State == contract.TranscriptReady && !tr.SummaryPending
	})

	tr, apiErr := link.eng.GetTranscript(callID)
	if apiErr != nil || tr.Validate() != nil || tr.Language != "nl" || len(tr.Segments) != 3 {
		t.Fatalf("transcript %+v %v", tr, apiErr)
	}
	speakers := []contract.TranscriptSpeaker{contract.SpeakerOwner, contract.SpeakerRemote, contract.SpeakerOwner}
	for i, seg := range tr.Segments {
		if seg.Speaker != speakers[i] {
			t.Fatalf("segment %d speaker %s, want %s (%+v)", i, seg.Speaker, speakers[i], tr.Segments)
		}
	}
	if !strings.Contains(tr.Summary, "offerte") {
		t.Fatalf("summary %q", tr.Summary)
	}
	if link.eng.TranscriptJobCount() != 0 {
		t.Fatal("the job is still queued")
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		link.rec.mu.Lock()
		n := len(link.rec.deleted)
		link.rec.mu.Unlock()
		if n == 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("audio not deleted: %d", n)
		}
		time.Sleep(10 * time.Millisecond)
	}
	if entries, _ := os.ReadDir(link.rec.dir); len(entries) != 0 {
		t.Fatalf("recordings left: %v", entries)
	}
	assertNoJobDirsRemain(t, w.workDir)
	for _, secret := range []string{"offerte", "Goedemiddag", "+31612345678", link.token} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("worker logs carry %q", secret)
		}
	}
}

// TestWorkerFailureAgainstLinkEndToEnd: a whisper failure is posted as a
// fixed word and counts one attempt; the job waits for its retry.
func TestWorkerFailureAgainstLinkEndToEnd(t *testing.T) {
	t.Setenv("FAKE_WHISPER_MODE", "fail")
	link := startE2ELink(t)
	callID := link.recordedCall(t, "trunk-e2e-fail")
	logs := &e2eLogs{}
	w := link.worker(t, logs)
	runUntil(t, w, logs, func() bool {
		return strings.Contains(logs.String(), "transcribe_failed")
	})
	// The failure reaches Link before the worker logs it; give the
	// request a moment either way.
	deadline := time.Now().Add(3 * time.Second)
	for link.eng.ClaimTranscriptJob(context.Background(), 0) != nil || link.eng.TranscriptJobCount() != 1 {
		if time.Now().After(deadline) {
			t.Fatal("the failed job is claimable at once, or gone")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if tr, apiErr := link.eng.GetTranscript(callID); apiErr != nil || tr.State != contract.TranscriptPending {
		t.Fatalf("after one failure: %+v %v", tr, apiErr)
	}
	if strings.Contains(logs.String(), "GEHEIME_TRANSCRIPT_TEKST") || strings.Contains(logs.String(), "+31612345678") {
		t.Fatal("worker logs carry the tool's output")
	}
}

func TestWorkerRegeneratesFromTextAlone(t *testing.T) {
	link := startE2ELink(t)
	id := link.recordedCall(t, "trunk-e2e-edit")
	logs := &e2eLogs{}
	w := link.worker(t, logs)
	runUntil(t, w, logs, func() bool {
		tr, err := link.eng.GetTranscript(id)
		return err == nil && tr.State == contract.TranscriptReady
	})
	tr, _ := link.eng.GetTranscript(id)
	zero := 0
	p := contract.TranscriptPatchRequest{Index: &zero, Expected: tr.Segments[0].Text, Text: "Met Alex van De Linden.", Remember: "De Linden"}
	if _, err := link.eng.PatchTranscript(id, p); err != nil {
		t.Fatal(err)
	}
	// Whisper must never run again, even if the previous audio still existed.
	w.transcriber = nil
	runUntil(t, w, logs, func() bool {
		tr, err := link.eng.GetTranscript(id)
		return err == nil && !tr.SummaryPending
	})
	tr, _ = link.eng.GetTranscript(id)
	if tr.Segments[0].Text != p.Text || tr.Summary == "" || strings.Contains(logs.String(), "Linden") {
		t.Fatal("refresh lost an edit, returned no summary or leaked a name")
	}
	assertNoJobDirsRemain(t, w.workDir)
}

func TestWorkerUsesSharedVocabularyOnlyForCurrentClaim(t *testing.T) {
	link := startE2ELink(t)
	zero := int64(0)
	if _, err := link.eng.PutVocabulary(contract.PutVocabularyRequest{Version: &zero, Terms: []string{"Jansen"}}); err != nil {
		t.Fatal(err)
	}
	id := link.recordedCall(t, "trunk-e2e-hints")
	logs := &e2eLogs{}
	w := link.worker(t, logs)
	bin, _, _, tools := setupFakeDutchWhisper(t, true)
	runner := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", Language: "nl", Timeout: 5 * time.Minute}
	w.transcriber = runner
	// runUntil uses a 15-second deadline. A second listen deliberately
	// needs at least 90 seconds of budget before it will try.
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	job, err := w.client.Claim(ctx, 1)
	if err != nil || job == nil || job.CallID != id || len(job.Vocabulary) != 1 {
		t.Fatal("missing vocabulary in claim", err)
	}
	w.handleJob(ctx, *job)
	tr, apiErr := link.eng.GetTranscript(id)
	if apiErr != nil || tr.State != contract.TranscriptReady {
		t.Fatal("job incomplete", apiErr)
	}
	if readFile(t, filepath.Join(tools, "prompt.seen")) != "Jansen." {
		t.Fatal("the spelling did not reach the second pass")
	}
	if len(runner.vocab) != 0 || strings.Contains(logs.String(), "Jansen") {
		t.Fatal("worker retained a hint outside the job")
	}
	assertNoJobDirsRemain(t, w.workDir)
}

// TestWorkerPostsTranscriptBeforeSummary: with the summary model broken,
// the transcript still reaches Link, the audio is deleted, and only the
// summary job is retried.
func TestWorkerPostsTranscriptBeforeSummary(t *testing.T) {
	t.Setenv("FAKE_LLAMA_MODE", "fail_all")
	link := startE2ELink(t)
	callID := link.recordedCall(t, "trunk-e2e-first")
	logs := &e2eLogs{}
	w := link.worker(t, logs)
	runUntil(t, w, logs, func() bool {
		return strings.Contains(logs.String(), "summarize_failed")
	})
	tr, apiErr := link.eng.GetTranscript(callID)
	if apiErr != nil || tr.State != contract.TranscriptReady || len(tr.Segments) != 3 || tr.Summary != "" || !tr.SummaryPending {
		t.Fatalf("transcript %+v %v", tr, apiErr)
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		link.rec.mu.Lock()
		n := len(link.rec.deleted)
		link.rec.mu.Unlock()
		if n == 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("audio not deleted: %d", n)
		}
		time.Sleep(10 * time.Millisecond)
	}
	if link.eng.TranscriptJobCount() != 1 {
		t.Fatal("the summary job is not waiting for its retry")
	}
	assertNoJobDirsRemain(t, w.workDir)
}

func TestWorkerBusyHeartbeatEndToEndAgainstLink(t *testing.T) {
	link := startE2ELink(t)
	callID := link.recordedCall(t, "trunk-e2e-hb")
	logs := &e2eLogs{}
	w := link.worker(t, logs)
	w.transcriber = slowStubTranscriber{delay: 60 * time.Millisecond}
	w.heartbeatInterval = 15 * time.Millisecond

	runUntil(t, w, logs, func() bool {
		tr, apiErr := link.eng.GetTranscript(callID)
		return apiErr == nil && tr.State == contract.TranscriptReady && !tr.SummaryPending
	})
	if st := link.eng.AIStatus(); len(st.Issues) != 0 {
		t.Fatalf("unexpected AI issues after e2e heartbeat run: %+v", st)
	}
	if strings.Contains(logs.String(), "worker heartbeat failed") ||
		strings.Contains(logs.String(), "does not support worker heartbeat") {
		t.Fatalf("heartbeat failed against Link:\n%s", logs.String())
	}
}
