package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// writeFakeTools creates executable fake whisper-cli and llama-cli scripts in dir
// whose behavior is controlled by env vars / mode arguments.
func writeFakeTools(t *testing.T, dir string) (whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B string) {
	t.Helper()
	whisperModel = filepath.Join(dir, "ggml-large-v3.bin")
	vadModel = filepath.Join(dir, "ggml-silero-v6.2.0.bin")
	llm31B = filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
	llm26B = filepath.Join(dir, "gemma-4-26B_q4_0-it.gguf")
	for _, f := range []string{whisperModel, vadModel, llm31B, llm26B} {
		if err := os.WriteFile(f, []byte("fake"), 0o600); err != nil {
			t.Fatal(err)
		}
	}

	whisperBin = filepath.Join(dir, "whisper-cli")
	whisperScript := `#!/bin/sh
set -eu
out=""
file=""
while [ $# -gt 0 ]; do
  case "$1" in
    -of) out="$2"; shift 2 ;;
    -f) file="$2"; shift 2 ;;
    *) shift ;;
  esac
done
mode="${FAKE_WHISPER_MODE:-ok}"
case "$mode" in
  fail)
    echo "whisper decode error on GEHEIME_TRANSCRIPT_TEKST +31612345678" >&2
    exit 1
    ;;
  gpu_oom)
    echo "ggml_vulkan: failed to allocate vk::OutOfDeviceMemory" >&2
    exit 1
    ;;
  slow)
    sleep 30
    exit 0
    ;;
  silent)
    printf '{"result":{"language":"nl"},"transcription":[]}\n' > "${out}.json"
    exit 0
    ;;
esac
case "$out" in
  *remote*)
    printf '{"result":{"language":"nl"},"transcription":[{"offsets":{"from":1200,"to":4100},"text":" Goedemiddag, bel mij terug op +31612345678 over de offerte."}]}\n' > "${out}.json"
    ;;
  *)
    printf '{"result":{"language":"nl"},"transcription":[{"offsets":{"from":200,"to":900},"text":" Met Alex."},{"offsets":{"from":4500,"to":6500},"text":" Ik bel morgen om 10 uur terug."}]}\n' > "${out}.json"
    ;;
esac
`
	if err := os.WriteFile(whisperBin, []byte(whisperScript), 0o755); err != nil {
		t.Fatal(err)
	}

	llamaBin = filepath.Join(dir, "llama-cli")
	llamaScript := `#!/bin/sh
set -eu
model=""
out=""
has_lm_none=0
while [ $# -gt 0 ]; do
  case "$1" in
    -m) model="$2"; shift 2 ;;
    -o) out="$2"; shift 2 ;;
    -lm)
      if [ "$2" = "none" ]; then has_lm_none=1; fi
      shift 2
      ;;
    *) shift ;;
  esac
done
if [ "$has_lm_none" -ne 1 ]; then
  echo "missing -lm none!" >&2
  exit 99
fi
mode="${FAKE_LLAMA_MODE:-ok}"
case "$mode" in
  fail_all)
    echo "llama failed with GEHEIME_SAMENVATTING" >&2
    exit 1
    ;;
  gpu_oom)
    echo "ggml_vulkan: failed: Cannot allocate memory" >&2
    exit 1
    ;;
  fallback)
    case "$model" in
      *31B*) exit 1 ;;
    esac
    ;;
esac
printf 'De beller vroeg om een terugbelverzoek over de offerte. Alex beloofde morgen om 10:00 terug te bellen.\n\nTerugbellen: morgen om 10:00 uur over de offerte.\n' > "$out"
`
	if err := os.WriteFile(llamaBin, []byte(llamaScript), 0o755); err != nil {
		t.Fatal(err)
	}
	return whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B
}

func assertNoJobDirsRemain(t *testing.T, workDir string) {
	t.Helper()
	entries, err := os.ReadDir(workDir)
	if err != nil {
		t.Fatalf("readdir %s: %v", workDir, err)
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "job-") {
			t.Errorf("leftover job directory in %s: %s", workDir, e.Name())
		}
	}
}

func TestWorkerEndToEndHappyPathAndPrivacy(t *testing.T) {
	toolsDir := t.TempDir()
	workDir := filepath.Join(t.TempDir(), "work")
	if err := os.MkdirAll(workDir, 0o750); err != nil {
		t.Fatal(err)
	}
	// Put a stale job-* dir and an unrelated file to verify selective startup cleanup.
	if err := os.MkdirAll(filepath.Join(workDir, "job-stale-old"), 0o700); err != nil {
		t.Fatal(err)
	}
	keepFile := filepath.Join(workDir, "keep.txt")
	if err := os.WriteFile(keepFile, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}

	whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)

	token := contract.NewWorkerToken()
	jobID := contract.NewJobID()
	callID := contract.NewCallID()
	wav := minimalWAV(1600)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var claimed atomic.Int32
	var mu sync.Mutex
	var gotResult *contract.WorkerResultRequest

	srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get(contract.HeaderAuthorization) != "Bearer "+token {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch {
		case r.Method == http.MethodPost && r.URL.Path == contract.PathWorkerJobsClaim:
			if claimed.Add(1) == 1 {
				w.Header().Set("Content-Type", "application/json")
				_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
					Job: contract.WorkerJob{
						JobID:          jobID,
						Kind:           contract.WorkerJobKindCall,
						CallID:         callID,
						Direction:      contract.DirectionInbound,
						DurationS:      7,
						Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
						LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
					},
				})
				return
			}
			w.WriteHeader(http.StatusNoContent)
			cancel()
		case r.Method == http.MethodGet && (r.URL.Path == contract.WorkerAudioPath(jobID, contract.WorkerTrackRemote) ||
			r.URL.Path == contract.WorkerAudioPath(jobID, contract.WorkerTrackOwner)):
			w.Header().Set("Content-Type", "audio/wav")
			_, _ = w.Write(wav)
		case r.Method == http.MethodPost && r.URL.Path == contract.WorkerJobPath(contract.PathWorkerJobResult, jobID):
			var res contract.WorkerResultRequest
			if err := json.NewDecoder(r.Body).Decode(&res); err != nil {
				t.Errorf("decode result: %v", err)
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			mu.Lock()
			gotResult = &res
			mu.Unlock()
			w.WriteHeader(http.StatusNoContent)
		default:
			t.Errorf("unexpected request: %s %s", r.Method, r.URL.Path)
			w.WriteHeader(http.StatusNotFound)
		}
	})

	var logBuf bytes.Buffer
	w := &worker{
		client: newAPIClient(srv.URL, []string{pin}, token, 5*time.Second, 5*time.Second),
		transcriber: &whisperRunner{
			BinPath:   whisperBin,
			ModelPath: whisperModel,
			VADModel:  vadModel,
			Language:  "nl",
			Threads:   2,
			Timeout:   10 * time.Second,
		},
		summarizer: &llamaSummarizer{
			BinPath:           llamaBin,
			PrimaryModelPath:  llm31B,
			FallbackModelPath: llm26B,
			Threads:           2,
			CtxSize:           4096,
			Timeout:           10 * time.Second,
		},
		workDir:    workDir,
		language:   "nl",
		claimWaitS: 1,
		backoff:    []time.Duration{10 * time.Millisecond},
		log:        newLogger(&logBuf),
	}

	if err := w.Run(ctx); err != nil {
		t.Fatalf("worker Run: %v", err)
	}

	mu.Lock()
	res := gotResult
	mu.Unlock()
	if res == nil {
		t.Fatal("no result posted to Link")
	}
	if fe := res.Validate(); fe != nil {
		t.Fatalf("posted result invalid: %v", fe)
	}
	if res.Language != "nl" || len(res.Segments) != 3 {
		t.Fatalf("unexpected result: lang=%q segments=%d", res.Language, len(res.Segments))
	}
	// Verify chronological merge order across owner (200ms) -> remote (1200ms) -> owner (4500ms).
	if res.Segments[0].Track != contract.WorkerTrackOwner ||
		res.Segments[1].Track != contract.WorkerTrackRemote ||
		res.Segments[2].Track != contract.WorkerTrackOwner {
		t.Fatalf("wrong merge order: %+v", res.Segments)
	}
	if res.Models.STT != "whisper-large-v3" || res.Models.LLM != "gemma-4-31B_q4_0-it" {
		t.Fatalf("unexpected models: %+v", res.Models)
	}

	// Verify cleanup: no job-* dirs remain, unrelated file untouched.
	assertNoJobDirsRemain(t, workDir)
	if _, err := os.Stat(keepFile); err != nil {
		t.Fatalf("unrelated file removed: %v", err)
	}

	// Verify log privacy: NO transcript text, summary, phone numbers or token!
	logs := logBuf.String()
	for _, forbidden := range []string{token, "offerte", "terugbelverzoek", "Met Alex", "+31612345678", "GEHEIM"} {
		if strings.Contains(logs, forbidden) {
			t.Errorf("log leaked sensitive text %q:\n%s", forbidden, logs)
		}
	}
}

func TestWorkerSilentCallSkipsLLM(t *testing.T) {
	t.Setenv("FAKE_WHISPER_MODE", "silent")
	t.Setenv("FAKE_LLAMA_MODE", "fail_all") // would fail if invoked!

	toolsDir := t.TempDir()
	workDir := filepath.Join(t.TempDir(), "work")
	whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)

	token := contract.NewWorkerToken()
	jobID := contract.NewJobID()
	wav := minimalWAV(1600)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var claimed atomic.Int32
	var gotResult *contract.WorkerResultRequest
	srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == contract.PathWorkerJobsClaim:
			if claimed.Add(1) == 1 {
				_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
					Job: contract.WorkerJob{
						JobID:          jobID,
						Kind:           contract.WorkerJobKindCall,
						CallID:         contract.NewCallID(),
						Direction:      contract.DirectionOutbound,
						DurationS:      3,
						Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
						LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
					},
				})
				return
			}
			w.WriteHeader(http.StatusNoContent)
			cancel()
		case strings.Contains(r.URL.Path, "/audio/"):
			_, _ = w.Write(wav)
		case strings.HasSuffix(r.URL.Path, "/result"):
			var res contract.WorkerResultRequest
			_ = json.NewDecoder(r.Body).Decode(&res)
			gotResult = &res
			w.WriteHeader(http.StatusNoContent)
		}
	})

	var logBuf bytes.Buffer
	w := &worker{
		client:      newAPIClient(srv.URL, []string{pin}, token, 5*time.Second, 5*time.Second),
		transcriber: &whisperRunner{BinPath: whisperBin, ModelPath: whisperModel, VADModel: vadModel, Language: "nl", Threads: 2, Timeout: 5 * time.Second},
		summarizer:  &llamaSummarizer{BinPath: llamaBin, PrimaryModelPath: llm31B, FallbackModelPath: llm26B, Threads: 2, CtxSize: 4096, Timeout: 5 * time.Second},
		workDir:     workDir,
		language:    "nl",
		claimWaitS:  1,
		log:         newLogger(&logBuf),
	}
	_ = w.Run(ctx)

	if gotResult == nil {
		t.Fatal("no result posted")
	}
	if len(gotResult.Segments) != 0 || gotResult.Summary != "" || gotResult.Models.LLM != "" {
		t.Fatalf("unexpected silent result: %+v", gotResult)
	}
	assertNoJobDirsRemain(t, workDir)
}

func TestWorkerFailureReasonsAndCleanup(t *testing.T) {
	cases := []struct {
		name        string
		whisperMode string
		llamaMode   string
		audioStatus int
		audioBody   []byte
		// resultStatus, when set, is Link's answer to the result.
		resultStatus int
		wantReason   contract.WorkerFailReason
		wantModel    string // non-empty means expect success instead of fail
	}{
		{
			name:        "download_failed",
			audioStatus: http.StatusNotFound,
			wantReason:  contract.WorkerFailDownloadFailed,
		},
		{
			name:        "audio_invalid",
			audioStatus: http.StatusOK,
			audioBody:   []byte("not-a-wav-file-at-all-definitely-longer-than-44-bytes-for-test"),
			wantReason:  contract.WorkerFailAudioInvalid,
		},
		{
			name:        "transcribe_failed",
			whisperMode: "fail",
			audioStatus: http.StatusOK,
			audioBody:   minimalWAV(800),
			wantReason:  contract.WorkerFailTranscribeFailed,
		},
		{
			name:        "whisper_gpu_unavailable",
			whisperMode: "gpu_oom",
			audioStatus: http.StatusOK,
			audioBody:   minimalWAV(800),
			wantReason:  contract.WorkerFailGPUUnavailable,
		},
		{
			name:        "llama_fallback_succeeds",
			llamaMode:   "fallback",
			audioStatus: http.StatusOK,
			audioBody:   minimalWAV(800),
			wantModel:   "gemma-4-26B_q4_0-it",
		},
		{
			name:        "summarize_failed",
			llamaMode:   "fail_all",
			audioStatus: http.StatusOK,
			audioBody:   minimalWAV(800),
			wantReason:  contract.WorkerFailSummarizeFailed,
		},
		{
			name:         "result_refused",
			audioStatus:  http.StatusOK,
			audioBody:    minimalWAV(800),
			resultStatus: http.StatusBadRequest,
			wantReason:   contract.WorkerFailInternal,
		},
		{
			name:         "result_job_gone",
			audioStatus:  http.StatusOK,
			audioBody:    minimalWAV(800),
			resultStatus: http.StatusNotFound,
			wantReason:   "", // the job is gone: nothing to fail
		},
		{
			name:        "llama_gpu_unavailable",
			llamaMode:   "gpu_oom",
			audioStatus: http.StatusOK,
			audioBody:   minimalWAV(800),
			wantReason:  contract.WorkerFailGPUUnavailable,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("FAKE_WHISPER_MODE", tc.whisperMode)
			t.Setenv("FAKE_LLAMA_MODE", tc.llamaMode)

			toolsDir := t.TempDir()
			workDir := filepath.Join(t.TempDir(), "work")
			whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)

			token := contract.NewWorkerToken()
			jobID := contract.NewJobID()
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()

			var claimed atomic.Int32
			var gotFail contract.WorkerFailReason
			var gotResult *contract.WorkerResultRequest

			srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
				switch {
				case r.URL.Path == contract.PathWorkerJobsClaim:
					if claimed.Add(1) == 1 {
						_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
							Job: contract.WorkerJob{
								JobID:          jobID,
								Kind:           contract.WorkerJobKindCall,
								CallID:         contract.NewCallID(),
								Direction:      contract.DirectionInbound,
								DurationS:      10,
								Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
								LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
							},
						})
						return
					}
					w.WriteHeader(http.StatusNoContent)
					cancel()
				case strings.Contains(r.URL.Path, "/audio/"):
					w.WriteHeader(tc.audioStatus)
					_, _ = w.Write(tc.audioBody)
				case strings.HasSuffix(r.URL.Path, "/result"):
					if tc.resultStatus != 0 {
						w.WriteHeader(tc.resultStatus)
						return
					}
					var res contract.WorkerResultRequest
					_ = json.NewDecoder(r.Body).Decode(&res)
					gotResult = &res
					w.WriteHeader(http.StatusNoContent)
				case strings.HasSuffix(r.URL.Path, "/fail"):
					var fr contract.WorkerFailRequest
					_ = json.NewDecoder(r.Body).Decode(&fr)
					gotFail = fr.Reason
					w.WriteHeader(http.StatusNoContent)
				}
			})

			var logBuf bytes.Buffer
			w := &worker{
				client:      newAPIClient(srv.URL, []string{pin}, token, 5*time.Second, 5*time.Second),
				transcriber: &whisperRunner{BinPath: whisperBin, ModelPath: whisperModel, VADModel: vadModel, Language: "nl", Threads: 2, Timeout: 5 * time.Second},
				summarizer:  &llamaSummarizer{BinPath: llamaBin, PrimaryModelPath: llm31B, FallbackModelPath: llm26B, Threads: 2, CtxSize: 4096, Timeout: 5 * time.Second},
				workDir:     workDir,
				language:    "nl",
				claimWaitS:  1,
				log:         newLogger(&logBuf),
			}
			_ = w.Run(ctx)

			if tc.wantModel != "" {
				if gotResult == nil || gotResult.Models.LLM != tc.wantModel {
					t.Fatalf("got result=%+v, want llm model %q", gotResult, tc.wantModel)
				}
				if gotFail != "" {
					t.Fatalf("unexpected fail %q", gotFail)
				}
			} else {
				if gotFail != tc.wantReason {
					t.Fatalf("fail reason = %q, want %q", gotFail, tc.wantReason)
				}
			}
			assertNoJobDirsRemain(t, workDir)

			// Ensure stderr error messages never leaked transcript/summary/number into logs.
			logs := logBuf.String()
			for _, secret := range []string{"GEHEIME_TRANSCRIPT_TEKST", "GEHEIME_SAMENVATTING", "+31612345678", token} {
				if strings.Contains(logs, secret) {
					t.Errorf("logs leaked %q:\n%s", secret, logs)
				}
			}
		})
	}
}

func TestWorkerBackoffAndCleanShutdown(t *testing.T) {
	t.Run("backs off on 503 then recovers", func(t *testing.T) {
		var attempts atomic.Int32
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()

		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			n := attempts.Add(1)
			if n <= 2 {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			w.WriteHeader(http.StatusNoContent)
			cancel()
		})

		var waits []time.Duration
		var logBuf bytes.Buffer
		w := &worker{
			client:     newAPIClient(srv.URL, []string{pin}, contract.NewWorkerToken(), 2*time.Second, 2*time.Second),
			workDir:    t.TempDir(),
			claimWaitS: 0,
			backoff:    []time.Duration{5 * time.Millisecond, 10 * time.Millisecond, 20 * time.Millisecond},
			sleep: func(ctx context.Context, d time.Duration) error {
				waits = append(waits, d)
				return nil
			},
			log: newLogger(&logBuf),
		}
		if err := w.Run(ctx); err != nil {
			t.Fatalf("Run: %v", err)
		}
		if len(waits) != 2 || waits[0] != 5*time.Millisecond || waits[1] != 10*time.Millisecond {
			t.Fatalf("unexpected backoff waits: %v", waits)
		}
	})

	t.Run("shutdown mid-job cleans work dir and does not post fail", func(t *testing.T) {
		t.Setenv("FAKE_WHISPER_MODE", "slow")

		toolsDir := t.TempDir()
		workDir := filepath.Join(t.TempDir(), "work")
		whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)

		token := contract.NewWorkerToken()
		jobID := contract.NewJobID()
		wav := minimalWAV(800)

		ctx, cancel := context.WithCancel(context.Background())
		var failCalled atomic.Bool
		var claimed atomic.Int32

		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == contract.PathWorkerJobsClaim:
				if claimed.Add(1) == 1 {
					_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
						Job: contract.WorkerJob{
							JobID:          jobID,
							Kind:           contract.WorkerJobKindCall,
							CallID:         contract.NewCallID(),
							Direction:      contract.DirectionInbound,
							DurationS:      10,
							Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
							LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
						},
					})
					return
				}
				w.WriteHeader(http.StatusNoContent)
			case strings.Contains(r.URL.Path, "/audio/"):
				_, _ = w.Write(wav)
				// Trigger SIGTERM-equivalent cancellation shortly after download starts whisper.
				go func() {
					time.Sleep(150 * time.Millisecond)
					cancel()
				}()
			case strings.HasSuffix(r.URL.Path, "/fail"):
				failCalled.Store(true)
				w.WriteHeader(http.StatusNoContent)
			}
		})

		var logBuf bytes.Buffer
		w := &worker{
			client:      newAPIClient(srv.URL, []string{pin}, token, 5*time.Second, 5*time.Second),
			transcriber: &whisperRunner{BinPath: whisperBin, ModelPath: whisperModel, VADModel: vadModel, Language: "nl", Threads: 2, Timeout: 30 * time.Second},
			summarizer:  &llamaSummarizer{BinPath: llamaBin, PrimaryModelPath: llm31B, FallbackModelPath: llm26B, Threads: 2, CtxSize: 4096, Timeout: 30 * time.Second},
			workDir:     workDir,
			language:    "nl",
			claimWaitS:  1,
			log:         newLogger(&logBuf),
		}

		start := time.Now()
		if err := w.Run(ctx); err != nil {
			t.Fatalf("Run: %v", err)
		}
		if time.Since(start) > 5*time.Second {
			t.Fatalf("shutdown took too long: %v", time.Since(start))
		}
		if failCalled.Load() {
			t.Fatal("shutdown should not post /fail and burn a retry attempt")
		}
		assertNoJobDirsRemain(t, workDir)
	})
}

func TestConfigAndRunLocal(t *testing.T) {
	toolsDir := t.TempDir()
	workDir := filepath.Join(t.TempDir(), "work")
	whisperBin, llamaBin, whisperModel, vadModel, llm31B, llm26B := writeFakeTools(t, toolsDir)

	// Verify CREDENTIALS_DIRECTORY token loading and env config.
	credDir := t.TempDir()
	tok := contract.NewWorkerToken()
	if err := os.WriteFile(filepath.Join(credDir, "worker-token"), []byte(tok+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	env := map[string]string{
		"LINK_AI_URL":           "https://10.42.0.20:8443",
		"LINK_AI_PIN":           strings.Repeat("A", 43),
		"CREDENTIALS_DIRECTORY": credDir,
	}
	cfg, err := parseConfig("run", nil, func(k string) string { return env[k] }, &bytes.Buffer{})
	if err != nil {
		t.Fatalf("parseConfig: %v", err)
	}
	gotTok, err := readTokenFile(cfg.tokenFile)
	if err != nil || gotTok != tok {
		t.Fatalf("readTokenFile = (%q, %v)", gotTok, err)
	}

	// Verify run-local end-to-end with fake tools.
	remoteWAV := filepath.Join(toolsDir, "remote.wav")
	ownerWAV := filepath.Join(toolsDir, "owner.wav")
	_ = os.WriteFile(remoteWAV, minimalWAV(800), 0o600)
	_ = os.WriteFile(ownerWAV, minimalWAV(800), 0o600)

	var stdout, stderr bytes.Buffer
	code := run(context.Background(), []string{
		"run-local",
		"--work-dir", workDir,
		"--whisper-bin", whisperBin,
		"--whisper-model", whisperModel,
		"--vad-model", vadModel,
		"--llama-bin", llamaBin,
		"--llm-model", llm31B,
		"--llm-fallback-model", llm26B,
		"--remote", remoteWAV,
		"--owner", ownerWAV,
	}, func(string) string { return "" }, &stdout, &stderr)
	if code != exitOK {
		t.Fatalf("run-local exit %d, stderr:\n%s", code, stderr.String())
	}
	var res contract.WorkerResultRequest
	if err := json.Unmarshal(stdout.Bytes(), &res); err != nil {
		t.Fatalf("decode run-local output: %v\n%s", err, stdout.String())
	}
	if fe := res.Validate(); fe != nil {
		t.Fatalf("run-local result invalid: %v", fe)
	}
	assertNoJobDirsRemain(t, workDir)
}

// TestResultRefusedForGood: only errors that sending the result again
// can't fix make the worker post /fail.
func TestResultRefusedForGood(t *testing.T) {
	for _, tc := range []struct {
		err  error
		want bool
	}{
		{errResultTooLarge, true},
		{fmt.Errorf("%w (segments)", errResultInvalid), true},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusBadRequest}, true},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusRequestEntityTooLarge}, true},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusConflict}, true},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusNotFound}, false},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusTooManyRequests}, false},
		{&httpStatusError{Op: "post result", StatusCode: http.StatusBadGateway}, false},
		{errUnauthorized, false},
		{errForbidden, false},
		{errPinMismatch, false},
		{errors.New("connection refused"), false},
	} {
		if got := resultRefusedForGood(tc.err); got != tc.want {
			t.Errorf("%v: %v, want %v", tc.err, got, tc.want)
		}
	}
}

type slowStubTranscriber struct {
	delay time.Duration
}

func (s slowStubTranscriber) ModelName() string { return "whisper-large-v3" }

func (s slowStubTranscriber) Transcribe(ctx context.Context, track contract.WorkerTrack, _ string, _ string) (TrackTranscript, error) {
	t := time.NewTimer(s.delay)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return TrackTranscript{}, ctx.Err()
	case <-t.C:
	}
	return TrackTranscript{
		Language: "nl",
		Segments: []contract.WorkerSegment{{Track: track, StartMS: 0, EndMS: 500, Text: "Hoi."}},
	}, nil
}

type stubSummarizer struct{}

func (stubSummarizer) Summarize(_ context.Context, _ string, _ contract.Direction, _ []contract.WorkerSegment, _ string) (string, string, error) {
	return "Korte begroeting.", "gemma-4-31B_q4_0-it", nil
}

func TestWorkerHeartbeatDuringJobAndOldServerCompat(t *testing.T) {
	t.Run("sends busy heartbeats, recovers from transient error, never leaks token", func(t *testing.T) {
		token := contract.NewWorkerToken()
		jobID := contract.NewJobID()
		wav := minimalWAV(800)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()

		var claimed atomic.Int32
		var hbCount atomic.Int32
		var resultPosted atomic.Bool

		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == contract.PathWorkerJobsClaim:
				if claimed.Add(1) == 1 {
					_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
						Job: contract.WorkerJob{
							JobID:          jobID,
							Kind:           contract.WorkerJobKindCall,
							CallID:         contract.NewCallID(),
							Direction:      contract.DirectionInbound,
							DurationS:      10,
							Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
							LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
						},
					})
					return
				}
				w.WriteHeader(http.StatusNoContent)
				cancel()
			case r.URL.Path == contract.PathWorkerHeartbeat:
				var hb contract.WorkerHeartbeatRequest
				if err := json.NewDecoder(r.Body).Decode(&hb); err != nil || hb.State != contract.WorkerStateBusy || hb.JobID != jobID {
					t.Errorf("unexpected heartbeat: %+v (%v)", hb, err)
				}
				if hbCount.Add(1) == 1 {
					http.Error(w, "private-response", http.StatusServiceUnavailable)
					return
				}
				w.WriteHeader(http.StatusNoContent)
			case strings.Contains(r.URL.Path, "/audio/"):
				_, _ = w.Write(wav)
			case strings.HasSuffix(r.URL.Path, "/result"):
				resultPosted.Store(true)
				w.WriteHeader(http.StatusNoContent)
			}
		})

		var logBuf bytes.Buffer
		w := &worker{
			client:            newAPIClient(srv.URL, []string{pin}, token, 2*time.Second, 2*time.Second),
			transcriber:       slowStubTranscriber{delay: 75 * time.Millisecond},
			summarizer:        stubSummarizer{},
			workDir:           filepath.Join(t.TempDir(), "work"),
			language:          "nl",
			claimWaitS:        0,
			heartbeatInterval: 20 * time.Millisecond,
			log:               newLogger(&logBuf),
		}
		if err := w.Run(ctx); err != nil {
			t.Fatalf("Run: %v", err)
		}
		if !resultPosted.Load() {
			t.Fatal("job did not complete")
		}
		if hbCount.Load() < 2 {
			t.Fatalf("expected >= 2 heartbeats during slow job, got %d", hbCount.Load())
		}
		logs := logBuf.String()
		for _, line := range strings.Split(logs, "\n") {
			if strings.Contains(line, "worker heartbeat") && (strings.Contains(line, string(jobID)) || strings.Contains(line, "private-response")) {
				t.Fatal("heartbeat logs included job data or raw response text")
			}
		}
		if !strings.Contains(logs, "heartbeat_error_category") || !strings.Contains(logs, "worker heartbeat failed") || !strings.Contains(logs, "worker heartbeat recovered") {
			t.Fatalf("expected failure and recovery logs:\n%s", logs)
		}
		if strings.Contains(logs, token) || strings.Contains(logs, "begroeting") {
			t.Fatalf("logs leaked private data:\n%s", logs)
		}
	})

	t.Run("old server 404 stops heartbeats for one job and a seamless upgrade restores them", func(t *testing.T) {
		token := contract.NewWorkerToken()
		job1 := contract.NewJobID()
		job2 := contract.NewJobID()
		wav := minimalWAV(800)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()

		var claimStep atomic.Int32
		var hbCalls atomic.Int32
		var upgraded atomic.Bool

		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == contract.PathWorkerJobsClaim:
				switch claimStep.Add(1) {
				case 1:
					_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
						Job: contract.WorkerJob{
							JobID: job1, Kind: contract.WorkerJobKindCall, CallID: contract.NewCallID(),
							Direction: contract.DirectionInbound, DurationS: 10,
							Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
							LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
						},
					})
				case 2:
					// The service can upgrade between two successful polls.
					upgraded.Store(true)
					w.WriteHeader(http.StatusNoContent)
				case 3:
					_ = json.NewEncoder(w).Encode(contract.WorkerClaimResponse{
						Job: contract.WorkerJob{
							JobID: job2, Kind: contract.WorkerJobKindCall, CallID: contract.NewCallID(),
							Direction: contract.DirectionInbound, DurationS: 10,
							Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
							LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
						},
					})
				default:
					w.WriteHeader(http.StatusNoContent)
					cancel()
				}
			case r.URL.Path == contract.PathWorkerHeartbeat:
				hbCalls.Add(1)
				if !upgraded.Load() {
					w.WriteHeader(http.StatusNotFound)
					return
				}
				w.WriteHeader(http.StatusNoContent)
			case strings.Contains(r.URL.Path, "/audio/"):
				_, _ = w.Write(wav)
			case strings.HasSuffix(r.URL.Path, "/result"):
				w.WriteHeader(http.StatusNoContent)
			}
		})

		var logBuf bytes.Buffer
		w := &worker{
			client:            newAPIClient(srv.URL, []string{pin}, token, 2*time.Second, 2*time.Second),
			transcriber:       slowStubTranscriber{delay: 55 * time.Millisecond},
			summarizer:        stubSummarizer{},
			workDir:           filepath.Join(t.TempDir(), "work"),
			language:          "nl",
			claimWaitS:        0,
			heartbeatInterval: 15 * time.Millisecond,
			backoff:           []time.Duration{5 * time.Millisecond},
			log:               newLogger(&logBuf),
		}
		if err := w.Run(ctx); err != nil {
			t.Fatalf("Run: %v", err)
		}
		if hbCalls.Load() < 2 {
			t.Fatalf("expected initial 404 probe plus resumed heartbeats after upgrade, got %d", hbCalls.Load())
		}
		if !strings.Contains(logBuf.String(), "server does not support worker heartbeat") {
			t.Fatalf("expected 404 compatibility log:\n%s", logBuf.String())
		}
	})
}

func TestSafeErrorTextDoesNotCopyUntrustedDetails(t *testing.T) {
	const canary = "PRIVATE_TRANSCRIPT_FRAGMENT"
	for _, tc := range []struct {
		err  error
		want string
	}{
		{errors.New(canary), "internal error"},
		{fmt.Errorf("%s: %w", canary, context.Canceled), "cancelled"},
		{&httpStatusError{Op: "claim", StatusCode: 503, Code: canary}, "claim: HTTP 503"},
		{&httpStatusError{Op: "claim", StatusCode: 404, Code: contract.ErrNotFound}, "claim: HTTP 404 (not_found)"},
		{newJobError(contract.WorkerFailInternal, "validate result", errors.New(canary)), "validate result: internal"},
	} {
		if got := safeErrorText(tc.err); got != tc.want {
			t.Errorf("%T: got %q, want %q", tc.err, got, tc.want)
		}
	}
}
