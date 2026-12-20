package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

// PUT /v1/calls/{call_id}/transcribe (call-service-api.md 4.14,
// "Transcribing one call").

func transcribePath(id contract.CallID) string { return "/v1/calls/" + string(id) + "/transcribe" }

func (env *historyEnv) putTranscribe(token string, id contract.CallID, body any) *httpResult {
	rec := doReq(env.devH, http.MethodPut, transcribePath(id), lanAddr, token, body)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

// transcribeOK checks a 200 answer strictly and returns its call.
func transcribeOK(t *testing.T, res *httpResult) contract.CallView {
	t.Helper()
	if res.code != http.StatusOK {
		t.Fatalf("PUT transcribe: %d %s", res.code, res.body)
	}
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	var resp contract.TranscribeResponse
	if err := dec.Decode(&resp); err != nil {
		t.Fatalf("decode: %v (%s)", err, res.body)
	}
	if fe := resp.Call.Validate(); fe != nil {
		t.Fatalf("call invalid: %v (%s)", fe, res.body)
	}
	if !bytes.Contains(res.body, []byte(`"transcribe":`)) {
		t.Fatalf("transcribe not sent: %s", res.body)
	}
	return resp.Call
}

// transcribeErr checks an error answer's status, code and field.
func transcribeErr(t *testing.T, what string, res *httpResult, status int, code contract.ErrorCode, field string) {
	t.Helper()
	var er contract.ErrorResponse
	if err := json.Unmarshal(res.body, &er); err != nil {
		t.Fatalf("%s: error body %q: %v", what, res.body, err)
	}
	if res.code != status || er.Error.Code != code || er.Error.Field != field || er.Error.Message == "" {
		t.Fatalf("%s: %d %s, want %d %s field %q", what, res.code, res.body, status, code, field)
	}
}

// hubCallEvent takes the next call event from a device's hub.
func hubCallEvent(t *testing.T, hub <-chan engine.SSEEvent) contract.CallView {
	t.Helper()
	timeout := time.After(2 * time.Second)
	for {
		select {
		case ev := <-hub:
			if ev.Type != contract.EventCall {
				continue
			}
			var v contract.CallView
			if err := json.Unmarshal(ev.Data, &v); err != nil {
				t.Fatal(err)
			}
			return v
		case <-timeout:
			t.Fatal("no call event")
		}
	}
}

// drain empties a hub.
func drain(hub <-chan engine.SSEEvent) {
	for {
		select {
		case <-hub:
		case <-time.After(30 * time.Millisecond):
			return
		}
	}
}

func TestCallTranscribeHTTP(t *testing.T) {
	env, rec, _, pixel := newWorkerEnv(t)
	ios := env.enroll("iPhone", contract.PlatformIOS, true)
	tablet := env.enroll("Tablet", contract.PlatformAndroid, false) // no push: never rung
	pixelTok, iosTok := pixel.Credentials.APIToken, ios.Credentials.APIToken
	pixelHub, unsubP := env.eng.SSE().Subscribe(pixel.Device.DeviceID)
	defer unsubP()
	iosHub, unsubI := env.eng.SSE().Subscribe(ios.Device.DeviceID)
	defer unsubI()

	id, trunk := env.ring("+31612345678", pixel.Device.DeviceID)
	if v, _ := env.eng.GetCall(pixel.Device.DeviceID, id); !v.Transcribe {
		t.Fatalf("a call created with transcripts on: %+v", v)
	}
	drain(pixelHub)
	drain(iosHub)

	// Method, auth and body.
	if r := doReq(env.devH, http.MethodGet, transcribePath(id), lanAddr, pixelTok, nil); r.Code != http.StatusMethodNotAllowed ||
		r.Header().Get("Allow") != http.MethodPut || errorCode(t, r) != contract.ErrMethodNotAllowed {
		t.Fatalf("GET: %d %q %s", r.Code, r.Header().Get("Allow"), r.Body)
	}
	if r := doReq(env.devH, http.MethodPost, transcribePath(id), lanAddr, pixelTok, `{"enabled":false}`); r.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST: %d", r.Code)
	}
	transcribeErr(t, "no token", env.putTranscribe("", id, `{"enabled":false}`), http.StatusUnauthorized, contract.ErrUnauthorized, "")
	if r := doReq(env.devH, http.MethodPut, transcribePath(id), "203.0.113.9:1234", pixelTok, `{"enabled":false}`); r.Code != http.StatusForbidden {
		t.Fatalf("from outside: %d", r.Code)
	}
	for _, body := range []string{``, `[]`, `{"enabled":"no"}`, `{"enabled":0}`, `{"enabled":false,"call_id":"x"}`, `{"enabled":false}{}`} {
		transcribeErr(t, "body "+body, env.putTranscribe(pixelTok, id, body), http.StatusBadRequest, contract.ErrBadRequest, "")
	}
	for _, body := range []string{`{}`, `{"enabled":null}`} {
		transcribeErr(t, "body "+body, env.putTranscribe(pixelTok, id, body), http.StatusUnprocessableEntity, contract.ErrInvalidField, "enabled")
	}
	big := `{"enabled":false,"pad":"` + strings.Repeat("x", int(contract.MaxRequestBodyBytes)) + `"}`
	transcribeErr(t, "big body", env.putTranscribe(pixelTok, id, big), http.StatusRequestEntityTooLarge, contract.ErrPayloadTooLarge, "")

	// Calls the device can't see or may not change.
	transcribeErr(t, "not a call id", env.putTranscribe(pixelTok, "not-a-call", `{"enabled":false}`), http.StatusNotFound, contract.ErrNotFound, "")
	transcribeErr(t, "unknown call", env.putTranscribe(pixelTok, contract.NewCallID(), `{"enabled":false}`), http.StatusNotFound, contract.ErrNotFound, "")
	transcribeErr(t, "never rung", env.putTranscribe(tablet.Credentials.APIToken, id, `{"enabled":false}`), http.StatusNotFound, contract.ErrNotFound, "")
	if v, _ := env.eng.GetCall(pixel.Device.DeviceID, id); v.Version != 1 || !v.Transcribe {
		t.Fatalf("a refused request changed the call: %+v", v)
	}

	// The fixture's request from a phone it rings for: a change.
	fixture, err := os.ReadFile("../../api/fixtures/transcribe_request.json")
	if err != nil {
		t.Fatal(err)
	}
	v := transcribeOK(t, env.putTranscribe(iosTok, id, string(fixture)))
	if v.CallID != id || v.Transcribe || v.Version != 2 || v.Device != contract.DeviceRinging || v.State != contract.StateRinging {
		t.Fatalf("after off: %+v", v)
	}
	for who, hub := range map[string]<-chan engine.SSEEvent{"pixel": pixelHub, "iphone": iosHub} {
		if ev := hubCallEvent(t, hub); ev.CallID != id || ev.Version != 2 || ev.Transcribe {
			t.Fatalf("%s: call event %+v", who, ev)
		}
	}
	// The same value: 200, unchanged, no event.
	if v := transcribeOK(t, env.putTranscribe(pixelTok, id, `{"enabled":false}`)); v.Version != 2 || v.Transcribe {
		t.Fatalf("repeat: %+v", v)
	}
	select {
	case ev := <-pixelHub:
		t.Fatalf("an unchanged value sent %s %s", ev.Type, ev.Data)
	case <-time.After(30 * time.Millisecond):
	}

	// The Pixel answers and joins: connected, not recorded.
	ctx := context.Background()
	ans, apiErr := env.eng.AnswerCall(ctx, pixel.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	env.eng.HandleARIEvent(ctx, ari.Event{
		Type: "StasisStart", Application: contract.StasisApp, Args: []string{"join"},
		Channel: &ari.Channel{ID: fmt.Sprintf("dev-%d", env.seq), Name: "PJSIP/" + contract.SIPUsername(pixel.Device.DeviceID) + "-0002",
			Dialplan: ari.DialplanCEP{Context: "from-mobile", Exten: ans.Join.Extension}},
	})
	transcribeErr(t, "answered elsewhere", env.putTranscribe(iosTok, id, `{"enabled":true}`), http.StatusNotFound, contract.ErrNotFound, "")
	if v := transcribeOK(t, env.putTranscribe(pixelTok, id, `{"enabled":false}`)); v.State != contract.StateConnected || v.Transcribe {
		t.Fatalf("connected, off: %+v", v)
	}

	// On while connected: recorded from now; then locked.
	drain(pixelHub)
	before, _ := env.eng.GetCall(pixel.Device.DeviceID, id)
	v = transcribeOK(t, env.putTranscribe(pixelTok, id, `{"enabled":true}`))
	if !v.Transcribe || v.Version != before.Version+1 || v.Device != contract.DeviceAnswered {
		t.Fatalf("on while connected: %+v", v)
	}
	if ev := hubCallEvent(t, pixelHub); !ev.Transcribe || ev.Version != v.Version {
		t.Fatalf("call event %+v", ev)
	}
	if snoops := rec.snoopsOf(t, id); len(snoops) != 2 {
		t.Fatalf("snoops %+v", snoops)
	}
	res := env.putTranscribe(pixelTok, id, `{"enabled":false}`)
	if res.code != http.StatusConflict || strings.TrimSpace(string(res.body)) != compactFixture(t, "error_transcribe_locked.json") {
		t.Fatalf("off while recorded: %d %s", res.code, res.body)
	}
	if v := transcribeOK(t, env.putTranscribe(pixelTok, id, `{"enabled":true}`)); v.Version != before.Version+1 {
		t.Fatalf("repeat on: %+v", v)
	}

	// Ended.
	env.channelGone(trunk)
	transcribeErr(t, "ended", env.putTranscribe(pixelTok, id, `{"enabled":true}`), http.StatusConflict, contract.ErrCallEnded, "")
}
