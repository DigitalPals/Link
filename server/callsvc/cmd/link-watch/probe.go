package main

import (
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
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

// Verdict is what one probe, or the watcher's settled view, says about Link.
type Verdict string

const (
	VerdictUp       Verdict = "up"       // 200 with {"status":"ok"}
	VerdictDegraded Verdict = "degraded" // 200 with any other status
	VerdictDown     Verdict = "down"     // unreachable, wrong pin, non-200 or not Link's answer
)

// Observation is one probe's result. Reason is always one of a small set of
// fixed texts (never raw error strings or response bodies), so it is safe
// to put in a notification.
type Observation struct {
	Verdict Verdict
	Reason  string
}

const (
	ReasonOK          = "answers ok"
	ReasonUnreachable = "unreachable"
	ReasonTimeout     = "no answer (timed out)"
	ReasonPinMismatch = "TLS pin mismatch (not Link's certificate)"
	ReasonUnexpected  = "unexpected response (not Link's health answer)"
)

// maxHealthBody bounds how much of the answer is read.
const maxHealthBody = 4 << 10

var errPinMismatch = errors.New("server certificate does not match the pinned SPKI")

// parsePins parses one or more comma-separated base64url SHA-256 SPKI pins
// (43 characters, as `link-callsvc` and the apps use).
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
		return nil, errors.New("no pin given")
	}
	return pins, nil
}

// healthURL checks the operator's base URL and returns the /v1/health URL.
// Only https://host[:port] is accepted: no credentials, path or query.
func healthURL(base string) (string, error) {
	u, err := url.Parse(strings.TrimSpace(base))
	if err != nil {
		return "", errors.New("url is not valid")
	}
	if u.Scheme != "https" || u.Host == "" || u.Hostname() == "" {
		return "", errors.New("url must look like https://<host>:8443")
	}
	if u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return "", errors.New("url must be only https://<host>[:port], without credentials, path or query")
	}
	return "https://" + u.Host + contract.PathHealth, nil
}

// prober runs GET /v1/health against Link's pinned, self-signed certificate.
type prober struct {
	url    string
	client *http.Client
}

func newProber(target string, pins []string, timeout time.Duration) *prober {
	tlsConf := &tls.Config{
		MinVersion: tls.VersionTLS12,
		// The certificate is self-signed; trust comes from the SPKI pin alone,
		// checked in VerifyConnection (which runs even with verification off).
		InsecureSkipVerify: true, //nolint:gosec // pinned below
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
		Proxy:               nil, // never send the probe through a proxy
		TLSClientConfig:     tlsConf,
		DisableKeepAlives:   true,
		TLSHandshakeTimeout: timeout,
		DialContext:         (&net.Dialer{Timeout: timeout}).DialContext,
		ForceAttemptHTTP2:   false,
	}
	return &prober{
		url: target,
		client: &http.Client{
			Transport: transport,
			Timeout:   timeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

// Probe makes one request. detail is the underlying error for the
// operator's log only; it never goes into a notification.
func (p *prober) Probe(ctx context.Context) (obs Observation, detail error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, p.url, nil)
	if err != nil {
		return Observation{VerdictDown, ReasonUnexpected}, err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", "link-watch")
	resp, err := p.client.Do(req)
	if err != nil {
		return classifyError(err), err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxHealthBody+1))
	if err != nil {
		return classifyError(err), err
	}
	if resp.StatusCode != http.StatusOK {
		return Observation{VerdictDown, fmt.Sprintf("HTTP status %d", resp.StatusCode)}, nil
	}
	if len(body) > maxHealthBody {
		return Observation{VerdictDown, ReasonUnexpected}, errors.New("health answer too large")
	}
	var h contract.HealthResponse
	if err := json.Unmarshal(body, &h); err != nil || h.Status == "" || h.APIVersion == "" {
		return Observation{VerdictDown, ReasonUnexpected}, errors.New("health answer is not Link's")
	}
	if h.Status == "ok" {
		return Observation{VerdictUp, ReasonOK}, nil
	}
	status := "unknown"
	if h.Status == "degraded" {
		status = h.Status
	}
	return Observation{VerdictDegraded, fmt.Sprintf("reports status %q", status)}, nil
}

func classifyError(err error) Observation {
	if errors.Is(err, errPinMismatch) {
		return Observation{VerdictDown, ReasonPinMismatch}
	}
	var ne net.Error
	if errors.Is(err, context.DeadlineExceeded) || (errors.As(err, &ne) && ne.Timeout()) {
		return Observation{VerdictDown, ReasonTimeout}
	}
	return Observation{VerdictDown, ReasonUnreachable}
}
