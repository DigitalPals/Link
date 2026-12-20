package gateway

import (
	"context"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// A session stays bound to one account and one reliable SIP connection.
// This key is private, ephemeral and never part of a client or store record.
type Line struct {
	Account, Peer, Local, Contact string
	pairGeneration                uint64
}

func (Line) Format(f fmt.State, _ rune) { fmt.Fprint(f, "[voice line]") }

var accountName = regexp.MustCompile(`^pixel-[0-9a-f]{32}$`)

func (r record) validVoice() bool {
	if r.Account == "" && r.Password == "" {
		return true
	}
	p := c.Token(r.Password)
	return accountName.MatchString(r.Account) && p.Valid() && digest(p) != r.Credential && digest(p) != r.Binding
}

type RegistrationSource interface {
	Check(account string, elapsed func() time.Duration) (peer, id string)
}

// Voice is attached only at startup, paired or not. Slot.mu serializes
// administration, profile delivery, the live contact observation and the
// final admission. Each pairing brings its own account, made at claim.
type Voice struct {
	*Slot
	source      RegistrationSource
	publish     func(account, password string) error
	provisioned bool
	stale       bool // A reload failed: Asterisk may hold an account the record no longer allows.
	current     Line
}

func (v *Voice) attach() error {
	s := v.Slot
	if s.voice != nil {
		return setupErr("gateway voice route already attached")
	}
	if s.failed {
		return setupErr("gateway slot failed")
	}
	if err := s.provision(); err != nil {
		return err
	}
	s.voice = v
	s.contact = v.check
	s.clearReadiness() // Readiness for calls needs an exchange with this route.
	return v.sync()
}

// A failure during sampling also invalidates the outstanding poll for
// calling. A later successful poll can restore voice independently of SMS.
func (s *Slot) loseVoice() {
	s.live.voiceLost = true
	s.pending.voiceLost = true
}

func (v *Voice) disable() error {
	v.provisioned = false
	v.current = Line{}
	v.loseVoice()
	if err := v.publish("", ""); err != nil {
		v.reloaded(false)
		return wrapUnavailable(err)
	}
	v.reloaded(true)
	return nil
}

// reloaded records whether Asterisk reloaded. Fixed messages only: never
// the account or anything about the Pixel.
func (v *Voice) reloaded(ok bool) {
	switch {
	case !ok && !v.stale:
		slog.Warn("gateway voice reload failed; the previous SIP account may linger until a retry")
	case ok && v.stale:
		slog.Info("gateway voice reload recovered")
	}
	v.stale = !ok
}

// sync makes Asterisk hold exactly the account the saved record allows.
func (v *Voice) sync() error {
	if v.failed || !v.pair.calls() {
		return v.disable()
	}
	v.provisioned = false
	if err := v.publish(v.pair.Account, v.pair.Password); err != nil {
		v.reloaded(false)
		return wrapUnavailable(err)
	}
	v.provisioned = true
	v.reloaded(true)
	return nil
}

// The voice exchange neither consumes a challenge nor changes SMS.
func (s *Slot) profile(bearer c.Token, raw []byte, valid, authorized bool, phase c.Phase) (int, []byte) {
	poll, err := c.Decode[c.Poll](raw)
	if !valid || err != nil {
		if authorized {
			s.loseVoice()
		}
		return 400, nil
	}
	if !authorized || !equal(digest(poll.Binding), s.pair.Binding) {
		if authorized {
			s.loseVoice()
		}
		return 401, nil
	}
	if !s.live.challenge.CanProvisionVoice(s.voice != nil, phase == c.Paired, s.live.report, s.elapsed()-s.live.issued) ||
		!s.pair.Enabled.Calls || !s.voice.provisioned {
		s.loseVoice()
		return 409, nil
	}
	p := c.VoiceProfile{Binding: poll.Binding, Account: s.pair.Account, Password: c.Token(s.pair.Password)}
	if !p.Matches(c.Claim{Binding: poll.Binding, Credential: bearer}) {
		s.loseVoice()
		return 409, nil
	}
	out, err := c.Encode(p)
	if err != nil {
		s.loseVoice()
		return 409, nil
	}
	return http.StatusOK, out
}

// check runs with Slot.mu held. A changed contact needs a new report.
func (v *Voice) check() bool {
	v.current = Line{}
	if v.failed || !v.provisioned || !v.pair.Enabled.Calls {
		return false
	}
	peer, id := v.source.Check(v.pair.Account, v.elapsed)
	// The accepted report may expire while the next poll is outstanding.
	// Retain the identity observed during that poll across the old expiry.
	missing := peer == "" || id == ""
	if missing || (v.live.contactID != "" && v.live.contactID != id) ||
		(v.pending.contactID != "" && v.pending.contactID != id) {
		v.loseVoice()
		if missing {
			return false
		}
	}
	v.current = Line{v.pair.Account, peer, v.target.Host + ":5061", id, v.pairGeneration}
	v.live.contactID = id
	if v.pending.challenge.Nonce != "" {
		v.pending.contactID = id
	}
	return true
}

// CallsEnabled reports whether calls are currently enabled on a usable pairing
// (or pairing storage failed and must surface as unavailable).
func (v *Voice) CallsEnabled() bool {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.failed || (v.usable() && v.pair.Enabled.Calls)
}

func (v *Voice) TrunkRegistered(context.Context) (bool, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.check(), nil
}
func (v *Voice) Account() string {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.pair.Account
}
func (v *Voice) Admit() (Line, bool) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if !v.routes().Calls {
		return Line{}, false
	}
	return v.current, true
}

// Alive is a safety interlock for an existing call. Expired qualification
// affects new calls, never changes ownership of a connected one.
func (v *Voice) Alive(line Line) bool {
	v.mu.Lock()
	defer v.mu.Unlock()
	return !v.failed && v.provisioned && v.pair.Enabled.Calls && line.Account == v.pair.Account &&
		(v.live.report == nil || v.live.report.Selection == c.Matched)
}

// MediaSignals reports the capability negotiated on the last accepted poll.
func (v *Voice) MediaSignals() bool {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.live.media
}

// VoiceHealthy reads the line watch without probing or admitting a call.
// Only a usable pairing can deliberately opt out of calls.
func (v *Voice) VoiceHealthy() bool {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.usable() && (!v.pair.Enabled.Calls || v.health() == HealthReady)
}

func (s *Slot) OnMediaReady(f func(c.Token) bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.mediaReady = f
}

func (s *Slot) mediaSignal(bearer c.Token, raw []byte, valid bool) int {
	m, err := c.Decode[c.MediaReady](raw)
	if !valid || err != nil {
		return 400
	}
	s.mu.Lock()
	ok := s.usable() && equal(digest(bearer), s.pair.Credential) && equal(digest(m.Binding), s.pair.Binding)
	enabled := s.pair.Enabled.Calls && s.voice != nil && s.voice.provisioned
	deliver := s.mediaReady
	s.mu.Unlock()
	if !ok {
		return 401
	}
	if !enabled || deliver == nil || !deliver(m.Dialog) {
		return 409
	}
	return 202 // Fixed-length empty response, as for a claim.
}
