#!/usr/bin/env bash
# Verify the Link Asterisk (PJSIP) + Pixel Gateway LXC container from inside the container.
#
# Checks:
# 1. Debian 13 (trixie) OS release
# 2. Unprivileged LXC user namespace mapping (/proc/self/uid_map)
# 3. Root-only secret file permissions outside the repo (/etc/link/secrets) & Gateway TLS files
# 4. Canonical Pixel-only Asterisk config (ARI loopback-only, chan_sip disabled, LAN+Tailscale ACL, SDES-SRTP)
# 5. Supported Asterisk LTS runtime (PJSIP transports, SRTP/header modules, ARI on 127.0.0.1:8088, Pixel dialplan)
# 6. Fixed 10.42.0.x LAN IPv4 (with address exclusions), direct L2 LAN route, and RTP UDP (10000-10199) bindability
# 7. Real Pixel readiness: transport (:5061 TLS + :9443 HTTPS), pairing, report freshness, fresh TLS contact, calls, SMS
#    (cleanly distinguishes intentionally disabled routes from broken ones)

set -euo pipefail

EXPECTED_IP=""
PIXEL_IP=""
HOME_LAN=""
ROUTER=""
PORTABLE=0
BIND_PATTERN='10\.42\.[01]\.[0-9]+'
SECRETS_ROOT="/etc/link/secrets"
ASTERISK_ETC="/etc/asterisk"
SKIP_UIDMAP_CHECK=0
SKIP_NETWORK_CHECK=0
SKIP_ASTERISK_RUNTIME=0
SKIP_PIXEL_CHECK=0
FORCE_PIXEL_CHECK=0
ALLOW_UNPAIRED=0
ALLOW_NON_DEBIAN_13=0
SKIP_OWNER_CHECK=0
OUTPUT_FORMAT="text"

FAILURES=0

usage() {
  cat <<'EOF'
Usage: verify-container.sh [options]

Options:
  --expected-ip <ip>         Require this exact container IPv4 address
  --home-lan <cidr>          Self-hosted LAN (requires --router, --expected-ip and --pixel-ip)
  --router <ip>              Default router on that LAN
  --pixel-ip <ip>            Expected reserved Pixel LAN IPv4 address (optional; inferred from live config when omitted)
  --secrets-root <path>      Root-only secrets directory (default: /etc/link/secrets)
  --asterisk-etc <path>      Asterisk config directory (default: /etc/asterisk)
  --skip-uidmap-check        Skip unprivileged LXC uid_map check (for non-LXC container tests)
  --skip-network-check       Skip live LAN/RTP network checks and live Pixel checks (for offline CI tests)
  --skip-asterisk-runtime    Skip live asterisk -rx / socket checks (for config-only tests)
  --skip-pixel-check         Skip live Pixel Gateway readiness checks (e.g. before link-callsvc is installed)
  --check-pixel              Run Pixel readiness checks even when --skip-network-check is set (testing)
  --allow-unpaired           Treat an unpaired Pixel (state=empty/invited/claimed) as passing (clean install pre-pairing)
  --allow-non-debian-13      Skip Debian 13 OS check (testing only)
  --skip-owner-check         Skip root/asterisk UID/GID ownership checks while still enforcing permission bits (testing only)
  --format <text|json>       Output format (default: text)
  -h, --help                 Show this help
EOF
}

pass() {
  if [[ "${OUTPUT_FORMAT}" == "text" ]]; then
    printf '[PASS] %s\n' "$*"
  fi
}

fail() {
  FAILURES=$((FAILURES + 1))
  if [[ "${OUTPUT_FORMAT}" == "text" ]]; then
    printf '[FAIL] %s\n' "$*" >&2
  fi
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --expected-ip) EXPECTED_IP="$2"; shift 2 ;;
      --home-lan) HOME_LAN="${2:?missing home LAN}"; shift 2 ;;
      --router) ROUTER="${2:?missing router}"; shift 2 ;;
      --pixel-ip) PIXEL_IP="$2"; shift 2 ;;
      --secrets-root) SECRETS_ROOT="$2"; shift 2 ;;
      --asterisk-etc) ASTERISK_ETC="$2"; shift 2 ;;
      --skip-uidmap-check) SKIP_UIDMAP_CHECK=1; shift ;;
      --skip-network-check) SKIP_NETWORK_CHECK=1; shift ;;
      --skip-asterisk-runtime) SKIP_ASTERISK_RUNTIME=1; shift ;;
      --skip-pixel-check) SKIP_PIXEL_CHECK=1; shift ;;
      --check-pixel) FORCE_PIXEL_CHECK=1; shift ;;
      --allow-unpaired) ALLOW_UNPAIRED=1; shift ;;
      --allow-non-debian-13) ALLOW_NON_DEBIAN_13=1; shift ;;
      --skip-owner-check) SKIP_OWNER_CHECK=1; shift ;;
      --format) OUTPUT_FORMAT="$2"; shift 2 ;;
      -h|--help) usage; exit 0 ;;
      *) printf 'Unknown option: %s\n' "$1" >&2; exit 2 ;;
    esac
  done
}

OS_PRETTY="unknown"
ASTERISK_VER="not-installed"
CONTAINER_IP="unknown"
CONTAINER_MAC="unknown"

PIXEL_CHECKED="false"
PIXEL_TRANSPORT_TLS="skipped"
PIXEL_PAIRING_STATE="skipped"
PIXEL_REPORT_FRESH="null"
PIXEL_REPORT_AGE_MS="null"
PIXEL_CONTACT_STATUS="skipped"
PIXEL_CALLS_ENABLED="null"
PIXEL_CALLS_STATE="skipped"
PIXEL_CALLS_WATCH="skipped"
PIXEL_SMS_ENABLED="null"
PIXEL_SMS_STATE="skipped"
PIXEL_SMS_SERVICE_STATUS="skipped"

is_canonical_home_lan_ipv4() {
  local ip="$1"
  [[ "${ip}" =~ ^(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]] || return 1
  local o1="${BASH_REMATCH[1]}" o2="${BASH_REMATCH[2]}" o3="${BASH_REMATCH[3]}" o4="${BASH_REMATCH[4]}"
  (( o1 == 10 && o2 == 42 && (o3 == 0 || o3 == 1) && o4 >= 0 && o4 <= 255 ))
}

check_mode_and_owner() {
  local path="$1" expected_mode="$2" expected_owner="$3" label="$4"
  if [[ -L "${path}" ]]; then
    fail "${label} must not be a symlink: ${path}"
    return 1
  fi
  local mode owner
  mode="$(stat -c '%a' "${path}")"
  owner="$(stat -c '%U:%G' "${path}")"
  if [[ "${SKIP_OWNER_CHECK}" -eq 1 ]]; then
    if [[ "${mode}" == "${expected_mode}" ]]; then
      pass "${label} ${path} has mode 0${expected_mode}"
      return 0
    fi
    fail "${label} ${path} has mode ${mode} (expected ${expected_mode})"
    return 1
  fi
  if [[ "${mode}" == "${expected_mode}" && "${owner}" == "${expected_owner}" ]]; then
    pass "${label} ${path} has mode 0${expected_mode} owned by ${expected_owner}"
    return 0
  fi
  fail "${label} ${path} has mode ${mode} owner ${owner} (expected ${expected_mode} ${expected_owner})"
  return 1
}

check_private_file() {
  local path="$1" label="$2"
  if [[ -L "${path}" ]]; then
    fail "${label} must not be a symlink: ${path}"
    return 1
  fi
  if [[ ! -f "${path}" ]]; then
    fail "${label} is not a regular file: ${path}"
    return 1
  fi
  local mode owner
  mode="$(stat -c '%a' "${path}")"
  owner="$(stat -c '%U:%G' "${path}")"
  if [[ "$((8#${mode} & 8#077))" -ne 0 ]]; then
    fail "${label} ${path} has unsafe permissions ${mode} (expected owner-only 0600 or 0400)"
    return 1
  fi
  if [[ "${SKIP_OWNER_CHECK}" -eq 0 && "${owner}" != "root:root" ]]; then
    fail "${label} ${path} has owner ${owner} (expected root:root)"
    return 1
  fi
  pass "${label} ${path} has owner-only mode 0${mode}"
  return 0
}

check_debian_13() {
  if [[ ! -r /etc/os-release ]]; then
    fail "/etc/os-release missing"
    return
  fi
  # shellcheck disable=SC1091
  source /etc/os-release
  OS_PRETTY="${PRETTY_NAME:-unknown}"
  if [[ "${ALLOW_NON_DEBIAN_13}" -eq 1 ]]; then
    pass "OS check skipped by flag (${OS_PRETTY})"
    return
  fi
  if [[ "${ID:-}" == "debian" && "${VERSION_ID:-}" == "13" ]]; then
    pass "OS is Debian 13 (${OS_PRETTY})"
  else
    fail "Expected Debian 13, found ID=${ID:-unknown} VERSION_ID=${VERSION_ID:-unknown}"
  fi
}

check_unprivileged_lxc() {
  if [[ "${SKIP_UIDMAP_CHECK}" -eq 1 ]]; then
    pass "Unprivileged LXC uid_map check skipped by flag"
    return
  fi
  if [[ ! -r /proc/self/uid_map ]]; then
    fail "/proc/self/uid_map not readable"
    return
  fi
  # In an unprivileged Proxmox LXC, container UID 0 maps to host UID >= 100000 (not 0).
  local host_uid
  host_uid="$(awk '$1 == 0 {print $2; exit}' /proc/self/uid_map)"
  if [[ -n "${host_uid}" && "${host_uid}" -gt 0 ]]; then
    pass "Unprivileged user namespace active (container uid 0 -> host uid ${host_uid})"
  else
    fail "Container appears privileged (uid 0 maps to host uid ${host_uid:-unknown})"
  fi
}

check_secrets_permissions() {
  if [[ ! -d "${SECRETS_ROOT}" || -L "${SECRETS_ROOT}" ]]; then
    fail "Secrets directory missing or symlink: ${SECRETS_ROOT}"
    return
  fi
  check_mode_and_owner "${SECRETS_ROOT}" "710" "root:asterisk" "Secrets root" || true

  local callsvc_dir="${SECRETS_ROOT}/callsvc"
  if [[ -d "${callsvc_dir}" ]]; then
    check_mode_and_owner "${callsvc_dir}" "700" "root:root" "Call service secrets dir" || true
  else
    fail "Call service secrets dir missing: ${callsvc_dir}"
  fi

  local gw_dir="${SECRETS_ROOT}/gateway"
  if [[ -d "${gw_dir}" ]]; then
    check_mode_and_owner "${gw_dir}" "700" "root:root" "Gateway secrets dir" || true
  else
    fail "Gateway secrets dir missing: ${gw_dir}"
  fi

  local ast_dir="${SECRETS_ROOT}/asterisk"
  if [[ ! -d "${ast_dir}" ]]; then
    fail "Asterisk secrets dir missing: ${ast_dir}"
    return
  fi
  check_mode_and_owner "${ast_dir}" "750" "root:asterisk" "Asterisk secrets dir" || true

  # Verify no world-accessible files exist anywhere under SECRETS_ROOT.
  local bad_files
  bad_files="$(find "${SECRETS_ROOT}" -perm /007 2>/dev/null || true)"
  if [[ -z "${bad_files}" ]]; then
    pass "No world-accessible files under ${SECRETS_ROOT}"
  else
    fail "World-accessible paths found under ${SECRETS_ROOT}: ${bad_files}"
  fi

  # Gateway TLS identity (link.crt + link.key) and Asterisk SIP TLS copy (gateway.crt + gateway.key).
  local gw_crt="${gw_dir}/link.crt"
  local gw_key="${gw_dir}/link.key"
  local ast_crt="${ast_dir}/gateway.crt"
  local ast_key="${ast_dir}/gateway.key"

  if [[ -e "${gw_crt}" && -e "${gw_key}" ]]; then
    check_private_file "${gw_crt}" "Gateway TLS certificate" || true
    check_private_file "${gw_key}" "Gateway TLS private key" || true
  elif [[ -e "${gw_crt}" || -e "${gw_key}" ]]; then
    fail "Incomplete Gateway TLS identity in ${gw_dir} (only one of link.crt/link.key exists)"
  elif [[ "${SKIP_ASTERISK_RUNTIME}" -eq 0 ]]; then
    fail "Missing Gateway TLS identity (${gw_crt} and ${gw_key})"
  else
    pass "Gateway TLS keypair absent in --skip-asterisk-runtime mode (generate before live start)"
  fi

  if [[ -e "${gw_dir}/pairing.json" ]]; then
    check_private_file "${gw_dir}/pairing.json" "Gateway pairing record" || true
  fi

  if [[ -e "${ast_crt}" && -e "${ast_key}" ]]; then
    check_mode_and_owner "${ast_crt}" "640" "root:asterisk" "Asterisk Gateway TLS certificate" || true
    check_mode_and_owner "${ast_key}" "640" "root:asterisk" "Asterisk Gateway TLS private key" || true
    if ! cmp -s "${gw_crt}" "${ast_crt}" || ! cmp -s "${gw_key}" "${ast_key}"; then
      fail "Asterisk and Gateway TLS identities differ"
    fi
  elif [[ -e "${ast_crt}" || -e "${ast_key}" ]]; then
    fail "Incomplete Asterisk Gateway TLS files in ${ast_dir} (only one of gateway.crt/gateway.key exists)"
  elif [[ "${SKIP_ASTERISK_RUNTIME}" -eq 0 ]]; then
    fail "Missing Asterisk Gateway TLS files (${ast_crt} and ${ast_key})"
  else
    pass "Asterisk Gateway TLS files absent in --skip-asterisk-runtime mode"
  fi

  if [[ -e "${ast_dir}/gateway_transport.conf" ]]; then
    check_mode_and_owner "${ast_dir}/gateway_transport.conf" "640" "root:asterisk" "Asterisk Gateway transport config" || true
  fi

  # When running as root with the asterisk user present, prove Asterisk can read its own
  # secret includes while remaining unable to list SECRETS_ROOT or read callsvc/gateway secrets.
  if [[ "$(id -u)" -eq 0 ]] && getent passwd asterisk >/dev/null 2>&1; then
    local f
    for f in ari_users.conf mobile_endpoints.conf gateway_voice.conf; do
      if su -s /bin/sh asterisk -c "test -r '${ast_dir}/${f}'"; then
        pass "User asterisk can read ${ast_dir}/${f}"
      else
        fail "User asterisk CANNOT read ${ast_dir}/${f}"
      fi
    done

    for f in gateway_transport.conf gateway.crt gateway.key; do
      if [[ -e "${ast_dir}/${f}" ]]; then
        if su -s /bin/sh asterisk -c "test -r '${ast_dir}/${f}'"; then
          pass "User asterisk can read ${ast_dir}/${f}"
        else
          fail "User asterisk CANNOT read ${ast_dir}/${f}"
        fi
      fi
    done

    if su -s /bin/sh asterisk -c "ls '${SECRETS_ROOT}'" >/dev/null 2>&1; then
      fail "User asterisk should NOT be able to list ${SECRETS_ROOT}"
    else
      pass "User asterisk cannot list ${SECRETS_ROOT} (traverse-only)"
    fi

    if su -s /bin/sh asterisk -c "ls '${callsvc_dir}'" >/dev/null 2>&1; then
      fail "User asterisk should NOT be able to access ${callsvc_dir}"
    else
      pass "User asterisk cannot access root-only ${callsvc_dir}"
    fi

    if su -s /bin/sh asterisk -c "test -r '${gw_key}' || ls '${gw_dir}'" >/dev/null 2>&1; then
      fail "User asterisk should NOT be able to access ${gw_dir}"
    else
      pass "User asterisk cannot access root-only ${gw_dir}"
    fi
  fi
}

check_asterisk_config_files() {
  local required=(asterisk.conf modules.conf http.conf ari.conf pjsip.conf rtp.conf extensions.conf logger.conf)
  local f
  for f in "${required[@]}"; do
    if [[ ! -r "${ASTERISK_ETC}/${f}" ]]; then
      fail "Missing Asterisk config: ${ASTERISK_ETC}/${f}"
    fi
  done

  if grep -qE '^bindaddr[[:space:]]*=[[:space:]]*127\.0\.0\.1$' "${ASTERISK_ETC}/http.conf" 2>/dev/null; then
    pass "ARI HTTP server bound strictly to 127.0.0.1 in ${ASTERISK_ETC}/http.conf"
  else
    fail "http.conf does not bind strictly to 127.0.0.1"
  fi

  if grep -qE '^noload[[:space:]]*=>[[:space:]]*chan_sip\.so$' "${ASTERISK_ETC}/modules.conf" 2>/dev/null; then
    pass "Legacy chan_sip.so explicitly disabled in modules.conf"
  else
    fail "modules.conf does not explicitly disable chan_sip.so"
  fi

  local pjsip="${ASTERISK_ETC}/pjsip.conf"
  if [[ -r "${pjsip}" ]]; then
    if grep -qE '^deny=0\.0\.0\.0/0\.0\.0\.0$' "${pjsip}" \
       && grep -Fxq "permit=${HOME_LAN}" "${pjsip}" \
       && grep -qE '^permit=100\.64\.0\.0/10$' "${pjsip}"; then
      pass "pjsip.conf enforces LAN (${HOME_LAN}) + Tailscale (100.64.0.0/10) global default-deny ACL"
    else
      fail "pjsip.conf missing LAN/Tailscale global default-deny ACL"
    fi

    if grep -qE '^\[link-gateway-aor\]\(!\)$' "${pjsip}" \
       && grep -qE '^\[link-gateway-endpoint\]\(!\)$' "${pjsip}" \
       && grep -qE '^transport=link-gateway-tls$' "${pjsip}" \
       && grep -qE '^media_encryption=sdes$' "${pjsip}" \
       && grep -qE '^media_encryption_optimistic=no$' "${pjsip}" \
       && grep -qE '^#(try)?include[[:space:]]+.*/gateway_transport\.conf$' "${pjsip}" \
       && grep -qE '^#tryinclude[[:space:]]+/etc/link/secrets/asterisk/gateway_voice\.conf$' "${pjsip}"; then
      pass "pjsip.conf defines Pixel Gateway TLS/SDES-SRTP templates and includes"
    else
      fail "pjsip.conf missing canonical Pixel Gateway TLS/SDES-SRTP templates or includes"
    fi

    if grep -qE 'fritzbox_trunk\.conf|test_client\.conf|\[fritzbox-identify\]|context=from-fritzbox' "${pjsip}"; then
      fail "pjsip.conf still contains retired FRITZ!Box or test-client configuration"
    else
      pass "pjsip.conf contains no retired FRITZ!Box or test-client sections"
    fi
  fi

  local ext="${ASTERISK_ETC}/extensions.conf"
  if [[ -r "${ext}" ]]; then
    if grep -qE '^LINK_ROUTING_MODE=stasis$' "${ext}" \
       && grep -qE '^LINK_VOICE_ROUTE=pixel$' "${ext}" \
       && grep -qE '^\[from-link-gateway\]$' "${ext}" \
       && grep -Fq 'Stasis(link,pixel)' "${ext}" \
       && grep -Fq 'Stasis(link,join)' "${ext}" \
       && grep -qE '^\[pixel-no-messages\]$' "${ext}"; then
      pass "extensions.conf has canonical Pixel-only Stasis dialplan"
    else
      fail "extensions.conf missing canonical Pixel-only Stasis dialplan settings or contexts"
    fi

    if grep -qE '^\[from-fritzbox\]$|@fritzbox|LINK_FRITZ_DIAL' "${ext}"; then
      fail "extensions.conf still contains retired FRITZ!Box dialplan routes"
    else
      pass "extensions.conf contains no retired FRITZ!Box routes"
    fi
  fi

  local gw_transport="${SECRETS_ROOT}/asterisk/gateway_transport.conf"
  if [[ ! -r "${gw_transport}" && -r "${ASTERISK_ETC}/gateway_transport.conf" ]]; then
    gw_transport="${ASTERISK_ETC}/gateway_transport.conf"
  fi
  if [[ -L "${gw_transport}" ]]; then
    fail "gateway_transport.conf must not be a symlink: ${gw_transport}"
  elif [[ -r "${gw_transport}" ]]; then
    if grep -qE '^\[link-gateway-tls\]$' "${gw_transport}" \
       && grep -qE '^protocol=tls$' "${gw_transport}" \
       && grep -qE "^bind=${BIND_PATTERN}:5061$" "${gw_transport}" \
       && grep -qE '^method=tlsv1_2$' "${gw_transport}" \
       && grep -qE '^cert_file=/etc/link/secrets/asterisk/gateway\.crt$' "${gw_transport}" \
       && grep -qE '^priv_key_file=/etc/link/secrets/asterisk/gateway\.key$' "${gw_transport}" \
       && grep -qE '^allow_reload=no$' "${gw_transport}"; then
      pass "gateway_transport.conf configures link-gateway-tls (TLSv1.2, LAN bind :5061, Gateway cert/key, allow_reload=no)"
    else
      fail "gateway_transport.conf missing required link-gateway-tls TLS or LAN bind parameters"
    fi
  else
    fail "Missing gateway_transport.conf (expected at ${SECRETS_ROOT}/asterisk/gateway_transport.conf)"
  fi
}

check_asterisk_runtime() {
  if [[ "${SKIP_ASTERISK_RUNTIME}" -eq 1 ]]; then
    pass "Asterisk runtime checks skipped by flag"
    return
  fi
  if ! command -v asterisk >/dev/null 2>&1; then
    fail "asterisk binary not found on PATH"
    return
  fi

  ASTERISK_VER="$(asterisk -V 2>/dev/null || echo 'unknown')"
  if [[ "${ASTERISK_VER}" =~ Asterisk\ (20|22|24)\.[0-9]+\.[0-9]+ ]]; then
    pass "Supported Asterisk LTS release installed: ${ASTERISK_VER}"
  else
    fail "Unsupported or unexpected Asterisk version: ${ASTERISK_VER}"
  fi

  local transports
  transports="$(asterisk -rx 'pjsip show transports' 2>/dev/null || true)"
  if [[ "${transports}" == *"transport-udp"* && "${transports}" == *"transport-tcp"* ]]; then
    pass "PJSIP UDP and TCP transports active"
  else
    fail "PJSIP UDP/TCP transports not active in Asterisk runtime"
  fi

  local chan_sip_out
  chan_sip_out="$(asterisk -rx 'module show like chan_sip' 2>/dev/null || true)"
  if [[ "${chan_sip_out}" == *"0 modules loaded"* ]]; then
    pass "Legacy chan_sip is not loaded"
  else
    fail "Unexpected chan_sip module status: ${chan_sip_out}"
  fi

  local mod mod_out
  for mod in res_srtp.so res_pjsip_header_funcs.so; do
    mod_out="$(asterisk -rx "module show like ${mod}" 2>/dev/null || true)"
    if [[ "${mod_out}" == *"Running"* ]]; then
      pass "Asterisk module ${mod} is Running"
    else
      fail "Required Pixel Asterisk module ${mod} is not Running"
    fi
  done

  local ari_out
  ari_out="$(asterisk -rx 'ari show status' 2>/dev/null || true)"
  if [[ "${ari_out}" == *"Enabled: Yes"* ]]; then
    pass "ARI enabled on localhost"
  else
    fail "ARI not enabled in Asterisk runtime"
  fi

  if command -v ss >/dev/null 2>&1; then
    local ss_out
    ss_out="$(ss -ltnH 'sport = :8088' 2>/dev/null || true)"
    if grep -q '127\.0\.0\.1:8088' <<<"${ss_out}" \
      && ! grep -qE '0\.0\.0\.0:8088|\*:8088|\[::\]:8088' <<<"${ss_out}"; then
      pass "Socket check: ARI port 8088 listening on 127.0.0.1 only"
    else
      fail "Socket check: ARI port 8088 not strictly bound to 127.0.0.1"
    fi
  fi

  local globals_out from_gw_out from_mob_out from_fritz_out
  globals_out="$(asterisk -rx 'dialplan show globals' 2>/dev/null || true)"
  if [[ "${globals_out}" == *"LINK_ROUTING_MODE=stasis"* && "${globals_out}" == *"LINK_VOICE_ROUTE=pixel"* ]]; then
    pass "Asterisk dialplan globals set LINK_ROUTING_MODE=stasis and LINK_VOICE_ROUTE=pixel"
  else
    fail "Asterisk dialplan globals missing LINK_ROUTING_MODE=stasis or LINK_VOICE_ROUTE=pixel"
  fi

  from_gw_out="$(asterisk -rx 'dialplan show from-link-gateway' 2>/dev/null || true)"
  if [[ "${from_gw_out}" == *"Stasis(link,pixel)"* ]]; then
    pass "Asterisk dialplan context [from-link-gateway] routes to Stasis(link,pixel)"
  else
    fail "Asterisk dialplan context [from-link-gateway] missing Stasis(link,pixel)"
  fi

  from_mob_out="$(asterisk -rx 'dialplan show from-mobile' 2>/dev/null || true)"
  if [[ "${from_mob_out}" == *"Stasis(link,join)"* ]]; then
    pass "Asterisk dialplan context [from-mobile] routes joins to Stasis(link,join)"
  else
    fail "Asterisk dialplan context [from-mobile] missing Stasis(link,join)"
  fi

  from_fritz_out="$(asterisk -rx 'dialplan show from-fritzbox' 2>/dev/null || true)"
  if [[ "${from_fritz_out}" == *"Context 'from-fritzbox'"* || "${from_fritz_out}" == *"link-inbound-call"* ]]; then
    fail "Retired dialplan context [from-fritzbox] is still loaded in Asterisk"
  else
    pass "No retired [from-fritzbox] context loaded in Asterisk"
  fi

  local fritz_ep_out
  fritz_ep_out="$(asterisk -rx 'pjsip show endpoint fritzbox' 2>/dev/null || true)"
  if [[ "${fritz_ep_out}" == *"Endpoint:  fritzbox"* || "${fritz_ep_out}" == *"from-fritzbox"* ]]; then
    fail "Retired PJSIP endpoint 'fritzbox' is still loaded in Asterisk"
  else
    pass "No retired 'fritzbox' PJSIP endpoint loaded in Asterisk"
  fi
}

discover_pixel_ip() {
  if [[ -n "${PIXEL_IP}" ]]; then
    return
  fi
  if command -v systemctl >/dev/null 2>&1; then
    local exec_line found
    exec_line="$(systemctl show -p ExecStart --value link-callsvc.service 2>/dev/null || true)"
    found="$(printf '%s\n' "${exec_line}" | sed -nE 's/.*--pixel-ip=([0-9.]+).*/\1/p' | head -n 1 || true)"
    if [[ -n "${found}" ]]; then
      PIXEL_IP="${found}"
      return
    fi
  fi
  local gw_voice="${SECRETS_ROOT}/asterisk/gateway_voice.conf"
  if [[ -r "${gw_voice}" ]]; then
    local found
    found="$(sed -nE 's/^permit=([0-9.]+)\/32$/\1/p' "${gw_voice}" | head -n 1 || true)"
    if [[ -n "${found}" ]]; then
      PIXEL_IP="${found}"
    fi
  fi
}

check_network_and_rtp() {
  if [[ "${SKIP_NETWORK_CHECK}" -eq 1 ]]; then
    pass "Network and RTP checks skipped by flag"
    return
  fi

  local route_line iface
  route_line="$(ip route get "${ROUTER}" 2>/dev/null | head -n 1 || true)"
  if [[ -z "${route_line}" ]]; then
    fail "No route to home LAN gateway ${ROUTER}"
    return
  fi

  CONTAINER_IP="$(printf '%s\n' "${route_line}" | awk '{for(i=1;i<=NF;i++) if($i=="src") print $(i+1)}')"
  iface="$(printf '%s\n' "${route_line}" | awk '{for(i=1;i<=NF;i++) if($i=="dev") print $(i+1)}')"
  if [[ -n "${iface}" && -r "/sys/class/net/${iface}/address" ]]; then
    CONTAINER_MAC="$(cat "/sys/class/net/${iface}/address")"
  fi

  if [[ "${PORTABLE}" -eq 1 ]]; then
    [[ "${CONTAINER_IP}" == "${EXPECTED_IP}" ]] || { fail "Wrong LAN source address for ${ROUTER}"; return; }
    pass "Verified server address ${CONTAINER_IP} on ${HOME_LAN}"
  elif [[ "${CONTAINER_IP}" =~ ^10\.42\.0\.([1-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-4])$ \
     && "${CONTAINER_IP}" != "10.42.0.1" \
     && "${CONTAINER_IP}" != "10.42.0.25" ]]; then
    pass "Container IPv4 is in allowed 10.42.0.x range: ${CONTAINER_IP} (MAC ${CONTAINER_MAC})"
  else
    fail "Container IPv4 (${CONTAINER_IP:-none}) is not an allowed 10.42.0.x LAN host address (excludes 10.42.0.1, 10.42.0.25)"
    return
  fi

  if [[ -n "${EXPECTED_IP}" && "${CONTAINER_IP}" != "${EXPECTED_IP}" ]]; then
    fail "Container IPv4 ${CONTAINER_IP} does not match expected ${EXPECTED_IP}"
  fi

  if [[ "${route_line}" == *" via "* ]]; then
    fail "Route to home LAN gateway ${ROUTER} traverses a router hop (${route_line}); expected direct LAN adjacency"
  else
    pass "Direct L2/LAN adjacency on ${iface} (${CONTAINER_IP})"
  fi

  discover_pixel_ip
  if [[ -n "${PIXEL_IP}" ]]; then
    if [[ "${PORTABLE}" -eq 1 ]] || { is_canonical_home_lan_ipv4 "${PIXEL_IP}" \
       && [[ "${PIXEL_IP}" != "10.42.0.0" && "${PIXEL_IP}" != "10.42.1.255" \
          && "${PIXEL_IP}" != "10.42.0.1" && "${PIXEL_IP}" != "10.42.0.25" \
          && "${PIXEL_IP}" != "${CONTAINER_IP}" ]]; }; then
      local pixel_route
      pixel_route="$(ip route get "${PIXEL_IP}" 2>/dev/null | head -n 1 || true)"
      if [[ -n "${pixel_route}" && "${pixel_route}" != *" via "* ]]; then
        pass "Direct L2/LAN route to reserved Pixel IP ${PIXEL_IP}"
      else
        fail "Route to Pixel IP ${PIXEL_IP} is missing or not L2-adjacent (${pixel_route:-none})"
      fi
    else
      fail "Configured Pixel IP (${PIXEL_IP}) violates home LAN or address exclusion policy"
    fi
  fi

  # Verify sample RTP UDP port range (10000-10199) is bindable on container IP.
  local rtp_err="" rtp_rc=0
  rtp_err="$(python3 - "${CONTAINER_IP}" <<'PY'
import socket
import sys

local_ip = sys.argv[1]
for port in (10000, 10002, 10198):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.bind((local_ip, port))
        s.close()
        sys.exit(0)
    except OSError:
        s.close()
print(f"Could not bind any sample RTP UDP port in 10000-10199 on {local_ip}")
sys.exit(1)
PY
  )" || rtp_rc=$?
  if [[ "${rtp_rc}" -eq 0 ]]; then
    pass "RTP UDP port range (10000-10199) bindable on ${CONTAINER_IP}"
  else
    fail "${rtp_err:-Could not bind sample RTP UDP port on ${CONTAINER_IP}}"
  fi
}

check_pixel_readiness() {
  # Proxmox's pct exec omits the directory where Link is installed.
  local PATH="${PATH}:/usr/local/bin"
  if [[ "${SKIP_PIXEL_CHECK}" -eq 1 ]]; then
    pass "Pixel readiness checks skipped by flag"
    return
  fi
  if [[ "${FORCE_PIXEL_CHECK}" -eq 0 && ( "${SKIP_NETWORK_CHECK}" -eq 1 || "${SKIP_ASTERISK_RUNTIME}" -eq 1 ) ]]; then
    pass "Pixel readiness checks skipped with offline/config-only flags"
    return
  fi

  PIXEL_CHECKED="true"
  discover_pixel_ip

  # 1. Pixel SIP TLS transport (:5061) and Gateway HTTPS listener (:9443), bound strictly to LAN IP (never wildcard).
  local transports_out=""
  if command -v asterisk >/dev/null 2>&1; then
    transports_out="$(asterisk -rx 'pjsip show transports' 2>/dev/null || true)"
  fi
  local ss5061="" ss9443=""
  if command -v ss >/dev/null 2>&1; then
    ss5061="$(ss -ltnH 'sport = :5061' 2>/dev/null || true)"
    ss9443="$(ss -ltnH 'sport = :9443' 2>/dev/null || true)"
  fi

  if grep -qE 'link-gateway-tls[[:space:]]+tls' <<<"${transports_out}"; then
    if [[ -n "${ss5061}" ]] && grep -qE "(^|[[:space:]])${BIND_PATTERN}:5061([[:space:]]|$)" <<<"${ss5061}" \
       && ! grep -qE '0\.0\.0\.0:5061|\*:5061|\[::\]:5061' <<<"${ss5061}"; then
      if [[ "${CONTAINER_IP}" != "unknown" ]] && ! grep -Fq "${CONTAINER_IP}:5061" <<<"${ss5061}"; then
        PIXEL_TRANSPORT_TLS="mismatch"
        fail "Pixel SIP TLS port 5061 is not bound to container IP ${CONTAINER_IP}"
      else
        PIXEL_TRANSPORT_TLS="ok"
        pass "Pixel SIP TLS transport link-gateway-tls active and bound strictly to LAN IP on :5061"
      fi
    elif grep -qE '0\.0\.0\.0:5061|\*:5061|\[::\]:5061' <<<"${ss5061}"; then
      PIXEL_TRANSPORT_TLS="wildcard_bind"
      fail "Pixel SIP TLS port 5061 must not bind to wildcard 0.0.0.0/*/[::]"
    else
      PIXEL_TRANSPORT_TLS="missing"
      fail "Pixel SIP TLS port 5061 is not listening on a home LAN IP"
    fi
  else
    PIXEL_TRANSPORT_TLS="missing"
    fail "Asterisk PJSIP transport link-gateway-tls is not active"
  fi

  if [[ -n "${ss9443}" ]] && grep -qE "(^|[[:space:]])${BIND_PATTERN}:9443([[:space:]]|$)" <<<"${ss9443}" \
     && ! grep -qE '0\.0\.0\.0:9443|\*:9443|\[::\]:9443' <<<"${ss9443}"; then
    if [[ "${CONTAINER_IP}" != "unknown" ]] && ! grep -Fq "${CONTAINER_IP}:9443" <<<"${ss9443}"; then
      fail "Pixel Gateway HTTPS port 9443 is not bound to container IP ${CONTAINER_IP}"
    else
      pass "Pixel Gateway HTTPS listener bound strictly to LAN IP on :9443"
    fi
  elif grep -qE '0\.0\.0\.0:9443|\*:9443|\[::\]:9443' <<<"${ss9443}"; then
    fail "Pixel Gateway HTTPS port 9443 must not bind to wildcard 0.0.0.0/*/[::]"
  else
    fail "Pixel Gateway HTTPS port 9443 is not listening on a home LAN IP"
  fi

  # 2. Call service health + Gateway status / sample / watch + Asterisk contact verification.
  if ! command -v link-callsvc >/dev/null 2>&1; then
    PIXEL_PAIRING_STATE="unknown"
    PIXEL_CALLS_STATE="unknown"
    PIXEL_SMS_STATE="unknown"
    PIXEL_CONTACT_STATUS="missing"
    fail "link-callsvc binary not found on PATH; cannot verify Pixel pairing, calls, or SMS readiness"
    return
  fi

  local health_json="" gw_status="" gw_sample="" gw_watch=""
  local health_rc=0 status_rc=0 sample_rc=0 watch_rc=0
  health_json="$(link-callsvc health --json 2>/dev/null)" || health_rc=$?
  gw_status="$(link-callsvc gateway status 2>/dev/null)" || status_rc=$?
  gw_sample="$(link-callsvc gateway sample 2>/dev/null)" || sample_rc=$?
  gw_watch="$(link-callsvc gateway watch 2>/dev/null)" || watch_rc=$?

  local db_contacts="" table_contacts="" aors_list="" gw_voice_conf=""
  if command -v asterisk >/dev/null 2>&1; then
    db_contacts="$(asterisk -rx 'database show registrar/contact' 2>/dev/null || true)"
    table_contacts="$(asterisk -rx 'pjsip show contacts' 2>/dev/null || true)"
    aors_list="$(asterisk -rx 'pjsip list aors' 2>/dev/null || true)"
  fi
  if [[ -r "${SECRETS_ROOT}/asterisk/gateway_voice.conf" ]]; then
    # Only read account section names into the checker, never authentication digests.
    gw_voice_conf="$(grep -E '^\[pixel-[0-9a-f]{32}\]\(link-gateway-aor\)$' "${SECRETS_ROOT}/asterisk/gateway_voice.conf" || true)"
  fi

  local eval_out
  eval_out="$(
    LINK_HEALTH_JSON="${health_json}" \
    LINK_HEALTH_RC="${health_rc}" \
    LINK_GW_STATUS="${gw_status}" \
    LINK_GW_STATUS_RC="${status_rc}" \
    LINK_GW_SAMPLE="${gw_sample}" \
    LINK_GW_SAMPLE_RC="${sample_rc}" \
    LINK_GW_WATCH="${gw_watch}" \
    LINK_GW_WATCH_RC="${watch_rc}" \
    LINK_DB_CONTACTS="${db_contacts}" \
    LINK_TABLE_CONTACTS="${table_contacts}" \
    LINK_AORS_LIST="${aors_list}" \
    LINK_GW_VOICE_CONF="${gw_voice_conf}" \
    LINK_PIXEL_IP="${PIXEL_IP}" \
    LINK_CONTAINER_IP="${CONTAINER_IP}" \
    LINK_VERIFY_LAN="${HOME_LAN}" LINK_VERIFY_ROUTER="${ROUTER}" LINK_VERIFY_PORTABLE="${PORTABLE}" \
    LINK_ALLOW_UNPAIRED="${ALLOW_UNPAIRED}" \
    python3 - <<'PY'
import hashlib
import ipaddress
import json
import os
import re
import time

health_raw = os.environ["LINK_HEALTH_JSON"]
health_rc = int(os.environ["LINK_HEALTH_RC"])
status_raw = os.environ["LINK_GW_STATUS"].strip()
status_rc = int(os.environ["LINK_GW_STATUS_RC"])
sample_raw = os.environ["LINK_GW_SAMPLE"].strip()
sample_rc = int(os.environ["LINK_GW_SAMPLE_RC"])
watch_raw = os.environ["LINK_GW_WATCH"].strip()
watch_rc = int(os.environ["LINK_GW_WATCH_RC"])
db_text = os.environ["LINK_DB_CONTACTS"]
table_text = os.environ["LINK_TABLE_CONTACTS"]
aors_text = os.environ["LINK_AORS_LIST"]
gw_voice_text = os.environ["LINK_GW_VOICE_CONF"]
pixel_ip = os.environ["LINK_PIXEL_IP"].strip()
container_ip = os.environ["LINK_CONTAINER_IP"].strip()
allow_unpaired = os.environ["LINK_ALLOW_UNPAIRED"] == "1"

state = {
    "PAIRING": "unknown",
    "FRESH": "null",
    "AGE_MS": "null",
    "CONTACT": "unknown",
    "CALLS_ENABLED": "null",
    "CALLS_STATE": "unknown",
    "CALLS_WATCH": "unknown",
    "SMS_ENABLED": "null",
    "SMS_STATE": "unknown",
    "SMS_SVC": "unknown",
}
events = []

def add_pass(msg: str) -> None:
    events.append(("PASS", msg))

def add_fail(msg: str) -> None:
    events.append(("FAIL", msg))

def emit() -> None:
    for k, v in state.items():
        print(f"STATE_{k}={v}")
    for kind, msg in events:
        print(f"{kind}={msg}")

# 1. Parse link-callsvc health --json
health = None
if health_rc != 0 or not health_raw:
    add_fail("link-callsvc health --json failed or returned no output")
else:
    try:
        health = json.loads(health_raw)
    except json.JSONDecodeError as exc:
        add_fail(f"link-callsvc health --json returned invalid JSON: {exc}")

if not isinstance(health, dict):
    add_fail("Missing call service health object")
    emit()
    raise SystemExit(0)
else:
    ari_ok = health.get("ari_connected") is True
    writable_ok = health.get("state_writable") is True
    state["SMS_SVC"] = str(health.get("sms_status") or "unknown")
    if ari_ok and writable_ok:
        add_pass(
            f"link-callsvc core healthy (status={health.get('status', 'unknown')} "
            f"ari_connected=true state_writable=true)"
        )
    else:
        add_fail(
            f"link-callsvc core unhealthy (status={health.get('status', 'unknown')} "
            f"ari_connected={ari_ok} state_writable={writable_ok})"
        )

# 2. Parse link-callsvc gateway status
status_re = re.compile(
    r"^(?P<state>[a-z_]+) \| "
    r"selection (?P<selection>[a-z_]+) \| "
    r"network (?P<network>[a-z_]+) \| "
    r"incoming SIP (?P<sip>[a-z_]+) \| "
    r"audio (?P<audio>[a-z_]+) \| "
    r"SMS (?P<sms_sig>[a-z_]+) \| "
    r"enabled calls=(?P<calls_en>true|false) sms=(?P<sms_en>true|false) \| "
    r"calls (?P<calls_route>[a-z_]+) \| "
    r"sms (?P<sms_route>[a-z_]+)$"
)
m = status_re.match(status_raw) if status_rc == 0 else None
if not m:
    add_fail("link-callsvc gateway status failed or returned unexpected format")
    emit()
    raise SystemExit(0)

gw_state = m.group("state")
sel = m.group("selection")
net = m.group("network")
in_sip = m.group("sip")
audio = m.group("audio")
sms_sig = m.group("sms_sig")
calls_enabled = m.group("calls_en") == "true"
sms_enabled = m.group("sms_en") == "true"
calls_route = m.group("calls_route")
sms_route = m.group("sms_route")

state["PAIRING"] = gw_state
state["CALLS_ENABLED"] = "true" if calls_enabled else "false"
state["SMS_ENABLED"] = "true" if sms_enabled else "false"

# Parse link-callsvc gateway watch
watch_health = "unknown"
if watch_rc == 0 and watch_raw:
    try:
        watch_obj = json.loads(watch_raw)
        if isinstance(watch_obj, dict) and watch_obj.get("health"):
            watch_health = str(watch_obj["health"])
    except json.JSONDecodeError:
        watch_health = "unknown"
state["CALLS_WATCH"] = watch_health

# 3. Pairing state
if not calls_enabled:
    if not aors_text.strip() or "No such command" in aors_text:
        add_fail("Cannot confirm that the Pixel SIP account is disabled")
    if re.search(r"\bpixel-[0-9a-f]{32}\b", aors_text) or health.get("trunk_registered") is not False:
        add_fail("Pixel calls are off but Asterisk or Link still reports an active Pixel account")
if gw_state == "paired":
    add_pass("Pixel gateway pairing active (state=paired)")
elif gw_state in ("empty", "invited", "claimed"):
    state["CALLS_STATE"] = "intentionally_off"
    state["SMS_STATE"] = "intentionally_off"
    state["CONTACT"] = "intentionally_off"
    if allow_unpaired and not calls_enabled and not sms_enabled and calls_route == sms_route == "off":
        add_pass(f"Pixel gateway not yet paired (state={gw_state}; permitted by --allow-unpaired)")
    else:
        add_fail(f"Pixel gateway is not paired (state={gw_state}); pair from the Link app or pass --allow-unpaired")
    emit()
    raise SystemExit(0)
else:
    state["CALLS_STATE"] = calls_route
    state["SMS_STATE"] = sms_route
    state["CONTACT"] = "missing"
    add_fail(f"Pixel gateway pairing unusable (state={gw_state})")
    emit()
    raise SystemExit(0)

# 4. Report freshness (link-callsvc gateway sample)
sample_fresh = False
sample_age_ms = None
if sample_rc == 0 and sample_raw:
    try:
        sample_obj = json.loads(sample_raw)
        if isinstance(sample_obj, dict) and type(sample_obj.get("age_ms")) is int:
            age = sample_obj["age_ms"]
            if 0 <= age < 30000:
                sample_fresh = True
                sample_age_ms = age
    except json.JSONDecodeError:
        sample_fresh = False

state["FRESH"] = "true" if sample_fresh else "false"
state["AGE_MS"] = str(sample_age_ms) if sample_age_ms is not None else "null"

if calls_enabled or sms_enabled:
    if sample_fresh:
        if (calls_enabled and sample_obj.get("calls") is not True) or (sms_enabled and sample_obj.get("sms") is not True):
            add_fail("Fresh Pixel sample disagrees with the enabled routes")
        add_pass(f"Pixel readiness report is fresh (age_ms={sample_age_ms})")
    else:
        add_fail("Pixel readiness report is missing or stale (30s or older) while a Pixel route is enabled")
else:
    if sample_fresh:
        add_pass(f"Pixel readiness report is fresh (age_ms={sample_age_ms}); both routes intentionally disabled")
    else:
        state["FRESH"] = "null"
        add_pass("Both Pixel routes intentionally disabled; fresh report not required")

# 5. Asterisk SIP contact & fail-closed AoR check (mirrors server/callsvc/internal/trunk/pixel.go)
pixel_aor_re = re.compile(r"\bpixel-[0-9a-f]{32}\b")
loaded_pixel_aors = sorted(set(pixel_aor_re.findall(aors_text)))
configured_accounts = sorted(set(re.findall(r"(?m)^\[(pixel-[0-9a-f]{32})\]\(link-gateway-aor\)$", gw_voice_text)))

def verify_live_contact() -> tuple[str, str]:
    now = time.time()
    home_lan = ipaddress.IPv4Network(os.environ["LINK_VERIFY_LAN"])
    excluded = {str(home_lan.network_address), str(home_lan.broadcast_address), os.environ["LINK_VERIFY_ROUTER"]}
    if os.environ["LINK_VERIFY_PORTABLE"] == "0":
        excluded.add("10.42.0.25")
    if container_ip and container_ip != "unknown":
        excluded.add(container_ip)
    uri_re = re.compile(r"(?i)^sips?:(pixel-[0-9a-f]{32})@([0-9.]+):([0-9]+);transport=tls(?:;ob)?$")

    matches = []
    db_rows = 0
    for line in db_text.splitlines():
        if line.startswith("/registrar/contact/"):
            db_rows += 1
        if not line.startswith("/registrar/contact/pixel-"):
            continue
        key, sep, raw_val = line.partition(":")
        if not sep:
            return "mismatch", "malformed registrar contact row"
        try:
            row = json.loads(raw_val)
        except json.JSONDecodeError:
            return "mismatch", "unparseable registrar contact JSON"
        account = str(row.get("endpoint", ""))
        uri = str(row.get("uri", ""))
        call_id = str(row.get("call_id", ""))
        prune = str(row.get("prune_on_boot", ""))
        try:
            expires = int(str(row.get("expiration_time", "0")))
        except ValueError:
            return "mismatch", "invalid registrar contact expiration_time"
        if not re.fullmatch(r"pixel-[0-9a-f]{32}", account) or not call_id or prune != "yes":
            return "mismatch", "registrar contact missing required endpoint, call_id, or prune_on_boot=yes"
        uri_hash = hashlib.md5(uri.encode("utf-8")).hexdigest()
        expected_key = f"/registrar/contact/{account};@{uri_hash}"
        if key.strip() != expected_key:
            return "mismatch", "registrar contact URI hash mismatch"
        um = uri_re.match(uri)
        if not um or um.group(1) != account:
            return "non_tls", "registrar contact is not a valid TLS contact for the Pixel account"
        host_str, port_str = um.group(2), um.group(3)
        try:
            host_ip = ipaddress.IPv4Address(host_str)
            port = int(port_str)
        except ValueError:
            return "wrong_ip", "registrar contact has invalid IPv4 or port"
        if host_ip not in home_lan or host_str in excluded or port <= 0 or port > 65535:
            return "wrong_ip", "registrar contact IP violates home LAN or address exclusions"
        if pixel_ip and host_str != pixel_ip:
            return "wrong_ip", "registrar contact IP does not match configured Pixel IP"
        remaining = expires - now
        if remaining <= 0 or remaining > 300:
            return "expired", f"registrar contact expired or out-of-range lifetime ({int(remaining)}s)"
        matches.append((account, uri_hash, int(remaining)))

    if not matches:
        return "missing", "no active Pixel SIP contact in Asterisk registrar database"
    if len(matches) != 1:
        return "mismatch", f"expected exactly 1 Pixel SIP contact in registrar database (found {len(matches)})"
    if not db_text.strip().endswith(f"{db_rows} results found."):
        return "mismatch", "incomplete Asterisk registrar database response"

    account, uri_hash, remaining = matches[0]
    if loaded_pixel_aors != [account] or (configured_accounts and configured_accounts != [account]):
        return "mismatch", "registered Pixel SIP contact does not match gateway_voice.conf"

    table_rows = 0
    matched_table = []
    for line in table_text.splitlines():
        fields = line.split()
        if len(fields) < 2 or fields[0] != "Contact:" or fields[1].startswith("<"):
            continue
        table_rows += 1
        if not fields[1].startswith(account + "/"):
            continue
        if len(fields) != 5 or fields[2] != uri_hash[:10]:
            return "mismatch", "pjsip show contacts hash/format mismatch for Pixel account"
        if fields[3] != "Avail":
            return "unavail", f"Pixel SIP contact status is {fields[3]} (expected Avail)"
        try:
            rtt = float(fields[4])
        except ValueError:
            return "unavail", "Pixel SIP contact has non-numeric RTT"
        if not (0.0 < rtt <= 3000.0):
            return "unavail", f"Pixel SIP contact RTT out of range ({rtt}ms)"
        matched_table.append(fields[4])

    if not matched_table:
        return "missing", "Pixel SIP contact missing from pjsip show contacts"
    if len(matched_table) != 1 or not table_text.strip().endswith(f"Objects found: {table_rows}"):
        return "mismatch", "incomplete or duplicate Pixel row in pjsip show contacts"
    return "avail", f"Pixel SIP TLS contact is Avail and fresh (expires in {remaining}s, rtt={matched_table[0]}ms)"

# 6. Calls route (distinguish intentionally off from broken)
if not calls_enabled:
    if calls_route != "off":
        state["CALLS_STATE"] = "inconsistent"
        state["CONTACT"] = "mismatch"
        add_fail(f"Pixel calls switch is off but route reports '{calls_route}' (expected 'off')")
    elif watch_health not in ("off", "unknown"):
        state["CALLS_STATE"] = "inconsistent"
        state["CONTACT"] = "mismatch"
        add_fail(f"Pixel calls switch is off but gateway watch reports '{watch_health}' (expected 'off')")
    else:
        state["CALLS_STATE"] = "intentionally_off"
        state["CONTACT"] = "intentionally_off"
        add_pass("Pixel calls route intentionally disabled (enabled calls=false, calls=off, no Pixel SIP AoR)")
else:
    state["CALLS_STATE"] = calls_route
    contact_status, contact_msg = verify_live_contact()
    state["CONTACT"] = contact_status
    trunk_reg = health.get("trunk_registered") is True

    if contact_status == "avail" and trunk_reg:
        add_pass(f"{contact_msg}; link-callsvc trunk_registered=true")
    elif contact_status != "avail":
        add_fail(f"Pixel SIP contact check failed: {contact_msg}")
    else:
        add_fail("Asterisk shows Pixel SIP contact Avail, but link-callsvc reports trunk_registered=false (waiting for fresh OPTIONS RTT proof)")

    if calls_route == "ready" and watch_health == "ready" and sel == "matched" and net == "ready" and in_sip == "ready" and audio == "ready":
        add_pass("Pixel calls route ready (selection=matched network=ready incoming_sip=ready audio=ready watch=ready)")
    else:
        add_fail(
            f"Pixel calls route enabled but not ready "
            f"(calls={calls_route} watch={watch_health} selection={sel} network={net} incoming_sip={in_sip} audio={audio})"
        )

# 7. SMS route (distinguish intentionally off from broken)
if not sms_enabled:
    if sms_route != "off":
        state["SMS_STATE"] = "inconsistent"
        add_fail(f"Pixel SMS switch is off but route reports '{sms_route}' (expected 'off')")
    else:
        state["SMS_STATE"] = "intentionally_off"
        add_pass("Pixel SMS route intentionally disabled (enabled sms=false, sms=off)")
else:
    state["SMS_STATE"] = sms_route
    svc_sms = str(health.get("sms_status") or "unknown") if isinstance(health, dict) else "unknown"
    if sms_route == "ready" and sms_sig == "ready" and sel == "matched" and svc_sms == "ready":
        add_pass("Pixel SMS route ready (selection=matched pixel_sms=ready service_sms=ready)")
    else:
        add_fail(
            f"Pixel SMS route enabled but not ready "
            f"(sms={sms_route} pixel_sms={sms_sig} selection={sel} service_sms={svc_sms})"
        )

emit()
PY
  )"

  local line
  while IFS= read -r line; do
    case "${line}" in
      STATE_PAIRING=*) PIXEL_PAIRING_STATE="${line#STATE_PAIRING=}" ;;
      STATE_FRESH=*) PIXEL_REPORT_FRESH="${line#STATE_FRESH=}" ;;
      STATE_AGE_MS=*) PIXEL_REPORT_AGE_MS="${line#STATE_AGE_MS=}" ;;
      STATE_CONTACT=*) PIXEL_CONTACT_STATUS="${line#STATE_CONTACT=}" ;;
      STATE_CALLS_ENABLED=*) PIXEL_CALLS_ENABLED="${line#STATE_CALLS_ENABLED=}" ;;
      STATE_CALLS_STATE=*) PIXEL_CALLS_STATE="${line#STATE_CALLS_STATE=}" ;;
      STATE_CALLS_WATCH=*) PIXEL_CALLS_WATCH="${line#STATE_CALLS_WATCH=}" ;;
      STATE_SMS_ENABLED=*) PIXEL_SMS_ENABLED="${line#STATE_SMS_ENABLED=}" ;;
      STATE_SMS_STATE=*) PIXEL_SMS_STATE="${line#STATE_SMS_STATE=}" ;;
      STATE_SMS_SVC=*) PIXEL_SMS_SERVICE_STATUS="${line#STATE_SMS_SVC=}" ;;
      PASS=*) pass "${line#PASS=}" ;;
      FAIL=*) fail "${line#FAIL=}" ;;
    esac
  done <<<"${eval_out}"
}

emit_json_summary() {
  python3 - "${OS_PRETTY}" "${ASTERISK_VER}" "${CONTAINER_IP}" "${CONTAINER_MAC}" "${PIXEL_IP}" \
    "${PIXEL_CHECKED}" "${PIXEL_TRANSPORT_TLS}" "${PIXEL_PAIRING_STATE}" \
    "${PIXEL_REPORT_FRESH}" "${PIXEL_REPORT_AGE_MS}" "${PIXEL_CONTACT_STATUS}" \
    "${PIXEL_CALLS_ENABLED}" "${PIXEL_CALLS_STATE}" "${PIXEL_CALLS_WATCH}" \
    "${PIXEL_SMS_ENABLED}" "${PIXEL_SMS_STATE}" "${PIXEL_SMS_SERVICE_STATUS}" \
    "${FAILURES}" <<'PY'
import json
import sys

def parse_tri_bool(v: str):
    if v == "true":
        return True
    if v == "false":
        return False
    return None

def parse_opt_int(v: str):
    if v == "null" or not v:
        return None
    return int(v)

data = {
    "os": sys.argv[1],
    "asterisk_version": sys.argv[2],
    "container_ip": sys.argv[3],
    "container_mac": sys.argv[4],
    "pixel_ip": sys.argv[5] or "unknown",
    "pixel": {
        "checked": sys.argv[6] == "true",
        "transport_tls": sys.argv[7],
        "pairing_state": sys.argv[8],
        "report_fresh": parse_tri_bool(sys.argv[9]),
        "report_age_ms": parse_opt_int(sys.argv[10]),
        "contact_status": sys.argv[11],
        "calls_enabled": parse_tri_bool(sys.argv[12]),
        "calls_state": sys.argv[13],
        "calls_watch": sys.argv[14],
        "sms_enabled": parse_tri_bool(sys.argv[15]),
        "sms_state": sys.argv[16],
        "sms_service_status": sys.argv[17],
    },
    "failures": int(sys.argv[18]),
    "ok": int(sys.argv[18]) == 0,
}
print(json.dumps(data, indent=2))
PY
}

main() {
  parse_args "$@"
  if [[ -n "${HOME_LAN}" || -n "${ROUTER}" ]]; then
    python3 "$(dirname -- "${BASH_SOURCE[0]}")/lan.py" "${HOME_LAN}" "${EXPECTED_IP}" "${ROUTER}" "${PIXEL_IP}" none >/dev/null
    PORTABLE=1
    BIND_PATTERN="${EXPECTED_IP//./[.]}"
  else
    HOME_LAN="10.42.0.0/23"
    ROUTER="10.42.0.1"
  fi

  check_debian_13
  check_unprivileged_lxc
  check_secrets_permissions
  check_asterisk_config_files
  check_asterisk_runtime
  check_network_and_rtp
  check_pixel_readiness

  if [[ "${OUTPUT_FORMAT}" == "json" ]]; then
    emit_json_summary
  else
    printf '\nSummary: os="%s" asterisk="%s" ip="%s" mac="%s" pixel_pairing="%s" calls="%s" sms="%s" contact="%s" failures=%d\n' \
      "${OS_PRETTY}" "${ASTERISK_VER}" "${CONTAINER_IP}" "${CONTAINER_MAC}" \
      "${PIXEL_PAIRING_STATE}" "${PIXEL_CALLS_STATE}" "${PIXEL_SMS_STATE}" "${PIXEL_CONTACT_STATUS}" "${FAILURES}"
  fi

  [[ "${FAILURES}" -eq 0 ]]
}

main "$@"
