// Package gateway owns one local Pixel pairing, separate from Link client accounts.
package gateway

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"os"
	"sync"
	"sync/atomic"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

var (
	errUnavailable = errors.New("pairing unavailable")
	errSetup       = errors.New("check pairing state")
)

type detailError struct {
	base   error
	detail string
}

func (e detailError) Error() string { return e.detail }
func (e detailError) Unwrap() error { return e.base }

func unavailable(detail string) error { return detailError{base: errUnavailable, detail: detail} }
func setupErr(detail string) error    { return detailError{base: errSetup, detail: detail} }

type wrappedUnavailable struct {
	cause error
}

func (e wrappedUnavailable) Error() string   { return e.cause.Error() }
func (e wrappedUnavailable) Unwrap() []error { return []error{errUnavailable, e.cause} }

func wrapUnavailable(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, errUnavailable) {
		return err
	}
	return wrappedUnavailable{cause: err}
}

func randomToken() c.Token {
	var b [32]byte
	rand.Read(b[:])
	return c.Token(base64.RawURLEncoding.EncodeToString(b[:]))
}

func digest(t c.Token) [32]byte { return sha256.Sum256([]byte(t)) }
func equal(a, b [32]byte) bool  { return subtle.ConstantTimeCompare(a[:], b[:]) == 1 }

// newAccount makes the Pixel's own SIP account for a new pairing.
func newAccount() (account, password string) {
	var key [16]byte
	rand.Read(key[:])
	return "pixel-" + hex.EncodeToString(key[:]), string(randomToken())
}

// Only a confirmed pairing survives a restart. No live evidence or claim
// waiting for the owner's confirmation belongs here.
// Supervised and Spent come only from the retired supervised trial: Link
// reads them, keeps such a pairing unchanged until removal and never writes
// them for a new pairing.
type record struct {
	Server     string
	Credential [32]byte
	Binding    [32]byte
	Enabled    c.Routes
	Account    string `json:",omitempty"`
	Password   string `json:",omitempty"`
	Supervised bool   `json:",omitempty"`
	Spent      int    `json:",omitempty"`
}

func (record) Format(f fmt.State, _ rune) { fmt.Fprint(f, "[pairing]") }

// calls reports whether Asterisk should hold this pairing's SIP account.
func (r record) calls() bool { return r.Enabled.Calls && r.Account != "" && !r.Supervised }

func (r record) same(o record) bool { return r.Credential == o.Credential && r.Binding == o.Binding }

// notice is a gateway.changed push waiting for the slot lock to be released.
type notice struct {
	change client.GatewayChange
	at     time.Time
}

type pollChallenge struct {
	media     bool
	challenge c.Challenge
	issued    time.Duration
	voiceLost bool
	contactID string
}

type snapshot struct {
	pollChallenge
	report      *c.Report
	steadySince time.Duration
}

// lastReport is what the Link app shows of the current pairing's last
// accepted report after it goes stale: when Link accepted it, in whole
// seconds, and the Gateway version it carried. Memory only, never saved:
// a restart starts without it, and a new or ended pairing clears it.
type lastReport struct {
	at      time.Time
	version string
}

// One mutex covers validation, consumption, durable commit and publication.
// The contact probe must make a fresh local observation, never return a cached registration.
type Slot struct {
	pairGeneration uint64             // In-process pairing scope for late call diagnostics.
	mediaReady     func(c.Token) bool // Never called with mu held.
	mu             sync.Mutex
	target         c.Invitation
	setup          c.Setup
	started        time.Duration
	invite         [32]byte
	claimed        record       // Claimed, waiting for the owner's confirmation. Never saved.
	code           c.Comparison // The claimed Gateway's confirmation code.
	claimName      string       // The claimed Gateway's own name, display only.
	pair           record
	pending        pollChallenge   // Only the latest poll can accept a report.
	live           snapshot        // Last accepted report, aged from its own poll.
	seen           lastReport      // When this pairing last reported, kept after live expires.
	lastSteady     time.Duration   // Strictly increasing marker so a break never reuses a prior interval.
	watch          watch           // The owner's watch on calls through the Pixel. Memory only.
	timing         timingLog       // Recent call ring stages and audio gap diagnostics (bounded private persistence).
	alerts         deviceAlerts    // Persistent power and settings warnings for this pairing.
	missed         missedLog       // Recent calls the Pixel couldn't forward, to tell a resend. Memory only.
	radio          radioState      // The Pixel's mobile reception and its 24-hour history (radio.json).
	remote         remoteState     // Remote control: the command, the Pixel's Reads and logs. Memory only.
	management     managementState // Pairing-scoped Pixel device management choices (management.json).
	now            func() time.Time
	elapsed        func() time.Duration
	contact        func() bool
	voice          *Voice
	smsDir         *os.File
	texts          *Texts
	smsBroken      bool // The current pairing's text journal failed.
	save           func(record) error
	failed         bool
	notify         func(client.GatewayChange, time.Time) // Never called with mu held.
	notices        []notice
	spam           func(sipCallID string) // Suspected spam labels (OnSpam). Never called with mu held.
	spams          []string               // Labels of accepted reports, waiting for flush. Memory only.
	releases       Releases               // Gateway updates, apart from the Link app's. Nil: none.
	fetching       atomic.Bool            // An APK download is under way (one at a time).
	// chargeLimit is battery care's charge limit for the challenge
	// (SetBatteryCare), 0 until Link's settings told it. Atomic, so the
	// engine sets it without the slot's lock.
	chargeLimit atomic.Int32
}

// SetBatteryCare sets the charge limit the next challenges carry, for a
// Gateway whose poll asks for it (c.ReadsChargeLimit): the limit while
// battery care is on, 100 while it is off. The engine calls it at start
// and after each change, under its own lock: it never blocks.
func (s *Slot) SetBatteryCare(b client.BatteryCare) {
	s.chargeLimit.Store(int32(b.ChargeLimit()))
}

func (*Slot) Format(f fmt.State, _ rune) { fmt.Fprint(f, "[gateway]") }

func (s *Slot) phase() c.Phase {
	if s.pair != (record{}) {
		return c.Paired
	}
	if p := s.setup.Phase(); p == c.Invited || p == c.Pending {
		age := s.elapsed() - s.started
		if !s.setup.Current(s.now().Unix()) || age < 0 || age >= c.InviteTTL {
			s.cancelInvite()
		}
	}
	return s.setup.Phase()
}

// legacy reports a pairing from the retired supervised trial. It keeps its
// identity but never a route or a switch.
func (s *Slot) legacy() bool { return s.pair.Supervised }

func (s *Slot) usable() bool { return !s.failed && s.phase() == c.Paired && !s.legacy() }

func (s *Slot) cancelInvite() {
	s.setup = c.Setup{}
	s.invite = [32]byte{}
	s.claimed = record{}
	s.code = ""
	s.claimName = ""
}

func (s *Slot) reset() {
	s.pair = record{}
	s.cancelInvite()
	s.clearReadiness()
}

func (s *Slot) clearReadiness() {
	s.pending = pollChallenge{}
	s.live = snapshot{}
}

func (s *Slot) commit(next record) error {
	previous := s.pair
	s.reset()
	if !next.same(previous) {
		s.pairGeneration++
		s.seen = lastReport{} // Removed, ended or a new pairing: nothing seen from it yet.
		s.watch.clock = nil
		s.timing.reset()
		s.missed.reset()
		s.alerts = deviceAlerts{}
		s.radio.reset()
		s.remote.reset()
		s.management.prefs = managementPrefs{}
	}
	if s.save(next) != nil {
		// A failed sync has uncertain durability. Stop serving even the old credential.
		s.failed = true
		if s.voice != nil {
			_ = s.voice.disable()
		}
		return unavailable("cannot save pairing.json")
	}
	s.pair = next
	if !next.same(previous) {
		s.smsBroken = false // A new pairing gets its own journal.
		s.purgeManagementLocked()
	}
	err := s.syncVoice(previous)
	if !s.failed && s.pair == next {
		s.announce(previous, next)
	}
	return err
}

// syncVoice reloads Asterisk when the calls route of the saved record
// changed. A failed enable rolls the whole record back, so nothing turns on
// later, after a restart. A failed disable keeps the change, so the pairing
// fails closed, and reports it: Asterisk may still hold the old account
// until a retry (the next request or the ticker) reloads it.
func (s *Slot) syncVoice(previous record) error {
	v, next := s.voice, s.pair
	if v == nil || (previous.calls() == next.calls() &&
		(!next.calls() || (previous.Account == next.Account && previous.Password == next.Password))) {
		return nil
	}
	if v.sync() == nil {
		return nil
	}
	if next.calls() && !previous.calls() {
		if s.save(previous) != nil {
			s.failed = true
			_ = v.disable()
			return errUnavailable
		}
		s.pair = previous
		_ = v.sync() // Removes what the failed enable may have left; stays stale on failure.
	}
	return errUnavailable
}

// cleanup retries an Asterisk reload that failed earlier. It reports
// whether Asterisk now holds only what the saved record allows.
func (s *Slot) cleanup() bool {
	return s.voice == nil || !s.voice.stale || s.voice.sync() == nil
}

// announce queues a gateway.changed push for each change the owner should
// hear about. flush sends them once the lock is released.
func (s *Slot) announce(previous, next record) {
	if s.notify == nil {
		return
	}
	var changes []client.GatewayChange
	switch {
	case previous == next:
	case next == (record{}):
		changes = append(changes, client.GatewayChangeRemoved)
	case previous == (record{}):
		changes = append(changes, client.GatewayChangePaired)
	case !next.same(previous):
		changes = append(changes, client.GatewayChangeRemoved, client.GatewayChangePaired)
	default:
		if previous.Enabled.Calls != next.Enabled.Calls {
			changes = append(changes, pick(next.Enabled.Calls, client.GatewayChangeCallsOn, client.GatewayChangeCallsOff))
		}
		if previous.Enabled.SMS != next.Enabled.SMS {
			changes = append(changes, pick(next.Enabled.SMS, client.GatewayChangeSMSOn, client.GatewayChangeSMSOff))
		}
	}
	for _, change := range changes {
		s.notices = append(s.notices, notice{change, s.now()})
	}
}

func pick(on bool, yes, no client.GatewayChange) client.GatewayChange {
	if on {
		return yes
	}
	return no
}

// flush hands the suspected spam labels of accepted reports on, then
// sends queued notices and finished commands. Call it without the lock,
// after every request that may commit or finish a command.
func (s *Slot) flush() {
	s.mu.Lock()
	queued := s.notices
	s.notices = nil
	notify := s.notify
	finished, hook := s.remote.finished, s.remote.hook
	s.remote.finished = nil
	labels := s.spams
	s.spams = nil
	spam := s.spam
	s.mu.Unlock()
	// Labels first, each on a goroutine of its own: a label never waits
	// for a notice or a finished command (whose hook takes the engine's
	// lock), and the report's answer never waits for what it does.
	for _, id := range labels {
		if spam == nil {
			break // The hook was taken away meanwhile: dropped.
		}
		go spam(id)
	}
	for _, n := range queued {
		notify(n.change, n.at)
	}
	for _, view := range finished {
		if hook != nil {
			hook(view)
		}
	}
}

// Notify sets where gateway.changed notices go. Set it before serving.
func (s *Slot) Notify(notify func(client.GatewayChange, time.Time)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.notify = notify
}

// OnSpam sets where the suspected spam labels of accepted reports go
// (gateway/contract/README.md, "Suspected spam"): the SIP Call-ID the label
// names, in its one strict shape (c.SIPCallID). It is called on a goroutine
// of its own as soon as the report is accepted, before the report's other
// work is handed on, so it never delays the answer and never waits for a
// finished command. Without it a label is dropped. The slot keeps no copy
// of the Call-ID.
func (s *Slot) OnSpam(spam func(sipCallID string)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.spam = spam
}

// provision gives an ordinary pairing saved before SIP accounts were made
// at claim its own account. A legacy pairing stays unchanged on disk.
func (s *Slot) provision() error {
	if s.failed || s.phase() != c.Paired || s.legacy() || s.pair.Account != "" {
		return nil
	}
	next := s.pair
	next.Account, next.Password = newAccount()
	return s.commit(next)
}

// ---------------------------------------------------------------------------
// The owner's controls: the device API (section 4.10) and the local CLI.

// Status is GET /v1/gateway.
func (s *Slot) Status() client.GatewayStatus {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.status()
}

func (s *Slot) status() client.GatewayStatus {
	selected := client.GatewaySwitches{Calls: s.voice != nil, SMS: s.texts != nil}
	st := client.GatewayStatus{State: client.GatewayUnavailable, Selected: selected, Calls: client.GatewayRouteOff, SMS: client.GatewayRouteOff}
	if s.failed {
		return st
	}
	switch s.phase() {
	case c.Empty:
		st.State = client.GatewayEmpty
	case c.Invited:
		st.State = client.GatewayInvited
		expires := time.Unix(s.setup.Expires(), 0).UTC()
		st.InvitationExpiresAt = &expires
	case c.Pending:
		st.State = client.GatewayClaimed
		expires := time.Unix(s.setup.Expires(), 0).UTC()
		st.InvitationExpiresAt = &expires
		st.Claim = &client.GatewayClaim{Code: string(s.code), Name: s.claimName}
	case c.Paired:
		st.State = client.GatewayPaired
		if s.legacy() {
			st.State = client.GatewayLegacyTrial
		}
	}
	// Probe exactly as a new call would, before reading the snapshot it may expire.
	routes := s.routes()
	if st.State == client.GatewayPaired {
		st.Switches = client.GatewaySwitches{Calls: s.pair.Enabled.Calls, SMS: s.pair.Enabled.SMS}
	}
	if r := s.live.report; r != nil && (st.State == client.GatewayPaired || st.State == client.GatewayLegacyTrial) {
		if age := s.elapsed() - s.live.issued; age >= 0 && age < c.ReportTTL {
			st.Pixel = &client.GatewayReport{
				Selection: client.GatewaySelection(r.Selection), Network: client.GatewaySignal(r.Network),
				IncomingSIP: client.GatewaySignal(r.IncomingSIP), Audio: client.GatewaySignal(r.Audio),
				SMS: client.GatewaySignal(r.SMS), AgeSeconds: int(age / time.Second),
			}
		}
	}
	if !s.seen.at.IsZero() && (st.State == client.GatewayPaired || st.State == client.GatewayLegacyTrial) {
		at := s.seen.at
		st.LastSeenAt, st.AppVersion = &at, s.seen.version
	}
	if st.Pixel != nil {
		st.Radio = s.radioView() // Only while the Pixel is online.
	}
	fresh := st.Pixel != nil
	st.Calls = client.GatewayRoute(st.Switches.Calls, selected.Calls, s.voice != nil && s.voice.provisioned, fresh, routes.Calls)
	st.SMS = client.GatewayRoute(st.Switches.SMS, selected.SMS, s.texts != nil && !s.smsBroken, fresh, routes.SMS)
	if st.State == client.GatewayPaired {
		st.Commands = s.commandsView(st)
		st.Management = s.managementViewLocked(st.Pixel != nil)
	}
	return st
}

// Invite is POST /v1/gateway/invitation. The caller checks the home LAN.
// A new invitation replaces an open one or a claim, but never a pairing.
func (s *Slot) Invite() (client.GatewayInvitation, client.ErrorCode) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		return client.GatewayInvitation{}, client.ErrGatewayUnavailable
	}
	switch s.phase() {
	case c.Paired:
		return client.GatewayInvitation{}, client.ErrGatewayPaired
	case c.Invited, c.Pending:
		s.cancelInvite()
	}
	s.started = s.elapsed()
	if !s.setup.Advance(c.Invited, s.now().Unix()) {
		return client.GatewayInvitation{}, client.ErrGatewayUnavailable
	}
	invitation := s.target
	invitation.Invite = randomToken()
	invitation.Expires = s.setup.Expires()
	raw, err := c.Encode(invitation)
	if err != nil {
		s.cancelInvite()
		return client.GatewayInvitation{}, client.ErrGatewayUnavailable
	}
	s.invite = digest(invitation.Invite)
	return client.GatewayInvitation{Invitation: string(raw), ExpiresAt: time.Unix(invitation.Expires, 0).UTC()}, ""
}

// SetSwitches is PATCH /v1/gateway. Only an ordinary pairing accepts route
// switch or Pixel management changes. A management patch persists its own
// pairing-scoped settings without clearing call/SMS readiness, reloading
// Asterisk or touching routes. For calls/sms, a failed Asterisk reload answers
// gateway_unavailable; repeating the calls change retries it. A texts-only
// change never touches Asterisk, so an earlier calls cleanup still retrying
// doesn't fail it.
func (s *Slot) SetSwitches(req client.GatewaySwitchesRequest) (client.GatewayStatus, client.ErrorCode) {
	defer s.flush() // Runs after the unlock below.
	s.mu.Lock()
	defer s.mu.Unlock()
	if req.Validate() != nil {
		return s.status(), client.ErrInvalidField
	}
	if s.failed {
		return s.status(), client.ErrGatewayUnavailable
	}
	if !s.usable() {
		return s.status(), client.ErrGatewayNotPaired
	}
	if req.Management != nil {
		return s.setManagementLocked(req.Management)
	}
	next := s.pair
	switches := req.Apply(client.GatewaySwitches{Calls: next.Enabled.Calls, SMS: next.Enabled.SMS})
	next.Enabled = c.Routes{Calls: switches.Calls, SMS: switches.SMS}
	if (next != s.pair && s.commit(next) != nil) || (req.Calls != nil && !s.cleanup()) {
		return s.status(), client.ErrGatewayUnavailable
	}
	return s.status(), ""
}

// Confirm is POST /v1/gateway/confirmation: the owner's one tap after
// checking that the claimed name and code are the ones the Pixel shows.
// The caller checks the home LAN. Only now is the Gateway paired.
func (s *Slot) Confirm(req client.GatewayConfirmation) (client.GatewayStatus, client.ErrorCode) {
	code, flushStores := s.confirm(c.Comparison(req.Code))
	s.flush()
	if flushStores {
		s.flushStores()
	}
	s.refreshTexts() // SMS follows the new pairing without a restart.
	return s.Status(), code
}

func (s *Slot) confirm(code c.Comparison) (client.ErrorCode, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	gensBefore := s.storeGens()
	res := s.confirmLocked(code)
	return res, s.storeGens() != gensBefore
}

func (s *Slot) confirmLocked(code c.Comparison) client.ErrorCode {
	if s.failed {
		return client.ErrGatewayUnavailable
	}
	if s.phase() != c.Pending || subtle.ConstantTimeCompare([]byte(code), []byte(s.code)) != 1 {
		return client.ErrGatewayNotClaimed
	}
	next := s.claimed
	if !s.setup.Advance(c.Paired, s.now().Unix()) {
		s.cancelInvite()
		return client.ErrGatewayNotClaimed
	}
	next.Account, next.Password = newAccount()
	if s.commit(next) != nil {
		return client.ErrGatewayUnavailable
	}
	return ""
}

// Remove is DELETE /v1/gateway: end the pairing, or cancel an open
// invitation or claim. It answers gateway_unavailable until Asterisk has
// dropped the removed Gateway's account; repeating it retries.
func (s *Slot) Remove() (client.GatewayStatus, client.ErrorCode) {
	st, code, flushStores := s.remove()
	s.flush()
	if flushStores {
		s.flushStores()
	}
	s.refreshTexts()
	return st, code
}

func (s *Slot) remove() (client.GatewayStatus, client.ErrorCode, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	gensBefore := s.storeGens()
	st, code := s.removeLocked()
	return st, code, s.storeGens() != gensBefore
}

func (s *Slot) removeLocked() (client.GatewayStatus, client.ErrorCode) {
	if s.failed {
		return s.status(), client.ErrGatewayUnavailable
	}
	switch s.phase() {
	case c.Invited, c.Pending:
		s.cancelInvite() // Never saved.
		s.timing.reset()
		s.purgeManagementLocked()
	case c.Paired:
		if s.commit(record{}) != nil {
			return s.status(), client.ErrGatewayUnavailable
		}
	default:
		s.timing.reset()
		s.purgeManagementLocked()
	}
	if !s.cleanup() {
		return s.status(), client.ErrGatewayUnavailable
	}
	return s.status(), ""
}

// Admin serves the local CLI (`link-callsvc gateway`) over the root-only
// admin socket. Never log its arguments or output.
func (s *Slot) Admin(command string) (string, error) {
	var code client.ErrorCode
	switch command {
	case "status":
		return s.statusLine(), nil
	case "sample":
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.failed || s.legacy() {
			return "", errUnavailable
		}
		return s.sample()
	case "watch":
		s.mu.Lock()
		defer s.mu.Unlock()
		return s.watchReadout()
	case "timing":
		s.mu.Lock()
		defer s.mu.Unlock()
		return s.timingReadout()
	case "revoke":
		_, code = s.Remove()
		if code == "" {
			return "off", nil
		}
	case "calls on", "calls off", "sms on", "sms off":
		on := command[len(command)-2:] == "on"
		req := client.GatewaySwitchesRequest{SMS: &on}
		if command[:5] == "calls" {
			req = client.GatewaySwitchesRequest{Calls: &on}
		}
		if _, code = s.SetSwitches(req); code == "" {
			return "saved", nil
		}
	default:
		return "", errSetup
	}
	if code == client.ErrGatewayNotPaired {
		return "", errSetup
	}
	return "", errUnavailable
}

func (s *Slot) statusLine() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.status()
	r := c.Report{Selection: c.Unverified, Network: c.Unknown, IncomingSIP: c.Unknown, Audio: c.Unknown, SMS: c.Unknown}
	if p := st.Pixel; p != nil {
		r = c.Report{Selection: c.Selection(p.Selection), Network: c.Signal(p.Network), IncomingSIP: c.Signal(p.IncomingSIP),
			Audio: c.Signal(p.Audio), SMS: c.Signal(p.SMS)}
	}
	return fmt.Sprintf("%s | selection %s | network %s | incoming SIP %s | audio %s | SMS %s | enabled calls=%t sms=%t | calls %s | sms %s",
		st.State, r.Selection, r.Network, r.IncomingSIP, r.Audio, r.SMS, st.Switches.Calls, st.Switches.SMS, st.Calls, st.SMS)
}

// Routes must be called at each use, including after any wait for work.
func (s *Slot) Routes() c.Routes {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.routes()
}

func (s *Slot) routes() c.Routes {
	if !s.usable() || s.live.report == nil {
		return c.Routes{}
	}
	age := s.elapsed() - s.live.issued
	routes := s.live.challenge.Eligible(true, s.live.report, age)
	routes.SMS = routes.SMS && s.texts != nil && !s.smsBroken
	if routes.Calls {
		routes.Calls = s.contact != nil && s.contact() && !s.live.voiceLost
		// Once closed, wait for a new exchange before restoring this route.
		if !routes.Calls {
			s.live.voiceLost = true
		}
		age = s.elapsed() - s.live.issued
	}
	if age < 0 || age >= c.ReportTTL || s.live.report == nil {
		s.live = snapshot{}
		return c.Routes{}
	}
	return routes
}

// ---------------------------------------------------------------------------
// The Gateway's side: claim, poll and report.

func (s *Slot) exchange(path string, bearer c.Token, raw []byte, valid bool) (int, []byte) {
	return s.exchangeReads(path, bearer, raw, valid, nil)
}

// exchangeReads is exchange with the optional challenge fields the poll's
// c.ReadsHeader listed (nil: none).
func (s *Slot) exchangeReads(path string, bearer c.Token, raw []byte, valid bool, reads map[string]bool) (int, []byte) {
	if path == c.MediaPath {
		return s.mediaSignal(bearer, raw, valid), nil
	}
	if smsPath(path) {
		return s.exchangeSMS(path, bearer, raw, valid)
	}
	if releasePath(path) {
		// Updates never touch the challenge, readiness, switches or routes.
		// The APK itself streams through serveRelease.
		if path != c.ReleasePath {
			return http.StatusBadRequest, nil
		}
		return s.release(bearer, raw, valid)
	}
	if path == c.LogsPath {
		return s.uploadLogs(bearer, raw, valid) // Never touches the challenge, readiness or routes.
	}
	status, out, flushStores := s.exchangePairing(path, bearer, raw, valid, reads)
	s.flush() // A changed SIM ends the pairing.
	if flushStores {
		s.flushStores()
	}
	return status, out
}

func (s *Slot) exchangePairing(path string, bearer c.Token, raw []byte, valid bool, reads map[string]bool) (int, []byte, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	gensBefore := s.storeGens()
	status, out := s.exchangePairingLocked(path, bearer, raw, valid, reads)
	// Without a writer, or for a purge after a pairing ends, write now.
	staged := func(gen, before uint64, pending *timingWrite) bool {
		return gen != before && (s.timing.wake == nil || (pending != nil && pending.purge))
	}
	flush := staged(s.timing.gen, gensBefore[0], s.timing.pending) || staged(s.radio.gen, gensBefore[1], s.radio.pending)
	return status, out, flush
}

func (s *Slot) exchangePairingLocked(path string, bearer c.Token, raw []byte, valid bool, reads map[string]bool) (int, []byte) {
	if s.failed {
		return http.StatusServiceUnavailable, nil
	}
	phase := s.phase()
	if path == c.ClaimPath {
		claim, err := c.Decode[c.Claim](raw)
		if !valid || err != nil {
			return 400, nil
		}
		if phase != c.Invited || !equal(digest(bearer), s.invite) {
			return 401, nil
		}
		if equal(digest(claim.Credential), s.invite) || equal(digest(claim.Binding), s.invite) || claim.Credential == s.target.Pin || claim.Binding == s.target.Pin {
			return 400, nil
		}
		// Consume the invitation. The owner confirms this claim's name and
		// code in the Link app (Confirm) before anything is saved.
		if !s.setup.Advance(c.Pending, s.now().Unix()) {
			s.cancelInvite()
			return 401, nil
		}
		s.invite = [32]byte{}
		s.claimed = record{Server: identity(s.target), Credential: digest(claim.Credential), Binding: digest(claim.Binding)}
		s.code = claim.Confirmation(s.target.Pin)
		s.claimName = claim.Name
		return http.StatusAccepted, nil
	}
	if phase == c.Pending {
		// Only the claimant learns that it waits, by polling: 202 until confirmed.
		if !valid {
			return 400, nil
		}
		if path != c.PollPath {
			return 401, nil
		}
		poll, err := c.Decode[c.Poll](raw)
		if err != nil {
			return 400, nil
		}
		if !equal(digest(bearer), s.claimed.Credential) || !equal(digest(poll.Binding), s.claimed.Binding) {
			return 401, nil
		}
		return http.StatusAccepted, nil
	}
	authorized := phase == c.Paired && equal(digest(bearer), s.pair.Credential)
	if path == c.VoicePath {
		return s.profile(bearer, raw, valid, authorized, phase)
	}
	if authorized && !valid {
		s.clearReadiness()
	}
	if !valid {
		return 400, nil
	}
	if path == c.PollPath {
		poll, err := c.Decode[c.Poll](raw)
		if err != nil || !authorized || !equal(digest(poll.Binding), s.pair.Binding) {
			if authorized {
				s.clearReadiness()
			}
			if err != nil {
				return 400, nil
			}
			return 401, nil
		}
		// A routine poll replaces only the outstanding nonce. Keep checking
		// the accepted report and its original deadline until its replacement.
		// Never tell the Pixel a route is on that Link doesn't send through it.
		enabled := s.pair.Enabled
		if s.texts == nil {
			enabled.SMS = false
		}
		if s.contact == nil || (s.voice != nil && !s.voice.provisioned) {
			enabled.Calls = false // No voice route selected, or Asterisk lacks its account.
		}
		s.pending = pollChallenge{
			media:     reads[c.MediaFeature],
			challenge: c.Challenge{Nonce: randomToken(), Enabled: enabled},
			issued:    s.elapsed(),
		}
		if s.legacy() {
			s.pending.challenge.Enabled = c.Routes{} // No route until removed.
		}
		// Battery care, only for a Gateway that asked for it: 0.13.4 and
		// older refuse a challenge with a field they don't know.
		if limit := int(s.chargeLimit.Load()); reads[c.ReadsChargeLimit] && limit != 0 {
			s.pending.challenge.ChargeLimit = &limit
		}
		s.challengeCommand(reads)          // Remote control, likewise only when asked for.
		s.challengeManagementLocked(reads) // Pixel management, only on negotiated non-legacy pairings.
		response, _ := c.Encode(s.pending.challenge)
		return 200, response
	}
	report, err := c.Decode[c.Report](raw)
	pending := s.pending
	previous := s.live
	if authorized {
		// Consume once. A failed authenticated report closes both routes.
		s.clearReadiness()
	}
	if err != nil {
		return 400, nil
	}
	if !authorized {
		return 401, nil
	}
	received := s.elapsed()
	age := received - pending.issued
	if pending.challenge.Nonce == "" || age < 0 || age >= c.ReportTTL ||
		subtle.ConstantTimeCompare([]byte(report.Nonce), []byte(pending.challenge.Nonce)) != 1 {
		return 409, nil
	}
	if report.Selection == c.Changed {
		// The pairing ends even when Asterisk could not drop its account yet.
		if s.commit(record{}) != nil && s.failed {
			return 503, nil
		}
		return 401, nil
	}
	if report.Spam != nil {
		// Answered 200 whatever the label names: the engine matches it
		// later. The label never changes readiness or routes, and the
		// kept report holds no Call-ID.
		if s.spam != nil {
			s.spams = append(s.spams, report.Spam.SIPCallID)
		}
		report.Spam = nil
	}
	// A Pixel that didn't negotiate management has no settings evidence.
	if pending.challenge.Management == nil || report.Selection != c.Matched {
		report.Management = nil
	}
	s.live = snapshot{pollChallenge: pending, report: &report}
	s.seen = lastReport{at: time.Unix(s.now().Unix(), 0).UTC(), version: report.Version}
	s.commandReported(report.Command)
	s.recordRadio(report.Radio, pending.issued, s.now())
	routes := s.routes()
	s.observe(previous, routes)
	newRun := report.Clock != nil && s.watch.clock != nil && report.Clock.ElapsedMs < s.watch.clock.ElapsedMs
	s.watchClock(report.Clock)
	s.watchCallReport(report.Call, pending.issued, received, newRun)
	s.reportMissed(report.Missed, pending.issued, received)
	s.reportDevice(pending.challenge.Management, report.Management, received)
	response, _ := c.Encode(routes)
	return 200, response
}
