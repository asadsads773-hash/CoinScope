# CoinScope V12 22 · 价格行为研究发布手册

本候选包交付 `22 · 量化研究 · 价格行为研究`。受影响服务只有 `backend` 与 `frontend`，不修改原 `quant:8091`、`/live/*`、OKX 模拟盘/实盘路由或现有 `quant` 交易核心镜像。本项不恢复旧影子账户，不持有交易凭证，也不调用交易所私有接口或下单、撤单、平仓、调杠杆、启用策略。

## 1. 功能与数据边界

- 输入来自 07 的区域版本（`zones-v1`，保存在 `market_structure_observation.payload` 的 `zones`/`base`/`inputDigest`）和 08 的触发与拒绝记录（`OPPORTUNITY`、`NO_SIGNAL`、`REJECTED`、`UNAVAILABLE`）。
- 每个样本保存观察时点、原始区域、触发类型、前瞻窗口、结果、后续价格表现与数据来源；信号生成只读取截止时点及之前的已收盘数据，后续行情只用于研究阶段评估结果。
- 原始 61 根输入摘要不一致或不可重建时保留观察并记为 `UNVERIFIED`，不计入有效触发或绩效；冲突重复、无效数值的前向 K 线记为 `DATA_GAP`，不输出 `NaN`。
- 未满前瞻窗口记为 `PENDING`，缺行记为 `DATA_GAP`，两者都单列，不当作失效或反转；后续行情只允许推进未结观察，已核验结论不会被缺数或不一致复算覆盖。
- 任务在登记时冻结原始观察、已收盘行情和输入摘要；后续重试/重启只读冻结输入。任务带尝试号、租约、事件和最大尝试次数，启动恢复待领取任务，失效租约可续跑或明确失败。
- 重叠去重按市场、方向重算该版本的完整历史链，局部重跑会读取起点前全部邻居，结果与全量重跑一致；更正或未应用复算记录保存在不可变修订链中。
- 任务绑定任务号、幂等键、输入/结果摘要、算法版本、结果或失败原因；可按任务号或幂等键回查，关闭网页不取消后端任务；`PRICE_BEHAVIOR` 任务类型可独立停用和恢复。
- 研究读取沿用项目既有已收盘行情路径，不包含账户、委托、成交或资金划转接口。

## 2. 新增表与迁移

新增六张表，迁移文件为 `migrations/V12_22__price_behavior_research.sql`：

- `price_behavior_task`：任务号、主体、幂等键、请求/输入摘要、冻结输入、算法版本、参数、状态、尝试号、租约、结果摘要、失败原因。
- `price_behavior_task_event`：排队、领取、租约失效、重新排队和终态事件，终态事件与任务结果/失败原因同一事务写入。
- `price_behavior_type_setting`：`PRICE_BEHAVIOR` 单项停用/启用。
- `price_behavior_observation`：逐样本当前有效观察、输入/前瞻窗口、结果、后续价格表现与当前修订号。
- `price_behavior_observation_revision`：不可变修订链，记录应用/未应用复算、前序修订、任务号、尝试号、摘要、原因和完整载荷。
- `price_behavior_task_sample`：任务与样本的引用关系，重复任务复用已有样本而不是新增样本。

迁移只新增价格行为表和必要字段，不修改或删除 `market_structure_observation` 及任何交易表。应用启动时会对旧的四表结构幂等补齐恢复字段。

## 3. 开关

| 变量 | 默认 | 作用 |
|---|---|---|
| `COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED` | `false` | 开放只读汇总、观察列表与详情；关闭时页面显示未启用且不暴露研究数据 |
| `COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED` | `false` | 允许操作员提交一次性任务 |
| `COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED` | `false` | 允许 Java 调度器周期创建研究任务 |
| `COINSCOPE_PRICE_BEHAVIOR_FORWARD_BARS` | `6` | 默认前瞻 4H K 线根数 |
| `COINSCOPE_PRICE_BEHAVIOR_MAX_OBSERVATIONS` | `200` | 单任务最大观察数 |
| `COINSCOPE_PRICE_BEHAVIOR_MAX_RANGE_DAYS` | `31` | 单任务最大查询跨度（天） |
| `COINSCOPE_PRICE_BEHAVIOR_LEASE_MS` | `120000` | 运行租约时长；进程退出后过期任务可恢复 |
| `COINSCOPE_PRICE_BEHAVIOR_MAX_ATTEMPTS` | `3` | 同一任务最大领取次数；用尽后进入明确失败终态 |

三项执行/读取开关默认全部为 `false`。`PRICE_BEHAVIOR` 类型在数据库中的单项开关默认关闭；即使配置开启，也必须显式启用该类型后才能提交新任务。

## 4. 发布前检查

1. 复制 `config.example.env` 为受保护的 `release.env`，填写实际镜像摘要、隔离项目名、端口、基础 Compose 文件和回退镜像；不得写入真实凭证。
2. 生成只读 preflight 证据 JSON 并设置 `RELEASE_PREFLIGHT_EVIDENCE_FILE`：`readOnly=true`、`readOnlySql=true`、`readOnlyRequests=true`，`activeSimulatedSessions`、`activeLiveSessions`、`positions`、`pendingOrders`、`inFlightTasks` 全部为 `0`。无法核实或任一项非零时不得继续。
3. 执行：

```sh
sha256sum -c SHA256SUMS
bash release.sh check --config "$PWD/release.env"
bash release.sh plan  --config "$PWD/release.env"
```

`check` 在缺清单、缺校验和、迁移摘要不符、缺 preflight、缺镜像或 Docker daemon 不可达时必须失败。`manifest.json` 的 `status` 不是 `DEPLOYABLE` 时，`apply` 必须阻塞。

## 5. 发布顺序

1. 只读核查模拟盘/实盘活动策略会话、持仓、挂单、在途任务及回退镜像；目标为 `0` 才继续。未知不能当作零。
2. 在独立项目、独立端口和独立数据库执行 `migrations/V12_22__price_behavior_research.sql`。执行后核对六张表存在且 `market_structure_observation` 行数未变。
3. 三个开关保持 `false`，部署 `backend` 与 `frontend`；确认 `/actuator/health`、量化研究页原“价格行为研究”入口、`/api/crypto/opportunities` 正常。
4. 在隔离环境开启 `COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED=true`，验证空状态与“未启用”回退文案。
5. 开启 `COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED=true`，由操作员在页面提交一次任务；核对任务号、输入摘要、算法版本、结果或失败原因及事件链；关闭页面后任务继续，重新登录后按任务号/幂等键可回查。
6. 启用 `PRICE_BEHAVIOR` 类型后，单独停用该类型，确认新提交被拒绝而既有结果仍可读；再恢复。`SCHEDULE_ENABLED` 仅在一次性任务和人工停用验证通过后开启，并单独记录真实周期运行结果。
7. 真实定时运行未发生前只记录“未验证真实周期”；模拟时钟测试不得写成真实收盘运行证据。

## 6. 逐项验收

- **原截止重建**：抽取观察样本，用同一批已收盘 K 线在原始 `dataCutoffAt` 逐根重建 `zones-v1`，区域、`inputStartTime`、输入根数与 `inputDigest` 应与原 07/08 记录一致。
- **未来行情不变旧信号**：在样本后追加更多已收盘 K 线，旧观察的区域、触发边界和输入摘要不得改变；只有结果可从“未满窗口”推进为已结。
- **摘要与数值失败关闭**：旧摘要错配、61 根不可重建显示 `UNVERIFIED` 且有效结果/均值不增加；冲突重复或无效数值前向 K 线显示 `DATA_GAP`，完整标志为 false 且无 `NaN`。
- **未满窗口单列**：前瞻根数不足时只显示 `PENDING`，不计入突破/失效/反转样本数。
- **缺行不误判**：前瞻窗口存在缺口时显示 `DATA_GAP` 或等价缺口原因，不得当作失效、反转或 0 收益。
- **重叠与重复**：相邻观察窗口重叠时统计只计一次并显示跳过数；局部重跑与全量重跑一致；同输入重复任务复用样本，样本数不增加。
- **重跑与修订**：已核验结论不被缺数/错配/不一致结果覆盖；待核验和未满观察的推进、未应用复算均可在修订链按任务号追溯。
- **重启恢复**：`QUEUED` 任务在服务重建后自动领取；`RUNNING` 租约失效后续跑或按最大尝试次数明确失败；旧尝试不能覆盖新结果，终态与事件一致。
- **页面钻取**：从市场/方向汇总可定位到具体观察记录，再到原始区域、触发类型、输入窗口时间与根数、前瞻窗口、结果、数据来源。
- **隔离与回退**：访客/非操作员不得提交任务或切换类型；跨账号按任务号读取必须拒绝；停用或关闭开关后不删除历史记录。

## 7. 隔离验证命令参考

```sh
bash release.sh verify --config "$PWD/release.env"
```

`verify` 只读检查：后端健康、`/quant-research?tab=price` 静态入口、`/api/crypto/opportunities` 仍可用、`/api/quant/research/price-behavior/status` 返回 `taskType=PRICE_BEHAVIOR` 和当前 `enabled` 状态；有 Cookie 时同时检查 `summary` 的 `scope=PRICE_BEHAVIOR`。未提供 Cookie 时不得声称已核对鉴权后的业务数据。

仓库本机复验（独立测试环境，使用 H2/本地替身，不访问业务库或交易所）：

```powershell
mvn -o -B -f backend/pom.xml "-Dtest=PriceBehavior*Test" test
cd frontend
npm.cmd test
npm.cmd run build
```

浏览器证据必须单独列出视口、截图、错误数与是否使用显式本机 Chrome；没有浏览器证据时不得标记页面已实测。

## 8. 回退

1. 先把 `COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED=false`、`COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED=false`、`COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED=false`，并在数据库中停用 `PRICE_BEHAVIOR` 类型；确认不会新建任务，已在途任务按审核结果处理，不自动重投。
2. 执行 `bash release.sh rollback --config "$PWD/release.env"`，按清单恢复上一 `backend`/`frontend` 镜像。
3. 保留六张 `price_behavior_*` 表及全部记录；禁止 `DROP TABLE`、禁止 `docker compose down -v`、禁止用旧库覆盖新流水。
4. 重新验证健康、原价格行为研究入口、`/api/crypto/opportunities`、`/api/quant/live|real` 与 `quant:8091` 不受影响；需要再次上线时按第 5 节重新执行迁移幂等检查、部署和验证。

## 9. 当前状态

本目录是第 22 项发布模板/候选包材料。没有真实镜像摘要、隔离数据库迁移回放、隔离 `apply → verify → rollback → 再 apply → verify` 与真实周期运行证据时，`manifest.json` 必须保持 `CANDIDATE_NOT_DEPLOYABLE` 且 `verification.deployable=false`。补齐上述证据后再升级状态，不得把本机单元测试或静态模板当作可部署证明。
