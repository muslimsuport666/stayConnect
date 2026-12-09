#!/usr/bin/env bash
# Сервер-нотариус stayConnect за своим узлом Yggdrasil.
#   tcp_node: публичные пиры Yggdrasil; оверлейные порты 8080 (HTTP) и 8081 (Raft) открыты всем узлам,
#             исходящие к другим серверам кластера — через его SOCKS.
#   stayconnect-server: нотариус (журнал баллов, Raft), узел хранения, хранитель долей ключей.
# Телефонам нужен адрес http://[<адрес из data/ygg.log>]:8080 (Профиль → Сервер).
#
# Кластер: у всех серверов одинаковые data/notary.key и data/cluster.txt
# (строки «id http://[адрес]:8080 [адрес]:8081»), у каждого свой SC_NODE_ID.
# Первый в файле создаёт кластер, остальных лидер добавляет сам (файл перечитывается каждые 10 с).
set -euo pipefail
cd "$(dirname "$0")"
TCP_NODE=${TCP_NODE:-../build/ygg/release/tcp_node}
HTTP_PORT=${HTTP_PORT:-8080}
RAFT_PORT=${RAFT_PORT:-8081}
SOCKS=${SOCKS:-127.0.0.1:17720}
NODE_ID=${SC_NODE_ID:-srv1}
mkdir -p data
"$TCP_NODE" --key data/ygg.key --target 4 --socks "$SOCKS" \
    --forward 8080:$HTTP_PORT,8081:$RAFT_PORT --open 8080,8081 > data/ygg.log 2>&1 &
NODE_PID=$!
trap 'kill $NODE_PID 2>/dev/null' EXIT
for _ in $(seq 100); do grep -q "device address" data/ygg.log && break; sleep 0.2; done
YGG=$(grep "device address" data/ygg.log | awk '{print $3}')
[ -n "$YGG" ] || { echo "tcp_node не запустился, см. data/ygg.log"; exit 1; }
[ -f data/cluster.txt ] || echo "$NODE_ID http://[$YGG]:8080 [$YGG]:8081" > data/cluster.txt
echo "stayConnect: http://[$YGG]:8080 (узел $NODE_ID)"

export SC_ADDR=127.0.0.1:$HTTP_PORT SC_PUBLIC_PORT=8080 SC_YGG_ADDR=$YGG SC_SOCKS=$SOCKS
export SC_DB=${SC_DB:-data/stayconnect.db}
export SC_KEY=${SC_KEY:-data/node.key}                 # свой у каждого сервера
export SC_NOTARY_KEY=${SC_NOTARY_KEY:-data/notary.key} # общий для кластера
export SC_CLUSTER_FILE=${SC_CLUSTER_FILE:-data/cluster.txt} SC_NODE_ID=$NODE_ID
export SC_RAFT_DIR=${SC_RAFT_DIR:-data/raft} SC_RAFT_BIND=127.0.0.1:$RAFT_PORT
# Отпечаток сертификата подписи приложения (release.jks): аттестация пропустит только эту сборку.
export SC_APP_CERT_SHA256=${SC_APP_CERT_SHA256:-f13712d9b49987784a55220f6cba9f3b82db062a17a55cc76e7cb0a52d156d4e}
export SC_ATTESTATION=${SC_ATTESTATION:-required}
# OPENROUTER_API_KEY и SC_REGISTRATION_TOKEN задайте в окружении (или в data/env).
[ -f data/env ] && set -a && . data/env && set +a
./stayconnect-server
