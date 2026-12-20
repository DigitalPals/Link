"""Initial push setup, executed in the Link guest by configure.py."""

import json
import os
from pathlib import Path
import stat
import sys
import tempfile


def store(directory, files):
    if list(files) not in (["fcm-service-account.json"], ["apns.p8", "apns.json"]):
        raise ValueError("Unexpected push files")
    info = directory.lstat()
    if (directory.resolve() != directory or not stat.S_ISDIR(info.st_mode)
            or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700):
        raise ValueError("Expected a private secrets directory")

    # Stage all files first, then link without replacing anything. A retry can
    # finish an interrupted pair. Make the APNs config visible after its key.
    with tempfile.TemporaryDirectory(dir=directory) as work:
        new = []
        for name, value in files.items():
            dest = directory / name
            try:
                info = dest.lstat()
            except FileNotFoundError:
                staged = Path(work) / name
                with staged.open("xb") as f:
                    os.fchmod(f.fileno(), 0o600)
                    f.write(value.encode())
                new.append((staged, dest))
                continue
            if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_uid != os.geteuid()
                    or stat.S_IMODE(info.st_mode) != 0o600 or dest.read_bytes() != value.encode()):
                raise ValueError("Refusing to replace push credentials")
        for staged, dest in new:
            os.link(staged, dest)


if __name__ == "__main__":
    if os.geteuid() != 0 or not Path("/etc/link/selfhost-verified").is_file():
        sys.exit("Expected a verified Link installation")
    store(Path("/etc/link/secrets/callsvc"), json.load(sys.stdin))
