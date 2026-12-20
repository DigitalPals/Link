package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"os"
	"strings"
	"testing"

	"go.mau.fi/whatsmeow/types"
)

func randomHex32(t *testing.T) string {
	t.Helper()
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	return hex.EncodeToString(b[:])
}

func computeIdentityMAC(t *testing.T, idKeyHex, digits string) string {
	t.Helper()
	key, err := hex.DecodeString(idKeyHex)
	if err != nil {
		t.Fatalf("decode idKeyHex: %v", err)
	}
	mac := hmac.New(sha256.New, key)
	_, _ = mac.Write([]byte(digits))
	return hex.EncodeToString(mac.Sum(nil))
}

func testSecretFixture(t *testing.T, primaryDigits string) (dbKeyHex, idKeyHex, idMACHex string, cfg secretConfig) {
	t.Helper()
	dbKeyHex = randomHex32(t)
	idKeyHex = randomHex32(t)
	idMACHex = computeIdentityMAC(t, idKeyHex, primaryDigits)
	var err error
	cfg, err = parseSecretConfig(dbKeyHex, idKeyHex, idMACHex)
	if err != nil {
		t.Fatalf("parseSecretConfig: %v", err)
	}
	return dbKeyHex, idKeyHex, idMACHex, cfg
}

func TestParseSecretConfig(t *testing.T) {
	dbKey := randomHex32(t)
	idKey := randomHex32(t)
	idMAC := computeIdentityMAC(t, idKey, "31612345678")
	zeros := strings.Repeat("00", 32)

	cfg, err := parseSecretConfig(strings.ToUpper(dbKey), strings.ToUpper(idKey), strings.ToUpper(idMAC))
	if err != nil {
		t.Fatalf("valid uppercase hex rejected: %v", err)
	}
	if cfg.dbKeyHex != dbKey {
		t.Fatalf("expected normalized lowercase dbKeyHex")
	}

	cases := []struct {
		name  string
		db    string
		idKey string
		idMAC string
	}{
		{"empty_db", "", idKey, idMAC},
		{"short_db", dbKey[:62], idKey, idMAC},
		{"long_db", dbKey + "aa", idKey, idMAC},
		{"non_hex_db", strings.Repeat("z", 64), idKey, idMAC},
		{"whitespace_db", " " + dbKey[:63], idKey, idMAC},
		{"zero_db", zeros, idKey, idMAC},
		{"zero_id_key", dbKey, zeros, idMAC},
		{"zero_id_mac", dbKey, idKey, zeros},
		{"reused_db_and_id_key", dbKey, dbKey, idMAC},
		{"reused_db_and_mac", dbKey, idKey, dbKey},
		{"reused_id_key_and_mac", dbKey, idKey, idKey},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := parseSecretConfig(tc.db, tc.idKey, tc.idMAC)
			if err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
			if err.Error() != string(ErrCodeInvalidConfig) {
				t.Fatalf("unexpected error string %q", err.Error())
			}
		})
	}
}

func TestLoadSecretConfigFromEnvScrubsValues(t *testing.T) {
	dbKey := randomHex32(t)
	idKey := randomHex32(t)
	idMAC := computeIdentityMAC(t, idKey, "31612345678")

	t.Setenv(envDBKeyHex, dbKey)
	t.Setenv(envIDKeyHex, idKey)
	t.Setenv(envIDMACHex, idMAC)

	cfg, err := loadSecretConfigFromEnv()
	if err != nil {
		t.Fatalf("loadSecretConfigFromEnv: %v", err)
	}
	if !cfg.identity.MatchesDigits("31612345678") {
		t.Fatal("expected identity to match primary digits")
	}
	for _, k := range []string{envDBKeyHex, envIDKeyHex, envIDMACHex} {
		if v := os.Getenv(k); v != "" {
			t.Fatalf("env %s was not scrubbed", k)
		}
	}

	// Even on invalid input, env vars must be scrubbed and error must not leak values.
	badVal := "not-a-valid-secret-canary-999"
	t.Setenv(envDBKeyHex, badVal)
	t.Setenv(envIDKeyHex, idKey)
	t.Setenv(envIDMACHex, idMAC)
	_, err = loadSecretConfigFromEnv()
	if err == nil {
		t.Fatal("expected error for invalid env")
	}
	if strings.Contains(err.Error(), badVal) || strings.Contains(err.Error(), idKey) {
		t.Fatalf("error leaked secret: %q", err.Error())
	}
	if v := os.Getenv(envDBKeyHex); v != "" {
		t.Fatal("invalid env var was not scrubbed")
	}
}

func TestAccountIdentityMatchesJID(t *testing.T) {
	_, _, _, cfg := testSecretFixture(t, "31612345678")

	if !cfg.identity.MatchesJID(types.NewJID("31612345678", types.DefaultUserServer)) {
		t.Fatal("expected direct user JID to match")
	}
	adJID := types.JID{User: "31612345678", Device: 14, Server: types.DefaultUserServer}
	if !cfg.identity.MatchesJID(adJID) {
		t.Fatal("expected companion AD-JID to match")
	}

	rejects := []types.JID{
		types.EmptyJID,
		types.NewJID("31612345679", types.DefaultUserServer),
		types.NewJID("+31612345678", types.DefaultUserServer),
		types.NewJID("31612345678", types.HiddenUserServer),
		types.NewJID("31612345678", types.GroupServer),
		types.NewJID("31612345678", types.LegacyUserServer),
		types.NewJID("31612345678", types.HostedServer),
		types.NewJID("31612345678", types.BotServer),
		{User: "31612345678", RawAgent: 1, Server: types.DefaultUserServer},
		{User: "31612345678", Integrator: 1, Server: types.DefaultUserServer},
		types.NewJID("", types.DefaultUserServer),
		types.NewJID("031612345678", types.DefaultUserServer),
	}
	for _, jid := range rejects {
		if cfg.identity.MatchesJID(jid) {
			t.Fatalf("expected JID %v to be rejected", jid)
		}
	}
}

func TestReadSingleE164Line(t *testing.T) {
	valid := []struct {
		in     string
		e164   string
		digits string
	}{
		{"+31612345678", "+31612345678", "31612345678"},
		{"+31612345678\n", "+31612345678", "31612345678"},
		{"+31612345678\r\n", "+31612345678", "31612345678"},
		{"+1234567\n", "+1234567", "1234567"},
		{"+123456789012345\n", "+123456789012345", "123456789012345"},
	}
	for _, tc := range valid {
		gotE164, gotDigits, err := readSingleE164Line(strings.NewReader(tc.in))
		if err != nil {
			t.Fatalf("input %q failed: %v", tc.in, err)
		}
		if gotE164 != tc.e164 || gotDigits != tc.digits {
			t.Fatalf("got (%q, %q), want (%q, %q)", gotE164, gotDigits, tc.e164, tc.digits)
		}
	}

	invalid := []string{
		"",
		"\n",
		"31612345678\n",
		"+0612345678\n",
		"+123456\n",
		"+1234567890123456\n",
		" +31612345678\n",
		"+31612345678 \n",
		"+31 612345678\n",
		"+31-612345678\n",
		"+31612345678\n+31600000001\n",
		"+31612345678\n\n",
		"+31612345678@s.whatsapp.net\n",
		"31612345678@g.us\n",
		"123456789@lid\n",
		"+13135550002\n", // Meta AI bot JID
		"+" + strings.Repeat("9", 100),
	}
	for _, bad := range invalid {
		_, _, err := readSingleE164Line(strings.NewReader(bad))
		if err == nil {
			t.Fatalf("expected error for invalid recipient %q", bad)
		}
		if err.Error() != string(ErrCodeInvalidRecipient) {
			t.Fatalf("unexpected error %q for %q", err.Error(), bad)
		}
		if strings.Contains(err.Error(), strings.TrimSpace(bad)) && strings.TrimSpace(bad) != "" {
			t.Fatalf("error echoed raw input: %q", err.Error())
		}
	}
}
