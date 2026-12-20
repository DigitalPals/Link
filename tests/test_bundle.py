"""Exercise the release CLIs and pasted command without network access or Proxmox."""

import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
VERSION = "1.2.3-beta.1"
NAME = f"link-{VERSION}-linux-amd64.tar.gz"
URL = "https://downloads.example.invalid/link/1.2.3-beta.1"

GO = """#!/usr/bin/env python3
import os, sys
from pathlib import Path
assert os.environ["CGO_ENABLED"] == "0"
assert os.environ["GOOS"] == "linux" and os.environ["GOARCH"] == "amd64"
assert os.environ["GOAMD64"] == "v1" and os.environ["GOFLAGS"] == ""
assert os.environ["GOTOOLCHAIN"] == "go1.27.2" and os.environ["GOWORK"] == "off"
assert sys.argv[1] == "build" and "-trimpath" in sys.argv and "-mod=readonly" in sys.argv
assert "-tags=link_selfhost" in sys.argv
if not os.environ.get("NO_BINARY"):
    Path(sys.argv[sys.argv.index("-o")+1]).write_text(Path.cwd().name + ":" + sys.argv[-1])
"""

CURL = """#!/usr/bin/env python3
import os, sys, shutil
from pathlib import Path
assert sys.argv[1:8] == ["-q", "-fsSL", "--proto", "=https", "--proto-redir", "=https", "--max-filesize"]
assert sys.argv[9] == "-o" and sys.stdin.read() == ""
dest, url = sys.argv[10:]
assert url == os.environ["URL"] + "/" + dest
assert dest in ("SHA256SUMS.sig", os.environ["NAME"])
if os.environ.get("FAIL_DOWNLOAD") == dest:
    sys.exit(22)
shutil.copyfile(Path(os.environ["MIRROR"]) / dest, dest)
"""

INSTALLER = """#!/bin/bash
set -eu
test -x server/callsvc/link-callsvc
test -f MANIFEST.json
read -r answer
printf '%s\\n' "$answer" "$@" >"$MARKER"
exit "$INSTALL_STATUS"
"""


class BundleTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.home = Path(work.name)
        self.repo = self.home / "source tree"
        self.out = self.home / "release"
        self.stage = self.home / "verified"
        self.tmp = self.home / "host tmp"
        self.tmp.mkdir()
        self.key = self.home / "test.key"
        self.pub = self.home / "trusted.pub"
        self.marker = self.home / "installed"
        self.builder = self.repo / "scripts/bundle.py"
        self.verifier = self.repo / "scripts/verify-bundle.py"
        self.env = dict(os.environ, PATH=f"{self.home}:{os.environ['PATH']}", TMPDIR=str(self.tmp),
                        MIRROR=str(self.out), MARKER=str(self.marker), INSTALL_STATUS="0",
                        URL=URL, NAME=NAME, GOFLAGS="-bad", GOARCH="arm64", CGO_ENABLED="1")
        for name, body in (("go", GO), ("curl", CURL)):
            (self.home / name).write_text(body)
            (self.home / name).chmod(0o700)

        # A synthetic checkout, independent of any installer changes in progress.
        self.inputs = {
            "deploy/admin/index.html",
            "scripts/check-tailscale.sh", "scripts/bundle_manifest.py", "scripts/verify-bundle.py",
            "deploy/asterisk.defaults", "deploy/install.sh", "deploy/install.py", "deploy/install-guest.sh",
            "deploy/lan.py", "deploy/bootstrap-container.sh", "deploy/configure-callsvc-ari.sh",
            "deploy/verify-container.sh", "deploy/whatsapp/install.sh", "deploy/whatsapp/link-whatsapp.service",
            "deploy/management/link.py", "deploy/management/link-host.py",
            "deploy/push/configure.py", "deploy/push/store.py",
            "deploy/install-ai.sh", "deploy/ai/install.py", "deploy/ai/bootstrap.sh", "deploy/provision-ai-lxc.sh",
            "deploy/link-ai/install.sh", "deploy/link-ai/link-ai-worker.service", "deploy/link-ai/worker.env.example",
        }
        for name in ("ari asterisk codecs extensions gateway_transport http indications logger modules pjsip rtp").split():
            self.inputs.add(f"server/asterisk/{name}.conf")
        for name in self.inputs:
            self.put(name, f"fixture {name}\n")
        for name in ("scripts/bundle.py", "scripts/bundle_manifest.py", "scripts/verify-bundle.py"):
            shutil.copyfile(ROOT / name, self.repo / name)
        self.put("deploy/install.sh", INSTALLER)
        pins = "".join(
            f'{prefix}_VERSION="1.2_3.4"\n'
            f'{prefix}_TARBALL_URL="https://downloads.example.invalid/release.tar.gz"\n'
            f'{prefix}_TARBALL_SHA256="{"a" * 64}"\n'
            for prefix in ("ASTERISK", "CODEC_OPUS")
        )
        self.put("deploy/asterisk.defaults", pins + 'LINK_PHONES_NOT_HOME="do not include"\n')
        self.put("server/asterisk/gateway_transport.conf", "bind=192.168.9.9:5061\nlocal_net=192.168.9.0/24\n")
        self.put("server/asterisk/pjsip.conf", "permit=127.0.0.1/32\npermit=192.168.9.0/24\nlocal_net=100.64.0.0/10\n")
        for module in ("callsvc", "whatsapp"):
            self.put(f"server/{module}/go.mod", "toolchain go1.27.2\n")
            self.put(f"server/{module}/go.sum", "fixture\n")
        for name in ("server/callsvc/link-callsvc", "docs/inventory.md", "deploy/credentials.env",
                     "deploy/private.sh", "server/asterisk/gateway_voice.conf", "secrets/private"):
            self.put(name, "do not include")
        self.generate_key(self.key, self.pub)

    def put(self, name, text):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def generate_key(self, key, pub):
        subprocess.run(["openssl", "genpkey", "-algorithm", "ED25519", "-out", key], check=True)
        subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", pub], check=True)

    def cli(self, *args, ok=True):
        result = subprocess.run(["python3", *args], env=self.env, cwd=self.home, text=True,
                                capture_output=True, timeout=15)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        if not ok:
            self.assertEqual(result.stdout, "")
            self.assertNotIn("Traceback", result.stderr)
        return result.stdout

    def build(self, *, out=None, ok=True):
        self.cli(self.builder, "build", VERSION, out or self.out, ok=ok)

    def sign(self, *, key=None, ok=True):
        self.cli(self.builder, "sign", VERSION, self.out, "--key", key or self.key, ok=ok)

    def verify(self, *args, ok=True, pub=None):
        return self.cli(self.verifier, VERSION, self.out, "--public-key", pub or self.pub, *args, ok=ok)

    def test_build_sign_and_stage_exactly_the_allowlist(self):
        self.build()
        other = self.home / "second"
        self.build(out=other)
        self.assertEqual((self.out / NAME).read_bytes(), (other / NAME).read_bytes())
        self.verify("--extract", self.stage, ok=False)
        self.assertFalse(self.stage.exists())
        self.sign()
        self.assertEqual({p.name for p in self.out.iterdir()}, {NAME, "SHA256SUMS", "SHA256SUMS.sig"})
        self.verify("--extract", self.stage)
        self.verify("--extract", self.stage, ok=False)
        self.assertFalse(self.marker.exists())
        binaries = {
            "server/callsvc/link-callsvc": "callsvc:./cmd/link-callsvc",
            "server/callsvc/link-ai-worker": "callsvc:./cmd/link-ai-worker",
            "server/whatsapp/link-whatsapp": "whatsapp:.",
        }
        for name, expected in binaries.items():
            self.assertEqual((self.stage / name).read_text(), expected)
            self.assertTrue(os.access(self.stage / name, os.X_OK))
        files = {str(p.relative_to(self.stage)): p.read_bytes() for p in self.stage.rglob("*") if p.is_file()}
        document = json.loads(files.pop("MANIFEST.json"))
        self.assertEqual(files.keys(), self.inputs | binaries.keys())
        self.assertEqual(document, {
            "format": 1, "platform": "linux-amd64", "version": VERSION,
            "files": {name: hashlib.sha256(body).hexdigest() for name, body in files.items()},
        })
        self.assertNotIn(b"do not include", b"".join(files.values()))
        self.assertEqual(len(files["deploy/asterisk.defaults"].splitlines()), 6)
        self.assertNotIn(b"192.168.9.", b"".join(files.values()))
        self.assertIn(b"bind=192.0.2.10:5061", files["server/asterisk/gateway_transport.conf"])
        self.assertIn(b"permit=127.0.0.1/32\npermit=192.0.2.0/24\nlocal_net=100.64.0.0/10",
                      files["server/asterisk/pjsip.conf"])
        self.cli(self.stage / "scripts/verify-bundle.py", VERSION, self.out, "--public-key", self.pub)

    def test_build_rejects_missing_linked_or_invalid_inputs_and_stale_binaries(self):
        path = self.repo / "deploy/install-ai.sh"
        path.unlink()
        self.build(ok=False)
        path.symlink_to(self.repo / "deploy/credentials.env")
        self.build(ok=False)
        path.unlink()
        path.write_text("test")
        self.env["NO_BINARY"] = "1"
        self.build(ok=False)
        del self.env["NO_BINARY"]
        go_sum = self.repo / "server/whatsapp/go.sum"
        go_sum.unlink()
        self.build(ok=False)
        go_sum.write_text("fixture\n")
        self.put("deploy/asterisk.defaults", 'ASTERISK_VERSION="$(exit 1)"\n')
        self.build(ok=False)
        self.cli(self.builder, "build", "../bad", self.out, ok=False)
        self.assertFalse(self.out.exists())

    def test_signing_requires_private_external_key_and_fresh_outputs(self):
        self.build()
        self.build(ok=False)
        for path in (self.repo / "bad.key", self.out / "bad.key"):
            self.generate_key(path, self.home / "bad.pub")
            self.sign(key=path, ok=False)
        linked = self.home / "alias"
        linked.symlink_to(self.key)
        self.sign(key=linked, ok=False)
        self.key.chmod(0o640)
        self.sign(ok=False)
        self.key.chmod(0o600)
        self.sign()
        self.sign(ok=False)

    def test_verifier_refuses_wrong_key_tampering_and_extra_checksum_targets(self):
        self.build()
        self.sign()
        other = self.home / "other.pub"
        self.generate_key(self.home / "other.key", other)
        self.verify("--extract", self.stage, pub=other, ok=False)
        for name in (NAME, "SHA256SUMS.sig", "SHA256SUMS"):
            path = self.out / name
            original = path.read_bytes()
            path.write_bytes(bytes([original[0] ^ 1]) + original[1:])
            self.verify("--extract", self.stage, ok=False)
            self.verify("--install-url", URL, ok=False)
            path.write_bytes(original)
        with (self.out / "SHA256SUMS").open("ab") as sums:
            sums.write(b"0" * 64 + b"  ../../untrusted\n")
        self.verify("--extract", self.stage, ok=False)
        self.assertFalse(self.stage.exists())

    def test_bad_archive_is_neither_signed_nor_staged_even_with_a_valid_signature(self):
        self.build()
        archive = self.out / NAME
        with tarfile.open(archive, "w:gz") as tar:
            bad = tarfile.TarInfo("../outside")
            bad.size = 1
            tar.addfile(bad, io.BytesIO(b"x"))
        sums = self.out / "SHA256SUMS"
        sums.write_text(f"{hashlib.sha256(archive.read_bytes()).hexdigest()}  {NAME}\n")
        self.sign(ok=False)
        subprocess.run(["openssl", "pkeyutl", "-sign", "-inkey", self.key, "-rawin", "-in", sums,
                        "-out", self.out / "SHA256SUMS.sig"], check=True)
        self.verify("--extract", self.stage, ok=False)
        self.assertFalse(self.stage.exists())
        self.assertFalse((self.home / "outside").exists())

    def test_signing_checks_the_internal_manifest(self):
        self.build()
        archive = self.out / NAME
        original = io.BytesIO(archive.read_bytes())
        with tarfile.open(fileobj=original, mode="r:gz") as src, tarfile.open(archive, "w:gz") as dest:
            for entry in src:
                body = src.extractfile(entry).read()
                if entry.name == "deploy/install.sh":
                    body = body.replace(b"answer", b"edited")
                dest.addfile(entry, io.BytesIO(body))
        (self.out / "SHA256SUMS").write_text(f"{hashlib.sha256(archive.read_bytes()).hexdigest()}  {NAME}\n")
        self.sign(ok=False)
        self.assertFalse((self.out / "SHA256SUMS.sig").exists())

    def paste(self, line):
        proc = subprocess.run(["bash", "-c", line + " --dry-run"], input="interactive answer\n", text=True,
                              capture_output=True, env=self.env, cwd=self.home, timeout=15)
        self.assertEqual(list(self.tmp.iterdir()), [], proc.stderr)
        return proc

    def test_one_line_preserves_input_arguments_exit_status_and_cleans_up(self):
        self.build()
        self.sign()
        line = self.verify("--install-url", URL + "/").strip()
        self.assertEqual(len(line.splitlines()), 1)
        self.assertIn(hashlib.sha256((self.out / NAME).read_bytes()).hexdigest(), line)
        result = self.paste(line)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.marker.read_text(), "interactive answer\n--dry-run\n")
        self.env["INSTALL_STATUS"] = "42"
        self.assertEqual(self.paste(line).returncode, 42)

    def test_release_readme_installs_the_exact_verified_archive(self):
        self.build()
        self.sign()
        self.verify("--readme", ok=False)
        self.verify("--install-url", URL, "--readme", ok=False)
        template = (ROOT / "README.md").read_text()
        self.put("README.md", template)
        rendered = self.verify("--install-url", URL, "--readme")
        command = rendered.split("```bash\n", 1)[1].split("\n```", 1)[0]
        self.assertEqual(command + "\n", self.verify("--install-url", URL))
        self.assertIn("Link " + VERSION, rendered)
        self.assertNotIn("There is no public bundle", rendered)
        self.assertEqual((self.repo / "README.md").read_text(), template)
        self.assertEqual(self.paste(command).returncode, 0)
        self.assertTrue(self.marker.exists())

    def test_command_never_runs_on_download_failure_bad_signature_or_replaced_bytes(self):
        self.build()
        self.sign()
        line = self.verify("--install-url", URL).strip()
        self.env["FAIL_DOWNLOAD"] = NAME
        self.assertNotEqual(self.paste(line).returncode, 0)
        del self.env["FAIL_DOWNLOAD"]
        for name in ("SHA256SUMS.sig", NAME):
            path = self.out / name
            original = path.read_bytes()
            path.write_bytes(bytes([original[0] ^ 1]) + original[1:])
            self.assertNotEqual(self.paste(line).returncode, 0)
            path.write_bytes(original)
        # A different valid release with the same version and signer also fails.
        self.out.rename(self.home / "original")
        self.put("deploy/install.sh", INSTALLER + "\n# different release\n")
        self.build()
        self.sign()
        self.assertNotEqual(self.paste(line).returncode, 0)
        # With the original signature the signature check passes, but the
        # replacement is a readable tarball with the wrong SHA-256 digest.
        shutil.copyfile(self.home / "original/SHA256SUMS.sig", self.out / "SHA256SUMS.sig")
        self.assertNotEqual(self.paste(line).returncode, 0)
        self.assertFalse(self.marker.exists())

    def test_untrusted_or_shell_active_urls_do_not_generate_commands(self):
        self.build()
        self.sign()
        for url in ("http://example.invalid", "https://user@example.invalid", URL + "/../dir",
                    URL + "?foo", URL + "/$(id)", URL + "\nwhoami", URL + "'; exit 0"):
            self.verify("--install-url", url, ok=False)
