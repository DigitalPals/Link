package engine

import (
	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Transcribing one call (call-service-api.md 4.14, "Transcribing one
// call"; contract.TranscribeAllowed, contract.TranscribeRefusal).
//
// Each call takes its transcribe value from the transcripts setting when
// it is created (handleInboundStart, startAssistantAtOnceLocked,
// PlaceCall), so a later change of the setting doesn't touch it. A phone
// may change it for one call: on at any time while the call is active, off
// only until the call connects. Turning it on while the call is connected
// starts the recording at once; its transcript covers the call from then.

// transcribeLockedMessage is the message of the 409 transcribe_locked
// (fixture error_transcribe_locked.json).
const transcribeLockedMessage = "this call is being recorded: it can't stop until it ends"

// SetCallTranscribe sets whether a call is recorded for a transcript, as
// deviceID asks, and returns the call as that device sees it now.
//
// The checks, in order: a call the device can't see, or whose transcribe it
// may not change (contract.TranscribeAllowed; once a phone answered or
// picked the call up, only that phone), is 404 not_found; then
// contract.TranscribeRefusal (409 call_ended, 409 transcribe_locked). The
// same value answers the current view and changes nothing. A change raises
// the version, is saved in the background like every call transition, and
// sends a call event to every device that sees the call.
func (e *Engine) SetCallTranscribe(deviceID contract.DeviceID, callID contract.CallID, enabled bool) (contract.TranscribeResponse, *APIError) {
	if !callID.Valid() {
		return contract.TranscribeResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.TranscribeResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	devState, visible := c.Devices[deviceID]
	owned := c.State == contract.StateAnswering || c.State == contract.StateConnected
	if !visible || !contract.TranscribeAllowed(devState) || (owned && deviceID != c.OwnerDeviceID) {
		// Once a phone took the call, only that phone decides: never one
		// whose relation still says it rings or the assistant has it.
		e.mu.Unlock()
		return contract.TranscribeResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	switch contract.TranscribeRefusal(c.State, c.Transcribe, enabled) {
	case "":
	case contract.ErrCallEnded:
		e.mu.Unlock()
		return contract.TranscribeResponse{}, apiErr(contract.ErrCallEnded, "call has already ended")
	case contract.ErrTranscribeLocked:
		e.mu.Unlock()
		return contract.TranscribeResponse{}, apiErr(contract.ErrTranscribeLocked, transcribeLockedMessage)
	default:
		e.mu.Unlock()
		return contract.TranscribeResponse{}, apiErr(contract.ErrInvalidCallState, "transcribe can't change in the call's current state")
	}
	if c.Transcribe == enabled {
		view, _ := c.ViewFor(deviceID)
		e.mu.Unlock()
		return contract.TranscribeResponse{Call: view}, nil
	}

	c.Transcribe = enabled
	c.Version++
	// A connected call that wasn't recorded is recorded from now.
	record := c.State == contract.StateConnected && e.beginRecordingLocked(c)
	trunkChanID := c.TrunkChannelID
	state := c.State
	views := e.allViewsLocked(c)
	view, _ := c.ViewFor(deviceID)
	e.saveAsyncLocked("SetCallTranscribe", store.DomainState)
	e.mu.Unlock()

	if record {
		e.spawnSnoops(callID, trunkChanID)
	}
	for _, m := range views {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	e.log.Info("call transcribe changed", "call_id", callID, "device_id", deviceID, "transcribe", enabled,
		"state", state, "recording_started", record)
	return contract.TranscribeResponse{Call: view}, nil
}
