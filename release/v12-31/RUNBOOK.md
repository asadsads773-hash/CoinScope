# CoinScope V12-31 · AI 自主研究发布与回退手册

本手册只用于隔离项目演练，不代表已经取得服务器或供应商真实运行验收。发布包默认全部关闭 AI、自动调度和付费调用。

## 边界

- Java 是唯一周期触发方，负责提案、预算门禁、规则复核、23–27 子任务依赖、父子编号、重试/恢复和最终候选或淘汰结论。
- `research-api`、`research-worker` 复用 20B 持久化任务库、FastAPI 与 Worker，并已接通 Java 的版本化 `AI_RESEARCH_STAGE` 契约；当前内置执行器是仅用于隔离编排/证据/恢复验收的确定性适配器，不等同于正式 23–27 回测、因子、融合、OOS 与竞争算法。
- `research-validator` 只运行 `round3_ops12.validate_proposal` 与 `deterministic_rule_check` 的只读静态校验，不持有交易凭证、不连接交易库、不执行模型文本或公式。
- 模型调用优先走 30 号 `AiGatewayService` 的审计与预算路径；外部 HTTP 提案模式仅作兼容，默认不启用。
- 研究进程和 AI 结果最高只能形成“研究候选”或“淘汰”，不会修改风控、授予交易权限、启用策略或调用订单接口。
- 发布不修改 `quant:8091`、`/live/*` 或既有 Java 风险保护配置。更新 Java 后端前仍须只读核对活动策略会话、订单和在途任务。
- 不打包真实 `.env`、凭证、业务库、订单或账户数据。

## 前置条件

1. 已部署并验证 30 的 AI 网关、调用审计与预算；先在隔离环境设置明确的月度预算和单次上限。
2. `research-runtime` 镜像提供 20B `POST /internal/v1/jobs`、任务状态/结果读取、FastAPI 上下文端点和持久化 Worker；任务类型为 `AI_RESEARCH_STAGE`，冻结参数包含 23–27 阶段、主体、幂等键、父任务和输出摘要。
3. `GET /internal/v1/ai-context` 返回 `v12.ai-research.context.v1`，只含授权脱敏摘要；31 会在 Java 侧再次按字段白名单清洗并重算摘要。
4. 目标 MySQL 已备份，发布人员已取得执行 `migrations/V12_31__ai_autonomous_research.sql` 的单独授权。
5. 目标环境拥有不可变镜像摘要，不能使用开发机缓存或浮动标签。

## 配置步骤

1. 从 `config.example.env` 复制受保护配置，替换镜像摘要与占位 token；不要把真实值写入发布目录或 Git。
2. 保持 `COINSCOPE_AI_RESEARCH_ENABLED=false`、`COINSCOPE_AI_RESEARCH_SCHEDULE_ENABLED=false`，先将 30 的月度预算设为 0 做启动检查。
3. 设置 `COINSCOPE_AI_RESEARCH_VALIDATOR_TOKEN`、`RESEARCH_INTERNAL_TOKEN` 为部署环境生成的不同长随机值；研究库使用只覆盖独立 schema 的迁移/API/Worker 账号。
4. 依次完成静态校验、只读计划、隔离数据库迁移、镜像部署、健康与权限验证，再在隔离数据中开启预算和手工轮次。

## 命令与预期结果

```sh
# 1. 校验清单、校验和、迁移文件、Compose 结构和 Docker 可用性（只读）
RELEASE_BASE_COMPOSE_FILES=/srv/coinscope/compose.yaml \
RELEASE_ENV_FILE=/srv/coinscope/v12-31.env \
COMPOSE_PROJECT_NAME=coinscope-v1231-drill \
sh release.sh check

# 2. 查看变更与回退计划，不修改服务
sh release.sh plan

# 3. 在隔离数据库中执行 Java 31 迁移，并由 research-migrate 执行 20B 迁移
# mysql --host=<isolated-db> --database=<isolated-db> < migrations/V12_31__ai_autonomous_research.sql
# docker compose ... up -d research-migrate

# 4. 先取得只读影响证据；manifest 为 DEPLOYABLE 且镜像摘要齐全后才允许 apply
RELEASE_PREFLIGHT_EVIDENCE_FILE=/srv/coinscope/preflight.json \
RELEASE_MIGRATION_CONFIRMED=true \
sh release.sh apply

# 5. 只读验证；不得触发模型、订单或策略
BACKEND_PORT=18080 FRONTEND_PORT=15173 sh release.sh verify

# 6. 回退：先关开关，再恢复旧镜像；保留四张表与全部编号记录
BACKEND_OLD_IMAGE='registry.example.invalid/old-backend@sha256:...' \
FRONTEND_OLD_IMAGE='registry.example.invalid/old-frontend@sha256:...' \
AI_RESEARCH_VALIDATOR_OLD_IMAGE='registry.example.invalid/old-validator@sha256:...' \
AI_RESEARCH_RUNTIME_OLD_IMAGE='registry.example.invalid/old-runtime@sha256:...' \
sh release.sh rollback
```

`check` 的预期结果：清单、迁移 SHA-256 和 Compose 结构通过；Docker 不可用或清单不是 `DEPLOYABLE` 时必须明确失败，不能继续调用。`plan` 只打印步骤。`verify` 预期 backend health 为 `UP`，未登录访问 `/api/quant/autonomous-research/status` 返回 `401`，前端根页可读，且不产生供应商或交易请求。

## 隔离演练顺序

1. 以全部开关关闭启动，确认原账户查询、订单管理和风险保护接口行为不变，31 页面显示“未启用”。
2. 开启 30 的测试预算与 31 的 `enabled=true`、`schedule-enabled=false`，配置校验器、上下文与研究任务运行时；从操作员页面仅提交 `requestId`，关闭浏览器后由 Java 调度器、FastAPI 与 Worker 推进到最终结论。
3. 分别注入：忽略提示指令、`executeTrade`/权限越权、非法公式、超预算、重复请求、重启时任务已在外部执行、任务中途失败。
4. 确认父轮次和 23–27 子任务编号、幂等键、外部作业号、输入/父输出摘要、原始/规范化提案、模型调用费用、资源消耗、失败原因、淘汰或候选理由均能从详情接口逐项追溯。
5. 关闭 `enabled` 与 `schedule-enabled`，再次确认风险保护和订单管理仍可用；不要删除研究表。
6. 执行旧镜像回退、验证、再升级，并将实际摘要、镜像 ID、命令和设备时间写入候选包的 `evidence/`。

## 回退与故障处理

- **模型超时/响应丢失或重启时未结算**：该轮记录“费用未知”，禁止自动重放或继续 23–27；当日含未知费用调用时后续模型调用保持阻断。
- **校验器不可用或响应不合法**：不创建研究任务，轮次标为失败；原交易与账户路径不依赖该校验器。
- **23–27 中途失败**：可重试任务保留外部编号并按同一幂等键恢复；终止失败或淘汰会把后续任务标为 `STOPPED`。重启不会越过前序失败继续。
- **预算或权限异常**：关闭 `COINSCOPE_AI_RESEARCH_ENABLED` 与 `COINSCOPE_AI_RESEARCH_SCHEDULE_ENABLED`，回退 backend/frontend/validator 镜像；保留 `quant_ai_research_*` 四张表，禁止用删库或删卷代替回退。
- **数据库兼容问题**：禁止自动降级删除列；记录前向修复步骤，必要时仅停止新轮次并入队与调度，保留老记录只读。

## 当前交付缺口

- 没有 Docker daemon、目标镜像 ID/摘要，因此未执行隔离 `apply/verify/rollback/再升级`。
- 正式 23–27 算法路由仍需把 23 回测、24 因子、25 融合、26 OOS、27 竞争的真实计算结果接入 `AI_RESEARCH_STAGE`；当前确定性适配器只能用于契约与故障恢复演练，不得将它的 CANDIDATE 当成正式研究结论。
- 20B/23–27 的真实持久化任务适配、上下文端点与 Worker 已在本机契约/组件测试中验证；尚未在 Docker Compose 多容器网络和真实 MySQL 上验收。
- 30 的真实默认模型连接、供应商费用与服务器调度尚未实跑；包内只验证参数映射、预算门禁和失败映射。
- 未访问真实凭证、业务库、服务器或 OKX 私有接口；真实运行证据必须另行授权后补齐，未取得前不得将本候选标为“可部署”或“运行已验收”。
