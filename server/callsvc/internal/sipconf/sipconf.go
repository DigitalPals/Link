package sipconf

import (
	"crypto/md5"
	"encoding/hex"
	"fmt"
	"os"
	"os/user"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Endpoint is one enabled device's Asterisk PJSIP credentials.
// MD5Cred is MD5(username + ":" + SIPRealm + ":" + sipPassword) so plaintext
// SIP passwords never need to be stored on disk after enrollment.
type Endpoint struct {
	Username string
	MD5Cred  string
}

// ComputeMD5Cred computes RFC 2617 HA1 for Asterisk PJSIP auth_type=md5.
func ComputeMD5Cred(username, realm, password string) string {
	sum := md5.Sum([]byte(username + ":" + realm + ":" + password))
	return hex.EncodeToString(sum[:])
}

// Writer atomically writes Asterisk's mobile_endpoints.conf file.
type Writer struct {
	Path      string
	GroupName string // optional group (e.g. "asterisk"); ignored if non-root or empty
}

// Sync renders and atomically writes all enabled device endpoints.
func (w *Writer) Sync(endpoints []Endpoint) error {
	if w == nil || w.Path == "" {
		return nil
	}
	content, err := Render(endpoints)
	if err != nil {
		return err
	}
	return w.write(content)
}

func (w *Writer) write(content string) error {
	dir := filepath.Dir(w.Path)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return fmt.Errorf("sipconf mkdir: %w", err)
	}
	f, err := os.CreateTemp(dir, ".mobile_endpoints.conf.*")
	if err != nil {
		return fmt.Errorf("sipconf temp: %w", err)
	}
	tmp := f.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(tmp)
		}
	}()

	if err := f.Chmod(0o640); err != nil {
		_ = f.Close()
		return fmt.Errorf("sipconf chmod: %w", err)
	}
	if _, err := f.WriteString(content); err != nil {
		_ = f.Close()
		return fmt.Errorf("sipconf write: %w", err)
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return fmt.Errorf("sipconf sync: %w", err)
	}
	if err := f.Close(); err != nil {
		return fmt.Errorf("sipconf close: %w", err)
	}

	if w.GroupName != "" && os.Geteuid() == 0 {
		grp, err := user.LookupGroup(w.GroupName)
		if err != nil {
			return fmt.Errorf("sipconf lookup group %q: %w", w.GroupName, err)
		}
		gid, err := strconv.Atoi(grp.Gid)
		if err != nil {
			return fmt.Errorf("sipconf parse gid %q for group %q: %w", grp.Gid, w.GroupName, err)
		}
		if err := os.Chown(tmp, 0, gid); err != nil {
			return fmt.Errorf("sipconf chown group %q: %w", w.GroupName, err)
		}
	}

	if err := os.Rename(tmp, w.Path); err != nil {
		return fmt.Errorf("sipconf rename: %w", err)
	}
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
	ok = true
	return nil
}

// Render builds the PJSIP configuration for the given device endpoints.
func Render(endpoints []Endpoint) (string, error) {
	sorted := make([]Endpoint, len(endpoints))
	copy(sorted, endpoints)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i].Username < sorted[j].Username })

	var b strings.Builder
	b.WriteString("; Managed by link-callsvc. Do not edit by hand.\n")
	b.WriteString("; Device endpoints use mobile-aor-template and mobile-endpoint-template from pjsip.conf.\n\n")

	for _, ep := range sorted {
		if _, ok := contract.DeviceIDFromSIPUsername(ep.Username); !ok {
			return "", fmt.Errorf("sipconf: invalid sip username %q", ep.Username)
		}
		if !isLowerHex32(ep.MD5Cred) {
			return "", fmt.Errorf("sipconf: invalid md5_cred for %s", ep.Username)
		}
		b.WriteString("[" + ep.Username + "-auth]\n")
		b.WriteString("type=auth\n")
		b.WriteString("auth_type=md5\n")
		b.WriteString("realm=" + contract.SIPRealm + "\n")
		b.WriteString("username=" + ep.Username + "\n")
		b.WriteString("md5_cred=" + ep.MD5Cred + "\n\n")

		b.WriteString("[" + ep.Username + "](mobile-aor-template)\n\n")

		b.WriteString("[" + ep.Username + "](mobile-endpoint-template)\n")
		b.WriteString("aors=" + ep.Username + "\n")
		b.WriteString("auth=" + ep.Username + "-auth\n\n")
	}
	return b.String(), nil
}

func isLowerHex32(s string) bool {
	if len(s) != 32 {
		return false
	}
	for i := 0; i < 32; i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}
