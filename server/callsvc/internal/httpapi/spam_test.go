package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// pixelLine is the Pixel route with one fixed line.
type pixelLine struct{}

func (pixelLine) VoiceHealthy() bool { return true }
func (pixelLine) Account() string    { return "pixel-" + strings.Repeat("b", 32) }
func (p pixelLine) Admit() (gateway.Line, bool) {
	return gateway.Line{Account: p.Account(), Local: "192.168.10.2:5061", Peer: "192.168.10.5:32000", Contact: "one"}, true
}
func (pixelLine) Alive(gateway.Line) bool                       { return true }
func (pixelLine) TrunkRegistered(context.Context) (bool, error) { return true, nil }

// TestSuspectedSpamHTTP: a Pixel call the Gateway labels goes to the
// assistant: GET /v1/calls/{call_id} shows suspected_spam with device
// assistant, a phone's own POST .../assistant is a 200 with that view,
// answer is refused while it connects, and the history entry keeps the
// label. A call without the label never sends the field.
func TestSuspectedSpamHTTP(t *testing.T) {
	const (
		ip      = "10.42.0.55:1234"
		labeled = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
		plain   = "6f1c2d3e-4a5b-4c6d-8e7f-9a0b1c2d3e4f"
	)
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	held := heldAssistant{calls: make(chan receptionist.CallContext, 4)}
	// Each channel's SIP Call-ID, as the dialplan's LINK_SIP_CALLID sends
	// it with the StasisStart.
	ids := map[string]string{"in-1": labeled, "in-2": plain}
	eng := engine.New(engine.Config{Version: "test", APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43),
		Mobile: pixelLine{}, Assistant: held, Media: noopMedia{}},
		fs, st, noopARI{}, []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(eng.Close)
	devH, err := NewDeviceHandler(eng)
	if err != nil {
		t.Fatal(err)
	}
	code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Phone"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	enr, apiErr := eng.Enroll(context.Background(), "10.42.0.55", contract.EnrollRequest{Code: code.Code, Platform: contract.PlatformAndroid,
		DeviceName: "Phone", AppVersion: "0.1.0", Push: &contract.PushRegistration{Provider: contract.PushFCM, Token: "fcm-token-1"}})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	tok := enr.Credentials.APIToken

	ring := func(trunk string) contract.CallID {
		t.Helper()
		line, _ := pixelLine{}.Admit()
		eng.HandleARIEvent(context.Background(), ari.Event{Type: "StasisStart", Args: []string{"pixel"}, Channel: &ari.Channel{
			ID: trunk, Name: "PJSIP/" + line.Account + "-00000001", Dialplan: ari.DialplanCEP{Context: "from-link-gateway", Exten: voice.IncomingTarget},
			ChannelVars: map[string]string{"LINK_PEER": line.Peer, "LINK_LOCAL": line.Local, "LINK_CALLER": "+31687654321", "LINK_CALLER_COUNT": "1",
				"LINK_SIP_CALLID": ids[trunk]}}})
		for _, c := range eng.AdminListCalls().Calls {
			if c.State == contract.StateRinging {
				return c.CallID
			}
		}
		t.Fatal("no ringing call")
		return ""
	}
	callPath := func(id contract.CallID, p string) string { return strings.Replace(p, "{call_id}", string(id), 1) }
	get := func(id contract.CallID) (contract.CallView, string) {
		t.Helper()
		rec := doReq(devH, http.MethodGet, callPath(id, contract.PathCall), ip, tok, nil)
		var v contract.CallView
		if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &v) != nil || v.Validate() != nil {
			t.Fatalf("GET call: %d %s", rec.Code, rec.Body)
		}
		return v, rec.Body.String()
	}
	hangUp := func(trunk string) {
		eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: trunk}, Cause: 16})
	}

	id := ring("in-1")
	// The Call-ID came with the StasisStart: the label names the call at once.
	eng.SuspectedSpam(labeled)
	v, raw := get(id)
	if !v.SuspectedSpam || v.State != contract.StateRinging || v.Device != contract.DeviceAssistant || !strings.Contains(raw, `"suspected_spam":true`) {
		t.Fatalf("labelled call %s", raw)
	}
	select {
	case cc := <-held.calls:
		if cc.SentByOwner || cc.ContactName != "" {
			t.Fatalf("prompt context %+v", cc)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("the assistant never started")
	}
	rec := doReq(devH, http.MethodPost, callPath(id, contract.PathCallAssistant), ip, tok, `{}`)
	var sent contract.AssistantResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &sent) != nil || !sent.Call.SuspectedSpam {
		t.Fatalf("a phone's send afterwards: %d %s", rec.Code, rec.Body)
	}
	if rec := doReq(devH, http.MethodPost, callPath(id, contract.PathCallAnswer), ip, tok, nil); rec.Code != http.StatusConflict ||
		errorBody(t, rec.Body.Bytes()).Code != contract.ErrInvalidCallState {
		t.Fatalf("answer while it connects: %d %s", rec.Code, rec.Body)
	}
	hangUp("in-1")

	id2 := ring("in-2")
	if _, raw := get(id2); strings.Contains(raw, "suspected_spam") {
		t.Fatalf("a call without the label: %s", raw)
	}
	hangUp("in-2")

	rec = doReq(devH, http.MethodGet, contract.PathHistory, ip, tok, nil)
	var hist contract.HistoryResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &hist) != nil || len(hist.Entries) != 2 {
		t.Fatalf("history: %d %s", rec.Code, rec.Body)
	}
	for _, h := range hist.Entries {
		if h.SuspectedSpam != (h.CallID == id) {
			t.Fatalf("history entry %+v", h)
		}
	}
	if strings.Count(rec.Body.String(), "suspected_spam") != 1 || strings.Contains(rec.Body.String(), labeled) {
		t.Fatalf("history body %s", rec.Body)
	}
}
