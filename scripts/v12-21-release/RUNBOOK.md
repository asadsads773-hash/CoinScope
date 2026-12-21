# CoinScope V12 21 · 四市场状态分析发布手册

本包是第 21 项的增量候选发布物，只覆盖市场状态分析任务、对应页面和研究服务代码。
不修改原 `quant:8091`、`/live/*`、交易库或旧影子账户，不自动启用策略、实盘或交易写入。

## 前置版本

- 已部署并验证 20B：独立研究 `research-api` / `research-worker`、专用研究库和迁移 `001`–`007`。
- 已部署 20C 的 Java 研究任务鉴权与 `frontend/src/views/QuantResearchView.vue` 入口；本包后端已整合 20C 的任务 API、四市场输入冻结与服务器调度。
- Java 迁移：第 21 项没有新增 SQL 迁移；启动时创建 `quant_research_market_state_setting`（按市场持久停用开关），研究表仍使用 20B 迁移。
- 第 23 项使用独立的 `/api/quant/research/backtests` 路径；本项沿用 20C/21 的 `/api/quant/research/jobs` 与 `/api/quant/research/market-state/*`，部署前请确认目标版本与包内 `build-context/backend` 一致。

## 配置

`config.example.env` 只列变量名与安全默认值。部署人员从受保护文件注入 `RESEARCH_API_TOKEN`
和 `RESEARCH_INTERNAL_TOKEN`（两者必须相同），不要把真实令牌写入配置样例或 Git。

- 研究任务初始关闭：`RESEARCH_JOBS_ENABLED=false`、`RESEARCH_SCHEDULE_ENABLED=false`。
- `BACKEND_PORT`、`FRONTEND_PORT` 使用独立回环端口；`COMPOSE_PROJECT_NAME` 必须使用隔离项目名。
- 研究镜像必须包含 `market_state.py`、四市场 schema、`research_v12` 迁移和 Worker。
- 后端与研究服务之间只走内部网络；研究进程不接收 OKX 或交易库凭证。

## 检查与计划

```bash
bash release.sh plan --config /protected/v12-21-isolated.env
bash release.sh check --config /protected/v12-21-isolated.env
```

`plan` 只复算 `SHA256SUMS` 并打印受影响服务、前置迁移和回退边界。`check` 额外要求 Docker
可达、三个目标镜像已在本地、配置完整且 Compose 合并通过。缺证据时脚本以非零退出，不把候选包
当作可部署包。

## 隔离部署

1. 从 `build-context/backend` 构建并标记 `BACKEND_IMAGE`；从 `build-context/frontend` 构建
   `FRONTEND_IMAGE`；从 `build-context/research` 构建 `RESEARCH_V12_IMAGE`（均为固定摘要/架构）。
2. 将基础 Compose、`compose.research.yaml`、`compose.release.yaml` 和受保护环境文件放到隔离项目；
   先把 `RESEARCH_JOBS_ENABLED` 与 `RESEARCH_SCHEDULE_ENABLED` 保持为 `false`。
3. 在独立项目、端口和卷执行：

```bash
bash release.sh apply --config /protected/v12-21-isolated.env
bash release.sh verify --config /protected/v12-21-isolated.env
```

`apply` 先运行 `research-migrate`，再启动研究 API/Worker、后端和前端。`verify` 检查健康接口、
市场页、研究就绪探针、四项市场设置与四市场调度状态。需要受保护的 `API_VERIFY_COOKIE_FILE`，
脚本只读调用，不发交易请求。

4. 隔离验收通过后，先在页面或受保护配置中开启手动任务，再单独开启 `RESEARCH_SCHEDULE_ENABLED`；
   观察至少一个真实 4H 收盘周期写入记录。测试时钟只用于自动化测试，不替代真实收盘周期证据。
5. 关闭浏览器后任务仍由研究 Worker 执行；重登后可按任务号重开结果。单个市场可在页面停用，
   其历史记录保留，其他市场不受影响。

## 回退

```bash
bash release.sh rollback --config /protected/v12-21-isolated.env
```

回退先关闭 `RESEARCH_INTAKE_ENABLED` / `RESEARCH_CLAIM_ENABLED` / `COINSCOPE_RESEARCH_SCHEDULE_ENABLED`
并恢复旧的 backend、frontend、research 镜像；保留研究表、检查点、设置和历史记录，不删除卷。
若旧镜像缺少四市场 schema，先保留研究服务表与检查点，再按 20B 顺序停止新增服务；不要用旧研究库
覆盖新库。恢复后重新执行 `verify`。

## 已知缺口（候选包状态）

本机缺少 Docker daemon，且主仓在打包时被其他并行任务的测试/源码阻断；因此候选包没有真实镜像
摘要，未执行容器级 `apply → verify → rollback → apply`。发布前必须在隔离环境补齐这些证据。
