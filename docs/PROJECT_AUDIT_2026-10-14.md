# CoinScope 项目审计与低风险优化 · 2026-10-14

## 1. 项目概况

范围：Java 21 / Spring Boot 3.5.16、Vue 3 / Vite 7、Python vn.py 适配服务，以及 MySQL 8.4 / ClickHouse 25.8。审计时正式五个服务和独立研究四个服务均在运行。当前目录没有 `.git`，采用指定文件备份、SHA-256 清单及逐文件差异核对，避免覆盖已有修改。

使用 [project-optimizer 技能](C:/Users/13023/.codex/skills/project-optimizer/SKILL.md) 的 safe 模式：先进行只读代码、配置、依赖和查询计划审计，再处理低风险问题。技能要求“Treat production databases, live trading, order placement, fund transfers, and migrations as high-risk. Do not execute them without explicit approval.” 本轮不变更数据库结构、业务账号授权、交易信号、风控参数或正式交易服务生命周期；不提交订单。

## 2. 问题清单（证据、优先级、影响）

“已确认”指实际代码路径、配置或查询计划有证据；不表示已证明实际负载下的性能退化。P0 未发现。预计影响是定性评估，实测结果另列。

| 优先级 | 问题 / 位置 | 证据 | 影响 | 风险 / 工作量 | 处理 |
| --- | --- | --- | --- | --- | --- |
| P1 | 共用模拟账户缺少正式身份认证；`QuantLiveController`、`QuantLiveService`，`compose.yaml` | `X-Paper-Account` 仅访客 UUID；无 Security 过滤器；8080 / 5173 / 5174 实际全网卡绑定 | 网络可达客户端可能读取或操作共用模拟账户；UUID 不等于认证 | 高 / 1–3 天 | 已确认；本轮记录，需结合外部访问需求设计认证或访问隔离 |
| P1 | 错品种上游响应先写报价快照；`CryptoMarketDataService.getTicker` | 单品种请求只检查数组非空，先取首条并保存，再由添加自选检查品种；缺失 ID 还可回退请求 ID | 不正确的上游响应可能污染快照和页面品种 | 低 / 0.5 小时 | 已确认；计划读取前严格校验唯一、对象、精确品种 |
| P2 | 自选同步在存储同步异常后永久复用已结束 Promise；`frontend/src/stores/market.js` | 立即执行 async IIFE 的同步 catch/finally 可先清空字段，外层随后赋回 Promise | 修复浏览器存储后仍无法重试同步 | 低 / 0.5 小时 | 已确认；计划将请求启动延后一个微任务并加恢复测试 |
| P2 | 前端未限制服务端允许的 32 个自选；同上 | 第 33 项先进入本地和 pending，后端拒绝添加 / 迁移 | 永久失败项可能阻塞后续同步 | 低 / 0.5 小时 | 已确认；计划新增前与写入时检查上限，不删除旧收藏 |
| P2 | 用户历史状态依赖全局 768 个任务截断；`WatchlistHistoryJobStore.history` | 先 `activeJobs LIMIT 768` 再按用户品种过滤 | 其他用户任务多时，本用户进度可能缺失 | 低 / 0.5 小时 | 已确认；计划改为按选中品种参数查询 |
| P2 | 确认历史任务逐条 INSERT；`WatchlistHistoryJobStore.ensureJobs` | 32 品种 × 6 周期，每次快照最多 192 次 SQL 调用 | 重复数据库往返；无已测吞吐改善 | 低 / 0.5 小时 | 已确认；计划保持幂等语义并合并为一条参数化 INSERT |
| P2 | 图表格式化未指定时区；`MarketChart.vue` | 日期、时间格式器依赖浏览器时区，研判使用北京时间 | 非上海时区浏览器可能显示不同的日界 | 低 / 0.25 小时 | 已确认条件问题；计划明确 Asia/Shanghai |
| P2 | 研究服务日志未轮转，三服务无健康检查；`compose.market-research.yaml` | 实际 Docker inspect 未配置日志大小；backend / quant / preview 没有 healthcheck | 长运行日志可能增长；失效难以识别 | 低 / 0.5 小时 | 已确认；计划补有界日志和只读探针 |
| P2 | 归档 HTTP 调用发生在部分持锁事务路径；`TieredCandleStore.write` | 冷层 `verify` 在数据库事务内，30 秒 HTTP 上限 | 异常网络可能延长行锁 / 连接占用；尚未做故障负载测量 | 中高 / 1–2 天 | 已确认路径；本轮不重写行情版本一致性机制 |
| P2 | 调度任务共享默认单线程；`CandleArchiveWorker`、`QuantLiveWorker` 等 | 无自定义 TaskScheduler；同步外部调用可占用线程 | 可能延迟其他调度任务，延迟量未测 | 中高 / 1 天 | 后续隔离只读归档执行器，保留交易时序 |
| P2 | 热层过期扫描、归档排序可能扩展成本；数据库 EXPLAIN | 热层淘汰计划为 ALL，归档当前 200 行用 filesort；行情分页命中主键范围 / 反向扫描 | 数据扩大后可能成为瓶颈；当前没有慢查询证明 | 中 / 0.5–1 天 | 保留查询计划，建议测量后再规划索引；不自动改 schema |
| P2 | 内部 Python HTTP 入口没有读 socket 超时 / 全局连接上限；`quant/server.py` | ThreadingHTTPServer，完整读取 body 后才控制忙碌 | 慢连接可能占用线程；内部网络风险 | 中 / 0.5 天 | 后续单独验证连接限额，不改运行中的交易量化 |
| P2 | 归档失败保留无界前端队列；`streamArchive.js` | 每个时间桶保留未确认 K 线 | 长断连可能增加内存占用；未测实际长期增长 | 中 / 1 天 | 不以静默丢数据方式限流；后续持久队列方案 |
| P2 | 泛品种缓存无容量淘汰；`CryptoTurnoverService` 等 | ConcurrentHashMap，支持动态品种 | 长运行 / 大量请求可能累积；未测实际内存增长 | 中 / 0.5 天 | 后续统一有界缓存与失败清理 |
| P2 | 研究数据库使用 root；主服务 restart=no；前端使用 Vite 开发服务 | Compose 与实际运行配置一致 | 权限、恢复和外部部署边界需要完善 | 中高 / 1–3 天 | 账号授权、交易恢复、静态生产部署单独设计 |
| P3 | Docker context 未排除 Python 缓存和本地模型；`.dockerignore` | 缺少规则，当前未找到相关缓存 / 模型产物 | 后续生成文件可能进入构建上下文 | 低 / 0.1 小时 | 预防性；计划补排除规则，不删除文件 |
| P3 | 三个旧图表 await nextTick 后缺少卸载守卫 | `QuantEquityChart`、`Prediction*Chart`；当前没有可达路由 | 将来重新接入时可能初始化已卸载节点 | 低 / 0.5 小时 | 本轮记录，不作为当前主页面缺陷 |

已确认的良好边界：全部页面路由按需加载；ECharts 使用 core 注册模块并清理主页面实例；研究 / 指标请求有取消与迟到响应保护；Cookie HttpOnly / SameSite=Lax、精确现货永续 ID 与删除墓碑有效；数据库分页使用绑定参数与品种 / 周期主键；冷热归档回读核对后才清理；公共来源固定 URL、正常 TLS 校验、拒绝重定向、并发和响应大小有界；版本或 lock 文件固定依赖。

## 3. 已完成优化（具体文件与修改）

审计已完成，以下低风险修改正在实施；最终文件清单、验证和状态会在完成后更新。

## 4. 验证结果

- `git status --short`：当前目录不是 Git 仓库；不创建仓库，不覆盖原文件。
- `npm audit --json`：当前 lock 的生产与开发依赖共 150 项，已报告漏洞为 0；结果不是不存在全部安全问题的证明。
- MySQL / ClickHouse：仅执行 SELECT、SHOW 与 EXPLAIN，未改变索引、账号或结构。查询计划保存在 `output/optimizer-*explain-baseline.log`。
- 正式与研究服务基线：9 个容器运行；容器 ID / StartedAt 已保存，后续核对正式服务不被重建。
- 修改后测试 / 构建 / 浏览器：待验证。

## 5. 性能对比

构建基线产物：初始 index 11,494 B、vendor 337,566 B、ECharts chunk 391,854 B。这些是构建文件尺寸，不是首屏加载时长或内存占用。Docker CPU / 内存只读快照不作收益证明。

待提供同一 workload 的数据库调用计数、构建尺寸与必要验证。未做交易负载压测，未宣称吞吐、延迟或胜率改善。

## 6. 风险与回滚方式

修改前文件备份与 SHA-256 在 `output/optimizer-backup-20261014/`。回滚只恢复本轮实际修改的文件；新增测试和审计报告可独立保留。数据库、数据卷、原导入游标和策略记录不作为回滚删除目标。

认证、数据库授权 / 索引迁移、调度线程与正式交易部署列为后续工作。Docker 配置变更需要重建相应容器才生效，不能以仅 `config --quiet` 宣称已应用到运行时。[Docker 日志配置说明](https://docs.docker.com/engine/logging/configure/)

## 7. 下一步建议

首先明确共用模拟账户的访问边界并补认证或限制外部可达性；随后用归档故障与导入负载测量锁等待、查询和调度延迟，再评估数据库索引、受限业务账号、连接限额及静态生产前端。标准 ELR / 无遗漏全球强平依然受来源覆盖限制，不以改展示文字或估算替代真实数据。
