#!/usr/bin/env bash
# Fetches the pinned official Windows Vulkan x64 `llama.cpp` release archive for Munia's
# Built-in AI (`llama-server.exe`), verifies its SHA-256 checksum, and stages `llama-server.exe`
# alongside all required runtime DLLs for Windows portable packaging and local debug builds.
#
# Usage:
#   bash scripts/fetch-llama-server-windows.sh [output_dir]
#
# Environment:
#   MUNIA_LLAMA_ZIP_CACHE=/path/to/llama-b12977-bin-win-vulkan-x64.zip
set -euo pipefail

LLAMA_CPP_TAG="b12977"
ASSET_NAME="llama-${LLAMA_CPP_TAG}-bin-win-vulkan-x64.zip"
ASSET_URL="https://github.com/ggml-org/llama.cpp/releases/download/${LLAMA_CPP_TAG}/${ASSET_NAME}"
ASSET_SHA256="7eb25d19b6279242eadcd6bca45a1ffb2660b7de7fe074014ae6e2dc739c511f"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${1:-$ROOT/src-tauri/binaries/win-vulkan-x64}"

say() { printf '\033[1m==>\033[0m %s\n' "$*"; }
fail() { printf '\033[31mError:\033[0m %s\n' "$*" >&2; exit 1; }

command -v sha256sum >/dev/null || fail "sha256sum is required."
command -v curl >/dev/null || fail "curl is required."

# Windows runner images and Git for Windows do not always ship `unzip`, so fall back to bsdtar
# and then to PowerShell's Expand-Archive, which every Windows machine has.
extract_zip() {
  local zip="$1" dest="$2" ps
  if command -v unzip >/dev/null; then
    unzip -qo "$zip" -d "$dest"
    return
  fi
  if command -v bsdtar >/dev/null; then
    bsdtar -xf "$zip" -C "$dest"
    return
  fi
  ps="$(command -v pwsh || command -v powershell.exe || true)"
  [[ -n "$ps" ]] || fail "unzip, bsdtar or PowerShell is required to extract the archive."
  if command -v cygpath >/dev/null; then
    zip="$(cygpath -w "$zip")"
    dest="$(cygpath -w "$dest")"
  fi
  MUNIA_ZIP="$zip" MUNIA_DEST="$dest" "$ps" -NoProfile -NonInteractive -Command \
    '$ErrorActionPreference = "Stop"; Expand-Archive -LiteralPath $env:MUNIA_ZIP -DestinationPath $env:MUNIA_DEST -Force'
}

TMP_DIR="$(mktemp -d)"
# The archive and its extracted copy are only needed until the files are staged.
trap 'rm -rf "$TMP_DIR"' EXIT
ZIP_PATH="$TMP_DIR/$ASSET_NAME"

if [[ -n "${MUNIA_LLAMA_ZIP_CACHE:-}" && -f "${MUNIA_LLAMA_ZIP_CACHE}" ]]; then
  ACTUAL_CACHE_SHA="$(sha256sum "$MUNIA_LLAMA_ZIP_CACHE" | awk '{print $1}')"
  if [[ "$ACTUAL_CACHE_SHA" == "$ASSET_SHA256" ]]; then
    say "Reusing verified cached archive $MUNIA_LLAMA_ZIP_CACHE"
    cp -f "$MUNIA_LLAMA_ZIP_CACHE" "$ZIP_PATH"
  fi
fi

if [[ ! -f "$ZIP_PATH" ]]; then
  say "Downloading $ASSET_URL"
  curl -fL --retry 3 --output "$ZIP_PATH" "$ASSET_URL"
fi

ACTUAL_SHA="$(sha256sum "$ZIP_PATH" | awk '{print $1}')"
[[ "$ACTUAL_SHA" == "$ASSET_SHA256" ]] || fail "SHA-256 mismatch: expected $ASSET_SHA256, got $ACTUAL_SHA"
say "Verified SHA-256: $ACTUAL_SHA"

EXTRACT_DIR="$TMP_DIR/extracted"
mkdir -p "$EXTRACT_DIR"
extract_zip "$ZIP_PATH" "$EXTRACT_DIR"

RUNTIME_FILES=(
  "llama-server.exe"
  "llama-server-impl.dll"
  "llama-common.dll"
  "llama.dll"
  "mtmd.dll"
  "ggml.dll"
  "ggml-base.dll"
  "ggml-vulkan.dll"
  "ggml-rpc.dll"
  "libomp.dll"
  "ggml-cpu-alderlake.dll"
  "ggml-cpu-cannonlake.dll"
  "ggml-cpu-cascadelake.dll"
  "ggml-cpu-cooperlake.dll"
  "ggml-cpu-haswell.dll"
  "ggml-cpu-icelake.dll"
  "ggml-cpu-ivybridge.dll"
  "ggml-cpu-piledriver.dll"
  "ggml-cpu-sandybridge.dll"
  "ggml-cpu-sapphirerapids.dll"
  "ggml-cpu-skylakex.dll"
  "ggml-cpu-sse42.dll"
  "ggml-cpu-x64.dll"
  "ggml-cpu-zen4.dll"
  "LICENSE-LLVM-OpenMP"
)

mkdir -p "$OUT_DIR"
for file in "${RUNTIME_FILES[@]}"; do
  src="$EXTRACT_DIR/$file"
  [[ -f "$src" ]] || fail "Expected runtime file missing from archive: $file"
  cp -f "$src" "$OUT_DIR/$file"
done

say "Staged ${#RUNTIME_FILES[@]} files to $OUT_DIR"
