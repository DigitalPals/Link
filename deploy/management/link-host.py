#!/usr/bin/python3 -I
"""Maintain one self-hosted Link server from a trusted checkout on its Proxmox node."""

import base64
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import stat
import sys
import tempfile
import time

DEPLOY = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path[:0] = [str(DEPLOY / "management"), str(DEPLOY)]
from link import RELEASE, TAG, VERSION, Parser, Server, Stop, document, require, run

STATE = Path("/var/lib/link-maintenance")
KEY = Path("/etc/link/release.pub")
ROOT_UID = 0
CTID = r"[1-9][0-9]{2,8}"
POOL = r"[a-zA-Z][a-zA-Z0-9._-]*"
BIN = "/usr/local/bin"
PROGRAMS = {"link-callsvc": "callsvc/cmd/link-callsvc", "link-whatsapp": "whatsapp"}
OWNERSHIP = "Refusing an unrelated, privileged, locked or reconfigured guest."

# Keep the comparison inside the guest. The stage holds one private digest,
# never a copy of the credentials. Ignore timestamps, messages and history.
IDENTITIES = """
import hashlib, json, sys
from pathlib import Path
action, folder, whatsapp = sys.argv[1:]
root = Path('/var/lib/link-callsvc')
secrets = Path('/etc/link/secrets')
state = json.loads((root / 'state.json').read_bytes())
keys = ('api_token_hash', 'sip_md5_cred', 'push_key', 'enabled', 'revoked')
devices = {k: [v.get(key) for key in keys] for k, v in state['devices'].items()}
pair = state.get('pairing', {})
data = [devices, pair.get('salt'), pair.get('digest'), state.get('worker_token_hash')]
files = [root / 'tls.key', secrets / 'gateway/link.key', secrets / 'callsvc/ari.json']
gateway = secrets / 'gateway/pairing.json'
if gateway.exists():
    files.append(gateway)
if whatsapp == 'yes':
    files.append(secrets / 'whatsapp/service.env')
data.extend(hashlib.sha256(p.read_bytes()).hexdigest() for p in files)
digest = hashlib.sha256(json.dumps(data, sort_keys=True).encode()).digest()
record = Path(folder) / 'identity'
if action == 'save':
    with record.open('xb') as f:
        f.write(digest)
else:
    sys.exit(0 if digest == record.read_bytes() else 1)
"""


def config(ctid, current=True):
    text = run("pct", "config", ctid, "--current", str(int(current)), error=OWNERSHIP)
    cfg = {}
    for line in text.splitlines():
        if line.startswith("#") or not line:
            continue
        key, sep, value = line.partition(": ")
        require(sep and key not in cfg, OWNERSHIP)
        cfg[key] = value
    require(cfg.get("unprivileged") == "1" and cfg.get("ostype") == "debian" and cfg.get("arch") == "amd64"
            and not any(re.match(r"^(?:net[1-9]|mp\d|dev\d|unused\d|hookscript|lxc\.|lock|template)", k) for k in cfg)
            and all(f in ("", "keyctl=0", "nesting=0") for f in cfg.get("features", "").split(","))
            and re.match(POOL + r":(?!/)", cfg.get("rootfs", "")), OWNERSHIP)
    return cfg


def inventory(path, *args):
    error = "Cannot verify the Proxmox cluster inventory."
    text = run("pvesh", "get", path, *args, "--output-format", "json", error=error)
    rows = json.loads(text)
    require(isinstance(rows, list) and all(isinstance(row, dict) for row in rows), error)
    return rows


def unmanaged(ctid):
    for entry in inventory("/cluster/ha/resources"):
        require(entry.get("sid") and entry["sid"] not in ("ct:" + ctid, "vm:" + ctid),
                "Check HA configuration. Link maintenance requires an unmanaged guest.")


class Target(Server):
    def __init__(self, ctid):
        require(re.fullmatch(CTID, ctid), "Invalid server CTID.")
        self.ctid = ctid
        self.pending = STATE / f"pending-{ctid}.json"
        super().__init__(("pct", "exec", ctid, "--"))

    def owned(self):
        cfg = config(self.ctid)
        tags = re.split(r"[,;\s]+", cfg.get("tags", ""))
        marks = [tag for tag in tags if tag.startswith("link-setup-")]
        require(cfg.get("hostname") == "link-server" and "link-selfhosted" in tags and
                len(marks) == 1 and re.fullmatch(TAG, marks[0]) and cfg == config(self.ctid, False), OWNERSHIP)
        if hasattr(self, "settings"):
            require(self.settings["tag"] == marks[0], OWNERSHIP)
        return cfg, marks[0]

    def identify(self):
        guests = [g for g in inventory("/cluster/resources", "--type", "vm")
                  if str(g["vmid"]) == self.ctid or g.get("name") == "link-server" or
                  "link-selfhosted" in re.split(r"[,;\s]+", g.get("tags") or "")]
        require(len(guests) == 1 and str(guests[0]["vmid"]) == self.ctid and guests[0]["type"] == "lxc",
                "Expected one self-hosted Link container in the cluster. Check its ID and any clones.")
        cfg, tag = self.owned()
        require(run("pct", "status", self.ctid, error=OWNERSHIP) == "status: running",
                "The Link server must already be running.")
        super().identify()
        s = self.settings
        nic = {}
        for part in cfg.get("net0", "").split(","):
            key, sep, value = part.partition("=")
            require(sep and key not in nic, OWNERSHIP)
            nic[key] = value
        require(tag == s["tag"] and nic.get("name") == "eth0" and nic.get("bridge") == s["bridge"]
                and nic.get("ip") == s["server_ip"] + "/" + s["lan"].split("/")[1]
                and nic.get("gw") == s["router"] and nic.get("tag") == (str(s["vlan"]) if s["vlan"] else None),
                OWNERSHIP)

    def digest(self, path):
        error = "Missing, linked or incomplete guest binary."
        mode = self.guest("stat", "-c", "%u:%f", path, error=error)
        require(mode == "0:81ed", error)  # root-owned regular file, 0755
        raw = self.guest("sha256sum", "--", path, error=error)
        require(re.fullmatch(r"[a-f0-9]{64}  " + re.escape(path), raw), error)
        return raw[:64]

    def identities(self, folder, action):
        self.guest("python3", "-I", "-c", IDENTITIES, action, folder,
                   "yes" if self.settings["whatsapp"] else "no",
                   error="Cannot verify continuity of Link keys, enrollment and pairings. Check privately.")


def private(path, directory=False):
    mode = path.lstat()
    require(path.resolve() == path and mode.st_uid == ROOT_UID and not mode.st_mode & 0o077 and
            (stat.S_ISDIR(mode.st_mode) if directory else stat.S_ISREG(mode.st_mode) and mode.st_nlink == 1),
            "Use a private, root-owned maintenance directory and regular files.")


def record(path, data):
    with tempfile.NamedTemporaryFile("w", dir=path.parent, encoding="ascii", delete=False) as output:
        try:
            json.dump(data, output, sort_keys=True)
            output.flush()
            os.fsync(output.fileno())
            os.link(output.name, path)
        finally:
            os.unlink(output.name)
    # Make the recovery record durable before swapping any executable.
    sync_directory(path.parent)


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def stamp():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ-") + secrets.token_hex(4)


def checksum(path):
    digest = hashlib.sha256()
    with path.open("rb") as archive:
        for chunk in iter(lambda: archive.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def backup(server):
    server.idle()
    folder = STATE / f"backup-{server.ctid}-{stamp()}"
    folder.mkdir(mode=0o700)
    print(f"Creating private backup {folder.name}.", flush=True)
    # The unprivileged tar process must traverse its scratch directory. Keep
    # the output and catalogue in a separate, owner-only directory.
    run("vzdump", server.ctid, "--mode", "snapshot", "--compress", "zstd", "--dumpdir", str(folder),
        "--tmpdir", "/var/tmp", "--remove", "0", "--quiet", "1", timeout=7200,
        error="Backup failed. Check free space and the private Proxmox task log.")
    archives = list(folder.glob(f"vzdump-lxc-{server.ctid}-*.tar.zst"))
    error = "Incomplete backup. No recovery record was published."
    require(len(archives) == 1 and not archives[0].is_symlink(), error)
    archive = archives[0]
    require(re.fullmatch(rf"vzdump-lxc-{server.ctid}-[0-9_-]+\.tar\.zst", archive.name), error)
    archive.chmod(0o600)
    private(archive)
    tag = server.settings["tag"]
    required = ["./etc/vzdump/pct.conf", "./etc/link/selfhost-verified", "./etc/link/selfhost.json",
                "./etc/link/selfhost-release", "./etc/link/secrets/callsvc/ari.json",
                "./etc/link/secrets/gateway/link.key", "./var/lib/link-callsvc/tls.key",
                "./var/lib/link-callsvc/state.json"]
    whatsapp = ()
    if server.settings["whatsapp"]:
        required.append("./var/lib/link-whatsapp/")
        whatsapp = ("./etc/link/secrets/whatsapp/service.env", "./var/lib/link-whatsapp/session.db")
    listing = run("tar", "--zstd", "--numeric-owner", "-tvf", str(archive), "--no-recursion",
                  *required, *whatsapp, error=error, timeout=7200)
    # Check only archive metadata. An empty directory, link or placeholder
    # cannot stand in for the encrypted session database and its keys.
    members = [line.split(maxsplit=5) for line in listing.splitlines()]
    for path in whatsapp:
        entries = [m for m in members if len(m) == 6 and m[5] == path]
        require(len(entries) == 1 and entries[0][0].startswith("-") and
                re.fullmatch(r"[1-9][0-9]*", entries[0][2]), error)
    require(run("tar", "--zstd", "-xOf", str(archive), "./etc/link/selfhost", error=error, timeout=7200) == tag, error)
    server.owned()
    record(folder / "backup.json", dict(ctid=server.ctid, tag=tag, archive=archive.name, sha256=checksum(archive)))
    print(f"Backup ready. Keep {folder} private and copy it to protected off-node storage.")


def restored_config(ctid, label, detached):
    error = f"Check CT {ctid} in Proxmox. Keep it stopped and isolated."
    require(run("pct", "status", ctid, error=error) == "status: stopped", error)
    cfg = config(ctid)
    require(cfg == config(ctid, False) and cfg.get("hostname") == f"link-{label}-{ctid}" and
            cfg.get("tags") == f"link-{label}" and cfg.get("onboot", "0") == "0" and
            ("net0" not in cfg) == detached, error)


def restore(server, args):
    source, target = server.ctid, args.target_ctid
    require(re.fullmatch(CTID, target) and target != source and re.fullmatch(POOL, args.storage),
            "Choose a new spare --target-ctid and its --storage pool.")
    error = "Expected an intact private Link backup for this source CTID."
    require(re.fullmatch(rf"backup-{source}-[0-9]{{8}}T[0-9]{{6}}Z-[a-f0-9]{{8}}", args.backup), error)
    folder = STATE / args.backup
    private(folder, directory=True)
    private(folder / "backup.json")
    detail = document((folder / "backup.json").read_text(), error)
    require(detail["ctid"] == source and re.fullmatch(TAG, detail["tag"]) and
            re.fullmatch(rf"vzdump-lxc-{source}-[0-9_-]+\.tar\.zst", detail["archive"]), error)
    archive = folder / detail["archive"]
    private(archive)
    require(checksum(archive) == detail["sha256"], error)
    unmanaged(target)
    guests = inventory("/cluster/resources", "--type", "vm")
    require(all(str(g["vmid"]) != target for g in guests), "The spare CTID is already in use.")
    error = f"Restore incomplete. Check spare CT {target} in Proxmox. Do not boot or reconnect it."
    run("pct", "restore", target, str(archive), "--storage", args.storage, "--unprivileged", "1",
        "--unique", "1", "--onboot", "0", "--start", "0", "--hostname", "link-recovery-" + target,
        "--tags", "link-recovery", error=error, timeout=7200)
    restored_config(target, "recovery", False)
    run("pct", "set", target, "--delete", "net0", error=error)
    restored_config(target, "recovery", True)
    print(f"Restored CT {target} is stopped and detached. Follow the privacy checks in docs/maintenance.md before any boot.")


def uninstall(server, confirm):
    ctid = server.ctid
    if confirm is None:
        print(f"Back up CT {ctid}, disable autostart, shut down cleanly and detach its network. Keep all disks.")
        print(f"To retire this server, repeat with --confirm {ctid}.")
        return
    require(confirm == ctid, "Repeat the exact server CTID to confirm retirement.")
    cfg, tag = server.owned()
    require(cfg.get("protection", "0") == "0" and set(re.split(r"[,;\s]+", cfg["tags"])) == {"link-selfhosted", tag},
            "Check protection and extra tags before retirement.")
    unmanaged(ctid)
    backup(server)
    # A backup can take minutes. Re-establish ownership and idleness.
    server.identify()
    unmanaged(ctid)
    server.idle()
    error = f"Retirement incomplete. Check the power, autostart and network settings of CT {ctid}."
    run("pct", "shutdown", ctid, "--timeout", "120", "--forceStop", "0", timeout=150, error=error)
    require(server.owned()[0] == cfg, error)
    require(run("pct", "status", ctid, error=error) == "status: stopped", error)
    run("pct", "set", ctid, "--onboot", "0", "--delete", "net0", "--hostname", "link-retired-" + ctid,
        "--tags", "link-retired", error=error)
    restored_config(ctid, "retired", True)
    print(f"Retired CT {ctid}. Disks, snapshots and backups remain private. Any AI worker is unchanged.")


def install_ai(server, args):
    s = server.settings
    command = ["--lan", s["lan"], "--server-ip", s["server_ip"],
               "--bridge", s["bridge"], "--profile", args.profile]
    if s["vlan"]:
        command.extend(["--vlan", str(s["vlan"])])
    if args.ai_ctid:
        require(re.fullmatch(CTID, args.ai_ctid) and args.ai_ctid != server.ctid, "Choose a spare AI CTID.")
        command.extend(["--ctid", args.ai_ctid])
    if args.storage:
        require(re.fullmatch(POOL, args.storage), "Invalid AI pool.")
        command.extend(["--storage", args.storage])
    if args.install:
        require(args.token_file, "Supply the existing worker token with --token-file. Never put it on the command line.")
        error = "Cannot read the server's public certificate pin."
        pub = server.guest("openssl", "x509", "-in", "/var/lib/link-callsvc/tls.crt", "-pubkey", "-noout", error=error)
        pem = run("openssl", "pkey", "-pubin", "-pubout", data=pub.encode(), error=error)
        der = base64.b64decode("".join(pem.splitlines()[1:-1]), validate=True)
        pin = base64.urlsafe_b64encode(hashlib.sha256(der).digest()).decode().rstrip("=")
        command.extend(["--install", "--pin=" + pin, "--token-file", str(args.token_file.absolute())])
    else:
        require(not args.token_file, "A preview needs no worker token.")
        command.append("--dry-run")
    run_ai(command)


def run_ai(command):
    # Share the trusted installer's progress and fixed diagnostics directly.
    # Never parse or forward a combined stream of guest and installer logs.
    installer = runpy.run_path(str(DEPLOY / "ai/install.py"))
    previous = os.umask(0o077)
    try:
        installer["main"](command, managed=True)
    except installer["SetupError"] as exc:
        raise Stop(f"AI setup failed. {exc}") from None
    finally:
        os.umask(previous)


def version_order(value):
    numbers, _, suffix = value.lstrip("v").partition("-")
    parts = tuple((0, int(v)) if v.isdigit() else (1, v) for v in suffix.split("."))
    return tuple(map(int, numbers.split("."))), not suffix, parts


def verify_release(server, version, directory, stage):
    require(version and len(version) <= 64 and re.fullmatch(VERSION, version) and directory,
            "Give the exact release version and the directory containing all three signed release files.")
    require(server.version == "source" or version == server.version or
            version_order(version) > version_order(server.version), "Refusing an older or ambiguous release.")
    error = "Pin an independently trusted, root-owned Ed25519 public key at /etc/link/release.pub."
    try:
        for path in (KEY.parent, KEY):
            info = path.lstat()
            require(info.st_uid == ROOT_UID and not info.st_mode & 0o022 and path.resolve() == path, error)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, error)
    except OSError:
        raise Stop(error) from None
    # Always execute the verifier from *this* trusted tree. Never import or run
    # a script from the download, even after verification.
    run(sys.executable, "-EsB", str(DEPLOY.parent / "scripts/verify-bundle.py"), version, str(directory.absolute()),
        "--public-key", str(KEY), "--extract", str(stage), timeout=180,
        error="Release verification failed. Check the trusted key, version, signature, archive and manifest.")
    files = {}
    for name in programs(server):
        path = stage / "server" / name.removeprefix("link-") / name
        data = path.read_bytes()
        fields = (b"path\tgithub.com/DigitalPals/link/server/" + PROGRAMS[name].encode() + b"\n",
                  b"build\tCGO_ENABLED=0\n", b"build\tGOOS=linux\n", b"build\tGOARCH=amd64\n")
        if name == "link-callsvc":
            fields += (b"build\t-tags=link_selfhost\n",)
        require(data.startswith(b"\x7fELF\x02\x01") and data[18:20] == b"\x3e\x00" and
                all(field in data for field in fields), "Expected static Linux amd64 Link service binaries.")
        files[name] = path
    return files


def programs(server):
    return ["link-whatsapp", "link-callsvc"] if server.settings["whatsapp"] else ["link-callsvc"]


def stage_files(server, files, folder, previous, incoming):
    error = "Guest staging or checksum verification failed. Live binaries are unchanged."
    for name, path in files.items():
        new = f"{folder}/{name}.new"
        old = f"{folder}/{name}.old"
        run("pct", "push", server.ctid, str(path), new, "--perms", "0755", timeout=180, error=error)
        require(server.digest(new) == incoming[name], error)
        # Preserve the old inode so an aborted swap before restart can also
        # prove the running process already uses the restored executable.
        server.guest("ln", "-T", "--", f"{BIN}/{name}", old, error=error)
        require(server.digest(old) == previous[name], error)
    server.identities(folder, "save")
    server.guest("sync", "-f", folder, error=error)


def running(server, name):
    error = "Cannot establish which service executable is running."
    pid = server.guest("systemctl", "show", "-p", "MainPID", "--value", name + ".service", error=error)
    require(re.fullmatch(r"[1-9][0-9]*", pid), error)
    server.guest("test", f"/proc/{pid}/exe", "-ef", f"{BIN}/{name}", error=error)


def wait_for(probe):
    deadline = time.monotonic() + 90
    while True:
        try:
            return probe()
        except Stop:
            if time.monotonic() >= deadline:
                raise
            time.sleep(2)


def wait_ready(server, before, folder):
    def check():
        for name in programs(server):
            running(server, name)
        after = server.inspect(doctor=True)
        server.identities(folder, "verify")
        require(all(after[k] == before[k] for k in ("phones", "gateway", "calls", "sms", "whatsapp"))
                and after["push"] >= before["push"] and (before["api"] != "ok" or after["api"] == "ok"),
                "Phone, push, Gateway, WhatsApp or HTTPS readiness regressed.")

    wait_for(check)


def set_version(server, version):
    error = "Could not commit the service release marker."
    script = """tmp=$(mktemp /etc/link/.release.XXXXXXXXXX)
trap 'rm -f -- "$tmp"' EXIT
printf '%s\\n' "$1" >"$tmp"
mv -fT -- "$tmp" "$2"
sync -f "$2" """
    server.guest("sh", "-ceu", script, "_", version, RELEASE, error=error)
    require(server.guest("cat", RELEASE, error=error) == version, error)


def cleanup(server, folder):
    error = f"Check the private staging directory {folder} inside the guest."
    paths = [f"{folder}/{name}.{suffix}" for name in programs(server) for suffix in ("old", "new")]
    try:
        server.owned()
        server.guest("rm", "-f", "--", *paths, folder + "/identity", error=error)
        server.guest("rmdir", "--", folder, error=error)
    except Stop:
        print(error, file=sys.stderr)


def finish(server, folder, version):
    set_version(server, version)
    server.pending.unlink()
    sync_directory(server.pending.parent)
    cleanup(server, folder)


def recover(server):
    error = "Cannot verify the interrupted update. Keep its snapshot and recovery files."
    private(server.pending)
    tx = document(server.pending.read_text(), error)
    folder = tx["folder"]
    require(re.fullmatch(re.escape(BIN) + r"/\.link-update\.[A-Za-z0-9]{10}", folder)
            and tx["tag"] == server.settings["tag"] and server.version in (tx["version"], tx["target"])
            and (tx["version"] == "source" or re.fullmatch(VERSION, tx["version"])), error)
    # First restore the old executables *on disk*. Rename does not interrupt
    # an in-flight call. Never rewind state, pairing records or SMS journals.
    for name in programs(server):
        live = f"{BIN}/{name}"
        old = f"{folder}/{name}.old"
        current = server.digest(live)
        expected = tx["previous"][name]
        if current == expected:
            continue
        require(current == tx["incoming"][name] and server.digest(old) == expected, error)
        server.guest("mv", "-fT", "--", old, live, error=error)
        require(server.digest(live) == expected, error)
    for name in reversed(programs(server)):
        try:
            running(server, name)
        except Stop:
            unit = name + ".service"
            state = server.guest("systemctl", "show", "-p", "ActiveState", "--value", unit, error=error)
            if state in ("failed", "inactive"):
                # Start only a known stopped service. Never force a restart
                # when the call process or channel state cannot be established.
                require(server.guest("systemctl", "show", "-p", "MainPID", "--value", unit, error=error) == "0"
                        and server.channels() == (0, 0), error)
                server.guest("systemctl", "start", unit, error=error, timeout=120)
            else:
                require(state == "active", error)
                server.idle(recovery=True)
                server.guest("systemctl", "restart", unit, error=error, timeout=120)
            if name == "link-callsvc" and server.settings["whatsapp"]:
                # The next idle check needs the original admin socket and ARI
                # connection back. A fresh call still blocks that restart.
                wait_for(server.activity)
    wait_ready(server, tx["before"], folder)
    finish(server, folder, tx["version"])
    print("Previous binaries restored and checked. Current data and the snapshot were kept.")


def apply(server, version, files):
    previous = {name: server.digest(f"{BIN}/{name}") for name in files}
    incoming = {name: checksum(path) for name, path in files.items()}
    for name in files:
        running(server, name)
    before = server.inspect(doctor=True)
    require(before["gateway"] in ("paired", "empty"), "Finish or cancel Gateway pairing before updating.")
    if version == server.version:
        require(incoming == previous, "This version is already recorded with different binaries.")
        print("Already installed and healthy. No restart needed.")
        return
    snapshot = "link-" + stamp()
    server.idle()
    run("pct", "snapshot", server.ctid, snapshot, "--description", "Before Link service update",
        error="Snapshot failed. Check storage support and free space. Nothing was installed.", timeout=300)
    print(f"Recovery snapshot {snapshot}.", flush=True)
    server.identify()
    error = "Could not prepare a private guest staging directory."
    folder = server.guest("mktemp", "-d", BIN + "/.link-update.XXXXXXXXXX", error=error)
    require(re.fullmatch(re.escape(BIN) + r"/\.link-update\.[A-Za-z0-9]{10}", folder), error)
    try:
        stage_files(server, files, folder, previous, incoming)
        server.idle()
        record(server.pending, dict(tag=server.settings["tag"], version=server.version, target=version,
                                    previous=previous, incoming=incoming, folder=folder, before=before, snapshot=snapshot))
    except (Stop, OSError, KeyboardInterrupt):
        if not server.pending.exists():
            cleanup(server, folder)
        raise
    try:
        for name in files:
            if previous[name] == incoming[name]:
                continue
            live, new = f"{BIN}/{name}", f"{folder}/{name}.new"
            error = f"Failed to replace and restart {name}."
            server.owned()
            require(server.digest(live) == previous[name] and server.digest(new) == incoming[name], error)
            server.idle()
            server.guest("mv", "-fT", "--", new, live, error=error)
            require(server.digest(live) == incoming[name], error)
            server.idle()
            server.guest("systemctl", "restart", name + ".service", error=error, timeout=120)
            wait_ready(server, before, folder)
        if previous == incoming:
            wait_ready(server, before, folder)
        finish(server, folder, version)
    except (Stop, OSError, KeyboardInterrupt):
        if not server.pending.exists():
            raise
        print("Update failed. Restoring previous service binaries.", file=sys.stderr)
        try:
            server.identify()
            recover(server)
        except (Stop, OSError, KeyboardInterrupt):
            raise Stop(f"Recovery incomplete. Keep snapshot {snapshot}. Check the line and retry update --recover.") from None
        raise Stop("Update rolled back. Check the release and run link doctor before retrying.") from None
    print(f"Link service update {version} verified. Snapshot {snapshot} retained.")


def options(argv):
    parser = Parser(prog="deploy/management/link-host.py", description=__doc__, allow_abbrev=False)
    parser.add_argument("--ctid", required=True, help="existing Link server ID (source ID for restore)")
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("status", help="show current server status")
    commands.add_parser("doctor", help="run server and Gateway checks")
    commands.add_parser("backup", help="create a private local vzdump backup")
    p = commands.add_parser("restore", allow_abbrev=False, help="restore to an isolated, stopped spare CT")
    p.add_argument("backup", help="backup ID printed by backup")
    p.add_argument("--target-ctid", required=True, help="unused spare container ID")
    p.add_argument("--storage", required=True, help="rootdir pool for the spare")
    p = commands.add_parser("uninstall", allow_abbrev=False, help="retire Link, keeping the disks (preview by default)")
    p.add_argument("--confirm", metavar="ID", help="repeat the server ID to back up, stop and detach")
    p = commands.add_parser("install", allow_abbrev=False, help="preview or add the separate AI worker")
    p.add_argument("addon", choices=("ai",))
    p.add_argument("--install", action="store_true", help="create the AI container and download models")
    p.add_argument("--token-file", type=Path, help="root-owned 0600 worker token file for --install")
    p.add_argument("--ai-ctid", help="unused worker ID")
    p.add_argument("--storage", help="worker storage pool")
    p.add_argument("--profile", default="auto", choices=("auto", "compact", "full"))
    p = commands.add_parser("update", allow_abbrev=False, help="verify a signed bundle and update service binaries")
    p.add_argument("version", nargs="?", help="expected version, e.g. 1.0.1")
    p.add_argument("directory", nargs="?", type=Path, help="directory with the archive, SHA256SUMS and signature")
    p.add_argument("--recover", action="store_true", help="retry rollback of an interrupted update")
    return parser.parse_args(argv)


def main(argv):
    args = options(argv)
    require(os.geteuid() == ROOT_UID, "Run this command as root on the Proxmox node.")
    server = Target(args.ctid)
    if args.action in ("status", "doctor") or (args.action == "install" and not args.install) or (
            args.action == "uninstall" and args.confirm is None):
        if server.pending.exists():
            print("An update is incomplete. Check the line and run update --recover on this node.")
        server.identify()
        if args.action == "install":
            install_ai(server, args)
        elif args.action == "uninstall":
            uninstall(server, None)
        else:
            server.inspect(doctor=args.action == "doctor", show=True)
        return
    STATE.mkdir(mode=0o700, exist_ok=True)
    private(STATE, directory=True)
    with (STATE / ".lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Stop("Another maintenance command is running on this node.") from None
        if args.action == "restore":
            restore(server, args)
            return
        server.identify()
        if args.action == "update" and args.recover:
            require(not args.version and not args.directory and server.pending.exists(),
                    "Use update --recover alone, only for an interrupted update.")
            recover(server)
            return
        require(not server.pending.exists(), "An update is incomplete. Check the line and run update --recover.")
        if args.action == "backup":
            backup(server)
        elif args.action == "uninstall":
            uninstall(server, args.confirm)
        elif args.action == "install":
            install_ai(server, args)
        elif args.action == "update":
            with tempfile.TemporaryDirectory(dir=STATE) as folder:
                files = verify_release(server, args.version, args.directory, Path(folder) / "verified")
                apply(server, args.version, files)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Stop as exc:
        sys.exit(f"Link: {exc}")
    except (OSError, ValueError, TypeError, KeyError, RecursionError, KeyboardInterrupt):
        sys.exit("Link maintenance interrupted or metadata unavailable. Check status and any pending recovery.")
