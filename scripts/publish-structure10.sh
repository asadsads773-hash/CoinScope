#!/usr/bin/env bash
# Run as the deployment user in an authorized Docker maintenance session.
set -euo pipefail
root="$HOME/coinscope09/v10"
cd "$root"
sha256sum -c v102.sha256
mkdir -p frontend
tar xzf v102.tgz -C frontend
entry=$(grep -oE 'index-[A-Za-z0-9_-]+\.js' frontend/dist/index.html | head -1)
test -n "$entry"
cat >frontend/Dockerfile <<'EOF'
FROM coinscope-frontend:research10
COPY --chown=node:node dist/ /app/dist/
EOF
printf 'services:\n  frontend:\n    image: coinscope-frontend:research102\n' > compose.research102.yaml
cd /srv/coinscope
app() { sudo -n docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml -f compose.research10.yaml "$@"; }
echo 'f3a75a997fa7386b4c401003b5e30bdcde314c0e590d4fa746530a35d9bf9073  compose.research10.yaml' | sha256sum -c -
app config -q
test "$(sudo -n docker inspect -f '{{.Config.Image}}' "$(app ps -q frontend)")" = coinscope-frontend:research10
sudo -n docker ps --format '{{.Names}} {{.ID}}' | sort > "$root/before-ui"
sudo -n docker build --network none -t coinscope-frontend:research102 "$root/frontend"
if test -e compose.research102.yaml; then
  cmp "$root/compose.research102.yaml" compose.research102.yaml
else
  sudo -n install -m 644 "$root/compose.research102.yaml" compose.research102.yaml
fi
app -f compose.research102.yaml config -q
rollback() { app up -d --no-build --no-deps --pull never frontend; }
trap rollback ERR
app -f compose.research102.yaml up -d --no-build --no-deps --pull never frontend
ok=no
for i in {1..25}; do
  if curl -fsS --max-time 3 http://127.0.0.1:5173/quant-research | grep -F "$entry" >/dev/null &&
     curl -fsS --max-time 3 "http://127.0.0.1:5173/assets/$entry" | cmp - "$root/frontend/dist/assets/$entry" &&
     test "$(curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/api/quant/research/accounts)" = 401; then
     ok=yes; break
  fi
  sleep 2
done
test "$ok" = yes
trap - ERR
sudo -n docker ps --format '{{.Names}} {{.ID}}' | sort > "$root/after-ui"
diff "$root/before-ui" "$root/after-ui" || true
echo "Verified $entry"
