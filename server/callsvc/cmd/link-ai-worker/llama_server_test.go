package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// TestFakeLlamaServerHelper acts as an in-process-compiled fake llama-server
// binary when invoked by tests via a thin wrapper script with
// LINK_FAKE_LLAMA_SERVER_HELPER=1. It implements a real AF_UNIX HTTP server
// (/health and /v1/chat/completions) with controllable modes for startup,
// retries, crashes, timeouts, GPU errors, and SIGTERM/SIGKILL handling.
func TestFakeLlamaServerHelper(t *testing.T) {
	if os.Getenv("LINK_FAKE_LLAMA_SERVER_HELPER") != "1" {
		return
	}
	os.Exit(runFakeLlamaServer(os.Args))
}

func runFakeLlamaServer(argv []string) int {
	// Extract the args after "--".
	var args []string
	for i, a := range argv {
		if a == "--" {
			args = argv[i+1:]
			break
		}
	}

	var model, host string
	hasLMNone := false
	hasLZMOff := false
	for i := 0; i < len(args); i++ {
		switch args[i] {
		case "-m":
			if i+1 < len(args) {
				model = args[i+1]
				i++
			}
		case "--host":
			if i+1 < len(args) {
				host = args[i+1]
				i++
			}
		case "-lm":
			if i+1 < len(args) && args[i+1] == "none" {
				hasLMNone = true
			}
			i++
		case "-lzm":
			if i+1 < len(args) && args[i+1] == "off" {
				hasLZMOff = true
			}
			i++
		}
	}

	stateDir := os.Getenv("FAKE_SRV_STATE_DIR")
	mode := os.Getenv("FAKE_SRV_MODE")

	// Record start event (pid, model, env, args) for test assertions.
	if stateDir != "" {
		rec := fmt.Sprintf("PID=%d MODEL=%s ENV_LM=%s ENV_LZM=%s ENV_HOST=%s ENV_PORT=%s ARGS=%s\n",
			os.Getpid(),
			filepath.Base(model),
			os.Getenv("LLAMA_ARG_LOAD_MODE"),
			os.Getenv("LLAMA_ARG_LAZY_MODE"),
			os.Getenv("LLAMA_ARG_HOST"),
			os.Getenv("LLAMA_ARG_PORT"),
			strings.Join(args, " "),
		)
		f, err := os.OpenFile(filepath.Join(stateDir, "starts.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
		if err == nil {
			_, _ = f.WriteString(rec)
			_ = f.Close()
		}
		// Optional: check if another model's PID was still alive when we started!
		if prevRaw, err := os.ReadFile(filepath.Join(stateDir, "active.pid")); err == nil {
			if prevPID, err := strconv.Atoi(strings.TrimSpace(string(prevRaw))); err == nil && prevPID > 0 && prevPID != os.Getpid() {
				if syscall.Kill(prevPID, 0) == nil {
					_ = os.WriteFile(filepath.Join(stateDir, "overlap.flag"), []byte(strconv.Itoa(prevPID)), 0o600)
				}
			}
		}
		_ = os.WriteFile(filepath.Join(stateDir, "active.pid"), []byte(strconv.Itoa(os.Getpid())), 0o600)
	}

	if !hasLMNone || !hasLZMOff {
		fmt.Fprintln(os.Stderr, "missing -lm none or -lzm off")
		return 99
	}

	switch mode {
	case "startup_fail":
		fmt.Fprintln(os.Stderr, "error: unknown argument --host GEHEIM_STARTUP_ERR")
		return 2
	case "startup_gpu_oom":
		if strings.Contains(model, "31B") || os.Getenv("FAKE_SRV_OOM_ALL") == "1" {
			fmt.Fprintln(os.Stderr, "ggml_vulkan: failed vk::OutOfDeviceMemory GEHEIM_GPU_ERR")
			return 1
		}
	case "startup_hang":
		// Bind nothing and sleep forever until killed.
		if os.Getenv("FAKE_SRV_IGNORE_TERM") == "1" {
			signal.Ignore(syscall.SIGTERM)
		}
		select {}
	}

	if host == "" || !strings.HasSuffix(host, ".sock") {
		fmt.Fprintln(os.Stderr, "expected unix socket --host")
		return 3
	}
	_ = os.Remove(host)
	ln, err := net.Listen("unix", host)
	if err != nil {
		fmt.Fprintf(os.Stderr, "listen unix: %v\n", err)
		return 4
	}
	defer ln.Close()

	var reqCount atomic.Int32
	var ready atomic.Bool
	if mode != "health_503_forever" {
		// Brief loading phase like real llama-server (returns 503 once or briefly).
		go func() {
			time.Sleep(20 * time.Millisecond)
			ready.Store(true)
		}()
	}

	if os.Getenv("FAKE_SRV_IGNORE_TERM") == "1" {
		signal.Ignore(syscall.SIGTERM)
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		if !ready.Load() {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte(`{"error":{"code":503,"message":"Loading model","type":"unavailable_error"}}`))
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"status":"ok"}`))
	})
	mux.HandleFunc("/v1/chat/completions", func(w http.ResponseWriter, r *http.Request) {
		n := reqCount.Add(1)
		var req llamaChatRequest
		_ = json.NewDecoder(r.Body).Decode(&req)
		if stateDir != "" {
			f, err := os.OpenFile(filepath.Join(stateDir, "requests.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
			if err == nil {
				_, _ = fmt.Fprintf(f, "PID=%d MODEL=%s REQ=%d MSGS=%d MAX=%d CACHE=%v\n",
					os.Getpid(), filepath.Base(model), n, len(req.Messages), req.MaxTokens, req.CachePrompt)
				_ = f.Close()
			}
		}

		userMsg := ""
		for _, m := range req.Messages {
			if m.Role == "user" {
				userMsg = m.Content
			}
		}

		switch mode {
		case "unsupported_404":
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":{"code":404,"message":"not found"}}`))
			return
		case "hang_request":
			time.Sleep(30 * time.Second)
			return
		case "crash_step2":
			if n >= 2 {
				// Exit abruptly mid-response without writing anything.
				os.Exit(137)
			}
		case "gpu_oom_step2":
			if strings.Contains(model, "31B") && n >= 2 {
				fmt.Fprintln(os.Stderr, "ggml_vulkan: failed vk::OutOfDeviceMemory GEHEIM_MID_GPU")
				w.WriteHeader(http.StatusInternalServerError)
				_, _ = w.Write([]byte(`{"error":{"code":500,"message":"vk::OutOfDeviceMemory GEHEIM_MID_GPU","type":"server_error"}}`))
				return
			}
		case "fallback_31b_http500":
			if strings.Contains(model, "31B") {
				// Simulate slight delay on SIGTERM handling so parent must wait!
				w.WriteHeader(http.StatusInternalServerError)
				_, _ = w.Write([]byte(`{"error":{"code":500,"message":"internal error GEHEIM_500_BODY","type":"server_error"}}`))
				return
			}
		case "ctx_shrink":
			if len(userMsg) > 900 {
				fmt.Fprintln(os.Stderr, "0.04.000 E srv send_error: request (8216 tokens) exceeds the available context size (8192 tokens) GEHEIM_STDERR_CTX")
				w.WriteHeader(http.StatusBadRequest)
				_, _ = w.Write([]byte(`{"error":{"code":400,"message":"request (8216 tokens) exceeds the available context size (8192 tokens) GEHEIM_HTTP_CTX","type":"exceed_context_size_error","n_prompt_tokens":8216,"n_ctx":8192}}`))
				return
			}
		case "ctx_then_empty":
			if n == 1 {
				fmt.Fprintln(os.Stderr, "0.04.000 E srv send_error: request (8216 tokens) exceeds the available context size (8192 tokens)")
				w.WriteHeader(http.StatusBadRequest)
				_, _ = w.Write([]byte(`{"error":{"code":400,"message":"request (8216 tokens) exceeds the available context size (8192 tokens)","type":"exceed_context_size_error","n_prompt_tokens":8216,"n_ctx":8192}}`))
				return
			}
			// Subsequent step returns empty content with NO stderr context error!
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"choices":[{"message":{"role":"assistant","content":"   "}}]}`))
			return
		case "empty_200_gpu_stderr":
			fmt.Fprintln(os.Stderr, "E srv ggml_vulkan: failed: Cannot allocate memory GEHEIM_EMPTY_GPU")
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"choices":[{"message":{"role":"assistant","content":""}}]}`))
			return
		}

		reply := "Korte notitie over dit deel."
		if strings.Contains(userMsg, "Partial summaries:") {
			reply = "De afspraak staat definitief voor donderdag om 14:30."
		} else if strings.Contains(userMsg, "Transcript:") {
			reply = "De beller vroeg om vrijdag terug te bellen.\n\nTerugbellen: vrijdagochtend."
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]any{"role": "assistant", "content": reply}},
			},
		})
	})

	srv := &http.Server{Handler: mux}
	if os.Getenv("FAKE_SRV_IGNORE_TERM") != "1" {
		sigCh := make(chan os.Signal, 1)
		signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT)
		go func() {
			<-sigCh
			if os.Getenv("FAKE_SRV_SLOW_EXIT_MS") != "" {
				if ms, err := strconv.Atoi(os.Getenv("FAKE_SRV_SLOW_EXIT_MS")); err == nil && ms > 0 {
					time.Sleep(time.Duration(ms) * time.Millisecond)
				}
			}
			_ = srv.Close()
		}()
	}

	_ = srv.Serve(ln)
	return 0
}

// writeFakeLlamaServerWrapper writes an executable script named llama-server
// in dir that re-execs the current test binary in helper mode.
func writeFakeLlamaServerWrapper(t *testing.T, dir string) string {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	wrapper := filepath.Join(dir, "llama-server")
	script := fmt.Sprintf("#!/bin/sh\nexec env LINK_FAKE_LLAMA_SERVER_HELPER=1 %q -test.run=^TestFakeLlamaServerHelper$ -- \"$@\"\n", exe)
	if err := os.WriteFile(wrapper, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	return wrapper
}

// writeFakeLlamaCLI creates a minimal llama-cli script that records its
// invocations and checks -lm none -lzm off.
func writeFakeLlamaCLI(t *testing.T, dir, logPath string) string {
	t.Helper()
	bin := filepath.Join(dir, "llama-cli")
	script := `#!/bin/sh
set -eu
echo "CLI ARGS=$*" >> "` + logPath + `"
out=""
has_lm=0
has_lzm=0
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out="$2"; shift 2 ;;
    -lm) [ "$2" = "none" ] && has_lm=1; shift 2 ;;
    -lzm) [ "$2" = "off" ] && has_lzm=1; shift 2 ;;
    *) shift ;;
  esac
done
[ "$has_lm" -eq 1 ] && [ "$has_lzm" -eq 1 ] || exit 99
printf 'User:\nprompt\n\nAssistant:\nCLI fallback samenvatting.\n' > "$out"
`
	if err := os.WriteFile(bin, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	return bin
}

func assertPIDDead(t *testing.T, pid int) {
	t.Helper()
	if pid <= 0 {
		t.Fatalf("invalid pid %d", pid)
	}
	if err := syscall.Kill(pid, 0); !errors.Is(err, syscall.ESRCH) {
		t.Errorf("server process pid %d still alive (kill 0 err=%v)", pid, err)
	}
}

func parsePIDs(t *testing.T, path string) []int {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read %s: %v", path, err)
	}
	var pids []int
	for _, line := range strings.Split(strings.TrimSpace(string(raw)), "\n") {
		if line == "" {
			continue
		}
		for _, field := range strings.Fields(line) {
			if strings.HasPrefix(field, "PID=") {
				p, err := strconv.Atoi(strings.TrimPrefix(field, "PID="))
				if err != nil {
					t.Fatalf("parse pid from %q: %v", line, err)
				}
				pids = append(pids, p)
			}
		}
	}
	return pids
}

func TestValidateLlamaServerArgsAndEnv(t *testing.T) {
	l := &llamaSummarizer{
		BinPath:          "/opt/link-ai/llama.cpp/bin/llama-cli",
		PrimaryModelPath: "/var/lib/link-ai/models/gemma-4-31B_q4_0-it.gguf",
		Threads:          8,
		CtxSize:          8192,
	}
	sock := "/var/lib/link-ai/work/job-123/llama.sock"
	args := l.buildLlamaServerArgs(l.PrimaryModelPath, sock)
	if err := validateLlamaServerArgs(args); err != nil {
		t.Fatalf("buildLlamaServerArgs failed validation: %v (args=%v)", err, args)
	}

	joined := " " + strings.Join(args, " ") + " "
	for _, want := range []string{
		" -lm none ", " -lzm off ", " --offline ", " -np 1 ", " -cram 0 ",
		" --no-cache-prompt ", " --no-warmup ", " --reasoning off ",
		" --temp 0.1 ", " --no-webui ", " --no-slots ", " --host " + sock + " ",
	} {
		if !strings.Contains(joined, want) {
			t.Errorf("server args missing %q: %v", strings.TrimSpace(want), args)
		}
	}
	for _, forbid := range []string{" --port ", " --no-mmap ", " --mmap ", " --connect "} {
		if strings.Contains(joined, forbid) {
			t.Errorf("server args contain forbidden flag %q: %v", strings.TrimSpace(forbid), args)
		}
	}

	base := []string{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock"}
	if err := validateLlamaServerArgs(base); err != nil {
		t.Fatalf("valid base rejected: %v", err)
	}

	badCases := [][]string{
		{"-m", "m.gguf", "-lm", "auto", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "on", "--offline", "-np", "1", "--host", "/tmp/a.sock"},
		{"-m", "m.gguf", "-lm", "none", "--offline", "-np", "1", "--host", "/tmp/a.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "-np", "1", "--host", "/tmp/a.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "2", "--host", "/tmp/a.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "127.0.0.1"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "0.0.0.0"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "relative.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock,127.0.0.1"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock", "--host", "/tmp/b.sock"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock", "--port", "8080"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/tmp/a.sock", "--connect"},
		{"-m", "m.gguf", "-lm", "none", "-lzm", "off", "--offline", "-np", "1", "--host", "/" + strings.Repeat("a", maxUnixSocketPathLen) + ".sock"},
	}
	for _, bad := range badCases {
		if err := validateLlamaServerArgs(bad); err == nil {
			t.Errorf("validateLlamaServerArgs(%v) accepted unsafe args", bad)
		}
	}

	env := llamaServerEnv([]string{
		"PATH=/usr/bin",
		"LLAMA_ARG_LOAD_MODE=mmap",
		"LLAMA_ARG_LAZY_MODE=on",
		"LLAMA_ARG_HOST=0.0.0.0",
		"LLAMA_ARG_PORT=8080",
		"LLAMA_ARG_CONNECT=1",
	})
	envMap := make(map[string]string, len(env))
	for _, kv := range env {
		k, v, _ := strings.Cut(kv, "=")
		envMap[k] = v
	}
	if envMap["LLAMA_ARG_LOAD_MODE"] != "none" || envMap["LLAMA_ARG_LAZY_MODE"] != "off" {
		t.Fatalf("unsafe load/lazy env: %+v", envMap)
	}
	for _, drop := range []string{"LLAMA_ARG_HOST", "LLAMA_ARG_PORT", "LLAMA_ARG_CONNECT"} {
		if _, exists := envMap[drop]; exists {
			t.Errorf("env still contains %s", drop)
		}
	}
}

func TestLlamaServerLoadsOncePerJobReleasesMemoryAndKeepsPrivacy(t *testing.T) {
	dir := t.TempDir()
	stateDir := filepath.Join(dir, "state")
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
	if err := os.WriteFile(primary, []byte("fake31b"), 0o600); err != nil {
		t.Fatal(err)
	}
	cliLog := filepath.Join(dir, "cli.log")
	cliBin := writeFakeLlamaCLI(t, dir, cliLog)
	writeFakeLlamaServerWrapper(t, dir) // auto-discovered sibling

	// Poison parent env to prove llamaServerEnv strips TCP/mmap overrides.
	t.Setenv("LLAMA_ARG_LOAD_MODE", "mmap")
	t.Setenv("LLAMA_ARG_LAZY_MODE", "on")
	t.Setenv("LLAMA_ARG_HOST", "0.0.0.0")
	t.Setenv("LLAMA_ARG_PORT", "9999")
	t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
	t.Setenv("FAKE_SRV_MODE", "ok")

	var logs bytes.Buffer
	l := &llamaSummarizer{
		BinPath:          cliBin,
		PrimaryModelPath: primary,
		Threads:          4,
		CtxSize:          8192,
		Timeout:          10 * time.Second,
		Log:              newLogger(&logs),
	}

	const canary = "GEHEIM_TRANSCRIPT_SNIPPET_42"

	// Job 1: single-chunk (2 passes: evidence + final) -> 1 server start, 2 requests.
	job1Dir := filepath.Join(dir, "job1")
	if err := os.MkdirAll(job1Dir, 0o700); err != nil {
		t.Fatal(err)
	}
	segs1 := []contract.WorkerSegment{
		{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 2000, Text: canary},
	}
	summary1, model1, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs1, job1Dir)
	if err != nil {
		t.Fatalf("job1 Summarize: %v", err)
	}
	if model1 != "gemma-4-31B_q4_0-it" || !strings.Contains(summary1, "Terugbellen: vrijdagochtend.") {
		t.Fatalf("job1 got (%q, %q)", model1, summary1)
	}
	if _, err := os.Stat(cliLog); err == nil {
		t.Fatal("llama-cli was invoked unexpectedly when llama-server was available")
	}

	pids := parsePIDs(t, filepath.Join(stateDir, "starts.log"))
	if len(pids) != 1 {
		t.Fatalf("expected 1 server start for job1, got %d", len(pids))
	}
	assertPIDDead(t, pids[0])
	if _, err := os.Stat(filepath.Join(job1Dir, "llama.sock")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("socket not removed after job1: err=%v", err)
	}

	reqsRaw, err := os.ReadFile(filepath.Join(stateDir, "requests.log"))
	if err != nil {
		t.Fatal(err)
	}
	reqLines := strings.Split(strings.TrimSpace(string(reqsRaw)), "\n")
	if len(reqLines) != 2 {
		t.Fatalf("expected 2 requests for single-chunk job, got %d:\n%s", len(reqLines), reqsRaw)
	}
	for i, line := range reqLines {
		if !strings.Contains(line, "CACHE=false") {
			t.Errorf("request %d did not set cache_prompt=false: %s", i, line)
		}
	}

	startsRaw, _ := os.ReadFile(filepath.Join(stateDir, "starts.log"))
	if !strings.Contains(string(startsRaw), "ENV_LM=none ENV_LZM=off ENV_HOST= ENV_PORT=") {
		t.Fatalf("unexpected child env:\n%s", startsRaw)
	}
	if strings.Contains(string(startsRaw), canary) {
		t.Fatalf("argv leaked transcript canary:\n%s", startsRaw)
	}

	// Job 2: multi-chunk (3 chunks -> 7 passes: 3*2 + 1 combine) -> 1 new server start, 7 more requests, and long jobDir!
	longJobDir := filepath.Join(dir, strings.Repeat("long-job-dir-segment-", 6))
	if err := os.MkdirAll(longJobDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if len(filepath.Join(longJobDir, "llama.sock")) <= maxUnixSocketPathLen {
		t.Fatal("test setup expected longJobDir to exceed maxUnixSocketPathLen")
	}
	l.MaxChunkChars = 350
	var multiSegs []contract.WorkerSegment
	for i := 0; i < 12; i++ {
		multiSegs = append(multiSegs, contract.WorkerSegment{
			Track:   contract.WorkerTrackRemote,
			StartMS: int64(i * 5000),
			EndMS:   int64(i*5000 + 4000),
			Text:    fmt.Sprintf("Zin %02d met %s over de planning van volgende week donderdag.", i+1, canary),
		})
	}
	summary2, _, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, multiSegs, longJobDir)
	if err != nil {
		t.Fatalf("job2 multi-chunk Summarize: %v", err)
	}
	if !strings.Contains(summary2, "donderdag om 14:30") {
		t.Fatalf("job2 summary = %q", summary2)
	}

	pids2 := parsePIDs(t, filepath.Join(stateDir, "starts.log"))
	if len(pids2) != 2 || pids2[0] == pids2[1] {
		t.Fatalf("expected 1 fresh server per job (total 2 distinct PIDs), got %v", pids2)
	}
	assertPIDDead(t, pids2[1])

	reqsRaw2, _ := os.ReadFile(filepath.Join(stateDir, "requests.log"))
	reqLines2 := strings.Split(strings.TrimSpace(string(reqsRaw2)), "\n")
	if len(reqLines2) < 2+7 {
		t.Fatalf("expected >= 7 requests for 3-chunk job (total >= 9), got %d:\n%s", len(reqLines2), reqsRaw2)
	}

	// Verify privacy in worker logs.
	if strings.Contains(logs.String(), canary) || strings.Contains(logs.String(), "vrijdagochtend") {
		t.Fatalf("logs leaked private text:\n%s", logs.String())
	}
}

func TestLlamaServerContextShrinkReusesLoadedModelAndIsolatesStderr(t *testing.T) {
	dir := t.TempDir()
	stateDir := filepath.Join(dir, "state")
	_ = os.MkdirAll(stateDir, 0o700)
	primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
	fallback := filepath.Join(dir, "gemma-4-26B_q4_0-it.gguf")
	_ = os.WriteFile(primary, []byte("31b"), 0o600)
	_ = os.WriteFile(fallback, []byte("26b"), 0o600)

	cliLog := filepath.Join(dir, "cli.log")
	cliBin := writeFakeLlamaCLI(t, dir, cliLog)
	writeFakeLlamaServerWrapper(t, dir)

	var segs []contract.WorkerSegment
	for i := 0; i < 18; i++ {
		segs = append(segs, contract.WorkerSegment{
			Track:   contract.WorkerTrackRemote,
			StartMS: int64(i * 5000),
			EndMS:   int64(i*5000 + 3000),
			Text:    fmt.Sprintf("GEHEIM_SHRINK_WOORD zin %02d over de afspraak van donderdag.", i+1),
		})
	}

	t.Run("shrinks budget on HTTP 400 exceed_context_size_error without reloading model", func(t *testing.T) {
		t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
		t.Setenv("FAKE_SRV_MODE", "ctx_shrink")
		var logs bytes.Buffer
		l := &llamaSummarizer{
			BinPath:           cliBin,
			PrimaryModelPath:  primary,
			FallbackModelPath: fallback,
			Threads:           2,
			CtxSize:           8192,
			MaxChunkChars:     1400,
			Timeout:           10 * time.Second,
			Log:               newLogger(&logs),
		}
		summary, model, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, segs, t.TempDir())
		if err != nil {
			t.Fatalf("Summarize: %v", err)
		}
		if model != "gemma-4-31B_q4_0-it" {
			t.Fatalf("model = %q, want primary 31B", model)
		}
		if !strings.Contains(summary, "donderdag om 14:30") {
			t.Fatalf("summary = %q", summary)
		}
		pids := parsePIDs(t, filepath.Join(stateDir, "starts.log"))
		if len(pids) != 1 {
			t.Fatalf("expected 1 server start (reused across shrink retry), got %d", len(pids))
		}
		assertPIDDead(t, pids[0])

		logText := logs.String()
		for _, want := range []string{"request_tokens=8216", "ctx_tokens=8192", "retrying with smaller chunks"} {
			if !strings.Contains(logText, want) {
				t.Errorf("logs missing %q:\n%s", want, logText)
			}
		}
		for _, forbid := range []string{"GEHEIM_SHRINK_WOORD", "GEHEIM_HTTP_CTX", "GEHEIM_STDERR_CTX"} {
			if strings.Contains(logText, forbid) {
				t.Errorf("logs leaked %q:\n%s", forbid, logText)
			}
		}
	})

	t.Run("stale context-overflow stderr does not poison a later empty 200 reply", func(t *testing.T) {
		st2 := filepath.Join(dir, "state-empty")
		_ = os.MkdirAll(st2, 0o700)
		t.Setenv("FAKE_SRV_STATE_DIR", st2)
		t.Setenv("FAKE_SRV_MODE", "ctx_then_empty")
		l := &llamaSummarizer{
			BinPath:          cliBin,
			PrimaryModelPath: primary,
			Threads:          2,
			CtxSize:          8192,
			MaxChunkChars:    1400,
			Timeout:          10 * time.Second,
		}
		_, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, t.TempDir())
		if !errors.Is(err, errEmptySummary) {
			t.Fatalf("err = %v, want errEmptySummary (not stale contextExceededError)", err)
		}
		var ce *contextExceededError
		if errors.As(err, &ce) {
			t.Fatalf("stale stderr poisoned empty reply as contextExceededError: %v", err)
		}
	})

	t.Run("empty 200 with GPU stderr classifies as gpu_unavailable", func(t *testing.T) {
		st3 := filepath.Join(dir, "state-empty-gpu")
		_ = os.MkdirAll(st3, 0o700)
		t.Setenv("FAKE_SRV_STATE_DIR", st3)
		t.Setenv("FAKE_SRV_MODE", "empty_200_gpu_stderr")
		l := &llamaSummarizer{
			BinPath:          cliBin,
			PrimaryModelPath: primary,
			Threads:          2,
			CtxSize:          8192,
			Timeout:          10 * time.Second,
		}
		_, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs[:1], t.TempDir())
		if failReasonOf(err) != contract.WorkerFailGPUUnavailable {
			t.Fatalf("reason = %q (%v), want gpu_unavailable", failReasonOf(err), err)
		}
	})
}

func TestLlamaServerModelFallbackReleasesPrimaryBeforeStartingSecondary(t *testing.T) {
	cases := []struct {
		name         string
		mode         string
		slowExitMS   string
		wantModel    string
		wantReason   contract.WorkerFailReason
		oomAll       string
		wantNoCLILog bool
	}{
		{
			name:         "primary startup GPU OOM skips CLI and moves to 26B",
			mode:         "startup_gpu_oom",
			wantModel:    "gemma-4-26B_q4_0-it",
			wantNoCLILog: true,
		},
		{
			name:         "both models GPU OOM reports gpu_unavailable without CLI retry",
			mode:         "startup_gpu_oom",
			oomAll:       "1",
			wantReason:   contract.WorkerFailGPUUnavailable,
			wantNoCLILog: true,
		},
		{
			name:         "primary mid-job GPU OOM cleanly stops 31B before starting 26B",
			mode:         "gpu_oom_step2",
			slowExitMS:   "80",
			wantModel:    "gemma-4-26B_q4_0-it",
			wantNoCLILog: true,
		},
		{
			name:         "primary HTTP 500 waits for 31B exit before starting 26B",
			mode:         "fallback_31b_http500",
			slowExitMS:   "80",
			wantModel:    "gemma-4-26B_q4_0-it",
			wantNoCLILog: true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			stateDir := filepath.Join(dir, "state")
			_ = os.MkdirAll(stateDir, 0o700)
			primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
			fallback := filepath.Join(dir, "gemma-4-26B_q4_0-it.gguf")
			_ = os.WriteFile(primary, []byte("31b"), 0o600)
			_ = os.WriteFile(fallback, []byte("26b"), 0o600)

			cliLog := filepath.Join(dir, "cli.log")
			cliBin := writeFakeLlamaCLI(t, dir, cliLog)
			writeFakeLlamaServerWrapper(t, dir)

			t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
			t.Setenv("FAKE_SRV_MODE", tc.mode)
			t.Setenv("FAKE_SRV_SLOW_EXIT_MS", tc.slowExitMS)
			t.Setenv("FAKE_SRV_OOM_ALL", tc.oomAll)

			var logs bytes.Buffer
			l := &llamaSummarizer{
				BinPath:           cliBin,
				PrimaryModelPath:  primary,
				FallbackModelPath: fallback,
				Threads:           2,
				CtxSize:           4096,
				Timeout:           10 * time.Second,
				Log:               newLogger(&logs),
			}
			segs := []contract.WorkerSegment{
				{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 2000, Text: "GEHEIM_FALLBACK_TEXT"},
			}
			_, model, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, t.TempDir())
			if tc.wantModel != "" {
				if err != nil || model != tc.wantModel {
					t.Fatalf("got (model=%q, err=%v), want model=%q", model, err, tc.wantModel)
				}
			} else {
				if failReasonOf(err) != tc.wantReason {
					t.Fatalf("reason = %q (%v), want %q", failReasonOf(err), err, tc.wantReason)
				}
			}
			if tc.wantNoCLILog {
				if _, err := os.Stat(cliLog); err == nil {
					t.Fatal("llama-cli should not have run for GPU/HTTP model failure")
				}
			}
			if _, err := os.Stat(filepath.Join(stateDir, "overlap.flag")); err == nil {
				t.Fatal("secondary model server started while primary model server was still alive!")
			}
			for _, pid := range parsePIDs(t, filepath.Join(stateDir, "starts.log")) {
				assertPIDDead(t, pid)
			}
			for _, secret := range []string{"GEHEIM_FALLBACK_TEXT", "GEHEIM_GPU_ERR", "GEHEIM_MID_GPU", "GEHEIM_500_BODY"} {
				if strings.Contains(logs.String(), secret) {
					t.Errorf("logs leaked %q:\n%s", secret, logs.String())
				}
			}
		})
	}
}

func TestLlamaServerFallsBackToCLISafely(t *testing.T) {
	cases := []struct {
		name           string
		serverBinMode  string // "", "off", "missing"
		fakeServerMode string
		startTimeout   time.Duration
		wantServerRun  bool
	}{
		{
			name:          "explicitly disabled with off",
			serverBinMode: "off",
			wantServerRun: false,
		},
		{
			name:          "explicit missing server binary",
			serverBinMode: "missing",
			wantServerRun: false,
		},
		{
			name:           "server exits during startup",
			fakeServerMode: "startup_fail",
			wantServerRun:  true,
		},
		{
			name:           "server startup timeout",
			fakeServerMode: "health_503_forever",
			startTimeout:   200 * time.Millisecond,
			wantServerRun:  true,
		},
		{
			name:           "server crashes mid-job on step 2",
			fakeServerMode: "crash_step2",
			wantServerRun:  true,
		},
		{
			name:           "server returns 404 unsupported endpoint",
			fakeServerMode: "unsupported_404",
			wantServerRun:  true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			stateDir := filepath.Join(dir, "state")
			_ = os.MkdirAll(stateDir, 0o700)
			primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
			_ = os.WriteFile(primary, []byte("31b"), 0o600)

			cliLog := filepath.Join(dir, "cli.log")
			cliBin := writeFakeLlamaCLI(t, dir, cliLog)
			writeFakeLlamaServerWrapper(t, dir)

			t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
			t.Setenv("FAKE_SRV_MODE", tc.fakeServerMode)

			var logs bytes.Buffer
			l := &llamaSummarizer{
				BinPath:            cliBin,
				PrimaryModelPath:   primary,
				Threads:            2,
				CtxSize:            4096,
				Timeout:            10 * time.Second,
				ServerStartTimeout: tc.startTimeout,
				Log:                newLogger(&logs),
			}
			switch tc.serverBinMode {
			case "off":
				l.ServerBinPath = "off"
			case "missing":
				l.ServerBinPath = filepath.Join(dir, "does-not-exist-server")
			}

			jobDir := filepath.Join(dir, "job")
			_ = os.MkdirAll(jobDir, 0o700)
			segs := []contract.WorkerSegment{
				{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 2000, Text: "GEHEIM_CLI_FALLBACK"},
			}
			summary, model, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, jobDir)
			if err != nil {
				t.Fatalf("Summarize with CLI fallback failed: %v", err)
			}
			if model != "gemma-4-31B_q4_0-it" || summary != "CLI fallback samenvatting." {
				t.Fatalf("got (model=%q, summary=%q)", model, summary)
			}
			if _, err := os.Stat(cliLog); err != nil {
				t.Fatalf("expected llama-cli fallback to run: %v", err)
			}
			if tc.wantServerRun {
				for _, pid := range parsePIDs(t, filepath.Join(stateDir, "starts.log")) {
					assertPIDDead(t, pid)
				}
			} else {
				if _, err := os.Stat(filepath.Join(stateDir, "starts.log")); err == nil {
					t.Fatal("llama-server should not have started")
				}
			}
			if _, err := os.Stat(filepath.Join(jobDir, "llama.sock")); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("leftover socket after CLI fallback: %v", err)
			}
			for _, secret := range []string{"GEHEIM_CLI_FALLBACK", "GEHEIM_STARTUP_ERR"} {
				if strings.Contains(logs.String(), secret) {
					t.Errorf("logs leaked %q:\n%s", secret, logs.String())
				}
			}
		})
	}
}

func TestLlamaServerCancellationAndTimeoutLeaveNoSubprocess(t *testing.T) {
	t.Run("cancel mid-startup cleans up without CLI fallback", func(t *testing.T) {
		dir := t.TempDir()
		stateDir := filepath.Join(dir, "state")
		_ = os.MkdirAll(stateDir, 0o700)
		primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
		_ = os.WriteFile(primary, []byte("31b"), 0o600)
		cliLog := filepath.Join(dir, "cli.log")
		cliBin := writeFakeLlamaCLI(t, dir, cliLog)
		writeFakeLlamaServerWrapper(t, dir)

		t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
		t.Setenv("FAKE_SRV_MODE", "health_503_forever")

		ctx, cancel := context.WithCancel(context.Background())
		go func() {
			time.Sleep(150 * time.Millisecond)
			cancel()
		}()

		l := &llamaSummarizer{
			BinPath:          cliBin,
			PrimaryModelPath: primary,
			Threads:          2,
			CtxSize:          4096,
			Timeout:          10 * time.Second,
		}
		jobDir := filepath.Join(dir, "job")
		_ = os.MkdirAll(jobDir, 0o700)
		segs := []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 1000, Text: "Hallo."}}

		started := time.Now()
		_, _, err := l.Summarize(ctx, "nl", contract.DirectionInbound, segs, jobDir)
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("err = %v, want context.Canceled", err)
		}
		if time.Since(started) > 5*time.Second {
			t.Fatalf("cancellation took too long: %v", time.Since(started))
		}
		if _, err := os.Stat(cliLog); err == nil {
			t.Fatal("cancelled startup must not fall back to llama-cli")
		}
		for _, pid := range parsePIDs(t, filepath.Join(stateDir, "starts.log")) {
			assertPIDDead(t, pid)
		}
		if _, err := os.Stat(filepath.Join(jobDir, "llama.sock")); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("socket left behind after cancel: %v", err)
		}
	})

	t.Run("cancel mid-request kills stubborn process ignoring SIGTERM", func(t *testing.T) {
		dir := t.TempDir()
		stateDir := filepath.Join(dir, "state")
		_ = os.MkdirAll(stateDir, 0o700)
		primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
		_ = os.WriteFile(primary, []byte("31b"), 0o600)
		cliBin := writeFakeLlamaCLI(t, dir, filepath.Join(dir, "cli.log"))
		serverBin := writeFakeLlamaServerWrapper(t, dir)

		t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
		t.Setenv("FAKE_SRV_MODE", "hang_request")
		t.Setenv("FAKE_SRV_IGNORE_TERM", "1")

		l := &llamaSummarizer{
			BinPath:          cliBin,
			ServerBinPath:    serverBin,
			PrimaryModelPath: primary,
			Threads:          2,
			CtxSize:          4096,
			Timeout:          10 * time.Second,
		}
		jobDir := filepath.Join(dir, "job")
		_ = os.MkdirAll(jobDir, 0o700)

		ctx, cancel := context.WithCancel(context.Background())
		sess, err := l.startLlamaServer(ctx, serverBin, primary, jobDir)
		if err != nil {
			t.Fatalf("startLlamaServer: %v", err)
		}
		// Keep test fast by shortening SIGTERM grace before SIGKILL escalation.
		sess.stopGrace = 120 * time.Millisecond

		go func() {
			time.Sleep(100 * time.Millisecond)
			cancel()
		}()
		_, err = sess.complete(ctx, "sys", "user", 64)
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("complete err = %v, want context.Canceled", err)
		}
		assertPIDDead(t, sess.pid)
		if _, err := os.Stat(sess.sockPath); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("socket left behind after SIGKILL cleanup: %v", err)
		}
	})

	t.Run("step timeout stops server without CLI retry", func(t *testing.T) {
		dir := t.TempDir()
		stateDir := filepath.Join(dir, "state")
		_ = os.MkdirAll(stateDir, 0o700)
		primary := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
		_ = os.WriteFile(primary, []byte("31b"), 0o600)
		cliLog := filepath.Join(dir, "cli.log")
		cliBin := writeFakeLlamaCLI(t, dir, cliLog)
		writeFakeLlamaServerWrapper(t, dir)

		t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
		t.Setenv("FAKE_SRV_MODE", "hang_request")

		l := &llamaSummarizer{
			BinPath:            cliBin,
			PrimaryModelPath:   primary,
			Threads:            2,
			CtxSize:            4096,
			Timeout:            200 * time.Millisecond,
			ServerStartTimeout: 5 * time.Second,
		}
		jobDir := filepath.Join(dir, "job")
		_ = os.MkdirAll(jobDir, 0o700)
		segs := []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 1000, Text: "Hallo."}}

		_, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, jobDir)
		if failReasonOf(err) != contract.WorkerFailSummarizeFailed {
			t.Fatalf("reason = %q (%v), want summarize_failed", failReasonOf(err), err)
		}
		if _, err := os.Stat(cliLog); err == nil {
			t.Fatal("step timeout should not silently re-run via llama-cli")
		}
		for _, pid := range parsePIDs(t, filepath.Join(stateDir, "starts.log")) {
			assertPIDDead(t, pid)
		}
	})
}

func TestParseConfigLlamaServerBin(t *testing.T) {
	baseEnv := map[string]string{
		"LINK_AI_URL":        "https://10.42.0.20:8443",
		"LINK_AI_PIN":        strings.Repeat("A", 43),
		"LINK_AI_TOKEN_FILE": "/tmp/tok",
	}
	getenv := func(extra map[string]string) func(string) string {
		return func(k string) string {
			if v, ok := extra[k]; ok {
				return v
			}
			return baseEnv[k]
		}
	}

	cfg, err := parseConfig("run", nil, getenv(nil), &bytes.Buffer{})
	if err != nil || cfg.llamaServerBin != "" {
		t.Fatalf("default llamaServerBin = (%q, %v), want empty", cfg.llamaServerBin, err)
	}
	cfg, err = parseConfig("run", nil, getenv(map[string]string{"LINK_AI_LLAMA_SERVER_BIN": "OFF"}), &bytes.Buffer{})
	if err != nil || cfg.llamaServerBin != "off" {
		t.Fatalf("OFF llamaServerBin = (%q, %v), want off", cfg.llamaServerBin, err)
	}
	cfg, err = parseConfig("run", []string{"--llama-server-bin", "/opt/link-ai/llama.cpp/bin/llama-server"}, getenv(nil), &bytes.Buffer{})
	if err != nil || cfg.llamaServerBin != "/opt/link-ai/llama.cpp/bin/llama-server" {
		t.Fatalf("flag llamaServerBin = (%q, %v)", cfg.llamaServerBin, err)
	}
	if _, err := parseConfig("run", []string{"--llama-server-bin", "relative/llama-server"}, getenv(nil), &bytes.Buffer{}); err == nil {
		t.Fatal("expected error for relative llama-server-bin path")
	}
}

func TestWorkerShutdownMidSummaryServerCleansUpWithoutPostingFail(t *testing.T) {
	toolsDir := t.TempDir()
	stateDir := filepath.Join(toolsDir, "state")
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	workDir := filepath.Join(t.TempDir(), "work")
	whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)
	writeFakeLlamaServerWrapper(t, toolsDir)

	t.Setenv("FAKE_SRV_STATE_DIR", stateDir)
	t.Setenv("FAKE_SRV_MODE", "hang_request")

	token := contract.NewWorkerToken()
	jobID := contract.NewJobID()
	callID := contract.NewCallID()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	var claimed atomic.Int32
	var failCalled atomic.Bool
	var hbCount atomic.Int32
	srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == contract.PathWorkerJobsClaim:
			if claimed.Add(1) == 1 {
				now := time.Now().UTC().Truncate(time.Second)
				resp := contract.WorkerClaimResponse{
					Job: contract.WorkerJob{
						JobID:     jobID,
						Kind:      contract.WorkerJobKindSummary,
						CallID:    callID,
						Direction: contract.DirectionInbound,
						DurationS: 30,
						Tracks:    []contract.WorkerTrack{},
						Source: &contract.TranscriptResponse{
							CallID:   callID,
							State:    contract.TranscriptReady,
							Language: "nl",
							Segments: []contract.TranscriptSegment{{Speaker: contract.SpeakerRemote, StartMS: 0, EndMS: 2000, Text: "GEHEIM_SHUTDOWN_TEXT"}},
						},
						LeaseExpiresAt: now.Add(contract.WorkerLeaseDuration),
					},
				}
				if fe := resp.Validate(); fe != nil {
					t.Errorf("invalid test claim payload: %v", fe)
				}
				_ = json.NewEncoder(w).Encode(resp)
				return
			}
			w.WriteHeader(http.StatusNoContent)
			cancel()
		case r.URL.Path == contract.PathWorkerHeartbeat:
			if hbCount.Add(1) == 2 {
				cancel()
			}
			w.WriteHeader(http.StatusNoContent)
		case strings.HasSuffix(r.URL.Path, "/fail"):
			failCalled.Store(true)
			w.WriteHeader(http.StatusNoContent)
		}
	})

	logBuf := &e2eLogs{}
	w := &worker{
		client:            newAPIClient(srv.URL, []string{pin}, token, 5*time.Second, 5*time.Second),
		transcriber:       &whisperRunner{BinPath: whisperBin, ModelPath: whisperModel, VADModel: vadModel, Language: "nl", Threads: 2, Timeout: 5 * time.Second},
		summarizer:        &llamaSummarizer{BinPath: llamaBin, PrimaryModelPath: llm31B, FallbackModelPath: llm26B, Threads: 2, CtxSize: 4096, Timeout: 30 * time.Second, Log: newLogger(logBuf)},
		workDir:           workDir,
		language:          "nl",
		claimWaitS:        1,
		heartbeatInterval: 40 * time.Millisecond,
		log:               newLogger(logBuf),
	}

	started := time.Now()
	if err := w.Run(ctx); err != nil {
		t.Fatalf("worker Run: %v", err)
	}
	if time.Since(started) > 6*time.Second {
		t.Fatalf("shutdown took too long: %v", time.Since(started))
	}
	if failCalled.Load() {
		t.Fatal("shutdown mid-summary should not post /fail")
	}
	if hbCount.Load() < 2 {
		t.Fatalf("expected busy heartbeats during summary job, got %d", hbCount.Load())
	}
	for _, pid := range parsePIDs(t, filepath.Join(stateDir, "starts.log")) {
		assertPIDDead(t, pid)
	}
	assertNoJobDirsRemain(t, workDir)
	if strings.Contains(logBuf.String(), "GEHEIM_SHUTDOWN_TEXT") || strings.Contains(logBuf.String(), token) {
		t.Fatalf("logs leaked private data:\n%s", logBuf.String())
	}
}
