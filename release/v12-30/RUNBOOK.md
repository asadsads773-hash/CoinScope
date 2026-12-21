# CoinScope V12 30 · AI 服务发布手册

本项只把 `backend`、`frontend` 和独立 `btc-monthly-review` 服务升级到带冻结调用契约、预算预留、调用审计、脱敏、超额熔断、崩溃恢复与降级的版本。`quant:8091`、`/live/*`、交易执行与风控代码不在本包变更范围内。

## 边界

- 默认 `COINSCOPE_AI_MONTHLY_BUDGET_USD=0`，付费测试、跨模块分析、连接测试和后台月度审阅都会被拒绝。
- 模型密钥只保存在 `btc-monthly-review` 的受保护状态/只读密钥卷；Java 只取得公开连接配置，审计与页面不保存或返回密钥。
- `COINSCOPE_AI_GATEWAY_TOKEN` 是服务间随机令牌，样例只留空；它不是模型供应商密钥。未配置时内部调用和月度 AI 审阅 fail-closed。
- `COINSCOPE_AI_DAILY_BUDGET_USD=0` 时继承月预算；设置正数后按 UTC 日期执行独立日上限。`COINSCOPE_AI_MAX_CALL_COST_USD` 与 `COINSCOPE_AI_MAX_CALLER_COST_USD` 共同限制单次预留，任一不足即不派发。
- 无法得到输入/输出单价时无法证明保守费用上限，付费调用默认拒绝；只有有效缓存仍可返回。`COINSCOPE_AI_MAX_INPUT_BYTES` 与 Worker 上限统一为 48000。
- 任何真实供应商验证都不在本发布包默认流程内。隔离验证只允许回环供应商替身，并明确标为替身记录。

## 包内容

- `build-context/backend/`、`build-context/frontend/`、`build-context/monthly/`：本项实际构建输入。
- `compose.release.yaml`、`compose.monthly.release.yaml`、`config.example.env`。
- `budget-audit-example.json`：脱敏合成账本样例，展示 `0.080→0.100` 超预留熔断和重启后未知费用；不是供应商账单。
- `migrations/V12_30__quant_ai_gateway.sql`：新建预算与审计表；已有表由 Java `AiCallSchema` 启动时按列检查增量扩展 `circuit_*`、`profile_revision`、`config_digest`、`estimated_usd`、`recovery_state`、`cost_reason`。
- `release.sh`、`manifest.json`、`SHA256SUMS`、`evidence/`。

## 发布前检查

```sh
sha256sum -c SHA256SUMS
cp config.example.env release.env
bash release.sh plan  --config "$PWD/release.env"
bash release.sh check --config "$PWD/release.env"
```

`check` 必须同时核对主项目和独立月度服务的 Compose、不可变镜像和只读交易影响证据。证据文件至少包含：

```json
{
  "readOnly": true,
  "readOnlySql": true,
  "readOnlyRequests": true,
  "activeDemoSessions": 0,
  "activeRealSessions": 0,
  "positions": 0,
  "pendingOrders": 0,
  "inFlightTasks": 0
}
```

存在活动交易或无法核实影响时不得应用。`quant` 容器不在更新目标中。

## 隔离环境顺序

1. 在隔离 MySQL 执行 `migrations/V12_30__quant_ai_gateway.sql`，确认只新增/扩展 `quant_ai_budget`、`quant_ai_call_audit`，不改交易表。已有表升级时启动新版 Java 后核对六个新增列均存在；确认后设置 `SCHEMA_MIGRATION_CONFIRMED=YES`。
2. 使用独立 Compose 项目、独立端口、独立数据库与无业务数据的网络，先加载三个不可变镜像并填写镜像 ID/摘要。
3. 保持预算 `0`、内部令牌为空，执行 `release.sh apply --config release.env`。
4. 配置本地供应商替身与临时服务令牌，只在隔离环境验证：
   - 成功、额度不足、并发超预算、响应超时、费用未知和服务断开。
   - 同一幂等键重复调用只产生一次替身请求与一次费用结算。
   - TEST/ANALYZE/MONTHLY_REVIEW 均使用同一 `v12.ai.complete.v2` 15 字段契约；配置并发修改、旧月报 revision、模型不一致均在调用供应商前或回执校验时拒绝。
   - `0.080` 预留实际 `0.100` 时进入 `AI_OVER_RESERVATION`，保留真实费用并打开付费熔断；后续付费调用拒绝，缓存读取仍可用。
   - 重启后 `RESERVED` 进入 `AI_NOT_DISPATCHED` 且不扣费；`DISPATCHED` 进入 `AI_OUTCOME_UNKNOWN` 并保守占用预留，原请求重查与对账不得重新调用供应商。
   - 预算预留、审计状态和结果片段可按 `requestId` 查询。
   - 停掉月度服务不改变既有订单管理、紧急保护和风控读取。
5. 将预算恢复为 `0`、停止月度服务，再执行回退与重新应用演练。

## 验证

```sh
bash release.sh verify --config "$PWD/release.env"
```

除脚本中的健康、静态页、设置和审计接口检查外，还应保存以下证据：

- 页面在 `1440×940` 与 `390×940` 显示预算、请求号、用量、费用、缓存/降级与结果摘要，无原始密钥或完整私有输入。
- 本地替身记录显示成功、429 额度不足、超时、未知 usage、连接中断与并发只放行一笔；不得称为付费实测。
- `quant:8091` 和相关交易保护容器未重建，AI 离线时规则风控测试仍通过。
- 没有 `docker compose down -v`、删表、清空审计或修改真实凭据的步骤。

复验命令（独立测试环境）：

```sh
python3 -m unittest discover -s quant/tests -p 'test_llm_gateway.py'
python3 -m unittest discover -s quant/tests -p 'test_btc_monthly_review.py'
mvn -B -f backend/pom.xml -Dtest=AiInputRedactorTest,AiGatewayServiceTest,AiConnectionsControllerTest,QuantSafetyServiceTest test
cd frontend && npm ci && npm run typecheck && npm test && npm run build && npm run test:ai-browser
```

真实 Java 类 → 真实 Python `/llm/complete` → 回环模型替身的联调冒烟（不读取真实密钥）：

```sh
python3 -m unittest discover -s quant/tests -p 'test_btc_monthly_review.py'
java -cp "<compiled-classes-and-test-classes>:<dependency-classpath>" \
  com.stockvision.quant.AiGatewayPythonIntegrationSmoke
```

冒烟应输出 `javaPythonIntegration=true`、三次模型动作均为 `SUCCEEDED`、供应商调用恰为 3 次、旧 revision 返回 `AI_PROFILE_REVISION_MISMATCH`，且按请求号对账保留 `AI_OUTCOME_UNKNOWN`。真实付费供应商仍需单独授权并核对账单，不能用该替身结果替代。

## 回退

1. 先将预算设为 `0` 并停止 `review`，避免任何模型请求继续产生费用或绕过新预算网关。
2. 恢复上一 `backend` 与 `frontend` 镜像；保留 `quant_ai_budget`、`quant_ai_call_audit` 和月度状态卷。
3. 不恢复旧月度镜像，除非已确认其遗留供应商密钥/环境变量已禁用；旧镜像可能没有预算控制。
4. 核对后端健康、`/system/llm` 页面和既有订单/风控路径。不得删除数据卷或执行历史覆盖。

## 当前状态

缺少真实目标架构镜像、Docker daemon 和隔离部署/回退证据时，本包只能标为候选，不能标为“可部署”。补齐不可变镜像摘要、隔离库迁移、`check → plan → apply → verify → rollback → 再 apply → verify` 证据后，才可升级发布结论。
