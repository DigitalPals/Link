package engine

import (
	"context"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/sms"
)

func smsIDs(recs []*store.SMSRecord) []string {
	out := make([]string, 0, len(recs))
	for _, r := range recs {
		out = append(out, string(r.ID))
	}
	return out
}

func historyIDs(recs []*store.HistoryRecord) []string {
	out := make([]string, 0, len(recs))
	for _, r := range recs {
		out = append(out, string(r.CallID))
	}
	return out
}

// TestReadsNeverServeExpiredRecordsAcrossClockJumps: reads prune by the
// exact earliest deadline (skipping the scan until then), so at every
// instant, including a nanosecond either side of each record's retention
// boundary and after a 91-day jump, they return what a full prune at that
// instant would keep.
func TestReadsNeverServeExpiredRecordsAcrossClockJumps(t *testing.T) {
	dir := t.TempDir()
	t0 := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	devID := contract.DeviceID("10000000-0000-4000-8000-000000000001")

	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	st.Devices[devID] = &store.Device{ID: devID, Name: "iPhone Duo", Enabled: true, CreatedAt: t0}
	var smsRefs []*store.SMSRecord
	var histRefs []*store.HistoryRecord
	for k := 1; k <= 12; k++ {
		at := t0.Add(-contract.SMSRetention + time.Duration(k)*time.Hour)
		status := contract.SMSStatusReceived
		if k == 5 {
			status = contract.SMSStatusUncertain // never dropped by age
		}
		r := &store.SMSRecord{
			ID: contract.NewMessageID(), Direction: contract.DirectionInbound, Status: status,
			Peer: "+31612345678", Body: fmt.Sprint("bericht ", k), ProviderID: fmt.Sprint(k),
			Fingerprint: store.SMSFingerprint(contract.DirectionInbound, "+31612345678", at, fmt.Sprint("bericht ", k)),
			CreatedAt:   at.Add(-time.Minute), UpdatedAt: at,
		}
		cp := *r
		st.SMS = append(st.SMS, r)
		smsRefs = append(smsRefs, &cp)

		ended := t0.Add(-contract.HistoryRetention + time.Duration(k)*time.Hour + 30*time.Minute)
		h := &store.HistoryRecord{
			CallID:    contract.CallID(fmt.Sprintf("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f%02d", k)),
			Direction: contract.DirectionInbound, EndReason: contract.EndCompleted,
			Devices:   map[contract.DeviceID]contract.DeviceCallState{devID: contract.DeviceAnswered},
			StartedAt: ended.Add(-time.Minute), EndedAt: ended,
		}
		hc := *h
		st.History = append(st.History, h)
		histRefs = append(histRefs, &hc)
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}

	clock := &fakeClock{t: t0}
	env := newLineEnv(t, dir, nil, clock)
	eng := env.eng

	check := func(label string) {
		t.Helper()
		now := clock.Now()
		wantSMS := smsIDs(store.PruneSMS(append([]*store.SMSRecord(nil), smsRefs...), now))
		var gotSMS []string
		for _, m := range eng.ListSMSMessages(contract.SMSQuery{Limit: 100}).Messages {
			gotSMS = append(gotSMS, string(m.MessageID))
		}
		if strings.Join(gotSMS, ",") != strings.Join(wantSMS, ",") {
			t.Fatalf("%s: listed texts %v, want %v", label, gotSMS, wantSMS)
		}
		kept := map[string]bool{}
		for _, id := range wantSMS {
			kept[id] = true
		}
		for _, r := range smsRefs {
			_, apiErr := eng.GetSMSMessage(r.ID)
			if (apiErr == nil) != kept[string(r.ID)] {
				t.Fatalf("%s: GetSMSMessage(%s) found=%v, want %v", label, r.ID, apiErr == nil, kept[string(r.ID)])
			}
		}
		if n := len(eng.AdminListSMS().Messages); n != len(wantSMS) {
			t.Fatalf("%s: admin lists %d texts, want %d", label, n, len(wantSMS))
		}

		hs := &store.State{History: append([]*store.HistoryRecord(nil), histRefs...)}
		hs.PruneHistory(now)
		wantHist := historyIDs(hs.History)
		sort.Strings(wantHist)
		var gotHist []string
		for _, e := range eng.ListHistory(devID, contract.HistoryQuery{Limit: contract.MaxHistoryLimit}).Entries {
			gotHist = append(gotHist, string(e.CallID))
		}
		sort.Strings(gotHist)
		if strings.Join(gotHist, ",") != strings.Join(wantHist, ",") {
			t.Fatalf("%s: history %v, want %v", label, gotHist, wantHist)
		}
	}

	check("start")
	for k := 1; k <= 12; k++ {
		r, h := smsRefs[k-1], histRefs[k-1]
		for _, at := range []time.Time{r.UpdatedAt.Add(contract.SMSRetention), r.UpdatedAt.Add(contract.SMSRetention + time.Nanosecond)} {
			clock.Add(at.Sub(clock.Now()))
			check(fmt.Sprintf("sms %d at %v", k, at.Sub(r.UpdatedAt)-contract.SMSRetention))
		}
		for _, at := range []time.Time{h.EndedAt.Add(contract.HistoryRetention), h.EndedAt.Add(contract.HistoryRetention + time.Nanosecond)} {
			clock.Add(at.Sub(clock.Now()))
			check(fmt.Sprintf("history %d at %v", k, at.Sub(h.EndedAt)-contract.HistoryRetention))
		}
	}
	clock.Add(91 * 24 * time.Hour)
	check("after 91 days")
	if n := len(eng.ListSMSMessages(contract.SMSQuery{Limit: 100}).Messages); n != 1 {
		t.Fatalf("%d texts after 91 days, want only the uncertain one", n)
	}

	// What retention dropped reaches disk with the next flush.
	eng.Flush()
	_, disk, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	if len(disk.SMS) != 1 || len(disk.History) != 0 {
		t.Fatalf("on disk after pruning: %d texts, %d history entries", len(disk.SMS), len(disk.History))
	}
}

// TestAuthFailureBucketsStayBounded: failed authentications from rotating
// addresses keep at most maxAuthBuckets buckets and write nothing to disk
// until the next flush; a repeating source is still refused.
func TestAuthFailureBucketsStayBounded(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, nil, clock)
	env.enrollPhones(t)
	env.eng.Flush()
	syncs := env.eng.store.SyncCount()

	for i := 0; i < 5000; i++ {
		_, apiErr := env.eng.AuthenticateDevice(fmt.Sprintf("100.64.%d.%d", i/250, i%250), "not-a-device-token")
		if apiErr == nil || apiErr.Code != contract.ErrUnauthorized {
			t.Fatalf("failure %d: %v", i, apiErr)
		}
	}
	if n := env.eng.limiter.Len(); n > maxAuthBuckets+16 {
		t.Fatalf("%d rate limit buckets after 5000 sources, want at most about %d", n, maxAuthBuckets)
	}
	if env.eng.store.SyncCount() != syncs {
		t.Fatal("authentication failures wrote to disk")
	}

	limited := false
	for i := 0; i < 50 && !limited; i++ {
		_, apiErr := env.eng.AuthenticateDevice("100.64.200.1", "not-a-device-token")
		limited = apiErr != nil && apiErr.Code == contract.ErrRateLimited
	}
	if !limited {
		t.Fatal("a repeating source was never rate limited")
	}

	env.eng.Flush()
	if env.eng.store.SyncCount() == syncs {
		t.Fatal("flush did not write the buckets")
	}
	_, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	auth := 0
	for k := range st.RateLimits {
		if strings.HasPrefix(k, authBucketPrefix) {
			auth++
		}
	}
	if auth == 0 || auth > maxAuthBuckets {
		t.Fatalf("%d auth buckets saved", auth)
	}
}

// TestBarrierAndBackgroundWritesKeepTheNewestState: a poll's background
// write and a delete's barrier write of the same file never leave older
// bytes on disk, with or without a flush in between.
func TestBarrierAndBackgroundWritesKeepTheNewestState(t *testing.T) {
	ts := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	prov := &fakeSMSProvider{}
	for i := 1; i <= 3; i++ {
		prov.inbox = append(prov.inbox, sms.RawMessage{ProviderID: fmt.Sprint(300 + i), Direction: sms.DirectionInbound,
			Peer: "0612345678", Body: fmt.Sprint("bericht ", i), Timestamp: ts.Add(time.Duration(i) * time.Second)})
	}
	dir := t.TempDir()
	clock := &fakeClock{t: ts.Add(time.Minute)}
	env := newLineEnv(t, dir, prov, clock)
	_, _, android := env.enrollPhones(t)
	reopen := func() *store.State {
		t.Helper()
		_, st, err := store.Open(filepath.Join(dir, "state"))
		if err != nil {
			t.Fatal(err)
		}
		return st
	}

	for round := 0; round < 20; round++ {
		if _, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil {
			t.Fatal(apiErr)
		}
		clock.Add(contract.SMSPollInterval)
	}
	list := env.eng.ListSMSMessages(contract.SMSQuery{Limit: 10}).Messages
	if len(list) != 3 {
		t.Fatalf("%d texts", len(list))
	}
	if apiErr := env.eng.DeleteSMS(android, contract.SMSDeleteRequest{MessageIDs: []contract.MessageID{list[0].MessageID}}); apiErr != nil {
		t.Fatal(apiErr)
	}
	// The delete's barrier wrote sms.json with everything before it.
	if st := reopen(); len(st.SMS) != 2 || len(st.SMSTombstones) != 1 {
		t.Fatalf("after the delete: %d texts, %d tombstones on disk", len(st.SMS), len(st.SMSTombstones))
	}

	prov.mu.Lock()
	prov.inbox = append(prov.inbox, sms.RawMessage{ProviderID: "304", Direction: sms.DirectionInbound,
		Peer: "0612345678", Body: "bericht 4", Timestamp: ts.Add(4 * time.Second)})
	prov.mu.Unlock()
	if r, apiErr := env.eng.SyncSMS(context.Background()); apiErr != nil || r.NewInbound != 1 {
		t.Fatalf("sync: %+v %v", r, apiErr)
	}
	env.eng.Flush()
	st := reopen()
	if len(st.SMS) != 3 || len(st.SMSTombstones) != 1 {
		t.Fatalf("after the next poll: %d texts, %d tombstones on disk", len(st.SMS), len(st.SMSTombstones))
	}
	for _, r := range st.SMS {
		if r.ID == list[0].MessageID {
			t.Fatal("the deleted text came back")
		}
	}
}

// TestPersisterKeepsTheNewestBytes: the background writer keeps only the
// newest pending bytes per file, never replaces a file with older bytes,
// lets a barrier drop an older pending write, and drains on close.
func TestPersisterKeepsTheNewestBytes(t *testing.T) {
	fs, _, err := store.Open(filepath.Join(t.TempDir(), "state"))
	if err != nil {
		t.Fatal(err)
	}
	p := newPersister(fs, slog.New(slog.DiscardHandler))
	path := filepath.Join(fs.Dir(), "sms.json")
	enc := func(n int) []byte { return []byte(fmt.Sprintf("{\"n\":%d}\n", n)) }
	w := func(n int) *pendingWrite { return &pendingWrite{seq: uint64(n), data: enc(n), what: "test"} }
	onDisk := func() string {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}

	for i := 1; i <= 200; i++ {
		p.submit(store.DomainSMS, w(i))
	}
	p.flush()
	if got := onDisk(); got != string(enc(200)) {
		t.Fatalf("after 200 submits: %q", got)
	}
	if err := p.writeNow(store.DomainSMS, w(150)); err != nil {
		t.Fatal(err)
	}
	p.submit(store.DomainSMS, w(199))
	p.flush()
	if got := onDisk(); got != string(enc(200)) {
		t.Fatalf("older bytes replaced newer ones: %q", got)
	}

	// Stall the writer on write 250, queue 260, then a barrier with 300.
	smsIdx := store.DomainSMS.Index()
	p.writeMu[smsIdx].Lock()
	p.submit(store.DomainSMS, w(250))
	for {
		p.mu.Lock()
		taken := p.pending[smsIdx] == nil && p.busy == 1
		p.mu.Unlock()
		if taken {
			break
		}
		time.Sleep(time.Millisecond)
	}
	p.submit(store.DomainSMS, w(260))
	done := make(chan error, 1)
	go func() { done <- p.writeNow(store.DomainSMS, w(300)) }()
	// Let writeNow contend on writeMu while write 250 holds it and write 260 is queued;
	// writeNow drops pending 260 only after 300 succeeds, and write() rejects any older seq.
	time.Sleep(5 * time.Millisecond)
	p.writeMu[smsIdx].Unlock()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	p.flush()
	if got := onDisk(); got != string(enc(300)) {
		t.Fatalf("after the barrier: %q", got)
	}

	p.submit(store.DomainSMS, w(400))
	p.close()
	if got := onDisk(); got != string(enc(400)) {
		t.Fatalf("close did not drain: %q", got)
	}
	p.submit(store.DomainSMS, w(500))
	if got := onDisk(); got != string(enc(500)) {
		t.Fatalf("a submit after close was not written: %q", got)
	}
	p.close()
}

// blockingSMSProvider holds SendAttempt in flight so we can verify SyncSMS
// never overlaps an active submission.
type blockingSMSProvider struct {
	*fakeSMSProvider
	sending     chan struct{}
	finishSend  chan struct{}
	mu          sync.Mutex
	listsDuring int
	inSend      bool
}

func (b *blockingSMSProvider) SendAttempt(ctx context.Context, id, recipient, body string) (sms.SendResult, error) {
	b.mu.Lock()
	b.inSend = true
	b.mu.Unlock()
	b.sending <- struct{}{}
	<-b.finishSend
	res, err := b.fakeSMSProvider.SendAttempt(ctx, id, recipient, body)
	b.mu.Lock()
	b.inSend = false
	b.mu.Unlock()
	return res, err
}

func (b *blockingSMSProvider) ListMessages(ctx context.Context) ([]sms.RawMessage, error) {
	b.mu.Lock()
	if b.inSend {
		b.listsDuring++
	}
	b.mu.Unlock()
	return b.fakeSMSProvider.ListMessages(ctx)
}

// TestSMSSyncDoesNotOverlapInFlightSend: SyncSMS waits on smsJournalSem while
// SendAttempt is in flight and resumes cleanly once the send is recorded.
func TestSMSSyncDoesNotOverlapInFlightSend(t *testing.T) {
	prov := &blockingSMSProvider{
		fakeSMSProvider: &fakeSMSProvider{},
		sending:         make(chan struct{}),
		finishSend:      make(chan struct{}),
	}
	dir := t.TempDir()
	clock := &fakeClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}
	env := newLineEnv(t, dir, prov, clock)
	_, _, android := env.enrollPhones(t)

	sent := make(chan *APIError, 1)
	go func() {
		_, _, apiErr := env.eng.SendSMS(context.Background(), android, "7d3f2c8a-1e7b-4d4c-8e9a-1f2b3c4d5e6f",
			contract.SendSMSRequest{To: "0612345678", Body: "Hoi"})
		sent <- apiErr
	}()
	<-prov.sending
	short, cancelShort := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancelShort()
	if _, apiErr := env.eng.SyncSMS(short); apiErr == nil {
		t.Fatal("a sync ran while a send was in flight")
	}
	close(prov.finishSend)
	if apiErr := <-sent; apiErr != nil {
		t.Fatal(apiErr)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, apiErr := env.eng.SyncSMS(ctx); apiErr != nil {
		t.Fatal(apiErr)
	}
	prov.mu.Lock()
	during := prov.listsDuring
	prov.mu.Unlock()
	if during != 0 {
		t.Fatalf("%d journal reads overlapped the send", during)
	}
}

// TestSMSPagesMatchTheLinearCursorScan: binary-searched pages equal the scan
// they replace, for cursors on, between and beyond the stored messages.
func TestSMSPagesMatchTheLinearCursorScan(t *testing.T) {
	dir := t.TempDir()
	t0 := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	rng := rand.New(rand.NewPCG(1, 2))
	for i := 0; i < 150; i++ {
		at := t0.Add(-time.Duration(rng.IntN(40)) * time.Minute) // shared timestamps
		st.SMS = append(st.SMS, &store.SMSRecord{
			ID: contract.NewMessageID(), Direction: contract.DirectionInbound, Status: contract.SMSStatusReceived,
			Peer: "+31612345678", Body: fmt.Sprint(i), Fingerprint: fmt.Sprint(i), CreatedAt: at, UpdatedAt: at,
		})
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	clock := &fakeClock{t: t0}
	env := newLineEnv(t, dir, nil, clock)
	all := store.SortSMS(st.SMS)

	linear := func(q contract.SMSQuery) ([]string, string) {
		var out []string
		var next string
		var last *store.SMSRecord
		for _, rec := range all {
			if q.Before != nil && !q.Before.After(rec.CreatedAt, rec.ID) {
				continue
			}
			if len(out) == q.Limit {
				next = contract.SMSCursor{CreatedAt: last.CreatedAt, MessageID: last.ID}.String()
				break
			}
			out = append(out, string(rec.ID))
			last = rec
		}
		return out, next
	}
	for i := 0; i < 400; i++ {
		q := contract.SMSQuery{Limit: 1 + rng.IntN(60)}
		switch rng.IntN(4) {
		case 1:
			r := all[rng.IntN(len(all))]
			q.Before = &contract.SMSCursor{CreatedAt: r.CreatedAt, MessageID: r.ID}
		case 2:
			q.Before = &contract.SMSCursor{CreatedAt: t0.Add(-time.Duration(rng.IntN(50)) * time.Minute), MessageID: contract.NewMessageID()}
		case 3:
			q.Before = &contract.SMSCursor{CreatedAt: t0.Add(time.Hour), MessageID: contract.NewMessageID()}
		}
		wantIDs, wantNext := linear(q)
		resp := env.eng.ListSMSMessages(q)
		var gotIDs []string
		for _, m := range resp.Messages {
			gotIDs = append(gotIDs, string(m.MessageID))
		}
		if strings.Join(gotIDs, ",") != strings.Join(wantIDs, ",") || resp.NextBefore != wantNext {
			t.Fatalf("query %d: page differs from the scan (%d vs %d messages, next %q vs %q)", i, len(gotIDs), len(wantIDs), resp.NextBefore, wantNext)
		}
	}
}
