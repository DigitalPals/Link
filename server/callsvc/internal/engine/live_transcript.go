package engine

import (
	"encoding/json"
	"sort"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// The live transcript (call-service-api.md 4.16 "Live transcript",
// docs/receptionist.md): what is said while the assistant has a call, for
// every enabled phone that sees the call. The bridge reports each segment
// as it starts, grows and ends (receptionist.LiveHandler); the engine keeps
// them in memory per call, answers GET /v1/calls/{call_id}/live-transcript
// and sends live_transcript events with what changed, at most one per call
// per contract.LiveTranscriptEventInterval: the first change after a quiet
// interval goes out at once, later ones together at the interval's end.
// The entry goes when the call ends; after that no event goes out. It is
// never stored, and its text never goes into a log.

// liveCall is one call's live transcript, under e.mu.
type liveCall struct {
	segs     []contract.LiveSegment
	byBridge map[int]int  // the bridge's index -> ours (dense, valid segments only)
	changed  map[int]bool // our indexes changed since the last event
	sentAt   time.Time    // when the last event went out (wall clock)
	timer    *time.Timer  // the next event, when one waits for the interval
}

// OnLiveSegment implements receptionist.LiveHandler.
func (r *assistantRun) OnLiveSegment(s receptionist.LiveSegment) {
	r.e.onLiveSegment(r.callID, s)
}

// onLiveSegment puts a segment from the bridge in place and sends the
// change when the interval allows.
func (e *Engine) onLiveSegment(id contract.CallID, s receptionist.LiveSegment) {
	text := bridgeSegmentText(s.Speaker, s.Text, s.Final)
	e.mu.Lock()
	defer e.mu.Unlock()
	c := e.state.Calls[id]
	if c == nil || !c.State.Active() || c.Assistant == nil || e.baseCtx.Err() != nil {
		return // ended (the bridge's last words come after the end)
	}
	lt := e.live[id]
	if lt == nil {
		if e.live == nil {
			e.live = map[contract.CallID]*liveCall{}
		}
		lt = &liveCall{byBridge: map[int]int{}, changed: map[int]bool{}}
		e.live[id] = lt
	}
	if idx, ok := lt.byBridge[s.Index]; ok {
		cur := &lt.segs[idx]
		if cur.Final {
			return
		}
		upd := *cur
		upd.Final = s.Final
		if next := (contract.LiveSegment{Index: idx, Speaker: cur.Speaker, StartMS: cur.StartMS, Text: text}); next.Validate() == nil {
			upd.Text = text
		}
		if upd == *cur {
			return
		}
		*cur = upd
		lt.changed[idx] = true
	} else {
		seg := contract.LiveSegment{Index: len(lt.segs), Speaker: contract.TranscriptSpeaker(s.Speaker), StartMS: s.StartMS, Text: text,
			Final: s.Final}
		if n := len(lt.segs); n > 0 && seg.StartMS < lt.segs[n-1].StartMS {
			seg.StartMS = lt.segs[n-1].StartMS
		}
		if seg.StartMS > contract.MaxTranscriptOffsetMS {
			seg.StartMS = contract.MaxTranscriptOffsetMS
		}
		if seg.Validate() != nil || len(lt.segs) >= contract.MaxTranscriptSegments {
			return // left out; the next one keeps the indexes dense
		}
		lt.byBridge[s.Index] = seg.Index
		lt.segs = append(lt.segs, seg)
		lt.changed[seg.Index] = true
	}
	if lt.timer != nil {
		return // the next event takes this change along
	}
	if wait := contract.LiveTranscriptEventInterval - time.Since(lt.sentAt); wait > 0 {
		lt.timer = time.AfterFunc(wait, func() { e.flushLiveTranscript(id) })
		return
	}
	e.sendLiveTranscriptLocked(c, lt)
}

// flushLiveTranscript sends the changes that waited for the interval.
func (e *Engine) flushLiveTranscript(id contract.CallID) {
	if e.baseCtx.Err() != nil {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	lt := e.live[id]
	if lt == nil {
		return
	}
	lt.timer = nil
	c := e.state.Calls[id]
	if c == nil || !c.State.Active() {
		e.dropLiveTranscriptLocked(id)
		return
	}
	e.sendLiveTranscriptLocked(c, lt)
}

// sendLiveTranscriptLocked sends the changed segments to every enabled
// device that sees the call (Publish never blocks).
func (e *Engine) sendLiveTranscriptLocked(c *store.Call, lt *liveCall) {
	if len(lt.changed) == 0 {
		return
	}
	ev := contract.LiveTranscriptEvent{CallID: c.ID, Segments: make([]contract.LiveSegment, 0, len(lt.changed))}
	for idx := range lt.changed {
		ev.Segments = append(ev.Segments, lt.segs[idx])
	}
	sort.Slice(ev.Segments, func(i, j int) bool { return ev.Segments[i].Index < ev.Segments[j].Index })
	clear(lt.changed)
	lt.sentAt = time.Now()
	data, err := json.Marshal(ev)
	if err != nil {
		return
	}
	for devID := range c.Devices {
		if d := e.state.Devices[devID]; d != nil && d.Enabled && !d.Revoked {
			e.sse.PublishRaw(devID, contract.EventLiveTranscript, data)
		}
	}
}

// dropLiveTranscriptLocked forgets a call's live transcript (the call
// ended): no event goes out after this.
func (e *Engine) dropLiveTranscriptLocked(id contract.CallID) {
	if lt := e.live[id]; lt != nil {
		if lt.timer != nil {
			lt.timer.Stop()
		}
		delete(e.live, id)
	}
}

// liveTranscriptNotFound is the 404 for a call without a live transcript.
const liveTranscriptNotFound = "live transcript not found"

// LiveTranscriptFor answers GET /v1/calls/{call_id}/live-transcript: every
// segment so far, while the call is active and the assistant answered it,
// to a device that sees the call. Anything else is 404 not_found, without
// saying which.
func (e *Engine) LiveTranscriptFor(deviceID contract.DeviceID, callID contract.CallID) (contract.LiveTranscript, *APIError) {
	if !callID.Valid() {
		return contract.LiveTranscript{}, apiErr(contract.ErrNotFound, liveTranscriptNotFound)
	}
	defer e.lockForRead()()
	c := e.state.Calls[callID]
	if c == nil {
		return contract.LiveTranscript{}, apiErr(contract.ErrNotFound, liveTranscriptNotFound)
	}
	v, ok := c.ViewFor(deviceID)
	if !ok || !contract.LiveTranscriptReadable(v) {
		return contract.LiveTranscript{}, apiErr(contract.ErrNotFound, liveTranscriptNotFound)
	}
	out := contract.LiveTranscript{CallID: callID, Segments: []contract.LiveSegment{}}
	if lt := e.live[callID]; lt != nil {
		out.Segments = append(out.Segments, lt.segs...)
	}
	return out, nil
}
