package contract

import (
	"fmt"
	"log/slog"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

// Remote control (README, "Remote control"): Link asks the Pixel to do one
// thing through the challenge, and the Pixel says how it went in a later
// report. Fixed words only, in both directions.

const (
	// ReadsCommand covers Challenge.Command: this Gateway runs restart,
	// check_update and send_logs commands.
	ReadsCommand = "command"
	// ReadsReconnect is listed beside ReadsCommand while the Gateway can
	// also run reconnect now: its root helper runs.
	ReadsReconnect = "reconnect"
	// AcceptsCommand covers Report.Command.
	AcceptsCommand = "command"

	// LogsPath is where the Pixel uploads its recent diagnostic lines after
	// a send_logs command.
	LogsPath = "/gateway/v1/logs"
	// MaxLogsBytes bounds a log upload's body.
	MaxLogsBytes = 16 * 1024
	// MaxLogLines and MaxLogText bound its lines.
	MaxLogLines = 300
	MaxLogText  = 160
	// MaxLogDigits is the longest run of digits a line may hold, so no phone
	// number can ride along in one. The run counts across
	// client.GatewayLogDigitSeparators.
	MaxLogDigits = 7
	// MaxLogAt is the last Unix millisecond a line may carry (9999-12-31).
	MaxLogAt = 253402300799999
)

// CommandKind is what Link asks the Pixel to do.
type CommandKind string

const (
	CommandRestart     CommandKind = "restart"      // restart Gateway's loop in its process, only when idle
	CommandReconnect   CommandKind = "reconnect"    // cycle airplane mode with the root helper, only when idle
	CommandCheckUpdate CommandKind = "check_update" // run the update check now
	CommandSendLogs    CommandKind = "send_logs"    // upload the recent diagnostic lines to LogsPath
)

// AllCommandKinds lists every CommandKind the Pixel runs.
var AllCommandKinds = []CommandKind{CommandRestart, CommandReconnect, CommandCheckUpdate, CommandSendLogs}

func (k CommandKind) valid() bool {
	switch k {
	case CommandRestart, CommandReconnect, CommandCheckUpdate, CommandSendLogs:
		return true
	}
	return false
}

// CommandOutcome is how the Pixel ran a command.
type CommandOutcome string

const (
	OutcomeDone             CommandOutcome = "done"              // done (restart, reconnect, send_logs)
	OutcomeBusy             CommandOutcome = "busy"              // not idle: a call, or texts waiting
	OutcomeNoRoot           CommandOutcome = "no_root"           // reconnect without the root helper
	OutcomeFailed           CommandOutcome = "failed"            // tried and failed
	OutcomeUpToDate         CommandOutcome = "up_to_date"        // check_update: no newer Gateway
	OutcomeUpdateWaiting    CommandOutcome = "update_waiting"    // check_update: downloaded, installs once idle
	OutcomeUpdateInstalling CommandOutcome = "update_installing" // check_update: handed to Android's installer
	OutcomeUnsupported      CommandOutcome = "unsupported"       // this Gateway can't (an unknown kind, or a test build for check_update)
)

// AllCommandOutcomes lists every CommandOutcome.
var AllCommandOutcomes = []CommandOutcome{OutcomeDone, OutcomeBusy, OutcomeNoRoot, OutcomeFailed, OutcomeUpToDate,
	OutcomeUpdateWaiting, OutcomeUpdateInstalling, OutcomeUnsupported}

func (o CommandOutcome) valid() bool {
	for _, v := range AllCommandOutcomes {
		if o == v {
			return true
		}
	}
	return false
}

// CommandID names one command: 16 lowercase hex characters, random, never
// secret. The Pixel runs each ID at most once.
func CommandID(id string) bool {
	if len(id) != 16 {
		return false
	}
	for i := 0; i < len(id); i++ {
		if c := id[i]; !('0' <= c && c <= '9' || 'a' <= c && c <= 'f') {
			return false
		}
	}
	return true
}

// Command is the challenge's last field, only for a poll that listed
// ReadsCommand: the command the Pixel should run, again in every challenge
// until its outcome arrives.
type Command struct {
	ID   string      `json:"id"`
	Kind CommandKind `json:"kind"`
}

func (c *Command) valid() bool { return c == nil || CommandID(c.ID) && c.Kind.valid() }

// CommandResult is the report's last field, only for a Link whose poll
// answer listed AcceptsCommand: how the Pixel ran the command with this ID.
type CommandResult struct {
	ID      string         `json:"id"`
	Outcome CommandOutcome `json:"outcome"`
}

func (r *CommandResult) valid() bool { return r == nil || CommandID(r.ID) && r.Outcome.valid() }

// LogLine is one diagnostic line: when the Pixel wrote it (its own wall
// clock, Unix milliseconds) and its fixed words.
type LogLine struct {
	At   int64  `json:"at"`
	Text string `json:"text"`
}

// LogText accepts a diagnostic line's text: 1-160 printable ASCII
// characters other than '<', '>' and '&', without a run of more than
// MaxLogDigits digits, counted across client.GatewayLogDigitSeparators.
// The Pixel writes fixed words only; the digit rule keeps a phone number
// out even if one slipped in, also one written with spaces or dashes. '<',
// '>' and '&' are left out because Go's encoder escapes them and the
// Pixel's doesn't, so the canonical check would refuse the whole upload.
// It is the device API's rule (client.GatewayLogText), so what Link
// accepts it can also serve.
func LogText(text string) bool {
	return client.GatewayLogText(text)
}

type logs[T ~string] struct {
	Binding T         `json:"binding"`
	Version string    `json:"version,omitempty"`
	Lines   []LogLine `json:"lines"`
}

// Logs is the Pixel's upload to LogsPath after a send_logs command: the
// pairing's binding, the Gateway's version (as in a report) and up to 300
// recent diagnostic lines, oldest first.
type Logs logs[Token]

func (Logs) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[gateway logs]") }
func (Logs) LogValue() slog.Value       { return slog.StringValue("[gateway logs]") }

func (l Logs) wire() any { return logs[string]{string(l.Binding), l.Version, l.Lines} }

func (l Logs) Valid() bool {
	if !l.Binding.Valid() || (l.Version != "" && !client.GatewayAppVersion(l.Version)) || len(l.Lines) == 0 || len(l.Lines) > MaxLogLines {
		return false
	}
	for _, line := range l.Lines {
		if line.At <= 0 || line.At > MaxLogAt || !LogText(line.Text) {
			return false
		}
	}
	return true
}
