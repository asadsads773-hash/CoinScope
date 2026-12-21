#!/usr/bin/env bash
set -euo pipefail
umask 077
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
state=/home/csx/coinscope09/state
dest=/srv/coinscope-research-backups
[[ $(date -u +%Y%m%d) -le 20270614 ]] || exit 0
trap 'logger -t coinscope-backup "Backup failed. Check storage and observer state"' ERR
test -f "$state/TAKEOVER"
test -d "$dest"
docker run --rm -i --pull never --network none --read-only --user 10001:10001 \
  --cap-drop ALL --security-opt=no-new-privileges --cpus .25 --memory 256m \
  --mount "type=bind,src=$state,dst=/research/output" \
  --mount "type=bind,src=$dest,dst=/backup" \
  coinscope-research-observer:v9 python - <<'PY'
import fcntl, os, shutil, signal, sys, time
from pathlib import Path
sys.path.insert(0, "quant")
import research_snapshot as snap
os.umask(0o077)
signal.alarm(420)
root = Path("output").resolve()
dest = Path("/backup")
def size(folder):
    return sum(p.stat().st_size for p in folder.rglob("*") if p.is_file())
with (root/"alpha04/.queue.lck").open("a+b") as queue:
    fcntl.flock(queue, fcntl.LOCK_EX)
    existing = size(dest)
    with (root/".snapshot.lock").open("a+b") as writer:
        fcntl.flock(writer, fcntl.LOCK_EX)
        required = size(root) + 64*1024**2
        if existing + required > 20*1024**3 or shutil.disk_usage(dest).free < required + 5*1024**3:
            raise SystemExit("Archive older backups off-host before resuming")
        snap.copy(root, dest/time.strftime("%Y%m%dT%H%M%SZ", time.gmtime()))
PY
logger -t coinscope-backup "Snapshot verified"
