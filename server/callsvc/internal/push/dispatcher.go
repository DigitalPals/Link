package push

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

type deliveryKey struct {
	Entity   string // PushMessage.EntityID: call id, message id or line transition
	DeviceID contract.DeviceID
	Kind     contract.PushKind
}

// DeliveryEvent reports the completion of one queued push for owner timing diagnostics.
// Carries fixed metadata and counts only (never tokens or caller data).
type DeliveryEvent struct {
	CallID    contract.CallID
	DeviceID  contract.DeviceID
	Ring      int
	EntityID  string
	Kind      contract.PushKind
	Provider  contract.PushProvider
	Delivered bool
	Attempts  int
}

// Dispatcher sends pushes through registered contract.PushSenders with
// at-most-once deduplication per (entity, device_id, kind), retry backoff,
// expiry checks, and invalid-token callbacks.
type Dispatcher struct {
	mu             sync.Mutex
	senders        map[contract.PushProvider]contract.PushSender
	started        map[deliveryKey]time.Time
	lastPruned     time.Time
	backoff        []time.Duration
	now            func() time.Time
	log            *slog.Logger
	onTokenInvalid func(deviceID contract.DeviceID, token string)
	onDelivery     func(DeliveryEvent)

	// inflight counts running deliveries; idle is broadcast when it drops
	// to zero. Not a WaitGroup: Enqueue may start a delivery while Wait
	// runs (shutdown, tests), and a WaitGroup forbids Add from zero
	// concurrently with Wait.
	flightMu sync.Mutex
	idle     *sync.Cond
	inflight int
}

// DispatcherOption configures a Dispatcher.
type DispatcherOption func(*Dispatcher)

// WithBackoff overrides contract.PushRetryBackoff (useful in unit tests).
func WithBackoff(d []time.Duration) DispatcherOption {
	return func(p *Dispatcher) { p.backoff = d }
}

// WithClock overrides the clock (useful in unit tests).
func WithClock(fn func() time.Time) DispatcherOption {
	return func(p *Dispatcher) { p.now = fn }
}

// WithLogger sets the structured logger.
func WithLogger(l *slog.Logger) DispatcherOption {
	return func(p *Dispatcher) { p.log = l }
}

// WithTokenInvalidHandler registers the callback invoked when a provider
// reports a device's push token as permanently unregistered/invalid.
func WithTokenInvalidHandler(fn func(deviceID contract.DeviceID, token string)) DispatcherOption {
	return func(p *Dispatcher) { p.onTokenInvalid = fn }
}

// WithDeliveryObserver registers an observational callback invoked when a
// queued push finishes (delivered or terminal failure). Never affects retries.
func WithDeliveryObserver(fn func(DeliveryEvent)) DispatcherOption {
	return func(p *Dispatcher) { p.onDelivery = fn }
}

// NewDispatcher creates a Dispatcher for the supplied senders.
func NewDispatcher(senders []contract.PushSender, opts ...DispatcherOption) *Dispatcher {
	d := &Dispatcher{
		senders: make(map[contract.PushProvider]contract.PushSender, len(senders)),
		started: make(map[deliveryKey]time.Time),
		backoff: contract.PushRetryBackoff,
		now:     time.Now,
		log:     slog.Default(),
	}
	d.idle = sync.NewCond(&d.flightMu)
	for _, s := range senders {
		if s != nil {
			d.senders[s.Provider()] = s
		}
	}
	for _, opt := range opts {
		opt(d)
	}
	return d
}

// Configured reports whether the sender was initialized. The sender map
// is immutable after NewDispatcher. No push is sent by a health check.
func (d *Dispatcher) Configured(provider contract.PushProvider) bool {
	return d.senders[provider] != nil
}

// Enqueue schedules delivery of msg to target asynchronously unless
// (entity, device_id, kind) was already enqueued or the target does not
// support msg.Kind. shouldContinue (optional) is checked before each attempt
// so retries stop immediately if a device stops ringing.
func (d *Dispatcher) Enqueue(ctx context.Context, target contract.PushTarget, msg contract.PushMessage, shouldContinue func() bool) bool {
	return d.enqueue(ctx, target, msg, shouldContinue, nil)
}

// EnqueueThen is Enqueue that calls finished once the delivery it started
// is over: delivered, failed for good, expired or stopped by ctx. It
// returns false, and never calls finished, when it started none.
func (d *Dispatcher) EnqueueThen(ctx context.Context, target contract.PushTarget, msg contract.PushMessage, finished func()) bool {
	return d.enqueue(ctx, target, msg, nil, finished)
}

func (d *Dispatcher) enqueue(ctx context.Context, target contract.PushTarget, msg contract.PushMessage, shouldContinue func() bool, finished func()) bool {
	if !target.Supports(msg.Kind) {
		return false
	}
	if err := msg.Validate(); err != nil {
		d.log.Error("push message failed validation", "call_id", msg.CallID, "message_id", msg.MessageID, "device_id", target.DeviceID, "kind", msg.Kind, "error", err)
		return false
	}

	key := deliveryKey{Entity: msg.EntityID(), DeviceID: target.DeviceID, Kind: msg.Kind}
	d.mu.Lock()
	sender := d.senders[target.Provider]
	if _, dup := d.started[key]; dup {
		d.mu.Unlock()
		return false
	}
	d.started[key] = d.now()
	d.pruneOldLocked()
	d.mu.Unlock()

	if sender == nil {
		d.log.Warn("push sender not configured; skipping delivery",
			"provider", target.Provider, "call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind)
		return false
	}

	d.flightMu.Lock()
	d.inflight++
	d.flightMu.Unlock()
	go func() {
		defer d.done()
		if finished != nil {
			defer finished()
		}
		d.deliver(ctx, sender, target, msg, shouldContinue)
	}()
	return true
}

func (d *Dispatcher) done() {
	d.flightMu.Lock()
	d.inflight--
	if d.inflight == 0 {
		d.idle.Broadcast()
	}
	d.flightMu.Unlock()
}

// Wait blocks until no push goroutine is in flight (for shutdown/tests).
// It is safe to call while other goroutines enqueue: it returns at a
// moment when none is running.
func (d *Dispatcher) Wait() {
	d.flightMu.Lock()
	for d.inflight > 0 {
		d.idle.Wait()
	}
	d.flightMu.Unlock()
}

func (d *Dispatcher) reportDelivery(target contract.PushTarget, msg contract.PushMessage, delivered bool, attempts int) {
	if d.onDelivery != nil {
		d.onDelivery(DeliveryEvent{
			CallID:    msg.CallID,
			DeviceID:  target.DeviceID,
			Ring:      msg.Ring,
			EntityID:  msg.EntityID(),
			Kind:      msg.Kind,
			Provider:  target.Provider,
			Delivered: delivered,
			Attempts:  attempts,
		})
	}
}

func (d *Dispatcher) deliver(ctx context.Context, sender contract.PushSender, target contract.PushTarget, msg contract.PushMessage, shouldContinue func() bool) {
	deliveryID := msg.DeliveryID(target.DeviceID)
	deadline := time.Unix(msg.ExpiresAt, 0)

	for attempt := 0; ; attempt++ {
		if ctx.Err() != nil {
			return
		}
		now := d.now()
		if !now.Before(deadline) {
			d.log.Info("push expired before delivery",
				"delivery_id", deliveryID, "call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind)
			d.reportDelivery(target, msg, false, attempt)
			return
		}
		if shouldContinue != nil && !shouldContinue() {
			return
		}

		sendCtx, cancel := context.WithDeadline(withStillWanted(ctx, shouldContinue), earlier(now.Add(8*time.Second), deadline))
		err := sender.Send(sendCtx, target, msg)
		cancel()

		if errors.Is(err, errNoLongerWanted) {
			d.log.Info("push no longer wanted; not retrying",
				"delivery_id", deliveryID, "call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind)
			return
		}
		if err == nil {
			d.log.Info("push delivered",
				"delivery_id", deliveryID, "provider", target.Provider, "alert", target.Alert,
				"call_id", msg.CallID, "message_id", msg.MessageID, "device_id", target.DeviceID, "kind", msg.Kind, "attempt", attempt+1)
			d.reportDelivery(target, msg, true, attempt+1)
			return
		}

		failure := contract.ClassifyPushError(err)
		var pe *contract.PushError
		errors.As(err, &pe)
		status := ""
		var retryAfter time.Duration
		if pe != nil {
			status = pe.Status
			retryAfter = pe.RetryAfter
		}

		switch failure {
		case contract.PushTokenInvalid:
			d.log.Warn("push token invalid; clearing device push registration",
				"delivery_id", deliveryID, "provider", target.Provider, "alert", target.Alert,
				"call_id", msg.CallID, "device_id", target.DeviceID, "status", status)
			if d.onTokenInvalid != nil {
				d.onTokenInvalid(target.DeviceID, target.Token)
			}
			d.reportDelivery(target, msg, false, attempt+1)
			return
		case contract.PushRejected:
			d.log.Error("push permanently rejected",
				"delivery_id", deliveryID, "provider", target.Provider,
				"call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind, "status", status)
			d.reportDelivery(target, msg, false, attempt+1)
			return
		default: // PushTransient
			if attempt >= len(d.backoff) {
				d.log.Warn("push retries exhausted",
					"delivery_id", deliveryID, "provider", target.Provider,
					"call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind, "status", status)
				d.reportDelivery(target, msg, false, attempt+1)
				return
			}
			delay := d.backoff[attempt]
			if retryAfter > delay {
				delay = retryAfter
			}
			if !d.now().Add(delay).Before(deadline) {
				d.log.Info("push retry would exceed deadline; stopping",
					"delivery_id", deliveryID, "call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind)
				d.reportDelivery(target, msg, false, attempt+1)
				return
			}
			d.log.Warn("push transient failure; retrying",
				"delivery_id", deliveryID, "provider", target.Provider,
				"call_id", msg.CallID, "device_id", target.DeviceID, "kind", msg.Kind,
				"status", status, "attempt", attempt+1, "retry_in", delay)
			timer := time.NewTimer(delay)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
		}
	}
}

func (d *Dispatcher) pruneOldLocked() {
	if len(d.started) < 256 {
		return
	}
	now := d.now()
	if !d.lastPruned.IsZero() && now.Sub(d.lastPruned) < 10*time.Minute && len(d.started) < 2048 {
		return
	}
	d.lastPruned = now
	cutoff := now.Add(-2 * time.Hour)
	for k, t := range d.started {
		if t.Before(cutoff) {
			delete(d.started, k)
		}
	}
}

func earlier(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

// A sender's own quick retry (a fresh auth token after 401 or an expired
// APNs provider token) asks the dispatcher's check again first: a ring's
// call.incoming is not sent once a later ring of the call started
// (contract/ring.go), even when the first try failed only on the token.
type stillWantedKey struct{}

// errNoLongerWanted is a sender's answer when the dispatcher's check says
// the push is no longer wanted before its quick retry. Nothing was sent.
var errNoLongerWanted = errors.New("push no longer wanted")

func withStillWanted(ctx context.Context, f func() bool) context.Context {
	if f == nil {
		return ctx
	}
	return context.WithValue(ctx, stillWantedKey{}, f)
}

func stillWanted(ctx context.Context) bool {
	f, _ := ctx.Value(stillWantedKey{}).(func() bool)
	return f == nil || f()
}
