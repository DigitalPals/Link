package contract

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"flag"
	"os"
	"strings"
	"testing"
)

// pushCallerVectorsFile holds the encrypted-caller test vectors. The Kotlin
// and Swift apps decrypt every vector and must refuse every failure, so all
// three implementations of the format are checked against one file. Keys and
// nonces are base64url without padding; keys and nonces are fixed test values
// that must never be used for real.
//
// The file is generated from pushCallerTable by
//
//	go test ./contract -run TestPushCallerVectors -update-push-caller
//
// and TestPushCallerVectors fails when it differs from what the table gives.
const pushCallerVectorsFile = "testdata/push_caller.json"

var updatePushCaller = flag.Bool("update-push-caller", false, "rewrite "+pushCallerVectorsFile)

type pushCallerVector struct {
	Key    string `json:"key"`
	CallID CallID `json:"call_id"`
	Nonce  string `json:"nonce"`
	Number string `json:"number"`
	Caller string `json:"caller"`
}

type pushCallerFailure struct {
	Key    string `json:"key"`
	CallID CallID `json:"call_id"`
	Caller string `json:"caller"`
	Why    string `json:"why"`
}

type pushCallerFile struct {
	Vectors  []pushCallerVector  `json:"vectors"`
	Failures []pushCallerFailure `json:"failures"`
}

// testPushKeyA is also the push_key of api/fixtures/enroll_response.json, so
// the app can decrypt the caller of push_apns_incoming.json and
// push_fcm_incoming.json with the enrolled key (vector 0).
var (
	testPushKeyA = testBytesB64(0x00, PushKeyBytes)
	testPushKeyB = testBytesB64(0x20, PushKeyBytes)
	testCall2    = CallID("7d9e0f1a-2b3c-4d5e-8f60-718293a4b5c6")
)

func testBytesB64(start byte, n int) string {
	b := make([]byte, n)
	for i := range b {
		b[i] = start + byte(i)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

// pushCallerTable is the source of the vectors: key, call, nonce and number.
var pushCallerTable = []pushCallerVector{
	{Key: testPushKeyA, CallID: testCall, Nonce: testBytesB64(0x40, CallerNonceBytes), Number: "+31612345678"},
	{Key: testPushKeyA, CallID: testCall, Nonce: testBytesB64(0x50, CallerNonceBytes), Number: ""},
	{Key: testPushKeyB, CallID: testCall2, Nonce: testBytesB64(0x60, CallerNonceBytes), Number: "+31201234567"},
	{Key: testPushKeyB, CallID: testCall2, Nonce: testBytesB64(0x70, CallerNonceBytes), Number: "+4930123456"},
	{Key: testPushKeyA, CallID: testCall2, Nonce: testBytesB64(0x80, CallerNonceBytes), Number: "+123456789012345"}, // 16 bytes: no padding
}

func buildPushCallerFile(t *testing.T) pushCallerFile {
	t.Helper()
	var f pushCallerFile
	for _, v := range pushCallerTable {
		nonce, err := base64.RawURLEncoding.DecodeString(v.Nonce)
		if err != nil {
			t.Fatal(err)
		}
		v.Caller, err = encryptCallerWithNonce(v.Key, v.CallID, v.Number, nonce)
		if err != nil {
			t.Fatalf("%q: %v", v.Number, err)
		}
		f.Vectors = append(f.Vectors, v)
	}
	v0 := f.Vectors[0]
	raw, _ := base64.RawURLEncoding.DecodeString(v0.Caller)
	mutated := func(i int) string {
		b := bytes.Clone(raw)
		b[i] ^= 0x01
		return base64.RawURLEncoding.EncodeToString(b)
	}
	f.Failures = []pushCallerFailure{
		{Key: v0.Key, CallID: testCall2, Caller: v0.Caller, Why: "wrong_call_id"},
		{Key: testPushKeyB, CallID: v0.CallID, Caller: v0.Caller, Why: "wrong_key"},
		{Key: v0.Key, CallID: v0.CallID, Caller: mutated(len(raw) - 1), Why: "flipped_tag_byte"},
		{Key: v0.Key, CallID: v0.CallID, Caller: mutated(CallerNonceBytes), Why: "flipped_ciphertext_byte"},
		{Key: v0.Key, CallID: v0.CallID, Caller: mutated(0), Why: "flipped_nonce_byte"},
		{Key: v0.Key, CallID: v0.CallID, Caller: base64.RawURLEncoding.EncodeToString(raw[:len(raw)-1]), Why: "too_short"},
		{Key: v0.Key, CallID: v0.CallID, Caller: base64.RawURLEncoding.EncodeToString(append(bytes.Clone(raw), 0)), Why: "too_long"},
		{Key: v0.Key, CallID: v0.CallID, Caller: base64.URLEncoding.EncodeToString(raw), Why: "padded"},
		{Key: v0.Key, CallID: v0.CallID, Caller: "+/" + v0.Caller[2:], Why: "not_base64url"},
	}
	return f
}

func TestPushCallerVectors(t *testing.T) {
	want := buildPushCallerFile(t)
	enc, err := json.MarshalIndent(want, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	enc = append(enc, '\n')
	if *updatePushCaller {
		if err := os.WriteFile(pushCallerVectorsFile, enc, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	got, err := os.ReadFile(pushCallerVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, enc) {
		t.Fatalf("%s is out of date: run go test ./contract -run TestPushCallerVectors -update-push-caller", pushCallerVectorsFile)
	}

	var f pushCallerFile
	dec := json.NewDecoder(bytes.NewReader(got))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&f); err != nil {
		t.Fatal(err)
	}
	for _, v := range f.Vectors {
		if !ValidPushKeyFormat(v.Key) {
			t.Errorf("vector key %q has not the push key format", v.Key)
		}
		if len(v.Caller) != CallerLength || !validCallerFormat(v.Caller) {
			t.Errorf("vector caller %q has not the caller format", v.Caller)
		}
		n, err := DecryptCaller(v.Key, v.CallID, v.Caller)
		if err != nil || n != v.Number {
			t.Errorf("DecryptCaller(vector %q) = %q, %v", v.Number, n, err)
		}
		m := NewIncomingPush(v.CallID, testNow.Add(RingTimeout), testNow)
		m.Caller = v.Caller
		if err := m.Validate(); err != nil {
			t.Errorf("push with vector caller invalid: %v", err)
		}
	}
	whys := map[string]bool{}
	for _, x := range f.Failures {
		whys[x.Why] = true
		if n, err := DecryptCaller(x.Key, x.CallID, x.Caller); err == nil {
			t.Errorf("failure %s decrypted to %q", x.Why, n)
		}
	}
	for _, why := range []string{"wrong_call_id", "wrong_key", "flipped_tag_byte", "too_short", "too_long", "not_base64url"} {
		if !whys[why] {
			t.Errorf("no failure %q", why)
		}
	}
}

func TestEncryptCallerRoundTripAndFreshNonce(t *testing.T) {
	key := NewPushKey()
	if len(key) != PushKeyLength || PushKeyLength != 43 || !ValidPushKeyFormat(key) {
		t.Fatalf("push key %d chars", len(key))
	}
	if NewPushKey() == key {
		t.Fatal("push keys repeat")
	}
	for _, n := range []string{"+31612345678", "", "+123456789012345", "1233"} {
		a, err := EncryptCaller(key, testCall, n)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := EncryptCaller(key, testCall, n)
		if a == b {
			t.Errorf("%q: two encryptions are equal (nonce reused)", n)
		}
		if len(a) != CallerLength || CallerLength != 59 || CallerBytes != 44 {
			t.Errorf("caller %d chars", len(a))
		}
		if strings.Contains(a, n) && n != "" {
			t.Errorf("caller contains the number")
		}
		got, err := DecryptCaller(key, testCall, a)
		if err != nil || got != n {
			t.Errorf("DecryptCaller = %q, %v; want %q", got, err, n)
		}
		if _, err := DecryptCaller(key, testCall2, a); err == nil {
			t.Error("caller decrypts for another call")
		}
	}
}

func TestEncryptCallerRefuses(t *testing.T) {
	key := NewPushKey()
	for name, n := range map[string]string{
		"17 bytes":  "+1234567890123456",
		"nul":       "+3161234\x005678",
		"control":   "+3161234\n5678",
		"del":       "+3161234\x7f5678",
		"non-ascii": "+31６12345678",
	} {
		if _, err := EncryptCaller(key, testCall, n); err == nil {
			t.Errorf("%s: encrypted", name)
		} else if strings.Contains(err.Error(), "1234") {
			t.Errorf("%s: error mentions the number: %v", name, err)
		}
	}
	for _, bad := range []string{"", "short", strings.Repeat("A", 44), strings.Repeat("A", 42) + "+"} {
		if _, err := EncryptCaller(bad, testCall, "+31612345678"); err == nil {
			t.Errorf("key %q accepted", bad)
		}
		if ValidPushKeyFormat(bad) {
			t.Errorf("ValidPushKeyFormat(%q)", bad)
		}
	}
}
