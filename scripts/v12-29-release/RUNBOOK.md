# CoinScope V12 29 · 前向盈利验证发布手册

本候选包交付 `29 · 量化研究 · 前向盈利验证`。受影响服务只有 `backend` 与 `frontend`；保留原 `quant:8091`、`/live/*`、旧收益页和全部交易执行权。Java 仍负责账户、版本、实例、风控与交易；Python 研究服务不取得交易凭证，本项没有实盘接口。

## 口径与安全边界

- 观察开始前冻结：环境 `DEMO`、稳定模拟账户标识、策略实例、参数摘要形成的版本、独立观察起点、最短有效观察期、最少平仓样本、成本后净收益下限、最大交易成本、最大已实现回撤、最大采样间隔。
- 最短观察期不得低于 90 天，最少平仓样本不得低于 20 笔。版本变化时旧观察保持失败关闭，新版本必须用新起点新建观察，不能继承旧版本业绩。
- 有效观察期只累计相邻采样不超阈值、策略处于 `RUNNING`、归档账单覆盖完整区间的时间。中断、重启、长断档或账单未覆盖均不补时长。
- 仅接受 `quant_income_bill` 中冻结起点后的唯一模拟盘策略成交结算。起点前记录、人工/无归属单、其他版本、其他实例、其他标的、实盘、其他账户、划转分别排除；未归属结算、冲突重复账单或不唯一订单归属阻止通过。
- `RUNNING_HEALTHY` 只表示运行健康且观察尚未满足期限/样本；`OBSERVING`、`INSUFFICIENT_SAMPLE`、`PASSED`、`FAILED` 分开显示。没有真实观察期和唯一成交证据时不得标为前向通过。
- 三个开关默认全部关闭：`COINSCOPE_FORWARD_VALIDATION_READ_ENABLED`、`COINSCOPE_FORWARD_VALIDATION_FREEZE_ENABLED`、`COINSCOPE_FORWARD_VALIDATION_SAMPLING_ENABLED`。升级、重启、冻结或采样都不会启动策略、下单、撤单、平仓、调杠杆或启用实盘。
- 后台采样器仅在 `COINSCOPE_FORWARD_VALIDATION_SAMPLING_ENABLED=true` 时记录检查点。它只读取 Java 已归档账单、策略状态与同步水位，不调用交易所私有接口，也不修改交易记录。

## 前置依赖

1. 已发布并核验口径 15/18 的 `quant_income_bill`、`quant_income_sync_state` 及完整账单覆盖。前向查询直接从冻结 `start_at` 到最新采样点读取，不复用“近七天账户总账”作为策略业绩。
2. 模拟盘稳定账户标识可由 Java 取得，策略实例和参数可追溯到用户授权范围。上传或冻结的标准会计算 `criteria_digest`，采样证据保存 `evidence_digest`，读取时重新核验。
3. 编号 28 的策略生命周期准入证据需由部署方单独核对。当前仓库交接日志没有编号 28 的完整 Java 准入/状态变更实测记录；编号 29 自身的观察冻结、版本隔离和失败关闭不依赖 28 才能运行，但不能据此宣称已经受到 28 的上游人工审批约束。

## 包内容与只读检查

- `build-context/backend`、`build-context/frontend`：实际源码构建输入，不含 `node_modules`、构建产物或业务状态。
- `artifacts/frontend/{dist,server.mjs}`：本机前端构建产物。若后端全量构建受阻，`artifacts/backend` 缺省并在 `manifest.json` 中明确标记，不能用旧 JAR 冒充本项产物。
- `migrations/V12_29__quant_forward_validation.sql`、`verify.sql`、`compose.release.yaml`、`config.example.env`、`release.sh`、`evidence/`。
- `manifest.json` 记录任务编号、源码摘要、开关默认值、端点、迁移摘要、镜像占位、验证状态和回退范围；`SHA256SUMS` 覆盖其余包文件。

只读检查：

```sh
sha256sum -c SHA256SUMS
cp config.example.env release.env
# 由部署人员填写受保护路径、隔离端口和未纳入包内的镜像摘要。
bash release.sh plan  --config "$PWD/release.env"
bash release.sh check --config "$PWD/release.env"
```

`check` 必须验证以下内容，任一项未知或无法读取均阻塞，不把未知当零：

- 包校验值、任务编号、受影响服务、端点、迁移摘要与三个开关必须全部为 `false`。
- 目标 Linux/amd64 镜像已经以摘要固定并加载，Docker daemon 可达，隔离项目名、基础 Compose 文件与覆盖文件有效。
- `RELEASE_PREFLIGHT_EVIDENCE_FILE` 是只读检查证据，明确记录模拟盘活动会话、实盘活动会话、持仓、挂单与在途任务均为已知非负整数；任何一项非零都先评估影响，不自动继续。
- 实盘采样或实盘账单同步开关不得因本项打开。只有明确隔离测试的 Cookie 文件和项目配置才能进入 `apply`。

## 数据库迁移

在目标库由部署人员使用受保护的数据库连接执行一次幂等迁移，包内不包含口令：

```sh
mysql --defaults-extra-file=/protected/client.cnf \
  --database "$DATABASE_NAME" < migrations/V12_29__quant_forward_validation.sql
mysql --defaults-extra-file=/protected/client.cnf \
  --database "$DATABASE_NAME" < verify.sql
```

`V12_29` 只新增三张表：`quant_forward_observation`、`quant_forward_observation_sample`、`quant_forward_order_version`，不修改旧策略表、订单表、账单表或实盘表。运行时 `QuantForwardValidationSchema` 也以 `CREATE TABLE IF NOT EXISTS` 幂等建表。

## 隔离发布、验证与回退

1. 先在独立项目、独立端口、独立数据库和独立卷中执行 `check → plan → apply → verify`。
2. `verify` 核对健康、前端路由、锁定的关闭态和认证后的 `GET /api/quant/live/forward-observations`：环境为 `DEMO`、范围为 `FORWARD_PROFIT_VALIDATION`，升级本身不创建观察。
3. 保存 `manifest.images.*.imageId/digest`、隔离部署日志、页面截图和数据库只读查询结果。
4. 执行 `rollback`：将三个开关全部设回 `false`，恢复上一 `backend`/`frontend` 镜像并重跑健康与原收益页检查。禁止删除卷、删除观察/采样历史或用旧库覆盖新数据。
5. 回退后再次 `apply → verify`，确认能重新升级且不会自动启用策略或实盘。只有这些证据齐全，才能把状态从候选升级为“可部署，尚未上线”。

```sh
bash release.sh apply    --config "$PWD/release.env"
bash release.sh verify   --config "$PWD/release.env"
bash release.sh rollback --config "$PWD/release.env"
bash release.sh apply    --config "$PWD/release.env"
bash release.sh verify   --config "$PWD/release.env"
```

## 后续授权冻结与采样步骤

以下步骤只允许在操作员获得明确授权后执行，不包含开仓或策略启停：

1. 保持实盘开关为 `false`，在隔离环境先验证关闭态。确认稳定模拟账户、策略实例、起点和停止条件。
2. 单独设置 `COINSCOPE_FORWARD_VALIDATION_FREEZE_ENABLED=true` 并重启后端。由操作员调用：

```sh
curl -fsS -b /protected/operator.cookies -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $CSRF_TOKEN" \
  -d '{
    "sessionId":"<已核对策略实例>",
    "startAt":"<未来 ISO 时间，带时区>",
    "minDurationDays":90,
    "minClosedTrades":20,
    "minNetProfitUsdt":1,
    "maxTradingCostUsdt":10,
    "maxRealizedDrawdownUsdt":10,
    "maxEvidenceGapSeconds":900
  }' \
  http://127.0.0.1:15173/api/quant/live/forward-observations
```

3. 核对返回的 `strategy.sessionId`、`strategy.versionId`、账户范围、起点、门槛和 `criteriaDigest`。冻结后不可编辑；参数变化必须新建观察。冻结完成即把 `FREEZE_ENABLED` 设回 `false`。
4. 到达授权起点后再启用 `COINSCOPE_FORWARD_VALIDATION_SAMPLING_ENABLED=true`。后台任务按 `COINSCOPE_FORWARD_VALIDATION_SAMPLE_DELAY_MS` 记录只读检查点；也可由操作员调用 `POST /api/quant/live/forward-observations/{observationId}/sample`。采样器不开启策略，不调用私有交易接口，不补造成交。
5. 在授权范围内单独启用 `COINSCOPE_FORWARD_VALIDATION_READ_ENABLED=true` 查看页面。若采样中断、版本变化、账单覆盖不足或无法唯一匹配，页面必须保留“观察中 / 样本不足 / 未通过”和原因，不能标“通过”。
6. 90 天/20 笔只是最低门槛。达到边界后仍需核对成本后净收益、成本和回撤。没有真实观察期与成交结算证据时保持未验。

## 本机验证与复验命令

本机只使用 H2 MySQL 模式、脱敏 Java 夹具、前端严格校验器和本地 Playwright 模拟服务，未访问真实凭证、业务库、服务器或 OKX 私有接口。

```powershell
# 编号 29 后端纯模型、持久化与迁移专项（10 项）
# 实际命令及隔离 javac/JUnit 运行日志保存在 evidence/
```

```powershell
cd frontend
npm.cmd run typecheck
node --test tests/item29.test.mjs
npm.cmd run build
$env:PLAYWRIGHT_EXECUTABLE_PATH='C:\Program Files\Google\Chrome\Application\chrome.exe'
$env:V12_FORWARD_ONLY='1'
npm.cmd run test:browser
```

当前仓库完整后端 Maven 编译被与编号 29 无关的既有 `PriceBehaviorResearchService` 源码错误阻断；完整前端测试 504 项通过，生产构建成功。完整浏览器脚本在前向页之后的无关“研究服务状态”夹具处失败，而编号 29 的 1440/390 专项浏览器检查通过。相关日志保存在 `evidence/`，未修改那些无关文件。

## 当前状态

本候选包生成时，后端全量打包因无关源码编译错误未完成，因此不能声称包含已经 Maven 构建验证的后端 JAR；本机 Docker daemon、目标镜像摘要、独立数据库迁移、隔离 `apply → verify → rollback → 再 apply → verify` 也尚未执行。`manifest.json` 必须保持 `BUILD_BLOCKED_CANDIDATE` / `deployable=false`。部署人员需先在干净分支消除外部编译阻塞并完成隔离签发、部署和回退证据，才可重新生成为“可部署，尚未上线”。
