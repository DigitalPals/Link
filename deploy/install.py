"""Install a fresh Link server on Proxmox. All guest changes run in install-guest.sh."""

import argparse
import getpass
import hashlib
import io
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import warnings

from lan import DIALING_PROFILES, exclusions

ROOT = Path(__file__).resolve().parents[1]
TEMPLATE = r"debian-13-standard_[0-9][0-9.+~-]*_amd64\.tar\.(?:zst|xz|gz)"
NAME = "link-server"
TAG = "link-selfhosted"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def output(*args):
    return subprocess.check_output(args, text=True, stdin=subprocess.DEVNULL).strip()


def run(*args, data=b""):
    subprocess.run(args, input=data, check=True)


def options():
    p = argparse.ArgumentParser(prog="deploy/install.sh", description=__doc__, allow_abbrev=False)
    p.add_argument("--dry-run", action="store_true", help="plan only, no changes or downloads")
    p.add_argument("--yes", action="store_true", help="accept the plan including template download, no prompts")
    p.add_argument("--lan", help="private home IPv4 network, e.g. 192.168.8.0/24")
    p.add_argument("--server-ip", help="free static IP outside the DHCP pool")
    p.add_argument("--router", help="default router on that LAN")
    p.add_argument("--gateway-ip", help="reserved Wi-Fi address of the Gateway phone")
    p.add_argument("--tailscale-routers", help="VPN subnet routers with source NAT, comma separated, or none")
    p.add_argument("--bridge", help="existing Proxmox Linux bridge")
    p.add_argument("--vlan", type=int, help="optional VLAN tag on the guest NIC")
    p.add_argument("--ctid", help="container ID (default: previous installation or next free ID)")
    p.add_argument("--storage", help="active rootdir pool")
    p.add_argument("--template", help="cached Debian 13 standard amd64 template volume ID")
    p.add_argument("--dialing-profile", choices=DIALING_PROFILES,
                   help="match the Link and Gateway app builds (default: nl-generic)")
    p.add_argument("--whatsapp", action=argparse.BooleanOptionalAction,
                   help="add WhatsApp (with --yes, supply primary account digits on stdin)")
    return p.parse_args()


def ask(label, default=None):
    suffix = f" [{default}]" if default else ""
    return input(f"{label}{suffix}: ").strip() or default


def configure(a, pve, interactive):
    bridges, addresses, route = [], [], {}
    if pve:
        bridges = [nic["ifname"] for nic in json.loads(output("ip", "-j", "link", "show", "type", "bridge"))]
        addresses = [(nic["ifname"], ipaddress.IPv4Interface(f"{addr['local']}/{addr['prefixlen']}"))
                     for nic in json.loads(output("ip", "-j", "-4", "addr", "show")) for addr in nic["addr_info"]]
        routes = json.loads(output("ip", "-j", "-4", "route", "show", "default"))
        if routes:
            route = min(routes, key=lambda r: r.get("metric", 0))
    if not a.bridge:
        suggested = route.get("dev") if route.get("dev") in bridges else (bridges[0] if len(bridges) == 1 else None)
        a.bridge = ask("LAN bridge", suggested) if interactive else suggested
    require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,14}", a.bridge or ""), "Choose a Linux bridge with --bridge")
    require(not pve or a.bridge in bridges, "That Linux bridge does not exist on this node")
    require(a.vlan is None or 1 <= a.vlan <= 4094, "--vlan must be 1 to 4094")
    if interactive:
        network = next((str(addr.network) for name, addr in addresses if name == a.bridge and not a.vlan), None)
        router = route.get("gateway") if route.get("dev") == a.bridge and not a.vlan else None
        a.lan = a.lan or ask("Home IPv4 network including prefix", network)
        a.router = a.router or ask("Default router", router)
        a.server_ip = a.server_ip or ask("Unused static IP for Link, outside the DHCP pool")
        a.gateway_ip = a.gateway_ip or ask("Reserved Wi-Fi IP of your Gateway phone")
        a.tailscale_routers = a.tailscale_routers or ask("VPN subnet router IPs separated by commas, or type none")
        if a.dialing_profile is None:
            print("Use the same profile when building Link and Gateway.")
            a.dialing_profile = ask("Dialing profile (nl-generic, nl-odido with voicemail, be-generic for Belgian mobiles)", "nl-generic")
        if a.whatsapp is None:
            a.whatsapp = ask("Add the optional WhatsApp bridge? y/N", "n").lower() in ("y", "yes")
    require(all((a.lan, a.router, a.server_ip, a.gateway_ip, a.tailscale_routers)),
            "Supply --lan, --router, --server-ip, --gateway-ip and --tailscale-routers (or run interactively)")
    a.routers = exclusions(a.lan, a.server_ip, a.router, a.gateway_ip, a.tailscale_routers)
    for _, addr in addresses:
        require(str(addr.ip) not in (a.server_ip, a.gateway_ip), "Server and Gateway addresses must be distinct from the host")
    a.whatsapp = bool(a.whatsapp)
    a.dialing_profile = a.dialing_profile or "nl-generic"
    require(a.dialing_profile in DIALING_PROFILES, "Choose one of " + ", ".join(DIALING_PROFILES))
    settings = [a.lan, a.server_ip, a.router, a.gateway_ip, a.routers, a.bridge, a.vlan, a.whatsapp, a.dialing_profile]
    a.tag = "link-setup-" + hashlib.sha256(json.dumps(settings).encode()).hexdigest()[:20]
    a.net = dict(name="eth0", bridge=a.bridge, ip=f"{a.server_ip}/{a.lan.split('/')[1]}", gw=a.router)
    if a.vlan:
        a.net["tag"] = str(a.vlan)


def tags(value):
    return re.split(r"[,;\s]+", value)


def check_guest(a, current=True):
    config = output("pct", "config", a.ctid, "--current", str(int(current)))
    cfg = dict(line.split(": ", 1) for line in config.splitlines() if ": " in line and not line.startswith("#"))
    network = dict(item.split("=", 1) for item in cfg.get("net0", "").split(",") if "=" in item)
    require({TAG, a.tag}.issubset(tags(cfg.get("tags", ""))) and cfg.get("hostname") == NAME and
            cfg.get("unprivileged") == "1" and cfg.get("ostype") == "debian" and cfg.get("arch") == "amd64" and
            all(network.get(k) == v for k, v in a.net.items()) and network.get("tag") == a.net.get("tag") and
            not any(re.match(r"^(?:net[1-9]|mp\d|dev\d|hookscript|lxc\.)", k) for k in cfg) and
            all(f in ("", "keyctl=0", "nesting=0") for f in cfg.get("features", "").split(",")),
            f"CT {a.ctid} is unrelated, privileged, or has different settings. Refusing to change it.")


def target(a, pve):
    guests = json.loads(output("pvesh", "get", "/cluster/resources", "--type", "vm", "--output-format", "json")) if pve else []
    previous = [str(g["vmid"]) for g in guests if TAG in tags(g.get("tags") or "") or g.get("name") == NAME]
    if previous:
        require(len(previous) == 1 and (a.ctid is None or a.ctid == previous[0]),
                "A Link server already exists. Refusing to create a second server with a conflicting network.")
        a.ctid = previous[0]
    if not a.ctid and pve:
        a.ctid = output("pvesh", "get", "/cluster/nextid", "--output-format", "text")
    if a.ctid is not None:
        require(re.fullmatch(r"[1-9][0-9]{2,8}", a.ctid), "Invalid Proxmox container ID")
    for guest in guests:
        if str(guest["vmid"]) == a.ctid:
            require(guest["type"] == "lxc", f"ID {a.ctid} is already in use by a VM")
            check_guest(a)
            return True
    return False


def pools(kind):
    rows = output("pvesm", "status", "--content", kind).splitlines()[1:]
    return [fields[0] for row in rows if len(fields := row.split()) >= 3 and fields[2] == "active"]


def storage(a, pve):
    if a.storage:
        require(re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]*", a.storage), "Invalid --storage")
    if a.template:
        require(re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]*:vztmpl/" + TEMPLATE, a.template),
                "--template must name a cached Debian 13 standard amd64 volume")
    if not pve:
        return
    root = pools("rootdir")
    require(root and (not a.storage or a.storage in root), "No matching active rootdir storage")
    a.storage = a.storage or root[0]
    stores = pools("vztmpl")
    require(stores, "No active template storage")
    a.download_pool = stores[0]
    for pool in stores:
        volumes = output("pvesm", "list", pool, "--content", "vztmpl").splitlines()[1:]
        matches = [row.split()[0] for row in volumes if row.strip() and re.fullmatch(re.escape(pool) + ":vztmpl/" + TEMPLATE, row.split()[0])]
        if a.template in matches:
            return
        if not a.template and matches:
            a.template = max(matches, key=version)
            return
    require(not a.template, "The selected template is not cached on this node")


def version(filename):
    return tuple(map(int, re.findall(r"\d+", filename.split("/")[-1])))


def create(a):
    if not a.template:
        run("pveam", "update")
        available = output("pveam", "available", "--section", "system")
        names = [name for name in available.split() if re.fullmatch(TEMPLATE, name)]
        require(names, "Proxmox does not offer a Debian 13 standard amd64 template")
        filename = max(names, key=version)
        run("pveam", "download", a.download_pool, filename)
        a.template = f"{a.download_pool}:vztmpl/{filename}"
    run("pct", "create", a.ctid, a.template, "--hostname", NAME, "--ostype", "debian",
        "--unprivileged", "1", "--features", "nesting=0,keyctl=0", "--arch", "amd64",
        "--cores", "2", "--memory", "3072", "--swap", "512", "--rootfs", a.storage + ":16",
        "--net0", ",".join(f"{key}={value}" for key, value in a.net.items()), "--onboot", "1",
        "--tags", f"{TAG};{a.tag}")


def render(a, name, text):
    # Both the checkout and the redacted release use these keys. Preserve the
    # loopback and Tailscale entries and all dialplan / codec settings.
    if name in ("pjsip.conf", "gateway_transport.conf"):
        for key, count in (("permit", 1 if name == "pjsip.conf" else 0),
                           ("local_net", 2 if name == "pjsip.conf" else 1)):
            text, n = re.subn(rf"^{key}=(?!127\.0\.0\.1/32$|100\.64\.0\.0/10$).+$",
                              f"{key}={a.lan}", text, flags=re.MULTILINE)
            require(n == count, f"Unexpected {key} entries in {name}")
    if name == "gateway_transport.conf":
        text, n = re.subn(r"^bind=.+:5061$", f"bind={a.server_ip}:5061", text, flags=re.MULTILINE)
        require(n == 1, "Missing or ambiguous Gateway TLS bind")
    return text.encode()


def payload(a):
    """Allowlist the build inputs. Never transfer an entire checkout or a secrets directory."""
    files = {}
    deploy = ROOT / "deploy"
    for name in ("install-guest.sh", "bootstrap-container.sh", "configure-callsvc-ari.sh", "verify-container.sh", "lan.py"):
        files[name] = (deploy / name).read_bytes()
    files["management/link.py"] = (deploy / "management/link.py").read_bytes()
    settings = {key: getattr(a, key) for key in
                ("lan", "server_ip", "router", "gateway_ip", "routers", "bridge", "vlan", "whatsapp", "dialing_profile", "tag")}
    files["management/settings.json"] = json.dumps(settings).encode()
    manifest = ROOT / "MANIFEST.json"
    release = "source"
    if manifest.exists():
        record = json.loads(manifest.read_text())
        release = record.get("version") if isinstance(record, dict) else None
        require(isinstance(release, str) and len(release) <= 64 and
                re.fullmatch(r"v?[0-9]+\.[0-9]+\.[0-9]+(?:-[a-zA-Z0-9]+(?:[.-][a-zA-Z0-9]+)*)?", release),
                "Missing or invalid release version in MANIFEST.json")
    files["management/release"] = (release + "\n").encode()
    defaults = (deploy / "asterisk.defaults").read_text()
    pins = re.findall(r"^(?:ASTERISK|CODEC_OPUS)_(?:VERSION|TARBALL_URL|TARBALL_SHA256)=.+$", defaults, re.MULTILINE)
    require(len(pins) == 6, "Missing Asterisk or Opus build pins")
    files["asterisk.defaults"] = ("\n".join(pins) + f'\nLAN_CIDR="{a.lan}"\nLINK_GATEWAY_BIND_IP="{a.server_ip}"\n'
                                  f'LINK_PHONES_NOT_HOME="{a.routers}"\nLINK_DIALING_PROFILE="{a.dialing_profile}"\n').encode()
    for name in ("ari", "asterisk", "codecs", "extensions", "gateway_transport", "http",
                 "indications", "logger", "modules", "pjsip", "rtp"):
        path = ROOT / "server/asterisk" / (name + ".conf")
        files["asterisk/" + path.name] = render(a, path.name, path.read_text())

    builds = set()
    modules = {"callsvc": "callsvc/cmd/link-callsvc"}
    if a.whatsapp:
        modules["whatsapp"] = "whatsapp"
        for name in ("whatsapp/install.sh", "whatsapp/link-whatsapp.service"):
            files[name] = (deploy / name).read_bytes()
    for module, main in modules.items():
        binary = ROOT / "server" / module / ("link-" + module)
        if binary.is_file():
            data = binary.read_bytes()
            if module == "callsvc":
                require(b"build\t-tags=link_selfhost\n" in data,
                        "Rebuild link-callsvc with -tags=link_selfhost to exclude private recordings")
            require(data.startswith(b"\x7fELF\x02\x01") and data[18:20] == b"\x3e\x00" and
                    all(s in data for s in (b"build\tCGO_ENABLED=0", b"build\tGOOS=linux", b"build\tGOARCH=amd64",
                                            b"path\tgithub.com/DigitalPals/link/server/" + main.encode() + b"\n")),
                    f"Expected a static linux/amd64 Go build at {binary}")
            files[binary.name] = data
        else:
            require(not (ROOT / "MANIFEST.json").exists(), f"Release is missing {binary.name}")
            builds.update(("sms", "callsvc", module))
    for module in builds:
        base = ROOT / "server" / module
        require((base / "go.mod").is_file(), f"Cannot build from source without server/{module}/go.mod")
        for path in base.rglob("*"):
            rel = path.relative_to(base).as_posix()
            if module == "callsvc" and (rel.startswith(("cmd/receptionist-clips/", "cmd/receptionist-rehearse/"))
                                        or rel in ("internal/receptionist/clips_private.go",
                                                   "internal/receptionist/lines_private.go")):
                continue
            if (path.suffix == ".go" and not path.name.endswith("_test.go") or
                    rel in ("go.mod", "go.sum", "internal/setuppage/page.html", "internal/setuppage/logo.svg")):
                require(not path.is_symlink() and path.resolve().is_relative_to(base), "Refusing linked source files")
                files["src/" + module + "/" + rel] = path.read_bytes()
    return files


def stage(ctid, folder, files):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "link.tar"
        with tarfile.open(path, "w") as archive:
            for name, data in files.items():
                entry = tarfile.TarInfo(name)
                entry.size, entry.mode = len(data), 0o600
                archive.addfile(entry, io.BytesIO(data))
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        run("pct", "push", ctid, str(path), folder + "/link.tar", "--perms", "0600")
        # pct push can exit zero after a short write. Never execute an unchecked file.
        run("pct", "exec", ctid, "--", "sh", "-ceu",
            'cd "$1"; printf "%s  link.tar\\n" "$2" | sha256sum -c -; tar -xf link.tar', "_", folder, digest)


def account(a):
    if not a.whatsapp:
        return b""
    if sys.stdin.isatty():
        require(not a.yes, "--yes --whatsapp needs the primary account on stdin")
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            try:
                digits = getpass.getpass("Primary WhatsApp number, international digits without + (hidden): ")
            except getpass.GetPassWarning:
                raise ValueError("Cannot hide the account number on this terminal") from None
    else:
        digits = sys.stdin.read(18).removesuffix("\n")
    require(re.fullmatch("[1-9][0-9]{6,14}", digits), "Expected 7 to 15 international digits without +")
    return (digits + "\n").encode()


def install(a, existing, files):
    guest = ["pct", "exec", a.ctid, "--"]
    private = b""
    if not existing:
        private = account(a)
        create(a)
    check_guest(a)
    status = output("pct", "status", a.ctid)
    require(status in ("status: running", "status: stopped"), "Unknown container status")
    if status == "status: stopped":
        check_guest(a, current=False)  # Pending settings become effective on the next boot.
        run("pct", "start", a.ctid)
        check_guest(a)
    run(*guest, "timeout", "60", "sh", "-c",
        'until test -d /run/systemd/system && ip -4 -o addr show dev eth0 | grep -Fq " inet $1 "; do sleep 1; done',
        "_", a.net["ip"])
    state = output(*guest, "sh", "-ceu",
                   'if test -f /etc/link/selfhost; then cat /etc/link/selfhost; else echo new; fi')
    require(state in ("new", a.tag), "The existing installation has different settings")
    if existing and state == "new":
        private = account(a)
    folder = output(*guest, "mktemp", "-d", "/root/link-install.XXXXXXXXXX")
    require(re.fullmatch(r"/root/link-install\.[A-Za-z0-9]{10}", folder), "Unexpected guest staging directory")
    try:
        stage(a.ctid, folder, files)
        run(*guest, "flock", "-n", "/run/link-install.lock", "bash", folder + "/install-guest.sh",
            a.lan, a.server_ip, a.router, a.gateway_ip, a.routers, a.tag, str(int(a.whatsapp)), data=private)
    finally:
        run(*guest, "rm", "-rf", "--", folder)
    print(f"Link is ready for phone setup in CT {a.ctid}. Calls and texts need a paired Gateway.")
    print("Inside the Link container, run /usr/local/sbin/link status or /usr/local/sbin/link doctor.")
    print(f"Before calls, allow only {a.gateway_ip} to reach TCP 5061 and 9443, and block it from TCP/UDP 5060 on {a.server_ip}.")
    print(f"To add the first phone, run privately on this node:\n  pct exec {a.ctid} -- /usr/local/bin/link-callsvc enroll --name Owner")


def main():
    a = options()
    interactive = sys.stdin.isatty() and not a.yes
    require(a.dry_run or interactive or a.yes, "Non-interactive installation requires --yes")
    pve = all(shutil.which(cmd) for cmd in ("pct", "pvesh", "pvesm", "ip"))
    if not a.dry_run:
        require(pve and platform.machine() == "x86_64" and os.geteuid() == 0,
                "Run as root on an amd64 Proxmox VE node, or use --dry-run")
    print("Link — self-hosted phone gateway")
    configure(a, pve, interactive)
    existing = target(a, pve)
    if not existing:
        storage(a, pve)
        if pve and not a.vlan:
            neighbors = json.loads(output("ip", "-j", "-4", "neigh", "show", "to", a.server_ip, "dev", a.bridge))
            require(not any(entry.get("lladdr") for entry in neighbors),
                    "The bridge already knows a device at --server-ip. Check the address reservation.")
    files = payload(a)
    print(f"{'Check or resume' if existing else 'Create'} unprivileged Debian 13 CT {a.ctid or '(next free)'} on {a.bridge}"
          + (f" VLAN {a.vlan}" if a.vlan else ""))
    if not existing:
        print(f"2 cores, 3 GiB RAM, 16 GiB disk on {a.storage or 'an active pool'}")
        print("Template: " + (a.template or ("download via pveam to " + a.download_pool if pve else "detect or download via pveam")))
    print(f"Link {a.net['ip']}, default router {a.router}, Gateway phone {a.gateway_ip}")
    print(f"Dialing profile {a.dialing_profile}. Use this profile for both app builds.")
    print(f"Exclude routers {a.routers} from local pairing. Host networking stays unchanged.")
    print("Install Asterisk, ARI credentials, TLS, SIP access rules and link-callsvc" +
          (" with WhatsApp." if a.whatsapp else "."))
    print("New installations download Digium’s proprietary codec_opus module. "
          "Downloading or installing it means accepting Digium’s license. "
          "Review the terms before proceeding (docs/install.md).")
    if "src/sms/go.mod" in files:
        print("Build missing Go binaries from source in the guest.")
    print(f"Verify before pairing and show the setup QR for http://{a.server_ip}/")
    if a.dry_run:
        print("Dry run only. No changes made." if pve else "Offline dry run. Proxmox resources not checked.")
        return
    if not a.yes and input("Proceed with this plan? [y/N] ").strip().lower() not in ("y", "yes"):
        print("Cancelled.")
        return
    print(f"Installing CT {a.ctid}. To retry, use the same settings and --ctid {a.ctid}.", flush=True)
    install(a, existing, files)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, EOFError, subprocess.CalledProcessError) as e:
        sys.exit(f"Link installation stopped: {e}")
    except KeyboardInterrupt:
        sys.exit("Link installation interrupted.")
