"""The Link Linux/amd64 bundle format, shared by the builder and offline verifier."""

import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile


# Never walk the checkout or glob configs. These are all the files an install may use.
SOURCES = (
    "deploy/admin/index.html",
    "deploy/install.sh",
    "deploy/install.py",
    "deploy/install-guest.sh",
    "deploy/lan.py",
    "deploy/asterisk.defaults",
    "deploy/bootstrap-container.sh",
    "deploy/configure-callsvc-ari.sh",
    "deploy/verify-container.sh",
    "deploy/whatsapp/install.sh",
    "deploy/whatsapp/link-whatsapp.service",
    "deploy/management/link.py",
    "deploy/management/link-host.py",
    "deploy/push/configure.py",
    "deploy/push/store.py",
    "deploy/install-ai.sh",
    "deploy/ai/install.py",
    "deploy/ai/bootstrap.sh",
    "deploy/provision-ai-lxc.sh",
    "deploy/link-ai/install.sh",
    "deploy/link-ai/link-ai-worker.service",
    "deploy/link-ai/worker.env.example",
    "scripts/check-tailscale.sh",
    "scripts/verify-bundle.py",
    "scripts/bundle_manifest.py",
    "server/asterisk/ari.conf",
    "server/asterisk/asterisk.conf",
    "server/asterisk/codecs.conf",
    "server/asterisk/extensions.conf",
    "server/asterisk/gateway_transport.conf",
    "server/asterisk/http.conf",
    "server/asterisk/indications.conf",
    "server/asterisk/logger.conf",
    "server/asterisk/modules.conf",
    "server/asterisk/pjsip.conf",
    "server/asterisk/rtp.conf",
)
BINARIES = {
    "server/callsvc/link-callsvc": "./cmd/link-callsvc",
    "server/callsvc/link-ai-worker": "./cmd/link-ai-worker",
    "server/whatsapp/link-whatsapp": ".",
}
MANIFEST = "MANIFEST.json"
MEMBERS = {*SOURCES, *BINARIES, MANIFEST}
MAX_BYTES = 256 * 1024 * 1024


def archive_name(version):
    if len(version) > 64 or not re.fullmatch(r"v?[0-9]+\.[0-9]+\.[0-9]+(?:-[a-zA-Z0-9]+(?:[.-][a-zA-Z0-9]+)*)?", version):
        raise ValueError("use a release version like 1.0.0 or 1.0.0-beta.1")
    return f"link-{version}-linux-amd64.tar.gz"


def mode(name):
    return 0o755 if name in BINARIES or name.endswith((".sh", ".py")) else 0o644


def manifest(version, files):
    data = {
        "format": 1,
        "platform": "linux-amd64",
        "version": version,
        "files": {name: hashlib.sha256(body).hexdigest() for name, body in files.items() if name != MANIFEST},
    }
    return (json.dumps(data, sort_keys=True, indent=2) + "\n").encode()


def read_file(path, limit=MAX_BYTES):
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= limit:
        raise ValueError(f"missing, linked, empty or oversized file: {path}")
    return path.read_bytes()


def checksums(version, archive):
    return f"{hashlib.sha256(archive).hexdigest()}  {archive_name(version)}\n".encode()


def read_release(directory, version):
    archive = read_file(directory / archive_name(version))
    record = checksums(version, archive)
    if read_file(directory / "SHA256SUMS", len(record)) != record:
        raise ValueError("SHA256SUMS does not match the requested archive")
    return archive, record


def contents(version, archive):
    """Validate all paths, types, permissions and contents before writing any file."""
    files = {}
    remaining = MAX_BYTES
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for item in tar:
            if (item.name not in MEMBERS or item.name in files or item.type != tarfile.REGTYPE
                    or item.pax_headers or item.mode != mode(item.name) or not 0 < item.size <= remaining):
                raise ValueError("unexpected, repeated or invalid archive entry")
            files[item.name] = tar.extractfile(item).read()
            remaining -= item.size
    if files.keys() != MEMBERS or files[MANIFEST] != manifest(version, files):
        raise ValueError("missing files or inconsistent bundle manifest")
    return files


def public_key(path, *, private=False):
    """Return canonical SubjectPublicKeyInfo bytes for the key pinned by the operator."""
    command = ["openssl", "pkey", "-in", str(path), "-pubout", "-outform", "DER"]
    if not private:
        command.append("-pubin")
    der = subprocess.check_output(command)
    # RFC 8410, section 10.1. Only a public Ed25519 key can go into a command.
    if len(der) != 44 or not der.startswith(bytes.fromhex("302a300506032b6570032100")):
        raise ValueError("expected an Ed25519 key")
    return der


def verify_signature(key, record, signature):
    # Ed25519 in OpenSSL 3 needs a seekable input. Check the same bytes we read
    # and hashed, even if a download gets replaced while verification runs.
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "key.der").write_bytes(key)
        (root / "SHA256SUMS").write_bytes(record)
        (root / "SHA256SUMS.sig").write_bytes(signature)
        subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", "key.der",
             "-rawin", "-in", "SHA256SUMS", "-sigfile", "SHA256SUMS.sig"],
            cwd=root, stdout=subprocess.DEVNULL, check=True,
        )
