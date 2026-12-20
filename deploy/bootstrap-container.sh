#!/usr/bin/env bash
# Bootstrap Debian 13 (Trixie) container with supported Asterisk LTS (PJSIP),
# Link canonical Pixel-only Asterisk configuration, Gateway TLS prerequisites,
# and root-only secret files outside the repo.
#
# Idempotent: safe to re-run after config updates without overwriting existing
# secret files, Gateway TLS keys, pairings, or live systemd drop-ins.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${SCRIPT_DIR}/asterisk.defaults"
CONFIG_DIR="${SCRIPT_DIR}/../server/asterisk"
SECRETS_ROOT="/etc/link/secrets"
ASTERISK_ETC="/etc/asterisk"
SYSTEMD_UNIT="/etc/systemd/system/asterisk.service"
CALLSVC_SYSTEMD_UNIT="/etc/systemd/system/link-callsvc.service"
CALLSVC_STATE_DIR="/var/lib/link-callsvc"
LOGROTATE_FILE="/etc/logrotate.d/asterisk"
RUNTIME_PREFIX=""
GATEWAY_BIND_IP=""
HOME_LAN=""
ROUTER=""
PIXEL_IP=""
TAILSCALE_ROUTERS=""
CONFIG_ONLY=0
REBUILD=0
ALLOW_NON_DEBIAN_13=0

usage() {
  cat <<'EOF'
Usage: bootstrap-container.sh [options]

Options:
  --env-file <path>           Path to asterisk.defaults (default: alongside script)
  --config-dir <path>         Path to server/asterisk/*.conf directory
  --secrets-root <path>       Path to root-only secrets directory (default: /etc/link/secrets)
  --asterisk-etc <path>       Path to Asterisk config directory (default: /etc/asterisk)
  --systemd-unit <path>       Path to Asterisk systemd unit (default: /etc/systemd/system/asterisk.service)
  --callsvc-unit <path>       Path to link-callsvc systemd unit (default: /etc/systemd/system/link-callsvc.service)
  --callsvc-state-dir <path>  Path to link-callsvc state directory (default: /var/lib/link-callsvc)
  --logrotate-file <path>     Path to Asterisk logrotate file (default: /etc/logrotate.d/asterisk)
  --runtime-prefix <dir>      Optional root prefix for Asterisk /var runtime dirs (testing only)
  --gateway-bind-ip <ip>      Home LAN IPv4 for fresh Gateway TLS cert SAN (default: LINK_GATEWAY_BIND_IP or 10.42.0.66)
  --home-lan <cidr>           Self-hosted installation with rendered defaults and Asterisk configs
  --router <ip>               Default router on that LAN (required with --home-lan)
  --pixel-ip <ip>             Optional reserved Pixel LAN IPv4; writes link-callsvc gateway.conf drop-in
  --tailscale-routers <list>  Optional comma-separated Tailscale subnet router IPs or 'none'; writes tailscale.conf drop-in
  --config-only               Configure users, secret files, TLS prerequisites, configs, and units without compiling Asterisk
  --rebuild                   Force rebuild of Asterisk even if target version is already installed
  --allow-non-debian-13       Skip Debian 13 OS check (testing only)
  -h, --help                  Show this help
EOF
}

log() {
  printf '[link-bootstrap] %s\n' "$*"
}

die() {
  printf '[link-bootstrap] ERROR: %s\n' "$*" >&2
  exit 1
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --env-file) ENV_FILE="$2"; shift 2 ;;
      --config-dir) CONFIG_DIR="$2"; shift 2 ;;
      --secrets-root) SECRETS_ROOT="$2"; shift 2 ;;
      --asterisk-etc) ASTERISK_ETC="$2"; shift 2 ;;
      --systemd-unit) SYSTEMD_UNIT="$2"; shift 2 ;;
      --callsvc-unit) CALLSVC_SYSTEMD_UNIT="$2"; shift 2 ;;
      --callsvc-state-dir) CALLSVC_STATE_DIR="$2"; shift 2 ;;
      --logrotate-file) LOGROTATE_FILE="$2"; shift 2 ;;
      --runtime-prefix) RUNTIME_PREFIX="$2"; shift 2 ;;
      --gateway-bind-ip) GATEWAY_BIND_IP="$2"; shift 2 ;;
      --home-lan) HOME_LAN="${2:?missing home LAN}"; shift 2 ;;
      --router) ROUTER="${2:?missing router}"; shift 2 ;;
      --pixel-ip) PIXEL_IP="$2"; shift 2 ;;
      --tailscale-routers) TAILSCALE_ROUTERS="$2"; shift 2 ;;
      --config-only) CONFIG_ONLY=1; shift ;;
      --rebuild) REBUILD=1; shift ;;
      --allow-non-debian-13) ALLOW_NON_DEBIAN_13=1; shift ;;
      -h|--help) usage; exit 0 ;;
      *) die "Unknown option: $1" ;;
    esac
  done
}

is_canonical_home_lan_ipv4() {
  local ip="$1"
  [[ "${ip}" =~ ^(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]] || return 1
  local o1="${BASH_REMATCH[1]}" o2="${BASH_REMATCH[2]}" o3="${BASH_REMATCH[3]}" o4="${BASH_REMATCH[4]}"
  # 10.42.0.0/23 spans 10.42.0.0 - 10.42.1.255
  (( o1 == 10 && o2 == 42 && (o3 == 0 || o3 == 1) && o4 >= 0 && o4 <= 255 ))
}

validate_gateway_bind_ip() {
  local ip="$1"
  is_canonical_home_lan_ipv4 "${ip}" \
    || die "--gateway-bind-ip must be a canonical IPv4 address in 10.42.0.0/23 (got: ${ip})"
  case "${ip}" in
    10.42.0.0|10.42.1.255|10.42.0.1|10.42.0.25)
      die "--gateway-bind-ip uses a reserved network or excluded LAN address: ${ip}"
      ;;
  esac
}

validate_pixel_ip() {
  local ip="$1"
  is_canonical_home_lan_ipv4 "${ip}" \
    || die "--pixel-ip must be a canonical IPv4 address in 10.42.0.0/23 (got: ${ip})"
  case "${ip}" in
    10.42.0.0|10.42.1.255|10.42.0.1|10.42.0.25|10.42.0.66)
      die "--pixel-ip uses a reserved network, excluded LAN, or Link address: ${ip}"
      ;;
  esac
  [[ "${ip}" != "${GATEWAY_BIND_IP}" ]] \
    || die "--pixel-ip must not equal --gateway-bind-ip (${GATEWAY_BIND_IP})"
}

validate_tailscale_routers() {
  local val="$1"
  [[ "${val}" =~ ^(none|[0-9.]+(,[0-9.]+)*)$ ]] \
    || die "--tailscale-routers must be 'none' or comma-separated IPv4 addresses (got: ${val})"
  if [[ "${val}" == "none" ]]; then
    return
  fi
  local IFS=,
  local -a addrs=()
  read -r -a addrs <<<"${val}"
  local a
  for a in "${addrs[@]}"; do
    is_canonical_home_lan_ipv4 "${a}" \
      || die "--tailscale-routers entry must be a canonical IPv4 address in 10.42.0.0/23 (got: ${a})"
    if [[ -n "${PIXEL_IP}" && "${a}" == "${PIXEL_IP}" ]]; then
      die "--tailscale-routers entry must not equal --pixel-ip (${PIXEL_IP})"
    fi
  done
}

refuse_symlink() {
  local path="$1"
  [[ ! -L "${path}" ]] || die "Refusing to follow symlink: ${path}"
}

chown_if_root() {
  local owner="$1" group="$2" path="$3"
  if [[ "$(id -u)" -eq 0 ]]; then
    if [[ "${group}" == "root" ]] || getent group "${group}" >/dev/null 2>&1; then
      chown "${owner}:${group}" "${path}"
    else
      chown "${owner}" "${path}"
    fi
  fi
}

install_file_atomic() {
  local mode="$1" owner="$2" group="$3" src="$4" dest="$5"
  refuse_symlink "${dest}"
  local dest_dir tmp_file
  dest_dir="$(dirname "${dest}")"
  tmp_file="$(mktemp "${dest_dir}/.$(basename "${dest}").tmp.XXXXXX")"
  if ! cp -- "${src}" "${tmp_file}"; then
    rm -f "${tmp_file}"
    die "Failed to copy ${src} to ${dest}"
  fi
  chmod "${mode}" "${tmp_file}"
  chown_if_root "${owner}" "${group}" "${tmp_file}"
  mv -f "${tmp_file}" "${dest}"
}

verify_os() {
  [[ -r /etc/os-release ]] || die "/etc/os-release not found"
  # shellcheck disable=SC1091
  source /etc/os-release
  if [[ "${ALLOW_NON_DEBIAN_13}" -eq 0 ]]; then
    [[ "${ID:-}" == "debian" && "${VERSION_ID:-}" == "13" ]] \
      || die "Expected Debian 13 (trixie), found ID=${ID:-unknown} VERSION_ID=${VERSION_ID:-unknown}"
  fi
  log "Verified OS: ${PRETTY_NAME:-unknown}"
}

ensure_asterisk_user() {
  if [[ "$(id -u)" -ne 0 ]]; then
    if [[ "${ALLOW_NON_DEBIAN_13}" -eq 1 && "${CONFIG_ONLY}" -eq 1 ]]; then
      log "Non-root test mode: skipping asterisk system user/group creation"
      return
    fi
    die "bootstrap-container.sh must be run as root"
  fi
  if ! getent group asterisk >/dev/null 2>&1; then
    groupadd --system asterisk
  fi
  if ! getent passwd asterisk >/dev/null 2>&1; then
    useradd --system \
      --gid asterisk \
      --home-dir /var/lib/asterisk \
      --shell /usr/sbin/nologin \
      --comment "Asterisk PBX daemon" \
      asterisk
  fi
}

setup_secret_hierarchy() {
  local parent_dir
  parent_dir="$(dirname "${SECRETS_ROOT}")"
  refuse_symlink "${SECRETS_ROOT}"
  refuse_symlink "${SECRETS_ROOT}/asterisk"
  refuse_symlink "${SECRETS_ROOT}/callsvc"
  refuse_symlink "${SECRETS_ROOT}/gateway"
  refuse_symlink "${CALLSVC_STATE_DIR}"

  if [[ "$(id -u)" -eq 0 ]]; then
    install -d -m 0755 -o root -g root "${parent_dir}"
    # 0710 root:asterisk allows asterisk to traverse into secrets/asterisk without listing secrets/
    install -d -m 0710 -o root -g asterisk "${SECRETS_ROOT}"
    install -d -m 0750 -o root -g asterisk "${SECRETS_ROOT}/asterisk"
    install -d -m 0700 -o root -g root "${SECRETS_ROOT}/callsvc"
    install -d -m 0700 -o root -g root "${SECRETS_ROOT}/gateway"
    install -d -m 0700 -o root -g root "${CALLSVC_STATE_DIR}"
  else
    install -d -m 0755 "${parent_dir}"
    install -d -m 0710 "${SECRETS_ROOT}"
    install -d -m 0750 "${SECRETS_ROOT}/asterisk"
    install -d -m 0700 "${SECRETS_ROOT}/callsvc"
    install -d -m 0700 "${SECRETS_ROOT}/gateway"
    install -d -m 0700 "${CALLSVC_STATE_DIR}"
  fi

  # Create placeholder files ONLY if absent so re-runs never clobber live secrets.
  local ast_secret_files=(
    "ari_users.conf"
    "mobile_endpoints.conf"
    "gateway_voice.conf"
  )
  local f target
  for f in "${ast_secret_files[@]}"; do
    target="${SECRETS_ROOT}/asterisk/${f}"
    refuse_symlink "${target}"
    if [[ ! -e "${target}" ]]; then
      if [[ "${f}" == "gateway_voice.conf" ]]; then
        cat >"${target}" <<'EOF'
; Link Gateway off
EOF
      else
        cat >"${target}" <<EOF
; Managed outside git in ${target} (root:asterisk 0640).
; Populate credentials during service/device enrollment; never commit secrets to the repository.
EOF
      fi
    fi
    chown_if_root root asterisk "${target}"
    chmod 0640 "${target}"
  done

  log "Secret hierarchy verified at ${SECRETS_ROOT} (0710 root:asterisk traverse-only; callsvc and gateway 0700 root:root; asterisk includes 0640 root:asterisk)"
}

setup_gateway_tls() {
  local gw_dir="${SECRETS_ROOT}/gateway"
  local gw_crt="${gw_dir}/link.crt"
  local gw_key="${gw_dir}/link.key"
  local gw_pairing="${gw_dir}/pairing.json"
  local ast_dir="${SECRETS_ROOT}/asterisk"
  local ast_crt="${ast_dir}/gateway.crt"
  local ast_key="${ast_dir}/gateway.key"

  refuse_symlink "${gw_dir}"
  refuse_symlink "${gw_crt}"
  refuse_symlink "${gw_key}"
  refuse_symlink "${gw_pairing}"
  refuse_symlink "${ast_dir}"
  refuse_symlink "${ast_crt}"
  refuse_symlink "${ast_key}"

  # 1. Gateway listener TLS identity (link.crt + link.key, 0600 root:root).
  #    NEVER overwrite live keys; fail closed on partial state or orphaned pairing.
  if [[ -f "${gw_crt}" && -f "${gw_key}" ]]; then
    chown_if_root root root "${gw_crt}"
    chown_if_root root root "${gw_key}"
    chmod 0600 "${gw_crt}" "${gw_key}"
    log "Preserved existing Gateway TLS identity in ${gw_dir}"
  elif [[ -e "${gw_crt}" || -e "${gw_key}" ]]; then
    die "Incomplete Gateway TLS identity in ${gw_dir} (only one of link.crt/link.key exists); refusing to overwrite live keys"
  else
    if [[ -e "${gw_pairing}" ]]; then
      die "Found ${gw_pairing} without link.crt/link.key; refusing to generate a new Gateway TLS identity over an existing pairing"
    fi
    if [[ -e "${ast_crt}" || -e "${ast_key}" ]]; then
      die "Asterisk TLS files exist without the Gateway identity. Restore the original identity before continuing."
    fi
    if ! command -v openssl >/dev/null 2>&1; then
      if [[ "${CONFIG_ONLY}" -eq 1 ]]; then
        log "openssl not installed in --config-only mode; skipping fresh Gateway TLS key generation"
        return
      fi
      die "openssl is required to generate fresh Gateway TLS key/cert in ${gw_dir}"
    fi
    local tmp_key tmp_crt
    (
      umask 077
      tmp_key="$(mktemp "${gw_dir}/.link.key.tmp.XXXXXX")"
      tmp_crt="$(mktemp "${gw_dir}/.link.crt.tmp.XXXXXX")"
      trap 'rm -f "${tmp_key:-}" "${tmp_crt:-}"' EXIT
      openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
        -nodes -days 365 \
        -subj '/CN=Link Gateway' \
        -addext "subjectAltName=IP:${GATEWAY_BIND_IP}" \
        -keyout "${tmp_key}" -out "${tmp_crt}" >/dev/null 2>&1
      chmod 0600 "${tmp_key}" "${tmp_crt}"
      chown_if_root root root "${tmp_key}"
      chown_if_root root root "${tmp_crt}"
      mv -n "${tmp_key}" "${gw_key}"
      mv -n "${tmp_crt}" "${gw_crt}"
    )
    [[ -f "${gw_crt}" && -f "${gw_key}" ]] || die "Failed to install fresh Gateway TLS key/cert in ${gw_dir}"
    log "Generated fresh Gateway TLS identity in ${gw_dir} for IP ${GATEWAY_BIND_IP} (0600)"
  fi

  # 2. Asterisk SIP TLS cert/key copy (gateway.crt + gateway.key, 0640 root:asterisk).
  #    Uses the same pinned certificate as the Gateway listener; never overwrites live keys.
  if [[ -f "${ast_crt}" && -f "${ast_key}" ]]; then
    chown_if_root root asterisk "${ast_crt}"
    chown_if_root root asterisk "${ast_key}"
    chmod 0640 "${ast_crt}" "${ast_key}"
    if ! cmp -s "${gw_crt}" "${ast_crt}" || ! cmp -s "${gw_key}" "${ast_key}"; then
      die "Asterisk and Gateway TLS identities differ. Both have been preserved. Restore a matching pair before starting Link."
    fi
    log "Preserved existing Asterisk Gateway TLS files in ${ast_dir}"
  elif [[ -e "${ast_crt}" || -e "${ast_key}" ]]; then
    die "Incomplete Asterisk Gateway TLS files in ${ast_dir} (only one of gateway.crt/gateway.key exists); refusing to overwrite live keys"
  else
    (
      umask 077
      install_file_atomic 0640 root asterisk "${gw_crt}" "${ast_crt}"
      install_file_atomic 0640 root asterisk "${gw_key}" "${ast_key}"
    )
    log "Installed Asterisk Gateway TLS cert/key in ${ast_dir} (0640 root:asterisk)"
  fi
}

setup_selfhost_ari() {
  local users="${SECRETS_ROOT}/asterisk/ari_users.conf" json="${SECRETS_ROOT}/callsvc/ari.json"
  refuse_symlink "${json}"
  # setup_secret_hierarchy creates a comments-only include on a new guest.
  # A retry may find a configured pair. Never rotate one half independently.
  if [[ -e "${json}" ]]; then
    if [[ ! -s "${json}" ]] || ! grep -q '^password=' "${users}"; then
      die "Incomplete ARI credential pair"
    fi
  elif grep -q '^[^;[:space:]]' "${users}"; then
    die "ARI users exist without the call service credential. Restore the matching pair."
  else
    bash "${SCRIPT_DIR}/configure-callsvc-ari.sh" --no-reload \
      --ari-users-conf "${users}" --callsvc-ari-json "${json}"
  fi
}

install_packages() {
  export DEBIAN_FRONTEND=noninteractive
  log "Installing Debian 13 build and runtime dependencies for Asterisk ${ASTERISK_VERSION}"
  apt-get update -qq
  apt-get install -y --no-install-recommends \
    asterisk-core-sounds-en-g722 \
    autoconf \
    automake \
    build-essential \
    bzip2 \
    ca-certificates \
    curl \
    iproute2 \
    iputils-ping \
    libcap-dev \
    libcurl4-openssl-dev \
    libedit-dev \
    libnewt-dev \
    libopus-dev \
    libopusfile-dev \
    libspandsp-dev \
    libsqlite3-dev \
    libsrtp2-dev \
    libssl-dev \
    libtool \
    liburiparser-dev \
    libxml2-dev \
    libxslt1-dev \
    logrotate \
    openssl \
    patch \
    pkg-config \
    python3 \
    tar \
    uuid-dev \
    wget \
    xmlstarlet \
    zlib1g-dev
}

installed_asterisk_version() {
  if command -v asterisk >/dev/null 2>&1; then
    asterisk -V 2>/dev/null | awk '{print $2}' || true
  fi
}

install_verified_codec_opus() {
  if [[ "$(uname -m)" != "x86_64" ]]; then
    log "Skipping pinned codec_opus binary module on non-x86_64 architecture ($(uname -m))"
    return
  fi
  [[ -n "${CODEC_OPUS_VERSION:-}" && -n "${CODEC_OPUS_TARBALL_URL:-}" && -n "${CODEC_OPUS_TARBALL_SHA256:-}" ]] \
    || die "CODEC_OPUS_VERSION, CODEC_OPUS_TARBALL_URL, and CODEC_OPUS_TARBALL_SHA256 must be set in ${ENV_FILE}"

  local build_dir="$1"
  local opus_tarball="${build_dir}/codec_opus-${CODEC_OPUS_VERSION}-x86_64.tar.gz"
  local opus_extract="${build_dir}/codec_opus"

  log "Downloading pinned codec_opus ${CODEC_OPUS_VERSION} (x86_64)"
  curl -fsSL --proto '=https' --tlsv1.2 "${CODEC_OPUS_TARBALL_URL}" -o "${opus_tarball}"

  log "Verifying codec_opus SHA-256 checksum"
  printf '%s  %s\n' "${CODEC_OPUS_TARBALL_SHA256}" "${opus_tarball}" | sha256sum -c -

  mkdir -p "${opus_extract}"
  tar -xzf "${opus_tarball}" -C "${opus_extract}"
  local opus_dir="${opus_extract}/codec_opus-${CODEC_OPUS_VERSION}-x86_64"
  [[ -f "${opus_dir}/codec_opus.so" ]] || die "Expected ${opus_dir}/codec_opus.so after extraction"

  install -d -m 0755 -o root -g root /usr/lib/asterisk/modules
  install -m 0755 -o root -g root "${opus_dir}/codec_opus.so" /usr/lib/asterisk/modules/codec_opus.so
  if [[ -f "${opus_dir}/format_ogg_opus.so" ]]; then
    install -m 0755 -o root -g root "${opus_dir}/format_ogg_opus.so" /usr/lib/asterisk/modules/format_ogg_opus.so
  fi
  if [[ -f "${opus_dir}/manifest.xml" ]]; then
    install -m 0644 -o root -g root "${opus_dir}/manifest.xml" /usr/lib/asterisk/modules/codec_opus.manifest.xml
  fi
  install -d -m 0755 -o root -g root /var/lib/asterisk/documentation/thirdparty/codec_opus
  if [[ -f "${opus_dir}/codec_opus_config-en_US.xml" ]]; then
    install -m 0644 -o root -g root "${opus_dir}/codec_opus_config-en_US.xml" \
      /var/lib/asterisk/documentation/thirdparty/codec_opus_config-en_US.xml
  fi
  if [[ -f "${opus_dir}/LICENSE" ]]; then
    install -m 0644 -o root -g root "${opus_dir}/LICENSE" \
      /var/lib/asterisk/documentation/thirdparty/codec_opus/LICENSE
  fi
  if [[ -f "${opus_dir}/README" ]]; then
    install -m 0644 -o root -g root "${opus_dir}/README" \
      /var/lib/asterisk/documentation/thirdparty/codec_opus/README
  fi
  log "Installed checksum-verified codec_opus ${CODEC_OPUS_VERSION}"
}

build_and_install_asterisk() {
  local current
  current="$(installed_asterisk_version)"
  # On a self-hosted retry, make install may have succeeded but the separate
  # verified Opus download may have failed. A version match alone isn't enough.
  if [[ "${REBUILD}" -eq 0 && "${current}" == "${ASTERISK_VERSION}" &&
        ( -z "${HOME_LAN}" || -s /usr/lib/asterisk/modules/codec_opus.so ) ]]; then
    log "Asterisk ${ASTERISK_VERSION} already installed; skipping source build"
    return
  fi

  local build_dir tarball
  build_dir="$(mktemp -d /tmp/link-asterisk-build.XXXXXX)"
  trap 'rm -rf "${build_dir:-}"' EXIT
  tarball="${build_dir}/asterisk-${ASTERISK_VERSION}.tar.gz"

  log "Downloading Asterisk ${ASTERISK_VERSION} from official upstream"
  curl -fsSL --proto '=https' --tlsv1.2 "${ASTERISK_TARBALL_URL}" -o "${tarball}"

  log "Verifying SHA-256 checksum"
  printf '%s  %s\n' "${ASTERISK_TARBALL_SHA256}" "${tarball}" | sha256sum -c -

  tar -xzf "${tarball}" -C "${build_dir}"
  local src_dir="${build_dir}/asterisk-${ASTERISK_VERSION}"
  [[ -d "${src_dir}" ]] || die "Expected source directory ${src_dir} after extraction"

  pushd "${src_dir}" >/dev/null
  log "Configuring Asterisk ${ASTERISK_VERSION} (bundled pjproject/PJSIP and jansson)"
  ./configure \
    --with-jansson-bundled \
    --with-pjproject-bundled \
    --disable-xmldoc

  make menuselect.makeopts
  # Ensure PJSIP, ARI, and HD voice codecs are enabled using Asterisk 22 module names.
  # (Legacy chan_sip was removed upstream in Asterisk 21 and is absent from the 22.x source tree.)
  local menuselect_args=(
    --disable BUILD_NATIVE
    --disable app_voicemail
    --disable codec_opus
    --enable chan_pjsip
    --enable res_pjsip
    --enable res_ari
    --enable codec_g722
    --enable codec_alaw
    --enable res_format_attr_opus
  )
  menuselect/menuselect "${menuselect_args[@]}" menuselect.makeopts

  local jobs
  jobs="$(nproc 2>/dev/null || echo 2)"
  log "Compiling Asterisk ${ASTERISK_VERSION} with ${jobs} jobs"
  make -j"${jobs}"
  make install
  install_verified_codec_opus "${build_dir}"
  ldconfig
  popd >/dev/null

  rm -rf "${build_dir}"
  trap - EXIT
}

install_asterisk_config() {
  [[ -d "${CONFIG_DIR}" ]] || die "Config directory not found: ${CONFIG_DIR}"

  if [[ "$(id -u)" -eq 0 ]]; then
    install -d -m 0750 -o root -g asterisk "${ASTERISK_ETC}"
  else
    install -d -m 0750 "${ASTERISK_ETC}"
  fi
  local runtime_dirs=(
    "${RUNTIME_PREFIX}/var/cache/asterisk"
    "${RUNTIME_PREFIX}/var/lib/asterisk"
    "${RUNTIME_PREFIX}/var/log/asterisk"
    "${RUNTIME_PREFIX}/var/run/asterisk"
    "${RUNTIME_PREFIX}/var/spool/asterisk"
    "${RUNTIME_PREFIX}/var/spool/asterisk/recording"
  )
  local d
  for d in "${runtime_dirs[@]}"; do
    if [[ "$(id -u)" -eq 0 ]]; then
      install -d -m 0750 -o asterisk -g asterisk "${d}"
    else
      install -d -m 0750 "${d}"
    fi
  done

  local conf base installed=0 gw_transport_installed=0
  for conf in "${CONFIG_DIR}/"*.conf; do
    [[ -f "${conf}" ]] || continue
    base="$(basename "${conf}")"
    if [[ "${base}" == "gateway_transport.conf" ]]; then
      # Canonical Pixel pjsip.conf includes /etc/link/secrets/asterisk/gateway_transport.conf.
      install_file_atomic 0640 root asterisk "${conf}" "${SECRETS_ROOT}/asterisk/gateway_transport.conf"
      gw_transport_installed=1
      installed=$((installed + 1))
      continue
    fi
    install_file_atomic 0640 root asterisk "${conf}" "${ASTERISK_ETC}/${base}"
    installed=$((installed + 1))
  done
  [[ "${installed}" -gt 0 ]] || die "No .conf files found in ${CONFIG_DIR}"

  [[ "${gw_transport_installed}" -eq 1 ]] || die "Missing gateway_transport.conf"

  # Ensure Asterisk can find Debian's G.722 core sounds if installed under /usr/share/asterisk/sounds
  if [[ -d /usr/share/asterisk/sounds && ! -e "${RUNTIME_PREFIX}/var/lib/asterisk/sounds" ]]; then
    ln -s /usr/share/asterisk/sounds "${RUNTIME_PREFIX}/var/lib/asterisk/sounds"
  fi

  log "Installed ${installed} Asterisk config files (etc=${ASTERISK_ETC}, gateway_transport=${gw_transport_installed})"
}

install_systemd_unit() {
  install -d -m 0755 "$(dirname "${SYSTEMD_UNIT}")"
  cat >"${SYSTEMD_UNIT}" <<'EOF'
[Unit]
Description=Link Asterisk PBX (PJSIP + local ARI)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=asterisk
Group=asterisk
RuntimeDirectory=asterisk
RuntimeDirectoryMode=0750
ExecStart=/usr/sbin/asterisk -f -C /etc/asterisk/asterisk.conf
ExecReload=/usr/sbin/asterisk -rx "core reload"
Restart=on-failure
RestartSec=3
LimitNOFILE=16384
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=full
ProtectHome=yes
ReadWritePaths=/var/cache/asterisk /var/lib/asterisk /var/log/asterisk /var/run/asterisk /var/spool/asterisk

[Install]
WantedBy=multi-user.target
EOF
  chmod 0644 "${SYSTEMD_UNIT}"
  log "Installed systemd unit at ${SYSTEMD_UNIT}"

  # ifupdown2's networking.service (Debian 13 template) isn't ordered before
  # network-online.target, so that target can be reached while eth0 has no
  # address yet. Asterisk then starts too early, link-gateway-tls (bound to the
  # container's address) never listens, and it can't be bound again on reload.
  local online_dropin
  online_dropin="$(dirname "${SYSTEMD_UNIT}")/networking.service.d/link-network-online.conf"
  install -d -m 0755 "$(dirname "${online_dropin}")"
  cat >"${online_dropin}" <<'EOF'
[Unit]
Before=network.target network-online.target
EOF
  chmod 0644 "${online_dropin}"
  log "Installed network-online ordering at ${online_dropin}"

  install -d -m 0755 "$(dirname "${CALLSVC_SYSTEMD_UNIT}")"
  cat >"${CALLSVC_SYSTEMD_UNIT}" <<'EOF'
[Unit]
Description=Link call service (ARI, device enrollment, push, call state, Pixel Gateway)
After=network-online.target asterisk.service
Wants=network-online.target asterisk.service

[Service]
Type=simple
User=root
Group=root
RuntimeDirectory=link-callsvc
RuntimeDirectoryMode=0700
StateDirectory=link-callsvc
StateDirectoryMode=0700
ExecStart=/usr/local/bin/link-callsvc serve --voice-route=pixel --sms-route=pixel
Restart=always
RestartSec=2
LimitNOFILE=8192
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ProtectHome=yes
ReadWritePaths=/var/lib/link-callsvc /run/link-callsvc /etc/link/secrets/asterisk -/etc/link/secrets/gateway

[Install]
WantedBy=multi-user.target
EOF
  chmod 0644 "${CALLSVC_SYSTEMD_UNIT}"
  log "Installed systemd unit at ${CALLSVC_SYSTEMD_UNIT}"
  install_callsvc_phones_not_home
  install_callsvc_gateway_dropins
}

# Phone management's not-home list in its own drop-in, apart from the Gateway's
# (gateway.conf, tailscale.conf), so rewriting those never loses it. Without it
# link-callsvc runs, but the apps can't add phones (they fail closed).
install_callsvc_phones_not_home() {
  local dropin
  dropin="${CALLSVC_SYSTEMD_UNIT}.d/phones-not-home.conf"
  if [[ -z "${LINK_PHONES_NOT_HOME:-}" ]]; then
    log "LINK_PHONES_NOT_HOME is empty; leaving ${dropin} as it is (the apps can't add phones without it)"
    return
  fi
  [[ "${LINK_PHONES_NOT_HOME}" =~ ^(none|[0-9.]+(,[0-9.]+)*)$ ]] \
    || die "LINK_PHONES_NOT_HOME must be none or IPv4 addresses separated by commas"
  install -d -m 0755 "$(dirname "${dropin}")"
  printf '[Service]\nEnvironment=LINK_PHONES_NOT_HOME=%s\n' "${LINK_PHONES_NOT_HOME}" >"${dropin}"
  chmod 0644 "${dropin}"
  log "Installed phone management's not-home list at ${dropin}"
}

# Optional Pixel Gateway startup drop-ins. Only written when --pixel-ip or
# --tailscale-routers is explicitly supplied so routine updates preserve live drop-ins.
install_callsvc_gateway_dropins() {
  local dropin_dir="${CALLSVC_SYSTEMD_UNIT}.d"
  if [[ -n "${HOME_LAN}" ]]; then
    local network="${dropin_dir}/network.conf"
    refuse_symlink "${network}"
    install -d -m 0755 "${dropin_dir}"
    cat >"${network}" <<EOF
[Service]
Environment=LINK_HOME_LAN=${HOME_LAN}
Environment=LINK_DIALING_PROFILE=${LINK_DIALING_PROFILE}
Environment=LINK_API_BASE_URL=https://${GATEWAY_BIND_IP}:8443
Environment=LINK_GATEWAY_BIND_IP=${GATEWAY_BIND_IP}
Environment=LINK_SETUP_LISTEN=${GATEWAY_BIND_IP}:80
EOF
    chmod 0644 "${network}"
  fi
  if [[ -n "${PIXEL_IP}" ]]; then
    local gw_dropin="${dropin_dir}/gateway.conf"
    refuse_symlink "${gw_dropin}"
    install -d -m 0755 "${dropin_dir}"
    cat >"${gw_dropin}" <<EOF
[Service]
ExecStart=
ExecStart=/usr/local/bin/link-callsvc serve --voice-route=pixel --sms-route=pixel --pixel-ip=${PIXEL_IP}
ReadWritePaths=/etc/link/secrets/gateway
EOF
    chmod 0644 "${gw_dropin}"
    log "Installed Pixel Gateway startup drop-in at ${gw_dropin}"
  fi

  if [[ -n "${TAILSCALE_ROUTERS}" ]]; then
    local ts_dropin="${dropin_dir}/tailscale.conf"
    refuse_symlink "${ts_dropin}"
    install -d -m 0755 "${dropin_dir}"
    printf '[Service]\nEnvironment=LINK_TAILSCALE_ROUTERS=%s\n' "${TAILSCALE_ROUTERS}" >"${ts_dropin}"
    chmod 0644 "${ts_dropin}"
    log "Installed Gateway Tailscale router drop-in at ${ts_dropin}"
  fi
}

install_logrotate_config() {
  install -d -m 0755 "$(dirname "${LOGROTATE_FILE}")"
  cat >"${LOGROTATE_FILE}" <<'EOF'
/var/log/asterisk/messages /var/log/asterisk/security {
    weekly
    maxsize 20M
    rotate 4
    missingok
    notifempty
    compress
    delaycompress
    sharedscripts
    postrotate
        /usr/sbin/asterisk -rx 'logger reload' >/dev/null 2>&1 || true
    endscript
}
EOF
  chmod 0644 "${LOGROTATE_FILE}"
  log "Installed logrotate policy at ${LOGROTATE_FILE}"
}

start_asterisk_service() {
  if [[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1; then
    systemctl daemon-reload
    systemctl enable asterisk.service
    systemctl restart asterisk.service
    log "Asterisk service enabled and started via systemd"
    # install-guest.sh prepares WhatsApp and the first call service start.
    if [[ -n "${HOME_LAN}" ]]; then return; fi
    if [[ -x /usr/local/bin/link-callsvc \
       && -r "${SECRETS_ROOT}/callsvc/ari.json" \
       && -r "${SECRETS_ROOT}/gateway/link.crt" \
       && -r "${SECRETS_ROOT}/gateway/link.key" ]]; then
      local callsvc_exec callsvc_env
      callsvc_exec="$(systemctl show -p ExecStart --value link-callsvc.service 2>/dev/null || true)"
      callsvc_env="$(systemctl show -p Environment --value link-callsvc.service 2>/dev/null || true)"
      if grep -qE -- '--pixel-ip=[^[:space:];]+' <<<"${callsvc_exec}" \
         && { grep -qE '(^|[[:space:]])LINK_TAILSCALE_ROUTERS=[^[:space:]]+' <<<"${callsvc_env}" \
              || grep -qE -- '--tailscale-router(=|[[:space:]])[^[:space:];]+' <<<"${callsvc_exec}"; }; then
        systemctl enable link-callsvc.service
        systemctl restart link-callsvc.service
        log "link-callsvc service enabled and started via systemd"
      else
        log "Skipping link-callsvc.service start: configure --pixel-ip (gateway.conf) and LINK_TAILSCALE_ROUTERS (tailscale.conf) first"
      fi
    fi
  else
    log "systemd not active in this environment; skipping systemctl start"
  fi
}

main() {
  parse_args "$@"

  [[ -r "${ENV_FILE}" ]] || die "Env file not readable: ${ENV_FILE}"
  # shellcheck source=deploy/asterisk.defaults
  source "${ENV_FILE}"

  if [[ -z "${GATEWAY_BIND_IP}" ]]; then
    GATEWAY_BIND_IP="${LINK_GATEWAY_BIND_IP:-10.42.0.66}"
  fi
  if [[ -n "${HOME_LAN}" ]]; then
    local excluded
    [[ "${LINK_DIALING_PROFILE:-}" =~ ^(nl-generic|nl-odido|be-generic)$ ]] || die "Invalid dialing profile"
    excluded="$(python3 "${SCRIPT_DIR}/lan.py" "${HOME_LAN}" "${GATEWAY_BIND_IP}" "${ROUTER}" "${PIXEL_IP}" "${TAILSCALE_ROUTERS}")"
    [[ "${HOME_LAN}" == "${LAN_CIDR}" && "${GATEWAY_BIND_IP}" == "${LINK_GATEWAY_BIND_IP}" &&
       "${excluded}" == "${LINK_PHONES_NOT_HOME}" && "${excluded}" == "${TAILSCALE_ROUTERS}" ]] \
      || die "Home LAN, server and router exclusions must match the rendered settings"
    if ! grep -Fxq "permit=${HOME_LAN}" "${CONFIG_DIR}/pjsip.conf" ||
       ! grep -Fxq "local_net=${HOME_LAN}" "${CONFIG_DIR}/gateway_transport.conf"; then
      die "Asterisk configuration does not match the home LAN"
    fi
  else
    [[ -z "${ROUTER}" ]] || die "--router requires --home-lan"
    validate_gateway_bind_ip "${GATEWAY_BIND_IP}"
    if [[ -n "${PIXEL_IP}" ]]; then validate_pixel_ip "${PIXEL_IP}"; fi
    if [[ -n "${TAILSCALE_ROUTERS}" ]]; then validate_tailscale_routers "${TAILSCALE_ROUTERS}"; fi
  fi
  grep -Fxq "bind=${GATEWAY_BIND_IP}:5061" "${CONFIG_DIR}/gateway_transport.conf" \
    || die "Gateway certificate address must match gateway_transport.conf"

  verify_os
  ensure_asterisk_user
  setup_secret_hierarchy

  if [[ "${CONFIG_ONLY}" -eq 0 ]]; then
    install_packages
    build_and_install_asterisk
  else
    log "Running in --config-only mode (skipping apt and Asterisk source build)"
  fi

  setup_gateway_tls
  if [[ -n "${HOME_LAN}" ]]; then setup_selfhost_ari; fi
  install_asterisk_config
  install_systemd_unit
  install_logrotate_config

  if [[ "${CONFIG_ONLY}" -eq 0 ]]; then
    start_asterisk_service
  fi

  log "Bootstrap complete."
}

main "$@"
