# Link server admin

Open [deploy/admin/index.html](../deploy/admin/index.html) as a **local file**
on a trusted computer or phone. Use a reviewed checkout or an already
[verified release](bundles.md). You can copy just the HTML file. If your
phone's file viewer blocks JavaScript, open it in a browser that supports
local files or use a computer.

The page prepares commands and reads summaries offline. It has no listener,
server connection or saved settings. It cannot tell which container you
have, check free addresses or confirm an operation succeeded. The existing
HTTP setup page stays read-only.

Run commands yourself, one at a time, in a private root shell on the **Proxmox
node**. Start in the root of your trusted checkout or verified release. Review
the target ID and every setting before running a command. If the browser
blocks clipboard access, select the command and copy it manually.

**Keep private information out of this page.** Use only non-secret network
settings and aggregate summaries. Reset clears the form and imported
summary. It cannot clear the system clipboard, terminal history or files
you saved. Keep copies of your settings private.

## First installation

1. Open **Setup**. Enter the private network with its prefix, router, unused
   static server address, reserved Gateway Wi-Fi address and existing bridge.
   List all VPN subnet routers that rewrite incoming traffic, separated by
   commas without spaces. Type `none` only if you have none.
2. Choose VLAN, storage and container ID if needed. Leave these blank for
   untagged traffic and automatic pool and ID selection. Use the same
   dialing profile for a new server and your app builds. The installer
   default `nl-generic` omits carrier voicemail. Choose `nl-odido` for the
   Odido voicemail shortcut or `be-generic` for Belgian mobile numbers in
   international (E.164) format only. Choose WhatsApp before installation
   if you want the unofficial bridge. Enter the primary account only when
   the installer asks in its hidden terminal prompt.
3. Run **Preview**. Check the addresses, storage, template and ID. Run
   **Install** only if the preview matches your plan. Review the terminal
   confirmation. Save the ID printed by the installer and the original
   settings for retries. See [installation and firewall rules](install.md).
4. Open **Phones** for owner enrollment, firewall rules and
   [Gateway pairing](../gateway/PAIRING.md). Use Link for Android to pair.
   Compare the server key characters in the app with your terminal before
   enrollment. Follow [app signing and push setup](self-hosted-apps.md)
   privately. Test calls, texts and notifications with the phones locked.

## Existing server

Choose a task directly and enter the installed **Link server ID**. The page
shares this ID between tasks until reset. You can leave the setup form empty.

- **Local AI** previews a separate worker on the same node. Follow the
  [AI guide](ai-container.md) before creation. The command refers to an
  existing, root-only 0600 credential file at `/run/link-worker-token`.
  Issuing another credential invalidates the previous worker.
- **Backup** creates an unencrypted local container archive. Check space,
  wait for calls and sends to finish and copy the verified backup directory
  to encrypted off-node storage. Test restoration in isolation.
- **Update** expects the signed archive, checksums and signature under
  `/root/downloads/VERSION` and an independently trusted public key at
  `/etc/link/release.pub`. Use the tools in your trusted tree. Confirm
  compatibility and snapshot support, back up and keep the line quiet.
  This command verifies and applies a service update. For recovery or
  restore, follow the [maintenance guide](maintenance.md).
- **Diagnostics** prepares read-only checks. You can also run
  `/usr/local/sbin/link status` or `/usr/local/sbin/link doctor` as root
  inside the Link container.

### Read a diagnostic summary

Choose a plain text file or paste one complete status or doctor summary on
**Diagnostics**. Include the server heading and any incomplete-update
warning. Leave out prompts, commands, logs and other output. The reader
accepts only recognised summary lines up to 2 KiB. It shows counts, states
and suggested checks. It discards the original text and never uses an
import to build commands. If a check stopped early, follow the error in
your private shell.

A summary can be stale or from another server. Check the actual target and
line again before maintenance. Even zero calls and channels cannot rule out
pending sends or a new call.
