// Command link-watch watches Link's call service from another host and
// tells the operator, through a command they choose, when it goes down and
// when it is back. It is meant to run once a minute from a systemd timer on
// a host other than example-node; see docs/line-monitor.md.
//
//	link-watch check             probe once, update the state, notify on a settled change
//	link-watch check --dry-run   probe once and say what would happen; send and save nothing
//	link-watch test-notify       send a fixed test message through the notify command
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

var version = "0.1.0"

// Exit codes.
const (
	exitOK      = 0
	exitFailed  = 1 // check: a notification or the state file failed; dry run: Link is not up
	exitUsage   = 2
	notifyLimit = 30 * time.Second
)

type config struct {
	url          string
	pins         []string
	name         string
	statePath    string
	notifyPath   string
	th           Thresholds
	timeout      time.Duration
	notifyTO     time.Duration
	dryRun       bool
	verbose      bool
	loc          *time.Location
	healthTarget string
}

// Prober and Sender are the probe and the notify command, replaceable in tests.
type Prober interface {
	Probe(ctx context.Context) (Observation, error)
}

type Sender interface {
	Send(ctx context.Context, m Message) error
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	os.Exit(run(ctx, os.Args[1:], os.Getenv, os.Stdout, os.Stderr))
}

func usage(w io.Writer) {
	fmt.Fprint(w, `Usage:
  link-watch check [--dry-run] [flags]   probe Link once; notify on a settled change
  link-watch test-notify [flags]         send a test message through the notify command
  link-watch version

Flags (each also read from the environment variable shown):
  --url URL             LINK_WATCH_URL          https://<host>:8443 of the call service
  --pin PIN[,PIN]       LINK_WATCH_PIN          base64url SHA-256 SPKI pin(s) of its certificate
  --notify PATH         LINK_WATCH_NOTIFY       executable that gets the message on stdin
  --state FILE          LINK_WATCH_STATE_FILE   state file (default $STATE_DIRECTORY/state.json)
  --name NAME           LINK_WATCH_NAME         name used in messages (default "Link")
  --fail-after N        LINK_WATCH_FAIL_AFTER   bad checks in a row before alerting (default 3)
  --recover-after N     LINK_WATCH_RECOVER_AFTER good checks in a row before "back" (default 2)
  --timeout DURATION    LINK_WATCH_TIMEOUT      probe timeout (default 10s)
  --dry-run             probe and report only: no message, no state change
  -v                    log every probe, not only problems and changes
`)
}

func run(ctx context.Context, args []string, getenv func(string) string, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		usage(stderr)
		return exitUsage
	}
	cmd, rest := args[0], args[1:]
	switch cmd {
	case "version", "--version":
		fmt.Fprintln(stdout, "link-watch", version)
		return exitOK
	case "help", "-h", "--help":
		usage(stdout)
		return exitOK
	case "check", "test-notify":
	default:
		fmt.Fprintf(stderr, "link-watch: unknown command %q\n", cmd)
		usage(stderr)
		return exitUsage
	}
	cfg, err := parseConfig(cmd, rest, getenv, stderr)
	if err != nil {
		if !errors.Is(err, flag.ErrHelp) {
			fmt.Fprintln(stderr, "link-watch:", err)
		}
		return exitUsage
	}
	log := newLogger(stderr)
	send := notifier{path: cfg.notifyPath, timeout: cfg.notifyTO}

	if cmd == "test-notify" {
		if err := send.Send(ctx, TestMessage(cfg.name, time.Now(), cfg.loc)); err != nil {
			log.Error("test message not delivered", "error", err)
			return exitFailed
		}
		fmt.Fprintln(stdout, "test message delivered (the notify command exited 0)")
		return exitOK
	}
	p := newProber(cfg.healthTarget, cfg.pins, cfg.timeout)
	if cfg.dryRun {
		return dryRun(ctx, cfg, p, time.Now(), stdout)
	}
	return check(ctx, cfg, p, send, time.Now, log)
}

func newLogger(w io.Writer) *slog.Logger {
	return slog.New(slog.NewTextHandler(w, &slog.HandlerOptions{
		// systemd's journal stamps every line already.
		ReplaceAttr: func(groups []string, a slog.Attr) slog.Attr {
			if len(groups) == 0 && a.Key == slog.TimeKey {
				return slog.Attr{}
			}
			return a
		},
	}))
}

func parseConfig(cmd string, args []string, getenv func(string) string, stderr io.Writer) (config, error) {
	fs := flag.NewFlagSet("link-watch "+cmd, flag.ContinueOnError)
	fs.SetOutput(stderr)
	fs.Usage = func() { usage(stderr) }

	defState := ""
	if dirs := getenv("STATE_DIRECTORY"); dirs != "" {
		defState = filepath.Join(strings.Split(dirs, ":")[0], "state.json")
	}
	envOr := func(key, def string) string {
		if v := getenv(key); v != "" {
			return v
		}
		return def
	}
	var cfg config
	var pins, failAfter, recoverAfter, timeout string
	fs.StringVar(&cfg.url, "url", getenv("LINK_WATCH_URL"), "")
	fs.StringVar(&pins, "pin", getenv("LINK_WATCH_PIN"), "")
	fs.StringVar(&cfg.notifyPath, "notify", getenv("LINK_WATCH_NOTIFY"), "")
	fs.StringVar(&cfg.statePath, "state", envOr("LINK_WATCH_STATE_FILE", defState), "")
	fs.StringVar(&cfg.name, "name", envOr("LINK_WATCH_NAME", "Link"), "")
	fs.StringVar(&failAfter, "fail-after", envOr("LINK_WATCH_FAIL_AFTER", "3"), "")
	fs.StringVar(&recoverAfter, "recover-after", envOr("LINK_WATCH_RECOVER_AFTER", "2"), "")
	fs.StringVar(&timeout, "timeout", envOr("LINK_WATCH_TIMEOUT", "10s"), "")
	fs.BoolVar(&cfg.dryRun, "dry-run", false, "")
	fs.BoolVar(&cfg.verbose, "v", false, "")
	if err := fs.Parse(args); err != nil {
		return cfg, err
	}
	if fs.NArg() > 0 {
		return cfg, fmt.Errorf("unexpected argument %q", fs.Arg(0))
	}
	cfg.loc = time.Local
	cfg.notifyTO = notifyLimit
	cfg.name = oneLine(cfg.name)
	if cfg.name == "" || len(cfg.name) > 40 {
		return cfg, errors.New("name must be 1 to 40 characters")
	}
	if cmd == "test-notify" && cfg.dryRun {
		return cfg, errors.New("--dry-run is only available for check")
	}
	if !cfg.dryRun {
		if cfg.notifyPath == "" {
			return cfg, errors.New("no notify command: set --notify or LINK_WATCH_NOTIFY")
		}
		if err := checkNotifyPath(cfg.notifyPath); err != nil {
			return cfg, err
		}
	}
	if cmd == "test-notify" {
		return cfg, nil
	}

	var err error
	if cfg.healthTarget, err = healthURL(cfg.url); err != nil {
		return cfg, err
	}
	if cfg.pins, err = parsePins(pins); err != nil {
		return cfg, err
	}
	if cfg.th.FailAfter, err = boundedInt("fail-after", failAfter, 1, 60); err != nil {
		return cfg, err
	}
	if cfg.th.RecoverAfter, err = boundedInt("recover-after", recoverAfter, 1, 60); err != nil {
		return cfg, err
	}
	if cfg.timeout, err = time.ParseDuration(timeout); err != nil || cfg.timeout < time.Second || cfg.timeout > time.Minute {
		return cfg, errors.New("timeout must be a duration from 1s to 1m")
	}
	if !cfg.dryRun && cfg.statePath == "" {
		return cfg, errors.New("no state file: set --state, LINK_WATCH_STATE_FILE or run under systemd with StateDirectory=")
	}
	return cfg, nil
}

func boundedInt(name, s string, lo, hi int) (int, error) {
	n, err := strconv.Atoi(s)
	if err != nil || n < lo || n > hi {
		return 0, fmt.Errorf("%s must be a whole number from %d to %d", name, lo, hi)
	}
	return n, nil
}

// check is one real run: probe, settle, save, and deliver a due message.
func check(ctx context.Context, cfg config, p Prober, send Sender, now func() time.Time, log *slog.Logger) int {
	unlock, err := lockState(cfg.statePath)
	if err != nil {
		log.Error("cannot lock the state file", "error", err)
		return exitFailed
	}
	defer unlock()

	st, err := LoadState(cfg.statePath)
	if errors.Is(err, errDamagedState) {
		log.Warn("state file is damaged; keeping a copy and starting fresh", "file", cfg.statePath)
		_ = os.Rename(cfg.statePath, cfg.statePath+".damaged")
	} else if err != nil {
		log.Error("cannot read the state file", "error", err)
		return exitFailed
	}

	obs, detail := p.Probe(ctx)
	if ctx.Err() != nil {
		log.Warn("stopped during the probe; nothing recorded")
		return exitFailed
	}
	prev := st
	st = Observe(st, obs, now(), cfg.th)

	attrs := []any{"verdict", obs.Verdict, "reason", obs.Reason}
	if detail != nil {
		attrs = append(attrs, "detail", oneLine(detail.Error()))
	}
	switch {
	case obs.Verdict != VerdictUp:
		log.Warn("probe failed", append(attrs, "note", PendingNote(st, cfg.th))...)
	case prev.Last != VerdictUp && prev.Last != "":
		log.Info("probe ok again", append(attrs, "note", PendingNote(st, cfg.th))...)
	case cfg.verbose:
		log.Info("probe ok", attrs...)
	}
	if orUp(prev.Target) != st.Target {
		log.Warn("settled state changed", "from", orUp(prev.Target), "to", st.Target)
	}

	if err := SaveState(cfg.statePath, st); err != nil {
		log.Error("cannot save the state file", "error", err)
		return exitFailed
	}
	if !Due(st, now()) {
		if st.Target != st.Announced {
			log.Info("message still undelivered; waiting to retry", "event", BuildMessage(st, cfg.name, cfg.loc).Event,
				"failures", st.Failures, "retry_at", st.RetryAt.Format(time.RFC3339))
		}
		return exitOK
	}

	msg := BuildMessage(st, cfg.name, cfg.loc)
	if err := send.Send(ctx, msg); err != nil {
		st = Failed(st, now())
		log.Error("message not delivered; will retry", "event", msg.Event, "error", err,
			"failures", st.Failures, "retry_at", st.RetryAt.Format(time.RFC3339))
		if serr := SaveState(cfg.statePath, st); serr != nil {
			log.Error("cannot save the state file", "error", serr)
		}
		return exitFailed
	}
	st = Delivered(st)
	log.Info("message delivered", "event", msg.Event)
	if err := SaveState(cfg.statePath, st); err != nil {
		// The message went out but may go out again next run.
		log.Error("cannot save the state file", "error", err)
		return exitFailed
	}
	return exitOK
}

// dryRun probes once and reports what a real run would do, without
// running the notify command or writing the state file.
func dryRun(ctx context.Context, cfg config, p Prober, now time.Time, out io.Writer) int {
	fmt.Fprintln(out, "link-watch dry run: nothing is sent and nothing is saved")
	fmt.Fprintln(out, "target:", cfg.healthTarget)
	obs, detail := p.Probe(ctx)
	fmt.Fprintf(out, "probe:  %s (%s)\n", obs.Verdict, obs.Reason)
	if detail != nil {
		fmt.Fprintln(out, "detail:", oneLine(detail.Error()))
	}

	st := State{}
	if cfg.statePath != "" {
		loaded, err := LoadState(cfg.statePath)
		switch {
		case err == nil:
			st = loaded
			fmt.Fprintf(out, "state:  announced %s, %d bad check(s) in a row (%s)\n", orUp(st.Announced), st.BadStreak, cfg.statePath)
		case errors.Is(err, errDamagedState):
			fmt.Fprintln(out, "state:  damaged; a real run would keep a copy and start fresh")
		default:
			fmt.Fprintln(out, "state:  unreadable:", oneLine(err.Error()))
		}
	} else {
		fmt.Fprintln(out, "state:  none given; assuming a fresh start")
	}
	next := Observe(st, obs, now, cfg.th)
	if Due(next, now) {
		m := BuildMessage(next, cfg.name, cfg.loc)
		fmt.Fprintf(out, "a real run would send (%s):\n\n%s", m.Event, m.Text())
	} else if next.Target != next.Announced {
		fmt.Fprintf(out, "a real run would wait: an undelivered message is retried after %s\n", next.RetryAt.Format(time.RFC3339))
	} else {
		fmt.Fprintln(out, "a real run would send nothing:", PendingNote(next, cfg.th))
	}
	if obs.Verdict != VerdictUp {
		return exitFailed
	}
	return exitOK
}

// lockState holds an exclusive lock beside the state file, so a manual run
// and the timer can't both send the same message.
func lockState(statePath string) (func(), error) {
	f, err := os.OpenFile(statePath+".lock", os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, errors.New("another link-watch check is running")
	}
	return func() {
		_ = syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
		f.Close()
	}, nil
}
