#!/usr/bin/env bash
# Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
# Builds pjproject's pjsua2 SWIG/Java binding for Android into this module:
#   src/generated/java      org.pjsip.pjsua2.* (SWIG output)
#   src/generated/jniLibs   libpjsua2.so + libc++_shared.so per ABI
# Both are git-ignored; rerun after a clean checkout or a native configuration change.
# Link Gateway fork, 2026-12-12. Build only the Pixel ABI on Linux.
# Only verified tarballs survive a rebuild. No checked-in binaries or Android device required.
# Media: null sound device only (no Android audio backend, so pjsua never touches
# AudioManager), G.711 + mono Opus (up to 16 kHz), bundled libsrtp and OpenSSL TLS.
set -euo pipefail

PJ_VERSION=2.17
PJ_SHA256=065fe06c06788d97c35f563796d59f00ce52fe9558a52d7b490a042a966facce
OSSL_VERSION=3.5.9
OSSL_SHA256=603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a
OPUS_VERSION=1.6.1
OPUS_SHA256=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
ABI=arm64-v8a
APP_PLATFORM=android-30
NDK=28.2.13676358
JOBS=${JOBS:-4}

# Use one NDK toolchain for ThinLTO across all static dependencies and the JNI wrapper.
NATIVE_CFLAGS="-O2 -fPIC -flto=thin -ffunction-sections -fdata-sections -fvisibility=hidden"
NATIVE_LDFLAGS="-flto=thin -Wl,--gc-sections"

HERE=$(cd "$(dirname "$0")" && pwd)
MODULE=$(dirname "$HERE")
WORK="$MODULE/build/pjproject"
export ANDROID_NDK_ROOT="${ANDROID_HOME:?Set ANDROID_HOME}/ndk/$NDK"
LLVM_BIN="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$LLVM_BIN/llvm-ar" ] || { echo "Install NDK $NDK on Linux x86_64" >&2; exit 1; }
command -v swig >/dev/null || { echo "Install SWIG" >&2; exit 1; }
export AR="$LLVM_BIN/llvm-ar" RANLIB="$LLVM_BIN/llvm-ranlib"
API=${APP_PLATFORM#android-}

mkdir -p "$WORK"
fetch() {
  local archive=$1 url=$2 sha=$3
  if [[ ! -f "$archive" ]]; then
    curl -fsSL --proto '=https' --retry 3 -o "$archive.part" "$url"
    echo "$sha  $archive.part" | sha256sum -c -
    mv "$archive.part" "$archive"
  else
    echo "$sha  $archive" | sha256sum -c -
  fi
}
TARBALL="$WORK/pjproject-$PJ_VERSION.tar.gz"
OSSL_TARBALL="$WORK/openssl-$OSSL_VERSION.tar.gz"
OPUS_TARBALL="$WORK/opus-$OPUS_VERSION.tar.gz"
fetch "$TARBALL" "https://github.com/pjsip/pjproject/archive/refs/tags/$PJ_VERSION.tar.gz" "$PJ_SHA256"
fetch "$OSSL_TARBALL" "https://github.com/openssl/openssl/releases/download/openssl-$OSSL_VERSION/openssl-$OSSL_VERSION.tar.gz" "$OSSL_SHA256"
fetch "$OPUS_TARBALL" "https://downloads.xiph.org/releases/opus/opus-$OPUS_VERSION.tar.gz" "$OPUS_SHA256"

rm -rf "$WORK/openssl-$OSSL_VERSION" "$WORK/opus-$OPUS_VERSION"
tar xzf "$OSSL_TARBALL" -C "$WORK"
tar xzf "$OPUS_TARBALL" -C "$WORK"

GENERATED="$MODULE/src/generated"
mkdir -p "$MODULE/src"
STAGE=$(mktemp -d "$MODULE/src/.generated-stage.XXXXXX")
cleanup() {
  if [ -n "$STAGE" ]; then rm -rf "$STAGE"; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$STAGE/java" "$STAGE/jniLibs"

OSSL_TARGET=android-arm64
OPUS_HOST=aarch64-linux-android
ABI_WORK="$WORK/$ABI"
SSL_BUILD="$ABI_WORK/openssl-build"
OPUS_BUILD="$ABI_WORK/opus-build"
SSL_PREFIX="$ABI_WORK/prefix/openssl"
OPUS_PREFIX="$ABI_WORK/prefix/opus"
SRC="$ABI_WORK/pjproject-$PJ_VERSION"
# Fresh objects, installed archives and JNI output avoid stale configuration,
# patches or linking against an earlier dependency build.
rm -rf "$ABI_WORK"
mkdir -p "$ABI_WORK"

# Static OpenSSL for SIP TLS/SRTP.
mkdir -p "$SSL_BUILD"
(
  cd "$SSL_BUILD"
  export PATH="$LLVM_BIN:$PATH"
  read -ra flags <<< "$NATIVE_CFLAGS"
  perl "$WORK/openssl-$OSSL_VERSION/Configure" "$OSSL_TARGET" \
    no-shared no-tests no-apps no-docs no-engine no-comp no-weak-ssl-ciphers no-legacy\
    no-quic no-srp no-filenames no-autoload-config\
    no-sm2 no-sm3 no-sm4 no-aria no-camellia no-ml-dsa no-slh-dsa no-ml-kem no-ec2m no-dsa\
    --prefix="$SSL_PREFIX" --openssldir=/nonexistent --libdir=lib "${flags[@]}"
  make -j"$JOBS" build_libs
  make install_dev
)

# Static libopus.
mkdir -p "$OPUS_BUILD"
(
  cd "$OPUS_BUILD"
  export CC="$LLVM_BIN/${OPUS_HOST}${API}-clang"
  export STRIP="$LLVM_BIN/llvm-strip"
  CFLAGS="$NATIVE_CFLAGS" LDFLAGS="$NATIVE_LDFLAGS" "$WORK/opus-$OPUS_VERSION/configure" \
    --host="$OPUS_HOST" --prefix="$OPUS_PREFIX" \
    --disable-shared --enable-static --with-pic --disable-doc --disable-extra-programs
  make -j"$JOBS"
  make install
)

OUT="$SRC/pjsip-apps/src/swig/java/android/pjsua2/src/main"
LIB="$OUT/jniLibs/$ABI/libpjsua2.so"
LINK_MAP="$ABI_WORK/pjsua2.link.map"
tar xzf "$TARBALL" -C "$ABI_WORK"
cp "$HERE/config_site.h" "$SRC/pjlib/include/pj/config_site.h"
# Remove for 2.18 or later if https://github.com/pjsip/pjproject/pull/5336 lands.
patch -p1 -d "$SRC" < "$HERE/pjsip-close-idle-device.patch"
patch -p1 -d "$SRC" < "$HERE/pjsip-opus-clock-rate.patch"
# Bulk byte[] <-> ByteVector copies; the stock binding is a List<Short> with one JNI call per byte.
# Must precede %template(ByteVector), so it goes right after the and_string.i include.
I="$SRC/pjsip-apps/src/swig/pjsua2.i"
# Apply the Java feature profile after upstream director declarations so its
# Endpoint override takes effect, but before headers and feature templates.
awk -v ext="$HERE/pjsua2-java-ext.i" -v profile="$HERE/pjsua2-java-profile.i" '
  /^%import "pj\/config_site.h"/ { while ((getline l < profile) > 0) print l }
  { print }
  /^%include "and_string.i"/ { while ((getline l < ext) > 0) print l }
' "$I" > "$I.new"
mv "$I.new" "$I"
grep -q vsaOutCap "$I"
grep -q 'Voice gateway Java binding profile' "$I"
(
  cd "$SRC"
  # configure-android replaces CXXFLAGS, but carries CPPFLAGS into both C and C++.
  export CPPFLAGS="${CPPFLAGS:-} $NATIVE_CFLAGS"
  export LDFLAGS="${LDFLAGS:-} $NATIVE_LDFLAGS"
  # Null audio device, G.711/Opus, TLS and SRTP; omit unused codecs/video.
  TARGET_ABI=$ABI APP_PLATFORM=$APP_PLATFORM ./configure-android --use-ndk-cflags \
    --with-ssl="$SSL_PREFIX" --with-opus="$OPUS_PREFIX" \
    --disable-sound --disable-video --disable-upnp \
    --disable-silk --disable-bcg729 --disable-lyra --disable-opencore-amr \
    --disable-openh264 --disable-vpx --disable-ffmpeg --disable-v4l2 --disable-sdl \
    --disable-libyuv --disable-libwebrtc --disable-android-mediacodec \
    --disable-gsm-codec --disable-ilbc-codec --disable-speex-codec --disable-g722-codec \
    --disable-g7221-codec --disable-l16-codec --disable-speex-aec
  grep -q "PJ_HAS_SSL_SOCK 1" pjlib/include/pj/compat/os_auto.h || { echo "SSL not enabled" >&2; exit 1; }
  grep -q "PJMEDIA_HAS_OPUS_CODEC 1" pjmedia/include/pjmedia-codec/config_auto.h || { echo "Opus not enabled" >&2; exit 1; }
  grep -q "PJMEDIA_HAS_G722_CODEC 0" pjmedia/include/pjmedia-codec/config_auto.h || { echo "G.722 not disabled" >&2; exit 1; }
  make -j"$JOBS"
  SWIG_DIR="$SRC/pjsip-apps/src/swig/java"
  make -C "$SWIG_DIR" output/pjsua2_wrap.cpp
  cp -R "$OUT/java/org" "$STAGE/java/"
  JNI_LDFLAGS="$LDFLAGS -Wl,--version-script=$HERE/pjsua2.exports.map -Wl,--exclude-libs,ALL -Wl,-Map=$LINK_MAP"
  make -C "$SWIG_DIR" -o output/pjsua2_wrap.cpp LDFLAGS="$JNI_LDFLAGS"
)

# Check the linked codec, not just the configure probe.
for symbol in pjmedia_codec_opus_init opus_encode opus_decode; do
  grep -q " $symbol$" "$LINK_MAP" || { echo "Opus symbol missing: $symbol" >&2; exit 1; }
done

EXPORTS="$ABI_WORK/pjsua2.exports.txt"
"$LLVM_BIN/llvm-nm" -D --defined-only --extern-only "$LIB" > "$EXPORTS"
grep -q 'Java_org_pjsip_pjsua2_pjsua2JNI_' "$EXPORTS" || { echo "JNI exports missing" >&2; exit 1; }
awk '$NF !~ /^(Java_org_pjsip_pjsua2_pjsua2JNI_|JNI_OnLoad$|JNI_OnUnload$)/ {
       print "Unexpected native export: " $NF > "/dev/stderr"; bad=1
     } END { exit bad }' "$EXPORTS"
mkdir -p "$STAGE/jniLibs/$ABI"
cp "$OUT/jniLibs/$ABI/"*.so "$STAGE/jniLibs/$ABI/"
rm -rf "$GENERATED"
mv "$STAGE" "$GENERATED"
STAGE=""
ls -l "$GENERATED/jniLibs"/*/
echo "pjsua2 $PJ_VERSION built for: $ABI"
