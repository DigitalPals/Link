package engine

import (
	"context"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// One active line. The readiness hint only changes playout and presentation,
// never admission, SIP answers, hangups, or the Pixel's own media watchdog.
type mediaGate struct {
	call   contract.CallID
	dialog voice.Token
	ready  chan struct{}
	timer  *time.Timer
	start  time.Duration
}

func (e *Engine) mediaSignals() bool {
	v, ok := e.cfg.Mobile.(interface{ MediaSignals() bool })
	return ok && v.MediaSignals()
}

func (e *Engine) inboundDialogLocked(id contract.CallID) voice.Token {
	if pc := e.pixelCalls[id]; pc != nil {
		return voice.MediaDialog(pc.sipCallID)
	}
	return ""
}

func (e *Engine) outboundDialog(ctx context.Context, trunk string) voice.Token {
	if !e.mediaSignals() {
		return ""
	}
	source, ok := e.ari.(interface {
		SIPDialog(context.Context, string) (string, error)
	})
	if !ok {
		return ""
	}
	lookup, cancel := context.WithTimeout(ctx, 250*time.Millisecond)
	defer cancel()
	id, err := source.SIPDialog(lookup, trunk)
	if err != nil || id == "" {
		e.log.Warn("outbound media dialog unavailable")
		return ""
	}
	return voice.MediaDialog(id)
}

// Arm inbound before answering and outbound after learning its dialog.
// Older Gateways have no extra delay.
func (e *Engine) armMediaLocked(c *store.Call, dialog voice.Token) <-chan struct{} {
	if !dialog.Valid() || !e.mediaSignals() {
		c.AudioPending = false // No signal to wait for, even if expected at join.
		return nil
	}
	g := &mediaGate{call: c.ID, dialog: dialog, ready: make(chan struct{}), start: e.elapsed()}
	c.AudioPending = true
	e.mediaGate = g
	// The Pixel's own 8s setup watchdog still tears down broken media. A
	// lost HTTPS notification alone must not silence an otherwise good call.
	g.timer = time.AfterFunc(9*time.Second, func() { e.releaseMedia(g, dialog) })
	return g.ready
}

func (e *Engine) MediaReady(dialog voice.Token) bool {
	return e.releaseMedia(nil, dialog)
}

func (e *Engine) releaseMedia(timeout *mediaGate, dialog voice.Token) bool {
	e.mu.Lock()
	g := e.mediaGate
	if g == nil || g.dialog != dialog || (timeout != nil && g != timeout) || e.baseCtx.Err() != nil {
		e.mu.Unlock()
		return false
	}
	c := e.state.Calls[g.call]
	if c == nil || !c.State.Active() {
		e.mu.Unlock()
		return false
	}
	// A retried notification after a lost response is harmless.
	if !c.AudioPending {
		e.mu.Unlock()
		return true
	}
	g.timer.Stop()
	c.AudioPending = false
	close(g.ready)
	if tr := e.callTraces[c.ID]; tr != nil {
		ms := max((e.elapsed() - g.start).Milliseconds(), 0)
		tr.mediaWaitMs = &ms
		tr.mediaTimeout = timeout != nil
	}
	var views []sseCallMsg
	if c.State == contract.StateConnected || c.State == contract.StateAnswering {
		c.Version++
		views = e.allViewsLocked(c)
		e.saveAsyncLocked("mediaReady", store.DomainState)
	}
	e.mu.Unlock()
	if timeout != nil {
		e.log.Warn("gateway audio acknowledgement timed out")
	}
	for _, m := range views {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	return true
}
