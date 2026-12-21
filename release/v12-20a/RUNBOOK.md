# CoinScope V12 20A · 独立 FastAPI 研究服务发布手册

本候选包交付 `20A · 独立 FastAPI 镜像与第一项真实计算`。它只新增一个内部服务 `research-api` 和专用内部网络，不修改 `quant:8091`、`/live/*`、Java 交易路由、数据库或任何交易所/账户凭证；不恢复旧影子账户，也不复用已停用的 `compose.v12.yaml`、旧研究项目名和旧账户启动脚本。

`research-api` 在容器网络内监听 `8100`，镜像内为非特权用户 `research`（UID 10001），发布覆盖文件不映射任何宿主端口，诊断接口默认关闭。服务只接受 BTC-USDT-SWAP 4H 的冻结输入，调用与旧 `/research` 相同的 `run_research`，输出始终是 `executionMode=research` 的只读研究结果。

## 边界与开关

- 无交易凭证：覆盖文件不注入 `OKX_*`、数据库账号、账户令牌或会话；镜像只复制 7 个只读研究模块、固定版本的 vn.py 运行库和 `research_v12` 包。
- 无执行权：没有 `/live/*`、下单、撤单、平仓、调杠杆或启用策略的代码路径；交易执行留在 Java。
- `RESEARCH_V12_DIAGNOSTICS_ENABLED` 默认 `false`；为 `false` 时 `POST /internal/v1/diagnostics/market-state` 在模型解析前返回 `403`，仅健康探针可访问。只有隔离对照栈可以叠加 `compose.isolated.yaml` 临时打开它并把端口映射到 `127.0.0.1`。
- 隔离诊断启用时必须提供 `RESEARCH_V12_DIAGNOSTICS_TOKEN`（请求头 `X-Research-Diagnostics-Token`），未配置令牌时接口与 readiness 均失败关闭；`RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY` 默认 `1`（范围 `1–4`），超出并发返回 `429`。`compose.release.yaml` 不注入诊断令牌，只有 `compose.isolated.yaml` 显式注入。
- `GET /health/live` 是进程存活探针；`GET /health/ready` 核对 `requirements.txt` 的锁定版本与实际安装版本，不一致即 `503`。Dockerfile 与发布 Compose 的容器健康检查统一使用 `/health/ready`。
- 输入边界：固定 `BTC-USDT-SWAP` / `4H`；恰好 300 根连续、对齐且已收盘的 K 线；最后 1 根必须是相对 `observedAt` 的最新已收盘 4H 周期；配对行情 300 根对齐；字段类型、数值范围与 NaN/Inf 均被拒绝。K 线时间按 UTC 微秒严格对齐，500 毫秒偏移、窗口首尾越界与配对不同步均拒绝。
- 请求正文边界：诊断接口保持明确的 2 MiB 上限；任务入口按 `RESEARCH_REQUEST_MAX_BYTES` 限制实际读取字节数（发布默认 `524288` 字节，范围 `4096–4194304`）。两者都在 FastAPI 模型解析前生效，缺失 `Content-Length` 的分块请求同样按实际字节计数，超限返回不会回显请求正文的 `413`。
- 辅助数据缺失或过期时降级而不是失败：K 线信号仍计算，订单流/资金费/统计套利标记 `unavailable` 且 `dataReady=false`。

## 包内容

- `compose.release.yaml`、`compose.isolated.yaml`、`config.example.env`、`RUNBOOK.md`、`release.sh`。
- `build-context/`：实际镜像构建输入（`quant/Dockerfile.research-v12`、7 个研究模块、`quant/research_v12/`、`integrations/vnpy-cta/runtime/`、依赖锁），可用仓库根上下文重建。
- `fixtures/btc-usdt-swap-4h-300.json`：冻结的公开行情输入、`observedAt`、配对数据、订单流、资金费、`dataChecks`、来源、截止时间与内容摘要。
- `evidence/`：本机测试日志、旧/新对照报告、离开源码目录的模拟启动结果、Compose 有效配置片段、Docker 阻塞记录。
- `manifest.json`、`SHA256SUMS`：版本、构建输入摘要、镜像占位、目标平台、验证状态。

## 检查与计划

```sh
sha256sum -c SHA256SUMS
cp config.example.env release.env
# 填写 RESEARCH_V12_IMAGE、RESEARCH_V12_IMAGE_ID、RESEARCH_V12_TEST_PORT、
# RESEARCH_V12_FIXTURE、RESEARCH_V12_DIAGNOSTICS_TOKEN 与隔离项目名后：
bash release.sh check --config "$PWD/release.env"
bash release.sh plan  --config "$PWD/release.env"
```

`check` 在缺少镜像 ID、Docker daemon 不可达、基础 Compose 文件缺失、项目名看似现有/旧项目、或覆盖文件映射了宿主端口/未使用内部网络/诊断未默认关闭时失败。`plan` 不启动任何服务。

基础 `compose.yaml` 自身可能要求其环境变量（当前版本包含 `CLICKHOUSE_PASSWORD`）。隔离演练请准备独立的基座环境文件并通过 `RESEARCH_V12_BASE_ENV_FILE` 指向它，或在隔离 `release.env` 中写入隔离哑值；不得把生产 `.env` 传给演练项目。

## 隔离演练

仅允许在独立项目、独立镜像标签、独立回环端口和本地替身上演练；不启动现有前后端或 MySQL，不访问真实业务库与交易所私有接口。

```sh
# 在隔离测试主机上从发布包重建镜像（若清单未附镜像归档）
docker build -f build-context/quant/Dockerfile.research-v12 \
  -t coinscope-research-v12:v12-20a-20261218 build-context
docker image inspect --format '{{.Id}}' coinscope-research-v12:v12-20a-20261218
# 把实际 Image ID 写入 release.env 的 RESEARCH_V12_IMAGE_ID

bash release.sh check --config "$PWD/release.env"
bash release.sh apply --config "$PWD/release.env"
bash release.sh verify --config "$PWD/release.env"
bash release.sh rollback --config "$PWD/release.env"
bash release.sh apply --config "$PWD/release.env"
bash release.sh verify --config "$PWD/release.env"
```

`apply` 只在 `ISOLATED_TEST_ONLY=1` 且项目名包含 `isolated`/`rehearsal`/`test` 时运行，叠加 `compose.isolated.yaml` 启动 `research-api`，`--no-deps` 且 `--pull never`。`verify` 依次核对：隔离覆盖只映射一个 `127.0.0.1` 回环端口且显式配置诊断令牌、健康 live/ready（依赖锁满足）、发布覆盖文件无宿主端口且仅内部网络、诊断默认关闭且不注入令牌、健康检查使用 `/health/ready`、冻结输入携带诊断令牌返回 `executionMode=research` 与 `inputDigest`。`rollback` 只停止 `research-api`。

加回退后的服务状态：

```sh
docker compose -p <isolated-project> -f <base compose> \
  -f compose.release.yaml --profile research-v12 ps
```

`compose.release.yaml` 本身不含宿主端口、只连接内部网络且不注入诊断令牌；只有隔离测试叠加 `compose.isolated.yaml` 才映射 `127.0.0.1:${RESEARCH_V12_TEST_PORT}:8100`、临时打开诊断接口并注入 `RESEARCH_V12_DIAGNOSTICS_TOKEN`。两者都不得用于共享环境。

## 本机复验

```powershell
# 1) 隔离虚拟环境（不进入仓库）
py -3.14 -m venv $env:TEMP\coinscope-v12-20a-venv
& $env:TEMP\coinscope-v12-20a-venv\Scripts\python.exe -m pip install `
  -r quant/research_v12/requirements.txt
$env:PYTHONPATH = "integrations/vnpy-cta/runtime;quant"

# 2) 37 项契约、边界与旧 /research 对照测试
& $env:TEMP\coinscope-v12-20a-venv\Scripts\python.exe -B -m unittest `
  discover -s quant/tests -p "test_research_v12.py" -v

# 3) 真实 HTTP 旧/新对照（旧 stdlib /research vs 新 uvicorn 子进程）
& $env:TEMP\coinscope-v12-20a-venv\Scripts\python.exe -B `
  quant/research_v12/compare_legacy.py

# 4) 需重新冻结输入时（仅公开只读端点，无凭证）
py -3.14 -B quant/research_v12/freeze_input.py `
  quant/tests/fixtures/btc-usdt-swap-4h-300.json
```

## 回退

1. `docker compose ... stop research-api`（或 `bash release.sh rollback`）。这是完整回退：无数据库迁移、无卷、无宿主端口、无共享配置被改写。
2. 不需要也不允许重启或重建 `quant`、`backend`、`frontend`、`mysql`、`clickhouse`；不得执行 `docker compose down -v`。
3. 回退后确认 `quant:8091` 原状、`research-api` 已停止，且 `compose.release.yaml` 没有引入宿主端口。

## 当前状态

本次 20A 修复已完成实现与 37 项自动化测试、同输入旧/新 HTTP 对照（两种场景 `maxNumericDelta=0.0`）、Compose 静态校验。本机 Docker daemon 不可达，**未构建真实镜像、未取得镜像 ID/digest、未实际运行容器健康检查、未执行隔离 `apply → verify → rollback`**，因此候选包**不可标为“可部署”**。补齐镜像摘要、容器健康检查与隔离演练证据后，才可升级为“可部署，尚未上线”。
