package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// stAssistant ends every session at once with a goodbye.
type stAssistant struct{}

func (stAssistant) Prepare(context.Context, receptionist.CallContext, receptionist.Handler) (engine.AssistantSession, error) {
	return stSession{}, nil
}

func (stAssistant) DialCaller(context.Context, string) (engine.CallerLine, error) {
	return &stLine{closed: make(chan struct{})}, nil
}

type stSession struct{}

func (stSession) Connect(context.Context, string) error { return nil }
func (stSession) Run(context.Context) receptionist.Outcome {
	return receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCall, Model: "fake",
		FirstAudioMS: -1, Transcript: []receptionist.Segment{}}
}
func (stSession) Close() {}

type stLine struct {
	closed chan struct{}
	once   sync.Once
}

func (l *stLine) Read() (receptionist.MediaEvent, error) {
	<-l.closed
	return receptionist.MediaEvent{}, errors.New("closed")
}
func (l *stLine) WriteAudio([]byte) error { return nil }
func (l *stLine) Close() error {
	l.once.Do(func() { close(l.closed) })
	return nil
}

type stMedia struct{}

func (stMedia) CreateExternalMedia(_ context.Context, p ari.ExternalMediaParams) (*ari.Channel, error) {
	return &ari.Channel{ID: p.ChannelID, ChannelVars: map[string]string{ari.MediaConnectionVar: "c-" + p.ChannelID}}, nil
}
func (stMedia) PlayMedia(context.Context, string, string) error { return nil }

func rawReq(h http.Handler, method, path string, body []byte) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/octet-stream")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestAdminReceptionistSelfTest(t *testing.T) {
	_, devH, admH := setupHTTPTest(t)
	path := contract.PathAdminReceptionistSelfTest
	pcm := make([]byte, 5*receptionist.FrameBytes)

	if rec := rawReq(admH, http.MethodGet, path, nil); rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("GET: %d", rec.Code)
	}
	// No OpenAI key: unavailable.
	if rec := rawReq(admH, http.MethodPost, path, pcm); rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("no assistant: %d %s", rec.Code, rec.Body)
	}
	// Not on the device API.
	if rec := doReq(devH, http.MethodPost, path, "10.42.0.55:1234", "", nil); rec.Code == http.StatusOK {
		t.Fatal("self-test reachable on the device API")
	}

	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	eng := engine.New(engine.Config{Version: "test", APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43),
		Assistant: stAssistant{}, Media: stMedia{}},
		fs, st, noopARI{}, nil, &sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })
	admH = NewAdminHandler(eng)

	if rec := rawReq(admH, http.MethodPost, path, make([]byte, contract.MaxSelfTestCallerBytes+2)); rec.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("too long: %d", rec.Code)
	}
	if rec := rawReq(admH, http.MethodPost, path, nil); rec.Code != http.StatusUnprocessableEntity && rec.Code != http.StatusBadRequest {
		t.Fatalf("empty: %d %s", rec.Code, rec.Body)
	}
	rec := rawReq(admH, http.MethodPost, path, pcm)
	if rec.Code != http.StatusOK || rec.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("self-test: %d %s", rec.Code, rec.Body)
	}
	var rep engine.SelfTestReport
	if err := json.Unmarshal(rec.Body.Bytes(), &rep); err != nil {
		t.Fatal(err)
	}
	if rep.Model != "fake" || rep.EndReason != receptionist.EndCall || len(rep.Channels) != 2 || len(rep.Audio) < 44 {
		t.Fatalf("report %+v", rep)
	}
}
