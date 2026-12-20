#!/usr/bin/env bash
# Configure or rotate local loopback-only ARI credentials shared between Asterisk
# (/etc/link/secrets/asterisk/ari_users.conf, 0640 root:asterisk) and link-callsvc
# (/etc/link/secrets/callsvc/ari.json, 0600 root:root).
#
# Never prints secrets to stdout/stderr or accepts passwords via command-line arguments.

set -euo pipefail

ARI_USER="link-callsvc"
ARI_URL="http://127.0.0.1:8088"
ARI_USERS_CONF="/etc/link/secrets/asterisk/ari_users.conf"
CALLSVC_ARI_JSON="/etc/link/secrets/callsvc/ari.json"
PASSWORD_FILE=""
NO_RELOAD=0

usage() {
  cat <<'EOF'
Usage: configure-callsvc-ari.sh [options]

Generate (or rotate from a file) the loopback-only ARI credentials for link-callsvc.

Options:
  --username <name>          ARI username (default: link-callsvc)
  --ari-users-conf <path>    Asterisk ARI users include (default: /etc/link/secrets/asterisk/ari_users.conf)
  --callsvc-ari-json <path>  link-callsvc ARI JSON file (default: /etc/link/secrets/callsvc/ari.json)
  --password-file <path>     Optional 0600/0400 file or '-' for stdin (default: generate random)
  --no-reload                Do not reload Asterisk ARI or restart link-callsvc
  -h, --help                 Show this help
EOF
}

die() {
  printf '[link-callsvc-ari] ERROR: %s\n' "$*" >&2
  exit 1
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --username) ARI_USER="$2"; shift 2 ;;
    --ari-users-conf) ARI_USERS_CONF="$2"; shift 2 ;;
    --callsvc-ari-json) CALLSVC_ARI_JSON="$2"; shift 2 ;;
    --password-file) PASSWORD_FILE="$2"; shift 2 ;;
    --no-reload) NO_RELOAD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

[[ "${ARI_USER}" =~ ^[A-Za-z0-9._-]+$ ]] || die "Invalid ARI username: ${ARI_USER}"

umask 077

ari_pw=""
if [[ -n "${PASSWORD_FILE}" ]]; then
  if [[ "${PASSWORD_FILE}" == "-" ]]; then
    IFS= read -r ari_pw || true
    ari_pw="${ari_pw%$'\r'}"
  else
    [[ -f "${PASSWORD_FILE}" ]] || die "Password file not found: ${PASSWORD_FILE}"
    perms="$(stat -c '%a' "${PASSWORD_FILE}")"
    [[ "${perms}" == "600" || "${perms}" == "400" ]] \
      || die "Password file ${PASSWORD_FILE} has unsafe permissions (${perms}); require 0600 or 0400"
    IFS= read -r ari_pw <"${PASSWORD_FILE}" || true
    ari_pw="${ari_pw%$'\r'}"
  fi
else
  ari_pw="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
fi
[[ -n "${ari_pw}" && "${#ari_pw}" -ge 16 ]] || die "ARI password must be at least 16 characters"
if [[ "${ari_pw}" =~ [[:space:]\;] ]]; then
  die "ARI password must not contain whitespace or ';' characters"
fi

ast_dir="$(dirname "${ARI_USERS_CONF}")"
svc_dir="$(dirname "${CALLSVC_ARI_JSON}")"
mkdir -p "${ast_dir}" "${svc_dir}"

tmp_ast="$(mktemp "${ast_dir}/.ari_users.conf.XXXXXX")"
tmp_svc="$(mktemp "${svc_dir}/.ari.json.XXXXXX")"
cleanup() {
  rm -f "${tmp_ast:-}" "${tmp_svc:-}"
}
trap cleanup EXIT

cat >"${tmp_ast}" <<EOF
; Managed outside git in ${ARI_USERS_CONF} (root:asterisk 0640).
; Loopback-only ARI user for link-callsvc.
[${ARI_USER}]
type=user
read_only=no
password=${ari_pw}
EOF

printf '%s' "${ari_pw}" | python3 -c '
import json, sys
url, user, dest = sys.argv[1], sys.argv[2], sys.argv[3]
pw = sys.stdin.read()
with open(dest, "w", encoding="utf-8") as f:
    json.dump({"url": url, "username": user, "password": pw}, f, indent=2)
    f.write("\n")
' "${ARI_URL}" "${ARI_USER}" "${tmp_svc}"
unset ari_pw

chmod 0640 "${tmp_ast}"
if [[ "$(id -u)" -eq 0 ]] && getent group asterisk >/dev/null 2>&1; then
  chown root:asterisk "${tmp_ast}"
fi
chmod 0600 "${tmp_svc}"
if [[ "$(id -u)" -eq 0 ]]; then
  chown root:root "${tmp_svc}"
fi

mv -f "${tmp_ast}" "${ARI_USERS_CONF}"
mv -f "${tmp_svc}" "${CALLSVC_ARI_JSON}"
trap - EXIT

printf '[link-callsvc-ari] Wrote ARI credentials for %s to %s (0640) and %s (0600)\n' \
  "${ARI_USER}" "${ARI_USERS_CONF}" "${CALLSVC_ARI_JSON}"

if [[ "${NO_RELOAD}" -eq 0 ]]; then
  if command -v asterisk >/dev/null 2>&1 && asterisk -rx "core show uptime" >/dev/null 2>&1; then
    asterisk -rx "module reload res_ari.so" >/dev/null
    printf '[link-callsvc-ari] Reloaded Asterisk res_ari.so\n'
  fi
  if [[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet link-callsvc.service 2>/dev/null; then
    systemctl restart link-callsvc.service
    printf '[link-callsvc-ari] Restarted link-callsvc.service\n'
  fi
fi
