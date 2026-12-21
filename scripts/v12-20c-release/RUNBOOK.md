# 20C · Spring Boot 鉴权、服务器调度、Vue 任务页（候选发布手册）

本候选只交付 `20C`：Java 侧鉴权/幂等/冻结输入/调度/SSE 转发、Vue 研究任务页和系统页研究服务状态。前置 `20A/20B`（`research-api`、`research-worker`、研究库迁移）由对应编号单独发布；本手册不启动研究容器、不改 `quant:8091`、不新增交易启动依赖。

## 交付物

- `artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar`：关闭新入口的 Java 版本（`RESEARCH_JOBS_ENABLED=false`、`RESEARCH_SCHEDULE_ENABLED=false`）。
- `artifacts/frontend/dist`、`artifacts/frontend/server.mjs`：任务页与系统页，继续把 `/api/quant/research/jobs*` 与 `/api/quant/research/status` 代理到主 Java 服务。
- `compose.release.yaml`、`config.example.env`、`release.sh`、`manifest.json`、`SHA256SUMS` 与本机验证日志。

## 配置样例

真实服务令牌只从受保护文件/环境注入，样例仅列名称。`RESEARCH_API_URL` 指向 20B 研究 API（如 `http://research-api:8100`），不得指向旧 `quant:8091`。两个开关默认关闭；配置缺失时保持关闭。

## 发布顺序（仅隔离环境，`ISOLATED_TEST_ONLY=1`）

1. 核对 20B `research-api`、`research-worker` 健康、队列与 Worker 心跳；确认研究令牌可被 Java 与 20B 同时读取。核对现有交易会话、持仓、挂单，保存上一版前后端镜像 ID。
2. `release.sh plan` 校验包完整性并打印计划；`release.sh check` 要求 Docker 可达且镜像已预加载，任一不满足即失败关闭。
3. 先以两个开关关闭应用 Java 与前端，确认原研究页、交易保护与 `/live/*` 正常。
4. 仅开启 `RESEARCH_JOBS_ENABLED=true`：操作员手动提交 BTC 4H，确认详情、事件流、结果/失败原因、取消、越权拒绝和提交超时按键找回；随后再单独开启 `RESEARCH_SCHEDULE_ENABLED=true`。
5. 验证关闭浏览器任务继续、重新登录按编号恢复、SSE 断线按事件号补读、无法推送时只读轮询、系统页队列/最旧等待/Worker 心跳/最近成功/调度状态。
6. 记录一次真实 4H 收盘自动触发与写库（未跨真实收盘周期时只记模拟时钟结果）。

## 资源限制与故障行为

- Java→20B 提交体上限 512 KiB（`RESEARCH_MAX_SUBMIT_BYTES`，需不大于 20B `RESEARCH_REQUEST_MAX_BYTES`），响应体上限 8 MiB，连接/读取超时 2s/10s。
- 每主体最多 2 条事件流，流 5 分钟自动结束并由客户端按 `after` 重连，心跳 15s，每批最多 200 条事件。
- 研究 API 不可用/超时：任务查询与状态返回“不可用/超时”，不回退旧 `quant:8091`、不自动重投；提交超时只按幂等键查询找回。
- Worker 停止：任务保持排队/租约恢复，Java 与交易保护路径不等待研究服务。

## 回退

1. 先关 `RESEARCH_SCHEDULE_ENABLED`，再关 `RESEARCH_JOBS_ENABLED`，保留在途任务与研究表/检查点/结果。
2. 恢复上一版前后端镜像（`release.sh rollback`，要求旧镜像已预加载且 `ISOLATED_TEST_ONLY=1`），保持新开关关闭；不重启 `quant`，不删除研究库。
3. 禁止把异步失败的研究任务自动转发给旧研究服务再执行一次；重跑必须由操作员以新幂等键提交。
4. 若必须重启 Java，先核查活动交易会话及订单并记录影响。

## 未验证项（缺证据不得标“可部署”）

- Docker daemon 不可达：未构建/归档实际镜像，未执行隔离 `apply → verify → rollback → apply`，无 imageId/digest。
- 未连接目标服务器、真实业务库、真实凭证或交易所；未验证真实 4H 跨周期、生产反代长连接和交易核心共存负载。
- 浏览器证据来自隔离夹具与生产代理，不是生产镜像；默认锁定 Chromium 未下载完成，本轮使用本机 Chrome。
