package receptionist

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

// Audio on the line: signed 16-bit little-endian mono at 16 kHz (Asterisk's
// slin16), in 20 ms frames.
const (
	LineRate      = 16000
	FrameDuration = 20 * time.Millisecond
	FrameBytes    = LineRate * 2 * int(FrameDuration/time.Millisecond) / 1000 // 640
)

// MediaStart is Asterisk's MEDIA_START event: the first message on a media
// connection.
type MediaStart struct {
	ConnectionID     string `json:"connection_id"`
	Channel          string `json:"channel"`
	ChannelID        string `json:"channel_id"`
	Format           string `json:"format"`
	OptimalFrameSize int    `json:"optimal_frame_size"`
	PtimeMS          int    `json:"ptime"`
}

// MediaEvent is one message from Asterisk after MEDIA_START: caller audio, or
// a control event such as MEDIA_XOFF, MEDIA_XON, STATUS or DTMF_END.
type MediaEvent struct {
	Audio []byte            // a binary frame (caller audio); nil for events
	Name  string            // the event name for text messages
	Data  map[string]string // the event's fields, as text
}

// MediaConn is the application side of one chan_websocket media connection
// (Asterisk 22.8 or later, "server" connection type: link-callsvc connects to
// Asterisk's own HTTP server at /media/<connection id>).
//
// Control commands are sent in the format Asterisk used for MEDIA_START (JSON
// when the channel was created with transport_data f(json), plain text
// otherwise).
type MediaConn struct {
	ws    *wsock.Conn
	json  bool
	Start MediaStart

	closeOnce sync.Once
	pending   []MediaEvent // events read while waiting for MEDIA_START
}

// MediaURL is the WebSocket URL of a connection id on Asterisk's HTTP server,
// for example http://127.0.0.1:8088 → ws://127.0.0.1:8088/media/<id>.
//
// The media endpoint has no authentication of its own (the connection id is
// the only secret), so only loopback addresses are accepted.
func MediaURL(asteriskHTTP, connectionID string) (string, error) {
	u, err := url.Parse(asteriskHTTP)
	if err != nil {
		return "", errors.New("media: bad asterisk url")
	}
	switch u.Scheme {
	case "http", "ws":
		u.Scheme = "ws"
	default:
		return "", fmt.Errorf("media: scheme %q not allowed (loopback http only)", u.Scheme)
	}
	host := u.Hostname()
	if ip := net.ParseIP(host); !(strings.EqualFold(host, "localhost") || (ip != nil && ip.IsLoopback())) {
		return "", fmt.Errorf("media: host %q must be loopback", host)
	}
	if connectionID == "" || strings.ContainsAny(connectionID, "/?#% ") {
		return "", errors.New("media: bad connection id")
	}
	u.Path = strings.TrimRight(u.Path, "/") + "/media/" + connectionID
	u.RawQuery = ""
	return u.String(), nil
}

// DialMedia connects to a media channel's connection id and waits for
// MEDIA_START. It refuses any format other than slin16 in 640-byte frames.
func DialMedia(ctx context.Context, asteriskHTTP, connectionID string) (*MediaConn, error) {
	wsURL, err := MediaURL(asteriskHTTP, connectionID)
	if err != nil {
		return nil, err
	}
	ws, err := wsock.Dial(ctx, wsURL, wsock.DialOptions{Subprotocols: []string{"media"}, WriteTimeout: 2 * time.Second})
	if err != nil {
		return nil, fmt.Errorf("media connect: %w", err)
	}
	m := &MediaConn{ws: ws}

	stop := context.AfterFunc(ctx, func() { _ = ws.SetReadDeadline(time.Unix(1, 0)) })
	defer stop()
	for {
		op, data, err := ws.ReadMessage()
		if err != nil {
			_ = ws.Close()
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, fmt.Errorf("media: waiting for MEDIA_START: %w", err)
		}
		if op == wsock.Binary {
			continue // audio can race ahead of MEDIA_START; nothing to do with it yet
		}
		ev, isJSON := parseMediaEvent(data)
		if ev.Name != "MEDIA_START" {
			m.pending = append(m.pending, ev)
			continue
		}
		m.json = isJSON
		m.Start = MediaStart{
			ConnectionID: ev.Data["connection_id"],
			Channel:      ev.Data["channel"],
			ChannelID:    ev.Data["channel_id"],
			Format:       ev.Data["format"],
		}
		m.Start.OptimalFrameSize, _ = strconv.Atoi(ev.Data["optimal_frame_size"])
		m.Start.PtimeMS, _ = strconv.Atoi(ev.Data["ptime"])
		if m.Start.Format != "slin16" {
			_ = m.Hangup()
			return nil, fmt.Errorf("media: format %q, want slin16", m.Start.Format)
		}
		if m.Start.OptimalFrameSize != 0 && m.Start.OptimalFrameSize != FrameBytes {
			_ = m.Hangup()
			return nil, fmt.Errorf("media: frame size %d, want %d", m.Start.OptimalFrameSize, FrameBytes)
		}
		if !stop() { // ctx ended: its past deadline may land after any clearing
			_ = ws.Close()
			return nil, ctx.Err()
		}
		_ = ws.SetReadDeadline(time.Time{})
		return m, nil
	}
}

// parseMediaEvent reads a JSON ({"event":...}) or plain-text
// ("NAME key:value ...") control message.
func parseMediaEvent(data []byte) (MediaEvent, bool) {
	trimmed := strings.TrimSpace(string(data))
	if strings.HasPrefix(trimmed, "{") {
		var raw map[string]any
		if err := json.Unmarshal([]byte(trimmed), &raw); err == nil {
			ev := MediaEvent{Data: map[string]string{}}
			for k, v := range raw {
				switch x := v.(type) {
				case string:
					ev.Data[k] = x
				case float64:
					ev.Data[k] = strconv.FormatFloat(x, 'f', -1, 64)
				case bool:
					ev.Data[k] = strconv.FormatBool(x)
				}
			}
			ev.Name = ev.Data["event"]
			return ev, true
		}
	}
	fields := strings.Fields(trimmed)
	ev := MediaEvent{Data: map[string]string{}}
	if len(fields) == 0 {
		return ev, false
	}
	ev.Name = fields[0]
	for _, f := range fields[1:] {
		if k, v, ok := strings.Cut(f, ":"); ok {
			ev.Data[k] = v
		} else {
			ev.Data["correlation_id"] = f
		}
	}
	return ev, false
}

// Read returns the next caller audio frame or control event. It returns an
// error when the connection ends: Asterisk closes it when the media channel is
// hung up (the caller left or the engine removed it).
func (m *MediaConn) Read() (MediaEvent, error) {
	if len(m.pending) > 0 {
		ev := m.pending[0]
		m.pending = m.pending[1:]
		return ev, nil
	}
	op, data, err := m.ws.ReadMessage()
	if err != nil {
		return MediaEvent{}, err
	}
	if op == wsock.Binary {
		return MediaEvent{Audio: data}, nil
	}
	ev, _ := parseMediaEvent(data)
	return ev, nil
}

// WriteAudio sends audio for the caller. Asterisk plays whole frames only: len
// must be a multiple of FrameBytes.
func (m *MediaConn) WriteAudio(pcm []byte) error {
	if len(pcm) == 0 || len(pcm)%FrameBytes != 0 {
		return fmt.Errorf("media: %d bytes is not a whole number of frames", len(pcm))
	}
	return m.ws.WriteMessage(wsock.Binary, pcm)
}

func (m *MediaConn) command(name string) error {
	if m.json {
		b, _ := json.Marshal(map[string]string{"command": name})
		return m.ws.WriteMessage(wsock.Text, b)
	}
	return m.ws.WriteMessage(wsock.Text, []byte(name))
}

// Flush drops the audio Asterisk has queued for the caller (barge-in).
func (m *MediaConn) Flush() error { return m.command("FLUSH_MEDIA") }

// Hangup hangs up the media channel (only the WebSocket leg; the caller's
// channel stays wherever the engine bridged it) and closes the connection.
func (m *MediaConn) Hangup() error {
	err := m.command("HANGUP")
	_ = m.Close()
	return err
}

// Close closes the connection. Asterisk then hangs up the media channel.
func (m *MediaConn) Close() error {
	var err error
	m.closeOnce.Do(func() { err = m.ws.Close() })
	return err
}
