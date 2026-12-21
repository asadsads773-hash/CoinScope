#!/usr/bin/env bash
set -euo pipefail
cd "$HOME/coinscope09/workbench11"
exec 9>publish.lock
flock -n 9
root=$PWD
sha256sum -c release.sha256
mkdir -p web
tar xzf web.tgz -C web
entry=$(grep -oE 'index-[a-zA-Z0-9_-]+\.js' web/dist/index.html | head -1)
grep -q '三市场对比' "web/dist/assets/$entry"
grep -q '因子筛选回放' web/dist/assets/Workbench-*.js
printf 'FROM coinscope-frontend:hedge107\nCOPY --chown=node:node dist/ /app/dist/\n' >web/Dockerfile
printf 'services:\n  frontend:\n    image: coinscope-frontend:workbench11\n' >compose.workbench11.yaml
cd /srv/coinscope
sha256sum -c "$root/base.sha256"
if [[ ${1:-} == check ]]; then echo "Ready $entry"; exit; fi
sudo -v
app(){ sudo -n docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml -f compose.research10.yaml -f compose.live11.yaml -f compose.monitor106.yaml -f compose.hedge107.yaml "$@"; }
rollback(){ app up -d --no-build --no-deps --wait --pull never frontend; }
image=$(sudo -n docker inspect -f '{{.Config.Image}}' "$(app ps -q frontend)")
if [[ ${1:-} == rollback ]]; then test "$image" = coinscope-frontend:workbench11; rollback; exit; fi
test "$image" = coinscope-frontend:hedge107
backend=$(app ps -q backend)
test -n "$backend"
sudo -n docker build --network none -t coinscope-frontend:workbench11 "$root/web"
if [[ -e compose.workbench11.yaml ]]; then cmp compose.workbench11.yaml "$root/compose.workbench11.yaml"
else sudo -n install -m 644 "$root/compose.workbench11.yaml" compose.workbench11.yaml; fi
app -f compose.workbench11.yaml config -q
trap rollback ERR
app -f compose.workbench11.yaml up -d --wait --wait-timeout 120 --no-build --no-deps --pull never frontend
for url in / /comparison /factors /overview; do
 curl -fsS --retry 3 --retry-connrefused "http://127.0.0.1:5173$url" | grep -F "$entry" >/dev/null
done
curl -fsS "http://127.0.0.1:5173/assets/$entry" | cmp - "$root/web/dist/assets/$entry"
test "$(curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/api/quant/research/monitor)" = 401
test "$backend" = "$(app ps -q backend)"
trap - ERR
echo "Published $entry"
