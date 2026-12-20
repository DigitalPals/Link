package engine

import (
	"context"
	"encoding/binary"
	"errors"
	"slices"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// The receptionist self-test: a real OpenAI session on a real Asterisk
// media channel, talking to a second media channel that plays a recorded
// caller, both in one bridge. No trunk, no phones, no history, no push.

// CallerLine is the self-test caller's side of a media channel.
// *receptionist.MediaConn is one.
type CallerLine interface {
	WriteAudio(pcm []byte) error
	Read() (receptionist.MediaEvent, error)
	Close() error
}

// SelfTestDialer is an Assistant that can also connect the self-test's
// caller channel (LiveAssistant does).
type SelfTestDialer interface {
	DialCaller(ctx context.Context, connectionID string) (CallerLine, error)
}

// SelfTestMaxCaller is the longest caller recording.
const SelfTestMaxCaller = 60 * time.Second

const (
	selfTestVoiceRMS    = 300
	selfTestSetupWindow = 10 * time.Second
)

// selfTestTiming paces the conversation; tests shorten it.
type selfTestTiming struct {
	cap   time.Duration // the whole conversation
	greet time.Duration // longest wait for the greeting
	gap   time.Duration // quiet this long after the greeting → the caller speaks
	tail  time.Duration // quiet this long after the reply → hang up
	end   time.Duration // longest wait for the session to end after the hang-up
}

var defaultSelfTestTiming = selfTestTiming{cap: 90 * time.Second, greet: 15 * time.Second, gap: 900 * time.Millisecond,
	tail: 10 * time.Second, end: 10 * time.Second}

// SelfTestReport is the self-test's outcome and timings (milliseconds; -1
// when it never happened). It goes back over the admin socket only and
// holds the test recording's conversation, never a caller's.
type SelfTestReport struct {
	Model      string                 `json:"model"`
	Result     receptionist.Result    `json:"result"`
	EndReason  receptionist.EndReason `json:"end_reason"`
	Error      string                 `json:"error,omitempty"`
	PrepareMS  int64                  `json:"prepare_ms"`
	MediaMS    int64                  `json:"media_ms"`    // both media channels made, bridged and connected
	GreetingMS int64                  `json:"greeting_ms"` // answer → the first assistant audio the caller hears
	CallerMS   int64                  `json:"caller_ms"`   // the recording's length
	ResponseMS int64                  `json:"response_ms"` // end of the recording → the assistant's next audio
	// The bridge's own count from answer to its first audio sent.
	FirstAudioMS int64                  `json:"first_audio_ms"`
	DurationMS   int64                  `json:"duration_ms"`
	Message      *receptionist.Message  `json:"message,omitempty"`
	PutThrough   int                    `json:"put_through_asked"`
	Transcript   []receptionist.Segment `json:"transcript"`
	Audio        []byte                 `json:"audio_wav,omitempty"` // both sides, 16 kHz mono WAV
	Channels     []string               `json:"channels"`
	Cleanup      []string               `json:"cleanup_errors,omitempty"`
}

// selfTestHandler records what the assistant does; a put-through is never
// answered (the test says Alex can't be reached).
type selfTestHandler struct {
	mu      sync.Mutex
	message *receptionist.Message
	asked   int
}

func (h *selfTestHandler) OnMessage(m receptionist.Message) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.message = &m
}

func (h *selfTestHandler) PutThrough(context.Context, receptionist.Screening) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.asked++
	return false
}

func (h *selfTestHandler) OnTranscript(receptionist.Segment) {}

// ReceptionistSelfTest runs one self-test with callerPCM (16 kHz, 16-bit
// mono): it waits for the greeting, plays the caller, waits for the reply
// and the assistant's goodbye, then hangs up and removes what it made. It
// refuses while a call is active or another self-test runs.
func (e *Engine) ReceptionistSelfTest(ctx context.Context, callerPCM []byte) (*SelfTestReport, *APIError) {
	if e.cfg.Assistant == nil || e.cfg.Media == nil {
		return nil, apiErr(contract.ErrServiceUnavailable, "the receptionist is unavailable (no OpenAI key)")
	}
	dialer, ok := e.cfg.Assistant.(SelfTestDialer)
	if !ok {
		return nil, apiErr(contract.ErrServiceUnavailable, "this assistant has no self-test")
	}
	callerPCM = callerPCM[:len(callerPCM)-len(callerPCM)%receptionist.FrameBytes]
	if len(callerPCM) == 0 || time.Duration(len(callerPCM)/2)*time.Second/receptionist.LineRate > SelfTestMaxCaller {
		return nil, fieldAPIErr(contract.ErrInvalidField, "caller", "the caller recording must be 20 ms to 60 s")
	}
	e.mu.Lock()
	healthSeq := e.openaiHealthSeq
	busy := e.selfTesting
	for _, c := range e.state.Calls {
		if c.State.Active() {
			busy = true
		}
	}
	if !busy {
		e.selfTesting = true
	}
	e.mu.Unlock()
	if busy {
		return nil, apiErr(contract.ErrLineBusy, "a call or another self-test is in progress")
	}
	defer func() {
		e.mu.Lock()
		e.selfTesting = false
		e.mu.Unlock()
	}()

	tm := e.selfTestT
	if tm.cap == 0 {
		tm = defaultSelfTestTiming
	}
	ctx, cancel := context.WithTimeout(ctx, tm.cap+selfTestSetupWindow+assistantPrepareTimeout+20*time.Second)
	defer cancel()
	rep := e.runSelfTest(ctx, dialer, callerPCM, tm)
	if ctx.Err() == nil && rep.Error == "" && rep.GreetingMS >= 0 && rep.ResponseMS >= 0 &&
		rep.EndReason == receptionist.EndCall && (rep.Result == receptionist.ResultMessage || rep.Result == receptionist.ResultNoMessage) {
		// A real call can arrive during the test. Its result takes priority.
		// Don't count test audio or dispatch unrelated pending notifications.
		e.mu.Lock()
		if e.openaiHealthSeq == healthSeq {
			e.openaiHealthSeq++ // invalidate any older setup probe still in flight
			e.assistantOutageUntil = time.Time{}
			if a := &e.state.AIUsage; a.OpenAIFailed {
				a.OpenAIFailed = false
				a.Announced = slices.DeleteFunc(a.Announced, func(issue string) bool { return issue == "openai_unavailable" })
				e.openaiLastProbeCategory = ""
				e.saveAsyncLocked("OpenAI self-test recovery", store.DomainState)
				e.log.Info("openai availability recovered", "openai_probe_source", "selftest")
			}
		}
		e.mu.Unlock()
	}
	e.log.Info("receptionist self-test done", "assistant_result", string(rep.Result), "assistant_end", string(rep.EndReason),
		"assistant_model", rep.Model, "prepare_ms", rep.PrepareMS, "first_audio_ms", rep.FirstAudioMS, "duration_ms", rep.DurationMS,
		"segments", len(rep.Transcript))
	return rep, nil
}

func (e *Engine) runSelfTest(ctx context.Context, dialer SelfTestDialer, callerPCM []byte, tm selfTestTiming) *SelfTestReport {
	rep := &SelfTestReport{PrepareMS: -1, MediaMS: -1, GreetingMS: -1, ResponseMS: -1, FirstAudioMS: -1,
		Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, Transcript: []receptionist.Segment{},
		CallerMS: int64(len(callerPCM)/2) * 1000 / receptionist.LineRate}
	id := string(contract.NewCallID())
	callerID := store.SelfTestChannelPrefix + "caller-" + id
	assistantID := store.SelfTestChannelPrefix + "assistant-" + id
	var made []string
	var bridgeID string
	var line CallerLine
	var sess AssistantSession
	fail := func(step string, err error) *SelfTestReport {
		rep.Error = step + ": " + assistantErrorText(err)
		return rep
	}
	// Clean up whatever was made, on a context of its own.
	defer func() {
		cctx, ccancel := context.WithTimeout(e.baseCtx, 5*time.Second)
		defer ccancel()
		if line != nil {
			_ = line.Close()
		}
		if sess != nil {
			sess.Close()
		}
		for _, ch := range made {
			if err := e.ari.HangupChannel(cctx, ch, contract.CauseNormalClearing); err != nil && !errors.Is(err, ari.ErrNotFound) {
				rep.Cleanup = append(rep.Cleanup, "hang up "+ch+": "+assistantErrorText(err))
			}
		}
		if bridgeID != "" {
			if err := e.ari.DestroyBridge(cctx, bridgeID); err != nil && !errors.Is(err, ari.ErrNotFound) {
				rep.Cleanup = append(rep.Cleanup, "destroy bridge: "+assistantErrorText(err))
			}
		}
	}()

	h := &selfTestHandler{}
	e.mu.RLock()
	call := e.assistantCallContext(time.Now(), contract.RemoteParty{}, false, true)
	e.mu.RUnlock()
	t0 := time.Now()
	pctx, pcancel := context.WithTimeout(ctx, assistantPrepareTimeout)
	s, err := e.cfg.Assistant.Prepare(pctx, call, h)
	pcancel()
	if err != nil {
		return fail("prepare", err)
	}
	sess = s
	rep.PrepareMS = time.Since(t0).Milliseconds()

	t1 := time.Now()
	mctx, mcancel := context.WithTimeout(ctx, selfTestSetupWindow)
	defer mcancel()
	callerConn, created, err := e.selfTestChannel(mctx, callerID)
	if created {
		made = append(made, callerID)
	}
	if err != nil {
		return fail("caller channel", err)
	}
	assistantConn, created, err := e.selfTestChannel(mctx, assistantID)
	if created {
		made = append(made, assistantID)
	}
	if err != nil {
		return fail("assistant channel", err)
	}
	rep.Channels = append(rep.Channels, made...)
	// Connect both sockets first: with connection_type=server a media
	// channel enters Stasis (and can be bridged) only once its socket is
	// up, as for a real call (createAssistantMedia, then bridgeAssistant).
	if line, err = dialer.DialCaller(mctx, callerConn); err != nil {
		line = nil
		return fail("caller media", err)
	}
	if err := sess.Connect(mctx, assistantConn); err != nil {
		return fail("assistant media", err)
	}
	bridge, err := e.ari.CreateBridge(mctx, e.bridgeType())
	if err != nil || bridge == nil {
		if err == nil {
			err = errors.New("no bridge returned")
		}
		return fail("bridge", err)
	}
	bridgeID = bridge.ID
	if err := e.addMediaToBridge(mctx, bridgeID, callerID, assistantID); err != nil {
		return fail("bridge", err)
	}
	rep.MediaMS = time.Since(t1).Milliseconds()

	// The conversation.
	answered := time.Now()
	runCtx, runCancel := context.WithTimeout(ctx, tm.cap)
	defer runCancel()
	mouth := newSelfTestMouth(line)
	go mouth.run(runCtx)
	done := make(chan receptionist.Outcome, 1)
	go func() { done <- sess.Run(runCtx) }()
	ear := newSelfTestEar(answered, tm.cap)
	go ear.listen(line)

	var out receptionist.Outcome
	finished := false
	wait := func(until func() bool, limit time.Duration) bool {
		deadline := time.Now().Add(limit)
		tick := time.NewTicker(20 * time.Millisecond)
		defer tick.Stop()
		for time.Now().Before(deadline) {
			select {
			case out = <-done:
				finished = true
				return false
			case <-runCtx.Done():
				return false
			case <-tick.C:
			}
			if until() {
				return true
			}
		}
		return true
	}
	// The greeting: the assistant spoke and then was quiet for a moment.
	wait(func() bool { return ear.quietAfterVoice(answered, tm.gap) }, tm.greet)
	if g := ear.firstVoiceAfter(answered); !g.IsZero() {
		rep.GreetingMS = g.Sub(answered).Milliseconds()
	}
	if !finished && runCtx.Err() == nil {
		ear.markCaller(callerPCM)
		played := mouth.say(runCtx, callerPCM, done, &out, &finished)
		callerEnd := time.Now()
		if played {
			// Until the reply and a quiet tail, or 20 s without any reply.
			wait(func() bool {
				return ear.quietAfterVoice(callerEnd, tm.tail) ||
					(ear.firstVoiceAfter(callerEnd).IsZero() && time.Since(callerEnd) > 2*tm.tail)
			}, tm.cap)
			if r := ear.firstVoiceAfter(callerEnd); !r.IsZero() {
				rep.ResponseMS = r.Sub(callerEnd).Milliseconds()
			}
		}
	}
	if !finished {
		// The caller hangs up: the assistant's channel goes, and the
		// bridge ends its session.
		hctx, hcancel := context.WithTimeout(e.baseCtx, 3*time.Second)
		_ = e.ari.HangupChannel(hctx, assistantID, contract.CauseNormalClearing)
		hcancel()
		select {
		case out = <-done:
		case <-time.After(tm.end):
			runCancel()
			out = <-done
		}
	}
	mouth.stop()
	_ = line.Close()
	ear.wait()

	rep.Model, rep.Result, rep.EndReason = out.Model, out.Result, out.EndReason
	rep.FirstAudioMS, rep.DurationMS = out.FirstAudioMS, out.DurationMS
	if out.Error != "" {
		rep.Error = assistantErrorText(errors.New(out.Error))
	}
	if out.Transcript != nil {
		rep.Transcript = out.Transcript
	}
	h.mu.Lock()
	rep.Message, rep.PutThrough = h.message, h.asked
	h.mu.Unlock()
	if out.Message != nil {
		rep.Message = out.Message
	}
	rep.Audio = receptionist.EncodeWAV16k(1, ear.mix())
	return rep
}

// selfTestChannel makes one media channel and returns its connection id;
// created says whether the channel exists (to be hung up).
func (e *Engine) selfTestChannel(ctx context.Context, id string) (conn string, created bool, err error) {
	ch, err := e.cfg.Media.CreateExternalMedia(ctx, ari.ExternalMediaParams{App: contract.StasisApp, ChannelID: id, Format: assistantMediaFormat})
	if err != nil {
		return "", false, err
	}
	if ch != nil {
		conn = ch.ChannelVars[ari.MediaConnectionVar]
	}
	if conn == "" {
		vars, err := e.ari.GetChannelVariables(ctx, id, ari.MediaConnectionVar)
		if err != nil {
			return "", true, err
		}
		conn = vars[ari.MediaConnectionVar]
	}
	if conn == "" {
		return "", true, errors.New("no media connection id")
	}
	return conn, true, nil
}

// selfTestMouth is the caller's side of the self-test line. Like a phone
// line it sends a frame every 20 ms from the moment it is bridged:
// silence, the recording while it plays, then silence again. OpenAI's
// voice detection needs that trailing silence to hear the caller finish;
// a line that just stops leaves it waiting for more, and the assistant
// never answers (a real call's line never stops: the Gateway sends
// silence, and Asterisk's Opus has dtx=no).
type selfTestMouth struct {
	line    CallerLine
	quit    chan struct{}
	stopped chan struct{}
	once    sync.Once

	mu     sync.Mutex
	pcm    []byte        // what is left of the recording
	played chan struct{} // closed once the recording has gone out
}

func newSelfTestMouth(line CallerLine) *selfTestMouth {
	return &selfTestMouth{line: line, quit: make(chan struct{}), stopped: make(chan struct{})}
}

// run sends one frame per 20 ms until ctx ends, stop, or a write fails.
func (m *selfTestMouth) run(ctx context.Context) {
	defer close(m.stopped)
	silence := make([]byte, receptionist.FrameBytes)
	tick := time.NewTicker(receptionist.FrameDuration)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-m.quit:
			return
		case <-tick.C:
		}
		frame, last := silence, chan struct{}(nil)
		m.mu.Lock()
		if len(m.pcm) >= receptionist.FrameBytes {
			frame, m.pcm = m.pcm[:receptionist.FrameBytes], m.pcm[receptionist.FrameBytes:]
			if len(m.pcm) < receptionist.FrameBytes {
				m.pcm, last = nil, m.played
			}
		}
		m.mu.Unlock()
		if err := m.line.WriteAudio(frame); err != nil {
			return
		}
		if last != nil {
			close(last)
		}
	}
}

// say plays pcm (whole 20 ms frames) in time. It reports whether all of it
// went out before the session ended.
func (m *selfTestMouth) say(ctx context.Context, pcm []byte, done <-chan receptionist.Outcome,
	out *receptionist.Outcome, finished *bool) bool {
	played := make(chan struct{})
	m.mu.Lock()
	m.pcm, m.played = pcm, played
	m.mu.Unlock()
	select {
	case <-played:
		return true
	case o := <-done:
		*out, *finished = o, true
	case <-ctx.Done():
	case <-m.stopped: // a write failed
	}
	return false
}

// stop ends run and waits for it.
func (m *selfTestMouth) stop() {
	m.once.Do(func() { close(m.quit) })
	<-m.stopped
}

// selfTestEar is the caller's ear: what the bridge sends to the caller's
// channel (the assistant), with the time of every audible frame.
type selfTestEar struct {
	start time.Time
	limit int // bytes kept
	done  chan struct{}

	mu       sync.Mutex
	heard    []byte
	voice    []time.Time // audible frames, in order
	caller   []byte
	callerAt int // byte offset in heard where the caller started
}

func newSelfTestEar(start time.Time, capDur time.Duration) *selfTestEar {
	limit := int(capDur/receptionist.FrameDuration+50) * receptionist.FrameBytes
	return &selfTestEar{start: start, limit: limit, done: make(chan struct{})}
}

func (s *selfTestEar) listen(line CallerLine) {
	defer close(s.done)
	for {
		ev, err := line.Read()
		if err != nil {
			return
		}
		if len(ev.Audio) == 0 {
			continue
		}
		now := time.Now()
		s.mu.Lock()
		if len(s.heard) < s.limit {
			s.heard = append(s.heard, ev.Audio...)
		}
		if loud(ev.Audio) {
			s.voice = append(s.voice, now)
		}
		s.mu.Unlock()
	}
}

func (s *selfTestEar) wait() {
	select {
	case <-s.done:
	case <-time.After(3 * time.Second):
	}
}

func loud(frame []byte) bool {
	n := len(frame) / 2
	if n == 0 {
		return false
	}
	var sum int64
	for i := 0; i+1 < len(frame); i += 2 {
		v := int64(int16(binary.LittleEndian.Uint16(frame[i:])))
		sum += v * v
	}
	return sum/int64(n) > selfTestVoiceRMS*selfTestVoiceRMS
}

func (s *selfTestEar) firstVoiceAfter(t time.Time) time.Time {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, v := range s.voice {
		if v.After(t) {
			return v
		}
	}
	return time.Time{}
}

// quietAfterVoice: the assistant spoke after t and has been quiet for gap.
func (s *selfTestEar) quietAfterVoice(t time.Time, gap time.Duration) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.voice) == 0 {
		return false
	}
	last := s.voice[len(s.voice)-1]
	return last.After(t) && time.Since(last) >= gap
}

func (s *selfTestEar) markCaller(pcm []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.caller, s.callerAt = pcm, len(s.heard)
}

// mix lays the caller's recording over what the caller heard.
func (s *selfTestEar) mix() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := append([]byte(nil), s.heard...)
	if need := s.callerAt + len(s.caller); need > len(out) {
		out = append(out, make([]byte, need-len(out))...)
	}
	for i := 0; i+1 < len(s.caller); i += 2 {
		j := s.callerAt + i
		v := int32(int16(binary.LittleEndian.Uint16(out[j:]))) + int32(int16(binary.LittleEndian.Uint16(s.caller[i:])))
		v = max(-32768, min(32767, v))
		binary.LittleEndian.PutUint16(out[j:], uint16(int16(v)))
	}
	return out
}
