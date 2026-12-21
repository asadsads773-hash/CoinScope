# CoinScope V12 第三轮核对 · 28–31 策略与 AI

结论：28、29、30、31 均未达到运行验收。四项均有已接入项目的代码。AI 服务的测试和分析动作被随项目提供的 Python 服务拒绝，自主研究的 23–27 请求也无法提交到现有 FastAPI 作业服务。

本次核对当前工作区源码和发布配置，并运行隔离测试。结果覆盖已确认的行为和集成缺口。没有服务器、真实 AI 供应商或 OKX 模拟盘验收记录。

## 28 策略生命周期 · 未通过

| 编号 | 问题 | 代码依据 |
| --- | --- | --- |
| 28-1 | 准入证据由操作员手填任务号和勾选结果，服务端只校验字符串与布尔值。任务是否存在、是否属于该冻结版本、是否通过样本外和成本压力均无可核对的事实来源。两步确认会保存这份声明。 | [预览与确认](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L190) · [证据任务号](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L942) · [前端表单](../frontend/src/components/StrategyLifecyclePanel.vue#L490) |
| 28-2 | 前端生命周期面板支持登记和审批，当前交易启动页面没有选择并传递冻结版本的入口。Java 仅在收到可选的 `lifecycleVersionId` 时执行准入，缺少绑定直接放行。已明确存在的旧实例兼容分支也适用于新建实例，因此前端走常规启动后，生命周期暂停约束不到该实例。 | [启动准入](../backend/src/main/java/com/stockvision/quant/QuantLiveService.java#L301) · [无绑定分支](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L430) |
| 28-3 | STARTING 实例先落库，版本绑定随后以另一事务完成，中间退出可留下无绑定的 STARTING 记录。后续新增风险门禁也无法区分这种不完整启动与显式的旧实例。 | [启动写入时序](../backend/src/main/java/com/stockvision/quant/QuantLiveService.java#L375) · [绑定事务](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L474) |
| 28-4 | 普通策略只在处理新 `PLACE OPEN` 时检查状态。暂停前已挂出的开仓单没有随状态变化进入撤销与对账流程，门禁读取和最终发单之间也没有统一的并发边界。BTC 事件策略用独立执行分支直接处理入场，生命周期保护范围缺少显式区分。 | [普通发单](../backend/src/main/java/com/stockvision/quant/QuantLiveService.java#L948) · [事件 Tick](../backend/src/main/java/com/stockvision/quant/QuantLiveService.java#L801) · [事件入场](../backend/src/main/java/com/stockvision/quant/BtcEventExecution.java#L143) |
| 28-5 | `OBSERVING → PENDING_MANUAL_REVIEW` 使用提交方填入的观察门槛和对账布尔值。没有引用 29 的冻结结论、账户实例或实际证据截止时间，转态与前向验证断开。 | [转换准入](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L293) · [证据字段](../backend/src/main/java/com/stockvision/quant/QuantStrategyLifecycleService.java#L862) |

## 29 前向盈利验证 · 未通过

| 编号 | 问题 | 代码依据 |
| --- | --- | --- |
| 29-1 | 一条平仓账单就算一笔已平仓交易，未匹配入场仓位和完整退出。隔离测试给同一平仓委托传入 20 条部分成交账单，代码计为 20 笔并给出 `PASSED`。账单去重只消除同账单 ID，不能解决同一仓位拆分成交。 | [平仓计数](../backend/src/main/java/com/stockvision/quant/QuantForwardValidation.java#L365) |
| 29-2 | 超过最大证据间隔后，运行健康度可以是 `STALE`，同时结果仍是 `PASSED`。时长只看相邻端点状态和后一份账本覆盖，采样间完成的停启或不连续覆盖无法由端点证明。缺少独立的已封存验收结果和当前证据状态。 | [时段与缺口](../backend/src/main/java/com/stockvision/quant/QuantForwardValidation.java#L213) · [通过分支](../backend/src/main/java/com/stockvision/quant/QuantForwardValidation.java#L396) |
| 29-3 | 观察冻结的版本号来自当前会话参数的收益归因摘要。它与 28 的生命周期版本及绑定独立。订单缺少历史映射时还会回填当前会话的版本，采样也用当时的会话版本补写旧订单归属。缺少可证明的成交时版本。 | [冻结版本](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L104) · [采样补写](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L167) · [映射回退](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L206) |
| 29-4 | 允许冻结未来起点，但起点前订单的基线在提交当天就保存。期间策略生成新的起点前订单，或已存在订单后来补齐交易所订单号，即可触发基线不一致。冻结同时缺少已存在仓位的数量和成本基线，导致起点前仓位在观察期内退出时无法可靠裁定。 | [冻结窗口和基线](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L86) · [基线摘要字段](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationStore.java#L211) |
| 29-5 | 账单转换丢弃 `ccy` 和数量，后续将 `pnl + fee` 计入 USDT 结果。资金费匹配失败直接变成完整性错误，普通手工单、其他会话及同合约的资金费缺少可复核的归属和成本口径。 | [账单映射](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L348) · [资金费与所有者](../backend/src/main/java/com/stockvision/quant/QuantForwardValidation.java#L294) |
| 29-6 | GET 每次按可变档案和最新采样重算，开始时间和门槛已冻结，但没有冻结结束时间、账单内容摘要、对账结果及判定公式版本。相同观察可反复得到不同的验收结论，28 无法引用一份可重放的验收凭证。 | [报告入口](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L74) · [账单与评估](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L222) |
| 29-7 | 定时采样先按环境取最早固定数量，再过滤当前账户和未来起点，没有终态或到期筛选。记录超过上限时，旧记录持续占位，后续观察可能始终采不到。样本明细和订单映射分开写入，中途异常可留下半套证据。 | [采样 Worker 遍历](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L133) · [采样写入](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationService.java#L165) · [固定前缀查询](../backend/src/main/java/com/stockvision/quant/QuantForwardValidationStore.java#L86) |

## 30 AI 服务 · 未通过

| 编号 | 问题 | 代码依据 |
| --- | --- | --- |
| 30-1 | Java 将 `TEST`、`ANALYZE` 和月报统一送到 `/llm/complete`，Python 只接受 `MONTHLY_REVIEW`。离线调用实际 Python 方法，前两种动作均在访问供应商前被拒绝。系统 AI 测试、手动分析及 31 默认提案接口均受影响。 | [Java 动作](../backend/src/main/java/com/stockvision/quant/AiGatewayService.java#L90) · [真实 Worker 客户端](../backend/src/main/java/com/stockvision/quant/AiWorkerClient.java#L51) · [Python 动作校验](../quant/btc_monthly_review.py#L328) |
| 30-2 | 预算检查只覆盖预留。结算用实际用量记账，超预留仍返回成功，也没有专门的超额状态。隔离测试中，单次与月度上限均为 0.080 USD，结算 0.100 USD 仍为 `SUCCEEDED`。 | [预留估算](../backend/src/main/java/com/stockvision/quant/AiGatewayService.java#L291) · [结算](../backend/src/main/java/com/stockvision/quant/AiCallLedger.java#L224) |
| 30-3 | 派发前先持久化预留和派发状态，随后才调用 Python 再结算。JVM 中途退出或写后端账本失败时，行可长期停留在 `RESERVED` 或 `DISPATCHED`；已检查的网关与账本没有启动恢复或超期对账，预算被占用，原幂等键持续处于处理中。 | [派发时序](../backend/src/main/java/com/stockvision/quant/AiGatewayService.java#L183) · [派发落盘](../backend/src/main/java/com/stockvision/quant/AiCallLedger.java#L70) |
| 30-4 | Java 根据配置版本、模型和价格做预算和缓存键，派发消息只传连接 ID，Python 重新读取最新配置。并发编辑连接时，实际执行配置有机会漂移，Java 仍按原价格结算，历史缓存身份也可能与真实模型不符。 | [缓存键](../backend/src/main/java/com/stockvision/quant/AiGatewayService.java#L261) · [派发字段](../backend/src/main/java/com/stockvision/quant/AiGatewayService.java#L185) · [Worker 取配置](../quant/btc_monthly_review.py#L336) |
| 30-5 | 费用未知的降级会使用旧缓存，同时本次预算仍可能扣预留。账单将旧缓存的供应商请求号和 0 用量写成本次请求字段，混合了旧结果和当前尝试，无法准确区分当次是否有供应商用量。 | [降级入账](../backend/src/main/java/com/stockvision/quant/AiCallLedger.java#L91) · [降级用量字段](../backend/src/main/java/com/stockvision/quant/AiCallLedger.java#L237) |

## 31 AI 自主研究 · 未通过

| 编号 | 问题 | 代码依据 |
| --- | --- | --- |
| 31-1 | Java 投递的 23–27 作业契约无法被现有 FastAPI 接收。实际 Pydantic 校验对五个编号全部拒绝。现有 API 只接收两种市场状态任务字符串，且要求 `subject`、`algorithmVersion`、`input`。Java 期待的状态大小写和内联结果也与现有 Worker 作业接口不同。 | [Java 作业请求与响应](../backend/src/main/java/com/stockvision/quant/AutonomousResearchHttpClients.java#L145) · [FastAPI 请求模型](../quant/research_v12/schemas.py#L258) · [独立结果接口](../quant/research_v12/api.py#L240) |
| 31-2 | 当前发布配置只留外部上下文 URL 和令牌位置。仓库提供了提案校验侧车，但未找到生产上下文适配器来组装 `v12.ai-research.context.v1`。当前能跑通的替身上下文无法证明真实成果可读；默认提案链路还受 30-1 阻断。 | [部署覆盖](../release/v12-31/compose.release.yaml#L21) · [上下文结构](../backend/src/main/java/com/stockvision/quant/AutonomousResearchPolicy.java#L189) |
| 31-3 | Java 生成了阶段参数摘要，但轮询返回只校验 `jobId` 的格式和结果字段，未比对请求任务号、幂等键、输入摘要或父阶段结果摘要。当前阶段计划也没有固化上一步结果内容。无法证明候选由同一冻结数据和上游成果连续产生。 | [计划生成](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L448) · [父级外部编号](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L727) · [响应校验](../backend/src/main/java/com/stockvision/quant/AutonomousResearchHttpClients.java#L168) |
| 31-4 | 单轮上限传进提示词上下文，Java AI 网关仍按自己的单次上限进行预算，31 在响应之后才判断单轮超额。日预算查询和预留插入分开，多实例可各自通过预算检查后再预留。 | [传给模型的上限](../backend/src/main/java/com/stockvision/quant/AiGatewayProposalPort.java#L60) · [检查与预留](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L240) · [超额分支](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L332) |
| 31-5 | 租约领取后只在结束时释放，处理长任务期间没有续租。状态更新和终结仅按记录 ID 写，没有校验租约令牌。若执行跨过租约，原实例与接管实例都能写，可能把较新的轮次状态或任务终态覆盖。 | [领取与释放](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L103) · [轮次更新语句](../backend/src/main/java/com/stockvision/quant/AutonomousResearchStore.java#L173) |
| 31-6 | 一次 Tick 只处理最旧的一条活跃轮次。若它的外部任务持续运行或轮询失败，后续轮次一直排队，同时调度仍能按新槽创建轮次。轮询失败分支仅写事件，缺少有效的截止期限和退避。 | [调度与处理](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L103) · [轮询失败分支](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L577) · [活跃排序](../backend/src/main/java/com/stockvision/quant/AutonomousResearchStore.java#L148) |
| 31-7 | 30 的结果不带请求号回传到 31 的调用账本。若 30 已结算但 31 在保存提案前退出，恢复只看本地预留和提案列，无法按 30 的已完成账单恢复结果。预算拒绝、结果未知和可确认的完成状态不能跨两套账本核对。 | [调用转换](../backend/src/main/java/com/stockvision/quant/AiGatewayProposalPort.java#L64) · [结算及提案落盘](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L345) · [重启恢复](../backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java#L360) |

## 本次验证

- 隔离副本运行 Maven 专项类 `QuantStrategyLifecycleServiceTest`、`QuantForwardValidationServiceTest`、`QuantForwardValidationTest`、`AiGatewayServiceTest`、`AiConnectionsControllerTest`、`AutonomousResearchServiceTest`、`AutonomousResearchAuthorizationTest`、`AutonomousResearchHttpClientsTest`，46 项通过。
- `node --test frontend/tests/aiAutonomousResearch31.test.mjs`，7 项通过。Python `test_ai_research_validator.py` 的 14 项通过。
- 在临时副本增加 3 条行为断言，均复现缺陷。单张平仓委托拆成 20 笔账单即可通过，证据变为 `STALE` 仍可通过，0.080 USD 上限实际结算 0.100 USD 仍为常规成功。复现测试未写入项目源码。
- 将 Java 作业结构交给实际使用的 Python `SubmitJobRequest` 校验，23–27 全部拒绝。直接调用实际 Python `ReviewWorker.complete`，`TEST` 与 `ANALYZE` 两种动作均被拒绝。运行过程未接触模型供应商和交易所。

## 分段处理顺序

先修 30，解锁系统 AI 操作和 31 提案入口。28 先修版本绑定与新增风险边界，29 接着产出冻结模拟观察凭证，28 再接入人工评审门槛。31 先完成真实上下文与 23–27 作业接口，再做并发与恢复验收。28、29 与 31 共享的证据 ID、版本和摘要，在各自阶段明确落盘。

<a id="fix-28"></a>

## 修复提示词 28

```text
你负责 CoinScope V12 第 28 项策略生命周期。基于当前 Java、Vue 和 MySQL 修复正常入口。按 28A 和 28B 分两次做，每次交付代码和独立验证。实盘保持独立授权，保留环境内应急操作，账户模式只有 OKX 模拟和实盘。

28A 实现版本绑定与风险保护。
1. 找到策略启动页、Java 启动、实例定时执行、重启恢复和 BTC 事件路线。让操作员在模拟启动时选择处于 OBSERVING 的冻结版本，前端和后端都展示版本 ID 和绑定结果。按明确的历史范围兼容已有实例，新建受管实例缺绑定、版本服务故障或账户校验失败时关闭新增风险。对独立的 BTC 事件路线明确受管资格和门禁适用范围。
2. 将 STARTING 与绑定写入同一可靠事务，或持久化可恢复的禁止开仓中间状态。增加并发暂停、写入失败、重启恢复、参数与绑定不一致的测试。
3. 给暂停和淘汰建立可审计的生效边界。验证暂停后新入场不能派发，并取消或对账已有待成交入场。保留减仓、平仓、保护单和应急撤单能力。用 OKX 替身验证并发与恢复，记录平台已接收但尚未回执时的处理。

28B 实现可追溯准入。
4. 将候选、样本外、成本压力与模拟观察门槛绑定服务端正式证据 ID。核验来源、版本、账户与实例、数据快照、判定、有效期和摘要。人工审核单独保存审核人、理由和确认版本。区分机器证据与人工确认，从前端移除用于伪造机器判定的表单。
5. 对接 29 的独立冻结验收结果。29 尚未交付时，人审迁移显示缺少证据且阻断。使用事务、expectedRevision 和操作审计保护预览与确认；缺证据、证据过期、证据不属于版本、两人并发都要覆盖。

交付每段改动文件、迁移、可用的前端操作路径、测试实测和发布步骤。未执行的模拟盘与服务器验证标记为待验；提供可执行的验证命令。
```

<a id="fix-29"></a>

## 修复提示词 29

```text
你负责 CoinScope V12 第 29 项，只接 OKX 官方模拟盘数据。沿用 Java 交易档案、收益账本与 Vue 收益页。按 29A、29B 分次实现和验收，全部保持只读观察能力，避免使用任何实盘凭证和操作。

29A 修正交易事实、身份和起点。
1. 用 OKX 权威订单、成交 ID、数量、仓位方向和账单构建可复核的往返交易，区分部分成交、部分平仓、反向成交、缺失历史、同一交易下多条账单。样本门槛按明确定义的完整闭合交易计算。同一平仓委托 20 条部分成交账单不能满足 20 笔闭合交易；只有关闭账单、无受管开仓证据不能通过。
2. 冻结 28 生命周期版本 ID、账户、环境、会话和策略摘要。订单产生时固化版本归属；旧记录缺少权威映射就显示未验证。处理未来起点，届时时点原子固化仓位、订单和账本基线。对起点前仓位、挂单和迟到的交易所记录有明确计量及排除依据。
3. 明确 USDT 实际净利的币种、费用、资金费和其他账单分类。逐条复核金额与单位，资金费若无法归属或关键数据缺失，标明原因和未验状态。增加多币种、重复、手工、其他账户、资金费和迟到数据回归。

29B 固化持续观察与验收证据。
4. 通过持久化启动、停止和故障事件验证区间完整性。补齐 Worker 采样按账户和到期条件分页、公平遍历、事务和幂等。覆盖超过上限、多账户、未来记录和采样过程中断。
5. 区分当前健康度与历史封存结果。有过期证据或账本断档时不显示当前通过。对可验收的窗口保存截止时间、模型版本、来源摘要、净利、费用、样本和对账结论，在前端按 ID 展示，并给 28 提供只读查验接口。

交付前端、迁移、自动采样验证、真实 OKX 模拟数据验收步骤和可重放证据样例。现有记录无法重建时明确标记缺失来源。
```

<a id="fix-30"></a>

## 修复提示词 30

```text
你负责 CoinScope V12 第 30 项 AI 服务。沿用 Java 网关和当前 Python Worker。按 30A 与 30B 分次处理，先让真实服务契约跑通再修改账本。

30A 修复调用契约。
1. 对齐 Java 的 TEST、ANALYZE、MONTHLY_REVIEW 与实际 Python /llm/complete 请求 schema。使用固定动作白名单、服务身份、既有输入脱敏与限额。用真实 Python 服务配本地模型替身跑通系统连接测试、分析和月报，再验证 31 网关适配需要的结构化结果和请求号。确保鉴权、账本和预算覆盖普通入口。
2. 派发携带已冻结的 profile revision、模型或执行配置摘要，Worker 验证匹配后才能调用。Java 与 Worker 的动作、超时、输入上限和使用量字段用同一契约测试。覆盖配置并发修改、月报旧配置、错误码和模型不一致。

30B 修复预算与恢复。
3. 将可证明的保守费用上限、模型用量限制和单次调用方上限纳入派发前预算；无法证明边界的配置默认关闭付费调用。记录预留、估计和已知费用。供应商返回超预留、日/月限或异常 usage 时保留真实账目并进入独立超额状态，关闭后续付费调度，禁止把结果标记为常规成功。
4. 建立崩溃恢复与对账。区分未派发、已派发结果未知、完成和确定失败。使用幂等状态迁移保护重复结算，避免盲目回收可能已产生费用的预留或重新调用供应商。允许 31 按请求号查询调用和结果。
5. 明确展示旧缓存来源、当前调用结果与当次费用。遇到不确定本次供应商用量时使用空值及原因。回归 0.080 上限实际 0.100、并发记账、重启预留、未知费用、原请求重查和配置变化。

交付真实 Java/Python 本地集成实测、前端操作路径、预算审计样例和发布验证步骤。供应商验证使用独立授权，默认使用本地替身。
```

<a id="fix-31"></a>

## 修复提示词 31

```text
你负责 CoinScope V12 第 31 项 AI 自主研究。以修好的第 30 项网关和现有 20A–20C、23–27 能力为基础，按 31A、31B、31C 分段实现。保持研究侧只读和研究候选权限。所有研究产物都需要可按任务号追溯。

31A 接通真实依赖。
1. 给现有研究服务补全 23–27 的可部署任务契约，复用现有 FastAPI、持久化 Worker 及算法，不在普通请求线程伪造任务结果。明确版本化任务类型、参数、主体、输入快照、结果读取路径、父依赖和状态枚举。保留已有市场状态任务。实现受鉴权、有条目上限的脱敏上下文接口，使用已有研究成果。发布覆盖应可启动上下文、校验、Worker 并核对各自 readiness。
2. 接通实际 Java 客户端、FastAPI 与 Worker。先让一轮真实本地研究走完数据库提交、结果持久化和详情回显，允许真实算法得到淘汰、样本不足或合理的可选阶段不适用。只替换付费模型，不能替换全部 23–27 服务。

31B 补齐证据和预算。
3. 每阶段核对轮次、任务、幂等键、外部作业 ID、上游输出摘要、数据快照和算法配置版本。后续阶段从已验证的父产物构建输入，并完整保存原始提案、规范化提案和结果出处。候选必须跟随真实 26、27 的证据与标准，归档无法取得时保留阻断原因。
4. 在调用前将本轮费用硬边界传给 30 网关，按 UTC 日期原子校验并占用日预算。为 30 与 31 的请求 ID 建立持久化关联，保留未知费用、终止、超额与实际费用状态。重启按账本对账，避免重复付费。

31C 实现调度、故障恢复和运行验收。
5. 实现租约续期和带所有者令牌的状态条件写入。提供运行中任务的下次查询时间、退避、截止时间及有限恢复，从队列公平处理其他可运行轮次。记录全部终止原因。覆盖长任务、断网、重启、迟到回执和两实例争抢。
6. 用 Compose 下真实的 Java、FastAPI、MySQL、Worker 和校验侧车验收。做一轮无浏览器调度，重启后按同一轮次追溯至真实作业证据，确认 30 审计账与 31 一致。验证签名或身份不符、无预算、上游缺失、伪造任务结果、部分失败各自得到明确状态。Vue 详情展示这些状态及证据编号。

每段提交代码、迁移、配置、命令、关键日志和待验项。服务器未运行时标为待验，保持实盘独立授权且默认关闭。
```
