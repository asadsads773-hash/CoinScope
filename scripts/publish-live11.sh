#!/usr/bin/env bash
set -euo pipefail
cd "$HOME/coinscope09/live11"
root=$PWD
exec 9>publish.lock
flock -n 9
sha256sum -c release.sha256
mkdir -p api web
tar xzf web.tgz -C web
grep -F '一键平仓' web/dist/assets/QuantStrategiesView-*.js >/dev/null
entry=$(grep -oE 'index-[a-zA-Z0-9_-]+\.js' web/dist/index.html | head -1)
echo 'e15634a423d48773ebeb111bd86e42b5afb0b0fb6bb0a7bbd139a964065dac24  ../ui/patch/app.jar' | sha256sum -c -
python3 - <<'PY'
import zipfile, re
from pathlib import Path
with zipfile.ZipFile('../ui/patch/app.jar') as old, zipfile.ZipFile('patch.zip') as patch:
    changed = set(patch.namelist())
    assert changed and changed.issubset(old.namelist())
    for name in changed:
        assert re.fullmatch(r'BOOT-INF/classes/com/stockvision/(auth/AuthSecurityConfiguration|quant/(BtcEventExecution|OkxTradingGateway|Quant(IncomeService|LiveController|LivePortfolio|LiveService|RealExecutionController|StrategyIncome)))(\$[^/]+)?\.class', name)
    with zipfile.ZipFile('api/next.jar','w') as dest:
        for item in old.infolist():
            source = patch if item.filename in changed else old
            dest.writestr(item,source.read(item.filename))
with zipfile.ZipFile('api/next.jar') as new, zipfile.ZipFile('../ui/patch/app.jar') as old:
    assert new.testzip() is None
    assert all(new.read(n)==old.read(n) for n in old.namelist() if n not in changed)
    assert b'close-batch' in new.read('BOOT-INF/classes/com/stockvision/quant/QuantRealExecutionController.class')
    print(len(changed),'classes checked')
Path('api/next.jar').replace('api/app.jar')
PY
printf 'FROM coinscope-backend:research09\nCOPY --chown=10001:10001 app.jar /app/app.jar\n' >api/Dockerfile
printf 'FROM coinscope-frontend:research10\nCOPY --chown=node:node dist/ /app/dist/\n' >web/Dockerfile
printf 'services:\n  backend:\n    image: coinscope-backend:live11\n  frontend:\n    image: coinscope-frontend:live11\n' >compose.live11.yaml
cd /srv/coinscope
sha256sum -c "$root/base.sha256"
app() { sudo -n docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml -f compose.research10.yaml "$@"; }
app config -q
rollback() { app up -d --no-build --no-deps --pull never backend frontend; }
if [[ ${1:-} == rollback ]]; then rollback; exit; fi
test "$(sudo -n docker inspect -f '{{.Config.Image}}' "$(app ps -q backend)")" = coinscope-backend:research09
test "$(sudo -n docker inspect -f '{{.Config.Image}}' "$(app ps -q frontend)")" = coinscope-frontend:research10
sudo -n docker build --network none -t coinscope-backend:live11 "$root/api"
sudo -n docker build --network none -t coinscope-frontend:live11 "$root/web"
if test -e compose.live11.yaml; then cmp compose.live11.yaml "$root/compose.live11.yaml"
else sudo -n install -m 644 "$root/compose.live11.yaml" compose.live11.yaml; fi
app -f compose.live11.yaml config -q
trap rollback ERR
app -f compose.live11.yaml up -d --wait --wait-timeout 150 --no-build --no-deps --pull never backend frontend
curl -fsS http://127.0.0.1:8080/actuator/health
curl -fsS http://127.0.0.1:5173/quant-real | grep -F "$entry" >/dev/null
curl -fsS "http://127.0.0.1:5173/assets/$entry" | cmp - "$root/web/dist/assets/$entry"
test "$(curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/api/quant/real/income)" = 401
trap - ERR
echo "Published $entry"
