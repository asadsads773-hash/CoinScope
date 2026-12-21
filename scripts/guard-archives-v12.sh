#!/usr/bin/env bash
set -euo pipefail
cd /home/csx/coinscope09/v12
exec 9>cutover.lock
flock -n 9
guard(){
  test "$(cat ../state/STOP)" = V12_ARCHIVED
  test -s ../monitor10/state/archive-v12.json
  sha256sum -c --quiet frozen.sha256
  diff -u <(sort frozen.sha256) <(find ../state/alpha0{5,6,7} ../monitor10/state/zones4h-v1 -type f -exec sha256sum {} + | sort)
}
guard
test "$(docker inspect -f '{{.Config.Image}}' coinscope-monitor10-monitor-1)" = coinscope-monitor10:archive12
echo 'f830182eee00925d1e3ce6a045cbf9b1206475d3a3d1298fcfce9745e9dd8947  update/research_monitor10.py' | sha256sum -c -
printf 'FROM coinscope-monitor10:archive12\nCOPY research_monitor10.py /monitor/\nENV V12_ARCHIVE=1\n' | docker build --network none -q -t coinscope-monitor10:archive12r2 -f - update
printf 'services:\n  monitor:\n    image: coinscope-monitor10:archive12r2\n    environment:\n      V12_ARCHIVE: "1"\n' >monitor2.yaml
cp -an monitor.yaml revision1/monitor.yaml
cp monitor2.yaml monitor.yaml
(cd ../monitor10 && docker compose -p coinscope-monitor10 -f compose.monitor10.yaml -f ../v12/monitor.yaml up --no-build --pull never --wait --wait-timeout 120 --no-deps -d monitor)
guard
python3 - <<'PY'
import json,time
p='../monitor10/state/'
m=json.load(open(p+'public/monitor.json'))
d=json.load(open(p+'archive-v12.json'))
assert m['archivedAt']==d['at'] and 0<=time.time()-m['at']/1000<180
assert m['paper']==d['paper'] and m['plans']==d['plans']
print('Archive verified, monitor online')
PY
