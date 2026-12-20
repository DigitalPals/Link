package ari

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"strconv"
)

// SnoopParams configures POST /ari/channels/{channelId}/snoop.
type SnoopParams struct {
	// Spy is the direction of audio to hear: "in" (what the channel's
	// far end sends into Asterisk) or "out" (what Asterisk sends to it).
	Spy string
	// App and AppArgs put the snoop channel into a Stasis application:
	// it gets its own StasisStart with Args split at the commas.
	App     string
	AppArgs string
	// SnoopID is the snoop channel's id.
	SnoopID string
}

// RecordParams configures POST /ari/channels/{channelId}/record.
type RecordParams struct {
	Name               string // stored recording name, without extension
	Format             string // file format, such as "wav16"
	MaxDurationSeconds int    // 0: no limit
	IfExists           string // "fail" (default), "overwrite" or "append"
}

// StoredRecording is one entry of GET /ari/recordings/stored.
type StoredRecording struct {
	Name   string `json:"name"`
	Format string `json:"format"`
}

// Recorder is the part of ARI that records calls for transcripts: snoop
// channels on a call's leg, a recording of each, and the stored
// recordings afterwards. Apart from Client so fakes of Client need not
// implement it.
type Recorder interface {
	SnoopChannel(ctx context.Context, channelID string, p SnoopParams) (*Channel, error)
	RecordChannel(ctx context.Context, channelID string, p RecordParams) error
	ListStoredRecordings(ctx context.Context) ([]StoredRecording, error)
	// DeleteStoredRecording deletes a finished recording's file; a
	// recording that doesn't exist is no error.
	DeleteStoredRecording(ctx context.Context, name string) error
}

// LiveRecorder is the optional part of a Recorder that reads what a
// recording is doing now. Asterisk answers POST record once the recording
// is queued on the channel; only its state "recording" shows that it
// writes. Apart from Recorder so fakes of Recorder need not implement it.
type LiveRecorder interface {
	// LiveRecording returns the live recording name; ErrNotFound once it
	// is over (or never was).
	LiveRecording(ctx context.Context, name string) (*LiveRecording, error)
}

// LiveRecording reads the live recording name.
func (c *HTTPClient) LiveRecording(ctx context.Context, name string) (*LiveRecording, error) {
	if name == "" {
		return nil, errors.New("ari live recording: name is required")
	}
	var out LiveRecording
	if err := c.doJSON(ctx, http.MethodGet, "/ari/recordings/live/"+url.PathEscape(name), nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// SnoopChannel creates a snoop channel on channelID that hears p.Spy and
// whispers nothing, and puts it into p.App.
func (c *HTTPClient) SnoopChannel(ctx context.Context, channelID string, p SnoopParams) (*Channel, error) {
	q := url.Values{}
	q.Set("spy", p.Spy)
	q.Set("whisper", "none")
	q.Set("app", p.App)
	if p.AppArgs != "" {
		q.Set("appArgs", p.AppArgs)
	}
	if p.SnoopID != "" {
		q.Set("snoopId", p.SnoopID)
	}
	var ch Channel
	if err := c.doJSON(ctx, http.MethodPost, "/ari/channels/"+url.PathEscape(channelID)+"/snoop", q, &ch); err != nil {
		return nil, err
	}
	return &ch, nil
}

// RecordChannel asks Asterisk to record channelID to the stored recording
// p.Name, with no beep and no key that ends it. The recording stops at
// MaxDurationSeconds or when the channel hangs up. Asterisk answers once
// the recording is queued on the channel: the RecordingStarted event, or
// LiveRecording's state "recording", shows that it writes.
func (c *HTTPClient) RecordChannel(ctx context.Context, channelID string, p RecordParams) error {
	if p.Name == "" || p.Format == "" {
		return errors.New("ari record: name and format are required")
	}
	q := url.Values{}
	q.Set("name", p.Name)
	q.Set("format", p.Format)
	if p.MaxDurationSeconds > 0 {
		q.Set("maxDurationSeconds", strconv.Itoa(p.MaxDurationSeconds))
	}
	ifExists := p.IfExists
	if ifExists == "" {
		ifExists = "fail"
	}
	q.Set("ifExists", ifExists)
	q.Set("beep", "false")
	q.Set("terminateOn", "none")
	return c.doJSON(ctx, http.MethodPost, "/ari/channels/"+url.PathEscape(channelID)+"/record", q, nil)
}

// ListStoredRecordings lists Asterisk's stored recordings.
func (c *HTTPClient) ListStoredRecordings(ctx context.Context) ([]StoredRecording, error) {
	var out []StoredRecording
	if err := c.doJSON(ctx, http.MethodGet, "/ari/recordings/stored", nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// DeleteStoredRecording deletes a stored recording; one that is already
// gone is no error.
func (c *HTTPClient) DeleteStoredRecording(ctx context.Context, name string) error {
	err := c.doJSON(ctx, http.MethodDelete, "/ari/recordings/stored/"+url.PathEscape(name), nil, nil)
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}
