package contract

import (
	"encoding/base64"
	"fmt"
	"log/slog"
	"strings"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/sms"
)

const (
	SMSNextPath     = "/gateway/v1/sms/next"
	SMSIncomingPath = "/gateway/v1/sms/incoming"
	SMSResultPath   = "/gateway/v1/sms/result"
	MaxSMSBytes     = 192 * 1024
	MaxSMSTextBytes = 128 * 1024
	MaxSMSParts     = 255
)

// Keep the JSON alphabet identical across codecs, including for text with
// HTML characters, control codes and Unicode line separators.
type SMSData string

func (SMSData) Format(s fmt.State, _ rune)   { fmt.Fprint(s, "[sms data]") }
func (SMSData) LogValue() slog.Value         { return slog.StringValue("[sms data]") }
func (SMSData) MarshalJSON() ([]byte, error) { return nil, errSensitive }

func EncodeSMSData(text string) SMSData {
	return SMSData(base64.RawURLEncoding.EncodeToString([]byte(text)))
}

// Text returns sensitive UTF-8 only for canonical data. Never log the result.
func (d SMSData) Text() (string, bool) {
	raw, err := base64.RawURLEncoding.Strict().DecodeString(string(d))
	if err != nil || len(raw) == 0 || len(raw) > MaxSMSTextBytes || !utf8.Valid(raw) ||
		base64.RawURLEncoding.EncodedLen(len(raw)) != len(d) {
		return "", false
	}
	return string(raw), true
}

func validSMSID(binding, id Token) bool {
	return binding.Valid() && id.Valid() && binding != id
}

type smsCommand[T, D ~string] struct {
	Binding T `json:"binding"`
	ID      T `json:"id"`
	To      D `json:"to"`
	Body    D `json:"body"`
}

type SMSCommand smsCommand[Token, SMSData]

func (SMSCommand) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[sms command]") }
func (SMSCommand) LogValue() slog.Value       { return slog.StringValue("[sms command]") }

func (m SMSCommand) wire() any {
	return smsCommand[string, string]{string(m.Binding), string(m.ID), string(m.To), string(m.Body)}
}

func (m SMSCommand) Valid() bool {
	to, ok := m.To.Text()
	_, body := m.Body.Text()
	return validSMSID(m.Binding, m.ID) && ok && strings.HasPrefix(to, "+") && DialTarget(to) && body
}

type smsIncoming[T, D ~string] struct {
	Binding  T     `json:"binding"`
	ID       T     `json:"id"`
	Received int64 `json:"received"`
	Sender   D     `json:"sender"`
	Body     D     `json:"body"`
}

type SMSIncoming smsIncoming[Token, SMSData]

func (SMSIncoming) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[sms incoming]") }
func (SMSIncoming) LogValue() slog.Value       { return slog.StringValue("[sms incoming]") }

func (m SMSIncoming) wire() any {
	return smsIncoming[string, string]{string(m.Binding), string(m.ID), m.Received, string(m.Sender), string(m.Body)}
}

func (m SMSIncoming) Valid() bool {
	sender, ok := m.Sender.Text()
	_, body := m.Body.Text()
	return validSMSID(m.Binding, m.ID) && m.Received > 0 && m.Received <= 253402300799999 &&
		ok && len(sender) <= 64 && body
}

// SMSDecision is made under the journal lock after a successful lookup.
// Only Reserve permits a new durable insert. Reconcile never releases work.
type SMSDecision string

const (
	SMSReject    SMSDecision = "reject"
	SMSReserve   SMSDecision = "reserve"
	SMSReconcile SMSDecision = "reconcile"
)

func decideSMS[T comparable](eligible bool, current T, previous *T) SMSDecision {
	if !eligible {
		return SMSReject
	}
	if previous == nil {
		return SMSReserve
	}
	if *previous == current {
		return SMSReconcile
	}
	return SMSReject
}

func (m SMSCommand) Decide(binding Token, routes Routes, previous *SMSCommand) SMSDecision {
	return decideSMS(routes.SMS && binding == m.Binding && m.Valid(), m, previous)
}

func (m SMSIncoming) Decide(binding Token, routes Routes, previous *SMSIncoming) SMSDecision {
	return decideSMS(routes.SMS && binding == m.Binding && m.Valid(), m, previous)
}

type Delivery string

const (
	DeliveryUnknown Delivery = "unknown"
	Delivered       Delivery = "delivered"
	DeliveryFailed  Delivery = "failed"
)

type smsResult[T ~string] struct {
	Binding  T                `json:"binding"`
	ID       T                `json:"id"`
	Parts    int              `json:"parts"`
	Send     sms.AttemptState `json:"send"`
	Delivery Delivery         `json:"delivery"`
}

type SMSResult smsResult[Token]

func (SMSResult) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[sms result]") }
func (SMSResult) LogValue() slog.Value       { return slog.StringValue("[sms result]") }

func (r SMSResult) wire() any {
	return smsResult[string]{string(r.Binding), string(r.ID), r.Parts, r.Send, r.Delivery}
}

func (r SMSResult) Valid() bool {
	if !validSMSID(r.Binding, r.ID) || r.Parts < 0 || r.Parts > MaxSMSParts {
		return false
	}
	switch r.Send {
	case sms.AttemptSent:
		return r.Parts > 0 && (r.Delivery == DeliveryUnknown || r.Delivery == Delivered || r.Delivery == DeliveryFailed)
	case sms.AttemptFailed:
		return r.Delivery == DeliveryUnknown
	case sms.AttemptUncertain:
		return r.Parts > 0 && r.Delivery == DeliveryUnknown
	}
	return false
}

// Accept only a known, released attempt. Results can add evidence, never
// erase it. Do not treat a result as a new send request.
func (r SMSResult) Advances(binding, id Token, previous *SMSResult) bool {
	if !r.Valid() || r.Binding != binding || r.ID != id {
		return false
	}
	return previous == nil || (previous.Valid() && previous.Binding == binding && previous.ID == id &&
		previous.Parts == r.Parts && (previous.Send == sms.AttemptUncertain || previous.Send == r.Send) &&
		(previous.Delivery == DeliveryUnknown || previous.Delivery == r.Delivery))
}
