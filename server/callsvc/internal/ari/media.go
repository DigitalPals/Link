package ari

import (
	"context"
	"errors"
	"net/http"
	"net/url"
)

// MediaConnectionVar is the channel variable that holds a WebSocket media
// channel's connection id (chan_websocket).
const MediaConnectionVar = "MEDIA_WEBSOCKET_CONNECTION_ID"

// ExternalMediaParams configures POST /ari/channels/externalMedia for a
// WebSocket media channel that Link connects to (connection_type=server,
// external_host=INCOMING): the channel waits for a client on Asterisk's
// own HTTP server at /media/<connection id>, answers once it is there and
// then enters App.
type ExternalMediaParams struct {
	App       string
	ChannelID string
	// Format is the audio format, such as "slin16".
	Format string
}

// MediaChannels is the part of ARI the receptionist needs: WebSocket media
// channels and playing a tone or a sound to a channel. Apart from Client
// so fakes of Client need not implement it.
type MediaChannels interface {
	CreateExternalMedia(ctx context.Context, p ExternalMediaParams) (*Channel, error)
	// PlayMedia starts playing media (a "sound:" or "tone:" URI) to a
	// channel; it doesn't wait for the end.
	PlayMedia(ctx context.Context, channelID, media string) error
}

// CreateExternalMedia creates a WebSocket media channel in server mode.
// Control messages come as JSON (transport_data f(json)): there is no
// chan_websocket.conf on the Link guest, whose default is plain text.
func (c *HTTPClient) CreateExternalMedia(ctx context.Context, p ExternalMediaParams) (*Channel, error) {
	if p.App == "" || p.Format == "" {
		return nil, errors.New("ari external media: app and format are required")
	}
	q := url.Values{}
	q.Set("app", p.App)
	if p.ChannelID != "" {
		q.Set("channelId", p.ChannelID)
	}
	q.Set("external_host", "INCOMING")
	q.Set("transport", "websocket")
	q.Set("encapsulation", "none")
	q.Set("connection_type", "server")
	q.Set("format", p.Format)
	q.Set("direction", "both")
	q.Set("transport_data", "f(json)")
	var ch Channel
	if err := c.doJSON(ctx, http.MethodPost, "/ari/channels/externalMedia", q, &ch); err != nil {
		return nil, err
	}
	return &ch, nil
}

// PlayMedia plays media to a channel (also one in a bridge).
func (c *HTTPClient) PlayMedia(ctx context.Context, channelID, media string) error {
	q := url.Values{}
	q.Set("media", media)
	return c.doJSON(ctx, http.MethodPost, "/ari/channels/"+url.PathEscape(channelID)+"/play", q, nil)
}

// BaseURL is Asterisk's loopback HTTP address (http://127.0.0.1:8088), where
// chan_websocket also serves the media sockets of externalMedia channels.
func (c *HTTPClient) BaseURL() string {
	u := *c.baseURL
	return u.String()
}
