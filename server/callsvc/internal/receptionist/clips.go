package receptionist

import (
	"encoding/binary"
	"math"
	"time"
)

// Clip names one recorded line.
type Clip string

const (
	// ClipHandOver is said when a phone picks the call up.
	ClipHandOver Clip = "handover"
	// ClipVoicemail is said when OpenAI failed after the answer and the
	// engine can record the caller: the apology, then the tone.
	ClipVoicemail Clip = "voicemail"
	// ClipUnavailable is said when OpenAI failed and nothing can be
	// recorded: the apology alone, then the call ends.
	ClipUnavailable Clip = "unavailable"
	// ClipVoicemailEnglish is ClipVoicemail in English.
	ClipVoicemailEnglish Clip = "voicemail_en"
	// ClipUnavailableEnglish is ClipUnavailable in English.
	ClipUnavailableEnglish Clip = "unavailable_en"
)

// englishClip is the English recording of a Dutch line.
var englishClip = map[Clip]Clip{
	ClipVoicemail:   ClipVoicemailEnglish,
	ClipUnavailable: ClipUnavailableEnglish,
}

// clipDuration is how long 16 kHz samples play.
func clipDuration(pcm []byte) time.Duration {
	return time.Duration(len(pcm)/2) * time.Second / LineRate
}

// Voicemail tone: 1 kHz for 400 ms at about -12 dBFS, with 10 ms ramps so
// it doesn't click.
const (
	beepFreq     = 1000.0
	beepDuration = 400 * time.Millisecond
	beepAmp      = 8000.0
	beepRamp     = 10 * time.Millisecond
)

// beep is the tone before the caller's message.
func beep() []byte {
	n := int(beepDuration.Seconds() * LineRate)
	ramp := int(beepRamp.Seconds() * LineRate)
	out := make([]byte, 0, 2*n)
	for i := 0; i < n; i++ {
		g := 1.0
		if i < ramp {
			g = float64(i) / float64(ramp)
		} else if n-i < ramp {
			g = float64(n-i) / float64(ramp)
		}
		v := g * beepAmp * math.Sin(2*math.Pi*beepFreq*float64(i)/LineRate)
		out = binary.LittleEndian.AppendUint16(out, uint16(int16(v)))
	}
	return out
}

// clip is a recorded line for this session (clipAudio, or a test's own).
func (c *Config) clip(name Clip, voice string) []byte {
	if c.clips != nil {
		return c.clips[name]
	}
	return clipAudio(name, voice)
}
