#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
: "${1:?snapshot directory}" "${2:?new destination directory}"
[[ $2 == /* && ! -e $2 ]]
python3 quant/research_snapshot.py restore "$1" "$2"
touch "$2/.snapshot.lock" "$2/alpha04/.queue.lck"
mkdir "$2/public"
chmod 755 "$2/public"
if [[ $EUID == 0 ]]; then chown -R 10001:10001 -- "$2"; else echo "Set ownership of the new directory to container uid 10001 before starting"; fi
