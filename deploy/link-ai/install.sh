#!/usr/bin/env bash
# Install or upgrade link-ai-worker, its systemd unit and config inside the link-ai
# container from the Proxmox node using pct push. See docs/transcripts.md.
#
# Safety:
# - Refuses any CTID not tagged link-ai or not unprivileged.
# - Never prints or logs the worker token.
# - Never overwrites an existing /etc/link-ai/worker.env unless --env is given.
# - Supports --dry-run to preview every pct push / pct exec command.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UNIT_SRC="${SCRIPT_DIR}/link-ai-worker.service"
ENV_EXAMPLE="${SCRIPT_DIR}/worker.env.example"

CTID=""
TAG="link-ai"
BINARY=""
ENV_FILE=""
TOKEN_FILE=""
NO_START=0
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: install.sh --binary <path> [options]

Pushes link-ai-worker, its systemd unit and configuration into the link-ai
container using pct push. Run as root on the Proxmox node.

Options:
  --binary <path>      Compiled Linux amd64 link-ai-worker binary (required)
  --ctid <id>          Proxmox CTID (required)
  --env <path>         Local worker.env file to push to /etc/link-ai/worker.env
                       (if omitted, installs worker.env.example only when missing)
  --token-file <path>  Local file holding the worker bearer token; pushed to
                       root-only /etc/link-ai/worker-token (mode 0600)
  --no-start           Install files and reload systemd without starting the service
  --dry-run            Print what would run without changing the container
  -h, --help           Show this help
EOF
}

log() { printf '[link-ai-install] %s\n' "$*"; }
die() { printf '[link-ai-install] ERROR: %s\n' "$*" >&2; exit 1; }

run_cmd() {
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    printf '[dry-run]'; printf ' %q' "$@"; printf '\n'
  else
    "$@"
  fi
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --binary) BINARY="${2:-}"; shift 2 ;;
    --ctid) CTID="${2:-}"; shift 2 ;;
    --env) ENV_FILE="${2:-}"; shift 2 ;;
    --token-file) TOKEN_FILE="${2:-}"; shift 2 ;;
    --no-start) NO_START=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "Unknown option: $1 (see --help)" ;;
  esac
done

[[ "${CTID}" =~ ^[1-9][0-9]*$ ]] || die "--ctid must be a positive integer (got: ${CTID})"
[[ -n "${BINARY}" ]] || die "--binary is required (see --help)"
[[ -f "${BINARY}" ]] || die "Binary not found: ${BINARY}"
[[ -f "${UNIT_SRC}" ]] || die "Unit file not found: ${UNIT_SRC}"
[[ -f "${ENV_EXAMPLE}" ]] || die "Example env file not found: ${ENV_EXAMPLE}"
if [[ -n "${ENV_FILE}" && ! -f "${ENV_FILE}" ]]; then
  die "Env file not found: ${ENV_FILE}"
fi
if [[ -n "${TOKEN_FILE}" ]]; then
  [[ -f "${TOKEN_FILE}" ]] || die "Token file not found: ${TOKEN_FILE}"
  [[ -s "${TOKEN_FILE}" ]] || die "Token file is empty: ${TOKEN_FILE}"
fi

command -v pct >/dev/null 2>&1 || die "Run this on the Proxmox node (missing pct)"

has_tag() {
  pct config "${CTID}" | awk -v tag="${TAG}" '
    /^tags:/ {
      sub(/^tags:[[:space:]]*/, "")
      n = split($0, p, /[;,[:space:]]+/)
      for (i = 1; i <= n; i++) if (p[i] == tag) f = 1
    }
    END { exit(f ? 0 : 1) }
  '
}

pct status "${CTID}" >/dev/null 2>&1 || die "CT ${CTID} does not exist"
has_tag || die "CT ${CTID} is not tagged ${TAG}. Refusing to touch another guest."
pct config "${CTID}" | grep -E '^unprivileged:[[:space:]]*1$' >/dev/null || die "CT ${CTID} is not unprivileged. Refusing."
[[ "$(pct status "${CTID}")" == *running* ]] || die "CT ${CTID} is not running; start it first"

log "Preparing directories inside CT ${CTID}"
run_cmd pct exec "${CTID}" -- install -d -m 0755 -o root -g root /etc/link-ai
run_cmd pct exec "${CTID}" -- install -d -m 0750 -o link-ai -g link-ai /var/lib/link-ai/work
run_cmd pct exec "${CTID}" -- install -d -m 0700 -o link-ai -g link-ai /var/lib/link-ai/.cache

log "Pushing link-ai-worker binary to /usr/local/bin/link-ai-worker"
run_cmd pct push "${CTID}" "${BINARY}" /usr/local/bin/link-ai-worker.new --perms 0755 --user 0 --group 0
run_cmd pct exec "${CTID}" -- mv -f /usr/local/bin/link-ai-worker.new /usr/local/bin/link-ai-worker

log "Pushing systemd unit to /etc/systemd/system/link-ai-worker.service"
run_cmd pct push "${CTID}" "${UNIT_SRC}" /etc/systemd/system/link-ai-worker.service --perms 0644 --user 0 --group 0

if [[ -n "${ENV_FILE}" ]]; then
  log "Pushing worker config to /etc/link-ai/worker.env"
  run_cmd pct push "${CTID}" "${ENV_FILE}" /etc/link-ai/worker.env --perms 0644 --user 0 --group 0
else
  if pct exec "${CTID}" -- test -f /etc/link-ai/worker.env; then
    log "Keeping existing /etc/link-ai/worker.env (pass --env to replace it)"
  else
    log "Installing example config at /etc/link-ai/worker.env (edit LINK_AI_URL and LINK_AI_PIN)"
    run_cmd pct push "${CTID}" "${ENV_EXAMPLE}" /etc/link-ai/worker.env --perms 0644 --user 0 --group 0
  fi
fi

if [[ -n "${TOKEN_FILE}" ]]; then
  log "Pushing worker token to root-only /etc/link-ai/worker-token (0600)"
  run_cmd pct push "${CTID}" "${TOKEN_FILE}" /etc/link-ai/worker-token --perms 0600 --user 0 --group 0
fi

log "Reloading systemd in CT ${CTID}"
run_cmd pct exec "${CTID}" -- systemctl daemon-reload

if [[ "${NO_START}" -eq 1 ]]; then
  log "Done (--no-start set; service not started)."
  exit 0
fi

if [[ "${DRY_RUN}" -eq 1 ]]; then
  run_cmd pct exec "${CTID}" -- systemctl enable link-ai-worker.service
  run_cmd pct exec "${CTID}" -- systemctl restart link-ai-worker.service
  log "Dry run complete."
  exit 0
fi

ready=1
if ! pct exec "${CTID}" -- test -s /etc/link-ai/worker-token; then
  log "Not starting yet: /etc/link-ai/worker-token is missing (pass --token-file or write it mode 0600)."
  ready=0
fi
if pct exec "${CTID}" -- grep -qE 'REPLACE_WITH_(43_CHARACTER_PIN|LINK_LAN_IP)' /etc/link-ai/worker.env 2>/dev/null; then
  log "Not starting yet: /etc/link-ai/worker.env still has a placeholder URL or pin."
  ready=0
fi

if [[ "${ready}" -eq 1 ]]; then
  log "Enabling and restarting link-ai-worker.service"
  run_cmd pct exec "${CTID}" -- systemctl enable link-ai-worker.service
  run_cmd pct exec "${CTID}" -- systemctl restart link-ai-worker.service
  log "Service started. Check logs: pct exec ${CTID} -- journalctl -u link-ai-worker -f"
else
  log "Files installed. Once config and token are in place, start with:"
  log "  pct exec ${CTID} -- systemctl enable --now link-ai-worker.service"
fi
