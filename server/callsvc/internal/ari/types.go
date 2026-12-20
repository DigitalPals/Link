package ari

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
)

// ErrNotFound indicates Asterisk returned 404 for a channel, bridge or app.
var ErrNotFound = errors.New("ari: not found")

// StatusError is a request Asterisk refused with a status other than 404.
// It never holds the response body, which can echo a dialed number.
type StatusError struct {
	Method, Path string
	Code         int
}

func (e *StatusError) Error() string {
	return fmt.Sprintf("ari %s %s: status %d", e.Method, e.Path, e.Code)
}

// IsNotInStasis reports whether Asterisk refused a request with 422,
// which ARI's channel and bridge calls answer for a channel that exists
// but is not (or not yet) in the Stasis application.
func IsNotInStasis(err error) bool {
	var se *StatusError
	return errors.As(err, &se) && se.Code == http.StatusUnprocessableEntity
}

// Event is an ARI WebSocket event envelope.
type Event struct {
	Type        string   `json:"type"`
	Application string   `json:"application"`
	Args        []string `json:"args,omitempty"`
	Channel     *Channel `json:"channel,omitempty"`
	Bridge      *Bridge  `json:"bridge,omitempty"`
	// Recording is the live recording of a RecordingStarted,
	// RecordingFailed or RecordingFinished event.
	Recording *LiveRecording  `json:"recording,omitempty"`
	Cause     int             `json:"cause,omitempty"`
	CauseTxt  string          `json:"cause_txt,omitempty"`
	Raw       json.RawMessage `json:"-"`
}

// The events Asterisk sends as a recording made through ARI changes state:
// it began writing ("recording"), it stopped ("done", or "canceled"), or
// it failed ("failed"). A recording that is only queued sends none.
const (
	EventRecordingStarted  = "RecordingStarted"
	EventRecordingFinished = "RecordingFinished"
	EventRecordingFailed   = "RecordingFailed"
)

// The states of a live recording (LiveRecording.State).
const (
	RecordingQueued    = "queued"
	RecordingRecording = "recording"
	RecordingPaused    = "paused"
	RecordingDone      = "done"
	RecordingFailed    = "failed"
	RecordingCanceled  = "canceled"
)

// LiveRecording is a recording Asterisk makes, as GET
// /ari/recordings/live/{name} and the Recording* events show it.
// TargetURI names what it records, "channel:<channel id>" for a channel.
type LiveRecording struct {
	Name      string `json:"name"`
	Format    string `json:"format"`
	TargetURI string `json:"target_uri"`
	State     string `json:"state"`
	Cause     string `json:"cause,omitempty"`
}

// ChannelTarget is the TargetURI of a recording of channel channelID.
func ChannelTarget(channelID string) string { return "channel:" + channelID }

// Channel is an Asterisk ARI channel snapshot.
type Channel struct {
	ID          string            `json:"id"`
	Name        string            `json:"name"`
	State       string            `json:"state"`
	Caller      CallerID          `json:"caller"`
	Connected   CallerID          `json:"connected"`
	Dialplan    DialplanCEP       `json:"dialplan"`
	ChannelVars map[string]string `json:"channelvars,omitempty"`
}

// CallerID holds ARI caller/connected party metadata.
type CallerID struct {
	Name   string `json:"name"`
	Number string `json:"number"`
}

// DialplanCEP is the channel's dialplan location.
type DialplanCEP struct {
	Context  string `json:"context"`
	Exten    string `json:"exten"`
	Priority int64  `json:"priority"`
}

// Bridge is an Asterisk ARI bridge snapshot.
type Bridge struct {
	ID         string   `json:"id"`
	Technology string   `json:"technology"`
	BridgeType string   `json:"bridge_type"`
	Channels   []string `json:"channels"`
}

// Application is an Asterisk ARI Stasis application snapshot.
type Application struct {
	Name       string   `json:"name"`
	ChannelIDs []string `json:"channel_ids"`
	BridgeIDs  []string `json:"bridge_ids"`
}

// OriginateParams configures POST /ari/channels.
type OriginateParams struct {
	Endpoint  string
	CallerID  string
	ChannelID string
	App       string
	AppArgs   string
	Timeout   int // seconds
	Formats   []string
}

// Client abstracts Asterisk ARI operations so the call engine can be tested
// against a fake ARI and run against live Asterisk over 127.0.0.1:8088.
type Client interface {
	RingChannel(ctx context.Context, channelID string) error
	AnswerChannel(ctx context.Context, channelID string) error
	HangupChannel(ctx context.Context, channelID string, cause int) error
	OriginateChannel(ctx context.Context, p OriginateParams) (*Channel, error)
	GetChannelVariables(ctx context.Context, channelID string, variables ...string) (map[string]string, error)
	ListChannels(ctx context.Context) ([]Channel, error)
	CreateBridge(ctx context.Context, bridgeType string) (*Bridge, error)
	GetBridge(ctx context.Context, bridgeID string) (*Bridge, error)
	AddChannelsToBridge(ctx context.Context, bridgeID string, channelIDs ...string) error
	DestroyBridge(ctx context.Context, bridgeID string) error
	ListBridges(ctx context.Context) ([]Bridge, error)
	GetApplication(ctx context.Context, app string) (*Application, error)
	ReloadModule(ctx context.Context, module string) error
}
