# CoinScope V12 · 18 盈亏日历发布手册

> 本手册只描述隔离环境演练步骤。不得在未授权服务器、真实凭证或现行交易库上执行。发布包缺少目标镜像摘要、隔离部署证据或回退证据时，状态只能是“候选”，不能标为可部署。

## 交付物

- 后端：`artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar`（本机构建产物）。
- 前端：`artifacts/frontend/` 生产构建的 `dist` 与 `server.mjs`（如目标环境使用相同 Node 静态服务）。
- 配置：`config.example.env`；变量名和默认值不代表生产授权。
- 数据库：首次启用自动创建 `quant_income_bill`、`quant_income_sync_state`；需要手工迁移时使用 `migrations/001_income_calendar.sql`，已有旧表时只用一次 `migrations/002_income_calendar_credential_binding.sql` 增加 `credential_version` 并放宽状态列宽度。不修改 15/16/17 的表，不删除旧流水。
- 校验：`SHA256SUMS.json`、`manifest.json`、`evidence/`。

## 检查（check，只读）

1. 核对 `SHA256SUMS.json` 与实际文件一致，确认镜像/归档的目标架构与摘要。
2. `docker compose config` 只做配置展开；不得重启交易核心，先核对活动策略会话、持仓、挂单。
3. 确认 `COINSCOPE_INCOME_CALENDAR_READ_ENABLED` 与 `COINSCOPE_INCOME_CALENDAR_SYNC_ENABLED` 的当前值；首次演练保持同步关闭，只开放读取。
4. 用 `verify_income_calendar.sql` 只读核对两张表是否存在、是否有历史数据。
5. 若状态为 `NEEDS_RECONCILIATION`，只读取脱敏定位与复核方案；不得直接清库或手改游标后继续。

## 计划（plan）

1. 迁移顺序：启动新后端时由 `QuantIncomeCalendarSchema` 自动创建表；如目标库禁止 DDL，需由 DBA 先执行等价建表语句。
   已有旧表由后端或 DBA 增加 `credential_version` 并放宽状态列；旧运行若缺少绑定，会进入 `NEEDS_RECONCILIATION` 而不是自动续读。
2. 服务顺序：先部署后端（读取开关打开、同步关闭）→ 验证只读接口和空态 → 再打开模拟盘同步开关演练 → 最后评估实盘开关。
3. 前端：`IncomeView` 增加月历面板；回退只需还原上一前端镜像，不影响账单表。

## 执行（apply，仅隔离环境）

1. 在独立项目名、独立数据库/卷、独立端口启动；禁止复用生产项目名。
2. 设置 `COINSCOPE_INCOME_CALENDAR_SYNC_ENABLED=true` 后，等待后台增量同步或调用操作员接口：
   `POST /api/quant/live/income-calendar/sync`（模拟盘）。
3. 观察 `quant_income_sync_state.status=COMPLETE`，再读取：
   `GET /api/quant/live/income-calendar?month=YYYY-MM`、
   `GET /api/quant/live/income-calendar/day?date=YYYY-MM-DD`。

## 验证（verify）

1. 同一账户和窗口：把月历接口的 `totals` 与 15 的 `/api/quant/live/income` 逐项比对，要求
   `grossRealizedPnl + tradingFees + fundingPnl = netRealizedPnl`，且 `incomeBillCount` 与 15 的
   `billCount` 相同。
2. 检查 `coverage.earliestVerifiedAt`、`coverage.gaps`、`days[].status/activity`；缺口日金额必须为 null，
   不得显示 0；无交易日必须标注 `NO_TRADE`。
3. 关闭读取开关后重新请求，确认返回 `enabled=false`；再次打开后原始账单仍可查询。
4. 任何 `billId` 冲突、分页中断或同步异常，都应保留原流水且状态为 FAILED/RUNNING，不得把未知当作零。
5. 更换凭证后确认旧 UID 立即失效、重读可信 UID 前不写入；同步响应出现 `NEEDS_RECONCILIATION` 时，
   核对 `reconciliation.accountMasked/runIdMasked/phase/cursorMasked` 与 `reviewPlan`，保留原账本等待人工复核。

## 回退（rollback）

1. 先关闭 `COINSCOPE_INCOME_CALENDAR_SYNC_ENABLED`（及实盘开关），停止后台增量路径。
2. 还原上一后端/前端镜像；保留 `quant_income_bill` 与 `quant_income_sync_state`，不得删除或覆盖。
3. 读取开关如影响页面，可单独置 `COINSCOPE_INCOME_CALENDAR_READ_ENABLED=false`，保留全部原始账单。
4. 重新执行 15 的七天收益查询和账户只读核对；记录回退前后的版本、时间和证据。
