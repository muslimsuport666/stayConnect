#!/usr/bin/env bash
# Синхронизация радужной таблицы stayConnect между телефоном и узлами.
#
# Порядок работы:
#   1. Забираем каталог сетей с телефона (Room-база stayconnect.db).
#   2. Дополняем локальную таблицу новыми паролями и MAC (по хешу, без повторов).
#   3. Синхронизируем таблицу с хабом: забираем чужое и отдаём своё.
#
# Использование:
#   scripts/rainbow-sync.sh once     — разово
#   scripts/rainbow-sync.sh watch    — в цикле (каждые RAINBOW_INTERVAL секунд)
#   scripts/rainbow-sync.sh serve    — поднять хаб на этой машине
#
# Переменные окружения:
#   RAINBOW_BIN       путь к бинарю (по умолчанию rainbow/target/release/rainbow)
#   RAINBOW_TABLE     файл таблицы (по умолчанию rainbow/data/rainbow.rbt)
#   RAINBOW_HUB       адрес хаба, например http://192.168.1.10:8787
#   RAINBOW_TOKEN     токен доступа (ASCII), одинаковый на хабе и на узлах
#   RAINBOW_INTERVAL  период опроса в watch, секунд (по умолчанию 10)
#   RAINBOW_SERIAL    серийник устройства, если их несколько

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
BIN=${RAINBOW_BIN:-$ROOT/rainbow/target/release/rainbow}
TABLE=${RAINBOW_TABLE:-$ROOT/rainbow/data/rainbow.rbt}
HUB=${RAINBOW_HUB:-}
TOKEN=${RAINBOW_TOKEN:-}
INTERVAL=${RAINBOW_INTERVAL:-10}
PACKAGE=${RAINBOW_PACKAGE:-com.stayconnect.app}
DB_PATH=databases/stayconnect.db

usage() {
  sed -n "2,20p" "$0" | sed "s/^# \{0,1\}//"
}

need_bin() {
  if [ ! -x "$BIN" ]; then
    echo "нет бинаря $BIN — соберите: (cd $ROOT/rainbow && cargo build --release)" >&2
    exit 1
  fi
}

adb_cmd() {
  if [ -n "${RAINBOW_SERIAL:-}" ]; then
    adb -s "$RAINBOW_SERIAL" "$@"
  else
    adb "$@"
  fi
}

# Забрать базу с телефона вместе с журналом WAL: в WAL лежат свежие записи.
pull_db() {
  local dir=$1
  mkdir -p "$dir"
  local got=0
  if adb_cmd exec-out run-as "$PACKAGE" cat "$DB_PATH" > "$dir/stayconnect.db" 2>/dev/null && [ -s "$dir/stayconnect.db" ]; then
    got=1
  fi
  if [ "$got" = 0 ] && adb_cmd shell su -c "cat /data/data/$PACKAGE/$DB_PATH" > "$dir/stayconnect.db" 2>/dev/null && [ -s "$dir/stayconnect.db" ]; then
    got=1
  fi
  if [ "$got" = 0 ]; then
    adb_cmd pull "/data/data/$PACKAGE/$DB_PATH" "$dir/stayconnect.db" >/dev/null 2>&1 || true
    [ -s "$dir/stayconnect.db" ] && got=1
  fi
  if [ "$got" = 0 ]; then
    echo "не удалось забрать базу с телефона (нужен run-as отладочной сборки, root или adb pull)" >&2
    return 1
  fi
  # WAL и SHM — без них часть свежих записей не видна.
  for suffix in -wal -shm; do
    adb_cmd exec-out run-as "$PACKAGE" cat "$DB_PATH$suffix" > "$dir/stayconnect.db$suffix" 2>/dev/null || \
      adb_cmd shell su -c "cat /data/data/$PACKAGE/$DB_PATH$suffix" > "$dir/stayconnect.db$suffix" 2>/dev/null || true
  done
  echo "база с телефона: $dir/stayconnect.db"
}

# Один проход: база -> таблица -> хаб.
once() {
  need_bin
  local tmp
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' RETURN
  if adb_cmd get-state >/dev/null 2>&1; then
    pull_db "$tmp"
    "$BIN" add "$TABLE" --db "$tmp/stayconnect.db"
  else
    echo "телефон не подключён — обновляю таблицу только из прошлых данных"
  fi
  if [ -n "$HUB" ]; then
    "$BIN" sync "$TABLE" --url "$HUB" ${TOKEN:+--token "$TOKEN"}
  fi
}

case "${1:-once}" in
  once)
    once
    ;;
  watch)
    echo "слежу за базой, период ${INTERVAL} с (Ctrl+C — остановить)"
    while true; do
      once || true
      sleep "$INTERVAL"
    done
    ;;
  serve)
    need_bin
    mkdir -p "$(dirname "$TABLE")"
    [ -f "$TABLE" ] || "$BIN" create "$TABLE"
    exec "$BIN" serve "$TABLE" --addr "${RAINBOW_ADDR:-127.0.0.1:8787}" ${TOKEN:+--token "$TOKEN"}
    ;;
  *)
    usage
    ;;
esac
