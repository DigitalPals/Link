package engine

import (
	"context"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Picking up (call-service-api.md 4.16 "Picking up", docs/receptionist.md):
// a phone takes a call over from the assistant.
//
// The first pickup wins under e.mu: the call moves assistant -> answering
// with that phone as owner (every other phone answered_elsewhere), the
// phone gets join instructions as after an answer, and the bridge gets a
// receptionist.HandOver: the assistant says one short line and stops
// listening, then the caller hears the ringing tone. The phone's join leg
// takes the screened-answer path (completeScreenedBridge), so the owner's part
// is connected and recorded exactly as after a put-through; it waits for
// the hand-over line first, so the owner never talks over it. Once the leg is
// bridged the media leg is hung up and Run ends with put_through. When the
// leg fails or doesn't come within the join timeout, the shared
// screened-answer paths take the call back to the assistant
// (screeningBackLocked), which tells the bridge (handOverAnswerLocked) and
// the assistant carries on; the phones may pick up again.

// pickupRun is one pickup in progress (assistantRun.pickup, under e.mu).
type pickupRun struct {
	device   contract.DeviceID
	at       time.Time     // when it won (wall clock)
	result   chan bool     // to the bridge, buffered 1, sent once
	said     chan struct{} // closed when the bridge has said its line
	saidOnce sync.Once
}

func (p *pickupRun) markSaid() { p.saidOnce.Do(func() { close(p.said) }) }

// pickupSayWait bounds how long a phone whose leg arrived waits for the
// hand-over line; the bridge cuts the line 8 s after the pickup.
const pickupSayWait = 9 * time.Second

// HandOvers implements receptionist.HandOverSource.
func (r *assistantRun) HandOvers() <-chan receptionist.HandOver { return r.handOverCh() }

func (r *assistantRun) handOverCh() chan receptionist.HandOver {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.handOvers == nil {
		r.handOvers = make(chan receptionist.HandOver, 1)
	}
	return r.handOvers
}

// PickupCall is POST /v1/calls/{call_id}/pickup: deviceID takes the call
// over from the assistant. It answers like AnswerCall.
func (e *Engine) PickupCall(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID) (contract.AnswerResponse, *APIError) {
	if !callID.Valid() {
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if _, visible := c.Devices[deviceID]; !visible {
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	switch {
	case c.State == contract.StateEnded:
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrCallEnded, "call has already ended")
	case c.Direction != contract.DirectionInbound || c.Assistant == nil:
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "the assistant doesn't have this call")
	case c.State == contract.StateAnswering || c.State == contract.StateConnected:
		if c.OwnerDeviceID != deviceID {
			e.mu.Unlock()
			return contract.AnswerResponse{}, apiErr(contract.ErrAnsweredElsewhere, "another device took this call")
		}
		// A repeat: the same join while answering (also once the leg came,
		// while it waits for the hand-over line), none once connected.
		view, _ := c.ViewFor(deviceID)
		var join *contract.JoinInstructions
		if c.State == contract.StateAnswering && c.JoinToken != "" && c.JoinExpiresAt != nil {
			join = &contract.JoinInstructions{Extension: contract.JoinExtension(c.JoinToken), ExpiresAt: c.JoinExpiresAt.UTC().Truncate(time.Second)}
		}
		e.mu.Unlock()
		return contract.AnswerResponse{Call: view, Join: join}, nil
	case !contract.Pickable(c.State):
		// The screened ring (answer that instead), or still connecting.
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "call cannot be picked up in its current state")
	}
	if !e.ariConnected {
		e.mu.Unlock()
		return contract.AnswerResponse{}, retryAPIErr(contract.ErrServiceUnavailable, "asterisk ARI is not connected", 5*time.Second)
	}
	r := e.assistants[c.ID]
	if r == nil || !r.claimed || r.finishing || r.ctx.Err() != nil {
		// The assistant is ending the call (after a failure the caller
		// hears the congestion tone first): no phone can take it now.
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "call cannot be picked up in its current state")
	}

	now := e.now()
	e.stopTimerLocked(c.ID)
	joinToken := contract.NewJoinToken()
	joinExp := ceilSec(now.Add(e.cfg.JoinTimeout))
	c.State = contract.StateAnswering
	c.OwnerDeviceID = deviceID
	c.RingExpiresAt = nil
	c.JoinToken = joinToken
	c.JoinExpiresAt = &joinExp
	c.JoinUsed = false
	c.Version++
	e.settleAssistantRelationsLocked(c) // this phone answered, every other answered_elsewhere
	e.markAnswerClaimLocked(c.ID, e.elapsed())

	p := &pickupRun{device: deviceID, at: time.Now(), result: make(chan bool, 1), said: make(chan struct{})}
	r.pickup = p
	ch := r.handOverCh()
	select {
	case <-ch: // one whose result came before the bridge read it
	default:
	}
	select {
	case ch <- receptionist.HandOver{Result: p.result, Said: p.markSaid}:
	default:
	}

	e.startTimerLocked(c.ID, e.cfg.JoinTimeout, func() { e.onJoinTimeout(c.ID) })
	views := e.allViewsLocked(c)
	winner, _ := c.ViewFor(deviceID)
	e.saveAsyncLocked("PickupCall", store.DomainState)
	e.mu.Unlock()

	for _, m := range views {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	e.log.Info("assistant call picked up", "call_id", callID, "winner_device_id", deviceID)
	return contract.AnswerResponse{Call: winner, Join: &contract.JoinInstructions{Extension: contract.JoinExtension(joinToken), ExpiresAt: joinExp}}, nil
}

// handOverAnswerLocked tells the bridge whether the phone that picked the
// call up is connected, once. It goes with every put-through answer
// (putThroughAnswerLocked): connected, back to the assistant, or the end.
func (e *Engine) handOverAnswerLocked(r *assistantRun, connected bool) {
	p := r.pickup
	if p == nil {
		return
	}
	r.pickup = nil
	p.result <- connected
	if !connected {
		p.markSaid() // a leg waiting for the line stops waiting
	}
}

// pickupJoin connects the leg of a phone that picked the call up once the
// hand-over line has been said, in its own goroutine (ARI events go on
// meanwhile). It returns false when the call isn't a pickup still waiting
// for its line: the caller then connects the leg at once.
func (e *Engine) pickupJoin(callID contract.CallID, devChanID string) bool {
	e.mu.RLock()
	r := e.assistants[callID]
	var p *pickupRun
	if r != nil {
		p = r.pickup
	}
	e.mu.RUnlock()
	if p == nil || e.baseCtx.Err() != nil {
		return false
	}
	select {
	case <-p.said:
		return false
	default:
	}
	e.wg.Add(1)
	go func() {
		defer e.wg.Done()
		t := time.NewTimer(time.Until(p.at.Add(pickupSayWait)))
		defer t.Stop()
		select {
		case <-p.said:
		case <-r.ctx.Done():
		case <-t.C:
			e.log.Info("pickup: the hand-over line took too long; connecting the phone", "call_id", callID)
		case <-e.baseCtx.Done():
			return
		}
		// A failed pickup, the call's end or a newer pickup has dealt with
		// this leg meanwhile.
		e.mu.RLock()
		c := e.state.Calls[callID]
		still := c != nil && c.State == contract.StateAnswering && c.DeviceChannelID == devChanID
		e.mu.RUnlock()
		if !still {
			return
		}
		ctx, cancel := context.WithTimeout(e.baseCtx, 10*time.Second)
		defer cancel()
		e.completeScreenedBridge(ctx, callID, devChanID)
	}()
	return true
}
