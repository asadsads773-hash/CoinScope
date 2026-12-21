#!/usr/bin/env bash
set -euo pipefail
cd /home/csx/coinscope09/v12api
exec 9>publish.lock
flock -n 9
root=$PWD
sha256sum -c release.sha256
test "$(sha256sum api/app.jar | cut -d' ' -f1)" = a3465029f70b637ba26ad29ecc49bb522e131cd3920df9a383febee62b0ee54a
mkdir -p web
tar xzf web.tgz -C web
entry=$(grep -oE 'index-[a-zA-Z0-9_-]+\.js' web/dist/index.html | head -1)
grep -l '盈利复核门槛' web/dist/assets/*.js >/dev/null
grep -l 'V12 公开市场研究' web/dist/assets/*.js >/dev/null
printf 'FROM coinscope-backend:hedge107\nCOPY --chown=10001:10001 app.jar /app/app.jar\n' >api/Dockerfile
printf 'FROM coinscope-frontend:unified12\nCOPY --chown=node:node server.mjs /app/server.mjs\nCOPY --chown=node:node dist/ /app/dist/\n' >web/Dockerfile
printf 'services:\n  backend:\n    image: coinscope-backend:v12r2\n  frontend:\n    image: coinscope-frontend:v12r2\n' >compose.v12r2.yaml
cd /srv/coinscope
sha256sum -c "$root/base.sha256" --quiet
if [[ ${1:-} == check ]]; then echo "Ready $entry"; exit; fi
app(){ docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml -f compose.research10.yaml -f compose.live11.yaml -f compose.monitor106.yaml -f compose.hedge107.yaml -f compose.workbench11.yaml -f compose.chartfix11.yaml -f compose.plotfix11.yaml -f compose.fusionpulse.yaml -f compose.marketfast.yaml -f compose.labmerge.yaml -f compose.bridge.yaml -f compose.periods.yaml -f compose.factorlab.yaml -f compose.marketlab.yaml -f compose.unifiedlab.yaml -f compose.unified12.yaml "$@"; }
switch_release(){ app "$@" up -d --wait --wait-timeout 180 --no-build --no-deps --pull never backend frontend; }
rollback(){ bash "$root/check-v12-sessions.sh" && switch_release; }
backend=$(docker inspect -f '{{.Config.Image}}' "$(app ps -q backend)")
frontend=$(docker inspect -f '{{.Config.Image}}' "$(app ps -q frontend)")
if [[ ${1:-} == rollback ]]; then
  test "$backend" = coinscope-backend:v12r2 && test "$frontend" = coinscope-frontend:v12r2 || exit 1
  rollback
  exit
fi
test "$backend" = coinscope-backend:hedge107
test "$frontend" = coinscope-frontend:unified12
docker exec coinscope-backend-1 sha256sum /app/app.jar | grep '^c317afefdbf024ece537cf8aa7063597190580216005af31395bdd42c0af44f7 '
docker build --network none -q -t coinscope-backend:v12r2 "$root/api"
docker build --network none -q -t coinscope-frontend:v12r2 "$root/web"
if test -e compose.v12r2.yaml; then cmp compose.v12r2.yaml "$root/compose.v12r2.yaml"
else install -m 644 "$root/compose.v12r2.yaml" compose.v12r2.yaml; fi
app -f compose.v12r2.yaml config -q
bash "$root/check-v12-sessions.sh"
trap 'trap - ERR; rollback' ERR
switch_release -f compose.v12r2.yaml
curl -fsS --retry 6 --retry-connrefused http://127.0.0.1:8080/actuator/health
for url in / /comparison /factors /quant-research /quant-strategies /quant-real /system/llm; do
 curl -fsS --retry 3 --retry-connrefused "http://127.0.0.1:5173$url" | grep -F "$entry" >/dev/null
done
curl -fsS "http://127.0.0.1:5173/assets/$entry" | cmp - "$root/web/dist/assets/$entry"
for url in quant/live/overview quant/real/overview quant/live/income quant/real/income; do
 test "$(curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/api/$url)" = 401
done
docker exec coinscope-backend-1 sha256sum /app/app.jar | grep '^a3465029f70b637ba26ad29ecc49bb522e131cd3920df9a383febee62b0ee54a '
trap - ERR
echo "Published $entry"
