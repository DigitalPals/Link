package main

import (
	"log/slog"
	"net"
	"net/netip"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/libp2p/zeroconf/v2"
)

const phoneService = "_link-phone._tcp"

// Publish only the configured LAN address, never an address from the
// Tailscale, loopback or Gateway listeners. Discovery is just a hint.
func (n homeNetwork) discoveryAddress(base string, listener *net.TCPAddr) (netip.Addr, bool) {
	normalized, err := contract.NormalizeServerAddress(base)
	if err != nil || listener.Port != contract.DefaultAPIPort {
		return netip.Addr{}, false
	}
	addr, err := netip.ParseAddrPort(strings.TrimPrefix(normalized, "https://"))
	if err != nil || int(addr.Port()) != listener.Port || !contract.LANHost(n.prefix, addr.Addr()) {
		return netip.Addr{}, false
	}
	if !listener.IP.IsUnspecified() && !listener.IP.Equal(net.IP(addr.Addr().AsSlice())) {
		return netip.Addr{}, false
	}
	return addr.Addr(), true
}

func discoveryInterface(ip netip.Addr) (net.Interface, bool) {
	ifaces, _ := net.Interfaces()
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagMulticast == 0 || iface.Flags&(net.FlagLoopback|net.FlagPointToPoint) != 0 {
			continue
		}
		addrs, _ := iface.Addrs()
		for _, addr := range addrs {
			if prefix, err := netip.ParsePrefix(addr.String()); err == nil && prefix.Addr() == ip {
				return iface, true
			}
		}
	}
	return net.Interface{}, false
}

func publishPhoneService(ip netip.Addr, iface net.Interface) (*zeroconf.Server, error) {
	host := "link-" + strings.ReplaceAll(ip.String(), ".", "-")
	return zeroconf.RegisterProxy(host, phoneService, "local", contract.DefaultAPIPort, host,
		[]string{ip.String()}, []string{"v=1"}, []net.Interface{iface}, zeroconf.TTL(120))
}

// Discovery is optional. A multicast or interface error must never stop
// the call service or change the addresses on which it accepts connections.
func (n homeNetwork) advertisePhones(base string, listener *net.TCPAddr, logger *slog.Logger) func() {
	ip, ok := n.discoveryAddress(base, listener)
	if !ok {
		logger.Warn("phone discovery unavailable: no home API address")
		return func() {}
	}
	iface, ok := discoveryInterface(ip)
	if !ok {
		logger.Warn("phone discovery unavailable: no matching home LAN interface")
		return func() {}
	}
	server, err := publishPhoneService(ip, iface)
	if err != nil {
		logger.Warn("phone discovery unavailable", "error", err)
		return func() {}
	}
	logger.Info("phone discovery started", "interface", iface.Name)
	return server.Shutdown
}
