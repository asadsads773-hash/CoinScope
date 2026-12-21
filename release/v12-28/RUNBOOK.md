# CoinScope V12 · 第 28 项 · 策略生命周期发布手册

本包发布第 28 项（28A 版本绑定与风险保护、28B 可追溯准入）：Java 不可变策略版本、绑定启动、暂停生效边界、正式证据 ID、独立人工审核、状态变更审计、研究预算续期和模拟观察新风险门禁。
`/api/quant/live` 仍是模拟盘，`/api/quant/real` 仍是实盘，不恢复旧影子账户；生命周期接口固定走 Java。

## 1. 边界

- 生命周期接口 `/api/quant/research/lifecycle/**` 只允许操作员；访客和普通账户拒绝。
- 页面和状态变更不调用交易所、不创建委托、不修改账户状态、不开通实盘。
- 研究预算续期只延长预算，`stateChanged=false`、`promotion=false`，不改变状态与 revision。
- 模拟盘正常启动页要求操作员选择一个 `OBSERVING` 冻结版本并提交 `lifecycleVersionId`；`STARTING` 会话和绑定在同一事务中写入。
  只有绑定版本处于“模拟观察”且实例参数、账户和绑定摘要均一致时才允许新增风险。
- 缺绑定（部署兼容截止时间之后的新实例）、版本服务故障、账户/参数不一致时关闭新增风险。
  部署前已存在且无绑定的历史实例按 `quant_strategy_legacy_scope.cutoff_at_ms` 的历史范围兼容，新建实例不适用。
- 暂停/淘汰提交时写入按版本和实例的 `quant_strategy_risk_boundary` 生效边界；
  Java 在发单前拦截 `OPEN` 意图，并对已持久化的入场委托执行幂等查单/撤单对账，撤销结果未知时写 `ACCEPTANCE_UNKNOWN`/`CANCEL_UNKNOWN` 且禁止重发；减仓、平仓、保护单和应急撤单路径保持独立。
- 独立 BTC 事件路线明确为 `UNMANAGED_EVENT`：不接受 `lifecycleVersionId`，不伪装成受管版本实例；仍受事件配置资格、紧急保护、撤单和平仓通道约束。
- 实盘请求带生命周期版本号直接拒绝。本项不把任何模拟版本升级成实盘。

## 2. 前置与增量迁移

1. 先核对目标后端已具备 `/api/quant/live` 与现有紧急保护，无活动策略；本项修改交易服务启动与轮询路径，必须按交易核心发布处理。
2. 依次执行 `migrations/V12_28__quant_strategy_lifecycle.sql`、`migrations/V12_28B__strategy_lifecycle_evidence.sql`。迁移只新增/扩展生命周期控制面表，不修改既有交易表、不导入数据。已有绑定表的审计列由 `QuantStrategyLifecycleSchema` 启动时幂等补齐。
3. 先保持 `COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=false` 部署镜像，确认既有交易、行情、收益页不受影响。
4. 隔离环境检查通过后，再把开关设为 `true` 并重启 backend。生命周期功能关闭时，既有未绑定策略仍按原逻辑运行。

## 3. 隔离环境演练

```sh
export COMPOSE_PROJECT_NAME=coinscope-v12-28-isolated
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml \\
  --env-file ./config.env config --format json > /tmp/v12-28-compose.json
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml \\
  --env-file ./config.env up -d backend frontend
```

使用独立项目名、端口、数据库和模拟账户；不得连真实业务库或真实凭证。交易验证只用本地 OKX 替身。

## 4. 验证清单

- [ ] `bash release.sh check` 校验包、迁移摘要、镜像和只读交易影响预检；任一未知项阻断。
- [ ] 操作员可打开量化研究 → 策略生命周期；访客不可见且接口返回 403。
- [ ] 可冻结候选，重复提交只产生一条事件；未通过研究检查、跳级转换和过期预览均被拒绝。
- [ ] 模拟启动页只列出 `OBSERVING` 且模板、合约、周期匹配的冻结版本；启动回执显示版本 ID、绑定状态和门禁消息。
- [ ] 绑定写入失败时 `STARTING` 会话回滚；并发暂停与启动后不存在仍可新增风险的未绑定受管实例。
- [ ] 暂停/淘汰后，新 `OPEN` 不派发，已有待成交入场被查单/撤单或记录待对账；减仓/平仓/保护单/应急撤单仍可用。
- [ ] 候选、样本外、成本压力、模拟观察门槛只能绑定服务端签发的 `evidenceId`；前端不再提交机器判定布尔值。
- [ ] 第 29 项未交付、证据缺失、过期或不属于版本时，预览/确认显示阻断；从待人工评审迁移必须另行提交审核人、理由和确认版本。
- [ ] `expectedRevision` 过期和两名操作员并发审批只有一个成功；旧预览/旧布尔证据不能重新确认。
- [ ] 同一 revision 的并发审批只有一个成功；旧 revision 返回冲突且不自动重放。
- [ ] 暂停后，绑定模拟实例的新 `OPEN` 意图被拒绝并写 `REJECTED` 订单事件；减仓/平仓仍可执行。
- [ ] 研究、候选、待人工评审转换后，订单表、账户状态和实盘开关无变化。
- [ ] 研究预算续期后状态和 revision 不变，事件明确 `promotion=false`。
- [ ] 重启 backend 后版本、状态、事件与未过期预览仍在；过期预览仍拒绝。
- [ ] 旧版本事件链未被新版本覆盖；任意摘要不一致时失败关闭。

## 5. 回退

1. 先将 `COINSCOPE_STRATEGY_LIFECYCLE_ENABLED` 设为 `false`，停止新版本、证据绑定和审批；已绑定/新建受管实例由新后端 fail-closed 阻止新增风险，历史兼容范围和 BTC 独立路线按各自边界继续受原保护。
2. 用 `BACKEND_OLD_IMAGE`、`FRONTEND_OLD_IMAGE` 恢复上一版本；若回退脚本认为交易核心有活动策略或影响未知，停止自动回退并人工评估。
3. 保留生命周期全部表、证据、人工审核、风险边界、事件、预算续期和绑定记录，不执行 `DROP TABLE`，不以旧库覆盖新流水。
4. 确认原 `/api/quant/live`、`/api/quant/real`、行情与 `/live/*` 可用，再验证原交易页和收益页。
5. 旧前端会忽略新生命周期路由；新后端控制面关闭后，既有未绑定策略行为不变。回退完成前不要重新开启开关。
