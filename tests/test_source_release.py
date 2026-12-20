"""Offline checks for a source release, run from a complete Git checkout."""

import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import unittest


ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "tests" / "reviewed-assets.sha256"
PRIVATE_PATH = re.compile(
    r"(^|/)(?:\.env(?:\..*)?|secrets?|id_(?:rsa|ed25519|ecdsa|dsa)|google-services\.json|"
    r"\.(?:netrc|npmrc|git-credentials)|[^/]*service[-_]?account[^/]*\.json|"
    r"GoogleService-Info\.plist|(?:firebase|keystore|local|signing)\.properties|"
    r"[^/]+\.(?:env|key|pem|p8|p12|pfx|jks|bks|keystore|mobileprovision|db|sqlite|"
    r"vcf|har|log|ovpn|tfstate|tfstate\.backup|ppk|pcap|pcapng|wav|m4a|mp3|ogg|apk|ipa|aab))($|/)", re.IGNORECASE
)
PRIVATE_KEY = re.compile(
    rb"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY(?: BLOCK)?-----|^PuTTY-User-Key-File-\d+:",
    re.MULTILINE,
)


class SourceReleaseTests(unittest.TestCase):
    def test_sensitive_inputs(self):
        for name in (".netrc", "keys/id_ecdsa", "logs/call.HAR", "contacts.vcf",
                     "dev/service-account-demo.json", "infra/app.tfstate.backup"):
            self.assertRegex(name, PRIVATE_PATH)
        for label in (b"OPENSSH PRIVATE KEY", b"PGP PRIVATE KEY BLOCK"):
            self.assertRegex(b"-----BEGIN " + label + b"-----", PRIVATE_KEY)
        self.assertRegex(b"PuTTY-User-Key-File-" + b"3: test", PRIVATE_KEY)
        self.assertIsNone(PRIVATE_KEY.search(b"-----BEGIN CERTIFICATE-----"))

    def test_codec_warning_in_offline_plan(self):
        # Keep host discovery offline even if Proxmox tools are installed.
        plan = subprocess.check_output(
            [sys.executable, "deploy/install.py", "--dry-run", "--yes", "--bridge", "vmbr1",
             "--lan", "192.168.8.0/24", "--router", "192.168.8.254", "--server-ip", "192.168.8.20",
             "--gateway-ip", "192.168.8.21", "--tailscale-routers", "none"],
            cwd=ROOT, env=dict(os.environ, PATH=os.devnull, PYTHONIOENCODING="utf-8"),
            stdin=subprocess.DEVNULL, encoding="utf-8",
        )
        self.assertIn("Offline dry run", plan)
        self.assertIn("proprietary codec_opus", plan)
        self.assertIn("accepting Digium", plan)

    def test_tracked_files(self):
        reviewed = {}
        for line in ASSETS.read_text().splitlines():
            digest, name = line.split("  ", 1)
            self.assertNotIn(name, reviewed)
            reviewed[name] = digest

        files = subprocess.check_output(["git", "ls-files", "-z", "--stage"], cwd=ROOT)
        for record in files.rstrip(b"\0").split(b"\0"):
            header, raw = record.split(b"\t", 1)
            name = raw.decode()
            with self.subTest(path=name):
                self.assertIn(header.split()[0], (b"100644", b"100755"))
                self.assertIsNone(PRIVATE_PATH.search(name), "review sensitive path")
                path = ROOT / name
                self.assertFalse(path.is_symlink())
                data = path.read_bytes()
                self.assertIsNone(PRIVATE_KEY.search(data), "private key marker")
                if name in reviewed:
                    self.assertEqual(hashlib.sha256(data).hexdigest(), reviewed.pop(name),
                                     "review changed asset and its license")
                else:
                    self.assertFalse(b"\0" in data, "unreviewed binary")
                    try:
                        data.decode()
                    except UnicodeDecodeError:
                        self.fail("unreviewed binary or non-UTF-8 text")
        self.assertFalse(reviewed, "missing reviewed files")

    def test_license_scope(self):
        for name in ("NOTICE.md", "README.md", "CONTRIBUTING.md", "docs/license-inventory.md"):
            text = (ROOT / name).read_text(encoding="utf-8")
            self.assertIn("AGPL-3.0-only", text)
            self.assertIn("Gateway", text)
        gateway = (ROOT / "gateway/licenses/THIRD_PARTY_NOTICES.md").read_text(encoding="utf-8")
        grant = " ".join((ROOT / "gateway/LICENSE").read_text(encoding="utf-8").split())
        self.assertIn("GPL-2.0-or-later", grant)
        self.assertIn("linking with any library licensed under the Apache License, Version 2.0", grant)
        self.assertIn("either version 2 of the License, or (at your option) any later version", gateway)
        self.assertIn("linking with any library licensed under the Apache License, Version 2.0", gateway)
        self.assertIn("Shizuku-MIT.txt", gateway)
