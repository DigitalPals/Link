package httpapi

import (
	"net/http"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// GatewayRemote is remote control of the paired Link Gateway (section
// 4.10). A Gateway (WithGateway) without it, or none, answers commands 503
// gateway_unavailable, logs 404 gateway_logs_none and timing with no calls.
type GatewayRemote interface {
	Command(contract.GatewayCommandRequest) (contract.GatewayCommand, contract.ErrorCode)
	Logs() (contract.GatewayLogs, contract.ErrorCode)
	Timing() contract.GatewayTiming
}

func (s *deviceServer) gatewayRemote() GatewayRemote {
	remote, _ := s.gateway.(GatewayRemote)
	return remote
}

// routeGatewayRemote serves POST /v1/gateway/commands and GET
// /v1/gateway/logs and /v1/gateway/timing. Owner only, like the rest of
// /v1/gateway, from any allowed network.
func (s *deviceServer) routeGatewayRemote(w http.ResponseWriter, r *http.Request, sourceIP, path string) {
	method := http.MethodGet
	if path == contract.PathGatewayCommands {
		method = http.MethodPost
	}
	if r.Method != method {
		writeMethodNotAllowed(w, method)
		return
	}
	switch path {
	case contract.PathGatewayCommands:
		s.withAuth(w, r, sourceIP, s.handleGatewayCommand)
	case contract.PathGatewayLogs:
		s.withAuth(w, r, sourceIP, s.handleGatewayLogs)
	default:
		s.withAuth(w, r, sourceIP, s.handleGatewayTiming)
	}
}

// handleGatewayCommand is POST /v1/gateway/commands. The engine learns
// which phone asked, for the command's activity event once it finishes;
// the Gateway never hears it.
func (s *deviceServer) handleGatewayCommand(w http.ResponseWriter, r *http.Request, devID contract.DeviceID) {
	var req contract.GatewayCommandRequest
	if !decodeStrictJSON(w, r, &req) {
		return
	}
	if fe := req.Validate(); fe != nil {
		writeError(w, fe.Code, "kind must be restart, reconnect, check_update, send_logs, test_call or test_text", fe.Field, 0)
		return
	}
	remote := s.gatewayRemote()
	if remote == nil {
		writeError(w, contract.ErrGatewayUnavailable, "Link runs no Gateway listener", "", 0)
		return
	}
	view, code := remote.Command(req)
	if code != "" {
		writeError(w, code, gatewayRemoteMessage(code), "", 0)
		return
	}
	s.eng.GatewayCommandRequested(view.ID, devID)
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusAccepted, view)
}

func (s *deviceServer) handleGatewayLogs(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	remote := s.gatewayRemote()
	if remote == nil {
		writeError(w, contract.ErrGatewayLogsNone, gatewayRemoteMessage(contract.ErrGatewayLogsNone), "", 0)
		return
	}
	logs, code := remote.Logs()
	if code != "" {
		writeError(w, code, gatewayRemoteMessage(code), "", 0)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, logs)
}

func (s *deviceServer) handleGatewayTiming(w http.ResponseWriter, _ *http.Request, _ contract.DeviceID) {
	timing := contract.GatewayTiming{Calls: []contract.GatewayCallTiming{}}
	if remote := s.gatewayRemote(); remote != nil {
		timing = remote.Timing()
	}
	writeJSON(w, http.StatusOK, timing)
}

func gatewayRemoteMessage(code contract.ErrorCode) string {
	switch code {
	case contract.ErrGatewayOffline:
		return "the Gateway hasn't reported in the last 30 seconds"
	case contract.ErrGatewayBusy:
		return "a command is still open, or a call or test is on the line"
	case contract.ErrGatewayCallsOff:
		return "calls through the Gateway aren't working now"
	case contract.ErrGatewaySMSOff:
		return "texts through the Gateway aren't working now"
	case contract.ErrGatewayCommandUnsupported:
		return "this Gateway can't do that"
	case contract.ErrGatewayNumberUnknown:
		return "Link isn't told the line's own number"
	case contract.ErrGatewayLogsNone:
		return "the Gateway hasn't sent its logs"
	}
	return gatewayMessage(code)
}
