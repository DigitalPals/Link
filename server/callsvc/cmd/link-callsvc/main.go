package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	_ "time/tzdata"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/httpapi"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/setuppage"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
	"github.com/DigitalPals/link/server/callsvc/internal/trunk"
	"github.com/DigitalPals/link/server/callsvc/internal/voicepreview"
	"github.com/DigitalPals/link/server/callsvc/internal/whatsapp"
	"github.com/DigitalPals/link/server/sms"
)

var version = "0.1.0"

// whatsAppBridgeSocket is link-whatsapp's fixed root-only Unix bridge socket.
// Never overridden by flags or environment variables in production; kept as a
// package var solely so in-package daemon tests can substitute a temp socket.
var whatsAppBridgeSocket = contract.WhatsAppBridgeSocket

func main() {
	if len(os.Args) < 2 {
		printUsage()
		os.Exit(2)
	}
	cmd := os.Args[1]
	args := os.Args[2:]

	var err error
	switch cmd {
	case "serve":
		err = runServe(args)
	case "gateway":
		err = runGateway(args)
	case "health":
		err = runHealth(args)
	case "pairing":
		err = runPairing(args)
	case "enroll":
		err = runEnroll(args)
	case "device":
		err = runDevice(args)
	case "calls":
		err = runCalls(args)
	case "worker":
		err = runWorker(args)
	case "sms":
		err = runSMS(args)
	case "app":
		err = runApp(args)
	case "receptionist":
		err = runReceptionist(args)
	case "backup":
		err = runBackup(args)
	case "version", "-v", "--version":
		fmt.Println(version)
		return
	case "-h", "--help", "help":
		printUsage()
		return
	default:
		fmt.Fprintf(os.Stderr, "unknown command: %s\n", cmd)
		printUsage()
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "link-callsvc: %v\n", err)
		os.Exit(1)
	}
}

func printUsage() {
	fmt.Fprintln(os.Stderr, `Usage: link-callsvc <command> [options]

Commands:
  serve                         Run the call service daemon
  gateway status                Check the selected Pixel (local only)
  gateway sample                Read fresh background evidence (local only)
  gateway watch                 Why calls can't go through the Pixel, and the last 48 hours (local only)
  gateway timing                Ring stages, two-way audio, jitter, gaps and drops by direction (local only)
  health                        Show local service health
  enroll --name <name>          Create a one-time enrollment code and QR URI
  pairing reset                 Clear the pairing PIN without signing out any phones
  device list                   List enrolled devices
  device disable <id>           Disable a device
  device enable <id>            Enable a device
  device rename <id> --name <n> Rename a device
  device revoke <id>            Revoke a device permanently
  calls                         List recent calls (numbers redacted)
  worker token                  Make a new transcription worker token, printed once (replaces the old one)
  sms [list|sync]               Show SMS status / redacted metadata or sync inbox
  app publish [--app link|gateway] --apk <path> --version-code <n> --version-name <s> [--notes-file <f>] [--force]
                                Publish an APK for in-app updates: the Link app's (default)
                                or Link Gateway's, served only to the paired Pixel
  app show [--app link|gateway] Show the published release
  receptionist selftest --caller <wav> [--out <dir>]
                                Live AI receptionist test on two Asterisk media channels:
                                no trunk, no phones; writes the report and conversation
  backup record --outcome ok|failed [--at <time>] [--size <bytes>] [--duration <s>]
                                Record a Proxmox backup of this container for the apps
                                (run by the node's vzdump hook, deploy/pve-backup-hook.sh)
  version                       Print service version`)
}

// ---------------------------------------------------------------------------
// Daemon

type ariSecrets struct {
	URL      string `json:"url"`
	Username string `json:"username"`
	Password string `json:"password"`
}

type apnsSecrets struct {
	TeamID         string `json:"team_id"`
	KeyID          string `json:"key_id"`
	BundleID       string `json:"bundle_id"`
	PrivateKeyPath string `json:"private_key_path"`
}

func runServe(args []string) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	return runServeContext(ctx, args)
}

func runServeContext(ctx context.Context, args []string) error {
	if contract.ActiveDialingProfile() == "" {
		return errors.New("invalid LINK_DIALING_PROFILE: expected nl-odido, nl-generic or be-generic")
	}
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	listenAddr := fs.String("listen", fmt.Sprintf(":%d", contract.DefaultAPIPort), "HTTPS listen address for the device API")
	apiBaseURL := fs.String("api-base-url", envOr("LINK_API_BASE_URL", ""), "Public LAN https://host:port advertised in enrollment QR URIs")
	// The device API's other addresses (its Tailscale address and name):
	// the phones learn them and the TLS certificate names them.
	extraAddresses := routerSetting(os.Getenv(apiAddressesEnv))
	extraFlags := false
	fs.Func("api-address", "Another https://host:port of the device API, such as its Tailscale address (repeatable); phones learn them and the certificate names them; default "+apiAddressesEnv+" (comma-separated)", func(value string) error {
		if !extraFlags {
			extraAddresses, extraFlags = nil, true
		}
		extraAddresses = append(extraAddresses, value)
		return nil
	})
	setupListen := fs.String("setup-listen", envOr(setupListenEnv, defaultSetupListen), "Plain HTTP listen address of the setup page (home network and Tailscale only), or off")
	adminSocket := fs.String("admin-socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Unix domain socket path for the admin API")
	stateDir := fs.String("state-dir", envOr("LINK_STATE_DIR", contract.DefaultStateDir), "Persistent state directory (0700)")
	ariURL := fs.String("ari-url", envOr("LINK_ARI_URL", contract.DefaultARIURL), "Loopback Asterisk ARI URL")
	ariSecretFile := fs.String("ari-secret-file", envOr("LINK_ARI_SECRET_FILE", "/etc/link/secrets/callsvc/ari.json"), "Root-only JSON file with ARI username/password")
	sipEndpointsPath := fs.String("sip-endpoints-file", envOr("LINK_SIP_ENDPOINTS_FILE", "/etc/link/secrets/asterisk/mobile_endpoints.conf"), "Asterisk PJSIP mobile endpoints include path")
	sipGroup := fs.String("sip-endpoints-group", envOr("LINK_SIP_ENDPOINTS_GROUP", "asterisk"), "Group owner for mobile_endpoints.conf")
	gatewayNumber := fs.String(gatewayNumberFlag, os.Getenv(gatewayNumberEnv), "Optional: the Gateway Pixel's own SIM number, which Link's test text goes to; never logged")
	apnsConfigPath := fs.String("apns-config", envOr("LINK_APNS_CONFIG", "/etc/link/secrets/callsvc/apns.json"), "Optional APNs VoIP config JSON")
	fcmServiceAccount := fs.String("fcm-service-account", envOr("LINK_FCM_SERVICE_ACCOUNT", "/etc/link/secrets/callsvc/fcm-service-account.json"), "Optional FCM service account JSON")
	smsPollInterval := fs.Duration("sms-poll-interval", contract.SMSPollInterval, "Interval between Pixel SMS inbox syncs")
	recordingDir := fs.String("recording-dir", envOr("LINK_RECORDING_DIR", engine.DefaultRecordingDir), "Asterisk's stored recordings directory, read to serve call audio to the transcription worker")
	asteriskBin := fs.String("asterisk-bin", envOr("LINK_ASTERISK_BIN", "asterisk"), "Asterisk CLI used for Pixel registration checks and graceful restarts")
	lineCheckInterval := fs.Duration("line-check-interval", contract.LineCheckInterval, "Interval between line checks (Pixel registration, ARI, SMS)")
	lineDownAfter := fs.Duration("line-down-after", contract.LineDownAfter, "How long a line issue must last before the phones get a line.status down push")
	openaiKeyFile := fs.String("openai-key-file", envOr("LINK_OPENAI_KEY_FILE", receptionist.DefaultOpenAIKeyFile), "Root-only file with the OpenAI API key for the AI receptionist; without it the receptionist is unavailable")
	openaiModels := fs.String(openaiModelsFlag, envOr(openaiModelsEnv, ""), "Comma-separated OpenAI Realtime models tried in order (default "+strings.Join(receptionist.DefaultModels, ",")+")")
	openaiAPIVersion := fs.String(openaiAPIVersionFlag, envOr(openaiAPIVersionEnv, ""), "OpenAI Realtime API version on "+receptionist.LiveAPIHost+": "+strings.Join(receptionist.AllowedLiveAPIVersions, ", ")+" (default "+receptionist.DefaultLiveAPIVersion+")")
	openaiCheckInterval := fs.String(openaiCheckIntervalFlag, envOr(openaiCheckIntervalEnv, ""), "Interval between setup-only OpenAI health checks when enabled (30s..1h, default 5m)")
	lineRestoredAfter := fs.Duration("line-restored-after", contract.LineRestoredAfter, "How long a line issue must be gone before the phones get a line.status restored push")
	route := choice{name: "voice-route"}
	texts := choice{name: "sms-route"}
	fs.Func("sms-route", "Enable Pixel Gateway SMS (pixel)", texts.set)
	fs.Func("voice-route", "Enable Pixel Gateway calling (pixel)", route.set)
	var pixelIP string
	fs.Func("pixel-ip", "Reserved Pixel LAN address", func(value string) error {
		if pixelIP != "" {
			return voiceErr("--pixel-ip set more than once")
		}
		if value == "" {
			return voiceErr("--pixel-ip must not be empty")
		}
		pixelIP = value
		return nil
	})
	// Required with --pixel-ip. The environment form lives in its own drop-in,
	// so a rewritten Gateway drop-in can't lose it.
	routers := routerSetting(os.Getenv("LINK_TAILSCALE_ROUTERS"))
	routerFlags := false
	fs.Func("tailscale-router", "LAN address of a Tailscale subnet router that rewrites remote phones to its own address (repeatable), or none; required with --pixel-ip; default LINK_TAILSCALE_ROUTERS; Gateway pairing refuses it", func(value string) error {
		if !routerFlags {
			routers, routerFlags = nil, true
		}
		routers = append(routers, value)
		return nil
	})
	// Phone management's not-home list (phones.go), apart from the
	// Gateway's. Unset: adding phones from the apps is refused.
	phoneRouters := routerSetting(os.Getenv(phonesNotHomeEnv))
	phoneRouterFlags := false
	fs.Func(phonesNotHomeFlag, "LAN address of a Tailscale subnet router that rewrites remote phones to its own address (repeatable), or none; default "+phonesNotHomeEnv+"; without it the apps can't add phones (home LAN only, failing closed)", func(value string) error {
		if !phoneRouterFlags {
			phoneRouters, phoneRouterFlags = nil, true
		}
		if value == "" {
			return fmt.Errorf("%w: must not be empty", errPhonesNotHome)
		}
		phoneRouters = append(phoneRouters, value)
		return nil
	})
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 0 {
		return voiceErr("unexpected positional arguments")
	}
	home, err := readNetwork()
	if err != nil {
		return err
	}
	resolvedBaseURL := strings.TrimSpace(*apiBaseURL)
	if resolvedBaseURL == "" {
		resolvedBaseURL = home.detectAPIBaseURL(*listenAddr)
	} else if !strings.HasPrefix(resolvedBaseURL, "https://") || len(hostsFromURL(resolvedBaseURL)) == 0 {
		return errors.New("invalid --api-base-url (must be https://host[:port])")
	}
	if home.configured {
		resolvedBaseURL, err = contract.NormalizeServerAddress(resolvedBaseURL)
		if err != nil {
			return errors.New("invalid LINK_API_BASE_URL for LINK_HOME_LAN")
		}
	}
	serverAddresses, tlsHosts, err := apiAddresses(resolvedBaseURL, extraAddresses)
	if err != nil {
		return err
	}
	if err := home.setServers(resolvedBaseURL, serverAddresses); err != nil {
		return err
	}
	gw, err := home.gatewayStartup(route.selected, texts.selected, pixelIP)
	if err != nil {
		return err
	}
	if !gw.pixel.IsValid() && routerFlags {
		return voiceErr("--tailscale-router requires --pixel-ip")
	}
	away, phonesAway, err := home.exclusions(gw.pixel, routers, phoneRouters)
	if err != nil {
		return err
	}
	openaiCfg, err := parseOpenAIConfig(*openaiModels, *openaiAPIVersion, *openaiCheckInterval)
	if err != nil {
		return err
	}

	options := &slog.HandlerOptions{Level: slog.LevelInfo}
	if route.selected {
		options.ReplaceAttr = privateVoiceLog
	}
	logger := slog.New(slog.NewJSONHandler(os.Stdout, options))
	slog.SetDefault(logger)

	if strings.HasPrefix(resolvedBaseURL, "https://127.0.0.1:") {
		logger.Warn("no home LAN interface detected; set --api-base-url or LINK_API_BASE_URL for enrollment", "api_base_url", resolvedBaseURL)
	}
	fileStore, st, err := store.OpenForService(*stateDir, home.configured)
	if err != nil {
		return fmt.Errorf("open state: %w", err)
	}
	tlsMat, err := tlsutil.LoadOrCreate(*stateDir, tlsHosts)
	if err != nil {
		return fmt.Errorf("tls setup: %w", err)
	}
	if tlsMat.Reissued {
		logger.Info("tls certificate re-issued with the same key to name every server address; the old one is tls.crt.previous", "spki_pin", tlsMat.SPKIPin, "hosts", tlsHosts)
	}
	if len(tlsMat.Unnamed) > 0 {
		logger.Warn("tls certificate doesn't name every server address and its key isn't one Link can sign with; phones check only the pin", "unnamed", tlsMat.Unnamed)
	}
	logger.Info("tls certificate ready", "spki_pin", tlsMat.SPKIPin, "api_base_url", resolvedBaseURL, "server_addresses", serverAddresses)

	ariClient, err := loadARIClient(*ariURL, *ariSecretFile, logger)
	if err != nil {
		return err
	}

	assistant, speak, suggest := loadOpenAIWithConfig(*openaiKeyFile, ariClient.BaseURL(), openaiCfg, logger)

	var probe engine.TrunkProbe
	var selected engine.MobileVoice
	// After a crash the engine needs the saved channel IDs to cancel
	// unfinished calls when ARI reconnects.
	slot, closeGateway, err := openGateway(gw,
		func() (*gateway.VoiceSetup, error) { return voiceSetup(gw.pixel, *asteriskBin, *stateDir) },
		func(pixel netip.Addr, voice *gateway.VoiceSetup) (*gateway.Slot, func(), error) {
			return gateway.StartWithListener(gatewayDir, home.gatewayServer(), home.prefix.String(), pixel, voice, gatewayListen)
		}, logger)
	if err != nil {
		return err
	}
	defer closeGateway()
	var onCallTiming func(gateway.LinkCallTiming)
	var onQuality func(*gateway.QualityRef, contract.Platform, contract.CallQuality)
	if route.selected {
		voice := slot.Voice()
		selected, probe = voice, voice
		onCallTiming = slot.RecordCall
		onQuality = slot.RecordHandset
	}

	senders := loadPushSenders(*apnsConfigPath, *fcmServiceAccount, logger)
	for _, s := range senders {
		// FCM: fetch the OAuth token now and keep it fresh, so no push
		// waits for Google's token endpoint. Close stops that after the
		// engine (deferred earlier, so it runs later).
		if w, ok := s.(interface{ WarmToken(context.Context) error }); ok {
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
				defer cancel()
				if err := w.WarmToken(ctx); err != nil {
					logger.Warn("push token warm-up failed; retrying in the background", "provider", s.Provider(), "error", err)
				}
			}()
		}
		if c, ok := s.(interface{ Close() error }); ok {
			defer c.Close()
		}
	}
	var smsProvider sms.AttemptProvider
	if texts.selected {
		smsProvider = slot.SelectSMS()
	}

	var sipWriter *sipconf.Writer
	if *sipEndpointsPath != "" {
		sipWriter = &sipconf.Writer{
			Path:      *sipEndpointsPath,
			GroupName: *sipGroup,
		}
	}

	var gatewayService engine.GatewayService // A nil *Slot must stay a nil interface.
	var gatewayVersion func() string
	if slot != nil {
		gatewayService = slot
		gatewayVersion = func() string { return slot.Status().AppVersion }
	}
	astCtl := trunk.Asterisk{Binary: *asteriskBin}
	// A restart from an app (POST /v1/server/restart) ends serve like a
	// SIGTERM: a graceful shutdown, then systemd starts it again
	// (Restart=always).
	ctx, restartServe := context.WithCancel(ctx)
	defer restartServe()
	waBridge := whatsapp.NewClient(whatsAppBridgeSocket, whatsapp.WithLogger(logger))
	eng := engine.New(
		engine.Config{
			Version:                 version,
			APIBaseURL:              resolvedBaseURL,
			ConsoleEnrollmentAtHome: home.configured,
			SPKIPin:                 tlsMat.SPKIPin,
			Mobile:                  selected,
			SMSProvider:             smsProvider,
			SMSPollInterval:         *smsPollInterval,
			TrunkProbe:              probe,
			Gateway:                 gatewayService,
			LineCheckInterval:       *lineCheckInterval,
			LineDownAfter:           *lineDownAfter,
			LineRestoredAfter:       *lineRestoredAfter,
			OnCallTiming:            onCallTiming,
			OnHandsetQuality:        onQuality,
			Logger:                  logger,
			Recorder:                ariClient,
			RecordingDir:            *recordingDir,
			Assistant:               assistant,
			OpenAICheckInterval:     openaiCfg.CheckInterval,
			RestartCallService: func() {
				logger.Info("restarting link-callsvc for an app")
				restartServe()
			},
			RestartAsterisk:      astCtl.RestartGracefully,
			AbortAsteriskRestart: astCtl.AbortShutdown,
			GatewayVersion:       gatewayVersion,
			WhatsApp:             waBridge,
			WhatsAppSuggest:      suggest,
		},
		fileStore,
		st,
		ariClient,
		senders,
		sipWriter,
	)
	defer eng.Close()
	eng.StartSMSPoller()
	eng.StartLineWatch()
	eng.StartWhatsAppLoop()

	deviceOptions := []httpapi.DeviceOption{httpapi.WithHomeLAN(home.prefix), httpapi.WithAndroidReleases(apprelease.New(*stateDir)),
		httpapi.WithGatewayReleases(apprelease.NewGateway(*stateDir))}
	if len(serverAddresses) > 0 {
		deviceOptions = append(deviceOptions, httpapi.WithServerAddresses(serverAddresses))
	}
	if speak != nil {
		deviceOptions = append(deviceOptions, httpapi.WithVoicePreviews(voicepreview.New(*stateDir, speak)))
	}
	if phonesAway != nil {
		deviceOptions = append(deviceOptions, httpapi.WithPhonesNotHome(phonesAway))
	} else {
		logger.Warn("phone management's not-home list is not set; the apps can't add phones until " + phonesNotHomeEnv + " or --" + phonesNotHomeFlag + " is set")
	}
	adminHandler := httpapi.NewAdminHandler(eng)
	if slot != nil {
		slot.Notify(eng.NotifyGateway)
		slot.OnMediaReady(eng.MediaReady)
		slot.OnSpam(eng.SuspectedSpam)                  // Suspected spam labels from the Gateway's reports.
		eng.OnBatteryCare(slot.SetBatteryCare)          // The charge limit in the Gateway's challenge.
		slot.Releases(apprelease.NewGateway(*stateDir)) // Gateway updates, apart from the Link app's.
		remoteControl(slot, eng, *gatewayNumber, logger)
		deviceOptions = append(deviceOptions, httpapi.WithGateway(slot, away...))
		adminHandler = gatewayHandler(adminHandler, slot)
	}
	deviceHandler, err := httpapi.NewDeviceHandler(eng, deviceOptions...)
	if err != nil {
		return err
	}

	// Start Admin Unix socket server (0600).
	if err := os.MkdirAll(filepath.Dir(*adminSocket), 0o700); err != nil {
		return fmt.Errorf("admin socket dir: %w", err)
	}
	_ = os.Remove(*adminSocket)
	adminLis, err := net.Listen("unix", *adminSocket)
	if err != nil {
		return fmt.Errorf("listen admin socket: %w", err)
	}
	if err := os.Chmod(*adminSocket, 0o600); err != nil {
		_ = adminLis.Close()
		return fmt.Errorf("chmod admin socket: %w", err)
	}
	defer func() {
		_ = adminLis.Close()
		_ = os.Remove(*adminSocket)
	}()

	adminSrv := &http.Server{
		Handler:           adminHandler,
		ReadHeaderTimeout: 5 * time.Second,
	}

	// Start Device HTTPS server with TLSConfig + ServeTLS so net/http enables HTTP/2
	// ALPN (h2) and phones can multiplex /v1/events SSE with API calls over one connection.
	rawLis, err := net.Listen("tcp", *listenAddr)
	if err != nil {
		return fmt.Errorf("listen device api: %w", err)
	}
	defer rawLis.Close()

	deviceSrv := &http.Server{
		Handler:           deviceHandler,
		TLSConfig:         tlsMat.ServerTLSConfig(),
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	deviceSrv.RegisterOnShutdown(eng.SSE().CloseAll)

	// Run ARI WebSocket loop in background.
	go ariClient.RunEvents(ctx, ari.EventCallbacks{
		OnConnect:    eng.OnARIConnect,
		OnDisconnect: eng.OnARIDisconnect,
		OnEvent:      eng.HandleARIEvent,
	})

	errCh := make(chan error, 2)
	go func() {
		logger.Info("admin api listening", "socket", *adminSocket)
		if err := adminSrv.Serve(adminLis); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- fmt.Errorf("admin server: %w", err)
		}
	}()
	go func() {
		logger.Info("device api listening", "addr", *listenAddr)
		if err := deviceSrv.ServeTLS(rawLis, "", ""); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- fmt.Errorf("device server: %w", err)
		}
	}()

	stopSetup := serveSetupPage(*setupListen, setuppage.Config{
		HomeLAN:         home.prefix,
		Releases:        apprelease.New(*stateDir),
		Status:          func() setuppage.Status { return setupStatus(eng.AdminHealth(), eng.PairingStatus().Mode) },
		SPKIPin:         tlsMat.SPKIPin,
		ServerAddresses: serverAddresses,
		Hosts:           tlsHosts,
		NotHome:         phonesAway,
		Version:         version,
	}, logger)
	defer stopSetup()

	if phonesAway != nil {
		stopDiscovery := home.advertisePhones(resolvedBaseURL, rawLis.Addr().(*net.TCPAddr), logger)
		defer stopDiscovery()
	}

	select {
	case <-ctx.Done():
		logger.Info("shutting down link-callsvc")
	case err := <-errCh:
		return err
	}

	shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = deviceSrv.Shutdown(shutCtx)
	_ = adminSrv.Shutdown(shutCtx)
	return nil
}

func loadARIClient(defaultURL, secretPath string, logger *slog.Logger) (*ari.HTTPClient, error) {
	raw, err := os.ReadFile(secretPath)
	if err != nil {
		return nil, fmt.Errorf("read ARI credentials %s: %w", secretPath, err)
	}
	var sec ariSecrets
	if err := json.Unmarshal(raw, &sec); err != nil {
		return nil, fmt.Errorf("decode ARI credentials %s: %w", secretPath, err)
	}
	baseURL := sec.URL
	if baseURL == "" {
		baseURL = defaultURL
	}
	return ari.NewHTTPClient(ari.Config{
		BaseURL:  baseURL,
		Username: sec.Username,
		Password: sec.Password,
		App:      contract.StasisApp,
		Logger:   logger,
	})
}

// loadAssistant reads the OpenAI key once at start. Without a usable key
// the receptionist is unavailable and calls behave as before; it logs one
// line, never the key.
func loadAssistant(keyPath, asteriskHTTP string, logger *slog.Logger) engine.Assistant {
	a, _ := loadOpenAI(keyPath, asteriskHTTP, logger)
	return a
}

// loadOpenAI is loadAssistant with the voice samples of the settings
// (GET /v1/assistant/voices/{voice_id}/preview), which use the same key and
// are nil with the assistant.
func loadOpenAI(keyPath, asteriskHTTP string, logger *slog.Logger) (engine.Assistant, voicepreview.Generator) {
	a, speak, _ := loadOpenAIWithConfig(keyPath, asteriskHTTP, defaultOpenAIConfig(), logger)
	return a, speak
}

func loadOpenAIWithConfig(keyPath, asteriskHTTP string, gcfg openaiConfig, logger *slog.Logger) (engine.Assistant, voicepreview.Generator, whatsapp.Suggest) {
	key, err := receptionist.ReadOpenAIKey(keyPath)
	if errors.Is(err, receptionist.ErrMalformedKey) {
		logger.Warn("AI receptionist unavailable: the OpenAI key file is empty or malformed", "path", keyPath)
		return nil, nil, nil
	}
	if err != nil {
		why := "unreadable"
		if errors.Is(err, os.ErrNotExist) {
			why = "missing"
		}
		logger.Info("AI receptionist unavailable: no OpenAI key", "path", keyPath, "key_file", why)
		return nil, nil, nil
	}
	if info, err := os.Stat(keyPath); err == nil && info.Mode().Perm()&0o077 != 0 {
		logger.Warn("the OpenAI key file is readable by others; make it 0600", "path", keyPath)
	}
	models := receptionist.EffectiveModels(gcfg.Models)
	apiVersion := gcfg.APIVersion
	if apiVersion == "" {
		apiVersion = receptionist.DefaultLiveAPIVersion
	}
	liveURL := gcfg.LiveURL
	if liveURL == "" {
		liveURL = receptionist.DefaultLiveURL
	}
	cfg := receptionist.Config{
		APIKey:  key,
		LiveURL: liveURL,
		Models:  models,
		Logger:  logger,
	}
	// Text suggestions use the key independently of live audio and Asterisk.
	suggest := whatsapp.OpenAISuggestions(key)
	a, err := engine.NewLiveAssistant(cfg, asteriskHTTP)
	if err != nil {
		logger.Warn("AI receptionist unavailable", "error", err)
		return nil, nil, suggest
	}
	logger.Info("AI receptionist available",
		"path", keyPath,
		"openai_api_version", apiVersion,
		"openai_models", strings.Join(models, ","),
	)
	return a, speakWith(cfg), suggest
}

// speakWith makes the voice samples through OpenAI Realtime with cfg's key: the
// fixed text of contract.AssistantVoicePreviewText, once per voice. A
// refused key is voicepreview.ErrNoAssistant.
func speakWith(cfg receptionist.Config) voicepreview.Generator {
	return func(ctx context.Context, voice, text string, maxBytes int) ([]byte, int, error) {
		pcm, rate, err := receptionist.Speak(ctx, cfg, voice, text, maxBytes)
		if errors.Is(err, receptionist.ErrLiveUnauthorized) {
			err = fmt.Errorf("%w: %w", voicepreview.ErrNoAssistant, err)
		}
		return pcm, rate, err
	}
}

func loadPushSenders(apnsPath, fcmPath string, logger *slog.Logger) []contract.PushSender {
	var senders []contract.PushSender
	if raw, err := os.ReadFile(apnsPath); err == nil {
		var cfg apnsSecrets
		if err := json.Unmarshal(raw, &cfg); err != nil {
			logger.Error("invalid APNs config file; APNs disabled", "path", apnsPath, "error", err)
		} else if s, err := push.NewAPNsSender(push.APNsConfig{
			TeamID:         cfg.TeamID,
			KeyID:          cfg.KeyID,
			BundleID:       cfg.BundleID,
			PrivateKeyPath: cfg.PrivateKeyPath,
		}); err != nil {
			logger.Error("failed to initialize APNs sender; APNs disabled", "error", err)
		} else {
			logger.Info("APNs VoIP push sender configured", "bundle_id", cfg.BundleID)
			senders = append(senders, s)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		logger.Warn("could not read APNs config", "path", apnsPath, "error", err)
	}

	if _, err := os.Stat(fcmPath); err == nil {
		if s, err := push.NewFCMSender(push.FCMConfig{ServiceAccountPath: fcmPath}); err != nil {
			logger.Error("failed to initialize FCM sender; FCM disabled", "error", err)
		} else {
			logger.Info("FCM high-priority push sender configured")
			senders = append(senders, s)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		logger.Warn("could not stat FCM service account", "path", fcmPath, "error", err)
	}
	return senders
}

func (n homeNetwork) detectAPIBaseURL(listenAddr string) string {
	host, port, err := net.SplitHostPort(listenAddr)
	if err != nil || port == "" {
		port = fmt.Sprintf("%d", contract.DefaultAPIPort)
	}
	// A specifically bound home address takes precedence over interface order.
	if ip, err := netip.ParseAddr(host); err == nil && contract.LANHost(n.prefix, ip) {
		return fmt.Sprintf("https://%s:%s", ip, port)
	}
	if ifaces, err := net.Interfaces(); err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&(net.FlagLoopback|net.FlagPointToPoint) != 0 {
				continue
			}
			addrs, _ := iface.Addrs()
			for _, a := range addrs {
				ipNet, ok := a.(*net.IPNet)
				if !ok {
					continue
				}
				ip4, ok := netip.AddrFromSlice(ipNet.IP.To4())
				if ok && contract.LANHost(n.prefix, ip4) {
					return fmt.Sprintf("https://%s:%s", ip4.String(), port)
				}
			}
		}
	}
	return fmt.Sprintf("https://127.0.0.1:%s", port)
}

func hostsFromURL(raw string) []string {
	raw = strings.TrimPrefix(raw, "https://")
	raw = strings.TrimPrefix(raw, "http://")
	host := raw
	if h, _, err := net.SplitHostPort(raw); err == nil {
		host = h
	}
	if host == "" {
		return nil
	}
	return []string{host}
}

func envOr(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

// ---------------------------------------------------------------------------
// Admin CLI client

func adminHTTPClient(socketPath string) *http.Client {
	return &http.Client{
		Timeout: 10 * time.Second,
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, "unix", socketPath)
			},
		},
	}
}

func adminDo(socketPath, method, path string, reqBody, respBody any) error {
	var bodyReader io.Reader
	if reqBody != nil {
		b, err := json.Marshal(reqBody)
		if err != nil {
			return err
		}
		bodyReader = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, "http://admin"+path, bodyReader)
	if err != nil {
		return err
	}
	if reqBody != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := adminHTTPClient(socketPath).Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		var er contract.ErrorResponse
		if json.Unmarshal(raw, &er) == nil && er.Error.Code != "" {
			return fmt.Errorf("%s: %s", er.Error.Code, er.Error.Message)
		}
		return fmt.Errorf("admin api %s %s: status %d: %s", method, path, resp.StatusCode, strings.TrimSpace(string(raw)))
	}
	if respBody != nil && len(raw) > 0 {
		return json.Unmarshal(raw, respBody)
	}
	return nil
}

func runHealth(args []string) error {
	fs := flag.NewFlagSet("health", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	asJSON := fs.Bool("json", false, "Output JSON")
	if err := fs.Parse(args); err != nil {
		return err
	}
	var out contract.AdminHealthResponse
	if err := adminDo(*sock, http.MethodGet, contract.PathAdminHealth, nil, &out); err != nil {
		return err
	}
	if *asJSON {
		return printJSON(out)
	}
	fmt.Printf("status=%s version=%s ari_connected=%v state_writable=%v enabled_devices=%d push_ready=%d active_calls=%d sms_status=%s trunk_registered=%v\n",
		out.Status, out.Version, out.ARIConnected, out.StateWritable, out.EnabledDevices, out.PushReady, out.ActiveCalls, out.SMSStatus, out.TrunkRegistered)
	if len(out.LineIssues) > 0 {
		issues := make([]string, len(out.LineIssues))
		for i, issue := range out.LineIssues {
			issues[i] = string(issue)
		}
		fmt.Printf("line_down=%s\n", strings.Join(issues, ","))
	}
	return nil
}

func runPairing(args []string) error {
	if len(args) == 0 || args[0] != "reset" {
		return errors.New("usage: link-callsvc pairing reset [--socket <path>]")
	}
	fs := flag.NewFlagSet("pairing reset", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	if fs.NArg() != 0 {
		return errors.New("pairing reset takes no PIN or device name")
	}
	if err := adminDo(*sock, http.MethodDelete, contract.PathAdminPairing, nil, nil); err != nil {
		return err
	}
	fmt.Println("Pairing PIN cleared. Set a new PIN in Phones on an enrolled phone.")
	return nil
}

func runEnroll(args []string) error {
	fs := flag.NewFlagSet("enroll", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	name := fs.String("name", "", "Suggested device name (e.g. 'Galaxy Z Fold8')")
	ttl := fs.Int("ttl", 0, "Code lifetime in seconds (default 600, max 3600)")
	asJSON := fs.Bool("json", false, "Output JSON")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *name == "" {
		return errors.New("--name is required")
	}
	var out contract.CreateEnrollmentCodeResponse
	err := adminDo(*sock, http.MethodPost, contract.PathAdminEnrollmentCodes, contract.CreateEnrollmentCodeRequest{
		DeviceName: *name,
		TTLSeconds: *ttl,
	}, &out)
	if err != nil {
		return err
	}
	if *asJSON {
		return printJSON(out)
	}
	return printEnrollment(os.Stdout, out)
}

func printEnrollment(w io.Writer, out contract.CreateEnrollmentCodeResponse) error {
	info, err := contract.ParseEnrollURI(out.EnrollURI)
	if err != nil {
		return errors.New("invalid enrollment link from admin socket")
	}
	fmt.Fprintf(w, "Server:     %s\n", info.APIBaseURL)
	fmt.Fprintf(w, "Server key: %s %s %s (first 12 characters)\n", info.SPKIPin[:4], info.SPKIPin[4:8], info.SPKIPin[8:12])
	fmt.Fprintf(w, "Code:       %s\n", out.Code)
	fmt.Fprintf(w, "Expires:    %s\n", out.ExpiresAt.Format(time.RFC3339))
	fmt.Fprintf(w, "Enroll URI: %s\n", out.EnrollURI)
	if qrBin, err := exec.LookPath("qrencode"); err == nil {
		// Keep the one-time secret out of process listings.
		cmd := exec.Command(qrBin, "-t", "ANSIUTF8")
		cmd.Stdin = strings.NewReader(out.EnrollURI)
		cmd.Stdout = w
		cmd.Stderr = os.Stderr
		_ = cmd.Run()
	}
	return nil
}

func runDevice(args []string) error {
	if len(args) < 1 {
		return errors.New("usage: link-callsvc device <list|disable|enable|rename|revoke> ...")
	}
	sub := args[0]
	rest := args[1:]

	switch sub {
	case "list":
		fs := flag.NewFlagSet("device list", flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		var out contract.AdminDevicesResponse
		if err := adminDo(*sock, http.MethodGet, contract.PathAdminDevices, nil, &out); err != nil {
			return err
		}
		if *asJSON {
			return printJSON(out)
		}
		for _, d := range out.Devices {
			fmt.Printf("%s  %-10s  enabled=%-5v  push=%-5v  alert=%-5v  pushkey=%-5v  %s\n", d.DeviceID, d.Platform, d.Enabled, d.Push.Registered, d.Push.AlertRegistered, d.PushKeySet, d.Name)
		}
		return nil

	case "disable", "enable":
		fs := flag.NewFlagSet("device "+sub, flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		if fs.NArg() != 1 {
			return fmt.Errorf("usage: link-callsvc device %s <device_id>", sub)
		}
		enabled := sub == "enable"
		var out contract.DeviceView
		path := contract.DevicePath(contract.PathAdminDevice, contract.DeviceID(fs.Arg(0)))
		if err := adminDo(*sock, http.MethodPatch, path, contract.AdminUpdateDeviceRequest{Enabled: &enabled}, &out); err != nil {
			return err
		}
		if *asJSON {
			return printJSON(out)
		}
		fmt.Printf("device %s enabled=%v\n", out.DeviceID, out.Enabled)
		return nil

	case "rename":
		fs := flag.NewFlagSet("device rename", flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		name := fs.String("name", "", "New device name")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		if fs.NArg() != 1 || *name == "" {
			return errors.New("usage: link-callsvc device rename --name <new-name> <device_id>")
		}
		var out contract.DeviceView
		path := contract.DevicePath(contract.PathAdminDevice, contract.DeviceID(fs.Arg(0)))
		if err := adminDo(*sock, http.MethodPatch, path, contract.AdminUpdateDeviceRequest{Name: name}, &out); err != nil {
			return err
		}
		if *asJSON {
			return printJSON(out)
		}
		fmt.Printf("device %s name=%q\n", out.DeviceID, out.Name)
		return nil

	case "revoke":
		fs := flag.NewFlagSet("device revoke", flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		if fs.NArg() != 1 {
			return errors.New("usage: link-callsvc device revoke <device_id>")
		}
		path := contract.DevicePath(contract.PathAdminDeviceRevoke, contract.DeviceID(fs.Arg(0)))
		if err := adminDo(*sock, http.MethodPost, path, nil, nil); err != nil {
			return err
		}
		fmt.Printf("device %s revoked\n", fs.Arg(0))
		return nil
	default:
		return fmt.Errorf("unknown device subcommand: %s", sub)
	}
}

// runWorker serves `link-callsvc worker token`: a new worker token from
// the admin socket, printed once on its own line so it can be redirected
// into a root-only file. Nothing else is printed to stdout.
func runWorker(args []string) error {
	if len(args) < 1 || args[0] != "token" {
		return errors.New("usage: link-callsvc worker token [--socket <path>]")
	}
	fs := flag.NewFlagSet("worker token", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	if fs.NArg() != 0 {
		return errors.New("usage: link-callsvc worker token [--socket <path>]")
	}
	var out contract.AdminWorkerTokenResponse
	if err := adminDo(*sock, http.MethodPost, contract.PathAdminWorkerToken, nil, &out); err != nil {
		return err
	}
	if !contract.ValidWorkerTokenFormat(out.Token) {
		return errors.New("the service answered no valid worker token")
	}
	fmt.Println(out.Token)
	fmt.Fprintln(os.Stderr, "link-callsvc: new worker token made; the old one no longer works. Store it root-only (0600) and restart link-ai-worker.")
	return nil
}

func runCalls(args []string) error {
	fs := flag.NewFlagSet("calls", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	asJSON := fs.Bool("json", false, "Output JSON")
	if err := fs.Parse(args); err != nil {
		return err
	}
	var out contract.AdminCallsResponse
	if err := adminDo(*sock, http.MethodGet, contract.PathAdminCalls, nil, &out); err != nil {
		return err
	}
	if *asJSON {
		return printJSON(out)
	}
	for _, c := range out.Calls {
		fmt.Printf("%s  %-8s  %-10s  %-18s  remote=%s\n", c.CallID, c.Direction, c.State, c.EndReason, c.RemoteRedacted)
	}
	return nil
}

func runSMS(args []string) error {
	sub := "list"
	rest := args
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		sub = args[0]
		rest = args[1:]
	}
	switch sub {
	case "list", "status":
		fs := flag.NewFlagSet("sms list", flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		var out contract.AdminSMSResponse
		if err := adminDo(*sock, http.MethodGet, contract.PathAdminSMS, nil, &out); err != nil {
			return err
		}
		if *asJSON {
			return printJSON(out)
		}
		fmt.Printf("sms_status=%s messages=%d\n", out.Status, len(out.Messages))
		for _, m := range out.Messages {
			fmt.Printf("%s  %-8s  %-10s  peer=%-15s  chars=%d\n", m.MessageID, m.Direction, m.Status, m.PeerRedacted, m.BodyChars)
		}
		return nil
	case "sync":
		fs := flag.NewFlagSet("sms sync", flag.ContinueOnError)
		sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		var out contract.SMSSyncResponse
		if err := adminDo(*sock, http.MethodPost, contract.PathAdminSMSSync, nil, &out); err != nil {
			return err
		}
		if *asJSON {
			return printJSON(out)
		}
		fmt.Printf("sms_status=%s new_inbound=%d reconciled_sent=%d reconciled_failed=%d\n",
			out.Status, out.NewInbound, out.ReconciledSent, out.ReconciledFailed)
		return nil
	default:
		return fmt.Errorf("unknown sms subcommand: %s (use list or sync)", sub)
	}
}

func printJSON(v any) error {
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	return enc.Encode(v)
}
