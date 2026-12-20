package receptionist

import (
	"context"
	"errors"
	"fmt"
	"time"
)

// previewPrompt tells the model to read the sample text and nothing else.
const previewPrompt = "Je leest een voorbeeldzin voor, zodat iemand je stem kan horen. " +
	"Lees de tekst van de gebruiker letterlijk en rustig voor, in het Nederlands. " +
	"Zeg niets anders: geen inleiding, geen vraag, geen reactie."

// ErrPreviewTooLong means the spoken sample went past its size cap.
var ErrPreviewTooLong = errors.New("openai realtime: spoken sample too long")

// Speak has the Realtime model read text aloud in voice, for the voice samples
// of the settings (GET /v1/assistant/voices/{voice_id}/preview). It is one
// short session with no caller and no tools: only text goes to OpenAI, and
// only audio comes back. It returns the 16-bit mono PCM of the model's
// first turn and its sample rate (OpenAI's own, 24 kHz). More than
// maxBytes of audio is ErrPreviewTooLong; ctx bounds the whole session.
func Speak(ctx context.Context, cfg Config, voice, text string, maxBytes int) (pcm []byte, rate int, err error) {
	live, err := dialLive(ctx, liveSetup{
		URL:     cfg.LiveURL,
		APIKey:  cfg.APIKey,
		Models:  cfg.Models,
		Voice:   orDefault(voice, cfg.Voice),
		System:  previewPrompt,
		netDial: cfg.netDial,
	})
	if err != nil {
		return nil, 0, err
	}
	defer live.close()

	// The cancel's past deadline ends a read that is waiting.
	stop := context.AfterFunc(ctx, func() { _ = live.ws.SetReadDeadline(time.Unix(1, 0)) })
	defer stop()
	if err := live.sendText(text); err != nil {
		return nil, 0, &liveError{op: "send text", cause: err}
	}
	for {
		msg, err := live.read()
		if err != nil {
			if ctx.Err() != nil {
				return nil, 0, ctx.Err()
			}
			return nil, 0, &liveError{op: "read", cause: err}
		}
		sc := msg.ServerContent
		if sc == nil {
			continue
		}
		if part, r := sc.audio(); len(part) > 0 {
			if rate != 0 && r != rate {
				return nil, 0, fmt.Errorf("openai realtime: sample rate changed from %d to %d Hz", rate, r)
			}
			rate = r
			if len(pcm)+len(part) > maxBytes {
				return nil, 0, ErrPreviewTooLong
			}
			pcm = append(pcm, part...)
		}
		if sc.TurnComplete || sc.Interrupted {
			if len(pcm) == 0 {
				return nil, 0, errors.New("openai realtime: the sample has no audio")
			}
			return pcm[:len(pcm)&^1], rate, nil
		}
	}
}
