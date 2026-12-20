package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
)

const (
	waHTTPChatAnna  = contract.WhatsAppChatID("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718")
	waHTTPChatTexel = contract.WhatsAppChatID("wc_9a8b7c6d5e4f30211203a4b5c6d7e8f9")
	waHTTPMsgIn     = contract.WhatsAppMessageID("wm_8e7d6c5b4a39281706f5e4d3c2b1a090")
	waHTTPMsgOut    = contract.WhatsAppMessageID("wm_0f5e4d3c2b1a09988776655aa4433221")
	waHTTPEpoch     = "3f9a1c0e7b2d4a68"
	waHTTPIdempKey  = "5f0c2d1e-8a7b-4c6d-9e0f-1a2b3c4d5e6f"
)

type waHTTPLogBuf struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *waHTTPLogBuf) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *waHTTPLogBuf) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func startTestBridgeSocket(t *testing.T, handler http.Handler) string {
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

func writeTestBridgeJSON(w http.ResponseWriter, status int, v any) {
	b, _ := json.Marshal(v)
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(b)
}

func setupWhatsAppHTTPTest(
	t *testing.T,
	bridge whatsapp.Bridge,
	senders []contract.PushSender,
	devOpts ...DeviceOption,
) (*engine.Engine, http.Handler, http.Handler, *waHTTPLogBuf) {
	t.Helper()
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	logs := &waHTTPLogBuf{}
	logger := slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelInfo}))
	if len(senders) == 0 {
		senders = []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}}
	}
	eng := engine.New(engine.Config{
		Mobile:               httpPixelVoice{},
		Version:              "test",
		APIBaseURL:           "https://10.42.0.40:8443",
		SPKIPin:              strings.Repeat("C", 43),
		Logger:               logger,
		WhatsApp:             bridge,
		WhatsAppChangesWait:  50 * time.Millisecond,
		WhatsAppBackoffBase:  15 * time.Millisecond,
		WhatsAppBackoffMax:   60 * time.Millisecond,
		WhatsAppUnlinkedPoll: 20 * time.Millisecond,
		WhatsAppLinkingPoll:  10 * time.Millisecond,
	}, fs, st, noopARI{}, senders, &sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })

	opts := append([]DeviceOption{
		WithKeepAlive(50 * time.Millisecond),
		WithPhonesNotHome([]netip.Addr{
			netip.MustParseAddr("10.42.0.1"),
			netip.MustParseAddr("10.42.0.25"),
			netip.MustParseAddr("10.42.0.66"),
			netip.MustParseAddr("10.42.1.23"),
		}),
	}, devOpts...)
	devH, err := NewDeviceHandler(eng, opts...)
	if err != nil {
		t.Fatal(err)
	}
	admH := NewAdminHandler(eng)
	return eng, devH, admH, logs
}

func enrollHTTPDevice(t *testing.T, devH, admH http.Handler, name string, platform contract.Platform, reg *contract.PushRegistration) contract.EnrollResponse {
	t.Helper()
	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: name})
	if rec.Code != http.StatusCreated {
		t.Fatalf("create code: %d %s", rec.Code, rec.Body.String())
	}
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &codeResp)

	rec = doReq(devH, http.MethodPost, contract.PathEnroll, homePhone, "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   platform,
		DeviceName: name,
		AppVersion: "1.7.0",
		Push:       reg,
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &enr)
	return enr
}

func doReqWithHeaders(h http.Handler, method, path, remoteAddr, token string, headers map[string]string, body any) *httptest.ResponseRecorder {
	var rBody *bytes.Reader
	if s, ok := body.(string); ok {
		rBody = bytes.NewReader([]byte(s))
	} else if body != nil {
		b, _ := json.Marshal(body)
		rBody = bytes.NewReader(b)
	} else {
		rBody = bytes.NewReader(nil)
	}
	req := httptest.NewRequest(method, path, rBody)
	req.RemoteAddr = remoteAddr
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func waTestSampleNow() time.Time { return time.Now().UTC().Truncate(time.Second) }

func waTestStatus(now time.Time) contract.WhatsAppStatus {
	linked := now.Add(-time.Hour)
	return contract.WhatsAppStatus{
		State:           contract.WhatsAppConnected,
		ReadReceipts:    true,
		Account:         &contract.WhatsAppAccount{NumberRedacted: contract.RedactNumber("+31612345678"), LinkedAt: linked, ShownAs: "Link server"},
		LastConnectedAt: &now,
		HistorySince:    &linked,
		UnreadChats:     1,
		UnreadMessages:  1,
		Limits:          contract.DefaultWhatsAppLimits,
	}
}

func TestWhatsAppHTTPAllRoutesOverRealUnixBridge(t *testing.T) {
	raw, err := os.ReadFile("../../api/fixtures/whatsapp_photo.json")
	var photo contract.WhatsAppPhoto
	if err != nil || json.Unmarshal(raw, &photo) != nil {
		t.Fatal("missing photo fixture")
	}
	now := waTestSampleNow()
	cur := contract.WhatsAppChangesCursor{Epoch: waHTTPEpoch, Seq: 12}.String()
	inMsg := contract.WhatsAppMessage{
		MessageID: waHTTPMsgIn, ChatID: waHTTPChatAnna, Version: 11, Direction: contract.DirectionInbound,
		Kind: contract.WhatsAppKindText, Text: "CANARY-HTTP-INBOUND-BODY", Status: contract.WhatsAppReceived, CreatedAt: now,
	}
	chat := contract.WhatsAppChat{
		ChatID: waHTTPChatAnna, Version: 12, Kind: contract.WhatsAppChatDirect, Name: "Anna de Vries",
		Phone: "+31612345678", Unread: 1, CanSend: true, LastActivityAt: now, LastMessage: &inMsg,
	}

	var nextSendStatus atomic.Value
	nextSendStatus.Store(contract.WhatsAppSent)
	var mu sync.Mutex
	var gotSend contract.WhatsAppBridgeSend
	var gotLookup contract.WhatsAppBridgeLookup
	var gotSendKey contract.WhatsAppBridgeSendKey
	var seenOps = map[contract.WhatsAppBridgeOp]int{}

	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		op, ok := contract.ParseWhatsAppBridgePath(r.URL.Path)
		if !ok {
			writeTestBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{Error: contract.ErrorBody{Code: contract.ErrNotFound, Message: "unknown"}})
			return
		}
		mu.Lock()
		seenOps[op]++
		mu.Unlock()
		body, _ := io.ReadAll(r.Body)

		switch op {
		case contract.BridgeOpStatus:
			writeTestBridgeJSON(w, http.StatusOK, waTestStatus(now))
		case contract.BridgeOpSettings:
			st := waTestStatus(now)
			st.ReadReceipts = false
			writeTestBridgeJSON(w, http.StatusOK, st)
		case contract.BridgeOpLink:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppLinkCode{Code: "2@EXAMPLE-QR-SECRET", ExpiresAt: now.Add(20 * time.Second)})
		case contract.BridgeOpUnlink:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppUnlinkResponse{
				Status:        contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits},
				RemoteRemoved: true,
			})
		case contract.BridgeOpChats:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppChatsResponse{Chats: []contract.WhatsAppChat{chat}, Cursor: cur})
		case contract.BridgeOpChat:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppChatResponse{Chat: chat})
		case contract.BridgeOpMessages:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppMessagesResponse{Chat: chat, Messages: []contract.WhatsAppMessage{inMsg}, Cursor: cur})
		case contract.BridgeOpMessage:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppMessageResponse{Message: inMsg})
		case contract.BridgeOpRead:
			c := chat
			c.Unread = 0
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppChatResponse{Chat: c})
		case contract.BridgeOpTyping:
			writeTestBridgeJSON(w, http.StatusOK, map[string]any{})
		case contract.BridgeOpPhoto:
			writeTestBridgeJSON(w, http.StatusOK, photo)
		case contract.BridgeOpSendPhoto:
			var req contract.WhatsAppBridgeSend
			if json.Unmarshal(body, &req) != nil || !bytes.Equal(req.JPEG, photo.JPEG) || req.ChatID != waHTTPChatAnna || req.Text != "" {
				t.Error("wrong photo send request")
			}
			msg := contract.WhatsAppMessage{MessageID: waHTTPMsgOut, ChatID: waHTTPChatAnna, Version: 12, Direction: contract.DirectionOutbound, Kind: contract.WhatsAppKindPhoto, PhotoAvailable: true, Status: contract.WhatsAppSent, Origin: contract.WhatsAppFromLink, SentBy: &contract.HandledBy{DeviceID: req.DeviceID, Name: req.DeviceName}, CreatedAt: now}
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeSent{Message: msg})
		case contract.BridgeOpSend:
			var req contract.WhatsAppBridgeSend
			_ = json.Unmarshal(body, &req)
			mu.Lock()
			gotSend = req
			mu.Unlock()
			st := nextSendStatus.Load().(contract.WhatsAppMessageStatus)
			msg := contract.WhatsAppMessage{
				MessageID: waHTTPMsgOut, ChatID: waHTTPChatAnna, Version: 12, Direction: contract.DirectionOutbound,
				Kind: contract.WhatsAppKindText, Text: req.Text, Status: st, Origin: contract.WhatsAppFromLink,
				SentBy: &contract.HandledBy{DeviceID: req.DeviceID, Name: req.DeviceName}, CreatedAt: now,
			}
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeSent{Message: msg, Replayed: true})
		case contract.BridgeOpSendLookup:
			var req contract.WhatsAppBridgeSendKey
			_ = json.Unmarshal(body, &req)
			mu.Lock()
			gotSendKey = req
			mu.Unlock()
			msg := contract.WhatsAppMessage{
				MessageID: waHTTPMsgOut, ChatID: waHTTPChatAnna, Version: 12, Direction: contract.DirectionOutbound,
				Kind: contract.WhatsAppKindText, Text: "On my way", Status: contract.WhatsAppSent, Origin: contract.WhatsAppFromLink,
				SentBy: &contract.HandledBy{DeviceID: req.DeviceID, Name: "iPhone Duo"}, CreatedAt: now,
			}
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppMessageResponse{Message: msg})
		case contract.BridgeOpSearch:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppSearchResponse{Hits: []contract.WhatsAppSearchHit{{Chat: chat, Message: &inMsg}}})
		case contract.BridgeOpLookup:
			var req contract.WhatsAppBridgeLookup
			_ = json.Unmarshal(body, &req)
			mu.Lock()
			gotLookup = req
			mu.Unlock()
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppLookupResponse{OnWhatsApp: true, Chat: &chat})
		case contract.BridgeOpChanges:
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeChanges{
				WhatsAppChanges: contract.WhatsAppChanges{
					Chats: []contract.WhatsAppChat{chat}, Messages: []contract.WhatsAppMessage{inMsg},
					RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
					Cursor: cur,
				},
				Notify: []contract.WhatsAppMessageID{waHTTPMsgIn},
				Status: waTestStatus(now),
				Typing: []contract.WhatsAppTypingEvent{},
				Live:   4,
			})
		}
	}))

	_, devH, admH, logs := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), nil)
	enr := enrollHTTPDevice(t, devH, admH, "iPhone Duo", contract.PlatformIOS, nil)
	tok, devID := enr.Credentials.APIToken, enr.Device.DeviceID

	checkNoStore := func(name string, rec *httptest.ResponseRecorder, wantCode int) {
		t.Helper()
		if rec.Code != wantCode {
			t.Fatalf("%s: status = %d %s, want %d", name, rec.Code, rec.Body.String(), wantCode)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "no-store" {
			t.Fatalf("%s: Cache-Control = %q, want no-store", name, cc)
		}
	}

	// 1. status (Tailscale allowed)
	checkNoStore("status", doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, tok, nil), http.StatusOK)
	// 2. settings (home LAN)
	checkNoStore("settings", doReq(devH, http.MethodPatch, contract.PathWhatsAppSettings, homePhone, tok, `{"read_receipts":false}`), http.StatusOK)
	// 3. link (home LAN, empty body and {})
	checkNoStore("link empty", doReq(devH, http.MethodPost, contract.PathWhatsAppLink, homePhone, tok, nil), http.StatusOK)
	checkNoStore("link {}", doReq(devH, http.MethodPost, contract.PathWhatsAppLink, homePhone, tok, `{}`), http.StatusOK)
	// 4. unlink (home LAN)
	checkNoStore("unlink", doReq(devH, http.MethodPost, contract.PathWhatsAppUnlink, homePhone, tok, `{"confirm":"unlink"}`), http.StatusOK)
	// 5. chats
	checkNoStore("chats", doReq(devH, http.MethodGet, contract.PathWhatsAppChats+"?limit=50", tailscalePeer, tok, nil), http.StatusOK)
	// 6. chat
	checkNoStore("chat", doReq(devH, http.MethodGet, contract.WhatsAppChatPath(contract.PathWhatsAppChat, waHTTPChatAnna), tailscalePeer, tok, nil), http.StatusOK)
	// 7. messages list
	checkNoStore("messages", doReq(devH, http.MethodGet, contract.WhatsAppChatPath(contract.PathWhatsAppChatMessages, waHTTPChatAnna)+"?limit=20", tailscalePeer, tok, nil), http.StatusOK)
	// 8. read
	checkNoStore("read", doReq(devH, http.MethodPost, contract.WhatsAppChatPath(contract.PathWhatsAppChatRead, waHTTPChatAnna), tailscalePeer, tok, contract.WhatsAppReadRequest{Through: waHTTPMsgIn}), http.StatusOK)
	// 9. typing (204)
	recTyping := doReq(devH, http.MethodPut, contract.WhatsAppChatPath(contract.PathWhatsAppChatTyping, waHTTPChatAnna), tailscalePeer, tok, contract.WhatsAppTypingRequest{State: contract.WhatsAppTyping})
	checkNoStore("typing", recTyping, http.StatusNoContent)
	if recTyping.Body.Len() != 0 {
		t.Fatalf("typing body = %q, want empty", recTyping.Body.String())
	}
	// 10. send: 201 when acknowledged, 202 when queued/uncertain; replayed stripped; DeviceID & normalized E.164/LF injected!
	recSend201 := doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok,
		map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey},
		contract.SendWhatsAppRequest{To: "06 1234 5678", Text: "CANARY-SEND-LINE1\r\nLINE2"})
	checkNoStore("send 201", recSend201, http.StatusCreated)
	if strings.Contains(recSend201.Body.String(), "replayed") {
		t.Fatalf("private replayed field leaked to device: %s", recSend201.Body.String())
	}
	mu.Lock()
	if gotSend.DeviceID != devID || gotSend.DeviceName != "iPhone Duo" || gotSend.To != "+31612345678" || gotSend.Text != "CANARY-SEND-LINE1\nLINE2" {
		t.Fatalf("bridge send payload = %+v", gotSend)
	}
	mu.Unlock()

	nextSendStatus.Store(contract.WhatsAppQueued)
	recSend202 := doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok,
		map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey},
		contract.SendWhatsAppRequest{ChatID: waHTTPChatAnna, Text: "Queued text"})
	checkNoStore("send 202", recSend202, http.StatusAccepted)

	// 11. message
	checkNoStore("message", doReq(devH, http.MethodGet, contract.WhatsAppMessagePath(contract.PathWhatsAppMessage, waHTTPMsgIn), tailscalePeer, tok, nil), http.StatusOK)
	// 12. send_lookup
	checkNoStore("send_lookup", doReq(devH, http.MethodGet, contract.WhatsAppSendPath(waHTTPIdempKey), tailscalePeer, tok, nil), http.StatusOK)
	mu.Lock()
	if gotSendKey.DeviceID != devID || gotSendKey.IdempotencyKey != waHTTPIdempKey {
		t.Fatalf("bridge send_lookup payload = %+v", gotSendKey)
	}
	mu.Unlock()
	// 13. search
	checkNoStore("search", doReq(devH, http.MethodPost, contract.PathWhatsAppSearch, tailscalePeer, tok, contract.WhatsAppSearchRequest{Query: "CANARY-QUERY-TERM"}), http.StatusOK)
	// 14. lookup: authenticated DeviceID + normalized E.164
	checkNoStore("lookup", doReq(devH, http.MethodPost, contract.PathWhatsAppLookup, tailscalePeer, tok, contract.WhatsAppLookupRequest{To: "+31 (0)6-1234-5678"}), http.StatusOK)
	mu.Lock()
	if gotLookup.DeviceID != devID || gotLookup.To != "+31612345678" {
		t.Fatalf("bridge lookup payload = %+v, want device=%s to=+31612345678", gotLookup, devID)
	}
	mu.Unlock()
	// 15. changes: strips private bridge fields (notify, status, typing, live)
	recChanges := doReq(devH, http.MethodGet, contract.PathWhatsAppChanges+"?since="+cur+"&limit=100", tailscalePeer, tok, nil)
	checkNoStore("changes", recChanges, http.StatusOK)
	var changesKeys map[string]json.RawMessage
	_ = json.Unmarshal(recChanges.Body.Bytes(), &changesKeys)
	for _, priv := range []string{"notify", "status", "typing", "live"} {
		if _, leaked := changesKeys[priv]; leaked {
			t.Fatalf("private bridge field %q leaked in GET /v1/whatsapp/changes", priv)
		}
	}

	photoPath := contract.WhatsAppMessagePath(contract.PathWhatsAppPhoto, waHTTPMsgIn)
	checkNoStore("fetch photo", doReq(devH, http.MethodGet, photoPath, tailscalePeer, tok, nil), http.StatusOK)
	checkNoStore("private photo", doReq(devH, http.MethodGet, photoPath, tailscalePeer, "", nil), http.StatusUnauthorized)
	headers := map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey}
	sendPhoto := contract.SendWhatsAppPhotoRequest{ChatID: waHTTPChatAnna, JPEG: photo.JPEG}
	checkNoStore("send photo", doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppPhotos, tailscalePeer, tok, headers, sendPhoto), http.StatusCreated)
	checkNoStore("never send photo as text", doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok, headers, sendPhoto), http.StatusBadRequest)
	checkNoStore("oversize body", doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppPhotos, tailscalePeer, tok, headers, strings.Repeat(" ", contract.MaxWhatsAppPhotoBodyBytes+1)), http.StatusRequestEntityTooLarge)
	sendPhoto.JPEG = nil
	sendPhoto.Text = "This caption is not a text"
	checkNoStore("missing photo", doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppPhotos, tailscalePeer, tok, headers, sendPhoto), http.StatusUnprocessableEntity)
	sendPhoto.JPEG = []byte("bad")
	checkNoStore("bad photo", doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppPhotos, tailscalePeer, tok, headers, sendPhoto), http.StatusUnprocessableEntity)
	path := contract.WhatsAppChatPath(contract.PathWhatsAppSuggestions, waHTTPChatAnna)
	checkNoStore("legacy consent", doReq(devH, http.MethodPost, path, tailscalePeer, tok, map[string]any{"message_id": waHTTPMsgIn}), http.StatusBadRequest)
	checkNoStore("other provider", doReq(devH, http.MethodPost, path, tailscalePeer, tok, map[string]any{"message_id": waHTTPMsgIn, "provider": "other"}), http.StatusBadRequest)
	suggest := contract.WhatsAppSuggestionsRequest{Provider: "openai", MessageID: waHTTPMsgIn}
	rec := doReq(devH, http.MethodPost, path, tailscalePeer, tok, suggest)
	checkNoStore("no model", rec, http.StatusOK)
	if strings.TrimSpace(rec.Body.String()) != `{"replies":[]}` {
		t.Error("suggestions without a model")
	}
	checkNoStore("unauthorized suggestions", doReq(devH, http.MethodPost, path, tailscalePeer, "", suggest), http.StatusUnauthorized)
	checkNoStore("no arbitrary prompt", doReq(devH, http.MethodPost, path, tailscalePeer, tok, map[string]any{"message_id": waHTTPMsgIn, "text": "hello"}), http.StatusBadRequest)
	// Confirm every single bridge operation was exercised!
	mu.Lock()
	for _, op := range contract.AllWhatsAppBridgeOps {
		if seenOps[op] == 0 {
			t.Errorf("bridge op %s was never called", op)
		}
	}
	mu.Unlock()

	// Privacy check: zero secrets/PII in logs.
	for _, secret := range []string{"CANARY-HTTP-INBOUND-BODY", "CANARY-SEND-LINE1", "CANARY-QUERY-TERM", "EXAMPLE-QR-SECRET", "+31612345678", tok} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("secret %q leaked into logs", secret)
		}
	}
}

func TestWhatsAppHomeLANFailClosedAndNetworkAccess(t *testing.T) {
	now := waTestSampleNow()
	var bridgeCalls atomic.Int32
	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		bridgeCalls.Add(1)
		switch r.URL.Path {
		case contract.BridgeOpSettings.Path():
			writeTestBridgeJSON(w, http.StatusOK, waTestStatus(now))
		case contract.BridgeOpLink.Path():
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppLinkCode{Code: "2@EXAMPLE-CODE", ExpiresAt: now.Add(20 * time.Second)})
		case contract.BridgeOpUnlink.Path():
			writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppUnlinkResponse{
				Status:        contract.WhatsAppStatus{State: contract.WhatsAppUnlinked, ReadReceipts: true, Limits: contract.DefaultWhatsAppLimits},
				RemoteRemoved: true,
			})
		}
	}))

	_, devH, admH, _ := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), nil)
	enr := enrollHTTPDevice(t, devH, admH, "iPhone Duo", contract.PlatformIOS, nil)
	tok := enr.Credentials.APIToken

	controlRoutes := []struct {
		name   string
		method string
		path   string
		body   string
	}{
		{"settings", http.MethodPatch, contract.PathWhatsAppSettings, `{"paused":true}`},
		{"link", http.MethodPost, contract.PathWhatsAppLink, `{}`},
		{"unlink", http.MethodPost, contract.PathWhatsAppUnlink, `{"confirm":"unlink"}`},
	}
	nonHomeAddrs := []struct {
		name string
		addr string
	}{
		{"tailscale ipv4", tailscalePeer},
		{"tailscale ipv6", "[fd7a:115c:a1e0::1]:1234"},
		{"subnet router", subnetRouter},
		{"home router", homeRouter},
		{"loopback", loopbackPeer},
	}

	for _, route := range controlRoutes {
		for _, peer := range nonHomeAddrs {
			rec := doReq(devH, route.method, route.path, peer.addr, tok, route.body)
			if rec.Code != http.StatusForbidden {
				t.Fatalf("%s from %s: status = %d %s, want 403", route.name, peer.name, rec.Code, rec.Body.String())
			}
			var er contract.ErrorResponse
			_ = json.Unmarshal(rec.Body.Bytes(), &er)
			if er.Error.Code != contract.ErrHomeLANOnly {
				t.Fatalf("%s from %s: code = %s, want home_lan_only", route.name, peer.name, er.Error.Code)
			}
		}
		// Public IP -> 403 forbidden.
		rec := doReq(devH, route.method, route.path, "203.0.113.5:1234", tok, route.body)
		var er contract.ErrorResponse
		_ = json.Unmarshal(rec.Body.Bytes(), &er)
		if rec.Code != http.StatusForbidden || er.Error.Code != contract.ErrForbidden {
			t.Fatalf("%s from public IP: %d %s, want 403 forbidden", route.name, rec.Code, rec.Body.String())
		}
	}
	if bridgeCalls.Load() != 0 {
		t.Fatalf("non-home control requests reached bridge %d times, want 0", bridgeCalls.Load())
	}

	// Unconfigured phonesNotHome MUST fail closed even for a home LAN phone!
	eng2, _, _, _ := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), nil)
	devFailClosed, err := NewDeviceHandler(eng2) // no WithPhonesNotHome
	if err != nil {
		t.Fatal(err)
	}
	adm2 := NewAdminHandler(eng2)
	enr2 := enrollHTTPDevice(t, devFailClosed, adm2, "Home Phone", contract.PlatformIOS, nil)
	for _, route := range controlRoutes {
		rec := doReq(devFailClosed, route.method, route.path, homePhone, enr2.Credentials.APIToken, route.body)
		var er contract.ErrorResponse
		_ = json.Unmarshal(rec.Body.Bytes(), &er)
		if rec.Code != http.StatusForbidden || er.Error.Code != contract.ErrHomeLANOnly {
			t.Fatalf("unconfigured not-home %s: %d %s, want 403 home_lan_only", route.name, rec.Code, rec.Body.String())
		}
	}
}

func TestWhatsAppAuthTokenRotationDisableRevokeAndMidFlight(t *testing.T) {
	now := waTestSampleNow()
	inBridge := make(chan struct{})
	releaseBridge := make(chan struct{})
	var holdOnce atomic.Bool

	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if holdOnce.CompareAndSwap(true, false) {
			close(inBridge)
			<-releaseBridge
		}
		writeTestBridgeJSON(w, http.StatusOK, waTestStatus(now))
	}))

	eng, devH, admH, _ := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), nil)
	enr := enrollHTTPDevice(t, devH, admH, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold", WhatsAppAlerts: true,
	})
	oldTok, devID := enr.Credentials.APIToken, enr.Device.DeviceID

	// Unauthenticated -> 401.
	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, homePhone, "", nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token status = %d, want 401", rec.Code)
	}

	// Rotate API token: old token rejected immediately, new token accepted immediately.
	rotRec := doReq(devH, http.MethodPost, contract.PathDeviceRotate, tailscalePeer, oldTok, contract.RotateRequest{APIToken: true})
	if rotRec.Code != http.StatusOK {
		t.Fatalf("rotate: %d %s", rotRec.Code, rotRec.Body.String())
	}
	var rot contract.RotateResponse
	_ = json.Unmarshal(rotRec.Body.Bytes(), &rot)
	newTok := rot.Credentials.APIToken

	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, oldTok, nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("old token after rotate = %d, want 401", rec.Code)
	}
	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, newTok, nil); rec.Code != http.StatusOK {
		t.Fatalf("new token after rotate = %d, want 200", rec.Code)
	}

	// Mid-flight disable while bridge call is running -> response withheld with 403 device_disabled!
	holdOnce.Store(true)
	resCh := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		resCh <- doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, newTok, nil)
	}()
	<-inBridge
	off := false
	if _, apiErr := eng.AdminUpdateDevice(context.Background(), devID, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal(apiErr)
	}
	close(releaseBridge)
	rec := <-resCh
	var er contract.ErrorResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &er)
	if rec.Code != http.StatusForbidden || er.Error.Code != contract.ErrDeviceDisabled {
		t.Fatalf("mid-flight disable: %d %s, want 403 device_disabled", rec.Code, rec.Body.String())
	}

	// Revoke device -> 401 unauthorized.
	if apiErr := eng.RevokeDevice(context.Background(), devID, true); apiErr != nil {
		t.Fatal(apiErr)
	}
	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, newTok, nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("revoked device = %d, want 401", rec.Code)
	}
}

func TestWhatsAppAdversarialRoutingValidationFencingAndCancellation(t *testing.T) {
	var bridgeHits atomic.Int32
	var mode atomic.Int32
	enteredSlow := make(chan struct{}, 4)
	canceledSeen := make(chan struct{}, 4)

	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		bridgeHits.Add(1)
		// Drain the JSON request body as the real bridge does so Go's HTTP/1.1
		// server starts its background reader and observes client disconnects.
		_, _ = io.Copy(io.Discard, r.Body)
		switch mode.Load() {
		case 1: // confirmed send_lookup fence: private 409 whatsapp_send_abandoned
			writeTestBridgeJSON(w, http.StatusConflict, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrWhatsAppSendAbandoned, Message: "UPSTREAM-PRIVATE-MSG"},
			})
		case 2: // ambiguous private 404 on send_lookup -> MUST become 503
			writeTestBridgeJSON(w, http.StatusNotFound, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrNotFound, Message: "route missing"},
			})
		case 3: // slow handler that waits for context cancel
			select {
			case enteredSlow <- struct{}{}:
			default:
			}
			<-r.Context().Done()
			select {
			case canceledSeen <- struct{}{}:
			default:
			}
		case 4: // 410 resync required
			writeTestBridgeJSON(w, http.StatusGone, contract.ErrorResponse{
				Error: contract.ErrorBody{Code: contract.ErrWhatsAppResyncRequired, Message: "UPSTREAM-PRIVATE-MSG"},
			})
		}
	}))

	cli := whatsapp.NewClient(sock, whatsapp.WithTimeout(150*time.Millisecond), whatsapp.WithSendAckWait(100*time.Millisecond))
	_, devH, admH, _ := setupWhatsAppHTTPTest(t, cli, nil)
	enr := enrollHTTPDevice(t, devH, admH, "iPhone Duo", contract.PlatformIOS, nil)
	tok := enr.Credentials.APIToken

	// 1. Unknown routes, encoded slashes, JIDs in path -> 404 without touching bridge.
	for _, p := range []string{
		"/v1/whatsapp/",
		"/v1/whatsapp/qr",
		"/v1/whatsapp/control",
		"/v1/whatsapp/sends",
		"/v1/whatsapp/chats/31612345678@s.whatsapp.net",
		"/v1/whatsapp/chats/" + string(waHTTPChatAnna) + "/extra",
		"/v1/whatsapp/messages/not-a-msg-id",
		"/v1/whatsapp/sends/not-a-uuid",
	} {
		rec := doReq(devH, http.MethodGet, p, tailscalePeer, tok, nil)
		if rec.Code != http.StatusNotFound || rec.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("path %s: %d cc=%q, want 404 no-store", p, rec.Code, rec.Header().Get("Cache-Control"))
		}
	}
	// Encoded %2F in RawPath -> 404.
	reqEnc := httptest.NewRequest(http.MethodGet, "/v1/whatsapp/chats/a/b", nil)
	reqEnc.URL.RawPath = "/v1/whatsapp/chats/a%2Fb"
	reqEnc.RemoteAddr = tailscalePeer
	reqEnc.Header.Set("Authorization", "Bearer "+tok)
	recEnc := httptest.NewRecorder()
	devH.ServeHTTP(recEnc, reqEnc)
	if recEnc.Code != http.StatusNotFound {
		t.Fatalf("encoded slash: %d, want 404", recEnc.Code)
	}

	// 2. Wrong HTTP methods -> 405 with Allow header.
	for _, tc := range []struct {
		method, path, wantAllow string
	}{
		{http.MethodPost, contract.PathWhatsAppStatus, http.MethodGet},
		{http.MethodGet, contract.PathWhatsAppSettings, http.MethodPatch},
		{http.MethodGet, contract.PathWhatsAppLink, http.MethodPost},
		{http.MethodGet, contract.PathWhatsAppUnlink, http.MethodPost},
		{http.MethodPost, contract.PathWhatsAppChats, http.MethodGet},
		{http.MethodDelete, contract.WhatsAppChatPath(contract.PathWhatsAppChat, waHTTPChatAnna), http.MethodGet},
		{http.MethodPost, contract.WhatsAppChatPath(contract.PathWhatsAppChatTyping, waHTTPChatAnna), http.MethodPut},
		{http.MethodGet, contract.PathWhatsAppMessages, http.MethodPost},
		{http.MethodGet, contract.PathWhatsAppSearch, http.MethodPost},
		{http.MethodGet, contract.PathWhatsAppLookup, http.MethodPost},
		{http.MethodPost, contract.PathWhatsAppChanges, http.MethodGet},
	} {
		rec := doReq(devH, tc.method, tc.path, homePhone, tok, nil)
		if rec.Code != http.StatusMethodNotAllowed || rec.Header().Get("Allow") != tc.wantAllow {
			t.Fatalf("%s %s: %d Allow=%q, want 405 %q", tc.method, tc.path, rec.Code, rec.Header().Get("Allow"), tc.wantAllow)
		}
	}

	// 3. Spoofed device_id in lookup or send body -> 400 bad_request (unknown field).
	recSpoofLookup := doReq(devH, http.MethodPost, contract.PathWhatsAppLookup, tailscalePeer, tok,
		`{"device_id":"11111111-2222-4333-8444-555555555555","to":"+31612345678"}`)
	if recSpoofLookup.Code != http.StatusBadRequest {
		t.Fatalf("spoofed lookup device_id = %d, want 400", recSpoofLookup.Code)
	}
	recSpoofSend := doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok,
		map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey},
		`{"device_id":"11111111-2222-4333-8444-555555555555","to":"+31612345678","text":"hi"}`)
	if recSpoofSend.Code != http.StatusBadRequest {
		t.Fatalf("spoofed send device_id = %d, want 400", recSpoofSend.Code)
	}

	// 4. Oversized body (> 8 KiB) -> 413 payload_too_large; missing Idempotency-Key -> 400; bad query -> 400/422.
	huge := `{"query":"` + strings.Repeat("a", contract.MaxRequestBodyBytes+10) + `"}`
	if rec := doReq(devH, http.MethodPost, contract.PathWhatsAppSearch, tailscalePeer, tok, huge); rec.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("oversized search = %d, want 413", rec.Code)
	}
	if rec := doReq(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok, `{"to":"+31612345678","text":"hi"}`); rec.Code != http.StatusBadRequest {
		t.Fatalf("missing idempotency key = %d, want 400", rec.Code)
	}
	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppChats+"?q=anna", tailscalePeer, tok, nil); rec.Code != http.StatusBadRequest {
		t.Fatalf("unknown query param = %d, want 400", rec.Code)
	}
	if rec := doReq(devH, http.MethodGet, contract.PathWhatsAppChanges, tailscalePeer, tok, nil); rec.Code != http.StatusUnprocessableEntity {
		t.Fatalf("missing since param = %d, want 422", rec.Code)
	}

	// None of the invalid requests above should have touched the bridge!
	if bridgeHits.Load() != 0 {
		t.Fatalf("invalid requests hit bridge %d times, want 0", bridgeHits.Load())
	}

	// 5. send_lookup confirmed 409 -> public 404; send 409 -> stays 409; send_lookup ambiguous 404 -> public 503.
	mode.Store(1)
	recFencedLookup := doReq(devH, http.MethodGet, contract.WhatsAppSendPath(waHTTPIdempKey), tailscalePeer, tok, nil)
	if recFencedLookup.Code != http.StatusNotFound || strings.Contains(recFencedLookup.Body.String(), "UPSTREAM-PRIVATE-MSG") {
		t.Fatalf("fenced send_lookup = %d %s, want 404 sanitized", recFencedLookup.Code, recFencedLookup.Body.String())
	}
	recFencedSend := doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok,
		map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey},
		contract.SendWhatsAppRequest{ChatID: waHTTPChatAnna, Text: "Hi"})
	if recFencedSend.Code != http.StatusConflict || strings.Contains(recFencedSend.Body.String(), "UPSTREAM-PRIVATE-MSG") {
		t.Fatalf("fenced send = %d %s, want 409 sanitized", recFencedSend.Code, recFencedSend.Body.String())
	}

	mode.Store(2)
	recAmbig404 := doReq(devH, http.MethodGet, contract.WhatsAppSendPath(waHTTPIdempKey), tailscalePeer, tok, nil)
	if recAmbig404.Code != http.StatusServiceUnavailable {
		t.Fatalf("ambiguous bridge 404 on send_lookup = %d %s, want 503", recAmbig404.Code, recAmbig404.Body.String())
	}

	// 6. 410 resync required on changes.
	mode.Store(4)
	cur := contract.WhatsAppChangesCursor{Epoch: waHTTPEpoch, Seq: 1}.String()
	recResync := doReq(devH, http.MethodGet, contract.PathWhatsAppChanges+"?since="+cur, tailscalePeer, tok, nil)
	if recResync.Code != http.StatusGone || strings.Contains(recResync.Body.String(), "UPSTREAM-PRIVATE-MSG") {
		t.Fatalf("resync = %d %s, want 410 sanitized", recResync.Code, recResync.Body.String())
	}

	// A send may be known even when its message is gone. Never turn
	// loss of history into permission to send it again.
	for op, rec := range map[string]*httptest.ResponseRecorder{
		"lookup": doReq(devH, http.MethodGet, contract.WhatsAppSendPath(waHTTPIdempKey), tailscalePeer, tok, nil),
		"send": doReqWithHeaders(devH, http.MethodPost, contract.PathWhatsAppMessages, tailscalePeer, tok,
			map[string]string{contract.HeaderIdempotencyKey: waHTTPIdempKey},
			contract.SendWhatsAppRequest{ChatID: waHTTPChatAnna, Text: "Hi"}),
	} {
		var reply contract.ErrorResponse
		if rec.Code != http.StatusGone || json.Unmarshal(rec.Body.Bytes(), &reply) != nil ||
			reply.Error.Code != contract.ErrWhatsAppResyncRequired || strings.Contains(rec.Body.String(), "UPSTREAM-PRIVATE-MSG") {
			t.Errorf("%s after history loss returned %d, want sanitized 410 whatsapp_resync_required", op, rec.Code)
		}
	}

	// 7. Slow bridge -> 503 on chats, 200 unavailable on status.
	mode.Store(3)
	recSlowChats := doReq(devH, http.MethodGet, contract.PathWhatsAppChats, tailscalePeer, tok, nil)
	if recSlowChats.Code != http.StatusServiceUnavailable || recSlowChats.Header().Get("Retry-After") == "" {
		t.Fatalf("slow chats = %d Retry-After=%q, want 503 with Retry-After", recSlowChats.Code, recSlowChats.Header().Get("Retry-After"))
	}
	recSlowStatus := doReq(devH, http.MethodGet, contract.PathWhatsAppStatus, tailscalePeer, tok, nil)
	var st contract.WhatsAppStatus
	_ = json.Unmarshal(recSlowStatus.Body.Bytes(), &st)
	if recSlowStatus.Code != http.StatusOK || st.State != contract.WhatsAppUnavailable {
		t.Fatalf("slow status = %d %+v, want 200 unavailable", recSlowStatus.Code, st)
	}

	// 8. Client request cancellation propagates to bridge Unix socket immediately.
	// Wait for the two earlier slow calls to finish canceling, then drain channels.
	for range 2 {
		<-enteredSlow
		<-canceledSeen
	}
	ctx, cancel := context.WithCancel(context.Background())
	reqCancel := httptest.NewRequest(http.MethodGet, contract.PathWhatsAppChats, nil).WithContext(ctx)
	reqCancel.RemoteAddr = tailscalePeer
	reqCancel.Header.Set("Authorization", "Bearer "+tok)
	done := make(chan struct{})
	go func() {
		devH.ServeHTTP(httptest.NewRecorder(), reqCancel)
		close(done)
	}()
	<-enteredSlow
	cancel()
	select {
	case <-canceledSeen:
	case <-time.After(time.Second):
		t.Fatal("client cancellation did not cancel upstream bridge request")
	}
	<-done
}

func TestWhatsAppHTTP2MultiplexedSSEAndRealAPNsFCMWirePayloads(t *testing.T) {
	now := waTestSampleNow()
	cur0 := contract.WhatsAppChangesCursor{Epoch: waHTTPEpoch, Seq: 10}.String()
	cur1 := contract.WhatsAppChangesCursor{Epoch: waHTTPEpoch, Seq: 12}.String()

	// Real APNs & FCM mock HTTPS servers to verify wire headers & JSON payloads!
	var apnsMu sync.Mutex
	var apnsReqs []struct {
		path    string
		headers http.Header
		body    []byte
	}
	apnsSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		apnsMu.Lock()
		apnsReqs = append(apnsReqs, struct {
			path    string
			headers http.Header
			body    []byte
		}{r.URL.Path, r.Header.Clone(), b})
		apnsMu.Unlock()
		w.WriteHeader(http.StatusOK)
	}))
	defer apnsSrv.Close()

	var fcmMu sync.Mutex
	var fcmBodies [][]byte
	fcmSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			writeTestBridgeJSON(w, http.StatusOK, map[string]any{"access_token": "tok-test", "expires_in": 3600})
			return
		}
		b, _ := io.ReadAll(r.Body)
		fcmMu.Lock()
		fcmBodies = append(fcmBodies, b)
		fcmMu.Unlock()
		writeTestBridgeJSON(w, http.StatusOK, map[string]string{"name": "projects/p/messages/1"})
	}))
	defer fcmSrv.Close()

	apnsSender, err := push.NewAPNsSender(push.APNsConfig{
		TeamID: "TEAM123456", KeyID: "KEY1234567", BundleID: "nl.digitalpals.link",
		PrivateKeyPEM: mustECKeyPEM(t), ProductionURL: apnsSrv.URL, SandboxURL: apnsSrv.URL,
		HTTPClient: apnsSrv.Client(),
	})
	if err != nil {
		t.Fatal(err)
	}
	fcmSender, err := push.NewFCMSender(push.FCMConfig{
		ServiceAccountJSON: mustServiceAccountJSON(t, fcmSrv.URL+"/token"),
		BaseURL:            fcmSrv.URL, TokenURL: fcmSrv.URL + "/token",
		HTTPClient: fcmSrv.Client(),
	})
	if err != nil {
		t.Fatal(err)
	}

	// Real Unix bridge emitting bootstrap cur0, then a live inbound message at cur1 once SSE is open.
	deliverLive := make(chan struct{})
	var delivered atomic.Bool
	inMsg := contract.WhatsAppMessage{
		MessageID: waHTTPMsgIn, ChatID: waHTTPChatAnna, Version: 11, Direction: contract.DirectionInbound,
		Kind: contract.WhatsAppKindText, Text: "CANARY-E2E-BODY-777", Status: contract.WhatsAppReceived, CreatedAt: now,
	}
	chat := contract.WhatsAppChat{
		ChatID: waHTTPChatAnna, Version: 12, Kind: contract.WhatsAppChatDirect, Name: "Anna de Vries",
		Phone: "+31612345678", Unread: 1, CanSend: true, LastActivityAt: now, LastMessage: &inMsg,
	}

	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case contract.BridgeOpStatus.Path():
			writeTestBridgeJSON(w, http.StatusOK, waTestStatus(now))
		case contract.BridgeOpChanges.Path():
			var req contract.WhatsAppBridgeChangesRequest
			_ = json.NewDecoder(r.Body).Decode(&req)
			if req.Since == "" {
				writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur0,
					},
					Notify: []contract.WhatsAppMessageID{}, Status: waTestStatus(now),
					Typing: []contract.WhatsAppTypingEvent{}, Live: 1,
				})
				return
			}
			if delivered.CompareAndSwap(false, true) {
				select {
				case <-deliverLive:
				case <-r.Context().Done():
					return
				}
				writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{chat}, Messages: []contract.WhatsAppMessage{inMsg},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur1,
					},
					Notify: []contract.WhatsAppMessageID{waHTTPMsgIn}, Status: waTestStatus(now),
					Typing: []contract.WhatsAppTypingEvent{}, Live: 2,
				})
				return
			}
			select {
			case <-r.Context().Done():
			case <-time.After(50 * time.Millisecond):
				writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeChanges{
					WhatsAppChanges: contract.WhatsAppChanges{
						Chats: []contract.WhatsAppChat{}, Messages: []contract.WhatsAppMessage{},
						RemovedChatIDs: []contract.WhatsAppChatID{}, RemovedMessageIDs: []contract.WhatsAppMessageID{},
						Cursor: cur1,
					},
					Notify: []contract.WhatsAppMessageID{}, Status: waTestStatus(now),
					Typing: []contract.WhatsAppTypingEvent{}, Live: 2,
				})
			}
		}
	}))

	eng, devH, admH, logs := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), []contract.PushSender{apnsSender, fcmSender})

	voipTok := strings.Repeat("aa", 32)
	alertTok := strings.Repeat("bb", 32)
	ios := enrollHTTPDevice(t, devH, admH, "iPhone Duo", contract.PlatformIOS, &contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: voipTok, Environment: contract.APNsProduction, AlertToken: alertTok,
	})
	android := enrollHTTPDevice(t, devH, admH, "Fold8", contract.PlatformAndroid, &contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold-e2e",
	})

	// Both existing devices opt in via PUT /v1/devices/self/push after GET /v1/whatsapp/status returns 200!
	// Drain the phone_added server.changed notice from enrolling the second device before testing WhatsApp pushes.
	eng.PushWait()
	apnsMu.Lock()
	apnsReqs = nil
	apnsMu.Unlock()
	fcmMu.Lock()
	fcmBodies = nil
	fcmMu.Unlock()

	if rec := doReq(devH, http.MethodPut, contract.PathDevicePush, tailscalePeer, ios.Credentials.APIToken, contract.PushRegistration{
		Provider: contract.PushAPNsVoIP, Token: voipTok, Environment: contract.APNsProduction, AlertToken: alertTok, WhatsAppAlerts: true,
	}); rec.Code != http.StatusOK {
		t.Fatalf("iOS opt-in: %d %s", rec.Code, rec.Body.String())
	}
	if rec := doReq(devH, http.MethodPut, contract.PathDevicePush, tailscalePeer, android.Credentials.APIToken, contract.PushRegistration{
		Provider: contract.PushFCM, Token: "fcm-fold-e2e", WhatsAppAlerts: true,
	}); rec.Code != http.StatusOK {
		t.Fatalf("Android opt-in: %d %s", rec.Code, rec.Body.String())
	}

	// Start real TLS HTTP/2 server (production ServeTLS + ServerTLSConfig).
	mat, err := tlsutil.LoadOrCreate(t.TempDir(), []string{"127.0.0.1"})
	if err != nil {
		t.Fatal(err)
	}
	rawLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: devH, TLSConfig: mat.ServerTLSConfig()}
	go func() { _ = srv.ServeTLS(rawLn, "", "") }()
	defer srv.Close()

	var dials atomic.Int64
	tr := &http.Transport{
		TLSClientConfig:   &tls.Config{InsecureSkipVerify: true, NextProtos: []string{"h2", "http/1.1"}},
		ForceAttemptHTTP2: true,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			dials.Add(1)
			return (&net.Dialer{}).DialContext(ctx, network, addr)
		},
	}
	defer tr.CloseIdleConnections()
	httpCli := &http.Client{Transport: tr, Timeout: 5 * time.Second}
	baseURL := "https://" + rawLn.Addr().String()

	// Open SSE stream over HTTP/2.
	sseCtx, sseCancel := context.WithCancel(context.Background())
	defer sseCancel()
	sseReq, _ := http.NewRequestWithContext(sseCtx, http.MethodGet, baseURL+contract.PathEvents, nil)
	sseReq.Header.Set("Authorization", "Bearer "+android.Credentials.APIToken)
	sseResp, err := httpCli.Do(sseReq)
	if err != nil {
		t.Fatal(err)
	}
	defer sseResp.Body.Close()
	if sseResp.ProtoMajor != 2 {
		t.Fatalf("SSE negotiated HTTP/%d, want HTTP/2", sseResp.ProtoMajor)
	}

	sc := bufio.NewScanner(sseResp.Body)
	readSSE := func() (string, string) {
		var evType, data string
		for sc.Scan() {
			line := sc.Text()
			if strings.HasPrefix(line, "event: ") {
				evType = strings.TrimPrefix(line, "event: ")
			} else if strings.HasPrefix(line, "data: ") {
				data = strings.TrimPrefix(line, "data: ")
			} else if line == "" && evType != "" {
				return evType, data
			}
		}
		return "", ""
	}
	if evType, _ := readSSE(); evType != string(contract.EventHello) {
		t.Fatalf("first event = %q, want hello", evType)
	}

	// Start fan-out loop and trigger live inbound message.
	eng.StartWhatsAppLoop()
	close(deliverLive)

	// Read whatsapp SSE events (status, chat hint, message hint) and verify zero PII!
	var sawChat, sawMsg bool
	for !(sawChat && sawMsg) {
		evType, data := readSSE()
		if evType == "" {
			t.Fatal("SSE stream ended before whatsapp hints arrived")
		}
		if strings.Contains(data, "CANARY-E2E-BODY-777") || strings.Contains(data, "+31612345678") {
			t.Fatalf("PII leaked into SSE stream: %s", data)
		}
		if evType == string(contract.EventWhatsApp) {
			var we contract.WhatsAppEvent
			if err := json.Unmarshal([]byte(data), &we); err != nil || we.Validate() != nil {
				t.Fatalf("invalid whatsapp SSE: %s (%v)", data, err)
			}
			if we.Kind == contract.WhatsAppEventChat && we.ChatID == waHTTPChatAnna {
				sawChat = true
			}
			if we.Kind == contract.WhatsAppEventMessage && we.MessageID == waHTTPMsgIn {
				sawMsg = true
			}
		}
	}

	// Multiplex a WhatsApp API request on the SAME HTTP/2 TCP connection!
	stReq, _ := http.NewRequest(http.MethodGet, baseURL+contract.PathWhatsAppStatus, nil)
	stReq.Header.Set("Authorization", "Bearer "+android.Credentials.APIToken)
	stResp, err := httpCli.Do(stReq)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = io.Copy(io.Discard, stResp.Body)
	stResp.Body.Close()
	if stResp.StatusCode != http.StatusOK || stResp.ProtoMajor != 2 || dials.Load() != 1 {
		t.Fatalf("multiplexed HTTP/2 status=%d proto=%d dials=%d", stResp.StatusCode, stResp.ProtoMajor, dials.Load())
	}

	// Wait for real APNs + FCM pushes and verify exact wire headers & payloads!
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		apnsMu.Lock()
		nA := len(apnsReqs)
		apnsMu.Unlock()
		fcmMu.Lock()
		nF := len(fcmBodies)
		fcmMu.Unlock()
		if nA >= 1 && nF >= 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	apnsMu.Lock()
	if len(apnsReqs) != 1 {
		t.Fatalf("APNs requests = %d, want 1", len(apnsReqs))
	}
	ar := apnsReqs[0]
	apnsMu.Unlock()
	if ar.path != "/3/device/"+alertTok {
		t.Fatalf("APNs path = %q, want alert token path (never VoIP)", ar.path)
	}
	if ar.headers.Get("apns-push-type") != "alert" || ar.headers.Get("apns-topic") != "nl.digitalpals.link" ||
		ar.headers.Get("apns-collapse-id") != "whatsapp.received:"+string(waHTTPChatAnna) {
		t.Fatalf("APNs alert headers = %v", ar.headers)
	}
	apnsAlert, err := contract.ParseAPNsAlertPayload(ar.body)
	if err != nil || apnsAlert.Kind != contract.PushWhatsAppReceived || apnsAlert.ChatID != waHTTPChatAnna ||
		apnsAlert.APS.Alert.Title != contract.WhatsAppAlertTitle || apnsAlert.APS.ThreadID != contract.APNsAlertThreadWhatsApp {
		t.Fatalf("APNs alert payload = %+v err=%v", apnsAlert, err)
	}
	if strings.Contains(string(ar.body), "CANARY-E2E-BODY-777") || strings.Contains(string(ar.body), "+31612345678") {
		t.Fatalf("PII leaked into APNs payload: %s", ar.body)
	}

	fcmMu.Lock()
	if len(fcmBodies) != 1 {
		t.Fatalf("FCM requests = %d, want 1", len(fcmBodies))
	}
	fb := fcmBodies[0]
	fcmMu.Unlock()
	if strings.Contains(string(fb), `"notification"`) {
		t.Fatalf("FCM payload contains notification block (must be data-only): %s", fb)
	}
	if strings.Contains(string(fb), "CANARY-E2E-BODY-777") || strings.Contains(string(fb), "+31612345678") {
		t.Fatalf("PII leaked into FCM payload: %s", fb)
	}
	var fcmEnv struct {
		Message struct {
			Data map[string]string `json:"data"`
		} `json:"message"`
	}
	if err := json.Unmarshal(fb, &fcmEnv); err != nil {
		t.Fatal(err)
	}
	pm, err := contract.ParseFCMData(fcmEnv.Message.Data)
	if err != nil || pm.Kind != contract.PushWhatsAppReceived || pm.ChatID != waHTTPChatAnna {
		t.Fatalf("FCM data = %+v err=%v", pm, err)
	}

	// Admin endpoints and logs must contain zero WhatsApp message content or phone numbers!
	for _, adminPath := range []string{contract.PathAdminHealth, contract.PathAdminDevices, contract.PathAdminCalls, contract.PathAdminSMS} {
		rec := doReq(admH, http.MethodGet, adminPath, "", "", nil)
		if rec.Code != http.StatusOK {
			t.Fatalf("admin %s = %d", adminPath, rec.Code)
		}
		if strings.Contains(rec.Body.String(), "CANARY-E2E-BODY-777") || strings.Contains(rec.Body.String(), string(waHTTPChatAnna)) {
			t.Fatalf("WhatsApp content leaked into %s: %s", adminPath, rec.Body.String())
		}
	}
	if strings.Contains(logs.String(), "CANARY-E2E-BODY-777") || strings.Contains(logs.String(), "+31612345678") {
		t.Fatalf("PII leaked into logs: %s", logs.String())
	}
}

func TestWhatsAppHTTP1SlowSendNotCancelledByBodyReadTimeout(t *testing.T) {
	origRead := whatsAppHTTPReadTimeout
	whatsAppHTTPReadTimeout = 50 * time.Millisecond
	t.Cleanup(func() { whatsAppHTTPReadTimeout = origRead })

	now := waTestSampleNow()
	sock := startTestBridgeSocket(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != contract.BridgeOpSend.Path() {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		var req contract.WhatsAppBridgeSend
		_ = json.NewDecoder(r.Body).Decode(&req)
		// Sleep past whatsAppHTTPReadTimeout (50ms) to verify the HTTP/1.1 read
		// deadline was cleared once the JSON body was read.
		select {
		case <-r.Context().Done():
			return
		case <-time.After(140 * time.Millisecond):
		}
		writeTestBridgeJSON(w, http.StatusOK, contract.WhatsAppBridgeSent{
			Message: contract.WhatsAppMessage{
				MessageID: waHTTPMsgOut,
				ChatID:    waHTTPChatAnna,
				Version:   21,
				Direction: contract.DirectionOutbound,
				Kind:      contract.WhatsAppKindText,
				Text:      req.Text,
				Status:    contract.WhatsAppSent,
				Origin:    contract.WhatsAppFromLink,
				SentBy:    &contract.HandledBy{DeviceID: req.DeviceID, Name: req.DeviceName},
				CreatedAt: now,
			},
		})
	}))

	_, devH, admH, _ := setupWhatsAppHTTPTest(t, whatsapp.NewClient(sock), nil)
	dev := enrollHTTPDevice(t, devH, admH, "HTTP1 Phone", contract.PlatformAndroid, nil)

	// Plain HTTP/1.1 test server (non-TLS) exercises net/http's HTTP/1.1 connReader.
	srv := httptest.NewServer(devH)
	defer srv.Close()

	key := "550e8400-e29b-41d4-a716-446655440099"
	body := `{"chat_id":"` + string(waHTTPChatAnna) + `","text":"delayed send"}`
	req, err := http.NewRequest(http.MethodPost, srv.URL+contract.PathWhatsAppMessages, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+dev.Credentials.APIToken)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set(contract.HeaderIdempotencyKey, key)

	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatalf("HTTP/1.1 slow send failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusCreated {
		raw, _ := io.ReadAll(resp.Body)
		t.Fatalf("HTTP/1.1 slow send status = %d body=%s, want 201", resp.StatusCode, raw)
	}
}

func mustECKeyPEM(t *testing.T) []byte {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		t.Fatal(err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}

func mustServiceAccountJSON(t *testing.T, tokenURL string) []byte {
	t.Helper()
	k, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		t.Fatal(err)
	}
	b, err := json.Marshal(map[string]string{
		"project_id":   "link-test-proj",
		"client_email": "push@link-test-proj.iam.gserviceaccount.com",
		"private_key":  string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})),
		"token_uri":    tokenURL,
	})
	if err != nil {
		t.Fatal(err)
	}
	return b
}
