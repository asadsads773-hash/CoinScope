# CoinScope V12 · 25 多因子融合发布手册

本包是发布候选，不是默认可部署包。只有补齐三项证据后才能修改 manifest 状态：

1. 目标 Linux/amd64 镜像的不可变 image ID/digest；
2. 独立 Compose 项目的 `apply → verify → rollback → 再 apply` 记录；
3. 桌面与手机浏览器、原 `/api/quant/fusion`、原 `quant:8091 /health` 与 `/live/*` 会话回归。

若 `manifest.json` 的状态为 `SOURCE_ONLY_BLOCKED_NOT_DEPLOYABLE`，表示当前并行工作区尚未通过
后端编译，因此包内没有后端 JAR、也不得先构建镜像；先修复清单所列前置编译阻塞，再重新运行
`scripts/package-v12-25.mjs` 生成包含 JAR 的新候选包。

## 范围与前置

- 仅新增只读融合研究：`/api/quant/research/fusion/*` 与 `quant:8091/factors/fusion`。
- 不启动 `fusion_worker.py`，不访问 OKX 私有接口，不读取交易凭证，不执行下单、撤单、平仓、杠杆或策略操作。
- Java 复用 20C 的 `quant_research_job`、`quant_research_job_event`、`quant_research_type_setting` 表，任务类型为 `FUSION_EXPERIMENT`。部署前确认目标版本已包含这三张兼容表；本项不新增迁移。
- 因子定义从 24 的 `factor_scan.FACTOR_REGISTRY` 锁定；结果同时保存 `factorScan.methodVersion`、因子快照摘要、注册表摘要和完整实验摘要。
- Python 研究计算不持有交易凭证，仅返回确定性 JSON。Java 校验返回版本、输入摘要、因子来源、分组与可比条件后才写入结果。

## 配置

复制 `config.example.env`，仅填写隔离项目的镜像、回环端口和一次性验证 Cookie 文件。

- `FUSION_EXPERIMENT_ENABLED`：部署开关，生产候选默认 `false`。独立测试栈可临时设为 `true`。
- `FUSION_EXPERIMENT_MAX_RECORDS`：列表最多返回 50 条。
- `FUSION_EXPERIMENT_LEASE_MS`：180000；计算请求超时或进程重启后，过期 `RUNNING` 任务会明确记为 `TASK_INTERRUPTED`。
- 页面使用登录会话中的账户，不接受浏览器提供的账户归属；访客不能创建或读取任务，POST/PUT 受 CSRF 保护。
- 禁止把真实 `.env`、生产 Cookie、交易库或凭证复制进本包或隔离目录。

## 核查与执行

```bash
./release.sh plan --config ./config.env
./release.sh check --config ./config.env
```

预期：校验和一致；`check` 在镜像缺失或 Docker 不可达时明确失败。只有 `ISOLATED_TEST_ONLY=1` 且三份镜像已按 digest 加载后，才允许：

```bash
./release.sh apply --config ./config.env
./release.sh verify --config ./config.env
```

首次隔离验证时将 `FUSION_EXPERIMENT_ENABLED=true`。`verify` 先检查 `quant /health`、Java 健康、前端研究路由和融合设置；设置 `FUSION_VERIFY_SUBMIT=1` 时还会用一次性幂等键提交 BTC/ETH 4H 实验，并确认返回 `SUCCEEDED`。该步骤只在隔离历史数据上执行。

浏览器必须另验：

- 任务号、输入摘要、算法/策略版本、失败原因可见；刷新或按 URL `fusionTask` 重新打开不会重新计算。
- 重复或高相关因子只占一个簇权重；逐一移除差值与融合/移除净收益一致。
- 单因子、融合、逐一移除与同向同敞口基准均显示；负增量、零增量、缺失相关和训练/验证条件可见。
- 修改验证期行情不改变训练权重和相关矩阵；旧 `/api/quant/fusion` 报告和候选复测入口仍可用。

## 停用与回退

单项停用优先用页面“停用本项”或：

```text
PUT /api/quant/research/fusion/settings  {"enabled":false}
```

停用只阻止新计算；历史任务和结果仍可按任务号读取。若需整体回退：

```bash
./release.sh rollback --config ./config.env
```

回退步骤会关闭融合开关、恢复上一版 `quant/backend/frontend` 镜像，保留 `quant_research_job*`、类型设置与已保存结果。不得删除数据库卷。量化服务承载现有 `/live/*` 会话，任何非隔离重启前必须先核对活动模拟/实盘会话与待恢复状态；本包不授权该操作。

## 本次已知缺口

- 未取得实际镜像摘要、未在 Docker 隔离环境执行 apply/verify/rollback。
- 未做真实 MySQL 重启续存；当前以 H2 MySQL 模式和本地替身验证任务表行为。
- 融合计算输入不含资金费，界面与结果明确标记 `fundingIncluded=false`；不得将其描述为含资金费全成本结果。
- 20B 独立 Python Worker 在本次实现期间仍在并行落地；本项使用现有 Java `quant_research_job` 登记并同步完成，不启动第二个 Worker。若目标环境要求强制经 20B 内部任务 API，应在该接口稳定后单独复验再接流。
