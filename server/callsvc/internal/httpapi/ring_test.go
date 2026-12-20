package httpapi

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func readAPIFixture(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "..", "api", "fixtures", name))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func callPath(pattern string, id contract.CallID) string {
	return strings.Replace(pattern, "{call_id}", string(id), 1)
}

// TestRingBodiesHTTP: answer and decline take no body, {} or {"ring": n}
// (contract.RingRequest), strictly decoded. A ring below 1 is 422 on
// ring; one that isn't the call's ring now is 409 invalid_call_state, as
// in error_stale_ring.json, and changes nothing; the call's own ring and
// no ring work as before rings.
func TestRingBodiesHTTP(t *testing.T) {
	eng, devH, tok, _ := setupAssistantHTTP(t, false)
	const ip = "10.42.0.55:1234"
	id := ringCall(t, eng, "trunk-ring")
	answer, decline := callPath(contract.PathCallAnswer, id), callPath(contract.PathCallDecline, id)

	for _, path := range []string{answer, decline} {
		for _, c := range []struct {
			body  string
			code  int
			ecode contract.ErrorCode
			field string
		}{
			{`[]`, 400, contract.ErrBadRequest, ""},
			{`null`, 400, contract.ErrBadRequest, ""},
			{`{"ring": "1"}`, 400, contract.ErrBadRequest, ""},
			{`{"ring": 1.5}`, 400, contract.ErrBadRequest, ""},
			{`{"ring": 1, "first_name": "Jan"}`, 400, contract.ErrBadRequest, ""},
			{`{"ring": 1} {}`, 400, contract.ErrBadRequest, ""},
			// encoding/json matches names without regard to case: a
			// second "Ring" must not erase the ring and skip its check.
			{`{"ring": 2, "Ring": null}`, 400, contract.ErrBadRequest, ""},
			{`{"Ring": null, "ring": 2}`, 400, contract.ErrBadRequest, ""},
			{`{"ring": 2, "ring": 1}`, 400, contract.ErrBadRequest, ""},
			{`{"ring": 0}`, 422, contract.ErrInvalidField, contract.RingField},
			{`{"ring": -1}`, 422, contract.ErrInvalidField, contract.RingField},
			{`{"ring": 2}`, 409, contract.ErrInvalidCallState, ""},
		} {
			rec := doReq(devH, http.MethodPost, path, ip, tok[0], c.body)
			eb := errorBody(t, rec.Body.Bytes())
			if rec.Code != c.code || eb.Code != c.ecode || eb.Field != c.field {
				t.Errorf("%s %q: %d %s", path, c.body, rec.Code, rec.Body.String())
			}
		}
	}
	// Nothing changed: both phones still ring, at the first version.
	for i := range tok {
		rec := doReq(devH, http.MethodGet, callPath(contract.PathCall, id), ip, tok[i], nil)
		var v contract.CallView
		if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &v) != nil || v.Device != contract.DeviceRinging ||
			v.Version != 1 || v.Ring != contract.FirstRing {
			t.Fatalf("phone %d after refused requests: %s", i, rec.Body.String())
		}
	}

	// The fixtures: answer_request.json names ring 2, the put-through's,
	// so for this first ring it is refused as in error_stale_ring.json.
	rec := doReq(devH, http.MethodPost, answer, ip, tok[1], readAPIFixture(t, "answer_request.json"))
	var want contract.ErrorResponse
	if err := json.Unmarshal([]byte(readAPIFixture(t, "error_stale_ring.json")), &want); err != nil {
		t.Fatal(err)
	}
	if eb := errorBody(t, rec.Body.Bytes()); rec.Code != http.StatusConflict || eb != want.Error {
		t.Fatalf("stale answer: %d %s", rec.Code, rec.Body.String())
	}
	// decline_request.json names ring 1: this ring.
	rec = doReq(devH, http.MethodPost, decline, ip, tok[0], readAPIFixture(t, "decline_request.json"))
	var dr contract.DeclineResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &dr) != nil || dr.Call.Device != contract.DeviceDeclined ||
		dr.Call.Ring != contract.FirstRing {
		t.Fatalf("decline: %d %s", rec.Code, rec.Body.String())
	}
	// No body: as before rings.
	rec = doReq(devH, http.MethodPost, answer, ip, tok[1], nil)
	var ar contract.AnswerResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &ar) != nil || ar.Join == nil || ar.Call.Ring != contract.FirstRing {
		t.Fatalf("answer without a body: %d %s", rec.Code, rec.Body.String())
	}
	// {} and the call's own ring: the winner's repeat.
	for _, body := range []string{`{}`, `{"ring": 1}`, ` {"ring": null} `} {
		rec = doReq(devH, http.MethodPost, answer, ip, tok[1], body)
		var again contract.AnswerResponse
		if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &again) != nil || again.Join == nil ||
			again.Join.Extension != ar.Join.Extension {
			t.Fatalf("repeat %q: %d %s", body, rec.Code, rec.Body.String())
		}
	}
	// Hangup's body is still ignored.
	if rec := doReq(devH, http.MethodPost, callPath(contract.PathCallHangup, id), ip, tok[1], `{"anything": true}`); rec.Code != http.StatusOK {
		t.Fatalf("hangup: %d %s", rec.Code, rec.Body.String())
	}
}

// TestRingAssistantHTTP: the assistant's body takes ring too. A ring
// below 1 is 422 on ring, another ring 409 invalid_call_state before the
// assistant's own checks, and the call's own ring sends the call.
func TestRingAssistantHTTP(t *testing.T) {
	const ip = "10.42.0.55:1234"
	// Without an assistant: the ring is checked first, then 503.
	eng, devH, tok, _ := setupAssistantHTTP(t, false)
	path := assistantPath(ringCall(t, eng, "trunk-ra0"))
	for _, c := range []struct {
		body  string
		code  int
		ecode contract.ErrorCode
		field string
	}{
		{`{"ring": 0}`, 422, contract.ErrInvalidField, contract.RingField},
		{`{"first_name": "Jan", "ring": "1"}`, 400, contract.ErrBadRequest, ""},
		{`{"ring": 2, "Ring": null}`, 400, contract.ErrBadRequest, ""},
		{`{"first_name": "Jan", "First_Name": "Piet", "ring": 1}`, 400, contract.ErrBadRequest, ""},
		{`{"ring": 2}`, 409, contract.ErrInvalidCallState, ""},
		{`{"ring": 1}`, 503, contract.ErrAssistantUnavailable, ""},
	} {
		rec := doReq(devH, http.MethodPost, path, ip, tok[0], c.body)
		eb := errorBody(t, rec.Body.Bytes())
		if rec.Code != c.code || eb.Code != c.ecode || eb.Field != c.field || strings.Contains(eb.Message, "Jan") {
			t.Errorf("%q: %d %s", c.body, rec.Code, rec.Body.String())
		}
	}

	// With one: the fixture's body (ring 1) sends the call.
	eng, devH, tok, held := setupAssistantHTTP(t, true)
	id := ringCall(t, eng, "trunk-ra1")
	rec := doReq(devH, http.MethodPost, assistantPath(id), ip, tok[0], readAPIFixture(t, "assistant_request_ring.json"))
	var resp contract.AssistantResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &resp) != nil || resp.Call.Device != contract.DeviceAssistant ||
		resp.Call.Ring != contract.FirstRing {
		t.Fatalf("send: %d %s", rec.Code, rec.Body.String())
	}
	if cc := <-held.calls; cc.ContactName != "Jan" || !cc.SentByOwner {
		t.Fatalf("prompt context %+v", cc)
	}
	// Another ring, even for a call with the assistant: refused, and the
	// view hasn't moved.
	rec = doReq(devH, http.MethodPost, assistantPath(id), ip, tok[1], `{"ring": 2}`)
	if eb := errorBody(t, rec.Body.Bytes()); rec.Code != http.StatusConflict || eb.Code != contract.ErrInvalidCallState {
		t.Fatalf("stale send: %d %s", rec.Code, rec.Body.String())
	}
	rec = doReq(devH, http.MethodPost, assistantPath(id), ip, tok[1], `{"ring": 1}`)
	var again contract.AssistantResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &again) != nil || again.Call.Version != resp.Call.Version {
		t.Fatalf("repeat with the ring: %d %s", rec.Code, rec.Body.String())
	}
}
