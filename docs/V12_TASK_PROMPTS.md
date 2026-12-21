# CoinScope V12 逐项实施提示词

适用协作模型为 DeepSeek-4.1 Flash 1214。共 38 条，覆盖 00 核查、01–32 业务任务与 5 项工程升级。依据 [V12 分段实施方案](V12_DELIVERY_PLAN.md) 编写。

**当前从 16A 开始。** 第 16 项记录了本机测试，线上版本、浏览器、真实 MySQL 续存和模拟成交复算仍待核验。00–16 用于回查与补缺，已有功能无需从头实施。

## 使用方法

1. 让模型在 CoinScope 仓库根目录工作。一次只复制一个编号下的完整文本块。每条已经包含工作范围和验收要求，无需再拼通用提示词。
2. 若使用无仓库访问能力的聊天窗口，只上传该编号涉及的脱敏文件和方案对应段落。不要上传密钥、真实配置或账户流水。模型无法运行的命令必须保留为待验。
3. 每项结束后查看实际改动、测试命令和证据。交接文件使用 `docs/V12_TASK_LOG.md`，由首次实施的任务创建。中断后复用同一条提示词并提供上次记录。
4. 一律由部署人员另行发布。浏览器替身、模拟时钟及本机夹具不能证明服务器或 OKX 已实测。提示词包不含生产部署和发单授权。

## 编号索引

| 分组 | 每次只选一个编号 |
|---|---|
| 现状核查 | [00 运行基线核查](#task-00) |
| 账户与系统 | [01 服务器健康](#task-01) · [02 OKX 交易凭证](#task-02) · [03 账户权益与真实收益](#task-03) · [04 当前持仓及订单](#task-04) |
| 交易工作台 | [05 四个市场与合约可用性](#task-05) · [06 多周期 K 线](#task-06) · [07 支撑阻力](#task-07) · [08 实时交易机会](#task-08) |
| 自动交易与风控 | [09 风险监控](#task-09) · [10 消息通知](#task-10) · [11 紧急风险保护](#task-11) · [12 订单管理](#task-12) · [13 OKX 模拟盘全流程](#task-13) · [14 一键平仓](#task-14) |
| 收益与前端 | [15 实际净利润](#task-15) · [16 交易成本](#task-16) · [16A 收益页引入 TypeScript](#task-16a) · [16B 统一请求与实时通信](#task-16b) · [17 权益曲线](#task-17) · [18 盈亏日历](#task-18) · [19 盈利来源归因](#task-19) · [20 资本使用效率](#task-20) |
| 研究服务 | [20A FastAPI 独立研究服务](#task-20a) · [20B MySQL 任务与独立 Worker](#task-20b) · [20C Java 鉴权、调度与 Vue 任务页](#task-20c) |
| 量化研究 | [21 市场状态分析](#task-21) · [22 价格行为研究](#task-22) · [23 历史回测](#task-23) · [24 因子自动挖掘](#task-24) · [25 多因子融合](#task-25) · [26 样本外验证](#task-26) · [27 策略竞争](#task-27) |
| 策略与 AI | [28 策略生命周期](#task-28) · [29 前向盈利验证](#task-29) · [30 AI 服务](#task-30) · [31 AI 自主研究](#task-31) |
| 实盘边界 | [32 OKX 实盘独立验收](#task-32) |

<a id="task-00"></a>

## 00 · 运行基线核查

```text
CoinScope V12 ｜ 只执行 00 · 运行基线核查

本次仅做本地只读核查，不实施其他编号，不写交接文件。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。

【先看】
读 docs/V12_DELIVERY_PLAN.md 中的编号与验收条件。
- docs/V12_RUNTIME_BASELINE_20261218.md
- docs/V12_PHASE_4_LOCAL.md
- compose.yaml
- frontend/package.json
- backend/pom.xml
- quant/server.py

【核查】
只读核查。在本地检索每个编号对应的可见页面、服务入口、数据来源、存储和既有测试结果。比较工作区、Git 版本与已有构建物，注明历史资料的日期。追踪旧账户入口是否可达，标明旧 quant 服务仍承载的交易会话。

【逐项验证】
按方案顺序输出 32 项业务和 5 项工程任务的差距表。每行分别标记代码、测试、构建、部署、交易所实测，指出证据文件或查不到的原因。历史服务故障不当作当前故障。只在回复中列出差距与优先项，禁止改文件或启动服务。

【交付】
结束时标注未访问服务器，不把本机状态推断为线上状态。
```

<a id="task-01"></a>

## 01 · 服务器健康

```text
CoinScope V12 ｜ 只执行 01 · 服务器健康

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_RUNTIME_BASELINE_20261218.md。优先复用 frontend/tests/phaseOne.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/SystemHealthService.java
- backend/src/main/java/com/stockvision/quant/ResearchStatusController.java
- frontend/src/views/SystemView.vue

【实施】
沿用 /api/system/health。核对页面和后端是否展示版本、进程启动时间、CPU、堆、磁盘、数据库探测、行情新鲜度及任务心跳。区分从未采样、运行、超时和已恢复。显示上次成功时间和采样时间，接口只给获权用户。

【逐项验证】
在隔离测试中控制时钟与依赖响应，验证采样过期、一次数据库故障、心跳中断、恢复和进程重新启动。核对界面不会把取数失败显示成健康，响应无凭证或连接串。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 02 仅供交接，本轮到此停止。
```

<a id="task-02"></a>

## 02 · OKX 交易凭证

```text
CoinScope V12 ｜ 只执行 02 · OKX 交易凭证

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_RUNTIME_BASELINE_20261218.md。优先复用 frontend/tests/phaseOne.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/OkxConnectionsController.java
- frontend/src/views/OkxConnectionsView.vue
- frontend/src/views/SystemView.vue

【实施】
核对两个环境各自的配置、脱敏状态、显式连接检查、权限与核验时间。只用合成密钥和本地替身验证后端保存流程。失败检查不得覆盖有效配置，未核验时不显示已连接。页面不接收历史密钥明文。

【逐项验证】
测试模拟盘保存或检查不改变实盘状态、错误配置、访客拒绝、缺 CSRF 拒绝、服务重启后的状态和日志脱敏。用隔离临时目录验证持久化，禁止读取用户配置目录。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 03 仅供交接，本轮到此停止。
```

<a id="task-03"></a>

## 03 · 账户权益与真实收益

```text
CoinScope V12 ｜ 只执行 03 · 账户权益与真实收益

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_RUNTIME_BASELINE_20261218.md。优先复用 frontend/tests/phaseOne.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantIncomeController.java
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- frontend/src/components/AccountDesk.vue
- frontend/src/components/QuantIncomePanel.vue

【实施】
核对工作台权益、可用、冻结、浮动盈亏及七天已实现净收益的来源和截止时间。沿用分环境的 overview、income 响应。金额字段和完整性以现有服务为准，200 USDT 只作研究参考，不得当作账户余额。

【逐项验证】
让模拟盘请求延迟到切换账户后才返回，验证旧金额不会闪回。覆盖断网、快照过期、账单不完整、缺环境、零余额、负收益和权限变化。抽一组脱敏数据从账单核到工作台，单列交易所待核验项。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 04 仅供交接，本轮到此停止。
```

<a id="task-04"></a>

## 04 · 当前持仓及订单

```text
CoinScope V12 ｜ 只执行 04 · 当前持仓及订单

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_RUNTIME_BASELINE_20261218.md。优先复用 frontend/tests/phaseOne.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- frontend/src/components/AccountDesk.vue
- frontend/src/components/QuantOrdersPanel.vue

【实施】
核对工作台只读持仓和挂单列表。显示实际合约、持仓方向、张数、均价、未实现盈亏、订单编号、买卖方向、委托量、成交量、状态、更新时间及截断提示。区分买卖与多空、空仓与未获取。跳转管理页保持当前环境。

【逐项验证】
用空仓、同合约不同方向、部分成交、只减仓、撤销和未授权响应验证。核对切换环境清空旧数据、异常响应不显示空仓。页面刷新不得触发交易写请求。真实持仓与成交补验留在 13。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 05 仅供交接，本轮到此停止。
```

<a id="task-05"></a>

## 05 · 四个市场与合约可用性

```text
CoinScope V12 ｜ 只执行 05 · 四个市场与合约可用性

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_2_LOCAL.md。优先复用 frontend/tests/phaseTwo.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/crypto/CryptoInstrumentAvailabilityService.java
- frontend/src/views/Workbench.vue
- frontend/src/utils/marketFrame.js

【实施】
逐一核对 BTC、黄金、纳指、标普500 的实际合约映射。沿用 BTC、XAU、QQQ、SPY 候选标识，依据后端元数据判断是否可用。界面注明合约代码、代理标的、价格源、最后更新时间及交易状态，不用指数名称替代真实合约信息。

【逐项验证】
分别测试可用、暂停、缺失、数据陈旧和接口失败。一个市场失败不拖垮其他市场，不可用合约不能生成可执行计划。保留原有自选和导入状态，不擅自导入数据。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 06 仅供交接，本轮到此停止。
```

<a id="task-06"></a>

## 06 · 多周期 K 线

```text
CoinScope V12 ｜ 只执行 06 · 多周期 K 线

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_2_LOCAL.md。优先复用 frontend/tests/phaseTwo.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/crypto/CryptoMarketDataService.java
- backend/src/test/java/com/stockvision/crypto/CryptoMarketDataServiceHistoryTest.java
- frontend/src/utils/marketFrame.js
- frontend/src/views/Workbench.vue

【实施】
接通四市场的 15m、1H、4H、1D、1W 切换。统一收盘边界、形成中预览、分页、断线补缺和相同时间戳去重规则。核对北京时间日线、周一周线起点。形成中数据不得参与已确认信号。

【逐项验证】
跑四市场乘五周期的用例表，覆盖跨日、跨周、乱序、冲突重复、缺一根、未来数据和快速切换。抽查每组最后已收盘时间及价格，标明真实历史缓存或夹具。检查订阅释放和样本不足提示。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 07 仅供交接，本轮到此停止。
```

<a id="task-07"></a>

## 07 · 支撑阻力

```text
CoinScope V12 ｜ 只执行 07 · 支撑阻力

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_2_LOCAL.md。优先复用 frontend/tests/phaseTwo.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/crypto/WorkbenchStructureCalculator.java
- frontend/src/utils/structure4h.js
- frontend/src/utils/structurePlans.js
- frontend/tests/structure4h.test.mjs

【实施】
沿用既有区域算法和版本标识，明确每个区域的计算截止时间、窗口、输入摘要、上下界及失效条件。核对 Java 与 Vue 一致性。保留无有效区域、样本不足和未确认状态。多空触发与目标均可回查。

【逐项验证】
用同一组已收盘 K 线对比两端输出。覆盖最少样本前后、触及、突破、失效、缺一侧区域。追加未来 K 线后重算原截止点，旧结果必须保持不变。历史守住率不得标成胜率。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 08 仅供交接，本轮到此停止。
```

<a id="task-08"></a>

## 08 · 实时交易机会

```text
CoinScope V12 ｜ 只执行 08 · 实时交易机会

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_2_LOCAL.md。优先复用 frontend/tests/phaseTwo.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/crypto/WorkbenchOpportunityService.java
- backend/src/main/java/com/stockvision/crypto/WorkbenchOpportunityScheduling.java
- frontend/src/views/Workbench.vue

【实施】
核对服务器按已收盘 4H 生成并持久化四市场机会。保存合约、方向、触发、失效、目标、有效期、算法版本、数据时间和拒绝原因。沿用收盘宽限和数据不可用重试规则，明确无信号、拒绝与取数失败。

【逐项验证】
在隔离时钟和数据库中演练跨收盘、重复触发、数据暂缺后恢复、进程重启。相同市场与周期的同一版本观察不重复写。关闭浏览器后任务仍能执行。没有真实周期运行证据时单列待验，机会不产生订单。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 09 仅供交接，本轮到此停止。
```

<a id="task-09"></a>

## 09 · 风险监控

```text
CoinScope V12 ｜ 只执行 09 · 风险监控

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantSafetyController.java
- backend/src/main/java/com/stockvision/quant/QuantSafetyService.java
- frontend/src/components/QuantSafetyPanel.vue
- frontend/src/utils/phaseThree.js

【实施】
把敞口、持仓和挂单占用、可用预算、读取时间、对账差异及新增风险限制关联同一账户快照。展示总敞口和净敞口，避免多空抵消掩盖总风险。未知敞口保留 null。验证后端风控、页面状态和原因一致。

【逐项验证】
用多空并存、未成交开仓挂单、部分成交、合约规格缺失、过期与对账异常逐项复算。未知或超限时后端阻断新增风险，仍可进入经核验的减仓流程。不得用前端禁用按钮充当后端保护。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 10 仅供交接，本轮到此停止。
```

<a id="task-10"></a>

## 10 · 消息通知

```text
CoinScope V12 ｜ 只执行 10 · 消息通知

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantSafetyService.java
- frontend/src/views/SystemView.vue
- frontend/src/components/QuantSafetyPanel.vue

【实施】
把断连、风控触发、对账异常和恢复接入站内通知。按账户、环境和事件身份持久化发生、最后出现、确认及恢复时间。相同故障合并，恢复后复发保留新事件。只做站内功能，禁止外发消息。

【逐项验证】
模拟同一事件连续触发、数据源不可读、重复确认、进程重启、恢复后复发和跨账户查询。读取失败不等于恢复，确认不等于解除保护。用隔离数据库验证重启后历史、未读数和权限。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 11 仅供交接，本轮到此停止。
```

<a id="task-11"></a>

## 11 · 紧急风险保护

```text
CoinScope V12 ｜ 只执行 11 · 紧急风险保护

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantEmergencyService.java
- backend/src/main/java/com/stockvision/quant/QuantSafetyController.java
- backend/src/main/java/com/stockvision/quant/QuantSafetyService.java
- frontend/src/components/QuantSafetyPanel.vue

【实施】
核对紧急保护的后端入口和前端确认。先持久化保护状态，再拒绝新风险并核对范围内的系统自有开仓委托。明确排除人工委托、他人实例和只减仓单。保护与全平分开，解除保护必须有权限、明确确认及审计。

【逐项验证】
在无联网的替身网关演练重复点击、撤单超时、部分成交、并发开仓、重启及恢复。先对账后判定结果，重启不解除保护，不确定状态保持阻断，已核验的减仓通道保留。核对交易所网络请求数为零。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 12 仅供交接，本轮到此停止。
```

<a id="task-12"></a>

## 12 · 订单管理

```text
CoinScope V12 ｜ 只执行 12 · 订单管理

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantSafetyService.java
- backend/src/main/java/com/stockvision/quant/QuantLiveRepository.java
- backend/src/test/java/com/stockvision/quant/QuantSafetyServiceTest.java
- frontend/src/components/QuantOrdersPanel.vue

【实施】
接通委托、部分成交、成交、撤单、拒单、超时待核对及事件时间线。将账户、环境、策略实例、请求号、交易所编号与成交编号关联。按事件去重，保留原请求身份和重试历史，写操作由 Java 统一管理。

【逐项验证】
在替身网关测试重复提交、乱序回执、部分成交后撤单、超时、暂时查无订单和重启。用数据库与页面交叉验证不重复记账或下单，查不到时先对账，不能把受理当成交。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 13 仅供交接，本轮到此停止。
```

<a id="task-13"></a>

## 13 · OKX 模拟盘全流程

```text
CoinScope V12 ｜ 只执行 13 · OKX 模拟盘全流程

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantLiveController.java
- backend/src/main/java/com/stockvision/quant/QuantLiveService.java
- backend/src/main/java/com/stockvision/quant/QuantSafetyService.java
- frontend/src/components/QuantExecutionEvidence.vue
- frontend/src/views/QuantStrategiesView.vue

【实施】
只完善模拟盘执行链和证据查询。按一个固定策略版本与一个合约贯通风控、订单意图、委托、成交、持仓、退出、平仓和账单。页面按请求编号逐段展示，缺任一环节标待核对。关联 04、09–12 的补验项。

【逐项验证】
本轮仅使用离线替身，覆盖完整链、拒单、部分成交、重启恢复、缺账单和误入 REAL 时拒绝。交付后续获准模拟盘实测的操作清单、预期记录和停止条件，不执行委托。模拟盘真实成交、资金费与账单必须标未核验，实盘调用为零。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 14 仅供交接，本轮到此停止。
```

<a id="task-14"></a>

## 14 · 一键平仓

```text
CoinScope V12 ｜ 只执行 14 · 一键平仓

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_3_LOCAL.md。优先复用 frontend/tests/phaseThree.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantLiveService.java
- backend/src/test/java/com/stockvision/quant/QuantLiveServiceTest.java
- backend/src/test/java/com/stockvision/quant/QuantLiveExecutionMySqlModeTest.java
- frontend/src/components/QuantClosePreview.vue

【实施】
核对单项与批量平仓的预览、有效期、范围摘要、二次确认和幂等请求。锁定环境、账户、实例、合约、方向、可平数量及关联委托。预览变化或过期时拒绝并提示重取。不得扩大到其他策略或人工仓位。

【逐项验证】
用替身网关和隔离数据库验证过期预览、数量变化、重复确认、混合成功、超时和重启。仅减仓、不反向开仓，逐项保留失败原因。ACCEPTED 只代表受理，必须由仓位和成交证明已平。严禁实际平仓。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 15 仅供交接，本轮到此停止。
```

<a id="task-15"></a>

## 15 · 实际净利润

```text
CoinScope V12 ｜ 只执行 15 · 实际净利润

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。优先复用 frontend/tests/item15.test.mjs 和对应后端测试。
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- backend/src/test/java/com/stockvision/quant/QuantIncomeServiceTest.java
- frontend/src/utils/incomeReconciliation.js
- frontend/src/components/QuantIncomePanel.vue

【实施】
复核同环境七天 USDT 线性永续账单与账户转入转出。按 billId 去重，冲突拒绝。核对净收益等于成交及结算盈亏加带符号的手续费与资金费。净划转单列，与余额变化和未解释差额单独核对。保留账单范围、截止与指纹。

【逐项验证】
对完整、缺页、跨日、重复冲突、划转无合约、返佣、单笔相反差额抵消和环境切换回归。数据不完整或校验失败时清空旧金额并提示待核对。以脱敏样本逐笔复算，留出真实 OKX 账单对照缺口。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 16 仅供交接，本轮到此停止。
```

<a id="task-16"></a>

## 16 · 交易成本

```text
CoinScope V12 ｜ 只执行 16 · 交易成本

本项已有历史实现，先核对当前源码与结果。只补实际缺口，已满足的部分做回归，禁止重写已验功能。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。优先复用 frontend/tests/item16.test.mjs 和对应后端测试。
- backend/src/test/java/com/stockvision/quant/QuantIncomeCostTest.java
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- frontend/src/utils/tradeCosts.js
- frontend/src/components/QuantCostAnalysisPanel.vue

【实施】
复核 trade-costs 接口与页面实际账单和估算分栏。同窗按 billId 匹配成交历史，保留首次 costReference。核实 FOK_ENTRY、IOC_EXIT、盘口时效、方向、合约乘数与唯一归属。分别展示半价差、滑点和中价偏差，不从已实现收益重复扣款。

【逐项验证】
用买卖两侧及负滑点样本手算一笔，对照 UI。测试重试、分页、冲突、多笔部分成交、被动单、缺盘口或引用晚于成交。不能估算时保持 null。补浏览器与隔离 MySQL 重启验证。无授权不访问 OKX，真实成交复核仍待验。

【交付】
运行受影响的测试和构建。对改动补测试、构建与回退说明。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 16A 仅供交接，本轮到此停止。
```

<a id="task-16a"></a>

## 16A · 收益页引入 TypeScript

```text
CoinScope V12 ｜ 只执行 16A · 收益页引入 TypeScript

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md，16 的交易所、浏览器和真实库证据不能预设已通过。
- frontend/package.json
- frontend/Dockerfile
- frontend/src/components/QuantIncomePanel.vue
- frontend/src/utils/incomeReconciliation.js
- frontend/src/utils/tradeCosts.js
- frontend/tests/item15.test.mjs
- frontend/tests/item16.test.mjs
- frontend/scripts/checkV12Modules.mjs

【实施】
保留 Vue 3、ECharts、Pinia。引入并锁定 typescript、vue-tsc 和浏览器测试依赖，新增 frontend/tsconfig.json，允许 JS 共存。新增 frontend/src/types/income.ts，将收益面板实际接到类型和运行时校验上，建模 DEMO/REAL、账单完整性与可空估算。添加 typecheck、test:browser，镜像构建在裁剪开发依赖前执行类型检查。改造直接抽取脚本的测试，补齐对账和 trade-costs 浏览器响应。改动限定在前端和本项交付工具。

【逐项验证】
在 frontend 依次跑 npm ci、npm run typecheck、npm test、npm run build、npm run test:browser。桌面和手机覆盖环境切换、缺估算、错误账单，逐笔比对迁移前后金额。检查目标 Java 的 15–16 接口兼容性，未确认则列前置条件。验证仅替换前端镜像并能回退。不做 16B。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 16B 仅供交接，本轮到此停止。
```

<a id="task-16b"></a>

## 16B · 统一请求与实时通信

```text
CoinScope V12 ｜ 只执行 16B · 统一请求与实时通信

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。
- frontend/src/utils/api.js
- frontend/src/components/AccountDesk.vue
- frontend/src/components/QuantIncomePanel.vue
- frontend/vite.config.js
- frontend/server.mjs

【实施】
在 16A 基础上抽取类型化请求和订阅管理。复用会话、X-Session-Account、CSRF 和错误处理。切换环境或用户时取消旧请求，用序号拒绝迟到结果。保留行情 WebSocket。实现能携带账户头的 fetch SSE、补读、退避、只读轮询降级和卸载清理。两套代理都让 /api/quant/research/jobs 及其子路由优先去 Java，不改其他研究与自选路由。

【逐项验证】
测试乱序响应、旧账户退出、访客、断网、重复挂载、重复事件和写请求超时。确保单订阅、无串账、交易写请求绝不自动重放。比较 Vite 和生产代理的目标与逐事件输出。用隔离流验证客户端，20C 才补实际任务联调，仅前端回退。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 17 仅供交接，本轮到此停止。
```

<a id="task-17"></a>

## 17 · 权益曲线

```text
CoinScope V12 ｜ 只执行 17 · 权益曲线

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- backend/src/main/java/com/stockvision/quant/QuantIncomeController.java
- frontend/src/components/QuantEquityChart.vue
- frontend/src/views/IncomeView.vue

【实施】
交付增量 MySQL 迁移、Java 定时只读采样器、按时间范围查询接口和收益页曲线。按环境、稳定账户标识和时间桶唯一，记录采样时刻、权益、资金流、可核验保证金占用及完整性，为 20 保留原始分母。实际权益和剔除划转后的变化分开，缺失以 null 断线。新开关默认关闭。

【逐项验证】
隔离库和替身账户验证浏览器关闭后继续采样、同桶重复、重启、断档、转入转出、零余额、跨环境。用已知入金样本确认盈利没有增加，禁止用插值伪造历史。图表区分未实现变动与 15 的已实现收益。回退保留新表和七天页面。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 18 仅供交接，本轮到此停止。
```

<a id="task-18"></a>

## 18 · 盈亏日历

```text
CoinScope V12 ｜ 只执行 18 · 盈亏日历

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- frontend/src/components/QuantIncomePanel.vue
- frontend/src/views/IncomeView.vue

【实施】
复用 15 的账单口径与 17 的隔离规则。新增持久化流水、增量同步水位、按月与日明细查询及可切换月历。以环境、账户、billId 去重，重叠回补，与水位同事务提交。北京时间归日，标明最早可核验时间、部分日、缺口和无交易日。不得用七天缓存拼接历史。

【逐项验证】
测试月末跨日、分页中断后恢复、重复同步、同编号冲突、仅资金费、仅划转和缺失日期。任选同一账户和窗口，证明逐笔合计、日历和 15 相等。回退关闭增量路径，不丢原始账单。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 19 仅供交接，本轮到此停止。
```

<a id="task-19"></a>

## 19 · 盈利来源归因

```text
CoinScope V12 ｜ 只执行 19 · 盈利来源归因

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。
- backend/src/main/java/com/stockvision/quant/QuantStrategyIncome.java
- backend/src/test/java/com/stockvision/quant/QuantStrategyIncomeTest.java
- backend/src/main/java/com/stockvision/quant/QuantLiveRepository.java
- frontend/src/components/QuantIncomePanel.vue

【实施】
把 18 的账单按成交、订单、策略实例与冻结版本建立可追溯关联，页面能按市场、方向、策略查看组成并追到流水。人工、无唯一匹配、无法拆分的资金费应单列，记录原因。不要按最新策略名称倒填旧记录。

【逐项验证】
验证一单多次成交、多个版本同合约、人工交易、未知归属、冲突编号和环境隔离。每个维度独立核对，已归因加未归因须与同窗净收益一致。不得把不同维度的汇总再次相加。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 20 仅供交接，本轮到此停止。
```

<a id="task-20"></a>

## 20 · 资本使用效率

```text
CoinScope V12 ｜ 只执行 20 · 资本使用效率

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。对照 docs/V12_PHASE_4_LOCAL.md。
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- backend/src/main/java/com/stockvision/quant/QuantIncomeController.java
- frontend/src/views/IncomeView.vue
- frontend/src/components/QuantIncomePanel.vue

【实施】
先定位 17 的保证金快照和 18 的净收益流水。明确资金占用定义与有效间隔规则，按占用额乘有效持续时间求和再除以有效时长，给出同期净收益除以平均占用的区间效率。显示币种、时间窗、覆盖时长、分子分母和缺口原因。分子分母范围不一致时不出数。

【逐项验证】
用非等间隔快照手算一次，覆盖负收益、零占用、缺保证金、长断档、重复采样、仅划转和账户切换。不得把缺失当零或任意年化。核对接口、页面与手算值，提供回退到原收益页的方法。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 20A 仅供交接，本轮到此停止。
```

<a id="task-20a"></a>

## 20A · FastAPI 独立研究服务

```text
CoinScope V12 ｜ 只执行 20A · FastAPI 独立研究服务

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。
- compose.yaml
- quant/Dockerfile
- quant/server.py
- quant/research.py
- backend/src/main/java/com/stockvision/quant/QuantResearchService.java
- quant/tests/test_research.py

【实施】
新增 quant/research_v12 下的 API、Pydantic 输入模型、计算适配器及测试。提供 /health/live、/health/ready 和仅隔离对照启用的 /internal/v1/diagnostics/market-state。独立锁定依赖，交付 quant/Dockerfile.research-v12 和 compose.research-v12.yaml。根目录构建，正确打包 vn.py 运行库和数值依赖。research-api 在内部网络监听 8100，无宿主端口，无交易凭证，不修改 quant:8091 或 Java 交易路由。

【逐项验证】
冻结同一份 BTC-USDT-SWAP 4H 的 300 根连续已收盘原始输入、observedAt、配对数据、订单流、资金费和质量标记。用干净镜像复用 run_research，与隔离旧 /research 对照状态、信号及数值误差。测缺根、未收盘、辅助缺数。无真实快照就标对照待核验。仅停止新增服务即可回退。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 20B 仅供交接，本轮到此停止。
```

<a id="task-20b"></a>

## 20B · MySQL 任务与独立 Worker

```text
CoinScope V12 ｜ 只执行 20B · MySQL 任务与独立 Worker

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。先核实 20A 实际交付路径，未落地的依赖明确列为前置缺口。
- 20A 的 quant/research_v12
- compose.research-v12.yaml
- quant/Dockerfile.research-v12
- quant/research.py

【实施】
扩展 20A，API 与 research-worker 共用版本镜像、分进程。交付专用研究库迁移、最小权限配置、提交、查询、事件、结果、取消接口。POST /internal/v1/jobs 返回 202 与 jobId。冻结输入，按主体和幂等键去重，同键异参拒绝。实现带尝试号的租约、心跳、检查点、重试上限和终态。进度事件单调递增，结果与终态同事务提交。初始重任务并发 1，严禁 Worker 自行重复调度。

【逐项验证】
在隔离 MySQL 做空库和旧版迁移演练。测试重复入队、并发领取、中断重启、旧租约迟到写、取消和失败重试。只能保留一份有效结果。计算积压时 API 仍能查询。核查新容器不能访问交易表。回退先停入队和领取，保留进度及表。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 20C 仅供交接，本轮到此停止。
```

<a id="task-20c"></a>

## 20C · Java 鉴权、调度与 Vue 任务页

```text
CoinScope V12 ｜ 只执行 20C · Java 鉴权、调度与 Vue 任务页

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。先核实 16B 和 20B 的实际接口。
- backend/src/main/java/com/stockvision/quant/QuantResearchService.java
- backend/src/main/java/com/stockvision/quant/QuantServiceClient.java
- frontend/src/views/QuantResearchView.vue
- frontend/src/views/SystemView.vue
- 16B 的请求层与 20B 的任务 API

【实施】
实现独立 RESEARCH_API_URL 客户端，RESEARCH_JOBS_ENABLED 和 RESEARCH_SCHEDULE_ENABLED 默认关闭。Java 是唯一周期触发方，校验身份、权限、幂等键并冻结输入。在 /api/quant/research/jobs 下接通提交、列表、详情、事件、取消。Vue 通过 Java 查看进度和结果，按事件号补读，断线降级只读轮询。系统页展示队列、最旧等待时长和 Worker 心跳。先支持 BTC 4H，不改旧 quant 服务或增加交易启动依赖。

【逐项验证】
先手动提交再在隔离栈开周期触发，验证越权拒绝、提交超时按键找回、实际代理持续推送、关闭页面后继续、重登恢复、停 API 或 Worker 不影响交易保护。区分模拟时钟与真实收盘周期。记录资源限制和故障结果，回退先关调度与新增入口，禁止失败后双投。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 21 仅供交接，本轮到此停止。
```

<a id="task-21"></a>

## 21 · 市场状态分析

```text
CoinScope V12 ｜ 只执行 21 · 市场状态分析

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/quant/QuantResearchService.java
- quant/research.py
- quant/tests/test_research.py
- frontend/src/views/MarketResearchView.vue

【实施】
把 20C 的 BTC 试点扩展到 BTC、XAU、QQQ、SPY 四市场。复用 run_research 和已收盘数据检查，按市场、周期、版本和截止时间去重。存储状态、指标依据、输入摘要、有效样本数和数据质量。配对逻辑按实际可用性启用，不能把 BTC/ETH 条件套到其他市场。

【逐项验证】
逐市场核对输入与结果，验证缺根、行情过期、辅助数据缺失、单一市场失败和重启补算。未知状态不得被填成趋势。对照原结果，按任务号从页面重开。记录真实周期和测试时钟的区别。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 22 仅供交接，本轮到此停止。
```

<a id="task-22"></a>

## 22 · 价格行为研究

```text
CoinScope V12 ｜ 只执行 22 · 价格行为研究

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/crypto/WorkbenchOpportunityService.java
- frontend/src/components/StructureTrial.vue
- frontend/src/utils/structure4h.js
- frontend/tests/structure4h.test.mjs

【实施】
读取 07 的区域版本及 08 的触发与拒绝记录，保存每次观察时点、原始区域、触发类型、前瞻窗口、结果与数据来源。按市场和方向统计突破、失效、反转及后续价格表现。研究阶段可用后续行情评估结果，信号生成只读当时数据。

【逐项验证】
抽样按原时间截止逐根重建。验证追加未来行情不改变旧信号，未满窗口单列，缺行不误判，重叠观察和重复任务不会虚增样本。页面能从汇总定位到具体观察记录和输入窗口。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 23 仅供交接，本轮到此停止。
```

<a id="task-23"></a>

## 23 · 历史回测

```text
CoinScope V12 ｜ 只执行 23 · 历史回测

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/quant/QuantTradingService.java
- quant/runner.py
- quant/tests/test_runner.py
- frontend/src/views/QuantCandidatesView.vue

【实施】
接入 run_backtest，复用策略模板白名单。从网页选择策略版本、数据区间、交易成本和合约约束，固定输入摘要、随机种子及撮合规则。每次独立记录研究起始预算，200 USDT 只作参考。保存成交明细、净值、指标和未成交原因，页面可查和导出。

【逐项验证】
同一输入和版本运行两次，比较交易明细与指标。验证下一可成交时点、最小下单量、步长、零成交量、资金费及跨期边界。禁止同根前视和重复计费。核对首尾权益与逐笔损益，不能仅展示现成 JSON。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 24 仅供交接，本轮到此停止。
```

<a id="task-24"></a>

## 24 · 因子自动挖掘

```text
CoinScope V12 ｜ 只执行 24 · 因子自动挖掘

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/quant/QuantFactorScanService.java
- quant/factor_scan.py
- quant/tests/test_factor_scan.py
- frontend/src/components/QuantFactorScan.vue

【实施】
把既有 scan 接为可限额调度的任务。按白名单约束因子公式、搜索空间、样本和计算时长。登记来源、适用市场、预测目标、成本后贡献、重复关系、失效条件和全部失败试验。保存研究版本及进度，限制重复搜索和多次筛选偏差。

【逐项验证】
隔离调度器触发一次有边界的搜索。关闭页面、终止并恢复 Worker，检查同一假设不重复计分，失败、超时和被淘汰项仍可查询。验证跨时间泄漏检查和预算用尽停止，不能用人工触发冒充定时证据。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 25 仅供交接，本轮到此停止。
```

<a id="task-25"></a>

## 25 · 多因子融合

```text
CoinScope V12 ｜ 只执行 25 · 多因子融合

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/quant/FusionReportController.java
- quant/fusion_experiment.py
- quant/tests/test_fusion.py
- frontend/src/components/FusionExperiment.vue

【实施】
从 24 的因子注册结果锁定版本，复用 run_experiment。按训练数据估计权重与相关性，固定成本和风险条件，保存单因子、融合、逐一移除因子和同方向同敞口基准的结果。展示贡献、相关性、缺失和负增量，记录每组实验的可比条件。

【逐项验证】
构造高度相关或重复因子、无增量及负贡献样本，验证不会重复放大权重。复算移除前后差值，核对基准方向、总敞口、成本与交易时点。确保未使用后续验证结果调权，不启动重复的旧融合 Worker。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 26 仅供交接，本轮到此停止。
```

<a id="task-26"></a>

## 26 · 样本外验证

```text
CoinScope V12 ｜ 只执行 26 · 样本外验证

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- backend/src/main/java/com/stockvision/quant/QuantRobustnessService.java
- quant/robustness.py
- quant/tests/test_robustness.py
- frontend/src/components/QuantRobustnessPanel.vue

【实施】
在调参前锁定训练、滚动验证、间隔和最终保留区间，保存版本、参数摘要、成本、数据边界和查看日志。复用 run_robustness 的合适部分，明确区分普通分段测试和未查看过的最终保留期。训练与标准化只用训练期可得信息。

【逐项验证】
验证标签跨界、训练读未来、重复查看与重新调参。已经看过的保留期不能重标为独立新样本。缺合格数据时显示待取得新样本，禁止为了出分而缩短标准。本次测试不得打开尚未使用的正式保留集。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 27 仅供交接，本轮到此停止。
```

<a id="task-27"></a>

## 27 · 策略竞争

```text
CoinScope V12 ｜ 只执行 27 · 策略竞争

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复用 20B 任务登记、20C 的 Java 鉴权和 frontend/src/views/QuantResearchView.vue。绑定任务号、输入摘要、版本、结果和失败原因，支持持久化、重开与单项停用。
- quant/candidate_workbench.py
- quant/round2_12.py
- quant/tests/test_candidate_workbench.py
- frontend/src/views/QuantCandidatesView.vue

【实施】
按统一资金、数据、交易时点、风险约束和成本口径比较版本固定的候选。复用 compare 及历史竞争方法，引用 23–26 的已登记结果。展示净表现、回撤、样本量、基准增量、成本压力、淘汰理由和数据完整性。选拔使用验证期，不能反复用最终保留期挑冠军。

【逐项验证】
测试顺序打乱、并列、全亏、样本不足、单边行情、成本加倍和全部淘汰。相同输入排名可复算，禁止合并独立回测本金或以模拟盘成交名义展示。通过时最多形成候选记录，不得启动策略。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 28 仅供交接，本轮到此停止。
```

<a id="task-28"></a>

## 28 · 策略生命周期

```text
CoinScope V12 ｜ 只执行 28 · 策略生命周期

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复查上游任务的版本和实测证据，未验项保持未验。
- frontend/src/views/QuantResearchView.vue
- quant/round4_model12.py
- quant/test_round4_model12.py
- backend/src/main/java/com/stockvision/quant/QuantLiveRepository.java

【实施】
由 Java 管理不可变策略版本、准入条件、状态变更和审计。页面实现研究、候选、模拟观察、暂停、淘汰、待人工评审。每次变更保存主体、理由、前后状态、时间、证据任务号与版本。用权限和并发控制拒绝跳级、过期请求及修改冻结版本。研究预算续期逻辑不能当策略晋级。

【逐项验证】
验证合格和不合格的转换、重复提交、并发审批、旧版本追溯、重启恢复及暂停后阻止新增风险。通过研究检查或进入待评审均不得触发委托、改变已有账户状态或开通实盘。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 29 仅供交接，本轮到此停止。
```

<a id="task-29"></a>

## 29 · 前向盈利验证

```text
CoinScope V12 ｜ 只执行 29 · 前向盈利验证

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复查上游任务的版本和实测证据，未验项保持未验。
- backend/src/main/java/com/stockvision/quant/QuantStrategyIncome.java
- backend/src/main/java/com/stockvision/quant/QuantIncomeService.java
- quant/round6_model12.py
- quant/test_round6_model12.py
- frontend/src/views/QuantResearchView.vue

【实施】
在观察开始前冻结策略与实例、模拟账户范围、起点、最短期限、样本、成本与风险标准。前向页独立查询起点后能唯一匹配的模拟成交与结算，区分运行健康、观察中、样本不足、通过和未通过。版本变更新建观察，不把近七天账户总账算成策略业绩。

【逐项验证】
用脱敏样本验证过滤启动前记录、人工单、其他版本和实盘记录，覆盖重复账单、观察中断与重启、阈值边界。提供后续授权采样步骤，不开启策略或补造样本。没有真实观察期和成交证据时不得标前向通过。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 30 仅供交接，本轮到此停止。
```

<a id="task-30"></a>

## 30 · AI 服务

```text
CoinScope V12 ｜ 只执行 30 · AI 服务

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复查上游任务的版本和实测证据，未验项保持未验。
- backend/src/main/java/com/stockvision/quant/AiConnectionsController.java
- quant/btc_monthly_review.py
- quant/llm_gateway.py
- frontend/src/views/AiConnectionsView.vue
- quant/tests/test_llm_gateway.py
- frontend/tests/aiSnapshot.test.mjs

【实施】
先追踪现有 Java 入口到模型网关的配置与调用链，保留已有连接方式。补输入脱敏预览、调用审计、用量与费用、预算预留、超时、缓存和降级。新增付费预算默认零，密钥只在获权服务端使用。页面能查到请求标识与结果，不展示原始密钥或完整私有输入。

【逐项验证】
使用本地替身模拟成功、额度不足、并发超预算、响应超时、费用未知和服务断开。核对重复调用不会重复扣费，失败可追溯，规则风控仍独立运行。不得实际发送数据给模型供应商，不把替身记录写成付费实测。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 31 仅供交接，本轮到此停止。
```

<a id="task-31"></a>

## 31 · AI 自主研究

```text
CoinScope V12 ｜ 只执行 31 · AI 自主研究

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
保留原 quant:8091 和 /live/*。Python 研究服务不持有交易凭证，执行权留在 Java。不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复查上游任务的版本和实测证据，未验项保持未验。
- quant/round3_ops12.py
- quant/test_round3_ops12.py
- frontend/src/views/QuantResearchView.vue
- 30 的模型调用审计与 20C 调度器

【实施】
由 Java 唯一调度，读取经授权的脱敏研究结果。复用 validate_proposal、deterministic_rule_check 等校验，将合格提案映射为受限的 23–27 任务。按依赖及准入条件执行，记录提案、父子任务号、资源消耗、失败原因、淘汰或候选结论。只能提交结构化参数，严禁执行模型输出代码、改风控或授予交易权限。

【逐项验证】
用本地替身运行一轮无需浏览器在线的提案到结论。验证注入指令、越权提案、超预算、任务重复、重启和中途失败，确认后续步骤正确停止或恢复。追溯到每个步骤，关掉 AI 调度不影响风险保护。供应商和服务器真实运行待另验。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。下一编号 32 仅供交接，本轮到此停止。
```

<a id="task-32"></a>

## 32 · OKX 实盘独立验收

```text
CoinScope V12 ｜ 只执行 32 · OKX 实盘独立验收

直接在当前仓库实现本编号的可运行功能并验证。先查已有实现和前置依赖，复用可用部分，不要只写报告或静态演示。

仅本机开发，运行验证限独立测试环境。禁止远端部署、读取或修改真实凭证、操作现有服务及业务库、调用交易所私有接口或付费服务、下单、撤单、平仓、调杠杆或启用策略。交易测试仅用本地替身。保留用户改动，不提交或推送 Git。
只保留 OKX 模拟盘和实盘。现有 /api/quant/live 是模拟盘，/api/quant/real 是实盘。默认模拟盘，实盘独立授权，不恢复旧影子账户。

【先看】
先读 docs/V12_DELIVERY_PLAN.md 的本编号、目标架构与交付约定，再查最近交接记录。复查上游任务的版本和实测证据，未验项保持未验。
- backend/src/main/java/com/stockvision/quant/QuantRealExecutionController.java
- backend/src/main/java/com/stockvision/quant/QuantRealExecutionConfiguration.java
- backend/src/main/java/com/stockvision/quant/OkxRealAccountService.java
- backend/src/test/java/com/stockvision/quant/OkxRealAccountServiceTest.java
- frontend/src/views/QuantRealView.vue
- frontend/tests/quantRealPresets.test.mjs

【实施】
本项只做安全边界核验与缺口修复。用无凭证替身检查独立授权、环境、账户、策略版本、风险限额、审计及紧急保护。核对 13–16 和 28–29 的证据，缺失时列为阻塞。不得改变已运行策略或解除任何保护，禁止访问真实账户或设置实盘开关。

【逐项验证】
覆盖无权限、访客、错账户、DEMO 响应混入 REAL、过期确认、升级重启及候选晋级。证明拒绝发生在网关调用前，模拟操作不会触发实盘，默认和重启均不自动启用。分别报告离线权限结果、实盘只读未核验和真实成交未验证。只交付后续独立授权验收清单，不提出自动开通。

【交付】
运行受影响的测试和构建。按方案“按编号交付可部署版本”复用或补齐本项发布包、配置样例、验证和回退步骤。只在隔离环境演练，缺证据不标可部署。若受阻，继续可做部分，写明阻塞和复验方法。将变更、命令、实际结果和未验项追加到 docs/V12_TASK_LOG.md（没有则新建），不改写历史。回复列出修改文件、证据、交付状态和缺口。本轮到此停止，不执行上线。
```
