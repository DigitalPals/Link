package contract

import (
	"errors"
	"fmt"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
)

// MaxServerAddresses caps DeviceView.ServerAddresses: the device API
// addresses a phone may use for its Link server.
const MaxServerAddresses = 8

// ErrServerAddress is returned for an address a phone must not use.
var ErrServerAddress = errors.New("not a home network or Tailscale address of the Link server")

// ServerAddressKindName says how a phone reaches an address.
type ServerAddressKindName string

const (
	ServerAddressHome      ServerAddressKindName = "home"
	ServerAddressTailscale ServerAddressKindName = "tailscale"
)

// tailscaleRange is Tailscale's IPv4 range (CGNAT 100.64.0.0/10).
var tailscaleRange = netip.MustParsePrefix("100.64.0.0/10")

var rfc1918 = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"),
}

var privateRanges = append(rfc1918, netip.MustParsePrefix("127.0.0.0/8"), tailscaleRange)

// NormalizeServerAddress returns raw as "https://host:port" when a phone may
// use it for the device API, the same rule as the apps' EnrollLink.normalizeApi
// (testdata/server_addresses.json): https; a host that is a private IPv4
// address (10/8, 172.16/12, 192.168/16, 127/8, Tailscale's 100.64/10) or a
// *.ts.net name; a port (DefaultAPIPort when none is given); no user, path
// beyond "/", query or fragment. The device API is never on the public
// internet, and the phone trusts only the enrolled key at any address.
func NormalizeServerAddress(raw string) (string, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Scheme != "https" || u.Opaque != "" || u.User != nil ||
		u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return "", ErrServerAddress
	}
	host := strings.ToLower(u.Hostname())
	if !privateServerHost(host) {
		return "", ErrServerAddress
	}
	port := DefaultAPIPort
	if p := u.Port(); p != "" {
		n, err := strconv.Atoi(p)
		if err != nil || n < 1 || n > 65535 || strconv.Itoa(n) != p {
			return "", ErrServerAddress
		}
		port = n
	} else if strings.HasSuffix(u.Host, ":") {
		return "", ErrServerAddress
	}
	return "https://" + host + ":" + strconv.Itoa(port), nil
}

// ServerAddressKind is tailscale for a *.ts.net name or an address in
// 100.64.0.0/10 and home otherwise; address is NormalizeServerAddress's form.
func ServerAddressKind(address string) ServerAddressKindName {
	u, err := url.Parse(address)
	if err != nil {
		return ServerAddressHome
	}
	host := u.Hostname()
	if strings.HasSuffix(host, ".ts.net") {
		return ServerAddressTailscale
	}
	if ip, err := netip.ParseAddr(host); err == nil && tailscaleRange.Contains(ip) {
		return ServerAddressTailscale
	}
	return ServerAddressHome
}

func privateServerHost(host string) bool {
	if ip, err := netip.ParseAddr(host); err == nil {
		if !ip.Is4() {
			return false
		}
		for _, p := range privateRanges {
			if p.Contains(ip) {
				return true
			}
		}
		return false
	}
	name, ok := strings.CutSuffix(host, ".ts.net")
	if !ok || name == "" {
		return false
	}
	for _, label := range strings.Split(name, ".") {
		if !dnsLabel(label) {
			return false
		}
	}
	return true
}

func dnsLabel(s string) bool {
	if s == "" || len(s) > 63 || s[0] == '-' || s[len(s)-1] == '-' {
		return false
	}
	for _, c := range s {
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') && c != '-' {
			return false
		}
	}
	return true
}

func loopbackAddress(address string) bool {
	u, err := url.Parse(address)
	if err != nil {
		return false
	}
	ip, err := netip.ParseAddr(u.Hostname())
	return err == nil && ip.IsLoopback()
}

// ServerAddressList is DeviceView.ServerAddresses: the server's main address
// (the one in its enrollment codes) and then its other addresses, such as its
// Tailscale address, each once, in that order. A main address a phone can't
// use (loopback while no LAN address was found, or a plain LAN name) is left
// out. Another address must be a home network or Tailscale address and not
// loopback, and there are at most MaxServerAddresses.
func ServerAddressList(main string, others []string) ([]string, error) {
	var out []string
	seen := map[string]bool{}
	if a, err := NormalizeServerAddress(main); err == nil && !loopbackAddress(a) {
		out, seen[a] = append(out, a), true
	}
	for _, raw := range others {
		a, err := NormalizeServerAddress(raw)
		if err != nil || loopbackAddress(a) {
			return nil, fmt.Errorf("server address %q: %w", raw, ErrServerAddress)
		}
		if !seen[a] {
			out, seen[a] = append(out, a), true
		}
	}
	if len(out) > MaxServerAddresses {
		return nil, fmt.Errorf("%d server addresses, at most %d", len(out), MaxServerAddresses)
	}
	return out, nil
}
