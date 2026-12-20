package whatsapp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	testDev1      = contract.DeviceID("9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d")
	testDev2      = contract.DeviceID("11111111-2222-4333-8444-555555555555")
	testIdempKey  = "5f0c2d1e-8a7b-4c6d-9e0f-1a2b3c4d5e6f"
	testChatAnna  = contract.WhatsAppChatID("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718")
	testChatTexel = contract.WhatsAppChatID("wc_9a8b7c6d5e4f30211203a4b5c6d7e8f9")
	testMsg1      = contract.WhatsAppMessageID("wm_8e7d6c5b4a39281706f5e4d3c2b1a090")
	testMsg2      = contract.WhatsAppMessageID("wm_0f5e4d3c2b1a09988776655aa4433221")
	testEpoch     = "3f9a1c0e7b2d4a68"
)

var testNow = time.Date(2026, 12, 19, 9, 41, 0, 0, time.UTC)

func startUnixBridgeServer(t *testing.T, handler http.Handler) string {
	t.Helper()
	sock := filepath.Join(t.TempDir(), "bridge.sock")
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatalf("listen unix: %v", err)
	}
	srv := &http.Server{Handler: handler}
	go func() { _ = srv.Serve(ln) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
		_ = ln.Close()
	})
	return sock
}

func sampleConnectedStatus() contract.WhatsAppStatus {
	linked := testNow.Add(-time.Hour)
	return contract.WhatsAppStatus{
		State:           contract.WhatsAppConnected,
		ReadReceipts:    true,
		Account:         &contract.WhatsAppAccount{NumberRedacted: contract.RedactNumber("+31612345678"), LinkedAt: linked, ShownAs: "Link server"},
		LastConnectedAt: &testNow,
		HistorySince:    &linked,
		UnreadChats:     1,
		UnreadMessages:  1,
		Limits:          contract.DefaultWhatsAppLimits,
	}
}

func sampleOutboundMsg(devID contract.DeviceID) contract.WhatsAppMessage {
	sent := testNow.Add(time.Second)
	return contract.WhatsAppMessage{
		MessageID: testMsg2,
		ChatID:    testChatAnna,
		Version:   12,
		Direction: contract.DirectionOutbound,
		Kind:      contract.WhatsAppKindText,
		Text:      "CANARY-SECRET-BODY-42",
		Status:    contract.WhatsAppSent,
		Origin:    contract.WhatsAppFromLink,
		SentBy:    &contract.HandledBy{DeviceID: devID, Name: "iPhone Duo"},
		CreatedAt: testNow,
		SentAt:    &sent,
	}
}

func sampleInboundMsg() contract.WhatsAppMessage {
	return contract.WhatsAppMessage{
		MessageID: testMsg1,
		ChatID:    testChatAnna,
		Version:   11,
		Direction: contract.DirectionInbound,
		Kind:      contract.WhatsAppKindText,
		Text:      "CANARY-INBOUND-BODY-99",
		Status:    contract.WhatsAppReceived,
		CreatedAt: testNow,
	}
}

func sampleChat(last *contract.WhatsAppMessage) contract.WhatsAppChat {
	return contract.WhatsAppChat{
		ChatID:         testChatAnna,
		Version:        12,
		Kind:           contract.WhatsAppChatDirect,
		Name:           "Anna de Vries",
		Phone:          "+31612345678",
		Unread:         1,
		CanSend:        true,
		LastActivityAt: testNow,
		LastMessage:    last,
	}
}

func writeBridgeJSON(w http.ResponseWriter, status int, v any) {
	b, _ := json.Marshal(v)
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(b)
}

func TestClientAllOpsAndUnknownFieldsForwardCompat(t *testing.T) {
	cursor := contract.WhatsAppChangesCursor{Epoch: testEpoch, Seq: 12}.String()
	raw, err := os.ReadFile("../../api/fixtures/whatsapp_photo.json")
	var photo contract.WhatsAppPhoto
	if err != nil || json.Unmarshal(raw, &photo) != nil {
		t.Fatal("missing photo fixture")
	}
	inMsg := sampleInboundMsg()
	outMsg := sampleOutboundMsg(testDev1)
	chat := sampleChat(&inMsg)
	status := sampleConnectedStatus()
	unlinked := contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits}

	seenOps := map[contract.WhatsAppBridgeOp]int{}
	sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			t.Errorf("method = %s, want POST", r.Method)
		}
		op, ok := contract.ParseWhatsAppBridgePath(r.URL.Path)
		if !ok {
			t.Errorf("unexpected bridge path %q", r.URL.Path)
			writeBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{Error: contract.ErrorBody{Code: contract.ErrNotFound, Message: "unknown"}})
			return
		}
		seenOps[op]++
		body, _ := io.ReadAll(r.Body)

		// Helper that injects an unknown future field to verify forward compatibility.
		writeWithFutureField := func(v any) {
			raw, _ := json.Marshal(v)
			var m map[string]any
			_ = json.Unmarshal(raw, &m)
			m["future_server_field"] = "ignored-safely"
			writeBridgeJSON(w, http.StatusOK, m)
		}

		switch op {
		case contract.BridgeOpStatus:
			writeWithFutureField(status)
		case contract.BridgeOpSettings:
			var req contract.WhatsAppSettingsPatch
			if err := json.Unmarshal(body, &req); err != nil || req.ReadReceipts == nil || *req.ReadReceipts {
				t.Errorf("settings body: %s", body)
			}
			st := status
			st.ReadReceipts = false
			writeWithFutureField(st)
		case contract.BridgeOpLink:
			writeWithFutureField(contract.WhatsAppLinkCode{Code: "2@EXAMPLE-CODE-ONLY", ExpiresAt: testNow.Add(20 * time.Second)})
		case contract.BridgeOpUnlink:
			var req contract.WhatsAppUnlinkRequest
			if err := json.Unmarshal(body, &req); err != nil || req.Confirm != contract.WhatsAppUnlinkConfirmation {
				t.Errorf("unlink body: %s", body)
			}
			writeWithFutureField(contract.WhatsAppUnlinkResponse{Status: unlinked, RemoteRemoved: true})
		case contract.BridgeOpChats:
			writeWithFutureField(contract.WhatsAppChatsResponse{Chats: []contract.WhatsAppChat{chat}, Cursor: cursor})
		case contract.BridgeOpChat:
			writeWithFutureField(contract.WhatsAppChatResponse{Chat: chat})
		case contract.BridgeOpMessages:
			writeWithFutureField(contract.WhatsAppMessagesResponse{Chat: chat, Messages: []contract.WhatsAppMessage{inMsg}, Cursor: cursor})
		case contract.BridgeOpMessage:
			writeWithFutureField(contract.WhatsAppMessageResponse{Message: inMsg})
		case contract.BridgeOpPhoto:
			writeWithFutureField(photo)
		case contract.BridgeOpSendPhoto:
			var req contract.WhatsAppBridgeSend
			if json.Unmarshal(body, &req) != nil || !bytes.Equal(req.JPEG, photo.JPEG) {
				t.Error("wrong jpeg")
			}
			m := outMsg
			m.Kind, m.PhotoAvailable, m.Text = contract.WhatsAppKindPhoto, true, ""
			writeWithFutureField(contract.WhatsAppBridgeSent{Message: m})
		case contract.BridgeOpSend:
			var req contract.WhatsAppBridgeSend
			if err := json.Unmarshal(body, &req); err != nil || req.DeviceID != testDev1 || req.IdempotencyKey != testIdempKey {
				t.Errorf("send body: %s", body)
			}
			writeWithFutureField(contract.WhatsAppBridgeSent{Message: outMsg})
		case contract.BridgeOpSendLookup:
			var req contract.WhatsAppBridgeSendKey
			if err := json.Unmarshal(body, &req); err != nil || req.DeviceID != testDev1 || req.IdempotencyKey != testIdempKey {
				t.Errorf("send_lookup body: %s", body)
			}
			writeWithFutureField(contract.WhatsAppMessageResponse{Message: outMsg})
		case contract.BridgeOpRead:
			writeWithFutureField(contract.WhatsAppChatResponse{Chat: chat})
		case contract.BridgeOpTyping:
			writeWithFutureField(map[string]any{})
		case contract.BridgeOpSearch:
			writeWithFutureField(contract.WhatsAppSearchResponse{Hits: []contract.WhatsAppSearchHit{{Chat: chat, Message: &inMsg}}})
		case contract.BridgeOpLookup:
			var req contract.WhatsAppBridgeLookup
			if err := json.Unmarshal(body, &req); err != nil || req.DeviceID != testDev1 || req.To != "+31612345678" {
				t.Errorf("lookup body: %s", body)
			}
			writeWithFutureField(contract.WhatsAppLookupResponse{OnWhatsApp: true, Chat: &chat})
		case contract.BridgeOpChanges:
			writeWithFutureField(contract.WhatsAppBridgeChanges{
				WhatsAppChanges: contract.WhatsAppChanges{
					Chats:             []contract.WhatsAppChat{chat},
					Messages:          []contract.WhatsAppMessage{inMsg},
					RemovedChatIDs:    []contract.WhatsAppChatID{},
					RemovedMessageIDs: []contract.WhatsAppMessageID{},
					Cursor:            cursor,
				},
				Notify: []contract.WhatsAppMessageID{testMsg1},
				Status: status,
				Typing: []contract.WhatsAppTypingEvent{},
				Live:   7,
			})
		}
	}))

	ctx := context.Background()
	cli := NewClient(sock)
	off := false

	if got, err := cli.Status(ctx); err != nil || got.State != contract.WhatsAppConnected {
		t.Fatalf("Status: %+v %v", got, err)
	}
	if got, err := cli.Settings(ctx, contract.WhatsAppSettingsPatch{ReadReceipts: &off}); err != nil || got.ReadReceipts {
		t.Fatalf("Settings: %+v %v", got, err)
	}
	if got, err := cli.Link(ctx); err != nil || got.Code != "2@EXAMPLE-CODE-ONLY" {
		t.Fatalf("Link: %+v %v", got, err)
	}
	if got, err := cli.Unlink(ctx, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}); err != nil || !got.RemoteRemoved {
		t.Fatalf("Unlink: %+v %v", got, err)
	}
	if got, err := cli.Chats(ctx, contract.WhatsAppBridgePage{Limit: 50}); err != nil || len(got.Chats) != 1 {
		t.Fatalf("Chats: %+v %v", got, err)
	}
	if got, err := cli.Chat(ctx, testChatAnna); err != nil || got.Chat.ChatID != testChatAnna {
		t.Fatalf("Chat: %+v %v", got, err)
	}
	if got, err := cli.Messages(ctx, contract.WhatsAppBridgePage{ChatID: testChatAnna, Limit: 50}); err != nil || len(got.Messages) != 1 {
		t.Fatalf("Messages: %+v %v", got, err)
	}
	if got, err := cli.Message(ctx, testMsg1); err != nil || got.Message.MessageID != testMsg1 {
		t.Fatalf("Message: %+v %v", got, err)
	}
	if got, err := cli.Photo(ctx, testMsg1); err != nil || !bytes.Equal(got.JPEG, photo.JPEG) {
		t.Errorf("get photo: %v", err)
	}
	if got, err := cli.Send(ctx, contract.WhatsAppBridgeSend{DeviceID: testDev1, DeviceName: "Test", IdempotencyKey: testIdempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, JPEG: photo.JPEG}}); err != nil || !got.Message.PhotoAvailable {
		t.Errorf("photo send: %v", err)
	}
	if got, err := cli.Send(ctx, contract.WhatsAppBridgeSend{
		DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, Text: "CANARY-SECRET-BODY-42"},
	}); err != nil || got.Message.MessageID != testMsg2 {
		t.Fatalf("Send: %+v %v", got, err)
	}
	if got, err := cli.SendLookup(ctx, contract.WhatsAppBridgeSendKey{DeviceID: testDev1, IdempotencyKey: testIdempKey}); err != nil || got.Message.MessageID != testMsg2 {
		t.Fatalf("SendLookup: %+v %v", got, err)
	}
	if got, err := cli.Read(ctx, contract.WhatsAppBridgeRead{ChatID: testChatAnna, Through: testMsg1}); err != nil || got.Chat.ChatID != testChatAnna {
		t.Fatalf("Read: %+v %v", got, err)
	}
	if err := cli.Typing(ctx, contract.WhatsAppBridgeTyping{ChatID: testChatAnna, State: contract.WhatsAppTyping}); err != nil {
		t.Fatalf("Typing: %v", err)
	}
	if got, err := cli.Search(ctx, contract.WhatsAppSearchRequest{Query: "canal"}); err != nil || len(got.Hits) != 1 {
		t.Fatalf("Search: %+v %v", got, err)
	}
	if got, err := cli.Lookup(ctx, contract.WhatsAppBridgeLookup{DeviceID: testDev1, To: "+31612345678"}); err != nil || !got.OnWhatsApp {
		t.Fatalf("Lookup: %+v %v", got, err)
	}
	if got, err := cli.Changes(ctx, contract.WhatsAppBridgeChangesRequest{Since: cursor, Limit: 200}); err != nil || got.Live != 7 {
		t.Fatalf("Changes: %+v %v", got, err)
	}

	for _, op := range contract.AllWhatsAppBridgeOps {
		if seenOps[op] != 1 {
			t.Errorf("op %s seen %d times, want 1", op, seenOps[op])
		}
	}
}

func TestSendLookupFencingAndAmbiguous404Safety(t *testing.T) {
	mode := atomic.Int32{}
	sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch mode.Load() {
		case 1:
			// Confirmed fence on send_lookup: 409 whatsapp_send_abandoned -> public 404 not_found.
			writeBridgeJSON(w, http.StatusConflict, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrWhatsAppSendAbandoned, Message: "UPSTREAM-SECRET-+31612345678"},
			})
		case 2:
			// Ambiguous private 404 not_found (e.g. older bridge without send_lookup) -> MUST be 503.
			writeBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrNotFound, Message: "unknown bridge op"},
			})
		case 3:
			// Plain text 404 -> MUST be 503.
			http.NotFound(w, r)
		case 4:
			// Status/code mismatch: 404 with whatsapp_send_abandoned -> MUST be 503.
			writeBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrWhatsAppSendAbandoned, Message: "mismatch"},
			})
		case 5:
			// On send (not send_lookup), 409 whatsapp_send_abandoned MUST stay 409.
			writeBridgeJSON(w, http.StatusConflict, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrWhatsAppSendAbandoned, Message: "UPSTREAM-SECRET-+31612345678"},
			})
		case 6:
			// On send by phone number (no chat_id), private 404 -> MUST be 503.
			writeBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrNotFound, Message: "unknown op"},
			})
		case 7:
			// A malformed error can put arbitrary data in the code itself.
			writeBridgeJSON(w, http.StatusBadGateway, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: "UPSTREAM-SECRET-error-code"},
			})
		}
	}))

	var logBuf bytes.Buffer
	cli := NewClient(sock, WithLogger(slog.New(slog.NewJSONHandler(&logBuf, nil))))
	key := contract.WhatsAppBridgeSendKey{DeviceID: testDev1, IdempotencyKey: testIdempKey}

	// 1. Confirmed private 409 whatsapp_send_abandoned -> public 404 not_found, upstream message stripped.
	mode.Store(1)
	_, err := cli.SendLookup(context.Background(), key)
	var be *BridgeError
	if !errors.As(err, &be) || be.Code != contract.ErrNotFound || strings.Contains(be.Message, "UPSTREAM-SECRET") {
		t.Fatalf("confirmed fence: got %#v, want 404 not_found with sanitized message", err)
	}

	// 2, 3, 4: Ambiguous 404s on send_lookup -> MUST be 503 whatsapp_unavailable.
	for _, m := range []int32{2, 3, 4, 7} {
		mode.Store(m)
		_, err := cli.SendLookup(context.Background(), key)
		if !errors.As(err, &be) || be.Code != contract.ErrWhatsAppUnavailable || !be.Unavailable {
			t.Fatalf("mode %d: got %#v, want 503 whatsapp_unavailable", m, err)
		}
	}

	// 5. On send itself, 409 whatsapp_send_abandoned stays 409.
	mode.Store(5)
	_, err = cli.Send(context.Background(), contract.WhatsAppBridgeSend{
		DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, Text: "Hello"},
	})
	if !errors.As(err, &be) || be.Code != contract.ErrWhatsAppSendAbandoned || strings.Contains(be.Message, "UPSTREAM-SECRET") {
		t.Fatalf("send fenced: got %#v, want 409 whatsapp_send_abandoned with sanitized message", err)
	}

	// 6. On send by number, private 404 becomes 503.
	mode.Store(6)
	_, err = cli.Send(context.Background(), contract.WhatsAppBridgeSend{
		DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{To: "+31612345678", Text: "Hello"},
	})
	if !errors.As(err, &be) || be.Code != contract.ErrWhatsAppUnavailable {
		t.Fatalf("send by number 404: got %#v, want 503 whatsapp_unavailable", err)
	}

	// Missing socket on send_lookup -> MUST be 503, never 404.
	missingCli := NewClient(filepath.Join(t.TempDir(), "absent.sock"))
	_, err = missingCli.SendLookup(context.Background(), key)
	if !errors.As(err, &be) || be.Code != contract.ErrWhatsAppUnavailable || !be.Unavailable {
		t.Fatalf("missing socket send_lookup: got %#v, want 503 whatsapp_unavailable", err)
	}

	if strings.Contains(logBuf.String(), "UPSTREAM-SECRET") || strings.Contains(logBuf.String(), "+31612345678") {
		t.Fatal("sensitive upstream error leaked to logs")
	}
}

func TestClientNeverAutoReplaysSendOrControlOnDrop(t *testing.T) {
	var hits atomic.Int32
	sock := filepath.Join(t.TempDir(), "drop.sock")
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	// Raw Unix listener reads the HTTP request then drops the connection without
	// writing a response: Go's Transport must NEVER replay the POST.
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			hits.Add(1)
			buf := make([]byte, 4096)
			_, _ = conn.Read(buf)
			_ = conn.Close()
		}
	}()

	cli := NewClient(sock, WithTimeout(500*time.Millisecond), WithSendAckWait(500*time.Millisecond))
	_, err = cli.Send(context.Background(), contract.WhatsAppBridgeSend{
		DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
		SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, Text: "Do not send twice"},
	})
	if !IsUnavailable(err) {
		t.Fatalf("dropped send got %v, want unavailable", err)
	}
	if got := hits.Load(); got != 1 {
		t.Fatalf("send hit bridge %d times on connection drop, want exactly 1 (no auto-replay)", got)
	}

	hits.Store(0)
	_, err = cli.Unlink(context.Background(), contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation})
	if !IsUnavailable(err) || hits.Load() != 1 {
		t.Fatalf("dropped unlink: err=%v hits=%d, want unavailable and 1 hit", err, hits.Load())
	}

	hits.Store(0)
	_, err = cli.Link(context.Background())
	if !IsUnavailable(err) || hits.Load() != 1 {
		t.Fatalf("dropped link: err=%v hits=%d, want unavailable and 1 hit", err, hits.Load())
	}
}

func TestClientValidationCapsTimeoutsCancelAndSymlinkGuard(t *testing.T) {
	var logBuf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logBuf, nil))

	t.Run("symlink socket refused", func(t *testing.T) {
		realSock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			writeBridgeJSON(w, http.StatusOK, sampleConnectedStatus())
		}))
		linkPath := filepath.Join(t.TempDir(), "link.sock")
		if err := os.Symlink(realSock, linkPath); err != nil {
			t.Fatal(err)
		}
		cli := NewClient(linkPath, WithLogger(logger))
		if _, err := cli.Status(context.Background()); !IsUnavailable(err) {
			t.Fatalf("symlink socket accepted: %v", err)
		}
	})

	t.Run("oversized response rejected", func(t *testing.T) {
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"state":"connected","pad":"`))
			chunk := bytes.Repeat([]byte("a"), 64<<10)
			for n := 0; n < contract.WhatsAppBridgeMaxResponseBytes+64<<10; n += len(chunk) {
				_, _ = w.Write(chunk)
			}
			_, _ = w.Write([]byte(`"}`))
		}))
		cli := NewClient(sock, WithLogger(logger))
		if _, err := cli.Status(context.Background()); !IsUnavailable(err) {
			t.Fatalf("oversized response accepted: %v", err)
		}
	})

	t.Run("malformed, null, trailing, and invalid DTO responses rejected", func(t *testing.T) {
		var body atomic.Value
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(body.Load().(string)))
		}))
		cli := NewClient(sock, WithLogger(logger))

		for name, raw := range map[string]string{
			"null":            "null",
			"array":           "[]",
			"trailing":        `{"state":"unlinked","read_receipts":true,"unread_chats":0,"unread_messages":0,"limits":{"max_text_chars":1000}}{"extra":1}`,
			"invalid status":  `{"state":"connected","limits":{"max_text_chars":1000}}`, // linked without account
			"zero text limit": `{"state":"unlinked","limits":{"max_text_chars":0}}`,
		} {
			body.Store(raw)
			if _, err := cli.Status(context.Background()); !IsUnavailable(err) {
				t.Errorf("%s: accepted with err=%v", name, err)
			}
		}
	})

	t.Run("a send receipt must identify the requesting Link phone", func(t *testing.T) {
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			msg := sampleOutboundMsg(testDev1)
			msg.SentBy = nil
			switch r.URL.Path {
			case contract.BridgeOpSend.Path():
				writeBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeSent{Message: msg})
			case contract.BridgeOpSendLookup.Path():
				msg.Origin = contract.WhatsAppFromPrimary
				writeBridgeJSON(w, http.StatusOK, contract.WhatsAppMessageResponse{Message: msg})
			}
		}))
		cli := NewClient(sock, WithLogger(logger))
		if _, err := cli.Send(context.Background(), contract.WhatsAppBridgeSend{
			DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
			SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, Text: "Hi"},
		}); !IsUnavailable(err) {
			t.Error("send without an originating Link phone was accepted")
		}
		if _, err := cli.SendLookup(context.Background(), contract.WhatsAppBridgeSendKey{DeviceID: testDev1, IdempotencyKey: testIdempKey}); !IsUnavailable(err) {
			t.Error("received a companion message for a Link send attempt")
		}
	})

	t.Run("cross-device sent_by and chat_id mismatch rejected", func(t *testing.T) {
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case contract.BridgeOpSend.Path():
				writeBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeSent{Message: sampleOutboundMsg(testDev2)})
			case contract.BridgeOpSendLookup.Path():
				writeBridgeJSON(w, http.StatusOK, contract.WhatsAppMessageResponse{Message: sampleOutboundMsg(testDev2)})
			case contract.BridgeOpChat.Path():
				other := sampleChat(nil)
				other.ChatID = testChatTexel
				writeBridgeJSON(w, http.StatusOK, contract.WhatsAppChatResponse{Chat: other})
			}
		}))
		cli := NewClient(sock, WithLogger(logger))
		if _, err := cli.Send(context.Background(), contract.WhatsAppBridgeSend{
			DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: testIdempKey,
			SendWhatsAppRequest: contract.SendWhatsAppRequest{ChatID: testChatAnna, Text: "Hi"},
		}); !IsUnavailable(err) {
			t.Fatalf("cross-device send accepted: %v", err)
		}
		if _, err := cli.SendLookup(context.Background(), contract.WhatsAppBridgeSendKey{DeviceID: testDev1, IdempotencyKey: testIdempKey}); !IsUnavailable(err) {
			t.Fatalf("cross-device send_lookup accepted: %v", err)
		}
		if _, err := cli.Chat(context.Background(), testChatAnna); !IsUnavailable(err) {
			t.Fatalf("wrong chat_id accepted: %v", err)
		}
	})

	t.Run("unsafe invalid_field name rejected", func(t *testing.T) {
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			writeBridgeJSON(w, http.StatusUnprocessableEntity, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrInvalidField, Field: "+31612345678", Message: "secret"},
			})
		}))
		cli := NewClient(sock, WithLogger(logger))
		_, err := cli.Lookup(context.Background(), contract.WhatsAppBridgeLookup{DeviceID: testDev1, To: "+31612345678"})
		if !IsUnavailable(err) {
			t.Fatalf("unsafe field accepted: %v", err)
		}
	})

	t.Run("timeout and caller cancel", func(t *testing.T) {
		unblock := make(chan struct{})
		defer close(unblock)
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			select {
			case <-r.Context().Done():
			case <-unblock:
			}
		}))
		cli := NewClient(sock, WithTimeout(80*time.Millisecond), WithLogger(logger))
		if _, err := cli.Status(context.Background()); !IsUnavailable(err) {
			t.Fatalf("slow bridge got %v, want unavailable", err)
		}

		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		if _, err := cli.Status(ctx); !errors.Is(err, context.Canceled) {
			t.Fatalf("canceled ctx got %v, want context.Canceled", err)
		}
	})

	t.Run("redirects not followed", func(t *testing.T) {
		sock := startUnixBridgeServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			http.Redirect(w, r, "http://127.0.0.1:80/", http.StatusFound)
		}))
		cli := NewClient(sock, WithLogger(logger))
		if _, err := cli.Status(context.Background()); !IsUnavailable(err) {
			t.Fatalf("redirect got %v, want unavailable", err)
		}
	})

	if strings.Contains(logBuf.String(), "+31612345678") || strings.Contains(logBuf.String(), "secret") {
		t.Fatalf("PII leaked into bridge client logs: %s", logBuf.String())
	}
}
