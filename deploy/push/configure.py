#!/usr/bin/env python3
"""Check Link push credentials offline. Add --install CTID on Proxmox for initial setup."""

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess


ROOT = Path(__file__).resolve().parents[2]
PACKAGE = "nl.digitalpals.link"
TOKEN_URI = "https://oauth2.googleapis.com/token"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def private_file(path):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == os.geteuid()
            and stat.S_IMODE(info.st_mode) in (0o400, 0o600) and not path.resolve().is_relative_to(ROOT),
            "Use an owner-only file (0600 or 0400) outside the checkout, without links")
    return path.resolve()


def read_secret(path):
    path = private_file(path)
    require(0 < path.stat().st_size <= 1024 * 1024, "Expected a non-empty configuration file under 1 MiB")
    try:
        return path.read_text(encoding="utf-8")
    except UnicodeError:
        raise ValueError("Expected UTF-8 credentials") from None


def read_json(path):
    def unique(pairs):
        obj = dict(pairs)
        require(len(obj) == len(pairs), "Duplicate field in JSON")
        return obj

    try:
        data = json.loads(read_secret(path), object_pairs_hook=unique)
    except (json.JSONDecodeError, RecursionError):
        raise ValueError("Invalid credentials JSON") from None
    require(isinstance(data, dict), "Expected a JSON object")
    return data


def firebase_client(path):
    """Select exactly Link's Firebase client. Only these four values may go into Gradle."""
    data = read_json(path)
    try:
        project = data["project_info"]["project_id"]
        sender = data["project_info"]["project_number"]
        clients = [c for c in data["client"]
                   if c["client_info"].get("android_client_info", {}).get("package_name") == PACKAGE]
        require(len(clients) == 1, f"Expected exactly one {PACKAGE} client in google-services.json")
        client = clients[0]
        app = client["client_info"]["mobilesdk_app_id"]
        keys = client["api_key"]
        require(len(keys) == 1, "Expected one API key for the Link Android client")
        api_key = keys[0]["current_key"]
        require(re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", project), "Invalid Firebase project ID")
        require(re.fullmatch(r"[1-9][0-9]{0,19}", sender)
                and re.fullmatch(rf"1:{sender}:android:[0-9a-f]+", app),
                "Firebase Android app ID does not match the project number")
        require(re.fullmatch(r"A[A-Za-z0-9_-]{38}", api_key), "Invalid Firebase client API key format")
    except (KeyError, TypeError, AttributeError):
        raise ValueError("Missing or invalid Android client values in google-services.json") from None
    return dict(appId=app, apiKey=api_key, projectId=project, senderId=sender)


def check_key(pem, *, apple):
    # Never pass the key as an argument or display OpenSSL diagnostics.
    require(isinstance(pem, str) and re.fullmatch(
        r"-----BEGIN (PRIVATE KEY)-----\n[A-Za-z0-9+/=\n]+\n-----END \1-----\n?", pem),
        "Expected an unencrypted PKCS#8 private key")
    command = ["pkey", "-text_pub"] if apple else ["rsa"]
    result = subprocess.run(["openssl", *command, "-noout", "-check", "-passin", "pass:"],
                            input=pem.encode(), capture_output=True)
    require(result.returncode == 0 and (not apple or b"ASN1 OID: prime256v1" in result.stdout),
            "Expected an Apple P-256 APNs key" if apple else "Expected a Google RSA service account key")


def firebase(args):
    project = firebase_client(args.google_services)["projectId"]
    account = read_json(args.service_account)
    require(account.get("type") == "service_account" and account.get("project_id") == project,
            "Firebase client and service account must belong to the same project")
    email = account.get("client_email")
    require(isinstance(email, str) and re.fullmatch(r"[a-z0-9-]+@" + re.escape(project) +
                                                   r"\.iam\.gserviceaccount\.com", email),
            "Use a dedicated service account in the Firebase project")
    require(account.get("token_uri") == TOKEN_URI, "Unexpected Google OAuth token URI")
    check_key(account.get("private_key"), apple=False)
    # Forward only validated fields. Go matches JSON field names case-insensitively.
    fields = ("type", "project_id", "client_email", "private_key", "token_uri")
    return {"fcm-service-account.json": json.dumps({k: account[k] for k in fields}) + "\n"}


def apns(args):
    require(all(re.fullmatch(r"[A-Z0-9]{10}", v) for v in (args.team_id, args.key_id)),
            "Use the ten-character Apple Team ID and APNs Key ID")
    require(len(args.bundle_id) <= 255 and re.fullmatch(r"[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+", args.bundle_id)
            and not args.bundle_id.endswith(".voip"), "Use the app bundle ID without a .voip suffix")
    key = read_secret(args.key)
    check_key(key, apple=True)
    config = dict(team_id=args.team_id, key_id=args.key_id, bundle_id=args.bundle_id,
                  private_key_path="/etc/link/secrets/callsvc/apns.p8")
    return {"apns.p8": key, "apns.json": json.dumps(config) + "\n"}


def install(ctid, files):
    require(re.fullmatch(r"[1-9][0-9]{2,8}", ctid), "Invalid Proxmox container ID")
    result = subprocess.run(["pct", "config", ctid, "--current", "1"], capture_output=True, text=True, check=True)
    cfg = dict(line.split(": ", 1) for line in result.stdout.splitlines() if ": " in line)
    tags = re.split(r"[,;\s]+", cfg.get("tags", ""))
    require(cfg.get("unprivileged") == "1" and cfg.get("hostname") == "link-server" and "link-selfhosted" in tags,
            "Expected a self-hosted, unprivileged Link server")
    inside = ["pct", "exec", ctid, "--"]
    # Confirm the finished installation before sending any secrets over stdin.
    subprocess.run([*inside, "test", "-f", "/etc/link/selfhost-verified"], check=True, capture_output=True)
    script = Path(__file__).with_name("store.py").read_text()
    subprocess.run([*inside, "python3", "-I", "-c", script], input=json.dumps(files).encode(),
                   check=True, capture_output=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest="provider", required=True)
    fcm = commands.add_parser("fcm", allow_abbrev=False)
    fcm.add_argument("--google-services", type=Path, required=True)
    fcm.add_argument("--service-account", type=Path, required=True)
    apple = commands.add_parser("apns", allow_abbrev=False)
    apple.add_argument("--team-id", required=True)
    apple.add_argument("--key-id", required=True)
    apple.add_argument("--bundle-id", required=True)
    apple.add_argument("--key", type=Path, required=True)
    for command in (fcm, apple):
        command.add_argument("--install", metavar="CTID", help="install in this Link guest without restarting it")
    args = parser.parse_args()
    try:
        files = firebase(args) if args.provider == "fcm" else apns(args)
        print("Offline checks passed. Provider permissions and delivery still need testing.")
        if args.install is not None:
            install(args.install, files)
            print(f"Credentials installed in CT {args.install}. Restart link-callsvc.service when idle.")
    except subprocess.CalledProcessError:
        parser.exit(1, "push: Check the CT, installation marker and existing credentials. No restart requested.\n")
    except (ValueError, OSError) as exc:
        parser.exit(1, f"push: {exc}\n")


if __name__ == "__main__":
    main()
