#!/usr/bin/env bash
# Device-free Gateway checks. Never use a developer's existing Android signing directory.
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-}" in
  ""|--quick) ;;
  *) echo "usage: $0 [--quick]" >&2; exit 2 ;;
esac
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
if [[ -z ${JAVA_HOME:-} ]] && command -v mise >/dev/null; then
  JAVA_HOME=$(mise where java@temurin-21)
  export JAVA_HOME
fi
echo '497c8c2a7e5031f6aa847f88104aa80a93532ec32ee17bdb8d1d2f67a194a9c7  gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -
shellcheck scripts/*.sh sip-pjsua2/native/*.sh
sha256sum --check native-inputs.sha256
export ANDROID_USER_HOME="$PWD/.gradle/android-home"
gradle=(./gradlew --no-daemon --console=plain)
if [[ ${1:-} == --quick ]]; then
  # Pairing includes device-free Android checks and needs no native output.
  exec "${gradle[@]}" :voice-api:test :gateway:test :pairing:testDebugUnitTest :pairing:lintDebug \
    :telephony:testDebugUnitTest :privileged:testDebugUnitTest
fi

# Start from sources even when previous Gradle and JNI outputs exist.
"${gradle[@]}" clean
rm -rf sip-pjsua2/src/generated
mkdir -p build
if ! sip-pjsua2/native/build-pjsua2.sh >build/native.log 2>&1; then
  tail -n 40 build/native.log >&2
  exit 1
fi
tail -n 4 build/native.log
# Exercise the identical verified libopus sources on the build host. The ARM64
# link map and the APK build IDs are checked separately, without running Android.
opus="$PWD/sip-pjsua2/build/pjproject/opus-1.6.1"
mkdir -p sip-pjsua2/build/host-opus
(
  cd sip-pjsua2/build/host-opus
  "$opus/configure" --quiet --disable-shared --disable-doc --disable-extra-programs
  make -s -j"${JOBS:-4}" >make.log
  cc -I"$opus/include" ../../../scripts/opus-smoke.c .libs/libopus.a -lm -o smoke
  ./smoke
)
"${gradle[@]}" :voice-api:test :gateway:test testDebugUnitTest lintDebug :app:assembleDebug :app:assembleRelease
python3 scripts/check-apks.py

# Rehearse a release with a disposable identity outside the source tree.
umask 077
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
openssl rand -hex 16 > "$work/pass"
keytool -genkeypair -storetype PKCS12 -keystore "$work/test.p12" -storepass:file "$work/pass" \
  -alias test -keyalg RSA -keysize 2048 -validity 1 -dname "CN=Link build test"
keytool -exportcert -keystore "$work/test.p12" -storepass:file "$work/pass" -alias test |
  sha256sum | cut -d' ' -f1 > "$work/signer.sha256"
sign=(../android/scripts/selfhost.py sign gateway --keystore "$work/test.p12" --alias test
      --signer "$work/signer.sha256" --apk app/build/outputs/apk/release/app-release-unsigned.apk)
"${sign[@]}" --previous-code 0 --out "$work/signed" < "$work/pass"
if "${sign[@]}" --previous-code 2100000000 --out "$work/older" < "$work/pass"; then
  echo "Accepted a non-increasing Gateway update" >&2
  exit 1
fi
