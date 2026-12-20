#!/usr/bin/env bash
# Run from a trusted checkout or a verified Link release on the Proxmox node.
set -euo pipefail
command -v python3 >/dev/null || { echo 'Link needs Python 3 on this Proxmox node.' >&2; exit 1; }
exec python3 -EsB "$(dirname -- "${BASH_SOURCE[0]}")/install.py" "$@"
