package push

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	apnsProductionURL = "https://api.push.apple.com"
	apnsSandboxURL    = "https://api.sandbox.push.apple.com"
	apnsTokenMaxAge   = 45 * time.Minute
)

// APNsConfig configures the HTTP/2 token-based APNs sender (VoIP and alert
// pushes share the key and the bundle id).
type APNsConfig struct {
	TeamID         string
	KeyID          string
	BundleID       string
	PrivateKeyPath string // path to Apple .p8 PKCS#8 ECDSA key
	PrivateKeyPEM  []byte // alternative in-memory PEM (for tests)
	ProductionURL  string // optional override for tests
	SandboxURL     string // optional override for tests
	HTTPClient     *http.Client
	Now            func() time.Time
}

// APNsSender sends PushKit VoIP pushes, and alert pushes to an iPhone's alert
// token (PushTarget.Alert), over HTTP/2 using Apple token auth.
type APNsSender struct {
	teamID   string
	keyID    string
	bundleID string
	key      *ecdsa.PrivateKey
	prodURL  string
	sandURL  string
	client   *http.Client
	now      func() time.Time

	mu       sync.Mutex
	jwtToken string
	jwtAt    time.Time
}

// NewAPNsSender creates a configured APNs VoIP sender.
func NewAPNsSender(cfg APNsConfig) (*APNsSender, error) {
	if cfg.TeamID == "" || cfg.KeyID == "" || cfg.BundleID == "" {
		return nil, errors.New("apns: team_id, key_id and bundle_id are required")
	}
	pemBytes := cfg.PrivateKeyPEM
	if len(pemBytes) == 0 {
		if cfg.PrivateKeyPath == "" {
			return nil, errors.New("apns: private key path or PEM is required")
		}
		var err error
		pemBytes, err = os.ReadFile(cfg.PrivateKeyPath)
		if err != nil {
			return nil, fmt.Errorf("apns: read key: %w", err)
		}
	}
	key, err := parseECPrivateKey(pemBytes)
	if err != nil {
		return nil, fmt.Errorf("apns: parse key: %w", err)
	}
	prodURL := cfg.ProductionURL
	if prodURL == "" {
		prodURL = apnsProductionURL
	}
	sandURL := cfg.SandboxURL
	if sandURL == "" {
		sandURL = apnsSandboxURL
	}
	cli := cfg.HTTPClient
	if cli == nil {
		cli = newKeepWarmClient()
	}
	nowFn := cfg.Now
	if nowFn == nil {
		nowFn = time.Now
	}
	return &APNsSender{
		teamID:   cfg.TeamID,
		keyID:    cfg.KeyID,
		bundleID: cfg.BundleID,
		key:      key,
		prodURL:  strings.TrimRight(prodURL, "/"),
		sandURL:  strings.TrimRight(sandURL, "/"),
		client:   cli,
		now:      nowFn,
	}, nil
}

func (s *APNsSender) Provider() contract.PushProvider { return contract.PushAPNsVoIP }

// Send delivers a single push to target: a call.incoming VoIP push, or for
// an alert target an sms.received or line.status alert push.
func (s *APNsSender) Send(ctx context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	if target.Provider != contract.PushAPNsVoIP || !target.Supports(msg.Kind) {
		return &contract.PushError{
			Failure: contract.PushRejected,
			Status:  "UnsupportedPushKind",
		}
	}
	var body []byte
	var headers map[string]string
	var err error
	if target.Alert {
		body, err = msg.APNsAlertPayload()
		headers = msg.APNsAlertHeaders(target.DeviceID, s.bundleID)
	} else {
		body, err = msg.APNsPayload()
		headers = msg.APNsHeaders(target.DeviceID, s.bundleID)
	}
	if err != nil {
		return &contract.PushError{Failure: contract.PushRejected, Status: "InvalidPayload", Err: err}
	}

	baseURL := s.prodURL
	if target.Environment == contract.APNsSandbox {
		baseURL = s.sandURL
	}

	endpoint := baseURL + "/3/device/" + target.Token
	for attempt := 0; attempt < 2; attempt++ {
		jwt, err := s.bearerToken()
		if err != nil {
			return &contract.PushError{Failure: contract.PushRejected, Status: "AuthSignError", Err: err}
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
		if err != nil {
			return &contract.PushError{Failure: contract.PushRejected, Status: "RequestBuildError", Err: unwrapURLError(err)}
		}
		req.Header.Set("authorization", "bearer "+jwt)
		req.Header.Set("content-type", "application/json")
		for k, v := range headers {
			req.Header.Set(k, v)
		}

		resp, err := s.client.Do(req)
		if err != nil {
			return &contract.PushError{Failure: contract.PushTransient, Status: "NetworkError", Err: unwrapURLError(err)}
		}

		if resp.StatusCode == http.StatusOK {
			// Read the (empty) body to its end so the stream is released
			// cleanly and the connection stays reusable.
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			_ = resp.Body.Close()
			return nil
		}

		var apnsErr struct {
			Reason string `json:"reason"`
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		_ = resp.Body.Close()
		_ = json.Unmarshal(raw, &apnsErr)
		reason := apnsErr.Reason
		if reason == "" {
			reason = fmt.Sprintf("HTTP_%d", resp.StatusCode)
		}

		if resp.StatusCode == http.StatusForbidden && (reason == "ExpiredProviderToken" || reason == "InvalidProviderToken") {
			s.invalidateToken(jwt)
			if attempt == 0 {
				if !stillWanted(ctx) {
					return errNoLongerWanted
				}
				continue
			}
		}

		retryAfter := parseRetryAfter(resp.Header.Get("Retry-After"), s.now())
		return classifyAPNsError(resp.StatusCode, reason, retryAfter)
	}
	return &contract.PushError{Failure: contract.PushRejected, Status: "ExpiredProviderToken"}
}

func (s *APNsSender) invalidateToken(bad string) {
	s.mu.Lock()
	if s.jwtToken == bad {
		s.jwtToken = ""
		s.jwtAt = time.Time{}
	}
	s.mu.Unlock()
}

func classifyAPNsError(status int, reason string, retryAfter time.Duration) *contract.PushError {
	switch status {
	case http.StatusGone: // 410 Unregistered
		return &contract.PushError{Failure: contract.PushTokenInvalid, Status: reason}
	case http.StatusBadRequest:
		switch reason {
		case "BadDeviceToken", "Unregistered", "DeviceTokenNotForTopic":
			return &contract.PushError{Failure: contract.PushTokenInvalid, Status: reason}
		}
		return &contract.PushError{Failure: contract.PushRejected, Status: reason}
	case http.StatusTooManyRequests, http.StatusInternalServerError, http.StatusBadGateway, http.StatusServiceUnavailable, http.StatusGatewayTimeout:
		return &contract.PushError{Failure: contract.PushTransient, Status: reason, RetryAfter: retryAfter}
	default:
		if status >= 500 {
			return &contract.PushError{Failure: contract.PushTransient, Status: reason, RetryAfter: retryAfter}
		}
		return &contract.PushError{Failure: contract.PushRejected, Status: reason}
	}
}

func (s *APNsSender) bearerToken() (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now().UTC()
	if s.jwtToken != "" && now.Sub(s.jwtAt) < apnsTokenMaxAge {
		return s.jwtToken, nil
	}
	hdrJSON, _ := json.Marshal(map[string]string{
		"alg": "ES256",
		"kid": s.keyID,
	})
	claimsJSON, _ := json.Marshal(map[string]any{
		"iss": s.teamID,
		"iat": now.Unix(),
	})
	signingInput := base64.RawURLEncoding.EncodeToString(hdrJSON) + "." + base64.RawURLEncoding.EncodeToString(claimsJSON)
	hash := sha256.Sum256([]byte(signingInput))
	r, sv, err := ecdsa.Sign(rand.Reader, s.key, hash[:])
	if err != nil {
		return "", err
	}
	// ES256 JWT signature is raw 64-byte (r || s) big-endian.
	var sig [64]byte
	r.FillBytes(sig[:32])
	sv.FillBytes(sig[32:])
	tok := signingInput + "." + base64.RawURLEncoding.EncodeToString(sig[:])
	s.jwtToken = tok
	s.jwtAt = now
	return tok, nil
}

func parseECPrivateKey(pemBytes []byte) (*ecdsa.PrivateKey, error) {
	block, _ := pem.Decode(pemBytes)
	if block == nil {
		return nil, errors.New("no PEM block found")
	}
	if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		ec, ok := k.(*ecdsa.PrivateKey)
		if !ok {
			return nil, errors.New("PKCS#8 key is not ECDSA")
		}
		return ec, nil
	}
	return x509.ParseECPrivateKey(block.Bytes)
}

func parseRetryAfter(val string, now time.Time) time.Duration {
	if val == "" {
		return 0
	}
	if secs, err := strconv.Atoi(strings.TrimSpace(val)); err == nil && secs > 0 {
		return time.Duration(secs) * time.Second
	}
	if t, err := http.ParseTime(val); err == nil {
		if d := t.Sub(now); d > 0 {
			return d
		}
	}
	return 0
}

func unwrapURLError(err error) error {
	var ue *url.Error
	if errors.As(err, &ue) && ue.Err != nil {
		return ue.Err
	}
	return err
}
