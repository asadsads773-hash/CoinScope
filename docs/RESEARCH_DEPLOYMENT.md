# CoinScope 研究账户接管与管理页

2026-12-14 已完成首轮接管。现有服务器请直接使用[第九阶段发布记录](RESEARCH_RELEASE_09.md)，下文新机示例目录与本次部署不同。不要在已接管的机器上重复初始化。

研究服务沿用本仓库 quant 下的冻结程序。observer 独占写入行情、五个现货模拟账户和两个永续模拟账户。queue 仅按需启用，禁网，每日最多一次，单任务沿用原有超时及去重约束，外层 200 秒。队列运行 alpha4_engine 已注册的七类工作，未把第八轮所有探索脚本自动注册。两者均不接触生产库或交易凭证，不公布端口。UTC 2027-06-13 00:00 后不再启动任务。

## 1. 演练和最终切换

在 Windows 项目根目录执行。PowerShell 7，Python 3.12。演练无需停止本地进程。新目录不可预先存在。压缩包保留原始代码字节，避免 Git 自动转换换行破坏冻结校验。

~~~powershell
./scripts/package-research.ps1 -Destination "$PWD/output/alpha09/rehearsal"
ssh -p 24422 csx@121.43.39.86 'mkdir -p ~/coinscope09/incoming'
~~~

实际传输命令如下，使用已配置的 SSH 登录方式。不要上传生产 .env 或私钥。

~~~powershell
$dir = "$PWD/output/alpha09/rehearsal"
scp -P 24422 "$dir/release.tar" "$dir/state.tar" "$dir/SHA256SUMS" csx@121.43.39.86:coinscope09/incoming/
~~~

首次在 Ubuntu 上预检，若服务资源不足则先不启用队列。每次使用全新的 release 和 state 目录。

~~~bash
set -eu
cd ~/coinscope09/incoming
sha256sum -c SHA256SUMS
date -u
timedatectl status
nproc
free -h
df -h .
docker version
docker compose version
docker stats --no-stream
systemctl is-enabled docker
mkdir ../v9 ../snapshot9
tar xf release.tar -C ../v9
tar xf state.tar -C ../snapshot9
cd ../v9
cp .env.research.example .env.research
export RESEARCH_DATA="$HOME/coinscope09/state9"
sudo bash scripts/restore-research.sh ../snapshot9 "$RESEARCH_DATA"
sudo chmod 711 "$RESEARCH_DATA"
bash scripts/deploy-research.sh
~~~

恢复后的目录属 UID 10001。rootless 或启用 userns-remap 时需改为映射后的宿主 UID。部署用户必须能对宿主目录执行 stat，若路径不可访问，可在受控 root shell 内使用同一绝对路径。仅需赋予目录穿越权限时可 sudo chmod 711 "$RESEARCH_DATA"。不要给原始账本开放写权限。代理在 .env.research 中填写容器可达的完整 URL，保留 TLS 验证，不使用宿主回环地址。使用独立的 Python 环境安装 websockets==15.0.1 后执行 python scripts/probe-research.py，探测只验证即时公开连接及少量消息。OKX 为可选探测源，未替换原策略的交易所。

确认演练能恢复全部七个账户后，先关闭演练容器。仅在服务器已可用时执行最终交接。离月初第 2 日 UTC 00:00 和周一 UTC 04:00 交易窗口至少留出一次完整迁移的时间。两个永续账户超过 15 分钟跳过当次窗口。现货按冻结逻辑在应调仓月份的首个可用实时快照决策，不用历史价回补。

~~~powershell
New-Item -ItemType File output/alpha06/STOP,output/alpha07/STOP
# 等待守护、核验和采集进程自然停止，核验进程最长约 15 分钟
./scripts/package-research.ps1 -Handoff -Destination "$PWD/output/alpha09/final"
~~~

确认生成 HANDOFF-READY，保留两个 STOP 文件，Windows 登录入口因 STOP 而退出。将上面的传输命令中 rehearsal 换为 final，服务器使用新目录 incoming-final、v9-final、snapshot-final、state-final，重新校验和恢复。禁止用演练包接管。确认本地无写者后才在新目录创建许可文件。

~~~bash
cd ~/coinscope09/v9-final
export RESEARCH_DATA="$HOME/coinscope09/state-final"
sudo chmod 711 "$RESEARCH_DATA"
sudo touch "$RESEARCH_DATA/TAKEOVER"
export RESEARCH_MODE=active
# 需要离线队列时，确认资源和网络后再设置 ENABLE_QUEUE=1
bash scripts/deploy-research.sh
~~~

## 2. 运维

所有命令在当前研究版本目录运行。把最终 RESEARCH_DATA、RESEARCH_MODE 和独立的 RESEARCH_TAG 写入该目录 .env.research，并确保 shell 变量与之一致。Docker daemon 须随服务器自启。账户服务与离线计算单独限额，日志由 Docker 按每容器 8 MiB × 3 轮转。采集目录 2 GB 硬停止阈值沿用原程序，低于预留磁盘时暂停写入，不删除交易历史。为整个 state 目录分配独立磁盘或文件系统配额，备份放到其他磁盘。健康检查告警需接入宿主监控，Docker 不会只因 unhealthy 自动重启。

~~~bash
export RESEARCH_DATA="$HOME/coinscope09/state-final"
dc() { docker compose -p coinscope-research --env-file .env.research -f compose.research.yaml "$@"; }
dc --profile offline config -q
dc ps
dc logs --tail 80 observer
bash scripts/check-research.sh
dc --profile offline up -d --build queue
dc --profile offline stop
dc start observer
sudo env RESEARCH_DATA="$RESEARCH_DATA" bash scripts/backup-research.sh "/mnt/backups/coinscope-$(date -u +%Y%m%dT%H%M%SZ)"
sudo bash scripts/restore-research.sh /mnt/backups/SELECTED /srv/coinscope-research/restored-new
~~~

定时备份安装方法见发布记录。备份目录限制访问，定期恢复演练。备份脚本使用双锁和 SQLite Online Backup，目录必须全新。

升级前保存旧镜像标签、代码包、环境配置和一致性备份。在新目录预演后停旧服务，再使用同一最新账本启动新镜像。回滚时同样先停写，切回旧镜像和代码，审计当前账本。冻结指纹不符或已有新成交时禁止直接回退历史数据库，保持停写并对账。回迁 Windows 前必须停止服务器并撤销 TAKEOVER，先迁回所有新增记录并验证，再移除本地 STOP。不得双写。

## 3. 现有项目管理页

本仓库 Spring Boot 新增 GET /api/quant/research/accounts，复用会话、X-Session-Account 和 TradingAuthorization.canTrade。Vue 在模拟盘量化页的收益卡下展示。接口默认读取 /run/coinscope-research/status.json。前后端需从包含本轮变更的当前工作区构建。研究 release.tar 不含生产前后端。

本地联调在项目根目录执行 py -3.12 -B quant/research_service.py export 或 export-watch，启动 Spring Boot 时设置 COINSCOPE_RESEARCH_STATUS_FILE 为 output/public/status.json 的绝对路径。服务端只挂载 state/public 目录，禁止挂载整个账本。现有主项目部署窗口中添加下面的覆盖文件，保持原生产项目名和其他原有覆盖文件。仅检查配置不会重启服务。

~~~bash
docker compose -f compose.yaml -f compose.research-ui.yaml config -q
~~~

本次已授权更新 backend 与 frontend。没有有效快照时管理页显示未接入或过期。金额按 USDT，当日以 UTC 零点切分，界面时间按北京时间显示。缺少上一日基准时显示空值。

