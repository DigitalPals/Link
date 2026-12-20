package gateway

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/sms"
)

var _ sms.AttemptProvider = (*Texts)(nil)

type receipt struct {
	Hash    [32]byte
	Payload []byte `json:",omitempty"` // Cleared as soon as the shared inbox commits.
}

type attempt struct {
	Released bool
	Previous string `json:",omitempty"`
	Disputed bool   `json:",omitempty"`
	Result   []byte `json:",omitempty"`
}

type smsBook struct {
	Incoming map[string]receipt
	Outgoing map[string]attempt
}

// Only the live SendAttempt holds a command. Neither a process restart
// nor another call with the same ID can reconstruct an offer from disk.
type offer struct {
	ctx      context.Context
	id       c.Token
	to, body c.SMSData
	done     chan struct{}
}

// journal is one pairing's text exchange. Its file name derives from the
// pairing, so a removed pairing's journal stays on disk and never mixes
// with the next one.
type journal struct {
	credential, binding [32]byte
	book                smsBook
	pendingIncoming     map[string]struct{}
	attemptStates       map[string]sms.AttemptState
	path                string
	waiting             *offer
	broken              bool
}

// Texts is the engine's SMS provider for the Gateway, selected at startup.
// It follows the current pairing: a new pairing gets its own journal
// without a restart, and without a usable pairing it is unhealthy.
// Lock order: Texts.mu, then Slot.mu.
type Texts struct {
	slot     *Slot
	mu       sync.Mutex
	j        *journal // The current pairing's journal, or nil.
	incoming chan struct{}
}

func (*Texts) Format(f fmt.State, _ rune) { fmt.Fprint(f, "[gateway SMS]") }

// IncomingReady signals after a new inbound receipt is durably saved in the
// current pairing's journal. Multiple receipts coalesce into one signal.
func (p *Texts) IncomingReady() <-chan struct{} {
	return p.incoming
}

func (p *Texts) signalIncoming() {
	if p.incoming == nil {
		return
	}
	select {
	case p.incoming <- struct{}{}:
	default:
	}
}

// The shared inbox survives re-pairing. Namespace inbound keys there too,
// including the tombstones left after users delete their messages.
func (j *journal) receiptID(id c.Token) string {
	hash := sha256.New()
	hash.Write(j.credential[:])
	hash.Write(j.binding[:])
	hash.Write([]byte("incoming"))
	hash.Write([]byte(id))
	return base64.RawURLEncoding.EncodeToString(hash.Sum(nil))
}

func journalPath(dir *os.File, credential, binding [32]byte) string {
	scope := sha256.Sum256(append(credential[:], binding[:]...))
	return filepath.Join(dir.Name(), "sms-"+hex.EncodeToString(scope[:])+".json")
}

// SelectSMS makes the Gateway Link's SMS provider. Call it once at startup.
func (s *Slot) SelectSMS() *Texts {
	s.mu.Lock()
	p := s.texts
	if p == nil {
		p = &Texts{slot: s, incoming: make(chan struct{}, 1)}
		s.texts = p
	}
	s.mu.Unlock()
	s.refreshTexts()
	return p
}

// refreshTexts opens the current pairing's journal, or drops it. Call it
// without Slot.mu after a pairing changes.
func (s *Slot) refreshTexts() {
	s.mu.Lock()
	p := s.texts
	s.mu.Unlock()
	if p != nil {
		p.mu.Lock()
		p.current()
		p.mu.Unlock()
	}
}

// current returns the journal of the current ordinary pairing, opening it
// on first use. Call with Texts.mu held.
func (p *Texts) current() *journal {
	s := p.slot
	s.mu.Lock()
	usable := s.usable()
	credential, binding := s.pair.Credential, s.pair.Binding
	s.mu.Unlock()
	if !usable {
		p.j = nil
		return nil
	}
	if p.j != nil && p.j.credential == credential && p.j.binding == binding {
		return p.j
	}
	j := &journal{credential: credential, binding: binding, path: journalPath(s.smsDir, credential, binding)}
	j.broken = !j.load(s.smsDir)
	s.mu.Lock()
	if s.pair.Credential == credential && s.pair.Binding == binding {
		s.smsBroken = j.broken
	}
	s.mu.Unlock()
	p.j = j
	return j
}

func (j *journal) load(dir *os.File) bool {
	j.pendingIncoming = make(map[string]struct{})
	j.attemptStates = make(map[string]sms.AttemptState)
	if _, err := os.Lstat(j.path); os.IsNotExist(err) {
		j.book = smsBook{make(map[string]receipt), make(map[string]attempt)}
		return persist(dir, j.path, j.book) == nil
	}
	if !private(j.path, false) {
		return false
	}
	raw, err := os.ReadFile(j.path)
	if err != nil || json.Unmarshal(raw, &j.book) != nil || j.book.Incoming == nil || j.book.Outgoing == nil {
		return false
	}
	canonical, err := json.Marshal(j.book)
	if err != nil || !bytes.Equal(raw, canonical) {
		return false
	}
	for id, a := range j.book.Outgoing {
		if !c.Token(id).Valid() {
			return false
		}
		if a.Previous != "" && (!j.book.Outgoing[a.Previous].Released || a.Previous == id) {
			return false
		}
		if len(a.Result) > 0 || a.Disputed {
			result, err := c.Decode[c.SMSResult](a.Result)
			if err != nil || !a.Released || string(result.ID) != id || digest(result.Binding) != j.binding ||
				a.Disputed && (result.Send != sms.AttemptFailed || result.Parts == 0) {
				return false
			}
			if !a.Disputed && result.Send != sms.AttemptUncertain {
				j.attemptStates[id] = result.Send
			}
		}
	}
	for id, r := range j.book.Incoming {
		if !c.Token(id).Valid() || r.Hash == [32]byte{} {
			return false
		}
		if len(r.Payload) > 0 {
			m, err := c.Decode[c.SMSIncoming](r.Payload)
			if err != nil || j.receiptID(m.ID) != id || digest(m.Binding) != j.binding || sha256.Sum256(r.Payload) != r.Hash {
				return false
			}
			j.pendingIncoming[id] = struct{}{}
		}
	}
	return true
}

// Hold only the journal lock during storage I/O. A failed fsync leaves
// uncertain durability. Stop SMS without invalidating voice evidence.
func (p *Texts) save(j *journal) bool {
	if j.broken || persist(p.slot.smsDir, j.path, j.book) != nil {
		j.broken = true
		p.slot.mu.Lock()
		if p.slot.pair.Credential == j.credential && p.slot.pair.Binding == j.binding {
			p.slot.smsBroken = true
		}
		p.slot.mu.Unlock()
		return false
	}
	return true
}

// No SIP contact probe, use or renewal of the outstanding challenge.
func (p *Texts) eligible(j *journal) bool {
	s := p.slot
	s.mu.Lock()
	defer s.mu.Unlock()
	return j != nil && !j.broken && s.usable() && !s.smsBroken && s.pair.Enabled.SMS &&
		s.pair.Credential == j.credential && s.pair.Binding == j.binding &&
		s.live.challenge.Eligible(true, s.live.report, s.elapsed()-s.live.issued).SMS
}

// sending reports whether the current journal has a text out to the
// Pixel: a real one or a test text. Takes Texts.mu; nil sends nothing.
func (p *Texts) sending() bool {
	if p == nil {
		return false
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.j != nil && p.j.waiting != nil
}

func (*Texts) Name() string       { return "pixel" }
func (*Texts) Limits() sms.Limits { return sms.Limits(client.DefaultSMSLimits) }

// SMSEnabled reports whether SMS is currently enabled on a usable pairing
// (or pairing storage failed and must surface as unavailable).
func (p *Texts) SMSEnabled() bool {
	s := p.slot
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.failed || (s.usable() && s.pair.Enabled.SMS)
}

func (p *Texts) Health(ctx context.Context) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	_, err := p.healthy(ctx)
	return err
}

// healthy returns the current journal while SMS is eligible. Call with
// Texts.mu held.
func (p *Texts) healthy(ctx context.Context) (*journal, error) {
	j := p.current()
	if !p.SMSEnabled() {
		return nil, &sms.ProviderError{Kind: sms.ErrKindDisabled}
	}
	if ctx.Err() != nil || !p.eligible(j) {
		return nil, &sms.ProviderError{Kind: sms.ErrKindTransient}
	}
	return j, nil
}

func uncertain(id string) error {
	return &sms.ProviderError{Kind: sms.ErrKindTimeout, Ambiguous: true, ProviderID: id}
}

func (p *Texts) SendAttempt(ctx context.Context, id, to, body string) (sms.SendResult, error) {
	return p.send(ctx, "", id, to, body)
}

// The link to the preceding refusal survives a restart. No pending
// command or message content is restored for dispatch.
func (p *Texts) RetryAttempt(ctx context.Context, previous, id, to, body string) (sms.SendResult, error) {
	if !c.Token(previous).Valid() {
		return sms.SendResult{}, uncertain(id)
	}
	return p.send(ctx, previous, id, to, body)
}

func (p *Texts) send(ctx context.Context, previous, id, to, body string) (sms.SendResult, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	p.mu.Lock()
	j := p.current()
	// Never let an invalid replay turn an existing ID into a definite refusal.
	if j == nil || j.broken || !c.Token(id).Valid() {
		p.mu.Unlock()
		return sms.SendResult{}, uncertain(id)
	}
	if _, exists := j.book.Outgoing[id]; exists {
		p.mu.Unlock()
		return sms.SendResult{}, uncertain(id)
	}
	if !c.DialTarget(to) || !strings.HasPrefix(to, "+") || !utf8.ValidString(body) || len(body) == 0 || len(body) > c.MaxSMSTextBytes {
		p.mu.Unlock()
		return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
	}
	if j.waiting != nil || !p.eligible(j) || ctx.Err() != nil || !j.allRefused(previous) {
		p.mu.Unlock()
		return sms.SendResult{}, uncertain(id)
	}
	w := &offer{ctx: ctx, id: c.Token(id), to: c.EncodeSMSData(to), body: c.EncodeSMSData(body), done: make(chan struct{}, 1)}
	j.book.Outgoing[id] = attempt{Previous: previous}
	if !p.save(j) {
		p.mu.Unlock()
		return sms.SendResult{}, uncertain(id)
	}
	j.waiting = w
	p.mu.Unlock()
	select {
	case <-ctx.Done():
	case <-w.done:
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	// The answer comes from this attempt's own journal, even if the
	// pairing changed while it waited.
	j.waiting = nil
	if ctx.Err() == nil && !j.broken {
		switch j.state(id) {
		case sms.AttemptSent:
			return sms.SendResult{ProviderID: id, SentAt: p.slot.now()}, nil
		case sms.AttemptFailed:
			if j.allRefused(previous) {
				return sms.SendResult{}, &sms.ProviderError{Kind: sms.ErrKindRejected, ProviderID: id}
			}
		}
	}
	return sms.SendResult{}, uncertain(id)
}

// Check under the journal lock at reservation and release. A dispute
// of any predecessor vetoes the retry, even while the Pixel is polling.
func (j *journal) allRefused(id string) bool {
	for remaining := len(j.book.Outgoing); id != ""; remaining-- {
		if remaining == 0 || j.state(id) != sms.AttemptFailed {
			return false
		}
		id = j.book.Outgoing[id].Previous
	}
	return true
}

func (j *journal) state(id string) sms.AttemptState {
	if s, ok := j.attemptStates[id]; ok {
		return s
	}
	return sms.AttemptUncertain
}

// LookupAttempt answers from the current pairing's journal. An attempt
// from an earlier pairing stays uncertain.
func (p *Texts) LookupAttempt(ctx context.Context, id string) (sms.AttemptState, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	j, err := p.healthy(ctx)
	if err != nil {
		return sms.AttemptUncertain, err
	}
	return j.state(id), nil
}

func (p *Texts) ListMessages(ctx context.Context) ([]sms.RawMessage, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	j, err := p.healthy(ctx)
	if err != nil {
		return nil, err
	}
	if len(j.pendingIncoming) == 0 {
		return nil, nil
	}
	rows := make([]sms.RawMessage, 0, len(j.pendingIncoming))
	for id := range j.pendingIncoming {
		r := j.book.Incoming[id]
		if len(r.Payload) == 0 {
			continue
		}
		m, err := c.Decode[c.SMSIncoming](r.Payload)
		if err != nil {
			return nil, errUnavailable
		}
		peer, _ := m.Sender.Text()
		body, _ := m.Body.Text()
		rows = append(rows, sms.RawMessage{ProviderID: id, Direction: sms.DirectionInbound, Peer: peer, Body: body, Timestamp: time.UnixMilli(m.Received).UTC()})
	}
	return rows, nil
}

// Imported drops private content only after the engine has durably saved
// those IDs. A permanent digest still rejects conflicts and redelivery.
func (p *Texts) Imported(ids []string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	j := p.current()
	if j == nil {
		return errUnavailable
	}
	for _, id := range ids {
		r, ok := j.book.Incoming[id]
		if !ok {
			return errUnavailable
		}
		r.Payload = nil
		j.book.Incoming[id] = r
		delete(j.pendingIncoming, id)
	}
	if !p.save(j) {
		return errUnavailable
	}
	return nil
}

func smsPath(path string) bool {
	return path == c.SMSNextPath || path == c.SMSIncomingPath || path == c.SMSResultPath
}

func (s *Slot) exchangeSMS(path string, bearer c.Token, raw []byte, valid bool) (int, []byte) {
	if !valid {
		return 400, nil
	}
	var binding c.Token
	var incoming c.SMSIncoming
	var result c.SMSResult
	var err error
	switch path {
	case c.SMSNextPath:
		var poll c.Poll
		poll, err = c.Decode[c.Poll](raw)
		binding = poll.Binding
	case c.SMSIncomingPath:
		incoming, err = c.Decode[c.SMSIncoming](raw)
		binding = incoming.Binding
	case c.SMSResultPath:
		result, err = c.Decode[c.SMSResult](raw)
		binding = result.Binding
	}
	if err != nil {
		return 400, nil
	}
	s.mu.Lock()
	authorized := s.phase() == c.Paired && equal(digest(bearer), s.pair.Credential) && equal(digest(binding), s.pair.Binding)
	p := s.texts
	s.mu.Unlock()
	if !authorized {
		return 401, nil
	}
	if p == nil {
		return 409, nil
	}
	notifyIncoming := false
	defer func() {
		if notifyIncoming {
			p.signalIncoming()
		}
		s.flush() // A test text that came back finished its command.
	}()
	p.mu.Lock()
	defer p.mu.Unlock()
	j := p.current()
	if j == nil || j.credential != digest(bearer) || j.binding != digest(binding) {
		// Removed or replaced between the two locks.
		return 409, nil
	}
	if j.broken {
		return 503, nil
	}
	if !p.eligible(j) {
		return 409, nil
	}
	switch path {
	case c.SMSNextPath:
		w := j.waiting
		if w == nil || w.ctx.Err() != nil {
			return 202, nil
		}
		id := string(w.id)
		a, ok := j.book.Outgoing[id]
		if !ok || a.Released || !j.allRefused(a.Previous) {
			return 202, nil
		}
		out, err := c.Encode(c.SMSCommand{Binding: binding, ID: w.id, To: w.to, Body: w.body})
		if err != nil {
			return 409, nil
		}
		a.Released = true
		j.book.Outgoing[id] = a
		if !p.save(j) {
			return 503, nil
		}
		if w.ctx.Err() != nil || !p.eligible(j) {
			return 409, nil
		}
		return 200, out
	case c.SMSIncomingPath:
		id := j.receiptID(incoming.ID)
		hash := sha256.Sum256(raw)
		if previous, ok := j.book.Incoming[id]; ok {
			if previous.Hash != hash {
				return 409, nil
			}
			return 202, nil
		}
		if body, ok := incoming.Body.Text(); ok && s.takeTestText(body) {
			// Link's own test text: only its digest is kept, so a resend
			// is acknowledged, and it never reaches the inbox, a push or
			// an event.
			j.book.Incoming[id] = receipt{Hash: hash}
			if !p.save(j) {
				return 503, nil
			}
			return 202, nil
		}
		j.book.Incoming[id] = receipt{hash, bytes.Clone(raw)}
		if !p.save(j) {
			return 503, nil
		}
		j.pendingIncoming[id] = struct{}{}
		notifyIncoming = true
	case c.SMSResultPath:
		id := string(result.ID)
		a, ok := j.book.Outgoing[id]
		if !ok || !a.Released {
			return 409, nil
		}
		var previous *c.SMSResult
		if len(a.Result) > 0 {
			if bytes.Equal(a.Result, raw) {
				return 202, nil
			}
			prior, err := c.Decode[c.SMSResult](a.Result)
			if err != nil {
				return 503, nil
			}
			// The original result is immutable. A subsequent, same-count
			// uncertainty after refusal records a permanent retry veto.
			// Reject the regression. An identical repeat acknowledges
			// the already durable veto, never replaces the original result.
			if prior.Send == sms.AttemptFailed && result.Send == sms.AttemptUncertain && prior.Parts == result.Parts {
				if a.Disputed {
					return 202, nil
				}
				a.Disputed = true
				j.book.Outgoing[id] = a
				delete(j.attemptStates, id)
				if !p.save(j) {
					return 503, nil
				}
				return 409, nil
			}
			previous = &prior
		}
		if !result.Advances(binding, result.ID, previous) {
			return 409, nil
		}
		a.Result = bytes.Clone(raw)
		j.book.Outgoing[id] = a
		if result.Send == sms.AttemptUncertain {
			delete(j.attemptStates, id)
		} else {
			j.attemptStates[id] = result.Send
		}
		if !p.save(j) {
			return 503, nil
		}
		if w := j.waiting; w != nil && w.id == result.ID && result.Send != sms.AttemptUncertain {
			select {
			case w.done <- struct{}{}:
			default:
			}
		}
	}
	return 202, nil
}
