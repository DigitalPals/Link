package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

func tlsWorkerServer(t *testing.T, h http.HandlerFunc) (*httptest.Server, string) {
	t.Helper()
	srv := httptest.NewTLSServer(h)
	t.Cleanup(srv.Close)
	return srv, tlsutil.SPKIPin(srv.Certificate())
}

// minimalWAV returns a valid 16 kHz 16-bit mono RIFF/WAVE file with n samples of silence.
func minimalWAV(samples int) []byte {
	dataSize := samples * 2
	buf := make([]byte, 44+dataSize)
	copy(buf[0:4], "RIFF")
	binary.LittleEndian.PutUint32(buf[4:8], uint32(36+dataSize))
	copy(buf[8:12], "WAVE")
	copy(buf[12:16], "fmt ")
	binary.LittleEndian.PutUint32(buf[16:20], 16)
	binary.LittleEndian.PutUint16(buf[20:22], 1)     // PCM
	binary.LittleEndian.PutUint16(buf[22:24], 1)     // mono
	binary.LittleEndian.PutUint32(buf[24:28], 16000) // sample rate
	binary.LittleEndian.PutUint32(buf[28:32], 32000) // byte rate
	binary.LittleEndian.PutUint16(buf[32:34], 2)     // block align
	binary.LittleEndian.PutUint16(buf[34:36], 16)    // bits per sample
	copy(buf[36:40], "data")
	binary.LittleEndian.PutUint32(buf[40:44], uint32(dataSize))
	return buf
}

func TestNormalizeBaseURLAndParsePins(t *testing.T) {
	for in, want := range map[string]string{
		"https://10.42.0.20:8443":      "https://10.42.0.20:8443",
		"https://10.42.0.20:8443/":     "https://10.42.0.20:8443",
		" https://link.home.lan:8443 ": "https://link.home.lan:8443",
		"https://[fd00::1]:8443":       "https://[fd00::1]:8443",
	} {
		got, err := normalizeBaseURL(in)
		if err != nil || got != want {
			t.Errorf("normalizeBaseURL(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{
		"", "http://10.42.0.20:8443", "10.42.0.20:8443", "https://", "https://u:p@10.42.0.20:8443",
		"https://10.42.0.20:8443/v1", "https://10.42.0.20:8443?x=1", "https://10.42.0.20:8443#f",
	} {
		if _, err := normalizeBaseURL(bad); err == nil {
			t.Errorf("normalizeBaseURL(%q) accepted", bad)
		}
	}

	good := strings.Repeat("A", 43)
	if pins, err := parsePins(" " + good + " , " + good + " "); err != nil || len(pins) != 2 {
		t.Fatalf("parsePins valid got %v, %v", pins, err)
	}
	for _, bad := range []string{"", ",", "short", strings.Repeat("A", 44), strings.Repeat("+", 43), good + ",bad"} {
		if _, err := parsePins(bad); err == nil {
			t.Errorf("parsePins(%q) accepted", bad)
		}
	}
}

func TestClientPinningAndRedirects(t *testing.T) {
	tok := contract.NewWorkerToken()

	t.Run("rejects wrong pin without sending request", func(t *testing.T) {
		called := false
		srv, _ := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			called = true
			w.WriteHeader(http.StatusNoContent)
		})
		c := newAPIClient(srv.URL, []string{strings.Repeat("A", 43)}, tok, 2*time.Second, 2*time.Second)
		_, err := c.Claim(context.Background(), 1)
		if !errors.Is(err, errPinMismatch) {
			t.Fatalf("got err %v, want errPinMismatch", err)
		}
		if called {
			t.Fatal("request reached server despite pin mismatch")
		}
	})

	t.Run("accepts secondary pin during rotation", func(t *testing.T) {
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			if got := r.Header.Get(contract.HeaderAuthorization); got != "Bearer "+tok {
				t.Errorf("auth header = %q", got)
			}
			w.WriteHeader(http.StatusNoContent)
		})
		pins, err := parsePins(strings.Repeat("A", 43) + ", " + pin)
		if err != nil {
			t.Fatal(err)
		}
		c := newAPIClient(srv.URL, pins, tok, 2*time.Second, 2*time.Second)
		job, err := c.Claim(context.Background(), 1)
		if err != nil || job != nil {
			t.Fatalf("got (%v, %v), want (nil, nil)", job, err)
		}
	})

	t.Run("does not follow redirects", func(t *testing.T) {
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			http.Redirect(w, r, "https://example.invalid/other", http.StatusFound)
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		_, err := c.Claim(context.Background(), 1)
		var he *httpStatusError
		if !errors.As(err, &he) || he.StatusCode != http.StatusFound {
			t.Fatalf("got %v, want HTTP 302", err)
		}
	})
}

func TestClientClaimDownloadAndReport(t *testing.T) {
	tok := contract.NewWorkerToken()
	jobID := contract.NewJobID()
	callID := contract.NewCallID()

	t.Run("claim 200 valid job", func(t *testing.T) {
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodPost || r.URL.Path != contract.PathWorkerJobsClaim {
				t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			}
			var req contract.WorkerClaimRequest
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.WaitSeconds != 25 {
				t.Errorf("claim body = %+v, err=%v", req, err)
			}
			resp := contract.WorkerClaimResponse{
				Job: contract.WorkerJob{
					JobID:          jobID,
					Kind:           contract.WorkerJobKindCall,
					CallID:         callID,
					Direction:      contract.DirectionInbound,
					DurationS:      45,
					Tracks:         []contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
					LeaseExpiresAt: time.Now().UTC().Add(contract.WorkerLeaseDuration).Truncate(time.Second),
				},
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(resp)
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		job, err := c.Claim(context.Background(), 25)
		if err != nil {
			t.Fatalf("Claim: %v", err)
		}
		if job == nil || job.JobID != jobID || job.CallID != callID {
			t.Fatalf("unexpected job: %+v", job)
		}
	})

	t.Run("claim 401 403 and 429 retry-after", func(t *testing.T) {
		for _, tc := range []struct {
			status int
			want   error
		}{
			{http.StatusUnauthorized, errUnauthorized},
			{http.StatusForbidden, errForbidden},
		} {
			srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
			})
			c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
			_, err := c.Claim(context.Background(), 0)
			if !errors.Is(err, tc.want) {
				t.Errorf("status %d: got %v, want %v", tc.status, err, tc.want)
			}
		}

		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set(contract.HeaderRetryAfter, "12")
			w.WriteHeader(http.StatusTooManyRequests)
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		_, err := c.Claim(context.Background(), 0)
		if got := retryAfterFrom(err); got != 12*time.Second {
			t.Fatalf("retryAfterFrom = %v, want 12s", got)
		}
	})

	t.Run("download valid and invalid WAV", func(t *testing.T) {
		wav := minimalWAV(160)
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case contract.WorkerAudioPath(jobID, contract.WorkerTrackRemote):
				w.Header().Set("Content-Type", "audio/wav")
				_, _ = w.Write(wav)
			case contract.WorkerAudioPath(jobID, contract.WorkerTrackOwner):
				w.Header().Set("Content-Type", "text/html")
				_, _ = w.Write([]byte("<html>not a wav file at all, long enough to exceed 44 bytes easily</html>"))
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		dir := t.TempDir()

		goodPath := filepath.Join(dir, "remote.wav")
		if err := c.DownloadTrack(context.Background(), jobID, contract.WorkerTrackRemote, goodPath); err != nil {
			t.Fatalf("valid WAV download failed: %v", err)
		}
		fi, err := os.Stat(goodPath)
		if err != nil || fi.Mode().Perm() != 0o600 {
			t.Fatalf("downloaded file perms = %v, err=%v; want 0600", fi.Mode().Perm(), err)
		}

		badPath := filepath.Join(dir, "owner.wav")
		err = c.DownloadTrack(context.Background(), jobID, contract.WorkerTrackOwner, badPath)
		if failReasonOf(err) != contract.WorkerFailAudioInvalid {
			t.Fatalf("corrupt WAV reason = %q (err=%v), want audio_invalid", failReasonOf(err), err)
		}
		if _, statErr := os.Stat(badPath); !errors.Is(statErr, os.ErrNotExist) {
			t.Fatalf("corrupt file was not removed: %v", statErr)
		}

		missingPath := filepath.Join(dir, "missing.wav")
		err = c.DownloadTrack(context.Background(), contract.NewJobID(), contract.WorkerTrackRemote, missingPath)
		if failReasonOf(err) != contract.WorkerFailDownloadFailed {
			t.Fatalf("404 reason = %q (err=%v), want download_failed", failReasonOf(err), err)
		}
	})

	t.Run("post result and post fail", func(t *testing.T) {
		var gotResult contract.WorkerResultRequest
		var gotFail contract.WorkerFailRequest
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case contract.WorkerJobPath(contract.PathWorkerJobResult, jobID):
				if err := json.NewDecoder(r.Body).Decode(&gotResult); err != nil {
					t.Errorf("decode result: %v", err)
				}
				w.WriteHeader(http.StatusNoContent)
			case contract.WorkerJobPath(contract.PathWorkerJobFail, jobID):
				if err := json.NewDecoder(r.Body).Decode(&gotFail); err != nil {
					t.Errorf("decode fail: %v", err)
				}
				w.WriteHeader(http.StatusNoContent)
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)

		res := contract.WorkerResultRequest{
			Language: "nl",
			Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: "Hoi"}},
			Summary:  "Korte begroeting.",
			Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31B_q4_0-it"},
		}
		if err := c.PostResult(context.Background(), jobID, res); err != nil {
			t.Fatalf("PostResult: %v", err)
		}
		if gotResult.Summary != res.Summary {
			t.Fatalf("server got summary %q, want %q", gotResult.Summary, res.Summary)
		}
		if err := c.PostFail(context.Background(), jobID, contract.WorkerFailTranscribeFailed); err != nil {
			t.Fatalf("PostFail: %v", err)
		}
		if gotFail.Reason != contract.WorkerFailTranscribeFailed {
			t.Fatalf("server got fail reason %q", gotFail.Reason)
		}
	})

	t.Run("post result error keeps its code and wait", func(t *testing.T) {
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.Copy(io.Discard, r.Body)
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"error":{"code":"rate_limited","message":"slow down","retry_after_s":30}}`))
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		res := contract.WorkerResultRequest{
			Language: "nl",
			Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 900, Text: "Hoi"}},
			Summary:  "Korte begroeting.",
			Models:   contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31B_q4_0-it"},
		}
		err := c.PostResult(context.Background(), jobID, res)
		var he *httpStatusError
		if !errors.As(err, &he) || he.StatusCode != http.StatusTooManyRequests {
			t.Fatalf("got %v, want HTTP 429", err)
		}
		if he.Code != contract.ErrRateLimited || he.RetryAfter != 30*time.Second {
			t.Fatalf("code %q, retry after %v; want rate_limited, 30s", he.Code, he.RetryAfter)
		}
	})

	t.Run("claim advertises heartbeat capability and Heartbeat validates and posts", func(t *testing.T) {
		var gotHeader string
		var gotBody contract.WorkerHeartbeatRequest
		srv, pin := tlsWorkerServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case contract.PathWorkerJobsClaim:
				gotHeader = r.Header.Get(contract.WorkerHeartbeatHeader)
				w.WriteHeader(http.StatusNoContent)
			case contract.PathWorkerHeartbeat:
				if r.Header.Get(contract.HeaderAuthorization) != "Bearer "+tok {
					w.WriteHeader(http.StatusUnauthorized)
					return
				}
				var body contract.WorkerHeartbeatRequest
				if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
					t.Errorf("decode heartbeat: %v", err)
				}
				gotBody = body
				w.WriteHeader(http.StatusNoContent)
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		})
		c := newAPIClient(srv.URL, []string{pin}, tok, 2*time.Second, 2*time.Second)
		if _, err := c.Claim(context.Background(), 0); err != nil {
			t.Fatalf("Claim: %v", err)
		}
		if gotHeader != "1" {
			t.Fatalf("%s header = %q, want 1", contract.WorkerHeartbeatHeader, gotHeader)
		}
		if err := c.Heartbeat(context.Background(), contract.WorkerStateBusy, jobID); err != nil {
			t.Fatalf("busy Heartbeat: %v", err)
		}
		if gotBody.State != contract.WorkerStateBusy || gotBody.JobID != jobID {
			t.Fatalf("heartbeat body = %+v", gotBody)
		}
		if err := c.Heartbeat(context.Background(), contract.WorkerStateIdle, ""); err != nil {
			t.Fatalf("idle Heartbeat: %v", err)
		}
		if gotBody.State != contract.WorkerStateIdle || gotBody.JobID != "" {
			t.Fatalf("idle heartbeat body = %+v", gotBody)
		}
		// Local validation rejects malformed states before hitting network.
		if c.Heartbeat(context.Background(), "other", "") == nil ||
			c.Heartbeat(context.Background(), contract.WorkerStateBusy, "") == nil ||
			c.Heartbeat(context.Background(), contract.WorkerStateIdle, jobID) == nil {
			t.Fatal("invalid heartbeat arguments accepted")
		}
	})
}
