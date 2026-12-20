#!/usr/bin/env bash
# Verify Tailscale and LAN reachability for Link's call service (HTTPS :8443)
# and Asterisk SIP (TCP :5060), SPKI pin stability, and non-public exposure.
#
# Usable from a Tailscale client / development host (e.g. a development machine) against the
# LXC's LAN or Tailscale address, or inside the container with --container-mode.

set -euo pipefail

TARGET_HOST=""
API_PORT="${LINK_API_PORT:-8443}"
SIP_PORT="${LINK_SIP_PORT:-5060}"
EXPECTED_PIN=""
TIMEOUT_SEC=5
CONTAINER_MODE=0
SKIP_TAILSCALE_CLI=0
SKIP_SIP_CHECK=0
PJSIP_CONF="/etc/asterisk/pjsip.conf"
OUTPUT_FORMAT="text"

PASSED=0
WARNINGS=0
FAILURES=0
FAILED_CHECKS=()
WARNING_NOTES=()
OBSERVED_PIN=""
HEALTH_STATUS=""
RESOLVED_IPS=""
TAILSCALE_STATE="not-checked"
SUBNET_ROUTE_STATE="not-checked"

usage() {
  cat <<'EOF'
Usage: check-tailscale.sh --host <ip-or-ts-hostname> [options]
       check-tailscale.sh --container-mode [options]

Verify that Link's HTTPS Device API (:8443) and Asterisk SIP (:5060) are reachable
over LAN or Tailscale, share the expected SPKI TLS pin, and remain isolated from
the public internet.

Options:
  --host <host>              Target LXC IPv4 (10.42.0.x or 100.64.x.y) or *.ts.net name
  --api-port <port>          Device API HTTPS port (default: 8443)
  --sip-port <port>          Asterisk SIP port (default: 5060)
  --expected-pin <pin>       Optional 43-char base64url SHA-256 SPKI pin to verify
  --timeout <sec>            Per-probe network timeout in seconds (default: 5)
  --container-mode           Audit local LXC listeners (8088 loopback-only, 5060, 8443),
                             pjsip.conf Tailscale ACLs, and link-callsvc health
  --pjsip-conf <path>        Path to pjsip.conf (default: /etc/asterisk/pjsip.conf)
  --skip-tailscale-cli       Skip local 'tailscale status --json' inspection
  --skip-sip-check           Skip TCP SIP port reachability probe
  --format <text|json>       Output format (default: text)
  -h, --help                 Show this help
EOF
}

pass() {
  PASSED=$((PASSED + 1))
  if [[ "${OUTPUT_FORMAT}" == "text" ]]; then
    printf '[PASS] %s\n' "$*"
  fi
}

warn() {
  WARNINGS=$((WARNINGS + 1))
  WARNING_NOTES+=("$*")
  if [[ "${OUTPUT_FORMAT}" == "text" ]]; then
    printf '[WARN] %s\n' "$*" >&2
  fi
}

fail() {
  FAILURES=$((FAILURES + 1))
  FAILED_CHECKS+=("$*")
  if [[ "${OUTPUT_FORMAT}" == "text" ]]; then
    printf '[FAIL] %s\n' "$*" >&2
  fi
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --host) TARGET_HOST="$2"; shift 2 ;;
      --api-port) API_PORT="$2"; shift 2 ;;
      --sip-port) SIP_PORT="$2"; shift 2 ;;
      --expected-pin) EXPECTED_PIN="$2"; shift 2 ;;
      --timeout) TIMEOUT_SEC="$2"; shift 2 ;;
      --container-mode) CONTAINER_MODE=1; shift ;;
      --pjsip-conf) PJSIP_CONF="$2"; shift 2 ;;
      --skip-tailscale-cli) SKIP_TAILSCALE_CLI=1; shift ;;
      --skip-sip-check) SKIP_SIP_CHECK=1; shift ;;
      --format) OUTPUT_FORMAT="$2"; shift 2 ;;
      -h|--help) usage; exit 0 ;;
      *) printf 'Unknown option: %s\n' "$1" >&2; exit 2 ;;
    esac
  done
}

validate_inputs() {
  [[ "${API_PORT}" =~ ^[1-9][0-9]*$ ]] || { printf 'Invalid --api-port: %s\n' "${API_PORT}" >&2; exit 2; }
  [[ "${SIP_PORT}" =~ ^[1-9][0-9]*$ ]] || { printf 'Invalid --sip-port: %s\n' "${SIP_PORT}" >&2; exit 2; }
  [[ "${TIMEOUT_SEC}" =~ ^[1-9][0-9]*$ ]] || { printf 'Invalid --timeout: %s\n' "${TIMEOUT_SEC}" >&2; exit 2; }
  if [[ -n "${EXPECTED_PIN}" && ! "${EXPECTED_PIN}" =~ ^[A-Za-z0-9_-]{43}$ ]]; then
    printf 'Invalid --expected-pin: must be 43 base64url characters\n' >&2
    exit 2
  fi
  if [[ "${CONTAINER_MODE}" -eq 0 && -z "${TARGET_HOST}" ]]; then
    printf 'Either --host <ip-or-ts-hostname> or --container-mode is required\n' >&2
    exit 2
  fi
}

check_target_host_policy() {
  local host="$1"
  local policy_out
  policy_out="$(python3 - "${host}" <<'PY'
import ipaddress
import sys

host = sys.argv[1].strip().lower()
lan_net = ipaddress.ip_network("10.42.0.0/23")
ts_v4 = ipaddress.ip_network("100.64.0.0/10")
ts_v6 = ipaddress.ip_network("fd7a:115c:a1e0::/48")
lo_v4 = ipaddress.ip_network("127.0.0.0/8")
lo_v6 = ipaddress.ip_network("::1/128")

try:
    ip = ipaddress.ip_address(host.strip("[]"))
    if ip in lan_net:
        print("OK=lan_10_42_0_23")
    elif ip in ts_v4:
        print("OK=tailscale_ipv4")
    elif ip in ts_v6:
        print("WARN=tailscale_ipv6_sip_prefers_ipv4")
    elif ip in lo_v4 or ip in lo_v6:
        print("OK=loopback")
    else:
        print(f"FAIL=Target IP {ip} is outside allowed LAN (10.42.0.0/23) and Tailscale ranges")
except ValueError:
    if host.endswith(".ts.net") and len(host) > len(".ts.net"):
        print("OK=tailscale_magicdns")
    else:
        print(f"FAIL=Target host '{host}' is not a LAN/Tailscale IP or *.ts.net hostname")
PY
)"
  case "${policy_out}" in
    OK=*)
      pass "Target host '${host}' matches allowed private/Tailscale policy (${policy_out#OK=})"
      ;;
    WARN=*)
      pass "Target host '${host}' is a Tailscale IPv6 address"
      warn "Target '${host}' is IPv6; Asterisk PJSIP binds IPv4 0.0.0.0:${SIP_PORT}, so prefer LAN 10.42.0.x (via subnet router) or Tailscale IPv4 100.64.x.y"
      ;;
    FAIL=*)
      fail "${policy_out#FAIL=}"
      ;;
  esac
}

probe_remote_host() {
  local host="$1"
  local probe_out
  probe_out="$(python3 - "${host}" "${API_PORT}" "${SIP_PORT}" "${EXPECTED_PIN}" "${TIMEOUT_SEC}" "${SKIP_SIP_CHECK}" <<'PY'
import base64
import hashlib
import http.client
import json
import socket
import ssl
import subprocess
import sys

host = sys.argv[1].strip("[]")
api_port = int(sys.argv[2])
sip_port = int(sys.argv[3])
expected_pin = sys.argv[4]
timeout = float(sys.argv[5])
skip_sip = sys.argv[6] == "1"

def spki_pin_from_der(cert_der: bytes) -> str:
    # Extract SubjectPublicKeyInfo DER with openssl (present on Debian/Ubuntu/macOS)
    p1 = subprocess.run(
        ["openssl", "x509", "-inform", "DER", "-pubkey", "-noout"],
        input=cert_der,
        capture_output=True,
        check=True,
    )
    p2 = subprocess.run(
        ["openssl", "pkey", "-pubin", "-outform", "DER"],
        input=p1.stdout,
        capture_output=True,
        check=True,
    )
    digest = hashlib.sha256(p2.stdout).digest()
    return base64.urlsafe_b64encode(digest).decode("ascii").rstrip("=")

# 1. DNS / address resolution
v4_addrs = []
v6_addrs = []
try:
    infos = socket.getaddrinfo(host, api_port, type=socket.SOCK_STREAM)
    for fam, _, _, _, sockaddr in infos:
        ip = sockaddr[0]
        if fam == socket.AF_INET and ip not in v4_addrs:
            v4_addrs.append(ip)
        elif fam == socket.AF_INET6 and ip not in v6_addrs:
            v6_addrs.append(ip)
except OSError as exc:
    print(f"FAIL=DNS/address resolution failed for {host}: {exc}")
    sys.exit(0)

all_ips = v4_addrs + v6_addrs
print(f"RESOLVED={','.join(all_ips)}")
if v6_addrs and not v4_addrs:
    print("WARN=Host resolves only to IPv6; Asterisk SIP transport binds IPv4 0.0.0.0")
elif v6_addrs and v4_addrs and host.endswith(".ts.net"):
    print("WARN=MagicDNS host resolves to both IPv4 and IPv6; verify phone SIP connects over IPv4 or enroll using the fixed 10.42.0.x / 100.64.x.y IPv4 address")

# 2. HTTPS /v1/health + TLS leaf SPKI pin
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
ctx.check_hostname = False
ctx.verify_mode = ssl.CERT_NONE
ctx.minimum_version = ssl.TLSVersion.TLSv1_2

connect_host = v4_addrs[0] if v4_addrs else v6_addrs[0]
try:
    raw = socket.create_connection((connect_host, api_port), timeout=timeout)
    with ctx.wrap_socket(raw, server_hostname=host) as tls_sock:
        cert_der = tls_sock.getpeercert(binary_form=True)
        if not cert_der:
            print("FAIL=TLS handshake succeeded but server presented no certificate")
            sys.exit(0)
        pin = spki_pin_from_der(cert_der)
        print(f"PIN={pin}")

        req = (
            f"GET /v1/health HTTP/1.1\r\n"
            f"Host: {host}:{api_port}\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("ascii")
        tls_sock.sendall(req)
        chunks = []
        while True:
            buf = tls_sock.recv(4096)
            if not buf:
                break
            chunks.append(buf)
    raw_resp = b"".join(chunks)
    header_part, _, body_part = raw_resp.partition(b"\r\n\r\n")
    status_line = header_part.splitlines()[0].decode("latin1") if header_part else ""
    parts = status_line.split(" ", 2)
    status_code = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 0
    if status_code != 200:
        print(f"FAIL=HTTPS GET /v1/health returned HTTP {status_code} ({status_line})")
    else:
        payload = json.loads(body_part.decode("utf-8"))
        st = payload.get("status", "")
        ver = payload.get("api_version", "")
        print(f"HEALTH={st}:{ver}")
        if st == "ok" and ver == "v1":
            print(f"PASS=HTTPS Device API reachable on {connect_host}:{api_port} (status=ok api_version=v1)")
        else:
            print(f"FAIL=Unexpected /v1/health payload: status={st!r} api_version={ver!r}")

    if expected_pin:
        if pin == expected_pin:
            print("PASS=TLS leaf SPKI pin matches enrolled pin")
        else:
            print(f"FAIL=TLS leaf SPKI pin mismatch (got {pin[:12]}..., expected {expected_pin[:12]}...)")
    else:
        print(f"PASS=TLS leaf SPKI pin captured ({pin[:12]}...)")
except Exception as exc:
    print(f"FAIL=HTTPS /v1/health probe to {connect_host}:{api_port} failed: {exc}")

# 3. SIP TCP 5060 reachability (primary mobile transport over Tailscale/cellular)
if not skip_sip:
    if not v4_addrs:
        print("FAIL=Cannot probe IPv4 SIP port without an IPv4 address")
    else:
        sip_ip = v4_addrs[0]
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(timeout)
        rc = s.connect_ex((sip_ip, sip_port))
        s.close()
        if rc == 0:
            print(f"PASS=Asterisk SIP TCP {sip_ip}:{sip_port} reachable")
        else:
            print(f"FAIL=Asterisk SIP TCP {sip_ip}:{sip_port} unreachable (errno={rc})")
PY
)"

  local line
  while IFS= read -r line; do
    case "${line}" in
      RESOLVED=*) RESOLVED_IPS="${line#RESOLVED=}" ;;
      PIN=*) OBSERVED_PIN="${line#PIN=}" ;;
      HEALTH=*) HEALTH_STATUS="${line#HEALTH=}" ;;
      PASS=*) pass "${line#PASS=}" ;;
      WARN=*) warn "${line#WARN=}" ;;
      FAIL=*) fail "${line#FAIL=}" ;;
    esac
  done <<<"${probe_out}"
}

check_tailscale_cli() {
  if [[ "${SKIP_TAILSCALE_CLI}" -eq 1 ]]; then
    TAILSCALE_STATE="skipped"
    SUBNET_ROUTE_STATE="skipped"
    pass "Local Tailscale CLI check skipped by flag"
    return
  fi
  if ! command -v tailscale >/dev/null 2>&1; then
    TAILSCALE_STATE="cli-not-installed"
    SUBNET_ROUTE_STATE="unknown"
    warn "Local 'tailscale' CLI not found on PATH; skipping local tailnet peer/route inspection"
    return
  fi

  local ts_json
  ts_json="$(tailscale status --json 2>/dev/null || true)"
  if [[ -z "${ts_json}" ]]; then
    TAILSCALE_STATE="unavailable"
    SUBNET_ROUTE_STATE="unknown"
    warn "Could not read 'tailscale status --json' (tailscaled may be stopped or unprivileged)"
    return
  fi

  local ts_out
  ts_out="$(python3 -c '
import ipaddress
import json
import sys

target = sys.argv[1].strip("[]").lower()
try:
    data = json.load(sys.stdin)
except Exception as exc:
    print("STATE=parse_error")
    print(f"WARN=Failed to parse tailscale status JSON: {exc}")
    sys.exit(0)

backend = data.get("BackendState", "Unknown")
print(f"STATE={backend}")
if backend == "Running":
    print("PASS=Local Tailscale daemon is Running")
else:
    print(f"WARN=Local Tailscale BackendState is {backend!r} (expected Running)")

# Check whether any peer advertises/routes 10.42.0.0/23
lan_target = ipaddress.ip_network("10.42.0.0/23")
route_peers = []
peers = data.get("Peer") or {}
for peer in peers.values():
    allowed = peer.get("AllowedIPs") or []
    dns_name = (peer.get("DNSName") or peer.get("HostName") or "peer").rstrip(".")
    for cidr in allowed:
        try:
            net = ipaddress.ip_network(cidr, strict=False)
        except ValueError:
            continue
        if net.version == 4 and lan_target.subnet_of(net):
            route_peers.append(dns_name)
            break

if route_peers:
    peers_sorted = sorted(set(route_peers))
    peers_csv = ",".join(peers_sorted)
    peers_pretty = ", ".join(peers_sorted)
    print(f"ROUTE=available:{peers_csv}")
    print(f"PASS=Tailscale subnet route for 10.42.0.0/23 present via {peers_pretty}")
else:
    print("ROUTE=not_found")
    if target.startswith("10.42.0."):
        print("WARN=No Tailscale peer currently advertises 10.42.0.0/23 in local AllowedIPs (needed for off-LAN cellular access to 10.42.0.x)")
' "${TARGET_HOST}" <<<"${ts_json}")"

  local line
  while IFS= read -r line; do
    case "${line}" in
      STATE=*) TAILSCALE_STATE="${line#STATE=}" ;;
      ROUTE=*) SUBNET_ROUTE_STATE="${line#ROUTE=}" ;;
      PASS=*) pass "${line#PASS=}" ;;
      WARN=*) warn "${line#WARN=}" ;;
      FAIL=*) fail "${line#FAIL=}" ;;
    esac
  done <<<"${ts_out}"
}

check_container_mode() {
  # Proxmox's pct exec omits the directory where Link is installed.
  local PATH="${PATH}:/usr/local/bin"
  if [[ -r "${PJSIP_CONF}" ]]; then
    if grep -qE '^deny=0\.0\.0\.0/0\.0\.0\.0$' "${PJSIP_CONF}" \
       && grep -qE '^permit=10\.42\.0\.0/23$' "${PJSIP_CONF}" \
       && grep -qE '^permit=100\.64\.0\.0/10$' "${PJSIP_CONF}" \
       && grep -qE '^local_net=100\.64\.0\.0/10$' "${PJSIP_CONF}"; then
      pass "pjsip.conf enforces LAN (10.42.0.0/23) + Tailscale (100.64.0.0/10) ACL and local_net"
    else
      fail "pjsip.conf missing LAN/Tailscale ACL or local_net=100.64.0.0/10"
    fi
  else
    fail "pjsip.conf not readable at ${PJSIP_CONF}"
  fi

  if command -v ss >/dev/null 2>&1; then
    local ss8088 ss5060 ss8443
    ss8088="$(ss -ltnH 'sport = :8088' 2>/dev/null || true)"
    if grep -q '127\.0\.0\.1:8088' <<<"${ss8088}" \
       && ! grep -qE '0\.0\.0\.0:8088|\*:8088' <<<"${ss8088}"; then
      pass "ARI port 8088 is bound strictly to loopback (127.0.0.1)"
    else
      fail "ARI port 8088 is not strictly bound to 127.0.0.1"
    fi

    ss5060="$(ss -ltnH "sport = :${SIP_PORT}" 2>/dev/null || true)"
    if [[ -n "${ss5060}" ]]; then
      pass "Asterisk SIP TCP listener active on port ${SIP_PORT}"
    else
      fail "Asterisk SIP TCP listener not found on port ${SIP_PORT}"
    fi

    ss8443="$(ss -ltnH "sport = :${API_PORT}" 2>/dev/null || true)"
    if [[ -n "${ss8443}" ]]; then
      pass "link-callsvc HTTPS listener active on port ${API_PORT}"
    else
      fail "link-callsvc HTTPS listener not found on port ${API_PORT}"
    fi
  else
    warn "'ss' command not available; skipped socket binding check"
  fi

  if command -v link-callsvc >/dev/null 2>&1; then
    local h_json
    h_json="$(link-callsvc health --json 2>/dev/null || true)"
    if [[ -n "${h_json}" ]]; then
      local h_out
      h_out="$(python3 -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception as exc:
    print(f"FAIL=Failed to parse link-callsvc health JSON: {exc}")
    sys.exit(0)
status = d.get("status", "unknown")
ari = d.get("ari_connected", False)
writable = d.get("state_writable", False)
enabled = d.get("enabled_devices", 0)
push_ready = d.get("push_ready_devices", 0)
if status == "ok" and ari and writable:
    print(f"PASS=link-callsvc healthy (ari_connected=true state_writable=true enabled_devices={enabled} push_ready_devices={push_ready})")
else:
    print(f"FAIL=link-callsvc unhealthy (status={status} ari_connected={ari} state_writable={writable})")
if enabled > 0 and push_ready < enabled:
    print(f"WARN=Only {push_ready} of {enabled} enabled devices have both a registered call token and a configured push sender")
' <<<"${h_json}")"
      local line
      while IFS= read -r line; do
        case "${line}" in
          PASS=*) pass "${line#PASS=}" ;;
          WARN=*) warn "${line#WARN=}" ;;
          FAIL=*) fail "${line#FAIL=}" ;;
        esac
      done <<<"${h_out}"
    else
      fail "link-callsvc health returned no output"
    fi
  else
    warn "link-callsvc binary not found on PATH; skipped admin health check"
  fi
}

emit_json() {
  python3 - "${TARGET_HOST}" "${API_PORT}" "${SIP_PORT}" "${RESOLVED_IPS}" "${OBSERVED_PIN}" \
    "${HEALTH_STATUS}" "${TAILSCALE_STATE}" "${SUBNET_ROUTE_STATE}" \
    "${PASSED}" "${WARNINGS}" "${FAILURES}" \
    --warnings "${WARNING_NOTES[@]+"${WARNING_NOTES[@]}"}" \
    --failures "${FAILED_CHECKS[@]+"${FAILED_CHECKS[@]}"}" <<'PY'
import json
import sys

args = sys.argv[1:]
target_host, api_port, sip_port, resolved_ips, observed_pin, health_status, ts_state, route_state, passed, warnings_cnt, failures_cnt = args[:11]
rest = args[11:]
warn_list = []
fail_list = []
mode = None
for tok in rest:
    if tok == "--warnings":
        mode = "w"
    elif tok == "--failures":
        mode = "f"
    elif mode == "w":
        warn_list.append(tok)
    elif mode == "f":
        fail_list.append(tok)

print(json.dumps({
    "ok": int(failures_cnt) == 0,
    "target_host": target_host,
    "api_port": int(api_port),
    "sip_port": int(sip_port),
    "resolved_ips": [x for x in resolved_ips.split(",") if x],
    "observed_spki_pin": observed_pin,
    "health": health_status,
    "tailscale_state": ts_state,
    "subnet_route_10_42_0_23": route_state,
    "passed": int(passed),
    "warnings": int(warnings_cnt),
    "failures": int(failures_cnt),
    "warning_notes": warn_list,
    "failed_checks": fail_list,
}, indent=2))
PY
}

main() {
  parse_args "$@"
  validate_inputs

  if [[ -n "${TARGET_HOST}" ]]; then
    check_target_host_policy "${TARGET_HOST}"
    probe_remote_host "${TARGET_HOST}"
  fi
  if [[ "${CONTAINER_MODE}" -eq 1 ]]; then
    check_container_mode
  fi
  check_tailscale_cli

  if [[ "${OUTPUT_FORMAT}" == "json" ]]; then
    emit_json
  else
    printf '\nTailscale reachability summary: passed=%d warnings=%d failures=%d host="%s"\n' \
      "${PASSED}" "${WARNINGS}" "${FAILURES}" "${TARGET_HOST:-container-local}"
  fi

  [[ "${FAILURES}" -eq 0 ]]
}

main "$@"
