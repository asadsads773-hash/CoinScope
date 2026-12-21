#!/usr/bin/env bash
set -euo pipefail
cd "$HOME/coinscope09/monitor10"
exec 9>publish.lock
flock -n 9
root=$PWD
sha256sum -c web.sha256
test -s state/public/monitor.json
mkdir -p web
tar xzf web.tgz -C web
entry=$(grep -oE 'index-[A-Za-z0-9_-]+\.js' web/dist/index.html | head -1)
cat > web/Dockerfile <<'EOF'
FROM coinscope-frontend:live11
COPY --chown=node:node server.mjs /app/server.mjs
COPY --chown=node:node dist/ /app/dist/
EOF
cat > compose.monitor106.yaml <<'EOF'
services:
  frontend:
    image: coinscope-frontend:monitor106
    volumes:
      - /home/csx/coinscope09/monitor10/state/public:/run/monitor10:ro
EOF
cd /srv/coinscope
sha256sum -c "$root/../live11/base.sha256"
echo '6e69b4adfa536191c283337b087b547da702f245997f1fabae599d00c57af6af  compose.live11.yaml' | sha256sum -c -
app(){ sudo -n docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml -f compose.research10.yaml -f compose.live11.yaml "$@"; }
rollback(){ app up -d --wait --no-build --no-deps --pull never frontend; }
if [[ ${1:-} == rollback ]]; then rollback; exit; fi
test "$(sudo -n docker inspect -f '{{.Config.Image}}' "$(app ps -q frontend)")" = coinscope-frontend:live11
sudo -n docker build --network none -t coinscope-frontend:monitor106 "$root/web"
if test -e compose.monitor106.yaml; then cmp compose.monitor106.yaml "$root/compose.monitor106.yaml"
else sudo -n install -m 644 "$root/compose.monitor106.yaml" compose.monitor106.yaml; fi
app -f compose.monitor106.yaml config -q
trap rollback ERR
app -f compose.monitor106.yaml up -d --wait --wait-timeout 90 --no-build --no-deps --pull never frontend
curl -fsS http://127.0.0.1:5173/quant-research | grep -F "$entry" >/dev/null
curl -fsS "http://127.0.0.1:5173/assets/$entry" | cmp - "$root/web/dist/assets/$entry"
test "$(curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/api/quant/research/monitor)" = 401
sudo -n docker exec coinscope-frontend-1 node -e 'const d=require("/run/monitor10/monitor.json"); if(d.report?.ranking.length!==9)process.exit(1)'
trap - ERR
echo "Published $entry"
