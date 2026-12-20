#!/usr/bin/env bash
# Provision or update link-ai: the unprivileged Debian 13 LXC on Proxmox that turns
# call recordings into transcripts and summaries with local models on the
# Radeon 8060S (Vulkan). Run as root on the Proxmox node. docs/ai-container.md explains it.
#
# Guarantees:
# - Always an UNPRIVILEGED container, tagged link-ai; refuses any other guest.
# - Never changes the host's network, firewall, storage pools or other guests.
#   The only host resource it hands in is the GPU's render node (/dev/dri/renderD128).
# - DHCP with a deterministic MAC (02:4c:49:4e + CTID). link-ai serves nothing:
#   it connects out to Link, so nothing depends on its address.
# - Models live on their own mount point with backup=0, so PBS backups stay small.

set -euo pipefail

CTID=""
HOSTNAME="link-ai"
TAG="link-ai"
BRIDGE="vmbr0"
VLAN=""
CREATE_ONLY=0
STORAGE="local-zfs"
TEMPLATE=""
MEMORY_MB="24576"
SWAP_MB="0"
CORES="8"
DISK_GB="24"
MODELS_GB="80"
MODELS_DIR="/var/lib/link-ai/models"
RENDER_NODE="/dev/dri/renderD128"
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: provision-ai-lxc.sh [options]

Creates (or checks) the link-ai container on Proxmox with GPU access for local
speech-to-text and summaries. Run as root on the Proxmox node.

Options:
  --ctid <id>        Proxmox CTID (required)
  --create-only      Refuse every existing CT, including link-ai
  --bridge <name>    Linux bridge for DHCP (default: vmbr0)
  --vlan <tag>       Optional VLAN tag (1..4094)
  --storage <pool>   Storage for rootfs and models (default: local-zfs)
  --template <volid> Debian 13 template (default: newest debian-13 in vztmpl storage)
  --memory <mb>      Memory limit in MiB (default: 24576). Models on the GPU use
                     host memory outside this limit while a job runs.
  --cores <n>        vCPU cores (default: 8)
  --disk <gb>        Root disk in GiB (default: 24)
  --models <gb>      Model disk in GiB, mounted at /var/lib/link-ai/models, no backup (default: 80)
  --dry-run          Print what would run without changing the host
  -h, --help         Show this help
EOF
}

log() { printf '[link-ai-provision] %s\n' "$*"; }
# The AI installer maps preflight exit codes to safe advice without
# reading this script's output or any of the programs it runs.
die() { printf '[link-ai-provision] ERROR: %s\n' "$1" >&2; exit "${2:-1}"; }

run_cmd() {
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    printf '[dry-run]'; printf ' %q' "$@"; printf '\n'
  else
    "$@"
  fi
}

positive_int() { [[ "$2" =~ ^[1-9][0-9]*$ ]] || die "$1 must be a positive integer (got: $2)"; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --ctid) CTID="$2"; shift 2 ;;
    --create-only) CREATE_ONLY=1; shift ;;
    --bridge) BRIDGE="$2"; shift 2 ;;
    --vlan) VLAN="$2"; shift 2 ;;
    --storage) STORAGE="$2"; shift 2 ;;
    --template) TEMPLATE="$2"; shift 2 ;;
    --memory) MEMORY_MB="$2"; shift 2 ;;
    --cores) CORES="$2"; shift 2 ;;
    --disk) DISK_GB="$2"; shift 2 ;;
    --models) MODELS_GB="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "Unknown option: $1 (see --help)" ;;
  esac
done

for v in CTID MEMORY_MB CORES DISK_GB MODELS_GB; do positive_int "${v}" "${!v}"; done
[[ "${BRIDGE}" =~ ^[a-zA-Z][a-zA-Z0-9._-]{0,14}$ ]] || die "Invalid bridge"
if [[ -n "${VLAN}" ]]; then
  [[ "${VLAN}" =~ ^[1-9][0-9]{0,3}$ ]] || die "Invalid VLAN"
  (( VLAN <= 4094 )) || die "Invalid VLAN"
fi
for c in pct pvesm pveversion; do command -v "${c}" >/dev/null 2>&1 || die "Run this on the Proxmox node (missing ${c})"; done
# Linux DRM renderD128 must be major 226, minor 128, even if the path is a symlink.
[[ "$(LC_ALL=C stat -Lc '%F %t:%T' "${RENDER_NODE}")" == 'character special file e2:80' ]] || die "Missing or unexpected ${RENDER_NODE}" 10

MAC_ADDR="$(printf '02:4c:49:4e:%02x:%02x' $(( (CTID >> 8) & 0xff )) $(( CTID & 0xff )))"

# Same Debian version characters as deploy/install.py. The AI preview and
# creation both use this check, including for a supplied template volume.
template_pattern='^[A-Za-z][A-Za-z0-9._-]*:vztmpl/debian-13-standard_[0-9][0-9.+~-]*_amd64\.tar\.(zst|xz|gz)$'
if [[ -z "${TEMPLATE}" ]]; then
  while IFS= read -r pool; do
    TEMPLATE="$(pvesm list "${pool}" --content vztmpl 2>/dev/null | awk 'NR>1 {print $1}' | grep -E "$template_pattern" | sort -V | tail -n 1 || true)"
    [[ -n "${TEMPLATE}" ]] && break
  done < <(pvesm status --content vztmpl 2>/dev/null | awk 'NR>1 && $3=="active" {print $1}')
  [[ -n "${TEMPLATE}" ]] || die "No Debian 13 template found; download debian-13-standard or pass --template" 11
fi
[[ "$TEMPLATE" =~ $template_pattern ]] || die "Expected a Debian 13 standard amd64 template volume" 11

has_tag() {
  pct config "${CTID}" | awk -v tag="${TAG}" '/^tags:/ { sub(/^tags:[[:space:]]*/, ""); n = split($0, p, /[;,[:space:]]+/); for (i = 1; i <= n; i++) if (p[i] == tag) f = 1 } END { exit(f ? 0 : 1) }'
}

if pct status "${CTID}" >/dev/null 2>&1; then
  [[ "${CREATE_ONLY}" -eq 0 ]] || die "CT ${CTID} already exists. Refusing to reuse it." 12
  has_tag || die "CTID ${CTID} exists and is not tagged ${TAG}. Refusing to touch another guest."
  pct config "${CTID}" | grep -E '^unprivileged:[[:space:]]*1$' >/dev/null || die "CTID ${CTID} is not unprivileged. Refusing."
  log "CT ${CTID} (${HOSTNAME}) exists and is ours; checking its GPU access only."
else
  log "Creating CT ${CTID} (${HOSTNAME}) from ${TEMPLATE} on ${STORAGE}: ${CORES} cores, ${MEMORY_MB} MiB, ${DISK_GB} GiB root, ${MODELS_GB} GiB models (no backup), MAC ${MAC_ADDR}"
  run_cmd pct create "${CTID}" "${TEMPLATE}" \
    --hostname "${HOSTNAME}" \
    --unprivileged 1 \
    --ostype debian \
    --cores "${CORES}" \
    --memory "${MEMORY_MB}" \
    --swap "${SWAP_MB}" \
    --rootfs "${STORAGE}:${DISK_GB}" \
    --mp0 "${STORAGE}:${MODELS_GB},mp=${MODELS_DIR},backup=0" \
    --net0 "name=eth0,bridge=${BRIDGE},hwaddr=${MAC_ADDR},ip=dhcp,firewall=0${VLAN:+,tag=${VLAN}}" \
    --features "nesting=1,keyctl=0" \
    --onboot 1 \
    --tags "${TAG}" \
    --description "Link AI: local transcripts and summaries of Link calls (docs/ai-container.md). Serves nothing; connects out to Link."
  if [[ "${DRY_RUN}" -eq 0 ]]; then
    has_tag || die "Created CT ${CTID} lacks the link-ai tag"
    pct config "${CTID}" | grep -x 'unprivileged: 1' >/dev/null || die "Created CT ${CTID} is not unprivileged"
  fi
fi

# Debian 13's systemd 257 needs nesting in an unprivileged container (tmp.mount,
# run-lock.mount and service sandboxing fail without it). Proxmox's own default.
if [[ "${DRY_RUN}" -eq 0 ]] && ! pct config "${CTID}" | grep -E '^features:.*nesting=1' >/dev/null; then
  log "Turning on nesting for CT ${CTID} (systemd 257)"
  pct set "${CTID}" --features "nesting=1,keyctl=0"
  [[ "$(pct status "${CTID}")" == *running* ]] && pct reboot "${CTID}"
fi

# The render node is handed in owned by the container's own render group, so the
# link-ai service needs no root. The group id is read inside the container.
if [[ "${DRY_RUN}" -eq 1 ]]; then
  run_cmd pct start "${CTID}"
  run_cmd pct set "${CTID}" --dev0 "${RENDER_NODE},gid=<render gid in CT>,mode=0660"
  exit 0
fi

[[ "$(pct status "${CTID}")" == *running* ]] || pct start "${CTID}"
for _ in $(seq 1 30); do
  pct exec "${CTID}" -- true 2>/dev/null && break
  sleep 1
done
render_gid="$(pct exec "${CTID}" -- getent group render | cut -d: -f3)"
positive_int "render gid in CT ${CTID}" "${render_gid}"
want="${RENDER_NODE},gid=${render_gid},mode=0660"
if [[ "$(pct config "${CTID}" | awk '/^dev0:/ {print $2}')" != "${want}" ]]; then
  log "Handing ${RENDER_NODE} to CT ${CTID} as group render (${render_gid}); restarting it"
  pct set "${CTID}" --dev0 "${want}"
  pct reboot "${CTID}"
  for _ in $(seq 1 30); do
    pct exec "${CTID}" -- true 2>/dev/null && break
    sleep 1
  done
fi

pct exec "${CTID}" -- test -c "${RENDER_NODE}" || die "CT ${CTID} does not see ${RENDER_NODE}"
# Nothing should reach link-ai from the network: it connects out only.
pct exec "${CTID}" -- sh -c 'systemctl disable --now ssh.socket ssh.service 2>/dev/null || true; systemctl disable --now postfix 2>/dev/null || true'
log "CT ${CTID} is up with ${RENDER_NODE}. Next: deploy/ai/bootstrap.sh inside it (docs/ai-container.md)."
