package sms

import (
	"errors"
	"fmt"
	"testing"
)

func TestProviderErrorHelpers(t *testing.T) {
	if KindOf(nil) != "" {
		t.Fatalf("KindOf(nil) = %q", KindOf(nil))
	}
	if KindOf(errors.New("plain")) != ErrKindTransient {
		t.Fatalf("KindOf(plain) = %q", KindOf(errors.New("plain")))
	}
	if IsAmbiguous(nil) || IsAmbiguous(errors.New("plain")) {
		t.Fatal("non-provider error reported ambiguous")
	}
	if ProviderIDFrom(nil) != "" || ProviderIDFrom(errors.New("plain")) != "" {
		t.Fatal("non-provider error reported provider ID")
	}

	base := errors.New("underlying")
	pe := &ProviderError{
		Kind:       ErrKindTimeout,
		Ambiguous:  true,
		ProviderID: "attempt-1",
		Message:    "lost ack",
		Err:        base,
	}
	wrapped := fmt.Errorf("wrap: %w", pe)

	if KindOf(wrapped) != ErrKindTimeout {
		t.Fatalf("KindOf = %q", KindOf(wrapped))
	}
	if !IsAmbiguous(wrapped) {
		t.Fatal("expected ambiguous")
	}
	if ProviderIDFrom(wrapped) != "attempt-1" {
		t.Fatalf("ProviderIDFrom = %q", ProviderIDFrom(wrapped))
	}
	if !errors.Is(wrapped, base) {
		t.Fatal("Unwrap lost underlying error")
	}
	if pe.Error() != "sms timeout: lost ack" {
		t.Fatalf("Error() = %q", pe.Error())
	}
	bare := &ProviderError{Kind: ErrKindDisabled}
	if bare.Error() != "sms disabled" {
		t.Fatalf("bare Error() = %q", bare.Error())
	}
}
