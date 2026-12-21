# 2026-12-14 CoinScope 接管记录

服务器以文件和镜像部署，未同步 Git。北京 10:00 交接快照合计 69,749.09 USDT，两个永续账户当时尚未调仓。Windows 两个 STOP 保留。服务器首次恢复演练使用 ~/coinscope09/recovery-test，初备位于 /srv/coinscope-research-backups/initial。禁止用交接包覆盖新记录。

| Windows output/alpha09/final | SHA-256 |
|---|---|
| release.tar | 0a1bdddcbaaf3741d1defd4a6f21c667663cd5e50a842568b61a5e36919788c6 |
| state.tar | 2b0504ff6939056da60e5ab5bda0bd457cae526e18a2e1ade808fa0841949614 |

## SSH 恢复后先核对账本

通过 ssh coinscope 登录，用 csx 在 Bash 执行。先检查两个账户的事件数、缺档和订单，未成交不得补单。

~~~bash
cd ~/coinscope09/release
export RESEARCH_DATA=/home/csx/coinscope09/state
dc() {
  sudo env RESEARCH_DATA="$RESEARCH_DATA" RESEARCH_MODE=active docker compose --env-file .env.research -p coinscope-research -f compose.research.yaml --profile offline "$@"
}
dc ps -a
dc logs --tail 10 observer
dc exec -T observer python quant/research_service.py audit
dc exec -T observer python quant/research_service.py health
dc exec -T observer python - <<'PY'
from pathlib import Path
import datetime as dt,json
slot=int(dt.datetime(2026,12,14,4,tzinfo=dt.timezone.utc).timestamp())//14400
for name in ("alpha06/shadow2","alpha07/forward"):
    p=Path("output")/name/f"{slot}.json"
    if not p.exists():
        print(name,"missing")
        continue
    a=json.loads(p.read_bytes())
    print(name,a["received"],a["status"],a["nav"],a["funding"],a["orders"])
PY
~~~

仅在维护窗口使用 dc stop observer 和 dc start observer。不要再起第二个写入端。离线队列启动待确认，以下命令只处理 queue。

~~~bash
sudo docker image inspect coinscope-research-offline:v9 --format '{{.Id}}' || dc build queue
dc up -d --no-build --no-deps queue
dc exec -T queue python -m pip check
dc logs --tail 20 queue
~~~

## 每日备份待安装

Windows 项目根目录运行 scp scripts/scheduled-backup-research.sh coinscope:coinscope09/ 后在服务器核对脚本。确认服务器时区为 UTC、cron 运行，先测试成功才安装计划。20 GiB 总量与 5 GiB 可用空间保护触发时需人工转存旧备份，检查日志。备份与主机同故障域，仍需异地副本。

~~~bash
(
set -eu
cd ~/coinscope09
systemctl is-active cron
test "$(date +%z)" = +0000
sudo install -o root -g root -m 0750 scheduled-backup-research.sh /usr/local/sbin/coinscope-research-backup
sudo /usr/local/sbin/coinscope-research-backup
sudo test ! -e /etc/cron.d/coinscope-research
echo '20 2 * * * root /usr/local/sbin/coinscope-research-backup' | sudo tee /etc/cron.d/coinscope-research
)
sudo journalctl -t coinscope-backup -n 10
~~~

手工备份与恢复至隔离目录，恢复目录不创建 TAKEOVER。

~~~bash
cd ~/coinscope09/release
stamp=$(date -u +%Y%m%dT%H%M%SZ)
backup=/srv/coinscope-research-backups/manual-$stamp
sudo env RESEARCH_DATA=/home/csx/coinscope09/state bash scripts/backup-research.sh "$backup" &&
sudo bash scripts/restore-research.sh "$backup" "$HOME/coinscope09/check-$stamp" &&
sudo docker run --rm --network none --read-only -v "$HOME/coinscope09/check-$stamp:/research/output:ro" coinscope-research-observer:v9 python quant/research_service.py audit
~~~

## 主应用发布与回滚

原服务配置备份在 ~/coinscope09/ui/before.yaml。当前生产镜像基于原版本加入研究面板和只读接口，保留服务器现有源码版本差异。后续发布必须保留只读挂载并确认构建包含研究组件。不要直接用默认 Compose 重建。

~~~bash
cd /srv/coinscope
app() {
  sudo docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml "$@"
}
app -f compose.research09.yaml ps backend frontend
curl -fsS http://127.0.0.1:8080/actuator/health
curl -sS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:5173/api/quant/research/accounts
~~~

仅在决定回滚时运行下段。旧镜像缺失立即停止。仅替换前后端，不触碰研究账户和数据库。恢复新版时把下方覆盖文件换回 compose.research09.yaml 并重复健康检查。

~~~bash
(
set -eu
sudo docker image inspect coinscope-backend:before-research09 coinscope-frontend:before-research09 --format '{{.Id}}'
rollback=$(mktemp)
cat > "$rollback" <<'YAML'
services:
  backend:
    image: coinscope-backend:before-research09
  frontend:
    image: coinscope-frontend:before-research09
YAML
app -f "$rollback" config -q
app -f "$rollback" up -d --no-build --no-deps --pull never backend frontend
)
~~~

## 2026-12-14 研究页面增量发布

公网路径 /quant-research，首页和侧栏均可进入。历史汇总来自已通过清单校验的 alpha07、alpha08 CSV，更新命令为 py -3.12 scripts/export-research-history.py，重新构建前端后生效。历史摘要随网页静态资源分发，不包含私有账户数据。七个账户继续通过有权限的会话读取 /api/quant/research/accounts，浏览器每分钟刷新。

本次发布从服务器原前端源码独立构建，仅包含研究页面、入口、历史汇总和模拟账户组件。未发布工作区交易功能。源码与构建产物在 ~/coinscope09/ui10，归档 ui10.tgz 的 SHA-256 为 af5e3a220dca9aff57b714010b9eaca00307a1841ac810506c8c4521a864ce8c。公网入口 index-BMr4Lqgh.js。服务器保留 frontend:research09 对应旧版本，具体镜像名为 coinscope-frontend:research09。

后续维护在 /srv/coinscope 执行以下命令。仅检查不会重启服务。

~~~bash
cd /srv/coinscope
app09() {
  sudo docker compose -p coinscope -f compose.yaml -f compose.fusion.yaml -f compose.deployment.yaml -f compose.research09.yaml "$@"
}
app09 -f compose.research10.yaml ps frontend backend
~~~

仅在决定回滚新研究页时执行下段，保持后端和观察服务不变。

~~~bash
app09 up -d --no-build --no-deps --pull never frontend
~~~

恢复研究页时执行下段。

~~~bash
app09 -f compose.research10.yaml up -d --no-build --no-deps --pull never frontend
~~~
