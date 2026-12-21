# CoinScope V12 27 · 策略竞争发布手册

本候选包交付 `27 · 量化研究 · 策略竞争`。受影响服务只有 `backend` 与 `frontend`；不修改原 `quant:8091`、`/live/*`、OKX 模拟盘/实盘路由或任何策略会话。Python 研究端只接收冻结公开研究输入并输出只读证据，不持有交易凭证；执行权仍在 Java。

## 1. 功能与边界

- 复用 `quant/candidate_workbench.py` 的同输入、统一预热、双 Maker 路径取最差、双倍成本回测，以及 `round2_12.py` 的历史竞争评级语义。
- 在验证期数据上产生确定性排名、基准增量、回撤、样本量、成本压力和淘汰理由；最终保留期不参与排名，本次不读取保留期。
- 每个候选独立使用相同资金，`capital.merged=false`；结果不能相加，也不能展示为交易所确认的模拟盘或实盘成交。
- 通过时最多形成 `CANDIDATE_ONLY` 候选记录，`promotion=false`、`strategyStarted=false`、`ordersSubmitted=0`；不启动策略或调用 `/live/*`。
- 引用 23–26 已登记结果时按任务类型、任务编号和当前账户校验；缺失、未成功、跨账户或摘要无效时失败关闭，不得伪造任务号。
- 任务绑定任务号、输入/请求摘要、算法与策略版本、结果或失败原因，持久化在 `quant_research_job` / `quant_research_job_event`；`STRATEGY_COMPETITION` 通过 `quant_research_type_setting` 单项启用/停用。

## 2. 前置条件

1. 目标版本必须已包含 20C/23 的任务登记迁移 `backend/src/main/resources/db/migration/V12_23__quant_research_job.sql`（`quant_research_job`、`quant_research_job_event`、`quant_research_type_setting`）。
2. 本项没有新增表或独立迁移；不得在执行本包时重建、清空或回滚该表。
3. 23 回测、24 因子挖掘、25 融合实验、26 样本外验证需先各自登记成功结果，才能作为竞争引用证据。未登记时在页面保留空引用并标为不可用，不补造记录。
4. 回退镜像需提前拉取并记录摘要；本包不构建、不发布镜像。

## 3. 开关

| 变量 | 默认 | 作用 |
|---|---|---|
| `COINSCOPE_STRATEGY_COMPETITION_ENABLED` | `false` | 全局允许提交策略竞争任务；关闭后历史任务和结果仍可读取 |
| `COINSCOPE_STRATEGY_COMPETITION_LEASE_MS` | `120000` | 任务领取租约；只影响任务状态，不影响交易核心 |
| `RESEARCH_JOBS_ENABLED` | `false` | 既有研究任务总开关；迁移/任务 API 未启用时本项保持关闭 |

`STRATEGY_COMPETITION` 在数据库中的单项开关默认关闭；即使全局开关开启，仍需操作员显式启用后才能提交。停用只阻止新任务，不删除已有任务、输入、结果或失败原因。

## 4. 发布顺序

1. 只读核查活动模拟盘/实盘策略会话、持仓、挂单、在途研究任务及回退镜像；任一项非零或未知先评估影响，不得继续。不得读取或修改真实凭证。
2. 确认 `V12_23__quant_research_job.sql` 已在隔离环境应用；核对相关表行数不被本包改变。
3. 用 `COINSCOPE_STRATEGY_COMPETITION_ENABLED=false` 部署 `backend` 与 `frontend`；确认 `/actuator/health`、原 `quant:8091`、`/live/*` 与量化研究页原有标签正常。
4. 在隔离环境将全局开关设为 `true`，由操作员调用 `POST /api/quant/research/competitions/types/enable` 启用单项，再提交至少两套候选的竞争任务。
5. 核对返回的 `jobId`、`inputDigest`、`algorithmVersion`、`strategyVersion`、结果或失败原因；刷新页面和重新登录后按任务号重开必须一致。
6. 停用 `STRATEGY_COMPETITION`，确认新提交被拒绝、历史结果仍可打开；恢复后再次提交，确认任务编号递增且相同幂等键不会重复计算。
7. 检查 `capital.merged=false`、`selection.holdoutUsedForSelection=false`、`paperFillsConfirmedByExchange=false`、`candidateRecord.state=CANDIDATE_ONLY`；页面不得出现策略启动或下单入口。

## 5. 逐项验收

- 打乱候选顺序：同一输入摘要、排名和输出摘要一致。
- 并列：相同净表现/成本压力/回撤/样本量共享排名，以候选编号稳定排序。
- 全亏、单边行情、成本加倍、样本不足：分别产生非正净收益、未超基准、双倍成本失败、样本不足的淘汰理由，不降低门槛。
- 全部淘汰：`champion=null`、`allEliminated=true`、`candidateRecord=null`，不强行选冠军。
- 保留期：输入包含最终保留期 K 线时拒绝；竞争只用验证期排名。
- 本金与成交口径：每个候选独立资金，不出现合并本金；回放成交不标为交易所模拟盘或实盘成交。
- 持久化与重开：重启后端后按任务号仍能读取；失败任务保留失败原因。
- 单项停用与权限：访客/非操作员提交、读取、切换均被拒绝；跨账户任务号读取返回不存在。

## 6. 本机验证命令（独立测试环境）

```powershell
# Python：纯决策层 15 项 + 真实 compare 集成 + 本地 HTTP 路由
$env:PYTHONPATH="$env:TEMP\coinscope_pydeps;quant;quant\tests;integrations\vnpy-cta\runtime"
py -m unittest discover -s quant/tests -p "test_strategy_competition.py" -v
py -m unittest discover -s quant/tests -p "test_candidate_workbench.py" -v
py -m unittest discover -s quant/tests -p "test_competition_http.py" -v

# 前端
cd frontend
npm.cmd run typecheck
node --test tests/item27.test.mjs
npm.cmd run build

# 后端：在隔离副本中运行受影响测试，避免其他并发改动干扰
mvn -o -B -f backend/pom.xml "-Dtest=QuantStrategyCompetitionServiceTest,QuantStrategyCompetitionControllerTest" test
```

浏览器演练必须另记视口、截图和错误数；当前没有浏览器证据，因此不得把页面标为已实测。

## 7. 回退

1. 先将 `COINSCOPE_STRATEGY_COMPETITION_ENABLED=false`，并在数据库中把 `STRATEGY_COMPETITION` 类型设为停用；确认新提交立即被拒绝。
2. 恢复上一 `backend` 与 `frontend` 镜像，保持原 `quant:8091` 和 `/live/*` 不变；不要重启交易核心，除非另行完成活动会话影响评估。
3. 保留 `quant_research_job`、`quant_research_job_event`、`quant_research_type_setting` 中全部任务、输入、结果、失败原因与开关记录；禁止 `DROP TABLE`、`docker compose down -v` 或旧库覆盖。
4. 重新验证健康、原研究入口、`quant:8091`、`/api/quant/live|real` 与业务页面；恢复上线按第 4 节重新执行。

## 8. 当前状态

本目录是 27 号发布模板/候选材料。没有真实镜像摘要、隔离数据库迁移回放、隔离 `apply → verify → rollback → 再 apply`、浏览器与真实服务器证据时，`manifest.json` 必须保持 `CANDIDATE_NOT_DEPLOYABLE` 且 `verification.deployable=false`。本机单元测试和静态模板不能替代隔离部署证据。
