#!/usr/bin/python3 -I
"""Inspect an installed self-hosted Link server. No Proxmox credentials in the guest."""

import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import sys


LIB = "/usr/local/lib/link"
RELEASE = "/etc/link/selfhost-release"
VERSION = r"v?[0-9]+\.[0-9]+\.[0-9]+(?:-[a-zA-Z0-9]+(?:[.-][a-zA-Z0-9]+)*)?"
TAG = r"link-setup-[a-f0-9]{20}"
FIELDS = ("lan", "server_ip", "router", "gateway_ip", "routers", "bridge", "vlan", "whatsapp", "dialing_profile")

# smsForDisk includes Sending before the provider call. Only submitSMS,
# reconciliation or startup recovery can stamp an uncertain outcome. Read
# the journal inside the guest and return just an exit code, even on errors.
CHECK_TEXTS = r"""
import datetime, json, re, stat, sys
from pathlib import Path

def unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError
    return obj

def finished(row):
    status = row['status']
    if status != 'uncertain':
        direction = 'inbound' if status == 'received' else 'outbound'
        return (status in ('received', 'sent', 'failed') and row.get('direction', direction) == direction
                and 'uncertain_since' not in row)
    stamp = row.get('uncertain_since')
    if row.get('direction') != 'outbound' or not isinstance(stamp, str):
        return False
    # Go time.Time uses RFC 3339 with an optional fractional part. A bare
    # date, invalid calendar value or Go zero time is not a completion.
    if not re.fullmatch(r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?'
                        r'(?:Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)', stamp, re.ASCII):
        return False
    return datetime.datetime.fromisoformat(stamp.replace('Z', '+00:00')).year > 1

def idle():
    root = Path('/var/lib/link-callsvc')
    path = root / 'sms.json'
    try:
        info = path.lstat()
    except FileNotFoundError:
        path = root / 'state.json'
        info = path.lstat()
    if not stat.S_ISREG(info.st_mode):
        return False
    with path.open(encoding='utf-8') as f:
        store = json.load(f, object_pairs_hook=unique, parse_constant=lambda _: sys.exit(1))
    version = store.get('version', 1)
    if type(version) is not int or version != 1:
        return False
    # A pre-split state can omit an empty inbox. A split state without
    # sms.json is incomplete. A nil Go slice encodes as null.
    if path.name == 'state.json' and 'sms' not in store:
        history = store['history']
        return history is None or isinstance(history, list)
    rows = store['sms']
    return rows is None or isinstance(rows, list) and all(finished(row) for row in rows)

try:
    sys.exit(0 if idle() else 1)
except (OSError, ValueError, TypeError, KeyError, AttributeError, RecursionError):
    sys.exit(1)
"""


class Stop(Exception):
    """Only fixed diagnostics and explicitly validated values may reach the terminal."""


class Parser(argparse.ArgumentParser):
    def error(self, message):
        # A mistaken argument may contain the worker token itself.
        self.exit(2, f"{self.prog}: invalid or missing arguments. Use --help.\n")


def require(ok, message):
    if not ok:
        raise Stop(message)


def run(*args, error, timeout=30, data=b""):
    # Never relay subprocess diagnostics, raw health records or guest output.
    try:
        result = subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                timeout=timeout, check=True)
        return result.stdout.decode().strip()
    except (OSError, UnicodeError, subprocess.SubprocessError):
        raise Stop(error) from None


def document(text, error):
    def unique(pairs):
        obj = dict(pairs)
        require(len(obj) == len(pairs), error)
        return obj

    try:
        value = json.loads(text, object_pairs_hook=unique)
    except (ValueError, RecursionError):
        raise Stop(error) from None
    require(isinstance(value, dict), error)
    return value


def validate(settings, tag):
    # Same ordered inputs as deploy/install.py. Never trust a guest-supplied path,
    # command or extra flag on the node.
    from lan import DIALING_PROFILES, exclusions
    error = "The installed settings and self-hosted marker do not match."
    require(set(settings) == {*FIELDS, "tag"} and settings["tag"] == tag and re.fullmatch(TAG, tag), error)
    values = [settings[key] for key in FIELDS]
    lan, server, router, gateway, routers, bridge, vlan, whatsapp, profile = values
    require(profile in DIALING_PROFILES, error)
    require(all(isinstance(v, str) for v in values[:6]) and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,14}", bridge)
            and (vlan is None or type(vlan) is int and 1 <= vlan <= 4094) and type(whatsapp) is bool, error)
    try:
        require(routers == exclusions(lan, server, router, gateway, routers), error)
    except ValueError:
        raise Stop(error) from None
    require(tag == "link-setup-" + hashlib.sha256(json.dumps(values).encode()).hexdigest()[:20], error)


class Server:
    """Run the same probes locally or through the trusted node's pct exec."""

    def __init__(self, prefix=()):
        self.prefix = prefix

    def guest(self, *args, error, timeout=30):
        return run(*self.prefix, "/usr/bin/env", "-i", "HOME=/root", "LC_ALL=C",
                   "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                   *args, error=error, timeout=timeout)

    def identify(self):
        error = "Expected a verified self-hosted Link server in an unprivileged LXC."
        require(self.guest("systemd-detect-virt", "--container", error=error) == "lxc" and
                self.guest("hostname", error=error) == "link-server" and
                re.search(r"^\s*0\s+[1-9][0-9]*\s+[1-9][0-9]*\s*$",
                          self.guest("cat", "/proc/self/uid_map", error=error), re.M), error)
        paths = ("/etc/link/selfhost", "/etc/link/selfhost-verified", "/etc/link/selfhost.json", RELEASE)
        modes = self.guest("stat", "-c", "%u:%f", *paths, error=error).splitlines()
        require(len(modes) == len(paths), error)
        for mode in modes:
            require(re.fullmatch(r"0:[0-9a-f]{4}", mode), error)
            bits = int(mode[2:], 16)
            require(stat.S_ISREG(bits) and not bits & 0o022, error)
        tag = self.guest("cat", paths[0], error=error)
        settings = document(self.guest("cat", paths[2], error=error), error)
        validate(settings, tag)
        self.settings = settings
        self.version = self.guest("cat", RELEASE, error=error)
        require(self.version == "source" or len(self.version) <= 64 and re.fullmatch(VERSION, self.version), error)

    def activity(self):
        # Check the raw response. A CLI re-encoding a missing integer field
        # as zero must never authorise an interruption.
        error = "Cannot establish call service health. Check link-callsvc.service and its admin socket."
        health = document(self.guest("curl", "-q", "--noproxy", "*", "-fsS", "--max-time", "5",
                                     "--unix-socket", "/run/link-callsvc/admin.sock",
                                     "http://localhost/admin/v1/health", error=error), error)
        require(type(health.get("active_calls")) is int and health["active_calls"] >= 0
                and health.get("ari_connected") is True, error)
        return health

    def health(self):
        health = self.activity()
        error = "Check writable Link state and phone and push registrations."
        for key in ("enabled_devices", "push_ready_devices"):
            require(type(health.get(key)) is int and health[key] >= 0, error)
        require(health.get("state_writable") is True, error)
        enabled, ready = health["enabled_devices"], health["push_ready_devices"]
        # Push is optional on self-hosted servers. A new degradation still fails
        # the update's comparison with the pre-restart counts.
        require(ready <= enabled and health.get("status") == ("ok" if ready == enabled else "degraded")
                and type(health.get("trunk_registered")) is bool, error)
        return health

    def channels(self):
        error = "Cannot establish Asterisk channel and call counts. Check asterisk.service."
        counts = self.guest("asterisk", "-rx", "core show channels count", error=error)
        match = re.fullmatch(r"(0|[1-9][0-9]{0,8}) active channels?\n(0|[1-9][0-9]{0,8}) active calls?\n"
                             r"[0-9]+ calls? processed", counts)
        require(match, error)
        return tuple(map(int, match.groups()))

    def idle(self, *, recovery=False):
        error = ("Cannot rule out pending texts. Wait for sends to finish and check the call service. "
                 "Never resend to clear this check.")
        self.guest("python3", "-I", "-c", CHECK_TEXTS, error=error)
        status = self.activity() if recovery else self.health()
        require(status["active_calls"] == 0 and self.channels() == (0, 0),
                "The line is busy. Wait until calls and Asterisk channels are idle.")

    def whatsapp(self):
        if not self.settings["whatsapp"]:
            return "absent"
        error = "Check link-whatsapp.service and the linked device in WhatsApp."
        self.guest("systemctl", "is-active", "--quiet", "link-whatsapp.service", error=error)
        self.guest("test", "-S", "/run/link-whatsapp/bridge.sock", error=error)
        status = document(self.guest("/usr/local/bin/link-whatsapp", "status", error=error), error)
        # A paused session reports disconnected. Never unpause or link it here.
        require((status.get("paired") is True and status.get("state") in ("ready", "disconnected")) or
                (status.get("paired") is False and status.get("state") == "unpaired"), error)
        return status["state"]

    def gateway(self):
        s = self.settings
        error = "Check LAN, Asterisk, certificates, Gateway pairing and enabled routes with the guest verifier."
        report = document(self.guest(LIB + "/verify-container.sh", "--format", "json", "--allow-unpaired",
                                     "--home-lan", s["lan"], "--router", s["router"], "--expected-ip", s["server_ip"],
                                     "--pixel-ip", s["gateway_ip"], error=error, timeout=60), error)
        pixel = report.get("pixel")
        require(report.get("ok") is True and isinstance(pixel, dict) and pixel.get("checked") is True and
                pixel.get("pairing_state") in ("empty", "invited", "claimed", "paired"), error)
        for key in ("calls", "sms"):
            enabled = pixel.get(key + "_enabled")
            require(type(enabled) is bool and pixel.get(key + "_state") == ("ready" if enabled else "intentionally_off"), error)
        return pixel

    def inspect(self, *, doctor, show=False):
        def say(message):
            if show:
                print(message)

        say(f"Link server {self.version}")
        say(f"Dialing profile {self.settings['dialing_profile']}.")
        h = self.health()
        channels, calls = self.channels()
        phones, push = h["enabled_devices"], h["push_ready_devices"]
        say(f"Link has {h['active_calls']} active calls. Asterisk has {calls} calls and {channels} channels.")
        say(f"ARI connected. State writable. Push ready on {push} of {phones} enabled phones.")
        if push < phones:
            say("Check push credentials and phone registrations for background ringing.")
        wa = self.whatsapp()
        if wa != "absent":
            say(f"WhatsApp {wa}.")
        if not doctor:
            trunk = "registered" if h["trunk_registered"] else "off or unavailable"
            sms = "ready" if h.get("sms_status") == "ready" else "off or unavailable"
            say(f"Gateway voice {trunk}. Texts {sms}. Run link doctor for route checks.")
            return
        for service in ("asterisk.service", "link-callsvc.service"):
            self.guest("systemctl", "is-active", "--quiet", service, error=f"Check {service}.")
        pixel = self.gateway()
        paired = pixel["pairing_state"]
        say(f"Gateway {paired}. Calls {pixel['calls_state']}. Texts {pixel['sms_state']}.")
        address = self.settings["server_ip"]
        curl = ("curl", "-q", "--noproxy", "*", "-fsS", "--max-time", "5")
        error = "Check the HTTPS phone API and its TLS certificate."
        api = document(self.guest(*curl, "--cacert", "/var/lib/link-callsvc/tls.crt",
                                  f"https://{address}:8443/v1/health", error=error), error)
        require(api.get("status") == "ok" or api.get("status") == "degraded" and
                (phones == 0 or push < phones or paired != "paired"), error)
        error = "Check Link's LAN setup page."
        require("Link" in self.guest(*curl, f"http://{address}/", error=error), error)
        say(f"HTTPS API reachable ({api['status']}). Setup page reachable.")
        return dict(phones=phones, push=push, gateway=paired, calls=pixel["calls_enabled"],
                    sms=pixel["sms_enabled"], whatsapp=wa, api=api["status"])


def main(argv):
    parser = Parser(prog="link", description=__doc__, allow_abbrev=False)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("status", help="show call, channel, phone and push counts")
    sub.add_parser("doctor", help="also check services, Gateway routes, LAN, TLS, API and setup")
    for name in ("backup", "restore", "update", "install", "uninstall"):
        p = sub.add_parser(name, help="show the Proxmox node command")
        if name == "install":
            p.add_argument("addon", choices=("ai",))
    args = parser.parse_args(argv)
    if args.action not in ("status", "doctor"):
        action = "install ai" if args.action == "install" else args.action
        raise Stop(f"Run on the Proxmox node from a trusted Link release:\n"
                   f"  deploy/management/link-host.py --ctid ID {action} --help")
    require(os.geteuid() == 0, "Run link as root inside the Link server.")
    sys.dont_write_bytecode = True
    sys.path.insert(0, LIB)
    server = Server()
    server.identify()
    server.inspect(doctor=args.action == "doctor", show=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Stop as exc:
        sys.exit(f"Link: {exc}")
    except (OSError, ValueError, ImportError, KeyboardInterrupt):
        sys.exit("Link check interrupted or installation incomplete.")
