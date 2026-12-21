# V12 第七轮 · 旧账户迁移与收尾 Q71

> 2026-12-18 修订。交易环境以[最新需求基线](V12_REQUIREMENTS.md)为准，仅保留 OKX 模拟盘与实盘。本文涉及旧账户运行、启动、迁移和恢复的内容均为历史记录，不再执行。

2026-12-17，北京时间。本轮只实现独立的 Q71 本地离线迁移决策模型、严格证据校验、只读验收页面和不可变报告发布。报告见 [round-seven.json](../output/v12-local/round-seven.json)，不可变归档见 [report.json](../output/v12-local/round7/runs/6e3c28e2273dc38afa1efee48299a0728af6b9f08be0a62b735fe6ec56e85178/report.json) 和 [manifest.json](../output/v12-local/round7/runs/6e3c28e2273dc38afa1efee48299a0728af6b9f08be0a62b735fe6ec56e85178/manifest.json)。可直接打开只读离线文件 [第七轮旧账户迁移与收尾.html](../output/v12-local/第七轮旧账户迁移与收尾.html)，或在操作员登录后进入「量化研究 → 第七轮 · 旧账户迁移与收尾」。

本轮没有执行真实服务器、Docker、SSH、数据库、交易所或网络操作，也没有停止旧写入者、冻结归档、修改完成回执或重新执行一次性迁移。报告保持 `mode=offline`、`productionAcceptance=false`、`productionMigrationVerified=false`、`realTradingAuthorized=false`、`serverVerification=UNKNOWN`，生产决策固定为 `HOLD_MANUAL_REVIEW`。当前四道门禁、当前归档、当前唯一影子写入者和当前完成回执均保持 `UNKNOWN` 或 `null`。

## 数据与身份

- Schema 为 `V12.7-round7-1`，版本为 `V12.7`，轮次为 7，运行编号为 `6e3c28e2273dc38afa1efee48299a0728af6b9f08be0a62b735fe6ec56e85178`。
- 当前 `round-seven.json` 与归档 `report.json` 字节一致，SHA-256 均为 `b9eeb6bdf21d97164cf0029b1a781a1a2f1e0d36974e9337c4386a5d679ba087`。
- `manifest.json` SHA-256 为 `330d125dbbf3d1997134b7ca604bb3280c0c56b0fc6fc1cc3f89b0187e56181f`，标记 `immutable=true`。
- 上游第六轮报告身份为 `1f152c3dfb78813fc9827b0bf1167e3d90761bbf332644dec46aea91cf822c3a`，文件 SHA-256 为 `e37f8cba36f5822a3b26777ce9e185ebd79ffe96f9e37bdc1f126f587d6dbdd0`。
- 本轮核心源码摘要为 `round7_12.py=35830e365c05881c2edd4310a47184af6b8bc59b8391c4fc233e96f422f1764d`、`round7_model12.py=81674fb705eb92455f257909f19a04eb223a22f04b619c81ca68493e308a2f46`。报告同时固定六个稳定发布、验证、守卫与 Compose 文件摘要。
- 报告身份不包含文档。本说明与 [Q1–Q71 逐项核验](V12_Q1_Q71.md) 均为可变说明，不参与报告指纹计算。

## Q71 本机结果

| 项目 | 本轮本地结果 | 当前服务器边界 |
|---|---|---|
| 四道门禁 | `deployment`、`dataIntegrity`、`riskControl`、`ledgerConsistency` 的夹具回执完整，绑定账户 `v12-unified-shadow-200usdt`、环境 `unified_shadow`、账本指纹、来源指纹、预期摘要与预登记审计者，并使用 `hmac-sha256` 夹具签名。当前四门全部 `UNKNOWN`，正式回执为 `null`。 | 未读取服务器门禁；不能由夹具回执推导当前通过。 |
| 阶段状态机 | 依次定义只读预检、新影子验证、门禁验证、停止旧写入、冻结归档、校验归档、应用八项处置、启用只读守卫，共 8 阶段。每阶段绑定唯一的夹具证据上下文与摘要，生产状态全部 `NOT_EXECUTED`。 | 没有执行阶段回调、停止进程或写入归档。 |
| 旧写入停止 | 八个旧账户或计划均计划在冻结前停止，切换后 `writeEnabledAfter=false`。夹具运行态全部 `running=false`、`writeEnabled=false`。 | 当前停止状态仍为 `UNKNOWN`，`externalExecution=false`。 |
| 唯一统一影子 | 预期账户 `v12-unified-shadow-200usdt`、环境 `unified_shadow`，切换前完整快照为 200 USDT、单写入者、对账一致；切换后活跃写入者为 1，`writerCount=1`。 | 当前活跃写入者数量为 `null`，未证明线上只有一个写入者。 |
| 归档清单 | 预期 10 个身份，包含七个路径互不相同的旧账户、一条旧 4H 计划归档、监控快照与归档元数据。七个旧账户各要求 17 项历史字段。预期归档根以 `local-fixture-archive-root` 和 `hmac-sha256` 签名，夹具 manifest、observed 与预登记根摘要一致，差异为 0。 | 当前归档核验为 `null`，实际差异保持 `UNKNOWN`。 |
| 八项处置 | 严格对应四项停止并归档、双币等权转研究对照、28 天费率转研究因子与对照、7 天费率转重点研究因子、旧 4H 融合统一决策。每项绑定产物类型、归档类别和独立路径，夹具记录均禁止独立写入并保留历史。 | 服务器当前处置未核验，不触发重做或重复归档。 |
| 完成回执与守卫 | 夹具完成回执的 8 个阶段顺序、证据上下文、时间线、门禁摘要、归档摘要、运行时摘要、处置摘要、`receiptDigest` 与 `hmac-sha256` 完成签名自洽。夹具动作计数为 27，仅属离线回执；生产迁移动作仍为 0。只读守卫健康且 `writesAllowed=false`。 | 当前完成回执为 `null`，当前守卫 `UNKNOWN`。 |
| 重复迁移保护 | 相同完成证据重放返回 `ALREADY_COMPLETE` 且零写入；证据冲突或部分状态转 `MANUAL_REVIEW`；任何门禁失败时写入回调数为 0。 | 页面不提供重新迁移或执行按钮。 |
| 权限与外部动作 | 11 项权限全部 `false`，`migrationActionsExecuted=0`、`archiveMutations=0`、`serverCommands=0`、`networkCalls=0`、`databaseWrites=0`。 | 未授权真实资金、实盘风控变更或任何生产迁移操作。 |

四道门禁的夹具签名只证明本地签名绑定与预登记预期字段的严格关系。签名密钥不在报告或前端中，页面和前端校验器不声称已经对线上门禁执行可信公钥或密钥验证。当前服务器必须另外提供与真实账户、当前账本、真实审计者和有效时间窗口绑定的可验证回执。

## 证据等级

- `EV-ROUND7-SOURCE`：`L2_LOCAL_VERIFIED`，源码证据来自 `quant/round7_model12.py` 与 `quant/round7_12.py`，`supportsServerAcceptance=false`。
- `EV-ROUND7-FIXTURE`：`L2_LOCAL_VERIFIED`，明确标记 `fixtureOnly=true`，覆盖 27 项迁移、门禁、签名、七账户历史、归档、运行时、处置、重复迁移和时间线场景。
- `EV-ROUND7-SERVER`：`L0_MISSING`，缺少当前四门回执、服务器运行时、当前归档清单与当前完成回执。
- 27 项场景全部通过，只能证明模型与离线夹具。场景不构成当前服务器在线或迁移完成证据。

## 页面与路由

- 入口为「量化研究 → 第七轮 · 旧账户迁移与收尾」，直接路径 `/round-seven` 重定向至 `/quant-research?tab=round-seven`。
- `RoundSeven12.vue` 在离线嵌入和本机服务模式复用同一严格校验器 `frontend/config/roundSeven.js`。操作员标识仍经 `/api/quant/research/accounts` 核验。
- 报告路由为只读 GET，返回 `Cache-Control: no-store`。默认读取 `output/v12-local/round-seven.json`，支持只读环境变量 `COINSCOPE_ROUND_SEVEN_FILE`；生产后端和前六个报告路由显式传递全部七个报告路径。
- 页面展示四道门禁的当前状态、阻断原因、退出条件、夹具回执时效与签名绑定，8 个阶段及其证据上下文、8 个旧写入者、唯一影子前后状态、7 个独立账户与 17 项历史字段、归档根签名、10 项归档预期差异、8 项处置、完成回执与只读守卫、证据等级和 27 项夹具场景。
- 离线页面没有表单或执行按钮；本机页面只有「重新读取」。不存在重新迁移、停止旧写入、修改归档、批准完成回执或执行阶段的按钮。
- 前端 Docker 镜像复制 `config/*.js` 以包含共享验证器；未修改生产 Compose，也未部署页面、挂载当前报告或重启任何服务。

## 验证

- Python 测试：`33/33` 通过，覆盖门禁签名、预期证据绑定、迁移前影子、七账户独立历史和语义摘要、归档根签名、完成签名、阶段证据上下文、时间线、守卫、重复迁移幂等与报告发布。
- 前端测试：`348/348` 通过。第七轮自身包含 5 项测试，覆盖操作员路由、共享严格校验、攻击性嵌套篡改、离线页面、在线失败关闭和稀疏/null 删除扫描。
- 构建：标准 `npm run build` 与 `web7` 构建均通过；离线 HTML 使用无网络 CSP 内嵌报告与静态资源。
- 本机浏览器：`output/playwright/round7/results.json` 记录 `offline` 和 `local` 各测 `1440×900`、`1024×768`、`390×844` 共 6 个场景。全部显示 8 个区段、无横向溢出、无告警、无页面错误、无控制台错误、无失败请求、无外网请求；离线请求数为 0，本机每视口 23 个请求，其中报告读取 2 次、认证核验 2 次。

## 指纹与输出

- 离线 HTML `第七轮旧账户迁移与收尾.html` SHA-256：`ecbd157c08657baed09cc25a6d6deeb8109e2b76c218c08b93ac0f147e8ba839`。
- `web7/index.html` SHA-256：`a66140bf19b65d05842967a515e8594c163320fbfd538a32384b1dc1b36a9a12`。
- `output/playwright/round7/results.json` SHA-256：`be1b7c98399a77b4ba7d2c22ac990580a23fbcd07bbc0e06b811eaeae70ec8a4`。
- 冒烟脚本 SHA-256：`f0f2bad234a1fcce90b06dfca918d718b345f1df197c2683ebcb05b305fa46b7`。
- 冒烟日志 SHA-256：`a80d685eafcb4df15c7b8d563cb4c37d70367da6666dea1cdde57ac58b0ca92b`。
- 前端测试日志 `output/v12-local/round7-node-tests.log` SHA-256：`4706d097e8fab17b8425789fd1e516b825d136d47c6e1872431a86483e52cf65`。
- Python 测试日志 `output/v12-local/round7-python-tests.log` SHA-256：`49b81d08df9cad3bb7f14862c34f6ccb20d31912a28a1746d5ee6aead4dc43c7`。

## 复现

在项目根目录 PowerShell 执行。Python 与前端命令只读取本机文件，不连接服务器、数据库或交易所。

```powershell
$env:PYTHONUTF8 = '1'
py -3.12 -B -m unittest discover -s quant -p "test_round7_*.py" -v
Push-Location frontend
npm test
npm run build
npm run build -- --outDir ../output/v12-local/web7 --emptyOutDir
node scripts/buildRoundOne.mjs --round-seven
Pop-Location
node output/playwright/round7/smoke.cjs
```
