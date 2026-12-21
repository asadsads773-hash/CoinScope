#!/usr/bin/env bash
set -euo pipefail
echo 'Retired V12 account migration. Use the main application with separate OKX demo and real environments.' >&2
exit 78
# Historical procedure retained for audit only.
cd /home/csx/coinscope09/v12
exec 9>cutover.lock
flock -n 9
app(){ docker compose -f compose.v12.yaml "$@"; }
test ! -e state/revision1-backup.sqlite
test ! -e revision1
test "$(docker inspect -f '{{.Config.Image}}' coinscope-v12-shadow-1)" = coinscope-v12:shadow1
runuser -u csx -- python3 -B verify-v12.py active
(cd update && sha256sum -c upgrade.sha256 && runuser -u csx -- python3 -B upgrade-v12.py)
docker build --network none -q -f update/quant/Dockerfile.v12 -t coinscope-v12:shadow2 update/quant
# Do not stop the original observer until it has committed this 4H decision.
python3 - <<'PY'
import json,time
s=json.load(open('state/public/unified.json'))
assert not s['positions'] and s['end']==int(time.time()//14400)*14400000
PY
mkdir revision1
cp -a quant compose.v12.yaml verify-v12.py revision1/
app stop -t 15 shadow
(cd update && runuser -u csx -- python3 -B upgrade-v12.py prepare) || { app start shadow; exit 1; }
cp -a update/quant/. quant/
cp -a update/{compose.v12.yaml,verify-v12.py} .
sha256sum -c update/upgrade.sha256 --ignore-missing
app up -d --wait --wait-timeout 180 --no-build --no-deps --pull never shadow
for i in {1..30}; do
    if runuser -u csx -- python3 -B verify-v12.py active 2>/dev/null; then exit 0; fi
    sleep 5
done
app logs --tail 6 shadow
exit 1
