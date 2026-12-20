package ari

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Config configures the loopback ARI client.
type Config struct {
	BaseURL  string // e.g. http://127.0.0.1:8088
	Username string
	Password string
	App      string
	Logger   *slog.Logger
}

// HTTPClient talks to Asterisk ARI strictly over loopback.
type HTTPClient struct {
	baseURL  *url.URL
	username string
	password string
	app      string
	http     *http.Client
	log      *slog.Logger
}

// NewHTTPClient validates that cfg.BaseURL is loopback-only and returns a Client.
func NewHTTPClient(cfg Config) (*HTTPClient, error) {
	u, err := url.Parse(cfg.BaseURL)
	if err != nil {
		return nil, fmt.Errorf("ari url: %w", err)
	}
	if u.Scheme != "http" {
		return nil, fmt.Errorf("ari url scheme must be http on loopback, got %q", u.Scheme)
	}
	if !isLoopbackHost(u.Hostname()) {
		return nil, fmt.Errorf("ari url host %q must be loopback (127.0.0.1, ::1, or localhost)", u.Hostname())
	}
	if cfg.Username == "" || cfg.Password == "" {
		return nil, errors.New("ari username and password are required")
	}
	if cfg.App == "" {
		return nil, errors.New("ari app name is required")
	}
	logger := cfg.Logger
	if logger == nil {
		logger = slog.Default()
	}
	return &HTTPClient{
		baseURL:  u,
		username: cfg.Username,
		password: cfg.Password,
		app:      cfg.App,
		http:     &http.Client{Timeout: 8 * time.Second, Transport: newARITransport()},
		log:      logger,
	}, nil
}

func isLoopbackHost(host string) bool {
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func (c *HTTPClient) doJSON(ctx context.Context, method, path string, query url.Values, out any) error {
	u := *c.baseURL
	u.Path = strings.TrimRight(c.baseURL.Path, "/") + path
	if query != nil {
		u.RawQuery = query.Encode()
	}

	req, err := http.NewRequestWithContext(ctx, method, u.String(), nil)
	if err != nil {
		return fmt.Errorf("ari %s %s: %w", method, path, unwrapURLError(err))
	}
	req.SetBasicAuth(c.username, c.password)
	req.Header.Set("Accept", "application/json")

	resp, err := c.http.Do(req)
	if err != nil {
		// Strip *url.Error so query parameters (such as outbound endpoint
		// containing a dialed phone number) can never reach callers or logs.
		return fmt.Errorf("ari %s %s: %w", method, path, unwrapURLError(err))
	}
	defer resp.Body.Close()

	body, readErr := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode == http.StatusNotFound {
		return ErrNotFound
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		// Omit raw Asterisk error body so dialed numbers echoed by Asterisk
		// can never reach logs.
		return &StatusError{Method: method, Path: path, Code: resp.StatusCode}
	}
	if readErr != nil && out != nil {
		// A result body cut short (a deadline, a dropped connection) fails
		// the request, even when the part that arrived would decode. The
		// error is the read's own, never the body. A request whose body
		// isn't used succeeded on its status alone.
		return fmt.Errorf("ari read %s %s: %w", method, path, readErr)
	}
	if out != nil && len(body) > 0 {
		if err := json.Unmarshal(body, out); err != nil {
			return fmt.Errorf("ari decode %s %s: %w", method, path, err)
		}
	}
	return nil
}

func unwrapURLError(err error) error {
	var ue *url.Error
	if errors.As(err, &ue) && ue.Err != nil {
		return ue.Err
	}
	return err
}

func (c *HTTPClient) RingChannel(ctx context.Context, channelID string) error {
	return c.doJSON(ctx, http.MethodPost, "/ari/channels/"+url.PathEscape(channelID)+"/ring", nil, nil)
}

func (c *HTTPClient) AnswerChannel(ctx context.Context, channelID string) error {
	return c.doJSON(ctx, http.MethodPost, "/ari/channels/"+url.PathEscape(channelID)+"/answer", nil, nil)
}

func (c *HTTPClient) HangupChannel(ctx context.Context, channelID string, cause int) error {
	q := url.Values{}
	if cause > 0 {
		q.Set("reason_code", strconv.Itoa(cause))
	}
	err := c.doJSON(ctx, http.MethodDelete, "/ari/channels/"+url.PathEscape(channelID), q, nil)
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}

func (c *HTTPClient) OriginateChannel(ctx context.Context, p OriginateParams) (*Channel, error) {
	q := url.Values{}
	q.Set("endpoint", p.Endpoint)
	q.Set("app", p.App)
	if p.CallerID != "" {
		q.Set("callerId", p.CallerID)
	}
	if p.AppArgs != "" {
		q.Set("appArgs", p.AppArgs)
	}
	if p.ChannelID != "" {
		q.Set("channelId", p.ChannelID)
	}
	if p.Timeout > 0 {
		q.Set("timeout", strconv.Itoa(p.Timeout))
	}
	if len(p.Formats) > 0 {
		q.Set("formats", strings.Join(p.Formats, ","))
	}
	var ch Channel
	if err := c.doJSON(ctx, http.MethodPost, "/ari/channels", q, &ch); err != nil {
		return nil, err
	}
	return &ch, nil
}

// SIPDialog uses the single-variable endpoint because the function contains
// a comma. Keep the dialog in memory only, even when the lookup fails.
func (c *HTTPClient) SIPDialog(ctx context.Context, channelID string) (string, error) {
	var result struct {
		Value string `json:"value"`
	}
	err := c.doJSON(ctx, http.MethodGet, "/ari/channels/"+url.PathEscape(channelID)+"/variable", url.Values{"variable": {"CHANNEL(pjsip,call-id)"}}, &result)
	return result.Value, err
}

func (c *HTTPClient) GetChannelVariables(ctx context.Context, channelID string, variables ...string) (map[string]string, error) {
	q := url.Values{"variables": {strings.Join(variables, ",")}}
	var result struct {
		Variables map[string]string `json:"variables"`
	}
	if err := c.doJSON(ctx, http.MethodGet, "/ari/channels/"+url.PathEscape(channelID)+"/variables", q, &result); err != nil {
		return nil, err
	}
	return result.Variables, nil
}

func (c *HTTPClient) ListChannels(ctx context.Context) ([]Channel, error) {
	var out []Channel
	if err := c.doJSON(ctx, http.MethodGet, "/ari/channels", nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func (c *HTTPClient) CreateBridge(ctx context.Context, bridgeType string) (*Bridge, error) {
	q := url.Values{}
	if bridgeType != "" {
		q.Set("type", bridgeType)
	}
	var b Bridge
	if err := c.doJSON(ctx, http.MethodPost, "/ari/bridges", q, &b); err != nil {
		return nil, err
	}
	return &b, nil
}

func (c *HTTPClient) GetBridge(ctx context.Context, bridgeID string) (*Bridge, error) {
	var b Bridge
	if err := c.doJSON(ctx, http.MethodGet, "/ari/bridges/"+url.PathEscape(bridgeID), nil, &b); err != nil {
		return nil, err
	}
	return &b, nil
}

func (c *HTTPClient) AddChannelsToBridge(ctx context.Context, bridgeID string, channelIDs ...string) error {
	q := url.Values{}
	q.Set("channel", strings.Join(channelIDs, ","))
	return c.doJSON(ctx, http.MethodPost, "/ari/bridges/"+url.PathEscape(bridgeID)+"/addChannel", q, nil)
}

func (c *HTTPClient) DestroyBridge(ctx context.Context, bridgeID string) error {
	err := c.doJSON(ctx, http.MethodDelete, "/ari/bridges/"+url.PathEscape(bridgeID), nil, nil)
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}

func (c *HTTPClient) ListBridges(ctx context.Context) ([]Bridge, error) {
	var out []Bridge
	if err := c.doJSON(ctx, http.MethodGet, "/ari/bridges", nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func (c *HTTPClient) GetApplication(ctx context.Context, app string) (*Application, error) {
	var out Application
	if err := c.doJSON(ctx, http.MethodGet, "/ari/applications/"+url.PathEscape(app), nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *HTTPClient) ReloadModule(ctx context.Context, module string) error {
	return c.doJSON(ctx, http.MethodPut, "/ari/asterisk/modules/"+url.PathEscape(module), nil, nil)
}

// EventCallbacks receive ARI connection lifecycle and Stasis events.
type EventCallbacks struct {
	OnConnect    func(ctx context.Context)
	OnDisconnect func()
	OnEvent      func(ctx context.Context, ev Event)
}

// RunEvents maintains a persistent WebSocket connection to Asterisk ARI with
// exponential backoff reconnection until ctx is cancelled.
func (c *HTTPClient) RunEvents(ctx context.Context, cb EventCallbacks) {
	backoff := 500 * time.Millisecond
	const maxBackoff = 10 * time.Second

	for {
		if ctx.Err() != nil {
			return
		}
		connected, err := c.runOnce(ctx, cb)
		if ctx.Err() != nil {
			return
		}
		if connected {
			backoff = 500 * time.Millisecond
		}
		c.log.Warn("ari websocket disconnected; will reconnect", "error", err, "backoff", backoff)
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		backoff *= 2
		if backoff > maxBackoff {
			backoff = maxBackoff
		}
	}
}

func (c *HTTPClient) runOnce(ctx context.Context, cb EventCallbacks) (bool, error) {
	u := *c.baseURL
	u.Scheme = "ws"
	u.Path = strings.TrimRight(c.baseURL.Path, "/") + "/ari/events"
	q := url.Values{}
	q.Set("app", c.app)
	u.RawQuery = q.Encode()

	headers := http.Header{}
	auth := base64.StdEncoding.EncodeToString([]byte(c.username + ":" + c.password))
	headers.Set("Authorization", "Basic "+auth)
	headers.Set("Origin", c.baseURL.String())

	dialCtx, cancelDial := context.WithTimeout(ctx, 8*time.Second)
	ws, err := dialWS(dialCtx, u.String(), headers)
	cancelDial()
	if err != nil {
		return false, err
	}
	defer ws.Close()

	// Close socket on ctx cancel so ReadMessage unblocks promptly.
	done := make(chan struct{})
	defer close(done)
	go func() {
		select {
		case <-ctx.Done():
			_ = ws.Close()
		case <-done:
		}
	}()

	// Periodic ping keeps loopback connection health checked; ReadMessage
	// enforces a 45 s read deadline refreshed on every received frame (including
	// Pong), so a hung Asterisk is detected promptly.
	const wsReadTimeout = 45 * time.Second
	go func() {
		t := time.NewTicker(15 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-done:
				return
			case <-t.C:
				if err := ws.Ping(); err != nil {
					_ = ws.Close()
					return
				}
			}
		}
	}()

	c.log.Info("ari websocket connected", "app", c.app)
	if cb.OnConnect != nil {
		cb.OnConnect(ctx)
	}
	defer func() {
		if cb.OnDisconnect != nil {
			cb.OnDisconnect()
		}
	}()

	for {
		raw, err := ws.ReadMessage(wsReadTimeout)
		if err != nil {
			return true, err
		}
		var ev Event
		if err := json.Unmarshal(raw, &ev); err != nil {
			c.log.Warn("ari event decode failed", "error", err)
			continue
		}
		ev.Raw = raw
		if cb.OnEvent != nil {
			cb.OnEvent(ctx, ev)
		}
	}
}

// newARITransport is the ARI client's own transport: up to 16 idle
// keep-alive connections to Asterisk (a call setup makes several requests at
// once), dropped after 10 s idle, well inside Asterisk's HTTP session
// timeout, so a request never lands on a connection Asterisk just closed.
func newARITransport() *http.Transport {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.IdleConnTimeout = 10 * time.Second
	tr.MaxIdleConnsPerHost = 16
	return tr
}
