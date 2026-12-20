package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

// notifier runs the operator's notify command: an absolute path to an
// executable, run directly (no shell, no arguments), with the message on
// stdin and LINK_WATCH_EVENT / LINK_WATCH_SUBJECT in its environment. Exit
// status 0 means delivered. Its own output is discarded so nothing it
// prints (a token, a server reply) ends up in the watcher's log.
type notifier struct {
	path    string
	timeout time.Duration
}

func checkNotifyPath(path string) error {
	if !filepath.IsAbs(path) {
		return errors.New("notify command must be an absolute path")
	}
	fi, err := os.Stat(path)
	if err != nil {
		return fmt.Errorf("notify command: %w", err)
	}
	if !fi.Mode().IsRegular() || fi.Mode().Perm()&0o111 == 0 {
		return errors.New("notify command is not an executable file")
	}
	return nil
}

func (n notifier) Send(ctx context.Context, m Message) error {
	ctx, cancel := context.WithTimeout(ctx, n.timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, n.path)
	cmd.Stdin = strings.NewReader(m.Text())
	cmd.Stdout, cmd.Stderr = nil, nil // /dev/null
	cmd.Env = append(os.Environ(),
		"LINK_WATCH_EVENT="+m.Event,
		"LINK_WATCH_SUBJECT="+m.Subject,
	)
	// Run it in its own process group so a timeout also stops anything it
	// started (curl, sendmail).
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
	cmd.WaitDelay = 2 * time.Second
	err := cmd.Run()
	if ctx.Err() != nil {
		return fmt.Errorf("notify command timed out after %s", n.timeout)
	}
	var exitErr *exec.ExitError
	if errors.As(err, &exitErr) {
		return fmt.Errorf("notify command exited with status %d", exitErr.ExitCode())
	}
	return err
}
