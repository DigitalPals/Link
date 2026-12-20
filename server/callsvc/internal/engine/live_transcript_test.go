package engine

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

type liveEvent struct {
	at time.Time
	ev contract.LiveTranscriptEvent
}

// liveEvents collects the live_transcript events of one stream, and notes
// when the call's ended event came.
type liveEvents struct {
	t      *testing.T
	ch     <-chan SSEEvent
	got    []liveEvent
	endAt  time.Time
	callID contract.CallID
}

func (l *liveEvents) drain(d time.Duration) {
	l.t.Helper()
	deadline := time.After(d)
	for {
		select {
		case ev, ok := <-l.ch:
			if !ok {
				return
			}
			switch ev.Type {
			case contract.EventLiveTranscript:
				var e contract.LiveTranscriptEvent
				if err := json.Unmarshal(ev.Data, &e); err != nil {
					l.t.Fatal(err)
				}
				if fe := e.Validate(); fe != nil {
					l.t.Fatalf("event invalid: %v %s", fe, ev.Data)
				}
				l.got = append(l.got, liveEvent{at: time.Now(), ev: e})
			case contract.EventCall:
				var v contract.CallView
				_ = json.Unmarshal(ev.Data, &v)
				if v.CallID == l.callID && v.State == contract.StateEnded && l.endAt.IsZero() {
					l.endAt = time.Now()
				}
			}
		case <-deadline:
			return
		}
	}
}

func seg(i int, speaker, text string, start int64, final bool) receptionist.LiveSegment {
	return receptionist.LiveSegment{Index: i, Speaker: speaker, StartMS: start, Text: text, Final: final}
}

// TestLiveTranscriptEventsAndGet: the first change goes out at once, later
// ones together at most every 250 ms, with only what changed; GET has it
// all; every enabled phone that sees the call gets the events.
func TestLiveTranscriptEventsAndGet(t *testing.T) {
	env := newAssistantEnv(t, nil)
	iosCh, unsubIOS := env.eng.SSE().Subscribe(env.ios.Device.DeviceID)
	defer unsubIOS()
	andCh, unsubAnd := env.eng.SSE().Subscribe(env.and.Device.DeviceID)
	defer unsubAnd()
	id, s := env.assistantCall("trunk-lt")
	ios := &liveEvents{t: t, ch: iosCh, callID: id}
	and := &liveEvents{t: t, ch: andCh, callID: id}
	lh := s.h.(receptionist.LiveHandler)

	lt, apiErr := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id)
	if apiErr != nil || lt.Segments == nil || len(lt.Segments) != 0 || lt.Validate() != nil {
		t.Fatalf("before anything was said %+v %v", lt, apiErr)
	}

	start := time.Now()
	lh.OnLiveSegment(seg(0, "assistant", "Goedenavond,", 700, false))
	ios.drain(50 * time.Millisecond)
	if len(ios.got) != 1 || ios.got[0].at.Sub(start) > 40*time.Millisecond {
		t.Fatalf("the first change didn't go out at once: %+v", ios.got)
	}
	// A burst: three updates of index 0, then index 1 starts.
	lh.OnLiveSegment(seg(0, "assistant", "Goedenavond, u spreekt", 700, false))
	lh.OnLiveSegment(seg(0, "assistant", "Goedenavond, u spreekt met de assistent van Alex.", 700, false))
	lh.OnLiveSegment(seg(0, "assistant", "Goedenavond, u spreekt met de assistent van Alex.", 700, true))
	lh.OnLiveSegment(seg(1, "remote", "Hallo, met", 5600, false))
	ios.drain(400 * time.Millisecond)
	if len(ios.got) != 2 {
		t.Fatalf("%d events, want 2 (the burst in one)", len(ios.got))
	}
	if gap := ios.got[1].at.Sub(ios.got[0].at); gap < contract.LiveTranscriptEventInterval-10*time.Millisecond {
		t.Errorf("events %v apart", gap)
	}
	burst := ios.got[1].ev.Segments
	if len(burst) != 2 || !burst[0].Final || burst[0].Text != "Goedenavond, u spreekt met de assistent van Alex." ||
		burst[1].Index != 1 || burst[1].Speaker != contract.SpeakerRemote || burst[1].Final {
		t.Fatalf("burst %+v", burst)
	}
	// Only what changed: index 1 alone.
	lh.OnLiveSegment(seg(1, "remote", "Hallo, met Jan de Vries.", 5600, false))
	ios.drain(300 * time.Millisecond)
	if last := ios.got[len(ios.got)-1].ev.Segments; len(last) != 1 || last[0].Index != 1 || last[0].Text != "Hallo, met Jan de Vries." {
		t.Fatalf("last event %+v", last)
	}
	// A final segment never changes again; a repeat sends nothing.
	n := len(ios.got)
	lh.OnLiveSegment(seg(0, "assistant", "Goedenavond, u spreekt met de assistent van Alex. Extra", 700, true))
	lh.OnLiveSegment(seg(1, "remote", "Hallo, met Jan de Vries.", 5600, false))
	ios.drain(300 * time.Millisecond)
	if len(ios.got) != n {
		t.Fatalf("events for no change: %+v", ios.got[n:])
	}

	lt, apiErr = env.eng.LiveTranscriptFor(env.and.Device.DeviceID, id)
	if apiErr != nil || lt.Validate() != nil || len(lt.Segments) != 2 || lt.Segments[0].Text != "Goedenavond, u spreekt met de assistent van Alex." ||
		lt.Segments[1].Text != "Hallo, met Jan de Vries." {
		t.Fatalf("GET %+v %v", lt, apiErr)
	}
	and.drain(100 * time.Millisecond)
	if len(and.got) != len(ios.got) {
		t.Errorf("the other phone got %d events, this one %d", len(and.got), len(ios.got))
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
	env.noPrivateLogs("Goedenavond", "Jan de Vries")
}

// TestLiveTranscriptNoEventAfterTheEnd: a change still waiting for the
// interval when the call ends is dropped; the bridge's last words after
// the end make no event; GET is 404 once the call ended.
func TestLiveTranscriptNoEventAfterTheEnd(t *testing.T) {
	env := newAssistantEnv(t, nil)
	ch, unsub := env.eng.SSE().Subscribe(env.ios.Device.DeviceID)
	defer unsub()
	id, s := env.assistantCall("trunk-le")
	l := &liveEvents{t: t, ch: ch, callID: id}
	lh := s.h.(receptionist.LiveHandler)
	lh.OnLiveSegment(seg(0, "remote", "Hallo?", 400, false))
	lh.OnLiveSegment(seg(0, "remote", "Hallo? Is daar", 400, false)) // waits for the interval
	env.eng.HandleARIEvent(context.Background(), ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: "trunk-le"}, Cause: 16})
	lh.OnLiveSegment(seg(0, "remote", "Hallo? Is daar iemand?", 400, true)) // the bridge's teardown
	l.drain(500 * time.Millisecond)
	if l.endAt.IsZero() {
		t.Fatal("no ended event")
	}
	for _, e := range l.got {
		if !e.at.Before(l.endAt) {
			t.Fatalf("live_transcript after the end: %+v", e.ev)
		}
	}
	if len(l.got) != 1 {
		t.Fatalf("%d events, want only the first", len(l.got))
	}
	if _, err := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("GET after the end: %v", err)
	}
	env.eng.mu.RLock()
	left := len(env.eng.live)
	env.eng.mu.RUnlock()
	if left != 0 {
		t.Fatalf("%d live transcripts kept after the end", left)
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCallerLeft}
	env.waitIdle()
}

// TestLiveTranscriptKeepsIndexesDense: a segment that isn't valid text is
// left out without a gap in the indexes, and starts never go down.
func TestLiveTranscriptKeepsIndexesDense(t *testing.T) {
	env := newAssistantEnv(t, nil)
	id, s := env.assistantCall("trunk-ld")
	lh := s.h.(receptionist.LiveHandler)
	lh.OnLiveSegment(seg(0, "assistant", "Goedemiddag.", 700, true))
	lh.OnLiveSegment(seg(1, "remote", "\x00\x01", 2000, false)) // nothing printable
	lh.OnLiveSegment(seg(2, "remote", "Met Jan.", 1800, true))
	lh.OnLiveSegment(seg(3, "assistant", strings.Repeat("a", contract.MaxTranscriptSegmentTextRunes+50), 1000, false)) // starts earlier
	lt, apiErr := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id)
	if apiErr != nil {
		t.Fatal(apiErr)
	}
	if fe := lt.Validate(); fe != nil {
		t.Fatalf("invalid: %v %+v", fe, lt)
	}
	if len(lt.Segments) != 3 || lt.Segments[1].Text != "Met Jan." || lt.Segments[1].Index != 1 || lt.Segments[2].Index != 2 ||
		len([]rune(lt.Segments[2].Text)) != contract.MaxTranscriptSegmentTextRunes || lt.Segments[2].StartMS != 1800 {
		t.Fatalf("segments %+v", lt.Segments)
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
}

// TestLiveTranscriptDuringScreening: readable while the phones ring for a
// put-through; not before the assistant answered.
func TestLiveTranscriptDuringScreening(t *testing.T) {
	env := newAssistantEnv(t, func(c *Config) { c.PutThroughRingTimeout = 3 * time.Second })
	env.simulateInbound("trunk-ls", "+31612345678")
	id := env.callID("trunk-ls")
	if _, err := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id); err == nil || err.Code != contract.ErrNotFound {
		t.Fatalf("GET while ringing: %v", err)
	}
	s := env.session()
	env.running(s)
	env.waitState(id, contract.StateAssistant)
	s.h.(receptionist.LiveHandler).OnLiveSegment(seg(0, "remote", "Het lekt!", 300, true))
	done := make(chan bool, 1)
	go func() { done <- s.h.PutThrough(context.Background(), receptionist.Screening{Reason: "Lekkage"}) }()
	env.waitState(id, contract.StateScreening)
	if lt, err := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id); err != nil || len(lt.Segments) != 1 {
		t.Fatalf("GET while screening %+v %v", lt, err)
	}
	for _, dev := range []contract.DeviceID{env.ios.Device.DeviceID, env.and.Device.DeviceID} {
		if _, err := env.eng.DeclineCall(context.Background(), dev, id); err != nil {
			t.Fatal(err)
		}
	}
	<-done
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
}

// TestLiveTranscriptKeepsTheCutMark: a sentence the bridge marked as cut
// ("…") reaches the phones' live transcript and the stored transcript as
// it came, after the text it grew from.
func TestLiveTranscriptKeepsTheCutMark(t *testing.T) {
	env := newAssistantEnv(t, nil)
	ch, unsub := env.eng.SSE().Subscribe(env.ios.Device.DeviceID)
	defer unsub()
	id, s := env.assistantCall("trunk-cut")
	l := &liveEvents{t: t, ch: ch, callID: id}
	lh := s.h.(receptionist.LiveHandler)
	lh.OnLiveSegment(seg(0, "assistant", "Ik kan een bericht voor hem aannemen, als u", 700, false))
	lh.OnLiveSegment(seg(0, "assistant", "Ik kan een bericht voor hem aannemen, als u…", 700, true))
	l.drain(400 * time.Millisecond)
	lt, apiErr := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id)
	if apiErr != nil || len(lt.Segments) != 1 || lt.Segments[0].Text != "Ik kan een bericht voor hem aannemen, als u…" || !lt.Segments[0].Final {
		t.Fatalf("GET %+v %v", lt, apiErr)
	}
	if n := len(l.got); n == 0 || l.got[n-1].ev.Segments[0].Text != "Ik kan een bericht voor hem aannemen, als u…" {
		t.Fatalf("events %+v", l.got)
	}
	s.finish <- receptionist.Outcome{Result: receptionist.ResultNoMessage, EndReason: receptionist.EndCallerLeft, Model: "gpt-realtime-2.1",
		Transcript: []receptionist.Segment{{Speaker: "assistant", StartMS: 700, EndMS: 2100, Text: "Ik kan een bericht voor hem aannemen, als u…"}}}
	env.waitState(id, contract.StateEnded)
	env.waitIdle()
	tr, apiErr := env.eng.GetTranscript(id)
	if apiErr != nil || len(tr.Segments) != 1 || tr.Segments[0].Text != "Ik kan een bericht voor hem aannemen, als u…" {
		t.Fatalf("stored %+v %v", tr, apiErr)
	}
}

func TestLiveTranscriptCutMarkAtTextLimit(t *testing.T) {
	env := newAssistantEnv(t, nil)
	id, s := env.assistantCall("trunk-cut-limit")
	lh := s.h.(receptionist.LiveHandler)
	const limit = contract.MaxTranscriptSegmentTextRunes
	full := strings.Repeat("é", limit)
	lh.OnLiveSegment(seg(0, "assistant", full, 700, false))
	lh.OnLiveSegment(seg(0, "assistant", full+"…", 700, true))
	want := strings.Repeat("é", limit-1) + "…"
	lt, err := env.eng.LiveTranscriptFor(env.ios.Device.DeviceID, id)
	if err != nil || len(lt.Segments) != 1 || !lt.Segments[0].Final || lt.Segments[0].Text != want {
		t.Error("final live segment lost its interruption marker at the character limit")
	}
	stored := assistantSegments([]receptionist.Segment{
		{Speaker: "assistant", Text: full + "…"},
		{Speaker: "remote", Text: full + "more"},
	})
	if len(stored) != 2 || stored[0].Text != want || stored[1].Text != full {
		t.Error("stored text must preserve the marker only on the interrupted assistant turn")
	}
	s.finish <- receptionist.Outcome{EndReason: receptionist.EndCall}
	env.waitState(id, contract.StateEnded)
}
