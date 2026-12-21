# CoinScope 三市场研究首版

2026-12-14。三个外部项目分别提供价格行为、支撑阻力、因子搜索的设计参考。独立实现，不加载外部项目代码、权重或交易接口。只研究 OKX BTC、XAU、QQQ 的 USDT 永续，不等同于现货黄金或纳指本身。

## 验证和复算

在项目根目录运行。首次采集需要 curl 和可访问 OKX 公开行情的网络。有缓存时复用原截止时间，另一次研究应另建目录。最后一条命令会更新网页静态快照。

```powershell
py -3.12 -B -m unittest discover -s quant -p test_research10.py
py -3.12 -B quant/research_markets10.py --out output/v10/okx
py -3.12 -B scripts/check-structure-parity.py
py -3.12 -B quant/research_factors10.py output/v10/okx
node scripts/verify-structure10.mjs output/v10/okx output/v10/okx/factors-fde34ded446a66a6.json
```

不同快照请将最后一个参数换成上一行输出文件。保留原始响应、audit.json 和 trades.json。初始实验保留在构建包内。登录操作员可在研究页顶部查看每日实验复算和最新收盘。AI 页面提供人工预览，未验证付费模型效果。

区域比较从 2026-09-08 16 UTC 到 12-14 04 UTC。每个品种预热及历史共 997 根，290 次结算。仓位为当时权益一半，按单边 14 或 28 基点估算交易摩擦。结算用真实费率和同时刻开盘价近似。回撤仅按平仓采样。缺少盘口、强平、资本机会成本和独立终测。滚动筛选使用共同的最近窗口，46 天中 8 天有仓位，两个成本口径均输给空仓。零晋级。

## 服务器

目录为 ~/coinscope09/v10。普通用户 cron 按 UTC 运行。4H 收盘后第 2、7、12 分钟使用同一锁和不可覆盖快照。超过 15 分钟标记迟到。首次手工采样迟到，旧版本保留。每日 00:21 复算最近 96 天，限时 480 秒，低优先级，剩余空间不足 5 GiB 或 daily 达到 1 GiB 时停止。2027-06-13 00 UTC 前结束采集，之后 cron 空返回。没有模拟订单或生产数据库访问。

```bash
cd ~/coinscope09/v10
sha256sum -c first.sha256
crontab -l | grep coinscope09/v10
ls -lt observations daily
tail -n 20 forward.log daily.log
```

首次任务前日志可能尚未创建。缺档应保留。启动文件为 research_forward_v102.py（来自 quant/research_forward10.py）、research-daily10.sh 及两个同名 Python 采集和筛选文件。安装使用 bash install-forward10.sh。暂停时只移除上述两条用户 cron。

## V10.6 常驻验证

2026-12-14 已发布 monitor106，保留 live11 镜像。服务器目录 ~/coinscope09/monitor10，compose.monitor10.yaml 和 quant/ 下的 Dockerfile.monitor10、research_monitor10.py、research_markets10.py、research_forward10.py、research_factors10.py 构成独立服务。镜像基于已有 observer:v9，运行用户 1000，不联网。上游采集仍使用 v10 用户 cron。旧版日检脚本只给组合净损益。新容器按输入指纹、逐折选择及全量净收益复核，额外分解价格、资金费和成本。跨版本复算忽略程序本身的哈希差异，保留原始结果指纹。

前端 server.mjs 对 monitor 请求用现有 accounts 接口进行操作员身份检查，仅在返回 200 JSON 后读取只读目录。仅生产代理提供此路由。站内异常提示按分钟刷新，不发送外部消息。日检状态 live 仅代表合约状态，不能证明深度或当前账户可交易。AI 页需手动选择并确认。条件计划与影子模拟各自独立，后者按原量价聚类规则记录，未成交或缺样时不推算收益。

每日 UTC 00:45 宿主机执行 backup-monitor10.sh。备份与原件同机。2027-06-13 UTC 到期后停止新增观测，容器休眠。发布脚本绑定 live11 基线，后续版本须基于当前镜像并保留 compose.monitor106.yaml，避免覆盖更新。以下命令仅针对本次服务。

```bash
cd ~/coinscope09/monitor10
sudo docker compose -f compose.monitor10.yaml ps
sudo docker compose -f compose.monitor10.yaml logs --tail 10
bash backup-monitor10.sh
sha256sum -c backup/$(date -u +%Y%m%d).tgz.sha256
# 仅在需要恢复 live11 前端时执行
# sudo -v && bash publish-monitor10.sh rollback
```
