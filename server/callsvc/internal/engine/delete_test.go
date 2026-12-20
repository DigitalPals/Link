package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

// startSMSEngine starts an engine with an SMS provider on the state in dir,
// so a test can stop it and start another on the same state (a restart).
func startSMSEngine(t *testing.T, dir string, prov sms.AttemptProvider, now *time.Time, logs *bytes.Buffer) *Engine {
	t.Helper()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	eng := New(Config{
		Version:     "test",
		APIBaseURL:  "https://10.42.0.40:8443",
		SPKIPin:     strings.Repeat("B", 43),
		SMSProvider: prov,
		Now:         func() time.Time { return *now },
		Logger:      slog.New(slog.NewJSONHandler(logs, nil)),
	}, fs, st, newFakeARI(), []contract.PushSender{&fakePushSender{provider: contract.PushAPNsVoIP}, &fakePushSender{provider: contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	return eng
}

func smsIDsByBody(t *testing.T, eng *Engine) map[string]contract.MessageID {
	t.Helper()
	out := map[string]contract.MessageID{}
	for _, m := range eng.ListSMSMessages(contract.SMSQuery{Limit: 200}).Messages {
		out[m.Body] = m.MessageID
	}
	return out
}

func nextDeleted(t *testing.T, ch <-chan SSEEvent) contract.DeletedEvent {
	t.Helper()
	for {
		select {
		case ev := <-ch:
			if ev.Type != contract.EventDeleted {
				continue
			}
			var d contract.DeletedEvent
			if err := json.Unmarshal(ev.Data, &d); err != nil {
				t.Fatal(err)
			}
			return d
		case <-time.After(time.Second):
			t.Fatal("no deleted event")
		}
	}
}

func noDeleted(t *testing.T, ch <-chan SSEEvent) {
	t.Helper()
	for {
		select {
		case ev := <-ch:
			if ev.Type == contract.EventDeleted {
				t.Fatalf("unexpected deleted event: %s", ev.Data)
			}
		default:
			return
		}
	}
}

// TestDeleteSMSStaysDeleted: deleted messages (one by id, a conversation by
// peer, a sent message) are gone for both phones, are not imported again by
// the next polls, also not after a restart, and the logs carry no number or text.
func TestDeleteSMSStaysDeleted(t *testing.T) {
	dir := t.TempDir()
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	logs := &bytes.Buffer{}
	at := func(min int) time.Time { return time.Date(2026, 12, 10, 20, min, 0, 0, time.UTC) }
	prov := &fakeSMSProvider{
		inbox: []sms.RawMessage{
			{ProviderID: "201", Direction: sms.DirectionInbound, Peer: "0612345678", Body: "BODY-ANNA-1", Timestamp: at(1)},
			{ProviderID: "202", Direction: sms.DirectionInbound, Peer: "0612345678", Body: "BODY-ANNA-2", Timestamp: at(2)},
			{ProviderID: "204", Direction: sms.DirectionInbound, Peer: "Odido", Body: "BODY-ODIDO-1", Timestamp: at(3)},
			{ProviderID: "205", Direction: sms.DirectionInbound, Peer: "Odido", Body: "BODY-ODIDO-2", Timestamp: at(4)},
			{ProviderID: "203", Direction: sms.DirectionInbound, Peer: "0687654321", Body: "BODY-BOB", Timestamp: at(5)},
		},
	}
	eng := startSMSEngine(t, dir, prov, &now, logs)
	iosID, foldID := enrollTwoPhones(t, eng)
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	sent, _, apiErr := eng.SendSMS(context.Background(), foldID, string(contract.NewCallID()), contract.SendSMSRequest{To: "0687654321", Body: "BODY-SENT"})
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	ids := smsIDsByBody(t, eng)
	if len(ids) != 6 {
		t.Fatalf("inbox: %v", ids)
	}

	iosCh, unsubIOS := eng.SSE().Subscribe(iosID)
	defer unsubIOS()
	foldCh, unsubFold := eng.SSE().Subscribe(foldID)
	defer unsubFold()

	// One message by id (with a duplicate and an unknown id), from the Fold.
	unknown := contract.NewMessageID()
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{ids["BODY-ANNA-1"], unknown, ids["BODY-ANNA-1"]}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	for name, ch := range map[string]<-chan SSEEvent{"iPhone": iosCh, "Fold": foldCh} {
		if d := nextDeleted(t, ch); d.Kind != contract.DeletedSMS || len(d.IDs) != 1 || d.IDs[0] != string(ids["BODY-ANNA-1"]) {
			t.Fatalf("%s: deleted event %+v", name, d)
		}
	}
	// A whole conversation by peer, from the iPhone: an alphanumeric sender.
	odido := "Odido"
	if apiErr := eng.DeleteSMS(iosID, contract.SMSDeleteRequest{Peer: &odido}); apiErr != nil {
		t.Fatal(apiErr)
	}
	if d := nextDeleted(t, foldCh); d.Kind != contract.DeletedSMS || len(d.IDs) != 2 ||
		d.IDs[0] != string(ids["BODY-ODIDO-2"]) || d.IDs[1] != string(ids["BODY-ODIDO-1"]) {
		t.Fatalf("conversation delete event %+v", d)
	}
	nextDeleted(t, iosCh)
	// Delete the sent message too.
	if apiErr := eng.DeleteSMS(iosID, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{sent.Message.MessageID}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	nextDeleted(t, iosCh)
	nextDeleted(t, foldCh)

	// Repeating a delete, or deleting a peer without messages, is 204 and
	// sends nothing.
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{ids["BODY-ANNA-1"]}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	nobody := "+31699999999"
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{Peer: &nobody}); apiErr != nil {
		t.Fatal(apiErr)
	}
	noDeleted(t, iosCh)
	noDeleted(t, foldCh)

	// Bad requests.
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{}); apiErr == nil || apiErr.Code != contract.ErrInvalidField || apiErr.Field != "message_ids" {
		t.Fatalf("neither: %v", apiErr)
	}
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{unknown}, Peer: &odido}); apiErr == nil || apiErr.Field != "message_ids" {
		t.Fatalf("both: %v", apiErr)
	}

	want := map[string]bool{"BODY-ANNA-2": true, "BODY-BOB": true}
	check := func(when string) {
		t.Helper()
		got := smsIDsByBody(t, eng)
		if len(got) != len(want) {
			t.Fatalf("%s: inbox %v, want only %v", when, got, want)
		}
		for body := range want {
			if _, ok := got[body]; !ok {
				t.Fatalf("%s: %s missing", when, body)
			}
		}
	}
	check("after the deletes")

	// Repeated Gateway receipts and an outbound row must not restore deleted texts.
	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{ProviderID: "204", Direction: sms.DirectionOutbound, Peer: "0687654321", Body: "BODY-SENT", Timestamp: now.Add(time.Minute)})
	prov.mu.Unlock()
	for i := 0; i < 2; i++ {
		now = now.Add(15 * time.Second)
		if res, apiErr := eng.SyncSMS(context.Background()); apiErr != nil || res.NewInbound != 0 {
			t.Fatalf("poll %d: %+v %v", i, res, apiErr)
		}
	}
	check("after the polls")

	// A new message in the deleted conversation is a new message.
	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{ProviderID: "206", Direction: sms.DirectionInbound, Peer: "Odido", Body: "BODY-ODIDO-3", Timestamp: now})
	prov.mu.Unlock()
	if res, apiErr := eng.SyncSMS(context.Background()); apiErr != nil || res.NewInbound != 1 {
		t.Fatalf("new message after the delete: %+v %v", res, apiErr)
	}
	want["BODY-ODIDO-3"] = true
	check("after a new message")

	// A restart keeps the deletes and the tombstones.
	eng.Close()
	eng = startSMSEngine(t, dir, prov, &now, logs)
	defer eng.Close()
	if res, apiErr := eng.SyncSMS(context.Background()); apiErr != nil || res.NewInbound != 0 {
		t.Fatalf("poll after restart: %+v %v", res, apiErr)
	}
	check("after a restart")

	// The tombstones hold no number and no text, and neither do the logs.
	raw, err := json.Marshal(eng.state.SMSTombstones)
	if err != nil {
		t.Fatal(err)
	}
	if len(eng.state.SMSTombstones) != 4 {
		t.Fatalf("tombstones: %s", raw)
	}
	for _, s := range []string{"BODY-ANNA-1", "BODY-ODIDO", "BODY-SENT", "612345678", "687654321", "Odido"} {
		if strings.Contains(string(raw), s) {
			t.Fatalf("a tombstone holds %q", s)
		}
	}
	for _, s := range []string{"BODY-", "612345678", "687654321", "Odido"} {
		if strings.Contains(logs.String(), s) {
			t.Fatalf("the log holds %q", s)
		}
	}
}

func TestBelgianSMSKeepsLegacyPeersSeparate(t *testing.T) {
	// The dialing profile is fixed at startup.
	if os.Getenv("LINK_DIALING_PROFILE") != string(contract.BEGeneric) {
		cmd := exec.Command(os.Args[0], "-test.run=^TestBelgianSMSKeepsLegacyPeersSeparate$")
		cmd.Env = append(os.Environ(), "LINK_DIALING_PROFILE="+string(contract.BEGeneric))
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("Belgian profile: %v\n%s", err, out)
		}
		return
	}

	dir := t.TempDir()
	now := time.Date(2026, 12, 10, 21, 5, 0, 0, time.UTC)
	legacy, dutch, belgian := "0470123456", "+31470123456", "+32470123456"
	prov := &fakeSMSProvider{inbox: []sms.RawMessage{
		{ProviderID: "1", Direction: sms.DirectionInbound, Peer: legacy, Body: "old", Timestamp: now.Add(-3 * time.Minute)},
		{ProviderID: "2", Direction: sms.DirectionInbound, Peer: dutch, Body: "Dutch", Timestamp: now.Add(-2 * time.Minute)},
		{ProviderID: "3", Direction: sms.DirectionInbound, Peer: belgian, Body: "new", Timestamp: now.Add(-time.Minute)},
	}}
	first := startSMSEngine(t, dir, prov, &now, &bytes.Buffer{})
	device, _ := enrollTwoPhones(t, first)
	result, err := first.SyncSMS(t.Context())
	first.Close()
	if err != nil || result.NewInbound != 3 {
		t.Fatal("expected three incoming messages")
	}

	eng := startSMSEngine(t, dir, prov, &now, &bytes.Buffer{})
	defer eng.Close()
	messages := eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages
	if len(messages) != 3 || messages[0].Peer != belgian || messages[1].Peer != dutch || messages[2].Peer != legacy {
		t.Fatal("import or restart changed an SMS sender's country")
	}
	if err := eng.DeleteSMS(device, contract.SMSDeleteRequest{Peer: &legacy}); err != nil {
		t.Fatal(err)
	}
	if result, err := eng.SyncSMS(t.Context()); err != nil || result.NewInbound != 0 {
		t.Fatal("receipt replay created a new message")
	}
	messages = eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages
	if len(messages) != 2 || messages[0].Peer != belgian || messages[1].Peer != dutch {
		t.Fatal("deleting an ambiguous sender affected an international thread")
	}
	reply := contract.SendSMSRequest{To: messages[0].Peer, Body: "reply"}
	if sent, _, err := eng.SendSMS(t.Context(), device, string(contract.NewCallID()), reply); err != nil || sent.Message.Peer != belgian {
		t.Fatal("could not reply to a new Belgian message")
	}
}

// TestSMSTombstonesExpire: a tombstone goes once its message is past the
// SMS retention (a poll never imports such a message), and a message whose
// tombstone matched stays out until then.
func TestSMSTombstonesExpire(t *testing.T) {
	dir := t.TempDir()
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	prov := &fakeSMSProvider{inbox: []sms.RawMessage{
		{ProviderID: "301", Direction: sms.DirectionInbound, Peer: "0612345678", Body: "old", Timestamp: now.Add(-time.Hour)},
	}}
	eng := startSMSEngine(t, dir, prov, &now, &bytes.Buffer{})
	defer eng.Close()
	_, foldID := enrollTwoPhones(t, eng)
	if _, apiErr := eng.SyncSMS(context.Background()); apiErr != nil {
		t.Fatal(apiErr)
	}
	peer := "+31612345678"
	if apiErr := eng.DeleteSMS(foldID, contract.SMSDeleteRequest{Peer: &peer}); apiErr != nil {
		t.Fatal(apiErr)
	}
	now = now.Add(contract.SMSRetention - 2*time.Hour)
	if res, _ := eng.SyncSMS(context.Background()); res.NewInbound != 0 {
		t.Fatal("deleted message came back before the retention")
	}
	if len(eng.state.SMSTombstones) != 1 {
		t.Fatalf("tombstone gone early: %d", len(eng.state.SMSTombstones))
	}
	now = now.Add(2 * time.Hour)
	if res, _ := eng.SyncSMS(context.Background()); res.NewInbound != 0 {
		t.Fatal("a message past the retention was imported")
	}
	if len(eng.state.SMSTombstones) != 0 {
		t.Fatalf("tombstone kept past the retention: %d", len(eng.state.SMSTombstones))
	}
}
