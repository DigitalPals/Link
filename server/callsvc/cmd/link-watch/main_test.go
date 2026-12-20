package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type fakeProber struct{ obs []Observation }

func (f *fakeProber) Probe(context.Context) (Observation, error) {
	o := f.obs[0]
	f.obs = f.obs[1:]
	var err error
	if o.Verdict == VerdictDown {
		err = errors.New("dial tcp 10.42.0.20:8443: connect: connection refused")
	}
	return o, err
}

type fakeSender struct {
	fail bool
	sent []Message
}

func (f *fakeSender) Send(_ context.Context, m Message) error {
	if f.fail {
		return errors.New("notify command exited with status 7")
	}
	f.sent = append(f.sent, m)
	return nil
}

func testConfig(t *testing.T) config {
	t.Helper()
	return config{
		name:      "Link",
		statePath: filepath.Join(t.TempDir(), "state.json"),
		th:        th,
		loc:       time.UTC,
	}
}

// runChecks runs one check per observation, a minute apart, and returns the
// exit codes.
func runChecks(t *testing.T, cfg config, send *fakeSender, clock *time.Time, log io.Writer, obs ...Observation) []int {
	t.Helper()
	var codes []int
	for _, o := range obs {
		p := &fakeProber{obs: []Observation{o}}
		codes = append(codes, check(context.Background(), cfg, p, send, func() time.Time { return *clock }, newLogger(log)))
		*clock = clock.Add(time.Minute)
	}
	return codes
}

func TestCheckOutageAndRecovery(t *testing.T) {
	cfg := testConfig(t)
	send := &fakeSender{}
	clock := t0
	var log bytes.Buffer
	seq := []Observation{up, down, down, down, down, down, down, up, up, up}
	codes := runChecks(t, cfg, send, &clock, &log, seq...)
	for i, c := range codes {
		if c != exitOK {
			t.Fatalf("check %d exit %d\n%s", i, c, log.String())
		}
	}
	if len(send.sent) != 2 || send.sent[0].Event != "down" || send.sent[1].Event != "recovered" {
		t.Fatalf("sent %+v", send.sent)
	}
	if !strings.Contains(send.sent[1].Body, "lasted about 6m") {
		t.Fatalf("recovery body %q", send.sent[1].Body)
	}
	if strings.Contains(log.String(), "time=") {
		t.Fatal("log repeats the journal's timestamp")
	}
	if !strings.Contains(log.String(), "connection refused") {
		t.Fatalf("log lacks the probe detail:\n%s", log.String())
	}
}

func TestCheckRetriesFailedDelivery(t *testing.T) {
	cfg := testConfig(t)
	send := &fakeSender{fail: true}
	clock := t0
	// Fails at the third check, retries a minute later and fails again.
	codes := runChecks(t, cfg, send, &clock, io.Discard, down, down, down, down)
	if codes[2] != exitFailed || codes[3] != exitFailed {
		t.Fatalf("failed delivery exits %v", codes)
	}
	// Backoff is now 2 minutes: the next check waits, the one after retries.
	send.fail = false
	if c := runChecks(t, cfg, send, &clock, io.Discard, down); c[0] != exitOK || len(send.sent) != 0 {
		t.Fatalf("retried too early: %v %+v", c, send.sent)
	}
	st, _ := LoadState(cfg.statePath)
	if st.Failures != 2 || st.Announced != VerdictUp {
		t.Fatalf("state after failure: %+v", st)
	}
	runChecks(t, cfg, send, &clock, io.Discard, down, down, down)
	if len(send.sent) != 1 || send.sent[0].Event != "down" {
		t.Fatalf("sent %+v", send.sent)
	}
	st, _ = LoadState(cfg.statePath)
	if st.Failures != 0 || st.Announced != VerdictDown {
		t.Fatalf("state after delivery: %+v", st)
	}
}

func TestCheckKeepsDamagedStateAside(t *testing.T) {
	cfg := testConfig(t)
	if err := os.WriteFile(cfg.statePath, []byte("{nope"), 0o600); err != nil {
		t.Fatal(err)
	}
	clock := t0
	var log bytes.Buffer
	if c := runChecks(t, cfg, &fakeSender{}, &clock, &log, up); c[0] != exitOK {
		t.Fatalf("exit %d\n%s", c[0], log.String())
	}
	if _, err := os.Stat(cfg.statePath + ".damaged"); err != nil {
		t.Fatal("damaged copy not kept")
	}
	if st, err := LoadState(cfg.statePath); err != nil || st.Last != VerdictUp {
		t.Fatalf("fresh state: %+v %v", st, err)
	}
}

func TestCheckRefusesConcurrentRun(t *testing.T) {
	cfg := testConfig(t)
	unlock, err := lockState(cfg.statePath)
	if err != nil {
		t.Fatal(err)
	}
	defer unlock()
	clock := t0
	send := &fakeSender{}
	if c := runChecks(t, cfg, send, &clock, io.Discard, down); c[0] != exitFailed {
		t.Fatalf("exit %d while locked", c[0])
	}
}

// script writes an executable shell script and returns its path.
func script(t *testing.T, body string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "notify")
	if err := os.WriteFile(path, []byte("#!/bin/sh\n"+body), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestNotifierPassesFixedTextOnStdin(t *testing.T) {
	out := filepath.Join(t.TempDir(), "got")
	path := script(t, `cat > "`+out+`"; echo "event=$LINK_WATCH_EVENT" >> "`+out+`"; echo "secret-ish output"`)
	m := TestMessage("Link", t0, time.UTC)
	if err := (notifier{path: path, timeout: 5 * time.Second}).Send(context.Background(), m); err != nil {
		t.Fatal(err)
	}
	got, _ := os.ReadFile(out)
	if string(got) != m.Text()+"event=test\n" {
		t.Fatalf("command read %q", got)
	}
}

func TestNotifierFailures(t *testing.T) {
	err := (notifier{path: script(t, "exit 7\n"), timeout: 5 * time.Second}).Send(context.Background(), TestMessage("Link", t0, time.UTC))
	if err == nil || err.Error() != "notify command exited with status 7" {
		t.Fatalf("exit 7: %v", err)
	}
	start := time.Now()
	err = (notifier{path: script(t, "sleep 30 & sleep 30\n"), timeout: 300 * time.Millisecond}).Send(context.Background(), TestMessage("Link", t0, time.UTC))
	if err == nil || !strings.Contains(err.Error(), "timed out") || time.Since(start) > 10*time.Second {
		t.Fatalf("hang: %v after %v", err, time.Since(start))
	}
}

func TestCheckNotifyPath(t *testing.T) {
	if err := checkNotifyPath("notify.sh"); err == nil {
		t.Error("relative path accepted")
	}
	dir := t.TempDir()
	plain := filepath.Join(dir, "plain")
	_ = os.WriteFile(plain, []byte("x"), 0o600)
	for _, p := range []string{dir, plain, filepath.Join(dir, "missing")} {
		if err := checkNotifyPath(p); err == nil {
			t.Errorf("%s accepted", p)
		}
	}
	if err := checkNotifyPath(script(t, "exit 0\n")); err != nil {
		t.Error(err)
	}
}

func env(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func TestRunConfigErrors(t *testing.T) {
	notify := script(t, "exit 0\n")
	pin := strings.Repeat("A", 43)
	cases := []struct {
		args []string
		env  map[string]string
		want string
	}{
		{[]string{"check"}, map[string]string{"LINK_WATCH_PIN": pin, "LINK_WATCH_NOTIFY": notify, "STATE_DIRECTORY": "/x"}, "url must"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--notify", notify, "--state", "/x/s"}, nil, "no pin"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--state", "/x/s"}, nil, "no notify command"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--notify", "rel"}, nil, "absolute path"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--notify", notify}, nil, "no state file"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--notify", notify, "--state", "/x/s", "--fail-after", "0"}, nil, "fail-after"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--notify", notify, "--state", "/x/s", "--timeout", "5m"}, nil, "timeout"},
		{[]string{"check", "--url", "https://10.42.0.20:8443", "--pin", pin, "--notify", notify, "--state", "/x/s", "extra"}, nil, "unexpected argument"},
		{[]string{"test-notify"}, nil, "no notify command"},
		{[]string{"test-notify", "--notify", notify, "--dry-run"}, nil, "--dry-run"},
		{[]string{"frobnicate"}, nil, "unknown command"},
	}
	for _, tc := range cases {
		var stderr bytes.Buffer
		code := run(context.Background(), tc.args, env(tc.env), io.Discard, &stderr)
		if code != exitUsage || !strings.Contains(stderr.String(), tc.want) {
			t.Errorf("%v: exit %d, stderr %q; want %q", tc.args, code, stderr.String(), tc.want)
		}
	}
}

func TestRunDryRunSendsAndSavesNothing(t *testing.T) {
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	})
	dir := t.TempDir()
	marker := filepath.Join(dir, "notified")
	notify := script(t, `touch "`+marker+`"`)
	statePath := filepath.Join(dir, "state.json")

	// A state that is one failure away from alerting.
	st, _ := feed(State{}, t0, down, down)
	if err := SaveState(statePath, st); err != nil {
		t.Fatal(err)
	}
	before, _ := os.ReadFile(statePath)

	var stdout bytes.Buffer
	code := run(context.Background(), []string{"check", "--dry-run", "--url", srv.URL, "--pin", pin, "--state", statePath},
		env(map[string]string{"LINK_WATCH_NOTIFY": notify}), &stdout, io.Discard)
	if code != exitFailed {
		t.Fatalf("exit %d\n%s", code, stdout.String())
	}
	out := stdout.String()
	for _, want := range []string{"nothing is sent", "probe:  down (HTTP status 503)", "a real run would send (down)", "Link is DOWN"} {
		if !strings.Contains(out, want) {
			t.Errorf("dry run output lacks %q:\n%s", want, out)
		}
	}
	after, _ := os.ReadFile(statePath)
	if !bytes.Equal(before, after) {
		t.Error("dry run changed the state file")
	}
	if _, err := os.Stat(marker); err == nil {
		t.Error("dry run ran the notify command")
	}
	if _, err := os.Stat(statePath + ".lock"); err == nil {
		t.Error("dry run created a lock file")
	}
}

func TestRunDryRunUp(t *testing.T) {
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"status":"ok","api_version":"v1"}`))
	})
	var stdout bytes.Buffer
	code := run(context.Background(), []string{"check", "--dry-run", "--url", srv.URL, "--pin", pin}, env(nil), &stdout, io.Discard)
	if code != exitOK || !strings.Contains(stdout.String(), "probe:  up (answers ok)") || !strings.Contains(stdout.String(), "send nothing") {
		t.Fatalf("exit %d\n%s", code, stdout.String())
	}
}

func TestRunCheckEndToEnd(t *testing.T) {
	srv, pin := tlsServer(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadGateway)
	})
	dir := t.TempDir()
	got := filepath.Join(dir, "got")
	notify := script(t, `cat >> "`+got+`"`)
	e := env(map[string]string{
		"LINK_WATCH_URL": srv.URL, "LINK_WATCH_PIN": pin, "LINK_WATCH_NOTIFY": notify,
		"STATE_DIRECTORY": dir, "LINK_WATCH_NAME": "Home line", "LINK_WATCH_FAIL_AFTER": "2",
	})
	for i := range 4 {
		if code := run(context.Background(), []string{"check"}, e, io.Discard, io.Discard); code != exitOK {
			t.Fatalf("run %d exit %d", i, code)
		}
	}
	text, _ := os.ReadFile(got)
	if strings.Count(string(text), "Home line is DOWN") != 1 || !strings.Contains(string(text), "HTTP status 502") {
		t.Fatalf("notifications:\n%s", text)
	}
	if _, err := os.Stat(filepath.Join(dir, "state.json")); err != nil {
		t.Fatal("state not under STATE_DIRECTORY")
	}
}

func TestRunTestNotify(t *testing.T) {
	got := filepath.Join(t.TempDir(), "got")
	notify := script(t, `cat > "`+got+`"`)
	var stdout bytes.Buffer
	if code := run(context.Background(), []string{"test-notify", "--notify", notify}, env(nil), &stdout, io.Discard); code != exitOK {
		t.Fatalf("exit %d", code)
	}
	if text, _ := os.ReadFile(got); !strings.HasPrefix(string(text), "Link watcher test\n") {
		t.Fatalf("got %q", text)
	}
	if code := run(context.Background(), []string{"test-notify", "--notify", script(t, "exit 1\n")}, env(nil), io.Discard, io.Discard); code != exitFailed {
		t.Fatalf("failing notify exit %d", code)
	}
}
