#!/usr/bin/env python3
"""Build a Link release from this checkout, or sign a reviewed build offline."""

import argparse
import gzip
import io
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile

from bundle_manifest import (
    BINARIES, MANIFEST, MAX_BYTES, SOURCES, archive_name, checksums, contents,
    manifest, mode, public_key, read_file, read_release, verify_signature,
)

ROOT = Path(__file__).resolve().parents[1]


def build_pins(data):
    """Keep only six literal upstream build pins. Never source the operator's defaults."""
    defaults = data.decode()
    values = []
    for package in ("ASTERISK", "CODEC_OPUS"):
        for field, pattern in (
            ("VERSION", r"[0-9][0-9._-]*"),
            ("TARBALL_URL", r"https://[a-zA-Z0-9._/-]+"),
            ("TARBALL_SHA256", r"[0-9a-f]{64}"),
        ):
            key = f"{package}_{field}"
            entries = re.findall(rf"^{key}=(.*)$", defaults, re.MULTILINE)
            if len(entries) != 1 or not re.fullmatch(f'"{pattern}"', entries[0]):
                raise ValueError(f"missing or invalid {key} in deploy/asterisk.defaults")
            values.append(f"{key}={entries[0]}\n")
    return "".join(values).encode()


def source(name):
    path = ROOT / name
    if path.resolve() != path:
        raise ValueError(f"linked bundle input: {name}")
    data = read_file(path)
    if name == "deploy/asterisk.defaults":
        return build_pins(data)
    if name in ("server/asterisk/pjsip.conf", "server/asterisk/gateway_transport.conf"):
        # The installer renders these keys for the selected LAN. Ship TEST-NET-1
        # in place of the reference installation's LAN and Gateway listener.
        data = re.sub(rb"(?m)^(permit|local_net)=(?!127\.0\.0\.1/32$|100\.64\.0\.0/10$).+$",
                      rb"\1=192.0.2.0/24", data)
        if name.endswith("/gateway_transport.conf"):
            data = re.sub(rb"(?m)^bind=.+$", b"bind=192.0.2.10:5061", data)
    return data


def build_binary(name, package, tmp):
    module = Path(name).parent
    go_mod = source(str(module / "go.mod"))
    source(str(module / "go.sum"))
    toolchain = re.search(rb"(?m)^toolchain (go[0-9]+\.[0-9]+\.[0-9]+)$", go_mod)
    if not toolchain:
        raise ValueError(f"missing Go toolchain pin in {module}/go.mod")
    dest = tmp / Path(name).name
    env = dict(os.environ, CGO_ENABLED="0", GOOS="linux", GOARCH="amd64", GOAMD64="v1",
               GOTOOLCHAIN=toolchain[1].decode(), GOENV="off", GOFLAGS="", GOWORK="off", GOEXPERIMENT="")
    subprocess.run(
        ["go", "build", "-tags=link_selfhost", "-mod=readonly", "-trimpath", "-buildvcs=false", "-buildmode=exe",
         "-o", str(dest), package],
        cwd=ROOT / module, env=env, check=True,
    )
    return read_file(dest)


def build(version, out):
    name = archive_name(version)
    if out.exists() or out.is_symlink():
        raise ValueError("use a new release directory")
    files = {path: source(path) for path in SOURCES}
    with tempfile.TemporaryDirectory() as tmp:
        for path, package in BINARIES.items():
            files[path] = build_binary(path, package, Path(tmp))
    files[MANIFEST] = manifest(version, files)
    if sum(map(len, files.values())) > MAX_BYTES:
        raise ValueError("bundle too large")

    # Fixed order, owners, modes and timestamps. No machine paths or gzip filename.
    buffer = io.BytesIO()
    with gzip.GzipFile(fileobj=buffer, mode="wb", mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode="w", format=tarfile.USTAR_FORMAT) as tar:
            for path, body in sorted(files.items()):
                item = tarfile.TarInfo(path)
                item.size = len(body)
                item.mode = mode(path)
                tar.addfile(item, io.BytesIO(body))
    archive = buffer.getvalue()
    out.mkdir(mode=0o700, parents=True)
    (out / name).write_bytes(archive)
    (out / "SHA256SUMS").write_bytes(checksums(version, archive))
    print(f"Built unsigned {out / name}")


def sign(version, out, key):
    resolved = key.resolve(strict=True)
    info = key.lstat()
    if (resolved.is_relative_to(ROOT) or resolved.is_relative_to(out.resolve()) or key.is_symlink()
            or not key.is_file() or info.st_nlink != 1 or info.st_uid != os.geteuid() or info.st_mode & 0o077):
        raise ValueError("use a private, owner-only signing key outside the checkout and release directory")
    archive, record = read_release(out, version)
    contents(version, archive)
    public = public_key(resolved, private=True)
    with tempfile.TemporaryDirectory() as tmp:
        sums = Path(tmp) / "SHA256SUMS"
        sums.write_bytes(record)
        signature = subprocess.check_output(
            ["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(resolved), "-in", str(sums)]
        )
    verify_signature(public, record, signature)
    with (out / "SHA256SUMS.sig").open("xb") as dest:
        dest.write(signature)
    print(f"Signed {out / 'SHA256SUMS'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    for verb in ("build", "sign"):
        command = commands.add_parser(verb)
        command.add_argument("version")
        command.add_argument("directory", type=Path)
        if verb == "sign":
            command.add_argument("--key", required=True, type=Path, help="external Ed25519 private key (PEM)")
    args = parser.parse_args()
    try:
        if args.action == "build":
            build(args.version, args.directory)
        else:
            sign(args.version, args.directory, args.key)
    except (ValueError, OSError, EOFError, tarfile.TarError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"bundle: {error}\n")


if __name__ == "__main__":
    main()
