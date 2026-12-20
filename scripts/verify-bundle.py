#!/usr/bin/env python3
"""Verify a Link release offline before staging it or printing a pinned Proxmox command."""

import argparse
import base64
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tarfile

from bundle_manifest import archive_name, contents, mode, public_key, read_file, read_release, verify_signature


def extract(files, root):
    root.mkdir(mode=0o700)
    try:
        for name, body in files.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(body)
            path.chmod(mode(name))
    except BaseException:
        shutil.rmtree(root)
        raise


def install_command(url, version, record, size, key):
    url = url.rstrip("/")
    if (not re.fullmatch(r"https://[a-zA-Z0-9][a-zA-Z0-9.-]*(?::[0-9]{1,5})?(?:/[a-zA-Z0-9._~-]+)*", url)
            or any(part in (".", "..") for part in url.split("/"))):
        raise ValueError("use an HTTPS release directory without credentials, query or fragment")

    # Reconstruct the exact signed record from the pin. A mirror cannot select
    # another release, a filename, an extra checksum target or a different key.
    curl = "curl -q -fsSL --proto =https --proto-redir =https --max-filesize"
    script = "; ".join([
        "set -euo pipefail",
        "umask 077",
        "unset CDPATH TAR_OPTIONS",
        'url="$1"',
        'name="$2"',
        "shift 2",
        "tmp=$(mktemp -d)",
        'tmp=$(realpath -- "$tmp")',
        'cleanup() { rm -rf -- "$tmp"; }',
        "trap cleanup EXIT",
        'cd "$tmp"',
        f'base64 -d <<<"{base64.b64encode(key).decode()}" >key.der',
        f'echo "{record.decode().rstrip()}" >SHA256SUMS',
        f'{curl} 64 -o SHA256SUMS.sig "$url/SHA256SUMS.sig" </dev/null',
        "openssl pkeyutl -verify -pubin -keyform DER -inkey key.der -rawin -in SHA256SUMS -sigfile SHA256SUMS.sig",
        f'{curl} {size} -o "$name" "$url/$name" </dev/null',
        "sha256sum --strict -c SHA256SUMS",
        "mkdir stage",
        'tar --no-same-owner --no-same-permissions -xzf "$name" -C stage',
        "cd stage",
        'bash deploy/install.sh "$@"',
    ])
    return shlex.join(["bash", "-c", script, "link-install", url, archive_name(version)])


def release_readme(command, version):
    template = (Path(__file__).resolve().parents[1] / "README.md").read_text(encoding="utf-8")
    start, end = "<!-- link-install:start -->", "<!-- link-install:end -->"
    if template.count(start) != 1 or template.count(end) != 1 or template.index(end) < template.index(start):
        raise ValueError("expected one installer section in README.md")
    section = (
        f"Paste this command into the root shell on an x86-64 Proxmox node to install Link {version}.\n"
        "It checks the release signature and SHA-256 before running setup. "
        "Append ` --dry-run` to preview.\n\n"
        f"```bash\n{command}\n```\n\n"
        "To keep a local copy, [verify and extract the release](docs/bundles.md).\n"
    )
    return template.split(start)[0] + start + "\n" + section + end + template.split(end)[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    parser.add_argument("directory", type=Path)
    parser.add_argument("--public-key", type=Path, required=True, help="trusted Ed25519 public key (PEM)")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--extract", type=Path, metavar="NEW_DIR", help="stage verified files without running them")
    action.add_argument("--install-url", metavar="HTTPS_URL", help="print a one-line installer for this release")
    parser.add_argument("--readme", action="store_true", help="print the README with the verified installer command")
    args = parser.parse_args()
    if args.readme and args.install_url is None:
        parser.error("--readme requires --install-url")
    try:
        archive, record = read_release(args.directory, args.version)
        key = public_key(args.public_key)
        verify_signature(key, record, read_file(args.directory / "SHA256SUMS.sig", 64))
        files = contents(args.version, archive)
        if args.install_url is not None:
            command = install_command(args.install_url, args.version, record, len(archive), key)
            if args.readme:
                print(release_readme(command, args.version), end="")
            else:
                print(command)
        else:
            if args.extract:
                extract(files, args.extract)
            print(f"Verified {archive_name(args.version)}")
    except (ValueError, OSError, EOFError, tarfile.TarError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"verify-bundle: {error}\n")


if __name__ == "__main__":
    main()
