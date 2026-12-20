package receptionist

import (
	"context"
	"encoding/binary"
	"math"
	"sync"
	"time"
)

// player paces the assistant's audio onto the line: one 20 ms frame per tick,
// a small lead ahead of real time so Asterisk never runs dry, and nothing more
// queued on the Asterisk side than that lead. The rest waits here, so a
// barge-in drops it at once (flush here plus FLUSH_MEDIA for the lead).
//
// With room tone on, the line never goes silent: the tone is mixed under the
// speech, and between turns tone frames go out just in time (one frame
// ahead, not the speech lead). When a turn begins and only tone is queued on
// the line, that tone is flushed first, so the room tone adds no delay.
type player struct {
	audioReady <-chan struct{}
	write      func([]byte) error
	flushLine  func() error // FLUSH_MEDIA; nil when there is no line to flush
	lead       time.Duration
	now        func() time.Time

	mu          sync.Mutex
	tone        *roomTone // nil: no room tone
	q           []byte
	lastPush    time.Time
	xoff        bool
	ringback    bool
	ringPhase   int // samples into the ringback cadence
	burstStart  time.Time
	burstSent   int       // frames sent since burstStart
	playedTo    time.Time // when the last sent frame finishes playing
	firstAt     time.Time // first frame ever sent
	lastAudio   time.Time // last assistant frame (not ringback or room tone) sent
	lastNonTone time.Time // last speech or ringback frame sent
	generating  bool      // OpenAI is still sending this turn's audio
	genHeard    bool      // speech went out since generating began
	inGap       bool      // the line has had no speech since genHeard
	gaps        int       // speech that resumed after a gap inside a turn
	err         error
}

const (
	playerLead      = 60 * time.Millisecond
	toneLead        = FrameDuration              // room tone alone: one frame ahead
	partialFrameAge = 80 * time.Millisecond      // pad a partial tail this long after the last push
	maxQueueBytes   = LineRate * 2 * 180         // three minutes of speech; more is a runaway
	toneSeedMix     = uint64(0x5851f42d4c957f2d) // varies the room tone between calls
)

type frameKind int

const (
	frameSpeech frameKind = iota + 1
	frameRing
	frameTone
)

func newPlayer(write func([]byte) error) *player {
	return &player{write: write, lead: playerLead, now: time.Now}
}

// setRoomTone turns the room tone on at a level (RMS dBFS), or off with ok
// false. Call it before run.
func (p *player) setRoomTone(dbfs float64, ok bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !ok {
		p.tone = nil
		return
	}
	p.tone = newRoomTone(dbfs, uint64(p.now().UnixNano())^toneSeedMix)
}

// push queues 16 kHz audio.
func (p *player) push(pcm []byte) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.q)+len(pcm) > maxQueueBytes {
		return
	}
	p.q = append(p.q, pcm...)
	p.lastPush = p.now()
}

// flush drops everything not yet sent here and on the line (barge-in).
func (p *player) flush() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.q = nil
	now := p.now()
	if p.playedTo.After(now) {
		p.playedTo = now
	}
	if p.lastAudio.After(now) {
		p.lastAudio = now
	}
	if p.lastNonTone.After(now) {
		p.lastNonTone = now
	}
	p.burstSent = 0
	p.burstStart = time.Time{}
	p.generating, p.inGap = false, false
	if p.flushLine != nil {
		_ = p.flushLine()
	}
}

func (p *player) setXoff(v bool) {
	p.mu.Lock()
	p.xoff = v
	p.mu.Unlock()
}

// setGenerating tells the player whether OpenAI is still sending the current
// turn: speech that resumes after the line had none in the meantime counts
// as a playback gap. (OpenAI says the turn is done a moment after its last
// audio, so the quiet after a turn's last word is no gap.)
func (p *player) setGenerating(on bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if on != p.generating {
		p.genHeard, p.inGap = false, false
	}
	p.generating = on
}

// playbackGaps is how often the caller heard a gap inside the assistant's
// turn: its speech stopped and went on because OpenAI's audio came late.
func (p *player) playbackGaps() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.gaps
}

// setRingback plays a Dutch ringing tone (425 Hz, 1 s on, 4 s off) whenever
// there is no speech to play.
func (p *player) setRingback(on bool) {
	p.mu.Lock()
	p.ringback = on
	p.ringPhase = 0
	p.mu.Unlock()
}

// backlog is how long until everything queued has been heard.
func (p *player) backlog() time.Duration {
	p.mu.Lock()
	defer p.mu.Unlock()
	d := time.Duration(len(p.q)/2) * time.Second / LineRate
	if ahead := p.playedTo.Sub(p.now()); ahead > 0 {
		d += ahead
	}
	return d
}

// busy reports whether speech is queued or still playing.
func (p *player) busy() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return len(p.q) > 0 || p.lastAudio.Add(FrameDuration).After(p.now())
}

// lastHeard is when the caller last heard assistant speech (end of the last
// frame).
func (p *player) lastHeard() time.Time {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.lastAudio.IsZero() {
		return time.Time{}
	}
	return p.lastAudio.Add(FrameDuration)
}

func (p *player) first() time.Time {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.firstAt
}

// maxTickFrames bounds the frames one tick writes: a new burst needs its
// lead and one more. A line whose writes take longer than a frame never
// gets ahead (with room tone there is always a frame to send), so without
// the bound a tick would write on, holding mu, until a write failed.
const maxTickFrames = int(playerLead/FrameDuration) + 2

// run sends frames until ctx ends or a write fails.
func (p *player) run(ctx context.Context) error {
	t := time.NewTicker(FrameDuration / 2)
	defer t.Stop()
	for {
		if err := p.tick(ctx); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return nil
		case <-t.C:
		}
	}
}

// tick sends what is due now: at most maxTickFrames frames, and none once
// ctx has ended.
func (p *player) tick(ctx context.Context) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.err != nil {
		return p.err
	}
	for n := 0; !p.xoff && n < maxTickFrames && ctx.Err() == nil; n++ {
		now := p.now()
		active := !p.burstStart.IsZero()
		sentTo := p.burstStart.Add(time.Duration(p.burstSent) * FrameDuration)
		if active && sentTo.Sub(now) >= p.lead {
			return nil // far enough ahead
		}
		frame, kind := p.nextFrame(now, active && sentTo.Sub(now) >= toneLead)
		if frame == nil {
			if active && !sentTo.After(now) {
				p.burstStart = time.Time{} // ran dry; Asterisk fills with silence
				p.noteGap()
			}
			return nil
		}
		if kind == frameSpeech && active && sentTo.After(now) && !p.lastNonTone.Add(FrameDuration).After(now) {
			// Only room tone is queued on the line: drop it, so the turn
			// starts now and not behind the tone.
			if p.flushLine != nil {
				if err := p.flushLine(); err != nil {
					p.err = err
					return err
				}
			}
			active = false
		}
		if !active || sentTo.Before(now) {
			p.burstStart, p.burstSent = now, 0
			sentTo = now
		}
		if err := p.write(frame); err != nil {
			p.err = err
			return err
		}
		p.burstSent++
		p.playedTo = sentTo.Add(FrameDuration)
		switch kind {
		case frameSpeech:
			if p.firstAt.IsZero() {
				p.firstAt = sentTo
			}
			p.lastAudio, p.lastNonTone = sentTo, sentTo
			if p.inGap && p.generating {
				p.gaps++
			}
			p.genHeard, p.inGap = true, false
		case frameRing:
			p.lastNonTone = sentTo
		case frameTone:
			p.noteGap()
		}
	}
	return nil
}

// noteGap marks a stretch without speech while OpenAI is mid-turn; it counts
// once the turn's speech resumes. Called with mu held.
func (p *player) noteGap() {
	if p.generating && p.genHeard {
		p.inGap = true
	}
}

// nextFrame takes one frame of speech (with room tone under it), pads a
// stale partial tail, or makes a ringback or room-tone frame. toneAhead: the
// line already has a frame queued, so no room tone is needed yet. Called
// with mu held.
func (p *player) nextFrame(now time.Time, toneAhead bool) (frame []byte, kind frameKind) {
	if p.audioReady != nil {
		select {
		case <-p.audioReady:
			p.audioReady = nil
		default:
			if toneAhead {
				return nil, 0
			}
			// Even with room tone disabled, keep RTP flowing for verification.
			return p.withTone(make([]byte, FrameBytes)), frameTone
		}
	}
	switch {
	case len(p.q) >= FrameBytes:
		frame = make([]byte, FrameBytes)
		copy(frame, p.q)
		p.q = p.q[FrameBytes:]
		return p.withTone(frame), frameSpeech
	case len(p.q) > 0 && now.Sub(p.lastPush) >= partialFrameAge:
		frame = make([]byte, FrameBytes)
		copy(frame, p.q)
		p.q = nil
		return p.withTone(frame), frameSpeech
	case len(p.q) == 0 && p.ringback:
		return p.ringFrame(), frameRing
	case p.tone != nil && !toneAhead:
		return p.tone.frame(), frameTone
	}
	return nil, 0
}

func (p *player) withTone(frame []byte) []byte {
	if p.tone != nil {
		return p.tone.mix(frame)
	}
	return frame
}

func (p *player) ringFrame() []byte {
	const samples = FrameBytes / 2
	const cycle = 5 * LineRate // 1 s on, 4 s off
	frame := make([]byte, 0, FrameBytes)
	for i := 0; i < samples; i++ {
		var v float64
		if pos := p.ringPhase % cycle; pos < LineRate {
			v = 3000 * math.Sin(2*math.Pi*425*float64(pos)/LineRate)
		}
		frame = binary.LittleEndian.AppendUint16(frame, uint16(int16(v)))
		p.ringPhase++
	}
	return frame
}
