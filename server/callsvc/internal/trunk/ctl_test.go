package trunk

import (
	"bytes"
	"context"
	"crypto/md5"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// startFakeAsteriskCtl runs an AF_UNIX mock speaking Asterisk 22's netconsole
// wire protocol: greeting "<host>/<pid>/<version>\n", request
// "cli quit after <cmd>\x00", then response and close.
func startFakeAsteriskCtl(t testing.TB, handler func(conn net.Conn, command string)) string {
	t.Helper()
	sock := filepath.Join(t.TempDir(), "asterisk.ctl")
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatalf("listen unix: %v", err)
	}
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			wg.Add(1)
			go func(c net.Conn) {
				defer wg.Done()
				defer c.Close()
				_, _ = c.Write([]byte("demo-pbx/1234/Asterisk 22.0.0\n"))
				var buf [512]byte
				n, err := c.Read(buf[:])
				if err != nil || n == 0 {
					return
				}
				raw := buf[:n]
				if !bytes.HasPrefix(raw, []byte(cliQuitAfterPrefix)) || raw[len(raw)-1] != 0 {
					return
				}
				cmd := string(raw[len(cliQuitAfterPrefix) : len(raw)-1])
				handler(c, cmd)
			}(conn)
		}
	}()
	t.Cleanup(func() {
		_ = ln.Close()
		wg.Wait()
	})
	return sock
}

func TestControlSocketSpeaksNetconsoleAndFiltersVerboseLines(t *testing.T) {
	const contactsOutput = "  Contact:  pixel-aaaa/sip:pixel-aaaa 0123456789 Avail 1.235\n\nObjects found: 1\n"
	var gotCmds []string
	var mu sync.Mutex
	sock := startFakeAsteriskCtl(t, func(c net.Conn, cmd string) {
		mu.Lock()
		gotCmds = append(gotCmds, cmd)
		mu.Unlock()
		switch cmd {
		case "pjsip show contacts":
			// Interleave unsolicited Asterisk verbose lines (leading byte >= 0x80),
			// including one split across two writes, to verify ast_remotecontrol parity.
			_, _ = c.Write([]byte("\x83  == Remote UNIX connection\n"))
			_, _ = c.Write([]byte("\x82  -- partial verbose "))
			_, _ = c.Write([]byte("continuation\n"))
			_, _ = c.Write([]byte(contactsOutput))
		default:
			_, _ = c.Write([]byte("No such command\n"))
		}
	})

	out, err := runControlSocket(context.Background(), sock, "pjsip show contacts")
	if err != nil || string(out) != contactsOutput {
		t.Fatalf("runControlSocket = %q, %v", string(out), err)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(gotCmds) != 1 || gotCmds[0] != "pjsip show contacts" {
		t.Fatalf("commands = %q", gotCmds)
	}
}

func TestControlSocketPixelCheckMatchesCLISemantics(t *testing.T) {
	a := "pixel-" + strings.Repeat("b", 32)
	ip := netip.MustParseAddr("192.168.10.5")
	uri := "sip:" + a + "@" + ip.String() + ":32000;transport=TLS"
	hash := fmt.Sprintf("%x", md5.Sum([]byte(uri)))
	exp := time.Now().Add(60 * time.Second).Unix()
	db := fmt.Sprintf(`/registrar/contact/%s;@%s: {"endpoint":"%s","uri":"%s","expiration_time":"%d","prune_on_boot":"yes","call_id":"opaque"}`, a, hash, a, uri, exp) + "\n1 results found.\n"
	var mu sync.Mutex
	rtt := "1.235"
	sock := startFakeAsteriskCtl(t, func(c net.Conn, cmd string) {
		mu.Lock()
		curRTT := rtt
		mu.Unlock()
		switch cmd {
		case "database show registrar/contact":
			_, _ = c.Write([]byte(db))
		case "pjsip show contacts":
			_, _ = c.Write([]byte(fmt.Sprintf("  Contact:  %s/sip:pixel-bbbb %s Avail  %s\n\nObjects found: 1\n", a, hash[:10], curRTT)))
		}
	})

	pixel := &Pixel{ControlSocket: sock, IP: ip}
	ticks := time.Duration(0)
	elapsed := func() time.Duration { return ticks }

	// First check observes contact without changed-RTT proof yet.
	if peer, _ := pixel.Check(a, elapsed); peer != "" {
		t.Fatalf("first check admitted without RTT change: %q", peer)
	}
	// Second check with unchanged RTT still refuses admission.
	ticks = 5 * time.Second
	if peer, _ := pixel.Check(a, elapsed); peer != "" {
		t.Fatalf("unchanged RTT admitted: %q", peer)
	}
	// Changed RTT proves fresh OPTIONS qualification and admits the exact peer.
	mu.Lock()
	rtt = "1.410"
	mu.Unlock()
	ticks = 10 * time.Second
	peer, id := pixel.Check(a, elapsed)
	if peer != "192.168.10.5:32000" || id != hash+"/opaque" {
		t.Fatalf("admitted peer=%q id=%q", peer, id)
	}
}

func TestControlSocketErrorsTimeoutAndCaps(t *testing.T) {
	// Rejected connection banner (e.g. AST_MAX_CONNECTS) fails closed without leaking text.
	rejectSock := filepath.Join(t.TempDir(), "reject.ctl")
	ln, err := net.Listen("unix", rejectSock)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		_, _ = c.Write([]byte("No more connections allowed +31612345678\n"))
		_ = c.Close()
	}()
	t.Cleanup(func() { _ = ln.Close() })

	_, err = runControlSocket(context.Background(), rejectSock, "pjsip show contacts")
	if err == nil || strings.Contains(err.Error(), "31612345678") {
		t.Fatalf("expected scrubbed rejection error, got %v", err)
	}

	// Timeout returns context.DeadlineExceeded.
	hangSock := startFakeAsteriskCtl(t, func(c net.Conn, _ string) {
		time.Sleep(500 * time.Millisecond)
	})
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancel()
	if _, err := runControlSocket(ctx, hangSock, "pjsip show contacts"); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("timeout err = %v, want DeadlineExceeded", err)
	}

	// Oversized response fails closed.
	bigSock := startFakeAsteriskCtl(t, func(c net.Conn, _ string) {
		chunk := bytes.Repeat([]byte("a"), 65536)
		for range 20 {
			if _, err := c.Write(chunk); err != nil {
				return
			}
		}
	})
	if _, err := runControlSocket(context.Background(), bigSock, "pjsip show contacts"); err == nil {
		t.Fatal("expected oversized response error")
	}

	// Invalid commands (newline, NUL, too long) are rejected locally before dialing.
	for _, bad := range []string{"", "a\nb", "a\x00b", strings.Repeat("x", maxControlCommandBytes)} {
		if _, err := runControlSocket(context.Background(), hangSock, bad); err == nil {
			t.Fatalf("expected invalid command error for len=%d", len(bad))
		}
	}
}

func BenchmarkControlSocketVsExec(b *testing.B) {
	const sample = "Objects found: 1\n"
	sock := startFakeAsteriskCtl(b, func(c net.Conn, _ string) {
		_, _ = c.Write([]byte(sample))
	})
	b.Run("ControlSocket", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			out, err := runControlSocket(context.Background(), sock, "pjsip show contacts")
			if err != nil || string(out) != sample {
				b.Fatalf("out=%q err=%v", string(out), err)
			}
		}
	})
	b.Run("SubprocessExec", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			if _, err := execRunner(context.Background(), "/bin/echo", sample); err != nil {
				b.Fatal(err)
			}
		}
	})
}

func TestRestartGracefullySendsOneCommand(t *testing.T) {
	var mu sync.Mutex
	var got []string
	sock := startFakeAsteriskCtl(t, func(c net.Conn, cmd string) {
		mu.Lock()
		got = append(got, cmd)
		mu.Unlock()
	})
	if err := (Asterisk{ControlSocket: sock}).RestartGracefully(context.Background()); err != nil {
		t.Fatalf("RestartGracefully: %v", err)
	}
	mu.Lock()
	if len(got) != 1 || got[0] != "core restart gracefully" {
		t.Errorf("commands %q", got)
	}
	mu.Unlock()

	// Through a runner: asterisk -rx with the same command and default binary.
	var args []string
	run := func(_ context.Context, name string, a ...string) ([]byte, error) {
		args = append([]string{name}, a...)
		return nil, nil
	}
	if err := (Asterisk{Run: run}).RestartGracefully(context.Background()); err != nil {
		t.Fatalf("RestartGracefully default binary: %v", err)
	}
	if strings.Join(args, "|") != "asterisk|-rx|core restart gracefully" {
		t.Errorf("default runner args %q", args)
	}
	if err := (Asterisk{Binary: "/opt/asterisk", Run: run}).RestartGracefully(context.Background()); err != nil {
		t.Fatalf("RestartGracefully via runner: %v", err)
	}
	if strings.Join(args, "|") != "/opt/asterisk|-rx|core restart gracefully" {
		t.Errorf("runner args %q", args)
	}

	// Asterisk not running.
	if err := (Asterisk{ControlSocket: filepath.Join(t.TempDir(), "gone.ctl")}).RestartGracefully(context.Background()); err == nil {
		t.Error("no error without Asterisk")
	}

	// Exit errors never leak CLI output.
	exitErr := exec.Command("sh", "-c", "echo '+31612345678 secret' ; exit 1").Run()
	var ee *exec.ExitError
	if errors.As(exitErr, &ee) {
		err := (Asterisk{Run: func(context.Context, string, ...string) ([]byte, error) {
			return []byte("Unable to connect +31612345678\n"), exitErr
		}}).RestartGracefully(context.Background())
		if err == nil || err.Error() != "asterisk -rx: exit status 1" {
			t.Fatalf("scrubbed exit err = %v", err)
		}
	}
}

func TestAbortShutdownSendsOneCommand(t *testing.T) {
	var mu sync.Mutex
	var got []string
	sock := startFakeAsteriskCtl(t, func(c net.Conn, cmd string) {
		mu.Lock()
		got = append(got, cmd)
		mu.Unlock()
	})
	if err := (Asterisk{ControlSocket: sock}).AbortShutdown(context.Background()); err != nil {
		t.Fatalf("AbortShutdown: %v", err)
	}
	mu.Lock()
	if len(got) != 1 || got[0] != "core abort shutdown" {
		t.Errorf("commands %q", got)
	}
	mu.Unlock()
	var args []string
	run := func(_ context.Context, name string, a ...string) ([]byte, error) {
		args = append([]string{name}, a...)
		return nil, nil
	}
	if err := (Asterisk{Binary: "/opt/asterisk", Run: run}).AbortShutdown(context.Background()); err != nil {
		t.Fatalf("AbortShutdown via runner: %v", err)
	}
	if strings.Join(args, "|") != "/opt/asterisk|-rx|core abort shutdown" {
		t.Errorf("runner args %q", args)
	}
}
