package contract

import (
	"net/netip"
	"time"
)

// Defaults. Each is a configuration default of the service; the contract
// fixes the defaults and the bounds so apps can rely on them.

const (
	// DefaultAPIPort is the HTTPS port of the device API.
	DefaultAPIPort = 8443
	// DefaultAdminSocket is the admin API's Unix socket (0600 root).
	DefaultAdminSocket = "/run/link-callsvc/admin.sock"
	// DefaultStateDir holds the service's persistent state (0700).
	DefaultStateDir = "/var/lib/link-callsvc"
	// DefaultARIURL is Asterisk's ARI, loopback only.
	DefaultARIURL = "http://127.0.0.1:8088"
	// SIPPort is the Asterisk SIP port the apps register to.
	SIPPort = 5060
)

// AllowedClientNetworks are the default source networks the device API answers
// (everything else gets 403 forbidden): loopback, the home LAN and Tailscale.
var AllowedClientNetworks = ClientNetworks(netip.MustParsePrefix(HomeLAN))

// HomeLAN is the default network when LINK_HOME_LAN is absent. Only phones
// at home may ask for a Gateway invitation (section 4.10).
const HomeLAN = "10.42.0.0/23"

// Call timing.
const (
	// RingTimeout bounds how long an inbound call rings the phones. 60 s is
	// longer than Odido's own no-answer timer (about 25-30 s), so the
	// carrier's no-answer behaviour normally ends the call first.
	RingTimeout = 60 * time.Second
	// JoinTimeout is how long the winning device has, after its answer, to
	// get its SIP join leg into Stasis.
	JoinTimeout = 10 * time.Second
	// OutboundJoinTimeout is how long an accepted outbound call waits for the
	// device's join leg.
	OutboundJoinTimeout = 15 * time.Second
	// OutboundDialTimeout bounds remote ringing on an outbound call.
	OutboundDialTimeout = 60 * time.Second
	// EndedPushTTL is how long a call.ended push may wait for an offline
	// device.
	EndedPushTTL = 60 * time.Second
	// EventKeepAlive is the SSE comment interval.
	EventKeepAlive = 15 * time.Second
	// EndedCallRetention is how long an ended call stays visible to
	// GET /v1/calls/{call_id} (and in /admin/v1/calls).
	EndedCallRetention = 24 * time.Hour
	// HistoryRetention is how long an entry stays in GET /v1/history after
	// its call ended. History entries are kept separately from the call
	// records, so EndedCallRetention does not affect them.
	HistoryRetention = 90 * 24 * time.Hour
	// IdempotencyKeyTTL is how long POST /v1/calls remembers a key.
	IdempotencyKeyTTL = 24 * time.Hour
)

// Call history (GET /v1/history).
const (
	// MaxHistoryEntries caps the stored history; past it the oldest entries
	// (by started_at, then call_id) are dropped first.
	MaxHistoryEntries = 1000
	// DefaultHistoryLimit is the page size when ?limit= is absent.
	DefaultHistoryLimit = 50
	// MaxHistoryLimit is the largest accepted ?limit=.
	MaxHistoryLimit = 200
)

// SMS (GET/POST /v1/sms/messages).
const (
	// MaxSMSBodyChars is Link's UTF-16 BMP
	// single-message character limit.
	MaxSMSBodyChars = 70
	// MaxSMSMessages caps the persisted shared SMS store; oldest dropped first.
	MaxSMSMessages = 1000
	// SMSRetention is how long SMS entries stay in the shared store.
	SMSRetention = 90 * 24 * time.Hour
	// DefaultSMSLimit is the default page size for GET /v1/sms/messages.
	DefaultSMSLimit = 50
	// MaxSMSLimit is the maximum page size for GET /v1/sms/messages.
	MaxSMSLimit = 200
	// SMSPollInterval is how often the service checks the Gateway journal for missed updates.
	SMSPollInterval = 15 * time.Second
	// SMSPushTTL is how long an sms.received wake-up push may wait on FCM.
	SMSPushTTL = 5 * time.Minute
)

// PushRetryBackoff is the delay before each retry of a transiently failed
// push. Retries stop when the backoff list ends or the message expires,
// whichever is first; a PushError.RetryAfter longer than the next step
// replaces it.
var PushRetryBackoff = []time.Duration{
	250 * time.Millisecond, 500 * time.Millisecond, time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second,
}

// Enrollment.
const (
	EnrollmentCodeTTL    = 10 * time.Minute
	MaxEnrollmentCodeTTL = 60 * time.Minute
	// MaxEnabledDevices caps enabled devices; enrolling past it is
	// device_limit_reached.
	MaxEnabledDevices = 8
)

// RateLimit is "at most Count events per Window", a sliding window.
type RateLimit struct {
	Count  int
	Window time.Duration
}

// Rate limits. Counters are persisted, so a restart does not reset them.
var (
	// OutboundPerDevice limits POST /v1/calls per device (two windows).
	OutboundPerDevice = []RateLimit{{Count: 5, Window: time.Minute}, {Count: 30, Window: time.Hour}}
	// OutboundGlobal limits POST /v1/calls across all devices.
	OutboundGlobal = []RateLimit{{Count: 60, Window: time.Hour}, {Count: 200, Window: 24 * time.Hour}}
	// EnrollFailuresPerSource limits failed POST /v1/enroll per source IP.
	EnrollFailuresPerSource = []RateLimit{{Count: 5, Window: 15 * time.Minute}}
	// EnrollFailuresGlobal limits failed POST /v1/enroll overall. When it is
	// reached every enrollment is refused (rate_limited) until the window
	// passes, valid codes included: a guessing attack cannot win the race.
	EnrollFailuresGlobal = []RateLimit{{Count: 20, Window: time.Hour}}
	// AppEnrollmentCodesPerDevice limits POST /v1/enrollment-codes per
	// phone: each code tells every other phone.
	AppEnrollmentCodesPerDevice = []RateLimit{{Count: 5, Window: time.Hour}}
	// AuthFailuresPerSource limits requests with an invalid bearer token.
	AuthFailuresPerSource = []RateLimit{{Count: 20, Window: time.Minute}}
	// SMSOutboundPerDevice limits POST /v1/sms/messages (and retries) per device.
	SMSOutboundPerDevice = []RateLimit{{Count: 5, Window: time.Minute}, {Count: 30, Window: time.Hour}}
	// SMSOutboundGlobal limits outbound SMS across all devices.
	SMSOutboundGlobal = []RateLimit{{Count: 30, Window: time.Hour}, {Count: 100, Window: 24 * time.Hour}}
)

// Only rejected POST /v1/calls attempts that never reached the number policy
// (unauthorised, bad JSON) are not counted; refused numbers do count, so the
// limit also caps probing of the policy.
