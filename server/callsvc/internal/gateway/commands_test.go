package gateway

import (
	"context"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/sms"
)

// pollReads polls with the given Link-Gateway-Reads tokens and returns the
// challenge.
func (r *rig) pollReads(tokens ...string) c.Challenge {
	r.Helper()
	listed := map[string]bool{}
	for _, t := range tokens {
		listed[t] = true
	}
	status, body := r.exchangeReads(c.PollPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), true, listed)
	ch, err := c.Decode[c.Challenge](body)
	if status != 200 || err != nil {
		r.Fatalf("poll %d", status)
	}
	return ch
}

// fresh polls with tokens and reports ready, keeping the Pixel online.
func (r *rig) fresh(result *c.CommandResult, tokens ...string) c.Challenge {
	r.Helper()
	ch := r.pollReads(tokens...)
	report := ready(ch)
	report.Command = result
	status, _ := r.exchange(c.ReportPath, r.claim.Credential, wire(report), true)
	if status != 200 {
		r.Fatalf("report %d", status)
	}
	return ch
}

func (r *rig) command(kind client.GatewayCommandKind, want client.ErrorCode) client.GatewayCommand {
	r.Helper()
	view, code := r.Command(client.GatewayCommandRequest{Kind: kind})
	if code != want || code == "" && view.Validate() != nil {
		r.Fatalf("%s: %q, want %q (%+v)", kind, code, want, view)
	}
	return view
}

func (r *rig) last() client.GatewayCommand {
	r.Helper()
	st := r.Status()
	if st.Validate() != nil || st.Commands == nil || st.Commands.Last == nil {
		r.Fatalf("status %+v", st)
	}
	return *st.Commands.Last
}

type heard struct {
	mu    sync.Mutex
	views []client.GatewayCommand
}

func (h *heard) hear(v client.GatewayCommand) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.views = append(h.views, v)
}

func (h *heard) take() []client.GatewayCommand {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := h.views
	h.views = nil
	return out
}

func (r *rig) tick() bool {
	r.mu.Lock()
	finished := r.remoteTick()
	r.mu.Unlock()
	r.flush()
	return finished
}

// TestPixelCommands: a Pixel command waits for a poll that reads it, rides
// in every such challenge until its outcome arrives, and ends with the
// Pixel's outcome, by its ID. One is open at a time; an older Gateway
// (no Reads token) is never offered one, and one not picked up expires.
func TestPixelCommands(t *testing.T) {
	r := newRig(t)
	h := &heard{}
	r.OnCommand(h.hear)
	if _, code := r.Command(client.GatewayCommandRequest{Kind: client.GatewayCommandRestart}); code != client.ErrGatewayNotPaired {
		t.Fatal(code)
	}
	if _, code := r.Command(client.GatewayCommandRequest{Kind: "reboot"}); code != client.ErrInvalidField {
		t.Fatal(code)
	}
	r.pair()
	if st := r.Status(); st.Commands == nil || len(st.Commands.Supported) != 0 || st.Commands.Last != nil || st.Validate() != nil {
		t.Fatalf("%+v", st.Commands)
	}
	r.command(client.GatewayCommandRestart, client.ErrGatewayOffline)
	// An older Gateway reads no command: nothing it can run.
	r.fresh(nil)
	r.command(client.GatewayCommandRestart, client.ErrGatewayCommandUnsupported)
	r.fresh(nil, c.ReadsCommand)
	want := []client.GatewayCommandKind{client.GatewayCommandRestart, client.GatewayCommandCheckUpdate, client.GatewayCommandSendLogs}
	if got := r.Status().Commands.Supported; !slices.Equal(got, want) {
		t.Fatalf("supported %v", got)
	}
	r.command(client.GatewayCommandReconnect, client.ErrGatewayCommandUnsupported)
	r.command(client.GatewayCommandTestCall, client.ErrGatewayCommandUnsupported) // No tester, no voice route.
	r.command(client.GatewayCommandTestText, client.ErrGatewaySMSOff)

	open := r.command(client.GatewayCommandRestart, "")
	if open.State != client.GatewayCommandPending || open.Kind != client.GatewayCommandRestart || len(open.ID) != 16 {
		t.Fatalf("%+v", open)
	}
	r.command(client.GatewayCommandCheckUpdate, client.ErrGatewayBusy)
	if ch := r.pollReads(); ch.Command != nil || r.last().State != client.GatewayCommandPending {
		t.Fatal("offered to a Gateway that doesn't read it")
	}
	ch := r.fresh(nil, c.ReadsChargeLimit, c.ReadsCommand)
	if ch.Command == nil || ch.Command.ID != open.ID || ch.Command.Kind != c.CommandRestart || r.last().State != client.GatewayCommandSent {
		t.Fatalf("challenge %+v", ch.Command)
	}
	// Again in the next challenge; another ID's outcome changes nothing.
	ch = r.fresh(&c.CommandResult{ID: "0123456789abcdef", Outcome: c.OutcomeDone}, c.ReadsCommand)
	if ch.Command == nil || ch.Command.ID != open.ID || r.last().State != client.GatewayCommandSent || len(h.take()) != 0 {
		t.Fatal("foreign outcome")
	}
	r.clock = r.clock.Add(7 * time.Second)
	r.fresh(&c.CommandResult{ID: open.ID, Outcome: c.OutcomeBusy}, c.ReadsCommand)
	got := r.last()
	if got.State != client.GatewayCommandFailed || got.Outcome != client.GatewayOutcomeBusy || got.FinishedAt == nil ||
		!got.FinishedAt.Equal(got.RequestedAt.Add(7*time.Second)) {
		t.Fatalf("%+v", got)
	}
	if views := h.take(); len(views) != 1 || views[0] != got {
		t.Fatalf("hook heard %+v", views)
	}
	if ch := r.pollReads(c.ReadsCommand); ch.Command != nil {
		t.Fatal("finished command offered again")
	}

	// Not picked up within 2 minutes: expired, with no outcome.
	logs := r.command(client.GatewayCommandSendLogs, "")
	r.ticks += commandClaimTTL - time.Second
	if r.tick() {
		t.Fatal("expired early")
	}
	r.ticks += time.Second
	if !r.tick() || r.last().State != client.GatewayCommandExpired || r.last().Outcome != "" || r.last().ID != logs.ID {
		t.Fatalf("%+v", r.last())
	}
	if views := h.take(); len(views) != 1 || views[0].State != client.GatewayCommandExpired {
		t.Fatalf("hook heard %+v", views)
	}

	// Picked up but never answered: no_reply, after 20 minutes for an update check.
	r.fresh(nil, c.ReadsCommand)
	r.command(client.GatewayCommandCheckUpdate, "")
	r.pollReads(c.ReadsCommand)
	r.ticks += commandReplyTTL
	if r.tick() {
		t.Fatal("update check gave up early")
	}
	r.ticks += updateReplyTTL - commandReplyTTL
	if !r.tick() || r.last().State != client.GatewayCommandFailed || r.last().Outcome != client.GatewayOutcomeNoReply {
		t.Fatalf("%+v", r.last())
	}

	// Reconnect needs the root helper: offered while the poll lists it, no_root once it doesn't.
	r.fresh(nil, c.ReadsCommand, c.ReadsReconnect)
	if got := r.Status().Commands.Supported; !slices.Contains(got, client.GatewayCommandReconnect) {
		t.Fatalf("supported %v", got)
	}
	r.command(client.GatewayCommandReconnect, "")
	if ch := r.fresh(nil, c.ReadsCommand, c.ReadsReconnect); ch.Command == nil || ch.Command.Kind != c.CommandReconnect {
		t.Fatal("reconnect not offered")
	}
	if ch := r.pollReads(c.ReadsCommand); ch.Command != nil || r.last().Outcome != client.GatewayOutcomeNoRoot {
		t.Fatalf("%+v", r.last())
	}

	// Removal forgets the command.
	r.fresh(nil, c.ReadsCommand)
	r.command(client.GatewayCommandRestart, "")
	if _, code := r.Remove(); code != "" {
		t.Fatal(code)
	}
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.pair()
	if st := r.Status(); st.Commands == nil || st.Commands.Last != nil {
		t.Fatalf("%+v", st.Commands)
	}
}

// TestLogsUpload: the Pixel uploads its lines only while a send_logs it has
// is open, with the pairing's credential and binding, within its own size
// limit and budget. Link keeps the latest, in whole seconds.
func TestLogsUpload(t *testing.T) {
	r := newRig(t)
	r.pair()
	p := newPixelHTTP(r)
	if _, code := r.Logs(); code != client.ErrGatewayLogsNone {
		t.Fatal(code)
	}
	upload := c.Logs{Binding: r.claim.Binding, Version: "0.15.0", Lines: []c.LogLine{
		{At: 1796936645123, Text: "started trigger=boot before_unlock=no"},
		{At: 1796936646020, Text: "link=paired calls=eligible texts=eligible"},
	}}
	raw := wire(upload)
	p.post(c.LogsPath, raw, 409) // No send_logs open.
	r.fresh(nil, c.ReadsCommand)
	r.command(client.GatewayCommandSendLogs, "")
	p.post(c.LogsPath, raw, 409) // Not picked up yet.
	r.pollReads(c.ReadsCommand)
	foreign := upload
	foreign.Binding = randomToken()
	p.post(c.LogsPath, wire(foreign), 401)
	p.post(c.LogsPath, []byte(strings.Replace(string(raw), "boot", "+31612345678", 1)), 400)
	p.h.logUploads = 0 // Refusals count against the budget too.
	p.post(c.LogsPath, raw, 202)
	logs, code := r.Logs()
	if code != "" || logs.Validate() != nil || logs.AppVersion != "0.15.0" || len(logs.Lines) != 2 ||
		logs.Lines[0].At != time.Unix(1796936645, 0).UTC() || logs.Lines[1].Text != upload.Lines[1].Text {
		t.Fatalf("%+v %q", logs, code)
	}
	// Up to 16 KiB, apart from the 1024-byte limit of the other paths.
	long := upload
	long.Lines = nil
	for len(long.Lines) == 0 || len(wire(long)) < 8*1024 {
		long.Lines = append(long.Lines, c.LogLine{At: 1796936645123, Text: strings.Repeat("a", 150)})
	}
	p.post(c.LogsPath, wire(long), 202)
	if logs, _ := r.Logs(); len(logs.Lines) != len(long.Lines) {
		t.Fatal("long upload")
	}
	// Its own budget: 4 a minute, and the polls keep theirs.
	p.h.logUploads = 2
	p.post(c.LogsPath, raw, 202)
	p.post(c.LogsPath, raw, 202)
	p.post(c.LogsPath, raw, 429)
	newPixelHTTP(r).poll(reads(c.ReadsCommand))
	r.ticks += time.Minute
	p.post(c.LogsPath, raw, 202)
	// The Pixel says how it went; removal drops the lines.
	r.fresh(&c.CommandResult{ID: r.last().ID, Outcome: c.OutcomeDone}, c.ReadsCommand)
	if r.last().State != client.GatewayCommandDone {
		t.Fatalf("%+v", r.last())
	}
	r.Remove()
	if _, code := r.Logs(); code != client.ErrGatewayLogsNone {
		t.Fatal("logs kept after removal")
	}
}

// TestTestText: Link texts the line's own number through the Pixel; the
// text that comes back finishes the command and never reaches the inbox,
// not even late. One that never comes back is not_received.
func TestTestText(t *testing.T) {
	r := newRig(t)
	h := &heard{}
	r.OnCommand(h.hear)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	r.fresh(nil)
	r.command(client.GatewayCommandTestText, client.ErrGatewayNumberUnknown)
	r.SetLineNumber("+31612345678")
	if got := r.Status().Commands.Supported; !slices.Equal(got, []client.GatewayCommandKind{client.GatewayCommandTestText}) {
		t.Fatalf("supported %v", got)
	}
	next := func() c.SMSCommand {
		t.Helper()
		poll := wire(c.Poll{Binding: r.claim.Binding})
		for range 2000 {
			status, body := r.exchange(c.SMSNextPath, r.claim.Credential, poll, true)
			if status == 200 {
				cmd, err := c.Decode[c.SMSCommand](body)
				if err != nil {
					t.Fatal(err)
				}
				r.request(c.SMSResultPath, r.claim.Credential, wire(c.SMSResult{Binding: r.claim.Binding, ID: cmd.ID, Parts: 1,
					Send: sms.AttemptSent, Delivery: c.DeliveryUnknown}), 202)
				return cmd
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatal("no test text")
		return c.SMSCommand{}
	}
	incoming := func(body string) {
		t.Helper()
		m := c.SMSIncoming{Binding: r.claim.Binding, ID: randomToken(), Received: r.clock.UnixMilli(),
			Sender: c.EncodeSMSData("+31612345678"), Body: c.EncodeSMSData(body)}
		r.request(c.SMSIncomingPath, r.claim.Credential, wire(m), 202)
		r.request(c.SMSIncomingPath, r.claim.Credential, wire(m), 202) // A resend.
	}
	view := r.command(client.GatewayCommandTestText, "")
	if view.State != client.GatewayCommandSent {
		t.Fatalf("%+v", view)
	}
	r.command(client.GatewayCommandTestText, client.ErrGatewayBusy)
	cmd := next()
	to, _ := cmd.To.Text()
	body, _ := cmd.Body.Text()
	if to != "+31612345678" || !strings.HasPrefix(body, "Link test ") || len(body) != len("Link test ")+6 {
		t.Fatal("test text")
	}
	r.ticks += 1500 * time.Millisecond
	incoming(body)
	got := r.last()
	if got.State != client.GatewayCommandDone || got.Outcome != client.GatewayOutcomeDelivered || got.RoundTripMs == nil || *got.RoundTripMs != 1500 {
		t.Fatalf("%+v", got)
	}
	if views := h.take(); len(views) != 1 || views[0] != got {
		t.Fatalf("hook heard %+v", views)
	}
	// Late, as a separate message: still kept out. Anyone else's text arrives.
	incoming(" " + body + "\n")
	incoming("Hello")
	rows, err := p.ListMessages(context.Background())
	if err != nil || len(rows) != 1 || rows[0].Body != "Hello" {
		t.Fatalf("inbox %d", len(rows))
	}
	// Not back within 3 minutes.
	r.fresh(nil)
	r.command(client.GatewayCommandTestText, "")
	next()
	r.ticks += testTextWait
	if !r.tick() || r.last().Outcome != client.GatewayOutcomeNotReceived || r.last().State != client.GatewayCommandFailed {
		t.Fatalf("%+v", r.last())
	}
	// Forgotten after an hour: the same words are then an ordinary text.
	r.ticks += testTextMemory
	r.tick()
	r.fresh(nil)
	incoming(body)
	if rows, _ := p.ListMessages(context.Background()); len(rows) != 2 {
		t.Fatal("kept out forever")
	}
}

type fakeTester struct {
	busy   bool
	refuse bool
	result TestCallResult
	ran    chan context.Context
	asked  func() // Runs inside LineBusy, TestCall and TestText, before they answer.
	// textBusy refuses TestText, as while the engine sends a text;
	// releases counts the test texts that gave the slot back.
	textBusy bool
	releases atomic.Int32
}

func (f *fakeTester) TestText() (func(), bool) {
	if f.asked != nil {
		f.asked()
	}
	if f.textBusy {
		return nil, false
	}
	var once sync.Once
	return func() { once.Do(func() { f.releases.Add(1) }) }, true
}

func (f *fakeTester) LineBusy() bool {
	if f.asked != nil {
		f.asked()
	}
	return f.busy
}

func (f *fakeTester) TestCall() (func(context.Context) TestCallResult, bool) {
	if f.asked != nil {
		f.asked()
	}
	if f.refuse {
		return nil, false
	}
	return func(ctx context.Context) TestCallResult {
		f.ran <- ctx
		return f.result
	}, true
}

// TestTestCall: the engine runs the test call; its result finishes the
// command, and a busy line refuses it and restart.
func TestTestCall(t *testing.T) {
	r := newRig(t)
	h := &heard{}
	r.OnCommand(h.hear)
	r.voiced(&asterisk{})
	r.pair()
	r.admin("calls on")
	r.sip = true
	r.fresh(nil, c.ReadsCommand)
	r.command(client.GatewayCommandTestCall, client.ErrGatewayCommandUnsupported)
	tester := &fakeTester{ran: make(chan context.Context, 1), result: TestCallResult{Outcome: client.GatewayOutcomeAnswered, AnswerMs: 2100}}
	r.SetTester(tester)
	if got := r.Status().Commands.Supported; !slices.Contains(got, client.GatewayCommandTestCall) {
		t.Fatalf("supported %v", got)
	}
	tester.busy, tester.refuse = true, true
	r.command(client.GatewayCommandRestart, client.ErrGatewayBusy)
	r.command(client.GatewayCommandReconnect, client.ErrGatewayCommandUnsupported)
	r.command(client.GatewayCommandTestCall, client.ErrGatewayBusy)
	if r.Status().Commands.Last != nil {
		t.Fatal("a refused command stayed")
	}
	tester.busy, tester.refuse = false, false
	view := r.command(client.GatewayCommandTestCall, "")
	if view.State != client.GatewayCommandSent {
		t.Fatalf("%+v", view)
	}
	<-tester.ran
	var views []client.GatewayCommand
	for deadline := time.Now().Add(2 * time.Second); len(views) == 0 && time.Now().Before(deadline); {
		time.Sleep(time.Millisecond)
		views = h.take()
	}
	if len(views) != 1 || views[0].Outcome != client.GatewayOutcomeAnswered || views[0].AnswerMs == nil || *views[0].AnswerMs != 2100 ||
		views[0].Validate() != nil {
		t.Fatalf("%+v", views)
	}
	// No answer, and calls off.
	r.fresh(nil, c.ReadsCommand)
	tester.result = TestCallResult{Outcome: client.GatewayOutcomeNoAnswer, AnswerMs: 5}
	r.command(client.GatewayCommandTestCall, "")
	<-tester.ran
	for r.last().State == client.GatewayCommandSent {
		time.Sleep(time.Millisecond)
	}
	if got := r.last(); got.Outcome != client.GatewayOutcomeNoAnswer || got.AnswerMs != nil {
		t.Fatalf("%+v", got)
	}
	r.admin("calls off")
	r.fresh(nil, c.ReadsCommand)
	r.command(client.GatewayCommandTestCall, client.ErrGatewayCallsOff)
}

// TestTimingView: the timing log's calls, newest first, with the figures
// the Link app shows and their medians.
func TestTimingView(t *testing.T) {
	r := newRig(t)
	if got := r.Timing(); got.Calls == nil || len(got.Calls) != 0 || got.MedianAudioMs != nil || got.Validate() != nil {
		t.Fatalf("%+v", got)
	}
	i64 := func(v int64) *int64 { return &v }
	base := time.Date(2033, 5, 18, 3, 0, 0, 0, time.UTC)
	r.mu.Lock()
	r.timing.entries = []*timingEntry{
		{at: base, direction: c.CallDirIn, link: &LinkCallTiming{ARIRingMs: i64(700), AnswerToBridgeMs: i64(300)},
			pixel: &c.CallReport{RingMs: i64(800), TwoWayMs: i64(1100), Audio: &c.CallAudioReport{RTPJitterMs: 12, DownOver40: 1, BridgeOver40: 2}}},
		{at: base.Add(time.Minute), direction: c.CallDirOut, pixel: &c.CallReport{TwoWayMs: i64(900), Audio: &c.CallAudioReport{RTPJitterMs: 8}}},
		{at: base.Add(2 * time.Minute), direction: c.CallDirIn, link: &LinkCallTiming{ARIRingMs: i64(650)}},
	}
	r.mu.Unlock()
	got := r.Timing()
	if got.Validate() != nil || len(got.Calls) != 3 || got.Calls[0].Direction != client.DirectionInbound || *got.Calls[0].RingMs != 650 ||
		got.Calls[0].AudioMs != nil || got.Calls[1].Direction != client.DirectionOutbound || *got.Calls[1].AudioMs != 900 ||
		*got.Calls[2].RingMs != 800 || *got.Calls[2].AudioMs != 1400 || *got.Calls[2].JitterMs != 12 || *got.Calls[2].Gaps != 3 ||
		*got.MedianAudioMs != 1150 || *got.MedianJitterMs != 10 {
		t.Fatalf("%+v", got)
	}
}

// TestRefusedCommandNeverReachesThePixel: while Link asks the engine
// whether the line is free, a poll doesn't see the new command, so one
// refused as busy is never sent; an accepted one rides in the next poll.
func TestRefusedCommandNeverReachesThePixel(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.fresh(nil, c.ReadsCommand)
	tester := &fakeTester{busy: true}
	r.SetTester(tester)
	var during []*c.Command
	tester.asked = func() {
		during = append(during, r.pollReads(c.ReadsCommand).Command)
		if st := r.Status(); st.Commands == nil || st.Commands.Last != nil {
			t.Errorf("the opening command shows: %+v", st.Commands)
		}
		// Another request meanwhile is busy: one command at a time.
		if _, code := r.Command(client.GatewayCommandRequest{Kind: client.GatewayCommandSendLogs}); code != client.ErrGatewayBusy {
			t.Errorf("a second command while one opens: %q", code)
		}
	}
	r.command(client.GatewayCommandRestart, client.ErrGatewayBusy)
	if len(during) != 1 || during[0] != nil {
		t.Fatalf("a poll during the busy check carried %+v", during)
	}
	if ch := r.pollReads(c.ReadsCommand); ch.Command != nil {
		t.Fatalf("the refused command was sent: %+v", ch.Command)
	}
	if r.Status().Commands.Last != nil {
		t.Fatal("a refused command stayed")
	}
	tester.busy, during = false, nil
	view := r.command(client.GatewayCommandRestart, "")
	if len(during) != 1 || during[0] != nil {
		t.Fatalf("a poll during the check carried %+v", during)
	}
	if ch := r.pollReads(c.ReadsCommand); ch.Command == nil || ch.Command.ID != view.ID {
		t.Fatalf("the accepted command was not sent: %+v", ch.Command)
	}
}

// TestTestTextBesideARealText: a test text never shares the Gateway's
// journal with a real one. It is refused as busy while the engine sends a
// text or the journal has one out, and it holds the engine's text slot
// until its own send has an answer.
func TestTestTextBesideARealText(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	p := r.texts()
	r.fresh(nil)
	r.SetLineNumber("+31612345678")
	tester := &fakeTester{}
	r.SetTester(tester)
	answer := func() c.SMSCommand {
		t.Helper()
		poll := wire(c.Poll{Binding: r.claim.Binding})
		for range 2000 {
			status, body := r.exchange(c.SMSNextPath, r.claim.Credential, poll, true)
			if status == 200 {
				cmd, err := c.Decode[c.SMSCommand](body)
				if err != nil {
					t.Fatal(err)
				}
				r.request(c.SMSResultPath, r.claim.Credential, wire(c.SMSResult{Binding: r.claim.Binding, ID: cmd.ID, Parts: 1,
					Send: sms.AttemptSent, Delivery: c.DeliveryUnknown}), 202)
				return cmd
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatal("nothing to send")
		return c.SMSCommand{}
	}

	// The engine sends a text: its slot is taken.
	tester.textBusy = true
	r.command(client.GatewayCommandTestText, client.ErrGatewayBusy)
	tester.textBusy = false

	// A real text is out to the Pixel: the journal is busy.
	id := string(randomToken())
	sent := make(chan error, 1)
	go func() {
		_, err := p.SendAttempt(context.Background(), id, "+31687654321", "Hello")
		sent <- err
	}()
	for deadline := time.Now().Add(2 * time.Second); !p.sending(); time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("the real text never went out")
		}
	}
	r.command(client.GatewayCommandTestText, client.ErrGatewayBusy)
	if got := tester.releases.Load(); got != 1 {
		t.Fatalf("a refused test text kept the slot: %d releases", got)
	}
	if cmd := answer(); string(cmd.ID) != id {
		t.Fatal("the Pixel got another text than the real one")
	}
	if err := <-sent; err != nil {
		t.Fatalf("the real text: %v", err)
	}
	if st, err := p.LookupAttempt(context.Background(), id); err != nil || st != sms.AttemptSent {
		t.Fatalf("the real text is %s (%v)", st, err)
	}

	// Free again: the test text holds the slot until its send has an answer.
	r.command(client.GatewayCommandTestText, "")
	if got := tester.releases.Load(); got != 1 {
		t.Fatalf("released before the send: %d", got)
	}
	answer()
	for deadline := time.Now().Add(2 * time.Second); tester.releases.Load() != 2; time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("the test text kept the engine's text slot")
		}
	}
}
