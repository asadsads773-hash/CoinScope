#!/bin/bash
# One boot attempt, using the exact existing containers and volumes.
set -euo pipefail
here=$(dirname "$(readlink -f "$0")")
state() {
    docker inspect -f '{{.State.Status}}' "$1"
}
ensure_container() {
    local name=$1
    case "$(state "$name")" in
        running|restarting) ;;
        exited) docker start "$name" ;;
        *) echo "Manual review required for $name" >&2; exit 78 ;;
    esac
}
await_health() {
    local name=$1
    for ((n=0; n<36; n++)); do
        if [[ $(docker inspect -f '{{.State.Health.Status}}' "$name") == healthy ]]; then
            return 0
        fi
        sleep 5
    done
    echo "$name not healthy" >&2
    exit 1
}

for name in coinscope-mysql-1 coinscope-clickhouse-1 coinscope-quant-1 coinscope-backend-1; do
    [[ $(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$name") == coinscope ]] || exit 78
done
for name in coinscope-mysql-1 coinscope-clickhouse-1 coinscope-quant-1; do ensure_container "$name"; done
for name in coinscope-mysql-1 coinscope-clickhouse-1 coinscope-quant-1; do await_health "$name"; done

backend=coinscope-backend-1
if [[ $(state "$backend") != running ]]; then
    if ! bash "$here/check-v12-sessions.sh"; then
        echo 'Holding backend for manual review. Active strategies or unavailable session counts.' >&2
        exit 78
    fi
    ensure_container "$backend"
fi
await_health "$backend"
echo 'Existing CoinScope dependencies and backend healthy.'
