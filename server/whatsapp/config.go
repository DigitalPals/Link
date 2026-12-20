package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"strings"
	"time"

	"go.mau.fi/whatsmeow/types"
)

const (
	serviceVersion    = "0.2.0"
	defaultDBPath     = "/var/lib/link-whatsapp/session.db"
	defaultSocketPath = "/run/link-whatsapp/control.sock"

	envDBKeyHex = "LINK_WA_KEY_HEX"
	envIDKeyHex = "LINK_WA_ID_KEY_HEX"
	envIDMACHex = "LINK_WA_ID_MAC_HEX"

	testMessageText = "Hi! This is a test message from Link via Whatsmeow on the server."

	testSendMACDomain = "link-whatsapp:send-test:v1:"

	defaultQRTimeout       = 25 * time.Second
	maxQRTimeout           = 90 * time.Second
	defaultQRMinRemaining  = 10 * time.Second
	defaultReceiptWait     = 20 * time.Second
	maxReceiptWait         = 60 * time.Second
	defaultSendTimeout     = 30 * time.Second
	defaultConnectTimeout  = 20 * time.Second
	defaultShutdownTimeout = 10 * time.Second
	maxStdinRecipientBytes = 64
	maxControlBodyBytes    = 512

	qrPNGSize = 512
)

// Fixed process exit codes for CLI commands.
const (
	exitOK               = 0
	exitError            = 1 // Operational, transport, daemon unreachable, or uncertain send error
	exitUsage            = 2 // Invalid flags, unexpected positional arguments, or invalid stdin E.164
	exitStateConflict    = 3 // Wrong service state (already_paired, not_ready, account_mismatch, recipient_not_on_whatsapp)
	exitDuplicateBlocked = 4 // Prior test send is in_flight, uncertain, or already recorded
	exitReceiptTimeout   = 5 // Message was server-acked (sent), but no delivery/read receipt arrived within wait window
)

// ServiceState is the fixed, private state reported by status.
type ServiceState string

const (
	StateUnpaired        ServiceState = "unpaired"
	StatePairing         ServiceState = "pairing"
	StateConnecting      ServiceState = "connecting"
	StateReady           ServiceState = "ready"
	StateDisconnected    ServiceState = "disconnected"
	StateAccountMismatch ServiceState = "account_mismatch"
	StateLoggedOut       ServiceState = "logged_out"
	StateBlocked         ServiceState = "blocked"
)

// TestSendState is the fixed state of a single test-send attempt.
type TestSendState string

const (
	TestSendNone      TestSendState = "none"
	TestSendInFlight  TestSendState = "in_flight"
	TestSendSent      TestSendState = "sent"
	TestSendDelivered TestSendState = "delivered"
	TestSendRead      TestSendState = "read"
	TestSendUncertain TestSendState = "uncertain"
)

// ErrorCode is the closed set of sanitized, non-leaky error codes.
type ErrorCode string

const (
	ErrCodeInvalidConfig      ErrorCode = "invalid_config"
	ErrCodeInvalidPermissions ErrorCode = "invalid_permissions"
	ErrCodeDatabase           ErrorCode = "database_error"
	ErrCodeSocket             ErrorCode = "socket_error"
	ErrCodeUnauthorized       ErrorCode = "unauthorized"
	ErrCodeInvalidRequest     ErrorCode = "invalid_request"
	ErrCodeInvalidRecipient   ErrorCode = "invalid_recipient"
	ErrCodeNotReady           ErrorCode = "not_ready"
	ErrCodeAlreadyPaired      ErrorCode = "already_paired"
	ErrCodeAccountMismatch    ErrorCode = "account_mismatch"
	ErrCodeQRUnavailable      ErrorCode = "qr_unavailable"
	ErrCodeRecipientNotFound  ErrorCode = "recipient_not_on_whatsapp"
	ErrCodeDuplicateBlocked   ErrorCode = "duplicate_blocked"
	ErrCodeSendUncertain      ErrorCode = "send_uncertain"
	ErrCodeInternal           ErrorCode = "internal_error"
)

// apiError carries only a fixed error code and HTTP status; it never wraps raw
// upstream errors or PII.
type apiError struct {
	HTTPStatus int
	Code       ErrorCode
}

func (e *apiError) Error() string {
	return string(e.Code)
}

func newAPIError(status int, code ErrorCode) *apiError {
	return &apiError{HTTPStatus: status, Code: code}
}

func asAPIError(err error) (*apiError, bool) {
	var ae *apiError
	if errors.As(err, &ae) {
		return ae, true
	}
	return nil, false
}

// secretConfig holds validated key material parsed from environment variables.
type secretConfig struct {
	dbKeyHex string // normalized 64 lowercase hex chars (32 bytes)
	identity accountIdentity
}

// accountIdentity verifies a WhatsApp account JID against an HMAC-SHA256 MAC
// without ever storing or printing the expected phone number.
type accountIdentity struct {
	key []byte // 32 bytes decoded from LINK_WA_ID_KEY_HEX
	mac []byte // 32 bytes decoded from LINK_WA_ID_MAC_HEX
}

func loadSecretConfigFromEnv() (secretConfig, error) {
	dbHex := os.Getenv(envDBKeyHex)
	idKeyHex := os.Getenv(envIDKeyHex)
	idMACHex := os.Getenv(envIDMACHex)

	// Prevent inheritance by child processes. Linux can retain the original
	// environment in /proc for root and this dedicated service user.
	_ = os.Unsetenv(envDBKeyHex)
	_ = os.Unsetenv(envIDKeyHex)
	_ = os.Unsetenv(envIDMACHex)

	return parseSecretConfig(dbHex, idKeyHex, idMACHex)
}

func parseSecretConfig(dbKeyHex, idKeyHex, idMACHex string) (secretConfig, error) {
	dbKey, err := decodeHex32NonZero(dbKeyHex)
	if err != nil {
		return secretConfig{}, newAPIError(500, ErrCodeInvalidConfig)
	}
	idKey, err := decodeHex32NonZero(idKeyHex)
	if err != nil {
		return secretConfig{}, newAPIError(500, ErrCodeInvalidConfig)
	}
	idMAC, err := decodeHex32NonZero(idMACHex)
	if err != nil {
		return secretConfig{}, newAPIError(500, ErrCodeInvalidConfig)
	}
	// Require independent keys for DB encryption and account identity HMAC.
	if bytes.Equal(dbKey, idKey) || bytes.Equal(dbKey, idMAC) || bytes.Equal(idKey, idMAC) {
		return secretConfig{}, newAPIError(500, ErrCodeInvalidConfig)
	}
	return secretConfig{
		dbKeyHex: hex.EncodeToString(dbKey),
		identity: accountIdentity{
			key: idKey,
			mac: idMAC,
		},
	}, nil
}

func decodeHex32NonZero(s string) ([]byte, error) {
	if len(s) != 64 {
		return nil, errors.New("invalid hex length")
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		isHex := (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
		if !isHex {
			return nil, errors.New("invalid hex character")
		}
	}
	raw, err := hex.DecodeString(s)
	if err != nil || len(raw) != 32 {
		return nil, errors.New("invalid hex decode")
	}
	var zeros [32]byte
	if bytes.Equal(raw, zeros[:]) {
		return nil, errors.New("zero key rejected")
	}
	return raw, nil
}

// MatchesDigits checks HMAC-SHA256(key, asciiDigits) == expectedMAC.
func (id accountIdentity) MatchesDigits(digits string) bool {
	if len(id.key) != 32 || len(id.mac) != 32 {
		return false
	}
	if !isCanonicalDigits(digits) {
		return false
	}
	mac := hmac.New(sha256.New, id.key)
	_, _ = mac.Write([]byte(digits))
	return hmac.Equal(mac.Sum(nil), id.mac)
}

// MatchesJID verifies that jid is a direct WhatsApp phone-number user (or
// companion AD-JID) on DefaultUserServer whose numeric user matches expectedMAC.
func (id accountIdentity) MatchesJID(jid types.JID) bool {
	if jid.IsEmpty() {
		return false
	}
	if jid.Server != types.DefaultUserServer {
		return false
	}
	if jid.RawAgent != 0 || jid.Integrator != 0 {
		return false
	}
	return id.MatchesDigits(jid.User)
}

// RecipientMAC computes a domain-separated HMAC-SHA256 over canonical digits
// for durable duplicate-send tracking without storing plaintext phone numbers.
func (id accountIdentity) RecipientMAC(digits string) []byte {
	mac := hmac.New(sha256.New, id.key)
	_, _ = mac.Write([]byte(testSendMACDomain))
	_, _ = mac.Write([]byte(digits))
	return mac.Sum(nil)
}

// parseE164 validates a canonical international E.164 phone number (+ followed
// by 7..15 ASCII digits, first digit 1..9) and returns the ASCII digits without +.
func parseE164(raw string) (string, bool) {
	if len(raw) < 8 || len(raw) > 16 || raw[0] != '+' {
		return "", false
	}
	digits := raw[1:]
	if !isCanonicalDigits(digits) {
		return "", false
	}
	return digits, true
}

func isCanonicalDigits(s string) bool {
	if len(s) < 7 || len(s) > 15 {
		return false
	}
	if s[0] < '1' || s[0] > '9' {
		return false
	}
	for i := 1; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// readSingleE164Line reads strictly one E.164 line from r (allowing at most
// one trailing \n or \r\n) and returns the canonical "+digits" string and digits.
// Never echoes input on error.
func readSingleE164Line(r io.Reader) (string, string, error) {
	buf, err := io.ReadAll(io.LimitReader(r, maxStdinRecipientBytes+1))
	if err != nil {
		return "", "", newAPIError(400, ErrCodeInvalidRecipient)
	}
	if len(buf) == 0 || len(buf) > maxStdinRecipientBytes {
		return "", "", newAPIError(400, ErrCodeInvalidRecipient)
	}
	line := string(buf)
	if strings.HasSuffix(line, "\r\n") {
		line = line[:len(line)-2]
	} else if strings.HasSuffix(line, "\n") {
		line = line[:len(line)-1]
	}
	if strings.ContainsAny(line, "\r\n") {
		return "", "", newAPIError(400, ErrCodeInvalidRecipient)
	}
	digits, ok := parseE164(line)
	if !ok {
		return "", "", newAPIError(400, ErrCodeInvalidRecipient)
	}
	target := types.NewJID(digits, types.DefaultUserServer)
	if target.IsBot() {
		return "", "", newAPIError(400, ErrCodeInvalidRecipient)
	}
	return line, digits, nil
}
