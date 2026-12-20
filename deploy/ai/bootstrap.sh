#!/usr/bin/env bash
# Install link-ai's local speech-to-text and summary tools inside CT link-ai
# (deploy/provision-ai-lxc.sh). Run as root inside the container. Re-running it
# is safe: pinned sources are rebuilt only when missing, models are downloaded
# only when missing or wrong, and every download is checked against its SHA-256.
#
#   whisper.cpp v1.9.6 (+ --prompt-file) + Whisper large-v3 (F16) + Silero VAD v6.2.0 -> transcripts
#   llama.cpp b13171  + Gemma 4 31B QAT Q4_0 (26B-A4B as fast fallback) -> summaries
#
# Both run on the Radeon 8060S through Vulkan (Mesa RADV); no ROCm.
# --profile compact omits 31B. --list-models only prints the selected filenames.

set -euo pipefail

PREFIX="/opt/link-ai"
MODELS="/var/lib/link-ai/models"
PROFILE=full
LIST_MODELS=0

WHISPER_REPO="https://github.com/ggml-org/whisper.cpp"
WHISPER_TAG="v1.9.6"
WHISPER_COMMIT="96ec4d9823e9d0211944172da35f9f29134af990"
# Link's one change to whisper-cli: --prompt-file reads the spelling hints for a
# call from a private file, so they never show on the command line.
# The name goes into the install folder, so a host with
# the stock build rebuilds once.
WHISPER_PATCH="prompt-file1"
LLAMA_REPO="https://github.com/ggml-org/llama.cpp"
LLAMA_TAG="b13171"
LLAMA_COMMIT="88405c1afe4557e6e90e078650d94d61a3a568aa"

# name|url|sha256|bytes
MODEL_LIST=(
  "ggml-large-v3.bin|https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3.bin|64d182b440b98d5203c4f9bd541544d84c605196c4f7b845dfa11fb23594d1e2|3095033483"
  "ggml-silero-v6.2.0.bin|https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v6.2.0.bin|2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987|885098"
  "gemma-4-31B_q4_0-it.gguf|https://huggingface.co/google/gemma-4-31B-it-qat-q4_0-gguf/resolve/main/gemma-4-31B_q4_0-it.gguf|179cfb99212709597eae5929112cfca677e1bbf566178b479ae1da0c4772874b|17651001568"
  "gemma-4-26B_q4_0-it.gguf|https://huggingface.co/google/gemma-4-26B-A4B-it-qat-q4_0-gguf/resolve/main/gemma-4-26B_q4_0-it.gguf|3eca3b8f6d7baf218a7dd6bba5fb59a56ee25fe2d567b6f5f589b4f697eca51d|14439363584"
)

log() { printf '[link-ai-bootstrap] %s\n' "$*"; }
die() { printf '[link-ai-bootstrap] ERROR: %s\n' "$*" >&2; exit 1; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --profile) PROFILE="${2:?expected full or compact}"; shift 2 ;;
    --list-models) LIST_MODELS=1; shift ;;
    *) die "Unknown option: $1" ;;
  esac
done
case "${PROFILE}" in
  full) ;;
  compact)
    selected=()
    for entry in "${MODEL_LIST[@]}"; do
      [[ "${entry}" == gemma-4-31B_* ]] || selected+=("${entry}")
    done
    MODEL_LIST=("${selected[@]}")
    ;;
  *) die "Expected --profile full or compact" ;;
esac
if [[ "${LIST_MODELS}" -eq 1 ]]; then
  printf '%s\n' "${MODEL_LIST[@]%%|*}"
  exit 0
fi

[[ "$(id -u)" -eq 0 ]] || die "run as root inside the link-ai container"
[[ -c /dev/dri/renderD128 ]] || die "/dev/dri/renderD128 missing: run deploy/provision-ai-lxc.sh on the Proxmox node first"
mountpoint -q "${MODELS}" || die "The separate model disk is not mounted at ${MODELS}"
JOBS="$(nproc)"
if (( JOBS > 8 )); then JOBS=8; fi

log "Installing packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q --no-install-recommends \
  ca-certificates curl git build-essential cmake pkg-config \
  libvulkan-dev glslc spirv-headers mesa-vulkan-drivers vulkan-tools \
  libcurl4-openssl-dev ffmpeg

if ! getent passwd link-ai >/dev/null; then
  log "Adding the link-ai user (group render for the GPU)"
  useradd --system --home-dir /var/lib/link-ai --shell /usr/sbin/nologin --groups render link-ai
fi
install -d -m 0750 -o link-ai -g link-ai /var/lib/link-ai /var/lib/link-ai/work
install -d -m 0755 -o link-ai -g link-ai "${MODELS}"
install -d -m 0755 "${PREFIX}"

log "Checking Vulkan access as the worker before fetching tools or models"
runuser -u link-ai -- vulkaninfo --summary 2>/dev/null | grep 'driverID *= *DRIVER_ID_MESA_RADV' >/dev/null \
  || die "Worker sees no RADV GPU: check dev0's gid in the CT config"

# Upstream whisper.cpp context is covered by licenses/whisper.cpp-MIT.txt.
# Applied by build() when a build names the patch "prompt-file1".
patch_prompt_file1() {
  git -C "$1" apply --whitespace=nowarn - <<'PATCH'
diff --git a/examples/cli/cli.cpp b/examples/cli/cli.cpp
--- a/examples/cli/cli.cpp
+++ b/examples/cli/cli.cpp
@@ -199,6 +199,12 @@ static bool whisper_params_parse(int argc, char ** argv, whisper_params & params
         else if (arg == "-dl"   || arg == "--detect-language")      { params.detect_language = true; }
         else if (                  arg == "--prompt")               { params.prompt          = ARGV_NEXT; }
         else if (                  arg == "--carry-initial-prompt") { params.carry_initial_prompt = true; }
+        else if (                  arg == "--prompt-file")          {
+            // Link: read the initial prompt from a private file, so it never shows on argv.
+            std::ifstream ifs(ARGV_NEXT, std::ios::binary);
+            if (!ifs) { fprintf(stderr, "error: cannot read prompt file\n"); exit(1); }
+            params.prompt.assign(std::istreambuf_iterator<char>(ifs), std::istreambuf_iterator<char>());
+        }
         else if (arg == "-m"    || arg == "--model")                { params.model           = ARGV_NEXT; }
         else if (arg == "-f"    || arg == "--file")                 { params.fname_inp.emplace_back(ARGV_NEXT); }
         else if (arg == "-oved" || arg == "--ov-e-device")          { params.openvino_encode_device = ARGV_NEXT; }
@@ -282,6 +288,7 @@ static void whisper_print_usage(int /*argc*/, char ** argv, const whisper_params
     fprintf(stderr, "  -dl,       --detect-language      [%-7s] exit after automatically detecting language\n",    params.detect_language ? "true" : "false");
     fprintf(stderr, "             --prompt PROMPT        [%-7s] initial prompt (max n_text_ctx/2 tokens)\n",       params.prompt.c_str());
     fprintf(stderr, "             --carry-initial-prompt [%-7s] always prepend initial prompt\n",                  params.carry_initial_prompt ? "true" : "false");
+    fprintf(stderr, "             --prompt-file FNAME    [%-7s] read the initial prompt from a file\n",           "");
     fprintf(stderr, "  -m FNAME,  --model FNAME          [%-7s] model path\n",                                     params.model.c_str());
     fprintf(stderr, "  -f FNAME,  --file FNAME           [%-7s] input audio file path\n",                          "");
     fprintf(stderr, "  -oved D,   --ov-e-device DNAME    [%-7s] the OpenVINO device used for encode inference\n",  params.openvino_encode_device.c_str());
PATCH
}

# build <name> <repo> <tag> <commit> <patch or ""> <cmake args...>
build() {
  local name="$1" repo="$2" tag="$3" commit="$4" patch="$5"; shift 5
  local label="${tag}${patch:+-${patch}}"
  local src="${PREFIX}/src/${name}-${label}" bin="${PREFIX}/${name}-${label}"
  if [[ -f "${bin}/.built" ]]; then
    log "${name} ${label} already built"
    return
  fi
  rm -rf "${src}"
  install -d "${PREFIX}/src"
  log "Fetching ${name} ${tag}"
  git clone -q --depth 1 --branch "${tag}" "${repo}" "${src}"
  [[ "$(git -C "${src}" rev-parse HEAD)" == "${commit}" ]] || die "${name} ${tag} is not commit ${commit}"
  if [[ -n "${patch}" ]]; then
    log "Patching ${name} ${tag} with ${patch}"
    "patch_${patch//-/_}" "${src}" || die "${name} ${tag}: patch ${patch} does not apply"
  fi
  log "Building ${name} ${tag} with Vulkan (${JOBS} jobs)"
  # Static, so the tools keep working after the source tree is removed.
  cmake -S "${src}" -B "${src}/build" -DCMAKE_BUILD_TYPE=Release -DGGML_VULKAN=ON \
    -DBUILD_SHARED_LIBS=OFF "$@" >/dev/null
  cmake --build "${src}/build" -j "${JOBS}" >/dev/null
  install -d "${bin}/bin"
  install -m 0755 "${src}"/build/bin/* "${bin}/bin/"
  printf '%s %s %s\n' "${tag}" "${commit}" "${patch:-stock}" >"${bin}/.built"
  ln -sfn "${bin}" "${PREFIX}/${name}"
  rm -rf "${src}"
}

build whisper.cpp "${WHISPER_REPO}" "${WHISPER_TAG}" "${WHISPER_COMMIT}" "${WHISPER_PATCH}" \
  -DWHISPER_BUILD_TESTS=OFF
build llama.cpp "${LLAMA_REPO}" "${LLAMA_TAG}" "${LLAMA_COMMIT}" "" \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_CURL=OFF

for entry in "${MODEL_LIST[@]}"; do
  IFS='|' read -r name url sha size <<<"${entry}"
  dest="${MODELS}/${name}"
  if [[ -f "${dest}" ]] && [[ "$(stat -c %s "${dest}")" == "${size}" ]] \
     && [[ "$(sha256sum "${dest}" | cut -d' ' -f1)" == "${sha}" ]]; then
    log "${name} present and verified"
    continue
  fi
  log "Downloading ${name} ($(( size / 1048576 )) MiB)"
  tmp="${dest}.part"
  curl -fsSL --retry 5 --retry-delay 5 -C - -o "${tmp}" "${url}"
  [[ "$(stat -c %s "${tmp}")" == "${size}" ]] || die "${name}: wrong size"
  [[ "$(sha256sum "${tmp}" | cut -d' ' -f1)" == "${sha}" ]] || { rm -f "${tmp}"; die "${name}: SHA-256 mismatch"; }
  chown link-ai:link-ai "${tmp}"
  chmod 0644 "${tmp}"
  mv -f "${tmp}" "${dest}"
done

log "Done. See docs/ai-container.md for worker checks."
