package engine

import (
	"context"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

// Take the restart image inside SendAttempt, after durable reservation and
// acceptance but before the response. A graceful Close here would write the
// answer and hide the bug.
func TestSMSCrashDuringSendCommit(t *testing.T) {
	for _, retry := range []bool{false, true} {
		name := "initial"
		if retry {
			name = "retry"
		}
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			p := &fakeSMSProvider{}
			e, _, _, _, _, now := newSMSTestEnv(t, p)
			dev, _ := enrollTwoPhones(t, e)
			key := string(contract.NewCallID())
			req := contract.SendSMSRequest{To: "+31612345678", Body: "fixture"}
			var id contract.MessageID
			if retry {
				p.sendErr = &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true}
				v, _, err := e.SendSMS(ctx, dev, key, req)
				if err != nil {
					t.Fatal(err)
				}
				id = v.Message.MessageID
				p.setAttempt(p.lastAttemptID(), sms.AttemptFailed)
				if res, err := e.ReconcileSMS(ctx, id); err != nil || res.Message.Status != contract.SMSStatusFailed {
					t.Fatalf("first attempt did not fail: %v", err)
				}
				p.sendErr = nil
			}
			var disk *store.State
			var committedID string
			p.sendHook = func(attemptID, peer, body string) (sms.SendResult, error) {
				committedID = attemptID
				p.setAttempt(attemptID, sms.AttemptUncertain)
				_, st, err := store.Open(e.store.Dir())
				if err != nil {
					t.Fatal(err)
				}
				disk = st
				return sms.SendResult{ProviderID: attemptID, SentAt: *now}, nil
			}
			if retry {
				if _, _, err := e.RetrySMS(ctx, dev, id); err != nil {
					t.Fatal(err)
				}
			} else {
				v, _, err := e.SendSMS(ctx, dev, key, req)
				if err != nil {
					t.Fatal(err)
				}
				id = v.Message.MessageID
			}
			if disk == nil || len(disk.SMS) != 1 || disk.SMS[0].ID != id || disk.SMS[0].Status != contract.SMSStatusUncertain || len(disk.SMSIdempotency) != 1 {
				t.Fatal("missing durable attempt or key")
			}
			p.sendHook = nil
			calls := p.sendCount()
			*now = now.Add(time.Minute)
			recovered := New(e.cfg, nil, disk, newFakeARI(), nil, nil)
			defer recovered.Close()
			if _, _, err := recovered.RetrySMS(ctx, dev, id); err == nil || err.Code != contract.ErrSMSReconcileRequired {
				t.Fatalf("expected uncertain refusal after restart: %v", err)
			}
			p.setAttempt(committedID, sms.AttemptSent)
			if res, err := recovered.SyncSMS(ctx); err != nil || res.ReconciledSent != 1 {
				t.Fatalf("not reconciled: %v", err)
			}
			replay, status, err := recovered.SendSMS(ctx, dev, key, req)
			if err != nil || status != http.StatusCreated || replay.Message.MessageID != id || p.sendCount() != calls || len(disk.SMS) != 1 {
				t.Fatalf("new send or wrong replay after restart: %v, sends=%d", err, p.sendCount())
			}
		})
	}
}

func TestSMSDoesNotSendWithoutDurableReservation(t *testing.T) {
	for _, file := range []string{"state.json", "sms.json"} {
		t.Run(file, func(t *testing.T) {
			e, p, _, _, _, _ := newSMSTestEnv(t, &fakeSMSProvider{})
			dev, _ := enrollTwoPhones(t, e)
			e.Flush()
			path := filepath.Join(e.store.Dir(), file)
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
			if err := os.Mkdir(path, 0700); err != nil {
				t.Fatal(err)
			}
			_, _, err := e.SendSMS(context.Background(), dev, string(contract.NewCallID()), contract.SendSMSRequest{To: "0612345678", Body: "fixture"})
			if err == nil || err.Code != contract.ErrInternal || p.sendCount() != 0 || len(e.state.SMSIdempotency) != 0 || e.state.Sending != nil {
				t.Fatal("attempt was sent or left pending despite write failure")
			}
		})
	}
}

func TestSMSPreReservationUnavailableLeavesNoRecordAndAllowsReplay(t *testing.T) {
	e, p, _, _, _, _ := newSMSTestEnv(t, &fakeSMSProvider{listErr: &sms.ProviderError{Kind: sms.ErrKindDisabled}})
	dev, _ := enrollTwoPhones(t, e)
	key := string(contract.NewCallID())
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	if _, _, err := e.SendSMS(context.Background(), dev, key, req); err == nil || err.Code != contract.ErrSMSUnavailable {
		t.Fatalf("expected sms_unavailable while disabled, got %v", err)
	}
	_, st, err := store.Open(e.store.Dir())
	if err != nil {
		t.Fatal(err)
	}
	if len(st.SMS) != 0 || len(st.SMSIdempotency) != 0 || p.sendCount() != 0 {
		t.Fatal("disabled send left a record or touched provider")
	}
	p.mu.Lock()
	p.listErr = nil
	p.mu.Unlock()
	if _, status, err := e.SendSMS(context.Background(), dev, key, req); err != nil || status != http.StatusCreated || p.sendCount() != 1 {
		t.Fatalf("send after re-enabling failed: status=%d err=%v sends=%d", status, err, p.sendCount())
	}
}

func TestUndatedInboundSMSKeepsIdentity(t *testing.T) {
	ctx := context.Background()
	p := &fakeSMSProvider{inbox: []sms.RawMessage{{ProviderID: "undated-1", Direction: sms.DirectionInbound, Peer: "Demo", Body: "fixture"}}}
	e, _, _, fcm, _, now := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	check := func(eng *Engine, want int) {
		t.Helper()
		res, err := eng.SyncSMS(ctx)
		if err != nil || res.NewInbound != want {
			t.Fatalf("new inbound %d, want %d: %v", res.NewInbound, want, err)
		}
		eng.PushWait()
	}
	check(e, 1)
	messages := e.ListSMSMessages(contract.SMSQuery{Limit: 100}).Messages
	if len(messages) != 1 || !messages[0].CreatedAt.Equal(*now) {
		t.Fatal("missing first-seen date")
	}
	*now = now.Add(2 * time.Minute)
	check(e, 0)
	if len(fcm.sent) != 1 {
		t.Fatal("repeated push")
	}
	e.Flush()
	_, disk, err := store.Open(e.store.Dir())
	if err != nil {
		t.Fatal(err)
	}
	recovered := New(e.cfg, nil, disk, newFakeARI(), nil, nil)
	defer recovered.Close()
	*now = now.Add(time.Hour)
	check(recovered, 0)
	if err := recovered.DeleteSMS(dev, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{messages[0].MessageID}}); err != nil {
		t.Fatal(err)
	}
	*now = now.Add(time.Hour)
	check(recovered, 0)
	p.inbox = append(p.inbox, sms.RawMessage{ProviderID: "dated-2", Direction: sms.DirectionInbound, Peer: "Demo", Body: "fixture", Timestamp: *now})
	check(recovered, 1)
}

// A retry keeps the original message id and position in the inbox, and a
// message deleted during or after a retry stays deleted across restart.
func TestSMSLateRetryDeletion(t *testing.T) {
	for _, deletion := range []string{"none", "during", "after"} {
		t.Run(deletion, func(t *testing.T) {
			ctx := context.Background()
			p := &fakeSMSProvider{sendErr: &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true}}
			e, _, _, _, _, now := newSMSTestEnv(t, p)
			dev, other := enrollTwoPhones(t, e)
			req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
			v, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req)
			if err != nil {
				t.Fatal(err)
			}
			id := v.Message.MessageID
			p.setAttempt(p.lastAttemptID(), sms.AttemptFailed)
			if res, err := e.ReconcileSMS(ctx, id); err != nil || res.Message.Status != contract.SMSStatusFailed {
				t.Fatalf("first attempt did not fail: %v", err)
			}
			remove := func() {
				t.Helper()
				if err := e.DeleteSMS(other, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{id}}); err != nil {
					t.Fatal(err)
				}
			}
			p.sendErr = nil
			p.sendHook = func(attemptID, _, _ string) (sms.SendResult, error) {
				p.setAttempt(attemptID, sms.AttemptSent)
				if deletion == "during" {
					remove()
				}
				return sms.SendResult{ProviderID: attemptID, SentAt: *now}, nil
			}
			_, _, err = e.RetrySMS(ctx, dev, id)
			if deletion == "during" {
				if err == nil || err.Code != contract.ErrNotFound {
					t.Fatalf("deleted retry: %v", err)
				}
			} else if err != nil {
				t.Fatal(err)
			}
			if deletion == "after" {
				remove()
			}
			_, disk, openErr := store.Open(e.store.Dir())
			if openErr != nil {
				t.Fatal(openErr)
			}
			recovered := New(e.cfg, nil, disk, newFakeARI(), nil, nil)
			defer recovered.Close()
			if _, err := recovered.SyncSMS(ctx); err != nil {
				t.Fatal(err)
			}
			list := recovered.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages
			if deletion == "none" {
				if len(list) != 1 || list[0].MessageID != id || !list[0].CreatedAt.Equal(v.Message.CreatedAt) {
					t.Fatalf("retry was imported separately or moved in the inbox, got %d messages", len(list))
				}
			} else if len(list) != 0 {
				t.Fatal("the deleted retry came back after restart")
			}
		})
	}
}
