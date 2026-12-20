package contract

import (
	"bytes"
	"encoding/base64"
	"errors"
	"image/jpeg"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	MaxWhatsAppPhotoBodyBytes  = 3 << 20 // JSON, including base64 and caption
	MaxWhatsAppPhotoBytes      = 2 << 20
	MaxWhatsAppSuggestions     = 3
	MaxWhatsAppSuggestionChars = 100
)

// WhatsAppPhoto is delivered separately, never on a messages or changes page.
type WhatsAppPhoto struct {
	JPEG []byte `json:"jpeg"`
}

// PhotoData accepts only a base64 string on the device API. The standard
// JSON decoder for []byte would also accept an array of numbers.
type PhotoData []byte

func (p *PhotoData) UnmarshalText(text []byte) error {
	data, err := base64.StdEncoding.Strict().DecodeString(string(text))
	if err != nil {
		return errors.New("invalid base64 photo")
	}
	*p = data
	return nil
}

type SendWhatsAppPhotoRequest struct {
	ChatID WhatsAppChatID `json:"chat_id"`
	Text   string         `json:"text,omitempty"`
	JPEG   PhotoData      `json:"jpeg"`
}

// ValidateWhatsAppPhoto limits the compressed and decoded sizes before
// allocating pixels. The private service must also decode before uploading.
func ValidateWhatsAppPhoto(data []byte) *FieldError {
	if len(data) == 0 || len(data) > MaxWhatsAppPhotoBytes {
		return fieldErr(ErrInvalidField, "jpeg")
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || cfg.Width > 4096 || cfg.Height > 4096 || cfg.Width*cfg.Height > 12_000_000 {
		return fieldErr(ErrInvalidField, "jpeg")
	}
	return nil
}

// The device identifies the newest inbound message. Only the server reads
// the conversation. Replies are editable drafts, never messages to dispatch.
type WhatsAppSuggestionsRequest struct {
	Provider  string            `json:"provider"` // Require consent to the current provider on the requesting phone.
	MessageID WhatsAppMessageID `json:"message_id"`
}
type WhatsAppSuggestions struct {
	Replies []string `json:"replies"`
}

func (s WhatsAppSuggestions) Validate() *FieldError {
	if s.Replies == nil || len(s.Replies) > MaxWhatsAppSuggestions {
		return fieldErr(ErrInvalidField, "replies")
	}
	for i, reply := range s.Replies {
		_, problem := ValidateWhatsAppText(reply)
		if problem != WhatsAppTextOK || strings.TrimSpace(reply) != reply ||
			utf8.RuneCountInString(reply) > MaxWhatsAppSuggestionChars ||
			strings.IndexFunc(reply, unicode.IsControl) >= 0 || strings.ContainsAny(reply, "\u2028\u2029") {
			return fieldErr(ErrInvalidField, "replies")
		}
		for _, prev := range s.Replies[:i] {
			if strings.EqualFold(reply, prev) {
				return fieldErr(ErrInvalidField, "replies")
			}
		}
	}
	return nil
}
