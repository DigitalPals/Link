package gateway

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

type missedRig struct {
	*rig
	logs    bytes.Buffer
	mu      sync.Mutex
	notices []client.GatewayChange
	at      []time.Time
}

func newMissedRig(t *testing.T) *missedRig {
	m := &missedRig{rig: newRig(t)}
	m.mu.Lock()
	m.missed.log = slog.New(slog.NewJSONHandler(&m.logs, nil))
	m.mu.Unlock()
	m.Notify(func(change client.GatewayChange, at time.Time) {
		m.mu.Lock()
		defer m.mu.Unlock()
		m.notices = append(m.notices, change)
		m.at = append(m.at, at)
	})
	m.pair()
	m.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)})
	m.take() // paired, calls_on
	return m
}

func (m *missedRig) take() []client.GatewayChange {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := m.notices
	m.notices, m.at = nil, nil
	return out
}

// send answers a fresh challenge with a ready report carrying missed.
func (m *missedRig) send(missed c.Missed) {
	m.Helper()
	report := ready(m.poll(200))
	report.Missed = &missed
	m.request(c.ReportPath, m.claim.Credential, wire(report), 200)
}

// lines returns the "gateway call not forwarded" log lines.
func (m *missedRig) lines() []map[string]any {
	m.Helper()
	var out []map[string]any
	for _, line := range strings.Split(strings.TrimSpace(m.logs.String()), "\n") {
		if line == "" {
			continue
		}
		var v map[string]any
		if err := json.Unmarshal([]byte(line), &v); err != nil {
			m.Fatal(err)
		}
		if v["msg"] == "gateway call not forwarded" {
			out = append(out, v)
		}
	}
	return out
}

// A missed call is logged once and announced once, also when the Gateway
// sends it again because Link's 200 was lost. A call answered or declined
// on the Pixel is only logged.
func TestMissedCallReported(t *testing.T) {
	m := newMissedRig(t)
	m.ticks = time.Hour
	call := c.Missed{Seq: 3, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 24_300, AgoMs: 5_200}
	m.send(call)
	if got := m.take(); len(got) != 1 || got[0] != client.GatewayChangeCallMissed {
		t.Fatalf("notices %v", got)
	}
	lines := m.lines()
	if len(lines) != 1 || lines[0]["level"] != "INFO" || lines[0]["end"] != "missed" || lines[0]["reason"] != "not_admitted" ||
		lines[0]["ring_ms"] != float64(24_300) || len(lines[0]) != 6 {
		t.Fatalf("log %v", lines)
	}

	// Resent 20 s later (the 200 was lost): agoMs grew by as much.
	m.ticks += 20 * time.Second
	m.clock = m.clock.Add(20 * time.Second)
	again := call
	again.AgoMs += 20_000
	m.send(again)
	// And once more, half an hour later.
	m.ticks += 30 * time.Minute
	again.AgoMs += 30 * 60_000
	m.send(again)
	if got := m.take(); len(got) != 0 {
		t.Fatalf("resend announced: %v", got)
	}
	if len(m.lines()) != 1 {
		t.Fatal("resend logged")
	}

	// The next call, answered on the Pixel: logged, never announced.
	m.ticks += time.Minute
	m.send(c.Missed{Seq: 4, End: c.MissedEndAnswered, Reason: "not_admitted", RingMs: 3_000, AgoMs: 100})
	m.send(c.Missed{Seq: 5, End: c.MissedEndDeclined, Reason: "calls_off", RingMs: 2_000, AgoMs: 50})
	if got := m.take(); len(got) != 0 {
		t.Fatalf("answered or declined announced: %v", got)
	}
	if lines := m.lines(); len(lines) != 3 || lines[1]["end"] != "answered" || lines[2]["end"] != "declined" || lines[2]["reason"] != "calls_off" {
		t.Fatalf("log %v", lines)
	}

	// A restarted Gateway counts from 1 again: an equal seq with a
	// different end time is a new call, even with the same fields.
	m.ticks += time.Minute
	first := c.Missed{Seq: 1, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 24_300, AgoMs: 1_000}
	m.send(first)
	m.ticks += 2 * time.Minute
	m.send(first) // Same agoMs, two minutes later: another call.
	if got := m.take(); len(got) != 2 {
		t.Fatalf("restart notices %v", got)
	}
	// Different fields under one seq and end time are different calls too.
	m.ticks += time.Minute
	m.send(c.Missed{Seq: 1, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 9_000, AgoMs: 1_000})
	if got := m.take(); len(got) != 1 {
		t.Fatalf("other ring time %v", got)
	}
	// The notice is dated when Link learnt of the call.
	m.send(c.Missed{Seq: 2, End: c.MissedEndMissed, Reason: "busy", RingMs: 1, AgoMs: 3_600_000})
	m.mu.Lock()
	at := m.at
	m.mu.Unlock()
	if len(at) != 1 || !at[0].Equal(m.clock) {
		t.Fatalf("dated %v, want %v", at, m.clock)
	}
	m.take()

	// Nothing of it reaches the log beyond the fixed words and numbers.
	if s := m.logs.String(); strings.Contains(s, "seq") || strings.Contains(s, "ago") {
		t.Fatalf("log holds more: %s", s)
	}
}

// With Gateway calls off in Link, a call that rang out on the Pixel is
// only logged: no activity event and no push, as no phone was meant to
// ring. Turned on again, the next one is announced.
func TestMissedCallWhileCallsOff(t *testing.T) {
	m := newMissedRig(t)
	m.ticks = time.Hour
	if _, code := m.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(false)}); code != "" {
		t.Fatalf("calls off: %s", code)
	}
	m.take() // calls_off
	m.send(c.Missed{Seq: 1, End: c.MissedEndMissed, Reason: "no_endpoint", RingMs: 20_000, AgoMs: 1_000})
	if got := m.take(); len(got) != 0 {
		t.Fatalf("announced while calls are off: %v", got)
	}
	if lines := m.lines(); len(lines) != 1 || lines[0]["end"] != "missed" || lines[0]["reason"] != "no_endpoint" {
		t.Fatalf("log %v", lines)
	}

	if _, code := m.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)}); code != "" {
		t.Fatalf("calls on: %s", code)
	}
	m.take() // calls_on
	m.ticks += time.Minute
	m.send(c.Missed{Seq: 2, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 20_000, AgoMs: 1_000})
	if got := m.take(); len(got) != 1 || got[0] != client.GatewayChangeCallMissed {
		t.Fatalf("notices %v", got)
	}
}

// Only a call Link would have sent through the Pixel is announced. With
// the Gateway paired for texts alone (no voice route chosen), or with a
// pairing from the retired trial, a call that rang out is only logged.
func TestMissedCallWithoutTheGatewayVoiceRoute(t *testing.T) {
	for _, tc := range []struct {
		name  string
		apply func(s *Slot)
	}{
		{"sms only", func(s *Slot) { s.contact = nil }},
		{"legacy trial", func(s *Slot) { s.pair.Supervised = true }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m := newMissedRig(t)
			m.ticks = time.Hour
			m.rig.Slot.mu.Lock()
			if !m.rig.Slot.pair.Enabled.Calls {
				m.rig.Slot.mu.Unlock()
				t.Fatal("calls switch off")
			}
			tc.apply(m.rig.Slot)
			m.rig.Slot.mu.Unlock()
			m.send(c.Missed{Seq: 1, End: c.MissedEndMissed, Reason: "no_endpoint", RingMs: 20_000, AgoMs: 1_000})
			if got := m.take(); len(got) != 0 {
				t.Fatalf("announced without the voice route: %v", got)
			}
			if lines := m.lines(); len(lines) != 1 || lines[0]["end"] != "missed" || lines[0]["reason"] != "no_endpoint" {
				t.Fatalf("log %v", lines)
			}
		})
	}
}

// Link forgets a call after the Gateway would have dropped it, and a new
// pairing starts with nothing remembered.
func TestMissedCallMemory(t *testing.T) {
	m := newMissedRig(t)
	call := c.Missed{Seq: 7, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 20_000, AgoMs: 0}
	m.send(call)
	m.mu.Lock()
	if len(m.missed.calls) != 1 {
		t.Fatal("not remembered")
	}
	m.mu.Unlock()
	// Past an hour and the tolerance, a later report forgets it.
	m.ticks += missedKeep + time.Second
	m.send(c.Missed{Seq: 8, End: c.MissedEndAnswered, Reason: "not_admitted", RingMs: 1, AgoMs: 0})
	m.mu.Lock()
	if len(m.missed.calls) != 1 || m.missed.calls[0].entry.Seq != 8 {
		t.Fatalf("kept %+v", m.missed.calls)
	}
	m.mu.Unlock()
	m.take()

	// At most missedHistory calls are kept.
	for i := 0; i < missedHistory+5; i++ {
		m.ticks += time.Second
		m.send(c.Missed{Seq: int64(100 + i), End: c.MissedEndDeclined, Reason: "x", RingMs: 1, AgoMs: 0})
	}
	m.mu.Lock()
	if len(m.missed.calls) != missedHistory {
		t.Fatalf("kept %d", len(m.missed.calls))
	}
	m.mu.Unlock()

	// The same call reported to a new pairing is news to it.
	m.Remove()
	m.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	m.pair()
	m.SetSwitches(client.GatewaySwitchesRequest{Calls: ptr(true)})
	m.mu.Lock()
	if len(m.missed.calls) != 0 {
		t.Fatal("a new pairing remembers the old one's calls")
	}
	m.mu.Unlock()
	m.take()
	m.send(call)
	if got := m.take(); len(got) != 1 || got[0] != client.GatewayChangeCallMissed {
		t.Fatalf("new pairing notices %v", got)
	}
}

// Link keeps a call as long as any resend could still match it: one the
// Gateway sends at its last moment (agoMs at c.MaxMissedAgoMs), with
// both reports' round trips slow and their estimates at the far ends of
// the tolerance, is the same call.
func TestMissedCallKeptForTheSlowestResend(t *testing.T) {
	var l missedLog
	call := c.Missed{Seq: 1, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 20_000}
	// Both reports took 20 s, so each end is known within 10 s.
	half := 10 * time.Second
	first := 10 * time.Hour
	if l.seen(call, first, half, first+half) {
		t.Fatal("a new call was known")
	}
	again := call
	again.AgoMs = c.MaxMissedAgoMs
	end := first + missedTolerance + 2*half
	now := end + half + time.Duration(c.MaxMissedAgoMs)*time.Millisecond
	if !l.seen(again, end, half, now) {
		t.Fatal("the slowest resend counted as a new call")
	}
	// Beyond that, the next report forgets it.
	other := call
	other.Seq = 2
	if l.seen(other, first+missedKeep+half+time.Second, 0, first+missedKeep+half+time.Second) ||
		len(l.calls) != 1 || l.calls[0].entry.Seq != 2 {
		t.Fatalf("kept %+v", l.calls)
	}
}

// A malformed missed entry fails the whole report with 400, like any
// malformed report, and announces nothing.
func TestMissedCallRefused(t *testing.T) {
	m := newMissedRig(t)
	report := ready(m.poll(200))
	raw := strings.TrimSuffix(string(wire(report)), "}") + `,"missed":{"seq":0,"end":"missed","reason":"not_admitted","ringMs":1,"agoMs":1}}`
	m.request(c.ReportPath, m.claim.Credential, []byte(raw), 400)
	report = ready(m.poll(200))
	raw = strings.TrimSuffix(string(wire(report)), "}") + `,"missed":{"seq":1,"end":"missed","reason":"+31612345678","ringMs":1,"agoMs":1}}`
	m.request(c.ReportPath, m.claim.Credential, []byte(raw), 400)
	if got := m.take(); len(got) != 0 || len(m.lines()) != 0 {
		t.Fatalf("refused report announced %v", got)
	}
}

// A report with a suspected spam label and a missed call, in that order,
// hands the label on and tells the missed call, each as on its own.
func TestMissedCallBesideASpamLabel(t *testing.T) {
	m := newMissedRig(t)
	m.ticks = time.Hour
	got := make(chan string, 1)
	m.OnSpam(func(id string) { got <- id })
	report := ready(m.poll(200))
	report.Spam = &c.Spam{SIPCallID: spamCallID}
	report.Missed = &c.Missed{Seq: 7, End: c.MissedEndMissed, Reason: "not_admitted", RingMs: 9_000, AgoMs: 300}
	raw := string(wire(report))
	if i, j := strings.Index(raw, `"spam":`), strings.Index(raw, `"missed":`); i < 0 || j < i {
		t.Fatalf("order: %s", raw)
	}
	m.request(c.ReportPath, m.claim.Credential, []byte(raw), 200)
	select {
	case id := <-got:
		if id != spamCallID {
			t.Fatalf("label %q", id)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no label reached the hook")
	}
	if notices := m.take(); len(notices) != 1 || notices[0] != client.GatewayChangeCallMissed {
		t.Fatalf("notices %v", notices)
	}
	if len(m.lines()) != 1 {
		t.Fatal("missed call not logged")
	}
}
