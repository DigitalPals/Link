// Package wsock is a small RFC 6455 WebSocket implementation on the standard
// library: a client for ws:// and wss:// (headers and subprotocols) and a
// server-side upgrade for local fakes and tests.
//
// One goroutine may read while any number write: writes are serialised.
// Header values (such as an API key) are only ever written to the socket;
// nothing in this package logs them or puts them in an error.
package wsock

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const guid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// Opcodes for data messages.
const (
	Text   = 0x1
	Binary = 0x2
)

const (
	opContinuation = 0x0
	opClose        = 0x8
	opPing         = 0x9
	opPong         = 0xA
)

// MaxMessageBytes bounds one received message.
const MaxMessageBytes = 8 << 20

// CloseError is returned by ReadMessage when the peer sends a close frame.
type CloseError struct {
	Code   int
	Reason string
}

func (e *CloseError) Error() string {
	if e.Reason == "" {
		return fmt.Sprintf("websocket closed (%d)", e.Code)
	}
	return fmt.Sprintf("websocket closed (%d): %s", e.Code, e.Reason)
}

// HandshakeError is returned by Dial when the server refuses the upgrade.
type HandshakeError struct {
	Status int
}

func (e *HandshakeError) Error() string {
	return fmt.Sprintf("websocket handshake status %d", e.Status)
}

// Conn is one WebSocket connection.
type Conn struct {
	conn     net.Conn
	br       *bufio.Reader
	client   bool // client frames are masked
	protocol string

	writeMu      sync.Mutex
	writeTimeout time.Duration
	closeOnce    sync.Once

	// idleTimeout, when set, bounds the wait for each frame in ReadMessage
	// (pongs count), so a dead peer is noticed; see SetIdleTimeout.
	idleTimeout atomic.Int64
}

// DialOptions configures Dial.
type DialOptions struct {
	Header       http.Header
	Subprotocols []string
	TLSConfig    *tls.Config // optional; ServerName is filled in from the URL
	WriteTimeout time.Duration
	// NetDial, when set, opens the TCP connection (TLS goes over it for
	// wss://). For tests.
	NetDial func(ctx context.Context, network, addr string) (net.Conn, error)
}

// Dial opens a client connection to a ws:// or wss:// URL. The handshake obeys
// ctx; after it returns, ctx no longer affects the connection.
func Dial(ctx context.Context, rawURL string, opts DialOptions) (*Conn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, errors.New("websocket: bad url")
	}
	var secure bool
	switch u.Scheme {
	case "ws":
	case "wss":
		secure = true
	default:
		return nil, fmt.Errorf("websocket: unsupported scheme %q", u.Scheme)
	}
	hostPort := u.Host
	if u.Port() == "" {
		port := "80"
		if secure {
			port = "443"
		}
		hostPort = net.JoinHostPort(u.Hostname(), port)
	}

	var nc net.Conn
	if secure {
		cfg := &tls.Config{MinVersion: tls.VersionTLS12}
		if opts.TLSConfig != nil {
			cfg = opts.TLSConfig.Clone()
		}
		if cfg.ServerName == "" {
			cfg.ServerName = u.Hostname()
		}
		if opts.NetDial != nil {
			var raw net.Conn
			if raw, err = opts.NetDial(ctx, "tcp", hostPort); err == nil {
				tc := tls.Client(raw, cfg)
				if err = tc.HandshakeContext(ctx); err != nil {
					_ = raw.Close()
				}
				nc = tc
			}
		} else {
			d := tls.Dialer{Config: cfg}
			nc, err = d.DialContext(ctx, "tcp", hostPort)
		}
	} else if opts.NetDial != nil {
		nc, err = opts.NetDial(ctx, "tcp", hostPort)
	} else {
		var d net.Dialer
		nc, err = d.DialContext(ctx, "tcp", hostPort)
	}
	if err != nil {
		return nil, fmt.Errorf("websocket dial %s: %w", u.Host, stripURLError(err))
	}

	// Let ctx cancel the handshake. The deadline goes first: set after the
	// cancel's past one, it would undo a cancel that came in between.
	if dl, ok := ctx.Deadline(); ok {
		_ = nc.SetDeadline(dl)
	} else {
		_ = nc.SetDeadline(time.Now().Add(15 * time.Second))
	}
	stop := context.AfterFunc(ctx, func() { _ = nc.SetDeadline(time.Unix(1, 0)) })
	defer stop()

	var keyBytes [16]byte
	if _, err := rand.Read(keyBytes[:]); err != nil {
		_ = nc.Close()
		return nil, err
	}
	key := base64.StdEncoding.EncodeToString(keyBytes[:])

	var req strings.Builder
	req.WriteString("GET " + u.RequestURI() + " HTTP/1.1\r\n")
	req.WriteString("Host: " + u.Host + "\r\n")
	req.WriteString("Upgrade: websocket\r\nConnection: Upgrade\r\n")
	req.WriteString("Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n")
	if len(opts.Subprotocols) > 0 {
		req.WriteString("Sec-WebSocket-Protocol: " + strings.Join(opts.Subprotocols, ", ") + "\r\n")
	}
	for k, vals := range opts.Header {
		for _, v := range vals {
			if strings.ContainsAny(k+v, "\r\n") {
				_ = nc.Close()
				return nil, errors.New("websocket: invalid header")
			}
			req.WriteString(k + ": " + v + "\r\n")
		}
	}
	req.WriteString("\r\n")
	if _, err := io.WriteString(nc, req.String()); err != nil {
		_ = nc.Close()
		return nil, fmt.Errorf("websocket handshake: %w", ctxErr(ctx, err))
	}

	br := bufio.NewReaderSize(nc, 64*1024)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodGet})
	if err != nil {
		_ = nc.Close()
		return nil, fmt.Errorf("websocket handshake: %w", ctxErr(ctx, err))
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		_ = resp.Body.Close()
		_ = nc.Close()
		return nil, &HandshakeError{Status: resp.StatusCode}
	}
	sum := sha1.Sum([]byte(key + guid))
	if resp.Header.Get("Sec-WebSocket-Accept") != base64.StdEncoding.EncodeToString(sum[:]) {
		_ = nc.Close()
		return nil, errors.New("websocket handshake: bad Sec-WebSocket-Accept")
	}
	// Stop the cancel first: once it ran, it may set its past deadline
	// after any clearing here, and the socket would be dead.
	if !stop() {
		_ = nc.Close()
		return nil, ctx.Err()
	}
	_ = nc.SetDeadline(time.Time{})
	wt := opts.WriteTimeout
	if wt <= 0 {
		wt = 5 * time.Second
	}
	return &Conn{conn: nc, br: br, client: true, protocol: resp.Header.Get("Sec-WebSocket-Protocol"), writeTimeout: wt}, nil
}

func ctxErr(ctx context.Context, err error) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return err
}

// stripURLError keeps url.Error (with a full URL) out of errors.
func stripURLError(err error) error {
	var ue *url.Error
	if errors.As(err, &ue) && ue.Err != nil {
		return ue.Err
	}
	return err
}

// Upgrade turns a server-side HTTP request into a WebSocket connection. When
// subprotocol is not empty and the client offered it, it is selected.
func Upgrade(w http.ResponseWriter, r *http.Request, subprotocol string) (*Conn, error) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") || r.Header.Get("Sec-WebSocket-Key") == "" {
		http.Error(w, "websocket upgrade required", http.StatusBadRequest)
		return nil, errors.New("websocket: not an upgrade request")
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "no hijack", http.StatusInternalServerError)
		return nil, errors.New("websocket: response does not support hijacking")
	}
	selected := ""
	if subprotocol != "" {
		for _, p := range strings.Split(r.Header.Get("Sec-WebSocket-Protocol"), ",") {
			if strings.TrimSpace(p) == subprotocol {
				selected = subprotocol
			}
		}
	}
	nc, rw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	sum := sha1.Sum([]byte(r.Header.Get("Sec-WebSocket-Key") + guid))
	var b strings.Builder
	b.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
	b.WriteString("Sec-WebSocket-Accept: " + base64.StdEncoding.EncodeToString(sum[:]) + "\r\n")
	if selected != "" {
		b.WriteString("Sec-WebSocket-Protocol: " + selected + "\r\n")
	}
	b.WriteString("\r\n")
	if _, err := rw.WriteString(b.String()); err != nil {
		_ = nc.Close()
		return nil, err
	}
	if err := rw.Flush(); err != nil {
		_ = nc.Close()
		return nil, err
	}
	_ = nc.SetDeadline(time.Time{})
	return &Conn{conn: nc, br: rw.Reader, protocol: selected, writeTimeout: 5 * time.Second}, nil
}

// Subprotocol is the protocol the server selected.
func (c *Conn) Subprotocol() string { return c.protocol }

// SetReadDeadline sets the deadline for the next ReadMessage.
func (c *Conn) SetReadDeadline(t time.Time) error { return c.conn.SetReadDeadline(t) }

// SetIdleTimeout makes ReadMessage fail when no frame at all (data, ping or
// pong) arrives for d; 0 turns it off. With Ping sent more often than d, a
// peer that is gone without a word (a half-open TCP connection) is noticed
// within d. While it is on, ReadMessage sets the read deadline itself.
func (c *Conn) SetIdleTimeout(d time.Duration) {
	c.idleTimeout.Store(int64(d))
	if d <= 0 {
		_ = c.conn.SetReadDeadline(time.Time{})
	}
}

// Ping sends a ping frame; the peer answers with a pong, which ReadMessage
// takes in silence.
func (c *Conn) Ping() error {
	return c.writeFrame(opPing, nil)
}

// ReadMessage returns the next text or binary message. Pings are answered.
// A close frame from the peer returns *CloseError.
func (c *Conn) ReadMessage() (opcode int, data []byte, err error) {
	var msg []byte
	var msgOp byte
	for {
		fin, op, payload, err := c.readFrame()
		if err != nil {
			return 0, nil, err
		}
		switch op {
		case opPing:
			_ = c.writeFrame(opPong, payload)
			continue
		case opPong:
			continue
		case opClose:
			ce := &CloseError{Code: 1005}
			var echo []byte // a 1-byte close payload is invalid: echo none
			if len(payload) >= 2 {
				ce.Code = int(binary.BigEndian.Uint16(payload[:2]))
				ce.Reason = string(payload[2:])
				echo = payload[:2]
			}
			c.closeOnce.Do(func() {
				_ = c.writeFrame(opClose, echo)
			})
			return 0, nil, ce
		case Text, Binary:
			if msgOp != 0 {
				return 0, nil, errors.New("websocket: data frame inside a fragmented message")
			}
			msgOp = op
			msg = payload
		case opContinuation:
			if msgOp == 0 {
				return 0, nil, errors.New("websocket: unexpected continuation frame")
			}
			if len(msg)+len(payload) > MaxMessageBytes {
				return 0, nil, errors.New("websocket: message too large")
			}
			msg = append(msg, payload...)
		default:
			return 0, nil, fmt.Errorf("websocket: unknown opcode 0x%x", op)
		}
		if fin {
			return int(msgOp), msg, nil
		}
	}
}

func (c *Conn) readFrame() (fin bool, opcode byte, payload []byte, err error) {
	if d := time.Duration(c.idleTimeout.Load()); d > 0 {
		_ = c.conn.SetReadDeadline(time.Now().Add(d))
	}
	var hdr [2]byte
	if _, err = io.ReadFull(c.br, hdr[:]); err != nil {
		return false, 0, nil, err
	}
	fin = hdr[0]&0x80 != 0
	opcode = hdr[0] & 0x0f
	masked := hdr[1]&0x80 != 0
	length := uint64(hdr[1] & 0x7f)
	switch length {
	case 126:
		var ext [2]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = binary.BigEndian.Uint64(ext[:])
	}
	if length > MaxMessageBytes {
		return false, 0, nil, fmt.Errorf("websocket: frame too large (%d bytes)", length)
	}
	// RFC 6455 5.5: control frames are never fragmented and carry at most
	// 125 bytes.
	if opcode&0x8 != 0 && (!fin || length > 125) {
		return false, 0, nil, fmt.Errorf("websocket: invalid control frame (opcode 0x%x)", opcode)
	}
	var mask [4]byte
	if masked {
		if _, err = io.ReadFull(c.br, mask[:]); err != nil {
			return false, 0, nil, err
		}
	}
	payload = make([]byte, length)
	if _, err = io.ReadFull(c.br, payload); err != nil {
		return false, 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return fin, opcode, payload, nil
}

// WriteMessage sends one text or binary message.
func (c *Conn) WriteMessage(opcode int, data []byte) error {
	if opcode != Text && opcode != Binary {
		return errors.New("websocket: bad opcode")
	}
	return c.writeFrame(byte(opcode), data)
}

func (c *Conn) writeFrame(opcode byte, payload []byte) error {
	return c.writeFrameTimeout(opcode, payload, c.writeTimeout)
}

func (c *Conn) writeFrameTimeout(opcode byte, payload []byte, timeout time.Duration) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()

	n := len(payload)
	frame := make([]byte, 0, n+14)
	frame = append(frame, 0x80|opcode)
	var maskBit byte
	if c.client {
		maskBit = 0x80
	}
	switch {
	case n < 126:
		frame = append(frame, maskBit|byte(n))
	case n <= 0xffff:
		frame = append(frame, maskBit|126, byte(n>>8), byte(n))
	default:
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(n))
		frame = append(frame, maskBit|127)
		frame = append(frame, ext[:]...)
	}
	if c.client {
		var mask [4]byte
		if _, err := rand.Read(mask[:]); err != nil {
			return err
		}
		frame = append(frame, mask[:]...)
		start := len(frame)
		frame = append(frame, payload...)
		for i := 0; i < n; i++ {
			frame[start+i] ^= mask[i%4]
		}
	} else {
		frame = append(frame, payload...)
	}
	_ = c.conn.SetWriteDeadline(time.Now().Add(timeout))
	_, err := c.conn.Write(frame)
	return err
}

// Close sends a close frame (best effort) and closes the socket. It is safe to
// call more than once and from any goroutine; a blocked ReadMessage returns.
func (c *Conn) Close() error {
	return c.CloseWith(1000, "")
}

// CloseWith closes with a status code and a short reason.
func (c *Conn) CloseWith(code int, reason string) error {
	c.closeOnce.Do(func() {
		p := make([]byte, 2, 2+len(reason))
		binary.BigEndian.PutUint16(p, uint16(code))
		p = append(p, reason...)
		_ = c.writeFrameTimeout(opClose, p, 500*time.Millisecond)
	})
	return c.conn.Close()
}
