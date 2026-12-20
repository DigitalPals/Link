package main

import (
	"bytes"
	"context"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

const (
	// maxJSONResponseBytes bounds JSON answers from Link (claim / error bodies).
	// A summary-only claim includes the corrected transcript. Allow JSON
	// escaping of the full text and per-segment structure.
	maxJSONResponseBytes = 6*contract.MaxTranscriptTextBytes + 4<<20
	// maxAudioTrackBytes caps one downloaded WAV track (~300 MiB; a 2-hour
	// 16 kHz 16-bit mono PCM WAV is ~220 MiB).
	maxAudioTrackBytes = 300 << 20
	// wavHeaderBytes is the minimum size of a standard RIFF/WAVE header.
	wavHeaderBytes = 44

	maxHeartbeatTimeout = 10 * time.Second
)

var (
	errPinMismatch  = errors.New("server certificate does not match the pinned SPKI")
	errUnauthorized = errors.New("worker token rejected (HTTP 401)")
	errForbidden    = errors.New("worker request refused (HTTP 403; check home LAN rules)")
	// The result can't be sent as it is; sending it again won't help.
	errResultInvalid  = errors.New("invalid result")
	errResultTooLarge = errors.New("result exceeds maximum payload size")
)

// httpStatusError records a non-2xx HTTP response without carrying raw response
// bodies (which could unexpectedly contain non-contract data).
type httpStatusError struct {
	Op         string
	StatusCode int
	Code       contract.ErrorCode
	RetryAfter time.Duration
}

func (e *httpStatusError) Error() string {
	if e.Code != "" {
		return fmt.Sprintf("%s: HTTP %d (%s)", e.Op, e.StatusCode, e.Code)
	}
	return fmt.Sprintf("%s: HTTP %d", e.Op, e.StatusCode)
}

// retryable reports whether retrying a transient HTTP failure makes sense.
func (e *httpStatusError) retryable() bool {
	return e.StatusCode == http.StatusTooManyRequests || e.StatusCode >= 500
}

// parsePins parses one or more comma-separated base64url SHA-256 SPKI pins
// (43 characters, matching link-watch and the apps).
func parsePins(s string) ([]string, error) {
	var pins []string
	for _, p := range strings.Split(s, ",") {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		raw, err := base64.RawURLEncoding.DecodeString(p)
		if err != nil || len(raw) != 32 {
			return nil, errors.New("pin must be a 43-character base64url SHA-256 SPKI pin")
		}
		pins = append(pins, p)
	}
	if len(pins) == 0 {
		return nil, errors.New("no SPKI pin given")
	}
	return pins, nil
}

// normalizeBaseURL checks the operator's Link URL and returns "https://<host>".
// Only https://host[:port] is accepted: no credentials, path, query or fragment.
func normalizeBaseURL(raw string) (string, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return "", errors.New("url is not valid")
	}
	if u.Scheme != "https" || u.Host == "" || u.Hostname() == "" {
		return "", errors.New("url must look like https://<host>:8443")
	}
	if u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return "", errors.New("url must be only https://<host>[:port], without credentials, path or query")
	}
	return "https://" + u.Host, nil
}

// LinkClient is the worker API client interface (implemented by apiClient and
// fakes in unit tests).
type LinkClient interface {
	Claim(ctx context.Context, waitSeconds int) (*contract.WorkerJob, error)
	DownloadTrack(ctx context.Context, jobID contract.JobID, track contract.WorkerTrack, destPath string) error
	PostResult(ctx context.Context, jobID contract.JobID, result contract.WorkerResultRequest) error
	PostFail(ctx context.Context, jobID contract.JobID, reason contract.WorkerFailReason) error
}

type heartbeatClient interface {
	Heartbeat(ctx context.Context, state string, jobID contract.JobID) error
}

// apiClient talks to link-callsvc over HTTPS pinned to its SPKI.
type apiClient struct {
	baseURL         string
	token           string
	httpClient      *http.Client
	downloadTimeout time.Duration
	requestTimeout  time.Duration
}

func newAPIClient(baseURL string, pins []string, token string, requestTimeout, downloadTimeout time.Duration) *apiClient {
	dialTimeout := 15 * time.Second
	if requestTimeout > 0 && requestTimeout < dialTimeout {
		dialTimeout = requestTimeout
	}
	tlsConf := &tls.Config{
		MinVersion: tls.VersionTLS12,
		// Link's certificate is self-signed; trust comes solely from the SPKI
		// pin verified below (same mechanism as cmd/link-watch and the apps).
		InsecureSkipVerify: true, //nolint:gosec // pinned in VerifyConnection
		VerifyConnection: func(cs tls.ConnectionState) error {
			if len(cs.PeerCertificates) == 0 {
				return errPinMismatch
			}
			got := []byte(tlsutil.SPKIPin(cs.PeerCertificates[0]))
			for _, p := range pins {
				if subtle.ConstantTimeCompare(got, []byte(p)) == 1 {
					return nil
				}
			}
			return errPinMismatch
		},
	}
	transport := &http.Transport{
		Proxy:                 nil, // never route home-LAN worker traffic through a proxy
		TLSClientConfig:       tlsConf,
		TLSHandshakeTimeout:   dialTimeout,
		DialContext:           (&net.Dialer{Timeout: dialTimeout, KeepAlive: 30 * time.Second}).DialContext,
		MaxIdleConns:          2,
		IdleConnTimeout:       60 * time.Second,
		ResponseHeaderTimeout: 0, // per-request context deadline governs long-poll & transfers
		ForceAttemptHTTP2:     false,
	}
	return &apiClient{
		baseURL: baseURL,
		token:   token,
		httpClient: &http.Client{
			Transport: transport,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		requestTimeout:  requestTimeout,
		downloadTimeout: downloadTimeout,
	}
}

func (c *apiClient) newRequest(ctx context.Context, method, path string, body io.Reader) (*http.Request, error) {
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set(contract.HeaderAuthorization, "Bearer "+c.token)
	req.Header.Set("User-Agent", "link-ai-worker/"+version)
	return req, nil
}

// Claim long-polls POST /v1/worker/jobs/claim. Returns (nil, nil) on 204.
func (c *apiClient) Claim(ctx context.Context, waitSeconds int) (*contract.WorkerJob, error) {
	payload := contract.WorkerClaimRequest{WaitSeconds: waitSeconds}
	if fe := payload.Validate(); fe != nil {
		return nil, fmt.Errorf("invalid claim request: %w", fe)
	}
	rawReq, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}

	timeout := c.requestTimeout + time.Duration(waitSeconds)*time.Second
	reqCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	req, err := c.newRequest(reqCtx, http.MethodPost, contract.PathWorkerJobsClaim, bytes.NewReader(rawReq))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set(contract.WorkerCorrectionsHeader, "1")
	req.Header.Set(contract.WorkerTranscriptFirstHeader, "1")
	req.Header.Set(contract.WorkerHeartbeatHeader, "1")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if resp.StatusCode == http.StatusNoContent {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
		return nil, nil
	}
	if resp.StatusCode != http.StatusOK {
		return nil, decodeHTTPError("claim", resp)
	}

	rawResp, err := io.ReadAll(io.LimitReader(resp.Body, maxJSONResponseBytes+1))
	if err != nil {
		return nil, fmt.Errorf("claim: read body: %w", err)
	}
	if len(rawResp) > maxJSONResponseBytes {
		return nil, errors.New("claim: response body too large")
	}

	var cr contract.WorkerClaimResponse
	dec := json.NewDecoder(bytes.NewReader(rawResp))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cr); err != nil {
		return nil, errors.New("claim: invalid job JSON")
	}
	if fe := cr.Validate(); fe != nil {
		return nil, fmt.Errorf("claim: invalid job (%s)", fe.Field)
	}
	job := cr.Job
	return &job, nil
}

// DownloadTrack streams GET /v1/worker/jobs/{job_id}/audio/{track} into
// destPath (mode 0600) and verifies the file has a valid RIFF/WAVE header.
func (c *apiClient) DownloadTrack(ctx context.Context, jobID contract.JobID, track contract.WorkerTrack, destPath string) error {
	reqCtx, cancel := context.WithTimeout(ctx, c.downloadTimeout)
	defer cancel()

	req, err := c.newRequest(reqCtx, http.MethodGet, contract.WorkerAudioPath(jobID, track), nil)
	if err != nil {
		return newJobError(contract.WorkerFailDownloadFailed, "build download request", err)
	}
	req.Header.Set("Accept", "audio/wav")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return newJobError(contract.WorkerFailDownloadFailed, "download audio", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return newJobError(contract.WorkerFailDownloadFailed, "download audio", decodeHTTPError("download", resp))
	}

	f, err := os.OpenFile(destPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return newJobError(contract.WorkerFailInternal, "create audio file", err)
	}
	ok := false
	defer func() {
		_ = f.Close()
		if !ok {
			_ = os.Remove(destPath)
		}
	}()

	n, err := io.Copy(f, io.LimitReader(resp.Body, maxAudioTrackBytes+1))
	if err != nil {
		return newJobError(contract.WorkerFailDownloadFailed, "read audio stream", err)
	}
	if n > maxAudioTrackBytes {
		return newJobError(contract.WorkerFailDownloadFailed, "audio exceeds size cap", errors.New("track too large"))
	}
	if err := f.Close(); err != nil {
		return newJobError(contract.WorkerFailInternal, "close audio file", err)
	}
	if err := validateWAVFile(destPath); err != nil {
		return newJobError(contract.WorkerFailAudioInvalid, "validate wav", err)
	}
	ok = true
	return nil
}

// validateWAVFile checks that path is at least wavHeaderBytes long and starts
// with a RIFF...WAVE header.
func validateWAVFile(path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()

	info, err := f.Stat()
	if err != nil {
		return err
	}
	if info.Size() < wavHeaderBytes {
		return errors.New("audio file shorter than WAV header")
	}
	var hdr [12]byte
	if _, err := io.ReadFull(f, hdr[:]); err != nil {
		return err
	}
	if string(hdr[0:4]) != "RIFF" || string(hdr[8:12]) != "WAVE" {
		return errors.New("audio file is not RIFF/WAVE")
	}
	return nil
}

// PostResult posts the merged transcript and summary to Link.
func (c *apiClient) PostResult(ctx context.Context, jobID contract.JobID, result contract.WorkerResultRequest) error {
	if fe := result.Validate(); fe != nil {
		return fmt.Errorf("%w (%s)", errResultInvalid, fe.Field)
	}
	raw, err := json.Marshal(result)
	if err != nil {
		return err
	}
	if len(raw) > contract.MaxWorkerResultBodyBytes {
		return errResultTooLarge
	}

	reqCtx, cancel := context.WithTimeout(ctx, c.requestTimeout)
	defer cancel()

	req, err := c.newRequest(reqCtx, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobResult, jobID), bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusNoContent {
		return decodeHTTPError("post result", resp)
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	return nil
}

// PostFail reports a fixed failure reason word to Link.
func (c *apiClient) PostFail(ctx context.Context, jobID contract.JobID, reason contract.WorkerFailReason) error {
	payload := contract.WorkerFailRequest{Reason: reason}
	if fe := payload.Validate(); fe != nil {
		return fmt.Errorf("invalid fail reason: %w", fe)
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return err
	}

	reqCtx, cancel := context.WithTimeout(ctx, c.requestTimeout)
	defer cancel()

	req, err := c.newRequest(reqCtx, http.MethodPost, contract.WorkerJobPath(contract.PathWorkerJobFail, jobID), bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusNoContent {
		return decodeHTTPError("post fail", resp)
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	return nil
}

// Heartbeat reports worker liveness to POST /v1/worker/heartbeat. Older
// servers return HTTP 404, which the worker treats as unsupported without
// failing jobs.
func (c *apiClient) Heartbeat(ctx context.Context, state string, jobID contract.JobID) error {
	body := contract.WorkerHeartbeatRequest{State: state, JobID: jobID}
	if fe := body.Validate(); fe != nil {
		return fmt.Errorf("heartbeat: invalid %s", fe.Field)
	}
	raw, err := json.Marshal(body)
	if err != nil {
		return err
	}

	timeout := maxHeartbeatTimeout
	if c.requestTimeout > 0 && c.requestTimeout < timeout {
		timeout = c.requestTimeout
	}
	reqCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	req, err := c.newRequest(reqCtx, http.MethodPost, contract.PathWorkerHeartbeat, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusNoContent {
		return decodeHTTPError("heartbeat", resp)
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
	return nil
}

func decodeHTTPError(op string, resp *http.Response) error {
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	var er contract.ErrorResponse
	var code contract.ErrorCode
	if json.Unmarshal(body, &er) == nil {
		code = er.Error.Code
	}
	var retryAfter time.Duration
	if ra := strings.TrimSpace(resp.Header.Get(contract.HeaderRetryAfter)); ra != "" {
		if secs, err := strconv.Atoi(ra); err == nil && secs > 0 {
			retryAfter = time.Duration(secs) * time.Second
		}
	}
	if er.Error.RetryAfterSeconds > 0 {
		d := time.Duration(er.Error.RetryAfterSeconds) * time.Second
		if d > retryAfter {
			retryAfter = d
		}
	}
	if resp.StatusCode == http.StatusUnauthorized {
		return errUnauthorized
	}
	if resp.StatusCode == http.StatusForbidden {
		return errForbidden
	}
	return &httpStatusError{
		Op:         op,
		StatusCode: resp.StatusCode,
		Code:       code,
		RetryAfter: retryAfter,
	}
}

// retryAfterFrom extracts any Retry-After duration from an API error.
func retryAfterFrom(err error) time.Duration {
	var he *httpStatusError
	if errors.As(err, &he) {
		return he.RetryAfter
	}
	return 0
}
