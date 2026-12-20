#!/usr/bin/env bash
# gofmt, go vet and go test for one server Go module, with the Go release
# its go.mod's toolchain line names. CI (scripts/check.sh) and fast-test both run this script, so
# they use the same gofmt: its alignment rules change between Go releases, and a file one release
# accepts can fail another's check.

set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 <module dir>" >&2
  exit 2
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${REPO_ROOT}/$1"

toolchain="$(awk '$1 == "toolchain" { print $2 }' go.mod)"
if [[ -z "${toolchain}" ]]; then
  echo "$1/go.mod has no toolchain line" >&2
  exit 1
fi
# The named release exactly, downloaded once into the module cache when the installed Go differs.
export GOTOOLCHAIN="${toolchain}"
gofmt_bin="$(go env GOROOT)/bin/gofmt"

unformatted="$("${gofmt_bin}" -l .)"
if [[ -n "${unformatted}" ]]; then
  echo "gofmt (${toolchain}) needed on:" >&2
  echo "${unformatted}" >&2
  exit 1
fi
go vet ./...
go test -count=1 ./...

# Compile the public variant too and exercise its recording-free fallback.
if [[ "$1" == server/callsvc ]]; then
  go vet -tags link_selfhost ./...
  go test -tags link_selfhost -count=1 -run '^TestSelfHost' ./internal/receptionist
fi
