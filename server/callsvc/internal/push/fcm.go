package push

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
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
	fcmDefaultBaseURL = "https://fcm.googleapis.com"
	fcmScope          = "https://www.googleapis.com/auth/firebase.messaging"
	fcmDefaultToken   = "https://oauth2.googleapis.com/token"

	// The background refresher replaces the access token this long before
	// it expires: 50 minutes into Google's one-hour tokens.
	fcmRefreshBefore = 10 * time.Minute
	// A failed background fetch is retried after this, doubling up to
	// fcmRefreshRetryMax; it is also the least time between fetches.
	fcmRefreshRetry    = 30 * time.Second
	fcmRefreshRetryMax = 5 * time.Minute
)

// FCMConfig configures the FCM HTTP v1 sender.
type FCMConfig struct {
	ServiceAccountPath string // path to Google service account JSON
	ServiceAccountJSON []byte // alternative in-memory JSON (for tests)
	BaseURL            string // optional override for tests
	TokenURL           string // optional override for tests
	HTTPClient         *http.Client
	Now                func() time.Time
}

type serviceAccount struct {
	ProjectID   string `json:"project_id"`
	ClientEmail string `json:"client_email"`
	PrivateKey  string `json:"private_key"`
	TokenURI    string `json:"token_uri"`
}

// FCMSender sends high-priority data-only FCM HTTP v1 messages.
type FCMSender struct {
	projectID   string
	clientEmail string
	privateKey  *rsa.PrivateKey
	baseURL     string
	tokenURL    string
	client      *http.Client
	now         func() time.Time

	mu          sync.Mutex
	refreshMu   sync.Mutex
	accessToken string
	tokenExpiry time.Time

	// The background refresher, started by WarmToken, stopped by Close.
	lifeMu      sync.Mutex
	started     bool
	closed      bool
	stopRefresh context.CancelFunc
	refreshDone chan struct{}
	// sleep waits d unless ctx ends first (false); tests replace it.
	sleep func(ctx context.Context, d time.Duration) bool
}

// NewFCMSender loads the Google service account credentials and returns an FCMSender.
func NewFCMSender(cfg FCMConfig) (*FCMSender, error) {
	raw := cfg.ServiceAccountJSON
	if len(raw) == 0 {
		if cfg.ServiceAccountPath == "" {
			return nil, errors.New("fcm: service account path or JSON is required")
		}
		var err error
		raw, err = os.ReadFile(cfg.ServiceAccountPath)
		if err != nil {
			return nil, fmt.Errorf("fcm: read service account: %w", err)
		}
	}
	var sa serviceAccount
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, fmt.Errorf("fcm: decode service account: %w", err)
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("fcm: service account missing project_id, client_email, or private_key")
	}
	key, err := parseRSAPrivateKey([]byte(sa.PrivateKey))
	if err != nil {
		return nil, fmt.Errorf("fcm: parse private key: %w", err)
	}

	baseURL := cfg.BaseURL
	if baseURL == "" {
		baseURL = fcmDefaultBaseURL
	}
	tokenURL := cfg.TokenURL
	if tokenURL == "" {
		tokenURL = sa.TokenURI
	}
	if tokenURL == "" {
		tokenURL = fcmDefaultToken
	}
	cli := cfg.HTTPClient
	if cli == nil {
		cli = newKeepWarmClient()
	}
	nowFn := cfg.Now
	if nowFn == nil {
		nowFn = time.Now
	}

	return &FCMSender{
		projectID:   sa.ProjectID,
		clientEmail: sa.ClientEmail,
		privateKey:  key,
		baseURL:     strings.TrimRight(baseURL, "/"),
		tokenURL:    tokenURL,
		client:      cli,
		now:         nowFn,
		sleep:       sleepUntilDone,
	}, nil
}

func (s *FCMSender) Provider() contract.PushProvider { return contract.PushFCM }

// Send delivers a high-priority data-only FCM message (no notification block).
func (s *FCMSender) Send(ctx context.Context, target contract.PushTarget, msg contract.PushMessage) error {
	data, err := msg.FCMData()
	if err != nil {
		return &contract.PushError{Failure: contract.PushRejected, Status: "InvalidPayload", Err: err}
	}
	ttl := msg.TTL(s.now())
	if ttl <= 0 {
		return &contract.PushError{Failure: contract.PushRejected, Status: "Expired"}
	}

	payload := map[string]any{
		"message": map[string]any{
			"token": target.Token,
			"data":  data,
			"android": map[string]any{
				"priority": contract.FCMAndroidPriority,
				"ttl":      strconv.FormatInt(int64(ttl/time.Second), 10) + "s",
			},
		},
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return &contract.PushError{Failure: contract.PushRejected, Status: "MarshalError", Err: err}
	}

	endpoint := fmt.Sprintf("%s/v1/projects/%s/messages:send", s.baseURL, url.PathEscape(s.projectID))
	for attempt := 0; attempt < 2; attempt++ {
		tok, err := s.oauthToken(ctx)
		if err != nil {
			return &contract.PushError{Failure: contract.PushTransient, Status: "OAuthTokenError", Err: err}
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
		if err != nil {
			return &contract.PushError{Failure: contract.PushRejected, Status: "RequestBuildError", Err: unwrapURLError(err)}
		}
		req.Header.Set("Authorization", "Bearer "+tok)
		req.Header.Set("Content-Type", "application/json")

		resp, err := s.client.Do(req)
		if err != nil {
			return &contract.PushError{Failure: contract.PushTransient, Status: "NetworkError", Err: unwrapURLError(err)}
		}

		if resp.StatusCode >= 200 && resp.StatusCode < 300 {
			// Read the (small) body to its end so the connection stays
			// reusable instead of being reset.
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			_ = resp.Body.Close()
			return nil
		}

		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		_ = resp.Body.Close()

		if resp.StatusCode == http.StatusUnauthorized {
			s.invalidateToken(tok)
			if attempt == 0 {
				if !stillWanted(ctx) {
					return errNoLongerWanted
				}
				continue
			}
		}

		retryAfter := parseRetryAfter(resp.Header.Get("Retry-After"), s.now())
		return classifyFCMError(resp.StatusCode, raw, retryAfter)
	}
	return &contract.PushError{Failure: contract.PushRejected, Status: "UNAUTHENTICATED"}
}

func (s *FCMSender) invalidateToken(bad string) {
	s.mu.Lock()
	if s.accessToken == bad {
		s.accessToken = ""
		s.tokenExpiry = time.Time{}
	}
	s.mu.Unlock()
}

func classifyFCMError(status int, raw []byte, retryAfter time.Duration) *contract.PushError {
	var parsed struct {
		Error struct {
			Status  string `json:"status"`
			Message string `json:"message"`
			Details []struct {
				Type      string `json:"@type"`
				ErrorCode string `json:"errorCode"`
			} `json:"details"`
		} `json:"error"`
	}
	_ = json.Unmarshal(raw, &parsed)

	fcmCode := ""
	for _, d := range parsed.Error.Details {
		if d.ErrorCode != "" {
			fcmCode = d.ErrorCode
			break
		}
	}
	code := fcmCode
	if code == "" {
		code = parsed.Error.Status
	}
	if code == "" {
		code = fmt.Sprintf("HTTP_%d", status)
	}

	switch fcmCode {
	case "UNREGISTERED":
		return &contract.PushError{Failure: contract.PushTokenInvalid, Status: code}
	case "QUOTA_EXCEEDED", "UNAVAILABLE", "INTERNAL":
		return &contract.PushError{Failure: contract.PushTransient, Status: code, RetryAfter: retryAfter}
	case "SENDER_ID_MISMATCH", "THIRD_PARTY_AUTH_ERROR":
		return &contract.PushError{Failure: contract.PushRejected, Status: code}
	}

	if status == http.StatusBadRequest && strings.Contains(strings.ToLower(parsed.Error.Message), "registration token") {
		return &contract.PushError{Failure: contract.PushTokenInvalid, Status: code}
	}
	if status == http.StatusTooManyRequests || status >= 500 {
		return &contract.PushError{Failure: contract.PushTransient, Status: code, RetryAfter: retryAfter}
	}
	return &contract.PushError{Failure: contract.PushRejected, Status: code}
}

// WarmToken fetches the OAuth access token now, unless one with more than
// fcmRefreshBefore left is held, and keeps it fresh in the background until
// Close: each token is replaced 10 minutes before it expires, so a push
// never waits for Google's token endpoint. A failed fetch is retried in the
// background; the returned error is the first fetch's.
func (s *FCMSender) WarmToken(ctx context.Context) error {
	err := s.refreshDue(ctx)
	s.lifeMu.Lock()
	defer s.lifeMu.Unlock()
	if !s.started && !s.closed {
		s.started = true
		loopCtx, cancel := context.WithCancel(context.Background())
		s.stopRefresh, s.refreshDone = cancel, make(chan struct{})
		go s.refreshLoop(loopCtx, s.refreshDone)
	}
	return err
}

// Close stops the background token refresher and closes idle connections.
// Sends still work afterwards (fetching a token when needed).
func (s *FCMSender) Close() error {
	s.lifeMu.Lock()
	if s.closed {
		s.lifeMu.Unlock()
		return nil
	}
	s.closed = true
	stop, done := s.stopRefresh, s.refreshDone
	s.lifeMu.Unlock()
	if stop != nil {
		stop()
		<-done
	}
	s.client.CloseIdleConnections()
	return nil
}

func (s *FCMSender) refreshLoop(ctx context.Context, done chan<- struct{}) {
	defer close(done)
	retry := fcmRefreshRetry
	floor := time.Duration(0)
	for {
		if wait := max(s.untilRefresh(), floor); wait > 0 {
			if !s.sleep(ctx, wait) {
				return
			}
		} else if ctx.Err() != nil {
			return
		}
		fetchCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
		err := s.refreshDue(fetchCtx)
		cancel()
		if err == nil {
			retry, floor = fcmRefreshRetry, fcmRefreshRetry
			continue
		}
		if ctx.Err() != nil {
			return
		}
		if !s.sleep(ctx, retry) {
			return
		}
		retry, floor = min(2*retry, fcmRefreshRetryMax), 0
	}
}

// untilRefresh is how long until the held token is due for replacement
// (zero when none is held).
func (s *FCMSender) untilRefresh() time.Duration {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.accessToken == "" {
		return 0
	}
	return max(s.tokenExpiry.Add(-fcmRefreshBefore).Sub(s.now().UTC()), 0)
}

func sleepUntilDone(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

// cachedToken returns the held token when it is valid for more than margin.
func (s *FCMSender) cachedToken(margin time.Duration) (string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.accessToken != "" && s.now().UTC().Add(margin).Before(s.tokenExpiry) {
		return s.accessToken, true
	}
	return "", false
}

// refreshDue fetches a new token unless the held one has more than
// fcmRefreshBefore left.
func (s *FCMSender) refreshDue(ctx context.Context) error {
	s.refreshMu.Lock()
	defer s.refreshMu.Unlock()
	if _, ok := s.cachedToken(fcmRefreshBefore); ok {
		return nil
	}
	_, err := s.fetchTokenLocked(ctx)
	return err
}

func (s *FCMSender) oauthToken(ctx context.Context) (string, error) {
	if tok, ok := s.cachedToken(2 * time.Minute); ok {
		return tok, nil
	}

	// Serialize concurrent token refreshes so simultaneous pushes share one OAuth call.
	s.refreshMu.Lock()
	defer s.refreshMu.Unlock()

	if tok, ok := s.cachedToken(2 * time.Minute); ok {
		return tok, nil
	}
	return s.fetchTokenLocked(ctx)
}

// fetchTokenLocked asks Google's token endpoint for an access token; the
// caller holds refreshMu.
func (s *FCMSender) fetchTokenLocked(ctx context.Context) (string, error) {
	now := s.now().UTC()
	assertion, err := s.signJWT(now)
	if err != nil {
		return "", err
	}

	form := url.Values{}
	form.Set("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
	form.Set("assertion", assertion)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.tokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := s.client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	body, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("oauth token status %d", resp.StatusCode)
	}
	var tr struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int64  `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &tr); err != nil || tr.AccessToken == "" {
		return "", errors.New("oauth token missing access_token")
	}
	if tr.ExpiresIn <= 0 {
		tr.ExpiresIn = 3600
	}

	s.mu.Lock()
	s.accessToken = tr.AccessToken
	s.tokenExpiry = now.Add(time.Duration(tr.ExpiresIn) * time.Second)
	s.mu.Unlock()
	return tr.AccessToken, nil
}

func (s *FCMSender) signJWT(now time.Time) (string, error) {
	hdrJSON, _ := json.Marshal(map[string]string{
		"alg": "RS256",
		"typ": "JWT",
	})
	claimsJSON, _ := json.Marshal(map[string]any{
		"iss":   s.clientEmail,
		"scope": fcmScope,
		"aud":   s.tokenURL,
		"iat":   now.Unix(),
		"exp":   now.Add(time.Hour).Unix(),
	})
	signingInput := base64.RawURLEncoding.EncodeToString(hdrJSON) + "." + base64.RawURLEncoding.EncodeToString(claimsJSON)
	hash := sha256.Sum256([]byte(signingInput))
	sig, err := rsa.SignPKCS1v15(rand.Reader, s.privateKey, crypto.SHA256, hash[:])
	if err != nil {
		return "", err
	}
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func parseRSAPrivateKey(pemBytes []byte) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode(pemBytes)
	if block == nil {
		return nil, errors.New("no PEM block found")
	}
	if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		rk, ok := k.(*rsa.PrivateKey)
		if !ok {
			return nil, errors.New("PKCS#8 key is not RSA")
		}
		return rk, nil
	}
	return x509.ParsePKCS1PrivateKey(block.Bytes)
}
