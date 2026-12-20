// Package contract defines the private Link Gateway protocol. It reuses the client
// number and presentation rules without any storage, network or telephony I/O.
package contract

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"strings"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	ClaimPath  = "/gateway/v1/claim"
	PollPath   = "/gateway/v1/poll"
	ReportPath = "/gateway/v1/report"

	MaxBytes  = 1024
	InviteTTL = 5 * time.Minute
	ReportTTL = 30 * time.Second
)

// slog's JSON handler serializes a struct without calling fmt.Formatter or
// resolving LogValue on its fields. Redact each sensitive attribute at the
// top level while keeping the on-wire JSON unchanged.
func (Token) LogValue() slog.Value      { return slog.StringValue("[redacted]") }
func (Invitation) LogValue() slog.Value { return slog.StringValue("[invitation]") }
func (Claim) LogValue() slog.Value      { return slog.StringValue("[claim]") }
func (Poll) LogValue() slog.Value       { return slog.StringValue("[poll]") }
func (Challenge) LogValue() slog.Value  { return slog.StringValue("[challenge]") }
func (Report) LogValue() slog.Value     { return slog.StringValue("[report]") }
func (Command) LogValue() slog.Value    { return slog.StringValue("[command]") }

// Token is a canonical, unpadded base64url encoding of 32 bytes. Never
// interpolate the underlying strings (including the public pin) into logs.
type Token string

// Inside a container slog uses encoding/json directly. Refuse implicit
// serialization so the whole attribute fails closed, including the host.
// Encode explicitly unwraps tokens only for validated protocol messages.
var errSensitive = errors.New("redacted gateway data")

func (Token) MarshalJSON() ([]byte, error)      { return nil, errSensitive }
func (Comparison) MarshalJSON() ([]byte, error) { return nil, errSensitive }

func (Token) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[redacted]") }

func (t Token) Valid() bool {
	if len(t) != 43 {
		return false
	}
	b, err := base64.RawURLEncoding.Strict().DecodeString(string(t))
	return err == nil && len(b) == 32
}

// Invitation is the text the owner types on the Pixel. Link no longer
// issues the retired supervised form, and this decoder rejects it.
type invitation[T ~string] struct {
	Version int    `json:"version"`
	Host    string `json:"host"`
	Port    int    `json:"port"`
	Pin     T      `json:"pin"`
	Invite  T      `json:"invite"`
	Expires int64  `json:"expires"`
}

type Invitation invitation[Token]

func (i Invitation) wire() any {
	return invitation[string]{i.Version, i.Host, i.Port, string(i.Pin), string(i.Invite), i.Expires}
}

func (Invitation) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[invitation]") }

func (i Invitation) Valid() bool {
	ip, err := netip.ParseAddr(i.Host)
	return i.Version == 1 && err == nil && ip.Is4() && ip.IsPrivate() &&
		i.Port > 0 && i.Port <= 65535 && i.Pin.Valid() && i.Invite.Valid() &&
		i.Pin != i.Invite && i.Expires > 0
}

type claim[T ~string] struct {
	Credential T      `json:"credential"`
	Binding    T      `json:"binding"`
	Name       string `json:"name,omitempty"`
}

// Claim is the Gateway's answer to an invitation. Name is the Pixel's own
// name for the owner's confirmation screen: display only, chosen by the
// claimant, never proof of who claimed. Gateway 0.9 sends none.
type Claim claim[Token]

func (c Claim) wire() any {
	return claim[string]{string(c.Credential), string(c.Binding), c.Name}
}

func (c Claim) Valid() bool {
	return c.Credential.Valid() && c.Binding.Valid() && c.Credential != c.Binding && (c.Name == "" || DeviceName(c.Name))
}

// MaxNameRunes bounds a claimed Pixel name (client.GatewayNameMaxRunes).
const MaxNameRunes = 40

// DeviceName accepts the name a Pixel sends with its claim: 1-40 ASCII
// letters, digits, single inner spaces and -._'()+#, the same rule as the
// Pixel's pixelName. Plain ASCII encodes the same in Go and Kotlin, and no
// stacked marks, control or format characters can draw over or reorder
// the confirmation code beside it on the owner's screen.
func DeviceName(name string) bool {
	if name == "" || len(name) > MaxNameRunes ||
		strings.HasPrefix(name, " ") || strings.HasSuffix(name, " ") || strings.Contains(name, "  ") {
		return false
	}
	for i := 0; i < len(name); i++ {
		b := name[i]
		if !('a' <= b && b <= 'z' || 'A' <= b && b <= 'Z' || '0' <= b && b <= '9' || strings.IndexByte(" -._'()+#", b) >= 0) {
			return false
		}
	}
	return true
}

// Comparison is the 16-character code the Gateway shows after its claim
// and the owner confirms in the Link app. It identifies the claim; it is no
// credential and is never logged.
type Comparison string

func (Comparison) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[redacted]") }
func (Comparison) LogValue() slog.Value       { return slog.StringValue("[redacted]") }

// Confirmation is the claim's code for the Link that issued pin. The
// Gateway computes the same value from its own claim.
func (c Claim) Confirmation(pin Token) Comparison {
	sum := sha256.Sum256([]byte("Link Gateway v1\n" + pin + "\n" + c.Credential + "\n" + c.Binding))
	return Comparison(hex.EncodeToString(sum[:8]))
}

type poll[T ~string] struct {
	Binding T `json:"binding"`
}

type Poll poll[Token]

func (p Poll) wire() any {
	return poll[string]{string(p.Binding)}
}

func (p Poll) Valid() bool { return p.Binding.Valid() }

// The supervised trial's window is retired: a challenge carries the nonce
// and the routes Link sends through the Gateway, for every pairing, the
// charge limit only for a Gateway whose poll listed ReadsChargeLimit, a
// command only for one whose poll listed ReadsCommand, and management only
// for a non-legacy pairing whose poll listed ReadsManagement.
type challenge[T ~string] struct {
	Nonce       T           `json:"nonce"`
	Enabled     Routes      `json:"enabled"`
	ChargeLimit *int        `json:"chargeLimit,omitempty"`
	Command     *Command    `json:"command,omitempty"`
	Management  *Management `json:"management,omitempty"`
}

// Challenge is Link's answer to a poll. ChargeLimit is battery care's
// instruction (client.BatteryCare.ChargeLimit): stop charging at that
// percentage, 60 to 95 in steps of 5, or 100 for no limit. Link sets it
// only when the poll it answers listed ReadsChargeLimit in ReadsHeader:
// Gateway 0.13.4 and older decode a challenge strictly and would refuse
// one that carries it. Without it the Gateway keeps the limit it was last
// told, or its own default (on at 80%) when it was never told. Command is
// the remote command the Pixel should run (README, "Remote control"), only
// for a poll that listed ReadsCommand: Gateway 0.14.x and older would
// refuse it. Management, last, carries Pixel device management preferences
// (management.go), only for a non-legacy pairing whose poll listed
// ReadsManagement.
type Challenge challenge[Token]

func (c Challenge) wire() any {
	return challenge[string]{string(c.Nonce), c.Enabled, c.ChargeLimit, c.Command, c.Management}
}

func (c Challenge) Valid() bool {
	return c.Nonce.Valid() && (c.ChargeLimit == nil || ChargeLimitValid(*c.ChargeLimit)) && c.Command.valid() && c.Management.valid()
}

// ChargeLimitValid accepts a challenge's charge limit: a battery care level
// (60 to 95 in steps of 5) or client.ChargeLimitNone (100, no limit).
func ChargeLimitValid(n int) bool {
	return n == client.ChargeLimitNone || client.BatteryCareLimitValid(n)
}

// ReadsHeader is on the Gateway's poll request: the optional challenge
// fields this Gateway decodes, comma-separated, the mirror of AcceptsHeader.
// The syntax is AcceptsHeader's: tokens of 1-32 lowercase ASCII letters,
// digits and hyphens, spaces around them ignored; one header line. Anything
// else, a second line included, lists nothing, and never fails the poll.
// ReadsChargeLimit covers Challenge.ChargeLimit, ReadsCommand (command.go)
// Challenge.Command.
const (
	ReadsHeader      = "Link-Gateway-Reads"
	ReadsChargeLimit = "charge-limit"
)

// Reads returns the tokens of a request's ReadsHeader lines (as
// http.Header.Values gives them), or none when they break the syntax.
func Reads(lines []string) map[string]bool {
	if len(lines) != 1 {
		return nil
	}
	out := map[string]bool{}
	for _, token := range strings.Split(lines[0], ",") {
		token = strings.Trim(token, " \t")
		if !headerToken(token) {
			return nil
		}
		out[token] = true
	}
	return out
}

func headerToken(s string) bool {
	if s == "" || len(s) > 32 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !('a' <= c && c <= 'z' || '0' <= c && c <= '9' || c == '-') {
			return false
		}
	}
	return true
}

type report[T ~string] struct {
	Nonce       T                 `json:"nonce"`
	Selection   Selection         `json:"selection"`
	Network     Signal            `json:"network"`
	IncomingSIP Signal            `json:"incomingSip"`
	Audio       Signal            `json:"audio"` // Pre-call capability only. The Pixel verifies media per call.
	SMS         Signal            `json:"sms"`
	Observation *Observation      `json:"observation,omitempty"`
	Version     string            `json:"version,omitempty"`
	Clock       *Clock            `json:"clock,omitempty"`
	Call        *CallReport       `json:"call,omitempty"`
	Radio       *Radio            `json:"radio,omitempty"`
	Battery     *Battery          `json:"battery,omitempty"`
	Command     *CommandResult    `json:"command,omitempty"`
	Spam        *Spam             `json:"spam,omitempty"`
	Missed      *Missed           `json:"missed,omitempty"`
	Management  *ManagementReport `json:"management,omitempty"`
}

// Observation is optional, even with both switches on. No identity,
// battery serial, raw Android event or message data belongs here.
type Observation struct {
	Charge    string `json:"charge"`
	Percent   int    `json:"percent"`
	DeciC     int    `json:"deciC"`
	Exchanged bool   `json:"exchanged"`
	Saved     bool   `json:"saved"`
	Continued bool   `json:"continued"`
}

func (o *Observation) valid() bool {
	if o == nil {
		return true
	}
	switch o.Charge {
	case "charging", "full", "paused", "unplugged":
		return o.Percent >= 0 && o.Percent <= 100 && o.DeciC >= -500 && o.DeciC <= 1000
	}
	return false
}

// MaxClock bounds each of a report's clock durations: ten 365-day years.
const MaxClock = 315_360_000_000

// AcceptsHeader is on Link's 200 answer to a poll: the extra report fields
// this Link decodes, comma-separated. A Pixel sends each optional field only
// in the report that answers a challenge whose answer listed it, so an older
// Link, which would refuse the report, never gets one. AcceptsFlow covers
// CallReport.Flow, inside call: it means nothing without AcceptsCall.
// AcceptsCommand (command.go) covers Report.Command.
// AcceptsSpam covers Report.Spam, the suspected spam label of a ringing call.
// AcceptsMissed (missed.go) covers Report.Missed.
// AcceptsManagement (management.go) covers Report.Management.
const (
	AcceptsHeader  = "Link-Gateway-Accepts"
	AcceptsClock   = "clock"
	AcceptsCall    = "call"
	AcceptsFlow    = "flow"
	AcceptsRadio   = "radio"
	AcceptsBattery = "battery"
	AcceptsSpam    = "spam"
	AcceptsAll     = AcceptsClock + "," + AcceptsCall + "," + AcceptsFlow + "," + AcceptsRadio + "," + AcceptsBattery + "," + AcceptsCommand +
		"," + AcceptsSpam + "," + AcceptsMissed + "," + AcceptsManagement
)

// Bounds for per-call timing and audio gap/jitter diagnostics in CallReport.
const (
	MaxCallSeq    = 999_999
	MaxCallAgoMs  = 3_600_000  // 1 hour
	MaxCallMs     = 86_400_000 // 24 hours
	MaxAudioMs    = 600_000    // 10 minutes
	MaxAudioCount = 9_999_999
)

// CallDir is the direction of a call as the Pixel observed it.
type CallDir string

const (
	CallDirIn  CallDir = "in"
	CallDirOut CallDir = "out"
)

func (d CallDir) valid() bool { return d == CallDirIn || d == CallDirOut }

// CallEnd is the fixed outcome word of a call on the Pixel.
type CallEnd string

const (
	CallEndNormal      CallEnd = "normal"
	CallEndBusy        CallEnd = "busy"
	CallEndRejected    CallEnd = "rejected"
	CallEndNoAnswer    CallEnd = "no_answer"
	CallEndCancelled   CallEnd = "cancelled"
	CallEndForbidden   CallEnd = "forbidden"
	CallEndNotFound    CallEnd = "not_found"
	CallEndUnavailable CallEnd = "unavailable"
	CallEndNetwork     CallEnd = "network"
	CallEndInternal    CallEnd = "internal"
)

func (e CallEnd) valid() bool {
	switch e {
	case CallEndNormal, CallEndBusy, CallEndRejected, CallEndNoAnswer, CallEndCancelled,
		CallEndForbidden, CallEndNotFound, CallEndUnavailable, CallEndNetwork, CallEndInternal:
		return true
	}
	return false
}

// CallAudioReport holds numeric-only audio gap (> 40 ms) and jitter counters
// observed on the Pixel during one call: privileged tap downlink/uplink/write,
// app-process MediaBridge cadence/starvation, and SIP/RTP + FIFO counters.
type CallAudioReport struct {
	DownMaxMs     int64 `json:"dnMax"`
	DownOver40    int64 `json:"dn40"`
	DownJitterMs  int64 `json:"dnJit"`
	UpMaxMs       int64 `json:"upMax"`
	UpOver40      int64 `json:"up40"`
	UpJitterMs    int64 `json:"upJit"`
	WriteMaxMs    int64 `json:"wrMax"`
	WriteOver40   int64 `json:"wr40"`
	BridgeMaxMs   int64 `json:"brMax"`
	BridgeOver40  int64 `json:"br40"`
	BridgeJitter  int64 `json:"brJit"`
	BridgeStarved int64 `json:"brStv"`
	RTPJitterMs   int64 `json:"rtpJit"`
	RTPJitterMax  int64 `json:"rtpMax"`
	RTPLoss       int64 `json:"rtpLoss"`
	JBufMaxMs     int64 `json:"jbMax"`
	JBufEmpty     int64 `json:"jbEmpty"`
	RTTMs         int64 `json:"rtt"`
	FIFODrops     int64 `json:"fDrop"`
	FIFOUnderruns int64 `json:"fUnder"`
}

func (a *CallAudioReport) valid() bool {
	if a == nil {
		return true
	}
	inRange := func(v, limit int64) bool { return v >= 0 && v <= limit }
	return inRange(a.DownMaxMs, MaxAudioMs) && inRange(a.DownOver40, MaxAudioCount) && inRange(a.DownJitterMs, MaxAudioMs) &&
		inRange(a.UpMaxMs, MaxAudioMs) && inRange(a.UpOver40, MaxAudioCount) && inRange(a.UpJitterMs, MaxAudioMs) &&
		inRange(a.WriteMaxMs, MaxAudioMs) && inRange(a.WriteOver40, MaxAudioCount) &&
		inRange(a.BridgeMaxMs, MaxAudioMs) && inRange(a.BridgeOver40, MaxAudioCount) && inRange(a.BridgeJitter, MaxAudioMs) &&
		inRange(a.BridgeStarved, MaxAudioCount) &&
		inRange(a.RTPJitterMs, MaxAudioMs) && inRange(a.RTPJitterMax, MaxAudioMs) && inRange(a.RTPLoss, MaxAudioCount) &&
		inRange(a.JBufMaxMs, MaxAudioMs) && inRange(a.JBufEmpty, MaxAudioCount) && inRange(a.RTTMs, MaxAudioMs) &&
		inRange(a.FIFODrops, MaxAudioCount) && inRange(a.FIFOUnderruns, MaxAudioCount)
}

// CallFlowReport holds numeric-only counters of the two audio directions
// through the Pixel during one call: to Link (the mobile caller toward SIP)
// and to the phone (SIP toward the mobile caller). Under counts underruns
// while the call is active after two-way audio was verified, Drop dropped
// frames while it is active, MaxDepth the deepest queue in frames, and
// FirstGapMs the ms from two-way verification to that direction's first
// gap (0 for none). PeerLoss is the far end's reported RTP loss, GainCuts
// counts frames with gain reduction, GainPeak is the peak input magnitude
// and PumpMaxMs the longest interval between mixer requests. Sent only to a Link that lists AcceptsFlow.
type CallFlowReport struct {
	ToLinkUnder       int64 `json:"lkUnder"`
	ToPhoneUnder      int64 `json:"phUnder"`
	ToLinkDrop        int64 `json:"lkDrop"`
	ToPhoneDrop       int64 `json:"phDrop"`
	ToLinkMaxDepth    int64 `json:"lkDepth"`
	ToPhoneMaxDepth   int64 `json:"phDepth"`
	ToLinkFirstGapMs  int64 `json:"lkGap"`
	ToPhoneFirstGapMs int64 `json:"phGap"`
	PeerLoss          int64 `json:"peerLoss"`
	GainCuts          int64 `json:"gainCuts"`
	GainPeak          int64 `json:"gainPeak"`
	PumpMaxMs         int64 `json:"pumpMax"`
}

// valid checks every counter; a first gap lies within the call's duration.
func (f *CallFlowReport) valid(durationMs int64) bool {
	if f == nil {
		return true
	}
	inRange := func(v, limit int64) bool { return v >= 0 && v <= limit }
	return inRange(f.ToLinkUnder, MaxAudioCount) && inRange(f.ToPhoneUnder, MaxAudioCount) &&
		inRange(f.ToLinkDrop, MaxAudioCount) && inRange(f.ToPhoneDrop, MaxAudioCount) &&
		inRange(f.ToLinkMaxDepth, MaxAudioCount) && inRange(f.ToPhoneMaxDepth, MaxAudioCount) &&
		inRange(f.ToLinkFirstGapMs, durationMs) && inRange(f.ToPhoneFirstGapMs, durationMs) &&
		inRange(f.PeerLoss, MaxAudioCount) && inRange(f.GainCuts, MaxAudioCount) &&
		inRange(f.GainPeak, 32768) && inRange(f.PumpMaxMs, MaxAudioMs)
}

// CallReport is one completed call's privacy-safe timing and audio quality
// summary measured strictly on the Pixel's monotonic clocks (elapsedRealtime
// and uptimeMillis). Diagnostic only: it never changes eligibility or routing.
type CallReport struct {
	Seq         int64            `json:"seq"`
	Dir         CallDir          `json:"dir"`
	End         CallEnd          `json:"end"`
	EndedAgoMs  int64            `json:"agoMs"`
	DurationMs  int64            `json:"durMs"`
	AsleepMs    int64            `json:"sleepMs"`
	DialMs      *int64           `json:"dialMs,omitempty"`
	RingMs      *int64           `json:"ringMs,omitempty"`
	RingSleepMs *int64           `json:"rSleepMs,omitempty"`
	AnswerMs    *int64           `json:"ansMs,omitempty"`
	ActiveMs    *int64           `json:"actMs,omitempty"`
	MediaMs     *int64           `json:"medMs,omitempty"`
	TwoWayMs    *int64           `json:"twoWayMs,omitempty"`
	Audio       *CallAudioReport `json:"audio,omitempty"`
	Flow        *CallFlowReport  `json:"flow,omitempty"`
	Fault       string           `json:"fault,omitempty"`
}

// Valid checks the optional call summary for wire reports and saved timing.
func (c *CallReport) Valid() bool {
	if c == nil {
		return true
	}
	opt := func(v *int64, limit int64) bool { return v == nil || (*v >= 0 && *v <= limit) }
	return (c.Fault == "" || c.Fault == "audio" || c.Fault == "network") && c.Seq >= 1 && c.Seq <= MaxCallSeq && c.Dir.valid() && c.End.valid() &&
		c.EndedAgoMs >= 0 && c.EndedAgoMs <= MaxCallAgoMs &&
		c.DurationMs >= 0 && c.DurationMs <= MaxCallMs &&
		c.AsleepMs >= 0 && c.AsleepMs <= c.DurationMs &&
		opt(c.DialMs, c.DurationMs) && opt(c.RingMs, c.DurationMs) && opt(c.RingSleepMs, c.AsleepMs) &&
		opt(c.AnswerMs, c.DurationMs) && opt(c.ActiveMs, c.DurationMs) && opt(c.MediaMs, c.DurationMs) &&
		opt(c.TwoWayMs, c.DurationMs) && c.Audio.valid() && c.Flow.valid(c.DurationMs)
}

// Clock is the Pixel's own time since it started counting, in milliseconds:
// elapsed including deep sleep, awake without it, and how much of it the
// Pixel was off home Wi-Fi. Diagnostic only: it never changes eligibility.
type Clock struct {
	ElapsedMs int64 `json:"elapsedMs"`
	AwakeMs   int64 `json:"awakeMs"`
	OffWifiMs int64 `json:"offWifiMs"`
}

func (c *Clock) valid() bool {
	return c == nil || c.ElapsedMs >= 0 && c.ElapsedMs <= MaxClock &&
		c.AwakeMs >= 0 && c.AwakeMs <= c.ElapsedMs && c.OffWifiMs >= 0 && c.OffWifiMs <= c.ElapsedMs
}

// Radio is the selected subscription's mobile reception, sampled after the
// challenge like the other signals: fixed words and signal numbers only,
// never a cell, band, operator, location or any other identifier. The
// rules are the device API's (client.GatewayRadioValid). Display and the
// line watch only: it never changes eligibility.
type Radio struct {
	Service client.GatewayService `json:"service"`
	Level   int                   `json:"level"`
	RAT     client.GatewayRAT     `json:"rat"`
	RSRP    *int                  `json:"rsrp,omitempty"`
	RSRQ    *int                  `json:"rsrq,omitempty"`
	SINR    *int                  `json:"sinr,omitempty"`
	Roaming bool                  `json:"roaming"`
}

func (r *Radio) valid() bool {
	return r == nil || client.GatewayRadioValid(r.Service, r.Level, r.RAT, r.RSRP, r.RSRQ, r.SINR)
}

// Battery is the Pixel's battery health and charge limit, read after the
// challenge: Android's health word, its charge cycle count when it gives
// one, whether battery care limits the charge now, and the limit applied
// while it does (60 to 95 in steps of 5). Fixed words and numbers only.
// Display only: it never changes eligibility. The rules are the device
// API's (client.GatewayBatteryCareValid), with health and care required.
type Battery struct {
	Health client.GatewayBatteryHealth `json:"health"`
	Cycles *int                        `json:"cycles,omitempty"`
	Care   client.GatewayBatteryCare   `json:"care"`
	Limit  *int                        `json:"limit,omitempty"`
}

func (b *Battery) valid() bool {
	return b == nil || b.Health != "" && b.Care != "" && client.GatewayBatteryCareValid(b.Health, b.Cycles, b.Care, b.Limit)
}

// MediaReady goes over the paired connection only, never into reports or logs.
// Dialog is a digest of the SIP Call-ID (not the service's call ID).
const MediaPath = "/gateway/v1/media"
const MediaFeature = "media"

type MediaReady struct {
	Binding Token `json:"binding"`
	Dialog  Token `json:"dialog"`
}

func (MediaReady) Format(s fmt.State, _ rune) { fmt.Fprint(s, "[media]") }
func (MediaReady) LogValue() slog.Value       { return slog.StringValue("[media]") }
func (m MediaReady) Valid() bool {
	return m.Binding.Valid() && m.Dialog.Valid() && m.Binding != m.Dialog
}
func (m MediaReady) wire() any {
	return struct {
		Binding string `json:"binding"`
		Dialog  string `json:"dialog"`
	}{string(m.Binding), string(m.Dialog)}
}

func MediaDialog(id string) Token {
	if id == "" {
		return ""
	}
	d := sha256.Sum256([]byte(id))
	return Token(base64.RawURLEncoding.EncodeToString(d[:]))
}

// SIPCallIDLen is the length of the only Call-ID a Spam names: a UUID in
// its text form, which is what pjproject's Android GUID (Java's
// UUID.randomUUID().toString()) gives every INVITE the Gateway sends.
const SIPCallIDLen = 36

// SIPCallID accepts the Call-ID of a Spam: a lowercase UUID in its
// 36-character text form, 8-4-4-4-12 hex digits, any version. Nothing else:
// no host part, no upper case, no other length, so nothing about a caller
// can ride along.
func SIPCallID(s string) bool {
	if len(s) != SIPCallIDLen {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return false
			}
		default:
			if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
				return false
			}
		}
	}
	return true
}

// Spam says Google Phone labels a ringing incoming call as suspected spam
// (gateway/contract/README.md, "Suspected spam"). SIPCallID is the Call-ID of
// the INVITE the Gateway sent to Link for that cellular call: Link matches it
// with the Pixel route's inbound channel (docs/call-service-api.md 4.19). It
// carries nothing about the caller, is never logged or stored, and never
// changes eligibility, a route or a switch.
type Spam struct {
	SIPCallID string `json:"sipCallId"`
}

func (s *Spam) valid() bool { return s == nil || SIPCallID(s.SIPCallID) }

// LogValue and String keep the Call-ID out of logs and formatted errors.
func (Spam) LogValue() slog.Value { return slog.StringValue("[spam]") }
func (Spam) String() string       { return "[spam]" }

// Report is the Pixel's readiness for its latest challenge. Version is the
// Link Gateway app's own versionName: Gateway 0.9.4 sends it in every
// report, 0.9.3 and older none. Link shows it in the Link app
// (client.GatewayStatus.AppVersion). Display only, never evidence. Clock,
// call, radio, battery, command, spam, missed and management follow in that
// order, each only when Link's poll answer accepted it (AcceptsHeader). A
// report with spam has no call.
type Report report[Token]

func (r Report) wire() any {
	return report[string]{string(r.Nonce), r.Selection, r.Network, r.IncomingSIP, r.Audio, r.SMS, r.Observation, r.Version, r.Clock, r.Call, r.Radio, r.Battery, r.Command,
		r.Spam, r.Missed, r.Management}
}

func (r Report) Valid() bool {
	return r.Nonce.Valid() && r.Selection.valid() &&
		r.Network.valid() && r.IncomingSIP.valid() && r.Audio.valid() && r.SMS.valid() && r.Observation.valid() &&
		(r.Version == "" || client.GatewayAppVersion(r.Version)) && r.Clock.valid() && r.Call.Valid() && r.Radio.valid() && r.Battery.valid() &&
		r.Command.valid() && r.Spam.valid() && (r.Spam == nil || r.Call == nil) && r.Missed.valid() && r.Management.valid()
}

type Routes struct {
	Calls bool `json:"calls"`
	SMS   bool `json:"sms"`
}

func (Routes) Valid() bool { return true }
func (r Routes) wire() any { return r }

// Message limits the codec to concrete v1 values. Only the private wire
// representation substitutes plain strings for protected tokens.
type Message interface {
	Invitation | Claim | Poll | Challenge | Report | Routes | VoiceProfile |
		SMSCommand | SMSIncoming | SMSResult | Release | Download | Logs | MediaReady
	Valid() bool
	wire() any
}

var ErrInvalid = errors.New("invalid gateway message")

// Encode produces sensitive bytes for the private setup or HTTPS channel.
func Encode[T Message](msg T) ([]byte, error) {
	if !msg.Valid() {
		return nil, ErrInvalid
	}
	return json.Marshal(msg.wire())
}

// Decode accepts exactly the compact wire representation, so missing,
// duplicate, differently cased or additional fields cannot be ignored.
// Return neither partial values nor parser errors containing untrusted input.
func Decode[T Message](raw []byte) (T, error) {
	var zero, msg T
	limit := MaxBytes
	switch any(zero).(type) {
	case SMSIncoming, SMSCommand:
		limit = MaxSMSBytes
	case Logs:
		limit = MaxLogsBytes
	}
	if len(raw) > limit || json.Unmarshal(raw, &msg) != nil {
		return zero, ErrInvalid
	}
	if encoded, err := Encode(msg); err != nil || !bytes.Equal(encoded, raw) {
		return zero, ErrInvalid
	}
	return msg, nil
}
