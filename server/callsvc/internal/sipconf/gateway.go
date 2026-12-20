package sipconf

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"net/netip"
	"regexp"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Write only a SHA-256 digest to Asterisk's protected include. The separate
// TLS transport is staged by the operator while both services are stopped.
func (w *Writer) Gateway(ip netip.Addr, account, password string) error {
	if account == "" && password == "" {
		return w.write("; Link Gateway off\n")
	}
	if !ip.IsPrivate() || !ip.Is4() || !regexp.MustCompile(`^pixel-[0-9a-f]{32}$`).MatchString(account) || !c.Token(password).Valid() {
		return errors.New("invalid gateway profile")
	}
	digest := sha256.Sum256([]byte(account + ":link-gateway:" + password))
	return w.write(fmt.Sprintf(`[%[1]s-auth]
type=auth
auth_type=digest
username=%[1]s
realm=link-gateway
supported_algorithms_uac=SHA-256
supported_algorithms_uas=SHA-256
password_digest=SHA-256:%[2]x

[%[1]s](link-gateway-aor)

[%[1]s](link-gateway-endpoint)
aors=%[1]s
auth=%[1]s-auth
permit=%[3]s/32
contact_permit=%[3]s/32
`, account, digest, ip))
}
