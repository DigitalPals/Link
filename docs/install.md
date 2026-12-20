# Install Link on Proxmox

**Review the codec terms first.** The server installer downloads Digium’s
proprietary Opus for Asterisk module. Digium treats downloading or installing
it as acceptance of its end-user agreement. Review the terms with the vendor
before proceeding. The pinned [vendor archive](https://downloads.digium.com/pub/telephony/codec_opus/asterisk-22.0/x86-64/codec_opus-22.0_1.3.0-x86_64.tar.gz)
contains the agreement in `LICENSE`. The open-source Link license does not
cover that download.

Run this in the root shell of your **amd64 Proxmox VE node**, from a trusted Link checkout or an extracted, verified release.

```bash
./deploy/install.sh
```

The installer shows a plan and waits for confirmation. It creates one unprivileged Debian 13 container for Asterisk, calls, SMS, the setup page and, if selected, WhatsApp. Local AI is a [separate, optional installation](ai-container.md). You can add it later.

## Before you start

You can also use the [offline admin page](admin.md) to prepare the commands
for your network, preview the plan and check the resulting server summary.

- Use an existing Linux bridge on your private home LAN. You'll need two CPU cores, 3 GiB of RAM, 16 GiB on a pool that supports containers, and template storage. The node needs Python 3.9 or newer and the usual Proxmox CLI tools.
- Set aside **two different addresses**. Choose an unused static IPv4 address outside your DHCP pool for Link. Reserve a fixed Wi-Fi address for the Android phone running Link Gateway. If the phone uses a private Wi-Fi MAC, reserve the address for that MAC. Keep both addresses separate from your router, subnet routers, Proxmox node and other devices.
- Know your LAN prefix and default router. List every VPN subnet router that rewrites incoming connections to its own LAN address, including any running Tailscale. Enter `none` only if you have no such routers. A missed router can make an away phone appear to be at home.
- Allow outbound internet access for the Proxmox template manager and the container. The guest needs working DNS, Debian repositories, and the Asterisk and Opus downloads. A source build also needs Go module and toolchain downloads. Keep Link off the public internet.

On a simple network the installer suggests the bridge, subnet and router. Check each suggestion, especially on hosts with more than one network. It chooses an active storage pool and a free container ID. If no Debian 13 standard amd64 template is cached, the plan includes updating the Proxmox template catalog and downloading one. Declining leaves the node unchanged.

Use `--bridge`, `--vlan`, `--ctid`, `--storage` or `--template` to override detection. A template override must be a cached Proxmox volume ID such as `images:vztmpl/debian-13-standard_13.2-1_amd64.tar.zst`. It must come from a trusted source. Use `./deploy/install.sh --help` for all options.

## Preview or automate

Replace the example addresses and bridge. Use the actual, canonical private network, including its prefix. Link accepts networks inside `10.0.0.0/8`, `172.16.0.0/12` and `192.168.0.0/16` with a prefix length of at most 29. Reserve separate addresses for the router, Link, Gateway and everyday phones.

```bash
./deploy/install.sh --dry-run --yes \
  --bridge vmbr1 --lan 192.168.8.0/24 --router 192.168.8.254 \
  --server-ip 192.168.8.20 --gateway-ip 192.168.8.21 \
  --tailscale-routers none
```

A dry run reads the local inventory on Proxmox. Elsewhere it can validate an explicit plan offline. It cannot prove that a reserved IP is free. Remove `--dry-run` to install. **`--yes` accepts the plan**, including the Digium codec download and any needed template download. No prompts appear. To specify several subnet routers, use e.g. `--tailscale-routers 192.168.8.10,192.168.8.11`. Link excludes the default router from both phone and Gateway pairing as well.

### Dialing profile

Choose the same profile when installing the server and building the apps.
Use `--dialing-profile` for unattended installs. The choice is saved with the
installation. Run `link status` in the guest to check it. Repeating the
installer with a different profile stops before changing the guest.

| Profile | Destinations |
| --- | --- |
| `nl-generic` (default) | Supported Dutch numbers without carrier short codes |
| `nl-odido` | Same Dutch numbers plus Odido voicemail on 1233 |
| `be-generic` | Selected Belgian mobiles in explicit international format only |

Use the carrier dialer for emergency calls. Link does not provide unrestricted
international calling. Check your carrier's charges before testing. See
[exact number formats and app settings](dialing.md) for each profile.

If a valid destination is refused, compare the profile in `link status` with
the options used to build Link and Gateway, including the iPhone build
setting. Enrollment does not check for a match. Rebuild any mismatched app
with the correct profile and its original signing key. Keep the existing
server settings and pairings.

### WhatsApp

Choose WhatsApp at the prompt or add `--whatsapp`. It uses an unofficial linked-device client and a separate system account in the same container. Enter your primary WhatsApp account as 7 to 15 international digits without a plus sign. The interactive prompt hides it. With `--yes --whatsapp`, feed one line on standard input from a private source. Keep it out of command arguments, shell history and logs. The guest stores a keyed account check and independent random keys. [Link the account later from the app](whatsapp.md#manage-the-link).

## Continue on your phone

1. Wait for verification. The installer checks the Asterisk transports, ARI connection, writable service state, HTTPS API, setup page, Gateway listeners, local network and optional WhatsApp service. An unpaired Gateway is expected with both routes off.
2. On your everyday phone, join home Wi-Fi and scan the QR. It opens the local setup page at `http://<server-ip>/`. The browser's HTTP warning is expected. Use a trusted build of the Link app. Keep all codes, PINs and credentials out of the web page.
3. In a private node shell run the owner enrollment command printed by the installer. In Link, scan the one-time QR on the terminal. It includes the full key and expires in ten minutes. For manual entry, compare the **12 key characters in Link with the terminal** before confirming. Stop if they differ. The HTTP page alone cannot establish the server's identity. See [owner enrollment](portable-lan.md#enroll-the-owner) for details.
4. Apply the [LAN firewall rules](#network-rules) and pair the reserved Android phone from Gateway settings. Check the code on both devices, grant the required permissions and test voice and SMS separately. Keep the primary account, pairing screen and phone numbers out of screenshots and logs.

A successful installation verifies server readiness. Test actual calls, texts and background notifications with your devices. The installer supplies no Android or iPhone app signing keys, push credentials or hosted app downloads. Incoming calls require push credentials that match your app builds. Follow [Build your own apps and configure push](self-hosted-apps.md) before testing incoming calls.

## What changes

The node creates and starts the guest with a static address and boot-time startup enabled. It keeps existing bridges, firewall settings, router configuration and other guests unchanged. It does not configure DHCP reservations, port forwarding or a VPN.

Inside the guest the installer builds the pinned Asterisk release, verifies the Asterisk and Opus checksums, configures systemd, and generates the local ARI password and TLS identities. The Gateway and SIP TLS listeners share one identity. The phone API has a separate persistent key. Link stores credentials under `/etc/link/secrets` and phone state under `/var/lib/link-callsvc`. Back up both together. For WhatsApp, include `/var/lib/link-whatsapp` too. Protect those backups as carefully as the phones.

### Network rules

Link configures its SIP access list, service listeners and pairing exclusions. Your firewall stays under your control. Before enabling calls, enforce these rules on the LAN, including between phones and the server on the same subnet.

- Allow only the Gateway phone to reach Link on TCP 5061 and 9443. Block that phone from TCP **and** UDP 5060 to prevent plaintext SIP registration.
- Allow everyday Link phones to reach TCP 80 for setup, TCP 8443 for the API, and TCP or UDP 5060 for SIP.
- Allow the Gateway and Link phones to reach UDP 10000–10199 for audio. Keep ARI on loopback. Do not forward any of these ports to the internet.

### If the router cannot filter traffic on the same subnet

Devices on one Wi-Fi network often reach each other without going through
the router. If your site already uses the Proxmox firewall, apply the rules
on the **Link container**. Check that the firewall is enabled for both the
container and its network adapter. Leave node and datacenter policy alone.

For the example above, put these enabled **IN** rules on the Link container
in this order, before any broad LAN allow rule. Replace `192.168.8.21` with
the reserved Gateway address. Use one rule per protocol and port.

| Action | Source | Protocol | Destination port |
| --- | --- | --- | --- |
| ACCEPT | 192.168.8.21 | TCP | 5061 |
| ACCEPT | 192.168.8.21 | TCP | 9443 |
| DROP | Any | TCP | 5061 |
| DROP | Any | TCP | 9443 |
| DROP | 192.168.8.21 | TCP | 5060 |
| DROP | 192.168.8.21 | UDP | 5060 |

These rules only separate the Gateway ports. If the input policy drops
other traffic, also allow the setup, API, SIP and audio traffic listed above
from the appropriate devices. If your site uses a different firewall, apply
the same policy at the guest or on a switch that filters between clients.

Before enabling calls, verify that Gateway can pair and register over TLS.
From another LAN device, check that the setup page loads but TCP connections
to ports 5061 and 9443 fail. Check the firewall counters for both 5060 drops
when testing from the Gateway address. Repeat after changing reservations.

## Retry safely

Save the container ID and the non-secret settings. Repeat the command with the **same settings** and `--ctid` to resume on the same node. The installer checks the guest's tags, hostname, isolation, bridge, VLAN and addresses. A conflicting VM, unrecognized guest, changed network or different choice of WhatsApp stops the install. It never removes a guest. An incomplete first run may need the WhatsApp account again.

Once installed, a repeat checks the existing services without replacing binaries, rotating keys, restarting a running line or opening enrollment. Use the same command to show the setup QR again. For a failed check, inspect the service status privately in the guest. Keep the credentials and state together if recovery is needed. Use [maintenance commands](maintenance.md) for diagnostics, backups and signed service updates. The installer is for initial setup.

## Build inputs

The release preserves the following paths under its root.

```text
deploy/install.sh
deploy/admin/index.html
deploy/install.py
deploy/install-guest.sh
deploy/lan.py
deploy/management/link.py
deploy/management/link-host.py
deploy/push/configure.py
deploy/push/store.py
deploy/asterisk.defaults
deploy/bootstrap-container.sh
deploy/configure-callsvc-ari.sh
deploy/verify-container.sh
deploy/whatsapp/install.sh
deploy/whatsapp/link-whatsapp.service
server/asterisk/*.conf
server/callsvc/link-callsvc
server/whatsapp/link-whatsapp
```

Only a WhatsApp install needs the WhatsApp files. The release includes prebuilt static Linux amd64 programs. Verify the release before running it as root. The installer checks the staged archive's SHA-256 inside the guest before unpacking it.

A clean checkout can build missing programs in the guest. It stages Go sources, module files and embedded assets from `server/sms`, `server/callsvc` and, when selected, `server/whatsapp`. It installs Debian's Go tool and selects the pinned toolchain from each module. No Go installation is needed on Proxmox. To build ahead of time on a trusted build machine, run these commands from the same revision and keep the output paths shown.

```bash
(cd server/callsvc && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 \
  GOTOOLCHAIN=$(awk '$1=="toolchain" {print $2}' go.mod) \
  go build -tags=link_selfhost -mod=readonly -trimpath -o link-callsvc ./cmd/link-callsvc)
(cd server/whatsapp && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 \
  GOTOOLCHAIN=$(awk '$1=="toolchain" {print $2}' go.mod) \
  go build -mod=readonly -trimpath -o link-whatsapp .)
```
