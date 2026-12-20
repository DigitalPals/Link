package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestRetiredFlagsRejectedAndStagedTransportAllowedWithoutVoiceRoute(t *testing.T) {
	// Removed FRITZ!Box flags and non-existent WhatsApp override flags are rejected.
	for _, flagArg := range []string{
		"--fritz-dial-mode=national",
		"--line-number=+31612345678",
		"--fritz-sms-config=/tmp/sms.json",
		"--whatsapp-bridge-socket=/tmp/override.sock",
	} {
		err := runServeContext(context.Background(), []string{flagArg})
		if err == nil || !strings.Contains(err.Error(), "flag provided but not defined") {
			t.Fatalf("%s: got %v, want unknown flag error", flagArg, err)
		}
	}

	// Without --voice-route=pixel, a staged gateway_transport.conf does not block
	// SMS-only or pairing-only startup (stops later at missing ARI credentials).
	astDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(astDir, "gateway_transport.conf"), []byte("[link-gateway-tls]\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	origAst := gatewayAsteriskDir
	gatewayAsteriskDir = astDir
	t.Cleanup(func() { gatewayAsteriskDir = origAst })

	dir := t.TempDir()
	err := runServeContext(context.Background(), []string{
		"--state-dir=" + dir,
		"--ari-secret-file=" + filepath.Join(dir, "missing-ari.json"),
	})
	if err == nil || !strings.Contains(err.Error(), "read ARI credentials") {
		t.Fatalf("expected startup to proceed to ARI credentials without --voice-route=pixel, got %v", err)
	}
}

func TestServeWiresWhatsAppBridgeAndLoopWithoutNewFlags(t *testing.T) {
	if whatsAppBridgeSocket != contract.WhatsAppBridgeSocket {
		t.Fatalf("default bridge socket = %q, want %q", whatsAppBridgeSocket, contract.WhatsAppBridgeSocket)
	}

	dir := t.TempDir()
	waSock := filepath.Join(dir, "wa-bridge.sock")
	waLis, err := net.Listen("unix", waSock)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Second)
	linked := now.Add(-time.Hour)
	waStatus := contract.WhatsAppStatus{
		State:           contract.WhatsAppConnected,
		ReadReceipts:    true,
		Account:         &contract.WhatsAppAccount{NumberRedacted: contract.RedactNumber("+31612345678"), LinkedAt: linked, ShownAs: "Link server"},
		LastConnectedAt: &now,
		HistorySince:    &linked,
		Limits:          contract.DefaultWhatsAppLimits,
	}
	cur := contract.WhatsAppChangesCursor{Epoch: "3f9a1c0e7b2d4a68", Seq: 1}.String()
	var changesPolled atomic.Int32
	waSrv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case contract.BridgeOpStatus.Path():
			_ = json.NewEncoder(w).Encode(waStatus)
		case contract.BridgeOpChanges.Path():
			if changesPolled.Add(1) == 1 {
				_ = json.NewEncoder(w).Encode(contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur,
					},
					Notify: []contract.WhatsAppMessageID{},
					Status: waStatus,
					Typing: []contract.WhatsAppTypingEvent{},
					Live:   1,
				})
				return
			}
			<-r.Context().Done()
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})}
	go func() { _ = waSrv.Serve(waLis) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		_ = waSrv.Shutdown(ctx)
		_ = waLis.Close()
	})

	origSock := whatsAppBridgeSocket
	whatsAppBridgeSocket = waSock
	t.Cleanup(func() { whatsAppBridgeSocket = origSock })

	// Minimal fake ARI server so runServeContext boots cleanly offline.
	ariSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer ariSrv.Close()
	ariFile := filepath.Join(dir, "ari.json")
	ariJSON, _ := json.Marshal(ariSecrets{URL: ariSrv.URL, Username: "u", Password: "p"})
	if err := os.WriteFile(ariFile, ariJSON, 0o600); err != nil {
		t.Fatal(err)
	}

	probeLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	listenAddr := probeLn.Addr().String()
	_ = probeLn.Close()

	adminSock := filepath.Join(dir, "admin.sock")
	ctx, cancel := context.WithCancel(context.Background())
	serveDone := make(chan error, 1)
	var stopOnce func() error
	var stopErr error
	var stopped bool
	stopOnce = func() error {
		if !stopped {
			stopped = true
			cancel()
			stopErr = <-serveDone
		}
		return stopErr
	}
	go func() {
		serveDone <- runServeContext(ctx, []string{
			"--listen=" + listenAddr,
			"--api-base-url=https://" + listenAddr,
			"--setup-listen=off",
			"--admin-socket=" + adminSock,
			"--state-dir=" + filepath.Join(dir, "state"),
			"--ari-secret-file=" + ariFile,
			"--sip-endpoints-file=",
			"--apns-config=" + filepath.Join(dir, "no-apns.json"),
			"--fcm-service-account=" + filepath.Join(dir, "no-fcm.json"),
			"--openai-key-file=" + filepath.Join(dir, "no-openai.key"),
		})
	}()
	t.Cleanup(func() { _ = stopOnce() })

	httpsCli := &http.Client{
		Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}},
		Timeout:   2 * time.Second,
	}
	baseURL := "https://" + listenAddr

	// Wait until the daemon's HTTPS listener and admin Unix socket are ready.
	readyDeadline := time.Now().Add(5 * time.Second)
	for {
		if _, err := os.Stat(adminSock); err == nil {
			if resp, err := httpsCli.Get(baseURL + contract.PathHealth); err == nil {
				_ = resp.Body.Close()
				if resp.StatusCode == http.StatusOK {
					break
				}
			}
		}
		if time.Now().After(readyDeadline) {
			t.Fatal("daemon did not become ready")
		}
		time.Sleep(20 * time.Millisecond)
	}

	// Enroll one device through the real admin socket + HTTPS device listener.
	adminCli := &http.Client{
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
				return (&net.Dialer{}).DialContext(ctx, "unix", adminSock)
			},
		},
		Timeout: 2 * time.Second,
	}
	codeBody, _ := json.Marshal(contract.CreateEnrollmentCodeRequest{DeviceName: "Daemon Phone"})
	codeResp, err := adminCli.Post("http://unix"+contract.PathAdminEnrollmentCodes, "application/json", bytes.NewReader(codeBody))
	if err != nil || codeResp.StatusCode != http.StatusCreated {
		t.Fatalf("admin enroll code: resp=%v err=%v", codeResp, err)
	}
	var code contract.CreateEnrollmentCodeResponse
	_ = json.NewDecoder(codeResp.Body).Decode(&code)
	_ = codeResp.Body.Close()

	enrBody, _ := json.Marshal(contract.EnrollRequest{
		Code: code.Code, Platform: contract.PlatformAndroid, DeviceName: "Daemon Phone", AppVersion: "1.7.0",
	})
	enrResp, err := httpsCli.Post(baseURL+contract.PathEnroll, "application/json", bytes.NewReader(enrBody))
	if err != nil || enrResp.StatusCode != http.StatusCreated {
		t.Fatalf("device enroll: resp=%v err=%v", enrResp, err)
	}
	var enr contract.EnrollResponse
	_ = json.NewDecoder(enrResp.Body).Decode(&enr)
	_ = enrResp.Body.Close()

	// Call GET /v1/whatsapp/status over HTTPS -> must reach our Unix bridge socket!
	req, _ := http.NewRequest(http.MethodGet, baseURL+contract.PathWhatsAppStatus, nil)
	req.Header.Set("Authorization", "Bearer "+enr.Credentials.APIToken)
	resp, err := httpsCli.Do(req)
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /v1/whatsapp/status: resp=%v err=%v", resp, err)
	}
	var got contract.WhatsAppStatus
	_ = json.NewDecoder(resp.Body).Decode(&got)
	_ = resp.Body.Close()
	if got.State != contract.WhatsAppConnected {
		t.Fatalf("status = %+v, want connected", got)
	}

	// Confirm the background WhatsApp fan-out loop was started by runServeContext.
	loopDeadline := time.Now().Add(2 * time.Second)
	for changesPolled.Load() == 0 {
		if time.Now().After(loopDeadline) {
			t.Fatal("daemon did not start WhatsApp changes fan-out loop")
		}
		time.Sleep(10 * time.Millisecond)
	}

	if err := stopOnce(); err != nil {
		t.Fatalf("daemon shutdown error: %v", err)
	}
}
