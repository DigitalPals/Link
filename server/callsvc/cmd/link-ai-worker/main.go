// Command link-ai-worker runs on the AI guest (link-ai) to turn recorded Link calls
// into merged transcripts and plain-text summaries using local whisper.cpp and
// llama.cpp models on the Radeon 8060S (Vulkan).
//
//	link-ai-worker run [flags]          long-poll Link and process one job at a time
//	link-ai-worker run-local [flags]    transcribe and summarize local WAV file(s) without Link
//	link-ai-worker version
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

var version = "0.1.0"

const (
	exitOK     = 0
	exitFailed = 1
	exitUsage  = 2

	defaultWorkDir            = "/var/lib/link-ai/work"
	defaultWhisperBin         = "/opt/link-ai/whisper.cpp/bin/whisper-cli"
	defaultWhisperModel       = "/var/lib/link-ai/models/ggml-large-v3.bin"
	defaultVADModel           = "/var/lib/link-ai/models/ggml-silero-v6.2.0.bin"
	defaultLlamaBin           = "/opt/link-ai/llama.cpp/bin/llama-cli"
	defaultLLMModel           = "/var/lib/link-ai/models/gemma-4-31B_q4_0-it.gguf"
	defaultLLMFallbackModel   = "/var/lib/link-ai/models/gemma-4-26B_q4_0-it.gguf"
	defaultLanguage           = "nl"
	defaultThreads            = 8
	defaultWhisperTimeout     = 15 * time.Minute
	defaultLlamaTimeout       = 10 * time.Minute
	defaultHTTPTimeout        = 60 * time.Second
	defaultDownloadTimeout    = 5 * time.Minute
	defaultCredentialFileName = "worker-token"
)

type config struct {
	baseURL          string
	pins             []string
	tokenFile        string
	workDir          string
	whisperBin       string
	whisperModel     string
	vadModel         string
	llamaBin         string
	llamaServerBin   string
	llmModel         string
	llmFallbackModel string
	language         string
	threads          int
	claimWaitS       int
	llmCtxSize       int
	whisperTimeout   time.Duration
	llamaTimeout     time.Duration
	httpTimeout      time.Duration
	downloadTimeout  time.Duration

	// run-local only
	remoteWAV string
	ownerWAV  string
	direction contract.Direction
	outFile   string
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	os.Exit(run(ctx, os.Args[1:], os.Getenv, os.Stdout, os.Stderr))
}

func usage(w io.Writer) {
	fmt.Fprint(w, `Usage:
  link-ai-worker run [flags]          long-poll Link and transcribe calls one at a time
  link-ai-worker run-local [flags]    run whisper + merge + llama on local WAV files
  link-ai-worker version

Flags for run (each also read from /etc/link-ai/worker.env):
  --url URL                     LINK_AI_URL                 https://<host>:8443 of link-callsvc
  --pin PIN[,PIN]               LINK_AI_PIN                 43-char base64url SHA-256 SPKI pin(s)
  --token-file FILE             LINK_AI_TOKEN_FILE          worker token file (default $CREDENTIALS_DIRECTORY/worker-token)
  --work-dir DIR                LINK_AI_WORK_DIR            work folder (default /var/lib/link-ai/work)
  --whisper-bin PATH            LINK_AI_WHISPER_BIN         whisper-cli path
  --whisper-model FILE          LINK_AI_WHISPER_MODEL       Whisper GGML model path
  --vad-model FILE              LINK_AI_VAD_MODEL           Silero VAD model path
  --llama-bin PATH              LINK_AI_LLAMA_BIN           llama-cli path
  --llama-server-bin PATH|off   LINK_AI_LLAMA_SERVER_BIN    llama-server path (default: sibling of --llama-bin; "off" forces llama-cli)
  --llm-model FILE              LINK_AI_LLM_MODEL           primary summary GGUF model
  --llm-fallback-model FILE     LINK_AI_LLM_FALLBACK_MODEL  fallback summary GGUF model
  --language LANG               LINK_AI_LANGUAGE            speech language or "auto" (default nl)
  --threads N                   LINK_AI_THREADS             CPU threads (default 8)
  --claim-wait N                LINK_AI_CLAIM_WAIT_S        long-poll seconds, 0..60 (default 25)
  --llm-ctx-size N              LINK_AI_LLM_CTX_SIZE        llama context tokens (default 8192)
  --whisper-timeout DURATION    LINK_AI_WHISPER_TIMEOUT     per-track whisper timeout (default 15m)
  --llama-timeout DURATION      LINK_AI_LLAMA_TIMEOUT       per-call llama timeout (default 10m)
  --http-timeout DURATION       LINK_AI_HTTP_TIMEOUT        HTTP request timeout (default 60s)
  --download-timeout DURATION   LINK_AI_DOWNLOAD_TIMEOUT    per-track download timeout (default 5m)

Extra flags for run-local:
  --remote FILE                 remote track 16 kHz mono WAV
  --owner FILE                  owner track 16 kHz mono WAV
  --direction inbound|outbound  call direction (default inbound)
  --out FILE                    write JSON result to FILE (default stdout)
`)
}

func run(ctx context.Context, args []string, getenv func(string) string, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		usage(stderr)
		return exitUsage
	}
	cmd, rest := args[0], args[1:]
	switch cmd {
	case "version", "--version":
		fmt.Fprintln(stdout, "link-ai-worker", version)
		return exitOK
	case "help", "-h", "--help":
		usage(stdout)
		return exitOK
	case "run", "run-local":
	default:
		fmt.Fprintf(stderr, "link-ai-worker: unknown command %q\n", cmd)
		usage(stderr)
		return exitUsage
	}

	cfg, err := parseConfig(cmd, rest, getenv, stderr)
	if err != nil {
		if !errors.Is(err, flag.ErrHelp) {
			fmt.Fprintln(stderr, "link-ai-worker:", err)
		}
		return exitUsage
	}

	log := newLogger(stderr)
	whisper := &whisperRunner{
		BinPath:   cfg.whisperBin,
		ModelPath: cfg.whisperModel,
		VADModel:  cfg.vadModel,
		Language:  cfg.language,
		Threads:   cfg.threads,
		BeamSize:  5,
		Timeout:   cfg.whisperTimeout,
	}
	llama := &llamaSummarizer{
		BinPath:           cfg.llamaBin,
		ServerBinPath:     cfg.llamaServerBin,
		PrimaryModelPath:  cfg.llmModel,
		FallbackModelPath: cfg.llmFallbackModel,
		Threads:           cfg.threads,
		CtxSize:           cfg.llmCtxSize,
		Timeout:           cfg.llamaTimeout,
		Log:               log,
	}

	if cmd == "run-local" {
		return runLocal(ctx, cfg, whisper, llama, log, stdout)
	}

	token, err := readTokenFile(cfg.tokenFile)
	if err != nil {
		log.Error("cannot read worker token", "error", safeErrorText(err))
		return exitFailed
	}

	client := newAPIClient(cfg.baseURL, cfg.pins, token, cfg.httpTimeout, cfg.downloadTimeout)
	w := &worker{
		client:      client,
		transcriber: whisper,
		summarizer:  llama,
		workDir:     cfg.workDir,
		language:    cfg.language,
		claimWaitS:  cfg.claimWaitS,
		log:         log,
	}

	log.Info("worker starting",
		"stt_model", whisper.ModelName(),
		"llm_model", llmModelLabel(cfg.llmModel),
		"llm_fallback", llmModelLabel(cfg.llmFallbackModel),
		"language", cfg.language,
		"claim_wait_s", cfg.claimWaitS,
	)
	if err := w.Run(ctx); err != nil {
		log.Error("worker stopped with error", "error", safeErrorText(err))
		return exitFailed
	}
	return exitOK
}

func runLocal(ctx context.Context, cfg config, whisper Transcriber, llama Summarizer, log *slog.Logger, stdout io.Writer) int {
	tracks := make([]contract.WorkerTrack, 0, 2)
	files := make(map[contract.WorkerTrack]string, 2)
	if cfg.remoteWAV != "" {
		if err := validateWAVFile(cfg.remoteWAV); err != nil {
			log.Error("invalid remote wav", "error", safeErrorText(err))
			return exitFailed
		}
		tracks = append(tracks, contract.WorkerTrackRemote)
		files[contract.WorkerTrackRemote] = cfg.remoteWAV
	}
	if cfg.ownerWAV != "" {
		if err := validateWAVFile(cfg.ownerWAV); err != nil {
			log.Error("invalid owner wav", "error", safeErrorText(err))
			return exitFailed
		}
		tracks = append(tracks, contract.WorkerTrackOwner)
		files[contract.WorkerTrackOwner] = cfg.ownerWAV
	}

	jobDir, err := createPrivateJobDir(cfg.workDir, "")
	if err != nil {
		log.Error("cannot create work directory", "error", safeErrorText(err))
		return exitFailed
	}
	defer func() { _ = os.RemoveAll(jobDir) }()

	w := &worker{
		transcriber: whisper,
		summarizer:  llama,
		workDir:     cfg.workDir,
		language:    cfg.language,
		log:         log,
	}

	started := time.Now()
	res, timings, err := w.processLocalTracks(ctx, cfg.direction, tracks, files, jobDir)
	if err != nil {
		log.Error("local run failed", "reason", failReasonOf(err), "error", safeErrorText(err))
		return exitFailed
	}
	log.Info("local run completed",
		"language", res.Language,
		"segments", len(res.Segments),
		"summary_chars", len([]rune(res.Summary)),
		"stt_model", res.Models.STT,
		"llm_model", res.Models.LLM,
		"whisper_ms", timings.whisper.Milliseconds(),
		"llama_ms", timings.llama.Milliseconds(),
		"total_ms", time.Since(started).Milliseconds(),
	)

	encoded, err := json.MarshalIndent(res, "", "  ")
	if err != nil {
		log.Error("encode result", "error", safeErrorText(err))
		return exitFailed
	}
	encoded = append(encoded, '\n')
	if cfg.outFile != "" {
		if err := os.WriteFile(cfg.outFile, encoded, 0o600); err != nil {
			log.Error("write output file", "error", safeErrorText(err))
			return exitFailed
		}
		return exitOK
	}
	_, _ = stdout.Write(encoded)
	return exitOK
}

func newLogger(w io.Writer) *slog.Logger {
	return slog.New(slog.NewTextHandler(w, &slog.HandlerOptions{
		// systemd's journal already stamps every line.
		ReplaceAttr: func(groups []string, a slog.Attr) slog.Attr {
			if len(groups) == 0 && a.Key == slog.TimeKey {
				return slog.Attr{}
			}
			return a
		},
	}))
}

func parseConfig(cmd string, args []string, getenv func(string) string, stderr io.Writer) (config, error) {
	fs := flag.NewFlagSet("link-ai-worker "+cmd, flag.ContinueOnError)
	fs.SetOutput(stderr)
	fs.Usage = func() { usage(stderr) }

	envOr := func(key, def string) string {
		if v := strings.TrimSpace(getenv(key)); v != "" {
			return v
		}
		return def
	}

	defTokenFile := ""
	if credDir := strings.TrimSpace(getenv("CREDENTIALS_DIRECTORY")); credDir != "" {
		defTokenFile = filepath.Join(credDir, defaultCredentialFileName)
	}

	var cfg config
	var rawURL, rawPins, threadsStr, claimWaitStr, ctxSizeStr string
	var whisperTO, llamaTO, httpTO, downloadTO, dirStr string

	fs.StringVar(&rawURL, "url", getenv("LINK_AI_URL"), "")
	fs.StringVar(&rawPins, "pin", getenv("LINK_AI_PIN"), "")
	fs.StringVar(&cfg.tokenFile, "token-file", envOr("LINK_AI_TOKEN_FILE", defTokenFile), "")
	fs.StringVar(&cfg.workDir, "work-dir", envOr("LINK_AI_WORK_DIR", defaultWorkDir), "")
	fs.StringVar(&cfg.whisperBin, "whisper-bin", envOr("LINK_AI_WHISPER_BIN", defaultWhisperBin), "")
	fs.StringVar(&cfg.whisperModel, "whisper-model", envOr("LINK_AI_WHISPER_MODEL", defaultWhisperModel), "")
	fs.StringVar(&cfg.vadModel, "vad-model", envOr("LINK_AI_VAD_MODEL", defaultVADModel), "")
	fs.StringVar(&cfg.llamaBin, "llama-bin", envOr("LINK_AI_LLAMA_BIN", defaultLlamaBin), "")
	fs.StringVar(&cfg.llamaServerBin, "llama-server-bin", envOr("LINK_AI_LLAMA_SERVER_BIN", ""), "")
	fs.StringVar(&cfg.llmModel, "llm-model", envOr("LINK_AI_LLM_MODEL", defaultLLMModel), "")
	fs.StringVar(&cfg.llmFallbackModel, "llm-fallback-model", envOr("LINK_AI_LLM_FALLBACK_MODEL", defaultLLMFallbackModel), "")
	fs.StringVar(&cfg.language, "language", envOr("LINK_AI_LANGUAGE", defaultLanguage), "")
	fs.StringVar(&threadsStr, "threads", envOr("LINK_AI_THREADS", strconv.Itoa(defaultThreads)), "")
	fs.StringVar(&claimWaitStr, "claim-wait", envOr("LINK_AI_CLAIM_WAIT_S", strconv.Itoa(contract.DefaultWorkerClaimWaitSeconds)), "")
	fs.StringVar(&ctxSizeStr, "llm-ctx-size", envOr("LINK_AI_LLM_CTX_SIZE", strconv.Itoa(defaultLLMCtxSize)), "")
	fs.StringVar(&whisperTO, "whisper-timeout", envOr("LINK_AI_WHISPER_TIMEOUT", defaultWhisperTimeout.String()), "")
	fs.StringVar(&llamaTO, "llama-timeout", envOr("LINK_AI_LLAMA_TIMEOUT", defaultLlamaTimeout.String()), "")
	fs.StringVar(&httpTO, "http-timeout", envOr("LINK_AI_HTTP_TIMEOUT", defaultHTTPTimeout.String()), "")
	fs.StringVar(&downloadTO, "download-timeout", envOr("LINK_AI_DOWNLOAD_TIMEOUT", defaultDownloadTimeout.String()), "")

	if cmd == "run-local" {
		fs.StringVar(&cfg.remoteWAV, "remote", "", "")
		fs.StringVar(&cfg.ownerWAV, "owner", "", "")
		fs.StringVar(&dirStr, "direction", string(contract.DirectionInbound), "")
		fs.StringVar(&cfg.outFile, "out", "", "")
	}

	if err := fs.Parse(args); err != nil {
		return cfg, err
	}
	if fs.NArg() > 0 {
		return cfg, fmt.Errorf("unexpected argument %q", fs.Arg(0))
	}

	var err error
	cfg.language = strings.ToLower(strings.TrimSpace(cfg.language))
	if cfg.language != "auto" && !contract.ValidWorkerLanguage(cfg.language) {
		return cfg, errors.New("language must be a lowercase language code (such as nl) or auto")
	}
	if cfg.threads, err = boundedInt("threads", threadsStr, 1, 64); err != nil {
		return cfg, err
	}
	if cfg.claimWaitS, err = boundedInt("claim-wait", claimWaitStr, 0, contract.MaxWorkerClaimWaitSeconds); err != nil {
		return cfg, err
	}
	if cfg.llmCtxSize, err = boundedInt("llm-ctx-size", ctxSizeStr, 2048, 65536); err != nil {
		return cfg, err
	}
	if cfg.whisperTimeout, err = parseDurationRange("whisper-timeout", whisperTO, 10*time.Second, 2*time.Hour); err != nil {
		return cfg, err
	}
	if cfg.llamaTimeout, err = parseDurationRange("llama-timeout", llamaTO, 10*time.Second, 2*time.Hour); err != nil {
		return cfg, err
	}
	if cfg.httpTimeout, err = parseDurationRange("http-timeout", httpTO, 2*time.Second, 10*time.Minute); err != nil {
		return cfg, err
	}
	if cfg.downloadTimeout, err = parseDurationRange("download-timeout", downloadTO, 5*time.Second, 30*time.Minute); err != nil {
		return cfg, err
	}
	if !filepath.IsAbs(cfg.workDir) {
		return cfg, errors.New("work-dir must be an absolute path")
	}
	for name, path := range map[string]string{
		"whisper-bin":   cfg.whisperBin,
		"whisper-model": cfg.whisperModel,
		"llama-bin":     cfg.llamaBin,
		"llm-model":     cfg.llmModel,
	} {
		if !filepath.IsAbs(path) {
			return cfg, fmt.Errorf("%s must be an absolute path", name)
		}
	}
	cfg.llamaServerBin = strings.TrimSpace(cfg.llamaServerBin)
	if strings.EqualFold(cfg.llamaServerBin, "off") {
		cfg.llamaServerBin = "off"
	} else if cfg.llamaServerBin != "" && !filepath.IsAbs(cfg.llamaServerBin) {
		return cfg, errors.New("llama-server-bin must be an absolute path or \"off\"")
	}
	if cfg.vadModel != "" && !filepath.IsAbs(cfg.vadModel) {
		return cfg, errors.New("vad-model must be an absolute path")
	}
	if cfg.llmFallbackModel != "" && !filepath.IsAbs(cfg.llmFallbackModel) {
		return cfg, errors.New("llm-fallback-model must be an absolute path")
	}

	if cmd == "run-local" {
		if cfg.remoteWAV == "" && cfg.ownerWAV == "" {
			return cfg, errors.New("set at least one of --remote or --owner")
		}
		cfg.direction = contract.Direction(dirStr)
		if cfg.direction != contract.DirectionInbound && cfg.direction != contract.DirectionOutbound {
			return cfg, errors.New("direction must be inbound or outbound")
		}
		return cfg, nil
	}

	if cfg.baseURL, err = normalizeBaseURL(rawURL); err != nil {
		return cfg, err
	}
	if cfg.pins, err = parsePins(rawPins); err != nil {
		return cfg, err
	}
	if cfg.tokenFile == "" {
		return cfg, errors.New("no worker token file: run under systemd LoadCredential=worker-token:... or set --token-file")
	}
	return cfg, nil
}

func boundedInt(name, s string, lo, hi int) (int, error) {
	n, err := strconv.Atoi(strings.TrimSpace(s))
	if err != nil || n < lo || n > hi {
		return 0, fmt.Errorf("%s must be a whole number from %d to %d", name, lo, hi)
	}
	return n, nil
}

func parseDurationRange(name, s string, lo, hi time.Duration) (time.Duration, error) {
	d, err := time.ParseDuration(strings.TrimSpace(s))
	if err != nil || d < lo || d > hi {
		return 0, fmt.Errorf("%s must be a duration from %s to %s", name, lo, hi)
	}
	return d, nil
}

// readTokenFile loads the worker bearer token from a systemd credential file
// without ever including its value in any error message.
func readTokenFile(path string) (string, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return "", errors.New("token file unreadable")
	}
	tok := strings.TrimSpace(string(raw))
	if tok == "" || len(tok) > 256 {
		return "", errors.New("token file is empty or too long")
	}
	for _, r := range tok {
		if r <= ' ' || r >= 0x7f || unicode.IsControl(r) {
			return "", errors.New("token contains invalid characters")
		}
	}
	return tok, nil
}
