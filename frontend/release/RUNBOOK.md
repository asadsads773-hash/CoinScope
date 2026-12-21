# CoinScope V12 16A 前端发布手册

本手册用于 `output/releases/v12-16a-frontend-20261218/` 这类 **仅替换 `frontend`** 的增量发布。它不部署或重启 `backend`、`quant`、MySQL、ClickHouse、研究服务或任何交易核心；不执行数据库迁移、不调用 OKX 下单/撤单/平仓接口、不删除数据卷。`release.sh` 只使用显式配置中的项目名、端口、基础 Compose 文件、受保护配置和证据路径，不扫描开发机或服务器的默认环境。

## 1. 硬性范围与阻塞项

### 1.1 本次允许改动的范围

- 只替换 `frontend` 容器，且使用 `up -d --no-deps --no-build --pull never --force-recreate frontend`。
- 不改数据库结构、交易策略、仓位、订单、风控或账户配置；不执行 `compose down`、`-v`、卷删除或 prune。
- 目标前端必须保留镜像内 `server.mjs` 的生产静态服务和 `/api`、`/okx-ws` 代理；`compose.release.yaml` 不覆盖 `command` 或 `entrypoint`。
- 发布前后的非 `frontend` 项目容器按 `Id`、镜像 ID、镜像引用、`StartedAt`、`RestartCount` 做隔离快照；任一项变化立即失败。
- 旧的 `scripts/publish-v12.sh` 绑定了特定镜像和摘要，不能用于本项。

### 1.2 不得忽略的阻塞

出现以下任一情况，`check`、`plan` 或 `apply` 必须失败并可停止，不得把未知当成零：

- 容器运行时不存在、daemon/socket 不可达、缺少 Compose，或 Compose 不支持 `config --format json` / `ports: !override`。本发布必须在目标主机上有可用的 Docker（或经测试的兼容运行时）；**缺 Docker 不是警告，而是发布阻塞**。
- `manifest.json` 缺失字段、含占位摘要、镜像 ID/摘要/平台不匹配、离线归档校验失败。
- `SHA256SUMS` 未覆盖全部普通文件、路径越界、符号链接、摘要不匹配。
- 生效 Compose 中 `frontend` 仍绑定基础文件的 `5173:5173`，或出现除 `127.0.0.1:$FRONTEND_PORT:5173` 之外的端口。
- 旧前端 not running/不健康、旧镜像缺失且无已验证离线归档、当前运行的既不是旧镜像也不是声明的发布镜像，或同一项目存在多个 `frontend` 容器。
- 发布前证据过期、非 `READ_ONLY`、项目名不一致、六组 Java 接口证据不全、任一活动交易计数非零或未知。
- 目标 Java 尚未提供本手册 1.3 节接口或对账字段；此时应把后端版本作为前置发布项，不得随前端自动替换交易核心。
- `$RELEASE_STATE_DIR/.release.lock` 已被占用；脚本不会自动清理陈旧锁。

### 1.3 目标 Java 前置接口与字段

目标 Java（模拟盘为 `/api/quant/live`，实盘为 `/api/quant/real`）必须支持以下六组只读 GET，且响应结构和前端 `incomeReconciliation.ts`、`tradeCosts.ts` 的运行时校验兼容：

```text
GET /api/quant/live/income
GET /api/quant/live/strategy-income
GET /api/quant/live/trade-costs
GET /api/quant/real/income
GET /api/quant/real/strategy-income
GET /api/quant/real/trade-costs
```

必须能观察到：

- `income`：`currency`、`scope`、`environment`、`from`、`asOf`、`asOfMillis`、`complete`、`grossRealizedPnl`、`tradingFees`、`fundingPnl`、`netRealizedPnl`、`transfers`、`calendar`、`reconciliation`；其中 `reconciliation` 至少包含 `complete`、`incomeScanComplete`、`transferScanComplete`、`balanceComplete`、`balanceReconciled`、`computedNetRealizedPnl`、`reportedNetRealizedPnl`、`difference`、`netExternalFlow`、`reportedBalanceChange`、`unexplainedBalanceChange`、`billSetDigest`、`tradeBillCount`、`fundingBillCount`、`transferInCount`、`transferOutCount`、`unclassifiedBillCount`、`uniqueBillCount`、`duplicateIgnoredCount`、`rowBalanceDifferenceCount`。
- `strategy-income`：`currency`、`from`、`asOf`、`complete`、`unattributedFundingPnl`、`strategies`、`unattributedNetRealizedPnl`、`environment`、`scope`，以及每个策略项的 `sessionId`、`instId`、`templateId`、`strategyName`、`bar`、`tradeBillCount`、`grossRealizedPnl`、`tradingFees`、`reconciled`、`fundingPnl`、`netRealizedPnl`。
- `trade-costs`：`environment`、`currency`、`scope`、`from`、`asOf`、`asOfMillis`、`complete`、`costTreatment`、`fundingTreatment`、`fillScanComplete`、`fillDuplicateIgnoredCount`、`estimatePolicy`（含 `source`、`maxQuoteAgeMillis`、`immediatePolicies`、`passiveOrdersEstimated`、`positiveSign`）、`billSetDigest`、`fillSetDigest`、`tradeBillCount`、`fillCount`、`itemCount`、`matchedFillCount`、`estimatedCount`、`truncated`、`items`；逐笔项至少含 `billId`、`billTs`、`instId`、`orderId`、`clientOrderId`、`exchangeTradeId`、`fillId`、`positionEffect`、`side`、`actual`、`execution`、`reference`、`estimated`、`estimateUnavailableReason`、`reconciliation`；`reconciliation` 必须含 `fillMatched`、`billIdMatched`、`feeMatched`、`realizedPnlMatched`、`priceQuantityMatched`、`reconciled`。

`manifest.json` 的 `compatibility.javaEndpoints`、`incomeFields`、`strategyIncomeFields`、`tradeCostFields` 必须完整覆盖上述合同；打包的 `compatibility.evidence` 必须给出实际观察到的字段路径，运行时 `RELEASE_PREFLIGHT_EVIDENCE_FILE` 必须证明当前目标 Java 的六组 GET 合同可用。不能把缺失估算、缺失盘口、缺字段或未授权实盘改成零值；无法确认就是阻塞。

## 2. 交付文件与封包

### 2.1 文件职责

| 文件 | 作用 |
| --- | --- |
| `compose.release.yaml` | 仅覆盖 `frontend`：强制 `${FRONTEND_IMAGE:?}`、`pull_policy: never`、保留 `server.mjs` 与环境变量，使用 `ports: !override` 清除基础文件的旧端口合并 |
| `config.example.env` | 仅变量名和示例默认值，不含任何密码、Cookie、Token 或密钥 |
| `release.sh` | POSIX shell；实现 `check` / `plan` / `apply` / `verify` / `rollback`，默认失败即停（fail-closed），支持 `--dry-run` |
| `manifest.example.json` | 模板与字段说明；所有摘要字段为 `null`，不得用伪造值发布 |
| `RUNBOOK.md` | 本手册 |
| 最终的 `manifest.json`、`SHA256SUMS` | 由真实构建产物、真实镜像与真实隔离证据补全后生成，必须随包存档 |

`release.sh` 要求运行环境具备 `python3`、`curl`、`awk`、`sed`、`sort`、`cmp`、`mktemp`，以及与配置一致的容器运行时和 Compose。Python 用于严格解析 JSON、校验 SHA-256、检查离线 Docker-format 归档和读取运行中容器的只读信息；不安装依赖、不访问远端。

### 2.2 先构建并验证前端

在干净的本机构建工作区先运行 16A 要求的检查和构建（示例路径，按实际交付状态填写 `manifest.verification`）：

```sh
cd frontend
npm ci
npm run typecheck
npm test
npm run build
npm run test:browser
```

把实际结果和未执行项写入 `manifest.json` 的 `verification`。`browserTests` 失败或没有执行时，不要把浏览器验收写成通过；Docker 不可用时把 `dockerAvailable` 写为 `false`，`isolatedDeploy` 保持 `null` 或 `false`，并在交付记录中明确“镜像/隔离部署未完成”。

### 2.3 生成真实镜像、记录 ID/摘要

发布镜像必须来自本次包内可核对的前端构建上下文，目标架构与 `FRONTEND_PLATFORM` 一致。构建环境需要能按 `Dockerfile` 获取锁定的依赖；不要在构建脚本中访问真实交易凭证。

```sh
FRONTEND_IMAGE='coinscope-frontend:v12-16a-20261218'
FRONTEND_PLATFORM='linux/amd64'
RELEASE_DIR='/path/to/output/releases/v12-16a-frontend-20261218'

docker build --platform "$FRONTEND_PLATFORM" --pull=false \
  -t "$FRONTEND_IMAGE" /path/to/frontend

docker image inspect -f '{{.Id}}' "$FRONTEND_IMAGE"
docker image inspect -f '{{.Os}}/{{.Architecture}}{{if .Variant}}/{{.Variant}}{{end}}' "$FRONTEND_IMAGE"
docker image inspect -f '{{range .RepoDigests}}{{println .}}{{end}}' "$FRONTEND_IMAGE"
```

- `imageId` 必须记录真实的 `sha256:<64 hex>`。
- 从仓库拉取的镜像记录真实的 `RepoDigests` 中的 `sha256:...`；本机构建没有 RepoDigest 时，`digest` 可为 `null`，但必须在 `images.release` 中同时记录离线 Docker-format 归档路径和 `archiveSha256`。
- 离线归档使用 `docker save -o "$RELEASE_DIR/images/frontend-release.tar" "$FRONTEND_IMAGE"`（或等价的压缩归档）并对归档文件计算真实 SHA-256。`release.sh` 只接受能验证配置哈希、镜像 ID 与平台的 Docker-format tar/tar.gz 归档。
- 旧前端镜像也必须记录真实 `FRONTEND_OLD_IMAGE`、`FRONTEND_OLD_IMAGE_ID`，以及真实 registry digest 或已验证的离线归档。只有标签、没有镜像 ID/摘要或归档，不能作为回退基线。
- 若本机 `docker info` 失败，必须停在这里：不要手填 `imageId`、`digest`、`archiveSha256`，也不要生成“镜像已验证”的结论。

### 2.4 补全 `manifest.json`

把模板复制为 `manifest.json`，按 `_fieldGuide` 逐项填写真实值。至少需要：

- `createdAt`、`target.composeProject`、`target.frontendPort`、`platform` 与部署配置一致。
- `source.gitHead` 记录已知提交；如果包含未跟踪或脏改动，`source.gitHead` 不足以证明来源，必须继续填写 `source.buildInputs` 与 `source.buildInputDigest`。
- `source.buildInputs`：包内每个实际构建输入的相对 POSIX 路径到真实 SHA-256 的映射。`buildInputDigest` 的计算方式必须与脚本一致：

```python
import hashlib
paths = sorted(build_inputs)
canonical = "".join(f"{path}\t{build_inputs[path]}\n" for path in paths)
build_input_digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
```

- `artifacts.files`：实际打包的验证产物（至少包括 `indexFile`、`assetFile`、`server.mjs` 和打包的 Java 兼容证据）到真实 SHA-256 的映射。
- `images.release`、`images.rollback`：真实引用、ID、摘要/归档、平台、`serverCommand: ["node", "server.mjs"]`、`entrypoint` 的实际文件/URL/摘要。
- `compatibility`：目标 Java 版本、六组 endpoint、完整字段清单和打包的只读合同证据路径。没有目标 Java 证据时不要创建虚假的 `evidence/java-contract.json`。
- `previousRelease`：前一版本标识和可核对的清单摘要；没有历史清单时至少保留旧镜像的真实 ID/摘要/归档并记录来源。
- `verification`：真实执行结果；未执行项用 `null`，不得写成 `passed`。
- 不要把真实密码、Cookie、Token、私钥或账户数据写入 `manifest.json`、证据、包目录或 `SHA256SUMS`。

### 2.5 生成 `SHA256SUMS`

`manifest.json` 完成后，生成覆盖发布目录内**除 `SHA256SUMS` 自身外全部普通文件**的校验和。不能漏掉归档、证据或 `manifest.example.json`（如果模板也被保留在包内）。以下写法与脚本一致：

```python
import hashlib
from pathlib import Path

root = Path("/path/to/output/releases/v12-16a-frontend-20261218")
lines = []
for path in sorted(root.rglob("*")):
    if path.is_file() and path.name != "SHA256SUMS":
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        lines.append(f"{digest}  {path.relative_to(root).as_posix()}")
(root / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")
```

脚本会再次检查 `SHA256SUMS` 中每行摘要和路径、`manifest.artifacts.files`、`source.buildInputs`、镜像归档以及入口文件，任何一项不符即阻塞。

## 3. 配置与隔离环境

### 3.1 显式配置

从 `config.example.env` 复制一份受保护配置到发布包之外，例如 `/etc/coinscope/v12-16a.env`，再在目标主机上替换为实际值。配置文件只接受脚本白名单中的键；脚本不解析或打印 `RELEASE_ENV_FILE` 的内容，只把它传给 Compose 的 `--env-file`。真实数据库/交易所凭证应保留在受保护的基础环境文件中，不属于本发布包，也不进入发布配置样例。

至少设置：

- `RELEASE_ID`：必须与 `manifest.releaseId` 一致。
- `COMPOSE_PROJECT_NAME`、`FRONTEND_PORT`：必须显式指定，不能依赖默认 Compose 项目或默认端口。
- `RELEASE_BASE_COMPOSE_FILES`：显式的基础 Compose 文件绝对路径列表，使用 `:`（Linux）或受支持的分隔符；脚本按此顺序加载，并将本包的 `compose.release.yaml` 放在最后。它不自动补 `compose.yaml`、`.env` 或其他文件。
- `RELEASE_ENV_FILE`：受保护的实际 Compose 环境文件绝对路径，位于发布包之外。
- `RELEASE_STATE_DIR`：锁、`last-apply.json`、`last-rollback.json` 与隔离快照的目录，位于发布包之外。
- `RELEASE_PREFLIGHT_EVIDENCE_FILE`：本次只读交易影响与目标 Java 证据，位于发布包之外，默认 900 秒内有效。
- `FRONTEND_IMAGE`、`FRONTEND_OLD_IMAGE`、`FRONTEND_IMAGE_ID`、`FRONTEND_IMAGE_DIGEST`、`FRONTEND_OLD_IMAGE_ID`、`FRONTEND_OLD_IMAGE_DIGEST`、`FRONTEND_PLATFORM`。
- `FRONTEND_API_TARGET`、`FRONTEND_RESEARCH_API_TARGET`、`FRONTEND_WS_URL`、`FRONTEND_WS_TARGET`；可选 `FRONTEND_OKX_WS_HTTP_PROXY`。
- `RELEASE_RUNTIME`（`docker`、`podman` 或 `nerdctl`）和可选的 `RELEASE_RUNTIME_BIN`（测试替身或包装脚本的绝对路径）。脚本只调用显式运行时，不自动寻找生产项目。
- `FRONTEND_READY_ATTEMPTS`、`FRONTEND_READY_DELAY_SECONDS`、`RELEASE_HTTP_TIMEOUT_SECONDS`、`RELEASE_MAX_EVIDENCE_AGE_SECONDS`；可选的 `API_VERIFY_COOKIE_FILE`（受保护的 Netscape Cookie jar，权限 `600`，永不打包）。

运行时至少需要支持 `info`、`compose version`、`compose --project-name ... --env-file ... config --format json frontend`、`compose ps -q frontend`、`compose ps -a -q`、`compose up -d ...`、`image inspect`、`load -i`、`inspect`、`exec`。`compose.release.yaml` 的 `ports: !override` 用于覆盖基础文件里同目标的旧端口映射；若目标 Compose 不支持该合并标签，必须升级/更换 Compose 或将其报告为阻塞，不能放宽成同时暴露 `5173:5173`。

### 3.2 真正隔离的演练环境

16A 包只包含前端覆盖，不包含数据库、后端、quant、研究服务、旧版本文件或数据卷。做隔离演练前必须另行提供并核对：

1. 与生产分离的 Compose 项目名（例如 `coinscope-v12-16a-isolated`）。
2. 独立的 `RELEASE_BASE_COMPOSE_FILES`、独立 `.env` 文件、独立 `RELEASE_STATE_DIR`，以及独立的端口（例如 `127.0.0.1:15173`）。
3. 独立的数据目录、数据库/卷和替身后端；不得连接生产 MySQL/ClickHouse、生产 OKX 凭证或真实订单账户。隔离环境默认禁用交易写入和外部付费调用。
4. 已按本项目前版本构建并启动的旧前端镜像作为基线，能在 `/income` 打开旧页面。
5. 与真实环境隔离的只读证据和 Java 替身/目标版本合同证据。隔离环境中的替身响应只能标记为 `ISOLATED_READ_ONLY`；不能拿它冒充生产目标 Java 已验证。

如果无法提供独立项目、端口、配置、基线或替身后端，只能做本地静态检查和 dry-run，不能称为“可部署”或“隔离部署已验证”。

## 4. 发布前证据与 Java 兼容检查

### 4.1 `RELEASE_PREFLIGHT_EVIDENCE_FILE`

`check`、`plan`、`apply` 在普通模式（以及 `--dry-run` 的静态检查）下要求存在一份新鲜、只读、与 `COMPOSE_PROJECT_NAME` 一致的证据 JSON。证据必须来自单独的只读检查，不能由 `release.sh` 擅自修改数据库或访问交易所来补写。建议结构如下（所有 `null` 都是必须替换的真实观察值，不是默认零）：

```json
{
  "schemaVersion": 1,
  "method": "READ_ONLY",
  "checkedAt": "2026-12-18T00:00:00Z",
  "composeProject": "coinscope-v12-16a-isolated",
  "readOnlySql": true,
  "tradingImpact": {
    "activeDemoSessions": null,
    "activeRealSessions": null,
    "pendingDemoOrders": null,
    "pendingRealOrders": null,
    "openDemoPositions": null,
    "openRealPositions": null,
    "inFlightTasks": null,
    "restartTradingCore": false,
    "affectedServices": ["frontend"],
    "conclusion": "FRONTEND_ONLY_NO_ACTIVE_TRADING_IMPACT"
  },
  "javaContract": {
    "readOnlyRequests": true,
    "targetUrl": "http://backend:8080",
    "endpoints": {
      "/api/quant/live/income": {
        "method": "GET",
        "httpStatus": 200,
        "observedFields": ["currency", "scope", "environment", "complete", "reconciliation.difference"]
      }
    }
  }
}
```

实际文件中 `javaContract.endpoints` 必须完整列出六组接口，每组 `observedFields` 必须覆盖 `manifest.compatibility` 对应字段清单（可以为完整字段集合，不能只写示例中的字段）。`javaContract.targetUrl` 必须等于 `FRONTEND_API_TARGET`。七个交易影响计数在实际证据中必须都是整数 `0`；任何非零、未知、缺少证据或 `readOnlySql`/`readOnlyRequests` 不为 `true`，脚本都会阻塞。`conclusion` 固定为 `FRONTEND_ONLY_NO_ACTIVE_TRADING_IMPACT`。

只读计数至少覆盖：

- 模拟盘/实盘活动策略会话：`quant_live_session.active_key IS NOT NULL`、`quant_real_session.active_key IS NOT NULL`。
- 模拟盘/实盘未终态或待核对委托：对应 `quant_live_order` / `quant_real_order` 的 `order_json` 与终态判断，以及持仓核对状态。
- 模拟盘/实盘持仓：来自专属只读账户快照/核对结果，不能用活动会话数代替。
- 在途任务：来自只读任务/动作表、队列或对应服务的只读状态；无法核实就写阻塞说明，不能填 `0`。

数据库检查只能在只读事务中执行，例如：

```sql
START TRANSACTION READ ONLY;
SELECT 'activeDemoSessions', COUNT(*)
FROM quant_live_session WHERE active_key IS NOT NULL;
SELECT 'activeRealSessions', COUNT(*)
FROM quant_real_session WHERE active_key IS NOT NULL;
ROLLBACK;
```

挂单/持仓/在途任务必须使用目标环境实际存在的表和字段或只读服务快照；本手册不提供任何写 SQL、解锁、撤单或平仓 SQL。若无法确认，结果应是“前置未核实”，而不是“零活动”。

### 4.2 目标 Java 合同证据

`compatibility.evidence` 是随包保存的构建/目标兼容证据文件，脚本验证其 `method` 为 `READ_ONLY` 或 `ISOLATED_READ_ONLY`、`readOnlyRequests: true`、六组 `GET` 均记录 `httpStatus: 200` 且 `observedFields` 覆盖清单。在真实目标上获取合同证据时只能使用 GET；可使用受保护的只读操作员会话，或由隔离环境中的后端替身证明结构。不要把未授权的真实 OKX 实盘账户调用写成已通过。

若配置了 `API_VERIFY_COOKIE_FILE`，发布后的 `verify` 会额外通过回环前端代理逐组 GET 六组接口并检查完整响应字段（`complete: true`、环境/范围匹配、数组字段和逐笔对账字段存在）。这是一个**只读** GET 验证，但后端可能会因读取账单而调用只读私有接口；生产环境必须使用已授权的只读会话，隔离演练优先使用替身后端。Cookie jar 必须位于发布包外且 `chmod 600`，脚本不在日志/状态中输出其内容。未配置 Cookie 时，`verify` 只能验证六组路由返回 `401/403`；完整字段合同仍以新鲜前置证据和 `manifest.compatibility` 为准。

在目标 Java 未具备上述字段时，先发布兼容的 Java 前置版本并完成隔离组合验证；本包不能替代后端升级。

## 5. 操作流程

以下命令以 POSIX shell 为例，`CONFIG` 必须是显式的受保护配置路径。脚本用退出码 `0` 表示成功，`1` 表示阻塞/检查失败，`2` 表示命令行用法错误。

```sh
sh release.sh check    --config /etc/coinscope/v12-16a.env
sh release.sh plan     --config /etc/coinscope/v12-16a.env
sh release.sh apply    --config /etc/coinscope/v12-16a.env
sh release.sh verify   --config /etc/coinscope/v12-16a.env
sh release.sh rollback --config /etc/coinscope/v12-16a.env
```

### 5.1 离线 dry-run

`--dry-run` 只做包/清单/`SHA256SUMS`/静态 Compose/配置和适用的证据检查，打印计划与将要执行的命令，不调用容器运行时、不加锁、不写状态、不加载镜像、不启动容器。它适合在构建机或没有 Docker daemon 的测试机验证脚本逻辑；**dry-run 成功不等于镜像/隔离验证完成**。

```sh
sh release.sh check --config ./release.env --dry-run
sh release.sh plan  --config ./release.env --dry-run
sh release.sh apply --config ./release.env --dry-run
sh release.sh verify --config ./release.env --dry-run
sh release.sh rollback --config ./release.env --dry-run
```

普通 `check`/`plan`/`apply` 中缺少 Docker 或 Compose 会直接输出 `BLOCKER: container runtime ...` 并退出；不会退回使用本机的默认 Compose 项目。

### 5.2 隔离首次基线与升级演练

16A 是增量前端发布，`apply` 要求目标项目已经有旧前端基线。推荐顺序：

1. 准备隔离基础 Compose、独立 `.env`、独立项目名和端口，启动旧前端镜像（`FRONTEND_OLD_IMAGE`），确认旧 `/income` 可打开；记录旧镜像 ID/摘要/归档。
2. 完成第 2 节构建、清单和 `SHA256SUMS` 封包，确认没有伪造摘要；补齐 `config`、真实 preflight 证据和 `manifest.compatibility.evidence`。
3. 运行 `check`。它核对清单/校验和、配置、两套镜像或归档、生效 Compose、旧基线、Java 合同与交易影响证据；任何一项缺失都停在这里。
4. 运行 `plan`。读取脱敏计划：受影响服务只有 `frontend`，没有迁移，不重启交易核心；旧/新镜像、回环端口、回退命令与当前项目名必须匹配实际环境。
5. 确认计划后运行 `apply`。脚本先取得 `$RELEASE_STATE_DIR/.release.lock`，在锁内再次执行前置检查和隔离快照，然后才执行仅 `frontend` 的定向更新；等待健康检查和回环 HTTP 就绪，随后验证新镜像、`/app/server.mjs`、静态资源、收益页和只读代理接口。
6. 运行独立 `verify`（或使用 `apply` 内部的同一验证）并保存脱敏结果。此时检查 `$RELEASE_STATE_DIR/last-apply.json` 与隔离快照。
7. 运行 `rollback`，在最坏情况下只切回旧镜像并重新测试 `/income` 页面与入口资源；不调用 API、不触碰交易核心、不改数据库/卷。
8. 回滚成功后，刷新时效性证据（必要时等待/重新生成 preflight），再次执行 `check`、`plan`、`apply`、`verify`，完成“升级 → 回退 → 重新升级”演练。`apply` 再次看到旧镜像基线时会正常重新切换，不会重复迁移或启用任何交易功能。

### 5.3 `apply` 与失败处理

- `apply` 不执行 `docker pull`，也不允许 Compose 从 tag 拉取浮动镜像；镜像必须事先本地存在，或由已校验的离线归档在锁内显式 `load`。`pull_policy: never` 与 `--pull never` 双保险。
- 如果当前已经是声明的新镜像，`apply` 跳过重建并做幂等校验；如果当前是其他镜像或镜像 ID 不匹配，立即阻塞。
- 切换前将旧的 `last-apply.json`/`non-frontend.applied` 改为 `*.before-current`，失败时不会留下“已应用”的假记录；失败后脚本不会自动回滚，先保留现场和日志，再按需运行 `rollback`。
- Compose 更新失败、健康检查超时、入口资源摘要不符、接口验证失败或任何非前端容器快照变化时，后续步骤立即停止，并给出阻塞原因；不会转而重启 `backend`、`quant`、数据库或交易服务。
- 锁目录为 `$RELEASE_STATE_DIR/.release.lock`。进程异常退出后应先确认 PID/命令不再运行，再由部署人员人工清理；脚本不会用超时误删活跃锁。

### 5.4 `verify`

独立 `verify` 要求存在匹配的 `$RELEASE_STATE_DIR/last-apply.json` 与 `non-frontend.applied`。它验证：

- 运行中的 `frontend` 镜像引用/ID/平台、Compose 项目与服务标签、健康状态、`server.mjs` 启动命令及容器内 `/app/server.mjs` 哈希；
- `/`、`/income`、`/income?env=demo`、`/income?env=real` 的 200 响应、入口 HTML 引用的 `/assets/...` 资源以及资源真实 SHA-256；
- 六组 `/api/quant/(live|real)/(income|strategy-income|trade-costs)` 的只读 GET 路由；有 Cookie jar 时核对完整字段，无 Cookie 时仅核对 `401/403` 路由可达并依赖前置合同证据；
- 当前项目所有非 `frontend` 容器的 `Id`、镜像、`StartedAt`、`RestartCount` 与 apply 时快照完全一致。

`verify` 不执行 POST/PUT/PATCH/DELETE，不调用下单/撤单接口，也不修改数据库。`apply` 内部复用同一验证逻辑，因此应用后不会再把验证失败误报为成功。

### 5.5 `rollback`

`rollback` 是低范围恢复动作：

- 先验证包、清单/校验和、配置、旧镜像或旧归档、旧镜像生效 Compose 与隔离锁；
- 若当前是旧镜像且健康，跳过重建，只重测 `/income`；若当前是新镜像、停止/不健康或缺失，则用旧镜像强制重建仅 `frontend`；
- 只验证旧镜像身份、`server.mjs`、`/income`、`/income?env=demo`、`/income?env=real` 及其引用的入口资源；不调用 API、交易所或交易核心；
- 同样比较非前端容器快照，确认回滚没有波及交易核心；
- 写入 `$RELEASE_STATE_DIR/last-rollback.json` 与 `non-frontend.rollback`。如果旧镜像也不可用或页面仍白屏，保留现场并停止，不能通过删除卷或回灌旧库“修复”。

## 6. 发布完成判据与证据留存

只有以下全部有真实证据时，才可标记“可部署”或“隔离已验收”：

- 前端 `npm ci`、`typecheck`、单元测试、构建、浏览器测试结果按实际填写；未执行项不是通过。
- 发布包有真实的 `manifest.json`、完整 `SHA256SUMS`、可核对的镜像 ID/摘要或离线归档，且脚本 `check` 通过。
- 目标 Java 六组 GET 与对账字段已由证据证明；没有用本地替身冒充生产目标。
- 隔离环境日志包含 `check`、`plan`、`apply`、`verify`、`rollback`、重新升级与再次 `verify` 的退出码和关键输出；非前端容器快照前后一致。
- 记录使用的项目名、端口、基础 Compose 文件、镜像/归档摘要、证据时间和回滚结果，但不记录凭证或 Cookie。
- 若 Docker 不可用，明确标记：镜像未生成或未验证、隔离部署/回滚证据未完成；只能交付静态文件与 dry-run 结果，不能宣称“可部署”。

发布包目录可以附脱敏的 `evidence/` 文档与日志，但新增文件必须同步进入 `manifest.artifacts.files`（如适用）和 `SHA256SUMS`；真实凭证、数据库导出、交易流水原文和 Cookie 永远不得进入发布包。
