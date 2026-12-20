package contract

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"errors"
)

// ---------------------------------------------------------------------------
// Push key and the encrypted caller of a call.incoming push

// PushKeyBytes is the size of a device's push key: an AES-256 key.
const PushKeyBytes = 32

// PushKeyLength is the length of a push key in JSON: base64url without
// padding of PushKeyBytes random bytes (43 characters).
var PushKeyLength = base64.RawURLEncoding.EncodedLen(PushKeyBytes)

// NewPushKey returns a fresh per-device push key. The server returns it to
// the device once (enrollment, or a rotate with push_key) and keeps it, in
// clear, in its state: it needs the key itself to encrypt the caller's number
// for that device. It is never logged and never part of a view.
func NewPushKey() string {
	b := make([]byte, PushKeyBytes)
	mustRandom(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// ValidPushKeyFormat reports whether s has the push key format.
func ValidPushKeyFormat(s string) bool {
	_, err := decodePushKey(s)
	return err == nil
}

func decodePushKey(s string) ([]byte, error) {
	if len(s) != PushKeyLength || !isBase64URL(s) {
		return nil, errors.New("caller: malformed push key")
	}
	k, err := base64.RawURLEncoding.Strict().DecodeString(s)
	if err != nil || len(k) != PushKeyBytes {
		return nil, errors.New("caller: malformed push key")
	}
	return k, nil
}

// The encrypted caller ("caller" in a call.incoming push) is, exactly:
//
//	plaintext = the remote number (RemoteParty.Number, ASCII, e.g.
//	            "+31612345678") left-aligned and padded with 0x00 to
//	            CallerPlaintextBytes; no number (withheld, unavailable):
//	            CallerPlaintextBytes x 0x00
//	nonce     = CallerNonceBytes random bytes
//	AEAD      = AES-256-GCM with the device's push key, 16-byte tag
//	AD        = CallerADPrefix + call_id (ASCII)
//	caller    = base64url without padding of nonce || ciphertext || tag
//	            (CallerBytes = 44 bytes, CallerLength = 59 characters)
//
// The phone decrypts it in its push handler without any network request and
// takes the bytes before the first 0x00 as the number; an empty number means
// withheld or unavailable. Binding the call id as associated data means a
// caller cannot be replayed into another call's push.
const (
	CallerPlaintextBytes = 16
	CallerNonceBytes     = 12
	callerTagBytes       = 16
	// CallerBytes is the decoded size of "caller".
	CallerBytes = CallerNonceBytes + CallerPlaintextBytes + callerTagBytes
	// CallerADPrefix starts the associated data; the call id follows.
	CallerADPrefix = "link-caller-v1:"
)

// CallerLength is the length of "caller" in a push: 59 characters.
var CallerLength = base64.RawURLEncoding.EncodedLen(CallerBytes)

// EncryptCaller encrypts number for the device with pushKey, bound to the
// call id, with a fresh random nonce. number is "" when the network gave no
// number.
func EncryptCaller(pushKey string, id CallID, number string) (string, error) {
	nonce := make([]byte, CallerNonceBytes)
	mustRandom(nonce)
	return encryptCallerWithNonce(pushKey, id, number, nonce)
}

// encryptCallerWithNonce is EncryptCaller with a given nonce, for the test
// vectors. Never reuse a nonce with the same key outside tests.
func encryptCallerWithNonce(pushKey string, id CallID, number string, nonce []byte) (string, error) {
	key, err := decodePushKey(pushKey)
	if err != nil {
		return "", err
	}
	if len(number) > CallerPlaintextBytes {
		return "", errors.New("caller: number longer than 16 bytes")
	}
	for i := 0; i < len(number); i++ {
		if number[i] < 0x20 || number[i] > 0x7e {
			return "", errors.New("caller: number is not printable ASCII")
		}
	}
	if len(nonce) != CallerNonceBytes {
		return "", errors.New("caller: nonce must be 12 bytes")
	}
	aead, err := callerAEAD(key)
	if err != nil {
		return "", err
	}
	plain := make([]byte, CallerPlaintextBytes)
	copy(plain, number)
	out := make([]byte, 0, CallerBytes)
	out = append(out, nonce...)
	out = aead.Seal(out, nonce, plain, []byte(CallerADPrefix+string(id)))
	return base64.RawURLEncoding.EncodeToString(out), nil
}

// DecryptCaller is the phones' side of EncryptCaller (the Kotlin and Swift
// ports must behave the same, see testdata/push_caller.json). It returns the
// number, "" for a withheld or unavailable caller, or an error when the
// caller does not decrypt with this key for this call.
func DecryptCaller(pushKey string, id CallID, caller string) (string, error) {
	key, err := decodePushKey(pushKey)
	if err != nil {
		return "", err
	}
	raw, err := decodeCaller(caller)
	if err != nil {
		return "", err
	}
	aead, err := callerAEAD(key)
	if err != nil {
		return "", err
	}
	plain, err := aead.Open(nil, raw[:CallerNonceBytes], raw[CallerNonceBytes:], []byte(CallerADPrefix+string(id)))
	if err != nil {
		return "", errors.New("caller: does not decrypt for this key and call")
	}
	n := bytes.IndexByte(plain, 0)
	if n < 0 {
		n = len(plain)
	}
	return string(plain[:n]), nil
}

// validCallerFormat is the shape check PushMessage.Validate applies: base64url
// without padding that decodes to exactly CallerBytes.
func validCallerFormat(caller string) bool {
	_, err := decodeCaller(caller)
	return err == nil
}

func decodeCaller(caller string) ([]byte, error) {
	if len(caller) != CallerLength || !isBase64URL(caller) {
		return nil, errors.New("caller: malformed")
	}
	raw, err := base64.RawURLEncoding.Strict().DecodeString(caller)
	if err != nil || len(raw) != CallerBytes {
		return nil, errors.New("caller: malformed")
	}
	return raw, nil
}

func callerAEAD(key []byte) (cipher.AEAD, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}
