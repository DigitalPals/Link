package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Thresholds hold the debounce: how many probes in a row it takes to say
// Link is down (or degraded), and how many to say it is back.
type Thresholds struct {
	FailAfter    int
	RecoverAfter int
}

// State is the watcher's memory between runs (the state file).
//
// Target is the settled view after debouncing; Announced is the view the
// operator was last told about successfully. When they differ, a message is
// due: it is retried with backoff until delivered, and dropped when Target
// returns to Announced before it got through.
type State struct {
	Version int `json:"version"`

	Announced    Verdict   `json:"announced"`
	Target       Verdict   `json:"target"`
	TargetReason string    `json:"target_reason,omitempty"`
	TargetSince  time.Time `json:"target_since,omitzero"`
	OutageStart  time.Time `json:"outage_start,omitzero"`

	Last       Verdict   `json:"last"`
	LastReason string    `json:"last_reason,omitempty"`
	LastCheck  time.Time `json:"last_check,omitzero"`
	SameStreak int       `json:"same_streak"`
	SameSince  time.Time `json:"same_since,omitzero"`
	BadStreak  int       `json:"bad_streak"`
	BadSince   time.Time `json:"bad_since,omitzero"`

	PendingFor Verdict   `json:"pending_for,omitempty"`
	Failures   int       `json:"delivery_failures"`
	RetryAt    time.Time `json:"retry_at,omitzero"`
}

const stateVersion = 1

func orUp(v Verdict) Verdict {
	if v == "" {
		return VerdictUp
	}
	return v
}

// Observe folds one probe into the state and settles Target.
func Observe(st State, obs Observation, now time.Time, th Thresholds) State {
	st.Version = stateVersion
	st.Announced = orUp(st.Announced)
	st.Target = orUp(st.Target)

	if obs.Verdict == st.Last && st.SameStreak > 0 {
		st.SameStreak++
	} else {
		st.SameStreak = 1
		st.SameSince = now
	}
	st.Last = obs.Verdict
	st.LastReason = obs.Reason
	st.LastCheck = now

	if obs.Verdict == VerdictUp {
		st.BadStreak = 0
		st.BadSince = time.Time{}
	} else {
		if st.BadStreak == 0 {
			st.BadSince = now
		}
		st.BadStreak++
	}

	switch {
	case obs.Verdict == VerdictUp:
		if st.Target != VerdictUp && st.SameStreak >= th.RecoverAfter {
			st.Target = VerdictUp
			st.TargetReason = obs.Reason
			st.TargetSince = st.SameSince
		}
	case st.Target == VerdictUp:
		// Any mix of down and degraded counts towards an alarm.
		if st.BadStreak >= th.FailAfter {
			st.Target = obs.Verdict
			st.TargetReason = obs.Reason
			st.TargetSince = st.BadSince
			st.OutageStart = st.BadSince
		}
	case st.Target != obs.Verdict:
		// Switching between down and degraded needs its own full streak.
		if st.SameStreak >= th.FailAfter {
			st.Target = obs.Verdict
			st.TargetReason = obs.Reason
			st.TargetSince = st.SameSince
		}
	default:
		st.TargetReason = obs.Reason
	}

	if st.Target == st.Announced {
		st.PendingFor, st.Failures, st.RetryAt = "", 0, time.Time{}
	} else if st.PendingFor != st.Target {
		st.PendingFor, st.Failures, st.RetryAt = st.Target, 0, time.Time{}
	}
	return st
}

// Due says whether a message should be attempted now.
func Due(st State, now time.Time) bool {
	return orUp(st.Target) != orUp(st.Announced) && !now.Before(st.RetryAt)
}

// Delivered records a message that got through.
func Delivered(st State) State {
	st.Announced = orUp(st.Target)
	st.PendingFor, st.Failures, st.RetryAt = "", 0, time.Time{}
	return st
}

// Failed records a message that did not get through and schedules the retry.
func Failed(st State, now time.Time) State {
	st.Failures++
	st.RetryAt = now.Add(retryDelay(st.Failures))
	return st
}

// retryDelay is 1, 2, 4, 8, 16, then every 30 minutes.
func retryDelay(failures int) time.Duration {
	d := time.Minute
	for i := 1; i < failures && d < 30*time.Minute; i++ {
		d *= 2
	}
	return min(d, 30*time.Minute)
}

// PendingNote describes, for the dry run and the log, what the debounce is
// waiting for.
func PendingNote(st State, th Thresholds) string {
	target := orUp(st.Target)
	switch {
	case target == VerdictUp && st.Last != VerdictUp && st.BadStreak > 0:
		return fmt.Sprintf("no alert yet: %d more failed check(s) before alerting", th.FailAfter-st.BadStreak)
	case target != VerdictUp && st.Last == VerdictUp:
		return fmt.Sprintf("still alerted: %d more good check(s) before announcing recovery", th.RecoverAfter-st.SameStreak)
	case target != VerdictUp && st.Last != target:
		return fmt.Sprintf("still alerted as %s: %d more check(s) before announcing %s", target, th.FailAfter-st.SameStreak, st.Last)
	}
	return "no change"
}

// Message is a notification: a fixed subject line and body, plus the event
// name the notify command receives in LINK_WATCH_EVENT.
type Message struct {
	Event   string
	Subject string
	Body    string
}

// Text is what the notify command reads on stdin: the subject, a blank
// line, then the body.
func (m Message) Text() string { return m.Subject + "\n\n" + m.Body + "\n" }

func stamp(t time.Time, loc *time.Location) string {
	return t.In(loc).Format("2006-01-02 15:04 MST")
}

func span(d time.Duration) string {
	d = d.Round(time.Minute)
	if d < time.Minute {
		return "under a minute"
	}
	h, m := int(d.Hours()), int(d.Minutes())%60
	switch {
	case h == 0:
		return fmt.Sprintf("%dm", m)
	case m == 0:
		return fmt.Sprintf("%dh", h)
	}
	return fmt.Sprintf("%dh%02dm", h, m)
}

// BuildMessage builds the message for the change from Announced to Target.
func BuildMessage(st State, name string, loc *time.Location) Message {
	since := stamp(st.TargetSince, loc)
	switch orUp(st.Target) {
	case VerdictDown:
		return Message{
			Event:   "down",
			Subject: name + " is DOWN according to the monitor",
			Body: "Since " + since + " the health check has failed (" + st.TargetReason + ").\n" +
				"Calls and texts may be unavailable.\n" +
				"Check the host, the Link container and link-callsvc (docs/maintenance.md).",
		}
	case VerdictDegraded:
		return Message{
			Event:   "degraded",
			Subject: name + " is DEGRADED",
			Body: "Since " + since + " the call service answers but " + st.TargetReason + ".\n" +
				"Calls may not work. Run `link-callsvc health` in the container.",
		}
	}
	body := "Since " + since + " the call service answers normally again."
	if !st.OutageStart.IsZero() && st.TargetSince.After(st.OutageStart) {
		body += "\nThe problem started " + stamp(st.OutageStart, loc) + " and lasted about " + span(st.TargetSince.Sub(st.OutageStart)) + "."
	}
	return Message{
		Event:   "recovered",
		Subject: name + " is back",
		Body:    body,
	}
}

// TestMessage is what `link-watch test-notify` sends.
func TestMessage(name string, now time.Time, loc *time.Location) Message {
	return Message{
		Event:   "test",
		Subject: name + " watcher test",
		Body:    "Test message from link-watch at " + stamp(now, loc) + ". If you read this, Link's outage alerts reach you.",
	}
}

// LoadState reads the state file. A missing file is a fresh start. A
// damaged file is reported and also treated as a fresh start, so a broken
// file never stops the watching.
func LoadState(path string) (State, error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return State{}, nil
	}
	if err != nil {
		return State{}, err
	}
	var st State
	if err := json.Unmarshal(raw, &st); err != nil || !validVerdict(st.Announced) || !validVerdict(st.Target) || !validVerdict(st.Last) {
		return State{}, errDamagedState
	}
	return st, nil
}

var errDamagedState = errors.New("state file is damaged; starting fresh")

func validVerdict(v Verdict) bool {
	switch v {
	case "", VerdictUp, VerdictDegraded, VerdictDown:
		return true
	}
	return false
}

// SaveState writes the state file atomically (temp file, fsync, rename).
func SaveState(path string, st State) error {
	raw, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(append(raw, '\n')); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

// oneLine keeps a log value on one line.
func oneLine(s string) string { return strings.Join(strings.Fields(s), " ") }
