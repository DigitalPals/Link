# Set up Link on a private LAN

Configure the call service before its first start. Give Link and the Gateway
phone separate reserved IPv4 addresses. Use the actual network prefix from the
router. Here is an example environment for `link-callsvc serve`.

```ini
LINK_HOME_LAN=192.168.30.0/24
LINK_API_BASE_URL=https://192.168.30.5:8443
LINK_GATEWAY_BIND_IP=192.168.30.5
LINK_PHONES_NOT_HOME=192.168.30.1,192.168.30.254
LINK_TAILSCALE_ROUTERS=192.168.30.1,192.168.30.254
```

- **Home network.** Use one canonical IPv4 network within `10.0.0.0/8`,
  `172.16.0.0/12` or `192.168.0.0/16`, through `/30`. A host address with
  host bits set, an empty value, a public or VPN range, or a prefix spanning
  public addresses stops startup. The Proxmox installer requires a prefix
  of `/29` or shorter to fit the router, Link, Gateway and owner phones.
- **Server.** Use the HTTPS URL with the server's literal LAN IP. Omit it
  only when Link can detect the right interface. It prefers a specific LAN
  bind, otherwise the first matching active interface. Use port 8443 for
  discovery and PIN pairing. Add other LAN or Tailscale URLs with
  `LINK_API_ADDRESSES`. Every LAN address must be in the configured prefix.
- **Gateway.** Set `--pixel-ip` to the phone's reserved IP to enable the
  listener. It accepts only that phone on TCP 9443. The bind IP defaults to
  the LAN API IP. The Gateway certificate must cover the bind IP. Set the
  Asterisk Gateway TLS transport and firewall rules to match. Keep the
  existing Gateway identity and pairing when updating an installation.
- **Routers.** List every home router, VPN subnet router, proxy and other
  device that can forward remote traffic using its own LAN address. Use
  `none` only if there are none. Link cannot distinguish a remote client
  behind an unlisted translating router from that router itself. On a
  configured LAN either list excludes a source from both pairing flows.
  Link also excludes its API and Gateway addresses, the Pixel, network and
  broadcast addresses. A missing phone list closes home-only phone access
  including enrollment. A Pixel requires the Gateway router list.
- **Other services.** These settings configure the call service. The installer
  must set up routing, the firewall, Asterisk's SIP and media configuration,
  Gateway TLS files and a compatible Gateway app separately. Never expose
  the service publicly. Allow mDNS on the LAN (UDP 5353) for discovery.
  Push credentials and signed app distribution are separate setup steps.

## Enroll the owner

1. On a private root console in the container run `link-callsvc enroll --name Owner`.
   Install `qrencode` for terminal QR output. Keep the output out of install
   logs, service logs, screenshots and shell arguments. The code works once
   and expires after ten minutes by default.
2. Connect the phone to home Wi-Fi, turn off Tailscale and allow local network
   access. On the welcome screen, choose **Scan enrollment code** on Android
   or **Scan code** on iPhone.
   The QR carries the server address, code and full TLS public key pin.
   For manual entry, type the address and code, then compare all 12 displayed
   characters with **Server key** on the console before tapping
   **Key matches, enroll**.
3. In **Settings › Manage phones**, set a six-digit PIN for later phones.
   On each new phone, compare the discovered key with the console or the
   paired phone before entering the PIN. If discovery fails, enter the
   server's private IPv4 address under **No Link server found**. A DNS
   announcement and the plain HTTP setup page cannot prove the server's identity.

Each installation generates its own API TLS key. Keep the state directory
private and persistent. Replacing that key requires re-enrolling phones.
The root command can issue a recovery code. A code presented from an
allowed API network outside home is consumed and refused.

## Compatibility

Omitting `LINK_HOME_LAN` retains the original `10.42.0.0/23` network,
infrastructure exclusions, Gateway bind at `10.42.0.66`, admin recovery
rules and the initial 15-minute PIN setup window. Set the variable even
when installing a new server on that same prefix. Doing so closes the
anonymous setup window permanently and requires home access for console
codes. Existing enrolled phones keep their credentials and any pairing PIN.
The apps have no built-in server key or fallback IP.

See the [API contract](../server/callsvc/api/openapi.json) for the shared
discovery cases and enrollment behavior.
