#!/usr/bin/env bash
# Internal feed transport. Use android/scripts/selfhost.py feed for an offline preview.
set -euo pipefail
PVE_HOST="${LINK_PVE_HOST:?Supply a Proxmox SSH target}"
CTID="${LINK_CTID:?Supply a Link container ID}"
SIGNER_FILE="${LINK_GATEWAY_SIGNER:?Supply a Gateway signer fingerprint}"
PACKAGE="nl.digitalpals.link.gateway"
FIRST_UPDATABLE=9 # 0.8.0 is 8; Android installs only a higher code over it
MAX_CODE=2100000000
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"

die() { echo "release: $*" >&2; exit 1; }
usage() { echo "usage: $0 APK [--force] [--dry-run]" >&2; exit 2; }

build_tool() {
  local tool
  tool="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -name "$1" -type f 2>/dev/null | sort -V | tail -n 1)"
  [[ -n "$tool" ]] || die "$1 not found under $ANDROID_HOME/build-tools"
  echo "$tool"
}

APK=""
FORCE=0
DRY_RUN=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --force) FORCE=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage ;;
    -*) die "unknown option $1" ;;
    *) [[ -z "$APK" ]] || usage; APK="$1"; shift ;;
  esac
done
[[ -n "$APK" ]] || usage
[[ -f "$APK" ]] || die "no such APK: $APK"
[[ "$CTID" =~ ^[0-9]+$ ]] || die "LINK_CTID must be a number"
[[ -r "$SIGNER_FILE" ]] || die "no Gateway signer fingerprint at $SIGNER_FILE"
expected="$(tr -d '[:space:]' <"$SIGNER_FILE")"
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] || die "$SIGNER_FILE isn't one lowercase SHA-256 fingerprint"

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
if [[ ! "$code" =~ ^[1-9][0-9]{0,9}$ ]] || (( code > MAX_CODE )); then die "bad versionCode '$code' in $APK"; fi
(( code >= FIRST_UPDATABLE )) || die "versionCode $code doesn't install over Gateway 0.8.0 (8); use $FIRST_UPDATABLE or higher"
# contract.GatewayAppVersion: three numbers of 1-3 digits, an optional suffix of 1-8 a-z/0-9.
[[ "$version" =~ ^[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(-[a-z0-9]{1,8})?$ ]] \
  || die "versionName '$version' isn't a Gateway version such as 0.12.0"
! grep -q '^application-debuggable' <<<"$info" || die "$APK is debuggable; publish a release build"

signer_re='^(V[0-9]+(\.[0-9]+)? (Hybrid [A-Za-z]+ )?)?Signer( #[0-9]+)?( in lineage)?:?( \([^:]*\))?'
"$apksigner" verify --min-sdk-version 34 "$APK" >/dev/null 2>&1 || die "the APK's signature doesn't verify"
certs="$("$apksigner" verify --print-certs "$APK" 2>/dev/null)" || die "apksigner can't print the signer"
signers="$(sed -En "s/${signer_re} certificate SHA-256 digest: //p" <<<"$certs" | sort -u)"
[[ -n "$signers" ]] || die "apksigner printed no signer"
[[ "$signers" == "$expected" ]] \
  || die "$APK isn't signed with the Gateway key alone; Android keeps only a build from the same signer"

sha="$(sha256sum "$APK" | cut -d' ' -f1)"
size="$(stat -c '%s' "$APK")"
(( size <= 200 * 1024 * 1024 )) || die "the APK is larger than 200 MB"

echo "Link Gateway $version (versionCode $code), $size bytes"
echo "SHA-256: $sha"
echo "Signer:  the Gateway key (SHA-256 $expected)"
echo "Target:  container $CTID via $PVE_HOST"

# ---- copy and publish -----------------------------------------------------------------------

stage="gateway-release-$$-$(date +%s)"
host_dir="/tmp/$stage"    # on the Proxmox node
ct_dir="/var/tmp/$stage"  # in the container

publish_args=(app publish --app gateway --apk "$ct_dir/gateway.apk" --version-code "$code" --version-name "$version")
[[ "$FORCE" -eq 0 ]] || publish_args+=(--force)

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo
  echo "Dry run; would run:"
  echo "  ssh $PVE_HOST install -d -m 0700 $host_dir"
  echo "  scp $APK $PVE_HOST:$host_dir/gateway.apk"
  echo "  (on $PVE_HOST) check SHA-256 $sha"
  echo "  (on $PVE_HOST) pct exec $CTID -- link-callsvc app show --app gateway (refuse a link-callsvc without Gateway updates)"
  echo "  (on $PVE_HOST) pct push $CTID $host_dir/gateway.apk $ct_dir/gateway.apk --perms 0600"
  echo "  (on $PVE_HOST) pct exec $CTID -- check SHA-256, then: link-callsvc ${publish_args[*]}"
  echo "  (on $PVE_HOST) remove $host_dir and $ct_dir"
  exit 0
fi

for tool in ssh scp; do command -v "$tool" >/dev/null || die "$tool is needed"; done
# $host_dir is made here on purpose (no spaces or quotes in it).
# shellcheck disable=SC2029
ssh "$PVE_HOST" "install -d -m 0700 '$host_dir'" || die "can't reach $PVE_HOST over ssh"
# shellcheck disable=SC2029
cleanup_host() { ssh "$PVE_HOST" "rm -rf '$host_dir'" >/dev/null 2>&1 || true; }
trap cleanup_host EXIT
scp -q "$APK" "$PVE_HOST:$host_dir/gateway.apk" || die "copying the APK to $PVE_HOST failed"

# The remote half runs on the Proxmox node; its arguments are quoted for the remote shell with
# printf %q.
remote_args=("$CTID" "$host_dir" "$ct_dir" "$sha" "${publish_args[@]}")
# shellcheck disable=SC2029 # the arguments are expanded here on purpose, quoted with %q
ssh "$PVE_HOST" "bash -s -- $(printf '%q ' "${remote_args[@]}")" <<'REMOTE' || die "publishing on container $CTID failed (see above)"
set -euo pipefail
ctid="$1" host_dir="$2" ct_dir="$3" sha="$4"
shift 4
fail() { echo "release (on $(hostname)): $*" >&2; exit 1; }
cleanup() { pct exec "$ctid" -- rm -rf "$ct_dir" >/dev/null 2>&1 || true; }
trap cleanup EXIT

actual="$(sha256sum "$host_dir/gateway.apk" | cut -d' ' -f1)"
[ "$actual" = "$sha" ] || fail "checksum mismatch after copying to the node"
pct exec "$ctid" -- test -x /usr/local/bin/link-callsvc || fail "container $ctid has no /usr/local/bin/link-callsvc"
pct exec "$ctid" -- /usr/local/bin/link-callsvc app show --app gateway >/dev/null 2>&1 \
  || fail "the link-callsvc in container $ctid can't serve Gateway updates yet: update it first"
pct exec "$ctid" -- install -d -m 0700 "$ct_dir"
pct push "$ctid" "$host_dir/gateway.apk" "$ct_dir/gateway.apk" --perms 0600 || fail "pct push of the APK failed"
# pct push can exit 0 when the write inside the container fails: check there.
pct exec "$ctid" -- sh -ceu 'a=$(sha256sum "$1"); [ "${a%% *}" = "$2" ]' sh "$ct_dir/gateway.apk" "$sha" \
  || fail "checksum mismatch inside container $ctid"
pct exec "$ctid" -- /usr/local/bin/link-callsvc "$@"
REMOTE

echo
echo "Published. Gateway finds it within the hour, at its start or when its screen opens, and installs"
echo "it once the phone is unlocked with no call, no text waiting and Gateway's screen closed."
echo "Check: ssh $PVE_HOST pct exec $CTID -- /usr/local/bin/link-callsvc app show --app gateway"
