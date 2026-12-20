package contract

import (
	"context"
	"crypto/sha1"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"time"
)

// PushPayloadVersion is the "v" field of every push payload. An app that
// receives a higher version than it knows still treats a VoIP push as an
// incoming call (iOS must report every VoIP push to CallKit).
const PushPayloadVersion = 1

// MaxPushPayloadBytes is the hard cap the service enforces on an encoded
// payload. APNs VoIP allows 5120 bytes and FCM 4096; Link payloads are about
// 200 bytes, the cap catches accidents.
const MaxPushPayloadBytes = 1024

// PushKind is the "kind" field of a push payload.
type PushKind string

const (
	// PushCallIncoming wakes a device for an inbound call. The device shows
	// the system incoming-call UI at once (CallKit / CallStyle). When the
	// device has a push key the push carries Caller, the remote number
	// encrypted for that device (see EncryptCaller), so the phone shows the
	// real caller from the first moment; otherwise it shows a placeholder
	// and fetches GET /v1/calls/{call_id} for the number. It is the only kind
	// sent as an APNs VoIP push. Screened marks the second ring of a call
	// the assistant put through (state screening): the phone shows that
	// the assistant screened the call and reads the caller's name and
	// reason from the call (CallView.Assistant.Screening, over the event
	// stream or GET /v1/calls/{call_id}); the push never carries them.
	// Ring is the ring the push starts (ring.go): FirstRing for the first
	// ring, a later ring for the screened one. The app sends it back with
	// its answer, decline or send to the assistant.
	PushCallIncoming PushKind = "call.incoming"
	// PushCallEnded tells an Android device to stop ringing for call_id;
	// Reason says why. Sent over FCM only, to every Android device that was
	// ringing when it stopped ringing for a reason other than its own decline
	// or answer. Screened marks the call.ended that stops the ring of a call
	// the assistant put through (the second ring): its own push, apart from
	// the call.ended that stopped the first ring, so it is neither dropped as
	// a repeat nor taken for the first ring's. Ring is the ring it ends
	// (ring.go): a call.ended that arrives late, after a later ring of the
	// call started, must not end that ring, so the app ignores one for an
	// older ring than the one it shows.
	//
	// It is never sent to iOS: since iOS 13 every PushKit VoIP push must make
	// the app report a new incoming call to CallKit, and an app that receives
	// VoIP pushes without doing so is throttled and then cut off from VoIP
	// pushes. iOS learns that ringing stopped from the event stream (and
	// GET /v1/calls/{call_id}), which the app keeps open while CallKit shows
	// the call, and from the ring deadline in the incoming push.
	PushCallEnded PushKind = "call.ended"
	// PushSMSReceived tells a device that a new inbound SMS arrived. It
	// carries ONLY message_id (never the message body or sender number); the
	// app fetches the message over pinned HTTPS. Android gets it as an FCM
	// data push; an iPhone that registered an alert token gets it as an APNs
	// alert push with a fixed text (SMSAlertTitle, SMSAlertBody). Never sent
	// over APNs VoIP.
	PushSMSReceived PushKind = "sms.received"
	// PushLineStatus tells every phone that a line issue (Issue) went down or
	// was restored (Status). FCM data push to Android; APNs alert push with
	// LineAlertText to an iPhone with an alert token. Never sent over APNs
	// VoIP.
	PushLineStatus PushKind = "line.status"
	// PushGatewayChanged tells every phone that the Link Gateway was paired
	// or removed, or a switch changed (Change), so a change no one expected
	// is noticed. FCM data push to Android; APNs alert push with
	// GatewayAlertText to an iPhone with an alert token. Never sent over
	// APNs VoIP.
	PushGatewayChanged PushKind = "gateway.changed"
	// PushServerChanged tells the other phones that a shared setting
	// changed (ServerChange), so a change made on one phone is noticed on
	// the others. Never sent to the phone that made it. FCM data push to
	// Android; APNs alert push with ServerAlertText to an iPhone with an
	// alert token. Never sent over APNs VoIP.
	PushServerChanged PushKind = "server.changed"
	// PushAssistantMessage tells every enabled phone that the assistant
	// took a message on call_id. Quiet hours at call end suppress this
	// notice permanently. It carries only the call id; the app reads
	// the message in the call's history entry (HistoryEntry.Assistant).
	// FCM data push to Android; APNs alert push with AssistantAlertTitle
	// and AssistantAlertBody to an iPhone with an alert token. Never sent
	// over APNs VoIP.
	PushAssistantMessage PushKind = "assistant.message"
	// PushAssistantAnswering tells every enabled phone that the assistant
	// answered call_id (the call moved to state assistant), so the owner can
	// follow the call and pick up. It carries only the call id: never the
	// caller, a name or text. It is not sent for a call that arrived
	// during quiet hours. FCM data push to Android, whose app writes its
	// own notification; APNs alert push with AssistantAnsweringAlertTitle
	// and AssistantAnsweringAlertBody to an iPhone with an alert token.
	// SuspectedSpam marks a call Google Phone on the Pixel labelled as spam:
	// then both phones show SpamAnsweringAlertTitle and
	// SpamAnsweringAlertBody instead. Never sent over APNs VoIP.
	PushAssistantAnswering PushKind = "assistant.answered"
	// PushWhatsAppReceived tells a phone that asked for them
	// (PushRegistration.WhatsAppAlerts) that a new WhatsApp message arrived
	// in ChatID (whatsapp.go; at most one per chat and phone in
	// WhatsAppPushInterval). It carries ONLY the opaque chat id: never a
	// name, number or text; the app reads the chat over pinned HTTPS when it
	// is opened. FCM data push to Android; APNs alert push with
	// WhatsAppAlertTitle and WhatsAppAlertBody to an iPhone with an alert
	// token. Never sent over APNs VoIP.
	PushWhatsAppReceived PushKind = "whatsapp.received"
)

// AllPushKinds lists every PushKind.
var AllPushKinds = []PushKind{PushCallIncoming, PushCallEnded, PushSMSReceived, PushLineStatus, PushGatewayChanged, PushServerChanged,
	PushAssistantMessage, PushAssistantAnswering, PushWhatsAppReceived}

// PushEndReason is the "reason" of a call.ended push: answered_elsewhere, or
// the EndReason of the call, or assistant (PushAssistantAnswered) when the
// assistant answered the call or took it back after a put-through.
type PushEndReason string

// PushAssistantAnswered: the assistant has the call; stop ringing.
const PushAssistantAnswered = PushEndReason(EndAssistant)

// PushAnsweredElsewhere: another device won the call.
const PushAnsweredElsewhere PushEndReason = "answered_elsewhere"

// AllPushEndReasons lists every valid PushEndReason.
var AllPushEndReasons = func() []PushEndReason {
	out := []PushEndReason{PushAnsweredElsewhere}
	for _, r := range AllEndReasons {
		out = append(out, PushEndReason(r))
	}
	return out
}()

// Supports reports whether provider p carries push kind k: APNs VoIP only
// call.incoming, FCM call.incoming, call.ended, sms.received, line.status,
// gateway.changed, server.changed, assistant.message, assistant.answered
// and whatsapp.received.
// APNs alert pushes to an iPhone's alert token are a separate channel: see
// PushTarget.Supports and APNsAlertKind.
func (p PushProvider) Supports(k PushKind) bool {
	switch p {
	case PushAPNsVoIP:
		return k == PushCallIncoming
	case PushFCM:
		return k == PushCallIncoming || k == PushCallEnded || k == PushSMSReceived || k == PushLineStatus || k == PushGatewayChanged ||
			k == PushServerChanged || k == PushAssistantMessage || k == PushAssistantAnswering || k == PushWhatsAppReceived
	}
	return false
}

// APNsAlertKind reports whether kind k is sent to an iPhone as a regular
// (alert) APNs push to its alert token: sms.received, line.status,
// gateway.changed, server.changed, assistant.message, assistant.answered
// and whatsapp.received.
func APNsAlertKind(k PushKind) bool {
	return k == PushSMSReceived || k == PushLineStatus || k == PushGatewayChanged || k == PushServerChanged || k == PushAssistantMessage ||
		k == PushAssistantAnswering || k == PushWhatsAppReceived
}

// PushMessage is the whole content of a wake-up push. It deliberately carries
// no phone number in clear, no name, SMS body, SIP detail or secret: only
// what a locked phone needs to start/stop ringing, refresh the SMS inbox or
// say that the line is down. The caller's number travels only as Caller,
// encrypted with the receiving device's own push key, so a call.incoming
// message is built per device.
type PushMessage struct {
	Version   int           `json:"v"`
	Kind      PushKind      `json:"kind"`
	CallID    CallID        `json:"call_id,omitempty"`    // call.incoming, call.ended, assistant.message and assistant.answered only
	MessageID MessageID     `json:"message_id,omitempty"` // sms.received only
	Reason    PushEndReason `json:"reason,omitempty"`     // call.ended only
	Caller    string        `json:"caller,omitempty"`     // call.incoming only, and only for a device with a push key
	// Screened is call.incoming and call.ended only: true for the ring of a
	// call the assistant put through and for the call.ended that stops that
	// ring. In FCM data it is "1", and absent when false.
	Screened bool `json:"screened,omitempty"`
	// Ring is call.incoming and call.ended only: the ring this push starts
	// or ends (ring.go), FirstRing without Screened and a later ring with
	// it. In FCM data it is a decimal string. Absent from servers before
	// rings.
	Ring int `json:"ring,omitempty"`
	// SuspectedSpam is assistant.answered only: true when the call carried
	// CallView.SuspectedSpam when the assistant answered it (spam.go). In
	// FCM data it is "1", and absent when false.
	SuspectedSpam bool          `json:"suspected_spam,omitempty"`
	Issue         LineIssue     `json:"issue,omitempty"`  // line.status only
	Status        LineStatus    `json:"status,omitempty"` // line.status only
	Change        GatewayChange `json:"change,omitempty"` // gateway.changed only
	// ServerChange is server.changed only. It has its own field because
	// Change is typed for the Gateway.
	ServerChange ServerChange `json:"server_change,omitempty"`
	// ChatID is whatsapp.received only: the opaque WhatsApp chat the new
	// message is in.
	ChatID    WhatsAppChatID `json:"chat_id,omitempty"`
	ExpiresAt int64          `json:"expires_at"` // unix seconds; incoming: ring deadline
	SentAtMS  int64          `json:"sent_at_ms"` // unix milliseconds, for latency measurement
}

// NewIncomingPush builds the call.incoming message for the first ring of
// a call (FirstRing), ringing until ringExpiresAt.
func NewIncomingPush(id CallID, ringExpiresAt, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushCallIncoming,
		CallID:    id,
		Ring:      FirstRing,
		ExpiresAt: ringExpiresAt.Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewScreenedPush builds the call.incoming message for a call the
// assistant put through: its ring (CallView.Ring, after FirstRing),
// ringing until ringExpiresAt.
func NewScreenedPush(id CallID, ring int, ringExpiresAt, now time.Time) PushMessage {
	m := NewIncomingPush(id, ringExpiresAt, now)
	m.Screened = true
	m.Ring = ring
	return m
}

// NewScreenedEndedPush builds the call.ended message that stops the ring
// of a call the assistant put through (NewScreenedPush): its ring
// (CallView.Ring, after FirstRing).
func NewScreenedEndedPush(id CallID, ring int, reason PushEndReason, now time.Time) PushMessage {
	m := NewEndedPush(id, reason, now)
	m.Screened = true
	m.Ring = ring
	return m
}

// NewAssistantMessagePush builds the assistant.message push for the call
// on which the assistant took a message.
func NewAssistantMessagePush(id CallID, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushAssistantMessage,
		CallID:    id,
		ExpiresAt: now.Add(AssistantPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewAssistantAnsweringPush builds the assistant.answered push for the
// call the assistant answered at now.
func NewAssistantAnsweringPush(id CallID, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushAssistantAnswering,
		CallID:    id,
		ExpiresAt: now.Add(AssistantAnsweringPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewSuspectedSpamAnsweringPush is NewAssistantAnsweringPush for a call
// that carries CallView.SuspectedSpam when the assistant answers it: on its
// own or after a phone sent it, and above all when Link sent it because of
// the label (spam.go). Its delivery id is the same as without the flag:
// still one assistant.answered per call and phone.
func NewSuspectedSpamAnsweringPush(id CallID, now time.Time) PushMessage {
	m := NewAssistantAnsweringPush(id, now)
	m.SuspectedSpam = true
	return m
}

// NewEndedPush builds the call.ended message that stops the first ring of
// a call (FirstRing).
func NewEndedPush(id CallID, reason PushEndReason, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushCallEnded,
		CallID:    id,
		Ring:      FirstRing,
		Reason:    reason,
		ExpiresAt: now.Add(EndedPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewSMSReceivedPush builds the minimal sms.received wake-up push (zero
// message body and zero sender number).
func NewSMSReceivedPush(id MessageID, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushSMSReceived,
		MessageID: id,
		ExpiresAt: now.Add(SMSPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewLineStatusPush builds the line.status push for a transition of issue
// to status detected at now. Every retry reuses the message, so its
// sent_at_ms (the transition time) also identifies the transition.
func NewLineStatusPush(issue LineIssue, status LineStatus, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushLineStatus,
		Issue:     issue,
		Status:    status,
		ExpiresAt: now.Add(LinePushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewGatewayChangedPush builds the gateway.changed push for change at now.
func NewGatewayChangedPush(change GatewayChange, now time.Time) PushMessage {
	return PushMessage{
		Version:   PushPayloadVersion,
		Kind:      PushGatewayChanged,
		Change:    change,
		ExpiresAt: now.Add(GatewayPushTTL).Unix(),
		SentAtMS:  now.UnixMilli(),
	}
}

// NewServerChangedPush builds the server.changed push for change at now.
func NewServerChangedPush(change ServerChange, now time.Time) PushMessage {
	return PushMessage{
		Version:      PushPayloadVersion,
		Kind:         PushServerChanged,
		ServerChange: change,
		ExpiresAt:    now.Add(ServerPushTTL).Unix(),
		SentAtMS:     now.UnixMilli(),
	}
}

// Validate checks a message before it is sent and after it is received.
func (m PushMessage) Validate() error {
	if m.Version != PushPayloadVersion {
		return fmt.Errorf("push: unsupported version %d", m.Version)
	}
	if m.ExpiresAt <= 0 || m.SentAtMS <= 0 {
		return errors.New("push: missing expires_at or sent_at_ms")
	}
	if m.Caller != "" && m.Kind != PushCallIncoming {
		return fmt.Errorf("push: %s carries no caller", m.Kind)
	}
	if m.Screened && m.Kind != PushCallIncoming && m.Kind != PushCallEnded {
		return fmt.Errorf("push: %s is never screened", m.Kind)
	}
	if m.Ring != 0 && m.Kind != PushCallIncoming && m.Kind != PushCallEnded {
		return fmt.Errorf("push: %s carries no ring", m.Kind)
	}
	// Absent (a server before rings), else the first ring, or a later
	// ring for the screened one (ring.go).
	if m.Ring < 0 || m.Ring != 0 && (m.Screened != (m.Ring > FirstRing)) {
		return fmt.Errorf("push: invalid ring %d", m.Ring)
	}
	if m.SuspectedSpam && m.Kind != PushAssistantAnswering {
		return fmt.Errorf("push: %s carries no suspected_spam", m.Kind)
	}
	if (m.Issue != "" || m.Status != "") && m.Kind != PushLineStatus {
		return fmt.Errorf("push: %s carries no issue or status", m.Kind)
	}
	if m.Change != "" && m.Kind != PushGatewayChanged {
		return fmt.Errorf("push: %s carries no change", m.Kind)
	}
	if m.ServerChange != "" && m.Kind != PushServerChanged {
		return fmt.Errorf("push: %s carries no server_change", m.Kind)
	}
	if m.ChatID != "" && m.Kind != PushWhatsAppReceived {
		return fmt.Errorf("push: %s carries no chat_id", m.Kind)
	}
	switch m.Kind {
	case PushCallIncoming:
		if !m.CallID.Valid() || m.MessageID != "" {
			return errors.New("push: invalid call_id")
		}
		if m.Reason != "" {
			return errors.New("push: call.incoming carries no reason")
		}
		if m.Caller != "" && !validCallerFormat(m.Caller) {
			return errors.New("push: caller is not 44 bytes of base64url")
		}
	case PushCallEnded:
		if !m.CallID.Valid() || m.MessageID != "" {
			return errors.New("push: invalid call_id")
		}
		if !containsValue(AllPushEndReasons, m.Reason) {
			return fmt.Errorf("push: invalid reason %q", m.Reason)
		}
	case PushSMSReceived:
		if !m.MessageID.Valid() || m.CallID != "" {
			return errors.New("push: invalid message_id")
		}
		if m.Reason != "" {
			return errors.New("push: sms.received carries no reason")
		}
	case PushLineStatus:
		if m.CallID != "" || m.MessageID != "" || m.Reason != "" {
			return errors.New("push: line.status carries no call_id, message_id or reason")
		}
		if !containsValue(AllLineIssues, m.Issue) {
			return fmt.Errorf("push: invalid issue %q", m.Issue)
		}
		if !containsValue(AllLineStatuses, m.Status) {
			return fmt.Errorf("push: invalid status %q", m.Status)
		}
	case PushGatewayChanged:
		if m.CallID != "" || m.MessageID != "" || m.Reason != "" {
			return errors.New("push: gateway.changed carries no call_id, message_id or reason")
		}
		if !containsValue(AllGatewayChanges, m.Change) {
			return fmt.Errorf("push: invalid change %q", m.Change)
		}
	case PushServerChanged:
		if m.CallID != "" || m.MessageID != "" || m.Reason != "" {
			return errors.New("push: server.changed carries no call_id, message_id or reason")
		}
		if !containsValue(AllServerChanges, m.ServerChange) {
			return fmt.Errorf("push: invalid server_change %q", m.ServerChange)
		}
	case PushAssistantMessage, PushAssistantAnswering:
		if !m.CallID.Valid() || m.MessageID != "" {
			return errors.New("push: invalid call_id")
		}
		if m.Reason != "" {
			return fmt.Errorf("push: %s carries no reason", m.Kind)
		}
	case PushWhatsAppReceived:
		if !m.ChatID.Valid() {
			return errors.New("push: invalid chat_id")
		}
		if m.CallID != "" || m.MessageID != "" || m.Reason != "" {
			return errors.New("push: whatsapp.received carries no call_id, message_id or reason")
		}
	default:
		return fmt.Errorf("push: unknown kind %q", m.Kind)
	}
	return nil
}

// APNsPayload is the JSON body of the APNs VoIP push: the PushMessage
// fields at top level, no "aps" dictionary (PushKit does not need one). Only
// call.incoming may be encoded; see PushCallEnded.
func (m PushMessage) APNsPayload() ([]byte, error) {
	if err := m.Validate(); err != nil {
		return nil, err
	}
	if !PushAPNsVoIP.Supports(m.Kind) {
		return nil, fmt.Errorf("push: %s is never sent as an APNs VoIP push", m.Kind)
	}
	b, err := json.Marshal(m)
	if err != nil {
		return nil, err
	}
	if len(b) > MaxPushPayloadBytes {
		return nil, fmt.Errorf("push: payload %d bytes over cap", len(b))
	}
	return b, nil
}

// ParseAPNsPayload decodes an APNs VoIP push body; unknown fields are
// ignored so that later additions stay compatible. Whatever it returns, the
// iOS app reports a call to CallKit for the push.
func ParseAPNsPayload(b []byte) (PushMessage, error) {
	var m PushMessage
	if err := json.Unmarshal(b, &m); err != nil {
		return PushMessage{}, fmt.Errorf("push: %w", err)
	}
	if err := m.Validate(); err != nil {
		return m, err
	}
	if !PushAPNsVoIP.Supports(m.Kind) {
		return m, fmt.Errorf("push: %s is never sent as an APNs VoIP push", m.Kind)
	}
	return m, nil
}

// APNsAlertBody is the JSON body of an APNs alert push to an iPhone's
// alert token (sms.received, line.status, gateway.changed, server.changed,
// assistant.message, assistant.answered and whatsapp.received): an "aps"
// dictionary with a fixed, generic text plus the PushMessage fields at top
// level, so the app can act on the push when it is tapped or arrives in the
// foreground. The text never holds a number, a name, an SMS or a WhatsApp
// text.
type APNsAlertBody struct {
	APS APNsAPS `json:"aps"`
	PushMessage
}

// APNsAPS is the "aps" dictionary of an alert push. Sound is "default" for
// sms.received, line.status down, gateway.changed, server.changed,
// assistant.message and assistant.answered; a line.status restored alert
// is quiet (no "sound").
type APNsAPS struct {
	Alert    APNsAlert `json:"alert"`
	Sound    string    `json:"sound,omitempty"`
	ThreadID string    `json:"thread-id"`
}

// APNsAlert is the visible text of an alert push.
type APNsAlert struct {
	Title string `json:"title"`
	Body  string `json:"body"`
}

// APNsAlertThreadSMS, APNsAlertThreadLine, APNsAlertThreadGateway,
// APNsAlertThreadServer and APNsAlertThreadAssistant group the iPhone's
// notifications ("thread-id").
const (
	APNsAlertThreadSMS       = "sms"
	APNsAlertThreadLine      = "line"
	APNsAlertThreadGateway   = "gateway"
	APNsAlertThreadServer    = "server"
	APNsAlertThreadAssistant = "assistant"
)

// APNsAlertSound is the "sound" of an alert push that plays one.
const APNsAlertSound = "default"

// AlertBody builds the alert push body for m; only sms.received,
// line.status, gateway.changed, server.changed, assistant.message,
// assistant.answered and whatsapp.received have one.
func (m PushMessage) AlertBody() (APNsAlertBody, error) {
	if err := m.Validate(); err != nil {
		return APNsAlertBody{}, err
	}
	p := APNsAlertBody{PushMessage: m, APS: APNsAPS{Sound: APNsAlertSound}}
	switch m.Kind {
	case PushSMSReceived:
		p.APS.Alert = APNsAlert{Title: SMSAlertTitle, Body: SMSAlertBody}
		p.APS.ThreadID = APNsAlertThreadSMS
	case PushLineStatus:
		p.APS.Alert.Title, p.APS.Alert.Body = LineAlertText(m.Issue, m.Status)
		p.APS.ThreadID = APNsAlertThreadLine
		if m.Status == LineRestored {
			p.APS.Sound = "" // good news is quiet
		}
	case PushGatewayChanged:
		p.APS.Alert.Title, p.APS.Alert.Body = GatewayAlertText(m.Change)
		p.APS.ThreadID = APNsAlertThreadGateway
	case PushServerChanged:
		p.APS.Alert.Title, p.APS.Alert.Body = ServerAlertText(m.ServerChange)
		p.APS.ThreadID = APNsAlertThreadServer
	case PushAssistantMessage:
		p.APS.Alert = APNsAlert{Title: AssistantAlertTitle, Body: AssistantAlertBody}
		p.APS.ThreadID = APNsAlertThreadAssistant
	case PushAssistantAnswering:
		p.APS.Alert = APNsAlert{Title: AssistantAnsweringAlertTitle, Body: AssistantAnsweringAlertBody}
		if m.SuspectedSpam {
			p.APS.Alert = APNsAlert{Title: SpamAnsweringAlertTitle, Body: SpamAnsweringAlertBody}
		}
		p.APS.ThreadID = APNsAlertThreadAssistant
	case PushWhatsAppReceived:
		p.APS.Alert = APNsAlert{Title: WhatsAppAlertTitle, Body: WhatsAppAlertBody}
		p.APS.ThreadID = APNsAlertThreadWhatsApp
	default:
		return APNsAlertBody{}, fmt.Errorf("push: %s is never sent as an APNs alert push", m.Kind)
	}
	return p, nil
}

// APNsAlertPayload is the encoded body of the alert push for m.
func (m PushMessage) APNsAlertPayload() ([]byte, error) {
	p, err := m.AlertBody()
	if err != nil {
		return nil, err
	}
	b, err := json.Marshal(p)
	if err != nil {
		return nil, err
	}
	if len(b) > MaxPushPayloadBytes {
		return nil, fmt.Errorf("push: payload %d bytes over cap", len(b))
	}
	return b, nil
}

// ParseAPNsAlertPayload decodes an APNs alert push body; unknown fields are
// ignored.
func ParseAPNsAlertPayload(b []byte) (APNsAlertBody, error) {
	var p APNsAlertBody
	if err := json.Unmarshal(b, &p); err != nil {
		return APNsAlertBody{}, fmt.Errorf("push: %w", err)
	}
	if err := p.Validate(); err != nil {
		return p, err
	}
	if !APNsAlertKind(p.Kind) {
		return p, fmt.Errorf("push: %s is never sent as an APNs alert push", p.Kind)
	}
	return p, nil
}

// FCMData is the "data" map of the FCM HTTP v1 message. FCM data values are
// strings, so numbers are decimal strings. The message has no "notification"
// block: the app builds its own notification (CallStyle for calls).
func (m PushMessage) FCMData() (map[string]string, error) {
	if err := m.Validate(); err != nil {
		return nil, err
	}
	d := map[string]string{
		"v":          strconv.Itoa(m.Version),
		"kind":       string(m.Kind),
		"expires_at": strconv.FormatInt(m.ExpiresAt, 10),
		"sent_at_ms": strconv.FormatInt(m.SentAtMS, 10),
	}
	if m.CallID != "" {
		d["call_id"] = string(m.CallID)
	}
	if m.MessageID != "" {
		d["message_id"] = string(m.MessageID)
	}
	if m.Reason != "" {
		d["reason"] = string(m.Reason)
	}
	if m.Caller != "" {
		d["caller"] = m.Caller
	}
	if m.Screened {
		d["screened"] = fcmTrue
	}
	if m.Ring != 0 {
		d["ring"] = strconv.Itoa(m.Ring)
	}
	if m.SuspectedSpam {
		d["suspected_spam"] = fcmTrue
	}
	if m.Issue != "" {
		d["issue"] = string(m.Issue)
	}
	if m.Status != "" {
		d["status"] = string(m.Status)
	}
	if m.Change != "" {
		d["change"] = string(m.Change)
	}
	if m.ServerChange != "" {
		d["server_change"] = string(m.ServerChange)
	}
	if m.ChatID != "" {
		d["chat_id"] = string(m.ChatID)
	}
	size := 0
	for k, v := range d {
		size += len(k) + len(v)
	}
	if size > MaxPushPayloadBytes {
		return nil, fmt.Errorf("push: payload %d bytes over cap", size)
	}
	return d, nil
}

// fcmTrue is a true flag in FCM data; a false one is absent.
const fcmTrue = "1"

// ParseFCMData decodes an FCM data map; unknown keys are ignored.
func ParseFCMData(d map[string]string) (PushMessage, error) {
	screened, ok := d["screened"]
	if ok && screened != fcmTrue {
		return PushMessage{}, errors.New("push: invalid screened")
	}
	spam, isSpam := d["suspected_spam"]
	if isSpam && spam != fcmTrue {
		return PushMessage{}, errors.New("push: invalid suspected_spam")
	}
	ring := 0
	if r, ok := d["ring"]; ok {
		n, err := strconv.Atoi(r)
		if err != nil || n < FirstRing || strconv.Itoa(n) != r {
			return PushMessage{}, errors.New("push: invalid ring")
		}
		ring = n
	}
	v, err := strconv.Atoi(d["v"])
	if err != nil {
		return PushMessage{}, errors.New("push: invalid v")
	}
	exp, err := strconv.ParseInt(d["expires_at"], 10, 64)
	if err != nil {
		return PushMessage{}, errors.New("push: invalid expires_at")
	}
	sent, err := strconv.ParseInt(d["sent_at_ms"], 10, 64)
	if err != nil {
		return PushMessage{}, errors.New("push: invalid sent_at_ms")
	}
	m := PushMessage{
		Version:       v,
		Kind:          PushKind(d["kind"]),
		CallID:        CallID(d["call_id"]),
		MessageID:     MessageID(d["message_id"]),
		Reason:        PushEndReason(d["reason"]),
		Caller:        d["caller"],
		Screened:      ok,
		Ring:          ring,
		SuspectedSpam: isSpam,
		Issue:         LineIssue(d["issue"]),
		Status:        LineStatus(d["status"]),
		Change:        GatewayChange(d["change"]),
		ServerChange:  ServerChange(d["server_change"]),
		ChatID:        WhatsAppChatID(d["chat_id"]),
		ExpiresAt:     exp,
		SentAtMS:      sent,
	}
	return m, m.Validate()
}

// TTL is how long the push service may hold the message for an offline
// device: until ExpiresAt, never negative. A push that would arrive after the
// ring deadline is useless, so expired messages are not sent at all.
func (m PushMessage) TTL(now time.Time) time.Duration {
	d := time.Unix(m.ExpiresAt, 0).Sub(now)
	if d < 0 {
		return 0
	}
	return d.Truncate(time.Second)
}

// deliveryNamespace is the UUID namespace for DeliveryID (random, fixed).
var deliveryNamespace = [16]byte{0x6c, 0x69, 0x6e, 0x6b, 0x2d, 0x70, 0x75, 0x73, 0x68, 0x2d, 0x76, 0x31, 0x00, 0x00, 0x00, 0x01}

// EntityID is what a push is about: the call id ("<call_id>:screened" for
// the ring of a screened call, a second ring of the same call, and for the
// call.ended that stops it), the message
// id, for line.status "<issue>:<status>:<sent_at_ms>" (one transition), for
// gateway.changed "<change>:<sent_at_ms>" and for server.changed
// "<server_change>:<sent_at_ms>" (one change), and for whatsapp.received
// "<chat_id>:<sent_at_ms>" (one notice about the chat).
func (m PushMessage) EntityID() string {
	switch {
	case m.CallID != "" && m.Screened:
		return string(m.CallID) + ":screened"
	case m.CallID != "":
		return string(m.CallID)
	case m.MessageID != "":
		return string(m.MessageID)
	case m.Kind == PushLineStatus:
		return string(m.Issue) + ":" + string(m.Status) + ":" + strconv.FormatInt(m.SentAtMS, 10)
	case m.Kind == PushGatewayChanged:
		return string(m.Change) + ":" + strconv.FormatInt(m.SentAtMS, 10)
	case m.Kind == PushServerChanged:
		return string(m.ServerChange) + ":" + strconv.FormatInt(m.SentAtMS, 10)
	case m.Kind == PushWhatsAppReceived:
		return string(m.ChatID) + ":" + strconv.FormatInt(m.SentAtMS, 10)
	}
	return ""
}

// DeliveryID is a deterministic version 5 UUID for one (EntityID, device,
// kind). Every attempt to deliver the same push uses the same id (APNs
// "apns-id", logged for FCM), so retries and duplicate triggers are
// recognisable; the app deduplicates on (id, kind) itself.
func (m PushMessage) DeliveryID(device DeviceID) string {
	h := sha1.New()
	h.Write(deliveryNamespace[:])
	h.Write([]byte(m.EntityID() + "|" + string(device) + "|" + string(m.Kind)))
	var b [16]byte
	copy(b[:], h.Sum(nil))
	b[6] = (b[6] & 0x0f) | 0x50
	b[8] = (b[8] & 0x3f) | 0x80
	return formatUUID(b)
}

// APNsHeaders are the HTTP/2 request headers for an APNs VoIP push (always a
// call.incoming). topic is the app bundle id; PushKit requires the ".voip"
// suffix. apns-expiration is the ring deadline, so APNs drops a push that
// could only arrive after the call stopped ringing.
func (m PushMessage) APNsHeaders(device DeviceID, bundleID string) map[string]string {
	return map[string]string{
		"apns-push-type":   "voip",
		"apns-topic":       bundleID + ".voip",
		"apns-priority":    "10",
		"apns-expiration":  strconv.FormatInt(m.ExpiresAt, 10),
		"apns-id":          m.DeliveryID(device),
		"apns-collapse-id": m.EntityID() + ":" + string(m.Kind),
	}
}

// APNsAlertHeaders are the HTTP/2 request headers for an APNs alert push
// (sms.received, line.status, gateway.changed, server.changed,
// assistant.message, assistant.answered, whatsapp.received) to an alert
// token: the plain bundle id as topic. The collapse id is per message for
// SMS, per issue for line.status, so "restored" replaces "down" in
// Notification Centre, per change for gateway.changed and server.changed,
// so no notice hides another, per call and kind for assistant.message and
// assistant.answered, and per chat for whatsapp.received, so a chat shows
// one notification however many messages arrive.
func (m PushMessage) APNsAlertHeaders(device DeviceID, bundleID string) map[string]string {
	collapse := m.EntityID() + ":" + string(m.Kind)
	switch m.Kind {
	case PushLineStatus:
		collapse = string(m.Kind) + ":" + string(m.Issue)
	case PushWhatsAppReceived:
		collapse = string(m.Kind) + ":" + string(m.ChatID)
	}
	return map[string]string{
		"apns-push-type":   "alert",
		"apns-topic":       bundleID,
		"apns-priority":    "10",
		"apns-expiration":  strconv.FormatInt(m.ExpiresAt, 10),
		"apns-id":          m.DeliveryID(device),
		"apns-collapse-id": collapse,
	}
}

// FCMAndroidPriority is the android.priority of every FCM call message.
const FCMAndroidPriority = "HIGH"

// ---------------------------------------------------------------------------
// Sender interface

// PushTarget is one device's push address.
type PushTarget struct {
	DeviceID    DeviceID
	Provider    PushProvider
	Token       string
	Environment APNsEnvironment // APNs only
	// Alert selects the iPhone's alert channel: Token is then the device's
	// APNs alert token (PushRegistration.AlertToken) and the message goes
	// out as an APNs alert push, not as a VoIP push.
	Alert bool
}

// Supports reports whether this target carries push kind k: an alert
// target only APNsAlertKind kinds, any other the kinds of its provider.
func (t PushTarget) Supports(k PushKind) bool {
	if t.Alert {
		return t.Provider == PushAPNsVoIP && APNsAlertKind(k)
	}
	return t.Provider.Supports(k)
}

// PushSender delivers one message to one device. The APNs VoIP sender and
// the FCM sender implement it, and tests use a fake. Send must be safe for
// concurrent use and must return within ctx's deadline.
//
// A nil error means the push service accepted the message. Any other error
// should be a *PushError; anything else is treated as transient.
type PushSender interface {
	Provider() PushProvider
	Send(ctx context.Context, target PushTarget, msg PushMessage) error
}

// PushFailure classifies a failed send.
type PushFailure string

const (
	// PushTransient: network trouble, 429, 5xx. Retried with PushRetryBackoff
	// until the message expires.
	PushTransient PushFailure = "transient"
	// PushTokenInvalid: APNs 410/BadDeviceToken/Unregistered, FCM
	// UNREGISTERED/INVALID_ARGUMENT on the token. The token is cleared and the
	// device is not pushed again until it registers a new one.
	PushTokenInvalid PushFailure = "token_invalid"
	// PushRejected: the push service refused the request for a reason that a
	// retry cannot fix (bad topic, auth key, payload). Logged loudly; not
	// retried; the token is kept.
	PushRejected PushFailure = "rejected"
)

// PushError is the error a PushSender returns.
type PushError struct {
	Failure PushFailure
	// Status is the provider's reason string ("BadDeviceToken",
	// "UNREGISTERED"); it never holds the token.
	Status     string
	RetryAfter time.Duration // transient only; 0 means use the backoff
	Err        error
}

func (e *PushError) Error() string {
	if e.Err != nil {
		return fmt.Sprintf("push %s (%s): %v", e.Failure, e.Status, e.Err)
	}
	return fmt.Sprintf("push %s (%s)", e.Failure, e.Status)
}

func (e *PushError) Unwrap() error { return e.Err }

// ClassifyPushError returns the failure class of an error from Send.
func ClassifyPushError(err error) PushFailure {
	var pe *PushError
	if errors.As(err, &pe) {
		return pe.Failure
	}
	return PushTransient
}

func containsValue[T comparable](list []T, v T) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}
