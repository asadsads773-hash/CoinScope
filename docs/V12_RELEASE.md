# CoinScope V12 上线记录

> 2026-12-18 修订。交易环境以[最新需求基线](V12_REQUIREMENTS.md)为准，仅保留 OKX 模拟盘与实盘。本文涉及旧账户运行、启动、迁移和恢复的内容均为历史记录，不再执行。

2026-12-15，北京时间。采用逐文件校验与容器发布，未推送 Git。部署基于已有的私有镜像及工作区改动，不能仅按仓库 HEAD 复原。

## 当前行为

- 交易工作台与量化研究总览读取同一个影子账户。量化研究 → 前向模拟显示曲线、成交、拒绝原因、样本门槛和历史对照。接口经现有操作者身份校验，数据由前端容器只读挂载。
- 唯一 V12 影子账户初始 200 USDT，仅请求 OKX 公开市场。BTC、XAU、QQQ、SPY 都按 USDT 永续合约研究。QQQ 和 SPY 为指数相关标的，不能等同于指数本身。K 线确认后每 4 小时最多决策一次，迟到 15 分钟不补开。15 分钟、1 小时、日、周参与确认。每分钟采样可能中断。
- 开平按一档对手价，单边另扣 14 bp，资金费使用实际结算率乘入场名义估算。单品种限一笔，QQQ、SPY 互斥。单笔计划风险最多 1 USDT，日损 3、周损 6 暂停开仓，回撤 5% 缩小新风险，8% 持久暂停。价格跳跃、缺档和深度不足可导致损失超出预算。部分行情异常只处理有证据的退出，账本不填造权益。
- 旧七账户与触区影子保留归档时估值及未结记录，未强制平仓。其权益不并入新账户。OKX 模拟盘和实盘均须单独授权启动。模型只提供人工确认后的诊断。
- 从第一版到修订 2 时已按空仓、独立复算、备份、单写锁、原始指纹和最后一条记录衔接。旧版未将拒绝理由文字写入哈希链，修订 2 开始写入。运行期按原约定截至 2027-06-13 00:00 UTC，最后 16 小时停止开仓，到期静默等待。
- 收盘对照不自动选优。最低观察 90 天、20 笔平仓、末窗 5 笔，三段压力成本与去极值复核仍须通过。界面仅提供早期筛查，独立验证、滚动复核、风险基准与人工审批仍须另行完成。

## 发布与检查

| 组件 | 线上版本 |
| --- | --- |
| 前端、后端 | coinscope-frontend:v12r2、coinscope-backend:v12r2 |
| 前端入口 SHA-256 | 4790ebdb6ebdd321ad3e851282ce24e5e0065869555d9edc95619a00259e0131 |
| 后端 app.jar SHA-256 | a3465029f70b637ba26ad29ecc49bb522e131cd3920df9a383febee62b0ee54a |
| 影子容器 | coinscope-v12:shadow2 |
| 四文件代码 SHA-256 | a43b168af59b47027cbdfd8d537152b32d2b40d738ff770fe5e4071cd074f6c9 |
| 旧数据采集、监控 | coinscope-research-observer:archive12、coinscope-monitor10:archive12r2 |

服务器检查命令在 SSH 登录后执行。核验需在行情正常、未到期时运行。脚本核对独占锁、行情时间、证据、现金流、交易量、费用、持仓、权益、哈希链并恢复验证最新 SQLite 副本。

```bash
cd ~/coinscope09/v12
python3 -B verify-v12.py active
sudo docker compose -f compose.v12.yaml ps
sudo docker compose -f compose.v12.yaml logs --tail 20 shadow
sudo sha256sum -c --quiet frozen.sha256
sudo bash ../v12api/check-v12-sessions.sh
```

暂停新增风险可创建 `~/coinscope09/v12/state/PAUSE`。现有持仓仍按规则处理。人工核实暂停原因和账本后才能恢复。切勿重复创建 INIT 或 UPGRADE-2。发生账本错误时停止影子写入，保留损坏文件和最新快照，在新路径恢复并复核缺失时段，禁止覆盖原文件或补造交易。state/backup 下为同机备份，含两份轮替日备份和月度快照，无法防范整机丢失。首次迁移前的旧七账户相同校验快照在 /srv/coinscope-research-backups/20261215T034314Z。

若前后端需回滚，先确认活动会话均为零，执行以下命令。它使用旧镜像 unified12 和 hedge107，不回滚影子账本。

```bash
cd ~/coinscope09/v12api
sudo bash publish-v12.sh rollback
```

历史切换脚本 cutover-v12.sh、activate-v12.sh、upgrade-v12.py、guard-archives-v12.sh 仅用于指定版本间的一次性迁移。常规恢复使用现存容器与原 Compose 配置。影子版本回退不得让旧写入器读取修订后的库。故障时保留新账本，先暂停再迁移修复。

## 复测

在本地工作区执行以下命令。最后两项依赖已保存的本地快照、Chrome 和测试环境。截图使用本地模拟登录与服务器真实只读行情快照。

```powershell
Push-Location quant
python -B -m unittest test_runtime12 test_reconcile12 test_unified12 test_plan_shadow test_research10
Pop-Location
Push-Location backend
mvn -o -B '-Dtest=OKXDemoGatewayTest,QuantLiveServiceTest,QuantStrategyIncomeTest,QuantIncomeServiceTest,QuantLivePortfolioTest,QuantLiveRequestTest,QuantMakerOrderTest,QuantNotionalSizingTest,QuantLiveRepositoryTest,QuantLiveControllerTest,BtcEventExecutionTest' test
Pop-Location
Push-Location frontend
npm test
npm run build
Pop-Location
node output/v12/release-check.cjs
python -B scripts/audit-v12-volume.py
```

16 点的 BTC 放量趋势最后三分之一有 12 个重叠样本，均为空头。价格变化扣单边 28 bp 后均值 +3.022%，剔除和最佳样本重叠的区间后 +0.139%。更早 9 月至 10 月不相交时段有 44 个样本，按相同口径为 −0.829%，用开盘价近似结算名义并加入历史资金费后为 −0.828%。没有真实历史盘口，均为开发期诊断。未调整策略，未晋级。
