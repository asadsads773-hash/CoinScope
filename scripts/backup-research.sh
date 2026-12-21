#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
: "${RESEARCH_DATA:?}" "${1:?supply new backup directory}"
[[ -f $RESEARCH_DATA/snapshot.json ]]
flock -w 240 "$RESEARCH_DATA/alpha04/.queue.lck" flock -w 180 "$RESEARCH_DATA/.snapshot.lock" python3 quant/research_snapshot.py save "$RESEARCH_DATA" "$1"
