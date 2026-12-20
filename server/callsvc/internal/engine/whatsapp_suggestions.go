package engine

import (
	"context"
	"slices"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
)

// WhatsAppSuggestions is a read of one open conversation. The caller cannot
// supply a prompt or a transcript. Missing AI or an unsuitable chat is normal.
func (e *Engine) WhatsAppSuggestions(ctx context.Context, dev contract.DeviceID, chat contract.WhatsAppChatID, id contract.WhatsAppMessageID) (contract.WhatsAppSuggestions, *APIError) {
	empty := contract.WhatsAppSuggestions{Replies: []string{}}
	gen := e.waSync.resetGen.Load()
	if err := e.checkWhatsAppActor(dev); err != nil {
		return empty, err
	}
	if !chat.Valid() {
		return empty, apiErr(contract.ErrNotFound, "chat not found")
	}
	if !id.Valid() {
		return empty, fieldAPIErr(contract.ErrInvalidField, "message_id", "invalid message_id")
	}
	if e.cfg.WhatsAppSuggest == nil || e.whatsapp == nil {
		return empty, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()

	// Keep provider traffic bounded even for repeated opens from one phone.
	allowed, _ := e.limiter.Allow("wa:suggest:"+string(dev), contract.WhatsAppSuggestionsPerDevice, e.now())
	if !allowed {
		return empty, nil
	}

	recent := func() (whatsapp.ReplyContext, *APIError) {
		st, err := e.WhatsAppStatus(ctx, dev)
		if err != nil || st.State != contract.WhatsAppConnected {
			return whatsapp.ReplyContext{}, err
		}
		page, err := e.WhatsAppMessages(ctx, dev, chat, contract.WhatsAppPageQuery{Limit: whatsapp.SuggestionWindow})
		if err != nil {
			return whatsapp.ReplyContext{}, err
		}
		if err := e.checkWhatsAppReply(dev, gen); err != nil {
			return whatsapp.ReplyContext{}, err
		}
		return whatsapp.RecentContext(page, id, e.now()), nil
	}
	before, err := recent()
	if err != nil || len(before.Turns) == 0 {
		return empty, err
	}
	out := contract.WhatsAppSuggestions{Replies: e.cfg.WhatsAppSuggest(ctx, before)}
	if err := e.checkWhatsAppReply(dev, gen); err != nil {
		return empty, err
	}
	if ctx.Err() != nil || len(out.Replies) == 0 || out.Validate() != nil {
		return empty, nil
	}
	// The newest message may have been edited, revoked, or answered on a
	// different phone during inference. Even an earlier turn may have expired.
	after, err := recent()
	if err != nil || before.Group != after.Group || !slices.Equal(before.Turns, after.Turns) {
		return empty, err
	}
	return out, nil
}
