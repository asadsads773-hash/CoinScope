# CoinScope V12 20 · 资本使用效率发布手册

本候选包交付 `20 · 收益分析 · 资本使用效率`。受影响服务为 `backend` 与 `frontend`；本项自身不新增数据库迁移，但读取前置项 17 的 `quant_equity_snapshot` 保证金快照，以及前置项 18 的 `quant_income_bill`、`quant_income_sync_state` 净收益流水和水位。目标环境必须先具备 17、18 的表结构、采样器和已完成覆盖的数据；不得用七天内存缓存冒充历史流水。

## 口径与开关

- 资金占用：账户级 USDT 线性永续已占用初始保证金 `imr`（`OKX_BALANCE_USDT_IMR`），不是权益、可用资金或名义敞口。
- 有效间隔：相邻有效快照按采样时刻左闭右开持有；采样间隔超过 `COINSCOPE_CAPITAL_EFFICIENCY_MAX_GAP_SECONDS`、保证金缺失、重复桶冲突或首尾无法锚定时记为缺口。零保证金是有效值，缺失不按零处理。
- 计算：`averageOccupiedCapital = SUM(marginUsed × effectiveDurationSeconds) / SUM(effectiveDurationSeconds)`；只有分子与分母覆盖完全相同的时间窗、环境、账户和币种时才计算 `intervalEfficiency = netRealizedPnl / averageOccupiedCapital`。
- 区间效率不做年化。零分母、覆盖不足、账单不完整或范围不一致时只展示原因，不出效率值。
- `COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED` 默认 `false`；实盘快照采样和实盘账单同步分别由 17、18 的独立开关控制，不得因升级、重启或本项读取自动开启。
- 本项只读数据库，不调用交易所接口；采样与账单增量仍由 17、18 的后台任务执行。

## 包内容与检查

- `build-context/backend/{pom.xml,src}`：实际后端构建输入。
- `build-context/frontend/`：实际前端构建输入（不含 `node_modules` 与构建产物）。
- `artifacts/backend/coinscope-api-0.0.1-SNAPSHOT.jar`、`artifacts/frontend/{dist,server.mjs}`：本机构建产物。
- `compose.release.yaml`、`config.example.env`、`RUNBOOK.md`、`release.sh`、`evidence/`。
- `manifest.json` 记录构建输入摘要、镜像占位、兼容范围、迁移前置、验证状态；`SHA256SUMS` 覆盖其余包文件。

只读检查：

```sh
sha256sum -c SHA256SUMS
cp config.example.env release.env
bash release.sh check  --config "$PWD/release.env"
bash release.sh plan   --config "$PWD/release.env"
```

`check` 在缺少真实镜像 ID、可读 Docker daemon、基础 Compose 文件或隔离项目配置时必须失败；不得把候选包当作可部署包。

## 目标前置与发布顺序

1. 目标 Java 版本已包含 17、18 及本项接口：`/api/quant/live/equity-history`、`/api/quant/live/income-calendar/range`、`/api/quant/live/capital-efficiency` 与对应 `/api/quant/real/...`。缺少 17/18 时先发布相应前置版本。
2. 目标库已创建 `quant_equity_snapshot`、`quant_income_bill`、`quant_income_sync_state`，且 17/18 的迁移与采样/同步开关已验证。检查余额与可用 `covered_from/covered_to`，不得将未知影响当作零。
3. 发布后端前按现有流程核对模拟盘与实盘活动策略会话、持仓、挂单、在途任务及回退版本；存在活动交易时先评估重启影响，不能安全切换则延期。不得自动开启实盘。
4. 先保持 `COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED=false` 发布 `backend` 和 `frontend`，确认原收益页、静态资源和后端健康正常；再在授权范围内开启读取开关并验证。
5. 实盘只读验证须另行授权；未获得授权时只核验访客无请求、非操作员无实盘入口和默认模拟盘行为。

## 验证

```sh
bash release.sh verify --config "$PWD/release.env"
```

- 默认关闭时 `GET /api/quant/live/capital-efficiency` 返回 `enabled=false`、`efficiencyAvailable=false`，收益页保留原净收益、成本和权益曲线区域。
- 隔离数据就绪后，同一时间窗返回币种 `USDT`、`from/to`、`coverageSeconds`、`samples`、`denominator`、`numerator`、缺口原因与不年化的 `efficiency`。用手算夹具核对非等间隔、负收益、零占用、缺保证金、长断档、重复采样、仅划转和账户切换。
- 浏览器验证 `1440×940` 与 `390×940`：指标、分子分母、缺口列表、原收益页回退链接正常；切换模拟盘/实盘后旧数据清空，访客不访问实盘；页面无横向溢出。
- 任何时间范围不一致、账单覆盖不足、快照缺口或零平均值都不得显示区间效率数值。

复验命令（仓库根目录，独立本机环境）：

```powershell
backend tests: mvn -o -B -f backend/pom.xml "-Dtest=QuantCapitalEfficiencyTest,QuantCapitalEfficiencyServiceTest,QuantCapitalEfficiencyControllerTest" test
frontend: cd frontend; npm.cmd run typecheck; npm.cmd test; npm.cmd run build
browser: $env:PLAYWRIGHT_EXECUTABLE_PATH='C:\Program Files\Google\Chrome\Application\chrome.exe'; npm.cmd run test:browser
```

## 回退

1. 先关闭 `COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED=false` 并重启后端；端点返回 `enabled=false`，前端面板隐藏，原收益页、净收益、交易成本和权益曲线继续可用。此步不删除数据、不重置水位、不启用实盘。
2. 若需回退代码，按旧清单恢复上一 `backend`/`frontend` 镜像并重新验证 `/income` 与静态资源；保留 `quant_equity_snapshot`、`quant_income_bill`、`quant_income_sync_state` 及已采集数据，禁止覆盖或删除数据卷。
3. 如需暂停数据增量，单独关闭 17/18 的采样或同步开关；不得使用 `docker compose down -v`，不得把新流水回滚为旧库覆盖。
4. 回退后按 `verify` 重新核对：端点 disabled、旧页面可用、无关容器未重建、活动策略受影响范围与发布前记录一致。

## 当前状态

本候选包在本机生成并完成自动化与浏览器验证，但本机 Docker daemon 不可用，未构建真实镜像/归档，未执行隔离部署 `check → plan → apply → verify → rollback → 再 apply → verify`，也没有 `manifest.images.*.imageId/digest`。因此当前状态只能是**候选，不可标为“可部署”**。在有 Docker 的独立主机补齐镜像摘要、隔离数据库和回退证据后，才可将 `manifest.verification` 与发布结论升级为可部署。
