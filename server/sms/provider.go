// Package sms defines the server-side SMS provider interface and error
// taxonomy used by link-callsvc. All mobile SMS transport access stays
// server-side behind an AttemptProvider implementation.
package sms

import (
	"context"
	"errors"
	"fmt"
	"time"
)

// Direction indicates whether an SMS was received on or sent from the SIM.
type Direction string

const (
	DirectionInbound  Direction = "inbound"
	DirectionOutbound Direction = "outbound"
)

// Limits describes the SMS body constraints enforced for outbound sends.
type Limits struct {
	MaxChars   int    `json:"max_chars"`
	Encoding   string `json:"encoding"`
	AllowEmoji bool   `json:"allow_emoji"`
}

// DefaultLimits are Link's default outbound SMS body limits.
var DefaultLimits = Limits{
	MaxChars:   70,
	Encoding:   "utf16_bmp",
	AllowEmoji: false,
}

// RawMessage is one SMS entry read from the provider's incoming journal.
// Body and Peer are sensitive and MUST NEVER be written to logs or pushes.
type RawMessage struct {
	ProviderID string
	Direction  Direction
	Peer       string
	Body       string
	Timestamp  time.Time
	Read       bool
}

// SendResult is returned when the provider confirms an outbound SMS was handed
// off to the mobile radio.
type SendResult struct {
	ProviderID string
	SentAt     time.Time
}

// Provider is the server-side interface to Link's SMS transport.
// Implementations must be safe for concurrent use and must never include raw
// message bodies, phone numbers, credentials or identifiers in logs or error
// messages.
type Provider interface {
	Name() string
	Limits() Limits
	ListMessages(ctx context.Context) ([]RawMessage, error)
	Health(ctx context.Context) error
}

// ErrorKind classifies a provider failure so link-callsvc can decide whether a
// send definitely failed, timed out ambiguously ("not sure it was sent"), or
// was refused because SMS is intentionally off.
type ErrorKind string

const (
	// ErrKindTimeout: the send timed out or lost confirmation after dispatch.
	// The SMS may or may not have been sent and MUST be resolved by positive
	// attempt evidence before retrying.
	ErrKindTimeout ErrorKind = "timeout"
	// ErrKindDisabled: SMS is intentionally switched off or no device is
	// paired. Voice continues unaffected and no outage alert is raised.
	ErrKindDisabled ErrorKind = "disabled"
	// ErrKindUnsupported: the peer or SIM does not support SMS.
	// Voice continues unaffected.
	ErrKindUnsupported ErrorKind = "unsupported"
	// ErrKindRejected: the provider conclusively refused the message before
	// submission (for example invalid recipient or local refusal).
	ErrKindRejected ErrorKind = "rejected"
	// ErrKindTransient: SMS is enabled, but the peer is currently unreachable
	// or not ready.
	ErrKindTransient ErrorKind = "transient"
)

// ProviderError is a structured error returned by Provider methods.
// Message MUST NEVER contain message bodies, phone numbers, credentials or
// private identifiers.
type ProviderError struct {
	Kind       ErrorKind
	Ambiguous  bool          // true only when the SMS may already have been sent
	ProviderID string        // optional attempt ID associated with the error
	RetryAfter time.Duration // optional retry backoff
	Message    string
	Err        error
}

func (e *ProviderError) Error() string {
	if e.Message != "" {
		return fmt.Sprintf("sms %s: %s", e.Kind, e.Message)
	}
	return fmt.Sprintf("sms %s", e.Kind)
}

func (e *ProviderError) Unwrap() error { return e.Err }

// IsAmbiguous reports whether err represents an uncertain send outcome where
// the peer may already have transmitted the SMS ("not sure it was sent").
func IsAmbiguous(err error) bool {
	var pe *ProviderError
	if errors.As(err, &pe) {
		return pe.Ambiguous
	}
	return false
}

// KindOf extracts the ErrorKind from err, returning "" for nil and defaulting
// to ErrKindTransient for untyped errors.
func KindOf(err error) ErrorKind {
	if err == nil {
		return ""
	}
	var pe *ProviderError
	if errors.As(err, &pe) && pe.Kind != "" {
		return pe.Kind
	}
	return ErrKindTransient
}

// ProviderIDFrom extracts any ProviderID captured on a ProviderError.
func ProviderIDFrom(err error) string {
	var pe *ProviderError
	if errors.As(err, &pe) {
		return pe.ProviderID
	}
	return ""
}
