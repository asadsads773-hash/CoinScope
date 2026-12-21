# CoinScope V12 20B · 研究任务、MySQL 与独立 Worker 发布手册

本候选包交付 `20B · 独立 Worker、MySQL 任务和断点恢复`。它在 20A 的 `research-api` 基础上增加同一版本镜像中的 `research-worker`、一次性 `research-migrate`、独立研究库迁移、最小权限样例、任务接口、事件/结果查询与取消，以及隔离 MySQL 演练和回退步骤。

本项不修改 `quant:8091`、`/live/*`、Java 交易路由、主 `compose.yaml` 的交易服务或旧影子账户。研究容器只接收专用研究库地址和研究库账号，不接收 OKX 凭证、交易库地址或账户会话。执行权仍在 Java；Python 只读研究并写入研究库。

## 交付件

- `compose.release.yaml`：仅增加 `research-migrate`、`research-api`、`research-worker` 和专用内部网络；无宿主端口，不覆盖 `mysql`、`quant`、`backend`、`frontend`。
- `compose.isolated.yaml`：仅测试用的独立 MySQL 8.4.13 侧车、独立卷、隔离网络和 `127.0.0.1` API 端口；不得用于共享环境。
- `config.example.env`、`provision.sql.example`、`provision-isolated.sh`：变量名、最小权限授权和隔离库初始化样例；样例不含真实密码或令牌。
- `verify_job.py`、`wait_idle.py`、`release.sh`：只读核查/计划、隔离迁移、任务验收、排空与保留数据回退。
- `build-context/`：按 Dockerfile 列出的最小源码、依赖锁、迁移和 vn.py 运行库。
- `fixtures/btc-usdt-swap-4h-300.json`：20A 已冻结并对照过的 BTC 4H 输入。
- `evidence/`、`manifest.json`、`SHA256SUMS`：本机测试、隔离 MySQL 演练、Compose 检查、Docker 阻塞与校验和。

## 服务与开关

1. `research-migrate`：一次性运行 `python -m research_v12.migrate`，使用迁移账号，只能访问研究库。
2. `research-api`：FastAPI，监听内部 `8100`，提供健康、20A 诊断开关、任务提交/查询/事件/结果/取消；只做校验、入队和查询，不执行计算。
3. `research-worker`：独立进程，按数据库租约领取任务；心跳续租、检查点恢复、取消检查、重试上限和终态提交都在短事务内完成。
4. `research_worker_lanes` 只有 `heavy` 一行，确保初始重任务全局并发为 1；Worker 不创建周期任务，不自行重复调度。

默认门禁：

- `RESEARCH_INTAKE_ENABLED=false`：关闭 `POST /internal/v1/jobs`。
- `RESEARCH_CLAIM_ENABLED=false`：Worker 保持心跳和健康，但不领取任务。
- `RESEARCH_V12_DIAGNOSTICS_ENABLED=false`：20A 诊断接口关闭；只有 `compose.isolated.yaml` 临时打开。
- `RESEARCH_JOBS_DATABASE_REQUIRED=true`：`/health/ready` 同时核对依赖锁和迁移版本。

`X-Research-Service-Token` 从受保护文件注入。所有内部任务路由都要求该令牌；令牌缺失时失败关闭。20C 才由 Java 从会话主体生成并调用这些内部接口，本项不开放浏览器直达研究服务。

## 数据库与最小权限

研究库固定独立于交易库。部署人员替换 `provision.sql.example` 中的占位符后，在隔离 MySQL 创建：

- 迁移账号：只对研究 schema 有 DDL 与迁移账本权限。
- API 账号：输入/任务/事件/结果/取消所需的最小 `SELECT/INSERT/UPDATE`；无 `DELETE`、无 DDL。
- Worker 账号：输入只读，任务/租约/检查点/事件/结果所需最小权限；无 `DELETE`、无 DDL。

研究容器不接收交易库账号。验收必须用隔离 MySQL 中的哨兵交易表确认 API/Worker 账号查询被拒（`1142`），并确认 `DELETE` 与 `CREATE TABLE` 被拒。研究网络与数据库权限同时收敛，任何一项缺失都不得进入 ready。

## API 契约

```text
POST   /internal/v1/jobs                  202 + jobId
GET    /internal/v1/jobs                  列表/积压统计
GET    /internal/v1/jobs/{id}             状态、尝试号、租约、检查点与错误
GET    /internal/v1/jobs/{id}/events      after=N 增量事件
GET    /internal/v1/jobs/{id}/result      结果、错误、数据质量与摘要
POST   /internal/v1/jobs/{id}/cancel      按主体申请取消
GET    /internal/v1/status                队列计数、最旧等待、Worker 与 heavy lane
```

- 幂等键按 `(subject, idempotencyKey)` 唯一；同键同参返回原 `jobId`，同键异参返回 `409`。请求摘要当前为版本 2，包含 `maxAttempts`；旧版本 1 任务继续用旧摘要公式核对，同时单独核对 `maxAttempts`，不会静默复用不同重试次数的任务。
- 定时任务按 `(market, timeframe, closeAt, algorithmVersion)` 自然键去重；同自然键异输入拒绝。
- 输入在入队时冻结为内容摘要；Worker 重新核对冻结输入的规范 JSON 与摘要。
- 事件序号从 1 严格递增，进度值非递减；成功结果与 `SUCCEEDED` 同事务写入。
- 失败和取消也写入唯一终态结果行，包含 `errorCode/errorMessage`，不产生第二份有效结果。
- 最大尝试次数：提交端 `RESEARCH_MAX_ATTEMPTS_LIMIT` 是准入上限，超过直接 `422`；执行端同名配置在领取和失败结算时进一步收紧，实际生效次数为 `min(任务记录 maxAttempts, Worker RESEARCH_MAX_ATTEMPTS_LIMIT)`，不会出现配置写着限制却完全不生效的情况。
- `GET /internal/v1/status` 分别返回 `intakeEnabled/acceptingJobs`、`heartbeat`/`workerHeartbeatState`、`claimEnabled/claimState`、`inFlight`、`consumable`、`queueState`、`executableQueueLength` 和 `drain.state`。关闭领取时队列保留为积压，但 `executableQueueLength=0`，不会被显示成可消费。

## 迁移

迁移文件为 `001` 至 `008`，记录在 `schema_migrations` 并校验 SHA-256；`008_job_digest_version_and_worker_claim` 增加任务请求摘要版本与 Worker 领取开关/最近领取时间。重复执行返回无新增；打包文件或已应用账本的摘要与已知契约不符直接失败。

就绪检查 `ready(role="api"|"worker")` 核对完整迁移版本集、已知校验值、8 张必需表以及当前运行账号的表级权限。空库、部分迁移、摘要不符、表缺失或缺少所需 `SELECT/INSERT/UPDATE` 都如实返回不可用及缺口；只数迁移条数不会通过。

空库演练：

```sh
RESEARCH_DB_HOST=127.0.0.1 RESEARCH_DB_PORT=33306 \
RESEARCH_DB_NAME=coinscope_research \
RESEARCH_DB_USER=<migration_user> RESEARCH_DB_PASSWORD=<isolated_password> \
python3 -m research_v12.migrate
```

旧版演练以 `--up-to 004_research_results` 建立 001–004 基线，写入任务/事件/结果行，再运行完整迁移；005–008 必须补齐检查点、heavy lane、Worker 表与版本/领取字段且保留旧行。旧任务的 `request_digest_version` 默认为 1，继续兼容原摘要。不得把本演练描述为已有 20A 历史库升级，因为 20A 没有持久化任务表。

## 隔离发布演练

复制 `config.example.env` 到仓库外受保护路径，填写镜像 ID、独立项目名和秘密文件路径。完整任务路径演练在私有副本中临时设置：

```sh
RESEARCH_INTAKE_ENABLED=true
RESEARCH_CLAIM_ENABLED=true
RESEARCH_V12_REQUIRE_JOB_PATH=1
```

只允许 `ISOLATED_TEST_ONLY=1` 且项目名含 `isolated`、`rehearsal` 或 `test`。

```sh
sha256sum -c SHA256SUMS
bash release.sh plan  --config /protected/release.env
bash release.sh check --config /protected/release.env

# 目标机已预加载不可变镜像并核对 RESEARCH_V12_IMAGE_ID 后
bash release.sh apply  --config /protected/release.env
bash release.sh verify --config /protected/release.env
```

`apply` 的顺序固定为：启动独立 MySQL 侧车并等待健康 → 一次性迁移 → 启动 API 与 Worker。`verify` 核对：

- 服务健康、依赖锁满足、研究库迁移版本就绪；
- 发布覆盖无宿主端口；隔离覆盖仅映射 `127.0.0.1:<test-port>:8100`；
- 研究服务只加入隔离 DB 网络，不加入基础 `default` 网络；
- 冻结输入完成一次任务，结果摘要匹配、事件序号连续、终态存在。

若门禁保持关闭，`verify` 只验证健康和配置，并明确打印“未执行任务路径”；需要完整演练时设置 `RESEARCH_V12_REQUIRE_JOB_PATH=1`，此时门禁未开会直接失败。

## 回退

```sh
bash release.sh rollback --config /protected/release.env
```

回退顺序固定：

1. 先以 `RESEARCH_INTAKE_ENABLED=false` 仅重建 `research-api` 关闭新入队；Worker 保持运行，不先重建、不打断已经领取的任务。
2. 对 Worker 执行带超时的优雅停止（`docker compose stop -t <timeout>`）。已领取任务保持合法租约直到终态或形成有据可查的检查点；超过停止宽限期时租约仍保留，任务进入显式待恢复状态。
3. `wait_idle.py --require-intake-closed` 同时核对 RUNNING 数量、过期租约、重任务槽与领取状态：只有全部满足 `DRAINED` 才返回 0；重任务槽已失活但仍有 RUNNING/过期租约时返回 2 和 `PENDING_RECOVERY`，绝不把空槽当作排空证据；超时返回 1。`release.sh` 对 `PENDING_RECOVERY` 保留数据后以退出码 3 明确报告，不声称已排空。
4. 如提供并校验了 `RESEARCH_V12_OLD_IMAGE/ID`，仅把 API 恢复到兼容旧镜像；否则 API 保持当前镜像且入队关闭。需要恢复在途任务时，以同一迁移版本和 `RESEARCH_CLAIM_ENABLED=true` 启动 Worker，旧租约到期后以 `attemptNo+1` 接管并从最近有效检查点继续。
5. 保留研究 schema、迁移账本、输入、任务、事件、检查点、结果和独立卷；禁止 `docker compose down -v`、删表或清卷。
6. 核对 8 张研究表、8 个迁移记录和既有任务行仍存在。

回退完成后可再次执行 `apply → verify`；迁移应无新增，旧任务和事件继续存在。若旧镜像不兼容，禁止自动降级，应前向修复。

## 故障与恢复

- 进程退出策略：`research-api` 与 `research-worker` 使用 `restart: unless-stopped`，容器异常退出后只在研究服务自身重启，不重启也不依赖 mysql、quant、backend 或 Java 交易进程；`research-migrate` 保持一次性 `restart: "no"`。手工 `stop`（例如回退）不会被策略自动拉起。
- Worker 被杀/重启后：租约到期，下一 Worker 在同一 heavy lane 内回收；有取消申请则终态取消，达到尝试上限则 `LEASE_EXHAUSTED`，否则进入退避重试并在原任务上继续。连续崩溃时应关闭领取并通过状态接口区分心跳正常、领取暂停与在途待恢复。
- 冻结输入永久不可用：领取事务内核对行存在、规范 JSON 与摘要；确定缺失、非法或摘要不符时写入 `FAILED` 结果、`frozen_input_failed` 诊断事件并释放重任务槽，随后继续领取其他任务。暂时数据库异常回滚整笔事务，任务保持可重试，不会写假终态。
- 旧进程迟到：心跳、检查点、失败与成功写入都校验 `owner + leaseToken + attemptNo + 未过期`；任一不符返回 `LEASE_LOST`，不能覆盖新结果。
- 运行中取消：API 只记录取消申请；Worker 在下一检查点或终态前检查并提交 `CANCELLED`。取消与成功竞争由任务行锁线性化。
- 积压查询：API 使用无锁只读查询；持有 heavy lane 的慢任务不会阻塞状态、事件、结果与积压查询。
- 结果原子性：在结果表插入注入失败时，任务仍为 `RUNNING`，无结果、无终态事件；移除故障后同一租约可重试提交一次。
- 交易隔离：基础 `compose.yaml` 与 Java 交易服务没有对研究服务的启动依赖；发布形状检查拒绝任何非研究服务 `depends_on` 研究服务。

## 本机复验

```powershell
py -m venv $env:TEMP\coinscope-v12-20b-venv
& $env:TEMP\coinscope-v12-20b-venv\Scripts\python.exe -m pip install `
  -r quant/research_v12/requirements.txt
$env:PYTHONPATH = "integrations/vnpy-cta/runtime;quant"

& $env:TEMP\coinscope-v12-20b-venv\Scripts\python.exe -B -m unittest `
  quant.tests.test_research_v12 -v

$env:RESEARCH_TEST_MYSQL_ISOLATED = "1"
$env:RESEARCH_TEST_MYSQL_HOST = "127.0.0.1"
$env:RESEARCH_TEST_MYSQL_PORT = "33306"
$env:RESEARCH_TEST_MYSQL_USER = "<isolated_admin>"
$env:RESEARCH_TEST_MYSQL_PASSWORD = "<isolated_admin_password>"
& $env:TEMP\coinscope-v12-20b-venv\Scripts\python.exe -B -m unittest `
  quant.tests.test_research_v12_jobs -v
```

测试只连接临时独立 MySQL 8.4，不读取真实凭证或连接业务库。测试账号与口令在运行时随机生成，并在用例结束清理。

## 当前状态

- 本机已完成：20A `37/37`、20B `27/27` 自动化测试；使用本机临时独立 MySQL `8.4.13`（全新临时数据目录、`127.0.0.1:33306`）覆盖空库、部分迁移、001–004 旧版升级到 008、摘要篡改、运行权限缺口、坏队首与缺失冻结输入、暂时数据库错误回滚、`maxAttempts` 版本兼容与执行端收紧、回退暂停后重启续跑与历史保留、心跳/领取/在途/可消费状态区分；`wait_idle.py` 用回环 HTTP 替身验证 `DRAINED=0`、`PENDING_RECOVERY=2`、未关入队超时 `=1`。既有 Uvicorn API + 独立 Worker 双进程链路仍保留。
- 本轮未执行真实镜像构建/加载、容器级 `apply → verify → rollback → apply`、容器重启恢复或隔离 MySQL 侧车启动；Docker daemon 在本机不可达。`restart: unless-stopped` 的进程退出恢复和回退脚本的容器级排空仍待隔离主机核验。因此本候选包状态保持 `CANDIDATE_NOT_DEPLOYABLE`，不得标为“可部署”。
- 在具备 Docker daemon 的独立主机补齐上述证据后才可升级状态；不得把本机临时 MySQL 演练冒充容器网络或目标服务器验收。

下一编号仅交接 `20C · Spring Boot 鉴权、服务器调度、Vue 任务页`；本轮到此停止。
