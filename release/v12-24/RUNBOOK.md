# CoinScope V12 · 第 24 项 · 因子自动挖掘发布手册

本包只增加因子自动挖掘研究任务：Java 侧登记、定时器、租约 Worker 和持久化表，Python 侧只提供无交易凭证的白名单因子计算。旧的同步接口 `POST /api/quant/factors/scan`、`quant:8091` 和 `/live/*` 均保留。

## 1. 边界与前置

- 研究进程不读取 OKX 凭证，不访问账户、订单或策略接口，不能下单、撤单、平仓、调整杠杆或启用策略。
- 本包不恢复旧影子账户，不替换现有模拟盘 `DEMO` 与实盘 `REAL` 账户环境。
- 只有操作员会话可调用 `/api/quant/research/factor-scan/**`；所有写请求继续使用现有会话与 CSRF 校验。
- 推理输入只来自 Java 已确认的连续已收盘 K 线；`closedThrough` 与输入摘要在任务中冻结并持久化。
- 公式白名单固定为 `momentum`、`deviation`、`volatility`，回看 20 根、方向 `+1/-1`、成本 8 bps；单任务最多 4 个市场、24 个预注册试验、300–600 根 K 线和 15 秒计算预算。
- 部署前必须确认任务 20B/20C 的 Java 会话鉴权与操作员边界兼容；本项不修改 BACKTEST 的 `/api/quant/research/jobs`，使用独立前缀 `/api/quant/research/factor-scan/**`。

## 2. 发布内容

- `migrations/V12_24__quant_factor_task.sql`：只执行 `CREATE TABLE IF NOT EXISTS`，新增任务、试验、全局去重计分、事件和设置五张表。
- `quant`：`POST /factors/search` 白名单计算入口；保留 `POST /factors/scan` 与全部 `/live/*` 行为。
- `backend`：持久化任务、独立单线程调度器、租约恢复、取消/停用/恢复、跨任务 `evaluation_key` 去重、完整试验和失败原因查询。
- `frontend`：保留即时扫描，新增后台提交、任务列表与详情、全部试验、失败/泄漏证据、按任务号重开、单项停用和总调度开关。

## 3. 逐项上线顺序

1. **备份与迁移**：备份研究相关库；显式执行 `migrations/V12_24__quant_factor_task.sql`。重复执行不得改表或删除记录。
2. **关闭状态部署**：先保持 `COINSCOPE_FACTOR_TASKS_ENABLED=false`、`COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED=false`，部署 `quant`、`backend`、`frontend` 到不可变镜像。
3. **兼容检查**：核对原 `/api/quant/factors/scan`、`/health`、交易页和 `/live/*` 未变化；核对新前缀未认证/访客/非操作员均被拒绝。
4. **手工任务**：设 `COINSCOPE_FACTOR_TASKS_ENABLED=true`，保持 `SCHEDULE_ENABLED=false`。操作员提交 1 个任务，检查任务号、冻结输入摘要、版本、进度和全部试验。
5. **中断恢复**：在隔离环境于一次试验完成后终止 backend。等待租约过期并启动新实例，核对 `attempt` 增加、已完成 `evaluation_key` 不再次调用 Python、剩余试验继续且旧租约不能回写。
6. **真实定时触发**：设 `COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED=true` 并保持持久化总开关开启。至少观察一个实际已收盘周期，核对生成 `SYSTEM/SCHEDULE` 任务、同一收盘桶只登记一次；该证据不能由手工提交替代。
7. **页面重开**：关闭浏览器后等待任务完成，再按 `?tab=factors&job=<taskId>` 重开；核对候选、淘汰、失败、超时、预算耗尽和重复复用记录均来自持久化数据。

## 4. 隔离环境演练

```sh
export COMPOSE_PROJECT_NAME=coinscope-v12-24-isolated
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml \
  --env-file ./config.env config --format json > /tmp/v12-24-compose.json
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml \
  --env-file ./config.env up -d --wait --no-deps quant backend frontend
```

隔离项目必须使用独立数据库、端口和卷；默认关闭交易写入和付费调用。禁止把真实凭证放进本包。

## 5. 验证清单

- [ ] `quant` 健康为 `UP`，旧 `/factors/scan` 仍返回原报告结构。
- [ ] 定时方法 `runScheduledOnce` 从已收盘时间桶创建并执行任务；连续两次调用同一桶只生成一个任务。
- [ ] `inputSha256`、`methodVersion=3`、`searchVersion=2`、`codeRevision`、`planSha256`、`selectionPolicy`、`familySize`、`alpha`、分桶规则、有效样本、结果摘要和 `leakageCheck` 均随任务持久化。
- [ ] 复核同值样本不决定上下三分位成员；边界并列导致贡献为空；相同原始指标在试验族/阈值变化后使用不同 `evaluationKey`；重复或重叠保留期显式标为 `independentHoldout=false`。
- [ ] 每个预注册假设都有终态，允许 `CANDIDATE`、`ELIMINATED`、`FAILED`、`TIMED_OUT`、`BUDGET_EXHAUSTED`、`DUPLICATE_REUSED`。
- [ ] 每个试验保存公式及版本、来源、适用市场、预测目标、成本后贡献、失效条件和重复关系。
- [ ] 修改留出段价格不改变开发段门槛、候选选择和开发淘汰原因。
- [ ] `maxHypotheses` 或剩余时长用尽后，后续项记为预算耗尽且不再调用 Python。
- [ ] 相同冻结输入和同一假设跨任务命中 `evaluation_key` 时只计分一次；重复任务明确标记复用关系。
- [ ] 任务租约过期后由新 Worker 恢复；旧 `lease_owner + attempt` 的完成、心跳和试验写入均影响 0 行。
- [ ] 排队任务可单项停用与恢复；运行中可请求取消；关闭页面只停止轮询，不取消服务端任务。
- [ ] 失败码 `MAX_ATTEMPTS_EXCEEDED`、计算失败、超时和泄漏检查失败均可从详情与事件查询。
- [ ] 未认证、访客、普通非操作员、缺少 CSRF 的请求均被拒绝；同幂等键不同输入返回冲突。

## 6. 回退

1. 先在页面请求取消运行中任务；队列任务切为停用。
2. 将 `COINSCOPE_FACTOR_TASKS_ENABLED=false`、`COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED=false` 并重启 backend，停止新任务登记与领取。
3. 按 `QUANT_OLD_IMAGE`、`BACKEND_OLD_IMAGE`、`FRONTEND_OLD_IMAGE` 恢复旧镜像。
4. 保留 `quant_factor_*` 五张表和任务历史，不执行 `DROP TABLE`，不把异步失败任务自动转发给旧同步扫描。
5. 复核原 `/api/quant/factors/scan`、`quant:8091` 健康、交易页和 `/live/*`。数据库研究记录兼容时可按第 3 节重新升级；若迁移不兼容，停在只读保留状态并记录前向修复。

当前候选包若没有真实镜像 ID/摘要、隔离部署、定时触发、Worker 恢复和回退再升级证据，必须保持 `CANDIDATE_NOT_DEPLOYABLE`。
