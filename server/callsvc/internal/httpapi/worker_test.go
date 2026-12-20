package httpapi

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

// workerAddr is the AI guest on the home LAN.
const workerAddr = "10.42.0.67:40000"

// stubRecorder plays Asterisk's part in recording: it writes a WAV file
// for each recording into dir.
type stubRecorder struct {
	mu     sync.Mutex
	dir    string
	snoops []ari.SnoopParams
}

func stubWAV(n int) []byte {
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

func (r *stubRecorder) SnoopChannel(_ context.Context, _ string, p ari.SnoopParams) (*ari.Channel, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.snoops = append(r.snoops, p)
	return &ari.Channel{ID: p.SnoopID}, nil
}

func (r *stubRecorder) RecordChannel(_ context.Context, _ string, p ari.RecordParams) error {
	return os.WriteFile(filepath.Join(r.dir, p.Name+"."+p.Format), stubWAV(16000), 0o640)
}

func (r *stubRecorder) ListStoredRecordings(context.Context) ([]ari.StoredRecording, error) {
	return nil, nil
}

func (r *stubRecorder) DeleteStoredRecording(_ context.Context, name string) error {
	_ = os.Remove(filepath.Join(r.dir, name+".wav16"))
	return nil
}

// snoopsOf returns the snoops asked for a call, once both are there.
func (r *stubRecorder) snoopsOf(t *testing.T, callID contract.CallID) []ari.SnoopParams {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		r.mu.Lock()
		var out []ari.SnoopParams
		for _, p := range r.snoops {
			if strings.Contains(p.AppArgs, string(callID)) {
				out = append(out, p)
			}
		}
		r.mu.Unlock()
		if len(out) == 2 {
			return out
		}
		if time.Now().After(deadline) {
			t.Fatalf("no snoops for %s", callID)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// newWorkerEnv is a call service that records calls into a temp folder,
// with transcripts on, one enrolled phone, and the device API with the
// not-home list as on the container.
func newWorkerEnv(t *testing.T) (*historyEnv, *stubRecorder, http.Handler, contract.EnrollResponse) {
	t.Helper()
	recDir := filepath.Join(t.TempDir(), "recording")
	if err := os.MkdirAll(recDir, 0o750); err != nil {
		t.Fatal(err)
	}
	rec := &stubRecorder{dir: recDir}
	env := &historyEnv{
		t:     t,
		dir:   t.TempDir(),
		clock: &testClock{t: time.Date(2026, 12, 14, 21, 0, 0, 0, time.UTC)},
		logs:  &bytes.Buffer{},
		configure: func(c *engine.Config) {
			c.Recorder = rec
			c.RecordingDir = recDir
		},
	}
	env.start(nil)
	phone := env.enroll("Pixel", contract.PlatformAndroid, true)
	on := true
	v := int64(0)
	if _, apiErr := env.eng.PatchSettings(phone.Device.DeviceID, contract.PatchSettingsRequest{Version: &v,
		Transcripts: &contract.TranscriptsPatch{Enabled: &on}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	return env, rec, phonesHandler(t, env), phone
}

// recordedCall makes an inbound call that connects, is recorded for d and
// ends.
func (env *historyEnv) recordedCall(rec *stubRecorder, dev contract.DeviceID, d time.Duration) contract.CallID {
	env.t.Helper()
	ctx := context.Background()
	id, trunk := env.ring("+31612345678", dev)
	ans, apiErr := env.eng.AnswerCall(ctx, dev, id)
	if apiErr != nil || ans.Join == nil {
		env.t.Fatalf("answer: %+v %v", ans, apiErr)
	}
	env.eng.HandleARIEvent(ctx, ari.Event{
		Type: "StasisStart", Application: contract.StasisApp, Args: []string{"join"},
		Channel: &ari.Channel{ID: fmt.Sprintf("dev-%d", env.seq), Name: "PJSIP/" + contract.SIPUsername(dev) + "-0002",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension}},
	})
	for _, p := range rec.snoopsOf(env.t, id) {
		env.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Application: contract.StasisApp,
			Args: strings.Split(p.AppArgs, ","), Channel: &ari.Channel{ID: p.SnoopID}})
	}
	env.clock.Advance(d)
	env.channelGone(trunk)
	return id
}

func workerToken(t *testing.T, admH http.Handler) string {
	t.Helper()
	res := call(admH, http.MethodPost, contract.PathAdminWorkerToken, "", "", nil)
	if res.code != http.StatusCreated {
		t.Fatalf("worker token: %d %s", res.code, res.body)
	}
	var out contract.AdminWorkerTokenResponse
	if err := json.Unmarshal(res.body, &out); err != nil || !contract.ValidWorkerTokenFormat(out.Token) {
		t.Fatalf("worker token body %s (%v)", res.body, err)
	}
	return out.Token
}

// TestWorkerRoutesAccess: home LAN only (failing closed without the
// not-home list), then the worker token; the worker token works nowhere
// else and a device token is no worker token.
func TestWorkerRoutesAccess(t *testing.T) {
	env, _, devH, phone := newWorkerEnv(t)
	token := workerToken(t, env.admH)
	claim := map[string]int{"wait_s": 0}

	// Without the not-home list every worker request is refused.
	unconfigured, err := NewDeviceHandler(env.eng)
	if err != nil {
		t.Fatal(err)
	}
	expectError(t, "unconfigured", call(unconfigured, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, claim),
		contract.ErrHomeLANOnly, "")

	for _, addr := range []string{tailscalePeer, subnetRouter, homeRouter, loopbackPeer, "10.42.0.66:1234"} {
		expectError(t, "from "+addr, call(devH, http.MethodPost, contract.PathWorkerJobsClaim, addr, token, claim),
			contract.ErrHomeLANOnly, "")
	}
	expectError(t, "public", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, "203.0.113.5:1", token, claim),
		contract.ErrForbidden, "")
	expectError(t, "no token", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, "", claim),
		contract.ErrUnauthorized, "")
	expectError(t, "device token", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, phone.Credentials.APIToken, claim),
		contract.ErrUnauthorized, "")
	// Home-only comes before the token: a wrong token away from home says so.
	expectError(t, "away without token", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, tailscalePeer, "", claim),
		contract.ErrHomeLANOnly, "")

	if res := call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, claim); res.code != http.StatusNoContent {
		t.Fatalf("claim: %d %s", res.code, res.body)
	}
	// The worker token works on no device route.
	expectError(t, "device route", call(devH, http.MethodGet, contract.PathHistory, workerAddr, token, nil), contract.ErrUnauthorized, "")

	// A new token replaces the old one at once.
	second := workerToken(t, env.admH)
	expectError(t, "old token", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, claim),
		contract.ErrUnauthorized, "")
	if res := call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, second, claim); res.code != http.StatusNoContent {
		t.Fatalf("claim with the new token: %d %s", res.code, res.body)
	}

	// After access: methods, paths, bodies.
	expectError(t, "GET claim", call(devH, http.MethodGet, contract.PathWorkerJobsClaim, workerAddr, second, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "unknown", call(devH, http.MethodGet, "/v1/worker/other", workerAddr, second, nil), contract.ErrNotFound, "")
	expectError(t, "wait_s", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, second, map[string]int{"wait_s": 61}),
		contract.ErrInvalidField, "wait_s")
	expectError(t, "unknown field", call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, second, `{"wait_s":0,"x":1}`),
		contract.ErrBadRequest, "")
	expectError(t, "bad job id", call(devH, http.MethodPost, "/v1/worker/jobs/NOT-A-UUID/fail", workerAddr, second,
		map[string]string{"reason": "internal"}), contract.ErrNotFound, "")
	expectError(t, "gone job", call(devH, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobFail, contract.NewJobID()),
		workerAddr, second, map[string]string{"reason": "internal"}), contract.ErrNotFound, "")
	expectError(t, "audio of a gone job", call(devH, http.MethodGet, contract.WorkerAudioPath(contract.NewJobID(), "remote"),
		workerAddr, second, nil), contract.ErrNotFound, "")
	expectError(t, "admin path not on the device API", call(devH, http.MethodPost, contract.PathAdminWorkerToken, workerAddr, second, nil),
		contract.ErrNotFound, "")
	expectError(t, "GET admin token", call(env.admH, http.MethodGet, contract.PathAdminWorkerToken, "", "", nil),
		contract.ErrMethodNotAllowed, "")
}

// TestWorkerJobOverHTTP: a recorded call's job is claimed, its audio
// downloaded and its result posted; the apps read the transcript and see
// its state in the history.
func TestWorkerJobOverHTTP(t *testing.T) {
	env, rec, devH, phone := newWorkerEnv(t)
	token := workerToken(t, env.admH)
	appToken := phone.Credentials.APIToken
	callID := env.recordedCall(rec, phone.Device.DeviceID, 75*time.Second)

	// The apps: pending in the history and the transcript.
	tpath := strings.Replace(contract.PathCallTranscript, "{call_id}", string(callID), 1)
	res := call(devH, http.MethodGet, tpath, homePhone, appToken, nil)
	var tr contract.TranscriptResponse
	if res.code != http.StatusOK || json.Unmarshal(res.body, &tr) != nil || tr.State != contract.TranscriptPending || tr.Validate() != nil {
		t.Fatalf("pending transcript: %d %s", res.code, res.body)
	}
	if !strings.Contains(string(res.body), `"segments":[]`) {
		t.Fatalf("pending transcript without an empty segments list: %s", res.body)
	}
	if h := env.history(appToken, ""); len(h.Entries) != 1 || h.Entries[0].Transcript != contract.TranscriptPending {
		t.Fatalf("history %+v", h.Entries)
	}

	env.clock.Advance(10 * time.Second)
	res = call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, map[string]int{"wait_s": 1})
	if res.code != http.StatusOK {
		t.Fatalf("claim: %d %s", res.code, res.body)
	}
	var claimed contract.WorkerClaimResponse
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&claimed); err != nil || claimed.Validate() != nil {
		t.Fatalf("claim body %s (%v)", res.body, err)
	}
	job := claimed.Job
	if job.CallID != callID || job.DurationS != 75 || !job.LeaseExpiresAt.Equal(env.clock.Now().Add(30*time.Minute)) {
		t.Fatalf("job %+v", job)
	}

	for _, track := range contract.AllWorkerTracks {
		rr := doReq(devH, http.MethodGet, contract.WorkerAudioPath(job.JobID, track), workerAddr, token, nil)
		if rr.Code != http.StatusOK || rr.Header().Get("Content-Type") != "audio/wav" ||
			rr.Header().Get("Content-Length") != fmt.Sprint(rr.Body.Len()) || rr.Header().Get("Cache-Control") != "no-store" ||
			!bytes.HasPrefix(rr.Body.Bytes(), []byte("RIFF")) {
			t.Fatalf("audio %s: %d %v", track, rr.Code, rr.Header())
		}
	}
	expectError(t, "unknown track", call(devH, http.MethodGet, contract.WorkerAudioPath(job.JobID, "assistant"), workerAddr, token, nil),
		contract.ErrNotFound, "")
	expectError(t, "POST audio", call(devH, http.MethodPost, contract.WorkerAudioPath(job.JobID, "remote"), workerAddr, token, nil),
		contract.ErrMethodNotAllowed, "")

	resultPath := contract.WorkerJobPath(contract.PathWorkerJobResult, job.JobID)
	expectError(t, "null segments", call(devH, http.MethodPost, resultPath, workerAddr, token,
		`{"language":"nl","segments":null,"summary":"","models":{"stt":"whisper"}}`), contract.ErrInvalidField, "segments")
	expectError(t, "bad segment", call(devH, http.MethodPost, resultPath, workerAddr, token,
		`{"language":"nl","segments":[{"track":"remote","start_ms":0,"end_ms":10,"text":"   "}],"summary":"x","models":{"stt":"a","llm":"b"}}`),
		contract.ErrInvalidField, "segments[0].text")
	big := `{"language":"nl","segments":[],"summary":"` + strings.Repeat("a", contract.MaxWorkerResultBodyBytes) + `","models":{"stt":"a"}}`
	expectError(t, "too big", call(devH, http.MethodPost, resultPath, workerAddr, token, big), contract.ErrPayloadTooLarge, "")
	expectError(t, "bad reason", call(devH, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobFail, job.JobID), workerAddr, token,
		map[string]string{"reason": "the caller said something"}), contract.ErrInvalidField, "reason")

	raw, err := os.ReadFile(filepath.Join("..", "..", "contract", "testdata", "worker", "result_request.json"))
	if err != nil {
		t.Fatal(err)
	}
	if res := call(devH, http.MethodPost, resultPath, workerAddr, token, string(raw)); res.code != http.StatusNoContent {
		t.Fatalf("result: %d %s", res.code, res.body)
	}
	var want contract.WorkerResultRequest
	if err := json.Unmarshal(raw, &want); err != nil {
		t.Fatal(err)
	}

	res = call(devH, http.MethodGet, tpath, homePhone, appToken, nil)
	tr = contract.TranscriptResponse{}
	dec = json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	if res.code != http.StatusOK || dec.Decode(&tr) != nil || tr.Validate() != nil || tr.State != contract.TranscriptReady ||
		tr.Summary != want.Summary || len(tr.Segments) != len(want.Segments) {
		t.Fatalf("ready transcript: %d %s", res.code, res.body)
	}
	if strings.Contains(string(res.body), "models") {
		t.Fatalf("the answer carries the models: %s", res.body)
	}
	if h := env.history(appToken, ""); h.Entries[0].Transcript != contract.TranscriptReady {
		t.Fatalf("history %+v", h.Entries)
	}
	expectError(t, "result for a gone job", call(devH, http.MethodPost, resultPath, workerAddr, token, string(raw)), contract.ErrNotFound, "")

	// The transcript route's other answers.
	nf := call(devH, http.MethodGet, strings.Replace(contract.PathCallTranscript, "{call_id}", string(contract.NewCallID()), 1), homePhone, appToken, nil)
	expectError(t, "unknown call", nf, contract.ErrNotFound, "")
	if errorOf(t, nf).Message != "no transcript for this call" {
		t.Fatalf("message %s", nf.body)
	}
	expectError(t, "bad call id", call(devH, http.MethodGet, "/v1/calls/NOT-AN-ID/transcript", homePhone, appToken, nil), contract.ErrNotFound, "")
	expectError(t, "POST transcript", call(devH, http.MethodPost, tpath, homePhone, appToken, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "no token", call(devH, http.MethodGet, tpath, homePhone, "", nil), contract.ErrUnauthorized, "")
	expectError(t, "worker token on the app route", call(devH, http.MethodGet, tpath, workerAddr, token, nil), contract.ErrUnauthorized, "")

	// Deleting the entry takes the transcript along.
	if res := env.post(contract.PathHistoryDelete, appToken, contract.HistoryDeleteRequest{CallIDs: []contract.CallID{callID}}); res.code != http.StatusNoContent {
		t.Fatalf("delete: %d %s", res.code, res.body)
	}
	expectError(t, "deleted", call(devH, http.MethodGet, tpath, homePhone, appToken, nil), contract.ErrNotFound, "")
}

// TestWorkerFailOverHTTP: a failure is 204 and counts an attempt; after
// the third the transcript is failed.
func TestWorkerFailOverHTTP(t *testing.T) {
	env, rec, devH, phone := newWorkerEnv(t)
	token := workerToken(t, env.admH)
	callID := env.recordedCall(rec, phone.Device.DeviceID, 30*time.Second)
	env.clock.Advance(10 * time.Second)
	for attempt := 1; attempt <= contract.WorkerMaxAttempts; attempt++ {
		res := call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, map[string]int{"wait_s": 0})
		var claimed contract.WorkerClaimResponse
		if res.code != http.StatusOK || json.Unmarshal(res.body, &claimed) != nil {
			t.Fatalf("attempt %d claim: %d %s", attempt, res.code, res.body)
		}
		res = call(devH, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobFail, claimed.Job.JobID), workerAddr, token,
			map[string]string{"reason": "transcribe_failed"})
		if res.code != http.StatusNoContent {
			t.Fatalf("attempt %d fail: %d %s", attempt, res.code, res.body)
		}
		env.clock.Advance(time.Duration(attempt) * contract.WorkerRetryDelay)
	}
	if h := env.history(phone.Credentials.APIToken, ""); h.Entries[0].CallID != callID || h.Entries[0].Transcript != contract.TranscriptFailed {
		t.Fatalf("history %+v", h.Entries)
	}
	if res := call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, token, map[string]int{"wait_s": 0}); res.code != http.StatusNoContent {
		t.Fatalf("claim after the last attempt: %d %s", res.code, res.body)
	}
}

func TestVocabularyAndTranscriptPatchHTTP(t *testing.T) {
	env, rec, devH, phone := newWorkerEnv(t)
	appToken := phone.Credentials.APIToken
	worker := workerToken(t, env.admH)
	path := contract.PathVocabulary
	expectError(t, "auth", call(devH, http.MethodGet, path, homePhone, "", nil), contract.ErrUnauthorized, "")
	expectError(t, "version", call(devH, http.MethodPut, path, homePhone, appToken, `{"terms":[]}`), contract.ErrInvalidField, "version")
	expectError(t, "duplicate", call(devH, http.MethodPut, path, homePhone, appToken, `{"version":0,"terms":["De Linden","de linden"]}`), contract.ErrInvalidField, "terms")
	expectError(t, "newline", call(devH, http.MethodPut, path, homePhone, appToken, `{"version":0,"terms":["De\nLinden"]}`), contract.ErrInvalidField, "terms")
	fixture := func(name string) string {
		b, err := os.ReadFile(filepath.Join("..", "..", "api", "fixtures", name+".json"))
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	put := fixture("vocabulary_request")
	res := call(devH, http.MethodPut, path, homePhone, appToken, put)
	var v contract.Vocabulary
	if res.code != 200 || json.Unmarshal(res.body, &v) != nil || v.Version != 1 || len(v.Terms) != 1 || v.Terms[0] != "De Linden" {
		t.Fatal("put", string(res.body))
	}
	expectError(t, "stale version", call(devH, http.MethodPut, path, homePhone, appToken, put), contract.ErrVocabularyChanged, "")
	get := doReq(devH, http.MethodGet, path, homePhone, appToken, nil)
	if get.Header().Get("Cache-Control") != "no-store" || !bytes.Equal(get.Body.Bytes(), res.body) {
		t.Fatal("get")
	}
	id := env.recordedCall(rec, phone.Device.DeviceID, 10*time.Second)
	env.clock.Advance(10 * time.Second)
	j := env.eng.ClaimTranscriptJob(context.Background(), 0)
	if j == nil || len(j.Vocabulary) != 1 {
		t.Fatal("missing vocabulary")
	}
	result := contract.WorkerResultRequest{Language: "nl", Segments: []contract.WorkerSegment{{Track: "remote", Text: "Tandartspraktijk De Linde, goedemiddag."}}, Summary: "De Linde belde.", Models: contract.WorkerModels{STT: "whisper", LLM: "gemma"}}
	if err := env.eng.TranscriptResult(j.JobID, result); err != nil {
		t.Fatal(err)
	}
	path = contract.CallPath(contract.PathCallTranscript, id)
	patch := fixture("transcript_patch_request")
	expectError(t, "auth", call(devH, http.MethodPatch, path, homePhone, "", patch), contract.ErrUnauthorized, "")
	expectError(t, "bad edit", call(devH, http.MethodPatch, path, homePhone, appToken, `{"regenerate":true,"text":"oops"}`), contract.ErrInvalidField, "regenerate")
	res = call(devH, http.MethodPatch, path, homePhone, appToken, patch)
	var tr contract.TranscriptResponse
	if res.code != 200 || json.Unmarshal(res.body, &tr) != nil || !tr.Editable || !tr.SummaryPending || tr.Summary != "" || tr.Segments[0].Text != "Tandartspraktijk De Linden, goedemiddag." {
		t.Fatal(string(res.body))
	}
	expectError(t, "stale", call(devH, http.MethodPatch, path, homePhone, appToken, patch), contract.ErrTranscriptChanged, "")
	if res = call(devH, http.MethodPost, contract.PathWorkerJobsClaim, workerAddr, worker, `{"wait_s":0}`); res.code != 204 {
		t.Fatal("legacy worker saw refresh")
	}
	if res = call(devH, http.MethodPatch, path, homePhone, appToken, fixture("transcript_regenerate_request")); res.code != 200 {
		t.Fatal("regenerate")
	}
}

// TestWorkerTranscriptFirstOverHTTP: only a claim with both headers gets
// transcript_first; its transcript-only result is ready at once and the
// summary comes back as a summary job.
func TestWorkerTranscriptFirstOverHTTP(t *testing.T) {
	env, rec, devH, phone := newWorkerEnv(t)
	token := workerToken(t, env.admH)
	callID := env.recordedCall(rec, phone.Device.DeviceID, 30*time.Second)
	env.clock.Advance(10 * time.Second)
	claim := func(headers ...string) contract.WorkerClaimResponse {
		t.Helper()
		req := httptest.NewRequest(http.MethodPost, contract.PathWorkerJobsClaim, strings.NewReader(`{"wait_s":0}`))
		req.RemoteAddr = workerAddr
		req.Header.Set("Authorization", "Bearer "+token)
		for _, h := range headers {
			req.Header.Set(h, "1")
		}
		rr := httptest.NewRecorder()
		devH.ServeHTTP(rr, req)
		var out contract.WorkerClaimResponse
		dec := json.NewDecoder(rr.Body)
		dec.DisallowUnknownFields()
		if rr.Code != http.StatusOK || dec.Decode(&out) != nil || out.Validate() != nil {
			t.Fatalf("claim: %d", rr.Code)
		}
		return out
	}
	// Without the corrections header the transcript-first header means nothing.
	if j := claim(contract.WorkerTranscriptFirstHeader).Job; j.TranscriptFirst {
		t.Fatal("transcript_first without corrections")
	}
	env.clock.Advance(contract.WorkerLeaseDuration)
	j := claim(contract.WorkerCorrectionsHeader, contract.WorkerTranscriptFirstHeader).Job
	if !j.TranscriptFirst || j.CallID != callID {
		t.Fatalf("job %+v", j)
	}
	raw, err := os.ReadFile(filepath.Join("..", "..", "contract", "testdata", "worker", "result_transcript_first.json"))
	if err != nil {
		t.Fatal(err)
	}
	if res := call(devH, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobResult, j.JobID), workerAddr, token, string(raw)); res.code != http.StatusNoContent {
		t.Fatalf("result: %d %s", res.code, res.body)
	}
	tpath := strings.Replace(contract.PathCallTranscript, "{call_id}", string(callID), 1)
	res := call(devH, http.MethodGet, tpath, homePhone, phone.Credentials.APIToken, nil)
	var tr contract.TranscriptResponse
	if res.code != http.StatusOK || json.Unmarshal(res.body, &tr) != nil || tr.State != contract.TranscriptReady || !tr.SummaryPending || tr.Summary != "" {
		t.Fatalf("transcript: %d %s", res.code, res.body)
	}
	if s := claim(contract.WorkerCorrectionsHeader, contract.WorkerTranscriptFirstHeader).Job; s.Kind != contract.WorkerJobKindSummary || s.CallID != callID {
		t.Fatalf("summary job %+v", s)
	}
}

func TestWorkerHeartbeatOverHTTP(t *testing.T) {
	env, rec, devH, phone := newWorkerEnv(t)
	token := workerToken(t, env.admH)
	jobID := contract.NewJobID()

	// Access control matches every other /v1/worker/ route: fail closed away from home and on bad token.
	unconfigured, err := NewDeviceHandler(env.eng)
	if err != nil {
		t.Fatal(err)
	}
	expectError(t, "unconfigured", call(unconfigured, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"idle"}`),
		contract.ErrHomeLANOnly, "")
	for _, addr := range []string{tailscalePeer, subnetRouter, homeRouter, loopbackPeer, "10.42.0.66:1234"} {
		expectError(t, "away "+addr, call(devH, http.MethodPost, contract.PathWorkerHeartbeat, addr, token, `{"state":"idle"}`),
			contract.ErrHomeLANOnly, "")
	}
	expectError(t, "public", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, "203.0.113.5:1", token, `{"state":"idle"}`),
		contract.ErrForbidden, "")
	expectError(t, "no token", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, "", `{"state":"idle"}`),
		contract.ErrUnauthorized, "")
	expectError(t, "device token", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, phone.Credentials.APIToken, `{"state":"idle"}`),
		contract.ErrUnauthorized, "")
	expectError(t, "GET heartbeat", call(devH, http.MethodGet, contract.PathWorkerHeartbeat, workerAddr, token, nil),
		contract.ErrMethodNotAllowed, "")

	// Strict JSON and field validation.
	expectError(t, "unknown field", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"idle","extra":1}`),
		contract.ErrBadRequest, "")
	expectError(t, "bad state", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"paused"}`),
		contract.ErrInvalidField, "state")
	expectError(t, "idle with job_id", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token,
		fmt.Sprintf(`{"state":"idle","job_id":%q}`, jobID)), contract.ErrInvalidField, "job_id")
	expectError(t, "busy without job_id", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"busy"}`),
		contract.ErrInvalidField, "job_id")
	expectError(t, "busy bad job_id", call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"busy","job_id":"bad"}`),
		contract.ErrInvalidField, "job_id")

	// Valid idle heartbeat.
	if res := call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token, `{"state":"idle"}`); res.code != http.StatusNoContent {
		t.Fatalf("idle heartbeat: %d %s", res.code, res.body)
	}

	// Record two calls; claim Job 1 with heartbeat header, heartbeat busy for 12m while Job 2 waits -> not stalled!
	env.recordedCall(rec, phone.Device.DeviceID, 60*time.Second)
	env.recordedCall(rec, phone.Device.DeviceID, 60*time.Second)
	env.clock.Advance(10 * time.Second)

	req := httptest.NewRequest(http.MethodPost, contract.PathWorkerJobsClaim, strings.NewReader(`{"wait_s":0}`))
	req.RemoteAddr = workerAddr
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set(contract.WorkerHeartbeatHeader, "1")
	rr := httptest.NewRecorder()
	devH.ServeHTTP(rr, req)
	var claimed contract.WorkerClaimResponse
	if rr.Code != http.StatusOK || json.Unmarshal(rr.Body.Bytes(), &claimed) != nil {
		t.Fatalf("claim job 1: %d %s", rr.Code, rr.Body.String())
	}

	for i := 0; i < 24; i++ {
		env.clock.Advance(30 * time.Second)
		res := call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token,
			fmt.Sprintf(`{"state":"busy","job_id":%q}`, claimed.Job.JobID))
		if res.code != http.StatusNoContent {
			t.Fatalf("busy heartbeat %d: %d %s", i, res.code, res.body)
		}
		for _, issue := range env.eng.AIStatus().Issues {
			if issue == "transcription_stalled" {
				t.Fatalf("false transcription_stalled at heartbeat %d while busy", i)
			}
		}
	}

	// Drop heartbeats for >2m -> detected promptly as transcription_stalled.
	env.clock.Advance(2*time.Minute + time.Second)
	foundStalled := false
	for _, issue := range env.eng.AIStatus().Issues {
		if issue == "transcription_stalled" {
			foundStalled = true
		}
	}
	if !foundStalled {
		t.Fatal("expected transcription_stalled after lost busy heartbeats")
	}

	// Heartbeat resumes -> recovers immediately.
	if res := call(devH, http.MethodPost, contract.PathWorkerHeartbeat, workerAddr, token,
		fmt.Sprintf(`{"state":"busy","job_id":%q}`, claimed.Job.JobID)); res.code != http.StatusNoContent {
		t.Fatalf("recovery heartbeat: %d %s", res.code, res.body)
	}
	for _, issue := range env.eng.AIStatus().Issues {
		if issue == "transcription_stalled" {
			t.Fatal("transcription_stalled did not clear after heartbeat recovery")
		}
	}
}
