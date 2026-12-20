package gateway

import (
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"syscall"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Owner-only runtime directory. Hold the directory lock for the life of the listener.
func checkPrivate(path string, directory bool) string {
	info, err := os.Lstat(path)
	if err != nil {
		if os.IsNotExist(err) {
			return "is missing"
		}
		return "cannot be inspected"
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return "must not be a symlink"
	}
	if directory {
		if !info.IsDir() {
			return "must be a directory"
		}
	} else if !info.Mode().IsRegular() {
		return "must be a regular file"
	}
	if info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) {
		return "must be owned by the service user"
	}
	if info.Mode().Perm()&0077 != 0 {
		return "must not be group- or world-accessible"
	}
	return ""
}

func private(path string, directory bool) bool {
	return checkPrivate(path, directory) == ""
}

func identity(target c.Invitation) string {
	return fmt.Sprintf("%s:%d/%s", target.Host, target.Port, string(target.Pin))
}

func load(path string, target c.Invitation) (record, error) {
	var saved record
	if _, err := os.Lstat(path); os.IsNotExist(err) {
		return saved, nil
	}
	if reason := checkPrivate(path, false); reason != "" {
		return record{}, unavailable("pairing.json " + reason)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return record{}, unavailable("cannot read pairing.json")
	}
	if len(raw) > 1024 {
		return record{}, unavailable("pairing.json exceeds size limit")
	}
	if json.Unmarshal(raw, &saved) != nil {
		return record{}, unavailable("pairing.json is not valid JSON")
	}
	if saved.Spent < 0 || saved.Spent > 3 || (!saved.Supervised && saved.Spent != 0) || (saved.Supervised && saved.Enabled != (c.Routes{})) {
		return record{}, unavailable("pairing.json has invalid legacy trial fields")
	}
	encoded, _ := json.Marshal(saved)
	if !bytes.Equal(encoded, raw) {
		return record{}, unavailable("pairing.json is not canonical JSON")
	}
	if saved != (record{}) {
		if saved.Server != identity(target) {
			return record{}, unavailable("pairing.json server identity does not match link.crt or listener address")
		}
		if saved.Credential == [32]byte{} || saved.Binding == [32]byte{} || saved.Credential == saved.Binding {
			return record{}, unavailable("pairing.json has invalid credential or binding")
		}
		if !saved.validVoice() {
			return record{}, unavailable("pairing.json has invalid SIP account or password")
		}
	}
	return saved, nil
}

func persistPrivateBytes(dirPath, path, pattern string, data []byte) error {
	tmp, err := os.CreateTemp(dirPath, pattern)
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	renamed := false
	defer func() {
		if !renamed {
			_ = os.Remove(tmpName)
		}
	}()
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, path); err != nil {
		return err
	}
	renamed = true
	return syncDir(dirPath)
}

func persist(dir *os.File, path string, next any) error {
	data, err := json.Marshal(next)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir.Name(), ".pair-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err = tmp.Write(data); err == nil {
		err = tmp.Sync()
	}
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(tmp.Name(), path)
	}
	if err == nil {
		err = dir.Sync()
	}
	return err
}

func open(dir *os.File, host string, port int, cert tls.Certificate, contact func() bool) (*Slot, error) {
	if reason := checkPrivate(dir.Name(), true); reason != "" {
		return nil, unavailable("gateway secrets directory " + reason)
	}
	if syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return nil, unavailable("gateway secrets directory is already locked")
	}
	if len(cert.Certificate) == 0 {
		return nil, unavailable("link.crt has no certificate")
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil {
		return nil, unavailable("link.crt cannot be parsed")
	}
	now := time.Now()
	if now.Before(leaf.NotBefore) {
		return nil, unavailable("link.crt is not yet valid")
	}
	if now.After(leaf.NotAfter) {
		return nil, unavailable("link.crt has expired")
	}
	if leaf.VerifyHostname(host) != nil {
		return nil, unavailable("link.crt does not match gateway listener address")
	}
	spki := sha256.Sum256(leaf.RawSubjectPublicKeyInfo)
	target := c.Invitation{Version: 1, Host: host, Port: port, Pin: c.Token(base64.RawURLEncoding.EncodeToString(spki[:]))}
	path := filepath.Join(dir.Name(), "pairing.json")
	pair, err := load(path, target)
	if err != nil {
		return nil, err
	}
	s := &Slot{smsDir: dir, target: target, pair: pair, contact: contact, now: time.Now, elapsed: bootTime,
		save: func(next record) error { return persist(dir, path, next) }}
	s.initTimingStore(dir.Name())
	s.initManagementStore(dir.Name())
	s.initRadioStore(dir.Name())
	return s, nil
}
