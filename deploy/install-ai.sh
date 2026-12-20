#!/usr/bin/env bash
# Separate, opt-in post-install step. Never invoked by the Link server installer.
set -euo pipefail
umask 077
export LC_ALL=C
exec python3 -I -B "$(dirname "${BASH_SOURCE[0]}")/ai/install.py" "$@"
