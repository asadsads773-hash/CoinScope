# CoinScope V12 任务交付日志

## 2026-12-18 · 16A · 收益页引入 TypeScript

### 范围与边界

- 只实施 `16A`，未开始 `16B`；保留 Vue 3、ECharts、Pinia，现有 JavaScript 页面继续运行。
- 本机只连接本地只读替身与生产静态服务器适配器。未访问服务器、业务数据库、真实凭证、OKX 私有接口或付费服务，未部署、下单、撤单、平仓、调杠杆或启用策略。
- 未改写既有任务记录；未提交或推送 Git。`frontend/` 原有其他工作区修改均保留。

### 实现

- 在 `frontend/package.json`、`frontend/package-lock.json` 精确锁定 `typescript=5.9.3`、`vue-tsc=3.4.3`、`playwright=1.66.1`（含 `playwright-core=1.66.1`），新增 `typecheck` 与 `test:browser`。
- 新增 `frontend/tsconfig.json`：严格检查、`noUncheckedIndexedAccess`、JS/TS 共存，仅先纳入新收益类型、校验/状态模块和两个收益面板；新增 `frontend/src/env.d.ts`。
- `frontend/src/types/income.ts` 定义 `DEMO | REAL`、完整/不完整收益与交易成本、策略归属、对账、转账、执行明细、盘口参考及可空估算；接口响应始终先作为 `unknown` 校验。
- `frontend/src/utils/incomeReconciliation.ts` 与 `tradeCosts.ts` 取代原 JS 校验器，使用类型谓词和严格类型；保留窗口、环境、对账、乘数、价差、滑点时窗及零差额规则。
- 新增 `incomePanel.ts` 与 `tradeCostPanel.ts`，把收益归一化、不完整审计、交易成本环境请求/中止/超时/迟到响应控制从组件脚本抽成可独立测试的数据函数。
- `QuantIncomePanel.vue`、`QuantCostAnalysisPanel.vue` 改为 `<script setup lang="ts">`，实际接线到上述类型、归一化器和控制器；模板显示行为保持不变。
- `item15.test.mjs`、`item16.test.mjs` 移除 `<script setup>` 文本抽取后在 VM 运行的测试，改为直接测试独立数据函数、请求控制器、类型校验与冻结迁移基线。
- `frontend/tests/fixtures/incomeMigrationBaseline.json` 冻结迁移前金额：收益净额 `95`、成交盈亏 `100`、手续费 `-2`、资金费 `-3`、转入 `1000`、转出 `-300`、净划转 `700`；交易成本实际 `netAfterFee=0.4`，半价差/滑点/中价偏差 USDT 为 `0.5/0.5/1`。迁移后逐项一致。
- `frontend/scripts/checkV12Modules.mjs` 补齐完整 `income`、`strategy-income`、`trade-costs` 响应与错误场景；桌面 `1440×940`、手机 `390×940` 覆盖环境切换、逐笔对账、缺估算、被动挂单、跨环境错配、不完整账单、独立算术错误、清空和恢复。交易成本夹具按 Java 时间倒序契约排列。默认使用锁定 Playwright Chromium，显式 `PLAYWRIGHT_EXECUTABLE_PATH` 可改用预置浏览器。
- `frontend/Dockerfile` 在裁剪开发依赖前执行 `npm run typecheck && npm run build`；`.dockerignore` 排除 Playwright 产物。
- `frontend/release/` 新增仅覆盖 `frontend` 的 Compose、配置样例、清单模板、发布手册和 fail-closed `check/plan/apply/verify/rollback` 脚本；门禁强制 typecheck/unit/browser/build/Docker/隔离部署/回滚全部为真，要求清单构建输入覆盖实际构建上下文全部文件，并检查 Java 对账、转账、日历与成本估算叶字段。`frontend/scripts/packageV12Release.mjs` 生成带真实构建输入摘要、构建上下文、静态产物及校验和的发布候选包。

### 验证命令与实际结果

```text
npm ci
added 120 packages, audited 121 packages, found 0 vulnerabilities

npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm test
tests 382, pass 382, fail 0, skipped 0

npm run build
Vite 7.3.8 transformed 830 modules
dist/assets/index-DiLUnGE1.js
build success

PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm run test:browser
V12 desktop, mobile, 16A income/cost, account isolation and guest checks passed
```

- 浏览器证据：2 个视口、24 张截图、0 页面/网络断言错误；`output/playwright/v12-modules/results.json` SHA-256 `1368e54b0f232607b25ed22980e45e8852176ab642cea7f25b729fa968238fef`。
- 本机顺序验证日志：`output/v12-16a-npm-ci.log`、`output/v12-16a-typecheck.log`、`output/v12-16a-test.log`、`output/v12-16a-build.log`、`output/v12-16a-browser.log`。
- `npm audit --omit=dev`：0 个已知漏洞。

### 发布候选包

- 路径：`output/releases/v12-16a-frontend-20261218/`。
- 内容：`build-context/frontend`、`artifacts/frontend/{dist,server.mjs}`、发布模板、`manifest.json`、`SHA256SUMS`、24 张浏览器截图及本地验证证据。
- 包文件 264 个，共 `5,716,696` 字节；`SHA256SUMS` 覆盖其余 263 个文件，逐项复算全部一致。
- `manifest.json` SHA-256：`f9aaae02df9e57d1ec0e347184819c005e3e6a624da6059fead8d8001a7b591c`。
- `SHA256SUMS` SHA-256：`c4e205ecbe363ebdb3ef63f1d2efbe5399e91e9e092414b53aad8b2668fab835`。
- 构建输入摘要：`241edd435ba0f7307853a2088ecf12a543ae519be241673e8c1d7b18c96270a0`。
- 前端入口 SHA-256：`03a52ed539c8daa8972505c96ec0b9438b570754523837deba40bfc1f3271aa0`；入口资源 `/assets/index-DzlkZaMu.js`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| TypeScript 迁移、校验和金额一致性 | 本机已验证 | 类型检查、382 项单测、构建、迁移基线一致 |
| 浏览器桌面/手机收益与成本回归 | 本机已验证 | 隔离替身 2 视口、24 截图、0 错误；覆盖不完整账单与算术错误；显式使用本机 Chrome `159.0.8154.59` |
| 锁定 Chromium 161 默认路径 | 待复验 | Playwright 1.66.1 已锁定并默认安装 `chromium-headless-shell` revision 1260；当前下载在约 80KB/s，未在合理窗口完成，故未取得 Chromium 161 实测证据。干净网络环境补跑默认 `npm run test:browser` 即可复验 |
| 目标 Java 15–16 兼容 | 待目标证据 | 当前仓库 Java 源码具备六个端点及对账字段；未访问目标版本，发布包 `compatibility.evidence=null`，目标 Java 必须作为前置发布项 |
| 生产镜像、隔离部署与回退 | 阻塞 | Docker daemon 不可达；未生成镜像 ID/摘要/归档，未执行 `apply/verify/rollback`，因此不得标为“可部署” |
| 服务器发布与真实 OKX 复算 | 未核验 | 本轮未访问服务器或 OKX，沿用 15–16 的未核验边界 |

状态：**本机实现与自动化验证完成；发布候选包已生成，未取得镜像及隔离部署证据，当前不可标为“可部署”。** 下一编号仅交接 `16B`，本轮到此停止。

## 2026-12-18 · 19 · 盈利来源归因

### 范围与边界

- 只实施 `19`，未开始 `20`；保留 15–18、17/20 正在并行编写的未提交改动，未改写其文件。
- 仅本机开发与隔离夹具验证：未访问服务器、真实凭证、OKX 私有接口或付费服务，未下单、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。
- 沿用既有边界：只保留 OKX 模拟盘与实盘；`/api/quant/live` 为模拟盘、`/api/quant/real` 为实盘，默认模拟盘，实盘需独立授权；未恢复旧影子账户。
- 复用 18 的持久化账单表 `quant_income_bill` / `quant_income_sync_state`，不重建账单账本，不倒填旧记录。

### 实现

- 新增 `QuantIncomeAttribution`（纯归因模型）：把 18 的账单按 `billId` → 成交（`billId` 优先、`ordId` 兜底、多笔成交再按价格数量唯一匹配）→ 委托 → 策略实例 → 冻结版本串起来。
- 归因输出三个互相独立的维度 `market`、`direction`、`strategy`；每个维度单独满足 `attributedNet + unattributedNet = totalNet = netRealizedPnl`、`difference = 0`，响应中不提供跨维度合计，避免把不同维度再次相加。
- 口径细化：某一维度下的一行只有在其全部流水都归属策略版本时才标记为"已归因"；同一市场或方向里只要混有人工交易、无唯一匹配或无法拆分的资金费，该行整体计入"未归因"，不会把人工盈亏算成策略盈利。
- 单列三类不归因项并记录原因：`MANUAL`（人工交易，`ORDER_NOT_OWNED_BY_STRATEGY`）、`UNMATCHED`（无唯一匹配，含委托号冲突、账单与成交盈亏/手续费冲突、合约冲突、同一委托多实例归属冲突）、`FUNDING_UNALLOCATED`（无法拆分的资金费，含同合约多版本、存在人工成交、无策略持仓、缺合约）。
- 资金费仅在同合约窗口内唯一策略版本且无人工成交时整笔归属该版本；否则整笔单列，不做比例拆分。
- 冻结版本：`quant_income_strategy_version` 以 `模板 + 策略名 + 合约 + 周期 + 参数摘要` 生成 `versionId`，首次冻结时间取实例创建时间，后续改名不改写旧版本名称，避免按最新策略名称倒填历史。
- 新增 `quant_income_attribution` 持久化逐笔归因证据（环境、账户、账单号、归因类型、原因、策略实例、版本、方向、委托号、clientOrderId、fillId、金额、窗口与证据 JSON），环境列 `DEMO`/`REAL` 严格隔离。
- `QuantIncomeService` 新增 `attributionInput()`：复用 15 的 7 天账单窗口与 16 的成交历史扫描，账单或成交未完整读取时不返回任何金额。
- 新增 `QuantIncomeAttributionService` 与只读接口 `GET /api/quant/live/income-attribution`、`GET /api/quant/real/income-attribution`；`AuthSecurityConfiguration` 将两者纳入模拟盘演示权限与实盘操作员权限，`AccountIdentityFilter` 让访客读取共享模拟账户的归因。
- 前端新增 `frontend/src/utils/incomeAttribution.ts` 严格类型守卫与按维度筛选流水；`QuantIncomePanel.vue` 新增“盈利来源归因”区块（市场/方向/策略三个 tab、组成表、可点击行追到流水、原因清单、冻结版本摘要、维度独立对账提示与“不得跨维度相加”文案），沿用既有请求协调器、信号中止与环境切换逻辑。

### 验证命令与实际结果

```text
mvn -B -ntp -f backend/pom.xml -Dtest=QuantIncomeAttributionTest,QuantIncomeAttributionStoreTest,
  QuantIncomeAttributionServiceTest,QuantIncomeServiceTest,QuantIncomeCostTest,
  QuantIncomeCalendarServiceTest,QuantStrategyIncomeTest,QuantLiveRepositoryTest,AuthIntegrationTest test
Tests run: 98, Failures: 0, Errors: 0, Skipped: 0

mvn -B -ntp -f backend/pom.xml test
Tests run: 911, Failures: 1, Errors: 0, Skipped: 2
唯一失败：QuantEquitySnapshotServiceTest.environmentsAndStableAccountsNeverShareBuckets
（工作区并行编写的 17 权益快照文件，本项未修改该功能）

mvn -B -ntp -f backend/pom.xml -DskipTests package
BUILD SUCCESS

cd frontend
npm.cmd run typecheck      exit 0
npm.cmd test               tests 444, pass 444, fail 0
npm.cmd run build          built in 12.71s，入口 dist/assets/index-Dk0FuqDP.js
```

- 逐项验证覆盖：一单多次成交、多个版本同合约、人工交易、未知归属、冲突编号（账单编号冲突、同一委托多实例归属冲突）、环境隔离（`quant_income_bill` 与归因表按环境独立，模拟盘与实盘互不可见）。
- 每个维度独立核对：所有核心夹具断言 `market`/`direction`/`strategy` 三个维度各自 `已归因 + 未归因 = 同窗账户净收益` 且 `difference = 0`；归因总额与 15 的账户净收益不一致时直接失败（不显示金额）。
- 隔离环境演练：`release.sh check/plan --dry-run` 静态校验通过（SHA256SUMS、manifest 构建输入摘要、迁移文件存在）；`apply/verify/rollback` 未演练。
- 发布脚本演练：`check`、`plan`、`apply`、`rollback` 的 `--dry-run` 均以退出码 0 通过；非 dry-run 在缺镜像、缺只读证据或未置 `ALLOW_APPLY=YES`/`ISOLATED_ENVIRONMENT_CONFIRMED=YES` 时直接阻塞。
- 本机日志：`output/v12-19-final-regression.log`（98 项相关测试）、`output/v12-19-backend-test.log`（完整 911 项）、`output/v12-19-backend-package.log`、`output/v12-19-frontend-typecheck2.log`、`output/v12-19-frontend-test2.log`、`output/v12-19-frontend-build2.log`。

### 发布候选包

- 路径：`output/releases/v12-19-income-attribution-20261218/`。
- 内容：`build-context/`（22 个变更源码快照）、`migrations/20261218_income_attribution.sql`（两个新增表的兼容迁移）、`compose.release.yaml`、`config.example.env`、`manifest.json`、`manifest.example.json`、`release.sh`、`RUNBOOK.md`、`evidence/`（本机日志与 `local-verification.json`）。
- `SHA256SUMS` 覆盖其余 39 个文件，逐项复算全部一致；`manifest.json` 的 `source.buildInputDigest` 与 `buildInputs` 一致（`824e8d76070f9e6cba28be2c8ac66b30594a8de3cfc72b150ea078cd9c274224`），`manifest.json` SHA-256 `5ccc900db4cf7568e6107cbe5ae4fc983061c2e1702aaf2f8a879941d450dfba`。
- `release.sh` 为 fail-closed 的 `check/plan/apply/verify/rollback`，只替换 `backend` 与 `frontend`，禁止 `down/-v`、禁止默认项目名、需要 `ISOLATED_ENVIRONMENT_CONFIRMED=YES` 与 `ALLOW_APPLY=YES`；回退保留新增表与归因证据。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 归因模型、持久化与三个维度独立对账 | 本机已验证 | 98 项相关测试 0 失败；维度平衡断言覆盖全部核心夹具 |
| 访客/操作员权限与环境隔离 | 本机已验证 | `AuthIntegrationTest` 31 项 0 失败；账单表与归因表按 `DEMO`/`REAL` 隔离 |
| 前端类型、单测与生产构建 | 本机已验证 | `typecheck` 0、444 项单测 0 失败、Vite 构建成功 |
| 完整后端测试 | 1 项他项失败 | `QuantEquitySnapshotServiceTest.environmentsAndStableAccountsNeverShareBuckets`（17 权益快照并行改动）；本项未触碰，待 17 稳定后重跑 |
| 浏览器实测 | 未运行 | 夹具与交互断言已写入 `frontend/scripts/checkV12Modules.mjs`；需在隔离浏览器环境跑 `npm run test:browser` 补证 |
| 镜像、隔离部署与回退 | 阻塞 | Docker daemon 不可达，未生成镜像 ID/摘要/归档，未执行 `apply/verify/rollback`，不得标为“可部署” |
| 真实 OKX 模拟盘/实盘证据 | 未核验 | 仅合成夹具；需在授权范围内用真实账单号、委托号、成交号核对，实盘只做权限边界检查 |

状态：**本机实现与自动化验证完成；发布候选包已生成，未取得镜像及隔离部署证据，当前不可标为“可部署”。** 下一编号 `20` 仅供交接，本轮到此停止。

## 2026-12-18 · 16B · 统一请求与实时通信

### 范围与边界

- 只实施 `16B`，未开始 `17` 或 `20C`。保留 Vue、ECharts、Pinia 和现有行情 WebSocket；研究任务真实后端接口仍由 `20C` 提供。
- 本机验证只连接 loopback 只读替身、测试流和本地生产静态服务器适配器。未访问服务器、业务数据库、真实凭证、OKX 私有接口或付费服务，未部署、交易或提交 Git。
- 未改写 16A 历史记录，保留工作区中原有其他任务改动。

### 实现

- 新增 `frontend/src/types/transport.ts`、`frontend/src/utils/quantRequest.ts`：显式映射 `DEMO → /quant/live`、`REAL → /quant/real`，访客仅可访问共享模拟盘；保留 Cookie、`X-Session-Account`、CSRF 和既有 401/403 处理。
- 请求客户端捕获账号与环境，在请求前后复核会话；旧账号退出、权限撤销、环境切换或取消后拒绝迟到响应。写请求只发送一次，超时或未知结果绝不自动重放。
- 新增 `accountDeskController.ts` 并接入工作台：轮询、取消旧请求、请求序号、30 秒刷新和 65 秒过期集中管理。`QuantIncomePanel.vue`、`QuantCostAnalysisPanel.vue` 与 `tradeCostPanel.ts` 同样接入类型化账号作用域。
- 新增 `sseParser.ts`、`researchSubscription.ts`：使用 fetch 读取 `text/event-stream`，携带 Cookie 与 `X-Session-Account`；支持增量解析、按最后 sequence 的 `after` 和 `Last-Event-ID` 补读、重复/低序号事件去重、连接与心跳超时、指数退避；EOF 未闭合半帧直接丢弃，避免截断终态误判。
- 流接口返回 404/405/501 或连续失败后降级为只读任务状态轮询；401/403 直接终止且不重试。任务编号或账户作用域变化立即停止，禁止旧账号事件进入回调。hub 按环境、账户和任务共享单订阅，重复挂载只建立一条连接，最后一个监听器退出时中止 fetch 并清理计时器。
- 新增共享代理分类 `frontend/config/proxyRoutes.js`：`/api/quant/research/jobs` 及所有子路由优先到主 Java `apiTarget`；既有研究、因子、自选和行情补缺仍到 `researchTarget`。Vite 与生产代理均按此顺序匹配。
- 生产代理对任务事件流在响应头后立即 `flushHeaders()`、关闭 Nagle 并逐块 `pipe`；不影响普通 API 的 Cookie、账号头、CSRF 或一次写入行为。现有 OKX WebSocket 路由保持原状。
- 发布脚本允许 `16A`/`16B` 清单任务；新增 `frontend/release/RUNBOOK_16B.md`，发布生成器按任务生成 16B 配置、手册与清单。构建输入仍要求覆盖完整打包上下文，Docker/隔离/回滚验证必须全为真才允许发布。

### 验证命令与实际结果

```text
npm ci
added 120 packages, audited 121 packages, found 0 vulnerabilities

npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm test
tests 444, pass 444, fail 0, skipped 0

npm run build
Vite 7.3.8 transformed 849 modules
dist/assets/index-Dk0FuqDP.js
build success

PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm run test:browser
V12 desktop, mobile, 16A income/cost, account isolation and guest checks passed
```

- 传输/订阅/代理定向回归覆盖：乱序与迟到响应、旧账号退出、权限与环境切换、访客禁止实盘、写超时零重放、重复挂载单订阅、重复/低序号事件、断线补读、退避、404 轮询降级、401/403 终止、连接/心跳超时、卸载 abort、账户隔离、Vite/生产双上游与 SSE 非整段缓冲。
- 浏览器证据：主工作区与候选构建上下文各完成 2 视口、0 页面/网络断言错误；候选包证据含 26 张截图，`evidence/browser-results.json` SHA-256 `ecf00630f79b7c7887ee07d610fecdf433969a94d5f2e766b921c68e4617c61c`。
- 本次顺序日志：`output/v12-16b-npm-ci.log`、`v12-16b-typecheck.log`、`v12-16b-test.log`、`v12-16b-build.log`、`v12-16b-browser.log`。
- 最终候选包在自身构建上下文快照内执行 `npm ci`、`npm run typecheck`、`npm run build` 和浏览器回归，Vite 转换 849 模块，全部通过；包内 `dist`、清单与同一次构建一致。

### 发布候选包

- 路径：`output/releases/v12-16b-frontend-20261218/`。
- 包文件 287 个，共 `6,158,744` 字节；`SHA256SUMS` 覆盖其余 286 个文件，逐项复算全部一致。
- `manifest.json` SHA-256：`92de79a86a4c462449665e1c05699ee0e72504b27666f9a4787a2cf2483aff63`。
- `SHA256SUMS` SHA-256：`74068bff47fd847fd1fa3ca3b0dd90e2b8e9a8a79fa0e53859eb13dea508dfe2`。
- 构建输入摘要：`0a9dd6c72625abb1648f15a399ac1e65f57d8a2c36969b629e46a34da3da46d8`。
- 前端入口 SHA-256：`a35fc83aae45b1cd67b5970704fdd9abd3d6b738a361e547171c25884d167e26`；入口资源 `/assets/index-Dk0FuqDP.js`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 类型化 REST、账号/环境切换、写请求零重放 | 本机已验证 | 类型检查、定向控制器测试及 444 项全量单测 |
| fetch SSE、补读、退避、轮询降级、单订阅与清理 | 本机已验证 | 隔离 ReadableStream 测试；未连接真实研究任务服务 |
| Vite/生产代理路由与逐块输出；包构建上下文 | 本机已验证 | 双 loopback 上游测试；首事件在流关闭前到达；包内上下文独立 install/typecheck/build 通过 |
| 工作台/收益页浏览器回归 | 本机已验证 | 候选构建上下文 2 视口、26 截图、0 错误；显式使用本机 Chrome `159.0.8154.59` |
| 真实研究任务联调 | 待 20C | 当前只验证客户端和隔离流；20C Java 任务接口与 Worker 尚未接入 |
| 目标 Java 前置 | 待目标证据 | 仍需 15–16 的六个收益/成本 GET 与对账字段；未访问目标服务器 |
| 生产镜像、隔离部署与回退 | 阻塞 | Docker daemon 不可达；未生成真实镜像/归档，未执行 apply/verify/rollback |
| 默认锁定 Chromium 161 浏览器证据 | 待复验 | 当前网络下载未完成；Playwright 版本与默认安装路径已锁定，干净环境补跑默认命令 |

状态：**16B 本机实现和自动化验证完成；发布候选包已生成，但镜像、真实目标 Java、20C 任务联调及隔离部署/回滚证据缺失，当前不可标为“可部署”。** 下一编号仅交接 `17`，本轮到此停止。

## 2026-12-18 · 18 · 盈亏日历

### 范围与边界

- 只实施 `18`；未开始 `19`，未改写历史记录。仅修改本机源码、测试、文档和发布候选样例；未访问服务器、业务数据库、真实凭证或 OKX 私有接口，未部署、重启、下单、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。
- 保留 OKX 模拟盘 `/api/quant/live` 与实盘 `/api/quant/real` 两套环境；默认模拟盘，实盘沿用 `canTrade` 独立授权，不恢复旧影子账户。

### 实现

- 新增 `QuantIncomeCalendarSchema`：`quant_income_bill`（环境、账户、`billId` 主键；原始 JSON、北京时间日期、类型/子类型、合约、订单及带符号金额）与 `quant_income_sync_state`（phase、游标、窗口、covered 区间、成功/失败时间、错误及计数）。
- 新增 `QuantIncomeCalendarStore`：分页流水与 cursor 同事务写入；同一 `billId` 内容冲突即失败并保留原流水；提供 `archiveBills` 供 19 的只读归因复用，不移动日历水位。
- 新增 `QuantIncomeCalendarService`：账单/划转双通道增量同步，`overlap-days` 重叠回补，分页中断保留 cursor 后继续；月、日、区间查询按 `Asia/Shanghai` 归日，返回 `earliestVerifiedAt`、`partially covered`、`GAP` 与 `NO_TRADE`，并给出逐笔/日历/15 同窗口径 checks。
- 新增 8 个 `/api/quant/live|real/income-calendar` GET/POST 路由及权限映射；`QuantIncomeCalendarWorker` 默认关闭后台同步，可通过 `COINSCOPE_INCOME_CALENDAR_SYNC_ENABLED` 开启。
- 前端新增 `frontend/src/types/incomeCalendar.ts`、`frontend/src/utils/incomeCalendar.ts` 类型/校验和 `QuantIncomeCalendarPanel.vue`，在 `IncomeView.vue` 接入可切换月份、缺口/部分日/无交易日标签、合约汇总和原始流水展开。
- 发布样例：`backend/release/income-calendar/`（`config.example.env`、`RUNBOOK.md`、`verify_income_calendar.sql`、`manifest.example.json`）。

### 验证命令与实际结果

```text
mvn -B -ntp -f backend/pom.xml -Dtest=QuantIncomeCalendarServiceTest test
Tests run: 9, Failures: 0, Errors: 0, Skipped: 0

mvn -B -ntp -f backend/pom.xml -Dtest=QuantIncomeServiceTest,QuantIncomeCostTest,QuantIncomeCalendarServiceTest test
Tests run: 45, Failures: 0, Errors: 0, Skipped: 0

mvn -B -ntp -f backend/pom.xml package
Tests run: 917, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS

node --test tests/item15.test.mjs tests/item16.test.mjs tests/item18.test.mjs
tests 21, pass 21, fail 0, skipped 0

npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm test
tests 443, pass 443, fail 0, skipped 0

npm run build
Vite 7.3.8 build success
```

- 日历专项覆盖：月末跨日（`2026-01-31T15:59:59Z` 与 `16:00:00Z` 分属 1/2 月）、分页中断后从 cursor 恢复、重复同步、同编号冲突、仅资金费、仅划转、缺失日期、空覆盖（`NEVER_SYNCED`）、最早可核验/部分日、环境与账户隔离、关闭读取/同步后原始账单保留，以及同日同窗口与 15 的净收益/成交盈亏/手续费/资金费/收入笔数/转入转出逐项相等。
- 未执行：真实 OKX 模拟盘或实盘账单、真实 MySQL 重启续存、Docker 镜像构建、隔离部署、回退/再升级和浏览器截图。当前测试使用 H2 MySQL 模式和本地 Mockito 替身。

### 发布候选

- 路径：`output/releases/v12-18-income-calendar-20261218/`。
- 包含后端 JAR、前端生产 `dist`、`server.mjs`、配置样例、发布手册、验证 SQL、完整/专项测试日志和 `manifest.json`/`SHA256SUMS`。
- 包内文件 90 个，共 `65,560,370` 字节；`SHA256SUMS` 覆盖其余 88 个文件，逐项复算全部一致。
- `manifest.json` SHA-256：`d307b9bf7199ee43c99f6e8e702fc14e026e739c9748b2513d217695402fff03`；`SHA256SUMS` SHA-256：`407c5c829a0644f9f2cab87d1bff72fb42a2b2cd87f47f5c6ed89cc624e34ba8`。
- 后端 JAR SHA-256：`37751f7cd8101ab28991383ea570dc609e3d5bfb71b3d5716b0e75e7ed055fca`（`63,342,724` 字节）。该包仅为候选，未取得镜像摘要和隔离部署/回退证据。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 持久化流水、增量水位、事务分页恢复 | 本机已验证 | 9 项日历专项与 45 项收益相关测试通过；H2 MySQL 模式与 Mockito 替身 |
| 月历/日明细/区间及北京时间归日 | 本机已验证 | 月末跨日、缺口/部分日/无交易日测试；前端类型校验、443 项单测和生产构建 |
| 与 15 同账户同窗口对平 | 本机已验证 | `calendarRangeTotalsEqualItem15ForTheSameAccountAndWindow` 逐项相等 |
| 发布候选包 | 本机已生成，不可标可部署 | JAR/前端产物/样例/校验和已生成；Docker daemon、目标镜像摘要、隔离部署与回退未执行 |
| 真实 OKX 与服务器 | 未核验 | 本轮未访问真实凭证、业务库、OKX 私有接口或服务器 |

状态：**第 18 项本机实现与自动化验证完成；发布候选包已生成，但真实 OKX、MySQL 重启续存、镜像及隔离部署/回退证据缺失，当前不可标为“可部署”。** 下一编号仅交接 `19`，本轮到此停止。

## 2026-12-18 · 20 · 资本使用效率

### 范围与边界

- 只实施 `20`，未开始 `20A`；复用 `17` 的保证金快照与 `18` 的持久化净收益流水/同步水位。
- 本机验证只使用 H2 MySQL 模式、Mockito 替身、loopback API 和本地 Chrome。未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未部署、交易、撤单、平仓、调杠杆或启用策略；未提交或推送 Git。
- 保留工作区中原有其他任务改动；未改写本日志历史记录。下一编号仅交接 `20A`，本轮到此停止。

### 口径与实现

- 资金占用定义为账户级 USDT 线性永续已占用初始保证金（OKX 余额明细 `imr` / `OKX_BALANCE_USDT_IMR`），不含权益、可用资金、名义敞口或浮动盈亏。
- 有效间隔：相邻有效保证金快照按采样时刻左闭右开持有，占用额乘有效毫秒数求和；相邻采样间隔超过 `COINSCOPE_CAPITAL_EFFICIENCY_MAX_GAP_SECONDS`（默认 600）、保证金缺失、同一时间桶冲突或首尾无法锚定时记为缺口。零保证金是有效值，缺失不按零处理。默认窗口为截至快照与账单流水最近共同核验截止时间的 7 天；比较截止偏移受 `COINSCOPE_CAPITAL_EFFICIENCY_MAX_DATA_LAG_SECONDS`（默认 1800）约束。
- `averageOccupiedCapital = SUM(marginUsed × effectiveDurationSeconds) / SUM(effectiveDurationSeconds)`；只有分子与分母在环境、账户、币种、起止毫秒完全一致且覆盖完整时，才计算 `intervalEfficiency = netRealizedPnl / averageOccupiedCapital`。区间效率不做年化；零分母、缺口、账单不完整或范围不一致时 `efficiency=null` 并给出原因。
- 后端新增 `QuantCapitalEfficiency`、`QuantPersistedNetIncome`、`QuantCapitalEfficiencyService`、`QuantCapitalEfficiencyProperties`、`QuantCapitalEfficiencyConfiguration`、`QuantCapitalEfficiencyController`；`QuantPersistedNetIncome` 直接读取 `quant_income_bill` 与 `quant_income_sync_state` 的有效覆盖水位，核对 `balChg = pnl + fee`，划转入转出单列、不进入净收益，未知类型失败关闭。读取端点只查数据库，不调用交易所。
- 新增 `GET /api/quant/live/capital-efficiency` 与 `/api/quant/real/capital-efficiency`；模拟盘沿用 `canTradeDemo`，实盘仅 `canTrade`，无写路由。`COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED` 默认 `false`，实盘采样与账单同步仍由 17/18 独立开关控制；`compose.yaml` 已映射 4 个配置变量。
- 前端新增 `frontend/src/types/capitalEfficiency.ts`、`utils/capitalEfficiency.ts`、`utils/capitalEfficiencyPanel.ts`、`components/QuantCapitalEfficiencyPanel.vue`，接入 `AccountDesk.vue`：显示模拟盘/实盘、USDT、时间窗、覆盖时长与比例、快照/重复/零占用计数、资金占用时间（USDT·秒/小时）、平均占用、同期净收益、区间效率、分子分母公式、缺口原因与流水指纹；数据不完整时隐藏效率数值。通过 `/income?capital=off` 或关闭读取开关返回原收益页。
- `scripts/v12-20-release/` 新增候选包模板（Compose 覆盖、配置样例、RUNBOOK、fail-closed `release.sh`），`scripts/package-v12-20.mjs` 打包后端/前端构建上下文、本机构建产物、验证日志、浏览器截图、清单与校验和。

### 手算与逐项场景

- 非等间隔手算（窗口 00:00–01:00，最大间隔 20 分钟）：23:55 锚点 `100`，00:10 `200`，00:25 `100`，00:45 `0`，01:00 `0`。有效区间为 `[00:00,00:10]` 100×10m=`1000`、`[00:10,00:25]` 200×15m=`3000`、`[00:25,00:45]` 100×20m=`2000`、`[00:45,01:00]` 0×15m=`0`；资金占用时间合计 `6000 USDT·分钟 = 360000 USDT·秒 = 100 USDT·小时`，覆盖 `3600` 秒，平均占用 `100 USDT`。同期净收益 `-20 USDT` 时区间效率 `-0.2 = -20%`；不年化。该值同时出现在后端响应测试与浏览器夹具中。
- 已覆盖：负收益；零占用（覆盖完整但平均占用为 0，效率不可计算）；缺保证金（2400 秒有效覆盖、平均占用 137.5 USDT、效率为空）；长断档（20 分钟间隔超出 10 分钟阈值，形成 `LONG_GAP` 且不出效率）；重复采样（相同桶重复忽略、冲突重复失败关闭）；仅划转（净收益为 0、划转单列，有效率时效率 0）；账户切换（新账户不混入旧账户流水/快照，身份不唯一时 `ACCOUNT_ID_UNAVAILABLE`）；分子分母覆盖范围不一致（`INCOME_COVERAGE_END_GAP`，效率为空）。

### 验证命令与实际结果

```text
mvn -B -ntp -o -f backend/pom.xml -Dtest=QuantCapitalEfficiencyTest,QuantCapitalEfficiencyServiceTest,QuantCapitalEfficiencyControllerTest,QuantCapitalEfficiencyAuthorizationTest test
Tests run: 19, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

mvn -B -ntp -o -f backend/pom.xml package
Tests run: 917, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS

cd frontend
npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm.cmd test
tests 444, pass 444, fail 0, skipped 0

npm.cmd run build
Vite 7.3.8 build success (entry /assets/index-Dk0FuqDP.js)

PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm.cmd run test:browser
V12 desktop, mobile, 16A income/cost, 17 equity, 18 calendar, 19 attribution, 20 capital efficiency, account isolation and guest checks passed
```

- 浏览器证据：1440×940 与 390×940 两个视口，各 13 张截图，0 页面/网络断言错误；`output/playwright/v12-modules/results.json` 当前 SHA-256 `146310f5cb3bde0c051cd4c8e57c3773808740b5149238e11703738dc52add43`。覆盖完整值、实盘切换清空、环境错配、账单不完整、算术篡改拒绝、访客仅模拟盘与 `capital=off` 回退。
- 后端 JAR：`63,342,724` 字节，SHA-256 `37751f7cd8101ab28991383ea570dc609e3d5bfb71b3d5716b0e75e7ed055fca`。日志：`output/v12-20-backend-targeted.log`、`output/v12-20-backend-package.log`、`output/v12-20-typecheck.log`、`output/v12-20-frontend-test.log`、`output/v12-20-build.log`、`output/v12-20-browser.log`。
- 共享浏览器夹具还修正了 19 归因市场行缺少冻结版本标识的问题（测试夹具一行修正），使整页回归可运行；生产代码未因此变更。

### 发布候选包

- 路径：`output/releases/v12-20-capital-efficiency-20261218/`。
- 内容：`build-context/backend`、`build-context/frontend`、`artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar`、`artifacts/frontend/{dist,server.mjs}`、`compose.release.yaml`、`config.example.env`、`RUNBOOK.md`、`release.sh`、`manifest.json`、`SHA256SUMS`、本机验证日志、浏览器结果与 26 张截图。
- 包文件 `566` 个，共 `71,814,595` 字节；`SHA256SUMS` 覆盖其余 `565` 个文件，逐项复算一致，未包含真实 `.env`、凭证、状态库或业务数据。
- `manifest.json` SHA-256 `9754f20e57563a74f58dc6b9bf902a2da753c5cf5fc62e876481dc6ddc72a91f`；`SHA256SUMS` SHA-256 `074e4dfdac5846314133b2dd11d71fccc215ac6097200528a489f0ed8b69308f`；构建输入摘要 `86e3d565102e1e8cf0cfce43b47794c3d4efd23d23bf4798f3f269cd3776fcde`。
- 候选包 `release.sh plan` 通过只读校验；`check` 在 Docker 不可达处明确失败并拒绝继续。Docker daemon 当前不可达，未构建/归档实际镜像、未取得 imageId/digest、未执行隔离 `apply/verify/rollback/再 apply`；`manifest.verification.deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 非等间隔占用积分、有效间隔与范围对齐 | 本机已验证 | 手算值 `100 USDT` 平均占用、`-20%` 区间效率；17 项后端专项 + 2 项授权测试；全量 917 项通过 |
| 缺口/零占用/缺保证金/长断档/重复/仅划转/账户切换 | 本机已验证 | 后端响应与浏览器夹具覆盖；缺口和范围不一致时效率为空 |
| 接口与授权边界 | 本机已验证 | `/live` 可由访客与操作员读取，`/real` 仅操作员；POST 与伪造会话账号被拒；读取端点只查库 |
| 页面与回退 | 本机已验证 | 双视口、0 错误、26 截图；`capital=off` 隐藏新面板且原收益页保留 |
| 发布候选包 | 候选，不可标可部署 | 包、配置样例、手册、校验和、只读 plan 完成；无 Docker 镜像摘要、无隔离部署/回退证据 |
| 真实 MySQL/OKX、重启续存与服务器 | 未核验 | 未访问服务器/真实凭证/OKX；17/18 真实采样覆盖、账单同步水位、重启恢复及生产镜像兼容仍需在授权隔离环境复验 |
| 默认锁定 Chromium 与生产镜像 | 待复验 | 本次浏览器显式使用本机 Chrome `159.0.8154.59`；默认锁定 Chromium 未下载完成；镜像与隔离回退为发布阻塞 |

状态：**第 20 项本机实现、接口/页面手算核对、全量自动化与本地浏览器验证完成；发布候选包已生成，但缺少 Docker 镜像、隔离部署、回退及真实 OKX/MySQL 运行证据，当前不可标为“可部署”。** 下一编号仅交接 `20A · FastAPI 独立研究服务`；本轮到此停止。

## 2026-12-18 · 17 · 权益曲线（补记：本项执行期间另有 18–20 项并行会话，故追加于其后）

### 范围与边界

- 只实施 `17`；未开始 `18`，未改写历史记录。保留 OKX 模拟盘 `/api/quant/live` 与实盘 `/api/quant/real` 两套环境，默认模拟盘，实盘沿用 `canTrade` 独立授权，不新增、不恢复旧影子账户。
- 本机只使用隔离 H2 MySQL 模式库、本地 Mockito 替身和本地假的 OKX HTTP 服务；未访问服务器、业务数据库、真实凭证或 OKX 私有接口，未部署、重启现有服务、下单、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。

### 实现

- 新增增量迁移 `backend/src/main/resources/db/migration/V12_17__quant_equity_snapshot.sql` 与运行时建表 `QuantEquitySnapshotSchema`：`quant_equity_snapshot` 以 `(environment, account_id, bucket_start_ms)` 唯一，保存采样时刻、原始权益、原始保证金占用及来源、划转区间与净额、分页/重复摘要、`valuation_complete` / `margin_complete` / `flow_complete` / `complete` 和原因码，供第 20 项直接使用原始分母。
- 新增 `QuantEquitySnapshotSource` 与 `OkxQuantEquitySnapshotSource`：只读 `account/config`（取稳定 `uid`）、`account/balance`、`account/positions` 和 USDT 划转账单；账户级划转按 `type=1`、`subType=11/12` 和带符号 `balChg` 归类，重复同号去重、同号异值拒绝、未知类型/金额/游标失败关闭，超过 7 天可核验窗口或分页未读完时所有划转金额保持 `null`。
- 新增 `QuantEquitySnapshotService` 与 `QuantEquitySnapshotWorker`：`@Scheduled` 后台固定延迟采样，浏览器关闭不影响；同一环境、稳定账号、时间桶只落一行，重启后从已持久化最后一行续接；首点无前序基线不伪造划转；失败点保存为 `null` 并记录原因；`readEnabled` 未开启时历史读取返回 `enabled=false` 且不触发任何交易所读取。
- 新增 `QuantEquitySnapshotController`：`GET /api/quant/live/equity-history`、`GET /api/quant/real/equity-history`，按 `from/to` 返回密集时间桶；缺失桶为 `recorded=false` 且全部可空字段为 `null`，不插值；`equityChangeSincePrevious` 与扣除净划转的 `transferAdjustedChangeSincePrevious` 分列，后者仍明确包含未实现浮动盈亏。
- `OkxTradingGateway` 增加只读 `equitySnapshot()` 与稳定账号 `stableAccountId()`；`AuthSecurityConfiguration` 将两个历史接口分别加入模拟盘 `canTradeDemo` 和实盘 `canTrade` 规则；`application.yml` 增加默认全部关闭的 `coinscope.equity-snapshots.*` 开关（模拟盘采样、实盘独立采样、历史读取、桶长、查询上限、分页预算、采样间隔）。
- 前端新增 `equityHistory.ts` 类型/严格校验、`equityHistoryPanel.ts` 请求控制器和 `QuantEquityHistoryPanel.vue`；`QuantEquityChart.vue` 增加 `variant="snapshot"`，真实 `null` 原样传给 ECharts 且 `connectNulls:false`；`AccountDesk.vue` 在收益页按账户/环境 key 挂载，`IncomeView.vue` 明示权益变动（含未实现）与第 15 项已实现净收益口径不同；开关关闭时面板不渲染，保留原七天收益页。
- 新增发布模板 `release/v12-17/`：`compose.release.yaml`、`config.example.env`、`migrations/`、`manifest.example.json`、`RUNBOOK.md` 和 fail-closed `release.sh`（check/plan/apply/verify/rollback；回退仅关闭三个开关并恢复旧镜像，保留新表和七天页面）。

### 验证命令与实际结果

```text
# 后端第 17 项专项（独立临时工作区，避免与并行会话共享 target/ 冲突）
mvn -B -ntp -o -f %TEMP%\coinscope17-verify\backend\pom.xml -Dtest=QuantEquitySnapshotServiceTest,OkxQuantEquitySnapshotSourceTest,OKXEquitySnapshotTest,QuantEquitySnapshotAuthorizationTest test
Tests run: 19, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

# 后端完整打包（同一隔离快照）
mvn -B -ntp -o -f %TEMP%\coinscope17-verify\backend\pom.xml clean package
Tests run: 919, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS
JAR 63,342,833 bytes, SHA-256 FCC46F945287D4E4EE80B8C242D0A48EF52494B0F2C7FAACEA36591FCCB0E0A9

# 前端
npm run typecheck   -> exit 0
npm test             -> tests 444, pass 444, fail 0
npm run build        -> Vite 7.3.8 build success（入口 /assets/index-Dk0FuqDP.js）
PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm run test:browser
V12 desktop, mobile, 16A income/cost, 17 equity, 18 calendar, 19 attribution, 20 capital efficiency, account isolation and guest checks passed
```

- 第 17 项专项覆盖：迁移 DDL 两次执行且保留既有行、同桶重复去重、重启从持久化采样续接、断档桶保持 `null`、跨断档划转累计、已知入金/出金不增加剔除划转变化、零余额/零保证金保留为数值 0、跨环境/跨稳定账号隔离、保证金缺失与断连落空、读取开关默认关闭、后台 `@Scheduled` 在无浏览器路径下运行、实盘独立开关与权限、以及划转分页/重复冲突/未知类型/超窗失败关闭。测试使用 H2 MySQL 模式、Mockito 和本地假 OKX HTTP 服务。
- 前端类型校验拒绝缺失点携带数字；浏览器结果 `output/playwright/v12-modules/results.json` SHA-256 `146310F5CB3BDE0C051CD4C8E57C3773808740B5149238E11703738DC52ADD43`，DEMO/REAL 各 2 视口，`errors: []`；截图 `income-1440.png` / `income-390.png` 可见缺失桶断线。

### 发布候选包

- 模板路径：`release/v12-17/`。
- 候选包路径：`output/releases/v12-17-equity-curve-20261218/`。
- `manifest.json` SHA-256：`94c70994a006b42492761b57d5bcbe00dc5d0de29c20da263481af7a1a546fd6`；`SHA256SUMS` SHA-256：`ba5c131fa85907e9e7a80d91035f95c005dd972cd48ba171b4669dde517c6fbf`；构建输入摘要：`859154444e48a028c0913f5c9dd49266b4bbf6c1abf73532289349ec4af1160a`。
- 包内 16 个校验目标逐项复算一致；`status=LOCAL_CANDIDATE_NOT_DEPLOYABLE`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 增量迁移、唯一键、原始分母字段 | 本机已验证 | H2 MySQL 模式执行发布 DDL 两次并保留已有行；真实 MySQL 未演练 |
| 后台只读采样、重启续接、同桶幂等、断档/划转/零余额 | 本机已验证 | 19 项专项与 919 项完整后端包通过；浏览器关闭后调度由 `@Scheduled` 路径保证 |
| 历史查询、null 断线、入金不计盈利 | 本机已验证 | 服务测试 + 前端校验 + 浏览器两视口截图；无插值代码路径 |
| 发布模板与回退步骤 | 本机已生成，不可标可部署 | `release/v12-17/` 与候选包已生成；Docker daemon 不可达，无镜像 ID/摘要，未做隔离部署、冒烟与回退 |
| 真实 MySQL、真实 OKX、服务器 | 未核验 | 未访问真实凭证/业务库/OKX；无真实采样数据 |

状态：**第 17 项本机实现与自动化验证完成；发布候选包已生成，但真实 MySQL、镜像、隔离部署和回退证据缺失，当前不可标为“可部署”。** 下一编号仅交接 `18`，本轮到此停止。

## 2026-12-18 · 20A · 独立 FastAPI 研究服务

### 范围与边界

- 只实施 `20A`，未开始 `20B`；保留 `quant:8091`、`/live/*`、Java 交易路由、`compose.yaml` 和现有数据卷不变，不恢复旧影子账户，不复用 `compose.v12.yaml`、旧研究项目名或旧账户启动脚本。
- 研究服务不持有交易凭证，镜像只复制 7 个只读研究模块、固定版本的 vn.py 运行库和 `research_v12` 包；无数据库客户端、无账户任务、无下单/撤单/平仓/调杠杆/启用策略路径，执行权仍在 Java。
- 仅本机开发与独立测试环境：未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未部署、未操作任何现有服务，未提交或推送 Git。冻结输入只读取 OKX 公开行情/资金费/主动成交端点，无凭证。
- 下一编号仅交接 `20B`，本轮到此停止。

### 实现

- 新增 `quant/research_v12/`：`__init__.py`、`schemas.py`（Pydantic 有界输入模型）、`compute.py`（复用 `research.run_research` 的计算适配器与输入摘要/依赖锁核对）、`api.py`（FastAPI 应用）、`requirements.txt`（独立依赖锁）、`freeze_input.py`（测试用冻结导出器）、`compare_legacy.py`（旧/新 HTTP 对照脚本）。
- `GET /health/live` 为进程存活探针；`GET /health/ready` 对比 `requirements.txt` 与实际安装版本，不一致返回 `503` 并标明 `degraded`；`POST /internal/v1/diagnostics/market-state` 默认 `403`，仅在 `RESEARCH_V12_DIAGNOSTICS_ENABLED=true` 的隔离对照栈开启。关闭了 OpenAPI/文档路由。
- 输入边界：固定 `BTC-USDT-SWAP` / `4H`；恰好 300 根连续、对齐且 `confirmed=true` 的 K 线；最后 1 根必须是相对 `observedAt` 的最新已收盘 4H 周期；配对 `ETH-USDT-SWAP` 300 根逐根对齐；订单流/资金费合约须与请求一致；`extra=forbid`（顶层与 K 线）、价格 `0<x<=1e9`、成交量 `0<=x<=1e18`、拒绝 NaN/Inf、请求体上限 2 MiB（`413`）。
- 计算仍走共享的 `research.run_research`，不重写算法；响应在旧字段之外只追加 `algorithmVersion=research-v12.20A.1`、`inputDigest` 与 `service={name:research-v12, executionMode:research, tradingEnabled:false}`，`executionMode` 始终为 `research`。
- 加固点（相对旧 `/research`）：旧端点会静默丢弃未收盘尾根并对连续 299 根照常出结果；新服务对 299 根、未收盘、缺口/未对齐、陈旧观察窗均返回 `422`。旧服务会把校验失败中的 NaN 回显导致 500；新服务改为有界、不回显原始输入的错误体。
- 镜像与编排：`quant/Dockerfile.research-v12`（仓库根构建上下文、`python:3.13-slim-bookworm` 固定摘要、`PYTHONPATH=/opt/upstream:/app`、非特权用户 UID 10001、绑定 8100）；`compose.research-v12.yaml` 只增加 `research-api` 与 `internal: true` 的 `research-v12-internal` 网络，profile 为 `research-v12`，无宿主端口、无凭证、只读根文件系统、临时 `.vntrader`/`/tmp`；`.env.research-v12.example`（已加入 `.gitignore` 例外）与 `release/v12-20a/` 发布模板（含仅测试用的 `compose.isolated.yaml`、`release.sh`、`RUNBOOK.md`）。
- 新增 `scripts/package-v12-20a.py` 生成候选包；`.gitignore` 仅新增一行 `!.env.research-v12.example`。

### 冻结输入与旧/新对照

- 冻结文件 `quant/tests/fixtures/btc-usdt-swap-4h-300.json`（文件 SHA-256 `5890a1ab…440e`，内容摘要 `sha256:5a67f1b9e4472a5c5292004d24795fcb2142d3163c39d12ae3be1c45d06ead70`）：`observedAt=2026-12-18T11:53:17.757000+00:00`，最后已收盘 4H `2026-12-18T04:00:00+00:00`，BTC/ETH 各 300 根连续已收盘 K 线，12 个连续 5 分钟主动成交桶，资金费率 `3.40616520838e-05`、`stale=false`，含 4 条 `dataChecks`，记录公开端点、采集时间与截止时间。
- 旧 `/research` 用隔离 stdlib 处理器（临时回环端口），新服务用真实 `uvicorn research_v12.api:app` 子进程（临时回环端口），两者接收同一冻结输入；容限固定为 `1e-12`。
- 对照结果（`output/v12-20a/legacy-parity.json`）：`frozen-300-closed` 与 `auxiliary-missing` 两个场景旧/新均 200，11 个旧响应字段逐项一致，`maxNumericDelta=0.0`，不一致 0 处；市场状态 `trend`；信号 `adx-regime=short`、`tsmom=short`、`zscore-reversion=flat`、`supertrend=short`、`squeeze=flat`、`order-flow=flat`、`funding=flat`、`stat-arb=flat`，全部 `dataReady=true`。
- 辅助缺数场景（orderFlow/funding/pairedCandles 缺失）：5 个 K 线信号仍 `dataReady=true`，3 个辅助研究信号 `unavailable` 且 `dataReady=false`，`executionMode=research`；`stale=true` 的资金费同样降级为 `unavailable`；以上旧/新一致。

### 验证命令与实际结果

```text
# 隔离虚拟环境（仓库外），使用同一 requirements 锁
py -3.14 -m venv %TEMP%\coinscope-v12-20a-venv
%TEMP%\coinscope-v12-20a-venv\Scripts\python.exe -m pip install -r quant/research_v12/requirements.txt
installed: fastapi 0.138.0, pydantic 2.13.4, uvicorn 0.49.0, numpy 2.5.3, pandas 3.0.6, TA-Lib 0.8.1, plotly 7.1.0

$env:PYTHONPATH="integrations/vnpy-cta/runtime;quant"
...\python.exe -B -m unittest discover -s quant/tests -p "test_research_v12.py" -v
Ran 17 tests in 3.326s — OK

...\python.exe -B quant/research_v12/compare_legacy.py
passed=true; scenarios 2; legacyStatus/newStatus=200/200; maxNumericDelta=0.0; mismatches=[]

# 离开源码目录：复制 Dockerfile 列出的文件到临时根目录后启动 uvicorn
Copied 7 quant modules + research_v12 runtime files + vnpy runtime to %TEMP%\v12-20a-image-sim-200837
modules loaded outside repository: true; live/ready=200/200 (UP, dependencies ok); digest match=true; executionMode=research

# Docker 与 Compose
docker build -f quant/Dockerfile.research-v12 -t coinscope-research-v12:v12-20a-local .
exit 1: failed to connect to the docker API at npipe:////./pipe/dockerDesktopLinuxEngine
docker compose -f compose.yaml -f compose.research-v12.yaml --profile research-v12 config
research-api: no host ports, expose 8100 only, networks=[research-v12-internal internal=true], read_only=true,
cap_drop=[ALL], env only PYTHONUNBUFFERED/RESEARCH_V12_DIAGNOSTICS_ENABLED(false)/TZ; quant section unchanged

# 候选包内发布脚本（Git Bash + 隔离 venv 的 python3 shim + 隔离基座 env）
bash release.sh plan  --config ...  -> exit 0; "release override: no host ports, internal network only, diagnostics closed"
bash release.sh check --config ...  -> exit 1; "BLOCKER: docker daemon is unavailable; candidate remains not deployable"
COMPOSE_PROJECT_NAME=real-time-quotes -> exit 2; "refusing to use existing or retired project name"
sha256sum -c SHA256SUMS             -> 132/132 OK
```

- 测试覆盖：live/ready 与依赖锁失配 `503`、诊断默认 `403`、2 MiB 超限 `413`、冻结输入完整计算与重复运行一致、旧/新全字段对照、辅助缺数降级与资金费过期降级、缺根/缺口/未对齐/未收盘/陈旧观察窗/未知字段/错误合约/错误周期/合约不匹配/NaN/负成交量拒绝，以及旧端点接受但新服务加强的 299 根与未收盘场景。
- 证据目录：`output/v12-20a/`（`legacy-parity.json`、`compare` 运行日志、`clean-copy.json`、Compose 片段、Docker 阻塞日志、`release-plan.log`、`release-check.log`、17 项测试日志）。
- 测试期间发现并修复的真实缺陷：Pydantic 拒绝 NaN 后 FastAPI 默认异常处理器回显 NaN 导致响应序列化 500；现由自定义 `RequestValidationError` 处理器返回有界 `422`。

### 发布候选包

- 路径：`output/releases/v12-20a-research-api-20261218/`，133 个文件，共 `1,717,298` 字节；`SHA256SUMS` 覆盖其余 132 个文件，逐项复算一致。
- 内容：`compose.release.yaml`、`compose.isolated.yaml`（仅隔离测试）、`config.example.env`、`RUNBOOK.md`、`release.sh`、`build-context/`（镜像实际输入，含 `integrations/vnpy-cta/runtime`）、`fixtures/btc-usdt-swap-4h-300.json`、`evidence/`、`manifest.json`、`SHA256SUMS`。不含真实 `.env`、凭证、状态库或业务数据。
- `manifest.json` SHA-256 `22c6b814810f576c6009885dbb98e3611fe67a272a8dae9c759d167f86b53b34`；`SHA256SUMS` SHA-256 `f40ab98f78ea3e37ef15e73b84abf0cbaee7ec39b655ab8e3dfa6149e7def3d1`；构建输入摘要 `f4862df58f7bb531dba97a51e12daf11a81c6c10e6aad7356a505a55c4c09599`；共享模块 `quant/runner.py` 摘要 `a70de2a634e668d90b78c831e6f27e3bf61e064765f8f867d48d19cfc0df9dd7`。
- `manifest.verification.deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`，无 `images/`、无 imageId/digest。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 有界输入、健康探针、诊断开关、计算适配 | 本机已验证 | 17 项 unittest、2 MiB/NaN/缺根/未收盘/陈旧窗拒绝与辅助降级 |
| 冻结 BTC 4H 300 根真实公开输入 | 本机已验证 | 公开端点导出，摘要与截止时间入夹具及清单；非页面汇总响应 |
| 与旧 `/research` 同一输入对照 | 本机已验证（宿主 venv） | 两场景 `maxNumericDelta=0.0`、0 不一致；镜像内对照仍待做 |
| 离开源码目录运行 | 本机模拟已验证 | Dockerfile COPY 文件集在临时目录启动 uvicorn，ready UP、摘要一致；非真实容器 |
| Compose 合并与“不碰原服务” | 本机已验证 | 有效配置只增 `research-api` 与内部网络，无宿主端口/凭证，`quant` 段未变 |
| 发布包、隔离部署与回退 | 候选，不可标可部署 | 包/清单/脚本/手册/SHA256 与 `plan`、`check` fail-closed 已生成；Docker daemon 不可用，缺镜像 ID/摘要与隔离 `apply→verify→rollback→apply` 证据 |
| 真实快照的镜像内对照、服务器 | 未核验 | 未访问服务器/真实凭证/业务库；本轮仅本机隔离验证 |

### 并行会话注意

- 执行期间同工作区有其他编号会话并行运行：`quant/research_v12/` 曾被另一会话写入含 `worker.py`/`jobs.py`/`repository.py` 的文件后清空（仅余空 `migrations/` 与其 `__pycache__`），本项随后重建并验证了 20A 文件；`quant/runner.py` 在 20:05–20:07 被并行会话修改（回测能力），本项在最新字节（摘要 `a70de2a6…9dd7`）上重跑了测试、对照、目录外模拟并重新打包。若后续仍有并行改动，应以 `manifest.source.sharedModules` 与 `buildInputDigest` 为准复核。

状态：**第 20A 项本机实现、输入冻结、旧/新同输入对照、离开源码目录运行模拟、Compose 检查和候选包生成完成；缺少 Docker 镜像与隔离部署/回退证据，当前不可标为“可部署”。** 下一编号仅交接 `20B`，本轮到此停止。

## 2026-12-18 · 29 · 前向盈利验证

### 范围与边界

- 只实施 `29 · 量化研究 · 前向盈利验证`，未开始 `30`；复用 15/18 的持久化模拟盘账单/同步水位、19 的策略版本与订单归属思路，以及 20A 的候选包和 fail-closed 发布脚本模式。未修改旧影子账户、原 `quant:8091`、`/live/*` 或 Java 交易执行权。
- 本机只使用 H2 MySQL 模式、脱敏 Java 夹具、纯确定性评估器、前端严格校验器和本地 Playwright 模拟服务。未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未下单、撤单、平仓、调杠杆、启用策略或启用实盘，未提交或推送 Git。
- `quant/round6_model12.py` 的 90 天/20 笔与有效观察日思路只用于口径核对；旧离线控制模型没有替代 Java 运行时链路或真实 OKX 证据。

### 实现

- 新增纯确定性 `QuantForwardValidation`：冻结标准强制最短 90 天、最少 20 笔平仓、净收益下限大于 0、成本与已实现回撤上限、采样最大间隔 60–86400 秒；校验标准摘要和采样证据摘要，唯一匹配账单到订单、实例和版本。显式过滤启动前、人工/无归属、其他版本、其他实例、其他标的、实盘、其他账户和划转；同值重复忽略，冲突重复、不唯一归属、未归属结算、账单算术不一致和版本变化均失败关闭。
- 新增 `quant_forward_observation`、`quant_forward_observation_sample`、`quant_forward_order_version` 及 `V12_29__quant_forward_validation.sql`。观察记录只插入不更新；升级不自动创建观察。`start_at` 前订单摘要和计数在冻结时保存，冻结后若基线订单集合变化则阻断。
- 新增 `/api/quant/live/forward-observations`、`/api/quant/live/forward-observations/{id}`、冻结 POST 与只读采样 POST；不提供实盘路径。三个配置开关 `READ/FREEZE/SAMPLING` 默认全部 `false`，实盘沿用原 `canTrade` 独立边界。
- 采样只从冻结起点之后读取已归档模拟盘账单、策略状态和账单同步水位，记录不可变检查点；只有相邻采样不超阈值、实例处于 `RUNNING` 且账单覆盖整个区间的时间才计入有效观察期。后台调度默认关闭，开启后也不启动/停止策略或调用交易接口。
- 页面新增 `QuantForwardValidationPanel.vue`、严格响应校验和控制器，显示 `运行健康 / 观察中 / 样本不足 / 通过 / 未通过` 五种状态、独立运行健康、冻结身份/标准、唯一成交结算、过滤计数、缺口/中断/重启和采样证据。原近七天账户总账保留为明确标注的“非策略前向业绩”，不计入前向结论。
- 新增 `scripts/v12-29-release/` 与 `scripts/package-v12-29.mjs`：默认全关配置、迁移和只读 SQL、要求已知活动会话/持仓/挂单/在途任务均为零的预检、Docker/镜像/摘要校验、隔离 `apply/verify/rollback` 和回退保留数据约定。

### 逐项验证

- 阈值边界：精确 `90 天 + 20 笔 + 净收益 49 USDT + 成本 0 + 回撤 8 USDT` 通过；净收益、成本、回撤任一越过边界即未通过；19 笔为样本不足。
- 过滤与唯一性：脱敏样本分别命中启动前、人工/无归属、其他版本、其他实例、实盘、其他账户和划转；同值重复账单忽略，冲突重复、同一订单多归属和账单净额不一致失败关闭。服务重启后观察和采样仍从 H2 恢复，且只统计冻结起点后的唯一策略账单。
- 观察中断/重启：暂停两个采样间隔后恢复，只累计运行且覆盖完整的 87 天，不把停机计为有效观察期；中断/重启次数单列。版本参数变化后旧观察返回 `FAILED + requiresNewObservation=true`，以新版本和新起点冻结得到新观察。
- 证据不足：没有采样、采样摘要篡改、版本变化或账单未覆盖均不得显示通过；前端校验器拒绝 `FAILED + passed=true`、空证据 `PASSED`、失败列表非空却 `PASSED`、算术不一致和门槛未满足却 `PASSED`。
- 迁移幂等：在 H2 MySQL 模式连续执行 `V12_29__quant_forward_validation.sql` 两次，三张新表存在且第二次执行不报错。

### 验证命令与实际结果

```text
# 定向编译本编号新增 Java 源码，并用隔离 JUnit Platform runner 运行专项：
QuantForwardValidationTest + QuantForwardValidationServiceTest
Tests run: 10, Failures: 0, Errors: 0, Skipped: 0

# 完整后端 Maven 编译两次均在无关源码处被阻断：
mvn -B -ntp -o -f backend/pom.xml -DskipTests compile
BUILD FAILURE：PriceBehaviorResearchService.java 3 个既有类型/API 错误

cd frontend
npm.cmd run typecheck
exit 0

node --test tests/item29.test.mjs
tests 4, pass 4, fail 0

npm.cmd test
tests 504, pass 504, fail 0

npm.cmd run build
Vite 7.3.8 build success

PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe
V12_FORWARD_ONLY=1 npm.cmd run test:browser
V12 29 forward validation desktop/mobile checks passed
```

- 专项前端浏览器结果：`output/playwright/v12-modules/results.json` SHA-256 `93a9450cf69e478e585fd7649e08ee3502e8b74a45e0afc549c525c1f69d3caa`，1440/390 两视口 `errors: []`、无横向溢出；截图 `forward-1440.png` SHA-256 `c2f160d0f51342e3271761637eca8e3eb75ceaf949bed6c38b6997920f186e5c`，`forward-390.png` SHA-256 `e34baa9b33a1a8e46a11520d9484e751f0d74c9dc99df26ee4a31fa31216bbf6`。
- 完整浏览器脚本在通过前向页断言后，继续运行到无关的“研究服务状态”夹具时失败（实际为“研究服务状态不可用，旧快照已清除”；缺 `服务版本`）；日志为 `output/v12-29-browser-full.log`。该失败未修改无关代码，也不影响已完成的编号 29 专项浏览器证据。
- 后端专项日志：`output/v12-29-backend-targeted-live.log`，SHA-256 `3d094af0bd406f198fb7feab4da3ba9f82ae68a27d52c8ab92a78f3c2e36d1c2`；完整编译阻塞日志：`output/v12-29-backend-compile-failure.log`、`output/v12-29-backend-compile-retry.log`。

### 发布候选包

- 路径：`output/releases/v12-29-forward-validation-20261218/`。
- 内容：`build-context/backend`、`build-context/frontend`、`artifacts/frontend/{dist,server.mjs}`、`migrations/V12_29__quant_forward_validation.sql`、`compose.release.yaml`、`config.example.env`、`verify.sql`、`RUNBOOK.md`、`release.sh`、`evidence/`、`manifest.json`、`SHA256SUMS`；不含真实 `.env`、凭证、状态库或业务数据。
- 包内文件 `676` 个，共 `8,450,248` 字节；`SHA256SUMS` 覆盖其余 675 个文件，逐项复算一致。`manifest.json` SHA-256 `c81d6cd4a1cf9bdce478ae15c2b3de7588b28d3ccfc7c1c6ad16db54738ebb68`；`SHA256SUMS` SHA-256 `5d0961052722207fc7c65f0d789f1d6fed44697010bbd972c35a8cbe634b2ee6`；构建输入摘要 `2cadfcc1004cad8cf09ebf9255423289bf2d9ba04644ebefe6fb52f1eb9c4b89`。
- 由于完整后端 Maven 编译被无关 `PriceBehaviorResearchService` 阻断，`artifacts/backend` 故意缺失，未把旧 JAR 冒充编号 29 产物；`status=BUILD_BLOCKED_CANDIDATE`、`verification.deployable=false`。`release.sh plan` 通过；`release.sh check` 在复算 674 个文件（当时尚未纳入检查日志）与清单约定后，因 Docker daemon 不可用明确阻塞。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 冻结、独立起点、唯一匹配、版本隔离与五态判定 | 本机已验证 | 10 项 Java 专项；脱敏样本覆盖过滤、重复、冲突、版本变化、重启、迁移幂等和阈值边界 |
| 前端独立面板与旧七天总账隔离 | 本机已验证 | 4 项编号 29 单测、类型检查、504 项全量单测、生产构建及 1440/390 专项浏览器 |
| 迁移与可回退发布模板 | 本机已生成，不可标可部署 | 幂等迁移、配置样例、预检、`plan/check/apply/verify/rollback`；`plan` 通过，`check` 按 Docker 缺失阻塞 |
| 候选包与完整后端 JAR | 构建阻塞候选 | 包和校验和可复算；完整 Maven 编译被无关源码阻断，未含编号 29 后端 JAR；完整浏览器另有无关研究服务夹具失败 |
| 真实 MySQL/OKX、90 天观察、隔离部署与回退 | 未核验 | 未访问真实数据库、凭证、服务器或 OKX；没有真实观察期和成交证据，不能标前向通过；编号 28 上游准入实测证据亦待部署方复核 |

状态：**第 29 项本机实现、脱敏逐项验证、前端构建/专项浏览器与候选包生成完成；因无关后端编译阻塞、缺少 Docker 镜像和隔离部署/回退证据，发布物仅为 `BUILD_BLOCKED_CANDIDATE`，不可标为“可部署”；真实前向观察保持未验。** 下一编号仅交接 `30`，本轮到此停止。

## 2026-12-18 · 26 · 样本外验证

### 范围、前置与边界

- 只实施 `26`，下一编号仅交接 `27`，本轮到此停止。保留原 `quant:8091`、`/live/*`、固定参数 `/api/quant/robustness` 和现有账户/环境边界；未恢复旧影子账户，未提交或推送 Git。
- 仓库当前没有可运行的 20B 任务登记服务或 20C Java 任务接口，只有前端订阅客户端和静态 `RoundTwo12` 验证说明；本项补齐了仅限样本外验证的持久化任务层、Java 操作员鉴权、事件/查看日志和 Vue 任务页，不能冒称复用了不存在的 20B/20C 实现。
- 仅使用 H2 MySQL 模式、本地 Mockito/Python 替身和合成 K 线夹具。未访问服务器、真实凭证、既有服务或业务库，未调用 OKX 私有接口或付费服务，未下单、撤单、平仓、调杠杆或启用策略；未打开任何尚未使用的正式保留集。

### 冻结协议与实现

- `quant/out_of_sample.py` 新增 `oos-walk-forward-1`：调参前锁定 `inputStart/trainStart/developmentEnd/holdoutStart/holdoutEnd`、初始训练、滚动折数/验证窗、间隔、标签跨度、成本、预热和数据边界；计划摘要与保留期键由规范化 JSON 计算，Java 与 Python 共用测试向量。
- 开发阶段只接收 `[inputStart, developmentEnd)`：每折在扩展训练窗内评估候选，只按训练期日收益均值/尺度完成标准化与排序，冻结参数后才评估该折验证窗；验证/保留数据不能参与选择和标准化拟合。最终版本取最后一折训练期选定参数及标准化，重调候选生成新版本。
- 标签窗口把下一根成交所需的标签跨度从窗口末端截除，并在结果中保存 `decisionAt/labelEndAt/windowEnd`、截断根数和零穿越边界；间隔必须不小于标签跨度。缺一根即返回 `WAITING_FOR_NEW_SAMPLE`，不缩短“训练/每折验证/最终保留各至少 300 个标签完整样本”的标准。
- 开发响应只含封存的保留期元数据，`holdout.result` 与 `holdout.inputDigest` 均为空；`/robustness/oos` 的 `mode=holdout` 只能显式携带已冻结参数、参数摘要和标准化摘要，服务会校验摘要并只应用、不重拟合。
- Java 新增 `QuantOutOfSampleSchema/Repository/Service/Controller/Support`：`quant_oos_task` 绑定任务号、主体、幂等键、请求/计划/保留期摘要、状态和单项停用；`quant_oos_version` 保存不可变版本、候选/参数/输入/结果摘要、参数、结果和失败；`quant_oos_view_log` 追加计划、开发、冻结、首次查看、重复缓存、拒绝和停用日志。
- `quant_oos_holdout_claim` 以 `holdoutKey` 为主键全局原子占用窗口。首次查看在读取前先占位；成功返回 `FIRST_INDEPENDENT_VIEW`，同任务同版本重复查看只回首次缓存并追加 `REPEATED_CACHED_VIEW`，新版本或其他任务复用同一窗口均被 409 拒绝；首次失败保留 `FAILED_CONSUMED`，不能重试后重标独立。
- `/api/quant/out-of-sample/**` 全部要求 `canTrade` 操作员，身份只取会话 `AuthPrincipal.accountId()`；访客、匿名、伪造 `X-Session-Account` 均不进入服务。功能开关 `COINSCOPE_OOS_ENABLED=false` 默认关闭；`POST .../disable` 仅停用单项任务，保留历史可重开。
- `application.yml` 与根 `compose.yaml` 映射 `COINSCOPE_OOS_ENABLED`（默认 `false`）；发布覆盖文件只定向更新 `quant/backend/frontend`，不触碰数据库卷和交易凭证。
- 前端新增 `QuantOutOfSamplePanel.vue`、`outOfSample.js` 与样式，接入“量化研究 → 样本外验证”；支持锁定计划、任务列表、按任务号重开、重新调参、冻结版本/折叠/标准化/摘要、失败原因、查看日志、显式二次确认首次查看和单项停用。普通 `QuantRobustnessPanel.vue` 改称“普通时间分段测试”，明确不是独立样本外。

### 逐项验证

- 标签跨界：合成开发窗每折训练/验证的 `labelEndAt <= windowEnd`，末跨度从交易数据截除，结果记录 `truncatedBoundaryBars=1`。
- 训练不读未来：篡改首折验证起点及之后全部价格，对首折所选参数、训练净收益、标准化证据逐项相等；标准化 `maxObservedAt` 不超过对应训练截界。
- 缺数据/标准不缩短：少一根 K 线返回 `WAITING_FOR_NEW_SAMPLE`，`missingBars=1`，不含折叠、参数或成绩；Java 服务落版本/任务等待状态并可在新实例重开。
- 重复查看/重新调参：首次查看写日志并返回独立结果；第二次不发历史/量化计算，只回缓存；新版本和另一任务相同窗口被拒并追加拒绝日志；首次失败消耗窗口。
- 持久化/停用：H2 重建服务实例后按任务号重开；停用后拒绝运行和查看，但任务、版本和查看日志仍可读。
- 鉴权：匿名 GET 401、匿名带 CSRF POST 401、访客 GET/POST 403、操作员读写 200、写请求无/错 CSRF 403、伪造会话账号 401、格式错误 JSON 400；服务交互次数符合预期。

### 命令、实际结果与证据

```text
py -3.12 -B -m unittest discover -s quant/tests -p "test_out_of_sample*.py" -v
Ran 10 tests: OK

py -3.12 -B -m unittest discover -s quant/tests -p "test_robustness.py" -v
Ran 17 tests: OK

py -3.12 -B -m unittest discover -s quant/tests -p "test_robustness_http.py" -v
Ran 4 tests: OK

# 工作区完整 Maven 编译在无关并行源码处失败：
mvn -B -ntp -o -f backend/pom.xml -DskipTests compile
BUILD FAILURE:
- QuantResearchJobService.java:159,185 未处理 JsonProcessingException
- QuantStrategyLifecycleService.java:136,168,176,415 平行任务类型/方法签名不匹配

# 为不修改无关源码，本项 Java 源码与 3 个测试类使用现有依赖类路径单独 javac，
# 经 JUnit Platform Launcher 执行：
QuantOutOfSampleServiceTest + QuantOutOfSampleSupportTest: 9/9 passed
QuantOutOfSampleAuthorizationTest: 3/3 passed

cd frontend
npm.cmd run typecheck       -> exit 0
node --test tests/outOfSample.test.mjs tests/quantRobustness.test.mjs tests/roundOne12.test.mjs
tests 28, pass 28, fail 0
npm.cmd test
tests 513, pass 513, fail 0
npm.cmd run build
Vite 7.3.8 build success（入口 dist/assets/index-CDTx7x-0.js）

node --check scripts/package-v12-26.mjs
py -3.12 -B -m py_compile quant/out_of_sample.py quant/tests/test_out_of_sample*.py
bash -n scripts/v12-26-release/release.sh
docker compose -f compose.yaml -f scripts/v12-26-release/compose.release.yaml config --quiet
全部语法检查通过
```

- 日志：`output/v12-26-python-tests.log`、`output/v12-26-java-targeted.log`、`output/v12-26-backend-compile-blocker.log`、`output/v12-26-typecheck.log`、`output/v12-26-frontend-test.log`、`output/v12-26-frontend-full-test.log`、`output/v12-26-build.log`。
- Java 测试向量证明 Java/Python 的计划、参数、合约、K 线和输入摘要算法一致；Python HTTP 测试经真实 loopback `/robustness/oos` 验证返回封存状态、422/400/429 和 `LIVE` 零调用。
- 前端完整 513 项通过；最新生产构建输出 `QuantResearchView-83B7TwzZ.js` 与 `QuantResearchView-DOSQ8hIF.css`，Vite 7.3.8。

### 发布候选包与回退

- 路径：`output/releases/v12-26-out-of-sample-20261218/`；状态 `BUILD_BLOCKED_CANDIDATE`，`verification.deployable=false`。
- 内容含 `build-context/{backend,frontend,quant-context}`、前端构建产物、`migrations/V12_26__quant_out_of_sample.sql`、`compose.release.yaml`、`config.example.env`、`RUNBOOK.md`、`release.sh`、验证日志、`manifest.json`、`SHA256SUMS`。由于完整后端 Maven 编译被无关源码阻断，包内故意不含旧 JAR，`images.backend.artifactIncluded=false`；脚本的时效保护会拒绝把旧 JAR 冒充本项产物。
- 包文件 `1,011` 个，共 `13,780,615` 字节，无 `.pyc`、真实 `.env`、凭证、状态库或业务数据；`SHA256SUMS` 逐项复算全部通过。`manifest.json` SHA-256 `3d6699a48551f00c452b89d0f78f7d379e3ecf828ad2ab69b794328d49329ea1`；`SHA256SUMS` SHA-256 `344abf4cd8d1ebce952c122474750242bc86f2babc04d9d01f7cc4bc8c791c3d`；构建输入摘要 `34e0d11006a4090b20f040e261f8061db8ed3524647a0c84de95aad1dea3b9fe`。
- `release.sh plan` 通过并输出 `quant/backend/frontend` 影响面、迁移、默认关闭和回退保留任务表；`release.sh check` 复算校验和后在 Docker daemon 不可达处明确失败。回退流程为先关 `COINSCOPE_OOS_ENABLED`、恢复旧三服务镜像、保留任务/版本/占用/日志表并重跑验证，禁止删卷或覆盖业务库。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 计划预锁、滚动训练/验证、标签边界与训练期标准化 | 本机已验证 | Python 10 项专项；合成夹具证明未来篡改不影响训练/标准化，缺一根保持等待 |
| Java 持久化、版本重开、单项停用、全局保留期占用与查看日志 | 本机已验证 | 9 项服务/摘要测试 + H2 重开/重复/拒绝/失败消耗/停用/功能开关 |
| Java 鉴权与同源页面 | 本机已验证 | 3 项授权测试；类型检查、28 项专项与 513 项完整前端测试、生产构建通过 |
| 发布候选包与回退材料 | 构建阻塞候选 | 包/样例/迁移/手册/脚本/证据/校验和完成；因无关源码阻断未含本项后端 JAR，不能标可部署 |
| 完整后端 Maven 包、镜像、隔离部署/回退、浏览器实测 | 未核验 | 当前工作区被并行源码编译错误阻断；Docker daemon 不可达，未构建或归档镜像，未做隔离 `apply/verify/rollback` 和端到端浏览器运行 |
| 真实数据与正式保留集 | 未核验 | 本轮只用合成夹具，正式保留集未打开；真实 MySQL 重启、公开行情真实任务及独立环境复验须补齐后才能标可部署 |

复验顺序：先由并行任务修复当前 `QuantResearchJobService` / `QuantStrategyLifecycleService` 的编译错误，再运行 `mvn -B -ntp -o -f backend/pom.xml "-Dtest=QuantOutOfSampleServiceTest,QuantOutOfSampleAuthorizationTest,QuantOutOfSampleSupportTest" test` 与完整 `package`，重新执行本项打包脚本覆盖旧候选包；随后在具备真实 Docker 的独立项目按 `RUNBOOK.md` 完成 `check → plan → apply → verify → rollback → 再 apply → verify`，全程保持 `OOS_ENABLED=false` 起步且不触碰正式保留集。因包内当前缺本项后端 JAR，现有候选包不能直接部署。

## 2026-12-18 · 27 · 策略竞争

### 范围与边界

- 只实施 `27`；复用 `quant/candidate_workbench.compare`、`round2_12` 的竞争淘汰语义、20B/20C 的 `quant_research_job` 任务登记与操作员鉴权，以及 `QuantResearchView` 已有的候选策略页。
- 本机只使用独立测试副本、H2 MySQL 模式、Mockito 与本地假引擎；未访问服务器、真实凭证、业务库或 OKX 私有接口，未部署、重启现有服务、下单、撤单、平仓、调杠杆或启用策略；未提交或推送 Git。
- 保留原 `quant:8091`、`/live/*`、OKX 模拟盘/实盘与旧影子账户删除结果；Python 研究端不持有交易凭证，执行权仍留在 Java。

### 实现

- 新增纯标准库决策层 `quant/strategy_competition.py`：统一资金、数据、交易时点、风险约束与成本口径；每个候选独立本金 `merged=false`；只按验证期排名，输入包含最终保留期 K 线时拒绝；双倍成本、最大回撤、样本量、基准增量、数据完整性、并列稳定排序与全淘汰均显式输出。
- `quant/server.py` 新增本地 `/competition` 路由并复用共享计算信号量；错误携带 `errorCode`。原 `/candidates`、`/live/*` 与 `quant:8091` 保持不变。
- 新增 `QuantStrategyCompetitionService/Controller/Properties/Configuration`：操作员鉴权；将任务号、输入/请求/提交摘要、算法与策略版本、冻结输入、结果和失败原因写入既有 `quant_research_job` / `quant_research_job_event`；按账户隔离列表、详情与重开；`STRATEGY_COMPETITION` 通过 `quant_research_type_setting` 独立停用/恢复；提交时以单并发领取并同步计算，失败仍保存任务与原因。
- 引用 23–26 已登记结果按类型和当前账户核验：回测/融合读 `quant_research_job`，因子挖掘读 `quant_factor_task`（需 `COMPLETED`），样本外验证读 `quant_oos_task/quant_oos_version` 最新有效结果；缺失、未成功、跨账户、未核验摘要或未知类型均失败关闭，不臆造任务号。
- 新增 `frontend/src/utils/strategyCompetition.ts` 与 `StrategyCompetitionPanel.vue`，并接入 `QuantCandidatesView.vue`：展示任务号、输入摘要、版本、验证净表现、双倍成本、最大回撤、样本量、基准增量、淘汰理由、完整性与任务列表；支持按任务号重开和单项启用/停用；不提供策略启动或下单入口。
- 新增 `release/v12-27/`：`compose.release.yaml`、`config.example.env`、`manifest.example.json`、`RUNBOOK.md`、fail-closed `release.sh`；复用既有 `V12_23__quant_research_job.sql` 作为前置迁移，本项不新增表。

### 验证命令与实际结果

```text
# Python：隔离临时依赖目录，未修改仓库环境或业务环境
$env:PYTHONPATH="$env:TEMP\coinscope_pydeps;quant;quant\tests;integrations\vnpy-cta\runtime"
py -m unittest discover -s quant/tests -p "test_strategy_competition.py" -v
Ran 16 tests ... OK

py -m unittest discover -s quant/tests -p "test_candidate_workbench.py" -v
Ran 3 tests ... OK

py -m unittest discover -s quant/tests -p "test_competition_http.py" -v
Ran 4 tests ... OK

# 前端
cd frontend
npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

node --test tests/item27.test.mjs
tests 9, pass 9, fail 0

npm.cmd test
tests 513, pass 513, fail 0, skipped 0

npm.cmd run build
Vite build success

# 后端：因并发会话中的无关文件未完成，在 %TEMP%\coinscope27-verify-e 隔离副本
# 排除并发会话中当时未完成的 PriceBehavior 与 23 号研究任务文件/测试后运行
mvn -B -ntp -o -f %TEMP%\coinscope27-verify-e\backend\pom.xml \
  "-Dtest=QuantStrategyCompetitionServiceTest,QuantStrategyCompetitionControllerTest" test
Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

- 逐项覆盖：候选顺序打乱后可复算；完全并列共享排名并按候选编号稳定排序；全亏；样本不足；单边行情未超基准；成本加倍转淘汰；混合原因全部淘汰；保留期泄漏拒绝；验证期范围不匹配拒绝；未核验/未知引用拒绝；失败候选保留原因；基准缺失/失败拒绝；相同输入二次运行逐字段一致。
- 跨语言契约：用真实 `compare` 生成 `output/v12-27-contract.json`，再由前端 `parseCompetitionResult` 严格解析通过（`STRATEGY_COMPETITION`、`COMPLETE`、冠军与排名一致），确认 Python 输出与 Vue 展示契约一致。
- 既有 HTTP 回归：`test_robustness_http.py` 4 项通过，确认新增 `/competition` 路由未破坏原 `/robustness`、连接上限与 `/live` 隔离；日志 `output/v12-27-python-existing-http.log`。
- 保护断言：`capital.merged=false`、`scope=PER_CANDIDATE_INDEPENDENT`、`selection.holdoutUsedForSelection=false`、`paperFillsConfirmedByExchange=false`、`strategyStarted=false`、`ordersSubmitted=0`；通过时只写 `CANDIDATE_ONLY`，不调用交易或会话接口。
- 后端专项还覆盖：任务持久化与重开、相同幂等键不重复计算、不同输入冲突、失败持久化、账户隔离、全局开关与单项停用互不绕过、四类引用核验与缺失引用拒绝。
- 本机日志：`output/v12-27-python-decision.log`、`output/v12-27-python-integration.log`、`output/v12-27-python-http.log`、`output/v12-27-backend-targeted.log`、`output/v12-27-frontend-test.log`、`output/v12-27-typecheck.log`、`output/v12-27-build.log`、`output/v12-27-item27.log`。

### 发布候选与阻塞

- 模板路径：`release/v12-27/`；`manifest.example.json` 保持 `status=CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false`，不含镜像摘要或真实凭证。
- `release.sh` 的 shell 语法检查通过；`manifest.example.json` JSON 校验通过。未执行 `check/apply/verify/rollback` 的 Docker 演练，因为本机 Docker daemon 不可达且没有隔离环境、镜像与 Cookie 证据。
- 完整仓库 `mvn -DskipTests compile` 被其他并发会话尚未完成的无关源码（`QuantResearchJobService`、`QuantStrategyLifecycleService` 等）阻断；隔离后端副本仅在排除这些无关文件后完成全量主源码编译与 13 项专项测试，未生成完整后端 JAR。

### 修改文件

- Python：`quant/strategy_competition.py`、`quant/server.py`、`quant/tests/test_strategy_competition.py`、`quant/tests/test_competition_http.py`、`quant/tests/test_candidate_workbench.py`。
- Java：`backend/src/main/java/com/stockvision/quant/QuantStrategyCompetition{Properties,Configuration,Service,Controller}.java`、`QuantServiceClient.java`、`backend/src/main/java/com/stockvision/auth/AuthSecurityConfiguration.java`、`backend/src/main/resources/application.yml`、`backend/src/test/java/com/stockvision/quant/QuantStrategyCompetition{Service,Controller}Test.java`。
- 前端：`frontend/src/utils/strategyCompetition.ts`、`frontend/src/components/StrategyCompetitionPanel.vue`、`frontend/src/views/QuantCandidatesView.vue`、`frontend/tsconfig.json`、`frontend/tests/item27.test.mjs`。
- 发布：`release/v12-27/{compose.release.yaml,config.example.env,manifest.example.json,RUNBOOK.md,release.sh}`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 统一口径计算、验证期选拔、成本压力、全淘汰与可复算 | 本机已验证 | Python 16 项决策 + 3 项真实 `compare` 集成 + 4 项本地 HTTP；无真实交易所成交 |
| 任务登记、输入摘要/版本/结果/失败绑定、重开、单项停用与引用核验 | 本机已验证 | Java 13 项定向（H2 + Mockito），含服务实例重建后按任务号重开；任务写入既有 23 登记表；无真实 MySQL 进程重启续存 |
| 页面展示与旧页面兼容 | 本机已验证 | 前端 513 项全量、typecheck、生产构建；无浏览器截图/交互证据 |
| 发布模板、配置样例、验证与回退步骤 | 本机已生成，不可标可部署 | `release/v12-27/`、语法/JSON 校验；无 Docker 镜像、隔离部署/回退/再升级证据 |
| 真实 MySQL、服务器、23–26 真实任务引用与浏览器 | 未核验 | 未访问真实数据库、服务器、凭证或 OKX；仅用本地伪造任务行验证四类引用 |
| 完整后端构建 | 被无关并发源码阻断 | 本次改动在隔离后端副本中随主源码编译并通过专项；完整仓库编译与 JAR 未完成 |

状态：**第 27 项本机实现、逐项自动化验证、前端全量测试/构建与发布模板完成；因 Docker/隔离部署、真实 MySQL 重启与浏览器证据缺失，以及完整仓库被无关并发源码阻断，当前仅可标“本机已验证/候选模板”，不可标为“可部署”。** 下一编号仅交接 `28 · 策略生命周期`，本轮到此停止。

## 2026-12-18 · 25 · 多因子融合

### 范围与边界

- 只实施 `25`，未开始 `26`。保留原 `quant:8091`、`/health`、`/live/*`、旧 `/api/quant/fusion` 与旧 `fusion_worker.py` 数据路径，不启动任何旧融合 Worker。
- 本机验证只使用临时目录、H2 MySQL 模式、Mockito 替身、本地 HTTP 与前端构建；未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未部署、交易、撤单、平仓、调杠杆或启用策略；未提交或推送 Git。
- 前置核对时，工作区并行出现 `quant/research_v12`、20C `quant_research_job*` 表/仓储与 24 `QuantFactorTask*`；本项复用 `quant_research_job`、`quant_research_job_event`、`quant_research_type_setting` 持久化任务，复用 `factor_scan.FACTOR_REGISTRY` 锁定因子定义。20B 内部 Python 任务 API 当时仍在并行变化，因此本项同步执行路径不冒充已完成 20B 强耦合，相关复验列在缺口。

### 实现

- `quant/factor_scan.py` 增加 `FACTOR_REGISTRY`（momentum / deviation / volatility，版本 1，20 根回看，公式文本），原有扫描与 24 搜索保持兼容。
- 新增 `quant/multifactor_fusion.py`：从 24 的固定注册表与 70% 切分读取冻结 OHLC；训练样本非重叠且退出时点不晚于验证起点；只用训练样本估计秩 IC、方向、相关矩阵与权重；按 `|ρ| >= 0.9` 合并相关簇，簇强度取簇内最大 `|IC|`，簇权重归一后等分到成员，完全重复因子只占一个簇权重；无训练信号时明确记录等权回退。
- 固定条件：单边成本 10 bps、总敞口 1.0、多空各 0.5、单品种上限 0.5；信号在收盘，下一根开盘入场，持有 `horizon` 根后在开盘退出；不含资金费并在结果中标记 `fundingIncluded=false`；缺失不插值，相关样本不足不出相关，弃选和并列均有原因/稳定规则。
- 保存单因子、融合、逐一移除因子均重新在训练期估权，以及每组同方向同敞口基准。基准按每期实际 `signed` 与 `gross` 持有等权市场篮子，按 `signed × marketReturn − gross × (2 + marketReturn) × costRate` 计，多空两边均付成本；每组逐期保存方向、权重、多空/总/净敞口、基准敞口、成本、信号/入场/退出时点及基准增量。
- `quant/fusion_experiment.py` 将旧重依赖改为函数内延迟导入，`run_experiment` 按 `experimentType` 分派到无重依赖融合实现；旧 vn.py/VectorBT/Nautilus/Qlib 路径保持原入口但未被本项调用。`quant/server.py` 新增只读 `POST /factors/fusion` 与独立 `FUSION_BUSY=1` 闸门，不触碰 `LIVE`。
- Java 新增 `QuantFusionExperiment{Properties,Configuration,Repository,Service,Controller}.java`：复用 20C 的 `quant_research_job*` 表；任务号、请求摘要、冻结输入摘要、注册表摘要、算法/策略版本、结果、失败代码/原因和事件均持久化；幂等键同键异参冲突；服务重启后过期 `RUNNING` 记为 `TASK_INTERRUPTED`；普通账号按会话账户隔离，访客/未登录被拒，POST/PUT 受 CSRF 保护；设置写 `quant_research_type_setting` 实现单项停用，停用不隐藏历史结果。
- Java 在调用 Python 前冻结 OHLC、`closedThrough` 和 24 因子来源摘要，校验返回的 `experimentType`、算法版本、输入摘要、注册表、单因子/融合/留一/基准分组和可比条件后才落库；不发送任何账户、凭证或交易指令。
- 前端把旧展示保留为 `LegacyFusionExperiment.vue`，新增 `FusionExperiment.vue` 与 `utils/fusionExperiment.js`，在 `QuantResearchView.vue` 的“多因子融合”页展示任务号、输入/请求/注册表/实验摘要、失败原因、训练/验证与固定条件、因子 IC/权重/簇/缺失/负增量、相关矩阵、分组基准、逐期方向/敞口/成本/时点和单因子/融合/移除结果；支持 URL `fusionTask` 重开、同一幂等键重试、停用/恢复和旧报告入口。
- 发布：新增 `scripts/v12-25-release/{compose.release.yaml,config.example.env,RUNBOOK.md,release.sh}` 与 `scripts/package-v12-25.mjs`；脚本包含三服务镜像校验、隔离 apply/verify/rollback、旧 `/live/*` 重启风险提示和禁止 `down -v` 约束。

### 逐项验证与手算口径

```text
$env:PYTHONPATH='E:\javaproject\real-time-quotes\quant'
py -m unittest -v quant.tests.test_multifactor_fusion quant.tests.test_factor_scan.FactorScanTest
Ran 12 tests
OK

py -m unittest -v quant.tests.test_multifactor_fusion quant.tests.test_factor_scan quant.tests.test_fusion
Ran 43 tests
OK (skipped=12；旧融合重依赖用例因本机未安装 vnpy/VectorBT/Nautilus/Qlib 跳过)
```

- 专项 8 项覆盖：完全重复因子的相关矩阵为 `[[1,1],[1,1]]`、落入一个簇、簇权重 1、成员各 0.5、融合结果等于单因子；训练 IC=1 但验证反转样本保留负移除增量；恒定因子权重 0、移除增量为 0；修改验证开盘后输入/实验摘要改变而训练权重、方向、相关矩阵不变；缺失因子计数且不插值；逐组用手算公式复算 LOO 差值、策略成本/净收益、基准净收益与增量；固定条件不可覆盖；真实 HTTP 路由在 `FUSION_BUSY` 下 429 且不调用 `LIVE`。
- `fusion_experiment.py` 的 `run_experiment` 分派在隐藏 `fusion_worker` 模块时仍可运行；同一输入重跑逐字段一致；无旧 Worker 启动路径。
- Java 隔离副本定向测试（为当时并行未完成的无关文件做临时兼容修补，未改主仓无关文件）：

```text
mvn -B -ntp -o -f %TEMP%\coinscope25-verify-0cd3bda2beb84346acdc0546abd98c10\backend\pom.xml \
  "-Dtest=QuantFusionExperimentServiceTest,QuantFusionExperimentControllerTest" test
Tests run: 11, Failures: 0, Errors: 0, Skipped: 0

mvn ... -Dtest=AuthIntegrationTest#fusionRequiresRegularAccountCsrfAndUsesSessionOwner test
Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
```

- Java 专项覆盖：4 个实现/控制器类与 H2 持久化任务；任务重启后按 ID 重开结果一致；同幂等键不重算、异参 409；历史窗口缺失时失败原因和事件落库；停用阻止新任务但历史仍可读；账户 A/B 隔离；过期租约恢复为失败；未登录/访客/无 CSRF 被拒，普通账号提交主体取会话账号；GET/PUT/详情全部 `no-store`。
- 前端：

```text
npm.cmd run typecheck  -> exit 0
npm.cmd test           -> tests 513, pass 513, fail 0, skipped 0
npm.cmd run build      -> Vite 7.3.8 build success；包含 FusionExperiment chunk
```

- 前端专项 5 项覆盖：报告严格解析、重复/负增量/零增量/基准敞口/缺失字段、任务列表/设置/详情重开与 URL 查询、幂等键与格式、旧报告入口仍挂载且新页接入 `QuantResearchView`。

### 完整后端与发布候选

- 主仓 `mvn -B -ntp -o -f backend/pom.xml -DskipTests compile` 在本次交付时仍被并行未完成的 `backend/src/main/java/com/stockvision/quant/QuantResearchJobService.java` 两处 checked `JsonProcessingException` 阻断；`output/v12-25-current-repo-compile-blocker.log` 保存原始输出。隔离副本曾同时对当时尚未修复的 `PriceBehaviorResearchService.java` 与 `QuantResearchJobService.java` 做临时兼容修补，只用于验证本项，不修改主仓无关文件。
- 隔离副本完整测试运行 `Tests run: 1017, Failures: 13, Errors: 7, Skipped: 2`，失败集中在并行 AI、20C、24、26、27 相关用例（见 `output/v12-25-backend-package.log`）；本项 12 项均通过。禁止把该全量结果标为通过。
- 候选包：`output/releases/v12-25-multifactor-fusion-20261218/`。由于主仓后端未生成可信 JAR，按 `SOURCE_ONLY_BLOCKED=1` 打包为“源码候选、不得部署”：1017 个文件、13,956,516 字节，无 `artifacts/backend` JAR；`manifest.json` 状态 `SOURCE_ONLY_BLOCKED_NOT_DEPLOYABLE`，`verification.deployable=false`。
- `manifest.json` SHA-256 `c1f6c74c7a3a42889128612e4a36152bfbf35ba0a739f29558d7a4cf783f9791`；`SHA256SUMS` SHA-256 `33782fe6bfb87aada9718165c84f4947c038dccf169db1915d09c03a0c7c0c54`；构建输入摘要 `36db224d4059ed5e203ad54f376c2e8a89a910a82bd6413a251a1d2b33d9e7ab`。包内校验和逐项复核通过，未包含真实 `.env`、凭证、状态库或业务数据；`release.sh plan` 通过，`check` 因 Docker daemon 不可达按预期失败。
- 发布模板、配置样例和回退步骤已补齐，但没有目标镜像摘要、隔离 `apply/verify/rollback/再 apply`、真实 MySQL 重启续存或真实 `/live/*` 回归证据；因此不可标为“可部署”。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 训练锁权、相关簇去重、固定成本/风险、单因子/融合/逐一移除/同向同敞口基准 | 本机已验证 | Python 12 项；重复/负贡献/无增量/缺失/验证变更不调权；手算基准与 LOO 差值；固定条件无资金费 |
| 任务号、输入摘要、版本、结果、失败、重开、停用、账户隔离与 CSRF | 本机已验证（隔离 Java 副本） | H2 + Mockito 11 项与真实 AuthIntegration 1 项；无真实 MySQL 重启续存 |
| Vue 页面、旧报告兼容、类型检查/生产构建 | 本机已验证 | 513 项前端单测、typecheck、Vite 构建；无桌面/手机浏览器截图与交互证据 |
| 发布模板与源码候补包 | 已生成，不可部署 | `scripts/v12-25-release/`、候选包、校验和、`plan/check`；缺 Docker 镜像、隔离部署/回退和真实 `/live/*` 回归 |
| 完整主仓后端构建 | 被无关并行源码阻断 | `QuantResearchJobService` 两处 checked 异常；目标 JAR/镜像未生成，需修复后重建候选包 |
| 20B 内部任务 API 强耦合 | 未接 | 当前复用 20C `quant_research_job` 登记并同步完成，不启动第二个 Worker；20B 稳定后按任务类型复验 |

状态：**第 25 项本机算法、Java 持久化/授权、前端页面、逐项自动化验证与发布模板完成；当前主仓后端被并行项 `QuantResearchJobService` 编译错误阻断，候选包仅为源码阻塞候选（无 JAR），且缺 Docker/隔离部署、真实 MySQL 重启、浏览器和 20B API 证据，当前不可标为“可部署”。** 下一编号仅交接 `26 · 样本外验证`，本轮到此停止。

## 2026-12-18 · 30 · AI 服务

### 范围与边界

- 只实施 `30`，未开始 `31`，未改写历史记录；保留工作区中其他并行任务与用户原有改动。
- 仅本机源码、H2/loopback 替身、本地生产静态服务器与 Chrome 验证。未访问服务器、业务数据库、真实模型凭证或模型供应商；未调用付费服务、OKX 私有接口或交易执行接口，未部署、重启现有服务、下单、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。
- 保留原 `quant:8091`、`/live/*`、模拟盘/实盘边界与规则风控代码；Python 仍不持有交易所凭证，模型密钥仍只在独立月度服务的受保护状态中，Java/页面/审计只取得公开连接信息。

### 实现

- Java 新增唯一预算与审计控制面：`quant_ai_budget` 和 `quant_ai_call_audit`（运行期 schema 与 `V12_30__quant_ai_gateway.sql`），以数据库事务和月度预算行锁完成原子预留；默认月预算 `0`，单次预留上限默认 `$0.25`，预算不足或关闭时不发模型请求。
- `AiGatewayService` 在请求前生成 `requestId` 与幂等键，记录脱敏输入摘要/片段、动作、操作人、连接、模型、状态、预留、结算、用量、费用、缓存/降级和结果片段；支持相同幂等键回放、冲突拒绝、按输入与连接修订生成缓存键、失败可查询，以及无预算释放/超时和断连费用未知保守占用。
- `AiInputRedactor` 在 Java 服务端递归脱敏 `apiKey`、令牌、密码、账户标识、邮箱、手机号、Bearer/常见密钥样式并限制预览长度；原始密钥与未脱敏输入不写入审计，页面只显示脱敏预览与结果片段。
- `AiWorkerClient` 保留现有 Python 三种协议与 SSRF/重定向保护，同时设置 Java 外层超时、读取标准 usage/供应商请求号、映射额度不足/认证/超时/断开/传输未知等稳定错误；超时或结果未知不自动重试。
- 新增 `/api/system/llm/redact-preview`、`/api/system/llm/requests`、`/api/system/llm/requests/{requestId}` 与 `/api/system/llm/internal/complete`；内部接口要求服务间令牌（默认空，未配置则 fail-closed）并加入 CSRF 边界。仅操作员可调用公开 AI 配置、测试、分析与审计接口。
- Python `llm_gateway` 返回标准化 usage、供应商请求号与错误码，支持直接连接总截止时间读取；连接配置支持可选的输入/输出单价（默认空即费用未知），公开状态不回传密钥。`btc-monthly-review` 的所有付费入口与后台月度 AI 审阅均改为经 Java 内部预算网关，HTTP 模型列表/测试/分析/通用完成入口要求服务间令牌；连接配置仍只经 Java 操作员鉴权代理，后台缓存键包含脱敏/提示版本及连接修订。
- 前端 AI 服务页新增预算状态、脱敏预览、显式幂等键、请求标识、用量、费用状态、缓存/降级/回放标识、按请求号查询与审计列表；跨模块分析与融合解读保留请求标识并链接审计。预算为零时页面明确显示付费关闭，失败仍回显后端请求标识与稳定代码。
- 配置样例、双项目 Compose 覆盖、fail-closed `release.sh`、RUNBOOK、迁移、验证与回退步骤位于 `release/v12-30/`；候选包由 `scripts/package-v12-30.mjs` 生成。未使用或修改真实 `.env`、凭证、状态卷或业务数据。

### 逐项验证命令与实际结果

```text
PYTHONPATH=quant py -3.12 -B -m unittest discover -s quant/tests -p test_llm_gateway.py -v
Ran 11 tests, OK

PYTHONPATH=quant py -3.12 -B -m unittest discover -s quant/tests -p test_btc_monthly_review.py -v
Ran 3 tests, OK

npm.cmd run typecheck
exit 0

node --test tests/aiAudit.test.mjs tests/aiSnapshot.test.mjs
tests 16, pass 16, fail 0

npm.cmd test
tests 520, pass 520, fail 0

npm.cmd run build
Vite 7.3.8 build success

PLAYWRIGHT_EXECUTABLE_PATH=... chrome.exe npm.cmd run test:ai-browser
V12 task 30 AI service browser checks passed (1440x940, 390x940, 0 errors)

mvn -B -ntp -o -f backend/pom.xml -DskipTests compile
BUILD SUCCESS

mvn -B -ntp -o -f backend/pom.xml -Dmaven.test.skip=true package
BUILD SUCCESS（仓库工作树）

mvn -B -ntp -o -f <frozen-build-context>/backend/pom.xml -Dmaven.test.skip=true package
BUILD SUCCESS；冻结构建上下文 JAR 63,979,759 字节

mvn -B -ntp -o -f backend/pom.xml package
失败于 testCompile（并行测试源码 8 处错误、4 个测试文件，非本项测试）

冻结 build-context/frontend：npm ci、typecheck、Vite build
added 120 packages, 0 vulnerabilities；typecheck exit 0；881 modules transformed

隔离快照 Maven：AiInputRedactorTest,AiGatewayServiceTest,AiConnectionsControllerTest
Tests run: 14, Failures: 0, Errors: 0

隔离快照 Maven：上述 3 类 + AuthIntegrationTest + QuantSafetyServiceTest
Tests run: 57, Failures: 0, Errors: 0
  AuthIntegrationTest 32；QuantSafetyServiceTest 11；AI 专项 14
```

- AI 专项使用 H2 MySQL 模式和 loopback 工作器/供应商替身，覆盖成功与脱敏、零预算拒绝、剩余预算不足、并发超预算只放行一笔、相同幂等键重复调用只产生一次替身调用与结算、同键不同输入冲突、响应超时保留未知费用且回放不重试、缺失 usage 费用未知、供应商额度 429、连接配置读取前服务断开仍生成可查询审计、传输中断可追溯、过期缓存显式降级、服务间令牌拒绝/通过。
- 浏览器证据：`output/playwright/v12-30-ai/results.json` 与 `ai-service-1440.png`、`ai-service-390.png`；覆盖零预算提示、脱敏预览、相同幂等键回放、请求号查询、预算关闭后的 429/请求号/审计失败记录、无横向溢出；本地 API 断言无外网请求、页面文本无测试邮箱/密钥。
- 前端冻结目录仅用于 `npm ci/typecheck/build` 与产物重建；在其临时路径直接跑单测时有 3 项既有用例因缺少 `../backend`、`../output` 固定夹具路径失败。完整仓库根运行全量 520 项全部通过，AI 16 项定向测试全部通过；未把临时路径缺夹具误记为产品失败。
- 安全边界：`AuthIntegrationTest` 覆盖访客/非操作员禁止访问 AI 配置、测试、分析及模型列表，操作员请求带服务令牌到本地替身；`QuantSafetyServiceTest` 在独立 H2/替身中 11 项通过，证明规则风控不依赖 AI 服务在线。
- 主仓 `mvn -B -ntp -o -f backend/pom.xml -DskipTests compile` 已成功；发布包内 JAR 从冻结 `build-context/backend` 以 `-Dmaven.test.skip=true package` 重建，保证产物与输入上下文对应。完整 `mvn package` 仍被并行测试源码阻断于 `testCompile`（`QuantLiveExecutionMySqlModeTest`、`QuantResearchBacktestRequestTest`、`QuantResearchJobServiceTest`、`QuantTradingServiceTest` 共 8 处错误，均非本项测试）。隔离快照仅临时排除无关的 `PriceBehaviorResearchService`、`PriceBehaviorResearchController`、`QuantResearchJobService`、`QuantResearchBacktestConfiguration`、`QuantResearchBacktestController`、`QuantResearchBacktestWorker` 以运行本项与权限/风控回归；未修改主仓这些并行文件。原始输出见 `output/v12-30-backend-compile.log`、`output/v12-30-backend-package.log` 与 `output/v12-30-backend-full-test-compile.log`。
- Docker daemon 当前不可达（`npipe:////./pipe/dockerDesktopLinuxEngine` 不存在），未构建任何镜像、未执行隔离 `apply/verify/rollback` 或真实 MySQL 迁移。`release.sh plan` 通过；`release.sh check` 在校验包文件后按预期于 Docker 不可达处失败（`output/v12-30-release-check.log`）。

### 发布候选与缺口

- 最终候选路径：`output/releases/v12-30-ai-gateway-20261218-release/`（此前 `-final` 目录已被本目录替代，不作为交付）；文件 `864` 个，共 `75,879,580` 字节；`SHA256SUMS` 逐项校验通过；未包含真实凭证、`.env`、状态库或业务数据。
- `manifest.json` SHA-256 `c3a2b59af3dc591b3db59ba6761dc057794b53cde1e2178ab6c7bb2e63b34b95`；`SHA256SUMS` SHA-256 `65652c70e98a8571b288a613ad987dfb0dbb66fc1e37a8055ed0091d656b536d`；构建输入摘要 `ff153ce802c3b13762b9b0514220e0300629f5518c408c702053df74c1796f`。
- 包内后端 JAR `artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar` 为 `63,979,759` 字节、SHA-256 `67d701f3abd3df353a730149e2e81f0c678feb42ac0f7a8f3f7e104b82848ffc`；前端 `dist` 与 JAR 均从冻结 build-context 重建，本项与隔离回归测试另行通过，但完整后端测试编译仍受并行测试阻断。
- 状态 `CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false`；三类目标镜像的 `imageId/digest` 均为空，隔离部署与回退均未执行。因此不得标为“可部署”。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 服务端脱敏、预算预留、审计、用量/费用、缓存、超时与降级 | 本机已验证（本地替身） | Python 14 项、Java AI 专项 14 项全部通过；H2 + loopback 假供应商，无付费实测、真实 usage/账单核对 |
| 并发超预算、重复不重复扣费、失败与未知费用追踪、服务断开、规则风控独立 | 本机已验证 | AI 专项 14、并发锁/幂等/超时/429/读取配置前断连/缓存降级通过；隔离 `AuthIntegrationTest` 32 与 `QuantSafetyServiceTest` 11 通过 |
| 页面预算、脱敏预览、请求号与审计查询、失败回显 | 本机已验证 | typecheck、16 项定向单测、520 项全量单测、冻结上下文 Vite 构建、1440/390 浏览器场景通过；仅本地替身与 Chrome |
| 发布模板、迁移、配置、候选包与回退说明 | 已生成，不可部署 | `release/v12-30/`、候选包、`plan`、校验和；`check` 因 Docker 不可达/无隔离证据失败；缺镜像摘要、真实 MySQL 迁移、隔离部署/回退 |
| 完整主仓后端构建 | 主代码与跳过测试打包通过；全量测试编译受阻 | 主代码 compile、冻结上下文 `-Dmaven.test.skip=true package` 与 JAR 入包成功；`mvn package` 被 4 个并行测试文件 8 处编译错误阻断，需修复后重跑全量测试与镜像构建 |
| 真实模型供应商与生产环境 | 未核验 | 未读取真实密钥、未发送真实模型请求、未产生付费记录；需另行授权后只做明确范围的供应商实测，并核对真实账单 |

状态：**第 30 项 Java 控制面、Python 网关/月度路径、前端页面、逐项替身验证、隔离权限/风控回归、跳过测试打包与含后端 JAR 的候选发布包已完成；完整测试编译仍被并行测试源码阻断，缺少目标镜像摘要、Docker 隔离部署与回退证据，且真实模型付费调用未验，当前不可标为“可部署”。** 下一编号仅交接 `31 · AI 自主研究`，本轮到此停止。

## 2026-12-18 · 31 · AI 自主研究

### 范围与边界

- 只实施 `31`，下一编号 `32` 仅交接；未改写本日志历史，未提交或推送 Git，保留工作区中并行会话的 17–30 项改动。
- 仅在本机隔离 H2 MySQL 模式、loopback HTTP 与替身研究作业上验证；未访问或部署服务器，未读取/修改真实凭证或业务库，未调用交易所私有接口、付费供应商、下单、撤单、平仓、调杠杆或启用策略。
- Java 是唯一调度方；研究侧车只做静态校验，不持有交易凭证。任何结论均为“研究候选 / 淘汰 / 失败”，不含交易、策略启用或风控修改权限。

### 上游核对

- `30` 已落地 `AiGatewayService`、`AiCallLedger` 与 `/api/system/llm/**` 审计/预算路径；31 通过 `AiGatewayProposalPort` 复用其 `analyze` 调用、幂等键、用量/费用和预算拒绝，不直接持有模型供应商密钥。
- `20C` `ResearchJobService` 当前只开放 `MARKET_STATE_4H`（编号 21），没有 23–27 的统一研究作业适配器。31 定义受控作业端口及 HTTP 合同，并用本地替身完成闭环；真实 23–27 适配器仍是发布阻塞，不能把本机替身计作真实研究执行。
- `round3_ops12.validate_proposal`、`deterministic_rule_check` 与 `_real_trade_requested` 被实际 Python 侧车调用；未执行模型输出代码或公式。

### 实现

- 新增 Java 编排与持久化：`AutonomousResearchProperties`、`AutonomousResearchSchema`、`AutonomousResearchStore`、`AutonomousResearchService`、`AutonomousResearchPolicy`、`AutonomousResearchModels`、`AutonomousResearchPorts`、`AutonomousResearchHttpClients`、`AutonomousResearchScheduler`、`AutonomousResearchConfiguration` 与 `AutonomousResearchController`。
- 四张运行表：`quant_ai_research_run`（轮次/摘要/租约/预算结果）、`quant_ai_research_task`（23–27 子任务、父子号、依赖、结构化参数、外部任务号、资源/费用/失败）、`quant_ai_research_event`（轮次内递增序号）和 `quant_ai_research_model_call`（预留/实际费用与用量）。发布 DDL 位于 `release/v12-31/migrations/V12_31__ai_autonomous_research.sql`。
- `AiGatewayProposalPort` 读取 30 的默认连接，提交固定问题与脱敏上下文；若 30 返回预算拒绝，映射为 `BUDGET_BLOCKED`，只有结构化 JSON 才进入校验。补充的 `AutonomousResearchPolicy` 在 Java 侧再次核对字段白名单、哈希、公式字符、权限固定 `false`、指令注入和禁止字段。
- 合格提案固定映射为 23 历史回测 → 24 因子挖掘 → 25 多因子融合 → 26 样本外 → 27 策略竞争；24/25 可返回 `NOT_APPLICABLE`，23/26/27 必须成功。中途失败/淘汰会停止后续；可重试任务保留外部编号并恢复，重启时已提交任务按原编号轮询，提交响应未知时用同一幂等键对账，不盲目新建。
- 运行前按 UTC 日预算与单轮最坏费用预留；预算为零、费用未知、30 拒绝或实际费用超预留均阻断且不创建任务；出现未知费用或预算违规后，当日后续模型调用阻断。
- 新增 `quant/ai_research_validator.py` 与 `quant/test_ai_research_validator.py`：stdlib 回环侧车，Bearer token、64KiB 上限、严格 JSON、只调用 31 上游静态函数，响应不回显敏感文本。新增 `quant/Dockerfile.ai-research-validator`。
- 前端新增 `AiAutonomousResearch.vue`、`aiAutonomousResearch.js` 与 `aiAutonomousResearch31.test.mjs`，仅在操作员 AI 标签显示，保留历史 `RoundThree12` 区域；支持状态、预算、上游配置、轮次、23–27 父子任务、事件、资源/费用、拒绝/淘汰/候选结论，手动触发只发 `{requestId}`，请求超时不自动重放，全部文本通过 Vue 插值转义。
- 新增 `release/v12-31/` 的 Compose 覆盖、配置样例、迁移、清单样例、发布/回退脚本与 RUNBOOK；未放入真实凭证。

### 验证命令与实际结果

```text
# Java 专项（H2 MySQL 模式、Spring MockMvc 权限、loopback 校验客户端、30 适配、迁移）
mvn -B -ntp -Dtest=AutonomousResearchServiceTest,AutonomousResearchAuthorizationTest,AutonomousResearchHttpClientsTest,AiGatewayProposalPortTest,AutonomousResearchMigrationTest test
Tests run: 21, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

# Python 校验侧车与复用核心
py -3.12 -B -m unittest discover -s quant -p "test_ai_research_validator.py" -q
Ran 14 tests in 0.084s — OK
py -3.12 -B -m unittest discover -s quant -p "test_round3_ops12.py" -q
Ran 37 tests in 0.610s — OK

# 前端
node --test tests/aiAutonomousResearch31.test.mjs tests/roundThree12.test.mjs
tests 12, pass 12, fail 0
npm.cmd test
tests 513, pass 513, fail 0
npm.cmd run typecheck
exit 0
npm.cmd run build
Vite 7.3.8 transformed 877 modules; AiAutonomousResearch chunk generated
```

- 无浏览器闭环验证：本地上下文替身 + 30 网关替身 + Python 语义校验替身 + 23–27 研究作业替身，`runOnce()` 不依赖页面即可完成一轮 `CANDIDATE`；详情含提案 hash、父子任务、五步资源/费用、事件和调用审计。注入文本被校验拒绝且不创建任务；`executeTrade`/越权字段被拒绝；预算零/超预算/超预留、未知费用、重复轮次/任务、重启轮询、可重试中断恢复、终止失败停止后续、可选融合 `NOT_APPLICABLE` 均有断言。
- 实际 Python 侧车 loopback 烟测：`/health/live` 200；合法提案 `accepted` 且返回 hash/permissions/allowedTaskTypes；注入提案 `rejected` 且有 issue；输出见 `output/v12-31-evidence/validator-smoke.json`。
- 迁移测试在 H2 MySQL 模式连续执行发布 DDL 两次，四张表存在；后端主代码编译成功，`-Dmaven.test.skip=true package` 生成 63,978,435 字节 JAR（SHA-256 `74a9cba250a5e339bc4deb6b74fb476ad1cd5c8493eae78c985f8f969f6a5f22`）。
- 后端完整 `mvn package` 的测试编译仍被并行任务测试源码阻断：`PriceBehaviorEvaluatorTest`、`QuantResearchBacktestRequestTest`、`QuantResearchJobServiceTest`、`QuantTradingServiceTest` 的既有类型/方法错误；本项未修改这些文件，故未宣称全量后端测试通过。
- 发布候选包：`output/releases/v12-31-ai-autonomous-research-20261218/`，773 个文件、73,377,393 字节；`manifest.json` SHA-256 `878f13c6b303882be1abf5d44bda697ed7ffd001b43644375320d92bac5a0c92`，`SHA256SUMS` SHA-256 `e723faba21444ea2b7aca7a6702f0bb5d161ce97386c525ab8916a479c4b496c`，构建输入摘要 `7124b21d76ad8abcfa301b6d6883a2051bb6b725df9445d4e0d4232a01eb95fe`。`release.sh plan` 通过结构/迁移校验；`check` 因 Docker daemon 不可达明确拒绝，未执行镜像构建、隔离 apply/verify/rollback。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| Java 唯一调度、结构化提案到 23–27 结论 | 本机已验证（替身） | 13 项服务测试覆盖无浏览器闭环、注入/越权、预算、重复、重启、重试和停止；未接真实 23–27 服务 |
| 30 审计/预算复用 | 本机已验证（适配替身） | 3 项适配测试验证请求、费用、用量和预算拒绝映射；真实供应商未调用 |
| Python 校验侧车复用规则 | 本机已验证 | 14 项侧车测试 + 37 项原规则测试 + loopback smoke；无交易凭证、无模型代码执行 |
| 页面与权限 | 本机已验证 | 12 项定向、513 项全量前端测试、typecheck、生产构建；未运行浏览器回归 |
| 持久化与重启 | 本机已验证（H2） | 四表 DDL 幂等、租约/事件/外部编号/恢复测试；真实 MySQL 未演练 |
| 23–27 真实适配器、20C 统一端口 | 阻塞 | 当前 20C 仅提供 `MARKET_STATE_4H`；需部署经授权的 23–27 作业/脱敏上下文适配器后替换替身并复验 |
| 镜像、隔离部署与回退 | 阻塞 | 无 Docker daemon / imageId / digest；候选包 `status=CANDIDATE_NOT_DEPLOYABLE` |
| 真实供应商与服务器 | 未核验 | 未读取真实凭证、未发送真实模型或研究请求；需另行授权验收 |

状态：**第 31 项本机编排、权限、预算、校验、恢复、页面与候选包完成；真实 23–27/20C 适配器、Docker 镜像、隔离部署回退及供应商/服务器运行证据缺失，当前不可标为“可部署”。** 下一编号仅交接 `32 · 自动交易 · OKX 实盘`，本轮到此停止。

## 2026-12-18 · 20B · 独立 Worker、MySQL 任务和断点恢复

### 范围、前置与并行协调

- 只实施 `20B`，未开始 `20C`；保留 `quant:8091`、`/live/*`、Java 交易路由、交易库和旧影子账户现状。未访问服务器、真实凭证、业务数据库、OKX 私有接口或付费服务，未部署、下单、撤单、平仓、调杠杆、启用策略或提交 Git。
- 开始时用户指定的 20A 路径 `quant/research_v12`、`compose.research-v12.yaml`、`quant/Dockerfile.research-v12` 均不存在；仅 `quant/research.py` 存在。此前先定位到该前置缺口，未把缺口当已交付。随后并行会话完成并记录了 20A 落盘，本轮改为在真实 20A API、依赖锁、冻结夹具和镜像/发布结构上增量实现 20B。
- 工作区同时存在多项并行会话改动。20A/后续市场状态会话在 `20B` 期间新增了 `market_state.py` 并调整任务类型、列表过滤、状态统计和输出摘要前缀；本轮保留这些改动，将其纳入 Dockerfile、打包上下文和构建输入，不覆盖并行源码。另修复了并行状态汇总中 MySQL `DATETIME` 天真值与 UTC aware 相减导致的 `TypeError`。

### 实现

- 新增 `quant/research_v12/config.py`、`canonical.py`、`db.py`、`migrate.py`、`repository.py`、`jobs.py`、`worker.py`、`migrations/001`–`007`；扩展 `schemas.py`、`api.py`、`worker.py`、`Dockerfile`、`compose`、环境样例与发布包。
- 独立研究库迁移 `001`–`007`：`research_inputs`、`research_jobs`、`research_events`、`research_results`、`research_checkpoints`、`research_worker_lanes`、`research_workers` 和 `schema_migrations`。迁移账本保存 SHA-256；空库、重复执行、已应用摘要篡改均失败关闭。
- 输入在入队时由 20A `MarketStateRequest` 重新校验并冻结为规范 JSON 与 SHA-256；同一 `(subject, idempotencyKey)` 同参只产生一个任务，异参返回 `409`。带 `schedule` 的任务按 `(market, timeframe, closeAt, algorithmVersion)` 去重，同自然键异输入拒绝。冻结输入、参数、算法版本、触发方式、自然键和摘要写入 `research_jobs`。
- `POST /internal/v1/jobs` 使用内部令牌校验，成功返回 `202 + jobId`；新增列表、状态、按 `after` 读取事件、结果和按主体申请取消接口。API 只校验、入队、查询和记录取消；`health/ready` 在 `RESEARCH_JOBS_DATABASE_REQUIRED=true` 时同时检查依赖锁与迁移版本。
- Worker 与 API 使用同一镜像、不同入口进程。全局 `research_worker_lanes.heavy` 单行 lane 保证重任务并发为 1；Worker 只领取已登记任务，不自行调度。`attempt_no` 在每次领取递增，租约记录 owner/token/expiry/heartbeat；心跳、检查点、失败、取消与成功写入都校验 lane、任务、attempt、token、owner 与数据库当前时间。
- 检查点保存 `input_validated`、`computed` 两阶段及摘要；重启优先复用有效 `computed` 检查点，否则从冻结输入重算。失败进入 `RETRY_WAIT`，达到 `maxAttempts` 或租约耗尽后进入 `FAILED/LEASE_EXHAUSTED`；旧租约的所有迟到写返回 `LEASE_LOST`，不能覆盖新结果。
- 取消分为排队任务立即 `CANCELLED`、运行中任务记录取消申请并由 Worker 在检查点/终态前协作取消；取消与成功的竞争由任务行锁线性化。事件序号从 1 连续递增，进度单调非减；成功/失败/取消的唯一结果行与任务终态、终态事件在同一事务提交。成功输出同时保存规范 JSON 原文，避免 MySQL `JSON` 往返改变浮点文本造成摘要不一致。
- 最小权限样例分离迁移、API、Worker 身份：迁移仅研究 schema DDL；API/Worker 仅有研究表所需 `SELECT/INSERT/UPDATE`，无 `DELETE`、无 DDL、无交易表权限。发布 Compose 不映射宿主端口，保留专用内部网络；隔离覆盖才使用独立 MySQL 侧车、独立卷和 `127.0.0.1` 测试端口。
- 回退门禁固定为 `RESEARCH_INTAKE_ENABLED=false` 与 `RESEARCH_CLAIM_ENABLED=false`；脚本先关闭入队/领取、等待 Worker 排空，再停 Worker/按兼容旧镜像恢复 API，保留研究表、迁移账本、检查点、结果和卷。

### 隔离 MySQL 验证命令与实际结果

临时 MySQL 8.4.13 使用临时数据目录、回环端口 `33306` 和临时独立账号；测试账号随机生成并在用例结束清理。未连接任何现有 MySQL 或业务库。

```text
py -3.14 venv: install quant/research_v12/requirements.txt
quant.tests.test_research_v12             Ran 17 tests — OK
quant.tests.test_research_v12_jobs        Ran 16 tests — OK (53.769s)
  ResearchV12MigrationTests               Ran 2 tests — OK
MySQL isolated server                     MySQL 8.4.13 port=33306
```

20B 16 项覆盖：并发重复入队/同键异参、定时自然键去重、6 线程并发领取仅 1 个 heavy 任务、租约到期恢复并复用 computed 检查点、旧 attempt 心跳/检查点/失败/成功全部拒绝、重试上限无新 job、排队与运行中取消、取消优先于成功、结果/终态原子失败注入、持锁与 20 条积压时 API 查询、真实 Worker 主循环与心跳文件、回退开关保留进度和表、空库/001–004 旧版迁移及摘要篡改、API/Worker 对交易哨兵表/`DELETE`/`CREATE TABLE` 均返回 `1142`。

真实双进程（非容器）演练：

```text
uvicorn research_v12.api:app --host 127.0.0.1 --port 18120
python -m research_v12.worker run
release/v12-20b/verify_job.py --base-url http://127.0.0.1:18120 ...
jobId=89e49ce4-21e7-49a2-b409-9a749d4b1db1 status=SUCCEEDED attemptNo=1 events=5
outputDigest=sha256:7febc4e98f5975ef34d99d4ef414b7ccfda681784d078e7a8988ea3840f6373b
wait_idle.py: heavyLaneActive=false, counts={SUCCEEDED:2}, worker active
```

离开源码目录的最小镜像文件集模拟：

```text
clean-copy.json: outsideRepository=true; live=200; ready=200; schemaVersions=7;
executionMode=research; digestMatchesFixture=true; tradingEnabled=false; marketStatePresent=true
```

Compose 与 Docker：

```text
docker compose ... config: release=0 isolated=0
release.sh plan: exit 0; no host ports, internal network, closed gates
release.sh check: exit 1; BLOCKER: docker daemon is unavailable; candidate remains not deployable
docker build ...: exit 1; Docker daemon pipe unavailable
```

### 发布候选包

- 路径：`output/releases/v12-20b-research-jobs-20261218/`，156 个文件、`1,853,843` 字节；`SHA256SUMS` 覆盖其余 155 个文件，逐项复算全部一致。
- `manifest.json` SHA-256：`4ea9860d5ce7a708c4dd941d0d1351e9dd77d8e13913e677302c175b4b3b9656`；`SHA256SUMS` SHA-256：`a6e6a25e9b1082000ffc8e75213567a9bae22cec3fa6528c18c27e9d2876c588`；构建输入摘要 `1ef2fec5220b44533bf79421a3b865a38f5dc52175d42182d6a4c72728db89a6`。
- 包内含发布/隔离 Compose、配置与最小权限样例、迁移、隔离初始化脚本、验证/排空脚本、Runbook、冻结夹具、20A 与 20B 测试日志、双进程验收和 Docker/Compose 证据；不含真实 `.env`、凭证、业务数据或交易库备份。`manifest.verification.deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 任务 API、冻结输入、主体幂等、自然键去重 | 本机已验证 | 并发提交/异参冲突/定时去重/202+jobId/查询与取消测试 |
| MySQL 迁移、空库与旧基线演练、摘要账本 | 本机已验证 | 临时 MySQL 8.4.13；2 项迁移测试；重复执行无新增，篡改失败 |
| 租约、心跳、检查点、重试、失败上限与旧租约 fencing | 本机已验证 | 16 项 20B 测试；真实 Worker 循环与双进程任务完成 |
| 事件单调、结果与终态原子提交、取消、唯一结果 | 本机已验证 | 注入失败回滚、取消竞争、迟到写 `LEASE_LOST`、结果计数 1 |
| 积压时 API 查询、权限隔离、回退开关保留数据 | 本机已验证 | 20 条积压持锁查询；API/Worker 对交易哨兵表和 DDL/DELETE 返回 1142；回退保留表与检查点 |
| 发布候选包与 Compose | 本机已验证（候选） | 156 文件、SHA 校验、`plan` 通过、`check` 因 Docker 不可达失败；无镜像 ID/digest |
| 真实 Docker 镜像、容器网络、隔离侧车、`apply → verify → rollback → apply` | 阻塞 | Docker daemon 不可达；未构建镜像、未运行容器网络与 MySQL 侧车，不得标为“可部署” |
| 目标服务器、真实 OKX、交易核心共存负载 | 未核验 | 本轮禁止远端部署/真实凭证/交易库与交易操作；仅临时 MySQL 与本地替身 |

状态：**第 20B 项本机实现、16 项行为/并发/迁移/权限测试、真实双进程非容器演练和候选发布包完成；Docker 镜像与容器级隔离部署/回退证据缺失，当前只能记为“本机已验证/候选不可部署”。** 下一编号仅交接 `20C · Spring Boot 鉴权、服务器调度、Vue 任务页`，本轮到此停止。

## 2026-12-18 · 24 · 因子自动挖掘

### 范围与边界

- 只实施 `24`，未开始 `25`；保留原同步 `POST /api/quant/factors/scan`、原 `quant:8091` 和 `/live/*`，未恢复旧影子账户。
- 本机只使用 H2 MySQL 模式、本地替身计算响应、Python 临时回环 HTTP 与本地构建；未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未部署、交易、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。
- 开始时仓库不存在 20B/20C 的通用任务登记与 Worker。实施期间并行会话落地了 `MARKET_STATE_4H` 任务和 BACKTEST `/api/quant/research/jobs`；为不覆盖并行改动，本项复用现有会话、CSRF、操作员鉴权、`QuantResearchView` 与因子页，但使用专用 `/api/quant/research/factor-scan/**`、独立 `quant_factor_*` 表与 Java 调度 Worker。**未接入 20B `research_jobs` 登记，这是本项明确的范围缺口，不能表述为已复用 20B。**

### 实现

- Python 新增白名单 `search()` 与 `POST /factors/search`：仅允许 `momentum/deviation/volatility`、回看 20、方向 `+1/-1`、成本 8 bps、1–4 个市场、300–600 根、观察期 1/3/6 和最多 24 个预注册试验；拒绝任意公式或额外字段。
- 搜索按时间顺序只用已收盘价格，开发段门槛只读开发样本，留出段仅对开发通过者验证一次；返回非重叠/不读留出的 `leakageCheck`。保存全部 `CANDIDATE`、`ELIMINATED`、`FAILED`、`TIMED_OUT`、`BUDGET_EXHAUSTED` 项、来源、市场、预测目标、成本后贡献、失效条件和重复关系。
- 多重筛选通过预注册 `familySize` 与 Bonferroni 校正 `adjustedPValue` 记录；开发/留出门槛把样本不足、方向不符、校正后不显著或成本后贡献不大于 0 的项目明确淘汰。预算同时限制试验数与累计墙钟时间。
- 假设键包含公式版本、回看、方向、成本、市场、周期、观察期、`methodVersion` 和 `searchVersion`；`evaluationKey = SHA256(inputSha256 + "|" + hypothesisKey)`。Java 与 Python 使用同一键格式，跨任务命中完整计分时只复用不再次调用 Python。
- 新增 `quant_factor_task`、`quant_factor_trial`、`quant_factor_evaluation`、`quant_factor_event`、`quant_factor_setting`。任务保存任务号、主体、手工/定时来源、请求/输入摘要、任务级计划摘要、研究版本、进度、尝试号、租约、结果、失败码与原因；所有事件带递增序号。
- 独立单线程 `@Scheduled` Worker 从已收盘时间桶创建并执行 `SYSTEM/SCHEDULE` 任务；同一桶只登记一次。租约过期由新 Worker 增加尝试并恢复，旧 `lease_owner + attempt` 的完成/心跳/试验回写影响 0 行；重复中断达到上限、运行中取消后租约过期均收敛到可查询终态。
- 每批只向 Python 发送仍待办的 `targetInstIds`，恢复时不重新计算已完成市场；在途重复评估不冒充已完成分数。单个试验失败不丢其余结果；泄漏结构字段、方法/搜索版本、输入摘要或预注册覆盖不一致均失败关闭；没有任何有效计分或淘汰结论的任务记为 `FAILED/NO_SCORED_TRIALS`。
- Java 接口支持操作员列表、详情、幂等提交、排队单项停用/恢复、运行中取消和总调度切换；定时开关返回有效/人工/配置三段状态，部署配置关闭时拒绝误记为已启用。`SYSTEM` 任务可由操作员管理但普通账号仍被服务层拒绝。
- 前端 `QuantFactorScan.vue` 保留即时扫描，新增后台提交、按任务号重开、全部试验/候选/失败/预算/重复记录、来源与失效条件、单项停用/恢复/取消及有效调度状态；关闭页面只停止轮询，不取消任务。切换账号会中止读请求并使迟到提交/操作响应失效；非操作员不再请求任务接口。

### 验证命令与实际结果

```text
py -3.12 -B -m unittest tests.test_factor_scan -v
Ran 23 tests ... OK

mvn -B -ntp -o -f backend/pom.xml -Dtest=QuantFactorTaskServiceTest test
Tests run: 14, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

AuthIntegrationTest#factorTasksRequireOperatorCsrfAndUseSessionOwner（隔离副本）
Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

mvn -B -ntp -o -f backend/pom.xml -Dmaven.test.skip=true package
BUILD SUCCESS

cd frontend; node --test tests/item24.test.mjs tests/proxyRouting.test.mjs
tests 20, pass 20, fail 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm.cmd run build
884 modules transformed; build success

H2 MySQL 模式执行 V12_24__quant_factor_task.sql
exit 0（五张表创建成功）

bash release.sh plan
candidate manifest and migration checksum verified
exit 0
```

- `QuantFactorTaskServiceTest` 覆盖：真实定时方法自动登记并完成、同一收盘桶幂等、租约过期恢复与旧 Worker fencing、尝试耗尽、运行中取消恢复、跨任务完整计分复用、在途重复不记分、输入/版本/泄漏失败关闭、预算与超时停止、失败/淘汰/预算/超时项可查、SYSTEM 单项停用、配置关闭拒绝开启、幂等冲突和账号隔离。
- `item24.test.mjs` 覆盖：任务列表/详情严格校验、数字方向兼容、迟到提交作废、不自动重放写请求、关闭/隐藏页面不取消任务、故障保留旧状态、全部失败试验映射、排队停用/恢复、操作员开关和原同步扫描保留。
- 全量验证边界：`npm test` 本次因并行任务 `researchBacktest.test.mjs` 的导出 URL 断言（`/research/jobs` 与 `/research/backtests`）失败，非本项文件；`AuthIntegrationTest` 全类另有两项既有 `QuantLiveController.start` 新增 username 参数断言失败，本项操作员/CSRF/owner 用例单独通过。未修改这些并行文件。

### 发布候选包

- 路径：`output/releases/v12-24-factor-mining-20261218-2/`。
- 文件 `1039` 个，共 `78,146,428` 字节；`SHA256SUMS` 覆盖其余 `1038` 个文件，逐项复算 0 个错误。
- `manifest.json` SHA-256：`2d65f7840aef616d4e0cc432aec060388988cbabcc02ff98193c09f9baba9266`；`SHA256SUMS` SHA-256：`a350627323860d65679aec5df1feb4e145d5d495695e0869fb2f7c486f38b2d3`；构建输入摘要：`5e9d4db68e8227495b4e9d7e19a777f4a02084603889629e4c8ed12e1a7a53dc`。
- 后端 JAR `63,986,861` 字节，SHA-256 `3508dd1efed610d315dcccd9e23340aaf875648983ebefdd291c2ac8b4ce97b6`；前端入口 SHA-256 `e84fed5a17ac52ddd1e3e237080710c8760067b2742e8abde969bd451b1e3a0d`。
- 候选包包含发布 Compose/配置样例/迁移/Runbook/校验脚本、后端/前端/量化构建上下文与产物、23 项 Python、14 项 Java、20 项前端、鉴权单测、迁移和构建日志。`localScheduledMethodTest=true`、`localWorkerLeaseRecoveryTest=true`，但 `scheduledRun=false`、`workerRecovery=false`、`dockerAvailable=false`、`isolatedDeploy=false`、`rollbackRehearsal=false`，因此 `deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 白名单搜索、时间隔离、成本后贡献、多重校正、完整失败试验 | 本机已验证 | 23 项 Python 测试；HTTP 回环桥接与白名单拒绝通过 |
| 持久化任务、自动定时、进度、取消/停用、研究版本 | 本机已验证 | H2 MySQL 模式 14 项；定时方法自行登记并完成；原始同步扫描保留 |
| Worker 租约恢复、旧回写 fencing、跨任务/跨重启不重复计分、在途重复不记分 | 本机已验证（模拟） | Clock/H2 租约与 evaluation 去重测试；未终止真实操作系统进程 |
| 页面关闭后后台继续、任务号重开、全部失败/超时/淘汰可查 | 后端+控制器已验证 | Java 定时与前端隐藏页不取消测试；未做浏览器到真实运行的端到端截图 |
| 操作员/访客/CSRF/账号隔离 | 本机已验证 | 专用 AuthIntegration 用例通过；普通账号和跨账号由安全配置及服务测试拒绝 |
| 20B 通用任务登记复用 | 未完成 | 现有 20B/BACKTEST 路由与表结构不兼容本项试验明细；当前为独立 factor-scan 登记，需后续架构确认或适配 |
| 真实定时收盘、真实 Worker 进程终止恢复、镜像与隔离部署/回退 | 未验证/阻塞 | 无 Docker daemon、无不可变 image ID/digest，未执行 apply/verify/rollback；候选包保持不可部署 |
| 默认锁定 Chromium 浏览器回归、服务器发布 | 未验证 | 本轮未运行浏览器 E2E，也未访问服务器或真实交易环境 |

状态：**第 24 项本机功能、隔离行为测试和候选发布包已完成；20B 登记复用、真实定时/进程恢复、Docker 镜像、隔离部署与回退证据缺失，当前为“本机已验证、候选不可部署”。** 下一编号仅交接 `25 · 多因子融合`，本轮到此停止。

## 2026-12-18 · 21 · 市场状态分析

### 范围、边界与前置

- 只实施 `21`，未开始 `22`，未改写历史记录。保留原 `quant:8091`、`/live/*`、Java 交易执行权、现有服务、业务库、真实凭证和旧影子账户状态；未远端部署、调用交易所私有接口或付费服务，未下单、撤单、平仓、调杠杆或启用策略，未提交或推送 Git。
- 本机验证只使用 `integrations/vnpy-cta/runtime` 隔离 venv、临时 MySQL 8.4.13 实例（新端口/新数据目录/自有 schema，结束时只删除本项 schema）、Mockito/H2/loopback 夹具及本地 Chrome。研究进程不持有交易凭证；Java 是唯一提交与周期触发方。
- 前置核实：20B 已交付独立任务库、迁移 `001`–`007`、任务/结果/事件 API、Worker 与租约恢复；20C 的 Java 研究任务客户端/鉴权/`QuantResearchView` 已落盘但仍只登记 BTC 4H 试点，且 Java/Python 字段、任务类型与摘要格式未完全对齐。本轮在 21 范围内补齐四市场契约与调度；并行任务 23 随后将回测路由独立到 `/api/quant/research/backtests`，本轮保留其改动，不覆盖其文件。

### 实现

- 四市场与边界：`schemas.py` 仅接受 `BTC-USDT-SWAP`、`XAU-USDT-SWAP`、`QQQ-USDT-SWAP`、`SPY-USDT-SWAP` 的 `4H` 输入；`BTC` 保留 `ETH-USDT-SWAP` 配对，其他市场携带 `pairedInstId`/`pairedCandles` 会被拒绝。顶层任务类型为 `MARKET_STATE_4H`，同时兼容旧 BTC 别名 `BTC_4H_MARKET_STATE`（仅 BTC）；核心算法版本保持 `research-v12.20A.1`，任务版本为 `market-state-4h-v1`。
- 状态与证据：新增 `quant/research_v12/market_state.py`，从共享 `run_research` 输出派生 `marketState`，记录状态（`trend`/`range`/`unknown`）、原始状态、指标依据（ADX、±DI、阈值窗口、所选策略、动量、Z-Score、Supertrend、Squeeze、波动率与仓位系数）、有效样本（300 根已收盘 K 线、120 根预热、配对数与配对方式）、数据区间和数据质量；`TRANSITION`/缺失状态只映射为 `unknown`，不会默认成 `trend`。`compute.py` 继续调用旧 `run_research`，逐市场与旧结果字段一致。
- 任务与数据质量：`worker.py` 接受登记的算法版本，在 `research_results.data_quality` 保存市场、周期、收盘时间、状态、有效样本、原始摘要、算法版本与输出摘要；`jobs.py`/`repository.py` 统一旧 BTC 别名并兼容历史输入行；`api.py` 接受两种内部令牌头并返回服务身份头，新增 `idempotencyKey`、`market`、`timeframe`、`from`、`to` 查询过滤与 `queueLength`/`oldestWaitingSeconds`/`workerHeartbeatAt`/`workerState`/`lastSuccessAt` 状态汇总；修复 MySQL 过期比较的 collation 冲突和列表时间参数转换问题。
- Java：`ResearchJobService` 支持四市场输入冻结与白名单参数，`observedAt` 与 `closeAt` 分离，定时自然键固定为 `(market, timeframe, closeAt, version)`；逐市场捕获冻结/查询失败，单个市场失败或停用不阻断其他市场；重启后按同一收盘键找回或复用任务。补齐 Python 任务字段归一化（任务/观察/触发字段、摘要前缀、失败原因、结果信封）、所有权检查（个人任务拒绝跨用户读取/取消，定时市场状态记录可由操作员读取）、结果与数据质量读取、事件序号/状态映射、取消/列表/状态查询和按幂等键找回。
- 单项停用与页面：新增 `ResearchMarkets` 与 `MarketStateSettings`（H2/MySQL 运行时表 `quant_research_market_state_setting`，按市场持久启用/停用，默认启用）；新增 `/api/quant/research/market-state/settings` 与 `.../{market}/{enable|disable}`。`ResearchJobController` 提供四市场设置/状态、市场与时间过滤；`application.yml` 将 `RESEARCH_API_URL`、`RESEARCH_API_TOKEN`、`COINSCOPE_RESEARCH_JOBS_ENABLED`/`COINSCOPE_RESEARCH_SCHEDULE_ENABLED` 等绑定到 `coinscope.research`，保留 `RESEARCH_JOBS_ENABLED` 兼容回退。
- 前端：新增 `types`/`utils/marketState.ts`、`MarketStatePanel.vue` 与专用浏览器检查脚本；`QuantResearchView.vue` 在“市场状态分析”tab 展示四市场设置、按任务号重开、按市场/时间段查询、状态/依据/样本/质量与原始结果，并保留原 `MarketResearchView` 入口及说明。`ResearchJobsPanel.vue` 支持四市场提交与结构化状态摘要；`SystemView.vue` 展示四市场调度状态；`tsconfig.json` 纳入新增 TypeScript 文件。
- 发布：`scripts/v12-21-release/` 提供 Compose 覆盖、配置样例、fail-closed `release.sh`（check/plan/apply/verify/rollback）与 RUNBOOK；`scripts/package-v12-21.mjs` 生成候选包，含后端/前端/研究构建上下文、JAR、前端 dist、证据与校验和。

### 验证命令与实际结果

```text
# Python 四市场/fixture 与 jobs 单元测试（隔离 venv）
python -B -m unittest discover -s quant/tests -p "test_market_state_v12.py" -v
Ran 13 tests — OK

# 20A 与 20B 回归（后者使用本机临时 MySQL 8.4.13）
python -B -m unittest discover -s quant/tests -p "test_research_v12.py" -v
Ran 17 tests — OK
python -B -m unittest discover -s quant/tests -p "test_research_v12_jobs.py" -v
Ran 16 tests — OK (独立临时 MySQL，约 46s)

# 21 专属 MySQL 集成：四市场入队/自然键去重/冲突/过滤/重启交接/辅助缺数/旧结果对照
RESEARCH_TEST_MYSQL_ISOLATED=1 ... python -B -m unittest discover -s quant/tests -p "test_market_state_v12_mysql.py" -v
Ran 1 test — OK

# Java：冻结快照主代码编译 + 隔离测试（共享主树 testCompile 被其他并行任务阻断）
mvn -B -ntp -o -f backend/pom.xml -DskipTests compile
BUILD SUCCESS (含 21 全部 main 源码；并行任务改动期间另行重跑成功)
mvn ... -Dtest=MarketStateSettingsTest,MarketStateResearchJobServiceTest test  (in isolated snapshot)
Tests run: 16, Failures: 0, Errors: 0, Skipped: 0

# 前端
npm.cmd run typecheck            exit 0
node --test tests/marketState.test.mjs tests/researchJobs.test.mjs
tests 19, pass 19, fail 0
npm.cmd test                      tests 530, pass 530, fail 0
npm.cmd run build                 Vite 7.3.8 build success
PLAYWRIGHT_EXECUTABLE_PATH=...chrome.exe node scripts/checkMarketState21.mjs
{"passed":true,"viewports":2}

# 候选包（最终包）
bash release.sh plan  --config ...  exit 0
bash release.sh check --config ...  exit 1; BLOCKER: docker daemon is unavailable
sha256sum -c SHA256SUMS             820/820 OK
```

- 四市场计算：用同一旧 `run_research` 对照 BTC 冻结真实公开输入及 XAU/QQQ/SPY 本地确定性夹具，逐市场核对合约、周期、更新时间、状态、信号、输入摘要、有效样本、质量与旧响应全部字段；QQQ 得到 `range`，BTC/XAU/SPY 的夹具得到 `trend`，`unknown` 专项由 `transition`/缺失状态映射验证，绝不填成 `trend`。非 BTC 的 `stat-arb` 明确为 `unsupported`，不能复用 BTC/ETH 条件。
- 21 MySQL 集成覆盖：四市场同一截止时间各自生成唯一任务；同自然键/同输入重复提交只产生一个任务，跨主体重复仍复用；同自然键异输入返回 `409`；缺根/坏市场返回 `422` 且不阻断其他市场；列表按市场/时间/幂等键过滤；验证服务身份响应头与兼容令牌头；Worker A 处理 2 项后由新 Worker B 接续完成余下任务，重新打开仓储仍可读结果；结果与旧 `run_research` 逐字段一致；辅助订单流/资金费缺失或过期时结果仍保留市场状态并明确降级。
- 并行集成说明：实施中确认 20C 控制器与 23 回测控制器曾同时声明 `/api/quant/research/jobs`，会触发 Spring 重复映射；任务 23 随后将自身路径迁到 `/api/quant/research/backtests`。本轮未保留临时桥接代码，最终 `ResearchJobController` 独占 21/20C 的 `/api/quant/research/jobs` 与 `market-state` 设置路由，避免把未验证的跨任务转发带入交付。
- 计时口径：自动测试统一把 `observedAt` 固定为 `2026-12-18T11:53:17Z`，最后已收盘 4H K 线起点为 `2026-12-18T04:00:00Z`，按收盘边界去重的 `closeAt` 为 `2026-12-18T08:00:00Z`；Java 调度测试以冻结时钟验证边界和 30 秒 grace。该证据不等于真实 4H 收盘周期，未在真实周期等待和验收。
- 页面浏览器证据：`output/playwright/v12-21/results.json` SHA-256 `ea818cfbfaf0684bb3a600e35b73d3b738c90d151c7d517a2db7359cfe364f5c`；桌面 `market-state-desktop.png` SHA-256 `6fd55a387a01c0c1e5ee6d46ff5b7ada2f630c5c7b38ea5138b828ad8c5231f7`、手机 `market-state-mobile.png` SHA-256 `a00c5eb77a819f022fc19fa7cbf64fc1e44b462a9514bfeee22e47e3d61dd731`；2 个视口、0 页面/控制台断言错误（已过滤与本功能无关的公开行情 WS 握手连接消息），覆盖未知不当趋势、范围/理由/样本/质量、工具号 URL 重开、市场+时间查询、单市场停用/启用和提交四市场任务。
- 失败与边界记录：共享主树一次全量 `mvn ... -Dtest=MarketState* test` 在 `junit-jupiter` 测试发现阶段失败（非 21 专项断言，相关并行测试源码仍在变动）；专项测试因此改在冻结快照隔离目录执行并保留日志。`npm test` 早期曾因任务 23 路径迁移中途失败，迁移完成后重跑 530 项全部通过。

### 发布候选包

- 路径：`output/releases/v12-21-market-state-20261218-final/`。文件 `821` 个，共 `74,847,103` 字节；`SHA256SUMS` 覆盖其余 `820` 个文件，逐项复算全部 `OK`。
- `manifest.json` SHA-256：`1f719ee4e64e1991cc3c8f0f964de6855ee4daf70799d8e4274053547a5e7a2c`；`SHA256SUMS` SHA-256：`440f7418e7bc36aefd81102681a70a9109c8f90cd886cea379937f80cd324300`；构建输入摘要：`e5ee18337ae493a41f3391ca5aaf4c1792932a9c76ad8cca02b3cc44479788e5`。
- 后端 JAR `63,980,762` 字节，SHA-256 `937b430edbf6e5ed5876a105b79f1b436a6d416db1ee72b7ac6ff654e334fd49`；包含 20C/21 四市场后端、设置幂等与调度代码，来自与 16 项隔离 Java 测试相同的构建快照。前端 `dist` 来自最终生产构建。
- 包内容：`build-context/{backend,frontend,quant,integrations}`、`artifacts/{backend,frontend}`、`compose.release.yaml`、`compose.research.yaml`、`config.example.env`、`RUNBOOK.md`、`release.sh`、`manifest.json`、`SHA256SUMS` 与 `evidence/`（含 21 测试/构建/浏览器日志与截图）；不含真实 `.env`、凭证、业务数据或交易库。
- 发布脚本：`plan` 退出 `0`，`check` 退出 `1` 并明确提示 Docker daemon 不可用；未生成真实镜像 ID/digest，未执行隔离 `apply → verify → rollback → apply`，`manifest.verification.deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`。早先两个草稿目录（`...20261218`、`...-r2`）为迁移中中间产物，不作交付引用。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 四市场输入/状态/依据/有效样本/质量/旧结果对照 | 本机已验证 | 13 项 Python 单元；逐市场旧/新字段对照；未知状态专项；辅助缺数降级 |
| 任务号、输入摘要、版本、结果/失败、去重、查询、持久化与重启 | 本机已验证（隔离 MySQL） | 1 项 MySQL 集成 + 20B 16 项回归；Worker A/B 交接；按市场/时间查询 |
| Java 鉴权、四市场调度、单市场失败隔离、设置持久停用 | 本机已验证（隔离快照） | 16 项 Java 测试；主树目标测试被并行测试发现阶段阻断，日志保留 |
| 页面/重开/查询/状态与质量展示/浏览器双视口 | 本机已验证 | typecheck、19 项专项、530 项全量单测、构建与 2 视口 0 错误浏览器检查 |
| 发布候选包、配置样例与回退步骤 | 候选，不可标可部署 | 821 文件、820 项校验、`plan` 通过、`check` 按 Docker 缺失阻塞；无镜像摘要/隔离部署/回退 |
| 真实 4H 收盘周期、真实 Docker 镜像与服务器 | 未核验 | 未访问服务器/真实服务/凭证/业务库；全部时间为本地冻结时钟或夹具 |
| 共享主树完整 Maven 测试 | 受阻（非本项断言） | 主代码可编译；主树测试发现阶段受并行测试源码变动影响，完整后端包需待其他会话收口 |

状态：**第 21 项本机实现、四市场计算与持久化、Java 调度/鉴权、前端页面和候选包已验证；缺少真实 4H 周期、Docker 镜像与隔离部署/回退证据，当前为“本机已验证、候选不可部署”。** 下一编号仅交接 `22 · 价格行为研究`，本轮到此停止。

## 2026-12-18 · 22 · 价格行为研究

### 范围与边界

- 只实施 `22`；未改写历史日志，未提交或推送 Git。本机验证只使用 H2 MySQL 模式、Mockito/本地假行情源和隔离前端构建；未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未部署、下单、撤单、平仓、调杠杆或启用策略。
- 保留原 `quant:8091`、`/live/*`、`/api/quant/live|real` 与旧影子账户删除边界；研究服务不持有交易凭证，新增代码无订单、账户或执行入口。
- 前置依赖实际状态：同一工作区并行会话已落盘 20B `quant/research_v12` 和 20C `com.stockvision.research`，但其当前任务类型/计算分派仍固定为 `MARKET_STATE_4H`，没有可安全扩展 `PRICE_BEHAVIOR` 的稳定注册点，且文件在执行期间仍在变化。因此本项先交付自包含的 Java 研究纵向切片；20B/20C 的通用任务类型接入列为明确缺口，未伪称已复用。

### 实现

- 新增 `PriceBehaviorEvaluator`：按 07 的 `zones-v1` 截止规则只用 61 根截止前已收盘 4H K 线重建区域，比较原 `inputDigest`；按方向计划计算后续窗口中的 `BREAKOUT`、`INVALIDATED`、`REVERSED`、`UNRESOLVED`、`PENDING` 与 `DATA_GAP`，并保存 MFE、MAE、方向收益和解析时间。追加未来 K 线不会改变旧输入的窗口、摘要或触发边界，只会把 `PENDING` 推进为已结或保持未结。
- 新增 `PriceBehaviorResearchSchema` 与 `V12_22__price_behavior_research.sql`，只新增 `price_behavior_task`、`price_behavior_type_setting`、`price_behavior_observation`、`price_behavior_task_sample` 四表；不修改 `market_structure_observation` 或交易表。样本唯一键为 `(inst_id,timeframe,data_cutoff_ms,zone_version,evaluation_version,direction,horizon_bars)`，任务与样本用引用表关联，重复任务复用同一观察行而不是新增样本。
- 新增 `PriceBehaviorResearchService`：读取 08 的 `OPPORTUNITY`、`NO_SIGNAL`、`REJECTED`、`UNAVAILABLE` 记录；保存观察时点、原始区域、触发类型、前瞻窗口、结果、数据来源和原输入摘要；按市场/方向汇总，重叠前瞻窗口按方向只计首个非重叠样本并报告 `overlapSkipped`；任务保存 `taskId`、`idempotencyKey`、`requestDigest`、`inputDigest`、版本、状态、结果或失败原因，支持按任务号重开及 `PRICE_BEHAVIOR` 类型单项停用/启用。
- 新增 `PriceBehaviorResearchController`（`/api/quant/research/price-behavior`）：`status`、`types`、`summary`、`observations`、`observations/{id}`、`tasks`、`tasks/{id}`、`POST tasks`、`types/PRICE_BEHAVIOR/{enable|disable}`；提交与类型开关在控制器内复用 `TradingAuthorization.canTrade`，访客只能读取已发布研究视图。新增三个开关默认全部关闭：`COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED`、`COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED`、`COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED`；类型默认关闭，需显式启用。
- 前端新增 `frontend/src/utils/priceBehavior.js`、`PriceBehaviorPanel.vue`，价格行为页从市场/方向汇总可点入观察列表、再点入具体观察记录，显示原始区域、触发类型、输入窗口起止与 61 根摘要、前瞻窗口、结果、后续表现、数据来源和任务号；`QuantResearchView.vue` 的价格 tab 只追加新面板，保留原 `StructureTrial` 历史总览。
- 发布模板新增 `release/v12-22/`（compose、config、migration、RUNBOOK、release.sh、manifest example）和 `scripts/package-v12-22.mjs`；候选包只声明 backend/frontend，不重启交易核心，回退保留四张新表与记录。

### 验证命令与实际结果

```text
mvn -B -ntp -o -f backend/pom.xml -Dtest=PriceBehavior*Test test
Tests run: 14, Failures: 0, Errors: 0, Skipped: 0

mvn -B -ntp -o -f backend/pom.xml -DskipTests package
BUILD SUCCESS
JAR: backend/target/coinscope-api-0.0.1-SNAPSHOT.jar

frontend npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

frontend node --test tests/priceBehavior.test.mjs
tests 5, pass 5, fail 0

frontend npm test
tests 535, pass 535, fail 0

frontend npm run build
Vite 7.3.8 transformed 887 modules, build success

bash -n release/v12-22/release.sh -> exit 0
release.sh plan --config config.example.env -> PASS
release.sh check -> BLOCKED: missing required file /etc/coinscope/v12-22-preflight.json
```

- 专项覆盖：按原截止逐根重建并与 07 的 `inputDigest` 相等；追加未来 K 线不改变旧输入窗口/摘要/触发；未满窗口只记 `PENDING`；缺行只记 `DATA_GAP`；目标、失效、反转分类；无信号/拒绝记录保留；重复幂等任务不新增样本；重叠观察按方向只计一次；重建指纹不匹配会在汇总露出；任务类型停用阻止新提交，恢复后可提交；控制器拒绝非操作员提交。
- 全量后端 `mvn test`：1086 项中 1083 通过、3 项失败，失败均为并行会话正在改动的其他模块（`AuthIntegrationTest` 的 `QuantLiveService.start` 签名、`ResearchJobAuthorizationTest` 的匿名状态码），本项 14 项专项全部通过；未将这三项算作本项通过。
- 浏览器：`PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm.cmd run test:browser` 通过；1440×940、390×940 两个视口各 16 张截图、0 页面/网络错误，`price-behavior-1440.png` 与 `price-behavior-390.png` 均生成；`output/playwright/v12-modules/results.json` SHA-256 `c501ce2738e36ec8ee06214eef5312a802805b4099b2c406b4a83faa7521c427`。
- 候选包：`output/releases/v12-22-price-behavior-20261218-final3/`，736 个文件、`75,221,913` 字节；`manifest.json` SHA-256 `7c57701ff09a3525cff96a51529dde055261d8b14debd68f7cf2bd60af17b258`，`SHA256SUMS` SHA-256 `6592e47089645065b3e9fc89b9ecce15cffaf50166e9724164e010fd6878355f`；`source.buildInputDigest=f0263d9ca73cd536aa7ea9e3a848a5418094ce6a6538ff5104a74261b9dcf7c9`；包内 `release.sh plan` 通过、`release.sh check` 在缺少隔离 preflight 文件处按 fail-closed 阻塞。
- 日志：`output/v12-22-backend-targeted.log`、`output/v12-22-backend-package.log`、`output/v12-22-typecheck.log`、`output/v12-22-price-behavior-frontend.log`、`output/v12-22-frontend-test.log`、`output/v12-22-build.log`、`output/v12-22-browser.log`、`output/v12-22-migration-rehearsal.log`、`output/v12-22-release-plan.log`、`output/v12-22-release-check.log`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 07/08 区域读取、逐截止重建、触发/拒绝样本 | 本机已验证 | H2 + 本地假行情源 14 项专项；区域摘要与 `inputDigest` 对照 |
| 前瞻结果、未满窗口、缺行、重叠和重复任务去重 | 本机已验证 | `PriceBehaviorEvaluatorTest` 与 `PriceBehaviorResearchServiceTest`；任务复用计数与汇总基数断言 |
| Java 鉴权、任务持久化、重开、单项停用 | 本机已验证 | 控制器/服务测试；`TradingAuthorization` 非操作员拒绝；任务表幂等键和类型设置 |
| 页面汇总→观察记录→输入窗口、前端测试与构建 | 本机已验证 | 5 项前端专项、535 项全量单测、typecheck、Vite 生产构建、双视口浏览器及截图 |
| 发布候选包、配置样例、验证和回退步骤 | 候选，不可标可部署 | `release/v12-22/`、候选包、`plan` 通过；`check` 因缺隔离 preflight/Docker 及镜像摘要阻塞 |
| 20B/20C 通用任务类型接入 | 阻塞（前置未稳定） | 当前 20B `research_v12` 与 20C `ResearchJobService` 固定 `MARKET_STATE_4H`；本项独立 `PRICE_BEHAVIOR` 任务表与控制器已可运行，待其提供稳定注册点后迁移到统一任务号/Worker 并补真实跨服务复验 |
| 真实 MySQL/OKX、隔离部署与真实 4H 周期 | 未核验 | 未访问服务器、真实凭证、业务库或 OKX；无 Docker 镜像摘要、隔离迁移/部署/回退/再升级证据，真实定时收盘未发生 |

状态：**第 22 项本机实现、价格行为评估/任务登记/页面/专项测试与发布候选包已完成；20B/20C 统一任务类型接入、真实 MySQL/OKX 与隔离部署证据仍缺失，当前不可标为“可部署”。** 下一编号 `23` 仅供交接，本轮到此停止。

## 2026-12-18 · 20C · Spring Boot 鉴权、服务器调度、Vue 任务页

### 范围、前置与并行协调

- 只实施 `20C`；未开始 `21`。保留原 `quant:8091` 与 `/live/*`，Python 研究服务不持有交易凭证，执行权仍在 Java；未恢复旧影子账户。未访问服务器、业务库、真实凭证、OKX 私有接口或付费服务，未部署、交易或提交 Git。
- 开工时 `20A/20B` 尚未落盘，因此先按 20B 内部合同实现 Java 侧并用 loopback 替身验证；随后并行会话完成 20A/20B，本项改为直接对真实 `quant/research_v12` API/Worker/MySQL 复验，并修复真实联调发现的问题。
- 工作区同时有 `21` 等并行会话改动。`com.stockvision.research` 现含四市场扩展（`ResearchMarkets`、`MarketStateSettings`、四市场任务参数）；本轮保留这些改动，只对本项 BTC 4H 主路径、越权、幂等、调度和页面作验收，不把四市场能力计为 20C 交付。`ResearchJobControllerIntegrationTest` 由并行会话移动/替换，本轮另补独立测试。

### 实现

- 新增 `backend/src/main/java/com/stockvision/research/`：`ResearchProperties`、`ResearchConfiguration`、`ResearchApiClient`、`ResearchInputDigest`、`ResearchJobService`、`ResearchJobController`、`ResearchJobEventStreamer`、`ResearchJobScheduler`、`ResearchScheduleState`、`ResearchPrincipal` 及超时/不可用/结果未知异常。
- 独立 `RESEARCH_API_URL` 客户端（`researchRestClient`）只访问研究 API，不回落旧 `quant:8091`；校验服务身份响应头、2s 连接/10s 读取超时、请求体上限、响应体上限与中文错误映射。`RESEARCH_JOBS_ENABLED`、`RESEARCH_SCHEDULE_ENABLED` 默认关闭，`application.yml` 与 `compose.yaml` 均给关闭值，配置缺失时直接关闭入口。
- `QuantResearchService` 抽出 `frozenInput(instId, bar)`，复用同一套 300 根已收盘 K 线、`observedAt`、配对行情、订单流、资金费与 `dataChecks` 规则冻结输入；原 `/research` 走旧服务的行为未改。`ResearchInputDigest` 对键排序后的规范 JSON 计算 `sha256:`，同输入摘要稳定。
- `ResearchJobService`：操作员主体、任务白名单、固定参数、幂等键（Header/正文不一致拒绝）、同键异参冲突、先按键查询、超时只按键找回、禁止自动重发；列表合并本人与服务器定时任务，始终校验主体归属；取消按研究主体转发。调度按 `(market, timeFrame, closeAt, algorithmVersion)` 自然键去重，`closeGraceMs` 后才触发，重启通过先查同键避免重复提交。
- `ResearchJobEventStreamer` 从研究服务持久化事件按 `after` 增量补读并转 SSE：事件号严格递增去重、15s 心跳、按主体连接上限、连续失败 3 次发送 `STREAM_UNAVAILABLE` 后关闭，由 16B 订阅退到只读轮询。`ResearchJobController` 暴露提交、列表、详情、事件、取消与 `/api/quant/research/status`，操作员专项规则插在 `/api/**` 兜底规则之前，访客/普通账号拒绝。
- 前端：`types/researchJobs.ts`、`utils/researchJobs.ts`、`utils/researchJobsPanel.ts`、`components/ResearchJobsPanel.vue`；`QuantResearchView.vue` 增加操作员“研究任务”页签，支持提交、幂等键找回、任务列表/重开、SSE 进度/补读、只读轮询降级、结果/失败原因和取消；`SystemView.vue` 展示研究服务版本、队列长度、最旧等待、Worker 心跳/健康、最近成功与调度状态，失败时清旧快照。状态校验对“关闭/不可用”时 Java 省略的队列与心跳字段按未知（`null`）处理，不伪造 0；可用时仍要求队列与 Worker 字段齐全。
- 代理：`frontend/config/proxyRoutes.js` 增加 `/api/quant/research/status` 明确指向主 Java；`/api/quant/research/jobs*` 已由 16B 路由到 Java，旧研究路由与 `VITE_RESEARCH_API_PROXY_TARGET` 保持不变。
- 发布模板：`scripts/v12-20c-release/`（Compose 覆盖、配置样例、fail-closed `release.sh`、RUNBOOK）与 `scripts/package-v12-20c.mjs`。

### 真实验证命令与实际结果

本机隔离栈：临时 MySQL 8.4.13（`127.0.0.1:33326`、临时数据目录、仅研究库）、20B 迁移 `001–007`、真实 `research_v12.api`（`127.0.0.1:18130`）与真实 `research_v12.worker`。验证结束已停止 API/Worker/MySQL，未连接现有数据库。

```text
# 定向后端测试（真实 opt-in 用例未带 URL 时跳过）
mvn -B -ntp -o -f backend/pom.xml -Dtest=ResearchJobAuthorizationTest,ResearchJobSseIntegrationTest,ResearchJobTimeoutRecoveryTest,ResearchJobs20BIntegrationTest,MarketStateResearchJobServiceTest,MarketStateSettingsTest,QuantResearchServiceTest,QuantResearchControllerTest,ResearchStatusControllerTest test
Tests run: 52, Failures: 0, Errors: 0, Skipped: 2   BUILD SUCCESS

# 真实 Java→20B→Worker→MySQL（提交冻结夹具、幂等复用、详情结果、事件、越权 403、定时去重）
mvn -B -ntp -o -f backend/pom.xml -Dtest=ResearchJobs20BIntegrationTest -Dresearch.live.url=http://127.0.0.1:18130 -Dresearch.live.token=local-test-token-20c test
Tests run: 2, Failures: 0, Errors: 0, Skipped: 0   BUILD SUCCESS
research_jobs: SUCCEEDED=4 / attempt_no 均=1；research_events=20；research_results=4
定时键 scheduled:BTC-USDT-SWAP:4H:1797580800000:market-state-4h-v1 仅 1 个任务（重复触发 REUSED）
输入摘要 sha256:5a67f1b9…（3 次手工与 1 次定时任务一致）

# 全量后端打包
mvn -B -ntp -o -f backend/pom.xml package
Tests run: 1092, Failures: 0, Errors: 0, Skipped: 4   BUILD SUCCESS
JAR 63,988,054 字节，SHA-256 8750ba0f2f3a94f4acd1ca247e19c89922a7ab79468469ea7b95dc8a215e219c

# 前端
npm.cmd run typecheck   -> exit 0
npm.cmd test            -> 535/535 pass
npm.cmd run build       -> Vite build success
PLAYWRIGHT_EXECUTABLE_PATH=C:\Program Files\Google\Chrome\Application\chrome.exe npm.cmd run test:browser
V12 desktop, mobile, ... 20C research jobs, account isolation and guest checks passed（exit 0）
```

- 真实联调发现并修复：浏览器请求体 4 KiB 上限被误用于内部提交，导致 300 根 K 线冻结输入 413；现拆分为 `RESEARCH_MAX_REQUEST_BYTES=4096`（浏览器）与 `RESEARCH_MAX_SUBMIT_BYTES=524288`（Java→20B，需不大于 20B 上限），真实提交随即通过。
- 新增专项覆盖：访客/未登录/伪造 `X-Session-Account` 拒绝、CSRF、操作员提交/复用/越权 403、真实 HTTP SSE（事件 1→2→3 推送、终态关闭、`Last-Event-ID=2` 仅补事件 3）、提交超时按键找回且 `submit` 仅调用一次、无找回时 504 语义且不重发、上游不可用不伪装接受、自然键定期去重与重启复用、研究状态缺省字段按未知处理。
- 浏览器证据：1440×940 与 390×940；`output/playwright/v12-modules/research-jobs-{1440,390}.png`、`system-research-{1440,390}.png`，0 页面/网络错误。该浏览器证据走生产代理 + 隔离夹具；与真实 Java SSE 测试、真实 20B 联调分别成立，未合并成“浏览器→代理→Java→Worker”单条链路证据。
- 日志：`output/v12-20c-backend-targeted.log`、`v12-20c-live-integration.log`、`v12-20c-backend-package.log`、`v12-20c-typecheck.log`、`v12-20c-frontend-test.log`、`v12-20c-build.log`、`v12-20c-browser.log`。

### 资源限制、故障结果与回退

- 默认上限：浏览器请求体 4 KiB；内部提交体 512 KiB；响应体 8 MiB；连接/读取 2s/10s；事件批 200 条；每主体 2 条 SSE；流 5 分钟超时、15s 心跳；Worker 重任务并发由 20B 单 lane 固定为 1。`closeGraceMs=90000`。
- 研究 API 暂停/超时：状态与任务读取显示不可用/超时，不回退旧研究服务、不自动重投；Worker 停止时任务保留在研究库，Java 无启动依赖。旧交易保护未被调用或修改；本机未运行真实交易栈，因此“停 API/Worker 不影响交易保护”只验证了编译/启动解耦与无依赖，未做生产级延迟对照。
- 回退先关调度与新增入口（`RESEARCH_SCHEDULE_ENABLED=false`、`RESEARCH_JOBS_ENABLED=false`），保留在途任务与 20B 表/检查点，再恢复上一版前后端镜像；禁止把失败异步任务转发旧服务重跑。需要重启 Java 时先核查活动交易会话与订单。

### 发布候选包

- 路径：`output/releases/v12-20c-research-jobs-20261218/`；733 个文件、75,165,678 字节；`SHA256SUMS` 逐项复算通过（exit 0）。
- `manifest.json` SHA-256 `9749b70443586627d3ef095df0d22be23660c616640850733fa12a56193eef21`；`SHA256SUMS` SHA-256 `e7e8ad71008c749cdb62a6d4abf09e9ec1cd0a7709ad8970013edfdd66a78d15`；构建输入摘要 `f0263d9ca73cd536aa7ea9e3a848a5418094ce6a6538ff5104a74261b9dcf7c9`。
- `release.sh plan` exit 0；`release.sh check` exit 1：`BLOCKER: docker daemon is unavailable`；`manifest.verification.deployable=false`、`status=CANDIDATE_NOT_DEPLOYABLE`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| Java 鉴权、幂等、冻结输入、提交/列表/详情/事件/取消/状态 | 本机已验证 | 52 项定向测试 + 真实 20B 联调 2 项；访客/越权/伪造头/CSRF 拒绝 |
| 服务器唯一周期触发、自然键去重、模拟时钟边界 | 本机已验证（模拟时钟） | 固定 `now=2026-12-18T08:02:00Z`，grace/收盘边界与重复触发复用；真实 4H 跨周期未等待 |
| 提交超时按键找回、禁止双投 | 本机已验证 | 3 项超时/故障语义单测与真实 20B 复用；无自动重发 |
| SSE 按事件号补读、终态关闭、只读轮询降级 | 本机已验证 | 真实 HTTP SSE 断线补读测试；16B 轮询降级单测与浏览器夹具；未走真实长时反代 |
| Vue 任务页、系统页队列/最旧等待/Worker 心跳 | 本机已验证 | typecheck、535 单测、构建、双视口浏览器 0 错误 |
| 关闭页面继续、重登恢复 | 部分验证 | 服务器调度与 `sessionStorage` 恢复由单测/夹具覆盖；未在真实浏览器+真实 Worker 下做关页/重登连续性演练 |
| 停研究 API/Worker 不影响交易保护 | 部分验证 | 研究服务无交易依赖、旧 `quant` 未改；未在真实交易保护栈做停机延迟对照 |
| 全量后端 | 本机已验证 | 1092 项通过（4 跳过，含 2 个 opt-in 真实联调用例） |
| Docker 镜像、隔离部署/回退、目标服务器与真实 4H | 阻塞/未核验 | Docker daemon 不可达；无 imageId/digest，未执行 apply→verify→rollback→apply；未访问服务器/真实凭证/交易库 |

状态：**20C 本机实现、真实 20B 联调、权限/超时/SSE/调度测试、前后端构建与浏览器回归完成；发布候选包已生成，但缺 Docker 镜像、隔离部署/回退、真实 4H 周期与真实交易栈停机对照证据，当前不可标为“可部署”。** 下一编号仅交接 `21 · 市场状态分析`；本轮到此停止。

## 2026-12-18 · 28 · 策略生命周期

### 范围与边界

- 只实施 `28`，未实施 `29` 及后续编号，未改写任何历史日志。复查发现并行会话已写入 21–27、29–31 的部分源码与记录；本项不把其未验项当作 28 的前置证据，也不修改这些模块。
- 保留原有 `quant:8091`、`/live/*`、Java 交易执行权、现有服务、真实凭证、业务库和旧影子账户状态；未远端部署、未调用交易所私有接口或付费服务，未下单、撤单、平仓、调杠杆或启用真实策略，未提交或推送 Git。
- 本机验证只使用隔离临时副本、H2 MySQL 模式、本地 Mockito/OKX 替身、loopback 代理夹具和 Vue SSR/Node 单测。生命周期控制面不依赖交易网关；Python 没有新增交易权限。
- 复核 `frontend/src/views/QuantResearchView.vue`、`quant/round4_model12.py`、`quant/test_round4_model12.py`、`backend/src/main/java/com/stockvision/quant/QuantLiveRepository.java`：round-four 的 L0–L5 与预算续期仅作离线语义参考，不能替代 Java 运行时状态；生命周期使用独立控制面表，未写入环境级交易仓储。

### 实现

- 不可变版本：新增 `QuantStrategyLifecycleSchema`、`QuantStrategyLifecycleRepository`、`QuantStrategyLifecycleService`、`QuantStrategyLifecycleController`、`QuantStrategyLifecycleConfiguration/Properties` 与 `QuantStrategyLifecycleAdmission`。新增 6 张表 `quant_strategy_version`、`quant_strategy_lifecycle`、`quant_strategy_lifecycle_event`、`quant_strategy_lifecycle_budget_renewal`、`quant_strategy_lifecycle_preview`、`quant_strategy_lifecycle_session`；另附 `V12_28__quant_strategy_lifecycle.sql` 与运行时 `@PostConstruct` 建表，只有新增表，不改既有交易表。
- 版本冻结：服务端规范化并校验模板、合约、周期和参数，计算策略摘要、内容摘要、准入条件摘要；创建后没有修改接口，`PUT/PATCH` 明确返回 `409`。读取或启动时重新计算并比对摘要，不一致即失败关闭。
- 准入与状态机：六个状态为 `RESEARCH`（研究）、`CANDIDATE`（候选）、`OBSERVING`（模拟观察）、`PAUSED`（暂停）、`PENDING_MANUAL_REVIEW`（待人工评审）、`RETIRED`（淘汰）。只允许 `RESEARCH→CANDIDATE→OBSERVING→PENDING_MANUAL_REVIEW`、暂停后恢复原状态及向 `PAUSED/RETIRED` 的合法转换；跳级、回退和终态再转换均拒绝。版本冻结研究、样本外、成本压力、风险政策、候选复核、模拟风险、观察最低门槛和对账八项准入条件；每次转换提交的证据门结果与证据任务号写入不可变事件，实盘批准字段始终禁止。
- 并发、过期与幂等：状态转换采用 `preview → confirm`，预览含 300 秒 TTL、目标状态、expected revision、主体、理由、证据摘要和请求摘要；确认锁定预览与生命周期行，并用 `state=? AND revision=?` 原子更新。过期预览返回 `410`；旧 revision、内容不一致、同预览第二确认或不同并发审批返回 `409`；相同 `requestId` 重放返回原事件而不再更新。
- 审计：每次创建、转换和预算续期保存主体（取自认证会话）、理由、前后状态、前后 revision、服务端时间、证据任务号、证据摘要、版本号与内容/准入摘要。研究预算续期单独建表并写 `RESEARCH_BUDGET_RENEWED` 事件，状态和 revision 不变，明确 `stateChanged=false`、`promotion=false`。
- Java 风险门禁：`QuantLiveRequest` 支持可选 `lifecycleVersionId`；`QuantLiveService.start` 在任何账户/委托动作前校验绑定版本必须处于 `OBSERVING`、参数/模板/合约/周期与冻结版本一致，且只接受模拟盘；启动后记录版本与实例绑定。`executeIntents` 在每次 `OPEN` 前读取门禁，暂停/淘汰/待评审/候选/研究或摘要异常时拒绝并写 `REJECTED` 订单事件；`CANCEL`、减仓与 `reduceOnly` 平仓不受该门禁影响。实盘带版本号在入口直接拒绝；未带版本号的既有实例保持原行为。
- 权限与路由：`/api/quant/research/lifecycle/**` 固定要求操作员 `canTrade`，访客和普通账户不可读写，写操作沿用 CSRF。新增服务端路由后，同时扩展 Vite 与生产代理分类，使 `lifecycle` 固定转发 Java，不落入 Python 研究目标；其余研究/行情代理保持不变。
- 前端：新增 `utils/strategyLifecycle.js` 与 `StrategyLifecyclePanel.vue`，在“量化研究 → 策略生命周期”展示六种状态统计、版本冻结、准入条件、绑定实例数、新风险门禁、两步审批、预算续期和完整审计链。页面明确“0 委托 / 0 账户改动 / 实盘关闭 / 预算续期不是晋级”，`PAUSED` 或 `RETIRED` 不显示可绕过审核的跳级按钮；409/410 不自动重放写请求。保留 `RoundTwo12` 对 `competition/price` 和历史归档的使用。
- 发布：新增 `release/v12-28/` 的 Compose 覆盖、配置样例、RUNBOOK、fail-closed `release.sh`、迁移与证据说明，以及可复用的 `scripts/package-v12-28.mjs`。回退只关闭 `COINSCOPE_STRATEGY_LIFECYCLE_ENABLED`、恢复旧前后端镜像并保留 6 张表和审计记录，不删除数据卷。

### 验证命令与实际结果

```text
# 隔离临时副本（backend + release + quant），Maven 3.9.11 / Java 21
mvn -B -ntp -o -f <snapshot>/backend/pom.xml \
  -Dtest=QuantStrategyLifecycleServiceTest,QuantStrategyLifecycleAuthorizationTest,QuantLiveExecutionMySqlModeTest test
Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

mvn -B -ntp -o -f <snapshot>/backend/pom.xml package
Tests run: 1090, Failures: 0, Errors: 0, Skipped: 4
BUILD SUCCESS
JAR 63,986,781 bytes, SHA-256 88948189e9def481fb9b833fdce39f685cf8a7525f239e7b406419ba273065ca

# frontend
npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0
npm.cmd test
tests 533, pass 533, fail 0, skipped 0
npm.cmd run build
Vite 7.3.8 transformed 887 modules; exit 0
```

- 后端专项覆盖：合格完整链路、研究/候选/观察/评审证据不合格、跳级与终态拒绝、预览过期、重复请求、双预览并发审批仅一个成功、版本内容与准入摘要防篡改、旧版本事件链隔离、服务重建后续存未过期预览、预算续期不改状态/revision 且不能代替研究检查、迁移 DDL 重复执行保留数据、操作员/访客/CSRF 权限，以及“暂停后 `OPEN` 被拒绝、`reduceOnly` 平仓仍可提交”。测试未产生会话、订单、控制表或实盘开关变化。
- 前端专项覆盖：六状态与中文标签、严格响应/权限/无副作用校验、篡改响应拒绝、真实面板 SSR、研究页挂载且不回退历史归档、预算续期“不是策略晋级”、Vite/生产代理把 GET 和 POST 的 lifecycle 请求都发往 Java。
- 本轮没有新增浏览器交互证据；页面由 Vue SSR 与全量单测/构建验证，`manifest.verification.browserTests=false`。没有申请真实 MySQL、真实模拟盘、实盘、服务器或付费服务证据。
- 发布脚本：`bash release/v12-28/release.sh plan` 对候选包退出 0；Docker 客户端存在但本机 `docker version` 连接 `dockerDesktopLinuxEngine` 失败（退出 1），因此未构建/归档镜像、未取得 imageId/digest，未执行隔离 `check/apply/verify/rollback/再 apply`。

### 发布候选包

- 最终路径：`output/releases/v12-28-strategy-lifecycle-20261218-final/`；701 个文件，共 `72,948,312` 字节；`SHA256SUMS` 覆盖其余 700 个文件，逐项复算 `bad=0`。
- `manifest.json` SHA-256：`eca572a2722c3653372e9617b4c97bba874f62399b3b2d6e3ebaa031405b8309`；`SHA256SUMS` SHA-256：`6806a482334d903fb4cd274fb67a577095918a0105b52884327c62080532709d`；构建输入摘要：`80e3eb0d1b4d3cb72dba9e1e75b3cd3b325a6f43596a9a15c7ff66939f96aaed`。
- 包内包含后端/前端构建上下文、后端 JAR、前端 `dist` 与 `server.mjs`、Compose 覆盖、配置样例、RUNBOOK、迁移、release 脚本、专项/全量/类型检查/构建日志和证据说明；不含真实 `.env`、凭证、业务库或旧账户数据。
- `manifest.status=CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false`；`release.sh plan` 通过，未执行 `release.sh check` 的授权目标预检（无只读交易影响证据）和隔离部署/回退。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 不可变版本、准入条件、六状态、审计、并发/幂等/过期 | 本机已验证 | 13 项 Java 专项；H2 MySQL 模式；旧版本追溯、重启续存、摘要防篡改与并发审批 |
| 暂停后阻断新增风险 | 本机已验证（绑定实例） | 真实生命周期服务 + 本地交易替身：暂停后 `OPEN` 不送达 gateway、记录 `REJECTED`，`reduceOnly` 平仓仍执行；未访问交易所 |
| 研究/候选/待评审不触发委托或账户变化 | 本机已验证 | 转换响应与表计数均为 0；生命周期服务不注入交易网关；未开通实盘 |
| 页面与代理 | 本机已验证（无浏览器） | 533 项前端单测、typecheck、生产构建、SSR 与专项代理测试；浏览器交互未执行 |
| 发布候选包、配置与回退步骤 | 候选，不可标可部署 | 包、700 项校验、`plan` 完成；Docker daemon 不可达，无镜像摘要、隔离部署/回退/再升级证据 |
| 真实 MySQL、真实模拟盘、服务器与实盘 | 未核验 | 未访问服务器、真实凭证、业务库、OKX 私有接口；实盘成交未验证 |
| 生命周期页面启动绑定实例 | 有意未扩展 | 页面只改变生命周期状态；自动交易启动需显式携带 `lifecycleVersionId`，未在自动交易表单增加入口，未自动跳转或启动策略 |
| 暂停前既有挂单 | 未自动撤销 | 暂停门禁拦截后续 Java `OPEN` 意图；不自动撤单或改变账户，既有挂单处理仍由原风险保护/操作员路径负责 |
| 29 号前向验证对接 | 仅交接 | 仓库中并行存在的 29 号实现未修改；本项提供可选 `lifecycleVersionId` 与绑定表，后续 29 复核版本标识与冻结观察时再联调 |

状态：**第 28 项 Java 版本/准入/状态机/审计、绑定模拟实例的新风险门禁、页面、代理和候选发布包已通过本机自动化验证；发布候选包已生成，但缺 Docker 镜像、隔离部署/回退、浏览器交互及真实 MySQL/模拟盘证据，当前不可标为“可部署”。** 下一编号仅交接 `29 · 前向盈利验证`，本轮到此停止。

## 2026-12-18 · 23 · 历史回测

### 范围与边界

- 只实施 `23`，未改写历史记录；保留工作区其他并行编号改动。本机只使用 H2 MySQL 模式、Mockito 替身、临时 Python venv 和本地构建产物，未访问服务器、真实凭证、业务库、OKX 私有接口或付费服务，未下单、撤单、平仓、调杠杆或启用策略。
- 原 `quant:8091` 和 `/live/*` 保持不变；新增 `research-quant` 只作为 23 的可选内部计算服务，无宿主端口、无 OKX 凭证，Java 仍保留执行权。没有恢复旧影子账户。
- 仓库起始时 Java 侧没有可复用的 `/api/quant/research/jobs` 20C 实现；为完成本项，按共享 `quant_research_job` 表补齐了 23 专用 Java 任务台账与 Worker，并在后续将入口隔离到 `/api/quant/research/backtests`，不占用 20C/21 通用的 `/api/quant/research/jobs` 路由。20B/20C 的独立研究 API 全量集成不以本项冒充完成。

### 实现

- 新增 `quant_research_job`、`quant_research_job_event`、`quant_research_type_setting` 迁移和 H2 启动建表；保存任务号、主体、幂等键、提交摘要、冻结输入、输入/请求摘要、策略模板/版本、算法版本、起始预算、状态、进度、错误、尝试号、租约、取消标记、事件和结果。结果与终态在事务中写入，旧租约 CAS 失败不能覆盖新结果。
- 新增 `QuantResearchBacktestController/Service/Worker/Request/Digest`：`POST /api/quant/research/backtests` 接受 `{taskType:"BACKTEST",idempotencyKey,input}`，`GET` 列表/详情/types/events、`POST /{id}/cancel`、`/types/BACKTEST/enable|disable`、`GET /{id}/export?format=json|csv`，以及 `GET /instruments/{instId}` 公开现货/永续规格。全部入口由 `/api/quant/research/backtests/**` 的 operator 鉴权保护；服务层再按登录 accountId 校验任务归属，跨账号返回 404。
- 输入复用 CTA 模板白名单，支持 `strategyVersion/seed/startAt/endAt/minSize/lotSize/includeFunding/matchingRule`；`capital` 为每次独立起始预算（10–1e8 USDT），200 USDT 只作为页面/结果参考。永续白名单为 `BTC-USDT-SWAP`、`ETH-USDT-SWAP`，现货仍支持原白名单品种。
- `QuantTradingService.loadHistory` 已按闭区间 `startAt/endAt` 精确回读：以末根 K 线起点加周期作为 exclusive `before`，核对首尾时间、连续性和预热数量；留空时仍取最新连续窗口。资金费从公开 OKX funding history 冻结，按交易期 K 线起点对齐，同时间同值去重、异值拒绝；现货启用资金费直接拒绝。
- Java `QuantResearchDigest` 按 Python `_request_digest/_input_digest` 的规范 JSON 规则计算：Python 浮点最短往返、整数字段保持 int、UTF-8、时间统一 `+00:00`、同值资金费去重。任务结果必须同时匹配全量输入摘要和请求摘要、策略版本、代码摘要、起始预算、种子、撮合规则和合约约束；再核对首尾权益、逐笔成交净损益、资金费、未实现盈亏和净值曲线，不通过即持久化失败。
- Java 新增可选 `quantResearchRestClient`：`QUANT_RESEARCH_SERVICE_URL` 设置时调独立 `research-quant`，未设置时回退原 `quant`。仅 23 的冻结 `/backtests` 调用使用该客户端，原 `/api/quant/backtests`、`/research`、`/live/*` 不变。`research-quant` 复用 `quant/Dockerfile`，发布覆盖仅提供内部 `8091` 和 `/health`，无宿主端口和交易凭证。
- 前端新增 `ResearchBacktestPanel.vue` 和 `researchBacktest.ts`，提供策略版本/数据区间/起始预算/成本/合约约束/种子/资金费选择、SSE 订阅与轮询回退、任务重开、幂等键恢复、取消、单项停用，以及服务端 CSV/JSON 导出链接；现货和永续规格统一从 23 的公开 instrument 端点加载。

### 验证命令与实际结果

```text
# 23 Java 专项（独立临时副本，避免并行 target/ 竞争）
mvn -B -ntp -o -f pom.xml \
  -Dtest=QuantResearchDigestTest,QuantResearchBacktestRequestTest,QuantResearchJobRepositoryTest,QuantResearchJobServiceTest,QuantResearchBacktestControllerTest,QuantTradingServiceTest,QuantServiceClientTest test
Tests run: 50, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

# Python 23 合约与撮合测试
PYTHONPATH=integrations/vnpy-cta/runtime;quant python -B -m unittest test_runner -v
Ran 23 tests ... OK

# 前端专项
node --test tests/researchBacktest.test.mjs
tests 12, pass 12, fail 0

# 前端全量、类型检查与生产构建
npm.cmd test
tests 533, pass 533, fail 0
npm.cmd run typecheck -> exit 0
npm.cmd run build -> Vite 7.3.8 build success (887 modules)

# 后端仅构建（全量测试见下方说明）
mvn -B -ntp -o -f pom.xml -DskipTests package
BUILD SUCCESS
JAR 63,988,051 bytes
```

- 23 专项覆盖：精确历史区间不取最新、未收盘拒绝、起始预算 200/独立记录、策略版本白名单、摘要与 Python 规范 JSON 对拍、同幂等键同参重放/异参 409、跨账号隔离、单项停用与排队保留、租约回收、旧 worker 迟到写入拒绝、失败原因持久化、篡改摘要/权益拒绝、资金费同值去重/异值拒绝、零成交量与未成交原因展示、CSV/JSON 导出、现货/永续公开规格、SSE 响应和 operator 权限。
- 全量后端 `package` 曾在隔离副本尝试 `1090` 项：`Failures: 0, Errors: 4, Skipped: 4`；4 个错误均因隔离副本缺少其他并行编号测试所需的外部 fixture 路径（`release/v12-31/migrations/...`、`quant/tests/fixtures/...`），不是 23 测试失败。隔离副本随后补齐限制不足，未把该次结果当作全量通过证据。

### 发布候选包

- 模板：`release/v12-23/`（Compose 覆盖、配置样例、迁移、RUNBOOK、fail-closed `release.sh`、manifest 示例）。
- 候选路径：`output/releases/v12-23-backtest-20261218/`；包内 92 个文件、共 `66,476,299` 字节，`SHA256SUMS` 覆盖其余 91 个文件并逐项复算一致。
- 后端 JAR SHA-256：`d5676315278549d34eb97bd9673d18b9c73a73e4b38c71bdf0b41d0e5ab8fd40`（`63,988,051` 字节）；构建输入摘要：`73e74d0d1c671f1f5c45d0140b75457ccace9d71a400d58641e83ab55ac626c6`；迁移 SHA-256：`8d5f98242f9646b255d3dee0347366fc500616b6c3a6a558acabbf0a13c7e6fd`。
- `manifest.json` SHA-256：`dda9882ba0055b65b2f8edc99469dd08b5cdd386e0dfc33b223f19210b568326`；`SHA256SUMS` SHA-256：`6560839a2f73118313f39f9707f6dc81d2414057830ad3c8802fbfbb261cafc6`。`status=CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false`。
- 包内含后端 JAR、前端 `dist`/`server.mjs`、Compose 覆盖、配置样例、迁移、RUNBOOK、release 脚本和测试/构建日志；未包含真实 `.env`、凭证、业务库、状态库或旧账户数据。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 持久化任务、事件、终态、重开、幂等、单项停用 | 本机已验证 | H2 MySQL 模式 + 50 项 Java 专项；跨账号 404；旧租约不能覆盖 |
| 历史区间、成本、合约约束、资金费、种子、撮合规则 | 本机已验证 | 精确区间加载测试、Python 摘要对拍、资金费去重/冲突、永续 ctVal/minSz/lotSz/tickSz |
| 同输入重跑、成交/净值/指标/未成交原因、权益对账 | 本机已验证 | Python 23 项撮合测试；Java 二次校验摘要和逐笔对账；前端 12 项解析/导出测试 |
| 页面与发布路由 | 本机已验证（无浏览器） | 前端全量 533/533、typecheck、生产构建；浏览器截图未执行 |
| 发布候选包/`research-quant`/回退步骤 | 候选，不可标可部署 | JAR、前端构建、Compose、配置、迁移、RUNBOOK 和校验和已生成；Docker daemon 不可达/未取得镜像 digest、未做隔离 deploy/verify/rollback |
| 真实 MySQL、真实 OKX 公开数据、服务器 | 未核验 | 未访问服务器/真实业务库/OKX；本轮使用冻结夹具和 Mockito 替身 |

状态：**第 23 项本机实现、持久化/撮合/摘要/对账/页面与候选发布包已完成自动化验证；由于缺 Docker 镜像、隔离部署、真实 MySQL/OKX 和浏览器证据，当前不可标为“可部署”。** 下一编号仅交接 `24 · 因子自动挖掘`，本轮到此停止。

### 最终重建与校正（追加，不改写上文）

- 主会话复核后补强三项复现性细节：`seed` 在每次研究回测前真正播种 Python 与 NumPy 随机源；`strategyCodeDigest` 同时覆盖策略类、`strategies.py`/`indicators.py`/平行示例模块及 vnpy CTA 的 `backtesting.py`/`template.py`；零成交量后仍有有量未触价 K 线时，未成交原因记为 `ZERO_VOLUME_AND_NO_PRICE_CROSS`。Python 专项 `23/23` 与相关回归 `41/41` 在上述最终代码上重新通过。
- 任务路由隔离为 `/api/quant/research/backtests/**`，不占用通用 `/api/quant/research/jobs`；现货与永续均通过 23 的公开规格端点取约束；提交前在账号隔离的 `sessionStorage` 保存幂等键与输入签名，超时/5xx 后可按键找回或同键重试。前端专项最终为 `12/12`（回测）与 `17/17`（既有订阅回归），类型检查和生产构建通过；前端全量 `533/533` 保留为并行会话实测日志。
- 最终独立 Java 专项重新执行为 `Tests run: 50, Failures: 0, Errors: 0, Skipped: 0`，覆盖 `QuantResearchDigestTest`、`QuantResearchBacktestRequestTest`、`QuantResearchJobRepositoryTest`、`QuantResearchJobServiceTest`、`QuantResearchBacktestControllerTest`、`QuantTradingServiceTest`、`QuantServiceClientTest`。`mvn -B -ntp -o -f pom.xml -DskipTests package` 通过，JAR 为 `63,988,054` 字节、SHA-256 `123e9fcc93fc79288ee951c5d9cea482982268a57f15bb8142cfb4f437729170`。
- 最终全量后端尝试（隔离副本、含 `release/`）为 `Tests run: 1087, Failures: 2, Errors: 1, Skipped: 4`：两项 `AuthIntegrationTest` 失败来自并行改动后的 `QuantLiveService.start` 三参数调用与其旧两参数断言不一致；一项 `AutonomousResearchMigrationTest` 错误来自隔离副本所缺其他编号夹具路径。均与 23 无关，23 专项无失败，未把该次结果标成全量通过。
- 迁移 `V12_23__quant_research_job.sql` 在隔离 H2 2.3.232 `MODE=MySQL` 文件库连续执行两次成功，三张表均可查询；真实 MySQL 8.4 迁移/重启仍未执行。Compose 合并配置已验证：新增 `research-quant` 无宿主端口、`readOnly=true`、`cap_drop=[ALL]`、仅内部 `expose 8091`、未注入任何 OKX/密钥字段；原 `quant` 仍保留 `127.0.0.1:8091:8091`。
- 最终发布候选已由 `scripts/package-v12-23.mjs` 重建到 `output/releases/v12-23-backtest-20261218/`，替换上文临时包哈希：包内 `1008` 个文件、共 `77,980,691` 字节，`SHA256SUMS` 覆盖其余 `1007` 个文件并逐项复算一致。JAR SHA-256、迁移 SHA-256 同上；构建输入摘要 `031a7c79811dc81ac7f9597fd8c335716eefafe0f49bbe31c66d99a5a61820b2`；`runner.py` SHA-256 `bc05d048f12fb2791cffcdbeb69f649bd65bb5c7a30bca9d1c10480b6d37134b`；`manifest.json` SHA-256 `2a0e65e28d8998317bcc388244b02dfb68e9c6d75d2cf72d84233139c838b38c`；`SHA256SUMS` SHA-256 `2c769416516d10b84b2ceac11f1d1408fc3cc85277801d6a16d015cf48567249`。
- 最终包新增 `build-context/{backend,frontend,research-quant}`、完整 JAR/前端产物、迁移、Compose、配置样例、RUNBOOK、fail-closed `release.sh`、本机测试/构建/迁移/Compose 证据；不含真实 `.env`、凭证、业务库或账户数据。`release.sh plan` 在最终包上只读通过；`release.sh check` 在校验 1007 个文件后明确以 `BLOCKED: Docker daemon is not available` 退出 1，未取得镜像 ID/摘要、未做隔离 `apply/verify/rollback`，因此 `status=CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false` 保持不变。
- RUNBOOK 补齐最终 50 项 Java、23+41 项 Python、12+17 项前端与迁移/Compose 证据后，最终包为 `77,981,179` 字节；`manifest.json` SHA-256 `7b37ec84610c6896072acf5ea28d713890ec3f2fb181e3f3b0aa8d2734582733`，`SHA256SUMS` SHA-256 `29ec177b9ff4719518de34b1f664c7bb1701b8f63bd55084f72bbeebd7fcc8d2`；1007 个校验目标再次全部一致，构建输入摘要与 JAR 摘要不变。

## 2026-12-19 · 16A · 收益页前端加载

### 范围与边界

- 只执行 `16A` 的收益页前端加载修复；未访问服务器或交易所，未部署、未推送，也未修改交易、后端或后续编号实现。
- 使用本地替身、回环生产服务器和本机 Chrome 回归；没有把本地验证标成服务器或真实账户验收。

### 实现

- `QuantIncomePanel.vue` 不再等待三个请求的 `Promise.allSettled` 后才渲染基础金额。基础 `/income` 响应通过现有环境、账单截止、金额公式与对账校验后立即更新，按钮加载态也随基础响应结束。
- 在 `incomePanel.ts` 新增可单测的收益加载控制器。`strategy-income` 与 `income-attribution` 独立请求、独立维护 `idle/loading/ready/error` 状态；单个辅助失败只显示对应区块提示，不清空基础收益或其他区块。
- 辅助结果回写前复核账单 `asOf`、环境、Scope、请求版本与当前会话；迟到、切换前、错截止、错环境或会话失效的数据不会挂到新概要。断开、环境/会话切换和组件卸载会取消请求并清理全部状态。
- `item15.test.mjs` 保留冻结金额基线和既有 TypeScript 响应校验，新增 7 项加载控制器/竞态用例。新增 `checkIncomeLoading16A.mjs`，并接入 `runBrowserTests.mjs`。

### 验证命令与实际结果

```text
node --test tests/item15.test.mjs
tests 11, pass 11, fail 0

node scripts/checkIncomeLoading16A.mjs
4 个本地浏览器场景通过：
base-first-auxiliary-pending / auxiliary-failure-isolated /
environment-switch-old-response / logout-relogin-stale-response

npm run build
Vite 7.3.8 build success (888 modules)
```

- 浏览器夹具只连接 `127.0.0.1`，并阻止非回环请求；上述场景连续运行两次均通过，结果位于 `output/playwright/v12-16a-income-loading/results.json`。
- `npm run typecheck` 未报告 16A 文件错误，但被工作区既有 `src/utils/marketState.ts:105` 的 `string | null | undefined` 类型错误阻断。
- 前端全量为 `tests 560, pass 542, fail 18`；18 项失败集中在既有 `item17.test.mjs`、`phaseTwo.test.mjs` 和 `researchSubscription.test.mjs`，与 16A 修改文件无关，不能标作全量通过。
- 完整 `npm run test:browser` 的既有 `checkV12Modules.mjs` 在等待 `.chart svg` 时失败；随后同一命令中的 16A 四个场景仍执行并通过。入口保留非零退出码，没有掩盖既有失败。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 基础先到与辅助挂起 | 本机已验证 | 控制器单测与回环浏览器均证明辅助未完成时基础净收益立即显示且按钮可刷新 |
| 辅助失败隔离 | 本机已验证 | 策略 502 时基础金额保持、归因继续显示，页面无全局 alert |
| 截止/环境/会话/请求版本串扰 | 本机已验证 | 控制器竞态单测及环境切换、退出重登浏览器场景均通过 |
| 既有 TypeScript 安全校验与冻结金额 | 本机已验证 | 11 项 `item15` 通过；完整类型检查另有既有 `marketState.ts` 错误 |
| 全量前端/浏览器回归 | 未通过（非 16A） | 前端 542/560；既有浏览器图表场景超时；16A 定向测试均通过 |

## 2026-12-19 · 11 · 紧急风险保护

### 范围与边界

- 只实施编号 `11`；只修改紧急保护服务、对应后端测试和本任务日志，未修改后续编号功能、前端、交易执行门禁或策略生命周期实现。
- 全部验证使用 H2 MySQL 模式、Mockito 本地替身和本机已有编译依赖；未连接真实 OKX DEMO/REAL、服务器或业务数据库，未发真实请求、部署、提交或推送。

### 实现

- 保护预览摘要改为稳定范围快照：环境、账户、规范化并排序的去重范围、范围内持仓的品种/持仓方向/方向/数量/保证金模式、受影响策略实例、范围内归属开仓单（含订单标识、归属、方向、开平仓/持仓方向、状态、数量与成交量）、只减仓单的身份归类及人工单的排除边界。行情价格、订单价格、浮盈、账户估值、更新时间与连接状态/消息不再进入摘要；数值采用规范化十进制文本，数组和身份键固定排序。
- 人工单与只减仓单继续排除在撤单集合之外；待核对恢复以“先持久化有效保护锁，再发送撤销请求”的顺序执行。仓位数量、订单标识、归属、方向、范围、环境或账户变化仍返回 `409` 并要求重新预览。
- 恢复不再使用“404 满 10 秒”作为解除条件。查询或撤销返回 `404`、其他超时/异常、缓存中的非撤单状态（包括 `ALLTRADED`）均继续保留待核对；仅在拿到可信 `CANCELLED` 回执并持久化后解除保护，人工恢复确认与实盘 `confirmReal` 独立确认保持不变。
- 待核对期间保护仍为 `active=true`、`pendingReconcile=true`；启动新策略和策略提交 `OPEN` 意图继续被拦截，只减仓/平仓路径保持开放。

### 验证命令与实际结果

```text
# 主仓目标 Maven 命令（当前被其他并行在途源码阻断）
mvn -B -ntp -o -f backend/pom.xml \
  "-Dtest=QuantEmergencyServiceTest,QuantLiveServiceTest#pendingEmergencyProtectionBlocksStartupAndOpeningButAllowsReduceOnlyClose" test

# 结果：BUILD FAILURE，尚未进入本项测试
# 编译错误位于并行改动的 AiCallLedger、AiCallSchema、AutonomousResearchService、
# QuantStrategyCompetitionService，以及当前 QuantLiveService 依赖的未同步类型；
# 本项修改文件未出现在编译错误中。

# 隔离验证当前 QuantEmergencyService 与当前测试源码
cd backend
$verify = 'target\item11-verify-final3'
$cp = 'target\coinscope-api-0.0.1-SNAPSHOT.jar.original;' +
      (Get-Content -LiteralPath 'target\classpath-test.txt' -Raw).Trim()
javac --release 21 -encoding UTF-8 -cp $cp -d $verify `
  'src\main\java\com\stockvision\quant\QuantEmergencyService.java' `
  'src\test\java\com\stockvision\quant\QuantEmergencyServiceTest.java' `
  'src\test\java\com\stockvision\quant\QuantLiveServiceTest.java'
$runCp = "$verify;$cp"
java -jar 'target\junit-platform-console-standalone.jar' execute `
  --class-path $runCp `
  --select-class com.stockvision.quant.QuantEmergencyServiceTest `
  --select-method 'com.stockvision.quant.QuantLiveServiceTest#pendingEmergencyProtectionBlocksStartupAndOpeningButAllowsReduceOnlyClose'

# 结果：12 tests found / 12 successful / 0 failed
# QuantEmergencyServiceTest：11/11
# pendingEmergencyProtectionBlocksStartupAndOpeningButAllowsReduceOnlyClose：1/1
```

- 11 项紧急保护专项覆盖：价格/浮盈/刷新时间变化仍可确认、范围大小写与重复规范化排序、仓位数量变化、订单方向/标识/归属变化、环境与账户变化、预览过期、重复确认幂等、先落保护锁再撤单、人工单与只减仓单排除、撤销 404 超过 10 秒、无回执查询 404、进程重启恢复、最终 `CANCELLED` 对账成功、`ALLTRADED` 不静默解除、实盘独立确认。
- 当前 `QuantLiveService` 源码因工作区其他并行改动无法独立编译；门禁定向测试使用当前测试源码与已构建的本地依赖类运行并通过。待并行依赖恢复后，应重跑上面的主仓 Maven 命令。

### 仍待实测项

- 等待当前工作区其他并行源码完成后，重跑完整后端编译和 `QuantEmergencyServiceTest` + 待核对门禁定向 Maven 测试，并视需要运行全量后端测试。
- 用真实 OKX DEMO/REAL 返回形态核验撤单/查询 404、最终 `CANCELLED`、延迟回执与重启后的对账持久化；本轮按任务边界未发真实请求。
- 在真实 MySQL 与部署进程重启场景复核持久化锁和待核对恢复；本轮仅用 H2 MySQL 模式与本地替身。
- 未做操作员页面或浏览器端到端实测；本轮只验证服务层状态、锁定顺序、恢复与门禁行为，且未部署或推送。

## 2026-12-19 · 16 · 交易成本（成交归属与方向核对修复）

### 范围与边界

- 只执行编号 `16` 的修复：只改 `QuantIncomeService.java`、`QuantIncomeCostTest.java`、`tradeCosts.ts`、`QuantCostAnalysisPanel.vue` 与其测试 `item16.test.mjs`，未触碰 16A/16B 或其他编号实现。
- 全部验证使用本地 Mockito 替身与本地静态数据；未连接真实 OKX DEMO/REAL、服务器或业务数据库，未发真实请求、未部署、未提交或推送。
- 保留既有未提交修改；第 15 项净利润口径（账单实收实付，估算只做分析、不再次扣减）与首次到达盘口引用保持不变。

### 实现

- `matchFill` 的订单回退改为先做一次性归属分配 `allocateFills`：先按 `billId` 精确匹配并占用成交；只有未被占用、且 `billId` 为空的成交才进入订单回退，每笔成交按 `tradeId` 最多消费一次。
- 订单回退不再接受“同一订单的多笔账单共用一笔成交”：第二笔账单保留已确认的实际账单金额，`fillMatched=false`、`estimated=null`，原因为 `FILL_ALREADY_ALLOCATED`；同一订单存在多笔候选成交时给出 `FILL_ASSIGNMENT_AMBIGUOUS`。
- `side` 改为只按账单事件 `subType` 推导，不再用成交方向回填账单方向；`fillDirection`、`intentDirection`、`positionEffect` 分别独立解析，未知方向编码返回 `UNKNOWN` 并阻断核对与估算。
- `reconciled` 增加方向与开平校验：账单事件方向必须与成交方向一致、开平含义必须可确认、持久化意图的方向/开平必须一致；不一致时 `reconciled=false`、`estimated=null`，分别给出 `SIDE_UNKNOWN`、`SIDE_CONFLICT`、`POSITION_EFFECT_UNKNOWN`、`POSITION_EFFECT_CONFLICT`。
- `IntentIndex.find` 增加 `clientOrderId` 冲突拒绝：按 `orderId` 命中但 `clientOrderId` 不一致时视为未归属，按 `ORDER_INTENT_NOT_FOUND` 处理；同名订单存在不同意图时继续判为歧义。
- `tradeCosts.ts` 新增校验：`reconciled=true` 时 `side` 与 `positionEffect` 不得为 `UNKNOWN`；`QuantCostAnalysisPanel.vue` 补齐新原因码中文说明。
- `QuantIncomeCostTest` 新增 10 项回归：两账单一成交不重复消费、精确 `billId` 优先、合法一对一订单回退、账单/意图买入而成交卖出、未知方向编码、开平冲突、`clientOrderId` 冲突、多意图歧义、乱序成交、IOC 退出正常样例。

### 验证命令与实际结果

```text
# 主仓 Maven 当前被并行在途源码阻断（结果与本项无关）
mvn -B -ntp -o -f backend/pom.xml "-Dtest=QuantIncomeCostTest" test
# BUILD FAILURE：AutonomousResearchService、QuantEmergencyService、
# QuantStrategyCompetitionService 为本轮并行改动，未进入本项测试

# 隔离编译：仅本项相关主源码 + 依赖 + QuantIncomeCostTest，javac 21
javac ... QuantIncomeService.java QuantLiveRepository.java OkxTradingGateway.java ... QuantIncomeCostTest.java
# exit 0

# 隔离执行真实 JUnit 5 用例（junit-platform-launcher）
java -cp ... Runner com.stockvision.quant.QuantIncomeCostTest
# tests found 22 / successful 22 / failed 0

cd frontend
node --test tests/item16.test.mjs
# tests 12, pass 12, fail 0

npm run typecheck
# vue-tsc --noEmit -p tsconfig.json，exit 0

npm test
# tests 578, pass 578, fail 0

npm run build
# Vite 7.3.7 build success（built in 15.58s）
```

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 两账单一成交只消费一次 | 本机已验证 | 1 笔成交、1 次匹配、1 次估算；另一账单 `FILL_ALREADY_ALLOCATED` |
| 精确 `billId` 优先 | 本机已验证 | 精确匹配先占用成交，回退只看未被占用且无 `billId` 的成交 |
| 合法部分成交与一对一订单回退 | 本机已验证 | 两笔带 `billId` 部分成交与单账单缺 `billId` 均正常核对 |
| 方向/开平/意图分别核对 | 本机已验证 | 方向冲突、未知方向编码、开平冲突、`clientOrderId` 冲突、意图歧义均不估算 |
| 乱序与 FOK/IOC 正常样例 | 本机已验证 | 乱序成交按 `billId` 各自归档；FOK_ENTRY 与 IOC_EXIT 均产出估算 |
| 成本不重复扣除 | 本机已验证 | `includedInActualNet=false`，`netAfterFee` 保持账单实收实付 |
| 前端展示校验 | 本机已验证 | `item16` 12/12、typecheck、全量 578/578、构建通过 |
| 主仓完整 Maven 编译/全量后端测试 | 未执行 | 并行在途源码（自动驾驶/紧急保护/策略竞争）编译失败阻断，与本项文件无关 |
| 真实账单与真实成交复核 | 未核验 | 本轮按边界只用本地替身 |

## 2026-12-19 · 07 · 支撑阻力（窗口先选后校验）

### 范围与边界

- 只做编号 `07`。只修改支撑阻力计算、前端区域工具与对应测试，另加一个纯 JS 摘要工具和两处调用点传参；未改其他编号功能、未部署、未提交、未推送。
- 全部验证只用本机已有依赖与本地夹具；未请求 OKX 私有接口、未连接服务器或业务库、未下单或启用策略。

### 根因（先复现再改）

- `WorkbenchStructureCalculator.calculate` 原先遍历**全部**传入 K 线，只要任意一行价格/成交量无效、时间未对齐或重复冲突就直接拒绝，之后才截取末 61 根。`CandleOutlookService` 每次返回最多 200 根已收盘 4H（`WINDOW=200`、`MAX_PAGES=3`），因此窗口外一根零量 K 线就会让整条 4H 结构观察被拒。
- 改前复现（隔离 `javac`，同一夹具）：62 根连续线只有最早一根零量、截止 `62×4H` → `analysis=null`，原因 `4H K 线价格或成交量无效。`；同一末 61 根 → 成功，摘要 `ff5309e8f69048f4a4876904f605cd5be3230f4e9b5fdec6a74a9b6675c04607`，`atr=8.162057675794243`。前端本来就先切片后校验，所以可成功——两端不一致。

### 实现

- 后端改为**按截止时间先选定 61 根窗口**：窗口起点 `cutoff-61×4H`、终点（信号 K 线开盘）`cutoff-4H`，只在 `[起点, 终点]` 内做校验；窗口外的历史、形成中/未来、时间无法解析的行一律不参与。
- 窗口内规则保持不变：价格/成交量非正或非有限 → 非重试拒绝；时间未对齐 → 非重试拒绝；同时间不同内容 → 非重试拒绝；同时间完全相同 → 幂等保留；缺根 → 可重试 `连续已收盘 4H K 线不足 61 根，等待补齐。`。`byTime.size()==61 且 firstKey==窗口起点 且 lastKey==cutoff-4H` 同时充当连续性与收盘检查。
- `Analysis` 增加 `inputStartAt` / `inputBars` 作为窗口输入摘要；`inputDigest` 的规范化文本未变（仍只覆盖窗口内 61 根），所以同一窗口的摘要与改前逐字节相同。
- 前端 `structure4h.js` 同步为同一按截止时间锚定的窗口（由 `asOf` 取最近完整 61 根），窗口内校验规则与后端一致，并新增 `inputDigest`（与后端同一规范化文本的 SHA-256，`instId` 作为可选参数，缺省空串）。
- 新增 `frontend/src/utils/sha256.js`：同步纯 JS SHA-256，浏览器可用（`crypto.subtle` 是异步的，会破坏现有同步调用）。
- `MarketChart.vue` 传入 `props.instId`，`aiSnapshot.js` 的 `publicStructure` 增加 `instId` 透传，使前端摘要与后端写入 `input_digest` 的摘要同窗可直接比对。
- 检查 `CandleOutlookService` 后**未修改**：它把 3 页倒序结果并入 `TreeMap`，已按时间去重排序，冲突重复与对齐异常在其内部直接 502，零量不拦截。也就是说 07 的缺陷出在“200 根全量校验”，不在取数；其整条技术面的数据完整性门禁属于其他编号，本轮不动。

### 验证命令与实际结果

```text
# 主仓 Maven（当前被并行在途源码阻断，未进入本项测试）
mvn -B -ntp -o -f backend/pom.xml "-Dtest=WorkbenchStructureCalculatorTest" test
# 结果：BUILD FAILURE，编译错误只出现在 com/stockvision/quant 的
# QuantLivePortfolio、QuantLiveRepository、QuantStrategyLifecycleService；
# 本项涉及文件用 javac 单独编译均通过（见下方）。

# 隔离验证（工作目录 backend，使用仓内已存在的依赖清单与 JUnit 控制台）
$cp = (Get-Content 'target\classpath-test.txt' -Raw).Trim()
$verify = 'target\item07-verify'
javac --release 21 -encoding UTF-8 -nowarn -d "$verify\main" `
  'src\main\java\com\stockvision\crypto\Candle.java' `
  'src\main\java\com\stockvision\crypto\WorkbenchStructureCalculator.java'
javac --release 21 -encoding UTF-8 -nowarn -parameters -cp "$verify\main;$cp" `
  -d "$verify\test" 'src\test\java\com\stockvision\crypto\WorkbenchStructureCalculatorTest.java'
java -jar 'target\junit-platform-console-standalone.jar' execute `
  --class-path "$verify\main;$verify\test;$cp" `
  --select-class com.stockvision.crypto.WorkbenchStructureCalculatorTest

# 结果：6 tests found / 6 successful / 0 failed

# 下游消费者（同法，-sourcepath src/main/java）
javac --release 21 -encoding UTF-8 -nowarn -parameters -cp $cp -sourcepath 'src\main\java' `
  -d "$verify\consumer" 'src\test\java\com\stockvision\crypto\PriceBehaviorEvaluatorTest.java' `
  'src\test\java\com\stockvision\crypto\WorkbenchOpportunityServiceTest.java'
java -jar 'target\junit-platform-console-standalone.jar' execute `
  --class-path "$verify\consumer;$cp" `
  --select-class com.stockvision.crypto.PriceBehaviorEvaluatorTest `
  --select-class com.stockvision.crypto.WorkbenchOpportunityServiceTest

# 结果：17 tests found / 17 successful / 0 failed（6 + 11）

# 价格行为研究（复用同一计算器与摘要）
javac --release 21 -encoding UTF-8 -nowarn -parameters -cp $cp -sourcepath 'src\main\java' `
  -d "$verify\research" 'src\test\java\com\stockvision\crypto\PriceBehaviorResearchServiceTest.java'
java -jar 'target\junit-platform-console-standalone.jar' execute `
  --class-path "$verify\research;$cp;src\main\resources" `
  --select-class com.stockvision.crypto.PriceBehaviorResearchServiceTest

# 结果：6 tests found / 6 successful / 0 failed（缺 src\main\resources 时会报迁移脚本缺失）
```

```text
cd frontend
node --test tests/structure4h.test.mjs        # 5 tests / 5 pass
node --test tests/aiSnapshot.test.mjs tests/workbench.test.mjs   # 18 tests / 18 pass
node --test tests/*.test.mjs                  # 561 tests / 558 pass / 3 fail
npm run build                                 # 通过
npm run typecheck                             # 通过
```

- 全量前端 3 个失败均为既有且与本项无关：`phaseTwo.test.mjs` 的 same-period gap、weekly forming（均为 `marketFrame` 部分帧/形成中逻辑）、`researchBacktest.test.mjs` 的一项。用改动前的 `structure4h.js`（取自 `output/releases/v12-31-.../build-context`）复跑 `phaseTwo`，同样 11 通过 3 失败，失败项一致。
- 新增用例覆盖同一窗口的 61 / 62 / 200 根、窗外零量（复现用例）、窗外非法价、窗外未对齐与冲突重复、不可解析时间、未来与形成中数据、窗内零量、缺根、窗内冲突重复、窗内未对齐，以及完全重复的幂等。两端对同一夹具都断言同一摘要常量 `ff5309e8…`，该常量由 `node:crypto` 独立算出，`sha256('abc')` 另与标准向量比对。
- 后端隔离验证合计 29 项全过：`WorkbenchStructureCalculatorTest` 6、`PriceBehaviorEvaluatorTest` 6、`WorkbenchOpportunityServiceTest` 11、`PriceBehaviorResearchServiceTest` 6；后两者含 `MATCHED` 重建摘要断言，证明同窗摘要未变。

### 算法版本与兼容影响

- **版本号保持 `zones-v1`，未提升**。区域算法（Wilder ATR、枢轴聚类、区域上下界、触发/失效/目标与计划）逐字未改；`inputDigest` 的规范化文本与所覆盖的 61 根也未改，因此改前已接受的任意输入，改后结果与摘要完全一致（见 `sameWindowKeepsOneResult...` 与 `PriceBehaviorEvaluatorTest` 的 `MATCHED` 断言）。
- 若提升版本号：`Workbench.vue` 的 `validObservation` 写死了 `'zones-v1'`，会让全部已存观察在前端被判无效；`PriceBehaviorResearchService` 的幂等键 `"schedule|zones-v1|..."`、`AuthIntegrationTest` 的模拟响应也要同步改。按“只做 07”与最小影响，选择不提升版本。
- 需明确的语义变化：版本号相同但**接受范围**变了——旧版因窗口外异常行而拒绝的截止点，现在会成功，且结果等同于只喂那 61 根。已入库的旧 `REJECTED` 观察不会被改写（`WorkbenchOpportunityService` 只重试 `UNAVAILABLE`），只有新的 4H 截止点受益。
- 摘要仅覆盖窗口内数据，因此窗口外新增/修改历史不会改变既有截止点的摘要；“新增未来 K 线不改写旧判断”继续成立。

### 仍待实测项

- 主仓 `mvn test` 待并行在途的 `QuantLivePortfolio`、`QuantLiveRepository`、`QuantStrategyLifecycleService` 修复后重跑；本轮用隔离 `javac` + 仓内 JUnit 控制台验证，`target\item07-verify` 为临时产物。
- 未用真实 OKX 4H 历史复验零量 K 线的实际出现频率与影响面；本轮只用本地夹具。
- 已入库旧 `REJECTED` 记录是否需要回补重算属编号 08/发布决策，本轮未处理；未部署、未推送。

## 2026-12-19 · 16B 专项修复 · 迟到认证与 SSE EOF

### 范围与实现

- 只修复 `16B` 的两个复核缺口，未访问服务器、真实账户或交易所，未部署、未推送，也未自动重试任何写操作。
- 在 `authSession.js` 增加内存会话世代号：登录、账号切换、同账号重新登录/CSRF 轮换及会话清理会推进世代；普通同会话刷新不推进。`api.js` 请求拦截器把世代写入 `X-Session-Generation`，401/403 副作用执行前后均核对发起请求的世代，403 的安全会话检查即使跨异步等待也不能清除后来建立的新会话。
- `researchSubscription.ts` 为 fetch SSE 固定创建时的账号与世代，并在连接、事件接收和 401/403 处理前后核对；默认 403 安全刷新在刷新前后均检查当前世代。旧账号、旧世代或同账号重登前的迟到认证失败只停止旧订阅，不清理当前会话；当前会话失效仍按原逻辑退出。
- `sseParser.ts` 在 EOF 仅把缓冲中剩余的单 CR 作为完整空行消费，完整 CR-only 末事件可以派发；仍有字段的半帧继续丢弃。LF、CRLF、CR 三种换行及跨 chunk 的 CRLF 保持支持，`Last-Event-ID`/sequence 续读和无 ID 去重行为未改。
- 补充 `auth.test.mjs`、`researchSubscription.test.mjs`：旧世代迟到 401/403、403 等待期间建立新会话、同账号重登/CSRF 轮换、当前会话失败、CRLF 跨 chunk、CR-only EOF 末事件和 EOF 半帧；现有写请求测试继续证明失败只发生一次、不会重放。

### 验证命令与实际结果

```text
node --test tests/auth.test.mjs tests/requestTransport.test.mjs tests/researchSubscription.test.mjs
tests 46, pass 46, fail 0, skipped 0

npm run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm run build
Vite 7.3.8 transformed 888 modules
build success

npm test
tests 578, pass 577, fail 1, skipped 0
```

- 全量测试唯一失败为既有并行改动区的 `frontend/tests/workbenchOpportunities.test.mjs` 中 `observation contract requires a deadline and expires at or after that instant`，不在本轮 16B 文件范围内，未修改该测试或相关实现。
- 本轮只使用本地 Node stub、固定响应、内存会话和本地构建；未连接真实研究任务服务、真实登录会话或生产代理，也未做浏览器、镜像、隔离部署或回退验证。

## 2026-12-19 · 25 复核修复 · 多因子融合双侧成本与子集归因

### 范围与实现

- 只修复 `25`；仅使用本地夹具、临时 Java 输出目录和现有 Maven/Surefire 依赖，未访问真实数据库、服务器、凭证或交易所，未部署、下单、撤单、调杠杆或启用策略，未改写其他并行编号文件。
- `quant/multifactor_fusion.py` 将当前算法升级为 `multi-factor-fusion-v2`：策略腿成本改为 `|w| × (开仓费率 + (1+r) × 平仓费率)`，基准使用相同开平费率和开平名义金额口径；单因子、融合和逐一移除组共用同一 `_evaluate`。固定研究假设为开、平各 10 bps，不含资金费；结果同时记录 `costModel` 和 `conditions` 中的费用来源、口径、敞口时点、资金费标记及适用范围。
- 逐一移除改为两类独立量：`leaveOneOutDelta`/`subsetContribution` 仅在相同 `sampleIndex`、相同实际交易品种集合且长/短/总/净敞口一致（数值容差 1e-12）的子集复算逐期净收益差；`groupStrategyDelta` 是融合整组减移除整组净收益，`coverageAndSkipDelta = groupStrategyDelta - subsetContribution`，并保存匹配、复算和跳过期数。覆盖、跳过或敞口不等不再混入因子子集贡献；没有任何可比子集时 `comparable=false`，不把零值当成“无增量”。
- 保留 `multi-factor-fusion-v1` 旧公式复核入口，继续按策略仅退出侧、基准两侧计算，并附带 `legacyLimitations` 与 `notCurrentAlgorithm=true`。历史数据库行不重算、不改写；Java 新任务使用 v2，完成时写入服务返回且已校验的实际版本来避免误标；前端保留报告实际版本，旧 v1 报告展示旧公式限制，并拒绝任务与结果版本不一致。
- Vue 页面明确显示“固定研究假设（非交易所账单）”、开平基点、是否含资金费及“策略、基准、单因子、逐一移除全部组”，并分列“同 subsets 贡献”“整组策略差额”“跳过 / 覆盖差额”。

### 手算与验证

```text
$env:PYTHONPATH='E:\javaproject\real-time-quotes\quant'
py -m unittest quant.tests.test_multifactor_fusion quant.tests.test_factor_scan quant.tests.test_fusion
Ran 48 tests
OK (skipped=12；旧重依赖用例因本机未安装 vnpy/VectorBT/Nautilus/Qlib 跳过)

node --test tests/fusionExperiment.test.mjs
tests 6, pass 6, fail 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

Java 改动类隔离编译后：
mvn ... -Dtest=QuantFusionExperimentServiceTest,QuantFusionExperimentControllerTest surefire:test
Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
```

- 缺省 4H 夹具首期手算：v2 策略成本与基准成本均为 `0.002002405406`；v1 策略为 `0.001002405406`、基准为 `0.002002405406`，与提示中约 `0.0010024` / `0.0020024` 的偏差一致。
- 跨语言契约复核：把 Python 实际生成的 v2 报告写入临时 JSON 后交由 Vue `normalizeFusionReport` 解析，得到 v2、7 个完整分组、开平名义口径、非零子集贡献和零覆盖差额，未用人工构造的浏览器替身代替真实 Python 输出。
- 零收益多空各 0.5：开平总名义 2、10 bps/边，策略和基准成本均为 `0.002`，基准增量 `0`。涨跌例（多 `+1%`、空 `-0.2%`）：策略成本 `0.002004`、基准成本 `0.002004`、基准增量 `+0.006`；反向例（多 `-1%`、空 `+2%`）：双侧成本 `0.002005`、基准增量 `-0.015`。
- 回归覆盖缺数不插值、双常数因子无横截面信号、异覆盖/跳过期拆账（构造例：同期匹配 2 期、同等敞口复算 1 期，子集贡献 `0.01`、整组差 `0.05`、覆盖与跳过差 `0.04`）、负增量、旧 v1 限制、固定条件不可覆盖、未调用 `LIVE` 且忙碌时返回 429。
- Java 专项覆盖 v2 版本落库和结果版本一致、持久化 v1 任务与旧结果重开时不被改写、缺 `costModel`/归因证据时以 `HTTP_502` 失败且仍可重开；完整仓库 Maven 编译仍被并行区域既有错误阻断，未把隔离专项声称为全量后端通过。
- 前端全量当前为 `578` 项、`577` 通过、`1` 失败；唯一失败仍是并行区域 `workbenchOpportunities.test.mjs` 的观察契约断言，未修改该区域。未做浏览器、真实 MySQL 重开、发布或实盘验证。

## 2026-12-19 · 修复 05 · 工作台行情合约和周期错配

### 范围与根因

- 只修 `05` 的四市场历史行情归属；使用本地夹具和临时隔离编译，不部署、不推送、不读取真实凭证，不访问服务器、业务库或 OKX。
- 原 `Workbench.vue` 只判断 `candles` 是数组，BTC 请求收到 `instId=QQQ-USDT-SWAP` 的有效 K 线仍会按 BTC 计算区域和本地计划；响应中的 `instId`、`bar`、来源计数、分页游标与可空告警也未形成严格契约。
- 全局 Jackson 配置为 `default-property-inclusion: non_null`，`CandleHistoryPage` 的 `nextBefore=null`、`warning=null` 会被省略，前端无法区分完整字段与缺字段。

### 实现

- `Workbench.vue` 新增规范化 `instId`/`bar` 归属校验：必须存在全部响应字段，规范化后的合约和周期必须与请求一致，来源只能是 `api`、`mixed`、`database`，API/归档数量之和必须等于 K 线数量且与来源相符，游标和 `hasMore`/`warning` 类型一致，非空 K 线的首个游标必须匹配最旧时间。缺字段、错合约、错周期和元信息矛盾都只清除该市场帧，其他三个市场继续刷新。
- 校验通过的帧保存规范化合约、周期、来源、API/归档数量、分页游标与 `hasMore`；不可用市场继续显示“行情不可用或缺少连续已收盘数据”，不进入区域、支撑阻力或本地观察计划。BTC 真实永续及 XAU/QQQ/SPY 代理说明保持不变。
- `CryptoMarketDataService.CandleHistoryPage` 使用 `@JsonInclude(JsonInclude.Include.ALWAYS)`，即使可空元信息为 `null` 也完整返回，响应继续携带归一化请求 `instId` 和实际 `bar`。
- `phaseTwo.test.mjs` 改为按请求返回各自合约与周期；分别覆盖规范化归属、错合约、错周期、缺标识及全部元信息字段、计数错配、单市场失败，以及错误行情触发后旧支撑阻力和计划被移除、其他三个市场仍更新。
- `CryptoMarketDataServiceHistoryTest` 增加响应归一化与完整可空元信息序列化回归，证明在 `NON_NULL` 的 Jackson 默认配置下九个字段仍全部出现。

### 验证命令与实际结果

```text
node --test tests/phaseTwo.test.mjs
tests 14, pass 14, fail 0, skipped 0

isolated javac + JUnit Launcher (release JAR as read-only dependency)
CryptoMarketDataServiceHistoryTest: tests 28, pass 28, fail 0, skipped 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0

npm.cmd run build
Vite 7.3.8 transformed 888 modules; build success

npm.cmd test
tests 578, pass 577, fail 1, skipped 0
```

- 直接 Maven 全量编译尝试被并行无关改动阻断：`AiCallLedger`、`AiCallSchema`、`AutonomousResearchService`、`QuantLiveRepository`、`QuantRobustnessRequest`、`QuantStrategyCompetitionService` 等共 23 处既有编译错误，因此改为从只读发布 JAR 提取依赖类，在临时目录编译本次相关源码与测试并运行 JUnit；未修改上述无关文件。
- 全量前端唯一失败仍为并行 08 区的 `workbenchOpportunities.test.mjs` 中 `observation contract requires a deadline and expires at or after that instant`；本轮 05 专项、类型检查和生产构建均通过，未改动该并行测试。
- 本轮仅验证本地夹具、组件脚本 VM、临时编译 JUnit、前端类型检查与生产构建；未做浏览器交互、服务器发布、真实 OKX 合约目录或真实 4H 收盘验收。未提交或推送 Git。

## 2026-12-19 · 修复 13 · OKX 模拟盘全流程证据

### 范围与判定

- 只修编号 `13`；仅使用本地 H2、Mockito、收入服务替身、前端 Node VM 和临时 Java 输出目录，未连接 OKX、提交订单、撤单、平仓、访问服务器、部署或推送，也未修改其他并行编号。
- `QuantSafetyService.evidence()` 将资料完整性与交易闭环拆开：顶层 `complete` 继续兼容但只代表完整开平仓闭环，另返回 `evidenceComplete`、`cycleComplete`、`closure`、`positionCheck`、`identity`、`evidenceIds` 和 `funding`。仅开仓、仅减仓未成交、部分退出仍可有完整已取得证据，但不会标为完整闭环。
- 证据按环境、账户、策略实例、合约、客户端请求号、交易所订单号、成交号和账单号绑定。每个 `PARTTRADED`/`ALLTRADED` 或有成交量的订单必须按订单号或请求号匹配到逐笔成交，成交量之和必须等于订单已成交量；任一订单缺成交、订单与成交冲突、未知/超时委托、退出未成交、开平成交量不一致或仍有归属剩余仓位都会阻止完整闭环。
- 归属仓位取策略实例对账结果中的 `sessionManagedNetContracts`，同时要求对账状态为 `MATCHED`、检查时间存在且剩余量为零；同合约交易所持仓仍单独保留。账单要求账户扫描完整、策略归因已对账、每笔成交都有非空 `billId`，且策略成交账单数与逐笔成交和去重账单号一致。
- `QuantStrategyIncome.report()` 增加 `fundingBillCount` 与 `fundingBillIds`，只把唯一归属持仓的资金费账单号写入对应策略。`QuantSafetyService` 提供 `MISSING`、`NONE_OCCURRED`、`ATTRIBUTED` 三态；缺失不能显示为零，有账单时保留编号和金额。
- `QuantExecutionEvidence.vue` 分开显示“已具备证据”和“完整开平仓闭环”，分列“证据缺口”与“待闭环项”，展示环境、账户、请求/委托/成交/账单编号、归属持仓核对及资金费三态。委托表只遍历 `orders`，不再拼接其 `exitOrders` 子集。`isEvidence()` 对新字段做 fail-closed 校验。

### 验证命令与实际结果

```text
javac + JUnit Platform Launcher（target/item13-compile，隔离替身）
QuantSafetyServiceTest: tests 17, pass 17, fail 0, skipped 0
QuantStrategyIncomeTest: tests 2, pass 2, fail 0, skipped 0

node --test tests/phaseThree.test.mjs
tests 6, pass 6, fail 0, skipped 0

npm run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0

npm run build
Vite 7.3.8 transformed 888 modules; build success

npm test
tests 578, pass 577, fail 1, skipped 0
```

- 后端六类证据场景覆盖仅开仓、单笔成交掩盖另一已成交订单、部分退出与只减仓未成交、完整退出但缺一笔账单、完整开平、仅拒单与无资料，以及资金费缺失/明确未发生/已归属；完整开平是唯一 `cycleComplete=true` 场景。
- 前端专项覆盖两个状态独立显示、订单与 `exitOrders` 同时出现时只渲染两份原始委托、资金费缺失与明确未发生文案，以及新闭环字段缺失时拒绝响应。
- 全量前端唯一失败是并行 08 区的 `workbenchOpportunities.test.mjs` 中 `observation contract requires a deadline and expires at or after that instant`，与本轮文件无关，未修改。直接 Maven 全量编译仍被并行区域的 `AiCallSchema`、`AutonomousResearchService`、`QuantStrategyCompetitionService` 等既有错误阻断，因此后端结论仅限改动类与测试的隔离编译和 JUnit 结果。
- 未做真实 OKX 模拟盘验收、页面浏览器截图或发布；当前没有真实请求、委托、成交、退出和账单编号，不能据此声称真实模拟盘闭环已通过。

## 2026-12-19 · 修复 06 · 多周期 K 线跨请求演进与工作台补齐

### 范围与实现

- 只处理 `06`；仅用本地行情替身，不请求真实交易所、不读取真实账户、不部署、不推送。
- `CryptoMarketDataService` 将“同一响应内重复行”与“跨请求缓存/上游快照”分开处理：`addCandles` 对同页矛盾继续返回 502；缓存与本次上游合并时，已确认行优先且双已确认值不同仍返回 502，未确认可合法演进（开盘价不变、最高价不降、最低价不升、成交量与成交额不减）或转为确认，后到的未确认旧快照不会覆盖已有较新/已确认数据。已收盘桶不再接受未确认演进。
- 响应来源计数只统计真正采用的本次上游行；被缓存保留的已确认或较新行继续计入本地来源，避免“API/本地”归属误报。周线沿用上海周一开盘对齐校验。
- `Workbench.vue` 移除仅按 `end` 命中就跳过历史请求的逻辑：周期不变时，60 秒轮询继续重试未补齐的最后一根已收盘 K 线并刷新形成中快照；`busy` 门控保留并发限频。
- 周期切换、页面隐藏和卸载统一调用 `cancelRefresh()` 中止旧请求并释放忙碌状态；所有异步回调同时校验当前 `job` 与 `AbortSignal`，旧周期响应不会覆盖新周期。形成中 K 线仍只用于展示，区域、守住率、信号与计划只使用已确认历史。
- 新增回归覆盖：未确认量价持续演进、最终确认、乱序回退、双已确认冲突、同页冲突、同周期缺口恢复、形成中快照更新、周期切换取消与限频、周线形成中演进及周线信号隔离。

### 验证命令与实际结果

```text
cd frontend
node --test tests/phaseTwo.test.mjs tests/workbench.test.mjs tests/weeklyChart.test.mjs
tests 22, pass 22, fail 0, skipped 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0

npm.cmd run build
Vite 7.3.8 transformed 888 modules
build success

npm.cmd test
tests 578, pass 572, fail 6, skipped 0

isolated javac + JUnit Launcher
CryptoMarketDataServiceHistoryTest: tests 28, pass 28, fail 0, skipped 0
```

- 全量前端 6 个失败均不在本轮 06 文件范围：`outOfSample.test.mjs` 5 项（数据字段与文案契约的并行改动）及 `workbenchOpportunities.test.mjs` 1 项；06 定向 22 项、类型检查与生产构建均通过。
- 直接 Maven 编译被并行无关源码阻断（`PriceBehaviorResearchService`、`QuantLiveRepository`、`QuantLivePortfolio`、`QuantStrategyLifecycleService` 等），因此使用隔离 `javac` + 仓内 JUnit Launcher 验证；未修改上述文件。
- 本轮仅验证本地夹具、组件脚本 VM、隔离 JUnit、前端类型检查与生产构建；未做真实 OKX 周线/4H 收盘联调、浏览器交互、部署或 Git 提交推送。

## 2026-12-19 · 修复 20A · FastAPI 独立研究服务

### 范围与边界

- 只修 `20A`；保留 `quant:8091`、`/live/*`、Java 交易路由、`compose.yaml` 与既有数据卷，不恢复旧影子账户，不访问服务器、业务库、交易所私有接口或真实凭证；未部署、交易、提交或推送 Git。
- 仅使用冻结夹具 `quant/tests/fixtures/btc-usdt-swap-4h-300.json`、本机隔离虚拟环境（`%TEMP%\coinscope-v12-20a-venv`，Python 3.14.5、FastAPI 0.138.0、Pydantic 2.13.4、Uvicorn 0.49.0）、回环 `/research` 与 `TestClient`/原始 ASGI 驱动；工作区其他并行改动未回退。
- 修改：`quant/research_v12/schemas.py`、`api.py`、`config.py`、`compare_legacy.py`、`quant/tests/test_research_v12.py`、`quant/Dockerfile.research-v12`、`release/v12-20a/compose.release.yaml`、`compose.isolated.yaml`、`config.example.env`、`release.sh`、`RUNBOOK.md`。

### 实现

- **K 线时间对齐**：`schemas.py` 改用 UTC 微秒整数（epoch 差值计算，不经浮点 `timestamp()` 与整秒截断）校验周期边界、相邻连续、最新已收盘与主/配对时间一致；保留 `confirmed=true`、恰好 300 根、配对根数与 BTC/ETH 配对规则。UTC 偏移表示等价时归一化后通过，500 毫秒偏移（首根、中间、尾根、仅主线）、配对半秒/一根错位均拒绝。
- **请求正文上限**：`api.py` 中间件在 FastAPI 模型解析前按实际读取字节计数；诊断路径保持明确 `2 MiB` 上限，其余任务入口使用 `ApiSettings.request_max_bytes`（`RESEARCH_REQUEST_MAX_BYTES`，发布默认 `524288`，范围 `4096–4194304`）。声明长度先快速拒绝，缺失 `Content-Length` 的分块请求仍逐块计数；声明长度小于实际正文、负长度、超限均拒绝，`413`/`400` 使用固定文案且不回显正文。发布 Compose 补齐 `RESEARCH_REQUEST_MAX_BYTES` 默认值，与应用默认一致。
- **诊断默认关闭与隔离闸门**：`DiagnosticsSettings` 默认 `enabled=false`；隔离启用时要求 `RESEARCH_V12_DIAGNOSTICS_TOKEN`（头 `X-Research-Diagnostics-Token`）并在模型解析前校验，未配置令牌时接口与 `/health/ready` 均失败关闭；`RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY` 默认 `1`（范围 `1–4`），超并发返回 `429` 并在 `finally` 释放。`compose.release.yaml` 不映射诊断令牌、不发布宿主端口、仅连接 `research-v12-internal`（internal）；`compose.isolated.yaml` 才映射 `127.0.0.1` 回环端口并强制注入诊断令牌；`release.sh` 增加发布/隔离形状校验与令牌头验收。
- **健康检查**：`quant/Dockerfile.research-v12` 与 `release/v12-20a/compose.release.yaml` 的容器健康检查统一由 `/health/live` 改为 `/health/ready`；依赖锁缺失或任一已安装版本失配时 `/health/ready` 返回 `503` 与 `compute=degraded`，容器健康状态随之失败关闭。

### 验证命令与实际结果

```text
# 20A 定向测试（隔离 venv，PYTHONPATH=integrations/vnpy-cta/runtime;quant）
...\python.exe -B -m unittest discover -s quant/tests -p "test_research_v12.py" -v
Ran 37 tests in 3.877s — OK（37 通过，0 跳过）

# 20B 既有回归（不提供隔离 MySQL，验证未受中间件/配置改动影响）
...\python.exe -B -m unittest discover -s quant/tests -p "test_research_v12_jobs.py" -v
Ran 16 tests in 0.024s — OK (skipped=14)
2 项 Worker 单元通过；2 项迁移、12 项 MySQL 任务测试因未设置独立 MySQL 8 测试实例跳过。

# 真实 uvicorn 子进程 vs 旧 stdlib /research（同一冻结输入）
...\python.exe -B quant/research_v12/compare_legacy.py
passed=true; frozen-300-closed 200/200 maxNumericDelta=0.0 mismatches=[]; auxiliary-missing 200/200 maxNumericDelta=0.0 mismatches=[]
readiness: UP, dependencies.ok=true, diagnosticsEnabled=true, diagnostics.state=ready

# 发布/隔离 Compose 有效配置（本机 Compose CLI，无需 daemon）
docker compose -f compose.yaml -f release/v12-20a/compose.release.yaml --profile research-v12 config --format json -> exit 0
ports=null; networks=[research-v12-internal]; diagnostics=false; requestMaxBytes=524288; maxConcurrency=1; hasToken=false; healthcheck=/health/ready
docker compose -f compose.yaml -f release/v12-20a/compose.release.yaml -f release/v12-20a/compose.isolated.yaml --profile research-v12 config --format json -> exit 0
ports=127.0.0.1:18100->8100; networks=[research-v12-internal]; diagnostics=true; tokenConfigured=true

# Shell / Docker
git-bash -n release/v12-20a/release.sh -> exit 0
bash release.sh plan --config ./release.env（临时副本+校验和，隔离项目与回环端口）-> exit 0
release override: no host ports, internal network only, diagnostics closed
docker build -f quant/Dockerfile.research-v12 -t coinscope-research-v12:v12-20a-local . -> exit 1
BLOCKER: docker daemon unavailable (npipe:////./pipe/dockerDesktopLinuxEngine)
```

- 新增/加强回归：500 毫秒偏移（首/中/尾、仅主线、主线+配对）、窗口边界 `observedAt` 精确收盘时刻、UTC `+05:30` 等价输入、配对错位；冻结行情默认上限接收与 4096 低上限 `413`；缺失 `Content-Length` 的分块超限与正常解析；声明长度小于实际字节、负长度；`413` 与 `422` 均不回显 sentinel；诊断默认 `403`、启用后缺令牌/错误令牌、无配置令牌、并发 `429` 与释放、旧 `1` 布尔值；版本失配 `503`；Dockerfile/Compose 健康检查与发布环境形状。
- 证据：`output/v12-20a/test-research-v12.log`、`test-research-v12-jobs.log`、`legacy-parity.json`、`legacy-parity-run.log`、`compose-config-excerpt.txt`、`compose-isolated-excerpt.txt`、`docker-build.log`、`docker-info.log`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 时间微秒对齐与边界回归 | 本机已验证 | 37 项 20A 测试全部通过；500ms、窗口首尾、UTC 偏移、配对不同步 |
| 诊断/任务请求上限与不回显 | 本机已验证 | 2 MiB / 524288 默认、4096 低上限、缺失长度分块、伪长度、原始 ASGI |
| 诊断身份、并发与可达范围 | 本机已验证（配置层） | 令牌 401/503、并发 429、发布仅内部网络无令牌、隔离回环端口；实际容器网络未运行 |
| 健康检查与 readiness | 本机已验证（源码+单测） | Dockerfile/Compose 均 `/health/ready`，版本失配 503；未实际启动容器观察健康状态 |
| 冻结行情与旧引擎对照 | 本机已验证 | 2 场景 200/200，`maxNumericDelta=0.0`，0 不一致 |
| 真实镜像、容器健康、隔离 apply/verify/rollback | 阻塞/待做 | Docker daemon 不可达；未构建镜像、未取得 imageId/digest、未运行容器 |
| 原 20A 发布候选包 | 未重新生成 | 旧包与旧 `release-plan.log`/`release-check.log`/`clean-copy.json` 为修复前证据，不能作为本次修复验收依据 |

状态：**20A 本机修复、37 项单测与旧/新冻结行情对照通过；镜像构建、容器健康检查实际运行与隔离演练因 Docker daemon 不可达待做，当前不可标为“可部署”。** 仅完成 20A。

## 2026-12-19 · 修复 27 · 策略竞争

### 范围与边界

- 只修复 `27`；复用本地 `candidate_workbench.compare`、H2/MySQL 模式研究任务表、租约/事件接口与前端契约测试。未部署、未启动真实策略、未提交订单，未访问服务器、真实账户或 OKX 私有接口，未推送 Git。
- 保留并行会话已有的 `QuantOutOfSampleService/Repository/Schema` 改动，未回写或修正并行 `26`；隔离验证副本只临时移除了 `QuantOutOfSampleSchema.initialize()` 中在 H2 下误判列不存在而重复 `ALTER` 的兼容探针，未将该临时改动带回主仓。

### 修复内容

- `quant/strategy_competition.py` 升级为 `v12-strategy-competition-2`：没有完整可信登记时仍允许请求，但固定标记 `ORDINARY_REPLAY_COMPARISON`、`ordinaryReplayOnly=true`、无冠军、无候选记录，轮次通过项只标 `REPLAY_RANKED`；完整登记必须绑定验证期、与之不重叠的保留期、每个候选唯一 ID/模板/参数/策略版本，以及绑定候选版本、版本号、窗口、输入与结果摘要的验证证据。直接由请求声明验证期/保留期拒绝；保留期 K 线、资金费时间、输入窗口与登记证据窗口均执行隔离校验。
- 引擎结果按冻结请求逐项核验候选集合、唯一 ID、模板、参数和策略版本；缺失、额外、重复、参数或版本漂移均失败关闭。允许同模板不同参数通过不同 `candidateId` 保持独立身份；额外 breakout 派生候选必须在请求中预登记为 `derivedKind=breakout-filter`，否则拒绝。基准和挑战者共用同一预算口径；支持最小 100 USDT 小资金、200 USDT 验证，输出 `budget.limited/smallCapital/deployedCapitalUsdt/ordersSubmitted` 与 `noQualifiedStrategy`；全部淘汰不产生冠军或记录。
- `QuantStrategyCompetitionService` 增加可选登记与受信 OOS 版本证据解析：只接受当前账户、`COMPLETED` 任务、`READY_FOR_HOLDOUT` 版本、匹配计划保留期、非保留开发窗口、输入/结果摘要与候选版本绑定。结果校验增加候选集合、参数、版本、冠军/合格状态、预算与登记窗口/证据一致性；未登记任务仍为普通回放且不得出现冠军或 `QUALIFIED`。
- `QuantResearchJobRepository` 新增按任务号/账户领取的 `claimOwned`，仅领取本次新任务或恢复当前旧任务；提交新任务不再把队列里的旧任务直接标失败。保留 `claimNext` 的租约超时重领与耗尽失败逻辑；新增恢复事件、租约释放，返回 HTTP `POST /{jobId}/resume`，实现只有服务实例重建后仍可重开旧任务队列。并发同幂等键提交等待单并发锁后复用已登记任务，不再争抢时直接丢弃。
- `QuantBacktestRequest` / `QuantRobustnessRequest` 增加仅在策略竞争调用中使用的 `minCapital` 重载，原 `/robustness` 默认 10000 USDT 门槛保持不变。
- `strategyCompetition.ts` 与 `StrategyCompetitionPanel.vue` 同步普通回放/已登记验证、`REPLAY_RANKED`、受限预算、无合格策略、证据绑定与任务恢复；普通回放不得解析出 `QUALIFIED`、冠军或候选记录，预算非零部署/关闭受限或未核验证据均拒绝。

### 验证命令与实际结果

```text
$env:PYTHONPATH="$env:TEMP\coinscope_pydeps;quant;quant\tests;integrations\vnpy-cta\runtime"
py -m unittest discover -s quant/tests -p "test_strategy_competition.py" -v
Ran 24 tests ... OK

py -m unittest discover -s quant/tests -p "test_candidate_workbench.py" -v
Ran 5 tests ... OK

py -m unittest discover -s quant/tests -p "test_competition_http.py" -v
Ran 4 tests ... OK

cd frontend
node --test tests/item27.test.mjs
tests 11, pass 11, fail 0
npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json
exit 0
npm.cmd run build
Vite 7.3.8 transformed 888 modules; build success
npm.cmd test
tests 578, pass 577, fail 1, skipped 0

# 隔离副本 %TEMP%\coinscope27-verify-e（仅本项相关源码与测试更新）
mvn -B -ntp -o -f %TEMP%\coinscope27-verify-e\backend\pom.xml \
  "-Dtest=QuantStrategyCompetitionServiceTest,QuantStrategyCompetitionControllerTest,QuantResearchJobRepositoryTest" test
Tests run: 26, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

- Python 覆盖：无登记普通回放无冠军；登记冠军只保留 `CANDIDATE_ONLY`；无窗口、直接窗口声明拒绝、登记窗口重叠拒绝、证据窗口/版本/摘要错引用拒绝、保留期 K 线及输入窗口泄漏拒绝；额外/缺失/重复候选拒绝；参数/版本漂移拒绝；同模板不同参数独立身份；额外派生候选未登记拒绝；200 USDT 小资金受限预算；全部淘汰无冠军/记录；旧基准、成本、样本、评分与引用回归。
- Java 覆盖：普通回放边界、同模板版本、受信 OOS 证据版本/窗口/摘要及候选版本绑定、错证据 422、新任务不使旧队列失败、服务重建后按冻结输入恢复旧队列与事件、并发同幂等键只执行一次并可查终态、仓库领取/租约重领/耗尽失败与终态重启可查。
- 跨语言契约：真实基础 `compare` 生成 `output/v12-27-fix-contract.json`（普通回放/200 USDT/无冠军）与 `output/v12-27-fix-registered-contract.json`（已登记验证/研究候选记录），均通过前端 `parseCompetitionResult`。SHA-256 分别为 `ec29a12b15b6b9362b0220fc673edfd00520f29a87a9aa262c5c202cb5595772`、`bdfeaa77ba9dfe31ecbcab92a709d253278f38749c85bcf0645d1f4cc996d896`。
- 证据日志：`output/v12-27-fix-python-{decision,workbench,http}.log`、`output/v12-27-fix-frontend-item27.log`、`output/v12-27-fix-frontend-typecheck.log`、`output/v12-27-fix-surefire/`。后端 15+5+6 项报告逐项为 0 失败。

### 阻塞与交付状态

- 主仓直接 Maven 编译仍被并行未完成的无关源码阻断（`AiCallSchema`、`AiGatewayService`、`AutonomousResearchStore`、`QuantLiveRepository`、`QuantOutOfSampleService` 等 10 处），因此后端结论限定为本项源码与测试在隔离副本的编译/JUnit 结果，不声称主仓完整构建或 JAR 通过。
- 前端全量唯一失败为并行 `workbenchOpportunities.test.mjs` 的固定日期边界测试（硬编码 `2026-12-15`，当前日期已过期），非本项文件；本项 11 项、类型检查与生产构建均通过。
- 未做真实 MySQL 进程重启、真实 OOS 证据联调、浏览器/截图、隔离部署、回退或 Git 提交推送；本轮仅使用本地替身。当前状态为“本机实现与定向验证完成，未部署、不可标为可部署”。

### 修改文件

- Python：`quant/strategy_competition.py`、`quant/candidate_workbench.py`、`quant/tests/test_strategy_competition.py`、`quant/tests/test_candidate_workbench.py`、`quant/tests/test_competition_http.py`。
- Java：`QuantStrategyCompetitionService.java`、`QuantStrategyCompetitionController.java`、`QuantResearchJobRepository.java`、`QuantBacktestRequest.java`、`QuantRobustnessRequest.java` 及对应 `QuantStrategyCompetition{Service,Controller}Test.java`、`QuantResearchJobRepositoryTest.java`。
- 前端：`frontend/src/utils/strategyCompetition.ts`、`frontend/src/components/StrategyCompetitionPanel.vue`、`frontend/tests/item27.test.mjs`。
- 证据与日志：`output/v12-27-fix-*`。

## 2026-12-19 · 04 · 当前持仓及订单

### 范围与边界

- 只实施 `04`，保留其他编号及并行会话的未提交改动；未访问服务器、业务数据库、真实凭证或 OKX 私有接口，未下单、撤单、平仓、部署或提交/推送 Git。
- 外层 `pending/history` 合并与本地回归全部使用 `OKXDemoGatewayTest` 的 loopback 网关替身、Mockito 与内存/H2 测试，不产生任何真实交易所请求。

### 实现

- `OkxTradingGateway.state()` 按网关实例环境、合约与可信数字 `ordId` 合并 `orders-pending` 和 `orders-history`，不再使用 `putIfAbsent` 固定保留旧 pending。合并依据 `uTime`、成交量单调性和允许的状态演进：未成交可进入部分成交/全成/撤销，部分成交可进入全成/撤销，部分成交量不得回退；历史较旧、完全重复或字段一致的记录不能覆盖较新的合法状态。
- 缺少有效更新时间、更新时间相同但状态矛盾、累计成交量倒退、成交/委托方向或数量冲突时，输出 `NEEDS_RECONCILIATION` 并带 `conflictReason`（如 `MISSING_UPDATE_TIME`、`CONTRADICTORY_ORDER_STATE`）；相同 `ordId` 出现在不同合约范围时保留两条记录并都标为 `SAME_ORDER_ID_DIFFERENT_SCOPE`，不会静默丢弃其中一条。缺少可信 `ordId` 则直接拒绝该不一致快照。
- 状态快照新增 `pendingLimitReached`、`historyLimitReached` 与显式 `possiblyTruncated`；最近挂单或历史任一达到 100 条时均不把未显示部分推断为空委托。
- `QuantIncomeService.overview()` 将正常活动委托和 `NEEDS_RECONCILIATION` 一并返回，新增 `needsReconciliationCount`、`pendingLimitReached`、`historyLimitReached`、`truncationNote`，并复制网关截断结论。
- 网关其他消费者已核对并把待核对委托作为阻塞/未决事项，而不是空委托：`QuantLivePortfolio` 的 `hasOpenOrders/hasReconciliation/requireManaged`、`QuantLiveService` 的 open 判定与撤单对账、`QuantSafetyService` 的订单列表/风险占款/执行证据、`QuantEmergencyService` 的人工委托枚举均保留该状态。安全订单页按 `instId + ordId` 区分同编号不同范围，并透传快照级截断标志。
- `AccountDesk.vue` 将活动委托与待核对分列，待核对显示“不能当作已成交或空委托”，截断时明确指出是活动委托列表还是历史委托列表达到上限，且不显示“当前无持仓、无活动委托”的空状态结论。`QuantOrdersPanel.vue` 使用相同“待核对”标签、单独计数和截断提示；`phaseOne.js`、`phaseThree.js` 与 `accountDeskController.ts` 同步状态类型和标签。
- 测试补强：挂单到部分成交、全成、撤销，部分成交转撤销，历史响应较旧，缺少更新时间，完全重复记录，相同交易所编号不同合约范围，挂单页满 100 条截断，待核对概览/风险/订单页保留，以及工作台与订单页相同状态标签口径一致。

### 验证命令与实际结果

```text
# 隔离编译全部 267 个后端主源码到临时输出目录，避免并行 target 清理干扰
javac -proc:none -encoding UTF-8 -cp <maven-deps> -d <temp>/classes @<267-sources>
exit 0

# 04 定向 Java 回归（OKXDemoGatewayTest、QuantIncomeServiceTest、
# QuantLivePortfolioTest、QuantSafetyServiceTest）
Tests run: 121, Failures: 0, Errors: 0, Skipped: 0

# 网关相关消费者回归（QuantLiveServiceTest、QuantEmergencyServiceTest）
Tests run: 114, Failures: 0, Errors: 0, Skipped: 0

# 工作台/订单页及账户请求定向前端回归
node --test tests/phaseOne.test.mjs tests/phaseThree.test.mjs tests/requestTransport.test.mjs
tests 21, pass 21, fail 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0

npm.cmd run build
Vite 7.3.8 transformed 888 modules; build success
```

- 首次 `npm.cmd run build` 在读取 `node_modules/echarts` 时出现一次 Windows `EBADF`，立即重试后完整转换 888 模块并成功；该错误未指向本次源码。
- 共享工作区的 `backend/target` 当时正被并行构建清理，直接 Maven 运行曾出现已编译类被移除或缺失 `QqqNewsShadowStore` 的探针错误；因此最终证据采用独立临时输出目录完整编译主源码并运行上述 JUnit 类，未修改其他编号代码来绕过该问题。
- 全量前端测试本轮曾执行到 541 项，其中 `researchSubscription.test.mjs` 的 2 项既有失败与 04 无关；04 涉及的 phaseOne、phaseThree、requestTransport、类型检查和生产构建均通过。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 网关 pending/history 合并、状态转换、迟到、缺失时间、重复与跨范围冲突 | 本机已验证 | 61 项网关测试；含关键状态与显式截断 |
| 收益概览和网关消费者不把待核对当空委托 | 本机已验证 | 60 项收入/组合/安全/实盘/紧急回归；安全风险与订单页定向测试 |
| 工作台与订单页口径 | 本机已验证（自动化） | 共用 `待核对` 标签；组件单测、类型检查、888 模块生产构建通过；未新增浏览器截图或真实账户联调 |
| 真实 OKX 私有接口、模拟盘成交、服务器部署 | 未核验 / 范围外 | 本轮严格只用本地替身；无私有请求、无部署、无推送、无订单写操作 |

状态：**04 的本地合并/冲突语义、消费者阻塞、页面口径与定向测试已完成并通过；未做真实交易所或部署验证，不能标为生产部署完成。** 下一编号仅供交接，本轮到此停止。

## 2026-12-19 · 08 · 工作台实时交易机会

### 范围与边界

- 只实施 `08`，未改写历史日志；未修改交易、账户、策略执行或调度边界。后端观察服务不依赖交易网关，前端只调用既有只读 GET 接口，任何观察结果均不产生下单、撤单、平仓或账户动作。
- 只使用本地 H2/Mockito、VM/API 替身进行验证；未联网、未调用交易所私有接口、未部署、未推送 Git，未访问真实凭证或业务库。

### 实现

- `WorkbenchOpportunityService.java`：按 `OPPORTUNITY`、`NO_SIGNAL`、`REJECTED`、`UNAVAILABLE` 分别校验期限、摘要、方向、计划确认关系、计划条件和价格顺序；所有观察必须有 `validUntil=dataCutoffAt+4H`，机会方向必须匹配唯一同向已确认计划，不可用/拒绝记录必须有原因且不得携带计划。写入前再次校验生成的 payload。
- `WorkbenchOpportunityService.latest`：改为逐行校验数据库记录与 payload；坏 JSON、缺字段、方向矛盾、计划失效或 payload/元数据不一致时，只把对应合约降级为安全的 `UNAVAILABLE` 记录，其他市场继续返回；数据库行不改写、不删除，后续有效响应可自然恢复。
- `Workbench.vue` / `Workbench.css`：前端不信任服务端，按相同契约逐合约隔离坏记录；`now >= validUntil` 即过期，缺期限先判无效；过期机会不再显示为当前机会。`NO_SIGNAL`、`REJECTED`、`UNAVAILABLE` 使用独立标题和原因标签。服务器观察区块已移出 K 线存在性判断之外，并明确标注数据独立性；K 线单独失败时有效观察仍保留展示。

### 验证命令与实际结果

```text
# 后端 08 专项（javac 编译受影响类后，使用本地 Maven 3.9.12 离线 surefire）
& $mvn -B -ntp -o -f backend\pom.xml surefire:test -Dtest=WorkbenchOpportunityServiceTest
Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

# 前端 08/工作台定向
node --test tests/workbenchOpportunities.test.mjs tests/phaseTwo.test.mjs tests/workbench.test.mjs
tests 24, pass 24, fail 0

npm.cmd run typecheck
exit 0

npm.cmd test
tests 579, pass 579, fail 0

npm.cmd run build
Vite 7.3.8 transformed 888 modules; exit 0
```

- 新增前端用例覆盖：无期限、numeric 期限拒绝、`validUntil` 等于当前时点、旧记录过期、方向与确认计划矛盾、计划价格顺序/条件失效、三种非机会状态区分、单市场异常隔离与恢复、K 线失败时观察留存。
- 后端专项覆盖：生成契约、无期限、方向矛盾、对应计划未确认、计划价格顺序、payload 与持久化元数据不一致、单市场坏记录隔离、同边界恢复、旧记录仍可读取。
- 标准 Maven `test` 的全量主源码编译仍被工作区无关并行错误阻断（`QuantForwardValidation*.java`、`QuantRiskEvaluator.java` 的参数/方法不匹配）；08 主类已单独编译并通过上述 11 项 surefire 测试，未把全量后端编译记作通过。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 08 后端产出契约、坏记录隔离与恢复 | 本机已验证 | 影响文件离线编译 + 11 项 H2/Mockito 专项通过 |
| 工作台机会卡、过期边界、状态区分、K 线独立性 | 本机已验证（自动化） | 24 项定向、579 项前端全量、typecheck、888 模块构建通过 |
| 浏览器交互 / 真实 MySQL / 部署 | 未核验 / 范围外 | 未新增浏览器或真实环境证据；全量后端编译受无关并行错误阻断 |

状态：**08 的前后端本地修复与定向/前端回归已完成；未作部署、推送、交易请求或真实环境验收，不标为“可部署”。**

## 2026-12-19 · 31 · AI 自主研究真实链路补强（追加，不改写前文）

### 范围与结论

- 只补强第 31 项，未开始 32；未访问服务器、真实供应商、真实交易凭证或业务交易库，未下单、撤单、平仓、调杠杆或启用策略。研究候选权限和所有实盘开关保持关闭。
- 真实 Java 内部客户端 → FastAPI 20B 作业 API → 独立 MySQL 8 临时库 → 持久化 Worker 的无浏览器链路已本机跑通，两个新幂等键均完成 `QUEUED → SUCCEEDED`，结果可从任务号追溯。
- 必须明确：当前 `AI_RESEARCH_STAGE` 阶段执行器是用于编排、证据、预算与恢复验收的确定性适配器，**不是**正式 23–27 回测、因子、融合、OOS、竞争算法结果的替代品；正式算法路由仍是发布阻塞，不将适配器的 `CANDIDATE` 当作真实研究结论。

### 实现补强

- Java 与 20B 统一作业契约：新增 `AutonomousResearchStageInput`，Java 提交 `AI_RESEARCH_STAGE`、版本 `v12.ai-research.23.1`–`27.1`、主体 `runId`、幂等键、父任务、冻结输入摘要与阶段约束；通过 `POST /internal/v1/jobs` 提交，经状态/结果端点读取，不再向同步假执行端点伪造结果。
- FastAPI/Worker：`AiResearchStageInput`、阶段版本白名单、`compute_ai_research_stage_job`、阶段 checkpoint 与持久化结果；新增 `GET /internal/v1/ai-context`，Bearer 与内部令牌鉴权、条目上限和证据号约束。
- 证据链：运行表新增原始提案列；任务参数保存原始提案、规范化提案和哈希；后续阶段从已验证父任务的幂等/外部任务号/状态/结论/输出摘要构建输入；结果保存阶段证据、提案哈希、输入及输出摘要；详情返回 `nextPollAt`、`deadlineAt`、`failureCode`、`failureMessage`。
- 预算：新增 `quant_ai_research_budget` UTC 日账本，在事务内对账本行 `FOR UPDATE` 后原子校验并占用；区分活跃预留、未知费用、实际费用和超预留状态，结算时释放预留并记实际费用；保留 30 网关请求 ID 关联。
- 恢复：Java 轮次租约每 1/3 租约周期自动续期；全部运行/任务状态写入校验当前所有者令牌，旧实例返回 `LeaseLostException` 且不能覆盖新结果；运行中任务记录下次查询时间、指数退避和截止时间；取消/截止/失败均保留终止原因。
- 联调修复：内部 Java HTTP 客户端固定 HTTP/1.1，避免明文 HTTP/2 升级被 Uvicorn 拒绝；20B 大写状态与结果读取在 `submit` 重放和 `status` 两条路径统一映射，修复“任务已成功但详情结果为空”。
- 发布配置：`release/v12-31/compose.release.yaml` 增加 `research-migrate`、`research-api`、`research-worker`（独立 schema、无宿主端口、内部网络、最小权限与门禁默认关闭）；更新配置样例、Runbook、发布脚本和前端详情字段。

### 命令与实际结果

```text
# 隔离临时 MySQL 8.0.12（仅本项 schema；结束后停止临时进程）
mysqld --no-defaults --initialize-insecure --datadir=<temp>
mysqld --no-defaults --port=33307 --bind-address=127.0.0.1
python -m research_v12.migrate
applied 001_research_inputs ... 007_research_workers

# 真实本机 Python API + Worker + MySQL
uvicorn research_v12.api:app --host 127.0.0.1 --port 18290
python -m research_v12.worker run

# 真实 Java 客户端联调（隔离快照）
mvn ... -Dtest=AutonomousResearchLiveIntegrationTest test
Tests run: 1, Failures: 0, Errors: 0, Skipped: 0

# Java 第 31 项专项（隔离快照；含新增预算并发、租约争抢、证据与恢复）
mvn ... -Dtest=AutonomousResearchServiceTest,AutonomousResearchAuthorizationTest,AutonomousResearchHttpClientsTest,AiGatewayProposalPortTest,AutonomousResearchMigrationTest test
Tests run: 23, Failures: 0, Errors: 0, Skipped: 0

# Python
test_ai_research_stage_v12.py                 Ran 4 tests — OK
test_ai_research_jobs.py                      Ran 5 tests — OK
test_ai_research_validator.py                 Ran 14 tests — OK
test_round3_ops12.py                          Ran 37 tests — OK

# 前端
npm.cmd test                                  tests 579, pass 579, fail 0
npm.cmd run typecheck                         exit 0
npm.cmd run build                             888 modules transformed; exit 0

# Compose 结构（只读，无需 daemon）
docker compose -f compose.yaml -f release/v12-31/compose.release.yaml --env-file release/v12-31/config.example.env config --quiet
exit 0
```

- 真实临时库最终有 3 个 `AI_RESEARCH_STAGE` 作业、3 个结果和 6 个 checkpoint；3 个作业均 `SUCCEEDED / attemptNo=1`。Java 新幂等键作业为 `b6b235f1-c585-4a92-8c28-f5fe9572b1bd`，结果摘要 `a998c2106371eecdd62cf295daaca44bb579fe4d7d1ce784379866215c54c51b`；同键重放作业 `c83a9f24-dcd2-4cf3-a187-e744db9e8d6e` 返回既有结果而未重复执行。临时进程已停止。
- 主树 `mvn compile` 仍受工作区其他并行编号的主源码错误阻断；上述 Java 专项在冻结隔离快照中运行，只为编译清除了无关并行文件的临时错误，未修改主树这些文件。未把该结果表述为“主树全量构建通过”。
- 真实本机环境的依赖版本与 `requirements.txt` 锁不一致，`/health/ready` 正确返回 `503`，同时 `jobsDatabase.available=true` 且迁移 7 个版本可读；这不影响上述作业与 Worker 执行验证，但镜像级 readiness 仍需按锁定依赖重验。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| Java 客户端、FastAPI、20B Worker、真实 MySQL 的作业提交/结果/重启恢复 | 本机已验证 | 3 个真实作业成功；Java 新键与同键重放均通过；迁移 001–007 |
| 版本化任务、父依赖、原始/规范化提案、输出摘要、幂等与结果读取 | 本机已验证 | Java 23 项、Python 9 项、真实作业与 SQL 记录 |
| UTC 日预算原子占用、预留/未知/超额/实际费用、租约续期与旧所有者阻断 | 本机已验证（H2/并发测试） | 15 项服务测试含并发争抢；未在真实 MySQL 做多实例高并发压测 |
| 调度下次查询/退避/截止时间和前端展示 | 已实现并自动化验证 | 字段解析、SSR/单测与构建通过；未做真实长任务断网/进程崩溃演练 |
| 正式 23–27 算法路由 | **阻塞** | 当前为确定性契约适配器；必须接入既有回测/因子/融合/OOS/竞争真实算法后才满足正式研究要求 |
| Docker Compose 多容器验收 | **阻塞** | Compose config 通过；Docker daemon 不可用，无镜像摘要、未启动 Java/MySQL/API/Worker/validator 真实容器网络 |
| 真实供应商付费调用与服务器 | 未核验 | 全部付费开关默认关闭；未读取真实密钥或调用供应商 |

状态：**第 31 项真实 Java/FastAPI/MySQL/Worker 作业链路、证据、预算、租约和恢复补强已通过本机验证；正式 23–27 算法路由、Docker Compose 多容器验收和真实供应商仍阻塞，当前仍为“本机部分验证、候选不可部署”。**

## 2026-12-19 · V12 21 · 市场状态最终质量修复

### 范围与实现

- 只修复 `21`，未开始其他编号；未修改 `20C` 的 SSE、恢复或错市场实现，未访问服务器、真实凭证或交易所私有接口，未部署、下单或提交/推送 Git。入口联测限定为本地回环夹具。
- `quant/research_v12/market_state.py` 改为从输入存在性、市场支持能力、时效校验和实际 `research` 结果推导最终 `candles`/`pairedCandles`/`orderFlow`/`funding`。原 `dataChecks` 完整保留在 `checks`，来源摘要、输入、实际结果和时效记录在 `source`/`provenance`；重复或矛盾来源检查不再影响最终字段。无有效计算结果保留 `unknown`，缺失、过期和不支持分别保持 `unavailable`、`stale`、`unsupported`。
- `quant/research_v12/compute.py` 在调用共享 `run_research` 时临时清空来源检查，计算完成后恢复原始 `dataChecks`，防止来源 `ready/unsupported` 文案覆盖实际输入和信号可用性；旧 `/research` 入口语义未改写。
- `quant/research_v12/worker.py` 将最终质量、`qualitySource` 和 `qualityProvenance` 持久化，缺失终态字段回落为 `unknown`，不再仅凭输入是否存在写 `orderFlowAvailable`/`fundingAvailable`。
- `frontend/src/utils/marketState.ts` 严格解析最终质量字段；`MarketStatePanel.vue` 只展示最终状态（就绪/过期/不可用/不支持/未知），来源检查移入折叠审计区，重复来源行使用唯一键。`checkMarketState21.mjs` 的本地夹具包含重复来源 `funding=ready` 与实际 `unavailable/stale` 最终状态冲突，核对页面值来自 API 最终字段。

### 验证与实际结果

```text
# Python 第 21 项专项（本地隔离 venv，从 quant 目录运行）
python -B -m unittest tests.test_market_state_v12 -v
Ran 17 tests — OK

# 前端第 21/任务页专项
npm.cmd run typecheck
exit 0
node --test tests/marketState.test.mjs tests/researchJobs.test.mjs
tests 20, pass 20, fail 0
npm.cmd run build
888 modules transformed; exit 0

# 本地回环生产服务器 + Chrome，1440×940 / 390×940
PLAYWRIGHT_EXECUTABLE_PATH=...chrome.exe node scripts/checkMarketState21.mjs
{"passed":true,"viewports":2}
```

- Python 17 项覆盖 BTC/ETH 正常配对、BTC 声明配对但缺数据、XAU/QQQ/SPY 不支持配对、missing、stale、unsupported、来源与输入矛盾、重复检查、实际 `dataReady=false`、实际信号不可用、四市场 worker 持久化字段，保持旧响应字段对照通过。
- 浏览器结果：`output/playwright/v12-21/results.json` SHA-256 `5b009353f41ea606f276bf9505f21745006ee484e7e0c93ae95f0c78736f95cc`；桌面/手机均 0 页面或控制台错误，首次打开即断言最终质量与来源记录分离，随后重开任务重新断言 4 个最终状态。
- 独立只读审查未发现阻塞问题；已补 BTC 配对缺数据用例，并将混合来源状态在审计摘要中明确记为 `conflict`，不进入最终质量计算。

### 状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 最终质量推导、来源去权、重复/矛盾/缺失/过期/不支持 | 本机已验证 | Python 17 项；实际研究结果不可用专项 |
| BTC/ETH 配对与 XAU/QQQ/SPY 支持能力 | 本机已验证 | 正常配对、BTC 缺配对数据、三市场 `unsupported` |
| Worker 质量持久化 | 本机已验证 | 四市场 worker 测试与最终摘要字段一致 |
| 页面与 API 最终质量一致、来源检查折叠 | 本机已验证 | 20 项前端专项、生产构建与双视口回环浏览器检查 |
| 20C SSE、断线恢复、错市场提交 | 未改/不在本项 | 按提示词保留给 20C；本次只补页面入口联测 |
| 真实 4H 收盘、服务器与发布 | 未验证 | 仅使用本地冻结研究与回环夹具；未部署或推送 |

补充说明：本次中途运行当时工作树的全量 `npm.cmd test` 为 `557` 项、`553` 通过、`4` 失败，失败位于 `phaseTwo.test.mjs`（3）和 `researchSubscription.test.mjs`（1），均不在本次修改文件；专项 20 项通过。共享工作树仍存在其他并行改动，因此未把该全量结果表述为全部通过。

状态：**V12 第 21 项最终质量修复、后端/Worker 专项、页面类型检查/构建和本地入口联测通过；真实 4H、服务器部署与 20C SSE/恢复未验证，当前只标为本机已验证。**

## 2026-12-19 · 23 · 历史回测资金约束与精确资金费时点修复

### 范围与实现

- 只修复 `23`，复用既有 `quant/runner.py`、Java 历史回测任务链和 `ResearchBacktestPanel.vue`；保留工作区其他并行编号改动。未访问 OKX、业务库或服务器，未下单、撤单、调杠杆、启用策略、部署或推送 Git。
- 回测请求新增并冻结 `executionMode`、`leverage`、`liquidityPolicy`、`maxVolumeParticipationRate`：`research` 缺省保留无资金约束研究回放；`executable` 明确验证资金、现货购买力、保证金占用、预留下单资金与单 K 线成交量参与率。Java 同时冻结公开 `maxLeverage`、`ctMult`、有效合约面值，并要求 `minSize` 是 `lotSize` 整数倍；现货可执行模式固定杠杆为 1。
- Python 在委托提交和撮合前检查资金：永续按名义金额/杠杆加费用与滑点检查已占用和预留；现货检查现金并禁止开空；受限委托记录 `INSUFFICIENT_MARGIN`、`INSUFFICIENT_BUYING_POWER`、`SPOT_SHORT_NOT_ALLOWED`。每根 K 线共享 `volume * maxVolumeParticipationRate` 容量，容量不足的委托保持未成交并顺延至后续足量 K 线，记录 `LIQUIDITY_LIMIT`、`liquidityBlockedBars`、`liquidityCap`、`fillableVolume`、资金占用和可用额。
- 两类结果均返回 `executionMode` 与机器可读 `executionValidation`，包括资金模型、冻结约束、期末占用/预留/可用、峰值名义额、拒绝/顺延/期末未成交计数、理想撮合标记与适用边界。研究模式显著声明不得用于资金可行性判断；可执行模式仍明确下一根 K 线 OHLC 全成或全不成，不模拟盘口深度、排队、部分成交、盘中路径或强平。
- Java 与 Python 资金费、成交时点均改用精确 UTC 时间键；小数秒、迟到、预热外和未与交易 K 线起点完全一致的事件返回 `422`，同一精确时点同费率去重、异费率拒绝。Java 结果验收新增逐笔资金费时点、费率、计数和总额核对，篡改时点但保持总额不变仍拒绝。
- Java/Python 摘要统一为 `coinscope-backtest-v2`，纳入执行模式、杠杆、流动性规则和参与率；旧冻结输入缺字段时按 `research/1/none/0` 规范化，不推断为可执行。Java 结果与导出保留执行模式和约束快照。
- 前端默认使用“资金规模可执行验证”，可切换“无资金约束研究回放”；冻结模式、杠杆和参与率，严格解析执行审计并在缺少或不一致时显示“执行口径未知”且失败关闭。页面展示资金/流动性拒绝明细、研究回放警告和所有模式共用的理想撮合边界，本地 JSON 导出同步包含执行审计。

### 验证命令与实际结果

```text
# Python 23 专项（本地 Python 3.12、本地 ta-lib 与仓库 vendored vnpy）
python -B -m unittest test_runner -v
Ran 31 tests in 1.943s — OK

# Python 同一 runner/策略相关回归
python -B -m unittest test_extended_strategies test_indicator_replay test_live \
  test_out_of_sample test_trend_pullback test_research test_robustness test_research_batch -q
Ran 88 tests in 9.487s — OK

# Java 23 独立编译类 + JUnit/Surefire
QuantResearchBacktestRequestTest: Tests run 6, Failures 0, Errors 0
QuantResearchDigestTest: Tests run 3, Failures 0, Errors 0
QuantResearchJobServiceTest: Tests run 13, Failures 0, Errors 0
合计 Tests run 22, Failures 0, Errors 0

# 前端 23 与回测页面专项
node --test tests/researchBacktest.test.mjs tests/researchDashboard.test.mjs
tests 17, pass 17, fail 0

npm.cmd run typecheck
exit 0

npm.cmd run build
Vite 7.3.8 transformed 888 modules; exit 0
```

- Python 新增覆盖：本金 200、首笔名义 10703 在 `research` 保留但明确标注，在 `executable` 拒绝；永续保证金预留、占用和释放，权益为负时仍允许减仓平仓；现货购买力与禁止开空；多委托共享低成交量容量；低量后下一可成交 K 线成交；小数秒、纳秒、迟到及冲突结算；可执行重放一致性；Java/Python v2 摘要对拍。
- Java 新增覆盖：执行模式与约束冻结、公开最大杠杆与 `ctMult`、数量规格、小数毫秒/迟到/冲突资金费、篡改逐笔时点/费率/计数拒绝、模式/约束/理想边界篡改拒绝、研究/可执行结果标记、幂等重放与导出。共享主编译当时被其他并行编号的 `QuantCapitalEfficiencyService`、`QuantForwardValidation*`、`QuantRiskEvaluator`、`QuantSafetyService` 等 30 项错误阻塞；23 的三个主类与三个测试类经独立 `javac` 编译后运行全部 22 项通过，未修改或冒充修复这些无关错误。
- 前端新增覆盖：默认可执行口径、模式切换、约束边界、研究口径警告、旧待确认记录失败关闭、完整执行审计、资金/流动性未成交字段及 SFC 文案。全量 `npm.cmd test` 为 579 项、577 通过、2 失败；两项均位于未修改的 `tests/item28.test.mjs`（状态检查与组件辅助变量未定义），23 专项 17 项和类型检查/生产构建均通过。

### 状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 200 USDT 本金、永续保证金/现货购买力、占用与预留 | 本机已验证 | Python 资金拒绝/释放与 Java 冻结/验收专项；首笔 10703 在可执行模式拒绝 |
| 低成交量参与率、顺延下一可成交 K 线、审计记录 | 本机已验证 | 多委托共享容量、低量顺延和期末未成交专项 |
| 资金费精确时点、小数秒/迟到/冲突、篡改验收 | 本机已验证 | Python 422 与 Java 精确逐笔事件核对 |
| 理想撮合与资金/流动性边界显示 | 本机已验证（无浏览器） | 前端 17 项、typecheck、生产构建；未做浏览器截图或交互 |
| 研究回放与资金可执行验证区分、重复回放 | 本机已验证 | Python/Java/前端契约一致、v2 摘要对拍与确定性重放 |
| 完整 Maven 生命周期、Docker/MySQL、真实 OKX | 未验证 | 共享主编译受其他并行编号错误阻塞；未做容器、Java→Python→MySQL、真实 OKX、服务器或部署 |

状态：**V12 第 23 项资金约束、流动性容量、精确资金费时点、结果边界与前端展示已通过本机聚焦和同路径回归验证；未取得完整工程构建、容器联调或浏览器证据，不标为可部署。**

## 2026-12-19 · 30 · AI 服务（30A/30B 修复）

### 范围与边界

- 只处理第 30 项，沿用现有 Java AI 网关与 `btc-monthly-review` Python Worker；未实施下一编号，未改写上文 2026-12-18 的旧 30 记录。
- 未访问服务器、真实业务库、真实模型密钥或付费供应商；未改交易执行、风控、OKX 私有接口或影子账户。真实验证仅使用回环模型替身与 H2/MySQL 模式。
- 主仓存在其他并行编号未完成改动；本轮不修复它们的编译错误，也不把它们归入 30 号结果。

### 30A 调用契约

- Java 至 Python `/llm/complete` 统一为 `v12.ai.complete.v2` 15 字段契约：`contractVersion`、`serviceIdentity`、`id`、`action`、`profileRevision`、`model`、`providerFormat`、`configDigest`、`instructions`、`text`、`maxTokens`、`maxInputBytes`、`timeoutSeconds`、`requestId`、`idempotencyKey`。
- TEST、ANALYZE、MONTHLY_REVIEW 共用动作白名单；内部月报入口另行核对冻结 `profileRevision`。Worker 在调用供应商前核对 revision、model、format、输入上限、超时与配置摘要，任一不匹配返回稳定错误码；供应商回执模型与冻结模型不一致时返回 `PROVIDER_MODEL_MISMATCH`。
- Java 审计表新增 `profile_revision`、`config_digest`、`estimated_usd`、`recovery_state`、`cost_reason`；每次派发先写 `DISPATCHED`，再携带冻结配置调用 Worker。Worker usage 固定为 `inputTokens/outputTokens/totalTokens`，并增加 `MISSING/INVALID/VALID` 状态。
- 31 网关适配返回并保存 `gatewayRequestId`、调用状态和费用状态；`quant_ai_research_model_call` 增加 `gateway_request_id`，可按 30 的 `requestId` 追溯。原有构造器兼容保留，避免破坏既有 31 测试替身。

### 30B 预算、熔断与恢复

- 新增 `COINSCOPE_AI_DAILY_BUDGET_USD`（0 继承月预算）、`COINSCOPE_AI_MAX_CALLER_COST_USD`、`COINSCOPE_AI_RECOVERY_AFTER_MS`。输入按 UTF-8 字节数加 512 token 协议余量作保守上限，再加 `maxTokens` 输出上限；单价缺失或超单次/调用方上限时在派发前拒绝，无法证明费用边界的配置默认关闭付费调用。
- 月预算行锁 + UTC 日用量检查保证预留原子性；缓存命中不产生新费用，预算关闭、费用边界不可证明或熔断时仍可读取未过期缓存。
- `quant_ai_budget` 新增 `circuit_open/circuit_reason`。已知费用超过预留、供应商日/月限（429）、异常 usage 或回执模型不一致时进入独立 `AI_OVER_RESERVATION` / `AI_USAGE_INVALID` / `AI_MODEL_MISMATCH` / `AI_QUOTA_EXHAUSTED` 状态，保留真实或未知账目，打开付费熔断；后续付费派发返回 `BUDGET_REJECTED`，不把结果标成常规成功。
- 结算使用事务内状态校验和幂等迁移；重复或迟到结算不重复改预算。启动恢复把陈旧 `RESERVED` 标为 `AI_NOT_DISPATCHED`（扣费 0、释放预留），把 `DISPATCHED` 标为 `AI_OUTCOME_UNKNOWN`（保守占用预留、不重调供应商）；原幂等键重查只返回既有状态。
- 新增 `POST /api/system/llm/requests/{requestId}/reconcile` 与 Worker `/llm/reconcile`，对无法证明供应商回执的调用保留 UNKNOWN 并写入原因；31 可按请求号读取调用与结果，不触发重新付费。
- 页面在“系统管理 → AI 服务 → 测试与试跑 / 调用记录”明确区分“旧缓存来源”“当前调用结果”“当次费用”；未知费用显示稳定原因，列表展示熔断、超预留、配额限制和恢复状态。
- 迁移 `V12_30__quant_ai_gateway.sql` 与运行期 `AiCallSchema` 均增量适配新旧表；30 的 H2 MySQL 模式建表/列检查通过，迁移 SQL 连续执行两次均成功并核对 48 个列。

### 验证命令与实际结果

```text
PYTHONPATH=quant py -3.12 -B -m unittest discover -s quant/tests -p test_llm_gateway.py -v
Ran 12 tests ... OK

PYTHONPATH=quant py -3.12 -B -m unittest discover -s quant/tests -p test_btc_monthly_review.py -v
Ran 7 tests ... OK

# AI 主类与专项测试隔离编译后运行 JUnit ConsoleLauncher
AiGatewayServiceTest: 18 tests successful, 0 failed
AiInputRedactorTest + AiGatewayProposalPortTest + AiConnectionsControllerTest: 7 tests successful, 0 failed

# 真实 Java 类 → 真实 Python Worker → 回环模型替身
java ... com.stockvision.quant.AiGatewayPythonIntegrationSmoke
{"javaPythonIntegration":true,"testStatus":"SUCCEEDED","analyzeStatus":"SUCCEEDED",
 "monthlyStatus":"SUCCEEDED","providerCalls":3,
 "staleRevisionCode":"AI_PROFILE_REVISION_MISMATCH","reconcileStatus":"AI_OUTCOME_UNKNOWN"}

# 前端
node --test tests/aiAudit.test.mjs tests/aiSnapshot.test.mjs -> 16/16 pass
npm.cmd test -> 579/579 pass
npm.cmd run typecheck -> exit 0
npm.cmd run build -> Vite build success
PLAYWRIGHT_EXECUTABLE_PATH=...chrome.exe npm.cmd run test:ai-browser
V12 task 30 AI service browser checks passed（1440/390，0 页面/外网错误）

# 迁移 SQL（H2 MySQL mode，重复执行两次）
rerunExit=0；quant_ai_budget + quant_ai_call_audit 共 48 列
```

- Java 专项覆盖：15 字段契约与配置摘要、TEST/ANALYZE/MONTHLY_REVIEW、`0.080` 预留实际 `0.100` 超预留与熔断、并发月预算、同幂等键并发只派发/结算一次、日预算、单次与调用方上限、成本边界不可证明拒绝、缺失/异常 usage、429 配额、超时、断连旧缓存降级、月报旧 revision 拒绝、`RESERVED` 重启恢复零费用、`DISPATCHED` 重启恢复未知费用且迟到回执不重复结算、按 `requestId` 重查不重发。
- Python 专项覆盖三协议 usage、模型不一致错误码、`MISSING/INVALID/VALID`、统一三动作冻结契约、revision/model/configDigest 不匹配均在供应商前拒绝、并发配置修改下在途调用保持冻结配置、`/llm/contract` 与 `/llm/reconcile` 鉴权与 `no-store`。
- 前端专项覆盖未知费用原因、熔断/超预留/配额/恢复状态、旧缓存来源与当前调用结果/当次费用隔离；浏览器夹具新增第三次“新请求→缓存命中”路径并核对当前费用为未扣费。
- 预算审计样例：`reservedUsd=0.08000000`、供应商 usage 结算 `costUsd=0.10000000`，记录 `status=AI_OVER_RESERVATION`、`recovered/paid circuit` 打开，下一笔付费请求 `BUDGET_REJECTED`；`DISPATCHED` 重启记录 `AI_OUTCOME_UNKNOWN`、`costUsd=null`、`costStatus=UNKNOWN`、`committedUsd` 保守占用，再查不增加供应商调用。
- 证据日志：`output/v12-30-python-gateway.log`、`v12-30-python-monthly.log`、`v12-30-backend-targeted.log`、`v12-30-backend-isolated.log`、`v12-30-java-python-integration.log`、`v12-30-frontend-test.log`、`v12-30-build.log`、`v12-30-browser.log`、`v12-30-migration.log`。

### 发布候选与缺口

- 最终候选目录：`output/releases/v12-30-ai-gateway-30ab-20261219-final4/`；820 个文件、11,052,152 字节，`SHA256SUMS` 逐项复算 819/819 一致；构建输入摘要 `fc353ed40286d52b0efa92ab598c855015d63cdc7cb1fbac856f9fa7a188ae25`。
- `manifest.json` SHA-256 `6887d49fe8865c752a836d942e817eed033a0eadd9363f4a97b205e6093457bb`；`SHA256SUMS` SHA-256 `7e545ef1d7e612820a65aab28fea75c4e9c9c917aff91f11317874ece81b0212`；包内含合成账本样例 `budget-audit-example.json`；`status=CANDIDATE_NOT_DEPLOYABLE`、`verification.deployable=false`。
- `release.sh plan` 通过；`release.sh check` 在全部文件校验通过后以 `BLOCKER: docker daemon is unavailable` 退出 1。Docker 客户端可用，但 daemon 未启动；未构建镜像、无 imageId/digest，未执行隔离 apply/verify/rollback。

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 30A Java/Python 统一契约、冻结配置匹配、输入/超时/usage 字段 | 本机已验证 | Python 19 项、Java 25 项隔离测试；真实 Java→Python→回环模型冒烟 3 次成功 |
| 30B 保守费用上限、日/月预算、超预留/异常 usage 熔断 | 本机已验证（本地替身） | `0.080→0.100`、并发、日预算、未知费用、旧缓存与异常 usage 回归通过 |
| 崩溃恢复、幂等结算、按 requestId 查询与对账 | 本机已验证 | `RESERVED`/`DISPATCHED` 重启测试与真实 `/llm/reconcile` 冒烟；不重调供应商 |
| 前端审计与旧缓存/当前调用/当次费用展示 | 本机已验证 | 16 项定向、579 项全量、typecheck、构建、1440/390 浏览器 0 错误 |
| 主仓完整 Maven 编译/后端 JAR | 阻塞 | 主仓无关并行文件 `QuantForwardValidation*`、`QuantLiveService`、`QuantRiskEvaluator`、`QuantSafetyService` 当前编译错误；候选中无本版 JAR，未标可部署 |
| 目标镜像、隔离部署/回退、真实 MySQL 与真实供应商 | 未验证 | Docker daemon 不可用、无镜像摘要；未授权或调用真实供应商；真实账单无法核对 |

状态：**第 30 项 30A 契约和 30B 预算/恢复在本机隔离环境、真实 Java→Python→回环模型链路、前端页面与浏览器场景已验证；候选包生成但缺后端 JAR、Docker 隔离部署/回退和真实供应商账单证据，当前明确保持 `CANDIDATE_NOT_DEPLOYABLE`。**

## 2026-12-19 · 14 · 一键平仓预览与确认统一

### 范围与边界

- 仅实施编号 `14`，未部署、未推送 Git、未访问真实 OKX、未下单、撤单、平仓、调杠杆或启用策略。后端只使用 Mockito 网关/仓储替身和 H2 `MODE=MySQL` 临时库；浏览器只访问本机 `createProductionServer` 与 Playwright `page.route` 回环替身。
- 保留内部紧急保护、自动减仓和轮询 `flatten/cleanup` 的原有执行路径；只收紧外部单项与批量 HTTP 入口。未修改其他并行编号模块。

### 实现

- 单项入口统一：`QuantStrategiesView.vue` 的实例按钮不再调用 `stop-and-close`，改为以单元素 `sessionIds` 调用同一 `/sessions/close-batch/preview`，再走同一预览确认面板与 `/sessions/close-batch`。旧的未引用 `QuantRealExecutionPanel.vue` 也改为单项预览、二次确认和 `confirmReal` 提交。
- 旧入口防绕过：`QuantLiveController`、`QuantRealExecutionController` 的 `stop-and-close` 现在必须提交 JSON、`confirmClose=true` 和有效 `previewId`；实盘还必须 `confirmReal=true`。`QuantLiveService.stopAndClose` 复用 `closeBatch` 的账户、范围、环境、有效期、摘要、人工单排除和幂等校验；内部执行下沉为 `stopAndCloseInternal`，仅批量确认和内部路径调用。
- 预览绑定：单项/批量预览统一返回 `scope`、`selected`、账户、环境、实例、合约、方向（`LONG/SHORT/FLAT/UNKNOWN`）、策略仓位、可平量、显式 `reduceOnly=true`、关联委托、只减仓委托、人工挂单/持仓排除和对账状态；确认时显式复核账户与环境并重算摘要，仓量或委托变化返回 `409`。
- 结果语义：确认结果新增 `filled` 汇总，逐项返回 `acceptance status`、`filledVolume`、`fillStatus`（`PENDING/PARTIAL/FILLED/UNKNOWN`）和 `pendingReconcile`；受理与成交分开展示，接受/拒绝/待核对/混合成功分别统计。写入确认前规范化结果 JSON，使首次响应与幂等重放完全一致。
- 前端校验：`isClosePreview` 绑定当前 `accountId`、环境、请求 `sessionIds`、`selected`、`scope`、有效期顺序、方向、可平量、关联委托与减仓字段；`isCloseResult` 校验 `accepted/filled/unconfirmed/rejected/items`。预览组件在缺失有效期、过期、未勾选、跨环境、实盘未独立勾选或摘要变化时失败关闭。

### 验证命令与实际结果

```text
# 前端定向（名称过滤，当前工作区）
node --test --test-name-pattern="close preview|close preview component|one-click close|real stop|guest with demo|both close entries|instances of the same|unknown risk|third-phase components" tests/quantLiveInstances.test.mjs tests/phaseThree.test.mjs tests/quantConnectionLoading.test.mjs
tests 10, pass 10, fail 0

# 前端类型检查与生产构建
npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0
npm.cmd run build
Vite 7.3.8 transformed 888 modules -> exit 0

# 浏览器（Chrome executablePath；生产静态服务 + 回环 API 替身）
node scripts/checkClosePreview14.mjs
desktop 1440x940、mobile 390x940 均通过；pageerror/console error/横向溢出 0
结果：output/playwright/v12-14/results.json；截图：close-result-desktop.png、close-result-mobile.png

# 后端隔离编译与定向 JUnit（避免被无关并行模块阻塞）
javac --release 21 -parameters（QuantLiveService/QuantLiveController/QuantRealExecutionController）
JUnit Platform：17 tests found, 17 successful, 0 failed
覆盖：真实/模拟批量与单项、取消无确认由浏览器覆盖、过期、跨账户、环境不一致、
仓量与委托变动、重复确认、混合成功、人工订单排除、只减仓、对账不可用待核对、
实盘独立确认、受理/成交分离、H2 临时库消费持久化与跨账户隔离。

# 内部路径回归
JUnit：stopAndCloseCancelsExistingOrdersThenVerifiesBothPartialAndFinalFills、
stopAndCloseLeavesAnUnattributedPositionUntouched、
activeProtectionBlocksStartupAndOpeningButAllowsReduceOnlyCloseThroughPersistentTables 均通过。
```

- 浏览器用例覆盖两种入口：批量预览与单项预览均展示账户、方向、可平量、关联委托、只减仓和人工挂单排除；取消后无确认请求；不存在 `stop-and-close` 请求；过期禁用确认；实盘必须勾选两个独立确认；结果区分“已受理 2 项”和“已成交 0 项”。
- 前端全量 `npm.cmd test` 当前为 `591` 项中 `589` 通过、`2` 失败：均在 `phaseThree.test.mjs:98` 与 `:228`，原因是并行会话刚把 `isAlertEnvelope` 收紧为要求 `total`/`truncated`，旧测试夹具尚未同步，与 14 号预览/平仓逻辑无关；未修改该项。
- 主仓完整 Maven 编译仍被他项 WIP 阻塞：`QuantForwardValidation*`、`QuantSafetyService`（缺 `live.riskState`）、`QuantRiskEvaluator`（缺 `repository`）；因此 14 号使用隔离 `javac`（`-parameters`）加 JUnit Platform 运行定向用例，未把整个主仓标为构建通过。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 单项复用批量预览确认、旧入口防绕过 | 本机已验证 | Java 17 项定向含旧入口无/错预览、跨账户、过期、环境、仓量/委托变动；浏览器无 `stop-and-close` 请求 |
| 账户/环境/实例/合约/方向/可平量/委托绑定 | 本机已验证 | 前后端字段校验与摘要重算；H2 临时库持久化和跨账户隔离 |
| 只减仓、待核对与受理/成交分离 | 本机已验证 | `reduceOnly=true`、网关只减仓既有约束；`filled/pendingReconcile` 结果与双视口页面 |
| 内部紧急保护与自动减仓路径 | 本机已验证（替身） | 5 项内部检查中 3 项通过（两项 `stopAndCloseInternal` + H2 紧急保护）；另两项旧 Mockito 用例因并行生命周期门禁未 stub 预置条件失败，与本次改动无关 |
| 真实 OKX、生产部署与推送 | 按约束未执行 | 全程本地替身与临时库；无真实平仓、成交、服务器或 Git 推送证据 |

状态：**第 14 项本机实现、前后端定向测试、H2 临时库与桌面/移动浏览器验证完成；未执行真实平仓、部署或推送。主仓全量构建仍受其他并行模块编译错误阻塞，当前不得据此宣称可整体部署。**

## 2026-12-19 · 修复 12 · 订单管理（筛选先于截断）

### 范围与边界

- 只实施编号 `12`。仅使用本地组件替身、Mockito 和临时 H2 MySQL 模式数据库；未访问服务器、真实凭证、业务库或 OKX 私有接口，未下单、撤单、平仓、调杠杆、启用策略、部署或推送 Git。
- 保留其他并行编号的工作区改动；`QuantSafetyService.java` 中 `risk()`/紧急保护等并行改动未回滚，只修改订单查询和订单测试。
- 正常入口：自动交易页 `QuantStrategiesView.vue` 内的 `QuantOrdersPanel.vue`，模拟盘读取 `GET /api/quant/live/orders`，实盘读取 `GET /api/quant/real/orders`；沿用既有参数 `instId`、`status`、`limit` 与既有订单/事件表索引，未新增迁移、配置或部署项。

### 确认的故障与修改

- `QuantSafetyService.orders()` 原来先按 `rows.size() > filtered.size()` 计算截断：只要账本里还有被筛选排除的行，即使命中记录已全部返回也会误报截断。现在先在完整账户订单集合上完成合约/状态筛选，再统计命中数并截取 `limit`；新增返回 `matchedCount`、`returnedCount`、`filteredTruncated`，`possiblyTruncated` 改为“筛选后命中超过限制”或“交易所快照截断”两者之一。只对状态为空、`REJECTED`、`TIMEOUT` 的查询扫描事件兜底行；状态筛选白名单集中在 `ORDER_STATUSES`。
- `QuantOrdersPanel.vue` 原来只请求 `limit=100` 再在本地 `filter`，第 101 条唯一拒单会被漏掉且误报空结果。现在把规范化后的完整永续合约（支持 `BTC`、`BTC-USDT`、`BTC-USDT-SWAP` 输入，拒绝 `SOL`/`XRP` 和非法格式）和状态作为查询参数传给后端；筛选变化用同步 watcher 重新读取，清空合约或恢复“全部状态”会重新拉取未筛选结果。
- 增加 `requestSeq` 请求序号、中止旧 `AbortController`，并在成功、异常、`finally` 三处核对序号/`aborted`/卸载状态；快速切换或后端忽略中止时，旧响应不能覆盖新结果，旧请求也不会清除新请求的 `loading` 或重排定时器。
- 订单统计统一为：处理中（含 `SUBMITTING`/`SUBMITTED`、`UNKNOWN`、`NOTTRADED`、`PARTTRADED`）、待对账（`NEEDS_RECONCILIATION`）、已成交（`ALLTRADED`）、拒单、回执超时、仅模拟请求；`frontend/src/utils/phaseThree.js` 导出共用判断 `safetyOrderProcessingStatuses`/`isProcessingOrderStatus`，修正原 `SUBMITTED` 拼写且不再把待对账混入活动统计。
- 页面新增可查范围说明：交易所当前挂单 + 最近 100 条历史委托（单次读取上限 100 条）+ 本账户本地策略订单/事件台账；人工订单仅在交易所快照窗口内可见。展示 `pendingLimitReached`/`historyLimitReached` 及快照可能不完整的明确提示，并注明统计只基于当前返回条目。页面只发 `api.get`，无确认、撤单、平仓等写请求。
- 修改文件：`backend/src/main/java/com/stockvision/quant/QuantSafetyService.java`、`backend/src/test/java/com/stockvision/quant/QuantSafetyServiceTest.java`、`frontend/src/utils/phaseThree.js`、`frontend/src/components/QuantOrdersPanel.vue`、`frontend/tests/phaseThree.test.mjs`、本日志。

### 验证命令与实际结果

```text
# 前端订单专项（本地组件替身，仅 GET）
cd frontend
node --test --test-name-pattern "orders" tests/phaseThree.test.mjs
tests 6, pass 6, fail 0

# 前端全量 / 类型检查 / 生产构建
npm.cmd test          -> tests 588, pass 584, fail 4
npm.cmd run typecheck -> exit 0
npm.cmd run build     -> Vite 7.3.8 transformed 888 modules, built in 8.03s

# 主仓后端定向测试（被其他并行 WIP 主源码阻断）
mvn -B -ntp -o -f backend/pom.xml "-Dtest=QuantSafetyServiceTest" test
-> COMPILATION ERROR (27 errors)：QuantSafetyService:118 缺 QuantLiveService.riskState，
   QuantRiskEvaluator 缺 repository，QuantForwardValidation* 构造参数不一致；均非本编号改动

# 隔离字节码验证（仅在 backend/target/item12-isolated-1 临时副本中编译）
# 为通过无关 WIP 编译，临时副本把 riskState 调用换回 live.state，并给 QuantRiskEvaluator
# 临时补了一个 null repository 字段；未修改主树对应并行代码。
JUnit Platform 定向：
  orderFiltersApplyBeforeLimitSoThe101stRejectedRecordIsNotHidden -> PASS
  ordersStayIsolatedByAccount                                    -> PASS
  unifiedOrdersExposeStrategyManualRejectedAndTimeoutRecordsWithEvents -> PASS
  ordersKeepSameExchangeIdAcrossScopesAndPropagateSnapshotTruncation  -> PASS
```

- 前端订单专项覆盖：100 条 `ALLTRADED` + 第 101 条唯一 `REJECTED`（落在默认 100 条页之外）被后端筛选找回；`matchedCount=101` 时首页 `filteredTruncated=true`，筛选后 `matchedCount=1`/`matchedCount=100` 时截断为 `false`；清空状态和合约筛选重新请求未筛选结果；非法合约不发请求；快速切换/旧响应不能覆盖新结果；`SUBMITTING` 与处理中统计合并、待对账/拒单/已成交各自独立；模拟/实盘走各自端点；全程无 `POST/PUT/PATCH/DELETE`；范围说明与快照 100 条限制提示。
- 后端定向覆盖：同一套 100 条成交 + 第 101 条唯一 ETH 拒单，验证未筛选首页不含拒单、筛选 `REJECTED` 与 `instId=ETH-USDT-SWAP` 能返回该单且不置截断，`instId=BTC-USDT-SWAP` 命中 100 条不误报截断，空白筛选恢复全部命中；另一账户的成交与拒单不会出现在本账户结果中，且另一账户可读取自己的记录。
- 当前共享快照的前端全量 4 项失败位于 `item28.test.mjs`（2 项）及 `phaseThree.test.mjs` 的安全校验/面板用例（2 项）；后者是并行会话收紧告警校验后旧安全夹具未同步，与订单专项无关。`phaseThree.test.mjs` 在本次改动完成后的首次运行曾为 13/13 通过，随后并行改动使安全测试出现上述 2 项失败。
- 主仓完整 Maven 编译仍被他项在途 WIP 阻断，未把隔离定向编译表述为主仓全量编译或可部署；隔离副本中的 `needsReconciliationOrderStaysVisibleAndBlocksNewRisk` 因临时 `QuantRiskEvaluator.repository=null` 无法运行风险断言，未计入通过项。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 后端先筛选后限流、按筛选结果计算截断 | 本机已验证（隔离编译） | `orderFiltersApplyBeforeLimitSoThe101stRejectedRecordIsNotHidden` 通过；`orders` 返回新增计数字段 |
| 100 条成交 + 第 101 条唯一拒单、跨页边界、清筛选 | 本机已验证 | 后端临时 H2 + 前端本地替身分别覆盖；筛选跨过默认 100 条边界取回拒单 |
| 前端快速切换、旧响应、清筛选、提交中统计 | 本机已验证 | 6 项订单专项全通过；序号 + abort 双保护；只发 GET |
| 账户与环境访问隔离 | 本机已验证（服务/前端） | `ordersStayIsolatedByAccount` 通过；前端模拟/实盘端点分离（`/quant/live/orders` vs `/quant/real/orders`） |
| 可查历史范围说明 | 本机已验证（组件契约） | 页面说明交易所 100 条窗口、本地事件台账、人工订单可见范围及快照上限提示 |
| 主仓完整构建/全量后端测试 | 未通过（他项阻塞） | 并行 WIP 的 `QuantLiveService`/`QuantRiskEvaluator`/`QuantForwardValidation*` 编译错误；未修改这些无关文件 |
| 服务器、真实 OKX 模拟盘/实盘、部署/推送 | 按约束未执行 | 全程本地替身与临时数据库；无真实订单、成交、部署或 Git 推送证据 |

状态：**第 12 项前后端订单筛选/截断/统计/旧响应/隔离的定向实现与测试完成；主仓全量后端编译仍受他项 WIP 阻塞，联调部署与真实交易所记录未验证，不可标为可部署。** 下一编号仅交接 `13 · OKX 模拟盘全流程`，本轮到此停止。

## 2026-12-19 · 28A/28B · 策略生命周期修复

### 范围

- 只实施第 28 项补充提示词的 28A（版本绑定与风险保护）和 28B（可追溯准入）；未部署服务器、未调用 OKX 私有接口、未下单/撤单、未提交或推送 Git。
- 账户模式继续只有 OKX 模拟与实盘；实盘保持独立授权，生命周期绑定不用于实盘启动。

### 28A 实现

- `QuantLiveService`：模拟受管启动在同一事务写入 `STARTING` 会话与生命周期绑定；`start()` 校验 `OBSERVING` 冻结版本、模板/合约/周期/参数摘要和模拟环境，绑定失败回滚；`SessionData` 返回版本 ID、绑定状态、管理类别、摘要、revision 与门禁消息。
- 新风险门禁失败关闭：缺绑定、绑定摘要/账户/参数不一致、版本服务或事务不可用均关闭新增风险；仅部署截止时间前无绑定历史实例按 `quant_strategy_legacy_scope` 兼容。
- 暂停/淘汰写入 `quant_strategy_risk_boundary` 生效边界；执行轮询幂等查单/撤单既有入场，记录 `CANCEL_PENDING`、`ACCEPTANCE_UNKNOWN`、`CANCEL_UNKNOWN`、`TIMEOUT` 等，未知回执不重发；减仓、平仓、保护单和应急撤单保留。
- BTC 独立事件路线明确为 `UNMANAGED_EVENT`，拒绝 `lifecycleVersionId`，并显示不受冻结版本绑定、仍受事件资格/紧急保护/撤单/平仓约束。
- 前端 `QuantStrategiesView.vue`：模拟启动强制选择模板/合约/周期匹配的 `OBSERVING` 冻结版本，启动回执展示绑定结果；实盘不显示/不发送版本字段。

### 28B 实现

- 新增 `quant_strategy_admission_evidence`、`quant_strategy_manual_review` 与 `V12_28B__strategy_lifecycle_evidence.sql`；绑定审计列由运行时 schema 幂等补齐。
- `POST /api/quant/research/lifecycle/versions/{id}/evidence` 只提交来源坐标，服务端核验并签发不可变证据 ID；支持正式研究作业、样本外冻结版本和第 29 项报告，保存来源/版本/账户实例/数据快照/判定/有效期/摘要。
- 预览与确认改为 `evidenceIds`，拒绝前端 `evidence` 布尔判定；确认重新校验版本、摘要、账户实例与过期时间。人工审核独立保存审核人、理由、确认版本、内容/准入摘要和证据包摘要，从 `PENDING_MANUAL_REVIEW` 迁移必须单独提交。
- 第 29 项通过 `QuantStrategyForwardEvidenceSource`/`QuantForwardEvidenceBridge` 只读桥接；第 29 项缺失、失败、过期或不属于绑定实例时阻断。
- 前端 `StrategyLifecyclePanel.vue` 移除机器判定表单，增加正式证据绑定/列表与独立人工审核区；`strategyLifecycle.js` 严格校验新响应并拒绝伪造判定字段。

### 实测与缺口

- 后端定向：`QuantStrategyLifecycleServiceTest` 11、`QuantLiveExecutionMySqlModeTest` 9、`BtcEventAutomationEligibilityTest` 1、`QuantStrategyLifecycleAuthorizationTest` 2，合计 23 项通过；H2 MySQL 模式与 Mockito OKX 替身。
- 前端定向：`node --test tests/item28.test.mjs tests/quantLiveInstances.test.mjs` 22 项通过；`npm.cmd run typecheck` 通过。全量 591 项中 589 通过，2 项失败位于未修改的 `phaseThree.test.mjs`。
- 主仓完整 Maven 编译在收尾时受并行会话在途 WIP（`QuantSafetyService`/`QuantRiskEvaluator`/`QuantForwardValidation*` 等）阻断，本项定向已通过 `javac -parameters` + `surefire:test`；并行改动完成后需重跑完整构建与全量测试。
- 真实 MySQL、真实 OKX 模拟盘、服务器部署/回退、浏览器交互和实盘均为**待验**；BTC 事件路线的真实模拟盘资格需部署方验证。

详细文件清单、操作路径、迁移、发布与验证命令见 `docs/V12_ITEM_28A_28B_DELIVERY.md`；发布手册见 `release/v12-28/RUNBOOK.md`。

状态：**第 28 项 28A/28B 本机实现与定向验证完成；主仓全量构建受并行 WIP 阻断，真实模拟盘/服务器/部署未验证，不可标为可部署。** 下一编号仅交接 `29 · 前向盈利验证`，本轮到此停止。

## 2026-12-19 · 20 · 资本使用效率修复（追加，不改写上文）

### 范围与边界

- 只修 CoinScope V12 编号 `20`。复用 17 的保证金快照与 18 的持久化净收益流水；未修改 17/18 主实现，未开始其他编号。
- 使用 H2 MySQL 模式、本地替身与固定时钟；未调用 OKX、未访问业务库或服务器、未部署、未推送 Git。保留工作区并行任务改动。
- 上文 2026-12-18 编号 20 记录保留不改；其中“超出阈值整段记为缺口/尾段按裁切窗长判定”的口径由本节修正。

### 修复内容

- `QuantCapitalEfficiency`：每个有效保证金样本按**原始采样时刻**计算有效截止 `min(下一采样时刻, sampledAt + maxGap)`，分别输出 `coveredSegments` 与 `expiredSegments`/`gaps`；超出有效截止的部分记为 `SAMPLE_EXPIRED`（相邻间隔超阈值记为 `LONG_GAP`），不再把窗口前 10 分钟采样裁成 12 分钟覆盖。有效期恰好等于最大时效仍有效；有效段与缺口必须完整划分窗口，否则 `COVERAGE_PARTITION_INVALID` 失败关闭。
- 覆盖为零时，资金占用时间与平均占用均返回 `null`，不再写 0；分母说明可由 `capitalTimeUsdtSeconds / coverageSeconds` 复算。窗外锚点单列 `outsideAnchorUsed`；样本资格按 `[from, to)` 计数。
- `QuantCapitalEfficiencyService`：删除“实时账户标识未知时取快照表唯一旧 UID”的回退；只接受当次可信 `source.accountId()`。捕获并复核 `credentialVersion()` 与账户/环境，查询期间凭证轮换或身份变化时返回 `ACCOUNT_IDENTITY_CHANGED` 且不展示数据。
- `QuantPersistedNetIncome`：把一次读取的 `SyncState` 传入读取器，避免二次读状态竞态；只有存在已提交覆盖水位（`coveredFrom/coveredTo/lastSuccessAt`）且完整包含查询区间时，才允许在 `RUNNING` 新同步期间沿用，并输出 `numerator.watermark`（状态、是否已提交/沿用/覆盖查询、已提交水位、当前运行窗口、runId、原因）。未提交游标或部分页不算覆盖；账单查询改为左闭右开 `[from,to)`，逐笔复核范围、币种与算术。
- 前端 `capitalEfficiency` 类型/校验器与 `QuantCapitalEfficiencyPanel`：校验新增覆盖段、过期段、耗时与水位一致性，并展示“已覆盖段”“已提交覆盖水位/当前同步窗口”；新增 `SAMPLE_EXPIRED`、`ACCOUNT_IDENTITY_CHANGED` 等原因标签。未知旧响应仍兼容。

### 新增/修正场景

- 原始采样时刻反例（查询前 10 分钟唯一 100 USDT 样本、窗口 12 分钟、最大时效 20 分钟）：只覆盖 600 秒、过期 120 秒、平均占用 100 USDT、效率为空；不再显示 720 秒全覆盖。
- 有效期恰好到截止与窗外锚点：`from - 10m` 样本、20 分钟时效、10 分钟窗口覆盖完整且效率可算；超龄锚点不覆盖。
- 断档分区：20 分钟间隔/10 分钟上限只覆盖样本有效段，余下区间为过期缺口；空快照只生成一个互不重叠的整窗缺口。
- 零占用、总缺口、错 UID、币种/范围/账户逐项核对、同窗重复调用与乱序输入结果一致。
- 新同步运行：沿用已提交且覆盖查询的水位时标明 `reused=true`；未提交游标、无提交水位或水位未覆盖终点时失败关闭；凭证版本在读取期间变化时失败关闭。

### 验证命令与实际结果

```text
# 隔离编译（临时 classpath，主仓被并行 WIP 阻断时仍可验证本编号源码）
QuantCapitalEfficiencyTest + QuantCapitalEfficiencyServiceTest
+ QuantCapitalEfficiencyControllerTest：30 tests, 30 passed, 0 failed

# 合并运行中 QuantCapitalEfficiencyAuthorizationTest 的 2 项亦通过；
# 当时唯一失败为随后确认不可达（账单入库阶段已拒绝非 USDT）而删除的测试夹具

# 主仓 Maven 定向（仍被无关并行改动阻塞）
mvn -B -ntp -o -f backend/pom.xml \
  "-Dtest=QuantCapitalEfficiencyTest,QuantCapitalEfficiencyServiceTest,QuantCapitalEfficiencyControllerTest,QuantCapitalEfficiencyAuthorizationTest" test
-> COMPILATION ERROR（6 errors）：QuantLiveService/QuantSafetyService、QuantRiskEvaluator、
   QuantForwardValidation*；均非编号 20 改动，未修改这些文件

# 前端
node --test tests/item20.test.mjs -> tests 10, pass 10, fail 0
npm.cmd run typecheck -> exit 0
npm.cmd run build -> Vite 7.3.8 built in 7.99s
```

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 采样有效截止、已覆盖/过期段、缺口不出效率 | 本机已验证 | 后端纯模型 + 临时 H2 服务共 30 项通过；反例为 600s 覆盖/120s 过期 |
| 去掉旧 UID 回退、身份/凭证轮换失败关闭 | 本机已验证 | 唯一旧 UID 且实时身份为空、读取期间 `credentialVersion` 变化均不出数据 |
| 新同步期间沿用已提交水位 | 本机已验证 | `RUNNING` + 已提交覆盖可沿用并输出 watermark；游标进度不得当覆盖 |
| 响应契约与只读展示 | 本机已验证 | 前端 10 项、类型检查、生产构建通过 |
| 主仓全量后端测试/认证集成 | 未完成（他项阻塞） | 定向 Maven 编译被 QuantLiveService/QuantRiskEvaluator/QuantForwardValidation* 等并行 WIP 阻断 |
| 浏览器端到端、服务器、部署/推送 | 按约束未执行 | 本轮未跑浏览器脚本、未访问交易所或服务器、无 Git 提交/推送 |

状态：**编号 20 的定向修复与本地隔离验证完成；覆盖/过期段、旧 UID 回退、凭证轮换失败关闭与已提交水位沿用均有可复跑测试。主仓全量后端编译仍受其他并行任务阻塞，未做浏览器/部署/真实交易所验证，不可标为可部署。**

### 对抗审查后的追加修正（同轮 20，不改写上文）

- `RUNNING` 且当前同步窗口与查询区间重叠时，不再直接读取实时账单表；返回 `INCOME_SYNC_IN_PROGRESS`，已提交水位仍显式输出但不标 `reused`，避免把运行中的部分页混入旧提交水位。只有活动窗口与查询区间不相交时，才允许沿用已提交水位。
- 前端校验器进一步核对：水位必须与报告 `from/to` 绑定；`reused` 只能发生在 `RUNNING` 且水位覆盖查询时；有覆盖段/过期段时按顺序完整分区窗口，重叠或空洞拒绝；不可用报告不把“未分析”显示成“无缺口”。
- 面板口径由“最大允许采样间隔”改为“样本最大时效/相邻间隔上限”；`runId` 标注为当前同步运行。剩余缺口：17/18/网关若在轮换后不刷新旧 UID，或在分页中途换凭证继续写旧 UID，编号 20 只能靠读取期间复核现有凭证版本和环境/账户 SQL 隔离，无法识别上游已写入旧 UID 的混账；该上游修复仍属 17/18。

```text
# 修正后的后端隔离 JUnit：31 tests, 31 passed, 0 failed
# 修正后的前端：item20 tests 10, pass 10, fail 0；typecheck exit 0；Vite build success
```

# 最终重试主仓 Maven：仍 COMPILATION ERROR（5 errors），错误位于
# QuantLiveService/BtcEventExecution、QuantRiskEvaluator、QuantForwardValidation*；
# 均属并行 WIP，未在编号 20 中修改。

## 2026-12-19 · 22 · 价格行为研究修复

### 范围与边界

- 只修复 `22 · 价格行为研究`，未改写历史记录；未修改 20、21、23 及并行 WIP 模块。
- 验证只使用 H2、`FakeCandleSource` 和本机合成 4H K 线，不访问真实业务库、凭证、交易所、服务器或付费服务；未下单、撤单、平仓、调杠杆、启用策略、部署或推送 Git。
- 主工作区存在并行会话造成的非 22 号编译错误；后端验证使用 `HEAD` 干净后端快照叠加本轮 `crypto/PriceBehavior*`、迁移和 `application.yml`，不把该快照测试冒充当前脏工作区全量构建。

### 实现

- 评估失败关闭：原观察 61 根摘要缺失、不一致或无法重建时保留观察并写入 `UNVERIFIED`，`triggered=false`、无绩效值；K 线冲突（含 OHLC/成交量/报价量差异）及无效数值写 `DATA_GAP`，不再写 `NaN` sentinel；`number/mean/数据库写入` 对非有限值输出 `NULL`。
- 摘要与计数：`summary` 的 `triggered/resolved/performance` 只计重建 `MATCHED` 的有效信号和已结结果；新增方向/市场/总计 `pendingVerification`；错配或不可重建记录不会占重叠窗口或混入均值。
- 版本与更正：新增不可变 `price_behavior_observation_revision`，每次初始化、验证、未满窗口推进、旧错配修正或未应用复算都写任务号、尝试号、摘要、前序修订、应用标志和完整载荷；已核验结论不被缺数或不一致复算覆盖，未应用尝试保留为 `applied=false` 修订记录。
- 未来行情：仅 `PENDING` 可随新窗口推进；已结观察重跑只复用，不用后续行情改写旧信号或旧结果；原 61 根窗口外的冲突不参与重建，前瞻窗口外的冲突不影响结果。
- 重叠去重：局部任务按受影响 `instId+direction` 读取该评估版本全部历史链后重算，保证局部与全量重跑得到相同 `overlapSkipped` 和汇总；待核验/缺行/未满不占有效重叠名额。
- 任务恢复：任务登记时冻结观察、已收盘 K 线、市场错误与输入摘要；新增 `attempt/max_attempts/recovery_count/lease_owner/lease_until_ms/input_json`。启动和定时扫描恢复 `QUEUED`；`RUNNING` 租约过期（含旧版无租约行）写 `lease_expired` 后保留冻结输入重排，或达到尝试上限/缺少冻结输入进入 `FAILED` 明确终态；所有领取、进度、样本、终态均用 owner+attempt 租约围栏。
- 事件一致性：新增 `price_behavior_task_event`；排队、领取、租约失效、重排、完成、失败事件与任务状态在事务内写入，终态事件包含与任务一致的 `resultDigest`、结果/失败原因和尝试号。
- 幂等回查：同键同原始请求（含省略时间时）按稳定请求摘要返回原任务；补齐并发唯一键竞争处理；任务列表支持 `idempotencyKey` 过滤，新增任务事件接口；前端提交前按账号保存待确认幂等键/请求，超时或 5xx 后按幂等键查询或复用同键重试，明确 4xx 才清除。
- 页面生命周期：关闭页面不取消后端任务；活动任务约 3 秒只读轮询，卸载只停轮询/取消 HTTP 请求；重开页面恢复待确认提交与任务详情；页面展示待核验、输入窗口、修订链、尝试/恢复次数和任务事件。
- 迁移与配置：迁移扩展为六张表并保留旧表升级路径；`PriceBehaviorResearchSchema` 启动时幂等补齐恢复字段。新增 `COINSCOPE_PRICE_BEHAVIOR_LEASE_MS=120000`、`COINSCOPE_PRICE_BEHAVIOR_MAX_ATTEMPTS=3`，发布模板、示例清单、RUNBOOK 和打包脚本同步六表/事件/恢复说明。

### 验证命令与实际结果

```text
# 隔离快照（HEAD 后端 + 本轮 22 文件），Maven 3.9.12 / Java 21
mvn -B -ntp -o -f <snapshot>/backend/pom.xml -Dtest=PriceBehavior*Test test
Tests run: 28, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

# 同一隔离快照全量后端
mvn -B -ntp -o -f <snapshot>/backend/pom.xml test
Tests run: 815, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS

mvn -B -ntp -o -f <snapshot>/backend/pom.xml -DskipTests package
BUILD SUCCESS

# 前端专项与 22 文件最小类型入口
node --test tests/priceBehavior.test.mjs
tests 7, pass 7, fail 0

vue-tsc --noEmit ... src/env.d.ts src/utils/priceBehavior.js src/components/PriceBehaviorPanel.vue
exit 0
```

- 后端 28 项专项覆盖：旧 61 根摘要错配、原窗口缺根不可重建、前向冲突（含成交量冲突）、无效数值、窗口外历史和前瞻外冲突、待核验排除有效统计；未来行情仅推进 `PENDING`；已核验结论不被回归复算覆盖；修订链 `PENDING_ADVANCE` / `REJECTED_CORRECTION`；局部/全量重叠一致；登记后源观察与行情变化仍从冻结输入恢复；`QUEUED` 重启恢复、租约过期重排完成、尝试耗尽明确失败、旧版无租约/无冻结输入明确失败、终态与事件摘要一致、省略时间请求在时钟推进后幂等回查及列表过滤。
- 迁移测试用 H2 MySQL 模式验证六表、重复初始化保留旧行，并验证启动幂等列升级路径；DDL 与 `release/v12-22/migrations/` 内容一致。
- 前端 7 项专项覆盖 `UNVERIFIED`/待核验解析、修订链、任务事件/尝试/恢复字段、幂等待确认记录跨刷新保留、按幂等键查询接线、3 秒轮询接线和汇总到观察输入窗口钻取。
- 全量前端在本轮曾执行：598 项中 595 通过，3 项失败均在未修改的 `phaseThree.test.mjs`（安全面板/响应夹具）；本轮开始时全仓 typecheck 与 Vite build 通过。追加复核时并行会话删除了未跟踪的 `forwardValidation.ts` 并在 `researchJobsPanel.ts` 留下未使用符号，全仓命令随后被他项阻断；22 文件最小 `vue-tsc` 入口仍为 exit 0，未修改这些无关文件。
- 证据日志：`output/v12-22-fix-backend-targeted.log`、`output/v12-22-fix-backend-full.log`、`output/v12-22-fix-backend-package.log`、`output/v12-22-fix-frontend-targeted.log`、`output/v12-22-fix-frontend-isolated-typecheck.log`；被并行 WIP 阻断的全仓尝试保存在 `output/v12-22-fix-frontend-typecheck.log` 与 `output/v12-22-fix-frontend-build.log`。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 摘要/缺口/无效数值失败关闭与有效统计排除 | 本机已验证 | 13 项评估测试 + 服务摘要错配/修订测试；H2 合成数据 |
| 局部/全量重叠一致 | 本机已验证 | 邻接起点前全历史重算；专项测试一致 |
| 冻结输入、租约恢复、终态事件、幂等回查 | 本机已验证 | 服务重建/租约过期/尝试耗尽/旧任务迁移/时钟推进测试；事务事件与结果摘要一致 |
| 页面恢复、轮询、修订链和待核验展示 | 本机已验证（无新浏览器证据） | 前端 7 项、最小 `vue-tsc`；未运行 Playwright 新场景 |
| 后端全量与构建 | 隔离快照已验证 | 815 项通过（2 跳过）、package 成功；当前主工作区仍受他项脏改动阻断 |
| 真实 MySQL/重启/周期、浏览器端到端、服务器发布 | 未核验/按约束未做 | 无真实 MySQL/进程故障注入、无浏览器截图、无镜像摘要/部署/回退/推送；未生成新发布候选包，不可标为可部署 |

状态：**第 22 项本轮失败关闭、修订链、局部去重与任务恢复修复已完成本地隔离自动化验证；主工作区全量构建仍受其他并行 WIP 影响，未做真实 MySQL/浏览器/部署验证，不可标为“可部署”。** 本轮仅处理 22，下一编号未实施。

## 2026-12-19 · 02 · OKX 凭证核验失败状态

### 范围与边界

- 只修复编号 02。未开始其他编号，未改写历史日志，未提交或推送 Git。
- 仅使用合成凭证、Mockito 替身和本地临时目录；未读取或覆盖真实凭证文件，未请求 OKX 交易所，未访问业务数据库、服务器或现有服务，未部署。

### 根因与实现

- 后端 `OkxConnectionsController`：核验异常时不再删除历史成功记录，而是记录失败尝试时间与脱敏原因；GET/保存/核验响应新增 `state`（`VERIFIED`/`FAILED`/`UNCHECKED`）与 `lastSuccessAt`。失败响应保持 `readable=false`、权限为空、交易权限关闭，并保留可追溯的上次成功时间；重试成功清除失败状态并刷新权限。失败原因会按已保存凭证值做脱敏。
- 前端 `OkxConnectionsView.vue`：失败和超时（`ECONNABORTED`/`ETIMEDOUT`）在 `catch` 中立即把当前环境置为 `FAILED` 或 `UNRESOLVED`，不再沿用本地旧的 `readable=true`；显示“上次成功时间”，失败分支不再渲染旧“正常”。按环境保存请求序号，丢弃同一环境的迟到响应；合并响应时只更新目标环境，另一环境保持隔离；加载响应若与核验/保存并发则丢弃，避免旧快照复活。清理状态不调用保存接口。
- 新增 `frontend/src/utils/okxConnections.js` 承载状态归一化、失败/超时转换、环境隔离合并与请求序号；`phaseOne.js` 校验新状态字段；`SystemView.vue` 的总览徽标同步区分已核验、核验失败、待核对和待核验。

### 验证命令与实际结果

```text
# 后端：仅编译本项控制器与测试（主仓 Maven 全量编译被无关并行 WIP 阻断）
javac ... OkxConnectionsController.java
javac ... OkxConnectionsControllerTest.java
mvn -B -ntp -o -f backend/pom.xml surefire:test -Dtest=OkxConnectionsControllerTest
Tests run: 6, Failures: 0, Errors: 0, Skipped: 0 - BUILD SUCCESS

# 前端专项与既有回归
node --test tests/phaseOne.test.mjs tests/okxConnections02.test.mjs
tests 13, pass 13, fail 0

# 构建
node node_modules/vite/bin/vite.js build
Vite 7.3.8 transformed 889 modules; built in 11.22s; exit 0
```

- 后端 6 项覆盖：保存前核验失败不落盘、成功后失败保留 `lastSuccessAt` 且 `readable=false`、失败后重试恢复并刷新权限、保存失败保留旧核验状态、超时类失败记录待核对且响应不含合成密钥、重启后仍需重新核验。
- 前端 9 项覆盖：成功后失败、成功后超时、重试恢复、权限刷新、跨环境隔离、迟到加载响应不复活旧正常、刷新页面读取持久化失败状态、403 权限拒绝不重存凭证、脱敏与页面不再出现旧的 `readable ? 正常` 分支。
- 全量前端测试为 `599 tests, 588 pass, 11 fail`；11 项失败全部位于无关并行改动 `researchJobsPanel.ts`、`phaseThree.test.mjs`、`marketState.test.mjs`。全量 `vue-tsc` 亦仅报告上述 `researchJobsPanel.ts` 的缺失符号/类型错误；本项文件未产生类型错误。
- 主仓完整 Maven 编译失败于无关并行文件 `ResearchJobController.java:130` 与 `ResearchJobService.java:104` 的参数数量不匹配；本项控制器已单独编译并通过专项 surefire。

### 交付状态与缺口

| 项目 | 状态 | 证据或缺口 |
|---|---|---|
| 成功后失败/超时不再显示旧正常，标注上次成功时间 | 本机已验证 | 后端 6 项、前端 9 项专项通过 |
| 重试恢复、刷新权限、跨环境隔离、迟到响应 | 本机已验证 | 同上；失败界面清理零 PUT 请求 |
| 脱敏与保存失败不覆盖有效配置 | 本机已验证 | 合成密钥响应断言 + 临时目录持久化测试 |
| 浏览器端到端、服务器/真实 OKX、部署/推送 | 按约束未执行 | 本轮仅使用本地替身与 SSR 页面断言，未访问真实凭证或交易所 |
| 主仓全量后端/前端与类型检查 | 他项阻塞 | 均因并行 WIP 文件失败，未修改这些文件 |

状态：**编号 02 本机实现与专项验证完成；主仓全量编译/测试仍受其他并行编号阻塞，未做浏览器与部署验证，不可标为可部署。**

## 2026-12-19 · 26 · 样本外验证修复（保留期独立性、执行锁与重试语义）

### 范围与边界

- 只修复编号 `26`，下一编号仅交接 `27` 的合格证据读取；未改 `27` 的排名、淘汰或竞争计算业务，未提交或推送 Git。
- 仅使用合成 K 线、H2 MySQL 模式、Mockito 与本地 loopback；未打开任何正式保留集，未访问真实业务库、服务器、凭证或交易所，未下单、撤单、平仓或启用策略。
- 旧候选包基于修复前协议，本机未重新生成可部署发布包；修复后协议版本为 `oos-walk-forward-2` / `PLAN_SCHEMA_VERSION=2` / `evidenceVersion=oos-evidence-v2`，不得与旧任务摘要混用。

### 根因与实现

- **独立性登记**：`holdoutKey` 从端点哈希升级为绑定 `schemaVersion/dataset/instId/bar/intervalMs/holdoutStartMs/holdoutEndMs/observationType`；`quant_oos_holdout_claim` 新增数据集、标的、周期、区间、执行锁摘要与观察类型列，保留期统一绑定逻辑数据集 `coinscope-market-candles`。
- **原子相交检查**：新增 `quant_oos_holdout_scope` 持久锁行；`reserveHoldout` 在事务内按“数据集+标的+周期+间隔”加 `FOR UPDATE` 行锁，再以半开区间 `window_start_ms < 新结束 && window_end_ms > 新开始` 查询所有 `CLAIMED/OPENED/COMPLETED/FAILED_CONSUMED/INTERRUPTED` 记录。平移一根且重叠 300 根拒绝；边界恰好相接允许；跨任务并发只有一个可原子预占。等待重试在预占前同样重新判交叠，若期间已有相交窗口揭示则标记 `OVERLAP_BLOCKED`。
- **执行锁**：计划锁定并校验 `algorithmVersion`、模板与策略版本、`strategyCodeDigest`、引擎版本/CTA commit、撮合规则、完整合约规格（`ctVal/lotSz/minSz/tickSz` 等）及成本/单位数量/报价单位/资金费/随机种子。Java 创建与开发/留出前均重新构造当前锁，Python 在读取数据前再次核对；`ctVal 0.01→0.02`、策略代码摘要、引擎、撮合规则或策略版本变化均返回 `NEEDS_PLAN_REBUILD`，不更新原计划摘要；已得出结论的原版本仍可按版本回查缓存。
- **保留期状态机**：`WAITING_FOR_DATA` 仅由不读取 OHLCV 的时间戳/计数覆盖预检触发，记录 `noHoldoutDataOpened=true`、`retryableSameVersion=true`，重启后可用原版本重试。预占后先落 `OPENED` 审计再读取样本；成功为 `COMPLETED`，打开后失败为 `FAILED_CONSUMED`，租约过期未完成由恢复逻辑标为 `INTERRUPTED`，上述状态均不可重新标为独立新样本且保留事件日志。历史盲测与预注册前向观察显式存于计划、占用与结果。
- **覆盖预检**：`CandleHistoryReader.coverage` / `CryptoMarketDataService.coverageWindow` 只读已确认时间戳计数；非分层模式用旧表派生计数，分层模式取热表与 ClickHouse `FINAL` 冷表时间戳并集去重，不解析 OHLCV、不访问 OKX、不写库；冷层失败向上传播，由上层保守处理。
- **前端**：`outOfSample.js` 严格校验 schema 2/执行锁/数据集/观察类型与新状态，区分 `WAITING_FOR_DATA`（未打开可重试）、`CLAIMED/OPENED`（已预占/已打开）、`COMPLETED`（已得出结论）、`INTERRUPTED`（中断不可重试）、`OVERLAP_BLOCKED`（相交占用）与 `NEEDS_PLAN_REBUILD`；面板支持可选截止时间与观察类型并展示执行锁/代码摘要。
- **27 合格证据标识**：`QuantStrategyCompetitionService.outOfSampleReference` 只引用 `quant_oos_holdout_claim.status='COMPLETED'`、任务 `COMPLETED` 且执行锁与版本一致的记录，使用保留期占用记录的 `inputDigest/resultDigest` 和算法标识 `oos-walk-forward-2`；未修改 27 的排名算法或淘汰规则。

### 逐项验证

- Java 服务/摘要：16 项 `QuantOutOfSampleServiceTest` + 1 项 `QuantOutOfSampleSupportTest` 通过；覆盖平移重叠 300 根、边界相接、跨任务并发、等待期间发生相交占用、`ctVal` 与代码版本变化、缺数预检可同版重试、重启恢复、打开后失败消耗、进程中断、同版缓存回查、历史盲测与前向观察。
- Java 授权与 27 引用：3 项授权 + 15 项竞争服务测试通过；27 引用断言取到 `oos-walk-forward-2` 且摘要来自已完成保留期占用，未改变排名结果。
- 覆盖预检：`CandleHistoryReaderCoverageTest` 2 项、`ClickHouseCandleClientTest` 6 项、`TieredCandleStoreReadTest` 7 项通过；验证仅时间戳查询、冷热并集去重、冷层失败传播、旧表半开区间计数及非激活品种零读取。
- Python：`test_out_of_sample*.py` 13 项通过（含 `ctVal 0.01→0.02`、策略代码/引擎/撮合/策略版本变化、重叠 300 根、HTTP 422 `NEEDS_PLAN_REBUILD`）；`test_robustness.py` 17 项、`test_robustness_http.py` 4 项、`test_strategy_competition.py` 24 项通过。
- 前端：`node --test tests/outOfSample.test.mjs` 5 项通过；当前 `npm.cmd run typecheck` 被并行 WIP 的 `forwardValidation.ts`、`researchJobsPanel.ts` 报错阻断，本项文件无类型错误。

### 命令、实际结果与缺口

```text
mvn -B -ntp -o -f backend/pom.xml -DskipTests compile
BUILD SUCCESS

mvn -B -ntp -o -f backend/pom.xml \
  "-Dtest=QuantOutOfSampleServiceTest,QuantOutOfSampleSupportTest,QuantOutOfSampleAuthorizationTest,QuantStrategyCompetitionServiceTest,CandleHistoryReaderCoverageTest,TieredCandleStoreReadTest,ClickHouseCandleClientTest" test
Tests run: 50, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS

# PYTHONPATH 使用仓库 vnpy runtime、quant、quant/tests 与现有 quant-unlimited-venv site-packages
py -3.12 -B -m unittest discover -s quant/tests -p "test_out_of_sample*.py" -v
Ran 13 tests: OK
py -3.12 -B -m unittest discover -s quant/tests -p "test_robustness.py" -v
Ran 17 tests: OK
py -3.12 -B -m unittest discover -s quant/tests -p "test_robustness_http.py" -v
Ran 4 tests: OK
py -3.12 -B -m unittest discover -s quant/tests -p "test_strategy_competition.py" -v
Ran 24 tests: OK

cd frontend; node --test tests/outOfSample.test.mjs
tests 5, pass 5, fail 0
```

状态：**编号 26 的独立性登记、原子相交检查、执行锁、保留期状态机、覆盖预检与同版回查已在本机合成环境完成并验证；主仓后端编译及 50 项专项测试通过，Python 58 项相关测试通过，前端专项 5 项通过。未访问真实保留集/数据库/交易所，未重新部署、未生成可部署发布包，当前不可标为已部署；前端类型检查仍受无关并行 WIP 阻断。**

## 2026-12-19 · 18 · 盈亏日历分页续读与账单归属修复

### 范围与边界

- 只修复 V12 编号 18；未开始其他编号，未访问真实 OKX 账户、未部署、未重启服务、未提交或推送 Git。
- 使用 H2 临时数据库、Mockito/本地替身与隔离 `javac`/JUnit 运行；未清空任何已有账单或同步状态。

### 修复

- 将每次调度的页数预算与本轮运行累计统计拆分：响应 `pages` 为本次调用页数，`runPages` 为持久化累计页数；`maxPages=1` 时可跨调度推进持久化游标。
- 每页写入前在同一事务校验环境、可信 UID、运行编号、当前阶段、期望游标、凭证版本及窗口归属；最后一页 `TRANSFER -> DONE` 才推进 `covered_from/covered_to`。
- `replaceAuthentication` 立即清空旧 UID；`OkxTradingGateway` 新增账单绑定，读取配置后的 UID 与凭证版本在请求前后及账本提交期间保持一致，旧响应晚到会返回待核对而不是写入旧 UID。
- `quant_income_sync_state` 增加 `credential_version`，状态列放宽以保存 `NEEDS_RECONCILIATION`；旧状态缺少绑定时只返回脱敏定位、完整复核方案和 `automaticDataDeletion=false`，保留原流水与游标。
- 新增 `migrations/002_income_calendar_credential_binding.sql` 并同步建表、验证 SQL 与发布手册样例。

### 验证命令与实际结果

```text
mvn -B -ntp -f backend/pom.xml -Dtest=QuantIncomeCalendarServiceTest test
失败：主仓编译被无关并行文件的 4 个既有错误阻塞（AiCallSchema、AiGatewayService、
QuantLiveRepository、QuantStrategyCompetitionService），未修改这些文件。

隔离 javac + JUnit Platform（H2/本地替身）：
QuantIncomeCalendarServiceTest                        Tests run: 18, Failures: 0, Errors: 0
OKXDemoGatewayTest                                    Tests run: 62, Failures: 0, Errors: 0
QuantIncomeServiceTest                                Tests run: 25, Failures: 0, Errors: 0
QuantIncomeCostTest                                   Tests run: 22, Failures: 0, Errors: 0
QuantCapitalEfficiencyServiceTest                     Tests run: 18, Failures: 0, Errors: 0
QuantIncomeAttributionStoreTest                       Tests run: 2, Failures: 0, Errors: 0
```

- 18 项日历专项覆盖：单批上限跨调度游标推进、重启续读、收入/划转阶段切换、完整覆盖只在两阶段成功后推进、重复同步去重、旧运行编号/期望游标拒写、凭证切换时拒绝旧响应、新旧页交错、待核对后查询 fail-closed、旧页脱敏复核定位、旧表列/状态迁移、北京时间跨日。
- 相邻归因测试 `QuantIncomeAttributionServiceTest` 为 8/9（既有 `BigDecimal` 标度断言 `-3` vs `-3.000...`）；`QuantForwardValidationServiceTest` 在测试 setup 的 H2 SQL 语法处失败；两项均未修改对应生产逻辑，且不是本项变更引入。

### 未实测与状态

- 未执行真实 MySQL 8 的 `002` 迁移、真实 OKX 模拟/实盘账单、进程重启持久化、Docker/目标服务器部署和回退演练。
- 主仓完整 Maven 构建、前端全量测试/类型检查和浏览器截图未通过或未执行；主仓并行 WIP 文件仍有既有错误。
- 发布候选旧包 `output/releases/v12-18-income-calendar-20261218/` 未重新打包，不能标为可部署。

状态：**编号 18 本机修复与隔离专项验证完成；真实 MySQL/OKX、全仓构建、部署和回退证据缺失，保持不可部署。**

## 2026-12-19 · 24 · 因子自动挖掘修复复核

### 范围与边界

- 只修复 V12 编号 24；未开始其他编号，未访问服务器、业务库、真实凭证或 OKX 私有接口，未部署、交易、推送或提交 Git。
- 使用本地合成夹具、H2 MySQL 模式、Mockito、Python 本地回环 HTTP 和前端构建验证；未清空或改写既有任务数据。

### 修复

- `quant/factor_scan.py` 将成本后贡献改为顺序无关的等样本三分位：上下桶成员由因子值决定，桶内并列不依赖输入顺序；任一同值组跨过下界或上界时明确返回 `costAdjustedContribution=null` 和 `TERTILE_BOUNDARY_TIE_*`，不再把三分位无法分辨误算成数值。
- 开发段与留出段保存 `costEvidence`，包含版本化 `bucketRule`、总/有效样本数、完整有效样本索引与时间窗、上下桶均值/毛差/净贡献、边界并列标志、样本摘要和 `resultSha256`；试验与报告另存 `evidenceSummary`、`resultSummary` 和判定摘要。
- 研究方法口径升至 `methodVersion=3`、`searchVersion=2`、`decisionPolicyVersion=1`。`hypothesisKey` 保持原始假设稳定身份；`rawMetricsKey` 绑定冻结输入与原始假设；`evaluationKey` 另绑定本任务 `familySize`、IEEE-754 alpha token、判定政策和上述版本，禁止不同试验族/阈值命中其他任务的校正结论。
- `QuantFactorTaskWorker` 在冻结输入后先校验任务存储版本，旧版本任务失败关闭并保留冻结证据；响应校验新增当前试验族、alpha、样本门槛、政策版本、分桶规则、原始指标键、有效样本和结果摘要，证据不完整即拒绝落库。
- Java 跨任务完全重复只保存 `evidenceUse=REUSED_NOT_INDEPENDENT` 的来源包装，不把旧 p 值、留出段或成本贡献投影成本任务字段；页面和任务结果摘要分别统计独立候选与非独立复用。
- 新增保留期边界复核：按同一 `hypothesisKey` 比较已完成独立候选的留出结果时间窗，发现重叠时保留本次计算结果但标为 `DUPLICATE_REUSED / OVERLAPPING_HOLDOUT_NOT_INDEPENDENT / independentHoldout=false`，不计入新的独立保留期。
- 前端完整保留 `costEvidence`、`sampleWindow`、`selectionPolicy`、`evidenceSummary`、`result` 与复用来源；任务详情显示试验族、alpha、政策版本、分桶规则、有效样本、贡献为空原因、独立性和完整 JSON，可复制固定链接或下载完整任务证据。
- `/factors` 现为独立 `FactorResearch.vue` 入口并支持 `/factors?job=<id>#factor-tasks` 刷新恢复；`/quant-research?tab=factors` 保留兼容。`release/v12-24/RUNBOOK.md` 更新到新版本和复核项。

### 验证命令与实际结果

```text
py -3.12 -B -m unittest tests.test_factor_scan -v
Ran 28 tests ... OK

隔离副本 Maven（仅临时修正无关并行文件 ResearchJobService.freeze 参数阻断）:
mvn -B -ntp -o -f backend/pom.xml -Dtest=QuantFactorTaskServiceTest test
Tests run: 19, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

同一隔离副本:
mvn -B -ntp -o -f backend/pom.xml "-Dtest=AuthIntegrationTest#factorTasksRequireOperatorCsrfAndUseSessionOwner" test
Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

cd frontend
node --test tests/item24.test.mjs tests/proxyRouting.test.mjs tests/frontend-regressions.test.mjs tests/responsiveNavigation.test.mjs
tests 47, pass 47, fail 0

npm.cmd run build
889 modules transformed; build success

npm.cmd run typecheck
失败：仅无关既有 src/utils/forwardValidation.ts:65 未使用 integer，以及 :282 可能 undefined
```

- Python 28 项覆盖同值桶内重排、上下边界并列、边界并列重排不变、族大小/alpha 变化、原始/派生键拆分、无正成本后增量、有效样本/摘要、展开窗保留期重叠、搜索预算、HTTP 回环和白名单拒绝。
- Java 19 项覆盖跨族不复用旧结论、同族跨任务非独立复用包装、重叠保留期不新增独立确认、新 Worker 实例续用已完成组且不重写已终态试验、租约 fencing、版本不兼容失败关闭、任务结果摘要以及 Java/Python 共享键向量。
- 前端 47 项覆盖证据不被规范化丢弃、真实 Python/Java 证据字段、同分边界空贡献、重复和非正成本不进入候选、固定任务入口、下载/完整证据结构及相关路由/响应式回归。

### 未实测与状态

- 主仓 Maven 仍被无关并行 WIP `ResearchJobService.java:104` 的 `freeze(instId, bar)` 缺少第三参数阻断；未修改主仓该文件，24 的 Java 验证使用临时副本完成。
- 前端整库类型检查仍被无关既有 `forwardValidation.ts` 两条错误阻断；本项文件生产构建成功，相关测试和响应式回归通过。
- 未执行浏览器 E2E、真实 MySQL 进程重启、Docker、隔离部署或回退；旧候选包未重新打包，不得标为可部署。

状态：**V12 24 的顺序无关分桶、族/阈值证据键、非独立复用、保留期重叠防护、重启续用和独立任务页完整证据已在本机实现并通过定向验证；无浏览器、真实 MySQL 与部署证据，保持不可部署。**

## 2026-12-19 · 20B 修复 · 坏队首、幂等摘要、就绪校验、回退排空与状态契约

- 只修 `20B`；未修改交易库、未删卷、未发布或推送 Git，未启动或修改 Java 交易服务与 `quant:8091`。保留工作区既有 20A/20C/31 等并行改动。
- `quant/research_v12/repository.py`：
  - 领取事务内校验冻结输入；永久缺失、非法 JSON、非规范 JSON 或摘要不符时，给任务写 `FAILED` 结果、`frozen_input_failed` 诊断事件并释放重任务槽，随后继续领取下一有效任务，避免坏队首阻塞。暂时 `MySQLError` 回滚整笔事务并保持可重试；尝试号、租约与旧进程 `owner+token+attempt+lease` fencing 保持不变。
  - 请求摘要版本 2 纳入 `maxAttempts`；版本 1 旧任务按旧摘要公式核对并额外核对 `maxAttempts`，同键不同次数明确 `409`。提交端上限为准入上限，执行端配置通过 `min(记录 maxAttempts, Worker 限制)` 进一步收紧。
  - 就绪检查核对 001–008 精确版本集、已知校验值、8 张必需表与 API/Worker 角色所需表级权限；空库、部分迁移、摘要篡改、缺表或权限缺口返回不可用。
  - 状态汇总新增加 `heartbeat`、`claimEnabled/claimState`、`inFlight`、`consumable`、`queueState`、`executableQueueLength`、`drain.state`；关闭领取时队列只显示积压，不显示为可执行。
- `quant/research_v12/migration_contract.py` 与 `migrations/008_job_digest_version_and_worker_claim.sql`：固定迁移版本/摘要契约，008 增加 `research_jobs.request_digest_version`、`research_workers.claim_enabled`、`last_claim_at`；`migrate.py` 先验证打包 SQL 与契约一致。
- `quant/research_v12/jobs.py`、`worker.py`、`api.py`：接入摘要版本、执行端重试上限、角色就绪检查与 Worker 领取状态/优雅退出登记；Worker 退出时把自身标记为不可领取，避免回退后短暂显示可消费。
- `release/v12-20b/release.sh`、`wait_idle.py`：回退改为先仅重建 API 关入队，再优雅停止 Worker，由 `wait_idle.py` 同时核对 RUNNING、过期租约、重任务槽与入队关闭；空槽但有 RUNNING/过期租约返回 2 `PENDING_RECOVERY`，不再冒充排空；`release.sh` 对显式待恢复以退出码 3 报告并保留表。发布形状检查拒绝非研究服务依赖研究服务。`compose.research-v12.yaml` 与发布覆盖中 API/Worker 改为 `restart: unless-stopped`，迁移仍为一次性。
- `release/v12-20b/RUNBOOK.md`：同步迁移 001–008、摘要版本策略、最大尝试次数生效规则、回退顺序、显式待恢复与进程退出隔离恢复策略。

### 本机验证证据

```text
# 环境：Python 3.14.5 虚拟环境（依赖锁 20A venv）；本机 MySQL 8.4.13
# 全新临时数据目录；127.0.0.1:33306；仅独立 test schema，不使用业务库
py -B -m unittest quant.tests.test_research_v12_jobs -v
Ran 27 tests in 86.199s
OK

py -B -m unittest quant.tests.test_research_v12 -v
Ran 37 tests in 3.626s
OK
```

- 实际 MySQL 证据（27 项中 23 项使用临时 MySQL）：空库、部分迁移到 003、001–004 旧库升级到 008 且保留旧行、迁移账本篡改、API/Worker 权限缺口与补齐、坏摘要队首后健康任务领取、冻结输入整行缺失、暂时数据库异常回滚可重试、同键不同 `maxAttempts`、旧摘要兼容、Worker 上限收紧、回退暂停/重启接管/reused computed checkpoint/历史事件与结果保留、交易哨兵表与 DELETE/DDL 拒绝 `1142`。
- 替身/回环证据：`wait_idle.py` 回环 HTTP 替身验证重任务槽失活但仍有 RUNNING/过期租约时返回 2；完整 DRAINED 返回 0；入队仍开放时 `--require-intake-closed` 超时返回 1。暂时数据库异常通过注入 `pymysql.err.OperationalError` 验证事务回滚。

### 待核验与状态

- Docker daemon 本机不可达：未构建/加载真实镜像，未运行容器级 `apply → verify → rollback → apply`、容器重启恢复、隔离 MySQL 侧车或回退脚本；`restart: unless-stopped` 的真实容器行为、`release.sh` 的容器级排空与退出码 3 路径均待隔离主机核验。
- 未执行真实目标服务器发布、Java 进程启动对比与真实 4H 周期；基础 `compose.yaml` 未改，新增发布形状检查用于拒绝交易服务对研究服务的启动依赖。
- 状态：**20B 本机代码修复、替身与临时独立 MySQL 验证完成；镜像、容器重启、真实回退和目标环境证据缺失，候选仍不可标为可部署。**

## 2026-12-19 · 20C 修复 · SSE 分页、幂等上下文、调度缺口与运维状态

- 只修 `20C`；未部署、未重启服务、未访问服务器、业务库、交易所私有接口或真实凭证，未提交 Git。工作区保留并行 20B/16B 等改动。
- Java SSE：
  - `ResearchJobService.events()` 显式返回 `pageSize/hasMore`；`ResearchJobEventStreamer` 只在“可信任务终态且当前页未满”时关闭，满批尾页必须继续读取到空尾批。
  - 保留任务权限、心跳、`Last-Event-ID`/`after` 断线补读；事件序号必须严格连续，乱序直接发送 `EVENT_ORDER_INVALID` 并关闭，不再跳号推进游标。
  - 新增不读取终态结果的 `streamContext()` 做建立连接前的授权/存在性校验；结果接口暂时失败不会阻断历史 SSE 回放，详情读取可按 503 重试恢复。
- 幂等与恢复：
  - 手动与定时提交固定持久化 `jobType/instId/bar/parameters`；前端发送并比较完整固定参数 `{market,timeframe,candleCount}`；Java 复用同时核对键、类型、市场、周期和完整参数。
  - 按键恢复只接受顶层键一致、键精确匹配且上下文一致的唯一任务；移除“列表首项”兜底。未知提交继续只做 GET 找回，不自动 POST；相同上下文只查询，不同市场生成新键并保留旧待确认记录。
  - 待确认记录按账户作用域保存到本地持久存储；旧版只有 `pendingKey` 的记录标记为“上下文未知”，不猜测市场、不自动恢复，仅允许用户按唯一键人工找回。页面重开、换账户、详情失败保留待确认键均有回归。
- 调度缺口：
  - `ResearchScheduleState` 改为持久账本（`quant_research_schedule_bucket`、`quant_research_schedule_cursor`），按市场/周期/算法/收盘桶记录 `PENDING/PENDING_UNKNOWN/SUBMITTED/REUSED/SKIPPED/FAILED`、原因、尝试次数和 jobId。
  - `ResearchJobScheduler` 持久推进游标，可跨多个 4H 周期补查；`RESEARCH_SCHEDULE_MAX_CATCH_UP_BUCKETS` 控制范围，超出部分显式记 `BACKFILL_LIMIT`，`RESEARCH_SCHEDULE_MAX_ATTEMPTS` 限制重试；宽限期内先发现并持久待补桶，避免首次部署或停机丢桶。
  - 关闭调度/入队仅跳过缺失桶，不覆盖已有待补、未知或已提交桶；市场停用前先按键核对已有任务，瞬态 422/502/503/504 记待补。
  - `QuantTradingService.prepareClosedHistory()` 与 `QuantResearchService.frozenInput(..., closedAt)` 按原收盘时间固定 300 根历史 K 线，`observedAt=closeAt`，排除截止时间后的实时订单流/资金费率；数据迟到保持待补，恢复后仍使用同一原窗口和收盘自然键。
- 系统状态：
  - Java 透传 20B 的 `intakeEnabled/claimEnabled/claimState/queueState/executableQueueLength/workerHeartbeatState`，并独立计算 `workerHeartbeatValid/workerClockSkew/workerHealthy`；未来心跳不压成 0 岁，暂停领取不会被近期心跳覆盖。
  - `/api/quant/research/status` 合并调度账本的收盘待补、跳过、最近缺口与补查范围；系统页分别展示入队、领取、心跳、积压、未成功/跳过桶。缺失统计保持“未核验”，旧响应不再伪装 0 或正常。

### 本机验证证据

```text
# 冻结后端快照 + 冻结 4H 夹具；使用 H2/替身/本机回环，无真实 20B live 地址
mvn -B -ntp -o -f <snapshot>/backend/pom.xml \
  -DargLine=-Djdk.net.URLClassPath.disableClassPathURLCheck=true \
  -Dsurefire.useManifestOnlyJar=false \
  -Dtest=ResearchJobAuthorizationTest,ResearchJobSseIntegrationTest,ResearchJobTimeoutRecoveryTest,ResearchJobs20BIntegrationTest,MarketStateResearchJobServiceTest,MarketStateSettingsTest,QuantResearchServiceTest,QuantResearchControllerTest,ResearchStatusControllerTest,ResearchJobSchedulerTest test

Tests run: 69, Failures: 0, Errors: 0, Skipped: 2
BUILD SUCCESS

node --test tests/researchJobs.test.mjs tests/researchSubscription.test.mjs tests/researchStatusShape.test.mjs tests/proxyRouting.test.mjs
npm run typecheck
```

- Java 67 项执行通过：覆盖 SSE 3 事件×每批 1 条和满批尾页、空批、断线 `Last-Event-ID`、乱序拒绝、结果读取 503 时仍可回放、权限/CSRF、提交超时按键找回、错误键/参数/上下文拒绝、跨多周期补查、宽限期发现、数据迟到重试、并发/快速重复、关闭调度保留未知桶、H2 重启账本、原截止时间冻结、未来心跳、暂停领取、积压和状态契约。
- `ResearchJobs20BIntegrationTest` 2 项因未提供 `-Dresearch.live.url` 按设计跳过；未把“跳过”计为真实 20B 联调通过。此前工作区并行 20B 修复已提供 `claimEnabled/claimState/workerHeartbeatState`，Java 状态透传与前端解析按其新字段核对。
- 前端 49 项全部通过，其中含 22 项任务控制器/页面、16B 订阅与断线、状态形状及 3 项隔离代理：共享代理分类、真实 Vite 代理 SSE 增量转发、生产代理 SSE 增量刷新。`vue-tsc --noEmit` 通过。
- 原始日志：`output/v12-20c-final-backend.log`、`output/v12-20c-final-frontend.log`、`output/v12-20c-final-typecheck.log`。主工作区 `backend/target` 同时被其他会话构建，故 Java 证据使用冻结临时快照；未修改其产物。

### 待核验与状态

- 未运行真实 20B API/Worker 联调、真实 4H 时钟、Worker 中断/重启或浏览器经生产代理连接真实 Java→20B→Worker 的单条链路；未运行 Docker 镜像、隔离部署、回滚或交易栈隔离演练。
- 未重建 20C 候选发布包；旧候选包不包含本轮修复，不能继续作为本轮候选。
- 状态：**20C 本机修复、Java 回环/替身与冻结快照验证、Vue 单测/类型检查和隔离代理 SSE 验证完成；真实 4H、Worker 重启、发布与交易栈隔离证据缺失，当前不可标为可部署。**

## 2026-12-19 · 09 · 风险监控修复

### 范围与边界

- 只修复 V12 编号 09；保留工作区其他并行改动。未访问 OKX 私有接口、真实账户或服务器，未部署、交易、提交或推送 Git。
- 使用隔离临时后端副本（避免并行工作区 `target/` 竞争）、H2 MySQL 模式、Mockito/本地替身、前端 `node --test`、Vite 构建和类型检查。

### 修复

- 新增 `QuantRiskEvaluator`，风险页和执行侧共用同一套账户快照、环境、持仓/挂单、对账、预算和可用资金判断；执行侧仅评估将要提交的新增 `OPEN`，不改变既有生命周期、紧急保护、`CLOSE`/减仓或事件管理通道。
- `QuantContractSpec.contractValue` 统一按已验证 `ctVal * ctMult` 计算，缺失 `ctMult` 沿用 1，缺失/非法规格返回未知；风险页和 `QuantNotionalSizing` 共用该口径。2 张、价格 100、`ctVal=1`、`ctMult=2` 的名义敞口为 400 USDT；规格缺失时敞口与状态保持未知、`newRiskAllowed=false`。
- 环境缺失、DEMO/REAL 错配、断线、总敞口未知均阻断新增风险；执行锁内新增启动、普通/漂移策略开仓和 BTC 事件开仓门禁，被拒前不写入所有权也不调用交易所开仓提交。`QuantSafetyConfiguration` 提供分环境风险准入 bean；`QuantLiveService` 对不可用门禁 fail-closed。
- `QuantSafetyPanel.vue` 区分风险查询失败、保护状态未知与告警列表同步失败；保护未知时不再显示“允许新增”或“减仓保留”，保护相关控件禁用；工作台增加基于同一风险快照的摘要，告警同步失败不伪装成保护状态未知。

### 验证命令与实际结果

```text
# 隔离副本：%TEMP%\coinscope-v12-09-backend-7c2652025148457c95f057db8182b59e
mvn -B -ntp -o "-Dtest=QuantNotionalSizingTest,QuantSafetyServiceTest#contractMultiplierUsesVerifiedSpecAndMissingSpecStaysUnknown+missingAndMismatchedConnectionEnvironmentBlockNewRisk+newRiskAdmissionCountsPartialFillsExistingOrdersAndRejectsInvalidSnapshots+needsReconciliationOrderStaysVisibleAndBlocksNewRisk+missingValuationAndProtectionBlockNewRiskWithoutMarkingExposureZero+springWiresBothEnvironmentSafetyStacksWithIndependentRepositories,QuantLiveServiceTest#riskAdmissionBlocksStartAndPollOpeningButLeavesReduceOnlyClose+riskAdmissionBlocksStartBeforeSessionCreationOrOrderSubmission+riskAdmissionDoesNotBlockReduceOnlyClose+riskAdmissionBlocksDriftOpeningBeforeSubmit+realRiskAdmissionRejectsLowAvailableStartBeforeSessionInsert,BtcEventExecutionTest" -DfailIfNoTests=false test
Tests run: 20, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

mvn -B -ntp -o -DskipTests package
BUILD SUCCESS

node --test tests/phaseThree.test.mjs
tests 14, pass 14, fail 0

node --test tests/quantLiveInstances.test.mjs tests/frontend-regressions.test.mjs
tests 38, pass 38, fail 0

npm.cmd run typecheck
vue-tsc --noEmit -p tsconfig.json -> exit 0

npm.cmd run build
Vite 7.3.8 transformed 889 modules; exit 0
```

- 09 后端专项 20 项覆盖：已知乘数 400、缺失规格未知、空环境、DEMO/REAL 错配、低可用资金、部分成交与已有挂单、拟增敞口超限、启动拒绝无 session/order、普通与漂移开仓拒绝无提交、BTC 事件拒绝无 `eventEntry`、减仓 `CLOSE` 不被风险门禁阻断，以及 Spring 双环境安全/准入 bean 装配。
- 09 前端专项覆盖风险/保护/告警分别失败、保护状态未知、告警同步失败仍保留已核验风险、控件阻断、工作台摘要和同一执行口径文案；现有相关实例/平仓回归 38/38 通过。
- 前端全量 `npm.cmd test` 为 `610/611`，唯一失败为无关 `tests/marketState.test.mjs:249` 的既有市场状态 payload 断言（期望 `{}`、实际 `{market:'XAU-USDT-SWAP',timeframe:'4H',candleCount:300}`）；本项未修改该文件。
- 完整相关后端类（`QuantSafetyServiceTest,QuantLiveServiceTest,BtcEventExecutionTest,QuantNotionalSizingTest`）为 `146` 项中 `17` failures、`11` errors；失败集中在并行生命周期门禁 mock 与告警后台评价契约，09 新增/相关用例均通过，未将全量结果标为通过。

### 未验项与状态

- 未执行浏览器 E2E/截图；前端以单测、类型检查和生产构建验证。
- 未执行真实 MySQL 多进程重启、真实 OKX 模拟/实盘账户、Docker 镜像构建、隔离部署或回退。
- 发布候选、部署和真实交易均未执行；本项保持本地修复与自动化验证状态。

状态：**V12 编号 09 的风险评估统一、合约乘数、执行门禁与页面失败态已在本机隔离专项中完成验证；全量并行工作区仍有既有测试失败，浏览器、真实环境与部署证据缺失，不可标为已部署。**

## Q18/Q25 统一多空决策指标升级 · 2026-12-20

- 状态：本地已完成并运行，服务器发布待 SSH 入口恢复。
- 后端新增 `DecisionEngine`、`DecisionBoard`、`DecisionResearch` 和 `DecisionReview`。四市场各自补齐已收盘 15 分钟 K 线、4 小时区域、1 小时确认、资金费率、市场状态研究任务和因子分位。统一接口为 `GET /api/crypto/decisions`，返回 `execution=false`。
- 研究规则按训练、验证、留出分段选择 72 组规则。留出样本不足、研究任务未完成、成本后回撤不合格时返回“概率待验证”或“等待”，不会把因子分数当胜率。历史事件写入 `indicator_event`，可回看估算结果。
- 前端新增 `DecisionIndicator.vue`。量化研究首页、交易工作台和四市场对比共用同一接口。支持桌面、手机、支撑阻力带、入场/失效/目标线、确认箭头、历史回看和验证依据展开。旧研究任务、因子、回测、策略竞争、验证和 AI 入口收纳到“研究管理与原始记录”。
- AI 已保存并设为默认连接，模型为 `deepseek-v4.1-flash-1214`。本地正式 `/api/system/llm/test` 返回 `SUCCEEDED`。直接调用按保存连接版本授权，仍保留脱敏、幂等和审计。未写入源码或日志。
- 验证证据：前端 612 项通过，后端专项 41 项通过，Python 样本外 10 项通过。浏览器桌面 1400px 与手机 390px 已检查。四市场本地指标接口实际返回数据。
- 本地运行状态：frontend、backend、quant、research-api、research-worker、research-validator、mysql、clickhouse、market-proxy 均健康。首次启动时 Docker Desktop 因更新失败停机，重启 Docker Desktop 并启动依赖后恢复。
- 服务器限制：`ssh -p 24422 csx@121.43.39.86` 在当前时段连接超时，未上传镜像、未切换服务器 Compose 标签。既有服务器运行状态未修改。服务器部署必须在 SSH 入口恢复后重新执行并核对。

## 多空决策研究融合与动态可盈利门禁 · 2026-12-20

- 已将 `DecisionBoard` 扩展为双侧动态盈利门禁输出，包含公式版本、动态概率阈值、波动惩罚、资金费惩罚、风险缓冲、样本量、双倍成本净收益、回撤、稳定性差和失败原因。
- 已在 `/api/crypto/decisions` 快照中增加 `profitabilityGate.long/short`、`corePipeline`、`decisionStatus` 和 `latestFundingRate`。核心门禁按 15/10/30 样本、概率边界、压力收益、回撤与稳定性执行，缺核心链路时保持 `WAITING`。
- 已将 `DecisionIndicator.vue` 扩展为展示多空两侧门禁和核心研究流水线状态。`QuantResearchView.vue` 仅保留统一多空决策入口，独立研究导航不再渲染。旧 `/factors`、`/market-research`、`/quant-candidates`、`/quant-fusion` 和轮次链接回到统一入口。
- AI 自主研究组件移除手动“刷新已有轮次”和“立即运行一轮”按钮，保留服务器自动编排提示。研究任务与 AI 调度默认开关改为开启，供应商、预算和上游配置仍由服务端门禁控制。
- 验证命令与结果
  - `npm run typecheck`：通过。
  - `npm run build`：通过，Vite 7.3.8。
  - `docker compose build backend`：通过，Java 279 个源文件编译成功。
  - `docker run ... mvn -Dtest=DecisionEngineTest test`：5/5 通过。
  - 本地 Docker 栈重建后 backend、frontend、quant、mysql、clickhouse、market-proxy 与研究服务均健康。
- 本节初始记录的两个缺口已在后续修订中关闭，见下方补充记录。

## 多空决策融合收口补充 · 2026-12-20

- `DecisionResearch` 新增统一流水线适配器，读取策略竞争、生命周期、样本外和前向验证表，并把适配器开关、本期证据数量和收盘截止时间写入统一证据。`DecisionBoard` 不再为这三项写死 `WAITING`，而是由适配器状态驱动。没有本期封存证据时仍显示证据数量为 0，不伪造收益。
- Compose 与 Spring 默认打开价格行为、回测、因子任务、策略竞争、样本外和前向验证调度。盈利门禁仍独立检查样本量、压力收益、回撤、稳定性和动态概率，研究数据不足时继续失败关闭。
- AI 网关已接入本地保存的 DeepSeek 连接，模型 ID 为 `deepseek-v4.1-flash-1214`。通过 Java `POST /api/system/llm/internal/complete` 的真实调用返回 `status=SUCCEEDED`，响应模型与冻结连接一致。API key 只保存在被忽略的本地状态文件中。
- 前端旧页面、旧轮次和手动 AI 按钮断言已改为统一多空决策行为。全量 `npm test` 结果为 612 项通过、0 项失败。
- 实际容器快照已显示 competition、lifecycle、forward-validation 三个阶段为 `READY`。某些市场的 market-state、backtest 或 out-of-sample 仍可能因本期行情和样本不足为 `WAITING`，这是数据门禁结果，不是页面未融合。

以上三项适配器描述已按当前实现撤回。策略竞争、策略生命周期和前向盈利验证继续保留各自独立服务与原始记录，不再写入统一多空快照或核心流水线。

## 多空决策自动研究运行验收 · 2026-12-21

- Java 后端已将自主提案改为专用结构化 AI 调用，直接使用保存的 DeepSeek 连接和严格 JSON 研究 schema。通用分析提示词不再承担提案生成。
- 已修正 23–27 阶段的注册任务约束名，服务器调度无需浏览器或手动按钮即可顺序提交并轮询任务。
- 实际自动轮次 `1df25e74-a0f8-46d0-88dc-b5c63d289b2d` 已完成。23、24、26、27 为 `SUCCEEDED/CANDIDATE`，25 因单因子提案为 `NOT_APPLICABLE`，轮次结论为 `CANDIDATE`。DeepSeek 调用模型为 `deepseek-v4.1-flash-1214`，实际费用为 `0.001143 USD`。
- 本地连接状态补充了保守的非零成本上限，避免价格字段为 0 时被成本未知门禁阻断。API key 仍只保存在被忽略的本地状态文件中。
