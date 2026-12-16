#!/usr/bin/env bash
# Собирает Rust-ядро sccore под Android и кладёт в app/src/main/jniLibs/<abi>/libsccore.so.
# Аналог scripts/build-ygg.sh.
set -euo pipefail
SDK_ROOT=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Android/Sdk"}}
if [[ -z "${NDK:-}" ]]; then
  NDK=$(find "$SDK_ROOT/ndk" -mindepth 1 -maxdepth 1 -type d -print 2>/dev/null | sort -V | tail -1)
fi
[[ -d "$NDK" ]] || { echo "Android NDK not found; set NDK or install one under $SDK_ROOT/ndk" >&2; exit 1; }
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
ROOT=$(cd "$(dirname "$0")/.." && pwd)
CORE=$ROOT/core
export CARGO_TARGET_DIR=$ROOT/build/core
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$BIN/aarch64-linux-android29-clang
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER=$BIN/armv7a-linux-androideabi29-clang
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=$BIN/x86_64-linux-android29-clang
export CC_aarch64_linux_android=$BIN/aarch64-linux-android29-clang
export CC_armv7_linux_androideabi=$BIN/armv7a-linux-androideabi29-clang
declare -A ABI=([aarch64-linux-android]=arm64-v8a [armv7-linux-androideabi]=armeabi-v7a [x86_64-linux-android]=x86_64)
for t in ${TARGETS:-aarch64-linux-android armv7-linux-androideabi}; do
  (cd "$CORE" && cargo build --release --features android --target "$t")
  mkdir -p "$ROOT/app/src/main/jniLibs/${ABI[$t]}"
  "$BIN/llvm-strip" -o "$ROOT/app/src/main/jniLibs/${ABI[$t]}/libsccore.so" \
    "$CARGO_TARGET_DIR/$t/release/libsccore.so"
done
ls -la "$ROOT"/app/src/main/jniLibs/*/libsccore.so
