#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
YGG_COMMIT=7f3c80ad8dbe98e69b9aacee427bd24688e11277
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
YGG="$WORK/yggdrasil-lite"
DIST="$ROOT/dist"
BUNDLE="$DIST/stayconnect-server-linux-x86_64"

if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
    echo "This script builds the Linux x86_64 server bundle only." >&2
    exit 1
fi

git clone --filter=blob:none https://github.com/vasil646srb/yggdrasil-lite.git "$YGG"
git -C "$YGG" checkout --detach "$YGG_COMMIT"
git -C "$YGG" apply "$ROOT/scripts/patches/yggdrasil-lite-socks.patch"
git -C "$YGG" apply "$ROOT/scripts/patches/yggdrasil-lite-settings.patch"

cargo test --manifest-path "$YGG/Cargo.toml" --features transit
cargo build --manifest-path "$YGG/Cargo.toml" --release --features transit --bin tcp_node
cargo test --manifest-path "$ROOT/core/Cargo.toml" --features ygg-ng-tracker,server-quorum
cargo build --manifest-path "$ROOT/core/Cargo.toml" --release --features ygg-ng-tracker,server-quorum --bin scserver
cargo build --manifest-path "$ROOT/core/Cargo.toml" --release --features ygg-ng-tracker --bin sctracker

mkdir -p "$DIST"
cp "$ROOT/core/target/release/scserver" "$DIST/stayconnect-scserver-linux-x86_64"
cp "$ROOT/core/target/release/sctracker" "$DIST/stayconnect-sctracker-linux-x86_64"
cp "$YGG/target/release/tcp_node" "$DIST/stayconnect-tcp-node-linux-x86_64"
mkdir -p "$BUNDLE"
cp "$DIST/stayconnect-scserver-linux-x86_64" "$BUNDLE/"
cp "$DIST/stayconnect-sctracker-linux-x86_64" "$BUNDLE/"
cp "$DIST/stayconnect-tcp-node-linux-x86_64" "$BUNDLE/"
cp "$ROOT/docs/server-linux.md" "$BUNDLE/README.md"
cp "$ROOT/scripts/patches/yggdrasil-lite-socks.patch" "$BUNDLE/"
cp "$ROOT/scripts/patches/yggdrasil-lite-settings.patch" "$BUNDLE/"
cp "$ROOT/LICENSE" "$BUNDLE/LICENSE"
cp "$ROOT/NOTICE" "$BUNDLE/NOTICE"
tar -czf "$BUNDLE/yggdrasil-lite-source.tar.gz" \
    --exclude=.git --exclude=target -C "$YGG" .
cp "$BUNDLE/yggdrasil-lite-source.tar.gz" "$DIST/stayconnect-yggdrasil-lite-source.tar.gz"
cp "$ROOT/scripts/patches/yggdrasil-lite-socks.patch" "$DIST/stayconnect-yggdrasil-lite-socks.patch"
cp "$ROOT/scripts/patches/yggdrasil-lite-settings.patch" "$DIST/stayconnect-yggdrasil-lite-settings.patch"
cp "$ROOT/LICENSE" "$DIST/stayconnect-yggdrasil-lite-MPL-2.0.txt"
printf '%s\n' \
    "Yggdrasil-lite source: https://github.com/vasil646srb/yggdrasil-lite/tree/$YGG_COMMIT" \
    'The source archive contains the pinned checkout with the SOCKS5 and Ygg settings patches applied.' \
    'The pinned upstream Cargo.toml declares MPL-2.0; see LICENSE and NOTICE.' \
    > "$BUNDLE/THIRD_PARTY_SOURCES.txt"
tar -czf "$DIST/stayconnect-server-linux-x86_64.tar.gz" -C "$DIST" stayconnect-server-linux-x86_64

printf 'Built server bundle: %s\n' "$DIST/stayconnect-server-linux-x86_64.tar.gz"
