package receptionist

import (
	"bytes"
	"context"
	"errors"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestSetupGreetingFirstAndAudioBothWays(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)

	s := hs.live.setup
	if s["type"] != "realtime" || s["model"] != "gpt-realtime-2.1" {
		t.Error("wrong realtime model")
	}
	if mods := s["output_modalities"].([]any); len(mods) != 1 || mods[0] != "audio" {
		t.Errorf("modalities %v", mods)
	}
	audio := s["audio"].(map[string]any)
	for _, direction := range []string{"input", "output"} {
		format := audio[direction].(map[string]any)["format"].(map[string]any)
		if format["type"] != "audio/pcm" || format["rate"] != float64(24000) {
			t.Errorf("%s %v", direction, format)
		}
	}
	if audio["output"].(map[string]any)["voice"] != "cedar" {
		t.Error("wrong voice")
	}
	if audio["input"].(map[string]any)["transcription"].(map[string]any)["model"] != "gpt-transcribe" {
		t.Error("missing caller transcription")
	}
	sys := s["instructions"].(string)
	if !strings.Contains(sys, wantAssistantTitle) || !strings.Contains(sys, "Goedemiddag") {
		t.Error("missing system instructions")
	}
	var names []string
	for _, f := range s["tools"].([]any) {
		fd := f.(map[string]any)
		if fd["type"] != "function" {
			t.Error("missing function type")
		}
		if params, ok := fd["parameters"].(map[string]any); ok && params["type"] != "object" {
			t.Error("invalid tool schema")
		}
		names = append(names, fd["name"].(string))
	}
	if strings.Join(names, ",") != "take_message,put_through,end_call" {
		t.Errorf("tools %v", names)
	}

	// The greeting cue is the first thing after setup, before any caller audio.
	cc := hs.live.expect(t, "message", 2*time.Second)
	if !strings.Contains(userText(cc), "Begroet") {
		t.Errorf("greeting cue %v", cc)
	}

	// OpenAI's 24 kHz greeting reaches the line as whole 640-byte slin16 frames.
	hs.live.speak(t, tone24(440, time.Second), "Goedemiddag, u spreekt met "+wantAssistantTitle+".", true)
	waitFor(t, 3*time.Second, "the greeting to play", func() bool {
		q, ok := hs.line.AssistantQuietFor()
		return ok && q > 100*time.Millisecond
	})
	frames, dropped := hs.line.Received()
	if dropped != 0 || frames < 49 || frames > 52 {
		t.Errorf("line got %d frames (%d bytes dropped), want ~50 whole frames for 1 s", frames, dropped)
	}
	if amplitude(samples(hs.line.Heard()), 440, 16000) < 6000 {
		t.Errorf("the caller didn't hear the 440 Hz greeting")
	}

	// The caller's voice reaches OpenAI resampled to 24 kHz.
	said := tone16(300, 400*time.Millisecond)
	hs.line.Say(said)
	waitFor(t, 3*time.Second, "caller audio at OpenAI", func() bool {
		return bytes.Contains(hs.live.callerAudio(), newInputResampler().Process(said[:6400]))
	})
	if hs.live.responses.Load() != 1 {
		t.Error("missing greeting response.create")
	}
	hs.live.toolCall(t, "c1", "end_call", map[string]any{})
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultNoMessage || o.EndReason != EndCall {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
	if o.FirstAudioMS < 0 || o.FirstAudioMS > 500 {
		t.Errorf("first audio after %d ms", o.FirstAudioMS)
	}
	if o.Model != "gpt-realtime-2.1" {
		t.Errorf("model %q", o.Model)
	}
	<-hs.line.Done()
	if !contains(hs.line.Commands(), "HANGUP") {
		t.Errorf("commands %v, want HANGUP", hs.line.Commands())
	}
	if len(o.Transcript) != 1 || o.Transcript[0].Speaker != SpeakerAssistant || !strings.HasPrefix(o.Transcript[0].Text, "Goedemiddag") {
		t.Errorf("transcript %+v", o.Transcript)
	}
}

func TestEndCallLetsTheGoodbyeFinish(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", 2*time.Second)
	// The model completes the response while its goodbye is still queued.
	hs.live.speak(t, tone24(440, 600*time.Millisecond), "Bedankt voor het bellen,", false)
	hs.live.speak(t, tone24(440, 600*time.Millisecond), " fijne dag nog!", false)
	hs.live.toolCall(t, "e1", "end_call", nil)
	tr := hs.live.expect(t, "function_call_output", 2*time.Second)
	if fr := tr; fr["call_id"] != "e1" || hs.live.responses.Load() != 1 {
		t.Errorf("tool response %v", fr)
	}

	o := hs.outcome(t, 4*time.Second)
	if o.EndReason != EndCall {
		t.Fatalf("reason %s", o.EndReason)
	}
	if frames, _ := hs.line.Received(); frames < 59 {
		t.Errorf("only %d of 60 goodbye frames reached the line", frames)
	}
	<-hs.line.Done()
	heard := hs.line.Heard()
	if len(heard) < 60*640 || energy(heard[len(heard)-60*640:]) == 0 {
		t.Error("the end of the goodbye was not heard before the hang-up")
	}
	if got := o.Transcript[len(o.Transcript)-1].Text; got != "Bedankt voor het bellen, fijne dag nog!" {
		t.Errorf("last segment %q", got)
	}
}

func TestBargeInFlushesQueuedAudio(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 5*time.Second), "Een heel lang verhaal", false)
	time.Sleep(300 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "input_audio_buffer.speech_started"})
	waitFor(t, 2*time.Second, "FLUSH_MEDIA", func() bool { return contains(hs.line.Commands(), "FLUSH_MEDIA") })
	select {
	case event := <-hs.live.truncated:
		played := event["audio_end_ms"].(float64)
		if event["item_id"] != "audio1" || event["content_index"] != float64(0) || played < 50 || played > 600 {
			t.Errorf("truncation %v", event)
		}
	case <-time.After(time.Second):
		t.Fatal("no truncation after barge-in")
	}
	time.Sleep(200 * time.Millisecond)
	frames, _ := hs.line.Received()
	if frames > 30 {
		t.Errorf("%d frames reached the line; a barge-in after 0.3 s should stop at ~20", frames)
	}
	if hs.line.Queued() != 0 {
		t.Errorf("%d frames still queued after the flush", hs.line.Queued())
	}
	// Speech after the barge-in plays again.
	hs.live.speak(t, tone24(600, 300*time.Millisecond), "Ja?", true)
	waitFor(t, 2*time.Second, "new speech", func() bool { f, _ := hs.line.Received(); return f >= frames+14 })

	hs.line.Hangup()
	o := hs.outcome(t, 3*time.Second)
	if o.EndReason != EndCallerLeft || o.Result != ResultNoMessage {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

func TestTakeMessageAndTranscript(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon(), ContactName: "Jan de Vries"}, nil, nil)
	if sys := hs.live.setup["instructions"].(string); !strings.Contains(sys, "Jan de Vries") {
		t.Errorf("contact name not in the prompt")
	}
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 400*time.Millisecond), "Goedemiddag, met "+wantAssistantTitle+".", true)
	time.Sleep(500 * time.Millisecond)

	sayAt := time.Since(hs.start).Milliseconds()
	hs.line.Say(tone16(300, 600*time.Millisecond))
	time.Sleep(700 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": "Met Jan, "})
	hs.live.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": "bel me terug op 06 12 34 56 78."})
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Nul zes, twaalf, vierendertig, zesenvijftig, achtenzeventig?", true)

	hs.live.toolCall(t, "m1", "take_message", map[string]any{
		"caller_name": " Jan  de Vries ", "reason": "Offerte dakraam", "callback_number": "06 12 34 56 78", "urgent": true,
	})
	tr := hs.live.expect(t, "function_call_output", 2*time.Second)
	fr := tr
	if fr["call_id"] != "m1" || fr["response"].(map[string]any)["result"] != "ok" {
		t.Errorf("tool response %v", fr)
	}
	want := Message{CallerName: "Jan de Vries", Reason: "Offerte dakraam", CallbackNumber: "0612345678", Urgent: true}
	waitFor(t, time.Second, "OnMessage", func() bool {
		hs.h.mu.Lock()
		defer hs.h.mu.Unlock()
		return len(hs.h.messages) == 1 && hs.h.messages[0] == want
	})

	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Ik geef het door. Fijne dag!", true)
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultMessage || o.Message == nil || *o.Message != want {
		t.Fatalf("outcome %+v", o)
	}
	var speakers []string
	for i, s := range o.Transcript {
		speakers = append(speakers, s.Speaker)
		if s.EndMS < s.StartMS || (i > 0 && s.StartMS < o.Transcript[i-1].StartMS) {
			t.Errorf("segment times out of order: %+v", o.Transcript)
		}
	}
	if strings.Join(speakers, ",") != "assistant,remote,assistant,assistant" {
		t.Errorf("speakers %v", speakers)
	}
	if r := o.Transcript[1]; r.Text != "Met Jan, bel me terug op 06 12 34 56 78." || r.StartMS < sayAt-50 || r.StartMS > sayAt+150 || r.EndMS-r.StartMS < 500 || r.EndMS-r.StartMS > 700 {
		t.Errorf("remote segment %+v (want start at the caller's speech, ~600 ms long)", r)
	}
	hs.h.mu.Lock()
	n := len(hs.h.segments)
	hs.h.mu.Unlock()
	if n != len(o.Transcript) {
		t.Errorf("OnTranscript got %d segments, outcome has %d", n, len(o.Transcript))
	}
}

func TestPutThroughAnswered(t *testing.T) {
	checkLeaks(t)
	h := &recHandler{putThrough: func(ctx context.Context) bool {
		time.Sleep(1200 * time.Millisecond) // the phone rings, then answers
		return true
	}}
	hs := newHarness(t, CallContext{Time: afternoon()}, h, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Ik probeer u door te verbinden.", true)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"caller_name": "Jan", "reason": "Lekkage"})
	time.Sleep(300 * time.Millisecond)

	// While the phones ring the caller hears ringback and OpenAI hears nothing.
	before := len(hs.live.callerAudio())
	hs.line.Say(tone16(300, 500*time.Millisecond))
	time.Sleep(700 * time.Millisecond)
	if after := len(hs.live.callerAudio()); after != before {
		t.Errorf("caller audio went to OpenAI during put-through (%d → %d bytes)", before, after)
	}
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultPutThrough || o.EndReason != EndPutThrough {
		t.Fatalf("outcome %s/%s", o.Result, o.EndReason)
	}
	heard := samples(hs.line.Heard())
	if amplitude(heard, 425, 16000) < 300 {
		t.Errorf("no 425 Hz ringback heard")
	}
	if contains(hs.line.Commands(), "HANGUP") {
		t.Errorf("HANGUP sent on put-through; the engine owns the call")
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.screenings) != 1 || h.screenings[0] != (Screening{CallerName: "Jan", Reason: "Lekkage"}) {
		t.Errorf("screenings %+v", h.screenings)
	}
	if h.ptCtxExpiry <= 0 || h.ptCtxExpiry > 20*time.Second {
		t.Errorf("put-through context expires in %v, want at most 20 s", h.ptCtxExpiry)
	}
}

func TestPutThroughNotAnsweredTakesMessage(t *testing.T) {
	checkLeaks(t)
	h := &recHandler{putThrough: func(ctx context.Context) bool { return false }}
	hs := newHarness(t, CallContext{Time: afternoon()}, h, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	tr := hs.live.expect(t, "function_call_output", 2*time.Second)
	fr := tr
	resp := fr["response"].(map[string]any)
	if fr["call_id"] != "p1" || resp["answered"] != false || !strings.Contains(resp["instruction"].(string), "bericht") {
		t.Errorf("tool response %v", fr)
	}
	// A second try is refused without ringing again.
	hs.live.toolCall(t, "p2", "put_through", map[string]any{"reason": "Lekkage"})
	tr = hs.live.expect(t, "function_call_output", 2*time.Second)
	if fr := tr; fr["call_id"] != "p2" || fr["response"].(map[string]any)["answered"] != false {
		t.Errorf("second put_through %v", fr)
	}
	hs.live.toolCall(t, "m1", "take_message", map[string]any{"reason": "Lekkage in de keuken"})
	hs.live.expect(t, "function_call_output", 2*time.Second)
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultMessage || o.Message.Reason != "Lekkage in de keuken" {
		t.Errorf("outcome %+v", o)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.screenings) != 1 {
		t.Errorf("PutThrough called %d times, want 1", len(h.screenings))
	}
}

// TestPutThroughCancelledSendsNoResponse: when OpenAI cancels put_through
// (toolCallCancellation), the ringing stops and no function_call_output goes back
// for the cancelled id (OpenAI Realtime may refuse one and disconnect).
func TestPutThroughCancelledSendsNoResponse(t *testing.T) {
	checkLeaks(t)
	stopped := make(chan struct{})
	h := &recHandler{putThrough: func(ctx context.Context) bool {
		<-ctx.Done()
		close(stopped)
		return false
	}}
	hs := newHarness(t, CallContext{Time: afternoon()}, h, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "Lekkage"})
	time.Sleep(200 * time.Millisecond)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "cancelled", "output": []any{map[string]any{"type": "function_call", "call_id": "p1"}}}})
	select {
	case <-stopped:
	case <-time.After(2 * time.Second):
		t.Fatal("put-through not stopped by the cancellation")
	}
	hs.live.toolCall(t, "m1", "take_message", map[string]any{"reason": "Lekkage in de keuken"})
	tr := hs.live.expect(t, "function_call_output", 2*time.Second)
	if fr := tr; fr["call_id"] != "m1" {
		t.Errorf("tool response for %v, want only m1's", fr["call_id"])
	}
	hs.live.toolCall(t, "e1", "end_call", nil)
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	if o := hs.outcome(t, 3*time.Second); o.Result != ResultMessage || o.EndReason == EndAIFailed {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

func TestNoPutThroughInQuietHoursOrUnreachable(t *testing.T) {
	for _, call := range []CallContext{{Time: afternoon(), QuietHours: true}, {Time: afternoon(), OwnerUnreachable: true}} {
		t.Run("", func(t *testing.T) {
			checkLeaks(t)
			h := &recHandler{putThrough: func(ctx context.Context) bool { t.Error("PutThrough called"); return true }}
			hs := newHarness(t, call, h, nil)
			for _, f := range hs.live.setup["tools"].([]any) {
				if f.(map[string]any)["name"] == "put_through" {
					t.Error("put_through offered")
				}
			}
			hs.live.expect(t, "message", 2*time.Second)
			hs.live.toolCall(t, "p1", "put_through", map[string]any{"reason": "x"})
			tr := hs.live.expect(t, "function_call_output", 2*time.Second)
			if fr := tr; fr["response"].(map[string]any)["answered"] != false {
				t.Errorf("tool response %v", fr)
			}
			hs.line.Hangup()
			if o := hs.outcome(t, 3*time.Second); o.Result != ResultNoMessage || o.EndReason != EndCallerLeft {
				t.Errorf("outcome %s/%s", o.Result, o.EndReason)
			}
		})
	}
}

func TestTimeLimitWrapsUpThenEnds(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, func(c *Config) {
		c.MaxDuration = 1500 * time.Millisecond
		c.WrapUpBefore = 600 * time.Millisecond
		c.SilenceAfter = time.Minute
	})
	hs.live.expect(t, "message", 2*time.Second)
	cc := hs.live.expect(t, "message", 2*time.Second)
	if el := time.Since(hs.start); !strings.Contains(userText(cc), "vijf minuten") || el < 800*time.Millisecond || el > 1300*time.Millisecond {
		t.Errorf("wrap-up cue %q after %v", userText(cc), el)
	}
	o := hs.outcome(t, 2*time.Second)
	if o.EndReason != EndTimeLimit || o.DurationMS < 1450 || o.DurationMS > 1800 {
		t.Errorf("outcome %s after %d ms", o.EndReason, o.DurationMS)
	}
	<-hs.line.Done()
	if !contains(hs.line.Commands(), "HANGUP") {
		t.Errorf("commands %v", hs.line.Commands())
	}
}

func TestSilenceAsksThenEnds(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, func(c *Config) { c.SilenceAfter = 400 * time.Millisecond })
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag?", true)
	if cc := hs.live.expect(t, "message", 2*time.Second); !strings.Contains(userText(cc), "nog is") {
		t.Errorf("first silence cue %q", userText(cc))
	}
	// The caller speaks: the count starts over.
	hs.line.Say(tone16(300, 300*time.Millisecond))
	if cc := hs.live.expect(t, "message", 2*time.Second); !strings.Contains(userText(cc), "nog is") {
		t.Errorf("after speech, cue %q, want the first cue again", userText(cc))
	}
	if cc := hs.live.expect(t, "message", 2*time.Second); !strings.Contains(userText(cc), "afscheid") {
		t.Errorf("second silence cue %q", userText(cc))
	}
	o := hs.outcome(t, 3*time.Second)
	if o.EndReason != EndSilence || o.Result != ResultNoMessage {
		t.Errorf("outcome %s/%s", o.Result, o.EndReason)
	}
}

func TestOpenAIDropsMidCall(t *testing.T) {
	for _, withMessage := range []bool{false, true} {
		t.Run("", func(t *testing.T) {
			checkLeaks(t)
			hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
			hs.live.expect(t, "message", 2*time.Second)
			hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag", true)
			if withMessage {
				hs.live.toolCall(t, "m1", "take_message", map[string]any{"reason": "Terugbellen"})
				hs.live.expect(t, "function_call_output", 2*time.Second)
			}
			_ = hs.live.c.CloseWith(1011, "internal error")
			o := hs.outcome(t, 3*time.Second)
			want := ResultFailed
			if withMessage {
				want = ResultMessage
			}
			if o.Result != want || o.EndReason != EndAIFailed || !strings.Contains(o.Error, "1011") {
				t.Errorf("outcome %s/%s %q", o.Result, o.EndReason, o.Error)
			}
			select {
			case <-hs.line.Done():
			case <-time.After(2 * time.Second):
				t.Error("media connection left open")
			}
		})
	}
}

func TestCancelEndsEverything(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	h := &recHandler{} // PutThrough blocks until its context ends
	lineSrv, line := newLineServer(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sess, err := Prepare(ctx, Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()}, CallContext{Time: afternoon()}, h)
	if err != nil {
		t.Fatal(err)
	}
	live := fake.next(t)
	media, err := DialMedia(ctx, lineSrv, line.ConnectionID())
	if err != nil {
		t.Fatal(err)
	}
	out := make(chan Outcome, 1)
	go func() { out <- sess.Run(ctx, media) }()
	live.expect(t, "message", 2*time.Second)
	live.toolCall(t, "p1", "put_through", map[string]any{"reason": "x"})
	time.Sleep(200 * time.Millisecond)
	cancel()
	select {
	case o := <-out:
		if o.EndReason != EndCancelled {
			t.Errorf("reason %s", o.EndReason)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Run ignored cancel")
	}
	<-live.closed
	<-line.Done()
	if o := sess.Run(context.Background(), media); o.Result != ResultFailed {
		t.Errorf("second Run: %+v", o)
	}
}

func TestPrepareFallsBackAndCloses(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	fake.refuse["gpt-realtime-2.1"] = true
	sess, err := Prepare(context.Background(), Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()}, CallContext{}, &recHandler{})
	if err != nil {
		t.Fatal(err)
	}
	if sess.Model() != "gpt-realtime-2.1-mini" {
		t.Errorf("model %s", sess.Model())
	}
	live := fake.next(t)
	sess.Close() // a phone answered before the assistant: abandon it
	sess.Close()
	select {
	case <-live.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("OpenAI session left open")
	}
	fake.mu.Lock()
	tried := strings.Join(fake.tried, ",")
	fake.mu.Unlock()
	if tried != "gpt-realtime-2.1,gpt-realtime-2.1-mini" {
		t.Errorf("tried %s", tried)
	}
}

func TestPrepareFailures(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	_, err := Prepare(context.Background(), Config{APIKey: "wrong", LiveURL: fake.url(), Logger: quietLog()}, CallContext{}, &recHandler{})
	if !errors.Is(err, ErrLiveUnauthorized) {
		t.Errorf("bad key: %v", err)
	}
	if err != nil && strings.Contains(err.Error(), "wrong") {
		t.Errorf("error shows the key: %v", err)
	}
	fake.refuse["gpt-realtime-2.1"], fake.refuse["gpt-realtime-2.1-mini"] = true, true
	if _, err := Prepare(context.Background(), Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog()}, CallContext{}, &recHandler{}); err == nil {
		t.Error("all models refused, no error")
	}
	noKey := Config{LiveURL: fake.url(), netDial: func(context.Context, string, string) (net.Conn, error) {
		t.Error("attempted to contact OpenAI without an API key")
		return nil, errors.New("unexpected dial")
	}}
	if _, err := Prepare(context.Background(), noKey, CallContext{}, &recHandler{}); err == nil {
		t.Error("no key, no error")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if _, err := Prepare(ctx, Config{APIKey: testKey, LiveURL: "ws://10.255.255.1:9/x"}, CallContext{}, &recHandler{}); err == nil {
		t.Error("unreachable, no error")
	}
}

// The caller says bye and OpenAI calls end_call without a word: the bridge
// asks for the goodbye and waits for it before it hangs up.
func TestEndCallAfterByeAsksForTheGoodbye(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 300*time.Millisecond), "Good afternoon, this is the assistant.", true)
	hs.live.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": "Thanks, bye!"})
	hs.live.toolCall(t, "e1", "end_call", nil)
	tr := hs.live.expect(t, "function_call_output", 2*time.Second)
	fr := tr
	if !strings.Contains(fr["response"].(map[string]any)["instruction"].(string), "gedag") {
		t.Fatalf("tool response %v", fr)
	}
	// Text without audio (OpenAI does this): never heard, not in the transcript.
	hs.live.send(t, map[string]any{"type": "response.output_audio_transcript.delta", "delta": "Goodbye!"})
	hs.live.send(t, map[string]any{"type": "response.done", "response": map[string]any{"status": "completed"}})
	// The silent turn ends nothing: the call waits for the goodbye.
	time.Sleep(endNoTurnComplete + endGenQuiet + 300*time.Millisecond)
	select {
	case <-hs.line.Done():
		t.Fatal("hung up before the goodbye")
	default:
	}
	hs.live.speak(t, tone24(440, 400*time.Millisecond), "Goodbye!", true)
	o := hs.outcome(t, 4*time.Second)
	n := len(o.Transcript)
	if o.EndReason != EndCall || n < 2 || o.Transcript[n-1].Text != "Goodbye!" || o.Transcript[n-2].Text == "Goodbye!" {
		t.Fatalf("outcome %+v", o)
	}
}

// TestOpenAISilentlyGoneEndsFailed: an OpenAI connection that stops
// answering (no data, no pongs: a half-open socket) ends Run with ai_failed
// within DeadAfter, so the engine plays the failure tone instead of leaving
// the caller on dead air.
func TestOpenAISilentlyGoneEndsFailed(t *testing.T) {
	checkLeaks(t)
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, func(c *Config) {
		c.KeepAlive = 50 * time.Millisecond
		c.DeadAfter = 400 * time.Millisecond
	})
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag", true)
	// Pings keep a quiet but live connection open.
	time.Sleep(time.Second)
	select {
	case o := <-hs.out:
		t.Fatalf("a quiet, live OpenAI ended the call: %+v", o)
	default:
	}
	hs.live.stalled.Store(true)
	o := hs.outcome(t, 3*time.Second)
	if o.EndReason != EndAIFailed || o.Result != ResultFailed {
		t.Errorf("outcome %s/%s %q", o.Result, o.EndReason, o.Error)
	}
}

// failingConn fails every write once failWrites is set; reads go on.
type failingConn struct {
	net.Conn
	failWrites *atomic.Bool
}

func (c failingConn) Write(p []byte) (int, error) {
	if c.failWrites.Load() {
		return 0, errors.New("broken pipe")
	}
	return c.Conn.Write(p)
}

// TestOpenAIWriteFailureEndsFailed: a write to OpenAI that fails ends Run
// with ai_failed at once, even while OpenAI's side still reads fine.
func TestOpenAIWriteFailureEndsFailed(t *testing.T) {
	checkLeaks(t)
	var failWrites atomic.Bool
	hs := newHarness(t, CallContext{Time: afternoon()}, nil, func(c *Config) {
		c.netDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
			var d net.Dialer
			nc, err := d.DialContext(ctx, network, addr)
			if err != nil {
				return nil, err
			}
			return failingConn{Conn: nc, failWrites: &failWrites}, nil
		}
	})
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag", true)
	failWrites.Store(true)
	o := hs.outcome(t, 3*time.Second)
	if o.EndReason != EndAIFailed || o.Result != ResultFailed || !strings.Contains(o.Error, "write") {
		t.Errorf("outcome %s/%s %q", o.Result, o.EndReason, o.Error)
	}
	select {
	case <-hs.line.Done():
	case <-time.After(2 * time.Second):
		t.Error("media connection left open")
	}
}

// TestPutThroughAnswerBeatsTheMediaHangup: when a phone answers, the engine
// hangs up the media leg right after handing PutThrough its answer; the
// socket can close before that answer reaches Run. The outcome is still
// put_through, not caller_left.
func TestPutThroughAnswerBeatsTheMediaHangup(t *testing.T) {
	checkLeaks(t)
	var hs *harness
	h := &recHandler{putThrough: func(ctx context.Context) bool {
		time.Sleep(200 * time.Millisecond)
		hs.line.Hangup() // the engine's hangupQuietly(mediaID), first
		time.Sleep(100 * time.Millisecond)
		return true
	}}
	hs = newHarness(t, CallContext{Time: afternoon()}, h, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.toolCall(t, "p1", "put_through", map[string]any{"caller_name": "Jan", "reason": "Lekkage"})
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultPutThrough || o.EndReason != EndPutThrough {
		t.Fatalf("outcome %s/%s", o.Result, o.EndReason)
	}
}

// The voice chosen in the settings comes with the call and wins over the
// configured one.
func TestTheCallsVoice(t *testing.T) {
	checkLeaks(t)
	fake := newFakeOpenAI(t)
	for _, tc := range []struct{ cfg, call, want string }{
		{"", "", DefaultVoice},
		{"ash", "", "ash"},
		{"ash", "marin", "marin"},
	} {
		cfg := Config{APIKey: testKey, LiveURL: fake.url(), Logger: quietLog(), Voice: tc.cfg}
		s, err := Prepare(context.Background(), cfg, CallContext{Time: afternoon(), Voice: tc.call}, &recHandler{})
		if err != nil {
			t.Fatalf("Prepare: %v", err)
		}
		live := fake.next(t)
		sc := live.setup["audio"].(map[string]any)["output"].(map[string]any)
		if v := sc["voice"]; v != tc.want {
			t.Errorf("config %q, call %q: voice %v, want %s", tc.cfg, tc.call, v, tc.want)
		}
		s.Close()
		<-live.closed
	}
}
