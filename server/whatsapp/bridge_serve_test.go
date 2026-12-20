package main

import (
	"context"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// TestBridgeHarnessServe is a fixture to run by hand, not a check. With
// LINK_WA_TEST_BRIDGE_SOCKET set it serves the real bridge (the real
// service, encrypted store and inbox) on that Unix socket, backed by the
// fake messenger and fictional people only, so link-callsvc's half can be
// exercised end to end with no phone, account or network:
//
//	bridge_dir=$(mktemp -d)
//	cd server/whatsapp && LINK_WA_TEST_BRIDGE_SOCKET="$bridge_dir/bridge.sock" \
//	  go test -run TestBridgeHarnessServe -count=1 -timeout 0 -v .
//
// It serves for LINK_WA_TEST_BRIDGE_MINUTES (10 by default) or until
// interrupted. Clients must run as the same user (the production bridge
// accepts root only). It seeds a direct chat and a group, then every 20
// seconds the fictional contact types and writes a new message. Every send
// is acknowledged, delivered after a second and read after three; sending
// to +31687654321 starts a new chat, other new numbers are not on WhatsApp.
// The production binary has no such mode.
func TestBridgeHarnessServe(t *testing.T) {
	sock := os.Getenv("LINK_WA_TEST_BRIDGE_SOCKET")
	if sock == "" {
		t.Skip("set LINK_WA_TEST_BRIDGE_SOCKET to serve the bridge harness")
	}
	minutes := 10
	if v, err := strconv.Atoi(os.Getenv("LINK_WA_TEST_BRIDGE_MINUTES")); err == nil && v > 0 {
		minutes = v
	}
	group := &types.GroupInfo{
		JID:       testGroupJID,
		GroupName: types.GroupName{Name: "Weekend"},
		Participants: []types.GroupParticipant{
			{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
			{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
			{JID: testOtherLID, LID: testOtherLID, PhoneNumber: testOtherPN},
		},
	}
	h := newHarness(t, harnessOpts{sock: sock, setup: func(f *linkFake) {
		f.addLIDMapping(testPeerLID, testPeerPN)
		f.addLIDMapping(testOtherLID, testOtherPN)
		f.setContact(testPeerPN, types.ContactInfo{FullName: "Anna de Vries"})
		f.m.Lock()
		f.registered[testOtherE164] = testOtherLID
		f.groups[testGroupJID] = group
		f.m.Unlock()
		f.onSend = func(_ context.Context, c *fakeWAClient, to types.JID, id types.MessageID, _ string) (whatsmeow.SendResponse, error) {
			src := directFrom(to)
			if to.Server == types.GroupServer {
				src = groupFrom(to, testPeerLID, testPeerPN)
			}
			time.AfterFunc(time.Second, func() { c.emit(receiptEvent(src, types.ReceiptTypeDelivered, id)) })
			time.AfterFunc(3*time.Second, func() { c.emit(receiptEvent(src, types.ReceiptTypeRead, id)) })
			return whatsmeow.SendResponse{ID: id, Timestamp: time.Now()}, nil
		}
	}})
	cli := h.cli()
	now := time.Now()
	cli.emit(textEvent("SEED-1", directFrom(testPeerPN), now.Add(-time.Hour), "Are we still on for Saturday?"))
	cli.emit(textEvent("SEED-2", types.MessageSource{Chat: testPeerPN, Sender: testOwnPN, IsFromMe: true}, now.Add(-50*time.Minute), "Yes, see you at the harbour"))
	cli.emit(textEvent("SEED-3", groupFrom(testGroupJID, testOtherLID, testOtherPN), now.Add(-10*time.Minute), "Who brings the snacks?"))
	t.Logf("serving the bridge harness on %s for %d minutes", h.sock, minutes)

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(stop)
	deadline := time.After(time.Duration(minutes) * time.Minute)
	tick := time.NewTicker(20 * time.Second)
	defer tick.Stop()
	for n := 1; ; n++ {
		select {
		case <-deadline:
			return
		case <-stop:
			return
		case <-tick.C:
			cli = h.cli()
			cli.emit(&events.ChatPresence{MessageSource: directFrom(testPeerPN), State: types.ChatPresenceComposing})
			time.Sleep(2 * time.Second)
			cli.emit(textEvent("LIVE-"+strconv.Itoa(n), directFrom(testPeerPN), time.Now(), "Fictional message "+strconv.Itoa(n)))
		}
	}
}
