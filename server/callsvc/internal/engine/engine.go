package engine

import (
	"context"
	"crypto/subtle"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/ratelimit"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
	"github.com/DigitalPals/link/server/sms"
)

// APIError maps an engine refusal directly to a contract ErrorResponse.
type APIError struct {
	Code       contract.ErrorCode
	Message    string
	Field      string
	RetryAfter int // seconds
}

func (e *APIError) Error() string { return fmt.Sprintf("%s: %s", e.Code, e.Message) }

func apiErr(code contract.ErrorCode, msg string) *APIError {
	return &APIError{Code: code, Message: msg}
}

func fieldAPIErr(code contract.ErrorCode, field, msg string) *APIError {
	return &APIError{Code: code, Field: field, Message: msg}
}

func retryAPIErr(code contract.ErrorCode, msg string, retryAfter time.Duration) *APIError {
	secs := int((retryAfter + time.Second - 1) / time.Second)
	if secs < 1 {
		secs = 1
	}
	return &APIError{Code: code, Message: msg, RetryAfter: secs}
}

// Config configures Engine timers, identity, and integration paths.
type Config struct {
	Mobile                  MobileVoice
	Version                 string
	ConsoleEnrollmentAtHome bool   // Require a home phone for console codes too.
	APIBaseURL              string // e.g. https://10.42.0.40:8443 (used for enroll_uri)
	SPKIPin                 string
	RingTimeout             time.Duration
	JoinTimeout             time.Duration
	OutboundJoinTimeout     time.Duration
	OutboundDialTimeout     time.Duration
	SMSProvider             sms.AttemptProvider
	SMSPollInterval         time.Duration
	// TrunkProbe checks the Pixel Gateway SIP registration for the line
	// watch; nil leaves trunk_unregistered unwatched.
	TrunkProbe TrunkProbe
	// Gateway tells the line watch about the paired Gateway's mobile
	// service; nil (no Gateway listener) leaves gateway_no_service unwatched.
	Gateway           GatewayService
	LineCheckInterval time.Duration // default contract.LineCheckInterval
	LineDownAfter     time.Duration // default contract.LineDownAfter
	LineRestoredAfter time.Duration // default contract.LineRestoredAfter
	Now               func() time.Time
	Elapsed           func() time.Duration // monotonic clock (default Linux CLOCK_BOOTTIME)
	OnHandsetQuality  func(*gateway.QualityRef, contract.Platform, contract.CallQuality)
	OnCallTiming      func(gateway.LinkCallTiming) // optional privacy-safe owner timing callback
	Logger            *slog.Logger

	// Recorder records calls for transcripts (transcripts.go); nil records
	// none. RecordingDir is where Asterisk keeps the recordings
	// (DefaultRecordingDir), read to serve the worker.
	Recorder     ari.Recorder
	RecordingDir string
	// TranscriptMinDuration, RecordingSettle and TranscriptSweepInterval
	// default to defaultTranscriptMinDuration, defaultRecordingSettle and
	// defaultTranscriptSweep.
	TranscriptMinDuration   time.Duration
	RecordingSettle         time.Duration
	TranscriptSweepInterval time.Duration

	// Assistant answers calls for the receptionist (assistant.go); nil (no
	// OpenAI key) leaves it unavailable, and calls go on as with it off.
	// Media makes its media channels; nil takes the ARI client when it can.
	Assistant Assistant
	Media     ari.MediaChannels
	// ContactName names the caller for the assistant's greeting when Link
	// knows the number; nil knows none.
	ContactName func(number string) string
	// Receptionist timing; zero takes the default. AssistantAnswerAfter
	// replaces answer_after_s (tests); AssistantPrepareAhead (3 s) is how
	// early the session is prepared; AssistantMaxDuration is the 5-minute
	// cap; PutThroughRingTimeout (20 s) how long a screened call rings;
	// AssistantFailTone (2 s) how long the caller hears the congestion tone
	// when the assistant stops working; AssistantLatestAnswer (23 s) the
	// one budget, counted from the call's arrival, for preparing the
	// session and making the media channel (assistant.go).
	// AssistantPrepareTimeout (5 s) bounds one prepare;
	// AssistantOutagePrepareTimeout (2 s) replaces it for
	// AssistantOutageWindow (2 min) after a failed prepare.
	AssistantAnswerAfter          time.Duration
	AssistantPrepareAhead         time.Duration
	AssistantMaxDuration          time.Duration
	PutThroughRingTimeout         time.Duration
	AssistantFailTone             time.Duration
	AssistantLatestAnswer         time.Duration
	AssistantPrepareTimeout       time.Duration
	AssistantOutagePrepareTimeout time.Duration
	AssistantOutageWindow         time.Duration

	// Setup-only health checks run for assistants implementing AssistantProbe.
	// Zero intervals take the defaults in openai_health.go.
	OpenAICheckInterval time.Duration
	OpenAIRetryInterval time.Duration
	OpenAIProbeTimeout  time.Duration

	// Transcription worker monitoring thresholds (worker_health.go). Zero
	// values take safe defaults (2m heartbeat timeout, 2m poll grace, 10m
	// unclaimed job overdue threshold).
	WorkerHeartbeatTimeout time.Duration
	WorkerPollGrace        time.Duration
	WorkerJobOverdueAfter  time.Duration

	// Restarts from the apps (activity.go): RestartCallService starts the
	// call service's graceful shutdown (systemd starts it again),
	// RestartDelay (default contract.RestartCallServiceDelay) after the
	// answer; RestartAsterisk asks Asterisk to restart gracefully. Nil
	// refuses that target.
	// AbortAsteriskRestart cancels a graceful Asterisk restart still waiting
	// for channels, so Asterisk takes calls again (`core abort shutdown`);
	// nil leaves such a restart waiting.
	RestartCallService   func()
	RestartAsterisk      func(context.Context) error
	AbortAsteriskRestart func(context.Context) error
	RestartDelay         time.Duration
	// GatewayVersion is the Link Gateway version the paired Pixel reports,
	// "" without one; nil records no gateway_updated.
	GatewayVersion func() string

	// WhatsApp connects link-callsvc to the private link-whatsapp service
	// over its Unix bridge socket (whatsapp.go). Nil leaves WhatsApp
	// unavailable without affecting calls, SMS or Gateway.
	WhatsApp             whatsapp.Bridge
	WhatsAppSuggest      whatsapp.Suggest // nil disables reply suggestions
	WhatsAppChangesWait  time.Duration    // default contract.WhatsAppBridgeMaxWaitMS ms
	WhatsAppBackoffBase  time.Duration    // default 1s
	WhatsAppBackoffMax   time.Duration    // default 30s
	WhatsAppUnlinkedPoll time.Duration    // default 5s
	WhatsAppLinkingPoll  time.Duration    // default 1s
}

func (c *Config) applyDefaults() {
	if c.Version == "" {
		c.Version = "0.1.0"
	}
	if c.RingTimeout <= 0 {
		c.RingTimeout = contract.RingTimeout
	}
	if c.JoinTimeout <= 0 {
		c.JoinTimeout = contract.JoinTimeout
	}
	if c.OutboundJoinTimeout <= 0 {
		c.OutboundJoinTimeout = contract.OutboundJoinTimeout
	}
	if c.OutboundDialTimeout <= 0 {
		c.OutboundDialTimeout = contract.OutboundDialTimeout
	}
	if c.SMSPollInterval <= 0 {
		c.SMSPollInterval = contract.SMSPollInterval
	}
	if c.LineCheckInterval <= 0 {
		c.LineCheckInterval = contract.LineCheckInterval
	}
	if c.LineDownAfter <= 0 {
		c.LineDownAfter = contract.LineDownAfter
	}
	if c.LineRestoredAfter <= 0 {
		c.LineRestoredAfter = contract.LineRestoredAfter
	}
	if c.Elapsed == nil {
		if c.Now == nil {
			c.Elapsed = gateway.BootTime
		} else {
			start := c.Now()
			c.Elapsed = func() time.Duration { return c.Now().Sub(start) }
		}
	}
	if c.Now == nil {
		c.Now = time.Now
	}
	if c.Logger == nil {
		c.Logger = slog.Default()
	}
	if c.RecordingDir == "" {
		c.RecordingDir = DefaultRecordingDir
	}
	if c.TranscriptMinDuration <= 0 {
		c.TranscriptMinDuration = defaultTranscriptMinDuration
	}
	if c.RecordingSettle <= 0 {
		c.RecordingSettle = defaultRecordingSettle
	}
	if c.TranscriptSweepInterval <= 0 {
		c.TranscriptSweepInterval = defaultTranscriptSweep
	}
	c.applyAssistantDefaults()
	c.applyAIHealthDefaults()
	c.applyWorkerHealthDefaults()
	c.applyWhatsAppDefaults()
}

// Engine owns device enrollment, call state transitions, ARI orchestration,
// push dispatch, rate limiting, and persistence.
type Engine struct {
	// Serialize expensive PIN checks without holding up calls or texts.
	pairingMu sync.Mutex

	cfg     Config
	store   *store.FileStore
	ari     ari.Client
	push    *push.Dispatcher
	sip     *sipconf.Writer
	sms     sms.AttemptProvider
	sse     *SSEHub
	limiter *ratelimit.Limiter
	log     *slog.Logger

	startedAt time.Time
	baseCtx   context.Context
	cancelCtx context.CancelFunc

	// smsSendSem serializes SMS sends and retries; smsJournalSem keeps an
	// SMS sync (poll and import) apart from a send's provider requests and
	// local recording. Both are channel semaphores so a waiter gives up
	// when its context ends.
	smsSendSem    chan struct{}
	smsJournalSem chan struct{}

	mu           sync.RWMutex
	state        *store.State
	ariConnected bool
	smsStatus    contract.SMSAvailability
	// smsStatusKnown: an SMS sync or send has had an answer from the SMS
	// provider since startup.
	smsStatusKnown     bool
	sipDirty           bool
	lastSMSSyncPersist time.Time
	timers             map[contract.CallID]*time.Timer
	qualityRefs        []qualityRef
	mediaGate          *mediaGate
	callTraces         map[contract.CallID]*callTrace
	wg                 sync.WaitGroup

	// Persistence (persist.go). dirty: domains changed since their last
	// encode; hotDirty: the memory-only tier (last seen, auth failures)
	// changed; pruneAt/nextPruneAt: the earliest expiry per domain and
	// overall.
	persist     *persister
	persistSeq  uint64
	dirty       store.Domain
	hotDirty    atomic.Bool
	pruneAt     [3]time.Time
	nextPruneAt time.Time

	// Line watch (line.go), under mu.
	line              map[contract.LineIssue]*lineWatch
	lineUnwatched     []contract.LineIssue // persisted down, no longer watched: cleared quietly at the next check
	trunkRegistered   bool
	trunkChecked      bool // a trunk check has answered since the start
	mobileLine        gateway.Line
	mobileWork        int
	mobileHangups     []hangupJob
	mobileSeen        map[string]time.Time
	trunkProbeFailing bool
	// batteryCare gets the stored battery care after each change
	// (OnBatteryCare), under mu.
	batteryCare func(contract.BatteryCare)

	// Transcripts (transcripts.go). transcripts holds the files (nil when
	// their directory can't be used) and transcriptIDs the calls that have
	// one, both under mu; jobSignal is closed and replaced when a job may
	// have become claimable; recordingDeletes feeds the recording deleter;
	// sweepNow asks the sweep goroutine for a sweep now (buffered 1).
	resultMu         sync.RWMutex // serializes transcript reads and edits with worker results, acquired before mu
	transcripts      *store.TranscriptFiles
	transcriptIDs    map[contract.CallID]bool
	historySearch    historySearchGate // POST /v1/history/search (history_search.go)
	jobSignal        chan struct{}
	recordingDeletes chan string
	sweepNow         chan struct{}

	// The receptionist's runs (assistant.go), by call, under mu.
	assistants map[contract.CallID]*assistantRun
	// assistantOutageUntil (wall clock, under mu) ends the window after a
	// failed prepare in which prepares get the short timeout
	// (assistantPrepareTimeoutLocked); zero when none is open. Memory only:
	// a restart starts without one, whatever the stored AI usage says.
	assistantOutageUntil time.Time
	// Periodic setup-only OpenAI health checks (openai_health.go).
	// openaiHealthSeq, openaiProbing, openaiProbeNow, openaiLastProbeCategory
	// and openaiLastDeferred are protected by mu.
	openaiHealthSeq         uint64
	openaiProbing           bool
	openaiProbeNow          bool
	openaiLastProbeCategory string
	openaiLastDeferred      bool
	openaiWake              chan struct{}
	openaiWatchOnce         sync.Once
	// Transcription worker liveness monitoring (worker_health.go), memory
	// only, under mu.
	workerHealth workerHealth
	// The live transcripts of calls the assistant answered
	// (live_transcript.go), by call, under mu; made on first use.
	live map[contract.CallID]*liveCall
	// A receptionist self-test runs (selftest.go), under mu.
	selfTesting bool
	selfTestT   selfTestTiming // zero: defaultSelfTestTiming
	// Link's test call through the Gateway (gatewaycheck.go), under mu,
	// the phones that asked for Gateway commands still open, oldest first
	// (at most maxGatewayRequesters), and the hook for finished ones.
	gwCheck       *gatewayCheck
	gwCheckT      gatewayCheckTiming // zero: defaultGatewayCheckTiming
	gwRequesters  []gatewayRequester
	gwCommandHook func(contract.GatewayCommand)
	// restarting is the target of an accepted restart from an app that is
	// not done yet, "" for none (activity.go), under mu. Calls and texts
	// from the phones are refused meanwhile.
	restarting contract.RestartTarget

	// Suspected spam (spam.go), memory only, under mu: the Pixel's inbound
	// calls with their SIP Call-IDs (pixelSeq numbers them by arrival), the
	// labels waiting for their call by Call-ID (with when they came), and
	// the timer that forgets both.
	pixelCalls  map[contract.CallID]*pixelCall
	pixelSeq    uint64
	spamWaiting map[string]time.Time
	spamPrune   *time.Timer

	// WhatsApp bridge client and fan-out loop (whatsapp.go).
	whatsapp    whatsapp.Bridge
	waWake      chan struct{}
	waWatchOnce sync.Once
	waSync      waLoopSync
}

// New initializes the Engine from persisted state and starts ready to serve.
func New(
	cfg Config,
	fs *store.FileStore,
	st *store.State,
	ariClient ari.Client,
	pushSenders []contract.PushSender,
	sipWriter *sipconf.Writer,
	pushOpts ...push.DispatcherOption,
) *Engine {
	cfg.applyDefaults()
	if cfg.Media == nil {
		if m, ok := ariClient.(ari.MediaChannels); ok {
			cfg.Media = m
		}
	}
	if cfg.Mobile != nil {
		cfg.TrunkProbe = cfg.Mobile
	}
	ctx, cancel := context.WithCancel(context.Background())

	smsStatus := contract.SMSAvailabilityUnconfigured
	if cfg.SMSProvider != nil {
		if toggle, ok := cfg.SMSProvider.(interface{ SMSEnabled() bool }); !ok || toggle.SMSEnabled() {
			smsStatus = contract.SMSAvailabilityUnavailable
		}
	}
	e := &Engine{
		cfg:        cfg,
		store:      fs,
		ari:        ariClient,
		sip:        sipWriter,
		sms:        cfg.SMSProvider,
		sse:        NewSSEHub(),
		limiter:    ratelimit.New(st.RateLimits),
		log:        cfg.Logger,
		startedAt:  cfg.Now().UTC().Truncate(time.Second),
		baseCtx:    ctx,
		cancelCtx:  cancel,
		state:      st,
		smsStatus:  smsStatus,
		timers:     make(map[contract.CallID]*time.Timer),
		callTraces: make(map[contract.CallID]*callTrace),
		assistants: make(map[contract.CallID]*assistantRun),

		mobileSeen:  make(map[string]time.Time),
		pixelCalls:  make(map[contract.CallID]*pixelCall),
		spamWaiting: make(map[string]time.Time),

		smsSendSem:    make(chan struct{}, 1),
		smsJournalSem: make(chan struct{}, 1),
		openaiWake:    make(chan struct{}, 1),
		whatsapp:      cfg.WhatsApp,
		waWake:        make(chan struct{}, 1),
	}
	if fs != nil {
		e.persist = newPersister(fs, cfg.Logger)
		if overlap := fs.LegacyColdOverlap(); overlap != 0 {
			cfg.Logger.Warn("state.json still carried cold records alongside split files; split files took precedence", "domains", overlap.String())
		}
		// Never the file's content: only what was done with it.
		if aside := fs.ActivityMovedAside(); aside.Failed {
			cfg.Logger.Error("activity log could not be read or moved aside; it starts empty and the next save replaces it", "reason", aside.Reason)
		} else if aside.Name != "" {
			cfg.Logger.Warn("activity log could not be read; moved aside and started empty", "reason", aside.Reason, "moved_to", aside.Name)
		}
	}

	opts := append([]push.DispatcherOption{
		push.WithClock(cfg.Now),
		push.WithLogger(cfg.Logger),
		push.WithTokenInvalidHandler(e.handlePushTokenInvalid),
		push.WithDeliveryObserver(e.onPushDelivery),
	}, pushOpts...)
	e.push = push.NewDispatcher(pushSenders, opts...)

	// Sync mobile_endpoints.conf on startup so Asterisk matches persisted devices.
	e.mu.Lock()
	for _, d := range e.state.Devices {
		d.TrackSeen()
	}
	e.backfillHistoryLocked()
	e.initTranscriptsLocked()
	e.restoreSMSLocked()
	e.initLineLocked()
	e.pruneAllLocked(e.now())
	_ = e.syncSIPConfigLocked()
	e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityServerStarted, Version: cfg.Version})
	_ = e.persistLocked("New", store.AllDomains)
	e.mu.Unlock()

	if e.persist != nil {
		e.wg.Add(1)
		go e.runMemoryFlush()
	}
	e.startTranscriptWork()
	if cfg.GatewayVersion != nil {
		e.wg.Add(1)
		go e.watchGatewayVersion()
	}
	if cfg.Mobile != nil {
		e.wg.Add(1)
		go e.watchMobile()
	}
	return e
}

// Close cancels background timers/goroutines, closes open SSE streams, and
// waits for background work to stop.
func (e *Engine) Close() {
	e.cancelCtx()
	e.sse.CloseAll()
	e.mu.Lock()
	for id, t := range e.timers {
		t.Stop()
		delete(e.timers, id)
	}
	e.stopSpamLocked()
	if e.mediaGate != nil {
		e.mediaGate.timer.Stop()
	}
	e.mu.Unlock()
	// Stop background workers (SMS poller, line watch) before waiting on the
	// push dispatcher so no worker calls push.Enqueue concurrently with Wait.
	e.wg.Wait()
	e.push.Wait()
	// Write the memory-only tier and drain the background writer.
	e.Flush()
	if e.persist != nil {
		e.persist.close()
	}
}

// SSE returns the server-sent event hub.
func (e *Engine) SSE() *SSEHub { return e.sse }

// PushWait blocks until all currently queued pushes finish (for tests/shutdown).
func (e *Engine) PushWait() { e.push.Wait() }

func (e *Engine) now() time.Time { return e.cfg.Now().UTC() }

func (e *Engine) nowSec() time.Time { return e.cfg.Now().UTC().Truncate(time.Second) }

func ceilSec(t time.Time) time.Time {
	t = t.UTC()
	trunc := t.Truncate(time.Second)
	if t.After(trunc) {
		return trunc.Add(time.Second)
	}
	return trunc
}

// ---------------------------------------------------------------------------
// Auth & health

// AuthenticateDevice validates a Bearer API token and checks rate limits and
// device status. Valid 256-bit tokens always succeed even if another client
// behind the same source IP (e.g. Tailscale subnet router SNAT) hit the
// failure limit; missing tokens return 401 without burning the source bucket.
func (e *Engine) AuthenticateDevice(sourceIP, rawToken string) (*store.Device, *APIError) {
	if rawToken == "" {
		return nil, apiErr(contract.ErrUnauthorized, "missing bearer device token")
	}

	now := e.now()
	bucket := "auth:" + sourceIP

	if !contract.ValidAPITokenFormat(rawToken) {
		return nil, e.recordAuthFailure(bucket, now)
	}

	// Hash the presented token once outside e.mu, then compare in constant time.
	presentedHash := contract.HashSecret(rawToken)

	// A read lock: the last seen time is recorded atomically (MarkSeen)
	// and written with the next save, never with a disk write here.
	e.mu.RLock()
	var matched *store.Device
	for _, d := range e.state.Devices {
		if d.Revoked {
			continue
		}
		if len(d.APITokenHash) == len(presentedHash) &&
			subtle.ConstantTimeCompare([]byte(presentedHash), []byte(d.APITokenHash)) == 1 {
			matched = d
			break
		}
	}
	if matched == nil {
		e.mu.RUnlock()
		return nil, e.recordAuthFailure(bucket, now)
	}
	if !matched.Enabled {
		e.mu.RUnlock()
		return nil, apiErr(contract.ErrDeviceDisabled, "this device is disabled")
	}
	if !matched.SeenTracked() {
		// A device added to the state after New: start tracking it under
		// the write lock, then authenticate again.
		e.mu.RUnlock()
		e.mu.Lock()
		matched.TrackSeen()
		e.mu.Unlock()
		return e.AuthenticateDevice(sourceIP, rawToken)
	}
	t := now.Truncate(time.Second)
	prev := matched.MarkSeen(t)
	cp := *matched
	e.mu.RUnlock()

	if prev == 0 || t.Unix()-prev >= int64(time.Minute/time.Second) {
		e.hotDirty.Store(true)
	}
	cp.LastSeenAt = &t
	return &cp, nil
}

// authBucketPrefix and maxAuthBuckets bound the authentication failure
// buckets (one per source address), so a flood from rotating addresses can
// neither grow memory without bound nor stall e.mu.
const (
	authBucketPrefix = "auth:"
	maxAuthBuckets   = 1024
)

// recordAuthFailure counts an authentication failure for the source. The
// bucket stays in memory (the limiter has its own lock, no e.mu) and is
// saved with the next state write or the periodic flush.
func (e *Engine) recordAuthFailure(bucket string, now time.Time) *APIError {
	e.mu.RLock()
	lim := e.limiter
	e.mu.RUnlock()
	// If already saturated, reject with 429 without recording again.
	if ok, retry := lim.AllowCapped(bucket, contract.AuthFailuresPerSource, now, authBucketPrefix, maxAuthBuckets); !ok {
		return retryAPIErr(contract.ErrRateLimited, "too many authentication failures; retry later", retry)
	}
	e.hotDirty.Store(true)
	if ok, retry := lim.Check(bucket, contract.AuthFailuresPerSource, now); !ok {
		return retryAPIErr(contract.ErrRateLimited, "too many authentication failures; retry later", retry)
	}
	return apiErr(contract.ErrUnauthorized, "invalid or revoked device token")
}

// AdminHealth returns detailed local health status.
func (e *Engine) AdminHealth() contract.AdminHealthResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()

	enabled := 0
	pushReady := 0
	for _, d := range e.state.Devices {
		if d.Revoked || !d.Enabled {
			continue
		}
		enabled++
		if e.pushReadyLocked(d) {
			pushReady++
		}
	}
	active := 0
	for _, c := range e.state.Calls {
		if c.State.Active() {
			active++
		}
	}
	writable := e.store == nil || e.store.Writable()
	status := "ok"
	if !e.ariConnected || !writable || pushReady < enabled {
		status = "degraded"
	}
	return contract.AdminHealthResponse{
		Status:          status,
		Version:         e.cfg.Version,
		StartedAt:       e.startedAt,
		ARIConnected:    e.ariConnected,
		StateWritable:   writable,
		EnabledDevices:  enabled,
		PushReady:       pushReady,
		ActiveCalls:     active,
		SMSStatus:       e.smsStatus,
		TrunkRegistered: e.trunkRegistered,
		LineIssues:      e.lineIssuesDownLocked(),
	}
}

// ---------------------------------------------------------------------------
// Enrollment & device lifecycle

// CreateEnrollmentCode creates a one-time hashed enrollment code (admin API).
func (e *Engine) CreateEnrollmentCode(req contract.CreateEnrollmentCodeRequest) (contract.CreateEnrollmentCodeResponse, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.CreateEnrollmentCodeResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}
	ttl := contract.EnrollmentCodeTTL
	if req.TTLSeconds > 0 {
		ttl = time.Duration(req.TTLSeconds) * time.Second
	}

	now := e.nowSec()
	rawCode := contract.NewEnrollmentCode()
	expiresAt := now.Add(ttl)

	uri, err := contract.BuildEnrollURI(contract.EnrollInfo{
		APIBaseURL: e.cfg.APIBaseURL,
		Code:       rawCode,
		SPKIPin:    e.cfg.SPKIPin,
	})
	if err != nil {
		return contract.CreateEnrollmentCodeResponse{}, apiErr(contract.ErrInternal, "failed to build enrollment uri")
	}

	e.mu.Lock()
	e.pruneLocked(now)
	e.state.EnrollmentCodes = append(e.state.EnrollmentCodes, &store.EnrollmentCode{
		CodeHash:   contract.HashSecret(rawCode),
		DeviceName: req.DeviceName,
		CreatedAt:  now,
		ExpiresAt:  expiresAt,
	})
	if err := e.persistLocked("CreateEnrollmentCode", store.DomainState); err != nil {
		e.mu.Unlock()
		return contract.CreateEnrollmentCodeResponse{}, apiErr(contract.ErrInternal, "failed to save state")
	}
	e.mu.Unlock()

	e.log.Info("enrollment code created", "expires_at", expiresAt)
	return contract.CreateEnrollmentCodeResponse{
		Code:      contract.FormatEnrollmentCode(rawCode),
		EnrollURI: uri,
		ExpiresAt: expiresAt,
	}, nil
}

// Enroll consumes a one-time code and creates an enrolled device, for a
// request that isn't known to come from the home LAN. Only legacy console
// codes can be used without proof of a home source (EnrollFrom).
func (e *Engine) Enroll(ctx context.Context, sourceIP string, req contract.EnrollRequest) (contract.EnrollResponse, *APIError) {
	return e.EnrollFrom(ctx, sourceIP, false, req)
}

// EnrollFrom consumes a one-time code and creates an enrolled device. home
// says whether the request comes from a phone on the home LAN, judged by
// the device API's not-home list (false while it isn't configured). Console
// codes on configured LANs and all app codes require a home source. App
// codes also require an enabled issuer and no pairing PIN. Every
// enrollment tells the other enabled phones (phone_added).
func (e *Engine) EnrollFrom(ctx context.Context, sourceIP string, home bool, req contract.EnrollRequest) (contract.EnrollResponse, *APIError) {
	now := e.now()
	enrollChecks := []ratelimit.CheckSpec{
		{Bucket: "enroll:global", Limits: contract.EnrollFailuresGlobal},
		{Bucket: "enroll:src:" + sourceIP, Limits: contract.EnrollFailuresPerSource},
	}

	// Refuse immediately if global or per-source enroll failure limits are hit,
	// even if the code is valid, so guessing cannot race legitimate enrollment.
	if ok, retry := e.limiter.CheckMulti(enrollChecks, now); !ok {
		return contract.EnrollResponse{}, retryAPIErr(contract.ErrRateLimited, "too many failed enrollment attempts; retry later", retry)
	}

	normCode, codeOK := contract.NormalizeEnrollmentCode(req.Code)
	if !codeOK {
		e.mu.Lock()
		e.recordEnrollFailureLocked(sourceIP, now)
		e.mu.Unlock()
		return contract.EnrollResponse{}, apiErr(contract.ErrEnrollmentCodeInvalid, "enrollment code is invalid, used, or expired")
	}

	// Atomically look up and consume the code on first presentation, whatever
	// happens next.
	e.mu.Lock()
	e.pruneLocked(now)
	codeIdx := -1
	for i, ec := range e.state.EnrollmentCodes {
		if contract.SecretMatches(normCode, ec.CodeHash) {
			codeIdx = i
			break
		}
	}
	if codeIdx < 0 {
		e.recordEnrollFailureLocked(sourceIP, now)
		e.mu.Unlock()
		return contract.EnrollResponse{}, apiErr(contract.ErrEnrollmentCodeInvalid, "enrollment code is invalid, used, or expired")
	}
	matched := e.state.EnrollmentCodes[codeIdx]
	e.state.EnrollmentCodes = append(e.state.EnrollmentCodes[:codeIdx], e.state.EnrollmentCodes[codeIdx+1:]...)

	requiresHome := matched.Issuer != "" || e.cfg.ConsoleEnrollmentAtHome
	if !now.Before(matched.ExpiresAt) || requiresHome && !home ||
		matched.Issuer != "" && (e.state.Pairing.HasPIN() || !e.issuerActiveLocked(matched.Issuer)) {
		// The code is used up: on disk before the answer, so a crash can't
		// bring back a code refused away from home. A failed write is
		// logged and retried with the next save; the answer is the same.
		e.countEnrollFailureLocked(sourceIP, now)
		_ = e.persistLocked("Enroll refused", store.DomainState)
		e.mu.Unlock()
		if matched.Issuer != "" && !home {
			e.log.Info("app enrollment code refused away from home")
		}
		return contract.EnrollResponse{}, apiErr(contract.ErrEnrollmentCodeInvalid, "enrollment code is invalid, used, or expired")
	}
	// Persist code consumption immediately even if subsequent validation fails.
	if err := e.persistLocked("Enroll", store.DomainState); err != nil {
		e.mu.Unlock()
		return contract.EnrollResponse{}, apiErr(contract.ErrInternal, "failed to persist state")
	}

	// Validate the rest of the request (platform, device_name, app_version, push).
	if fe := req.Validate(); fe != nil {
		e.mu.Unlock()
		return contract.EnrollResponse{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}

	return e.addPhoneLocked(ctx, req, matched.Issuer, now, nil)
}

// addPhoneLocked finishes both kinds of enrollment and releases e.mu.
// A first PIN and the first device become durable in the same write.
func (e *Engine) addPhoneLocked(ctx context.Context, req contract.EnrollRequest, issuer contract.DeviceID, now time.Time, firstPIN *store.Pairing) (contract.EnrollResponse, *APIError) {
	if e.enabledDeviceCountLocked() >= contract.MaxEnabledDevices {
		e.mu.Unlock()
		return contract.EnrollResponse{}, apiErr(contract.ErrDeviceLimit, "maximum number of enabled devices reached")
	}

	devID := contract.NewDeviceID()
	apiToken := contract.NewAPIToken()
	sipPassword := contract.NewSIPPassword()
	pushKey := contract.NewPushKey()
	sipUser := contract.SIPUsername(devID)
	createdAt := now.Truncate(time.Second)

	dev := &store.Device{
		ID:           devID,
		Name:         req.DeviceName,
		Platform:     req.Platform,
		Enabled:      true,
		AppVersion:   req.AppVersion,
		CreatedAt:    createdAt,
		APITokenHash: contract.HashSecret(apiToken),
		SIPMD5Cred:   sipconf.ComputeMD5Cred(sipUser, contract.SIPRealm, sipPassword),
		PushKey:      pushKey,
	}
	dev.TrackSeen()
	if req.Push != nil {
		// The request's own app_version counts; Push.AppVersion is ignored.
		dev.Push = storedPushRegistration(*req.Push, createdAt)
	}

	e.state.Devices[devID] = dev
	if err := e.syncSIPConfigLocked(); err != nil {
		delete(e.state.Devices, devID)
		e.mu.Unlock()
		e.log.Error("failed to write SIP endpoints on enroll", "device_id", devID, "error", err)
		return contract.EnrollResponse{}, apiErr(contract.ErrInternal, "failed to configure SIP endpoint")
	}
	previous := e.state.Pairing
	e.state.Pairing.SetupUntil = time.Time{}
	if firstPIN != nil {
		e.state.Pairing = *firstPIN
	}
	if err := e.persistLocked("Enroll", store.DomainState); err != nil {
		e.state.Pairing = previous
		delete(e.state.Devices, devID)
		_ = e.syncSIPConfigLocked()
		e.mu.Unlock()
		return contract.EnrollResponse{}, apiErr(contract.ErrInternal, "failed to persist device")
	}
	view := dev.View()
	ariConnected := e.ariConnected
	added := e.phoneNoticeTargetsLocked(devID, nil)
	e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneAdded, Phone: dev.Name, By: e.deviceNameLocked(issuer)})
	e.saveAsyncLocked("Enroll", store.DomainActivity)
	var fx postEffects
	if e.joinAssistantCallsLocked(devID, &fx) {
		e.saveAsyncLocked("Enroll", store.DomainState)
	}
	e.mu.Unlock()

	if ariConnected {
		e.reloadPJSIP(ctx)
	}
	e.runEffects(ctx, fx)

	e.log.Info("device enrolled", "device_id", devID, "platform", req.Platform, "push_registered", view.Push.Registered,
		"app_code", issuer != "")
	e.sendPhoneNotice(devID, contract.ServerChangePhoneAdded, added, now)
	return contract.EnrollResponse{
		Device: view,
		Credentials: contract.DeviceCredentials{
			APIToken:    apiToken,
			SIPPassword: sipPassword,
			PushKey:     pushKey,
		},
		SIP: contract.SIPAccount{
			Username:   sipUser,
			Realm:      contract.SIPRealm,
			Port:       contract.SIPPort,
			Transports: []string{"tcp", "udp"},
		},
	}, nil
}

func (e *Engine) recordEnrollFailureLocked(sourceIP string, now time.Time) {
	e.countEnrollFailureLocked(sourceIP, now)
	e.saveAsyncLocked("recordEnrollFailureLocked", store.DomainState)
}

// countEnrollFailureLocked counts a failed enrollment attempt against the
// global and per-source limits; the caller saves.
func (e *Engine) countEnrollFailureLocked(sourceIP string, now time.Time) {
	e.limiter.Record("enroll:global", contract.EnrollFailuresGlobal, now)
	e.limiter.Record("enroll:src:"+sourceIP, contract.EnrollFailuresPerSource, now)
}

// GetDevice returns the DeviceView for deviceID.
func (e *Engine) GetDevice(deviceID contract.DeviceID) (contract.DeviceView, *APIError) {
	e.mu.RLock()
	defer e.mu.RUnlock()
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked {
		return contract.DeviceView{}, apiErr(contract.ErrNotFound, "device not found")
	}
	return d.View(), nil
}

// RegisterPush replaces a device's push registration (and its app_version
// when the request carries one).
func (e *Engine) RegisterPush(deviceID contract.DeviceID, req contract.PushRegistration) (contract.DeviceView, *APIError) {
	e.mu.Lock()
	defer e.mu.Unlock()

	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked {
		return contract.DeviceView{}, apiErr(contract.ErrUnauthorized, "device not found")
	}
	if fe := req.Validate(d.Platform); fe != nil {
		return contract.DeviceView{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}

	sameRegistration := d.Push.Registered && d.Push.Provider == req.Provider && d.Push.Token == req.Token &&
		d.Push.Environment == req.Environment && d.Push.AlertToken == req.AlertToken &&
		d.Push.WhatsAppAlerts == req.WhatsAppAlerts
	sameVersion := req.AppVersion == "" || req.AppVersion == d.AppVersion
	// Unchanged registration is a no-op.
	if sameRegistration && sameVersion {
		return d.View(), nil
	}

	prevPush, prevVersion := d.Push, d.AppVersion
	if !sameRegistration {
		d.Push = storedPushRegistration(req, e.nowSec())
	}
	if !sameVersion {
		d.AppVersion = req.AppVersion
	}
	if err := e.persistLocked("RegisterPush", store.DomainState); err != nil {
		d.Push, d.AppVersion = prevPush, prevVersion
		return contract.DeviceView{}, apiErr(contract.ErrInternal, "failed to persist push registration")
	}
	if !sameRegistration {
		e.log.Info("device push registered", "device_id", deviceID, "provider", req.Provider,
			"alert", req.AlertToken != "", "whatsapp_alerts", req.WhatsAppAlerts)
	}
	if !sameVersion {
		e.log.Info("device app version updated", "device_id", deviceID, "app_version", req.AppVersion)
	}
	return d.View(), nil
}

// storedPushRegistration is the stored form of a validated registration.
func storedPushRegistration(req contract.PushRegistration, at time.Time) store.StoredPushRegistration {
	t := at
	return store.StoredPushRegistration{
		Registered:     true,
		Provider:       req.Provider,
		Token:          req.Token,
		Environment:    req.Environment,
		AlertToken:     req.AlertToken,
		WhatsAppAlerts: req.WhatsAppAlerts,
		UpdatedAt:      &t,
	}
}

// RotateCredentials rotates API token and/or SIP password independently.
func (e *Engine) RotateCredentials(ctx context.Context, deviceID contract.DeviceID, req contract.RotateRequest) (contract.RotateResponse, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.RotateResponse{}, fieldAPIErr(fe.Code, fe.Field, "at least one credential must be selected")
	}

	e.mu.Lock()
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked {
		e.mu.Unlock()
		return contract.RotateResponse{}, apiErr(contract.ErrUnauthorized, "device not found")
	}

	var creds contract.DeviceCredentials
	origTokenHash := d.APITokenHash
	origSIPCred := d.SIPMD5Cred
	origPushKey := d.PushKey

	if req.APIToken {
		tok := contract.NewAPIToken()
		d.APITokenHash = contract.HashSecret(tok)
		creds.APIToken = tok
	}
	if req.PushKey {
		k := contract.NewPushKey()
		d.PushKey = k
		creds.PushKey = k
	}
	if req.SIPPassword {
		pw := contract.NewSIPPassword()
		d.SIPMD5Cred = sipconf.ComputeMD5Cred(contract.SIPUsername(deviceID), contract.SIPRealm, pw)
		creds.SIPPassword = pw
		if err := e.syncSIPConfigLocked(); err != nil {
			d.APITokenHash = origTokenHash
			d.SIPMD5Cred = origSIPCred
			d.PushKey = origPushKey
			e.mu.Unlock()
			return contract.RotateResponse{}, apiErr(contract.ErrInternal, "failed to update SIP endpoint")
		}
	}
	if err := e.persistLocked("RotateCredentials", store.DomainState); err != nil {
		d.APITokenHash = origTokenHash
		d.SIPMD5Cred = origSIPCred
		d.PushKey = origPushKey
		if req.SIPPassword {
			_ = e.syncSIPConfigLocked()
		}
		e.mu.Unlock()
		return contract.RotateResponse{}, apiErr(contract.ErrInternal, "failed to persist rotated credentials")
	}
	ariConnected := e.ariConnected
	e.mu.Unlock()

	if req.SIPPassword && ariConnected {
		e.reloadPJSIP(ctx)
	}

	e.log.Info("device credentials rotated", "device_id", deviceID, "api_token", req.APIToken, "sip_password", req.SIPPassword, "push_key", req.PushKey)
	return contract.RotateResponse{Credentials: creds}, nil
}

// ListDevices returns all non-revoked devices for the admin API.
func (e *Engine) ListDevices() contract.AdminDevicesResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()

	out := make([]contract.DeviceView, 0, len(e.state.Devices))
	for _, d := range e.state.Devices {
		if d.Revoked {
			continue
		}
		out = append(out, d.View())
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].CreatedAt.Equal(out[j].CreatedAt) {
			return out[i].DeviceID < out[j].DeviceID
		}
		return out[i].CreatedAt.Before(out[j].CreatedAt)
	})
	return contract.AdminDevicesResponse{Devices: out}
}

// AdminUpdateDevice enables, disables, or renames a device.
func (e *Engine) AdminUpdateDevice(ctx context.Context, deviceID contract.DeviceID, req contract.AdminUpdateDeviceRequest) (contract.DeviceView, *APIError) {
	if fe := req.Validate(); fe != nil {
		return contract.DeviceView{}, fieldAPIErr(fe.Code, fe.Field, "invalid "+fe.Field)
	}

	e.mu.Lock()
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked {
		e.mu.Unlock()
		return contract.DeviceView{}, apiErr(contract.ErrNotFound, "device not found")
	}
	oldName, wasEnabled := d.Name, d.Enabled
	upd, apiErr := e.updateDeviceLocked(d, req.Enabled, req.Name, "AdminUpdateDevice")
	if apiErr != nil {
		e.mu.Unlock()
		return contract.DeviceView{}, apiErr
	}
	if upd.changed {
		e.recordPhoneUpdateLocked("", oldName, wasEnabled, d)
	}
	view := d.View()
	ariConnected := e.ariConnected
	e.mu.Unlock()

	e.finishDeviceUpdate(ctx, deviceID, view, upd, ariConnected)
	e.log.Info("device updated by admin", "device_id", deviceID, "enabled", view.Enabled)
	return view, nil
}

// deviceUpdate is what updateDeviceLocked changed, for finishDeviceUpdate.
type deviceUpdate struct {
	changed    bool // the name or the switch changed
	sipChanged bool // the switch changed: the SIP endpoints were rewritten
	effects    postEffects
}

// updateDeviceLocked sets the switch and the name of d under e.mu, for the
// admin and the apps alike: the device limit (enabling past it is
// device_limit_reached), the SIP endpoints, a synchronous save undone when
// it fails, and, for a phone that was disabled, the end of its ringing and
// of the codes it made in an app. It saves nothing when nothing changes.
func (e *Engine) updateDeviceLocked(d *store.Device, enabled *bool, name *string, op string) (deviceUpdate, *APIError) {
	wasEnabled := d.Enabled
	origName := d.Name
	if enabled != nil && *enabled && !d.Enabled && e.enabledDeviceCountLocked() >= contract.MaxEnabledDevices {
		return deviceUpdate{}, apiErr(contract.ErrDeviceLimit, "maximum number of enabled devices reached")
	}
	if enabled != nil {
		d.Enabled = *enabled
	}
	if name != nil {
		d.Name = *name
	}
	upd := deviceUpdate{changed: d.Enabled != wasEnabled || d.Name != origName, sipChanged: d.Enabled != wasEnabled}
	if !upd.changed {
		return upd, nil
	}
	if upd.sipChanged {
		if err := e.syncSIPConfigLocked(); err != nil {
			d.Enabled = wasEnabled
			d.Name = origName
			return deviceUpdate{}, apiErr(contract.ErrInternal, "failed to update SIP endpoint")
		}
	}
	prevCodes := slices.Clone(e.state.EnrollmentCodes)
	if wasEnabled && !d.Enabled {
		e.dropAppCodesLocked(d.ID)
	}
	if err := e.persistLocked(op, store.DomainState); err != nil {
		d.Enabled = wasEnabled
		d.Name = origName
		e.state.EnrollmentCodes = prevCodes
		if upd.sipChanged {
			_ = e.syncSIPConfigLocked()
		}
		return deviceUpdate{}, apiErr(contract.ErrInternal, "failed to persist device update")
	}
	if wasEnabled && !d.Enabled {
		e.removeDeviceFromRingingLocked(d.ID, &upd.effects)
		e.saveAsyncLocked(op, store.DomainState)
	}
	if !wasEnabled && d.Enabled && e.joinAssistantCallsLocked(d.ID, &upd.effects) {
		e.saveAsyncLocked(op, store.DomainState)
	}
	return upd, nil
}

// finishDeviceUpdate runs the rest of a device update after e.mu: the
// PJSIP reload, the device event to the phone's own streams and the
// ringing cleanup.
func (e *Engine) finishDeviceUpdate(ctx context.Context, deviceID contract.DeviceID, view contract.DeviceView, upd deviceUpdate, ariConnected bool) {
	if upd.sipChanged && ariConnected {
		e.reloadPJSIP(ctx)
	}
	e.sse.Publish(deviceID, contract.EventDevice, view)
	e.runEffects(ctx, upd.effects)
}

// RevokeDevice revokes a device immediately (called by self-delete or admin).
func (e *Engine) RevokeDevice(ctx context.Context, deviceID contract.DeviceID, isAdmin bool) *APIError {
	e.mu.Lock()
	d := e.state.Devices[deviceID]
	if d == nil {
		e.mu.Unlock()
		return apiErr(contract.ErrNotFound, "device not found")
	}
	if d.Revoked {
		e.mu.Unlock()
		if isAdmin {
			return nil // idempotent on admin revoke
		}
		return apiErr(contract.ErrUnauthorized, "device already revoked")
	}
	fx := e.revokeDeviceLocked(d)
	by := d.Name // removed itself
	if isAdmin {
		by = ""
	}
	e.recordActivityLocked(contract.ActivityEvent{Kind: contract.ActivityPhoneRemoved, Phone: d.Name, By: by})
	e.saveAsyncLocked("RevokeDevice", store.DomainActivity)
	ariConnected := e.ariConnected
	e.mu.Unlock()

	e.finishRevoke(ctx, deviceID, ariConnected, fx)
	return nil
}

// revokeDeviceLocked revokes d under e.mu: its credentials and push
// registration go, its SIP endpoint is removed, its ringing and its own
// call end, and so do the codes it made in an app.
func (e *Engine) revokeDeviceLocked(d *store.Device) postEffects {
	d.Revoked = true
	d.Enabled = false
	d.APITokenHash = ""
	d.SIPMD5Cred = ""
	d.PushKey = ""
	d.Push = store.StoredPushRegistration{}
	e.dropAppCodesLocked(d.ID)

	_ = e.syncSIPConfigLocked()

	var effects postEffects
	e.removeDeviceFromRingingLocked(d.ID, &effects)
	e.endOwnedCallOnRevokeLocked(d.ID, &effects)
	// A synchronous barrier: once revoked, a restart must not bring the
	// device back. A failed write is not rolled back (that would revive a
	// credential the owner wants dead); the revocation holds in memory and
	// the write is retried with the next save or the periodic flush.
	_ = e.persistLocked("RevokeDevice", store.DomainState)
	return effects
}

// finishRevoke runs the rest of a revocation after e.mu: the event stream
// closes, PJSIP reloads and the call cleanup runs.
func (e *Engine) finishRevoke(ctx context.Context, deviceID contract.DeviceID, ariConnected bool, effects postEffects) {
	e.sse.DisconnectDevice(deviceID)
	if ariConnected {
		e.reloadPJSIP(ctx)
	}
	e.runEffects(ctx, effects)
	e.log.Info("device revoked", "device_id", deviceID)
}

// handlePushTokenInvalid clears a token APNs or FCM reported unregistered:
// the whole registration for the VoIP or FCM token, only the alert token
// for an iPhone's alert token.
func (e *Engine) handlePushTokenInvalid(deviceID contract.DeviceID, failedToken string) {
	e.mu.Lock()
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked || !d.Push.Registered || failedToken == "" {
		e.mu.Unlock()
		return
	}
	what := "push token"
	switch failedToken {
	case d.Push.Token:
		d.Push = store.StoredPushRegistration{Registered: false}
	case d.Push.AlertToken:
		d.Push.AlertToken = ""
		what = "alert token"
	default:
		e.mu.Unlock()
		return
	}
	e.saveAsyncLocked("handlePushTokenInvalid", store.DomainState)
	view := d.View()
	e.mu.Unlock()

	e.sse.Publish(deviceID, contract.EventDevice, view)
	e.log.Warn("cleared unregistered "+what, "device_id", deviceID)
}

func (e *Engine) enabledDeviceCountLocked() int {
	n := 0
	for _, d := range e.state.Devices {
		if !d.Revoked && d.Enabled {
			n++
		}
	}
	return n
}

func (e *Engine) syncSIPConfigLocked() error {
	if e.sip == nil {
		return nil
	}
	eps := make([]sipconf.Endpoint, 0, len(e.state.Devices))
	for _, d := range e.state.Devices {
		if d.Revoked || !d.Enabled || d.SIPMD5Cred == "" {
			continue
		}
		eps = append(eps, sipconf.Endpoint{
			Username: contract.SIPUsername(d.ID),
			MD5Cred:  d.SIPMD5Cred,
		})
	}
	if err := e.sip.Sync(eps); err != nil {
		return err
	}
	e.sipDirty = true
	return nil
}

func (e *Engine) reloadPJSIP(ctx context.Context) {
	if e.ari == nil {
		return
	}
	rctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := e.ari.ReloadModule(rctx, "res_pjsip.so"); err != nil {
		e.log.Warn("failed to reload res_pjsip.so via ARI", "error", err)
		return
	}
	e.mu.Lock()
	e.sipDirty = false
	e.mu.Unlock()
}

// ---------------------------------------------------------------------------
// Call queries

// ActiveCallsFor returns every active call visible to deviceID.
func (e *Engine) ActiveCallsFor(deviceID contract.DeviceID) []contract.CallView {
	e.mu.RLock()
	defer e.mu.RUnlock()

	out := make([]contract.CallView, 0)
	for _, c := range e.state.Calls {
		if !c.State.Active() {
			continue
		}
		if v, ok := c.ViewFor(deviceID); ok {
			out = append(out, v)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.Before(out[j].CreatedAt)
	})
	return out
}

// HelloEventFor builds the initial SSE hello event for deviceID.
func (e *Engine) HelloEventFor(deviceID contract.DeviceID) contract.HelloEvent {
	return contract.HelloEvent{
		DeviceID:    deviceID,
		ServerTime:  e.nowSec(),
		ActiveCalls: e.ActiveCallsFor(deviceID),
	}
}

// GetCall returns one call as deviceID sees it, or 404 not_found.
func (e *Engine) GetCall(deviceID contract.DeviceID, callID contract.CallID) (contract.CallView, *APIError) {
	if !callID.Valid() {
		return contract.CallView{}, apiErr(contract.ErrNotFound, "call not found")
	}
	defer e.lockForRead()()
	c := e.state.Calls[callID]
	if c == nil {
		return contract.CallView{}, apiErr(contract.ErrNotFound, "call not found")
	}
	v, ok := c.ViewFor(deviceID)
	if !ok {
		return contract.CallView{}, apiErr(contract.ErrNotFound, "call not found")
	}
	return v, nil
}

// AdminListCalls returns recent calls with redacted numbers.
func (e *Engine) AdminListCalls() contract.AdminCallsResponse {
	defer e.lockForRead()()

	out := make([]contract.AdminCallView, 0, len(e.state.Calls))
	for _, c := range e.state.Calls {
		out = append(out, c.AdminView())
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].CreatedAt.Equal(out[j].CreatedAt) {
			return out[i].CallID < out[j].CallID
		}
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return contract.AdminCallsResponse{Calls: out}
}

// ListHistory returns one page of the shared call history. Every enabled
// device sees every ended call on the line (AuthenticateDevice has already
// refused revoked and disabled devices); an entry's Device is deviceID's own
// relation to that call, absent when it was not involved.
func (e *Engine) ListHistory(deviceID contract.DeviceID, q contract.HistoryQuery) contract.HistoryResponse {
	limit := q.Limit
	if limit < 1 || limit > contract.MaxHistoryLimit {
		limit = contract.DefaultHistoryLimit
	}
	defer e.lockForRead()()
	entries, next := e.state.ListHistory(deviceID, limit, q.Before)
	return contract.HistoryResponse{Entries: entries, NextBefore: next}
}

// ---------------------------------------------------------------------------
// Call actions (API)

// staleRingMessage is the message of the 409 invalid_call_state for a
// request meant for another ring of the call (fixture
// error_stale_ring.json).
const staleRingMessage = "this request was for another ring of the call"

// staleRing logs and returns the refusal of a request for ring sent of a
// call whose ring is now current (contract.RingStale, contract/ring.go):
// 409 invalid_call_state. The caller changed nothing.
func (e *Engine) staleRing(callID contract.CallID, deviceID contract.DeviceID, action string, sent, current int) *APIError {
	e.log.Info("request for another ring refused", "call_id", callID, "device_id", deviceID, "action", action,
		"ring", sent, "call_ring", current)
	return apiErr(contract.ErrInvalidCallState, staleRingMessage)
}

// AnswerCall atomically claims an inbound call for deviceID: AnswerRing
// for a request that names no ring.
func (e *Engine) AnswerCall(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID) (contract.AnswerResponse, *APIError) {
	return e.AnswerRing(ctx, deviceID, callID, 0)
}

// AnswerRing atomically claims an inbound call for deviceID. ring is the
// ring the phone answers (contract/ring.go), 0 for none: right after
// not_found, a ring that isn't the call's ring now is 409
// invalid_call_state and changes nothing, so a late answer to the first
// ring can't answer the put-through.
func (e *Engine) AnswerRing(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID, ring int) (contract.AnswerResponse, *APIError) {
	if !callID.Valid() {
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	phaseStart := time.Now()

	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	devState, visible := c.Devices[deviceID]
	if !visible {
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if current := c.Ring(); contract.RingStale(current, ring) {
		e.mu.Unlock()
		return contract.AnswerResponse{}, e.staleRing(callID, deviceID, "answer", ring, current)
	}
	if c.Direction != contract.DirectionInbound {
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "cannot answer an outbound call")
	}

	switch c.State {
	case contract.StateEnded:
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrCallEnded, "call has already ended")

	case contract.StateAnswering:
		if c.OwnerDeviceID == deviceID {
			view, _ := c.ViewFor(deviceID)
			var join *contract.JoinInstructions
			if !c.JoinUsed && c.JoinToken != "" && c.JoinExpiresAt != nil {
				join = &contract.JoinInstructions{
					Extension: contract.JoinExtension(c.JoinToken),
					ExpiresAt: c.JoinExpiresAt.UTC().Truncate(time.Second),
				}
			}
			e.mu.Unlock()
			return contract.AnswerResponse{Call: view, Join: join}, nil
		}
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrAnsweredElsewhere, "another device answered this call")

	case contract.StateConnected:
		if c.OwnerDeviceID == deviceID {
			view, _ := c.ViewFor(deviceID)
			e.mu.Unlock()
			return contract.AnswerResponse{Call: view}, nil
		}
		e.mu.Unlock()
		return contract.AnswerResponse{}, apiErr(contract.ErrAnsweredElsewhere, "another device answered this call")

	case contract.StateRinging, contract.StateScreening:
		if devState == contract.DeviceAssistant && c.State == contract.StateRinging {
			// A phone, or Link for a suspected spam label, sent the call
			// to the assistant (assistant_send.go, spam.go).
			e.mu.Unlock()
			return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "the call is going to the assistant")
		}
		if devState == contract.DeviceDeclined {
			e.mu.Unlock()
			return contract.AnswerResponse{}, apiErr(contract.ErrCallDeclined, "this device already declined the call")
		}
		if devState != contract.DeviceRinging {
			// Only a ringing phone answers: not one the put-through
			// couldn't ring, nor one cleared from the ring (disabled, then
			// enabled again).
			e.mu.Unlock()
			return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "call cannot be answered in its current state")
		}
		if r := e.assistants[c.ID]; r != nil && r.reserved && c.State == contract.StateRinging {
			// The assistant reserved the call and ARI answers its trunk
			// leg now (runAssistant): its answer came first.
			e.mu.Unlock()
			e.log.Info("inbound answer lost to the assistant", "call_id", c.ID, "device_id", deviceID)
			return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "the call is going to the assistant")
		}
		if !e.ariConnected {
			e.mu.Unlock()
			return contract.AnswerResponse{}, retryAPIErr(contract.ErrServiceUnavailable, "asterisk ARI is not connected", 5*time.Second)
		}

		// Atomic first-answer-wins transition: ringing (or screening) ->
		// answering. A prepared assistant session is abandoned; a screened
		// call's ring timer stops.
		now := e.now()
		e.stopTimerLocked(c.ID)
		e.abandonAssistantLocked(c.ID)
		if r := e.assistants[c.ID]; r != nil && r.ptTimer != nil {
			r.ptTimer.Stop()
		}

		joinToken := contract.NewJoinToken()
		joinExp := ceilSec(now.Add(e.cfg.JoinTimeout))

		// The device SIP leg can connect before the bridged event reaches
		// the app. Announce the wait with the join, never re-arm a handoff.
		if c.Assistant == nil {
			c.AudioPending = e.inboundDialogLocked(c.ID).Valid() && e.mediaSignals()
		}
		c.State = contract.StateAnswering
		c.OwnerDeviceID = deviceID
		c.RingExpiresAt = nil
		c.JoinToken = joinToken
		c.JoinExpiresAt = &joinExp
		c.JoinUsed = false
		c.Version++
		c.Devices[deviceID] = contract.DeviceAnswered
		e.markAnswerClaimLocked(c.ID, e.elapsed())

		var effects postEffects
		for otherID, st := range c.Devices {
			if otherID != deviceID && st == contract.DeviceRinging {
				c.Devices[otherID] = contract.DeviceAnsweredElsewhere
				e.queueEndedPushLocked(otherID, c, contract.PushAnsweredElsewhere, now, &effects)
			}
		}
		// A screened call: also the phones the screened ring didn't reach
		// see answered_elsewhere (they may no longer change transcribe).
		e.settleAssistantRelationsLocked(c)
		for otherID := range c.Devices {
			if otherID == deviceID || !e.deviceActiveLocked(otherID) {
				continue
			}
			if ov, ok := c.ViewFor(otherID); ok {
				effects.sseCalls = append(effects.sseCalls, sseCallMsg{deviceID: otherID, view: ov})
			}
		}

		winnerView, _ := c.ViewFor(deviceID)
		effects.sseCalls = append(effects.sseCalls, sseCallMsg{deviceID: deviceID, view: winnerView})

		e.startTimerLocked(c.ID, e.cfg.JoinTimeout, func() { e.onJoinTimeout(c.ID) })
		e.saveAsyncLocked("AnswerCall", store.DomainState)
		e.mu.Unlock()

		e.runEffects(ctx, effects)
		e.log.Info("inbound call answered (claimed)", "call_id", c.ID, "winner_device_id", deviceID,
			"phase", "answer", "dur_us", time.Since(phaseStart).Microseconds())
		return contract.AnswerResponse{
			Call: winnerView,
			Join: &contract.JoinInstructions{
				Extension: contract.JoinExtension(joinToken),
				ExpiresAt: joinExp,
			},
		}, nil
	}

	e.mu.Unlock()
	return contract.AnswerResponse{}, apiErr(contract.ErrInvalidCallState, "call cannot be answered in its current state")
}

// DeclineCall stops ringing on deviceID: DeclineRing for a request that
// names no ring.
func (e *Engine) DeclineCall(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID) (contract.DeclineResponse, *APIError) {
	return e.DeclineRing(ctx, deviceID, callID, 0)
}

// DeclineRing stops ringing on deviceID; if every pushed device has
// declined, ends the call with EndDeclined (Q.850 cause 17 busy). ring is
// the ring the phone declines (contract/ring.go), 0 for none: right after
// not_found, a ring that isn't the call's ring now is 409
// invalid_call_state and changes nothing, so a late decline of the first
// ring can't decline the put-through.
func (e *Engine) DeclineRing(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID, ring int) (contract.DeclineResponse, *APIError) {
	if !callID.Valid() {
		return contract.DeclineResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}

	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.DeclineResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	devState, visible := c.Devices[deviceID]
	if !visible {
		e.mu.Unlock()
		return contract.DeclineResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if current := c.Ring(); contract.RingStale(current, ring) {
		e.mu.Unlock()
		return contract.DeclineResponse{}, e.staleRing(callID, deviceID, "decline", ring, current)
	}
	if c.Direction != contract.DirectionInbound {
		e.mu.Unlock()
		return contract.DeclineResponse{}, apiErr(contract.ErrInvalidCallState, "cannot decline an outbound call")
	}

	switch c.State {
	case contract.StateEnded:
		if c.EndReason == contract.EndDeclined && devState == contract.DeviceDeclined {
			view, _ := c.ViewFor(deviceID)
			e.mu.Unlock()
			return contract.DeclineResponse{Call: view}, nil
		}
		e.mu.Unlock()
		return contract.DeclineResponse{}, apiErr(contract.ErrCallEnded, "call has already ended")

	case contract.StateAnswering, contract.StateConnected:
		if devState == contract.DeviceDeclined {
			view, _ := c.ViewFor(deviceID)
			e.mu.Unlock()
			return contract.DeclineResponse{Call: view}, nil
		}
		e.mu.Unlock()
		return contract.DeclineResponse{}, apiErr(contract.ErrInvalidCallState, "call is no longer ringing")

	case contract.StateRinging, contract.StateScreening:
		if devState == contract.DeviceAssistant && c.State == contract.StateRinging {
			// A phone, or Link for a suspected spam label, sent the call
			// to the assistant (assistant_send.go, spam.go).
			e.mu.Unlock()
			return contract.DeclineResponse{}, apiErr(contract.ErrInvalidCallState, "the call is going to the assistant")
		}
		if devState == contract.DeviceDeclined {
			view, _ := c.ViewFor(deviceID)
			e.mu.Unlock()
			return contract.DeclineResponse{Call: view}, nil
		}
		if devState != contract.DeviceRinging {
			// Not ringing here: the put-through couldn't ring it, or it was
			// cleared from the ring. Its decline must not end the call.
			e.mu.Unlock()
			return contract.DeclineResponse{}, apiErr(contract.ErrInvalidCallState, "call is no longer ringing")
		}

		c.Devices[deviceID] = contract.DeviceDeclined
		c.Version++

		var effects postEffects
		stillRinging := e.hasRingingDeviceLocked(c)
		switch {
		case !stillRinging && c.State == contract.StateScreening:
			// Every phone declined the put-through: back to the assistant,
			// which takes a message.
			e.screeningBackLocked(c, &effects)
		case !stillRinging:
			e.endCallLocked(c, contract.EndDeclined, e.now(), &effects)
		default:
			if v, ok := c.ViewFor(deviceID); ok {
				effects.sseCalls = append(effects.sseCalls, sseCallMsg{deviceID: deviceID, view: v})
			}
		}

		view, _ := c.ViewFor(deviceID)
		e.saveAsyncLocked("DeclineCall", store.DomainState)
		e.mu.Unlock()

		e.runEffects(ctx, effects)
		e.log.Info("inbound call declined on device", "call_id", c.ID, "device_id", deviceID, "all_declined", !stillRinging)
		return contract.DeclineResponse{Call: view}, nil
	}

	e.mu.Unlock()
	return contract.DeclineResponse{}, apiErr(contract.ErrInvalidCallState, "call cannot be declined in its current state")
}

// HangupCall ends a call on behalf of its owning device (fallback to SIP BYE/CANCEL).
func (e *Engine) HangupCall(ctx context.Context, deviceID contract.DeviceID, callID contract.CallID) (contract.HangupResponse, *APIError) {
	if !callID.Valid() {
		return contract.HangupResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}

	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil {
		e.mu.Unlock()
		return contract.HangupResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if _, visible := c.Devices[deviceID]; !visible {
		e.mu.Unlock()
		return contract.HangupResponse{}, apiErr(contract.ErrNotFound, "call not found")
	}
	if c.OwnerDeviceID != deviceID {
		e.mu.Unlock()
		return contract.HangupResponse{}, apiErr(contract.ErrInvalidCallState, "only the owning device may hang up this call")
	}

	if c.State == contract.StateEnded {
		view, _ := c.ViewFor(deviceID)
		e.mu.Unlock()
		return contract.HangupResponse{Call: view}, nil
	}
	if c.State == contract.StateAnswering && c.Assistant != nil {
		// The phone gives up joining a call it took from the assistant (a
		// pickup or an answer to the screened ring), e.g. its SIP join
		// failed: back to the assistant, as when its join leg fails (4.16).
		// The caller stays.
		var effects postEffects
		e.screeningBackLocked(c, &effects)
		view, _ := c.ViewFor(deviceID)
		e.saveAsyncLocked("HangupCall", store.DomainState)
		e.mu.Unlock()
		e.runEffects(ctx, effects)
		e.log.Info("owner gave up joining; back to the assistant", "call_id", c.ID, "device_id", deviceID)
		return contract.HangupResponse{Call: view}, nil
	}

	reason := contract.EndCancelled
	if c.State == contract.StateConnected {
		reason = contract.EndCompleted
	}
	var effects postEffects
	e.endCallLocked(c, reason, e.now(), &effects)
	view, _ := c.ViewFor(deviceID)
	e.saveAsyncLocked("HangupCall", store.DomainState)
	e.mu.Unlock()

	e.runEffects(ctx, effects)
	e.log.Info("call hung up via API", "call_id", c.ID, "device_id", deviceID, "end_reason", reason)
	return contract.HangupResponse{Call: view}, nil
}

// PlaceCall validates an outbound number, enforces idempotency and rate limits,
// and creates a pending outbound call with one-time join instructions.
func (e *Engine) PlaceCall(ctx context.Context, deviceID contract.DeviceID, idempKey string, req contract.PlaceCallRequest) (contract.PlaceCallResponse, *APIError) {
	if idempKey == "" {
		return contract.PlaceCallResponse{}, apiErr(contract.ErrIdempotencyKeyRequired, "Idempotency-Key header is required")
	}
	if !contract.ValidIdempotencyKey(idempKey) {
		return contract.PlaceCallResponse{}, fieldAPIErr(contract.ErrInvalidField, "Idempotency-Key", "Idempotency-Key must be a lowercase UUID")
	}

	now := e.now()
	startElapsed := e.elapsed()
	scopedKey := string(deviceID) + ":" + idempKey

	e.mu.Lock()
	e.pruneLocked(now)

	// 1. Check idempotency before rate limits and line_busy so retries of an
	// accepted request always return the original 201 response.
	if existing, ok := e.state.Idempotency[scopedKey]; ok && now.Before(existing.ExpiresAt) {
		if existing.RawTo != req.To {
			e.mu.Unlock()
			return contract.PlaceCallResponse{}, apiErr(contract.ErrIdempotencyKeyReused, "idempotency key already used with a different number")
		}
		resp := existing.Response
		e.mu.Unlock()
		return resp, nil
	}

	// 2. Check and record outbound rate limits BEFORE number validation so
	// refused numbers count towards the limit (capping policy probing).
	checks := []ratelimit.CheckSpec{
		{Bucket: "outbound:dev:" + string(deviceID), Limits: contract.OutboundPerDevice},
		{Bucket: "outbound:global", Limits: contract.OutboundGlobal},
	}
	if ok, retry := e.limiter.AllowMulti(checks, now); !ok {
		e.mu.Unlock()
		return contract.PlaceCallResponse{}, retryAPIErr(contract.ErrRateLimited, "too many outbound calls; retry later", retry)
	}
	// The attempt counts even when it is refused below: every refusal
	// saves the rate limits (toll-fraud protection), and a created call
	// saves them with the call.

	// 3. Validate destination number against the selected dialing profile.
	e164, fe := req.Validate()
	if fe != nil {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		e.log.Info("outbound call refused by number policy",
			"device_id", deviceID, "code", fe.Code, "target", contract.RedactNumber(req.To))
		return contract.PlaceCallResponse{}, fieldAPIErr(fe.Code, fe.Field, numberRefusalMessage(fe.Code))
	}

	// 4. Require ARI connectivity, free line, and an admitted Pixel voice route.
	if apiErr := e.restartUnderWayLocked(contract.ErrServiceUnavailable); apiErr != nil {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		e.log.Info("outbound call refused: a restart is under way", "device_id", deviceID)
		return contract.PlaceCallResponse{}, apiErr
	}
	if !e.ariConnected {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		return contract.PlaceCallResponse{}, retryAPIErr(contract.ErrServiceUnavailable, "asterisk ARI is not connected", 5*time.Second)
	}
	if e.mobileWork > 0 || e.activeCallLocked() != nil {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		return contract.PlaceCallResponse{}, apiErr(contract.ErrLineBusy, "another call is currently active")
	}
	if e.cfg.Mobile == nil {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		return contract.PlaceCallResponse{}, retryAPIErr(contract.ErrServiceUnavailable, "mobile calling unavailable", 5*time.Second)
	}
	line, ready := e.cfg.Mobile.Admit()
	if !ready || !voice.DialTarget(e164) {
		e.saveAsyncLocked("PlaceCall", store.DomainState)
		e.mu.Unlock()
		return contract.PlaceCallResponse{}, retryAPIErr(contract.ErrServiceUnavailable, "mobile calling unavailable", 5*time.Second)
	}
	e.mobileLine = line
	callID := contract.NewCallID()
	joinToken := contract.NewJoinToken()
	createdAt := now.Truncate(time.Second)
	joinExp := ceilSec(now.Add(e.cfg.OutboundJoinTimeout))

	c := &store.Call{
		ID:            callID,
		Version:       1,
		Direction:     contract.DirectionOutbound,
		State:         contract.StatePending,
		AudioPending:  e.mediaSignals(),
		Remote:        contract.RemoteParty{Number: e164, Presentation: contract.PresentationAllowed},
		OwnerDeviceID: deviceID,
		Devices:       map[contract.DeviceID]contract.DeviceCallState{deviceID: contract.DeviceOriginator},
		PushedDevices: []contract.DeviceID{},
		JoinToken:     joinToken,
		JoinExpiresAt: &joinExp,
		CreatedAt:     createdAt,
		Transcribe:    e.state.Settings.Transcripts.Enabled,
	}
	e.state.Calls[callID] = c
	e.startCallTraceLocked(callID, voice.CallDirOut, startElapsed)

	view, _ := c.ViewFor(deviceID)
	resp := contract.PlaceCallResponse{
		Call: view,
		Join: contract.JoinInstructions{
			Extension: contract.JoinExtension(joinToken),
			ExpiresAt: joinExp,
		},
	}

	e.state.Idempotency[scopedKey] = &store.IdempotencyEntry{
		DeviceID:  deviceID,
		Key:       idempKey,
		RawTo:     req.To,
		Response:  resp,
		CreatedAt: createdAt,
		ExpiresAt: now.Add(contract.IdempotencyKeyTTL).Truncate(time.Second),
	}

	e.startTimerLocked(callID, e.cfg.OutboundJoinTimeout, func() { e.onOutboundJoinTimeout(callID) })
	e.saveAsyncLocked("PlaceCall", store.DomainState)
	e.mu.Unlock()

	e.sse.Publish(deviceID, contract.EventCall, view)
	e.log.Info("outbound call created", "call_id", callID, "device_id", deviceID, "remote", contract.RedactNumber(e164))
	return resp, nil
}

// ---------------------------------------------------------------------------
// ARI lifecycle & event handling

// OnARIConnect marks ARI connected, syncs SIP if dirty, and reconciles calls
// and orphan Stasis channels with Asterisk.
func (e *Engine) OnARIConnect(ctx context.Context) {
	func() {
		e.mu.Lock()
		e.ariConnected = true
		// No new calls while saved legs and orphan channels are being cleared.
		e.mobileWork++
		defer e.finishMobileWork()
		needReload := e.sipDirty
		e.mu.Unlock()

		if needReload {
			e.reloadPJSIP(ctx)
		}
		e.reconcileWithARI(ctx)
	}()
	// The transcript sweep (slow stored-recording calls) runs in its own
	// goroutine: ARI events (calls) are read only once this returns.
	e.requestTranscriptSweep()
}

// OnARIDisconnect marks ARI disconnected while keeping the API serving.
func (e *Engine) OnARIDisconnect() {
	e.mu.Lock()
	e.ariConnected = false
	e.mu.Unlock()
}

func (e *Engine) reconcileWithARI(ctx context.Context) {
	if e.ari == nil {
		return
	}
	rctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()

	// A Pixel call cannot be reattached across a restart or ARI reconnect,
	// even if its channels still exist. End saved calls and clear Stasis orphans.
	app, err := e.ari.GetApplication(rctx, contract.StasisApp)
	if err != nil && !errors.Is(err, ari.ErrNotFound) {
		e.log.Warn("reconcile: get application failed", "error", err)
	}

	var effects postEffects

	e.mu.Lock()
	now := e.now()
	for _, c := range e.state.Calls {
		if !c.State.Active() {
			continue
		}
		e.log.Warn("reconcile: ending unfinished call after restart/reconnect",
			"call_id", c.ID, "previous_state", c.State)
		if c.Direction == contract.DirectionInbound && c.TrunkChannelID != "" {
			e.mobileSeen[c.TrunkChannelID] = now.Add(time.Hour)
		}
		e.endCallLocked(c, contract.EndServiceRestart, now, &effects)
	}
	e.saveAsyncLocked("reconcileWithARI", store.DomainState)
	e.mu.Unlock()

	e.runEffects(ctx, effects)

	// Clean up any channels/bridges stuck in Stasis(link).
	if app != nil {
		for _, chID := range app.ChannelIDs {
			e.log.Warn("reconcile: hanging up orphan stasis channel", "channel_id", chID)
			_ = e.ari.HangupChannel(rctx, chID, contract.CauseTemporaryFailure)
		}
		for _, brID := range app.BridgeIDs {
			e.log.Warn("reconcile: destroying orphan stasis bridge", "bridge_id", brID)
			_ = e.ari.DestroyBridge(rctx, brID)
		}
	}
}

// HandleARIEvent dispatches one ARI event from Asterisk.
func (e *Engine) HandleARIEvent(ctx context.Context, ev ari.Event) {
	if e.gatewayCheckEvent(ctx, ev) {
		return // Link's test call through the Gateway: never a call.
	}
	switch ev.Type {
	case "StasisStart":
		if ev.Channel == nil {
			return
		}
		e.handleStasisStart(ctx, ev)
	case "ChannelHangupRequest":
		// StasisEnd often arrives without a cause, before ChannelDestroyed.
		// Remember the request as evidence only, never as a state transition.
		if ev.Channel != nil && ev.Channel.ID != "" && ev.Cause != 0 {
			e.mu.Lock()
			if c := e.activeCallLocked(); c != nil && c.State == contract.StateConnected && (c.DeviceChannelID == ev.Channel.ID || c.TrunkChannelID == ev.Channel.ID) {
				e.noteHangupLocked(c.ID, ev.Cause)
			}
			e.mu.Unlock()
		}
	case "ChannelDestroyed", "StasisEnd":
		if ev.Channel == nil {
			return
		}
		e.handleChannelGone(ctx, ev.Channel.ID, ev.Type, ev.Cause)
	case ari.EventRecordingStarted, ari.EventRecordingFailed, ari.EventRecordingFinished:
		// Only a voicemail waiting for its tone listens (voicemail.go).
		e.handleRecordingEvent(ev)
	}
}

func (e *Engine) handleStasisStart(ctx context.Context, ev ari.Event) {
	ch := ev.Channel

	// 0. A snoop channel recording a call for its transcript: never a call.
	if (len(ev.Args) >= 1 && ev.Args[0] == "snoop") || store.IsSnoopChannelID(ch.ID) {
		e.handleSnoopStart(ctx, ch, ev.Args)
		return
	}

	// 0b. The receptionist's media channel (or a self-test channel): the
	// engine made it and bridges it itself.
	if store.IsAssistantChannelID(ch.ID) {
		return
	}

	// 1. Device join leg: Stasis(link,join) from [from-mobile] _attach.
	if len(ev.Args) >= 1 && ev.Args[0] == "join" {
		e.handleJoinChannel(ctx, ch)
		return
	}

	// 2. Originated outbound trunk leg answered: Stasis(link,outbound,<call_id>)
	if len(ev.Args) >= 2 && ev.Args[0] == "outbound" {
		e.handleOutboundTrunkAnswered(ctx, contract.CallID(ev.Args[1]), ch)
		return
	}

	// 3. Inbound trunk leg: Stasis(link,pixel) from [from-link-gateway].
	if len(ev.Args) == 1 && ev.Args[0] == "pixel" && e.mobileInbound(ch) {
		e.handleInboundStart(ctx, ch)
		return
	}

	// Reject any unexpected channel (e.g. direct mobile SIP dial bypassing API).
	e.log.Warn("rejecting unexpected stasis channel")
	_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseCallRejected)
}

func (e *Engine) handleInboundStart(ctx context.Context, ch *ari.Channel) {
	phaseStart := time.Now()
	startElapsed := e.elapsed()
	now := e.now()
	remote := voice.IncomingCaller(ch.ChannelVars["LINK_CALLER"])
	// A Pixel call's SIP Call-ID, for its suspected spam label (spam.go),
	// came with the StasisStart.
	sipCallID := e.pixelSIPCallID(ch)

	e.mu.Lock()
	for id, until := range e.mobileSeen {
		if now.After(until) {
			delete(e.mobileSeen, id)
		}
	}
	if _, ok := e.mobileSeen[ch.ID]; ok {
		e.mu.Unlock()
		return
	}
	e.mobileSeen[ch.ID] = now.Add(time.Hour)
	// Idempotency: duplicate StasisStart for the same trunk channel is a no-op.
	for _, existing := range e.state.Calls {
		if existing.TrunkChannelID == ch.ID {
			e.mu.Unlock()
			e.log.Info("ignoring duplicate StasisStart for channel", "call_id", existing.ID, "channel_id", ch.ID)
			return
		}
	}

	callID := contract.NewCallID()
	createdAt := now.Truncate(time.Second)

	// Pilot limit: one active call on the line.
	if active := e.activeCallLocked(); active != nil || e.mobileWork > 0 {
		e.trackPixelCallLocked(callID, sipCallID, e.state.Settings.Receptionist.SpamToAssistant, now)
		e.endInboundAtOnceLocked(ctx, ch, callID, remote, contract.EndLineBusy, createdAt, now, startElapsed)
		e.log.Info("inbound call rejected (line busy)",
			"call_id", callID)
		e.settlePixelCall(callID, sipCallID)
		return
	}

	if !e.admitInboundLocked(ch) {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseSubscriberAbsent)
		return
	}
	// The receptionist group is read now and covers the whole call.
	assistant := e.assistantAvailableLocked()
	reception := e.state.Settings.Receptionist
	rule, quiet := e.state.Settings.AI.IncomingRule(remote, e.state.Favourites.Numbers, contract.QuietHoursActive(e.state.Settings.QuietHours, now))
	// A suspected spam label only marks a Favourite's call or a call whose
	// rule is ring (also a Favourite ringing through quiet hours): Link
	// never sends those to the assistant on its own. A phone still may.
	e.trackPixelCallLocked(callID, sipCallID, reception.SpamToAssistant && !spamProtected(remote, e.state.Favourites.Numbers, rule), now)
	// Quiet hours: no phone rings. The call ends at once as busy (cause
	// 17), so Odido's busy forwarding takes the caller to voicemail; it is
	// in the history as missed. No device is offered it and no push of any
	// kind is sent for it. Calls already ringing are not affected. With
	// the receptionist on during quiet hours, the assistant answers it at
	// once instead (busy as before when it can't).
	if quiet {
		if assistant && reception.DuringQuietHours {
			e.startAssistantAtOnceLocked(ctx, ch, callID, remote, contract.EndQuietHours, createdAt, now, startElapsed, true)
			e.settlePixelCall(callID, sipCallID)
			return
		}
		e.endInboundAtOnceLocked(ctx, ch, callID, remote, contract.EndQuietHours, createdAt, now, startElapsed)
		e.log.Info("inbound call ended (quiet hours)",
			"call_id", callID, "remote", redactRemote(remote))
		e.settlePixelCall(callID, sipCallID)
		return
	}
	// A rule never enables the receptionist when its main switch is off.
	// A favourite breaking quiet hours always rings, even with an immediate
	// assistant rule. Spam handling remains independent.
	if rule == contract.RuleRing {
		assistant = false
	}
	// Find every enabled device with a registered push token. pushKeys
	// holds the push key of each target (index-aligned; "" when the device
	// has none) for the encrypted caller.
	targets := make([]contract.PushTarget, 0)
	pushKeys := make([]string, 0)
	pushedIDs := make([]contract.DeviceID, 0)
	devStates := make(map[contract.DeviceID]contract.DeviceCallState)
	for _, d := range e.state.Devices {
		if d.Revoked || !d.Enabled || !d.Push.Registered {
			continue
		}
		targets = append(targets, contract.PushTarget{
			DeviceID:    d.ID,
			Provider:    d.Push.Provider,
			Token:       d.Push.Token,
			Environment: d.Push.Environment,
		})
		pushKeys = append(pushKeys, d.PushKey)
		pushedIDs = append(pushedIDs, d.ID)
		devStates[d.ID] = contract.DeviceRinging
	}
	sort.Slice(pushedIDs, func(i, j int) bool { return pushedIDs[i] < pushedIDs[j] })

	if len(targets) == 0 {
		if assistant {
			e.startAssistantAtOnceLocked(ctx, ch, callID, remote, contract.EndNoDevices, createdAt, now, startElapsed, false)
			e.settlePixelCall(callID, sipCallID)
			return
		}
		e.endInboundAtOnceLocked(ctx, ch, callID, remote, contract.EndNoDevices, createdAt, now, startElapsed)
		e.log.Info("inbound call ended (no push-ready devices)",
			"call_id", callID, "remote", redactRemote(remote))
		e.settlePixelCall(callID, sipCallID)
		return
	}

	if assistant && rule == contract.RuleAssistant {
		// No phone rings for it: when the assistant can't start, it ends
		// assistant_failed (busy, so Odido's voicemail; missed, not a
		// decline).
		e.startAssistantAtOnceLocked(ctx, ch, callID, remote, contract.EndAssistantFailed, createdAt, now, startElapsed, false)
		e.settlePixelCall(callID, sipCallID)
		return
	}
	ringExpires := ceilSec(now.Add(e.cfg.RingTimeout))
	c := &store.Call{
		ID:             callID,
		Version:        1,
		Direction:      contract.DirectionInbound,
		State:          contract.StateRinging,
		Remote:         remote,
		Devices:        devStates,
		PushedDevices:  pushedIDs,
		TrunkChannelID: ch.ID,
		CreatedAt:      createdAt,
		RingExpiresAt:  &ringExpires,
		Transcribe:     e.state.Settings.Transcripts.Enabled,
	}
	e.state.Calls[callID] = c

	c.OfferRing(targets, now)
	sseMsgs := make([]sseCallMsg, 0, len(pushedIDs))
	for _, devID := range pushedIDs {
		if v, ok := c.ViewFor(devID); ok {
			sseMsgs = append(sseMsgs, sseCallMsg{deviceID: devID, view: v})
		}
	}

	e.startTimerLocked(callID, e.cfg.RingTimeout, func() { e.onRingTimeout(callID) })
	if assistant {
		// The assistant answers at answer_after_s if no phone has by then.
		answerIn := time.Duration(reception.AnswerAfterS) * time.Second
		if e.cfg.AssistantAnswerAfter > 0 {
			answerIn = e.cfg.AssistantAnswerAfter
		}
		e.startAssistantLocked(c, assistantPlan{
			trunkID:   ch.ID,
			arrived:   time.Now(),
			prepareIn: max(answerIn-e.cfg.AssistantPrepareAhead, 0),
			answerIn:  answerIn,
			call:      e.assistantCallContext(now, remote, false, false),
		})
	}
	// Off the critical path: the call record goes to disk in the
	// background while the phones are woken.
	e.saveAsyncLocked("handleInboundStart", store.DomainState)
	e.startCallTraceLocked(callID, voice.CallDirIn, startElapsed)
	e.markCallStateLocked(callID, e.elapsed())
	e.mu.Unlock()
	stateDone := time.Now()

	// Wake the phones first: the push is the slowest leg of an inbound
	// call, so it leaves before the 180 to the trunk.
	for _, m := range sseMsgs {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	// A foreground stream can still reach a phone whose sender is down.
	// Count only pushes the dispatcher actually queued.
	queued := 0
	pushMsg := contract.NewIncomingPush(callID, ringExpires, now)
	for i, target := range targets {
		t := target
		msg := e.withCaller(pushMsg, pushKeys[i], remote, t.DeviceID)
		if e.push.Enqueue(e.baseCtx, t, msg, func() bool {
			return e.isDeviceStillRinging(callID, t.DeviceID, msg.Ring)
		}) {
			queued++
		}
	}
	pushDone := time.Now()
	pushQueueAt := e.elapsed()

	// Hold inbound trunk leg ringing (180, never answered early).
	if err := e.ari.RingChannel(ctx, ch.ID); err != nil {
		e.log.Warn("failed to send 180 ring on trunk channel", "call_id", callID, "channel_id", ch.ID, "error", err)
	}
	ringDone := time.Now()
	e.markInboundRingDone(callID, pushQueueAt, e.elapsed(), queued)

	e.log.Info("inbound call ringing",
		"call_id", callID, "remote", redactRemote(remote), "pushed_devices", queued,
		"trunk_read", ch.ChannelVars["CHANNEL(audioreadformat)"],
		"trunk_write", ch.ChannelVars["CHANNEL(audiowriteformat)"],
		"carrier_codec", "unknown",
		"phase", "ring", "dur_us", ringDone.Sub(phaseStart).Microseconds(),
		"state_us", stateDone.Sub(phaseStart).Microseconds(),
		"push_us", pushDone.Sub(stateDone).Microseconds(),
		"ari_ring_us", ringDone.Sub(pushDone).Microseconds())
	// After the pushes and the 180: a label that came first takes effect.
	e.settlePixelCall(callID, sipCallID)
}

// endInboundAtOnceLocked ends an inbound call as it arrives (line_busy,
// quiet_hours, no_devices): an ended call record that no device was
// offered, and its history entry. No event or push is sent for it. It
// releases e.mu, then hangs up the trunk leg with the reason's cause and
// reports the call's timing. On the Gateway route the line stays reserved
// until the hang-up completed, or its retry did.
func (e *Engine) endInboundAtOnceLocked(ctx context.Context, ch *ari.Channel, callID contract.CallID,
	remote contract.RemoteParty, reason contract.EndReason, createdAt, now time.Time, startElapsed time.Duration) {
	endedAt := createdAt
	c := &store.Call{
		ID:             callID,
		Version:        1,
		Direction:      contract.DirectionInbound,
		State:          contract.StateEnded,
		EndReason:      reason,
		Remote:         remote,
		Devices:        map[contract.DeviceID]contract.DeviceCallState{},
		PushedDevices:  []contract.DeviceID{},
		TrunkChannelID: ch.ID,
		CreatedAt:      createdAt,
		EndedAt:        &endedAt,
		Transcribe:     e.state.Settings.Transcripts.Enabled,
	}
	e.state.Calls[callID] = c
	e.recordHistoryLocked(c, now)
	e.pixelCallEndedLocked(callID, now)
	e.saveAsyncLocked("handleInboundStart", store.DomainState)
	// The Pixel carries one call at a time: hold the line until the refused
	// call is hung up, so no outgoing call starts while the Pixel still has
	// it. A failed hang-up passes the hold on to the retry queue
	// (retryMobileHangup takes its own) before this one is let go.
	e.mobileWork++
	defer e.finishMobileWork()
	e.mu.Unlock()

	// A hang-up that doesn't reach Asterisk would leave the caller ringing
	// on the Pixel until Odido gives up: retry it as runEffects does.
	cause := contract.TrunkHangupCause(reason)
	if err := e.ari.HangupChannel(ctx, ch.ID, cause); err != nil {
		e.log.Warn("failed to hang up ARI channel", "channel_id", ch.ID, "cause", cause, "error", err)
		if e.cfg.Mobile != nil && !errors.Is(err, ari.ErrNotFound) {
			e.retryMobileHangup(hangupJob{channelID: ch.ID, cause: cause})
		}
	}
	e.emitImmediateTiming(voice.CallDirIn, reason, createdAt, startElapsed)
}

// withCaller adds the remote number, encrypted with the device's push key,
// to a call.incoming push (contract.EncryptCaller). A device without a push
// key gets the push without caller, as before push keys existed.
func (e *Engine) withCaller(msg contract.PushMessage, pushKey string, remote contract.RemoteParty, deviceID contract.DeviceID) contract.PushMessage {
	if pushKey == "" {
		return msg
	}
	number := ""
	if remote.Presentation == contract.PresentationAllowed {
		number = remote.Number
	}
	caller, err := contract.EncryptCaller(pushKey, msg.CallID, number)
	if err != nil {
		// The error never holds the number or the key.
		e.log.Warn("could not encrypt caller for push; sending without it",
			"call_id", msg.CallID, "device_id", deviceID, "error", err)
		return msg
	}
	msg.Caller = caller
	return msg
}

func (e *Engine) handleJoinChannel(ctx context.Context, ch *ari.Channel) {
	token, tokenOK := contract.ParseJoinExtension(ch.Dialplan.Exten)
	endpointName := endpointFromChannelName(ch.Name)
	devID, devOK := contract.DeviceIDFromSIPUsername(endpointName)

	if !tokenOK || !devOK {
		e.log.Warn("rejecting join leg with invalid token or endpoint")
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseCallRejected)
		return
	}

	now := e.now()
	e.mu.Lock()
	var matched *store.Call
	for _, c := range e.state.Calls {
		if c.State.Active() && c.DeviceChannelID == ch.ID {
			e.mu.Unlock()
			return
		}
		if !c.State.Active() || c.JoinUsed || c.JoinToken == "" {
			continue
		}
		if c.JoinToken == token {
			matched = c
			break
		}
	}
	if matched == nil ||
		matched.OwnerDeviceID != devID ||
		matched.JoinExpiresAt == nil ||
		!now.Before(*matched.JoinExpiresAt) ||
		(matched.Direction == contract.DirectionInbound && matched.State != contract.StateAnswering) ||
		(matched.Direction == contract.DirectionOutbound && matched.State != contract.StatePending) {
		e.mu.Unlock()
		e.log.Warn("rejecting unauthorized, expired, or mismatched join leg",
			"channel_id", ch.ID, "device_id", devID)
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseCallRejected)
		return
	}

	// Verify device is still enabled and not revoked.
	dev := e.state.Devices[devID]
	if dev == nil || dev.Revoked || !dev.Enabled {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseCallRejected)
		return
	}

	e.mobileWork++
	defer e.finishMobileWork()
	matched.JoinUsed = true
	matched.DeviceChannelID = ch.ID
	e.markJoinLocked(matched.ID, e.elapsed())
	e.stopTimerLocked(matched.ID)
	if matched.Direction == contract.DirectionInbound && !e.sameLineLocked() {
		var effects postEffects
		e.endCallLocked(matched, contract.EndAnswerFailed, e.now(), &effects)
		e.saveAsyncLocked("mobileJoinUnavailable", store.DomainState)
		e.mu.Unlock()
		e.runEffects(ctx, effects)
		return
	}

	callID := matched.ID
	direction := matched.Direction
	trunkChanID := matched.TrunkChannelID
	remoteE164 := matched.Remote.Number
	e.saveAsyncLocked("handleJoinChannel", store.DomainState)
	e.mu.Unlock()

	if direction == contract.DirectionInbound {
		e.completeInboundBridge(ctx, callID, trunkChanID, ch.ID)
	} else {
		e.startOutboundDial(ctx, callID, ch.ID, remoteE164)
	}
}

func (e *Engine) completeInboundBridge(ctx context.Context, callID contract.CallID, trunkChanID, devChanID string) {
	e.mu.RLock()
	screened := e.state.Calls[callID] != nil && e.state.Calls[callID].Assistant != nil
	e.mu.RUnlock()
	if screened {
		if e.pickupJoin(callID, devChanID) {
			return // after the assistant's hand-over line (pickup.go)
		}
		e.completeScreenedBridge(ctx, callID, devChanID)
		return
	}
	phaseStart := time.Now()
	// The device leg is answered while the bridge is created (two ARI
	// round trips at once); the trunk is answered only after the device
	// leg, so the caller is never connected to a phone that did not pick up.
	var bridge *ari.Bridge
	var bridgeErr error
	bridgeDone := make(chan struct{})
	go func() {
		defer close(bridgeDone)
		bridge, bridgeErr = e.ari.CreateBridge(ctx, e.bridgeType())
	}()
	answerErr := e.ari.AnswerChannel(ctx, devChanID)
	<-bridgeDone
	bridgeID := ""
	if bridgeErr == nil && bridge != nil {
		bridgeID = bridge.ID
	}
	if answerErr != nil {
		e.failInboundAnswer(ctx, callID, bridgeID, devChanID, "answer device leg", answerErr)
		return
	}
	if bridgeErr != nil || bridge == nil {
		if bridgeErr == nil {
			bridgeErr = errors.New("no bridge returned")
		}
		e.failInboundAnswer(ctx, callID, "", devChanID, "create bridge", bridgeErr)
		return
	}
	e.mu.Lock()
	pending := e.state.Calls[callID]
	ready := pending != nil && pending.State == contract.StateAnswering && e.sameLineLocked()
	if ready {
		e.armMediaLocked(pending, e.inboundDialogLocked(callID))
	}
	e.mu.Unlock()
	if !ready {
		e.failInboundAnswer(ctx, callID, bridge.ID, devChanID, "mobile readiness", nil)
		return
	}
	if err := e.ari.AnswerChannel(ctx, trunkChanID); err != nil {
		e.failInboundAnswer(ctx, callID, bridge.ID, devChanID, "answer trunk leg", err)
		return
	}
	if err := e.ari.AddChannelsToBridge(ctx, bridge.ID, trunkChanID, devChanID); err != nil {
		e.failInboundAnswer(ctx, callID, bridge.ID, devChanID, "add channels to bridge", err)
		return
	}

	now := e.nowSec()
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StateAnswering {
		e.mu.Unlock()
		_ = e.ari.DestroyBridge(ctx, bridge.ID)
		_ = e.ari.HangupChannel(ctx, devChanID, contract.CauseNormalClearing)
		return
	}
	c.BridgeID = bridge.ID
	c.State = contract.StateConnected
	c.AnsweredAt = &now
	c.Version++
	e.markBridgedLocked(callID, e.elapsed())
	record := e.beginRecordingLocked(c)
	sseMsgs := e.allViewsLocked(c)
	e.saveAsyncLocked("completeInboundBridge", store.DomainState)
	e.mu.Unlock()
	if record {
		e.spawnSnoops(callID, trunkChanID)
	}

	for _, m := range sseMsgs {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	e.log.Info("inbound call bridged", "call_id", callID, "phase", "bridge", "dur_us", time.Since(phaseStart).Microseconds())
	e.spawnLogConnectedCodecs(callID, contract.DirectionInbound, bridge.ID, trunkChanID, devChanID)
}

func (e *Engine) failInboundAnswer(ctx context.Context, callID contract.CallID, bridgeID, devChanID, step string, err error) {
	e.log.Warn("inbound bridge setup failed", "call_id", callID, "step", step, "error", err)
	if bridgeID != "" {
		_ = e.ari.DestroyBridge(ctx, bridgeID)
	}
	// endCallLocked owns both hangups, even on cancellation.
	e.mu.Lock()
	c := e.state.Calls[callID]
	var effects postEffects
	if c != nil && c.State == contract.StateAnswering {
		e.endCallLocked(c, contract.EndAnswerFailed, e.now(), &effects)
		e.saveAsyncLocked("failInboundAnswer", store.DomainState)
	}
	e.mu.Unlock()
	e.runEffects(ctx, effects)
}

func (e *Engine) startOutboundDial(ctx context.Context, callID contract.CallID, devChanID, e164 string) {
	if err := e.ari.RingChannel(ctx, devChanID); err != nil {
		e.log.Warn("outbound: failed to ring device leg", "call_id", callID, "error", err)
	}

	trunkChanID := "out-" + string(callID)
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StatePending {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, devChanID, contract.CauseNormalClearing)
		return
	}
	line := e.mobileLine
	// A join token only identifies the call. Recheck the stored destination
	// against the current profile before handing it to Asterisk.
	if !voice.DialTarget(e164) || !e.sameLineLocked() {
		var effects postEffects
		e.endCallLocked(c, contract.EndSetupFailed, e.now(), &effects)
		e.saveAsyncLocked("startOutboundDial", store.DomainState)
		e.mu.Unlock()
		e.runEffects(ctx, effects)
		return
	}
	c.State = contract.StateDialing
	c.TrunkChannelID = trunkChanID
	c.Version++
	e.markOriginateLocked(callID, e.elapsed())
	sseMsgs := e.allViewsLocked(c)
	e.startTimerLocked(callID, e.cfg.OutboundDialTimeout, func() { e.onOutboundDialTimeout(callID) })
	e.saveAsyncLocked("startOutboundDial", store.DomainState)
	e.mu.Unlock()

	for _, m := range sseMsgs {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}

	timeoutSecs := int(e.cfg.OutboundDialTimeout / time.Second)
	if timeoutSecs < 1 {
		timeoutSecs = 1
	}
	params := ari.OriginateParams{
		ChannelID: trunkChanID,
		App:       contract.StasisApp,
		AppArgs:   "outbound," + string(callID),
		Timeout:   timeoutSecs,
	}
	mobileDial(line, e164, &params)
	origCh, err := e.ari.OriginateChannel(ctx, params)
	if err != nil {
		e.log.Warn("outbound: originate trunk leg failed", "call_id", callID, "error", err)
		e.mu.Lock()
		c := e.state.Calls[callID]
		var effects postEffects
		if c != nil && c.State == contract.StateDialing {
			// A lost response can hide an accepted dial. Keep the reserved
			// mobile channel ID so teardown cancels it even before answer.
			e.endCallLocked(c, contract.EndSetupFailed, e.now(), &effects)
			e.saveAsyncLocked("startOutboundDial", store.DomainState)
		} else if c == nil || c.State == contract.StateEnded {
			// The first cancellation may have beaten channel creation.
			effects.hangups = append(effects.hangups, hangupJob{trunkChanID, contract.CauseNormalClearing})
		}
		e.mu.Unlock()
		e.runEffects(ctx, effects)
		return
	}
	createdID := trunkChanID
	if origCh != nil && origCh.ID != "" {
		createdID = origCh.ID
	}
	hangupStale := false
	e.mu.Lock()
	if c := e.state.Calls[callID]; c == nil || c.State != contract.StateDialing {
		hangupStale = true
	} else if createdID != trunkChanID {
		c.TrunkChannelID = createdID
		e.saveAsyncLocked("startOutboundDial", store.DomainState)
	}
	e.mu.Unlock()
	if hangupStale {
		// The call ended (e.g. user hung up or device was revoked) while
		// OriginateChannel was in flight; tear down the newly created trunk leg.
		e.runEffects(ctx, postEffects{hangups: []hangupJob{{createdID, contract.CauseNormalClearing}}})
	}
}

func (e *Engine) handleOutboundTrunkAnswered(ctx context.Context, callID contract.CallID, ch *ari.Channel) {
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.Direction != contract.DirectionOutbound ||
		e.cfg.Mobile == nil || ch.ID != c.TrunkChannelID || endpointFromChannelName(ch.Name) != e.mobileLine.Account {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	if c.State == contract.StateConnected {
		// Duplicate StasisStart for already connected outbound call -> no-op.
		e.mu.Unlock()
		return
	}
	if c.State != contract.StateDialing {
		e.mu.Unlock()
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	if !e.sameLineLocked() {
		var effects postEffects
		e.endCallLocked(c, contract.EndRemoteUnavailable, e.now(), &effects)
		e.saveAsyncLocked("mobileUnavailable", store.DomainState)
		e.mu.Unlock()
		e.runEffects(ctx, effects)
		return
	}
	e.mobileWork++
	defer e.finishMobileWork()
	c.TrunkChannelID = ch.ID
	devChanID := c.DeviceChannelID
	e.markTrunkAnsweredLocked(callID, e.elapsed())
	e.stopTimerLocked(callID)
	e.mu.Unlock()

	if err := e.ari.AnswerChannel(ctx, devChanID); err != nil {
		e.failOutboundConnect(ctx, callID, "", ch.ID, err)
		return
	}
	bridge, err := e.ari.CreateBridge(ctx, e.bridgeType())
	if err != nil {
		e.failOutboundConnect(ctx, callID, "", ch.ID, err)
		return
	}
	if err := e.ari.AddChannelsToBridge(ctx, bridge.ID, devChanID, ch.ID); err != nil {
		e.failOutboundConnect(ctx, callID, bridge.ID, ch.ID, err)
		return
	}

	dialog := e.outboundDialog(ctx, ch.ID)
	now := e.nowSec()
	e.mu.Lock()
	c = e.state.Calls[callID]
	if c == nil || c.State != contract.StateDialing {
		e.mu.Unlock()
		_ = e.ari.DestroyBridge(ctx, bridge.ID)
		_ = e.ari.HangupChannel(ctx, ch.ID, contract.CauseNormalClearing)
		return
	}
	c.BridgeID = bridge.ID
	c.State = contract.StateConnected
	c.AnsweredAt = &now
	c.Version++
	e.armMediaLocked(c, dialog)
	e.markBridgedLocked(callID, e.elapsed())
	record := e.beginRecordingLocked(c)
	sseMsgs := e.allViewsLocked(c)
	e.saveAsyncLocked("handleOutboundTrunkAnswered", store.DomainState)
	e.mu.Unlock()
	if record {
		e.spawnSnoops(callID, ch.ID)
	}

	for _, m := range sseMsgs {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	e.spawnLogConnectedCodecs(callID, contract.DirectionOutbound, bridge.ID, ch.ID, devChanID)
}

func (e *Engine) failOutboundConnect(ctx context.Context, callID contract.CallID, bridgeID, trunkChanID string, err error) {
	e.log.Warn("outbound bridge setup failed", "call_id", callID, "error", err)
	if bridgeID != "" {
		_ = e.ari.DestroyBridge(ctx, bridgeID)
	}
	e.mu.Lock()
	c := e.state.Calls[callID]
	var effects postEffects
	if c != nil && c.State == contract.StateDialing {
		e.endCallLocked(c, contract.EndSetupFailed, e.now(), &effects)
		e.saveAsyncLocked("failOutboundConnect", store.DomainState)
	}
	e.mu.Unlock()
	e.runEffects(ctx, effects)
}

func (e *Engine) handleChannelGone(ctx context.Context, channelID, eventType string, cause int) {
	if store.IsSnoopChannelID(channelID) {
		// A recording's snoop channel going never ends a call.
		return
	}
	e.mu.Lock()
	var c *store.Call
	isTrunk := false
	isDevice := false
	for _, call := range e.state.Calls {
		if !call.State.Active() {
			continue
		}
		if call.TrunkChannelID == channelID {
			c = call
			isTrunk = true
			break
		}
		if call.DeviceChannelID == channelID {
			c = call
			isDevice = true
			break
		}
	}
	if c == nil {
		e.mu.Unlock()
		return
	}

	// Clear the channel ID that is already gone so we don't try to hang it up again.
	if isTrunk {
		c.TrunkChannelID = ""
	}
	if isDevice {
		c.DeviceChannelID = ""
	}

	var reason contract.EndReason
	switch c.Direction {
	case contract.DirectionInbound:
		switch c.State {
		case contract.StateRinging, contract.StateAnswering:
			if isTrunk {
				reason = contract.EndCallerCancelled
			} else if c.State == contract.StateAnswering && c.Assistant != nil {
				// The winner of a screened call hung up before it was
				// connected: back to the assistant.
				var effects postEffects
				e.screeningBackLocked(c, &effects)
				e.saveAsyncLocked("handleChannelGone", store.DomainState)
				e.mu.Unlock()
				e.runEffects(ctx, effects)
				e.log.Info("screened call's join leg went; back to the assistant", "call_id", c.ID, "event", eventType)
				return
			} else {
				reason = contract.EndCancelled
			}
		case contract.StateScreening:
			reason = contract.EndCallerCancelled
		case contract.StateAssistant:
			reason = contract.EndAssistant
			if c.Assistant != nil && c.Assistant.Failed {
				reason = contract.EndAssistantFailed
			}
		case contract.StateConnected:
			reason = contract.EndCompleted
		}
	case contract.DirectionOutbound:
		switch c.State {
		case contract.StatePending:
			reason = contract.EndCancelled
		case contract.StateDialing:
			if isDevice {
				reason = contract.EndCancelled
			} else {
				reason = outboundReasonFromCause(cause)
			}
		case contract.StateConnected:
			reason = contract.EndCompleted
		}
	}

	if reason == "" {
		e.mu.Unlock()
		return
	}

	var effects postEffects
	if c.State == contract.StateConnected {
		e.noteHangupLocked(c.ID, cause)
	}
	e.endCallLocked(c, reason, e.now(), &effects)
	e.saveAsyncLocked("handleChannelGone", store.DomainState)
	e.mu.Unlock()

	e.runEffects(ctx, effects)
	e.log.Info("call ended on channel event",
		"call_id", c.ID, "event", eventType, "cause", cause, "end_reason", reason)
}

// ---------------------------------------------------------------------------
// Timers

func (e *Engine) onRingTimeout(callID contract.CallID) {
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StateRinging {
		e.mu.Unlock()
		return
	}
	var effects postEffects
	e.endCallLocked(c, contract.EndTimeout, e.now(), &effects)
	e.saveAsyncLocked("onRingTimeout", store.DomainState)
	e.mu.Unlock()

	e.runEffects(e.baseCtx, effects)
	e.log.Info("inbound call timed out", "call_id", callID)
}

func (e *Engine) onJoinTimeout(callID contract.CallID) {
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StateAnswering || c.JoinUsed {
		e.mu.Unlock()
		return
	}
	var effects postEffects
	if c.Assistant != nil {
		e.screeningBackLocked(c, &effects) // the winner of a screened call never joined
	} else {
		e.endCallLocked(c, contract.EndAnswerFailed, e.now(), &effects)
	}
	e.saveAsyncLocked("onJoinTimeout", store.DomainState)
	e.mu.Unlock()

	e.runEffects(e.baseCtx, effects)
	e.log.Info("inbound join timed out", "call_id", callID)
}

func (e *Engine) onOutboundJoinTimeout(callID contract.CallID) {
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StatePending || c.JoinUsed {
		e.mu.Unlock()
		return
	}
	var effects postEffects
	e.endCallLocked(c, contract.EndSetupFailed, e.now(), &effects)
	e.saveAsyncLocked("onOutboundJoinTimeout", store.DomainState)
	e.mu.Unlock()

	e.runEffects(e.baseCtx, effects)
	e.log.Info("outbound join timed out", "call_id", callID)
}

func (e *Engine) onOutboundDialTimeout(callID contract.CallID) {
	e.mu.Lock()
	c := e.state.Calls[callID]
	if c == nil || c.State != contract.StateDialing {
		e.mu.Unlock()
		return
	}
	var effects postEffects
	e.endCallLocked(c, contract.EndTimeout, e.now(), &effects)
	e.saveAsyncLocked("onOutboundDialTimeout", store.DomainState)
	e.mu.Unlock()

	e.runEffects(e.baseCtx, effects)
	e.log.Info("outbound dial timed out", "call_id", callID)
}

func (e *Engine) startTimerLocked(callID contract.CallID, d time.Duration, fn func()) {
	e.stopTimerLocked(callID)
	e.timers[callID] = time.AfterFunc(d, func() {
		if e.baseCtx.Err() != nil {
			return
		}
		fn()
	})
}

func (e *Engine) stopTimerLocked(callID contract.CallID) {
	if t, ok := e.timers[callID]; ok {
		t.Stop()
		delete(e.timers, callID)
	}
}

// ---------------------------------------------------------------------------
// Internal state transitions & side effects

type sseCallMsg struct {
	deviceID contract.DeviceID
	view     contract.CallView
}

type pushJob struct {
	target contract.PushTarget
	msg    contract.PushMessage
}

type hangupJob struct {
	channelID string
	cause     int
}

type postEffects struct {
	mobileRelease bool
	sseCalls      []sseCallMsg
	pushes        []pushJob
	hangups       []hangupJob
	bridges       []string
	timings       []gateway.LinkCallTiming
	// Transcripts: events to send after the call events, and recordings
	// to delete.
	transcriptEvents []contract.TranscriptEvent
	recordingDeletes []string
}

func (e *Engine) runEffects(_ context.Context, fx postEffects) {
	if fx.mobileRelease {
		defer e.finishMobileWork()
	}
	for _, m := range fx.sseCalls {
		e.sse.Publish(m.deviceID, contract.EventCall, m.view)
	}
	for _, p := range fx.pushes {
		e.push.Enqueue(e.baseCtx, p.target, p.msg, nil)
	}
	if e.ari != nil && (len(fx.bridges) > 0 || len(fx.hangups) > 0) {
		// Decouple ARI teardown from caller HTTP request cancellation so a
		// disconnecting client cannot leave trunk channels or bridges orphaned.
		actx, cancel := context.WithTimeout(e.baseCtx, 8*time.Second)
		defer cancel()
		for _, brID := range fx.bridges {
			if err := e.ari.DestroyBridge(actx, brID); err != nil {
				e.log.Warn("failed to destroy ARI bridge", "bridge_id", brID, "error", err)
			}
		}
		for _, h := range fx.hangups {
			if err := e.ari.HangupChannel(actx, h.channelID, h.cause); err != nil {
				e.log.Warn("failed to hang up ARI channel", "channel_id", h.channelID, "cause", h.cause, "error", err)
				if e.cfg.Mobile != nil && !errors.Is(err, ari.ErrNotFound) {
					e.retryMobileHangup(h)
				}
			}
		}
	}
	e.queueRecordingDeletes(fx.recordingDeletes)
	if len(fx.transcriptEvents) > 0 {
		e.mu.RLock()
		for _, ev := range fx.transcriptEvents {
			e.publishTranscriptLocked(ev)
		}
		e.mu.RUnlock()
	}
	if e.cfg.OnCallTiming != nil {
		for _, t := range fx.timings {
			e.cfg.OnCallTiming(t)
		}
	}
}

// endCallLocked transitions an active call to StateEnded atomically and
// collects all SSE, push, and ARI cleanup effects to run after releasing e.mu.
func (e *Engine) endCallLocked(c *store.Call, reason contract.EndReason, now time.Time, fx *postEffects) {
	if c.State == contract.StateEnded {
		return
	}
	e.stopTimerLocked(c.ID)
	if g := e.mediaGate; g != nil && g.call == c.ID {
		g.timer.Stop()
		e.mediaGate = nil
	}
	c.AudioPending = false
	if !fx.mobileRelease {
		e.mobileWork++
		fx.mobileRelease = true
		e.mobileLine = gateway.Line{}
	}
	endedAt := now.Truncate(time.Second)
	c.State = contract.StateEnded
	c.EndReason = reason
	c.RingExpiresAt = nil
	c.EndedAt = &endedAt
	c.Version++
	e.pixelCallEndedLocked(c.ID, now)

	for devID, st := range c.Devices {
		if st == contract.DeviceRinging {
			c.Devices[devID] = contract.DeviceCleared
			e.queueEndedPushLocked(devID, c, contract.PushEndReason(reason), now, fx)
		}
	}
	settleSentDevicesLocked(c)
	fx.sseCalls = append(fx.sseCalls, e.allViewsLocked(c)...)

	if c.BridgeID != "" {
		fx.bridges = append(fx.bridges, c.BridgeID)
		c.BridgeID = ""
	}
	if c.DeviceChannelID != "" {
		fx.hangups = append(fx.hangups, hangupJob{channelID: c.DeviceChannelID, cause: contract.CauseNormalClearing})
		c.DeviceChannelID = ""
	}
	if c.TrunkChannelID != "" {
		cause := contract.CauseNormalClearing
		if c.Direction == contract.DirectionInbound {
			// assistant_failed before the assistant answered is busy (17),
			// after it a normal end (16).
			cause = contract.InboundTrunkHangupCause(reason, c.Assistant != nil)
		}
		if cause > 0 {
			fx.hangups = append(fx.hangups, hangupJob{channelID: c.TrunkChannelID, cause: cause})
		}
		c.TrunkChannelID = ""
	}
	if a := c.Assistant; a != nil && a.ChannelID != "" {
		fx.hangups = append(fx.hangups, hangupJob{channelID: a.ChannelID, cause: contract.CauseNormalClearing})
		a.ChannelID = ""
	}
	if r := e.assistants[c.ID]; r != nil {
		// A prepared session is abandoned, a running one stops.
		e.putThroughAnswerLocked(r, false)
		r.cancel()
	}
	e.dropLiveTranscriptLocked(c.ID)
	if t := e.finishCallTraceLocked(c.ID, reason, now); t != nil {
		fx.timings = append(fx.timings, *t)
	}
	e.recordHistoryLocked(c, now)
	e.finishRecordingLocked(c, now, fx)
	if ev := e.settleAssistantTranscriptLocked(c.ID); ev != nil {
		fx.transcriptEvents = append(fx.transcriptEvents, *ev)
	}
}

// recordHistoryLocked adds the ended call c to the shared call history,
// with the device relations and the handling device's name as they are now,
// and applies the history's retention. Every path that ends a call comes
// through here (endCallLocked, or the inbound calls that are created ended).
func (e *Engine) recordHistoryLocked(c *store.Call, now time.Time) {
	if c.State != contract.StateEnded {
		return
	}
	e.state.AddHistory(store.NewHistoryRecord(c, e.deviceNameLocked(c.OwnerDeviceID)))
	e.state.PruneHistory(now)
	e.markDirtyLocked(store.DomainHistory)
	e.orphanTranscriptsLocked()
}

// backfillHistoryLocked records ended calls that have no history entry yet:
// those that ended before the service kept a history.
func (e *Engine) backfillHistoryLocked() {
	for _, c := range e.state.Calls {
		if c.State == contract.StateEnded && c.EndedAt != nil && !e.state.HasHistory(c.ID) {
			e.state.AddHistory(store.NewHistoryRecord(c, e.deviceNameLocked(c.OwnerDeviceID)))
		}
	}
}

func (e *Engine) deviceNameLocked(id contract.DeviceID) string {
	if id == "" {
		return ""
	}
	if d := e.state.Devices[id]; d != nil {
		return d.Name
	}
	return ""
}

// queueEndedPushLocked tells Android device devID that call c stopped
// ringing there. Once the assistant has put c through, the ring that stops
// is the screened one: its call.ended is screened too (contract 4.16), its
// own delivery apart from the first ring's call.ended, so the dispatcher
// doesn't drop it as a repeat and the phone ends the screened ring.
func (e *Engine) queueEndedPushLocked(devID contract.DeviceID, c *store.Call, reason contract.PushEndReason, now time.Time, fx *postEffects) {
	d := e.state.Devices[devID]
	if d == nil || d.Revoked || !d.Enabled || !d.Push.Registered {
		return
	}
	if !d.Push.Provider.Supports(contract.PushCallEnded) {
		return
	}
	fx.pushes = append(fx.pushes, pushJob{
		target: contract.PushTarget{
			DeviceID:    d.ID,
			Provider:    d.Push.Provider,
			Token:       d.Push.Token,
			Environment: d.Push.Environment,
		},
		msg: endedPush(c, reason, now),
	})
}

// endedPush is c's call.ended: the screened ring's once the assistant has
// put c through. Either carries the ring it ends, c's ring now (the phone
// rang for that ring), so a late one can't end a later ring.
func endedPush(c *store.Call, reason contract.PushEndReason, now time.Time) contract.PushMessage {
	if c.Assistant != nil && c.Assistant.Screened {
		return contract.NewScreenedEndedPush(c.ID, c.Ring(), reason, now)
	}
	return contract.NewEndedPush(c.ID, reason, now)
}

func (e *Engine) removeDeviceFromRingingLocked(deviceID contract.DeviceID, fx *postEffects) {
	now := e.now()
	for _, c := range e.state.Calls {
		if c.Direction != contract.DirectionInbound || !c.State.Ringing() {
			continue
		}
		if c.Devices[deviceID] != contract.DeviceRinging {
			continue
		}
		c.Devices[deviceID] = contract.DeviceCleared
		c.Version++
		if !e.hasRingingDeviceLocked(c) && c.State == contract.StateScreening {
			e.screeningBackLocked(c, fx)
			continue
		}
		if !e.hasRingingDeviceLocked(c) && c.Assistant == nil && e.assistants[c.ID] != nil {
			// The assistant will answer at its time: the call goes on.
			continue
		}
		if !e.hasRingingDeviceLocked(c) {
			e.endCallLocked(c, noRingingDeviceReason(c), now, fx)
		}
	}
}

// noRingingDeviceReason is why a call that no phone rings any more ends:
// declined when a phone declined it, else no_devices.
func noRingingDeviceReason(c *store.Call) contract.EndReason {
	for _, st := range c.Devices {
		if st == contract.DeviceDeclined {
			return contract.EndDeclined
		}
	}
	return contract.EndNoDevices
}

func (e *Engine) endOwnedCallOnRevokeLocked(deviceID contract.DeviceID, fx *postEffects) {
	now := e.now()
	for _, c := range e.state.Calls {
		if !c.State.Active() || c.OwnerDeviceID != deviceID {
			continue
		}
		reason := contract.EndCancelled
		if c.State == contract.StateConnected {
			reason = contract.EndCompleted
		}
		e.endCallLocked(c, reason, now, fx)
	}
}

func (e *Engine) hasRingingDeviceLocked(c *store.Call) bool {
	for devID, st := range c.Devices {
		if st != contract.DeviceRinging {
			continue
		}
		d := e.state.Devices[devID]
		if d != nil && !d.Revoked && d.Enabled {
			return true
		}
	}
	return false
}

// isDeviceStillRinging reports whether ring of call callID still rings
// deviceID: a call.incoming push for it is still worth sending. A retry of
// the first ring's push is not, once the put-through rings the phone
// again: that is another ring (contract/ring.go), with its own push.
func (e *Engine) isDeviceStillRinging(callID contract.CallID, deviceID contract.DeviceID, ring int) bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	c := e.state.Calls[callID]
	if c == nil || !c.State.Ringing() || c.Ring() != ring {
		return false
	}
	d := e.state.Devices[deviceID]
	if d == nil || d.Revoked || !d.Enabled {
		return false
	}
	return c.Devices[deviceID] == contract.DeviceRinging
}

func (e *Engine) activeCallLocked() *store.Call {
	for _, c := range e.state.Calls {
		if c.State.Active() {
			return c
		}
	}
	return nil
}

// allViewsLocked is c's call event for every phone that sees it: never a
// disabled or revoked one, whose stream may still be open (the screening's
// name and reason are private, call-service-api.md 8).
func (e *Engine) allViewsLocked(c *store.Call) []sseCallMsg {
	out := make([]sseCallMsg, 0, len(c.Devices))
	for devID := range c.Devices {
		if !e.deviceActiveLocked(devID) {
			continue
		}
		if v, ok := c.ViewFor(devID); ok {
			out = append(out, sseCallMsg{deviceID: devID, view: v})
		}
	}
	return out
}

func (e *Engine) spawnLogConnectedCodecs(callID contract.CallID, dir contract.Direction, bridgeID, trunkChanID, devChanID string) {
	if e.baseCtx.Err() != nil {
		return
	}
	e.wg.Add(1)
	go func() {
		defer e.wg.Done()
		e.logConnectedCodecs(e.baseCtx, callID, dir, bridgeID, trunkChanID, devChanID)
	}()
}

func (e *Engine) logConnectedCodecs(ctx context.Context, callID contract.CallID, dir contract.Direction, bridgeID, trunkChanID, devChanID string) {
	cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	technology := e.connectedBridgeTechnology(cctx, bridgeID, trunkChanID, devChanID)
	// Read live channel formats. ARI channel snapshots can predate bridge setup.
	const native = "CHANNEL(audionativeformat)"
	const read = "CHANNEL(audioreadformat)"
	const write = "CHANNEL(audiowriteformat)"
	trunk, _ := e.ari.GetChannelVariables(cctx, trunkChanID, native, read, write)
	dev, _ := e.ari.GetChannelVariables(cctx, devChanID, native, read, write)
	codec := func(vars map[string]string, key string) string {
		if v := vars[key]; v != "" {
			return v
		}
		return "unknown"
	}
	e.log.Info("call connected",
		"call_id", callID,
		"direction", dir,
		"bridge_technology", technology,
		"trunk_native", codec(trunk, native),
		"trunk_read", codec(trunk, read),
		"trunk_write", codec(trunk, write),
		"device_native", codec(dev, native),
		"device_read", codec(dev, read),
		"device_write", codec(dev, write),
		"carrier_codec", "unknown",
	)
}

func (e *Engine) connectedBridgeTechnology(ctx context.Context, bridgeID, trunkChanID, devChanID string) string {
	// ARI acknowledges addChannel before both channel threads necessarily join.
	ctx, cancel := context.WithTimeout(ctx, 250*time.Millisecond)
	defer cancel()
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for {
		bridge, err := e.ari.GetBridge(ctx, bridgeID)
		if err != nil {
			return "unknown"
		}
		if bridge.Technology != "" && slices.Contains(bridge.Channels, trunkChanID) && slices.Contains(bridge.Channels, devChanID) {
			return bridge.Technology
		}
		select {
		case <-ctx.Done():
			return "unknown"
		case <-ticker.C:
		}
	}
}

// lockForRead takes e.mu for a read path that prunes: shared while nothing
// has expired, else exclusive after pruning. It returns the unlock.
func (e *Engine) lockForRead() func() {
	e.mu.RLock()
	if !e.pruneDueLocked(e.now()) {
		return e.mu.RUnlock
	}
	e.mu.RUnlock()
	e.mu.Lock()
	e.pruneLocked(e.now())
	return e.mu.Unlock
}

// ---------------------------------------------------------------------------
// Helpers

func endpointFromChannelName(name string) string {
	// Channel names look like "PJSIP/dev-<32hex>-00000001".
	if !strings.HasPrefix(name, "PJSIP/") {
		return ""
	}
	rest := strings.TrimPrefix(name, "PJSIP/")
	idx := strings.LastIndexByte(rest, '-')
	if idx <= 0 {
		return rest
	}
	return rest[:idx]
}

func redactRemote(r contract.RemoteParty) string {
	switch r.Presentation {
	case contract.PresentationAllowed:
		return contract.RedactNumber(r.Number)
	case contract.PresentationRestricted:
		return "(withheld)"
	default:
		return "(none)"
	}
}

func outboundReasonFromCause(cause int) contract.EndReason {
	switch cause {
	case contract.CauseUserBusy: // 17
		return contract.EndRemoteBusy
	case 18, contract.CauseNoAnswer: // 18 no user responding, 19 no answer
		return contract.EndTimeout
	default:
		return contract.EndRemoteUnavailable
	}
}

func numberRefusalMessage(code contract.ErrorCode) string {
	switch code {
	case contract.ErrNumberEmergency:
		return "emergency numbers cannot be called from Link; use the phone dialer"
	case contract.ErrNumberPremium:
		return "premium-rate numbers cannot be called from Link"
	case contract.ErrNumberInternational, contract.ErrNumberNotAllowed:
		return "this destination is not allowed by the dialing profile"
	default:
		return "invalid phone number"
	}
}
