#!/usr/bin/env bash
# Install on the existing CoinScope host. No Compose recreation or Docker restart.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
test "$(id -u)" = 0
exec 9>/run/coinscope-recovery.lock
flock -n 9
units=/etc/systemd/system
bin=/usr/local/lib/coinscope-recovery
unit=coinscope-recovery.service
proxy=coinscope-build-proxy.socket
backup=/var/backups/coinscope-boot-v12
test -f "$units/$proxy"
if [[ ${1:-} == rollback ]]; then
    test -f "$backup/$proxy"
    cmp "$units/$proxy" "$proxy"
    cmp "$units/$unit" "$unit"
    systemctl disable --now "$unit"
    cp -p "$backup/$proxy" "$units/$proxy"
    systemctl daemon-reload
    exit
fi
sha256sum -c boot.sha256
test ! -e "$backup"
test ! -e "$bin"
test ! -e "$units/$unit"
echo "e67b2279aa42fbd0fb35f6371837b524685c5f0d633c4a4454bf4a17124102f8  $units/$proxy" | sha256sum -c -
install -d -m 0700 "$backup"
cp -p "$units/$proxy" "$backup/$proxy"
install -d -m 0755 "$bin"
install -m 0755 boot-v12.sh check-v12-sessions.sh "$bin/"
systemd-analyze verify "$PWD/$proxy" "$PWD/$unit"
install -m 0644 "$unit" "$units/"
install -m 0644 "$proxy" "$units/"
systemctl daemon-reload
systemctl enable --now "$unit"
systemctl is-enabled "$proxy" "$unit"
systemctl is-active "$proxy" "$unit"
systemd-analyze verify "$units/$proxy" "$units/$unit" docker.service
systemctl show "$proxy" -p Listen -p After -p Before
systemctl show "$unit" -p After -p Result -p WantedBy
test "$(systemctl show --value -p After "$proxy" | grep -cw docker.service || true)" = 0
curl --proxy http://172.17.0.1:17891 --max-time 9 -fsS -A CoinScope/12 https://www.okx.com/api/v5/public/time
echo
