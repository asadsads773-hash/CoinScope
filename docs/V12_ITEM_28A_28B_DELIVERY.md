# CoinScope V12 第 28 项（28A / 28B）交付记录

日期：2026-12-19  
范围：仅第 28 项策略生命周期的 28A 版本绑定与风险保护、28B 可追溯准入。未部署服务器，未调用 OKX 私有接口，未提交或推送 Git。

## 1. 28A 版本绑定与风险保护

### 后端

- `backend/src/main/java/com/stockvision/quant/QuantLiveService.java`
  - 模拟受管启动在同一个本地事务中写入 `quant_live_session`（`STARTING`）和 `quant_strategy_lifecycle_session` 绑定；事务管理器不可用时拒绝创建受管实例。
  - `start()` 在创建会话前校验冻结版本、模板/合约/周期/参数摘要和模拟账户；绑定写入失败会回滚会话。
  - `data()` / `SessionData` 返回 `lifecycleVersionId`、`lifecycleBindingStatus`、`lifecycleManagementClass`、`lifecycleBindingDigest`、`lifecycleEffectiveRevision`、`lifecycleGateMessage`。
  - `newRiskAllowed` 缺绑定、绑定摘要不匹配、实例参数与冻结版本不一致、账户不一致、版本服务异常均关闭新增风险；仅部署兼容截止时间之前的无绑定历史实例按 `quant_strategy_legacy_scope` 兼容。
  - 暂停/淘汰生效后，轮询中幂等查单/撤单已有未终结入场；区分 `CANCEL_PENDING`、`CANCELLED_OR_TERMINAL`、`ACCEPTANCE_UNKNOWN`、`EXCHANGE_NOT_FOUND`、`CANCEL_UNKNOWN`、`TIMEOUT`，未知回执禁止重发。减仓、平仓、保护单和应急撤单路径保持独立。
- `backend/src/main/java/com/stockvision/quant/QuantLiveRepository.java`
  - 新增生命周期兼容判定、生命周期对账订单事件记录。
- `backend/src/main/java/com/stockvision/quant/QuantLiveModels.java`
  - `SessionData` 新增绑定视图字段，并保留旧构造器兼容既有调用。
- `backend/src/main/java/com/stockvision/quant/BtcEventAutomation.java`
  - 明确 BTC 事件路线为 `UNMANAGED_EVENT`，状态返回 `lifecycleVersionEligible=false` 和门禁适用范围；配置请求携带 `lifecycleVersionId` 直接拒绝。
- `QuantStrategyLifecycleService.bindSession` 写入 `BOUND/MANAGED` 绑定、绑定摘要和版本 revision；暂停/淘汰/OBSERVING 迁移写入 `quant_strategy_risk_boundary` 逐实例生效边界。

### 前端

- `frontend/src/views/QuantStrategiesView.vue`
  - 模拟盘操作员启动前读取生命周期列表，只展示 `OBSERVING` 且模板/合约/周期匹配的冻结版本，强制选择并提交 `lifecycleVersionId`。
  - 启动回执校验并展示版本 ID、绑定状态、管理类别和门禁消息；实盘不加载、不显示、不发送该字段。
  - 生命周期版本加载前禁止启动。

## 2. 28B 可追溯准入

### 后端

- `QuantStrategyLifecycle.java`：新增 8 类 `EvidenceKind`。
- `QuantStrategyLifecycleSchema.java` / `QuantStrategyLifecycleRepository.java`
  - 新增 `quant_strategy_admission_evidence`、`quant_strategy_manual_review`、`quant_strategy_risk_boundary`、`quant_strategy_legacy_scope`，并幂等补齐绑定审计列。
- `QuantStrategyLifecycleService.java`
  - 新增 `POST /api/quant/research/lifecycle/versions/{versionId}/evidence`（`bindEvidence`），只接受来源坐标，服务端核验并签发不可变 `evidenceId`。
  - 来源：`RESEARCH_JOB`（正式研究作业结果摘要/判定/实例配置/所需门槛字段）、`OOS_VERSION`（正式样本外冻结版本、独立 holdout、结果摘要）、`FORWARD_OBSERVATION`（第 29 项服务端报告；通过 28A 实例绑定映射到 28 版本）。
  - 证据保存来源、版本、账户/实例、数据快照摘要与载荷、判定、签发/到期时间、证据摘要；确认前重新校验版本、摘要、账户/实例和有效期。
  - 状态预览/确认不再接受 `evidence` 布尔对象；请求改为 `evidenceIds:[{kind,evidenceId}]`，完整证据集合纳入预览摘要和确认校验。
  - 从 `PENDING_MANUAL_REVIEW` 迁移到 `OBSERVING`/`RETIRED` 必须单独提交 `manualReview:{decision,reason}`；审核人由登录主体写入，服务端同时保存确认版本 ID、内容摘要、准入摘要和证据包摘要。
  - 继续使用数据库行锁、`expectedRevision`、预览 TTL、requestId 幂等和同一事务写事件/人审/风险边界。
- `QuantStrategyForwardEvidenceSource.java` / `QuantForwardEvidenceBridge.java`
  - 对第 29 项采用只读桥接；第 29 项缺失或不可读时返回空证据并阻断，不伪造通过。
- `QuantStrategyLifecycleController.java`
  - 新增受操作员保护的 `POST /api/quant/research/lifecycle/versions/{versionId}/evidence`。
- `QuantStrategyLifecycleConfiguration.java` / `QuantStrategyLifecycleProperties.java` / `application.yml`
  - 注入可选第 29 项证据源，新增 `evidenceTtlSeconds` 配置（默认 30 天）。

### 前端

- `frontend/src/components/StrategyLifecyclePanel.vue`
  - 删除机器判定复选框和 `evidence` 布尔提交；新增“绑定正式证据”表单（只提交来源坐标）和证据列表（来源、版本、账户/实例、判定、有效期、摘要、过期状态）。
  - 预览/确认提交 `evidenceIds`；缺失、过期或未通过证据时禁用提交。
  - 独立人工审核区：审核人、确认版本 ID/摘要只读，填写理由及 APPROVE/REJECT，审核人由服务端认证主体保存。
  - 展示独立人工审核记录、风险边界和实例绑定。
- `frontend/src/utils/strategyLifecycle.js`
  - 新增证据类型/来源标签及严格校验；详情必须包含 `evidence`、`manualReviews`、`riskBoundaries`、`sessionBindings`；拒绝伪造 `passed`/`machineVerdict` 字段。

## 3. 迁移与发布

- 前端操作路径：
  - 模拟启动绑定：`量化策略` → 模拟盘 → `创建实时策略` → `模拟策略冻结版本` 选择 `OBSERVING` 版本 → 启动，回执显示版本 ID/绑定状态/门禁消息。
  - 证据与人工审核：`量化研究` → `策略生命周期` → 选择版本 → `绑定正式证据` 选择/输入来源坐标 → 绑定后在证据列表勾选本次证据 → 状态变更预览 → 人工审核区填写 APPROVE/REJECT 与理由 → 确认。
  - 暂停/淘汰：同一生命周期页面的状态变更入口；执行侧阻断与订单对账结果通过订单事件/审计查看。

- 新迁移：`backend/src/main/resources/db/migration/V12_28B__strategy_lifecycle_evidence.sql`（已复制到 `release/v12-28/migrations/`）。
- 发布手册：`release/v12-28/RUNBOOK.md` 已更新 28A/28B 边界、迁移顺序、验证清单和回退说明。
- 打包/校验：`scripts/package-v12-28.mjs`、`release/v12-28/release.sh`、`release/v12-28/manifest.example.json` 已纳入第二份迁移。
- 执行顺序：
  1. 读取/备份并确认无活动受管模拟策略影响；读取生产数据库前保持只读授权边界。
  2. 应用 `V12_28__quant_strategy_lifecycle.sql` 与 `V12_28B__strategy_lifecycle_evidence.sql`，再启动新版 backend 由 `QuantStrategyLifecycleSchema` 幂等补齐既有绑定表列。
  3. 模拟盘启动页选择 `OBSERVING` 版本；在生命周期页绑定正式证据，再预览/确认迁移。
  4. 失败回退到旧前后端镜像时设置 `COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=false`，保留全部新增表、风险边界、证据与人审记录，不执行 `DROP TABLE`。
- 可执行验证命令（本机 Maven wrapper 路径随环境调整）：

```powershell
cd backend
& mvn.cmd -B -ntp -o -DskipTests compile
& mvn.cmd -B -ntp -o '-Dtest=QuantStrategyLifecycleServiceTest,QuantStrategyLifecycleAuthorizationTest,QuantLiveExecutionMySqlModeTest,BtcEventAutomationEligibilityTest' test

cd ..\frontend
node --test tests/item28.test.mjs tests/quantLiveInstances.test.mjs
npm.cmd run typecheck
npm.cmd test
```

## 4. 实测结果

本机（H2 MySQL 模式 + Mockito 本地 OKX 替身，无真实交易所请求）：

- `QuantStrategyLifecycleServiceTest`：11 项通过，覆盖正式证据解析、29 缺失/失败阻断、证据过期、证据不属于版本、证据预览后过期、不同操作员确认阻断、人审独立记录、迁移幂等、并发审批、重启恢复。
- `QuantLiveExecutionMySqlModeTest`：9 项通过，覆盖受管启动与绑定事务、绑定写入失败回滚、参数/绑定不一致、重启后门禁、并发暂停与启动、暂停取消既有待成交入场、平台已接收但未回执不重发、暂停后阻塞 OPEN 同时保留 reduceOnly 平仓。
- `BtcEventAutomationEligibilityTest`：1 项通过。
- `QuantStrategyLifecycleAuthorizationTest`：2 项通过。
- 前端定向：`node --test tests/item28.test.mjs tests/quantLiveInstances.test.mjs` 22 项通过；`npm.cmd run build` 通过。类型检查在收尾时曾被并行会话修改的 `src/utils/capitalEfficiency.ts` 两处可空字符串错误阻断（与本项无关），此前本项定向检查通过。
- 前端全量：`node --test tests/*.test.mjs` 591 项中 589 通过、2 项失败位于未修改的 `tests/phaseThree.test.mjs`（并行安全面板/跨环境数据校验夹具）。

### 未执行 / 待验

- 主仓完整 Maven 编译在收尾时被并行会话在途 WIP 阻断（`QuantSafetyService`/`QuantRiskEvaluator`/`QuantForwardValidation*` 等无关文件）；本项改动已用定向 `javac -parameters` + `surefire:test` 验证。完成当前并行改动后应重跑完整 `mvn test` 与 `npm.cmd run typecheck`。
- 未执行真实 MySQL 迁移、真实 OKX 模拟盘、服务器部署、回退演练、浏览器交互和实盘验证，均标记为**待验**。
- BTC 事件路线仍为显式 `UNMANAGED_EVENT`，其真实模拟盘资格和服务器配置需部署方验证。
