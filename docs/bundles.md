# Signed Proxmox installer bundles

These tools build local release files. Link has no public bundle host or release
key yet. The examples below use a sample version. Nothing here uploads a file,
provisions a guest or starts the installer automatically.

**Before distributing a bundle**, prepare a matching source download, build
instructions, [license](../LICENSE) and [notices](../NOTICE.md). Check the
[dependency obligations](license-inventory.md#server-and-optional-services)
of the compiled programs. The bundle tool only prepares the installer payload
and integrity files.

## Build from a reviewed checkout

Use Python 3.10 or later, Go with toolchain downloads available and OpenSSL 3.
Start from a clean checkout of the exact source you intend to release. Check
the embedded Go assets and the install scripts as part of release review.
Run these commands from the repository root.

```bash
version=1.0.0-beta.1
out="dist/$version"
scripts/bundle.py build "$version" "$out"
tar -tzf "$out/link-$version-linux-amd64.tar.gz"
cat "$out/SHA256SUMS"
```

The output directory must be new. The build uses the Go toolchain pinned in
each module, with cgo disabled for Linux amd64. It builds the call service
and AI worker from their commands in `server/callsvc` and WhatsApp from
`server/whatsapp` itself. It ignores any binaries already in the checkout.
It stops if a required input is missing, empty or a symlink.
The `link_selfhost` build tag excludes private receptionist recordings and
selects generic caller prompts. The installer and service updater reject a
call service built without that tag. This build check is separate from
signature verification.

## Sign the reviewed build

Keep the private Ed25519 PEM key on the signing machine, outside the checkout
and release directory. Use a regular file owned by the signer with mode 0600
or 0400. Use a dedicated release key. To create one once, choose a new path and
let OpenSSL ask for a passphrase.

```bash
umask 077
keys="$HOME/.config/link-release"
mkdir -m 700 "$keys" && openssl genpkey -algorithm ED25519 -aes-256-cbc -out "$keys/signing.pem"
openssl pkey -in "$keys/signing.pem" -pubout -out "$keys/release.pub"
```

On the signing machine, use a trusted checkout of the same version. Review
the build or compare its SHA-256 with the build you reviewed before signing.
The signer checks the file list and manifest, but only the operator can
decide whether the code is safe to release. An encrypted key prompts for its
passphrase when deriving its public key and again when signing.

```bash
scripts/bundle.py sign "$version" "$out" --key "$keys/signing.pem"
scripts/verify-bundle.py "$version" "$out" --public-key "$keys/release.pub"
```

The signer verifies its signature before writing it and refuses to replace
an existing signature. For a future release, put only these three files in
one immutable, version-specific HTTPS directory.

| File | Contents |
| --- | --- |
| `link-VERSION-linux-amd64.tar.gz` | Installer, support files and three binaries |
| `SHA256SUMS` | One SHA-256 record naming that archive |
| `SHA256SUMS.sig` | Detached Ed25519 signature over the exact checksum record |

Distribute the public key and release instructions through an independently
trusted channel. Anyone who can replace the pasted command or the trusted
public key can choose what runs as root. Never reuse a released version.

## Generate the command for the README

Set `release_url` to the actual HTTPS directory holding those three files.
It must have no credentials, query string or fragment. Run the following on
the release machine with the trusted public key.

```bash
scripts/verify-bundle.py "$version" "$out" --public-key "$keys/release.pub" --install-url "$release_url"
```

This prints one line to copy into the Proxmox root shell. Append
` --dry-run` to the line to preview setup. The node needs Bash, curl,
OpenSSL 3, GNU coreutils, tar, gzip and Python 3. The command carries the
verified public key, versioned filename and archive digest. It rebuilds
the signed checksum record from those pins, downloads its signature and
checks it before fetching the archive. It checks the archive's digest before
extraction or execution. Only HTTPS redirects are allowed.

To prepare the public README from a reviewed source checkout, generate a
separate copy after signing. The verifier fills the marked installation
section only after checking the release. Review the diff and test the
command against the final URL before publishing that copy. Never redirect
output over the input README.

```bash
scripts/verify-bundle.py "$version" "$out" --public-key "$keys/release.pub" \
  --install-url "$release_url" --readme > "$out/../README-$version.md"
```

The installer inherits the terminal for prompts. The command runs
`bash deploy/install.sh` from the extracted root, passes along any arguments,
returns the installer's exit status and removes its private temporary directory
on exit. Use the staging procedure below to keep a copy for later use.

## Verify and stage without executing

Obtain all three release files, the expected version, an independently
trusted public key and a reviewed copy of the verifier. Use the verifier
from the trusted checkout before opening any code from the download.

```bash
scripts/verify-bundle.py "$version" "$out" --public-key "$keys/release.pub" --extract /root/link-stage
```

The destination must be new. Verification checks the exact checksum record,
signature, archive members and per-file hashes before writing the tree.
The root contains `deploy/install.sh`, the optional `deploy/install-ai.sh`,
`scripts/`, `server/` and `MANIFEST.json`. The manifest has `format` 1,
`platform` `linux-amd64`, `version` and a `files` object mapping each relative
payload path to its SHA-256 hex digest. The signature covers the manifest
through the archive. A loose manifest alone cannot establish trust.

The exact file list lives in [bundle_manifest.py](../scripts/bundle_manifest.py).
Add new management or installer dependencies there and in
[test_bundle.py](../tests/test_bundle.py) together. The verified tree includes
the verifier and its module for subsequent checks of the same bundle format.
The installer renders the LAN and Gateway settings from the user's answers.
Packaged Asterisk templates use documentation addresses and the packaged
defaults carry just the Asterisk and Opus build pins. Inventory, credentials,
local configuration, AI models and mobile apps stay outside the archive.
