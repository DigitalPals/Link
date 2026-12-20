# Maintain a self-hosted Link server

The [offline admin page](admin.md) can generate the node commands and
interpret a completed status or doctor report. It never needs a password.

Use the root shell **inside the Link container** for everyday checks.

```bash
link status
link doctor
```

If the shell finds the system's hard-link utility, use `/usr/local/sbin/link`.
The original utility is still at `/usr/bin/link`. The two checks need no
Proxmox credentials. Other commands in the guest tell you which command
to run on the node and exit without changing anything.

Use a root shell **on the Proxmox node** for backups, restores, updates,
the AI add-on and removal. Start in a trusted checkout or an already
[verified release](bundles.md). Replace **312** with the server ID printed
by the [installer](install.md) in every example.

```bash
deploy/management/link-host.py --ctid 312 status
deploy/management/link-host.py --ctid 312 doctor
deploy/management/link-host.py --help
```

Keep the trusted tree and the node's private maintenance directory on
that node. The server must be running, except when restoring an existing
backup to a spare ID. Link checks the container's identity, tags, current
and pending configuration, isolation, network and verified installation
markers. It refuses unrelated guests, clones with the same identity and
incomplete installations. This covers the standard, unprivileged,
single-disk server created by the self-hosted installer with maintenance
support. Do not copy markers onto a different installation.

## Check the line

`status` shows the installed dialing profile, service and Asterisk call counts, channels, enabled phone
and push counts, and a short Gateway and optional WhatsApp summary.
`doctor` also checks systemd, the LAN, Asterisk, Gateway TLS, pairing and
enabled routes, the HTTPS phone API and the setup page. An unpaired
Gateway with both routes off is expected before setup. A disconnected
WhatsApp device may be paused. Check the app before resuming it.

A missing push sender or a phone without registrations limits background
ringing. The checks report that separately. A new installation without an
enrolled phone can report a degraded HTTPS status. Test calls, texts and
locked-phone notifications with the devices after maintenance. For more
detail run the verifier privately inside the guest, using the original
LAN, router and reserved addresses.

```bash
/usr/local/lib/link/verify-container.sh --home-lan 192.168.8.0/24 \
  --router 192.168.8.254 --expected-ip 192.168.8.20 \
  --pixel-ip 192.168.8.21 --allow-unpaired
```

**Schedule a quiet window.** Finish calls, texts and WhatsApp sends first.
Keep the Gateway connected. Avoid new traffic, pairing changes and concurrent
installer, cluster or service operations throughout maintenance. The tool
checks the admin socket, ARI connection, Asterisk's active channel and call
counts and the saved SMS attempts. Busy or unreadable results block the
operation. These checks cannot reserve the line against a new call or prove
that a WhatsApp send finished.

An SMS can stay `uncertain` long after the send attempt ends. Link blocks
maintenance while the provider is answering, even if the text is still
absent from Messages. Once the service saves a valid `uncertain_since`
timestamp, the attempt no longer blocks maintenance. Delivery can still
be unknown. On startup the service marks interrupted attempts the same way.
The check reads `sms.json` inside the guest, falling back to the old
`state.json` layout before migration. It returns only a pass or fail.
If the check keeps failing, check service health and state storage privately.
Never edit a journal or resend a text to clear the check.

## Back up

```bash
deploy/management/link-host.py --ctid 312 backup
```

Check available space under `/var/lib/link-maintenance` and `/var/tmp`
first. This runs a local Proxmox `vzdump` in snapshot mode. Some storage
falls back to a brief suspension. Link checks the archive for the correct
marker and required files, records its SHA-256 and prints the backup ID.
For an installed WhatsApp bridge it checks that both the encrypted
`session.db` and its `service.env` key file are present as nonempty
regular files. This checks archive metadata without reading the keys or
opening the session. Only a completed backup has a `backup.json` record.

The private directory contains a **compressed, unencrypted** container
backup, including credentials, phone pairings, messages, recordings and
any WhatsApp session. Protect the entire directory like the phones. Copy
it to encrypted off-node storage, test a restore and expire old copies and
snapshots under your privacy policy. Link does no automatic pruning,
off-site transfer, scheduling or backup reporting to the apps. Checksums
detect damage. Keep the catalogue and its storage trusted.

## Restore to a spare container

Bring the whole trusted backup directory back under
`/var/lib/link-maintenance` if needed. Keep directories root-owned 0700,
and the archive and record root-owned 0600. The source ID still refers to
the original server, even if it is gone. Supply the actual backup ID, an
unused spare ID and a container storage pool.

```bash
deploy/management/link-host.py --ctid 312 restore \
  backup-312-20261220T120000Z-1234abcd --target-ctid 335 --storage local-zfs
```

Link verifies the local record and checksum, refuses an occupied ID and
restores the spare unprivileged, stopped and excluded from autostart.
It gives it a separate recovery name and tag, removes its network device
and checks isolation. It never overwrites the original server. If interrupted,
check the spare in Proxmox. Keep it stopped with networking detached. A retry
cannot overwrite a partially restored CT.

**Do not reconnect or start a restored copy on the LAN.**
Before an isolated boot disable WhatsApp offline,
check the clock, current and intervening retention policies, mounts, HA and
job exclusions. Reconcile later deletions, revocations and uncertain sends.
Never reconnect two copies of a linked device. Promotion, network recovery
and any intentional re-enrollment require separate administrator action.

## Update from a signed release

Use only a release reviewed for a **binary-only, backward-compatible**
upgrade from your installed version. Check compatibility of stored data,
Gateway protocol, Asterisk configuration and phone apps in both directions.
A source installation records `source`, so check its revision yourself.
Update the server before the phones.

1. Once, put the independently trusted Ed25519 **public** key in
   `/etc/link/release.pub` on the **node**. Keep the directory and regular
   file owned by root, with no group or other write access. Keep the
   signing key off the node. Replace the pin only through a trusted
   administrator channel.
2. Get the three [bundle files](bundles.md) for the exact expected version
   in a separate directory. Keep using the trusted tool and verifier.
   Never run code from the download directory to verify itself.
3. Check storage supports snapshots, make a recent backup, then run the
   update. This example uses a sample version.

```bash
deploy/management/link-host.py --ctid 312 update 1.1.0 /root/downloads/1.1.0
```

The node checks the signature, checksum, release file list, manifest and
binary types. It rejects older numbered releases and refuses a different
binary with the same version. Repeating an installed release verifies
health and skips the restart.

Before changes Link checks readiness and idleness and takes a named
Proxmox snapshot. It stages the new binaries privately alongside the live
ones, verifies their hashes inside the guest and keeps the previous ones.
It updates an installed WhatsApp bridge first, then the call service.
Each changed binary gets an atomic rename, another idle check, a restart
and up to 90 seconds of readiness retries. Checks compare the running
executables, phones, push, Gateway, routes, WhatsApp state, API and setup
page with the previous installation. Credential comparisons run privately
inside the guest. The release marker changes after checks pass.

This command leaves Debian, Asterisk, dialplan, units, management scripts,
AI worker, models and phone apps alone. It never reruns bootstrap or
regenerates credentials. A different bundle format, schema migration or
configuration change needs a separate reviewed procedure.

### If the update fails

After a failed change Link puts the previous binaries back automatically,
restarts them when safe and verifies the result. It keeps current state,
pairings and send journals. It returns an error even after successful
rollback. Keep the named snapshot until recovery is confirmed.

A busy line or uncertain call status blocks a disruptive restart. A dead
service can be started only after confirming no process and no Asterisk
activity. On interruption or incomplete rollback, preserve the snapshot,
guest staging directory and node recovery record. Check the line privately
and retry from the same trusted tree on the same node.

```bash
deploy/management/link-host.py --ctid 312 status
deploy/management/link-host.py --ctid 312 update --recover
deploy/management/link-host.py --ctid 312 doctor
```

If the saved binaries or identity checks no longer match, stop and
investigate in isolation. Never clear a pending record to force an update.
A full snapshot rollback rewinds private data and can revive revoked
credentials. It requires the [isolation and privacy checks](#restore-to-a-spare-container).
The tool never performs that rollback automatically.

### Review retained snapshots

Every update that reaches the snapshot step can leave a private recovery
copy, even if staging fails or Link restores the old binaries. Run
`pct listsnapshot 312` on the node and compare the `link-` names and UTC
times with the update output. Check free space before the next update.
Link never deletes these snapshots.

Keep the recovery point while an update or rollback is unresolved.
Check for `/var/lib/link-maintenance/pending-312.json` on the node and
confirm `doctor`, calls, texts and notifications work before retiring
a snapshot. Review old copies daily. Aim to remove accepted updates'
snapshots within 24 hours of creation under your retention policy.
If recovery is still pending, restrict access and resolve the rollback
decision with the server owner before removing anything.

## Add AI on this node

```bash
deploy/management/link-host.py --ctid 312 install ai
deploy/management/link-host.py --ctid 312 install ai --install \
  --token-file /run/link-worker-token
```

The preview shows available RAM, GPU memory and storage, the recommended
and selected profiles, download size and proposed AI container ID. It
checks the render device and a cached Debian 13 standard amd64 template.
Numeric template versions can include `+` and `~` revisions. The preview
reserves nothing. The installer checks again before creating the worker.

Use `--ai-ctid`, `--storage` or `--profile compact` on both commands as
needed. Link uses the original bridge, VLAN, LAN, server IP and public
certificate pin. Follow the [AI guide](ai-container.md) for the supported
GPU, release worker binary and root-only 0600 token file. This command
never issues a token. Issuing another invalidates the previous worker.
Delete the temporary file after use.

Note the AI container ID printed before creation. Link reports each step
and prints a reminder every minute while waiting for provisioning or
the tool builds and model downloads. These can take an hour. It keeps
guest logs, command output and credentials off the console.

If setup fails after creation, inspect that AI container in Proxmox
before retrying. Link leaves it in place and refuses to reuse it.
For HTTP 401, check the existing worker token. For HTTP 403, check the
worker's DHCP address against Link's home LAN and excluded addresses.
To place AI on a different node, use the separate AI installer.

## Retire the server

```bash
deploy/management/link-host.py --ctid 312 uninstall
deploy/management/link-host.py --ctid 312 uninstall --confirm 312
```

The first command previews removal. Confirming the same ID requires a
successful backup and another idle check, then shuts down gracefully,
disables autostart, detaches networking and changes the hostname and tag
to retire this instance. It refuses HA-managed or protected guests and
unexpected extra tags. It never force-stops or destroys a guest.

The retired disk, snapshots and backups still hold private data. Check
the final stopped and detached state in Proxmox, including after any
interruption. Keep the original setup settings for recovery. Permanent
disk deletion, retention, retiring a separate AI worker and removing phone
apps or network reservations remain separate decisions.
