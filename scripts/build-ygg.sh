#!/usr/bin/env bash
# yggdrasil-lite is linked directly into sccore; no tcp_node executable is packaged.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
exec "$ROOT/scripts/build-core.sh"
