#!/usr/bin/env bash
# Executed under flock in the private, checksum-verified guest staging directory.
set +xv
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export DEBIAN_FRONTEND=noninteractive

die() { printf 'Link guest setup stopped: %s\n' "$*" >&2; exit 1; }
[[ "$(id -u)" == 0 && "$(systemd-detect-virt --container)" == lxc ]] || die "Expected an LXC guest"
awk '$1 == 0 && $2 > 0 {ok=1} END {exit !ok}' /proc/self/uid_map || die "Expected an unprivileged guest"
# shellcheck source=/dev/null
source /etc/os-release
[[ "$ID" == debian && "$VERSION_ID" == 13 && "$(uname -m)" == x86_64 ]] || die "Expected Debian 13 amd64"
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

lan="$1" server="$2" router="$3" phone="$4" routers="$5" tag="$6" whatsapp="$7"
[[ "$tag" =~ ^link-setup-[a-f0-9]{20}$ && "$whatsapp" =~ ^[01]$ ]] || die "Invalid installation settings"

build() (
  local module="$1" main="$2" output="$PWD/link-$1" toolchain
  [[ ! -f "$output" ]] || return 0
  cd "src/$module"
  toolchain="$(awk '$1=="toolchain" {print $2}' go.mod)"
  [[ "$toolchain" =~ ^go[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "Missing Go toolchain pin"
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOTOOLCHAIN="$toolchain" \
    go build -tags=link_selfhost -mod=readonly -trimpath -buildvcs=false -o "$output" "$main"
)

prepare() {
  [[ ! -e /var/lib/link-callsvc/state.json && ! -e /etc/link/secrets/gateway/pairing.json &&
     ! -e /etc/link/selfhost-verified ]] || die "An existing installation is missing its marker"
  local primary="" packages=(python3 qrencode ca-certificates)
  if [[ "$whatsapp" == 1 ]]; then
    IFS= read -rs primary || die "Missing WhatsApp account on stdin"
    [[ "$primary" =~ ^[1-9][0-9]{6,14}$ ]] || die "Invalid WhatsApp account"
  fi
  exec </dev/null
  if [[ -d src ]]; then packages+=(golang-go); fi
  apt-get update -qq
  apt-get install -y --no-install-recommends "${packages[@]}"
  [[ "$(python3 lan.py "$lan" "$server" "$router" "$phone" "$routers")" == "$routers" ]] || die "Invalid network"

  build callsvc ./cmd/link-callsvc
  if [[ "$whatsapp" == 1 ]]; then build whatsapp .; fi
  bash bootstrap-container.sh --env-file "$PWD/asterisk.defaults" --config-dir "$PWD/asterisk" \
    --home-lan "$lan" --router "$router" --gateway-bind-ip "$server" --pixel-ip "$phone" --tailscale-routers "$routers"
  if [[ "$whatsapp" == 1 ]]; then
    chmod 0700 whatsapp
    mv link-whatsapp whatsapp/link-whatsapp
    printf '%s\n' "$primary" | bash whatsapp/install.sh --install "$PWD/whatsapp/link-whatsapp"
    unset primary
  fi
  install -d -m 0755 /usr/local/bin
  install -m 0755 link-callsvc /usr/local/bin/.link-callsvc.new
  mv -fT /usr/local/bin/.link-callsvc.new /usr/local/bin/link-callsvc
  install -d -m 0755 /usr/local/sbin /usr/local/lib/link
  install -m 0755 management/link.py /usr/local/sbin/link
  install -m 0755 verify-container.sh lan.py /usr/local/lib/link/
  install -m 0600 management/settings.json /etc/link/selfhost.json
  install -m 0600 management/release /etc/link/selfhost-release
  # Record the fully staged guest before enabling a service. A reboot after
  # this point must never take an initialized phone back through bootstrap.
  printf '%s\n' "$tag" >/etc/link/.selfhost.new
  mv -T /etc/link/.selfhost.new /etc/link/selfhost
}

ready() {
  systemctl is-active --quiet asterisk.service || return 1
  systemctl is-active --quiet link-callsvc.service || return 1
  if [[ "$whatsapp" == 1 ]]; then
    systemctl is-active --quiet link-whatsapp.service || return 1
    link-whatsapp status >/dev/null || return 1
    [[ -S /run/link-whatsapp/bridge.sock ]] || return 1
  fi
  link-callsvc health --json | python3 -c '
import json, sys
h = json.load(sys.stdin)
sys.exit(0 if h.get("ari_connected") is True and h.get("state_writable") is True else 1)' || return 1
  curl --noproxy '*' -fsS --max-time 3 --cacert /var/lib/link-callsvc/tls.crt "https://$server:8443/v1/health" >/dev/null || return 1
  curl --noproxy '*' -fsS --max-time 3 "http://$server/" | grep -F 'Link' >/dev/null
}

if [[ -f /etc/link/selfhost ]]; then
  [[ "$(< /etc/link/selfhost)" == "$tag" ]] || die "Existing installation settings differ"
  echo "Already installed. Keeping binaries, credentials and phone state."
else
  prepare
fi
if [[ ! -e /etc/link/selfhost-verified ]]; then
  if [[ "$whatsapp" == 1 ]]; then systemctl enable --now link-whatsapp.service; fi
  systemctl enable --now link-callsvc.service
fi

for attempt in {1..60}; do
  if ready 2>/dev/null; then break; fi
  [[ "$attempt" != 60 ]] || die "Check systemctl status for Asterisk, Link and any WhatsApp bridge, then retry"
  sleep 1
done
cert=/etc/link/secrets/gateway/link.crt
openssl verify -verify_ip "$server" -CAfile "$cert" "$cert" >/dev/null
bash verify-container.sh --home-lan "$lan" --router "$router" --expected-ip "$server" --pixel-ip "$phone" --allow-unpaired
if [[ ! -e /etc/link/selfhost-verified ]]; then touch /etc/link/selfhost-verified; fi

pin="$(openssl x509 -in /var/lib/link-callsvc/tls.crt -pubkey -noout |
  openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary |
  openssl base64 -A | tr '+/' '-_' | tr -d '=')"
[[ "$pin" =~ ^[A-Za-z0-9_-]{43}$ ]] || die "Cannot determine the device API key"
printf '\nOn home Wi-Fi, scan to open http://%s/\n' "$server"
qrencode -t ANSIUTF8 -m 4 -o - "http://$server/"
printf 'Compare the key in the Link app with this terminal: %s %s %s\n' "${pin:0:4}" "${pin:4:4}" "${pin:8:4}"
printf 'Full public key fingerprint (SHA-256): %s\n' "$pin"
