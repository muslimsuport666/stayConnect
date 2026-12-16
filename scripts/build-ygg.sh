#!/usr/bin/env bash
# Собирает yggdrasil-lite tcp_node под Android и кладёт в app/src/main/jniLibs/<abi>/libyggnode.so.
# Исполняемый файл под видом .so: только из nativeLibraryDir Android разрешает запуск бинарников.
set -euo pipefail
YGG=${YGG:-$HOME/yggdrasil-lite}
SDK_ROOT=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Android/Sdk"}}
if [[ -z "${NDK:-}" ]]; then
  NDK=$(find "$SDK_ROOT/ndk" -mindepth 1 -maxdepth 1 -type d -print 2>/dev/null | sort -V | tail -1)
fi
[[ -d "$NDK" ]] || { echo "Android NDK not found; set NDK or install one under $SDK_ROOT/ndk" >&2; exit 1; }
[[ -f "$YGG/Cargo.toml" ]] || { echo "Yggdrasil source not found; set YGG to a prepared yggdrasil-lite checkout" >&2; exit 1; }
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
ROOT=$(cd "$(dirname "$0")/.." && pwd)
export CARGO_TARGET_DIR=$ROOT/build/ygg
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$BIN/aarch64-linux-android29-clang
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER=$BIN/armv7a-linux-androideabi29-clang
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=$BIN/x86_64-linux-android29-clang
declare -A ABI=([aarch64-linux-android]=arm64-v8a [armv7-linux-androideabi]=armeabi-v7a [x86_64-linux-android]=x86_64)
for t in ${TARGETS:-aarch64-linux-android armv7-linux-androideabi}; do
  # Только std: фича transit выключена — узел лист, он подключается и отдаёт своё,
  # чужой трафик не пересылает (ничего лишнего на телефоне не крутится).
  (cd "$YGG" && cargo build --release --bin tcp_node --target "$t" --no-default-features --features std)
  mkdir -p "$ROOT/app/src/main/jniLibs/${ABI[$t]}"
  "$BIN/llvm-strip" -o "$ROOT/app/src/main/jniLibs/${ABI[$t]}/libyggnode.so" "$CARGO_TARGET_DIR/$t/release/tcp_node"
done
ls -la "$ROOT"/app/src/main/jniLibs/*/libyggnode.so
