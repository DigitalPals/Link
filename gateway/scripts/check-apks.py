"""Inspect what Android would install. No emulator, server, credentials or SIM."""
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

TOOLS = Path(os.environ["ANDROID_HOME"]) / "build-tools/37.0.0"
PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_PHONE_NUMBERS",
    "android.permission.CALL_PHONE",
    "android.permission.MANAGE_ONGOING_CALLS",
    "android.permission.RECEIVE_SMS",
    "android.permission.SEND_SMS",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "android.permission.WAKE_LOCK",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
    "moe.shizuku.manager.permission.API_V23",
}
LIBS = {"lib/arm64-v8a/libpjsua2.so", "lib/arm64-v8a/libc++_shared.so"}


def run(*args):
    return subprocess.check_output(args, text=True)


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


def build_id(path):
    return re.search(r"Build ID: (\w+)", run("readelf", "-n", path))[1]


def inspect(apk, package, debug):
    print(f"Checking {apk}")
    info = run(TOOLS / "aapt2", "dump", "badging", apk)
    require(f"package: name='{package}'" in info, "wrong application ID")
    require("application: label='Link Gateway'" in info, "wrong application label")
    require(("application-debuggable" in info) == debug, "wrong debuggable flag")
    permissions = set(re.findall(r"uses-permission[^:]*: name='([^']+)'", info))
    require(permissions == PERMISSIONS, f"permission changes: {permissions ^ PERMISSIONS}")
    require("uses-feature-not-required: name='android.hardware.camera'" in info, "the camera must stay optional")
    manifest = run(TOOLS / "aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
    for flag in ("allowBackup", "usesCleartextTraffic"):
        require(re.search(rf":{flag}\(\w+\)=false", manifest), f"{flag} must be false")
    require(sorted(re.findall(r"E: (activity[-\w]*|receiver|service|provider|instrumentation)", manifest)) ==
            ["activity", "provider", "receiver", "receiver", "receiver", "receiver", "receiver", "service", "service", "service"],
            "unexpected component")
    receivers = [r.split("E:", 1)[0] for r in manifest.split("E: receiver ")[1:]]
    require(any("nl.digitalpals.link.gateway.pairing.IncomingSmsReceiver" in r and
                "android.permission.BROADCAST_SMS" in r and re.search(r":exported\(\w+\)=true", r)
                for r in receivers), "missing protected SMS receiver")
    require(any("nl.digitalpals.link.gateway.pairing.SmsCallbackReceiver" in r and
                re.search(r":exported\(\w+\)=false", r) for r in receivers), "SMS callback must be private")
    require(any("nl.digitalpals.link.gateway.pairing.StartAtBoot" in r and
                re.search(r":exported\(\w+\)=false", r) and re.search(r":directBootAware\(\w+\)=true", r)
                for r in receivers), "the boot receiver must be private and run before the first unlock")
    require(any("nl.digitalpals.link.gateway.pairing.UpdateResult" in r and
                re.search(r":exported\(\w+\)=false", r) and "directBootAware" not in r for r in receivers),
            "the installer's answer must stay private")
    require(any("nl.digitalpals.link.gateway.pairing.AfterUnlock" in r and
                re.search(r":exported\(\w+\)=false", r) and "directBootAware" not in r for r in receivers),
            "post-unlock receiver must be private")
    services = [s.split("E:", 1)[0] for s in manifest.split("E: service ")[1:]]
    require(any("nl.digitalpals.link.gateway.pairing.RecoveryService" in s and
                re.search(r":exported\(\w+\)=false", s) and re.search(r":directBootAware\(\w+\)=true", s) and
                re.search(r":foregroundServiceType\(\w+\)=0x40000000", s) for s in services),
            "recovery must be a private special-use service that runs before the first unlock")
    require(any("io.github.sparkcyf.voicesipagent.telephony.GatewayInCallService" in s and
                re.search(r":directBootAware\(\w+\)=true", s) for s in services),
            "Telecom must be able to bind the call service before the first unlock")
    # Spam labels: only Android binds the listener, with the owner's notification access, after the first unlock.
    require(any("nl.digitalpals.link.gateway.pairing.SpamListener" in s and
                re.search(r":exported\(\w+\)=true", s) and "directBootAware" not in s for s in services),
            "the spam label listener must be bound by Android only, after the first unlock")
    # Direct boot aware exactly on the boot receiver, the service and the call service (design 5.5).
    require(len(re.findall(r":directBootAware\(\w+\)=true", manifest)) == 3,
            "only the boot receiver, the service and the call service may run before the first unlock")
    require(re.findall(r"E: (queries|package)\b", manifest) == ["queries", "package"] and
            "moe.shizuku.privileged.api" in manifest.split("E: queries", 1)[1].split("E: application", 1)[0],
            "the only visible app must be Shizuku")
    for kind, name, permission in (
        ("service", "io.github.sparkcyf.voicesipagent.telephony.GatewayInCallService", "BIND_INCALL_SERVICE"),
        ("service", "nl.digitalpals.link.gateway.pairing.SpamListener", "BIND_NOTIFICATION_LISTENER_SERVICE"),
        ("provider", "rikka.shizuku.ShizukuProvider", "INTERACT_ACROSS_USERS_FULL"),
    ):
        components = [value.split("E:", 1)[0] for value in manifest.split("E: " + kind + " ")[1:]]
        require(any(name in c and "android.permission." + permission in c for c in components),
                "unexpected " + kind + " or binding permission")
    require("launchable-activity: name='nl.digitalpals.link.gateway.pairing.PairingActivity'" in info
            and manifest.count("E: intent-filter") == 6 and manifest.count("E: action") == 7
            and "android.provider.Telephony.SMS_RECEIVED" in manifest
            and "android.intent.action.LOCKED_BOOT_COMPLETED" in manifest
            and "android.intent.action.BOOT_COMPLETED" in manifest
            and "android.intent.action.MY_PACKAGE_REPLACED" in manifest
            and "android.telecom.InCallService" in manifest
            and "android.service.notification.NotificationListenerService" in manifest
            and "android.intent.action.MAIN" in manifest and "E: data" not in manifest,
            "unexpected setup entry point")
    run(TOOLS / "zipalign", "-P", "16", "-c", "4", apk)
    with ZipFile(apk) as archive, TemporaryDirectory() as work:
        require({n for n in archive.namelist() if n.startswith("lib/")} == LIBS, "unexpected JNI payload")
        for path in Path("licenses").iterdir():
            require(archive.read("assets/" + path.name) == path.read_bytes(), "license mismatch")
        require(b"[ZXing core 3.5.3]" in archive.read("assets/THIRD_PARTY_NOTICES.md"), "missing ZXing notice")
        for lib in LIBS:
            binary = Path(archive.extract(lib, work))
            require("AArch64" in run("readelf", "-h", binary), "wrong ELF architecture")
            require(build_id(binary) == build_id(Path("sip-pjsua2/src/generated/jniLibs/arm64-v8a") / binary.name),
                    "packaged library differs from the verified native build")
            if binary.name == "libpjsua2.so":
                exports = run("nm", "-D", "--defined-only", binary)
                require("Java_org_pjsip_pjsua2_pjsua2JNI_SipRxData_1linkTlsHandle" in exports,
                        "missing secure connection check")
                for method in ("getCodecOpusConfig", "setCodecOpusConfig", "codecEnum2"):
                    require("Java_org_pjsip_pjsua2_pjsua2JNI_Endpoint_1" + method in exports, "missing " + method)
    if debug:
        run(TOOLS / "apksigner", "verify", apk)
    else:
        verify = subprocess.run([TOOLS / "apksigner", "verify", apk], capture_output=True, text=True)
        require(verify.returncode == 1 and "Missing META-INF/MANIFEST.MF" in verify.stderr,
                "expected an unsigned release build")


inspect("app/build/outputs/apk/debug/app-debug.apk", "nl.digitalpals.link.gateway.debug", True)
inspect("app/build/outputs/apk/release/app-release-unsigned.apk", "nl.digitalpals.link.gateway", False)
print("Gateway APK identity, permissions, signing state, notices and arm64 Opus JNI verified")
