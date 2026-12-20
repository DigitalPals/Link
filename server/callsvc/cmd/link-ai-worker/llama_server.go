package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	defaultLlamaServerStartTimeout = 3 * time.Minute
	llamaServerPollInterval        = 50 * time.Millisecond
	llamaServerStopGrace           = 5 * time.Second
	maxLlamaResponseBytes          = 2 << 20 // 2 MiB; summaries are bounded to 8192 runes
	maxUnixSocketPathLen           = 100     // safely below Linux sun_path (108 incl NUL) and macOS (104)
)

// llamaServerFallbackError marks a server-only failure (such as an unsupported
// binary or unexpected server crash without a GPU error) where falling back to
// per-step llama-cli on the same model is safe after the server process exits.
type llamaServerFallbackError struct {
	safeReason string
}

func (e *llamaServerFallbackError) Error() string {
	return e.safeReason
}

type lockedCappedBuffer struct {
	mu  sync.Mutex
	buf cappedBuffer
}

func (b *lockedCappedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedCappedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func (b *lockedCappedBuffer) Reset() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.buf.buf.Reset()
}

type llamaChatMessage struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

type llamaChatRequest struct {
	Messages    []llamaChatMessage `json:"messages"`
	MaxTokens   int                `json:"max_tokens"`
	Temperature float64            `json:"temperature"`
	CachePrompt bool               `json:"cache_prompt"`
}

type llamaChatResponse struct {
	Choices []struct {
		Message struct {
			Content string `json:"content"`
		} `json:"message"`
	} `json:"choices"`
}

type llamaErrorResponse struct {
	Error struct {
		Code          int    `json:"code"`
		Message       string `json:"message"`
		Type          string `json:"type"`
		NPromptTokens int    `json:"n_prompt_tokens"`
		NCtx          int    `json:"n_ctx"`
	} `json:"error"`
}

// llamaServerSession owns a single per-job llama-server subprocess listening
// exclusively on a private AF_UNIX domain socket (no TCP listener, never
// permanently resident). Close stops the process group, waits for exit so
// RAM and GPU GTT are fully released, and removes the socket.
type llamaServerSession struct {
	cmd         *exec.Cmd
	pid         int
	cancel      context.CancelFunc
	waitDone    chan struct{}
	waitErr     error
	stderr      *lockedCappedBuffer
	sockPath    string
	ownedDir    string
	transport   *http.Transport
	client      *http.Client
	stepTimeout time.Duration
	stopGrace   time.Duration
	closeOnce   sync.Once
}

// resolveServerBin finds the llama-server executable to use for per-job model
// loading. Setting ServerBinPath to "off" forces per-step llama-cli. Leaving
// ServerBinPath empty auto-discovers a sibling llama-server beside BinPath.
func (l *llamaSummarizer) resolveServerBin() (string, bool) {
	if sb := strings.TrimSpace(l.ServerBinPath); sb != "" {
		if strings.EqualFold(sb, "off") {
			return "", false
		}
		return sb, true
	}
	bin := strings.TrimSpace(l.BinPath)
	if bin == "" {
		return "", false
	}
	cand := filepath.Join(filepath.Dir(bin), "llama-server")
	if cand == bin {
		return "", false
	}
	info, err := os.Stat(cand)
	if err != nil || info.IsDir() || info.Mode()&0o111 == 0 {
		return "", false
	}
	return cand, true
}

func (l *llamaSummarizer) effectiveServerStartTimeout() time.Duration {
	if l.ServerStartTimeout > 0 {
		return l.ServerStartTimeout
	}
	if l.Timeout > 0 && l.Timeout < defaultLlamaServerStartTimeout {
		return l.Timeout
	}
	return defaultLlamaServerStartTimeout
}

// buildLlamaServerArgs constructs llama-server arguments for one job. It ALWAYS
// passes -lm none and -lzm off (never mmap/lazy-load on the AI guest's GPU), binds
// only a private AF_UNIX .sock path (no TCP listener), disables prompt cache
// RAM overhead (-np 1 -cram 0 --no-cache-prompt), and matches llama-cli's
// decoding settings (--reasoning off, --temp 0.1, -fa on, -c, -t, --offline).
func (l *llamaSummarizer) buildLlamaServerArgs(modelPath, sockPath string) []string {
	threads := l.Threads
	if threads <= 0 {
		threads = 8
	}
	ctxSize := l.effectiveCtxSize()
	return []string{
		"-m", modelPath,
		// Mandatory: NEVER memory-map or lazy-load a model on the AI guest's Radeon 8060S.
		"-lm", "none",
		"-lzm", "off",
		"--offline",
		"-ngl", "all",
		"-fa", "on",
		"-t", strconv.Itoa(threads),
		"-c", strconv.Itoa(ctxSize),
		"-np", "1",
		"-cram", "0",
		"--no-cache-prompt",
		"--no-warmup",
		"--reasoning", "off",
		"--temp", "0.1",
		"--no-webui",
		"--no-slots",
		"--host", sockPath,
		"--log-colors", "off",
		"-lv", "1",
	}
}

// validateLlamaServerArgs enforces both the no-mmap/no-lazy safety invariant
// and strict Unix-socket-only isolation (no TCP listener, no network tunnel).
func validateLlamaServerArgs(args []string) error {
	if err := validateLlamaArgs(args); err != nil {
		return err
	}
	sawOffline := false
	sawParallelOne := false
	hostCount := 0
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "--offline":
			sawOffline = true
		case a == "--port" || strings.HasPrefix(a, "--port="):
			return errors.New("refusing llama-server invocation with TCP --port")
		case a == "--connect" || a == "--connect-code" || strings.HasPrefix(a, "--connect=") ||
			a == "--webui-mcp-proxy" || a == "--ui-mcp-proxy":
			return errors.New("refusing llama-server invocation with remote network flag")
		case a == "-np" || a == "--parallel":
			if i+1 >= len(args) {
				return errors.New("missing value for -np")
			}
			if args[i+1] != "1" {
				return fmt.Errorf("refusing llama-server invocation with -np %q (must be 1)", args[i+1])
			}
			sawParallelOne = true
			i++
		case strings.HasPrefix(a, "-np=") || strings.HasPrefix(a, "--parallel="):
			_, val, _ := strings.Cut(a, "=")
			if val != "1" {
				return fmt.Errorf("refusing llama-server invocation with %s (must be 1)", a)
			}
			sawParallelOne = true
		case a == "--host":
			if i+1 >= len(args) {
				return errors.New("missing value for --host")
			}
			if err := validateUnixSocketHost(args[i+1]); err != nil {
				return err
			}
			hostCount++
			i++
		case strings.HasPrefix(a, "--host="):
			_, val, _ := strings.Cut(a, "=")
			if err := validateUnixSocketHost(val); err != nil {
				return err
			}
			hostCount++
		}
	}
	if !sawOffline {
		return errors.New("refusing llama-server invocation without --offline")
	}
	if !sawParallelOne {
		return errors.New("refusing llama-server invocation without -np 1")
	}
	if hostCount != 1 {
		return errors.New("refusing llama-server invocation without a single Unix socket --host")
	}
	return nil
}

func validateUnixSocketHost(host string) error {
	if host == "" || !filepath.IsAbs(host) {
		return errors.New("refusing llama-server --host that is not an absolute path")
	}
	if !strings.HasSuffix(host, ".sock") {
		return errors.New("refusing llama-server --host that does not end with .sock")
	}
	if strings.ContainsAny(host, ", \t\r\n") {
		return errors.New("refusing llama-server --host with multiple or whitespace addresses")
	}
	if len(host) > maxUnixSocketPathLen {
		return errors.New("llama-server Unix socket path exceeds length limit")
	}
	return nil
}

// prepareLlamaSocketPath chooses a private .sock path inside jobDir when it
// fits within sun_path limits, or falls back to a short mode-0700 private
// directory cleaned up by session.Close.
func prepareLlamaSocketPath(jobDir string) (sockPath string, ownedDir string, err error) {
	if jobDir != "" {
		if info, statErr := os.Stat(jobDir); statErr == nil && info.IsDir() {
			cand := filepath.Join(jobDir, "llama.sock")
			if len(cand) <= maxUnixSocketPathLen {
				if rmErr := os.Remove(cand); rmErr != nil && !errors.Is(rmErr, os.ErrNotExist) {
					return "", "", errors.New("cannot clear stale socket")
				}
				return cand, "", nil
			}
		}
	}
	makeShort := func(base string) (string, string, error) {
		dir, err := os.MkdirTemp(base, "lnk-")
		if err != nil {
			return "", "", errors.New("cannot create private socket dir")
		}
		if err := os.Chmod(dir, 0o700); err != nil {
			_ = os.RemoveAll(dir)
			return "", "", errors.New("cannot secure private socket dir")
		}
		cand := filepath.Join(dir, "l.sock")
		if len(cand) > maxUnixSocketPathLen {
			_ = os.RemoveAll(dir)
			return "", "", errors.New("socket path too long")
		}
		return cand, dir, nil
	}
	if cand, dir, mkErr := makeShort(""); mkErr == nil {
		return cand, dir, nil
	}
	if os.TempDir() != "/tmp" {
		if cand, dir, mkErr := makeShort("/tmp"); mkErr == nil {
			return cand, dir, nil
		}
	}
	return "", "", errors.New("socket path too long")
}

func llamaServerEnv(base []string) []string {
	stripped := withoutEnvKeys(base,
		"LLAMA_ARG_HOST",
		"LLAMA_ARG_PORT",
		"LLAMA_ARG_CONNECT",
		"LLAMA_ARG_CONNECT_CODE",
		"LLAMA_ARG_REUSE_PORT",
	)
	return withEnvOverrides(stripped, map[string]string{
		"LLAMA_ARG_LOAD_MODE": "none",
		"LLAMA_ARG_LAZY_MODE": "off",
	})
}

func withoutEnvKeys(base []string, drop ...string) []string {
	if len(drop) == 0 {
		return base
	}
	skip := make(map[string]struct{}, len(drop))
	for _, k := range drop {
		skip[k] = struct{}{}
	}
	out := make([]string, 0, len(base))
	for _, kv := range base {
		if key, _, ok := strings.Cut(kv, "="); ok {
			if _, rm := skip[key]; rm {
				continue
			}
		}
		out = append(out, kv)
	}
	return out
}

func (l *llamaSummarizer) startLlamaServer(ctx context.Context, serverBin, modelPath, jobDir string) (*llamaServerSession, error) {
	info, err := os.Stat(serverBin)
	if err != nil || info.IsDir() || info.Mode()&0o111 == 0 {
		return nil, &llamaServerFallbackError{safeReason: "server binary missing"}
	}

	sockPath, ownedDir, err := prepareLlamaSocketPath(jobDir)
	if err != nil {
		return nil, &llamaServerFallbackError{safeReason: "socket setup failed"}
	}
	cleanupDir := func() {
		_ = os.Remove(sockPath)
		if ownedDir != "" {
			_ = os.RemoveAll(ownedDir)
		}
	}

	args := l.buildLlamaServerArgs(modelPath, sockPath)
	if err := validateLlamaServerArgs(args); err != nil {
		cleanupDir()
		return nil, newJobError(contract.WorkerFailInternal, "llama-server safety check", err)
	}

	serverCtx, serverCancel := context.WithCancel(ctx)
	cmd := exec.CommandContext(serverCtx, serverBin, args...)
	cmd.Stdin = nil
	cmd.Env = llamaServerEnv(os.Environ())

	stdout := &lockedCappedBuffer{buf: cappedBuffer{max: 64 << 10}}
	stderr := &lockedCappedBuffer{buf: cappedBuffer{max: 64 << 10}}
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	configureSubprocess(cmd)

	if err := cmd.Start(); err != nil {
		serverCancel()
		cleanupDir()
		return nil, &llamaServerFallbackError{safeReason: "server start failed"}
	}

	tr := &http.Transport{
		Proxy: nil,
		DialContext: func(dctx context.Context, _, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(dctx, "unix", sockPath)
		},
		MaxIdleConns:    1,
		IdleConnTimeout: 30 * time.Second,
	}
	sess := &llamaServerSession{
		cmd:       cmd,
		pid:       cmd.Process.Pid,
		cancel:    serverCancel,
		waitDone:  make(chan struct{}),
		stderr:    stderr,
		sockPath:  sockPath,
		ownedDir:  ownedDir,
		transport: tr,
		client: &http.Client{
			Transport: tr,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		stepTimeout: l.Timeout,
		stopGrace:   llamaServerStopGrace,
	}
	go func() {
		sess.waitErr = cmd.Wait()
		close(sess.waitDone)
	}()

	if err := sess.waitReady(ctx, l.effectiveServerStartTimeout()); err != nil {
		sess.Close()
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		stderrText := sess.stderr.String()
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return nil, newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
		return nil, err
	}
	// Clear startup warnings so per-step stderr checks see only that step.
	sess.stderr.Reset()
	return sess, nil
}

func (s *llamaServerSession) waitReady(ctx context.Context, timeout time.Duration) error {
	startCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	ticker := time.NewTicker(llamaServerPollInterval)
	defer ticker.Stop()

	for {
		if s.checkHealth(startCtx) {
			return nil
		}
		select {
		case <-s.waitDone:
			return &llamaServerFallbackError{safeReason: "server exited during startup"}
		case <-ctx.Done():
			return ctx.Err()
		case <-startCtx.Done():
			return &llamaServerFallbackError{safeReason: "server startup timed out"}
		case <-ticker.C:
		}
	}
}

func (s *llamaServerSession) checkHealth(ctx context.Context) bool {
	if _, err := os.Stat(s.sockPath); err != nil {
		return false
	}
	probeCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(probeCtx, http.MethodGet, "http://llama.unix/health", nil)
	if err != nil {
		return false
	}
	resp, err := s.client.Do(req)
	if err != nil {
		return false
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	_ = resp.Body.Close()
	return resp.StatusCode == http.StatusOK
}

// Close terminates the llama-server process group cleanly, waits for exit so
// memory is released before returning, and deletes the Unix socket.
func (s *llamaServerSession) Close() {
	s.closeOnce.Do(func() {
		s.transport.CloseIdleConnections()
		s.cancel()

		select {
		case <-s.waitDone:
		default:
			if s.pid > 0 {
				_ = syscall.Kill(-s.pid, syscall.SIGTERM)
			}
			grace := s.stopGrace
			if grace <= 0 {
				grace = llamaServerStopGrace
			}
			t := time.NewTimer(grace)
			select {
			case <-s.waitDone:
				t.Stop()
			case <-t.C:
				if s.pid > 0 {
					_ = syscall.Kill(-s.pid, syscall.SIGKILL)
				}
				<-s.waitDone
			}
		}

		if s.sockPath != "" {
			_ = os.Remove(s.sockPath)
		}
		if s.ownedDir != "" {
			_ = os.RemoveAll(s.ownedDir)
		}
	})
}

func (s *llamaServerSession) complete(ctx context.Context, sysPrompt, userPrompt string, maxTokens int) (string, error) {
	select {
	case <-s.waitDone:
		stderrText := s.stderr.String()
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return "", newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
		return "", &llamaServerFallbackError{safeReason: "server exited before request"}
	default:
	}

	if maxTokens <= 0 {
		maxTokens = defaultSummaryMaxTokens
	}
	msgs := make([]llamaChatMessage, 0, 2)
	if sysPrompt != "" {
		msgs = append(msgs, llamaChatMessage{Role: "system", Content: sysPrompt})
	}
	msgs = append(msgs, llamaChatMessage{Role: "user", Content: userPrompt})

	reqBody, err := json.Marshal(llamaChatRequest{
		Messages:    msgs,
		MaxTokens:   maxTokens,
		Temperature: 0.1,
		CachePrompt: false,
	})
	if err != nil {
		return "", newJobError(contract.WorkerFailInternal, "encode llama request", err)
	}

	// Keep stderr scoped to this step so an earlier shrunk context-overflow
	// line cannot misclassify a later step's empty reply.
	s.stderr.Reset()

	reqCtx := ctx
	var cancel context.CancelFunc
	if s.stepTimeout > 0 {
		reqCtx, cancel = context.WithTimeout(ctx, s.stepTimeout)
		defer cancel()
	}

	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, "http://llama.unix/v1/chat/completions", bytes.NewReader(reqBody))
	if err != nil {
		return "", newJobError(contract.WorkerFailInternal, "build llama request", err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")

	resp, err := s.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			s.Close()
			return "", ctx.Err()
		}
		if reqCtx.Err() != nil {
			// Stop the server so an active hung decode slot cannot linger.
			s.Close()
			return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", errors.New("timed out"))
		}
		// Transport error: reap the process to gather stderr and prevent leaks.
		s.Close()
		stderrText := s.stderr.String()
		if ce, ok := parseContextExceeded(stderrText); ok {
			return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
		}
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return "", newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
		return "", &llamaServerFallbackError{safeReason: "server connection failed"}
	}
	defer resp.Body.Close()

	body, readErr := io.ReadAll(io.LimitReader(resp.Body, maxLlamaResponseBytes+1))
	if readErr != nil {
		if ctx.Err() != nil {
			s.Close()
			return "", ctx.Err()
		}
		if reqCtx.Err() != nil {
			s.Close()
			return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", errors.New("timed out"))
		}
		s.Close()
		stderrText := s.stderr.String()
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return "", newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
		return "", &llamaServerFallbackError{safeReason: "server read failed"}
	}
	if len(body) > maxLlamaResponseBytes {
		return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", errors.New("response too large"))
	}

	stderrText := s.stderr.String()
	if resp.StatusCode != http.StatusOK {
		return "", classifyLlamaServerHTTPError(resp.StatusCode, body, stderrText)
	}

	var doc llamaChatResponse
	if err := json.Unmarshal(body, &doc); err != nil {
		if ce, ok := parseContextExceeded(stderrText); ok {
			return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
		}
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return "", newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
		return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", errors.New("invalid response"))
	}

	content := ""
	if len(doc.Choices) > 0 {
		content = doc.Choices[0].Message.Content
	}
	if cleanSummary(content) == "" {
		if ce, ok := parseContextExceeded(stderrText); ok {
			return "", newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
		}
		if classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
			return "", newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
		}
	}
	return content, nil
}

// classifyLlamaServerHTTPError turns a non-200 HTTP error body + stderr into a
// privacy-safe error without ever copying raw response text or stderr.
func classifyLlamaServerHTTPError(statusCode int, body []byte, stderrText string) error {
	var er llamaErrorResponse
	_ = json.Unmarshal(body, &er)

	if er.Error.Type == "exceed_context_size_error" {
		ce := &contextExceededError{
			requestTokens: er.Error.NPromptTokens,
			ctxTokens:     er.Error.NCtx,
		}
		if ce.requestTokens == 0 || ce.ctxTokens == 0 {
			if parsed, ok := parseContextExceeded(er.Error.Message); ok {
				if ce.requestTokens == 0 {
					ce.requestTokens = parsed.requestTokens
				}
				if ce.ctxTokens == 0 {
					ce.ctxTokens = parsed.ctxTokens
				}
			}
		}
		if ce.requestTokens == 0 || ce.ctxTokens == 0 {
			if parsed, ok := parseContextExceeded(stderrText); ok {
				if ce.requestTokens == 0 {
					ce.requestTokens = parsed.requestTokens
				}
				if ce.ctxTokens == 0 {
					ce.ctxTokens = parsed.ctxTokens
				}
			}
		}
		return newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
	}
	if ce, ok := parseContextExceeded(er.Error.Message); ok {
		return newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
	}
	if ce, ok := parseContextExceeded(stderrText); ok {
		return newJobError(contract.WorkerFailSummarizeFailed, "llama-server", ce)
	}
	if classifySubprocessFailure(er.Error.Message, "") == contract.WorkerFailGPUUnavailable ||
		classifySubprocessFailure(stderrText, "") == contract.WorkerFailGPUUnavailable {
		return newJobError(contract.WorkerFailGPUUnavailable, "llama-server", errors.New("gpu error"))
	}
	switch statusCode {
	case http.StatusNotFound, http.StatusMethodNotAllowed, http.StatusNotImplemented:
		return &llamaServerFallbackError{safeReason: "unsupported endpoint"}
	}
	return newJobError(contract.WorkerFailSummarizeFailed, "llama-server", fmt.Errorf("HTTP %d", statusCode))
}
