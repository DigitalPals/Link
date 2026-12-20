# Use your own Link apps and notifications

Use a trusted source checkout to build the apps. The [server installer](install.md)
works without app keys. For incoming calls, each everyday phone needs a push
registration and your server needs credentials for the same project or app.
One server supports one Firebase project and one Apple bundle ID at a time.

| Phone | What to use |
| --- | --- |
| Dedicated Android phone with the SIM | Link Gateway, its own Android signing key, no Firebase |
| Everyday Android phone | Link, a separate signing key, Google Play services and your Firebase project |
| iPhone | Your own Apple Developer team, signed Link app and APNs key |

**A fresh Android build with push off cannot receive incoming calls, even if open.**
Link selects phones with registered push tokens when the call arrives. A build
without Firebase can enroll, set up Gateway and access messages while open.
It has no background alerts. An Android phone with Link is needed to
[pair Gateway](../gateway/PAIRING.md), including in an iPhone household.

You control the server, app builds and notification credentials. Delivery still
uses Google or Apple. There is no shared push service, public app host or
preconfigured signing key. Keep your server private. Never put a server key,
signing key, password or service account in a build, web page or release.

## Build the Android apps

Choose the server's [dialing profile](install.md#dialing-profile) for both
builds. The self-hosted build commands default to `nl-generic`. For another
profile, add the same option, for example `--dialing-profile be-generic`,
to both `build link` and `build gateway`.

Use Linux x86-64, Python 3.9+, JDK 21, the Android SDK command-line tools
and a clean, trusted checkout. Set `ANDROID_HOME` and `JAVA_HOME` and put the
JDK on `PATH`. Both APKs target ARM64 phones running Android 14 or newer.
Start in the checkout root. The first build downloads dependencies.

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  'platforms;android-36' 'build-tools;36.0.0' 'build-tools;37.0.0'
apps=android/scripts/selfhost.py
```

### Link with Firebase

1. Create a Firebase project and register an Android app with the exact package
   `nl.digitalpals.link`. Enable Cloud Messaging HTTP v1. Download the Android
   app's `google-services.json` into a private directory outside the checkout.
   Its client values are visible in the APK. Follow Google's [API key
   guidance](https://firebase.google.com/docs/projects/api-keys), including
   the release certificate SHA-1 for any Android application restriction.
2. In the **same project**, create a dedicated Google service account for the
   server with just the Firebase Cloud Messaging API Admin role
   (`roles/firebasecloudmessaging.admin`). Save its JSON key securely on the
   Proxmox node. Keep it off the build machine. See [FCM server
   authentication](https://firebase.google.com/docs/cloud-messaging/auth-server).
3. Build with the client file. Use the same client file for the
   [server check](#configure-the-server) below. All examples use sample versions.

```bash
client="$HOME/.config/my-link/google-services.json"
chmod 600 "$client"
"$apps" build link --version-name 1.10.0 --version-code 1 --google-services "$client"
```

To deliberately build without incoming calls and background alerts, replace
`--google-services "$client"` with `--no-push`. The build requires one of these
choices. Never offer a no-push build as an update to phones that need to ring.

The helper selects the matching Android client, checks the project number
against the Android app ID and gives Gradle just four Firebase client values.
It clears inherited Link settings. Plain Gradle builds are unsigned for
release and have push off unless explicitly given `LINK_ANDROID_SIGNING_FILE`
or `LINK_ANDROID_FIREBASE_FILE`. A missing override file stops the build.

### Gateway

Install the [Gateway prerequisites](../CONTRIBUTING.md#gateway),
including the native tools, Go, ShellCheck and Python venv. Use a checkout path without
spaces. The helper runs the full clean Gateway check, including the native
build, APK inspection and disposable signing rehearsal.

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  'platforms;android-37.0' 'ndk;28.2.13676358' platform-tools
python3 -m venv gateway/.gradle/swig
gateway/.gradle/swig/bin/pip install --no-deps --only-binary=:all: \
  --require-hashes -r gateway/scripts/requirements.txt
"$apps" build gateway
```

## Sign a release

Use separate, long-lived release identities for Link and Gateway. Keep
encrypted backups of the keystores, passwords and trusted fingerprints.
Losing a key can require uninstalling and enrolling or pairing again.
Avoid mixing builds from different signers on one feed.

On your signing machine, create keys **once** if you don't already have
them. These commands prompt for passwords. Choose a new directory outside
the checkout. For an existing PKCS12 key use its own alias and record the
SHA-256 of its exported certificate the same way.

```bash
keys="$HOME/.config/my-link-signing"
(
  set -eu
  umask 077
  mkdir -m 700 "$keys"
  for app in link gateway; do
    keytool -genkeypair -storetype PKCS12 -keystore "$keys/$app.p12" \
      -alias "$app" -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=My Link $app"
    keytool -exportcert -keystore "$keys/$app.p12" -alias "$app" -file "$keys/$app.cer"
    sha256sum "$keys/$app.cer" | cut -d' ' -f1 > "$keys/$app.sha256"
  done
)
```

Sign only trusted unsigned builds. For offline signing, transfer the reviewed
APKs and check their hashes against the build machine. Use the same trusted
checkout and SDK build tools on the signer. Each keystore must be an
owner-only regular file (0400 or 0600) outside the checkout. Use the highest
previous version code across your installations and feed, or 0 for a first
release. Each output directory must be new.

```bash
release="$HOME/releases/my-link-1"
"$apps" sign link --apk android/app/build/outputs/apk/release/app-release-unsigned.apk \
  --keystore "$keys/link.p12" --alias link --signer "$keys/link.sha256" \
  --previous-code 0 --out "$release/link"
"$apps" sign gateway --apk gateway/app/build/outputs/apk/release/app-release-unsigned.apk \
  --keystore "$keys/gateway.p12" --alias gateway --signer "$keys/gateway.sha256" \
  --previous-code 0 --out "$release/gateway"
```

Only `apksigner` prompts for the keystore password during signing. The helper
checks package, version, debug flag, signature and pinned signer before
writing the signed APK, `SHA256SUMS` and `signer.sha256`. It uploads nothing.

### Public releases and first install

APK signatures authenticate the app. A checksum catches transfer errors.
**Obtain the expected signing certificate fingerprint independently** of
the download. A replacement APK can come with replacement checksum and
fingerprint files. Save each trusted fingerprint as 64 lowercase hex
digits in a separate file. On an SDK machine, check each download before
transferring it to the correct phone. Confirm its version to avoid an old
but validly signed release.

```bash
for app in link gateway; do
  (cd "$release/$app" && sha256sum -c SHA256SUMS) || break
  "$apps" verify "$app" --signer "$keys/$app.sha256" --apk "$release/$app"/"$app"-*.apk || break
done
```

Before distributing a build, check the [original Link licence](../LICENSE),
[Linphone SDK terms](license-inventory.md#android-and-iphone-clients)
and [Gateway source and notices](../gateway/licenses/THIRD_PARTY_NOTICES.md).
Supply the corresponding source and applicable notices for each binary. Use immutable,
versioned HTTPS releases with the signed APK, checksums, signer fingerprint,
compatible server version, source revision and push requirements. Publish
the fingerprint through a second trusted channel. Never share a Firebase
service account with people downloading the APK. A generic public Link APK
cannot take another Firebase project at runtime. Build your own for incoming
calls. Gateway has no such project dependency.

Transfer the verified APKs privately, for example by USB. Open each APK in
Files, allow installation from Files if requested, then revoke that permission.
[Enroll Link](install.md#continue-on-your-phone) before pairing Gateway.
Keep enrollment codes, phone names and credentials private.

### Use the local update feeds

Your own server can offer later versions to enrolled Android phones and the
paired Gateway. The first release can seed each feed after the manual install.
Use the same signing certificate and raise **both** the visible version and
code on each update. For Link pass the new values to `build link`. Gateway
takes both from `gateway/app/build.gradle.kts`. Use `major.minor.patch`.

On the SDK machine, supply a verified SSH target for your Proxmox node and
the CT ID printed by your installer. Only the public fingerprint files are
needed here. Replace the sample host and ID. Preview each target offline.

```bash
node=root@node.example
ctid=333
for app in link gateway; do
  "$apps" feed "$app" --host "$node" --ctid "$ctid" \
    --signer "$keys/$app.sha256" --apk "$release/$app"/"$app"-*.apk || break
done
```

Add `--publish` to the chosen `feed` command to update that feed. It checks
the guest's installation marker, checks the current release, transfers the
verified APK and compares the resulting feed version and hash. No service
restart is needed. To check again, run on the node with your CT ID.

```bash
pct exec "$ctid" -- /usr/local/bin/link-callsvc app show --app link
pct exec "$ctid" -- /usr/local/bin/link-callsvc app show --app gateway
```

Link offers updates under Settings › App preferences. Gateway checks its own
feed when paired and waits for safe conditions to install. If an update is
refused, check package, signer and version against the installed build. To
roll back a bad change, rebuild the known good source with higher versions.

## Build and distribute Link for iPhone

Use your own Mac, Apple Developer Program membership, Xcode 27.1 or a
compatible version, XcodeGen and a physical iPhone running iOS 27 or later.
Work from a private copy of the source.

1. Register an explicit App ID in your Apple team for a unique bundle ID
   you control, for example `org.example.myphone`. Enable Push Notifications.
   In `ios/project.yml` set `DEVELOPMENT_TEAM` to your Team ID, change the
   Link target's `PRODUCT_BUNDLE_IDENTIFIER` to the new ID and use that ID
   with `.tests` appended for LinkTests. Update `bundleIdPrefix` and the URL
   type name for your organisation. Keep the `link` URL scheme, `audio` and
   `voip` background modes and `aps-environment` entitlement. Set
   `LINK_DIALING_PROFILE` to match the server. The Xcode project defaults
   to `nl-odido`, so use `nl-generic` for a standard new installation.
2. Run `cd ios && xcodegen generate && open Link.xcodeproj`. In Signing &
   Capabilities, select your team and automatic signing. Check the generated
   profile includes Push Notifications. Run Debug on a registered phone for
   sandbox testing. Allow microphone, local network and notifications.
3. [Create an APNs authentication key](https://developer.apple.com/help/account/keys/create-a-private-key/)
   for the same team. Authorize the environments you use and both
   `org.example.myphone.voip` for calls and `org.example.myphone` for
   alerts. Link loads one provider key. If a single key cannot cover both
   environments, use a separate test server for sandbox. Save the Key ID,
   Team ID and downloaded `.p8` safely. The server needs this APNs key.
   Keep Apple signing certificates and App Store Connect API keys separate.
4. For distribution, set `MARKETING_VERSION` and increase
   `CURRENT_PROJECT_VERSION`, regenerate the project and archive Release.
   Inspect the exported app's signed `aps-environment`. Link registers
   sandbox tokens in Debug and production tokens in Release. A locally
   development-signed Release can therefore register the wrong environment.

Choose [Ad Hoc distribution](https://developer.apple.com/help/account/provisioning-profiles/create-an-ad-hoc-provisioning-profile/)
for registered devices with a valid distribution profile. For
[TestFlight](https://developer.apple.com/help/app-store-connect/test-a-beta-version/testflight-overview/),
create your own App Store Connect app record with this bundle ID, upload
through Xcode Organizer and invite testers. Builds expire after 90 days.
External testing can require beta review. App Store distribution needs
review, licensing and privacy and export compliance checks. An IPA download
alone won't provision other phones. Link's local feeds serve Android only.

## Configure the server

Use a private root shell on the Proxmox node, Python 3.9+ and OpenSSL 3.
Start in the root of your trusted checkout or verified installer bundle.
Put only the selected credentials in a private directory outside that tree,
owned by root, mode 0700, with regular files mode 0600. Use secure transfer
and keep secrets out of arguments, shell history, screenshots and logs.

Replace the sample ID. Run **only** the commands for your platforms. These
checks run offline and change nothing. For FCM use the exact Android client
file used at build time and the associated server service account. For APNs
replace all three example identifiers with your own. Use the base bundle ID.

```bash
ctid=333
credentials=/root/my-link-push
push=deploy/push/configure.py
fcm=(fcm --google-services "$credentials/google-services.json"
     --service-account "$credentials/fcm-service-account.json")
apns=(apns --team-id ABCDE12345 --key-id QWERT12345 --bundle-id org.example.myphone
      --key "$credentials/apns.p8")

python3 "$push" "${fcm[@]}"
python3 "$push" "${apns[@]}"
```

The check compares project IDs, account domain, Google token URL, Android
package and app ID, checks key types and validates Apple identifier formats.
It cannot prove provider permissions, Apple topic ownership, key revocation
status or that an installed APK used the file you supplied.

Before applying, ensure `active_calls=0`, no active Asterisk channels and no
pending sends. Take a snapshot or [recovery backup](maintenance.md#back-up) first.

```bash
pct exec "$ctid" -- /usr/local/bin/link-callsvc health
pct exec "$ctid" -- /usr/sbin/asterisk -rx 'core show channels count'
```

For initial setup, add `--install` with that guest's ID. Run just the providers
you checked. The helper confirms an unprivileged self-hosted Link guest and
its verification marker, sends validated credentials over stdin and creates
only the selected files in `/etc/link/secrets/callsvc` with mode 0600.
FCM uses `fcm-service-account.json`. APNs uses `apns.p8` and `apns.json`.
Matching files are preserved. Different credentials require a deliberate
rotation. The initial setup helper cannot replace existing credentials.

```bash
python3 "$push" "${fcm[@]}" --install "$ctid"
python3 "$push" "${apns[@]}" --install "$ctid"
```

Check the line is still idle before restarting the call service once. Keep
the original keys in protected backup storage and remove temporary copies
from the node. Allow time for Gateway to reconnect if already paired.

```bash
pct exec "$ctid" -- systemctl restart link-callsvc.service
pct exec "$ctid" -- /usr/local/bin/link-callsvc health
pct exec "$ctid" -- /usr/local/bin/link-callsvc gateway status
pct exec "$ctid" -- /usr/local/bin/link-callsvc device list
pct exec "$ctid" -- journalctl -u link-callsvc.service -b --no-pager -g 'APNs|FCM|push token warm-up'
```

### Check delivery

Open each enrolled phone once after an update. Check that the enabled
phones you expect to ring have `push=true`, with `alert=true` on iPhone
for message alerts. `push_ready` counts phones with a call token and a
loaded sender. Health can say `degraded` for a no-push phone. A ready
count alone cannot prove delivery. Check the enabled Gateway routes
(`trunk_registered=true`, `sms_status=ready`). With each everyday phone
locked and the app in the background, call from another phone you control,
answer, check audio both ways and send a test text. Repeat off Wi-Fi over
your private network.

| Symptom | Check |
| --- | --- |
| Missing sender or token | Look for the configured FCM or APNs sender in the service startup log. Check file permissions, restart after installation, reopen Link and check notification permissions. |
| FCM warm-up failed or `SENDER_ID_MISMATCH` | Check clock, DNS, outbound HTTPS to `oauth2.googleapis.com` and `fcm.googleapis.com`, the API and IAM role. Verify the app and service account again. A new Firebase project needs a matching APK and fresh registration. |
| Android has no push | Check Google Play services and the build choice. Open Link again after a force stop. Check notification channels, battery restrictions and Do Not Disturb. |
| APNs token or topic error | Check team, key, bundle ID and development versus production signing. Allow outbound HTTP/2 over TLS to `api.push.apple.com` or `api.sandbox.push.apple.com`. Test CallKit and alert delivery separately. |
| Rings but cannot answer | Check private API, SIP and media reachability. Provider delivery alone cannot connect a call. |

## Other delivery options

**A managed relay is possible but unavailable in Link.** A public app could
use a publisher's FCM project and Apple identity if an opt-in relay kept
the provider keys. Giving each server those keys would let it impersonate
the publisher. A relay would need authenticated enrollment binding each
server to its own devices, revocation, per-server quotas, replay and expiry
checks, and abuse handling. It would see delivery metadata such as timing,
device handles and message kinds. Keep phone numbers and text bodies out
of it, preserve caller sealing and disclose retention and outages. It would
also need a supported server integration and a distribution owner.

**UnifiedPush would require app and server changes.** Android would need
a [connector and distributor](https://unifiedpush.org/developers/intro/),
registration renewal and removal, plus a choice of delivery method.
Link currently accepts FCM and APNs tokens. A UnifiedPush subscription
needs a protected endpoint URL and Web Push encryption material. The
server would need a new provider and registration contract, an endpoint
policy that prevents requests to arbitrary internal services, and expiry,
priority and duplicate handling. Test delivery during Doze, unlock after
reboot and incoming call handling on real devices. A distributor cannot
assume the [Android background-start exemption](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
available to [high-priority FCM](https://firebase.google.com/docs/cloud-messaging/android/message-priority).
On iPhone, [PushKit and CallKit](https://developer.apple.com/documentation/pushkit/responding-to-voip-notifications-from-pushkit)
still require APNs for background VoIP calls.
