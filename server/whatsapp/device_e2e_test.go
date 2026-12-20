package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// TestWhatsAppE2EPeer is the other end of TestWhatsAppDeviceE2E. Only
// synchronization and instructions for the fake messenger use the pipes.
// All phone requests go through the production HTTP and Unix handlers.
func TestWhatsAppE2EPeer(t *testing.T) {
	dir := os.Getenv("LINK_WA_E2E_DIR")
	if dir == "" {
		t.Skip("run scripts/check-whatsapp-e2e.sh")
	}
	h := newHarness(t, harnessOpts{
		sock: filepath.Join(dir, "bridge.sock"),
		setup: func(f *linkFake) {
			f.addLIDMapping(testPeerLID, testPeerPN)
			f.onHistory = func(anchor *types.MessageInfo) error {
				if anchor == nil {
					return nil
				}
				if anchor.ID != "FOLD" || !anchor.IsFromMe || anchor.Chat != testPeerPN {
					return errors.New("wrong history anchor")
				}
				f.emit(&events.HistorySync{Data: historyBatch(testPeerPN, historyText("E2E-archive", time.Now().Add(-48*time.Hour), false))})
				return nil
			}
			f.registered[testOtherE164] = testOtherLID
			f.groups[testGroupJID] = &types.GroupInfo{
				JID: testGroupJID, GroupName: types.GroupName{Name: "E2E-Workshop"},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
					{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
				},
			}
			f.onSend = func(ctx context.Context, _ *fakeWAClient, to types.JID, id types.MessageID, text string) (whatsmeow.SendResponse, error) {
				if text == "E2E-pending" {
					// Hold the acknowledgement until shutdown cancels the real send.
					<-ctx.Done()
					return whatsmeow.SendResponse{}, ctx.Err()
				}
				return whatsmeow.SendResponse{ID: id, Chat: to, Timestamp: time.Now()}, nil
			}
		},
	})
	// The real transport uses the same host as h.raw. Check that the private
	// endpoint rejects wrong content types and bounds even valid JSON.
	for _, tc := range []struct {
		mime         string
		size, status int
	}{
		{"text/plain", 2, 400},
		{"application/json", contract.WhatsAppBridgeMaxRequestBytes, 200},
		{"application/json", contract.WhatsAppBridgeMaxRequestBytes + 1, 413},
	} {
		body := []byte("{}" + strings.Repeat(" ", tc.size-2))
		status, _, _ := h.raw(http.MethodPost, contract.BridgeOpStatus.Path(), tc.mime, body)
		if status != tc.status {
			t.Fatal("private request bounds or content type")
		}
	}

	first := h.cli()
	first.emit(textEvent("FOLD", types.MessageSource{Chat: testPeerPN, Sender: testOwnPN, IsFromMe: true}, time.Now().Add(-time.Minute), "E2E-companion"))
	fmt.Println("ready")
	commands := bufio.NewScanner(os.Stdin)
	for commands.Scan() {
		c := h.cli()
		switch commands.Text() {
		case "inbound":
			now := time.Now()
			c.emit(textEvent("IN", directFrom(testPeerPN), now, "E2E-inbound"))
			c.emit(textEvent("IN", directFrom(testPeerPN), now, "E2E-inbound"))
		case "seen":
			waitFor(t, "read receipt and typing", func() bool {
				reads := c.reads()
				c.m.Lock()
				defer c.m.Unlock()
				return len(reads) == 1 && len(reads[0].ids) == 1 && reads[0].ids[0] == "IN" &&
					reads[0].receiptType == types.ReceiptTypeRead && reads[0].chat == testPeerPN &&
					len(c.presence) > 0 && c.presence[0].jid == testPeerPN && c.presence[0].state == types.ChatPresenceComposing
			})
		case "stop":
			h.stop()
			checkE2EStore(t, h)
		case "restart":
			h.restart()
			waitForState(t, h.svc, StateReady, 3*time.Second)
		case "receipt":
			first.mu.Lock()
			sent := append([]sentRecord(nil), first.sent...)
			first.mu.Unlock()
			if len(sent) != 2 || sent[0].to != testPeerPN || sent[0].text != "E2E-direct" ||
				sent[1].to != testPeerPN || sent[1].text != "E2E-pending" || sent[0].id == sent[1].id {
				t.Fatal("wrong or duplicate direct dispatch")
			}
			c.emit(receiptEvent(directFrom(testPeerPN), types.ReceiptTypeRead, sent[1].id))
		case "group":
			c.emit(textEvent("GROUP", groupFrom(testGroupJID, testPeerLID, testPeerPN), time.Now(), "E2E-group"))
		case "finish":
			h.stop()
			// Include clients replaced by a restart, pause or unlink.
			var sent []sentRecord
			for _, client := range h.clients {
				sent = append(sent, client.sent...)
			}
			if len(sent) != 4 || sent[2].to != testGroupJID || sent[2].text != "E2E-reply" ||
				sent[3].to != testOtherPN || sent[3].text != strings.Repeat("<", contract.MaxWhatsAppTextChars) {
				t.Fatal("wrong or duplicate external dispatch")
			}
			fmt.Println("ok")
			return
		default:
			t.Fatal("unknown control command")
		}
		fmt.Println("ok")
	}
	t.Fatal("device test disconnected")
}

func checkE2EStore(t *testing.T, h *harness) {
	t.Helper()
	for _, suffix := range []string{"", "-wal", "-journal"} {
		name := h.dbPath + suffix
		st, err := os.Stat(name)
		if suffix != "" && errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil || st.Mode().Perm()&0077 != 0 {
			t.Fatal("session file absent or exposed")
		}
		data, err := os.ReadFile(name)
		if err != nil || (suffix == "" && len(data) == 0) {
			t.Fatal("cannot inspect session file")
		}
		for _, marker := range []string{"SQLite format 3", "E2E-", testOwnPhoneDigits, testPeerPhoneDigits, h.dbKey} {
			if bytes.Contains(data, []byte(marker)) {
				t.Fatal("plaintext in session store")
			}
		}
	}
}
