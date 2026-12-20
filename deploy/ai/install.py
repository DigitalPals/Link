"""Install Link's optional transcript worker on a Proxmox node, after Link is running."""

import argparse
import base64
import contextlib
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time

DEPLOY = Path(__file__).resolve().parents[1]
WORKER = DEPLOY.parent / "server/callsvc/link-ai-worker"
BOOTSTRAP = DEPLOY / "ai/bootstrap.sh"
PROVISION = DEPLOY / "provision-ai-lxc.sh"
INSTALL = DEPLOY / "link-ai/install.sh"
PRIVATE = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
GIB = 1024**3
MODEL_DISKS = {"compact": 32, "full": 80}
MODEL_26 = "gemma-4-26B_q4_0-it.gguf"
MODEL_31 = "gemma-4-31B_q4_0-it.gguf"


class SetupError(Exception):
    """Only fixed messages and validated plan values may reach the console."""


class Parser(argparse.ArgumentParser):
    def error(self, message):
        # A mistyped option can include a credential.
        raise SetupError("Invalid or missing AI options. Check deploy/install-ai.sh --help.")


def arguments(argv):
    parser = Parser(prog="deploy/install-ai.sh", description=__doc__, allow_abbrev=False)
    parser.add_argument("--server-ip", type=ipaddress.IPv4Address, required=True, help="Link's LAN IPv4 address")
    parser.add_argument("--lan", required=True, help="same private IPv4 CIDR as Link's LINK_HOME_LAN")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", "--preflight", action="store_true", help="read-only hardware and install plan (default)")
    mode.add_argument("--install", action="store_true", help="create a new CT, download pinned models and start the worker")
    parser.add_argument("--ctid", help="unused AI CT ID (default: next free ID)")
    parser.add_argument("--storage", help="active rootdir pool (default: local-zfs or local-lvm)")
    parser.add_argument("--bridge", default="vmbr0", help="LAN bridge with DHCP (default: vmbr0)")
    parser.add_argument("--vlan", type=int, help="optional VLAN tag on the LAN bridge")
    parser.add_argument("--profile", choices=["auto", "compact", "full"], default="auto")
    parser.add_argument("--binary", type=Path, help="Linux amd64 worker (default: server/callsvc/link-ai-worker)")
    parser.add_argument("--pin", help="trusted Link certificate SPKI pin (required to install)")
    parser.add_argument("--token-file", type=Path, help="root-owned 0600 worker token file (required to install)")
    args = parser.parse_args(argv)
    try:
        lan = ipaddress.IPv4Network(args.lan)
    except ValueError:
        raise SetupError("Check the network and prefix in --lan.") from None
    if str(lan) != args.lan or lan.prefixlen > 30 or not any(lan.subnet_of(net) for net in PRIVATE):
        raise SetupError("--lan must be a canonical RFC1918 IPv4 network with usable hosts")
    args.lan = lan
    if args.server_ip not in lan or args.server_ip in (lan.network_address, lan.broadcast_address):
        raise SetupError("--server-ip must be a host in --lan")
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9._-]{0,14}", args.bridge):
        raise SetupError("invalid --bridge")
    if args.vlan is not None and not 1 <= args.vlan <= 4094:
        raise SetupError("invalid --vlan")
    if args.install and (not args.pin or not args.token_file):
        raise SetupError("--install requires --pin and --token-file from your existing Link server")
    if args.pin is not None:
        if not re.fullmatch(r"[A-Za-z0-9_-]{43}", args.pin):
            raise SetupError("expected a 43-character base64url SPKI pin")
        raw_pin = base64.urlsafe_b64decode(args.pin + "=")
        if base64.urlsafe_b64encode(raw_pin).decode().rstrip("=") != args.pin:
            raise SetupError("non-canonical SPKI pin")
    if args.binary:
        args.binary = args.binary.absolute()
    if args.token_file:
        args.token_file = args.token_file.absolute()
    return args


@contextlib.contextmanager
def step(progress, failure):
    print(progress, flush=True)
    try:
        yield
    except (ValueError, KeyError, TypeError, RecursionError, OSError, subprocess.SubprocessError):
        # A command, path, malformed response or exception may contain secrets.
        raise SetupError(failure) from None


def output(*cmd):
    # Capture only short queries whose results we need to validate.
    return subprocess.check_output(cmd, text=True, timeout=30, stdin=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL, env=dict(os.environ, LC_ALL="C")).strip()


def run(*cmd, waiting=None):
    # Discard both streams at the source, including for the hour-long build.
    with subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL, env=dict(os.environ, LC_ALL="C")) as child:
        try:
            while True:
                try:
                    result = child.wait(timeout=60 if waiting else None)
                    break
                except subprocess.TimeoutExpired:
                    print(waiting, flush=True)
        except BaseException:
            child.kill()
            raise
        if result:
            raise subprocess.CalledProcessError(result, cmd)


def check_files(args):
    for path in (PROVISION, BOOTSTRAP, INSTALL, INSTALL.with_name("worker.env.example"),
                 INSTALL.with_name("link-ai-worker.service")):
        if not path.is_file() or not path.stat().st_size:
            raise SetupError("Missing AI installer files. Use the complete verified release.")
    binary = args.binary or WORKER
    if args.install or args.binary or binary.exists():
        if not binary.is_file():
            raise SetupError("Missing link-ai-worker binary. Use a verified release that includes the worker.")
        data = binary.read_bytes()
        build = (b"path\tgithub.com/DigitalPals/link/server/callsvc/cmd/link-ai-worker\n",
                 b"build\tCGO_ENABLED=0\n", b"build\tGOOS=linux\n", b"build\tGOARCH=amd64\n")
        if (not data.startswith(b"\x7fELF\x02\x01") or data[18:20] != b"\x3e\x00"
                or not all(field in data for field in build)):
            raise SetupError("Expected a static Linux amd64 link-ai-worker binary.")
    else:
        print("Preview only. Supply server/callsvc/link-ai-worker before installing.", flush=True)
    if args.token_file:
        try:
            info = args.token_file.lstat()
            if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or stat.S_IMODE(info.st_mode) != 0o600:
                raise SetupError("--token-file must be a regular root-owned 0600 file.")
            if info.st_size not in (48, 49) or not re.fullmatch(rb"lnkw_[A-Za-z0-9_-]{43}\n?", args.token_file.read_bytes()):
                raise SetupError("Invalid worker token file. Supply the existing Link worker token.")
        except OSError:
            raise SetupError("Cannot read --token-file. Check the path and permissions.") from None


def hardware():
    if platform.machine() != "x86_64" or len(os.sched_getaffinity(0)) < 8:
        raise SetupError("The worker requires an x86_64 host with at least 8 logical CPUs.")
    gpu = Path("/sys/class/drm/renderD128/device")
    try:
        vendor = (gpu / "vendor").read_text().strip()
        device = (gpu / "device").read_text().strip()
        driver = (gpu / "driver").resolve(strict=True).name
        if (vendor, device, driver) != ("0x1002", "0x1586", "amdgpu"):
            raise SetupError("Unsupported GPU. Use only AMD Strix Halo (1002:1586) on amdgpu at renderD128.")
        gtt = int((gpu / "mem_info_gtt_total").read_text()) - int((gpu / "mem_info_gtt_used").read_text())
    except (OSError, ValueError):
        raise SetupError("Cannot verify AMD Strix Halo graphics and free GTT. Check amdgpu at renderD128.") from None
    meminfo = Path("/proc/meminfo").read_text()
    match = re.search(r"^MemAvailable:\s+(\d+) kB$", meminfo, re.M)
    if not match:
        raise SetupError("Cannot determine available host RAM. Check MemAvailable in /proc/meminfo.")
    ram = int(match[1]) * 1024
    print(f"AMD Strix Halo, {ram // GIB} GiB available RAM, {gtt // GIB} GiB free GPU GTT.", flush=True)
    if ram < 32 * GIB or gtt < 25 * GIB:
        raise SetupError("Need at least 32 GiB available host RAM and 25 GiB free GPU GTT.")
    return ram


def pool_and_profile(args, ram):
    pools = {}
    for line in output("pvesm", "status", "--content", "rootdir").splitlines():
        fields = line.split()
        if len(fields) >= 6 and fields[2] == "active":
            pools[fields[0]] = int(fields[5]) // (1024 * 1024)  # pvesm reports KiB
    names = [args.storage] if args.storage is not None else ["local-zfs", "local-lvm"]
    pool = max(names, key=lambda name: pools.get(name, -1))
    if pool not in pools or not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9._-]*", pool):
        raise SetupError("No suitable active rootdir pool. Specify --storage.")
    label = pool if pool in ("local-zfs", "local-lvm") else "Selected pool"
    print(f"{label} has {pools[pool]} GiB available.", flush=True)
    # Leave at least 8 GiB beyond the new 24 GiB root and separate models volume.
    space = pools[pool] - 24 - 8
    if space < MODEL_DISKS["compact"]:
        raise SetupError("Choose a pool with at least 64 GiB available.")
    full = ram >= 40 * GIB and space >= MODEL_DISKS["full"]
    if args.profile == "full" and not full:
        raise SetupError("Full requires 40 GiB available host RAM and 112 GiB available storage. Try --profile compact.")
    recommended = "full" if full else "compact"
    print(f"Recommended profile: {recommended}", flush=True)
    return pool, recommended if args.profile == "auto" else args.profile


def free_ctid(requested):
    ctid = requested if requested is not None else output("pvesh", "get", "/cluster/nextid", "--output-format", "text")
    if not re.fullmatch(r"[1-9][0-9]{2,4}", ctid) or int(ctid) > 65535:
        raise SetupError("Choose an AI CT ID from 100 to 65535 for a distinct Link MAC address.")
    guests = json.loads(output("pvesh", "get", "/cluster/resources", "--type", "vm", "--output-format", "json"))
    if not isinstance(guests, list):
        raise SetupError("Cannot enumerate guests. Check the Proxmox cluster inventory.")
    for guest in guests:
        if str(guest["vmid"]) == ctid:
            raise SetupError(f"Guest {ctid} already exists. Choose an unused AI CT ID.")
        if guest.get("name") == "link-ai" or "link-ai" in re.split(r"[,;\s]+", guest.get("tags") or ""):
            raise SetupError("link-ai already exists. Use deploy/link-ai/install.sh to update that worker.")
    return ctid


def check_lan(ctid, args):
    for attempt in range(30):
        addresses = json.loads(output("pct", "exec", ctid, "--", "ip", "-j", "-4", "addr", "show", "dev", "eth0"))
        ips = [ipaddress.IPv4Address(a["local"]) for dev in addresses for a in dev["addr_info"] if a["scope"] == "global"]
        if ips:
            if len(ips) != 1 or ips[0] not in args.lan or ips[0] in (
                    args.server_ip, args.lan.network_address, args.lan.broadcast_address):
                raise SetupError("The worker needs a distinct DHCP address on Link's LAN. Check the bridge and VLAN.")
            return
        if attempt < 29:
            time.sleep(1)
    raise SetupError("No DHCP address for the worker. Check DHCP, bridge and VLAN settings.")


def worker_env(args, profile):
    # The worker suppresses a duplicate fallback. An empty value would reinstate its default.
    model = MODEL_31 if profile == "full" else MODEL_26
    return (f"LINK_AI_URL=https://{args.server_ip}:8443\nLINK_AI_PIN={args.pin}\n"
            f"LINK_AI_LLM_MODEL=/var/lib/link-ai/models/{model}\n"
            f"LINK_AI_LLM_FALLBACK_MODEL=/var/lib/link-ai/models/{MODEL_26}\n"
            "LINK_AI_LANGUAGE=auto\nLINK_AI_THREADS=8\n")


def verify_push(ctid, source, dest):
    # pct push can exit zero after a partial write. Never run a truncated bootstrap.
    expected = hashlib.sha256(source.read_bytes()).hexdigest()
    if not output("pct", "exec", ctid, "--", "sha256sum", dest).startswith(expected + " "):
        raise SetupError(f"Copy verification failed for {dest}. Check free space in CT {ctid}.")


def copy_worker(ctid, args, profile):
    check_files(args)
    with tempfile.TemporaryDirectory(prefix="link-ai-") as tmp:
        env = Path(tmp) / "worker.env"
        env.write_text(worker_env(args, profile))
        run("bash", INSTALL, "--ctid", ctid, "--binary", args.binary or WORKER,
            "--env", env, "--token-file", args.token_file, "--no-start")
        verify_push(ctid, env, "/etc/link-ai/worker.env")
    verify_push(ctid, args.binary or WORKER, "/usr/local/bin/link-ai-worker")
    verify_push(ctid, INSTALL.with_name("link-ai-worker.service"), "/etc/systemd/system/link-ai-worker.service")
    inside = ["pct", "exec", ctid, "--"]
    version = output(*inside, "runuser", "-u", "link-ai", "--", "/usr/local/bin/link-ai-worker", "version")
    if not version.startswith("link-ai-worker "):
        raise SetupError("Unexpected worker binary. Check the release and the installed copy.")


def check_access(inside, args):
    # Link checks the LAN and token before rejecting GET on its POST-only claim route.
    # This proves access without claiming a job. Pass the bearer header on stdin only.
    pin = base64.b64encode(base64.urlsafe_b64decode(args.pin + "=")).decode()
    probe = r'''printf 'Authorization: Bearer %s\n' "$(cat /etc/link-ai/worker-token)" |
        curl -q --silent --show-error --noproxy '*' --insecure --pinnedpubkey "$1" --max-time 15 \
          --header @- --output /dev/null --write-out '%{http_code}' "$2"'''
    status = output(*inside, "bash", "-ec", probe, "_", f"sha256//{pin}", f"https://{args.server_ip}:8443/v1/worker/jobs/claim")
    if status == "401":
        raise SetupError("Link rejected the worker token (HTTP 401). Check that the token is current.")
    if status == "403":
        raise SetupError("Link denied worker access (HTTP 403). Check the home LAN and excluded addresses.")
    if status != "405":
        raise SetupError("Unexpected worker access response. Check Link's HTTPS service and worker route.")


def install(provision, ctid, args, profile):
    inside = ["pct", "exec", ctid, "--"]
    with step(f"Creating AI CT {ctid} and attaching the GPU.",
              "Creation or GPU setup failed. Check the Proxmox task, storage, guest tags and render device."):
        run(*provision, waiting=f"Waiting for Proxmox to finish setting up AI CT {ctid}.")
    with step(f"Checking DHCP in AI CT {ctid}.", "Check worker networking, DHCP, the bridge and VLAN."):
        check_lan(ctid, args)
    with step("Copying and verifying the bootstrap script.", "Check guest access and free space on the root disk."):
        run("pct", "push", ctid, BOOTSTRAP, "/root/link-ai-bootstrap.sh", "--perms", "0700")
        verify_push(ctid, BOOTSTRAP, "/root/link-ai-bootstrap.sh")
    with step(f"Building tools and downloading the {profile} models in AI CT {ctid}. This can take an hour.",
              "Bootstrap failed. Check the models mount, Vulkan access and connectivity to Debian, GitHub and Hugging Face."):
        run(*inside, "bash", "/root/link-ai-bootstrap.sh", "--profile", profile,
            waiting=f"Still waiting for the tool builds and model downloads in AI CT {ctid}.")
    with step("Installing and verifying the worker files.", "Check the worker release and guest storage."):
        copy_worker(ctid, args, profile)
    with step("Checking pinned HTTPS access to Link.", "Check the server certificate and LAN access to port 8443."):
        check_access(inside, args)
    with step("Starting the worker.", "Check link-ai-worker.service in the AI container."):
        run(*inside, "systemctl", "enable", "--now", "link-ai-worker.service")
        run(*inside, "systemctl", "is-active", "--quiet", "link-ai-worker.service")


def main(argv, *, managed=False):
    args = arguments(argv)
    if args.install and os.geteuid() != 0:
        raise SetupError("Run --install as root on the Proxmox node.")
    for tool in ("pct", "pvesh", "pvesm", "pveversion"):
        if not shutil.which(tool):
            raise SetupError(f"Missing {tool}. Run this on a Proxmox node.")
    with step("Checking release files, bridge and hardware.", "Check the AI release and host hardware counters."):
        check_files(args)
        if not (Path("/sys/class/net") / args.bridge / "bridge").is_dir():
            raise SetupError("Missing Linux bridge. Check the LAN bridge on this node.")
        ram = hardware()
    with step("Checking storage and cluster guests.", "Check Proxmox storage and the cluster guest inventory."):
        pool, profile = pool_and_profile(args, ram)
        ctid = free_ctid(args.ctid)
    print(f"New AI CT {ctid} will use 8 cores, 24 GiB RAM, 24 GiB root and {MODEL_DISKS[profile]} GiB for models.",
          flush=True)
    print(f"Selected {profile}: Whisper large-v3, Silero VAD and Gemma 4 " +
          ("31B with 26B-A4B fallback (~35 GB)" if profile == "full" else "26B-A4B (~18 GB)"), flush=True)
    provision = ["bash", PROVISION, "--create-only", "--ctid", ctid, "--storage", pool,
                 "--models", str(MODEL_DISKS[profile]), "--bridge", args.bridge]
    if args.vlan:
        provision.extend(["--vlan", str(args.vlan)])
    with step("Checking the Debian template, render device and free CT ID.",
              "Cannot verify the AI container plan. Check node privileges and Proxmox storage."):
        try:
            run(*provision, "--dry-run")
        except subprocess.CalledProcessError as error:
            # Only the read-only provisioner check has these known failure codes.
            if error.returncode == 10:
                raise SetupError("Check that /dev/dri/renderD128 is the expected GPU render device.") from None
            if error.returncode == 11:
                raise SetupError("Cache a Debian 13 standard amd64 template in active Proxmox template storage.") from None
            if error.returncode == 12:
                raise SetupError(f"Guest {ctid} already exists. Choose an unused AI CT ID.") from None
            raise
    if not args.install:
        flags = "--install --token-file FILE" if managed else "--install --pin PIN --token-file FILE"
        print(f"Read-only preview. Link would run pct create {ctid} for an unprivileged Debian 13 container with DHCP.")
        print(f"To create and start the worker, use {flags}.", flush=True)
        return
    try:
        install(provision, ctid, args, profile)
    except (SetupError, KeyboardInterrupt) as error:
        message = str(error) if isinstance(error, SetupError) else "Installation interrupted."
        raise SetupError(f"{message} Inspect AI CT {ctid} in Proxmox before retrying.") from None
    print(f"Worker active in CT {ctid}. Transcripts remain opt-in in the Link app.", flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except SetupError as error:
        sys.exit(f"link-ai: {error}")
    except (OSError, ValueError, KeyboardInterrupt):
        sys.exit("link-ai: Setup interrupted. Check the Proxmox guest list before retrying.")
