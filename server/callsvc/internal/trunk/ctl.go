// Package trunk speaks to Asterisk's local CLI control socket (falling back
// to `asterisk -rx`) for Pixel SIP contact checks and graceful Asterisk
// restarts.
package trunk

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"os/exec"
	"strings"
)

// Runner runs a command and returns its standard output. Tests replace it.
type Runner func(ctx context.Context, name string, args ...string) ([]byte, error)

func execRunner(ctx context.Context, name string, args ...string) ([]byte, error) {
	return exec.CommandContext(ctx, name, args...).Output()
}

// Asterisk sends fixed lifecycle commands to the local Asterisk instance.
type Asterisk struct {
	// Binary is the asterisk CLI; default "asterisk" (from PATH).
	Binary string
	// ControlSocket overrides Asterisk's Unix control socket path.
	ControlSocket string
	// Run runs the command; default direct control socket with os/exec fallback.
	Run Runner
}

// DefaultControlSocket is Asterisk's local CLI control socket from
// server/asterisk/asterisk.conf (astrundir => /var/run/asterisk).
const DefaultControlSocket = "/var/run/asterisk/asterisk.ctl"

const (
	// Matches netconsole()'s char inbuf[512] in Asterisk 22 main/asterisk.c.
	maxControlCommandBytes  = 512
	maxControlGreetingBytes = 512
	maxControlResponseBytes = 1 << 20
	cliQuitAfterPrefix      = "cli quit after "
)

func useDefaultControlSocket(binary string) bool {
	return binary == "" || binary == "asterisk" || binary == "/usr/sbin/asterisk" || binary == "/usr/bin/asterisk"
}

// RunCLI executes one Asterisk CLI command over the local control socket when
// binary refers to the standard Asterisk binary, falling back to `asterisk -rx`
// only if the default control socket path does not exist or a custom binary is configured.
func RunCLI(ctx context.Context, binary, command string) ([]byte, error) {
	return runAsteriskCLI(ctx, binary, "", nil, command)
}

// restartGracefully is the one command RestartGracefully sends: Asterisk
// stops taking new calls, restarts when the last one ends, and systemd
// keeps the service. The command answers only then: until its channels are
// gone it waits, and Asterisk refuses new calls meanwhile.
const restartGracefully = "core restart gracefully"

// abortShutdown is the one command AbortShutdown sends: Asterisk stops
// waiting to restart and takes calls again.
const abortShutdown = "core abort shutdown"

// RestartGracefully asks Asterisk to restart once its calls have ended
// (POST /v1/server/restart with target asterisk). It sends that one
// command and nothing else, and returns when Asterisk restarts or ctx
// ends; the error never contains Asterisk's output. When ctx ends first,
// Asterisk still refuses new calls until AbortShutdown.
func (p Asterisk) RestartGracefully(ctx context.Context) error {
	return p.fixedCommand(ctx, restartGracefully)
}

// AbortShutdown cancels a graceful restart that is still waiting for
// channels to end, so Asterisk takes calls again. It sends that one
// command and nothing else; without a waiting restart it changes nothing.
func (p Asterisk) AbortShutdown(ctx context.Context) error {
	return p.fixedCommand(ctx, abortShutdown)
}

func (p Asterisk) fixedCommand(ctx context.Context, command string) error {
	if _, err := runAsteriskCLI(ctx, p.Binary, p.ControlSocket, p.Run, command); err != nil {
		var ee *exec.ExitError
		if errors.As(err, &ee) {
			return errors.New("asterisk -rx: " + ee.ProcessState.String())
		}
		return err
	}
	return nil
}

func runAsteriskCLI(ctx context.Context, binary, controlSocket string, custom Runner, command string) ([]byte, error) {
	bin := binary
	if bin == "" {
		bin = "asterisk"
	}
	if custom != nil {
		return custom(ctx, bin, "-rx", command)
	}
	if controlSocket != "" {
		return runControlSocket(ctx, controlSocket, command)
	}
	if useDefaultControlSocket(binary) {
		out, err := runControlSocket(ctx, DefaultControlSocket, command)
		if err == nil {
			return out, nil
		}
		if errors.Is(err, os.ErrNotExist) {
			return execRunner(ctx, bin, "-rx", command)
		}
		return nil, err
	}
	return execRunner(ctx, bin, "-rx", command)
}

// runControlSocket speaks Asterisk 22's local netconsole protocol directly over
// AF_UNIX (main/asterisk.c: netconsole / ast_remotecontrol):
//  1. Read server greeting "<hostname>/<pid>/<version>\n".
//  2. Write "cli quit after <command>\x00" (<= 512 bytes).
//  3. Read output until EOF, skipping unsolicited verbose lines (leading byte >= 0x80).
//
// Error messages never include CLI output.
func runControlSocket(ctx context.Context, socketPath, command string) ([]byte, error) {
	if command == "" || strings.ContainsAny(command, "\x00\r\n") ||
		len(cliQuitAfterPrefix)+len(command)+1 > maxControlCommandBytes {
		return nil, errors.New("asterisk ctl: invalid command")
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	conn, err := (&net.Dialer{}).DialContext(ctx, "unix", socketPath)
	if err != nil {
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		if errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		return nil, errors.New("asterisk ctl: dial failed")
	}
	defer conn.Close()

	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	}
	stopCancel := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stopCancel()

	br := bufio.NewReaderSize(conn, 4096)
	greeting, err := readBoundedLine(br, maxControlGreetingBytes)
	if err != nil {
		return nil, mapControlErr(ctx, "asterisk ctl: greeting failed", err)
	}
	if strings.Count(greeting, "/") < 2 {
		return nil, errors.New("asterisk ctl: connection rejected")
	}

	payload := make([]byte, len(cliQuitAfterPrefix)+len(command)+1)
	copy(payload, cliQuitAfterPrefix)
	copy(payload[len(cliQuitAfterPrefix):], command)
	// Trailing NUL terminates the command for ast_cli_command_multiple_full.
	if err := writeAll(conn, payload); err != nil {
		return nil, mapControlErr(ctx, "asterisk ctl: write failed", err)
	}

	var out bytes.Buffer
	var buf [4096]byte
	total := 0
	lineFull := true
	prevLineVerbose := false
	for {
		n, rerr := br.Read(buf[:])
		if n > 0 {
			total += n
			if total > maxControlResponseBytes {
				return nil, errors.New("asterisk ctl: response too large")
			}
			filterConsoleChunk(&out, buf[:n], &lineFull, &prevLineVerbose)
		}
		if rerr == io.EOF {
			return out.Bytes(), nil
		}
		if rerr != nil {
			return nil, mapControlErr(ctx, "asterisk ctl: read failed", rerr)
		}
	}
}

func mapControlErr(ctx context.Context, msg string, err error) error {
	if ctxErr := ctx.Err(); ctxErr != nil {
		return ctxErr
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return context.DeadlineExceeded
	}
	return errors.New(msg)
}

func writeAll(w io.Writer, data []byte) error {
	for len(data) > 0 {
		n, err := w.Write(data)
		if err != nil {
			return err
		}
		data = data[n:]
	}
	return nil
}

func readBoundedLine(br *bufio.Reader, max int) (string, error) {
	var line bytes.Buffer
	for line.Len() < max {
		b, err := br.ReadByte()
		if err != nil {
			return "", err
		}
		line.WriteByte(b)
		if b == '\n' {
			return line.String(), nil
		}
	}
	return "", errors.New("line too long")
}

// filterConsoleChunk mirrors ast_remotecontrol() in Asterisk 22 main/asterisk.c:
// verbose lines emitted via netconsole begin with a signed-negative marker byte
// (>= 0x80) and are stripped so CLI output matches `asterisk -rx`.
func filterConsoleChunk(out *bytes.Buffer, chunk []byte, lineFull, prevLineVerbose *bool) {
	i := 0
	for i < len(chunk) {
		if chunk[i] == 0 {
			i++
			continue
		}
		start := i
		hasNewline := false
		for i < len(chunk) && chunk[i] != 0 {
			if chunk[i] == '\n' {
				i++
				hasNewline = true
				break
			}
			i++
		}
		seg := chunk[start:i]
		prevFull := *lineFull
		*lineFull = hasNewline
		if (!prevFull && !*prevLineVerbose) || (prevFull && int8(seg[0]) > 0) {
			*prevLineVerbose = false
			out.Write(seg)
		} else {
			*prevLineVerbose = true
		}
	}
}
