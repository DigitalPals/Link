package gateway

import (
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const spamCallID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"

// TestSpamLabelReachesTheEngine: the poll's answer lists spam; a report
// with a label is answered 200 whatever it names, and the label goes to
// the OnSpam hook once, on a goroutine of its own, so a slow hook never
// holds the answer. The slot keeps no Call-ID, and the label never changes
// the routes. A refused report hands nothing on.
func TestSpamLabelReachesTheEngine(t *testing.T) {
	r := newRig(t)
	r.pair()
	p := newPixelHTTP(r)
	got := make(chan string, 8)
	r.OnSpam(func(id string) { got <- id })
	// reportRaw answers a fresh challenge with a ready report carrying
	// spam; callID, when set, replaces its Call-ID on the wire.
	reportRaw := func(spam *c.Spam, callID string, want int) {
		t.Helper()
		rec := p.post(c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 200)
		if accepts := rec.Header().Get(c.AcceptsHeader); !strings.Contains(accepts+",", ","+c.AcceptsSpam+",") {
			t.Fatalf("accepts %q", accepts)
		}
		ch, err := c.Decode[c.Challenge](rec.Body.Bytes())
		if err != nil {
			t.Fatal(err)
		}
		rep := ready(ch)
		rep.Spam = spam
		raw := string(wire(rep))
		if callID != "" {
			raw = strings.Replace(raw, spam.SIPCallID, callID, 1)
		}
		r.ticks += time.Second
		p.post(c.ReportPath, []byte(raw), want)
	}
	report := func(spam *c.Spam, want int) {
		t.Helper()
		reportRaw(spam, "", want)
	}
	label := func() string {
		t.Helper()
		select {
		case id := <-got:
			return id
		case <-time.After(2 * time.Second):
			t.Fatal("no label reached the hook")
		}
		return ""
	}
	none := func() {
		t.Helper()
		select {
		case id := <-got:
			t.Fatalf("unexpected label %q", id)
		case <-time.After(50 * time.Millisecond):
		}
	}

	report(nil, 200)
	routes := r.Routes()
	none()
	report(&c.Spam{SIPCallID: spamCallID}, 200)
	if id := label(); id != spamCallID {
		t.Fatalf("label %q", id)
	}
	r.mu.Lock()
	kept := r.live.report != nil && r.live.report.Spam != nil
	r.mu.Unlock()
	if kept || r.Routes() != routes {
		t.Fatal("the slot kept the Call-ID or the label changed the routes")
	}
	// A Call-ID that names no call is answered the same; the engine decides.
	report(&c.Spam{SIPCallID: "00000000-0000-4000-8000-000000000000"}, 200)
	if id := label(); id != "00000000-0000-4000-8000-000000000000" {
		t.Fatalf("label %q", id)
	}

	// A malformed label is a malformed report: 400 and nothing handed on.
	reportRaw(&c.Spam{SIPCallID: spamCallID}, strings.ToUpper(spamCallID), 400)
	none()
	// A stale report (its challenge was replaced) is 409: nothing either.
	stale := ready(r.poll(200))
	stale.Spam = &c.Spam{SIPCallID: spamCallID}
	r.poll(200)
	r.request(c.ReportPath, r.claim.Credential, wire(stale), 409)
	none()

	// A hook that takes its time never holds the answer.
	block := make(chan struct{})
	defer close(block)
	r.OnSpam(func(id string) { <-block; got <- id })
	answered := make(chan struct{})
	go func() {
		defer close(answered)
		report(&c.Spam{SIPCallID: spamCallID}, 200)
	}()
	select {
	case <-answered:
	case <-time.After(2 * time.Second):
		t.Fatal("the report's answer waited for the hook")
	}

	// Without a hook the label is dropped and the report answered as always.
	r.OnSpam(nil)
	report(&c.Spam{SIPCallID: spamCallID}, 200)
}

// TestSpamLabelBesideAFinishedCommand: a report that carries a label and
// the outcome of the open command hands the label on first. The command's
// hook (the engine's, which takes its lock) may take its time: the label
// never waits for it.
func TestSpamLabelBesideAFinishedCommand(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.fresh(nil, c.ReadsCommand)
	release := make(chan struct{})
	commands := make(chan client.GatewayCommand, 1)
	r.OnCommand(func(v client.GatewayCommand) {
		<-release
		commands <- v
	})
	labels := make(chan string, 1)
	r.OnSpam(func(id string) { labels <- id })
	open := r.command(client.GatewayCommandRestart, "")
	if ch := r.fresh(nil, c.ReadsCommand); ch.Command == nil || ch.Command.ID != open.ID {
		t.Fatalf("challenge %+v", ch.Command)
	}

	answered := make(chan int, 1)
	go func() {
		ch := r.pollReads(c.ReadsCommand)
		report := ready(ch)
		report.Command = &c.CommandResult{ID: open.ID, Outcome: c.OutcomeDone}
		report.Spam = &c.Spam{SIPCallID: spamCallID}
		status, _ := r.exchange(c.ReportPath, r.claim.Credential, wire(report), true)
		answered <- status
	}()
	select {
	case id := <-labels:
		if id != spamCallID {
			t.Fatalf("label %q", id)
		}
	case <-time.After(2 * time.Second):
		close(release)
		t.Fatal("the label waited for the finished command's hook")
	}
	close(release)
	if v := <-commands; v.ID != open.ID || v.State != client.GatewayCommandDone {
		t.Fatalf("command %+v", v)
	}
	if status := <-answered; status != 200 {
		t.Fatalf("report %d", status)
	}
}
