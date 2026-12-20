package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

// The bridge harness: a real service on a real encrypted store, its bridge
// on a real Unix socket, and a fake WhatsApp messenger that never touches
// the network. Every identity here is invented (protocol_identity_test.go).

// linkFake is fakeWAClient plus the messenger half of the protocol adapter.
type linkFake struct {
	*fakeWAClient

	m           sync.Mutex
	ownLID      types.JID
	lidToPN     map[types.JID]types.JID
	pnToLID     map[types.JID]types.JID
	contacts    map[types.JID]types.ContactInfo
	registered  map[string]types.JID // "+E164" -> LID (EmptyJID: registered without one)
	groups      map[types.JID]*types.GroupInfo
	markReads   []markReadCall
	presence    []chatPresenceCall
	lookupCalls int
	logoutCount int
	logoutErr   error
	// onLookup runs inside IsOnWhatsApp (a slow lookup); onLogout before
	// the logout's answer (its error refuses the logout).
	onLookup  func()
	onHistory func(*types.MessageInfo) error
	onLogout  func(ctx context.Context) error
	presences []types.Presence
}

var _ waMessenger = (*linkFake)(nil)

func newLinkFake(dev *store.Device) *linkFake {
	return &linkFake{
		fakeWAClient: newFakeWAClient(dev),
		ownLID:       testOwnLID,
		lidToPN:      map[types.JID]types.JID{},
		pnToLID:      map[types.JID]types.JID{},
		contacts:     map[types.JID]types.ContactInfo{},
		registered:   map[string]types.JID{},
		groups:       map[types.JID]*types.GroupInfo{},
	}
}

func (f *linkFake) addLIDMapping(lid, pn types.JID) {
	f.m.Lock()
	defer f.m.Unlock()
	f.lidToPN[lid.ToNonAD()] = pn.ToNonAD()
	f.pnToLID[pn.ToNonAD()] = lid.ToNonAD()
}

func (f *linkFake) setContact(jid types.JID, info types.ContactInfo) {
	f.m.Lock()
	defer f.m.Unlock()
	info.Found = true
	f.contacts[jid.ToNonAD()] = info
}

func (f *linkFake) GetLID() types.JID {
	if f.IsStoreDeleted() {
		return types.EmptyJID
	}
	return f.ownLID
}

func (f *linkFake) GetPNForLID(_ context.Context, lid types.JID) (types.JID, error) {
	f.m.Lock()
	defer f.m.Unlock()
	return f.lidToPN[lid.ToNonAD()], nil
}

func (f *linkFake) GetLIDForPN(_ context.Context, pn types.JID) (types.JID, error) {
	f.m.Lock()
	defer f.m.Unlock()
	return f.pnToLID[pn.ToNonAD()], nil
}

func (f *linkFake) PutLIDMapping(_ context.Context, lid, pn types.JID) error {
	f.addLIDMapping(lid, pn)
	return nil
}

func (f *linkFake) GetContact(_ context.Context, user types.JID) (types.ContactInfo, error) {
	f.m.Lock()
	defer f.m.Unlock()
	return f.contacts[user.ToNonAD()], nil
}

func (f *linkFake) IsOnWhatsApp(_ context.Context, phones []string) ([]types.IsOnWhatsAppResponse, error) {
	f.m.Lock()
	hook := f.onLookup
	f.m.Unlock()
	if hook != nil {
		hook()
	}
	f.m.Lock()
	f.lookupCalls++
	var out []types.IsOnWhatsAppResponse
	var maps [][2]types.JID
	for _, p := range phones {
		lid, ok := f.registered[p]
		pn := types.NewJID(strings.TrimPrefix(p, "+"), types.DefaultUserServer)
		out = append(out, types.IsOnWhatsAppResponse{Query: p, JID: pn, IsIn: ok})
		if ok && !lid.IsEmpty() {
			maps = append(maps, [2]types.JID{lid, pn})
		}
	}
	f.m.Unlock()
	for _, m := range maps {
		f.addLIDMapping(m[0], m[1])
	}
	return out, nil
}

func (f *linkFake) GetGroupInfo(_ context.Context, jid types.JID) (*types.GroupInfo, error) {
	f.m.Lock()
	defer f.m.Unlock()
	g, ok := f.groups[jid]
	if !ok {
		return nil, whatsmeow.ErrGroupNotFound
	}
	cp := *g
	return &cp, nil
}

func (f *linkFake) GetJoinedGroups(context.Context) ([]*types.GroupInfo, error) {
	f.m.Lock()
	defer f.m.Unlock()
	var out []*types.GroupInfo
	for _, g := range f.groups {
		cp := *g
		out = append(out, &cp)
	}
	return out, nil
}

func (f *linkFake) MarkRead(_ context.Context, ids []types.MessageID, ts time.Time, chat, sender types.JID, rt ...types.ReceiptType) error {
	f.m.Lock()
	defer f.m.Unlock()
	c := markReadCall{ids: append([]types.MessageID(nil), ids...), timestamp: ts, chat: chat, sender: sender}
	if len(rt) > 0 {
		c.receiptType = rt[0]
	}
	f.markReads = append(f.markReads, c)
	return nil
}

func (f *linkFake) SendChatPresence(_ context.Context, jid types.JID, state types.ChatPresence, media types.ChatPresenceMedia) error {
	f.m.Lock()
	defer f.m.Unlock()
	f.presence = append(f.presence, chatPresenceCall{jid: jid, state: state, media: media})
	return nil
}

func (f *linkFake) SendPresence(_ context.Context, p types.Presence) error {
	f.m.Lock()
	defer f.m.Unlock()
	f.presences = append(f.presences, p)
	return nil
}

func (f *linkFake) Logout(ctx context.Context) error {
	f.m.Lock()
	f.logoutCount++
	err := f.logoutErr
	hook := f.onLogout
	f.m.Unlock()
	if err == nil && hook != nil {
		err = hook(ctx)
	}
	if err != nil {
		return err
	}
	f.Disconnect()
	// Delete clears the device's ID and stores in place. Serialize it
	// with GetJID and IsStoreDeleted while the phone polls for changes.
	f.fakeWAClient.mu.Lock()
	defer f.fakeWAClient.mu.Unlock()
	return f.dev.Delete(ctx)
}

func (f *linkFake) sends() int {
	f.fakeWAClient.mu.Lock()
	defer f.fakeWAClient.mu.Unlock()
	return f.sendCount
}

func (f *linkFake) connects() int {
	f.fakeWAClient.mu.Lock()
	defer f.fakeWAClient.mu.Unlock()
	return f.connectCount
}

func (f *linkFake) reads() []markReadCall {
	f.m.Lock()
	defer f.m.Unlock()
	return append([]markReadCall(nil), f.markReads...)
}

// ---------------------------------------------------------------------------

type harnessOpts struct {
	sock     string // the bridge socket; a private temporary one when empty
	now      func() time.Time
	unpaired bool
	setup    func(*linkFake)
	tune     func(*serviceOptions)
}

type harness struct {
	t      *testing.T
	opts   harnessOpts
	cfg    secretConfig
	dbKey  string
	dbPath string
	dir    string
	sock   string
	svc    *service
	bridge *bridgeServer
	hc     *http.Client

	mu      sync.Mutex
	clients []*linkFake
}

func newHarness(t *testing.T, opts harnessOpts) *harness {
	t.Helper()
	dbKey, _, _, cfg := testSecretFixture(t, testOwnPhoneDigits)
	h := &harness{t: t, opts: opts, cfg: cfg, dbKey: dbKey}
	st, dbPath := openTestStoreAndDBPath(t, dbKey)
	h.dbPath = dbPath
	if !opts.unpaired {
		saveSyntheticDevice(t, st, testOwnADPN)
	}
	h.dir = filepath.Join(t.TempDir(), "run")
	if err := os.Mkdir(h.dir, 0o700); err != nil {
		t.Fatal(err)
	}
	h.sock = filepath.Join(h.dir, "bridge.sock")
	if opts.sock != "" {
		h.sock = opts.sock
	}
	h.start(st)
	t.Cleanup(h.stop)
	if !opts.unpaired {
		waitForState(t, h.svc, StateReady, 3*time.Second)
	}
	return h
}

func (h *harness) start(st *sessionStore) {
	h.t.Helper()
	o := serviceOptions{
		store:             st,
		identity:          h.cfg.identity,
		now:               h.opts.now,
		reconnectMinDelay: 10 * time.Millisecond,
		reconnectMaxDelay: 40 * time.Millisecond,
		sendAckWait:       2 * time.Second,
		newClient: func(dev *store.Device) waClient {
			f := newLinkFake(dev)
			f.onConnect = func(_ context.Context, c *fakeWAClient, _ int) error {
				c.mu.Lock()
				paired := c.dev != nil && c.dev.ID != nil
				c.mu.Unlock()
				if paired { // an unpaired device only shows QR codes
					c.emit(&events.Connected{})
				}
				return nil
			}
			if h.opts.setup != nil {
				h.opts.setup(f)
			}
			h.mu.Lock()
			h.clients = append(h.clients, f)
			h.mu.Unlock()
			return f
		},
	}
	if h.opts.tune != nil {
		h.opts.tune(&o)
	}
	svc, err := newService(context.Background(), o)
	if err != nil {
		h.t.Fatalf("newService: %v", err)
	}
	h.svc = svc
	b, err := startBridgeServer(h.sock, uint32(os.Geteuid()), svc)
	if err != nil {
		h.t.Fatalf("startBridgeServer: %v", err)
	}
	h.bridge = b
	h.hc = unixHTTPClient(h.sock, 30*time.Second)
}

func (h *harness) stop() {
	if h.svc == nil {
		return
	}
	h.svc.stopping()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	_ = h.bridge.Shutdown(ctx)
	cancel()
	_ = h.svc.Close()
	h.svc = nil
}

// restart stops the service and starts it again on the same store, as a
// service restart (or a crash after durable writes) would.
func (h *harness) restart() {
	h.t.Helper()
	h.stop()
	st, err := openSessionStore(context.Background(), h.dbPath, h.dbKey)
	if err != nil {
		h.t.Fatalf("reopen store: %v", err)
	}
	h.start(st)
}

func (h *harness) cli() *linkFake {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.clients[len(h.clients)-1]
}

func (h *harness) raw(method, path, contentType string, body []byte) (int, http.Header, []byte) {
	h.t.Helper()
	req, err := http.NewRequest(method, "http://link-whatsapp.unix"+path, bytes.NewReader(body))
	if err != nil {
		h.t.Fatal(err)
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	resp, err := h.hc.Do(req)
	if err != nil {
		h.t.Fatalf("bridge request: %v", err)
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, resp.Header, out
}

func (h *harness) call(op contract.WhatsAppBridgeOp, req any) (int, []byte) {
	h.t.Helper()
	body, err := json.Marshal(req)
	if err != nil {
		h.t.Fatal(err)
	}
	status, hdr, out := h.raw(http.MethodPost, op.Path(), "application/json", body)
	if hdr.Get("Cache-Control") != "no-store" {
		h.t.Fatalf("%s: missing no-store", op)
	}
	return status, out
}

// ok runs an operation that must answer 200 and decodes the answer.
func (h *harness) ok(op contract.WhatsAppBridgeOp, req, out any) {
	h.t.Helper()
	status, body := h.call(op, req)
	if status != http.StatusOK {
		h.t.Fatalf("%s: status %d: %s", op, status, body)
	}
	if out != nil {
		if err := json.Unmarshal(body, out); err != nil {
			h.t.Fatalf("%s: decode: %v", op, err)
		}
	}
}

// fails runs an operation that must answer the error code with its status.
func (h *harness) fails(op contract.WhatsAppBridgeOp, req any, code contract.ErrorCode) contract.ErrorBody {
	h.t.Helper()
	status, body := h.call(op, req)
	var er contract.ErrorResponse
	if err := json.Unmarshal(body, &er); err != nil {
		h.t.Fatalf("%s: decode error: %v (%s)", op, err, body)
	}
	if er.Error.Code != code || status != code.HTTPStatus() {
		h.t.Fatalf("%s: got %d %s, want %d %s", op, status, er.Error.Code, code.HTTPStatus(), code)
	}
	return er.Error
}

func (h *harness) status() contract.WhatsAppStatus {
	h.t.Helper()
	var st contract.WhatsAppStatus
	h.ok(contract.BridgeOpStatus, struct{}{}, &st)
	if fe := st.Validate(); fe != nil {
		h.t.Fatalf("status invalid: %+v", fe)
	}
	return st
}

func (h *harness) changes(since string) contract.WhatsAppBridgeChanges {
	h.t.Helper()
	var c contract.WhatsAppBridgeChanges
	h.ok(contract.BridgeOpChanges, contract.WhatsAppBridgeChangesRequest{Since: since, Limit: contract.MaxWhatsAppChangesLimit}, &c)
	if fe := c.Validate(); fe != nil {
		h.t.Fatalf("changes invalid: %+v", fe)
	}
	return c
}

func (h *harness) chats() []contract.WhatsAppChat {
	h.t.Helper()
	var r contract.WhatsAppChatsResponse
	h.ok(contract.BridgeOpChats, contract.WhatsAppBridgePage{Limit: contract.MaxWhatsAppPageLimit}, &r)
	if fe := r.Validate(); fe != nil {
		h.t.Fatalf("chats invalid: %+v", fe)
	}
	return r.Chats
}

func (h *harness) messages(chat contract.WhatsAppChatID) []contract.WhatsAppMessage {
	h.t.Helper()
	var r contract.WhatsAppMessagesResponse
	h.ok(contract.BridgeOpMessages, contract.WhatsAppBridgePage{ChatID: chat, Limit: contract.MaxWhatsAppPageLimit, ArrivalOrder: true}, &r)
	if fe := r.Validate(); fe != nil {
		h.t.Fatalf("messages invalid: %+v", fe)
	}
	return r.Messages
}

func (h *harness) send(dev contract.DeviceID, key string, req contract.SendWhatsAppRequest) contract.WhatsAppBridgeSent {
	h.t.Helper()
	var out contract.WhatsAppBridgeSent
	h.ok(contract.BridgeOpSend, bridgeSendOf(dev, key, req), &out)
	if fe := out.Message.Validate(); fe != nil {
		h.t.Fatalf("sent message invalid: %+v", fe)
	}
	return out
}

func bridgeSendOf(dev contract.DeviceID, key string, req contract.SendWhatsAppRequest) contract.WhatsAppBridgeSend {
	return contract.WhatsAppBridgeSend{DeviceID: dev, DeviceName: "Test phone", IdempotencyKey: key, SendWhatsAppRequest: req}
}

func chatByPhone(t *testing.T, chats []contract.WhatsAppChat, phone string) contract.WhatsAppChat {
	t.Helper()
	for _, c := range chats {
		if c.Phone == phone {
			return c
		}
	}
	t.Fatalf("no chat with the test number among %d chats", len(chats))
	return contract.WhatsAppChat{}
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// ---------------------------------------------------------------------------
// Whatsmeow event shapes

func textEvent(id string, src types.MessageSource, at time.Time, text string) *events.Message {
	return &events.Message{
		Info:    types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at, PushName: "Anna Push"},
		Message: &waE2E.Message{Conversation: proto.String(text)},
	}
}

func directFrom(peer types.JID) types.MessageSource {
	return types.MessageSource{Chat: peer, Sender: peer}
}

func groupFrom(group, sender, senderAlt types.JID) types.MessageSource {
	return types.MessageSource{Chat: group, Sender: sender, SenderAlt: senderAlt, IsGroup: true}
}

func receiptEvent(src types.MessageSource, typ types.ReceiptType, ids ...types.MessageID) *events.Receipt {
	return &events.Receipt{MessageSource: src, MessageIDs: ids, Timestamp: time.Now(), Type: typ}
}

// Fixed test keys and devices.
const (
	devA = contract.DeviceID("0a1b2c3d-4e5f-4a6b-8c7d-8e9f0a1b2c3d")
	devB = contract.DeviceID("1a2b3c4d-5e6f-4a7b-9c8d-9e0f1a2b3c4d")
)

func testKey(n int) string {
	const base = "00000000-0000-4000-8000-"
	s := "000000000000" + strconv.Itoa(n)
	return base + s[len(s)-12:]
}

// WhatsApp's message ids are random; the fakes' ids are unique across the
// clients of one test run, as across restarts.
var fakeMessageSeq atomic.Uint64

func (f *linkFake) GenerateMessageID() types.MessageID {
	return types.MessageID("3EB0LINKFAKE" + strconv.FormatUint(fakeMessageSeq.Add(1), 10))
}

func (h *harness) message(id contract.WhatsAppMessageID) contract.WhatsAppMessage {
	h.t.Helper()
	var r contract.WhatsAppMessageResponse
	h.ok(contract.BridgeOpMessage, contract.WhatsAppBridgeMessage{MessageID: id}, &r)
	return r.Message
}

func (f *linkFake) lookupCountForTest() int {
	f.m.Lock()
	defer f.m.Unlock()
	return f.lookupCalls
}

func (f *linkFake) logoutCountForTest() int {
	f.m.Lock()
	defer f.m.Unlock()
	return f.logoutCount
}

// waIDForTest is the WhatsApp id of a stored message (receipts name it).
func (ib *inbox) waIDForTest(t *testing.T, id contract.WhatsAppMessageID) types.MessageID {
	t.Helper()
	var wa string
	if err := ib.db.QueryRow(`SELECT wa_id FROM link_wa_message WHERE message_id = ?`, string(id)).Scan(&wa); err != nil {
		t.Fatalf("wa id: %v", err)
	}
	return types.MessageID(wa)
}

// firstMessageIDForTest is the oldest message of a chat, Alex's own or not.
func (ib *inbox) firstMessageIDForTest(t *testing.T, chat contract.WhatsAppChatID, fromMe bool) contract.WhatsAppMessageID {
	t.Helper()
	var id string
	err := ib.db.QueryRow(`SELECT message_id FROM link_wa_message WHERE chat_id = ? AND from_me = ?
		ORDER BY created_ms, message_id LIMIT 1`, string(chat), boolInt(fromMe)).Scan(&id)
	if err != nil {
		t.Fatalf("first message: %v", err)
	}
	return contract.WhatsAppMessageID(id)
}

func (ib *inbox) countMessagesForTest() (int, error) {
	var n int
	err := ib.db.QueryRow(`SELECT count(*) FROM link_wa_message`).Scan(&n)
	return n, err
}

func editEvent(id string, src types.MessageSource, chat types.JID, target string, fromMe bool, text string) *events.Message {
	return &events.Message{
		Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: time.Now(), Edit: types.EditAttributeMessageEdit},
		Message: &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
			Type:          waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
			Key:           &waCommon.MessageKey{RemoteJID: proto.String(chat.String()), FromMe: proto.Bool(fromMe), ID: proto.String(target)},
			EditedMessage: &waE2E.Message{Conversation: proto.String(text)},
		}},
	}
}

func revokeEvent(id string, src types.MessageSource, chat types.JID, target string, fromMe bool) *events.Message {
	return &events.Message{
		Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: time.Now(), Edit: types.EditAttributeSenderRevoke},
		Message: &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
			Type: waE2E.ProtocolMessage_REVOKE.Enum(),
			Key:  &waCommon.MessageKey{RemoteJID: proto.String(chat.String()), FromMe: proto.Bool(fromMe), ID: proto.String(target)},
		}},
	}
}

func imageEvent(id string, src types.MessageSource, at time.Time, caption string, viewOnce bool) *events.Message {
	img := &waE2E.ImageMessage{Caption: proto.String(caption), Mimetype: proto.String("image/jpeg")}
	msg := &waE2E.Message{ImageMessage: img}
	if viewOnce {
		img.ViewOnce = proto.Bool(true)
		msg = &waE2E.Message{ViewOnceMessageV2: &waE2E.FutureProofMessage{Message: &waE2E.Message{ImageMessage: img}}}
	}
	return &events.Message{Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at}, Message: msg}
}
