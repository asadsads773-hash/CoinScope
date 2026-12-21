# CoinScope V12 · 第十八项本机交付（盈亏日历）

> 记录时间：2026-12-18。边界：只修改本机源码、测试、文档和发布候选样例；未访问服务器、业务数据库、真实凭证或 OKX 私有接口，未部署、未重启服务、未下单或修改策略，未提交或推送 Git。

## 交付内容

| 交付件 | 实现 |
|---|---|
| 持久化流水 | `quant_income_bill`：按 `environment + account_id + bill_id` 主键去重，保存原始 JSON、账单时间、北京时间日期、类型、子类型、合约、订单号及带符号 `pnl/fee/balChg/bal/sz/px`。 |
| 增量水位 | `quant_income_sync_state`：每环境/账户保存 phase、分页 cursor、window、covered 区间、最近成功/尝试时间、错误和计数。每页流水与 cursor 在同一事务提交；最后一页同时提交 covered 水位。 |
| 增量同步 | `QuantIncomeCalendarService.sync`：先账单后划转，重叠回补 `overlap-days`；同一编号内容不同即停止并保留原流水；分页中断保留 cursor，重试从断点继续。 |
| 查询接口 | `GET /api/quant/live|real/income-calendar?month=YYYY-MM`（月历）、`.../day?date=YYYY-MM-DD`（日明细和原始流水）、`.../range?from=&to=`（区间逐日汇总），以及操作员 `POST .../sync`。 |
| 页面 | `QuantIncomeCalendarPanel.vue`：可切换月份、日详情、覆盖/缺口/部分日/无交易日标签；`IncomeView.vue` 在收益页接入。 |
| 配置 | `application.yml` 新增 `coinscope.income-calendar.*`，默认只读开启、后台同步关闭；样例见 `backend/release/income-calendar/config.example.env`。 |

## 口径

- 北京时间按 `Asia/Shanghai` 固定时区归日；月末跨日以 UTC 时间边界换日，不用 7 天缓存拼接。
- 复用 15 的账单分类：`type=2` 成交、`type=8` 或 `subType=173/174` 资金费、`type=1/subType=11,12` 账户划转。其他类型记录为未分类并隐藏金额，不以零补齐。
- `netRealizedPnl = grossRealizedPnl + tradingFees + fundingPnl`；划转只单列 `transferIn/transferOut/netExternalFlow`，不进入已实现净收益。
- `coverage.earliestVerifiedAt` 为首次成功窗口的起点；`coverage.coveredTo` 为最后一次完整成功同步的 `windowTo`。请求范围早于起点、晚于水位或从未同步时返回 `GAP` 且金额为 null；完整覆盖但无账单的日期返回 `NO_TRADE`；落在覆盖边界内的部分日返回 `PARTIAL`。
- `checks` 返回持久化笔数、已核验笔数、未分类/单笔不平计数和日合计一致性；15 同窗对照必须在相同账户、相同 `[from, asOf]` 下逐项相等。

## 逐项验证

| 要求 | 证据 |
|---|---|
| 月末跨日 | `monthEndCrossesBeijingMidnightWithoutBorrowingTheNextDay`：`2026-01-31T15:59:59Z` 归 1 月 31 日，`16:00:00Z` 归 2 月 1 日。 |
| 分页中断后恢复 | `paginationInterruptionResumesFromPersistedCursorWithoutLossOrDuplicates`：第一页后模拟 502，状态 FAILED/cursor=100；重试后 101 笔全部入库。 |
| 重复同步 | `repeatedSyncKeepsOneBillPerEnvironmentAccountAndBillId`：重复同步不增加行数，重复计数增加。 |
| 同编号冲突 | `sameBillIdWithChangedEconomicsFailsClosedAndKeepsOriginalRawBill`：原 `content_hash` 与金额不变，状态 FAILED 且保留错误。 |
| 仅资金费 | `fundingOnlyAndTransferOnlyDaysAreNotTreatedAsZeroProfitOrTradingDays`：`FUNDING_ONLY`，净收益 -3。 |
| 仅划转 | 同上：`TRANSFER_ONLY`，净收益 0，划转 100 单列。 |
| 缺失日期 | `missingAndPartialDatesAreExplicitGapsAndNeverZero`：未同步月 `NEVER_SYNCED`，月初 `BEFORE_EARLIEST_VERIFIABLE`，当天 `PARTIAL`，金额 null。 |
| 与 15 同窗相等 | `calendarRangeTotalsEqualItem15ForTheSameAccountAndWindow`：净收益、成交盈亏、手续费、资金费、收入笔数、转入转出逐项相等，`checks.sumMatches=true`。 |
| 环境/账户隔离 | `environmentAndAccountArePartOfTheDeduplicationKey`：同 `billId` 在模拟盘与实盘、不同账户分别保留。 |
| 回退不丢原始账单 | `disablingReadAndSyncPathKeepsRawBillsForRollbackAndReenable`：关闭读取/同步后表内仍有原始账单，重开后仍可查询。 |

## 本机验证结果

```text
mvn -B -ntp -f backend/pom.xml -Dtest=QuantIncomeCalendarServiceTest test
Tests run: 9, Failures: 0, Errors: 0, Skipped: 0

mvn -B -ntp -f backend/pom.xml package
Tests run: 917, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS

node --test tests/item18.test.mjs
tests 6, pass 6, fail 0

npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm test
tests 443, pass 443, fail 0, skipped 0

npm run build
Vite 7.3.8 build success
```

发布候选：`output/releases/v12-18-income-calendar-20261218/`。真实 OKX 账单、目标服务器、Docker 镜像及隔离部署/回退仍未核验。

## 发布候选与回退

- 样例和步骤：`backend/release/income-calendar/`（`config.example.env`、`migrations/001_income_calendar.sql`、`verify_income_calendar.sql`、`RUNBOOK.md`、`manifest.example.json`）。
- 回退路径：关闭 `COINSCOPE_INCOME_CALENDAR_SYNC_ENABLED`（以及 `REAL_SYNC_ENABLED`）→ 恢复上一后端/前端版本；保留 `quant_income_bill` 和 `quant_income_sync_state`，不删除、不覆盖原始账单。读取开关可单独关闭，页面回到原有 15 七日收益。
- 首次启用时 `QuantIncomeCalendarSchema` 自动创建两张表；若目标库禁止 DDL，先由 DBA 执行等价建表语句。发布包不得带真实凭证、交易库或旧账户数据。

## 2026-12-19 修复记录

- 每次调度使用独立页数预算，`maxPages=1` 会按持久化游标逐次推进；响应 `pages` 为本次调用，`runPages` 为运行累计。
- 账单请求固定环境、可信交易所 UID 和凭证版本；每页事务校验运行编号、阶段、期望游标后才写账单和移动水位，两个阶段均完成后才推进 covered 区间。
- 更换凭证立即作废旧 UID；同步中发生切换返回 `NEEDS_RECONCILIATION`，只提供脱敏定位和复核步骤，不自动清库。旧表可用 `migrations/002_income_calendar_credential_binding.sql` 增加凭证版本列并放宽状态列。
- 隔离验证：`QuantIncomeCalendarServiceTest` 18/18、`OKXDemoGatewayTest` 62/62、`QuantIncomeServiceTest` 25/25、`QuantIncomeCostTest` 22/22、`QuantCapitalEfficiencyServiceTest` 18/18；待核对状态下月/日/区间查询也返回缺口和 null 金额；真实 MySQL/OKX、全仓构建、部署和回退仍未执行。
