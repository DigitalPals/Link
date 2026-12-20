// Package fakeline is a stand-in for Asterisk's chan_websocket media channel,
// for tests and offline rehearsals. It serves /media/<connection id>, sends
// MEDIA_START, plays the caller's audio in real time (silence in between),
// and plays what the application sends the way Asterisk does: a queue of
// 20 ms frames taken one per tick, FLUSH_MEDIA, MEDIA_XOFF/XON and HANGUP.
// Both sides are recorded on one timeline.
package fakeline

import (
	"encoding/binary"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

const (
	FrameBytes = 640
	Frame      = 20 * time.Millisecond
	xoffFrames = 900
	xonFrames  = 800
	maxFrames  = 1000
)

// Options configures a Line.
type Options struct {
	ConnectionID string // default "test-connection"
	PlainText    bool   // control messages in the deprecated plain-text format
	Format       string // default "slin16"
	FrameSize    int    // default 640
	// HeardRMS: an assistant frame counts as heard (AssistantQuietFor,
	// LastHeard) when its RMS is above this. 0: any frame that isn't all
	// zeros, which room tone under the assistant's audio would always be.
	HeardRMS int
}

// Line is one fake media channel. It accepts one connection.
type Line struct {
	opts Options

	mu        sync.Mutex
	conn      *wsock.Conn
	caller    []byte   // caller audio still to send
	queue     [][]byte // assistant frames waiting to play
	xoff      bool
	callerT   []byte // timeline: what the caller said, 16 kHz
	assistT   []byte // timeline: what the caller heard
	commands  []string
	received  int // assistant frames received
	dropped   int // bytes dropped as partial frames
	lastHeard time.Time
	heardAny  bool
	started   time.Time
	connected chan struct{}
	done      chan struct{}
	closeOnce sync.Once
}

// New makes a line.
func New(opts Options) *Line {
	if opts.ConnectionID == "" {
		opts.ConnectionID = "test-connection"
	}
	if opts.Format == "" {
		opts.Format = "slin16"
	}
	if opts.FrameSize == 0 {
		opts.FrameSize = FrameBytes
	}
	return &Line{opts: opts, connected: make(chan struct{}), done: make(chan struct{})}
}

// ConnectionID is the id to dial.
func (l *Line) ConnectionID() string { return l.opts.ConnectionID }

// ServeHTTP accepts the media connection at /media/<connection id>.
func (l *Line) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/media/"+l.opts.ConnectionID {
		http.Error(w, "WebSocket instance not found", http.StatusNotFound)
		return
	}
	l.mu.Lock()
	if l.conn != nil {
		l.mu.Unlock()
		http.Error(w, "Another websocket connection exists for this connection id", http.StatusConflict)
		return
	}
	l.mu.Unlock()
	c, err := wsock.Upgrade(w, r, "media")
	if err != nil {
		return
	}
	l.mu.Lock()
	l.conn = c
	l.started = time.Now()
	l.mu.Unlock()

	if l.opts.PlainText {
		_ = c.WriteMessage(wsock.Text, []byte("MEDIA_START connection_id:"+l.opts.ConnectionID+" channel:WebSocket/"+l.opts.ConnectionID+
			" channel_id:fake-1 format:"+l.opts.Format+" optimal_frame_size:"+itoa(l.opts.FrameSize)+" ptime:20 passthrough:false unbuffered:false"))
	} else {
		b, _ := json.Marshal(map[string]any{
			"event": "MEDIA_START", "connection_id": l.opts.ConnectionID, "channel": "WebSocket/" + l.opts.ConnectionID,
			"channel_id": "fake-1", "format": l.opts.Format, "optimal_frame_size": l.opts.FrameSize, "ptime": 20,
			"passthrough": false, "unbuffered": false, "channel_variables": map[string]string{},
		})
		_ = c.WriteMessage(wsock.Text, b)
	}
	close(l.connected)

	go l.clock()
	for {
		op, data, err := c.ReadMessage()
		if err != nil {
			l.end()
			return
		}
		if op == wsock.Binary {
			l.mu.Lock()
			l.received += len(data) / FrameBytes
			l.dropped += len(data) % FrameBytes
			for i := 0; i+FrameBytes <= len(data); i += FrameBytes {
				if len(l.queue) < maxFrames {
					l.queue = append(l.queue, append([]byte(nil), data[i:i+FrameBytes]...))
				}
			}
			if !l.xoff && len(l.queue) >= xoffFrames {
				l.xoff = true
				l.sendEvent("MEDIA_XOFF")
			}
			l.mu.Unlock()
			continue
		}
		cmd := string(data)
		if strings.HasPrefix(strings.TrimSpace(cmd), "{") {
			var m map[string]any
			if json.Unmarshal(data, &m) == nil {
				cmd, _ = m["command"].(string)
			}
		}
		l.mu.Lock()
		l.commands = append(l.commands, cmd)
		switch cmd {
		case "FLUSH_MEDIA":
			l.queue = nil
		}
		l.mu.Unlock()
		if cmd == "HANGUP" {
			l.end()
			return
		}
	}
}

func itoa(n int) string {
	b, _ := json.Marshal(n)
	return string(b)
}

// sendEvent sends an event; called with mu held.
func (l *Line) sendEvent(name string) {
	if l.opts.PlainText {
		_ = l.conn.WriteMessage(wsock.Text, []byte(name+" channel_id:fake-1"))
		return
	}
	b, _ := json.Marshal(map[string]string{"event": name, "channel_id": "fake-1"})
	_ = l.conn.WriteMessage(wsock.Text, b)
}

// clock plays both sides, one frame per 20 ms, until the line ends.
func (l *Line) clock() {
	t := time.NewTicker(Frame)
	defer t.Stop()
	next := time.Now().Add(Frame)
	for {
		select {
		case <-l.done:
			return
		case <-t.C:
		}
		// Catch up if a tick was late, so the timeline stays real time.
		for !next.After(time.Now()) {
			next = next.Add(Frame)
			if !l.step() {
				return
			}
		}
	}
}

func (l *Line) step() bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	select {
	case <-l.done:
		return false
	default:
	}
	frame := make([]byte, FrameBytes)
	if len(l.caller) > 0 {
		n := copy(frame, l.caller)
		l.caller = l.caller[n:]
	}
	l.callerT = append(l.callerT, frame...)
	if err := l.conn.WriteMessage(wsock.Binary, frame); err != nil {
		go l.end()
		return false
	}

	heard := make([]byte, FrameBytes)
	if len(l.queue) > 0 {
		copy(heard, l.queue[0])
		l.queue = l.queue[1:]
		if !l.quiet(heard) {
			l.lastHeard = time.Now()
			l.heardAny = true
		}
	}
	l.assistT = append(l.assistT, heard...)
	if l.xoff && len(l.queue) < xonFrames {
		l.xoff = false
		l.sendEvent("MEDIA_XON")
	}
	return true
}

// quiet reports whether a frame is below what counts as heard.
func (l *Line) quiet(f []byte) bool {
	if l.opts.HeardRMS > 0 {
		var sum int64
		for i := 0; i+1 < len(f); i += 2 {
			v := int64(int16(binary.LittleEndian.Uint16(f[i:])))
			sum += v * v
		}
		thr := int64(l.opts.HeardRMS)
		return sum/int64(len(f)/2) <= thr*thr
	}
	for _, b := range f {
		if b != 0 {
			return false
		}
	}
	return true
}

// Say queues caller audio (16 kHz slin16) to be sent in real time.
func (l *Line) Say(pcm []byte) {
	l.mu.Lock()
	l.caller = append(l.caller, pcm...)
	l.mu.Unlock()
}

// CallerBusy reports whether caller audio is still being sent.
func (l *Line) CallerBusy() bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.caller) > 0
}

// AssistantQuietFor is how long the caller has heard no assistant audio, and
// whether they have heard any at all.
func (l *Line) AssistantQuietFor() (time.Duration, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if !l.heardAny {
		return 0, false
	}
	for _, f := range l.queue {
		if !l.quiet(f) {
			return 0, true
		}
	}
	return time.Since(l.lastHeard), true
}

// LastHeard is when the caller last heard assistant audio.
func (l *Line) LastHeard() time.Time {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.lastHeard
}

// Hangup is the caller hanging up: the media connection closes.
func (l *Line) Hangup() { l.end() }

func (l *Line) end() {
	l.closeOnce.Do(func() {
		close(l.done)
		l.mu.Lock()
		c := l.conn
		l.mu.Unlock()
		if c != nil {
			_ = c.CloseWith(1001, "")
		}
	})
}

// Connected is closed once the application has connected.
func (l *Line) Connected() <-chan struct{} { return l.connected }

// Done is closed when the line has ended.
func (l *Line) Done() <-chan struct{} { return l.done }

// Commands are the control commands received, in order.
func (l *Line) Commands() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]string(nil), l.commands...)
}

// Received is the number of whole assistant frames received, and the bytes
// that were dropped for not filling a frame.
func (l *Line) Received() (frames, droppedBytes int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.received, l.dropped
}

// Queued is the number of assistant frames waiting to play.
func (l *Line) Queued() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.queue)
}

// Heard is everything the caller heard (16 kHz), on the line's timeline.
func (l *Line) Heard() []byte {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]byte(nil), l.assistT...)
}

// Tracks returns both sides on one timeline: what the caller said and what
// they heard, each 16 kHz, the same length.
func (l *Line) Tracks() (caller, assistant []byte) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]byte(nil), l.callerT...), append([]byte(nil), l.assistT...)
}

// Started is when the application connected.
func (l *Line) Started() time.Time {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.started
}

// Mix adds two 16-bit tracks (with clipping) into one.
func Mix(a, b []byte) []byte {
	n := max(len(a), len(b))
	out := make([]byte, n&^1)
	for i := 0; i+1 < len(out); i += 2 {
		var s int32
		if i+1 < len(a) {
			s += int32(int16(binary.LittleEndian.Uint16(a[i:])))
		}
		if i+1 < len(b) {
			s += int32(int16(binary.LittleEndian.Uint16(b[i:])))
		}
		s = min(max(s, -32768), 32767)
		binary.LittleEndian.PutUint16(out[i:], uint16(int16(s)))
	}
	return out
}
