package engine

import (
	"log/slog"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Persistence has three tiers:
//
//  1. persistLocked is a synchronous barrier: the named domains are encoded
//     under e.mu and written before it returns, so the caller can refuse the
//     request and roll back when the write fails. Used where the answer
//     promises durability: enrollment, credentials, push registration,
//     device updates and revocation, favourites, deletions, SMS attempts
//     (including their rate limit reservations) and send results.
//  2. saveAsyncLocked encodes the domains under e.mu (immutable bytes and a
//     sequence number, never the *State) and hands them to the background
//     writer, which keeps only the newest bytes of each domain. Call state
//     transitions, line alerts and SMS polls use it: their answer
//     does not wait for the disk.
//  3. Memory-only until the next save: the last seen time of a device and
//     the authentication failure buckets. hotDirty marks them; the
//     periodic flush (memoryFlushInterval), Flush and Close write them.
//
// Sequence numbers come from one counter under e.mu and a file is never
// replaced by bytes older than what it holds, so an async write can never
// overwrite a newer barrier write.

// memoryFlushInterval is how often the memory-only tier is written.
const memoryFlushInterval = 30 * time.Second

type pendingWrite struct {
	seq  uint64
	data []byte
	what string
}

// persister is the background writer: per domain, the newest pending bytes.
type persister struct {
	fs  *store.FileStore
	log *slog.Logger

	writeMu [store.NumDomains]sync.Mutex // held across the sequence check and the write

	mu      sync.Mutex
	cond    *sync.Cond
	pending [store.NumDomains]*pendingWrite
	written [store.NumDomains]uint64 // sequence number on disk per domain
	busy    int                      // async writes in progress
	closed  bool
	done    chan struct{}
}

func newPersister(fs *store.FileStore, log *slog.Logger) *persister {
	p := &persister{fs: fs, log: log, done: make(chan struct{})}
	p.cond = sync.NewCond(&p.mu)
	go p.run()
	return p
}

// submit queues w as the newest bytes of d (latest wins). After close it
// writes synchronously.
func (p *persister) submit(d store.Domain, w *pendingWrite) {
	i := d.Index()
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = p.write(d, w)
		return
	}
	if old := p.pending[i]; old == nil || old.seq < w.seq {
		p.pending[i] = w
	}
	p.cond.Broadcast()
	p.mu.Unlock()
}

// writeNow writes w synchronously (a barrier). A pending older write of d is
// dropped only after w succeeds, so a failed barrier never discards an older
// queued update; an older write in progress finishes first.
func (p *persister) writeNow(d store.Domain, w *pendingWrite) error {
	if err := p.write(d, w); err != nil {
		return err
	}
	i := d.Index()
	p.mu.Lock()
	if old := p.pending[i]; old != nil && old.seq <= w.seq {
		p.pending[i] = nil
	}
	p.mu.Unlock()
	return nil
}

func (p *persister) write(d store.Domain, w *pendingWrite) error {
	i := d.Index()
	p.writeMu[i].Lock()
	defer p.writeMu[i].Unlock()
	p.mu.Lock()
	stale := w.seq <= p.written[i]
	p.mu.Unlock()
	if stale {
		return nil
	}
	if err := p.fs.WriteEncoded(d, w.data); err != nil {
		p.log.Warn("failed to save state", "after", w.what, "file", d.String(), "error", err)
		return err
	}
	p.mu.Lock()
	if w.seq > p.written[i] {
		p.written[i] = w.seq
	}
	p.mu.Unlock()
	return nil
}

func (p *persister) takeLocked() (store.Domain, *pendingWrite) {
	for _, d := range store.AllDomains.Domains() {
		i := d.Index()
		if w := p.pending[i]; w != nil {
			p.pending[i] = nil
			return d, w
		}
	}
	return 0, nil
}

func (p *persister) run() {
	defer close(p.done)
	for {
		p.mu.Lock()
		d, w := p.takeLocked()
		for w == nil && !p.closed {
			p.cond.Wait()
			d, w = p.takeLocked()
		}
		if w == nil {
			p.mu.Unlock()
			return
		}
		p.busy++
		p.mu.Unlock()

		_ = p.write(d, w)

		p.mu.Lock()
		p.busy--
		p.cond.Broadcast()
		p.mu.Unlock()
	}
}

// flush waits until nothing is pending or being written.
func (p *persister) flush() {
	p.mu.Lock()
	for p.busy > 0 || p.anyPendingLocked() {
		if p.closed && p.busy == 0 {
			break
		}
		p.cond.Wait()
	}
	p.mu.Unlock()
}

func (p *persister) anyPendingLocked() bool {
	for _, w := range p.pending {
		if w != nil {
			return true
		}
	}
	return false
}

// close drains the queue and stops the writer; it is safe to call twice.
func (p *persister) close() {
	p.mu.Lock()
	p.closed = true
	p.cond.Broadcast()
	p.mu.Unlock()
	<-p.done
}

// ---------------------------------------------------------------------------
// Engine side (under e.mu)

// markDirtyLocked records that domains changed and must be in the next save.
func (e *Engine) markDirtyLocked(d store.Domain) { e.dirty |= d }

// encodeLocked encodes only the domains in d and returns
// them with fresh sequence numbers; it also recomputes the prune deadline of
// each encoded domain.
func (e *Engine) encodeLocked(what string, d store.Domain) ([]domainWrite, error) {
	var out []domainWrite
	var firstErr error
	for _, one := range d.Domains() {
		if one == store.DomainState {
			e.prepareHotLocked()
		}
		e.dirty &^= one
		e.recomputePruneAtLocked(one)
		if e.store == nil {
			continue
		}
		data, err := e.store.Encode(e.state, one)
		if err != nil {
			e.log.Warn("failed to encode state", "after", what, "file", one.String(), "error", err)
			e.dirty |= one
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		e.persistSeq++
		out = append(out, domainWrite{d: one, w: &pendingWrite{seq: e.persistSeq, data: data, what: what}})
	}
	return out, firstErr
}

type domainWrite struct {
	d store.Domain
	w *pendingWrite
}

// prepareHotLocked copies the memory-only tier into the state before
// state.json is encoded.
func (e *Engine) prepareHotLocked() {
	now := e.now()
	e.limiter.DropStale(authBucketPrefix, maxWindowOf(contract.AuthFailuresPerSource), now)
	e.state.RateLimits = e.limiter.Snapshot(now, 24*time.Hour)
	for _, d := range e.state.Devices {
		d.SyncSeen()
	}
	e.hotDirty.Store(false)
}

// persistLocked is the synchronous barrier: it writes the domains in d
// before returning. A failure is logged (what names the step) and returned
// so the caller can roll back; the domain is written again with the next
// save, and health shows state_writable=false meanwhile. Other domains
// marked dirty go to the background writer.
func (e *Engine) persistLocked(what string, d store.Domain) error {
	extra := e.dirty
	if e.store != nil {
		extra |= e.store.FailedDomains()
	}
	extra &^= d
	writes, err := e.encodeLocked(what, d)
	for _, dw := range writes {
		if werr := e.persist.writeNow(dw.d, dw.w); werr != nil {
			e.dirty |= dw.d
			if err == nil {
				err = werr
			}
		}
	}
	if extra != 0 {
		// Only queue unrelated domains. Recollecting dirty domains here
		// could publish a failed transaction before its caller rolls back.
		e.queueDomainsLocked(what, extra)
	}
	if err != nil {
		// The caller may roll back to records the deadline did not count.
		e.nextPruneAt = time.Time{}
	}
	return err
}

// saveAsyncLocked hands the domains in d (and any marked dirty or whose last
// write failed) to the background writer.
func (e *Engine) saveAsyncLocked(what string, d store.Domain) {
	d |= e.dirty
	if e.store != nil {
		d |= e.store.FailedDomains()
	}
	e.queueDomainsLocked(what, d)
}

func (e *Engine) queueDomainsLocked(what string, d store.Domain) {
	writes, _ := e.encodeLocked(what, d)
	for _, dw := range writes {
		e.persist.submit(dw.d, dw.w)
	}
}

// Flush writes the memory-only tier and waits until the background writer
// has written everything queued (benchmarks, tests and shutdown).
func (e *Engine) Flush() {
	e.mu.Lock()
	var d store.Domain
	if e.hotDirty.Load() {
		d |= store.DomainState
	}
	if d|e.dirty != 0 || (e.store != nil && e.store.FailedDomains() != 0) {
		e.saveAsyncLocked("Flush", d)
	}
	e.mu.Unlock()
	if e.persist != nil {
		e.persist.flush()
	}
}

// runMemoryFlush writes the memory-only tier (and retries failed writes)
// every memoryFlushInterval until Close.
func (e *Engine) runMemoryFlush() {
	defer e.wg.Done()
	t := time.NewTicker(memoryFlushInterval)
	defer t.Stop()
	for {
		select {
		case <-e.baseCtx.Done():
			return
		case <-t.C:
			e.mu.Lock()
			e.pruneLocked(e.now())
			var d store.Domain
			if e.hotDirty.Load() {
				d |= store.DomainState
			}
			if d|e.dirty != 0 || e.store.FailedDomains() != 0 {
				e.saveAsyncLocked("periodic flush", d)
			}
			e.mu.Unlock()
		}
	}
}

// ---------------------------------------------------------------------------
// Prune deadlines

// noPruneDeadline marks a domain with nothing that expires.
var noPruneDeadline = time.Date(9999, 1, 1, 0, 0, 0, 0, time.UTC)

// pruneDueLocked reports whether something may have expired by now (a read
// lock is enough).
func (e *Engine) pruneDueLocked(now time.Time) bool { return !now.Before(e.nextPruneAt) }

// pruneLocked drops what expired, but only once the earliest expiry is due:
// a skipped prune can never leave an expired record visible.
func (e *Engine) pruneLocked(now time.Time) {
	if e.pruneDueLocked(now) {
		e.pruneAllLocked(now)
	}
}

// recomputePruneAtLocked recomputes the earliest instant at which something
// in domain d expires, as pruneAllLocked tests it.
func (e *Engine) recomputePruneAtLocked(d store.Domain) {
	at := noPruneDeadline
	earlier := func(t time.Time) {
		if t.Before(at) {
			at = t
		}
	}
	st := e.state
	switch d {
	case store.DomainState:
		for _, ec := range st.EnrollmentCodes {
			earlier(ec.ExpiresAt)
		}
		for _, ent := range st.Idempotency {
			earlier(ent.ExpiresAt)
		}
		for _, c := range st.Calls {
			if c.State == contract.StateEnded && c.EndedAt != nil {
				earlier(c.EndedAt.Add(contract.EndedCallRetention + time.Nanosecond))
			}
		}
	case store.DomainHistory:
		for _, r := range st.History {
			earlier(contentExpiresAt(r, st.Settings.AI.RetentionDays))
			earlier(r.EndedAt.Add(contract.HistoryRetention + time.Nanosecond))
		}
		if len(st.History) > contract.MaxHistoryEntries {
			at = time.Time{}
		}
	case store.DomainSMS:
		for _, ent := range st.SMSIdempotency {
			earlier(ent.ExpiresAt)
		}
		for _, r := range st.SMS {
			if r.Status != contract.SMSStatusUncertain {
				earlier(r.UpdatedAt.Add(contract.SMSRetention + time.Nanosecond))
			}
		}
		for _, t := range st.SMSTombstones {
			if t != nil {
				earlier(t.CreatedAt.Add(store.SMSTombstoneRetention + time.Nanosecond))
			}
		}
		if len(st.SMS) > contract.MaxSMSMessages || len(st.SMSTombstones) > store.MaxSMSTombstones {
			at = time.Time{}
		}
	default:
		return
	}
	e.pruneAt[d.Index()] = at
	next := e.pruneAt[0]
	for _, t := range e.pruneAt[1:] {
		if t.Before(next) {
			next = t
		}
	}
	e.nextPruneAt = next
}

// pruneAllLocked drops expired enrollment codes, idempotency keys, ended
// calls, history entries and SMS records, and recomputes every deadline.
func (e *Engine) pruneAllLocked(now time.Time) {
	st := e.state
	hot := [3]int{len(st.EnrollmentCodes), len(st.Idempotency), len(st.Calls)}
	hist := [2]int{len(st.History), len(st.DeletedHistory)}
	smsN := [3]int{len(st.SMS), len(st.SMSTombstones), len(st.SMSIdempotency)}

	keptCodes := e.state.EnrollmentCodes[:0]
	for _, ec := range e.state.EnrollmentCodes {
		if now.Before(ec.ExpiresAt) {
			keptCodes = append(keptCodes, ec)
		}
	}
	e.state.EnrollmentCodes = keptCodes

	for k, ent := range e.state.Idempotency {
		if !now.Before(ent.ExpiresAt) {
			delete(e.state.Idempotency, k)
		}
	}

	callCutoff := now.Add(-contract.EndedCallRetention)
	for id, c := range e.state.Calls {
		if c.State == contract.StateEnded && c.EndedAt != nil && c.EndedAt.Before(callCutoff) {
			delete(e.state.Calls, id)
		}
	}

	// The call history has its own retention (HistoryRetention,
	// MaxHistoryEntries), independent of the call records above. A
	// deleted entry is remembered only while its call record exists.
	e.state.PruneHistory(now)
	e.state.PruneDeletedHistory()
	e.expireContentLocked(now)
	e.orphanTranscriptsLocked()

	for k, ent := range e.state.SMSIdempotency {
		if !now.Before(ent.ExpiresAt) {
			delete(e.state.SMSIdempotency, k)
		}
	}
	e.state.SetSMS(store.PruneSMS(e.state.SMS, now))
	e.state.PruneSMSTombstones(now)

	// What retention dropped reaches disk with the domain's next write (at
	// the latest the periodic flush), not only when something else changes.
	if hot != [3]int{len(st.EnrollmentCodes), len(st.Idempotency), len(st.Calls)} {
		e.markDirtyLocked(store.DomainState)
	}
	if hist != [2]int{len(st.History), len(st.DeletedHistory)} {
		e.markDirtyLocked(store.DomainHistory)
	}
	if smsN != [3]int{len(st.SMS), len(st.SMSTombstones), len(st.SMSIdempotency)} {
		e.markDirtyLocked(store.DomainSMS)
	}

	for _, d := range []store.Domain{store.DomainState, store.DomainHistory, store.DomainSMS} {
		e.recomputePruneAtLocked(d)
	}
}

func maxWindowOf(limits []contract.RateLimit) time.Duration {
	var m time.Duration
	for _, l := range limits {
		if l.Window > m {
			m = l.Window
		}
	}
	return m
}
