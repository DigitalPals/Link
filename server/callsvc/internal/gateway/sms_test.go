package gateway

import (
	"bytes"
	"context"
	"crypto/tls"
	"net/http/httptest"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/sms"
)

func (r *rig) texts() *Texts {
	p := r.SelectSMS()
	report := ready(r.poll(200))
	report.Audio, report.IncomingSIP = c.Unknown, c.Unknown
	r.report(report, c.Routes{SMS: true})
	if p.Health(context.Background()) != nil {
		r.Fatal("independent SMS health")
	}
	return p
}

func (r *rig) offer(ctx context.Context, p *Texts, id c.Token) <-chan error {
	return r.offerAfter(ctx, p, id, "")
}

func (r *rig) offerAfter(ctx context.Context, p *Texts, id, previous c.Token) <-chan error {
	r.Helper()
	done := make(chan error, 1)
	go func() {
		var err error
		body := strings.Repeat("雪🌎", 250)
		if previous == "" {
			_, err = p.SendAttempt(ctx, string(id), "+31612345678", body)
		} else {
			_, err = p.RetryAttempt(ctx, string(previous), string(id), "+31612345678", body)
		}
		done <- err
	}()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		p.mu.Lock()
		waiting := p.j != nil && p.j.waiting != nil
		p.mu.Unlock()
		if waiting {
			return done
		}
		time.Sleep(time.Millisecond)
	}
	r.Fatal("no command")
	return nil
}

func TestSMSLostAcknowledgements(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	id := randomToken()
	result := c.SMSResult{Binding: r.claim.Binding, ID: id, Parts: 2, Send: sms.AttemptUncertain, Delivery: c.DeliveryUnknown}
	post := func(want int) { r.request(c.SMSResultPath, r.claim.Credential, wire(result), want) }
	poll := wire(c.Poll{Binding: r.claim.Binding})
	next := func(want int) []byte { return r.request(c.SMSNextPath, r.claim.Credential, poll, want) }
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := r.offer(ctx, p, id)
	post(409)
	r.request(c.SMSNextPath, randomToken(), poll, 401)
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
	raw := next(200)
	cmd, err := c.Decode[c.SMSCommand](raw)
	if err != nil || cmd.ID != id || len(raw) <= c.MaxBytes {
		t.Fatal("command mismatch")
	}
	next(202)
	cancel()
	if err := <-done; !sms.IsAmbiguous(err) || sms.ProviderIDFrom(err) != string(id) {
		t.Fatal("lost reply became retryable")
	}
	r.restart()
	p = r.SelectSMS()
	next(409)
	p = r.texts()
	next(202)
	if _, err := p.SendAttempt(context.Background(), string(id), "+31612345678", "changed"); !sms.IsAmbiguous(err) {
		t.Fatal("replayed attempt")
	}
	post(202)
	result.Send = sms.AttemptSent
	post(202)
	post(202)
	result.Parts = 1
	post(409)
	result.Parts = 2
	result.Delivery = c.DeliveryFailed
	post(202)
	result.Delivery = c.Delivered
	post(409)
	result.Send, result.Delivery = sms.AttemptFailed, c.DeliveryUnknown
	post(409)
	r.restart()
	p = r.texts()
	if state, err := p.LookupAttempt(context.Background(), string(id)); err != nil || state != sms.AttemptSent {
		t.Fatal("delivery reversed submission")
	}
	if state, _ := p.LookupAttempt(context.Background(), string(randomToken())); state != sms.AttemptUncertain {
		t.Fatal("inferred missing evidence")
	}
	next(202)
}

func TestSMSTimeoutBeforeReleaseAndDefiniteRefusal(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	next := func(want int) {
		r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), want)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := r.offer(ctx, p, randomToken())
	cancel()
	if !sms.IsAmbiguous(<-done) {
		t.Fatal("timeout")
	}
	next(202)
	id := randomToken()
	done = r.offer(context.Background(), p, id)
	next(200)
	r.request(c.SMSResultPath, r.claim.Credential, wire(c.SMSResult{Binding: r.claim.Binding, ID: id, Parts: 0, Send: sms.AttemptFailed, Delivery: c.DeliveryUnknown}), 202)
	if err := <-done; sms.KindOf(err) != sms.ErrKindRejected || sms.ProviderIDFrom(err) != string(id) {
		t.Fatal("lost refusal")
	}
}

func TestSMSReceiptSurvivesRestartDeletionAndRePair(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	body := strings.Repeat("🌍", c.MaxSMSTextBytes/4)
	m := c.SMSIncoming{Binding: r.claim.Binding, ID: randomToken(), Received: r.clock.UnixMilli(), Sender: c.EncodeSMSData("Link"), Body: c.EncodeSMSData(body)}
	push := func(want int) { r.request(c.SMSIncomingPath, r.claim.Credential, wire(m), want) }
	push(202)
	r.restart()
	p = r.texts()
	push(202)
	m.Received++
	push(409)
	m.Received--
	rows, err := p.ListMessages(context.Background())
	if err != nil || len(rows) != 1 || rows[0].Body != body || rows[0].Timestamp.UnixMilli() != m.Received {
		t.Fatal("receipt lost or duplicated")
	}
	first := rows[0].ProviderID
	if p.Imported([]string{first}) != nil || !private(p.j.path, false) {
		t.Fatal("inbox acknowledgement")
	}
	r.restart()
	p = r.texts()
	push(202)
	rows, err = p.ListMessages(context.Background())
	if err != nil || len(rows) != 0 {
		t.Fatal("resurrected deleted receipt")
	}
	previous := m.ID
	m.ID = randomToken()
	push(202)
	r.admin("revoke")
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.restart()
	r.pair()
	r.admin("sms on")
	p = r.texts()
	push(401)
	if rows, err = p.ListMessages(context.Background()); err != nil || len(rows) != 0 {
		t.Fatal("reassigned old receipts")
	}
	m.Binding, m.ID = r.claim.Binding, previous
	push(202)
	if rows, err = p.ListMessages(context.Background()); err != nil || len(rows) != 1 || rows[0].ProviderID == first {
		t.Fatal("receipt identity crossed pairings")
	}
}

func TestSMSRequestIsolation(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.sip = true
	r.admin("calls on")
	r.admin("sms on")
	p := r.SelectSMS()
	both := c.Routes{Calls: true, SMS: true}
	r.report(ready(r.poll(200)), both)
	h := &handler{slot: r.Slot, lan: netip.MustParsePrefix("192.168.10.0/24"), pixel: netip.MustParseAddr("192.168.10.3")}
	post := func(path string, data []byte, want int) {
		t.Helper()
		req := httptest.NewRequest("POST", path, bytes.NewReader(data))
		req.RemoteAddr = "192.168.10.3:1234"
		req.TLS = &tls.ConnectionState{Version: tls.VersionTLS13}
		req.Header.Set("Authorization", "Bearer "+string(r.claim.Credential))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != want || rec.Body.Len() != 0 || rec.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("HTTP %d", rec.Code)
		}
	}
	large := wire(c.SMSIncoming{Binding: r.claim.Binding, ID: randomToken(), Received: 1, Sender: c.EncodeSMSData("Link"), Body: c.EncodeSMSData(strings.Repeat("雪", 500))})
	post(c.SMSIncomingPath, large, 202)
	post(c.SMSNextPath, large, 400)
	post(c.SMSResultPath, large, 400)
	h.smsRequests = 120
	post(c.SMSNextPath, nil, 429)
	if r.Routes() != both || h.requests != 0 {
		t.Fatal("voice budget/evidence consumed")
	}
	r.ticks = c.ReportTTL
	if p.Health(context.Background()) == nil {
		t.Fatal("renewed evidence")
	}
	r.report(ready(r.poll(200)), both)
	if os.WriteFile(p.j.path, []byte("broken"), 0600) != nil {
		t.Fatal("fixture")
	}
	r.restart()
	p = r.SelectSMS()
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	if p.Health(context.Background()) == nil {
		t.Fatal("broken journal allowed")
	}
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 503)
}

func TestSMSShortCodeIsDefinitivelyRejected(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	id := string(randomToken())
	_, err := p.SendAttempt(context.Background(), id, "1233", "fixture")
	if sms.KindOf(err) != sms.ErrKindRejected || sms.IsAmbiguous(err) || sms.ProviderIDFrom(err) != id || len(p.j.book.Outgoing) != 0 {
		t.Fatal("local refusal treated as a possible radio submission")
	}
}

func TestSMSDisputedRefusalSurvivesRestart(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	id := randomToken()
	done := r.offer(context.Background(), p, id)
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 200)
	rejected := c.SMSResult{Binding: r.claim.Binding, ID: id, Parts: 2, Send: sms.AttemptFailed, Delivery: c.DeliveryUnknown}
	post := func(res c.SMSResult, status int) { r.request(c.SMSResultPath, r.claim.Credential, wire(res), status) }
	post(rejected, 202)
	if err := <-done; sms.KindOf(err) != sms.ErrKindRejected {
		t.Fatal("missing refusal")
	}
	conflict := rejected
	conflict.Send = sms.AttemptUncertain
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	retry := r.offerAfter(ctx, p, randomToken(), id)
	post(conflict, 409)
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 202)
	cancel()
	if !sms.IsAmbiguous(<-retry) {
		t.Fatal("released a retry after contradictory evidence")
	}
	r.restart()
	p = r.texts()
	post(conflict, 202)
	post(rejected, 202)
	if state, err := p.LookupAttempt(context.Background(), string(id)); err != nil || state != sms.AttemptUncertain {
		t.Fatal("late evidence left retry enabled")
	}
	if _, err := p.RetryAttempt(context.Background(), string(id), string(randomToken()), "+31612345678", "fixture"); !sms.IsAmbiguous(err) {
		t.Fatal("restarted service accepted retry")
	}
}

func TestSMSFirstDisputeVetoesWaitingThirdAttempt(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	next := func(status int) {
		r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), status)
	}
	first, second := randomToken(), randomToken()
	refuse := func(id, previous c.Token) {
		done := r.offerAfter(context.Background(), p, id, previous)
		next(200)
		result := c.SMSResult{Binding: r.claim.Binding, ID: id, Parts: 1, Send: sms.AttemptFailed, Delivery: c.DeliveryUnknown}
		r.request(c.SMSResultPath, r.claim.Credential, wire(result), 202)
		if sms.KindOf(<-done) != sms.ErrKindRejected {
			t.Fatal("expected definite refusal")
		}
	}
	refuse(first, "")
	refuse(second, first)
	r.restart()
	p = r.texts()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	third := r.offerAfter(ctx, p, randomToken(), second)
	conflict := c.SMSResult{Binding: r.claim.Binding, ID: first, Parts: 1, Send: sms.AttemptUncertain, Delivery: c.DeliveryUnknown}
	r.request(c.SMSResultPath, r.claim.Credential, wire(conflict), 409)
	next(202)
	cancel()
	if !sms.IsAmbiguous(<-third) {
		t.Fatal("dispute did not block release")
	}
	r.restart()
	p = r.texts()
	newID := string(randomToken())
	_, err := p.RetryAttempt(context.Background(), string(second), newID, "+31612345678", "fixture")
	if _, reserved := p.j.book.Outgoing[newID]; !sms.IsAmbiguous(err) || reserved {
		t.Fatal("restart lost earlier dispute")
	}
}

// SMS follows the pairing without a restart: removal stops it, a waiting
// send stays uncertain, and the next pairing gets its own journal while
// the old one stays on disk.
func TestSMSFollowsRePairingWithoutRestart(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	m := c.SMSIncoming{Binding: r.claim.Binding, ID: randomToken(), Received: r.clock.UnixMilli(), Sender: c.EncodeSMSData("Link"), Body: c.EncodeSMSData("fixture")}
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(m), 202)
	old := p.j.path
	id := randomToken()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	waiting := r.offer(ctx, p, id)
	oldClaim := r.claim
	if _, code := r.Remove(); code != "" {
		t.Fatal(code)
	}
	r.request(c.SMSNextPath, oldClaim.Credential, wire(c.Poll{Binding: oldClaim.Binding}), 401)
	if err := p.Health(context.Background()); sms.KindOf(err) != sms.ErrKindDisabled || p.SMSEnabled() {
		t.Fatalf("SMS health without pairing = %v (enabled=%v)", err, p.SMSEnabled())
	}
	cancel()
	if err := <-waiting; !sms.IsAmbiguous(err) {
		t.Fatal("removal settled a waiting send")
	}

	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	r.admin("sms on")
	if r.texts() != p || p.j.path == old || !private(old, false) || !private(p.j.path, false) {
		t.Fatal("new pairing reused or dropped a journal")
	}
	if rows, err := p.ListMessages(context.Background()); err != nil || len(rows) != 0 {
		t.Fatal("old pairing's texts in the new journal")
	}
	if state, _ := p.LookupAttempt(context.Background(), string(id)); state != sms.AttemptUncertain {
		t.Fatal("old attempt answered by the new pairing")
	}
	r.request(c.SMSIncomingPath, oldClaim.Credential, wire(m), 401)
	m.Binding = r.claim.Binding
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(m), 202)
	done := r.offer(context.Background(), p, randomToken())
	cmd, err := c.Decode[c.SMSCommand](r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 200))
	if err != nil {
		t.Fatal(err)
	}
	r.request(c.SMSResultPath, r.claim.Credential, wire(c.SMSResult{Binding: r.claim.Binding, ID: cmd.ID, Parts: 1, Send: sms.AttemptSent, Delivery: c.DeliveryUnknown}), 202)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

// A send whose pairing is replaced while it waits never takes the new
// pairing's result, and the new Pixel never sees the old command.
func TestSMSWaitingSendAcrossPairings(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	waiting := r.offer(ctx, p, randomToken())
	r.admin("revoke")
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	r.admin("sms on")
	r.texts()
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 202)
	cancel()
	if err := <-waiting; !sms.IsAmbiguous(err) {
		t.Fatal("old send settled")
	}
}

func TestSMSIncomingSignalsOnlyAfterDurableReceipt(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	readyCh := p.IncomingReady()
	if readyCh == nil {
		t.Fatal("missing incoming signal channel")
	}
	expectSignal := func(want bool, label string) {
		t.Helper()
		select {
		case <-readyCh:
			if !want {
				t.Fatalf("%s: unexpected incoming signal", label)
			}
		default:
			if want {
				t.Fatalf("%s: missing incoming signal", label)
			}
		}
	}
	expectSignal(false, "initial")

	// Non-incoming SMS paths never signal an inbox receipt.
	poll := wire(c.Poll{Binding: r.claim.Binding})
	r.request(c.SMSNextPath, r.claim.Credential, poll, 202)
	expectSignal(false, "idle next")
	id := randomToken()
	done := r.offer(context.Background(), p, id)
	r.request(c.SMSNextPath, r.claim.Credential, poll, 200)
	expectSignal(false, "released command")
	r.request(c.SMSResultPath, r.claim.Credential, wire(c.SMSResult{
		Binding: r.claim.Binding, ID: id, Parts: 1, Send: sms.AttemptSent, Delivery: c.DeliveryUnknown,
	}), 202)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	expectSignal(false, "outbound result")

	// Rejected, unauthorized, invalid, ineligible, and throttled incoming requests never signal.
	m := c.SMSIncoming{
		Binding:  r.claim.Binding,
		ID:       randomToken(),
		Received: r.clock.UnixMilli(),
		Sender:   c.EncodeSMSData("Link"),
		Body:     c.EncodeSMSData("durable fixture"),
	}
	raw := wire(m)
	if status, _ := r.exchange(c.SMSIncomingPath, r.claim.Credential, raw, false); status != 400 {
		t.Fatalf("invalid incoming status %d", status)
	}
	expectSignal(false, "invalid 400")
	r.request(c.SMSIncomingPath, randomToken(), raw, 401)
	expectSignal(false, "wrong bearer 401")
	badBinding := m
	badBinding.Binding = randomToken()
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(badBinding), 401)
	expectSignal(false, "wrong binding 401")

	r.ticks = c.ReportTTL
	r.request(c.SMSIncomingPath, r.claim.Credential, raw, 409)
	expectSignal(false, "expired report 409")
	r.ticks = 0
	p = r.texts()

	h := &handler{slot: r.Slot, lan: netip.MustParsePrefix("192.168.10.0/24"), pixel: netip.MustParseAddr("192.168.10.3"), smsRequests: 120}
	req := httptest.NewRequest("POST", c.SMSIncomingPath, bytes.NewReader(raw))
	req.RemoteAddr = "192.168.10.3:1234"
	req.TLS = &tls.ConnectionState{Version: tls.VersionTLS13}
	req.Header.Set("Authorization", "Bearer "+string(r.claim.Credential))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 429 {
		t.Fatalf("throttled status %d", rec.Code)
	}
	expectSignal(false, "throttled 429")

	// Durable receipt signals, and the receipt is already on disk when the signal arrives.
	r.request(c.SMSIncomingPath, r.claim.Credential, raw, 202)
	expectSignal(true, "first durable receipt")
	disk, err := os.ReadFile(p.j.path)
	if err != nil || !bytes.Contains(disk, []byte(p.j.receiptID(m.ID))) {
		t.Fatal("signal fired without durable receipt on disk")
	}

	// Duplicate redelivery (before and after Imported) and conflict (409) do not signal again.
	r.request(c.SMSIncomingPath, r.claim.Credential, raw, 202)
	expectSignal(false, "duplicate before import")
	conflict := m
	conflict.Body = c.EncodeSMSData("changed")
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(conflict), 409)
	expectSignal(false, "conflict 409")
	if err := p.Imported([]string{p.j.receiptID(m.ID)}); err != nil {
		t.Fatal(err)
	}
	r.request(c.SMSIncomingPath, r.claim.Credential, raw, 202)
	expectSignal(false, "duplicate after import")

	// A burst of durable receipts coalesces into one buffered signal without blocking.
	const burst = 20
	for range burst {
		item := c.SMSIncoming{
			Binding:  r.claim.Binding,
			ID:       randomToken(),
			Received: r.clock.UnixMilli(),
			Sender:   c.EncodeSMSData("Link"),
			Body:     c.EncodeSMSData("burst"),
		}
		r.request(c.SMSIncomingPath, r.claim.Credential, wire(item), 202)
	}
	expectSignal(true, "coalesced burst")
	expectSignal(false, "burst coalesced to one")
	rows, err := p.ListMessages(context.Background())
	if err != nil || len(rows) != burst {
		t.Fatalf("burst rows=%d err=%v", len(rows), err)
	}

	// A failed save (503) never signals, and a broken journal never signals afterwards.
	path := p.j.path
	saved, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = os.Remove(path)
		_ = os.WriteFile(path, saved, 0600)
	})
	unsaved := c.SMSIncoming{
		Binding:  r.claim.Binding,
		ID:       randomToken(),
		Received: r.clock.UnixMilli(),
		Sender:   c.EncodeSMSData("Link"),
		Body:     c.EncodeSMSData("must not signal"),
	}
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(unsaved), 503)
	expectSignal(false, "failed save 503")
	r.request(c.SMSIncomingPath, r.claim.Credential, wire(unsaved), 503)
	expectSignal(false, "broken journal 503")
	if _, err := p.ListMessages(context.Background()); err == nil {
		t.Fatal("broken journal returned messages")
	}
}

func TestSMSEnabledAndDisabledVsTransientHealth(t *testing.T) {
	r := newRig(t)
	p := r.SelectSMS()
	if p.SMSEnabled() {
		t.Fatal("enabled before pairing")
	}
	if err := p.Health(context.Background()); sms.KindOf(err) != sms.ErrKindDisabled {
		t.Fatalf("unpaired health = %v, want disabled", err)
	}
	if _, err := p.ListMessages(context.Background()); sms.KindOf(err) != sms.ErrKindDisabled {
		t.Fatalf("unpaired list = %v, want disabled", err)
	}

	r.pair()
	if p.SMSEnabled() {
		t.Fatal("enabled while switch off")
	}
	if err := p.Health(context.Background()); sms.KindOf(err) != sms.ErrKindDisabled {
		t.Fatalf("switch-off health = %v, want disabled", err)
	}

	r.admin("sms on")
	if !p.SMSEnabled() {
		t.Fatal("not enabled after sms on")
	}
	if err := p.Health(context.Background()); sms.KindOf(err) != sms.ErrKindTransient {
		t.Fatalf("offline health = %v, want transient", err)
	}

	r.texts()
	if err := p.Health(context.Background()); err != nil {
		t.Fatalf("ready health = %v", err)
	}

	r.admin("sms off")
	if p.SMSEnabled() {
		t.Fatal("still enabled after sms off")
	}
	if err := p.Health(context.Background()); sms.KindOf(err) != sms.ErrKindDisabled {
		t.Fatalf("turned-off health = %v, want disabled", err)
	}
}

func BenchmarkGatewaySMSIdlePoll(b *testing.B) {
	dir := b.TempDir()
	// Create a journal with 500 already-imported receipts and 100 completed attempts
	// to mirror long-running production state where idle ListMessages + LookupAttempt run every 15s.
	j := &journal{
		path:            dir + "/sms-bench.json",
		pendingIncoming: make(map[string]struct{}),
		attemptStates:   make(map[string]sms.AttemptState),
		book:            smsBook{Incoming: make(map[string]receipt), Outgoing: make(map[string]attempt)},
	}
	var sampleID string
	for i := range 500 {
		id := string(randomToken())
		j.book.Incoming[id] = receipt{Hash: [32]byte{byte(i + 1)}}
	}
	for i := range 100 {
		id := string(randomToken())
		if i == 0 {
			sampleID = id
		}
		j.book.Outgoing[id] = attempt{Released: true}
		j.attemptStates[id] = sms.AttemptSent
	}
	b.Run("StateLookup", func(b *testing.B) {
		b.ReportAllocs()
		for range b.N {
			if j.state(sampleID) != sms.AttemptSent {
				b.Fatal("unexpected state")
			}
		}
	})
}
