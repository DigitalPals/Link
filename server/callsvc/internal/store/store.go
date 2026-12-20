package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const stateVersion = 1

// State is the full persisted state of link-callsvc.
// API tokens and enrollment codes are stored ONLY as SHA-256 hashes; SIP
// credentials are stored only as RFC 2617 MD5 HA1 hashes. Push keys are the
// exception: the service encrypts with them, so they are stored as issued
// (the state file is 0600 in a 0700 root-only directory).
type State struct {
	Pairing         Pairing                       `json:"pairing,omitzero"`
	AIUsage         AIUsage                       `json:"ai_usage,omitzero"`
	Version         int                           `json:"version"`
	Devices         map[contract.DeviceID]*Device `json:"devices"`
	EnrollmentCodes []*EnrollmentCode             `json:"enrollment_codes"`
	Calls           map[contract.CallID]*Call     `json:"calls"`
	Idempotency     map[string]*IdempotencyEntry  `json:"idempotency"`
	RateLimits      map[string][]int64            `json:"rate_limits"`
	// History is the shared call history behind GET /v1/history, kept in
	// the history order (newest first, see contract.HistoryNewer) and
	// independent of the 24 h pruning of Calls.
	History []*HistoryRecord `json:"history"`
	// DeletedHistory holds the call ids of history entries a device
	// deleted while their call record is still in Calls, so the entry is
	// not written again (AddHistory skips them; see backfill at start). An
	// id goes when its call record is pruned.
	DeletedHistory map[contract.CallID]bool `json:"deleted_history,omitempty"`
	// SummariesFilled: the entries whose transcript was ready before
	// entries had a summary got theirs (once, at a start). Saved in
	// history.json only.
	SummariesFilled bool `json:"-"`
	// SMS holds the shared SMS inbox and sent messages, newest first.
	SMS []*SMSRecord `json:"sms,omitempty"`
	// Sending is included as an uncertain row in every SMS snapshot until
	// the provider answers. It is not shown in the live inbox until then.
	Sending *SMSAttempt `json:"-"`
	// SMSTombstones keep the deduplication keys of deleted messages, so a
	// sync does not import them again (SMSTombstone).
	SMSTombstones []*SMSTombstone `json:"sms_tombstones,omitempty"`
	// SMSIdempotency remembers accepted POST /v1/sms/messages keys for 24 h.
	SMSIdempotency map[string]*SMSIdempotencyEntry `json:"sms_idempotency,omitempty"`
	// SMSLastSyncedAt records the last successful SMS inbox sync. It
	// is kept current in memory and saved with the next real write.
	SMSLastSyncedAt *time.Time `json:"sms_last_synced_at,omitempty"`
	// LineDown holds the line issues announced down to the phones and not
	// yet restored, with the time of the announcement, so a restart still
	// sends "restored" (and no second "down").
	LineDown map[contract.LineIssue]time.Time `json:"line_down,omitempty"`
	// Vocabulary contains only spellings explicitly saved on a phone.
	Vocabulary contract.Vocabulary `json:"vocabulary,omitzero"`
	// Favourites is the shared favourites list (GET/PUT /v1/favourites),
	// kept until a PUT changes it; revoking devices does not touch it. A
	// state file from before favourites loads as an empty list at version 0.
	Favourites FavouritesRecord `json:"favourites"`
	// Settings is the shared settings document (GET/PATCH /v1/settings),
	// kept until a PATCH changes it. A state file from before settings
	// loads as version 0 with the defaults (quiet hours off, 22:00-07:00).
	Settings SettingsRecord `json:"settings"`
	// TranscriptJobs are the recorded calls waiting for the transcription
	// worker (transcripts.go): ids, attempts, leases and times, no text.
	TranscriptJobs map[contract.JobID]*TranscriptJob `json:"transcript_jobs,omitempty"`
	// WorkerTokenHash is the SHA-256 (contract.HashSecret) of the one
	// worker token; empty while none was made.
	WorkerTokenHash string `json:"worker_token_hash,omitempty"`
	// WhatsAppCursor is the last link-whatsapp changes cursor processed by
	// the fan-out loop (opaque base64url "<epoch>.<seq>"). Never holds
	// message text, names, numbers or QR codes.
	WhatsAppCursor string `json:"whatsapp_cursor,omitempty"`
	// Activity is activity.json (DomainActivity): the activity log and the
	// recorded backups. Never in state.json, in either form.
	Activity ActivityLog `json:"-"`

	// Lookup index of SMS (smsindex.go), never saved.
	smsIdx *SMSIndex
}

// Pairing has no setup window on a pre-PIN installation. Salt and digest
// are the Argon2id verifier, never the PIN. A zero deadline stays closed.
type Pairing struct {
	SetupUntil time.Time `json:"setup_until,omitzero"`
	Salt       []byte    `json:"salt,omitempty"`
	Digest     []byte    `json:"digest,omitempty"`
}

// HasPIN also treats an incomplete verifier as set, so damage cannot
// silently allow first setup or a PIN change without the old PIN.
func (p Pairing) HasPIN() bool { return len(p.Digest) != 0 || len(p.Salt) != 0 }

// Device is a persisted enrolled device record. PushKey (contract.NewPushKey)
// is empty for a device enrolled before push keys that has not rotated one
// yet; it is never logged and never in a view (the view only says whether
// it is set: push_key_set).
type Device struct {
	ID           contract.DeviceID      `json:"id"`
	Name         string                 `json:"name"`
	Platform     contract.Platform      `json:"platform"`
	Enabled      bool                   `json:"enabled"`
	Revoked      bool                   `json:"revoked,omitempty"`
	AppVersion   string                 `json:"app_version"`
	CreatedAt    time.Time              `json:"created_at"`
	LastSeenAt   *time.Time             `json:"last_seen_at,omitempty"`
	APITokenHash string                 `json:"api_token_hash"`
	SIPMD5Cred   string                 `json:"sip_md5_cred"`
	PushKey      string                 `json:"push_key,omitempty"`
	Push         StoredPushRegistration `json:"push"`

	// seen holds the unix second of the device's last authenticated
	// request once TrackSeen ran, so a read-locked request can record it
	// (MarkSeen); SyncSeen copies it into LastSeenAt before a save. A copy
	// of the Device shares it.
	seen *atomic.Int64
}

// TrackSeen starts tracking the last seen time in memory (from LastSeenAt).
// The caller holds exclusive access to d.
func (d *Device) TrackSeen() {
	if d.seen != nil {
		return
	}
	d.seen = new(atomic.Int64)
	if d.LastSeenAt != nil {
		d.seen.Store(d.LastSeenAt.Unix())
	}
}

// MarkSeen records that the device was seen at t and returns the unix second
// it was last seen before (0 when never). Safe for concurrent use once
// TrackSeen ran; without it, it sets LastSeenAt (exclusive access needed).
func (d *Device) MarkSeen(t time.Time) int64 {
	t = t.UTC().Truncate(time.Second)
	if d.seen == nil {
		var prev int64
		if d.LastSeenAt != nil {
			prev = d.LastSeenAt.Unix()
		}
		d.LastSeenAt = &t
		return prev
	}
	return d.seen.Swap(t.Unix())
}

// SeenTracked reports whether TrackSeen ran, so MarkSeen is safe under a
// shared lock.
func (d *Device) SeenTracked() bool { return d.seen != nil }

// LastSeen returns when the device was last seen, nil when never.
func (d *Device) LastSeen() *time.Time {
	if d.seen != nil {
		if s := d.seen.Load(); s != 0 {
			t := time.Unix(s, 0).UTC()
			return &t
		}
		return nil
	}
	return cloneTime(d.LastSeenAt)
}

// SyncSeen copies the tracked last seen time into LastSeenAt. The caller
// holds exclusive access to d.
func (d *Device) SyncSeen() {
	if d.seen == nil {
		return
	}
	if s := d.seen.Load(); s != 0 {
		t := time.Unix(s, 0).UTC()
		d.LastSeenAt = &t
	}
}

// SetLastSeen sets the last seen time (tracked and saved). The caller holds
// exclusive access to d.
func (d *Device) SetLastSeen(t time.Time) {
	t = t.UTC().Truncate(time.Second)
	d.LastSeenAt = &t
	if d.seen != nil {
		d.seen.Store(t.Unix())
	}
}

// StoredPushRegistration holds a device's push target details. AlertToken is
// an iPhone's APNs alert token (sms.received, line.status and whatsapp.received
// alert pushes). WhatsAppAlerts is opt-in per device.
type StoredPushRegistration struct {
	Registered     bool                     `json:"registered"`
	Provider       contract.PushProvider    `json:"provider,omitempty"`
	Token          string                   `json:"token,omitempty"`
	Environment    contract.APNsEnvironment `json:"environment,omitempty"`
	AlertToken     string                   `json:"alert_token,omitempty"`
	WhatsAppAlerts bool                     `json:"whatsapp_alerts,omitempty"`
	UpdatedAt      *time.Time               `json:"updated_at,omitempty"`
}

// View builds the public DeviceView without any secrets.
func (d *Device) View() contract.DeviceView {
	var ps contract.PushStatus
	if d.Push.Registered {
		ps = contract.PushStatus{
			Registered:      true,
			AlertRegistered: d.Push.AlertToken != "",
			Provider:        d.Push.Provider,
			Environment:     d.Push.Environment,
			UpdatedAt:       cloneTime(d.Push.UpdatedAt),
		}
	}
	return contract.DeviceView{
		DeviceID:    d.ID,
		Name:        d.Name,
		Platform:    d.Platform,
		Enabled:     d.Enabled,
		AppVersion:  d.AppVersion,
		CreatedAt:   d.CreatedAt.UTC().Truncate(time.Second),
		LastSeenAt:  d.LastSeen(),
		Push:        ps,
		PushKeySet:  d.PushKey != "",
		SIPUsername: contract.SIPUsername(d.ID),
	}
}

// EnrollmentCode is a single-use hashed enrollment code. Issuer is the
// enrolled phone that made it in an app (POST /v1/enrollment-codes), empty
// for a code made on the admin socket. An app-made code works only from the
// home LAN and while its issuer is enabled; the issuer being disabled or
// removed deletes it. An older Link ignores the field.
type EnrollmentCode struct {
	CodeHash   string            `json:"code_hash"`
	DeviceName string            `json:"device_name"`
	CreatedAt  time.Time         `json:"created_at"`
	ExpiresAt  time.Time         `json:"expires_at"`
	Issuer     contract.DeviceID `json:"issuer_device_id,omitempty"`
}

// OfferRing records the intended recipients before publishing to either transport.
func (c *Call) OfferRing(targets []contract.PushTarget, now time.Time) {
	for _, t := range targets {
		c.RingAttempts = append(c.RingAttempts, contract.AdminRingAttempt{
			DeviceID: t.DeviceID, Ring: c.Ring(), OfferedAtMS: now.UnixMilli(), Reports: []contract.RingReport{},
		})
	}
}

// Call is a persisted call record.
type Call struct {
	// Root-only diagnostics live as long as this in-memory call.
	RingAttempts    []contract.AdminRingAttempt                    `json:"-"`
	AudioPending    bool                                           `json:"-"` // Only the live Pixel session can open this gate.
	ID              contract.CallID                                `json:"id"`
	Version         int64                                          `json:"version"`
	Direction       contract.Direction                             `json:"direction"`
	State           contract.CallState                             `json:"state"`
	EndReason       contract.EndReason                             `json:"end_reason,omitempty"`
	Remote          contract.RemoteParty                           `json:"remote"`
	OwnerDeviceID   contract.DeviceID                              `json:"owner_device_id,omitempty"`
	Devices         map[contract.DeviceID]contract.DeviceCallState `json:"devices"`
	PushedDevices   []contract.DeviceID                            `json:"pushed_devices"`
	TrunkChannelID  string                                         `json:"trunk_channel_id,omitempty"`
	DeviceChannelID string                                         `json:"device_channel_id,omitempty"`
	BridgeID        string                                         `json:"bridge_id,omitempty"`
	JoinToken       string                                         `json:"join_token,omitempty"`
	JoinExpiresAt   *time.Time                                     `json:"join_expires_at,omitempty"`
	JoinUsed        bool                                           `json:"join_used,omitempty"`
	CreatedAt       time.Time                                      `json:"created_at"`
	RingExpiresAt   *time.Time                                     `json:"ring_expires_at,omitempty"`
	AnsweredAt      *time.Time                                     `json:"answered_at,omitempty"`
	EndedAt         *time.Time                                     `json:"ended_at,omitempty"`
	// Transcribe is the call's own transcribe value (CallView.Transcribe):
	// the transcripts setting when the call was created, changed per call
	// with PUT /v1/calls/{call_id}/transcribe. A connected call is
	// recorded while it is true.
	Transcribe bool `json:"transcribe,omitempty"`
	// Recording is the call's recording for a transcript while it is
	// connected (transcripts.go); nil when it isn't recorded.
	Recording *CallRecording `json:"recording,omitempty"`
	// Assistant is set once the AI receptionist answered the call
	// (contract.StateAssistant and after); nil otherwise.
	Assistant *CallAssistant `json:"assistant,omitempty"`
	// SuspectedSpam: Google Phone on the Pixel labelled this inbound call
	// as spam (contract.CallView.SuspectedSpam). Once set it stays set.
	// The SIP Call-ID that matched the label is never stored.
	SuspectedSpam bool `json:"suspected_spam,omitempty"`
}

// CallAssistant is the receptionist's part in an inbound call it answered
// (docs/receptionist.md). It is saved with the call, so the message
// survives an OpenAI drop and a restart.
type CallAssistant struct {
	// AnsweredAt is when the assistant answered the trunk leg (whole
	// seconds).
	AnsweredAt time.Time `json:"answered_at"`
	// ChannelID is the media channel (AssistantChannelID) while it is up.
	ChannelID string `json:"channel_id,omitempty"`
	// Screening is what the assistant learned before it put the call
	// through; nil before.
	Screening *contract.AssistantScreening `json:"screening,omitempty"`
	// Screened: the assistant put the call through (at most once).
	Screened bool `json:"screened,omitempty"`
	// Message is the latest message the assistant took; nil for none.
	Message *contract.AssistantMessage `json:"message,omitempty"`
	// Failed: the assistant stopped working after it answered, so the
	// call ends assistant_failed however it ends.
	Failed bool `json:"failed,omitempty"`
	// Voicemail: after the failure the caller leaves a message, recorded
	// like a connected call (engine/voicemail.go).
	Voicemail bool `json:"voicemail,omitempty"`
}

// AssistantChannelID is the id of the media channel that carries a call's
// audio to and from the assistant: "link-assistant-<call_id>".
func AssistantChannelID(id contract.CallID) string { return assistantChannelPrefix + string(id) }

// SelfTestChannelPrefix starts the ids of the receptionist self-test's
// channels (never a call).
const SelfTestChannelPrefix = "link-selftest-"

const assistantChannelPrefix = "link-assistant-"

// IsAssistantChannelID reports whether a channel id is one of Link's
// receptionist media channels or a self-test channel: never a call's leg.
func IsAssistantChannelID(channelID string) bool {
	return strings.HasPrefix(channelID, assistantChannelPrefix) || strings.HasPrefix(channelID, SelfTestChannelPrefix)
}

// HistoryAssistant is what the history keeps of the assistant's part when
// the call ended (nil when it never answered): when it answered, what came
// of it and the message.
func (c *Call) HistoryAssistant() *contract.HistoryAssistant {
	a := c.Assistant
	if a == nil {
		return nil
	}
	h := &contract.HistoryAssistant{AnsweredAt: a.AnsweredAt.UTC().Truncate(time.Second), Outcome: contract.AssistantNoMessage}
	switch {
	case c.AnsweredAt != nil:
		h.Outcome = contract.AssistantPutThrough
	case a.Message != nil:
		m := *a.Message
		h.Outcome, h.Message = contract.AssistantMessageTaken, &m
	case a.Failed || c.EndReason == contract.EndAssistantFailed || c.EndReason == contract.EndServiceRestart:
		h.Outcome = contract.AssistantFailed
	}
	return h
}

// Ring is the call's ring now (contract.CallView.Ring, contract/ring.go):
// contract.FirstRing for an inbound call from when it arrives, one more
// once the assistant put it through; 0 for an outbound call. The assistant
// puts a call through at most once (CallAssistant.Screened), so it follows
// from the record: the state file needs no field of its own for it, and a
// call loaded after a restart, or from a state file before rings, has the
// ring it had. A second put-through would need a counter here.
func (c *Call) Ring() int {
	if c.Direction != contract.DirectionInbound {
		return 0
	}
	if c.Assistant != nil && c.Assistant.Screened {
		return contract.FirstRing + 1
	}
	return contract.FirstRing
}

// ViewFor builds the CallView as seen by deviceID.
func (c *Call) ViewFor(deviceID contract.DeviceID) (contract.CallView, bool) {
	devState, ok := c.Devices[deviceID]
	if !ok {
		return contract.CallView{}, false
	}
	v := contract.CallView{
		AudioPending:  c.AudioPending && c.OwnerDeviceID != "" && c.OwnerDeviceID == deviceID,
		CallID:        c.ID,
		Version:       c.Version,
		Direction:     c.Direction,
		State:         c.State,
		EndReason:     c.EndReason,
		Device:        devState,
		Remote:        c.Remote,
		OwnerDeviceID: c.OwnerDeviceID,
		CreatedAt:     c.CreatedAt.UTC().Truncate(time.Second),
		AnsweredAt:    cloneTime(c.AnsweredAt),
		EndedAt:       cloneTime(c.EndedAt),
		Transcribe:    c.Transcribe,
		SuspectedSpam: c.SuspectedSpam && c.Direction == contract.DirectionInbound,
		Ring:          c.Ring(),
	}
	if c.Direction == contract.DirectionInbound && c.State.Ringing() {
		v.RingExpiresAt = cloneTime(c.RingExpiresAt)
	}
	if a := c.Assistant; a != nil && c.State != contract.StateRinging {
		v.Assistant = &contract.CallAssistant{AnsweredAt: a.AnsweredAt.UTC().Truncate(time.Second)}
		if a.Screening != nil {
			sc := *a.Screening
			v.Assistant.Screening = &sc
		}
	}
	return v, true
}

// AdminView builds the redacted AdminCallView.
func (c *Call) AdminView() contract.AdminCallView {
	pushed := make([]contract.DeviceID, len(c.PushedDevices))
	copy(pushed, c.PushedDevices)
	var redacted string
	switch c.Remote.Presentation {
	case contract.PresentationAllowed:
		redacted = contract.RedactNumber(c.Remote.Number)
	case contract.PresentationRestricted:
		redacted = "(withheld)"
	default:
		redacted = "(none)"
	}
	attempts := make([]contract.AdminRingAttempt, len(c.RingAttempts))
	for i, a := range c.RingAttempts {
		attempts[i] = a
		attempts[i].Reports = append([]contract.RingReport{}, a.Reports...)
	}
	return contract.AdminCallView{
		RingAttempts:   attempts,
		CallID:         c.ID,
		Direction:      c.Direction,
		State:          c.State,
		EndReason:      c.EndReason,
		RemoteRedacted: redacted,
		OwnerDeviceID:  c.OwnerDeviceID,
		PushedDevices:  pushed,
		CreatedAt:      c.CreatedAt.UTC().Truncate(time.Second),
		EndedAt:        cloneTime(c.EndedAt),
	}
}

// IdempotencyEntry remembers an accepted POST /v1/calls response for 24 h.
type IdempotencyEntry struct {
	DeviceID  contract.DeviceID          `json:"device_id"`
	Key       string                     `json:"key"`
	RawTo     string                     `json:"raw_to"`
	Response  contract.PlaceCallResponse `json:"response"`
	CreatedAt time.Time                  `json:"created_at"`
	ExpiresAt time.Time                  `json:"expires_at"`
}

// Domain names one file of the state directory: a consistency group of
// State that is always written whole and atomically. Records that a crash
// must never split from each other share a domain (the call history and
// its deletion guards; the SMS store, its tombstones and its idempotency
// keys).
type Domain uint8

const (
	// DomainState is the small, hot state.json: devices, enrollment codes,
	// calls, call idempotency, rate limits, favourites and line issues.
	DomainState Domain = 1 << iota
	// DomainHistory is history.json: the call history and DeletedHistory.
	DomainHistory
	// DomainSMS is sms.json: messages, tombstones, SMS idempotency keys
	// and the last sync time.
	DomainSMS
	// DomainActivity is activity.json: the activity log and the recorded
	// backups (ActivityLog). It never was in state.json.
	DomainActivity

	// AllDomains is every file of the state directory.
	AllDomains = DomainState | DomainHistory | DomainSMS | DomainActivity

	// NumDomains is the number of single domains, for per-domain tables.
	NumDomains = 4

	// splitDomains are the cold domains that state.json carried before
	// the split: until both have their own file, state.json keeps them.
	splitDomains = DomainHistory | DomainSMS
)

// domainOrder is the write order of a multi-domain save: the cold files
// first, so a state.json that still carries their records (a directory
// from before the split) is replaced only after they are on disk.
var domainOrder = [...]Domain{DomainHistory, DomainSMS, DomainActivity, DomainState}

// Domains lists the single domains in d, in the write order.
func (d Domain) Domains() []Domain {
	out := make([]Domain, 0, NumDomains)
	for _, one := range domainOrder {
		if d&one != 0 {
			out = append(out, one)
		}
	}
	return out
}

// Index is the position of a single domain (0..NumDomains-1) for
// per-domain tables.
func (d Domain) Index() int {
	switch d {
	case DomainState:
		return 0
	case DomainHistory:
		return 1
	case DomainSMS:
		return 2
	case DomainActivity:
		return 3
	}
	return -1
}

// String names the domain (or set) for logs.
func (d Domain) String() string {
	var parts []string
	for _, one := range [...]Domain{DomainState, DomainHistory, DomainSMS, DomainActivity} {
		if d&one != 0 {
			parts = append(parts, one.file())
		}
	}
	if len(parts) == 0 {
		return "none"
	}
	return strings.Join(parts, "+")
}

func (d Domain) file() string {
	switch d {
	case DomainState:
		return "state.json"
	case DomainHistory:
		return "history.json"
	case DomainSMS:
		return "sms.json"
	case DomainActivity:
		return "activity.json"
	}
	return ""
}

func (d Domain) tempPattern() string {
	switch d {
	case DomainHistory:
		return ".history-*.tmp"
	case DomainSMS:
		return ".sms-*.tmp"
	case DomainActivity:
		return ".activity-*.tmp"
	}
	return ".state-*.tmp"
}

// hotDoc is the state.json form once the cold files exist.
type hotDoc struct {
	Pairing         Pairing                           `json:"pairing,omitzero"`
	AIUsage         AIUsage                           `json:"ai_usage,omitzero"`
	Version         int                               `json:"version"`
	Devices         map[contract.DeviceID]*Device     `json:"devices"`
	EnrollmentCodes []*EnrollmentCode                 `json:"enrollment_codes"`
	Calls           map[contract.CallID]*Call         `json:"calls"`
	Idempotency     map[string]*IdempotencyEntry      `json:"idempotency"`
	RateLimits      map[string][]int64                `json:"rate_limits"`
	LineDown        map[contract.LineIssue]time.Time  `json:"line_down,omitempty"`
	Vocabulary      contract.Vocabulary               `json:"vocabulary,omitzero"`
	Favourites      FavouritesRecord                  `json:"favourites"`
	Settings        SettingsRecord                    `json:"settings"`
	TranscriptJobs  map[contract.JobID]*TranscriptJob `json:"transcript_jobs,omitempty"`
	WorkerTokenHash string                            `json:"worker_token_hash,omitempty"`
	WhatsAppCursor  string                            `json:"whatsapp_cursor,omitempty"`
}

// historyDoc is history.json: the history and its deletion guards together.
type historyDoc struct {
	Version         int                      `json:"version"`
	History         []*HistoryRecord         `json:"history"`
	DeletedHistory  map[contract.CallID]bool `json:"deleted_history,omitempty"`
	SummariesFilled bool                     `json:"summaries_filled,omitempty"`
}

// smsDoc is sms.json: messages with their tombstones and idempotency keys.
type smsDoc struct {
	Version         int                             `json:"version"`
	SMS             []*SMSRecord                    `json:"sms"`
	SMSTombstones   []*SMSTombstone                 `json:"sms_tombstones,omitempty"`
	SMSIdempotency  map[string]*SMSIdempotencyEntry `json:"sms_idempotency,omitempty"`
	SMSLastSyncedAt *time.Time                      `json:"sms_last_synced_at,omitempty"`
}

// FileStore manages atomic persistence of State in a directory, one file
// per Domain. Each file is written whole: temp file (0600) -> write ->
// fsync -> close -> rename -> directory fsync.
type FileStore struct {
	dir  string
	path string // state.json

	fileMu [NumDomains]sync.Mutex // one writer per file at a time

	mu                sync.Mutex
	failed            Domain        // domains whose last write failed
	onDisk            Domain        // cold domains whose own file exists
	legacyColdOverlap Domain        // cold domains present in BOTH state.json and their split file
	activityAside     ActivityAside // what Open did with a damaged activity.json

	syncs atomic.Int64 // fsync calls (file and directory), for benchmarks
}

// Open opens or initializes the state directory and loads any existing
// state. state.json is read first; history.json and sms.json, when they
// exist, replace the history and SMS records it may still carry from
// before the split. A directory without them keeps those records in
// state.json until the first save writes their own files.
func Open(dir string) (*FileStore, *State, error) {
	return OpenForService(dir, false)
}

// OpenForService closes the unauthenticated first-PIN window on installations
// that use console enrollment. Save this even across a configuration rollback.
func OpenForService(dir string, consoleEnrollment bool) (*FileStore, *State, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, nil, fmt.Errorf("state dir: %w", err)
	}
	_ = os.Chmod(dir, 0o700)

	fs := &FileStore{
		dir:  dir,
		path: filepath.Join(dir, "state.json"),
	}

	b, err := os.ReadFile(fs.path)
	fresh := errors.Is(err, os.ErrNotExist)
	if err != nil && !fresh {
		return nil, nil, fmt.Errorf("read state: %w", err)
	}
	st := newEmptyState()
	if fresh {
		// A missing state.json beside a certificate or previous data is
		// recovery, never a new installation. Save the original deadline
		// with the very first state, so restarting cannot extend it.
		if entries, err := os.ReadDir(dir); !consoleEnrollment && err == nil && len(entries) == 0 {
			st.Pairing.SetupUntil = time.Now().UTC().Add(contract.PairingSetupWindow)
		}
	} else {
		st = &State{}
		if err := json.Unmarshal(b, st); err != nil {
			return nil, nil, fmt.Errorf("decode state: %w", err)
		}
	}
	if err := fs.loadCold(st); err != nil {
		return nil, nil, err
	}
	ensureMaps(st)
	keepRecordedTranscribe(st)
	st.History = sortHistory(st.History)
	st.SMS = SortSMS(st.SMS)
	if consoleEnrollment && !st.Pairing.SetupUntil.IsZero() {
		st.Pairing.SetupUntil = time.Time{}
		if err := fs.SaveDomains(st, DomainState); err != nil {
			return nil, nil, err
		}
	}
	if fresh {
		if err := fs.Save(st); err != nil {
			return nil, nil, err
		}
	}
	return fs, st, nil
}

// LegacyColdOverlap reports cold domains that held records in state.json while
// a split cold file (history.json or sms.json) also existed on disk (for
// example after rolling back to a pre-split binary without restoring a snapshot).
func (fs *FileStore) LegacyColdOverlap() Domain {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.legacyColdOverlap
}

// loadCold replaces st's history and SMS records with history.json and
// sms.json where those files exist.
func (fs *FileStore) loadCold(st *State) error {
	if b, err := os.ReadFile(filepath.Join(fs.dir, DomainHistory.file())); err == nil {
		var doc historyDoc
		if err := json.Unmarshal(b, &doc); err != nil {
			return fmt.Errorf("decode history: %w", err)
		}
		if len(st.History) > 0 || len(st.DeletedHistory) > 0 {
			fs.legacyColdOverlap |= DomainHistory
		}
		st.History, st.DeletedHistory, st.SummariesFilled = doc.History, doc.DeletedHistory, doc.SummariesFilled
		fs.onDisk |= DomainHistory
	} else if !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("read history: %w", err)
	}
	if b, err := os.ReadFile(filepath.Join(fs.dir, DomainSMS.file())); err == nil {
		var doc smsDoc
		if err := json.Unmarshal(b, &doc); err != nil {
			return fmt.Errorf("decode sms: %w", err)
		}
		if len(st.SMS) > 0 || len(st.SMSTombstones) > 0 || len(st.SMSIdempotency) > 0 {
			fs.legacyColdOverlap |= DomainSMS
		}
		st.SMS, st.SMSTombstones = doc.SMS, doc.SMSTombstones
		st.SMSIdempotency, st.SMSLastSyncedAt = doc.SMSIdempotency, doc.SMSLastSyncedAt
		fs.onDisk |= DomainSMS
	} else if !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("read sms: %w", err)
	}
	fs.loadActivity(st)
	st.Activity.repair()
	return nil
}

// ActivityAside says what Open did with an activity.json it could not
// read: Name is the file it was moved to ("" when it could not be moved;
// the next save then replaces it), Reason a fixed word. Zero when the
// file was fine or absent.
type ActivityAside struct {
	Name   string
	Reason string // "read" or "decode"
	Failed bool   // the move itself failed
}

// ActivityMovedAside is what Open did with a damaged activity.json, for
// the service to log (never its content); zero when nothing.
func (fs *FileStore) ActivityMovedAside() ActivityAside {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.activityAside
}

// loadActivity reads activity.json into st. The log is for display only,
// so a file that can't be read or decoded never stops the service: it is
// moved aside as activity.json.bad-<UTC time> and the log starts empty.
func (fs *FileStore) loadActivity(st *State) {
	path := filepath.Join(fs.dir, DomainActivity.file())
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	reason := "read"
	if err == nil {
		var doc activityDoc
		if json.Unmarshal(b, &doc) == nil {
			st.Activity = doc.ActivityLog
			fs.onDisk |= DomainActivity
			return
		}
		reason = "decode"
	}
	aside := path + ".bad-" + time.Now().UTC().Format("20060102T150405.000000000Z")
	fs.activityAside = ActivityAside{Name: filepath.Base(aside), Reason: reason}
	if os.Rename(path, aside) != nil {
		fs.activityAside = ActivityAside{Reason: reason, Failed: true}
	}
	st.Activity = ActivityLog{}
}

// Save writes every domain of st, cold files first; it stops at the first
// failure, so state.json never drops records whose own file was not written.
func (fs *FileStore) Save(st *State) error {
	return fs.SaveDomains(st, AllDomains)
}

// SaveDomains encodes and writes the domains in d, cold files first, and
// stops at the first failure.
func (fs *FileStore) SaveDomains(st *State, d Domain) error {
	for _, one := range d.Domains() {
		data, err := fs.Encode(st, one)
		if err != nil {
			return err
		}
		if err := fs.WriteEncoded(one, data); err != nil {
			return err
		}
	}
	return nil
}

// Encode returns the compact JSON file of one domain of st. The caller
// holds exclusive access to st. Until a cold domain has its own file,
// state.json is written in the full pre-split form so it keeps that
// domain's records.
func (fs *FileStore) Encode(st *State, d Domain) ([]byte, error) {
	var v any
	switch d {
	case DomainState:
		ensureHotMaps(st)
		st.Version = stateVersion
		if fs.coldOnDisk()&splitDomains != splitDomains {
			ensureColdMaps(st)
			v = st
		} else {
			v = &hotDoc{
				Pairing:         st.Pairing,
				Version:         stateVersion,
				Devices:         st.Devices,
				EnrollmentCodes: st.EnrollmentCodes,
				Calls:           st.Calls,
				Idempotency:     st.Idempotency,
				RateLimits:      st.RateLimits,
				LineDown:        st.LineDown,
				AIUsage:         st.AIUsage,
				Vocabulary:      st.Vocabulary,
				Favourites:      st.Favourites,
				Settings:        st.Settings,
				TranscriptJobs:  st.TranscriptJobs,
				WorkerTokenHash: st.WorkerTokenHash,
				WhatsAppCursor:  st.WhatsAppCursor,
			}
		}
	case DomainHistory:
		ensureColdMaps(st)
		v = &historyDoc{Version: stateVersion, History: st.History, DeletedHistory: st.DeletedHistory, SummariesFilled: st.SummariesFilled}
	case DomainSMS:
		ensureColdMaps(st)
		v = &smsDoc{
			Version:         stateVersion,
			SMS:             st.smsForDisk(),
			SMSTombstones:   st.SMSTombstones,
			SMSIdempotency:  st.SMSIdempotency,
			SMSLastSyncedAt: st.SMSLastSyncedAt,
		}
	case DomainActivity:
		st.Activity.ensure()
		v = &activityDoc{Version: stateVersion, ActivityLog: st.Activity}
	default:
		return nil, fmt.Errorf("encode state: unknown domain %d", d)
	}
	data, err := json.Marshal(v)
	if err != nil {
		return nil, fmt.Errorf("encode %s: %w", d.file(), err)
	}
	return append(data, '\n'), nil
}

func (fs *FileStore) coldOnDisk() Domain {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.onDisk
}

// WriteEncoded atomically replaces the file of the single domain d with
// data (from Encode): temp file -> chmod 0600 -> write -> fsync -> close ->
// rename -> directory fsync. Writable reports false while any domain's last
// write failed.
func (fs *FileStore) WriteEncoded(d Domain, data []byte) error {
	i := d.Index()
	if i < 0 {
		return fmt.Errorf("write state: unknown domain %d", d)
	}
	fs.fileMu[i].Lock()
	err := fs.writeFile(d, data)
	fs.fileMu[i].Unlock()

	fs.mu.Lock()
	if err != nil {
		fs.failed |= d
	} else {
		fs.failed &^= d
		if d != DomainState {
			fs.onDisk |= d
		}
	}
	fs.mu.Unlock()
	return err
}

func (fs *FileStore) writeFile(d Domain, data []byte) error {
	name := d.file()
	f, err := os.CreateTemp(fs.dir, d.tempPattern())
	if err != nil {
		return fmt.Errorf("create temp %s: %w", name, err)
	}
	tmp := f.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(tmp)
		}
	}()

	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		return fmt.Errorf("chmod temp %s: %w", name, err)
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return fmt.Errorf("write temp %s: %w", name, err)
	}
	fs.syncs.Add(1)
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return fmt.Errorf("sync temp %s: %w", name, err)
	}
	if err := f.Close(); err != nil {
		return fmt.Errorf("close temp %s: %w", name, err)
	}
	if err := os.Rename(tmp, filepath.Join(fs.dir, name)); err != nil {
		return fmt.Errorf("rename %s: %w", name, err)
	}
	if dh, err := os.Open(fs.dir); err == nil {
		fs.syncs.Add(1)
		_ = dh.Sync()
		_ = dh.Close()
	}
	ok = true
	return nil
}

// Writable reports whether the last write of every domain succeeded.
func (fs *FileStore) Writable() bool {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.failed == 0
}

// FailedDomains returns the domains whose last write failed, so the next
// save can write them again.
func (fs *FileStore) FailedDomains() Domain {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.failed
}

// SyncCount returns how many fsync calls (file and directory) the store
// made, for benchmarks.
func (fs *FileStore) SyncCount() int64 { return fs.syncs.Load() }

// Dir returns the state directory.
func (fs *FileStore) Dir() string { return fs.dir }

func newEmptyState() *State {
	st := &State{Version: stateVersion}
	ensureMaps(st)
	return st
}

// keepRecordedTranscribe gives a call record saved before calls had their
// own transcribe value, and recorded because the setting was on, the
// value it was recorded with (call-service-api.md section 9).
func keepRecordedTranscribe(st *State) {
	for _, c := range st.Calls {
		if c.Recording != nil {
			c.Transcribe = true
		}
	}
}

func ensureMaps(st *State) {
	ensureHotMaps(st)
	ensureColdMaps(st)
}

func ensureHotMaps(st *State) {
	if st.Devices == nil {
		st.Devices = make(map[contract.DeviceID]*Device)
	}
	if st.Calls == nil {
		st.Calls = make(map[contract.CallID]*Call)
	}
	if st.Idempotency == nil {
		st.Idempotency = make(map[string]*IdempotencyEntry)
	}
	if st.RateLimits == nil {
		st.RateLimits = make(map[string][]int64)
	}
	if st.LineDown == nil {
		st.LineDown = make(map[contract.LineIssue]time.Time)
	}
	if st.Favourites.Numbers == nil {
		st.Favourites.Numbers = []string{}
	}
	st.Settings.ensureDefaults()
	if st.TranscriptJobs == nil {
		st.TranscriptJobs = make(map[contract.JobID]*TranscriptJob)
	}
	for id, j := range st.TranscriptJobs {
		if j == nil || j.ID != id {
			delete(st.TranscriptJobs, id)
		}
	}
	for id, d := range st.Devices {
		if d == nil {
			delete(st.Devices, id)
		}
	}
	for id, c := range st.Calls {
		if c == nil {
			delete(st.Calls, id)
			continue
		}
		if c.Devices == nil {
			c.Devices = make(map[contract.DeviceID]contract.DeviceCallState)
		}
		if c.PushedDevices == nil {
			c.PushedDevices = []contract.DeviceID{}
		}
		if r := c.Recording; r != nil {
			// "recording" is left out while no track records yet.
			if r.Snoops == nil {
				r.Snoops = make(map[contract.WorkerTrack]string)
			}
			if r.Recording == nil {
				r.Recording = make(map[contract.WorkerTrack]bool)
			}
		}
	}
	for k, ent := range st.Idempotency {
		if ent == nil {
			delete(st.Idempotency, k)
		}
	}
	if len(st.EnrollmentCodes) > 0 {
		kept := st.EnrollmentCodes[:0]
		for _, ec := range st.EnrollmentCodes {
			if ec != nil {
				kept = append(kept, ec)
			}
		}
		st.EnrollmentCodes = kept
	}
}

func ensureColdMaps(st *State) {
	if st.History == nil {
		st.History = []*HistoryRecord{}
	}
	if st.DeletedHistory == nil {
		st.DeletedHistory = make(map[contract.CallID]bool)
	}
	if st.SMS == nil {
		st.SMS = []*SMSRecord{}
	}
	if len(st.SMSTombstones) > 0 {
		hasNil := false
		for _, t := range st.SMSTombstones {
			if t == nil {
				hasNil = true
				break
			}
		}
		if hasNil {
			kept := st.SMSTombstones[:0]
			for _, t := range st.SMSTombstones {
				if t != nil {
					kept = append(kept, t)
				}
			}
			st.SMSTombstones = kept
		}
	}
	if st.SMSIdempotency == nil {
		st.SMSIdempotency = make(map[string]*SMSIdempotencyEntry)
	}
	for k, ent := range st.SMSIdempotency {
		if ent == nil {
			delete(st.SMSIdempotency, k)
		}
	}
}

func cloneTime(t *time.Time) *time.Time {
	if t == nil {
		return nil
	}
	u := t.UTC().Truncate(time.Second)
	return &u
}
