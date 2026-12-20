package gateway

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"slices"
	"sort"
	"strings"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Remote control of the paired Pixel (device API section 4.10,
// gateway/contract/README.md "Remote control"): one command at a time, in
// memory only. The Pixel runs restart, reconnect, check_update and
// send_logs, hearing of them in its challenges; Link runs test_call and
// test_text itself, through the Pixel's routes.

const (
	commandClaimTTL = 2 * time.Minute  // a Pixel command not picked up by then expires
	commandReplyTTL = 3 * time.Minute  // one picked up but not answered by then fails: no_reply
	updateReplyTTL  = 20 * time.Minute // the same for check_update, whose download takes a while
	testCallTTL     = 2 * time.Minute  // a safety net: the engine's test call ends well before
	testTextWait    = 3 * time.Minute  // a test text not back by then: not_received
	testTextMemory  = time.Hour        // a late test text is still kept out of the inbox this long
)

// Tester is the engine's side of Link's test call through the Pixel. The
// slot never calls it with its lock held: the engine holds its own lock
// while it asks the voice route (Admit).
type Tester interface {
	// LineBusy reports a call, a call being set up or a test on the line.
	LineBusy() bool
	// TestCall reserves the line for one test call and returns it to run,
	// or false while the line is busy or the Pixel can't take calls. run
	// releases the line before it returns, also for a done ctx.
	TestCall() (run func(context.Context) TestCallResult, ok bool)
	// TestText takes the engine's one-text-at-a-time slot for one test
	// text, or false while a text is being sent. A real text waits for
	// release, which the test text calls once its send has an answer.
	// release may be called more than once.
	TestText() (release func(), ok bool)
}

// TestCallResult is how a test call went: GatewayOutcomeAnswered (after
// AnswerMs), GatewayOutcomeNoAnswer or GatewayOutcomeFailed.
type TestCallResult struct {
	Outcome  client.GatewayCommandOutcome
	AnswerMs int64
}

type command struct {
	view   client.GatewayCommand
	issued time.Duration // Link's monotonic clock at the request
	sent   time.Duration // when the Pixel first had it, or Link's test began
	text   string        // test_text's body while it waits. Never logged.
}

// sentText is one of Link's test texts, kept out of the inbox when it
// comes back, also late. Memory only.
type sentText struct {
	body string
	at   time.Duration
}

type remoteState struct {
	cmd *command // The open or the last command.
	// opening is a new command while Command asks the engine whether the
	// line is free, without the slot's lock: no challenge, status or tick
	// sees it until it is accepted, so a refused one never reaches the Pixel.
	opening  *command
	reads    map[string]bool // The last poll's remote-control Reads tokens.
	logs     *client.GatewayLogs
	finished []client.GatewayCommand // Waiting for flush to reach hook.
	texts    []sentText
	// Set at startup.
	tester Tester
	number string // The line's own number (E.164) test texts go to, or "".
	hook   func(client.GatewayCommand)
}

// reset forgets the pairing's command, Reads and logs: removed, ended or a
// new pairing.
func (r *remoteState) reset() { r.cmd, r.opening, r.reads, r.logs = nil, nil, nil, nil }

// SetTester lets the owner run test calls through the Pixel (test_call).
// Set it before serving; without it test_call is unsupported.
func (s *Slot) SetTester(t Tester) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.remote.tester = t
}

// SetLineNumber is the line's own number, E.164, that test texts go to
// (test_text). Set it before serving; without it test_text answers
// gateway_number_unknown. Never logged.
func (s *Slot) SetLineNumber(number string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.remote.number = number
}

// OnCommand sets fn to hear each command once it is done, failed or
// expired. It is called without the slot's lock, after the request or tick
// that finished it; nil (the default) hears nothing.
func (s *Slot) OnCommand(fn func(client.GatewayCommand)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.remote.hook = fn
}

func newCommandID() string {
	var b [8]byte
	rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

// newTestText is a test text's body: fixed words and a random code that no
// one else sends.
func newTestText() string {
	var b [3]byte
	rand.Read(b[:])
	return "Link test " + strings.ToUpper(hex.EncodeToString(b[:]))
}

// Command is POST /v1/gateway/commands.
func (s *Slot) Command(req client.GatewayCommandRequest) (client.GatewayCommand, client.ErrorCode) {
	if req.Validate() != nil {
		return client.GatewayCommand{}, client.ErrInvalidField
	}
	defer s.flush()
	s.mu.Lock()
	cmd, code := s.openCommand(req.Kind)
	tester, texts := s.remote.tester, s.texts
	s.mu.Unlock()
	if code != "" {
		return client.GatewayCommand{}, code
	}
	// Ask the engine and the texts without the slot's lock (each locks its
	// own first).
	var run func(context.Context) TestCallResult
	release := func() {}
	busy := false
	switch req.Kind {
	case client.GatewayCommandRestart, client.GatewayCommandReconnect:
		busy = tester != nil && tester.LineBusy()
	case client.GatewayCommandTestCall:
		var ok bool
		run, ok = tester.TestCall()
		busy = !ok
	case client.GatewayCommandTestText:
		// One text at a time: never beside a real one, whose journal entry
		// and answer it would otherwise take.
		if tester != nil {
			var ok bool
			if release, ok = tester.TestText(); !ok {
				release, busy = func() {}, true
			}
		}
		if !busy && texts.sending() {
			release()
			busy = true
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.remote.opening != cmd {
		// The pairing ended meanwhile.
		if run != nil {
			ctx, cancel := context.WithCancel(context.Background())
			cancel()
			go run(ctx) // Releases the line at once.
		}
		release()
		return client.GatewayCommand{}, client.ErrGatewayNotPaired
	}
	s.remote.opening = nil
	if busy {
		return client.GatewayCommand{}, client.ErrGatewayBusy
	}
	// Only now may a challenge carry it.
	s.remote.cmd = cmd
	switch req.Kind {
	case client.GatewayCommandTestCall:
		cmd.view.State, cmd.sent = client.GatewayCommandSent, s.elapsed()
		go s.testCall(cmd, run)
	case client.GatewayCommandTestText:
		cmd.view.State, cmd.sent = client.GatewayCommandSent, s.elapsed()
		s.remote.texts = append(s.remote.texts, sentText{cmd.text, cmd.sent})
		go s.testText(cmd, s.texts, s.remote.number, cmd.text, release)
	}
	return cmd.view, ""
}

// openCommand checks a new command and makes it the opening one, which
// Command makes the open one once the line is known to be free.
func (s *Slot) openCommand(kind client.GatewayCommandKind) (*command, client.ErrorCode) {
	if s.failed {
		return nil, client.ErrGatewayUnavailable
	}
	if s.phase() != c.Paired || s.legacy() {
		return nil, client.ErrGatewayNotPaired
	}
	if open := s.remote.cmd; s.remote.opening != nil || open != nil && !open.view.Finished() {
		return nil, client.ErrGatewayBusy
	}
	st := s.status()
	if st.Pixel == nil {
		return nil, client.ErrGatewayOffline
	}
	if code := s.commandCheck(kind, st); code != "" {
		return nil, code
	}
	cmd := &command{issued: s.elapsed(), view: client.GatewayCommand{ID: newCommandID(), Kind: kind,
		State: client.GatewayCommandPending, RequestedAt: s.now().UTC().Truncate(time.Second)}}
	if kind == client.GatewayCommandTestText {
		cmd.text = newTestText()
	}
	s.remote.opening = cmd
	return cmd, ""
}

// commandCheck says why kind can't run now, a fresh report and busy aside
// ("" when it can). st is the status now.
func (s *Slot) commandCheck(kind client.GatewayCommandKind, st client.GatewayStatus) client.ErrorCode {
	reads := s.remote.reads
	switch kind {
	case client.GatewayCommandReconnect:
		if !reads[c.ReadsCommand] || !reads[c.ReadsReconnect] {
			return client.ErrGatewayCommandUnsupported
		}
	case client.GatewayCommandRestart, client.GatewayCommandCheckUpdate, client.GatewayCommandSendLogs:
		if !reads[c.ReadsCommand] {
			return client.ErrGatewayCommandUnsupported
		}
	case client.GatewayCommandTestCall:
		if !client.ActiveDialingProfile().HasVoicemailShortcut() || s.remote.tester == nil || s.voice == nil {
			return client.ErrGatewayCommandUnsupported
		}
		if st.Calls != client.GatewayRouteReady {
			return client.ErrGatewayCallsOff
		}
	case client.GatewayCommandTestText:
		if s.texts == nil {
			return client.ErrGatewayCommandUnsupported
		}
		if st.SMS != client.GatewayRouteReady {
			return client.ErrGatewaySMSOff
		}
		if s.remote.number == "" {
			return client.ErrGatewayNumberUnknown
		}
	}
	return ""
}

// commandsView is GatewayStatus.Commands for a paired Gateway.
func (s *Slot) commandsView(st client.GatewayStatus) *client.GatewayCommands {
	out := &client.GatewayCommands{Supported: []client.GatewayCommandKind{}}
	if st.Pixel != nil {
		for _, kind := range client.AllGatewayCommandKinds {
			if s.commandCheck(kind, st) == "" {
				out.Supported = append(out.Supported, kind)
			}
		}
	}
	if s.remote.cmd != nil {
		view := s.remote.cmd.view
		out.Last = &view
	}
	return out
}

// challengeCommand keeps the poll's Reads and puts the open Pixel command
// in its challenge, again in each until its outcome arrives, for a Gateway
// that reads it: 0.14 and older refuse a challenge with a field they don't
// know.
func (s *Slot) challengeCommand(reads map[string]bool) {
	s.remote.reads = map[string]bool{c.ReadsCommand: reads[c.ReadsCommand], c.ReadsReconnect: reads[c.ReadsReconnect]}
	cmd := s.remote.cmd
	if cmd == nil || cmd.view.Finished() || !cmd.view.Kind.PixelRuns() || !reads[c.ReadsCommand] || s.legacy() {
		return
	}
	if cmd.view.Kind == client.GatewayCommandReconnect && !reads[c.ReadsReconnect] {
		s.finishCommand(cmd, client.GatewayOutcomeNoRoot, nil, nil) // Its root helper stopped meanwhile.
		return
	}
	s.pending.challenge.Command = &c.Command{ID: cmd.view.ID, Kind: c.CommandKind(cmd.view.Kind)}
	if cmd.view.State == client.GatewayCommandPending {
		cmd.view.State, cmd.sent = client.GatewayCommandSent, s.elapsed()
	}
}

// commandReported takes the outcome in an accepted report: only for the
// open Pixel command, by its ID. Any other is ignored.
func (s *Slot) commandReported(r *c.CommandResult) {
	cmd := s.remote.cmd
	if r == nil || cmd == nil || cmd.view.State != client.GatewayCommandSent || !cmd.view.Kind.PixelRuns() || r.ID != cmd.view.ID {
		return
	}
	s.finishCommand(cmd, client.GatewayCommandOutcome(r.Outcome), nil, nil)
}

// finishCommand ends cmd with outcome ("" when it expired) and queues it
// for the hook.
func (s *Slot) finishCommand(cmd *command, outcome client.GatewayCommandOutcome, answerMs, roundTripMs *int64) {
	if cmd.view.Finished() {
		return
	}
	at := s.now().UTC().Truncate(time.Second)
	if at.Before(cmd.view.RequestedAt) {
		at = cmd.view.RequestedAt // The wall clock went back.
	}
	cmd.view.FinishedAt = &at
	cmd.view.Outcome = outcome
	switch {
	case outcome == "":
		cmd.view.State = client.GatewayCommandExpired
	case outcome.Good():
		cmd.view.State = client.GatewayCommandDone
	default:
		cmd.view.State = client.GatewayCommandFailed
	}
	cmd.view.AnswerMs, cmd.view.RoundTripMs = answerMs, roundTripMs
	cmd.text = ""
	if s.remote.cmd == cmd {
		s.remote.finished = append(s.remote.finished, cmd.view)
	}
}

// remoteTick ends a command whose time ran out and forgets old test texts.
// It reports whether a command finished, for flush.
func (s *Slot) remoteTick() bool {
	now := s.elapsed()
	s.remote.texts = slices.DeleteFunc(s.remote.texts, func(t sentText) bool { return now-t.at >= testTextMemory })
	cmd := s.remote.cmd
	if cmd == nil || cmd.view.Finished() {
		return false
	}
	pixel := cmd.view.Kind.PixelRuns()
	reply := commandReplyTTL
	if cmd.view.Kind == client.GatewayCommandCheckUpdate {
		reply = updateReplyTTL
	}
	switch {
	case pixel && cmd.view.State == client.GatewayCommandPending && now-cmd.issued >= commandClaimTTL:
		s.finishCommand(cmd, "", nil, nil)
	case pixel && cmd.view.State == client.GatewayCommandSent && now-cmd.sent >= reply:
		s.finishCommand(cmd, client.GatewayOutcomeNoReply, nil, nil)
	case cmd.view.Kind == client.GatewayCommandTestText && now-cmd.sent >= testTextWait:
		s.finishCommand(cmd, client.GatewayOutcomeNotReceived, nil, nil)
	case cmd.view.Kind == client.GatewayCommandTestCall && now-cmd.sent >= testCallTTL:
		s.finishCommand(cmd, client.GatewayOutcomeFailed, nil, nil)
	default:
		return false
	}
	return true
}

// testCall runs Link's test call and finishes cmd with its result.
func (s *Slot) testCall(cmd *command, run func(context.Context) TestCallResult) {
	res := run(context.Background())
	var answer *int64
	switch res.Outcome {
	case client.GatewayOutcomeAnswered:
		answer = &res.AnswerMs
	case client.GatewayOutcomeNoAnswer:
	default:
		res.Outcome = client.GatewayOutcomeFailed
	}
	s.mu.Lock()
	s.finishCommand(cmd, res.Outcome, answer, nil)
	s.mu.Unlock()
	s.flush()
}

// testText sends Link's test text to the line's own number through the
// Pixel, holding the engine's text slot (release) until the send has an
// answer. It finishes when the text comes back (takeTestText), when sending
// fails, or after testTextWait (remoteTick).
func (s *Slot) testText(cmd *command, texts *Texts, to, body string, release func()) {
	_, err := texts.SendAttempt(context.Background(), string(randomToken()), to, body)
	release()
	if err == nil {
		return
	}
	s.mu.Lock()
	if cmd.view.State == client.GatewayCommandSent {
		s.finishCommand(cmd, client.GatewayOutcomeFailed, nil, nil)
	}
	s.mu.Unlock()
	s.flush()
}

// takeTestText reports whether an incoming text is one of Link's own test
// texts, which never reach the inbox, a push or an event, and finishes the
// open test_text when it is that one. Called with the texts' lock held
// (Texts, then Slot). Never logs the text.
func (s *Slot) takeTestText(body string) bool {
	body = strings.TrimSpace(body)
	s.mu.Lock()
	defer s.mu.Unlock()
	if !slices.ContainsFunc(s.remote.texts, func(t sentText) bool { return t.body == body }) {
		return false
	}
	if cmd := s.remote.cmd; cmd != nil && cmd.view.Kind == client.GatewayCommandTestText && !cmd.view.Finished() && cmd.text == body {
		ms := (s.elapsed() - cmd.issued).Milliseconds()
		s.finishCommand(cmd, client.GatewayOutcomeDelivered, nil, &ms)
	}
	return true
}

// uploadLogs takes the Pixel's diagnostic lines (c.LogsPath), only while
// a send_logs command it has is open. Link keeps the latest in memory.
func (s *Slot) uploadLogs(bearer c.Token, raw []byte, valid bool) (int, []byte) {
	if !valid {
		return 400, nil
	}
	logs, err := c.Decode[c.Logs](raw)
	if err != nil {
		return 400, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		return 503, nil
	}
	if s.phase() != c.Paired || !equal(digest(bearer), s.pair.Credential) || !equal(digest(logs.Binding), s.pair.Binding) {
		return 401, nil
	}
	cmd := s.remote.cmd
	if s.legacy() || cmd == nil || cmd.view.Kind != client.GatewayCommandSendLogs || cmd.view.State != client.GatewayCommandSent {
		return 409, nil
	}
	view := client.GatewayLogs{ReceivedAt: s.now().UTC().Truncate(time.Second), AppVersion: logs.Version,
		Lines: make([]client.GatewayLogLine, 0, len(logs.Lines))}
	for _, line := range logs.Lines {
		view.Lines = append(view.Lines, client.GatewayLogLine{At: time.UnixMilli(line.At).UTC().Truncate(time.Second), Text: line.Text})
	}
	s.remote.logs = &view
	return 202, nil
}

// Logs is GET /v1/gateway/logs.
func (s *Slot) Logs() (client.GatewayLogs, client.ErrorCode) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		return client.GatewayLogs{}, client.ErrGatewayUnavailable
	}
	if s.remote.logs == nil {
		return client.GatewayLogs{}, client.ErrGatewayLogsNone
	}
	return *s.remote.logs, ""
}

// Timing is GET /v1/gateway/timing: the calls the timing log holds, newest
// first, with the figures the Link app shows.
func (s *Slot) Timing() client.GatewayTiming {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := client.GatewayTiming{Calls: []client.GatewayCallTiming{}}
	var audio, jitter []int64
	entries := s.timing.entries
	for i := len(entries) - 1; i >= 0; i-- {
		e := entries[i]
		call := client.GatewayCallTiming{At: e.at.UTC().Truncate(time.Second), Direction: client.DirectionOutbound}
		if e.direction == c.CallDirIn {
			call.Direction = client.DirectionInbound
		}
		lk, px := e.link, e.pixel
		if px != nil && px.RingMs != nil {
			call.RingMs = cloneInt64Ptr(px.RingMs)
		} else if lk != nil && e.direction == c.CallDirIn {
			call.RingMs = cloneInt64Ptr(lk.ARIRingMs)
		}
		if px != nil && px.TwoWayMs != nil {
			v := *px.TwoWayMs
			if e.direction == c.CallDirIn && lk != nil && lk.AnswerToBridgeMs != nil {
				v += *lk.AnswerToBridgeMs // Link's own answer-to-bridge before the Pixel's two-way audio.
			}
			call.AudioMs = &v
			audio = append(audio, v)
		}
		if px != nil && px.Audio != nil {
			j := px.Audio.RTPJitterMs
			gaps := px.Audio.DownOver40 + px.Audio.UpOver40 + px.Audio.WriteOver40 + px.Audio.BridgeOver40
			call.JitterMs, call.Gaps = &j, &gaps
			jitter = append(jitter, j)
		}
		// Calls arrive in the order they ended, near enough; never show one
		// later than the one above it.
		if n := len(out.Calls); n > 0 && call.At.After(out.Calls[n-1].At) {
			call.At = out.Calls[n-1].At
		}
		out.Calls = append(out.Calls, call)
	}
	out.MedianAudioMs, out.MedianJitterMs = median(audio), median(jitter)
	return out
}

func median(values []int64) *int64 {
	if len(values) == 0 {
		return nil
	}
	sorted := slices.Clone(values)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i] < sorted[j] })
	m := sorted[len(sorted)/2]
	if len(sorted)%2 == 0 {
		m = (sorted[len(sorted)/2-1] + m) / 2
	}
	return &m
}
