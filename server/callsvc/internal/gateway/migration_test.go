package gateway

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/csv"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const legacyDir = "testdata/0.8.0/"

// legacyTarget is the Link of the 0.8.0 files: the shared fixture pin at the
// production address.
func legacyTarget(t *testing.T) c.Invitation {
	t.Helper()
	raw, err := os.ReadFile("../../../../gateway/contract/fixtures/invitation.json")
	if err != nil {
		t.Fatal(err)
	}
	i, err := c.Decode[c.Invitation](bytes.TrimSuffix(raw, []byte("\n")))
	if err != nil {
		t.Fatal(err)
	}
	return c.Invitation{Version: 1, Host: "10.42.0.66", Port: 9443, Pin: i.Pin}
}

// installLegacy copies a 0.8.0 file into a private directory, as on Link.
func installLegacy(t *testing.T, dir *os.File, from, to string) string {
	t.Helper()
	raw, err := os.ReadFile(legacyDir + from)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir.Name(), to)
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

// Every 0.8.0 pairing reads as before, and its expected state follows from
// what it holds. The device API's state for each row is checked against the
// running service with the backend.
func TestLegacyPairings(t *testing.T) {
	f, err := os.Open(legacyDir + "migration.csv")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	rows, err := csv.NewReader(f).ReadAll()
	if err != nil || len(rows) < 2 {
		t.Fatal("no migration vectors")
	}
	claim := sharedClaim(t)
	for _, row := range rows[1:] {
		t.Run(row[0], func(t *testing.T) {
			saved, err := load(installLegacy(t, directory(t), row[0], "pairing.json"), legacyTarget(t))
			if (err == nil) != (row[1] == "yes") {
				t.Fatalf("load: %v", err)
			}
			state := "unavailable"
			switch {
			case err != nil:
			case saved == (record{}):
				state = "empty"
			case saved.Supervised:
				state = "legacy_trial"
			default:
				state = "paired"
			}
			onOff := map[bool]string{true: "on", false: "off"}
			account := map[bool]string{true: "kept", false: "none"}[saved.Account != ""]
			if state != row[2] || onOff[saved.Enabled.Calls] != row[3] || onOff[saved.Enabled.SMS] != row[4] || account != row[5] {
				t.Fatalf("got %s %s %s %s", state, onOff[saved.Enabled.Calls], onOff[saved.Enabled.SMS], account)
			}
			if state == "paired" || state == "legacy_trial" {
				if saved.Credential != digest(claim.Credential) || saved.Binding != digest(claim.Binding) {
					t.Fatal("the pairing does not belong to the shared claim")
				}
			}
		})
	}
}

// The 0.8.0 text journal of that pairing opens unchanged, under the name
// the pairing's scope gives it.
func TestLegacyJournal(t *testing.T) {
	claim := sharedClaim(t)
	credential, binding := digest(claim.Credential), digest(claim.Binding)
	scope := sha256.Sum256(append(credential[:], binding[:]...))
	name := "sms-" + hex.EncodeToString(scope[:]) + ".json"
	dir := directory(t)
	j := &journal{credential: credential, binding: binding}
	j.path = installLegacy(t, dir, name, name)
	if j.path != journalPath(dir, credential, binding) {
		t.Fatal("journal name changed")
	}
	before, _ := os.ReadFile(j.path)
	if !j.load(dir) || len(j.book.Incoming) != 1 || len(j.book.Outgoing) != 1 {
		t.Fatal("0.8.0 journal not read")
	}
	for _, a := range j.book.Outgoing {
		if !a.Released || len(a.Result) == 0 {
			t.Fatal("sent text lost its result")
		}
	}
	if after, _ := os.ReadFile(j.path); !bytes.Equal(before, after) {
		t.Fatal("reading the journal changed it")
	}
	// Another pairing never reads it.
	other := &journal{credential: binding, binding: credential, path: j.path}
	if other.load(dir) {
		t.Fatal("journal accepted for another pairing")
	}
}

func sharedClaim(t *testing.T) c.Claim {
	t.Helper()
	raw, err := os.ReadFile("../../../../gateway/contract/fixtures/claim.json")
	if err != nil {
		t.Fatal(err)
	}
	claim, err := c.Decode[c.Claim](bytes.TrimSuffix(raw, []byte("\n")))
	if err != nil {
		t.Fatal(err)
	}
	return claim
}

// Each startup check in load/open reports why it failed while still matching
// errUnavailable and never printing credentials, accounts or pins.
func TestStartupErrorsNameFailedCheck(t *testing.T) {
	target := legacyTarget(t)
	checkErr := func(t *testing.T, err error, want string, secrets ...string) {
		t.Helper()
		if !errors.Is(err, errUnavailable) {
			t.Fatalf("got %v, want errors.Is(errUnavailable)", err)
		}
		if !strings.Contains(err.Error(), want) {
			t.Fatalf("got %q, want substring %q", err.Error(), want)
		}
		for _, s := range secrets {
			if s != "" && strings.Contains(err.Error(), s) {
				t.Fatalf("error %q leaked secret %q", err.Error(), s)
			}
		}
	}

	t.Run("other_server", func(t *testing.T) {
		_, err := load(installLegacy(t, directory(t), "other-server.json", "pairing.json"), target)
		checkErr(t, err, "server identity does not match", string(target.Pin))
	})
	t.Run("non_canonical_json", func(t *testing.T) {
		p := installLegacy(t, directory(t), "paired-voice.json", "pairing.json")
		raw, _ := os.ReadFile(p)
		_ = os.WriteFile(p, append(raw, '\n'), 0o600)
		_, err := load(p, target)
		checkErr(t, err, "not canonical JSON")
	})
	t.Run("invalid_json", func(t *testing.T) {
		p := filepath.Join(directory(t).Name(), "pairing.json")
		_ = os.WriteFile(p, []byte("{bad"), 0o600)
		_, err := load(p, target)
		checkErr(t, err, "not valid JSON")
	})
	t.Run("invalid_voice_account", func(t *testing.T) {
		claim := sharedClaim(t)
		rec := record{
			Server:     identity(target),
			Credential: digest(claim.Credential),
			Binding:    digest(claim.Binding),
			Account:    "not-a-pixel-account",
			Password:   "bad",
		}
		raw, _ := json.Marshal(rec)
		p := filepath.Join(directory(t).Name(), "pairing.json")
		_ = os.WriteFile(p, raw, 0o600)
		_, err := load(p, target)
		checkErr(t, err, "invalid SIP account or password", rec.Account, rec.Password)
	})
	t.Run("expired_cert", func(t *testing.T) {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		leaf := &x509.Certificate{
			SerialNumber: big.NewInt(2),
			Subject:      pkix.Name{CommonName: "Link Gateway"},
			NotBefore:    time.Now().Add(-2 * time.Hour),
			NotAfter:     time.Now().Add(-time.Hour),
			IPAddresses:  []net.IP{net.ParseIP(host)},
		}
		der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
		if err != nil {
			t.Fatal(err)
		}
		_, err = open(directory(t), host, 9443, tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil)
		checkErr(t, err, "link.crt has expired")
	})
}
