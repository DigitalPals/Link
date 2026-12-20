package contract

import (
	"strings"
	"time"
)

// APIVersion is the path prefix of the device API.
const APIVersion = "v1"

// Device API paths (served over HTTPS on DefaultAPIPort, LAN/Tailscale only).
// "{call_id}" is a CallID, "{device_id}" a DeviceID. The router matches
// /v1/devices/self and the paths under it before /v1/devices/{device_id}:
// "self" is never a device ID.
const (
	PathHealth              = "/v1/health"                              // GET, no auth
	PathPairing             = "/v1/pairing"                             // GET status, POST pair, PUT set or change PIN, home LAN only
	PathEnroll              = "/v1/enroll"                              // POST, no auth (one-time code in the body)
	PathDeviceSelf          = "/v1/devices/self"                        // GET, DELETE (self-revoke)
	PathDevicePush          = "/v1/devices/self/push"                   // PUT
	PathDeviceRotate        = "/v1/devices/self/rotate"                 // POST
	PathCalls               = "/v1/calls"                               // POST (place outbound)
	PathCallsActive         = "/v1/calls/active"                        // GET
	PathCall                = "/v1/calls/{call_id}"                     // GET
	PathCallAnswer          = "/v1/calls/{call_id}/answer"              // POST
	PathCallDecline         = "/v1/calls/{call_id}/decline"             // POST
	PathCallHangup          = "/v1/calls/{call_id}/hangup"              // POST
	PathCallTranscript      = "/v1/calls/{call_id}/transcript"          // GET, PATCH (the call's transcript and summary)
	PathCallAssistant       = "/v1/calls/{call_id}/assistant"           // POST (send a ringing call to the assistant)
	PathCallPickup          = "/v1/calls/{call_id}/pickup"              // POST (take the call over from the assistant)
	PathCallRingReport      = "/v1/calls/{call_id}/ring-report"         // POST, offered phone only
	PathCallQuality         = "/v1/calls/{call_id}/quality"             // POST, owning phone only
	PathCallTranscribe      = "/v1/calls/{call_id}/transcribe"          // PUT (record this call for a transcript, or not)
	PathCallLiveTranscript  = "/v1/calls/{call_id}/live-transcript"     // GET (what is said while the assistant has the call)
	PathEvents              = "/v1/events"                              // GET, text/event-stream
	PathHistory             = "/v1/history"                             // GET, ?limit=&before=
	PathHistoryDelete       = "/v1/history/delete"                      // POST (delete entries)
	PathHistorySearch       = "/v1/history/search"                      // POST (search transcripts, summaries and messages)
	PathFavourites          = "/v1/favourites"                          // GET, PUT (the whole ordered list)
	PathSMSCheck            = "/v1/sms/check"                           // POST (lookup only)
	PathSMSMessages         = "/v1/sms/messages"                        // GET (?limit=&before=), POST (send)
	PathSMSMessage          = "/v1/sms/messages/{message_id}"           // GET
	PathSMSMessageReconcile = "/v1/sms/messages/{message_id}/reconcile" // POST
	PathSMSMessageRetry     = "/v1/sms/messages/{message_id}/retry"     // POST
	PathSMSSync             = "/v1/sms/sync"                            // POST
	PathAppAndroid          = "/v1/app/android"                         // GET (the published Android release)
	PathAppAndroidAPK       = "/v1/app/android/apk"                     // GET (its APK; Range and ETag)
	PathSMSDelete           = "/v1/sms/delete"                          // POST (delete messages or a conversation)
	PathGateway             = "/v1/gateway"                             // GET (status), PATCH (switches), DELETE (remove)
	PathGatewayInvitation   = "/v1/gateway/invitation"                  // POST (one-time pairing invitation, home LAN only)
	PathGatewayConfirmation = "/v1/gateway/confirmation"                // POST (confirm the claimed Gateway, home LAN only)
	PathAIStatus            = "/v1/ai/status"
	PathStatus              = "/v1/status"                     // GET (Link's health for the Status screen)
	PathVocabulary          = "/v1/vocabulary"                 // GET, PUT
	PathSettings            = "/v1/settings"                   // GET, PATCH (the shared settings: quiet hours, battery care)
	PathDevices             = "/v1/devices"                    // GET (the enrolled phones)
	PathDevice              = "/v1/devices/{device_id}"        // PATCH (rename, disable, enable)
	PathDeviceRevoke        = "/v1/devices/{device_id}/revoke" // POST (remove)
	PathEnrollmentCodes     = "/v1/enrollment-codes"           // POST (a code to add a phone, home LAN only)
)

// Device API paths of the server's own pages and the assistant's voices.
// "{voice_id}" is a ReceptionistVoice ID.
const (
	PathActivity              = "/v1/activity"                            // GET, ?limit=&before= (what happened, newest first)
	PathReleases              = "/v1/releases"                            // GET (the published app releases)
	PathBackups               = "/v1/backups"                             // GET (the container's recorded backups)
	PathServerRestart         = "/v1/server/restart"                      // POST (restart the call service or Asterisk)
	PathAssistantVoices       = "/v1/assistant/voices"                    // GET (the voices the assistant can speak with)
	PathAssistantVoicePreview = "/v1/assistant/voices/{voice_id}/preview" // GET, audio/wav (a fixed greeting in the voice)
)

// Remote control of the Link Gateway (section 4.10).
const (
	PathGatewayCommands = "/v1/gateway/commands" // POST (ask the Gateway to do one thing, or run a test through it)
	PathGatewayLogs     = "/v1/gateway/logs"     // GET (the Gateway's last diagnostic upload)
	PathGatewayTiming   = "/v1/gateway/timing"   // GET (recent calls through the Gateway: ring, audio, jitter)
)

// Admin API paths (HTTP over the root-only Unix socket DefaultAdminSocket).
const (
	PathAdminHealth          = "/admin/v1/health"                     // GET
	PathAdminPairing         = "/admin/v1/pairing"                    // DELETE
	PathAdminEnrollmentCodes = "/admin/v1/enrollment-codes"           // POST
	PathAdminDevices         = "/admin/v1/devices"                    // GET
	PathAdminDevice          = "/admin/v1/devices/{device_id}"        // PATCH
	PathAdminDeviceRevoke    = "/admin/v1/devices/{device_id}/revoke" // POST
	PathAdminCalls           = "/admin/v1/calls"                      // GET (recent calls, numbers redacted)
	PathAdminSMS             = "/admin/v1/sms"                        // GET (SMS status & metadata, bodies excluded)
	PathAdminSMSSync         = "/admin/v1/sms/sync"                   // POST (sync the Gateway SMS journal)
)

// DevicePaths lists every device API path.
var DevicePaths = []string{
	PathHealth, PathEnroll, PathPairing, PathDeviceSelf, PathDevicePush, PathDeviceRotate, PathCalls, PathCallsActive,
	PathCall, PathCallAnswer, PathCallDecline, PathCallHangup, PathCallTranscript, PathCallAssistant, PathCallPickup,
	PathCallQuality, PathCallRingReport, PathCallTranscribe, PathCallLiveTranscript, PathEvents, PathHistory, PathHistoryDelete, PathHistorySearch, PathFavourites,
	PathSMSCheck, PathSMSMessages, PathSMSMessage, PathSMSMessageReconcile, PathSMSMessageRetry, PathSMSSync, PathSMSDelete,
	PathGatewayCommands, PathGatewayLogs, PathGatewayTiming,
	PathAppAndroid, PathAppAndroidAPK, PathGateway, PathGatewayInvitation, PathGatewayConfirmation, PathStatus, PathAIStatus,
	PathVocabulary, PathSettings, PathDevices, PathDevice, PathDeviceRevoke, PathEnrollmentCodes,
	PathActivity, PathReleases, PathBackups, PathServerRestart, PathAssistantVoices, PathAssistantVoicePreview,
	// WhatsApp (whatsapp.go).
	PathWhatsAppStatus, PathWhatsAppSettings, PathWhatsAppLink, PathWhatsAppUnlink, PathWhatsAppChats, PathWhatsAppChat,
	PathWhatsAppChatMessages, PathWhatsAppChatRead, PathWhatsAppChatTyping, PathWhatsAppMessages, PathWhatsAppMessage,
	PathWhatsAppPhotos, PathWhatsAppPhoto, PathWhatsAppSuggestions,
	PathWhatsAppSend, PathWhatsAppSearch, PathWhatsAppLookup, PathWhatsAppChanges,
}

// AdminPaths lists every admin API path.
var AdminPaths = []string{
	PathAdminHealth, PathAdminPairing, PathAdminEnrollmentCodes, PathAdminDevices, PathAdminDevice, PathAdminDeviceRevoke,
	PathAdminCalls, PathAdminSMS, PathAdminSMSSync,
}

// CallPath fills a path template's {call_id}.
func CallPath(template string, id CallID) string {
	return strings.Replace(template, "{call_id}", string(id), 1)
}

// VoicePath fills a path template's {voice_id}.
func VoicePath(template, id string) string {
	return strings.Replace(template, "{voice_id}", id, 1)
}

// DevicePath fills a path template's {device_id}.
func DevicePath(template string, id DeviceID) string {
	return strings.Replace(template, "{device_id}", string(id), 1)
}

// MessagePath fills a path template's {message_id}.
func MessagePath(template string, id MessageID) string {
	return strings.Replace(template, "{message_id}", string(id), 1)
}

// Headers.
const (
	// HeaderAuthorization carries "Bearer <device API token>".
	HeaderAuthorization = "Authorization"
	// HeaderIdempotencyKey is required on POST /v1/calls, POST /v1/sms/messages and
	// POST /v1/whatsapp/messages or /photos: a client-generated lowercase UUID, reused unchanged on
	// every retry of the same request.
	HeaderIdempotencyKey = "Idempotency-Key"
	// HeaderRetryAfter accompanies rate_limited and service_unavailable.
	HeaderRetryAfter = "Retry-After"
	// HeaderLastEventID is reserved for SSE clients; the server does not replay
	// events and resynchronizes via the hello event instead.
	HeaderLastEventID = "Last-Event-ID"
)

// MaxRequestBodyBytes is the default cap for a request without a route-specific limit.
const MaxRequestBodyBytes = 8 << 10

// Timestamps are RFC 3339 in UTC with second precision ("2026-12-10T21:04:05Z").
// Unix seconds are used only inside push payloads, where size matters.

// ---------------------------------------------------------------------------
// Health

// HealthResponse is GET /v1/health. It deliberately says nothing about
// devices, calls or Asterisk; the admin health has the detail.
type HealthResponse struct {
	Status     string `json:"status"` // "ok" or "degraded"
	APIVersion string `json:"api_version"`
}

// ---------------------------------------------------------------------------
// Enrollment and devices

// Platform of an enrolled device.
type Platform string

const (
	PlatformIOS     Platform = "ios"
	PlatformAndroid Platform = "android"
)

// AllPlatforms lists every Platform.
var AllPlatforms = []Platform{PlatformIOS, PlatformAndroid}

// PushProvider is the push service a device receives call pushes from.
type PushProvider string

const (
	PushAPNsVoIP PushProvider = "apns_voip" // iOS PushKit VoIP pushes
	PushFCM      PushProvider = "fcm"       // Android high-priority FCM data messages
)

// AllPushProviders lists every PushProvider.
var AllPushProviders = []PushProvider{PushAPNsVoIP, PushFCM}

// ProviderFor is the only push provider a platform may register.
func ProviderFor(p Platform) PushProvider {
	if p == PlatformIOS {
		return PushAPNsVoIP
	}
	return PushFCM
}

// APNsEnvironment selects the APNs host. TestFlight and App Store builds use
// production; Xcode debug builds use sandbox.
type APNsEnvironment string

const (
	APNsProduction APNsEnvironment = "production"
	APNsSandbox    APNsEnvironment = "sandbox"
)

// AllAPNsEnvironments lists every APNsEnvironment.
var AllAPNsEnvironments = []APNsEnvironment{APNsProduction, APNsSandbox}

// Field limits.
const (
	MaxDeviceNameLength = 64
	MaxAppVersionLength = 32
	MaxPushTokenLength  = 4096
)

// EnrollRequest is POST /v1/enroll. The code is consumed by the first request
// that presents it, whatever the outcome after that; a retry with the same
// code gets enrollment_code_invalid and the person makes a new code.
type EnrollRequest struct {
	Code       string   `json:"code"`        // as typed or scanned; normalised by the server
	Platform   Platform `json:"platform"`    // ios | android
	DeviceName string   `json:"device_name"` // 1-64 chars, e.g. "iPhone Duo"
	AppVersion string   `json:"app_version"` // 1-32 chars, e.g. "0.3.0 (41)"
	// Push may be sent now or later with PUT /v1/devices/self/push.
	Push *PushRegistration `json:"push,omitempty"`
}

// EnrollResponse is the 201 answer to POST /v1/enroll. It is the only time the
// API token, SIP password and push key leave the server (until a rotate); the
// app stores them in the Keychain / Android Keystore.
type EnrollResponse struct {
	Device      DeviceView        `json:"device"`
	Credentials DeviceCredentials `json:"credentials"`
	SIP         SIPAccount        `json:"sip"`
}

// DeviceCredentials are the device-scoped secrets. Each may be rotated
// independently with POST /v1/devices/self/rotate; a response carries only
// the secrets it issued.
type DeviceCredentials struct {
	APIToken    string `json:"api_token,omitempty"`    // "lnkd_" + 43 base64url chars
	SIPPassword string `json:"sip_password,omitempty"` // 32 base64url chars
	// PushKey is the AES-256 key the server encrypts the caller's number
	// with in this device's call.incoming pushes (EncryptCaller): 43
	// base64url chars (32 bytes).
	PushKey string `json:"push_key,omitempty"`
}

// SIPAccount is how the device registers with Asterisk. The host is the same
// host the app reached the API on (LAN address or Tailscale name); only the
// port and transports are given here.
type SIPAccount struct {
	Username   string   `json:"username"`   // = SIPUsername(device_id); also the auth username
	Realm      string   `json:"realm"`      // digest realm, SIPRealm
	Port       int      `json:"port"`       // 5060
	Transports []string `json:"transports"` // preference order, "tcp" then "udp"
}

// DeviceView is a device as the API shows it. It never contains secrets.
// PushKeySet says whether the server holds a push key for the device (it
// never shows the key): an app that holds a push key but sees false (state
// restored from an older backup, or a rollback) rotates a new one.
type DeviceView struct {
	DeviceID    DeviceID   `json:"device_id"`
	Name        string     `json:"name"`
	Platform    Platform   `json:"platform"`
	Enabled     bool       `json:"enabled"`
	AppVersion  string     `json:"app_version"`
	CreatedAt   time.Time  `json:"created_at"`
	LastSeenAt  *time.Time `json:"last_seen_at,omitempty"`
	Push        PushStatus `json:"push"`
	PushKeySet  bool       `json:"push_key_set"`
	SIPUsername string     `json:"sip_username"`
	// ServerAddresses is only in GET /v1/devices/self and the enrollment
	// answer: every address of the device API the phone may use, main
	// (home network) address first, then others such as the server's
	// Tailscale address (ServerAddressList). The phone uses one only after
	// it shows the enrolled key, and places calls (SIP) to the same host.
	ServerAddresses []string `json:"server_addresses,omitempty"`
}

// PushStatus says whether the device can be woken. A token rejected by APNs
// or FCM as unregistered is cleared, Registered becomes false and the device
// is not pushed until the app registers a new token. AlertRegistered says
// whether an iPhone has an APNs alert token for SMS and line alerts; an
// alert token rejected as unregistered clears only that token.
type PushStatus struct {
	Registered      bool            `json:"registered"`
	AlertRegistered bool            `json:"alert_registered"`
	Provider        PushProvider    `json:"provider,omitempty"`
	Environment     APNsEnvironment `json:"environment,omitempty"` // APNs only
	UpdatedAt       *time.Time      `json:"updated_at,omitempty"`
}

// PushRegistration is PUT /v1/devices/self/push and EnrollRequest.Push. The
// app sends it on every launch and whenever the OS gives a new token; it
// replaces the whole registration, and an unchanged registration is a no-op.
type PushRegistration struct {
	Provider    PushProvider    `json:"provider"`
	Token       string          `json:"token"`                 // APNs: hex VoIP device token; FCM: registration token
	Environment APNsEnvironment `json:"environment,omitempty"` // required for apns_voip, absent for fcm
	// AlertToken is the iPhone's hex APNs device token for regular (alert)
	// pushes, from registerForRemoteNotifications: sms.received and
	// line.status go to it. apns_voip only; optional.
	AlertToken string `json:"alert_token,omitempty"`
	// AppVersion, when present, replaces the device's app_version (same
	// rules as at enrollment). Ignored inside EnrollRequest.Push, where the
	// request's own app_version counts.
	AppVersion string `json:"app_version,omitempty"`
	// WhatsAppAlerts: this app shows WhatsApp, so send it whatsapp.received
	// pushes (FCM, or the iPhone's alert token). Absent (an older app, or
	// WhatsApp notifications turned off on this phone): none are sent.
	// Replaced with the rest of the registration. An app sends it only to a
	// server whose GET /v1/whatsapp/status answered 200: an older server
	// refuses the unknown field (400 bad_request).
	WhatsAppAlerts bool `json:"whatsapp_alerts,omitempty"`
}

// RotateRequest is POST /v1/devices/self/rotate. At least one flag is true.
// The response carries only the rotated secrets. A rotated API token is valid
// at once and the old one stops working at once, so the app must persist the
// new token before using it; a rotated SIP password takes effect when the
// service has rewritten the Asterisk endpoint (before the response is sent).
// A rotated push key is used for the next call.incoming push; an app enrolled
// before push keys existed asks for one once with {"push_key": true}.
type RotateRequest struct {
	APIToken    bool `json:"api_token"`
	SIPPassword bool `json:"sip_password"`
	PushKey     bool `json:"push_key,omitempty"`
}

// RotateResponse is the answer to POST /v1/devices/self/rotate.
type RotateResponse struct {
	Credentials DeviceCredentials `json:"credentials"`
}

// ---------------------------------------------------------------------------
// Calls

// RemoteParty is the other end of a call. Number is canonical E.164 when the
// network presented one (or "1233", Odido voicemail, the one short code an
// outbound call may have); it appears only in authenticated API responses,
// never in logs, and in a push only encrypted for one device (Caller).
type RemoteParty struct {
	Number       string       `json:"number,omitempty"`
	Presentation Presentation `json:"presentation"`
}

// Presentation of the remote number.
type Presentation string

const (
	PresentationAllowed     Presentation = "allowed"
	PresentationRestricted  Presentation = "restricted"  // caller withheld the number
	PresentationUnavailable Presentation = "unavailable" // network gave none
)

// AllPresentations lists every Presentation.
var AllPresentations = []Presentation{PresentationAllowed, PresentationRestricted, PresentationUnavailable}

// CallView is a call as one device sees it. Version increases by one on
// every change the device can see; a device that receives the same call
// twice (event stream, polling, retries) keeps the higher version and drops
// the rest. All views of one call share a version sequence.
type CallView struct {
	AudioPending bool            `json:"audio_pending,omitempty"` // Joining or connected owner waiting for Pixel audio.
	CallID       CallID          `json:"call_id"`
	Version      int64           `json:"version"`
	Direction    Direction       `json:"direction"`
	State        CallState       `json:"state"`
	EndReason    EndReason       `json:"end_reason,omitempty"` // set exactly when state is ended
	Device       DeviceCallState `json:"device"`               // this device's relation to the call
	Remote       RemoteParty     `json:"remote"`
	// OwnerDeviceID is the device that answered (inbound) or placed
	// (outbound) the call; absent while an inbound call is ringing.
	OwnerDeviceID DeviceID   `json:"owner_device_id,omitempty"`
	CreatedAt     time.Time  `json:"created_at"`
	RingExpiresAt *time.Time `json:"ring_expires_at,omitempty"` // inbound while ringing or screening
	AnsweredAt    *time.Time `json:"answered_at,omitempty"`     // when the call became connected
	EndedAt       *time.Time `json:"ended_at,omitempty"`
	// Assistant is set once the assistant answered the call (inbound,
	// state assistant or later) and stays set; absent otherwise.
	Assistant *CallAssistant `json:"assistant,omitempty"`
	// Transcribe says whether this call is recorded for a transcript while
	// it is connected (the owner's part; the assistant's part of a call it
	// answered always has its transcript). It starts as the transcripts
	// setting when the call is created (an inbound call arrives, an
	// outbound one is placed) and the phones change it per call with PUT
	// /v1/calls/{call_id}/transcribe (transcripts.go). Always sent.
	Transcribe bool `json:"transcribe"`
	// SuspectedSpam: Google Phone on the Pixel labelled this inbound call
	// as spam, and Link Gateway told Link (spam.go). Once set it stays set,
	// also in the call's history entry. Sent only when true: absent means
	// no label (and is all an older server sends).
	SuspectedSpam bool `json:"suspected_spam,omitempty"`
	// Ring numbers the rings of an inbound call (ring.go): FirstRing when
	// it arrives, one more each time the assistant puts it through. It
	// stays at the last ring's number after that ring ends. The apps send
	// it back with answer, decline and assistant. Absent on outbound calls
	// and from servers before rings.
	Ring int `json:"ring,omitempty"`
}

// JoinInstructions tell the device which SIP call to place to become the
// call's device leg. The device sends INVITE sip:<Extension>@<api host> using
// its own SIP account, within ExpiresAt. The token is single-use and bound to
// this call and this device.
type JoinInstructions struct {
	Extension string    `json:"extension"` // JoinExtension(token)
	ExpiresAt time.Time `json:"expires_at"`
}

// AnswerResponse is the 200 answer to POST /v1/calls/{call_id}/answer, and
// to POST /v1/calls/{call_id}/pickup (assistant.go). The first answer (or
// pickup) wins atomically. Repeating it from the winning device returns
// the same join instructions while the call is answering, and the call
// without Join once it is connected. Every other device gets 409
// call_answered_elsewhere.
type AnswerResponse struct {
	Call CallView          `json:"call"`
	Join *JoinInstructions `json:"join,omitempty"`
}

// DeclineResponse is the 200 answer to POST /v1/calls/{call_id}/decline.
// Declining twice returns the same view.
type DeclineResponse struct {
	Call CallView `json:"call"`
}

// HangupResponse is the 200 answer to POST /v1/calls/{call_id}/hangup. Only
// the owning device may hang up through the API (normally the device simply
// sends SIP BYE/CANCEL); hanging up an ended call returns the ended view.
type HangupResponse struct {
	Call CallView `json:"call"`
}

// PlaceCallRequest is POST /v1/calls (outbound). The Idempotency-Key header is
// required: a retry with the same key and body returns the original 201
// response (including the same join token while it is unused); the same key
// with a different body is idempotency_key_reused. Keys are remembered for
// IdempotencyKeyTTL.
type PlaceCallRequest struct {
	To string `json:"to"` // as dialled; see NormalizeOutbound
}

// PlaceCallResponse is the 201 answer to POST /v1/calls.
type PlaceCallResponse struct {
	Call CallView         `json:"call"`
	Join JoinInstructions `json:"join"`
}

// ActiveCallsResponse is GET /v1/calls/active: every active call this device
// may see (ringing for it, owned by it, or answered elsewhere but still
// active). Apps call it at launch and after reconnecting.
type ActiveCallsResponse struct {
	Calls []CallView `json:"calls"`
}

// ---------------------------------------------------------------------------
// Call history (GET /v1/history)

// HistoryOutcome is the server's one-word verdict on an ended call, so every
// app labels a call the same way. HistoryOutcomeFor decides it.
type HistoryOutcome string

const (
	// OutcomeAnswered: an inbound call that connected.
	OutcomeAnswered HistoryOutcome = "answered"
	// OutcomeDeclined: an inbound call every rung device declined.
	OutcomeDeclined HistoryOutcome = "declined"
	// OutcomeMissed: any other inbound call that never connected.
	OutcomeMissed HistoryOutcome = "missed"
	// OutcomeCompleted: an outbound call that connected.
	OutcomeCompleted HistoryOutcome = "completed"
	// OutcomeNotConnected: an outbound call that never connected; EndReason
	// says why.
	OutcomeNotConnected HistoryOutcome = "not_connected"
	// OutcomeAssistant: an inbound call the assistant answered and no phone
	// took; HistoryEntry.Assistant says what came of it.
	OutcomeAssistant HistoryOutcome = "assistant"
)

// AllHistoryOutcomes lists every HistoryOutcome.
var AllHistoryOutcomes = []HistoryOutcome{
	OutcomeAnswered, OutcomeDeclined, OutcomeMissed, OutcomeCompleted, OutcomeNotConnected, OutcomeAssistant,
}

// HandledBy names the device that answered (inbound) or placed (outbound) a
// call. Name is the device's name when the call ended, so it survives a
// later rename or revocation.
type HandledBy struct {
	DeviceID DeviceID `json:"device_id"`
	Name     string   `json:"name"`
}

// HistoryEntry is one ended call in the shared call history. Every enabled
// device sees every ended call on the line, whichever phone took it; Device
// is the requesting device's own relation to the call and is absent when
// that device was not involved (not rung, did not place it).
type HistoryEntry struct {
	CallID    CallID          `json:"call_id"`
	Direction Direction       `json:"direction"`
	Outcome   HistoryOutcome  `json:"outcome"`    // HistoryOutcomeFor(direction, end_reason, answered_at != nil, assistant != nil)
	EndReason EndReason       `json:"end_reason"` // as in CallView
	Device    DeviceCallState `json:"device,omitempty"`
	// HandledBy is absent when no device answered an inbound call.
	HandledBy  *HandledBy  `json:"handled_by,omitempty"`
	Remote     RemoteParty `json:"remote"`
	StartedAt  time.Time   `json:"started_at"`            // = CallView.created_at
	AnsweredAt *time.Time  `json:"answered_at,omitempty"` // when the call connected; absent if it never did
	EndedAt    time.Time   `json:"ended_at"`
	// Transcript is the state of the call's transcript (pending, ready or
	// failed); absent when the call has none. Only a call that connected,
	// or that the assistant answered, has one. The text is at GET
	// /v1/calls/{call_id}/transcript.
	Transcript TranscriptState `json:"transcript,omitempty"`
	// Summary is the first sentence of the transcript's summary, at most
	// MaxHistorySummaryRunes (ShortSummary), for the call's row; absent
	// unless Transcript is ready and the summary has one.
	Summary string `json:"summary,omitempty"`
	// Assistant is set when the assistant answered the call: when, what
	// came of it, and the message it took.
	Assistant *HistoryAssistant `json:"assistant,omitempty"`
	// SuspectedSpam: as CallView.SuspectedSpam. A label that arrives at
	// most SpamLabelLateWindow after the call ended still sets it. Sent
	// only when true.
	SuspectedSpam bool `json:"suspected_spam,omitempty"`
	// ContentExpiresAt lets offline caches forget private content even
	// when the call itself remains in history.
	ContentExpiresAt *time.Time `json:"content_expires_at,omitempty"`
}

// HistoryResponse is GET /v1/history: newest StartedAt first, calls that
// started in the same second ordered by CallID descending. NextBefore is
// absent on the last page; otherwise the app passes it back unchanged as
// ?before= to get the next (older) page.
type HistoryResponse struct {
	Entries    []HistoryEntry `json:"entries"`
	NextBefore string         `json:"next_before,omitempty"`
}

// History query parameters.
const (
	HistoryParamLimit  = "limit"
	HistoryParamBefore = "before"
)

// ---------------------------------------------------------------------------
// Event stream (GET /v1/events, text/event-stream)

// EventType is the SSE "event:" field.
type EventType string

const (
	// EventHello is sent first on every connection.
	EventHello EventType = "hello"
	// EventCall carries a CallView for a call this device may see.
	EventCall EventType = "call"
	// EventDevice carries this device's DeviceView after the admin disables or
	// re-enables it, or after its push registration is cleared as invalid. A
	// revoked device's stream is closed instead.
	EventDevice EventType = "device"
	// EventSMS carries an SMSMessage whenever an inbound message arrives or an
	// outbound message is created, confirmed, reconciled, or marked failed.
	EventSMS EventType = "sms"
	// EventFavourites carries a FavouritesEvent to every open stream (every
	// device, the one that made the change too) after the shared favourites
	// changed.
	EventFavourites EventType = "favourites"
	// EventDeleted carries a DeletedEvent to every open stream (every
	// device, the one that deleted too) after entries of the call history
	// or SMS messages were deleted. Apps ignore event names they do not
	// know, so older apps simply miss it and drop the entries at their
	// next refresh.
	EventDeleted EventType = "deleted"
	// EventSettings carries a SettingsEvent to every open stream (every
	// device, the one that made the change too) after the shared settings
	// changed. Older apps ignore it.
	EventSettings EventType = "settings"
	// EventTranscript carries a TranscriptEvent to every open stream
	// (every enabled device) when a call's transcript changes state.
	// Older apps ignore it.
	EventTranscript EventType = "transcript"
	// EventLiveTranscript carries a LiveTranscriptEvent to every enabled
	// device's streams while the assistant has a call: the live
	// transcript's segments that are new or changed since the previous
	// event for that call, at most one event per call every
	// LiveTranscriptEventInterval (assistant.go). The one event that
	// carries what was said. Older apps ignore it.
	EventLiveTranscript EventType = "live_transcript"
	// EventWhatsApp carries a WhatsAppEvent (whatsapp.go) to every enabled
	// device's open streams: Link's WhatsApp status, changed chat
	// or message IDs, removals and typing. Older apps ignore it.
	EventWhatsApp EventType = "whatsapp"
)

// AllEventTypes lists every EventType.
var AllEventTypes = []EventType{EventHello, EventCall, EventDevice, EventSMS, EventFavourites, EventDeleted, EventSettings,
	EventTranscript, EventLiveTranscript, EventWhatsApp}

// HelloEvent is the data of the hello event. ActiveCalls equals what
// GET /v1/calls/active would return at that moment, so a reconnecting app
// needs no extra request.
type HelloEvent struct {
	DeviceID    DeviceID   `json:"device_id"`
	ServerTime  time.Time  `json:"server_time"`
	ActiveCalls []CallView `json:"active_calls"`
}

// SSE framing: every event has an "id:" (a decimal, per-connection-independent
// sequence number), an "event:" (EventType) and one "data:" line of compact
// JSON. A comment line (": ping") is sent every EventKeepAlive. The server
// does not replay missed events after Last-Event-ID; the hello event's
// ActiveCalls is the resynchronisation, and CallView.Version makes repeats
// harmless.

// ---------------------------------------------------------------------------
// Admin API (Unix socket; the link-callsvc CLI is its client)

// AdminHealthResponse is GET /admin/v1/health.
type AdminHealthResponse struct {
	Status         string          `json:"status"` // "ok" or "degraded"
	Version        string          `json:"version"`
	StartedAt      time.Time       `json:"started_at"`
	ARIConnected   bool            `json:"ari_connected"`
	StateWritable  bool            `json:"state_writable"`
	EnabledDevices int             `json:"enabled_devices"`
	PushReady      int             `json:"push_ready_devices"`
	ActiveCalls    int             `json:"active_calls"`
	SMSStatus      SMSAvailability `json:"sms_status,omitempty"`
	// TrunkRegistered is true for a reachable Pixel SIP contact. False before the
	// first check and when the check itself failed.
	TrunkRegistered bool `json:"trunk_registered"`
	// LineIssues lists the issues announced down to the phones (line.status)
	// and not yet restored, in AllLineIssues order; empty when none.
	LineIssues []LineIssue `json:"line_issues"`
}

// CreateEnrollmentCodeRequest is POST /admin/v1/enrollment-codes.
type CreateEnrollmentCodeRequest struct {
	DeviceName string `json:"device_name"`     // suggested name, the app may change it
	TTLSeconds int    `json:"ttl_s,omitempty"` // default EnrollmentCodeTTL, max MaxEnrollmentCodeTTL
}

// CreateEnrollmentCodeResponse is the 201 answer. Code and URI are shown once
// (the CLI prints the code and a QR of the URI) and never stored in clear.
type CreateEnrollmentCodeResponse struct {
	Code      string    `json:"code"`       // display form XXXX-XXXX-XXXX
	EnrollURI string    `json:"enroll_uri"` // BuildEnrollURI(...)
	ExpiresAt time.Time `json:"expires_at"`
}

// AdminDevicesResponse is GET /admin/v1/devices (revoked devices excluded).
type AdminDevicesResponse struct {
	Devices []DeviceView `json:"devices"`
}

// AdminUpdateDeviceRequest is PATCH /admin/v1/devices/{device_id}. Disabling
// a device stops pushes to it and refuses its API calls with
// device_disabled; its SIP endpoint is removed until it is enabled again.
type AdminUpdateDeviceRequest struct {
	Enabled *bool   `json:"enabled,omitempty"`
	Name    *string `json:"name,omitempty"`
}

// AdminCallsResponse is GET /admin/v1/calls: recent calls for diagnosis.
type AdminCallsResponse struct {
	Calls []AdminCallView `json:"calls"`
}

// AdminCallView is a call record with the number redacted (RedactNumber).
type AdminCallView struct {
	RingAttempts   []AdminRingAttempt `json:"ring_attempts,omitempty"`
	CallID         CallID             `json:"call_id"`
	Direction      Direction          `json:"direction"`
	State          CallState          `json:"state"`
	EndReason      EndReason          `json:"end_reason,omitempty"`
	RemoteRedacted string             `json:"remote_redacted"`
	OwnerDeviceID  DeviceID           `json:"owner_device_id,omitempty"`
	PushedDevices  []DeviceID         `json:"pushed_devices"`
	CreatedAt      time.Time          `json:"created_at"`
	EndedAt        *time.Time         `json:"ended_at,omitempty"`
}
