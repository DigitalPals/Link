# Add local AI to an existing Link server

Link can run without this add-on. Install it later to transcribe recorded calls and
summarise them at home. No reinstall, Link restart or phone update is needed.
This worker does not provide the separate OpenAI receptionist or message suggestions.

## Preview the add-on

Run from the root of the verified release as root on the Proxmox node for AI.
Use the existing Link server's LAN address and the same IPv4 CIDR as its
`LINK_HOME_LAN`. For example, on a private network with Link at `172.20.2.9`, run

```bash
deploy/install-ai.sh --server-ip 172.20.2.9 --lan 172.20.2.0/24 --dry-run
```

This checks local hardware, free resources, the cluster guest list and the Debian
template. It prints a recommendation and planned container settings. It creates
nothing, contacts no Link API and downloads nothing. `--preflight` and leaving
out the mode do the same. A source checkout can preview without the worker
binary. The installer checks a supplied binary even in preview.

The supported configuration is an x86-64 Proxmox host with at least eight
logical CPUs, AMD Strix Halo graphics (PCI `1002:1586`, `amdgpu` at
`/dev/dri/renderD128`) and at least 25 GiB free GPU GTT. GTT is host memory
the GPU can use outside the container limit. The hardware check reads the
kernel's counters. It cannot reserve future memory. Keep at least 25 GiB
available for jobs. The tested GPU is the Radeon 8060S. Other PCI families,
CPU-only hosts and missing hardware counters stop the install before creation.

Both profiles use Whisper large-v3 F16 with Silero VAD v6.2.0 and Gemma 4 QAT Q4_0.
The thresholds below are conservative installer budgets, measured at install time.

| Profile | Available host RAM | Available pool space | Models disk | Summary models | Download |
| --- | ---: | ---: | ---: | --- | ---: |
| `compact` | 32 GiB | 64 GiB | 32 GiB | 26B-A4B only | 18 GB |
| `full` | 40 GiB | 112 GiB | 80 GiB | 31B, with 26B-A4B fallback | 35 GB |

The installer selects `full` when it fits, then `compact`. Pass `--profile compact`
to keep the smaller download or `--profile full` to require both models.
Use the same options on preview and install. The new unprivileged Debian 13
container gets eight cores, 24 GiB RAM, zero swap and a 24 GiB root disk.
Models use a separate volume excluded from backups. The space check leaves
8 GiB free beyond both volumes.

- Have a Debian 13 standard amd64 template in active Proxmox template storage.
  The installer uses the larger active rootdir pool of `local-zfs` and
  `local-lvm`. Set `--storage POOL` to choose another.
- DHCP on `vmbr0` must give the worker a distinct address on the same home LAN.
  Use `--bridge NAME` and optionally `--vlan 21` for another network. Check
  that Link allows the worker address, including its phone-management exclusions.
  Allow outbound HTTPS to Link on port 8443, Debian package access, GitHub
  and Hugging Face. The worker needs no inbound port.
- Use `--ctid 212` to choose a free **AI** guest ID, or let Proxmox pick one.
  The add-on refuses an occupied ID or a cluster with an existing `link-ai`
  name or tag. It never updates an existing guest. IDs are limited to
  100–65535 because the deterministic MAC uses 16 bits of the ID.

## Supply Link's pin and token, then install

Verify the server's recording directory, service and LAN settings first. Use a trusted admin session for
the certificate pin and worker token. The installer never issues tokens.
**Generating a token immediately invalidates the previous worker token.**
Only run the issuance step below for a first worker or an intentional rotation.

In this example the existing Link server is CT 101 on the same Proxmox node.
Replace it with the verified **server** ID. The parenthesised shell removes the
temporary root-only token file on exit. Keep shell tracing off.

```bash
(
  set -euo pipefail
  umask 077
  server_ct=101
  pin=$(pct exec "$server_ct" -- openssl x509 -in /var/lib/link-callsvc/tls.crt -pubkey -noout |
    openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | basenc --base64url | tr -d '=')
  token=$(mktemp /run/link-ai-token.XXXXXXXX)
  trap 'rm -f -- "$token"' EXIT
  pct exec "$server_ct" -- /usr/local/bin/link-callsvc worker token > "$token"
  deploy/install-ai.sh --server-ip 172.20.2.9 --lan 172.20.2.0/24 \
    --install --pin="$pin" --token-file "$token"
)
```

If you already hold the current token, skip issuance and supply its regular,
root-owned mode 0600 file. Never pass the token itself as an argument.
`--install` authorises creation, tool builds and the model download.
The installer checks DHCP, verifies the bootstrap copy and runs it in the new
container. It checks Vulkan as the worker user before fetching sources or
models. The bootstrap checks pinned source commits and model sizes and SHA-256
hashes. The installer copies the service with start disabled, checks its
files, and makes a pinned HTTPS GET to the POST-only worker claim route.
Link returns 405 after accepting the LAN and token. This claims no job.
Only then does the installer enable the worker and check systemd. The install
does not change recording preferences. Enable **Transcripts** in Link settings
when ready and check a consented test call.

If installation fails after creation, inspect the reported AI container ID.
The installer leaves it for diagnosis and never destroys or silently reuses it.
Check its bridge, model volume and GPU access. A 403 means the worker is outside
Link's accepted home network, and a 401 means the token was rejected. Follow
worker setup with your own IDs and
the selected profile. For `compact`, set both `LINK_AI_LLM_MODEL` and
`LINK_AI_LLM_FALLBACK_MODEL` to `/var/lib/link-ai/models/gemma-4-26B_q4_0-it.gguf`.
The worker skips duplicate models. For a binary-only update on an existing AI CT, use
`deploy/link-ai/install.sh --ctid 212 --binary server/callsvc/link-ai-worker`
after verifying the target. It keeps the worker environment and token.

## Release layout

Keep these paths relative to the release root. The host needs Bash, Python 3
with its standard library, coreutils, awk, grep and the Proxmox tools
`pct`, `pvesh`, `pvesm` and `pveversion`. The pin example also uses OpenSSL.
Run the scripts only from a trusted release directory.

```text
deploy/install-ai.sh
deploy/ai/install.py
deploy/ai/bootstrap.sh
deploy/provision-ai-lxc.sh
deploy/link-ai/install.sh
deploy/link-ai/link-ai-worker.service
deploy/link-ai/worker.env.example
server/callsvc/link-ai-worker
```

Build the worker in `server/callsvc` with
`CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o link-ai-worker ./cmd/link-ai-worker`.
Use `--binary PATH` for another location. Keep scripts executable.
No models, pin, tokens, private config, benchmark script or inventory belong
in the required runtime bundle. The GPU tools build inside the AI guest.
To inspect the exact filenames offline, run
`deploy/ai/bootstrap.sh --list-models --profile compact` or use `full`.
