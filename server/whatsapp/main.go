package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"syscall"
)

func main() {
	os.Exit(runCLI(os.Args[1:], os.Stdin, os.Stdout, os.Stderr))
}

func runCLI(args []string, stdin io.Reader, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		printUsage(stderr)
		return exitUsage
	}
	switch args[0] {
	case "serve":
		return runServeCLI(args[1:], stderr)
	case "status":
		return runStatusCLI(args[1:], stdout, stderr)
	case "qr":
		return runQRCLI(args[1:], stdout, stderr)
	case "send-test":
		return runSendTestCLI(args[1:], stdin, stdout, stderr)
	case "version", "-v", "--version":
		_, _ = fmt.Fprintln(stdout, serviceVersion)
		return exitOK
	case "-h", "--help", "help":
		printUsage(stderr)
		return exitOK
	default:
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: unknown command")
		printUsage(stderr)
		return exitUsage
	}
}

func printUsage(w io.Writer) {
	_, _ = fmt.Fprintln(w, `Usage: link-whatsapp <command> [options]

Commands:
  serve [--db PATH] [--socket PATH] [--bridge-socket PATH]
      Run the WhatsApp service with root-only control and bridge Unix sockets.
  status [--socket PATH]
      Print private fixed service state as JSON.
  qr [--socket PATH] [--timeout DURATION]
      When unpaired, write a fresh WhatsApp linking QR PNG to stdout.
  send-test [--socket PATH] [--wait DURATION]
      Read one canonical E.164 line from stdin (never argv), send one fixed
      test message, and wait bounded for a matched delivery/read receipt.
  version
      Print binary version.`)
}

func runServeCLI(args []string, stderr io.Writer) int {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	// Ensure all created directories, SQLite files, WAL/SHM, and socket are private.
	syscall.Umask(0o077)

	// Production control socket strictly requires root peer credentials (UID 0).
	return runServeWithContext(ctx, args, 0, stderr)
}

func runServeWithContext(ctx context.Context, args []string, allowedUID uint32, stderr io.Writer) int {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	dbPath := fs.String("db", defaultDBPath, "")
	socketPath := fs.String("socket", defaultSocketPath, "")
	// The bridge socket for link-callsvc lives beside the control socket
	// (/run/link-whatsapp/bridge.sock in production).
	bridgePath := fs.String("bridge-socket", "", "")
	if err := fs.Parse(args); err != nil || fs.NArg() != 0 {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: invalid_request")
		return exitUsage
	}
	if *bridgePath == "" {
		*bridgePath = defaultBridgeSocket(*socketPath)
	}

	secrets, err := loadSecretConfigFromEnv()
	if err != nil {
		writeCLIError(stderr, err)
		return exitError
	}

	st, err := openSessionStore(ctx, *dbPath, secrets.dbKeyHex)
	if err != nil {
		writeCLIError(stderr, err)
		return exitError
	}

	svc, err := newService(ctx, serviceOptions{
		store:    st,
		identity: secrets.identity,
	})
	if err != nil {
		_ = st.Close()
		writeCLIError(stderr, err)
		return exitError
	}

	ctrl, err := startControlServer(*socketPath, allowedUID, svc)
	if err != nil {
		_ = svc.Close()
		writeCLIError(stderr, err)
		return exitError
	}

	// The bridge has the same root-only peer check as the control socket.
	bridge, err := startBridgeServer(*bridgePath, allowedUID, svc)
	if err != nil {
		shutCtx, cancel := context.WithTimeout(context.Background(), defaultShutdownTimeout)
		_ = ctrl.Shutdown(shutCtx)
		cancel()
		_ = svc.Close()
		writeCLIError(stderr, err)
		return exitError
	}

	<-ctx.Done()

	// End long polls and background work first, so the servers drain.
	svc.stopping()
	shutCtx, cancel := context.WithTimeout(context.Background(), defaultShutdownTimeout)
	_ = bridge.Shutdown(shutCtx)
	_ = ctrl.Shutdown(shutCtx)
	cancel()
	_ = svc.Close()
	return exitOK
}

func runStatusCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("status", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	socketPath := fs.String("socket", defaultSocketPath, "")
	if err := fs.Parse(args); err != nil || fs.NArg() != 0 {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: invalid_request")
		return exitUsage
	}
	res, err := clientGetStatus(context.Background(), *socketPath)
	if err != nil {
		writeCLIError(stderr, err)
		return exitError
	}
	return writeJSONLine(stdout, stderr, res, exitOK)
}

func runQRCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("qr", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	socketPath := fs.String("socket", defaultSocketPath, "")
	timeout := fs.Duration("timeout", defaultQRTimeout, "")
	if err := fs.Parse(args); err != nil || fs.NArg() != 0 || *timeout <= 0 || *timeout > maxQRTimeout {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: invalid_request")
		return exitUsage
	}
	pngBytes, err := clientGetQRPNG(context.Background(), *socketPath, *timeout)
	if err != nil {
		writeCLIError(stderr, err)
		return exitCodeForError(err)
	}
	if _, err := stdout.Write(pngBytes); err != nil {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: internal_error")
		return exitError
	}
	return exitOK
}

func runSendTestCLI(args []string, stdin io.Reader, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("send-test", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	socketPath := fs.String("socket", defaultSocketPath, "")
	wait := fs.Duration("wait", defaultReceiptWait, "")
	if err := fs.Parse(args); err != nil {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: invalid_request")
		return exitUsage
	}
	if fs.NArg() != 0 {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: send-test reads a single E.164 line from stdin, not arguments")
		return exitUsage
	}
	if *wait <= 0 || *wait > maxReceiptWait {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: invalid_request")
		return exitUsage
	}
	recipient, _, err := readSingleE164Line(stdin)
	if err != nil {
		writeCLIError(stderr, err)
		return exitUsage
	}
	res, err := clientSendTest(context.Background(), *socketPath, recipient, *wait)
	if err != nil {
		if ae, ok := asAPIError(err); ok {
			if ae.Code == ErrCodeDuplicateBlocked {
				_ = writeJSONLine(stdout, stderr, res, exitDuplicateBlocked)
				writeCLIError(stderr, err)
				return exitDuplicateBlocked
			}
			if ae.Code == ErrCodeSendUncertain {
				_ = writeJSONLine(stdout, stderr, res, exitError)
				writeCLIError(stderr, err)
				return exitError
			}
		}
		writeCLIError(stderr, err)
		return exitCodeForError(err)
	}
	if res.Status == string(TestSendDelivered) || res.Status == string(TestSendRead) {
		return writeJSONLine(stdout, stderr, res, exitOK)
	}
	if res.Status == string(TestSendSent) {
		return writeJSONLine(stdout, stderr, res, exitReceiptTimeout)
	}
	return writeJSONLine(stdout, stderr, res, exitError)
}

func writeJSONLine(stdout, stderr io.Writer, v any, okCode int) int {
	b, err := json.Marshal(v)
	if err != nil {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: internal_error")
		return exitError
	}
	b = append(b, '\n')
	if _, err := stdout.Write(b); err != nil {
		_, _ = fmt.Fprintln(stderr, "link-whatsapp: internal_error")
		return exitError
	}
	return okCode
}

func writeCLIError(stderr io.Writer, err error) {
	if ae, ok := asAPIError(err); ok {
		_, _ = fmt.Fprintf(stderr, "link-whatsapp: %s\n", ae.Code)
		return
	}
	_, _ = fmt.Fprintln(stderr, "link-whatsapp: internal_error")
}

func exitCodeForError(err error) int {
	ae, ok := asAPIError(err)
	if !ok {
		return exitError
	}
	switch ae.Code {
	case ErrCodeInvalidRequest, ErrCodeInvalidRecipient:
		return exitUsage
	case ErrCodeAlreadyPaired, ErrCodeNotReady, ErrCodeAccountMismatch, ErrCodeRecipientNotFound:
		return exitStateConflict
	case ErrCodeDuplicateBlocked:
		return exitDuplicateBlocked
	default:
		return exitError
	}
}
