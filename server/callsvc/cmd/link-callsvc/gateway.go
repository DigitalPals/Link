package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/trunk"
)

const gatewayAdmin = "/local/gateway"

var (
	gatewayDir         = "/etc/link/secrets/gateway"
	gatewayAsteriskDir = "/etc/link/secrets/asterisk"
	gatewayListen      = net.Listen
)

var errVoice = errors.New("check Link Gateway startup configuration and pairing")

func voiceErr(check string) error {
	return fmt.Errorf("%w: %s", errVoice, check)
}

func wrapVoiceErr(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, errVoice) {
		return err
	}
	return fmt.Errorf("%w: %w", errVoice, err)
}

type choice struct {
	name     string
	selected bool
}

func (v *choice) set(value string) error {
	flagName := v.name
	if flagName == "" {
		flagName = "route"
	}
	if v.selected {
		return voiceErr("--" + flagName + " set more than once")
	}
	if value != "pixel" {
		return voiceErr("--" + flagName + " must be pixel")
	}
	v.selected = true
	return nil
}

// startup is the Gateway part of the serve flags. Without the Pixel's
// address Link runs no Gateway listener.
type startup struct {
	voice, texts bool
	pixel        netip.Addr
}

// gatewayStartup checks the Gateway flags before anything starts. The
// Pixel's address alone opens the listener for pairing; calls and texts are
// independently enabled choices.
func (n homeNetwork) gatewayStartup(voice, texts bool, pixelIP string) (startup, error) {
	if pixelIP == "" {
		switch {
		case voice && texts:
			return startup{}, voiceErr("--voice-route and --sms-route require --pixel-ip")
		case voice:
			return startup{}, voiceErr("--voice-route requires --pixel-ip")
		case texts:
			return startup{}, voiceErr("--sms-route requires --pixel-ip")
		}
		return startup{}, nil
	}
	pixel, err := n.pixelAddress(pixelIP)
	if err != nil {
		return startup{}, err
	}
	return startup{voice: voice, texts: texts, pixel: pixel}, nil
}

// pixelAddress is the Pixel's reserved address on the home LAN: never the
// network, broadcast, router or a Link address.
func (n homeNetwork) pixelAddress(value string) (netip.Addr, error) {
	ip, err := netip.ParseAddr(value)
	if err != nil || !ip.Is4() || ip.String() != value {
		return netip.Addr{}, voiceErr("--pixel-ip must be a canonical IPv4 address")
	}
	if !n.prefix.Contains(ip) {
		return netip.Addr{}, voiceErr("--pixel-ip is outside the home LAN")
	}
	if !contract.LANHost(n.prefix, ip) || slices.Contains(n.reserved, ip) {
		return netip.Addr{}, voiceErr("--pixel-ip uses a reserved network or Link address")
	}
	return ip, nil
}

// errRouters stops startup when the Gateway has no Tailscale router
// setting: a remote phone behind a subnet router with SNAT would otherwise
// quietly count as home.
var errRouters = errors.New("with --pixel-ip, set LINK_TAILSCALE_ROUTERS or --tailscale-router to the home LAN address of each Tailscale subnet router, or to none when no subnet router routes the home network")

// routerSetting splits LINK_TAILSCALE_ROUTERS: addresses separated by
// commas or spaces, or none.
func routerSetting(value string) []string {
	return strings.FieldsFunc(value, func(r rune) bool { return r == ',' || r == ' ' || r == '\t' })
}

// notHome lists the home-LAN addresses that may carry a phone's traffic
// from outside the home: reserved addresses, Link itself, the Pixel,
// and each subnet router that rewrites remote
// phones to its own LAN address. The owner pairs only from elsewhere on the
// home LAN. The router setting is required: one or more addresses, or "none"
// alone when no subnet router routes the home network.
func (n homeNetwork) notHome(pixel netip.Addr, routers []string) ([]netip.Addr, error) {
	if len(routers) == 0 {
		return nil, errRouters
	}
	out := slices.Clone(n.reserved)
	if pixel.IsValid() {
		out = append(out, pixel)
	}
	if len(routers) == 1 && routers[0] == "none" {
		return out, nil
	}
	for _, value := range routers {
		if value == "none" {
			return nil, voiceErr("Tailscale router setting cannot combine none with an address")
		}
		ip, err := netip.ParseAddr(value)
		if err != nil || !ip.Is4() || ip.String() != value {
			return nil, voiceErr("Tailscale router setting must be canonical IPv4 addresses or none")
		}
		if !contract.LANHost(n.prefix, ip) {
			return nil, voiceErr("Tailscale router address is outside the home LAN")
		}
		if ip == pixel {
			return nil, voiceErr("Tailscale router address must not equal --pixel-ip")
		}
		if !slices.Contains(out, ip) {
			out = append(out, ip)
		}
	}
	return out, nil
}

// openGateway starts the Gateway listener when the Pixel's address is set.
// With a route selected, a listener that can't start stops Link's startup;
// without one, Link runs on and shows the Gateway as unavailable.
func openGateway(gw startup, voice func() (*gateway.VoiceSetup, error),
	start func(netip.Addr, *gateway.VoiceSetup) (*gateway.Slot, func(), error), logger *slog.Logger) (*gateway.Slot, func(), error) {
	if !gw.pixel.IsValid() {
		return nil, func() {}, nil
	}
	var setup *gateway.VoiceSetup
	if gw.voice {
		var err error
		if setup, err = voice(); err != nil {
			return nil, nil, wrapVoiceErr(err)
		}
	}
	slot, stop, err := start(gw.pixel, setup)
	if err == nil {
		return slot, stop, nil
	}
	if gw.voice || gw.texts {
		return nil, nil, wrapVoiceErr(err)
	}
	logger.Warn("gateway listener unavailable; pairing is off until it starts", "reason", err.Error())
	return nil, func() {}, nil
}

// A successful reload can still reject an individual auth object. Use
// summary lists so no digest values pass through the service.
func voiceAccountLoaded(account string, cli func(string) string) bool {
	return slices.Contains(strings.Fields(cli("pjsip list aors")), account) &&
		slices.Contains(strings.Fields(cli("pjsip list auths")), account+"-auth/"+account)
}

var pixelAccount = regexp.MustCompile(`^pixel-[0-9a-f]{32}$`)

// voiceAccountsGone reports whether Asterisk lists no Pixel account at all,
// so a removed Gateway can't register any more. It needs an answer.
func voiceAccountsGone(cli func(string) string) bool {
	out := cli("pjsip list aors")
	if strings.TrimSpace(out) == "" {
		return false
	}
	return !slices.ContainsFunc(strings.Fields(out), pixelAccount.MatchString)
}

// voiceSetup checks that Asterisk is staged for the Pixel voice route and
// returns how the Gateway publishes its SIP account there.
func voiceSetup(ip netip.Addr, binary, stateDir string) (*gateway.VoiceSetup, error) {
	if binary == "" {
		return nil, voiceErr("--asterisk-bin must not be empty")
	}
	if _, err := os.Lstat(filepath.Join(stateDir, "pixel-tone")); err == nil {
		return nil, voiceErr("pixel-tone state directory exists")
	} else if !os.IsNotExist(err) {
		return nil, voiceErr("cannot inspect pixel-tone state directory")
	}
	writer := sipconf.Writer{Path: filepath.Join(gatewayAsteriskDir, "gateway_voice.conf"), GroupName: "asterisk"}
	probe := &trunk.Pixel{Binary: binary, IP: ip}
	runCLI := func(command string) (string, bool) {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		out, err := trunk.RunCLI(ctx, binary, command)
		if err != nil {
			return "", false
		}
		return string(out), true
	}
	cli := func(command string) string {
		out, _ := runCLI(command)
		return out
	}
	globals, ok := runCLI("dialplan show globals")
	if !ok {
		return nil, voiceErr("asterisk CLI did not respond to dialplan show globals")
	}
	if !strings.Contains(globals, "LINK_ROUTING_MODE=stasis") {
		return nil, voiceErr("asterisk dialplan global LINK_ROUTING_MODE=stasis missing")
	}
	if !strings.Contains(globals, "LINK_VOICE_ROUTE=pixel") {
		return nil, voiceErr("asterisk dialplan global LINK_VOICE_ROUTE=pixel missing")
	}
	for _, mod := range []string{"codec_opus.so", "res_srtp.so", "res_pjsip_header_funcs.so"} {
		out, ok := runCLI("module show like " + mod)
		if !ok {
			return nil, voiceErr("asterisk CLI did not respond to module show like " + mod)
		}
		if !strings.Contains(out, "Running") {
			return nil, voiceErr("asterisk module " + mod + " is not running")
		}
	}
	transports, ok := runCLI("pjsip show transports")
	if !ok {
		return nil, voiceErr("asterisk CLI did not respond to pjsip show transports")
	}
	if !strings.Contains(transports, "link-gateway-tls") {
		return nil, voiceErr("asterisk PJSIP transport link-gateway-tls missing")
	}
	fromGateway, ok := runCLI("dialplan show from-link-gateway")
	if !ok {
		return nil, voiceErr("asterisk CLI did not respond to dialplan show from-link-gateway")
	}
	if !strings.Contains(fromGateway, "Stasis(link,pixel)") {
		return nil, voiceErr("asterisk dialplan context from-link-gateway missing Stasis(link,pixel)")
	}
	publish := func(account, password string) error {
		if writer.Gateway(ip, account, password) != nil {
			return voiceErr("failed to write gateway_voice.conf")
		}
		reloadOut, ok := runCLI("module reload res_pjsip.so")
		if !ok {
			return voiceErr("asterisk CLI did not respond to module reload res_pjsip.so")
		}
		if !strings.Contains(reloadOut, "reloaded successfully") {
			return voiceErr("asterisk failed to reload res_pjsip.so")
		}
		if account != "" && !voiceAccountLoaded(account, cli) {
			return voiceErr("asterisk did not load Pixel PJSIP account and auth")
		}
		if account == "" && !voiceAccountsGone(cli) {
			return voiceErr("asterisk still lists a Pixel PJSIP account after disable")
		}
		return nil
	}
	return &gateway.VoiceSetup{Source: probe, Publish: publish}, nil
}

// Only the existing owner-only Unix socket receives these operations.
// Pairing setup material never passes through the call service's CLI:
// the owner pairs from the app (POST /v1/gateway/invitation).
func gatewayHandler(next http.Handler, slot *gateway.Slot) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != gatewayAdmin {
			next.ServeHTTP(w, r)
			return
		}
		var command string
		if r.Method != "POST" || json.NewDecoder(http.MaxBytesReader(w, r.Body, 64)).Decode(&command) != nil || !allowed(command) {
			w.WriteHeader(400)
			return
		}
		out, err := slot.Admin(command)
		if err != nil {
			w.WriteHeader(409)
			return
		}
		_ = json.NewEncoder(w).Encode(out)
	})
}
func allowed(command string) bool {
	switch command {
	case "status", "sample", "watch", "timing", "calls on", "calls off", "sms on", "sms off", "revoke":
		return true
	}
	return false
}
func runGateway(args []string) error {
	command := strings.Join(args, " ")
	if !allowed(command) {
		return errors.New("use gateway status, sample, watch, timing, calls on/off, sms on/off or revoke")
	}
	var result string
	if err := adminDo(envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "POST", gatewayAdmin, command, &result); err != nil {
		msg := err.Error()
		switch {
		case strings.Contains(msg, "status 404"):
			return voiceErr("gateway is not enabled on the running service")
		case strings.Contains(msg, "status 409"):
			return voiceErr("gateway rejected admin command in current state")
		case strings.Contains(msg, "status 400"):
			return voiceErr("gateway rejected admin command")
		default:
			return voiceErr("cannot reach link-callsvc admin socket")
		}
	}
	fmt.Println(result)
	return nil
}

// A close reason can contain caller data. Keep only the protocol code.
var assistantCloseCode = regexp.MustCompile(`^close [1-4][0-9]{3}$`)

// The selected service logs fixed events and counters only. An ARI error
// can contain a channel name, and even a masked caller is private. The
// Gateway watch and call timing diagnostics add only fixed states and numbers.
func privateVoiceLog(_ []string, a slog.Attr) slog.Attr {
	switch a.Key {
	case "assistant_socket":
		if a.Value.Kind() == slog.KindString && assistantCloseCode.MatchString(a.Value.String()) {
			return a
		}
		return slog.Attr{}
	case slog.LevelKey, slog.TimeKey, slog.MessageKey, "direction", "phase", "dur_us", "pushed_devices",
		"gateway_calls", "bad_for", "down_for", "pixel_asleep", "pixel_off_wifi",
		"call_end", "dur_ms", "asleep_ms", "ring_ms", "ring_asleep_ms", "two_way_ms",
		"ari_ring_ms", "push_first_ms", "push_targets", "push_sent", "push_failed", "answer_to_bridge_ms",
		"tap_down_max_ms", "tap_down_over_40ms", "tap_up_max_ms", "tap_up_over_40ms",
		"bridge_max_ms", "bridge_over_40ms", "rtp_jitter_ms", "matched",
		"to_link_underruns", "to_phone_underruns", "to_link_drops", "to_phone_drops", "peer_loss", "gain_cuts",
		// The receptionist's fixed steps, results and timings; never its error text.
		"assistant_step", "assistant_result", "assistant_end", "assistant_model", "first_audio_ms", "duration_ms",
		"segments", "ring_to_answer_ms", "prepare_ms", "assistant_fallback", "voicemail_ms", "voicemail_step", "wait_ms",
		// AI reliability diagnostics: fixed error/health categories, validated
		// OpenAI config/model fallback flags, worker liveness states and changed
		// AI setting names; never raw errors, free text, numbers or identifiers.
		"assistant_error_category", "assistant_primary_model", "assistant_model_fallback", "assistant_tuning_dropped",
		"openai_api_version", "openai_models", "openai_probe_source", "openai_probe_category", "live_ms",
		"worker_health_reason", "worker_state", "worker_heartbeat_capable", "worker_pending_jobs",
		"ai_settings_changed",
		// Suspected spam: what a label did, and whether a call's SIP
		// Call-ID has the shape a label can name. Never the Call-ID itself.
		"spam_action", "spam_matchable":
		return a
	}
	return slog.Attr{}
}

// The Gateway Pixel's own number, for remote control's test text.
const (
	gatewayNumberFlag = "gateway-number"
	gatewayNumberEnv  = "LINK_GATEWAY_NUMBER"
)

// remoteControl sets up remote control of the Gateway (POST
// /v1/gateway/commands): the engine runs test calls and hears each finished
// command, and test texts go to the Pixel's own number when Link is told
// it. A malformed number is ignored with a warning that never shows it.
func remoteControl(slot *gateway.Slot, eng *engine.Engine, number string, logger *slog.Logger) {
	slot.SetTester(eng)
	slot.OnCommand(eng.GatewayCommandFinished)
	number = strings.TrimSpace(number)
	if number == "" {
		return
	}
	e164, refusal := contract.NormalizeOutbound(number)
	if refusal != "" || !strings.HasPrefix(e164, "+") {
		logger.Warn("ignoring a malformed Gateway number; test texts are off until " + gatewayNumberEnv + " or --" + gatewayNumberFlag + " is a full number allowed by the dialing profile")
		return
	}
	slot.SetLineNumber(e164)
}
