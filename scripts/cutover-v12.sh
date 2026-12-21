#!/usr/bin/env bash
set -euo pipefail
echo 'Retired V12 account migration. Use the main application with separate OKX demo and real environments.' >&2
exit 78
# Historical procedure retained for audit only.
cd /home/csx/coinscope09/v12
exec 9>cutover.lock
flock -n 9
root=$PWD
old(){ (cd ../release && docker compose --env-file .env.research -p coinscope-research -f compose.research.yaml "$@"); }
mon(){ (cd ../monitor10 && docker compose -p coinscope-monitor10 -f compose.monitor10.yaml "$@"); }
app(){ docker compose -f compose.v12.yaml "$@"; }
restore_test(){
  bash ../release/scheduled-backup-research.sh
  latest=$(ls -d /srv/coinscope-research-backups/20*T*Z | tail -1)
  test -f "$latest/snapshot.json"
  test "$(stat -c %Y "$latest/snapshot.json")" -gt "$(($(date +%s)-300))"
  echo "$latest"
  docker run --pull never --rm --network none --user 10001:10001 --tmpfs /tmp:rw,mode=1777,size=400m -v "$latest:/backup:ro" coinscope-research-observer:v9 python quant/research_snapshot.py restore /backup /tmp/restore
}
test ! -e ../state/STOP
test ! -e ../monitor10/state/archive-v12.json
test ! -e state/shadow.sqlite
! grep -q '^V12_MODE=' .env || exit 1
python3 -B verify-v12.py
test "$(docker inspect -f '{{.Config.Image}}' coinscope-research-observer-1)" = coinscope-research-observer:v9
test "$(docker inspect -f '{{.Config.Image}}' coinscope-monitor10-monitor-1)" = coinscope-monitor10:bridge
docker exec coinscope-research-observer-1 python quant/research_service.py audit
printf 'FROM coinscope-monitor10:bridge\nCOPY research_monitor10.py /monitor/\n' | docker build --network none -q -t coinscope-monitor10:archive12 -f - legacy
printf 'FROM coinscope-research-observer:v9\nCOPY research_service.py /research/quant/\n' | docker build --network none -q -t coinscope-research-observer:archive12 -f - legacy
printf 'services:\n  monitor:\n    image: coinscope-monitor10:archive12\n    environment:\n      V12_ARCHIVE: "1"\n' >monitor.yaml
printf 'services:\n  observer:\n    image: coinscope-research-observer:archive12\n    environment:\n      V12_ARCHIVE: "1"\n' >observer.yaml
mon -f "$root/monitor.yaml" config -q
old -f "$root/observer.yaml" config -q
restore_test
touch state/INIT
printf '\nV12_MODE=shadow\n' >>.env
app up -d --wait --wait-timeout 180 --no-build --no-deps --pull never shadow
for i in {1..30}; do python3 -B verify-v12.py active 2>/dev/null && break; sleep 5; done
python3 -B verify-v12.py active
old stop -t 90 observer
mon -f "$root/../bridge/compose.planbridge.yaml" stop monitor
restore_test
tar czf monitor-before.tgz -C ../monitor10 state
tar tzf monitor-before.tgz >/dev/null
python3 - <<'PY'
import json,time,pathlib
p=pathlib.Path('../monitor10/state')
raw=(p/'public/monitor.json').read_bytes()
d=json.loads(raw)
assert 0<=time.time()-d['at']/1000<300 and len(d['plans'])==len(d['paper'])==3
with (p/'archive-v12.json').open('xb') as f:f.write(raw)
PY
printf V12_ARCHIVED >../state/STOP
find ../state/alpha0{5,6,7} ../monitor10/state/zones4h-v1 -type f -exec sha256sum {} + >frozen.sha256
old -f "$root/observer.yaml" up -d --no-deps --no-build --pull never observer
mon -f "$root/monitor.yaml" up -d --no-deps --no-build --pull never monitor
sleep 12
docker exec coinscope-research-observer-1 python quant/research_service.py audit
sha256sum -c --quiet frozen.sha256
python3 - <<'PY'
import json
d=json.load(open('../state/public/status.json'))
m=json.load(open('../monitor10/state/public/monitor.json'))
assert d['archived'] and not d['active'] and len(d['accounts'])==7 and m['archivedAt']
print('archived',len(d['accounts']),m['archivedAt'])
PY
python3 -B verify-v12.py active
