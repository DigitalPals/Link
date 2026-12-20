package main

import (
	"errors"
	"fmt"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// apiAddressesEnv lists the device API's other addresses, such as the
// container's Tailscale address and name: comma-separated https://host:port.
const apiAddressesEnv = "LINK_API_ADDRESSES"

var errAPIAddresses = errors.New("invalid --api-address / " + apiAddressesEnv)

// apiAddresses gives the addresses the phones get (contract.ServerAddressList:
// the main address, then the others) and the hosts the TLS certificate must
// name (the main address's host even when phones can't use it, then the
// others'). Another address must be a home network or Tailscale address.
func apiAddresses(main string, others []string) (addresses, tlsHosts []string, err error) {
	addresses, err = contract.ServerAddressList(main, others)
	if err != nil {
		return nil, nil, fmt.Errorf("%w: %v", errAPIAddresses, err)
	}
	tlsHosts = hostsFromURL(main)
	seen := map[string]bool{}
	for _, h := range tlsHosts {
		seen[h] = true
	}
	for _, a := range addresses {
		for _, h := range hostsFromURL(a) {
			if !seen[h] {
				tlsHosts, seen[h] = append(tlsHosts, h), true
			}
		}
	}
	return addresses, tlsHosts, nil
}
