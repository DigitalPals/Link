#!/usr/bin/env bash
# Install or upgrade link-whatsapp (the standalone whatsmeow WhatsApp bridge)
# inside the Link guest. Run it as root in the container:
#
#   bash install.sh --install /root/<private-staging-dir>/link-whatsapp
#
# with exactly one line on stdin: the primary WhatsApp account's international
# number as digits only, without "+" (for example 31612345678).
#
# What it does, and nothing else:
# - Checks the staged binary (static, CGO-free Go for linux/amd64) and the unit
#   next to this script.
# - Creates the nologin system account link-whatsapp:link-whatsapp once.
# - Creates root-only /etc/link/secrets/whatsapp/service.env (0600) once, with
#   two independent random 32-byte keys and an HMAC-SHA256 of the number.
#   Later runs keep the keys and refuse another number. Without the keys it
#   refuses to touch an existing session database.
# - Creates /var/lib/link-whatsapp (0700 link-whatsapp).
# - Replaces /usr/local/bin/link-whatsapp and
#   /etc/systemd/system/link-whatsapp.service, then runs systemctl daemon-reload.
#
# It never enables, starts or restarts the service, never shows or stores the
# number or a key, takes no secret on the command line and leaves
# /etc/link/secrets (0710 root:asterisk) as it is. Anything unexpected stops it
# before it changes anything.
#
# LINK_WA_TEST_ROOT is for the offline tests only (tests/test_whatsapp_install.py):
# it moves every target path under that directory and needs PATH to be that
# directory's .test-bin, which holds the tests' stand-ins for system tools.

case "$-" in
  *x*|*v*)
    set +xv
    printf '[link-whatsapp-install] ERROR: refusing to run with shell tracing (it would print secrets)\n' >&2
    exit 2
    ;;
esac

set -euo pipefail
umask 077
export LC_ALL=C

NAME="link-whatsapp"
UNIT_NAME="link-whatsapp.service"
REAL_UNIT_PATH="/etc/systemd/system/${UNIT_NAME}"
REAL_STATE_DIR="/var/lib/link-whatsapp"
NOLOGIN="/usr/sbin/nologin"
COMMENT="Link WhatsApp bridge"
MIN_SYSTEM_ID=100
MAX_SYSTEM_ID=999

log() { printf '[link-whatsapp-install] %s\n' "$*"; }
die() { printf '[link-whatsapp-install] ERROR: %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
Usage: bash install.sh --install /root/<private-staging-dir>/link-whatsapp

Installs or upgrades link-whatsapp inside the Link guest. Run as root in the container.
Stage install.sh, link-whatsapp.service and the link-whatsapp binary in one
root-only (0700) directory first.

Standard input: exactly one line, the primary WhatsApp account's international
number as digits only, without "+" (for example 31612345678). It is never
shown or stored; service.env keeps only an HMAC of it, so later upgrades can
refuse another account.

The service is not enabled or started. After review:
  systemctl enable --now link-whatsapp.service
EOF
}

# --- Arguments -----------------------------------------------------------------

STAGED=""
case "$#:${1-}" in
  1:-h|1:--help) usage; exit 0 ;;
  2:--install) STAGED="$2" ;;
  *) usage >&2; exit 2 ;;
esac
[[ "${STAGED}" == /* ]] || die "--install needs the absolute path of the staged binary"

# --- Paths ---------------------------------------------------------------------

ROOT="${LINK_WA_TEST_ROOT:-}"
if [[ -n "${ROOT}" ]]; then
  ROOT="${ROOT%/}"
  [[ "${ROOT}" == /* && -d "${ROOT}" && ! -L "${ROOT}" ]] \
    || die "LINK_WA_TEST_ROOT must be an existing absolute directory"
  [[ "${PATH}" == "${ROOT}/.test-bin" ]] \
    || die "LINK_WA_TEST_ROOT is for the offline tests only (PATH must be ${ROOT}/.test-bin)"
else
  PATH="/usr/sbin:/usr/bin:/sbin:/bin"
  export PATH
fi

script_dir="${BASH_SOURCE[0]}"
if [[ "${script_dir}" == */* ]]; then script_dir="${script_dir%/*}"; else script_dir="."; fi
SCRIPT_DIR="$(cd -P -- "${script_dir:-/}" && pwd -P)"
UNIT_SRC="${SCRIPT_DIR}/${UNIT_NAME}"

LINK_DIR="${ROOT}/etc/link"
SECRETS_DIR="${ROOT}/etc/link/secrets"
WA_SECRETS="${SECRETS_DIR}/whatsapp"
ENV_FILE="${WA_SECRETS}/service.env"
STATE_PARENT="${ROOT}/var/lib"
STATE_DIR="${ROOT}${REAL_STATE_DIR}"
RUN_DIR="${ROOT}/run/link-whatsapp"
BIN_DIR="${ROOT}/usr/local/bin"
BIN="${BIN_DIR}/${NAME}"
UNIT_DIR="${ROOT}/etc/systemd/system"
UNIT_FILE="${ROOT}${REAL_UNIT_PATH}"
OS_RELEASE="${ROOT}/etc/os-release"
# Any of these would load instead of, or on top of, the installed unit.
CONFLICTS=(
  "${ROOT}/etc/systemd/system/${UNIT_NAME}.d"
  "${ROOT}/etc/systemd/system.control/${UNIT_NAME}"
  "${ROOT}/etc/systemd/system.control/${UNIT_NAME}.d"
  "${ROOT}/run/systemd/system/${UNIT_NAME}"
  "${ROOT}/run/systemd/system/${UNIT_NAME}.d"
  "${ROOT}/run/systemd/system.control/${UNIT_NAME}"
  "${ROOT}/run/systemd/system.control/${UNIT_NAME}.d"
  "${ROOT}/run/systemd/transient/${UNIT_NAME}"
  "${ROOT}/usr/local/lib/systemd/system/${UNIT_NAME}"
  "${ROOT}/usr/local/lib/systemd/system/${UNIT_NAME}.d"
  "${ROOT}/usr/lib/systemd/system/${UNIT_NAME}"
  "${ROOT}/usr/lib/systemd/system/${UNIT_NAME}.d"
)

# Secret material lives only in these shell variables, never in arguments,
# the environment of other programs, output or temporary names.
DIGITS=""
KEY_HEX=""
ID_KEY_HEX=""
ID_MAC_HEX=""
TMP_FILES=()

cleanup() {
  local f
  for f in "${TMP_FILES[@]}"; do
    [[ -z "${f}" ]] || rm -f -- "${f}"
  done
  DIGITS="" KEY_HEX="" ID_KEY_HEX="" ID_MAC_HEX=""
}
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

# --- Helpers -------------------------------------------------------------------

# meta PATH: sets M_TYPE M_UID M_GID M_MODE M_LINKS without following symlinks.
# Returns 1 when nothing (not even a dangling symlink) is there.
meta() {
  local out
  [[ -e "$1" || -L "$1" ]] || return 1
  out="$(stat -c '%F|%u|%g|%a|%h' -- "$1")" || die "cannot read the metadata of $1"
  IFS='|' read -r M_TYPE M_UID M_GID M_MODE M_LINKS <<<"${out}"
  [[ "${M_UID}" =~ ^[0-9]+$ && "${M_GID}" =~ ^[0-9]+$ && "${M_MODE}" =~ ^[0-7]+$ && "${M_LINKS}" =~ ^[0-9]+$ ]] \
    || die "unexpected metadata for $1"
}

# need_dir PATH UID GID MODE: an existing real directory with exactly that owner and mode.
need_dir() {
  meta "$1" || die "$1 is missing"
  [[ "${M_TYPE}" == directory ]] || die "$1 is not a directory (${M_TYPE}); refusing"
  [[ "${M_UID}:${M_GID}" == "$2:$3" ]] || die "$1 must be owned by $2:$3 (it is ${M_UID}:${M_GID}); refusing"
  [[ "${M_MODE}" == "$4" ]] || die "$1 must have mode $4 (it has ${M_MODE}); refusing"
}

# need_root_dir PATH: a real root-owned directory that only root can write.
need_root_dir() {
  meta "$1" || die "$1 is missing"
  [[ "${M_TYPE}" == directory ]] || die "$1 is not a directory (${M_TYPE}); refusing"
  [[ "${M_UID}" == 0 ]] || die "$1 must be owned by root (it is ${M_UID}); refusing"
  (( (8#${M_MODE} & 8#022) == 0 )) || die "$1 is group- or world-writable; refusing"
}

# check_target PATH: absent, or a single-link root:root regular file only root can write.
check_target() {
  meta "$1" || return 0
  [[ "${M_TYPE}" == "regular file" || "${M_TYPE}" == "regular empty file" ]] \
    || die "$1 exists and is not a regular file (${M_TYPE}); refusing"
  [[ "${M_UID}:${M_GID}" == 0:0 ]] || die "$1 must be owned by 0:0 (it is ${M_UID}:${M_GID}); refusing"
  [[ "${M_LINKS}" == 1 ]] || die "$1 has ${M_LINKS} hard links; refusing"
  (( (8#${M_MODE} & 8#7022) == 0 )) || die "$1 has unsafe mode ${M_MODE}; refusing"
}

# entries DIR: sets ENTRIES to every name in DIR, hidden ones included.
entries() {
  local -a found
  shopt -s nullglob dotglob
  found=("$1"/*)
  shopt -u nullglob dotglob
  ENTRIES=("${found[@]}")
}

# sha256_of FILE: sets SHA to the file's SHA-256 (the file is read on stdin).
sha256_of() {
  local out
  out="$(sha256sum <"$1")" || die "cannot hash $1"
  SHA="${out%% *}"
  [[ "${SHA}" =~ ^[0-9a-f]{64}$ ]] || die "cannot hash $1"
}

# read_le FILE OFFSET SIZE: sets LE to the little-endian unsigned integer there.
read_le() {
  local out
  out="$(od -An -t "u$3" -j "$2" -N "$3" --endian=little -- "$1" 2>/dev/null)" \
    || die "$1 is not a complete ELF file; refusing"
  LE="${out//[[:space:]]/}"
  [[ "${LE}" =~ ^[0-9]+$ ]] || die "$1 is not a complete ELF file; refusing"
}

# random_key: sets REPLY to 32 bytes from /dev/urandom as 64 lowercase hex digits.
random_key() {
  local out
  [[ -c /dev/urandom ]] || die "/dev/urandom is missing"
  out="$(od -An -v -t x1 -N 32 /dev/urandom)" || die "cannot read /dev/urandom"
  REPLY="${out//[[:space:]]/}"
  [[ "${REPLY}" =~ ^[0-9a-f]{64}$ ]] || die "cannot read 32 random bytes"
}

# hmac_sha256 KEY_HEX MESSAGE: sets HMAC_HEX to HMAC-SHA256(key bytes, message)
# (RFC 2104). Keys and data only pass through shell builtins and sha256sum's
# stdin, so they never show up in a process's arguments.
hmac_sha256() {
  local key="$1" msg="$2" i b ipad="" opad="" inner="" inner_bin="" out
  [[ "${key}" =~ ^[0-9a-f]{64}$ ]] || die "internal error: bad HMAC key"
  for ((i = 0; i < 64; i++)); do
    if ((i < 32)); then b=$((16#${key:i*2:2})); else b=0; fi
    printf -v ipad '%s\\x%02x' "${ipad}" $((b ^ 0x36))
    printf -v opad '%s\\x%02x' "${opad}" $((b ^ 0x5c))
  done
  out="$({ printf '%b' "${ipad}"; printf '%s' "${msg}"; } | sha256sum)" || die "sha256sum failed"
  inner="${out%% *}"
  [[ "${inner}" =~ ^[0-9a-f]{64}$ ]] || die "sha256sum failed"
  for ((i = 0; i < 64; i += 2)); do inner_bin+="\\x${inner:i:2}"; done
  out="$({ printf '%b' "${opad}"; printf '%b' "${inner_bin}"; } | sha256sum)" || die "sha256sum failed"
  HMAC_HEX="${out%% *}"
  [[ "${HMAC_HEX}" =~ ^[0-9a-f]{64}$ ]] || die "sha256sum failed"
}

# --- Checks (nothing changes until all of them pass) ------------------------------

[[ "$(id -u)" == 0 ]] || die "run as root inside the Link guest"

virt="$(systemd-detect-virt --container 2>/dev/null || true)"
[[ "${virt}" == lxc ]] || die "this is not an LXC container (${virt:-none}); run it inside the Link guest, not on the host"

os_id="" os_version=""
if [[ -f "${OS_RELEASE}" ]]; then
  while IFS= read -r line || [[ -n "${line}" ]]; do
    case "${line}" in
      ID=*) os_id="${line#ID=}" ;;
      VERSION_ID=*) os_version="${line#VERSION_ID=}" ;;
    esac
  done <"${OS_RELEASE}"
fi
os_id="${os_id//\"/}" os_version="${os_version//\"/}"
[[ "${os_id}" == debian && "${os_version}" == 13 ]] || die "the Link guest runs Debian 13 (found ${os_id:-?} ${os_version:-?}); refusing"

asterisk_group="$(getent group asterisk)" || die "group asterisk is missing; this is not the Link container"
IFS=: read -r _ _ ASTERISK_GID _ <<<"${asterisk_group}"
[[ "${ASTERISK_GID}" =~ ^[0-9]+$ ]] || die "cannot read the asterisk group"

# The Link secrets tree must already be there, exactly as bootstrap made it.
need_root_dir "${LINK_DIR}"
need_dir "${SECRETS_DIR}" 0 "${ASTERISK_GID}" 710

# Staged files: root-only and exactly what was built.
STAGE_DIR="${STAGED%/*}"
[[ -n "${STAGE_DIR}" ]] || die "stage the binary in a private directory, not in /"
meta "${STAGE_DIR}" || die "${STAGE_DIR} is missing"
[[ "${M_TYPE}" == directory && "${M_UID}" == 0 ]] || die "${STAGE_DIR} must be a directory owned by root; refusing"
(( (8#${M_MODE} & 8#077) == 0 )) || die "${STAGE_DIR} must be private to root (mode 0700, it has ${M_MODE}); refusing"
meta "${STAGED}" || die "${STAGED} is missing"
[[ "${M_TYPE}" == "regular file" ]] || die "${STAGED} is not a regular file (${M_TYPE}); refusing"
[[ "${M_UID}" == 0 && "${M_LINKS}" == 1 ]] || die "${STAGED} must be root's own single-link file; refusing"
(( (8#${M_MODE} & 8#7022) == 0 )) || die "${STAGED} has unsafe mode ${M_MODE}; refusing"

meta "${UNIT_SRC}" || die "${UNIT_SRC} is missing (stage it next to install.sh)"
[[ "${M_TYPE}" == "regular file" && "${M_UID}" == 0 ]] || die "${UNIT_SRC} must be a regular file owned by root; refusing"
(( (8#${M_MODE} & 8#7022) == 0 )) || die "${UNIT_SRC} has unsafe mode ${M_MODE}; refusing"
for want in "ExecStart=/usr/local/bin/${NAME} serve" "User=${NAME}" "Group=${NAME}" \
  "EnvironmentFile=/etc/link/secrets/whatsapp/service.env"; do
  grep -Fqx -e "${want}" -- "${UNIT_SRC}" || die "${UNIT_SRC} is not the link-whatsapp unit; refusing"
done

# The binary: a static (no ELF interpreter) CGO-free Go program for linux/amd64.
magic="$(od -An -t x1 -N 4 -- "${STAGED}")" || die "cannot read ${STAGED}"
[[ "${magic//[[:space:]]/}" == 7f454c46 ]] || die "${STAGED} is not an ELF binary; refusing"
read_le "${STAGED}" 4 1; [[ "${LE}" == 2 ]] || die "${STAGED} is not a 64-bit ELF; refusing"
read_le "${STAGED}" 5 1; [[ "${LE}" == 1 ]] || die "${STAGED} is not little-endian; refusing"
read_le "${STAGED}" 16 2; [[ "${LE}" == 2 || "${LE}" == 3 ]] || die "${STAGED} is not an executable; refusing"
read_le "${STAGED}" 18 2; [[ "${LE}" == 62 ]] || die "${STAGED} is not built for x86-64; refusing"
read_le "${STAGED}" 32 8; phoff="${LE}"
read_le "${STAGED}" 54 2; [[ "${LE}" == 56 ]] || die "${STAGED} has malformed program headers; refusing"
read_le "${STAGED}" 56 2; phnum="${LE}"
(( phnum >= 1 && phnum <= 64 && phoff >= 64 && phoff < 1048576 )) || die "${STAGED} has malformed program headers; refusing"
for ((i = 0; i < phnum; i++)); do
  read_le "${STAGED}" $((phoff + i * 56)) 4
  [[ "${LE}" != 3 ]] || die "${STAGED} is dynamically linked (it names an ELF interpreter); build it with CGO_ENABLED=0"
done
grep -aqF -- $'\xff Go buildinf:' "${STAGED}" || die "${STAGED} is not a Go binary with build information; refusing"
grep -aqF -- $'build\tCGO_ENABLED=0' "${STAGED}" || die "${STAGED} was not built with CGO_ENABLED=0; refusing"
grep -aqF -- $'build\tGOOS=linux' "${STAGED}" || die "${STAGED} was not built for GOOS=linux; refusing"
grep -aqF -- $'build\tGOARCH=amd64' "${STAGED}" || die "${STAGED} was not built for GOARCH=amd64; refusing"
sha256_of "${STAGED}"; STAGED_SHA="${SHA}"
sha256_of "${UNIT_SRC}"; UNIT_SHA="${SHA}"

# The account: both user and group, or neither.
HAVE_USER=0
if user_line="$(getent passwd "${NAME}")"; then
  HAVE_USER=1
else
  rc=$?
  [[ "${rc}" == 2 ]] || die "cannot look up user ${NAME} (getent exit ${rc})"
fi
if group_line="$(getent group "${NAME}")"; then
  HAVE_GROUP=1
else
  rc=$?
  [[ "${rc}" == 2 ]] || die "cannot look up group ${NAME} (getent exit ${rc})"
  HAVE_GROUP=0
fi
[[ "${HAVE_USER}" == "${HAVE_GROUP}" ]] \
  || die "user and group ${NAME} must both exist or both be absent; refusing"

WA_UID="" WA_GID=""
# check_account: link-whatsapp is a nologin system user whose only group is its
# own, and no other account shares its uid, gid or group.
check_account() {
  local name uid gid home shell gname ggid members all_users all_groups
  user_line="$(getent passwd "${NAME}")" || die "user ${NAME} is missing"
  group_line="$(getent group "${NAME}")" || die "group ${NAME} is missing"
  IFS=: read -r _ _ uid gid _ home shell <<<"${user_line}"
  IFS=: read -r _ _ ggid members <<<"${group_line}"
  [[ "${uid}" =~ ^[0-9]+$ && "${gid}" =~ ^[0-9]+$ && "${ggid}" =~ ^[0-9]+$ ]] || die "cannot read account ${NAME}"
  (( uid >= MIN_SYSTEM_ID && uid <= MAX_SYSTEM_ID )) || die "user ${NAME} is not a system account (uid ${uid}); refusing"
  (( ggid >= MIN_SYSTEM_ID && ggid <= MAX_SYSTEM_ID )) || die "group ${NAME} is not a system group (gid ${ggid}); refusing"
  [[ "${gid}" == "${ggid}" ]] || die "user ${NAME}'s primary group is not ${NAME}; refusing"
  [[ "${home}" == "${REAL_STATE_DIR}" ]] || die "user ${NAME}'s home is ${home}, not ${REAL_STATE_DIR}; refusing"
  [[ "${shell}" == "${NOLOGIN}" ]] || die "user ${NAME} can log in (shell ${shell}); refusing"
  [[ -z "${members}" ]] || die "group ${NAME} has members; refusing"
  WA_UID="${uid}" WA_GID="${gid}"
  all_users="$(getent passwd)" || die "cannot list users"
  all_groups="$(getent group)" || die "cannot list groups"
  while IFS=: read -r name _ uid gid _; do
    [[ "${name}" != "${NAME}" ]] || continue
    [[ "${uid}" != "${WA_UID}" ]] || die "user ${name} shares uid ${WA_UID} with ${NAME}; refusing"
    [[ "${gid}" != "${WA_GID}" ]] || die "user ${name} also has group ${NAME} as its primary group; refusing"
  done <<<"${all_users}"
  while IFS=: read -r gname _ ggid members; do
    [[ "${gname}" != "${NAME}" ]] || continue
    [[ "${ggid}" != "${WA_GID}" ]] || die "group ${gname} shares gid ${WA_GID} with ${NAME}; refusing"
    [[ ",${members}," != *",${NAME},"* ]] || die "user ${NAME} is also in group ${gname}; refusing"
  done <<<"${all_groups}"
}
[[ "${HAVE_USER}" == 0 ]] || check_account

# Secrets: our own root-only directory and key file, nothing else in it.
HAVE_ENV=0
parse_env() {
  local line n=0 seen=" "
  KEY_HEX="" ID_KEY_HEX="" ID_MAC_HEX=""
  while IFS= read -r line || [[ -n "${line}" ]]; do
    n=$((n + 1))
    (( n <= 3 )) || die "${ENV_FILE} has more than three lines; refusing (not printing it)"
    [[ "${line}" =~ ^(LINK_WA_KEY_HEX|LINK_WA_ID_KEY_HEX|LINK_WA_ID_MAC_HEX)=([0-9a-f]{64})$ ]] \
      || die "${ENV_FILE} line ${n} is not NAME=<64 lowercase hex digits>; refusing (not printing it)"
    [[ "${seen}" != *" ${BASH_REMATCH[1]} "* ]] || die "${ENV_FILE} sets ${BASH_REMATCH[1]} twice; refusing"
    seen+="${BASH_REMATCH[1]} "
    case "${BASH_REMATCH[1]}" in
      LINK_WA_KEY_HEX) KEY_HEX="${BASH_REMATCH[2]}" ;;
      LINK_WA_ID_KEY_HEX) ID_KEY_HEX="${BASH_REMATCH[2]}" ;;
      LINK_WA_ID_MAC_HEX) ID_MAC_HEX="${BASH_REMATCH[2]}" ;;
    esac
  done <"${ENV_FILE}"
  BASH_REMATCH=()
  [[ -n "${KEY_HEX}" && -n "${ID_KEY_HEX}" && -n "${ID_MAC_HEX}" ]] \
    || die "${ENV_FILE} must set LINK_WA_KEY_HEX, LINK_WA_ID_KEY_HEX and LINK_WA_ID_MAC_HEX; refusing"
  [[ "${KEY_HEX}" != "${ID_KEY_HEX}" ]] || die "${ENV_FILE} uses one key twice; refusing"
}
check_env_file() {
  meta "${ENV_FILE}" || die "${ENV_FILE} is missing"
  [[ "${M_TYPE}" == "regular file" ]] || die "${ENV_FILE} is not a regular file (${M_TYPE}); refusing"
  [[ "${M_UID}:${M_GID}" == 0:0 && "${M_MODE}" == 600 && "${M_LINKS}" == 1 ]] \
    || die "${ENV_FILE} must be a single-link 0600 root:root file (it is ${M_UID}:${M_GID} ${M_MODE}, ${M_LINKS} links); refusing"
  parse_env
}
if meta "${WA_SECRETS}"; then
  need_dir "${WA_SECRETS}" 0 0 700
  entries "${WA_SECRETS}"
  for e in "${ENTRIES[@]}"; do
    [[ "${e}" == "${ENV_FILE}" ]] || die "${WA_SECRETS} holds an unexpected entry ${e##*/}; refusing"
  done
  if meta "${ENV_FILE}"; then
    HAVE_ENV=1
    check_env_file
  fi
fi

# State: the session database directory.
need_root_dir "${STATE_PARENT}"
HAVE_STATE=0 HAVE_DB=0
if meta "${STATE_DIR}"; then
  HAVE_STATE=1
  [[ "${HAVE_USER}" == 1 ]] || die "${STATE_DIR} exists but user ${NAME} does not; refusing"
  need_dir "${STATE_DIR}" "${WA_UID}" "${WA_GID}" 700
  entries "${STATE_DIR}"
  (( ${#ENTRIES[@]} == 0 )) || HAVE_DB=1
fi
if [[ "${HAVE_ENV}" == 0 && "${HAVE_DB}" == 1 ]]; then
  die "${STATE_DIR} holds a session database but ${ENV_FILE} with its keys is missing; refusing (new keys could not open it)"
fi

# Targets and anything that would shadow or extend the unit.
need_root_dir "${BIN_DIR}"
need_root_dir "${UNIT_DIR}"
check_target "${BIN}"
check_target "${UNIT_FILE}"
for p in "${CONFLICTS[@]}"; do
  [[ ! -e "${p}" && ! -L "${p}" ]] || die "${p} exists and would change link-whatsapp.service; refusing"
done
[[ ! -e "${RUN_DIR}" && ! -L "${RUN_DIR}" ]] || die "${RUN_DIR} exists while the service is not running; refusing"

# systemd's view: stopped, not masked, nothing else loaded under this name.
systemd_state() {
  local out line
  SD_LOAD="" SD_ACTIVE="" SD_FRAGMENT="" SD_DROPINS=""
  out="$(systemctl show --property=LoadState,ActiveState,FragmentPath,DropInPaths "${UNIT_NAME}")" \
    || die "systemctl show ${UNIT_NAME} failed"
  while IFS= read -r line; do
    case "${line}" in
      LoadState=*) SD_LOAD="${line#*=}" ;;
      ActiveState=*) SD_ACTIVE="${line#*=}" ;;
      FragmentPath=*) SD_FRAGMENT="${line#*=}" ;;
      DropInPaths=*) SD_DROPINS="${line#*=}" ;;
    esac
  done <<<"${out}"
  case "${SD_ACTIVE}" in
    inactive|failed) ;;
    *) die "${UNIT_NAME} is ${SD_ACTIVE:-in an unknown state}; stop it first (systemctl stop ${UNIT_NAME})" ;;
  esac
  local d dropins=()
  read -r -a dropins <<<"${SD_DROPINS}"
  for d in "${dropins[@]}"; do
    case "${d}" in
      /usr/lib/systemd/system/service.d/*|/lib/systemd/system/service.d/*) ;;
      *) die "drop-in ${d} would change ${UNIT_NAME}; refusing" ;;
    esac
  done
}
systemd_state
case "${SD_LOAD}" in
  not-found|loaded|bad-setting|error) ;;
  *) die "${UNIT_NAME} is ${SD_LOAD:-in an unknown load state}; refusing" ;;
esac
[[ -z "${SD_FRAGMENT}" || "${SD_FRAGMENT}" == "${REAL_UNIT_PATH}" ]] \
  || die "systemd loads ${UNIT_NAME} from ${SD_FRAGMENT}; refusing"

# --- The account number ------------------------------------------------------------

read_number() {
  local line="" extra=""
  if [[ -t 0 ]]; then
    printf 'Primary WhatsApp number, digits only without + (not shown): ' >&2
    IFS= read -rs line || [[ -n "${line}" ]] || { printf '\n' >&2; die "no number given"; }
    printf '\n' >&2
  else
    IFS= read -r line || [[ -n "${line}" ]] || die "expected one line with the number on stdin"
    if IFS= read -r extra || [[ -n "${extra}" ]]; then
      line="" extra=""
      die "stdin must hold exactly one line"
    fi
  fi
  if [[ "${line}" == +* ]]; then
    line=""
    die "leave out the + (international digits only, for example 31612345678)"
  fi
  if [[ ! "${line}" =~ ^[1-9][0-9]{6,14}$ ]]; then
    line=""
    die "the number must be 7 to 15 digits, country code first, no + or spaces"
  fi
  DIGITS="${line}"
  line=""
}
read_number

if [[ "${HAVE_ENV}" == 1 ]]; then
  hmac_sha256 "${ID_KEY_HEX}" "${DIGITS}"
  DIGITS=""
  [[ "${HMAC_HEX}" == "${ID_MAC_HEX}" ]] \
    || { HMAC_HEX=""; die "that number is not the account in ${ENV_FILE}; refusing (keys and session kept)"; }
  HMAC_HEX=""
  KEYS_NOTE="kept the existing keys (the number matches the stored account check)"
else
  random_key; KEY_HEX="${REPLY}"
  random_key; ID_KEY_HEX="${REPLY}"
  REPLY=""
  [[ "${KEY_HEX}" != "${ID_KEY_HEX}" ]] || die "the random keys are equal; refusing"
  hmac_sha256 "${ID_KEY_HEX}" "${DIGITS}"
  DIGITS=""
  ID_MAC_HEX="${HMAC_HEX}"
  HMAC_HEX=""
  KEYS_NOTE="created new keys and the account check (the number itself is not stored)"
fi

# --- Changes -------------------------------------------------------------------

if [[ "${HAVE_USER}" == 0 ]]; then
  log "Creating system account ${NAME} (nologin, no home created)"
  useradd --system --user-group --home-dir "${REAL_STATE_DIR}" --no-create-home \
    --shell "${NOLOGIN}" --comment "${COMMENT}" "${NAME}" || die "useradd ${NAME} failed"
  check_account
fi

if ! meta "${WA_SECRETS}"; then
  mkdir -m 0700 -- "${WA_SECRETS}"
  need_dir "${WA_SECRETS}" 0 0 700
fi

if [[ "${HAVE_ENV}" == 0 ]]; then
  log "Writing root-only ${ENV_FILE} (0600)"
  tmp="$(mktemp -- "${WA_SECRETS}/.service.env.XXXXXXXXXX")"
  TMP_FILES+=("${tmp}")
  printf 'LINK_WA_KEY_HEX=%s\nLINK_WA_ID_KEY_HEX=%s\nLINK_WA_ID_MAC_HEX=%s\n' \
    "${KEY_HEX}" "${ID_KEY_HEX}" "${ID_MAC_HEX}" >"${tmp}"
  chmod -- 0600 "${tmp}"
  sync -- "${tmp}"
  # A hard link never replaces a file that appeared in the meantime.
  ln -T -- "${tmp}" "${ENV_FILE}" || die "${ENV_FILE} appeared during the install; refusing"
  rm -f -- "${tmp}"
  sync -- "${WA_SECRETS}"
  written_key="${KEY_HEX}" written_id_key="${ID_KEY_HEX}" written_mac="${ID_MAC_HEX}"
  check_env_file
  [[ "${KEY_HEX}" == "${written_key}" && "${ID_KEY_HEX}" == "${written_id_key}" && "${ID_MAC_HEX}" == "${written_mac}" ]] \
    || die "${ENV_FILE} does not read back as written"
  written_key="" written_id_key="" written_mac=""
fi
KEY_HEX="" ID_KEY_HEX="" ID_MAC_HEX=""

if [[ "${HAVE_STATE}" == 0 ]]; then
  log "Creating ${STATE_DIR} (0700 ${NAME})"
  mkdir -m 0700 -- "${STATE_DIR}"
  chown -- "${WA_UID}:${WA_GID}" "${STATE_DIR}"
  need_dir "${STATE_DIR}" "${WA_UID}" "${WA_GID}" 700
fi

# install_file SOURCE TARGET MODE SHA: copy next to TARGET, check, then rename over it.
install_file() {
  local tmp
  tmp="$(mktemp -- "${2%/*}/.${2##*/}.XXXXXXXXXX")"
  TMP_FILES+=("${tmp}")
  cat -- "$1" >"${tmp}"
  chmod -- "$3" "${tmp}"
  sha256_of "${tmp}"
  [[ "${SHA}" == "$4" ]] || die "$1 changed while it was being installed; refusing"
  sync -- "${tmp}"
  mv -fT -- "${tmp}" "$2"
  check_target "$2"
}

log "Installing ${BIN} (sha256 ${STAGED_SHA})"
install_file "${STAGED}" "${BIN}" 0755 "${STAGED_SHA}"
log "Installing ${UNIT_FILE}"
install_file "${UNIT_SRC}" "${UNIT_FILE}" 0644 "${UNIT_SHA}"

log "Reloading systemd"
systemctl daemon-reload || die "systemctl daemon-reload failed"
systemd_state
[[ "${SD_LOAD}" == loaded && "${SD_FRAGMENT}" == "${REAL_UNIT_PATH}" ]] \
  || die "after the reload systemd shows ${UNIT_NAME} as ${SD_LOAD:-?} from ${SD_FRAGMENT:-nowhere}; not starting it"

log "Keys: ${KEYS_NOTE}"
if [[ "${HAVE_DB}" == 1 ]]; then log "Kept the existing session database in ${STATE_DIR}"; fi
log "Done. ${UNIT_NAME} was not enabled or started. After review run:"
log "  systemctl enable --now ${UNIT_NAME}"
