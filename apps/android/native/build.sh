#!/usr/bin/env bash
# Builds librelay_jni.so for arm64-v8a with the Android NDK and stages it for Gradle.
# Usage: native/build.sh <output jniLibs directory>
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out="${1:?output jniLibs directory}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/27.1.12297006}"
target="aarch64-linux-android"
api=33

case "$(uname -s)" in
    Darwin) bin="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin" ;;
    Linux) bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin" ;;
    *) echo "Unsupported NDK host" >&2; exit 1 ;;
esac
[[ -x "$bin/${target}${api}-clang" ]] || { echo "Android NDK not found at $ndk" >&2; exit 1; }

export CARGO_TARGET_DIR="$here/target"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/${target}${api}-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export AR_aarch64_linux_android="$bin/llvm-ar"

cd "$here"
cargo_args=(--locked --release --target "$target")
if [[ "${MUNIA_CLOUD_DEBUG:-0}" == 1 ]]; then cargo_args+=(--features cloud-dev); fi
if [[ "${MUNIA_DIAGNOSTICS_LOG:-0}" == 1 ]]; then cargo_args+=(--features diagnostics-log); fi
cargo build "${cargo_args[@]}"
mkdir -p "$out/arm64-v8a"
cp "$CARGO_TARGET_DIR/$target/release/librelay_jni.so" "$out/arm64-v8a/librelay_jni.so"
