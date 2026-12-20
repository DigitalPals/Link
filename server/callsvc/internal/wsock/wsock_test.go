package wsock

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRoundTripHeadersSubprotocolAndClose(t *testing.T) {
	gotKey := make(chan string, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotKey <- r.Header.Get("Authorization")
		c, err := Upgrade(w, r, "media")
		if err != nil {
			return
		}
		defer c.Close()
		for {
			op, data, err := c.ReadMessage()
			if err != nil {
				return
			}
			if string(data) == "bye" {
				_ = c.CloseWith(4001, "done")
				return
			}
			_ = c.WriteMessage(op, data)
		}
	}))
	defer srv.Close()

	h := http.Header{}
	h.Set("Authorization", "Bearer secret-value")
	c, err := Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http")+"/media/abc", DialOptions{Header: h, Subprotocols: []string{"media"}})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if k := <-gotKey; k != "Bearer secret-value" {
		t.Fatalf("header %q", k)
	}
	if c.Subprotocol() != "media" {
		t.Fatalf("subprotocol %q", c.Subprotocol())
	}
	big := bytes.Repeat([]byte{7}, 70000) // 64-bit length
	for _, m := range []struct {
		op   int
		data []byte
	}{{Text, []byte("hello")}, {Binary, make([]byte, 640)}, {Binary, big}, {Text, bytes.Repeat([]byte("x"), 300)}} {
		if err := c.WriteMessage(m.op, m.data); err != nil {
			t.Fatal(err)
		}
		op, data, err := c.ReadMessage()
		if err != nil || op != m.op || !bytes.Equal(data, m.data) {
			t.Fatalf("echo op=%d len=%d err=%v", op, len(data), err)
		}
	}
	_ = c.WriteMessage(Text, []byte("bye"))
	_, _, err = c.ReadMessage()
	var ce *CloseError
	if !errors.As(err, &ce) || ce.Code != 4001 || ce.Reason != "done" {
		t.Fatalf("close: %v", err)
	}
}

func TestDialRefusedAndCancelled(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow" {
			time.Sleep(500 * time.Millisecond)
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	base := "ws" + strings.TrimPrefix(srv.URL, "http")
	_, err := Dial(context.Background(), base+"/media/x", DialOptions{})
	var he *HandshakeError
	if !errors.As(err, &he) || he.Status != 404 {
		t.Fatalf("want 404 handshake error, got %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	start := time.Now()
	if _, err := Dial(ctx, base+"/slow", DialOptions{}); err == nil || time.Since(start) > time.Second {
		t.Fatalf("cancel took %v, err %v", time.Since(start), err)
	}
	if _, err := Dial(context.Background(), "http://x/", DialOptions{}); err == nil {
		t.Fatal("http scheme accepted")
	}
	if _, err := Dial(context.Background(), base+"/", DialOptions{Header: http.Header{"X": {"a\r\nb"}}}); err == nil {
		t.Fatal("header injection accepted")
	}
}

func TestCloseUnblocksReader(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		_, _, _ = c.ReadMessage()
	}))
	defer srv.Close()
	c, err := Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), DialOptions{})
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { _, _, err := c.ReadMessage(); done <- err }()
	time.Sleep(20 * time.Millisecond)
	_ = c.Close()
	_ = c.Close()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("reader still blocked after Close")
	}
}

// TestPingAndIdleTimeout: with pings answered, an idle timeout never fires;
// when the peer stops answering, ReadMessage fails within it.
func TestPingAndIdleTimeout(t *testing.T) {
	stall := make(chan struct{})
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		for {
			select {
			case <-stall:
				<-release
				return
			default:
			}
			if _, _, err := c.ReadMessage(); err != nil {
				return
			}
		}
	}))
	defer srv.Close()
	defer close(release)
	c, err := Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), DialOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetIdleTimeout(200 * time.Millisecond)
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		tk := time.NewTicker(40 * time.Millisecond)
		defer tk.Stop()
		for {
			select {
			case <-stop:
				return
			case <-tk.C:
				_ = c.Ping()
			}
		}
	}()
	readErr := make(chan error, 1)
	go func() { _, _, err := c.ReadMessage(); readErr <- err }()
	select {
	case err := <-readErr:
		t.Fatalf("read failed while pongs came: %v", err)
	case <-time.After(600 * time.Millisecond):
	}
	close(stall)
	_ = c.WriteMessage(Text, []byte("wake")) // the server sees the stall after its next message
	start := time.Now()
	select {
	case err := <-readErr:
		var ne interface{ Timeout() bool }
		if !errors.As(err, &ne) || !ne.Timeout() {
			t.Fatalf("read error %v, want a timeout", err)
		}
		if d := time.Since(start); d > time.Second {
			t.Fatalf("noticed after %v", d)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a silent peer was never noticed")
	}
}

// cancelOnClear cancels the dial's context the moment Dial clears the
// handshake deadline, and waits (briefly) for the cancel's own deadline.
type cancelOnClear struct {
	net.Conn
	cancel context.CancelFunc
	poked  chan struct{}
	once   sync.Once
}

func (c *cancelOnClear) SetDeadline(t time.Time) error {
	if t.IsZero() {
		err := c.Conn.SetDeadline(t)
		c.once.Do(func() {
			c.cancel()
			select {
			case <-c.poked:
			case <-time.After(200 * time.Millisecond):
			}
		})
		return err
	}
	if t.Before(time.Now()) {
		defer func() {
			select {
			case c.poked <- struct{}{}:
			default:
			}
		}()
	}
	return c.Conn.SetDeadline(t)
}

// TestDialCancelledAtTheEnd: a context that ends as the handshake
// finishes never leaves a connection with a past deadline: Dial either
// fails with the context's error or returns a connection that works.
func TestDialCancelledAtTheEnd(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.Close()
		for {
			op, data, err := c.ReadMessage()
			if err != nil {
				return
			}
			_ = c.WriteMessage(op, data)
		}
	}))
	defer srv.Close()
	for i := 0; i < 5; i++ {
		ctx, cancel := context.WithCancel(context.Background())
		c, err := Dial(ctx, "ws"+strings.TrimPrefix(srv.URL, "http"), DialOptions{
			NetDial: func(ctx context.Context, network, addr string) (net.Conn, error) {
				var d net.Dialer
				nc, err := d.DialContext(ctx, network, addr)
				if err != nil {
					return nil, err
				}
				return &cancelOnClear{Conn: nc, cancel: cancel, poked: make(chan struct{}, 1)}, nil
			},
		})
		cancel()
		if err != nil {
			if !errors.Is(err, context.Canceled) {
				t.Fatalf("dial: %v", err)
			}
			continue
		}
		if err := c.WriteMessage(Text, []byte("ping")); err != nil {
			t.Fatalf("write on a returned connection: %v", err)
		}
		if _, data, err := c.ReadMessage(); err != nil || string(data) != "ping" {
			t.Fatalf("read on a returned connection: %q %v", data, err)
		}
		_ = c.Close()
	}
}

// rawServer upgrades, writes raw bytes, then hands back what the client
// sent (raw) after the frames.
func rawServer(t *testing.T, frames []byte, got chan<- []byte) *httptest.Server {
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r, "")
		if err != nil {
			return
		}
		defer c.conn.Close()
		if _, err := c.conn.Write(frames); err != nil {
			return
		}
		_ = c.conn.SetReadDeadline(time.Now().Add(time.Second))
		buf := make([]byte, 64)
		n, _ := io.ReadAtLeast(c.br, buf, 2)
		got <- buf[:n]
	}))
}

// TestInvalidControlFrames: a fragmented or over-long control frame is a
// protocol error, and a close frame with a 1-byte payload is answered with
// an empty close payload (a 1-byte one is invalid).
func TestInvalidControlFrames(t *testing.T) {
	for _, tc := range []struct {
		name  string
		frame []byte
	}{
		{"fragmented ping", []byte{0x09, 0x00}},
		{"long ping", append([]byte{0x89, 126, 0, 126}, make([]byte, 126)...)},
		{"fragmented close", []byte{0x08, 0x02, 0x03, 0xe8}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got := make(chan []byte, 1)
			srv := rawServer(t, tc.frame, got)
			defer srv.Close()
			c, err := Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), DialOptions{})
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
			_, _, err = c.ReadMessage()
			var ce *CloseError
			if err == nil || errors.As(err, &ce) || !strings.Contains(err.Error(), "control frame") {
				t.Fatalf("read: %v, want a protocol error", err)
			}
		})
	}

	got := make(chan []byte, 1)
	srv := rawServer(t, []byte{0x88, 0x01, 0x03}, got)
	defer srv.Close()
	c, err := Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), DialOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	var ce *CloseError
	if _, _, err := c.ReadMessage(); !errors.As(err, &ce) || ce.Code != 1005 {
		t.Fatalf("read: %v", err)
	}
	echo := <-got
	if len(echo) < 2 || echo[0] != 0x88 || echo[1]&0x7f != 0 {
		t.Fatalf("close echo % x, want an empty close", echo)
	}
}

// cancelAtFirstDeadline ends the context when Dial sets its first
// handshake deadline, and lets a past deadline (the cancel's) land before
// that deadline does: the order a cancel in the window between the two
// could give.
type cancelAtFirstDeadline struct {
	net.Conn
	cancel context.CancelFunc
	poked  chan struct{}
	once   sync.Once
}

func (c *cancelAtFirstDeadline) SetDeadline(t time.Time) error {
	if !t.IsZero() && t.Before(time.Now()) {
		err := c.Conn.SetDeadline(t)
		select {
		case c.poked <- struct{}{}:
		default:
		}
		return err
	}
	if !t.IsZero() {
		c.once.Do(func() {
			c.cancel()
			select {
			case <-c.poked:
			case <-time.After(200 * time.Millisecond):
			}
		})
	}
	return c.Conn.SetDeadline(t)
}

// TestDialCancelledBeforeTheHandshakeDeadline: a context that ends as Dial
// sets the handshake deadline still stops the handshake at once, even with
// a peer that never answers.
func TestDialCancelledBeforeTheHandshakeDeadline(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer c.Close() // never answers
		}
	}()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, err := Dial(ctx, "ws://"+ln.Addr().String()+"/", DialOptions{
			NetDial: func(ctx context.Context, network, addr string) (net.Conn, error) {
				var d net.Dialer
				nc, err := d.DialContext(ctx, network, addr)
				if err != nil {
					return nil, err
				}
				return &cancelAtFirstDeadline{Conn: nc, cancel: cancel, poked: make(chan struct{}, 1)}, nil
			},
		})
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("dial: %v, want context.Canceled", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("a cancelled Dial waited for the 15 s handshake deadline")
	}
}
