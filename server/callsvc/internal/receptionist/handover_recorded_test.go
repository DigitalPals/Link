package receptionist

import (
	"strings"
	"testing"
	"time"
)

func recordedLine(c *Config) {
	c.OpenAIHandOverLine = false
	c.clips = testClips
}

// TestHandOverRecordedLine: a pickup cuts the assistant and plays the
// recorded line at once; OpenAI is told to stay silent and whatever it
// still sends is not heard; the engine may connect the phone once the line has
// played.
func TestHandOverRecordedLine(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, recordedLine)
	hs.live.expect(t, "message", 2*time.Second)
	// The assistant is mid-sentence (3 s queued) when a phone picks up.
	hs.live.speak(t, tone24(440, 3*time.Second), "Goedemiddag, u spreekt met "+wantAssistantTitle+".", false)
	time.Sleep(400 * time.Millisecond)

	pickedAt := time.Now()
	p := lr.pickUp(t)
	hs.live.expectText(t, "De beller hoort al", time.Second)
	// OpenAI goes on with its old turn and says something new: unheard.
	hs.live.speak(t, tone24(700, 500*time.Millisecond), "Nog iets?", true)
	saidAt := p.waitSaid(t, 2*time.Second)
	if d := saidAt.Sub(pickedAt); d < 550*time.Millisecond || d > 1200*time.Millisecond {
		t.Errorf("the line was done %v after the pickup; it lasts 0.6 s", d)
	}
	time.Sleep(1200 * time.Millisecond) // the ringing tone's first second
	heard := hs.line.Heard()
	all := samples(heard)
	if amplitude(all, 900, 16000) < 100 {
		t.Error("the recorded line wasn't heard")
	}
	if amplitude(all, 700, 16000) > 50 {
		t.Error("OpenAI was heard during the recorded line")
	}
	tail := samples(heard[len(heard)-50*640:])
	if amplitude(tail, 425, 16000) < 300 {
		t.Error("no ringing tone after the line")
	}
	if amplitude(tail, 440, 16000) > 100 {
		t.Error("the old sentence still played")
	}
	p.result <- true
	o := hs.outcome(t, 3*time.Second)
	if o.Result != ResultPutThrough {
		t.Fatalf("outcome %s/%s", o.Result, o.EndReason)
	}
	last := o.Transcript[len(o.Transcript)-1]
	if last.Speaker != SpeakerAssistant || last.Text != handOverLine {
		t.Errorf("the line isn't the transcript's last segment: %+v", o.Transcript)
	}
	for _, s := range o.Transcript {
		if strings.Contains(s.Text, "Nog iets") {
			t.Errorf("unheard text stored: %+v", s)
		}
	}
	// The sentence the pickup cut is marked as cut.
	if first := o.Transcript[0]; first.Text != "Goedemiddag, u spreekt met "+wantAssistantTitle+". …" {
		t.Errorf("the cut sentence is stored as %q", first.Text)
	}
}

// TestHandOverRecordedLineFails: a phone fails while the line plays:
// the line finishes, then the assistant is told to carry on.
func TestHandOverRecordedLineFails(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, recordedLine)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag.", true)
	time.Sleep(400 * time.Millisecond)
	pickedAt := time.Now()
	p := lr.pickUp(t)
	hs.live.expectText(t, "De beller hoort al", time.Second)
	p.result <- false
	hs.live.expectText(t, cueHandOverFailed, 2*time.Second)
	if d := time.Since(pickedAt); d < 550*time.Millisecond {
		t.Errorf("the assistant came back %v after the pickup, before the line ended", d)
	}
	_ = hs.live.c.CloseWith(1000, "")
	hs.outcome(t, 3*time.Second)
}

// TestHandOverEnglishCallerAsksOpenAI: a caller speaking English gets
// OpenAI's line in English, not the Dutch recording.
func TestHandOverEnglishCallerAsksOpenAI(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, recordedLine)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.send(t, map[string]any{"type": "conversation.item.input_audio_transcription.delta", "delta": "Hello, this is Mark calling, I would like to speak with Sam please."})
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Hello Mark.", true)
	time.Sleep(300 * time.Millisecond)
	p := lr.pickUp(t)
	hs.live.expectText(t, "Zeg in de taal van de beller", time.Second)
	hs.live.speak(t, tone24(500, 300*time.Millisecond), "One moment, I'll put you through.", true)
	p.waitSaid(t, 2*time.Second)
	if amplitude(samples(hs.line.Heard()), 900, 16000) > 50 {
		t.Error("the Dutch recording played for an English caller")
	}
	p.result <- true
	hs.outcome(t, 3*time.Second)
}

// TestHandOverOpenAILineDoneAtGenerationComplete: the line is done once
// it has played after generationComplete, without waiting for
// turnComplete.
func TestHandOverOpenAILineDoneAtGenerationComplete(t *testing.T) {
	checkLeaks(t)
	lr := newLiveRec(nil)
	hs := newLiveHarness(t, CallContext{Time: afternoon()}, lr, nil)
	hs.live.expect(t, "message", 2*time.Second)
	hs.live.speak(t, tone24(440, 200*time.Millisecond), "Goedemiddag.", true)
	time.Sleep(400 * time.Millisecond)
	p := lr.pickUp(t)
	hs.live.expectText(t, cueHandOver, time.Second)
	hs.live.speak(t, tone24(500, 400*time.Millisecond), "Momentje.", false)
	hs.live.send(t, map[string]any{"type": "response.output_audio.done"})
	p.waitSaid(t, 2*time.Second) // no turnComplete ever comes
	p.result <- true
	hs.outcome(t, 3*time.Second)
}

func TestCallerSpeaksEnglish(t *testing.T) {
	for text, want := range map[string]bool{
		"":                               false,
		"Goedemiddag, met Jan de Vries.": false,
		"Ik wil graag Sam spreken, het is dringend.":     false,
		"Hello, this is Mark calling about the invoice.": true,
		"Is Sam er? Is het dringend?":                    false,
		"Is dit de assistent?":                           false,
		"Hi Sam":                                         false, // too little to tell
		"Hallo, I am calling for Sam, can you help me":   true,
	} {
		if got := callerSpeaksEnglish(text); got != want {
			t.Errorf("callerSpeaksEnglish(%q) = %v", text, got)
		}
	}
}
