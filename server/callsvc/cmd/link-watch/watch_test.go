package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

var (
	th    = Thresholds{FailAfter: 3, RecoverAfter: 2}
	t0    = time.Date(2026, 12, 12, 21, 0, 0, 0, time.UTC)
	up    = Observation{VerdictUp, ReasonOK}
	down  = Observation{VerdictDown, ReasonUnreachable}
	degr  = Observation{VerdictDegraded, `reports status "degraded"`}
	minut = time.Minute
)

// feed runs observations one minute apart and returns the state after each.
func feed(st State, start time.Time, obs ...Observation) (State, []State) {
	var all []State
	for i, o := range obs {
		st = Observe(st, o, start.Add(time.Duration(i)*minut), th)
		all = append(all, st)
	}
	return st, all
}

func TestDebounceDown(t *testing.T) {
	_, steps := feed(State{}, t0, down, down, down)
	for i, st := range steps[:2] {
		if st.Target != VerdictUp || Due(st, t0.Add(time.Duration(i)*minut)) {
			t.Fatalf("step %d alarmed early: %+v", i, st)
		}
	}
	st := steps[2]
	if st.Target != VerdictDown || !Due(st, t0.Add(2*minut)) {
		t.Fatalf("no alarm after 3 failures: %+v", st)
	}
	if !st.TargetSince.Equal(t0) || !st.OutageStart.Equal(t0) {
		t.Fatalf("since = %v, outage = %v; want first failure", st.TargetSince, st.OutageStart)
	}
}

func TestFreshStartWhileUpSendsNothing(t *testing.T) {
	st, _ := feed(State{}, t0, up, up, up)
	if st.Target != VerdictUp || st.Announced != VerdictUp || Due(st, t0.Add(3*minut)) {
		t.Fatalf("fresh start sent something: %+v", st)
	}
}

func TestFlappingNeverAlarms(t *testing.T) {
	st := State{}
	for i := range 20 {
		o := up
		if i%3 != 2 {
			o = down // down, down, up, down, down, up …
		}
		st = Observe(st, o, t0.Add(time.Duration(i)*minut), th)
		if Due(st, t0.Add(time.Duration(i)*minut)) {
			t.Fatalf("flapping alarmed at %d: %+v", i, st)
		}
	}
}

func TestMixedDownAndDegradedAlarm(t *testing.T) {
	st, _ := feed(State{}, t0, down, degr, down)
	if st.Target != VerdictDown {
		t.Fatalf("mixed failures did not alarm: %+v", st)
	}
	st, _ = feed(State{}, t0, degr, down, degr)
	if st.Target != VerdictDegraded {
		t.Fatalf("target = %s, want the latest verdict", st.Target)
	}
}

func TestNoRepeatAlarmAndOneRecovery(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	st = Delivered(st)
	now := t0.Add(3 * minut)
	for i := range 100 {
		st = Observe(st, down, now, th)
		if Due(st, now) {
			t.Fatalf("repeated alarm at check %d", i)
		}
		now = now.Add(minut)
	}
	st = Observe(st, up, now, th)
	if Due(st, now) {
		t.Fatal("recovered after one good check")
	}
	st = Observe(st, up, now.Add(minut), th)
	if st.Target != VerdictUp || !Due(st, now.Add(minut)) {
		t.Fatalf("no recovery after two good checks: %+v", st)
	}
	m := BuildMessage(st, "Link", time.UTC)
	if m.Event != "recovered" || !strings.Contains(m.Body, "lasted about 1h43m") || !strings.Contains(m.Body, "2026-12-12 21:00 UTC") {
		t.Fatalf("recovery message: %+v", m)
	}
	st = Delivered(st)
	if Due(Observe(st, up, now.Add(2*minut), th), now.Add(2*minut)) {
		t.Fatal("recovery sent twice")
	}
}

func TestSwitchBetweenDownAndDegraded(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	st = Delivered(st)
	st, _ = feed(st, t0.Add(3*minut), degr, degr)
	if st.Target != VerdictDown {
		t.Fatalf("switched before a full streak: %+v", st)
	}
	st = Observe(st, degr, t0.Add(5*minut), th)
	if st.Target != VerdictDegraded || !Due(st, t0.Add(5*minut)) || !st.TargetSince.Equal(t0.Add(3*minut)) {
		t.Fatalf("no switch to degraded: %+v", st)
	}
	if m := BuildMessage(st, "Link", time.UTC); m.Event != "degraded" {
		t.Fatalf("event %s", m.Event)
	}
	// One good check in the middle doesn't reset the outage.
	st = Delivered(st)
	st, _ = feed(st, t0.Add(6*minut), up, degr)
	if st.Target != VerdictDegraded || Due(st, t0.Add(7*minut)) {
		t.Fatalf("blip changed the settled state: %+v", st)
	}
}

func TestDeliveryRetryWithBackoff(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	now := t0.Add(2 * minut)
	var waits []time.Duration
	for range 7 {
		if !Due(st, now) {
			t.Fatalf("not due at %v: %+v", now, st)
		}
		st = Failed(st, now)
		waits = append(waits, st.RetryAt.Sub(now))
		if Due(st, now.Add(time.Second)) {
			t.Fatal("retried before the backoff")
		}
		// Checks keep coming every minute while the message waits.
		for n := now.Add(minut); n.Before(st.RetryAt); n = n.Add(minut) {
			st = Observe(st, down, n, th)
			if Due(st, n) {
				t.Fatalf("due during backoff at %v", n)
			}
		}
		now = st.RetryAt
		st = Observe(st, down, now, th)
	}
	want := []time.Duration{1, 2, 4, 8, 16, 30, 30}
	for i, w := range want {
		if waits[i] != w*minut {
			t.Fatalf("backoff %v, want minutes %v", waits, want)
		}
	}
	st = Delivered(st)
	if st.Announced != VerdictDown || st.Failures != 0 || Due(st, now) {
		t.Fatalf("after delivery: %+v", st)
	}
}

func TestUndeliveredAlarmDroppedWhenBackUp(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	st = Failed(st, t0.Add(2*minut))
	st, _ = feed(st, t0.Add(3*minut), up, up)
	if st.Target != VerdictUp || Due(st, t0.Add(10*minut)) || st.Failures != 0 || st.PendingFor != "" {
		t.Fatalf("stale alarm kept: %+v", st)
	}
}

func TestNewTargetResetsBackoff(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	st = Delivered(st)
	st, _ = feed(st, t0.Add(3*minut), up, up)
	now := t0.Add(4 * minut)
	for range 4 {
		st = Failed(st, now)
	}
	// Down again before "back" got through: nothing to say any more.
	st, _ = feed(st, now.Add(minut), down, down, down)
	if Due(st, now.Add(3*minut)) || st.Failures != 0 {
		t.Fatalf("state: %+v", st)
	}
}

func TestMessagesAreFixedText(t *testing.T) {
	st, _ := feed(State{}, t0, down, down, down)
	m := BuildMessage(st, "Link", time.UTC)
	if m.Event != "down" || !strings.HasPrefix(m.Text(), "Link is DOWN") || !strings.Contains(m.Body, "Since 2026-12-12 21:00 UTC") ||
		!strings.Contains(m.Body, ReasonUnreachable) {
		t.Fatalf("down message: %q", m.Text())
	}
	if strings.Contains(m.Text(), "10.42.") || strings.Contains(m.Text(), "https://") {
		t.Fatalf("message names the address: %q", m.Text())
	}
	tm := TestMessage("Home line", t0, time.UTC)
	if tm.Event != "test" || !strings.HasPrefix(tm.Text(), "Home line watcher test\n\n") {
		t.Fatalf("test message: %q", tm.Text())
	}
}

func TestSpan(t *testing.T) {
	for d, want := range map[time.Duration]string{
		20 * time.Second: "under a minute", 5 * minut: "5m", 60 * minut: "1h", 125 * minut: "2h05m",
	} {
		if got := span(d); got != want {
			t.Errorf("span(%v) = %q, want %q", d, got, want)
		}
	}
}

func TestStateFileRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	if st, err := LoadState(path); err != nil || st.Target != "" {
		t.Fatalf("missing file: %+v %v", st, err)
	}
	st, _ := feed(State{}, t0, down, down, down)
	st = Failed(st, t0.Add(2*minut))
	if err := SaveState(path, st); err != nil {
		t.Fatal(err)
	}
	got, err := LoadState(path)
	if err != nil || got.Target != VerdictDown || got.Failures != 1 || !got.RetryAt.Equal(st.RetryAt) || !got.OutageStart.Equal(t0) {
		t.Fatalf("round trip: %+v %v", got, err)
	}
	if entries, _ := os.ReadDir(filepath.Dir(path)); len(entries) != 1 {
		t.Fatalf("temp files left: %v", entries)
	}
	for _, bad := range []string{"{", `{"target":"sideways"}`} {
		if err := os.WriteFile(path, []byte(bad), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := LoadState(path); err != errDamagedState {
			t.Fatalf("damaged %q: %v", bad, err)
		}
	}
}
