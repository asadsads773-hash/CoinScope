#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$HOME/coinscope09/monitor10"
exec 9>backup.lock
flock -n 9
test "$(date +%s)" -lt 1812844800 || exit 0
test "$(df -Pk . | awk 'END{print $4}')" -gt 5242880
mkdir -p backup
day=$(date -u +%Y%m%d)
file=backup/$day.tgz
inputs=backup/$day-inputs.tgz
if ! test -s "$inputs.sha256"; then
  # Only completed daily inputs and immutable observations since yesterday UTC.
  (
    cd ../v10
    test -f "daily/$day/done"
    since=$(date -u -d 'yesterday 00:00' +%s)000
    { echo "daily/$day"; find observations -mindepth 1 -maxdepth 1 -type d | awk -F/ -v start="$since" '$2+0>=start'; } |
      tar --exclude='*.tmp' -czf "../monitor10/$inputs.tmp" -T -
  )
  tar -tzf "$inputs.tmp" >/dev/null
  mv "$inputs.tmp" "$inputs"
  sha256sum "$inputs" >"$inputs.sha256"
fi
sha256sum -c "$inputs.sha256"
if test -s "$file.sha256"; then sha256sum -c "$file.sha256"; exit; fi
test -s state/public/monitor.json
tar --exclude='*.tmp' --exclude='worker.lock' -czf "$file.tmp" state compose.monitor10.yaml quant
tar -tzf "$file.tmp" >/dev/null
mv "$file.tmp" "$file"
sha256sum "$file" >"$file.sha256"
sha256sum -c "$file.sha256"
