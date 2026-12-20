package engine

import (
	"encoding/json"
	"sync"
	"sync/atomic"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// SSEEvent is one server-sent event ready to write to a device stream.
type SSEEvent struct {
	ID   int64
	Type contract.EventType
	Data []byte
}

type sseClient struct {
	ch     chan SSEEvent
	closed bool
	// Number of events written since the latest WhatsApp catch-up hint,
	// including that hint. Zero if none. The hub is the only writer.
	hintDepth int
}

// SSEHub fans out device-scoped events to open GET /v1/events streams.
type SSEHub struct {
	mu      sync.Mutex
	seq     atomic.Int64
	clients map[contract.DeviceID]map[*sseClient]struct{}
}

// NewSSEHub returns an initialized SSEHub.
func NewSSEHub() *SSEHub {
	return &SSEHub{
		clients: make(map[contract.DeviceID]map[*sseClient]struct{}),
	}
}

// NextID returns the next global SSE sequence number.
func (h *SSEHub) NextID() int64 { return h.seq.Add(1) }

// Subscribe registers a new stream for deviceID and returns its event channel
// and an unsubscribe function.
func (h *SSEHub) Subscribe(deviceID contract.DeviceID) (<-chan SSEEvent, func()) {
	c := &sseClient{ch: make(chan SSEEvent, 32)}
	h.mu.Lock()
	if h.clients[deviceID] == nil {
		h.clients[deviceID] = make(map[*sseClient]struct{})
	}
	h.clients[deviceID][c] = struct{}{}
	h.mu.Unlock()

	unsub := func() {
		h.mu.Lock()
		if set, ok := h.clients[deviceID]; ok {
			delete(set, c)
			if len(set) == 0 {
				delete(h.clients, deviceID)
			}
		}
		if !c.closed {
			c.closed = true
			close(c.ch)
		}
		h.mu.Unlock()
	}
	return c.ch, unsub
}

// Publish sends a JSON-marshaled event to all open streams for deviceID.
// If a slow consumer's buffer is full, its stream is closed so the client
// reconnects and resynchronizes from the hello snapshot instead of silently
// losing call or SMS updates.
func (h *SSEHub) Publish(deviceID contract.DeviceID, eventType contract.EventType, payload any) {
	data, err := json.Marshal(payload)
	if err != nil {
		return
	}
	h.PublishRaw(deviceID, eventType, data)
}

// PublishRaw sends a pre-marshaled JSON payload to all open streams for deviceID.
func (h *SSEHub) PublishRaw(deviceID contract.DeviceID, eventType contract.EventType, data []byte) {
	h.publishRaw(deviceID, eventType, data, "")
}

func (h *SSEHub) publishRaw(deviceID contract.DeviceID, eventType contract.EventType, data []byte, kind contract.WhatsAppEventKind) {
	ev := SSEEvent{
		ID:   h.NextID(),
		Type: eventType,
		Data: data,
	}
	h.mu.Lock()
	set := h.clients[deviceID]
	for c := range set {
		if c.closed {
			continue
		}
		// The phone fetches every change since its cursor after any chat
		// or message hint. Coalesce only when a previous hint is still in
		// this subscriber's queue. Leave room for calls and texts.
		queued := len(c.ch)
		hint := kind == contract.WhatsAppEventChat || kind == contract.WhatsAppEventMessage
		if queued >= cap(c.ch)/2 {
			if kind == contract.WhatsAppEventTyping || (hint && c.hintDepth > 0 && c.hintDepth <= queued) {
				continue
			}
		}
		select {
		case c.ch <- ev:
			if hint {
				c.hintDepth = 1
			} else if c.hintDepth > 0 && c.hintDepth <= queued {
				c.hintDepth++
			} else {
				c.hintDepth = 0
			}
		default:
			delete(set, c)
			c.closed = true
			close(c.ch)
		}
	}
	if len(set) == 0 {
		delete(h.clients, deviceID)
	}
	h.mu.Unlock()
}

// DisconnectDevice immediately closes all open SSE streams for deviceID (used
// on device revocation).
func (h *SSEHub) DisconnectDevice(deviceID contract.DeviceID) {
	h.mu.Lock()
	set := h.clients[deviceID]
	delete(h.clients, deviceID)
	for c := range set {
		if !c.closed {
			c.closed = true
			close(c.ch)
		}
	}
	h.mu.Unlock()
}

// CloseAll immediately closes every open SSE stream (used during graceful
// server shutdown so handlers return promptly instead of waiting out the
// shutdown timeout).
func (h *SSEHub) CloseAll() {
	h.mu.Lock()
	all := h.clients
	h.clients = make(map[contract.DeviceID]map[*sseClient]struct{})
	for _, set := range all {
		for c := range set {
			if !c.closed {
				c.closed = true
				close(c.ch)
			}
		}
	}
	h.mu.Unlock()
}
