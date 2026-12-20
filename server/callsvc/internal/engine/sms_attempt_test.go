package engine

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

type attemptFixture struct {
	fakeSMSProvider
	submit   func(string, string, string) (sms.SendResult, error)
	lookup   func(string) (sms.AttemptState, error)
	imported []string
}

func (p *attemptFixture) SendAttempt(_ context.Context, id, to, body string) (sms.SendResult, error) {
	return p.submit(id, to, body)
}
func (p *attemptFixture) LookupAttempt(_ context.Context, id string) (sms.AttemptState, error) {
	return p.lookup(id)
}
func (p *attemptFixture) Imported(ids []string) error {
	p.imported = append(p.imported, ids...)
	return nil
}

func TestSMSAttemptRestartRequiresPositiveEvidence(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, _, logs, now := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	req := contract.SendSMSRequest{To: "0612345678", Body: "private fixture"}
	key := string(contract.NewCallID())
	var disk *store.State
	var ids []string
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		decoded, err := base64.RawURLEncoding.Strict().DecodeString(id)
		if err != nil || len(decoded) != 32 || to != "+31612345678" || body != req.Body {
			t.Fatal("invalid command")
		}
		ids = append(ids, id)
		if len(ids) > 1 {
			return sms.SendResult{ProviderID: id}, nil
		}
		_, disk, err = store.Open(e.store.Dir())
		if err != nil || len(disk.SMSIdempotency) != 1 || len(disk.SMS) != 1 || disk.SMS[0].ProviderID != id || disk.SMS[0].Status != contract.SMSStatusUncertain {
			t.Fatal("attempt not durable at submission")
		}
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true}
	}
	out, status, apiErr := e.SendSMS(ctx, dev, key, req)
	if apiErr != nil || status != http.StatusAccepted || len(ids) != 1 {
		t.Fatal("submission not reserved")
	}
	id := out.Message.MessageID
	recovered := New(e.cfg, nil, disk, newFakeARI(), nil, nil)
	defer recovered.Close()
	*now = now.Add(8 * time.Hour)
	p.inbox = []sms.RawMessage{{ProviderID: ids[0], Peer: req.To, Body: req.Body, Timestamp: *now, Direction: sms.DirectionOutbound}}
	state, lookupErr := sms.AttemptFailed, errors.New("private fixture")
	p.lookup = func(id string) (sms.AttemptState, error) {
		if id != ids[0] {
			t.Fatal("lookup by wrong key")
		}
		return state, lookupErr
	}
	for range 2 {
		if _, _, err := recovered.RetrySMS(ctx, dev, id); err == nil || err.Code != contract.ErrSMSReconcileRequired {
			t.Fatal("missing proof permitted retry")
		}
		if v, status, err := recovered.SendSMS(ctx, dev, key, req); err != nil || v.Message.MessageID != id || status != 202 {
			t.Fatal("replayed client request")
		}
		state, lookupErr = sms.AttemptUncertain, nil
	}
	state = sms.AttemptFailed
	if v, _, err := recovered.RetrySMS(ctx, dev, id); err != nil || v.Message.Status != contract.SMSStatusFailed || len(ids) != 1 {
		t.Fatal("retried before explicit confirmation")
	}
	if v, _, err := recovered.RetrySMS(ctx, dev, id); err != nil || v.Message.Status != contract.SMSStatusSent || len(ids) != 2 || ids[0] == ids[1] {
		t.Fatal("retry missing fresh ID")
	}
	admin, _ := json.Marshal(recovered.AdminListSMS())
	for _, private := range []string{ids[0], ids[1], req.Body, req.To} {
		if strings.Contains(logs.String(), private) || bytes.Contains(admin, []byte(private)) {
			t.Fatal("private SMS diagnostics")
		}
	}
}

func TestSMSAttemptReceiptDeletionAndReconciliation(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, _, _, now := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	var id string
	p.submit = func(key, to, body string) (sms.SendResult, error) {
		id = key
		return sms.SendResult{}, errors.New("lost acknowledgement")
	}
	p.lookup = func(key string) (sms.AttemptState, error) {
		if key != id {
			t.Fatal("unexpected lookup")
		}
		return sms.AttemptSent, nil
	}
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	if _, status, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req); err != nil || status != 202 {
		t.Fatal("ambiguous response")
	}
	m := sms.RawMessage{Direction: sms.DirectionInbound, Peer: "Link", Body: " \r\n東京🌎 ", Timestamp: *now, ProviderID: "one"}
	p.inbox = []sms.RawMessage{m, m, m}
	p.inbox[2].ProviderID = "two"
	result, err := e.SyncSMS(ctx)
	if err != nil || result.NewInbound != 2 || result.ReconciledSent != 1 || len(p.imported) != 3 {
		t.Fatal("wrong number of imports")
	}
	_, st, openErr := store.Open(e.store.Dir())
	if openErr != nil || len(st.SMS) != 3 {
		t.Fatal("acknowledged before durable inbox")
	}
	for _, rec := range st.SMS {
		if rec.Direction == contract.DirectionInbound && rec.Body != m.Body {
			t.Fatal("changed Unicode")
		}
	}
	if err := e.DeleteSMS(dev, contract.SMSDeleteRequest{Peer: &m.Peer}); err != nil {
		t.Fatal("delete")
	}
	if result, err = e.SyncSMS(ctx); err != nil || result.NewInbound != 0 || len(e.state.SMS) != 1 {
		t.Fatal("duplicate import after deletion")
	}
}

func TestSMSAttemptShortCodeRejectedBeforeReservation(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, _, _, _ := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	var calls int
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		calls++
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, ProviderID: id}
	}
	_, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), contract.SendSMSRequest{To: "1233", Body: "fixture"})
	if err == nil || err.Code != contract.ErrNumberNotAllowed || calls != 0 || len(e.state.SMS) != 0 || len(e.state.SMSIdempotency) != 0 {
		t.Fatal("short code entered submission or left a phantom attempt")
	}
}

func TestSMSAttemptFailedInboxCommitRestoresStateAndNotifiesOnce(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, fcm, _, now := newSMSTestEnv(t, p)
	dev, android := enrollTwoPhones(t, e)
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, ProviderID: id}
	}
	sent, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), contract.SendSMSRequest{To: "0612345678", Body: "fixture"})
	if err != nil {
		t.Fatal("reserve fixture")
	}
	p.lookup = func(id string) (sms.AttemptState, error) { return sms.AttemptSent, nil }
	p.inbox = []sms.RawMessage{{Direction: sms.DirectionInbound, Peer: "Link", Body: "fixture", Timestamp: *now, ProviderID: "incoming"}}
	stream, unsubscribe := e.SSE().Subscribe(android)
	defer unsubscribe()
	e.Flush()
	e.mu.Lock()
	e.markDirtyLocked(store.DomainHistory) // Force a background save alongside the failed import.
	e.mu.Unlock()
	path := filepath.Join(e.store.Dir(), "sms.json")
	if os.Rename(path, path+".old") != nil || os.Mkdir(path, 0700) != nil {
		t.Fatal("write failure fixture")
	}
	_, err = e.SyncSMS(ctx)
	if os.Remove(path) != nil || os.Rename(path+".old", path) != nil {
		t.Fatal("restore fixture")
	}
	if err == nil || err.Code != contract.ErrInternal || len(p.imported) > 0 || len(stream) != 0 {
		t.Fatal("uncommitted import was acknowledged")
	}
	e.Flush()
	_, disk, openErr := store.Open(e.store.Dir())
	if openErr != nil || len(disk.SMS) != 1 || disk.SMS[0].Status != contract.SMSStatusUncertain || disk.SMSLastSyncedAt != nil {
		t.Fatal("background save committed the failed import")
	}
	list := e.ListSMSMessages(contract.SMSQuery{Limit: 10})
	if len(list.Messages) != 1 || list.Messages[0].MessageID != sent.Message.MessageID || list.Messages[0].Status != contract.SMSStatusUncertain || list.LastSyncedAt != nil {
		t.Error("failed sync published uncommitted inbox or attempt changes")
	}
	first, err := e.SyncSMS(ctx)
	if err != nil || first.NewInbound != 1 || first.ReconciledSent != 1 {
		t.Error("successful sync did not recover both changes")
	}
	again, err := e.SyncSMS(ctx)
	e.PushWait()
	fcm.mu.Lock()
	defer fcm.mu.Unlock()
	if err != nil || again.NewInbound != 0 || len(stream) != 2 || len(fcm.sent) != 1 {
		t.Error("notifications lost or repeated")
	}
}

func TestSMSAttemptFreshJournalCannotResolveOrRetryPendingSend(t *testing.T) {
	ctx := context.Background()
	dir, now := t.TempDir(), time.Now()
	p := &attemptFixture{}
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, ProviderID: id}
	}
	e := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
	dev, _ := enrollTwoPhones(t, e)
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	out, status, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req)
	e.Close()
	if err != nil || status != http.StatusAccepted {
		t.Fatal("expected an interrupted attempt")
	}

	now = now.Add(12 * time.Hour)
	other := &fakeSMSProvider{}
	restored := startSMSEngine(t, dir, other, &now, &bytes.Buffer{})
	defer restored.Close()
	if result, err := restored.SyncSMS(ctx); err != nil || result.ReconciledFailed != 0 {
		t.Fatal("fresh journal resolved an earlier Pixel attempt")
	}
	if _, _, err := restored.RetrySMS(ctx, dev, out.Message.MessageID); err == nil || err.Code != contract.ErrSMSReconcileRequired {
		t.Fatal("fresh journal permitted retry")
	}
	if _, _, err := restored.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSReconcileRequired {
		t.Fatal("fresh journal permitted blind duplicate")
	}
	if other.sendCount() != 0 || !restored.state.SMS[0].AttemptProvider || restored.state.SMS[0].Status != contract.SMSStatusUncertain {
		t.Fatal("fresh journal lost original evidence")
	}
}

func TestSMSAttemptLateDisputeBlocksRetryBeforeAndAfterSync(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, _, _, _ := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	var original string
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		if original != "" {
			t.Fatal("retried a disputed refusal")
		}
		original = id
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
	}
	p.lookup = func(id string) (sms.AttemptState, error) {
		if id != original {
			t.Fatal("wrong attempt")
		}
		return sms.AttemptUncertain, nil
	}
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	if _, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || len(e.state.SMS) != 1 || e.state.SMS[0].Status != contract.SMSStatusFailed {
		t.Fatal("expected a refusal")
	}
	id := e.state.SMS[0].ID
	for i := range 2 {
		if _, _, err := e.RetrySMS(ctx, dev, id); err == nil || err.Code != contract.ErrSMSReconcileRequired {
			t.Fatal("dispute did not block retry")
		}
		if i == 0 {
			if _, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSReconcileRequired {
				t.Fatal("a new key bypassed the disputed refusal")
			}
		}
		out, err := e.ReconcileSMS(ctx, id)
		if err != nil || out.Message.Status != contract.SMSStatusUncertain || e.state.SMS[0].ProviderID != original {
			t.Fatal("dispute did not preserve original attempt")
		}
	}
	_, state, openErr := store.Open(e.store.Dir())
	if openErr != nil || state.SMS[0].Status != contract.SMSStatusUncertain || state.SMS[0].FailureReason != "" {
		t.Fatal("dispute not durable")
	}
}

func TestSMSAttemptEveryRefusalMustStillHold(t *testing.T) {
	ctx := context.Background()
	for _, scenario := range []string{"before-retry", "before-sync", "lookup-error", "earlier-sent", "all-refused"} {
		t.Run(scenario, func(t *testing.T) {
			dir, now := t.TempDir(), time.Now()
			p := &attemptFixture{}
			var ids []string
			p.submit = func(id, to, body string) (sms.SendResult, error) {
				if len(ids) > 0 {
					_, state, err := store.Open(filepath.Join(dir, "state"))
					if err != nil || len(state.SMS) != 1 || state.SMS[0].ProviderID != id ||
						state.SMS[0].Status != contract.SMSStatusUncertain || !slices.Equal(state.SMS[0].PriorAttemptIDs, ids) {
						t.Fatal("restart during submission would lose prior attempts")
					}
				}
				ids = append(ids, id)
				return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
			}
			p.lookup = func(id string) (sms.AttemptState, error) { return sms.AttemptFailed, nil }
			e := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
			dev, _ := enrollTwoPhones(t, e)
			req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
			_, _, firstErr := e.SendSMS(ctx, dev, string(contract.NewCallID()), req)
			id := e.state.SMS[0].ID
			second, _, secondErr := e.RetrySMS(ctx, dev, id)
			e.Close()
			if firstErr == nil || secondErr != nil || second.Message.Status != contract.SMSStatusFailed || len(ids) != 2 || ids[0] == ids[1] {
				t.Fatal("expected two distinct refused attempts")
			}

			p.lookup = func(attempt string) (sms.AttemptState, error) {
				if attempt == ids[0] {
					switch scenario {
					case "before-retry", "before-sync":
						return sms.AttemptUncertain, nil
					case "lookup-error":
						return sms.AttemptFailed, errors.New("unavailable")
					case "earlier-sent":
						return sms.AttemptSent, nil
					}
				}
				return sms.AttemptFailed, nil
			}
			restarted := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
			defer restarted.Close()
			if scenario == "all-refused" {
				if _, _, err := restarted.RetrySMS(ctx, dev, id); err != nil || len(ids) != 3 {
					t.Fatal("explicit retry denied despite complete evidence")
				}
				return
			}
			if scenario == "before-retry" {
				if _, _, err := restarted.RetrySMS(ctx, dev, id); err == nil || err.Code != contract.ErrSMSReconcileRequired || len(ids) != 2 {
					t.Fatal("a late dispute of the first attempt allowed a third submission")
				}
			}
			want := contract.SMSStatusUncertain
			if scenario == "earlier-sent" {
				want = contract.SMSStatusSent
			}
			view, err := restarted.ReconcileSMS(ctx, id)
			if err != nil || view.Message.Status != want {
				t.Fatal("reconciliation lost earlier evidence")
			}
			if _, _, err := restarted.RetrySMS(ctx, dev, id); err == nil || len(ids) != 2 {
				t.Fatal("retry bypassed earlier evidence after reconciliation")
			}
		})
	}
}

func TestSMSAttemptFreshJournalBeforeDisputeSync(t *testing.T) {
	ctx := context.Background()
	dir, now := t.TempDir(), time.Now()
	p := &attemptFixture{}
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
	}
	e := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
	dev, _ := enrollTwoPhones(t, e)
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	_, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req)
	e.Close()
	if err == nil || e.state.SMS[0].Status != contract.SMSStatusFailed {
		t.Fatal("expected refusal")
	}
	// A fresh pairing's journal has no record of the earlier pairing's attempt
	// (LookupAttempt returns AttemptUncertain).
	other := &fakeSMSProvider{}
	restored := startSMSEngine(t, dir, other, &now, &bytes.Buffer{})
	defer restored.Close()
	if _, _, err := restored.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSReconcileRequired || other.sendCount() != 0 {
		t.Fatal("fresh key on a new journal bypassed the earlier refusal")
	}
	if _, _, err := restored.RetrySMS(ctx, dev, e.state.SMS[0].ID); err == nil || err.Code != contract.ErrSMSReconcileRequired || other.sendCount() != 0 {
		t.Fatal("new journal retried an unverified refusal")
	}
	// Syncing moves the unverified refusal to uncertain without adding duplicates.
	for range 3 {
		if _, err := restored.SyncSMS(ctx); err != nil || len(restored.state.SMS) != 1 || restored.state.SMS[0].Status != contract.SMSStatusUncertain {
			t.Fatal("sync with fresh journal did not downgrade unverified refusal to uncertain")
		}
	}
	if _, _, err := restored.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSReconcileRequired || other.sendCount() != 0 {
		t.Fatal("fresh journal removed the duplicate guard")
	}
	req.Body = "unrelated"
	if _, _, err := restored.SendSMS(ctx, dev, string(contract.NewCallID()), req); err != nil || other.sendCount() != 1 {
		t.Fatal("unrelated send blocked after pairing change")
	}
}

func TestSMSAttemptSurvivesFullInboxAndRestart(t *testing.T) {
	ctx := context.Background()
	for _, refused := range []bool{false, true} {
		name := "uncertain"
		if refused {
			name = "refused-then-disputed"
		}
		t.Run(name, func(t *testing.T) {
			dir, now := t.TempDir(), time.Now().UTC().Truncate(time.Second)
			p := &attemptFixture{}
			calls := 0
			p.submit = func(id, to, body string) (sms.SendResult, error) {
				calls++
				if refused {
					return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
				}
				return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindTimeout, ProviderID: id, Ambiguous: true}
			}
			e := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
			dev, _ := enrollTwoPhones(t, e)
			req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
			key := string(contract.NewCallID())
			_, status, sendErr := e.SendSMS(ctx, dev, key, req)
			if calls != 1 || refused != (sendErr != nil) || !refused && status != http.StatusAccepted {
				e.Close()
				t.Fatal("unexpected first submission")
			}
			original := e.state.SMS[0]
			evidence := sms.AttemptUncertain
			if refused {
				evidence = sms.AttemptFailed
			}
			p.lookup = func(id string) (sms.AttemptState, error) {
				if id != original.ProviderID {
					t.Fatal("lost original attempt identity")
				}
				return evidence, nil
			}
			for i := range contract.MaxSMSMessages {
				p.inbox = append(p.inbox, sms.RawMessage{Direction: sms.DirectionInbound, Peer: "Link",
					Body: "incoming", ProviderID: string(contract.NewMessageID()), Timestamp: now.Add(time.Duration(i+1) * time.Second)})
			}
			now = now.Add(2 * time.Hour)
			_, syncErr := e.SyncSMS(ctx)
			e.Close()
			if syncErr != nil || len(e.state.SMS) != contract.MaxSMSMessages || e.state.SMS[0].ProviderID != p.inbox[len(p.inbox)-1].ProviderID {
				t.Fatal("inbox not capped or not newest first")
			}

			p.inbox = nil
			evidence = sms.AttemptUncertain
			if !refused {
				now = now.Add(contract.SMSRetention + time.Hour)
			}
			restarted := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
			defer restarted.Close()
			if _, _, err := restarted.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSReconcileRequired || calls != 1 {
				t.Fatal("newer receipts allowed a duplicate submission")
			}
			if _, _, err := restarted.RetrySMS(ctx, dev, original.ID); err == nil || err.Code != contract.ErrSMSReconcileRequired || calls != 1 {
				t.Fatal("retry lost the uncertain attempt")
			}
			evidence = sms.AttemptSent
			if result, err := restarted.ReconcileSMS(ctx, original.ID); err != nil || result.Message.Status != contract.SMSStatusSent || calls != 1 {
				t.Fatal("later positive evidence could not resolve the original send")
			}
		})
	}
}

func TestSMSAttemptRefusalReplayAcrossRestart(t *testing.T) {
	ctx := context.Background()
	dir, now := t.TempDir(), time.Now()
	p := &attemptFixture{}
	calls := 0
	p.submit = func(id, to, body string) (sms.SendResult, error) {
		calls++
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
	}
	e := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
	dev, _ := enrollTwoPhones(t, e)
	req := contract.SendSMSRequest{To: "0612345678", Body: "fixture"}
	key := string(contract.NewCallID())
	_, _, first := e.SendSMS(ctx, dev, key, req)
	if first == nil || first.Code != contract.ErrSMSUnavailable || first.Code.HTTPStatus() != http.StatusServiceUnavailable {
		e.Close()
		t.Fatal("expected a refusal")
	}
	replay := func(eng *Engine) {
		t.Helper()
		if _, status, err := eng.SendSMS(ctx, dev, key, req); status != 0 || err == nil || *err != *first || calls != 1 {
			t.Errorf("refusal changed on replay, success status %d, submissions %d", status, calls)
		}
	}
	replay(e)
	e.Close()
	restarted := startSMSEngine(t, dir, p, &now, &bytes.Buffer{})
	defer restarted.Close()
	replay(restarted)
	req.Body = "different"
	if _, _, err := restarted.SendSMS(ctx, dev, key, req); err == nil || err.Code != contract.ErrIdempotencyKeyReused || calls != 1 {
		t.Fatal("changed request reused a refusal key")
	}
}

func TestSMSAttemptFullOfOutstandingSendsDefersNewWork(t *testing.T) {
	ctx := context.Background()
	p := &attemptFixture{}
	e, _, _, _, _, now := newSMSTestEnv(t, p)
	dev, _ := enrollTwoPhones(t, e)
	rows := make([]*store.SMSRecord, contract.MaxSMSMessages)
	for i := range rows {
		at := now.Add(-time.Duration(i+1) * time.Minute)
		rows[i] = &store.SMSRecord{ID: contract.NewMessageID(), Direction: contract.DirectionOutbound,
			AttemptProvider: true, ProviderID: string(contract.NewMessageID()), Status: contract.SMSStatusUncertain,
			Peer: "+31612345678", Body: "pending", CreatedAt: at, UpdatedAt: at, UncertainSince: &at}
	}
	e.mu.Lock()
	e.state.SetSMS(rows)
	e.mu.Unlock()

	p.submit = func(string, string, string) (sms.SendResult, error) {
		t.Fatal("sent without room for a durable reservation")
		return sms.SendResult{}, nil
	}
	var confirmed string
	p.lookup = func(id string) (sms.AttemptState, error) {
		if id == confirmed {
			return sms.AttemptSent, nil
		}
		return sms.AttemptUncertain, nil
	}
	req := contract.SendSMSRequest{To: "0612345678", Body: "new"}
	if _, _, err := e.SendSMS(ctx, dev, string(contract.NewCallID()), req); err == nil || err.Code != contract.ErrSMSUnavailable || len(e.state.SMSIdempotency) != 0 {
		t.Fatal("accepted a new send with no safe slot")
	}
	p.inbox = []sms.RawMessage{{Direction: sms.DirectionInbound, Peer: "Link", Body: "incoming", ProviderID: "one", Timestamp: *now}}
	if _, err := e.SyncSMS(ctx); err == nil || err.Code != contract.ErrSMSUnavailable || len(p.imported) != 0 || len(e.state.SMS) != len(rows) {
		t.Fatal("discarded receipt or outstanding send under pressure")
	}
	confirmed = rows[0].ProviderID
	if res, err := e.SyncSMS(ctx); err != nil || res.NewInbound != 1 || res.ReconciledSent != 1 || len(p.imported) != 1 {
		t.Fatal("did not resume import after reconciliation freed a slot")
	}
	_, disk, err := store.Open(e.store.Dir())
	if err != nil || len(disk.SMS) != len(rows) || disk.SMS[0].ProviderID != "one" {
		t.Fatal("wrong durable inbox after recovery")
	}
	for i := 1; i < len(rows); i++ {
		if disk.SMS[i].ID != rows[i].ID || disk.SMS[i].Status != contract.SMSStatusUncertain {
			t.Fatal("lost or reordered protected rows")
		}
	}
}
