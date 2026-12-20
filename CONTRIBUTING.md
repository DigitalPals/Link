# Contributing to Link

Link routes real calls and messages. Use fictional contacts, test accounts and
local fakes. Keep your own phone, a live switchboard and production credentials
out of tests. Report vulnerabilities through [the security policy](SECURITY.md).

Contribute only work you have the right to share under the terms of the
files you change. Original Link work uses [AGPL-3.0-only](LICENSE).
[Gateway](gateway/licenses/THIRD_PARTY_NOTICES.md) and [other exceptions](NOTICE.md)
have separate terms. Preserve upstream notices and include the origin,
license, changes and dates for imported or adapted work.

## Prepare a change

* Describe the problem, how to reproduce it with fictional data, and the result
  you expect. Keep a patch focused. Include a regression test and list the checks
  you ran, including any you could not run.
* Keep the call service schema, Go contract, shared fixtures and both clients in
  sync. Run their checks together when a wire format or dialing rule changes.
* For UI changes include before and after screenshots from test data. Review
  images and metadata for identifiers, notification text, addresses and QR codes.
* Inspect the diff, staged files and commit metadata. Remove private names,
  credentials, signing files, local paths and captured traffic.

## Build from a complete source checkout

Use a fresh development account with Git and no signing, push or release
configuration. The first build downloads dependencies. Run each block from the
repository root. These commands build or test locally. They require no production
account, SIM, server, private builder or app-store access.

Run the [source release checks](docs/source-review.md) before sharing a snapshot.

### Go services

Use the Go toolchain specified in each module's `go.mod` (currently Go 1.27.2)
and Bash. The call service and messaging bridge use sibling modules. The tests
also read the Asterisk dialplan and Gateway contract fixtures.

```sh
scripts/check-go.sh server/sms
GOFLAGS=-tags=link_selfhost scripts/check-go.sh server/callsvc
CGO_ENABLED=0 scripts/check-go.sh server/whatsapp
(cd server/callsvc && CGO_ENABLED=0 go build -tags=link_selfhost ./cmd/link-callsvc)
(cd server/whatsapp && CGO_ENABLED=0 go build -o link-whatsapp .)
```

### Android client

Set `JAVA_HOME` to JDK 21 and `ANDROID_HOME` to an Android SDK with the
command-line tools. Accept the SDK licenses. Use the checked-in Gradle wrapper.
Without Firebase configuration push delivery is off. The debug build shares
the release application ID. Use a disposable device profile if you install it.

```sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-36' 'build-tools;36.0.0'
echo '7d3a4ac4de1c32b59bc6a4eb8ecb8e612ccd0cf1ae1e99f66902da64df296172  android/gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -
(cd android && ./gradlew --no-daemon lintDebug testDebugUnitTest assembleDebug)
```

### Gateway

Use Linux x86-64, a path without spaces, the same JDK and Android SDK, Bash,
Python 3 with venv, curl, tar, make, C/C++, binutils, Perl, patch and OpenSSL.
The native script checks source hashes and builds ARM64 bindings. This builds
the debug APK without configuring a release signer.

```sh
cd gateway
echo '497c8c2a7e5031f6aa847f88104aa80a93532ec32ee17bdb8d1d2f67a194a9c7  gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  'platforms;android-37.0' 'build-tools;37.0.0' 'build-tools;36.0.0' \
  'ndk;28.2.13676358' platform-tools
sha256sum --check native-inputs.sha256
python3 -m venv .gradle/swig
.gradle/swig/bin/pip install --no-deps --only-binary=:all: --require-hashes -r scripts/requirements.txt
PATH="$PWD/.gradle/swig/bin:$PATH" sip-pjsua2/native/build-pjsua2.sh
./gradlew --no-daemon :voice-api:test :gateway:test testDebugUnitTest lintDebug :app:assembleDebug
```

### iPhone client

Use Swift 6.4.3 on Linux or macOS for the shared logic. The app needs macOS,
Xcode 27.1, the iOS 27 simulator SDK and XcodeGen. Select an installed simulator
for hosted tests. Device push and call integration need separate setup.

```sh
(cd ios/LinkKit && swift test)
cd ios
xcodegen generate
xcodebuild -project Link.xcodeproj -scheme Link -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=NO build
xcodebuild -showdestinations -project Link.xcodeproj -scheme Link
# Set SIM to one of the iOS Simulator IDs printed above.
xcodebuild -project Link.xcodeproj -scheme Link -destination "platform=iOS Simulator,id=$SIM" test
```
