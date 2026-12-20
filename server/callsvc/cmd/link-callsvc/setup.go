package main

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"slices"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/setuppage"
)

// The setup page (internal/setuppage) listens on plain HTTP so a new phone's
// browser opens it without a certificate warning.
const (
	setupListenEnv     = "LINK_SETUP_LISTEN"
	defaultSetupListen = ":80"
)

// setupStatus is what the setup page says about the line: calls need
// Asterisk and the Pixel's registration, texts the Pixel's SMS route, and
// neither works while the Gateway has no mobile service.
func setupStatus(h contract.AdminHealthResponse, mode contract.PairingMode) setuppage.Status {
	noService := slices.Contains(h.LineIssues, contract.LineGatewayNoService)
	return setuppage.Status{
		CallsReady: h.ARIConnected && h.TrunkRegistered && !noService,
		TextsReady: h.SMSStatus == contract.SMSAvailabilityReady && !noService &&
			!slices.Contains(h.LineIssues, contract.LineSMSUnavailable),
		Pairing: mode,
	}
}

// serveSetupPage starts the setup page on addr ("off" turns it off) and
// returns the function that stops it. The page is a convenience: when it
// can't start, calls and texts carry on and the log says why.
func serveSetupPage(addr string, cfg setuppage.Config, logger *slog.Logger) (stop func()) {
	addr = strings.TrimSpace(addr)
	if addr == "" || addr == "off" {
		logger.Info("setup page off")
		return func() {}
	}
	handler, err := setuppage.New(cfg)
	if err != nil {
		logger.Warn("setup page not started", "error", err)
		return func() {}
	}
	lis, err := net.Listen("tcp", addr)
	if err != nil {
		logger.Warn("setup page not started", "addr", addr, "error", err)
		return func() {}
	}
	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	go func() {
		logger.Info("setup page listening", "addr", lis.Addr().String())
		if err := srv.Serve(lis); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Warn("setup page stopped", "error", err)
		}
	}()
	return func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	}
}
