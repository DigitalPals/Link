package tlsutil

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"time"
)

// Material holds the server's TLS certificate and its base64url SHA-256 SPKI pin.
type Material struct {
	Certificate tls.Certificate
	Leaf        *x509.Certificate
	SPKIPin     string
	// Reissued: the certificate didn't name every host, so LoadOrCreate made
	// a new one with the same key (same pin) and kept the old one as
	// tls.crt.previous.
	Reissued bool
	// Unnamed lists hosts the certificate doesn't name and LoadOrCreate
	// couldn't add (the key isn't one Link can sign with). The phones
	// check only the pin, so it is served as it is.
	Unnamed []string
}

// previousCert is where a re-issue keeps the certificate it replaced.
const previousCert = "tls.crt.previous"

// LoadOrCreate loads tls.crt and tls.key from dir, or generates a fresh ECDSA
// P-256 self-signed certificate on first start so the SPKI pin stays stable
// across restarts. When the certificate doesn't name one of extraHosts (the
// server's addresses, such as a Tailscale address added later), it is
// re-issued with the same key, so the pin doesn't change, naming its old
// hosts and the new ones; the old certificate is kept as tls.crt.previous.
// The key is never replaced.
func LoadOrCreate(dir string, extraHosts []string) (*Material, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("tls state dir: %w", err)
	}
	certPath := filepath.Join(dir, "tls.crt")
	keyPath := filepath.Join(dir, "tls.key")

	_, certErr := os.Stat(certPath)
	_, keyErr := os.Stat(keyPath)
	if certErr == nil && keyErr == nil {
		m, err := loadPair(certPath, keyPath)
		if err != nil {
			return nil, err
		}
		return addHosts(dir, certPath, keyPath, m, extraHosts)
	}
	if certErr != nil && !errors.Is(certErr, os.ErrNotExist) {
		return nil, certErr
	}
	if keyErr != nil && !errors.Is(keyErr, os.ErrNotExist) {
		return nil, keyErr
	}
	// Never regenerate a new key when a certificate already exists without its
	// private key: changing the key silently breaks every enrolled device's pin.
	if certErr == nil && errors.Is(keyErr, os.ErrNotExist) {
		return nil, fmt.Errorf("tls key %s is missing while certificate %s exists; restore the key or remove both files to re-enroll devices", keyPath, certPath)
	}
	// If tls.key still exists but tls.crt is missing, reuse the existing key so
	// the SPKI pin remains unchanged.
	var existingKey *ecdsa.PrivateKey
	if keyErr == nil && errors.Is(certErr, os.ErrNotExist) {
		var err error
		existingKey, err = loadECPrivateKey(keyPath)
		if err != nil {
			return nil, fmt.Errorf("load existing tls key %s: %w", keyPath, err)
		}
	}

	return createPair(dir, certPath, keyPath, extraHosts, existingKey)
}

func loadECPrivateKey(keyPath string) (*ecdsa.PrivateKey, error) {
	raw, err := os.ReadFile(keyPath)
	if err != nil {
		return nil, err
	}
	block, _ := pem.Decode(raw)
	if block == nil {
		return nil, errors.New("no PEM block found")
	}
	if k, err := x509.ParseECPrivateKey(block.Bytes); err == nil {
		return k, nil
	}
	k, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, err
	}
	ec, ok := k.(*ecdsa.PrivateKey)
	if !ok {
		return nil, errors.New("private key is not ECDSA")
	}
	return ec, nil
}

func loadPair(certPath, keyPath string) (*Material, error) {
	cert, err := tls.LoadX509KeyPair(certPath, keyPath)
	if err != nil {
		return nil, fmt.Errorf("load tls keypair: %w", err)
	}
	if len(cert.Certificate) == 0 {
		return nil, errors.New("load tls keypair: empty certificate chain")
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil {
		return nil, fmt.Errorf("parse tls leaf: %w", err)
	}
	cert.Leaf = leaf
	return &Material{
		Certificate: cert,
		Leaf:        leaf,
		SPKIPin:     SPKIPin(leaf),
	}, nil
}

// unnamed is the hosts leaf doesn't name, each once.
func unnamed(leaf *x509.Certificate, hosts []string) []string {
	var out []string
	seen := map[string]bool{}
	for _, h := range hosts {
		if h == "" || seen[h] {
			continue
		}
		seen[h] = true
		if leaf.VerifyHostname(h) != nil {
			out = append(out, h)
		}
	}
	return out
}

// addHosts re-issues m's certificate with the same key when it doesn't name
// every host (LoadOrCreate).
func addHosts(dir, certPath, keyPath string, m *Material, hosts []string) (*Material, error) {
	missing := unnamed(m.Leaf, hosts)
	if len(missing) == 0 {
		return m, nil
	}
	priv, err := loadECPrivateKey(keyPath)
	if err != nil {
		// Not a key Link made: serve the certificate as it is.
		m.Unnamed = missing
		return m, nil
	}
	if SPKIPin(m.Leaf) != spkiPinOf(priv) {
		return nil, fmt.Errorf("tls key %s doesn't belong to certificate %s", keyPath, certPath)
	}
	names := append([]string(nil), m.Leaf.DNSNames...)
	for _, ip := range m.Leaf.IPAddresses {
		names = append(names, ip.String())
	}
	der, err := certificateDER(priv, append(names, hosts...))
	if err != nil {
		return nil, err
	}
	old, err := os.ReadFile(certPath)
	if err != nil {
		return nil, err
	}
	if err := atomicWriteFile(dir, filepath.Join(dir, previousCert), old, 0o600); err != nil {
		return nil, fmt.Errorf("keep previous tls cert: %w", err)
	}
	if err := atomicWriteFile(dir, certPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		return nil, fmt.Errorf("write tls cert: %w", err)
	}
	n, err := loadPair(certPath, keyPath)
	if err != nil {
		return nil, err
	}
	if n.SPKIPin != m.SPKIPin {
		return nil, fmt.Errorf("re-issued tls certificate changed the pin")
	}
	n.Reissued = true
	return n, nil
}

func spkiPinOf(priv *ecdsa.PrivateKey) string {
	der, err := x509.MarshalPKIXPublicKey(priv.Public())
	if err != nil {
		return ""
	}
	sum := sha256.Sum256(der)
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func createPair(dir, certPath, keyPath string, extraHosts []string, existingKey *ecdsa.PrivateKey) (*Material, error) {
	priv := existingKey
	writeKey := priv == nil
	if priv == nil {
		var err error
		priv, err = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, fmt.Errorf("generate ecdsa key: %w", err)
		}
	}
	der, err := certificateDER(priv, extraHosts)
	if err != nil {
		return nil, err
	}

	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	if writeKey {
		keyDER, err := x509.MarshalECPrivateKey(priv)
		if err != nil {
			return nil, fmt.Errorf("marshal private key: %w", err)
		}
		keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
		if err := atomicWriteFile(dir, keyPath, keyPEM, 0o600); err != nil {
			return nil, fmt.Errorf("write tls key: %w", err)
		}
	}
	if err := atomicWriteFile(dir, certPath, certPEM, 0o600); err != nil {
		return nil, fmt.Errorf("write tls cert: %w", err)
	}
	return loadPair(certPath, keyPath)
}

// certificateDER is a self-signed ten-year server certificate for priv naming
// link-asterisk, localhost, loopback and extraHosts.
func certificateDER(priv *ecdsa.PrivateKey, extraHosts []string) ([]byte, error) {
	serialLimit := new(big.Int).Lsh(big.NewInt(1), 128)
	serial, err := rand.Int(rand.Reader, serialLimit)
	if err != nil {
		return nil, fmt.Errorf("generate serial: %w", err)
	}

	now := time.Now().UTC()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject: pkix.Name{
			CommonName:   "link-callsvc",
			Organization: []string{"Link"},
		},
		NotBefore:             now.Add(-5 * time.Minute),
		NotAfter:              now.Add(10 * 365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		DNSNames:              []string{"link-asterisk", "localhost"},
		IPAddresses:           []net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("::1")},
	}

	seenDNS := map[string]bool{"link-asterisk": true, "localhost": true}
	seenIP := map[string]bool{"127.0.0.1": true, "::1": true}
	for _, h := range extraHosts {
		if h == "" {
			continue
		}
		if ip := net.ParseIP(h); ip != nil {
			if !seenIP[ip.String()] {
				tmpl.IPAddresses = append(tmpl.IPAddresses, ip)
				seenIP[ip.String()] = true
			}
		} else if !seenDNS[h] {
			tmpl.DNSNames = append(tmpl.DNSNames, h)
			seenDNS[h] = true
		}
	}

	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, priv.Public(), priv)
	if err != nil {
		return nil, fmt.Errorf("create certificate: %w", err)
	}
	return der, nil
}

// SPKIPin returns the base64url (no padding) SHA-256 of cert's SubjectPublicKeyInfo.
func SPKIPin(cert *x509.Certificate) string {
	sum := sha256.Sum256(cert.RawSubjectPublicKeyInfo)
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// ServerTLSConfig returns a hardened TLS configuration for the device API.
func (m *Material) ServerTLSConfig() *tls.Config {
	return &tls.Config{
		MinVersion:   tls.VersionTLS12,
		Certificates: []tls.Certificate{m.Certificate},
	}
}

func atomicWriteFile(dir, path string, data []byte, mode os.FileMode) error {
	f, err := os.CreateTemp(dir, ".tls-*.tmp")
	if err != nil {
		return err
	}
	tmp := f.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(tmp)
		}
	}()
	if err := f.Chmod(mode); err != nil {
		_ = f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		return err
	}
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
	ok = true
	return nil
}
