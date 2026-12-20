package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image/png"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

func TestControlSocketPeerCredRejection(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)

	svc, err := newService(ctx, serviceOptions{
		store:     st,
		identity:  cfg.identity,
		newClient: func(dev *store.Device) waClient { return newFakeWAClient(dev) },
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	runDir := filepath.Join(t.TempDir(), "run")
	if err := os.Mkdir(runDir, 0o700); err != nil {
		t.Fatal(err)
	}
	sockPath := filepath.Join(runDir, "control.sock")

	// Use production allowedUID=0 when running as non-root, or a distinct non-matching
	// UID when running inside a root container so kernel SO_PEERCRED rejection is always tested.
	disallowedTargetUID := uint32(0)
	if os.Geteuid() == 0 {
		disallowedTargetUID = 65534
	}

	ctrl, err := startControlServer(sockPath, disallowedTargetUID, svc)
	if err != nil {
		t.Fatalf("startControlServer: %v", err)
	}
	defer func() {
		sctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = ctrl.Shutdown(sctx)
		cancel()
	}()

	// Verify exact socket mode 0600 inside 0700 dir.
	info, err := os.Lstat(sockPath)
	if err != nil {
		t.Fatalf("lstat socket: %v", err)
	}
	if info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("socket mode = %v, want socket 0600", info.Mode())
	}

	// Mismatched peer UID must be rejected by kernel SO_PEERCRED on every endpoint.
	if _, err := clientGetStatus(ctx, sockPath); err == nil {
		t.Fatal("expected mismatched-UID status request to be rejected by SO_PEERCRED")
	}
	if _, err := clientGetQRPNG(ctx, sockPath, time.Second); err == nil {
		t.Fatal("expected mismatched-UID qr request to be rejected by SO_PEERCRED")
	}
	if _, err := clientSendTest(ctx, sockPath, "+31600000001", time.Second); err == nil {
		t.Fatal("expected mismatched-UID send-test request to be rejected by SO_PEERCRED")
	}

	// Shutdown removes the socket file cleanly.
	sctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	_ = ctrl.Shutdown(sctx)
	cancel()
	if _, err := os.Lstat(sockPath); !os.IsNotExist(err) {
		t.Fatalf("expected socket to be removed after shutdown, err=%v", err)
	}
}

func TestControlHTTPProtocolHardening(t *testing.T) {
	ctx := context.Background()
	dbKey, _, _, cfg := testSecretFixture(t, "31612345678")
	st, _ := openTestStoreAndDBPath(t, dbKey)

	svc, err := newService(ctx, serviceOptions{
		store:     st,
		identity:  cfg.identity,
		newClient: func(dev *store.Device) waClient { return newFakeWAClient(dev) },
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	runDir := filepath.Join(t.TempDir(), "run")
	if err := os.Mkdir(runDir, 0o700); err != nil {
		t.Fatal(err)
	}
	sockPath := filepath.Join(runDir, "control.sock")
	ctrl, err := startControlServer(sockPath, uint32(os.Geteuid()), svc)
	if err != nil {
		t.Fatalf("startControlServer: %v", err)
	}
	defer func() {
		sctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = ctrl.Shutdown(sctx)
		cancel()
	}()

	hc := unixHTTPClient(sockPath, 5*time.Second)
	cases := []struct {
		name       string
		method     string
		path       string
		body       string
		wantStatus int
	}{
		{"unknown_route_with_pii", http.MethodGet, "/v1/messages/+31612345678", "", http.StatusNotFound},
		{"wrong_method_status", http.MethodPost, pathStatus, "", http.StatusMethodNotAllowed},
		{"wrong_method_qr", http.MethodGet, pathQR, "", http.StatusMethodNotAllowed},
		{"wrong_method_send", http.MethodGet, pathSendTest, "", http.StatusMethodNotAllowed},
		{"unknown_field_send", http.MethodPost, pathSendTest, `{"recipient":"+31612345678","body":"evil"}`, http.StatusBadRequest},
		{"trailing_json_send", http.MethodPost, pathSendTest, `{"recipient":"+31612345678"}{"extra":1}`, http.StatusBadRequest},
		{"oversized_body_send", http.MethodPost, pathSendTest, `{"recipient":"` + strings.Repeat("9", 1024) + `"}`, http.StatusBadRequest},
		{"negative_wait_send", http.MethodPost, pathSendTest, `{"recipient":"+31612345678","wait_ms":-1}`, http.StatusBadRequest},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req, err := http.NewRequestWithContext(ctx, tc.method, "http://link-whatsapp.unix"+tc.path, strings.NewReader(tc.body))
			if err != nil {
				t.Fatal(err)
			}
			resp, err := hc.Do(req)
			if err != nil {
				t.Fatalf("Do: %v", err)
			}
			raw, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			if resp.StatusCode != tc.wantStatus {
				t.Fatalf("status = %d, want %d (body=%q)", resp.StatusCode, tc.wantStatus, string(raw))
			}
			if string(raw) != `{"error":"invalid_request"}` {
				t.Fatalf("body = %q, want fixed invalid_request JSON", string(raw))
			}
		})
	}
}

func TestCLIEndToEndAndRedactionAdversarial(t *testing.T) {
	ctx := context.Background()
	primaryDigits := "31612345678"
	recipientE164 := "+31600000099"
	recipientDigits := "31600000099"
	qrCanary := "https://wa.me/settings/linked_devices#CANARY_QR_SECRET_TOKEN_XYZ"
	bodyCanary := "CANARY_INCOMING_MESSAGE_BODY_SECRET"
	msgIDCanary := "3EB0CANARYMSGID9999"

	dbKey, idKey, idMAC, cfg := testSecretFixture(t, primaryDigits)
	st, dbPath := openTestStoreAndDBPath(t, dbKey)

	var cli *fakeWAClient
	var qrCh chan whatsmeow.QRChannelItem

	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: cfg.identity,
		newClient: func(dev *store.Device) waClient {
			cli = newFakeWAClient(dev)
			cli.onQRChan = func(_ context.Context, _ *fakeWAClient, _ int) (<-chan whatsmeow.QRChannelItem, error) {
				qrCh = make(chan whatsmeow.QRChannelItem, 8)
				qrCh <- whatsmeow.QRChannelItem{
					Event:   whatsmeow.QRChannelEventCode,
					Code:    qrCanary,
					Timeout: 60 * time.Second,
				}
				return qrCh, nil
			}
			return cli
		},
	})
	if err != nil {
		t.Fatalf("newService: %v", err)
	}
	defer svc.Close()

	runDir := filepath.Join(t.TempDir(), "run")
	if err := os.Mkdir(runDir, 0o700); err != nil {
		t.Fatal(err)
	}
	sockPath := filepath.Join(runDir, "control.sock")
	ctrl, err := startControlServer(sockPath, uint32(os.Geteuid()), svc)
	if err != nil {
		t.Fatalf("startControlServer: %v", err)
	}
	defer func() {
		sctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = ctrl.Shutdown(sctx)
		cancel()
	}()

	var allTextOutputs bytes.Buffer
	recordText := func(stdout, stderr *bytes.Buffer) {
		allTextOutputs.Write(stdout.Bytes())
		allTextOutputs.WriteByte('\n')
		allTextOutputs.Write(stderr.Bytes())
		allTextOutputs.WriteByte('\n')
	}

	// 1. Unknown command with phone number must NOT echo argv!
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{recipientE164}, strings.NewReader(""), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitUsage {
			t.Fatalf("unknown cmd exit = %d, want %d", code, exitUsage)
		}
	}

	// 2. status while unpaired
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"status", "--socket", sockPath}, strings.NewReader(""), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitOK || errBuf.Len() != 0 {
			t.Fatalf("status exit=%d stderr=%q", code, errBuf.String())
		}
		var stResp StatusResponse
		if err := json.Unmarshal(out.Bytes(), &stResp); err != nil {
			t.Fatalf("unmarshal status: %v", err)
		}
		if stResp.State != StateUnpaired || stResp.Paired || stResp.ReceivedCount != 0 || stResp.LastTestSend != TestSendNone {
			t.Fatalf("unexpected status: %+v", stResp)
		}
	}

	// 3. qr while unpaired outputs ONLY raw PNG bytes on stdout and empty stderr
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"qr", "--socket", sockPath, "--timeout", "5s"}, strings.NewReader(""), &out, &errBuf)
		if code != exitOK {
			t.Fatalf("qr exit=%d stderr=%q", code, errBuf.String())
		}
		if errBuf.Len() != 0 {
			t.Fatalf("qr wrote unexpected stderr: %q", errBuf.String())
		}
		if !bytes.HasPrefix(out.Bytes(), pngMagicHeader) {
			t.Fatal("qr stdout does not start with PNG magic")
		}
		if _, err := png.Decode(bytes.NewReader(out.Bytes())); err != nil {
			t.Fatalf("qr stdout is not a valid PNG: %v", err)
		}
		// Ensure raw QR text does not appear unencoded in stderr or raw PNG text chunks.
		if bytes.Contains(out.Bytes(), []byte(qrCanary)) {
			t.Fatal("qr PNG leaked raw QR string in cleartext bytes")
		}
		allTextOutputs.Write(errBuf.Bytes())
	}

	// 4. Pair with expected primary account and connect.
	primaryJID := types.JID{User: primaryDigits, Device: 9, Server: types.DefaultUserServer}
	if err := cli.simulatePairScan(ctx, primaryJID, qrCh); err != nil {
		t.Fatalf("simulatePairScan: %v", err)
	}
	cli.emit(&events.Connected{})
	waitForState(t, svc, StateReady, 2*time.Second)

	// Emit an incoming message with sensitive body to test aggregate count and non-leakage.
	cli.emit(&events.Message{
		Info: types.MessageInfo{
			ID: msgIDCanary,
			MessageSource: types.MessageSource{
				Chat:     types.NewJID(recipientDigits, types.DefaultUserServer),
				Sender:   types.NewJID(recipientDigits, types.DefaultUserServer),
				IsFromMe: false,
			},
		},
		Message: &waE2E.Message{Conversation: proto.String(bodyCanary)},
	})

	// 5. qr while paired MUST fail with exitStateConflict (3) and ZERO stdout bytes!
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"qr", "--socket", sockPath}, strings.NewReader(""), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitStateConflict || out.Len() != 0 {
			t.Fatalf("paired qr exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
	}

	// 6. send-test with recipient on argv MUST fail (exit 2) without echoing argv!
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, recipientE164}, strings.NewReader(""), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitUsage || out.Len() != 0 {
			t.Fatalf("argv send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
	}

	// 7. send-test with bad stdin MUST fail (exit 2) without echoing stdin!
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath}, strings.NewReader(recipientE164+"\n+31600000002\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitUsage || out.Len() != 0 {
			t.Fatalf("multiline stdin send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
	}

	// 8. Upstream whatsmeow error embedding PII/secrets must be completely redacted!
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{}, fmt.Errorf("%w: no LID found for %s id=%s body=%s key=%s",
			whatsmeow.ErrRecipientNotOnWhatsApp, to.String(), id, bodyCanary, dbKey)
	}
	cli.mu.Unlock()
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, "--wait", "200ms"}, strings.NewReader(recipientE164+"\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitStateConflict {
			t.Fatalf("not-on-wa send-test exit=%d stderr=%q", code, errBuf.String())
		}
	}

	// 9. Successful send-test with matched delivery receipt -> exit 0!
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, fc *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
		go func() {
			time.Sleep(15 * time.Millisecond)
			fc.emit(&events.Receipt{
				MessageSource: types.MessageSource{Chat: to, Sender: to},
				MessageIDs:    []types.MessageID{id},
				Type:          types.ReceiptTypeDelivered,
			})
		}()
		return whatsmeow.SendResponse{ID: id, Chat: to}, nil
	}
	cli.mu.Unlock()
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, "--wait", "1s"}, strings.NewReader(recipientE164+"\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitOK || errBuf.Len() != 0 {
			t.Fatalf("delivered send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
		var resp SendTestResponse
		if err := json.Unmarshal(out.Bytes(), &resp); err != nil || resp.Status != "delivered" || resp.Receipt != "delivered" {
			t.Fatalf("unexpected delivered response: %q err=%v", out.String(), err)
		}
	}

	// 10. Duplicate send-test blocked -> exit 4!
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, "--wait", "1s"}, strings.NewReader(recipientE164+"\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitDuplicateBlocked {
			t.Fatalf("duplicate send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
	}

	// 11. Send-test with receipt timeout -> exit 5 (sent, receipt: none)!
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{ID: id, Chat: to}, nil
	}
	cli.mu.Unlock()
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, "--wait", "50ms"}, strings.NewReader("+31600000088\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitReceiptTimeout {
			t.Fatalf("receipt-timeout send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
		var resp SendTestResponse
		if err := json.Unmarshal(out.Bytes(), &resp); err != nil || resp.Status != "sent" || resp.Receipt != "none" {
			t.Fatalf("unexpected sent response: %q err=%v", out.String(), err)
		}
	}

	// 12. Uncertain error embedding PII must exit 1 and redact upstream error completely!
	cli.mu.Lock()
	cli.onSend = func(_ context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
		return whatsmeow.SendResponse{}, errors.New("socket closed for " + to.String() + " msg=" + id + " secret=" + idKey)
	}
	cli.mu.Unlock()
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"send-test", "--socket", sockPath, "--wait", "200ms"}, strings.NewReader("+31600000077\n"), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitError {
			t.Fatalf("uncertain send-test exit=%d stdout=%q stderr=%q", code, out.String(), errBuf.String())
		}
	}

	// 13. Final status check.
	{
		var out, errBuf bytes.Buffer
		code := runCLI([]string{"status", "--socket", sockPath}, strings.NewReader(""), &out, &errBuf)
		recordText(&out, &errBuf)
		if code != exitOK {
			t.Fatalf("final status exit=%d stderr=%q", code, errBuf.String())
		}
		var stResp StatusResponse
		if err := json.Unmarshal(out.Bytes(), &stResp); err != nil {
			t.Fatalf("unmarshal final status: %v", err)
		}
		if stResp.State != StateReady || !stResp.Paired || stResp.ReceivedCount != 1 || stResp.LastTestSend != TestSendUncertain {
			t.Fatalf("unexpected final status: %+v", stResp)
		}
	}

	// REDACTION AUDIT: none of the sensitive canaries may appear in any captured stdout/stderr or on-disk DB files!
	canaries := []string{
		dbKey,
		idKey,
		idMAC,
		primaryDigits,
		recipientE164,
		recipientDigits,
		"31600000088",
		"31600000077",
		qrCanary,
		"CANARY_QR_SECRET_TOKEN_XYZ",
		bodyCanary,
		msgIDCanary,
		"3EB0TESTMSG",
		testMessageText,
	}
	captured := allTextOutputs.String()
	for _, c := range canaries {
		if strings.Contains(captured, c) {
			t.Fatalf("redaction breach: sensitive canary %q appeared in CLI output:\n%s", c, captured)
		}
	}
	for _, path := range []string{dbPath, dbPath + "-wal"} {
		raw, rerr := os.ReadFile(path)
		if rerr != nil {
			continue
		}
		for _, c := range canaries {
			if bytes.Contains(raw, []byte(c)) {
				t.Fatalf("at-rest leak: canary %q found in %s", c, filepath.Base(path))
			}
		}
	}
}

func TestServeGracefulShutdownAndBadEnv(t *testing.T) {
	// Missing env must fail closed without leaking details.
	t.Setenv(envDBKeyHex, "")
	t.Setenv(envIDKeyHex, "")
	t.Setenv(envIDMACHex, "")
	var errBuf bytes.Buffer
	if code := runServeWithContext(context.Background(), []string{"--db", filepath.Join(t.TempDir(), "s.db")}, 0, &errBuf); code != exitError {
		t.Fatalf("serve with missing env exit=%d, want %d", code, exitError)
	}
	if errBuf.String() != "link-whatsapp: invalid_config\n" {
		t.Fatalf("unexpected stderr: %q", errBuf.String())
	}

	// Valid serve lifecycle: real encrypted DB + real whatsmeow unpaired client + Unix socket + graceful shutdown.
	dbKey, idKey, idMAC, _ := testSecretFixture(t, "31612345678")
	t.Setenv(envDBKeyHex, dbKey)
	t.Setenv(envIDKeyHex, idKey)
	t.Setenv(envIDMACHex, idMAC)

	base := t.TempDir()
	dbPath := filepath.Join(base, "state", "session.db")
	sockPath := filepath.Join(base, "run", "control.sock")

	serveCtx, cancel := context.WithCancel(context.Background())
	var serveErr bytes.Buffer
	done := make(chan int, 1)
	go func() {
		done <- runServeWithContext(serveCtx, []string{"--db", dbPath, "--socket", sockPath}, uint32(os.Geteuid()), &serveErr)
	}()

	// Wait until socket serves unpaired status cleanly without ever touching WhatsApp network.
	var stResp StatusResponse
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		var err error
		stResp, err = clientGetStatus(context.Background(), sockPath)
		if err == nil {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if stResp.State != StateUnpaired || stResp.Paired {
		cancel()
		t.Fatalf("serve status = %+v, want unpaired", stResp)
	}
	if os.Getenv(envDBKeyHex) != "" || os.Getenv(envIDKeyHex) != "" || os.Getenv(envIDMACHex) != "" {
		cancel()
		t.Fatal("serve did not scrub env secrets")
	}

	cancel()
	select {
	case code := <-done:
		if code != exitOK || serveErr.Len() != 0 {
			t.Fatalf("serve shutdown exit=%d stderr=%q", code, serveErr.String())
		}
	case <-time.After(5 * time.Second):
		t.Fatal("serve did not shut down gracefully in time")
	}
	if _, err := os.Lstat(sockPath); !os.IsNotExist(err) {
		t.Fatalf("socket still present after graceful shutdown: %v", err)
	}
	// Verify DB was closed cleanly and can be reopened with dbKey.
	st, err := openSessionStore(context.Background(), dbPath, dbKey)
	if err != nil {
		t.Fatalf("reopen DB after graceful shutdown failed: %v", err)
	}
	_ = st.Close()
}
