package main

import (
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/setuppage"
)

func TestSetupStatus(t *testing.T) {
	healthy := contract.AdminHealthResponse{ARIConnected: true, TrunkRegistered: true, SMSStatus: contract.SMSAvailabilityReady}
	for name, tc := range map[string]struct {
		edit         func(*contract.AdminHealthResponse)
		calls, texts bool
	}{
		"ready":       {func(*contract.AdminHealthResponse) {}, true, true},
		"no asterisk": {func(h *contract.AdminHealthResponse) { h.ARIConnected = false }, false, true},
		"pixel away":  {func(h *contract.AdminHealthResponse) { h.TrunkRegistered = false }, false, true},
		"texts down":  {func(h *contract.AdminHealthResponse) { h.SMSStatus = contract.SMSAvailabilityUnavailable }, true, false},
		"texts line issue": {func(h *contract.AdminHealthResponse) {
			h.LineIssues = []contract.LineIssue{contract.LineSMSUnavailable}
		}, true, false},
		"no service": {func(h *contract.AdminHealthResponse) {
			h.LineIssues = []contract.LineIssue{contract.LineGatewayNoService}
		}, false, false},
	} {
		h := healthy
		tc.edit(&h)
		got := setupStatus(h, contract.PairingJoin)
		if got.CallsReady != tc.calls || got.TextsReady != tc.texts || got.Pairing != contract.PairingJoin {
			t.Errorf("%s: %+v", name, got)
		}
	}
}

func TestServeSetupPage(t *testing.T) {
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	cfg := setuppage.Config{Status: func() setuppage.Status { return setuppage.Status{} }}
	// Off, or an address it can't use: nothing starts, and serve carries on.
	serveSetupPage("off", cfg, logger)()
	serveSetupPage("not an address", cfg, logger)()
}

func TestSetupPageAnswers(t *testing.T) {
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	cfg := setuppage.Config{Status: func() setuppage.Status { return setuppage.Status{CallsReady: true, TextsReady: true} }}
	// Find a free port, then serve on it.
	lis := freePort(t)
	stop := serveSetupPage(lis, cfg, logger)
	defer stop()
	resp, err := http.Get("http://" + lis + "/")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), "Calls and texts ready") {
		t.Fatalf("status %d: %s", resp.StatusCode, body)
	}
}

func freePort(t *testing.T) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	_ = l.Close()
	return addr
}
