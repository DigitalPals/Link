#!/usr/bin/env python3
"""Build Link APKs, sign and verify them offline, or seed your own Link update feed."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/push"))
from configure import PACKAGE, firebase_client, private_file, require


PACKAGES = {"link": PACKAGE, "gateway": PACKAGE + ".gateway"}
SIGNER = (r"^(?:V[0-9]+(?:\.[0-9]+)? (?:Hybrid [A-Za-z]+ )?)?Signer(?: #[0-9]+)?"
          r"(?: in lineage)?:?(?: \([^:\n]*\))? certificate ")
UNSIGNED = "app/build/outputs/apk/release/app-release-unsigned.apk"


def sdk(tool):
    home = os.environ.get("ANDROID_HOME")
    require(home, "Set ANDROID_HOME to the Android SDK")
    return Path(home).resolve() / "build-tools/37.0.0" / tool


def version(app, value, code):
    require(isinstance(value, str) and len(f"{value} ({code})") <= 32
            and re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", value),
            "Use a release version like 1.2.3 that fits Link's 32-character app version field")
    parts = tuple(map(int, value.split(".")))
    require(app != "gateway" or max(parts) <= 999, "Use at most three digits per Gateway version component")
    return parts


def metadata(app, apk):
    output = subprocess.check_output([sdk("aapt2"), "dump", "badging", apk], text=True, stderr=subprocess.DEVNULL)
    match = re.match(r"package: name='([^']+)' versionCode='([1-9][0-9]{0,9})' versionName='([^']+)'", output)
    require(match and match[1] == PACKAGES[app] and "application-debuggable" not in output,
            f"Expected a non-debug {PACKAGES[app]} APK")
    code, name = int(match[2]), match[3]
    require((9 if app == "gateway" else 1) <= code <= 2100000000, "Invalid release version code")
    version(app, name, code)
    return code, name


def unsigned(app, apk):
    result = metadata(app, apk)
    check = subprocess.run([sdk("apksigner"), "verify", apk], capture_output=True)
    require(check.returncode == 1 and b"Missing META-INF/MANIFEST.MF" in check.stderr,
            "Expected an unsigned release APK from a trusted source build")
    return result


def build(args):
    env = {k: v for k, v in os.environ.items() if not k.startswith("LINK_")}
    env["LINK_BUILD_DIALING_PROFILE"] = args.dialing_profile
    if args.app == "gateway":
        project = ROOT / "gateway"
        # Clean build including the pinned native stack, APK checks and disposable signing rehearsal.
        env["PATH"] = str(project / ".gradle/swig/bin") + os.pathsep + env["PATH"]
        subprocess.run(["scripts/check.sh"], cwd=project, env=env, stdin=subprocess.DEVNULL, check=True)
    else:
        project = ROOT / "android"
        version(args.app, args.version_name, args.version_code)
        require(1 <= args.version_code <= 2100000000, "Invalid Android version code")
        with tempfile.TemporaryDirectory() as work:
            if args.google_services:
                values = firebase_client(args.google_services)
                props = Path(work) / "firebase.properties"
                props.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
                env["LINK_ANDROID_FIREBASE_FILE"] = str(props)
            subprocess.run(["./gradlew", "--console=plain", "--no-daemon", "--no-build-cache",
                            "--no-configuration-cache", f"-PlinkVersionCode={args.version_code}",
                            f"-PlinkVersionName={args.version_name}", "clean", ":app:assembleRelease"],
                           cwd=project, env=env, stdin=subprocess.DEVNULL, check=True)
        print("Firebase enabled" if args.google_services else "Push off. No incoming calls or background alerts.")
    apk = project / UNSIGNED
    code, name = unsigned(args.app, apk)
    if args.app == "link":
        require((code, name) == (args.version_code, args.version_name), "Gradle produced an unexpected version")
    print(f"Dialing profile: {args.dialing_profile}")
    print(f"Unsigned {args.app} {name} ({code}): {apk}")


def verify(app, apk, signer):
    code, name = metadata(app, apk)
    result = subprocess.run([sdk("apksigner"), "verify", "--print-certs", "--min-sdk-version", "34", apk],
                            text=True, capture_output=True)
    require(result.returncode == 0, "APK signature does not verify")
    digests = re.findall(SIGNER + r"SHA-256 digest: ([0-9a-f]{64})$", result.stdout, re.M)
    names = re.findall(SIGNER + r"DN: (.*)$", result.stdout, re.M)
    require(set(digests) == {signer} and names and not any("Android Debug" in dn for dn in names),
            "Expected exactly the pinned release signer")
    digest = hashlib.sha256()
    with apk.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    print(f"Verified {app} {name} ({code})\nSigner SHA-256: {signer}\nAPK SHA-256: {digest.hexdigest()}", flush=True)
    return code, name, digest.hexdigest()


def sign(args, apk, signer):
    key = private_file(args.keystore)
    require(args.alias.strip(), "Supply the signing key alias")
    require(not args.out.exists() and not args.out.is_symlink(), "Choose a new release directory")
    code, name = unsigned(args.app, apk)
    require(0 <= args.previous_code < code, "Build a higher version code than the previous release")
    signed = apk.with_name(f"{args.app}-{name}-{code}.apk")
    # Only apksigner reads the keystore and prompts for its password.
    subprocess.run([sdk("apksigner"), "sign", "--ks", key, "--ks-key-alias", args.alias,
                    "--v4-signing-enabled", "false", "--out", signed, apk], check=True)
    actual_code, actual_name, sha = verify(args.app, signed, signer)
    require((actual_code, actual_name) == (code, name), "Unexpected version after signing")
    args.out.mkdir(mode=0o700, parents=True)
    shutil.copyfile(signed, args.out / signed.name)
    (args.out / "SHA256SUMS").write_text(f"{sha}  {signed.name}\n")
    (args.out / "signer.sha256").write_text(signer + "\n")
    print(f"Signed release in {args.out}. Nothing uploaded.")


def feed(args, apk, signer):
    require(re.fullmatch(r"root@[a-zA-Z0-9][a-zA-Z0-9.-]*", args.host)
            and re.fullmatch(r"[1-9][0-9]{2,8}", args.ctid), "Specify root@node and a numeric container ID")
    code, name, sha = verify(args.app, apk, signer)
    print(f"Target: {args.host} CT {args.ctid}, {args.app} feed", flush=True)
    if not args.publish:
        print("Offline preview. Add --publish to check and update this feed.")
        return

    guest = ["ssh", args.host, "pct", "exec", args.ctid, "--"]
    subprocess.run([*guest, "test", "-f", "/etc/link/selfhost-verified"], check=True)
    show = [*guest, "/usr/local/bin/link-callsvc", "app", "show", "--app", args.app, "--json"]
    current = json.loads(subprocess.check_output(show))
    if current is not None:
        previous = version(args.app, current["version_name"], current["version_code"])
        require(code > current["version_code"] and version(args.app, name, code) > previous,
                "Increase both the version code and visible version above the published release")

    # Use the established transfer, checksum and publication path on a private
    # copy of the exact bytes verified above. Never inherit a deployment target.
    pin = apk.with_name("signer.sha256")
    pin.write_text(signer + "\n")
    env = dict(os.environ, LINK_PVE_HOST=args.host, LINK_CTID=args.ctid,
               LINK_GATEWAY_SIGNER=str(pin), LINK_ANDROID_SIGNER=str(pin))
    script = "android/scripts/publish-apk.sh" if args.app == "link" else "gateway/scripts/release.sh"
    subprocess.run([ROOT / script, apk], env=env, check=True)
    release = json.loads(subprocess.check_output(show))
    require(release and (release["version_code"], release["version_name"], release["sha256"]) == (code, name, sha),
            "Check the feed. Its current release differs from the verified APK.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest="action", required=True)
    builds = commands.add_parser("build", help="build an unsigned APK from source").add_subparsers(
        dest="app", required=True)
    gateway = builds.add_parser("gateway", allow_abbrev=False)
    link = builds.add_parser("link", allow_abbrev=False)
    for builder in (link, gateway):
        builder.add_argument("--dialing-profile", choices=("nl-generic", "nl-odido", "be-generic"),
                             default="nl-generic", help="match your server and other apps (default: nl-generic)")
    link.add_argument("--version-code", type=int, required=True)
    link.add_argument("--version-name", required=True)
    push = link.add_mutually_exclusive_group(required=True)
    push.add_argument("--google-services", type=Path)
    push.add_argument("--no-push", action="store_true")
    for action, description in (
        ("sign", "sign a reviewed unsigned APK into a new release directory"),
        ("verify", "check an APK against a trusted signing certificate"),
        ("feed", "preview a local update or publish with --publish"),
    ):
        command = commands.add_parser(action, help=description, allow_abbrev=False)
        command.add_argument("app", choices=PACKAGES)
        command.add_argument("--apk", type=Path, required=True)
        command.add_argument("--signer", type=Path, required=True, help="trusted certificate SHA-256 file")
        if action == "sign":
            command.add_argument("--keystore", type=Path, required=True)
            command.add_argument("--alias", required=True)
            command.add_argument("--previous-code", type=int, required=True)
            command.add_argument("--out", type=Path, required=True)
        if action == "feed":
            command.add_argument("--host", required=True)
            command.add_argument("--ctid", required=True)
            command.add_argument("--publish", action="store_true", help="update the selected feed")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        for tool in ("aapt2", "apksigner"):
            require(os.access(sdk(tool), os.X_OK), f"Missing {tool}. Install Android Build Tools 37.0.0")
        if args.action == "build":
            build(args)
            return
        require(args.signer.is_file() and args.signer.stat().st_size <= 128, "Expected a signer fingerprint file")
        signer = args.signer.read_text().strip()
        require(re.fullmatch(r"[0-9a-f]{64}", signer), "Use one lowercase certificate SHA-256 fingerprint")
        require(args.apk.is_file() and 4 <= args.apk.stat().st_size <= 200 * 1024 * 1024, "Expected an APK up to 200 MiB")
        with tempfile.TemporaryDirectory() as work:
            apk = Path(work) / "input.apk"
            shutil.copyfile(args.apk, apk)
            if args.action == "sign":
                sign(args, apk, signer)
            elif args.action == "feed":
                feed(args, apk, signer)
            else:
                verify(args.app, apk, signer)
    except subprocess.CalledProcessError as error:
        parser.exit(1, f"selfhost: {Path(error.cmd[0]).name} failed\n")
    except (ValueError, OSError, TypeError, KeyError) as error:
        parser.exit(1, f"selfhost: {error}\n")


if __name__ == "__main__":
    main()
