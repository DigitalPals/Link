package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// liveAssistant's sessions run until the call ends; the test plays the
// bridge through their Handler.
type liveAssistant struct{ sessions chan *liveSess }

func (a *liveAssistant) Prepare(_ context.Context, _ receptionist.CallContext, h receptionist.Handler) (engine.AssistantSession, error) {
	s := &liveSess{h: h, done: make(chan receptionist.Outcome, 1)}
	a.sessions <- s
	return s, nil
}

type liveSess struct {
	h    receptionist.Handler
	done chan receptionist.Outcome
}

func (s *liveSess) Connect(context.Context, string) error { return nil }
func (s *liveSess) Run(ctx context.Context) receptionist.Outcome {
	select {
	case o := <-s.done:
		return o
	case <-ctx.Done():
		return receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCancelled, FirstAudioMS: -1}
	}
}
func (s *liveSess) Close() {}

// strictDecode decodes a whole answer, refusing unknown fields.
func strictDecode(t *testing.T, res *httpResult, v any) {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		t.Fatalf("decode %s: %v", res.body, err)
	}
}

// TestLiveTranscriptAndPickupRoutes: GET /v1/calls/{id}/live-transcript
// and POST /v1/calls/{id}/pickup over HTTP: auth, methods, not found, the
// answers and the live_transcript event on the stream.
func TestLiveTranscriptAndPickupRoutes(t *testing.T) {
	ast := &liveAssistant{sessions: make(chan *liveSess, 4)}
	env := &historyEnv{t: t, dir: t.TempDir(), clock: &testClock{t: time.Date(2026, 12, 15, 20, 0, 0, 0, time.UTC)}, logs: &bytes.Buffer{}}
	env.configure = func(c *engine.Config) {
		c.Assistant = ast
		c.Media = stMedia{}
		c.AssistantAnswerAfter = 300 * time.Millisecond
		c.AssistantPrepareAhead = 200 * time.Millisecond
		c.JoinTimeout = 5 * time.Second
	}
	env.start(nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	and := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	on := true
	v := env.eng.Settings().Version
	if _, apiErr := env.eng.PatchSettings(and.Device.DeviceID, contract.PatchSettingsRequest{Version: &v,
		Receptionist: &contract.ReceptionistPatch{Enabled: &on}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	srv := httptest.NewServer(env.devH)
	defer srv.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	stream := openStream(t, ctx, srv, and.Credentials.APIToken)

	id, _ := env.ring("+31612345678", ios.Device.DeviceID)
	var sess *liveSess
	select {
	case sess = <-ast.sessions:
	case <-time.After(3 * time.Second):
		t.Fatal("no session")
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		if v, _ := env.eng.GetCall(ios.Device.DeviceID, id); v.State == contract.StateAssistant {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("the assistant never answered")
		}
		time.Sleep(10 * time.Millisecond)
	}

	const addr = "10.42.0.55:1234"
	livePath := "/v1/calls/" + string(id) + "/live-transcript"
	pickupPath := "/v1/calls/" + string(id) + "/pickup"

	// Auth, methods, not found.
	expectError(t, "no token", call(env.devH, http.MethodGet, livePath, addr, "", nil), contract.ErrUnauthorized, "")
	expectError(t, "no token pickup", call(env.devH, http.MethodPost, pickupPath, addr, "", nil), contract.ErrUnauthorized, "")
	if res := call(env.devH, http.MethodPost, livePath, addr, ios.Credentials.APIToken, nil); res.code != http.StatusMethodNotAllowed {
		t.Fatalf("POST live-transcript: %d", res.code)
	}
	if res := call(env.devH, http.MethodGet, pickupPath, addr, ios.Credentials.APIToken, nil); res.code != http.StatusMethodNotAllowed {
		t.Fatalf("GET pickup: %d", res.code)
	}
	for _, p := range []string{"/v1/calls/not-a-call/live-transcript", "/v1/calls/" + string(contract.NewCallID()) + "/live-transcript"} {
		expectError(t, p, call(env.devH, http.MethodGet, p, addr, ios.Credentials.APIToken, nil), contract.ErrNotFound, "")
	}
	expectError(t, "unknown pickup", call(env.devH, http.MethodPost, "/v1/calls/"+string(contract.NewCallID())+"/pickup", addr, ios.Credentials.APIToken, nil),
		contract.ErrNotFound, "")

	// Nothing said yet: [].
	res := call(env.devH, http.MethodGet, livePath, addr, ios.Credentials.APIToken, nil)
	if res.code != http.StatusOK || !bytes.Contains(res.body, []byte(`"segments":[]`)) {
		t.Fatalf("empty live transcript: %d %s", res.code, res.body)
	}

	// The bridge reports a segment: the event, then GET.
	sess.h.(receptionist.LiveHandler).OnLiveSegment(receptionist.LiveSegment{Index: 0, Speaker: "assistant", StartMS: 700,
		Text: "Goedenavond, u spreekt met de assistent van Alex.", Final: false})
	for {
		ev, data := stream.next()
		if ev == "" {
			t.Fatal("stream ended")
		}
		if ev != string(contract.EventLiveTranscript) {
			continue
		}
		var e contract.LiveTranscriptEvent
		if err := json.Unmarshal([]byte(data), &e); err != nil || e.Validate() != nil || e.CallID != id || len(e.Segments) != 1 {
			t.Fatalf("event %s %v", data, err)
		}
		break
	}
	var lt contract.LiveTranscript
	strictDecode(t, call(env.devH, http.MethodGet, livePath, addr, and.Credentials.APIToken, nil), &lt)
	if fe := lt.Validate(); fe != nil || len(lt.Segments) != 1 || lt.Segments[0].Final {
		t.Fatalf("live transcript %+v %v", lt, fe)
	}

	// Any body but none or {} is 400 bad_request and claims nothing.
	for _, body := range []string{"{", `{"device_id":"x"}`, "[]", "null", "{} {}", `"pickup"`} {
		expectError(t, "pickup body "+body, call(env.devH, http.MethodPost, pickupPath, addr, ios.Credentials.APIToken, body),
			contract.ErrBadRequest, "")
	}
	if v, _ := env.eng.GetCall(ios.Device.DeviceID, id); v.State != contract.StateAssistant {
		t.Fatalf("a refused pickup changed the call: %s", v.State)
	}

	// Pick up with {}: the join; the other phone is too late.
	res = call(env.devH, http.MethodPost, pickupPath, addr, ios.Credentials.APIToken, " {} ")
	if res.code != http.StatusOK {
		t.Fatalf("pickup: %d %s", res.code, res.body)
	}
	var ans contract.AnswerResponse
	strictDecode(t, res, &ans)
	if ans.Join == nil || ans.Call.State != contract.StateAnswering || ans.Call.Device != contract.DeviceAnswered || ans.Call.Validate() != nil {
		t.Fatalf("pickup answer %+v", ans)
	}
	expectError(t, "second pickup", call(env.devH, http.MethodPost, pickupPath, addr, and.Credentials.APIToken, nil), contract.ErrAnsweredElsewhere, "")
	// The winner again, without a body.
	res = call(env.devH, http.MethodPost, pickupPath, addr, ios.Credentials.APIToken, nil)
	var again contract.AnswerResponse
	strictDecode(t, res, &again)
	if res.code != http.StatusOK || again.Join == nil || again.Join.Extension != ans.Join.Extension {
		t.Fatalf("repeat: %d %s", res.code, res.body)
	}
	// Still readable while a phone takes the call.
	if res := call(env.devH, http.MethodGet, livePath, addr, and.Credentials.APIToken, nil); res.code != http.StatusOK {
		t.Fatalf("live transcript while answering: %d", res.code)
	}

	// The call ends: 404 and call_ended.
	env.channelGone("trunk-1")
	expectError(t, "ended", call(env.devH, http.MethodGet, livePath, addr, ios.Credentials.APIToken, nil), contract.ErrNotFound, "")
	expectError(t, "ended pickup", call(env.devH, http.MethodPost, pickupPath, addr, ios.Credentials.APIToken, nil), contract.ErrCallEnded, "")
	env.eng.Close() // the logs are written
	if logs := env.logs.String(); strings.Contains(logs, "612345678") || strings.Contains(logs, "Goedenavond") {
		t.Fatalf("a number or live transcript text in the logs:\n%s", logs)
	}
}
