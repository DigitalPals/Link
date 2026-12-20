package httpapi

import (
	"net/http"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// fakeRemote is a fakeGateway with remote control.
type fakeRemote struct {
	*fakeGateway
	commands []contract.GatewayCommandRequest
	view     contract.GatewayCommand
	code     contract.ErrorCode
	logs     contract.GatewayLogs
	timing   contract.GatewayTiming
}

func (f *fakeRemote) Command(req contract.GatewayCommandRequest) (contract.GatewayCommand, contract.ErrorCode) {
	f.commands = append(f.commands, req)
	if f.code != "" {
		return contract.GatewayCommand{}, f.code
	}
	return f.view, ""
}

func (f *fakeRemote) Logs() (contract.GatewayLogs, contract.ErrorCode) {
	if f.logs.Lines == nil {
		return contract.GatewayLogs{}, contract.ErrGatewayLogsNone
	}
	return f.logs, ""
}

func (f *fakeRemote) Timing() contract.GatewayTiming { return f.timing }

// Remote control: owner only, from any allowed network (Tailscale too),
// strict bodies, the slot's answers unchanged, and its codes with their
// statuses. A Gateway without remote control, or none, answers each in its
// own way.
func TestGatewayRemoteEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("Pixel 9", contract.PlatformAndroid, false).Credentials.APIToken
	gw := &fakeRemote{fakeGateway: &fakeGateway{},
		view:   gatewayFixture[contract.GatewayCommand](t, "gateway_command_response.json"),
		timing: gatewayFixture[contract.GatewayTiming](t, "gateway_timing_response.json")}
	h, err := NewDeviceHandler(env.eng, WithGateway(gw))
	if err != nil {
		t.Fatal(err)
	}
	request := gatewayFixture[contract.GatewayCommandRequest](t, "gateway_command_request.json")
	for _, addr := range []string{lanAddr, "100.64.10.2:1234"} {
		rec := doReq(h, http.MethodPost, contract.PathGatewayCommands, addr, tok, request)
		if rec.Code != http.StatusAccepted || rec.Header().Get("Cache-Control") != "no-store" ||
			!sameJSON(strictBody[contract.GatewayCommand](t, rec.Body.Bytes()), gw.view) {
			t.Fatalf("POST from %s: %d %s", addr, rec.Code, rec.Body)
		}
	}
	for _, body := range []string{`{}`, `{"kind":"reboot"}`, `{"kind":"restart","id":"x"}`, `{"kind":1}`} {
		rec := doReq(h, http.MethodPost, contract.PathGatewayCommands, lanAddr, tok, body)
		if rec.Code != http.StatusBadRequest && rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("%s: %d", body, rec.Code)
		}
	}
	if len(gw.commands) != 2 {
		t.Fatal("a bad request reached the slot")
	}
	// The engine knows who asked: the command's activity event names the
	// phone once it finishes.
	finished := gw.view
	at := finished.RequestedAt.Add(5 * time.Second)
	finished.State, finished.Outcome, finished.AnswerMs, finished.RoundTripMs, finished.FinishedAt =
		contract.GatewayCommandDone, contract.GatewayOutcomeAnswered, nil, nil, &at
	env.eng.GatewayCommandFinished(finished)
	if page := env.eng.Activity(contract.ActivityQuery{Limit: 1}); len(page.Events) != 1 ||
		page.Events[0].Kind != contract.ActivityGatewayCommand || page.Events[0].Command != contract.GatewayCommandTestCall ||
		page.Events[0].Outcome != contract.ActivityOutcome(contract.GatewayOutcomeAnswered) || page.Events[0].By != "Pixel 9" {
		t.Fatalf("activity %+v", page.Events)
	}
	for code, status := range map[contract.ErrorCode]int{
		contract.ErrGatewayOffline: 409, contract.ErrGatewayBusy: 409, contract.ErrGatewayCallsOff: 409, contract.ErrGatewaySMSOff: 409,
		contract.ErrGatewayCommandUnsupported: 422, contract.ErrGatewayNumberUnknown: 422, contract.ErrGatewayNotPaired: 409,
		contract.ErrGatewayUnavailable: 503,
	} {
		gw.code = code
		rec := doReq(h, http.MethodPost, contract.PathGatewayCommands, lanAddr, tok, request)
		gatewayError(t, rec, rec.Body.Bytes(), status, code)
	}

	rec := doReq(h, http.MethodGet, contract.PathGatewayLogs, lanAddr, tok, nil)
	gatewayError(t, rec, rec.Body.Bytes(), http.StatusNotFound, contract.ErrGatewayLogsNone)
	gw.logs = gatewayFixture[contract.GatewayLogs](t, "gateway_logs_response.json")
	rec = doReq(h, http.MethodGet, contract.PathGatewayLogs, "100.64.10.2:1234", tok, nil)
	if rec.Code != http.StatusOK || rec.Header().Get("Cache-Control") != "no-store" ||
		!sameJSON(strictBody[contract.GatewayLogs](t, rec.Body.Bytes()), gw.logs) {
		t.Fatalf("logs: %d %s", rec.Code, rec.Body)
	}
	rec = doReq(h, http.MethodGet, contract.PathGatewayTiming, lanAddr, tok, nil)
	if rec.Code != http.StatusOK || !sameJSON(strictBody[contract.GatewayTiming](t, rec.Body.Bytes()), gw.timing) {
		t.Fatalf("timing: %d %s", rec.Code, rec.Body)
	}

	for _, m := range []struct{ method, path string }{
		{http.MethodGet, contract.PathGatewayCommands}, {http.MethodPut, contract.PathGatewayCommands},
		{http.MethodPost, contract.PathGatewayLogs}, {http.MethodDelete, contract.PathGatewayTiming},
	} {
		if rec := doReq(h, m.method, m.path, lanAddr, tok, nil); rec.Code != http.StatusMethodNotAllowed {
			t.Fatalf("%s %s: %d", m.method, m.path, rec.Code)
		}
	}
	for _, path := range []string{contract.PathGatewayCommands, contract.PathGatewayLogs, contract.PathGatewayTiming} {
		method := http.MethodGet
		if path == contract.PathGatewayCommands {
			method = http.MethodPost
		}
		if rec := doReq(h, method, path, lanAddr, "", request); rec.Code != http.StatusUnauthorized {
			t.Fatalf("%s without a token: %d", path, rec.Code)
		}
	}

	// A Gateway without remote control, and no Gateway at all.
	plain, err := NewDeviceHandler(env.eng, WithGateway(&fakeGateway{}))
	if err != nil {
		t.Fatal(err)
	}
	for _, h := range []http.Handler{plain, env.devH} {
		rec := doReq(h, http.MethodPost, contract.PathGatewayCommands, lanAddr, tok, request)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusServiceUnavailable, contract.ErrGatewayUnavailable)
		rec = doReq(h, http.MethodGet, contract.PathGatewayLogs, lanAddr, tok, nil)
		gatewayError(t, rec, rec.Body.Bytes(), http.StatusNotFound, contract.ErrGatewayLogsNone)
		rec = doReq(h, http.MethodGet, contract.PathGatewayTiming, lanAddr, tok, nil)
		if timing := strictBody[contract.GatewayTiming](t, rec.Body.Bytes()); rec.Code != http.StatusOK || timing.Calls == nil || len(timing.Calls) != 0 {
			t.Fatalf("timing without remote control: %d %s", rec.Code, rec.Body)
		}
	}
}
