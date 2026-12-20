package sms

import "context"

// AttemptProvider binds each send to an ID reserved durably by the caller.
// The caller invokes SendAttempt once and only looks up that ID after
// interruption. ListMessages supplies inbound entries.
// Neither an empty journal nor elapsed time proves an attempt failed.
type AttemptProvider interface {
	Provider
	SendAttempt(ctx context.Context, id, recipient, body string) (SendResult, error)
	LookupAttempt(ctx context.Context, id string) (AttemptState, error)
}

// Only positive evidence can resolve uncertainty. A delivery failure after
// submission is still AttemptSent. An unknown ID must never return AttemptFailed.
type AttemptState string

const (
	AttemptUncertain AttemptState = "uncertain"
	AttemptSent      AttemptState = "sent"
	AttemptFailed    AttemptState = "failed"
)
