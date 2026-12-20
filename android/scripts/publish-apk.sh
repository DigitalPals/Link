#!/usr/bin/env bash
# Internal feed transport. Use android/scripts/selfhost.py feed for an offline preview.
set -euo pipefail
PVE_HOST="${LINK_PVE_HOST:?Supply a Proxmox SSH target}"
CTID="${LINK_CTID:?Supply a Link container ID}"
: "${LINK_ANDROID_SIGNER:?Supply a Link signer fingerprint}"
PACKAGE="nl.digitalpals.link"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"

die() { echo "publish-apk: $*" >&2; exit 1; }
usage() { echo "usage: $0 APK [--notes FILE] [--force] [--dry-run]" >&2; exit 2; }

build_tool() {
  local tool
  tool="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -name "$1" -type f 2>/dev/null | sort -V | tail -n 1)"
  [[ -n "$tool" ]] || die "$1 not found under $ANDROID_HOME/build-tools"
  echo "$tool"
}

APK=""
NOTES=""
FORCE=0
DRY_RUN=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --notes) [[ $# -ge 2 ]] || usage; NOTES="$2"; shift 2 ;;
    --force) FORCE=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage ;;
    -*) die "unknown option $1" ;;
    *) [[ -z "$APK" ]] || usage; APK="$1"; shift ;;
  esac
done
[[ -n "$APK" ]] || usage
[[ -f "$APK" ]] || die "no such APK: $APK"
if [[ -n "$NOTES" ]]; then
  [[ -f "$NOTES" ]] || die "no such notes file: $NOTES"
  [[ "$(wc -m <"$NOTES")" -le 4000 ]] || die "release notes are longer than 4000 characters"
fi
[[ "$CTID" =~ ^[0-9]+$ ]] || die "LINK_CTID must be a number"

# ---- check the APK locally ------------------------------------------------------------------

aapt2="$(build_tool aapt2)"
apksigner="$(build_tool apksigner)"

info="$("$aapt2" dump badging "$APK" 2>/dev/null)" || die "aapt2 can't read $APK"
badging="$(sed -n '1{/^package: /p}' <<<"$info")"
[[ -n "$badging" ]] || die "aapt2 found no package in $APK"
name_of() { sed -n "s/.* $1='\([^']*\)'.*/\1/p" <<<"$badging"; }
pkg="$(name_of name)"
code="$(name_of versionCode)"
version="$(name_of versionName)"
[[ "$pkg" == "$PACKAGE" ]] || die "$APK is package '$pkg', not $PACKAGE"
[[ "$code" =~ ^[1-9][0-9]*$ ]] || die "bad versionCode '$code' in $APK"
[[ -n "$version" ]] || die "no versionName in $APK"
[[ "$version" != *-debug && "$info" != *application-debuggable* ]] \
  || die "$APK is a debug build ($version); publish a release build"

signer_re='^(V[0-9]+(\.[0-9]+)? (Hybrid [A-Za-z]+ )?)?Signer( #[0-9]+)?( in lineage)?:?( \([^:]*\))?'
"$apksigner" verify --min-sdk-version 34 "$APK" >/dev/null 2>&1 || die "the APK's signature doesn't verify"
certs="$("$apksigner" verify --print-certs "$APK" 2>/dev/null)" || die "apksigner can't print the signer"
signer_dn="$(sed -En "s/${signer_re} certificate DN: //p" <<<"$certs")"
signer_sha="$(sed -En "s/${signer_re} certificate SHA-256 digest: //p" <<<"$certs" | sort -u)"
[[ -n "$signer_sha" ]] || die "apksigner printed no signer"
[[ "$signer_sha" != *$'\n'* ]] || die "$APK has more than one signer; publish an APK with one release signer"
[[ "$signer_dn" != *"Android Debug"* ]] || die "$APK is signed with the debug key; installed release builds would refuse it"
if [[ -v LINK_ANDROID_SIGNER ]]; then
  [[ -f "$LINK_ANDROID_SIGNER" ]] || die "missing Link signer fingerprint"
  expected="$(<"$LINK_ANDROID_SIGNER")"
  [[ "$expected" =~ ^[0-9a-f]{64}$ && "$signer_sha" == "$expected" ]] || die "unexpected Link signer"
fi

sha="$(sha256sum "$APK" | cut -d' ' -f1)"
size="$(stat -c '%s' "$APK")"
[[ "$size" -le $((200 * 1024 * 1024)) ]] || die "the APK is larger than 200 MB"

echo "Link $version (versionCode $code), $size bytes"
echo "SHA-256: $sha"
echo "Signer:  SHA-256 $signer_sha"
echo "Target:  container $CTID via $PVE_HOST"

# ---- copy and publish -----------------------------------------------------------------------

stage="link-publish-$$-$(date +%s)"
host_dir="/tmp/$stage"    # on the Proxmox node
ct_dir="/var/tmp/$stage"  # in the container

publish_args=(app publish --apk "$ct_dir/link.apk" --version-code "$code" --version-name "$version")
[[ -z "$NOTES" ]] || publish_args+=(--notes-file "$ct_dir/notes.txt")
[[ "$FORCE" -eq 0 ]] || publish_args+=(--force)

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo
  echo "Dry run; would run:"
  echo "  ssh $PVE_HOST install -d -m 0700 $host_dir"
  echo "  scp $APK $PVE_HOST:$host_dir/link.apk"
  [[ -z "$NOTES" ]] || echo "  scp $NOTES $PVE_HOST:$host_dir/notes.txt"
  echo "  (on $PVE_HOST) check SHA-256 $sha"
  echo "  (on $PVE_HOST) pct push $CTID $host_dir/link.apk $ct_dir/link.apk --perms 0600"
  echo "  (on $PVE_HOST) pct exec $CTID -- check SHA-256, then: link-callsvc ${publish_args[*]}"
  echo "  (on $PVE_HOST) remove $host_dir and $ct_dir"
  exit 0
fi

for tool in ssh scp; do command -v "$tool" >/dev/null || die "$tool is needed"; done
# Check the actual APK against the live feed. A rollback can deliberately offer an old APK.
if [[ "$FORCE" -eq 0 ]]; then
  # shellcheck disable=SC2029 # CTID was checked to be numeric.
  ssh "$PVE_HOST" "pct exec $CTID -- /usr/local/bin/link-callsvc app show --json" |
    python3 -c '
import json, re, sys

def version(name):
    if not re.fullmatch(r"(0|[1-9][0-9]*)(\.(0|[1-9][0-9]*)){2}", name):
        sys.exit(f"publish-apk: expected major.minor.patch, got {name!r}")
    return tuple(map(int, name.split(".")))

candidate = version(sys.argv[1])
release = json.load(sys.stdin)
if release is not None:
    current = release["version_name"]
    if candidate <= version(current):
        sys.exit(f"publish-apk: Android {current} is published. Bump versionName above it and rebuild.")
' "$version"
fi
# $host_dir is made here on purpose (no spaces or quotes in it).
# shellcheck disable=SC2029
ssh "$PVE_HOST" "install -d -m 0700 '$host_dir'" || die "can't reach $PVE_HOST over ssh"
# shellcheck disable=SC2029
cleanup_host() { ssh "$PVE_HOST" "rm -rf '$host_dir'" >/dev/null 2>&1 || true; }
trap cleanup_host EXIT
scp -q "$APK" "$PVE_HOST:$host_dir/link.apk" || die "copying the APK to $PVE_HOST failed"
if [[ -n "$NOTES" ]]; then
  scp -q "$NOTES" "$PVE_HOST:$host_dir/notes.txt" || die "copying the notes to $PVE_HOST failed"
fi

# The remote half runs on the Proxmox node; its arguments are quoted for the
# remote shell with printf %q.
remote_args=("$CTID" "$host_dir" "$ct_dir" "$sha" "${publish_args[@]}")
# shellcheck disable=SC2029 # the arguments are expanded here on purpose, quoted with %q
ssh "$PVE_HOST" "bash -s -- $(printf '%q ' "${remote_args[@]}")" <<'REMOTE' || die "publishing on container $CTID failed (see above)"
set -euo pipefail
ctid="$1" host_dir="$2" ct_dir="$3" sha="$4"
shift 4
fail() { echo "publish-apk (on $(hostname)): $*" >&2; exit 1; }
cleanup() { pct exec "$ctid" -- rm -rf "$ct_dir" >/dev/null 2>&1 || true; }
trap cleanup EXIT

actual="$(sha256sum "$host_dir/link.apk" | cut -d' ' -f1)"
[ "$actual" = "$sha" ] || fail "checksum mismatch after copying to the node"
pct exec "$ctid" -- test -x /usr/local/bin/link-callsvc || fail "container $ctid has no /usr/local/bin/link-callsvc"
pct exec "$ctid" -- /usr/local/bin/link-callsvc app show >/dev/null 2>&1 \
  || fail "the link-callsvc in container $ctid can't publish apps yet: update it first"
pct exec "$ctid" -- install -d -m 0700 "$ct_dir"
pct push "$ctid" "$host_dir/link.apk" "$ct_dir/link.apk" --perms 0600 || fail "pct push of the APK failed"
if [ -f "$host_dir/notes.txt" ]; then
  pct push "$ctid" "$host_dir/notes.txt" "$ct_dir/notes.txt" --perms 0600 || fail "pct push of the notes failed"
fi
# pct push can exit 0 when the write inside the container fails: check there.
pct exec "$ctid" -- sh -ceu 'a=$(sha256sum "$1"); [ "${a%% *}" = "$2" ]' sh "$ct_dir/link.apk" "$sha" \
  || fail "checksum mismatch inside container $ctid"
pct exec "$ctid" -- /usr/local/bin/link-callsvc "$@"
REMOTE

echo
echo "Published. Phones see it at their next check (app start, every 6 hours, or Settings > Check for updates)."
echo "Check: ssh $PVE_HOST pct exec $CTID -- /usr/local/bin/link-callsvc app show"
