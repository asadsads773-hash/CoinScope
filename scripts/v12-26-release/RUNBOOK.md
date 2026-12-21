# CoinScope V12 26 · 样本外验证发布手册

本包交付 `26 · 量化研究 · 样本外验证`，受影响服务为 `quant`、`backend`、`frontend`。原 `quant:8091` 和 `/live/*` 保留；Python 研究进程只接收公开行情和冻结计划，不持有交易凭证。执行权仍留在 Java。

## 冻结与查看规则

- `POST /api/quant/out-of-sample/tasks` 在任何参数搜索和历史读取前锁定训练窗、滚动验证折、间隔、标签跨度、最终保留期、成本和数据边界；保存计划摘要与输入摘要。
- `POST /tasks/{id}/runs` 只读取 `[inputStart, developmentEnd)`。每折只在训练窗内选择参数并拟合标准化；验证窗使用已冻结参数和训练标准化。重新调参产生新的不可变版本。
- 普通 `/api/quant/robustness` 仍是固定参数三段诊断，不标为独立样本外。
- 最终保留期默认封存。只有 `POST /tasks/{id}/holdout` 才读取保留 K 线；Java 在读取前原子占用全局 `holdoutKey`，读取、失败或重复查看均追加查看日志。
- 同一任务同版本重复查看只返回首次持久化缓存并标 `REPEATED_CACHED_VIEW`；新版本或其他任务命中同一保留窗口时拒绝，不能重标为独立新样本。
- 缺合格数据时状态为 `WAITING_FOR_NEW_SAMPLE`，不缩短 300 个标签完整样本标准、不从较短窗口出分。首次保留期查看失败也消耗该窗口。
- `POST /tasks/{id}/disable` 只停用单项任务；历史版本、结果、失败原因和查看日志仍可重开读取。

## 包内容与检查

- `build-context/quant-context/quant/` 与 `build-context/quant-context/integrations/vnpy-cta/runtime/`：量化镜像实际输入，以 `quant-context/` 为仓库根式 Docker 构建上下文。
- `build-context/backend/`、`build-context/frontend/`：后端和前端构建输入。
- `artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar`、`artifacts/frontend/{dist,server.mjs}`：本机构建产物；量化镜像必须由完整构建上下文重新构建。
- `migrations/V12_26__quant_out_of_sample.sql`、`compose.release.yaml`、`config.example.env`、`release.sh`、`evidence/`、`manifest.json`、`SHA256SUMS`。

```sh
sha256sum -c SHA256SUMS
cp config.example.env release.env
bash release.sh plan --config "$PWD/release.env"
```

`check` 在 Docker、目标架构镜像、基础 Compose 或必需变量缺失时失败。候选包没有真实镜像摘要、隔离部署和回退证据时不得标为“可部署”。

## 前置、隔离部署与验证

1. 准备独立项目、端口、MySQL/ClickHouse、数据库卷和上一版本镜像。不得复用真实交易库或挂载真实 `.env`。
2. 后端镜像必须包含 `V12_26__quant_out_of_sample.sql` 的四张表及运行时建表代码。先以 `OOS_ENABLED=false` 启动 `quant → backend → frontend`，确认原 `/health`、`/actuator/health`、策略稳健性页面和 `/live/*` 权限不变。
3. 在隔离环境只读预检模拟盘/实盘活动策略、持仓和挂单；只允许本地替身。改变 `quant`/`backend` 前确认重启影响；不得自动开启实盘、下单、撤单、平仓、调杠杆或策略。
4. 打开本地认证浏览器，进入“量化研究 → 样本外验证”：锁定计划，运行两折滚动验证，确认最终保留期显示“尚未查看”；关闭浏览器后按任务号重开，确认计划/版本/结果仍在。重复调参应生成新版本。
5. 仅用隔离 MySQL 和本地 Python 行情替身验证：缺一根即待取得新样本；标签跨界与未来数据篡改不影响训练/标准化；首次显式查看写日志；重复查看返回缓存；第二任务/新版本相同窗口被拒；停用后拒绝运行/查看但历史可读。
6. 保留期查看验证只能使用隔离测试夹具，不得打开尚未使用的正式保留集。

```sh
bash release.sh check --config "$PWD/release.env"
bash release.sh apply --config "$PWD/release.env"
bash release.sh verify --config "$PWD/release.env"
```

## 复验命令（仓库根目录，隔离本机）

```powershell
$repo = (Get-Location).Path
$env:PYTHONPATH = "$repo\integrations\vnpy-cta\runtime;$repo\quant;$repo\output\quant-unlimited-venv\Lib\site-packages"
py -3.12 -B -m unittest discover -s quant\tests -p "test_out_of_sample*.py" -v
cd frontend
npm.cmd run typecheck
node --test tests/outOfSample.test.mjs tests/quantRobustness.test.mjs
npm.cmd run build
```

后端当前机器若存在并行任务未完成的编译项，应在独立工作树补齐后运行：

```powershell
mvn -B -ntp -f backend/pom.xml "-Dtest=QuantOutOfSampleServiceTest,QuantOutOfSampleAuthorizationTest" test
mvn -B -ntp -f backend/pom.xml package
```

## 回退

1. 先设 `COINSCOPE_OOS_ENABLED=false`，恢复旧 `backend`/`frontend`/`quant` 镜像；任务表、版本、查看日志和已占用保留期窗口全部保留，禁止 `docker compose down -v` 或删卷。
2. 旧前端下“样本外验证”回到历史只读说明；旧量化服务不认识 `/robustness/oos` 时新入口必须保持关闭。确认原 `/api/quant/robustness`、`/live/*`、策略页面与交易保护不受影响。
3. 回退后重新运行 `release.sh verify`，确认功能关闭、无关容器未重建、任务历史未被覆盖；如需保留可审计界面，仅恢复同时兼容新表的后端与前端。

## 当前状态

本机自动化、前端构建与候选包完成时，若 `manifest.verification.deployable=false`，表示尚缺真实目标架构镜像摘要、独立项目部署、重启续存、浏览器与回退/再升级证据。此时只能标为**候选，不可标为“可部署”**。
