<p align="center">
  <img src="docs/images/link.png" width="100%" alt="Link — Your number. On both phones. Self-hosted calls and texts for Android and iPhone.">
</p>

<p align="center">
  <a href="#install-on-proxmox"><strong>Install</strong></a> &nbsp; · &nbsp;
  <a href="#install-with-an-ai-agent"><strong>AI install prompt</strong></a> &nbsp; · &nbsp;
  <a href="#inside-link">Screenshots</a> &nbsp; · &nbsp;
  <a href="gateway/COMPATIBILITY.md">Phone compatibility</a> &nbsp; · &nbsp;
  <a href="docs/maintenance.md">Server guide</a>
</p>

# Link

Leave your SIM in a dedicated Android phone at home. Answer a call on your iPhone, then reply to a text on your Android phone. **Both phones use the same mobile number.**

Link runs on your own Proxmox server. One Android phone running **Link Gateway** handles the cellular connection. The **Link** app on each of your other phones connects to your server over home Wi-Fi or a private VPN.

> [!IMPORTANT]
> **Source preview.** You build and sign the apps yourself. Incoming calls require your own push credentials. Dialing is limited to [supported Dutch numbers and Belgian mobiles](docs/dialing.md). For emergency calls, use your carrier phone directly.

## What you can do

| Feature | How it works |
| :--- | :--- |
| **Calls** | Dial from a contact or the keypad. See missed calls and which phone picked up. |
| **Texts** | Send and receive SMS through the selected SIM. Read shared history even when the Gateway is offline. |
| **Call screening** | Let the optional AI receptionist answer, follow the live conversation and pick up while the caller is still on the line. |
| **Transcripts** | With the optional local AI worker, search recorded conversations, correct a transcript and copy a call summary. |
| **WhatsApp** | Connect an optional, unofficial linked device. Switch between WhatsApp and SMS in Messages. Link never silently sends a failed chat as an SMS. |
| **Server controls** | Check line health, manage paired phones and enable calls and texts independently. |

## Install on Proxmox

**Start with one container.** The installer creates an unprivileged Debian 13 LXC for Asterisk and Link. Only local transcription and summaries need a second container.

| Have ready | Requirements |
| :--- | :--- |
| Proxmox VE | x86-64, Python 3.9+, 2 CPU cores, 3 GiB RAM and 16 GiB of free container storage |
| Home network | An unused static IP outside DHCP for Link, a separate Wi-Fi reservation for Gateway, and your LAN prefix, router and VPN subnet routers |
| Gateway phone | ARM64 Android 14+, active SIM and a working call helper. Usually root, or Shizuku on compatible phones. SMS can work without either. |
| Everyday phones | A second ARM64 Android 14+ phone for initial Gateway pairing, even if you plan to use an iPhone. No root needed on this phone. |

The **Pixel 9 Pro XL** is the only Gateway with hardware test results so far. [Check your model](gateway/COMPATIBILITY.md) before buying or rooting a phone. A listed profile does not guarantee two-way audio.

The installer downloads Digium’s proprietary Opus module. [Review its terms](docs/install.md) before installing.

<!-- link-install:start -->
Read the [install guide](docs/install.md) and review the installer first. Then paste this into the **root shell of your Proxmox node**. You need Git and read access to this repository.

```bash
git clone --depth 1 https://github.com/DigitalPals/Link.git link-setup &&
cd link-setup &&
bash deploy/install.sh
```

Already in a trusted checkout? Run `bash deploy/install.sh` from its root. There is no public bundle or hosted app download yet.
<!-- link-install:end -->

The installer suggests a bridge, storage pool and free container ID. Check the addresses and [dialing profile](docs/dialing.md) before confirming. For a preview, run `bash deploy/install.sh --dry-run` or open the [offline setup form](docs/admin.md) from your copy.

### Install with an AI agent

Copy the prompt below into a terminal coding agent with access to your Proxmox node. It asks for a dry run first. Keep pairing codes and credentials in your own console.

```text
Help me install DigitalPals/Link on my Proxmox VE node.

Clone https://github.com/DigitalPals/Link.git into a fresh directory.
If I already have a checkout, verify its origin and ask before reusing it.
Read README.md, docs/install.md, docs/dialing.md and docs/self-hosted-apps.md.
Inspect deploy/install.sh and deploy/install.py before running them as root.
Flag the Digium codec terms in docs/install.md before seeking approval.

Check the node architecture, Python, bridge, storage and available resources.
Ask me to confirm the LAN prefix, router, unused static server IP, reserved
Gateway Wi-Fi IP, every VPN subnet router using source NAT, and dialing profile.
Never assume an address is free. Ask whether I want WhatsApp at install time.
Leave the optional AI worker out unless I request it.

Preview with bash deploy/install.sh --dry-run. For a noninteractive shell,
use --dry-run --yes with --bridge, --lan, --router, --server-ip, --gateway-ip,
--tailscale-routers, --dialing-profile and --whatsapp or --no-whatsapp.
Show me the new CT ID, downloads, network, storage and exact command.
Stop if it would change an existing guest. Wait for my approval before
installing. Keep router, firewall and other guests unchanged.

After approval run bash deploy/install.sh with the same settings, without
--dry-run. Use --yes only for the plan I approved. Let me enter sensitive
values privately. Never put keys, phone numbers, QR codes or pairing
tokens in chat, logs or command arguments. If you cannot keep input
private, give me that step to run locally.

Check link status and link doctor inside the new guest. Explain which
checks must wait for pairing. Walk me through LAN firewall rules, building
the apps with the same profile, push setup and pairing. Ask me to verify
two-way audio, SMS and locked-screen notifications on phones I control.
Do not place calls or send messages yourself.
```

## Connect your phones

1. **Build the apps.** Follow [Android, iPhone and push setup](docs/self-hosted-apps.md). Use the same dialing profile everywhere. Firebase handles Android push. iPhone requires your Apple Developer team and APNs.
2. **Enroll your everyday Android phone.** On home Wi-Fi, scan the setup QR to open the local guide. Run the owner enrollment command privately in the Proxmox console. Scan the **separate, one-time QR** in Link. If you enter the address manually, compare the server key with the console.
3. **Pair the Gateway.** Apply the [LAN firewall rules](docs/install.md#network-rules). In Link for Android, open **Settings → Gateway → Add gateway**. Scan the invitation in Link Gateway, compare the codes and select your SIM. Follow the [pairing guide](gateway/PAIRING.md).
4. **Test both directions.** Enable calls and texts separately. Check audio with the Gateway locked, send and receive an SMS and verify that an incoming call rings a locked everyday phone. Carrier charges apply.

## Inside Link

<p align="center">
  <a href="docs/images/voice.png"><img src="docs/images/voice.png" width="42%" alt="Link on iPhone during a call, with mute, keypad and audio controls"></a>
  &nbsp;&nbsp;
  <a href="docs/images/messages.png"><img src="docs/images/messages.png" width="42%" alt="Link on iPhone with a WhatsApp conversation and the switch to SMS"></a>
</p>
<p align="center">
  <sub>iPhone · Active call and conversation with sample data</sub><br>
  <a href="docs/images/calls.png">Android call history</a> &nbsp; · &nbsp;
  <a href="docs/images/incoming.png">Android incoming call</a>
</p>

## Where your data goes

Keep the server on a private network. Every enrolled phone can see shared calls and messages, including verification codes. Only enroll devices you trust.

- **[Local AI](docs/ai-container.md)** processes recordings on a second LXC. The installer currently targets AMD Strix Halo graphics. Check recording consent requirements first.
- **OpenAI** powers the optional receptionist and reply suggestions. When used, call audio or selected messages leave your server for processing. You supply an API key and pay for use.
- **[WhatsApp](docs/whatsapp.md)** uses a linked session shared by your enrolled phones. Keep the primary phone for WhatsApp calls and view-once messages.

## Run and maintain Link

Run `link status` or `link doctor` inside the server container. The [maintenance guide](docs/maintenance.md) covers backups, isolated restores, signed updates and recovery.

[Build and contribute](CONTRIBUTING.md) · [Report a vulnerability](SECURITY.md) · [License inventory](docs/license-inventory.md)

## License

© 2026 DigitalPals. Original Link code, documentation, logo and screenshots
are licensed under [AGPL-3.0-only](LICENSE). If you modify Link and run it
as a network service, prominently offer every remote user free access to the
[corresponding source for your version](docs/license-inventory.md#running-a-modified-service).

[Link Gateway](gateway/licenses/THIRD_PARTY_NOTICES.md) uses GPL-2.0-or-later
with a specific Apache-2.0 linking permission. See [notices and exceptions](NOTICE.md)
for third-party code and artwork.
