// Package receptionist is the audio bridge of Link's AI receptionist: the
// caller's audio from Asterisk's WebSocket media channel (chan_websocket) to
// OpenAI Realtime and OpenAI's voice back, with barge-in, tools (take_message,
// put_through, end_call), a time limit and silence handling.
//
// The engine uses it in three steps:
//
//  1. Prepare a few seconds before answering: connect to OpenAI and send the
//     setup, so the greeting starts at once.
//  2. Answer the call, create the media channel, bridge it with the caller,
//     DialMedia to it, then Run (blocking) with a Handler.
//  3. Use the Outcome: the result, the message and the transcript.
//
// Nothing in this package logs call content, numbers or the API key.
package receptionist

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"log/slog"
	"net"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"
)

// Message is what the caller left for the owner (the take_message tool).
type Message struct {
	CallerName     string `json:"caller_name,omitempty"`
	Reason         string `json:"reason"`
	CallbackNumber string `json:"callback_number,omitempty"`
	Urgent         bool   `json:"urgent"`
}

// Screening is what the assistant learned before putting the call through.
type Screening struct {
	CallerName string `json:"caller_name,omitempty"`
	Reason     string `json:"reason"`
}

// Transcript speakers.
const (
	SpeakerRemote    = "remote"
	SpeakerAssistant = "assistant"
)

// Segment is one stretch of speech, from OpenAI's transcriptions. Times are
// milliseconds from the answer.
type Segment struct {
	Speaker string `json:"speaker"`
	StartMS int64  `json:"start_ms"`
	EndMS   int64  `json:"end_ms"`
	Text    string `json:"text"`
}

// Result is the call's outcome for history.
type Result string

const (
	ResultMessage    Result = "message"
	ResultPutThrough Result = "put_through"
	ResultNoMessage  Result = "no_message"
	ResultFailed     Result = "failed"
)

// EndReason says why the bridge stopped.
type EndReason string

const (
	EndCall       EndReason = "end_call"    // the assistant said goodbye
	EndCallerLeft EndReason = "caller_left" // the media connection closed
	EndTimeLimit  EndReason = "time_limit"
	EndSilence    EndReason = "silence"
	EndPutThrough EndReason = "put_through" // a phone answered; the engine owns the call now
	EndAIFailed   EndReason = "ai_failed"   // OpenAI dropped or refused mid-call
	EndCancelled  EndReason = "cancelled"   // Run's context ended
)

// Outcome is the result of Run.
type Outcome struct {
	// LiveDuration excludes local audio after the provider disconnects.
	LiveDuration time.Duration `json:"-"`
	Result       Result        `json:"result"`
	EndReason    EndReason     `json:"end_reason"`
	Message      *Message      `json:"message,omitempty"`
	Transcript   []Segment     `json:"transcript"`
	Model        string        `json:"model"`
	AnsweredAt   time.Time     `json:"answered_at"`
	// FirstAudioMS is the time from Run's start (the answer) to the first
	// assistant frame sent to the line; -1 when the assistant never spoke.
	FirstAudioMS int64 `json:"first_audio_ms"`
	DurationMS   int64 `json:"duration_ms"`
	// Error is a short technical cause for ai_failed (never call content).
	Error string `json:"error,omitempty"`
	// Fallback is what the caller heard after OpenAI failed (ai_failed
	// only, voicemail.go): FallbackVoicemail or FallbackApology; "" when
	// nothing played (the engine plays its congestion tone).
	Fallback Fallback `json:"fallback,omitempty"`
	// VoicemailMS is how long the caller could leave a message after the
	// tone; 0 without one.
	VoicemailMS int64 `json:"voicemail_ms,omitempty"`
	// VoicemailSpoke means voiced caller frames followed the tone.
	VoicemailSpoke bool `json:"-"`
}

// Handler is implemented by the engine. Its methods are called from Run's
// goroutine (PutThrough from its own) and must not block, except PutThrough.
type Handler interface {
	// OnMessage is called each time the assistant records the message; the
	// latest one wins.
	OnMessage(Message)
	// PutThrough rings the phones (showing that the assistant screened the
	// call) until ctx ends (at most Config.PutThroughTimeout). It returns true
	// when a phone answers. Run then ends with ResultPutThrough and the engine
	// connects that phone to the caller. On false the assistant takes a message.
	PutThrough(ctx context.Context, s Screening) (answered bool)
	// OnTranscript is called as each segment is finished.
	OnTranscript(Segment)
}

// Config configures a session. Only APIKey is required.
type Config struct {
	APIKey  string
	LiveURL string   // default DefaultLiveURL
	Models  []string // default DefaultModels
	Voice   string   // default DefaultVoice

	// Tuning is the Realtime setup's turn-taking and generation tuning; nil
	// means DefaultTuning, a pointer to an empty LiveTuning OpenAI's own
	// defaults.
	Tuning *LiveTuning
	// RoomToneDBFS is the level (RMS, dBFS) of the faint room tone under the
	// assistant's audio while it has the line, so the caller never hears
	// dead digital silence. 0 means DefaultRoomToneDBFS; RoomToneOff (any
	// level at or below -90) turns it off; above MaxRoomToneDBFS it is
	// capped.
	RoomToneDBFS float64

	MaxDuration       time.Duration // default 5 minutes
	WrapUpBefore      time.Duration // ask to wrap up this long before the limit; default 30 s
	SilenceAfter      time.Duration // quiet this long → ask if the caller is there; default 8 s
	PutThroughTimeout time.Duration // default 20 s
	EndGrace          time.Duration // longest wait for the goodbye to play; default 10 s
	// KeepAlive is how often Run pings OpenAI (default 5 s); DeadAfter ends
	// Run with ai_failed when nothing at all, not even a pong, came from
	// OpenAI for that long (default 15 s), so a dead connection is noticed
	// in seconds instead of leaving the caller on dead air.
	KeepAlive time.Duration
	DeadAfter time.Duration
	// StallAfter ends Run with ai_failed when OpenAI owes a spoken reply
	// (the greeting, a cue that asks for one, or the caller's clear turn)
	// and stays silent this long while nothing else explains it
	// (stall.go); default 6 s.
	StallAfter time.Duration

	Logger *slog.Logger
	// Trace, when set, gets a content-free name for each OpenAI event
	// ("audio", "input_transcription", "turn_complete", "interrupted",
	// "tool_call:<name>", "go_away", ...), "playback_gap" when the line
	// had no speech while OpenAI was mid-turn, "turn_owed" when the
	// caller's turn made a reply owed and "stalled" when one stayed
	// unpaid (stall.go), for rehearsals and metrics.
	Trace func(event string)

	netDial func(ctx context.Context, network, addr string) (net.Conn, error) // tests
	// OpenAIHandOverLine asks OpenAI for the hand-over line on a pickup
	// instead of playing the recorded one (handover.go).
	OpenAIHandOverLine bool
	// The voicemail after an OpenAI failure (voicemail.go): at most
	// VoicemailMax of message (default 60 s); it ends when the caller was
	// quiet for VoicemailSilence after speaking (default 5 s), or never
	// spoke within VoicemailNoSpeech of the tone (default 10 s). The tone
	// waits at most VoicemailStartWait (default 3 s) for the engine to
	// confirm that the recording runs.
	VoicemailMax, VoicemailSilence, VoicemailNoSpeech, VoicemailStartWait time.Duration

	// handOverLineWait and handOverLineMax replace the hand-over's timing
	// (handover.go) in tests.
	handOverLineWait, handOverLineMax time.Duration
	// clips replaces the recorded lines (clips.go) in tests.
	clips map[Clip][]byte
}

func (c *Config) defaults() {
	if c.MaxDuration <= 0 {
		c.MaxDuration = 5 * time.Minute
	}
	if c.WrapUpBefore <= 0 {
		c.WrapUpBefore = 30 * time.Second
	}
	if c.WrapUpBefore > c.MaxDuration/2 {
		c.WrapUpBefore = c.MaxDuration / 2
	}
	if c.SilenceAfter <= 0 {
		c.SilenceAfter = 8 * time.Second
	}
	if c.PutThroughTimeout <= 0 {
		c.PutThroughTimeout = 20 * time.Second
	}
	if c.EndGrace <= 0 {
		c.EndGrace = 10 * time.Second
	}
	if c.KeepAlive <= 0 {
		c.KeepAlive = 5 * time.Second
	}
	if c.DeadAfter <= 0 {
		c.DeadAfter = 15 * time.Second
	}
	if c.StallAfter <= 0 {
		c.StallAfter = defaultStallAfter
	}
	if c.VoicemailMax <= 0 {
		c.VoicemailMax = DefaultVoicemailMax
	}
	if c.VoicemailSilence <= 0 {
		c.VoicemailSilence = 5 * time.Second
	}
	if c.VoicemailNoSpeech <= 0 {
		c.VoicemailNoSpeech = 10 * time.Second
	}
	if c.VoicemailStartWait <= 0 {
		c.VoicemailStartWait = defaultVoicemailStartWait
	}
	if c.Logger == nil {
		c.Logger = slog.Default()
	}
}

// Session is one prepared OpenAI Realtime session for one call.
type Session struct {
	// AudioReady, set before Run on a signalling Gateway, holds the first
	// speech while the line is starting. Nil on other routes and self-tests.
	AudioReady <-chan struct{}
	cfg        Config
	call       CallContext
	h          Handler
	live       *liveClient

	ran       atomic.Bool
	closeOnce sync.Once
}

// Prepare connects to OpenAI Realtime and completes the setup (model, voice,
// prompt, tools). Call it a few seconds before answering. When it fails the
// call should go on as if the receptionist were off.
func Prepare(ctx context.Context, cfg Config, call CallContext, h Handler) (*Session, error) {
	if h == nil {
		return nil, errors.New("receptionist: nil handler")
	}
	cfg.defaults()
	tuning := DefaultTuning
	if cfg.Tuning != nil {
		tuning = *cfg.Tuning
	}
	live, err := dialLive(ctx, liveSetup{
		URL:    cfg.LiveURL,
		APIKey: cfg.APIKey,
		Models: cfg.Models,
		Voice:  orDefault(call.Voice, cfg.Voice),

		System:  SystemPrompt(call),
		Tools:   tools(call),
		Tuning:  tuning,
		Logger:  cfg.Logger,
		netDial: cfg.netDial,
	})
	if err != nil {
		return nil, err
	}
	return &Session{cfg: cfg, call: call, h: h, live: live}, nil
}

// Model is the OpenAI model that accepted the setup.
func (s *Session) Model() string { return s.live.model }

// Close abandons a prepared session that will not run (a phone already
// answered). It is safe to call more than once and after Run.
func (s *Session) Close() {
	s.closeOnce.Do(s.live.close)
}

// After end_call: OpenAI has stopped sending audio this long, and its turn
// completed (or this much time passed without a response.done).
const (
	endGenQuiet       = 700 * time.Millisecond
	endNoTurnComplete = 2 * time.Second
)

// Silence detection on the caller's audio: a frame is voiced above this RMS
// (about -38 dBFS); speech starts after this many voiced frames in a row.
const (
	voiceRMS        = 400
	voiceRunFrames  = 3
	voiceOnsetQuiet = 500 * time.Millisecond
)

// Run bridges the answered call until it ends and returns the outcome. It
// owns media and the OpenAI session: both are closed when it returns. On
// EndPutThrough the caller's channel is left to the engine; on every other
// end the engine hangs up the call (the media leg is already gone).
func (s *Session) Run(ctx context.Context, media *MediaConn) Outcome {
	if !s.ran.CompareAndSwap(false, true) {
		return Outcome{Result: ResultFailed, EndReason: EndAIFailed, Error: "session already ran", FirstAudioMS: -1}
	}
	r := &bridge{s: s, media: media, start: time.Now(), speech: newSpeechDetector()}
	return r.run(ctx)
}

// bridge is the state of one Run. Except for the atomics, it is only touched
// by the main loop.
type bridge struct {
	s     *Session
	media *MediaConn
	start time.Time
	pl    *player
	rs    *Resampler

	// Written by the media reader.
	playItem    string
	playIndex   int
	playBytes   int64
	lastVoice   atomic.Int64 // unix nanos of the last voiced caller frame
	onsetMu     sync.Mutex
	onsets      []time.Time // recent utterance starts (after a pause)
	holdCaller  atomic.Bool // put-through pending: don't send the caller to OpenAI
	voicedRun   int
	quietSince  time.Time
	audioErrors atomic.Int64
	// The caller's speech as speech.go tells it from noise: the last
	// speech frame (unix nanos), and the speech frames from vmFrom on
	// (the voicemail after its tone; 0 counts nothing).
	speech   *speechDetector
	speechAt atomic.Int64
	vmFrom   atomic.Int64
	vmFrames atomic.Int64
	// The caller's current utterance, and when it last was a clear turn
	// (unix nanos), for the watch after the caller's turn (stall.go).
	turn   turnTracker
	turnAt atomic.Int64

	msg             *Message
	segments        []Segment
	remoteID        string
	inputStarts     map[string]time.Time
	remote          openSegment
	assistant       openSegment
	playingComplete bool // response.done arrived while the line still had speech queued
	inTurn          bool
	genDone         bool // OpenAI has sent all of this turn's audio (response.output_audio.done)
	lastRemoteAt    time.Time
	turnStartAt     time.Time // when the assistant's latest turn began

	ptUsed     bool
	ptPending  bool
	ptCallID   string
	ptCancel   context.CancelFunc
	ptRevoked  bool // OpenAI cancelled the put_through call (cancelled response)
	putThrough bool

	endRequested bool
	endAt        time.Time
	endTurnDone  bool      // a response.done came after end_call
	endNeedsBye  bool      // end_call came without a word since the caller last spoke
	lastInputAt  time.Time // last detected caller turn, or words without a speech event
	lastGenAudio time.Time // last audio chunk from OpenAI
	wrapSent     bool
	silenceStage int
	silenceMark  time.Time
	// owedSince: since when OpenAI owes a spoken reply, zero when it owes
	// none; paidAt: when it last answered; turnSeen: the caller's latest
	// turn looked at (stall.go).
	owedSince  time.Time
	paidAt     time.Time
	turnSeen   time.Time
	stallSeen  bool // Run ends because OpenAI stayed silent
	gapsTraced int  // playback gaps already traced
	// graceUntil lets a goodbye finish past the time limit (a hand-over
	// that failed near the end).
	graceUntil time.Time

	// The live transcript (live.go) and a pickup's hand-over (handover.go).
	live       liveState
	hoCh       <-chan HandOver
	ho         *handOverState
	liveFailed error // OpenAI failed during a hand-over: its result decides
}

type openSegment struct {
	active bool
	heard  bool // the assistant's: some of its audio went to the line
	start  time.Time
	text   strings.Builder
	// The live transcript (live.go): the index + 1 once reported, its
	// reported start and text.
	liveIdx   int
	liveStart int64
	liveText  string
}

func (b *bridge) ms(t time.Time) int64 {
	if t.Before(b.start) {
		return 0
	}
	return t.Sub(b.start).Milliseconds()
}

func (b *bridge) run(parent context.Context) Outcome {
	s := b.s
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	b.pl = newPlayer(b.media.WriteAudio)
	b.pl.audioReady = s.AudioReady
	b.pl.flushLine = b.media.Flush
	b.pl.setRoomTone(roomToneLevel(s.cfg.RoomToneDBFS))
	b.rs = NewResampler()
	b.silenceMark = b.start
	if lh, ok := s.h.(LiveHandler); ok {
		b.live.h = lh
	}
	if hs, ok := s.h.(HandOverSource); ok {
		b.hoCh = hs.HandOvers()
	}

	var reason EndReason
	var endErr error
	finish := func(r EndReason, err error) {
		if reason == "" {
			reason, endErr = r, err
		}
	}

	// The assistant speaks first: the cue goes before any caller audio.
	if err := s.live.sendText(greetingCue(s.call)); err != nil {
		finish(EndAIFailed, err)
	}
	b.owe(b.start)

	var wg sync.WaitGroup
	liveCh := make(chan *liveMessage, 256)
	liveErr := make(chan error, 1)
	mediaCh := make(chan MediaEvent, 32)
	mediaErr := make(chan error, 2)
	ptDone := make(chan bool, 1)

	// A dead OpenAI connection must not leave the caller on dead air: ping
	// it, and give up when nothing comes back (see Config.DeadAfter).
	s.live.ws.SetIdleTimeout(s.cfg.DeadAfter)
	wg.Add(4)
	go func() {
		defer wg.Done()
		t := time.NewTicker(s.cfg.KeepAlive)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				if s.live.ping() != nil {
					return
				}
			}
		}
	}()
	go func() {
		defer wg.Done()
		if err := b.pl.run(ctx); err != nil {
			mediaErr <- err
		}
	}()
	go func() {
		defer wg.Done()
		for {
			m, err := s.live.read()
			if err != nil {
				// liveError: never the close reason in the outcome's text.
				if le := (*liveError)(nil); !errors.As(err, &le) {
					err = &liveError{op: "read", cause: err}
				}
				if werr := s.live.failure(); werr != nil {
					err = &liveError{op: "write", cause: werr}
				}
				liveErr <- err
				return
			}
			select {
			case liveCh <- m:
			case <-ctx.Done():
				return
			}
		}
	}()
	go func() {
		defer wg.Done()
		for {
			ev, err := b.media.Read()
			if err != nil {
				mediaErr <- err
				return
			}
			if ev.Audio != nil {
				b.callerAudio(ev.Audio)
				continue
			}
			select {
			case mediaCh <- ev:
			case <-ctx.Done():
				return
			}
		}
	}()

	tick := time.NewTicker(50 * time.Millisecond)
	defer tick.Stop()
	for reason == "" {
		select {
		case <-ctx.Done():
			finish(EndCancelled, nil)
		case m := <-liveCh:
			b.handleLive(ctx, &wg, m, ptDone)
		case h := <-b.hoCh:
			b.startHandOver(h)
		case ok := <-b.handOverResult():
			if r := b.endHandOver(ok); r != "" {
				finish(r, b.liveFailed)
			}
		case err := <-liveErr:
			if b.ho != nil {
				// The pickup result decides whether the call continues.
				b.liveFailed = err
				if b.ho.failed {
					finish(b.endHandOver(false), err)
				}
				break
			}
			if b.endRequested {
				finish(EndCall, nil)
			} else {
				finish(EndAIFailed, err)
			}
		case ev := <-mediaCh:
			switch ev.Name {
			case "MEDIA_XOFF":
				b.pl.setXoff(true)
			case "MEDIA_XON":
				b.pl.setXoff(false)
			}
		case <-mediaErr:
			// An answer hangs up the media leg just after it is handed
			// to PutThrough, so the socket may close first: a pending
			// put-through's own answer decides.
			switch {
			case b.ptPending && b.awaitPutThrough(ctx, ptDone):
				b.putThrough = true
				finish(EndPutThrough, nil)
			case b.ho != nil && b.awaitHandOver(ctx):
				b.putThrough = true
				finish(EndPutThrough, nil)
			default:
				finish(EndCallerLeft, nil)
			}
		case answered := <-ptDone:
			// A pickup that raced this put-through takes over from it:
			// the engine refuses to ring while a phone joins.
			select {
			case h := <-b.hoCh:
				b.startHandOver(h)
			default:
			}
			b.ptPending = false
			if !answered && b.ho != nil {
				if !b.ptRevoked {
					b.ho.deferredPT = b.ptCallID // answered if the pickup fails
				}
				break
			}
			b.holdCaller.Store(false)
			b.pl.setRingback(false)
			if answered {
				b.putThrough = true
				finish(EndPutThrough, nil)
				break
			}
			b.silenceMark = time.Now()
			if b.ptRevoked {
				// OpenAI dropped this call id: a response to it may be
				// refused and end the session.
				break
			}
			if err := s.live.sendToolResponse(b.ptCallID, map[string]any{"answered": false, "instruction": cueNotAnswered}); err != nil {
				finish(EndAIFailed, err)
			}
			b.owe(time.Now())
		case now := <-tick.C:
			if r := b.onTick(now); r != "" {
				var err error
				if b.stallSeen {
					err = errOpenAIStalled
				}
				finish(r, err)
			}
		}
	}

	// OpenAI is gone but the caller is still there: an apology, and a
	// message when the engine can record one (voicemail.go).
	liveDuration := time.Since(b.start)
	var fallback Fallback
	var voicemailMS int64
	var voicemailSpoke bool
	if reason == EndAIFailed && ctx.Err() == nil && !b.ptPending && b.ho == nil {
		fallback, voicemailMS, voicemailSpoke = b.fallback(ctx, mediaCh, mediaErr)
	}

	// Tear down: stop the goroutines, close both sockets, wait. What the
	// assistant was still saying is cut (the caller hung up, the time
	// limit, a cancel): its segment shows that.
	b.markCut()
	b.handOverSaid() // the engine stops waiting for the line
	if b.ptCancel != nil {
		b.ptCancel()
	}
	cancel()
	s.Close()
	switch reason {
	case EndCall, EndSilence, EndTimeLimit:
		_ = b.media.Hangup()
	default:
		_ = b.media.Close()
	}
	wg.Wait()

	now := time.Now()
	b.closeRemote(now)
	b.closeAssistant(now)
	sort.SliceStable(b.segments, func(i, j int) bool { return b.segments[i].StartMS < b.segments[j].StartMS })

	out := Outcome{
		LiveDuration:   liveDuration,
		EndReason:      reason,
		Message:        b.msg,
		Transcript:     b.segments,
		Model:          s.live.model,
		AnsweredAt:     b.start,
		FirstAudioMS:   -1,
		DurationMS:     now.Sub(b.start).Milliseconds(),
		Fallback:       fallback,
		VoicemailMS:    voicemailMS,
		VoicemailSpoke: voicemailSpoke,
	}
	if out.Transcript == nil {
		out.Transcript = []Segment{}
	}
	if f := b.pl.first(); !f.IsZero() {
		out.FirstAudioMS = f.Sub(b.start).Milliseconds()
	}
	switch {
	case b.putThrough:
		out.Result = ResultPutThrough
	case b.msg != nil:
		out.Result = ResultMessage
	case reason == EndAIFailed:
		out.Result = ResultFailed
	default:
		out.Result = ResultNoMessage
	}
	if endErr != nil {
		out.Error = shortError(endErr)
	}
	s.cfg.Logger.Info("receptionist: call ended",
		"result", out.Result, "reason", out.EndReason, "model", out.Model,
		"first_audio_ms", out.FirstAudioMS, "duration_ms", out.DurationMS, "segments", len(out.Transcript),
		"fallback", out.Fallback, "voicemail_ms", out.VoicemailMS)
	return out
}

// ptSettle bounds the wait for a pending put-through's answer once the
// media leg is gone.
const ptSettle = 2 * time.Second

// awaitPutThrough waits (briefly) for a pending put-through's answer.
func (b *bridge) awaitPutThrough(ctx context.Context, ptDone <-chan bool) bool {
	t := time.NewTimer(ptSettle)
	defer t.Stop()
	select {
	case answered := <-ptDone:
		b.ptPending = false
		return answered
	case <-t.C:
	case <-ctx.Done():
	}
	return false
}

func shortError(err error) string {
	e := err.Error()
	if len(e) > 200 {
		e = e[:200]
	}
	return e
}

// callerAudio runs on the media reader: silence detection, then on to OpenAI.
func (b *bridge) callerAudio(frame []byte) {
	now := time.Now()
	n, level := b.speech.frame(frame)
	if n > 0 {
		b.speechAt.Store(now.UnixNano())
		if from := b.vmFrom.Load(); from != 0 && now.UnixNano() >= from {
			b.vmFrames.Add(int64(n))
		}
	}
	b.turnFrame(now, n, level)
	if rms2(frame) > voiceRMS*voiceRMS {
		b.voicedRun++
		if b.voicedRun >= voiceRunFrames {
			if b.voicedRun == voiceRunFrames && now.Sub(b.quietSince) >= voiceOnsetQuiet {
				b.onsetMu.Lock()
				if len(b.onsets) >= 32 {
					b.onsets = append(b.onsets[:0], b.onsets[16:]...)
				}
				b.onsets = append(b.onsets, now.Add(-voiceRunFrames*FrameDuration))
				b.onsetMu.Unlock()
			}
			b.lastVoice.Store(now.UnixNano())
		}
	} else {
		if b.voicedRun >= voiceRunFrames {
			b.quietSince = now
		} else if b.quietSince.IsZero() {
			b.quietSince = now.Add(-time.Hour)
		}
		b.voicedRun = 0
	}
	if b.holdCaller.Load() {
		return
	}
	if err := b.s.live.sendAudio(frame); err != nil {
		b.audioErrors.Add(1) // the OpenAI reader reports the failure
	}
}

func rms2(frame []byte) int64 {
	n := len(frame) / 2
	if n == 0 {
		return 0
	}
	var sum int64
	for i := 0; i < n; i++ {
		v := int64(int16(binary.LittleEndian.Uint16(frame[2*i:])))
		sum += v * v
	}
	return sum / int64(n)
}

// lastSpeech is when the caller last spoke, as speech.go tells speech
// from noise; zero when never.
func (b *bridge) lastSpeech() time.Time { return unixTime(b.speechAt.Load()) }

func unixTime(n int64) time.Time {
	if n == 0 {
		return time.Time{}
	}
	return time.Unix(0, n)
}

func (b *bridge) trace(event string) {
	if t := b.s.cfg.Trace; t != nil {
		t(event)
	}
}

func (b *bridge) traceMessage(m *liveMessage) {
	if b.s.cfg.Trace == nil {
		return
	}
	if sc := m.ServerContent; sc != nil {
		if pcm, _ := sc.audio(); len(pcm) > 0 {
			b.trace("audio")
		}
		if sc.InputTranscription != nil {
			b.trace("input_transcription")
		}
		if sc.OutputTranscription != nil {
			b.trace("output_transcription")
		}
		if sc.Interrupted {
			b.trace("interrupted")
		}
		if sc.GenerationComplete {
			b.trace("generation_complete")
		}
		if sc.TurnComplete {
			b.trace("turn_complete")
		}
	}
	for _, fc := range m.Calls {
		switch fc.Name {
		case ToolTakeMessage, ToolEndCall, ToolPutThrough:
			b.trace("tool_call:" + fc.Name)
		default:
			b.trace("tool_call:unknown")
		}
	}
	if len(m.Cancelled) > 0 {
		b.trace("tool_call_cancellation")
	}
}

func (b *bridge) handleLive(ctx context.Context, wg *sync.WaitGroup, m *liveMessage, ptDone chan<- bool) {
	s := b.s
	now := time.Now()
	b.traceMessage(m)
	if sc := m.ServerContent; sc != nil {
		if sc.Interrupted && sc.ItemID != "" {
			// Transcription can arrive after the assistant already replied.
			// Use the detected turn, not the arrival time of the transcript.
			if b.inputStarts == nil {
				b.inputStarts = make(map[string]time.Time)
			}
			b.inputStarts[sc.ItemID] = b.utteranceStart(now)
			b.lastInputAt = now
		}
		if t := sc.InputTranscription; t != nil && t.Text != "" {
			if b.remote.active && b.remoteID != sc.ItemID {
				b.closeRemote(now)
			}
			b.remoteID = sc.ItemID
			b.remoteText(now, t.Text)
		}
		if sc.InputDone {
			if b.remoteID == sc.ItemID {
				b.closeRemote(now)
			}
			delete(b.inputStarts, sc.ItemID)
		}
	}
	if sc := m.ServerContent; sc != nil && b.muted() {
		// The recorded hand-over line plays: nothing OpenAI says is heard,
		// and its turn events don't touch the line. The caller's words
		// still go into the transcript.
		if sc.Interrupted || sc.TurnComplete {
			b.inTurn = false
			b.pl.setGenerating(false)
		}
	} else if sc != nil {
		if sc.Interrupted {
			if b.playItem != "" && b.pl.busy() {
				played := max(int64(0), b.playBytes/48-b.pl.backlog().Milliseconds())
				_ = s.live.truncate(b.playItem, b.playIndex, played)
			}
			b.playItem = ""
			b.markCut()  // before the flush: was the assistant still speaking?
			b.pl.flush() // and FLUSH_MEDIA for what the line has queued
			b.rs.Reset()
			b.closeAssistant(now)
			b.inTurn = false
			if b.ho != nil {
				b.handOverTurnEnded(now)
			}
		}
		if b.playingComplete && (len(sc.PCM) > 0 || sc.OutputTranscription != nil) {
			// A new reply is already starting. Keep the two turns separate.
			b.closeAssistant(now.Add(b.pl.backlog()))
		}
		if pcm, rate := sc.audio(); len(pcm) > 0 && (b.ho == nil || b.handOverAudio()) {
			b.paid()
			if b.playItem != sc.ItemID {
				b.playItem, b.playIndex, b.playBytes = sc.ItemID, sc.ContentIndex, 0
			}
			b.playBytes += int64(len(pcm))
			b.lastGenAudio = now
			if !b.inTurn {
				b.inTurn, b.genDone = true, false
				b.turnStartAt = now
				if b.remoteID == "" {
					b.closeRemote(now)
				}
				if !b.assistant.active {
					b.assistant.active = true
					b.assistant.start = now.Add(b.pl.backlog())
				}
			}
			b.assistant.heard = true
			b.pl.setGenerating(true)
			b.liveUpdate(SpeakerAssistant, &b.assistant)
			switch rate {
			case 24000:
				pcm = b.rs.Process(pcm)
			case LineRate:
			default:
				pcm = nil // a rate the line can't play
			}
			b.pl.push(pcm)
		}
		if t := sc.OutputTranscription; t != nil && t.Text != "" {
			if !b.assistant.active {
				b.assistant.active = true
				b.assistant.start = now.Add(b.pl.backlog())
			}
			appendChunk(&b.assistant.text, t.Text)
			b.liveUpdate(SpeakerAssistant, &b.assistant)
		}
		if sc.GenerationComplete || sc.TurnComplete {
			b.pl.setGenerating(false)
			b.genDone = true
		}
		if sc.GenerationComplete && b.ho != nil && b.ho.phase == hoLine {
			// The line is all there: no need to wait for response.done.
			b.ho.lineDone = true
		}
		if sc.TurnComplete {
			if b.endRequested && (!b.endNeedsBye || b.lastGenAudio.After(b.endAt)) {
				b.endTurnDone = true
			}
			if b.remoteID == "" {
				b.closeRemote(now)
			}
			// Realtime can finish generating seconds before the caller
			// hears the last word. Leave room to mark a later interruption.
			backlog := b.pl.backlog()
			if b.assistant.heard && backlog >= cutBacklog {
				b.playingComplete = true
			} else {
				b.closeAssistant(now.Add(backlog))
			}
			b.inTurn = false
			if b.ho != nil {
				b.handOverTurnEnded(now)
			}
		}
	}
	for i, fc := range m.Calls {
		b.paid()
		// Only the last tool can request a continuation. A message followed
		// by end_call must not produce another farewell.
		if i < len(m.Calls)-1 && fc.Name == ToolTakeMessage {
			fc.silent = true
		}
		b.toolCall(ctx, wg, fc, ptDone)
	}
	for _, id := range m.Cancelled {
		if b.ptPending && id == b.ptCallID && b.ptCancel != nil {
			b.ptRevoked = true
			b.ptCancel()
		}
		if b.ho != nil && id == b.ho.deferredPT {
			b.ho.deferredPT = ""
		}
	}
}

// remoteText adds transcribed caller words.
func (b *bridge) remoteText(now time.Time, text string) {
	if !b.remote.active {
		b.remote.active = true
		b.remote.start = b.inputStarts[b.remoteID]
		if b.remote.start.IsZero() {
			b.remote.start = b.utteranceStart(now)
		}
	}
	appendChunk(&b.remote.text, text)
	b.liveUpdate(SpeakerRemote, &b.remote)
	if _, known := b.inputStarts[b.remoteID]; !known {
		b.lastInputAt = now
	}
	b.silenceStage = 0
	b.silenceMark = now
}

// utteranceStart estimates when the caller began the words now being
// transcribed: the first pause-separated start since the assistant's latest
// turn (a barge-in or a reply), else the latest start since the caller's
// previous segment, else now.
func (b *bridge) utteranceStart(now time.Time) time.Time {
	b.onsetMu.Lock()
	defer b.onsetMu.Unlock()
	var latest time.Time
	for _, on := range b.onsets {
		// Another speech_started can precede the previous item's
		// transcript. Never reuse that earlier item's onset.
		if !on.After(b.lastInputAt) || !on.After(b.lastRemoteAt) || now.Sub(on) > 60*time.Second {
			continue
		}
		if on.After(b.turnStartAt) {
			return on
		}
		latest = on
	}
	if !latest.IsZero() {
		return latest
	}
	return now
}

// appendChunk adds a transcription chunk, with a space after punctuation when
// the chunk doesn't bring one ("Vries." + "Jan" → "Vries. Jan").
func appendChunk(b *strings.Builder, chunk string) {
	if b.Len() > 0 && chunk != "" {
		cur := b.String()
		last := cur[len(cur)-1]
		first := []rune(chunk)[0]
		if strings.IndexByte(".,!?;:", last) >= 0 && (unicode.IsLetter(first) || unicode.IsDigit(first)) {
			b.WriteByte(' ')
		}
	}
	b.WriteString(chunk)
}

func (b *bridge) closeRemote(end time.Time) {
	if !b.remote.active {
		return
	}
	if lv := unixTime(b.lastVoice.Load()); lv.After(b.remote.start) && lv.Before(end) {
		end = lv.Add(FrameDuration)
	}
	b.addSegment(SpeakerRemote, &b.remote, end)
	b.lastRemoteAt = end
}

// closeAssistant drops text OpenAI sent without audio: the caller never
// heard it (seen as a second "Goodbye!" after end_call).
func (b *bridge) closeAssistant(end time.Time) {
	b.playingComplete = false
	if b.assistant.active && !b.assistant.heard {
		b.assistant.active = false
		b.assistant.text.Reset()
		return
	}
	b.addSegment(SpeakerAssistant, &b.assistant, end)
}

func (b *bridge) addSegment(speaker string, o *openSegment, end time.Time) {
	if !o.active {
		return
	}
	b.liveReport(speaker, o, true)
	text := strings.Join(strings.Fields(o.text.String()), " ")
	start := o.start
	o.active, o.heard = false, false
	o.liveIdx, o.liveStart, o.liveText = 0, 0, ""
	o.text.Reset()
	if text == "" {
		return
	}
	if end.Before(start) {
		end = start
	}
	seg := Segment{Speaker: speaker, StartMS: b.ms(start), EndMS: b.ms(end), Text: text}
	b.segments = append(b.segments, seg)
	b.s.h.OnTranscript(seg)
}

func (b *bridge) toolCall(ctx context.Context, wg *sync.WaitGroup, fc functionCall, ptDone chan<- bool) {
	s := b.s
	switch fc.Name {
	case ToolTakeMessage:
		var a struct {
			CallerName     string `json:"caller_name"`
			Reason         string `json:"reason"`
			CallbackNumber string `json:"callback_number"`
			Urgent         bool   `json:"urgent"`
		}
		if err := json.Unmarshal(fc.Args, &a); err != nil || strings.TrimSpace(a.Reason) == "" {
			_ = s.live.sendToolResponse(fc.ID, map[string]any{"error": "missing or invalid reason"})
			return
		}
		m := Message{
			CallerName:     clean(a.CallerName, 100),
			Reason:         clean(a.Reason, 600),
			CallbackNumber: phoneDigits(a.CallbackNumber),
			Urgent:         a.Urgent,
		}
		b.msg = &m
		s.h.OnMessage(m)
		if fc.silent {
			_ = s.live.sendSilentToolResponse(fc.ID, map[string]any{"result": "ok"})
			return
		}
		// The model needs another response to speak after saving a message.
		b.owe(time.Now())
		_ = s.live.sendToolResponse(fc.ID, map[string]any{"result": "ok"})

	case ToolPutThrough:
		if b.ho != nil {
			// A pickup is in progress. Answer the first such call only if
			// pickup fails (handover.go), any other quietly.
			if b.ho.deferredPT != "" {
				_ = s.live.sendSilentToolResponse(fc.ID, map[string]any{"answered": false})
				return
			}
			b.ptUsed = true
			b.ho.deferredPT = fc.ID
			return
		}
		if !s.call.CanPutThrough() || b.ptUsed {
			_ = s.live.sendToolResponse(fc.ID, map[string]any{"answered": false, "instruction": cueNoPutThrough})
			b.owe(time.Now())
			return
		}
		var a Screening
		if err := json.Unmarshal(fc.Args, &a); err != nil || strings.TrimSpace(a.Reason) == "" {
			_ = s.live.sendToolResponse(fc.ID, map[string]any{"error": "missing or invalid reason"})
			return
		}
		a.CallerName, a.Reason = clean(a.CallerName, 100), clean(a.Reason, 300)
		b.ptUsed, b.ptPending, b.ptCallID = true, true, fc.ID
		b.holdCaller.Store(true)
		b.pl.setRingback(true)
		ptx, cancel := context.WithTimeout(ctx, s.cfg.PutThroughTimeout)
		b.ptCancel = cancel
		wg.Add(1)
		go func() {
			defer wg.Done()
			answered := s.h.PutThrough(ptx, a)
			cancel()
			ptDone <- answered
		}()

	case ToolEndCall:
		if b.ho != nil {
			// The caller stays on the line during pickup.
			_ = s.live.sendSilentToolResponse(fc.ID, map[string]any{"result": "ok"})
			return
		}
		// The response is complete, but the line may still be playing it.
		if !b.endRequested {
			b.endRequested = true
			b.endAt = time.Now()
			// Hanging up on a caller's words without a word back (seen after
			// an English "bye"): ask for the goodbye first.
			b.endNeedsBye = !b.lastInputAt.IsZero() && !b.lastGenAudio.After(b.lastInputAt)
		}
		if b.endNeedsBye && !b.lastGenAudio.After(b.endAt) {
			_ = s.live.sendToolResponse(fc.ID, map[string]any{"result": "ok", "instruction": cueSayGoodbye})
			return
		}
		b.endTurnDone = true
		_ = s.live.sendSilentToolResponse(fc.ID, map[string]any{"result": "ok"})

	default:
		_ = s.live.sendToolResponse(fc.ID, map[string]any{"error": "unknown tool"})
	}
}

// onTick checks the time limit, the goodbye after end_call, and silence.
func (b *bridge) onTick(now time.Time) EndReason {
	s := b.s
	if b.playingComplete {
		if backlog := b.pl.backlog(); backlog < cutBacklog {
			b.closeAssistant(now.Add(backlog))
		}
	}
	if g := b.pl.playbackGaps(); g > b.gapsTraced {
		for ; b.gapsTraced < g; b.gapsTraced++ {
			b.trace("playback_gap")
		}
	}
	b.noteTurn()
	if b.ho != nil {
		// Neither the limit nor the silence rules end a hand-over.
		b.handOverTick(now)
		if b.ho.failed && b.ho.said {
			return b.endHandOver(false)
		}
		return ""
	}
	elapsed := now.Sub(b.start)
	if elapsed >= s.cfg.MaxDuration && now.After(b.graceUntil) {
		return EndTimeLimit
	}
	if b.stalled(now) {
		// Connected, maybe answering pings, but silent (stall.go).
		b.stallSeen = true
		b.trace("stalled")
		return EndAIFailed
	}
	if b.endRequested {
		since := now.Sub(b.endAt)
		if b.endNeedsBye && !b.lastGenAudio.After(b.endAt) && since < s.cfg.EndGrace {
			return "" // waiting for the goodbye asked for
		}
		genQuiet := now.Sub(b.lastGenAudio) >= endGenQuiet
		if (b.endTurnDone || since >= endNoTurnComplete) && genQuiet && !b.pl.busy() && since >= 200*time.Millisecond {
			return EndCall
		}
		if since >= s.cfg.EndGrace {
			return EndCall
		}
		return ""
	}
	if !b.wrapSent && elapsed >= s.cfg.MaxDuration-s.cfg.WrapUpBefore {
		b.wrapSent = true
		_ = s.live.sendText(cueWrapUp)
	}
	if b.ptPending || b.pl.busy() {
		return ""
	}
	last := b.silenceMark
	if ls := b.lastSpeech(); ls.After(last) {
		// Speech as speech.go tells it: a quiet caller resets the count, a
		// steady background doesn't hold it off.
		last = ls
		b.silenceStage = 0
	}
	if lh := b.pl.lastHeard(); lh.After(last) {
		last = lh
	}
	if now.Sub(last) < s.cfg.SilenceAfter {
		return ""
	}
	b.silenceMark = now
	switch b.silenceStage {
	case 0:
		b.silenceStage = 1
		_ = s.live.sendText(cueSilent)
		b.owe(now)
	case 1:
		b.silenceStage = 2
		_ = s.live.sendText(cueSilentEnd)
		b.owe(now)
	default:
		return EndSilence
	}
	return ""
}

// clean trims, folds whitespace, drops control characters and caps the length.
func clean(s string, max int) string {
	s = strings.Join(strings.FieldsFunc(s, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) }), " ")
	if r := []rune(s); len(r) > max {
		s = string(r[:max])
	}
	return s
}

// phoneDigits keeps a leading + and the digits.
func phoneDigits(s string) string {
	var b strings.Builder
	for i, r := range strings.TrimSpace(s) {
		if r >= '0' && r <= '9' || (r == '+' && i == 0) {
			b.WriteRune(r)
		}
	}
	out := b.String()
	if len(out) > 20 {
		out = out[:20]
	}
	return out
}
