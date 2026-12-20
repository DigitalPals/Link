package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
)

// Only the external messenger and phone infrastructure are simulated.
// The peer is a test binary from the other module, never a service binary.
func startE2EPeer(t *testing.T, dir string) func(string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	t.Cleanup(cancel)
	cmd := exec.CommandContext(ctx, filepath.Join(dir, "peer.test"), "-test.run=^TestWhatsAppE2EPeer$", "-test.timeout=40s")
	in, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal("peer input")
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal("peer output")
	}
	if cmd.Start() != nil {
		t.Fatal("cannot start WhatsApp peer")
	}
	t.Cleanup(func() {
		in.Close()
		if cmd.ProcessState == nil {
			cancel()
			_ = cmd.Wait()
		}
	})
	ack := bufio.NewScanner(out)
	if !ack.Scan() || ack.Text() != "ready" {
		t.Fatal("peer did not start or rejected private request checks")
	}
	return func(step string) {
		t.Helper()
		if _, err := fmt.Fprintln(in, step); err != nil || !ack.Scan() || ack.Text() != "ok" {
			t.Fatalf("peer failed at %s", step)
		}
		if step == "finish" {
			in.Close()
			// Drain test runner output without logging it.
			for ack.Scan() {
			}
			if cmd.Wait() != nil {
				t.Fatal("peer test failed")
			}
		}
	}
}

type e2eAlert struct {
	target  contract.PushTarget
	message contract.PushMessage
}

type e2eFCM chan e2eAlert

func (f e2eFCM) Provider() contract.PushProvider { return contract.PushFCM }
func (f e2eFCM) Send(ctx context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	if msg.Kind != contract.PushWhatsAppReceived {
		return nil
	}
	select {
	case f <- e2eAlert{target, msg}:
	case <-ctx.Done():
		return ctx.Err()
	}
	return nil
}

func (f e2eFCM) check(t *testing.T, device contract.DeviceID, chat contract.WhatsAppChatID) {
	t.Helper()
	select {
	case alert := <-f:
		if alert.target.DeviceID != device || alert.target.Token != "fixture-Alpha" {
			t.Fatal("wrong notification recipient")
		}
		data, err := alert.message.FCMData()
		if err != nil || len(data) != 5 || data["chat_id"] != string(chat) || data["kind"] != "whatsapp.received" ||
			data["v"] == "" || data["sent_at_ms"] == "" || data["expires_at"] == "" {
			t.Fatal("unexpected notification payload")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("missing private notification")
	}
}

type e2ePhone struct {
	id     contract.DeviceID
	t      *testing.T
	server *httptest.Server
	token  string
}

func (p e2ePhone) request(method, path, key string, body any) *http.Response {
	p.t.Helper()
	var raw []byte
	if s, ok := body.(string); ok {
		raw = []byte(s)
	} else if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			p.t.Fatal("cannot encode phone request")
		}
	}
	req, err := http.NewRequestWithContext(p.t.Context(), method, p.server.URL+path, bytes.NewReader(raw))
	if err != nil {
		p.t.Fatal("invalid phone request")
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if p.token != "" {
		req.Header.Set("Authorization", "Bearer "+p.token)
	}
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	resp, err := p.server.Client().Do(req)
	if err != nil {
		p.t.Fatal("phone request failed")
	}
	if resp.ProtoMajor != 2 || resp.TLS == nil || !resp.TLS.PeerCertificates[0].Equal(p.server.Certificate()) {
		resp.Body.Close()
		p.t.Fatal("unexpected HTTPS connection")
	}
	return resp
}

func (p e2ePhone) check(method, path, key string, body any, status int, out any) {
	p.t.Helper()
	resp := p.request(method, path, key, body)
	defer resp.Body.Close()
	if resp.StatusCode != status {
		p.t.Fatalf("%s returned %d, want %d", method, resp.StatusCode, status)
	}
	if resp.Header.Get("Cache-Control") != "no-store" {
		p.t.Fatal("cacheable response")
	}
	if status == 204 {
		return
	}
	if resp.Header.Get("Content-Type") != "application/json" {
		p.t.Fatal("unexpected response content type")
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, contract.WhatsAppBridgeMaxResponseBytes+1))
	if err != nil || len(data) > contract.WhatsAppBridgeMaxResponseBytes || !json.Valid(data) {
		p.t.Fatal("invalid JSON response")
	}
	if out != nil {
		dec := json.NewDecoder(bytes.NewReader(data))
		dec.DisallowUnknownFields()
		if dec.Decode(out) != nil {
			p.t.Fatal("unexpected public response fields")
		}
	}
	if status >= 400 {
		assertE2EPrivate(p.t, string(data))
	}
}

func (p e2ePhone) get(path string, out any) {
	p.t.Helper()
	p.check("GET", path, "", nil, 200, out)
}

func (p e2ePhone) reject(method, path, key string, body any, code contract.ErrorCode) {
	p.t.Helper()
	var response contract.ErrorResponse
	p.check(method, path, key, body, code.HTTPStatus(), &response)
	if response.Error.Code != code {
		p.t.Fatalf("expected %s", code)
	}
}

func assertE2EPrivate(t *testing.T, data string) {
	t.Helper()
	for _, marker := range []string{"E2E-", "31612345678", "31687654321", "31610000001", "Anna Push", "@s.whatsapp.net", "@g.us", "@lid"} {
		if strings.Contains(data, marker) {
			t.Fatal("private content outside authenticated history")
		}
	}
}

func e2eWait(t *testing.T, what string, ready func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !ready() {
		if time.Now().After(deadline) {
			t.Fatalf("timeout waiting for %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// Drain all events through both hints. Unknown fields in an otherwise
// valid hint can leak a preview, so decoding must be strict.
func e2eHints(t *testing.T, stream *bufio.Scanner, m contract.WhatsAppMessage) {
	t.Helper()
	var chat, message, wa bool
	for stream.Scan() {
		line := stream.Text()
		assertE2EPrivate(t, line)
		if strings.HasPrefix(line, "event: ") {
			wa = line == "event: whatsapp"
		}
		if wa && strings.HasPrefix(line, "data: ") {
			var event contract.WhatsAppEvent
			dec := json.NewDecoder(strings.NewReader(strings.TrimPrefix(line, "data: ")))
			dec.DisallowUnknownFields()
			if dec.Decode(&event) != nil || event.Validate() != nil {
				t.Fatal("unexpected WhatsApp event fields")
			}
			chat = chat || event.ChatID == m.ChatID
			message = message || event.MessageID == m.MessageID
			if chat && message {
				return
			}
		}
	}
	t.Fatal("stream ended before both hints arrived")
}

func (phone e2ePhone) status() contract.WhatsAppStatus {
	var s contract.WhatsAppStatus
	phone.get(contract.PathWhatsAppStatus, &s)
	return s
}

func (phone e2ePhone) send(key string, body contract.SendWhatsAppRequest, want int) contract.WhatsAppMessage {
	phone.t.Helper()
	var r contract.WhatsAppMessageResponse
	phone.check("POST", contract.PathWhatsAppMessages, key, body, want, &r)
	m := r.Message
	if m.SentBy == nil || m.SentBy.DeviceID != phone.id || m.SentBy.Name != "Alpha" || m.Text != body.Text || (body.ChatID != "" && m.ChatID != body.ChatID) {
		phone.t.Fatal("sender, destination or text mismatch")
	}
	return m
}

func (phone e2ePhone) lookup(key string, original contract.WhatsAppMessage, want contract.WhatsAppMessageStatus) {
	phone.t.Helper()
	var r contract.WhatsAppMessageResponse
	phone.get(contract.WhatsAppSendPath(key), &r)
	if r.Message.MessageID != original.MessageID || r.Message.Status != want || r.Message.SentBy == nil || r.Message.SentBy.DeviceID != phone.id {
		phone.t.Fatal("incorrect reconciliation")
	}
}

func TestWhatsAppDeviceE2E(t *testing.T) {
	dir := os.Getenv("LINK_WA_E2E_DIR")
	if dir == "" {
		t.Skip("run scripts/check-whatsapp-e2e.sh")
	}
	peer := startE2EPeer(t, dir)
	sock := filepath.Join(dir, "bridge.sock")
	if st, err := os.Lstat(sock); err != nil || st.Mode()&os.ModeSocket == 0 || st.Mode().Perm() != 0600 {
		t.Fatal("unsafe bridge socket")
	}

	stateDir := t.TempDir()
	fs, state, err := store.Open(stateDir)
	if err != nil {
		t.Fatal("cannot create phone store")
	}
	logs := &waHTTPLogBuf{}
	logger := slog.New(slog.NewJSONHandler(logs, nil))
	pushes := make(e2eFCM, 16)
	mux := http.NewServeMux()
	server := httptest.NewUnstartedServer(mux)
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	server.Client().Timeout = 25 * time.Second
	server.Client().CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	eng := engine.New(engine.Config{
		Mobile: httpPixelVoice{}, Version: "test", APIBaseURL: server.URL, SPKIPin: tlsutil.SPKIPin(server.Certificate()),
		Logger: logger, WhatsApp: whatsapp.NewClient(sock, whatsapp.WithLogger(logger)),
		WhatsAppSuggest: func(_ context.Context, chat whatsapp.ReplyContext) []string {
			if chat.Group || len(chat.Turns) != 2 || chat.Turns[0] != (whatsapp.Turn{From: "me", Text: "E2E-companion"}) || chat.Turns[1] != (whatsapp.Turn{From: "them", Text: "E2E-inbound"}) {
				t.Error("unexpected reply context")
				return nil
			}
			return []string{"E2E-suggestion"}
		},
		WhatsAppChangesWait: 100 * time.Millisecond, WhatsAppBackoffBase: 20 * time.Millisecond, WhatsAppBackoffMax: 100 * time.Millisecond,
	}, fs, state, noopARI{}, []contract.PushSender{pushes}, &sipconf.Writer{Path: filepath.Join(stateDir, "mobile_endpoints.conf")})
	eng.OnARIConnect(t.Context())
	defer eng.Close()
	dev, err := NewDeviceHandler(eng, WithPhonesNotHome([]netip.Addr{netip.MustParseAddr("10.42.0.1")}))
	if err != nil {
		t.Fatal("device handler")
	}
	mux.Handle("/", dev)
	admin := NewAdminHandler(eng)
	enroll := func(name string) contract.EnrollResponse {
		return enrollHTTPDevice(t, dev, admin, name, contract.PlatformAndroid, &contract.PushRegistration{Provider: contract.PushFCM, Token: "fixture-" + name})
	}
	a, b := enroll("Alpha"), enroll("Beta")
	phone := e2ePhone{a.Device.DeviceID, t, server, a.Credentials.APIToken}
	other := e2ePhone{b.Device.DeviceID, t, server, b.Credentials.APIToken}
	e2ePhone{t: t, server: server}.reject("GET", contract.PathWhatsAppStatus, "", nil, contract.ErrUnauthorized)
	if s := phone.status(); s.State != contract.WhatsAppConnected || !s.ReadReceipts {
		t.Fatal("missing paired account")
	}
	phone.check("PUT", contract.PathDevicePush, "", contract.PushRegistration{Provider: contract.PushFCM, Token: "fixture-Alpha", WhatsAppAlerts: true}, 200, nil)

	// The TLS listener is on loopback, which is deliberately off-LAN.
	phone.reject("PATCH", contract.PathWhatsAppSettings, "", `{"paused":true}`, contract.ErrHomeLANOnly)
	phone.reject("POST", contract.PathWhatsAppLink, "", nil, contract.ErrHomeLANOnly)
	phone.reject("POST", contract.PathWhatsAppUnlink, "", `{"confirm":"unlink"}`, contract.ErrHomeLANOnly)
	home := func(method, path string, body any, want int, out any) {
		t.Helper()
		rec := doReq(dev, method, path, homePhone, phone.token, body)
		if rec.Code != want || json.Unmarshal(rec.Body.Bytes(), out) != nil {
			t.Fatalf("home management returned %d, want %d", rec.Code, want)
		}
	}
	var conflict contract.ErrorResponse
	home("POST", contract.PathWhatsAppLink, nil, 409, &conflict)
	if conflict.Error.Code != contract.ErrWhatsAppAlreadyLinked {
		t.Fatal("paired device offered pairing")
	}

	stream := phone.request("GET", contract.PathEvents, "", nil)
	defer stream.Body.Close()
	scanner := bufio.NewScanner(stream.Body)
	if stream.StatusCode != 200 || !scanner.Scan() || !strings.HasPrefix(scanner.Text(), "id: ") || !scanner.Scan() || scanner.Text() != "event: hello" {
		t.Fatal("missing event stream greeting")
	}
	var before contract.WhatsAppChatsResponse
	phone.get(contract.PathWhatsAppChats, &before)
	if len(before.Chats) != 1 || before.Chats[0].LastMessage == nil || before.Chats[0].LastMessage.Origin != contract.WhatsAppFromPrimary {
		t.Fatal("companion message missing")
	}
	eng.StartWhatsAppLoop()
	stateJSON := func() []byte {
		data, err := os.ReadFile(filepath.Join(stateDir, "state.json"))
		if err != nil {
			t.Fatal("cannot read phone state")
		}
		assertE2EPrivate(t, string(data))
		return data
	}
	e2eWait(t, "initial cursor", func() bool {
		var doc struct {
			Cursor string `json:"whatsapp_cursor"`
		}
		return json.Unmarshal(stateJSON(), &doc) == nil && doc.Cursor == before.Cursor && doc.Cursor != ""
	})
	incoming := checkE2EInbox(t, phone, other, peer, scanner, pushes, before.Cursor)
	suggestPath := contract.WhatsAppChatPath(contract.PathWhatsAppSuggestions, incoming.ChatID)
	suggestReq := contract.WhatsAppSuggestionsRequest{Provider: "openai", MessageID: incoming.MessageID}
	var suggestions contract.WhatsAppSuggestions
	phone.check("POST", suggestPath, "", suggestReq, 200, &suggestions)
	if len(suggestions.Replies) != 1 || suggestions.Replies[0] != "E2E-suggestion" {
		t.Fatal("missing contextual reply")
	}
	interrupted := checkE2ERecovery(t, phone, other, peer, incoming)
	other.check("POST", suggestPath, "", suggestReq, 200, &suggestions)
	if suggestions.Replies == nil || len(suggestions.Replies) != 0 {
		t.Fatal("stale suggestion after another phone replied")
	}
	checkE2EDestinations(t, phone, peer, scanner, pushes)
	stateJSON()

	var settings contract.WhatsAppStatus
	home("PATCH", contract.PathWhatsAppSettings, `{"paused":true,"read_receipts":false}`, 200, &settings)
	if settings.State != contract.WhatsAppPaused || settings.ReadReceipts {
		t.Fatal("pause or privacy setting ignored")
	}
	phone.lookup(pendingKey, interrupted, contract.WhatsAppRead)
	reply := contract.SendWhatsAppRequest{ChatID: incoming.ChatID, Text: "E2E-paused"}
	phone.reject("POST", contract.PathWhatsAppMessages, "2fa95660-8825-4e31-b89c-6528fad0fa43", reply, contract.ErrWhatsAppPaused)
	home("PATCH", contract.PathWhatsAppSettings, `{"paused":false}`, 200, &settings)
	e2eWait(t, "resume", func() bool { return phone.status().State == contract.WhatsAppConnected })
	off := false
	if _, apiErr := eng.AdminUpdateDevice(t.Context(), b.Device.DeviceID, contract.AdminUpdateDeviceRequest{Enabled: &off}); apiErr != nil {
		t.Fatal("disable device")
	}
	other.reject("GET", contract.PathWhatsAppChats, "", nil, contract.ErrDeviceDisabled)
	if eng.RevokeDevice(t.Context(), b.Device.DeviceID, true) != nil {
		t.Fatal("revoke device")
	}
	other.reject("GET", contract.PathWhatsAppChats, "", nil, contract.ErrUnauthorized)
	var unlinked contract.WhatsAppUnlinkResponse
	home("POST", contract.PathWhatsAppUnlink, `{"confirm":"unlink"}`, 200, &unlinked)
	if !unlinked.RemoteRemoved || unlinked.Status.State != contract.WhatsAppUnlinked {
		t.Fatal("unlink failed")
	}
	phone.reject("GET", contract.PathWhatsAppChats, "", nil, contract.ErrWhatsAppNotLinked)
	phone.reject("GET", contract.WhatsAppSendPath(pendingKey), "", nil, contract.ErrWhatsAppNotLinked)
	peer("finish")
	eng.PushWait()
	if len(pushes) != 0 {
		t.Fatal("duplicate, historical or outgoing notification")
	}
	stateJSON()
	assertE2EPrivate(t, logs.String())
	if strings.Contains(logs.String(), phone.token) || strings.Contains(logs.String(), other.token) {
		t.Fatal("credentials in logs")
	}
	if os.WriteFile(filepath.Join(dir, "passed"), nil, 0600) != nil {
		t.Fatal("cannot mark completion")
	}
}

func checkE2EInbox(t *testing.T, phone, other e2ePhone, peer func(string), scanner *bufio.Scanner, pushes e2eFCM, cursor string) contract.WhatsAppMessage {
	peer("inbound")
	var live contract.WhatsAppChanges
	phone.get(contract.PathWhatsAppChanges+"?since="+url.QueryEscape(cursor), &live)
	if live.Validate() != nil {
		t.Fatal("invalid changes feed")
	}
	if len(live.Messages) != 1 || len(live.Chats) != 1 || live.Chats[0].Unread != 1 || live.Messages[0].Text != "E2E-inbound" {
		t.Fatal("missing or duplicate inbound change")
	}
	incoming := live.Messages[0]
	direct := incoming.ChatID
	e2eHints(t, scanner, incoming)
	pushes.check(t, phone.id, direct)
	if s := phone.status(); s.UnreadChats != 1 || s.UnreadMessages != 1 {
		t.Fatal("wrong unread counts")
	}
	history := contract.WhatsAppChatPath(contract.PathWhatsAppChatMessages, direct)
	var page, older contract.WhatsAppMessagesResponse
	phone.get(history+"?limit=1", &page)
	if len(page.Messages) != 1 || page.Messages[0].MessageID != incoming.MessageID || page.NextBefore == "" {
		t.Fatal("first page")
	}
	other.get(history+"?before="+url.QueryEscape(page.NextBefore), &older)
	if len(older.Messages) != 1 || older.Messages[0].Origin != contract.WhatsAppFromPrimary || older.Messages[0].SentBy != nil || older.NextBefore != "" {
		t.Fatal("companion attribution or paging")
	}
	if older.HistoryBefore == "" || older.Validate() != nil {
		t.Fatal("no cursor to request earlier messages")
	}
	var imported contract.WhatsAppMessagesResponse
	other.get(history+"?before="+url.QueryEscape(older.HistoryBefore), &imported)
	if len(imported.Messages) != 1 || imported.Messages[0].Text != "E2E-archive" || imported.Validate() != nil {
		t.Fatal("older page did not reach the requesting phone")
	}
	var archive contract.WhatsAppSearchResponse
	phone.check("POST", contract.PathWhatsAppSearch, "", `{"query":"archive"}`, 200, &archive)
	if len(archive.Hits) != 1 || archive.Hits[0].Message == nil || archive.Hits[0].Message.MessageID != imported.Messages[0].MessageID || phone.status().UnreadMessages != 1 {
		t.Fatal("import not shared, searchable or silent")
	}
	query := `{"query":"inbound"}`
	phone.reject("POST", contract.PathWhatsAppSearch, "", query+strings.Repeat(" ", contract.MaxRequestBodyBytes+1-len(query)), contract.ErrPayloadTooLarge)
	var hits contract.WhatsAppSearchResponse
	phone.check("POST", contract.PathWhatsAppSearch, "", query+strings.Repeat(" ", contract.MaxRequestBodyBytes-len(query)), 200, &hits)
	if len(hits.Hits) != 1 || hits.Hits[0].Message == nil || hits.Hits[0].Message.MessageID != incoming.MessageID {
		t.Fatal("search result")
	}
	phone.check("PUT", contract.WhatsAppChatPath(contract.PathWhatsAppChatTyping, direct), "", `{"state":"typing"}`, 204, nil)
	var read contract.WhatsAppChatResponse
	phone.check("POST", contract.WhatsAppChatPath(contract.PathWhatsAppChatRead, direct), "", contract.WhatsAppReadRequest{Through: incoming.MessageID}, 200, &read)
	if read.Chat.Unread != 0 || phone.status().UnreadMessages != 0 {
		t.Fatal("read did not clear unread count")
	}
	peer("seen")

	return incoming
}

const (
	pendingKey = "144e55fd-23a5-4db4-b91d-84a3fdac94b3"
	groupKey   = "4f02c671-39d5-40c1-bc1a-0c1db08a69a2"
	newKey     = "65df56fd-56c4-4328-9767-bcffbfa8b4e6"
	newNumber  = "+31687654321"
)

func checkE2ERecovery(t *testing.T, phone, other e2ePhone, peer func(string), incoming contract.WhatsAppMessage) contract.WhatsAppMessage {
	direct := incoming.ChatID
	reply := contract.SendWhatsAppRequest{ChatID: direct, Text: "E2E-direct"}
	pending := contract.SendWhatsAppRequest{ChatID: direct, Text: "E2E-pending"}
	phone.reject("POST", contract.PathWhatsAppMessages, waHTTPIdempKey, map[string]string{"chat_id": string(direct), "text": reply.Text, "device_id": string(other.id)}, contract.ErrBadRequest)
	phone.reject("POST", contract.PathWhatsAppMessages, waHTTPIdempKey, contract.SendWhatsAppRequest{ChatID: "arbitrary@g.us", Text: reply.Text}, contract.ErrInvalidField)
	sent := phone.send(waHTTPIdempKey, reply, 201)
	if phone.send(waHTTPIdempKey, reply, 201).MessageID != sent.MessageID {
		t.Fatal("send replay changed identity")
	}
	phone.reject("POST", contract.PathWhatsAppMessages, waHTTPIdempKey, pending, contract.ErrIdempotencyKeyReused)
	// The same key on a different device has no result. Its lookup fences
	// only that device's late POST, leaving the original phone's key intact.
	other.reject("GET", contract.WhatsAppSendPath(waHTTPIdempKey), "", nil, contract.ErrNotFound)
	other.reject("POST", contract.PathWhatsAppMessages, waHTTPIdempKey, reply, contract.ErrWhatsAppSendAbandoned)
	phone.lookup(waHTTPIdempKey, sent, contract.WhatsAppSent)

	// Exercise both body limits with a generated picture larger than a
	// text request. Verify the second phone can read it after a restart.
	const photoKey = "4d031e07-4c20-48eb-866a-1e9e84cc7c6f"
	pic := image.NewGray(image.Rect(0, 0, 320, 240))
	for i := range pic.Pix {
		pic.Pix[i] = byte(i*i + i/37)
	}
	var jpegData bytes.Buffer
	if jpeg.Encode(&jpegData, pic, nil) != nil || jpegData.Len() <= contract.WhatsAppBridgeMaxRequestBytes {
		t.Fatal("expected a full-size test photo")
	}
	photoReq := contract.SendWhatsAppPhotoRequest{ChatID: direct, JPEG: jpegData.Bytes(), Text: "E2E-photo"}
	var sentPhoto contract.WhatsAppMessageResponse
	phone.check("POST", contract.PathWhatsAppPhotos, photoKey, photoReq, 201, &sentPhoto)
	if sentPhoto.Message.Kind != contract.WhatsAppKindPhoto || !sentPhoto.Message.PhotoAvailable || sentPhoto.Message.Text != photoReq.Text {
		t.Fatal("photo send did not preserve caption or availability")
	}
	phone.reject("POST", contract.PathWhatsAppMessages, photoKey, contract.SendWhatsAppRequest{ChatID: direct, Text: photoReq.Text}, contract.ErrIdempotencyKeyReused)
	interrupted := phone.send(pendingKey, pending, 202)
	phone.lookup(pendingKey, interrupted, contract.WhatsAppSending)
	peer("stop")
	if phone.status().State != contract.WhatsAppUnavailable {
		t.Fatal("missing service not reported")
	}
	phone.reject("GET", contract.WhatsAppSendPath(pendingKey), "", nil, contract.ErrWhatsAppUnavailable)
	phone.get(contract.PathCallsActive, nil)
	phone.get(contract.PathSMSMessages, nil)
	peer("restart")
	if phone.status().State != contract.WhatsAppConnected {
		t.Fatal("session did not survive restart")
	}
	if phone.send(waHTTPIdempKey, reply, 201).MessageID != sent.MessageID {
		t.Fatal("durable replay changed identity")
	}
	phone.lookup(photoKey, sentPhoto.Message, contract.WhatsAppSent)
	var replay contract.WhatsAppMessageResponse
	phone.check("POST", contract.PathWhatsAppPhotos, photoKey, photoReq, 201, &replay)
	if replay.Message.MessageID != sentPhoto.Message.MessageID {
		t.Fatal("different photo after restart")
	}
	var downloaded contract.WhatsAppPhoto
	other.get(contract.WhatsAppMessagePath(contract.PathWhatsAppPhoto, sentPhoto.Message.MessageID), &downloaded)
	if !bytes.Equal(downloaded.JPEG, photoReq.JPEG) {
		t.Fatal("other phone did not retrieve the original photo")
	}
	phone.lookup(pendingKey, interrupted, contract.WhatsAppUncertain)
	peer("receipt")
	phone.lookup(pendingKey, interrupted, contract.WhatsAppRead)
	var message contract.WhatsAppMessageResponse
	phone.get(contract.WhatsAppMessagePath(contract.PathWhatsAppMessage, incoming.MessageID), &message)
	if message.Message.Text != incoming.Text {
		t.Fatal("history did not survive restart")
	}

	return interrupted
}

func checkE2EDestinations(t *testing.T, phone e2ePhone, peer func(string), scanner *bufio.Scanner, pushes e2eFCM) {
	peer("group")
	var group contract.WhatsAppChat
	e2eWait(t, "eligible group", func() bool {
		var chats contract.WhatsAppChatsResponse
		phone.get(contract.PathWhatsAppChats, &chats)
		for _, chat := range chats.Chats {
			if chat.Kind == contract.WhatsAppChatGroup && chat.CanSend && chat.Members == 2 {
				group = chat
				return true
			}
		}
		return false
	})
	if group.Phone != "" || group.LastMessage == nil || group.LastMessage.Sender == nil || group.LastMessage.Sender.Phone != "+31612345678" || group.Unread != 1 {
		t.Fatal("group sender or unread count")
	}
	e2eHints(t, scanner, *group.LastMessage)
	pushes.check(t, phone.id, group.ChatID)
	phone.send(groupKey, contract.SendWhatsAppRequest{ChatID: group.ChatID, Text: "E2E-reply"}, 201)
	var found contract.WhatsAppLookupResponse
	phone.check("POST", contract.PathWhatsAppLookup, "", contract.WhatsAppLookupRequest{To: newNumber}, 200, &found)
	if !found.OnWhatsApp || found.Chat != nil {
		t.Fatal("new recipient lookup")
	}
	// Go's HTML escaping expands every scalar to six bytes in both JSON hops.
	newChat := phone.send(newKey, contract.SendWhatsAppRequest{To: newNumber, Text: strings.Repeat("<", contract.MaxWhatsAppTextChars)}, 201)
	var chat contract.WhatsAppChatResponse
	phone.get(contract.WhatsAppChatPath(contract.PathWhatsAppChat, newChat.ChatID), &chat)
	if chat.Chat.Phone != newNumber || chat.Chat.Kind != contract.WhatsAppChatDirect {
		t.Fatal("new chat destination")
	}
}
