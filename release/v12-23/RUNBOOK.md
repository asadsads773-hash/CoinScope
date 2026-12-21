# CoinScope V12 23 · 历史回测发布手册

本候选包只增加历史回测研究任务。它复用 `quant_research_job`、`quant_research_job_event` 和
`quant_research_type_setting` 表，新增 Java `/api/quant/research/backtests` 路由和
`ResearchBacktestPanel` 页面，并增加无宿主端口、无 OKX 凭证的 `research-quant` 计算服务。
原 `quant:8091`、`/live/*`、模拟盘/实盘交易服务均不改变。

## 交付件

- `compose.release.yaml`：覆盖 `backend`/`frontend`/`research-quant` 镜像和 23 的研究任务开关；`research-quant`
  只通过内部网络提供 `8091`，由 Java 的 `QUANT_RESEARCH_SERVICE_URL` 调用，不替换原 `quant` 服务。
- `config.example.env`：变量、默认关闭开关、镜像和隔离项目名样例；不含真实凭证。
- `migrations/V12_23__quant_research_job.sql`：任务、事件、单项开关三张表，可重复执行。
- `manifest.example.json`：源版本、输入摘要、迁移、验证和三个镜像字段模板。
- `release.sh`：`check/plan/apply/verify/rollback` fail-closed 入口。
- `evidence/`：本机专项测试、全量构建、前端类型检查/构建和未执行项记录。

## 部署前提

1. 目标为独立 Compose 项目，项目名含 `isolated`、`rehearsal` 或 `test`，端口只绑定 loopback。
2. 先在隔离数据库执行迁移。研究任务表与交易表隔离；不得注入 OKX 凭证、不得让研究服务加入交易私网。
3. 先以 `RESEARCH_JOBS_ENABLED=false`、`RESEARCH_SCHEDULE_ENABLED=false`、
   `RESEARCH_BACKTEST_ENABLED=false` 部署，确认原交易页、`quant:8091`、`research-quant:8091/health`
   和 `/live/*` 健康。`research-quant` 不接收 OKX 凭证，也不映射宿主端口。
4. 由操作员显式打开 `RESEARCH_JOBS_ENABLED` 和 `RESEARCH_BACKTEST_ENABLED` 后，才可提交研究任务。
   `RESEARCH_SCHEDULE_ENABLED` 固定为 false：23 只支持页面手动发起，不设置周期回测。

## 启动

```sh
cp config.example.env /protected/v12-23.env
# 编辑镜像、迁移和隔离项目变量
bash release.sh check --config /protected/v12-23.env
bash release.sh plan --config /protected/v12-23.env
bash release.sh apply --config /protected/v12-23.env
bash release.sh verify --config /protected/v12-23.env
```

## 手工验收

1. 以操作员登录，打开量化研究页的“历史回测”页签；访客必须被 403 拒绝。
2. 选择策略版本、`BTC-USDT-SWAP`/`ETH-USDT-SWAP` 或受支持现货、数据区间/根数、起始预算
   （200 USDT 只作参考）、成本和合约约束；提交前确认页面显示输入摘要、策略版本和种子。
3. 关闭页面再重开，按任务号或幂等键找回任务。任务状态、事件序号、输入摘要、结果、失败原因和导出文件
   必须持久化。
4. 对相同输入和版本提交两次，核对 `inputDigest/requestDigest`、成交明细、净值、指标、未成交原因和
   首尾权益逐笔对账一致；零成交量应为未成交原因，不能产生同根前视或重复资金费。
5. 在“单项停用”操作后确认新提交返回关闭，已排队任务保留；重新启用后可继续。

## 回退

1. 先关闭 `RESEARCH_JOBS_ENABLED` 和 `RESEARCH_BACKTEST_ENABLED`，停止新任务；等待运行中任务完成或保留租约状态。
2. 恢复上一版本 backend/frontend 镜像并停止 `research-quant`（或恢复上一版本 research-quant），保留
   `quant_research_job`、`quant_research_job_event`、
   `quant_research_type_setting` 及所有行、事件、结果和卷；禁止 `docker compose down -v`、删表或清卷。
3. 确认原 `/api/quant/backtests`、`/api/quant/research`、`quant:8091` 和 `/live/*` 可用；旧任务仍可按任务号重开。
4. 若迁移或功能异常，不得自动把失败任务转发到旧服务执行；先关闭入口并前向修复。

## 本机证据与缺口

- Java 专项：`QuantResearchDigestTest`、`QuantResearchBacktestRequestTest`、`QuantResearchJobRepositoryTest`、
  `QuantResearchJobServiceTest`、`QuantResearchBacktestControllerTest`、`QuantTradingServiceTest`、
  `QuantServiceClientTest`，共 50 项通过；后端打包跳过测试通过。
- Python 专项：`test_runner.py` 23 项与稳健性/扩展策略/指标回放/HTTP 回归 41 项通过。
- 前端专项：`researchBacktest.test.mjs` 12 项、`researchSubscription.test.mjs` 17 项通过；全量 533 项、
  `npm run typecheck` 和 `npm run build` 通过。
- 隔离本机检查：H2 MySQL 模式连续执行迁移两次成功，合并 Compose 配置有效，`research-quant` 无宿主端口、
  `read_only`、能力全删且未注入交易凭证。`release.sh check` 在 Docker daemon 不可达处明确失败。
- 未执行：Docker 镜像构建/摘要、隔离 Compose 部署、真实 MySQL 持久化重启、真实 OKX 公开数据、浏览器截图和回退演练。
  因此本包状态只能标为 `CANDIDATE_NOT_DEPLOYABLE`，不得声称“可部署”。
