package receptionist

import (
	"testing"
	"time"
)

const englishCaller = "Hi, this is Jan. I'm calling about the invoice, could you please ask for a call back?"

// TestFallbackSpeaksTheCallersLanguage: a caller who clearly spoke English
// hears the English apology and voicemail; everyone else, and a caller
// who said nothing yet, hears Dutch, as does an English caller when this
// build has no English recording.
func TestFallbackSpeaksTheCallersLanguage(t *testing.T) {
	dutchOnly := map[Clip][]byte{
		ClipVoicemail:   testClips[ClipVoicemail],
		ClipUnavailable: testClips[ClipUnavailable],
	}
	for _, tc := range []struct {
		name           string
		said           string
		ready, startOK bool
		clips          map[Clip][]byte
		fallback       Fallback
		heard, not     []float64
	}{
		{"english voicemail", englishCaller, true, true, nil, FallbackVoicemail, []float64{1200, 1000}, []float64{800, 600, 1500}},
		{"english apology", englishCaller, false, false, nil, FallbackApology, []float64{1500}, []float64{800, 600, 1200, 1000}},
		{"english, the recording fails", englishCaller, true, false, nil, FallbackApology, []float64{1200, 1500}, []float64{800, 600, 1000}},
		{"dutch", "Hallo, met Jan. Ik bel over de factuur, kan iemand me terugbellen?", true, true, nil, FallbackVoicemail, []float64{800, 1000}, []float64{1200, 1500}},
		{"said nothing yet", "", true, true, nil, FallbackVoicemail, []float64{800, 1000}, []float64{1200, 1500}},
		{"mostly dutch", "Ja hallo, met Jan, ik bel over de invoice, thank you.", false, false, nil, FallbackApology, []float64{600}, []float64{1200, 1500}},
		{"no english recording", englishCaller, true, true, dutchOnly, FallbackVoicemail, []float64{800, 1000}, []float64{1200, 1500}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			checkLeaks(t)
			v := &vmRec{recHandler: &recHandler{}, ready: tc.ready, startOK: tc.startOK}
			hs := newHarnessFor(t, CallContext{Time: afternoon()}, v, v.recHandler, func(c *Config) {
				vmConfig(c)
				if tc.clips != nil {
					c.clips = tc.clips
				}
			})
			failOpenAIAfter(t, hs, tc.said)
			o := hs.outcome(t, 5*time.Second)
			if o.Fallback != tc.fallback || o.EndReason != EndAIFailed {
				t.Errorf("outcome %s fallback %q, want %q", o.EndReason, o.Fallback, tc.fallback)
			}
			heard := samples(hs.line.Heard())
			for _, f := range tc.heard {
				if amplitude(heard, f, 16000) < 100 {
					t.Errorf("the %v Hz line wasn't heard", f)
				}
			}
			for _, f := range tc.not {
				if amplitude(heard, f, 16000) > 50 {
					t.Errorf("the %v Hz line played", f)
				}
			}
		})
	}
}

// TestEnglishLineFallsBackToDutch: line picks the Dutch recording when the
// English one is missing, and never an English one for a Dutch caller.
func TestEnglishLineFallsBackToDutch(t *testing.T) {
	b := &bridge{s: &Session{cfg: Config{clips: map[Clip][]byte{
		ClipVoicemail:        {1, 2},
		ClipVoicemailEnglish: {3, 4},
		ClipUnavailable:      {5, 6},
		ClipHandOver:         {7, 8},
	}}}}
	for _, tc := range []struct {
		c       Clip
		english bool
		want    Clip
	}{
		{ClipVoicemail, true, ClipVoicemailEnglish},
		{ClipVoicemail, false, ClipVoicemail},
		{ClipUnavailable, true, ClipUnavailable}, // no English recording
		{ClipUnavailable, false, ClipUnavailable},
		{ClipHandOver, true, ClipHandOver}, // no English version at all
	} {
		if got, pcm := b.line(tc.c, tc.english); got != tc.want || pcm == nil {
			t.Errorf("line(%s, english %v) = %s, want %s", tc.c, tc.english, got, tc.want)
		}
	}
}
